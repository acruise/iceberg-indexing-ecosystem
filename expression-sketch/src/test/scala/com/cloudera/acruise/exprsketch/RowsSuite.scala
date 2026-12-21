package com.cloudera.acruise.exprsketch

import java.time.{Clock, Instant, LocalDate, ZoneOffset}

// Each test builds an expression without type arguments and ascribes the type that the compiler is expected to
// have inferred. The ascriptions are the assertions; the bodies do nothing at run time.
class RowsSuite extends munit.FunSuite:

  private val utc = Tz(ZoneOffset.UTC)

  test("tuple rows: requirements and effects accumulate through nested operators"):
    import TupleRows.*
    val e = castDate(nullIf(now, parse(field[String])), "2026b")
    val _: Expr[(Clock, Tz, Tzdb["2026b"]), (MayFail[InvalidCast], MayBeNull), LocalDate] = e

  test("tuple rows: coalesce removes null from the first argument's effects and keeps the rest"):
    import TupleRows.*
    val e = coalesce(nullIf(now, parse(field[String])), now)
    val _: Expr[One[Clock], One[MayFail[InvalidCast]], Instant] = e

  test("tuple rows: coalesce keeps null when its last argument has it"):
    import TupleRows.*
    val nullable = nullIf(now, field[Instant])
    val _: Expr[One[Clock], One[MayBeNull], Instant] = coalesce(nullable, nullable)

  test("tuple rows: binding the zone leaves the release"):
    import TupleRows.*
    val e = bindTz(castDate(now, "2026b"), utc)
    val _: Expr[(Clock, Tzdb["2026b"]), None, LocalDate] = e

  test("tuple rows: a definition can be generic in the release and in the rows of its argument"):
    import TupleRows.*
    def dayStat[V <: Rel](release: V) = bindTz(castDate(field[Instant], release), utc)
    val _: Expr[One[Tzdb["2026b"]], None, LocalDate] = dayStat("2026b")
    def twice[R <: Tuple, E <: Tuple](e: Expr[R, E, Instant]) = nullIf(e, e)
    val _: Expr[One[Clock], One[MayBeNull], Instant] = twice(now)

  test("tuple rows: a generic definition cannot declare the simplified row that its callers will see"):
    // Union[R, R] reduces to R for every concrete R, but the compiler cannot show that for an abstract one.
    val errors = compileErrors("""
      import TupleRows.*
      def twice[R <: Tuple, E <: Tuple](e: Expr[R, E, Instant]): Expr[R, Union[E, One[MayBeNull]], Instant] =
        nullIf(e, e)
    """)
    assert(errors.contains("a match type could not be fully reduced"), errors)

  test("tuple rows: discharging an effect or binding a parameter that is absent is accepted"):
    import TupleRows.*
    val _: Expr[One[Clock], None, Instant] = coalesce(now, now)
    val _: Expr[One[Clock], None, Instant] = bindTz(now, utc)

  test("tuple rows: the order of a row is part of its type"):
    import TupleRows.*
    val e = nullIf(castDate(field[Instant], "2026b"), castDate(now, "2026b"))
    val _: Expr[(Tz, Tzdb["2026b"], Clock), One[MayBeNull], LocalDate] = e
    val errors = compileErrors(
      """val reordered: TupleRows.Expr[(Clock, Tz, Tzdb["2026b"]), TupleRows.One[MayBeNull], LocalDate] = e""")
    assert(errors.contains("Found:"), errors)

  test("tuple rows: an undischarged effect is rejected"):
    val errors = compileErrors("""
      import TupleRows.*
      val e: Expr[One[Clock], None, Instant] = nullIf(now, field[Instant])
    """)
    assert(errors.contains("Found:") && errors.contains("MayBeNull"), errors)

  test("tuple rows: two reads of the clock merge into one entry at the finer granularity"):
    import TupleRows.*
    val e = nullIf(castDate(nowEvery(86400), "2026b"), castDate(nowEvery(3600), "2026b"))
    val _: Expr[(ClockEvery[3600], Tz, Tzdb["2026b"]), One[MayBeNull], LocalDate] = e
    val flipped = nullIf(nowEvery(3600), nowEvery(86400))
    val _: Expr[One[ClockEvery[3600]], One[MayBeNull], Instant] = flipped

  test("tuple rows: a result is reusable for no longer than the granularity of its read of the clock"):
    import TupleRows.*
    val hourly = coalesce(nullIf(nowEvery(86400), nowEvery(3600)), nowEvery(86400))
    reusableFor(hourly, 3600)
    reusableFor(hourly, 60)
    reusableFor(field[Instant], 86400) // an expression that does not read the clock is reusable for any period
    val errors = compileErrors("""TupleRows.reusableFor(hourly, 86400)""")
    assert(errors.contains("Cannot prove that"), errors)

  test("tuple rows: tryCast has null in place of the failure, and coalesce then leaves no effect"):
    import TupleRows.*
    val _: Expr[None, One[MayBeNull], Instant] = tryCast(field[String])
    val _: Expr[One[Clock], None, Instant] = coalesce(tryCast(field[String]), now)

  test("tuple rows: getOrElse and orNull remove a failure of the stated kind"):
    import TupleRows.*
    val _: Expr[One[Clock], None, Instant] = getOrElse(Kind.invalidCast)(parse(field[String]), now)
    val _: Expr[None, One[MayBeNull], Instant] = orNull(Kind.invalidCast)(parse(field[String]))

  test("tuple rows: a discharge of another kind does not reduce, since the label is covariant in its kind"):
    // MayFail[Nothing] is below both MayFail[InvalidCast] and MayFail[DivideByZero], so they are not disjoint
    val errors = compileErrors("""
      import TupleRows.*
      val kept: Expr[One[Clock], One[MayFail[InvalidCast]], Instant] =
        getOrElse(Kind.divideByZero)(parse(field[String]), now)
    """)
    assert(errors.contains("cannot be shown to be disjoint"), errors)

  test("set rows: requirements and effects accumulate through nested operators"):
    import SetRows.*
    val e = castDate(nullIf(now, parse(field[String])), "2026b")
    val _: Expr[Clock & Tz & Tzdb["2026b"], MayFail[InvalidCast] | MayBeNull, LocalDate] = e
    // the order of a row is not part of its type
    val _: Expr[Tzdb["2026b"] & Clock & Tz, MayBeNull | MayFail[InvalidCast], LocalDate] = e

  test("set rows: coalesce removes null from the first argument's effects and keeps the rest"):
    import SetRows.*
    val e = coalesce(nullIf(now, parse(field[String])), now)
    val _: Expr[Clock, MayFail[InvalidCast], Instant] = e
    val errors = compileErrors("""val pure: SetRows.Expr[Clock, Nothing, Instant] = e""")
    assert(errors.contains("Found:"), errors)

  test("set rows: coalesce keeps null when its last argument has it"):
    import SetRows.*
    val nullable = nullIf(now, field[Instant])
    val e = coalesce(nullable, nullable)
    val errors = compileErrors("""val discharged: SetRows.Expr[Clock, Nothing, Instant] = e""")
    assert(errors.contains("Found:"), errors)

  test("set rows: binding the zone leaves the release"):
    import SetRows.*
    val e = bindTz(castDate(now, "2026b"), utc)
    val _: Expr[Clock & Tzdb["2026b"], Nothing, LocalDate] = e
    val errors = compileErrors("""val unbound: SetRows.Expr[Clock, Nothing, LocalDate] = e""")
    assert(errors.contains("Found:"), errors)

  test("set rows: a definition can be generic in the release and in the rows of its argument"):
    import SetRows.*
    def dayStat[V <: Rel](release: V) = bindTz(castDate(field[Instant], release), utc)
    val _: Expr[Tzdb["2026b"], Nothing, LocalDate] = dayStat("2026b")
    val errors = compileErrors("""val other: SetRows.Expr[Tzdb["2025a"], Nothing, LocalDate] = dayStat("2026b")""")
    assert(errors.contains("Found:"), errors)
    def twice[R, E](e: Expr[R, E, Instant]) = nullIf(e, e)
    val _: Expr[Clock, MayBeNull, Instant] = twice(now)

  test("set rows: an undischarged effect is rejected"):
    val errors = compileErrors("""
      import SetRows.*
      val e: Expr[Clock, Nothing, Instant] = nullIf(now, field[Instant])
    """)
    assert(errors.contains("Found:") && errors.contains("MayBeNull"), errors)

  test("set rows: two reads of the clock combine to the finer grade"):
    import SetRows.*
    val e = nullIf(castDate(nowAt(Grade.day), "2026b"), castDate(nowAt(Grade.hour), "2026b"))
    val _: Expr[ClockAt[Hour] & Tz & Tzdb["2026b"], MayBeNull, LocalDate] = e
    val errors = compileErrors(
      """val daily: SetRows.Expr[ClockAt[Day] & Tz & Tzdb["2026b"], MayBeNull, LocalDate] = e""")
    assert(errors.contains("Found:"), errors)

  test("set rows: a result is reusable for no longer than the grade of its read of the clock"):
    import SetRows.*
    val hourly = coalesce(nullIf(nowAt(Grade.day), nowAt(Grade.hour)), nowAt(Grade.day))
    reusableFor(hourly, Grade.hour)
    reusableFor(hourly, Grade.second)
    reusableFor(field[Instant], Grade.day) // an expression that does not read the clock is reusable for any period
    val errors = compileErrors("""SetRows.reusableFor(hourly, Grade.day)""")
    assert(errors.contains("Found:"), errors)

  test("set rows: a generic definition can declare its rows, including a discharge"):
    import SetRows.*
    def twice[R, E](e: Expr[R, E, Instant]): Expr[R, E | MayBeNull, Instant] = nullIf(e, e)
    def orNow[R, E](e: Expr[R, E | MayBeNull, Instant]): Expr[R & Clock, E, Instant] = coalesce(e, now)
    val _: Expr[Clock, MayFail[InvalidCast], Instant] = orNow(twice(parse(field[String])))

  test("set rows: discharging an effect or binding a parameter that is absent is accepted"):
    import SetRows.*
    val _: Expr[Clock, Nothing, Instant] = coalesce(now, now)
    val _: Expr[Clock, Nothing, Instant] = bindTz(now, utc)

  test("set rows: tryCast has null in place of the failure, and coalesce then leaves no effect"):
    import SetRows.*
    val _: Expr[Any, MayBeNull, Instant] = tryCast(field[String])
    val _: Expr[Clock, Nothing, Instant] = coalesce(tryCast(field[String]), now)
    val errors = compileErrors("""
      import SetRows.*
      val total: Expr[Clock, Nothing, Instant] = coalesce(parse(field[String]), now)
    """)
    assert(errors.contains("MayFail"), errors)

  test("set rows: failures of two kinds conform to one failure of either kind"):
    summon[(MayFail[InvalidCast] | MayFail[DivideByZero]) <:< MayFail[InvalidCast | DivideByZero]]
    val errors = compileErrors("summon[MayFail[InvalidCast | DivideByZero] <:< MayFail[InvalidCast]]")
    assert(errors.contains("Cannot prove that"), errors)

  test("set rows: getOrElse and orNull remove a failure of the stated kind, and the row is inferred"):
    import SetRows.*
    val total = getOrElse(Kind.invalidCast)(parse(field[String]), now)
    val _: Expr[Clock, Nothing, Instant] = total
    val nullable = orNull(Kind.invalidCast)(parse(field[String]))
    val _: Expr[Any, MayBeNull, Instant] = nullable
    // null in the body is kept, and a failure in the default is kept
    val _: Expr[Clock, MayBeNull, Instant] = getOrElse(Kind.invalidCast)(nullIf(now, parse(field[String])), now)
    val _: Expr[Any, MayFail[InvalidCast], Instant] =
      getOrElse(Kind.invalidCast)(parse(field[String]), parse(field[String]))

  test("set rows: a discharge of one kind leaves a failure of another"):
    val errors = compileErrors("""
      import SetRows.*
      val total: Expr[Clock, Nothing, Instant] = getOrElse(Kind.divideByZero)(parse(field[String]), now)
    """)
    assert(errors.contains("MayFail"), errors)
    assert(errors.contains("InvalidCast"), errors)

  // The same discharge with the kind left to inference, for the two tests that follow.
  private def getOrElseInferred[K, R1, R2, E1, E2, A](
      body: SetRows.Expr[R1, E1 | MayFail[K], A], default: SetRows.Expr[R2, E2, A])
      : SetRows.Expr[R1 & R2, E1 | E2, A] = SetRows.Expr()

  test("set rows: with the kind left to inference and no declared result, the failure is not removed"):
    val errors = compileErrors("""
      import SetRows.*
      val inferred = getOrElseInferred(parse(field[String]), now)
      val total: Expr[Clock, Nothing, Instant] = inferred
    """)
    assert(errors.contains("MayFail"), errors)

  test("set rows: with the kind left to inference and a declared result, a failure of any kind is removed"):
    val errors = compileErrors("""
      import SetRows.*
      val total: Expr[Clock, Nothing, Instant] = getOrElseInferred(parse(field[String]), now)
    """)
    assertEquals(errors, "")
