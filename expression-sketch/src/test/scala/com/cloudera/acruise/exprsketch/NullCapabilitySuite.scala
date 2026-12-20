package com.cloudera.acruise.exprsketch

import NullCapability.*

import java.time.{Instant, LocalDate, ZoneOffset}

class NullCapabilitySuite extends munit.FunSuite:

  test("a function with the null effect is rejected where no capability is in scope"):
    val errors = compileErrors("""val city: String = NullCapability.nullIf("victoria", "miami")""")
    assert(errors.contains("No given instance of type"), errors)
    assert(errors.contains("CanBeNull"), errors)

  test("coalesce discharges the effect of its first argument"):
    assertEquals(coalesce(nullIf("victoria", "victoria"), "unknown"), "unknown")
    assertEquals(coalesce(nullIf("victoria", "miami"), "unknown"), "victoria")

  test("coalesce does not discharge the effect of its last argument"):
    val errors = compileErrors(
      """val city: String = NullCapability.coalesce(NullCapability.nullIf("a", "a"), NullCapability.nullIf("b", "b"))""")
    assert(errors.contains("No given instance of type"), errors)
    assertEquals(coalesce(coalesce(nullIf("a", "a"), nullIf("b", "b")), "both absent"), "both absent")

  test("a propagating function declares nothing and its call needs the capability"):
    assertEquals(coalesce(lower(nullIf("MIAMI", "MIAMI")), "unknown"), "unknown")
    assertEquals(coalesce(lower(nullIf("MIAMI", "VICTORIA")), "unknown"), "miami")
    val errors = compileErrors("""val city: String = NullCapability.lower(NullCapability.nullIf("MIAMI", "MIAMI"))""")
    assert(errors.contains("No given instance of type"), errors)

  test("discharging null leaves the requirement on the zone and the release"):
    given Tz = Tz(ZoneOffset.UTC)
    given Tzdb["2026b"] = Tzdb(_.getRules.nn)
    val default = LocalDate.of(1970, 1, 1)
    assertEquals(castDateOr(absent, default), default)
    assertEquals(castDateOr(Instant.parse("2027-01-15T07:30:00Z"), default), LocalDate.of(2027, 1, 15))

  test("the discharged expression is still rejected where the zone and the release are unbound"):
    val errors = compileErrors("""
      def unbound(ts: Instant): LocalDate = NullCapability.castDateOr(ts, LocalDate.of(1970, 1, 1))
    """)
    assert(errors.contains("No given instance of type"), errors)
    assert(errors.contains("Tz"), errors)

  // A closure that uses the capability after the coalesce that supplied it has returned.
  private val leak = """
    import com.cloudera.acruise.exprsketch.NullCapability.*
    val later: () => String = coalesce(() => nullIf("a", "a"), () => "b")
  """

  test("with capture checking, a capability cannot leave its coalesce"):
    val errors = Compiler.errors("import language.experimental.captureChecking\n" + leak)
    assertEquals(errors.size, 1, errors.mkString("\n"))
    // the capability is the context parameter of coalesce's first argument, and the closure's type captures it
    assert(errors.head.contains("CanBeNull"), errors.head)
    assert(errors.head.contains("cannot be included in outer capture set"), errors.head)

  test("without capture checking, the same program compiles"):
    assertEquals(Compiler.errors(leak), Nil)
