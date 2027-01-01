package deployment

import org.specs2.mutable.Specification
import wlxjury.build.TestForks

import java.io.File
import java.lang.management.ManagementFactory
import java.util.Locale
import scala.io.Source
import scala.jdk.CollectionConverters._
import scala.util.Using

/** The test forks' rules (project/TestForks.scala, which build.sbt applies; testing practices §8.5). */
class TestForksSpec extends Specification {
  sequential

  // the forks without recycling, which a memory-limited run would otherwise get ("the groups")
  private def forks(property: Option[String], cores: Int, admittedGb: Option[String] = None,
      admittedAlone: Option[String] = None): Either[String, Int] =
    TestForks.plan(property, Some("off"), cores, admittedGb, admittedAlone).map(_.forks)

  "the number of forks" should {
    "be the property's, a whole number of at least 1" in {
      (forks(Some("4"), cores = 2) must beRight(4)) and
        (forks(Some(" 1 "), cores = 12) must beRight(1)) and
        (forks(Some("0"), cores = 12) must beLeft) and
        (forks(Some("two"), cores = 12) must beLeft)
    }
    "default to one per 4 cores, at least 1 and at most the default's limit" in {
      (forks(None, cores = 2) must beRight(1)) and
        (forks(None, cores = 4) must beRight(1)) and
        (forks(None, cores = 8) must beRight(2)) and
        (forks(None, cores = 64) must beRight(TestForks.DefaultMax))
    }
    "be capped by the memory agent-check admitted a shared run with" in {
      val oneFork = TestForks.SbtGb + TestForks.PerForkGb
      val threeFork = TestForks.SbtGb + 3 * TestForks.PerForkGb
      (forks(None, cores = 12, Some(oneFork.toString), Some("no")) must beRight(1)) and
        (forks(None, cores = 12, Some((oneFork + TestForks.PerForkGb).toString), Some("no")) must beRight(2)) and
        (forks(None, cores = 12, Some(threeFork.toString), Some("no")) must beRight(3)) and
        // never more than the cores give
        (forks(None, cores = 4, Some(threeFork.toString), Some("no")) must beRight(1)) and
        (forks(None, cores = 12, Some("64"), Some("no")) must beRight(TestForks.DefaultMax)) and
        // less than one fork's figure still runs one
        (forks(None, cores = 12, Some("2"), Some("no")) must beRight(1))
    }
    "not be capped in a run alone on the lock, nor without agent-check, nor when asked for" in {
      (forks(None, cores = 12, Some("5"), Some("yes")) must beRight(3)) and
        (forks(None, cores = 12, None, None) must beRight(3)) and
        (forks(Some("4"), cores = 12, Some("5"), Some("no")) must beRight(4)) and
        (forks(None, cores = 12, Some("much"), Some("no")) must beRight(3))
    }
    "be 5 in a run alone on the lock with --run-gb 10 on 12 cores or more, else the default" in {
      (forks(None, cores = 12, Some("10"), Some("yes")) must beRight(TestForks.AloneForks)) and
        (forks(None, cores = 32, Some("10"), Some(" yes ")) must beRight(5)) and
        // the 5-fork figure exactly: 2.5 + 1.35 x 5
        (forks(None, cores = 12, Some((TestForks.SbtGb + 5 * TestForks.PerForkGb).toString), Some("yes")) must
          beRight(5)) and
        // fewer cores: the default
        (forks(None, cores = 8, Some("10"), Some("yes")) must beRight(2)) and
        (forks(None, cores = 11, Some("10"), Some("yes")) must beRight(2)) and
        // too little room (a smaller --run-gb, or agent-check found less memory available): the default
        (forks(None, cores = 12, Some("9"), Some("yes")) must beRight(3)) and
        (forks(None, cores = 12, Some("5"), Some("yes")) must beRight(3)) and
        (forks(None, cores = 12, None, Some("yes")) must beRight(3)) and
        // shared: the slot's room, at most the default
        (forks(None, cores = 12, Some("10"), Some("no")) must beRight(3)) and
        (forks(None, cores = 12, Some("10"), None) must beRight(3)) and
        // the property wins
        (forks(Some("3"), cores = 12, Some("10"), Some("yes")) must beRight(3)) and
        (forks(Some("6"), cores = 12, Some("10"), Some("yes")) must beRight(6))
    }
    "give the default slot one fork, and the documented 3-fork figure three" in {
      (TestForks.forksFor(5.0) === 1) and (TestForks.forksFor(6.0) === 2) and (TestForks.forksFor(7.0) === 3) and
        // what a run that names N reserves, rounded up: the docs' `--run-gb 7` for 3
        (math.ceil(TestForks.SbtGb + 3 * TestForks.PerForkGb) === 7.0)
    }
  }

