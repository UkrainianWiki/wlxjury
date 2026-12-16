package deployment

import org.specs2.mutable.Specification
import wlxjury.build.TestForks

import java.io.File
import scala.io.Source
import scala.jdk.CollectionConverters._
import scala.util.Using

/** The test forks' rules (project/TestForks.scala, which build.sbt applies; testing practices §8.5). */
class TestForksSpec extends Specification {

  "the number of forks" should {
    "be the property's, a whole number of at least 1" in {
      (TestForks.count(Some("4"), cores = 2) must beRight(4)) and
        (TestForks.count(Some(" 1 "), cores = 12) must beRight(1)) and
        (TestForks.count(Some("0"), cores = 12) must beLeft) and
        (TestForks.count(Some("two"), cores = 12) must beLeft)
    }
    "default to one per 4 cores, at least 1 and at most the default's limit" in {
      (TestForks.count(None, cores = 2) must beRight(1)) and
        (TestForks.count(None, cores = 4) must beRight(1)) and
        (TestForks.count(None, cores = 8) must beRight(2)) and
        (TestForks.count(None, cores = 64) must beRight(TestForks.DefaultMax))
    }
    "be capped by the memory agent-check admitted a shared run with" in {
      val oneFork   = TestForks.SbtGb + TestForks.PerForkGb
      val threeFork = TestForks.SbtGb + 3 * TestForks.PerForkGb
      (TestForks.count(None, cores = 12, Some(oneFork.toString), Some("no")) must beRight(1)) and
        (TestForks.count(None, cores = 12, Some((oneFork + TestForks.PerForkGb).toString), Some("no")) must beRight(2)) and
        (TestForks.count(None, cores = 12, Some(threeFork.toString), Some("no")) must beRight(3)) and
        // never more than the cores give
        (TestForks.count(None, cores = 4, Some(threeFork.toString), Some("no")) must beRight(1)) and
        (TestForks.count(None, cores = 12, Some("64"), Some("no")) must beRight(TestForks.DefaultMax)) and
        // less than one fork's figure still runs one
        (TestForks.count(None, cores = 12, Some("2"), Some("no")) must beRight(1))
    }
    "not be capped in a run alone on the lock, nor without agent-check, nor when asked for" in {
      (TestForks.count(None, cores = 12, Some("5"), Some("yes")) must beRight(3)) and
        (TestForks.count(None, cores = 12, None, None) must beRight(3)) and
        (TestForks.count(Some("4"), cores = 12, Some("5"), Some("no")) must beRight(4)) and
        (TestForks.count(None, cores = 12, Some("much"), Some("no")) must beRight(3))
    }
    "give the default slot one fork, and the documented 3-fork figure three" in {
      (TestForks.forksFor(5.0) === 1) and (TestForks.forksFor(6.0) === 2) and (TestForks.forksFor(7.0) === 3) and
        // what a run that names N reserves, rounded up: the docs' `--run-gb 7` for 3
        (math.ceil(TestForks.SbtGb + 3 * TestForks.PerForkGb) === 7.0)
    }
  }

  "the forks' JVM options" should {
    "put the build's heap first, so a -Xmx in Test / javaOptions comes later and is the one taken" in {
      val heap = s"-Xmx${TestForks.ForkHeapMb}m"
      (TestForks.forkJvmOptions(Seq("-Dconfig.file=c")) === Vector(heap, "-Dconfig.file=c", "-XX:+UseSerialGC")) and
        (TestForks.forkJvmOptions(Seq("-Xmx1g")).filter(_.startsWith("-Xmx")).last === "-Xmx1g")
    }
    "be this fork's: its JVM was started with the build's heap" in {
      java.lang.management.ManagementFactory.getRuntimeMXBean.getInputArguments.asScala.toSeq must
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
        (TestForks.staleWarning(many ++ (1 to 6).map(i => s"y.New$i"), known) must beSome(contain("sbt testDurations"))) and
        (TestForks.staleWarning(many.tail, known) must beSome(contain("x.S1")))
    }
  }

  "the balance" should {
    val durations = Map("a" -> 10.0, "b" -> 6.0, "c" -> 5.0, "d" -> 4.0, "e" -> 1.0)

    "keep every spec once, in the given order within a group" in {
      val specs = Seq("e", "d", "c", "b", "a")
      val groups = TestForks.balance(specs, durations, 2)
      (groups.flatten.sorted === specs.sorted) and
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
      val recorded = Map("controllers.RoundEditSpec" -> 30.0, "controllers.ASpec" -> 2.0, "db.ASpec" -> 4.0, "x.B" -> 0.1)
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

  "the durations file" should {
    "read back what it writes, to a tenth of a second, whatever the default locale" in {
      val saved = java.util.Locale.getDefault
      java.util.Locale.setDefault(java.util.Locale.forLanguageTag("uk-UA"))
      val text =
        try TestForks.render(Map("controllers.ASpec" -> 12.34, "db.BSpec" -> 0.04))
        finally java.util.Locale.setDefault(saved)
      (text must contain("12.3\tcontrollers.ASpec")) and
        (TestForks.parseDurations(text.split("\n").toSeq) must beRight(Map("controllers.ASpec" -> 12.3, "db.BSpec" -> 0.0)))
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

  "a JUnit report's head" should {
    "give the spec's name and time" in {
      val head = """<?xml version='1.0' encoding='UTF-8'?>
                   |<testsuite hostname="h" name="controllers.round.source.RoundListCsvSpec" tests="29" errors="0" failures="0" skipped="0" time="29.955" timestamp="2026-12-15T16:00:57">""".stripMargin
      (TestForks.reportDuration(head) must beSome(("controllers.round.source.RoundListCsvSpec", 29.955))) and
        (TestForks.reportDuration("<testsuites/>") must beNone)
    }
  }
}
