package controllers
package round

import db.scalikejdbc.{Round, RoundImageJdbc, RoundUser, User, WriteTx}
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import play.api.Application
import play.api.libs.json.Json
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.distribution.RoundDistributionHandler
import services.jobs.{JobJdbc, NewJob}
import testkit.AppDbSpec
import testkit.TestData

import scala.concurrent.Future

/** A round not yet distributed to its jurors has no Start on the Rounds page: its state instead,
  * and, being set up (UI-path plan §4 step 1), its step's action: waiting in review with its files
  * matched, "Step 3 of 3: choose jurors" and a link to its jurors form, where it is
  * distributed; with none matched or its files being matched, "… step 2 of 3: check the files" and its
  * review page. A start posted
  * anyway is refused with a message that says why (in review: not distributed; a job running:
  * being distributed or selected; a creation that didn't finish), and nothing changes. An open or
  * stopped round keeps its Start/Stop. The Rounds page and the start are for the contest's admins
  * only: an organizer is refused both.
  */
class RoundStartBlockSpec extends AppDbSpec {

  private case class Fixture(contestId: Long, admin: User, organizer: User)

  private def fixture(): Fixture = {
    val contest = TestData.insertContest(None, "WLE", 2024, "Serbia")
    val admin = TestData.createAccount(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
    val organizer = TestData.createAccount(User("Org", "org@example.com", None, Set("organizer"), contestId = contest.id))
    Fixture(contest.getId, admin, organizer)
  }

  /** A round held in review (P3): filled, `paused`, still `distributing`. */
  private def inReview(f: Fixture, number: Int): Round =
    TestData.insertRound(Round(None, number, Some(s"Round $number"), contestId = f.contestId, active = false,
      distributing = true, status = Some(Round.Status.Paused)))

  /** A round being created: `draft`, `distributing`. */
  private def draft(f: Fixture, number: Int): Round =
    TestData.insertRound(Round(None, number, Some(s"Round $number"), contestId = f.contestId, active = false,
      distributing = true, status = Some(Round.Status.Draft)))

  /** A creation whose job was cancelled (RoundDistributionHandler.onCancelled): `cancelled`, `distributing`. */
  private def cancelled(f: Fixture, number: Int): Round =
    TestData.insertRound(Round(None, number, Some(s"Round $number"), contestId = f.contestId, active = false,
      distributing = true, status = Some(Round.Status.Cancelled)))

  /** A job of `round` ended with `status` (failed, cancelled). */
  private def endedJob(f: Fixture, round: Round, status: String): Long = {
    val id = job(f, round, "mode" -> RoundDistributionHandler.Mode.Fill, "distributeAfter" -> true)
    scalikejdbc.DB.autoCommit { implicit s =>
      scalikejdbc.SQL("UPDATE job SET status = ? WHERE id = ?").bind(status, id).update.apply()
    }
    id
  }

  /** A queued round_distribution job of `round` (never run here). */
  private def job(f: Fixture, round: Round, params: (String, play.api.libs.json.Json.JsValueWrapper)*): Long =
    JobJdbc.insert(
      NewJob(RoundDistributionHandler.Kind, contestId = Some(f.contestId),
        subjectType = Some(RoundDistributionHandler.SubjectType), subjectId = round.id,
        dedupeKey = Some(RoundDistributionHandler.dedupeKey(round.getId)), params = Json.obj(params: _*)),
      owner = None)(scalikejdbc.AutoSession)

  /** `round`'s files matched: `in` it, as its fill leaves them (two of the contest's files). */
  private def matched(round: Round): Unit = {
    if (db.scalikejdbc.ImageJdbc.findById(1L).isEmpty)
      TestData.insertImages(Seq(1L, 2L).map(i => Image(i, s"File:Image$i.jpg", None, None, 1000, 800, None)))
    WriteTx.write { implicit s =>
      Round.lock(Seq(round.getId))
      RoundImageJdbc.addFilled(round.getId, Seq(1L, 2L), RoundImageJdbc.Origin.Manual)
    }
  }

  private def roundsPage(app: Application, f: Fixture, user: User): Future[Result] =
    route(app,
      FakeRequest(GET, s"/admin/rounds?contestId=${f.contestId}")
        .withSession(Secured.UserName -> user.email).withCSRFToken)
      .get

  private def setRound(app: Application, user: User, round: Round, active: Boolean): Future[Result] =
    route(app,
      FakeRequest(POST, "/admin/setround")
        .withSession(Secured.UserName -> user.email, Secured.CurrentContestId -> round.contestId.toString)
        .withFormUrlEncodedBody("currentId" -> round.getId.toString, "setActive" -> active.toString)
        .withCSRFToken)
      .get

  private def row(html: String, round: Round) =
    Jsoup.parse(html).select(s"tr.round-row[data-round=${round.getId}]").first()

  private def stateOf(html: String, round: Round): Option[(String, String)] =
    Option(row(html, round).selectFirst(".wlx-round-start-state")).map(e => e.attr("data-state") -> e.text())

  private def hasStart(html: String, round: Round): Boolean =
    !row(html, round).select(s"#set-active-form-${round.getId}").isEmpty

  "the Rounds page" should {
    "show a round in review with its files matched at step 3, with no Start and a link to its jurors form" in {
      testDbApp { implicit app =>
        val f = fixture()
        val review = inReview(f, 2)
        matched(review)
        val html = contentAsString(roundsPage(app, f, f.admin))
        val link = row(html, review).selectFirst("a.round-start-distribute")
        // one next step to its jurors page per row: its name and its menu's step 3 lead there too (design D, step 6); the
        // review block keeps the count of its matching files, as text: the menu's Matching files leads there (one way to
        // each page)
        val jurors = s"a[href='/admin/rounds/${review.getId}/jurors']"
        val distributes = row(html, review).select(s"$jurors:not(.round-name-link):not(.dropdown-item)")

        (hasStart(html, review) must beFalse) and
          (stateOf(html, review) must beSome("not.distributed" -> "Step 3 of 3: choose jurors")) and
          (row(html, review).selectFirst(".wlx-round-start-state").attr("data-step") === "3") and
          (link.attr("href") === s"/admin/rounds/${review.getId}/jurors") and
          (link.text() === "Next: jurors and voting") and
          // the state wraps in its cell, the button on a line of its own under it (the maintainer, 2026-12-02)
          (row(html, review).select(
            "> td.wlx-round-active-state > .wlx-round-start-state + .wlx-round-next-step > a.round-start-distribute")
            .size() === 1) and
          (distributes.size() === 1) and
          (row(html, review).select(s"$jurors.round-name-link").size() === 1) and
          (row(html, review).select(s".round-tabs-menu li[data-tab=jurors] > $jurors").size() === 1) and
          (row(html, review).select(s"#round-review-${review.getId} a").size() === 0) and
          (row(html, review).select(s"#round-review-${review.getId}").text === "Matching files: 2") and
          (row(html, review).select(s".round-tabs-menu li[data-tab=files] > a").attr(
            "href") === s"/admin/rounds/${review.getId}/files") and
          (html must not(contain("waiting for distribution")))
      }
    }

    "show a round in review with no file matched, or its files being matched, at step 2, with its review page" in {
      testDbApp { implicit app =>
        val f = fixture()
        val none = inReview(f, 1)
        val selecting = draft(f, 2)
        job(f, selecting, "mode" -> RoundDistributionHandler.Mode.Fill, "distributeAfter" -> false)
        val html = contentAsString(roundsPage(app, f, f.admin))
        def check(r: Round) = row(html, r).selectFirst("a.round-start-check-files")

        foreach(Seq(none -> "not.distributed", selecting -> "selecting")) { case (r, state) =>
          (hasStart(html, r) must beFalse) and
            (stateOf(html, r) must beSome(state -> "Step 2 of 3: check the files")) and
            (check(r).attr("href") === s"/admin/rounds/${r.getId}/files") and
            (check(r).text() === "Next: matching files") and
            (row(html, r).select("a.round-start-distribute").isEmpty must beTrue) and
            // (and its source line, a link to Matching files too since design D's step 4, task 7; its name and its menu's
            // Matching files since design D's step 6)
            (row(html, r).select(
              s"a[href='/admin/rounds/${r.getId}/files']:not(.round-source-link):not(.round-name-link):not(.dropdown-item)").size() === 1) and
            (row(html, r).select("a.round-source-link").size() === 1)
        }
      }
    }

    "show a running distribution, a selection for review, a failed, a cancelled and an unfinished creation each as such" in {
      testDbApp { implicit app =>
        val f = fixture()
        val distributing = inReview(f, 1)
        job(f, distributing, "mode" -> RoundDistributionHandler.Mode.Distribute)
        val selecting = draft(f, 2)
        job(f, selecting, "mode" -> RoundDistributionHandler.Mode.Fill, "distributeAfter" -> false)
        val distributeAfter = draft(f, 3)
        job(f, distributeAfter, "mode" -> RoundDistributionHandler.Mode.Fill, "distributeAfter" -> true)
        val failed = draft(f, 4)
        endedJob(f, failed, "failed")
        val cancelledOne = cancelled(f, 5)
        endedJob(f, cancelledOne, "cancelled")
        val unfinished = draft(f, 6)
        val html = contentAsString(roundsPage(app, f, f.admin))

        (Seq(distributing, selecting, distributeAfter, failed, cancelledOne, unfinished).map(hasStart(html, _)) ===
          Seq.fill(6)(false)) and
          (stateOf(html, cancelledOne) must beSome("cancelled" -> "Not started – its creation was cancelled")) and
          (stateOf(html, failed) must beSome("failed" -> "Not started – its distribution failed")) and
          (stateOf(html, unfinished).map(_._1) must beSome("incomplete")) and
          (stateOf(html, distributing) must beSome(
            "distributing" -> "Its files are being distributed. The round starts by itself when done.")) and
          (stateOf(html, selecting).map(_._1) must beSome("selecting")) and
          (stateOf(html, distributeAfter).map(_._1) must beSome("distributing")) and
          (row(html, distributing).select("a.round-start-distribute").isEmpty must beTrue)
      }
    }

    "keep Start and Stop for a stopped and an open round" in {
      testDbApp { implicit app =>
        val f = fixture()
        val open = TestData.insertRound(Round(None, 1, Some("Open"), contestId = f.contestId, active = true))
        val stopped = TestData.insertRound(Round(None, 2, Some("Stopped"), contestId = f.contestId, active = false))
        val html = contentAsString(roundsPage(app, f, f.admin))

        (hasStart(html, open) must beTrue) and (hasStart(html, stopped) must beTrue) and
          (stateOf(html, open) must beNone) and (stateOf(html, stopped) must beNone) and
          (row(html, open).select(s"#setActive-${open.getId}").attr("value") === "false") and
          (row(html, stopped).select(s"#setActive-${stopped.getId}").attr("value") === "true")
      }
    }

    "be refused to an organizer" in {
      testDbApp { implicit app =>
        val f = fixture()
        inReview(f, 1)
        status(roundsPage(app, f, f.organizer)) === FORBIDDEN
      }
    }
  }

  "starting a round" should {
    def unchanged(round: Round) = {
      val now = Round.findById(round.getId).get
      (now.active must beFalse) and (now.distributing must beTrue) and (now.status === round.status)
    }

    "refuse a round in review: not distributed to its jurors yet, nothing changed" in {
      testDbApp { implicit app =>
        val f = fixture()
        val review = inReview(f, 2)
        val result = setRound(app, f.admin, review, active = true)

        (status(result) === SEE_OTHER) and
          (flash(result).get("error") must beSome(
            "Round “Round 2” hasn't been distributed to jurors yet: it is still being set up. Its row shows the next " +
              "step: “Next: matching files”, then “Next: jurors and voting”.")) and
          unchanged(review)
      }
    }

    "refuse a running distribution, a selection for review, a failed, a cancelled and an unfinished creation each with its own message" in {
      testDbApp { implicit app =>
        val f = fixture()
        val distributing = inReview(f, 1)
        job(f, distributing, "mode" -> RoundDistributionHandler.Mode.Distribute)
        val selecting = draft(f, 2)
        job(f, selecting, "mode" -> RoundDistributionHandler.Mode.Fill, "distributeAfter" -> false)
        val failed = draft(f, 3)
        endedJob(f, failed, "failed")
        val cancelledOne = cancelled(f, 4)
        endedJob(f, cancelledOne, "cancelled")
        // with a juror, so the round form's "Distribute new files" isn't read only
        val juror =
          TestData.createAccount(User("Juror", "juror@example.com", None, Set("jury"), contestId = Some(f.contestId)))
        TestData.addRoundUsers(cancelledOne, Seq(RoundUser(cancelledOne.getId, juror.getId, "jury", active = true)))
        val unfinished = draft(f, 5)
        val cancelledNoJurors = cancelled(f, 6)
        endedJob(f, cancelledNoJurors, "cancelled")
        def error(r: Round) = flash(setRound(app, f.admin, r, active = true)).get("error")

        (error(distributing) must beSome(
          "Round “Round 1” can't be started yet: its files are still being distributed. " +
            "It starts by itself once its distribution has finished.")) and
          (error(selecting) must beSome(contain("its files are still being selected for review"))) and
          (error(failed) must beSome(
            "Round “Round 3” can't be started: its distribution failed. Retry its job in its row.")) and
          // no Retry for a cancelled job: the round form's "Distribute new files" reinstates it
          (error(cancelledOne) must beSome(
            "Round “Round 4” can't be started: its creation was cancelled. To create it after all, edit the round, " +
              "tick “Distribute new files” and save.")) and
          (error(cancelledOne) must beSome(not(contain("Retry")))) and
          // no jurors: the form's box is read only; meant to be distributed after its fill, nothing finishes
          // it (a new round instead); meant for review, "Find the matching files again" does (#194)
          (error(cancelledNoJurors) must beSome(
            "Round “Round 6” can't be started: its setup was cancelled before it had jurors, and it was meant to be " +
              "distributed right after its files were found, which needs jurors. Set up a new round instead.")) and
          (error(unfinished) must beSome(contain("its setup didn't finish, and it has no jurors yet. " +
            "Use “Find the matching files again” in its row"))) and
          (error(unfinished) must beSome(not(contain("Retry")))) and
          unchanged(distributing) and unchanged(selecting) and unchanged(failed) and unchanged(cancelledOne) and
          unchanged(unfinished) and unchanged(cancelledNoJurors)
      }
    }

    "start a stopped round and stop an open one as before" in {
      testDbApp { implicit app =>
        val f = fixture()
        val open = TestData.insertRound(Round(None, 1, Some("Open"), contestId = f.contestId, active = true))
        val stopped = TestData.insertRound(Round(None, 2, Some("Stopped"), contestId = f.contestId, active = false))
        val stop = setRound(app, f.admin, open, active = false)
        val start = setRound(app, f.admin, stopped, active = true)

        (status(stop) === SEE_OTHER) and (status(start) === SEE_OTHER) and
          (flash(start).get("error") must beNone) and
          (Round.findById(open.getId).map(_.active) must beSome(false)) and
          (Round.findById(stopped.getId).map(_.active) must beSome(true))
      }
    }

    "refuse a stopped round of a retired contest as retired (refused by the update, the round read again)" in {
      testDbApp { implicit app =>
        val f = fixture()
        val stopped = TestData.insertRound(Round(None, 2, Some("Stopped"), contestId = f.contestId, active = false))
        scalikejdbc.DB.autoCommit { implicit s =>
          scalikejdbc.SQL("UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ?").bind(f.contestId).update.apply()
        }
        val root = TestData.createAccount(User("Root", "root@example.com", None, Set(User.ROOT_ROLE), isRoot = true))
        val result = setRound(app, root, stopped, active = true)

        (status(result) === SEE_OTHER) and
          (flash(result).get("error") must beSome("Round “Stopped” can't be started: its contest is retired.")) and
          (Round.findById(stopped.getId).map(_.active) must beSome(false))
      }
    }

    "be refused to an organizer, a round in review left as it was" in {
      testDbApp { implicit app =>
        val f = fixture()
        val review = inReview(f, 2)
        (status(setRound(app, f.organizer, review, active = true)) === FORBIDDEN) and unchanged(review)
      }
    }
  }

  "a round in review whose latest job didn't finish" should {

    /** A job of `round` queued from its review (a re-apply of its filters, or its distribute), ended with `status`. */
    def endedReviewJob(f: Fixture, round: Round, status: String,
        params: (String, play.api.libs.json.Json.JsValueWrapper)*) = {
      val id = job(f, round, params: _*)
      scalikejdbc.DB.autoCommit { implicit s =>
        scalikejdbc.SQL("UPDATE job SET status = ? WHERE id = ?").bind(status, id).update.apply()
      }
    }
    def unchanged(round: Round) = {
      val now = Round.findById(round.getId).get
      (now.active must beFalse) and (now.distributing must beTrue) and (now.status === round.status)
    }
    val reapply = Seq[(String, play.api.libs.json.Json.JsValueWrapper)]("mode" -> RoundDistributionHandler.Mode.Fill,
      "distributeAfter" -> false, "fromReview" -> true, "reapply" -> true)

    "show a failed or cancelled re-apply at step 2 with Next: file rules, a failed or cancelled distribute at step 3 with Distribute (CodeRabbit #192)" in {
      testDbApp { implicit app =>
        val f = fixture()
        val failedReapply = inReview(f, 1)
        endedReviewJob(f, failedReapply, "failed", reapply: _*)
        // a failed distribute: the review's Distribute distributes it again (RoundService.reviewJury refuses
        // only an unfinished re-apply)
        val failedDistribute = inReview(f, 2)
        matched(failedDistribute)
        endedReviewJob(f, failedDistribute, "failed", "mode" -> RoundDistributionHandler.Mode.Distribute)
        val cancelledReapply = inReview(f, 3)
        endedReviewJob(f, cancelledReapply, "cancelled", reapply: _*)
        // a cancelled distribute leaves the round in review, its jurors form distributing it again
        val cancelledDistribute = inReview(f, 4)
        matched(cancelledDistribute)
        endedReviewJob(f, cancelledDistribute, "cancelled", "mode" -> RoundDistributionHandler.Mode.Distribute)
        val all = Seq(failedReapply, failedDistribute, cancelledReapply, cancelledDistribute)
        val html = contentAsString(roundsPage(app, f, f.admin))
        def distribute(r: Round) = !row(html, r).select("a.round-start-distribute").isEmpty
        def settings(r: Round) = Option(row(html, r).selectFirst("a.round-start-settings")).map(_.attr("href"))

        (all.map(hasStart(html, _)) === Seq.fill(4)(false)) and
          (stateOf(html, failedReapply) must beSome(
            "reapply.failed" -> "Step 2 of 3: re-applying its filters failed")) and
          (stateOf(html, cancelledReapply) must beSome(
            "reapply.cancelled" -> "Step 2 of 3: re-applying its filters was cancelled")) and
          (stateOf(html, failedDistribute) must beSome("not.distributed" -> "Step 3 of 3: choose jurors")) and
          (stateOf(html, cancelledDistribute) must beSome("not.distributed" -> "Step 3 of 3: choose jurors")) and
          (all.map(distribute) === Seq(false, true, false, true)) and
          (settings(failedReapply) must beSome(contain(s"/admin/rounds/${failedReapply.getId}/rules"))) and
          (settings(cancelledReapply) must beSome(contain(s"/admin/rounds/${cancelledReapply.getId}/rules"))) and
          // its next step named as the page it opens, as "Next: jurors and voting" (design D, step 6, question C3)
          (row(html, failedReapply).selectFirst("a.round-start-settings").text === "Next: file rules") and
          // a failed job's Retry in its row
          (row(html, failedReapply).select(".job-status[data-status=failed] form.job-retry").size === 1)
      }
    }

    "refuse a start of a failed re-apply with its Retry and of a cancelled one with a re-apply, nothing changed" in {
      testDbApp { implicit app =>
        val f = fixture()
        val failedReapply = inReview(f, 1)
        endedReviewJob(f, failedReapply, "failed", reapply: _*)
        val cancelledReapply = inReview(f, 2)
        endedReviewJob(f, cancelledReapply, "cancelled", reapply: _*)
        def error(r: Round) = flash(setRound(app, f.admin, r, active = true)).get("error")

        (error(failedReapply) must beSome(
          "Round “Round 1” can't be started: re-applying its filters failed, so its files are only partly selected. " +
            "Retry its job in its row, or edit the round and re-apply its filters, then choose its jurors and distribute it.")) and
          (error(cancelledReapply) must beSome(
            "Round “Round 2” can't be started: re-applying its filters was cancelled, so its files are only partly " +
              "selected. Edit the round and re-apply its filters, then choose its jurors and distribute it.")) and
          unchanged(failedReapply) and unchanged(cancelledReapply)
      }
    }
  }
}
