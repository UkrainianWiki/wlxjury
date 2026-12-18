package controllers
package account.duplicates

import RetireAccountFixture.{image, invitation, retired, roundOf, stored}
import db.scalikejdbc._
import org.apache.pekko.stream.Materializer
import org.intracer.wmua.Vote
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.{AccountRetirement, UserService}
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.SignIn.sessionFor
import testkit.TestData
import testkit.{AccountTestSupport, AppDbSpec, RecordingMail}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Retiring an empty duplicate account (docs/plans/2026-11-16-existing-accounts.md, "Retiring an
  * account", PR A-4; decision A3): the Edit user panel's unticked "Retire the account being
  * edited" with "Add that account to this contest instead", who may retire which account, what
  * makes an account not empty, the round job refusal (M4: a job, never a round held in review), the one transaction (memberships and
  * links gone, the email freed, sessions ended, sign-in refused), the change log and the
  * `security.account` lines, and the races with `round_user` inserts (round creation and adding a
  * juror skip or refuse a retired account; a retirement after an assignment is refused).
  */
class RetireAccountSpec extends AppDbSpec with AccountTestSupport {

  private implicit val autoSession: DBSession = AutoSession

  private def form(user: User, contestId: Long, role: String, changes: (String, String)*): Seq[(String, String)] =
    (Map("id" -> user.getId.toString, "fullname" -> user.fullname, "email" -> user.email,
      "emailWas" -> user.email, "wikiAccount" -> user.wikiAccount.getOrElse(""), "roles" -> role,
      "contest" -> contestId.toString, "lang" -> "en") ++ changes).toSeq

  private def save(mail: RecordingMail, by: User, contestId: Long, fields: Seq[(String, String)])(implicit
      app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).saveUser(),
      FakeRequest(POST, "/users/save").withSession(sessionFor(by, Some(contestId)): _*)
        .withFormUrlEncodedBody(fields: _*).withCSRFToken)
  }

  private def item(html: String, account: User): Element =
    Option(Jsoup.parse(html).selectFirst(s"#wiki-taken li[data-account-id=${account.getId}]"))
      .getOrElse(sys.error(s"no item for ${account.getId}"))

  private def submitted(add: Element): Seq[(String, String)] =
    add.select("input[type=hidden]").asScala.map(i => i.attr("name") -> i.attr("value")).toSeq ++
      add.select("select").asScala.map(s => s.attr("name") -> s.selectFirst("option[selected]").attr("value")) ++
      add.select("input[type=checkbox][checked]").asScala.map(i => i.attr("name") -> i.attr("value"))

  private def addExisting(by: User, contestId: Long, fields: Seq[(String, String)],
      mail: RecordingMail = new RecordingMail)(
      implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).addExistingAccount(Some(contestId)),
      FakeRequest(POST, "/admin/users/add-existing")
        .withSession(sessionFor(by, Some(contestId)): _*).withFormUrlEncodedBody(fields: _*).withCSRFToken)
  }

  private def liveLinks(u: User): Long =
    sql"SELECT COUNT(*) FROM account_token WHERE user_id = ${u.getId} AND revoked_at IS NULL AND used_at IS NULL"
      .map(_.long(1)).single().getOrElse(0L)

  "the Edit user panel's Retire [A-25]" should {

    "retire the edited account with the add: memberships, links and sessions gone, the address freed, logged, no mail" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val admin = adminContest(contests = Seq(10, 20), adminName = Some("Admin Ten")).admin
        val edited = person("Edited Person", "edited@example.org", Some(10), wiki = Some("Old Name"))
        val elsewhere = person("Shared Elsewhere", "else.where@example.org", Some(20), wiki = Some("Shared Wiki"))
        invitation(edited, 10, "organizer")
        val versionBefore = stored(edited).authVersion
        CoiMembers.forContest(10).keySet must contain(CoiMembers.normalize("Old Name"))
        val mail = new RecordingMail

        val html = contentAsString(save(mail, admin, 10, form(edited, 10, "jury", "wikiAccount" -> "Shared Wiki")))
        val add = item(html, elsewhere).selectFirst("form.wiki-taken-add")
        // unticked, with what it changes in the conflict-of-interest filter before the confirm
        val box = add.selectFirst("input[name=retireAccountId]")
        box.attr("type") === "checkbox"
        box.hasAttr("checked") must beFalse
        box.attr("value") === edited.getId.toString
        add.selectFirst(".wiki-taken-retire label").text === "Retire the account being edited (Edited Person)"
        add.selectFirst(".wiki-taken-retire-coi").text ===
          "The conflict-of-interest filter then no longer checks its wiki account Old Name, and checks Shared Wiki once that account is added."
        // as a browser sends it, unticked: the add only
        val unticked = submitted(add)
        unticked.map(_._1).toSet === Set("csrfToken", "accountId", "role")

        val (r, lines) = accountLog {
          val r = addExisting(admin, 10, unticked :+ ("retireAccountId" -> edited.getId.toString), mail)
          status(r)
          r
        }
        status(r) === SEE_OTHER
        flash(r).get("users-added") must beSome(contain("Account Edited Person was retired."))
        UserContestJdbc.find(elsewhere.getId, 10) must beSome(UserContest(elsewhere.getId, 10, "jury"))

        val gone = stored(edited)
        gone.deletedAt must beSome
        gone.email === ""
        gone.password must beNone
        gone.emailVerifiedAt must beNone
        gone.authVersion must not(beEqualTo(versionBefore))
        gone.fullname === "Edited Person"
        UserContestJdbc.findByUser(edited.getId) must beEmpty
        liveLinks(edited) === 0L
        // the change log: on the retired account (its address) and on the account added instead
        AccountChangeJdbc.findByUser(edited.getId, None, 10).map(c => (c.field, c.oldValue, c.comment, c.actorId)) ===
          Seq((AccountChangeJdbc.AccountRetired, Some("edited@example.org"), Some("#" + elsewhere.getId), admin.getId))
        AccountChangeJdbc.findByUser(elsewhere.getId, Some(10), 10).map(c => (c.field, c.comment)) must contain(
          (AccountChangeJdbc.AccountRetired, Some("#" + edited.getId)))
        lines must contain(s"account_retired accountId=${edited.getId} byAccountId=${admin.getId} contestId=10 " +
          s"keptAccountId=${elsewhere.getId} memberships=1 links=1")
        lines.mkString must not(contain("edited@example.org"))
        mail.sent must beEmpty

        // signed in nowhere: by its old address, its wiki account, or an old session
        User.login("edited@example.org", "secret") must beNone
        User.byUserName("Old Name") must beNone
        Secured.sessionUser("edited@example.org", Some("10"), Some(versionBefore.toString),
          Some(edited.getId.toString)) must
          beNone
        // the conflict-of-interest filter: its wiki account gone, the added one's in
        CoiMembers.forContest(10).keySet must not(contain(CoiMembers.normalize("Old Name")))
        CoiMembers.forContest(10).keySet must contain(CoiMembers.normalize("Shared Wiki"))
        // listed nowhere: the contest's users, root's all users, the search, the wiki account check
        User.findByContest(10).map(_.getId) must not(contain(edited.getId))
        User.findAllLive().map(_.getId) must not(contain(edited.getId))
        User.searchAccounts("Edited", None, 10).map(_._1.getId) must beEmpty
        User.otherAccountsWithWikiAccount(0L, "Old Name") must beEmpty

        // its address is free: an add by email creates a new account with it
        implicit val messages: play.api.i18n.Messages = messagesOf(app)
        val added = userService(mail).addToContest(admin,
          User("Edited Again", "edited@example.org", None, Set("jury"),
            None, Some(10)),
          ContestJuryJdbc.findById(10))
        added must beAnInstanceOf[UserService.NewAccount]
        added.user.getId must not(beEqualTo(edited.getId))
        User.findByEmail("edited@example.org").map(_.getId) === Seq(added.user.getId)
        // a stale copy of the retired account is never invited
        userService(mail).invite(admin, edited, ContestJuryJdbc.findById(10), Some("jury"), mail = false) must
          throwA[UserService.AccountNotFound]
        liveLinks(edited) === 0L
        mail.sent must beEmpty
      }
    }

    "say why it can't be retired, and offer nothing to whom may not retire it at all" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = Seq(10, 20), adminName = Some("Admin Ten"), named = true, root = true)
        val (root, admin) = (ac.root, ac.admin)
        val elsewhere = person("Shared Elsewhere", "else.where@example.org", Some(20), wiki = Some("Shared Wiki"))
        val voter = person("Voter", "voter@example.org", Some(10))
        selectionDao.batchInsert(Seq(Vote(image().pageId, voter.getId, roundOf(10).getId, 1)))
        val adminTarget = person("Other Admin", "other.admin@example.org", Some(10), "admin")
        val mail = new RecordingMail

        def addForm(by: User, edited: User, role: String) =
          item(contentAsString(save(mail, by, 10, form(edited, 10, role, "wikiAccount" -> "Shared Wiki"))), elsewhere)
            .selectFirst("form.wiki-taken-add")

        val notEmpty = addForm(admin, voter, "jury")
        notEmpty.select("input[name=retireAccountId]").size === 0
        notEmpty.selectFirst(".wiki-taken-retire-refused").text === "Voter can't be retired: it has votes."
        val anAdmin = addForm(admin, adminTarget, "admin")
        anAdmin.select("input[name=retireAccountId]").size === 0
        anAdmin.selectFirst(".wiki-taken-retire-refused").text ===
          "Other Admin can't be retired: it is an admin; only root can retire it."
        // root may retire an admin account; no conflict-of-interest note without a wiki account of its own
        val byRoot = addForm(root, adminTarget, "admin")
        byRoot.select("input[name=retireAccountId]").attr("value") === adminTarget.getId.toString
        byRoot.select(".wiki-taken-retire-coi").size === 0

        // a forged retire with the add: refused by the same rules, the add stays
        val r = addExisting(admin, 10,
          Seq("accountId" -> elsewhere.getId.toString, "role" -> "jury",
            "retireAccountId" -> adminTarget.getId.toString))
        status(r) === SEE_OTHER
        flash(r).get("users-added") must beSome(contain(
          "Other Admin was not retired: it is an admin; only root can retire it."))
        retired(adminTarget) must beFalse
        UserContestJdbc.find(elsewhere.getId, 10) must beSome
        // an account the admin may not change: named by its id only
        val inTwenty = person("Twenty Only", "twenty@example.org", Some(20))
        val forged = addExisting(admin, 10,
          Seq("accountId" -> elsewhere.getId.toString, "role" -> "jury",
            "retireAccountId" -> inTwenty.getId.toString))
        flash(forged).get("users-added") must beSome(
          contain(s"#${inTwenty.getId} was not retired: you may not change this account."))
        flash(forged).get("users-added").get must not(contain("Twenty Only"))
        retired(inTwenty) must beFalse
        mail.sent must beEmpty
      }
    }

    "retire nothing when the add gives nothing, and refuse a save of an account retired meanwhile" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = Seq(10, 20), adminName = Some("Admin Ten"), named = true, root = true)
        val (root, admin) = (ac.root, ac.admin)
        val edited = person("Edited Person", "edited@example.org", Some(10))
        // an account with a password and no address: an add by id gives it nothing (no invitation can reach it)
        val noEmail = TestData.createAccountIn(User("No Email", "", None, Set("jury"), Some(hash("secret")), Some(20),
          wikiAccount = Some("Shared Wiki")))
        val r = addExisting(admin, 10,
          Seq("accountId" -> noEmail.getId.toString, "role" -> "jury",
            "retireAccountId" -> edited.getId.toString))
        status(r) === SEE_OTHER
        flash(r).get("users-added") must beSome(contain("was not retired: the other account was not added."))
        retired(edited) must beFalse

        // root's form of the account, saved after it was retired: nothing written
        AccountRetirement.retire(root, edited.getId, Some(10), None).isRight must beTrue
        val saved = save(new RecordingMail, root, 10, form(edited, 10, "jury", "fullname" -> "Renamed"))
        status(saved) === BAD_REQUEST
        contentAsString(saved) must contain("This account has been retired meanwhile; nothing was saved.")
        stored(edited).fullname === "Edited Person"
      }
    }

    "need the CSRF token, through the router" in {
      withCsrfApp { app =>
        implicit val a: Application = app
        createContests(30)
        val root = verifiedRoot(named = true)
        val edited = person("Edited Person", "edited@example.org", Some(30))
        val elsewhere = person("Shared Elsewhere", "else.where@example.org", None, wiki = Some("Shared Wiki"))
        val sessionToken = csrfToken(app)
        val refused = route(app,
          FakeRequest(POST, "/admin/users/add-existing?contestId=30")
            .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> root.email, "csrfToken" -> sessionToken)
            .withFormUrlEncodedBody("accountId" -> elsewhere.getId.toString, "role" -> "jury",
              "retireAccountId" -> edited.getId.toString))
          .get
        status(refused) === FORBIDDEN
        retired(edited) must beFalse
        UserContestJdbc.findByUser(elsewhere.getId) must beEmpty

        val done = route(app,
          FakeRequest(POST, "/admin/users/add-existing?contestId=30")
            .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> root.email, "csrfToken" -> sessionToken)
            .withFormUrlEncodedBody("accountId" -> elsewhere.getId.toString, "role" -> "jury",
              "retireAccountId" -> edited.getId.toString, "csrfToken" -> sessionToken))
          .get
        status(done) === SEE_OTHER
        retired(edited) must beTrue
      }
    }
  }
}
