package db.scalikejdbc
package authors

import scalikejdbc._
import services.imports.DeletedFiles
import testkit.ScopedRollbackDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{AverageRule, CriteriaRate, Image, Vote}

/** What only the SQL of the authors list does ([[AuthorStats]]): the authors grouped byte for
  * byte, as stored; a contest's files deleted on Commons counted, a round's left out once moved
  * aside; a yes/no round's file counted by one outcome; a rated round's rated files, ✗ and
  * average by its average rule; a criteria round's average over the votes rated in every
  * criterion. Each example with the few files it needs; the order, the columns and the numbers'
  * form are the page model's ([[controllers.contest.AuthorsPageSpec]]).
  */
class AuthorStatsSpec extends ScopedRollbackDbSpec {

  /** Files by `authors` (page id -> stored author). */
  private def files(authors: (Long, Option[String])*)(implicit session: DBSession): Unit =
    TestData.insertImages(authors.map { case (id, author) =>
      Image(id, s"File:F$id.jpg", None, None, 640, 480,
        author = author)
    })

  /** A category of the files `pageIds` (titles are unique): its id. */
  private def category(pageIds: Long*)(implicit session: DBSession): Long = {
    val title = s"Category:Authors of ${pageIds.mkString(",")}"
    val id = sql"INSERT INTO category (title) VALUES ($title)".updateAndReturnGeneratedKey()
    pageIds.foreach(p => sql"INSERT INTO category_members (category_id, page_id) VALUES ($id, $p)".update())
    id
  }

  /** The round inserted in a contest of its own ([[TestDb.newContest]]). */
  private def round(round: Round)(implicit session: DBSession): Round =
    TestData.insertRound(round.copy(contestId = newContest().getId))

  /** The page ids of an example's files 1 to 7 ([[Unique.pageIds]], ascending): file `n`'s is `f(n)`. */
  private def newPages(): Int => Long = {
    val ids = Unique.pageIds(7)
    n => ids(n - 1)
  }

  private def votes(round: Round, rates: (Long, Long, Int)*)(implicit session: DBSession): Unit =
    TestData.insertVotes(rates.map { case (page, juror, rate) => Vote(page, juror, round.getId, rate) })

  private def byAuthor(rows: Seq[AuthorStats.Row]): Map[Option[String], AuthorStats.Row] = {
    rows.map(_.author).distinct.size === rows.size
    rows.map(r => r.author -> r).toMap
  }

  // the contest is [[round]]'s
  private val binary = Round(None, 1, Some("Yes-no"), contestId = 0, active = true)
  private val rated = Round(None, 2, Some("Stars"), contestId = 0, rates = Round.ratesById(5), active = true)

  "a contest's authors" should {

    "be grouped byte for byte: case and accents make other authors; the files without one a row" in AutoRollbackDb {
      implicit session =>
        val f = newPages()
        files(f(1) -> Some("Ivan"), f(2) -> Some("Ivan"), f(3) -> Some("ivan"), f(4) -> Some("Iván"), f(5) -> None,
          f(6) -> Some("Ivan"))
        // file 6 is in another category
        val id = category(f(1), f(2), f(3), f(4), f(5))
        category(f(6))

        AuthorStats.ofCategory(id).map(r => r.author -> r.files).toSet ===
          Set(Some("Ivan") -> 2, Some("ivan") -> 1, Some("Iván") -> 1, None -> 1)
    }

    "count the files deleted on Commons, as the contest files page lists them" in AutoRollbackDb { implicit session =>
      val f = newPages()
      files(f(1) -> Some("Ivan"), f(2) -> Some("Ivan"))
      val id = category(f(1), f(2))
      DeletedFiles.markDeleted(Seq(f(2)))

      AuthorStats.ofCategory(id).map(r => r.author -> r.files) === Seq(Some("Ivan") -> 2)
    }

    "keep values stored as wiki markup as they are: the page shows and counts them" in AutoRollbackDb {
      implicit session =>
        val f = newPages()
        files(f(1) -> Some("Ivan"), f(2) -> Some("[[User:Ivan|Ivan K]]"), f(3) -> Some("{{SergiyBobokPhotos}}"),
          f(4) -> Some("{{unknown|author}}"))
        val id = category(f(1), f(2), f(3), f(4))

        AuthorStats.ofCategory(id).map(r => r.author -> r.files).toSet === Set(Some("Ivan") -> 1,
          Some("[[User:Ivan|Ivan K]]") -> 1, Some("{{SergiyBobokPhotos}}") -> 1, Some("{{unknown|author}}") -> 1)
        // the files the author's link opens, by the value as stored
        ImageJdbc.categoryAuthorFiles(id, "{{SergiyBobokPhotos}}") === Seq(f(3))
        ImageJdbc.categoryAuthorFiles(id, "[[User:Ivan|Ivan K]]") === Seq(f(2))
    }
  }