  "the groups" should {
    import TestForks.Plan
    def plan(recycle: Option[String], property: Option[String] = None, cores: Int = 12,
        admittedGb: Option[String] = None, admittedAlone: Option[String] = None) =
      TestForks.plan(property, recycle, cores, admittedGb, admittedAlone)

    "be twice the forks in a memory-limited run (shared, room for fewer forks than the cores give), as many as fit recycled" in {
      (plan(None, admittedGb = Some("6"), admittedAlone = Some("no")) must beRight(Plan(3, 6))) and
        (plan(None, admittedGb = Some("5"), admittedAlone = Some("no")) must beRight(Plan(2, 4))) and
        (plan(Some("auto"), admittedGb = Some("6"), admittedAlone = Some("no")) must beRight(Plan(3, 6))) and
        // within the cores' number: 8 cores give 2, which 6 GB has room for plain, 5 GB only recycled
        (plan(None, cores = 8, admittedGb = Some("6"), admittedAlone = Some("no")) must beRight(Plan(2, 2))) and
        (plan(None, cores = 8, admittedGb = Some("5"), admittedAlone = Some("no")) must beRight(Plan(2, 4))) and
        // never fewer forks than without recycling
        (plan(None, admittedGb = Some("3"), admittedAlone = Some("no")) must beRight(Plan(1, 2))) and
        (Plan(2, 4).recycled must beTrue)
    }
    "give the default slot 2 recycled forks and --run-gb 6 three" in {
      (TestForks.recycledForksFor(5.0) === 2) and (TestForks.recycledForksFor(6.0) === 3) and
        (TestForks.recycledForksFor(2.0) === 1) and
        // what a run that names 3 recycled forks reserves, rounded up
        (math.ceil(TestForks.SbtGb + 3 * TestForks.PerRecycledForkGb) === 6.0)
    }
    "be one per fork in a run with the memory, alone, without agent-check or with explicit forks" in {
      (plan(None, admittedGb = Some("7"), admittedAlone = Some("no")) must beRight(Plan(3, 3))) and
        // 4 cores give one fork, which the default slot has room for
        (plan(None, cores = 4, admittedGb = Some("5"), admittedAlone = Some("no")) must beRight(Plan(1, 1))) and
        (plan(None, admittedGb = Some("5"), admittedAlone = Some("yes")) must beRight(Plan(3, 3))) and
        (plan(None) must beRight(Plan(3, 3))) and
        (plan(None, property = Some("2"), admittedGb = Some("5"), admittedAlone = Some("no")) must beRight(
          Plan(2, 2))) and
        (Plan(3, 3).recycled must beFalse)
    }
    "be what -Dwlxjury.test.recycle forces, with the forks of that mode" in {
      (plan(Some("on")) must beRight(Plan(3, 6))) and
        (plan(Some("on"), admittedGb = Some("10"), admittedAlone = Some("yes")) must beRight(Plan(5, 10))) and
        (plan(None, admittedGb = Some("10"), admittedAlone = Some("yes")) must beRight(Plan(5, 5))) and
        (plan(Some(" ON "), property = Some("2")) must beRight(Plan(2, 4))) and
        (plan(Some("on"), admittedGb = Some("6"), admittedAlone = Some("no")) must beRight(Plan(3, 6))) and
        (plan(Some("on"), admittedGb = Some("7"), admittedAlone = Some("no")) must beRight(Plan(3, 6))) and
        (plan(Some("off"), admittedGb = Some("6"), admittedAlone = Some("no")) must beRight(Plan(2, 2))) and
        (plan(Some("off")) must beRight(Plan(3, 3))) and
        (plan(Some(""), admittedGb = Some("6"), admittedAlone = Some("no")) must beRight(Plan(3, 6)))
    }
    "refuse any other value of -Dwlxjury.test.recycle, naming it" in {
      (plan(Some("yes")) must beLeft(contain(TestForks.RecycleProperty))) and
        (plan(Some("2")) must beLeft(contain("on, off or auto")))
    }
  }

