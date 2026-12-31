package controllers
package contest

import controllers.AuthorsPage.{Column, Sort}
import db.scalikejdbc.AuthorStats.Row
import db.scalikejdbc.Round
import org.specs2.mutable.Specification
import ua.org.wikimedia.wlx.jury.ContestJury

import java.util.Locale

/** The authors list's page model ([[AuthorsPage]]) on rows built in memory: the order of each
  * column both ways, ties by name and the authors without a rate or an average last either way;
  * the sort parameter; the columns a round shows; the average in stars; the counts of the
  * summary; shares in the language's number format; the URLs keeping the order and the round
  * tabs' choices. No database and no Play app: what the rows hold is [[db.scalikejdbc.authors.AuthorStatsSpec]]'s,
  * the page served [[AuthorsSpec]]'s.
  */
class AuthorsPageSpec extends Specification {
  sequential

  private val Petro = "Петро Грушко"
  private val contest = ContestJury(Some(1), "WLM", 2026, "Ukraine", None)

  private val binary = Round(Some(11), 1, Some("Yes-no"), contestId = 1)
  private val rated = Round(Some(12), 2, Some("Stars"), contestId = 1, rates = Round.ratesById(5))
  private val criteria = Round(Some(13), 3, Some("Criteria"), contestId = 1, rates = Round.ratesById(10),
    hasCriteria = true)
  private val commentsOnly = Round(Some(14), 4, Some("Comments"), contestId = 1, rates = Round.commentsOnlyRound)

  private def page(rows: Seq[Row], round: Option[Round] = None, sort: Sort = Sort.Default, criteriaCount: Int = 1,
      withoutAuthor: Int = 0): AuthorsPage =
    AuthorsPage(contest, round, round.toSeq, rows, withoutAuthor, sort, criteriaCount)

  private def sorted(rows: Seq[Row], column: Column, descending: Boolean, round: Option[Round] = None): Seq[String] = {
    val sort = Sort(column, descending)
    sort.sorted(rows, page(rows, round, sort)).flatMap(_.author)
  }

  /** A yes/no round's rows as AuthorStats gives them: Ivan's file one yes and two no, ivan's one
    * no, Iván's only a vote yet to come, Петро's two yes, O'Brien's a no and a vote yet to come.
    * `rated` is the files with a vote cast, `worst` those with a no.
    */
  private val binaryRows = Seq(
    Row(Some("Ivan"), 1, approved = 1, yes = 1, no = 2, rated = 1, worst = 1),
    Row(Some("ivan"), 1, rejectedByAll = 1, no = 1, rated = 1, worst = 1),
    Row(Some("Iván"), 1, notVoted = 1),
    Row(Some(Petro), 1, approved = 1, yes = 2, rated = 1),
    Row(Some("O'Brien"), 1, rejectedByAll = 1, no = 1, rated = 1, worst = 1)
  )

