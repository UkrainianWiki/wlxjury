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
import db.scalikejdbc.{SeriesAdminJdbc, SeriesJdbc}
import org.apache.pekko.stream.Materializer
import org.intracer.wmua.ContestJury
import play.api.Application
import play.api.Configuration
import play.api.i18n.Messages
import play.api.mvc.Result
import play.api.test._
import scalikejdbc._
import services.{AccountNotices, AddFromContest, UserService}
import services.{AccountTokenService, LinkHost, PasswordHasher}
import testkit.CleanTablesEachExample
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.LogCapture
import testkit.SerialGroup
import testkit.SignIn.sessionFor
import testkit.TestData
import testkit.{AccountTestSupport, AppDbSpec, RecordingMail, Unique}

import java.security.MessageDigest
import java.time.ZonedDateTime
import scala.concurrent.Future

/** "Add people from another of your contests" on the users page ([[AddFromContest]], asked for on
  * 2026-11-18): the contest's admins pick one of their other contests (root: any), see its members
  * as the search shows accounts, none ticked, and add some, each as the search adds an account by
  * id, recorded with the source contest and with a notice in the tool for its owner. Organizers,
  * jurors, other contests' admins and signed-out users get nothing; a source the admin doesn't
  * administer, or an id that is not one of its members, is a 404.
  */