  "the forks' JVM options" should {
    "put the build's heap first, so a -Xmx in Test / javaOptions comes later and is the one taken" in {
      val heap = s"-Xmx${TestForks.ForkHeapMb}m"
      (TestForks.forkJvmOptions(Seq("-Dconfig.file=c")) === Vector(heap, "-Dconfig.file=c", "-XX:+UseSerialGC")) and
        (TestForks.forkJvmOptions(Seq("-Xmx1g")).filter(_.startsWith("-Xmx")).last === "-Xmx1g")
    }
    "be this fork's: its JVM was started with the build's heap" in {
      ManagementFactory.getRuntimeMXBean.getInputArguments.asScala.toSeq must
        contain(s"-Xmx${TestForks.ForkHeapMb}m")
    }
  }

  "the durations file's freshness" should {
    val recorded = Map("a.OneSpec" -> 1.0, "a.TwoSpec" -> 2.0, "a.GoneSpec" -> 3.0)
    "name the specs without a time and the entries that no longer exist (a moved spec's old name too)" in {
      TestForks.stale(Seq("a.OneSpec", "b.TwoSpec", "a.NewSpec"), recorded) ===
        ((Seq("a.NewSpec"), Seq("a.GoneSpec", "a.TwoSpec")))
    }
    "warn past 5 % of specs without a time, or on any entry gone, naming the refresh" in {
      val many = (1 to 100).map(i => s"x.S$i")
      val known = many.map(_ -> 1.0).toMap
      (TestForks.staleWarning(many, known) must beNone) and
        (TestForks.staleWarning(many ++ (1 to 5).map(i => s"y.New$i"), known) must beNone) and
        (TestForks.staleWarning(many ++ (1 to 6).map(i => s"y.New$i"), known) must beSome(
          contain("sbt testDurations") and contain("-Dwlxjury.test.specs-in-flight=1"))) and
        (TestForks.staleWarning(many.tail, known) must beSome(contain("x.S1")))
    }
  }

  "the balance" should {
    val durations = Map("a" -> 10.0, "b" -> 6.0, "c" -> 5.0, "d" -> 4.0, "e" -> 1.0)

    "keep every spec once, in the given order within a group" in {
      val specs = Seq("e", "d", "c", "b", "a")
      val groups = TestForks.balance(specs, durations, 2)
      (groups.flatten[String].sorted === specs.sorted) and
        (groups.forall(group => group === specs.filter(group.contains)) must beTrue)
    }
    "put the longest specs first, each where the least time is (longest processing time first)" in {
      // a 10 | b 6, c 5 → b+c 11; then d 4 → a 14; then e 1 → b+c+e 12
      TestForks.balance(Seq("a", "b", "c", "d", "e"), durations, 2) === Seq(Seq("a", "d"), Seq("b", "c", "e"))
    }
    "be one group of every spec, in order, with one fork" in {
      TestForks.balance(Seq("c", "a", "b"), durations, 1) === Seq(Seq("c", "a", "b"))
    }
    "leave out empty groups when there are more forks than specs" in {
      TestForks.balance(Seq("a", "b"), durations, 4) === Seq(Seq("a"), Seq("b"))
    }
    "count a spec without a time at the median of the recorded times" in {
      (TestForks.defaultSeconds(durations) === 5.0) and
        (TestForks.groupSeconds(Seq(Seq("a", "new")), durations) === Seq(15.0)) and
        (TestForks.defaultSeconds(Map.empty) === 1.0)
    }
    "find a moved spec's time by its class name, unless two recorded specs share it" in {
      val recorded =
        Map("controllers.RoundEditSpec" -> 30.0, "controllers.ASpec" -> 2.0, "db.ASpec" -> 4.0, "x.B" -> 0.1)
      val seconds = TestForks.secondsOf(recorded)
      (seconds("controllers.round.edit.RoundEditSpec") === 30.0) and
        (seconds("controllers.account.ASpec") === TestForks.defaultSeconds(recorded)) and
        (seconds("controllers.ASpec") === 2.0) and
        (seconds("controllers.NewSpec") === TestForks.defaultSeconds(recorded))
    }
    "be the same for the same input, whatever the order of equal times" in {
      val equal = Map("x" -> 2.0, "y" -> 2.0, "z" -> 2.0)
      TestForks.balance(Seq("z", "y", "x"), equal, 2) === Seq(Seq("z", "x"), Seq("y"))
    }
  }