  "the order" should {

    "be by name in the root collation, A-Z or Z-A: lower case first, accents after, Cyrillic last" in {
      val rows = Seq("Iván", Petro, "O'Brien", "Ivan", "ivan").map(a => Row(Some(a), 1))
      (sorted(rows, Column.Name, descending = false) === Seq("ivan", "Ivan", "Iván", "O'Brien", Petro)) and
        (sorted(rows, Column.Name, descending = true) === Seq(Petro, "O'Brien", "Iván", "Ivan", "ivan"))
    }

    "be by files either way, ties by name A-Z both ways" in {
      val rows = Seq(Row(Some("C"), 2), Row(Some("B"), 1), Row(Some("A"), 2), Row(Some("D"), 3))
      (sorted(rows, Column.Files, descending = true) === Seq("D", "A", "C", "B")) and
        (sorted(rows, Column.Files, descending = false) === Seq("B", "A", "C", "D"))
    }

    "be by an outcome's share of the author's files, then its number, ties by name, for every count column" in {
      val counts: Seq[(Column, (Row, Int) => Row)] = Seq(
        Column.Approved -> ((r, n) => r.copy(approved = n)),
        Column.RejectedByAll -> ((r, n) => r.copy(rejectedByAll = n)),
        Column.NotVoted -> ((r, n) => r.copy(notVoted = n)),
        Column.Rated -> ((r, n) => r.copy(rated = n)),
        Column.Worst -> ((r, n) => r.copy(worst = n))
      )
      // 12 of 14 before 30 of 100; 2 of 4 before 1 of 2 (the same share, more files); D and F tie
      val shares = Seq("B" -> (100, 30), "E" -> (3, 0), "C" -> (2, 1), "F" -> (4, 2), "A" -> (14, 12), "D" -> (4, 2))
      forall(counts) { case (column, set) =>
        val rows = shares.map { case (a, (files, n)) => set(Row(Some(a), files), n) }
        (sorted(rows, column, descending = true) === Seq("A", "D", "F", "C", "B", "E")) and
          (sorted(rows, column, descending = false) === Seq("E", "B", "C", "D", "F", "A"))
      }
    }

    "be by the approval rate, the authors rejected the most first ascending, those without one last either way" in {
      (sorted(binaryRows, Column.Approval, descending = false, Some(binary)) ===
        Seq("ivan", "O'Brien", "Ivan", Petro, "Iván")) and
        (sorted(binaryRows, Column.Approval, descending = true, Some(binary)) ===
          Seq(Petro, "Ivan", "ivan", "O'Brien", "Iván"))
    }

    "be by a yes/no round's outcome shares as AuthorStats counts them" in {
      sorted(binaryRows, Column.RejectedByAll, descending = true, Some(binary)) ===
        Seq("ivan", "O'Brien", "Ivan", "Iván", Petro)
    }

    "be by the average in stars, those without one last either way, ties by name" in {
      val rows = Seq(Row(Some("ivan"), 1), Row(Some("O'Brien"), 1, rated = 1, average = Some(2.0)),
        Row(Some(Petro), 1, rated = 1, worst = 1, average = Some(0.0)),
        Row(Some("Ivan"), 1, rated = 1, average = Some(3.0)),
        Row(Some("Iván"), 1, rated = 1, average = Some(2.0)))
      (sorted(rows, Column.Average, descending = true, Some(rated)) === Seq("Ivan", "Iván", "O'Brien", Petro,
        "ivan")) and
        (sorted(rows, Column.Average, descending = false, Some(rated)) === Seq(Petro, "Iván", "O'Brien", "Ivan", "ivan"))
    }

    "be by the average per criterion in a criteria round, as its stars show" in {
      // stored sums over 2 criteria: 20 is 10 stars, 12 is 6; the order the same as the sums'
      val rows =
        Seq(Row(Some("A"), 1, rated = 1, average = Some(12.0)), Row(Some("B"), 1, rated = 1, average = Some(20.0)))
      sorted(rows, Column.Average, descending = true, Some(criteria)) === Seq("B", "A")
    }
  }

  "the sort parameter" should {

    "be the column's, with `-` before it descending, and read back as the same order" in {
      (Sort(Column.Name, descending = false).param === "name") and
        (Sort(Column.RejectedByAll, descending = true).param === "-rejected") and
        forall(for (c <- Column.all; d <- Seq(true, false)) yield Sort(c, d)) { s =>
          Sort.parse(Some(s.param)) === s
        }
    }

    "be the default, files descending, for none, an empty or an unknown one" in {
      (Sort.Default === Sort(Column.Files, descending = true)) and
        forall(Seq(None, Some(""), Some(" "), Some("-"), Some("bogus"), Some("-bogus"), Some("Name"))) { p =>
          Sort.parse(p) === Sort.Default
        } and (Sort.parse(Some(" -name ")) === Sort(Column.Name, descending = true))
    }

    "toggle the column clicked again, and open another A-Z by name, lowest first by approval rate, else highest first" in {
      val byName = Sort(Column.Name, descending = false)
      (byName.toggled(Column.Name) === Sort(Column.Name, descending = true)) and
        (Sort(Column.Name, descending = true).toggled(Column.Name) === byName) and
        (Sort.Default.toggled(Column.Files) === Sort(Column.Files, descending = false)) and
        (Sort.Default.toggled(Column.Name) === byName) and
        (Sort.Default.toggled(Column.Approval) === Sort(Column.Approval, descending = false)) and
        forall(Seq(Column.Files, Column.Approved, Column.RejectedByAll, Column.NotVoted, Column.Rated, Column.Worst,
          Column.Average)) { c => byName.toggled(c) === Sort(c, descending = true) }
    }
  }

