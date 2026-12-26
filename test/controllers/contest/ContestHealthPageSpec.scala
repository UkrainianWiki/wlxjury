package controllers
package contest

import db.scalikejdbc.User
import play.api.Application
import play.api.mvc.Result
import play.api.test._
import services.diagnostics.HealthFixtures
import services.imports.ImportState
import services.jobs.{JobError, JobStatus}
import testkit.TestData
import testkit.{AuthzCast, LogCapture, ScopedAppDbSpec, Unique}

import scala.concurrent.Future

/** The contest health page (support diagnostics plan, D-1a, DG2): for root and the contest's
  * admins only; organizers, jurors, inactive members, board members and other contests' admins get
  * the 403 page (logged on `security.authz`), signed out the login page. The Nepal case's checks
  * and facts on the page, no other contest's data, and masked addresses. A page GET switches the
  * session's contest, as every admin page does.
  */
class ContestHealthPageSpec extends ScopedAppDbSpec {

  private def page(by: Option[User], contestId: Long, current: Option[Long] = None)(implicit
      app: Application): Future[Result] = {
    val request = FakeRequest(GET, s"/admin/contests/$contestId/health")
    route(app,
      by.fold(request)(u =>
        request.withSession(
          Seq(Secured.UserName -> u.email) ++ current.map(Secured.CurrentContestId -> _.toString): _*)))
      .get
  }

