# Compaction Maps: Repairing Conflicts Between Compaction and Row-Level Deletes

*A reading of compaction maps, a mechanism that lets a compaction and a concurrent transaction writing position deletes both commit, by recording where the compaction moved each row and translating the deletes through that record. It assesses the mechanism against the [proposal on sidecars](sidecars.md) and the [note on versioning by feature](feature-versioning.md), relates it to problems in the [register](problems.md) and to the [Puffin proposal](../proposals/puffin-blob-types-and-compaction.md), and states one condition a specification of the mechanism would need.*

**Updated:** November 24, 2026  
**Status:** working note. The mechanism is described from two sources: Chris Douglas and Joseph M. Hellerstein, "Commutative Compaction", *FORMATS '26: 1st International Workshop on Data FORMATS for Modern Architectures and Workloads*, ACM, 2026, [doi:10.1145/3802514.3809174](https://doi.org/10.1145/3802514.3809174) (open access), and the prototype on the `cmpmap` branch of a [fork of Iceberg](https://github.com/cdouglas/iceberg/tree/7596066e59d695b97fdab37363ddbf822f4aaec2), read at commit `7596066`. Statements about the prototype describe that commit, and were made by reading its code and documentation, not by running it.

## Summary

A commit that rewrites data files must account for every position delete and deletion vector that names them, either by applying them, so that the rows they delete are absent from its outputs, or by writing replacements against its outputs. The replacements need not have the shape or the lifecycle of what they replace. Deletion vectors are normally consumed by the rewrite; column files may be folded into the outputs or carried forward beside them; and anything that matches rows by row ID needs particular scrutiny, since it stays correct only if the rewrite copies each row's `_row_id`. What a rewrite cannot account for is a delete it never saw. A transaction that read the table before the rewrite and deletes rows by position names files the rewrite has removed, so it cannot commit after the rewrite unchanged, and today one of the two is aborted and redone ([E1](problems.md#e1-the-retry-conditions-omit-row-level-deletes)).

A compaction map records, for each file the compaction removed, the runs of rows it copied and their positions in the files it wrote. With the map, the loser of the race can translate the position deletes instead of starting over, in either direction: a transaction that commits after the compaction rebases its deletes onto the compaction's outputs, and a compaction that commits after the transaction rebases the transaction's deletes onto its own outputs before committing.

Our assessment, in brief:

