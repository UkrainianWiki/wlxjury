package controllers
package round.edit.settings

import db.scalikejdbc._
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import play.api.Application
import play.api.libs.json.{JsNull, JsObject, JsString, JsValue}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.TestData
import testkit.TestData.member
import testkit.{AppDbSpec, RoundFormSource}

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
class RoundChangesSpec extends AppDbSpec {

  private val contestId = 10L

  /** A rated round R, open, voted by its juror and by an admin who judges it (`adminj`). */
  private def setUp(): Round = {
    createContests(contestId, 20)
    TestData.insertImages(Seq(Image(1, "File:Image1.jpg", None, None, 640, 480, Some("12-345-1"))))
    val juror = member("juror@example.com", "jury", contestId)
    val adminJ = member("adminj@example.com", "admin", contestId)
    member("organizer@example.com", "organizer", contestId)
    member("admin@example.com", "admin", contestId)
    val round = TestData.insertRound(Round(None, 1, Some("R"), contestId, rates = Round.ratesById(5), active = true))
    TestData.addRoundUsers(round, Seq(juror, adminJ).map(j => RoundUser(round.getId, j.getId, "jury", active = true)))
    TestData.insertVote(1, 0, juror.getId, round.getId)
    TestData.insertVote(1, 0, adminJ.getId, round.getId)
    round
  }

  /** The edit form as the page posts it, without the score and worst mark fields unless given. */
  private def form(round: Round, name: String, extra: Seq[(String, String)] = Nil) =
    Seq("id" -> round.getId.toString, "number" -> round.number.toString, "name" -> name,
      "contest" -> round.contestId.toString, "roles" -> "jury", "distributeAfter" -> "true", "distribution" -> "0",
      "rates" -> round.rates.id.toString, "minMpx" -> "", "minSize" -> "", "mediaType" -> "all") ++
      User.findRoundJurors(round.getId).zipWithIndex.map { case (u, i) => s"jurors[$i]" -> u.getId.toString } ++ extra

