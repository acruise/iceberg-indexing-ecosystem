package com.cloudera.acruise.exprsketch

import java.time.{Clock, Instant, LocalDate, ZoneId, ZoneOffset}
import java.time.zone.ZoneRulesProvider

class ContextParametersSuite extends munit.FunSuite:

  // 07:30 UTC on a winter day. Whether that is still the previous day in Vancouver depends on the release of the
  // time zone database that the host JDK carries: releases before 2026b give the zone an offset of -08:00 at this
  // instant, and 2026b gives -07:00. The JDKs of one machine were observed to disagree, two builds of Java 21
  // among them, so the expectation is stated for each release and the test is an instance of the dependence
  // that the paper describes. A release after 2026b that changes the rule again will fail here and need a case.
  private val ts = Instant.parse("2027-01-15T07:30:00Z")
  private val hostRules: ZoneId => java.time.zone.ZoneRules = _.getRules
  private val hostRelease: String = ZoneRulesProvider.getVersions("America/Vancouver").lastKey
  private val vancouverDate: LocalDate =
    if hostRelease >= "2026b" then LocalDate.of(2027, 1, 15) else LocalDate.of(2027, 1, 14)

  test("a test supplies the clock that cutoff reads"):
    given Clock = Clock.fixed(Instant.parse("2027-01-15T00:00:00Z"), ZoneOffset.UTC)
    assertEquals(cutoff(), Instant.parse("2027-01-08T00:00:00Z"))

  test("castDate reads the zone that its caller binds, under the release that the host supplies"):
    given Tzdb["host"] = Tzdb(hostRules)
    assertEquals(vancouverDay(ts), vancouverDate, s"host release $hostRelease")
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
