package controllers
package account.duplicates

import DuplicateAccountsFixture.{delete, groups, idsOf, keptRows, loaded}
import db.scalikejdbc.User
import org.apache.pekko.stream.Materializer
import play.api.Application
import play.api.mvc.Result
import play.api.test._
import services.DuplicateAccounts
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.LogCapture
import testkit.SignIn.sessionFor
import testkit.{AccountTestSupport, ScopedAppDbSpec, Unique}

import scala.concurrent.Future

/** The duplicates report and "Keep separate" (the account join plan's J-1): groups of accounts
  * that share a normalised wiki account or a verified email, a contest's for its admins (masked
  * outside their contests, as the search, A1) and all of them for root; Keep separate per pair,
  * by root or an admin of every contest the accounts are in or worked in, hiding the pair for
  * good. Signed-out users, organizers, jurors, inactive members and other contests' admins get
  * nothing; the POST needs the CSRF token. Nothing is mailed (the controller has no mailer).
  */
class DuplicateAccountsSpec extends ScopedAppDbSpec with AccountTestSupport {

  private def page(by: User, contestId: Long)(implicit app: Application): Future[Result] =
    route(app,
      FakeRequest(GET, s"/admin/duplicates?contestId=$contestId").withSession(sessionFor(by, Some(contestId)): _*)).get

  private def keep(by: User, contestId: Option[Long], accounts: Seq[User], apartFrom: Option[User] = None)(implicit
      app: Application): Future[Result] =
    route(app,
      FakeRequest(POST, s"/admin/duplicates/keep-separate${contestId.fold("")(c => s"?contestId=$c")}")
        .withSession(sessionFor(by, contestId): _*)
        .withFormUrlEncodedBody(accounts.map(a => "account" -> a.getId.toString) ++
          apartFrom.map(a => "apartFrom" -> a.getId.toString): _*))
      .get

  "the duplicates report [A-24]" should {

    "group accounts by their normalised wiki account, in a contest's report only with one of its accounts, all for root [R-06]" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2, adminName = Some("Admin Ten"))
        val (admin, contest, otherContest) = (ac.admin, ac.contests(0), ac.contests(1))
        val c = contest.getId
        // wiki accounts of the example's own: other examples' accounts stay (testing practices §2.1a)
        val n = Unique.tag()
        val member = person("Anna Member", Unique.email("anna", "example.org"), contest.id, wiki = Some(s"Anna K$n"))
        val other = person("Anna Other", Unique.email("anna.other", "example.org"), otherContest.id, "organizer",
          wiki = Some(s"anna_k$n"))
        val loose = person("Anna Loose", Unique.email("loose", "example.org"), None, wiki = Some(s" User:Anna  K$n "))
        val rootAccount = person("Root Anna", Unique.email("root"), None, wiki = Some(s"Anna K$n"), root = true)
        val gone = person("Anna Gone", Unique.email("gone", "example.org"), contest.id, wiki = Some(s"Anna K$n"))
        delete(gone)
        // a group with no account in the contest: not in its report
        val bohdan = person("Bohdan", Unique.email("bohdan", "example.org"), otherContest.id, wiki = Some(s"Bohdan$n"))
        val bohdan2 = person("Bohdan Two", Unique.email("bohdan2", "example.org"), otherContest.id,
          wiki = Some(s"bohdan$n"))
        // one person with several accounts by name only, or alone with a wiki account: never paired
        val sameName = person("Anna Member", Unique.email("anna.same.name", "example.org"), contest.id)
        person("Solo", Unique.email("solo", "example.org"), contest.id, wiki = Some(s"Solo$n"))

        val (r, lines) = accountLog(LogCapture.ids(accounts = admin.id)) {
          val r = page(admin, c)
          status(r)
          r
        }
        status(r) === OK
        header(CACHE_CONTROL, r) must beSome("no-store")
        val html = contentAsString(r)
        html must contain(s"Same wiki account: Anna K$n")
        html must contain("Groups: 1. Accounts in them: 3.")
        // within the admin's contests in full, outside them masked; never the other contests
        html must contain(member.email)
        html must contain("a***@example.org").and(contain("l***@example.org"))
        html must not(contain(other.email)).and(not(contain(loose.email))).and(not(contain(otherContest.name)))
        html must not(contain("Root Anna")).and(not(contain("Anna Gone"))).and(not(contain("Bohdan")))
        html must not(contain(sameName.email)).and(not(contain("Solo")))
        // the member's edit page only
        html must contain(routes.UserController.editUser(member.getId, contest.id).url)
        html must not(contain(routes.UserController.editUser(other.getId, contest.id).url))
        // another contest's account: Keep separate is root's, or an admin of every contest's
        // whether an address is verified: only beside a full one (the member's), never a masked one
        "badge text-bg-success\">verified<".r.findAllIn(html).size === 1
        html must not(contain(">unverified<"))
        html must contain("Only root, or an admin of every contest these accounts are in or worked in")
        html must not(contain("/admin/duplicates/keep-separate"))
        lines === Seq(s"duplicates_report byAccountId=${admin.getId} contestId=$c groups=1 accounts=3")

