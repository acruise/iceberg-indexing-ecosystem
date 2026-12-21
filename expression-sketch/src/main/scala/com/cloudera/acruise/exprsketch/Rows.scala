package com.cloudera.acruise.exprsketch

import java.time.{Clock, Instant, LocalDate}
import scala.compiletime.ops.int.{>=, Min}

// Requirements and effects accumulated by inference. This file is not a figure of the paper. In the other files
// of this module an expression is a Scala function, and each definition repeats the requirements of the
// definitions that it calls, because a using clause is not inferred. Here an expression is a value of type
// Expr[R, E, A]: R is the row of context parameters that it reads, E the row of its effects and A its type,
// which is the judgment "Gamma @ R |- e : A ! E" of the paper. The signature of each operator states how the
// rows of its result derive from those of its arguments, and the compiler computes the rows of every expression
// built from the operators. Expr does not have flatMap, since an expression has no sequencing to express.
//
// The rows are encoded in two ways, with the same operators, for comparison. Both are phantom: an Expr here
// holds nothing and cannot be evaluated, so the file shows what the types can track and nothing else.

// Effects, as labels in a row. Tz, Tzdb[V] and java.time.Clock serve as the labels of requirements.
final class MayBeNull

// An effect with a parameter: failure, indexed by its kind. The label is covariant, so that in SetRows the union
// MayFail[InvalidCast] | MayFail[DivideByZero] conforms to MayFail[InvalidCast | DivideByZero] by the rules of
// the language, as the grades of ClockAt merge in an intersection.
final class MayFail[+E]
final class InvalidCast
final class DivideByZero

// The kind as a value, by which a discharge in either row encoding is told what to remove.
final class Kind[K]
object Kind:
  val invalidCast: Kind[InvalidCast] = Kind()
  val divideByZero: Kind[DivideByZero] = Kind()

// A graded requirement: a read of the clock truncated to some granularity. An expression that reads the clock by
// the day has the same value all day, so a stored result of it may be reused for longer than one that reads the
// clock by the second. When two reads are combined, the requirement of the whole is the finer of the two. Each
// encoding below represents the grade in the way that suits it.

// For SetRows: the grades are a fixed lattice encoded as subtyping, the finer grade being the subtype, and the
// requirement is covariant in its grade. The intersection of two requirements is then the finer one.
sealed trait Day
sealed trait Hour extends Day
sealed trait Second extends Hour
final class ClockAt[+G]
final class Grade[G]
object Grade:
  val day: Grade[Day] = Grade()
  val hour: Grade[Hour] = Grade()
  val second: Grade[Second] = Grade()

// For TupleRows: the grade is a number of seconds, and the union of two rows keeps the smaller.
final class ClockEvery[N <: Int]

// Rows as tuples. Tuples are ordered and admit duplicates, so union and removal are defined here by match types.
object TupleRows:

  type Remove[T <: Tuple, X] <: Tuple = T match
    case EmptyTuple => EmptyTuple
    case X *: t     => Remove[t, X]
    case h *: t     => h *: Remove[t, X]

  // A row holds at most one ClockEvery. Union preserves that by merging the two entries into the finer.
  type Union[A <: Tuple, B <: Tuple] <: Tuple = A match
    case EmptyTuple         => B
    case ClockEvery[n] *: t => ClockEvery[Min[n, Granularity[B]]] *: Union[t, WithoutClock[B]]
    case h *: t             => h *: Union[t, Remove[B, h]]

  // The granularity in seconds of the row's read of the clock; a row that does not read it has the coarsest.
  type Granularity[T <: Tuple] <: Int = T match
    case EmptyTuple         => 2147483647
    case ClockEvery[n] *: t => n
    case h *: t             => Granularity[t]

  type WithoutClock[T <: Tuple] <: Tuple = T match
    case EmptyTuple         => EmptyTuple
    case ClockEvery[n] *: t => t
    case h *: t             => h *: WithoutClock[t]

  type One[X] = X *: EmptyTuple
  type None = EmptyTuple

  final class Expr[R <: Tuple, E <: Tuple, A]

  // Field: reads nothing from the context.
  def field[A]: Expr[None, None, A] = Expr()

  // Declarations: each adds its own requirements or effects to those of its arguments.
  def now: Expr[One[Clock], None, Instant] = Expr()

  // The clock truncated to a number of seconds, given as a literal so that its singleton type is inferred.
  def nowEvery[N <: Int & Singleton](seconds: N): Expr[One[ClockEvery[N]], None, Instant] = Expr()

  // The reader's check for a graded requirement: a result may be reused for `seconds` only if the expression
  // reads the clock no more finely than that. The comparison is arithmetic on the types.
  def reusableFor[R <: Tuple, E <: Tuple, A, N <: Int & Singleton](e: Expr[R, E, A], seconds: N)(
      using (Granularity[R] >= N) =:= true): Expr[R, E, A] = e

  def parse[R <: Tuple, E <: Tuple](s: Expr[R, E, String])
      : Expr[R, Union[E, One[MayFail[InvalidCast]]], Instant] = Expr()

  // try_cast: the same conversion with null in place of failure. It is an operator with a different effect of
  // its own, and not a removal: a failure that its argument already has stays in the row.
  def tryCast[R <: Tuple, E <: Tuple](s: Expr[R, E, String]): Expr[R, Union[E, One[MayBeNull]], Instant] = Expr()

  def castDate[R <: Tuple, E <: Tuple, V <: Rel](ts: Expr[R, E, Instant], release: V)
      : Expr[Union[R, (Tz, Tzdb[V])], E, LocalDate] = Expr()

  def nullIf[R1 <: Tuple, R2 <: Tuple, E1 <: Tuple, E2 <: Tuple, A](a: Expr[R1, E1, A], b: Expr[R2, E2, A])
      : Expr[Union[R1, R2], Union[Union[E1, E2], One[MayBeNull]], A] = Expr()

  // Discharge: null is removed from the effects of the first argument and not from those of the last.
  def coalesce[R1 <: Tuple, R2 <: Tuple, E1 <: Tuple, E2 <: Tuple, A](first: Expr[R1, E1, A], last: Expr[R2, E2, A])
      : Expr[Union[R1, R2], Union[Remove[E1, MayBeNull], E2], A] = Expr()

  // The discharges of a failure of a stated kind, as the handlers of the capful library have them: with a default, and with null.
  def getOrElse[K, R1 <: Tuple, R2 <: Tuple, E1 <: Tuple, E2 <: Tuple, A](kind: Kind[K])(
      body: Expr[R1, E1, A], default: Expr[R2, E2, A])
      : Expr[Union[R1, R2], Union[Remove[E1, MayFail[K]], E2], A] = Expr()

  def orNull[K, R <: Tuple, E <: Tuple, A](kind: Kind[K])(body: Expr[R, E, A])
      : Expr[R, Union[Remove[E, MayFail[K]], One[MayBeNull]], A] = Expr()

  // Bind: the zone is supplied and leaves the requirement.
  def bindTz[R <: Tuple, E <: Tuple, A](e: Expr[R, E, A], tz: Tz): Expr[Remove[R, Tz], E, A] = Expr()