  private def save(app: Application, email: String, body: Seq[(String, String)]): Future[Result] =
    route(app,
      FakeRequest(POST, "/admin/rounds/save")
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contestId.toString)
        .withFormUrlEncodedBody(RoundFormSource.withSource(body): _*)
        .withCSRFToken)
      .get

  /** The Rating section's save of a round given out ("Jurors and voting", part 3 of
    * docs/plans/2026-12-04-jurors-and-voting.md): its rating as stored, and `extra`.
    */
  private def saveRating(app: Application, email: String, round: Round, extra: Seq[(String, String)]): Future[Result] =
    route(app,
      FakeRequest(POST, s"/admin/rounds/${round.getId}/jurors/rating")
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contestId.toString)
        .withFormUrlEncodedBody((RatingChoice.fields(round.rates.id).toSeq ++ extra): _*)
        .withCSRFToken)
      .get

  /** A page as `email` sees it; in `lang` when given (the browser's Accept-Language), else as the other examples ask. */
  private def page(app: Application, email: String, path: String, lang: Option[String] = None): Future[Result] =
    route(app,
      lang.foldLeft(FakeRequest(GET, path)
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contestId.toString))(
        (r, l) => r.withHeaders(ACCEPT_LANGUAGE -> l))
        .withCSRFToken)
      .get

  private def entries(roundId: Long): Seq[ContestChange] =
    ContestChangeJdbc.findByRound(contestId, roundId, 50)
      .filter(c => ContestChangeJdbc.RoundSettingKinds.contains(c.kind)).reverse

  private def changed(c: ContestChange): Map[String, (JsValue, JsValue)] =
    (c.detail \ "changed").as[JsObject].fields.map { case (f, v) => f -> ((v \ "from").get, (v \ "to").get) }.toMap

  private def adminId = User.findByEmail("admin@example.com").head.getId

  "the round form's edit" should {

    "log what it changed, from and to, with who and the path; nothing when it changes nothing; its rating's on Jurors and voting" in {
      testDbApp { app =>
        val round = setUp()
        val first = status(save(app, "admin@example.com", form(round, "R2")))
        val same = status(save(app, "admin@example.com", form(round, "R2")))
        // a given-out round's score rule: saved in its Rating section (part 3), its own entry and path
        val rule = status(saveRating(app, "admin@example.com", round, Seq("averageRule" -> "sum")))
        val ruleAgain = status(saveRating(app, "admin@example.com", round, Seq("averageRule" -> "sum")))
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
        setUp()
        val fresh = TestData.insertRound(Round(None, 2, Some("S"), contestId, rates = Round.ratesById(10)))
        val criteria = CriterionJdbc.all().take(2)
        val result = save(app, "admin@example.com", form(fresh, "S", Seq("excludeCoi" -> "true")))
        // the request done first: then its entry
        val code = status(result)
        val rating = status(saveRating(app, "admin@example.com", fresh,
          Seq("criteriaShown" -> "true") ++
            criteria.zipWithIndex.map { case (c, i) => s"criteria[$i]" -> c.id.toString }))
        val logged = entries(fresh.getId)
        (code === SEE_OTHER) and (rating === SEE_OTHER) and (logged.size === 2) and
          (changed(logged.head) === Map(
            "excludeCoi" -> (play.api.libs.json.JsBoolean(false), play.api.libs.json.JsBoolean(true)))) and
          (changed(logged(1)) === Map("criteria" -> (JsNull, play.api.libs.json.Json.toJson(criteria.map(_.fallbackName)))))
      }
    }

    "save nothing and log nothing when its criteria change is refused (a started round)" in {
      testDbApp { app =>
        val round = setUp()
        val criteria = CriterionJdbc.all().take(2)
        val result = saveRating(app, "admin@example.com", round,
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
        val round = setUp()
        val juror = User.findByEmail("juror@example.com").head
        val body = Seq("number" -> "2", "name" -> "Next", "contest" -> contestId.toString, "roles" -> "jury",
          "distributeAfter" -> "true", "distribution" -> "0", "rates" -> "5", "minMpx" -> "2", "minSize" -> "",
          "mediaType" -> "all", "jurors[0]" -> juror.getId.toString, "previousRound[0]" -> round.getId.toString)
        val code = status(save(app, "admin@example.com", body))
        val created = Round.findByContest(contestId).find(_.name.contains("Next"))
        val logged = created.toSeq.flatMap(r => entries(r.getId))
        val values = logged.headOption.map(changed).getOrElse(Map.empty)
        (code === SEE_OTHER) and (logged.map(_.kind) === Seq(ContestChangeJdbc.RoundCreated)) and
          ((logged.head.detail \ "path").as[String] === "create") and (logged.head.actorId === adminId) and
          (values.get("name") === Some(JsNull -> JsString("Next"))) and
          (values.get("rates") === Some(JsNull -> JsString("1-5 rating"))) and
          (values.get("minMpx") === Some(JsNull -> play.api.libs.json.JsNumber(2))) and
          (values.get("previous") === Some(JsNull -> play.api.libs.json.Json.arr(round.getId))) and
          (values.keySet must not(contain("active"))) and (values.keySet must not(contain("status"))) and
          (values.keySet must not(contain("excludeCoi")))
      }
    }
  }

  "a round's settings entries" should {

    "show on its statistics to an admin, an organizer and an admin who judges the open round (the maintainer, 2026-12-10), not to an organizer who judges it" in {
      testDbApp { app =>
        val round = setUp()
        val orgJ = member("orgj@example.com", "organizer", contestId)
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, orgJ.getId, "jury", active = true)))
        status(save(app, "admin@example.com", form(round, "R2"))) === SEE_OTHER
        def lines(email: String) = Jsoup.parse(contentAsString(page(app, email, s"/roundstat/${round.getId}")))
          .select("#round-setting-changes li.round-setting-change")
        val admin = lines("admin@example.com")
        (admin.eachText().asScala.map(_.replaceFirst("^.* UTC — ", "")) ===
          Seq("Round “R2” changed by admin@example.com: Name: R → R2")) and
          (admin.eachAttr("data-path").asScala === Seq("edit")) and
          (lines("organizer@example.com").size === 1) and
          // an admin who judges the open round administers it: the entries (was none); an organizer who judges it: none
          (lines("adminj@example.com").eachText() === admin.eachText()) and (lines("orgj@example.com").size === 0)
      }
    }

    "show a source edit's and its Abandon's reason as plain text, not another entry's comment; not to an organizer " +
      "who judges the open round, to an admin who does (2026-12-10) [A-37]" in {
        testDbApp { app =>
          val round = setUp()
          val orgJ = member("orgj@example.com", "organizer", contestId)
          TestData.addRoundUsers(round, Seq(RoundUser(round.getId, orgJ.getId, "jury", active = true)))
          val admin = User.findByEmail("admin@example.com").head
          def entry(path: String, comment: String) = scalikejdbc.DB.localTx { implicit s =>
            ContestChangeJdbc.create(Some(contestId), None, admin.getId, ContestChangeJdbc.RoundFiltersReapplied,
              detail = play.api.libs.json.Json.obj("round" -> round.getId, "number" -> 1, "path" -> path),
              comment = Some(comment))
          }
          entry(RoundChanges.Path.Reapply, "Not shown")
          entry(RoundChanges.Path.SourceEdit, "<b>Only</b> 1 Mpx")
          entry(RoundChanges.Path.SourceEditAbandoned, "Settings changed by hand")
          def doc(email: String) = Jsoup.parse(contentAsString(page(app, email, s"/roundstat/${round.getId}")))
          val reasons =
            doc("admin@example.com").select("#round-setting-changes .round-change-reason").eachText().asScala
          val html = contentAsString(page(app, "organizer@example.com", s"/roundstat/${round.getId}"))
          (reasons.toSeq must containTheSameElementsAs(
            Seq("Reason: Settings changed by hand", "Reason: <b>Only</b> 1 Mpx"))) and
            (html must contain("&lt;b&gt;Only&lt;/b&gt; 1 Mpx")) and (html must not(contain("Not shown"))) and
            (doc("orgj@example.com").select(".round-change-reason").size === 0) and
            (doc("adminj@example.com").select(".round-change-reason").size === 2)
        }
      }

    "show an apply that ended out of date by its own line, with its reason (R4, F20)" in {
      testDbApp { app =>
        val round = setUp()
        val admin = User.findByEmail("admin@example.com").head
        scalikejdbc.DB.localTx { implicit s =>
          ContestChangeJdbc.create(Some(contestId), None, admin.getId, ContestChangeJdbc.RoundFiltersReapplied,
            detail = play.api.libs.json.Json.obj("round" -> round.getId, "number" -> 1,
              "path" -> RoundChanges.Path.SourceEditOutOfDate, "outOfDate" -> Seq("round.source.preview.stale.votes")),
            comment = Some("Late"))
        }
        val line = Jsoup.parse(contentAsString(page(app, "admin@example.com", s"/roundstat/${round.getId}")))
          .select("#round-setting-changes li.round-setting-change").first
        (line.attr("data-path") === RoundChanges.Path.SourceEditOutOfDate) and
          (line.text must contain("Round “R”: a change of files by admin@example.com was not applied")) and
          (line.text must not(contain("filters re-applied"))) and (line.select(
            ".round-change-reason").text === "Reason: Late")
      }
    }

    "name the accounts a jury's change holds as the viewers may see them, an admin and an organizer as the account " +
      "who acted is: by name, an account with none by its wiki account, an unknown one by its id; in root's change " +
      "log too; in the page's language, the round's and the actor's names as text" in {
        testDbApp { app =>
          val round = setUp()
          // the round's and the actor's names with markup: the statistics' head and the change log's actor column
          // show them as text
          TestData.updateRound(round.getId, round.copy(name = Some("<b>x</b>")))
          val actor =
            TestData.createAccount(User("<b>Ann</b>", "actor@example.com", None, Set("admin"), None, Some(contestId)))
          val jane =
            TestData.createAccount(User("Jane Juror", "jane@example.com", None, Set("jury"), None, Some(contestId)))
          val wiki = TestData.createAccount(
            User("", "wiki@example.com", None, Set("jury"), None, Some(contestId), wikiAccount = Some("WikiJuror")))
          def entry(jury: play.api.libs.json.JsObject) = scalikejdbc.DB.localTx { implicit s =>
            ContestChangeJdbc.create(Some(contestId), None, actor.getId, ContestChangeJdbc.RoundChanged,
              detail = play.api.libs.json.Json.obj("round" -> round.getId, "number" -> 1,
                "path" -> RoundChanges.Path.JurorAdd, "changed" -> play.api.libs.json.Json.obj(), "jury" -> jury))
          }
          import play.api.libs.json.Json.obj
          entry(obj("juror" -> wiki.getId, "donors" -> Seq(jane.getId)))
          entry(obj("juror" -> 999999))
          def stat(email: String, lang: Option[String] = None) =
            Jsoup.parse(contentAsString(page(app, email, s"/roundstat/${round.getId}", lang))).select(
              "#round-setting-changes")
          def lines(changes: org.jsoup.select.Elements) = changes.select("li.round-setting-change").eachText().asScala
            .map(_.replaceFirst("^.* UTC — ", "")).toSeq.reverse
          val expected = Seq("Round “<b>x</b>”: juror added by <b>Ann</b>: WikiJuror; Files taken from: Jane Juror",
            "Round “<b>x</b>”: juror added by <b>Ann</b>: #999999")
          TestData.createAccount(User("Root", "root@example.com", None, Set(User.ROOT_ROLE), isRoot = true))
          def changeLog(lang: Option[String] = None) =
            Jsoup.parse(contentAsString(page(app, "root@example.com", s"/admin/contests/$contestId/series", lang)))
              .select("tr.contest-change[data-kind=round_changed]")
          def log(rows: org.jsoup.select.Elements) = rows.asScala.map(row =>
            (row.select("td").get(1).text, row.select("td").get(3).text, row.select("td").last.text)).toSeq.reverse
          val (admin, ukStat, rows, ukRows) = (stat("admin@example.com"), stat("admin@example.com", Some("uk")),
            changeLog(), changeLog(Some("uk")))
          (lines(admin) === expected) and (lines(stat("organizer@example.com")) === expected) and
            (log(rows) === Seq(("Round juror added", "<b>Ann</b>", "Round 1: WikiJuror; Files taken from: Jane Juror"),
              ("Round juror added", "<b>Ann</b>", "Round 1: #999999"))) and
            // in Ukrainian: the line and the log's row, the items too
            (lines(ukStat).headOption must beSome(
              "Раунд «<b>x</b>»: члена журі додано (<b>Ann</b>): WikiJuror; Файли взято в: Jane Juror")) and
            (log(ukRows).headOption must beSome(
              ("Додано члена журі раунду", "<b>Ann</b>", "Раунд 1: WikiJuror; Файли взято в: Jane Juror"))) and
            // the names as text: no element of them
            (admin.select("b").size === 0) and (ukStat.select("b").size === 0) and (rows.select("b").size === 0)
        }
      }

    "log a juror's Pause and Resume in the round's jurors table (the page's POST), by the admin with the juror's id" in {
      testDbApp { app =>
        val round = setUp()
        val admin = User.findByEmail("admin@example.com").head
        val juror = User.findByEmail("juror@example.com").head
        def set(active: Boolean) = route(app,
          FakeRequest(POST, "/round/setrounduser")
            .withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> contestId.toString)
            .withFormUrlEncodedBody("currentId" -> juror.getId.toString, "parentId" -> round.getId.toString,
              "setActive" -> active.toString)
            .withCSRFToken)
          .get
        val codes = Seq(status(set(active = false)), status(set(active = true)))
        val logged = entries(round.getId)
        (codes === Seq(SEE_OTHER, SEE_OTHER)) and
          (logged.map(e => ((e.detail \ "path").as[String], e.actorId, (e.detail \ "jury" \ "juror").as[Long])) === Seq(
            (RoundChanges.Path.JurorPause, admin.getId, juror.getId),
            (RoundChanges.Path.JurorResume, admin.getId, juror.getId)))
      }
    }

    "keep a juror's entry on its statistics however many settings entries follow it (a limit each)" in {
      testDbApp { app =>
        val round = setUp()
        val admin = User.findByEmail("admin@example.com").head
        scalikejdbc.DB.localTx { implicit s =>
          ContestChangeJdbc.create(Some(contestId), None, admin.getId, ContestChangeJdbc.RoundJurorStopped,
            detail = play.api.libs.json.Json.obj("round" -> round.getId, "number" -> 1))
          (1 to 25).foreach(i =>
            ContestChangeJdbc.create(Some(contestId), None, admin.getId, ContestChangeJdbc.RoundChanged,
              detail = play.api.libs.json.Json.obj("round" -> round.getId, "number" -> 1, "path" -> "edit",
                "changed" -> play.api.libs.json.Json.obj(
                  "name" -> play.api.libs.json.Json.obj("from" -> s"N$i", "to" -> s"N${i + 1}")))))
        }
        val doc = Jsoup.parse(contentAsString(page(app, "admin@example.com", s"/roundstat/${round.getId}")))
        (doc.select("#round-juror-changes li.round-juror-change").size === 1) and
          (doc.select("#round-setting-changes li.round-setting-change").size === RoundController.JurorChangesShown)
      }
    }

    "show in the contest's change log to root, which stays root's only" in {
      testDbApp { app =>
        val round = setUp()
        TestData.createAccount(User("Root", "root@example.com", None, Set(User.ROOT_ROLE), isRoot = true))
        status(save(app, "admin@example.com", form(round, "R2"))) === SEE_OTHER
        val doc = Jsoup.parse(contentAsString(page(app, "root@example.com", s"/admin/contests/$contestId/series")))
        val row = doc.select("tr.contest-change[data-kind=round_changed]")
        (row.size === 1) and (row.select("td").last.text === "Round 1: Name: R → R2") and
          (row.select("td").get(1).text === "Round settings changed") and
          (status(page(app, "admin@example.com", s"/admin/contests/$contestId/series")) === FORBIDDEN)
      }
    }
  }
}
