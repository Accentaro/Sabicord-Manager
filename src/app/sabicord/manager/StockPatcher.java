package app.sabicord.manager;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;
import org.lsposed.patch.ApkPatcher;
import org.lsposed.patch.PatchSpec;
import org.lsposed.patch.util.Logger;

final class StockPatcher {
    static final String DISCORD = "com.discord";
    static final List<String> DISCORD_PACKAGES = List.of(DISCORD, "com.discord.phoenix");
    private static final long BUILD = 357200;
    static final int MAX_APKS = 64;
    private static final String TEST_APK = "f79fe8a8e3c9ae6701a6d4a729c62e696d7b9060ec8fc5fcefa810e5b468b271";
    private static final String TEST_CERT = "c282529083ca227da1329df37cf1525fac9e9733945161034605c20b883f8d9f";
    private static final long APK_LIMIT = 512L * 1024L * 1024L;
    private static final String DISCORD_CERT = "3c39d23cf9367849a5c699395647fe0e5bfea5a1f1f40d8c717ddc70f8bfa113";
    private static final String INSTALL_KEY = "sabicord-manager-installation";
    private static final Map<String, String> SPLITS = Map.of(
        "1f3876502a004bbc7533bd21cf6b724350b191d92d4e3eb907f0a80db7ee9922", "base.apk",
        "51b92e03be15e94bbd5c3fcda5f38a3adfed29b47d36cedcbcfbddb3f2575381", "config.arm64_v8a.apk",
        "a72f862486a0f0b7b0b0a15b2eca9b90ac204f2df370d949cdb841cb2c37510a", "config.x86_64.apk",
        "921826907f170177ba77d4fcd65696fb5d08ec7399642c568a41a441547d8ed3", "config.en.apk",
        "509ccd11e8096ea8b8f9016c424e36f8b47e2614b4a7e9eb11f186af00b9a42e", "config.xxhdpi.apk"
    );
    private final Context context;
    private Path previous;

    private final java.util.function.Consumer<String> report;
    StockPatcher(Context context, java.util.function.Consumer<String> report) {
        this.context = context.getApplicationContext();
        this.report = report;
    }

    private static final String MODULE = "assets/lspatch/modules/app.sabicord.apk";

    String installedDigest() throws Exception {
        for (String id : new String[]{DISCORD, "app.sabicord.client", "com.discord.phoenix"}) try {
            var app = context.getPackageManager().getApplicationInfo(id, 0);
            try (var zip = new ZipFile(app.sourceDir)) {
                var entry = zip.getEntry(MODULE);
                if (entry == null) continue;
                try (var in = zip.getInputStream(entry)) { return digest(in); }
            }
        } catch (PackageManager.NameNotFoundException absent) { continue; }
        return null;
    }

    boolean ownsInstallation() throws java.security.GeneralSecurityException, IOException {
        return ownsInstallation(DISCORD);
    }

    boolean ownsInstallation(String packageName) throws java.security.GeneralSecurityException, IOException {
        var keys = KeyStore.getInstance("AndroidKeyStore");
        keys.load(null);
        var cert = keys.getCertificate(INSTALL_KEY);
        return cert != null && context.getPackageManager().hasSigningCertificate(packageName,
            cert.getEncoded(), PackageManager.CERT_INPUT_RAW_X509);
    }

    List<android.content.pm.PackageInfo> installedDiscord() {
        var apps = new ArrayList<android.content.pm.PackageInfo>();
        for (String name : DISCORD_PACKAGES) {
            try { apps.add(context.getPackageManager().getPackageInfo(name, 0)); }
            catch (PackageManager.NameNotFoundException absent) { continue; }
        }
        return apps;
    }

    List<File> patchInstalled(android.content.pm.ApplicationInfo app, Path module, LoaderRelease release) throws Exception {
        var paths = new ArrayList<Path>();
        paths.add(Path.of(app.sourceDir));
        if (app.splitSourceDirs != null) for (String split : app.splitSourceDirs) paths.add(Path.of(split));
        return stage(paths.size(), null, module, paths, false, release);
    }

