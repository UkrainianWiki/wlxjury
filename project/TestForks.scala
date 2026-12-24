package wlxjury.build

import java.lang.{Double => JDouble}
import java.util.{Arrays, Locale}
import scala.collection.mutable
import scala.util.{Random, Try}

/** The test suite's forks: how many test JVMs `sbt test` runs at once, and which specs each one
  * runs (build.sbt, `Test / testGrouping`; testing practices §8.5).
  *
  * Pure, so the app's tests compile this same file (build.sbt adds it to Test sources) and check
  * the rules the build applies. Written for Scala 2.12 (sbt) and 2.13 (the tests) alike.
  */
object TestForks {

  /** The system property that sets the number of forks: `sbt -Dwlxjury.test.forks=3 test`. */
  val Property = "wlxjury.test.forks"

  /** The most forks the default picks by the cores; a larger number is taken when asked for, and a
    * run alone on the lock with the room gets [[AloneForks]].
    */
  val DefaultMax = 3

  /** The forks of a run admitted alone on the lock (`agent-check.py --lock --exclusive`) whose
    * figure has room for them ([[forksFor]]: `--run-gb 10`, 2.5 + 1.35 × 5 = 9.25), on a host of
    * [[AloneMinCores]] cores or more. 5 forks took a quiet full run 35–50 s (13–17 %) under 3 forks',
    * 6 forks no faster (plan §12, "Run levers (2026-12-17)" and "5 forks alone on the lock").
    */
  val AloneForks = 5
  val AloneMinCores = 12

  /** The committed spec times, relative to the repository's root. */
  val DurationsFile = "project/test-durations.tsv"

  /** What `scripts/agent-check.py --lock` admitted the run as: the memory it reserved (`--run-gb`)
    * (a run alone: no more than the memory available when it was admitted) and whether it holds the
    * whole lock (yes or no).
    */
  val AdmittedGbVariable = "AGENT_CHECK_ADMITTED_GB"
  val AdmittedAloneVariable = "AGENT_CHECK_ADMITTED_ALONE"

  /** What a run of forks takes: sbt's JVM once the build has given back the compile's heap
    * (`Test / trimSbtHeap`, about 1.6–1.8 GB) with the Gatling fixture's container near the end, and
    * each fork (its JVM at [[ForkHeapMb]] and its MariaDB container: 1.31–1.32 GB a fork at the peaks
    * of the 384m full runs), so `--run-gb 7` for 3 forks (testing practices §8.5, workflow §4.7; a cold
    * 3-fork full run peaked at 6.6–7.0 GB at 768m, plan §12, "sbt's heap after the compile"; warm
    * ones at 384m at 5.9–6.1 GB, "The Gatling fixture in batches, the forks' heap in the build").
    */
  val SbtGb = 2.5
  val PerForkGb = 1.35

  /** Each test fork's heap in MB. The build sets it, so a plain `sbt test` is bounded too: without it
    * a fork's JVM takes a quarter of the host's memory. 384m: at most 241 MB in use after a full
    * collection in any fork (1.6x) since the Gatling fixture is built in batches, and the full suite in
    * 3 forks as fast as at 768m (plan §12, "The Gatling fixture in batches, the forks' heap in the
    * build").
    */
  val ForkHeapMb = 384

  /** The test forks' JVM options (build.sbt, `Test / testGrouping`): the build's heap first, then
    * `Test / javaOptions` (the config file, a command line's `set`), then the serial collector. The
    * JVM takes the last `-Xmx` it is given, so one set in `Test / javaOptions` (a benchmark's, a
    * measurement's) wins over the build's.
    */
  def forkJvmOptions(javaOptions: Seq[String]): Vector[String] =
    (s"-Xmx${ForkHeapMb}m" +: javaOptions.toVector) :+ "-XX:+UseSerialGC"

  /** The forks a lock slot of `gb` has room for: one per [[PerForkGb]] above [[SbtGb]], at least 1. */
  def forksFor(gb: Double): Int = math.max(1, math.floor((gb - SbtGb) / PerForkGb + 1e-9).toInt)

  /** The system property that recycles the forks or not, whatever the memory: `on` or `off`
    * (`-Dwlxjury.test.recycle=on`); unset, or `auto`, recycles a memory-limited run ([[plan]]).
    */
  val RecycleProperty = "wlxjury.test.recycle"

