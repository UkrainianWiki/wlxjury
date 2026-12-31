package controllers
package gallery.votes

import db.scalikejdbc._
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import testkit.TestData
import testkit.Unique
import testkit.{CsvRows, ScopedAppDbSpec}
import ua.org.wikimedia.wlx.jury._

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A criteria round's results through the app (C3): each criterion's average in the file list,
  * the by-rate gallery, the CSV (U8) and the large view for all the jurors, over the votes
  * rated in every criterion (U5); names in the viewer's language or by their fallback text,
  * escaped, and a formula-safe CSV; only organisers and admins see all the jurors' results,
  * a juror only their own; the round form says a criteria round's "min average rate" is a sum
  * (U7).
  */
class CriteriaResultsPageSpec extends ScopedAppDbSpec {

  /** An admin's fallback name that is both markup and a spreadsheet formula; each example's criterion has it with a
    * tag (`criterion.fallback_name` is unique): `f.custom.fallbackName`.
    */
  private val hostileName = "=HYPERLINK(\"http://x\")<script>alert(1)</script>"

  private case class Fixture(round: Round, custom: Criterion, juror1: User, juror2: User, juror3: User,
      organizer: User, admin: User, jurorB: User, images: Seq[Image])

  /** Contest A's criteria round (10 stars; "Scientific value", V83's 1, and an admin's
    * criterion named [[hostileName]]) with jurors 1-3: file 0 rated 8 + 6 by juror 1, 6 + 9 by
    * juror 2 and only partly by juror 3 (2 in the first criterion: unrated, U5); file 1 5 + 5
    * by juror 1, nothing by juror 2. So file 0's averages are 7 and 7.5, file 1's 5 and 5.
    * Contest B has a juror of its own. `single`: a round of "Scientific value" only, so juror
    * 3's vote of file 0 (2) is rated: file 0's average is 16 / 3, file 1's 5.
    */
  private def fixture(single: Boolean = false): Fixture = {
    val a = TestData.insertContest("WLE", 2024, "Ukraine")
    val b = TestData.insertContest("WLM", 2024, "Poland")
    val custom = CriterionJdbc.add(hostileName + Unique.tag(), None).toOption.get
    val round =
      TestData.insertRound(Round(None, 1, Some("Criteria round"), contestId = a.getId, rates = Round.ratesById(10),
        active = true, criterionIds = if (single) Seq(1L) else Seq(1L, custom.id)))
    def user(name: String, role: String, contest: ContestJury) =
      TestData.createAccount(
        User(name, Unique.email(name.toLowerCase.replace(" ", "")), None, Set(role), contestId = contest.id))
    val Seq(juror1, juror2, juror3) = (1 to 3).map(i => user(s"Juror $i", "jury", a))
    val organizer = user("Org", "organizer", a)
    val admin = user("Admin", "admin", a)
    val jurorB = user("Juror B", "jury", b)
    // page ids per example; the titles name files 0 and 1, as the assertions read them
    val images = Unique.pageIds(2).zipWithIndex.map { case (id, n) =>
      Image(id, s"File:Image$n.jpg", None, None, 640, 480, Some(s"12-345-$n"))
    }
    TestData.insertImages(images)
    TestData.addRoundUsers(round,
      Seq(juror1, juror2, juror3).map(j => RoundUser(round.getId, j.getId, "jury", active = true)))
    TestData.insertVotes(
      for (j <- Seq(juror1, juror2, juror3); image <- images) yield Vote(image, j, round, rate = 0))
    def rate(image: Image, juror: User, rates: (Long, Int)*): Unit = {
      val vote = VoteJdbc.findBy(image.pageId, juror.getId, round.getId).get
      rates.filter(r => !single || r._1 == 1L).foreach { case (criterion, r) =>
        CriteriaRate.updateRate(vote.getId, criterion, r) must beTrue
      }
    }
    rate(images(0), juror1, 1L -> 8, custom.id -> 6)
    rate(images(0), juror2, 1L -> 6, custom.id -> 9)
    rate(images(0), juror3, 1L -> 2)
    rate(images(1), juror1, 1L -> 5, custom.id -> 5)
    Fixture(roundDao.findById(round.getId).get, custom, juror1, juror2, juror3, organizer, admin, jurorB, images)
  }