1. **It fits the sidecar template without strain,** and the fit exposes two weaknesses in the template, both now recorded in the [sidecar proposal's worked example](sidecars.md#a-second-worked-example-compaction-maps): reliance is defined only for readers, while a map has only writers as consumers, and the general lifecycle rule keeps a map alive far longer than it is useful.
2. **Under the safety condition for features it is ignorable in every role but maintenance,** and a refinement of the condition for maintenance would make it ignorable there too, because the loss of a map is detectable and only restores today's behavior.
3. **It gives [prose fix 1](prose-fixes.md#1-retry-conditions-for-deletion-vectors-and-column-files) the repair its exception was written to admit,** and the Puffin proposal the input its open question on re-binding blobs needs.
4. **Its correctness depends on [prose fix 2](prose-fixes.md#2-what-a-retry-validates-against).** A retry that translates its deletes must still be validated from the snapshot the transaction originally read. The prototype's documented recovery pattern validates from the snapshot current at the retry, and the [commit-history harness](../../commit-histories) finds updates that then leave two versions of one row (Section 4).

## 1. The mechanism

The paper and the prototype describe the same design with some differences of detail. A map is an Avro file containing, for each source file, a list of runs, each mapping a range of positions in the source to a range in a target. A run may name its own target file, which it does when a source's rows are split across several outputs; otherwise the source's default target applies. Rows the compaction dropped, because it applied deletes as it copied, fall in the gaps between runs. The paper reports maps of 2.6 KiB for 10 runs and 8.9 KiB for 10,000.

The map is found near the root of the metadata tree, so that a writer resolving a conflict reaches it without reading manifests. In the prototype it is named by an optional field of the manifest list entry, `compaction_map_location`, on the manifest the compaction wrote, and merged manifests carry the locations of the manifests they absorbed. The paper notes a second use of this placement: a serializable transaction can see that a compaction changed only the layout of the data it read.

Both sources limit maps to rewrites that keep rows in order, which in the terms of [Section 1.1](#11-kinds-of-rewrite) are merging small files and applying deletes; the prototype produces them only for Spark bin-pack rewrites that keep the partition spec, and only when the table property `write.compaction-map.enabled` is set. Sort and z-order rewrites would produce maps approaching one run per row. That limit is economic rather than logical, since a map with one run per row is still exact, and the paper calls it "not fundamental".

On consecutive compactions the two sources differ. The paper has the compactor coalesce overlapping maps, so that a new map points directly at the newest layout and writers never compose maps. The prototype instead composes a chain of maps lazily when a writer needs a mapping. Either is sound if the rules for positions that map nowhere (Section 4) hold at each step.

Nothing in the [table specification](https://github.com/apache/iceberg/blob/26c9544ea4744df3d09bb3a9abcefd43997fa595/format/spec.md) describes maps, and the prototype changes no specification text.

### 1.1 Kinds of rewrite

The word *compaction* is used for several different rewrites, and they differ in exactly what a map records. In this note, as in the [Puffin primer](../proposals/puffin-blob-types-background.md), *compaction* means merging small data files into larger ones, and the other rewrites are named for what they do. They are components rather than kinds of commit: a single `replace` commit may include any number of them, and may apply different ones to different groups of files. Each changes positions in its own way:

| Component | What it does to positions | The map it needs |
|---|---|---|
| Merging small files (compaction) | Each source's rows keep their order and move by an offset into the output | One run per source, or per output a source is split across |
| Applying deletes | Deleted rows are dropped, and later rows move down | A run between consecutive deleted rows; each deleted row is a gap |
| Folding column files into their base file | None, if the rewrite keeps every row, deleted ones included; values change, rows do not | One run per file, from the old file to the new |
| Sorting or clustering (sort, z-order) | Rows are permuted | Close to one run per row |
| Repartitioning (rewriting into a new partition spec) | Rows are distributed among outputs by their new partition | A run per stretch of consecutive rows bound for one output |

Iceberg's rewrite action reads its inputs through the deletes that apply to them, so merging small files in Iceberg also applies deletes, and the prototype's "bin-pack" and the paper's "merge compaction" are the first two rows together. The snapshot records none of this: its operation is `replace` whatever the rewrite did, and its summary does not say which components were applied to which files. A map records only their net effect on positions, the composition of each component's mapping, with the gaps of every component that dropped rows. The prototype builds one map per commit from the commit's groups of files, and leaves out any group whose positions it did not track, such as a group that was sorted. A map may therefore cover only some of a commit's sources; a writer whose deletes name a source it does not cover finds no translation and fails, as it would without maps.

The two races of [Section 4](#4-positions-that-map-nowhere) come from different components. The first reaches its gap through applying deletes: a merge that carried deletion vectors forward onto its outputs instead of applying them would leave no gap, but the conflict would remain, and validation from the read base is what catches it either way. The second needs only that the rewrite write new files, and so arises whatever combination of components a commit includes.

Folding column files is the case the column updates specification has yet to settle ([Section 5](#5-relation-to-other-work-in-this-repository)). A fold that keeps deleted rows leaves every position where it was, and needs a map only to say which file the positions now belong to.

## 2. As a kind of sidecar

The [worked example](sidecars.md#a-second-worked-example-compaction-maps) in the sidecar proposal fills the template's thirteen rows from the prototype. Its findings, restated here:

- **Reliance belongs to every role.** No reader consults a map, and its only consumers are writers committing deletes. The template's reliance property, which asks only what a reader must do, records a trivial answer and misses the question that matters, whether a writer may commit without understanding the map.
- **Subjects can have roles.** A map's subjects are the files a rewrite removed and the files it added, and its usefulness follows the first: once no retained snapshot contains a source file, no transaction that could need the map can still commit. The general rule, under which a sidecar lives while any subject is live, follows the second, and would keep a map for as long as the compacted data.
- **The concurrent commits slot is the kind's reason to exist,** where for column files it records a gap in the retry conditions.
- **Binding by location** makes the map depend on locations being written in one form, which version 4's relative paths make worth stating, and on row positions being stable ([E13](problems.md#e13-row-positions-are-not-required-to-be-stable)).

## 3. As a feature

Under the [condition](feature-versioning.md#when-an-implementation-that-lacks-a-feature-may-proceed) on which a component lacking a feature may proceed, maps classify as follows.

| Role | Classification | Reason |
|---|---|---|
| Reading | Ignorable | A map asserts nothing about rows; the deletes it helps write are ordinary position deletes and deletion vectors |
| Writing | Ignorable | A writer that does not know maps drops the field when it writes a manifest list entry anew ([E25](problems.md#e25-shared-metadata-is-replaced-whole-by-writers-that-understand-only-part-of-it)), and the map is lost. A writer that then needs it finds none and fails the commit, as every writer does today. No unaware writer can make a map wrong, since it relates files that never change. |
| Maintenance | Required, under condition 5 as written | The map file is reachable only through a field older orphan removal does not parse, so that removal deletes it ([E17](problems.md#e17-maintenance-learns-what-to-keep-only-from-snapshot-metadata)). The prototype's own expiration and orphan removal walk the field. |

The maintenance row is the interesting one. Condition 5 makes a feature required for maintenance whenever its files could be deleted by a component unaware of it, whatever the consequence. For maps the consequence is benign: a deleted map file makes the read of a named map fail, and the commit that needed it fails with it, writing nothing. Condition 4 already distinguishes state that survives an unaware writer as *detectably* invalid from state that does not, and the same distinction applied to maintenance would classify maps as ignorable in every role, at the cost of losing them. We would propose that refinement to the feature-versioning note, with maps as its example.

The envelope fields follow from the sidecar template:

| Field | Value |
|---|---|
| `reliance` | Reading and writing ignorable; maintenance as above |
| `refusal-scope` | The commit that would have used the map |
| `scope` | One commit: the data files it removed and those it added |
| `derivation` | Authoritative, since only the rewrite knows where each row went, yet ignorable, because its loss is detectable ([scope and derivation](feature-versioning.md#scope-and-derivation)) |
| `depends-on` | Position delete files or deletion vectors |
| `spec-versions` | Table format version 2 and later |
| `config` | `none`: positions are facts of files, and nothing outside the bytes changes their meaning |

One point needs the versioning machinery rather than the template. The per-run target file was added after the file-level one, which the prototype's schema keeps "for backward compat". A consumer written before the addition would ignore a run's own target and translate a delete into the wrong file, deleting a row that should survive. In the note's terms the addition is a minor revision that is required for writing, and a table containing multi-target maps would record that revision for the writing role.

Version 4 makes the feature matter more than version 3 does. The version 4 draft forbids adding equality deletes, which leaves position deletes and deletion vectors as the only row-level deletes, and those are what every rewrite must account for and what a concurrent rewrite leaves pointing at removed files.

## 4. Positions that map nowhere

The paper argues that a map is *total* for any delete a concurrent transaction can produce: the compaction copies every live row, deletes target only live rows, and so every position a delete names lies in some run. The argument holds when the transaction and the compaction start from the same snapshot. It does not hold when a delete committed between them has already removed a row that the transaction deletes as well, because the compaction applies that delete as it copies, and the row's position falls in a gap.

For a plain delete the gap is harmless, since the row is gone either way. For an update, executed as a delete and an insert, it is not. Suppose transaction T1 updates row *r* by deleting it from file F1 and inserting *r′*, and commits. A compaction C, starting after T1, rewrites F1 with T1's delete applied, so that *r* falls in a gap of C's map, and commits. Transaction T2, which read the table before T1 committed, also updates *r*: it deletes *r* from F1 and inserts *r″*. When T2 commits, F1 is gone, and its delete must be translated through C's map. The position of *r* maps nowhere. If the translation drops it, T2 commits only its insert, and both *r′* and *r″* are live.

What should prevent this is ordinary validation, independent of maps: T1 added a deletion vector for F1 after T2's base snapshot, which is a conflict for T2 under the existing checks. In the prototype the two checks interact in a way that hides it:

1. When T2 commits, `BaseRowDelta.validate` runs the check for compaction conflicts first, "to provide clear, actionable error messages", and throws `CompactionConflictException` before the check for new deletes against the same data files runs.
2. The recovery pattern the prototype documents for applications catches that exception, translates the deletes, and commits again with `validateFromSnapshot(table.currentSnapshot().snapshotId())`, that is, validating from the snapshot current at the retry, after both T1 and C.
3. Translation through the bulk path drops positions in gaps, and the documented pattern counts them as "already deleted during compaction".

Followed as documented, the retry never compares T2's deletes with T1's deletion vector, and the dropped position conceals the conflict. Spark's own row-level operations do not take this path in the prototype, since automatic remapping for application transactions is listed as future work, so they fail with the conflict exception, which is safe. The hazard lies in the pattern offered to applications, and in any future automatic remapping that resets the validation base the same way.

The rule that closes it is one this repository already proposes. [Prose fix 2](prose-fixes.md#2-what-a-retry-validates-against) requires every retry to verify the conditions "against every commit between the version the update was based on and the new current version", and a translated retry is still a retry of the original transaction. Stated for maps:

> A writer that translates position deletes through a compaction map must validate the translated commit from the snapshot its transaction originally read, treating both the files its deletes first named and the files they were translated to as files for which it adds deletes.

The second clause matters because the conflict need not involve the gap. In a second race, T1 reads the table, C compacts F1 with *r* still live, and T2 updates *r* in C's output, writing a deletion vector against the new file. When T1 retries, its delete of *r* translates to a live position in that file, and it commits its own new version of *r* beside T2's. Nothing maps to a gap, so a rule about gaps (that a position mapping to no row may be dropped only if the row was already deleted in the snapshot the transaction read) does not apply; only the check against T2's deletion vector on the translated file catches the conflict.

The [commit-history harness](../../commit-histories) now models both races. Its compaction map slice runs seven scenarios, in which a compaction that writes a map races merge-on-read deletes and updates of one data file, through every interleaving of their reads and commits, under four rule sets that all include prose fixes 1 and 2:

| Writer on retry | Retries | Correct commits | Wrong commits | Protective refusals | Needless refusals |
|---|---:|---:|---:|---:|---:|
| Does not translate | 584 | 0 | 0 | 496 | 88 |
| Translates, validates from the current snapshot (the documented pattern) | 604 | 192 | 20 | 312 | 80 |
| The same, with the rule about gaps | 604 | 184 | 16 | 316 | 88 |
| Translates, validates from its read base | 604 | 112 | 0 | 332 | 160 |

Validation from the read base is the only translating policy that never commits a wrong answer, and with it the rule about gaps is redundant, since any delete that emptied a gap after the transaction's read is itself a deletion vector on the source file added since the base. Its cost is refusal: the retry conditions judge by file, so a translated delete is refused whenever any other deletion vector has reached its source or target file since its read, including one that deleted the same row and so agreed with it. The harness counts 160 such refusals under that policy against 112 correct commits, where a writer that does not translate commits none.

## 5. Relation to other work in this repository

**E1 and prose fix 1.** The second condition of [prose fix 1](prose-fixes.md#1-retry-conditions-for-deletion-vectors-and-column-files) refuses a replace operation over any data file that has gained a deletion vector or position delete since the operation's base, "unless the operation adds, in the same commit, deletion vectors, position delete files or column files against its output files that remove or supply exactly the rows and values those additions did". A compactor that rebases concurrent deletes through its own map is the case that exception was written for. The exception states the outcome without naming the mechanism, and should stay that way; maps are one way to meet it.

**V14 and the Puffin proposal.** [Section 14.18](../proposals/puffin-blob-types-and-compaction.md#1418-positional-invalidation) of the Puffin proposal leaves open whether a blob could be re-bound to the files a rewrite moved its rows into, as Lance remaps index addresses ([Section 13.7](../proposals/puffin-blob-types-and-compaction.md#137-lance)). A compaction map is the input such a re-binding needs. For blob types whose content is keyed by position, such as an inverted index from values to row positions, and for the file and position columns of a secondary index ([V14](problems.md#v14-each-rewrite-disables-a-snapshot-pinned-index-until-it-is-rebuilt)), it suggests a compaction mode beside those of [Section 8](../proposals/puffin-blob-types-and-compaction.md#8-compaction-semantics-candidate-specification-text): `remap`, translating the content through the map instead of rebuilding it. The limitation to order-preserving rewrites carries over, for the reason Section 8 already gives for preferring `rebuild` after rewrites that redistribute rows.

**Recorded context for expressions.** A compaction is the most common re-evaluator of stored expressions: it recomputes statistics over expressions and index inputs in its own session context, which is often not the writers' ([expression analysis, Section 4](../proposals/expression-analysis.md#4-recorded-context)). Content remapped through a map keeps the evaluation it was built under, which avoids re-evaluation altogether, but a target file assembled from several sources then holds content evaluated in several contexts. Remapping would have to require that the sources' recorded contexts agree, as the Puffin proposal requires configurations to agree before blobs are merged, and rebuild otherwise.

**Column files.** Column files are matched to their base file's rows by position, including deleted rows, so a rewrite of their base file must fold them into its outputs or write replacements aligned with them, and the [column updates specification](https://github.com/apache/iceberg/pull/16425) does not yet say what a rewrite does with them. A map would let a rewrite carry column files forward by permuting their rows rather than folding them into its output, which is a question for that specification to decide, not one maps settle.

## 6. Open questions

1. **When a map becomes garbage.** The useful life of a map ends with the expiration of the last snapshot containing one of its sources (Section 2); the prototype keeps it for as long as a manifest names it. A specification should state the earlier point, or explain why a later one is wanted.
2. **Whether a map is checked before use.** A wrong map applies deletes to the wrong rows without any error, which makes it a positive assertion in the [contracts note's](README.md#appendix-b-dimensions-of-the-contract) terms. Cheap checks exist, such as comparing the sum of a source's run lengths and gaps with its row count, and the targets' with theirs.
3. **What rebased deletes mean to an audit.** A compactor that rebases a committed transaction's deletes writes new delete files on that transaction's behalf. They are logically the same deletes, and change data capture and auditing should not report them as new ones; the specification should say so.
4. **Where repair should happen.** Both sources assume that no party sees both conflicting commits, which motivates repair by the writers themselves. Under the REST protocol the catalog validates every commit and so sees both, and version 4 makes a catalog necessary for commits ([catalogs](catalogs.md)). A catalog could tell a client which map to translate through, or hold maps itself. The writer-side design remains the right constraint, since it works with or without such a catalog, but the case for it against catalog-side repair rests on where trust and load should sit, not on the absence of a coordinator.
5. **Whether a rewrite should record what it did.** A translating writer needs only the net mapping, but other consumers need to know which components a commit applied to which files. An index can be remapped through a merge but must be rebuilt after a sort; a materialized view trusts a `replace` to preserve data whatever it did; and column files need to know whether they were folded or carried forward. Today each would have to infer the components from the files, and a per-group record in the snapshot would let it read them instead.
6. **Relative paths.** Maps identify files by location string. A table whose locations are relative under version 4, or that is moved, needs maps that record locations in the same form as its manifests.