        // root: every group, root accounts included
        val root = verifiedRoot(named = true)
        // every group of the database: the example's, as other examples' accounts stay
        val ours = idsOf(member, other, loose, rootAccount, gone, bohdan, bohdan2, sameName, admin).toSet
        groups(root, None).filter(_.exists(ours)) === Seq(idsOf(member, other, loose, rootAccount),
          idsOf(bohdan, bohdan2))
        groups(root, contest.id) === Seq(idsOf(member, other, loose, rootAccount))
        val all = route(app, FakeRequest(GET, "/admin/duplicates/all").withSession(sessionFor(root, None): _*)).get
        status(all) === OK
        contentAsString(all) must contain(other.email).and(contain("Root Anna")).and(contain("Bohdan"))
        // the verified-email clause of the explanation: root's only (an admin's report has no such groups)
        contentAsString(all) must contain("For root, also accounts that share a verified email address")
        html must not(contain("verified email address"))
      }
    }

    "keep one account apart from the others, then the rest, for good; a pair kept apart still linked by a third" in {
      testDbApp { implicit app =>
        val ac = adminContest(adminName = Some("Admin Ten"))
        val (admin, contest) = (ac.admin, ac.contest)
        val id = contest.getId
        val n = Unique.tag()
        val a = person("Portion A", Unique.email("a", "example.org"), contest.id, wiki = Some(s"Screener$n"))
        val b = person("Portion B", Unique.email("b", "example.org"), contest.id, wiki = Some(s"screener$n"))
        val c = person("Portion C", Unique.email("c", "example.org"), contest.id, wiki = Some(s"Screener$n"))

        val html = contentAsString(page(admin, id))
        html must contain("Keep separate from the others").and(contain("Keep all separate"))

        val (r, lines) = accountLog(LogCapture.ids(accounts = admin.id)) {
          val r = keep(admin, contest.id, Seq(a, b, c), Some(a))
          status(r)
          r
        }
        status(r) === SEE_OTHER
        redirectLocation(r) must beSome(routes.DuplicateAccountsController.report(id).url)
        flash(r).get("duplicates") must beSome("duplicates.kept.apart")
        keptRows(a, b, c) === List(
          (a.getId, b.getId, "kept_apart", admin.getId, Some(admin.getId), contest.id),
          (a.getId, c.getId, "kept_apart", admin.getId, Some(admin.getId), contest.id))
        lines === Seq(
          s"accounts_kept_apart byAccountId=${admin.getId} contestId=$id pairs=${a.getId}:${b.getId},${a.getId}:${c.getId}")
        groups(admin, contest.id) === Seq(idsOf(b, c))

        // the same POST again: the group has changed, nothing recorded
        val again = keep(admin, contest.id, Seq(a, b, c), Some(a))
        flash(again).get("duplicates") must beSome("duplicates.changed")
        keptRows(a, b, c).size === 2

        status(keep(admin, contest.id, Seq(b, c))) === SEE_OTHER
        groups(admin, contest.id) must beEmpty
        contentAsString(page(admin, id)) must contain("No possible duplicates.")

        // a pair kept apart (d, e) stays in the group while a third (f) links them, and says so
        val d = person("D", Unique.email("d", "example.org"), contest.id, wiki = Some(s"Linked$n"))
        val e = person("E", Unique.email("e", "example.org"), contest.id, wiki = Some(s"Linked$n"))
        val f = person("F", Unique.email("f", "example.org"), contest.id, wiki = Some(s"Linked$n"))
        DuplicateAccounts.keepSeparate(loaded(admin), contest.id, idsOf(d, e), None) === DuplicateAccounts.KeptApart(1)
        groups(admin, contest.id) === Seq(idsOf(d, e, f))
        contentAsString(page(admin, id)) must contain(
          s"Kept separate already, but linked through the others: D (#${d.getId}) and E (#${e.getId}).")
      }
    }

    "refuse Keep separate to an admin of only some of the accounts' contests, writing nothing" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, adminName = Some("Admin Ten"))
        val (admin, contest, other) = (ac.admin, ac.contests(0), ac.contests(1))
        val n = Unique.tag()
        val a = person("A", Unique.email("a", "example.org"), contest.id, wiki = Some(s"Twice$n"))
        val b = person("B", Unique.email("b", "example.org"), other.id, wiki = Some(s"Twice$n"))
        val r = keep(admin, contest.id, Seq(a, b))
        status(r) === FORBIDDEN
        keptRows(a, b) must beEmpty
        // nor accounts not in one group of the report (made up, or another contest's)
        val c = person("C", Unique.email("c", "example.org"), other.id, wiki = Some(s"Elsewhere$n"))
        val d = person("D", Unique.email("d", "example.org"), other.id, wiki = Some(s"Elsewhere$n"))
        flash(keep(admin, contest.id, Seq(c, d))).get("duplicates") must beSome("duplicates.changed")
        flash(keep(admin, contest.id, Seq(a, c))).get("duplicates") must beSome("duplicates.changed")
        status(route(app,
          FakeRequest(POST, s"/admin/duplicates/keep-separate?contestId=${contest.getId}")
            .withSession(sessionFor(admin, contest.id): _*).withFormUrlEncodedBody("account" -> "x"))
          .get) === BAD_REQUEST
        keptRows(a, b, c, d) must beEmpty
      }
    }

    "give signed-out users, organizers, jurors, inactive members and other contests' admins nothing" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val Seq(contest, other) = newContests(2)
        val (c, o) = (contest.getId, other.getId)
        val n = Unique.tag()
        val a = person("Anna A", Unique.email("a", "example.org"), contest.id, wiki = Some(s"Anna$n"))
        val b = person("Anna B", Unique.email("b", "example.org"), contest.id, wiki = Some(s"anna$n"))

        val signedOut = route(app, FakeRequest(GET, s"/admin/duplicates?contestId=$c")).get
        status(signedOut) === SEE_OTHER
        redirectLocation(signedOut) must beSome(startWith("/auth"))
        val signedOutPost = route(app,
          FakeRequest(POST, s"/admin/duplicates/keep-separate?contestId=$c")
            .withFormUrlEncodedBody("account" -> a.getId.toString, "account" -> b.getId.toString))
          .get
        status(signedOutPost) === SEE_OTHER
        redirectLocation(signedOutPost) must beSome(startWith("/auth"))

        val organizer = person("Org", Unique.email("org"), contest.id, "organizer")
        val juror = person("Juror", Unique.email("juror"), contest.id)
        val inactive = person("Inactive", Unique.email("inactive"), contest.id, "no")
        val board = person("Board", Unique.email("board"), contest.id, "board")
        for (user <- Seq(organizer, juror, inactive, board)) {
          val r = page(user, c)
          status(r) === FORBIDDEN
          contentAsString(r) must not(contain("Anna"))
          status(keep(user, contest.id, Seq(a, b))) === FORBIDDEN
          status(
            route(app, FakeRequest(GET, "/admin/duplicates/all").withSession(sessionFor(user, contest.id): _*)).get) ===
            FORBIDDEN
        }
        // an admin of another contest, from its session's contest or this one's
        val otherAdmin = person("Other Admin", Unique.email("admin20"), other.id, "admin")
        for (current <- Seq(o, c)) {
          val r = route(app,
            FakeRequest(GET, s"/admin/duplicates?contestId=$c")
              .withSession(sessionFor(otherAdmin, Some(current)): _*))
            .get
          status(r) === FORBIDDEN
          contentAsString(r) must not(contain("Anna"))
          val k = route(app,
            FakeRequest(POST, s"/admin/duplicates/keep-separate?contestId=$c")
              .withSession(sessionFor(otherAdmin, Some(current)): _*)
              .withFormUrlEncodedBody("account" -> a.getId.toString, "account" -> b.getId.toString))
            .get
          status(k) === FORBIDDEN
        }
        // an admin of the contest has no full report, nor its Keep separate (root's)
        val admin = person("Admin Ten", Unique.email("admin"), contest.id, "admin")
        status(
          route(app, FakeRequest(GET, "/admin/duplicates/all").withSession(sessionFor(admin, contest.id): _*)).get) ===
          FORBIDDEN
        status(keep(admin, None, Seq(a, b))) === FORBIDDEN
        keptRows(a, b) must beEmpty
      }
    }

    "need the CSRF token for Keep separate, root's on the full report, through the router [R-06]" in {
      withCsrfApp { app =>
        implicit val a: Application = app
        val root = verifiedRoot()
        val n = Unique.tag()
        val x = person("X", Unique.email("x", "example.org"), None, wiki = Some(s"Pair$n"))
        val y = person("Y", Unique.email("y", "example.org"), None, wiki = Some(s"Pair$n"))
        val sessionToken = csrfToken(app)
        def request(token: Option[String]) = FakeRequest(POST, "/admin/duplicates/keep-separate")
          .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
          .withSession(Secured.UserName -> root.email, "csrfToken" -> sessionToken)
          .withFormUrlEncodedBody(Seq("account" -> x.getId.toString, "account" -> y.getId.toString) ++
            token.map("csrfToken" -> _): _*)
        status(route(app, request(None)).get) === FORBIDDEN
        keptRows(x, y) must beEmpty
        status(route(app, request(Some(sessionToken))).get) === SEE_OTHER
        keptRows(x, y).map(r => (r._1, r._2, r._3, r._6)) === List((x.getId, y.getId, "kept_apart", None))
      }
    }
  }
}