  "a yes/no round's authors" should {

    "count each file by one outcome, adding up to the files, with the yes and no votes cast" in AutoRollbackDb {
      implicit session =>
        val f = newPages()
        files(f(1) -> Some("A"), f(2) -> Some("B"), f(3) -> Some("C"), f(4) -> Some("D"), f(5) -> Some("A"),
          f(6) -> Some("ivan"),
          f(7) -> Some("Ivan"))
        val r = round(binary)
        val Seq(j1, j2, j3) = newJurorIds(3)
        // 1: one yes and two no, approved; 2: a no, rejected; 3: a vote yet to come, not voted; 4: a no and
        // a vote yet to come, rejected by everyone who voted; 6 and 7: a yes each, authors of their own
        votes(r, (f(1), j1, 1), (f(1), j2, -1), (f(1), j3, -1), (f(2), j1, -1), (f(3), j1, 0), (f(4), j1, -1),
          (f(4), j2, 0),
          (f(6), j1, 1), (f(7), j1, 1))
        // 5 in the round without a vote row: assigned to nobody, not voted
        sql"INSERT INTO round_image (round_id, page_id, status) VALUES (${r.getId}, ${f(5)}, 'in')".update()

        val rows = byAuthor(AuthorStats.ofRound(r))
        def outcome(
            a: String) = rows.get(Some(a)).map(r => (r.files, r.approved, r.rejectedByAll, r.notVoted, r.yes, r.no))
        // files, approved, rejected by all, not voted, yes, no
        (outcome("A") must beSome((2, 1, 0, 1, 1, 2))) and
          (outcome("B") must beSome((1, 0, 1, 0, 0, 1))) and
          (outcome("C") must beSome((1, 0, 0, 1, 0, 0))) and
          (outcome("D") must beSome((1, 0, 1, 0, 0, 1))) and
          (outcome("ivan") must beSome((1, 1, 0, 0, 1, 0))) and (outcome("Ivan") must beSome((1, 1, 0, 0, 1, 0))) and
          (rows.size === 6) and
          forall(rows.values)(r => r.approved + r.rejectedByAll + r.notVoted === r.files) and
          // a vote cast on a file makes it voted, whichever way: the page shows the round's votes
          (rows.values.map(_.rated).sum === 5)
    }

    "leave out a file deleted on Commons, its votes moved aside in an open round" in AutoRollbackDb {
      implicit session =>
        val f = newPages()
        files(f(1) -> Some("A"), f(2) -> Some("A"))
        val r = round(binary)
        val Seq(j1) = newJurorIds(1)
        votes(r, (f(1), j1, 1), (f(2), j1, -1))
        DeletedFiles.markDeleted(Seq(f(2)))

        AuthorStats.ofRound(r).map(r => (r.author, r.files, r.approved, r.rejectedByAll)) === Seq((Some("A"), 1, 1, 0))
    }
  }

