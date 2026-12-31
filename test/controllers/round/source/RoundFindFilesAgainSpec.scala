package controllers
package round.source

import db.scalikejdbc._
import org.jsoup.Jsoup
import play.api.Application
import play.api.libs.json.Json
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.RoundDistributionHandler
import services.jobs.JobError
import services.jobs.{JobJdbc, NewJob}
import services.series.{ContestSeries, SeriesAdmins}
import testkit.SignIn._
import testkit.TestData
import testkit.TestData.{addContestFiles, addToContestCategory, member}
import testkit.{AuthzCast, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import java.time.Year
import scala.concurrent.Future

/** "Find the matching files again" (issue #194): a round whose setup was cancelled or didn't finish,
  * meant to be reviewed first and with no jurors, is filled again and held in review; offered on the
  * Rounds page exactly when its POST takes it; Start stays refused until it is distributed. A round
  * with jurors keeps the round form's box, one meant to be distributed after its fill gets neither.
  * The contest's admins and root only.
  */
class RoundFindFilesAgainSpec extends ScopedAppDbSpec {

  /** What [[setUp]] built: its cast, the contest and the cast's accounts by name. */
  private case class Built(cast: AuthzCast, contest: ContestJury, users: Map[String, User]) {
    def contestId: Long = contest.getId
    def email(name: String): String = cast.email(name)
  }

  /** A contest with 3 files in its category, its admin, organizer and a juror; another contest's admin. The contests
    * take the ids the database assigns, the files page ids and the cast emails of the example's own (testing
    * practices §1.9a).
    */
  private def setUp(): Built = {
    val Seq(contest, other) = newContests(2)
    val cast = AuthzCast(contest.getId, other = other.getId, root = false, tag = Unique.tag())
    addToContestCategory(contest.getId, TestData.newFiles(3)(i => s"12-345-$i"))
    Built(cast, contest, cast.create().byName)
  }

  /** A round being set up, `status` (draft or cancelled), with its latest fill job ended `jobStatus`
    * (None: no job), meant to be reviewed first unless `distributeAfter`.
    */
  private def settingUp(contest: Long, number: Int, status: String, jobStatus: Option[String],
      distributeAfter: Boolean = false): Round = {
    val round = TestData.insertRound(Round(None, number, Some(s"R$number"), contest, distribution = 0, active = false,
      distributing = true, status = Some(status)))
    for (st <- jobStatus) {
      val id = JobJdbc.insert(
        NewJob(RoundDistributionHandler.Kind, Some(contest), Some(RoundDistributionHandler.SubjectType),
          round.id, Some(RoundDistributionHandler.dedupeKey(round.getId)),
          params = Json.obj("roundId" -> round.getId, "mode" -> RoundDistributionHandler.Mode.Fill,
            "distributeAfter" -> distributeAfter, "completingCreation" -> true)),
        owner = None)
      sql"UPDATE job SET status = $st WHERE id = $id".update()
    }
    Round.findById(round.getId).get
  }

  private def request(method: String, email: String, path: String, body: (String, String)*)(implicit f: Built) =
    FakeRequest(method, path).withFormUrlEncodedBody(body: _*).signedInTo(f.cast, Some(email)).withCSRFToken

  private def roundsPage(app: Application)(implicit f: Built): String =
    contentAsString(route(app, request(GET, f.email("admin"), s"/admin/rounds?contestId=${f.contestId}")).get)

  private def findAgain(app: Application, email: String, r: Round)(implicit f: Built): Future[Result] =
    route(app, request(POST, email, s"/admin/rounds/${r.getId}/find-files-again")).get

  private def start(app: Application, r: Round)(implicit f: Built): Future[Result] =
    route(app,
      request(POST, f.email("admin"), "/admin/setround", "currentId" -> r.getId.toString, "setActive" -> "true")).get

  private def offered(html: String, r: Round): Boolean =
    !Jsoup.parse(html).select(s"tr.round-row[data-round=${r.getId}] form.round-find-again").isEmpty

  private def files(r: Round): Int =
    sql"SELECT COUNT(*) FROM round_image WHERE round_id = ${r.getId}".map(_.int(1)).single().getOrElse(0)

  private def jobs(r: Round): Int =
    sql"SELECT COUNT(*) FROM job WHERE subject_id = ${r.getId} AND kind = ${RoundDistributionHandler.Kind}".map(
      _.int(1)).single().getOrElse(0)

  "a cancelled or unfinished setup meant for review, with no jurors" should {

    "be offered Find the matching files again, which fills it and holds it in review; Start stays refused" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val cancelled = settingUp(f.contestId, 1, Round.Status.Cancelled, Some("cancelled"))
        val unfinished = settingUp(f.contestId, 2, Round.Status.Draft, None)
        val before = roundsPage(app)
        val startBefore = flash(start(app, cancelled)).get("error")
        Seq(cancelled, unfinished).map { r =>
          val result = findAgain(app, f.email("admin"), r)
          // the action ends (its job runs inline) before the round is read
          val code = status(result)
          val after = Round.findById(r.getId).get
          val refused = flash(start(app, after)).get("error")
          (offered(before, r) aka s"round ${r.number} offered" must beTrue) and
            (code === SEE_OTHER) and
            (redirectLocation(result) must beSome(s"/admin/rounds?contestId=${f.contestId}#round-${r.getId}")) and
            (flash(result).get("success") must beSome(contain("finding its matching files again"))) and
            (after.inReview aka s"round ${r.number} in review" must beTrue) and (files(after) === 3) and
            (User.findRoundJurors(r.getId) must beEmpty) and
            (refused must beSome(contain("hasn't been distributed to jurors yet"))) and
            (Round.findById(r.getId).map(_.active) must beSome(false))
        }.reduce(_ and _) and
          (startBefore must beSome(contain("“Find the matching files again” in its row"))) and {
            // in review now: its jurors form's Distribute, no Find again
            val after = roundsPage(app)
            (offered(after, cancelled) must beFalse) and (offered(after, unfinished) must beFalse) and
              (Jsoup.parse(after).select(
                s"tr.round-row[data-round=${cancelled.getId}] a.round-start-distribute").isEmpty must beFalse)
          }
      }
    }
  }

  "other rounds being set up" should {

    "keep the round form's box for a round with jurors, and refuse one meant to be distributed after its fill" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val users = f.users
        val withJuror = settingUp(f.contestId, 1, Round.Status.Cancelled, Some("cancelled"))
        TestData.addRoundUsers(withJuror, Seq(RoundUser(withJuror.getId, users("juror").getId, "jury", active = true)))
        val distributeAfter =
          settingUp(f.contestId, 2, Round.Status.Cancelled, Some("cancelled"), distributeAfter = true)
        val inReview = settingUp(f.contestId, 3, Round.Status.Paused, Some("done"))
        val html = roundsPage(app)
        val refusals = Seq(withJuror, distributeAfter, inReview).map { r =>
          val jobsBefore = jobs(r)
          val result = findAgain(app, f.email("admin"), r)
          val code = status(result)
          (offered(html, r) aka s"round ${r.number} offered" must beFalse) and (code === SEE_OTHER) and
            (flash(result).get("error") must beSome(contain("can't be found again from here"))) and
            (jobs(r) aka s"round ${r.number} jobs" must_== jobsBefore) and (files(r) === 0)
        }.reduce(_ and _)
        refusals and
          (flash(start(app, withJuror)).get("error") must beSome(contain("tick “Distribute new files”"))) and
          (flash(start(app, distributeAfter)).get("error") must beSome(
            contain("its setup was cancelled before it had jurors, " +
              "and it was meant to be distributed right after"))) and
          (flash(start(app, distributeAfter)).get("error") must beSome(contain("Set up a new round instead")))
      }
    }

    "say a job is running, not refuse, while one is queued or running for it (a second press)" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val cancelled = settingUp(f.contestId, 1, Round.Status.Cancelled, Some("cancelled"))
        // its fill queued (by the first press), never run here
        JobJdbc.insert(
          NewJob(RoundDistributionHandler.Kind, Some(f.contestId), Some(RoundDistributionHandler.SubjectType),
            cancelled.id, Some(RoundDistributionHandler.dedupeKey(cancelled.getId)),
            params = Json.obj("roundId" -> cancelled.getId, "mode" -> RoundDistributionHandler.Mode.Fill,
              "distributeAfter" -> false, "completingCreation" -> true)),
          owner = None)
        val jobsBefore = jobs(cancelled)
        val result = findAgain(app, f.email("admin"), cancelled)
        val code = status(result)
        (code === SEE_OTHER) and (flash(result).get("error") must beSome(contain("already has a job running"))) and
          (jobs(cancelled) === jobsBefore) and (files(cancelled) === 0) and
          (offered(roundsPage(app), cancelled) must beFalse)
      }
    }

    "not be offered for a fill given up after its attempts: its job's Retry instead, the POST refused" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val failed = settingUp(f.contestId, 1, Round.Status.Draft, Some("failed"))
        sql"""UPDATE job SET attempts = 5, error = ${JobError.attemptsExhausted(5, "ref123").encode}
              WHERE subject_id = ${failed.getId} AND kind = ${RoundDistributionHandler.Kind}""".update()
        val jobsBefore = jobs(failed)
        val result = findAgain(app, f.email("admin"), failed)
        val code = status(result)
        (offered(roundsPage(app), failed) must beFalse) and (code === SEE_OTHER) and
          (flash(result).get("error") must beSome(contain("can't be found again from here"))) and
          (jobs(failed) === jobsBefore) and (files(failed) === 0)
      }
    }

    "be refused to its organizer, a juror and another contest's admin, with nothing queued" in {
      testDbApp { app =>
        implicit val f: Built = setUp()
        val cancelled = settingUp(f.contestId, 1, Round.Status.Cancelled, Some("cancelled"))
        val jobsBefore = jobs(cancelled)
        Seq(f.email("organizer"), f.email("juror"), f.email("other-admin")).map { e =>
          status(findAgain(app, e, cancelled)) aka e must_== FORBIDDEN
        }.reduce(_ and _) and (jobs(cancelled) === jobsBefore) and (files(cancelled) === 0) and
          (Round.findById(cancelled.getId).map(_.lifecycle) must beSome(Round.Status.Cancelled))
      }
    }
  }

  "series admins" should {

    "find the files again in their series' contests from their start year on; refused below it and in another series" in {
      testDbApp { app =>
        val thisYear = Year.now().getValue
        val root =
          TestData.createAccountIn(User("Root", Unique.email("root"), None, Set(User.ROOT_ROLE), isRoot = true))
        // series S (2019, last year, this year) and T (this year), each contest with 3 files in its category
        def series(name: String, years: Int*): (Long, Seq[Long]) = {
          val id =
            ContestSeries.createSeriesTx(Unique.name(name), Some("wlm"), Some(name), None, root.getId).toOption.get
          id -> years.map { y =>
            val c = TestData.insertContest("Wiki Loves Monuments", y, name)
            ContestSeries.setSeries(c.getId, Some(id), root.getId, None)
            TestDb.setSource(c.getId, Some(s"Images from ${c.name}"))
            val imgs = Unique.pageIds(3).zipWithIndex.map { case (id, i) =>
              Image(id, s"File:C${c.getId}-${i + 1}.jpg", None, None, 640, 480, Some(s"12-345-${i + 1}"))
            }
            addContestFiles(c.getId, imgs)
            c.getId
          }
        }
        val (sId, Seq(sOld, _, sNow)) = series("Nepal", 2019, thisYear - 1, thisYear)
        val (t, Seq(tNow)) = series("Bhutan", thisYear)
        // series admins of S (from last year, the default) and of T, with no real row
        val sa = member(Unique.email("series-s"), "organizer", contestId = sNow)
        val saT = member(Unique.email("series-t"), "organizer", contestId = tNow)
        SeriesAdmins.grant(root, sId, sa.getId, None, None) must beRight
        SeriesAdmins.grant(root, t, saT.getId, None, None) must beRight
        UserContestJdbc.delete(sa.getId, sNow)
        UserContestJdbc.delete(saT.getId, tNow)
        val now = settingUp(sNow, 1, Round.Status.Cancelled, Some("cancelled"))
        val old = settingUp(sOld, 1, Round.Status.Cancelled, Some("cancelled"))
        def as(user: User, method: String, path: String, contest: Long) =
          route(app,
            FakeRequest(method, path).withSession(Secured.UserName -> user.email,
              Secured.CurrentContestId -> contest.toString).withCSRFToken)
            .get
        def page(user: User, contest: Long) = as(user, GET, s"/admin/rounds?contestId=$contest", contest)
        def post(user: User, r: Round) = as(user, POST, s"/admin/rounds/${r.getId}/find-files-again", r.contestId)

        // another series' admin, and S's admin below their start year: no page, the POST refused, nothing queued
        val refused = Seq((saT, now), (sa, old)).map { case (user, r) =>
          val jobsBefore = jobs(r)
          val shown = page(user, r.contestId)
          val result = post(user, r)
          (status(shown) aka s"${user.email} rounds of ${r.contestId}" must_== FORBIDDEN) and
            (status(result) aka s"${user.email} POST ${r.getId}" must_== FORBIDDEN) and
            (jobs(r) aka s"${user.email} jobs" must_== jobsBefore) and (files(r) === 0)
        }.reduce(_ and _)
        // S's admin in S's current contest: offered, and the POST fills it and holds it in review
        val shown = page(sa, sNow)
        val wasOffered = offered(contentAsString(shown), now)
        val result = post(sa, now)
        val code = status(result)
        refused and (status(shown) === OK) and (wasOffered must beTrue) and (code === SEE_OTHER) and
          (flash(result).get("success") must beSome(contain("finding its matching files again"))) and
          (Round.findById(now.getId).exists(_.inReview) must beTrue) and (files(now) === 3)
      }
    }
  }
}
