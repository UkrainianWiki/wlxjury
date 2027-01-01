package testkit

import org.specs2.mutable.Specification

import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** [[Unique]]'s values: never twice in the JVM, also from threads at once (testing practices §1.9a). */
class UniqueSpec extends Specification {
  sequential

  "an email" should {

    "be the local part, a suffix and the domain, never the same twice, also from threads at once" in {
      implicit val ec: ExecutionContext = ExecutionContext.global
      val emails: IndexedSeq[String] =
        Await.result(Future.sequence((1 to 8).map(_ => Future((1 to 500).map(_ => Unique.email("admin"))))),
          10.seconds).flatten
      (emails.distinct.size === 4000) and
        (emails must contain(beMatching("""admin-\d+@example\.com""")).forall) and
        (Unique.email("k", "example.org") must beMatching("""k-\d+@example\.org"""))
    }
  }

  "a wiki account name" should {

    "be the base and a number, with the base's separator, never the same twice" in {
      val names = Seq.fill(3)(Unique.wikiName("Board member"))
      (names.distinct.size === 3) and (names must contain(beMatching("""Board member \d+""")).forall) and
        (Unique.wikiName("Board_member") must beMatching("""Board_member_\d+""")) and
        (Unique.wikiName("Juror") must beMatching("""Juror \d+""")) and
        (Unique.wikiName("Juror_one two") must beMatching("""Juror_one two \d+""")) and
        (Unique.wikiName("") must throwAn[IllegalArgumentException]) and
        (Unique.wikiName(" Juror") must throwAn[IllegalArgumentException])
    }
  }

  "page ids" should {

    "be consecutive in a call, from 1,500,000,000 up and below Int.MaxValue, never given twice" in {
      val a = Unique.pageIds(3)
      val b = Unique.pageIds(2)
      (a.size === 3) and (b.size === 2) and (a.sliding(2).forall { case Seq(x, y) => y == x + 1 } must beTrue) and
        (a.intersect(b) must beEmpty) and ((a ++ b).min must be_>=(1500000000L)) and
        ((a ++ b).max must be_<(Int.MaxValue.toLong)) and (Unique.pageIds(0) must beEmpty)
    }
  }

  "a block of monument numbers" should {

    "move an id's last four digits into a block of ten of the range, its prefix and order kept, the range's blocks in turn" in {
      val blocks = (1 to 3).map(_ => Unique.monuments(6000 to 6999))
      val two = Seq.fill(2)(Unique.monuments(7000 to 7019).first)
      val b = blocks.head
      (blocks.map(_.first).distinct.size === 3) and (two.sorted === Seq(7000, 7010)) and
        (blocks.map(_.first).forall(n => n >= 6000 && n <= 6990 && n % 10 == 0) must beTrue) and
        (b("07-101-0002") === s"07-101-${b.first + 2}") and (b("071-01-0005") === s"071-01-${b.first + 5}") and
        (Seq("07-101-0001", "07-101-0003", "07-102-0002", "14-101-0000").map(b(_)) === Seq(s"07-101-${b.first + 1}",
          s"07-101-${b.first + 3}", s"07-102-${b.first + 2}", s"14-101-${b.first}")) and
        (Unique.monuments(0 to 9)("12-345-0004") === "12-345-0004") and
        (b("07-101-0010") must throwAn[IllegalArgumentException]) and
        (b("07-101-1") must throwAn[IllegalArgumentException]) and
        (Unique.monuments(6000 to 6004) must throwAn[IllegalArgumentException]) and
        (Unique.monuments(9990 to 10009) must throwAn[IllegalArgumentException])
    }
  }
}