  "a rated round's authors" should {

    /** 1: rated 4 and 2; 2: only unrated; 3: a ✗; 4: rated 2, and unrated by another juror. */
    def ratedRows(rule: AverageRule)(implicit session: DBSession): Map[Option[String], AuthorStats.Row] = {
      val f = newPages()
      files(f(1) -> Some("A"), f(2) -> Some("B"), f(3) -> Some("C"), f(4) -> Some("D"))
      val r = round(rated.copy(averageRule = rule, worstMark = true))
      val Seq(j1, j2) = newJurorIds(2)
      votes(r, (f(1), j1, 4), (f(1), j2, 2), (f(2), j1, 0), (f(3), j1, -1), (f(4), j1, 2), (f(4), j2, 0))
      byAuthor(AuthorStats.ofRound(r))
    }

    "count the rated files, a ✗ as rated, and those with a ✗" in AutoRollbackDb { implicit session =>
      val rows = ratedRows(AverageRule.Rated)
      rows.view.mapValues(r => (r.files, r.rated, r.worst)).toMap === Map(Some("A") -> (1, 1, 0),
        Some("B") -> (1, 0, 0), Some("C") -> (1, 1, 1), Some("D") -> (1, 1, 0))
    }

    "average the files' scores over their rated votes, a ✗ as 0, none if nothing is rated" in AutoRollbackDb {
      implicit session =>
        ratedRows(AverageRule.Rated).view.mapValues(_.average).toMap === Map(Some("A") -> Some(3.0), Some("B") -> None,
          Some("C") -> Some(0.0), Some("D") -> Some(2.0))
    }

    "average over every vote row by AverageRule.Assigned" in AutoRollbackDb { implicit session =>
      ratedRows(AverageRule.Assigned).view.mapValues(_.average).toMap === Map(Some("A") -> Some(3.0),
        Some("B") -> None, Some("C") -> Some(0.0), Some("D") -> Some(1.0))
    }

    "average an AverageRule.Sum round's files over their rated votes, as their stars are drawn" in AutoRollbackDb {
      implicit session =>
        ratedRows(AverageRule.Sum).view.mapValues(_.average).toMap === Map(Some("A") -> Some(3.0), Some("B") -> None,
          Some("C") -> Some(0.0), Some("D") -> Some(2.0))
    }

    "average an author's files per file" in AutoRollbackDb { implicit session =>
      val f = newPages()
      files(f(1) -> Some("A"), f(2) -> Some("A"))
      val r = round(rated)
      val Seq(j1, j2) = newJurorIds(2)
      votes(r, (f(1), j1, 5), (f(1), j2, 3), (f(2), j1, 1))
      // (4 + 1) / 2, not (5 + 3 + 1) / 3
      AuthorStats.ofRound(r).map(r => (r.files, r.rated, r.average)) === Seq((2, 2, Some(2.5)))
    }
  }

  "a criteria round's authors" should {

    "average the sums of the votes rated in every criterion, a partly rated vote not rated" in AutoRollbackDb {
      implicit session =>
        val f = newPages()
        files(f(1) -> Some("A"), f(2) -> Some("B"))
        val r = round(rated.copy(rates = Round.ratesById(10), criterionIds = Seq(1L, 2L)))
        val Seq(j1, j2) = newJurorIds(2)
        votes(r, (f(1), j1, 0), (f(1), j2, 0), (f(2), j1, 0), (f(2), j2, 0))
        def rate(page: Long, juror: Long, rates: (Long, Int)*) = {
          val vote = sql"SELECT id FROM vote WHERE page_id = $page AND jury_id = $juror AND round_id = ${r.getId}"
            .map(_.long(1)).single().get
          rates.foreach { case (criterion, value) => CriteriaRate.updateRateIn(vote, criterion, value) must beTrue }
        }
        rate(f(1), j1, 1L -> 10, 2L -> 10)
        rate(f(1), j2, 1L -> 2)
        rate(f(2), j1, 1L -> 8, 2L -> 6)
        rate(f(2), j2, 1L -> 6, 2L -> 4)

        // A's file: 20 by one juror, the other's partial vote unrated; B's: (14 + 10) / 2
        byAuthor(AuthorStats.ofRound(r)).view.mapValues(r => (r.rated, r.worst, r.average)).toMap ===
          Map(Some("A") -> (1, 0, Some(20.0)), Some("B") -> (1, 0, Some(12.0)))
    }
  }
}
