package com.cloudera.acruise.exprsketch

import java.time.{Instant, LocalDate, ZoneOffset}

class NullEffectSuite extends munit.FunSuite:

  test("a function with the null effect cannot be used where a value is required"):
    val errors = compileErrors("""val city: String = nullIf("victoria", "miami")""")
    assert(errors.contains("Required: String"), errors)

  test("coalesce with a non-null last argument discharges the effect"):
    val city: String = coalesce(nullIf("victoria", "victoria"), "unknown")
    assertEquals(city, "unknown")
    val other: String = coalesce(nullIf("victoria", "miami"), "unknown")
    assertEquals(other, "victoria")

  test("coalesce with a nullable last argument does not discharge the effect"):
    val errors = compileErrors(
      """val city: String = coalesce(nullIf("victoria", "victoria"), nullIf("miami", "miami"))""")
    assert(errors.contains("Required: String"), errors)
    val city: String | Null = coalesce(nullIf("victoria", "victoria"), nullIf("miami", "miami"))
    assertEquals(city, null)

  test("a propagating function has the effect only because its argument has it"):
    val lowerOrNull = propagating(lower)
    assertEquals(lowerOrNull("VICTORIA"), "victoria")
    assertEquals(lowerOrNull(null), null)
    val city: String = coalesce(lowerOrNull(nullIf("MIAMI", "MIAMI")), "unknown")
    assertEquals(city, "unknown")

  test("discharging null leaves the requirement on the zone and the release"):
    given Tz = Tz(ZoneOffset.UTC)
    given Tzdb["2026b"] = Tzdb(_.getRules.nn)
    val default = LocalDate.of(1970, 1, 1)
    assertEquals(castDateOr(null, default), default)
    assertEquals(castDateOr(Instant.parse("2027-01-15T07:30:00Z"), default), LocalDate.of(2027, 1, 15))

  test("the discharged expression is still rejected where the zone and the release are unbound"):
    val errors = compileErrors("""
      def unbound(ts: Instant | Null): LocalDate = castDateOr(ts, LocalDate.of(1970, 1, 1))
    """)
    assert(errors.contains("No given instance of type"), errors)
