# Evaluation Context and Effects in the Iceberg Expressions Specification

*A proposed revision of `format/expressions-spec.md`, with candidate text.*

**Author:** Alex Cruise  
**Updated:** December 15, 2026  
**Status:** draft for discussion; not yet sent to the Iceberg community  
**Text revised:** the Iceberg specifications as they stand in apache/iceberg `main` at commit `3c9c63e`, in which `format/expressions-spec.md` was last changed by `8224af8` (December 11, 2026) and `format/udf-spec.md` by `2234c54` (October 13, 2026); the materialized view draft in [pull request 11041](https://github.com/apache/iceberg/pull/11041) at head `c2e7a62` (December 15, 2026)

## Summary

The expressions specification defines the structure of an expression (constants, field references, function applications and predicates) and its serialization. It does not yet define what an expression depends on beyond the fields that it references. Nor does it distinguish the parties to a stored expression, who usually act at different times and in different software:

- the *author*, a user who adds a default, a constraint, a statistic or an index to a table, and who is unlikely to regard the statement as producing anything for other engines;
- the *evaluators*, the implementations that later evaluate the expression, some of which store results of it;
- the *result readers*, the implementations that later use a stored result in place of evaluating the expression.

The specification does not say what an evaluator does when it cannot evaluate an expression as its author meant it, or what a result reader does when its own evaluation is not comparable with the one whose result it is about to use.

Comparable has a specific sense here. A result reader seldom repeats a result writer's computation. The writer of a Bloom filter over `lower(city)` applies the expression to the values in a file, and a reader applies it to a constant from a query, and the two may never be given the same string. What the reader relies on is a negative fact, that the file does not contain the value sought, and that fact is reliable only if the two applications are of the same function: the explicit arguments differ freely, and everything else that the result depends on (the resolved definitions and the values read from the context) has to be the same on both sides. This revision adds both, in three steps that can be adopted separately:

1. Definitions of these roles, and a requirement that an implementation refuse an expression containing a function reference that it cannot resolve, and decline a stored result when it resolves a reference to a definition other than the one that computed the result, with the consequence fixed by the specification that carries the expression.
2. A vocabulary of *context parameters* (what evaluation reads other than its arguments) and *effects* (what evaluation can do other than return a value), declared properties for every function in `iceberg_functions`, and rules for computing the properties of a whole expression from those of its parts. The parts are the functions that it applies and the predicate operators that it uses (tests, comparisons, `AND`, `OR` and `NOT`). An arithmetic operator such as `+` or `/` is a function application in Iceberg's expression structure, so the rules for functions cover it.
3. A way to bind a context parameter inside a stored expression, a way to record the context under which a stored result was computed, and a rule for when a result reader may rely on such a result.

The argument for the revision is in the [analysis note](expression-analysis.md), and a longer treatment with worked cases and a notation is in the [paper](stored-expressions-paper.pdf). This document contains only what would change in the specification, and the decisions that the community would have to make first. Sections 7 and 8 give the companion changes to the UDF specification and to the draft materialized view specification, without which the revision has little to act on.

## Status of the current specifications

The following was checked against the repository on December 15, 2026.

- **The expressions specification is not versioned with the table format.** It is a separate document, added in June 2026 by [#16652](https://github.com/apache/iceberg/pull/16652), without a format version of its own. Version 4 of the table specification depends on it for three features: `write-default` value expressions, `check` constraints and `expr-value` stats-only fields. A revision adopted before version 4 is finalized therefore applies to every stored expression that will exist, and one adopted afterwards has to treat expressions already stored as having an unknown context.
- **One open pull request changes the document.** [#16972](https://github.com/apache/iceberg/pull/16972), which adds collations for string types, appends `min_code_point` and `max_code_point` to its Appendix A. The candidate text below does not conflict with it.
- **#16972 is a precedent for step 3.** Its `collation-value` stats-only field records the collation version under which bounds were produced, and it permits a reader to use the bounds "only when their collation is the field's collation and their version is the reader's version", or when both versions order the file's code points in the same way. This is a recorded context and a reliance rule for one parameter, written for one feature. The candidate text generalizes the pattern, and open question 4 asks whether `collation-value` should be restated in its terms.
- **Two open pull requests implement the current document.** [#18629](https://github.com/apache/iceberg/pull/18629) (a draft) and [#17343](https://github.com/apache/iceberg/pull/17343) update the Java expression classes. Neither changes a file under `format/`, as far as their file lists show, and both would need to add the new node and the refusal check if this revision were adopted.

## Candidate text

Each subsection gives the location of a change and the text proposed for it. Text in block quotations is candidate specification text; everything else is commentary. Paragraphs within the candidate text that begin "Example (non-normative)" are proposed for inclusion in the specification as illustrations, and do not add requirements. Several of them call functions such as `lower`, `coalesce` and `divide` as though `sql_functions` defined them with the properties shown; the current expressions specification does not define them (Section 4), and the properties are illustrative. The current expressions specification uses "producer" once, for the implementation that creates an expression, and otherwise speaks of implementations and engines. The candidate text replaces "producer" with the roles defined in Section 1, because the existing term covers two parties that the revision has to separate: the party that defined an expression and the party that computed a result from it.

The candidate text does not use the word "coeffect". It separates two things for which that word is sometimes used:

- A *context parameter* is a named value in the context of an evaluation, such as the session time zone. Its value differs from one evaluation to another.
- That a function *reads* a parameter is a property of the function, declared in `reads` and computed for an expression by the rules of Section 2. This is the coeffect in the sense of the paper: a requirement, which does not state or contain the parameter's value.

The candidate text therefore keeps two statements apart, and gives each its own place in metadata:

| | Requirement | Recorded context |
|---|---|---|
| Says | "This expression reads the clock, the session time zone and the release of the time zone database." | "This result was computed at 10:00 on 15 December 2026, in `America/Vancouver`, under release `2026b`." |
| Is a property of | An expression, and through it the function definitions that it calls | One stored result |
| Contains | Parameter names, each with a granularity or a required value where a definition declares one | Parameter names with the values that were observed |
| Is obtained by | Analysis of the expression tree | Observation of the context during one evaluation |
| Changes when | The expression or a function definition changes | Never; another evaluation produces another record |
| Serialized as | `PROPERTIES` | `RECORDED_CONTEXT` |

Analysis of an expression yields the requirement; the requirement tells a result writer which values to record and a result reader which values to compare. The values come from the context of each evaluation and are never derived from the analysis, and a requirement never asserts what a value was. A bind expression is the one construct in which a value appears beside an expression, and it is a third statement, about intent: "this expression is to be evaluated in `America/Vancouver`", which holds for every evaluation and reports none.

### 1. Roles and refusal (step 1)

*Location: "Overview", a new subsection at its end.*

> ### Roles
>
> A stored expression involves several parties, which are often different implementations acting at different times:
>
> * The **author** is the user or application that defines the default value, constraint, statistic or other object that contains the expression, usually as a SQL statement in the dialect of one engine.
> * The **definer** is the implementation that acts for the author: it translates the author's statement into an Iceberg expression and stores the expression in metadata.
> * An **evaluator** is any implementation that evaluates the stored expression, for example a writer that applies a default value or validates a constraint.
> * A **result writer** is an evaluator that stores a result of the evaluation, such as statistics over the expression or the status of a constraint.
> * A **result reader** is an implementation that uses a stored result in place of evaluating the expression, or that compares a stored result with a value that it computes.
>
> One implementation can have several roles. Two sessions of one engine, or two releases of it, are different parties for the purposes of this specification, because they can differ in the values that an expression reads from its context.
>
> The author states what the expression means, and is not expected to know which implementations will evaluate it. The definer is responsible for storing an expression that carries the author's meaning to those implementations: it must resolve function references as described in [Apply function](#apply-function), and it should bind or otherwise specify the context parameters that the expression reads (see [Binding a context parameter](#binding-a-context-parameter)).
>
> *Example (non-normative).* A user runs `ALTER TABLE orders ADD CONSTRAINT day_matches CHECK (order_day = CAST(order_ts AS DATE))` in a Spark session. The user is the author, and that Spark session is the definer. A Flink job that appends to the table next month is an evaluator, and a result writer if it marks the constraint as validated. A Trino query that removes a predicate because the constraint is validated is a result reader.

*Location: "Apply function", the paragraph that begins "Function references are unambiguous", in which "Producers are responsible" becomes "The definer is responsible"; and a new subsection at the end of "Apply function".*

> #### Function resolution
>
> A function reference designates a function by catalog and identifier. A *resolved definition* is the definition that an implementation selects for a function reference and a list of argument types. The same reference can have different resolved definitions in two implementations, or in one implementation at two times, because the function was redefined, because a change of argument type selects another definition, or because the implementations hold different definitions under one name.
>
> The identity of a resolved definition is:
>
> * for a function in `iceberg_functions`, the function name and argument types, since this specification is the definition
> * for a user-defined function, the `function-uuid`, `definition-id` and `version-id` from the [UDF spec][udf-spec]
> * for any other function, undefined; such a function does not have an identity that two implementations can compare
>
> An implementation must resolve every function reference in an expression before it evaluates the expression, stores it, or relies on a result that another implementation computed from it. An implementation that cannot resolve a function reference must refuse the whole expression. It must not substitute a function of the same name from another catalog, and it must not treat the unresolved application as producing null.
>
> Resolving every reference is not sufficient for relying on another implementation's result. A result reader may rely on a stored result only if each function reference has the same resolved definition, by identity, for the result reader as it had for the result writer (see [Reliance on recorded results](#reliance-on-recorded-results)). A result reader that resolves a reference to a definition with another identity, or to a definition without an identity, must not use the stored result.
>
> The specification that carries an expression determines what an implementation does when it refuses one. Iceberg specifications that use expressions must document, for each operation in which an implementation encounters the expression, whether the operation fails or proceeds without the expression.
>
> *Example (non-normative).* A table stores statistics over `local_date(event_ts)`, where `local_date` is a user-defined function referenced without a catalog:
>
> ```
> { "type": "apply", "function": "local_date", "arguments": [ { "type": "reference", "id": 3 } ] }
> ```
>
> The writer of a file resolved the reference to `function-uuid` `42fd3f91-bc10-41c1-8a52-92b57dd0a9b2`, `definition-id` `timestamptz`, `version-id` 2. Three readers encounter the statistics:
>
> | Reader | Resolution | Outcome |
> |--------|------------|---------|
> | A | The same function, definition and version | May rely on the statistics, subject to the other conditions for reliance |
> | B | The same function and definition at `version-id` 3, because the function was redefined after the file was written | Has resolved the reference and may evaluate the expression itself; must not use the statistics, which were computed by another definition |
> | C | No function of that name in the table's catalog | Must refuse the expression; must not use a function named `local_date` from its own built-in functions |
>
> *Example (non-normative).* A `write-default` calls `spark_builtin_functions.to_utc_timestamp`. A writer in another engine cannot resolve the reference. If the table specification states that a writer that refuses a `write-default` fails the write, the writer fails; it does not write null.

*Location: "Field reference", last paragraph, which at present reads "Iceberg specifications should document whether ID references, named references, or both are allowed."*

> The context in which an expression is used determines the type of references that are valid. Iceberg specifications that use expressions must document whether ID references, named references, or both are allowed, and must document the behavior of an implementation that refuses an expression (see [Function resolution](#function-resolution)).

The first half of this step, refusal of an unresolvable reference, needs no new metadata. The second half needs the result writer's resolved definitions to be recorded, which the recorded context of step 3 carries; until then, a result reader can establish identity only for functions in `iceberg_functions`. The current expressions specification already observes that "type changes may change the definition that is resolved for a function name", and the table specification declines the consequence for `check` constraints, whose UDFs are "expected to preserve" their behavior across definition versions while readers and writers "are not required to detect behavioral changes".

Identity by name and argument types is conservative for `iceberg_functions`. A type promotion from `int` to `long` changes the identity of `bucket(16, id)`, although the table specification defines the hash so that the results are equal. A later draft could let the specification state, for each function, the promotions under which identity is preserved.

The requirement of identical resolved definitions may appear more cautious than practice warrants. It is not directed at a hypothetical: each of the following arises from ordinary operation, without an error by any party, and each changes the definition behind a stored expression whose text is unchanged.

1. **Overloads within one context.** A reference designates a name, and the argument types select among the definitions under it. Promoting a column from `int` to `long`, which Iceberg schema evolution permits, can select another definition for every stored expression over that column. Adding a definition has the same effect when the new one is a closer match for types that an older definition accepted through coercion. The current expressions specification acknowledges the first case ("type changes may change the definition that is resolved for a function name") and does not attach a consequence to it.
2. **Versions of a context.** The set of definitions that a name resolves against is itself revised: an engine release changes a built-in function or the library behind it, and a user-defined function receives a new `version-id` whenever it is redefined. The reference is unchanged and unambiguous at each moment, and it designates different code before and after. The correction proposed for SPARK-62544 is an example, since it changes the results of `lower` in one engine for the same input.
3. **Shadowing from a more local context.** The current expressions specification states that "function references are unambiguous and are not interpreted using session context", which excludes shadowing by a session's current namespace. Two forms remain. A catalog name designates a connection configuration, and such names "may differ across environments", so that one reference can reach different catalogs in two deployments. Within an engine, a function registered at a narrower scope (a temporary function of a session, or an engine built-in that takes precedence over catalog functions) can be selected for a name that the definer resolved elsewhere. The shadowing may be accidental, as when a user registers a temporary `lower` for an unrelated purpose, or deliberate, as when a party with the right to create functions in one namespace uses it to alter the evaluation of a `check` constraint or a default that it could not edit.

In each case every implementation resolves every reference successfully, so a rule that requires only resolution does not detect any of them. Comparing the identity of the resolved definitions is the least check that distinguishes these cases from agreement.

The table specification already has the corresponding behavior for one feature: a writer "should set the field stats struct to null if an expression is unsupported" for an `expr-value` field. It does not yet say what a reader does with an `expr-value` field whose expression the reader cannot resolve, or what a writer does with an unresolvable `write-default`.

#### A parallel case: function references in Substrait

[Substrait](https://substrait.io/extensions/), a format for exchanging query plans between engines, meets the same problem and defends against it by different means. It is described here as a second example of the problem and not as a model to adopt: its defenses are stronger than those of the current expressions specification on some points, and they leave gaps of the same kind on others. The following is from its documentation as read on December 15, 2026. "Producer" and "consumer" in this subsection are Substrait's terms for the parties that create and execute a plan.

| Concern | Substrait | Candidate text |
|---|---|---|
| What a reference designates | An extension URN, `extension:<OWNER>:<ID>`, identifying a YAML file of definitions, together with a function signature such as `add:i8_i8`. "A bare function name with no colon is not a function signature and cannot be used to reference an implementation." | A catalog and identifier, with the definition selected by argument types at resolution |
| Which revision of the definition | The URN and the signature do not carry a revision. A plan carries the Substrait version that produced it, which is required in plans from version 0.17.0 onwards. | `function-uuid`, `definition-id` and `version-id`, recorded with each result |
| Declared properties | `deterministic`, default true ("informs a plan consumer on whether it can constant-reduce"); session dependence, default false ("can inform caching systems"); a nullability mode, default `MIRROR` | `reads`, `effects` and `discharges`, default unknown |
| Behavior that engines implement differently | Named options, such as overflow with the values `SILENT`, `SATURATE` and `ERROR`. If one is specified, "the engine would be expected to behave as specified or reject the plan"; if it is omitted, "the consumer is free to choose any supported behavior". | A bind expression, with refusal by an evaluator that cannot evaluate under the bound value |
| An unknown URN or signature | Not stated in the pages consulted | Refusal of the whole expression |

Substrait is ahead of the current expressions specification in two respects. A reference designates a typed signature in a named file of definitions, where an Iceberg function reference designates a name that each evaluator resolves, and a behavior on which engines differ can be stated as an option that a consumer must honor or reject. Three gaps remain.

- **A reference does not designate a revision.** The URN does not have a version segment, and for the extension files that Substrait itself publishes, a deprecated entry's `since` field "follows the Substrait release version", so the plan's version is the only indication of which revision a producer meant. Two consequences follow:
  - A consumer that resolves a signature against the extension files with which it was built, for a plan produced under another Substrait version, can select a different definition from the producer's without either party detecting it.
  - Correct resolution has the consumer resolve each reference as of the plan's version, so the consumer must hold the extension files of every version that it accepts. Substrait remains in its 0.x series, in which a minor version may contain breaking changes.

  The pages consulted do not state the second point as a requirement, and I have not surveyed whether any consumer meets it.
- **The defaults are permissive.** A function without declarations is deterministic and independent of the session, and an omitted option leaves the behavior to the consumer, so the portable meaning of a plan depends on its producer having specified every option that matters. The two declared properties are single bits, which do not say which part of the session a function reads.
- **The design assumes exchange and not storage.** A plan is produced and consumed within one query, by parties that are deployed at the same time, and a version field on the plan is a workable designation under that condition. An expression in table metadata is evaluated for years, against results stored by many result writers. The candidate text therefore takes the opposite defaults, and records the resolved definition with each result instead of relying on a version of the document that carried the expression.

### 2. Evaluation context and effects (step 2)

*Location: a new top-level section after "Structure" and before "Compatibility with REST catalog expressions".*

> ## Evaluation context and effects
>
> The result of evaluating an expression can depend on values that the expression does not contain, and evaluation can do more than return a value. This section defines names for both, so that Iceberg specifications can state which expressions a feature accepts and when a result computed by one implementation can be used by another.
>
> ### Context parameters
>
> A *context parameter* is a named value, other than a field of the current row, that the evaluation of a function reads. The session time zone and the release of the time zone database are context parameters. [Appendix C](#appendix-c-context-parameters) lists the parameters that this specification defines and the form of their values.
>
> A context parameter name without a namespace is reserved for this specification. Implementations may define other parameters under a namespace that they control, using reverse domain name notation, for example `com.example.enrichment-service`. An implementation must treat a parameter that it does not recognize as a parameter whose value it cannot determine.
>
> A parameter may have a *granularity*, which limits what the function can distinguish. A function that reads `current-time` with granularity `day` produces the same result for any two instants within one day.
>
> ### Effects
>
> An *effect* is an outcome of evaluating a function other than returning a non-null value. This specification defines the following effects:
>
> | Effect  | Meaning |
> |---------|---------|
> | `null`  | The function may return null regardless of the nullability and the nullity of its arguments |
> | `nan`   | The function may return NaN when none of its arguments is NaN |
> | `error` | Evaluation may fail without producing a value |
> | `state` | Evaluation changes a value that a later evaluation of the same function reads, and that is not read by anything else |
> | `write` | Evaluation changes something outside the query, such as a table or a log |
>
> An effect name without a namespace is reserved for this specification. Implementations may define other effects under a namespace that they control, using reverse domain name notation, for example `com.example.session-state`. An implementation must treat an effect that it does not recognize as an effect that it cannot exclude: the effect is discharged only where a function's `discharges` lists it by name, rules 4 and 5 do not discharge it, and an expression that has it does not satisfy a use that restricts the effects an expression may have.
>
> An effect is a name and does not take parameters in this version of the specification.
>
> In the definition of `null`, *nullability* is a property of an argument's type, recorded in metadata (whether a field is optional, or whether a function is declared to return null), and *nullity* is a property of an argument's value in one evaluation. A function with the `null` effect may return null even when every argument is a non-null value of a type that does not admit null. A function that returns null only when an argument is null does not have the `null` effect, because the null is then an effect of the argument. Such a function declares that it propagates `null` from that argument, using the `propagates` property defined under [Function properties](#function-properties).
>
> The `nan` effect does not distinguish one NaN from another. IEEE 754 gives a NaN a *representation* beyond the fact of being a NaN: a sign bit and a payload, the leading bit of which distinguishes a quiet NaN from a signaling one. Implementations differ in how much of the representation survives arithmetic, conversion between types and storage, so this specification treats every NaN as the same value:
>
> 1. An evaluator is not required to preserve the representation of a NaN, and is not required to raise the exception that IEEE 754 associates with a signaling NaN.
> 2. A result writer is not required to preserve the representation in a stored result, and may store any NaN as the canonical quiet NaN (`0x7fc00000` for `float` and `0x7ff8000000000000` for `double`).
> 3. A result reader must not assume that the representation was preserved, and must not distinguish one NaN in a stored result from another.
>
> Example (non-normative). A result writer computes `sqrt(x)` for a negative `x` on hardware that returns a NaN with the sign bit set, and stores it through a library that writes the canonical quiet NaN. A result reader that tests the stored value with `IS NaN` obtains true; a reader that compared the stored bits with those of a NaN it had computed itself would distinguish two NaNs, which rule 3 prohibits.
>
> The `error` effect means that evaluation may terminate without producing any value. An evaluation that produces a value has not had the `error` effect, whatever the value is. In particular:
>
> 1. `false` is not an error. A predicate that evaluates to `false`, including the expression of a `check` constraint that a row violates, has produced a value.
> 2. NaN is not an error. A function that returns NaN for an invalid operation, as `sqrt` may for a negative argument, has the `nan` effect and not the `error` effect.
> 3. Null is not an error. A function that returns null where another engine would fail, as a cast of malformed text does in some configurations, has the `null` effect and not the `error` effect.
> 4. An infinity, and a value that results from overflow by wrapping or saturation, are not errors.
>
> A function that fails in one configuration and returns a value in another has different effects in the two, and reads the context parameter that selects between them.
>
> Example (non-normative). Under one engine configuration `divide(quantity, 0)` over integers fails, and under another it returns null. The first has the `error` effect and the second has the `null` effect. In the first configuration the comparison `divide(quantity, 0) > 1` does not produce a value, and the rule under [Errors](#errors) applies. In the second, the comparison receives a null and evaluates to `false` under the rules for [comparisons](#comparisons), which is a value: a `check` constraint with that expression reports a violation, and a filter with that expression omits the row.
>
> The `state` effect covers one case only: a change to a value that later evaluations of the same function read and that is private to that function, such as the position of a random number generator or the next value of a counter. It does not cover a change that is confined to the query or the session and that something other than the same function can observe, as when one function sets a session variable that a different function reads. This specification does not define an effect for such a change, and the behavior of an expression that applies a function making one is undefined.
>
> Example (non-normative). `rand(seed)`, drawing from one generator for each task, has the `state` effect: each call advances the generator, and only later calls of `rand` observe the advance. The seed removes the reading of `entropy` and does not remove the effect. The value that a row receives depends on how many calls preceded it in its task, and therefore on how the rows were divided among tasks and in what order each task read them, so two evaluators with the same seed and the same rows may assign different values to the same row. A function `set_var('k', x)` that assigns a session variable read by `get_var('k')` elsewhere in the same query has neither the `state` effect, because the reader is a different function, nor the `write` effect, because the change does not leave the query. Its behavior is undefined under this specification.
>
> ### Function properties
>
> The *properties* of a function are:
>
> * `reads`: the context parameters that the function reads, each with an optional granularity
> * `effects`: the effects that the function has
> * `discharges`: for each argument position, the effects of that argument that cannot be observed in the result of the function
> * `propagates`: for each argument position, which of `null` and `nan` the function passes through from that argument: when the argument is null (or NaN), the result is null (or NaN)
>
> The effects of a function and the effects of its arguments are separate facts, and both may hold: a function with the `null` effect may also be applied to an argument that has it. For each argument position and each of `null` and `nan`, a definition declares at most one of `discharges` and `propagates`. A definition that declares neither states that the function accepts the value and may or may not return it.
>
> Function properties are part of the definition of a function. Functions in `iceberg_functions` have the properties listed in [Appendix A](#appendix-a-iceberg-functions). A user-defined function has the properties that its definition declares, as described in the [UDF spec][udf-spec].
>
> A function whose definition does not declare properties has *unknown properties*: an implementation must assume that the function reads every context parameter, has every effect, and neither discharges nor propagates an effect of any argument. This includes functions in `sql_functions`, and functions in catalogs that identify the built-in functions of an engine, unless a specification declares their properties.
>
> *Example (non-normative).* Properties that definitions of some common functions could declare:
>
> | Function | `reads` | `effects` | `discharges` |
> |----------|---------|-----------|--------------|
> | A field reference, such as `shipping_city` | the referenced field of the current row, which is not a context parameter | `null` if the field is optional | |
> | `lower(s)`, with case mapping by the Unicode tables of the root locale | `unicode-version` | | |
> | `lower(s)`, as implemented by an engine that consults the default locale of its host | `locale`, `unicode-version` | | |
> | Cast of a `timestamptz` to a `date` | `time-zone`, `time-zone-database` | | |
> | `current_timestamp()` returning a `timestamptz`, also written `now()` or, in SQL, as the keyword `CURRENT_TIMESTAMP` without an argument list | `current-time` with granularity `instant` | | |
> | `current_date()` | `current-time` with granularity `day`, `time-zone`, `time-zone-database` | | |
> | `uuid()` | `entropy` | | |
> | `divide(a, b)` over integers | | `error` | |
> | `get_item(map, key)` | | `null` | |
> | `coalesce(a, b)` | | | argument 0: `null` |
> | `try(e)`, returning null where the evaluation of `e` fails | | `null` | argument 0: `error` |
> | `rand(seed)`, drawing from one generator for each task | | `state` | |
> | `rand()` without a seed, drawing from a generator that each task seeds from a source of randomness | `entropy` | `state` | |
>
> `coalesce` does not need a condition that its last argument be non-null. The `null` effect of argument 1 is not discharged, so `coalesce(a, b)` has the `null` effect exactly when `b` does.
>
> `try` is to `error` what `coalesce` is to `null`, with one difference: it replaces the effect that it discharges with another. `try(e)` does not have the `error` effect of `e` and has the `null` effect in every case, since a null is what it returns for a failure. The composition `coalesce(try(e), d)` therefore has neither effect when `d` has neither. A function may be declared to discharge `error` only if it returns a value for every failure of the argument. A function that intercepts some kinds of failure and not others does not discharge `error`.
>
> *Example (non-normative).* `divide(quantity, divisor)` over integers has the `error` effect. `try(divide(quantity, divisor))` has the `null` effect in its place, and `coalesce(try(divide(quantity, divisor)), 0)` does not have either effect, so it may be used where an expression must neither fail nor return null.
>
> The first row of the table is a field reference, which is a kind of value expression and not a function. It is listed because it has a reading of its own, the current row, that is the ordinary case and is therefore seldom stated. The reading is not a context parameter: the row is the explicit input of an evaluation, and two evaluations are expected to differ in it. Whether an expression reads any field nevertheless determines how a result of it may be reused. An expression that does not read a field (a *row-independent* expression, defined under [Properties of an expression](#properties-of-an-expression)) has one value for each binding of its context parameters, so an evaluator may compute it once for an extent and use the value for every row within that extent. An expression that reads a field has a value for each row, and a stored result of it describes the rows from which it was computed.
>
> *Example (non-normative).* `current_date()` does not read a field, and one evaluation serves every row of a statement. `cast(event_ts AS date)` reads the field `event_ts`, and a stored minimum and maximum of it describe the rows of one file. `event_ts > current_timestamp()` reads both a field and `current-time`: a value computed once does not suffice, because the comparison differs from row to row, and a result stored for a file does not suffice, because the comparison changes as time passes.
>
> `propagates` does not change the effects computed for an expression, since an effect that is not discharged remains an effect of the application under rule 3 whether or not it is declared to propagate. It states the stronger fact that the argument's null determines the result. A function that propagates `null` from every argument and does not have the `null` effect returns null if and only if some argument is null. An implementation may rely on that equivalence: it may return null without evaluating the function when such an argument is null, and may replace `f(a, b) IS NULL` with `a IS NULL OR b IS NULL`.
>
> *Example (non-normative).* Four treatments of a null argument, which the absence of a declaration would not distinguish from one another:
>
> | Function | `effects` | `discharges` | `propagates` | The result is null |
> |----------|-----------|--------------|--------------|--------------------|
> | `lower(s)` | | | argument 0: `null` | if and only if `s` is null |
> | `get_item(map, key)` | `null` | | arguments 0 and 1: `null` | if either argument is null, and also if `key` is absent from `map` |
> | `coalesce(a, b)` | | argument 0: `null` | | only if `b` is null; a null `b` does not make the result null when `a` is non-null, so argument 1 is not declared to propagate |
> | `concat_ws(sep, a, b)`, defined to skip null operands | | | argument 0: `null` | if `sep` is null; the properties do not state the result when only `a` or `b` is null |
>
> `get_item` shows the two sources together: it passes through the null of an argument and adds a null of its own.
>
> ### Properties of an expression
>
> The parameters that an expression reads are its *requirement*. A requirement is a property of the expression. It contains parameter names, with granularities where they apply, and does not contain the values that any evaluation observed; those belong to a [recorded context](#recorded-context).
>
> The properties of an expression are computed from its structure. Operators that SQL writes with symbols, such as `+`, `/` and `||`, are represented in this specification as apply expressions and are covered by rule 3; the tests, comparisons and logical combinations of predicates are covered by rules 4 and 5.
>
> The rules are:
>
> 1. A literal does not read fields or context parameters and does not have effects.
> 2. A field reference reads the field that it references and does not read context parameters. It has the `null` effect if the field is optional. The fields that an expression reads are the fields referenced anywhere within it.
> 3. An apply expression reads the parameters that its function reads and the parameters that each argument reads. It has the effects of its function and, for each argument, the effects of that argument other than those that the function discharges for that argument position.
> 4. A test or comparison reads the parameters that its children read. It has the effects of its children other than `null` and `nan`, which the rules for [tests](#tests) and [comparisons](#comparisons) discharge.
> 5. A logical combination reads the parameters that its children read and has the effects of its children.
> 6. A [bind expression](#binding-a-context-parameter) reads the parameters that its child reads, other than those that it binds, and has the effects of its child.
>
> Rule 1 applies to a *literal*, which is a typed value written in the expression (the `LITERAL` production). Two wider classes of expression are defined by what they read:
>
> | Class | Reads a field | Reads a context parameter | Has the `state` or `write` effect | Its value is the same |
> |-------|---------------|---------------------------|-----------------------------------|-----------------------|
> | Literal | no | no | no | everywhere, by construction |
> | *Constant expression* | no | no | no | for every row and in every context, given the same resolved definitions |
> | *Row-independent expression* | no | may | may | for every row within one context and one extent |
>
> Every literal is a constant expression, and every constant expression is row-independent. Some constant expressions are not literals, and an implementation may replace such an expression with the literal that it computes (*constant folding*) under the following rules:
>
> 1. A constant expression may be folded by the implementation that evaluates the result. The literal depends on the definitions to which that implementation resolved the functions of the expression.
> 2. A folded literal that is stored, or passed to another implementation, is a stored result. A result reader relies on it only if it resolves the functions of the original expression to the same definitions, under the rule for [function resolution](#function-resolution).
> 3. A row-independent expression that is not constant may be folded only under the conditions for [reliance on recorded results](#reliance-on-recorded-results), which add agreement on every context parameter that the expression reads.
> 4. An expression that has the `state` or `write` effect must not be folded.
>
> *Example (non-normative).* `'ZÜRICH'` is a literal. `divide(7, 2)` is a constant expression: it does not read a field or a parameter, and its value is fixed once `divide` is resolved to one definition. `rand(42)` also reads neither and is not constant, because it has the `state` effect. `lower('ZÜRICH')` and `current_date()` are row-independent and are not constant: the first reads `unicode-version`, and `locale` under some definitions of `lower`, and the second reads `current-time`. Replacing `lower('ZÜRICH')` with the literal `'zürich'` is valid for evaluators that agree on those parameters, and is the replacement that fails in the example of the coordinator and its workers below.
>
> *Example (non-normative).* For a table with an optional field `billing_city` and a required field `shipping_city`, the properties of `coalesce(billing_city, lower(shipping_city)) = 'vancouver'` are computed as follows, using the first definition of `lower` above:
>
> | Expression | Rule | Reads | Effects |
> |------------|------|-------|---------|
> | `billing_city` | 2 | | `null` |
> | `shipping_city` | 2 | | |
> | `lower(shipping_city)` | 3 | `unicode-version` | |
> | `coalesce(billing_city, lower(shipping_city))` | 3 | `unicode-version` | none; `coalesce` discharges the `null` of `billing_city` |
> | `'vancouver'` | 1 | | |
> | `coalesce(...) = 'vancouver'` | 4 | `unicode-version` | |
>
> If `shipping_city` were optional, `lower(shipping_city)` and the `coalesce` would both have the `null` effect, and the comparison would discharge it under rule 4.
>
> When two children read the same parameter with different granularities, the expression reads the parameter with the coarsest granularity that distinguishes everything that either child distinguishes. For `hour` and `day` in one time zone, that granularity is `hour`.
>
> *Example (non-normative).* In `order_ts > date_trunc('day', now()) AND order_ts <= date_trunc('hour', now())`, the first comparison reads `current-time` with granularity `day` and the second with granularity `hour`. The conjunction reads `current-time` with granularity `hour`, and its result can change at each hour boundary.
>
> When two children require different values of the same parameter, the expression is not valid, unless a bind expression supplies the value within one of the children.
>
> *Example (non-normative).* A function `f` declares `{ "parameter": "time-zone", "value": "UTC" }`, because its body is defined only for UTC, and a function `g` declares the same parameter with the value `America/Vancouver`. The expression `f(a) = g(b)` is not valid, because one context cannot supply both values. Wrapping `f(a)` in a bind expression that sets `time-zone` to `UTC` makes the expression valid, and it then requires `time-zone` to be `America/Vancouver`.
>
> An evaluator must evaluate all of an expression under one value of each context parameter that the expression reads. An evaluator that evaluates parts of an expression in separate processes must establish that the processes agree on those parameters, or must treat a value computed in one process as a recorded result (see [Reliance on recorded results](#reliance-on-recorded-results)).
>
> *Example (non-normative).* An engine plans the filter `lower(city) = lower('ZÜRICH')` in a coordinator process whose default locale is Turkish, and evaluates it in worker processes whose default locale is English, using a definition of `lower` that reads `locale`. If the coordinator replaces `lower('ZÜRICH')` with the constant that it computes, `zürıch` with a dotless `ı`, the workers compare it with `zürich` and the filter does not match the row. The coordinator must either establish that the workers have the same `locale` or leave the application to be evaluated by the workers.
>
> Iceberg specifications that use expressions must document which context parameters and which effects are permitted in each use, and when and how many times the expression is evaluated.
>
> ### Errors
>
> An evaluation that fails produces neither a value nor a boolean. Unless the specification that carries the expression states otherwise, an evaluator must fail the operation in which the evaluation occurred. An evaluator must not interpret a failed evaluation of a predicate as false.
>
> *Example (non-normative).* The filter `divide(quantity, divisor) > 1` is evaluated on a row in which `divisor` is 0, by an implementation in which integer division by zero fails. The scan fails. The implementation must not omit the row as though the predicate were false.

The following points in this text are decisions and not transcriptions of existing behavior:

- **Rule 5 does not let `AND` and `OR` discharge anything.** The current expressions specification does not specify whether `p AND q` evaluates `q` on a row for which `p` is false. Without that guarantee, `x != 0 AND y / x > 1` may fail on a row in which `x` is 0. A guarantee of left-to-right evaluation with short-circuiting would prevent the failure, and would also prohibit engines from reordering conjuncts, which they do routinely. It would still not permit a discharge, for the reason given in the next item. The candidate text takes the conservative reading and leaves the guarantee as an open question.
- **Guards do not discharge effects.** The analysis works from declared properties and from the structure of an expression, and does not interpret what a condition tests. Concluding that `if_else(divisor != 0, divide(quantity, divisor), 0)` cannot fail requires relating `divisor != 0` to the precondition of `divide`, which is reasoning about values: it differs for each function, and two implementations of differing strength would disagree about which expressions are admitted. The cost falls on authors, who must write `try` where a guard would have been natural, and on evaluators, for which a `try` may be slower than a test.
- **The rule on separate processes is new.** It is the requirement whose absence produced SPARK-62544, in which a driver folded `lower('ZÜRICH')` under one locale and executors evaluated `lower(city)` under another.
- **The default for errors is failure.** The current expressions specification defines the treatment of nulls and NaNs in predicates and is silent on errors. Failure is the conservative choice, and a feature such as `check` constraints may prefer to define an error as a violation.
- **Literals, constant expressions and row-independent expressions are distinguished.** The current expressions specification treats the two words as synonyms ("a constant or literal is the simplest type of value expression"), which is harmless while the only property of interest is the absence of field references. With context parameters the difference matters: an expression without field references is constant only within one context unless it also does not read a context parameter, and the candidate text reserves "constant" for that stricter case, using "row-independent" for the wider one. One subtlety remains outside the candidate text: a literal in the author's language is not always a literal in the stored expression. When an author writes `event_ts > TIMESTAMP '2026-11-01 00:00:00'` against a `timestamptz` field, the definer converts the text to an instant under the session time zone and stores the instant. The stored literal reads nothing, and the conversion that produced it read `time-zone` and `time-zone-database` in the definer's context, which the stored expression does not record. Open question 10 concerns whether it should.
- **Every NaN is one value.** The three rules on the representation of a NaN extend to stored results what the Iceberg specifications already require in three places:
    - The current expressions specification defines `a = b` as true when both operands are NaN, without reference to their bits.
    - The table specification compares floating-point partition values with "NaNs normalized to have only the most significant mantissa bit set".
    - The table specification requires, for the bucket transform, that "all `NaN` bit patterns must be canonicalized to `0x7ff8000000000000L`".

    One passage of the table specification does distinguish NaNs: its recommended sort order places `-NaN` before every other value and `NaN` after every other value, which depends on the sign bit. A result reader that relied on the position of a NaN within sorted stored results would be relying on a bit that rule 2 permits a result writer to discard (item 6 under "Changes required in other specifications"). Rule 1 has a further consequence for the `error` effect: because an evaluator need not raise an exception for a signaling NaN, a function cannot be given the `error` effect on that ground alone.

    The rules make NaNs indistinguishable from one another. They do not decide whether a NaN equals a NaN (open question 9), and they do not make equality on floating-point results safe in general. The usual caveats apply to an expression that can return NaN as they apply to any other floating-point expression: two evaluators may differ in the last bit of a result, and so may disagree about whether an operation returned NaN at all (an operand that rounds to a negative number in one evaluator and to zero in the other gives `sqrt` a NaN in the first only). A difference of that kind arises from the definition of the function or from the implementation that evaluated it, and is the concern of function resolution and the reliance rule. The rules on representation do not address it.
- **Effect names are extensible in the way that parameter names are.** The five effects are those that the uses of expressions in the current specifications need, and the list is unlikely to be complete. A namespaced effect gives an implementation a place for one that this specification lacks, with the conservative reading for every implementation that does not recognize it. The shared state that the definition of `state` leaves undefined is a candidate: an engine could declare it as an effect of its own instead of relying on undefined behavior.
- **`try` has precedents, and none of them discharges `error` as a whole.** As their documentation read on December 16, 2026:
    - Trino's `try(expression)` will "evaluate an expression and handle certain types of errors by returning `NULL`", and lists the kinds that it handles (division by zero, invalid casts and arguments, numeric values out of range, and several JSON errors).
    - Spark provides the behavior function by function: `try_divide`, whose "result is always null if `expr2` is 0", and `try_add`, which is "null on overflow".
    - BigQuery provides a prefix: "If you begin a function with the `SAFE.` prefix, it will return `NULL` instead of an error." The prefix does not apply to operators.

    Each of these intercepts a defined subset of failures, so under the candidate text none of them could be declared to discharge `error` without a statement that the subset covers every failure of the argument. A `try` defined in `sql_functions` would have to specify either that it intercepts every failure or which failures it intercepts, and the second form requires kinds of error, which is a parameter on the effect.
- **Effects do not take parameters.** A context parameter can carry a granularity or a required value, and an effect is a bare name. The author is not aware, so far, of an effect in this setting that needs a parameter in order to be used as the candidate text uses it. The nearest case is the kind of an `error`, which the precedents for `try` already distinguish; the target of a `write` and the scope of a `state` are further candidates. Admitting any of them would require the serialization of `EFFECT` to change from a string to an object, as `PARAM_READ` already permits for parameters.
- **`propagates` is redundant for the computation of effects and is included anyway.** Rule 3 carries an undischarged `null` upward without it, so a specification could let a function whose result is null exactly when an argument is null declare nothing. An empty declaration would then have two readings, that the definer established the propagation or that the definer did not consider nulls, and the equivalence that engines exploit (skipping the call, rewriting `IS NULL`) is sound only under the first. The explicit marker separates the readings, and it is the form in which SQL's `RETURNS NULL ON NULL INPUT` and the UDF specification's `on-null-input` already state the same fact. `propagates` is limited to `null` and `nan` because the other effects are not properties of a value that a function receives: an `error` in an argument that is evaluated prevents the application, and `state` and `write` occur during evaluation of the argument.
- **`state` is deliberately narrow.** A change that a later evaluation of the same function reads can be analyzed locally: it makes the result depend on how many times, and in what order, that one function is evaluated, which is what the reliance rule and `if_else` need to know. A change that other functions can observe couples the functions of an expression to one another, and describing it would require the properties to say which state each function reads and writes, which is a larger design than this revision attempts. The candidate text therefore leaves such functions undefined for the present. A more conservative alternative is available at small cost: require that a function of this kind be left with unknown properties, which excludes it from every use that restricts what an expression may read or do.

#### Predicates as a special case of the analysis

The current expressions specification separates predicates from value expressions and gives the reason in one sentence: `is_empty(str_col)` "is not a valid predicate because it may produce `null`, but `is_empty(str_col) = true` is a valid predicate". That reason is a statement about an effect. With the analysis of this section available, the separation can be derived instead of stipulated:

- A predicate is a value expression of type `boolean` that does not have the `null` effect.
- A test or a comparison is a function that discharges `null` and `nan` in each of its arguments, which is what rule 4 already says.
- `AND`, `OR` and `NOT` are functions over `boolean` arguments, and the requirement of 2-valued logic becomes the requirement that their arguments not have the `null` effect.

The current rule is then the case in which every function is assumed to have the `null` effect. Under the derived rule, `is_empty(str_col)` is a predicate when `str_col` is a required field and `is_empty` is declared without the `null` effect, and `coalesce(is_empty(str_col), false)` is a predicate for an optional field. A function with unknown properties still has to be wrapped as `f(x) = true`, exactly as at present, so an expression that is valid under the current expressions specification remains valid.

The candidate text does not make this change. It would remove a production from the grammar in Appendix B of the expressions specification and the `EXPR | PREDICATE` alternation in function arguments, and it would make the validity of a predicate depend on declared properties and on whether a field is required, so that a schema change from required to optional could invalidate a stored predicate. Open question 8 asks whether the simplification is worth that dependency.

### 3. Binding and recording (step 3)

*Location: continuing the new section.*

> ### Binding a context parameter
>
> A *bind expression* supplies the value of one or more context parameters for its child. Within the child, every function that reads a bound parameter must use the bound value in place of the value in the evaluator's session or host.
>
> The definer should bind every context parameter whose value is part of what the author means by the expression. The value in the definer's own session is part of that meaning only if the author intends it to be. For example, a constraint that a `date` column equals the calendar date of a `timestamptz` column means the date in one particular time zone, and should bind `time-zone` to that zone.
>
> An evaluator that cannot evaluate the child under a bound value must refuse the expression.
>
> *Example (non-normative).* A `check` constraint requires that the `date` field with ID 7 equal the local date of the `timestamptz` field with ID 3. Its author means the date in Vancouver, whichever engine validates the constraint, and binds `time-zone`:
>
> ```
> { "type": "bind",
>   "context": {
>     "time-zone": { "value": "America/Vancouver" },
>     "time-zone-database": { "supplied-by": "recorded" } },
>   "child": {
>     "type": "eq",
>     "left": { "type": "reference", "id": 7 },
>     "right": { "type": "apply", "function": "local_date",
>                "arguments": [ { "type": "reference", "id": 3 } ] } } }
> ```
>
> A writer whose session time zone is UTC evaluates `local_date` under `America/Vancouver`. The bound zone does not bind the release of the time zone database, which the second entry leaves to each evaluator and requires it to record.
>
> For a parameter that the expression does not bind, a bind expression may instead state how evaluators supply the value:
>
> * `evaluator`: each evaluator supplies its own value, once for each `extent`. The extent is `row` or `statement`. A default value of `current_timestamp()` with extent `statement` gives the same value to every row written by one statement.
> * `recorded`: an evaluator may supply any value, and must record the value with every result that it stores (see [Recorded context](#recorded-context)).
>
> *Example (non-normative).* A `write-default` of `current_timestamp()` that is meant to give one value to all rows written by a statement:
>
> ```
> { "type": "bind",
>   "context": { "current-time": { "supplied-by": "evaluator", "extent": "statement" } },
>   "child": { "type": "apply", "function": { "catalog": "sql_functions", "identifier": [ "current_timestamp" ] },
>              "arguments": [ ] } }
> ```
>
> With the extent `row`, each row would receive the time at which it was written.
>
> A parameter that an expression reads and for which the expression states neither a value nor one of these forms is *unspecified*. Iceberg specifications that use expressions must document whether unspecified parameters are permitted in each use.
>
> ### Recorded context
>
> A *recorded context* is a property of one stored result, and not of the expression from which the result was computed. It is a map from context parameter names to values, together with the identity of the resolved definition of each function reference in the expression other than references to `iceberg_functions`. It states the values and the definitions under which a stored result was computed. Iceberg specifications that store the results of expressions, such as statistics over an expression, define where a recorded context is stored.
>
> A result writer must record the value of every context parameter that the expression reads and does not bind, if the parameter is recordable ([Appendix C](#appendix-c-context-parameters)). The recorded value must be the value in effect during evaluation, including a value that the result writer took from a default.
>
> Where a parameter is a name that implementations resolve to a larger definition, such as a time zone identifier, a result writer should also record the resolved value if it is small. For example, a result writer may record the UTC offset that it used for a time zone at a given instant.
>
> *Example (non-normative).* A writer stores bounds for `local_date(event_ts)`, bound to `America/Vancouver` as in the example above, over a file of events from 2 November 2026. It records:
>
> ```
> { "parameters": { "time-zone-database": "2026b" },
>   "functions": [
>     { "function": "local_date",
>       "function-uuid": "42fd3f91-bc10-41c1-8a52-92b57dd0a9b2",
>       "definition-id": "timestamptz",
>       "version-id": 2 } ] }
> ```
>
> The requirement of the expression is `time-zone-database`, and it is the same for every file. The recorded context belongs to this file, and a file written by another result writer may record another release. `time-zone` is absent because the expression binds it. The writer could also record the offset that it applied, `-07:00`, which would let a reader detect that it resolves the same zone to another offset.
>
> ### Reliance on recorded results
>
> A stored result and a value computed by a result reader are *comparable* when both were computed by the same resolved definitions under the same values of the context parameters that the expression reads. Comparability does not concern the arguments: a result writer applies the expression to the rows of a file, a result reader usually applies it to other values, such as a constant in a query, and the conditions below are the same whether or not any argument is common to the two.
>
> A result reader may use a stored result of an expression in place of evaluating the expression, or compare the stored result with a value that it computes, only if all of the following hold:
>
> 1. The result reader has resolved every function reference in the expression, and each resolved definition has the identity that the recorded context gives for that reference ([Function resolution](#function-resolution)).
> 2. For every context parameter that the expression reads and does not bind, the recorded context contains a value, and that value equals the value under which the result reader evaluates.
> 3. The expression does not read a parameter that is not recordable, unless the specification that carries the expression defines when such a result remains valid.
> 4. The expression does not have the `state` or `write` effect.
>
> A result reader may change its own context to satisfy the second condition, for example by evaluating under the recorded time zone. A result reader that cannot satisfy these conditions must not use the stored result. Whether it then evaluates the expression itself or fails is determined by the specification that carries the expression.
>
> A stored result without a recorded context must be treated as computed under unknown values of every parameter that the expression reads.
>
> *Example (non-normative).* An index holds a Bloom filter over `lower(city)` for each file. A result writer adds `lower(v)` to the filter for each value `v` of `city` in the file. A result reader with the predicate `lower(city) = lower('DİYARBAKIR')` computes `lower('DİYARBAKIR')` and probes the filter, and omits the file if the filter reports that the value is absent. The string `DİYARBAKIR` in the query and the strings in the file are different arguments, and the writer and the reader need never have evaluated `lower` on a common input. The report of absence is correct only if `lower` is one function for both, so that a row with the city `DİYARBAKIR` would have been added to the filter as the same string for which the reader probes. If the writer's `locale` was Turkish and the reader's is English, the filter contains `diyarbakır`, the reader probes for another string, and the reader omits a file that contains a matching row.
>
> *Example (non-normative).* Three readers plan the query `local_date(event_ts) = DATE '2026-11-01'` against the file of the previous example, whose recorded bounds are both `2026-11-02`:
>
> | Reader | Context | Outcome |
> |--------|---------|---------|
> | A | `time-zone-database` is `2026b`; resolves `local_date` to version 2 | All conditions hold. The reader omits the file. |
> | B | `time-zone-database` is `2025b`, under which `America/Vancouver` is at UTC−8 on that date | Condition 2 fails. The reader does not use the bounds and scans the file, in which it finds an event at 23:30 on 1 November by its own rules. |
> | C | `time-zone-database` is `2026b`; resolves `local_date` to version 3 | Condition 1 fails. The reader does not use the bounds and scans the file. |
>
> A file written before recorded contexts existed has bounds without one. Every reader treats those bounds as reader B does.
>
> ### Rewriting files that have stored results
>
> An operation that replaces data files with other files holding the same rows, such as compaction, does not require an analysis beyond the one defined above. The implementation that performs it (a *rewriter*) acts in the roles already defined, and which role applies depends on what it does with each stored result of the files that it replaces:
>
> 1. **Recomputing.** A rewriter that evaluates the expression over the rows of a new file is a result writer for that file. It records its own context, and the recorded contexts of the replaced files do not apply to the new result.
> 2. **Carrying forward.** A rewriter that copies a stored result to a new file without evaluating the expression must copy the recorded context with it, unchanged. It must not record its own context for a result that it did not compute. Carrying a result forward is not reliance, and the conditions for reliance do not have to hold for the rewriter.
> 3. **Combining.** A rewriter that derives one result from several stored results, as when it takes the least of the lower bounds of the replaced files, may do so only if the recorded contexts of those results are equal to one another, in parameters and in resolved definitions. The combined result has that recorded context. If the recorded contexts differ, or any is absent, the rewriter must recompute the result or omit it.
> 4. **Relying.** A rewriter that uses a stored result to decide what it does, as when it merges files on the assumption that each is ordered by an expression, or selects files to rewrite by their bounds, is a result reader, and the conditions for reliance apply to it.
>
> A rewriter must not evaluate again an expression whose result is already a value in a row. A value that a `write-default` supplied when a row was written is data, and a rewriter copies it. Unless the specification that carries the expression states otherwise, a rewriter is not required to evaluate a constraint on rows that it copies, and a rewriter that does evaluate one under a context other than that of the original write must not fail or alter the rewrite on account of the result.
>
> *Example (non-normative).* Two files have bounds for `local_date(event_ts)`. File 1 records `time-zone-database` `2025b` and bounds of 1 November for both limits; file 2 records `2026b` and bounds of 2 November for both. A rewriter whose own release is `2026b` compacts them into one file. It must not store the combined bounds 1 November to 2 November under either recorded context, because either context would attribute one of the two bounds to a release that did not compute it. It may evaluate the expression over the rows of the new file and record `2026b`, or it may omit the bounds. Had both files recorded `2026b`, the rewriter could have combined their bounds and recorded `2026b` without evaluating the expression, whatever its own release.

Compaction is the operation most likely to move a stored result away from the context that produced it, because a rewriter is often a different engine from the writers of the files that it replaces, running later and handling results that it did not compute. The candidate text does not give it an analysis of its own. Each thing that a rewriter does with a stored result is recomputation, copying, combination or reliance, and the existing roles cover all four once it is stated which is which. Three consequences follow:

- **Combination is the case most easily mishandled.** Merging the bounds of replaced files is cheaper than reading their rows, and it is sound for a field and unsound for an expression whose replaced results were computed under different contexts. The rule requires the recorded contexts to be equal to one another and does not require them to equal the rewriter's, so a rewriter can combine results that it could not itself have reproduced.
- **Recomputation changes which readers may rely on a result.** After a rewriter recomputes under its own context, a reader that agreed with the original writers and not with the rewriter declines results on which it formerly relied, and the reverse. Query results are unaffected, and the performance of a table can change at a compaction for a reason that is visible only in the recorded contexts.
- **Structures that follow rows across a rewrite carry results forward.** An index whose entries are translated from positions in replaced files to positions in their replacements, without being rebuilt, falls under rule 2: its recorded context is that of the writer that built it, however many rewrites its entries have followed.

The rule on constraints is a decision, and the cautious one. A row that satisfied a `check` constraint when it was written can violate the same constraint when evaluated under another context, and a compaction that failed for that reason would make a maintenance operation depend on the context of whichever engine performs it. Whether such a row should be reported is a question for the table specification.

### 4. Expressions specification, Appendix A: properties of Iceberg functions

*Location: Appendix A of the expressions specification, after the definition of `if_else` and after each table.*

> `if_else` does not read context parameters and does not have effects of its own. Implementations must not evaluate the argument that is not selected if that argument has the `error`, `state` or `write` effect, so on each row only the effects of `condition` and of the selected argument can occur.
>
> That guarantee concerns evaluation and is not a discharge. The properties of `if_else(condition, when_true, when_false)` are computed under rule 3 without reference to what `condition` tests: the expression reads what its three arguments read and has the effects of all three. An implementation is not required, and for the purposes of this specification is not permitted, to conclude from the content of a condition that an effect of an argument cannot occur. An author who needs an expression without the `error` effect removes it with a function that discharges it.
>
> *Example (non-normative).* `if_else(divisor != 0, divide(quantity, divisor), 0)` does not fail on any row, because `divide` is not evaluated where `divisor` is 0. It nevertheless has the `error` effect under this specification, since establishing otherwise would require the analysis to relate the test `divisor != 0` to the condition under which `divide` fails. `coalesce(try(divide(quantity, divisor)), 0)` returns the same values and does not have the `error` effect, by the declared properties of `try` and `coalesce` alone. The guard written as `divisor != 0 AND divide(quantity, divisor) > 1` has the `error` effect and may also fail, because this specification does not define the order in which the operands of `AND` are evaluated.

> Partition transforms do not read context parameters and do not have effects. Each propagates `null` from its source value. The transforms of `timestamptz` and `timestamptz_ns` values are defined on the UTC instant and must not use a session time zone.

If #16972 is merged, `min_code_point` and `max_code_point` take the same sentence, with one difference: both "produce `null` for a `null` or empty input value", so both have the `null` effect.

The current expressions specification does not define any function in `sql_functions`. Under the candidate text every such function has unknown properties, which excludes all of them from any use that restricts what an expression may read. The revision is therefore of limited practical use until some `sql_functions` are given definitions and properties. A first list would need the null-handling functions (`coalesce`, which discharges `null` in every argument but its last), a counterpart for failures (`try`, which discharges `error` and has the `null` effect), the arithmetic operators (with the result type of integer division fixed, since Trino and Spark differ on it), and the string functions under a stated Unicode version.

### 5. Expressions specification, Appendix B: serialization

*Location: Appendix B of the expressions specification, "Value expressions" and "Predicates".*

> ```
> EXPR: LITERAL | REFERENCE | APPLY | BIND
>
> BIND: { "type": "bind", "context": CONTEXT, "child": EXPR | PREDICATE }
> CONTEXT: { PARAM_NAME: PARAM_BINDING, ... }
> PARAM_BINDING: { "value": VALUE }
>     | { "supplied-by": "evaluator", "extent": EXTENT }
>     | { "supplied-by": "recorded" }
> EXTENT: "row" | "statement"
>
> RECORDED_CONTEXT: { "parameters": { PARAM_NAME: VALUE, ... }, "functions": [ RESOLUTION* ] }
> RESOLUTION: { "function": FUNC_REF, "function-uuid": string, "definition-id": string, "version-id": integer }
>
> PARAM_NAME: string
> ```
>
> A bind expression whose child is a predicate is a predicate, and is added to the `PREDICATE` production.
>
> ```
> PROPERTIES: { "reads": [ PARAM_READ* ], "effects": [ EFFECT* ], "discharges": [ DISCHARGE* ], "propagates": [ PROPAGATION* ] }
> PARAM_READ: PARAM_NAME
>     | { "parameter": PARAM_NAME, "granularity": NAME }
>     | { "parameter": PARAM_NAME, "value": VALUE }
> DISCHARGE: { "argument": integer, "effects": [ EFFECT* ] }
> PROPAGATION: { "argument": integer, "effects": [ ("null" | "nan")* ] }
> EFFECT: "null" | "nan" | "error" | "state" | "write" | NAMESPACED_NAME
> NAMESPACED_NAME: string
> ```
>
> `PROPERTIES` is the serialization of function properties for use by other specifications. Argument positions are numbered from 0. A `PARAM_READ` with a `value` states that the function is defined only under that value of the parameter.

An implementation written against the current expressions specification, without this revision, fails to parse an expression that contains a `bind` node, which is the behavior that step 1 requires of it. The wrapper form was chosen over a `context` field on `APPLY` for that reason: an unrecognized field on a known node type is more likely to be ignored than an unrecognized node type.

### 6. Expressions specification, Appendix C (new): context parameters

*Location: a new appendix of the expressions specification.*

> ## Appendix C: Context parameters
>
> | Parameter            | Value                                                                 | Granularity | Recordable |
> |----------------------|-----------------------------------------------------------------------|-------------|------------|
> | `current-time`       | A `timestamptz_ns` value                                              | `instant`, `hour`, `day` | Yes, as the instant that was bound |
> | `entropy`            | None                                                                  |             | No |
> | `time-zone`          | An IANA time zone identifier or a UTC offset                          |             | Yes |
> | `time-zone-database` | An IANA time zone database release, for example `2026b`               |             | Yes |
> | `locale`             | A BCP 47 language tag; the root locale is `und`                       |             | Yes |
> | `unicode-version`    | A Unicode version, for example `16.0`                                 |             | Yes |
> | `current-user`       | A string                                                              |             | Yes |
>
> *Example (non-normative).* An expression that calls `current_date()` has the requirement `current-time` with granularity `day`, `time-zone`, `time-zone-database`. A result of it, computed by one evaluator, has the recorded context:
>
> ```
> { "parameters": { "current-time": "2026-12-15T10:00:00.000000000-07:00",
>                   "time-zone": "America/Vancouver",
>                   "time-zone-database": "2026b" },
>   "functions": [ ] }
> ```
>
> A recorded value of `current-time` permits a result to be reproduced. It does not make a stored result current, and a specification that stores results of expressions that read `current-time` must define when such a result expires.
>
> The granularities `hour` and `day` are measured in the time zone given by `time-zone`, and a function that reads `current-time` with either granularity also reads `time-zone` and `time-zone-database`.

The list is deliberately short, and each entry corresponds to a failure that has been reproduced or constructed from documented behavior. Two parameters discussed in the analysis note are absent. The implementation of the numeric functions (the difference between `Math.sin` on Java 11 and Java 17) does not have an identifier on which implementations agree, so a function that depends on it can only have unknown properties until the function is defined exactly. Collation is absent because #16972 attaches it to the field's type, where a function reads it as part of its argument.

### 7. UDF specification

The UDF specification is versioned separately (`format-version` must be `1`), and no open pull request changes it. Its present wording on the properties of a function is as follows.

| Field | Where | Present text |
|---|---|---|
| `deterministic` | Definition version; optional, default `false` | "Whether the function is deterministic." |
| `on-null-input` | Definition version; optional, default `call` | "provides an optimization hint for query engines"; under `return-null`, "the function always returns `NULL` if any input argument is `NULL`"; under `call`, "the engine must execute the function even if some inputs are `NULL`" |
| `return-nullable` | Definition; optional, default `true` | "A hint to indicate whether the return value is nullable or not." |
| `properties` | UDF metadata; optional | "Entries in `properties` are treated as hints, not strict rules." |

The specification does not define "deterministic". The single sentence in the table is all that it says, and the examples set the flag to `true` on bodies such as `x + 1` without comment. The table specification nonetheless relies on the flag for correctness: a UDF used in a `check` expression "must declare `deterministic` as true". A field that one specification leaves undefined is therefore a precondition in another, and the reading that an author is most likely to give it (the function returns the same result when called twice in one query) is weaker than the reading that a `check` constraint needs (the function returns the same result for every engine that will ever evaluate the constraint).

Three further observations bear on the candidate text:

- The flag belongs to a definition version and not to a representation, so one value covers the Spark and the Trino body of the same version, and the specification does not say that the bodies must agree with each other.
- `on-null-input` is called a hint, and its two values are phrased as a statement of fact and as an obligation respectively. An engine that skips the call under `return-null` and one that makes the call return different results whenever the statement of fact is false.
- The name `properties` is taken, for a map of hints at the top level of the metadata, so the new field needs another name.

*Location: "Definition Version", field table.*

> | Requirement | Field name              | Type                        | Description |
> |-------------|-------------------------|-----------------------------|-------------|
> | *optional*  | `deterministic`         | `boolean` (default `false`) | Whether repeated evaluation by one engine within one query returns the same result for the same arguments (see [Evaluation Properties](#evaluation-properties)). |
> | *optional*  | `evaluation-properties` | `object`                    | The [function properties](expressions-spec.md#function-properties) of this definition version. |
> | *optional*  | `properties-source`     | `string` (`"author"`, `"administrator"` or `"engine"`, default `"author"`) | The party that vouches for `evaluation-properties`. |

*Location: a new subsection after "Null Input Handling".*

> #### Evaluation Properties
>
> `evaluation-properties` declares what every representation of the definition version reads and does, using the `PROPERTIES` serialization of the [expressions spec](expressions-spec.md#appendix-b-json-serialization). The declaration must cover the function body and every function that the body calls, in every representation. A definition version without `evaluation-properties` has unknown properties.
>
> The declaration is a statement by the party in `properties-source`. The value `engine` states that the engine that created the definition version analyzed each representation that it was able to parse and found that the representation reads and does no more than is declared. Iceberg specifications that use expressions document which sources are acceptable for each use.
>
> All representations of a definition version must produce the same result for the same arguments under the same values of the declared context parameters. A definition version whose representations are known to differ must not declare `evaluation-properties`.
>
> `deterministic` is a statement about one engine and one query. A value of `true` states that the function does not read `entropy`, does not have the `state` effect, and reads `current-time` only as the engine binds it for the query. It does not state that the function returns the same result in another session, under another configuration, on another host, or in another engine, and a result reader must not rely on it for a result that another implementation stored. If both fields are present, a `deterministic` value of `true` must be consistent with `evaluation-properties`.
>
> *Example (non-normative).* A definition version of `local_date`, whose bodies cast a `timestamptz` to a `date` in the session time zone:
>
> ```
> { "version-id": 2,
>   "deterministic": true,
>   "evaluation-properties": {
>     "reads": [ "time-zone", "time-zone-database" ],
>     "effects": [ ],
>     "discharges": [ ] },
>   "properties-source": "engine",
>   "representations": [
>     { "type": "sql", "dialect": "spark", "sql": "CAST(ts AS DATE)" },
>     { "type": "sql", "dialect": "trino", "sql": "CAST(ts AS DATE)" } ],
>   "timestamp-ms": 1797292800000 }
> ```
>
> `deterministic` is `true` and correct: within one query, one engine returns the same date for the same timestamp. The function is not usable in a `check` constraint or in statistics on that account. `evaluation-properties` states what an evaluator in another session has to match.

*Location: "Null Input Handling", replacing the first sentence and item 1.*

> `on-null-input` states how the function behaves when an input argument is `NULL`:
>
> 1. `return-null` states that every representation returns `NULL` if any input argument is `NULL`, which is the statement that the function propagates `null` from every argument (`propagates` in `evaluation-properties`). A definition version must not declare `return-null` unless this holds, and must not declare `evaluation-properties` that contradict it. An engine may return `NULL` without evaluating the function, and may rewrite `WHERE f(a,b) > 0` as `WHERE a IS NOT NULL AND b IS NOT NULL AND f(a,b) > 0`. Because the rewrite can change the result of a query when the statement is false, Iceberg specifications that use expressions document which values of `properties-source` permit it.

*Location: "Definition", description of `return-nullable`.*

> Whether the return value can be `NULL`. Default: `true`. A value of `false` states that the function does not have the `null` effect and that it discharges the `null` effect of every argument.

Four decisions are embedded in this text.

- **`deterministic` is narrowed and kept.** Removing the flag would break every existing definition, and defining it as "reads nothing" would turn existing good-faith declarations into false ones. The candidate text gives the flag the meaning that authors already assume and moves reliance across engines to `evaluation-properties`. The `check` rule in the table specification then has to change with it (item 2 of the list above), since `deterministic` no longer suffices for a constraint.
- **Representations must agree.** This is a new requirement. Without it a declaration can be true of each body and false of the function.
- **`on-null-input` remains one value for all parameters.** The analysis note argues for strictness per parameter, which would be a new field on each parameter. It is omitted here to keep the patch small, and it is the natural next addition.
- **The new fields are optional in format version 1.** An implementation written against the present specification ignores them and sees a definition with unknown properties, which is safe. Whether the UDF specification permits optional fields to be added without a new format version is for its maintainers to say.

### 8. Materialized view specification (pull request 11041)

The draft adds materialized views to `format/view-spec.md`. A separate [review note](../contracts/materialized-views.md) examines it as a derived structure, against an earlier head (`7d336c3`); its candidate texts 1 to 4 are unaffected by what follows, and this section replaces its candidate text 5 with a form that uses the parameters of Appendix C.

A view's query is SQL text in an engine's dialect, which the Iceberg specifications do not parse. The rules of Section 2 therefore cannot be applied to it by a reader, and what the query reads has to be declared by the engine that created the view version, which did parse it. The draft does not provide a place for such a declaration at present, and its own text shows why one is needed:

- **The running example reads the evaluation context.** Appendices A and B of the draft define `event_agg_mv` as `SELECT COUNT(1), CAST(event_ts AS DATE) FROM events GROUP BY 2`. If `event_ts` is a `timestamptz`, the cast reads the session time zone and the release of the time zone database. Two engines in different zones assign some events to different dates, and under the second example criterion of the draft's Appendix B ("fresh if dependencies are unchanged") each judges the other's storage table fresh.
- **The refresh state records sources only.** Its fields are `refresh-start-timestamp-ms`, `view-version-id` and `source-states`. A query over `now()` or `current_date` has an input that none of these captures, and the second example criterion judges such a view fresh for as long as its sources do not change.
- **Freshness is left to each engine.** "Each engine decides when it can read a materialized view's storage table instead of evaluating the view query." That position is coherent, and the candidate text keeps it: the additions are optional fields and conditions on the examples in the draft's Appendix B, and they do not define freshness. The `functions` part of a recorded context also gives a refresh a place to record the definition versions of the UDFs that the view query called, which the source states do not cover.

*Location: "Versions", field table of the view version.*

> | Requirement | Field name             | Description |
> |-------------|------------------------|-------------|
> | _optional_  | `context-dependencies` | A list of the [context parameters](expressions-spec.md#context-parameters) that the view query reads, each serialized as a `PARAM_READ` |

> `context-dependencies` is set by the engine that creates the view version, after analyzing the query, or by the author. An empty list states that the result of the query depends only on its sources. A view version without the field states nothing about what the query reads.
>
> *Example (non-normative).* For `event_agg_mv` of [Appendix A](#materialized-view-example), where `event_ts` is a `timestamptz`, the engine that creates the view version sets:
>
> ```
> "context-dependencies": [ "time-zone", "time-zone-database" ]
> ```
>
> For a view whose query selects `WHERE event_ts > current_date - INTERVAL '7' DAY`, it sets:
>
> ```
> "context-dependencies": [
>   { "parameter": "current-time", "granularity": "day" }, "time-zone", "time-zone-database" ]
> ```

*Location: "Refresh state", field table and following paragraph.*

> | Requirement | Field name | Description |
> |-------------|------------|-------------|
> | _optional_  | `context`  | A [recorded context](expressions-spec.md#recorded-context): the values of the view's `context-dependencies` under which the refresh evaluated the query |

> A writer that refreshes a view version with `context-dependencies` must set `context` to the value of every listed parameter that is recordable. If the list contains `current-time`, the writer must evaluate the query with the current time bound to `refresh-start-timestamp-ms`, and that timestamp is the recorded value.
>
> *Example (non-normative).* The refresh state of `event_agg_mv` after a refresh by an engine in Vancouver:
>
> ```
> { "view-version-id": 1,
>   "refresh-start-timestamp-ms": 1573518435000,
>   "source-states": [ { "type": "table", "catalog": "prod", "namespace": [ "default" ], "name": "events",
>                        "uuid": "d4a10b5c-1e8a-4b72-9d67-3f4a8c9e1b2d",
>                        "snapshot-id": 6148331192489823102, "ref": "main" } ],
>   "context": { "parameters": { "time-zone": "America/Vancouver", "time-zone-database": "2026b" },
>                "functions": [ ] } }
> ```

*Location: Appendix B of the materialized view draft, Example 2, after the freshness criteria.*

> These criteria apply only to a view version whose `context-dependencies` is present. For such a view, an MV is fresh only if, in addition, every parameter in the recorded `context` other than `current-time` has the same value in the reader's context, and, if the view reads `current-time` with a granularity, the present falls in the same interval of that granularity as `refresh-start-timestamp-ms`. A view that reads `current-time` without a granularity, or reads `entropy`, is never fresh under these criteria. A reader applies these criteria to a view version without `context-dependencies` only after analyzing the view query itself.
>
> *Example (non-normative).* A reader in Los Angeles finds `events` unchanged at the recorded snapshot and `time-zone` recorded as `America/Vancouver`. Under these criteria `event_agg_mv` is not fresh for that reader, because the reader would assign events in the hour after midnight in Vancouver to the previous date during the winter. The reader evaluates the view query, or evaluates under the recorded zone if its user accepts dates in that zone.

The last sentence of the first addition matters for older writers. A writer that does not know the field and rewrites the view version drops it, and the view then states nothing about its query, which loses an optimization and does not make a false claim.

The text depends on the expressions specification for the parameter names and for the form of a recorded context. If the materialized view draft is adopted first, which is likely given that the pull request is approved and a vote on it was called on November 16, the two optional fields can be added afterwards without invalidating stored metadata, since their absence is defined to state nothing.

## Related work in other table formats

Other table formats store expressions, and their specifications and open proposals were read on December 16, 2026 for comparison. Two of the proposals bear directly on this draft.

| Format and feature | Status | Stored form | Treatment of evaluation context |
|---|---|---|---|
| Delta Lake: generated columns, `CHECK` constraints, column defaults ([protocol](https://github.com/delta-io/delta/blob/cae6a9e54cb02c63e2d8492a3b4e10bfe27ce145/PROTOCOL.md)) | Adopted | SQL text ("SHOULD be parsed as a SQL expression"); a dialect is not designated | Not addressed. Determinism is checked by the Spark implementation and is not a protocol requirement |
| Delta Lake: collated strings ([RFC](https://github.com/delta-io/delta/blob/master/protocol_rfcs/collated-string-type.md), [#2894](https://github.com/delta-io/delta/issues/2894)) | Proposed | Statistics in `statsWithCollation`, keyed by `Provider.Name.Version`, for example `ICU.en_US.72` | Recorded with each statistic: "Statistics are annotated with versioned collations to guarantee correctness." The schema carries the collation without a version |
| Delta Lake: expression statistics ([#8247](https://github.com/delta-io/delta/issues/8247)) | Proposed | An apply expression "in the JSON serialization of Iceberg's expressions spec" | Bound: "Every input that changes the results, such as a Unicode version or a time zone, is fixed by the function name or given as a literal argument" |
| Paimon: generated columns ([schema spec](https://paimon.apache.org/docs/master/concepts/spec/schema/)) | Adopted | SQL text over a closed list of functions, evaluated by Paimon's own transforms | Prohibited: types whose results "can depend on a writer's default time zone" are rejected, and readers "must not assume that the expression is an invariant or infer partition filters from it" |
| Hudi: expression index ([SQL DDL](https://hudi.apache.org/docs/sql_ddl)) | Adopted | A function name and a map of options; "a valid Spark SQL function" | Not addressed. `from_unixtime` and `hour` are permitted, and the definition does not have a time zone field |
| DuckLake: defaults, views, macros, sort expressions ([specification](https://ducklake.select/docs/stable/specification/tables/overview)) | Adopted | SQL text with a `dialect` field | The dialect is recorded. A dialect version, a time zone and a locale are not |

The treatments are of four kinds: silence, prohibition, binding and recording. The last three correspond to parts of this draft. Prohibition is the rule for a use that admits only expressions with an empty requirement. Binding is the `bind` expression of Section 3 with every parameter given a value. Recording is the recorded context, adopted for one parameter.

**The Delta proposal for collated strings is a second instance of a recorded context.** Like `collation-value` in Iceberg's #16972, it places the version beside the stored result and not in the schema, and it requires equality of versions before a reader relies on the result ("It should also not use the statistics from `ICU.en_US.69` because the collation version number does not match"). Two formats have therefore arrived at the structure that Section 3 generalizes.

**The Delta proposal for expression statistics depends on the specification that this draft revises, and takes the other approach to context.** It serializes expressions with Iceberg's grammar, and requires that a function name "identify exactly one behavior across all implementations", so that a Unicode version becomes an argument, as in `example_engine.upper(name, '15.1')`. Compared with this draft:

1. The two agree on function identity. The Delta rule that a reader "uses an entry only if it evaluates the predicate's function with the behavior that the entry's registration identifies" is the rule of Section 1 on resolved definitions, stated for a name that is assumed to have one definition.
2. Binding every input suits statistics, where the definer intends one value for all evaluations. It cannot express an input that belongs to the evaluator, such as the clock of a `write-default`, and the Delta proposal does not need to, because it covers statistics only.
3. Binding in the function name moves the context into the catalog of functions: each Unicode version or time zone database release is a distinct name or argument, and a result writer that cannot evaluate under the bound value cannot contribute a result. A recorded context lets each result writer compute under the value that it has, at the cost of results that some readers decline.
4. A revision of Iceberg's expression grammar that adds a `bind` node changes a serialization on which another format's proposal relies. An implementation of the Delta proposal that does not recognize `bind` fails to parse, which is the behavior that Section 1 requires.

Reports against Delta implementations show two of the failures that motivate this draft. In [delta-rs #4992](https://github.com/delta-io/delta-rs/issues/4992), a row is committed under `CHECK (n / 2 = 3)` that Spark refuses, because the two implementations evaluate the division differently, and a maintainer notes that the "protocol doesn't define which sql dialect needs to be followed". In [delta #2343](https://github.com/delta-io/delta/issues/2343), a table partitioned by a date generated from a timestamp returns incorrect results when it is written under one session time zone and read under another; the report was closed without a correction.

## Changes required in other specifications

The candidate text obliges other specifications to document several behaviors, and it has little effect until they do.

1. **Table specification, `write-default`.** State when and how many times the expression is evaluated (the `extent`), that a writer that refuses the expression fails the write, and which parameters are permitted. The example of a default value given in the current expressions specification, `current_timestamp()`, reads `current-time`.
2. **Table specification, `check` constraints.** Replace "must be pure" and "must declare `deterministic` as true" with a rule in terms of properties: reads only bound or recorded parameters, and has neither `state` nor `write`. State what an `error` means, and whether a planner may rely on a constraint's status.
3. **Table specification, `expr-value` stats-only fields.** Add a recorded context to the field's type-specific fields, as `collation-value` has `version`, and state that a reader applies the reliance rule before pruning.
4. **UDF specification.** Section 7 gives candidate text.
5. **Materialized view specification.** Section 8 gives candidate text against the open draft.
6. **Table specification, sort order of NaN.** The recommended order "`-NaN` < `-Infinity` < … < `Infinity` < `NaN`" distinguishes NaNs by sign. State that a reader must not infer the position of a NaN in stored data or stored results from its sign, or define the order for a single canonical NaN.

## Open questions

1. **Should the revision land before version 4 is finalized?** The refusal of unresolvable references in step 1 does not change the metadata format and could be adopted at any time. Steps 2 and 3 add a node type and a recorded context, and expressions stored without them cannot be repaired afterwards, because the context in which they were evaluated is not recoverable.
2. **Is one `bind` node the right carrier for both bound values and the `supplied-by` forms?** The alternative is to keep `bind` for values only and to place the `supplied-by` forms in the specification that carries the expression, since the extent of a `write-default` is arguably a property of the feature and not of the expression.
3. **Should `AND` and `OR` guarantee an order of evaluation?** See the commentary on rule 5.
4. **Should `collation-value` be restated as a recorded context?** The mechanisms are the same, and #16972 additionally permits reliance across versions that order a file's code points identically. That refinement, a compatibility relation between two values of a parameter, does not have a counterpart in the candidate text, which requires equality.
5. **Who may declare the properties of an engine's built-in functions?** A catalog name such as `spark_builtin_functions` identifies functions that this specification does not define. Their properties are unknown unless the engine publishes them, and neither the current expressions specification nor the UDF specification has a place for an engine to do so.
6. **How fine should granularity be?** The candidate text defines three granularities for one parameter. Weeks and months do not nest, and the analysis note describes the general rule; the specification may not need it.
7. **Should a stored expression be able to pin a resolved definition?** The candidate text records resolved definitions with each result, which lets a function be redefined at the cost of declining older results. The alternative is to let a function reference carry `function-uuid`, `definition-id` and `version-id`, so that the expression designates one definition permanently, as a bind expression does for a context parameter. A `check` constraint, whose stored result is only a status, may be better served by the second form.
8. **Should predicates remain a separate kind of expression?** With effects defined, a predicate can be defined as a `boolean` value expression without the `null` effect, and the separate grammar is no longer needed (see "Predicates as a special case of the analysis" under Section 2). The derived rule admits every predicate that the current grammar admits. It also makes validity depend on function declarations and on field nullability, which the present syntactic rule does not.
9. **Is a NaN equal to a NaN?** The current expressions specification defines `a = b` as true when both operands are NaN, and the table specification normalizes NaNs before comparing partition values and before hashing. IEEE 754 defines a NaN as unequal to every value, itself included, which is the comparison that hardware and most programming languages provide. The candidate text requires only that implementations not distinguish one NaN from another, and does not choose between the two rules for equality. The preference of this draft is the current Iceberg rule, on the ground that stored results are found by equality: a value that is unequal to itself cannot be located in a hash-based index or matched as a partition value, and each such use would need an exception for it. The cost is that an engine evaluating a pushed-down `=` by its native comparison disagrees with the specification on rows that hold NaN.
10. **Should a definer record the context under which it produced a literal?** A definer that converts an author's text to a stored literal may read context parameters in doing so, as when a timestamp written without a zone is resolved under the session time zone. The stored literal then carries a value that depended on the definer's context and does not carry the context. At present the matter is left to the definer. One alternative is to require that the definer store the unconverted form as a function application, for example a cast of a string literal, which reads the parameters visibly; the other is to let a literal carry a recorded context of its own. The first alternative keeps the analysis uniform and moves the conversion to each evaluator.
