package testkit

import org.specs2.mutable.Specification

import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}

/** [[Unique]]'s values: never twice in the JVM, also from threads at once (testing practices §1.9a). */
class UniqueSpec extends Specification with SerialGroup {
  sequential

  override protected def serialReason: String =
    "runs its work on threads of its own"

  "an email" should {

    "be the local part, a suffix and the domain, never the same twice, also from threads at once" in {
      implicit val ec: ExecutionContext = ExecutionContext.global
      val emails = Await.result(Future.sequence((1 to 8).map(_ => Future((1 to 500).map(_ => Unique.email("admin"))))),
        10.seconds).flatten
      (emails.distinct.size === 4000) and
        (emails must contain(beMatching("""admin-\d+@example\.com""")).forall) and
        (Unique.email("k", "example.org") must beMatching("""k-\d+@example\.org"""))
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
}
