package controllers
package round.source

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.TestRoundServices
import services.TopNCandidates
import services.distribution.{
  DistributionSource,
  RoundDistributionHandler,
  RoundMembershipHandler,
  RoundSourceSnapshot,
  SourcePreview
}
import services.distribution.{RoundJobGate, RoundRebalanceHandler}
import services.imports.{FakeCommonsSource, FakeFile}
import services.jobs.JobError
import services.jobs.{JobJdbc, JobStatus}
import services.series.{ContestSeries, SeriesAdmins}
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.SharedWikimedia
import testkit.SharedWikimedia.Fakes
import testkit.SignIn._
import testkit.TestData
import testkit.TestData.{addContestFiles, addToContestCategory, member}
import testkit.{AuthzCast, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.BinaryOrder
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import java.time.Year
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The apply of a source preview (R4 A2, docs/plans/2026-11-30-round-membership-apply.md §2;
  * [[RoundSourcePreviewController.applyChange]]) through the router, jobs run inline: the round's contest's admin
  * and root apply it (a `round_membership` job, the files without votes out, the voted ones kept or disqualified,
  * the change log entry with the reason), back to the preview page with the result; refused to another contest's
  * admin, an organizer, a juror, an inactive membership, a series-derived
  * admin without account reach, signed out, and without the CSRF token; every refusal (the reason, the voted
  * files' choice, an out-of-date preview, a round no longer distributed, a round or a linked round busy, the jurors,
  * a half-applied change, a preview not done, another round's preview) writes nothing. The preview page: the apply
  * form only for those who may apply a current preview, "Preview again" for an out-of-date one. "Edit source and
  * filters…" on the round form and the review page per role, and the review page's latest change line [A-37] [O-11].
  * An admin who is a juror of the open round is answered as the admin (the maintainer, 2026-12-10).
  */
class RoundSourceApplySpec extends ScopedAppDbSpec {

  /** What [[setUp]] built: its cast, the contest, the other contest, the files' page ids (the n-th, from 1: [[p]]; a 7th, if given, on
    * Commons only) and the rounds.
    */
  private case class Built(cast: AuthzCast, contest: ContestJury, otherContest: ContestJury, files: Seq[Long],
      open: Round, review: Round) {
    def contestId: Long = contest.getId
    def email(name: String): String = cast.email(name)
    def rounds: (Round, Round) = (open, review)

    /** The n-th file's page id. */
    def p(n: Int): Long = files(n - 1)
    def title(n: Int): String = s"File:Image${p(n)}.jpg"

    /** A list of two of the contest's large files (3 and 4): the round's others leave. */
    def twoFiles: String = s"${title(3)}\n${title(4)}"
  }

  /** The contest: files 1-2 small, 3-6 large (the first 6 page ids of `files`, allocated before the app when its fake
    * Commons lists them); a distributed round of its juror and a round in review; its organizer, admin, a member with no
    * role, an admin who is a juror of the open round; another contest's admin; root. The contests take the ids the
    * database assigns, the cast's emails a tag of the example's own (testing practices §1.9a).
    */
  private def setUp(files: Seq[Long] = Unique.pageIds(6)): Built = {
    val Seq(contest, otherContest) = newContests(2)
    val contestId = contest.getId
    val cast = AuthzCast(contestId, other = otherContest.getId, inactive = AuthzCast.Inactive.NoRole(),
      tag = Unique.tag())
    val imgs = files.take(6).zipWithIndex.map { case (id, i) =>
      val (w, h) = if (i < 2) (1000, 800) else (3000, 2000)
      Image(id, s"File:Image$id.jpg", None, None, w, h, Some(s"14-101-${i + 1}"))
    }
    ImageJdbc.batchInsert(imgs)
    addToContestCategory(contestId, imgs)
    val juror = cast.create().juror
    val service = TestRoundServices.roundService()
    val open = service.createNewRound(Round(None, 0, Some("Open"), contestId, active = true), Seq(juror.getId))
    val review = service.submit(Round(None, 0, Some("Review"), contestId, active = true), Seq(juror.getId), None,
      review = true).round
    val judging = member(cast.email("admin-juror"), "admin", contestId)
    sql"INSERT INTO round_user (user_id, round_id, role, active) VALUES (${judging.getId}, ${open.getId}, 'jury', TRUE)".update()
    Built(cast, contest, otherContest, files, open, review)
  }

  private def request(method: String, email: Option[String], path: String, body: Seq[(String, String)])(implicit
      f: Built) =
    FakeRequest(method, path).withFormUrlEncodedBody(body: _*).signedInTo(f.cast, email).withCSRFToken

  private def get(app: Application, email: Option[String], path: String)(implicit f: Built): Future[Result] =
    route(app, request(GET, email, path, Nil)).get

  private def post(app: Application, email: Option[String], path: String, body: (String, String)*)(implicit
      f: Built): Future[Result] =
    route(app, request(POST, email, path, body)).get

  private def submit(r: Long) = s"/admin/rounds/$r/source/preview"
  private def page(r: Long, job: Long) = s"/admin/rounds/$r/source/preview/$job"
  private def apply(r: Long, job: Long) = s"/admin/rounds/$r/source/apply/$job"

  /** The form's filters as a browser posts them: all contest files, at least 1 Mpx (files 1-2 leave). */
  private val narrowed = Seq("sourceMode" -> "all", "sourceControlsShown" -> "true", "minMpx" -> "1", "minSize" -> "No",
    "mediaType" -> MediaType.All, "sourcePreview" -> "true")

  /** The round's preview of `narrowed`, done (jobs run inline), by its admin. */
  private def previewed(app: Application, r: Long)(implicit f: Built): Long = {
    require(status(post(app, Some(f.email("admin")), submit(r), narrowed: _*)) == SEE_OTHER)
    SourcePreview.latestPreview(r).get.id
  }

  /** Commons for a list's lookup: the contest's files, of the page ids given. */
  private def commons(files: Seq[Long]) = new FakeCommonsSource(files.zipWithIndex.map { case (id, i) =>
    FakeFile(
      Image(id, s"File:Image$id.jpg", None, None, if (i < 2) 1000 else 3000, if (i < 2) 800 else 2000,
        Some(s"14-101-${i + 1}")))
  })

  /** The form's filters with a file list as the source. */
  private def listed(list: String): Seq[(String, String)] =
    narrowed.filterNot(f => f._1 == "sourceMode" || f._1 == "minMpx") ++
      Seq("sourceMode" -> "list", "sourceFileList" -> list, "minMpx" -> "No")

  private def memberships(r: Long): Seq[(Long, String)] =
    sql"SELECT id, status FROM job WHERE kind = ${RoundMembershipHandler.Kind} AND subject_id = $r ORDER BY id"
      .map(rs => rs.long(1) -> rs.string(2)).list()

  /** The round's rows (page, status, dq code), its votes and aside rows, its settings and the change log: what an
    * apply writes.
    */
  private def snapshot(r: Long) = (
    sql"SELECT page_id, status, dq_code FROM round_image WHERE round_id = $r ORDER BY page_id"
      .map(rs => (rs.long(1), rs.string(2), rs.stringOpt(3))).list(),
    sql"SELECT page_id, jury_id, rate FROM vote WHERE round_id = $r ORDER BY page_id, jury_id"
      .map(rs => (rs.long(1), rs.long(2), rs.int(3))).list(),
    sql"SELECT COUNT(*) FROM vote_aside WHERE round_id = $r".map(_.long(1)).single(),
    Round.findById(r).map(x => (x.minMpx, x.minImageSize, x.active, x.lifecycle)),
    // the round's contest's change log: other examples' rows stay (testing practices §2.1a)
    sql"SELECT COUNT(*) FROM contest_change WHERE contest_id = (SELECT contest_id FROM round WHERE id = $r)"
      .map(_.long(1)).single(),
    memberships(r))

  private def dqCodes(r: Long): Map[Long, Option[String]] =
    sql"SELECT page_id, dq_code FROM round_image WHERE round_id = $r".map(rs =>
      rs.long(1) -> rs.stringOpt(2)).list().toMap

  private def vote(r: Long, pageId: Long, rate: Int): Unit =
    sql"UPDATE vote SET rate = $rate WHERE round_id = $r AND page_id = $pageId".update()

  /** An apply of the preview `pv` that ended out of date (a vote since the preview, found by its recheck), as the
    * job leaves it: Done, nothing changed (RoundMembershipHandlerSpec runs the real race).
    */
  private def outOfDateApply(r: Long, pv: Long)(implicit f: Built): Unit =
    DB.localTx(implicit s => sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
      VALUES (${RoundMembershipHandler.Kind}, ${f.contestId}, 'round', $r, 'done',
        ${s"""{"roundId": $r, "previewJobId": $pv, "action": "source_edit", "voted": "keep", "reason": "Late"}"""},
        '{"phase": "done", "outOfDate": ["round.source.preview.stale.votes"]}')""".update())

  /** The page's "Preview again" form's fields, without the CSRF token. */
  private def againFields(html: String): Seq[(String, String)] =
    Jsoup.parse(html).getElementById("round-source-preview-again").select("input[type=hidden]").asScala
      .map(i => i.attr("name") -> i.attr("value")).filterNot(_._1 == "csrfToken").toSeq

  /** The edit page's form as the browser would post it untouched: its fields' values, checked boxes and selected options. */
  private def untouched(html: String): Seq[(String, String)] = {
    val form = Jsoup.parse(html).getElementById("round-form")
    val inputs =
      form.select("input[name]").asScala.toSeq.filterNot(i => i.attr("type") == "submit" || i.attr("type") == "file")
        .filter(i => !Set("radio", "checkbox").contains(i.attr("type")) || i.hasAttr("checked"))
        .map(i => i.attr("name") -> i.attr("value"))
    val selects = form.select("select[name]").asScala.toSeq.flatMap(sel =>
      sel.select("option[selected]").asScala.map(o => sel.attr("name") -> o.attr("value")))
    val areas = form.select("textarea[name]").asScala.toSeq.map(t => t.attr("name") -> t.text)
    val fields = (inputs ++ selects ++ areas).filterNot(_._1 == "csrfToken")
    // a round with no recorded source has none chosen: the one a person would take for its files as they are
    if (fields.exists(_._1 == "sourceMode")) fields else fields :+ ("sourceMode" -> "all")
  }

  "a preview that changes nothing [2026-12-02]" should {

    "say so, offer no apply, and have its apply refused (409, nothing queued)" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val edit = contentAsString(get(app, Some(f.email("admin")), s"/admin/rounds/$r/rules"))
        status(post(app, Some(f.email("admin")), submit(r), untouched(edit): _*)) must_== SEE_OTHER
        val pv = SourcePreview.latestPreview(r).get.id
        val shown = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), page(r, pv))))
        val applied = post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "nothing", "voted" -> "keep")
        (shown.select("#round-source-preview-nothing").size === 1) and
          (shown.select("#round-source-apply").size === 0) and
          (status(applied) === CONFLICT) and (memberships(r) must beEmpty)
      }
    }
  }

  "POST /admin/rounds/:id/source/apply/:jobId" should {

    "apply the preview for the round's admin: the files without votes out, the reason in the change log; to the " +
      "preview page, which shows the result, no form and no out-of-date banner [A-37]" in {
        testDbApp { app =>
          implicit val f: Built = setUp()
          val (open, _) = f.rounds
          val r = open.getId
          val pv = previewed(app, r)
          val result = post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "  Only 1 Mpx and up  ")
          val code = status(result)
          val entry = sql"""SELECT JSON_UNQUOTE(JSON_EXTRACT(detail, '$$.path')), comment
          FROM contest_change WHERE contest_id = ${f.contestId} ORDER BY id DESC LIMIT 1""".map(rs =>
            (rs.stringOpt(1), rs.stringOpt(2))).single()
          val shown = contentAsString(get(app, Some(f.email("admin")), page(r, pv)))
          val codes = dqCodes(r)
          (code === SEE_OTHER) and (redirectLocation(result) must beSome(page(r, pv))) and
            (memberships(r).map(_._2) === Seq(JobStatus.Done)) and
            (codes.collect { case (p, Some(c)) => p -> c } === Map(f.p(1) -> RoundImageJdbc.DqCode.Source,
              f.p(2) -> RoundImageJdbc.DqCode.Source)) and
            (Round.findById(r).flatMap(_.minMpx) must beSome(1)) and
            (entry must beSome((Some("source_edit"), Some("Only 1 Mpx and up")))) and
            (shown must contain("id=\"round-source-apply-done\"")) and (shown must contain("data-unvoted=\"2\"")) and
            (shown must not(contain("id=\"round-source-apply-form\""))) and
            // the settings it changed, from the round as the preview found it: not empty once applied
            (shown must not(contain("id=\"round-source-preview-settings-none\""))) and
            (Jsoup.parse(shown).select("#round-source-preview-settings tbody tr").size must be_>(1)) and
            // its own change wrote the round's source and settings: the page never calls it out of date (F21)
            (SourcePreview.staleness(JobJdbc.findById(pv).get, Round.findById(r).get) must not(beEmpty)) and
            (shown must not(contain("id=\"round-source-preview-stale\""))) and
            (shown must not(contain("id=\"round-source-preview-again\"")))
        }
      }

    "list in its result the files first voted after its check, kept whatever the voted choice (Q1)" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val pv = previewed(app, r)
        status(post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Size"))
        // as a Retry leaves it after file 3 got its first vote while the round was open again (the handler's spec
        // runs that); its deltas in base 36 (Removals)
        sql"""UPDATE job SET state = JSON_SET(state,
          '$$.votedAfter', JSON_OBJECT('deltas', ${BigInt(f.p(3)).toString(36)}, 'last', ${f.p(3)}, 'count', 1), '$$.counts.votedAfterCheck', 1)
          WHERE kind = ${RoundMembershipHandler.Kind} AND subject_id = $r""".update()
        def shown(email: String) = Jsoup.parse(contentAsString(get(app, Some(email), page(r, pv))))
        forall(Seq(f.email("admin"), f.email("organizer"))) { email =>
          val doc = shown(email)
          (doc.select("#round-source-apply-voted-after").attr("data-count") aka email must_== "1") and
            (doc.select("#round-source-apply-voted-after").text must contain("they stay in the round")) and
            (doc.select("#round-source-apply-voted-after-files li").asScala.map(_.attr("data-page-id")).toSeq === Seq(
              f.p(3).toString)) and
            (doc.select("#round-source-apply-voted-after-files li a").text === f.title(3))
        }
      }
    }

    "disqualify the voted files with `disqualify`, their votes aside; keep them with `keep`" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        vote(r, f.p(1), 1)
        val pv = previewed(app, r)
        val shown = contentAsString(get(app, Some(f.email("admin")), page(r, pv)))
        val code =
          status(post(app, Some(f.email("admin")), apply(r, pv), "voted" -> "disqualify", "reason" -> "Small files"))
        val codes = dqCodes(r)
        val aside = sql"SELECT COUNT(*) FROM vote_aside WHERE round_id = $r AND page_id = ${f.p(1)}"
          .map(_.long(1)).single().get
        val radios = Jsoup.parse(shown).select("input[name=voted]").asScala.toSeq
        (radios.map(_.attr("value")) === Seq("keep", "disqualify")) and
          (radios.filter(_.hasAttr("checked")) must beEmpty) and (radios.forall(
            _.hasAttr("required")) must beTrue) and (shown must contain("id=\"round-source-apply-results\"")) and
          (code === SEE_OTHER) and (codes(f.p(1)) must beSome(RoundImageJdbc.DqCode.Source)) and
          (codes(f.p(2)) must beSome(RoundImageJdbc.DqCode.Source)) and (aside must be_>(0L))
      }
    }

    "keep the voted files with `keep`" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        vote(r, f.p(1), 1)
        val pv = previewed(app, r)
        val code =
          status(post(app, Some(f.email("admin")), apply(r, pv), "voted" -> "keep", "reason" -> "Small files"))
        val codes = dqCodes(r)
        (code === SEE_OTHER) and (codes(f.p(1)) must beNone) and (codes(f.p(2)) must beSome(RoundImageJdbc.DqCode.Source))
      }
    }

    "be allowed to root" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val pv = previewed(app, r)
        (status(post(app, Some(f.email("root")), apply(r, pv), "reason" -> "Root")) === SEE_OTHER) and
          (memberships(r).map(_._2) === Seq(JobStatus.Done))
      }
    }

    "be refused to an organizer, a juror, an inactive member (403), another contest's admin (404); sign-in when " +
      "signed out; nothing written" in {
        testDbApp { app =>
          implicit val f: Built = setUp()
          val (open, _) = f.rounds
          val r = open.getId
          val pv = previewed(app, r)
          val before = snapshot(r)
          def as(email: Option[String]) = status(post(app, email, apply(r, pv), "reason" -> "No", "voted" -> "keep"))
          (as(Some(f.email("organizer"))) === FORBIDDEN) and (as(Some(f.email("juror"))) === FORBIDDEN) and
            (as(Some(f.email("inactive"))) === FORBIDDEN) and (as(Some(f.email("other-admin"))) === NOT_FOUND) and
            (as(None) === SEE_OTHER) and (snapshot(r) === before)
        }
      }

    "with a changed upload-date rule, be refused to an organizer, a juror, an inactive member (403), another contest's " +
      "admin, a missing round (404); sign-in when signed out; nothing written; " +
      "applied by the admin, the window saved (design D, step 5, part 3) [A-37]" in {
        val files = Unique.pageIds(6)
        testDbAppFaking(Fakes.commons(commons(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val r = open.getId
          val dated = narrowed.filterNot(_._1 == "minMpx") ++ Seq("minMpx" -> "No", "uploadRuleShown" -> "true",
            "uploadRule" -> "custom", "uploadFirstDay" -> "2026-05-01", "uploadLastDay" -> "2026-05-31")
          require(status(post(app, Some(f.email("admin")), submit(r), dated: _*)) == SEE_OTHER)
          val pv = SourcePreview.latestPreview(r).get.id
          val before = (snapshot(r), Round.findById(r).flatMap(_.uploadWindow))
          def as(email: Option[String], round: Long = r) =
            status(post(app, email, apply(round, pv), "reason" -> "No", "voted" -> "keep"))
          val refusals = Seq(as(Some(f.email("organizer"))), as(Some(f.email("juror"))),
            as(Some(f.email("inactive"))),
            as(Some(f.email("other-admin"))), as(Some(f.email("admin")), 999999L), as(None))
          val after = (snapshot(r), Round.findById(r).flatMap(_.uploadWindow))
          val applied = as(Some(f.email("admin")))
          (refusals === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, NOT_FOUND, NOT_FOUND,
            SEE_OTHER)) and (after === before) and
            (before._2 must beNone) and (applied === SEE_OTHER) and
            (Round.findById(r).flatMap(_.uploadWindow).map(w => (w.firstDay.toString, w.lastDay.toString)) must
              beSome(("2026-05-01", "2026-05-31")))
        }
      }

    "be 404 for another round's preview, a distribution job and a missing job; nothing written" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, review) = f.rounds
        val r = open.getId
        val pv = previewed(app, r)
        val fill =
          JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, Seq(r)).get(
            r).get.id
        val before = snapshot(r)
        def code(round: Long, job: Long) =
          status(post(app, Some(f.email("admin")), apply(round, job), "reason" -> "No"))
        (code(review.getId, pv) === NOT_FOUND) and (code(r, fill) === NOT_FOUND) and
          (code(r, 999999L) === NOT_FOUND) and
          (code(999999L, pv) === NOT_FOUND) and (snapshot(r) === before)
      }
    }

    "refuse a missing, blank or too long reason, and a missing or unknown voted choice (400, the page with its " +
      "message, the reason kept); nothing written" in {
        testDbApp { app =>
          implicit val f: Built = setUp()
          val (open, _) = f.rounds
          val r = open.getId
          vote(r, f.p(1), 1)
          val pv = previewed(app, r)
          val before = snapshot(r)
          def send(body: (String, String)*) = post(app, Some(f.email("admin")), apply(r, pv), body: _*)
          val noReason = send("voted" -> "keep")
          val blank = send("voted" -> "keep", "reason" -> "   ")
          val long = send("voted" -> "keep", "reason" -> "x" * 256)
          val noChoice = send("reason" -> "Kept reason")
          val unknown = send("voted" -> "maybe", "reason" -> "Kept reason")
          val noChoiceHtml = contentAsString(noChoice)
          (status(noReason) === BAD_REQUEST) and (status(blank) === BAD_REQUEST) and (status(long) === BAD_REQUEST) and
            (contentAsString(long) must contain("Give a reason for the change")) and
            (contentAsString(long) must contain("id=\"round-source-apply-reason\"")) and
            (status(noChoice) === BAD_REQUEST) and (status(unknown) === BAD_REQUEST) and
            (noChoiceHtml must contain("Choose whether the voted files")) and
            (noChoiceHtml must contain("value=\"Kept reason\"")) and
            (noChoiceHtml must contain("aria-invalid=\"true\"")) and
            (snapshot(r) === before)
        }
      }

    "take a reason of exactly 255 characters" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val pv = previewed(app, r)
        status(post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "y" * 255)) === SEE_OTHER
      }
    }

    "refuse an out-of-date preview (409, its message, Preview again offered); nothing written" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val pv = previewed(app, r)
        // the round's settings changed since: its hash differs
        DB.localTx(implicit s => Round.updateFilters(r, Round.findById(r).get.copy(minImageSize = Some(5))))
        val before = snapshot(r)
        val result = post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Late")
        val html = contentAsString(result)
        (status(result) === CONFLICT) and (html must contain("The preview is out of date")) and
          (html must contain("id=\"round-source-preview-again\"")) and (html must not(
            contain("id=\"round-source-apply-form\""))) and
          (snapshot(r) === before)
      }
    }

    "refuse a round no longer distributed, a preview not done, and a round with a job running (409); nothing written" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val pv = previewed(app, r)
        DB.localTx(implicit s =>
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state)
          VALUES (${RoundDistributionHandler.Kind}, ${f.contestId}, 'round', $r, ${RoundDistributionHandler.dedupeKey(r)},
            'queued', '{"mode": "distribute"}', '{}')""".update())
        val before = snapshot(r)
        val busy = post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Busy")
        val busyCode = status(busy)
        val busyHtml = contentAsString(busy)
        DB.localTx(implicit s =>
          sql"DELETE FROM job WHERE kind = ${RoundDistributionHandler.Kind} AND status = 'queued' AND subject_id = $r"
            .update())
        val running = DB.localTx(implicit s =>
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
          VALUES (${SourcePreview.Kind}, ${f.contestId}, 'round', $r, 'failed', ${s"""{"roundId": $r}"""}, '{"phase": "members"}')"""
            .updateAndReturnGeneratedKey())
        val notDone = status(post(app, Some(f.email("admin")), apply(r, running), "reason" -> "Not done"))
        DB.localTx(implicit s => Round.setStatus(r, Round.Status.Finalized, None))
        val finalized = post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Finalized")
        (busyCode === CONFLICT) and (busyHtml must contain("has a job running")) and (notDone === CONFLICT) and
          (status(finalized) === CONFLICT) and (contentAsString(finalized) must contain(
            "be changed now: it is not distributed")) and
          (snapshot(r)._1 === before._1) and (snapshot(r)._3 === before._3) and (memberships(r) must beEmpty)
      }
    }

    "refuse while a round taking this round's files has a job running (409); nothing written" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val juror = User.findByEmail(f.email("juror")).head
        val next = TestRoundServices.roundService().createNewRound(
          Round(None, 0, Some("Next"), f.contestId, active = true,
            previous = Some(r.toString)),
          Seq(juror.getId))
        val pv = previewed(app, r)
        DB.localTx(implicit s =>
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state)
          VALUES (${RoundDistributionHandler.Kind}, ${f.contestId}, 'round', ${next.getId}, ${RoundDistributionHandler.dedupeKey(next.getId)},
            'queued', '{"mode": "fill"}', '{}')""".update())
        val before = snapshot(r)
        val result = post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Linked")
        (status(result) === CONFLICT) and
          (contentAsString(result) must contain("Round “Next”, which takes this round")) and (snapshot(r) === before)
      }
    }

    "refuse added files the round's jurors can't take (409); nothing written" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val juror = User.findByEmail(f.email("juror")).head
        // created at 1 Mpx and up (files 3-6), previewed with all files: 1 and 2 added
        val r = TestRoundServices.roundService().createNewRound(
          Round(None, 0, Some("Big"), f.contestId, active = true,
            minMpx = Some(1)),
          Seq(juror.getId)).getId
        require(status(post(app, Some(f.email("admin")), submit(r),
          narrowed.filterNot(_._1 == "minMpx") :+ ("minMpx" -> "No"): _*)) == SEE_OTHER)
        val pv = SourcePreview.latestPreview(r).get
        sql"UPDATE round_user SET active = FALSE WHERE round_id = $r".update()
        val before = snapshot(r)
        val result = post(app, Some(f.email("admin")), apply(r, pv.id), "reason" -> "Jury")
        (SourcePreview.stateOf(pv).diff.count(SourcePreview.Category.Added) === 2L) and
          (status(result) === CONFLICT) and
          (contentAsString(result) must contain("take the added files")) and
          (snapshot(r) === before)
      }
    }

    "refuse while the round's latest source edit failed after saving its change (409); nothing written" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val pv = previewed(app, r)
        DB.localTx(implicit s =>
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
          VALUES (${RoundMembershipHandler.Kind}, ${f.contestId}, 'round', $r, 'failed',
            ${s"""{"roundId": $r, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Old"}"""},
            '{"phase": "remove", "committed": true}')""".update())
        val before = snapshot(r)
        val result = post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Again")
        val code = status(result)
        val shown = contentAsString(get(app, Some(f.email("admin")), page(r, pv)))
        (code === CONFLICT) and (contentAsString(result) must contain("half applied")) and (snapshot(r) === before) and
          // the page holds the form back, saying why (its job failed with no reference: none shown)
          (shown must contain("id=\"round-source-apply-half-applied\"")) and
          (Jsoup.parse(shown).getElementById("round-source-apply-half-applied").text must not(contain("reference"))) and
          (shown must not(contain("id=\"round-source-apply-form\"")))
      }
    }

    "while half applied, show no Edit link but the state, with the job and its reference, on the review page and " +
      "the round form, to the admin and root: ask the tool's administrators; nothing to an organizer (F23, Q4)" in {
        testDbApp { app =>
          implicit val f: Built = setUp()
          val (open, _) = f.rounds
          val r = open.getId
          // the id the database assigns (seven digits, from 1,000,000): shown as digits, never grouped ("1,000,123"),
          // since it is passed on to root
          val job = DB.localTx(implicit s =>
            sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status,
          params, state, error) VALUES (${RoundMembershipHandler.Kind}, ${f.contestId}, 'round', $r, 'failed',
            ${s"""{"roundId": $r, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Old"}"""},
            '{"phase": "remove", "committed": true}',
            ${JobError(JobError.CrashedKey, Nil, Some("ab12cd34")).encode})""".updateAndReturnGeneratedKey())
          def pages(email: String) = Seq(s"/admin/rounds/$r/files", s"/admin/rounds/$r/rules")
            .map(p => Jsoup.parse(contentAsString(get(app, Some(email), p))))
          val Seq(review, form) = pages(f.email("admin"))
          val Seq(rootReview, rootForm) = pages(f.email("root"))
          val Seq(organizerReview, _) = pages(f.email("organizer"))
          def note(doc: Document, id: String) = Option(doc.getElementById(id)).map(_.text).getOrElse("")
          val adminNotes =
            Seq(note(review, "round-review-source-half-applied"), note(form, "round-form-source-half-applied"))
          val rootNotes =
            Seq(note(rootReview, "round-review-source-half-applied"), note(rootForm, "round-form-source-half-applied"))
          (review.getElementById("round-review-source-edit") must beNull) and
            (form.getElementById("round-form-source-edit") must beNull) and
            (rootReview.getElementById("round-review-source-edit") must beNull) and
            (adminNotes.forall(n =>
              n.contains("ask the tool's administrators") && n.contains(s"job $job") &&
                n.contains("reference ab12cd34")) must beTrue) and
            (rootNotes === adminNotes) and
            (organizerReview.getElementById("round-review-source-half-applied") must beNull) and
            // the files section read, the note its one reason (task B3); no locked fields, no button
            (form.select(
              "#round-rules-files[data-mode=read] #round-rules-files-reason #round-form-source-half-applied").size === 1) and
            (form.getElementById("round-filters-locked") must beNull) and
            (form.getElementById("round-filters-source-edit") must beNull) and
            // a failure with no reference: the job only, no "(reference …)"
            {
              DB.localTx(implicit s =>
                sql"UPDATE job SET error = ${JobError(RoundMembershipHandler.VerifyKey,
                    Seq("1", "2", "3")).encode} WHERE id = $job".update())
              val bare = note(pages(f.email("admin")).head, "round-review-source-half-applied")
              (bare must contain(s"giving them job $job.")) and (bare must not(contain("reference")))
            }
        }
      }

    "stay half applied when a newer source edit failed or was cancelled before its commit (review of #261)" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        def insert(status: String, state: String) = DB.localTx(implicit s =>
          sql"""INSERT INTO job (kind, contest_id,
          subject_type, subject_id, status, params, state) VALUES (${RoundMembershipHandler.Kind}, ${f.contestId}, 'round', $r,
            $status, ${s"""{"roundId": $r, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Old"}"""},
            $state)""".updateAndReturnGeneratedKey())
        val older = insert("failed", """{"phase": "remove", "committed": true}""")
        val newer = Seq(insert("cancelled", """{"phase": "pause"}"""), insert("failed", """{"phase": "pause"}"""))
        val review = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), s"/admin/rounds/$r/files")))
        (newer.forall(_ > older) must beTrue) and
          (RoundMembershipHandler.halfApplied(r).map(_.id) must beSome(older)) and
          (RoundJobGate.halfApplied(r).map(_.id) must beSome(older)) and
          (review.getElementById("round-review-source-edit") must beNull) and
          (review.getElementById("round-review-source-half-applied") must not(beNull))
      }
    }

    "after a half-applied change of the jurors per file (R5), show no Edit link but its own note, on the review page " +
      "and the round form (RoundJobGate)" in {
        testDbApp { app =>
          implicit val f: Built = setUp()
          val (open, _) = f.rounds
          val r = open.getId
          val job = DB.localTx(implicit s =>
            sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status,
          params, state, error) VALUES (${RoundRebalanceHandler.Kind}, ${f.contestId}, 'round', $r,
            'failed', ${s"""{"roundId": $r, "action": "quorum", "from": 0, "to": 1}"""},
            '{"phase": "trim", "committed": true}',
            ${JobError(JobError.CrashedKey, Nil, Some("ef56ab78")).encode})""".updateAndReturnGeneratedKey())
          val Seq(review, form) = Seq(s"/admin/rounds/$r/files", s"/admin/rounds/$r/rules")
            .map(p => Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), p))))
          def note(doc: Document, id: String) = Option(doc.getElementById(id)).map(_.text).getOrElse("")
          val notes = Seq(note(review, "round-review-source-half-applied"), note(form, "round-form-source-half-applied"))
          (review.getElementById("round-review-source-edit") must beNull) and
            (form.getElementById("round-form-source-edit") must beNull) and
            (notes.forall(n =>
              n.contains("A change of the jurors per file of round") && n.contains("is half applied") && n.contains(
                s"job $job") &&
                n.contains("reference ef56ab78")) must beTrue)
        }
      }

    "on a refused apply's page, send its job's Cancel back to the preview page (a GET), not to the apply's POST" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val pv = previewed(app, r)
        // an apply of the preview failed before it saved anything: its Retry and Cancel on the page
        val job =
          DB.localTx(implicit s => sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params,
          state) VALUES (${RoundMembershipHandler.Kind}, ${f.contestId}, 'round', $r, 'failed',
            ${s"""{"roundId": $r, "previewJobId": $pv, "action": "source_edit", "voted": "keep", "reason": "Old"}"""},
            '{"phase": "pause"}')""".updateAndReturnGeneratedKey())
        // a refused POST (no reason): the page rendered by the apply's POST
        val refused = post(app, Some(f.email("admin")), apply(r, pv), "reason" -> " ")
        val doc = Jsoup.parse(contentAsString(refused))
        val returnTo = doc.select(".job-cancel input[name=returnTo]").attr("value")
        val cancelled = post(app, Some(f.email("admin")), s"/admin/jobs/$job/cancel", "returnTo" -> returnTo)
        val back = redirectLocation(cancelled)
        (status(refused) === BAD_REQUEST) and (returnTo === page(r, pv)) and
          (doc.select(".job-retry input[name=returnTo]").attr("value") === page(r, pv)) and
          (status(cancelled) === SEE_OTHER) and (back must beSome(page(r, pv))) and
          (status(get(app, Some(f.email("admin")), back.get)) === OK) and
          (JobJdbc.findById(job).map(_.status) must beSome(JobStatus.Cancelled))
      }
    }

    "refuse a second apply of the same preview (409, its message, no form); one job" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val pv = previewed(app, r)
        val first = status(post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Once"))
        val before = snapshot(r)
        val second = post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Twice")
        val html = contentAsString(second)
        (first === SEE_OTHER) and (status(second) === CONFLICT) and
          (html must contain("id=\"round-source-apply-error\"")) and (html must not(
            contain("id=\"round-source-apply-form\""))) and
          (memberships(r).size === 1) and (snapshot(r) === before)
      }
    }

    "not offer the form again once root abandoned its apply; the review page's line says so" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val pv = previewed(app, r)
        // abandoned by the fixture's root, its id the database assigned (testing practices §1.9a)
        val root = User.findByEmail(f.email("root")).head
        DB.localTx(implicit s =>
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
          VALUES (${RoundMembershipHandler.Kind}, ${f.contestId}, 'round', $r, 'cancelled',
            ${s"""{"roundId": $r, "previewJobId": $pv, "action": "source_edit", "voted": "keep", "reason": "Old"}"""},
            ${s"""{"phase": "remove", "committed": true, "abandonedBy": ${root.getId}}"""})""".update())
        val shown = contentAsString(get(app, Some(f.email("admin")), page(r, pv)))
        val review = contentAsString(get(app, Some(f.email("organizer")), s"/admin/rounds/$r/files"))
        (shown must not(contain("id=\"round-source-apply-form\""))) and
          (shown must contain("id=\"round-source-apply-state\"")) and
          (review must contain("abandoned by root")) and (review must not(contain("cancelled (")))
      }
    }

    "be refused without its CSRF token, nothing written; with it, applied" in {
      withCsrfApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val sessionToken = token(app)
        def send(path: String, body: Seq[(String, String)]) =
          route(app,
            FakeRequest(POST, path)
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> f.email("admin"), Secured.CurrentContestId -> f.contestId.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(body: _*))
            .get
        status(send(submit(r), narrowed :+ ("csrfToken" -> sessionToken))) === SEE_OTHER
        val pv = SourcePreview.latestPreview(r).get.id
        val before = snapshot(r)
        val refused = status(send(apply(r, pv), Seq("reason" -> "No token")))
        val after = snapshot(r)
        (refused === FORBIDDEN) and (after === before) and
          (status(send(apply(r, pv), Seq("reason" -> "Token", "csrfToken" -> sessionToken))) === SEE_OTHER) and
          (memberships(r).size === 1)
      }
    }
  }

  "a file list's preview (V120)" should {

    "be applied: the files the list doesn't name out, the list's version the round's source" in {
      val files = Unique.pageIds(6)
      testDbAppFaking(Fakes.commons(commons(files))) { app =>
        implicit val f: Built = setUp(files)
        val (open, _) = f.rounds
        val r = open.getId
        require(status(post(app, Some(f.email("admin")), submit(r), listed(f.twoFiles): _*)) == SEE_OTHER)
        val pv = SourcePreview.latestPreview(r).get.id
        val version = RoundSourceSnapshot.proposedOf(pv)
        val code = status(post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Two files"))
        val codes = dqCodes(r)
        (version must beSome) and (code === SEE_OTHER) and (memberships(r).map(_._2) === Seq(JobStatus.Done)) and
          (codes.collect { case (p, Some(_)) => p }.toSeq.sorted === Seq(f.p(1), f.p(2), f.p(5), f.p(6))) and
          // the preview's own version promoted: the round's source is exactly it
          (DistributionSource.currentSource(r) must beSome((version.get, "list")))
      }
    }

    "offer Preview again on an out-of-date list preview, naming the preview, not posting its lines: a new list " +
      "preview of the same lines, however long the list" in {
        val files = Unique.pageIds(6)
        testDbAppFaking(Fakes.commons(commons(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val r = open.getId
          // the two files and some thousands of lines Commons doesn't know (the example's own titles, which its fake
          // answers missing): the form posts back none of them
          val missing = (1 to 3000).map(i => s"File:Missing file number $i of ${f.p(1)}.jpg")
          SharedWikimedia.own(missing: _*)
          val long = (f.twoFiles +: missing).mkString("\n")
          require(status(post(app, Some(f.email("admin")), submit(r), listed(long): _*)) == SEE_OTHER)
          val pv = SourcePreview.latestPreview(r).get.id
          DB.localTx(implicit s => Round.updateFilters(r, Round.findById(r).get.copy(minImageSize = Some(5))))
          val form = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), page(r, pv))))
            .getElementById("round-source-preview-again")
          val fields = againFields(form.outerHtml)
          val code = status(post(app, Some(f.email("admin")), form.attr("action"), fields: _*))
          val newer = SourcePreview.latestPreview(r).get
          (fields must contain("sourceMode" -> "list")) and (fields must contain(
            RoundSourcePreviewController.AgainPreviewField -> pv.toString)) and
            (fields.map(_._1) must not(contain(beEqualTo("sourceFileList")))) and
            (fields.map(f => f._1.length + f._2.length).sum must be_<(2000)) and
            (code === SEE_OTHER) and (newer.id must be_>(pv)) and
            (RoundSourceSnapshot.proposedOf(newer.id).map(RoundSourceSnapshot.versionInput) must beSome(long))
        }
      }

    "take a list's lines for Preview again only from a preview of the same round, for those who may preview it" in {
      val files = Unique.pageIds(6)
      testDbAppFaking(Fakes.commons(commons(files))) { app =>
        implicit val f: Built = setUp(files)
        val (open, _) = f.rounds
        val r = open.getId
        val juror = User.findByEmail(f.email("juror")).head
        val other =
          TestRoundServices.roundService().createNewRound(Round(None, 0, Some("Other"), f.contestId, active = true),
            Seq(juror.getId)).getId
        // a file of the example's own that Commons doesn't know
        val onlyInOther = s"File:Only in the other round ${f.p(1)}.jpg"
        SharedWikimedia.own(onlyInOther)
        require(status(post(app, Some(f.email("admin")), submit(other),
          listed(f.twoFiles + "\n" + onlyInOther): _*)) == SEE_OTHER)
        val otherPv = SourcePreview.latestPreview(other).get.id
        require(status(post(app, Some(f.email("admin")), submit(r), listed(f.twoFiles): _*)) == SEE_OTHER)
        val pv = SourcePreview.latestPreview(r).get.id
        DB.localTx(implicit s => Round.updateFilters(r, Round.findById(r).get.copy(minImageSize = Some(5))))
        val fields = againFields(contentAsString(get(app, Some(f.email("admin")), page(r, pv))))
        val before = snapshot(r)
        // another round's preview named: its lines are not taken, the list is empty, refused
        val foreign = fields.filterNot(_._1 == RoundSourcePreviewController.AgainPreviewField) :+
          (RoundSourcePreviewController.AgainPreviewField -> otherPv.toString)
        val foreignResult = post(app, Some(f.email("admin")), submit(r), foreign: _*)
        val foreignCode = status(foreignResult)
        val foreignHtml = contentAsString(foreignResult)
        // a job of another kind of the round (its fill), no number, and a list preview of the round in another contest
        val fill =
          JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, Seq(r)).get(
            r).get.id
        val admin = User.findByEmail(f.email("admin")).head
        val elsewhere = DB.localTx { implicit s =>
          val job = sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
            VALUES (${SourcePreview.Kind}, ${f.otherContest.getId}, 'round', $r, 'done', ${s"""{"roundId": $r, "sourceMode": "list"}"""}, '{}')"""
            .updateAndReturnGeneratedKey()
          RoundSourceSnapshot.write(r, f.otherContest.getId, admin.getId, "list", Some("File:From another contest.jpg"),
            previewJobId = Some(job))
          job
        }
        def naming(value: String) = post(app, Some(f.email("admin")), submit(r),
          fields.filterNot(_._1 == RoundSourcePreviewController.AgainPreviewField) :+
            (RoundSourcePreviewController.AgainPreviewField -> value): _*)
        val Seq(ofFill, notANumber, ofElsewhere) = Seq(fill.toString, "abc", elsewhere.toString).map(naming)
        def as(email: Option[String]) = status(post(app, email, submit(r), fields: _*))
        (foreignCode === BAD_REQUEST) and (foreignHtml must not(contain("Only in the other round"))) and
          (Seq(ofFill, notANumber, ofElsewhere).map(status(_)) === Seq(BAD_REQUEST, BAD_REQUEST, BAD_REQUEST)) and
          (contentAsString(ofElsewhere) must not(contain("From another contest"))) and
          (as(Some(f.email("organizer"))) === FORBIDDEN) and (as(Some(f.email("juror"))) === FORBIDDEN) and
          (as(Some(f.email("inactive"))) === FORBIDDEN) and (as(Some(f.email("other-admin"))) === NOT_FOUND) and
          (as(None) === SEE_OTHER) and
          // the fixture's own row is the round's latest preview: none started since
          (SourcePreview.latestPreview(r).map(_.id) must beSome(elsewhere)) and (snapshot(r) === before)
      }
    }
  }

  "a refused Preview again of a list preview" should {

    "show the preview's page again with the refusal and its own Preview again, which then succeeds, however long " +
      "the list (over the form's inline size)" in {
        val files = Unique.pageIds(6)
        testDbAppFaking(Fakes.commons(commons(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val r = open.getId
          // long lines Commons doesn't know (the example's own titles), over RoundSourceSnapshot.InlineChars together
          val unknown = (1 to 2100).map(i => s"File:${"Long name " * 22}$i of ${f.p(1)}.jpg")
          SharedWikimedia.own(unknown: _*)
          val long = (f.twoFiles +: unknown).mkString("\n")
          require(long.length > RoundSourceSnapshot.InlineChars)
          require(status(post(app, Some(f.email("admin")), submit(r), listed(long): _*)) == SEE_OTHER)
          val pv = SourcePreview.latestPreview(r).get.id
          DB.localTx(implicit s => Round.updateFilters(r, Round.findById(r).get.copy(minImageSize = Some(5))))
          val fields = againFields(contentAsString(get(app, Some(f.email("admin")), page(r, pv))))
          // another account's preview running: refused
          val root = User.findByEmail(f.email("root")).head
          val others = DB.localTx(implicit s =>
            sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key,
          status, params, state, created_by) VALUES (${SourcePreview.Kind}, ${f.contestId}, 'round', $r,
          ${SourcePreview.dedupeKey(r)}, 'running', ${s"""{"roundId": $r}"""}, '{"phase": "members"}', ${root.getId})"""
              .updateAndReturnGeneratedKey())
          val refused = post(app, Some(f.email("admin")), submit(r), fields: _*)
          val refusedHtml = contentAsString(refused)
          DB.localTx(implicit s => sql"DELETE FROM job WHERE id = $others".update())
          // its own Preview again, pressed again
          val again = post(app, Some(f.email("admin")), submit(r), againFields(refusedHtml): _*)
          val againCode = status(again)
          val newer = SourcePreview.latestPreview(r).get
          (status(refused) === BAD_REQUEST) and (refusedHtml must contain("Another preview of round")) and
            (refusedHtml must contain("id=\"round-source-preview-again\"")) and
            (refusedHtml must not(contain("round.source.list.reupload"))) and
            (refusedHtml must not(contain("choose the file again"))) and
            (againFields(refusedHtml) === fields) and (againCode === SEE_OTHER) and (newer.id must be_>(pv)) and
            (RoundSourceSnapshot.proposedOf(newer.id).map(RoundSourceSnapshot.versionInput) must beSome(long))
        }
      }

    "refuse a cut inside a tie with its message and Edit source and filters, without a Preview again that would " +
      "repeat it" in {
        val files = Unique.pageIds(6)
        testDbAppFaking(Fakes.commons(commons(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val juror = User.findByEmail(f.email("juror")).head
          // file 3 approved in the open round: it ranks first, the others tie at 0 below it
          sql"UPDATE vote SET rate = 1 WHERE round_id = ${open.getId} AND page_id = ${f.p(3)}".update()
          val next = TestRoundServices.roundService().createNewRound(
            Round(None, 0, Some("Next"), f.contestId, active = true,
              previous = Some(open.getId.toString), topImages = Some(1),
              topBinaryOrder = Some(BinaryOrder.Default)),
            Seq(juror.getId)).getId
          require(status(post(app, Some(f.email("admin")), submit(next), listed(f.twoFiles): _*)) == SEE_OTHER)
          val pv = SourcePreview.latestPreview(next).get.id
          DB.localTx(implicit s => Round.updateFilters(next, Round.findById(next).get.copy(minImageSize = Some(5))))
          // its Preview again carrying a top 2 of the open round: the cut falls inside the tie at 0
          val result = post(app, Some(f.email("admin")), submit(next), "sourceMode" -> "previous",
            "sourceControlsShown" -> "true", "previousRound[0]" -> open.getId.toString, "topImages" -> "2",
            "minMpx" -> "No",
            "minSize" -> "No", "mediaType" -> MediaType.All, "sourcePreview" -> "true",
            RoundSourcePreviewController.AgainPreviewField -> pv.toString)
          val doc = Jsoup.parse(contentAsString(result))
          val error = doc.getElementById("round-source-preview-again-error")
          (status(result) === BAD_REQUEST) and (error must not(beNull)) and
            (error.attr("data-key") === TopNCandidates.InTieKey) and
            // File rules' Which files, the source edit page's form since task B5
            (error.getElementById("round-source-preview-edit-again").attr(
              "href") === s"/admin/rounds/$next/rules#round-rules-files") and
            (doc.getElementById("round-source-preview-again") must beNull) and
            (doc.getElementById("round-source-apply-error") must beNull) and
            (SourcePreview.latestPreview(next).map(_.id) must beSome(pv))
        }
      }

    "refuse while the round is busy with its message, Edit source and filters, and Preview again kept" in {
      val files = Unique.pageIds(6)
      testDbAppFaking(Fakes.commons(commons(files))) { app =>
        implicit val f: Built = setUp(files)
        val (open, _) = f.rounds
        val r = open.getId
        require(status(post(app, Some(f.email("admin")), submit(r), listed(f.twoFiles): _*)) == SEE_OTHER)
        val pv = SourcePreview.latestPreview(r).get.id
        DB.localTx(implicit s => Round.updateFilters(r, Round.findById(r).get.copy(minImageSize = Some(5))))
        val fields = againFields(contentAsString(get(app, Some(f.email("admin")), page(r, pv))))
        DB.localTx(implicit s =>
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state)
          VALUES (${RoundDistributionHandler.Kind}, ${f.contestId}, 'round', $r, ${RoundDistributionHandler.dedupeKey(r)},
            'queued', '{"mode": "distribute"}', '{}')""".update())
        val result = post(app, Some(f.email("admin")), submit(r), fields: _*)
        val doc = Jsoup.parse(contentAsString(result))
        (status(result) === BAD_REQUEST) and
          (doc.getElementById("round-source-preview-again-error").attr(
            "data-key") === RoundSourcePreviewController.BusyKey) and
          (doc.getElementById("round-source-preview-edit-again") must not(beNull)) and
          (doc.getElementById("round-source-preview-again") must not(beNull)) and
          (SourcePreview.latestPreview(r).map(_.id) must beSome(pv))
      }
    }

    "say the change was applied, not replaced, when the list it names was applied" in {
      val files = Unique.pageIds(6)
      testDbAppFaking(Fakes.commons(commons(files))) { app =>
        implicit val f: Built = setUp(files)
        val (open, _) = f.rounds
        val r = open.getId
        require(status(post(app, Some(f.email("admin")), submit(r), listed(f.twoFiles): _*)) == SEE_OTHER)
        val pv = SourcePreview.latestPreview(r).get.id
        DB.localTx(implicit s => Round.updateFilters(r, Round.findById(r).get.copy(minImageSize = Some(5))))
        val fields = againFields(contentAsString(get(app, Some(f.email("admin")), page(r, pv))))
        DB.localTx(implicit s => Round.updateFilters(r, Round.findById(r).get.copy(minImageSize = None)))
        require(status(post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Two files")) == SEE_OTHER)
        val result = post(app, Some(f.email("admin")), submit(r), fields: _*)
        val html = contentAsString(result)
        (memberships(r).map(_._2) === Seq(JobStatus.Done)) and (status(result) === BAD_REQUEST) and
          (html must contain("change was applied")) and (html must not(contain("replaced by a newer preview")))
      }
    }

    "say replaced, not applied, when the list's apply ended out of date and Preview again replaced it" in {
      val files = Unique.pageIds(6)
      testDbAppFaking(Fakes.commons(commons(files))) { app =>
        implicit val f: Built = setUp(files)
        val (open, _) = f.rounds
        val r = open.getId
        require(status(post(app, Some(f.email("admin")), submit(r), listed(f.twoFiles): _*)) == SEE_OTHER)
        val pv = SourcePreview.latestPreview(r).get.id
        outOfDateApply(r, pv)
        val fields = againFields(contentAsString(get(app, Some(f.email("admin")), page(r, pv))))
        // Preview again: a newer preview, the round's one proposed version now its
        require(status(post(app, Some(f.email("admin")), submit(r), fields: _*)) == SEE_OTHER)
        val newer = SourcePreview.latestPreview(r).get.id
        // the same POST again (a second press, a stale tab)
        val result = post(app, Some(f.email("admin")), submit(r), fields: _*)
        val html = contentAsString(result)
        (newer must be_>(pv)) and (status(result) === BAD_REQUEST) and
          (html must contain("list was replaced by a newer preview")) and
          (html must not(contain("change was applied"))) and
          (SourcePreview.latestPreview(r).map(_.id) must beSome(newer))
      }
    }

    "say when a newer preview replaced the list it names: Edit source and filters, not the generic refusal" in {
      val files = Unique.pageIds(6)
      testDbAppFaking(Fakes.commons(commons(files))) { app =>
        implicit val f: Built = setUp(files)
        val (open, _) = f.rounds
        val r = open.getId
        require(status(post(app, Some(f.email("admin")), submit(r), listed(f.twoFiles): _*)) == SEE_OTHER)
        val pv = SourcePreview.latestPreview(r).get.id
        DB.localTx(implicit s => Round.updateFilters(r, Round.findById(r).get.copy(minImageSize = Some(5))))
        val fields = againFields(contentAsString(get(app, Some(f.email("admin")), page(r, pv))))
        // a newer list preview: the round keeps one proposed version, the newer one
        require(status(post(app, Some(f.email("admin")), submit(r), listed(f.title(3)): _*)) == SEE_OTHER)
        val newer = SourcePreview.latestPreview(r).get.id
        val result = post(app, Some(f.email("admin")), submit(r), fields: _*)
        val html = contentAsString(result)
        (status(result) === BAD_REQUEST) and (html must contain("list was replaced by a newer preview")) and
          (html must contain("id=\"round-source-preview-edit-again\"")) and
          (SourcePreview.latestPreview(r).map(_.id) must beSome(newer))
      }
    }
  }

  "the preview page" should {

    "say beside a failed apply's Retry that the tool's administrators can abandon it, with the job, and no " +
      "reference when its failure has none" in {
        testDbApp { app =>
          implicit val f: Built = setUp()
          val (open, _) = f.rounds
          val r = open.getId
          val pv = previewed(app, r)
          val job = DB.localTx(implicit s =>
            sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
          VALUES (${RoundMembershipHandler.Kind}, ${f.contestId}, 'round', $r, 'failed',
            ${s"""{"roundId": $r, "previewJobId": $pv, "action": "source_edit", "voted": "keep", "reason": "Old"}"""},
            '{"phase": "remove", "committed": true}')""".updateAndReturnGeneratedKey())
          val text = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), page(r, pv))))
            .getElementById("round-source-apply-half").text
          (text must contain("Retry it above")) and (text must contain(s"give them job $job.")) and
            (text must not(contain("reference")))
        }
      }

    "show the apply form to the admin, with the counts and no choice preselected; to the organizer read only, without it" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val pv = previewed(app, r)
        val admin = contentAsString(get(app, Some(f.email("admin")), page(r, pv)))
        val organizer = get(app, Some(f.email("organizer")), page(r, pv))
        (admin must contain("id=\"round-source-apply-form\"")) and (admin must contain(apply(r, pv))) and
          (admin must contain("id=\"round-source-apply-unvoted\">2<")) and (admin must contain("data-submit-once")) and
          (admin must contain("maxlength=\"255\"")) and
          (status(organizer) === OK) and (contentAsString(organizer) must not(contain("round-source-apply-form"))) and
          (contentAsString(organizer) must not(contain("round-source-preview-again")))
      }
    }

    "offer Preview again on an out-of-date preview, posting its own filters: a new preview of the same change" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val pv = previewed(app, r)
        DB.localTx(implicit s => Round.updateFilters(r, Round.findById(r).get.copy(minImageSize = Some(5))))
        val html = contentAsString(get(app, Some(f.email("admin")), page(r, pv)))
        val form = Jsoup.parse(html).getElementById("round-source-preview-again")
        val fields = form.select("input[type=hidden]").asScala.map(i => i.attr("name") -> i.attr("value"))
          .filterNot(_._1 == "csrfToken").toSeq
        val again = post(app, Some(f.email("admin")), form.attr("action"), fields: _*)
        // done before the preview is read
        val againCode = status(again)
        val newer = SourcePreview.latestPreview(r).get
        (html must not(contain("id=\"round-source-apply-form\""))) and
          ((againCode, redirectLocation(again)) === (SEE_OTHER, Some(page(r, newer.id)))) and
          (newer.id aka s"the latest preview after posting ${fields.sorted}" must be_>(pv)) and
          (SourcePreview.proposedOf(newer, Round.findById(r).get).minMpx must beSome(1)) and
          (SourcePreview.stateOf(newer).diff.ids(SourcePreview.Category.Unvoted) === Seq(f.p(1), f.p(2)))
      }
    }
    "hold the apply form back once a file it removes as unvoted got a vote: out of date, its reason, Preview again" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val pv = previewed(app, r)
        val juror = User.findByEmail(f.email("juror")).head
        sql"UPDATE vote SET rate = 1 WHERE round_id = $r AND page_id = ${f.p(1)} AND jury_id = ${juror.getId}".update()
        val html = contentAsString(get(app, Some(f.email("admin")), page(r, pv)))
        (html must contain("data-stale=\"round.source.preview.stale.votes\"")) and
          (html must contain("id=\"round-source-preview-again\"")) and
          (html must not(contain("id=\"round-source-apply-form\"")))
      }
    }

    "show an apply that ended out of date: nothing changed, what changed, no Retry, and Preview again, which starts a " +
      "fresh preview; the organizer reads it; the review page's line says not applied" in {
        testDbApp { app =>
          implicit val f: Built = setUp()
          val (open, _) = f.rounds
          val r = open.getId
          val pv = previewed(app, r)
          outOfDateApply(r, pv)
          val before = snapshot(r)
          val html = contentAsString(get(app, Some(f.email("admin")), page(r, pv)))
          val doc = Jsoup.parse(html)
          val form = doc.getElementById("round-source-preview-again")
          val fields = againFields(html)
          val organizer = contentAsString(get(app, Some(f.email("organizer")), page(r, pv)))
          val review = contentAsString(get(app, Some(f.email("organizer")), s"/admin/rounds/$r/files"))
          val again = post(app, Some(f.email("admin")), form.attr("action"), fields: _*)
          val againCode = status(again)
          val newer = SourcePreview.latestPreview(r).get
          (html must contain("id=\"round-source-apply-out-of-date\"")) and
            (html must contain("data-stale=\"round.source.preview.stale.votes\"")) and
            (doc.select(".job-retry, .job-cancel, .job-status").size === 0) and
            (html must not(contain("id=\"round-source-apply-form\""))) and
            (html must not(contain("id=\"round-source-apply-done\""))) and
            (form.attr("action") === submit(r)) and (snapshot(r) === before) and
            (organizer must contain("id=\"round-source-apply-out-of-date\"")) and
            (organizer must not(contain("round-source-preview-again"))) and
            // "Preview again below" only where it is below
            (doc.getElementById("round-source-apply-out-of-date").text must contain(
              "Preview the change again below")) and
            (Jsoup.parse(organizer).getElementById("round-source-apply-out-of-date").text must not(
              contain("below"))) and
            // the Rounds list's jobs column says it, not "Done"
            (Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), s"/admin/rounds?contestId=${f.contestId}")))
              .select(".round-membership-out-of-date").text must contain("not applied: out of date")) and
            (review must contain("not applied, the round had changed since its preview")) and
            ((againCode, redirectLocation(again)) === (SEE_OTHER, Some(page(r, newer.id)))) and
            (newer.id must be_>(pv)) and
            (SourcePreview.proposedOf(newer, Round.findById(r).get).minMpx must beSome(1))
        }
      }

    "not open another account's running preview in place of the admin's own: the form again, saying so; the " +
      "admin's own running one is shown (F22)" in {
        testDbApp { app =>
          implicit val f: Built = setUp()
          val (open, _) = f.rounds
          val r = open.getId
          val root = User.findByEmail(f.email("root")).head
          val admin = User.findByEmail(f.email("admin")).head
          def running(by: Long): Long = DB.localTx(implicit s =>
            sql"""INSERT INTO job (kind, contest_id, subject_type,
          subject_id, dedupe_key, status, params, state, created_by) VALUES (${SourcePreview.Kind}, ${f.contestId}, 'round', $r,
          ${SourcePreview.dedupeKey(r)}, 'running', ${s"""{"roundId": $r}"""}, '{"phase": "members"}', $by)"""
              .updateAndReturnGeneratedKey())
          val others = running(root.getId)
          val refused = post(app, Some(f.email("admin")), submit(r), narrowed: _*)
          val refusedHtml = contentAsString(refused)
          val jobsAfter =
            sql"SELECT COUNT(*) FROM job WHERE kind = ${SourcePreview.Kind} AND subject_id = $r".map(_.int(1)).single()
          DB.localTx(implicit s => sql"DELETE FROM job WHERE id = $others".update())
          val own = running(admin.getId)
          val shown = post(app, Some(f.email("admin")), submit(r), narrowed: _*)
          (status(refused) === BAD_REQUEST) and (refusedHtml must contain("Another preview of round")) and
            (refusedHtml must contain("yours was not started")) and (jobsAfter must beSome(1)) and
            ((status(shown), redirectLocation(shown)) === (SEE_OTHER, Some(page(r, own))))
        }
      }

    "refuse Preview again of an out-of-date apply to an organizer, a juror, an inactive member (403), another " +
      "contest's admin (404); sign-in when signed out; no preview" in {
        testDbApp { app =>
          implicit val f: Built = setUp()
          val (open, _) = f.rounds
          val r = open.getId
          val pv = previewed(app, r)
          outOfDateApply(r, pv)
          val fields = againFields(contentAsString(get(app, Some(f.email("admin")), page(r, pv))))
          val before = snapshot(r)
          def as(email: Option[String]) = status(post(app, email, submit(r), fields: _*))
          (as(Some(f.email("organizer"))) === FORBIDDEN) and (as(Some(f.email("juror"))) === FORBIDDEN) and
            (as(Some(f.email("inactive"))) === FORBIDDEN) and (as(Some(f.email("other-admin"))) === NOT_FOUND) and
            (as(None) === SEE_OTHER) and
            (SourcePreview.latestPreview(r).map(_.id) must beSome(pv)) and (snapshot(r) === before)
        }
      }

    "refuse Preview again of an out-of-date apply without its CSRF token; with it, a fresh preview" in {
      withCsrfApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val sessionToken = token(app)
        def send(path: String, body: Seq[(String, String)]) =
          route(app,
            FakeRequest(POST, path)
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> f.email("admin"), Secured.CurrentContestId -> f.contestId.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(body: _*))
            .get
        status(send(submit(r), narrowed :+ ("csrfToken" -> sessionToken))) === SEE_OTHER
        val pv = SourcePreview.latestPreview(r).get.id
        outOfDateApply(r, pv)
        val fields = againFields(contentAsString(route(app,
          FakeRequest(GET, page(r, pv))
            .withSession(Secured.UserName -> f.email("admin"), Secured.CurrentContestId -> f.contestId.toString,
              "csrfToken" -> sessionToken))
          .get))
        val refused = status(send(submit(r), fields))
        val unchanged = SourcePreview.latestPreview(r).map(_.id)
        (refused === FORBIDDEN) and (unchanged must beSome(pv)) and
          (status(send(submit(r), fields :+ ("csrfToken" -> sessionToken))) === SEE_OTHER) and
          (SourcePreview.latestPreview(r).map(_.id) must beSome(be_>(pv)))
      }
    }
  }

  "Edit source and filters…" should {

    "be File rules' Which files of a distributed round, its own form, for its admin and root, the review page linking it by its header's tab only (D2) [A-37] (task B5)" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        def pages(email: String) = Seq(s"/admin/rounds/$r/files", s"/admin/rounds/$r/rules")
          .map(p => contentAsString(get(app, Some(email), p)))
        val Seq(review, form) = pages(f.email("admin"))
        val Seq(rootReview, rootForm) = pages(f.email("root"))
        // the review page has no "Edit source and filters…" of its own (D2, 2026-12-09): its header's File rules tab, whose
        // Which files section is the form
        val files = Jsoup.parse(form).select(
          s"#round-rules-files[data-mode=open] form#round-form[action^=/admin/rounds/$r/source/preview]"
        )
        (Jsoup.parse(review).getElementById("round-review-source-edit") must beNull) and
          (Jsoup.parse(review).getElementById("round-header-tab-rules").attr("href") === s"/admin/rounds/$r/rules") and
          (files.size === 1) and (Jsoup.parse(form).getElementById("round-filters-source-edit") must beNull) and
          (Jsoup.parse(form).getElementById("round-filters-locked") must beNull) and
          (rootReview must not(contain("round-review-source-edit"))) and
          (rootForm must contain("round-source-preview-submit")) and
          (form must not(contain("/source/edit"))) and
          (form must not(contain("can be changed only while it is waiting for review")))
      }
    }

    "not be offered to an organizer, nor on a round in review or finalized; offered to an admin who is a juror of the " +
      "open round as to the admin (the maintainer, 2026-12-10; was told why not, F26)" in {
        testDbApp { app =>
          implicit val f: Built = setUp()
          val (open, review) = f.rounds
          val r = open.getId
          val organizer = get(app, Some(f.email("organizer")), s"/admin/rounds/$r/files")
          val judgingReview = get(app, Some(f.email("admin-juror")), s"/admin/rounds/$r/files")
          val judgingForm = get(app, Some(f.email("admin-juror")), s"/admin/rounds/$r/rules")
          val adminReview = get(app, Some(f.email("admin")), s"/admin/rounds/$r/files")
          val adminForm = get(app, Some(f.email("admin")), s"/admin/rounds/$r/rules")
          def offers(page: Future[Result]) = Seq("/source/edit", "round-filters-source-edit", "round-rules-files-reason")
            .map(contentAsString(page).contains(_))
          val inReview = get(app, Some(f.email("admin")), s"/admin/rounds/${review.getId}/files")
          // the locked reasons and half-applied notes a page shows (a refusal of the source would be one of them)
          def notes(doc: Future[Result]) =
            Jsoup.parse(contentAsString(doc)).select(".wlx-locked-reason, [id$=-source-half-applied]").asScala.map(
              _.text).toSeq
          // read before the round is finalized below (the requests run on their own threads)
          val judgingNotes = (notes(judgingReview), notes(judgingForm))
          val adminNotes = (notes(adminReview), notes(adminForm))
          // the organizer's and the round in review's pages answered too, before the round is finalized
          status(organizer)
          status(inReview)
          DB.localTx(implicit s => Round.setStatus(r, Round.Status.Finalized, None))
          val finalized = get(app, Some(f.email("admin")), s"/admin/rounds/$r/files")
          (status(organizer) === OK) and (contentAsString(organizer) must not(contain("/source/edit"))) and
            // the admin who is a juror of the open round: offered as the admin, no note of why not (was F26's, task B3's)
            (status(judgingReview) === OK) and (status(judgingForm) === OK) and
            (offers(judgingReview) === offers(adminReview)) and (offers(judgingForm) === offers(adminForm)) and
            (judgingNotes === adminNotes) and
            (status(inReview) === OK) and (contentAsString(inReview) must not(contain("/source/edit"))) and
            (status(finalized) === OK) and (contentAsString(finalized) must not(contain("/source/edit")))
        }
      }

    "not be offered to a series-derived admin without account reach" in {
      testDbApp { app =>
        val root =
          TestData.createAccount(User("Root", Unique.email("root"), None, Set(User.ROOT_ROLE), isRoot = true))
        val seriesId =
          ContestSeries.createSeriesTx(Unique.name("Nepal"), Some("wlm"), Some("Nepal"), None, root.getId)
            .toOption.get
        val thisYear = Year.now().getValue
        val Seq(old, now) = Seq(2019, thisYear).map { y =>
          val c = TestData.insertContest("Wiki Loves Monuments", y, "Nepal")
          ContestSeries.setSeries(c.getId, Some(seriesId), root.getId, None)
          TestDb.setSource(c.getId, Some(s"Images from ${c.name} $y"))
          val imgs =
            Seq(Image(Unique.pageIds(1).head, s"File:C${c.getId}.jpg", None, None, 3000, 2000, Some("12-345-1")))
          addContestFiles(c.getId, imgs)
          c.getId
        }
        val sa = member(Unique.email("series"), "organizer", contestId = now)
        SeriesAdmins.grant(root, seriesId, sa.getId, None, None) must beRight
        TestData.removeMembership(sa.getId, now)
        val juror = member(Unique.email("j"), "jury", contestId = old)
        val rOld = TestRoundServices.roundService().createNewRound(Round(None, 0, Some("Open"), old, active = true),
          Seq(juror.getId)).getId
        def as(path: String) = route(app,
          FakeRequest(GET, path).withSession(Secured.UserName -> sa.email,
            Secured.CurrentContestId -> old.toString).withCSRFToken)
          .get
        val review = as(s"/admin/rounds/$rOld/files")
        val form = as(s"/admin/rounds/$rOld/rules")
        // a preview of the round by root; its apply refused to the series admin, nothing written
        require(status(route(app,
          FakeRequest(POST, submit(rOld)).withSession(Secured.UserName -> root.email,
            Secured.CurrentContestId -> old.toString).withFormUrlEncodedBody(narrowed: _*).withCSRFToken)
          .get) == SEE_OTHER)
        val pv = SourcePreview.latestPreview(rOld).get.id
        val before = snapshot(rOld)
        val applied = status(route(app,
          FakeRequest(POST, apply(rOld, pv)).withSession(Secured.UserName -> sa.email,
            Secured.CurrentContestId -> old.toString).withFormUrlEncodedBody("reason" -> "Series").withCSRFToken)
          .get)
        (status(review) === OK) and (contentAsString(review) must not(contain("/source/edit"))) and
          (contentAsString(form) must not(contain("/source/edit"))) and
          (Seq(FORBIDDEN, NOT_FOUND) must contain(applied)) and (snapshot(rOld) === before) and
          (memberships(rOld) must beEmpty) and
          // what the page shows: File rules with Which files read (its source's row), not as a form ("Preview the change")
          (status(form) === OK) and (contentAsString(form) must contain("id=\"round-rules-row-source\"")) and
          (contentAsString(form) must not(contain("round-source-preview-submit")))
      }
    }
  }

  "the review page's latest change of source and filters" should {

    "link the latest preview, then its apply, for the admin and the organizer (read only), and for an admin who " +
      "judges the open round (the maintainer, 2026-12-10) [O-11]" in {
        testDbApp { app =>
          implicit val f: Built = setUp()
          val (open, _) = f.rounds
          val r = open.getId
          val pv = previewed(app, r)
          val review = s"/admin/rounds/$r/files"
          val previewedLine = contentAsString(get(app, Some(f.email("organizer")), review))
          status(post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Applied"))
          val appliedLine = contentAsString(get(app, Some(f.email("organizer")), review))
          val organizerPage = contentAsString(get(app, Some(f.email("organizer")), page(r, pv)))
          val judging = contentAsString(get(app, Some(f.email("admin-juror")), review))
          (previewedLine must contain("id=\"round-review-source-change\"")) and
            (previewedLine must contain("not applied")) and
            (previewedLine must contain(page(r, pv))) and (appliedLine must contain("applied")) and
            (appliedLine must not(contain("not applied"))) and (appliedLine must contain(page(r, pv))) and
            (organizerPage must contain("id=\"round-source-apply-done\"")) and
            (organizerPage must not(contain("round-source-apply-form"))) and
            (judging must contain("round-review-source-change")) and (judging must contain(page(r, pv))) and
            (appliedLine must not(contain("round-review-source-newer")))
        }
      }

    "link the latest done preview, whatever newer one failed or runs" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val pv = previewed(app, r)
        DB.localTx(implicit s =>
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
          VALUES (${SourcePreview.Kind}, ${f.contestId}, 'round', $r, 'failed', ${s"""{"roundId": $r}"""}, '{"phase": "members"}')"""
            .update())
        val line = Jsoup.parse(contentAsString(get(app, Some(f.email("organizer")), s"/admin/rounds/$r/files")))
          .getElementById("round-review-source-change")
        (line must not(beNull)) and (line.attr("data-preview") === pv.toString)
      }
    }

    "link a change previewed since the apply, not applied, on a line of its own (F24)" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val (open, _) = f.rounds
        val r = open.getId
        val pv = previewed(app, r)
        require(status(post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Applied")) == SEE_OTHER)
        require(status(post(app, Some(f.email("admin")), submit(r),
          narrowed.filterNot(_._1 == "minMpx") :+ ("minMpx" -> "No"): _*)) == SEE_OTHER)
        val newer = SourcePreview.latestPreview(r).get.id
        val doc = Jsoup.parse(contentAsString(get(app, Some(f.email("organizer")), s"/admin/rounds/$r/files")))
        val line = doc.getElementById("round-review-source-newer")
        (newer must be_>(pv)) and
          (doc.getElementById("round-review-source-change").attr("data-preview") === pv.toString) and
          (line must not(beNull)) and (line.text must contain("A newer change of source and filters")) and
          // the review page as its way back (RoundOrigin)
          (line.select("a").attr("href") === page(r, newer) + "?from=review")
      }
    }
  }

  "the apply's \"Also add these files to the contest's files\" (V123, the workflow review's Q7a, Q7b and Q9; on the edit " +
    "page since 2026-12-02)" should {

      /** Commons for a list's lookup: the contest's files and file 7, outside the contest, of the page ids given. */
      def withOutside(files: Seq[Long]) = new FakeCommonsSource(files.zipWithIndex.map { case (id, i) =>
        FakeFile(Image(id, s"File:Image$id.jpg", None, None, 3000, 2000, Some(s"14-101-${i + 1}")))
      })

      /** A list of a contest file and file 7. */
      def withOutsideList(implicit f: Built): String = Seq(f.title(3), f.title(7)).mkString("\n")

      def outsideLinked(implicit f: Built): Boolean =
        sql"""SELECT 1 FROM category_members cm JOIN contest_jury c ON c.category_id = cm.category_id
            WHERE c.id = ${f.contestId} AND cm.page_id = ${f.p(7)}""".map(_.int(1)).single().isDefined

      /** The edit page's box as a File list posts it (the page had the box), and its "Yes, add them". */
      def box(on: Boolean, confirmed: Boolean = false): Seq[(String, String)] =
        Seq(RoundSourcePreviewController.ToContestShownField -> "true") ++
          (if (on) Seq("listToContest" -> "true") else Nil) ++ (if (confirmed) Seq("listToContestConfirmed" -> "true")
                                                                else Nil)

      /** A list's preview of `list` with the box: its job's id. */
      def listPreview(app: Application, r: Long, list: String, toContest: Seq[(String, String)])(implicit
          f: Built): Long = {
        require(status(post(app, Some(f.email("admin")), submit(r), listed(list) ++ toContest: _*)) == SEE_OTHER)
        SourcePreview.latestPreview(r).get.id
      }

      "not be on the apply form: the preview page shows it as part of the change, for a list, not for another source" in {
        val files = Unique.pageIds(7)
        testDbAppFaking(Fakes.commons(withOutside(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val r = open.getId
          val all = previewed(app, r)
          val pv = listPreview(app, r, f.twoFiles, box(on = false))
          val listPage = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), page(r, pv))))
          val allPage = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), page(r, all))))
          (listPage.select("#round-source-apply-form").size === 1) and
            (listPage.select(
              "#round-source-apply-to-contest, input[name=alsoToContest], #alsoToContestConfirmed").isEmpty must beTrue) and
            (listPage.select("#round-source-preview-to-contest td").asScala.map(_.text) === Seq("No", "No")) and
            (allPage.select("#round-source-preview-to-contest").size === 0)
        }
      }

      "turned on without \u201cYes, add them\u201d, refuse the preview (400, its message at the box); nothing queued or written" in {
        val files = Unique.pageIds(7)
        testDbAppFaking(Fakes.commons(withOutside(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val r = open.getId
          val before = snapshot(r)
          val response = post(app, Some(f.email("admin")), submit(r), listed(withOutsideList) ++ box(on = true): _*)
          val html = Jsoup.parse(contentAsString(response))
          (status(response) === BAD_REQUEST) and (html.select("#listToContestConfirmed-error").size === 1) and
            (html.select("#listToContestConfirmed").attr("aria-invalid") === "true") and
            (SourcePreview.latestPreview(r) must beNone) and
            (snapshot(r) === before) and
            (Round.findById(r).map(_.alsoToContest) must beSome(false)) and (outsideLinked must beFalse)
        }
      }

      "turned on and confirmed on the edit page, be saved by the apply, its search linking the round's file from outside the contest" in {
        val files = Unique.pageIds(7)
        testDbAppFaking(Fakes.commons(withOutside(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val r = open.getId
          val pv = listPreview(app, r, withOutsideList, box(on = true, confirmed = true))
          val code = status(post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Outside"))
          val logged =
            sql"""SELECT detail FROM contest_change WHERE detail LIKE '%source_edit%' AND contest_id = ${f.contestId}
          ORDER BY id DESC LIMIT 1""".map(_.string(1)).single()
          (code === SEE_OTHER) and (memberships(r).map(_._2) === Seq(JobStatus.Done)) and
            (Round.findById(r).map(_.alsoToContest) must beSome(true)) and
            (logged must beSome(contain("alsoToContest"))) and
            (outsideLinked must beTrue)
        }
      }

      "turned on by a change that adds no file, link the round's files already in it by the follow-up search (Q7b)" in {
        val files = Unique.pageIds(7)
        testDbAppFaking(Fakes.commons(withOutside(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val r = open.getId
          // file 7 taken by a first change, the box unticked: the round's only
          val first = listPreview(app, r, withOutsideList, box(on = false))
          require(status(post(app, Some(f.email("admin")), apply(r, first), "reason" -> "Outside")) == SEE_OTHER)
          val before = outsideLinked
          // the same list again: nothing added or removed, the box ticked and confirmed
          val again = JobJdbc.findById(listPreview(app, r, withOutsideList, box(on = true, confirmed = true))).get
          val code = status(post(app, Some(f.email("admin")), apply(r, again.id), "reason" -> "Add them"))
          (before must beFalse) and (SourcePreview.stateOf(again).diff.count(SourcePreview.Category.Added) === 0) and
            (code === SEE_OTHER) and (memberships(r).map(_._2) === Seq(JobStatus.Done, JobStatus.Done)) and
            (Round.findById(r).map(_.alsoToContest) must beSome(true)) and (outsideLinked must beTrue)
        }
      }

      "turned on for a round with no juror, end its follow-up search with no distribute to refuse (CodeRabbit on #275)" in {
        val files = Unique.pageIds(7)
        testDbAppFaking(Fakes.commons(withOutside(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val r = open.getId
          sql"DELETE FROM round_user WHERE round_id = $r".update()
          val pv = JobJdbc.findById(listPreview(app, r, f.twoFiles, box(on = true, confirmed = true))).get
          val code = status(post(app, Some(f.email("admin")), apply(r, pv.id), "reason" -> "Link them"))
          val fills = sql"""SELECT status, JSON_VALUE(params, '$$.mode') FROM job
          WHERE kind = ${RoundDistributionHandler.Kind} AND subject_id = $r AND id > ${pv.id} ORDER BY id"""
            .map(rs => rs.string(1) -> rs.string(2)).list()
          (SourcePreview.stateOf(pv).diff.count(SourcePreview.Category.Added) === 0) and (code === SEE_OTHER) and
            (memberships(r).map(_._2) === Seq(JobStatus.Done)) and
            (Round.findById(r).map(_.alsoToContest) must beSome(true)) and
            // its follow-up fill only, done: no distribute queued after it
            (fills === List(JobStatus.Done -> RoundDistributionHandler.Mode.Fill))
        }
      }

      "be kept on by the apply of a list preview posted without the box (an older page)" in {
        val files = Unique.pageIds(7)
        testDbAppFaking(Fakes.commons(withOutside(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val r = open.getId
          DB.localTx(implicit s => Round.setAlsoToContest(r, alsoToContest = true))
          val pv = listPreview(app, r, f.twoFiles, Nil)
          val code = status(post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Two files"))
          // the running round's Which files has it in its own form, ticked as the round has it (task B5)
          val form = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), s"/admin/rounds/$r/rules")))
          val organizer = Jsoup.parse(contentAsString(get(app, Some(f.email("organizer")), page(r, pv))))
          (code === SEE_OTHER) and (memberships(r).map(_._2) === Seq(JobStatus.Done)) and
            (Round.findById(r).map(_.alsoToContest) must beSome(true)) and
            (form.select("#round-rules-files form#round-form input[name=listToContest][checked]").size === 1) and
            (organizer.select("#round-source-preview-to-contest td").asScala.map(_.text) === Seq("Yes", "Yes"))
        }
      }

      "be kept as the round has it by an older preview job without the value (from before 2026-12-02)" in {
        val files = Unique.pageIds(7)
        testDbAppFaking(Fakes.commons(withOutside(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val r = open.getId
          DB.localTx(implicit s => Round.setAlsoToContest(r, alsoToContest = true))
          val pv = listPreview(app, r, f.twoFiles, box(on = false))
          // a job queued before the box moved: none of its params
          sql"""UPDATE job SET params = JSON_REMOVE(params, '$$.alsoToContest',
          '$$.alsoToContestConfirmed', '$$.baseAlsoToContest') WHERE id = $pv""".update()
          val code = status(post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Two files"))
          (SourcePreview.toContestOf(JobJdbc.findById(pv).get) must beNone) and (code === SEE_OTHER) and
            (memberships(r).map(_._2) === Seq(JobStatus.Done)) and
            (Round.findById(r).map(_.alsoToContest) must beSome(true))
        }
      }

      "refuse the apply of a preview carrying it on unconfirmed once the round has it off (409); nothing written" in {
        val files = Unique.pageIds(7)
        testDbAppFaking(Fakes.commons(withOutside(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val r = open.getId
          DB.localTx(implicit s => Round.setAlsoToContest(r, alsoToContest = true))
          // on when previewed: no confirmation asked
          val pv = listPreview(app, r, f.twoFiles, box(on = true))
          DB.localTx(implicit s => Round.setAlsoToContest(r, alsoToContest = false))
          val before = snapshot(r)
          val code = status(post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "Two files"))
          (SourcePreview.toContestOf(JobJdbc.findById(pv).get) must beSome(
            SourcePreview.ToContest(on = true, confirmed = false))) and
            (code === CONFLICT) and (memberships(r) must beEmpty) and (snapshot(r) === before) and
            (Round.findById(r).map(_.alsoToContest) must beSome(false))
        }
      }

      "say nothing would be added, and ask no confirmation, for a contest whose files are a shared category" in {
        val files = Unique.pageIds(7)
        testDbAppFaking(Fakes.commons(withOutside(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val r = open.getId
          val shared = {
            val id =
              sql"INSERT INTO category (title) VALUES (${Unique.name("Category:Shared")})".updateAndReturnGeneratedKey()
            sql"INSERT INTO category_members (category_id, page_id) VALUES ($id, ${f.p(1)})".update()
            id
          }
          Seq(f.contestId, f.otherContest.getId).foreach(TestData.setContestCategory(_, shared))
          val html = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), s"/admin/rounds/$r/rules")))
          val pv = listPreview(app, r, f.twoFiles, box(on = true))
          (html.select("input[name=listToContest]").size === 1) and
            (html.select("#listToContest-shared").size === 1) and
            (html.select("#listToContestConfirmed").isEmpty must beTrue) and
            (SourcePreview.toContestOf(JobJdbc.findById(pv).get).map(_.on) must beSome(true))
        }
      }

      "send a signed-out POST to sign in; nothing written" in {
        val files = Unique.pageIds(7)
        testDbAppFaking(Fakes.commons(withOutside(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val r = open.getId
          val pv = listPreview(app, r, f.twoFiles, box(on = true, confirmed = true))
          val before = snapshot(r)
          val code = status(post(app, None, apply(r, pv), "reason" -> "No"))
          (code === SEE_OTHER) and (snapshot(r) === before) and
            (Round.findById(r).map(_.alsoToContest) must beSome(false))
        }
      }

      "be turned off by a source that isn't a list, whatever is posted" in {
        val files = Unique.pageIds(7)
        testDbAppFaking(Fakes.commons(withOutside(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val r = open.getId
          DB.localTx(implicit s => Round.setAlsoToContest(r, alsoToContest = true))
          val pv = previewed(app, r)
          val html = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), page(r, pv))))
          val code =
            status(post(app, Some(f.email("admin")), apply(r, pv), "reason" -> "All files", "alsoToContest" -> "true"))
          (html.select("#round-source-preview-to-contest td").asScala.map(_.text) === Seq("Yes", "No")) and
            (code === SEE_OTHER) and (Round.findById(r).map(_.alsoToContest) must beSome(false))
        }
      }

      "not be changed by an organizer or another contest's admin (403, 404), on the edit page or the apply; nothing written" in {
        val files = Unique.pageIds(7)
        testDbAppFaking(Fakes.commons(withOutside(files))) { app =>
          implicit val f: Built = setUp(files)
          val (open, _) = f.rounds
          val r = open.getId
          val pv = listPreview(app, r, f.twoFiles, box(on = false))
          val before = snapshot(r)
          val previewsBefore = SourcePreview.latestPreview(r).map(_.id)
          def as(email: String) = status(post(app, Some(email), apply(r, pv), "reason" -> "No"))
          def previewAs(email: String) =
            status(post(app, Some(email), submit(r), listed(f.twoFiles) ++ box(on = true, confirmed = true): _*))
          (as(f.email("organizer")) === FORBIDDEN) and (as(f.email("other-admin")) === NOT_FOUND) and
            (as(f.email("juror")) === FORBIDDEN) and (as(f.email("inactive")) === FORBIDDEN) and
            (previewAs(f.email("organizer")) === FORBIDDEN) and (previewAs(
              f.email("other-admin")) === NOT_FOUND) and
            (previewAs(f.email("juror")) === FORBIDDEN) and (previewAs(f.email("inactive")) === FORBIDDEN) and
            (SourcePreview.latestPreview(r).map(_.id) === previewsBefore) and
            (snapshot(r) === before) and (Round.findById(r).map(_.alsoToContest) must beSome(false))
        }
      }
    }
}