  "the columns" should {

    "be the author and the files for the contest, and for a round without a vote cast" in {
      val noVote = Seq(Row(Some("Ivan"), 2, notVoted = 2))
      forall(Seq(page(binaryRows), page(noVote, Some(binary)), page(noVote, Some(rated)),
        page(binaryRows, Some(commentsOnly)))) { p =>
        (p.columns === Seq(Column.Name, Column.Files)) and (p.binaryVotes must beFalse) and
          (p.ratedVotes must beFalse) and (p.showsWorst must beFalse)
      }
    }

    "add a yes/no round's outcomes and approval rate once it has a vote" in {
      val p = page(binaryRows, Some(binary))
      (p.columns === Seq(Column.Name, Column.Files, Column.Approved, Column.RejectedByAll, Column.NotVoted,
        Column.Approval)) and (p.binaryVotes must beTrue) and (p.ratedVotes must beFalse) and (p.showsWorst must beFalse)
    }

    "add a rated round's rated files and average, the ✗ only where the round takes it or has one" in {
      val votes = Seq(Row(Some("Ivan"), 1, rated = 1, average = Some(3.0)))
      val withWorst = votes :+ Row(Some(Petro), 1, rated = 1, worst = 1, average = Some(0.0))
      val plain = Seq(Column.Name, Column.Files, Column.Rated, Column.Average)
      val worst = Seq(Column.Name, Column.Files, Column.Rated, Column.Worst, Column.Average)
      (page(votes, Some(rated)).columns === plain) and (page(votes, Some(rated)).ratedVotes must beTrue) and
        (page(votes, Some(rated)).binaryVotes must beFalse) and
        // the option on, no ✗ given yet
        (page(votes, Some(rated.copy(worstMark = true))).columns === worst) and
        // a ✗ given before the option was turned off
        (page(withWorst, Some(rated)).columns === worst) and
        // a criteria round never takes one, whatever the option
        (page(votes, Some(criteria.copy(worstMark = true)), criteriaCount = 2).columns === plain)
    }
  }

  "the average in stars" should {

    "be the stored average in a rated round, none without one or for the contest" in {
      val row = Row(Some("Ivan"), 1, rated = 1, average = Some(3.0))
      (page(Seq(row), Some(rated)).stars(row) must beSome(3.0)) and
        (page(Seq(row), Some(rated)).stars(row.copy(average = None)) must beNone) and
        (page(Seq(row)).stars(row) must beNone)
    }

    "be per criterion in a criteria round, in stars of a half-star one" in {
      val sum = Row(Some("Petro"), 1, rated = 1, average = Some(12.0))
      (page(Seq(sum), Some(criteria), criteriaCount = 2).stars(sum) must beSome(6.0)) and
        (page(Seq(sum), Some(criteria.copy(halfStar = true)), criteriaCount = 2).stars(sum) must beSome(3.0)) and
        // the count only counts in a criteria round
        (page(Seq(sum), Some(rated), criteriaCount = 2).stars(sum) must beSome(12.0)) and
        (page(Seq(sum), Some(rated.copy(rates = Round.ratesById(10), halfStar = true))).stars(sum) must beSome(6.0))
    }

    "write two decimals, a dash without one" in {
      val row = Row(Some("Ivan"), 1, rated = 1, average = Some(3.0))
      (page(Seq(row), Some(rated)).average(row) === "3.00") and
        (page(Seq(row), Some(rated)).average(row.copy(average = None)) === "—") and
        (page(Seq(row), Some(criteria), criteriaCount = 2).average(row.copy(average = Some(7.0))) === "3.50")
    }
  }