  /** The groups each fork runs one after another when the forks are recycled. */
  val RecycledGroupsPerFork = 2

  /** What a recycled fork takes: its JVMs, which run half as many specs and peak 125–165 MB lower, and
    * their containers: 1.12–1.16 GB a fork at the peaks of the 3-fork recycled full runs (1.25 with 2),
    * against 1.30 GB plain (1.46 with 2); the recycled runs peaked at 4.88–5.27 GB in all with 3 forks
    * and 4.48 GB with 2, within [[SbtGb]] + 1.15 a fork (5.95 and 4.8; plan §12, "Recycled forks at
    * 384m"). So the default 5 GB slot has room for 2 recycled forks and `--run-gb 6` for 3.
    */
  val PerRecycledForkGb = 1.15

  /** The recycled forks a lock slot of `gb` has room for: one per [[PerRecycledForkGb]] above
    * [[SbtGb]], at least 1.
    */
  def recycledForksFor(gb: Double): Int = math.max(1, math.floor((gb - SbtGb) / PerRecycledForkGb + 1e-9).toInt)

  /** How the suite runs: `groups` forked JVMs, each with its own MariaDB container, at most `forks`
    * at once. Recycled when there are more groups than forks: each JVM runs a share of the specs and
    * ends, and the next group's JVM starts in its place, so each JVM loads fewer classes and peaks
    * lower, for some more time (plan §12, "Lambda classes in the test JVMs", `recycled-forks`, and
    * "Recycled forks at 384m").
    */
  final case class Plan(forks: Int, groups: Int) {
    def recycled: Boolean = groups > forks
  }

  /** The forks and their groups. The cores' number is one fork per 4 cores, at most [[DefaultMax]]
    * and at least 1.
    *  - With the property: its forks (a whole number of at least 1), one group each.
    *  - A run alone on the lock whose figure has room for [[AloneForks]], on [[AloneMinCores]] cores
    *    or more: [[AloneForks]], one group each.
    *  - Another run alone on the lock, or one without agent-check (CI): the cores' number, one group
    *    each.
    *  - A run that agent-check admitted beside others: as many forks as its slot has room for
    *    ([[forksFor]]), within the cores' number, one group each. If that is fewer than the cores'
    *    number, the run is memory-limited and recycled: [[RecycledGroupsPerFork]] groups a fork, and
    *    as many forks as its slot has room for recycled ([[recycledForksFor]]), within the cores'
    *    number: on 12 cores the default 5 GB slot runs 2 (4 groups), `--run-gb 6` 3 (6 groups).
    *  - `-Dwlxjury.test.recycle=on` or `off` decides instead, for any run: `on` gives each fork
    *    [[RecycledGroupsPerFork]] groups and a shared run the recycled count, `off` one group a fork
    *    and the plain count.
    */
  def plan(property: Option[String], recycle: Option[String], cores: Int, admittedGb: Option[String] = None,
      admittedAlone: Option[String] = None): Either[String, Plan] = {
    val mode = recycle.map(_.trim.toLowerCase(Locale.ROOT)).filter(_.nonEmpty) match {
      case None | Some("auto") => Right(None)
      case Some("on")          => Right(Some(true))
      case Some("off")         => Right(Some(false))
      case Some(other)         => Left(s"-D$RecycleProperty=$other: on, off or auto")
    }
    val alone = admittedAlone.map(_.trim).contains("yes")
    val admitted = admittedGb.flatMap(gb => Try(gb.trim.toDouble).toOption)
      .filter(gb => gb > 0 && !gb.isInfinite)
    val byCores = math.max(1, math.min(DefaultMax, cores / 4))
    val byDefault =
      if (alone && cores >= AloneMinCores && admitted.exists(forksFor(_) >= AloneForks)) AloneForks else byCores
    val slot = admitted.filterNot(_ => alone)
    def recycled(forks: Int) = Plan(forks, forks * RecycledGroupsPerFork)
    mode.flatMap { forced =>
      property.map(_.trim) match {
        case Some(value) =>
          Try(value.toInt).toOption.filter(_ >= 1)
            .toRight(s"-D$Property=$value: a whole number of forks of at least 1")
            .map(n => if (forced.contains(true)) recycled(n) else Plan(n, n))
        case None =>
          slot match {
            case None     => Right(if (forced.contains(true)) recycled(byDefault) else Plan(byDefault, byDefault))
            case Some(gb) =>
              val plain = math.min(byCores, forksFor(gb))
              Right(
                if (forced.getOrElse(plain < byCores)) recycled(math.min(byCores, math.max(plain, recycledForksFor(gb))))
                else Plan(plain, plain)
              )
          }
      }
    }
  }

