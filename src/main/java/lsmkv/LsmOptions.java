package lsmkv;

/** Engine settings. Use defaults() and the withX methods to change one at a time. */
public record LsmOptions(boolean syncOnWrite, long memtableBytes, int compactionTrigger, int bloomBitsPerKey) {
    public static final int DEFAULT_BLOOM_BITS_PER_KEY = 10;

    public LsmOptions {
        if (memtableBytes <= 0) {
            throw new IllegalArgumentException("memtableBytes must be > 0");
        }
        if (compactionTrigger < 2) {
            throw new IllegalArgumentException("compactionTrigger must be >= 2");
        }
        if (bloomBitsPerKey < 0) {
            throw new IllegalArgumentException("bloomBitsPerKey must be >= 0 (0 disables the filter)");
        }
    }

    public static LsmOptions defaults() {
        return new LsmOptions(false, 4L * 1024 * 1024, 4, DEFAULT_BLOOM_BITS_PER_KEY);
    }

    public LsmOptions withSyncOnWrite(boolean v) {
        return new LsmOptions(v, memtableBytes, compactionTrigger, bloomBitsPerKey);
    }

    public LsmOptions withMemtableBytes(long v) {
        return new LsmOptions(syncOnWrite, v, compactionTrigger, bloomBitsPerKey);
    }

    public LsmOptions withCompactionTrigger(int v) {
        return new LsmOptions(syncOnWrite, memtableBytes, v, bloomBitsPerKey);
    }

    public LsmOptions withBloomBitsPerKey(int v) {
        return new LsmOptions(syncOnWrite, memtableBytes, compactionTrigger, v);
    }
}