  private def get(app: Application, viewer: User, path: String, lang: String = "en"): Future[Result] =
    route(app,
      FakeRequest(GET, path)
        .withSession(Secured.UserName -> viewer.email, Secured.CurrentContestId -> viewer.contestId.fold("")(_.toString))
        .withHeaders("Accept" -> "text/html", "Accept-Language" -> lang)
        .withCSRFToken)
      .get

  private def fileList(f: Fixture, asUserId: Long) = s"/filelist/round/${f.round.getId}/user/$asUserId/page/1"
  private def byRate(f: Fixture, asUserId: Long) = s"/byrate/round/${f.round.getId}/user/$asUserId/page/1"
  private def csv(f: Fixture, asUserId: Long) = s"/query?module=csv&round=${f.round.getId}&user=$asUserId"
  private def large(f: Fixture, asUserId: Long, pageId: Long) =
    s"/large/round/${f.round.getId}/user/$asUserId/pageid/$pageId"

  /** The CSV's rows, read back as a spreadsheet would (the BOM dropped). */
  private def csvRows(result: Future[Result])(implicit mat: Materializer): Seq[Seq[String]] =
    CsvRows(contentAsString(result))

  /** The file list's table: its head, and each file's cells by title. */
  private def table(html: String): (Seq[String], Map[String, Seq[String]]) = {
    val doc = Jsoup.parse(html)
    val head = doc.select("thead th").asScala.map(_.text).toSeq
    val rows = doc.select("tbody tr").asScala.map(_.select("td").asScala.map(_.text).toSeq)
      .map(cells => cells(1) -> cells).toMap
    head -> rows
  }

