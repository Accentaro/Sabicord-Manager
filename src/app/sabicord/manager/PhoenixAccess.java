package app.sabicord.manager;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;

// Locate native access gates from callers on ARM64/x86 and the experiment table on ARM32.
final class PhoenixAccess {
    /**
     * Libraries that can carry the Rust client. Builds before 358207 keep it in {@code liblibdiscord_wasm_host.so};
     * newer clients move the same code into {@code libapp.so} and leave only the host shim behind, so both are read.
     */
    private static final String[] LIBRARIES = { "liblibdiscord_wasm_host.so", "libapp.so" };

    private PhoenixAccess() {}

    enum Gate { ABSENT, ALREADY_OPEN, OPENED, UNSUPPORTED }

    /** Rewrites the gate in every ABI library this APK carries, keyed by ABI in archive order. */
    static Map<String, Gate> unlock(Path apk) throws IOException {
        var opened = new LinkedHashMap<String, Gate>();
        try (var file = new RandomAccessFile(apk.toFile(), "rw"); var channel = file.getChannel()) {
            for (var entry : entries(channel)) opened.merge(entry.abi, unlock(channel, entry), PhoenixAccess::mergeOutcome);
        }
        return opened;
    }

    /** Prefers an opened client when a base and a split both carry the same ABI. */
    static Gate mergeOutcome(Gate first, Gate second) {
        if (first == Gate.OPENED || second == Gate.OPENED) return Gate.OPENED;
        if (first == Gate.ALREADY_OPEN || second == Gate.ALREADY_OPEN) return Gate.ALREADY_OPEN;
        return Gate.UNSUPPORTED;
    }

    private static Gate unlock(FileChannel channel, Entry entry) throws IOException {
        if (entry.method != 0 || (entry.flags & 8) != 0) return Gate.UNSUPPORTED;
        if (entry.data + entry.size > channel.size()) throw new IOException("Phoenix's client library is truncated.");
        if (entry.size > Integer.MAX_VALUE) throw new IOException("Phoenix's client library is too large to patch.");
        byte[] stub = stub(entry.abi);
        if (stub == null) return Gate.UNSUPPORTED;
        var library = channel.map(FileChannel.MapMode.READ_WRITE, entry.data, entry.size);
        library.order(ByteOrder.LITTLE_ENDIAN);
        Set<Integer> targets = targets(library, (int) entry.size, entry.abi);
        if (targets.isEmpty()) return Gate.UNSUPPORTED;
        boolean changed = false;
        for (int target : targets) {
            if (same(library, target, stub)) continue;
            for (int i = 0; i < stub.length; i++) library.put(target + i, stub[i]);
            changed = true;
        }
        if (!changed) return Gate.ALREADY_OPEN;
        library.force();
        int crc = checksum(library);
        writeInt(channel, entry.localHeader + 14, crc);
        writeInt(channel, entry.central + 16, crc);
        return Gate.OPENED;
    }

    /** The state a client with an access grant reports, encoded per architecture. */
    private static byte[] stub(String abi) {
        switch (abi) {
            case "arm64-v8a": return new byte[] { 0x20, 0x00, (byte) 0x80, 0x52, (byte) 0xc0, 0x03, 0x5f, (byte) 0xd6 };
            case "armeabi-v7a": return new byte[] { 0x01, 0x20, 0x70, 0x47 };
            case "x86": case "x86_64": return new byte[] { (byte) 0xb8, 0x01, 0x00, 0x00, 0x00, (byte) 0xc3 };
            default: return null;
        }
    }

    private static boolean same(ByteBuffer library, int at, byte[] expected) {
        for (int i = 0; i < expected.length; i++) if (library.get(at + i) != expected[i]) return false;
        return true;
    }

    private static Set<Integer> targets(ByteBuffer library, int size, String abi) {
        var found = new LinkedHashSet<Integer>();
        switch (abi) {
            case "arm64-v8a": arm64Targets(library, size, found); break;
            case "armeabi-v7a": armTargets(library, size, found); break;
            case "x86": case "x86_64": x86Targets(library, size, "x86_64".equals(abi), found); break;
            default: break;
        }
        return found;
    }

