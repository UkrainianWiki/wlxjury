package db.scalikejdbc
package contest

import org.intracer.wmua.ThumbSizes
import testkit.{ScopedDbSpec, TestData, Unique}

/** A contest's thumbnail size scheme (`contest_jury.thumb_sizes`, V127) as [[ContestJuryJdbc.thumbSizes]] reads it
  * and [[ContestJuryJdbc.setThumbSizes]] sets it, its cached one dropped once it is set, as a writer does. How long a
  * read is kept is `ContestThumbSizesSpec`'s.
  */
class ContestThumbSizesDbSpec extends ScopedDbSpec {

  private def newContest() = TestData.insertContest(s"WLE ${Unique.next()}", 2026, "Ukraine").getId

  "a contest's thumbnail size scheme" should {

    "be legacy for a new contest, and for a contest not found" in {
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
  }
}
