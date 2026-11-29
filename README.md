# lsm-kv

A log-structured merge-tree key-value storage engine written from scratch in Java, with no runtime
dependencies. It has a write-ahead log, a skip-list memtable, checksummed SSTables with Bloom
filters, an atomically replaced MANIFEST, compaction, snapshot range scans, and crash-recovery
tests that stop the engine at every step of a flush and a compaction.

![CI](https://github.com/NishantAryan2007/lsm-kv/actions/workflows/ci.yml/badge.svg)

This is a learning project, not production software. Its goal is to get the hard parts right and to
show the evidence: what survives a crash, how fast it is, and where it falls short.

## What it does

- `put`, `get`, `delete` and a snapshot-consistent `scan(start, end)`
- Durability through a write-ahead log with per-record CRC32C; recovery stops at the first torn record
- Immutable sorted tables made of 4 KiB blocks, each with a CRC32C, an index, a per-table Bloom filter,
  and a fixed-size footer with a magic number
- A MANIFEST that is replaced atomically (temp file, fsync, rename, directory fsync) and is the single
  source of truth for which files are live
- Compaction that keeps only the newest version of each key and drops tombstones only when nothing
  older can exist below
- Lock-free readers: one writer at a time, readers take a snapshot sequence number and a reference
  counted view of the tables, so compaction can run underneath them
- Runs on Windows and Linux (CI tests both)

## Architecture

```mermaid
flowchart TD
    client(["put / get / delete / scan"]) --> engine["LsmEngine"]
    engine -->|"1. append"| wal[("WAL")]
    engine -->|"2. insert"| mem["MemTable (skip list)"]
    mem -->|"flush when full"| sst[("SSTables: blocks, index, Bloom filter, footer")]
    sst -->|"merge when 4 tables exist"| sst
    engine -.->|"commit point for flush and compaction"| manifest[("MANIFEST")]
    engine -->|"reads: memtable, then tables newest first"| mem
```

**Write path:** assign a sequence number, append to the WAL, apply to the memtable, then publish the
sequence number. A reader only ever sees published writes. When the memtable is full it is written
as an SSTable, a new WAL is created, the MANIFEST is replaced (the commit point), and only then is
the old WAL deleted.

**Read path:** take a snapshot sequence number, then a snapshot of the table list. Check the
memtable, then each table from newest to oldest; each table's Bloom filter can rule it out without
touching the disk. A tombstone ends the search.

**Entry ordering:** every entry is keyed by `(user key ascending, sequence number descending)`, so
the newest version of a key sorts first, and a seek lands directly on the version a snapshot should see.

**Recovery:** read the MANIFEST, open the tables it lists, replay the one WAL it names, truncate that
WAL at the last valid record, and delete every file the MANIFEST does not reference.

## How it is tested

118 tests, run on Ubuntu and Windows in CI.

- **Model-based randomized tests:** the memtable, SSTable blocks, tables, compaction, the engine and
  scans are each compared against a simple reference (`TreeMap` or `HashMap`) over thousands of
  random operations, including restarts.
- **Torn-write test:** the WAL is cut at every possible byte offset; recovery must return exactly the
  complete records before the cut.
- **Crash-recovery tests:** failpoints at 9 steps of flush, compaction and the MANIFEST swap, each
  triggered at its 1st to 4th occurrence (36 scenarios). After each simulated crash the test reopens
  the directory and checks that every acknowledged write (and the write that triggered the crash)
  is present, no orphan files remain, the engine accepts writes, and a second restart is consistent.
- **Corruption tests:** flipped bits in data blocks, index, filter, footer and MANIFEST are detected.
- **Concurrency test:** reader threads run while a writer drives flushes and compactions underneath them.
- Every test was checked by mutation: deliberately breaking the code and confirming a test fails.

**What the crash tests do not cover:** they simulate a process crash, where the operating system keeps
its cache. They do not simulate power loss, where unsynced data disappears, and they do not crash the
engine during recovery itself.

## Benchmarks

Machine: AMD Ryzen 5 8645HS, 16 GB RAM, Windows 11, NVMe SSD, JDK 25.
300,000 keys with 100-byte values, median of three runs. Full tables, method and caveats are in
[`docs/benchmarks.md`](docs/benchmarks.md).

| | result |
|---|---|
| Random writes, no fsync | about 210k ops/s (p50 2 us, p99 8 us) |
| Random writes, fsync per write | about 4.5k ops/s (about 46x slower) |
| Random reads of existing keys | about 150k ops/s (p50 6 us) |
| Reads of absent keys, Bloom filters on vs off | 1.22M vs 61k ops/s (about 20x) |
| Write amplification, 300k keys vs 1M keys | 3.76 vs 9.06 |
| Writers stalled behind flush and compaction | 35% vs 61% of the fill time |

These are warm-cache reads on a dataset that fits in RAM, and the engine is measured against itself,
not against other engines.

## Design decisions

Each decision, with the alternatives that were rejected, is written up in
[`docs/design.md`](docs/design.md). A few of them:

- Entries carry sequence numbers, so ordering is total and a merge needs no tie-breaking.
- A tombstone may only be dropped when no older data can exist below the output; a test shows what
  goes wrong otherwise (a deleted key comes back).
- Tables are reference counted so a file channel is never closed under a reader.
- The MANIFEST is rewritten whole and swapped in atomically instead of being an edit log, because it
  stays small and the rewrite is simpler to prove safe.

## Limitations and roadmap

Known limitations, measured above:

- Flush and compaction run inside the write lock, so writers stall (up to about 0.7 s at 1M keys).
- Compaction merges every table into one, so write amplification and pauses grow with the data size.
- No compression, no prefix compression, no block cache (it relies on the OS page cache).
- Space amplification depends on when the last compaction ran (1.4x to 4.3x in the overwrite workload).
- One process, one writer thread at a time, and the engine owns its directory.

Planned: leveled compaction with per-file key ranges, background flush and compaction with write
backpressure, group commit, power-loss fault injection, and a block cache.

## Using it

```java
try (LsmEngine db = LsmEngine.open(Path.of("data"), LsmOptions.defaults())) {
    db.put("alice".getBytes(UTF_8), "42".getBytes(UTF_8));
    Optional<byte[]> value = db.get("alice".getBytes(UTF_8));
    db.delete("alice".getBytes(UTF_8));

    try (RangeIterator it = db.scan(null, null)) {      // null bounds are unbounded
        while (it.valid()) {
            System.out.println(new String(it.key(), UTF_8));
            it.next();
        }
    }
    System.out.println(db.stats().writeAmplification());
}
```

`LsmOptions` controls fsync per write, the memtable size, the compaction trigger and the Bloom filter
bits per key (0 disables the filter).

## Build, test, benchmark

Needs JDK 21 or newer and Maven 3.9.

```
mvn test                                                     # all tests
mvn -q -DskipTests package
java -cp target/classes lsmkv.bench.DbBench                  # load generator, about a minute
java -cp target/classes lsmkv.bench.DbBench 1000000          # larger run
```

## Source layout

| file | role |
|---|---|
| `Bytes`, `InternalKey`, `ValueType` | unsigned key comparison; versioned entry identity and ordering |
| `MemTable` | skip-list write buffer with FOUND, DELETED and ABSENT lookups |
| `WalWriter`, `WalReader`, `WalRecord` | checksummed write-ahead log and torn-tail recovery |
| `BlockBuilder`, `BlockReader` | sorted 4 KiB blocks with binary search |
| `SSTableWriter`, `SSTableReader`, `BloomFilter` | immutable tables with index, filter and footer |
| `Manifest` | atomically replaced table of contents |
| `KvIterator`, `MergingIterator`, `VisibleIterator`, `RangeIterator` | iteration, k-way merge, snapshot scans |
| `Compactor`, `Table` | newest-version compaction; reference-counted table files |
| `LsmEngine`, `LsmOptions`, `EngineStats` | the public API, settings and counters |
| `CrashPoints` (test seam), `bench/DbBench` | failpoints for crash tests; the load generator |