  /** The durations file against the specs the build defines: the specs it has no time for, by
    * name or by class name ([[secondsOf]]), and its entries no defined spec has.
    */
  def stale(specs: Seq[String], durations: Map[String, Double]): (Seq[String], Seq[String]) = {
    val bySimpleName =
      durations.keys.groupBy(simpleName).collect { case (name, names) if names.size == 1 => name }.toSet
    val unknown = specs.distinct.filterNot(spec => durations.contains(spec) || bySimpleName(simpleName(spec)))
    val defined = specs.toSet
    (unknown, durations.keys.filterNot(defined).toSeq.sorted)
  }

  /** A warning when the durations file is out of date: more than 5 % of the specs without a time,
    * or any entry for a spec that no longer exists. None when it is current enough.
    */
  def staleWarning(specs: Seq[String], durations: Map[String, Double]): Option[String] = {
    val (unknown, gone) = stale(specs, durations)
    if (unknown.size * 20 <= specs.distinct.size && gone.isEmpty) None
    else Some(s"$DurationsFile is out of date: ${unknown.size} of ${specs.distinct.size} specs have no time there" +
      (if (gone.isEmpty) ""
       else s", and ${gone.size} of its entries no longer exist (e.g. ${gone.take(3).mkString(", ")})") +
      ". Refresh it from master's CI run (its test-reports artifact), or clear target/test-reports, run the full suite " +
      s"in one fork one spec at a time (-D$Property=1 -D$SpecsInFlightProperty=1), then `sbt testDurations` " +
      "(testing practices §8.5)")
  }

  /** Each spec's seconds from the durations file: `<seconds>\t<spec>` lines, `#` comments and blank
    * lines skipped. A malformed line is refused, naming it.
    */
  def parseDurations(lines: Seq[String]): Either[String, Map[String, Double]] = {
    val parsed = lines.zipWithIndex.map { case (line, i) => (line.trim, i + 1) }
      .filterNot { case (line, _) => line.isEmpty || line.startsWith("#") }
      .map { case (line, number) =>
        line.split("\t") match {
          case Array(seconds, spec) if spec.trim.nonEmpty =>
            Try(seconds.trim.toDouble).toOption.filter(_ >= 0)
              .map(s => spec.trim -> s).toRight(s"$DurationsFile:$number: not <seconds>\\t<spec>: $line")
          case _ => Left(s"$DurationsFile:$number: not <seconds>\\t<spec>: $line")
        }
      }
    parsed.collectFirst { case Left(error) => error }.toLeft(parsed.collect { case Right(entry) => entry }.toMap)
  }

  /** The seconds a spec without a recorded time is given: the median of the recorded ones (most
    * specs are short; a long new spec is counted short until the file is written again).
    */
  def defaultSeconds(durations: Map[String, Double]): Double =
    if (durations.isEmpty) 1.0
    else {
      val sorted = durations.values.toArray
      Arrays.sort(sorted)
      sorted(sorted.length / 2)
    }

  /** A spec's recorded seconds: by its full name, else by its class name alone when exactly one
    * recorded spec has that class name (a spec moved to another package keeps its time until the
    * file is written again), else the median ([[defaultSeconds]]).
    */
  def secondsOf(durations: Map[String, Double]): String => Double = {
    val default = defaultSeconds(durations)
    val bySimpleName = durations.toSeq.groupBy { case (spec, _) => simpleName(spec) }
      .collect { case (name, Seq((_, seconds))) => name -> seconds }
    spec => durations.getOrElse(spec, bySimpleName.getOrElse(simpleName(spec), default))
  }

  private def simpleName(spec: String): String = spec.substring(spec.lastIndexOf('.') + 1)

