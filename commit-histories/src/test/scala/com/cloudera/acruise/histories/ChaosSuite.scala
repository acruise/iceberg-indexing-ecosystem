package com.cloudera.acruise.histories

class ChaosSuite extends munit.FunSuite {

  private def rules(key: String): RuleSet = Chaos.ruleSets.find(_._1 == key).get._2

  /** The ledger's verdict on the final state of an enumerated history, built commit by commit as a chaos run builds it. */
  private def ledgerSaysCorrect(o: Outcome): Boolean = {
    val ops: Int => Op = o.scenario.ops
    val ledger = o.log.tail.zip(o.committed).foldLeft((Ledger.start(o.scenario.initial.visibleRows), Chaos.counts(o.log.head))) {
      case ((l, before), (snapshot, i)) =>
        val after = Chaos.counts(snapshot)
        val changed = (before.keySet ++ after.keySet).filter(id => before.getOrElse(id, 0) != after.getOrElse(id, 0))
        (l.after(i, ops(i), changed, id => after.getOrElse(id, 0), ops), after)
    }._1
    ledger.invalid.isEmpty
  }

  test("the ledger agrees with the ground truth of serial orders on every enumerated history") {
    val outcomes =
      Histories.runAll(E1Slice.scenarios, RuleSets.all) ++
        Histories.runAll(E2Slice.scenarios, Vector(RuleSets.specCurrent)) ++
        Histories.runAll(E4Slice.scenarios, RuleSets.withRecognition) ++
        Histories.runAll(MapSlice.scenarios, RuleSets.withMaps)
    val disagreeing = outcomes.filter(o => ledgerSaysCorrect(o) != o.isCorrect)
    assertEquals(disagreeing.map(o => s"${o.ruleSet.name}: ${o.notation}").take(3), Vector.empty[String])
    assert(outcomes.exists(!_.isCorrect))
  }

  test("the fast reading of a snapshot's rows equals the model's") {
    Histories.runAll(E2Slice.scenarios, Vector(RuleSets.specCurrent)).foreach { o =>
      o.log.foreach(s => assertEquals(Chaos.rows(s), s.visibleRows, o.notation))
    }
  }

  test("a run is a function of its seed") {
    val a = Chaos.run(Mix.cdc, RuleSets.specCurrent, 11)
    val b = Chaos.run(Mix.cdc, RuleSets.specCurrent, 11)
    assertEquals(a.writes, b.writes)
    assertEquals(a.incidents, b.incidents)
    assertNotEquals(a.writes, Chaos.run(Mix.cdc, RuleSets.specCurrent, 12).writes)
  }

  test("the row counts kept from commit deltas equal those read from the final snapshot") {
    for (mix <- Mix.all; rs <- Vector(RuleSets.specCurrent, RuleSets.mapsFromReadBase); seed <- 1L to 3L)
      assert(Chaos.run(mix, rs, seed).rowsAgree, s"${mix.name} under ${rs.name}, seed $seed")
  }

  test("one process alone never retries and is safe under every rule set") {
    for ((key, rs) <- Chaos.ruleSets; seed <- 1L to 10L) {
      val r = Chaos.run(Mix.solo, rs, seed)
      assertEquals(r.findings, Map.empty[Finding, Int], s"$key, seed $seed")
      assert(!r.unsafe && r.abandoned.isEmpty, s"$key, seed $seed")
    }
  }

  test("every scenario is safe under prose fixes 1 and 2 with commit identity") {
    for (mix <- Mix.all; seed <- 1L to 10L) {
      val r = Chaos.run(mix, RuleSets.withIdentity, seed)
      assert(!r.unsafe, s"${mix.name}, seed $seed: ${r.incidents.headOption.orElse(r.misreports.headOption).getOrElse("")}")
    }
  }

  test("every write ends in exactly one way, and a writer's identifiers are its own") {
    val r = Chaos.run(Mix.freeForAll, RuleSets.specWithFix1And2, 7)
    assertEquals(r.writes.map(_.id).distinct.size, r.writes.size)
    val cast = r.mix.cast.flatMap { case (role, n) => (1 to n).map(k => s"${role.name}$k") }
    r.writes.foreach(w => assertEquals(w.id.drop(1).toInt / 1000000, cast.indexOf(w.actor) + 1, w.describe))
    assertEquals(r.writers.landed, r.writes.count(_.ending == Chaos.Ending.Landed))
    assertEquals(r.writers.gaveUp, r.abandoned.size)
  }

  test("the recorded seeds still show what they were recorded for") {
    Chaos.recorded.foreach { rec =>
      val r = Chaos.run(rec.mix, rules(rec.rules), rec.seed)
      assertEquals(r.unsafe, rec.unsafe, s"${rec.mix.name} under ${rec.rules}, seed ${rec.seed}: ${rec.note}")
    }
    val streaming = Chaos.run(Mix.streaming, RuleSets.specWithFix1And2, 7)
    assertEquals(streaming.abandoned.count(_.kind == "compaction"), 10)
    assertEquals(streaming.abandoned.count(_.kind == "insert"), 10)
    assertEquals(streaming.liveFiles, 843)
    assertEquals(Chaos.run(Mix.impatient, RuleSets.specWithFix1And2, 7).needless, 4)
  }

  test("streaming writers starve a compactor in proportion to their number") {
    def landed(writers: Int): Double =
      (1L to 3L).map(seed => Chaos.run(Mix.streamingVsCompaction(writers), RuleSets.specWithFix1And2, seed).roles(Role.Compactor).landed).sum / 3.0
    assert(landed(1) > 2 * landed(4), s"${landed(1)} against ${landed(4)}")
    assert(landed(4) > 2 * landed(16), s"${landed(4)} against ${landed(16)}")
  }
}
