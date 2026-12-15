package com.cloudera.acruise.histories

import scala.collection.mutable
import scala.util.Random

/** An inclusive range of ticks, or of anything else drawn uniformly. */
final case class Span(min: Int, max: Int) {
  def draw(r: Random): Int = if (max <= min) min else min + r.nextInt(max - min + 1)
}

/** A simulated participant. `think` is the idle time between operations, `work` the time between reading the table and
  * starting to commit (for a query, how long it holds its snapshot), and `commit` the time one commit attempt takes
  * between refreshing the table's metadata and the catalog's compare-and-swap. A tick is the unit of all three; it is
  * convenient to read it as about a second.
  */
sealed abstract class Role(val name: String, val think: Span, val work: Span, val commit: Span = Span(0, 0)) {
  def isQuery: Boolean = false
}

object Role {

  /** A batch load, as an ETL job commits it: many rows, a long job, a commit that writes sizable manifests. */
  case object BatchWriter extends Role("etl", Span(10, 40), Span(20, 60), Span(1, 2))

  /** One of possibly many parallel streaming writers: small appends, committed often. */
  case object StreamingWriter extends Role("stream", Span(0, 2), Span(1, 3), Span(0, 1))

  /** A streaming writer in upsert mode: a blind equality delete and the row's new version in one commit. */
  case object Upserter extends Role("upsert", Span(0, 3), Span(1, 3), Span(0, 1))

  /** Row-level deletes and updates by deletion vector (merge-on-read). */
  case object MergeOnReadWriter extends Role("mor", Span(2, 10), Span(2, 10), Span(0, 1))

  /** Row-level deletes that rewrite the affected files (copy-on-write). */
  case object CopyOnWriteWriter extends Role("cow", Span(5, 20), Span(5, 25), Span(1, 2))

  /** Right-to-erasure requests: an equality delete of one key across every partition. */
  case object Eraser extends Role("erase", Span(20, 60), Span(1, 3), Span(0, 1))

  /** Compaction of the partition with the most files, committing its output at a new sequence number. */
  case object Compactor extends Role("compact", Span(3, 12), Span(10, 40), Span(1, 4))

  /** The same, committing its output at the sequence number of the snapshot it read. */
  case object StartSeqCompactor extends Role("compact0", Span(3, 12), Span(10, 40), Span(1, 4))

  /** Snapshot expiration. */
  case object Janitor extends Role("expire", Span(30, 90), Span(0, 0))

  /** A short query of the current snapshot. */
  case object Analyst extends Role("query", Span(1, 5), Span(1, 5)) { override def isQuery = true }

  /** A query that holds its snapshot for a long time. */
  case object LongQuery extends Role("longquery", Span(10, 30), Span(60, 240)) { override def isQuery = true }

  /** A query as of an arbitrary earlier snapshot, chosen from the whole history. */
  case object TimeTraveler extends Role("asof", Span(5, 20), Span(1, 5)) { override def isQuery = true }
}

/** A scenario: its cast, drawn from the roles, and the conditions they work under. `sequential` makes the cast one
  * process, in which nothing starts until the previous operation has finished. `retain` is the age in ticks beyond
  * which the janitor expires a snapshot, the current one excepted. `unknownOutcome` is the probability
  * that a writer is told a commit failed when the catalog has in fact either applied it or lost it (register entry E4);
  * such a writer retries once from its original base. `casRetries` is how many times a writer refreshes and tries
  * again after losing the catalog's compare-and-swap before it gives up and discards its work.
  */
final case class Mix(
    name: String,
    about: String,
    cast: Vector[(Role, Int)],
    partitions: Int = 4,
    retain: Int = 240,
    unknownOutcome: Double = 0.0,
    casRetries: Int = 4,
    sequential: Boolean = false,
    ticks: Int = 600
)

object Mix {
  import Role._

  val solo: Mix = Mix(
    "solo",
    "one process that loads, deletes, compacts, expires and queries in turn",
    Vector(BatchWriter -> 1, MergeOnReadWriter -> 1, CopyOnWriteWriter -> 1, Compactor -> 1, Janitor -> 1, Analyst -> 1),
    sequential = true
  )

  val soloFlaky: Mix = solo.copy(name = "solo-flaky", about = "the same process behind a catalog that sometimes times out", unknownOutcome = 0.1)

  val streaming: Mix = Mix(
    "streaming",
    "eight streaming writers, one compactor, and readers that include long queries and queries of old snapshots",
    Vector(StreamingWriter -> 8, Compactor -> 1, Janitor -> 1, Analyst -> 6, LongQuery -> 2, TimeTraveler -> 2)
  )

  val etl: Mix = Mix(
    "etl",
    "batch loads beside copy-on-write deletes and a compactor",
    Vector(BatchWriter -> 3, CopyOnWriteWriter -> 2, Compactor -> 1, Janitor -> 1, Analyst -> 3, LongQuery -> 1)
  )

  val cdc: Mix = Mix(
    "cdc",
    "streaming upserts and appends, erasure requests, and compactors of both kinds",
    Vector(Upserter -> 4, StreamingWriter -> 2, Eraser -> 1, Compactor -> 1, StartSeqCompactor -> 1, Janitor -> 1, Analyst -> 3)
  )

  val freeForAll: Mix = Mix(
    "free-for-all",
    "every role at once, behind a catalog that sometimes times out",
    Vector(
      BatchWriter -> 2,
      StreamingWriter -> 4,
      Upserter -> 2,
      MergeOnReadWriter -> 3,
      CopyOnWriteWriter -> 2,
      Eraser -> 1,
      Compactor -> 1,
      StartSeqCompactor -> 1,
      Janitor -> 1,
      Analyst -> 4,
      LongQuery -> 2,
      TimeTraveler -> 2
    ),
    unknownOutcome = 0.03
  )

  val dml: Mix = Mix(
    "dml",
    "merge-on-read deletes and updates beside streaming appends and a compactor",
    Vector(MergeOnReadWriter -> 4, StreamingWriter -> 2, Compactor -> 1, Janitor -> 1, Analyst -> 3)
  )

  val impatient: Mix = cdc.copy(
    name = "impatient",
    about = "the cdc cast with a janitor that expires snapshots after 20 ticks, less than a compaction takes",
    retain = 20
  )

  val all: Vector[Mix] = Vector(solo, soloFlaky, streaming, etl, cdc, dml, impatient, freeForAll)

  /** The model of streaming ingest against compaction: `writers` streaming writers, `upserters` of which write
    * row-level deletes as well, and one compactor.
    */
  def streamingVsCompaction(writers: Int, upserters: Int = 0): Mix = Mix(
    s"$writers writers" + (if (upserters > 0) s", $upserters upserting" else ""),
    "streaming ingest against one compactor, with two readers",
    Vector(StreamingWriter -> (writers - upserters), Upserter -> upserters, Compactor -> 1, Analyst -> 2).filter(_._2 > 0),
    ticks = 1200
  )
}

