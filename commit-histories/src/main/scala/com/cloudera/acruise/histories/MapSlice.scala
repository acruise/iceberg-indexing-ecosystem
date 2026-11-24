package com.cloudera.acruise.histories

/** Compaction maps (`docs/contracts/compaction-maps.md`): a compaction that writes a map races merge-on-read deletes and
  * updates of one data file holding rows 5 and 7. Writers whose deletion vectors name a file the compaction removed
  * translate them through the map on retry, under the policies of `Translation`. The three-operation scenarios put a
  * first writer before the compaction, so that the compaction applies its delete and leaves a gap that the second
  * writer's delete may fall into.
  */
object MapSlice {
  val file: DataFile = DataFile("F", partition = 0, rows = Vector(5, 7), dataSeq = 1)
  val initial: Snapshot = Snapshot.initial(file)

  val compaction: Compaction = Compaction(OutputSeq.New, writesMap = true)

  /** Pairs of writers either side of the compaction: the second retries over the first, the compaction, or both. */
  val writerPairs: Vector[(Op, Op)] = Vector(
    UpdateByVector(5, 6) -> UpdateByVector(5, 8), // the update race of the note's Section 4
    DeleteByVector(5) -> DeleteByVector(5), // the same row deleted twice: dropping the gap is harmless
    UpdateByVector(5, 6) -> DeleteByVector(5), // a delete of a row another writer updated
    DeleteByVector(5) -> DeleteByVector(7), // different rows: translation succeeds
    UpdateByVector(5, 6) -> UpdateByVector(7, 9)
  )

  val singles: Vector[Op] = Vector(DeleteByVector(7), UpdateByVector(7, 9))

  val scenarios: Vector[Scenario] =
    singles.map(w => Scenario(s"${compaction.label} vs ${w.label}", initial, Vector(compaction, w))) ++
      writerPairs.map { case (a, b) => Scenario(s"${a.label}, ${compaction.label}, ${b.label}", initial, Vector(a, compaction, b)) }
}