  "the balance with specs in flight" should {
    // two serial specs, which run alone, and one other, which runs beside the fork's others
    val serial = Set("s1", "s2")
    val times = Map("s1" -> 10.0, "s2" -> 10.0, "a" -> 20.0)
    val specs = Seq("s1", "s2", "a")

    "spread the serial specs by their own time, the others at their time over the specs in flight" in {
      // by summed time a 20 | s1 10, s2 10: both serial specs in one fork, 20 s alone there; here s1 | s2, then
      // a's 20 / 4 = 5 where the least is
      (TestForks.balance(specs, times, 2, serial, inFlight = 4) === Seq(Seq("s1", "a"), Seq("s2"))) and
        (TestForks.balance(specs, times, 2) === Seq(Seq("a"), Seq("s1", "s2")))
    }
    "expect a group to take its serial specs' time plus the others' over the specs in flight" in {
      (TestForks.groupSeconds(Seq(Seq("s1", "a"), Seq("s2")), times, serial, inFlight = 4) === Seq(15.0, 10.0)) and
        (TestForks.groupSeconds(Seq(Seq("a"), Seq("s1", "s2")), times, serial, inFlight = 4) === Seq(5.0, 20.0)) and
        (TestForks.groupSeconds(Seq(Seq("s1", "a")), times, serial, inFlight = 1) === Seq(30.0))
    }
    "be the balance by summed time with one spec at a time, whatever the serial specs" in {
      val more = Seq("e", "d", "c", "b", "a", "s1", "s2")
      val all = times ++ Map("b" -> 6.0, "c" -> 5.0, "d" -> 4.0, "e" -> 1.0)
      TestForks.balance(more, all, 3, serial, inFlight = 1) === TestForks.balance(more, all, 3)
    }
    "give each of 3 forks a serial spec when there are 5, whatever the others" in {
      val serial5 = Set("t1", "t2", "t3", "t4", "t5")
      val all = Map("t1" -> 30.0, "t2" -> 20.0, "t3" -> 10.0, "t4" -> 5.0, "t5" -> 1.0, "x" -> 200.0, "y" -> 100.0)
      val groups = TestForks.balance(all.keys.toSeq.sorted, all, 3, serial5, inFlight = 4)
      (groups must haveSize(3)) and (groups.forall(_.exists(serial5)) must beTrue)
    }
    "keep every spec once, in the given order within a group" in {
      val more = Seq("e", "s2", "d", "c", "s1", "b", "a")
      val all = times ++ Map("b" -> 6.0, "c" -> 5.0, "d" -> 4.0, "e" -> 1.0)
      val groups = TestForks.balance(more, all, 3, serial, inFlight = 4)
      (groups.flatten[String].sorted === more.sorted) and
        (groups.forall(group => group === more.filter(group.contains)) must beTrue)
    }
  }

  "the order inside a group (-Dwlxjury.test.order)" should {
    val specs = Seq("c", "a", "d", "b", "e")
    def order(setting: Option[String]) = TestForks.order(specs, identity[String], setting)

    "keep the defined order when unset or blank, and reverse it" in {
      (order(None) === Right(specs)) and (order(Some(" ")) === Right(specs)) and
        (order(Some("reverse")) === Right(specs.reverse))
    }
    "shuffle every spec once, the same for the same seed whatever the order given, another for another seed" in {
      val shuffled = order(Some("shuffle:42"))
      (shuffled.map(_.sorted) === Right(specs.sorted)) and
        (TestForks.order(specs.reverse, identity[String], Some("shuffle:42")) === shuffled) and
        (order(Some("shuffle:43")) must not(beEqualTo(shuffled)))
    }
    "refuse any other setting, naming the property" in {
      (order(Some("random")).left.toOption must beSome(contain("-Dwlxjury.test.order=random"))) and
        (order(Some("shuffle:x")).left.toOption must beSome(contain("shuffle:<seed>")))
    }
  }

