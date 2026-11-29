# Benchmarks

Machine: AMD Ryzen 5 8645HS (12 logical processors), 16 GB RAM, Windows 11,
WD PC SN5000S 512 GB NVMe SSD, JDK 25.0.2 (code compiled with --release 21).
Power: Plugged in, Windows power mode : Best performance.

Method: `lsmkv.bench.DbBench`. 300,000 keys of 16 bytes with 100-byte values in random order,
4 MiB memtable, compaction when 4 tables exist (it merges all tables into one), Bloom filter at
10 bits per key unless stated. JIT warm-up on a separate engine first; keys are generated outside the
timed region; absent keys fall inside the key range (a present key plus one byte) so they cannot be
rejected by the index alone. Every workload checks its own results, so a wrong answer fails the run.
Three runs; the tables show the median of each number. The dataset (about 40 MiB on disk) fits in
the OS page cache, so reads are warm-cache reads, not disk seeks. Raw output: `docs/bench-run-*.txt`.

## Results, 300,000 keys (median of 3 runs, 2026-11-29)

| workload | ops | ops/s | p50 us | p99 us | p99.9 us | max us |
|---|---|---|---|---|---|---|
| fillrandom (bloom=10) | 300000 | 209,647 | 2 | 8 | 36 | 189,531 |
| readrandom, existing keys (bloom=10) | 200000 | 149,521 | 6 | 15 | 51 | 1,379 |
| readmissing, absent keys (bloom=10) | 200000 | 1,218,114 | 0 | 6 | 12 | 586 |
| scan, all keys (bloom=10) | 300000 | 2,862,273 keys/s | - | - | - | - |
| fillrandom (bloom=off) | 300000 | 251,864 | 2 | 4 | 24 | 153,986 |
| readrandom, existing keys (bloom=off) | 200000 | 70,705 | 14 | 32 | 117 | 1,422 |
| readmissing, absent keys (bloom=off) | 200000 | 60,864 | 14 | 34 | 119 | 739 |
| overwrite, 30000 keys x 10 | 300000 | 277,365 | 2 | 4 | 23 | 65,368 |
| fillrandom, sync=true (fsync per write) | 2000 | 4,528 | 211 | 307 | 502 | 551 |

| workload | write amplification | log MiB | table MiB | flushes | compactions | writers stalled |
|---|---|---|---|---|---|---|
| fillrandom (bloom=10) | 3.76 | 40.3 | 84.3 | 9 | 2 | about 507 ms (35% of the run) |
| fillrandom (bloom=off) | 3.73 | 40.3 | 83.5 | 9 | 2 | about 384 ms (33%) |
| overwrite, 30000 keys x 10 | 2.60 | 40.3 | 45.8 | 9 | 2 | about 261 ms (24%) |

User data was 33.2 MiB in each case. Write amplification = (log bytes + table bytes) / user bytes.

## Results, 1,000,000 keys (single run)

| workload | ops | ops/s | p50 us | p99 us | p99.9 us | max us |
|---|---|---|---|---|---|---|
| fillrandom (bloom=10) | 1000000 | 141,253 | 2 | 5 | 25 | 666,588 |
| readrandom, existing keys (bloom=10) | 200000 | 138,190 | 6 | 15 | 51 | 1,269 |
| readmissing, absent keys (bloom=10) | 200000 | 1,323,091 | 0 | 2 | 13 | 109 |
| scan, all keys (bloom=10) | 1000000 | 4,118,653 keys/s | - | - | - | - |
| fillrandom (bloom=off) | 1000000 | 148,908 | 2 | 4 | 21 | 627,530 |
| readrandom, existing keys (bloom=off) | 200000 | 140,744 | 6 | 15 | 36 | 1,166 |
| readmissing, absent keys (bloom=off) | 200000 | 140,149 | 6 | 15 | 36 | 1,332 |
| overwrite, 100000 keys x 10 | 1000000 | 240,989 | 2 | 4 | 21 | 116,934 |

| workload | write amplification | log MiB | table MiB | flushes | compactions | writers stalled |
|---|---|---|---|---|---|---|
| fillrandom (bloom=10) | 9.06 | 134.5 | 868.1 | 31 | 10 | 4,311 ms (61% of the run) |
| fillrandom (bloom=off) | 8.99 | 134.5 | 860.3 | 31 | 10 | 4,077 ms (61%) |
| overwrite, 100000 keys x 10 | 3.59 | 134.5 | 263.2 | 31 | 10 | 1,450 ms (35%) |

User data was 110.6 MiB in each case.

## What the numbers say

- **Bloom filters:** absent-key reads are about 20x faster with filters (1.22M vs 61k ops/s, p99.9
  12 vs 119 us). Reads of existing keys are about 2.1x faster with three tables because newer tables
  are skipped. In the 1M run the data ends in a single table and that hit speedup disappears
  (138k vs 141k ops/s) while the miss speedup remains (about 9x), which fits the explanation. The
  price is about 17% lower write throughput (210k vs 252k ops/s).
- **Compaction cost grows with data size.** Compaction merges every table into one, so each one
  rewrites everything. From 300k to 1M keys, write amplification rose from 3.76 to 9.06, the share
  of the fill spent with writers stalled rose from 35% to 61%, and the worst write pause rose from
  0.19 s to 0.67 s. Leveled compaction and background compaction target exactly these.
- **Space amplification depends on timing.** It was 4.30x for the overwrite workload at 300k keys
  (three uncompacted tables each holding most keys) and 1.38x at 1M keys (the run ended right
  after a compaction).
- **Durability costs about 46x in write throughput:** 4,528 ops/s with an fsync per write against
  209,647 without. The fsync figure is fast because the drive may acknowledge a flush from a cache,
  so it does not prove power-loss durability.

## Caveats
- Single machine, single process, no comparison against other engines. These are this engine
  measured against itself, not a claim about RocksDB or LevelDB.
- Warm-cache reads on a dataset that fits in RAM; disk-bound reads would be slower.
- The 1M run is a single run. Its write amplification is deterministic, but its timings are not.
- "0 us" means under one microsecond (integer truncation).
- An earlier batch of runs was discarded: it ran on battery, and its absent keys sorted outside the
  key range, so the index rejected them without a filter and the Bloom comparison measured nothing.