/** The ground truth for long histories. `GroundTruth` tries every serial order of the committed operations, which is
  * out of reach beyond a handful of them. Every modeled effect acts on each row value independently, so operations
  * interact only through the values they name, and the serial orders need comparing only within a component: a set of
  * row values connected by updates, with the operations that name any of them. The table is correct when every
  * component holds the rows of some serial order of its own operations.
  *
  * With `causal`, a serial order must also put the operation that created a row before any operation that names it as
  * a target, which is sound when every created row has a fresh value and every target was read from the table, as in
  * the chaos runs. Without it the ledger agrees with `GroundTruth`, in which a delete by value may precede an append of
  * the same value.
  *
  * `invalid` holds the components that do not, and `undetermined` those with more operations than `Ledger.cap`, whose
  * orders are not enumerated and which are counted as valid.
  */
final case class Ledger(
    initial: Vector[Int],
    comp: Map[Int, Int],
    members: Map[Int, Set[Int]],
    opsOf: Map[Int, Vector[Int]],
    invalid: Set[Int],
    undetermined: Set[Int],
    causal: Boolean = false
) {
  def rep(id: Int): Int = comp.getOrElse(id, id)
  def membersOf(r: Int): Set[Int] = members.getOrElse(r, Set(r))
  def operationsOf(r: Int): Vector[Int] = opsOf.getOrElse(r, Vector.empty)

  /** The row multisets that the serial orders of the component's operations can leave within it. */
  def possible(r: Int, ops: Int => Op): Option[Set[Vector[Int]]] = {
    val ms = membersOf(r)
    val is = operationsOf(r)
    Option.when(is.size <= Ledger.cap) {
      val start = initial.filter(ms).sorted
      val creator = is.flatMap(i => Ledger.creates(ops(i)).map(_ -> i)).toMap
      // The operations that must precede each one: those that created a row it names.
      val after = is.map(i => i -> Ledger.targets(ops(i)).flatMap(creator.get).filter(_ != i)).toMap
      def admissible(order: Vector[Int]): Boolean = !causal || order.indices.forall(k => after(order(k)).forall(order.take(k).contains))
      is.permutations.filter(admissible).map(_.foldLeft(start)((rows, i) => ops(i).effect(rows).filter(ms).sorted)).toSet
    }
  }

  def observed(r: Int, count: Int => Int): Vector[Int] =
    membersOf(r).toVector.sorted.flatMap(id => Vector.fill(count(id))(id))

  /** Record that operation `i` committed (once, however many times it landed) and re-judge every component that it
    * names or that holds one of the `changed` row values, those of which the table now holds a different number.
    * `count` is how many of a value the table holds after the commit.
    */
  def after(i: Int, op: Op, changed: Iterable[Int], count: Int => Int, ops: Int => Op): Ledger = {
    var l = this
    var touched = Set.empty[Int]
    Ledger.touches(op).foreach { group =>
      val reps = group.map(l.rep).distinct
      val target = reps.head
      val ms = reps.flatMap(l.membersOf).toSet
      val os = reps.flatMap(l.operationsOf).distinct
      l = l.copy(
        comp = l.comp ++ ms.map(_ -> target),
        members = l.members -- reps + (target -> ms),
        opsOf = l.opsOf -- reps + (target -> (if (os.contains(i)) os else os :+ i)),
        invalid = l.invalid -- reps,
        undetermined = l.undetermined -- reps
      )
      touched = touched -- reps + target
    }
    (touched ++ changed.map(l.rep)).foldLeft(l) { (acc, r) =>
      acc.possible(r, ops) match {
        case None => acc.copy(undetermined = acc.undetermined + r, invalid = acc.invalid - r)
        case Some(ok) =>
          if (ok(acc.observed(r, count))) acc.copy(invalid = acc.invalid - r) else acc.copy(invalid = acc.invalid + r)
      }
    }
  }

  def describe(r: Int, count: Int => Int, ops: Int => Op, label: Int => String): String = {
    val serial = possible(r, ops).map(_.toVector.map(_.mkString("{", ",", "}")).sorted.mkString(" or ")).getOrElse("?")
    s"the table holds ${observed(r, count).mkString("{", ",", "}")} where the serial orders of " +
      s"[${operationsOf(r).map(label).mkString(", ")}] leave $serial"
  }
}

object Ledger {

  /** Components with more operations than this are not enumerated. */
  val cap = 7

  def start(initial: Vector[Int], causal: Boolean = false): Ledger =
    Ledger(initial, Map.empty, Map.empty, Map.empty, Set.empty, Set.empty, causal)

  /** The row values an operation creates. */
  def creates(op: Op): Vector[Int] = op match {
    case AppendRows(rows)           => rows.flatMap(_._2)
    case AppendRow(id, _, _)        => Vector(id)
    case UpdateByVector(_, to)      => Vector(to)
    case UpsertByEquality(_, to, _) => Vector(to)
    case Ambiguous(inner, _)        => creates(inner)
    case _                          => Vector.empty
  }

  /** The row values an operation names as the target of a delete or an update. */
  def targets(op: Op): Vector[Int] = op match {
    case DeleteByVector(id, _)      => Vector(id)
    case DeleteByEquality(id, _)    => Vector(id)
    case CopyOnWriteDelete(id)      => Vector(id)
    case UpdateByVector(id, _)      => Vector(id)
    case UpsertByEquality(id, _, _) => Vector(id)
    case Ambiguous(inner, _)        => targets(inner)
    case _                          => Vector.empty
  }

  /** The row values an operation's effect names, grouped so that the values of one group join one component. */
  def touches(op: Op): Vector[Vector[Int]] = op match {
    case AppendRows(rows)          => rows.flatMap(_._2).map(Vector(_))
    case AppendRow(id, _, _)       => Vector(Vector(id))
    case DeleteByVector(id, _)     => Vector(Vector(id))
    case DeleteByEquality(id, _)   => Vector(Vector(id))
    case CopyOnWriteDelete(id)     => Vector(Vector(id))
    case UpdateByVector(id, to)    => Vector(Vector(id, to))
    case UpsertByEquality(id, to, _) => Vector(Vector(id, to))
    case Ambiguous(inner, _)       => touches(inner)
    case _: Compaction | _: ExpireSnapshots | _: Refresh => Vector.empty
  }
}

/** Seeded runs of a cast of roles against one table, under a rule set. Each writer reads the table, plans an operation
  * that is correct in isolation, and commits it as the harness's enumerated histories do: unchanged when the table has
  * not moved, and otherwise as a retry that the rule set judges. The run records what the retries did to the table
  * (against the ledger's ground truth), what queries saw, and how much the writers contended for the commit.
  */
object Chaos {

