# Coeffect and Effect Analysis for Iceberg Expressions (Short Version)

*A condensed form of the [note on coeffect and effect analysis](expression-analysis.md), for circulation. The full note remains the reference; where the two differ, the difference is an omission, not a change of design.*

**Author:** Alex Cruise  
**Updated:** November 25, 2026  
**Status:** draft for discussion; specification text is quoted from apache/iceberg main at commit 037d8af

Several Iceberg features store an expression in one context and evaluate it, or trust an earlier evaluation of it, in another.

| Status | Feature | Stored | Evaluated or trusted later by |
|---|---|---|---|
| Specified | UDF definitions | A body in SQL text, per dialect | Every engine that calls the function |
| Specified | REST scan planning | A filter, and the residual returned for it | The planning service, then the client |
| Version 4 | Write defaults | An expression | The writer of each later row |
| Version 4 | `check` constraints | An expression, and its validation status | Writers, and planners |
| Version 4 | `expr-value` statistics | An expression, and bounds on its values | Planners |
| Proposed | Index input expressions | An expression, and an index over its values | Planners |
| Proposed | Materialized views | A query, and its result | Engines that substitute the result for the query |

Each feature has its own rule about which expressions it accepts. The UDF specification summarizes a function in one flag, `deterministic`, and that flag is too coarse for any of them. A feature needs to know two things about an expression. Its *coeffects* are what it reads from its context: the clock, the session time zone, the engine's Unicode tables, other tables, the order of evaluation. Its *effects* are what evaluating it can do: produce a null, raise an error. This note proposes that the specifications define these properties once, and that each feature state its rules as tests of them.

## Why it matters

It would be comfortable to think that these questions settle themselves inside one engine, which knows its own functions, its time zone database and its order of evaluation. That holds only within one query, run by one process. An expression stored in table metadata leaves the process that wrote it. Whatever evaluates it later, or trusts a stored result of it, can differ from its writer in four ways, each harder to see than the one before and each enough to change the answer:

- **Vendor.** Another implementation has its own functions and dialects. The Spark and Trino bodies of one UDF can disagree.
- **Version.** Another release of the engine, or of the runtime beneath it, can bundle a different time zone database or different Unicode tables.
- **Configuration.** The same release can run under different settings: the session time zone, ANSI mode, or a switch such as Spark's `spark.sql.icu.caseMappings.enabled`.
- **Environment.** The same release and settings can inherit different defaults from the host, such as the JVM's default locale, which comes from the operating system unless something overrides it. These defaults can change while a process runs, since any library in a JVM may call `Locale.setDefault`. Leaving that to the user is no answer: a database is expected to notice when a user's mistake would be costly, so a writer should record the values it actually used.

None of the following examples needs a second vendor. One needs only a different release, one only a different configuration, and one only a different host. In each, every component follows its own rules, and none raises an error.

1. **The current time in a default and in a view.** `now()` is a sound `write-default`. In a materialized view over the last seven days, the same function makes the stored result stale at the next day boundary, yet a freshness check that compares source snapshots still judges the view fresh. Whichever way `deterministic` is set, it is wrong for one of the two uses. The draft materialized view specification permits the stale view, since it treats the query as opaque text in an engine's dialect and leaves freshness criteria to each engine. The other features cannot treat a stored expression as opaque.
2. **A time zone database release.** British Columbia moved to permanent UTC−7 in 2026. An engine with time zone database release `2026b` and an engine with an earlier release place the same event on different dates. Statistics written by the first make the second skip a file that holds matching rows.
3. **Case mapping under a locale.** Spark's `lower` follows the JVM's default locale for non-ASCII text. A Bloom filter built under a Turkish locale holds one form of `DİYARBAKIR`. A query planned under any other locale probes for a different form, and skips the file.
4. **A session time zone in a constraint.** `date_format` reads the session time zone. Writers in UTC validate a constraint over it, and a planner in Los Angeles uses the constraint to replace one predicate with another. The query returns eight hours of the previous day's orders and omits the last eight hours of the day asked for.

In the last three examples the planner trusts a stored structure instead of evaluating the expression, and the lost rows leave no trace in the answer. The most exposed features are the ones that exist to avoid evaluation, so no ordinary step of a query checks them. The writer makes the choice; the reader pays for it. The problem is also cheapest to fix now. Once the environment of a stored expression is gone, nothing can recover it.

None of this is new to programming languages. A stored expression is a closure, and where its free variables get their values is the old funarg problem. An expression that reads the evaluating engine's time zone is dynamically scoped. Implicit parameters and coeffect calculi give such dependencies types, and multi-stage programming studies values that cross from one stage to the next. Most of the hazards above concern the converse: a stored *result* reused in place of a fresh evaluation. That is memoization, which is a mere optimization only for pure functions. Incremental computation and build systems treat reuse as a question of dependencies, and in their terms a materialized view's refresh state is a trace that omits the clock. What is new is the shared format. Iceberg stores these closures and results where many engines read them.

## The analysis

