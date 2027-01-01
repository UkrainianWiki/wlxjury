package controllers
package round.source

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.FormElement
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.RoundService
import services.TestRoundServices
import services.distribution.RoundJobGate
import services.distribution.{RoundDistributionHandler, RoundMembershipHandler}
import services.jobs.{JobJdbc, JobStatus}
import services.series.{ContestSeries, SeriesAdmins}
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.SignIn._
import testkit.TestData
import testkit.TestData.{addContestFiles, member}
import testkit.{AuthzCast, RulesSection, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.AverageRule
import ua.org.wikimedia.wlx.jury.Image

import java.time.Year
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Root's Abandon of a source edit failed after saving its change (R4, the maintainer's decision of 2026-11-30;
  * [[RoundMembershipJobController]]) through the router: root succeeds; refused to the round's contest's admin,
  * another contest's admin, an organizer, a juror, an inactive membership and a series-derived admin (403), signed
  * out sent to sign in, without its CSRF token 403; a job of another kind 404, a running job, one failed before its
  * change was saved and an empty or too long reason refused, nothing written. The Rounds page offers it to root only,
  * beside such a job only; the entry reads "change of files abandoned" on the round's statistics and in the contest's
  * change log (review F18). And a half-applied round's form (decision Q2): a change of what its Retry reads (leaving
  * out conflicts of interest, a re-apply) refused with the key, nothing saved; its name saved, its "Distribute new
  * files" refused with the key after the save.
  */
class RoundMembershipAbandonSpec extends ScopedAppDbSpec {

  private val thisYear = Year.now().getValue

  private final case class Fixture(contest: Long, other: Long, round: Round, root: User, seriesAdmin: User,
      cast: AuthzCast)

  /** A contest of a series with six files and a distributed round; its admin, organizer, juror and a member with
    * no role; another contest's admin; root; a series admin whose grant reaches the contest (no real row).
    */
  private def setUp(): Fixture = {
    val root = TestData.createAccount(User("Root", Unique.email("root"), None, Set(User.ROOT_ROLE), isRoot = true))
    val seriesId = ContestSeries.createSeriesTx(Unique.name("Nepal"), Some("wlm"), Some("Nepal"), None, root.getId)
      .toOption.get
    val contest = TestData.insertContest("Wiki Loves Monuments", thisYear, "Nepal")
    val c = contest.getId
    ContestSeries.setSeries(c, Some(seriesId), root.getId, None)
    TestDb.setSource(c, Some(s"Images from ${contest.name} $thisYear"))
    val imgs = Unique.pageIds(6).zipWithIndex.map { case (id, i) =>
      Image(id, s"File:C$c-${i + 1}.jpg", None, None, 3000, 2000, Some(s"12-345-${i + 1}"))
    }
    addContestFiles(c, imgs)
    val other = newContest().getId
    val cast = AuthzCast(c, other, inactive = AuthzCast.Inactive.NoRole(), root = false, tag = Unique.tag())
    val juror = cast.create().juror
    val sa = member(cast.email("series"), "organizer", c)
    SeriesAdmins.grant(root, seriesId, sa.getId, None, None) must beRight
    TestData.removeMembership(sa.getId, c)
    val round = TestRoundServices.roundService().createNewRound(Round(None, 0, Some("Open"), c, active = true),
      Seq(juror.getId))
    Fixture(c, other, round, root, sa, cast)
  }

