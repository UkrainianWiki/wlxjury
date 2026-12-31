package controllers
package account.duplicates

import RetireAccountFixture.{image, invitation, retired, roundOf, stored}
import db.scalikejdbc._
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import play.api.Application
import play.api.i18n.Messages
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.PasswordSignIn
import services.{AccountRetirement, UserService}
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.LogCapture
import testkit.SignIn.sessionFor
import testkit.{AccountTestSupport, RecordingMail, ScopedAppDbSpec}
import testkit.{TestData, Unique}
import ua.org.wikimedia.wlx.jury.Vote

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
class RetireAccountSpec extends ScopedAppDbSpec with AccountTestSupport {

  /** The example's names (testing practices §1.9a), made in the example (examples at once share no tag of the
    * spec's): its wiki accounts and its edited account's name, which the search and the conflict-of-interest map
    * read among every account; other examples' accounts stay (§2.1a).
    */
  private final class Names {
    private val tag = Unique.tag()
    val oldName = s"Old Name$tag"
    val sharedWiki = s"Shared Wiki$tag"
    // ended by a letter: the search matches a substring, and `-1` is one of `-10`'s
    val editedName = s"Edited Person${tag}x"
  }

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
        val names = new Names
        import names._
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2, adminName = Some("Admin Ten"))
        val (admin, contest, other) = (ac.admin, ac.contests(0), ac.contests(1))
        val c = contest.getId
        val editedEmail = Unique.email("edited", "example.org")
        val edited = person(editedName, editedEmail, contest.id, wiki = Some(oldName))
        val elsewhere = person("Shared Elsewhere", Unique.email("else.where", "example.org"), other.id,
          wiki = Some(sharedWiki))
        invitation(edited, c, "organizer")
        val versionBefore = stored(edited).authVersion
        CoiMembers.forContest(c).keySet must contain(CoiMembers.normalize(oldName))
        val mail = new RecordingMail

        val html = contentAsString(save(mail, admin, c, form(edited, c, "jury", "wikiAccount" -> sharedWiki)))
        val add = item(html, elsewhere).selectFirst("form.wiki-taken-add")
        // unticked, with what it changes in the conflict-of-interest filter before the confirm
        val box = add.selectFirst("input[name=retireAccountId]")
        box.attr("type") === "checkbox"
        box.hasAttr("checked") must beFalse
        box.attr("value") === edited.getId.toString
        add.selectFirst(".wiki-taken-retire label").text === s"Retire the account being edited ($editedName)"
        add.selectFirst(".wiki-taken-retire-coi").text ===
          s"The conflict-of-interest filter then no longer checks its wiki account $oldName, and checks $sharedWiki once that account is added."
        // as a browser sends it, unticked: the add only
        val unticked = submitted(add)
        unticked.map(_._1).toSet === Set("csrfToken", "accountId", "role")

        val (r, lines, named) = accountLogNaming(LogCapture.ids(accounts = Seq(edited.getId))) {
          val r = addExisting(admin, c, unticked :+ ("retireAccountId" -> edited.getId.toString), mail)
          status(r)
          r
        }
        status(r) === SEE_OTHER
        flash(r).get("users-added") must beSome(contain(s"Account $editedName was retired."))
        UserContestJdbc.find(elsewhere.getId, c) must beSome(UserContest(elsewhere.getId, c, "jury"))

        val gone = stored(edited)
        gone.deletedAt must beSome
        gone.email === ""
        gone.password must beNone
        gone.emailVerifiedAt must beNone
        gone.authVersion must not(beEqualTo(versionBefore))
        gone.fullname === editedName
        UserContestJdbc.findByUser(edited.getId) must beEmpty
        liveLinks(edited) === 0L
        // the change log: on the retired account (its address) and on the account added instead
        AccountChangeJdbc.findByUser(edited.getId, None, 10).map(c => (c.field, c.oldValue, c.comment, c.actorId)) ===
          Seq((AccountChangeJdbc.AccountRetired, Some(editedEmail), Some("#" + elsewhere.getId), admin.getId))
        AccountChangeJdbc.findByUser(elsewhere.getId, contest.id, 10).map(c => (c.field, c.comment)) must contain(
          (AccountChangeJdbc.AccountRetired, Some("#" + edited.getId)))
        lines must contain(s"account_retired accountId=${edited.getId} byAccountId=${admin.getId} contestId=$c " +
          s"keptAccountId=${elsewhere.getId} memberships=1 links=1")
        named.naming(editedEmail) must beEmpty // on no thread
        mail.sent must beEmpty

        // signed in nowhere: by its old address, its wiki account, or an old session
        PasswordSignIn.login(editedEmail, "secret", PasswordUse.On) must beNone
        User.byUserName(oldName) must beNone
        Secured.sessionUser(editedEmail, Some(c.toString), Some(versionBefore.toString),
          Some(edited.getId.toString)) must
          beNone
        // the conflict-of-interest filter: its wiki account gone, the added one's in
        CoiMembers.forContest(c).keySet must not(contain(CoiMembers.normalize(oldName)))
        CoiMembers.forContest(c).keySet must contain(CoiMembers.normalize(sharedWiki))
        // listed nowhere: the contest's users, root's all users, the search, the wiki account check
        User.findByContest(c).map(_.getId) must not(contain(edited.getId))
        User.findAllLive().map(_.getId) must not(contain(edited.getId))
        User.searchAccounts(editedName, None, 10).map(_._1.getId) must beEmpty
        User.otherAccountsWithWikiAccount(0L, oldName) must beEmpty

        // its address is free: an add by email creates a new account with it
        implicit val messages: Messages = messagesOf(app)
        val added = userService(mail).addToContest(admin,
          User("Edited Again", editedEmail, None, Set("jury"),
            None, contest.id),
          ContestJuryJdbc.findById(c))
        added must beAnInstanceOf[UserService.NewAccount]
        added.user.getId must not(beEqualTo(edited.getId))
        User.findByEmail(editedEmail).map(_.getId) === Seq(added.user.getId)
        // a stale copy of the retired account is never invited
        userService(mail).invite(admin, edited, ContestJuryJdbc.findById(c), Some("jury"), mail = false) must
          throwA[UserService.AccountNotFound]
        liveLinks(edited) === 0L
        mail.sent must beEmpty
      }
    }

    "say why it can't be retired, and offer nothing to whom may not retire it at all" in {
      testDbApp { implicit app =>
        val names = new Names
        import names._
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2, adminName = Some("Admin Ten"), named = true, root = true)
        val (root, admin, contest, other) = (ac.root, ac.admin, ac.contests(0), ac.contests(1))
        val c = contest.getId
        val elsewhere = person("Shared Elsewhere", Unique.email("else.where", "example.org"), other.id,
          wiki = Some(sharedWiki))
        val voter = person("Voter", Unique.email("voter", "example.org"), contest.id)
        TestData.insertVotes(Seq(Vote(image().pageId, voter.getId, roundOf(c).getId, 1)))
        val adminTarget = person("Other Admin", Unique.email("other.admin", "example.org"), contest.id, "admin")
        val mail = new RecordingMail

        def addForm(by: User, edited: User, role: String) =
          item(contentAsString(save(mail, by, c, form(edited, c, role, "wikiAccount" -> sharedWiki))), elsewhere)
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
        val r = addExisting(admin, c,
          Seq("accountId" -> elsewhere.getId.toString, "role" -> "jury",
            "retireAccountId" -> adminTarget.getId.toString))
        status(r) === SEE_OTHER
        flash(r).get("users-added") must beSome(contain(
          "Other Admin was not retired: it is an admin; only root can retire it."))
        retired(adminTarget) must beFalse
        UserContestJdbc.find(elsewhere.getId, c) must beSome
        // an account the admin may not change: named by its id only
        val inTwenty = person("Twenty Only", Unique.email("twenty", "example.org"), other.id)
        val forged = addExisting(admin, c,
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
        val names = new Names
        import names._
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2, adminName = Some("Admin Ten"), named = true, root = true)
        val (root, admin, contest, other) = (ac.root, ac.admin, ac.contests(0), ac.contests(1))
        val c = contest.getId
        val edited = person(editedName, Unique.email("edited", "example.org"), contest.id)
        // an account with a password and no address: an add by id gives it nothing (no invitation can reach it)
        val noEmail = TestData.createAccountIn(User("No Email", "", None, Set("jury"), Some(hash("secret")), other.id,
          wikiAccount = Some(sharedWiki)))
        val r = addExisting(admin, c,
          Seq("accountId" -> noEmail.getId.toString, "role" -> "jury",
            "retireAccountId" -> edited.getId.toString))
        status(r) === SEE_OTHER
        flash(r).get("users-added") must beSome(contain("was not retired: the other account was not added."))
        retired(edited) must beFalse

        // root's form of the account, saved after it was retired: nothing written
        AccountRetirement.retire(root, edited.getId, contest.id, None).isRight must beTrue
        val saved = save(new RecordingMail, root, c, form(edited, c, "jury", "fullname" -> "Renamed"))
        status(saved) === BAD_REQUEST
        contentAsString(saved) must contain("This account has been retired meanwhile; nothing was saved.")
        stored(edited).fullname === editedName
      }
    }

    "need the CSRF token, through the router" in {
      withCsrfApp { app =>
        val names = new Names
        import names._
        implicit val a: Application = app
        val contest = newContest()
        val root = verifiedRoot(named = true)
        val edited = person(editedName, Unique.email("edited", "example.org"), contest.id)
        val elsewhere = person("Shared Elsewhere", Unique.email("else.where", "example.org"), None,
          wiki = Some(sharedWiki))
        val sessionToken = csrfToken(app)
        val refused = route(app,
          FakeRequest(POST, s"/admin/users/add-existing?contestId=${contest.getId}")
            .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> root.email, "csrfToken" -> sessionToken)
            .withFormUrlEncodedBody("accountId" -> elsewhere.getId.toString, "role" -> "jury",
              "retireAccountId" -> edited.getId.toString))
          .get
        status(refused) === FORBIDDEN
        retired(edited) must beFalse
        UserContestJdbc.findByUser(elsewhere.getId) must beEmpty

        val done = route(app,
          FakeRequest(POST, s"/admin/users/add-existing?contestId=${contest.getId}")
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
