# Expression sketch

This module holds the Scala 3 listings of the [stored expressions paper](../docs/proposals/stored-expressions-paper.pdf), kept compiling, together with several further encodings of the same scheme that the paper does not print. Its purpose is to find out how much of the paper's judgment (the type of an expression, with the context parameters that it reads and the effects that it has) a general-purpose compiler can track as of Scala 3.7.3, and what each way of tracking it costs. The module does not depend on any other module of this repository and is not published.

Every statement below about what the compiler accepts, rejects, infers or prints is checked by a test in this module unless it is marked as not exercised. `sbt expressionSketch/testFull` runs the tests; the build needs Java 21.

## Contents

| File | Subject | In the paper |
|---|---|---|
| `ContextParameters.scala` | Requirements as context parameters: the zone at the level of terms, the time zone database release at the level of types | Figure "Requirements as context parameters" |
| `Encodings.scala` | One function in ZIO and in two styles of cats-effect (transformers, tagless final) | Figure "One function … in three encodings" |
| `NullEffect.scala` | The null effect as a union type, `A \| Null`, with `coalesce` discharging it | No |
| `NullCapability.scala` | The null effect as a capability that `coalesce` supplies, checked by capture checking | No |
| `Rows.scala` | Expressions as values of `Expr[R, E, A]`, with the rows `R` and `E` inferred, in two encodings | No |

The module is compiled with `-Yexplicit-nulls`, under which a reference type excludes `null`, and with `-experimental`, which a release compiler requires before it admits the capture checking import.

## Four ways to carry a requirement or an effect

The files use four mechanisms, and they differ chiefly in who computes the requirement of a caller from those of its callees.

| Mechanism | What carries the row | Accumulation | Discharge or binding |
|---|---|---|---|
| Context parameters | The `using` clause of each definition | Written by hand at every level | A local `given` |
| Union type for null | The result type | Inferred, for null only | `coalesce`, by its result type |
| Capability | The `using` clause, for effects as well | Written by hand for a function's own effect; a function that only propagates does not declare it | `coalesce` supplies the capability |
| Row parameters of a wrapper | The type parameters of `Expr[R, E, A]` | Inferred | Stated in an operator's signature |

The first three keep an expression as an ordinary Scala function. The fourth makes it a value, and that is what allows inference: the signature of each operator states how the rows of its result derive from those of its arguments, and the compiler computes the rows of every expression built from the operators. The wrapper does not have `flatMap`, since an expression of the paper's kind does not sequence one evaluation after another; it is a typed syntax tree, not the monadic style of `Encodings.scala`.

## The two row encodings

`Rows.scala` defines the same operators twice. `TupleRows` holds each row as a tuple and defines union and removal as match types. `SetRows` holds the requirements as an intersection type and the effects as a union type, with `Expr` contravariant in the first and covariant in the second.

| Property | `TupleRows` | `SetRows` |
|---|---|---|
| Set operations | Defined in the module: `Union`, `Remove`, `Granularity`, `WithoutClock` | Those of the language |
| Order of a row | Part of its type | Not part of its type |
| Removal | Computed by `Remove` | Stated as a pattern, `E1 \| MayBeNull` or `R & Tz`, for which the compiler solves |
| A generic definition with a declared result | Rejected where the declared row is a simplification | Accepted |
| A graded requirement | Any rule that can be written as a match type; here a minimum of integers | A fixed lattice encoded as subtyping |
| The reader's check on a grade | Arithmetic on types, with evidence | Subtyping |
| A graded label added by a user | Requires a change to `Union` | Requires only declarations |
| A value of the row's type | A tuple of the context values | Does not exist |

Each row of the table is discussed below.

### Order

`(Clock, Tz, Tzdb["2026b"])` and `(Tz, Tzdb["2026b"], Clock)` are different tuple types, and which of them an expression has depends on the order of its arguments. A row of requirements is a set, so the difference is an artifact, and an author who writes a row in a signature, or as the declared type of a stored expression, has to reproduce the order that `Union` produces. A canonical order would remove the problem and would need a total order on labels at the level of types, which the module does not attempt. The intersection `Clock & Tz & Tzdb["2026b"]` is accepted in any order.

### Removal