    /** {@code and w8, w0, #0xff; cmp w8, #1; cset w0, eq} after the call that reads the access state. */
    private static final int[] CHECK = { 0x12001c08, 0x7100051f, 0x1a9f17e0 };
    private static final int COMPARE = 0xff20fc1f;
    private static final int COMPARE_TWO = 0xf100081f;
    private static final int COMPARE_NEGATIVE_ONE = 0xb100041f;
    private static final int MOV_ZERO_TWO = 0x52800040;
    private static final int RETURN = 0xd65f03c0;
    private static final int WINDOW = 24;

    private static void arm64Targets(ByteBuffer library, int size, Set<Integer> found) {
        for (int at = 4; at + 12 <= size; at += 4) {
            if (library.getInt(at) != CHECK[0] || library.getInt(at + 4) != CHECK[1]
                || library.getInt(at + 8) != CHECK[2]) continue;
            int call = library.getInt(at - 4);
            if (call >>> 26 != 0x25) continue;
            int offset = call & 0x03ffffff;
            if ((offset & 0x02000000) != 0) offset -= 0x04000000;
            int reached = at - 4 + (offset << 2);
            if (reached < 0 || reached + WINDOW * 4 > size) continue;
            if (stateFunction(library, reached, size)) found.add(reached);
        }
    }

    /**
     * The callee answers 2 where its state checks short-circuit and otherwise falls through to the grant lookup.
     * Newer clients add state checks, so the refusal is reached through the comparisons' branches, not by position.
     */
    private static boolean stateFunction(ByteBuffer library, int at, int size) {
        boolean comparedTwo = false, comparedNegativeOne = false;
        for (int i = 0; i < WINDOW; i++) {
            int word = library.getInt(at + i * 4);
            if ((word & COMPARE) == COMPARE_TWO) comparedTwo = true;
            else if ((word & COMPARE) == COMPARE_NEGATIVE_ONE) comparedNegativeOne = true;
        }
        if (!comparedTwo || !comparedNegativeOne) return false;
        for (int i = 0; i < WINDOW; i++) {
            int word = library.getInt(at + i * 4);
            if (refuses(library, at + i * 4, size) || refuses(library, branchTarget(word, at + i * 4), size))
                return true;
        }
        return false;
    }

    /** Whether the branch target is the {@code mov w0, #2; ret} refusal. */
    private static boolean refuses(ByteBuffer library, int at, int size) {
        return at >= 0 && at + 8 <= size && library.getInt(at) == MOV_ZERO_TWO && library.getInt(at + 4) == RETURN;
    }

    /** Where a conditional branch word at {@code pc} goes, or -1 when it is not one. */
    private static int branchTarget(int word, int pc) {
        int bits;
        if ((word & 0xff000010) == 0x54000000) bits = 19;
        else if ((word & 0x7e000000) == 0x34000000) bits = 19;
        else if ((word & 0x7e000000) == 0x36000000) bits = 14;
        else return -1;
        int offset = (word >> 5) & ((1 << bits) - 1);
        if ((offset & (1 << (bits - 1))) != 0) offset -= 1 << bits;
        return pc + (offset << 2);
    }

    /** {@code cmp al, 1; sete al} (or {@code cmp eax, 1}) directly after the call. */
    private static void x86Targets(ByteBuffer library, int size, boolean is64, Set<Integer> found) {
        for (int at = 0; at + 3 <= size; at++) {
            if ((library.get(at) & 0xff) != 0x0f || (library.get(at + 1) & 0xff) != 0x94
                || (library.get(at + 2) & 0xff) != 0xc0) continue;
            int compared = -1;
            if (at >= 2 && (library.get(at - 2) & 0xff) == 0x3c && (library.get(at - 1) & 0xff) == 0x01)
                compared = at - 2;
            else if (at >= 3 && (library.get(at - 3) & 0xff) == 0x83 && (library.get(at - 2) & 0xff) == 0xf8
                && (library.get(at - 1) & 0xff) == 0x01) compared = at - 3;
            if (compared < 5 || (library.get(compared - 5) & 0xff) != 0xe8) continue;
            int reached = compared + library.getInt(compared - 4);
            if (reached <= 0 || reached >= size) continue;
            if (x86StateFunction(library, reached, size, is64)) found.add(reached);
        }
    }

