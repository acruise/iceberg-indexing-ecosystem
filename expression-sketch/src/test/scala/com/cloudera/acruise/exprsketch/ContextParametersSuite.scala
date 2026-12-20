package com.cloudera.acruise.exprsketch

import java.time.{Clock, Instant, LocalDate, ZoneId, ZoneOffset}

class ContextParametersSuite extends munit.FunSuite:

  // 07:30 UTC on a winter day: still the previous day in Vancouver.
  private val ts = Instant.parse("2027-01-15T07:30:00Z")
  private val hostRules: ZoneId => java.time.zone.ZoneRules = _.getRules

  test("a test supplies the clock that cutoff reads"):
    given Clock = Clock.fixed(Instant.parse("2027-01-15T00:00:00Z"), ZoneOffset.UTC)
    assertEquals(cutoff(), Instant.parse("2027-01-08T00:00:00Z"))

  test("castDate reads the zone that its caller binds"):
    given Tzdb["host"] = Tzdb(hostRules)
    assertEquals(vancouverDay(ts), LocalDate.of(2027, 1, 14))
    given Tz = Tz(ZoneOffset.UTC)
    assertEquals(castDate(ts), LocalDate.of(2027, 1, 15))

  test("a stored result is read where a database of its release is in scope"):
    given Tz = Tz(ZoneOffset.UTC)
    given Tzdb["2026b"] = Tzdb(hostRules)
    val stat: Stored[LocalDate, "2026b"] = dayStat(ts)
    assert(mayContain(stat, LocalDate.of(2027, 1, 15)))

  test("a stored result is rejected where only another release is in scope"):
    val errors = compileErrors("""
      given Tzdb["2025a"] = Tzdb(_.getRules)
      val stat = Stored[LocalDate, "2026b"](LocalDate.of(2027, 1, 15))
      mayContain(stat, LocalDate.of(2027, 1, 15))
    """)
    assert(errors.contains("No given instance of type"), errors)
    assert(errors.contains("Tzdb"), errors)
