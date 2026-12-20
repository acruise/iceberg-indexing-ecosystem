package com.cloudera.acruise.exprsketch

import java.time.{Instant, LocalDate}

// The null effect and its discharge. This file is not a figure of the paper, whose sketch stops at requirements:
// a context parameter states what a function needs, and an effect is a statement about what it may produce, so
// the effect is carried by the result type instead. The module is compiled with -Yexplicit-nulls, under which a
// reference type does not include null, and `A | Null` is the type of an expression that has the null effect.

// A function with the null effect of its own: it can return null when both arguments are non-null.
def nullIf[A](a: A, b: A): A | Null = if a == b then null else a

// A function that only propagates null. It is written over non-null values, and `propagating` derives the
// version that returns null when its argument is null, and adds the effect to the result for that reason alone.
def lower(s: String): String = s.toLowerCase(java.util.Locale.ROOT).nn

def propagating[A, B](f: A => B): (A | Null) => (B | Null) =
  a => if a == null then null else f(a.asInstanceOf[A])

// Discharge: the result has the null effect only if the last argument has it. With `last: A` the result type
// is A, and with `last: A | Null` it is A | Null, which the compiler infers from the one signature.
def coalesce[A, B >: A](first: A | Null, last: B): B =
  if first == null then last else first.asInstanceOf[A]

// A requirement and an effect on one expression: the cast of a nullable timestamp reads ?tz and ?tzdb and
// propagates null. The requirement accumulates in the using clause and the effect in the result type.
def castDateOrNull[V <: Rel](ts: Instant | Null)(using Tz, Tzdb[V]): LocalDate | Null =
  propagating(castDate[V])(ts)

// Discharging the effect leaves the requirement in place.
def castDateOr[V <: Rel](ts: Instant | Null, default: LocalDate)(using Tz, Tzdb[V]): LocalDate =
  coalesce(castDateOrNull(ts), default)