    /** {@code cmp [self+A], 2}, {@code cmp [self+B], -1} and {@code cmp byte [self+C], 0} in the state function. */
    private static boolean x86StateFunction(ByteBuffer library, int base, int size, boolean is64) {
        int end = Math.min(base + 96, size);
        var first = new int[1];
        var second = new int[1];
        var third = new int[1];
        for (int a = base; a < end; a++) {
            int afterFirst = comparedField(library, a, size, 2, is64, first);
            if (afterFirst < 0) continue;
            for (int b = afterFirst; b < Math.min(afterFirst + 12, end); b++) {
                int afterSecond = comparedField(library, b, size, -1, is64, second);
                if (afterSecond < 0 || second[0] == first[0]) continue;
                for (int c = afterSecond; c < Math.min(afterSecond + 12, end); c++) {
                    int afterThird = comparedByteZero(library, c, size, is64, third);
                    if (afterThird > 0 && third[0] != first[0] && third[0] != second[0]) return true;
                }
            }
        }
        return false;
    }

    /** The byte after {@code [REX] 83 /7 [base+disp32] imm8} at {@code at}, or -1 when it is not such a compare. */
    private static int comparedField(ByteBuffer library, int at, int size, int imm, boolean is64, int[] disp) {
        int p = skipRex(library, at, size, is64);
        if (p < 0 || p + 7 > size) return -1;
        int modrm = library.get(p + 1) & 0xff;
        if ((modrm >> 6) != 2 || ((modrm >> 3) & 7) != 7) return -1;
        int op = library.get(p) & 0xff;
        if (op == 0x81) {
            if (p + 10 > size || library.getInt(p + 6) != imm) return -1;
            disp[0] = library.getInt(p + 2);
            return p + 10;
        }
        if (op != 0x83) return -1;
        if ((library.get(p + 6) & 0xff) != (imm & 0xff)) return -1;
        disp[0] = library.getInt(p + 2);
        return p + 7;
    }

    /** The byte after {@code [REX] 80 /7 [base+disp32] 0} at {@code at}, or -1. */
    private static int comparedByteZero(ByteBuffer library, int at, int size, boolean is64, int[] disp) {
        int p = skipRex(library, at, size, is64);
        if (p < 0 || p + 7 > size) return -1;
        if ((library.get(p) & 0xff) != 0x80) return -1;
        int modrm = library.get(p + 1) & 0xff;
        if ((modrm >> 6) != 2 || ((modrm >> 3) & 7) != 7) return -1;
        if ((library.get(p + 6) & 0xff) != 0) return -1;
        disp[0] = library.getInt(p + 2);
        return p + 7;
    }

    private static int skipRex(ByteBuffer library, int at, int size, boolean is64) {
        if (!is64 || at >= size) return at;
        int first = library.get(at) & 0xff;
        return first == 0x48 || first == 0x49 || first == 0x4c || first == 0x4d ? at + 1 : at;
    }

    /**
     * Phoenix's experiment name. On ARM32 the access state is not compared against 2, the frame is not pushed first
     * and the field offsets moved, so none of the shapes above match; the one stable anchor is the experiment table
     * entry for this name, which the gate is the only reachable reader of.
     */
    private static final byte[] EXPERIMENT = "2026-11-phoenix-app-access".getBytes(StandardCharsets.US_ASCII);
    /** Experiment records are {@code (name, name length, id, ...)} at a fixed stride. */
    private static final int RECORD = 20;
    private static final int RECORDS_PER_TABLE = 64;

    /**
     * ARM32: the name, the record that describes it, a PC-relative reference to that record's table, and the function
     * containing the reference — which must be the only one and must answer 2 when it refuses.
     */
    private static void armTargets(ByteBuffer library, int size, Set<Integer> found) {
        if (library.get(4) != 1 || size < 0x34) return;
        Set<Integer> records = armRecords(library, size);
        if (records.isEmpty()) return;
        int[] functions = armFunctions(library, size);
        if (functions.length == 0) return;
        var reached = new LinkedHashSet<Integer>();
        for (int at = 0; at + 6 <= size; at += 2) {
            int table = armTableReference(library, size, at);
            if (table < 0) continue;
            for (int record : records) {
                if (record < table || record >= table + RECORD * RECORDS_PER_TABLE) continue;
                if ((record - table) % RECORD != 0) continue;
                int function = armContaining(functions, at);
                if (function >= 0 && armRefusesWithTwo(library, function, size)) reached.add(function);
            }
        }
        if (reached.size() == 1) found.addAll(reached);
    }