    List<File> update(Path module, LoaderRelease release) throws Exception {
        var app = context.getPackageManager().getApplicationInfo(DISCORD, 0);
        try (var zip = new ZipFile(app.sourceDir)) {
            var original = zip.getEntry("assets/lspatch/origin.apk");
            if (original == null || zip.getEntry(MODULE) == null) throw new IOException("Cannot locate the original Discord APK.");
            return stage(1, index -> zip.getInputStream(original), module, List.of(), true, release);
        }
    }

    List<File> patchFiles(List<Uri> files, Path module, LoaderRelease release) throws Exception {
        if (files.size() == 1) {
            var archive = Files.createTempFile(context.getCacheDir().toPath(), "selection-", ".zip");
            try {
                try (var in = context.getContentResolver().openInputStream(files.get(0)); var out = Files.newOutputStream(archive)) {
                    if (in == null) throw new IOException("Cannot read selection.");
                    copy(in, out, APK_LIMIT);
                }
                try (var zip = new ZipFile(archive.toFile())) {
                    if (zip.getEntry("AndroidManifest.xml") != null)
                        return stage(1, null, module, List.of(archive), false, release);
                    var entries = zip.stream().filter(e -> !e.isDirectory() && e.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".apk"))
                        .limit(MAX_APKS + 1).collect(java.util.stream.Collectors.toList());
                    return stage(entries.size(), index -> zip.getInputStream(entries.get(index)), module, List.of(), false, release);
                }
            } finally { Files.deleteIfExists(archive); }
        }
        return stage(files.size(), index -> context.getContentResolver().openInputStream(files.get(index)), module, List.of(), false, release);
    }

    private interface Input { InputStream open(int index) throws IOException; }

    boolean anyBuild() {
        return context.getSharedPreferences("manager", 0).getBoolean("anyBuild", false);
    }

    private static String splitFileName(java.nio.ByteBuffer manifest) throws Exception {
        var parser = new com.android.apksig.internal.apk.AndroidBinXmlParser(manifest);
        while (parser.next() != parser.EVENT_END_DOCUMENT) {
            if (parser.getEventType() != parser.EVENT_START_ELEMENT) continue;
            if (!"manifest".equals(parser.getName())) throw new IOException("Invalid APK manifest.");
            for (int i = 0; i < parser.getAttributeCount(); i++) {
                if (!"split".equals(parser.getAttributeName(i)) || !parser.getAttributeNamespace(i).isEmpty()) continue;
                String split = parser.getAttributeStringValue(i);
                if (!split.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,180}")) throw new IOException("Invalid split name.");
                return "split-" + split + ".apk";
            }
            return "base.apk";
        }
        throw new IOException("Missing APK manifest.");
    }

    private static boolean containsArm64Phoenix(Path apk) throws IOException {
        try (var zip = new ZipFile(apk.toFile())) {
            return zip.getEntry("lib/arm64-v8a/liblibdiscord_wasm_host.so") != null;
        }
    }

    private static boolean anyArm64Phoenix(java.util.Collection<Path> apks) throws IOException {
        for (var apk : apks) if (containsArm64Phoenix(apk)) return true;
        return false;
    }

    private static boolean installedArm64Phoenix(android.content.pm.ApplicationInfo app) throws IOException {
        if (containsArm64Phoenix(Path.of(app.sourceDir))) return true;
        if (app.splitSourceDirs != null) for (String split : app.splitSourceDirs) {
            if (containsArm64Phoenix(Path.of(split))) return true;
        }
        return false;
    }

    boolean canReuseBase(LoaderRelease release) throws Exception {
        var app = context.getPackageManager().getPackageInfo(DISCORD, 0);
        if (!release.supports(app.getLongVersionCode())) return false;
        if (release.requiresPhoenixArm64(app.getLongVersionCode()) && !installedArm64Phoenix(app.applicationInfo)) return false;
        try (var zip = new ZipFile(app.applicationInfo.sourceDir)) {
            return zip.getEntry("assets/lspatch/origin.apk") != null;
        }
    }

    private List<File> stage(int count, Input sources, Path releaseModule, List<Path> staged,
                             boolean updating, LoaderRelease release) throws Exception {
        boolean any = anyBuild() || release.builds.length() != 1 || !release.supports(BUILD);
        if (count < 1 || count > MAX_APKS) throw new IOException("Choose one APK or one complete split set.");
        if (!any && count != 1 && count != 4) throw new IOException("Choose one standalone APK or all four pinned splits.");
        var work = Files.createTempDirectory(context.getCacheDir().toPath(), "patch-");
        boolean complete = false;
        try {
            var files = new LinkedHashMap<String, Path>();
            Long version = null;
            String packageName = null;
            for (int i = 0; i < count; i++) {
                Path input = staged.isEmpty() ? work.resolve("input-" + i + ".apk") : staged.get(i);
                if (staged.isEmpty()) {
                    try (var in = sources.open(i); var out = Files.newOutputStream(input)) {
                        if (in == null) throw new IOException("Cannot read the selected APK.");
                        copy(in, out, APK_LIMIT);
                    }
                } else {
                    if (Files.size(input) > APK_LIMIT) throw new IOException("APK exceeds the size limit.");
                    input = Files.copy(input, work.resolve("input-" + i + ".apk"));
                }
                String name = count == 1 ? "base.apk" : any ? null : SPLITS.get(digest(input));
                if (any && count > 1) {
                    try (var file = new java.io.RandomAccessFile(input.toFile(), "r")) {
                        var manifest = com.android.apksig.apk.ApkUtils.getAndroidManifest(com.android.apksig.util.DataSources.asDataSource(file));
                        String candidate = com.android.apksig.apk.ApkUtils.getPackageNameFromBinaryAndroidManifest(manifest.duplicate());
                        if (!DISCORD_PACKAGES.contains(candidate) || packageName != null && !packageName.equals(candidate))
                            throw new IOException("Every split must belong to the same Discord app.");
                        packageName = candidate;
                        long code = com.android.apksig.apk.ApkUtils.getLongVersionCodeFromBinaryAndroidManifest(manifest.duplicate());
                        if (version != null && version != code) throw new IOException("Splits belong to different builds.");
                        version = code;
                        name = splitFileName(manifest);
                    }
                    if (!name.equals("base.apk")) verify(input, DISCORD_CERT);
                }
                if (name == null || files.put(name, input) != null) {
                    throw new IOException("The selection contains an unknown or duplicate split for build " + BUILD + ".");
                }
            }
            Path base = files.remove("base.apk");
            if (base == null || !any && count == 4 && (!files.containsKey("config.en.apk") || !files.containsKey("config.xxhdpi.apk")
                    || !(files.containsKey("config.arm64_v8a.apk") ^ files.containsKey("config.x86_64.apk")))) {
                throw new IOException("This is an incomplete Discord split set.");
            }
            var metadata = context.getPackageManager().getPackageArchiveInfo(base.toString(), 0);
            if (metadata == null || !DISCORD_PACKAGES.contains(metadata.packageName)) throw new IOException("Choose a Discord APK.");
            if (!release.supports(metadata.getLongVersionCode())) {
                throw new IOException("This Discord build is not supported by the published loader.");
            }
            boolean x86Host = android.os.Build.SUPPORTED_ABIS[0].equals("x86_64");
            boolean arm64Set = updating ? installedArm64Phoenix(context.getPackageManager().getApplicationInfo(DISCORD, 0))
                : containsArm64Phoenix(base) || anyArm64Phoenix(files.values());
            boolean phoenixArm64 = release.requiresPhoenixArm64(metadata.getLongVersionCode());
            if (phoenixArm64 && !arm64Set && !anyBuild()) {
                throw new IOException("Phoenix requires the ARM64 APK or config.arm64_v8a.apk in your split set.");
            }
            if (count == 1 && !updating) try (var zip = new ZipFile(base.toFile())) {
                if (zip.stream().noneMatch(entry -> entry.getName().matches("lib/(arm64-v8a|x86_64)/.+\\.so"))) {
                    throw new IOException("This APK needs its native-library and resource splits.");
                }
            }
            boolean testFile = anyBuild() && count == 1 && metadata.getLongVersionCode() == 358200 && TEST_APK.equals(digest(base));
            verify(base, testFile ? TEST_CERT : DISCORD_CERT);
            report.accept("Injecting Sabicord");
            var module = releaseModule == null ? work.resolve("module.apk") : releaseModule;
            if (releaseModule == null) asset("module.apk", module);
            var scratch = Files.createDirectory(work.resolve("lspatch"));
            var spec = new PatchSpec.Builder().apk(base.toFile()).module(module.toFile()).sigBypassLevel(0)
                .outputDir(scratch.toFile());
            // ARM64 native translation on an x86 emulator requires extracted libraries.
            if (x86Host && arm64Set) {
                spec.manifestOverrides(org.lsposed.patch.ManifestOverrides.builder().extractNativeLibs(true).build());
            }
            var errors = new ArrayList<String>();
            var patched = new ApkPatcher(new Logger() {
                @Override public void d(String message) { android.util.Log.d("SabicordPatcher", message); }
                @Override public void i(String message) { android.util.Log.i("SabicordPatcher", message); }
                @Override public void e(String message) { errors.add(message); }
            }, spec.build()).patch();
            if (patched.size() != 1 || !errors.isEmpty()) throw new IOException("Patcher failed. " + String.join(" ", errors));
            report.accept("Checking embedded loader");
            try (var zip = new ZipFile(patched.get(0))) {
                var entry = zip.getEntry("assets/lspatch/modules/app.sabicord.apk");
                if (entry == null) throw new IOException("The patched base is missing its Sabicord module.");
                try (var in = zip.getInputStream(entry)) {
                    if (!digest(module).equals(digest(in))) throw new IOException("The embedded Sabicord module changed.");
                }
            }

            var signer = installationSigner();
            String certificate = hex(MessageDigest.getInstance("SHA-256").digest(signer.getCertificates().get(0).getEncoded()));
            var output = Files.createDirectory(work.resolve("signed"));
            var result = new ArrayList<File>();
            var patchedBase = patched.get(0).toPath();
            report.accept("Unlocking Phoenix");
            var gates = PhoenixAccess.unlock(patchedBase);
            for (var split : files.values()) {
                for (var gate : PhoenixAccess.unlock(split).entrySet()) {
                    gates.merge(gate.getKey(), gate.getValue(), PhoenixAccess::mergeOutcome);
                }
            }
            for (var gate : gates.entrySet()) {
                if (gate.getValue() == PhoenixAccess.Gate.UNSUPPORTED) warnGate(gate.getKey());
            }
            boolean clientOpened = gates.containsValue(PhoenixAccess.Gate.OPENED);
            boolean openClient = clientOpened || gates.containsValue(PhoenixAccess.Gate.ALREADY_OPEN);
            report.accept("Signing installation files");
            if (clientOpened) {
                result.add(sign(patchedBase, output.resolve("base.apk"), signer, certificate));
            } else {
                verify(patchedBase, certificate);
                result.add(Files.move(patchedBase, output.resolve("base.apk")).toFile());
            }
            for (var split : files.entrySet()) {
                // A split whose client could not be unlocked would still gate Phoenix on the ABIs that load it, so it
                // is left out while another unlocked ABI remains available for this device.
                if (openClient && unpatched(split.getKey(), gates)) continue;
                result.add(sign(split.getValue(), output.resolve(split.getKey()), signer, certificate));
            }
            complete = true;
            clear(previous);
            previous = work;
            return result;
        } finally {
            com.android.tools.build.apkzlib.zip.NestedLinkBatch.clear();
            if (!complete) clear(work);
        }
    }

    private static void warnGate(String abi) {
        android.util.Log.w("SabicordManager", "Phoenix's account gate was not recognised in the " + abi + " client");
    }

    /** Whether this split carries an ABI whose client library could not be unlocked. */
    private static boolean unpatched(String split, Map<String, PhoenixAccess.Gate> gates) {
        String abi = abi(split);
        return abi != null && gates.get(abi) == PhoenixAccess.Gate.UNSUPPORTED;
    }

    private static String abi(String split) {
        if (split == null || !split.startsWith("split-config.") || !split.endsWith(".apk")) return null;
        String name = split.substring("split-config.".length(), split.length() - ".apk".length());
        if ("arm64_v8a".equals(name)) return "arm64-v8a";
        if ("armeabi_v7a".equals(name)) return "armeabi-v7a";
        if ("x86_64".equals(name)) return "x86_64";
        if ("x86".equals(name)) return "x86";
        return null;
    }

    private static File sign(Path input, Path output, ApkSigner.SignerConfig signer, String certificate) throws Exception {
        new ApkSigner.Builder(List.of(signer)).setInputApk(input.toFile()).setOutputApk(output.toFile())
            .setMinSdkVersion(28).setV1SigningEnabled(false).setV2SigningEnabled(true).setV3SigningEnabled(false).build().sign();
        verify(output, certificate);
        return output.toFile();
    }

    static ApkSigner.SignerConfig installationSigner() throws Exception {
        var store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(INSTALL_KEY)) {
            var generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
            generator.initialize(new KeyGenParameterSpec.Builder(INSTALL_KEY,
                    KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                .setKeySize(2048).setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS).build());
            generator.generateKeyPair();
        }
        return new ApkSigner.SignerConfig.Builder(INSTALL_KEY, (PrivateKey) store.getKey(INSTALL_KEY, null),
            List.of((X509Certificate) store.getCertificate(INSTALL_KEY))).build();
    }

    private static void verify(Path apk, String expected) throws Exception {
        var verified = new ApkVerifier.Builder(apk.toFile()).setMinCheckedPlatformVersion(28).build().verify();
        var certificates = verified.getSignerCertificates();
        if (!verified.isVerified() || certificates.size() != 1 || !expected.equals(hex(
                MessageDigest.getInstance("SHA-256").digest(certificates.get(0).getEncoded())))) {
            throw new IOException("APK signature could not be verified. " + apk.getFileName());
        }
    }

    private void asset(String name, Path output) throws IOException {
        try (var in = context.getAssets().open(name); var out = Files.newOutputStream(output)) { copy(in, out, APK_LIMIT); }
    }

    static void copy(InputStream input, OutputStream output, long limit) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        for (int n; (n = input.read(buffer)) != -1;) {
            if (n > limit) throw new IOException("APK exceeds the size limit.");
            output.write(buffer, 0, n);
            limit -= n;
        }
    }

    static String digest(Path path) throws Exception {
        try (var input = Files.newInputStream(path)) { return digest(input); }
    }

    private static String digest(InputStream input) throws Exception {
        var sha = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[64 * 1024];
        for (int n; (n = input.read(buffer)) != -1;) sha.update(buffer, 0, n);
        return hex(sha.digest());
    }

    private static String hex(byte[] bytes) {
        var text = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) text.append(Character.forDigit((value & 255) >>> 4, 16)).append(Character.forDigit(value & 15, 16));
        return text.toString();
    }

    private static void clear(Path root) {
        if (root == null) return;
        try (var files = Files.walk(root)) {
            for (var file : files.sorted(java.util.Comparator.reverseOrder()).toArray(Path[]::new)) Files.deleteIfExists(file);
        } catch (IOException error) {
            android.util.Log.w("SabicordManager", "Could not clean patch cache", error);
        }
    }
}