`TupleRows` removes a label by a rule: `Remove[E, MayBeNull]` is defined for every row. `SetRows` states the shape of the argument, an effect row of the form `E1 | MayBeNull`, and relies on the compiler to choose `E1`. In every case tried the compiler chose the row without the label, including a row with two effects and a requirement row from which only the zone was to be removed. The choice is not guaranteed by the signature, though: taking `E1` to be the whole row also satisfies it. That solution is conservative, since it keeps an effect that could have been dropped and never drops one that is present, so a failure of inference would cost precision but would not be unsound.

Both encodings accept the discharge of an effect that is absent and the binding of a parameter that is not read.

### Generic definitions

A definition that is generic in the rows of its argument compiles in both encodings when its result type is left to inference. The difference appears when the result is declared. In `TupleRows`, `nullIf(e, e)` for an argument of row `R` has the row `Union[R, R]`, which equals `R` for every concrete `R` and which the compiler cannot reduce for an abstract one; a declared result of `R` is rejected with the note that "a match type could not be fully reduced". A library of generic operators over tuple rows therefore has signatures that either are inferred or repeat the unreduced form. In `SetRows` the corresponding definitions are accepted with their rows declared, a discharge included, because `R & R` is `R` by the rules of the language.

### Graded requirements

The graded example is a read of the clock truncated to some granularity. An expression that reads the clock by the day has one value all day, so a stored result of it may be reused for longer than one that reads the clock by the second, and the requirement of an expression that combines two reads is the finer of the two.

`SetRows` handles this where the grades are a fixed lattice. The grades are declared as a chain of subtypes (`Second <: Hour <: Day`), the requirement `ClockAt[+G]` is covariant in its grade, and the intersection of `ClockAt[Day]` with `ClockAt[Hour]` is then `ClockAt[Hour]` without a further definition. The reader's check is subtyping as well. The encoding does not extend to a grade drawn from an open domain: with the granularity as a number of seconds, `ClockEvery[60] & ClockEvery[3600]` remains an unmerged pair that is rejected where `ClockEvery[60]` is required, because the language does not have a rule that takes a minimum inside an intersection. (This case was tried while the module was being written and is not among its tests.)

`TupleRows` handles the numeric grade, because its `Union` is defined in the module and can give one label its own rule. A row holds at most one `ClockEvery`, and the union of two rows merges their entries with the compiler's `Min`. The reader's check, `reusableFor`, requires evidence that the row's granularity is at least the period of reuse.

The release of the time zone database is not a grade, although its names sort. Releases are ordered by date of publication, but that order does not say which releases agree. Two releases agree for a given zone over a given span of instants when their rules for that zone coincide over that span, and a later release can restore what an earlier one changed.

Suppose that British Columbia, having adopted a fixed offset in one release, returned in a later release to the rules that it had before. For instants after the return, the first release and the third agree and the second differs from both; for instants in the period between, the second and the third agree and the first differs. Agreement is therefore relative to a zone and a span, and it is an equivalence within each such pair, not an order over releases. A range of releases within which results remain compatible, which might be called a compatibility epoch, is for the same reason trustworthy only when it is stated for a particular zone and particular bounds in time; an epoch stated for the database as a whole is false for every zone whose rules changed within it. The module compares releases by equality of types throughout, which is sufficient for agreement and coarser than necessary. It does not attempt the parameterized comparison, and this note is left for later readers as a limitation, not as a proposal.

### Labels defined by users

Whether a user of the library, as distinct from its author or the compiler's, can add a label is treated here as a requirement, not a convenience. A mechanism that tracks a fixed vocabulary of effects and context parameters serves the functions that its designers foresaw, but a stored expression may call functions defined by engines and by users, whose inputs are outside any vocabulary fixed in advance. Scala's collections library is the precedent for meeting such a requirement. It is written in Scala with the features available to any library, so that a user could write an equivalent one, and its ergonomics at the point of use are nonetheless those of a built-in facility. The mechanisms of this module differ on the point. Explicit nulls, on which `NullEffect.scala` depends, is the closed extreme: the compiler tracks one effect, and a user cannot add a second by the same means. A capability is the open one, since any class can be declared a capability and any function can supply it.

The two row encodings lie between.

- An ungraded label is open in both. `MayFail`, `Tz` and `Clock` are ordinary classes, an operator that has the effect or reads the parameter mentions the class in its signature, and the definitions of union and removal apply to it unchanged.
- A graded label is open in `SetRows` for a fixed lattice: the user declares the grades as subtypes and a requirement that is covariant in them, as `ClockAt` is declared, and the machinery is not touched.
- A graded label is closed in `TupleRows`. The rule for `ClockEvery` is a case of `Union` itself, so a second graded label means a change to the library. Dispatch from `Union` to a rule that the label carries was not attempted.