  /** The specs in `forks` groups of about equal time: the longest first, each to the group with the
    * least time so far (the lower index on a tie; longest processing time first), each spec's time by
    * [[secondsOf]]. Deterministic: the same names and times give the same groups. Each group keeps the order of `specs`. Groups that
    * get no spec are left out, so there are never more groups than specs.
    *
    * With specs in flight (`inFlight` above 1) a fork takes about its serial specs' time, which run alone, plus the
    * others' divided by `inFlight` ([[expectedSeconds]]; the parallel-tests plan's `balance-serial`, decided
    * 2026-12-24 with `flight-default`). So the serial specs (`serial`) are placed first, by their own time, which
    * spreads them over the forks, and then the others, each counted at its time divided by `inFlight`, onto those
    * loads. One spec at a time, every spec counts at its time, as before.
    */
  def balance(specs: Seq[String], durations: Map[String, Double], forks: Int, serial: String => Boolean = _ => false,
      inFlight: Int = 1): Seq[Seq[String]] = {
    require(forks >= 1, s"forks: $forks")
    require(inFlight >= 1, s"inFlight: $inFlight")
    val seconds = secondsOf(durations)
    val loads = Array.fill(forks)(0.0)
    val assigned = mutable.Map.empty[String, Int]
    def place(names: Seq[String], cost: String => Double): Unit = {
      // by hand, not by Ordering[Double], which Scala 2.13 deprecates and 2.12 has no replacement for
      val longestFirst = names.sortWith { (a, b) =>
        val bySeconds = JDouble.compare(seconds(b), seconds(a))
        if (bySeconds != 0) bySeconds < 0 else a < b
      }
      longestFirst.foreach { spec =>
        val group = loads.indices.foldLeft(0)((least, i) => if (loads(i) < loads(least)) i else least)
        loads(group) += cost(spec)
        assigned(spec) = group
      }
    }
    val distinct = specs.distinct
    if (inFlight == 1) place(distinct, seconds)
    else {
      val (serialSpecs, others) = distinct.partition(serial)
      place(serialSpecs, seconds)
      place(others, spec => seconds(spec) / inFlight)
    }
    (0 until forks).map(group => specs.filter(spec => assigned(spec) == group)).filter(_.nonEmpty)
  }

  /** A group's expected seconds at `inFlight` specs in flight: its serial specs' times plus the others' divided by
    * `inFlight` (one spec at a time, the sum of its specs' times).
    */
  def expectedSeconds(group: Seq[String], seconds: String => Double, serial: String => Boolean, inFlight: Int)
      : Double = {
    val (serialSpecs, others) = group.distinct.partition(serial)
    serialSpecs.map(seconds).sum + others.map(seconds).sum / math.max(1, inFlight)
  }

  /** The system property that orders the specs inside each fork's group: `reverse`, or `shuffle:<seed>` (a seeded
    * shuffle, the same for the same seed and specs): `sbt -Dwlxjury.test.order=shuffle:42 test`. A spec that
    * depends on what ran before it in its JVM fails in another order (testing practices §8.5). Unset or blank: the
    * order sbt defines the specs in.
    */
  val OrderProperty = "wlxjury.test.order"

  /** `tests` in the order [[OrderProperty]]'s `setting` asks for, each named by `name`; Left with the message for a
    * setting that is neither `reverse` nor `shuffle:<seed>`.
    */
  def order[T](tests: Seq[T], name: T => String, setting: Option[String]): Either[String, Seq[T]] = {
    val Shuffle = "shuffle:"
    setting.map(_.trim).filter(_.nonEmpty) match {
      case None                             => Right(tests)
      case Some("reverse")                  => Right(tests.reverse)
      case Some(s) if s.startsWith(Shuffle) =>
        Try(s.stripPrefix(Shuffle).trim.toLong).toOption match {
          // by name first, so the shuffle doesn't depend on the order the specs came in
          case Some(seed) => Right(new Random(seed).shuffle(tests.sortBy(name)))
          case None       => Left(s"-D$OrderProperty=$s: the seed is a whole number (shuffle:<seed>)")
        }
      case Some(other) => Left(s"-D$OrderProperty=$other: reverse, or shuffle:<seed>")
    }
  }

  /** The marker of a spec of the serial group (testing practices §2.7): the build finds the specs that extend it in
    * the compile's analysis.
    */
  val SerialMarker = "testkit.SerialGroup"

