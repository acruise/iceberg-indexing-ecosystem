package com.cloudera.acruise.exprsketch

import language.experimental.captureChecking

import java.time.{Instant, LocalDate}

// The null effect as a capability, for comparison with the union types of NullEffect.scala. This file is not a
// figure of the paper. An expression that may be null requires a CanBeNull in scope, exactly as castDate
// requires a Tz, so the effect is declared and accumulated by the mechanism of ContextParameters.scala, and
// `coalesce` discharges it by supplying the capability to its first argument. The representation differs too:
// an absent value is signalled to the nearest coalesce and is never a value of the result type.
//
// The scheme is sound only if a capability cannot outlive the coalesce that created it. Capture checking, an
// experimental feature of the compiler enabled by the import above, establishes that: NullCapabilitySuite
// compiles a closure that carries the capability out of coalesce, with the import and without it.
object NullCapability:

  final class CanBeNull extends caps.Capability:
    private val key = new Object
    private[NullCapability] def signal(): Nothing = throw Absent(key)
    private[NullCapability] def raised(s: Absent): Boolean = s.key eq key

  // Carries the identity of the capability that raised it, so that nested coalesces do not catch each other's.
  private final class Absent(val key: Object) extends RuntimeException(null, null, false, false)

  def absent(using n: CanBeNull): Nothing = n.signal()

  // A function with the null effect of its own: it declares the capability.
  def nullIf[A](a: A, b: A)(using CanBeNull): A = if a == b then absent else a

  // A function that only propagates null declares nothing. `lower(nullIf(a, b))` needs the capability because
  // its argument does, and the compiler reports the requirement at the call, as it does for a missing Tz.
  def lower(s: String): String = s.toLowerCase(java.util.Locale.ROOT).nn

  // Discharge: the capability is created here and supplied to `first`. `last` is evaluated in the caller's
  // context, so if it has the effect the caller must hold a capability and the effect is not discharged.
  def coalesce[A](first: CanBeNull ?=> A, last: => A): A =
    val n = CanBeNull()
    try first(using n)
    catch case s: Absent if n.raised(s) => last

  // A requirement and an effect on one expression, both in the using clause. castDate is the definition of
  // ContextParameters.scala, unchanged: propagation of null needs no lifted version of it.
  def castDateOrAbsent[V <: Rel](ts: Instant)(using Tz, Tzdb[V], CanBeNull): LocalDate =
    castDate(ts)

  // Discharging the effect leaves the requirement in place.
  def castDateOr[V <: Rel](ts: CanBeNull ?=> Instant, default: LocalDate)(using Tz, Tzdb[V]): LocalDate =
    coalesce(castDate(ts), default)