  final class RoleStats {
    var started = 0 // operations planned
    var landed = 0
    var firstTry = 0 // landed without losing a compare-and-swap or being judged as a retry
    var casFailures = 0
    var refused = 0 // a retry condition did not hold
    var gaveUp = 0 // compare-and-swap retries exhausted
    var wasted = 0L // ticks of work discarded by refusals and by giving up
    var worked = 0L // ticks of work in operations that reached a commit attempt
    var waited = 0L // ticks between an operation's first commit attempt and its landing
    var maxWait = 0
    var lastProgress = 0 // the tick at which the actor began the first of its operations since it last landed one
    var trying = false // whether it has begun an operation since then
    var maxDrought = 0 // its longest stretch from such a tick to its next landing
    def finished: Int = landed + refused + gaveUp

    // For queries: how many there were, how long they ran, and how many commits had landed, by the time each
    // finished, that its snapshot did not include. The early and late figures cover the first and last thirds of the run.
    var queries = 0
    var queryTicks = 0L
    var behind = 0L
    var earlyQueries, lateQueries = 0
    var earlyBehind, lateBehind = 0L
    def meanBehind: Double = if (queries == 0) 0.0 else behind.toDouble / queries
    def meanEarlyBehind: Double = if (earlyQueries == 0) 0.0 else earlyBehind.toDouble / earlyQueries
    def meanLateBehind: Double = if (lateQueries == 0) 0.0 else lateBehind.toDouble / lateQueries
    def meanQueryTicks: Double = if (queries == 0) 0.0 else queryTicks.toDouble / queries

    def began(t: Int): Unit = if (!trying) { trying = true; lastProgress = t }
    def progressed(t: Int): Unit = if (trying) { maxDrought = math.max(maxDrought, t - lastProgress); trying = false }

    def +=(o: RoleStats): Unit = {
      started += o.started; landed += o.landed; firstTry += o.firstTry; casFailures += o.casFailures
      refused += o.refused; gaveUp += o.gaveUp; wasted += o.wasted; worked += o.worked; waited += o.waited
      maxWait = math.max(maxWait, o.maxWait); maxDrought = math.max(maxDrought, o.maxDrought)
      queries += o.queries; queryTicks += o.queryTicks; behind += o.behind
      earlyQueries += o.earlyQueries; lateQueries += o.lateQueries; earlyBehind += o.earlyBehind; lateBehind += o.lateBehind
    }
  }

  /** How one write ended. */
  sealed abstract class Ending(val name: String)
  object Ending {
    case object Landed extends Ending("landed")

    /** A retry condition did not hold, so the writer had to fail the commit. */
    case object Refused extends Ending("refused")

    /** The writer lost the catalog's compare-and-swap more times than it retries, and discarded its work. */
    case object Abandoned extends Ending("abandoned")
    case object Unfinished extends Ending("unfinished")
  }

  /** One write, from the writer's side. Its `id` is a letter for the kind of write and a number that is the writer's
    * own (its position in the cast, in millions) plus the ordinal of the write in that writer's stream: `D3000012` is
    * the twelfth write of writer 3, a delete. Rows are numbered the same way by the writer that created them, so that
    * `D3000012 dv-delete(1000045)` deletes the forty-fifth row that writer 1 created.
    */
  final case class Write(
      id: String,
      actor: String,
      role: Role,
      kind: String,
      label: String,
      started: Int,
      work: Int,
      firstAttempt: Int = -1,
      ended: Int = -1,
      ending: Ending = Ending.Unfinished,
      lostSwaps: Int = 0,
      judged: Boolean = false
  ) {
    def describe: String = s"$id $label"
  }

  /** The letter and the name of each kind of write. */
  def kindOf(op: Op): (Char, String) = op match {
    case _: AppendRows | _: AppendRow => 'I' -> "insert"
    case _: UpsertByEquality          => 'P' -> "upsert"
    case _: UpdateByVector            => 'U' -> "update (vector)"
    case _: DeleteByVector            => 'D' -> "delete (vector)"
    case _: CopyOnWriteDelete         => 'W' -> "delete (rewrite)"
    case _: DeleteByEquality          => 'E' -> "erase (equality)"
    case _: Compaction                => 'C' -> "compaction"
    case Ambiguous(inner, _)          => kindOf(inner)
    case _                            => 'X' -> "other"
  }

  /** A finding about progress, as distinct from the safety findings of `Finding`: the table may be entirely correct
    * while an actor gets little or nothing done. `Stalled` is an actor whose longest stretch without landing a commit,
    * counted from when it began the first operation of that stretch, lasted at least half the run; `Slow` is one that discarded at least half of the
    * operations it finished, because a retry condition refused them or because it kept losing the compare-and-swap;
    * `FallingBehind` is a reader of the current snapshot whose results grow staler as the run goes on.
    */
  sealed abstract class Progress(val name: String)
  object Progress {
    case object Stalled extends Progress("stalled")
    case object Slow extends Progress("slow")

    /** A reader whose queries finish at least twice as many commits behind the table late in the run as early in it. */
    case object FallingBehind extends Progress("falling behind")
  }

  final case class ProgressFinding(actor: String, role: Role, progress: Progress, detail: String)

  final case class Result(
      mix: Mix,
      ruleSet: RuleSet,
      seed: Long,
      ticks: Int,
      roles: Map[Role, RoleStats],
      progress: Vector[ProgressFinding],
      writes: Vector[Write],
      findings: Map[Finding, Int],
      snapshots: Int,
      inconsistentSnapshots: Int,
      invalidAtEnd: Vector[String],
      undetermined: Int,
      misreports: Vector[String],
      queries: Int,
      queriesOfInconsistent: Int,
      queriesExpiredUnder: Int,
      asOfMissing: Int,
      rows: Int,
      rowsAgree: Boolean, // the incrementally kept row counts equal those read from the final snapshot
      liveFiles: Int,
      maxLiveFiles: Int,
      incidents: Vector[String]
  ) {
    def harmful: Int = findings.collect { case (f, n) if Chaos.harmful(f) => n }.sum
    def needless: Int = findings.getOrElse(Finding.NeedlessRefusal, 0)

    /** Whether the run has a safety finding: a harmful retry, a wrong snapshot, a query of one, or a misreport. */
    def unsafe: Boolean = harmful > 0 || inconsistentSnapshots > 0 || misreports.nonEmpty || queriesOfInconsistent > 0
    def stalled: Vector[ProgressFinding] = progress.filter(_.progress == Progress.Stalled)
    def slow: Vector[ProgressFinding] = progress.filter(_.progress == Progress.Slow)
    def abandoned: Vector[Write] = writes.filter(_.ending == Ending.Abandoned)
    def fallingBehind: Vector[ProgressFinding] = progress.filter(_.progress == Progress.FallingBehind)
    def writers: RoleStats = { val t = new RoleStats; roles.foreach { case (r, s) => if (!r.isQuery) t += s }; t }
  }

