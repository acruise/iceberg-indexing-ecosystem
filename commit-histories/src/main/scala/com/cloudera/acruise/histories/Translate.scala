package com.cloudera.acruise.histories

/** Translation of a retried plan's deletion vectors through compaction maps, as a writer following the recovery pattern
  * of the `cmpmap` branch does after `CompactionConflictException` (see `docs/contracts/compaction-maps.md`).
  */
object Translate {

  /** `droppedLive` is true when some position the writer planned to delete maps to no row although the row was live at
    * the writer's read base, which is the case the gap rule refuses.
    */
  final case class Result(plan: Plan, droppedLive: Boolean)

  /** Translate the deletion vectors of `plan` that name files no longer live in `current`, through the maps written by
    * the retained snapshots since the writer's base, composing maps where one rewrite's output was rewritten again.
    * Positions that map to no row are dropped, as the branch's bulk path drops them. Returns `None` when nothing needs
    * translating or when some needed map is not among the retained snapshots, in which case the writer retries the plan
    * unchanged.
    */
  def apply(plan: Plan, base: Snapshot, current: Snapshot, retained: Vector[Snapshot]): Option[Result] = {
    val (live, stale) = plan.dvs.partition(d => current.files.contains(d.file))
    val maps = retained.flatMap(_.delta.map)
    if (stale.isEmpty || stale.exists(d => !maps.exists(_.entries.contains(d.file)))) None
    else {
      var droppedLive = false

      /** Follow one position from file `f` until it reaches a live file, or a gap, or a file no retained map covers. */
      def follow(origin: DataFile, f: String, p: Int, orig: Int): Option[Option[(String, Int)]] =
        if (current.files.contains(f)) Some(Some(f -> p))
        else
          maps.find(_.entries.contains(f)) match {
            case None => None
            case Some(m) =>
              m.entries(f).get(p) match {
                case Some((tf, tp)) => follow(origin, tf, tp, orig)
                case None =>
                  if (!base.isDeleted(origin, orig)) droppedLive = true
                  Some(None)
              }
          }

      val followed = stale.flatMap { d =>
        val origin = base.files(d.file)
        d.positions.toVector.sorted.map(p => follow(origin, d.file, p, p))
      }
      if (followed.contains(None)) None
      else {
        val landed = followed.flatten.flatten
        val translated = landed.groupBy(_._1).toVector.sortBy(_._1).map { case (tf, ps) =>
          val target = current.files(tf)
          val existing =
            current.dvs.get(tf).filter(_.dataSeq >= target.dataSeq).map(_.positions).getOrElse(Set.empty[Int])
          PlannedDv(tf, target.partition, existing ++ ps.map(_._2))
        }
        Some(Result(plan.copy(dvs = live ++ translated, origins = plan.origins ++ stale.map(_.file)), droppedLive))
      }
    }
  }
}