  "the results of a criteria round for all its jurors [O-04]" should {

    "show each criterion's average in the file list, over the votes rated in every criterion (U5)" in {
      testDbApp { app =>
        val f = fixture()
        val result = get(app, f.organizer, fileList(f, 0))
        status(result) === OK
        val html = contentAsString(result)
        val (head, rows) = table(html)
        head.slice(2, 5) === Seq("Total rating (sum of the criteria)", "Scientific value", f.custom.fallbackName)
        // file 0: 29 over its two rated jurors of three (the round's rule, V90's default: juror
        // 3's partial vote is unrated, U5); averages of jurors 1 and 2 only
        rows("File:Image0.jpg").slice(2, 5) === Seq("14.50 (29 / 2 of 3 jurors)", "7.00", "7.50")
        rows("File:Image1.jpg").slice(3, 5) === Seq("5.00", "5.00")
        // juror columns stay the sums: 14, 15, and 0 for the partial vote
        rows("File:Image0.jpg").takeRight(3) === Seq("14", "15", "0")
        html must not(contain("<script>alert(1)"))
      }
    }

    "name the criteria in the viewer's language, an admin's by its fallback text in every language" in {
      testDbApp { app =>
        val f = fixture()
        forall(Seq("en" -> "Scientific value", "uk" -> "Науковість", "ru" -> "Научность", "fr" -> "Valeur scientifique")) {
          case (lang, name) =>
            val (head, _) = table(contentAsString(get(app, f.organizer, fileList(f, 0), lang)))
            head.slice(3, 5) === Seq(name, f.custom.fallbackName)
        }
      }
    }

    "show each criterion's average under the stars of the by-rate gallery, the stars per criterion" in {
      testDbApp { app =>
        val f = fixture()
        val result = get(app, f.admin, byRate(f, 0))
        status(result) === OK
        val html = contentAsString(result)
        val tile = Jsoup.parse(html).selectFirst(s".wlx-tile[data-page-id=${f.images.head.pageId}]")
        tile.select(".wlx-criteria-averages li").asScala.map(_.text) ===
          Seq("Scientific value: 7.00", s"${f.custom.fallbackName}: 7.50")
        // the gallery's grouped row, by the round's rule as every view (V90; was over the 3
        // assigned jurors before): 29 over the 2 who rated it, 14.50, over 2 criteria: 7.25, the
        // criteria averages' mean, rounded to 7 of the round's 10 stars; the number says so
        tile.select(".rate-stars i.wlx-star").size === 10
        tile.select(".rate-stars i.bi-star-fill").size === 7
        tile.select(".rate-stars").text() must contain("7.25 (Σ 14.50: 29 / 2 of 3 jurors)")
        html must not(contain("<script>alert(1)"))
      }
    }

    "export each criterion's average after Overall, the juror columns the sums, the names formula-safe (U8)" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val f = fixture()
        val result = get(app, f.organizer, csv(f, 0))
        status(result) === OK
        val rows = csvRows(result)
        rows.head === Seq("Rank", "File", "Overall (sum of the criteria)", "Scientific value",
          "'" + f.custom.fallbackName,
          "Juror 1", "Juror 2", "Juror 3")
        val byTitle = rows.tail.map(r => r(1) -> r).toMap
        byTitle("File:Image0.jpg").drop(2) === Seq("14.50 (29 / 2)", "7.00", "7.50", "14", "15", "0")
        byTitle("File:Image1.jpg").drop(3) === Seq("5.00", "5.00", "10", "0", "0")
      }
    }

    "show the large view's rate per criterion and each criterion's average, and each juror's rates" in {
      testDbApp { app =>
        val f = fixture()
        val result = get(app, f.organizer, large(f, 0, f.images.head.pageId))
        status(result) === OK
        val html = contentAsString(result)
        val doc = Jsoup.parse(html)
        // 29 / 2 rated jurors, over 2 criteria
        doc.getElementById("rate-number").text() === "7.25"
        doc.select(".wlx-criteria-overall-rate").text() === "(Σ 14.50: 29 / 2 of 3 jurors)"
        doc.getElementById("rate-number1").text() === "7"
        doc.getElementById("rate-number2").text() === "7.5"
        doc.select(".large-side .wlx-criterion-name").asScala.map(_.text).take(2) === Seq("Scientific value",
          f.custom.fallbackName)
        // the votes' list: each juror's rates, juror 3's partial one too
        doc.select(".large-line .wlx-criteria-rates").asScala.map(_.select("li").asScala.map(_.text).toSeq).toSet ===
          Set(Seq("Scientific value: 8", s"${f.custom.fallbackName}: 6"),
            Seq("Scientific value: 6", s"${f.custom.fallbackName}: 9"),
            Seq("Scientific value: 2", s"${f.custom.fallbackName}: –"))
        html must not(contain("<script>alert(1)"))
      }
    }

    "show the sum in a round scored by the sum (an optional-rate round's since V90)" in {
      testDbApp { app =>
        val f = fixture()
        // juror 3 rates file 1 fully, though file 0's vote stays partial
        val vote = VoteJdbc.findBy(f.images(1).pageId, f.juror3.getId, f.round.getId).get
        Seq(1L -> 4, f.custom.id -> 4).foreach { case (c, r) => CriteriaRate.updateRate(vote.getId, c, r) must beTrue }
        sql"UPDATE round SET average_rule = 'sum' WHERE id = ${f.round.getId}".update()
        val (_, rows) = table(contentAsString(get(app, f.organizer, fileList(f, 0))))
        // the sum of file 0's rates, its criteria averages still over its 2 fully rated votes
        val doc = Jsoup.parse(contentAsString(get(app, f.organizer, large(f, 0, f.images.head.pageId))))
        (rows("File:Image0.jpg").slice(2, 5) === Seq("29 (sum of 3 jurors)", "7.00", "7.50")) and
          // the large view: the stars of the rated jurors' average per criterion, the sum beside them
          (doc.select(".wlx-criteria-overall-rate").text() === "(Σ 29, sum of 3 jurors)")
      }
    }

    "average over the assigned jurors in a round of that rule, the criteria averages as before" in {
      testDbApp { app =>
        val f = fixture()
        sql"UPDATE round SET average_rule = 'assigned' WHERE id = ${f.round.getId}".update()
        val (_, rows) = table(contentAsString(get(app, f.organizer, fileList(f, 0))))
        val doc = Jsoup.parse(contentAsString(get(app, f.organizer, large(f, 0, f.images.head.pageId))))
        (rows("File:Image0.jpg").slice(2, 5) === Seq("9.67 (29 / 3 jurors)", "7.00", "7.50")) and
          (doc.select(".wlx-criteria-overall-rate").text() === "(Σ 9.67: 29 / 3 jurors)")
      }
    }
  }

  "a round of one criterion (1 to 10 since 26.11)" should {

    "show its results as a rated round's, with the criterion's name, in every view and the CSV" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val f = fixture(single = true)
        val (head, rows) = table(contentAsString(get(app, f.organizer, fileList(f, 0))))
        // a rated round's header and rate text: no "sum of the criteria"
        head.slice(2, 4) === Seq("Total rating", "Scientific value")
        rows("File:Image0.jpg").slice(2, 4) === Seq("5.33 (16 / 3 jurors)", "5.33")
        // the by-rate gallery: the criterion's stars are the file's, 5.33 of 10 drawn as 5, the
        // rate text a rated round's; the criterion named once, in the bar beside the round's name, not
        // above the list nor on a file
        val page = Jsoup.parse(contentAsString(get(app, f.admin, byRate(f, 0))))
        page.select("[data-stars-number]").size === 0
        page.select(".wlx-round-criterion").asScala.map(_.text) === Seq("Rate: Scientific value")
        page.select("nav .wlx-round-criterion").size === 1
        val tile = page.selectFirst(s".wlx-tile[data-page-id=${f.images.head.pageId}]")
        tile.select(".rate-stars i.wlx-star").size === 10
        tile.select(".rate-stars i.bi-star-fill").size === 5
        tile.select(".rate-stars").text() must contain("5.33 (16 / 3 jurors)")
        tile.text() must not(contain("Scientific value"))
        page.select(".wlx-criteria-averages").size === 0
        val csvResult = csvRows(get(app, f.organizer, csv(f, 0)))
        csvResult.head === Seq("Rank", "File", "Overall (sum of the criteria)", "Scientific value", "Juror 1", "Juror 2",
          "Juror 3")
        csvResult.tail.map(r => r(1) -> r.drop(2)).toMap === Map(
          "File:Image0.jpg" -> Seq("5.33 (16 / 3)", "5.33", "8", "6", "2"),
          "File:Image1.jpg" -> Seq("5", "5.00", "5", "0", "0"))
        val doc = Jsoup.parse(contentAsString(get(app, f.organizer, large(f, 0, f.images.head.pageId))))
        doc.getElementById("rate-number").text() === "5.33"
        doc.getElementById("rate-number1").text() === "5.33"
        doc.select(".wlx-criteria-overall-rate").text() === "(16 / 3 jurors)"
        // the overall line, then the one criterion (each juror's vote line names it too)
        doc.select(".large-side .wlx-criterion-name").asScala.map(_.text).distinct === Seq("Scientific value")
        doc.getElementById("rate-number2") must beNull
      }
    }

    "be voted by its juror as a rated round: digit keys rate the criterion, a vote goes on to the next file" in {
      testDbApp { app =>
        val f = fixture(single = true)
        val own = large(f, f.juror2.getId, f.images(1).pageId)
        val doc = Jsoup.parse(contentAsString(get(app, f.juror2, own)))
        doc.select(".large-side .wlx-criterion-name").asScala.map(_.text) === Seq("Scientific value")
        val keys = doc.getElementById("large-keys")
        forall(0 to 9)(i =>
          keys.attr(s"data-vote-key-$i") must
            (startWith("/") and contain(s"/select/$i") and contain("criteria=1")))
        keys.hasAttr("data-vote-key-del") must beFalse

        // the vote form, its field naming the page's rating, the round's (every vote names it)
        def vote(f: Fixture, juror: User, pageId: Long, rate: Int) =
          route(app,
            FakeRequest(POST, s"/large/round/${f.round.getId}/pageid/$pageId/select/$rate?criteria=1")
              .withSession(Secured.UserName -> juror.email, Secured.CurrentContestId -> f.round.contestId.toString)
              .withHeaders("Accept" -> "text/html").withFormUrlEncodedBody(
                LargeViewController.RatesField -> f.round.rates.id.toString).withCSRFToken)
            .get
        // juror 2 rates file 0 again: its rate the criterion's, the next file (1) shown
        val first = vote(f, f.juror2, f.images(0).pageId, 7)
        status(first) === SEE_OTHER
        redirectLocation(first) must beSome(contain(s"/pageid/${f.images(1).pageId}"))
        VoteJdbc.findBy(f.images(0).pageId, f.juror2.getId, f.round.getId).map(_.rate) must beSome(7)
        CriteriaRate.getRates(VoteJdbc.findBy(f.images(0).pageId, f.juror2.getId, f.round.getId).get.getId).map(
          _.rate) === Seq(7)
        // in the list of rated files, a vote of 0 takes the file out of it: said, as in a rated round
        val cleared = route(app,
          FakeRequest(POST,
            s"/large/round/${f.round.getId}/pageid/${f.images(0).pageId}/select/0?filter=rated&criteria=1")
            .withSession(Secured.UserName -> f.juror2.email, Secured.CurrentContestId -> f.round.contestId.toString)
            .withHeaders("Accept" -> "text/html").withFormUrlEncodedBody(
              LargeViewController.RatesField -> f.round.rates.id.toString).withCSRFToken)
          .get
        status(cleared) === SEE_OTHER
        flash(cleared).get(MovedVote.Key) must beSome(s"${f.images(0).pageId}:out:0")
      }
    }

    "have stars in its juror's gallery, whose vote rates the criterion (TileStars, selectWS)" in {
      testDbApp { app =>
        val f = fixture(single = true)
        val page = Jsoup.parse(contentAsString(get(app, f.juror2, byRate(f, f.juror2.getId))))
        val list = page.selectFirst("[data-stars-number]")
        list must not(beNull)
        (list.attr("data-stars-number"), list.attr("data-stars-criterion"), list.attr("data-stars-worst")) ===
          (("10", "1", "false"))
        page.select(".wlx-byrate-stars").size === 2
        page.select("nav .wlx-round-criterion").asScala.map(_.text) === Seq("Rate: Scientific value")

        // the query names the page's rating, the round's (every vote names it), as tile-votes.js sends it
        def tileVote(f: Fixture, pageId: Long, rate: Int, query: String) =
          route(app,
            FakeRequest(POST,
              s"/rate/round/${f.round.getId}/pageid/$pageId/select/$rate" +
                (if (query.isEmpty) "?" else query + "&") + s"rates=${f.round.rates.id}")
              .withSession(Secured.UserName -> f.juror2.email, Secured.CurrentContestId -> f.round.contestId.toString)
              .withHeaders("X-Requested-With" -> "XMLHttpRequest").withCSRFToken)
            .get
        def stored(pageId: Long) = {
          val vote = VoteJdbc.findBy(pageId, f.juror2.getId, f.round.getId).get
          (vote.rate, CriteriaRate.getRates(vote.getId).map(_.rate))
        }
        // file 1, unrated: rated 8, the vote's rate the criterion's
        status(tileVote(f, f.images(1).pageId, 8, "?criteria=1")) === OK
        stored(f.images(1).pageId) === ((8, Seq(8)))
        // a file's own rate (no criterion) is refused in a criteria round, as is a criterion it hasn't
        status(tileVote(f, f.images(1).pageId, 3, "")) === BAD_REQUEST
        status(tileVote(f, f.images(1).pageId, 3, s"?criteria=${f.custom.id}")) === NOT_FOUND
        // a rate the round doesn't take
        status(tileVote(f, f.images(1).pageId, 11, "?criteria=1")) === BAD_REQUEST
        stored(f.images(1).pageId) === ((8, Seq(8)))
        // cleared: rate 0, the criterion's 0
        status(tileVote(f, f.images(1).pageId, 0, "?criteria=1")) === OK
        stored(f.images(1).pageId) === ((0, Seq(0)))

        // a file assigned only to another juror (juror 1): a 404, their vote unchanged
        val other = Image(Unique.pageIds(1).head, "File:Image2.jpg", None, None, 640, 480, Some("12-345-2"))
        TestData.insertImages(Seq(other))
        val otherVote = TestData.insertVote(other.pageId, 0, f.juror1.getId, f.round.getId)
        status(tileVote(f, other.pageId, 5, "?criteria=1")) === NOT_FOUND
        VoteJdbc.findBy(other.pageId, f.juror2.getId, f.round.getId) must beNone
        VoteJdbc.findBy(other.pageId, f.juror1.getId, f.round.getId).map(_.rate) must beSome(0)
        CriteriaRate.getRates(otherVote.getId) must beEmpty

        // juror 2 stopped on the round: as a closed round (409), nothing written
        TestData.setRoundUserActive(f.round.getId, f.juror2.getId, active = false)
        status(tileVote(f, f.images(1).pageId, 6, "?criteria=1")) === CONFLICT
        stored(f.images(1).pageId) === ((0, Seq(0)))
      }
    }

    "show no stars to an organizer or admin, in a juror's gallery or all the jurors'" in {
      testDbApp { app =>
        val f = fixture(single = true)
        forall(Seq(f.organizer -> byRate(f, f.juror2.getId), f.admin -> byRate(f, f.juror2.getId),
          f.organizer -> byRate(f, 0), f.admin -> byRate(f, 0))) { case (viewer, path) =>
          val page = Jsoup.parse(contentAsString(get(app, viewer, path)))
          (path, page.select("[data-stars-number]").size, page.select(".wlx-byrate-stars").size) === ((path, 0, 0))
        }
      }
    }

    "while a round of two criteria has no stars in its juror's gallery" in {
      testDbApp { app =>
        val f = fixture()
        val page = Jsoup.parse(contentAsString(get(app, f.juror2, byRate(f, f.juror2.getId))))
        (page.select("[data-stars-number]").size, page.select(".wlx-byrate-stars").size,
          page.select(".wlx-round-criterion").size) === ((0, 0, 0))
      }
    }

    "while a round of two criteria keeps the file after a criterion's vote, and has no digit keys" in {
      testDbApp { app =>
        val f = fixture()
        val doc = Jsoup.parse(contentAsString(get(app, f.juror2, large(f, f.juror2.getId, f.images(1).pageId))))
        doc.getElementById("large-keys").attributes.asScala.map(_.getKey).filter(
          _.startsWith("data-vote-key")) must beEmpty
        val result = route(app,
          FakeRequest(POST, s"/large/round/${f.round.getId}/pageid/${f.images(1).pageId}/select/4?criteria=1")
            .withSession(Secured.UserName -> f.juror2.email, Secured.CurrentContestId -> f.round.contestId.toString)
            .withHeaders("Accept" -> "text/html").withFormUrlEncodedBody(
              LargeViewController.RatesField -> f.round.rates.id.toString).withCSRFToken)
          .get
        status(result) === SEE_OTHER
        redirectLocation(result) must beSome(contain(s"/pageid/${f.images(1).pageId}"))
      }
    }
  }

  "a juror of a criteria round with the legacy juryOrgView flag set [J-27]" should {

    "be refused all the jurors' averages and the others' rates, and see their own, as in any round" in {
      testDbApp { app =>
        val f = fixture()
        LegacyJuryOrgView.set(f.round.getId)
        status(get(app, f.juror1, fileList(f, 0))) === FORBIDDEN
        status(get(app, f.juror1, large(f, 0, f.images.head.pageId))) === FORBIDDEN
        status(get(app, f.juror1, large(f, f.juror2.getId, f.images.head.pageId))) === FORBIDDEN
        val doc = Jsoup.parse(contentAsString(get(app, f.juror2, large(f, f.juror2.getId, f.images.head.pageId))))
        doc.select(".wlx-criteria-overall").size === 0
        doc.getElementById("rate-number1").text() === "6"
        doc.select(".large-line li").size === 0
      }
    }
  }

  "a juror of a criteria round [J-23]" should {

    "see only their own rates as the averages of their file list and CSV" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val f = fixture()
        val (head, rows) = table(contentAsString(get(app, f.juror1, fileList(f, f.juror1.getId))))
        head.slice(3, 5) === Seq("Scientific value", f.custom.fallbackName)
        rows("File:Image0.jpg").slice(3, 5) === Seq("8.00", "6.00")
        val csvResult = csvRows(get(app, f.juror1, csv(f, f.juror1.getId)))
        csvResult.head === Seq("Rank", "File", "Overall (sum of the criteria)", "Scientific value",
          "'" + f.custom.fallbackName,
          "Juror 1")
        csvResult.tail.map(r => r(1) -> r.drop(3)).toMap === Map(
          "File:Image0.jpg" -> Seq("8.00", "6.00", "14"),
          "File:Image1.jpg" -> Seq("5.00", "5.00", "10"))
        // juror 3's own partly rated vote has no averages
        val (_, partial) = table(contentAsString(get(app, f.juror3, fileList(f, f.juror3.getId))))
        partial("File:Image0.jpg").slice(3, 5) === Seq("", "")
      }
    }

    "see their own rates in the large view, not the others' or the averages" in {
      testDbApp { app =>
        val f = fixture()
        val html = contentAsString(get(app, f.juror2, large(f, f.juror2.getId, f.images.head.pageId)))
        val doc = Jsoup.parse(html)
        doc.select(".wlx-criteria-overall").size === 0
        doc.getElementById("rate-number1").text() === "6"
        doc.getElementById("rate-number2").text() === "9"
        doc.select(".large-line li").size === 0
      }
    }

    "be refused all the jurors' results and another juror's, as is a juror of another contest" in {
      testDbApp { app =>
        val f = fixture()
        val page = f.images.head.pageId
        forall(Seq(
          f.juror1 -> 0L, f.juror1 -> f.juror2.getId, f.jurorB -> 0L, f.jurorB -> f.juror1.getId
        )) { case (viewer, asUserId) =>
          forall(Seq(fileList(f, asUserId), byRate(f, asUserId), csv(f, asUserId), large(f, asUserId, page))) { path =>
            val result = get(app, viewer, path)
            (path, status(result)) === (path, FORBIDDEN)
            contentAsString(result) must not(contain("7.50"))
          }
        }
      }
    }

    "be sent to the login page signed out" in {
      testDbApp { app =>
        val f = fixture()
        forall(Seq(fileList(f, 0), csv(f, 0), large(f, 0, f.images.head.pageId))) { path =>
          val result = route(app, FakeRequest(GET, path).withHeaders("Accept" -> "text/html")).get
          status(result) === SEE_OTHER
          redirectLocation(result) must beSome(startWith("/auth"))
        }
      }
    }
  }

  "the round form [A-01]" should {

    "say that a criteria round's score threshold is a sum (U7), and not without one" in {
      testDbApp { app =>
        val f = fixture()
        val contestId = f.round.contestId
        // the threshold is the cut control's (one control, decided 2026-11-26): its help, once the cut list
        // loaded it from the criteria round (in place, by script)
        def keepHelp(): String = Jsoup.parse(contentAsString(route(app,
          FakeRequest(POST, "/admin/rounds/cut-list")
            .withSession(Secured.UserName -> f.admin.email, Secured.CurrentContestId -> contestId.toString)
            .withHeaders("Accept" -> "text/html", "X-Requested-With" -> "XMLHttpRequest")
            .withFormUrlEncodedBody("number" -> "0", "name" -> "Next", "contest" -> contestId.toString,
              "roles" -> "jury",
              "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all",
              "previousRound[0]" -> f.round.getId.toString)
            .withCSRFToken)
          .get))
          .select("#cutKeep_help").text
        val withCriteria = keepHelp()

        sql"DELETE FROM round_criterion WHERE round_id = ${f.round.getId}".update()
        sql"UPDATE round SET has_criteria = 0 WHERE id = ${f.round.getId}".update()
        (withCriteria must contain("a sum of the criteria rates, averaged over the jurors")) and
          (keepHelp() must not(contain("a sum of the criteria rates")))
      }
    }
  }
}