class AddFromContestSpec extends AppDbSpec with AccountTestSupport with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "empties the tables before each example (CleanTablesEachExample)"

  override protected def cleanTablesReason: String =
    "root's sources are every other contest of the database: an example needs them all retired, which only its own can be"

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
    sql"UPDATE users SET deleted_at = NOW() WHERE id = ${user.getId}".update.apply()

  /** The rows of the member list: each one's id and whether its box is disabled. */
  private def rows(html: String): Seq[(Long, Boolean)] =
    """<input class="form-check-input add-from-pick" type="checkbox" name="accountId" value="(\d+)"\s+id="add-from-\d+"\s*(disabled)?""".r
      .findAllMatchIn(html).map(m => m.group(1).toLong -> (m.group(2) != null)).toSeq

  "the member list of another of the admin's contests [A-30]" should {

    "offer the admin's other contests, the newest first, and list a source's members, none ticked" in {
      testDbApp { implicit app =>
        val annaEmail = Unique.email("anna", "example.org")
        val bohdanEmail = Unique.email("bohdan", "example.org")
        val memberEmail = Unique.email("member", "example.org")
        val goneEmail = Unique.email("gone", "example.org")
        val elsewhereEmail = Unique.email("elsewhere", "example.org")
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 4, alsoAdminOf = Seq(1, 3), named = true)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val thirdId = ac.contests(2).getId
        val fourthId = ac.contests(3).getId
        // the fourth a year older than the other: the year orders them, against their ids
        sql"UPDATE contest_jury SET year = 2025 WHERE id = $fourthId".update.apply()
        // an organizer of the third, not its admin: not a source
        join(admin, thirdId, "organizer")
        val anna = person("Anna Juror", annaEmail, Some(otherId))
        val (bohdanWiki, wikiOnlyName) = (Unique.wikiName("BohdanWiki"), Unique.wikiName("WikiOnly"))
        val bohdan = person("Bohdan Org", bohdanEmail, Some(otherId), "organizer", wiki = Some(bohdanWiki),
          wikiVerified = true)
        val member = join(person("Already Member", memberEmail, Some(contestId)), otherId, "jury")
        val wikiOnly = person("Wiki Only", "", Some(otherId), password = None, wiki = Some(wikiOnlyName))
        val gone = person("Gone Person", goneEmail, Some(otherId))
        delete(gone)
        val rootAccount = join(verifiedRoot(), otherId, "jury")
        // a member of the source who is also in a contest the admin doesn't administer: shown, address in full
        val elsewhere = join(person("Elsewhere", elsewhereEmail, Some(thirdId)), otherId, "jury")

        val picker = page(admin, contestId)
        status(picker) === OK
        header(CACHE_CONTROL, picker) must beSome("no-store")
        val pickerHtml = contentAsString(picker)
        val options = """<option value="(\d+)"""".r.findAllMatchIn(pickerHtml).map(_.group(1).toLong).toSeq
        options === Seq(otherId, fourthId)
        pickerHtml must contain(s"${ac.contests(3).name} 2025 in")
        pickerHtml must not(contain("id=\"add-from-form\""))

        val (listed, listLines) = accountLog(LogCapture.everyThread) {
          val r = page(admin, contestId, s"&from=$otherId")
          status(r)
          r
        }
        status(listed) === OK
        listLines === Seq(
          s"add_from_list byAccountId=${admin.getId} contestId=$contestId sourceContestId=$otherId rows=6")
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
        html must contain(wikiOnlyName)
        html must contain(annaEmail).and(contain(elsewhereEmail))
        html must contain(bohdanWiki)
        // never a deleted account, nor a root account for an admin
        html must not(contain("Gone Person")).and(not(contain(rootAccount.email)))
        rows(html).map(_._1) must not(contain(rootAccount.getId))

        // the role filter
        val jurors = contentAsString(page(admin, contestId, s"&from=$otherId&role=jury"))
        rows(jurors).map(_._1).toSet === Set(anna.getId, member.getId, wikiOnly.getId, elsewhere.getId)
        jurors must contain("aria-current=\"page\"")
        rows(contentAsString(page(admin, contestId, s"&from=$otherId&role=organizer"))).map(_._1) === Seq(bohdan.getId)
        // an unknown filter is none
        rows(contentAsString(page(admin, contestId, s"&from=$otherId&role=root"))).size === 6
      }
    }

    "let root pick any contest and see its root accounts; link from the users page only with a source" in {
      testDbApp { implicit app =>
        val root2Email = Unique.email("root2")
        val annaEmail = Unique.email("anna", "example.org")
        val loneEmail = Unique.email("lone")
        implicit val mat: Materializer = app.materializer
        val Seq(contestId, otherId) = newContests(2).map(_.getId)
        val root = verifiedRoot()
        val other = join(verifiedRoot(root2Email), otherId, "jury")
        val anna = person("Anna", annaEmail, Some(otherId))
        val html = contentAsString(page(root, contestId, s"&from=$otherId"))
        rows(html).map(_._1).toSet === Set(other.getId, anna.getId)

        val users = contentAsString(route(app,
          FakeRequest(GET, s"/admin/users?contestId=$contestId")
            .withSession(sessionFor(root, Some(contestId)): _*))
          .get)
        users must contain(s"""href="/admin/users/add-from?contestId=$contestId"""")
        // an admin of this contest only: no link
        val lone = person("Lone Admin", loneEmail, Some(contestId), "admin")
        val loneUsers = contentAsString(route(app,
          FakeRequest(GET, s"/admin/users?contestId=$contestId")
            .withSession(sessionFor(lone, Some(contestId)): _*))
          .get)
        loneUsers must not(contain("/admin/users/add-from"))
        contentAsString(page(lone, contestId)) must contain("You are an admin of no other contest.")
      }
    }
  }

  "adding people from another of the admin's contests [A-30]" should {

    "join a verified account and a wiki-only one, invite an unverified one, unmailed, logged with the source, each with a notice" in {
      testDbApp { implicit app =>
        val verifiedEmail = Unique.email("verified", "example.org")
        val unverifiedEmail = Unique.email("unverified", "example.org")
        val memberEmail = Unique.email("member", "example.org")
        val ac = adminContest(contests = 2, alsoAdminOf = Seq(1), adminName = Some("Admin Ten"))
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val verified = person("Verified", verifiedEmail, Some(otherId), "organizer")
        // a role without access in the source: the email rule decides (only an access role vouches)
        val unverified = person("Unverified", unverifiedEmail, Some(otherId), "board", verified = false)
        val member = join(person("Member", memberEmail, Some(contestId)), otherId, "jury")
        // known only by a wiki account nobody verified: no password, no email (it joins, and needs a
        // link to sign in), and with a password (no invitation can reach it: skipped)
        val wikiOnly = person("Wiki Only", "", Some(otherId), password = None, wiki = Some(Unique.wikiName("WikiOnly")))
        val wikiPassword =
          person("Wiki Password", "", Some(otherId), "board", verified = false,
            wiki = Some(Unique.wikiName("WikiPassword")))

        val (r, lines) = accountLog(LogCapture.everyThread) {
          val r = add(admin, contestId, otherId.toString,
            Seq(verified.getId -> "organizer", unverified.getId -> "jury",
              member.getId -> "admin", wikiOnly.getId -> "jury", wikiPassword.getId -> "jury")
              .map { case (id, role) => id.toString -> role })
          status(r)
          r
        }
        status(r) === SEE_OTHER
        redirectLocation(r) must beSome(routes.UserController.users(Some(contestId)).url)
        val message = flash(r).get("users-added").get
        message must contain("Joined the contest: 2. " + Invited1 + " Skipped: 2.")
        message must contain("People with a Juror, Organizer or Admin role in the other contest join at once")
        message must contain("already in this contest: 1").and(contain("no email for an invitation"))
        message must contain("Joined without an email or a password: 1.")
        // the admin of both contests may create its link
        message must not(contain("a link from root"))
        message must contain("Invitations not emailed, as chosen: 1.")
        message must contain("Each person added will see a notice in the tool when they next sign in.")

        UserContestJdbc.find(verified.getId, contestId) must beSome(UserContest(verified.getId, contestId, "organizer"))
        UserContestJdbc.find(unverified.getId, contestId) must beNone
        AccountTokenJdbc.findByUser(unverified.getId).filter(_.live).map(t => (t.contestId, t.role, t.unsent)) ===
          Seq((Some(contestId), Some("jury"), true))
        // the member keeps their role; the wiki-only account joins, the one with a password doesn't
        UserContestJdbc.find(member.getId, contestId) must beSome(UserContest(member.getId, contestId, "jury"))
        UserContestJdbc.find(wikiOnly.getId, contestId) must beSome(UserContest(wikiOnly.getId, contestId, "jury"))
        UserContestJdbc.find(wikiPassword.getId, contestId) must beNone
        AccountTokenJdbc.findByUser(wikiPassword.getId) must beEmpty

        // the change log, with the source contest
        AccountChangeJdbc.findByUser(verified.getId, Some(contestId), 10).map(c => (c.field, c.newValue, c.comment)) ===
          Seq((AccountChangeJdbc.Role, Some("organizer"), Some(s"from contest #$otherId")))
        AccountChangeJdbc.findByUser(unverified.getId, Some(contestId), 10).map(c => (c.field, c.comment)) ===
          Seq((AccountChangeJdbc.Invitation, Some(s"from contest #$otherId")))
        AccountChangeJdbc.findByUser(member.getId, Some(contestId), 10) must beEmpty
        AccountChangeJdbc.findByUser(wikiOnly.getId, Some(contestId), 10).map(c => (c.field, c.comment)) ===
          Seq((AccountChangeJdbc.Role, Some(s"from contest #$otherId")))

        // the notice in the tool, as the search's add gives
        AccountNotices.pending(verified.getId, 0L).map(n => (n.contestName, n.role, n.byName, n.invited)) ===
          Seq((s"${ac.contest.name} ${ac.contest.year} in Andorra", "organizer", "Admin Ten", false))
        AccountNotices.pending(unverified.getId, 0L).map(n => (n.role, n.invited)) === Seq(("jury", true))
        AccountNotices.pending(wikiOnly.getId, 0L).map(n => (n.role, n.invited)) === Seq(("jury", false))

        lines must contain(
          s"add_from_contest byAccountId=${admin.getId} contestId=$contestId sourceContestId=$otherId requested=5 " +
            "joined=2 invited=1 skipped=2 sendInvitation=false needLink=1 admins=0 already_member=1 no_email=1")
      }
    }

    "mail nothing unless asked, and mail the invitation from the tool's sender when ticked" in {
      testDbApp { implicit app =>
        val firstEmail = Unique.email("first", "example.org")
        val secondEmail = Unique.email("second", "example.org")
        val joinedEmail = Unique.email("joined", "example.org")
        val ac = adminContest(contests = 2, alsoAdminOf = Seq(1), named = true)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val first = person("First", firstEmail, Some(otherId), "board", verified = false)
        val second = person("Second", secondEmail, Some(otherId), "board", verified = false)
        val joined = person("Joined", joinedEmail, Some(otherId))
        val mail = new RecordingMail
        val service = userService(mail)
        implicit val messages: Messages = messagesOf
        val contest = ContestJuryJdbc.findById(contestId).get
        val source = ContestJuryJdbc.findById(otherId).get

        val unmailed =
          AddFromContest.add(service, admin, source, contest, Seq(first.getId -> "jury", joined.getId -> "jury"),
            sendInvitation = false)
        (unmailed.joined, unmailed.invited, unmailed.notMailed) === ((1, 1, 1))
        mail.sent must beEmpty

        val mailed =
          AddFromContest.add(service, admin, source, contest, Seq(second.getId -> "jury"), sendInvitation = true)
        (mailed.invited, mailed.notMailed, mailed.mailFailed) === ((1, 0, 0))
        mail.recipients === Seq(secondEmail)
        mail.sent.head._1.email === service.systemSender.email
        // never a mail to the owner besides: their notice is in the tool
        AccountNotices.pending(second.getId, 0L).map(_.invited) === Seq(true)
      }
    }

    "say when nobody was ticked, and refuse a role that isn't one or an id that isn't a number" in {
      testDbApp { implicit app =>
        val annaEmail = Unique.email("anna", "example.org")
        val ac = adminContest(contests = 2, alsoAdminOf = Seq(1), named = true)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val anna = person("Anna", annaEmail, Some(otherId))
        val none = add(admin, contestId, otherId.toString, Nil)
        status(none) === SEE_OTHER
        redirectLocation(none) must beSome(routes.AddFromContestController.page(Some(contestId), Some(otherId)).url)
        flash(none).get("add-from") must beSome("users.add.from.none.ticked")

        status(add(admin, contestId, otherId.toString, Seq(anna.getId.toString -> "root"))) === BAD_REQUEST
        status(add(admin, contestId, otherId.toString, Seq(anna.getId.toString -> ""))) === BAD_REQUEST
        status(add(admin, contestId, otherId.toString, Seq("x" -> "jury"))) === BAD_REQUEST
        status(add(admin, contestId, "", Seq(anna.getId.toString -> "jury"))) === BAD_REQUEST
        UserContestJdbc.find(anna.getId, contestId) must beNone
      }
    }
  }

  "who may add people from another contest [A-30]" should {

    "offer the users page's link only where the admin has another contest to add from (root: any)" in {
      testDbApp { implicit app =>
        val only30Email = Unique.email("only30", "example.org")
        val org10Email = Unique.email("org10", "example.org")
        implicit val mat: Materializer = app.materializer
        def usersPage(by: User, contestId: Long) =
          route(app,
            FakeRequest(GET, s"/admin/users?contestId=$contestId")
              .withSession(sessionFor(by, Some(contestId)): _*))
            .get
        def linked(r: Future[Result]) = contentAsString(r).contains("add-from-link")
        // an admin of the first two: the second is a source for the first
        val ac = adminContest(contests = 3, alsoAdminOf = Seq(1))
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val thirdId = ac.contests(2).getId
        val withSource = usersPage(admin, contestId)
        status(withSource) === OK
        linked(withSource) must beTrue
        // as a signed-in request loads the account, with its memberships
        AddFromContest.hasSources(User.withMemberships(Seq(admin)).head, contestId) must beTrue
        // an admin of the third only: no other contest to add from
        val only = person("Only Admin", only30Email, Some(thirdId), "admin")
        val noSource = usersPage(only, thirdId)
        status(noSource) === OK
        linked(noSource) must beFalse
        AddFromContest.hasSources(User.withMemberships(Seq(only)).head, thirdId) must beFalse
        // root: any contest is a source
        val rootPage = usersPage(verifiedRoot(), thirdId)
        status(rootPage) === OK
        linked(rootPage) must beTrue
        // another contest's admin and an organizer: the page is refused, no link
        val organizer = person("Organizer", org10Email, Some(contestId), "organizer")
        for (r <- Seq(usersPage(only, contestId), usersPage(organizer, contestId))) {
          status(r) === FORBIDDEN
          linked(r) must beFalse
        }
        ok
      }
    }

    "offer root no link where every other contest is retired, as the list of sources is then empty" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val Seq(contestId, otherId, thirdId) = newContests(3).map(_.getId)
        val root = verifiedRoot()
        def linked() = contentAsString(route(app,
          FakeRequest(GET, s"/admin/users?contestId=$contestId").withSession(sessionFor(root, Some(contestId)): _*)).get)
          .contains("add-from-link")
        linked() must beTrue
        sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = $otherId".update.apply()
        // one other contest not retired: still a source
        linked() must beTrue
        AddFromContest.hasSources(root, contestId) must beTrue
        sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = $thirdId".update.apply()
        (linked() must beFalse) and (AddFromContest.hasSources(root, contestId) must beFalse) and
          (AddFromContest.sources(root, contestId) must beEmpty)
      }
    }

    "give organizers, jurors, inactive members and other contests' admins nothing" in {
      testDbApp { implicit app =>
        val targetEmail = Unique.email("target", "example.org")
        val admin20Email = Unique.email("admin20")
        val Seq(contestId, otherId) = newContests(2).map(_.getId)
        val target = person("Target", targetEmail, Some(otherId))
        val users = Seq("organizer", "jury", "no", "staff").map { role =>
          join(person(role, Unique.email(role), Some(contestId), role), otherId, "admin")
        }
        for (user <- users) {
          status(page(user, contestId, s"&from=$otherId")) === FORBIDDEN
          status(add(user, contestId, otherId.toString, Seq(target.getId.toString -> "jury"))) === FORBIDDEN
        }
        // an admin of the source only, for this contest: from its own session's contest or this one's
        val otherAdmin = person("Other Admin", admin20Email, Some(otherId), "admin")
        for (current <- Seq(otherId, contestId)) {
          val r = route(app,
            FakeRequest(POST, s"/admin/users/add-from?contestId=$contestId")
              .withSession(sessionFor(otherAdmin, Some(current)): _*)
              .withFormUrlEncodedBody("from" -> otherId.toString, "accountId" -> target.getId.toString,
                s"role-${target.getId}" -> "jury"))
            .get
          status(r) === FORBIDDEN
        }
        UserContestJdbc.find(target.getId, contestId) must beNone
      }
    }

    "refuse a source the admin doesn't administer, this contest itself, and a forged id, adding nobody" in {
      testDbApp { implicit app =>
        val adminEmail = Unique.email("admin")
        val in20Email = Unique.email("in20", "example.org")
        val in30Email = Unique.email("in30", "example.org")
        val in40Email = Unique.email("in40", "example.org")
        val goneEmail = Unique.email("gone", "example.org")
        val root2Email = Unique.email("root2")
        val Seq(contestId, otherId, thirdId, fourthId) = newContests(4).map(_.getId)
        val admin =
          join(join(person("Admin", adminEmail, Some(contestId), "admin"), otherId, "admin"), thirdId, "organizer")
        val inSource = person("In Source", in20Email, Some(otherId))
        val in30 = person("In Thirty", in30Email, Some(thirdId))
        val in40 = person("In Forty", in40Email, Some(fourthId))

        for (from <- Seq(thirdId.toString, fourthId.toString, contestId.toString, "999")) {
          status(page(admin, contestId, s"&from=$from")) === NOT_FOUND
          status(add(admin, contestId, from, Seq(in30.getId.toString -> "jury"))) === NOT_FOUND
        }
        // a member of another contest, with a member of the source: nobody is added
        val (forged, lines) = accountLog(LogCapture.everyThread) {
          val r =
            add(admin, contestId, otherId.toString, Seq(inSource.getId.toString -> "jury", in40.getId.toString -> "jury"))
          status(r)
          r
        }
        status(forged) === NOT_FOUND
        lines === Seq(
          s"add_from_contest_refused byAccountId=${admin.getId} contestId=$contestId sourceContestId=$otherId " +
            "requested=2 reason=not_member")
        status(add(admin, contestId, otherId.toString, Seq("999999" -> "jury"))) === NOT_FOUND
        // a deleted member of the source, and a root account (only root sees root): 404 too
        val gone = person("Gone", goneEmail, Some(otherId))
        delete(gone)
        status(add(admin, contestId, otherId.toString, Seq(gone.getId.toString -> "jury"))) === NOT_FOUND
        val rootAccount = join(verifiedRoot(), otherId, "jury")
        status(add(admin, contestId, otherId.toString, Seq(rootAccount.getId.toString -> "jury"))) === NOT_FOUND
        Seq(inSource, in30, in40, gone, rootAccount).flatMap(u => UserContestJdbc.find(u.getId, contestId)) must beEmpty
        AccountTokenJdbc.findByUser(inSource.getId) must beEmpty

        // root may take people from any contest
        val root = verifiedRoot(root2Email)
        val byRoot = add(root, contestId, fourthId.toString, Seq(in40.getId.toString -> "jury"))
        status(byRoot) === SEE_OTHER
        UserContestJdbc.find(in40.getId, contestId) must beSome(UserContest(in40.getId, contestId, "jury"))
      }
    }

    "send signed-out users to sign in" in {
      testDbApp { implicit app =>
        val targetEmail = Unique.email("target", "example.org")
        val Seq(contestId, otherId) = newContests(2).map(_.getId)
        val target = person("Target", targetEmail, Some(otherId))
        val get = route(app, FakeRequest(GET, s"/admin/users/add-from?contestId=$contestId&from=$otherId")).get
        status(get) === SEE_OTHER
        redirectLocation(get) must beSome(startWith("/auth"))
        val post = route(app,
          FakeRequest(POST, s"/admin/users/add-from?contestId=$contestId")
            .withFormUrlEncodedBody("from" -> otherId.toString, "accountId" -> target.getId.toString,
              s"role-${target.getId}" -> "jury"))
          .get
        status(post) === SEE_OTHER
        redirectLocation(post) must beSome(startWith("/auth"))
        UserContestJdbc.find(target.getId, contestId) must beNone
      }
    }

    "need the CSRF token, through the router" in {
      withCsrfApp { app =>
        val targetEmail = Unique.email("target", "example.org")
        implicit val a: Application = app
        val ac = adminContest(contests = 2, alsoAdminOf = Seq(1), named = true)
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val (contests, admin) = (ac.contests, ac.admin)
        val target = person("Target", targetEmail, Some(otherId))
        val sessionToken = csrfToken(app)
        def request(token: Option[String]) = FakeRequest(POST, s"/admin/users/add-from?contestId=$contestId")
          .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
          .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> contestId.toString,
            "csrfToken" -> sessionToken)
          .withFormUrlEncodedBody(Seq("from" -> otherId.toString, "accountId" -> target.getId.toString,
            s"role-${target.getId}" -> "jury") ++ token.map("csrfToken" -> _): _*)
        status(route(app, request(None)).get) === FORBIDDEN
        UserContestJdbc.find(target.getId, contestId) must beNone
        status(route(app, request(Some(sessionToken))).get) === SEE_OTHER
        UserContestJdbc.find(target.getId, contestId) must beSome(UserContest(target.getId, contestId, "jury"))
        contests must haveSize(2)
      }
    }
  }

  "the source contest in the change log, and the people the add leaves out [A-30]" should {

    "show the source contest by name with a link on Account changes, the edit page and the owner's notice" in {
      testDbApp { implicit app =>
        val annaEmail = Unique.email("anna", "example.org")
        val ac = adminContest(contests = 2, alsoAdminOf = Seq(1), named = true)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val anna = person("Anna", annaEmail, Some(otherId))
        val sourceName = s"${ac.contests(1).name} ${ac.contests(1).year} in Andorra"
        status(add(admin, contestId, otherId.toString, Seq(anna.getId.toString -> "jury"))) === SEE_OTHER
        val shown =
          s"""<a href="/admin/users?contestId=$otherId" class="account-change-from">from $sourceName (#$otherId)</a>"""
        val changes = route(app,
          FakeRequest(GET, s"/admin/account-changes?contestId=$contestId")
            .withSession(sessionFor(admin, Some(contestId)): _*))
          .get
        status(changes) === OK
        contentAsString(changes) must contain(shown)
        val edit = route(app,
          FakeRequest(GET, s"/users/edit/${anna.getId}?contestId=$contestId")
            .withSession(sessionFor(admin, Some(contestId)): _*))
          .get
        status(edit) === OK
        contentAsString(edit) must contain(shown)
        AccountNotices.pending(anna.getId, 0L).map(_.fromContest) === Seq(Some(s"$sourceName (#$otherId)"))
        val own =
          route(app,
            FakeRequest(GET, s"/users/edit/${anna.getId}").withSession(sessionFor(anna, Some(otherId)): _*)).get
        contentAsString(own) must contain(s"You were added from $sourceName (#$otherId).")
        // the contest gone: the comment as written (999: below the ids the database assigns, never a contest)
        sql"UPDATE account_change SET comment = 'from contest #999' WHERE user_id = ${anna.getId}".update.apply()
        val after = contentAsString(route(app,
          FakeRequest(GET, s"/admin/account-changes?contestId=$contestId")
            .withSession(sessionFor(admin, Some(contestId)): _*))
          .get)
        after must contain("from contest #999").and(not(contain("/admin/users?contestId=999")))
      }
    }

    "mark a live invitee, skip them on a second add, and leave their invitation as it was" in {
      testDbApp { implicit app =>
        val unverifiedEmail = Unique.email("unverified", "example.org")
        val ac = adminContest(contests = 2, alsoAdminOf = Seq(1), named = true)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val unverified = person("Unverified", unverifiedEmail, Some(otherId), "board", verified = false)
        flash(add(admin, contestId, otherId.toString, Seq(unverified.getId.toString -> "jury"))).get("users-added") must
          beSome(contain(Invited1))
        val token = AccountTokenJdbc.findByUser(unverified.getId).filter(_.live)
        token must haveSize(1)
        rows(contentAsString(page(admin, contestId, s"&from=$otherId"))).toMap.get(unverified.getId) must beSome(true)
        contentAsString(page(admin, contestId, s"&from=$otherId")) must contain("Invited already")
        val again = add(admin, contestId, otherId.toString, Seq(unverified.getId.toString -> "organizer"))
        flash(again).get("users-added") must beSome(contain("Skipped: 1.").and(contain("invited already: 1")))
        AccountTokenJdbc.findByUser(unverified.getId).filter(_.live).map(t => (t.id, t.role)) ===
          token.map(t => (t.id, Some("jury")))
      }
    }

    "count the Admins given, and tell when only root can share a link" in {
      testDbApp { implicit app =>
        val annaEmail = Unique.email("anna", "example.org")
        val ac = adminContest(contests = 3, alsoAdminOf = Seq(1), named = true)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val thirdId = ac.contests(2).getId
        val anna = person("Anna", annaEmail, Some(otherId))
        // no email, no password, and also in a contest this admin doesn't administer
        val wikiOnly =
          join(person("Wiki Only", "", Some(otherId), password = None, wiki = Some(Unique.wikiName("WikiOnly"))),
            thirdId, "jury")
        val r =
          add(admin, contestId, otherId.toString, Seq(anna.getId.toString -> "admin", wikiOnly.getId.toString -> "jury"))
        val message = flash(r).get("users-added").get
        message must contain("Joined the contest: 2.").and(contain("Given the Admin role: 1."))
        message must contain("Joined without an email or a password: 1.")
        message must contain("Of those, you may not create a link for 1: they sign in with a link from root.")
        UserContestJdbc.find(anna.getId, contestId) must beSome(UserContest(anna.getId, contestId, "admin"))
      }
    }

    "mail the contest's greeting to those who join at once only when the box is ticked" in {
      testDbApp { implicit app =>
        val firstEmail = Unique.email("first", "example.org")
        val secondEmail = Unique.email("second", "example.org")
        val ac = adminContest(contests = 2, alsoAdminOf = Seq(1), named = true)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val first = person("First", firstEmail, Some(otherId))
        val second = person("Second", secondEmail, Some(otherId))
        val mail = new RecordingMail
        val service = userService(mail)
        implicit val messages: Messages = messagesOf
        val contest = ContestJuryJdbc.findById(contestId).get
        val source = ContestJuryJdbc.findById(otherId).get
        contest.greeting.use must beTrue
        AddFromContest.add(service, admin, source, contest, Seq(first.getId -> "jury"),
          sendInvitation = false).joined === 1
        mail.sent must beEmpty
        AddFromContest.add(service, admin, source, contest, Seq(second.getId -> "jury"),
          sendInvitation = true).joined === 1
        mail.recipients === Seq(secondEmail)
      }
    }

    "count a member without a password as joined, need no password for Google sign-in, and tell nobody added with No role" in {
      testDbApp { implicit app =>
        val nopassEmail = Unique.email("nopass", "example.org")
        val googleEmail = Unique.email("google", "example.org")
        val noroleEmail = Unique.email("norole", "example.org")
        val boardEmail = Unique.email("board", "example.org")
        val jurorEmail = Unique.email("juror", "example.org")
        val otherEmail = Unique.email("other", "example.org")
        val ac = adminContest(contests = 2, alsoAdminOf = Seq(1), named = true)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val noPassword = person("No Password", nopassEmail, Some(otherId), password = None)
        val google = person("Google", googleEmail, Some(otherId), password = None)
        UserIdentityJdbc.create(UserIdentity("google", s"g-sub${Unique.tag()}", google.getId, Some(googleEmail)))
        val noRole = person("No Role", noroleEmail, Some(otherId), User.NO_ROLE)
        val board = person("Board", boardEmail, Some(otherId))
        val juror = person("Juror", jurorEmail, Some(otherId))
        val mail = new RecordingMail
        // Google offered on the configured host (wlxjury.host's: no request here)
        val service = userServiceWith(mail,
          app.configuration ++ Configuration(
            "oauth.google.clientId" -> "google-client", "oauth.google.clientSecret" -> "google-secret",
            "oauth.google.hosts" -> Seq("jury.wle.org.ua")))
        implicit val messages: Messages = messagesOf
        val contest = ContestJuryJdbc.findById(contestId).get
        val source = ContestJuryJdbc.findById(otherId).get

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
        mail.recipients.sorted === Seq(googleEmail, jurorEmail, nopassEmail)
        mail.sent.find(_._2.email == nopassEmail).get._4 must contain("/invitation/")
        mail.sent.find(_._2.email == googleEmail).get._4 must not(contain("/invitation/"))

        // a notice for each but No role, whose membership is there all the same
        UserContestJdbc.find(noRole.getId, contestId) must beSome(UserContest(noRole.getId, contestId, User.NO_ROLE))
        AccountNotices.pending(noRole.getId, 0L) must beEmpty
        AccountNotices.pending(board.getId, 0L).map(n => (n.role, n.invited)) === Seq((User.BOARD_ROLE, false))
        AccountNotices.pending(juror.getId, 0L).map(n => (n.role, n.invited)) === Seq(("jury", false))
        AccountNotices.pending(google.getId, 0L).map(n => (n.role, n.invited)) === Seq(("jury", false))

        // only people added with No role: nobody gets a notice, and the result doesn't promise one
        val other = person("Other No Role", otherEmail, Some(otherId), User.NO_ROLE)
        val quiet = AddFromContest.add(service, admin, source, contest, Seq(other.getId -> User.NO_ROLE),
          sendInvitation = true)
        (quiet.joined, quiet.noticed) === ((1, 0))
        quiet.message must not(contain("will see a notice"))
      }
    }

    "leave people whose role there is No role out of Tick all shown, with a word why" in {
      testDbApp { implicit app =>
        val noroleEmail = Unique.email("norole", "example.org")
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2, alsoAdminOf = Seq(1), named = true)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val noRole = person("No Role", noroleEmail, Some(otherId), User.NO_ROLE)
        val html = contentAsString(page(admin, contestId, s"&from=$otherId"))
        html must beMatching(s"""(?s).*id="add-from-role-${noRole.getId}".*?<option value="no" selected>.*""")
        html must contain("""aria-describedby="add-from-all-help"""")
        html must contain(
          """<div class="form-text" id="add-from-all-help" >Leaves out people whose role here is No role""")
        // without anyone with No role there: the hint is there for the script, hidden, describing nothing
        TestData.setRole(noRole.getId, otherId, "jury")
        val without = contentAsString(page(admin, contestId, s"&from=$otherId"))
        without must contain("""<div class="form-text" id="add-from-all-help" hidden>""")
        without must not(contain("""aria-describedby="add-from-all-help""""))
      }
    }

    "refuse more than the most people one add takes, and a source where the actor is no longer an admin" in {
      testDbApp { implicit app =>
        val annaEmail = Unique.email("anna", "example.org")
        val ac = adminContest(contests = 2, alsoAdminOf = Seq(1), named = true)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val anna = person("Anna", annaEmail, Some(otherId))
        val many = (1L to (AddFromContest.MaxPeople + 1).toLong).map(id => id.toString -> "jury")
        status(add(admin, contestId, otherId.toString, many)) === BAD_REQUEST
        // made a juror of the source: no longer a source
        sql"UPDATE user_contest SET role = 'jury' WHERE user_id = ${admin.getId} AND contest_id = $otherId".update.apply()
        status(page(admin, contestId, s"&from=$otherId")) === NOT_FOUND
        status(add(admin, contestId, otherId.toString, Seq(anna.getId.toString -> "jury"))) === NOT_FOUND
        UserContestJdbc.find(anna.getId, contestId) must beNone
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
      override def addAccountToContest(creator: User, accountId: Long, contest: ContestJury,
          role: String, sendInvitation: Boolean, tellOwner: Boolean, comment: String, keepLiveInvitation: Boolean,
          fromSource: Option[Long])(
          implicit messages: Messages, linkHost: LinkHost): UserService.SearchAdded = {
        before(accountId)
        after(super.addAccountToContest(creator, accountId, contest, role, sendInvitation, tellOwner, comment,
          keepLiveInvitation, fromSource))
      }
    }

  "members of the source with an access role join whatever their email (the maintainer, 2026-12-10) [A-30]" should {

    /** The unsalted SHA-1 of the password, as hex: a legacy hash (PasswordHasher), still signing in. */
    def legacy(password: String): String =
      MessageDigest.getInstance("SHA-1").digest(password.getBytes("UTF-8")).map("%02x".format(_)).mkString

    /** A member of `contestId` with `role` in one account state: the email verified or not, a modern
      * (bcrypt) or legacy hash, or no password (Google or Wikimedia sign-in only), with or without an
      * email; or as recent accounts are: created by an add (no password, unverified, an unsent
      * invitation), and then a mailed invitation or a shared link accepted, or a Google identity.
      */
    def inState(state: String, role: String, contestId: Long, setter: User): User = {
      val email = Unique.email(s"$role-$state", "example.org")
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
        wikiAccount = Option.when(mail.isEmpty)(Unique.wikiName(s"Wiki $role $state")),
        emailVerifiedAt = Option.when(verified)(ZonedDateTime.now)))
      def invitation(shared: Boolean) = TestData.createLink(u.getId, AccountTokenJdbc.Invitation,
        email, Some(contestId), None, setter.id, shared = shared, unsent = !shared, logCreated = false)._2
      state match {
        case "fresh-invitee"              => invitation(shared = false)
        case "mailed-invitation-accepted" =>
          AccountTokenService.acceptPasswordLink(invitation(shared = false),
            hash("chosen")).isRight must beTrue
        case "shared-link-accepted" =>
          AccountTokenService.acceptPasswordLink(invitation(shared = true), hash("chosen")).isRight must beTrue
        case "google-only" =>
          // signed in with Google once: the invitation accepted by the provider, the identity linked
          invitation(shared = false)
          AccountTokenService.acceptByProvider(u.getId, email)((acc, s) => {
            UserIdentityJdbc.create(UserIdentity("google", s"g-$role${Unique.tag()}", acc.getId))(s)
            Right(())
          }).isRight must beTrue
        case _ => ()
      }
      User.findById(u.getId).get
    }

    val states = Seq("verified-legacy", "verified-modern", "verified-nopass", "nopass-noemail", "unverified-legacy",
      "unverified-modern", "fresh-invitee", "mailed-invitation-accepted", "shared-link-accepted", "google-only")

    /** Each person's end state in the contest: their membership's role, and the live invitations into it. */
    def endState(u: User, contestId: Long): String = {
      val member = UserContestJdbc.find(u.getId, contestId).map(m => s"member:${m.role}")
      val tokens = AccountTokenJdbc.findByUser(u.getId).filter(t => t.live && t.contestId.contains(contestId))
        .map(t => s"invited:${t.role.getOrElse("-")}${if (t.unsent) "/unsent" else ""}")
      (member.toSeq ++ tokens).mkString("+") match { case "" => "nothing"; case x => x }
    }

    def describeState(u: User): String = {
      val a = User.findById(u.getId).get
      s"pw=${a.password.map(p => if (PasswordHasher.isLegacy(p)) "legacy" else "modern").getOrElse("none")} " +
        s"verified=${a.emailVerified} email=${a.emailLo.nonEmpty}"
    }

    /** The add from `sourceId` into `contestId` by `actor` of a member in each state and role. */
    def matrix(contestId: Long, sourceId: Long, actor: User, send: Boolean = false)(implicit
        app: Application): (Map[String, String], String) = {
      val setter =
        if (actor.isRoot) actor else account(Unique.email("setter"), None, "no", root = true, verified = true)
      val people = for (role <- Seq("admin", "jury"); state <- states)
        yield (s"$role/$state", role, inState(state, role, sourceId, setter))
      // the states as built: a shared link leaves the address unverified, a mailed invitation proves it
      people.collect {
        case (key, _, u) if key.endsWith("link-accepted") || key.endsWith("invitation-accepted") =>
          key -> describeState(u)
      }.toMap.view.mapValues(_.contains("verified=true")).toMap ===
        Map("admin/shared-link-accepted" -> false, "jury/shared-link-accepted" -> false,
          "admin/mailed-invitation-accepted" -> true, "jury/mailed-invitation-accepted" -> true)
      val r = add(actor, contestId, sourceId.toString, people.map { case (_, role, u) => u.getId.toString -> role },
        send = send)
      status(r) === SEE_OTHER
      (people.map { case (key, _, u) => key -> endState(u, contestId) }.toMap, flash(r).get("users-added").getOrElse(""))
    }

    // every one joins with the role kept, nobody is invited
    val expected = (for (role <- Seq("admin", "jury"); state <- states) yield s"$role/$state" -> s"member:$role").toMap

    "join every account state, admins as Admins and jurors as Jurors, for an admin of both contests" in {
      testDbApp { implicit app =>
        val bothEmail = Unique.email("both")
        val Seq(contestId, sourceId) = newContests(2).map(_.getId)
        val ((outcome, message), lines) = accountLog(LogCapture.everyThread)(matrix(contestId, sourceId,
          join(person("Admin Both", bothEmail, Some(contestId), "admin"), sourceId, "admin")))
        outcome === expected
        message must contain("Joined the contest: 20. Invited, as their email address isn't verified yet")
        message must not(contain("People with a Juror"))
        // a join the email rule alone wouldn't have given, by ids: an unverified address with a password
        // (unverified-legacy, unverified-modern, shared-link-accepted), of each role
        lines.count(_.startsWith("account_joined_unverified via=add_from_contest ")) === 6
        lines.filter(_.startsWith("account_joined_unverified")).forall(l =>
          l.contains(s"contestId=$contestId sourceContestId=$sourceId role=") && !l.contains("@")) must beTrue
      }
    }

    "join every account state for root" in {
      testDbApp { implicit app =>
        val Seq(contestId, sourceId) = newContests(2).map(_.getId)
        matrix(contestId, sourceId, verifiedRoot())._1 === expected
      }
    }

    "record the join in the account change log with the source, as any add from it" in {
      testDbApp { implicit app =>
        val sharedEmail = Unique.email("shared", "example.org")
        val ac = adminContest(contests = 2, alsoAdminOf = Seq(1), named = true)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val shared = person("Shared", sharedEmail, Some(otherId), "admin", verified = false)
        flash(add(admin, contestId, otherId.toString, Seq(shared.getId.toString -> "admin"))).get("users-added") must
          beSome(contain("Joined the contest: 1.").and(contain("Given the Admin role: 1.")))
        UserContestJdbc.find(shared.getId, contestId) must beSome(UserContest(shared.getId, contestId, "admin"))
        AccountTokenJdbc.findByUser(shared.getId) must beEmpty
        AccountChangeJdbc.findByUser(shared.getId, Some(contestId), 10).map(c => (c.field, c.newValue, c.comment)) ===
          Seq((AccountChangeJdbc.Role, Some("admin"), Some(s"from contest #$otherId")))
        // still unverified: only an add from a contest vouches, a typed address doesn't
        User.findById(shared.getId).get.emailVerified must beFalse
      }
    }
  }

  "the members' join without a verified email, refused unless every condition holds under the row lock [A-30]" should {

    /** Three contests (the target, the source and a third); an admin of all three; an unverified
      * account with a password, an Admin of the source (`role`) unless `inSource` is false (an Admin of the third).
      */
    def setUp(inSource: Boolean = true, role: String = "admin"): (User, User, ContestJury,
        ContestJury) = {
      val ac = adminContest(contests = 3, alsoAdminOf = Seq(1, 2), named = true)
      val Seq(contest, source, third) = ac.contests
      val target = person("Target", Unique.email("target", "example.org"),
        Some(if (inSource) source.getId else third.getId), role, verified = false)
      (ac.admin, target, contest, source)
    }

    def addAs(service: UserService, actor: User, target: User, contest: ContestJury,
        source: ContestJury)(implicit app: Application): UserService.Added = {
      implicit val messages: Messages = messagesOf
      service.addAccountToContest(actor, target.getId, contest, "admin",
        comment = UserService.fromContestComment(source.getId),
        fromSource = source.id).added
    }

    def invitedOnly(target: User, contest: ContestJury) = {
      UserContestJdbc.find(target.getId, contest.getId) must beNone
      AccountTokenJdbc.findByUser(target.getId).filter(_.live).map(t => (t.contestId, t.role)) ===
        Seq((contest.id, Some("admin")))
    }

    "the service checks the source membership itself: a forged source, a third contest's member, an invitation" in {
      testDbApp { implicit app =>
        val (admin, target, contest, source) = setUp(inSource = false)
        addAs(userService(new RecordingMail), admin, target, contest, source) must beAnInstanceOf[UserService.Invited]
        invitedOnly(target, contest)
        // through the page: a 404, nothing added
        status(add(admin, contest.getId, source.getId.toString, Seq(target.getId.toString -> "admin"))) === NOT_FOUND
      }
    }

    "a membership of the source gone after the list was read: an invitation" in {
      testDbApp { implicit app =>
        val (admin, target, contest, source) = setUp()
        val stale = serviceWith(new RecordingMail,
          before = id =>
            sql"DELETE FROM user_contest WHERE user_id = $id AND contest_id = ${source.getId}".update.apply())
        implicit val messages: Messages = messagesOf
        AddFromContest.add(stale, admin, source, contest, Seq(target.getId -> "admin"),
          sendInvitation = false).invited === 1
        invitedOnly(target, contest)
      }
    }

    "a role without access in the source vouches for nothing: an invitation" in {
      testDbApp { implicit app =>
        val (admin, target, contest, source) = setUp(role = "no")
        addAs(userService(new RecordingMail), admin, target, contest, source) must beAnInstanceOf[UserService.Invited]
        invitedOnly(target, contest)
      }
    }

    "an actor who doesn't administer both contests, or whose Admin row went meanwhile: an invitation" in {
      testDbApp { implicit app =>
        val onlyEmail = Unique.email("only")
        val (admin, target, contest, source) = setUp()
        val service = userService(new RecordingMail)
        // an admin of the target only
        val targetOnly = person("Target Only", onlyEmail, Some(contest.getId), "admin")
        addAs(service, targetOnly, target, contest, source) must beAnInstanceOf[UserService.Invited]
        invitedOnly(target, contest)
        // an organizer and a juror of both
        for ((role, n) <- Seq("organizer" -> 1, "jury" -> 2)) {
          val other =
            join(person(s"$role both", Unique.email(s"$role-both"), Some(contest.getId), role), source.getId, role)
          addAs(service, other, target, contest, source) must beAnInstanceOf[UserService.Invited]
          UserContestJdbc.find(target.getId, contest.getId) must beNone
        }
        // the admin's Admin row of the source changed after the page checked it (an inactive role)
        sql"DELETE FROM account_token WHERE user_id = ${target.getId}".update.apply()
        val raced = serviceWith(new RecordingMail, before = _ => TestData.setMembership(admin.getId, source.getId, "no"))
        implicit val messages: Messages = messagesOf
        val outcome =
          AddFromContest.add(raced, admin, source, contest, Seq(target.getId -> "admin"), sendInvitation = false)
        (outcome.joined, outcome.invited) === ((0, 1))
        invitedOnly(target, contest)
      }
    }

    "a source retired meanwhile: an invitation" in {
      testDbApp { implicit app =>
        val (admin, target, contest, source) = setUp()
        sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ${source.getId}".update.apply()
        addAs(userService(new RecordingMail), admin, target, contest, source) must beAnInstanceOf[UserService.Invited]
        invitedOnly(target, contest)
      }
    }

    "a retired account, an account in a join and a series admin (root's only): nothing added" in {
      testDbApp { implicit app =>
        val seriesEmail = Unique.email("series", "example.org")
        val (admin, target, contest, source) = setUp()
        val service = userService(new RecordingMail)
        // in a join: held while its job has failed
        sql"""INSERT INTO job (kind, status, subject_id, params, state)
          VALUES ('account_join', 'failed', 999999, JSON_OBJECT('joinedId', ${target.getId}), '{}')""".update.apply()
        addAs(service, admin, target, contest, source) must beAnInstanceOf[UserService.InJoin]
        sql"DELETE FROM job".update.apply()
        // a series admin: root's only, for an admin no such account
        val seriesAdmin = person("Series", seriesEmail, Some(source.getId), "admin", verified = false)
        DB.localTx { implicit s =>
          val series = SeriesJdbc.create(Unique.name("A SERIES"), None, None, None, admin.getId)
          SeriesAdminJdbc.create(series, seriesAdmin.getId, 2020, admin.getId, None)
        }
        addAs(service, admin, seriesAdmin, contest, source) must throwA[UserService.AccountNotFound]
        UserContestJdbc.find(seriesAdmin.getId, contest.getId) must beNone
        // retired: none
        delete(target)
        addAs(service, admin, target, contest, source) must throwA[UserService.AccountNotFound]
        UserContestJdbc.find(target.getId, contest.getId) must beNone
        AccountTokenJdbc.findByUser(target.getId).filter(_.live) must beEmpty
      }
    }

    "signed out, or an organizer of both, through the page: nothing added" in {
      testDbApp { implicit app =>
        val orgEmail = Unique.email("org")
        val (_, target, contest, source) = setUp()
        val organizer = join(person("Org", orgEmail, Some(contest.getId), "organizer"), source.getId, "organizer")
        status(
          add(organizer, contest.getId, source.getId.toString, Seq(target.getId.toString -> "admin"))) === FORBIDDEN
        val signedOut = route(app,
          FakeRequest(POST, s"/admin/users/add-from?contestId=${contest.getId}")
            .withFormUrlEncodedBody("from" -> source.getId.toString, "accountId" -> target.getId.toString,
              s"role-${target.getId}" -> "admin"))
          .get
        status(signedOut) must beOneOf(SEE_OTHER, UNAUTHORIZED, FORBIDDEN)
        UserContestJdbc.find(target.getId, contest.getId) must beNone
        AccountTokenJdbc.findByUser(target.getId) must beEmpty
      }
    }

    "an actor who administers the source but not the target, or is retired: an invitation" in {
      testDbApp { implicit app =>
        val sourceOnlyEmail = Unique.email("source-only")
        val (admin, target, contest, source) = setUp()
        val service = userService(new RecordingMail)
        // an Admin of the source, an Organizer of the target (the page would refuse them; the service too)
        val sourceOnly =
          join(person("Source Only", sourceOnlyEmail, Some(source.getId), "admin"), contest.getId, "organizer")
        addAs(service, sourceOnly, target, contest, source) must beAnInstanceOf[UserService.Invited]
        invitedOnly(target, contest)
        // retired since the session read them: their rows are still there
        sql"DELETE FROM account_token WHERE user_id = ${target.getId}".update.apply()
        delete(admin)
        addAs(service, admin, target, contest, source) must beAnInstanceOf[UserService.Invited]
        invitedOnly(target, contest)
      }
    }

    "a target retired meanwhile, also for root: an invitation" in {
      testDbApp { implicit app =>
        val (_, target, contest, source) = setUp()
        val root = verifiedRoot()
        sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ${contest.getId}".update.apply()
        addAs(userService(new RecordingMail), root, target, contest, source) must beAnInstanceOf[UserService.Invited]
        invitedOnly(target, contest)
      }
    }

    "the source being the target: the person is a member already, nothing changes" in {
      testDbApp { implicit app =>
        val (admin, target, _, source) = setUp()
        addAs(userService(new RecordingMail), admin, target, source, source) must
          beAnInstanceOf[UserService.AlreadyMember]
        UserContestJdbc.find(target.getId, source.getId) must beSome(UserContest(target.getId, source.getId, "admin"))
        AccountTokenJdbc.findByUser(target.getId) must beEmpty
      }
    }

    "a live invitation made after the check loses its role when the person joins" in {
      testDbApp { implicit app =>
        val (admin, target, contest, source) = setUp()
        val mail = new RecordingMail
        implicit val messages: Messages = messagesOf
        // another add's invitation as Juror, made between this add's check and its add
        val racing = serviceWith(mail,
          before = id => {
            userService(new RecordingMail).invite(admin, User.findById(id).get, Some(contest), Some("jury"),
              mail = false);
            ()
          })
        AddFromContest.add(racing, admin, source, contest, Seq(target.getId -> "admin"),
          sendInvitation = false).joined === 1
        UserContestJdbc.find(target.getId, contest.getId) must beSome(UserContest(target.getId, contest.getId, "admin"))
        // no live invitation left to set Juror on acceptance
        AccountTokenJdbc.findByUser(target.getId).filter(t => t.live && t.role.nonEmpty) must beEmpty
      }
    }
  }

  "an add racing another add, or failing after it [A-30]" should {

    "count a person retired between joining and their password invitation as retired, not joined" in {
      testDbApp { implicit app =>
        val goneEmail = Unique.email("gone", "example.org")
        val ac = adminContest(contests = 2, alsoAdminOf = Seq(1), named = true)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val gone = person("Gone", goneEmail, Some(otherId), password = None)
        implicit val messages: Messages = messagesOf
        val contest = ContestJuryJdbc.findById(contestId).get
        val source = ContestJuryJdbc.findById(otherId).get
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
        val unverifiedEmail = Unique.email("unverified", "example.org")
        val ac = adminContest(contests = 2, alsoAdminOf = Seq(1), named = true)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val unverified = person("Unverified", unverifiedEmail, Some(otherId), "board", verified = false)
        val mail = new RecordingMail
        implicit val messages: Messages = messagesOf
        val contest = ContestJuryJdbc.findById(contestId).get
        val source = ContestJuryJdbc.findById(otherId).get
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
        AccountChangeJdbc.findByUser(unverified.getId, Some(contestId), 10).map(_.comment) === Seq(None)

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
        mail.recipients === Seq(unverifiedEmail)
        AccountTokenJdbc.findByUser(unverified.getId).filter(_.live).map(_.id) must not(beEqualTo(live.map(_.id)))
      }
    }

    "count a person the add joined when a read after it fails, log a reference, and still sum up" in {
      testDbApp { implicit app =>
        val annaEmail = Unique.email("anna", "example.org")
        val ac = adminContest(contests = 2, alsoAdminOf = Seq(1), named = true)
        val admin = ac.admin
        val contestId = ac.contest.getId
        val otherId = ac.contests(1).getId
        val anna = person("Anna", annaEmail, Some(otherId))
        implicit val messages: Messages = messagesOf
        val contest = ContestJuryJdbc.findById(contestId).get
        val source = ContestJuryJdbc.findById(otherId).get
        // an account without an id: the read of its membership after the add fails
        val failing = serviceWith(new RecordingMail,
          after = r =>
            r.copy(added = r.added match {
              case UserService.JoinedContest(u, m) => UserService.JoinedContest(u.copy(id = None), m)
              case other                           => other
            }))
        val (outcome, lines) = accountLog(LogCapture.everyThread)(AddFromContest.add(failing, admin, source, contest,
          Seq(anna.getId -> "jury"), sendInvitation = false))
        (outcome.joined, outcome.skippedCount, outcome.reference.nonEmpty) === ((1, 0, true))
        UserContestJdbc.find(anna.getId, contestId) must beSome(UserContest(anna.getId, contestId, "jury"))
        lines.exists(
          _.startsWith(s"add_from_contest_failed ref=${outcome.reference.get} accountId=${anna.getId} ")) must
          beTrue
        lines.exists(_.contains("step=summary")) must beTrue
        lines.exists(
          _.startsWith(s"add_from_contest byAccountId=${admin.getId} contestId=$contestId sourceContestId=$otherId " +
            "requested=1 joined=1 invited=0 skipped=0")) must beTrue
      }
    }
  }
}
