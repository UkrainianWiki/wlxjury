package controllers
package round.edit.settings

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.select.Elements
import play.api.Application
import play.api.libs.json.{JsBoolean, JsNumber, Json}
import play.api.libs.json.{JsNull, JsObject, JsString, JsValue}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc.DB
import testkit.TestData
import testkit.TestData.member
import testkit.{RoundFormSource, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.Image

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The round form's saves in the round's settings log (RoundChanges, V114): an edit writes one
  * `round_changed` entry with who and, of the settings it changed, the old and new values as
  * persisted, and none when it changes nothing; a refused edit saves nothing and logs nothing; a new
  * round writes `round_created` with its settings. The round's statistics show the entries to those
  * who see its organiser view (admin, organizer) and to an admin who judges the open round (2026-12-10), not to an
  * organizer who judges it; the contest's
  * change log to root only, as before.
  */
class RoundChangesSpec extends ScopedAppDbSpec {

  /** What [[setUp]] made: the round, its contest (the database's id) and its accounts, each named by its email. */
  private final case class Fixture(round: Round, contestId: Long, juror: User, adminJ: User, organizer: User,
      admin: User)

  /** A rated round R, open, voted by its juror and by an admin who judges it (`adminj`); another contest. */
  private def setUp(): Fixture = {
    val Seq(contest, _) = newContests(2)
    val contestId = contest.getId
    val Seq(page) = Unique.pageIds(1)
    TestData.insertImages(Seq(Image(page, s"File:Image$page.jpg", None, None, 640, 480, Some(s"12-345-$page"))))
    val juror = member(Unique.email("juror"), "jury", contestId)
    val adminJ = member(Unique.email("adminj"), "admin", contestId)
    val organizer = member(Unique.email("organizer"), "organizer", contestId)
    val admin = member(Unique.email("admin"), "admin", contestId)
    val round = TestData.insertRound(Round(None, 1, Some("R"), contestId, rates = Round.ratesById(5), active = true))
    TestData.addRoundUsers(round, Seq(juror, adminJ).map(j => RoundUser(round.getId, j.getId, "jury", active = true)))
    TestData.insertVote(page, 0, juror.getId, round.getId)
    TestData.insertVote(page, 0, adminJ.getId, round.getId)
    Fixture(round, contestId, juror, adminJ, organizer, admin)
  }

  /** The edit form as the page posts it, without the score and worst mark fields unless given. */
  private def form(round: Round, name: String, extra: Seq[(String, String)] = Nil) =
    Seq("id" -> round.getId.toString, "number" -> round.number.toString, "name" -> name,
      "contest" -> round.contestId.toString, "roles" -> "jury", "distributeAfter" -> "true", "distribution" -> "0",
      "rates" -> round.rates.id.toString, "minMpx" -> "", "minSize" -> "", "mediaType" -> "all") ++
      User.findRoundJurors(round.getId).zipWithIndex.map { case (u, i) => s"jurors[$i]" -> u.getId.toString } ++ extra

  private def save(app: Application, email: String, body: Seq[(String, String)])(implicit f: Fixture): Future[Result] =
    route(app,
      FakeRequest(POST, "/admin/rounds/save")
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> f.contestId.toString)
        .withFormUrlEncodedBody(RoundFormSource.withSource(body): _*)
        .withCSRFToken)
      .get

  /** The Rating section's save of a round given out ("Jurors and voting", part 3 of
    * docs/plans/2026-12-04-jurors-and-voting.md): its rating as stored, and `extra`.
    */
  private def saveRating(app: Application, email: String, round: Round, extra: Seq[(String, String)])(
      implicit f: Fixture): Future[Result] =
    route(app,
      FakeRequest(POST, s"/admin/rounds/${round.getId}/jurors/rating")
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> f.contestId.toString)
        .withFormUrlEncodedBody((RatingChoice.fields(round.rates.id).toSeq ++ extra): _*)
        .withCSRFToken)
      .get

  /** A page as `email` sees it; in `lang` when given (the browser's Accept-Language), else as the other examples ask. */
  private def page(app: Application, email: String, path: String, lang: Option[String] = None)(
      implicit f: Fixture): Future[Result] =
    route(app,
      lang.foldLeft(FakeRequest(GET, path)
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> f.contestId.toString))(
        (r, l) => r.withHeaders(ACCEPT_LANGUAGE -> l))
        .withCSRFToken)
      .get

  private def entries(roundId: Long)(implicit f: Fixture): Seq[ContestChange] =
    ContestChangeJdbc.findByRound(f.contestId, roundId, 50)
      .filter(c => ContestChangeJdbc.RoundSettingKinds.contains(c.kind)).reverse

  private def changed(c: ContestChange): Map[String, (JsValue, JsValue)] =
    (c.detail \ "changed").as[JsObject].fields.map { case (f, v) => f -> ((v \ "from").get, (v \ "to").get) }.toMap

  private def adminId(implicit f: Fixture) = f.admin.getId

  "the round form's edit" should {

    "log what it changed, from and to, with who and the path; nothing when it changes nothing; its rating's on Jurors and voting" in {
      testDbApp { app =>
        implicit val f: Fixture = setUp()
        val round = f.round
        val first = status(save(app, f.admin.email, form(round, "R2")))
        val same = status(save(app, f.admin.email, form(round, "R2")))
        // a given-out round's score rule: saved in its Rating section (part 3), its own entry and path
        val rule = status(saveRating(app, f.admin.email, round, Seq("averageRule" -> "sum")))
        val ruleAgain = status(saveRating(app, f.admin.email, round, Seq("averageRule" -> "sum")))
        val logged = entries(round.getId)
        (first === SEE_OTHER) and (same === SEE_OTHER) and (rule === SEE_OTHER) and (ruleAgain === SEE_OTHER) and
          (logged.size === 2) and
          (logged.head.kind === ContestChangeJdbc.RoundChanged) and (logged.head.actorId === adminId) and
          ((logged.head.detail \ "round").as[Long] === round.getId) and ((logged.head.detail \ "number").as[
            Long] === 1L) and
          ((logged.head.detail \ "path").as[String] === "edit") and
          (changed(logged.head) === Map("name" -> (JsString("R"), JsString("R2")))) and
          ((logged(1).detail \ "path").as[String] === RoundChanges.Path.Rating) and (logged(1).actorId === adminId) and
          (changed(logged(1)) === Map("averageRule" -> (JsString("rated"), JsString("sum")))) and
          // never an email in the entry
          (logged.map(_.detail.toString).mkString must not(contain("@example.com")))
      }
    }

    "log its conflicts flag in its entry, and a given-out round's criteria in its Rating section's" in {
      testDbApp { app =>
        implicit val f: Fixture = setUp()
        val fresh = TestData.insertRound(Round(None, 2, Some("S"), f.contestId, rates = Round.ratesById(10)))
        val criteria = CriterionJdbc.all().take(2)
        val result = save(app, f.admin.email, form(fresh, "S", Seq("excludeCoi" -> "true")))
        // the request done first: then its entry
        val code = status(result)
        val rating = status(saveRating(app, f.admin.email, fresh,
          Seq("criteriaShown" -> "true") ++
            criteria.zipWithIndex.map { case (c, i) => s"criteria[$i]" -> c.id.toString }))
        val logged = entries(fresh.getId)
        (code === SEE_OTHER) and (rating === SEE_OTHER) and (logged.size === 2) and
          (changed(logged.head) === Map(
            "excludeCoi" -> (JsBoolean(false), JsBoolean(true)))) and
          (changed(logged(1)) === Map("criteria" -> (JsNull, Json.toJson(criteria.map(_.fallbackName)))))
      }
    }

    "save nothing and log nothing when its criteria change is refused (a started round)" in {
      testDbApp { app =>
        implicit val f: Fixture = setUp()
        val round = f.round
        val criteria = CriterionJdbc.all().take(2)
        val result = saveRating(app, f.admin.email, round,
          Seq("criteriaShown" -> "true", "averageRule" -> "sum") ++
            criteria.zipWithIndex.map { case (c, i) => s"criteria[$i]" -> c.id.toString })
        (status(result) === CONFLICT) and (Round.findById(round.getId).map(_.averageRule.param) === Some("rated")) and
          (RoundCriterion.idsOf(round.getId) must beEmpty) and (entries(round.getId) must beEmpty)
      }
    }
  }

  "the round form's new round" should {

    "log its settings, from none, without its lifecycle" in {
      testDbApp { app =>
        implicit val f: Fixture = setUp()
        val round = f.round
        val juror = f.juror
        val body = Seq("number" -> "2", "name" -> "Next", "contest" -> f.contestId.toString, "roles" -> "jury",
          "distributeAfter" -> "true", "distribution" -> "0", "rates" -> "5", "minMpx" -> "2", "minSize" -> "",
          "mediaType" -> "all", "jurors[0]" -> juror.getId.toString, "previousRound[0]" -> round.getId.toString)
        val code = status(save(app, f.admin.email, body))
        val created = Round.findByContest(f.contestId).find(_.name.contains("Next"))
        val logged = created.toSeq.flatMap(r => entries(r.getId))
        val values = logged.headOption.map(changed).getOrElse(Map.empty)
        (code === SEE_OTHER) and (logged.map(_.kind) === Seq(ContestChangeJdbc.RoundCreated)) and
          ((logged.head.detail \ "path").as[String] === "create") and (logged.head.actorId === adminId) and
          (values.get("name") === Some(JsNull -> JsString("Next"))) and
          (values.get("rates") === Some(JsNull -> JsString("1-5 rating"))) and
          (values.get("minMpx") === Some(JsNull -> JsNumber(2))) and
          (values.get("previous") === Some(JsNull -> Json.arr(round.getId))) and
          (values.keySet must not(contain(beEqualTo("active")))) and (values.keySet must not(
            contain(beEqualTo("status")))) and
          (values.keySet must not(contain(beEqualTo("excludeCoi"))))
      }
    }
  }

  "a round's settings entries" should {

    "show on its statistics to an admin, an organizer and an admin who judges the open round (the maintainer, 2026-12-10), not to an organizer who judges it" in {
      testDbApp { app =>
        implicit val f: Fixture = setUp()
        val round = f.round
        val orgJ = member(Unique.email("orgj"), "organizer", f.contestId)
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, orgJ.getId, "jury", active = true)))
        status(save(app, f.admin.email, form(round, "R2"))) === SEE_OTHER
        def lines(email: String) = Jsoup.parse(contentAsString(page(app, email, s"/roundstat/${round.getId}")))
          .select("#round-setting-changes li.round-setting-change")
        val admin = lines(f.admin.email)
        (admin.eachText().asScala.map(_.replaceFirst("^.* UTC — ", "")) ===
          Seq(s"Round “R2” changed by ${f.admin.email}: Name: R → R2")) and
          (admin.eachAttr("data-path").asScala === Seq("edit")) and
          (lines(f.organizer.email).size === 1) and
          // an admin who judges the open round administers it: the entries (was none); an organizer who judges it: none
          (lines(f.adminJ.email).eachText() === admin.eachText()) and (lines(orgJ.email).size === 0)
      }
    }

    "show a source edit's and its Abandon's reason as plain text, not another entry's comment; not to an organizer " +
      "who judges the open round, to an admin who does (2026-12-10) [A-37]" in {
        testDbApp { app =>
          implicit val f: Fixture = setUp()
          val round = f.round
          val orgJ = member(Unique.email("orgj"), "organizer", f.contestId)
          TestData.addRoundUsers(round, Seq(RoundUser(round.getId, orgJ.getId, "jury", active = true)))
          val admin = f.admin
          def entry(path: String, comment: String) = DB.localTx { implicit s =>
            ContestChangeJdbc.create(Some(f.contestId), None, admin.getId, ContestChangeJdbc.RoundFiltersReapplied,
              detail = Json.obj("round" -> round.getId, "number" -> 1, "path" -> path),
              comment = Some(comment))
          }
          entry(RoundChanges.Path.Reapply, "Not shown")
          entry(RoundChanges.Path.SourceEdit, "<b>Only</b> 1 Mpx")
          entry(RoundChanges.Path.SourceEditAbandoned, "Settings changed by hand")
          def doc(email: String) = Jsoup.parse(contentAsString(page(app, email, s"/roundstat/${round.getId}")))
          val reasons =
            doc(f.admin.email).select("#round-setting-changes .round-change-reason").eachText().asScala
          val html = contentAsString(page(app, f.organizer.email, s"/roundstat/${round.getId}"))
          (reasons.toSeq must containTheSameElementsAs(
            Seq("Reason: Settings changed by hand", "Reason: <b>Only</b> 1 Mpx"))) and
            (html must contain("&lt;b&gt;Only&lt;/b&gt; 1 Mpx")) and (html must not(contain("Not shown"))) and
            (doc(orgJ.email).select(".round-change-reason").size === 0) and
            (doc(f.adminJ.email).select(".round-change-reason").size === 2)
        }
      }

    "show an apply that ended out of date by its own line, with its reason (R4, F20)" in {
      testDbApp { app =>
        implicit val f: Fixture = setUp()
        val round = f.round
        val admin = f.admin
        DB.localTx { implicit s =>
          ContestChangeJdbc.create(Some(f.contestId), None, admin.getId, ContestChangeJdbc.RoundFiltersReapplied,
            detail = Json.obj("round" -> round.getId, "number" -> 1,
              "path" -> RoundChanges.Path.SourceEditOutOfDate, "outOfDate" -> Seq("round.source.preview.stale.votes")),
            comment = Some("Late"))
        }
        val line = Jsoup.parse(contentAsString(page(app, f.admin.email, s"/roundstat/${round.getId}")))
          .select("#round-setting-changes li.round-setting-change").first
        (line.attr("data-path") === RoundChanges.Path.SourceEditOutOfDate) and
          (line.text must contain(s"Round “R”: a change of files by ${f.admin.email} was not applied")) and
          (line.text must not(contain("filters re-applied"))) and (line.select(
            ".round-change-reason").text === "Reason: Late")
      }
    }

    "name the accounts a jury's change holds as the viewers may see them, an admin and an organizer as the account " +
      "who acted is: by name, an account with none by its wiki account, an unknown one by its id; in root's change " +
      "log too; in the page's language, the round's and the actor's names as text" in {
        testDbApp { app =>
          implicit val f: Fixture = setUp()
          val round = f.round
          // the round's and the actor's names with markup: the statistics' head and the change log's actor column
          // show them as text
          TestData.updateRound(round.getId, round.copy(name = Some("<b>x</b>")))
          val actor =
            TestData.createAccount(User("<b>Ann</b>", Unique.email("actor"), None, Set("admin"), None, Some(f.contestId)))
          val jane =
            TestData.createAccount(User("Jane Juror", Unique.email("jane"), None, Set("jury"), None, Some(f.contestId)))
          val wikiJuror = Unique.wikiName("WikiJuror")
          val wiki = TestData.createAccount(
            User("", Unique.email("wiki"), None, Set("jury"), None, Some(f.contestId), wikiAccount = Some(wikiJuror)))
          def entry(jury: JsObject) = DB.localTx { implicit s =>
            ContestChangeJdbc.create(Some(f.contestId), None, actor.getId, ContestChangeJdbc.RoundChanged,
              detail = Json.obj("round" -> round.getId, "number" -> 1,
                "path" -> RoundChanges.Path.JurorAdd, "changed" -> Json.obj(), "jury" -> jury))
          }
          import play.api.libs.json.Json.obj
          entry(obj("juror" -> wiki.getId, "donors" -> Seq(jane.getId)))
          // 999999: an account id the database never assigns (generated ids start at 1,000,000, testing practices §2.1a)
          entry(obj("juror" -> 999999))
          def stat(email: String, lang: Option[String] = None) =
            Jsoup.parse(contentAsString(page(app, email, s"/roundstat/${round.getId}", lang))).select(
              "#round-setting-changes")
          def lines(changes: Elements) = changes.select("li.round-setting-change").eachText().asScala
            .map(_.replaceFirst("^.* UTC — ", "")).toSeq.reverse
          val expected = Seq(s"Round “<b>x</b>”: juror added by <b>Ann</b>: $wikiJuror; Files taken from: Jane Juror",
            "Round “<b>x</b>”: juror added by <b>Ann</b>: #999999")
          val root = TestData.createAccount(User("Root", Unique.email("root"), None, Set(User.ROOT_ROLE), isRoot = true))
          def changeLog(lang: Option[String] = None) =
            Jsoup.parse(contentAsString(page(app, root.email, s"/admin/contests/${f.contestId}/series", lang)))
              .select("tr.contest-change[data-kind=round_changed]")
          def log(rows: Elements) = rows.asScala.map(row =>
            (row.select("td").get(1).text, row.select("td").get(3).text, row.select("td").last.text)).toSeq.reverse
          val (admin, ukStat, rows, ukRows) = (stat(f.admin.email), stat(f.admin.email, Some("uk")),
            changeLog(), changeLog(Some("uk")))
          (lines(admin) === expected) and (lines(stat(f.organizer.email)) === expected) and
            (log(rows) === Seq(("Round juror added", "<b>Ann</b>", s"Round 1: $wikiJuror; Files taken from: Jane Juror"),
              ("Round juror added", "<b>Ann</b>", "Round 1: #999999"))) and
            // in Ukrainian: the line and the log's row, the items too
            (lines(ukStat).headOption must beSome(
              s"Раунд «<b>x</b>»: члена журі додано (<b>Ann</b>): $wikiJuror; Файли взято в: Jane Juror")) and
            (log(ukRows).headOption must beSome(
              ("Додано члена журі раунду", "<b>Ann</b>", s"Раунд 1: $wikiJuror; Файли взято в: Jane Juror"))) and
            // the names as text: no element of them
            (admin.select("b").size === 0) and (ukStat.select("b").size === 0) and (rows.select("b").size === 0)
        }
      }

    "log a juror's Pause and Resume in the round's jurors table (the page's POST), by the admin with the juror's id" in {
      testDbApp { app =>
        implicit val f: Fixture = setUp()
        val round = f.round
        val admin = f.admin
        val juror = f.juror
        // another round of the contest, the juror paused there too: its entry is that round's, not this one's
        val other =
          TestData.insertRound(Round(None, 2, Some("S"), f.contestId, rates = Round.ratesById(5), active = true))
        TestData.addRoundUsers(other, Seq(RoundUser(other.getId, juror.getId, "jury", active = true)))
        def set(active: Boolean, in: Round = round) = route(app,
          FakeRequest(POST, "/round/setrounduser")
            .withSession(Secured.UserName -> f.admin.email, Secured.CurrentContestId -> f.contestId.toString)
            .withFormUrlEncodedBody("currentId" -> juror.getId.toString, "parentId" -> in.getId.toString,
              "setActive" -> active.toString)
            .withCSRFToken)
          .get
        val codes =
          Seq(status(set(active = false)), status(set(active = false, in = other)), status(set(active = true)))
        val logged = entries(round.getId)
        (codes === Seq(SEE_OTHER, SEE_OTHER, SEE_OTHER)) and
          (entries(other.getId).map(e => (e.detail \ "path").as[String]) === Seq(RoundChanges.Path.JurorPause)) and
          (logged.map(e => ((e.detail \ "path").as[String], e.actorId, (e.detail \ "jury" \ "juror").as[Long])) === Seq(
            (RoundChanges.Path.JurorPause, admin.getId, juror.getId),
            (RoundChanges.Path.JurorResume, admin.getId, juror.getId)))
      }
    }

    "keep a juror's entry on its statistics however many settings entries follow it (a limit each)" in {
      testDbApp { app =>
        implicit val f: Fixture = setUp()
        val round = f.round
        val admin = f.admin
        DB.localTx { implicit s =>
          ContestChangeJdbc.create(Some(f.contestId), None, admin.getId, ContestChangeJdbc.RoundJurorStopped,
            detail = Json.obj("round" -> round.getId, "number" -> 1))
          (1 to 25).foreach(i =>
            ContestChangeJdbc.create(Some(f.contestId), None, admin.getId, ContestChangeJdbc.RoundChanged,
              detail = Json.obj("round" -> round.getId, "number" -> 1, "path" -> "edit",
                "changed" -> Json.obj(
                  "name" -> Json.obj("from" -> s"N$i", "to" -> s"N${i + 1}")))))
        }
        val doc = Jsoup.parse(contentAsString(page(app, f.admin.email, s"/roundstat/${round.getId}")))
        (doc.select("#round-juror-changes li.round-juror-change").size === 1) and
          (doc.select("#round-setting-changes li.round-setting-change").size === RoundController.JurorChangesShown)
      }
    }

    "show in the contest's change log to root, which stays root's only" in {
      testDbApp { app =>
        implicit val f: Fixture = setUp()
        val round = f.round
        val root = TestData.createAccount(User("Root", Unique.email("root"), None, Set(User.ROOT_ROLE), isRoot = true))
        status(save(app, f.admin.email, form(round, "R2"))) === SEE_OTHER
        val doc = Jsoup.parse(contentAsString(page(app, root.email, s"/admin/contests/${f.contestId}/series")))
        val row = doc.select("tr.contest-change[data-kind=round_changed]")
        (row.size === 1) and (row.select("td").last.text === "Round 1: Name: R → R2") and
          (row.select("td").get(1).text === "Round settings changed") and
          (status(page(app, f.admin.email, s"/admin/contests/${f.contestId}/series")) === FORBIDDEN)
      }
    }
  }
}