  "the contest health page [A-29]" should {

    "show the Nepal case's checks and facts to the contest's admin, and to root" in {
      testDbApp { implicit app =>
        val n = HealthFixtures.nepal()
        val other = HealthFixtures.contestWithFiles("Hidden Contest", 2026, "", Some("Category:Hidden source"),
          Unique.pageIds(1))
        HealthFixtures.importJob(other, "Category:Hidden other import", ImportState(seen = 1, inserted = 1))
        val r = page(Some(n.admin), n.contest.getId, n.contest.id)
        status(r) === OK
        header(CACHE_CONTROL, r) must beSome("no-store")
        val html = contentAsString(r)
        html must contain("<h1 class=\"h3\">Contest health")
        // H1, H2, H4, H7, H8 with their hints
        html must contain("Import sources that name another contest type, year or country than this contest: 3")
        html must contain("12 of 32 files are in none of this contest&#x27;s country categories")
        html must contain(s"Import job ${n.winnersImport} left out 12 files as in no country category")
        html must contain("Round 2 has no files.")
        html must contain("Round 1 takes every file of the contest")
        // the facts: the sources with their differences, the countries, the empty round's source and filter
        html must contain(HealthFixtures.NepalCategory)
        html must contain("another contest type").and(contain("another year"))
        html must contain("Wiki Loves Monuments 2026 in Nepal")
        html must contain("<td>Armenia</td><td class=\"text-end\">8</td>")
        html must contain("Round 1: 32 files")
        html must contain("Selected by at least: 1")
        // every hint and label resolved: no raw key
        "health\\.[a-z0-9.]+".r.findAllIn(html.replaceAll("data-key=\"[^\"]*\"", "")).toSeq must beEmpty
        // nothing of the other contest
        html must not(contain("Hidden"))

        val asRoot =
          page(
            Some(TestData.createAccount(User("Root", Unique.email("root", "example.org"), None, Set(User.ROOT_ROLE),
              isRoot = true))),
            n.contest.getId)
        status(asRoot) === OK
        contentAsString(asRoot) must contain("Round 2 has no files.")
      }
    }

    "show a failed distribute's end check in the job's own words, escaped, and not under a cancelled job" in {
      testDbApp { implicit app =>
        val n = HealthFixtures.nepal()
        val error = Some(JobError(JobError.DistributeLeftKey, Seq("<i>9</i>", "2")).encode)
        HealthFixtures.distributionJob(HealthFixtures.round(n.contest, 9, "Left"), JobStatus.Failed, 5, 5, error = error)
        HealthFixtures.distributionJob(HealthFixtures.round(n.contest, 10, "Cancelled"), JobStatus.Cancelled, 5, 5,
          error = error)
        val one = Some(JobError(JobError.DistributeWaitingKey, Seq("11", "1")).encode)
        HealthFixtures.distributionJob(HealthFixtures.round(n.contest, 11, "Waiting"), JobStatus.Failed, 5, 5,
          error = one)
        val html = contentAsString(page(Some(n.admin), n.contest.getId, n.contest.id))
        html must contain(
          "<div class=\"health-end-check\">round &lt;i&gt;9&lt;/i&gt;: 2 files were left without jurors " +
            "when the distribution ended. Retry to give out the rest.</div>")
        html must contain(
          "<div class=\"health-end-check\">round 11: 1 file waiting for a juror could still be given out " +
            "when the distribution ended. Retry to give out the rest.</div>")
        html must not(contain("<i>9</i>"))
        // the failed jobs' two lines; none for the cancelled one, which keeps its error
        "health-end-check".r.findAllIn(html).size === 2
      }
    }

    "switch the session's contest on the page GET, as other admin pages do" in {
      testDbApp { implicit app =>
        val n = HealthFixtures.nepal()
        val second = HealthFixtures.contestWithFiles("Wiki Loves Earth", 2026, "", None, Unique.pageIds(1))
        TestData.addMembership(n.admin.getId, second.getId, "admin")
        val r = page(Some(n.admin), second.getId, n.contest.id)
        status(r) === OK
        session(r).get(Secured.CurrentContestId) must beSome(second.getId.toString)
      }
    }

    "mask an address typed into a member's name" in {
      testDbApp { implicit app =>
        val n = HealthFixtures.nepal()
        val named = TestData.createAccount(
          User("Ann ann.private@example.org", Unique.email("ann", "example.org"), None, Set("jury"),
            contestId = n.contest.id))
        HealthFixtures.importJob(n.contest, HealthFixtures.NepalCategory, ImportState(), createdBy = named.id)
        val html = contentAsString(page(Some(n.admin), n.contest.getId, n.contest.id))
        html must contain("Ann a***@example.org")
        html must not(contain("ann.private@"))
      }
    }

    "refuse organizers, jurors, inactive and board members and other contests' admins; signed out, the login page" in {
      testDbApp { implicit app =>
        val n = HealthFixtures.nepal()
        val id = n.contest.getId
        val signedOut = page(None, id)
        status(signedOut) === SEE_OTHER
        redirectLocation(signedOut) must beSome(startWith("/auth"))

        val otherContest = HealthFixtures.contestWithFiles("Wiki Loves Earth", 2026, "", None, Unique.pageIds(1))
        // the admin is the fixture's; the inactive member has the role "no" here; the board member the spec's own
        val cast = AuthzCast(id, otherContest.getId, inactive = AuthzCast.Inactive.NoRole(), root = false,
          admin = false, tag = Unique.tag()).create()
        val board =
          TestData.createAccount(
            User("board", Unique.email("board", "example.org"), None, Set("board"), contestId = n.contest.id))
        val (_, logs) = LogCapture.ids(contests = Seq(id))("security.authz") {
          for (user <- Seq(cast.organizer, cast.juror, cast.inactive.get, board)) {
            val r = page(Some(user), id, n.contest.id)
            status(r) === FORBIDDEN
            contentAsString(r) must not(contain("Round 2 has no files")).and(not(contain(HealthFixtures.NepalCategory)))
          }
        }
        logs("security.authz").count(_.contains(s"/admin/contests/$id/health")) === 4

        // an admin of another contest, from its session's contest or this one's
        for (current <- Seq(otherContest.getId, id)) {
          val r = page(Some(cast.otherAdmin), id, Some(current))
          status(r) === FORBIDDEN
          contentAsString(r) must not(contain(HealthFixtures.NepalCategory))
        }
        // a contest that doesn't exist: root gets the 404 page
        val root = TestData.createAccount(
          User("Root", Unique.email("root", "example.org"), None, Set(User.ROOT_ROLE), isRoot = true))
        // a contest id below the database's 1,000,000 (testing practices §2.1a): no contest has it
        status(page(Some(root), 999999L)) === NOT_FOUND
      }
    }
  }
}
