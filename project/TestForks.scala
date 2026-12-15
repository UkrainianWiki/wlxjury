package wlxjury.build

/** The test suite's forks: how many test JVMs `sbt test` runs at once, and which specs each one
  * runs (build.sbt, `Test / testGrouping`; testing practices §8.5).
  *
  * Pure, so the app's tests compile this same file (build.sbt adds it to Test sources) and check
  * the rules the build applies. Written for Scala 2.12 (sbt) and 2.13 (the tests) alike.
  */
object TestForks {

  /** The system property that sets the number of forks: `sbt -Dwlxjury.test.forks=3 test`. */
  val Property = "wlxjury.test.forks"

  /** The most forks the default picks; a larger number is taken when asked for. */
  val DefaultMax = 3

  /** The committed spec times, relative to the repository's root. */
  val DurationsFile = "project/test-durations.tsv"

  /** The number of forks: the property's when set (a whole number of at least 1), else one per
    * 4 cores, at most [[DefaultMax]] and at least 1.
    */
  def count(property: Option[String], cores: Int): Either[String, Int] =
    property.map(_.trim) match {
      case Some(value) =>
        scala.util.Try(value.toInt).toOption.filter(_ >= 1)
          .toRight(s"-D$Property=$value: a whole number of forks of at least 1")
      case None => Right(math.max(1, math.min(DefaultMax, cores / 4)))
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
            scala.util.Try(seconds.trim.toDouble).toOption.filter(_ >= 0)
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
      java.util.Arrays.sort(sorted)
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
    */
  def balance(specs: Seq[String], durations: Map[String, Double], forks: Int): Seq[Seq[String]] = {
    require(forks >= 1, s"forks: $forks")
    val seconds = secondsOf(durations)
    val loads = Array.fill(forks)(0.0)
    val assigned = scala.collection.mutable.Map.empty[String, Int]
    // by hand, not by Ordering[Double], which Scala 2.13 deprecates and 2.12 has no replacement for
    val longestFirst = specs.distinct.sortWith { (a, b) =>
      val bySeconds = java.lang.Double.compare(seconds(b), seconds(a))
      if (bySeconds != 0) bySeconds < 0 else a < b
    }
    longestFirst.foreach { spec =>
      val group = loads.indices.foldLeft(0)((least, i) => if (loads(i) < loads(least)) i else least)
      loads(group) += seconds(spec)
      assigned(spec) = group
    }
    (0 until forks).map(group => specs.filter(spec => assigned(spec) == group)).filter(_.nonEmpty)
  }

  /** The expected seconds of each group, for the build's log line. */
  def groupSeconds(groups: Seq[Seq[String]], durations: Map[String, Double]): Seq[Double] = {
    val seconds = secondsOf(durations)
    groups.map(_.distinct.map(seconds).sum)
  }

  private val SuiteName = """<testsuite\b[^>]*\bname="([^"]+)"""".r
  private val SuiteTime = """<testsuite\b[^>]*\btime="([0-9.]+)"""".r

  /** A spec's name and seconds from the head of sbt's JUnit report (`target/test-reports/TEST-<spec>.xml`):
    * the `testsuite` element's `name` and `time`, the sum of its examples' times. None if the head
    * has neither.
    */
  def reportDuration(head: String): Option[(String, Double)] =
    for {
      name    <- SuiteName.findFirstMatchIn(head).map(_.group(1))
      seconds <- SuiteTime.findFirstMatchIn(head).flatMap(m => scala.util.Try(m.group(1).toDouble).toOption)
    } yield name -> seconds

  /** The durations file's text: a header, then `<seconds>\t<spec>` sorted by spec, to a tenth. */
  def render(durations: Map[String, Double]): String =
    (Seq(
      "# Each spec's seconds in a full `sbt test` (sbt's JUnit reports), for balancing the test forks",
      "# (build.sbt, Test / testGrouping; testing practices §8.5). Written by `sbt testDurations` after",
      "# a full run; a spec not here by name takes the time of its class name here, else the median."
    ) ++ durations.toSeq.sortBy(_._1).map { case (spec, s) =>
      String.format(java.util.Locale.ROOT, "%.1f\t%s", Double.box(s), spec)
    })
      .mkString("", "\n", "\n")
}