  "a fork's order" should {
    "run the serial group's specs first, then the others, each in the group's order" in {
      TestForks.serialFirst(Seq("a", "s1", "b", "s2", "c"), Set("s2", "s1", "gone")) ===
        Seq("s1", "s2", "a", "b", "c")
    }
    "leave a fork without a serial spec as it was" in {
      TestForks.serialFirst(Seq("c", "a", "b"), Set("s")) === Seq("c", "a", "b")
    }
    "keep the serial group's specs first, reversed or shuffled, each part in that order on its own" in {
      val fork = Seq("s1", "s2", "s3", "a", "b", "c", "d")
      val serial = Set("s1", "s2", "s3")
      def inOrder(setting: String) = TestForks.inForkOrder(fork, identity[String], serial, Some(setting))
      val shuffled = inOrder("shuffle:42").toOption.get
      (inOrder("reverse") === Right(Seq("s3", "s2", "s1", "d", "c", "b", "a"))) and
        (shuffled.take(3).toSet === serial) and (shuffled.drop(3).sorted === Seq("a", "b", "c", "d")) and
        (Seq("shuffle:1", "shuffle:7", "shuffle:20261222").map(s => inOrder(s).map(_.take(3).toSet)) ===
          Seq.fill(3)(Right(serial))) and
        (TestForks.inForkOrder(fork, identity[String], serial, None) === Right(fork)) and
        (TestForks.inForkOrder(fork, identity[String], serial, Some("random")).isLeft must beTrue)
    }
  }

  "the durations file" should {
    "read back what it writes, to a tenth of a second, whatever the default locale" in {
      val saved = Locale.getDefault
      Locale.setDefault(Locale.forLanguageTag("uk-UA"))
      val text =
        try TestForks.render(Map("controllers.ASpec" -> 12.34, "db.BSpec" -> 0.04))
        finally Locale.setDefault(saved)
      (text must contain("12.3\tcontrollers.ASpec")) and
        (TestForks.parseDurations(text.split("\n").toSeq) must beRight(
          Map("controllers.ASpec" -> 12.3, "db.BSpec" -> 0.0)))
    }
    "refuse a malformed line, naming it" in {
      TestForks.parseDurations(Seq("# a comment", "", "1.5\ta.Spec", "slow\tb.Spec")) must beLeft(contain(":4:"))
    }
    "be read by the build: the committed file parses" in {
      val file = new File(TestForks.DurationsFile)
      val lines = Using.resource(Source.fromFile(file, "UTF-8"))(_.getLines().toList)
      TestForks.parseDurations(lines) must beRight((m: Map[String, Double]) => m.size must be_>(100))
    }
  }