  /** A fork's specs in the order it runs them: those of the serial group first, then the others, each in the order
    * of `specs`. The serial specs run one after another at the fork's start, before any other spec of the fork, so
    * that they run alone once the others run at once (the explicit-sessions plan's `parallel-specs`).
    */
  def serialFirst(specs: Seq[String], serial: Set[String]): Seq[String] = {
    val (first, rest) = specs.partition(serial)
    first ++ rest
  }

  /** A fork's specs in the order it runs them under `-Dwlxjury.test.order` (`setting`): the serial group's first,
    * then the others, each part put in that order on its own ([[order]]), so the serial specs stay first whatever
    * the order.
    */
  def inForkOrder[T](tests: Seq[T], name: T => String, serial: String => Boolean, setting: Option[String])
      : Either[String, Seq[T]] = {
    val (first, rest) = tests.partition(t => serial(name(t)))
    for {
      firstOrdered <- order(first, name, setting)
      restOrdered <- order(rest, name, setting)
    } yield firstOrdered ++ restOrdered
  }

  /** The system property that sets the specs in flight in each fork: `sbt -Dwlxjury.test.specs-in-flight=4 test`
    * (testing practices §8.5; the explicit-sessions plan's `parallel-specs`, decided 2026-12-22 as `specs-first`).
    * Unset, [[defaultSpecsInFlight]]; 1: each fork runs its specs one after another. Above 1 the build turns on
    * `Test / testForkedParallel` (with `Test / parallelExecution`, which sbt needs for it) and passes the number to
    * the forks, where `testkit.SpecGate` holds it, the serial group alone, and `SharedTestDb` sizes the shared pool
    * by it.
    */
  val SpecsInFlightProperty = "wlxjury.test.specs-in-flight"

  /** The specs in flight in each fork by [[SpecsInFlightProperty]]'s `setting`: `unset` when it is unset or blank
    * ([[defaultSpecsInFlight]]), else a whole number of at least 1; Left with the message otherwise.
    */
  def specsInFlight(setting: Option[String], unset: Int): Either[String, Int] =
    setting.map(_.trim).filter(_.nonEmpty) match {
      case None    => Right(unset)
      case Some(s) =>
        Try(s.toInt).toOption.filter(_ >= 1).toRight(s"-D$SpecsInFlightProperty=$s: a whole number of at least 1")
    }

  /** The specs in flight of a run whose [[SpecsInFlightProperty]] is unset, and the fewest forks that take them. */
  val DefaultSpecsInFlight = 4
  val FlightMinForks = 3

  /** The environment variable that marks a CI run (GitHub Actions sets `CI=true`). */
  val CiVariable = "CI"

  /** The specs in flight of a run that doesn't set [[SpecsInFlightProperty]]: [[DefaultSpecsInFlight]] in a local
    * run of [[FlightMinForks]] forks or more that isn't recycled, else 1 (decided 2026-12-24, `flight-default`; the
    * test-cost plan's §12, "The full-suite A/B of specs in flight": 4 in flight took a full run 28 % under one spec
    * at a time at 3 forks and 24 % at 5, within the same memory figures). On CI (`ci`, the [[CiVariable]], set and not
    * `false`, `0` or `no`) 1: its cells gained nothing beyond CI's own spread. A recycled run (memory-limited,
    * [[plan]]) and a run of fewer forks 1: 4 in flight wasn't measured on them.
    */
  def defaultSpecsInFlight(forks: Plan, ci: Option[String]): Int = {
    val onCi = ci.map(_.trim.toLowerCase(Locale.ROOT)).exists(v => v.nonEmpty && !Set("false", "0", "no")(v))
    if (!onCi && !forks.recycled && forks.forks >= FlightMinForks) DefaultSpecsInFlight else 1
  }

  /** The specs in flight a fork can run: sbt's forked runner (`sbt.ForkMain`) runs a JVM's specs on a pool of as
    * many threads as the JVM's processors, which `testkit.SpecGate`'s slots bound but can't raise. So at most the
    * cores' number.
    */
  def specsInFlightOn(asked: Int, cores: Int): Int = math.max(1, math.min(asked, cores))

