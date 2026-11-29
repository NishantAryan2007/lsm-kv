## Decision 1: Entry identity
MemTable entries are keyed by `InternalKey(userKey, seq, type)` as a Java record, ordered by user key ascending (unsigned bytes), then seq descending, so the newest version is found first. Rejected: packing the triple into one `byte[]` (LevelDB style). Revisit only if benchmarks show object overhead matters.

## Decision 2: MemTable container
`ConcurrentSkipListMap<InternalKey, byte[]>` ordered by `InternalKey.ORDER`. Writers are serialized by the engine; the skip list gives lock-free concurrent readers. Rejected: `TreeMap` + RW lock (readers block while writing).

## Decision 3: Deletes
A delete is an entry of type DELETE with an empty value (the skip list rejects null values). `get()` returns FOUND / DELETED / ABSENT so the engine can tell "stop, deleted" from "keep searching older files".

## Invariant: sequence numbers are unique
`InternalKey.ORDER` returns 0 for equal `(key, seq)`, so the engine must never reuse a seq. MemTable throws on a duplicate. Inputs are copied on write; `get()` returns the stored array.

## Decision 4: One iterator interface
`KvIterator` (valid/key/value/next/seekToFirst/seek/close), LevelDB style, implemented by the MemTable, every SSTable, and later the merging iterator. Rejected: `java.util.Iterator` (no seek, no peek, no close; open file handles block deletes on Windows).

Readers snapshot the last *published* sequence number, not the last assigned one.

## Decision 5: WAL format and recovery
Record = `[crc32c:4][len:4][type:1][seq:8][keyLen:4][key][valLen:4][value]`, big-endian; crc covers everything after the first 8 bytes. Built in one `ByteBuffer` and written in one write loop. Replay stops at the first torn or corrupt record and reports the valid byte count; recovery truncates the file there before appending. Sync policy is a flag (per-write force vs manual sync); group commit is a planned optimisation. Caveat: some consumer SSDs acknowledge fsync early, so power-loss durability can't be fully proven on a laptop.

## Decision 6: Write path and recovery
put/delete under one write lock: assign seq, append to WAL, apply to MemTable, then publish the seq (volatile). Readers snapshot the published seq and take no lock. I/O error on the log puts the engine in a failed state (no more writes until reopen). Recovery replays the WAL into a fresh MemTable, then truncates the log at the last valid byte so new records can't land behind garbage. Known test gap: the WAL-before-MemTable order is not yet fault-injection tested. I also suggest adding one line: "If MemTable insertion fails after the WAL append, the engine fail-stops."

## Decision 7: SSTable block format
~4 KB data blocks. Entry = [keyLen][userKey][trailer = seq<<8|type][valLen][value]. Block = entries,offset array, entry count; binary search inside the block via the offsets. No prefix compression for now (measure first). The file index will hold the LAST key of each block, because versions of one user key can straddle blocks; lookup = first block whose last key >= probe.

## Decision 8: SSTable file layout
[data block][crc32c] ... [index block][crc32c][footer 40B = indexOffset, indexLen, filterOffset,filterLen, magic "LSMKV001"]. Index reuses the block format: key = last key of each data block,value = (offset, length). Every block is checksummed and verified on read. Footer is fixed-size at the end because the index location is only known after the data is written. Reads use positional FileChannel reads (thread-safe, no mmap, no Windows file locking issue). Writer opens with CREATE_NEW; temp-file + atomic rename is the flush step's job.

## Decision 9: Bloom filters
One filter per SSTable over distinct user keys, tombstones included (otherwise a skipped delete lets an older file resurrect the value). 10 bits/key, 7 probes (~1% false positives) from one MurmurHash64A hash via double hashing. The writer collects key hashes and builds the filter at finish(), sized exactly. Stored as a checksummed block between data and index; the footer holds its offset and length (length 0 = no filter). Verified by a test that counts block reads.

## Decision 10: Flush, MANIFEST and recovery
The MANIFEST (atomically replaced: tmp, fsync, rename, dir-fsync) is the single source of truth: live tables (newest first), current WAL number, nextFileNumber, lastSeq. Flush order: write and fsync the SSTable, create the new WAL, write the MANIFEST (commit point), swap the in-memory View, delete the old WAL. Anything the MANIFEST does not reference is an orphan and is deleted on open. lastSeq is persisted so sequence numbers never restart below flushed data. Readers use
one volatile immutable View (memtable + table list) and snapshot the published seq BEFORE the view. Flush is synchronous for now (writers stall); background flush with an immutable memtable and backpressure is planned. Directory fsync is skipped on Windows.