  /** How many live files add one tick to a query. */
  val filesPerQueryTick = 40

  def harmful(f: Finding): Boolean = f match {
    case Finding.SpecHole | Finding.SilentHarmful | Finding.UnverifiableHarmful | Finding.Contradiction => true
    case _                                                                                                => false
  }

  /** The visible rows of a snapshot, as `Snapshot.visibleRows` computes them, without a scan of every equality delete
    * for every row.
    */
  def rows(s: Snapshot): Vector[Int] = {
    val global = mutable.Map.empty[Int, Long]
    val scoped = mutable.Map.empty[(Int, Int), Long]
    s.eqDeletes.foreach { e =>
      e.ids.foreach { id =>
        e.partition match {
          case None    => global(id) = math.max(global.getOrElse(id, Long.MinValue), e.dataSeq)
          case Some(p) => scoped(p -> id) = math.max(scoped.getOrElse(p -> id, Long.MinValue), e.dataSeq)
        }
      }
    }
    val b = Vector.newBuilder[Int]
    s.files.values.foreach { f =>
      val dv = s.dvs.get(f.path).filter(d => d.partition == f.partition && f.dataSeq <= d.dataSeq).map(_.positions).getOrElse(Set.empty[Int])
      f.rows.indices.foreach { p =>
        val id = f.rows(p)
        val byEquality = global.getOrElse(id, Long.MinValue) > f.dataSeq || scoped.getOrElse(f.partition -> id, Long.MinValue) > f.dataSeq
        if (!dv(p) && !byEquality) b += id
      }
    }
    b.result().sorted
  }

  def counts(s: Snapshot): Map[Int, Int] = rows(s).groupMapReduce(identity)(_ => 1)(_ + _)

  /** What the engine keeps about a snapshot so that the effect of a commit on the rows can be computed from the
    * commit's delta and not by reading the whole table: which live files hold each row value, and the highest sequence
    * number of an equality delete of each value, global and per partition.
    */
  final case class View(where: Map[Int, Set[String]], eqGlobal: Map[Int, Long], eqScoped: Map[(Int, Int), Long]) {

    /** How many visible rows of value `id` the snapshot `s`, which this view describes, holds. */
    def count(s: Snapshot, id: Int): Int =
      where.getOrElse(id, Set.empty[String]).iterator.map { path =>
        val f = s.files(path)
        val byEquality = eqGlobal.getOrElse(id, Long.MinValue) > f.dataSeq || eqScoped.getOrElse(f.partition -> id, Long.MinValue) > f.dataSeq
        if (byEquality) 0
        else {
          val dv = s.dvs.get(path).filter(d => d.partition == f.partition && f.dataSeq <= d.dataSeq).map(_.positions).getOrElse(Set.empty[Int])
          f.rows.indices.count(p => f.rows(p) == id && !dv(p))
        }
      }.sum

    /** The view of `next`, a snapshot committed on `prev`, which this view describes. */
    def advance(prev: Snapshot, next: Snapshot): View = {
      val d = next.delta
      var w = where
      d.removedFiles.foreach(path => prev.files(path).rows.distinct.foreach { id =>
        val left = w.getOrElse(id, Set.empty[String]) - path
        w = if (left.isEmpty) w - id else w + (id -> left)
      })
      d.addedFiles.foreach(f => f.rows.distinct.foreach(id => w += id -> (w.getOrElse(id, Set.empty[String]) + f.path)))
      var g = eqGlobal
      var sc = eqScoped
      d.eqDeletes.foreach { e =>
        e.ids.foreach { id =>
          e.partition match {
            case None    => g += id -> math.max(g.getOrElse(id, Long.MinValue), e.dataSeq)
            case Some(p) => sc += (p -> id) -> math.max(sc.getOrElse(p -> id, Long.MinValue), e.dataSeq)
          }
        }
      }
      View(w, g, sc)
    }
  }

  object View {
    def of(s: Snapshot): View = View(Map.empty, Map.empty, Map.empty).advance(s.copy(files = Map.empty), s.copy(delta = Delta(Set.empty, s.liveFiles, Vector.empty, s.eqDeletes)))

    /** The row values whose visible count a commit of `next` on `prev` can have changed. */
    def affected(prev: Snapshot, next: Snapshot): Set[Int] = {
      val d = next.delta
      d.removedFiles.flatMap(prev.files(_).rows) ++ d.addedFiles.flatMap(_.rows) ++
        d.dvs.flatMap(dv => prev.files.get(dv.referencedFile).toVector.flatMap(_.rows)) ++ d.eqDeletes.flatMap(_.ids)
    }
  }

  private sealed trait State { def at: Int }
  private final case class Idle(at: Int) extends State
  private final case class Reading(at: Int, snapshot: Int, consistent: Boolean, started: Int, current: Boolean) extends State

  /** An operation in flight. `attempt` is 1 for the retry of a commit of unknown outcome; `tries` counts lost
    * compare-and-swaps; `since` is the tick of the first commit attempt, or -1 before it.
    */
  private final case class Job(op: Int, base: Snapshot, plan: Plan, work: Int, attempt: Int = 0, tries: Int = 0, since: Int = -1)
  private final case class Working(at: Int, job: Job) extends State

  /** Between a refresh that observed `observed` and the compare-and-swap. `judged` is the retry's verdict and finding. */
  private final case class Committing(
      at: Int,
      job: Job,
      observed: Snapshot,
      candidate: Snapshot,
      next: Ledger,
      view: View,
      changed: Map[Int, Int],
      judged: Option[(Verdict, Finding)]
  ) extends State