    /** The records that hold this experiment's name: its address and length, side by side. */
    private static Set<Integer> armRecords(ByteBuffer library, int size) {
        var names = new LinkedHashSet<Integer>();
        for (int at = indexOf(library, size, EXPERIMENT, 0); at >= 0;
             at = indexOf(library, size, EXPERIMENT, at + 1)) {
            int address = armAddress(library, size, at);
            if (address >= 0) names.add(address);
        }
        var records = new LinkedHashSet<Integer>();
        if (names.isEmpty()) return records;
        for (int candidate = 0; candidate + 8 <= size; candidate++) {
            if (library.getInt(candidate + 4) != EXPERIMENT.length) continue;
            if (names.contains(library.getInt(candidate))) records.add(candidate);
        }
        return records;
    }

    /** Where a {@code ldr rT, [pc, #imm]; add rT, pc} pair points, or -1 when {@code at} is not such a pair. */
    private static int armTableReference(ByteBuffer library, int size, int at) {
        if ((library.get(at + 1) & 0xf8) != 0x48) return -1;
        int register = library.get(at + 1) & 0x07;
        int literal = ((at + 4) & ~3) + (library.get(at) & 0xff) * 4;
        if (literal + 4 > size) return -1;
        for (int add = at + 2; add + 2 <= Math.min(at + 16, size); add += 2) {
            int word = library.getShort(add) & 0xffff;
            if ((word & 0xff80) != 0x4400 || ((word >> 3) & 0xf) != 0xf) continue;
            if ((((word >> 4) & 0x8) | (word & 0x7)) != register) continue;
            return add + 4 + library.getInt(literal);
        }
        return -1;
    }

    /** The function that contains {@code at}: the closest {@code .ARM.exidx} start at or before it. */
    private static int armContaining(int[] functions, int at) {
        int low = 0, high = functions.length - 1, best = -1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            if (functions[middle] <= at) {
                best = functions[middle];
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return best;
    }

    /** Whether the function answers 2 where it refuses, which is how the access state reports an unknown grant. */
    private static boolean armRefusesWithTwo(ByteBuffer library, int function, int size) {
        int end = Math.min(function + 96, size);
        for (int at = function; at + 4 <= end; at += 2) {
            if ((library.getShort(at) & 0xffff) != 0x2002) continue;
            for (int ret = at + 2; ret + 2 <= Math.min(at + 10, end); ret += 2) {
                if ((library.getShort(ret) & 0xffff) == 0x4770) return true;
            }
        }
        return false;
    }

    /** Every function start recorded in {@code .ARM.exidx}, ascending. */
    private static int[] armFunctions(ByteBuffer library, int size) {
        int table = library.getInt(0x1c);
        int count = library.getShort(0x2c) & 0xffff;
        int entry = library.getShort(0x2a) & 0xffff;
        var starts = new int[256];
        int known = 0;
        for (int i = 0; i < count; i++) {
            int at = table + i * entry;
            if (at + 32 > size || library.getInt(at) != 0x70000001) continue;
            int address = library.getInt(at + 8);
            int length = library.getInt(at + 16);
            int offset = armOffset(library, size, address);
            if (offset < 0) continue;
            for (int record = 0; record + 8 <= length; record += 8) {
                int word = library.getInt(offset + record);
                if (word == 1) continue;
                int relative = word & 0x7fffffff;
                if ((relative & 0x40000000) != 0) relative -= 0x80000000;
                if (known == starts.length) starts = java.util.Arrays.copyOf(starts, known * 2);
                starts[known++] = address + record + relative;
            }
        }
        int[] sorted = java.util.Arrays.copyOf(starts, known);
        java.util.Arrays.sort(sorted);
        return sorted;
    }

    /** The virtual address of a file offset, from the segment that contains it. */
    private static int armAddress(ByteBuffer library, int size, int fileOffset) {
        int table = library.getInt(0x1c);
        int count = library.getShort(0x2c) & 0xffff;
        int entry = library.getShort(0x2a) & 0xffff;
        for (int i = 0; i < count; i++) {
            int at = table + i * entry;
            if (at + 20 > size || library.getInt(at) != 1) continue;
            int offset = library.getInt(at + 4);
            if (fileOffset < offset || fileOffset >= offset + library.getInt(at + 16)) continue;
            return library.getInt(at + 8) + (fileOffset - offset);
        }
        return -1;
    }

    /** The file offset of a virtual address, from the segment that contains it. */
    private static int armOffset(ByteBuffer library, int size, int address) {
        int table = library.getInt(0x1c);
        int count = library.getShort(0x2c) & 0xffff;
        int entry = library.getShort(0x2a) & 0xffff;
        for (int i = 0; i < count; i++) {
            int at = table + i * entry;
            if (at + 20 > size || library.getInt(at) != 1) continue;
            int vaddr = library.getInt(at + 8);
            if (address < vaddr || address >= vaddr + library.getInt(at + 16)) continue;
            return library.getInt(at + 4) + (address - vaddr);
        }
        return -1;
    }

    private static int indexOf(ByteBuffer library, int size, byte[] needle, int from) {
        outer:
        for (int at = Math.max(0, from); at + needle.length <= size; at++) {
            for (int i = 0; i < needle.length; i++) {
                if (library.get(at + i) != needle[i]) continue outer;
            }
            return at;
        }
        return -1;
    }

    private static int checksum(ByteBuffer library) {
        var view = library.duplicate();
        view.position(0);
        var crc = new CRC32();
        crc.update(view);
        return (int) crc.getValue();
    }

    private static void writeInt(FileChannel channel, long at, int value) throws IOException {
        var bytes = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value);
        bytes.flip();
        while (bytes.hasRemaining()) channel.write(bytes, at + bytes.position());
    }

