package db.scalikejdbc
package contest

import org.intracer.wmua.ThumbSizes
import scalikejdbc._
import testkit.{ScopedDbSpec, TestData, Unique}

import scala.util.Try

/** A contest's thumbnail size scheme (`contest_jury.thumb_sizes`, V127) as [[ContestJuryJdbc.thumbSizes]] reads it
  * and [[ContestJuryJdbc.setThumbSizes]] sets it, its cached one dropped once it is set, as a writer does. How long a
  * read is kept is `ContestThumbSizesSpec`'s.
  */
class ContestThumbSizesDbSpec extends ScopedDbSpec {

  private def newContest() = TestData.insertContest(s"WLE ${Unique.next()}", 2026, "Ukraine").getId

  "a contest's thumbnail size scheme" should {

    "be legacy for a contest inserted without the service (the column's default), and for a contest not found" in {
      val id = newContest()
      (ContestJuryJdbc.thumbSizes(id) === ThumbSizes.Legacy) and (ContestJuryJdbc.thumbSizes(
        999999L) === ThumbSizes.Legacy)
    }

    "flip to standard and back, read at once after each, saying whether it changed, another contest's left alone" in {
      val (id, other) = (newContest(), newContest())
      val before = ContestJuryJdbc.thumbSizes(id)
      val flips = Seq(ThumbSizes.Standard, ThumbSizes.Standard, ThumbSizes.Legacy).map { sizes =>
        val changed = ContestJuryJdbc.setThumbSizes(id, sizes)
        ContestThumbSizes.invalidate(id) // committed: the base's session commits each statement
        (changed, ContestJuryJdbc.thumbSizes(id))
      }
      (before === ThumbSizes.Legacy) and
        (flips === Seq((true, ThumbSizes.Standard), (false, ThumbSizes.Standard), (true, ThumbSizes.Legacy))) and
        (ContestJuryJdbc.setThumbSizes(other, ThumbSizes.Standard) must beTrue) and
        (ContestJuryJdbc.thumbSizes(id) === ThumbSizes.Legacy)
    }

    "take only the two schemes' names, byte for byte (its check), as a statement past the DAO would write them" in {
      val id = newContest()
      def set(value: Option[String]) = Try(sql"UPDATE contest_jury SET thumb_sizes = $value WHERE id = $id".update())
      def stored = sql"SELECT thumb_sizes FROM contest_jury WHERE id = $id".map(_.string(1)).single()
      (Seq("standard", "legacy").map(v => set(Some(v)).isSuccess) === Seq(true, true)) and
        (forall(Seq(Some("Standard"), Some("current"), Some(""), None))(v => set(v) must beFailedTry)) and
        (stored === Some("legacy"))
    }
  }
}