  def run(mix: Mix, ruleSet: RuleSet, seed: Long, ticks0: Int = 0): Result = {
    val ticks = if (ticks0 > 0) ticks0 else mix.ticks
    val rng = new Random(seed)
    val cast: Vector[(Role, String)] =
      mix.cast.flatMap { case (role, n) => (1 to n).map(k => role -> s"${role.name}$k") }
    val initial = Snapshot.initial((0 until mix.partitions).map(p => DataFile(s"seed$p", p, Vector(2 * p + 1, 2 * p + 2), 1L)): _*)
    // Row values and write ordinals are numbered per actor, in the actor's own million.
    val rowSeq = Array.fill(cast.size)(0)
    val writeSeq = Array.fill(cast.size)(0)
    def fresh(i: Int): Int = { rowSeq(i) += 1; (i + 1) * 1000000 + rowSeq(i) }
    var writes = Vector.empty[Write]
    var recent = Vector.empty[Int] // the rows most recently created, which later writers favor as targets
    def label(op: Int): String = writes(op).describe

    var log = Vector(initial)
    var expired = Set.empty[Int]
    var ops = Vector.empty[Op]
    var ledger = Ledger.start(initial.visibleRows, causal = true)
    var headCounts = counts(initial)
    var headView = View.of(initial)
    val pool = mutable.ArrayBuffer.from(headCounts.keys.toVector.sorted) // row values that may be visible
    def held(id: Int): Int = headCounts.getOrElse(id, 0)
    var consistentAt = Vector(true)
    var landedAt = Vector(0)
    var committed = Set.empty[Int]
    var believed = Map.empty[Int, Boolean]
    val states = Array.tabulate[State](cast.size)(i => Idle(rng.nextInt(cast(i)._1.think.max + 1)))
    val stats = Array.fill(cast.size)(new RoleStats)
    val findings = mutable.Map.empty[Finding, Int].withDefaultValue(0)
    var incidents = Vector.empty[String]
    var inconsistent = 0
    var queries, queriesOfInconsistent, queriesExpiredUnder, asOfMissing = 0
    var maxLiveFiles = initial.files.size
    var t = 0

    def head: Snapshot = log.last
    def incident(s: => String): Unit = if (incidents.size < 12) incidents :+= f"t=$t%-4d $s"

    /** A visible row of the current snapshot: usually one of the most recently created, otherwise any. */
    def pick(): Option[Int] = {
      val hot = recent.filter(held(_) > 0)
      if (hot.nonEmpty && rng.nextDouble() < 0.7) Some(hot(rng.nextInt(hot.size)))
      else {
        var found = Option.empty[Int]
        while (found.isEmpty && pool.nonEmpty) {
          val k = rng.nextInt(pool.size)
          if (held(pool(k)) > 0) found = Some(pool(k))
          else { pool(k) = pool.last; pool.remove(pool.size - 1) }
        }
        found
      }
    }

    def partitionOf(base: Snapshot, id: Int): Int =
      headView.where.getOrElse(id, Set.empty[String]).headOption.map(base.files(_).partition).getOrElse(0)

    def choose(i: Int, role: Role, base: Snapshot): Option[Op] = role match {
      case Role.BatchWriter =>
        val n = Span(4, 12).draw(rng)
        val parts = Vector.fill(Span(1, 2).draw(rng))(rng.nextInt(mix.partitions)).distinct
        val ids = Vector.fill(n)(fresh(i))
        Some(AppendRows(parts.zipWithIndex.map { case (p, k) => p -> ids.zipWithIndex.collect { case (id, j) if j % parts.size == k => id } }))
      case Role.StreamingWriter =>
        Some(AppendRows(Vector(rng.nextInt(mix.partitions) -> Vector.fill(Span(1, 2).draw(rng))(fresh(i)))))
      case Role.Upserter =>
        pick().map(id => UpsertByEquality(id, fresh(i), partitionOf(base, id)))
      case Role.MergeOnReadWriter =>
        pick().map(id => if (rng.nextBoolean()) DeleteByVector(id) else UpdateByVector(id, fresh(i)))
      case Role.CopyOnWriteWriter => pick().map(CopyOnWriteDelete(_))
      case Role.Eraser            => pick().map(DeleteByEquality(_, None))
      case Role.Compactor | Role.StartSeqCompactor =>
        val byPartition = base.files.values.groupBy(_.partition).filter(_._2.size >= 2)
        Option.when(byPartition.nonEmpty) {
          val p = byPartition.maxBy { case (p, fs) => (fs.size, -p) }._1
          Compaction(if (role == Role.Compactor) OutputSeq.New else OutputSeq.Base, p, writesMap = ruleSet.translation.isDefined)
        }
      case _ => None
    }

    /** A query plans and opens every live file of its snapshot, so its time grows with their number. */
    def queryTime(role: Role, s: Snapshot): Int = math.max(1, role.work.draw(rng)) + s.files.size / filesPerQueryTick

    def idle(i: Int): Unit = states(i) = Idle(t + math.max(1, cast(i)._1.think.draw(rng)))

    def land(i: Int, job: Job, s: Snapshot, next: Ledger, view: View, changed: Map[Int, Int], clean: Boolean): Unit = {
      val st = stats(i)
      val newly = next.invalid -- ledger.invalid
      if (newly.nonEmpty && clean)
        incident(s"${cast(i)._2} ${label(job.op)}: a commit that was not a retry left the table wrong")
      ledger = next
      headView = view
      changed.foreach { case (id, n) => if (n == 0) headCounts -= id else headCounts += id -> n }
      Ledger.creates(ops(job.op)).foreach(pool += _)
      log :+= s
      consistentAt :+= ledger.invalid.isEmpty
      landedAt :+= t
      if (ledger.invalid.nonEmpty) inconsistent += 1
      maxLiveFiles = math.max(maxLiveFiles, s.files.size)
      recent = (recent ++ Ledger.creates(ops(job.op))).takeRight(12)
      if (!committed(job.op)) {
        writes = writes.updated(job.op, writes(job.op).copy(ended = t, ending = Ending.Landed, judged = !clean))
        st.landed += 1
        if (clean && job.tries == 0 && job.attempt == 0) st.firstTry += 1
        val wait = t - job.since
        st.waited += wait
        st.maxWait = math.max(st.maxWait, wait)
        st.progressed(t)
      }
      committed += job.op
    }

    def discard(i: Int, job: Job, ending: Ending): Unit = if (!committed(job.op)) {
      stats(i).wasted += job.work
      writes = writes.updated(job.op, writes(job.op).copy(ended = t, ending = ending))
    }

    /** Refresh the table, judge the commit as a retry if the table has moved, and start a compare-and-swap. */
    def refresh(i: Int, job0: Job): Unit = {
      val (role, author) = cast(i)
      val st = stats(i)
      val job = if (job0.since < 0) {
        st.worked += job0.work
        writes = writes.updated(job0.op, writes(job0.op).copy(firstAttempt = t))
        job0.copy(since = t)
      } else job0
      val op = ops(job.op)
      val current = head
      val plain = Plan.commit(current, job.base, job.plan, author, Some(job.op))
      val (candidate, judged) =
        if (current.id == job.base.id) (plain, None)
        else {
          val since = log.drop(job.base.id)
          val retained = since.filterNot(s => expired(s.id))
          val complete = retained.size == since.size
          val ownSince = job.attempt > 0 && ruleSet.recognition.exists(_.recognizes(job.op, job.plan, job.base, retained))
          val translated = ruleSet.translation.flatMap(tr => Translate(job.plan, job.base, current, retained).map(tr -> _))
          val (retried, ctx) = translated match {
            case Some((tr, res)) =>
              val c = Plan.commit(current, job.base, res.plan, author, Some(job.op))
              val x =
                if (tr.fromReadBase) RetryContext(res.plan, job.base, current, retained, complete, ownSince)
                else RetryContext(res.plan, current, current, Vector.empty, historyComplete = true, ownSince)
              (c, x)
            case None => (plain, RetryContext(job.plan, job.base, current, retained, complete, ownSince))
          }
          val verdict = translated match {
            case Some((tr, res)) if tr.gapRule && res.droppedLive => Verdict.MustFail(Vector(Translation.gapCitation))
            case _                                                => ruleSet.judge(ctx)
          }
          (retried, Some(verdict))
        }
      val view = headView.advance(current, candidate)
      val changed = View.affected(current, candidate).iterator.map(id => id -> view.count(candidate, id)).filter { case (id, n) => n != held(id) }.toMap
      val next = ledger.after(job.op, op, changed.keys, id => changed.getOrElse(id, held(id)), ops)
      val newly = next.invalid -- ledger.invalid
      val finding = judged.map(v => v -> Finding.classify(v, newly.isEmpty))
      finding match {
        case Some((_: Verdict.MustFail, f)) =>
          findings(f) += 1
          st.refused += 1
          discard(i, job, Ending.Refused)
          if (job.attempt > 0) believed += job.op -> false
          idle(i)
        case Some((_: Verdict.AlreadyApplied, f)) =>
          findings(f) += 1
          believed += job.op -> true
          idle(i)
        case _ =>
          val pending = Committing(t + role.commit.draw(rng), job, current, candidate, next, view, changed, finding)
          if (pending.at <= t) swap(i, pending) else states(i) = pending
      }
    }

    /** The catalog's compare-and-swap: it succeeds only if the table has not moved since the refresh. */
    def swap(i: Int, c: Committing): Unit = {
      val (role, author) = cast(i)
      val st = stats(i)
      val job = c.job
      if (head.id != c.observed.id) {
        st.casFailures += 1
        writes = writes.updated(job.op, writes(job.op).copy(lostSwaps = writes(job.op).lostSwaps + 1))
        if (job.tries >= mix.casRetries) {
          st.gaveUp += 1
          discard(i, job, Ending.Abandoned)
          if (job.attempt > 0) believed += job.op -> false
          idle(i)
        } else states(i) = Working(t + 1 + rng.nextInt(1 << job.tries), job.copy(tries = job.tries + 1))
      } else {
        val unknown = job.attempt == 0 && rng.nextDouble() < mix.unknownOutcome
        val lost = unknown && rng.nextBoolean()
        if (!lost) {
          c.judged.foreach { case (verdict, f) =>
            findings(f) += 1
            if (harmful(f)) {
              val newly = (c.next.invalid -- ledger.invalid).toVector.sorted
              incident(
                s"$author ${label(job.op)}, read at snapshot ${job.base.id} and retried on ${c.observed.id}: ${f.name}" +
                  newly.headOption.map(r => "; " + c.next.describe(r, id => c.changed.getOrElse(id, held(id)), ops, label)).getOrElse("")
              )
            }
          }
          land(i, job, c.candidate, c.next, c.view, c.changed, clean = c.judged.isEmpty)
        }
        if (unknown) {
          believed += job.op -> false
          states(i) = Working(t + 1 + rng.nextInt(3), job.copy(attempt = 1, tries = 0))
        } else {
          if (job.attempt > 0) believed += job.op -> true
          idle(i)
        }
      }
    }

    def step(i: Int): Unit = {
      val (role, _) = cast(i)
      states(i) match {
        case Idle(_) =>
          val busy = mix.sequential && states.exists(s => !s.isInstanceOf[Idle])
          if (busy) states(i) = Idle(t + 1)
          else
            role match {
              case Role.Janitor =>
                expired ++= log.init.filter(s => landedAt(s.id - 1) < t - mix.retain).map(_.id)
                idle(i)
              case Role.TimeTraveler =>
                val id = 1 + rng.nextInt(head.id)
                if (expired(id)) { asOfMissing += 1; idle(i) }
                else states(i) = Reading(t + queryTime(role, log(id - 1)), id, consistentAt(id - 1), t, current = false)
              case r if r.isQuery =>
                states(i) = Reading(t + queryTime(role, head), head.id, consistentAt.last, t, current = true)
              case _ =>
                val base = head
                choose(i, role, base).flatMap(op => op.plan(base).map(op -> _)) match {
                  case None => idle(i)
                  case Some((op, plan)) =>
                    ops :+= op
                    stats(i).started += 1
                    stats(i).began(t)
                    val work = math.max(1, role.work.draw(rng))
                    val (letter, kind) = kindOf(op)
                    writeSeq(i) += 1
                    writes :+= Write(s"$letter${(i + 1) * 1000000 + writeSeq(i)}", cast(i)._2, role, kind, op.label, t, work)
                    states(i) = Working(t + work, Job(ops.size - 1, base, plan, work))
                }
            }
        case Reading(_, snapshot, consistent, started, current) =>
          if (current) {
            val st = stats(i)
            val missed = head.id - snapshot
            st.queries += 1
            st.queryTicks += t - started
            st.behind += missed
            if (3 * t < ticks) { st.earlyQueries += 1; st.earlyBehind += missed }
            else if (3 * t >= 2 * ticks) { st.lateQueries += 1; st.lateBehind += missed }
          }
          queries += 1
          if (!consistent) queriesOfInconsistent += 1
          if (expired(snapshot)) queriesExpiredUnder += 1
          idle(i)
        case Working(_, job)  => refresh(i, job)
        case c: Committing    => swap(i, c)
      }
    }

    while (t < ticks) {
      rng.shuffle(states.indices.filter(states(_).at <= t).toVector).foreach(step)
      t += 1
    }

    // A writer still retrying when the run ends has not yet reported anything.
    val inFlight = states.collect { case Working(_, job) => job.op; case c: Committing => c.job.op }.toSet
    val misreports = believed.toVector.sortBy(_._1).collect {
      case (i, b) if b != committed(i) && !inFlight(i) =>
        s"${label(i)}: " + (if (committed(i)) "applied, but reported as failed" else "not applied, but reported as committed")
    }
    val byRole = mix.cast.map { case (role, _) =>
      val total = new RoleStats
      cast.indices.foreach(i => if (cast(i)._1 == role) total += stats(i))
      role -> total
    }.toMap
    val progress = cast.indices.toVector.flatMap { i =>
      val (role, actor) = cast(i)
      val s = stats(i)
      s.progressed(ticks)
      if (role.isQuery)
        Option.when(s.earlyQueries > 0 && s.lateQueries > 0 && s.meanLateBehind >= 5 && s.meanLateBehind >= 2 * s.meanEarlyBehind)(
          ProgressFinding(actor, role, Progress.FallingBehind, f"its queries finished ${s.meanEarlyBehind}%.1f commits behind the table in the first third of the run and ${s.meanLateBehind}%.1f in the last")
        )
      else if (role == Role.Janitor || s.started == 0) None
      else if (2 * s.maxDrought >= ticks)
        Some(ProgressFinding(actor, role, Progress.Stalled, s"${s.maxDrought} of $ticks ticks without landing a commit; ${s.landed} of ${s.started} operations landed"))
      else if (s.finished > 0 && 2 * (s.refused + s.gaveUp) >= s.finished)
        Some(ProgressFinding(actor, role, Progress.Slow, s"${s.refused} refused and ${s.gaveUp} abandoned of ${s.finished} finished operations"))
      else None
    }
    Result(
      mix,
      ruleSet,
      seed,
      ticks,
      byRole,
      progress,
      writes,
      findings.toMap,
      log.size,
      inconsistent,
      ledger.invalid.toVector.sorted.map(ledger.describe(_, held, ops, label)),
      ledger.undetermined.size,
      misreports,
      queries,
      queriesOfInconsistent,
      queriesExpiredUnder,
      asOfMissing,
      headCounts.values.sum,
      headCounts == counts(head),
      head.files.size,
      maxLiveFiles,
      incidents
    )
  }