  "the summary" should {

    "count the authors, all the files with those without an author, and the largest share" in {
      val rows = Seq(Row(Some("Ivan"), 2), Row(Some("ivan"), 1), Row(Some("Iván"), 1), Row(Some("O'Brien"), 1),
        Row(Some(Petro), 1))
      val p = page(rows, withoutAuthor = 1)
      (p.authors === 5) and (p.files === 7) and (p.largest.map(_._1) must beSome(2)) and
        (p.largest.map(_._2) must beSome(beCloseTo(28.57, 0.01)))
    }

    "have no largest share without authors" in {
      val p = page(Nil, withoutAuthor = 3)
      (p.authors === 0) and (p.files === 3) and (p.largest must beNone)
    }

    "count a value still stored as wiki markup by the name it shows, one with the account it names" in {
      val rows = Seq(Row(Some("Ivan"), 2), Row(Some("[[User:Ivan|Ivan K]]"), 1), Row(Some("{{SergiyBobokPhotos}}"), 1))
      page(rows).authors === 2
    }
  }

  "the page of AuthorStats' rows" should {

    "put the rows without an author, and those whose markup shows nothing, into the files without one, sorted" in {
      val all = Seq(Row(Some("ivan"), 1), Row(None, 1), Row(Some("Ivan"), 2), Row(Some("{{unknown|author}}"), 1),
        Row(Some("[[User:Ivan|Ivan K]]"), 1))
      val p = AuthorsPage.from(contest, None, Nil, all, Sort.Default)
      // files descending, ties by name: the markup value's brackets before the letters
      (p.rows.flatMap(_.author) === Seq("Ivan", "[[User:Ivan|Ivan K]]", "ivan")) and (p.withoutAuthor === 2) and
        (p.files === 6) and (p.authors === 2) and (p.criteriaCount === 1)
    }

    "average a criteria round per its criteria" in {
      val row = Row(Some("Ivan"), 1, rated = 1, average = Some(20.0))
      val p = AuthorsPage.from(contest, Some(criteria), Seq(criteria), Seq(row), Sort.Default, criteriaCount = 2)
      p.stars(p.rows.head) must beSome(10.0)
    }
  }

  "shares" should {

    "be in percent, 0 of none" in {
      (AuthorsPage.share(1, 4) === 25.0) and (AuthorsPage.share(0, 0) === 0.0) and (AuthorsPage.share(3, 3) === 100.0)
    }

    "be written with one decimal in the language's number format" in {
      (AuthorsPage.percent(AuthorsPage.share(2, 7), Locale.ENGLISH) === "28.6%") and
        (AuthorsPage.percent(AuthorsPage.share(2, 7), new Locale("uk")) === "28,6%") and
        (AuthorsPage.percent(100.0, Locale.ENGLISH) === "100.0%") and
        (AuthorsPage.percent(0.0, new Locale("uk")) === "0,0%")
    }

    "write the approval rate so, a dash without one" in {
      (AuthorsPage.approval(binaryRows.head, new Locale("uk")) === "33,3%") and
        (AuthorsPage.approval(binaryRows.head, Locale.ENGLISH) === "33.3%") and
        (AuthorsPage.approval(binaryRows(2), Locale.ENGLISH) === "—")
    }
  }

  "the URLs" should {

    "toggle the sort, for the contest or the round, with the round tabs' order and grouping kept" in {
      val filter = RoundsFilter.Default.withOrder(RoundsFilter.Order.Newest).withGroup(Some(false))
      val p = page(binaryRows, Some(binary), Sort(Column.Name, descending = false)).copy(filter = filter)
      (page(binaryRows).sortUrl(Column.Name) === "/contest/1/authors?sort=name") and
        (p.sortUrl(Column.Name) === "/contest/1/authors?round=11&sort=-name&order=newest&group=none") and
        (p.sortUrl(Column.Approval) === "/contest/1/authors?round=11&sort=approval&order=newest&group=none") and
        forall(Column.all)(c => p.sortUrl(c) must contain("order=newest&group=none"))
    }

    "open another round, or the contest, in the same order" in {
      val p = page(binaryRows, Some(binary), Sort(Column.Approval, descending = true))
      (p.roundUrl(Some(rated)) === "/contest/1/authors?round=12&sort=-approval") and
        (p.roundUrl(None) === "/contest/1/authors?sort=-approval")
    }
  }
}
