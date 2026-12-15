# Simulator for progressive indexing

This module is an experiment and is not part of the proposals described in the [main README](../README.md), none of which depends on it. The study that it supports prompted that work. It asks when, and on which files and columns, per-file indexes of the kind that the proposals describe are worth building, and in particular whether building them late, in the background once a process has watched the workload, beats building them with the data. We call the late strategy *progressive indexing*, and the simulator measures the trade-off.

## The model

The simulator models one table over three days: continuous ingest, size-tiered compaction with a final settle step per hourly partition, retention, and a query workload with optional scheduled shifts. Everything is a pure function of a seed, so every scheduler sees the same data and the same queries.

**Columns.** Besides Gaussian measurements, uniform integers and values that trend with write time, the table has active-set columns: identifiers drawn from a population that turns over with time but cannot be derived from it, such as sessions, tenants, open orders and customers. Min/max statistics are useless on them, yet a file covering a short span holds only the keys active during it.

Each active-set column has a starting population, an arrival rate, lognormal lifetimes and optionally skewed activity, and lookups ask for keys that really were written during the queried span.

**Index kinds.** The simulator models three kinds of index and does not yet model a locating kind.

* A Bloom filter (`bloom`) serves equality and `IN` predicates and is sized for its own file's distinct count, so compaction must rebuild it.
* A theta-sized Bloom filter (`sbloom`) is sized for the distinct count of the settled file it will eventually be merged into, as theta sketches of recently settled files forecast it, so that it merges exactly by OR until the merged false-positive rate would exceed its limit. The target size is a parameter of the filter's build configuration rather than something read from the file, which keeps the filter a function of its file and its configuration, as the derivation rule of the [Puffin proposal](../docs/proposals/puffin-blob-types-and-compaction.md) (Section 6.2) requires.
* The f16 presence filter (`F16Presence` in the [`blob-types`](../README.md#contents) module) serves equality and range predicates and is mergeable.

**Costs.** Costs are in units of transferring one row unit (a thousand rows) of one column, and every ranged read against the object store costs `requestCost` such units on top of its bytes.

* A file that survives planning costs a footer request, then a chunk of the predicate column per row group, then chunks of the other projected columns only for row groups that hold a match (late materialization, as in Trino and Impala; it can be turned off).
* An index probe costs its bytes and a share of one request, since one ranged read of a Puffin file serves every blob a query needs from it.
* Indexes built in the background become visible when a batch of them is committed to a Puffin file; indexes built with ingest or compaction are committed with the data.

**Schedulers.** Schedulers differ along two dimensions that the simulator keeps separate: how they value an index, and when they may build one.

| Scheduler | Valuation | When it builds |
|---|---|---|
| `none` | – | never |
| `eager-at-write` | the currently most queried columns | with every ingest and compaction commit |
| `generation>=1`, `finalized-only` | the currently most queried columns | in the background, once files reach a generation or settle |
| `survival-weighted` | expected savings over the file's predicted life, net of build and commit cost | in the background |
| `survival+compaction` | the same | in the background and with compaction commits, outside any budget |
| `valued@…/priced` | the same | on the paths named (`write`, `cmp`, `bg`), all drawing on one budget |
| `hybrid` | f16 on every queried column, then survival-weighted | f16 with ingest, the rest in the background |

The valuation learns demand per column and partition age, plus a per-column rate of whole-table queries (those with no partition predicate, which a scan report would show), so that rare but table-wide queries register on partitions of every age. It credits a mergeable index on a short-lived file with the value it carries into the compaction output.

In the priced variants, builds made with a commit draw on the same budget as background builds and happen only if their value per unit cost beats a *shadow price*: the smoothed value per cost of the marginal background build, the first one the budget could not fund. That puts the different timings on equal terms.

**Compaction policies.** Besides plain size tiering, a read-aware policy merges a group of small files only when the requests its merged file would save the queries expected to reach the partition before it settles exceed the cost of the rewrite, including the requests that compaction itself makes.

**Scenarios.**

* *steady* rotates column popularity daily.
* *drift* applies three scheduled shifts: `order_id` becomes a hot equality column, `status` switches from equality to range predicates, and a six-hour burst of lookups on `trace_id` targets data one to two days old.
* *sessions* sends a fifth of queries to `session_id` lookups and a quarter to `tenant_id` lookups.
* *cdc* merges change data every five minutes, each merge looking up the 50 `order_key`s being updated across the whole table as one `IN` predicate.
* *erasure* processes right-to-erasure requests four times a day, each batch looking for every row of five `customer_id`s across the whole table.
* *streaming* writes the same rows as ten times as many micro-batches, and *streaming-archive* does the same with readers that mostly look at older data.

## Findings so far

These come from five-seed sweeps under the cost model above, with a background budget of 4000 per tick. Spreads across seeds are at most half a point of query cost, so the comparisons below are not artifacts of one seed; the absolute numbers matter less than the orderings, since the model is deliberately coarse.

- **Realistic read costs shrink the stakes.** The best schedulers bring query cost to 84–88% of what min/max pruning alone achieves. Once a non-matching file costs only its footer and one column chunk, the files that do match, which an index cannot skip, dominate the bill. Indexes that rarely exclude anything now cost more than they save, because every probe costs part of a request.
- **Sizing for the settled file is what makes deferred indexing competitive.** With per-file Bloom filters, background scheduling loses to indexing everything at write time. With theta-sized filters, which merge forward instead of being rebuilt at every compaction, it beats write-time indexing in every scenario (for example 86.4% against 91.1% of baseline cost on CDC merges, 88.5% against 90.1% under drift), and write-time indexing itself sheds over 90% of its compaction rebuild work.
- **Demand has to be weighted by cost, not by query count.** CDC merges and erasure batches are rare but each reads the whole table. Write-time indexing, which follows the most queried columns, never indexes their keys; the survival valuation does once whole-table queries are learned as demand on every partition age, and then prunes 95–97% of their prunable rows.
- **Batch lookups compound false positives.** A 50-key `IN` predicate defeats 1% Bloom filters (about 40% of prunable rows get through as false positives); 0.1% filters bring that to about 4%.
- **Building with the data only pays where background builds cannot reach.** Unbudgeted compaction-time building looks best, but only because it spends one and a half to two times the budget. Sharing the budget first-come, first-served is worse than background-only scheduling in every scenario, since compaction spends it on files that die young. Whether pricing the budget fixes this is the question of the current sweep.
- **Workload drift is the strongest argument for deciding late.** When an incident sends lookups to day-old data on a column nobody had queried, write-time indexing fails to prune a single row (the decision was taken when the column was dormant), while background scheduling prunes about a quarter of the prunable rows and unbudgeted compaction-time building about half.
- **Read-aware compaction is roughly a wash.** Merging tiny files pays back after a handful of queries, so on tables read while they are written it merges almost as much as plain tiering. With readers mostly on older data it cuts rows rewritten by a quarter but adds requests to the few queries that still read recent data.

## Running the simulator

The module is `simulator` in the sbt build at the root of the repository, in the package `com.cloudera.acruise.progidx.sim`, and it is not published. The commands below are run from the root; the [main README](../README.md#building-and-running) describes the build.

```
sbt simulator/run                             # every scenario, one seed, full report
sbt "simulator/run --scenarios=cdc,erasure"   # only some scenarios
sbt "simulator/run --kinds=sbloom+f16"        # only some sets of index kinds (labels without spaces)
sbt "simulator/run --schedulers=survival-weighted,eager-at-write"
sbt "simulator/run --seeds=5"                 # every configuration over five seeds: means and standard deviations
sbt "simulator/run 1000 4000"                 # several background budgets
```

Lists of kind sets are separated by commas, not semicolons, which sbt treats as command separators. A full single-seed run takes about three quarters of an hour, and a five-seed sweep of all scenarios a little longer, since seeds run in parallel.

For each configuration the single-seed report gives, per scheduler:

* query cost relative to min/max pruning alone, and requests per query
* build work by path (background, ingest, compaction), and work on indexes retired before they paid for themselves
* Puffin rewrite work, write amplification and data commits per tick
* net benefit.

It classifies the rows that min/max could not prune, although they did not match the predicate, as *pruned* by an index, let through as a *false positive*, a *mismatch* (indexes on the column, none able to evaluate the predicate's shape) or *missing* (no index on the column). For each scheduled shift it reports the pruned share in its first six hours and over the whole shift.

The simulator's cost model is deliberately coarse (one tick stands for roughly a minute and rows are counted in thousands), because its purpose is to compare strategies under the same workload rather than to predict absolute costs.
