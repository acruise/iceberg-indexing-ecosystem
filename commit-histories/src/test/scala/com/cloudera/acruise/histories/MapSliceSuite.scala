package com.cloudera.acruise.histories

import Event.{Commit, Read}

class MapSliceSuite extends munit.FunSuite {
  import MapSlice.{compaction, initial}

  /** Operation 0 is the first writer, 1 the compaction, 2 the second writer. The second writer reads before the first
    * commits, the compaction reads after, and the second writer commits last, so it retries over both.
    */
  private val raced = Vector(Read(0), Read(2), Commit(0), Read(1), Commit(1), Commit(2))

  private def retryOf(first: Op, second: Op, rs: RuleSet): Retry = {
    val o = Histories.run(Scenario("t", initial, Vector(first, compaction, second)), raced, rs)
    o.retries.find(_.op == 2).getOrElse(fail(s"no retry of the second writer: ${o.notation}"))
  }

  test("the update race: the documented recovery pattern leaves both new versions of the row") {
    val r = retryOf(UpdateByVector(5, 6), UpdateByVector(5, 8), RuleSets.mapsFromCurrent)
    assertEquals(r.finding, Finding.SpecHole)
    assertEquals(r.observedIfCommitted, Vector(6, 7, 8))
    assertEquals(r.restored, Set(8))
  }

  test("the update race is refused by the gap rule alone, by prose fix 2 alone, and without translation") {
    Vector(RuleSets.mapsFromCurrentGapRule, RuleSets.mapsFromReadBase, RuleSets.specWithFix1And2).foreach { rs =>
      assertEquals(retryOf(UpdateByVector(5, 6), UpdateByVector(5, 8), rs).finding, Finding.Protected, rs.name)
    }
  }

  test("the same row deleted twice: dropping the gap is harmless, so the gap rule refuses needlessly") {
    assertEquals(retryOf(DeleteByVector(5), DeleteByVector(5), RuleSets.mapsFromCurrent).finding, Finding.Fine)
    assertEquals(retryOf(DeleteByVector(5), DeleteByVector(5), RuleSets.mapsFromCurrentGapRule).finding, Finding.NeedlessRefusal)
  }

  test("a delete of another row is translated and commits, where without translation it must fail") {
    assertEquals(retryOf(DeleteByVector(5), DeleteByVector(7), RuleSets.mapsFromCurrentGapRule).finding, Finding.Fine)
    assertEquals(retryOf(DeleteByVector(5), DeleteByVector(7), RuleSets.specWithFix1And2).finding, Finding.Protected)
  }

  test("the target race: a translated delete lands on a row another writer updated after the compaction") {
    // The first writer reads before the compaction; the second updates the row in the compaction's output; the first
    // then retries. Its position maps to a live row, so the gap rule does not apply, and only validation from the read
    // base, which finds the second writer's vector on the translated file, refuses it.
    val order = Vector(Read(0), Read(1), Commit(1), Read(2), Commit(2), Commit(0))
    def retry(rs: RuleSet): Retry = {
      val o = Histories.run(Scenario("t", initial, Vector(UpdateByVector(5, 6), compaction, UpdateByVector(5, 8))), order, rs)
      o.retries.find(_.op == 0).getOrElse(fail(s"no retry of the first writer: ${o.notation}"))
    }
    assertEquals(retry(RuleSets.mapsFromCurrent).finding, Finding.SpecHole)
    assertEquals(retry(RuleSets.mapsFromCurrentGapRule).finding, Finding.SpecHole)
    assertEquals(retry(RuleSets.mapsFromReadBase).finding, Finding.Protected)
  }

  test("across the slice, only validation from the read base never commits a wrong answer") {
    val outcomes = Histories.runAll(MapSlice.scenarios, RuleSets.withMaps)
    def harmful(rs: RuleSet) = outcomes
      .filter(_.ruleSet == rs)
      .flatMap(_.retries)
      .count(r => Set[Finding](Finding.SpecHole, Finding.SilentHarmful, Finding.UnverifiableHarmful)(r.finding))
    assert(harmful(RuleSets.mapsFromCurrent) > 0)
    assert(harmful(RuleSets.mapsFromCurrentGapRule) > 0)
    assert(harmful(RuleSets.mapsFromCurrentGapRule) < harmful(RuleSets.mapsFromCurrent))
    assertEquals(harmful(RuleSets.mapsFromReadBase), 0)
    assertEquals(harmful(RuleSets.specWithFix1And2), 0)
  }
}