  /** The rule sets a run can name, by a short key. */
  val ruleSets: Vector[(String, RuleSet)] = Vector(
    "current" -> RuleSets.specCurrent,
    "fix1" -> RuleSets.specWithFix1,
    "fix12" -> RuleSets.specWithFix1And2,
    "readbase" -> RuleSets.withReadBaseOnly,
    "identity" -> RuleSets.withIdentity,
    "maps" -> RuleSets.mapsFromCurrent,
    "maps-gap" -> RuleSets.mapsFromCurrentGapRule,
    "maps-readbase" -> RuleSets.mapsFromReadBase
  )

  /** A run worth keeping: the seed, whether it has a safety finding, and what it showed when it was recorded. */
  final case class Recorded(mix: Mix, rules: String, seed: Long, unsafe: Boolean, note: String)

  val recorded: Vector[Recorded] = Vector(
    Recorded(Mix.etl, "current", 7, unsafe = true, "E1: copy-on-write deletes retried as overwrites, which the current text does not govern, duplicate and restore rows"),
    Recorded(Mix.etl, "fix12", 7, unsafe = false, "the same cast is safe under prose fixes 1 and 2"),
    Recorded(Mix.dml, "current", 7, unsafe = true, "E1: deletion vectors retried over concurrent vectors for the same file, and compactions retried over them"),
    Recorded(Mix.dml, "fix12", 7, unsafe = false, "safe, at the cost of eight needless refusals and a stalled compactor"),
    Recorded(Mix.soloFlaky, "fix12", 2, unsafe = true, "E4: a lone process is told that an append failed, retries it and duplicates its rows"),
    Recorded(Mix.soloFlaky, "identity", 2, unsafe = false, "the same process recognizes its own commit by its identity"),
    Recorded(Mix.streaming, "fix12", 7, unsafe = false, "safe, but ten inserts and ten of eleven compactions are abandoned and the table ends with 843 files"),
    Recorded(Mix.impatient, "fix12", 7, unsafe = false, "prose fix 2 refuses four retries that would have been correct, because their window had expired"),
    Recorded(Mix.freeForAll, "fix12", 7, unsafe = true, "E4 again: with every role at once, only the commits of unknown outcome are still harmful"),
    Recorded(Mix.freeForAll, "identity", 7, unsafe = false, "safe with every role at once, with 34 writes abandoned")
  )