// Rows as the language's own set-like types: an intersection for the requirements and a union for the effects.
// Expr is contravariant in R and covariant in E, so an expression may be used where more is supplied or where
// more effects are allowed for. The operators need no definitions of union or removal.
object SetRows:

  final class Expr[-R, +E, +A]

  def field[A]: Expr[Any, Nothing, A] = Expr()

  def now: Expr[Clock, Nothing, Instant] = Expr()

  // The clock truncated to a grade.
  def nowAt[G](grade: Grade[G]): Expr[ClockAt[G], Nothing, Instant] = Expr()

  // The reader's check for a graded requirement, as a pattern again: the expression must be usable where a
  // clock of grade G is supplied, which holds only if it reads the clock no more finely than G.
  def reusableFor[G, R, E, A](e: Expr[ClockAt[G] & R, E, A], grade: Grade[G]): Expr[ClockAt[G] & R, E, A] = e

  def parse[R, E](s: Expr[R, E, String]): Expr[R, E | MayFail[InvalidCast], Instant] = Expr()

  // try_cast, as in TupleRows: null in place of the conversion's own failure, and the argument's effects kept.
  def tryCast[R, E](s: Expr[R, E, String]): Expr[R, E | MayBeNull, Instant] = Expr()

  def castDate[R, E, V <: Rel](ts: Expr[R, E, Instant], release: V): Expr[R & Tz & Tzdb[V], E, LocalDate] = Expr()

  def nullIf[R1, R2, E1, E2, A](a: Expr[R1, E1, A], b: Expr[R2, E2, A]): Expr[R1 & R2, E1 | E2 | MayBeNull, A] =
    Expr()

  // The discharges of a failure, as in the capful library, stated as patterns in the manner of coalesce
  // below. The kind is an argument in a parameter list of its own, which fixes K before the compiler solves for
  // E1; with K left to inference the compiler does not choose the row without the label. A version of orElse is
  // not needed, since the result of getOrElse keeps the effects of its default.
  def getOrElse[K, R1, R2, E1, E2, A](kind: Kind[K])(body: Expr[R1, E1 | MayFail[K], A], default: Expr[R2, E2, A])
      : Expr[R1 & R2, E1 | E2, A] = Expr()

  def orNull[K, R, E, A](kind: Kind[K])(body: Expr[R, E | MayFail[K], A]): Expr[R, E | MayBeNull, A] = Expr()

  // Discharge and bind are stated as patterns, "E1 | MayBeNull" and "R & Tz", and the compiler solves for the rest.
  def coalesce[R1, R2, E1, E2, A](first: Expr[R1, E1 | MayBeNull, A], last: Expr[R2, E2, A])
      : Expr[R1 & R2, E1 | E2, A] = Expr()

  def bindTz[R, E, A](e: Expr[R & Tz, E, A], tz: Tz): Expr[R, E, A] = Expr()