One bit cannot distinguish the dependencies that matter. The full note offers a starting vocabulary, open to argument:

| Coeffects: what evaluation reads | Effects: what evaluation can do |
|---|---|
| Fields of the current row | Produce a null |
| Other rows or tables | Raise an error |
| The current time, at a granularity | Fail to terminate |
| Session context: time zone, locale, user | Produce a NaN |
| Implementation tables: Unicode, time zone database, regular expression dialect, math library | Reveal what it read |
| A source of entropy | Write outside the query |
| Evaluation state | Advance state that later evaluations read |
| The definition of a called function, at a version | |

Downstream projects can add kinds of their own, named like blob types (`io.example.reads-enrichment-v1`). A consumer treats an unknown kind as the worst case.

The analysis runs over the whole tree. An application reads and does whatever its function and its arguments read and do, less what the function *discharges*: `coalesce` discharges a null in its earlier arguments, and `date_trunc('hour', now())` reads the clock only to the hour. The central rule is that **a function without a declaration is analyzed as if it read everything and could do everything.** An author who declares nothing loses optimizations, never correctness. Four properties need rules of their own:

- **Clock granularity** bounds how long a result holds. A materialized view needs it to know when its result expires.
- **Algebraic laws** license rewrites. Over doubles, `(a + b) + c` and `a + (b + c)` differ. A function with internal state, such as a seeded generator, changes other rows' values when a rewrite merges its calls or moves a filter past it.
- **Null strictness** licenses adding `a IS NOT NULL`, and file null counts turn that predicate into pruning. It is declared per parameter. `effective_price(discount, price)` is strict in `price` but not in `discount`, and `on-null-input` cannot say so. The safe default claims no strictness, and the connectives, conditionals and short-circuit evaluation each need a rule.
- **UDF bodies** are leaves of the tree. Their declarations must cover the body in every dialect, and an engine that can parse a body checks the declaration against it.

## Recorded context

Many coeffects depend on an environment that differs between engines: the Unicode version, the time zone database release, the collation, the session time zone, ANSI mode. A stored expression should state its intended context: for each such value, whether the expression fixes it, and to what, or whether the evaluator supplies it. The fixed values are chosen deliberately, not copied from the author's session, whose resemblance to any later evaluation is happenstance. A consumer relies on such an expression only if it can evaluate under the fixed values. A feature's test then changes from "reads no implementation tables" to "reads only what it records", and `upper()` over non-ASCII text becomes admissible in an index wherever the Unicode version is recorded. The record must resolve every default and use names that implementations agree on. The current time and entropy cannot usefully be recorded.

## Promises, requirements and refusal

Read as a promise, a declaration is its author's claim. Read as a requirement, it is an instruction to the evaluator. The UDF specification uses both readings without saying which applies, and `on-null-input` already lets conforming engines return different results. A consumer can weigh a promise by its source (the specification, an engine that checked the body, an administrator, or only the author) and by whether it can change results or only save work.

A consumer that meets an unknown function refuses the expression. Each feature fixes what refusal means, operation by operation:

- A writer that cannot enforce a constraint fails the write.
- A planner that cannot analyze statistics reads the files it would have skipped.
- A client that can evaluate a residual itself does so, and one that cannot fails the query.

## Admission by feature

With the analysis defined centrally, each feature's rule becomes a test of computed properties. Take `expr-value` statistics and index input expressions. They may read fields of the row, and may read implementation tables and session settings only as recorded. A planner may skip the files they rule out for a query term that matches exactly under the recorded context, and a consumer that refuses them ignores them. A function passes a feature's test as soon as it declares properties that satisfy it, with no specification change per function.

## What we are asking

1. That the expressions specification define a vocabulary of coeffects and effects, rules for computing them over a whole expression tree, and a way to record the context a stored expression reads.
2. That every function the specifications define, and every UDF, declare those properties. An undeclared property is taken to be the worst case.
3. That every consumer analyze every node of an expression, and refuse an expression it cannot fully analyze. The feature that carries the expression fixes what refusal means.
4. That every feature that uses expressions say which properties it permits, what a consumer may rely on an expression for, and what a consumer does with one it refuses.

The first phase of these changes needs almost no new metadata. It should land before planners begin to rely on stored expressions.

## Three phases

1. **Fence what exists.** Require consumers to refuse unknown functions. State, for each existing feature, what a consumer may rely on and what it does on refusal. Decide whether a planner may rely on a constraint's status.
2. **A vocabulary, and declarations in it.** Define the properties and their computation. Declare them for Iceberg's functions. Give UDFs property declarations, with null strictness per parameter.
3. **Recorded context.** Define how a stored expression records its environment, and record it from the start in features still being designed.

## Open questions

- Which sources of a promise suffice for reliance that changes results?
- How fine should the vocabulary be?
- What does an error mean in a predicate?
- How long should engines keep old environments?
- Where is a context recorded?
- If Iceberg ever admits lambdas, how does a higher-order function declare effects that depend on its arguments?
