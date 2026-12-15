# Commit-history harness

This module tests the retry conditions of the Iceberg table specification on a small model. Its main part enumerates every interleaving of a few concurrent commits and classifies each retry twice: by what the specification's retry conditions say about it, and by whether committing it would leave the table holding the rows of some serial order of the operations. The two classifications disagree wherever the conditions permit an incorrect commit, refuse a correct one or do not govern the case at all.

The harness supports the notes on contracts that the [main README](../README.md) describes, and it is not part of the proposals. Its results are reported in those notes, beside the problem or the change that each result bears on; this file describes the method and how to run it.

## The model

The table is a deliberately small physical model: data files of row identifiers, deletion vectors, equality deletes and a linear chain of snapshots. Deletes apply by the scan-planning scope rules of the table specification, read from `format/spec.md` of apache/iceberg at commit `13135ae`.

Each operation has a plan, made against the snapshot that the writer read, and a logical effect on the rows. A history is one interleaving of the reads, commits and retries of a few such operations, sometimes with an unrelated append or a snapshot expiration among them. Every history of a scenario is enumerated, so each count in the output covers all of them and involves no sampling.

## The two judges

1. **The cited rule set.** Each rule carries a quotation of the sentence that it comes from, so that a reviewer can dispute the reading instead of the result. A retry is *permitted*, *refused* or *silent*, the last where no rule governs it. Rule sets are cumulative: the current text of the specification, then the same with [prose fix 1](../docs/contracts/prose-fixes.md#1-retry-conditions-for-deletion-vectors-and-column-files), then with [prose fix 2](../docs/contracts/prose-fixes.md#2-what-a-retry-validates-against) as well, and for some slices with the read base and commit identity of [version 4 ask 2](../docs/contracts/v4-asks.md#2-the-read-base-of-each-snapshot).
2. **The ground truth.** A committed history is correct when the rows that it leaves, counted as a multiset, are exactly those of some serial order of the operations that committed, each applied once by its logical effect.

A finding combines the two. A retry that the rules permit and that the ground truth rejects is an incorrect commit that the specification allows; a retry that the rules refuse and that the ground truth accepts is a needless refusal.

An auditor then examines the same histories afterward. It sees only the table metadata that is retained (snapshots and their changes, file paths, partitions, sequence numbers, record counts and deletion vector cardinalities) and never the rows, and it reports which incorrect histories it detects with parent pointers only and with the read base recorded.

## Slices

| Slice | What races | Register entry or note |
|---|---|---|
| `E1` | A rewrite (a copy-on-write delete or a compaction) against a row-level delete of one data file, by deletion vector or by equality. | E1 of the [register](../docs/contracts/problems.md) |
| `E2` | The same race, with an unrelated append and a snapshot expiration, so that the snapshot that a retry would have to inspect can already have been expired. | E2 |
| `E4` | A writer whose first commit has an unknown outcome and that retries once, alone or beside a companion that commits a similar or identical change. | E4 |
| `MAPS` | A compaction that writes a compaction map against merge-on-read deletes and updates, whose writers translate their deletion vectors through the map on retry under several policies. | [Compaction maps](../docs/contracts/compaction-maps.md) |
| `V14` | A reader consulting a snapshot-pinned index at later snapshots, under several rules for when the index may still be trusted, against an index bound to data files. | V14 of the register |
| `MV` | A reader consulting a materialized view's storage table, under several rules for judging its refresh state. | [Materialized views](../docs/contracts/materialized-views.md) |

The audit that follows each of the first four slices covers E3 of the register: whether anyone other than the writer can tell afterward that a commit was invalid.

The last two slices concern structures derived from a table as of one snapshot and consulted at a later one. They commit under prose fixes 1 and 2, so that what they measure is the reader's rule and not the table's retry conditions. A *probe* is a reader consulting the structure after one step of a history. A probe is unsafe when the reader trusts the structure and its answer differs from a scan of the source, and the output reports, for each rule, how many probes are unsafe and how often the rule lets the structure be used.

## Running the harness

The module is `commitHistories` in the sbt build at the root of the repository, in the package `com.cloudera.acruise.histories`, and it is not published. The commands below are run from the root; the [main README](../README.md#building-and-running) describes the build.

```
sbt commitHistories/run                 # every slice, three example histories per finding
sbt "commitHistories/run E2 10"         # one slice, ten examples per finding
```

The slice names are `E1`, `E2`, `E4`, `MAPS`, `V14` and `MV`. For each slice and rule set the output gives the number of histories and retries, the count of each finding, and example histories for the findings that indicate a defect or a cost, followed by the audit of the same histories.

## Seeded runs of a cast of roles

The slices above are exhaustive and small. The seeded runs are the opposite: a cast of simulated participants works on one table for several hundred ticks, each run a function of its seed, and the harness reports what happened to the table and to the participants. A run tests the same rule sets against the same model and the same definition of a correct table; what it adds is scale and readers, and a commit protocol that takes time.

### Roles and scenarios

A role has three spans of time, in ticks that are convenient to read as seconds: how long it idles between operations, how long it works between reading the table and starting to commit, and how long one commit attempt takes.

| Role | What it does |
|---|---|
| `etl` | A batch load: one append of many rows after a long job. |
| `stream` | One of several parallel streaming writers: small appends, committed often. |
| `upsert` | A streaming writer in upsert mode: a blind equality delete and the row's new version in one commit. |
| `mor` | Row-level deletes and updates by deletion vector. |
| `cow` | Row-level deletes that rewrite the affected files. |
| `erase` | An erasure request: an equality delete of one key in every partition. |
| `compact`, `compact0` | Compaction of the partition with the most files, with output at a new sequence number or at that of the snapshot that it read. |
| `expire` | Expiration of snapshots older than the scenario's retention. |
| `query`, `longquery`, `asof` | A short query of the current snapshot, a query that holds its snapshot for a long time, and a query as of an arbitrary earlier snapshot. |

A scenario is a cast drawn from these roles, with a retention period, a probability that a commit's outcome is unknown to its writer (register entry E4), and the number of times a writer retries a lost compare-and-swap before it abandons its work.

| Scenario | Cast |
|---|---|
| `solo` | One process that loads, deletes, compacts, expires and queries in turn. |
| `solo-flaky` | The same process behind a catalog that sometimes times out. |
| `streaming` | Eight streaming writers, one compactor, and readers that include long queries and queries of old snapshots. |
| `etl` | Batch loads beside copy-on-write deletes and a compactor. |
| `cdc` | Streaming upserts and appends, erasure requests, and compactors of both kinds. |
| `dml` | Merge-on-read deletes and updates beside streaming appends and a compactor. |
| `impatient` | The `cdc` cast with snapshots expired sooner than a compaction finishes. |
| `free-for-all` | Every role at once, behind a catalog that sometimes times out. |

### The commit protocol

A writer reads the table, plans an operation that is correct in isolation, and works for a while. Each commit attempt then refreshes the table's metadata and, if the table has moved since the writer read it, judges the commit as a retry under the rule set, as the enumerated histories do. A retry that the rules refuse fails. Otherwise the attempt ends in the catalog's compare-and-swap, which succeeds only if the table has not moved since the refresh; a writer that loses it backs off and attempts again, and abandons the operation after four lost swaps by default.

### What a run reports

A run keeps three kinds of result apart.

1. **Safety.** Retries that left the table incorrect, snapshots that were incorrect, queries that read one, and writers that ended believing the opposite of what happened to their commit. These are the findings of the slices above, at scale.
2. **The fate of each write.** A table with one row per kind of write: how many landed at once, after lost swaps or as a judged retry; how many were refused or abandoned; how long landing took; and what share of the work was discarded. An abandoned write is reported prominently, since the writer's work is lost although nothing about the table is incorrect.
3. **Progress.** Actors that are *stalled* (a stretch without landing a commit that lasted at least half the run) or *slow* (at least half of their finished operations discarded), and readers that are *falling behind* (queries that finish at least twice as many commits behind the table late in the run as early in it). A query's duration grows with the number of live files in its snapshot, so readers slow down as small files accumulate.

### Identifiers

Every write has an identifier that says what it was and whose it was. The letter is the kind of write (`I` insert, `P` upsert, `U` update, `D` delete by vector, `W` delete by rewrite, `E` erasure, `C` compaction), and the number is the writer's position in the cast, in millions, plus the ordinal of the write in that writer's stream. Rows are numbered in the same way by the writer that created them. `D11000006 dv-delete(7000013)` is therefore the sixth write of writer 11, deleting the thirteenth row that writer 7 created, and a row that appears twice or survives its delete can be traced to its writer by inspection.

### The ground truth for long histories

The slices try every serial order of the committed operations, which is out of reach beyond a handful of them. Every modeled effect acts on each row value independently, so operations interact only through the values that they name. The seeded runs therefore compare serial orders within a *component*: a set of row values connected by updates, with the operations that name any of them. The table is correct when every component holds the rows of some serial order of its own operations in which each row is created before it is deleted or updated. A test checks that this ledger and the slices' ground truth agree on every enumerated history.

### Running the seeded runs

```
sbt "commitHistories/run CHAOS"                              # every scenario, a fresh seed each, current rules and fixes 1 and 2
sbt "commitHistories/run CHAOS --mix=cdc --seeds=20"         # twenty fresh seeds of one scenario
sbt "commitHistories/run CHAOS --mix=etl --seed=7 --detail"  # replay one seed, with the breakdown
sbt "commitHistories/run CHAOS --rules=current,fix12,identity --ticks=2000"
sbt "commitHistories/run CONTENTION"                         # the model of streaming ingest against compaction
```

Each run prints one line with its seed. A run with a safety finding or an abandoned write also prints its breakdown, and `--detail` prints every run's. The rule sets are `current`, `fix1`, `fix12`, `readbase`, `identity`, `maps`, `maps-gap` and `maps-readbase`. A seed that shows something worth keeping goes into `Chaos.recorded` with a note; the recorded seeds are replayed at the end of every `CHAOS` run and by the test suite.

`CONTENTION` is a model and not a search for defects. It runs one compactor and two readers beside a growing number of parallel streaming writers, with and without upserts among them, and reports as means over several seeds how the writers and the compactor fare at the commit: lost swaps per commit, abandoned writes, the share of compaction work discarded, the number of files left, and how far behind the readers finish.

## Limits of the method

- The scenarios are small: the retry slices use one or two data files of two rows each, and every slice has only a few operations. Exhaustive enumeration at this size finds the interleavings that a rule mishandles, and it does not measure how often they occur in a production workload.
- The model is of the specification's text and not of any implementation. The Java implementation of Iceberg performs some checks that the text does not require, so a retry that the harness reports as permitted and incorrect is a property of the text.
- In the slices, correctness is judged on the final rows of a history. The seeded runs judge every snapshot and count the queries that read an incorrect one.
- The time constants of the seeded runs (how long each role works, how long a commit attempt takes, how a query's duration grows with the number of files) are assumptions and are not measurements of any system. The contention model shows the direction and rough shape of an effect under those assumptions and does not predict its size.
- The seeded runs sample. A scenario with no safety finding in some number of seeds has not been shown to be safe, and the hole that the compaction map slice finds by enumeration has not appeared in them.

> **TODO (branches and tags).** The model is a linear chain of snapshots, so neither the slices nor the seeded runs cover snapshot references. Iceberg's snapshot log is a tree: table metadata keeps named branches and tags in `refs`, each commit targets one branch, and only a branch's own history is linear. Three cases look worth modeling. First, sequence numbers are global to the table while delete application is evaluated per branch, so a delete committed on one branch and a rewrite on another draw on one counter. Second, a compaction on one branch removes files that another branch still references, which bears on what a retry condition about files "still in the table" means and on what expiration may delete. Third, retention is set per reference, which changes when the history that a retry must inspect is gone (register entry E2). Whether commits to different branches contend at all also depends on the catalog: a pointer swap serializes them, while a REST catalog can check only the head of the branch that a commit changes. The statements about the specification in this note are from memory and should be checked against it before any of this is modeled.
