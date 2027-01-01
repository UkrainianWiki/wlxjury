package controllers
package account.members.roles

import LastAdminGuardFixture.{admin, dropped, invitation, role}
import db.scalikejdbc._
import org.apache.pekko.stream.Materializer
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.LastAdminGuard
import services.series.{ContestSeries, SeriesAdmins}
import testkit.Fixtures.verifiedRoot
import testkit.LogCapture
import testkit.{AccountTestSupport, AppDbSpec, RecordingMail, SerialGroup, Unique}
import ua.org.wikimedia.wlx.jury.ContestJury

import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/** The last-admin guard (docs/plans/2026-12-10-remove-contest-member.md, D2; its PR 1): nobody but root changes the
  * role of a contest's last admin to anything else, "No role" included, on Edit user (a role written at once or one
  * that waits for an invitation) or by an invitation's acceptance. An admin demotes themselves or another admin while
  * another one remains; a live series grant that gives Admin there counts as one. Two admins demoting each other at
  * once: the second waits for the first's lock and is refused. Who may not change roles at all (another contest's
  * admin, an organizer, a juror, an inactive membership, signed out) changes nothing.
  */
class LastAdminGuardSpec extends AppDbSpec with AccountTestSupport with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  private val Refusal = "This is the contest’s only admin, so the role stays Admin."

  private def save(by: User, sessionContest: Long, fields: Seq[(String, String)],
      mail: RecordingMail = new RecordingMail,
      signedIn: Boolean = true)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    val request = FakeRequest(POST, "/users/save")
    val withSession =
      if (signedIn)
        request.withSession(Secured.UserName -> by.email, Secured.CurrentContestId -> sessionContest.toString)
      else request
    call(userController(mail).saveUser(), withSession.withFormUrlEncodedBody(fields: _*).withCSRFToken)
  }

  /** Edit user's form of `u` in the contest with the role. */
  private def form(u: User, contestId: Long, role: String, extra: (String, String)*): Seq[(String, String)] =
    Seq("id" -> u.getId.toString, "fullname" -> u.fullname, "email" -> u.email, "emailWas" -> u.email, "roles" -> role,
      "contest" -> contestId.toString, "lang" -> "en") ++ extra

  private def invitations(u: User): Long =
    sql"SELECT COUNT(*) FROM account_token WHERE user_id = ${u.getId} AND purpose = ${AccountTokenJdbc.Invitation}"
      .map(_.long(1)).single().getOrElse(0L)

  "Edit user's role change of the contest's last admin [D2]" should {

    "be refused when the last admin demotes themselves, to No role or another role, changing nothing" in {
      testDbApp { implicit app =>
        val c = newContest()
        val a = admin(Unique.email("a"), c.getId)
        val outcomes = Seq("no", "jury", "organizer", "board").map { r =>
          val result = save(a, c.getId, form(a, c.getId, r))
          (r, status(result), contentAsString(result).contains(Refusal))
        }
        (outcomes === Seq("no", "jury", "organizer", "board").map(r => (r, BAD_REQUEST, true))) and
          (role(a, c.getId) === Some(User.ADMIN_ROLE))
      }
    }

    "be refused for an admin with an unverified email too, creating no invitation" in {
      testDbApp { implicit app =>
        val c = newContest()
        // a password and an unverified email: another access role is given at once, as any member's
        val a = admin(Unique.email("a"), c.getId, verified = false)
        val result = save(a, c.getId, form(a, c.getId, "jury", "sendInvitation" -> "true"))
        (status(result) === BAD_REQUEST) and (contentAsString(result) must contain(Refusal)) and
          (role(a, c.getId) === Some(User.ADMIN_ROLE)) and (invitations(a) === 0L)
      }
    }

    "let an admin demote another admin, or themselves, while another admin remains; then refuse the last one" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val id = contest.getId
        val (a, b, c) = (admin(Unique.email("a"), id), admin(Unique.email("b"), id), admin(Unique.email("c"), id))
        val other = status(save(a, id, form(b, id, "jury")))
        val self = status(save(c, id, form(c, id, "no")))
        val last = save(a, id, form(a, id, "organizer"))
        (other === SEE_OTHER) and (self === SEE_OTHER) and (status(last) === BAD_REQUEST) and
          (contentAsString(last) must contain(Refusal)) and
          ((role(a, id), role(b, id), role(c, id)) === ((Some("admin"), Some("jury"), Some("no"))))
      }
    }

    "count only this contest's admins: an admin of another contest leaves this one's last admin the last" in {
      testDbApp { implicit app =>
        val Seq(c, other) = newContests(2)
        val a = admin(Unique.email("a"), c.getId)
        admin(Unique.email("elsewhere"), other.getId)
        val result = save(a, c.getId, form(a, c.getId, "no"))
        (status(result) === BAD_REQUEST) and (role(a, c.getId) === Some(User.ADMIN_ROLE))
      }
    }

    "let root demote the last admin" in {
      testDbApp { implicit app =>
        val c = newContest()
        val a = admin(Unique.email("a"), c.getId)
        val r = verifiedRoot()
        (status(save(r, c.getId, form(a, c.getId, "no"))) === SEE_OTHER) and (role(a, c.getId) === Some(User.NO_ROLE))
      }
    }

    "of two admins demoting each other at once, refuse the second: it waits for the first's lock, then sees one admin" in {
      testDbApp { implicit app =>
        val c = newContest()
        val (a, b) = (admin(Unique.email("a"), c.getId), admin(Unique.email("b"), c.getId))
        val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
        // a's demotion of b as Edit user's save runs it (the account's row, the guard, the role), held before its commit
        val first = Future {
          DB.localTx { s =>
            User.lockRow(b.getId)(s)
            val refused = LastAdminGuard.refuses(a, b.getId, c.getId, "jury")(s)
            if (!refused) UserContestJdbc.updateRole(b.getId, c.getId, "jury")(s)
            held.countDown()
            release.await(60, TimeUnit.SECONDS)
            refused
          }
        }
        held.await(30, TimeUnit.SECONDS)
        // b's demotion of a, through the controller, meanwhile: b is still an admin as committed
        val second = save(b, c.getId, form(a, c.getId, "jury"))
        val waited = LockWaits.lockWait(second)
        release.countDown()
        val firstRefused = Await.result(first, 30.seconds)
        (waited === "LOCK WAIT") and (firstRefused must beFalse) and (status(second) === BAD_REQUEST) and
          (contentAsString(second) must contain(Refusal)) and
          ((role(a, c.getId), role(b, c.getId)) === ((Some("admin"), Some("jury"))))
      }
    }
  }

  "a live series grant" should {

    /** A series with the contest in it, and `holder` granted Admin there by root from `fromYear`. */
    def series(contest: ContestJury, r: User, holder: User, fromYear: Option[Int]): Unit = {
      val s = ContestSeries.createSeriesTx(Unique.name("Series"), None, None, None, r.getId)
        .toOption.get
      ContestSeries.setSeries(contest.getId, Some(s), r.getId, None) must beRight
      SeriesAdmins.grant(r, s, holder.getId, fromYear, None, thisYear = contest.year) must beRight
    }

    "count as an admin of the contests it gives Admin in: the last Admin membership may be demoted" in {
      testDbApp { implicit app =>
        val c = newContest()
        val a = admin(Unique.email("a"), c.getId)
        val holder = account(Unique.email("holder"), c.id, "organizer", verified = true)
        series(c, verifiedRoot(), holder, Some(c.year))
        (status(save(a, c.getId, form(a, c.getId, "no"))) === SEE_OTHER) and (role(a, c.getId) === Some(User.NO_ROLE))
      }
    }

    "not count where it doesn't give Admin (a later start year), nor revoked, nor waiting for root's confirmation" in {
      testDbApp { implicit app =>
        val c = newContest()
        val a = admin(Unique.email("a"), c.getId)
        val holder = account(Unique.email("holder"), c.id, "organizer", verified = true)
        series(c, verifiedRoot(), holder, Some(c.year))
        def refusedWith(change: SQLSyntax) = {
          sql"UPDATE series_admin SET $change WHERE user_id = ${holder.getId}".update()
          val outcome = (status(save(a, c.getId, form(a, c.getId, "no"))), role(a, c.getId))
          sql"""UPDATE series_admin SET admin_from_year = ${c.year}, revoked_at = NULL,
                confirm_needed_at = NULL WHERE user_id = ${holder.getId}""".update()
          outcome
        }
        (refusedWith(sqls"admin_from_year = ${c.year + 1}") === ((BAD_REQUEST, Some("admin")))) and
          (refusedWith(sqls"revoked_at = NOW(3)") === ((BAD_REQUEST, Some("admin")))) and
          (refusedWith(sqls"confirm_needed_at = NOW(3)") === ((BAD_REQUEST, Some("admin")))) and
          // the grant as given again: it counts
          (status(save(a, c.getId, form(a, c.getId, "no"))) === SEE_OTHER)
      }
    }

    "let the series admin (an Admin by the grant, no Admin membership) demote the last Admin membership" in {
      testDbApp { implicit app =>
        val c = newContest()
        val a = admin(Unique.email("a"), c.getId)
        val holder = account(Unique.email("holder"), c.id, "organizer", verified = true)
        series(c, verifiedRoot(), holder, Some(c.year))
        (status(save(holder, c.getId, form(a, c.getId, "no"))) === SEE_OTHER) and (role(a, c.getId) === Some(
          User.NO_ROLE))
      }
    }
  }

  "an invitation's role" should {

    def accept(token: String)(implicit app: Application): Result = {
      implicit val mat: Materializer = app.materializer
      Await.result(
        call(loginController(new RecordingMail).acceptInvitation(),
          FakeRequest(POST, "/invitation").withFormUrlEncodedBody("token" -> token, "password" -> "a new secret 1",
            "repeat.password" -> "a new secret 1").withCSRFToken),
        30.seconds)
    }

    "not demote the contest's last admin when accepted (an invitation a fellow admin, or they, sent): dropped, logged" in {
      testDbApp { implicit app =>
        val c = newContest()
        // a password and an unverified email; its own invitation, made while another admin remained
        val b = admin(Unique.email("b"), c.getId, verified = false)
        val token = invitation(b, "jury", b, c.getId)
        val (accepted, log) = accountLog(LogCapture.everyThread)(accept(token))
        (accepted.header.status must beLessThan(400)) and (role(b, c.getId) === Some(User.ADMIN_ROLE)) and
          (dropped(log, b, c.getId) must beTrue)
      }
    }

    "demote the last admin when root sent it (root as stored now)" in {
      testDbApp { implicit app =>
        val c = newContest()
        val b = admin(Unique.email("b"), c.getId, verified = false)
        val token = invitation(b, "jury", verifiedRoot(), c.getId)
        val (accepted, log) = accountLog(LogCapture.everyThread)(accept(token))
        (accepted.header.status must beLessThan(400)) and (role(b, c.getId) === Some(User.JURY_ROLE)) and
          (dropped(log, b, c.getId) must beFalse)
      }
    }

    "apply root's invitations into several contests in one acceptance (their Admin rows locked first, in order)" in {
      testDbApp { implicit app =>
        val Seq(c, other) = newContests(2)
        val b = admin(Unique.email("b"), c.getId, verified = false)
        UserContestJdbc.createMembership(b.getId, other.getId, User.ADMIN_ROLE)
        val r = verifiedRoot()
        // the later contest's first: the writes go in the invitations' order, the locks in contest order
        val token = invitation(b, "organizer", r, other.getId)
        invitation(b, "jury", r, c.getId)
        val (accepted, log) = accountLog(LogCapture.everyThread)(accept(token))
        (accepted.header.status must beLessThan(400)) and (role(b, c.getId) === Some("jury")) and
          (role(b, other.getId) === Some("organizer")) and (dropped(log, b, c.getId) must beFalse) and
          (dropped(log, b, other.getId) must beFalse)
      }
    }

    "drop it in each contest where they are the last admin, in one acceptance" in {
      testDbApp { implicit app =>
        val Seq(c, other) = newContests(2)
        val b = admin(Unique.email("b"), c.getId, verified = false)
        UserContestJdbc.createMembership(b.getId, other.getId, User.ADMIN_ROLE)
        val token = invitation(b, "jury", b, other.getId)
        invitation(b, "organizer", b, c.getId)
        val (accepted, log) = accountLog(LogCapture.everyThread)(accept(token))
        (accepted.header.status must beLessThan(400)) and (role(b, c.getId) === Some("admin")) and
          (role(b, other.getId) === Some("admin")) and
          (dropped(log, b, c.getId) must beTrue) and (dropped(log, b, other.getId) must beTrue)
      }
    }
  }

  "a role change by who may not change roles" should {

    "change nothing: another contest's admin, an organizer, a juror, an inactive membership, signed out" in {
      testDbApp { implicit app =>
        val Seq(c, other) = newContests(2)
        val a = admin(Unique.email("a"), c.getId)
        val otherAdmin = admin(Unique.email("other"), other.getId)
        val organizer = account(Unique.email("org"), c.id, "organizer", verified = true)
        val juror = account(Unique.email("juror"), c.id, "jury", verified = true)
        val inactive = account(Unique.email("inactive"), c.id, "no", verified = true)
        val outcomes = Seq(
          "another contest's admin" -> status(save(otherAdmin, other.getId, form(a, c.getId, "no"))),
          "an organizer" -> status(save(organizer, c.getId, form(a, c.getId, "no"))),
          "a juror" -> status(save(juror, c.getId, form(a, c.getId, "no"))),
          "an inactive membership" -> status(save(inactive, c.getId, form(a, c.getId, "no"))),
          "signed out" -> status(save(a, c.getId, form(a, c.getId, "no"), signedIn = false)))
        // only an admin of the page's contest, or root, saves another's account; signed out, to the sign-in page
        (outcomes === Seq("another contest's admin" -> FORBIDDEN, "an organizer" -> FORBIDDEN, "a juror" -> FORBIDDEN,
          "an inactive membership" -> FORBIDDEN, "signed out" -> SEE_OTHER)) and (role(a, c.getId) === Some(
          User.ADMIN_ROLE))
      }
    }
  }
}