In neither encoding can a user define how a new effect is discharged except by writing an operator with the right signature, which the compiler does not check against any meaning of the effect. `NullCapability.scala` is closer to a discharge that the compiler understands: the handler creates the capability, and capture checking confines it.

### Diagnostics

Where the reader's check on a grade fails, `SetRows` reports that it found `Grade[Day]` where `Grade[Hour]` was required, which describes the mistake directly. `TupleRows` reports that it "cannot prove that" `Granularity[Union[ClockEvery[86400] *: EmptyTuple, ClockEvery[3600] *: EmptyTuple]] >= 86400` equals `true`, which prints the computation unreduced. For an undischarged effect the two are comparable: each prints the row that was found beside the row that was required. A failure of a generic definition in `TupleRows` prints every case of the match type that did not reduce.

### Values of a row

A tuple row is a type that has values: a value of type `(Clock, Tz, Tzdb["2026b"])` is the context that an evaluator would supply, and it is also the value that a result writer would record. An intersection of unrelated final classes does not have values, so an evaluator over `SetRows` would need a separate structure indexed by type, as ZIO's environment is. `Expr` is a phantom in both encodings and cannot be evaluated, so this difference was not exercised.

## Capture sets

`CaptureSetSuite` records a fifth mechanism, which the compiler already provides under capture checking. If a context parameter is made a capability, the compiler infers for each closure the set of capabilities that it uses, and the set accumulates through calls: a closure that reads the clock and calls a closure that reads the zone has both in its capture set, and it is rejected where it is declared to use the clock alone. A value that the closure has produced does not carry the set. This is inference of the paper's rule for application, for expressions written as ordinary closures, without a wrapper and without a declaration at each level.

The correspondence stops in three places.

1. A capture set holds references to particular capabilities, not types, so a grade or a release cannot be recorded in it.
2. A capability created inside an expression, which would be the counterpart of a binding, is not removed from the capture set. The set records an unnamed capability in its place.
3. Effects appear in a capture set only when they are encoded as capabilities, as `NullCapability.scala` encodes null.

## Assessment

For the surface on which expressions are written and their rows read, `SetRows` is the more promising of the two encodings. Its rows are sets by the rules of the language, which is why generic definitions can declare them, and its diagnostics show a row, not a computation. Its limits are the open-domain grade and the absence of values of a row.

`TupleRows` is the better model of what the mechanism has to compute. Each of its match types is a rule that the paper states, union and removal among them, and its rows are types of which a recorded context could be a value.

Capture sets show that the compiler can infer a set of requirements for plain functions, which neither encoding achieves without a wrapper.

These results indicate where help from a compiler would remove the most cost. Each item is stated in the form that the requirement of the section on labels defined by users allows: the compiler provides a general operation on rows, and the labels are declared in libraries, with their combining rules and their discharges. A feature that built particular effects or particular context parameters into the compiler would fail that requirement however well it handled them. In rough order:

1. Inference of requirements for ordinary definitions, as capture sets are inferred, so that the wrapper is unnecessary. Capture sets would need to admit labels that are types, and the types would be declared by users as capabilities are at present.
2. A combining rule that a label declares for itself and that applies inside an intersection, so that a graded requirement from an open domain merges as a lattice of subtypes does. The rule belongs to the label, not to the compiler or to a library's definition of union, which is the respect in which `TupleRows` is closed.
3. Removal as a stated operation on a set-like row, so that discharge and binding do not depend on what inference chooses, together with a way for the definition of a discharge to be checked, not only trusted. Capture checking provides the second part for capabilities.
4. A canonical order for tuple rows, or a value representation for intersection rows, so that the row that the types track is also the context that an evaluator supplies and a writer records.
5. Diagnostics phrased in terms of the row: which label is missing, or which grade is too fine for the reuse requested.

## Limits

- `Expr` is a phantom in both encodings. The module shows what the types can track but does not show evaluation or the recording of a context.
- Only the null effect is encoded outside `Rows.scala`, and `MayFail` is a label there without a discharge.
- The comparison of releases is by equality of types throughout.
- Capture checking is experimental as of Scala 3.7.3, and its rules and its messages may change between releases.
- A check in the type system of one compilation does not connect a writer to a reader compiled separately, which the paper discusses under the limits of its own sketch.
