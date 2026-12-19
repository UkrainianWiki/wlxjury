package controllers
package account.members

import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.{
  AccountChangeJdbc,
  AccountTokenJdbc,
  ContestJuryJdbc,
  User,
  UserContest,
  UserContestJdbc,
  UserIdentity,
  UserIdentityJdbc
}
import org.apache.pekko.stream.Materializer
import play.api.Application
import play.api.mvc.Result
import play.api.test._
import scalikejdbc._
import services.{AccountNotices, AddFromContest, UserService}
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.SignIn.sessionFor
import testkit.TestData
import testkit.{AccountTestSupport, AppDbSpec, RecordingMail}

import scala.concurrent.Future

/** "Add people from another of your contests" on the users page ([[AddFromContest]], asked for on
  * 2026-11-18): the contest's admins pick one of their other contests (root: any), see its members
  * as the search shows accounts, none ticked, and add some, each as the search adds an account by
  * id, recorded with the source contest and with a notice in the tool for its owner. Organizers,
  * jurors, other contests' admins and signed-out users get nothing; a source the admin doesn't
  * administer, or an id that is not one of its members, is a 404.
  */
class AddFromContestSpec extends AppDbSpec with AccountTestSupport {

  private def join(user: User, contestId: Long, role: String): User = {
    TestData.addMembership(user.getId, contestId, role)
    user
  }

  private def page(by: User, contestId: Long, query: String = "")(implicit app: Application): Future[Result] =
    route(app,
      FakeRequest(GET, s"/admin/users/add-from?contestId=$contestId$query")
        .withSession(sessionFor(by, Some(contestId)): _*))
      .get

  private def add(by: User, contestId: Long, from: String, picks: Seq[(String, String)], send: Boolean = false)(
      implicit app: Application): Future[Result] =
    route(app,
      FakeRequest(POST, s"/admin/users/add-from?contestId=$contestId")
        .withSession(sessionFor(by, Some(contestId)): _*)
        .withFormUrlEncodedBody(Seq("from" -> from) ++ picks.flatMap { case (id, role) =>
          Seq("accountId" -> id, s"role-$id" -> role)
        } ++ (if (send) Seq("sendInvitation" -> "true") else Nil): _*))
      .get

  /** The summary's count of one invitation (users.add.from.result). */
  private val Invited1 =
    "Invited, as their email address isn't verified yet (the role is given once they accept the invitation): 1."

  private def delete(user: User): Unit =
    DB.autoCommit(implicit s => sql"UPDATE users SET deleted_at = NOW() WHERE id = ${user.getId}".update.apply())

  /** The rows of the member list: each one's id and whether its box is disabled. */
  private def rows(html: String): Seq[(Long, Boolean)] =
    """<input class="form-check-input add-from-pick" type="checkbox" name="accountId" value="(\d+)"\s+id="add-from-\d+"\s*(disabled)?""".r
      .findAllMatchIn(html).map(m => m.group(1).toLong -> (m.group(2) != null)).toSeq