## Decision 11: Compaction plan
Leveled compaction, built in stages: (a) MergingIterator (heap k-way merge; no recency tie-break needed because InternalKey order is total), (b) dedupe + tombstone dropping, first by merging all tables into one (output is the bottom, so tombstones can be dropped safely), (c) engine integration with reader-safe retirement of old Views (needed on Windows: open files cannot be deleted), then real levels with per-file key ranges. Invariant: there are no user-visible snapshots, so compaction keeps only the newest version of each key.

## Decision 12: Compaction rule
Per user key keep only the newest version (no user-visible snapshots exist). A tombstone is dropped only when the caller guarantees no older data for any key lives below the output (bottom-most compaction); otherwise it must be written, or an older table's value resurfaces. Covered by a test that demonstrates the resurrection bug.

## Decision 13: Reader-safe compaction
Each Table is reference counted (1 = owned by the live set). Readers tryAcquire before touching a table (CAS, never revives a closed table) and release after; a failed acquire means the view is stale, so get() re-reads snapshot and view and retries (get is side-effect free). Compaction swaps in a new View, then retire()s the inputs: the last reference holder closes the file and, if it is obsolete, deletes it. Reference counting is needed on every OS so a channel is never closed under a reader. It is not a workaround for Windows delete locks, because NIO opens files with share-delete, so deleting an open file works there too. Counting is per table, not per View, because tables are shared between views. Compaction (all tables into one, tombstones dropped: the output is the bottom and the memtable is newer) commits like a flush: fsync output, MANIFEST rewrite, publish view, retire inputs. Synchronous for now. A leveled policy will replace the merge-everything policy.

## Decision 14: Range scan
scan(start, end) returns a RangeIterator at a snapshot: it reads publishedSeq before the view, merges the memtable and every table, and per user key takes the newest version with seq <= snapshot, hiding tombstones. Seek target for a user key is InternalKey(key, Long.MAX_VALUE) because newest sorts first. The scan holds a reference on every table in its view until closed (retry if a compaction retired one before acquisition), so compaction can run underneath it. 
Known cost: versions are skipped linearly.

## Decision 15: Crash testing with failpoints
CrashPoints.at("...") calls at every step of flush, compaction and the MANIFEST swap (no-ops in production). A test arms one point at its Nth occurrence, throws SimulatedCrash there, abandons the engine, then reopens the directory and checks: all acknowledged writes (plus the write that triggered the crash, already in the WAL) are present; no orphan files remain; the engine accepts writes; a second restart is consistent. 9 points x 4 occurrences. Limits: simulates a process crash, not power loss (no dropped unsynced data), and not a crash during recovery itself. 

## Decision 16: Benchmark method
A db_bench-style load generator (lsmkv.bench.DbBench), not JMH: the questions are end-to-end (throughput, latency percentiles, space use) with real disk I/O, which JMH's micro-benchmark model fits poorly. Reports ops/s and p50/p99/p99.9/max for random writes (sync off and on), random reads of present and absent keys, a full scan, and on-disk size. JIT warm-up on a separate engine; keys pre-generated outside the timed region; three runs, median reported. JMH remains an option for
micro-benchmarks (hashing, block seek). 
Write amplification needs engine counters: next step.

## Decision 17: Options and stats
LsmOptions (sync, memtable bytes, compaction trigger, Bloom bits per key; 0 = no filter) replaces the open() overload pile; old overloads delegate to it.EngineStats counts user bytes, WAL bytes, table bytes (flush + compaction outputs), and flush/compaction counts and time, read under the write lock.
Write amplification = (WAL bytes + table bytes) / user bytes. Stall time = flush + compaction time, because both run inside the write lock; it is the direct measure of what background compaction would remove.

## Decision 18: Benchmark v2
DbBench now runs the read/write workloads on two engines that differ only in Bloom bits per key (10 vs 0), plus an overwrite workload (n/10 keys written 10 times each) and an fsync-per-write workload. Stats lines report write amplification ((WAL + table bytes) / user bytes), flush and compaction counts, and writer stall time. Every workload verifies its own results, so a wrong answer
fails the run instead of producing a fast number.

Correction: the first v2 run drew absent keys from outside the key range, so the index rejected them without a filter and the Bloom on/off miss comparison measured nothing. Absent keys are now generated inside the range (a present key plus one appended byte).