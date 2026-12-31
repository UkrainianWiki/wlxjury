package controllers
package round.files.list

import db.scalikejdbc.Round
import db.scalikejdbc.rewrite.ImageDbNew.SelectionQuery
import org.specs2.mutable.Specification
import ua.org.wikimedia.wlx.jury.BinaryOrder
import ua.org.wikimedia.wlx.jury.ImageWithRating.RankKey

/** The query a list of a round's files has, written out: each of the list's conditions reaches it. One left out would
  * show files that the condition should hide. Without a database.
  */
class RoundQuerySpec extends Specification {
  sequential

  private val rated = Round(id = Some(7), number = 1, contestId = 1, active = true, rates = Round.ratesById(5))
  private val binary = Round(id = Some(8), number = 2, contestId = 1, active = true, rates = Round.binaryRound)

  private val inFileOrder = Seq("s.monument_id" -> 1, "s.page_id" -> 1)
  private val byRate = ("rate" -> -1) +: inFileOrder

  private val jurorsRated =
    SelectionQuery(userId = Some(3), roundId = Some(7), order = byRate, tally = true, grades = true)
  private val jurorsBinary = jurorsRated.copy(roundId = Some(8), grades = false)

  private val list = RoundList(rated, 3)

  "a juror's list" should {
    "have their files by rate, whole" in {
      (list.query === jurorsRated) and (RoundList(binary, 3).query === jurorsBinary)
    }

    "take the region, the filter and the order" in {
      (list.copy(region = Some("14")).query === jurorsRated.copy(regions = Set("14"))) and
        (list.copy(filter = VoteFilter.Rate(4)).query === jurorsRated.copy(rate = Some(4))) and
        (list.copy(filter = VoteFilter.Rated).query === jurorsRated.copy(rated = Some(true))) and
        (list.copy(order = ListOrder.FileOrder).query === jurorsRated.copy(order = inFileOrder)) and
        (list.copy(order = ListOrder.LatestVote).query === jurorsRated.copy(order = ListOrder.LatestVote.columns)) and
        (list.copy(order = ListOrder.OldestVote).query === jurorsRated.copy(order = ListOrder.OldestVote.columns))
    }

    "be by rate in an order of all the jurors' votes, or of the comments report" in {
      (RoundList(binary, 3, order = ListOrder.Binary(BinaryOrder.Default)).query === jurorsBinary) and
        (list.copy(order = ListOrder.LatestComment).query === jurorsRated)
    }

    "take the monument, the author and the country's files" in {
      (list.copy(monument = Some("14-101-0001")).query === jurorsRated.copy(monumentId = Some("14-101-0001"))) and
        (list.copy(author = Some("Author")).query === jurorsRated.copy(author = Some("Author"))) and
        (list.copy(country = Some("UA"), countryFiles = Seq(5L, 6L)).query ===
          jurorsRated.copy(pageIds = Some(Seq(5L, 6L)))) and
        (list.copy(country = Some("UA")).query === jurorsRated.copy(pageIds = Some(Nil))) and
        (list.copy(countryFiles = Seq(5L)).query === jurorsRated)
    }

    "have the sub-regions in a round of their nomination" in {
      list.copy(round = rated.copy(specialNomination = Some("Віа Регіа"))).query === jurorsRated.copy(subRegions = true)
    }
  }

