package db

import _root_.scalikejdbc.DBSession
import ua.org.wikimedia.wlx.jury.{ContestJury, Image, ImageWithRating}

trait ImageRepo {

  def findByContestId(contestId: Long)(implicit session: DBSession): List[Image]

  def byRoundMerged(
      roundId: Long,
      pageSize: Int = Int.MaxValue,
      offset: Int = 0,
      rated: Option[Boolean] = None,
      // the rows count their approvals and rejections apart
      tally: Boolean,
      // a rated round's (not `isBinary`): a row's rate sums the grades (a ✗ as 0), and the rated
      // are any vote (`SelectionQuery.grades`)
      grades: Boolean = false
  )(implicit session: DBSession): Seq[ImageWithRating]
}
