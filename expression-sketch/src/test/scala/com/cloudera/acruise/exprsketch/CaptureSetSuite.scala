package com.cloudera.acruise.exprsketch

// With capture checking, the compiler infers for each closure the set of capabilities that it uses. If a context
// parameter is made a capability, that set is the requirement of an expression written as an ordinary closure,
// accumulated without a declaration at each level. The suite records what the compiler infers and where the
// correspondence stops. The sources are compiled whole because capture checking follows type checking.
class CaptureSetSuite extends munit.FunSuite:

  private val prelude = """
    import language.experimental.captureChecking
    final class TzCap extends caps.Capability { def offset: Int = 0 }
    final class ClockCap extends caps.Capability { def now: Int = 0 }
  """

  private def errorsIn(body: String): List[String] =
    Compiler.errors(prelude + "def test(tz: TzCap, clock: ClockCap) =\n" + body)

  private val definitions = """
      val castDate = (ts: Int) => ts + tz.offset
      val today = () => castDate(clock.now)
  """

  test("a closure's capture set accumulates the capabilities of what it calls"):
    // today uses clock itself and tz through castDate, and its type may be stated in either form
    assertEquals(errorsIn(definitions + "      val stated: () ->{clock, tz} Int = today\n"), Nil)
    assertEquals(errorsIn(definitions + "      val stated: () ->{castDate, clock} Int = today\n"), Nil)

  test("a closure that is declared to use less than it does is rejected"):
    val errors = errorsIn(definitions + "      val stated: () ->{clock} Int = today\n")
    assertEquals(errors.size, 1, errors.mkString("\n"))
    assert(errors.head.contains("() ->{castDate, clock} Int"), errors.head)

  test("an evaluated result does not carry the capabilities that produced it"):
    assertEquals(errorsIn(definitions + "      val n: Int = today()\n      val pure: () -> Int = () => n\n"), Nil)

  test("a capability created inside an expression is not removed from its capture set"):
    // the counterpart of a binding: the zone is fixed locally, and the set still records an unnamed capability
    val errors = errorsIn("""
      val bound = { val vancouver = TzCap(); () => clock.now + vancouver.offset }
      val stated: () ->{clock} Int = bound
    """)
    assertEquals(errors.size, 1, errors.mkString("\n"))
    assert(errors.head.contains("{clock, cap"), errors.head)