  /** specs2's own pool (`specs2ThreadsNb`, the executor its runner runs a spec's steps and examples on; specs2's
    * default is the cores, at least 4) for `inFlight` specs at once, one spec at a time too. A spec in flight holds
    * one of its threads while it waits on its examples, which take another (the parallel spike: at 2 threads two
    * specs ran one after another, at 4 at once; at 1 specs2 deadlocks), so two a spec, at least 4: set, so that it
    * follows the setting and not the host's cores. The examples at once are then at most these threads less the
    * specs running (specs2 starts a spec's examples in batches of `batchSize`, by default the cores, so at most that
    * many of one spec): `2N - 1` at a fork's tail, one spec left, with N in flight. The shared pool is these threads
    * plus 4, at least 8 (`SharedTestDb.poolSize`), so above them at every N: with specs2's default, a spec whose
    * examples run at once ran 11 of them on 12 cores against the pool's 8, and each one's first read of a mapper's
    * column names, a second connection (ScalikeJDBC's `SQLSyntaxSupport.columns`), waited for a pool its 8
    * neighbours held (the explicit-sessions plan's `parallel-specs`, package 1); a pool of N + 4 left the same stall
    * at N = 5 (a spec's 9 examples against 9 connections).
    */
  def specs2Threads(inFlight: Int): Int = math.max(4, 2 * inFlight)

  /** specs2's arguments without the pair `sequential true`, wherever it is among them:
    * Play's sbt plugin adds `sequential true` to specs2's arguments (`PlaySettings`: `sequential`, `true`,
    * `junitxml`, `console`), which runs every spec's examples one after another whatever the spec says. The build
    * drops it (decided 2026-12-22, `play-sequential`), and each spec says `sequential` itself, or why its examples
    * may run at once (`testkit.ExamplesAtOnceSpec`). Only that pair: a `sequential` alone may be another argument's
    * value (`ex sequential`). The other arguments stay, in their order.
    */
  def withoutSequential(args: Seq[String]): Seq[String] = args match {
    case Seq()                                => Seq()
    case Seq("sequential", "true", rest @ _*) => withoutSequential(rest)
    case Seq(arg, rest @ _*)                  => arg +: withoutSequential(rest)
  }

  /** The test frameworks the build runs the specs through: specs2's and munit's own, each spec in a slot of the
    * fork's specs in flight and the serial group alone (`testkit.GatedFramework`, testing practices §2.7).
    */
  val GatedSpecs2Framework = "testkit.GatedSpecs2Framework"
  val GatedMunitFramework = "testkit.GatedMunitFramework"

  /** The expected seconds of each group at `inFlight` specs in flight ([[expectedSeconds]]), for the build's log
    * line.
    */
  def groupSeconds(groups: Seq[Seq[String]], durations: Map[String, Double], serial: String => Boolean = _ => false,
      inFlight: Int = 1): Seq[Double] = {
    val seconds = secondsOf(durations)
    groups.map(expectedSeconds(_, seconds, serial, inFlight))
  }

  private val SuiteName = """<testsuite\b[^>]*\bname="([^"]+)"""".r
  private val SuiteTime = """<testsuite\b[^>]*\btime="([0-9.]+)"""".r

  /** A spec's name and seconds from the head of sbt's JUnit report (`target/test-reports/TEST-<spec>.xml`):
    * the `testsuite` element's `name` and `time`, the sum of its examples' times. None if the head
    * has neither.
    */
  def reportDuration(head: String): Option[(String, Double)] =
    for {
      name <- SuiteName.findFirstMatchIn(head).map(_.group(1))
      seconds <- SuiteTime.findFirstMatchIn(head).flatMap(m => Try(m.group(1).toDouble).toOption)
    } yield name -> seconds

  /** The durations file's text: a header, then `<seconds>\t<spec>` sorted by spec, to a tenth. */
  def render(durations: Map[String, Double]): String =
    (Seq(
      "# Each spec's seconds in a full `sbt test` (sbt's JUnit reports), for balancing the test forks",
      "# (build.sbt, Test / testGrouping; testing practices §8.5). Written by `sbt testDurations` after",
      "# a full run; a spec not here by name takes the time of its class name here, else the median."
    ) ++ durations.toSeq.sortBy(_._1).map { case (spec, s) =>
      String.format(Locale.ROOT, "%.1f\t%s", Double.box(s), spec)
    })
      .mkString("", "\n", "\n")
}