  private def option(args: Array[String], key: String): Option[String] =
    args.collectFirst { case a if a.startsWith(s"--$key=") => a.drop(key.length + 3) }

  private def line(r: Result): String = {
    val w = r.writers
    f"${r.mix.name}%-13s ${ruleSets.find(_._2 == r.ruleSet).map(_._1).getOrElse(r.ruleSet.name)}%-9s seed=${r.seed}%-20d " +
      f"commits ${w.landed}%5d  retries judged ${r.findings.values.sum}%5d  harmful ${r.harmful}%4d  needless ${r.needless}%4d  " +
      f"wrong snapshots ${r.inconsistentSnapshots}%5d/${r.snapshots}%-5d  queries on them ${r.queriesOfInconsistent}%4d/${r.queries}%-5d" +
      (if (r.misreports.nonEmpty) s"  misreports ${r.misreports.size}" else "") +
      (if (r.abandoned.nonEmpty) s"  abandoned writes ${r.abandoned.size}" else "") +
      (if (r.progress.nonEmpty) s"  stalled ${r.stalled.size} slow ${r.slow.size} falling behind ${r.fallingBehind.size}" else "") +
      (if (!r.rowsAgree) "  <== MODEL ERROR: row counts disagree" else "") +
      (if (r.unsafe) "  <== unsafe" else "") + (if (r.abandoned.nonEmpty) "  <== abandoned" else "")
  }

  def detail(r: Result): Unit = {
    println(s"   ${r.mix.about}; ${r.ticks} ticks under ${r.ruleSet.name}")
    println("   writers: " + r.mix.cast.flatMap { case (role, n) => (1 to n).map(k => s"${role.name}$k") }.zipWithIndex.collect {
      case (a, i) if r.writes.exists(_.actor == a) => s"${i + 1}=$a"
    }.mkString(" "))
    println(f"   ${"kind of write"}%-17s ${"writes"}%7s | ${"landed"}%7s ${"at once"}%8s ${"after lost swaps"}%17s ${"as judged retry"}%16s | ${"refused"}%8s ${"abandoned"}%10s ${"unfinished"}%11s | ${"lost swaps"}%11s ${"ticks to land: mean"}%19s ${"max"}%5s ${"work discarded"}%15s")
    r.writes.groupBy(_.kind).toVector.sortBy(-_._2.size).foreach { case (kind, ws) =>
      val landed = ws.filter(_.ending == Ending.Landed)
      val waits = landed.map(w => w.ended - w.firstAttempt)
      val done = ws.filter(_.firstAttempt >= 0)
      val discarded = ws.filter(w => w.ending == Ending.Refused || w.ending == Ending.Abandoned)
      println(
        f"   $kind%-17s ${ws.size}%7d | ${landed.size}%7d ${landed.count(w => w.lostSwaps == 0 && !w.judged)}%8d ${landed.count(_.lostSwaps > 0)}%17d ${landed.count(_.judged)}%16d | " +
          f"${ws.count(_.ending == Ending.Refused)}%8d ${ws.count(_.ending == Ending.Abandoned)}%10d ${ws.count(_.ending == Ending.Unfinished)}%11d | " +
          f"${ws.map(_.lostSwaps).sum}%11d ${if (waits.isEmpty) 0.0 else waits.sum.toDouble / waits.size}%19.1f ${waits.maxOption.getOrElse(0)}%5d " +
          f"${if (done.isEmpty) 0.0 else 100.0 * discarded.map(_.work).sum / done.map(_.work).sum}%14.1f%%"
      )
    }
    r.mix.cast.map(_._1).filter(x => x.isQuery && x != Role.TimeTraveler).foreach { role =>
      val s = r.roles(role)
      println(f"   ${role.name}%-10s ${s.queries}%8d queries, ${s.meanQueryTicks}%.1f ticks each, finishing ${s.meanBehind}%.1f commits behind the table (${s.meanEarlyBehind}%.1f early in the run, ${s.meanLateBehind}%.1f late)")
    }
    r.findings.toVector.sortBy(-_._2).foreach { case (f, n) => println(f"   $n%6d  ${f.name}") }
    println(
      s"   at the end: ${r.rows} rows in ${r.liveFiles} files (at most ${r.maxLiveFiles}); queries: ${r.queries}, of which " +
        s"${r.queriesExpiredUnder} had their snapshot expired while running; ${r.asOfMissing} queries of an old snapshot found it expired" +
        (if (r.undetermined > 0) s"; ${r.undetermined} components too large to judge" else "")
    )
    if (r.unsafe) println("   safety:")
    r.incidents.foreach(i => println(s"   ! $i"))
    r.misreports.take(5).foreach(m => println(s"   ! misreport: $m"))
    r.invalidAtEnd.take(5).foreach(i => println(s"   ! at the end, $i"))
    if (r.abandoned.nonEmpty) println(s"   abandoned writes: ${r.abandoned.size}, for example")
    r.abandoned.take(4).foreach(w => println(s"   ! ${w.actor} ${w.describe}: ${w.work} ticks of work, begun at t=${w.started}, abandoned at t=${w.ended} after losing ${w.lostSwaps} swaps"))
    if (r.progress.nonEmpty) println("   progress:")
    r.progress.foreach(p => println(s"   ~ ${p.actor} ${p.progress.name}: ${p.detail}"))
    println()
  }

