package com.cloudera.acruise.exprsketch

import java.time.{Clock, Instant, LocalDate, ZoneId}
import java.time.zone.ZoneRules

// Figure "Requirements as context parameters in Scala 3" of docs/proposals/stored-expressions-paper.tex.
// The definitions are those of the figure; keep the two in step.

// Existing practice: the clock as a context parameter.
def cutoff()(using clock: Clock): Instant = clock.instant().minusSeconds(7 * 86400)

final case class Tz(id: ZoneId)                             // term level: ?tz
type Rel = String & Singleton
final class Tzdb[V <: Rel](val rules: ZoneId => ZoneRules)  // type level: ?tzdb at release V
final case class Stored[A, V <: Rel](value: A)              // a result tagged with its release

// Declaration: the cast reads ?tz and ?tzdb.
def castDate[V <: Rel](ts: Instant)(using tz: Tz, db: Tzdb[V]): LocalDate =
  LocalDate.ofInstant(ts, db.rules(tz.id).getOffset(ts))

// App: a caller repeats what its callee requires.
def dayStat[V <: Rel](ts: Instant)(using Tz, Tzdb[V]): Stored[LocalDate, V] =
  Stored(castDate(ts))

// Bind: a local given removes ?tz from the signature.
def vancouverDay[V <: Rel](ts: Instant)(using Tzdb[V]): LocalDate =
  given Tz = Tz(ZoneId.of("America/Vancouver"))
  castDate(ts)

// The reader's check, as an equality of types.
def mayContain[V <: Rel](s: Stored[LocalDate, V], d: LocalDate)(using Tzdb[V]): Boolean =
  s.value == d
