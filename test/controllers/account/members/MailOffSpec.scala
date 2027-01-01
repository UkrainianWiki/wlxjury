package controllers
package account.members

import db.scalikejdbc.{
  AccountChangeJdbc,
  AccountTokenJdbc,
  PasswordUse,
  PoolTxRunner,
  User,
  UserContestJdbc,
  UserIdentity,
  UserIdentityJdbc
}
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.http.Writeable
import play.api.mvc.{ControllerComponents, EssentialAction, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import services.PasswordHasher
import services.oauth.{OAuthProviders, OAuthSettings}
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.SignIn.SignedInRequest
import testkit.{AccountTestSupport, OfflineWikiAccounts, RecordingMail, RecordingMailOff, ScopedAppDbSpec}
import testkit.{TestData, Unique}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The pages of an installation that sends no mail (`wlxjury.auth.mail = off`; the table of
  * docs/plans/2027-01-01-accounts-modules-plan.md): no page offers a mail, a form that asks for one all the same gets
  * what an unticked box does, the result says what to do instead, and nobody asks the mailer for anything
  * ([[RecordingMailOff]]). Who may make a link to share is as with mail on.
  */
class MailOffSpec extends ScopedAppDbSpec with AccountTestSupport {

  private def send[A: Writeable](action: EssentialAction, request: FakeRequest[A], by: Option[User],
      contestId: Option[Long])(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(action, by.fold(request)(request.signedInAs(_, contestId)).withCSRFToken)
  }

  private def get(action: EssentialAction, by: User, contestId: Option[Long])(implicit app: Application): Document = {
    val result = send(action, FakeRequest(GET, "/"), Some(by), contestId)
    status(result) === OK
    Jsoup.parse(contentAsString(result))
  }

  private def post(action: EssentialAction, by: User, contestId: Option[Long], form: (String, String)*)(implicit
      app: Application): Future[Result] =
    send(action, FakeRequest(POST, "/").withFormUrlEncodedBody(form: _*), Some(by), contestId)

  private def addFrom(mail: RecordingMail)(implicit app: Application): AddFromContestController =
    new AddFromContestController(app.injector.instanceOf[ControllerComponents], userService(mail),
      app.injector.instanceOf[BlockingExecutionContext], OAuthSettings.disabled, PoolTxRunner)

  /** The names of the controls of a mail on the page, its templates included. */
  private def mailControls(page: Document): Seq[String] =
    Seq("[name=sendInvitation]", "[name=tellOwner]", "[name=notify]", ".reinvite", "[form=reset-password]",
      "#reset-password").filter(selector =>
      !page.select(selector).isEmpty || Jsoup.parse(page.select("template").html).select(selector).size > 0)

  private def said(result: Future[Result]): String = flash(result).get("users-added").getOrElse("")

  private def stored(user: User): User = User.findById(user.getId).get

  private def tokens(user: User) = AccountTokenJdbc.findByUser(user.getId)

  private def byEmail(email: String): User = User.findByEmail(email).head

  private def saved(user: User, contestId: Long, role: String, changes: (String, String)*): Seq[(String, String)] =
    (Map("id" -> user.getId.toString, "fullname" -> user.fullname, "email" -> user.email,
      "contest" -> contestId.toString, "roles" -> role) ++ changes).toSeq

  "the users page" should {

    "offer no mail, and each person's link to share as before" in testDbApp { implicit app =>
      val ac = adminContest()
      val (admin, id) = (ac.admin, ac.contest.id)
      val joined = person("Joined", Unique.email("joined"), id, verified = false, password = None)
      val invited = person("Invited", Unique.email("invited"), None, verified = false)
      TestData.createLink(invited.getId, AccountTokenJdbc.Invitation, invited.email, id, Some("jury"), admin.id): Unit
      val on = get(userController(new RecordingMail).users(id), admin, id)
      val off = get(userController(new RecordingMailOff).users(id), admin, id)
      def links(page: Document) = page.select("form:has(.share-link)").eachAttr("action").asScala.toSeq

      (mailControls(on) === Seq("[name=sendInvitation]", "[name=tellOwner]", ".reinvite")) and
        (on.select("#users-mail-off, .ask-root").size === 0) and
        (mailControls(off) must beEmpty) and
        (off.select("#users-mail-off").text must startWith("This site sends no email.")) and
        (links(off) === links(on)) and
        (links(off) must contain(routes.UserController.shareInvitation(joined.getId, ac.contest.getId).url)) and
        (off.select("form.d-inline:has(.cancel-invitation)").size === 1)
    }

    "add a person with the box ticked as with it unticked, and say to create a link" in testDbApp { implicit app =>
      val ac = adminContest()
      val mail = new RecordingMailOff
      val email = Unique.email("new")
      val result = post(userController(mail).saveUser(), ac.admin, ac.contest.id, "id" -> "0", "fullname" -> "New",
        "email" -> email, "contest" -> ac.contest.getId.toString, "roles" -> "jury", "sendInvitation" -> "true")

      (status(result) === SEE_OTHER) and (said(result) must contain("Still without a link to sign in: 1.")) and
        (said(result) must not(contain("envelope"))) and (tokens(byEmail(email)) must beEmpty) and
        (mail.sent must beEmpty)
    }

    "keep the invitation of a role that waits unsent, and tell its owner in the tool only" in testDbApp {
      implicit app =>
        val ac = adminContest()
        val mail = new RecordingMailOff
        val waiting = person("Waiting", Unique.email("waiting"), None, verified = false)
        val result = post(userController(mail).addExistingAccount(ac.contest.id), ac.admin, ac.contest.id,
          "accountId" -> waiting.getId.toString, "role" -> "jury", "sendInvitation" -> "true", "tellOwner" -> "true")

        (said(result) must contain("Still without a link to sign in: 1.")) and
          (said(result) must contain("Its owner will see a notice in the tool when they sign in.")) and
          (tokens(waiting).map(t => (t.role, t.unsent, t.shared)) === Seq((Some("jury"), true, false))) and
          (AccountChangeJdbc.findByUser(waiting.getId, ac.contest.id, 10).map(c => c.field -> c.mailSent) ===
            Seq(AccountChangeJdbc.Invitation -> Some(false))) and
          (mail.sent must beEmpty)
    }

    "not greet a person who joins at once" in testDbApp { implicit app =>
      val ac = adminContest()
      TestData.setGreeting(ac.contest.getId, Greeting(Some("Hello"), use = true)): Unit
      val mail = new RecordingMailOff
      val known = person("Known", Unique.email("known"), None)
      val result = post(userController(mail).addExistingAccount(ac.contest.id), ac.admin, ac.contest.id,
        "accountId" -> known.getId.toString, "role" -> "jury", "sendInvitation" -> "true")
      (said(result) must contain("Existing accounts added to the contest: 1.")) and (UserContestJdbc.find(known.getId,
        ac.contest.getId) must beSome) and
        (mail.sent must beEmpty)
    }

    "send no invitation again: nothing made or revoked" in testDbApp { implicit app =>
      val ac = adminContest()
      val mail = new RecordingMailOff
      val juror = person("Juror", Unique.email("juror"), ac.contest.id, verified = false, password = None)
      TestData.createLink(juror.getId, AccountTokenJdbc.Invitation, juror.email, ac.contest.id): Unit
      val before = tokens(juror)
      val result = post(userController(mail).reinvite(juror.getId, ac.contest.getId), ac.admin, ac.contest.id)
      (said(result) === "No invitation was sent: this site sends no email. Create a link to share instead.") and
        (tokens(juror) === before) and (mail.sent must beEmpty)
    }
  }

  "the import, the add from another contest and the greeting" should {

    "import people with no box and no mail" in testDbApp { implicit app =>
      val ac = adminContest()
      val (email, mail) = (Unique.email("imported"), new RecordingMailOff)
      val controller = userController(mail)
      val page = get(controller.showImportUsers(ac.contest.id), ac.admin, ac.contest.id)
      val result = post(controller.importUsers(ac.contest.id), ac.admin, ac.contest.id, "userstoimport" -> email,
        "role" -> "jury", "sendInvitation" -> "true")
      (mailControls(page) must beEmpty) and (page.select("#import-mail-off").size === 1) and
        (said(result) must contain("Still without a link to sign in: 1.")) and
        (tokens(byEmail(email)) must beEmpty) and (mail.sent must beEmpty)
    }

    "add from another contest with no box and no mail" in testDbApp { implicit app =>
      val ac = adminContest(contests = 2, alsoAdminOf = Seq(1))
      val (here, source) = (ac.contest, ac.contests(1))
      val mail = new RecordingMailOff
      // no role with access in the source and an unproven address: the role waits
      val person1 = person("Board", Unique.email("board"), source.id, "board", verified = false)
      val page = get(addFrom(mail).page(here.id, source.id), ac.admin, here.id)
      val result = post(addFrom(mail).add(here.id), ac.admin, here.id, "from" -> source.getId.toString,
        "accountId" -> person1.getId.toString, s"role-${person1.getId}" -> "jury", "sendInvitation" -> "true")
      (mailControls(page) must beEmpty) and (page.select("#add-from-mail-off").size === 1) and
        (page.select("#add-from-notice").text must endWith("this site sends no email.")) and
        (said(result) must contain("the role waits until they use a link.")) and
        (said(result) must contain("Still without a link to sign in: 1.")) and
        (said(result) must not(contain("envelope"))) and
        (tokens(person1).map(_.unsent) === Seq(true)) and (mail.sent must beEmpty)
    }

    "confirm a wiki account with no box" in testDbApp { implicit app =>
      val ac = adminContest()
      val wiki = Unique.wikiName("Somebody")
      person("Somebody", Unique.email("somebody"), None, wiki = Some(wiki)): Unit
      val form = Seq("id" -> "0", "fullname" -> "Typed", "email" -> "", "wikiAccount" -> wiki,
        "contest" -> ac.contest.getId.toString, "roles" -> "jury")
      def page(mail: RecordingMail) =
        Jsoup.parse(contentAsString(post(userController(mail).saveUser(), ac.admin, ac.contest.id, form: _*)))
      (mailControls(page(new RecordingMail)) === Seq("[name=sendInvitation]", "[name=tellOwner]")) and
        (mailControls(page(new RecordingMailOff)) must beEmpty) and
        (page(new RecordingMailOff).select("#wiki-confirm-mail-off").size === 1)
    }

    "say at the greeting that it is not sent" in testDbApp { implicit app =>
      val ac = adminContest()
      def notes(mail: RecordingMail) =
        get(userController(mail).editGreeting(ac.contest.id), ac.admin, ac.contest.id).select("#greeting-mail-off").size
      (notes(new RecordingMailOff) === 1) and (notes(new RecordingMail) === 0)
    }
  }

  "another account's edit page" should {

    "offer neither mail nor reset, and change an address with no notice, said so in the change log" in testDbApp {
      implicit app =>
        val ac = adminContest()
        val root = verifiedRoot()
        val mail = new RecordingMailOff
        val controller = userController(mail)
        val juror = person("Juror", Unique.email("juror"), ac.contest.id)
        val page = get(controller.editUser(juror.getId, ac.contest.id), root, ac.contest.id)
        val email = Unique.email("changed")
        val result = post(controller.saveUser(), root, ac.contest.id,
          saved(juror, ac.contest.getId, "jury", "email" -> email, "emailWas" -> juror.email,
            "sendInvitation" -> "true"): _*)
        (mailControls(page) must beEmpty) and (page.select("#share-password-link").size === 1) and
          (page.select(".email-change-admin").text must endWith("This site sends no email: tell them yourself.")) and
          (status(result) === SEE_OTHER) and (stored(juror).email === email) and
          (said(result) must not(contain("notice was emailed"))) and
          (AccountChangeJdbc.findByUser(juror.getId, None, 10).filter(_.field == AccountChangeJdbc.Email)
            .map(_.mailSent) === Seq(Some(false))) and
          (tokens(juror) must beEmpty) and (mail.sent must beEmpty)
    }

    "refuse root's mailed password link: none made, and the account's sign-ins stay" in testDbApp { implicit app =>
      val root = verifiedRoot()
      val mail = new RecordingMailOff
      val juror = person("Juror", Unique.email("juror"), newContest().id)
      UserIdentityJdbc.create(UserIdentity(OAuthProviders.Google, Unique.tag(), juror.getId)): Unit
      val result = post(userController(mail).resetPassword(juror.getId), root, None)
      (flash(result).get("password-reset") must beSome(contain("this site sends no email"))) and
        (tokens(juror) must beEmpty) and (UserIdentityJdbc.findByUser(juror.getId).size === 1) and
        (stored(juror).authVersion === juror.authVersion) and (mail.sent must beEmpty)
    }
  }

  "one's own profile" should {

    "show the address read-only and whom to ask, and change none that is sent" in testDbApp { implicit app =>
      val ac = adminContest()
      val mail = new RecordingMailOff
      val controller = userController(mail)
      val juror = person("Juror", Unique.email("juror"), ac.contest.id)
      val page = get(controller.editUser(juror.getId), juror, ac.contest.id)
      val root = verifiedRoot()
      val rootPage = get(controller.editUser(root.getId), root, None)
      val result = post(controller.saveUser(), juror, ac.contest.id,
        saved(juror, ac.contest.getId, "jury", "fullname" -> "Another Name", "email" -> Unique.email("own"),
          "currentPassword" -> "secret"): _*)
      val refused = Jsoup.parse(contentAsString(result))
      (page.select("#email").hasAttr("readonly") must beTrue) and
        (page.select("#edit-user").text must contain("ask a contest admin or root: this site sends no email")) and
        (page.select("#currentPassword_help").text === "Needed to change your password.") and
        (rootPage.select("#edit-user").text must contain("ask another root user: this site sends no email")) and
        (status(result) === BAD_REQUEST) and (refused.select("#email").attr("value") === juror.email) and
        (refused.text must contain("Your email address was not changed.")) and
        (stored(juror).email === juror.email) and (stored(juror).fullname === juror.fullname) and
        (tokens(juror) must beEmpty) and (mail.sent must beEmpty)
    }

    "save the rest, and a new password, as before" in testDbApp { implicit app =>
      val ac = adminContest()
      val juror = person("Juror", Unique.email("juror"), ac.contest.id)
      val result = post(userController(new RecordingMailOff).saveUser(), juror, ac.contest.id,
        saved(juror, ac.contest.getId, "jury", "fullname" -> "Another Name", "currentPassword" -> "secret",
          "password" -> "a new one"): _*)
      (status(result) === SEE_OTHER) and (stored(juror).fullname === "Another Name") and
        (stored(juror).password !== juror.password)
    }

    "ask for no confirmation where neither a password nor an address can change" in testDbApp { implicit app =>
      val contest = newContest()
      val juror = person("Juror", Unique.email("juror"), contest.id)
      def page(mail: RecordingMail) = get(
        new UserController(app.injector.instanceOf[ControllerComponents],
          userService(mail), app.injector.instanceOf[BlockingExecutionContext], passwords = PasswordUse.Off,
          tx = PoolTxRunner, hasher = PasswordHasher.default) with OfflineWikiAccounts {}.editUser(juror.getId),
        juror, contest.id).select("#confirm-identity p").size
      (page(new RecordingMailOff) === 1) and (page(new RecordingMail) === 2)
    }
  }

  /** Decision 6: a contest's admin may share no link for a person who is in a contest that isn't theirs too. */
  "a person whom this admin may give no link" should {

    "be one to ask root for: one who joined at once signs in as before, one whose role waits needs root's link" in
      testDbApp { implicit app =>
        val here = adminContest()
        val elsewhere = newContest().id
        val mail = new RecordingMailOff
        val controller = userController(mail)
        val id = here.contest.id
        val joins = person("Joins", Unique.email("joins"), elsewhere, password = None)
        val waits = person("Waits", Unique.email("waits"), elsewhere, verified = false)
        Seq(joins, waits).foreach(u =>
          status(post(controller.addExistingAccount(id), here.admin, id, "accountId" -> u.getId.toString,
            "role" -> "jury")) === SEE_OTHER)
        val page = get(controller.users(id), here.admin, id)
        val rootsPage = get(controller.users(id), verifiedRoot(), id)
        def shares(p: Document, u: User) =
          p.select(s"form[action='${routes.UserController.shareInvitation(u.getId, here.contest.getId).url}']").size > 0
        val shared = post(controller.shareInvitation(waits.getId, here.contest.getId), here.admin, id)
        val byRoot = post(controller.shareInvitation(waits.getId, here.contest.getId), verifiedRoot(), id)

        (UserContestJdbc.find(joins.getId, here.contest.getId) must beSome) and
          (UserContestJdbc.find(waits.getId, here.contest.getId) must beNone) and
          (shares(page, joins) must beFalse) and (shares(page, waits) must beFalse) and
          (page.select(".pending-invitations .ask-root").text ===
            "The role waits for a link that only root can create: ask root.") and
          (page.select(
            s"tr:contains(${joins.email}) .ask-root").text === "If they can't sign in, ask root for a link.") and
          (rootsPage.select(".ask-root").size === 0) and (shares(rootsPage, waits) must beTrue) and
          (status(shared) === FORBIDDEN) and (status(byRoot) === OK) and (mail.sent must beEmpty)
      }

    "say so on a member's row" in testDbApp { implicit app =>
      val ac = adminContest()
      val juror = person("Both", Unique.email("both"), ac.contest.id, verified = false)
      TestData.addMembership(juror.getId, newContest().getId, "jury")
      val page = get(userController(new RecordingMailOff).users(ac.contest.id), ac.admin, ac.contest.id)
      page.select(s"tr:contains(${juror.email}) .ask-root").text === "If they can't sign in, ask root for a link."
    }

    "not be the admin who reads the page, whatever their own address" in testDbApp { implicit app =>
      val contest = newContest()
      val admin = person("Admin", Unique.email("admin"), contest.id, "admin", verified = false)
      val page = get(userController(new RecordingMailOff).users(contest.id), admin, contest.id)
      (page.select(s"tr:contains(${admin.email})").size must be_>(0)) and (page.select(".ask-root").size === 0)
    }
  }

  "the link to share" should {
    "let in an account that root made root before anyone signed in to it, as the guide says" in testDbApp {
      implicit app =>
        val ac = adminContest()
        val controller = userController(new RecordingMailOff)
        val root = verifiedRoot()
        val invitee = person("Invitee", Unique.email("invitee"), ac.contest.id, verified = false, password = None)
        // answered before the link is asked for
        val granted = status(post(controller.saveUser(), root, ac.contest.id,
          saved(invitee, ac.contest.getId, "jury", "root" -> "true", "rootWas" -> "false"): _*))
        val shared = post(controller.sharePasswordLink(invitee.getId, ac.contest.id), root, ac.contest.id)
        (granted === SEE_OTHER) and (stored(invitee).isRoot must beTrue) and (status(shared) === OK) and
          (tokens(invitee).count(_.live) === 1)
    }

    "be made by nobody who may not make it with mail on" in testDbApp { implicit app =>
      val ac = adminContest()
      val (id, contestId) = (ac.contest.id, ac.contest.getId)
      val controller = userController(new RecordingMailOff)
      val juror = person("Juror", Unique.email("juror"), id, verified = false, password = None)
      val root = verifiedRoot()
      TestData.addMembership(root.getId, contestId, "jury")
      val others = Seq(adminContest().admin, person("Organizer", Unique.email("organizer"), id, "organizer"),
        person("Another", Unique.email("another"), id), person("Inactive", Unique.email("inactive"), id, "no"))
      val byOthers = others.flatMap(by =>
        Seq(post(controller.shareInvitation(juror.getId, contestId), by, id),
          post(controller.sharePasswordLink(juror.getId, id), by, id),
          post(controller.reinvite(juror.getId, contestId), by, id)))
      val signedOut =
        send(controller.shareInvitation(juror.getId, contestId), FakeRequest(POST, "/").withFormUrlEncodedBody(), None,
          None)
      val ofRoot = Seq(post(controller.shareInvitation(root.getId, contestId), ac.admin, id),
        post(controller.sharePasswordLink(root.getId, id), ac.admin, id))
      // a reinvite that is allowed answers a redirect too, so a denial is the 403 itself
      ((byOthers ++ ofRoot).map(status(_)).distinct === Seq(FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
        ((byOthers ++ ofRoot :+ signedOut).map(r => contentAsString(r)).mkString must not(contain("/invitation/"))) and
        (tokens(juror) must beEmpty) and (tokens(root) must beEmpty)
    }
  }
}
