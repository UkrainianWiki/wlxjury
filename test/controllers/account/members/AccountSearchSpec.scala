package controllers
package account.members

import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.{
  AccountChangeJdbc,
  AccountTokenJdbc,
  ContestJuryJdbc,
  LockWaits,
  User,
  UserContest,
  UserContestJdbc,
  UserIdentity,
  UserIdentityJdbc
}
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import org.intracer.wmua.ContestJury
import play.api.Application
import play.api.Configuration
import play.api.http.SessionConfiguration
import play.api.i18n.Messages
import play.api.libs.json.{JsArray, JsValue}
import play.api.mvc.Result
import play.api.mvc.{ControllerComponents, Cookie}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.UserService
import services.{AccountNotices, LinkHost}
import testkit.CleanTablesEachExample
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.LogCapture
import testkit.SignIn.sessionFor
import testkit.{AccountTestSupport, AppDbSpec, RecordingMail, SerialGroup, Unique}

import java.util.concurrent.CountDownLatch
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.util.Failure

/** The users page's "Find an existing account" and "Add to this contest" (accounts plan A-1, A1
  * decided by the maintainer 2026-11-16): root and the contest's admins find every non-deleted
  * account, by a part of its name or wiki account or its whole address (a part only within their
  * contests), with masked addresses outside their contests, and add one by id with the email
  * path's rule. Signed-out users, organizers, jurors and inactive members get nothing.
  */
