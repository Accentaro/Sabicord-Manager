package com.android.tools.build.apkzlib.zip;

import com.google.common.collect.ImmutableList;
import java.io.IOException;

public final class NestedLinkBatch {
    private static final ThreadLocal<NestedLinkBatch> pending = new ThreadLocal<>();
    private final StoredEntry origin;
    private final ImmutableList.Builder<ExtraField.Segment> segments;

    private NestedLinkBatch(StoredEntry origin) throws IOException {
        this.origin = origin;
        segments = ImmutableList.<ExtraField.Segment>builder().addAll(origin.getLocalExtra().getSegments());
    }

    public static void add(StoredEntry origin, StoredEntry link) throws IOException {
        var batch = pending.get();
        if (batch == null) {
            batch = new NestedLinkBatch(origin);
            pending.set(batch);
        }
        if (batch.origin != origin) throw new IOException("Unexpected second nested APK.");
        batch.segments.add(new ExtraField.LinkingEntrySegment(link));
    }

    public static StoredEntry flush() throws IOException {
        var batch = pending.get();
        clear();
        if (batch == null) return null;
        batch.origin.setLocalExtraNoNotify(new ExtraField(batch.segments.build()));
        return batch.origin;
    }

    public static void clear() { pending.remove(); }
}
