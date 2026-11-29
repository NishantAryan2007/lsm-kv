package lsmkv;

/** A consistent snapshot of the engine's counters for one open session. */
public record EngineStats(
        long userBytes,        // key + value bytes passed to put/delete
        long walBytes,         // bytes appended to write-ahead logs
        long tableBytes,       // bytes written to table files by flushes and compactions
        long flushes,
        long flushNanos,
        long compactions,
        long compactionNanos) {

    /** Bytes the engine wrote to storage per byte the user asked to store (0 if nothing was written). */
    public double writeAmplification() {
        if (userBytes == 0) {
            return 0.0;
        }
        return (double) (walBytes + tableBytes) / userBytes;
    }

    /** Time writers spent blocked behind a flush or a compaction (both run inside the write lock). */
    public long stallNanos() {
        return flushNanos + compactionNanos;
    }
}