class AccountSearchSpec extends AppDbSpec with AccountTestSupport with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  override protected def cleanTablesReason: String =
    "the search reads every account, by id and capped at its most results: the accounts of earlier examples would push this example's out of the answer"

  private def searchRequest(by: Option[User], contestId: Long, text: String, current: Option[Long] = None) =
    FakeRequest(POST, s"/admin/users/search?contestId=$contestId")
      .withHeaders("X-Requested-With" -> "XMLHttpRequest")
      .withSession(by.toSeq.flatMap(u => sessionFor(u, current.orElse(Some(contestId)))): _*)
      .withFormUrlEncodedBody("q" -> text)

  private def search(by: User, contestId: Long, text: String, current: Option[Long] = None)(implicit
      app: Application): Future[Result] =
    route(app, searchRequest(Some(by), contestId, text, current)).get

  private def results(r: Future[Result])(implicit app: Application): Seq[JsValue] = {
    implicit val mat: Materializer = app.materializer
    status(r) === OK
    (contentAsJson(r) \ "results").as[JsArray].value.toSeq
  }

  private def byId(found: Seq[JsValue], user: User): JsValue =
    found.find(r => (r \ "id").as[Long] == user.getId).getOrElse(sys.error(s"${user.getId} not found in $found"))

  private def ids(found: Seq[JsValue]): Seq[Long] = found.map(r => (r \ "id").as[Long])

  private def add(by: User, contestId: Long, accountId: String, role: String = "jury", send: Boolean = false,
      tell: Boolean = false)(implicit app: Application): Future[Result] =
    route(app,
      FakeRequest(POST, s"/admin/users/add-existing?contestId=$contestId")
        .withSession(sessionFor(by, Some(contestId)): _*)
        .withFormUrlEncodedBody(Seq("accountId" -> accountId, "role" -> role) ++
          (if (send) Seq("sendInvitation" -> "true") else Nil) ++ (if (tell) Seq("tellOwner" -> "true") else Nil): _*))
      .get

  private def delete(user: User): Unit =
    sql"UPDATE users SET deleted_at = NOW() WHERE id = ${user.getId}".update.apply()

  "the users page's search for existing accounts [A-22]" should {

    "find every account by a part of its name or wiki account, masked outside the admin's contests" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2, adminName = Some("Admin Ten"))
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        val member =
          person("Anna Member", Unique.email("member", "example.org"), Some(contestId), wiki = Some("MemberWiki"))
        val outside = person("Anna Kovalenko", Unique.email("anna.k", "example.org"), Some(otherId), "organizer")
        val byWiki =
          person("Someone Else", Unique.email("wiki.only", "example.org"), Some(otherId), wiki = Some("AnnaWikiName"))
        val noEmail = person("Anna Without", "", None, password = None, wiki = Some("Without"))
        person("Bohdan", Unique.email("bohdan", "example.org"), Some(otherId))

        val (r, lines) = accountLog(LogCapture.everyThread) {
          val r = search(admin, contestId, "  aNNa ")
          status(r)
          r
        }
        header(CACHE_CONTROL, r) must beSome("no-store")
        val found = results(r)
        ids(found) === Seq(member, outside, byWiki, noEmail).map(_.getId)
        (contentAsJson(r) \ "more").as[Boolean] must beFalse

        val m = byId(found, member)
        (m \ "email").as[String] === member.email
        (m \ "emailFull").as[Boolean] must beTrue
        (m \ "member").as[String] === "Juror"
        (m \ "editUrl").as[String] === routes.UserController.editUser(member.getId, Some(contestId)).url
        (m \ "contests").as[JsArray].value.map(c => ((c \ "name").as[String], (c \ "role").as[String])) ===
          Seq((s"${ac.contest.name} ${ac.contest.year} in Andorra", "Juror"))

        val o = byId(found, outside)
        (o \ "name").as[String] === "Anna Kovalenko"
        (o \ "email").as[String] === "a***@example.org"
        (o \ "emailFull").as[Boolean] must beFalse
        (o \ "member").asOpt[String] must beNone
        (o \ "editUrl").asOpt[String] must beNone
        // never its other contests, not even a count
        (o \ "contests").as[JsArray].value must beEmpty

        (byId(found, byWiki) \ "wikiAccount").as[String] === "AnnaWikiName"
        (byId(found, byWiki) \ "wikiVerified").as[Boolean] must beFalse
        (byId(found, noEmail) \ "email").asOpt[String] must beNone

        val body = contentAsString(r)
        // the local parts with their @, and the other contest's name
        def local(u: User) = u.email.takeWhile(_ != '@') + "@"
        body must not(contain(local(outside))).and(not(contain(local(byWiki))))
          .and(not(contain(ac.contests(1).name)))
        body must not(contain("Bohdan"))

        // logged by ids only, never the text
        lines === Seq(s"account_search byAccountId=${admin.getId} contestId=$contestId results=4 length=4")
      }
    }

    "match an address outside the admin's contests only by the whole of it, a part within them" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, adminName = Some("Admin Ten"))
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        val member = person("Mykola", Unique.email("mykola.member", "example.org"), Some(contestId))
        val outside = person("Petro", Unique.email("petro.outside", "example.org"), Some(otherId))
        // an invitee of the admin's contest who hasn't accepted yet: an unverified account with a password
        val invitee = person("Ivan", Unique.email("ivan.invitee", "example.org"), Some(otherId), verified = false)
        implicit val messages: Messages = messagesOf
        userService(new RecordingMail).invite(admin, invitee, ContestJuryJdbc.findById(contestId), Some("jury"),
          mail = false)
        AccountTokenJdbc.findByUser(invitee.getId).count(_.live) === 1

        // a part of the whole address: all of it but its last 3 characters
        ids(results(search(admin, contestId, outside.email.dropRight(3)))) must beEmpty
        ids(results(search(admin, contestId, "outside"))) must beEmpty
        ids(results(search(admin, contestId, "@example.org"))) === Seq(member, invitee).map(_.getId)

        val whole = results(search(admin, contestId, s" ${outside.email.toUpperCase} "))
        ids(whole) === Seq(outside.getId)
        (whole.head \ "email").as[String] === "p***@example.org"

        val part = results(search(admin, contestId, "mykola.mem"))
        (part.head \ "email").as[String] === member.email
        val invited = results(search(admin, contestId, "ivan.inv"))
        ids(invited) === Seq(invitee.getId)
        (invited.head \ "email").as[String] === invitee.email
        (invited.head \ "emailFull").as[Boolean] must beTrue
      }
    }

    "let root find by a part of any address, in full, with every contest" in {
      testDbApp { implicit app =>
        val Seq(contest, other) = newContests(2)
        val (contestId, otherId) = (contest.getId, other.getId)
        val root = verifiedRoot()
        val outside = person("Petro", Unique.email("petro.outside", "example.org"), Some(otherId), "organizer")
        // a part across the @: "outside-<n>@example"
        val found = results(search(root, contestId, outside.email.slice("petro.".length, outside.email.length - 4)))
        ids(found) === Seq(outside.getId)
        (found.head \ "email").as[String] === outside.email
        (found.head \ "contests").as[JsArray].value.map(c => (c \ "name").as[String]) === Seq(
          s"${other.name} ${other.year} in Andorra"
        )
        (found.head \ "editUrl").as[String] === routes.UserController.editUser(outside.getId, Some(contestId)).url
      }
    }

    "match %, _ and a backslash literally" in {
      testDbApp { implicit app =>
        val ac = adminContest(named = true)
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val percent = person("Ann 100% Sure", Unique.email("p1", "example.org"), None)
        person("Ann 1000 Sure", Unique.email("p2", "example.org"), None)
        val underscore = person("Ann a_b", Unique.email("u1", "example.org"), None)
        person("Ann axb", Unique.email("u2", "example.org"), None)
        val backslash = person("Ann c\\d", Unique.email("b1", "example.org"), None)
        person("Ann cd", Unique.email("b2", "example.org"), None)

        ids(results(search(admin, contestId, "0% S"))) === Seq(percent.getId)
        ids(results(search(admin, contestId, "a_b"))) === Seq(underscore.getId)
        ids(results(search(admin, contestId, "c\\d"))) === Seq(backslash.getId)
        ids(results(search(admin, contestId, "%%%"))) must beEmpty
        // the escape character itself (L2: '!', not a backslash)
        val bang = person("Ann x!y", Unique.email("e1", "example.org"), None)
        person("Ann xy", Unique.email("e2", "example.org"), None)
        ids(results(search(admin, contestId, "x!y"))) === Seq(bang.getId)

        // the same under NO_BACKSLASH_ESCAPES, on one connection, its mode restored after
        DB.localTx { implicit s =>
          val mode = sql"SELECT @@SESSION.sql_mode".map(_.string(1)).single.apply().getOrElse("")
          sql"SET SESSION sql_mode = CONCAT(@@SESSION.sql_mode, ',NO_BACKSLASH_ESCAPES')".execute.apply()
          try {
            sql"SELECT @@SESSION.sql_mode".map(_.string(1)).single.apply().get must contain("NO_BACKSLASH_ESCAPES")
            User.searchAccounts("c\\d", None, 20).map(_._1.getId) === Seq(backslash.getId)
            User.searchAccounts("0% S", None, 20).map(_._1.getId) === Seq(percent.getId)
            User.searchAccounts("a_b", None, 20).map(_._1.getId) === Seq(underscore.getId)
            User.searchAccounts("x!y", None, 20).map(_._1.getId) === Seq(bang.getId)
          } finally sql"SET SESSION sql_mode = $mode".execute.apply()
        }
      }
    }

    "never show a root account to an admin, nor an address typed into a name or wiki account outside their contests" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, named = true)
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        val rootAccount = account(Unique.email("anna.root", "example.org"), None, "no", root = true, verified = true)
        val root = verifiedRoot()
        // L1: only root finds root, also by its whole address
        ids(results(search(admin, contestId, rootAccount.email))) must beEmpty
        ids(results(search(root, contestId, rootAccount.email))) === Seq(rootAccount.getId)

        // L3: an address typed into the name or wiki account of an account outside the admin's
        // contests: never matched by a part (it could be rebuilt a character at a time), found only
        // by the account's whole email, and then masked like the email
        val outside =
          person("Anna anna.secret@example.org", Unique.email("x", "example.org"), Some(otherId),
            wiki = Some("Wiki hidden@example.net"))
        val outsideWiki =
          person("Bohdan", Unique.email("z", "example.org"), Some(otherId), wiki = Some("Anna hidden2@example.net"))
        val inside = person("Anna open.member@example.org", Unique.email("y", "example.org"), Some(contestId),
          wiki = Some("Wiki shown@example.net"))
        ids(results(search(admin, contestId, "anna"))) === Seq(inside.getId)
        ids(results(search(admin, contestId, "secret"))) must beEmpty
        ids(results(search(admin, contestId, "hidden"))) must beEmpty
        val whole = results(search(admin, contestId, outside.email))
        ids(whole) === Seq(outside.getId)
        (whole.head \ "name").as[String] === "Anna a***@example.org"
        (whole.head \ "wikiAccount").as[String] === "Wiki h***@example.net"
        (results(search(admin, contestId, outsideWiki.email)).head \ "wikiAccount").as[
          String] === "Anna h***@example.net"
        val found = results(search(admin, contestId, "open.member"))
        (byId(found, inside) \ "name").as[String] === "Anna open.member@example.org"
        (byId(found, inside) \ "wikiAccount").as[String] === "Wiki shown@example.net"
        // root finds them by a part
        ids(results(search(root, contestId, "secret"))) === Seq(outside.getId)
        ids(results(search(root, contestId, "hidden2"))) === Seq(outsideWiki.getId)
      }
    }

    "never find a deleted account; show at most 20 and say more matched; search nothing under 3 characters" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(named = true)
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val gone = person("Deleted Person", Unique.email("gone", "example.org"), None)
        delete(gone)
        ids(results(search(admin, contestId, "deleted"))) must beEmpty
        ids(results(search(admin, contestId, gone.email))) must beEmpty

        val many = (1 to 21).map(i => person(s"Bulk $i", Unique.email(s"bulk$i", "example.org"), None))
        val r = search(admin, contestId, "bulk")
        ids(results(r)) === many.take(20).map(_.getId)
        (contentAsJson(r) \ "more").as[Boolean] must beTrue

        val (short, lines) = accountLog(LogCapture.everyThread) {
          val s = search(admin, contestId, " bu ")
          status(s)
          s
        }
        results(short) must beEmpty
        (contentAsJson(short) \ "unsearchable").as[Boolean] must beTrue
        lines === Seq(s"account_search byAccountId=${admin.getId} contestId=$contestId results=0 length=2")
      }
    }

    "give signed-out users, organizers, jurors, inactive members and other contests' admins nothing" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val Seq(contestId, otherId) = newContests(2).map(_.getId)
        person("Anna Target", Unique.email("target", "example.org"), Some(otherId))
        val organizer = person("Org", Unique.email("org"), Some(contestId), "organizer")
        val juror = person("Juror", Unique.email("juror"), Some(contestId))
        val inactive = person("Inactive", Unique.email("inactive"), Some(contestId), "no")
        val board = person("Board", Unique.email("board"), Some(contestId), "board")
        val otherAdmin = person("Other Admin", Unique.email("admin20"), Some(otherId), "admin")

        val signedOut = route(app, searchRequest(None, contestId, "anna")).get
        status(signedOut) === UNAUTHORIZED
        contentAsString(signedOut) must not(contain("Anna"))
        // a form's POST without the script's header: the JSON 401 too, never a redirect with the text
        val plain =
          route(app, FakeRequest(POST, s"/admin/users/search?contestId=$contestId").withFormUrlEncodedBody("q" -> "anna"))
            .get
        status(plain) === UNAUTHORIZED

        for (user <- Seq(organizer, juror, inactive, board)) {
          val r = search(user, contestId, "anna")
          status(r) === FORBIDDEN
          (contentAsJson(r) \ "error").as[String] === "forbidden"
          contentAsString(r) must not(contain("Anna"))
        }
        // an admin of another contest, for this one: from its session's contest or this one's
        status(search(otherAdmin, contestId, "anna", current = Some(otherId))) === FORBIDDEN
        status(search(otherAdmin, contestId, "anna", current = Some(contestId))) === FORBIDDEN
      }
    }

    "need the CSRF token, through the router" in {
      withCsrfApp { app =>
        implicit val a: Application = app
        implicit val mat: Materializer = app.materializer
        val root = verifiedRoot()
        val contest = newContest()
        val target = person("Anna Target", Unique.email("target", "example.org"), None)
        val sessionToken = csrfToken(app)
        def request(header: Option[String]) = FakeRequest(POST, s"/admin/users/search?contestId=${contest.getId}")
          .withHeaders(Seq(COOKIE -> "PLAY_SESSION=x", "X-Requested-With" -> "XMLHttpRequest") ++
            header.map("Csrf-Token" -> _): _*)
          .withSession(Secured.UserName -> root.email, "csrfToken" -> sessionToken)
          .withFormUrlEncodedBody("q" -> "anna")
        val refused = route(app, request(None)).get
        status(refused) === FORBIDDEN
        (contentAsJson(refused) \ "error").as[String] === "csrf"
        val accepted = route(app, request(Some(sessionToken))).get
        status(accepted) === OK
        (contentAsJson(accepted) \ "results" \ 0 \ "id").as[Long] === target.getId

        val addRefused = route(app,
          FakeRequest(POST, s"/admin/users/add-existing?contestId=${contest.getId}")
            .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> root.email, "csrfToken" -> sessionToken)
            .withFormUrlEncodedBody("accountId" -> target.getId.toString, "role" -> "jury"))
          .get
        status(addRefused) === FORBIDDEN
        UserContestJdbc.findByUser(target.getId) must beEmpty
      }
    }

    "show its box on a contest's users page only" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(named = true)
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val page =
          route(app,
            FakeRequest(GET, s"/admin/users?contestId=$contestId").withSession(
              sessionFor(admin, Some(contestId)): _*))
            .get
        status(page) === OK
        val html = contentAsString(page)
        html must contain("id=\"account-search\"")
        html must contain(s"""data-search-url="${routes.UserController.searchAccounts(Some(contestId)).url}"""")
        html must contain("account-search.js")
        html must contain(s"""<form method="post" action="/admin/users/search?contestId=$contestId"""")
        html must contain(s"""action="/admin/users/add-existing?contestId=$contestId"""")
      }
    }
  }

  "Add to this contest, from the search [A-22]" should {

    "add a verified account from another contest by id, logged with the comment from search" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, named = true)
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        val other = person("Other", Unique.email("other", "example.org"), Some(otherId))
        val r = add(admin, contestId, other.getId.toString, "organizer")
        status(r) === SEE_OTHER
        redirectLocation(r) must beSome(routes.UserController.users(Some(contestId)).url)
        flash(r).get("users-added") must beSome(contain("Existing accounts added to the contest: 1"))
        UserContestJdbc.find(other.getId, contestId) must beSome(UserContest(other.getId, contestId, "organizer"))
        AccountChangeJdbc.findByUser(other.getId, Some(contestId), 10).map(c => (c.field, c.newValue, c.comment)) ===
          Seq((AccountChangeJdbc.Role, Some("organizer"), Some(UserService.SearchComment)))
        // its other contest and account stay as they were
        UserContestJdbc.find(other.getId, otherId) must beSome(UserContest(other.getId, otherId, "jury"))
      }
    }

    "invite an unverified account with a password, mailed from the tool's sender only if asked" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, named = true)
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        val unverified = person("Unverified", Unique.email("unverified", "example.org"), None, verified = false)
        val mail = new RecordingMail
        implicit val messages: Messages = messagesOf
        val contest = ContestJuryJdbc.findById(contestId).get

        userService(mail).addAccountToContest(admin, unverified.getId, contest, "jury") must beLike {
          case UserService.SearchAdded(UserService.Invited(_, UserService.Mail.NotAsked),
                UserService.SearchNotice.NotSent) => ok
        }
        UserContestJdbc.find(unverified.getId, contestId) must beNone
        AccountTokenJdbc.findByUser(unverified.getId).filter(_.live).map(t => (t.contestId, t.role, t.unsent)) ===
          Seq((Some(contestId), Some("jury"), true))
        mail.sent must beEmpty
        AccountChangeJdbc.findByUser(unverified.getId, Some(contestId), 10).map(c => (c.field, c.comment)) ===
          Seq((AccountChangeJdbc.Invitation, Some(UserService.SearchComment)))

        val service = userService(mail)
        service.addAccountToContest(admin, unverified.getId, contest, "jury", sendInvitation = true) must beLike {
          case UserService.SearchAdded(UserService.Invited(_, UserService.Mail.Sent),
                UserService.SearchNotice.NotSent) => ok
        }
        mail.recipients === Seq(unverified.email)
        mail.sent.head._1.email === service.systemSender.email
        mail.sent.head._1.email must not(beEqualTo(admin.email))
      }
    }

    "tell the owner of an account without a password that the role is theirs, and need no password for Google sign-in [M1]" in {
      testDbApp { implicit app =>
        val ac = adminContest(named = true)
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val noPassword =
          person("No Password", Unique.email("nopass", "example.org"), None, verified = false, password = None)
        val google = person("Google", Unique.email("google", "example.org"), None, password = None)
        UserIdentityJdbc.create(UserIdentity("google", s"g-sub${Unique.tag()}", google.getId, Some(google.email)))
        val mail = new RecordingMail
        implicit val messages: Messages = messagesOf
        // Google offered on the configured host (wlxjury.host's: no request here)
        val service = userServiceWith(mail,
          app.configuration ++ Configuration(
            "oauth.google.clientId" -> "google-client", "oauth.google.clientSecret" -> "google-secret",
            "oauth.google.hosts" -> Seq("jury.wle.org.ua")))
        val contest = ContestJuryJdbc.findById(contestId).get

        // joined, the invitation (unsent, not asked for) only sets a password
        val joined = service.addAccountToContest(admin, noPassword.getId, contest, "jury", tellOwner = true)
        joined.added must beLike { case UserService.JoinedContest(_, UserService.Mail.NotAsked) => ok }
        joined.notice === UserService.SearchNotice.Sent
        UserContestJdbc.find(noPassword.getId, contestId) must beSome(UserContest(noPassword.getId, contestId, "jury"))
        mail.sent.head._4 must contain("The role is yours already. To sign in, set a password with the invitation " +
          "or link the contest's admins send you.")
        mail.sent.head._4 must not(contain("once you accept the invitation"))
        AccountNotices.pending(noPassword.getId, 0L).map(n => (n.role, n.invited)) === Seq(("jury", false))

        // Google sign-in, no password: joined, nothing made to set one, even with the invitation ticked
        mail.sent.clear()
        val signsIn = service.addAccountToContest(admin, google.getId, contest, "jury", sendInvitation = true,
          tellOwner = true)
        signsIn.added must beLike { case UserService.JoinedContest(_, UserService.Mail.NotNeeded) => ok }
        AccountTokenJdbc.findByUser(google.getId) must beEmpty
        mail.sent.map(m => m._2.email).toSeq === Seq(google.email, google.email)
        mail.sent.exists(_._4.contains("/invitation/")) must beFalse
        mail.sent.exists(_._4.contains("You can open the contest the next time you sign in.")) must beTrue

        // through the page: counted as joined, without a password yet
        val other = person("Other", Unique.email("other", "example.org"), None, verified = false, password = None)
        val text = flash(add(admin, contestId, other.getId.toString)).get("users-added").get
        text must contain("Existing accounts added to the contest: 1.")
        text must contain("Of those who joined, without a password yet: 1.")
        text must not(contain("Invited (role given once they accept)"))
      }
    }

    "not count as without a password one this admin may send no invitation, and tell its owner to ask for root's link [M1]" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, named = true)
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        // no password, an identity it was unlinked from (it could sign in once), an address an admin
        // set, and a member of a contest this admin doesn't administer: no link from this admin
        val refused = person("Refused", Unique.email("refused", "example.org"), Some(otherId), password = None)
        UserIdentityJdbc.create(UserIdentity("google", s"g-refused${Unique.tag()}", refused.getId, Some(refused.email)))
        UserIdentityJdbc.deleteByUser(refused.getId)
        sql"UPDATE users SET email_set_by_admin_at = NOW(3) WHERE id = ${refused.getId}".update.apply()
        val mail = new RecordingMail
        implicit val messages: Messages = messagesOf
        val contest = ContestJuryJdbc.findById(contestId).get

        val added = userService(mail).addAccountToContest(admin, refused.getId, contest, "jury", sendInvitation = true,
          tellOwner = true)
        added.added must beLike { case UserService.JoinedContest(_, UserService.Mail.NotPossible) => ok }
        UserContestJdbc.find(refused.getId, contestId) must beSome(UserContest(refused.getId, contestId, "jury"))
        AccountTokenJdbc.findByUser(refused.getId) must beEmpty
        mail.recipients === Seq(refused.email)
        mail.sent.head._4 must contain("you need a password link that only the tool's root administrator can create")
        mail.sent.head._4 must not(contain("set a password with the invitation"))

        // the page: joined, and the line that says to ask root, not "without a password yet"
        val other = person("Other Refused", Unique.email("other.refused", "example.org"), Some(otherId), password = None)
        UserIdentityJdbc.create(UserIdentity("google", s"g-other${Unique.tag()}", other.getId, Some(other.email)))
        UserIdentityJdbc.deleteByUser(other.getId)
        sql"UPDATE users SET email_set_by_admin_at = NOW(3) WHERE id = ${other.getId}".update.apply()
        val text = flash(add(admin, contestId, other.getId.toString)).get("users-added").get
        text must contain("Existing accounts added to the contest: 1.")
        text must contain("Accounts no invitation can be sent to")
        text must not(contain("without a password yet"))
      }
    }

    "count an account retired between joining and its password invitation as retired, not joined" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(named = true)
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val gone = person("Gone", Unique.email("gone", "example.org"), None, password = None)
        // the join committed, then the account was retired before its invitation (A-4)
        val retiring = new UserService(new RecordingMail, app.configuration, tx = PoolTxRunner) {
          override def addAccountToContest(creator: User, accountId: Long, contest: ContestJury,
              role: String, sendInvitation: Boolean, tellOwner: Boolean, comment: String, keepLiveInvitation: Boolean,
              fromSource: Option[Long])(
              implicit messages: Messages, linkHost: LinkHost): UserService.SearchAdded =
            UserService.SearchAdded(UserService.JoinedContest(User.findById(accountId).get, UserService.Mail.Retired),
              UserService.SearchNotice.NotNeeded)
        }
        val controller = new UserController(app.injector.instanceOf[ControllerComponents], retiring,
          app.injector.instanceOf[BlockingExecutionContext], tx = PoolTxRunner)
        val r = call(controller.addExistingAccount(Some(contestId)),
          FakeRequest(POST, s"/admin/users/add-existing?contestId=$contestId").withSession(
            sessionFor(admin, Some(contestId)): _*)
            .withFormUrlEncodedBody("accountId" -> gone.getId.toString, "role" -> "jury").withCSRFToken)
        val text = flash(r).get("users-added").get
        text must contain("Existing accounts added to the contest: 0.")
        text must contain("Not invited, the account having been retired meanwhile: 1.")
        text must not(contain("without a password yet"))
        UserService.confirmedOutcome(UserService.JoinedContest(gone, UserService.Mail.Retired),
          member = true) === "retired"
      }
    }

    "never mail the owner unless asked, and always leave them a notice in the tool [M1]" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, adminName = Some("Admin Ten"))
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        val verified = person("Verified Elsewhere", Unique.email("verified", "example.org"), Some(otherId))
        val unverified = person("Unverified", Unique.email("unverified", "example.org"), None, verified = false)
        val noRole = person("No Role", Unique.email("norole", "example.org"), None)
        val placeholder = person("No Address", "", Some(otherId), password = None, wiki = Some("PlaceholderWiki"))
        val mail = new RecordingMail
        implicit val messages: Messages = messagesOf
        val service = userService(mail)
        val contest = ContestJuryJdbc.findById(contestId).get

        // unticked: no mail, the notice in the tool, logged
        val (joined, lines) =
          accountLog(LogCapture.everyThread)(service.addAccountToContest(admin, verified.getId, contest, "jury"))
        joined.added must beAnInstanceOf[UserService.JoinedContest]
        joined.notice === UserService.SearchNotice.NotSent
        mail.sent must beEmpty
        lines === Seq(
          s"account_added_notice accountId=${verified.getId} byAccountId=${admin.getId} contestId=$contestId " +
            "outcome=not_sent inApp=true")
        AccountNotices.pending(verified.getId, 0L).map(n => (n.contestName, n.role, n.byName, n.invited)) ===
          Seq((s"${ac.contest.name} ${ac.contest.year} in Andorra", "jury", "Admin Ten", false))

        // ticked: from the tool's sender; an invitation's sentence
        service.addAccountToContest(admin, unverified.getId, contest, "organizer", tellOwner = true).notice ===
          UserService.SearchNotice.Sent
        mail.sent.map(m => (m._1.email, m._2.email)) === Seq((service.systemSender.email, unverified.email))
        mail.sent.head._3 === s"You were added to ${ac.contest.name}"
        mail.sent.head._4 must contain("with the role Organizer").and(contain("once you accept the invitation"))
          .and(contain("Added by Admin Ten, an admin of the contest."))
        AccountNotices.pending(unverified.getId, 0L).map(n => (n.role, n.invited)) === Seq(("organizer", true))

        // a role without access, by an admin without a name: nothing for them to do, and the fallback
        mail.sent.clear()
        val unnamed = person("", Unique.email("unnamed"), Some(contestId), "admin")
        val board = person("Board", Unique.email("board", "example.org"), None)
        service.addAccountToContest(unnamed, board.getId, contest, User.BOARD_ROLE, tellOwner = true).notice ===
          UserService.SearchNotice.Sent
        mail.sent.head._4 must contain("with the role Board")
          .and(contain("There is nothing you need to do: this role doesn't open the contest's pages for you."))
          .and(contain("Added by an admin of the contest."))
        AccountNotices.pending(board.getId, 0L).map(n => (n.role, n.invited)) === Seq(("board", false))

        // "No role": a membership, but nothing for its owner to open or do: no notice, no mail, ticked or not
        mail.sent.clear()
        val (noRoleAdd, noRoleLines) =
          accountLog(LogCapture.everyThread)(
            service.addAccountToContest(unnamed, noRole.getId, contest, User.NO_ROLE, tellOwner = true))
        noRoleAdd.notice === UserService.SearchNotice.NoRole
        noRoleAdd.added must beAnInstanceOf[UserService.JoinedContest]
        UserContestJdbc.find(noRole.getId, contestId) must beSome(UserContest(noRole.getId, contestId, User.NO_ROLE))
        mail.sent must beEmpty
        noRoleLines === Seq(s"account_added_notice accountId=${noRole.getId} byAccountId=${unnamed.getId} " +
          s"contestId=$contestId outcome=no_role inApp=false")
        AccountNotices.pending(noRole.getId, 0L) must beEmpty

        // ticked without an email: nothing mailed; a member already: nothing at all
        mail.sent.clear()
        service.addAccountToContest(admin, placeholder.getId, contest, "jury", tellOwner = true).notice ===
          UserService.SearchNotice.NoEmail
        service.addAccountToContest(admin, verified.getId, contest, "jury", tellOwner = true).notice ===
          UserService.SearchNotice.NotNeeded
        mail.sent must beEmpty

        // the page says what happened, and "by email" only when it was
        val other = person("Page", Unique.email("page", "example.org"), Some(otherId))
        val inApp = flash(add(admin, contestId, other.getId.toString)).get("users-added").get
        inApp must contain("Its owner will see a notice in the tool when they sign in.")
        inApp must not(contain("by email"))
        val told = person("Page Told", Unique.email("told", "example.org"), Some(otherId))
        flash(add(admin, contestId, told.getId.toString, tell = true)).get("users-added") must
          beSome(contain("and was told by email"))
        // "No role" through the page: added, and the page says its owner isn't told
        val quiet = person("Page Quiet", Unique.email("quiet", "example.org"), Some(otherId))
        val quietText =
          flash(add(admin, contestId, quiet.getId.toString, User.NO_ROLE, tell = true)).get("users-added").get
        quietText must contain("Existing accounts added to the contest: 1")
        quietText must contain("Its owner isn't told: with the role No role there is nothing for them to open or do.")
        AccountNotices.pending(quiet.getId, 0L) must beEmpty
      }
    }

    "show the owner the notice: a bar after sign-in, the list on their profile, dismissed in this browser [M1]" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2, adminName = Some("Admin Ten"))
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        val owner = person("Owner", Unique.email("owner", "example.org"), Some(otherId))
        implicit val messages: Messages = messagesOf
        userService(new RecordingMail).addAccountToContest(admin, owner.getId, ContestJuryJdbc.findById(contestId).get,
          "jury")
        val changeId = AccountNotices.pending(owner.getId, 0L).head.changeId

        // sign-in sets the bar's flag
        val signIn = call(loginController(new RecordingMail).auth(),
          FakeRequest(POST, "/auth")
            .withFormUrlEncodedBody("login" -> owner.email, "password" -> "secret").withCSRFToken)
        // a juror without an open round lands on the "no round yet" page (200), signed in
        session(signIn).get(Secured.AccountId) must beSome(owner.getId.toString)
        session(signIn).get(AccountNotices.SessionKey) must beSome("1")
        val signedIn = session(signIn).data.toSeq

        // the bar on the next page (the juror's start page), leading to the list on the profile
        val start = contentAsString(route(app, FakeRequest(GET, "/").withSession(signedIn: _*)).get)
        start must contain("id=\"account-notices-bar\"")
        start must contain(s"/users/edit/${owner.getId}#account-notices")
        val profile =
          contentAsString(route(app, FakeRequest(GET, s"/users/edit/${owner.getId}").withSession(signedIn: _*)).get)
        profile must not(contain("account-notices-bar"))
        profile must contain("id=\"account-notices\"")
        profile must contain(s"You were added to ${ac.contest.name} ${ac.contest.year} in Andorra by Admin Ten, " +
          "an admin of the contest, " +
          "with the role Juror.")
        profile must contain("You can open the contest the next time you sign in.")

        // dismissed: a cookie for this account, the flag gone, the list empty
        val dismiss = route(app,
          FakeRequest(POST, "/users/notices/dismiss").withSession(signedIn: _*)
            .withFormUrlEncodedBody("upTo" -> changeId.toString))
          .get
        status(dismiss) === SEE_OTHER
        cookies(dismiss).get(AccountNotices.CookieName).map(_.value) must beSome(s"${owner.getId}.$changeId")
        session(dismiss).get(AccountNotices.SessionKey) must beNone
        val seen = cookies(dismiss).get(AccountNotices.CookieName).get
        val after = contentAsString(route(app,
          FakeRequest(GET, s"/users/edit/${owner.getId}")
            .withSession(session(dismiss).data.toSeq: _*).withCookies(seen))
          .get)
        after must not(contain("account-notices"))
        // another account's cookie hides nothing; nor does a sign-in after the dismiss set the flag
        AccountNotices.seenUpTo(
          FakeRequest().withCookies(Cookie(AccountNotices.CookieName,
            s"${admin.getId}.$changeId")),
          owner.getId) === 0L
        val again = call(loginController(new RecordingMail).auth(),
          FakeRequest(POST, "/auth").withCookies(seen)
            .withFormUrlEncodedBody("login" -> owner.email, "password" -> "secret").withCSRFToken)
        session(again).get(AccountNotices.SessionKey) must beNone

        // nobody else sees them, and a page without the flag shows no bar
        contentAsString(route(app,
          FakeRequest(GET, s"/users/edit/${admin.getId}").withSession(sessionFor(admin, Some(contestId)): _*)).get) must
          not(contain("account-notices"))
        // not root either, on the owner's edit page (the list is the own profile's)
        val root = verifiedRoot()
        contentAsString(route(app,
          FakeRequest(GET, s"/users/edit/${owner.getId}?contestId=$contestId")
            .withSession(sessionFor(root, None): _*))
          .get) must not(contain("account-notices"))
      }
    }

    "keep the notices' cookie Secure as the session's, drop a stale bar, and need the CSRF token [M1]" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2, adminName = Some("Admin Ten"))
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        val owner = person("Owner", Unique.email("owner", "example.org"), Some(otherId))
        implicit val messages: Messages = messagesOf
        userService(new RecordingMail).addAccountToContest(admin, owner.getId, ContestJuryJdbc.findById(contestId).get,
          "jury")
        val flagged = sessionFor(owner, None) :+ (AccountNotices.SessionKey -> "1")
        def dismissWith(secure: Boolean) = call(
          new UserController(app.injector.instanceOf[ControllerComponents], userService(new RecordingMail),
            app.injector.instanceOf[BlockingExecutionContext],
            new ThemeCookies(SessionConfiguration(secure = secure)), tx = PoolTxRunner).dismissNotices(),
          FakeRequest(POST, "/users/notices/dismiss").withSession(flagged: _*).withCSRFToken)
        for (secure <- Seq(true, false))
          cookies(dismissWith(secure)).get(AccountNotices.CookieName).map(_.secure) must beSome(secure)

        // the own profile with nothing left to see (dismissed in another tab) drops the bar's flag
        val seen = cookies(dismissWith(false)).get(AccountNotices.CookieName).get
        val stale =
          route(app, FakeRequest(GET, s"/users/edit/${owner.getId}").withSession(flagged: _*).withCookies(seen)).get
        status(stale) === OK
        contentAsString(stale) must not(contain("account-notices"))
        session(stale).get(AccountNotices.SessionKey) must beNone
        session(stale).get(Secured.UserName) must beSome(owner.email)
        // with notices left, it keeps it
        session(route(app, FakeRequest(GET, s"/users/edit/${owner.getId}").withSession(flagged: _*)).get)
          .get(AccountNotices.SessionKey) must beSome("1")
      }
    }

    "refuse a dismiss without the CSRF token, through the router [M1]" in {
      withCsrfApp { app =>
        implicit val a: Application = app
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2, adminName = Some("Admin Ten"))
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        val owner = person("Owner", Unique.email("owner", "example.org"), Some(otherId))
        implicit val messages: Messages = messagesOf
        userService(new RecordingMail).addAccountToContest(admin, owner.getId, ContestJuryJdbc.findById(contestId).get,
          "jury")
        val refused = route(app,
          FakeRequest(POST, "/users/notices/dismiss")
            .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> owner.email, "csrfToken" -> csrfToken(app),
              AccountNotices.SessionKey -> "1")
            .withFormUrlEncodedBody("upTo" -> "999999"))
          .get
        status(refused) === FORBIDDEN
        cookies(refused).get(AccountNotices.CookieName) must beNone
        // the flag stays: the session is not changed (or, if written, still has it)
        val after = session(refused)
        (after.data.isEmpty || after.get(AccountNotices.SessionKey).contains("1")) must beTrue
      }
    }

    "make a notice only from the search's own marker, never from a comment typed in the edit form [M1]" in {
      testDbApp { implicit app =>
        val ac = adminContest(adminName = Some("Admin Ten"))
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val owner = person("Owner", Unique.email("owner", "example.org"), Some(contestId))
        // the edit form refuses the marker, in any case and spacing; other comments pass
        for (typed <- Seq("from search", " From  SEARCH ", "FROM SEARCH"))
          UserController.editExtrasForm.bind(Map("comment" -> typed)).hasErrors must beTrue
        UserController.editExtrasForm.bind(Map("comment" -> "found it by search")).hasErrors must beFalse
        // a row with another spelling (an older comment, say) is no notice: the match is exact
        sql"""INSERT INTO account_change (user_id, actor_id, contest_id, field, new_value, comment)
                VALUES (${owner.getId}, ${admin.getId}, $contestId, ${AccountChangeJdbc.Role}, 'jury', 'From search')""".update.apply()
        AccountNotices.pending(owner.getId, 0L) must beEmpty
      }
    }

    "change nothing for a member, and refuse an unknown id, a deleted account and a role that isn't one" in {
      testDbApp { implicit app =>
        val ac = adminContest(named = true)
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val member = person("Member", Unique.email("member", "example.org"), Some(contestId))
        val already = add(admin, contestId, member.getId.toString, "admin")
        status(already) === SEE_OTHER
        flash(already).get("users-added") must beSome(contain("Already in the contest: 1"))
        UserContestJdbc.find(member.getId, contestId) must beSome(UserContest(member.getId, contestId, "jury"))

        status(add(admin, contestId, "999999")) === NOT_FOUND
        val gone = person("Gone", Unique.email("gone", "example.org"), None)
        delete(gone)
        status(add(admin, contestId, gone.getId.toString)) === NOT_FOUND
        UserContestJdbc.findByUser(gone.getId) must beEmpty

        // a password and no address: it may not take the role, and no invitation can reach it
        val noAddress = person("No Address", "", None, verified = false, wiki = Some("NoAddressWiki"))
        val refused = add(admin, contestId, noAddress.getId.toString)
        status(refused) === SEE_OTHER
        flash(refused).get("users-added") must beSome(contain("the account has no email for an invitation"))
        UserContestJdbc.findByUser(noAddress.getId) must beEmpty
        AccountTokenJdbc.findByUser(noAddress.getId) must beEmpty

        val target = person("Target", Unique.email("target", "example.org"), None)
        status(add(admin, contestId, target.getId.toString, "root")) === BAD_REQUEST
        status(add(admin, contestId, "not-a-number")) === BAD_REQUEST
        UserContestJdbc.findByUser(target.getId) must beEmpty
      }
    }

    "give signed-out users, organizers, jurors and inactive members nothing" in {
      testDbApp { implicit app =>
        val contestId = newContest().getId
        val target = person("Target", Unique.email("target", "example.org"), None)
        val signedOut = route(app,
          FakeRequest(POST, s"/admin/users/add-existing?contestId=$contestId")
            .withFormUrlEncodedBody("accountId" -> target.getId.toString, "role" -> "jury"))
          .get
        status(signedOut) === SEE_OTHER
        redirectLocation(signedOut) must beSome(startWith("/auth"))
        for (role <- Seq("organizer", "jury", "no", "staff")) {
          val user = person(role, Unique.email(role), Some(contestId), role)
          status(add(user, contestId, target.getId.toString)) === FORBIDDEN
        }
        // L4: an admin of another contest, from its own session's contest or this one's
        val otherId = newContest().getId
        val otherAdmin = person("Other Admin", Unique.email("admin20"), Some(otherId), "admin")
        for (current <- Seq(otherId, contestId)) {
          val r = route(app,
            FakeRequest(POST, s"/admin/users/add-existing?contestId=$contestId")
              .withSession(sessionFor(otherAdmin, Some(current)): _*)
              .withFormUrlEncodedBody("accountId" -> target.getId.toString, "role" -> "jury"))
            .get
          status(r) === FORBIDDEN
        }
        UserContestJdbc.findByUser(target.getId) must beEmpty

        // L1: a root account is not found by an admin's add either (404), and nothing is written
        val admin = person("Admin", Unique.email("admin"), Some(contestId), "admin")
        val rootAccount = verifiedRoot()
        status(add(admin, contestId, rootAccount.getId.toString)) === NOT_FOUND
        UserContestJdbc.findByUser(rootAccount.getId) must beEmpty
      }
    }

    "refuse an account deleted while the add waited for its row lock, writing nothing" in {
      testDbApp { implicit app =>
        val ac = adminContest(named = true)
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val target = person("Target", Unique.email("target", "example.org"), None)
        implicit val messages: Messages = messagesOf
        implicit val ec: ExecutionContext = ExecutionContext.global
        val contest = ContestJuryJdbc.findById(contestId).get
        val locked = new CountDownLatch(1)
        val release = new CountDownLatch(1)
        // another transaction holds the row and deletes the account, uncommitted
        val holder = Future {
          DB.localTx { implicit s =>
            val _ = User.lockRow(target.getId)
            sql"UPDATE users SET deleted_at = NOW() WHERE id = ${target.getId}".update.apply()
            locked.countDown()
            release.await()
          }
        }
        locked.await()
        // the lookup before the lock sees the account (the delete isn't committed), then waits
        val adding =
          Future(userService(new RecordingMail).addAccountToContest(admin, target.getId, contest, "jury").added)
        try LockWaits.rowLockWaits("users", target.getId, Seq("X"), adding) === "LOCK WAIT"
        finally release.countDown()
        Await.result(holder, 20.seconds)
        Await.ready(adding, 20.seconds).value.get must beLike {
          case Failure(_: UserService.AccountNotFound) => ok
        }
        UserContestJdbc.findByUser(target.getId) must beEmpty
        AccountChangeJdbc.findByUser(target.getId, None, 10) must beEmpty
      }
    }
  }
}