  "the specs in flight (-Dwlxjury.test.specs-in-flight)" should {
    "be the default unset or blank, else the property's, a whole number of at least 1" in {
      (TestForks.specsInFlight(None, unset = 4) must beRight(4)) and
        (TestForks.specsInFlight(Some(" "), unset = 1) must beRight(1)) and
        (TestForks.specsInFlight(Some(" 4 "), unset = 1) must beRight(4)) and
        (TestForks.specsInFlight(Some("1"), unset = 4) must beRight(1)) and
        (TestForks.specsInFlight(Some("0"), unset = 4) must beLeft(contain("-Dwlxjury.test.specs-in-flight=0"))) and
        (TestForks.specsInFlight(Some("four"), unset = 4) must beLeft)
    }
    "default to 4 in a local run of 3 forks or more, else 1: fewer forks, a recycled run, CI" in {
      def unset(forks: Int, groups: Int, ci: Option[String] = None) =
        TestForks.defaultSpecsInFlight(TestForks.Plan(forks, groups), ci)
      (unset(3, 3) === 4) and
        (unset(5, 5) === 4) and
        (unset(2, 2) === 1) and
        (unset(1, 1) === 1) and
        (unset(2, 4) === 1) and
        (unset(3, 6) === 1) and
        (unset(3, 3, ci = Some("true")) === 1) and
        (unset(5, 5, ci = Some("1")) === 1) and
        (unset(3, 3, ci = Some("false")) === 4) and
        (unset(3, 3, ci = Some("0")) === 4) and
        (unset(3, 3, ci = Some(" No ")) === 4) and
        (unset(3, 3, ci = Some("")) === 4)
    }
    "follow the forks' plan: a shared --run-gb 7 and a run alone take 4, the default slot and a 4-core host 1" in {
      def unset(cores: Int, admittedGb: Option[String], alone: Option[String] = None) =
        TestForks.plan(None, None, cores, admittedGb, alone).map(TestForks.defaultSpecsInFlight(_, None))
      (unset(12, Some("7")) must beRight(4)) and
        (unset(12, Some("10"), alone = Some("yes")) must beRight(4)) and
        (unset(12, None) must beRight(4)) and
        (unset(12, Some("5")) must beRight(1)) and
        (unset(4, None) must beRight(1))
    }
    "follow explicit forks: 3 take 4, on a small host too, 3 recycled and 2 take 1" in {
      def unset(forks: String, recycle: Option[String], cores: Int) =
        TestForks.plan(Some(forks), recycle, cores).map(TestForks.defaultSpecsInFlight(_, None))
      (unset("3", None, cores = 12) must beRight(4)) and
        (unset("3", None, cores = 4) must beRight(4)) and
        (unset("3", Some("on"), cores = 12) must beRight(1)) and
        (unset("2", None, cores = 12) must beRight(1))
    }
    "stay 1 in a memory-limited run of 3 forks or more: --run-gb 6 on 12 cores, 3 recycled forks" in {
      val limited = TestForks.plan(None, None, 12, Some("6"))
      (limited must beRight(TestForks.Plan(3, 6))) and
        (limited.map(TestForks.defaultSpecsInFlight(_, None)) must beRight(1))
    }
    "be at most the cores' number, which sbt's forked runner has threads for" in {
      (TestForks.specsInFlightOn(4, cores = 12) must_== 4) and
        (TestForks.specsInFlightOn(8, cores = 4) must_== 4) and
        (TestForks.specsInFlightOn(1, cores = 1) must_== 1)
    }
    "give specs2 two threads a spec in flight, at least 4, one spec at a time too" in {
      (TestForks.specs2Threads(1) === 4) and
        (TestForks.specs2Threads(2) === 4) and
        (TestForks.specs2Threads(4) === 8) and
        (TestForks.specs2Threads(8) === 16)
    }
  }

  "specs2's arguments" should {
    "lose Play's sequential, wherever it is, and keep the rest in their order" in {
      (TestForks.withoutSequential(Seq("sequential", "true", "junitxml", "console")) must_==
        Seq("junitxml", "console")) and
        (TestForks.withoutSequential(Seq("junitxml", "sequential", "true", "console")) must_==
          Seq("junitxml", "console")) and
        (TestForks.withoutSequential(Seq("ex", "sequential", "console")) must_== Seq("ex", "sequential", "console")) and
        (TestForks.withoutSequential(Seq("sequential", "false", "xonly")) must_== Seq("sequential", "false",
          "xonly")) and
        (TestForks.withoutSequential(Seq("specs2ThreadsNb", "8", "junitxml")) must_==
          Seq("specs2ThreadsNb", "8", "junitxml"))
    }
  }

  "a JUnit report's head" should {
    "give the spec's name and time" in {
      val head =
        """<?xml version='1.0' encoding='UTF-8'?>
                   |<testsuite hostname="h" name="controllers.round.source.RoundListCsvSpec" tests="29" errors="0" failures="0" skipped="0" time="29.955" timestamp="2026-12-15T16:00:57">""".stripMargin
      (TestForks.reportDuration(head) must beSome(("controllers.round.source.RoundListCsvSpec", 29.955))) and
        (TestForks.reportDuration("<testsuites/>") must beNone)
    }
  }
}
