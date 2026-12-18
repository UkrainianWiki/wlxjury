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
    imageDao.batchInsert(Seq(Image(1, "File:Image1.jpg", None, None, 640, 480, Some("12-345-1"))))
    val juror = member("juror@example.com", "jury", contestId)
    val adminJ = member("adminj@example.com", "admin", contestId)
    member("organizer@example.com", "organizer", contestId)
    member("admin@example.com", "admin", contestId)
    val round = roundDao.create(Round(None, 1, Some("R"), contestId, rates = Round.ratesById(5), active = true))
    round.addUsers(Seq(juror, adminJ).map(j => RoundUser(round.getId, j.getId, "jury", active = true)))
    VoteJdbc.create(1, 0, juror.getId, round.getId)
    VoteJdbc.create(1, 0, adminJ.getId, round.getId)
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

  private def page(app: Application, email: String, path: String): Future[Result] =
    route(app,
      FakeRequest(GET, path)
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contestId.toString)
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
        val fresh = roundDao.create(Round(None, 2, Some("S"), contestId, rates = Round.ratesById(10)))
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
        round.addUsers(Seq(RoundUser(round.getId, orgJ.getId, "jury", active = true)))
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
          round.addUsers(Seq(RoundUser(round.getId, orgJ.getId, "jury", active = true)))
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

    "read a source edit, a change of the jurors per file and their Abandon by their path, not their kind (F18)" in {
      testDbApp { app =>
        val round = setUp()
        val admin = User.findByEmail("admin@example.com").head
        val paths = Seq(
          (RoundChanges.Path.Reapply, ContestChangeJdbc.RoundFiltersReapplied, "filters re-applied by"),
          (RoundChanges.Path.SourceEdit, ContestChangeJdbc.RoundFiltersReapplied, "source and filters changed by"),
          (RoundChanges.Path.SourceEditAbandoned, ContestChangeJdbc.RoundFiltersReapplied,
            "change of files abandoned by"),
          (RoundChanges.Path.Quorum, ContestChangeJdbc.RoundChanged, "jurors per file changed by"),
          (RoundChanges.Path.QuorumAbandoned, ContestChangeJdbc.RoundChanged, "change of jurors per file abandoned by"))
        scalikejdbc.DB.localTx { implicit s =>
          paths.foreach { case (path, kind, _) =>
            ContestChangeJdbc.create(Some(contestId), None, admin.getId, kind,
              detail = play.api.libs.json.Json.obj("round" -> round.getId, "number" -> 1, "path" -> path),
              comment = Some(s"Why $path"))
          }
        }
        val lines = Jsoup.parse(contentAsString(page(app, "admin@example.com", s"/roundstat/${round.getId}")))
          .select("#round-setting-changes li.round-setting-change").asScala.map(l =>
            l.attr("data-path") -> l.text).toMap
        forall(paths) { case (path, _, text) =>
          (lines.get(path) aka path must beSome(contain(s"Round “R”: $text admin@example.com"))) and
            // root's reason with an Abandon, the admin's with a source edit; none with a re-apply or a quorum change
            (lines(path).contains(s"Reason: Why $path") aka s"$path reason" must_==
              Set(RoundChanges.Path.SourceEdit, RoundChanges.Path.SourceEditAbandoned, RoundChanges.Path.QuorumAbandoned)
                .contains(path))
        }
      }
    }

    "read a distribution to the jurors by its own line: its jurors, jurors per file and the settings chosen; an " +
      "older jurors form's entry and a later real change as before" in {
        testDbApp { app =>
          val round = setUp()
          val admin = User.findByEmail("admin@example.com").head
          val r = round.copy(number = 1)
          scalikejdbc.DB.localTx { implicit s =>
            // written before the distribution's own line: the jurors form's settings only, read by its kind
            ContestChangeJdbc.create(Some(contestId), None, admin.getId, ContestChangeJdbc.RoundChanged,
              detail = play.api.libs.json.Json.obj("round" -> round.getId, "number" -> 1,
                "path" -> RoundChanges.Path.Jurors,
                "changed" -> play.api.libs.json.Json.obj(
                  "distribution" -> play.api.libs.json.Json.obj("from" -> 0, "to" -> 2))))
            // the first distribution, at the round's setup: its rating read as chosen
            ContestChangeJdbc.create(Some(contestId), None, admin.getId, ContestChangeJdbc.RoundChanged,
              detail = RoundChanges.detail(r, RoundChanges.Path.Jurors,
                Seq(("rates", JsString("Yes/No"), JsString("1-20 rating")))) ++ RoundChanges.distributed(12, 0,
                atSetup = true,
                Seq("rates" -> JsString("1-20 rating"), "averageRule" -> JsString("rated"),
                  "worstMark" -> play.api.libs.json.JsBoolean(false))))
            // pressed again (after a cancelled distribute): a setting it changes from → to
            ContestChangeJdbc.create(Some(contestId), None, admin.getId, ContestChangeJdbc.RoundChanged,
              detail = RoundChanges.detail(r, RoundChanges.Path.Jurors,
                Seq(("averageRule", JsString("rated"), JsString("sum")), ("distribution", play.api.libs.json.JsNumber(0),
                    play.api.libs.json.JsNumber(3)))) ++ RoundChanges.distributed(4, 3, atSetup = false))
            // a later change by the round form: from → to
            ContestChangeJdbc.create(Some(contestId), None, admin.getId, ContestChangeJdbc.RoundChanged,
              detail = RoundChanges.detail(r, RoundChanges.Path.Edit,
                Seq(("averageRule", JsString("sum"), JsString("rated")))))
          }
          val lines = Jsoup.parse(contentAsString(page(app, "admin@example.com", s"/roundstat/${round.getId}")))
            .select("#round-setting-changes li.round-setting-change").eachText().asScala.map(
              _.replaceFirst("^.* UTC — ", ""))
          User.create(User("Root", "root@example.com", None, Set(User.ROOT_ROLE), isRoot = true))
          val log = Jsoup.parse(contentAsString(page(app, "root@example.com", s"/admin/contests/$contestId/series")))
            .select("tr.contest-change[data-kind=round_changed]").asScala.map(row =>
              row.select("td").get(1).text -> row.select("td").last.text)
          // the score rule's texts (round.average.rule.*)
          val (sum, rated) =
            ("Total of the rates (a file a juror skipped adds nothing)", "Average over the jurors who rated it")
          (lines.toSeq === Seq(
            s"Round “R” changed by admin@example.com: File score: $sum → $rated",
            s"Round “R”: distribution to its jurors started by admin@example.com: Jurors: 4; Jurors per file: All jurors → 3; " +
              s"File score: $rated → $sum",
            "Round “R”: distribution to its jurors started by admin@example.com: Jurors: 12; Jurors per file: All jurors; " +
              s"Rating type: 1-20 rating; File score: $rated; Worst mark: No",
            "Round “R” changed by admin@example.com: Jurors per file: 0 → 2")) and
            (log.toSeq === Seq(
              "Round settings changed" -> s"Round 1: File score: $sum → $rated",
              "Round distribution to its jurors started" ->
                s"Round 1: Jurors: 4; Jurors per file: All jurors → 3; File score: $rated → $sum",
              "Round distribution to its jurors started" ->
                s"Round 1: Jurors: 12; Jurors per file: All jurors; Rating type: 1-20 rating; File score: $rated; Worst mark: No",
              "Round settings changed" -> "Round 1: Jurors per file: 0 → 2"))
        }
      }

    "read the jury's changes and a distribution's start and end by their own lines, the juror named for an admin and " +
      "an organizer as the account who acted is, an unknown account by its id; in root's change log too" in {
        testDbApp { app =>
          val round = setUp()
          val admin = User.findByEmail("admin@example.com").head
          val bob = User.findByEmail("juror@example.com").head
          val jane = User.create(User("Jane Juror", "jane@example.com", None, Set("jury"), None, Some(contestId)))
          def entry(path: String, more: play.api.libs.json.JsObject) = scalikejdbc.DB.localTx { implicit s =>
            ContestChangeJdbc.create(Some(contestId), None, admin.getId, ContestChangeJdbc.RoundChanged,
              detail = play.api.libs.json.Json.obj("round" -> round.getId, "number" -> 1, "path" -> path,
                "changed" -> play.api.libs.json.Json.obj()) ++ more)
          }
          import play.api.libs.json.Json.obj
          entry(RoundChanges.Path.JurorAdd,
            obj("job" -> 5, "jury" -> obj("juror" -> jane.getId, "donors" -> Seq(bob.getId))))
          entry(RoundChanges.Path.JurorAddEnd,
            obj("job" -> 5,
              "ended" -> obj("outcome" -> "finished", "juror" -> jane.getId,
                "files" -> 4)))
          entry(RoundChanges.Path.JurorAdd, obj("job" -> 6, "jury" -> obj("juror" -> jane.getId, "restart" -> true)))
          entry(RoundChanges.Path.JurorReassign,
            obj("job" -> 7, "jury" -> obj("juror" -> bob.getId, "receivers" -> Seq(jane.getId))))
          entry(RoundChanges.Path.JurorReassign, obj("job" -> 8, "jury" -> obj("juror" -> bob.getId, "toAll" -> true)))
          entry(RoundChanges.Path.JurorReassignEnd,
            obj("job" -> 8,
              "ended" -> obj("outcome" -> "failed", "juror" -> bob.getId,
                "reference" -> "abc123")))
          entry(RoundChanges.Path.JurorPause, obj("jury" -> obj("juror" -> jane.getId)))
          entry(RoundChanges.Path.JurorResume, obj("jury" -> obj("juror" -> jane.getId)))
          entry(RoundChanges.Path.NewFiles,
            obj("job" -> 9, "newFiles" -> obj("files" -> true, "listed" -> 3, "waiting" -> true)))
          entry(RoundChanges.Path.DistributionEnd,
            obj("job" -> 9,
              "ended" -> obj("outcome" -> "finished", "files" -> 1240,
                "jurors" -> 12, "toppedUp" -> 5)))
          entry(RoundChanges.Path.DistributionEnd,
            obj("job" -> 10, "ended" -> obj("outcome" -> "failed", "reference" -> "ref1")))
          entry(RoundChanges.Path.DistributionEnd, obj("job" -> 11, "ended" -> obj("outcome" -> "cancelled")))
          entry(RoundChanges.Path.JurorAdd, obj("jury" -> obj("juror" -> 999999)))
          def lines(email: String) = Jsoup.parse(contentAsString(page(app, email, s"/roundstat/${round.getId}")))
            .select("#round-setting-changes li.round-setting-change").eachText().asScala.map(
              _.replaceFirst("^.* UTC — ", ""))
            .toSeq.reverse
          val by = "admin@example.com"
          val expected = Seq(
            s"Round “R”: juror added by $by: Jane Juror; Files taken from: juror@example.com",
            "Round “R”: adding a juror finished: Jane Juror; Files given out: 4",
            s"Round “R”: juror resumed with a fair share of files by $by: Jane Juror",
            s"Round “R”: juror's files reassigned by $by: juror@example.com; Files to: Jane Juror",
            s"Round “R”: juror's files reassigned by $by: juror@example.com; Files to: all the other jurors",
            "Round “R”: reassigning a juror's files failed: juror@example.com; Reference: abc123",
            s"Round “R”: juror paused by $by: Jane Juror",
            s"Round “R”: juror resumed by $by: Jane Juror",
            s"Round “R”: distribution of new files to its jurors started by $by: New files matching the round: Yes; " +
              "Files of a list: 3; Also give out the files waiting for a juror: Yes",
            "Round “R”: distribution to its jurors finished: Files given out: 1240; Jurors: 12; Waiting files given out: 5",
            "Round “R”: distribution to its jurors failed: Reference: ref1",
            s"Round “R”: distribution to its jurors cancelled by $by",
            s"Round “R”: juror added by $by: #999999")
          User.create(User("Root", "root@example.com", None, Set(User.ROOT_ROLE), isRoot = true))
          val log = Jsoup.parse(contentAsString(page(app, "root@example.com", s"/admin/contests/$contestId/series")))
            .select("tr.contest-change[data-kind=round_changed]").asScala.map(row =>
              row.select("td").get(1).text -> row.select("td").last.text).toSeq.reverse
          (lines("admin@example.com") === expected) and (lines("organizer@example.com") === expected) and
            (log.head === ("Round juror added" -> "Round 1: Jane Juror; Files taken from: juror@example.com")) and
            (log(6) === ("Round juror paused" -> "Round 1: Jane Juror"))
        }
      }

    "read a conflicts job's start and end by their own lines, with the files asked, the reason and the counts" in {
      testDbApp { app =>
        val round = setUp()
        val admin = User.findByEmail("admin@example.com").head
        def entry(path: String, more: play.api.libs.json.JsObject) = scalikejdbc.DB.localTx { implicit s =>
          ContestChangeJdbc.create(Some(contestId), None, admin.getId, ContestChangeJdbc.RoundChanged,
            detail = play.api.libs.json.Json.obj("round" -> round.getId, "number" -> 1, "path" -> path,
              "changed" -> play.api.libs.json.Json.obj()) ++ more)
        }
        import play.api.libs.json.Json.obj
        entry(RoundChanges.Path.CoiDisqualify, obj("job" -> 5, "coi" -> obj("asked" -> 1200, "source" -> "tab")))
        entry(RoundChanges.Path.CoiDisqualifyEnd,
          obj("job" -> 5,
            "ended" -> obj("outcome" -> "finished", "done" -> 1199,
              "already" -> 0, "skipped" -> 1)))
        entry(RoundChanges.Path.CoiRequalify,
          obj("job" -> 6,
            "coi" -> obj("asked" -> 3, "source" -> "tab",
              "reason" -> "conflict_ended")))
        entry(RoundChanges.Path.CoiRequalifyEnd,
          obj("job" -> 6,
            "ended" -> obj("outcome" -> "failed", "done" -> 2,
              "already" -> 0, "skipped" -> 0, "reference" -> "ref7")))
        entry(RoundChanges.Path.CoiRequalifyEnd,
          obj("job" -> 7,
            "ended" -> obj("outcome" -> "cancelled", "done" -> 1,
              "already" -> 1, "skipped" -> 0)))
        val lines = Jsoup.parse(contentAsString(page(app, "admin@example.com", s"/roundstat/${round.getId}")))
          .select("#round-setting-changes li.round-setting-change").eachText().asScala.map(
            _.replaceFirst("^.* UTC — ", ""))
          .toSeq.reverse
        val by = "admin@example.com"
        val skipped = "Files skipped (no longer a conflict of interest, or no longer in the round)"
        User.create(User("Root", "root@example.com", None, Set(User.ROOT_ROLE), isRoot = true))
        val log = Jsoup.parse(contentAsString(page(app, "root@example.com", s"/admin/contests/$contestId/series")))
          .select("tr.contest-change[data-kind=round_changed]").asScala.map(row =>
            row.select("td").get(1).text).toSeq.reverse
        (lines === Seq(
          s"Round “R”: disqualifying conflicts of interest, started by $by: Files asked: 1200",
          s"Round “R”: disqualifying conflicts of interest finished: Files changed: 1199; Files already as asked: 0; $skipped: 1",
          s"Round “R”: requalifying files, started by $by: Files asked: 3; Reason: The conflict has ended",
          s"Round “R”: requalifying files failed: Files changed: 2; Files already as asked: 0; $skipped: 0; Reference: ref7",
          s"Round “R”: requalifying files cancelled by $by: Files changed: 1; Files already as asked: 1; $skipped: 0")) and
          (log === Seq("Round conflicts of interest disqualifying started",
            "Round conflicts of interest disqualifying finished",
            "Round files requalifying started", "Round files requalifying failed", "Round files requalifying cancelled"))
      }
    }

    "name an account with no name by its wiki account, else by its id, never its email" in {
      testDbApp { app =>
        val round = setUp()
        val admin = User.findByEmail("admin@example.com").head
        val wiki = User.create(
          User("", "wiki@example.com", None, Set("jury"), None, Some(contestId), wikiAccount = Some("WikiJuror")))
        val bare = User.create(User("", "bare@example.com", None, Set("jury"), None, Some(contestId)))
        scalikejdbc.DB.localTx { implicit s =>
          Seq(wiki, bare).foreach(u =>
            ContestChangeJdbc.create(Some(contestId), None, admin.getId, ContestChangeJdbc.RoundChanged,
              detail = play.api.libs.json.Json.obj("round" -> round.getId, "number" -> 1,
                "path" -> RoundChanges.Path.JurorPause,
                "changed" -> play.api.libs.json.Json.obj(), "jury" -> play.api.libs.json.Json.obj("juror" -> u.getId))))
        }
        val lines = Jsoup.parse(contentAsString(page(app, "admin@example.com", s"/roundstat/${round.getId}")))
          .select("#round-setting-changes li.round-setting-change").eachText().asScala.map(
            _.replaceFirst("^.* UTC — ", ""))
          .toSeq.reverse
        lines === Seq("Round “R”: juror paused by admin@example.com: WikiJuror",
          s"Round “R”: juror paused by admin@example.com: #${bare.getId}")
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

    "read a distribution's line in the viewer's language (uk)" in {
      testDbApp { app =>
        val uk = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("uk")))
        val entry = ContestChange(1, Some(contestId), None, 1, ContestChangeJdbc.RoundChanged, None,
          RoundChanges.detail(Round(Some(1), 1, None, contestId), RoundChanges.Path.Jurors,
            Seq(("rates", JsString("Yes/No"), JsString("1-20 rating")))) ++
            RoundChanges.distributed(12, 0, atSetup = true, Seq("rates" -> JsString("1-20 rating"))),
          None, java.time.Instant.now)
        (uk(views.RoundChangeText.headKey(entry), "1", "X") === "Раунд 1: розподіл між членами журі розпочато (X)") and
          (views.RoundChangeText.items(entry)(uk).map(i => s"${i.label}: ${i.from.fold("")(_ + " → ")}${i.to}") === Seq(
            "Члени журі: 12", "Кількість членів журі на файл: Усі члени журі", "Тип оцінювання: Оцінка: 1-20"))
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

    "show its codes in the viewer's language (uk): status, rating, score rule" in {
      testDbApp { app =>
        val uk = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("uk")))
        val entry = ContestChange(1, Some(contestId), None, 1, ContestChangeJdbc.RoundChanged, None,
          play.api.libs.json.Json.obj("round" -> 1, "number" -> 1, "path" -> "edit",
            "changed" -> play.api.libs.json.Json.obj(
              "status" -> play.api.libs.json.Json.obj("from" -> "active", "to" -> "paused"),
              "rates" -> play.api.libs.json.Json.obj("from" -> "Yes/No", "to" -> "1-5 rating"),
              "averageRule" -> play.api.libs.json.Json.obj("from" -> "rated", "to" -> "sum"),
              // a code that isn't a media type, though a message key: shown as it is
              "mediaType" -> play.api.libs.json.Json.obj("from" -> "yes", "to" -> "video"))),
          None, java.time.Instant.now)
        val items = views.RoundChangeText.items(entry)(uk).map(i => s"${i.label}: ${i.fromFull.get} → ${i.toFull}")
        items === Seq(
          "Тип оцінювання: Так/Ні → Оцінка: 1-5",
          s"Оцінка файла: ${uk("round.average.rule.rated")} → ${uk("round.average.rule.sum")}",
          s"Тип файлів: yes → ${uk("video")}",
          "Стан: Активний → Неактивний")
      }
    }

    "show in the contest's change log to root, which stays root's only" in {
      testDbApp { app =>
        val round = setUp()
        User.create(User("Root", "root@example.com", None, Set(User.ROOT_ROLE), isRoot = true))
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
