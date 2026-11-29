package lsmkv.bench;

import lsmkv.EngineStats;
import lsmkv.LsmEngine;
import lsmkv.LsmOptions;
import lsmkv.RangeIterator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.stream.Stream;

/**
- db_bench-style load generator for the engine.
- Run: mvn -q -DskipTests package, then: java -cp target/classes lsmkv.bench.DbBench [numKeys]
 */
public final class DbBench {
    private static final int VALUE_SIZE = 100;
    private static final int SYNC_WRITES = 2_000;
    private static final List<String> NOTES = new ArrayList<>();

    private DbBench() {}

    public static void main(String[] args) throws Exception {
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 300_000;
        LsmOptions base = LsmOptions.defaults();
        Path root = Files.createTempDirectory("lsm-bench");
        try {
            System.out.println("java " + System.getProperty("java.version") + ", "
                    + System.getProperty("os.name") + ", "
                    + Runtime.getRuntime().availableProcessors() + " cores, keys=" + n
                    + ", value=" + VALUE_SIZE + " B");
            System.out.println("options: " + base);
            warmUp(root.resolve("warmup"), base);
            System.out.println();
            System.out.println("| workload | ops | ops/s | p50 us | p99 us | p99.9 us | max us |");
            System.out.println("|---|---|---|---|---|---|---|");
            readWriteWorkloads(root.resolve("bloom-on"), base, "bloom=10", n, true);
            readWriteWorkloads(root.resolve("bloom-off"), base.withBloomBitsPerKey(0), "bloom=off", n, false);
            overwriteWorkload(root.resolve("overwrite"), base, n);
            syncWorkload(root.resolve("sync"), base.withSyncOnWrite(true));

            System.out.println();
            for (String note : NOTES) {
                System.out.println("- " + note);
            }
        } finally {
            deleteRecursively(root);
        }
    }

    private static void warmUp(Path dir, LsmOptions opts) throws IOException {
        Random rnd = new Random(7);
        byte[] value = randomValue(rnd);
        byte[][] keys = shuffledKeys(30_000, "w", rnd);
        try (LsmEngine db = LsmEngine.open(dir, opts)) {
            for (byte[] k : keys) {
                db.put(k, value);
            }
            for (byte[] k : keys) {
                db.get(k);
            }
        }
    }

    private static void readWriteWorkloads(Path dir, LsmOptions opts, String label, int n, boolean withScan)
            throws IOException {
        Random rnd = new Random(1);
        byte[] value = randomValue(rnd);
        byte[][] keys = shuffledKeys(n, "k", rnd);
        byte[][] missing = absentKeysInsideRange(keys);

        try (LsmEngine db = LsmEngine.open(dir, opts)) {
            long[] lat = new long[n];
            long start = System.nanoTime();
            for (int i = 0; i < n; i++) {
                long t0 = System.nanoTime();
                db.put(keys[i], value);
                lat[i] = System.nanoTime() - t0;
            }
            long fillNanos = System.nanoTime() - start;
            report("fillrandom (" + label + ")", n, fillNanos, lat);
            noteStats("fillrandom (" + label + ")", db.stats(), fillNanos);

            int reads = Math.min(n, 200_000);

            lat = new long[reads];
            start = System.nanoTime();
            for (int i = 0; i < reads; i++) {
                byte[] k = keys[rnd.nextInt(n)];
                long t0 = System.nanoTime();
                boolean found = db.get(k).isPresent();
                lat[i] = System.nanoTime() - t0;
                if (!found) {
                    throw new IllegalStateException("a key written earlier was not found");
                }
            }
            report("readrandom, existing keys (" + label + ")", reads, System.nanoTime() - start, lat);

            lat = new long[reads];
            start = System.nanoTime();
            for (int i = 0; i < reads; i++) {
                byte[] k = missing[rnd.nextInt(n)];
                long t0 = System.nanoTime();
                boolean found = db.get(k).isPresent();
                lat[i] = System.nanoTime() - t0;
                if (found) {
                    throw new IllegalStateException("a key that was never written was found");
                }
            }
            report("readmissing, absent keys (" + label + ")", reads, System.nanoTime() - start, lat);

            if (withScan) {
                start = System.nanoTime();
                long count = 0;
                try (RangeIterator it = db.scan(null, null)) {
                    while (it.valid()) {
                        it.key();
                        it.value();
                        count++;
                        it.next();
                    }
                }
                long elapsed = System.nanoTime() - start;
                if (count != n) {
                    throw new IllegalStateException("scan returned " + count + " keys, expected " + n);
                }
                System.out.printf(Locale.ROOT, "| scan, all keys (%s) | %d | %,.0f keys/s | - | - | - | - |%n",
                        label, count, count / (elapsed / 1e9));
            }

            long logical = (long) n * (keys[0].length + VALUE_SIZE);
            long onDisk = directoryBytes(dir);
            NOTES.add(String.format(Locale.ROOT,
                    "disk after the %s run: %d table files, %.1f MiB on disk for %.1f MiB of keys+values (%.2fx)",
                    label, countFiles(dir, ".sst"), onDisk / 1048576.0, logical / 1048576.0,
                    (double) onDisk / logical));
        }
    }