  "the member list of another of the admin's contests [A-30]" should {

    "offer the admin's other contests, the newest first, and list a source's members, none ticked" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val admin = adminContest(contests = Seq(10, 20, 30, 40), alsoAdminOf = Seq(20, 40), named = true).admin
        // an organizer of 30, not its admin: not a source
        join(admin, 30, "organizer")
        val anna = person("Anna Juror", "anna@example.org", Some(20))
        val bohdan = person("Bohdan Org", "bohdan@example.org", Some(20), "organizer", wiki = Some("BohdanWiki"),
          wikiVerified = true)
        val member = join(person("Already Member", "member@example.org", Some(10)), 20, "jury")
        val wikiOnly = person("Wiki Only", "", Some(20), password = None, wiki = Some("WikiOnly"))
        val gone = person("Gone Person", "gone@example.org", Some(20))
        delete(gone)
        val rootAccount = join(verifiedRoot(), 20, "jury")
        // a member of 20 who is also in a contest the admin doesn't administer: shown, address in full
        val elsewhere = join(person("Elsewhere", "elsewhere@example.org", Some(30)), 20, "jury")

        val picker = page(admin, 10)
        status(picker) === OK
        header(CACHE_CONTROL, picker) must beSome("no-store")
        val pickerHtml = contentAsString(picker)
        val options = """<option value="(\d+)"""".r.findAllMatchIn(pickerHtml).map(_.group(1).toLong).toSeq
        options === Seq(40L, 20L)
        pickerHtml must contain("contest40 2040 in")
        pickerHtml must not(contain("id=\"add-from-form\""))

        val (listed, listLines) = accountLog {
          val r = page(admin, 10, "&from=20")
          status(r)
          r
        }
        status(listed) === OK
        listLines === Seq(s"add_from_list byAccountId=${admin.getId} contestId=10 sourceContestId=20 rows=6")
        val html = contentAsString(listed)
        // a row whose role here would be Admin is bold
        html must beMatching(
          s"""(?s).*<tr class="add-from-row add-from-blocked fw-bold">\\s*<td>\\s*<input[^>]*value="${admin.getId}".*""")
        rows(html).toMap === Map(anna.getId -> false, bohdan.getId -> false, member.getId -> true,
          wikiOnly.getId -> false,
          elsewhere.getId -> false, admin.getId -> true)
        // nothing ticked: no checked box, "Send an invitation email" included
        val form = html.substring(html.indexOf("id=\"add-from-form\""),
          html.indexOf("</form>", html.indexOf("id=\"add-from-form\"")))
        form must not(contain("checked"))
        html must contain("""id="add-from-send"""")
        // each with the role they have there, as their select's default
        html must contain(s"""name="role-${bohdan.getId}"""")
        html must beMatching(s"""(?s).*id="add-from-role-${bohdan.getId}".*?<option value="organizer" selected>.*""")
        html must contain("Already in this contest (Juror).")
        // known only by a wiki account nobody verified: tickable (the maintainer, 2026-11-18)
        html must contain("WikiOnly")
        html must contain("anna@example.org").and(contain("elsewhere@example.org"))
        html must contain("BohdanWiki")
        // never a deleted account, nor a root account for an admin
        html must not(contain("Gone Person")).and(not(contain("root@example.com")))
        rows(html).map(_._1) must not(contain(rootAccount.getId))

        // the role filter
        val jurors = contentAsString(page(admin, 10, "&from=20&role=jury"))
        rows(jurors).map(_._1).toSet === Set(anna.getId, member.getId, wikiOnly.getId, elsewhere.getId)
        jurors must contain("aria-current=\"page\"")
        rows(contentAsString(page(admin, 10, "&from=20&role=organizer"))).map(_._1) === Seq(bohdan.getId)
        // an unknown filter is none
        rows(contentAsString(page(admin, 10, "&from=20&role=root"))).size === 6
      }
    }

    "let root pick any contest and see its root accounts; link from the users page only with a source" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        createContests(10, 20)
        val root = verifiedRoot()
        val other = join(verifiedRoot("root2@example.com"), 20, "jury")
        val anna = person("Anna", "anna@example.org", Some(20))
        val html = contentAsString(page(root, 10, "&from=20"))
        rows(html).map(_._1).toSet === Set(other.getId, anna.getId)

        val users = contentAsString(route(app,
          FakeRequest(GET, "/admin/users?contestId=10")
            .withSession(sessionFor(root, Some(10)): _*))
          .get)
        users must contain("""href="/admin/users/add-from?contestId=10"""")
        // an admin of this contest only: no link
        val lone = person("Lone Admin", "lone@example.com", Some(10), "admin")
        val loneUsers = contentAsString(route(app,
          FakeRequest(GET, "/admin/users?contestId=10")
            .withSession(sessionFor(lone, Some(10)): _*))
          .get)
        loneUsers must not(contain("/admin/users/add-from"))
        contentAsString(page(lone, 10)) must contain("You are an admin of no other contest.")
      }
    }
  }

  "adding people from another of the admin's contests [A-30]" should {

    "join a verified account and a wiki-only one, invite an unverified one, unmailed, logged with the source, each with a notice" in {
      testDbApp { implicit app =>
        val admin = adminContest(contests = Seq(10, 20), alsoAdminOf = Seq(20), adminName = Some("Admin Ten")).admin
        val verified = person("Verified", "verified@example.org", Some(20), "organizer")
        // a role without access in the source: the email rule decides (only an access role vouches)
        val unverified = person("Unverified", "unverified@example.org", Some(20), "board", verified = false)
        val member = join(person("Member", "member@example.org", Some(10)), 20, "jury")
        // known only by a wiki account nobody verified: no password, no email (it joins, and needs a
        // link to sign in), and with a password (no invitation can reach it: skipped)
        val wikiOnly = person("Wiki Only", "", Some(20), password = None, wiki = Some("WikiOnly"))
        val wikiPassword = person("Wiki Password", "", Some(20), "board", verified = false, wiki = Some("WikiPassword"))

        val (r, lines) = accountLog {
          val r = add(admin, 10, "20",
            Seq(verified.getId -> "organizer", unverified.getId -> "jury",
              member.getId -> "admin", wikiOnly.getId -> "jury", wikiPassword.getId -> "jury")
              .map { case (id, role) => id.toString -> role })
          status(r)
          r
        }
        status(r) === SEE_OTHER
        redirectLocation(r) must beSome(routes.UserController.users(Some(10)).url)
        val message = flash(r).get("users-added").get
        message must contain("Joined the contest: 2. " + Invited1 + " Skipped: 2.")
        message must contain("People with a Juror, Organizer or Admin role in the other contest join at once")
        message must contain("already in this contest: 1").and(contain("no email for an invitation"))
        message must contain("Joined without an email or a password: 1.")
        // the admin of both contests may create its link
        message must not(contain("a link from root"))
        message must contain("Invitations not emailed, as chosen: 1.")
        message must contain("Each person added will see a notice in the tool when they next sign in.")

        UserContestJdbc.find(verified.getId, 10) must beSome(UserContest(verified.getId, 10, "organizer"))
        UserContestJdbc.find(unverified.getId, 10) must beNone
        AccountTokenJdbc.findByUser(unverified.getId).filter(_.live).map(t => (t.contestId, t.role, t.unsent)) ===
          Seq((Some(10L), Some("jury"), true))
        // the member keeps their role; the wiki-only account joins, the one with a password doesn't
        UserContestJdbc.find(member.getId, 10) must beSome(UserContest(member.getId, 10, "jury"))
        UserContestJdbc.find(wikiOnly.getId, 10) must beSome(UserContest(wikiOnly.getId, 10, "jury"))
        UserContestJdbc.find(wikiPassword.getId, 10) must beNone
        AccountTokenJdbc.findByUser(wikiPassword.getId) must beEmpty

        // the change log, with the source contest
        AccountChangeJdbc.findByUser(verified.getId, Some(10), 10).map(c => (c.field, c.newValue, c.comment)) ===
          Seq((AccountChangeJdbc.Role, Some("organizer"), Some("from contest #20")))
        AccountChangeJdbc.findByUser(unverified.getId, Some(10), 10).map(c => (c.field, c.comment)) ===
          Seq((AccountChangeJdbc.Invitation, Some("from contest #20")))
        AccountChangeJdbc.findByUser(member.getId, Some(10), 10) must beEmpty
        AccountChangeJdbc.findByUser(wikiOnly.getId, Some(10), 10).map(c => (c.field, c.comment)) ===
          Seq((AccountChangeJdbc.Role, Some("from contest #20")))

        // the notice in the tool, as the search's add gives
        AccountNotices.pending(verified.getId, 0L).map(n => (n.contestName, n.role, n.byName, n.invited)) ===
          Seq(("contest10 2010 in Andorra", "organizer", "Admin Ten", false))
        AccountNotices.pending(unverified.getId, 0L).map(n => (n.role, n.invited)) === Seq(("jury", true))
        AccountNotices.pending(wikiOnly.getId, 0L).map(n => (n.role, n.invited)) === Seq(("jury", false))

        lines must contain(s"add_from_contest byAccountId=${admin.getId} contestId=10 sourceContestId=20 requested=5 " +
          "joined=2 invited=1 skipped=2 sendInvitation=false needLink=1 admins=0 already_member=1 no_email=1")
      }
    }

    "mail nothing unless asked, and mail the invitation from the tool's sender when ticked" in {
      testDbApp { implicit app =>
        val admin = adminContest(contests = Seq(10, 20), alsoAdminOf = Seq(20), named = true).admin
        val first = person("First", "first@example.org", Some(20), "board", verified = false)
        val second = person("Second", "second@example.org", Some(20), "board", verified = false)
        val joined = person("Joined", "joined@example.org", Some(20))
        val mail = new RecordingMail
        val service = userService(mail)
        implicit val messages: play.api.i18n.Messages = messagesOf
        val contest = ContestJuryJdbc.findById(10).get
        val source = ContestJuryJdbc.findById(20).get

        val unmailed =
          AddFromContest.add(service, admin, source, contest, Seq(first.getId -> "jury", joined.getId -> "jury"),
            sendInvitation = false)
        (unmailed.joined, unmailed.invited, unmailed.notMailed) === ((1, 1, 1))
        mail.sent must beEmpty

        val mailed =
          AddFromContest.add(service, admin, source, contest, Seq(second.getId -> "jury"), sendInvitation = true)
        (mailed.invited, mailed.notMailed, mailed.mailFailed) === ((1, 0, 0))
        mail.recipients === Seq("second@example.org")
        mail.sent.head._1.email === service.systemSender.email
        // never a mail to the owner besides: their notice is in the tool
        AccountNotices.pending(second.getId, 0L).map(_.invited) === Seq(true)
      }
    }

    "say when nobody was ticked, and refuse a role that isn't one or an id that isn't a number" in {
      testDbApp { implicit app =>
        val admin = adminContest(contests = Seq(10, 20), alsoAdminOf = Seq(20), named = true).admin
        val anna = person("Anna", "anna@example.org", Some(20))
        val none = add(admin, 10, "20", Nil)
        status(none) === SEE_OTHER
        redirectLocation(none) must beSome(routes.AddFromContestController.page(Some(10), Some(20)).url)
        flash(none).get("add-from") must beSome("users.add.from.none.ticked")

        status(add(admin, 10, "20", Seq(anna.getId.toString -> "root"))) === BAD_REQUEST
        status(add(admin, 10, "20", Seq(anna.getId.toString -> ""))) === BAD_REQUEST
        status(add(admin, 10, "20", Seq("x" -> "jury"))) === BAD_REQUEST
        status(add(admin, 10, "", Seq(anna.getId.toString -> "jury"))) === BAD_REQUEST
        UserContestJdbc.find(anna.getId, 10) must beNone
      }
    }
  }

  "who may add people from another contest [A-30]" should {

    "offer the users page's link only where the admin has another contest to add from (root: any)" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        def usersPage(by: User, contestId: Long) =
          route(app,
            FakeRequest(GET, s"/admin/users?contestId=$contestId")
              .withSession(sessionFor(by, Some(contestId)): _*))
            .get
        def linked(r: Future[Result]) = contentAsString(r).contains("add-from-link")
        // an admin of 10 and 20: 20 is a source for 10
        val admin = adminContest(contests = Seq(10, 20, 30), alsoAdminOf = Seq(20)).admin
        val withSource = usersPage(admin, 10)
        status(withSource) === OK
        linked(withSource) must beTrue
        // as a signed-in request loads the account, with its memberships
        AddFromContest.hasSources(User.withMemberships(Seq(admin)).head, 10) must beTrue
        // an admin of 30 only: no other contest to add from
        val only = person("Only Admin", "only30@example.org", Some(30), "admin")
        val noSource = usersPage(only, 30)
        status(noSource) === OK
        linked(noSource) must beFalse
        AddFromContest.hasSources(User.withMemberships(Seq(only)).head, 30) must beFalse
        // root: any contest is a source
        val rootPage = usersPage(verifiedRoot(), 30)
        status(rootPage) === OK
        linked(rootPage) must beTrue
        // another contest's admin and an organizer: the page is refused, no link
        val organizer = person("Organizer", "org10@example.org", Some(10), "organizer")
        for (r <- Seq(usersPage(only, 10), usersPage(organizer, 10))) {
          status(r) === FORBIDDEN
          linked(r) must beFalse
        }
        ok
      }
    }

    "offer root no link where every other contest is retired, as the list of sources is then empty" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        createContests(10, 20, 30)
        val root = verifiedRoot()
        def linked() = contentAsString(route(app,
          FakeRequest(GET, "/admin/users?contestId=10").withSession(sessionFor(root, Some(10)): _*)).get)
          .contains("add-from-link")
        linked() must beTrue
        DB.autoCommit(implicit s => sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = 20".update.apply())
        // one other contest not retired: still a source
        linked() must beTrue
        AddFromContest.hasSources(root, 10) must beTrue
        DB.autoCommit(implicit s => sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = 30".update.apply())
        (linked() must beFalse) and (AddFromContest.hasSources(root, 10) must beFalse) and
          (AddFromContest.sources(root, 10) must beEmpty)
      }
    }

    "give organizers, jurors, inactive members and other contests' admins nothing" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val target = person("Target", "target@example.org", Some(20))
        val users = Seq("organizer", "jury", "no", "staff").map { role =>
          join(person(role, s"$role@example.com", Some(10), role), 20, "admin")
        }
        for (user <- users) {
          status(page(user, 10, "&from=20")) === FORBIDDEN
          status(add(user, 10, "20", Seq(target.getId.toString -> "jury"))) === FORBIDDEN
        }
        // an admin of the source only, for this contest: from its own session's contest or this one's
        val otherAdmin = person("Other Admin", "admin20@example.com", Some(20), "admin")
        for (current <- Seq(20L, 10L)) {
          val r = route(app,
            FakeRequest(POST, "/admin/users/add-from?contestId=10")
              .withSession(sessionFor(otherAdmin, Some(current)): _*)
              .withFormUrlEncodedBody("from" -> "20", "accountId" -> target.getId.toString,
                s"role-${target.getId}" -> "jury"))
            .get
          status(r) === FORBIDDEN
        }
        UserContestJdbc.find(target.getId, 10) must beNone
      }
    }

    "refuse a source the admin doesn't administer, this contest itself, and a forged id, adding nobody" in {
      testDbApp { implicit app =>
        createContests(10, 20, 30, 40)
        val admin = join(join(person("Admin", "admin@example.com", Some(10), "admin"), 20, "admin"), 30, "organizer")
        val inSource = person("In Source", "in20@example.org", Some(20))
        val in30 = person("In Thirty", "in30@example.org", Some(30))
        val in40 = person("In Forty", "in40@example.org", Some(40))

        for (from <- Seq("30", "40", "10", "999")) {
          status(page(admin, 10, s"&from=$from")) === NOT_FOUND
          status(add(admin, 10, from, Seq(in30.getId.toString -> "jury"))) === NOT_FOUND
        }
        // a member of another contest, with a member of the source: nobody is added
        val (forged, lines) = accountLog {
          val r = add(admin, 10, "20", Seq(inSource.getId.toString -> "jury", in40.getId.toString -> "jury"))
          status(r)
          r
        }
        status(forged) === NOT_FOUND
        lines === Seq(s"add_from_contest_refused byAccountId=${admin.getId} contestId=10 sourceContestId=20 " +
          "requested=2 reason=not_member")
        status(add(admin, 10, "20", Seq("999999" -> "jury"))) === NOT_FOUND
        // a deleted member of the source, and a root account (only root sees root): 404 too
        val gone = person("Gone", "gone@example.org", Some(20))
        delete(gone)
        status(add(admin, 10, "20", Seq(gone.getId.toString -> "jury"))) === NOT_FOUND
        val rootAccount = join(verifiedRoot(), 20, "jury")
        status(add(admin, 10, "20", Seq(rootAccount.getId.toString -> "jury"))) === NOT_FOUND
        Seq(inSource, in30, in40, gone, rootAccount).flatMap(u => UserContestJdbc.find(u.getId, 10)) must beEmpty
        AccountTokenJdbc.findByUser(inSource.getId) must beEmpty

        // root may take people from any contest
        val root = verifiedRoot("root2@example.com")
        val byRoot = add(root, 10, "40", Seq(in40.getId.toString -> "jury"))
        status(byRoot) === SEE_OTHER
        UserContestJdbc.find(in40.getId, 10) must beSome(UserContest(in40.getId, 10, "jury"))
      }
    }

    "send signed-out users to sign in" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val target = person("Target", "target@example.org", Some(20))
        val get = route(app, FakeRequest(GET, "/admin/users/add-from?contestId=10&from=20")).get
        status(get) === SEE_OTHER
        redirectLocation(get) must beSome(startWith("/auth"))
        val post = route(app,
          FakeRequest(POST, "/admin/users/add-from?contestId=10")
            .withFormUrlEncodedBody("from" -> "20", "accountId" -> target.getId.toString,
              s"role-${target.getId}" -> "jury"))
          .get
        status(post) === SEE_OTHER
        redirectLocation(post) must beSome(startWith("/auth"))
        UserContestJdbc.find(target.getId, 10) must beNone
      }
    }

    "need the CSRF token, through the router" in {
      withCsrfApp { app =>
        implicit val a: Application = app
        val ac = adminContest(contests = Seq(10, 20), alsoAdminOf = Seq(20), named = true)
        val (contests, admin) = (ac.contests, ac.admin)
        val target = person("Target", "target@example.org", Some(20))
        val sessionToken = csrfToken(app)
        def request(token: Option[String]) = FakeRequest(POST, "/admin/users/add-from?contestId=10")
          .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
          .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> "10", "csrfToken" -> sessionToken)
          .withFormUrlEncodedBody(Seq("from" -> "20", "accountId" -> target.getId.toString,
            s"role-${target.getId}" -> "jury") ++ token.map("csrfToken" -> _): _*)
        status(route(app, request(None)).get) === FORBIDDEN
        UserContestJdbc.find(target.getId, 10) must beNone
        status(route(app, request(Some(sessionToken))).get) === SEE_OTHER
        UserContestJdbc.find(target.getId, 10) must beSome(UserContest(target.getId, 10, "jury"))
        contests must haveSize(2)
      }
    }
  }

  "the source contest in the change log, and the people the add leaves out [A-30]" should {

    "show the source contest by name with a link on Account changes, the edit page and the owner's notice" in {
      testDbApp { implicit app =>
        val admin = adminContest(contests = Seq(10, 20), alsoAdminOf = Seq(20), named = true).admin
        val anna = person("Anna", "anna@example.org", Some(20))
        status(add(admin, 10, "20", Seq(anna.getId.toString -> "jury"))) === SEE_OTHER
        val shown =
          """<a href="/admin/users?contestId=20" class="account-change-from">from contest20 2020 in Andorra (#20)</a>"""
        val changes = route(app,
          FakeRequest(GET, "/admin/account-changes?contestId=10")
            .withSession(sessionFor(admin, Some(10)): _*))
          .get
        status(changes) === OK
        contentAsString(changes) must contain(shown)
        val edit = route(app,
          FakeRequest(GET, s"/users/edit/${anna.getId}?contestId=10")
            .withSession(sessionFor(admin, Some(10)): _*))
          .get
        status(edit) === OK
        contentAsString(edit) must contain(shown)
        AccountNotices.pending(anna.getId, 0L).map(_.fromContest) === Seq(Some("contest20 2020 in Andorra (#20)"))
        val own =
          route(app, FakeRequest(GET, s"/users/edit/${anna.getId}").withSession(sessionFor(anna, Some(20)): _*)).get
        contentAsString(own) must contain("You were added from contest20 2020 in Andorra (#20).")
        // the contest gone: the comment as written
        DB.autoCommit(implicit s =>
          sql"UPDATE account_change SET comment = 'from contest #999' WHERE user_id = ${anna.getId}".update.apply())
        val after = contentAsString(route(app,
          FakeRequest(GET, "/admin/account-changes?contestId=10")
            .withSession(sessionFor(admin, Some(10)): _*))
          .get)
        after must contain("from contest #999").and(not(contain("/admin/users?contestId=999")))
      }
    }

    "mark a live invitee, skip them on a second add, and leave their invitation as it was" in {
      testDbApp { implicit app =>
        val admin = adminContest(contests = Seq(10, 20), alsoAdminOf = Seq(20), named = true).admin
        val unverified = person("Unverified", "unverified@example.org", Some(20), "board", verified = false)
        flash(add(admin, 10, "20", Seq(unverified.getId.toString -> "jury"))).get("users-added") must
          beSome(contain(Invited1))
        val token = AccountTokenJdbc.findByUser(unverified.getId).filter(_.live)
        token must haveSize(1)
        rows(contentAsString(page(admin, 10, "&from=20"))).toMap.get(unverified.getId) must beSome(true)
        contentAsString(page(admin, 10, "&from=20")) must contain("Invited already")
        val again = add(admin, 10, "20", Seq(unverified.getId.toString -> "organizer"))
        flash(again).get("users-added") must beSome(contain("Skipped: 1.").and(contain("invited already: 1")))
        AccountTokenJdbc.findByUser(unverified.getId).filter(_.live).map(t => (t.id, t.role)) ===
          token.map(t => (t.id, Some("jury")))
      }
    }

    "count the Admins given, and tell when only root can share a link" in {
      testDbApp { implicit app =>
        val admin = adminContest(contests = Seq(10, 20, 30), alsoAdminOf = Seq(20), named = true).admin
        val anna = person("Anna", "anna@example.org", Some(20))
        // no email, no password, and also in a contest this admin doesn't administer
        val wikiOnly = join(person("Wiki Only", "", Some(20), password = None, wiki = Some("WikiOnly")), 30, "jury")
        val r = add(admin, 10, "20", Seq(anna.getId.toString -> "admin", wikiOnly.getId.toString -> "jury"))
        val message = flash(r).get("users-added").get
        message must contain("Joined the contest: 2.").and(contain("Given the Admin role: 1."))
        message must contain("Joined without an email or a password: 1.")
        message must contain("Of those, you may not create a link for 1: they sign in with a link from root.")
        UserContestJdbc.find(anna.getId, 10) must beSome(UserContest(anna.getId, 10, "admin"))
      }
    }

    "mail the contest's greeting to those who join at once only when the box is ticked" in {
      testDbApp { implicit app =>
        val admin = adminContest(contests = Seq(10, 20), alsoAdminOf = Seq(20), named = true).admin
        val first = person("First", "first@example.org", Some(20))
        val second = person("Second", "second@example.org", Some(20))
        val mail = new RecordingMail
        val service = userService(mail)
        implicit val messages: play.api.i18n.Messages = messagesOf
        val contest = ContestJuryJdbc.findById(10).get
        val source = ContestJuryJdbc.findById(20).get
        contest.greeting.use must beTrue
        AddFromContest.add(service, admin, source, contest, Seq(first.getId -> "jury"),
          sendInvitation = false).joined === 1
        mail.sent must beEmpty
        AddFromContest.add(service, admin, source, contest, Seq(second.getId -> "jury"),
          sendInvitation = true).joined === 1
        mail.recipients === Seq("second@example.org")
      }
    }

    "count a member without a password as joined, need no password for Google sign-in, and tell nobody added with No role" in {
      testDbApp { implicit app =>
        val admin = adminContest(contests = Seq(10, 20), alsoAdminOf = Seq(20), named = true).admin
        val noPassword = person("No Password", "nopass@example.org", Some(20), password = None)
        val google = person("Google", "google@example.org", Some(20), password = None)
        DB.autoCommit(implicit s =>
          UserIdentityJdbc.create(UserIdentity("google", "g-sub", google.getId, Some("google@example.org"))))
        val noRole = person("No Role", "norole@example.org", Some(20), User.NO_ROLE)
        val board = person("Board", "board@example.org", Some(20))
        val juror = person("Juror", "juror@example.org", Some(20))
        val mail = new RecordingMail
        // Google offered on the configured host (wlxjury.host's: no request here)
        val service = userServiceWith(mail,
          app.configuration ++ play.api.Configuration(
            "oauth.google.clientId" -> "google-client", "oauth.google.clientSecret" -> "google-secret",
            "oauth.google.hosts" -> Seq("jury.wle.org.ua")))
        implicit val messages: play.api.i18n.Messages = messagesOf
        val contest = ContestJuryJdbc.findById(10).get
        val source = ContestJuryJdbc.findById(20).get

        val outcome = AddFromContest.add(service, admin, source, contest,
          Seq(noPassword.getId -> "jury",
            google.getId -> "jury", noRole.getId -> User.NO_ROLE, board.getId -> User.BOARD_ROLE, juror.getId -> "jury"),
          sendInvitation = true)
        (outcome.joined, outcome.invited, outcome.noPassword, outcome.noticed) === ((5, 0, 1, 4))
        val message = outcome.message
        message must contain("Joined the contest: 5.")
        message must contain("Of those who joined, without a password yet: 1. The role is theirs already; " +
          "the invitation only lets them set a password.")
        message must contain("Each person added will see a notice in the tool when they next sign in.")

        // the password invitation only where it signs in with nothing else
        AccountTokenJdbc.findByUser(noPassword.getId).map(t => (t.purpose, t.role)) ===
          Seq((AccountTokenJdbc.Invitation, None))
        AccountTokenJdbc.findByUser(google.getId) must beEmpty
        // mailed: that invitation, and the greeting to the Google account and the Juror; nothing for No role or Board
        mail.recipients.sorted === Seq("google@example.org", "juror@example.org", "nopass@example.org")
        mail.sent.find(_._2.email == "nopass@example.org").get._4 must contain("/invitation/")
        mail.sent.find(_._2.email == "google@example.org").get._4 must not(contain("/invitation/"))

        // a notice for each but No role, whose membership is there all the same
        UserContestJdbc.find(noRole.getId, 10) must beSome(UserContest(noRole.getId, 10, User.NO_ROLE))
        AccountNotices.pending(noRole.getId, 0L) must beEmpty
        AccountNotices.pending(board.getId, 0L).map(n => (n.role, n.invited)) === Seq((User.BOARD_ROLE, false))
        AccountNotices.pending(juror.getId, 0L).map(n => (n.role, n.invited)) === Seq(("jury", false))
        AccountNotices.pending(google.getId, 0L).map(n => (n.role, n.invited)) === Seq(("jury", false))

        // only people added with No role: nobody gets a notice, and the result doesn't promise one
        val other = person("Other No Role", "other@example.org", Some(20), User.NO_ROLE)
        val quiet = AddFromContest.add(service, admin, source, contest, Seq(other.getId -> User.NO_ROLE),
          sendInvitation = true)
        (quiet.joined, quiet.noticed) === ((1, 0))
        quiet.message must not(contain("will see a notice"))
      }
    }

    "leave people whose role there is No role out of Tick all shown, with a word why" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val admin = adminContest(contests = Seq(10, 20), alsoAdminOf = Seq(20), named = true).admin
        val noRole = person("No Role", "norole@example.org", Some(20), User.NO_ROLE)
        val html = contentAsString(page(admin, 10, "&from=20"))
        html must beMatching(s"""(?s).*id="add-from-role-${noRole.getId}".*?<option value="no" selected>.*""")
        html must contain("""aria-describedby="add-from-all-help"""")
        html must contain(
          """<div class="form-text" id="add-from-all-help" >Leaves out people whose role here is No role""")
        // without anyone with No role there: the hint is there for the script, hidden, describing nothing
        TestData.setRole(noRole.getId, 20, "jury")
        val without = contentAsString(page(admin, 10, "&from=20"))
        without must contain("""<div class="form-text" id="add-from-all-help" hidden>""")
        without must not(contain("""aria-describedby="add-from-all-help""""))
      }
    }

    "refuse more than the most people one add takes, and a source where the actor is no longer an admin" in {
      testDbApp { implicit app =>
        val admin = adminContest(contests = Seq(10, 20), alsoAdminOf = Seq(20), named = true).admin
        val anna = person("Anna", "anna@example.org", Some(20))
        val many = (1L to (AddFromContest.MaxPeople + 1).toLong).map(id => id.toString -> "jury")
        status(add(admin, 10, "20", many)) === BAD_REQUEST
        // made a juror of the source: no longer a source
        DB.autoCommit(implicit s =>
          sql"UPDATE user_contest SET role = 'jury' WHERE user_id = ${admin.getId} AND contest_id = 20".update.apply())
        status(page(admin, 10, "&from=20")) === NOT_FOUND
        status(add(admin, 10, "20", Seq(anna.getId.toString -> "jury"))) === NOT_FOUND
        UserContestJdbc.find(anna.getId, 10) must beNone
      }
    }
  }

  /** A service whose add runs `before` (with the account's id) and then the real add, or hands back
    * what `after` makes of its result: a race, or a failure after the add, simulated.
    */
  private def serviceWith(mail: RecordingMail, before: Long => Unit = _ => (),
      after: UserService.SearchAdded => UserService.SearchAdded = identity)(implicit app: Application): UserService =
    new UserService(mail, app.configuration, tx = PoolTxRunner) {
      override protected def mailInBackground(send: => Unit): Unit = send
      override def addAccountToContest(creator: User, accountId: Long, contest: org.intracer.wmua.ContestJury,
          role: String, sendInvitation: Boolean, tellOwner: Boolean, comment: String, keepLiveInvitation: Boolean,
          fromSource: Option[Long])(
          implicit messages: play.api.i18n.Messages, linkHost: services.LinkHost): UserService.SearchAdded = {
        before(accountId)
        after(super.addAccountToContest(creator, accountId, contest, role, sendInvitation, tellOwner, comment,
          keepLiveInvitation, fromSource))
      }
    }

  "members of the source with an access role join whatever their email (the maintainer, 2026-12-10) [A-30]" should {

    /** The unsalted SHA-1 of the password, as hex: a legacy hash (PasswordHasher), still signing in. */
    def legacy(password: String): String =
      java.security.MessageDigest.getInstance("SHA-1").digest(password.getBytes("UTF-8")).map("%02x".format(_)).mkString

    /** A member of `contestId` with `role` in one account state: the email verified or not, a modern
      * (bcrypt) or legacy hash, or no password (Google or Wikimedia sign-in only), with or without an
      * email; or as recent accounts are: created by an add (no password, unverified, an unsent
      * invitation), and then a mailed invitation or a shared link accepted, or a Google identity.
      */
    def inState(state: String, role: String, contestId: Long, setter: User): User = {
      val email = s"$role-$state@example.org"
      val (mail, password, verified) = state match {
        case "verified-legacy"   => (email, Some(legacy("secret")), true)
        case "verified-modern"   => (email, Some(hash("secret")), true)
        case "verified-nopass"   => (email, None, true)
        case "nopass-noemail"    => ("", None, false)
        case "unverified-legacy" => (email, Some(legacy("secret")), false)
        case "unverified-modern" => (email, Some(hash("secret")), false)
        // created by an add, and nothing since / a link accepted / Google sign-in
        case _ => (email, None, false)
      }
      val u = TestData.createAccount(User(s"$role $state", mail, None, Set(role), password, Some(contestId),
        wikiAccount = Option.when(mail.isEmpty)(s"Wiki $role $state"),
        emailVerifiedAt = Option.when(verified)(java.time.ZonedDateTime.now)))
      def invitation(shared: Boolean) = TestData.createLink(u.getId, AccountTokenJdbc.Invitation,
        email, Some(contestId), None, setter.id, shared = shared, unsent = !shared, logCreated = false)._2
      state match {
        case "fresh-invitee"              => invitation(shared = false)
        case "mailed-invitation-accepted" =>
          services.AccountTokenService.acceptPasswordLink(invitation(shared = false),
            hash("chosen")).isRight must beTrue
        case "shared-link-accepted" =>
          services.AccountTokenService.acceptPasswordLink(invitation(shared = true), hash("chosen")).isRight must beTrue
        case "google-only" =>
          // signed in with Google once: the invitation accepted by the provider, the identity linked
          invitation(shared = false)
          services.AccountTokenService.acceptByProvider(u.getId, email)((acc, s) => {
            db.scalikejdbc.UserIdentityJdbc.create(db.scalikejdbc.UserIdentity("google", s"g-$role", acc.getId))(s)
            Right(())
          }).isRight must beTrue
        case _ => ()
      }
      User.findById(u.getId).get
    }

    val states = Seq("verified-legacy", "verified-modern", "verified-nopass", "nopass-noemail", "unverified-legacy",
      "unverified-modern", "fresh-invitee", "mailed-invitation-accepted", "shared-link-accepted", "google-only")

    /** Each person's end state in contest 10: their membership's role, and the live invitations into it. */
    def endState(u: User): String = {
      val member = UserContestJdbc.find(u.getId, 10).map(m => s"member:${m.role}")
      val tokens = AccountTokenJdbc.findByUser(u.getId).filter(t => t.live && t.contestId.contains(10L))
        .map(t => s"invited:${t.role.getOrElse("-")}${if (t.unsent) "/unsent" else ""}")
      (member.toSeq ++ tokens).mkString("+") match { case "" => "nothing"; case x => x }
    }

    def describeState(u: User): String = {
      val a = User.findById(u.getId).get
      s"pw=${a.password.map(p => if (services.PasswordHasher.isLegacy(p)) "legacy" else "modern").getOrElse("none")} " +
        s"verified=${a.emailVerified} email=${a.emailLo.nonEmpty}"
    }

    def matrix(actorOf: () => User, send: Boolean = false)(implicit app: Application): (Map[String, String], String) = {
      createContests(10, 20)
      val actor = actorOf()
      val setter = if (actor.isRoot) actor else account("setter@example.com", None, "no", root = true, verified = true)
      val people = for (role <- Seq("admin", "jury"); state <- states)
        yield (s"$role/$state", role, inState(state, role, 20, setter))
      // the states as built: a shared link leaves the address unverified, a mailed invitation proves it
      people.collect {
        case (key, _, u) if key.endsWith("link-accepted") || key.endsWith("invitation-accepted") =>
          key -> describeState(u)
      }.toMap.view.mapValues(_.contains("verified=true")).toMap ===
        Map("admin/shared-link-accepted" -> false, "jury/shared-link-accepted" -> false,
          "admin/mailed-invitation-accepted" -> true, "jury/mailed-invitation-accepted" -> true)
      val r = add(actor, 10, "20", people.map { case (_, role, u) => u.getId.toString -> role }, send = send)
      status(r) === SEE_OTHER
      (people.map { case (key, _, u) => key -> endState(u) }.toMap, flash(r).get("users-added").getOrElse(""))
    }

    // every one joins with the role kept, nobody is invited
    val expected = (for (role <- Seq("admin", "jury"); state <- states) yield s"$role/$state" -> s"member:$role").toMap

    "join every account state, admins as Admins and jurors as Jurors, for an admin of both contests" in {
      testDbApp { implicit app =>
        val ((outcome, message), lines) = accountLog(matrix(() =>
          join(person("Admin Both", "both@example.com", Some(10), "admin"), 20, "admin")))
        outcome === expected
        message must contain("Joined the contest: 20. Invited, as their email address isn't verified yet")
        message must not(contain("People with a Juror"))
        // a join the email rule alone wouldn't have given, by ids: an unverified address with a password
        // (unverified-legacy, unverified-modern, shared-link-accepted), of each role
        lines.count(_.startsWith("account_joined_unverified via=add_from_contest ")) === 6
        lines.filter(_.startsWith("account_joined_unverified")).forall(l =>
          l.contains("contestId=10 sourceContestId=20 role=") && !l.contains("@")) must beTrue
      }
    }

    "join every account state for root" in {
      testDbApp { implicit app =>
        matrix(() => verifiedRoot())._1 === expected
      }
    }

    "record the join in the account change log with the source, as any add from it" in {
      testDbApp { implicit app =>
        val admin = adminContest(contests = Seq(10, 20), alsoAdminOf = Seq(20), named = true).admin
        val shared = person("Shared", "shared@example.org", Some(20), "admin", verified = false)
        flash(add(admin, 10, "20", Seq(shared.getId.toString -> "admin"))).get("users-added") must
          beSome(contain("Joined the contest: 1.").and(contain("Given the Admin role: 1.")))
        UserContestJdbc.find(shared.getId, 10) must beSome(UserContest(shared.getId, 10, "admin"))
        AccountTokenJdbc.findByUser(shared.getId) must beEmpty
        AccountChangeJdbc.findByUser(shared.getId, Some(10), 10).map(c => (c.field, c.newValue, c.comment)) ===
          Seq((AccountChangeJdbc.Role, Some("admin"), Some("from contest #20")))
        // still unverified: only an add from a contest vouches, a typed address doesn't
        User.findById(shared.getId).get.emailVerified must beFalse
      }
    }
  }

  "the members' join without a verified email, refused unless every condition holds under the row lock [A-30]" should {

    /** Contests 10 (the target), 20 (the source) and 30; an admin of 10 and 20; an unverified
      * account with a password, an Admin of 20 (`role`) unless `inSource` is false (an Admin of 30).
      */
    def setUp(inSource: Boolean = true, role: String = "admin"): (User, User, org.intracer.wmua.ContestJury,
        org.intracer.wmua.ContestJury) = {
      val admin = adminContest(contests = Seq(10, 20, 30), alsoAdminOf = Seq(20, 30), named = true).admin
      val target = person("Target", "target@example.org", Some(if (inSource) 20L else 30L), role, verified = false)
      (admin, target, ContestJuryJdbc.findById(10).get, ContestJuryJdbc.findById(20).get)
    }

    def addAs(service: UserService, actor: User, target: User, contest: org.intracer.wmua.ContestJury,
        source: org.intracer.wmua.ContestJury)(implicit app: Application): UserService.Added = {
      implicit val messages: play.api.i18n.Messages = messagesOf
      service.addAccountToContest(actor, target.getId, contest, "admin", comment = UserService.fromContestComment(20),
        fromSource = source.id).added
    }

    def invitedOnly(target: User) = {
      UserContestJdbc.find(target.getId, 10) must beNone
      AccountTokenJdbc.findByUser(target.getId).filter(_.live).map(t => (t.contestId, t.role)) ===
        Seq((Some(10L), Some("admin")))
    }

    "the service checks the source membership itself: a forged source, a third contest's member, an invitation" in {
      testDbApp { implicit app =>
        val (admin, target, contest, source) = setUp(inSource = false)
        addAs(userService(new RecordingMail), admin, target, contest, source) must beAnInstanceOf[UserService.Invited]
        invitedOnly(target)
        // through the page: a 404, nothing added
        status(add(admin, 10, "20", Seq(target.getId.toString -> "admin"))) === NOT_FOUND
      }
    }

    "a membership of the source gone after the list was read: an invitation" in {
      testDbApp { implicit app =>
        val (admin, target, contest, source) = setUp()
        val stale = serviceWith(new RecordingMail,
          before = id =>
            DB.autoCommit(implicit s =>
              sql"DELETE FROM user_contest WHERE user_id = $id AND contest_id = 20".update.apply()))
        implicit val messages: play.api.i18n.Messages = messagesOf
        AddFromContest.add(stale, admin, source, contest, Seq(target.getId -> "admin"),
          sendInvitation = false).invited === 1
        invitedOnly(target)
      }
    }

    "a role without access in the source vouches for nothing: an invitation" in {
      testDbApp { implicit app =>
        val (admin, target, contest, source) = setUp(role = "no")
        addAs(userService(new RecordingMail), admin, target, contest, source) must beAnInstanceOf[UserService.Invited]
        invitedOnly(target)
      }
    }

    "an actor who doesn't administer both contests, or whose Admin row went meanwhile: an invitation" in {
      testDbApp { implicit app =>
        val (admin, target, contest, source) = setUp()
        val service = userService(new RecordingMail)
        // an admin of the target only
        val targetOnly = person("Target Only", "only@example.com", Some(10), "admin")
        addAs(service, targetOnly, target, contest, source) must beAnInstanceOf[UserService.Invited]
        invitedOnly(target)
        // an organizer and a juror of both
        for ((role, n) <- Seq("organizer" -> 1, "jury" -> 2)) {
          val other = join(person(s"$role both", s"$role-both@example.com", Some(10), role), 20, role)
          addAs(service, other, target, contest, source) must beAnInstanceOf[UserService.Invited]
          UserContestJdbc.find(target.getId, 10) must beNone
        }
        // the admin's Admin row of the source changed after the page checked it (an inactive role)
        DB.autoCommit(implicit s => sql"DELETE FROM account_token WHERE user_id = ${target.getId}".update.apply())
        val raced = serviceWith(new RecordingMail, before = _ => TestData.setMembership(admin.getId, 20, "no"))
        implicit val messages: play.api.i18n.Messages = messagesOf
        val outcome =
          AddFromContest.add(raced, admin, source, contest, Seq(target.getId -> "admin"), sendInvitation = false)
        (outcome.joined, outcome.invited) === ((0, 1))
        invitedOnly(target)
      }
    }

    "a source retired meanwhile: an invitation" in {
      testDbApp { implicit app =>
        val (admin, target, contest, source) = setUp()
        DB.autoCommit(implicit s => sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = 20".update.apply())
        addAs(userService(new RecordingMail), admin, target, contest, source) must beAnInstanceOf[UserService.Invited]
        invitedOnly(target)
      }
    }

    "a retired account, an account in a join and a series admin (root's only): nothing added" in {
      testDbApp { implicit app =>
        val (admin, target, contest, source) = setUp()
        val service = userService(new RecordingMail)
        // in a join: held while its job has failed
        DB.autoCommit(implicit s => sql"""INSERT INTO job (kind, status, subject_id, params, state)
          VALUES ('account_join', 'failed', 999999, JSON_OBJECT('joinedId', ${target.getId}), '{}')""".update.apply())
        addAs(service, admin, target, contest, source) must beAnInstanceOf[UserService.InJoin]
        DB.autoCommit(implicit s => sql"DELETE FROM job".update.apply())
        // a series admin: root's only, for an admin no such account
        val seriesAdmin = person("Series", "series@example.org", Some(20), "admin", verified = false)
        DB.localTx { implicit s =>
          val series = db.scalikejdbc.SeriesJdbc.create("A SERIES", None, None, None, admin.getId)
          db.scalikejdbc.SeriesAdminJdbc.create(series, seriesAdmin.getId, 2020, admin.getId, None)
        }
        addAs(service, admin, seriesAdmin, contest, source) must throwA[UserService.AccountNotFound]
        UserContestJdbc.find(seriesAdmin.getId, 10) must beNone
        // retired: none
        delete(target)
        addAs(service, admin, target, contest, source) must throwA[UserService.AccountNotFound]
        UserContestJdbc.find(target.getId, 10) must beNone
        AccountTokenJdbc.findByUser(target.getId).filter(_.live) must beEmpty
      }
    }

    "signed out, or an organizer of both, through the page: nothing added" in {
      testDbApp { implicit app =>
        val (_, target, _, _) = setUp()
        val organizer = join(person("Org", "org@example.com", Some(10), "organizer"), 20, "organizer")
        status(add(organizer, 10, "20", Seq(target.getId.toString -> "admin"))) === FORBIDDEN
        val signedOut = route(app,
          FakeRequest(POST, "/admin/users/add-from?contestId=10")
            .withFormUrlEncodedBody("from" -> "20", "accountId" -> target.getId.toString,
              s"role-${target.getId}" -> "admin"))
          .get
        status(signedOut) must beOneOf(SEE_OTHER, UNAUTHORIZED, FORBIDDEN)
        UserContestJdbc.find(target.getId, 10) must beNone
        AccountTokenJdbc.findByUser(target.getId) must beEmpty
      }
    }

    "an actor who administers the source but not the target, or is retired: an invitation" in {
      testDbApp { implicit app =>
        val (admin, target, contest, source) = setUp()
        val service = userService(new RecordingMail)
        // an Admin of the source, an Organizer of the target (the page would refuse them; the service too)
        val sourceOnly = join(person("Source Only", "source-only@example.com", Some(20), "admin"), 10, "organizer")
        addAs(service, sourceOnly, target, contest, source) must beAnInstanceOf[UserService.Invited]
        invitedOnly(target)
        // retired since the session read them: their rows are still there
        DB.autoCommit(implicit s => sql"DELETE FROM account_token WHERE user_id = ${target.getId}".update.apply())
        delete(admin)
        addAs(service, admin, target, contest, source) must beAnInstanceOf[UserService.Invited]
        invitedOnly(target)
      }
    }

    "a target retired meanwhile, also for root: an invitation" in {
      testDbApp { implicit app =>
        val (_, target, contest, source) = setUp()
        val root = verifiedRoot()
        DB.autoCommit(implicit s => sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = 10".update.apply())
        addAs(userService(new RecordingMail), root, target, contest, source) must beAnInstanceOf[UserService.Invited]
        invitedOnly(target)
      }
    }

    "the source being the target: the person is a member already, nothing changes" in {
      testDbApp { implicit app =>
        val (admin, target, _, source) = setUp()
        addAs(userService(new RecordingMail), admin, target, source, source) must
          beAnInstanceOf[UserService.AlreadyMember]
        UserContestJdbc.find(target.getId, 20) must beSome(UserContest(target.getId, 20, "admin"))
        AccountTokenJdbc.findByUser(target.getId) must beEmpty
      }
    }

    "a live invitation made after the check loses its role when the person joins" in {
      testDbApp { implicit app =>
        val (admin, target, contest, source) = setUp()
        val mail = new RecordingMail
        implicit val messages: play.api.i18n.Messages = messagesOf
        // another add's invitation as Juror, made between this add's check and its add
        val racing = serviceWith(mail,
          before = id => {
            userService(new RecordingMail).invite(admin, User.findById(id).get, Some(contest), Some("jury"),
              mail = false);
            ()
          })
        AddFromContest.add(racing, admin, source, contest, Seq(target.getId -> "admin"),
          sendInvitation = false).joined === 1
        UserContestJdbc.find(target.getId, 10) must beSome(UserContest(target.getId, 10, "admin"))
        // no live invitation left to set Juror on acceptance
        AccountTokenJdbc.findByUser(target.getId).filter(t => t.live && t.role.nonEmpty) must beEmpty
      }
    }
  }

  "an add racing another add, or failing after it [A-30]" should {

    "count a person retired between joining and their password invitation as retired, not joined" in {
      testDbApp { implicit app =>
        val admin = adminContest(contests = Seq(10, 20), alsoAdminOf = Seq(20), named = true).admin
        val gone = person("Gone", "gone@example.org", Some(20), password = None)
        implicit val messages: play.api.i18n.Messages = messagesOf
        val contest = ContestJuryJdbc.findById(10).get
        val source = ContestJuryJdbc.findById(20).get
        // the join committed; the account retired before its invitation (A-4)
        val retiring = serviceWith(new RecordingMail,
          after = r =>
            r.copy(added = r.added match {
              case UserService.JoinedContest(u, _) => UserService.JoinedContest(u, UserService.Mail.Retired)
              case other                           => other
            }))
        val outcome =
          AddFromContest.add(retiring, admin, source, contest, Seq(gone.getId -> "jury"), sendInvitation = true)
        (outcome.joined, outcome.noPassword, outcome.skipped) === ((0, 0, Map(AddFromContest.Skip.Retired -> 1)))
        outcome.message must contain("retired meanwhile: 1")
      }
    }

    "keep a live invitation made after the check, under the account's row lock: untouched, no mail" in {
      testDbApp { implicit app =>
        val admin = adminContest(contests = Seq(10, 20), alsoAdminOf = Seq(20), named = true).admin
        val unverified = person("Unverified", "unverified@example.org", Some(20), "board", verified = false)
        val mail = new RecordingMail
        implicit val messages: play.api.i18n.Messages = messagesOf
        val contest = ContestJuryJdbc.findById(10).get
        val source = ContestJuryJdbc.findById(20).get
        // the other add's invitation, made between this add's check and its add
        val racing = serviceWith(mail,
          before = id => {
            userService(new RecordingMail).invite(admin, User.findById(id).get, Some(contest), Some("jury"),
              mail = false);
            ()
          })
        val outcome = AddFromContest.add(racing, admin, source, contest, Seq(unverified.getId -> "organizer"),
          sendInvitation = true)
        (outcome.joined, outcome.invited, outcome.skipped) === ((0, 0, Map(AddFromContest.Skip.Invited -> 1)))
        mail.sent must beEmpty
        val live = AccountTokenJdbc.findByUser(unverified.getId).filter(_.live)
        live.map(t => (t.role, t.unsent)) === Seq((Some("jury"), true))
        AccountChangeJdbc.findByUser(unverified.getId, Some(10), 10).map(_.comment) === Seq(None)

        // the service path with the flag: the same; without it (every other caller), as before
        val service = userService(mail)
        service.addAccountToContest(admin, unverified.getId, contest, "jury", sendInvitation = true,
          keepLiveInvitation = true) must beLike {
          case UserService.SearchAdded(UserService.AlreadyInvited(_), UserService.SearchNotice.NotNeeded) => ok
        }
        mail.sent must beEmpty
        AccountTokenJdbc.findByUser(unverified.getId).filter(_.live).map(_.id) === live.map(_.id)
        service.addAccountToContest(admin, unverified.getId, contest, "jury", sendInvitation = true) must beLike {
          case UserService.SearchAdded(UserService.Invited(_, UserService.Mail.Sent), _) => ok
        }
        mail.recipients === Seq("unverified@example.org")
        AccountTokenJdbc.findByUser(unverified.getId).filter(_.live).map(_.id) must not(beEqualTo(live.map(_.id)))
      }
    }

    "count a person the add joined when a read after it fails, log a reference, and still sum up" in {
      testDbApp { implicit app =>
        val admin = adminContest(contests = Seq(10, 20), alsoAdminOf = Seq(20), named = true).admin
        val anna = person("Anna", "anna@example.org", Some(20))
        implicit val messages: play.api.i18n.Messages = messagesOf
        val contest = ContestJuryJdbc.findById(10).get
        val source = ContestJuryJdbc.findById(20).get
        // an account without an id: the read of its membership after the add fails
        val failing = serviceWith(new RecordingMail,
          after = r =>
            r.copy(added = r.added match {
              case UserService.JoinedContest(u, m) => UserService.JoinedContest(u.copy(id = None), m)
              case other                           => other
            }))
        val (outcome, lines) = accountLog(AddFromContest.add(failing, admin, source, contest,
          Seq(anna.getId -> "jury"), sendInvitation = false))
        (outcome.joined, outcome.skippedCount, outcome.reference.nonEmpty) === ((1, 0, true))
        UserContestJdbc.find(anna.getId, 10) must beSome(UserContest(anna.getId, 10, "jury"))
        lines.exists(
          _.startsWith(s"add_from_contest_failed ref=${outcome.reference.get} accountId=${anna.getId} ")) must
          beTrue
        lines.exists(_.contains("step=summary")) must beTrue
        lines.exists(_.startsWith(s"add_from_contest byAccountId=${admin.getId} contestId=10 sourceContestId=20 " +
          "requested=1 joined=1 invited=0 skipped=0")) must beTrue
      }
    }
  }
}
