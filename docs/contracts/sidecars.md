# Sidecars: A Common Definition for Auxiliary Files in Iceberg

*A proposal to give one name, one definition and one specification template to a class of files that the Iceberg table specification already contains under several names, so that the next members of the class can be specified, maintained and reasoned about uniformly. It began as Appendix D of the [note on contracts](README.md#appendix-d-sidecars), which now summarizes it and points here.*

**Author:** Alex Cruise  
**Updated:** November 24, 2026  
**Status:** draft, not yet circulated; a [short version](sidecars-short.md) is the one for circulation

Nothing in this proposal changes a field, a file or the behavior of a conforming implementation. Its first two steps are editorial, and the mechanisms that would need a format change are described only so that the label can be judged by its consequences, and are explicitly not requested.

## What we are asking

1. **Of table specification reviewers:** would the specification accept a short section that defines *sidecar*, lists the properties every kind of sidecar has, and classifies the structures the specification already contains? This changes no behavior and renames nothing.
2. **Of the authors of new kinds of sidecar, column files under version 4 being the case in hand:** would they specify the kind by filling a fixed template of properties and rule slots, writing "none" where a slot is empty, so that what has been decided and what has been left open are both visible?

A third step, two generic mechanisms that each need a format change, is described at the end and is not part of the request.

## Existing instances

Iceberg tracks several kinds of file that contribute no rows to a table, describe one or more other files or the table's state, and are meaningless apart from what they describe. The specification introduced each at a different time, for a different purpose, and answered the same questions about each in a different place:

| Structure | Describes | How a reader finds it | What a reader that does not support it must do |
|---|---|---|---|
| Table statistics file (Puffin) | A snapshot | Listed in table metadata under `statistics`, by snapshot id | Ignore it: statistics are "informational" and support "is not required to read the table correctly" |
| Partition statistics file | A snapshot, one row per partition | Listed in table metadata under `partition-statistics` | Ignore it |
| Position delete file (version 2) | The data files it names by path | Tracked as a delete file in a delete manifest | Unstated, though a reader that skipped it would return deleted rows |
| Puffin file of deletion vectors (version 3) | Data files, one per deletion vector | In version 3 a delete-file entry gives the data file, offset and length; in version 4 the data file's own `deletion_vector` field | Unstated, for the same reason |
| Column file (version 4 draft) | A data file or a version 4 leaf manifest | The subject's `column_files` field, which lists the field ids it carries | Unstated; a reader that projects one of its field ids cannot proceed without it |

The questions recur because they are the questions any such file raises: what it describes, how it is bound to that, how it is found, whether a reader may do without it, how it is encoded, and when it becomes garbage. Answering them separately for each kind has had visible costs:

- **Unstated answers.** For three of the five kinds above, the specification never says what a reader that does not support the kind must do. Every implementation infers the answer from the semantics, which is safe only as long as every implementer infers the same thing.
- **Divergent answers.** A version 2 position delete file has a lifecycle of its own, and nothing removes it with the data files it names, so it can outlive all of them. In version 4 a deletion vector is a field of its data file's entry and is removed with it. Neither rule is wrong, but the second was not arrived at by generalizing the first.
- **Maintenance extended kind by kind.** Statistics files are listed in table metadata, yet the Java implementation took four releases to extend orphan removal, expiration and purge to them ([note on index reachability](../proposals/index-reachability.md#icebergs-own-record-with-auxiliary-files)), and purge still leaves replaced statistics files behind. Each new kind has so far been made safe by changes to maintenance in every engine (E17 in the [register of problems](problems.md#e17-maintenance-learns-what-to-keep-only-from-snapshot-metadata)).
- **Rewrite rules written one at a time.** Deletion vectors have their own rule for what a rewrite does with them, and column files need another (V12). The next kind will need a third, along with its own retry conditions (E1, V4).

Version 4 is already moving in the direction this proposal would name. Deletion vectors, tracked as separate delete files in version 3, become a field of the data file's entry in version 4, and column files are introduced the same way: a required structure is referenced from its subject's own entry and committed with it. That is the simplest way of meeting the first of the two constraints proposed below, arrived at independently. The proposal is that the pattern be named, so that it is applied to the next kind deliberately and not rediscovered.

This repository proposes two further kinds, each of which the definition below covers without change: the data-file-scoped index blobs of the [Puffin proposal](../proposals/puffin-blob-types-and-compaction.md), which are discovered and ignorable, and the *format sidecars* of the [note on contracts](README.md#sidecars-for-format-integration), which carry what a data file format cannot hold natively (field ids, type annotations) and whose reliance is declared per kind and, where a kind cannot decide, per instance.

## Definition

A **sidecar** is a file that Iceberg tracks separately from the one or more **subjects** it describes, and whose content has meaning only relative to them. A sidecar contributes no rows to the table by itself.

Two neighboring classes are excluded, each for a reason that matters to maintenance:

- **Metadata files** (manifests, manifest lists, the table metadata file) satisfy every property listed below, but they stand in the opposite relation to reachability. A metadata file is *constitutive*: its content decides which other files belong to the table, and it is garbage when no retained snapshot reaches it. A sidecar is *dependent*: whether it belongs to the table is decided by its subjects, and it is garbage when they are. In the graph that maintenance walks from the catalog's pointer, metadata files are interior nodes and sidecars are attached to the nodes they describe, and a term covering both would hide the difference that expiration, orphan removal and purge turn on.
- **Equality delete files** have no identifiable subjects. An equality delete applies to every data file in its partition with a lower sequence number, a set decided at read time by a rule rather than named, so there is nothing for it to be bound to.

Whether something is a sidecar can depend on the level of the reachability graph from which it is seen. A discovery chain, the numbered metadata files under a root of their own that list discovered sidecars ([note on decoupled index metadata](../proposals/decoupled-index-metadata.md)), is a sidecar of its table, bound to it by the table's UUID, discovered and ignorable. To the index blobs it lists, though, its files are constitutive, since they decide which of those blobs are live. The term therefore names a relationship at one level of the graph, not a fixed kind of file.

Data files are excluded because they contribute rows. Things that are not files, such as table properties and snapshot summary entries, are excluded because they are not separately tracked; some of them raise similar questions under rewrite, but stretching the term to cover them would cost it its connection to reachability, which is where most of its value lies.

## The six properties

Every kind of sidecar has the following properties, and a specification of the kind states each one.

1. **Subjects, scope and derivation.** What the sidecar is about: a data file or a unit within one, a group of data files, a metadata file such as a manifest, a snapshot, or the table. One sidecar may have many subjects of the same scope, as a Puffin file of deletion vectors for many data files does. A kind declares the scopes it admits, and a sidecar of the kind at any other scope is invalid: writers must not commit one, and a reader that meets one refuses it. The subject is not always a data file (column files may belong to a leaf manifest, and statistics files belong to a snapshot), so rules written only for data-file subjects would not cover existing kinds. The specification already makes such declarations, in that `deletion_vector` "may only be set if the tracked file is a data file" and `column_files` "may only be set if the tracked file is a data file or a v4 leaf manifest". A kind also states whether its content is *derived* from its subjects, so that it can be recomputed from them and dropped without loss, as statistics files and index blobs can, or *authoritative*, the only record of what it holds, as deletion vectors and column files are. Scope and derivation together predict most of the rules below: a derived sidecar of an immutable subject never becomes false, while an authoritative one, or one whose subject is a snapshot or the table, has to be kept true by every commit that changes its subject.
2. **Binding.** How the sidecar identifies each subject, for example by a data file's location and size or by a snapshot id. A binding should be fixed by the commit, durable with the sidecar, and verifiable by a reader ([note on contracts, Appendix E](README.md#appendix-e-bindings-between-a-file-and-the-metadata-that-tracks-it)).
3. **Reference.** How a reader finds the sidecar. A *referenced* sidecar is named by its subjects' own metadata, so that a subject acquires or loses it only by a commit that changes the subject's entry. A *discovered* sidecar is found by some other route, such as an index manifest or a discovery chain, and may be committed independently of its subjects. A reference names the sidecar as a whole; locating a part within it, as a deletion vector's offset and length do, is an addressing rule of the kind (the first slot below), not a reference of its own.
4. **Reliance.** For each of reading, writing and maintenance, what a component that does not support the kind must do: proceed as though the sidecar were absent (*ignorable*), or refuse the subjects (*required*). The roles differ often enough that one value cannot serve: a compaction map is ignorable by readers and required by the maintenance that expires its sources ([second worked example](#a-second-worked-example-compaction-maps)). Reliance may also depend on the operation, as it does for a column file, which is required for reading only by a reader that projects one of the field ids it carries.
5. **Encoding.** The physical format: Puffin, a data file format, or something else. The encoding is independent of the other properties, and in particular it is the reference, not the encoding, that makes a sidecar required or ignorable.
6. **Lifecycle.** When the sidecar becomes garbage and which operations remove it. A sidecar is garbage once none of its subjects is live in any retained snapshot. For a referenced sidecar this follows from its subjects; for a discovered one it has to be specified separately. Whether a sidecar whose content is mostly dead may be rewritten to shed it, as the Puffin proposal allows for Puffin files, is a rule of the kind (the fifth slot below).

The dependency of a sidecar on its subjects is stated for the sidecar as a whole, even when its kind divides it into parts that each concern one subject, as a Puffin file of deletion vectors does. The definition does not make such internal structure a concept of its own, because not every kind has it; rules that depend on it belong in the first slot below, and can be generalized later if several kinds turn out to share them.

Stated per snapshot, the dependency is simple. At any snapshot a given sidecar either exists or does not, and if it exists, there is exactly one bitstream for it at its scope: the bytes its binding memorializes. A sidecar is never partly present, and never present in two versions within one snapshot; changing one means writing a new one, which exists from the snapshot that commits it. For a referenced sidecar, existence at a snapshot is decided by that snapshot's own metadata, and so is as reproducible as the snapshot. For a discovered sidecar it is decided by the discovery route when the snapshot is read, which is one more reason discovered sidecars must be ignorable for reading (the second constraint below).

## Slots for kind-specific rules

Most kinds also need rules that apply to them alone. Without a designated place, such rules are written wherever their author first needed them. A specification of a kind of sidecar should instead fill a fixed set of slots, and say "none" explicitly where a slot is empty:

1. **Internal structure and addressing.** How the sidecar is divided into parts and how a reference locates one; for example, a version 4 `deletion_vector` offset and size "must exactly match" the offset and length in the Puffin footer.
2. **Cardinality.** How many sidecars of the kind a subject may have, and how they may overlap; "at most one deletion vector is allowed per data file in a snapshot".
3. **Correspondence with the subject.** What must hold between content and subject beyond the binding; a deletion vector's positions are row positions of its data file.
4. **Replacement and supersession.** What a new sidecar does to older ones and to other structures; a deletion vector "must replace all previously written position delete files", and an update to a data file's deletion vector or column files produces a modified entry and a replaced entry.
5. **Behavior under rewrite.** What compaction and other rewrites of a subject do with the sidecar: carry it forward, merge it, rebuild it or drop it; and whether the sidecar itself may be rewritten to shed content whose subjects are no longer live. Sections 6.4 and 8 of the Puffin proposal fill this slot for blobs.
6. **Concurrent commits.** What a retried commit must check about sidecars of the kind; two deletion vectors added concurrently for one data file conflict, which the Java implementation checks and the specification's list of retry conditions does not yet mention.
7. **Encryption.** Whether and how the sidecar is encrypted with respect to its subject; a column file carries its own `key_metadata`.

## Two constraints that already hold

The definition makes it possible to state two rules that every existing kind already obeys and that no specification text currently says. They are offered as normative text because a future kind that broke either would produce wrong answers.

1. **A required sidecar MUST be referenced from the metadata of every subject that requires it, and MUST be live in every snapshot in which any of those subjects is live.** A commit that gives a subject a required sidecar therefore either commits the sidecar with it or references one that is live in the snapshot the commit is applied to, and a retried commit verifies the latter again. The sidecar's reachability is then exactly the union of its subjects', and expiration, orphan removal and purge treat it and its subjects as one unit without needing to know the kind. Position delete files, deletion vectors and column files all satisfy this in the simplest way, by being committed in the same snapshot as the subjects they are first required for.
2. **A discovered sidecar MUST be ignorable for reading.** Whether a discovered sidecar exists at a snapshot is decided by its discovery route when the snapshot is read, which can change after the snapshot was committed, so two reads of one snapshot may see different discovered sidecars. That is tolerable only if no reader's answer depends on them. Statistics files are ignorable and referenced, which is permitted; the index blobs of the [Puffin proposal](../proposals/puffin-blob-types-and-compaction.md) are ignorable and discovered, which is also permitted.

The first constraint asks that a required sidecar be live wherever its subjects are, not that it be committed with them, although commitment with them is how every existing kind is first written. Commitment in the same snapshot would forbid a rewrite from carrying a required sidecar forward onto its output, which is one of the two ways a compaction can treat a data file's column files (V12), and would forbid sharing a sidecar among subjects committed at different times. The proposal for [managed blob containers](https://s.apache.org/iceberg-managed-blob) depends on both, since a pack of blobs is required by every data file whose rows point into it, and a compaction's output references the packs its inputs referenced, all of them committed earlier. The clause about retries is what sharing costs. A commit that removes the last subject requiring a sidecar concludes from its own base that the sidecar is garbage, while a concurrent commit may have given another subject a reference to it; unless the retry conditions refuse one of the two (the sixth slot), expiration deletes a sidecar that a live subject still requires.

## Keeping the abstraction small

A new abstraction in a specification can fail in two directions. It can *leak*, so that implementations or the wire format start to carry the abstraction itself rather than the things it describes, and every change to the abstraction becomes a change to them. Or it can *accrete*, absorbing every rule an author attaches to it until it becomes a framework that each new kind must satisfy in full. This proposal is built to do neither, by the following rules, which are part of what is proposed:

1. **The label is descriptive, not structural.** No metadata field is named for sidecars, no existing field is renamed, and no implementation is asked to have a sidecar type. A kind of sidecar is specified where it is specified today, in the section of the specification that defines its fields, and the label appears there only as a heading for the template. The term does not appear in the wire format until a mechanism needs it, and the mechanisms below are not requested.
2. **The property list is closed.** The six properties are fixed. A rule that applies to some kinds but not others goes into a slot, not into the definition.
3. **Promotion requires two users.** A rule moves from a slot into the common properties only when at least two kinds fill that slot the same way and a third is expected to. This is how the definition can grow without its growth being guessed at.
4. **Empty slots are stated, not filled.** Writing "none" for a slot costs a word and records a decision; leaving it out leaves a question that the next implementer answers silently. The template's value is in making gaps visible, not in obliging any kind to have a rule in every slot.
5. **The class stays narrow.** Metadata files, equality deletes and things that are not files are excluded even where the properties would fit, because the label is justified by what it says about reachability and lifecycle, and it would say less about them if it covered more.
6. **Plug-ins are an orthogonal question.** Nothing here concerns run-time discovery of implementations, a registry of kinds or extension by third parties, and nothing here rules them out. That mechanism belongs to the note on [versioning by feature](feature-versioning.md), which applies to kinds of sidecar as it does to data file formats and Puffin blob types. The questions arise first for Puffin blob types and are taken up in the [Puffin proposal](../proposals/puffin-blob-types-and-compaction.md), where a blob type is one instance of a kind of sidecar and needs nothing from this proposal to proceed.

The proposal succeeds if the next kind of sidecar is specified in fewer words than the last, and if a maintenance process that knows only the two constraints above can retain and collect it correctly without logic specific to its kind.

## A worked example: column files

The column files of the version 4 draft are the kind currently being specified, and filling the template from what the draft and its dev list threads say shows what the template is for. The entries below reflect the draft as read for the note on contracts and may be out of date.

| Property or slot | Column files |
|---|---|
| Subjects, scope and derivation | A data file, or a version 4 leaf manifest; authoritative |
| Binding | By the subject's own entry, which holds the reference |
| Reference | Referenced, by the subject's `column_files` field, which lists the field ids each carries |
| Reliance | Required, for readers that project any of those field ids; ignorable otherwise |
| Encoding | A data file format, from the closed list `avro`, `orc`, `parquet` |
| Lifecycle | With the subject |
| Structure and addressing | None beyond the file format's own |
| Cardinality | A field id "may appear in `field_ids` of at most one column file" of a subject |
| Correspondence | How a column file's rows correspond to its base file's is under discussion ([file representation](https://lists.apache.org/thread/jbh1gbrso5h6l4by9rh9poy2cjjtb8j0), [metadata representation](https://lists.apache.org/thread/7jryw9dfvc02s411twn4o7s5gjrybfxg)) |
| Replacement | An update produces a modified entry and a replaced entry |
| Behavior under rewrite | Not established here; a rewrite must fold the values into its output or carry the column files forward (V12) |
| Concurrent commits | Not in the specification's retry conditions (V4); [prose fix 1](prose-fixes.md#1-retry-conditions-for-deletion-vectors-and-column-files) proposes the rule |
| Encryption | Its own `key_metadata` |

Two of the thirteen rows are open questions, and one more is a gap the specification has not yet addressed. All three are known to the authors of the column file specification, but the template puts them in a table beside the rows that are settled, and a reviewer of the next kind of sidecar will look for the same thirteen rows.

Two further rows deserve attention beyond the template. The encoding row draws on the same closed list of formats as data files, so any decision to stop writing ORC and Avro in version 4 applies to column files as well. And the correspondence row is where column files are most exposed: their values are matched to the rows of their base file by position, so they depend on the row-position binding more heavily than anything else in the table ([E13](problems.md#e13-row-positions-are-not-required-to-be-stable), [V6](problems.md#v6-a-column-file-is-bound-to-its-data-file-by-location)).

## A second worked example: compaction maps

Column files are a kind the specification is adding; compaction maps are a kind a prototype has added without it, which tests the template from the other side. A [fork of Iceberg](https://github.com/cdouglas/iceberg/tree/7596066e59d695b97fdab37363ddbf822f4aaec2) records, for each compaction, where every surviving row of each removed data file went, so that a concurrent transaction whose position deletes name a removed file can translate them to the files that replaced it, instead of failing. The map is an Avro file in the table's metadata directory, named by an optional field of the manifest list entry, `compaction_map_location`, on the manifest the compaction wrote. Its content is a list of runs, each mapping a range of positions in a source file to a range in a target file. Maps are off by default, and only Spark's bin-pack rewrites produce them, and then only when the rewrite keeps the partition spec. The entries below describe the branch at that commit, and nothing in the specification defines the kind; the [note on compaction maps](compaction-maps.md) treats the mechanism in full.

| Property or slot | Compaction maps |
|---|---|
| Subjects, scope and derivation | The data files one rewrite removed (its sources) and those it added (its targets); authoritative, since only the rewrite knows where each row went, although with row lineage it could be recomputed from `_row_id` |
| Binding | By the location strings the manifests record for sources and targets, and by the ids of the snapshots before and after the rewrite |
| Reference | Referenced, by `compaction_map_location` on the manifest list entry of a manifest the rewrite wrote; a merged manifest carries the locations of the manifests it absorbed |
| Reliance | Ignorable by readers, which never consult it; also ignorable by writers, since a writer without the map fails a conflicting commit as it does today |
| Encoding | Avro |
| Lifecycle | On the branch, until no retained snapshot reaches a manifest that names it |
| Structure and addressing | Per source file, runs of source position, target position and length, each run with an optional target file of its own |
| Cardinality | One per rewrite; a source file is removed once, so at most one map has it as a source |
| Correspondence | Each surviving row of a source maps to exactly one position in a target; a gap is a row the rewrite dropped by applying deletes |
| Replacement | None; a rewrite of a map's targets writes a new map, and consumers compose the two |
| Behavior under rewrite | The map is never rewritten. A rewrite that writes no map, as by an engine without the feature, breaks the chain, and a consumer that cannot compose across it fails the commit |
| Concurrent commits | The purpose of the kind (see below) |
| Encryption | None on the branch |

The kind satisfies both constraints of the previous section in the easiest way, being ignorable and referenced. Four of its rows say more than they appear to.

**Reliance is a property of every role, and for this kind only writers rely.** The definition states reliance as what a *reader* that does not support the kind must do. A compaction map has no readers: nothing that reads the table consults it, and its only consumers are writers committing position deletes. Stated for readers alone, its reliance is a trivial "ignorable", and the question that matters for it, whether a writer may commit without understanding it, has no row in the template. The writer's answer happens to be benign, because a writer without the map is left where every writer is today, failing a conflicting commit. But the kind also shows that a writer can damage the sidecar without reading it. An implementation that does not know the field drops it when it writes the manifest list entry anew ([E25](problems.md#e25-shared-metadata-is-replaced-whole-by-writers-that-understand-only-part-of-it)), and orphan removal that does not know it deletes the map file as unreachable ([E17](problems.md#e17-maintenance-learns-what-to-keep-only-from-snapshot-metadata)). Both losses are detectable: no map is found, or the read of a named map fails, and either way the commit fails without writing anything wrong. Whether a kind's loss can be detected this way is what decides whether writers and maintenance may ignore it. The reliance property should therefore be stated per role (reading, writing and maintenance), as the [note on versioning by feature](feature-versioning.md#when-an-implementation-that-lacks-a-feature-may-proceed) states it for features.

**Subjects can have roles, and the lifecycle follows one of them.** The definition makes a sidecar garbage "once none of its subjects is live in any retained snapshot". A map's targets stay live for as long as the rewrite's output does, which may be indefinitely, so under that rule a map lives as long as the compacted data, and the branch, which ties the map to the manifests that name it, behaves in much the same way. Its use, however, ends with its sources. A transaction that could need the map started from a snapshot that contains a source, and once no retained snapshot contains any source, no such transaction can still commit, since its starting snapshot is gone and its validation fails without the map. The right garbage point is therefore the expiration of the last snapshot containing a source, much earlier than the rule gives. A sidecar whose subjects play distinct roles needs its lifecycle stated in terms of the role that matters, which the template can say in the lifecycle row as it stands, but which the definition's general rule gets wrong.

**The concurrent commits slot is the kind's reason to exist.** In the column file example the slot records a gap in the retry conditions. Here it records the whole design. A transaction that adds position deletes or deletion vectors naming a file that a concurrent rewrite has removed fails with `CompactionConflictException`, translates its deletes through the map (composing maps where one rewrite's targets are another's sources), and retries. A rewrite configured to resolve conflicts does the translation itself for deletes committed while it ran. A delete of a row that the rewrite already dropped maps to nothing and is discarded. None of this changes what a reader sees, because the deletes that reach the table are ordinary position deletes and deletion vectors, and the map has been consulted only to write them.

**Binding by location makes the kind depend on how locations are written.** Sources and targets are identified by the location strings the manifests record. Relative paths in version 4 exist so that a table can be moved, and a map that records locations in a different form from the table's manifests, or that is carried across a move without being rewritten, would match nothing; the consumer would then fail rather than misapply a delete, but the map would be useless. The correspondence row also rests on row positions, which the specification does not require to be stable ([E13](problems.md#e13-row-positions-are-not-required-to-be-stable)): the map records positions as the rewrite's reader assigned them, and a consumer relies on the reader that wrote the deletes having assigned the same positions.

## Consequences of the definition, not requested

Two mechanisms follow from the definition, and each needs a format change; a broader direction lies beyond them. All three are described here so that the label can be judged by its consequences. The mechanisms would be proposed only when at least two kinds of sidecar need them, under rule 3 above, and the direction is not proposed at all.

- **Reliance in the reference.** A reader that does not understand a kind cannot read that kind's specification to learn whether it may proceed, so reliance has to be readable from the reference, at a position defined independently of any kind. An instance could then strengthen its kind's reliance but never weaken it. X.509 certificate extensions carry a critical flag for this reason, and PNG encodes the same distinction in the case of each chunk type's first letter.
- **A carry-forward declaration.** A writer that rewrites a subject but does not understand a sidecar attached to it must either copy the sidecar forward, drop it, or refuse the rewrite, and at present it chooses without guidance from the specification. PNG answers the same question with a further bit per chunk type, saying whether an editor that does not understand the chunk may copy it into a modified image. The Puffin proposal's compaction modes (its Section 8) answer it for blobs; a declaration per kind would answer it for every sidecar (E24, E25).
- **A step toward describing every stored object.** Each of the stored-object dimensions of the [note on contracts](README.md#appendix-b-dimensions-of-the-contract) is a property a kind of sidecar has to state: its scope, how it is referenced, its reliance, the polarity of what it asserts, what its binding memorializes and what a rewrite does with it. A descriptor for kinds of sidecar is therefore where those dimensions meet, and the same envelope could describe other stored objects wherever it fits, metadata files included, with the Puffin proposal's blob type descriptors as one instance. The dimensions that describe formats, stores, commits and operations would remain outside it, which is why sidecars are a step toward that description and not a complete one.

## Relation to other documents

- The [note on contracts](README.md#sidecars-for-format-integration) treats reliance and placement for format sidecars at more length, including the rules by which an instance may strengthen its kind's reliance, and its [Appendix E](README.md#appendix-e-bindings-between-a-file-and-the-metadata-that-tracks-it) sets out the binding protocol the second property relies on.
- The [register of problems](problems.md) records the costs this proposal addresses: E17, E24, E25 and V12, with V4 and E1 for retry conditions.
- The [Puffin proposal](../proposals/puffin-blob-types-and-compaction.md) specifies one kind of sidecar, data-file-scoped blobs, in full, and its descriptor is an instance of the template here.
- The [note on decoupled index metadata](../proposals/decoupled-index-metadata.md) describes a route by which discovered sidecars can be found and collected.