  "a list with comments" should {
    val hidden = HiddenCommentRounds(Seq(9L))

    "have the contest's, without those of the rounds hidden from the viewer" in {
      (list.copy(comments = true).query === jurorsRated.copy(commentsIn = Some(1))) and
        (list.copy(comments = true, hiddenComments = hidden).query ===
          jurorsRated.copy(commentsIn = Some(1), hiddenCommentRounds = Seq(9L))) and
        (list.copy(hiddenComments = hidden).query === jurorsRated)
    }

    "in the comments report have the round's or the contest's, and one author's" in {
      val report = list.copy(view = GalleryView.Comments, hiddenComments = hidden)
      val expected = jurorsRated.copy(commentsIn = Some(1), commentsRound = Some(7), hiddenCommentRounds = Seq(9L))
      (report.query === expected) and
        (report.copy(commentScope = CommentScope.AllRounds).query === expected.copy(commentsRound = None)) and
        (report.copy(commenter = Some(4)).query === expected.copy(commentsBy = Some(4))) and
        // only the report has them
        (list.copy(comments = true, commenter = Some(4)).query === jurorsRated.copy(commentsIn = Some(1)))
    }

    "in the comments report's own order take the latest comment in its scope" in {
      val report = list.copy(view = GalleryView.Comments, order = ListOrder.LatestComment, commenter = Some(4),
        hiddenComments = hidden)
      report.query.order ===
        ((SelectionQuery.latestComment(1, Some(7), Some(4), Seq(9L)) -> -1) +: inFileOrder)
    }

    "in the organisers' report, of all the jurors' votes, take the latest comment too" in {
      val latest = (SelectionQuery.latestComment(1, Some(7), None, Nil) -> -1) +: inFileOrder
      val latestBinary = (SelectionQuery.latestComment(1, Some(8), None, Nil) -> -1) +: inFileOrder
      Seq(GalleryView.Comments, GalleryView.CommentsCsv).flatMap(v =>
        Seq(rated, binary).map(r => RoundList(r, 0, view = v, order = ListOrder.LatestComment).query.order)) ===
        Seq(latest, latestBinary, latest, latestBinary)
    }
  }

  "all the jurors' list" should {
    val all = SelectionQuery(roundId = Some(7), grouped = true, filesByVotes = true, tally = true, grades = true)

    "be grouped by file, a rated round's by its average then in file order" in {
      val expected = all.copy(order = RankKey.of(rated).columns ++ inFileOrder)
      (RoundList(rated, 0).query === expected) and
        (RoundList(rated, 0, order = ListOrder.LatestVote).query === expected) and
        (RoundList(rated, 0, order = ListOrder.FileOrder).query === all.copy(order = inFileOrder))
    }

    "in a yes/no round be by the chosen order of the approvals, or in file order" in {
      val grouped = all.copy(roundId = Some(8), grades = false)
      BinaryOrder.all.map(o => RoundList(binary, 0, order = ListOrder.Binary(o)).query) ===
        BinaryOrder.all.map(o => grouped.copy(order = o.columns :+ ("s.page_id" -> 1))) and
        (RoundList(binary, 0).query === grouped.copy(order = BinaryOrder.Default.columns :+ ("s.page_id" -> 1))) and
        (RoundList(binary, 0, order = ListOrder.FileOrder).query === grouped.copy(order = inFileOrder))
    }
  }

  "a list by rate" should {
    "have the gallery's files" in {
      list.copy(view = GalleryView.ByRate).query === jurorsRated
    }
  }

  "a query without a list (GraphQL's)" should {
    "be the default list's, a juror's and all the jurors'" in {
      Seq(RoundQuery(rated, 3).query, RoundQuery(binary, 0).query) ===
        Seq(RoundList(rated, 3).query, RoundList(binary, 0).query)
    }
  }

  "a file list and a CSV" should {
    "in a yes/no round be by the chosen order of the approvals" in {
      Seq(GalleryView.FileList, GalleryView.Csv).map(v =>
        RoundList(binary, 0, view = v, order = ListOrder.Binary(BinaryOrder.Difference)).query.order) ===
        Seq.fill(2)(BinaryOrder.Difference.columns :+ ("s.page_id" -> 1))
    }

    "have each juror's vote, by the rank whatever the order" in {
      val details = SelectionQuery(roundId = Some(7), groupWithDetails = true, filesByVotes = true, tally = true,
        grades = true, order = RankKey.of(rated).columns ++ inFileOrder)
      Seq(GalleryView.FileList, GalleryView.Csv).map(v =>
        RoundList(rated, 0, view = v, order = ListOrder.FileOrder).query) ===
        Seq(details, details) and
        (RoundList(binary, 3, view = GalleryView.Csv).query === jurorsBinary.copy(groupWithDetails = true,
          order = BinaryOrder.Default.columns :+ ("s.page_id" -> 1)))
    }
  }
}