  /** A `kind` job of the round (or of `round`) as stored: a source edit's state saved (`committed`) or not. */
  private def job(f: Fixture, kind: String = RoundMembershipHandler.Kind, status: String = JobStatus.Failed,
      committed: Boolean = true, round: Long = 0L): Long = DB.localTx { implicit s =>
    val r = if (round > 0) round else f.round.getId
    // 999999: a source version the database never assigns (generated ids start at 1,000,000, testing practices §2.1a)
    val state = s"""{"phase": "remove", "committed": $committed, "sourceVersion": 999999}"""
    val params = s"""{"roundId": $r, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Why"}"""
    sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
          VALUES ($kind, ${f.contest}, 'round', $r, $status, $params, $state)""".updateAndReturnGeneratedKey()
  }

  private def jobStatus(id: Long): String = JobJdbc.findById(id).get.status

  /** The change log of the example's contests: other examples' rows stay (testing practices §2.1a). */
  private def changeCount(f: Fixture): Long =
    sql"SELECT COUNT(*) FROM contest_change WHERE contest_id IN (${f.contest}, ${f.other})".map(_.long(1)).single().get

  private def abandon(app: Application, f: Fixture, email: Option[String], id: Long, reason: String = "Stuck")
      : Future[Result] = {
    val r = FakeRequest(POST, s"/admin/jobs/$id/abandon").withFormUrlEncodedBody("reason" -> reason,
      "returnTo" -> "/admin/rounds")
    route(app, r.signedInTo(f.cast, email).withCSRFToken).get
  }

  "POST /admin/jobs/:id/abandon" should {

    "abandon a source edit failed after saving its change, for root: cancelled, logged, the round's files free again" in {
      testDbApp { app =>
        val f = setUp()
        val id = job(f)
        val half = RoundMembershipHandler.halfApplied(f.round.getId).map(_.id)
        val result = abandon(app, f, Some(f.root.email), id, "Settings changed by hand")
        // done before anything is read
        val code = status(result)
        val entry = sql"""SELECT JSON_UNQUOTE(JSON_EXTRACT(detail, '$$.path')), comment, actor_id
          FROM contest_change WHERE contest_id = ${f.contest} ORDER BY id DESC LIMIT 1""".map(rs =>
          (rs.stringOpt(1), rs.stringOpt(2), rs.long(3))).single()
        def page(url: String) = contentAsString(route(app,
          FakeRequest(GET, url).withSession(Secured.UserName -> f.root.email,
            Secured.CurrentContestId -> f.contest.toString).withCSRFToken)
          .get)
        val stats = page(s"/roundstat/${f.round.getId}")
        val log = page(s"/admin/contests/${f.contest}/series")
        (half must beSome(id)) and (code === SEE_OTHER) and (jobStatus(id) === JobStatus.Cancelled) and
          (RoundMembershipHandler.stateOf(JobJdbc.findById(id).get).abandonedBy === f.root.id) and
          (RoundMembershipHandler.halfApplied(f.round.getId) must beNone) and
          (entry must beSome((Some("source_edit_abandoned"), Some("Settings changed by hand"), f.root.getId))) and
          (stats must contain("Round “Open”: change of files abandoned by")) and
          (stats must not(contain("filters re-applied"))) and
          (log must contain("Round change of files abandoned")) and (log must contain("Settings changed by hand"))
      }
    }

    "be refused to everyone but root, writing nothing; sign-in when signed out" in {
      testDbApp { app =>
        val f = setUp()
        val id = job(f)
        val before = changeCount(f)
        val refused =
          Seq(f.cast.email("admin"), f.cast.email("other-admin"), f.cast.email("organizer"), f.cast.email("juror"),
            f.cast.email("inactive"), f.seriesAdmin.email).map(e => e -> status(abandon(app, f, Some(e), id)))
        val signedOut = abandon(app, f, None, id)
        (refused.filterNot(_._2 == FORBIDDEN) must beEmpty) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut).exists(_.startsWith("/auth")) must beTrue) and
          (jobStatus(id) === JobStatus.Failed) and (changeCount(f) === before)
      }
    }

    "be refused without its CSRF token" in {
      withCsrfApp { app =>
        val f = setUp()
        val id = job(f)
        val sessionToken = token(app)
        def send(body: (String, String)*) =
          route(app,
            FakeRequest(POST, s"/admin/jobs/$id/abandon")
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> f.root.email, Secured.CurrentContestId -> f.contest.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(body: _*))
            .get
        val without = status(send("reason" -> "Stuck"))
        val statusWithout = jobStatus(id)
        (without === FORBIDDEN) and (statusWithout === JobStatus.Failed) and
          (status(send("reason" -> "Stuck", "csrfToken" -> sessionToken)) === SEE_OTHER) and
          (jobStatus(id) === JobStatus.Cancelled)
      }
    }

    "refuse, writing nothing: another kind's job, a running one, one failed before its change was saved, no or a too long reason" in {
      testDbApp { app =>
        val f = setUp()
        val fill = job(f, kind = RoundDistributionHandler.Kind)
        val running = job(f, status = JobStatus.Running)
        val early = job(f, committed = false)
        val failed = job(f)
        val before = changeCount(f)
        def root(id: Long, reason: String = "Stuck") = abandon(app, f, Some(f.root.email), id, reason)
        val otherKind = status(root(fill))
        val whileRunning = root(running)
        val beforeSave = root(early)
        Seq(whileRunning, beforeSave).foreach(r => status(r))
        val noReason = root(failed, "   ")
        status(noReason)
        val tooLong = root(failed, "x" * 256)
        status(tooLong)
        (otherKind === NOT_FOUND) and
          forall(Seq(whileRunning, beforeSave, noReason, tooLong))(r =>
            (status(r) === SEE_OTHER) and
              (flash(r).get("error") must beSome)) and
          (jobStatus(fill) === JobStatus.Failed) and (jobStatus(running) === JobStatus.Running) and
          (jobStatus(early) === JobStatus.Failed) and (jobStatus(
            failed) === JobStatus.Failed) and (changeCount(f) === before)
      }
    }
  }

  "the Rounds page" should {

    "offer Abandon to root only, beside a source edit failed after saving its change only" in {
      testDbApp { app =>
        val f = setUp()
        def page(email: String) = contentAsString(route(app,
          FakeRequest(GET, s"/admin/rounds?contestId=${f.contest}")
            .withSession(Secured.UserName -> email, Secured.CurrentContestId -> f.contest.toString).withCSRFToken)
          .get)
        val early = job(f, committed = false)
        val rootBefore = page(f.root.email)
        val id = job(f)
        val rootNow = page(f.root.email)
        val adminNow = page(f.cast.email("admin"))
        (rootBefore must not(contain("round-membership-abandon"))) and (early must be_>(0L)) and
          (rootNow must contain(s"""class="mt-1 round-membership-abandon" data-job="$id"""")) and
          (rootNow must contain(s"/admin/jobs/$id/abandon")) and
          (adminNow must not(contain("round-membership-abandon")))
      }
    }
  }

  "a half-applied round's form" should {

    /** The round form's save of `r`, as the contest's admin: its fields, `extra` replacing those it names. */
    def save(app: Application, f: Fixture, r: Round, extra: (String, String)*): Future[Result] =
      route(app,
        FakeRequest(POST, "/admin/rounds/save")
          .withFormUrlEncodedBody(RulesSection.withSection(Seq("id" -> r.getId.toString, "number" -> r.number.toString,
            "name" -> "Renamed",
            "contest" -> f.contest.toString, "roles" -> "jury", "distribution" -> "0", "rates" -> r.rates.id.toString,
            "minMpx" -> "", "minSize" -> "", "mediaType" -> "all").filterNot(b =>
            extra.exists(_._1 == b._1)) ++ extra): _*)
          .withSession(Secured.UserName -> f.cast.email("admin"), Secured.CurrentContestId -> f.contest.toString)
          .withCSRFToken)
        .get

    "refuse the conflicts' Save and \"Give out the files\", each in its section, nothing saved (task B5: their actions " +
      "refused while half applied); a stale one-form post saves nothing; save its name; show the setting read with why" in {
        testDbApp { app =>
          val f = setUp()
          job(f)
          val r = f.round
          val before = changeCount(f)
          val coi = save(app, f, r, "section" -> "coi", "excludeCoi" -> "true")
          val coiCode = status(coi)
          // a round given out has no re-apply (its one form only while set up): a post naming no section is stale
          val reapplied = save(app, f, r, "reapply" -> "true", "section" -> "files")
          val reappliedCode = status(reapplied)
          val nothingSaved =
            (Round.findById(r.getId).map(x => (x.name, x.excludeCoi)) must beSome((Some("Open"), false))) and
              (changeCount(f) === before)
          // the name alone: saved, as the directions, note and deadline would be
          val renamed = save(app, f, r)
          val renamedCode = status(renamed)
          val nameSaved = Round.findById(r.getId).flatMap(_.name)
          val afterRename = changeCount(f)
          // "Give out the files": refused in its section, nothing of the post saved
          val distributed = save(app, f, r, "section" -> "new-files", "name" -> "Renamed again", "newImages" -> "true")
          val distributedPage = contentAsString(distributed)
          // the edit page: the conflicts read, with why
          val page = Jsoup.parse(contentAsString(route(app,
            FakeRequest(GET,
              s"/admin/rounds/${r.getId}/rules").withSession(Secured.UserName -> f.cast.email("admin"),
              Secured.CurrentContestId -> f.contest.toString).withCSRFToken)
            .get))
          (coiCode === BAD_REQUEST) and
            (Jsoup.parse(contentAsString(coi)).select("#round-rules-coi .wlx-rules-reason").text must contain(
              "a change to this round is half applied")) and
            (reappliedCode === BAD_REQUEST) and (contentAsString(reapplied) must contain("nothing was saved")) and
            nothingSaved and (renamedCode === SEE_OTHER) and (nameSaved must beSome("Renamed")) and
            (flash(renamed).get("error") must beNone) and (afterRename === before + 1) and
            (status(distributed) === BAD_REQUEST) and
            (Jsoup.parse(distributedPage).select("#round-rules-new-files .wlx-rules-reason").text must contain(
              "half applied")) and
            (Round.findById(r.getId).flatMap(_.name) must beSome("Renamed")) and
            (page.getElementById("excludeCoi") must beNull) and
            (page.select("#round-rules-coi[data-mode=read] .wlx-rules-reason").text must contain(
              "a change to this round is half applied"))
        }
      }

    "after a refused change of the conflicts, save Name and track as the page posts it, the setting as stored; also " +
      "when the round is stopped (task B5)" in {
        testDbApp { app =>
          val f = setUp()
          job(f)
          val r = f.round
          TestData.setRoundActive(r.getId, active = false)
          val refused = save(app, f, r, "section" -> "coi", "excludeCoi" -> "true")
          val refusedCode = status(refused)
          val doc = Jsoup.parse(contentAsString(refused))
          val form = doc.select("#round-rules-name form").first.asInstanceOf[FormElement]
          // Name and track's form as the browser would post it again, only its name changed
          val again = form.formData().asScala.map(kv => kv.key -> kv.value).toSeq
            .filterNot(kv => Set("name", "csrfToken")(kv._1)) :+ ("name" -> "Posted again")
          val posted = route(app,
            FakeRequest(POST, "/admin/rounds/save").withFormUrlEncodedBody(again: _*)
              .withSession(Secured.UserName -> f.cast.email("admin"), Secured.CurrentContestId -> f.contest.toString)
              .withCSRFToken)
            .get
          val postedCode = status(posted)
          (refusedCode === BAD_REQUEST) and (doc.getElementById("excludeCoi") must beNull) and
            (again.exists(_._1 == "excludeCoi") must beFalse) and
            (postedCode === SEE_OTHER) and
            (Round.findById(r.getId).map(x => (x.name, x.excludeCoi)) must beSome((Some("Posted again"), false)))
        }
      }

    "refuse a re-apply's and the review page's change of the score rule while a round taking its files is " +
      "half applied, rolled back" in {
        testDbApp { app =>
          val f = setUp()
          val juror = User.findByEmail(f.cast.email("juror")).head
          val service = TestRoundServices.roundService()
          // a rated round held in review, and a round whose previous round it is, with a half-applied change
          val held = service.submit(Round(None, 0, Some("Held"), f.contest, active = true, rates = Round.ratesById(5)),
            Seq(juror.getId), None, review = true).round
          val taking = service.createNewRound(
            Round(None, 0, Some("Taking"), f.contest, active = true,
              rates = Round.ratesById(5)),
            Seq(juror.getId))
          sql"UPDATE round SET previous = ${held.getId.toString} WHERE id = ${taking.getId}".update()
          job(f, round = taking.getId)
          val stored = Round.findById(held.getId).get
          val other = if (stored.averageRule == AverageRule.Sum) AverageRule.Rated
          else AverageRule.Sum
          def jobsOf(r: Long) = sql"SELECT COUNT(*) FROM job WHERE subject_type = 'round' AND subject_id = $r"
            .map(_.long(1)).single().getOrElse(0L)
          val jobsBefore = jobsOf(held.getId)
          val before = changeCount(f)
          // the round form's "Re-apply filters": its writes (alsoWrite) refused, the re-apply rolled back
          val reapplied = save(app, f, stored, "name" -> "Renamed", "reapply" -> "true", "averageRule" -> other.param)
          val reappliedCode = status(reapplied)
          val afterReapply =
            (Round.findById(held.getId).map(x => (x.name, x.averageRule)), jobsOf(held.getId), changeCount(f))
          // the review page's Distribute with another score rule: refused, nothing written
          val distributed = service.distributeReviewed(held.getId, Some(f.root.getId), jurors = Some(Seq(juror.getId)),
            distribution = Some(1), averageRule = Some(other))
          (reappliedCode === BAD_REQUEST) and
            (contentAsString(reapplied) must contain(s"while a change to round “Taking”, which takes its files")) and
            (afterReapply === ((Some((Some("Held"), stored.averageRule)), jobsBefore, before))) and
            (distributed === RoundService.ReviewDistribution.Refused(
              RoundJobGate.ScoreRuleKey, Seq(stored.number.toString, taking.number.toString))) and
            (Round.findById(held.getId).map(x => (x.averageRule, x.inReview)) must beSome(
              (stored.averageRule, true))) and
            (jobsOf(held.getId) === jobsBefore) and (changeCount(f) === before)
        }
      }

    "refuse as a whole a change of the score rule of a round whose files it takes, naming it; save the rest" in {
      testDbApp { app =>
        val f = setUp()
        val juror = User.findByEmail(f.cast.email("juror")).head
        val service = TestRoundServices.roundService()
        val first = service.createNewRound(
          Round(None, 0, Some("Rated"), f.contest, active = true,
            rates = Round.ratesById(5)),
          Seq(juror.getId))
        val taking = service.createNewRound(
          Round(None, 0, Some("Taking"), f.contest, active = true,
            rates = Round.ratesById(5), previous = Some(first.getId.toString)),
          Seq(juror.getId))
        val stored = Round.findById(first.getId).get
        val other = if (stored.averageRule.param == "sum") "rated" else "sum"
        // the rule with the worst mark, as "Jurors and voting"'s Rating section posts them (a round given out: part 3 of
        // the jurors and voting plan)
        def ruleSave(rule: String) = route(app,
          FakeRequest(POST, s"/admin/rounds/${stored.getId}/jurors/rating")
            .withFormUrlEncodedBody((RatingChoice.fields(stored.rates.id).toSeq ++
              Seq("averageRule" -> rule, "worstMarkShown" -> "true", "worstMark" -> "true")): _*)
            .withSession(Secured.UserName -> f.cast.email("admin"), Secured.CurrentContestId -> f.contest.toString)
            .withCSRFToken)
          .get
        // the round taking its files has a half-applied change
        job(f, round = taking.getId)
        val before = changeCount(f)
        val refused = ruleSave(other)
        val refusedCode = status(refused)
        val kept = Round.findById(first.getId).map(x => (x.worstMark, x.averageRule.param))
        // its rule as it is: the rest saved
        val same = ruleSave(stored.averageRule.param)
        (refusedCode === CONFLICT) and
          (contentAsString(refused) must contain(s"while a change to round “Taking”, which takes its files")) and
          (kept must beSome((false, stored.averageRule.param))) and
          (status(same) === SEE_OTHER) and (Round.findById(first.getId).map(_.worstMark) must beSome(true)) and
          (changeCount(f) === before + 1)
      }
    }
  }
}