    private static final class Entry {
        String abi;
        long localHeader;
        long data;
        long size;
        long central;
        int method;
        int flags;
    }

    /** Every {@code lib/<abi>/liblibdiscord_wasm_host.so} the archive carries, in central-directory order. */
    private static List<Entry> entries(FileChannel channel) throws IOException {
        long length = channel.size();
        int tail = (int) Math.min(length, 0x10000);
        var end = ByteBuffer.allocate(tail).order(ByteOrder.LITTLE_ENDIAN);
        read(channel, end, length - tail);
        int eocd = -1;
        for (int at = tail - 22; at >= 0; at--) if (end.getInt(at) == 0x06054b50) { eocd = at; break; }
        if (eocd < 0) throw new IOException("Not a ZIP archive.");
        long directory = end.getInt(eocd + 16) & 0xffffffffL;
        long directorySize = end.getInt(eocd + 12) & 0xffffffffL;
        if (directorySize > 1 << 25) throw new IOException("APK directory is too large.");
        var records = ByteBuffer.allocate((int) directorySize).order(ByteOrder.LITTLE_ENDIAN);
        read(channel, records, directory);
        var found = new ArrayList<Entry>();
        for (int at = 0; at + 46 <= directorySize; ) {
            if (records.getInt(at) != 0x02014b50) break;
            int nameLength = records.getShort(at + 28) & 0xffff;
            int extraLength = records.getShort(at + 30) & 0xffff;
            int commentLength = records.getShort(at + 32) & 0xffff;
            if (at + 46 + nameLength > directorySize) throw new IOException("APK directory is truncated.");
            byte[] raw = new byte[nameLength];
            for (int i = 0; i < nameLength; i++) raw[i] = records.get(at + 46 + i);
            String abi = abi(new String(raw, StandardCharsets.UTF_8));
            if (abi != null) {
                var entry = new Entry();
                entry.abi = abi;
                entry.method = records.getShort(at + 10) & 0xffff;
                entry.flags = records.getShort(at + 8) & 0xffff;
                entry.size = records.getInt(at + 20) & 0xffffffffL;
                entry.central = directory + at;
                entry.localHeader = records.getInt(at + 42) & 0xffffffffL;
                var local = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN);
                read(channel, local, entry.localHeader);
                if (local.getInt(0) != 0x04034b50) throw new IOException("APK entry is damaged.");
                entry.data = entry.localHeader + 30 + (local.getShort(26) & 0xffff) + (local.getShort(28) & 0xffff);
                found.add(entry);
            }
            at += 46 + nameLength + extraLength + commentLength;
        }
        return found;
    }

    /** The ABI of a Phoenix client library entry, or null for anything else. */
    private static String abi(String name) {
        if (!name.startsWith("lib/")) return null;
        for (String library : LIBRARIES) {
            if (!name.endsWith("/" + library)) continue;
            String abi = name.substring(4, name.length() - library.length() - 1);
            return abi.indexOf('/') < 0 && !abi.isEmpty() ? abi : null;
        }
        return null;
    }

    private static void read(FileChannel channel, ByteBuffer into, long at) throws IOException {
        while (into.hasRemaining()) {
            int count = channel.read(into, at + into.position());
            if (count < 0) throw new IOException("APK is truncated.");
        }
        into.position(0);
    }
}
