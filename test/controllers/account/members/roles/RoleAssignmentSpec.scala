package controllers
package account.members.roles

import RoleAssignmentFixture.{member, root, setRootRaw, state}
import db.RoleAllowlistMigration
import db.scalikejdbc.AccountTokenJdbc
import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.{PasswordUse, User, UserContestJdbc}
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import play.api.Application
import play.api.i18n.Messages
import play.api.i18n.{Lang, MessagesImpl}
import play.api.libs.json.Json
import play.api.mvc.{ControllerComponents, EssentialAction, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc.scalikejdbcSQLInterpolationImplicitDef
import services.LinkHost
import services.{PasswordHasher, SMTPOrWikiMail, UserService}
import testkit.Fixtures.adminContest
import testkit.{AppDbSpec, SerialGroup, TestData, Unique}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._
import scala.util.Try

/** N1: a contest role is exactly one allowlisted value ([[User.ContestRoles]]); root comes only
  * from users.is_root, which only root sets. An admin's `/users/save` with anything else is a
  * 400 that writes nothing, for their own account, another member and a new or existing
  * account; a stored bad role grants nothing.
  */
class RoleAssignmentSpec extends AppDbSpec with IdiomaticMockito with ArgumentMatchersSugar with SerialGroup {
  override protected def serialReason: String =
    "runs DDL or locks tables"

  private def mailer = mock[SMTPOrWikiMail]

  private def userService(implicit app: Application) =
    new UserService(mailer, app.configuration, passwords = PasswordUse.On, tx = PoolTxRunner,
      links = new RouteAccountLinks)

  private def controller(implicit app: Application) =
    new UserController(app.injector.instanceOf[ControllerComponents], userService,
      app.injector.instanceOf[BlockingExecutionContext], passwords = PasswordUse.On, tx = PoolTxRunner,
      hasher = PasswordHasher.default)

  private def messages = MessagesImpl(Lang("en"), Helpers.stubMessagesApi())

  /** Values an admin must not store: N1's root through a list, root variants, the marker,
    * unknown words and the legacy hand-disabled values.
    */
  private val badRoles = Seq(
    "root", "jury,root", "jury, root", "admin,root", " root", "root ", "ROOT", "Root",
    "USER_ID_1", "superuser", "jury1", "Jury", "jury ", "admin "
  )

  private def save(as: User, contestId: Long, fields: (String, String)*)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(
      controller.saveUser(),
      FakeRequest(POST, "/users/save")
        .withSession(Secured.UserName -> as.email, Secured.CurrentContestId -> contestId.toString)
        .withFormUrlEncodedBody(fields: _*)
        .withCSRFToken
    )
  }

  private def form(id: Long, email: String, contestId: Long, role: String) =
    Seq("id" -> id.toString, "fullname" -> email, "email" -> email, "roles" -> role, "contest" -> contestId.toString)

  /** The edit page's Root field as a browser sends it: the checkbox's value if ticked, then the
    * hidden "false" after it.
    */
  private val rootTicked = Seq("root" -> "true", "root" -> "false")
  private val rootUnticked = Seq("root" -> "false")

  private def page(as: User, contestId: Long, action: EssentialAction, path: String)(
      implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(action,
      FakeRequest(GET, path)
        .withSession(Secured.UserName -> as.email, Secured.CurrentContestId -> contestId.toString).withCSRFToken)
  }

  private def editPage(as: User, id: Long, contestId: Long)(implicit app: Application): String =
    contentAsString(page(as, contestId, controller.editUser(id, Some(contestId)),
      s"/users/edit/$id?contestId=$contestId"))

  /** Each bad role, saved by `as`: a 400 each time and nothing changed. */
  private def refused(as: User, contestId: Long, fields: String => Seq[(String, String)])(implicit app: Application) = {
    val before = state()
    val statuses = badRoles.map(role => role -> status(save(as, contestId, fields(role): _*)))
    (statuses.filterNot(_._2 == BAD_REQUEST) === Nil) and (state() === before)
  }

  "an admin's /users/save [A-08]" should {
    "refuse a role that is not a contest role for their own account" in {
      testDbApp { implicit app =>
        val ac = adminContest(unusablePassword = true)
        val (admin, cid) = (ac.admin, ac.contest.getId)
        refused(admin, cid, form(admin.getId, admin.email, cid, _))
      }
    }

    "refuse it for another member of the contest" in {
      testDbApp { implicit app =>
        val ac = adminContest(unusablePassword = true)
        val (admin, cid) = (ac.admin, ac.contest.getId)
        val bob = member(Unique.email("bob"), cid -> "jury")
        refused(admin, cid, form(bob.getId, bob.email, cid, _))
      }
    }

    "refuse it for a new account (id = 0), creating nothing" in {
      testDbApp { implicit app =>
        val newEmail = Unique.email("new")
        val ac = adminContest(unusablePassword = true)
        val (admin, cid) = (ac.admin, ac.contest.getId)
        refused(admin, cid, form(0, newEmail, cid, _)) and
          (User.findByEmail(newEmail) === Nil)
      }
    }

    "refuse it for an existing account's email (id = 0), adding no membership" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, unusablePassword = true)
        val admin = ac.admin
        val Seq(cid, other) = ac.contests.map(_.getId)
        val carol = member(Unique.email("carol"), other -> "jury")
        refused(admin, cid, form(0, carol.email, cid, _))
      }
    }

    "refuse root for a root user's form" in {
      testDbApp { implicit app =>
        val ac = adminContest(unusablePassword = true)
        val (admin, cid) = (ac.admin, ac.contest.getId)
        val boss = root(Unique.email("boss"))
        TestData.addMembership(boss.getId, cid, "jury")
        val before = state()
        (status(save(admin, cid, form(boss.getId, boss.email, cid, User.ROOT_ROLE): _*)) === BAD_REQUEST) and
          (state() === before)
      }
    }

    "change nothing for an empty role (none given)" in {
      testDbApp { implicit app =>
        val ac = adminContest(unusablePassword = true)
        val (admin, cid) = (ac.admin, ac.contest.getId)
        val bob = member(Unique.email("bob"), cid -> "jury")
        val before = state()
        status(save(admin, cid, form(bob.getId, bob.email, cid, ""): _*))
        status(save(admin, cid, form(admin.getId, admin.email, cid, ""): _*))
        state() === before
      }
    }

    "save each contest role for another member" in {
      testDbApp { implicit app =>
        val ac = adminContest(unusablePassword = true)
        val (admin, cid) = (ac.admin, ac.contest.getId)
        val bob = member(Unique.email("bob"), cid -> "jury")
        User.FORM_ROLES.map { role =>
          (status(save(admin, cid, form(bob.getId, bob.email, cid, role): _*)) === SEE_OTHER) and
            (UserContestJdbc.find(bob.getId, cid).map(_.role) === Some(role))
        }.reduce(_ and _) and (User.findById(bob.getId).map(_.isRoot) === Some(false))
      }
    }

    "not change a role in another contest" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, unusablePassword = true)
        val admin = ac.admin
        val Seq(cid, other) = ac.contests.map(_.getId)
        val dave = member(Unique.email("dave"), other -> "jury")
        status(save(admin, cid, form(dave.getId, dave.email, other, "admin"): _*))
        UserContestJdbc.findByUser(dave.getId).map(m => (m.contestId, m.role)) === Seq((other, "jury"))
      }
    }
  }

  "an organizer's or a juror's /users/save [S-10]" should {
    "leave their own role as it is" in {
      testDbApp { implicit app =>
        val cid = newContest().getId
        val org = member(Unique.email("org"), cid -> "organizer")
        val jury = member(Unique.email("jury"), cid -> "jury")
        // their own profile is saved (303) with the role field ignored: only an admin's form
        // sets a role, so neither becomes admin
        (status(save(org, cid, form(org.getId, org.email, cid, "admin"): _*)),
          status(save(jury, cid, form(jury.getId, jury.email, cid, "admin"): _*))) === ((SEE_OTHER, SEE_OTHER)) and
          (UserContestJdbc.find(org.getId, cid).map(_.role) === Some("organizer")) and
          (UserContestJdbc.find(jury.getId, cid).map(_.role) === Some("jury"))
      }
    }

    "refuse a role that is not a contest role" in {
      testDbApp { implicit app =>
        val cid = newContest().getId
        val jury = member(Unique.email("jury"), cid -> "jury")
        refused(jury, cid, form(jury.getId, jury.email, cid, _))
      }
    }
  }

  "root's /users/save [R-03]" should {
    "make a member root with the Root field (ticked), writing no contest role" in {
      testDbApp { implicit app =>
        val cid = newContest().getId
        val boss = root(Unique.email("boss"))
        val bob = member(Unique.email("bob"), cid -> "jury")
        (status(save(boss, cid, form(bob.getId, bob.email, cid, "jury") ++ rootTicked: _*)) === SEE_OTHER) and
          (User.findById(bob.getId).map(_.isRoot) === Some(true)) and
          (UserContestJdbc.findByUser(bob.getId).map(_.role) === Seq("jury"))
      }
    }

    "keep a root account's root when changing its contest role (ticked, or no Root field)" in {
      testDbApp { implicit app =>
        val cid = newContest().getId
        val boss = root(Unique.email("boss"))
        val chief = root(Unique.email("chief"))
        TestData.addMembership(chief.getId, cid, "jury")
        (status(save(boss, cid, form(chief.getId, chief.email, cid, "organizer") ++ rootTicked: _*)) === SEE_OTHER) and
          (User.findById(chief.getId).map(_.isRoot) === Some(true)) and
          (UserContestJdbc.find(chief.getId, cid).map(_.role) === Some("organizer")) and
          (status(save(boss, cid, form(chief.getId, chief.email, cid, "admin"): _*)) === SEE_OTHER) and
          (User.findById(chief.getId).map(_.isRoot) === Some(true)) and
          (UserContestJdbc.find(chief.getId, cid).map(_.role) === Some("admin"))
      }
    }

    "take root away with the Root field unticked, leaving the contest role" in {
      testDbApp { implicit app =>
        val cid = newContest().getId
        val boss = root(Unique.email("boss"))
        val chief = root(Unique.email("chief"))
        TestData.addMembership(chief.getId, cid, "jury")
        (status(save(boss, cid, form(chief.getId, chief.email, cid, "jury") ++ rootUnticked: _*)) === SEE_OTHER) and
          (User.findById(chief.getId).map(_.isRoot) === Some(false)) and
          (UserContestJdbc.find(chief.getId, cid).map(_.role) === Some("jury")) and
          (User.findById(boss.getId).map(_.isRoot) === Some(true))
      }
    }

    "not take their own root away (a 400 that writes nothing)" in {
      testDbApp { implicit app =>
        val cid = newContest().getId
        val boss = root(Unique.email("boss"))
        TestData.addMembership(boss.getId, cid, "jury")
        val before = state()
        val result = save(boss, cid, form(boss.getId, boss.email, cid, "jury") ++ rootUnticked: _*)
        (status(result) === BAD_REQUEST) and (state() === before) and
          (Jsoup.parse(contentAsString(result)).select("#root_field .invalid-feedback").text ===
            "You can't change root for your own account. Another root can change it.")
      }
    }

    "make no new account root, root's add included: a 400 that creates nothing" in {
      testDbApp { implicit app =>
        val newEmail = Unique.email("new")
        val cid = newContest().getId
        val boss = root(Unique.email("boss"))
        val withRole = Seq("id" -> "0", "fullname" -> "New", "email" -> newEmail, "contest" -> cid.toString,
          "roles" -> "jury") ++ rootTicked
        val withoutRole = Seq("id" -> "0", "fullname" -> "New", "email" -> newEmail, "contest" -> cid.toString,
          "root" -> "true")
        val before = state()
        (status(save(boss, cid, withRole: _*)) === BAD_REQUEST) and
          (status(save(boss, cid, withoutRole: _*)) === BAD_REQUEST) and
          (User.findByEmail(newEmail) === Nil) and (state() === before)
      }
    }

    "make no existing account root from the add row: a 400 that adds no membership" in {
      testDbApp { implicit app =>
        val Seq(cid, other) = newContests(2).map(_.getId)
        val boss = root(Unique.email("boss"))
        val carol = member(Unique.email("carol"), other -> "jury")
        val before = state()
        (status(save(boss, cid, form(0, carol.email, cid, "jury") ++ rootTicked: _*)) === BAD_REQUEST) and
          (state() === before) and (User.findById(carol.getId).map(_.isRoot) === Some(false))
      }
    }

    "not undo another root's change from a page loaded before it (only a toggle of rootWas is saved)" in {
      testDbApp { implicit app =>
        val cid = newContest().getId
        val boss = root(Unique.email("boss"))
        val chief = root(Unique.email("chief"))
        TestData.addMembership(chief.getId, cid, "jury")
        val bob = member(Unique.email("bob"), cid -> "jury")
        // boss's page showed chief as root and bob as not; another root then changed both
        setRootRaw(chief.getId, root = false)
        setRootRaw(bob.getId, root = true)
        (status(
          save(boss, cid, form(chief.getId, chief.email, cid, "jury") ++ rootTicked :+ ("rootWas" -> "true"): _*)) ===
          SEE_OTHER) and
          (status(
            save(boss, cid, form(bob.getId, bob.email, cid, "jury") ++ rootUnticked :+ ("rootWas" -> "false"): _*)) ===
            SEE_OTHER) and
          (User.findById(chief.getId).map(_.isRoot) === Some(false)) and
          (User.findById(bob.getId).map(_.isRoot) === Some(true)) and
          // a real toggle of the shown state is saved
          (status(
            save(boss, cid, form(bob.getId, bob.email, cid, "jury") ++ rootUnticked :+ ("rootWas" -> "true"): _*)) ===
            SEE_OTHER) and
          (User.findById(bob.getId).map(_.isRoot) === Some(false))
      }
    }

    "keep the submitted rootWas on a page shown again, so that a resubmit doesn't undo another root's change" in {
      testDbApp { implicit app =>
        val cid = newContest().getId
        val boss = root(Unique.email("boss"))
        val chief = root(Unique.email("chief"))
        TestData.addMembership(chief.getId, cid, "jury")
        // boss's page showed chief as root; another root then took it away; boss's save is refused
        setRootRaw(chief.getId, root = false)
        val result = save(boss, cid,
          form(chief.getId, chief.email, cid, "jury") ++
            Seq("wikiAccount" -> "Bad|Name", "root" -> "true", "root" -> "false", "rootWas" -> "true"): _*)
        val page = Jsoup.parse(contentAsString(result))
        (status(result) === BAD_REQUEST) and
          (page.select("input[type=hidden][name=rootWas]").attr("value") === "true") and
          (page.select("input#root[type=checkbox]").hasAttr("checked") must beTrue) and
          (User.findById(chief.getId).map(_.isRoot) === Some(false))
      }
    }

    "refuse a Root change from a page whose email has changed since, then save it from the page shown again" in {
      testDbApp { implicit app =>
        val cid = newContest().getId
        val boss = root(Unique.email("boss"))
        val bob = member(Unique.email("bob"), cid -> "jury")
        val moved = Unique.email("moved")
        sql"UPDATE users SET email = $moved WHERE id = ${bob.getId}".update.apply()
        val stale = save(boss, cid,
          form(bob.getId, bob.email, cid, "jury") ++ rootTicked ++
            Seq("rootWas" -> "false", "emailWas" -> bob.email): _*)
        val page = Jsoup.parse(contentAsString(stale))
        def shown(field: String) = page.select(s"input[name=$field]").attr("value")
        (status(stale) === BAD_REQUEST) and
          (contentAsString(stale) must contain("changed by someone else meanwhile")) and
          (User.findById(bob.getId).map(u => u.isRoot -> u.email) === Some(false -> moved)) and
          // shown again with the address as it is now, in the field too: a resubmit doesn't change it back
          ((shown("email"), shown("emailWas")) === ((moved, moved))) and
          (status(save(boss, cid,
            form(bob.getId, moved, cid, "jury") ++ rootTicked ++
              Seq("rootWas" -> "false", "emailWas" -> moved): _*)) === SEE_OTHER) and
          (User.findById(bob.getId).map(u => u.isRoot -> u.email) === Some(true -> moved))
      }
    }

    "refuse root and an email change in one save, mailing nothing" in {
      testDbApp { implicit app =>
        val inviteeEmail = Unique.email("invitee")
        val otherEmail = Unique.email("other")
        val cid = newContest().getId
        val boss = root(Unique.email("boss"))
        // an invitee who has not set a password: their new email would get an invitation
        val invitee = TestData.createAccount(User(inviteeEmail, inviteeEmail, None, Set.empty, None))
        TestData.addMembership(invitee.getId, cid, "jury")
        val fields = Seq("id" -> invitee.getId.toString, "fullname" -> invitee.fullname, "email" -> otherEmail,
          "roles" -> "jury", "contest" -> cid.toString) ++ rootTicked
        val result = save(boss, cid, fields: _*)
        (status(result) === BAD_REQUEST) and
          (contentAsString(result) must contain("Change root and the email in separate saves.")) and
          (User.findById(invitee.getId).map(u => (u.isRoot, u.email)) === Some((false, inviteeEmail))) and
          (AccountTokenJdbc.findByUser(invitee.getId) must beEmpty)
      }
    }

    "refuse every value that is not a contest role, root included (root is no role)" in {
      testDbApp { implicit app =>
        val cid = newContest().getId
        val boss = root(Unique.email("boss"))
        val bob = member(Unique.email("bob"), cid -> "jury")
        refused(boss, cid, form(bob.getId, bob.email, cid, _)) and
          (User.findById(bob.getId).map(_.isRoot) === Some(false))
      }
    }
  }

  "an admin's Root field [A-08]" should {
    "change no account's root: a denial (403) that writes nothing, a 400 for a new account" in {
      testDbApp { implicit app =>
        val newEmail = Unique.email("new")
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(unusablePassword = true)
        val (admin, cid) = (ac.admin, ac.contest.getId)
        val bob = member(Unique.email("bob"), cid -> "jury")
        val boss = root(Unique.email("boss"))
        TestData.addMembership(boss.getId, cid, "jury")
        val before = state()
        val denied = Seq(
          save(admin, cid, form(bob.getId, bob.email, cid, "jury") ++ rootTicked: _*),
          save(admin, cid, form(bob.getId, bob.email, cid, "jury") :+ ("root" -> "true"): _*),
          save(admin, cid, form(bob.getId, bob.email, cid, "jury") ++ rootTicked :+ ("rootWas" -> "false"): _*),
          save(admin, cid, form(boss.getId, boss.email, cid, "jury") ++ rootUnticked: _*),
          save(admin, cid, form(admin.getId, admin.email, cid, "admin") ++ rootTicked: _*),
          // the same gate whatever the body's encoding: the bound form's value
          call(controller.saveUser(),
            FakeRequest(POST, "/users/save")
              .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> cid.toString)
              .withJsonBody(
                Json.toJson((form(bob.getId, bob.email, cid, "jury") :+ ("root" -> "true")).toMap))
              .withCSRFToken))
        val statuses = denied.map(status(_))
        (statuses.filterNot(_ == FORBIDDEN) === Nil) and
          (status(save(admin, cid, form(0, newEmail, cid, "jury") ++ rootTicked: _*)) === BAD_REQUEST) and
          (state() === before) and (User.findByEmail(newEmail) === Nil)
      }
    }
  }

  "the edit and users pages" should {
    "show root's Root checkbox with the account, not as a role, and not to an admin" in {
      testDbApp { implicit app =>
        val ac = adminContest(unusablePassword = true)
        val (admin, cid) = (ac.admin, ac.contest.getId)
        val boss = root(Unique.email("boss"))
        val chief = root(Unique.email("chief"))
        TestData.addMembership(chief.getId, cid, "jury")
        val bob = member(Unique.email("bob"), cid -> "jury")
        val asRoot = Jsoup.parse(editPage(boss, chief.getId, cid))
        val box = asRoot.select("input#root[type=checkbox]")
        val ownPage = Jsoup.parse(editPage(boss, boss.getId, cid))
        val asAdmin = Jsoup.parse(editPage(admin, bob.getId, cid))
        (box.size === 1) and (box.attr("name") === "root") and (box.attr("value") === "true") and
          (box.hasAttr("checked") must beTrue) and
          (asRoot.select("label[for=root]").text === "Root (every contest)") and
          // the unticked box's value, after it (the first value counts: before it, every save
          // would take root away)
          (asRoot.select("form:has(#root) [name=root]").asScala.map(i => i.attr("type") -> i.attr("value")).toList ===
            List("checkbox" -> "true", "hidden" -> "false")) and
          // the state the page shows, for a toggle only
          (asRoot.select("input[type=hidden][name=rootWas]").attr("value") === "true") and
          (asRoot.select("select#roles option[value=root]").size === 0) and
          (asRoot.select("select#roles option[selected]").attr("value") === "jury") and
          // one's own: shown, not submitted
          (ownPage.select("input#root[type=checkbox]").hasAttr("disabled") must beTrue) and
          (ownPage.select("input[type=hidden][name=root]").size === 0) and
          (asAdmin.select("[name=root]").size === 0) and
          (asAdmin.select("select#roles option[value=root]").size === 0)
      }
    }

    "describe the role select with the conflicts of interest help" in {
      testDbApp { implicit app =>
        val ac = adminContest(unusablePassword = true)
        val (admin, cid) = (ac.admin, ac.contest.getId)
        val bob = member(Unique.email("bob"), cid -> "jury")
        val edit = Jsoup.parse(editPage(admin, bob.getId, cid))
        val users =
          Jsoup.parse(contentAsString(page(admin, cid, controller.users(Some(cid)), s"/admin/users?contestId=$cid")))
        val imports = Jsoup.parse(contentAsString(page(admin, cid, controller.showImportUsers(Some(cid)),
          s"/admin/importusers?contestId=$cid")))
        def described(doc: Document, select: String) = {
          val ids = doc.select(select).attr("aria-describedby").split("\\s+").filter(_.nonEmpty).toSeq
          ids.flatMap(id => Option(doc.getElementById(id))).map(_.text)
        }
        val help = "Board, Audit committee and Staff give no access"
        (described(edit, "select#roles").exists(_.contains(help)) must beTrue) and
          (described(users, "select#roles").exists(_.contains(help)) must beTrue) and
          (described(imports, "select#import-role").exists(_.contains(help)) must beTrue)
      }
    }
  }

  "UserService.addToContest" should {
    "refuse a role that is not a contest role, creating nothing" in {
      testDbApp { implicit app =>
        val newEmail = Unique.email("new")
        val Seq(contest, other) = newContests(2)
        val admin =
          member(Unique.email("admin"), contest.getId -> "admin").copy(contestId = contest.id, roles = Set("admin"))
        val carol = member(Unique.email("carol"), other.getId -> "jury")
        val before = state()
        val notRefused = for {
          role <- badRoles
          email <- Seq(newEmail, carol.email)
          if Try(userService.addToContest(admin, User("", email, roles = Set(role)), Some(contest))(messages))
            .failed.toOption.forall(!_.isInstanceOf[UserService.RoleNotAssignable])
        } yield (role, email)
        (notRefused === Nil) and (state() === before)
      }
    }
  }

  "saveUser for a new user [A-07]" should {
    "not report another IllegalArgumentException as a refused role" in {
      testDbApp { implicit app =>
        val newEmail = Unique.email("new")
        val ac = adminContest(unusablePassword = true)
        val (admin, cid) = (ac.admin, ac.contest.getId)
        val failing = new UserService(mailer, app.configuration, passwords = PasswordUse.On, tx = PoolTxRunner,
          links = new RouteAccountLinks) {
          override def createNewUser(user: User, formUser: User, sendInvitation: Boolean)(
              implicit messages: Messages,
              linkHost: LinkHost) =
            throw new IllegalArgumentException("something else")
        }
        val controller = new UserController(app.injector.instanceOf[ControllerComponents], failing,
          app.injector.instanceOf[BlockingExecutionContext], passwords = PasswordUse.On, tx = PoolTxRunner,
          hasher = PasswordHasher.default)
        implicit val mat: Materializer = app.materializer
        val result = call(controller.saveUser(),
          FakeRequest(POST, "/users/save")
            .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> cid.toString)
            .withFormUrlEncodedBody(form(0, newEmail, cid, "jury"): _*)
            .withCSRFToken)
        status(result) must throwA[IllegalArgumentException](message = "something else")
      }
    }
  }

  "a stored membership role that is not a contest role" should {
    "grant no root and leave the membership inactive" in {
      testDbApp { implicit app =>
        val Seq(cid, other) = newContests(2).map(_.getId)
        val eve = member(Unique.email("eve"), other -> "jury")
        try {
          RoleAllowlistMigration.insertRaw(eve.getId, cid, "jury,root")
          val inSession = Secured.sessionUser(eve.email, Some(cid.toString), None, None).get
          val inContest = User.findInContest(eve.getId, cid).get
          implicit val mat: Materializer = app.materializer
          val page = call(controller.users(Some(cid)),
            FakeRequest(GET, s"/users/$cid").withSession(Secured.UserName -> eve.email,
              Secured.CurrentContestId -> cid.toString))
          (inSession.hasRole(User.ROOT_ROLE) must beFalse) and
            (inSession.contestId === Some(other)) and
            (inContest.hasRole(User.ROOT_ROLE) must beFalse) and
            (inContest.contestRoles === Set.empty[String]) and
            (UserContestJdbc.find(eve.getId, cid).map(_.active) === Some(false)) and
            (status(page) === FORBIDDEN)
        } finally RoleAllowlistMigration.restore()
      }
    }
  }
}