    /** Each of n/10 distinct keys is overwritten about 10 times: versions pile up and compaction reclaims them. */
    private static void overwriteWorkload(Path dir, LsmOptions opts, int n) throws IOException {
        int distinct = Math.max(1, n / 10);
        int passes = 10;
        int total = distinct * passes;
        Random rnd = new Random(3);
        byte[] value = randomValue(rnd);
        byte[][] keys = shuffledKeys(distinct, "o", rnd);

        try (LsmEngine db = LsmEngine.open(dir, opts)) {
            long[] lat = new long[total];
            int idx = 0;
            long start = System.nanoTime();
            for (int pass = 0; pass < passes; pass++) {
                shuffle(keys, rnd);
                for (byte[] k : keys) {
                    long t0 = System.nanoTime();
                    db.put(k, value);
                    lat[idx++] = System.nanoTime() - t0;
                }
            }
            long elapsed = System.nanoTime() - start;
            String label = "overwrite, " + distinct + " keys x " + passes;
            report(label, total, elapsed, lat);
            noteStats(label, db.stats(), elapsed);

            for (byte[] k : keys) {
                if (db.get(k).isEmpty()) {
                    throw new IllegalStateException("an overwritten key disappeared");
                }
            }
            long logical = (long) distinct * (keys[0].length + VALUE_SIZE);
            long onDisk = directoryBytes(dir);
            NOTES.add(String.format(Locale.ROOT,
                    "disk after the overwrite run: %d table files, %.1f MiB on disk for %.1f MiB of live keys+values (%.2fx)",
                    countFiles(dir, ".sst"), onDisk / 1048576.0, logical / 1048576.0, (double) onDisk / logical));
        }
    }

    private static void syncWorkload(Path dir, LsmOptions opts) throws IOException {
        Random rnd = new Random(2);
        byte[] value = randomValue(rnd);
        byte[][] keys = shuffledKeys(SYNC_WRITES, "s", rnd);
        try (LsmEngine db = LsmEngine.open(dir, opts)) {
            long[] lat = new long[SYNC_WRITES];
            long start = System.nanoTime();
            for (int i = 0; i < SYNC_WRITES; i++) {
                long t0 = System.nanoTime();
                db.put(keys[i], value);
                lat[i] = System.nanoTime() - t0;
            }
            report("fillrandom, sync=true (fsync per write)", SYNC_WRITES, System.nanoTime() - start, lat);
        }
    }

    private static void noteStats(String workload, EngineStats s, long runNanos) {
        NOTES.add(String.format(Locale.ROOT,
                "%s: user data %.1f MiB, wrote %.1f MiB to the log and %.1f MiB to tables, write amplification %.2f, "
                        + "%d flushes, %d compactions, writers stalled %.0f ms (%.0f%% of the run)",
                workload, s.userBytes() / 1048576.0, s.walBytes() / 1048576.0, s.tableBytes() / 1048576.0,
                s.writeAmplification(), s.flushes(), s.compactions(), s.stallNanos() / 1e6,
                100.0 * s.stallNanos() / runNanos));
    }

    private static byte[] randomValue(Random rnd) {
        byte[] value = new byte[VALUE_SIZE];
        rnd.nextBytes(value);
        return value;
    }

    private static byte[][] shuffledKeys(int n, String prefix, Random rnd) {
        byte[][] keys = new byte[n][];
        for (int i = 0; i < n; i++) {
            keys[i] = (prefix + String.format("%015d", i)).getBytes(StandardCharsets.UTF_8);
        }
        shuffle(keys, rnd);
        return keys;
    }

    private static void shuffle(byte[][] keys, Random rnd) {
        for (int i = keys.length - 1; i > 0; i--) {
            int j = rnd.nextInt(i + 1);
            byte[] tmp = keys[i];
            keys[i] = keys[j];
            keys[j] = tmp;
        }
    }

    /** For each present key, a key that was never written but sorts right after it, inside the key range. */
    private static byte[][] absentKeysInsideRange(byte[][] present) {
        byte[][] absent = new byte[present.length][];
        for (int i = 0; i < present.length; i++) {
            absent[i] = Arrays.copyOf(present[i], present[i].length + 1);
            absent[i][present[i].length] = 'x';
        }
        return absent;
    }

    private static void report(String name, int ops, long elapsedNanos, long[] latencies) {
        long[] sorted = latencies.clone();
        Arrays.sort(sorted);
        System.out.printf(Locale.ROOT, "| %s | %d | %,.0f | %d | %d | %d | %d |%n",
                name, ops, ops / (elapsedNanos / 1e9),
                percentile(sorted, 50), percentile(sorted, 99), percentile(sorted, 99.9),
                sorted[sorted.length - 1] / 1000);
    }

    /** Percentile in microseconds from sorted nanosecond latencies. */
    private static long percentile(long[] sorted, double p) {
        int idx = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        idx = Math.max(0, Math.min(idx, sorted.length - 1));
        return sorted[idx] / 1000;
    }

    private static long directoryBytes(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            long total = 0;
            for (Path p : files.toList()) {
                total += Files.size(p);
            }
            return total;
        }
    }

    private static long countFiles(Path dir, String extension) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().endsWith(extension)).count();
        }
    }

    private static void deleteRecursively(Path root) throws IOException {
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort cleanup of a temp directory
                }
            });
        }
    }
}