  /** `sbt "commitHistories/run CHAOS"` runs every scenario under the current rules and under prose fixes 1 and 2 with
    * a fresh seed each, and prints the seed. Options: `--mix=cdc`, `--rules=current,identity`, `--seed=42` to replay,
    * `--seeds=20` for several seeds, `--ticks=2000`, and `--detail` to print every run's breakdown and not only those
    * of the runs in which something went wrong.
    */
  def chaos(args: Array[String]): Unit = {
    val mixes = option(args, "mix").map(ns => ns.split(',').toVector.map(n => Mix.all.find(_.name == n).getOrElse(sys.error(s"no scenario $n")))).getOrElse(Mix.all)
    val rules = option(args, "rules").map(_.split(',').toVector).getOrElse(Vector("current", "fix12")).map(k => ruleSets.find(_._1 == k).getOrElse(sys.error(s"no rule set $k"))._2)
    val n = option(args, "seeds").map(_.toInt).getOrElse(1)
    val first = option(args, "seed").map(_.toLong)
    val ticks = option(args, "ticks").map(_.toInt).getOrElse(0)
    val entropy = new Random()
    for (mix <- mixes; k <- 0 until n) {
      val seed = first.map(_ + k).getOrElse(entropy.nextLong() & Long.MaxValue)
      rules.foreach { rs =>
        val r = run(mix, rs, seed, ticks)
        println(line(r))
        if (r.unsafe || r.abandoned.nonEmpty || args.contains("--detail")) detail(r)
      }
    }
    if (recorded.nonEmpty) {
      println("== recorded seeds")
      recorded.foreach { rec =>
        val r = run(rec.mix, ruleSets.find(_._1 == rec.rules).get._2, rec.seed)
        println(line(r))
        println(s"   ${rec.note}")
      }
    }
  }

  /** The model of streaming ingest against compaction, `sbt "commitHistories/run CONTENTION"`: for a growing number of
    * parallel streaming writers, how the writers and the one compactor fare at the commit, as means over `--seeds`
    * runs (five by default) under `--rules` (prose fixes 1 and 2 by default).
    */
  def contention(args: Array[String]): Unit = {
    val rs = option(args, "rules").map(k => ruleSets.find(_._1 == k).getOrElse(sys.error(s"no rule set $k"))._2).getOrElse(RuleSets.specWithFix1And2)
    val n = option(args, "seeds").map(_.toInt).getOrElse(5)
    val first = option(args, "seed").map(_.toLong).getOrElse(new Random().nextLong() & Long.MaxValue)
    println(s"== streaming ingest against one compactor, under ${rs.name}; means of $n runs from seed $first")
    println(
      f"   ${"cast"}%-24s | ${"commits/100t"}%12s ${"lost CAS/commit"}%16s ${"gave up"}%8s ${"mean wait"}%10s ${"max wait"}%9s | " +
        f"${"compactions"}%11s ${"landed"}%7s ${"lost CAS"}%9s ${"refused"}%8s ${"gave up"}%8s ${"work wasted"}%12s | ${"files at end"}%12s ${"query ticks"}%12s ${"behind early"}%13s ${"behind late"}%12s ${"harmful"}%8s"
    )
    val casts = for (u <- Vector(false, true); w <- Vector(1, 2, 4, 8, 16, 32)) yield Mix.streamingVsCompaction(w, if (u) math.max(1, w / 4) else 0)
    casts.foreach { mix =>
      val rsults = (0 until n).map(k => run(mix, rs, first + k))
      def mean(f: Result => Double): Double = rsults.map(f).sum / n
      def ingest(r: Result): RoleStats = { val t = new RoleStats; r.roles.foreach { case (role, s) => if (role != Role.Compactor && !role.isQuery) t += s }; t }
      def comp(r: Result): RoleStats = r.roles(Role.Compactor)
      println(
        f"   ${mix.name}%-24s | ${mean(r => 100.0 * ingest(r).landed / r.ticks)}%12.1f " +
          f"${mean(r => ingest(r).casFailures.toDouble / math.max(1, ingest(r).landed))}%16.2f ${mean(r => ingest(r).gaveUp.toDouble)}%8.1f " +
          f"${mean(r => ingest(r).waited.toDouble / math.max(1, ingest(r).landed))}%10.2f ${mean(r => ingest(r).maxWait.toDouble)}%9.1f | " +
          f"${mean(r => comp(r).started.toDouble)}%11.1f ${mean(r => comp(r).landed.toDouble)}%7.1f ${mean(r => comp(r).casFailures.toDouble)}%9.1f " +
          f"${mean(r => comp(r).refused.toDouble)}%8.1f ${mean(r => comp(r).gaveUp.toDouble)}%8.1f " +
          f"${mean(r => if (comp(r).worked == 0) 0.0 else 100.0 * comp(r).wasted / comp(r).worked)}%11.1f%% | " +
          f"${mean(_.liveFiles.toDouble)}%12.1f ${mean(_.roles(Role.Analyst).meanQueryTicks)}%12.1f ${mean(_.roles(Role.Analyst).meanEarlyBehind)}%13.1f " +
          f"${mean(_.roles(Role.Analyst).meanLateBehind)}%12.1f ${mean(_.harmful.toDouble)}%8.1f"
      )
    }
  }
}
