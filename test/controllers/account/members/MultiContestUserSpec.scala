package controllers
package account.members

import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.{PasswordUse, Round, RoundUser, User, UserContest, UserContestJdbc}
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import play.api.Application
import play.api.i18n.{Lang, MessagesImpl}
import play.api.mvc.{ControllerComponents, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc.scalikejdbcSQLInterpolationImplicitDef
import services.{PasswordHasher, SMTPOrWikiMail, UserService}
import testkit.Fixtures.adminContest
import testkit.{PasswordSignIns, ScopedAppDbSpec, TestData, Unique}
import ua.org.wikimedia.wlx.jury.ContestJury

import java.time.ZonedDateTime
import scala.concurrent.Future

/** One account per email, in several contests with a role in each. */
class MultiContestUserSpec extends ScopedAppDbSpec with IdiomaticMockito with ArgumentMatchersSugar {

  private def mailer = mock[SMTPOrWikiMail]

  /** The accounts whose email holds `email`'s local part, in any case or form: the example's own, as other
    * examples' accounts stay (testing practices §2.1a).
    */
  private def accountsLike(email: String): List[User] =
    // not followed by a digit: a longer unique counter is another example's
    User.findAllBy(sqls"LOWER(${User.u.email}) REGEXP ${s"\\Q${email.takeWhile(_ != '@').toLowerCase}\\E([^0-9]|$$)"}")

  private def userService(mail: SMTPOrWikiMail)(implicit app: Application) =
    new UserService(mail, app.configuration, passwords = PasswordUse.On, tx = PoolTxRunner,
      links = new RouteAccountLinks)

  private def controller(implicit app: Application) =
    new UserController(app.injector.instanceOf[ControllerComponents], userService(mailer),
      app.injector.instanceOf[BlockingExecutionContext], passwords = PasswordUse.On, tx = PoolTxRunner,
      hasher = PasswordHasher.default)

  private def messages(implicit app: Application) =
    MessagesImpl(Lang("en"), Helpers.stubMessagesApi(Map("en" -> Map("password.existing" -> "EXISTING"))))

  private def member(email: String, memberships: (Long, String)*): User = {
    val (firstContest, firstRole) = memberships.head
    val created = TestData.createAccount(
      // verified: an organizer's add joins it directly (an unverified one is invited, AccountInvitationSpec)
      User(email, email, None, Set(firstRole), Some("hash"), Some(firstContest),
        emailVerifiedAt = Some(ZonedDateTime.now))
    )
    memberships.tail.foreach { case (contest, role) => TestData.addMembership(created.getId, contest, role) }
    created
  }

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

  private def form(user: User, contestId: Long, role: String, password: Option[String] = None) =
    Seq(
      "id" -> user.getId.toString,
      "fullname" -> user.fullname,
      "email" -> user.email,
      "roles" -> role,
      "contest" -> contestId.toString
    ) ++ password.map("password" -> _)

  "createUser [A-07]" should {
    "add an existing email to another contest, keeping its account and password" in {
      testDbApp { implicit app =>
        val Seq(firstContest, secondContest) = newContests(2)
        val Seq(first, second) = Seq(firstContest, secondContest).map(_.getId)
        val alice = member(Unique.email("alice"), first -> "jury")
        val mail = mailer

        val added = userService(mail).createUser(
          alice, User("", s" ${alice.email.toUpperCase}", roles = Set("organizer")), Some(secondContest),
          sendInvitation = true
        )(messages)

        added.id === alice.id
        added.contestId === Some(second)
        accountsLike(alice.email).map(_.getId) === Seq(alice.getId)
        User.findById(alice.getId).flatMap(_.password) === Some("hash")
        UserContestJdbc.findByUser(alice.getId) ===
          Seq(UserContest(alice.getId, second, "organizer"), UserContest(alice.getId, first, "jury"))
        mail.sendMail(any[User], any[User], any[String], argThat((_: String).contains("EXISTING"))) wasCalled once
        ok
      }
    }

    "keep the role of an existing member and send nothing" in {
      testDbApp { implicit app =>
        val firstContest = newContest()
        val first = firstContest.getId
        val bob = member(Unique.email("bob"), first -> "admin")
        val mail = mailer

        userService(mail).createUser(bob, User("", bob.email, roles = Set("jury")), Some(firstContest))(messages)

        UserContestJdbc.findByUser(bob.getId) === Seq(UserContest(bob.getId, first, "admin"))
        mail.sendMail(any[User], any[User], any[String], any[String]) wasNever called
        ok
      }
    }
  }

  "saveUser [A-08]" should {
    "let a contest admin add an existing email to the contest" in {
      testDbApp { implicit app =>
        val Seq(first, second) = newContests(2).map(_.getId)
        val admin = member(Unique.email("admin"), second -> "admin")
        val carol = member(Unique.email("carol"), first -> "jury")

        val result = save(admin, second, "id" -> "0", "fullname" -> "Carol", "email" -> carol.email,
          "roles" -> "jury", "contest" -> second.toString)

        status(result) === SEE_OTHER
        accountsLike(carol.email).map(_.getId) === Seq(carol.getId)
        UserContestJdbc.findByUser(carol.getId).map(_.contestId) === Seq(second, first)
      }
    }

    "let a contest admin change the role, only in their contest, of a user shared with another" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, unusablePassword = true)
        val admin = ac.admin
        val Seq(first, second) = ac.contests.map(_.getId)
        val dave = member(Unique.email("dave"), first -> "jury", second -> "admin")

        status(save(admin, first, form(dave, first, "organizer"): _*)) === SEE_OTHER

        UserContestJdbc.findByUser(dave.getId) ===
          Seq(UserContest(dave.getId, second, "admin"), UserContest(dave.getId, first, "organizer"))
      }
    }

    "refuse with a 403 a contest admin setting the password of a user shared with another contest [S-09]" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, unusablePassword = true)
        val admin = ac.admin
        val Seq(first, second) = ac.contests.map(_.getId)
        val dave = member(Unique.email("dave"), first -> "jury", second -> "admin")

        // the shared link's rule: a tie outside the admin's contests (and an admin there)
        status(save(admin, first, form(dave, first, "jury", Some("taken-over")): _*)) === FORBIDDEN

        User.findById(dave.getId).flatMap(_.password) === Some("hash")
        UserContestJdbc.findByUser(dave.getId) ===
          Seq(UserContest(dave.getId, second, "admin"), UserContest(dave.getId, first, "jury"))
      }
    }

    "let a contest admin set the password of a user whose every contest is one they run [S-09]" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, alsoAdminOf = Seq(1), unusablePassword = true)
        val admin = ac.admin
        val Seq(first, second) = ac.contests.map(_.getId)
        val erin = member(Unique.email("erin"), first -> "jury", second -> "organizer")

        status(save(admin, first, form(erin, first, "jury", Some("new-password")): _*)) === SEE_OTHER

        PasswordSignIns.login(erin.email, "new-password", PasswordUse.On).flatMap(_.id) === erin.id
        UserContestJdbc.findByUser(erin.getId) ===
          Seq(UserContest(erin.getId, second, "organizer"), UserContest(erin.getId, first, "jury"))
      }
    }

    "not let a contest admin edit a user of another contest by naming their own contest in the form" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, unusablePassword = true)
        val admin = ac.admin
        val Seq(first, second) = ac.contests.map(_.getId)
        val frank = member(Unique.email("frank"), second -> "admin")

        status(save(admin, first, form(frank, first, "jury", Some("taken-over")): _*)) === NOT_FOUND
        User.findById(frank.getId).flatMap(_.password) === Some("hash")
        UserContestJdbc.findByUser(frank.getId) === Seq(UserContest(frank.getId, second, "admin"))
      }
    }
  }

  "switchContest [J-11]" should {
    "switch only to one of the user's contests" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val Seq(first, second, third) = newContests(3).map(_.getId)
        val gina = member(Unique.email("gina"), first -> "jury", second -> "organizer")
        def switch(to: Long) = call(
          controller.switchContest(to),
          FakeRequest(POST, s"/switch-contest/$to").withSession(Secured.UserName -> gina.email)
        )

        session(switch(first)).get(Secured.CurrentContestId) === Some(first.toString)
        val denied = call(
          controller.switchContest(third),
          FakeRequest(POST, s"/switch-contest/$third")
            .withHeaders("Accept-Language" -> "fr")
            .withSession(Secured.UserName -> gina.email)
        )
        status(denied) mustEqual FORBIDDEN
        val body = contentAsString(denied)
        body must contain("Accès refusé")
        body must contain(s"Vous êtes connecté avec le compte ${gina.email}.")
        body must beMatching("""(?s).*Référence : [0-9a-f]{8}, \d{4}-\d\d-\d\d \d\d:\d\d UTC.*""")
      }
    }

    "not switch to, nor log in to, a contest where the user has the no role" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val Seq(first, second) = newContests(2).map(_.getId)
        val hal = member(Unique.email("hal"), first -> "jury", second -> User.NO_ROLE)

        Secured.inCurrentContest(hal, None).contestId === Some(first)
        Secured.inCurrentContest(hal, Some(second.toString)).contestId === Some(first)
        status(call(
          controller.switchContest(second),
          FakeRequest(POST, s"/switch-contest/$second").withSession(Secured.UserName -> hal.email)
        )) mustEqual FORBIDDEN
      }
    }
  }

  "a link into another of the user's contests [J-11]" should {
    "open that contest and make it the session's current one" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val Seq(first, second) = newContests(2).map(_.getId)
        val ivan = member(Unique.email("ivan"), first -> "jury", second -> "admin")

        val result = call(
          controller.users(Some(second)),
          FakeRequest(GET, s"/admin/users?contestId=$second")
            .withSession(Secured.UserName -> ivan.email, Secured.CurrentContestId -> first.toString)
            .withCSRFToken
        )

        status(result) === OK
        session(result).get(Secured.CurrentContestId) === Some(second.toString)
      }
    }

    "open a round's gallery in the round's contest" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val Seq(first, second) = newContests(2).map(_.getId)
        val jane = member(Unique.email("jane"), first -> "jury", second -> "jury")
        val round = TestData.insertRound(Round(None, 1, contestId = second, active = true))
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, jane.getId, "jury", active = true)))

        val result = call(
          app.injector.instanceOf[GalleryController].list(jane.getId, 1, "all", round.getId),
          FakeRequest(GET, "/?rate=0").withSession(Secured.UserName -> jane.email,
            Secured.CurrentContestId -> first.toString)
        )

        status(result) === OK
        session(result).get(Secured.CurrentContestId) === Some(second.toString)
      }
    }

    "still be refused for a contest the user is not in" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val Seq(first, second, third) = newContests(3).map(_.getId)
        val kim = member(Unique.email("kim"), first -> "admin", second -> "jury")

        val result = call(
          controller.users(Some(third)),
          FakeRequest(GET, s"/admin/users?contestId=$third")
            .withSession(Secured.UserName -> kim.email, Secured.CurrentContestId -> first.toString)
        )

        status(result) mustEqual FORBIDDEN
        // the session cookie is not rewritten: the first contest stays current
        session(result).get(Secured.CurrentContestId) must beNone
      }
    }
  }

  "adding users [A-07]" should {
    "not let a contest admin create a root user" in {
      testDbApp { implicit app =>
        val ac = adminContest(unusablePassword = true)
        val (admin, first) = (ac.admin, ac.contest.getId)

        // refused before anything is written (N1: root only from root, RoleAssignmentSpec)
        val mallory = Unique.email("mallory")
        (status(save(admin, first, "id" -> "0", "fullname" -> "Mallory", "email" -> mallory,
          "roles" -> User.ROOT_ROLE, "contest" -> first.toString)) === BAD_REQUEST) and
          (User.findByEmail(mallory) === Nil) and
          (accountsLike(mallory) must beEmpty) and
          // nor did the admin's own account become root
          (User.findById(admin.getId).map(_.isRoot) === Some(false))
      }
    }

    "tell the admin who got a new account, who joined with theirs and who was in already" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2, unusablePassword = true)
        val admin = ac.admin
        val Seq(first, second) = ac.contests.map(_.getId)
        val newEmail = Unique.email("new")
        val old = member(Unique.email("old"), second -> "jury")
        val in = member(Unique.email("in"), first -> "jury")

        val result = call(
          controller.importUsers(Some(first)),
          FakeRequest(POST, s"/admin/importusers?contestId=$first")
            .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> first.toString)
            .withFormUrlEncodedBody("userstoimport" ->
              s"New One <$newEmail>\nOld One <${old.email}>\nIn One <${in.email}>")
            .withCSRFToken
        )

        status(result) === SEE_OTHER
        flash(result).get("users-added") must beSome(
          // the new account's invitation not mailed: "Send an invitation email" unticked (2026-11-12)
          "New accounts: 1. Existing accounts added to the contest: 1. Already in the contest: 1. " +
            "Invitations not emailed, as chosen: 1. Send them with the envelope button, or create a link to share.")
      }
    }
  }

  "editing users [A-08]" should {
    "deny a juror another user's edit page without naming the page's own user as a role" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val first = newContest().getId
        val juror = member(Unique.email("juror"), first -> "jury")
        val other = member(Unique.email("other"), first -> "jury")

        val page = call(
          controller.editUser(other.getId, Some(first)),
          FakeRequest(GET, s"/users/edit/${other.getId}?contestId=$first").withSession(Secured.UserName -> juror.email)
        )

        status(page) mustEqual FORBIDDEN
        val html = contentAsString(page)
        html must contain("This page is for: Admin, Root.")
        html must not(contain("USER_ID_"))
      }
    }

    "let root edit the role in the contest the edit link names" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val Seq(first, second) = newContests(2).map(_.getId)
        val root =
          TestData.createAccount(User("Root", Unique.email("root"), roles = Set(User.ROOT_ROLE), password = Some("hash")))
        val leo = member(Unique.email("leo"), first -> "jury", second -> "organizer")

        val page = call(
          controller.editUser(leo.getId, Some(first)),
          FakeRequest(GET, s"/users/edit/${leo.getId}?contestId=$first").withSession(Secured.UserName -> root.email)
            .withCSRFToken
        )
        contentAsString(page) must contain(s"""name="contest" id="contest" value='$first'""")

        status(save(root, first, form(leo, first, "admin"): _*)) === SEE_OTHER
        UserContestJdbc.findByUser(leo.getId) ===
          Seq(UserContest(leo.getId, second, "organizer"), UserContest(leo.getId, first, "admin"))
      }
    }

    "not let a contest admin change a root user's role in the contest" in {
      testDbApp { implicit app =>
        val ac = adminContest(unusablePassword = true)
        val (admin, first) = (ac.admin, ac.contest.getId)
        val root =
          TestData.createAccount(User("Root", Unique.email("root"), roles = Set(User.ROOT_ROLE), password = Some("hash")))
        TestData.addMembership(root.getId, first, "jury")

        // an admin's role list has no root, so the browser sends its first option
        status(save(admin, first, form(root, first, User.NO_ROLE): _*)) === SEE_OTHER

        UserContestJdbc.findByUser(root.getId) === Seq(UserContest(root.getId, first, "jury"))
        User.findById(root.getId).map(_.isRoot) === Some(true)
      }
    }

    "refuse with a 403 a contest admin setting the password of an account with a past in another contest [S-09]" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, unusablePassword = true)
        val admin = ac.admin
        val Seq(first, second) = ac.contests.map(_.getId)
        // assigned to a round of the second contest, but no longer a member of it
        val mia = member(Unique.email("mia"), second -> "jury")
        val round = TestData.insertRound(Round(None, 1, contestId = second))
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, mia.getId, "jury", active = true)))
        TestData.removeMembership(mia.getId, second)

        status(save(admin, first, "id" -> "0", "fullname" -> "Mia", "email" -> mia.email,
          "roles" -> "jury", "contest" -> first.toString)) === SEE_OTHER
        // the shared link's rule: a contest worked in counts as a tie (share_link_other_contest)
        status(save(admin, first, form(mia, first, "jury", Some("taken-over")): _*)) === FORBIDDEN

        User.findById(mia.getId).flatMap(_.password) === Some("hash")
      }
    }

    "let a contest admin change the role of a member added by wiki account only, and set it to no" in {
      testDbApp { implicit app =>
        val ac = adminContest(unusablePassword = true)
        val (admin, first) = (ac.admin, ac.contest.getId)
        val wiki = Unique.wikiName("BoardMember")
        val board = TestData.createAccount(User("Board", "", None, Set("board"), Some("hash"), Some(first),
          wikiAccount = Some(wiki)))
        val fields = form(board, first, "staff") :+ ("wikiAccount" -> wiki)

        status(save(admin, first, fields: _*)) === SEE_OTHER
        UserContestJdbc.findByUser(board.getId) === Seq(UserContest(board.getId, first, "staff"))

        status(save(admin, first, form(board, first, "no") :+ ("wikiAccount" -> wiki): _*)) === SEE_OTHER
        UserContestJdbc.findByUser(board.getId).map(_.role) === Seq("no")
        User.findById(board.getId).map(u => (u.email, u.wikiAccount)) === Some(("", Some(wiki)))
      }
    }

    "still refuse an invalid email, and a user with neither an email nor a wiki account" in {
      testDbApp { implicit app =>
        val ac = adminContest(unusablePassword = true)
        val (admin, first) = (ac.admin, ac.contest.getId)
        val erin = member(Unique.email("erin"), first -> "jury")

        status(save(admin, first, form(erin.copy(email = "not-an-email"), first, "jury"): _*)) === BAD_REQUEST
        status(save(admin, first, form(erin.copy(email = ""), first, "jury"): _*)) === BAD_REQUEST
        status(save(admin, first, "id" -> "0", "fullname" -> "Nobody", "email" -> "",
          "roles" -> "jury", "contest" -> first.toString)) === BAD_REQUEST

        User.findById(erin.getId).map(_.email) === Some(erin.email)
        User.findByContest(first).map(_.fullname).toSet === Set(admin.email, erin.email)
      }
    }
  }
}
