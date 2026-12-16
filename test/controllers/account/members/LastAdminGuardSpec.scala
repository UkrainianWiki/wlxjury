package controllers
package account.members

import db.scalikejdbc._
import org.apache.pekko.stream.Materializer
import org.intracer.wmua.ContestJury
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.{AccountTokenService, LastAdminGuard}
import services.series.{ContestSeries, SeriesAdmins}
import testkit.{AccountTestSupport, AppDbSpec, RecordingMail}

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
class LastAdminGuardSpec extends AppDbSpec with AccountTestSupport {

  private implicit val autoSession: DBSession = AutoSession

  private val Refusal = "This is the contest’s only admin, so the role stays Admin."

  private def save(by: User, sessionContest: Long, fields: Seq[(String, String)], mail: RecordingMail = new RecordingMail,
      signedIn: Boolean = true)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    val request = FakeRequest(POST, "/users/save")
    val withSession =
      if (signedIn) request.withSession(Secured.UserName -> by.email, Secured.CurrentContestId -> sessionContest.toString)
      else request
    call(userController(mail).saveUser(), withSession.withFormUrlEncodedBody(fields: _*).withCSRFToken)
  }

  /** Edit user's form of `u` in the contest with the role. */
  private def form(u: User, contestId: Long, role: String, extra: (String, String)*): Seq[(String, String)] =
    Seq("id" -> u.getId.toString, "fullname" -> u.fullname, "email" -> u.email, "emailWas" -> u.email, "roles" -> role,
      "contest" -> contestId.toString, "lang" -> "en") ++ extra

  private def admin(email: String, contestId: Long = 10, verified: Boolean = true): User =
    account(email, Some(contestId), User.ADMIN_ROLE, verified = verified)

  private def rootAccount: User = account("root@example.com", None, User.ROOT_ROLE, verified = true, root = true)

  private def role(u: User, contestId: Long = 10): Option[String] = UserContestJdbc.find(u.getId, contestId).map(_.role)

  private def invitations(u: User): Long =
    sql"SELECT COUNT(*) FROM account_token WHERE user_id = ${u.getId} AND purpose = ${AccountTokenJdbc.Invitation}"
      .map(_.long(1)).single().getOrElse(0L)

  "Edit user's role change of the contest's last admin [D2]" should {

    "be refused when the last admin demotes themselves, to No role or another role, changing nothing" in {
      testDbApp { implicit app =>
        createContests(10)
        val a = admin("a@example.com")
        val outcomes = Seq("no", "jury", "organizer", "board").map { r =>
          val result = save(a, 10, form(a, 10, r))
          (r, status(result), contentAsString(result).contains(Refusal))
        }
        (outcomes === Seq("no", "jury", "organizer", "board").map(r => (r, BAD_REQUEST, true))) and
          (role(a) === Some(User.ADMIN_ROLE))
      }
    }

    "be refused for a role that would wait for an invitation, creating none" in {
      testDbApp { implicit app =>
        createContests(10)
        // a password and an unverified email: an access role goes through an invitation (O2)
        val a = admin("a@example.com", verified = false)
        val result = save(a, 10, form(a, 10, "jury", "sendInvitation" -> "true"))
        (status(result) === BAD_REQUEST) and (contentAsString(result) must contain(Refusal)) and
          (role(a) === Some(User.ADMIN_ROLE)) and (invitations(a) === 0L)
      }
    }

    "let an admin demote another admin, or themselves, while another admin remains; then refuse the last one" in {
      testDbApp { implicit app =>
        createContests(10)
        val (a, b, c) = (admin("a@example.com"), admin("b@example.com"), admin("c@example.com"))
        val other = status(save(a, 10, form(b, 10, "jury")))
        val self = status(save(c, 10, form(c, 10, "no")))
        val last = save(a, 10, form(a, 10, "organizer"))
        (other === SEE_OTHER) and (self === SEE_OTHER) and (status(last) === BAD_REQUEST) and
          (contentAsString(last) must contain(Refusal)) and
          ((role(a), role(b), role(c)) === ((Some("admin"), Some("jury"), Some("no"))))
      }
    }

    "count only this contest's admins: an admin of another contest leaves this one's last admin the last" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val a = admin("a@example.com")
        admin("elsewhere@example.com", contestId = 20)
        val result = save(a, 10, form(a, 10, "no"))
        (status(result) === BAD_REQUEST) and (role(a) === Some(User.ADMIN_ROLE))
      }
    }

    "let root demote the last admin" in {
      testDbApp { implicit app =>
        createContests(10)
        val a = admin("a@example.com")
        val r = rootAccount
        (status(save(r, 10, form(a, 10, "no"))) === SEE_OTHER) and (role(a) === Some(User.NO_ROLE))
      }
    }

    "of two admins demoting each other at once, refuse the second: it waits for the first's lock, then sees one admin" in {
      testDbApp { implicit app =>
        createContests(10)
        val (a, b) = (admin("a@example.com"), admin("b@example.com"))
        val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
        // a's demotion of b as Edit user's save runs it (the account's row, the guard, the role), held before its commit
        val first = Future {
          DB.localTx { s =>
            User.lockRow(b.getId)(s)
            val refused = LastAdminGuard.refuses(a, b.getId, 10, "jury")(s)
            if (!refused) UserContestJdbc.updateRole(b.getId, 10, "jury")(s)
            held.countDown()
            release.await(60, TimeUnit.SECONDS)
            refused
          }
        }
        held.await(30, TimeUnit.SECONDS)
        // b's demotion of a, through the controller, meanwhile: b is still an admin as committed
        val second = save(b, 10, form(a, 10, "jury"))
        val waited = LockWaits.lockWait(second)
        release.countDown()
        val firstRefused = Await.result(first, 30.seconds)
        (waited === "LOCK WAIT") and (firstRefused must beFalse) and (status(second) === BAD_REQUEST) and
          (contentAsString(second) must contain(Refusal)) and
          ((role(a), role(b)) === ((Some("admin"), Some("jury"))))
      }
    }
  }

  "a live series grant" should {

    /** A series with contest 10 in it (its year 2010), and `holder` granted Admin there by root from `fromYear`. */
    def series(r: User, holder: User, fromYear: Option[Int]): Unit = {
      val s = ContestSeries.createSeriesTx(s"Series ${System.nanoTime()}", None, None, None, r.getId)
        .toOption.get
      ContestSeries.setSeries(10, Some(s), r.getId, None) must beRight
      SeriesAdmins.grant(r, s, holder.getId, fromYear, None, thisYear = 2010) must beRight
    }

    "count as an admin of the contests it gives Admin in: the last Admin membership may be demoted" in {
      testDbApp { implicit app =>
        val contest: ContestJury = createContests(10).head
        val a = admin("a@example.com")
        val holder = account("holder@example.com", contest.id, "organizer", verified = true)
        series(rootAccount, holder, Some(contest.year))
        (status(save(a, 10, form(a, 10, "no"))) === SEE_OTHER) and (role(a) === Some(User.NO_ROLE))
      }
    }

    "not count where it doesn't give Admin (a later start year), nor revoked, nor waiting for root's confirmation" in {
      testDbApp { implicit app =>
        val contest: ContestJury = createContests(10).head
        val a = admin("a@example.com")
        val holder = account("holder@example.com", contest.id, "organizer", verified = true)
        series(rootAccount, holder, Some(contest.year))
        def refusedWith(change: SQLSyntax) = {
          DB.autoCommit(s => sql"UPDATE series_admin SET $change".update()(s))
          val outcome = (status(save(a, 10, form(a, 10, "no"))), role(a))
          DB.autoCommit(s => sql"""UPDATE series_admin SET admin_from_year = ${contest.year}, revoked_at = NULL,
                                   confirm_needed_at = NULL""".update()(s))
          outcome
        }
        (refusedWith(sqls"admin_from_year = ${contest.year + 1}") === ((BAD_REQUEST, Some("admin")))) and
          (refusedWith(sqls"revoked_at = NOW(3)") === ((BAD_REQUEST, Some("admin")))) and
          (refusedWith(sqls"confirm_needed_at = NOW(3)") === ((BAD_REQUEST, Some("admin")))) and
          // the grant as given again: it counts
          (status(save(a, 10, form(a, 10, "no"))) === SEE_OTHER)
      }
    }

    "let the series admin (an Admin by the grant, no Admin membership) demote the last Admin membership" in {
      testDbApp { implicit app =>
        val contest: ContestJury = createContests(10).head
        val a = admin("a@example.com")
        val holder = account("holder@example.com", contest.id, "organizer", verified = true)
        series(rootAccount, holder, Some(contest.year))
        (status(save(holder, 10, form(a, 10, "no"))) === SEE_OTHER) and (role(a) === Some(User.NO_ROLE))
      }
    }
  }

  "an invitation's role" should {

    /** A pending invitation of `u` into contest 10 with the role, sent by `by`: its token. */
    def invitation(u: User, role: String, by: User, contestId: Long = 10): String =
      AccountTokenService.create(u.getId, AccountTokenJdbc.Invitation, u.email, Some(contestId), Some(role), by.id)._2

    def accept(token: String)(implicit app: Application): Result = {
      implicit val mat: Materializer = app.materializer
      Await.result(call(loginController(new RecordingMail).acceptInvitation(),
        FakeRequest(POST, "/invitation").withFormUrlEncodedBody("token" -> token, "password" -> "a new secret 1",
          "repeat.password" -> "a new secret 1").withCSRFToken), 30.seconds)
    }

    def dropped(log: Seq[String], u: User, contestId: Long = 10): Boolean =
      log.exists(l => l.startsWith("invitation_role_dropped reason=last_admin") && l.contains(s"accountId=${u.getId}") &&
        l.contains(s"contestId=$contestId"))

    "not demote the contest's last admin when accepted (an invitation a fellow admin, or they, sent): dropped, logged" in {
      testDbApp { implicit app =>
        createContests(10)
        // a password and an unverified email; its own invitation, made while another admin remained
        val b = admin("b@example.com", verified = false)
        val token = invitation(b, "jury", b)
        val (accepted, log) = accountLog(accept(token))
        (accepted.header.status must beLessThan(400)) and (role(b) === Some(User.ADMIN_ROLE)) and (dropped(log, b) must beTrue)
      }
    }

    "demote the last admin when root sent it (root as stored now)" in {
      testDbApp { implicit app =>
        createContests(10)
        val b = admin("b@example.com", verified = false)
        val token = invitation(b, "jury", rootAccount)
        val (accepted, log) = accountLog(accept(token))
        (accepted.header.status must beLessThan(400)) and (role(b) === Some(User.JURY_ROLE)) and (dropped(log, b) must beFalse)
      }
    }

    "apply root's invitations into several contests in one acceptance (their Admin rows locked first, in order)" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val b = admin("b@example.com", verified = false)
        UserContestJdbc.createMembership(b.getId, 20, User.ADMIN_ROLE)
        val r = rootAccount
        // the later contest's first: the writes go in the invitations' order, the locks in contest order
        val token = invitation(b, "organizer", r, 20)
        invitation(b, "jury", r)
        val (accepted, log) = accountLog(accept(token))
        (accepted.header.status must beLessThan(400)) and (role(b, 10) === Some("jury")) and
          (role(b, 20) === Some("organizer")) and (dropped(log, b, 10) must beFalse) and (dropped(log, b, 20) must beFalse)
      }
    }

    "drop it in each contest where they are the last admin, in one acceptance" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val b = admin("b@example.com", verified = false)
        UserContestJdbc.createMembership(b.getId, 20, User.ADMIN_ROLE)
        val token = invitation(b, "jury", b, 20)
        invitation(b, "organizer", b)
        val (accepted, log) = accountLog(accept(token))
        (accepted.header.status must beLessThan(400)) and (role(b, 10) === Some("admin")) and (role(b, 20) === Some("admin")) and
          (dropped(log, b, 10) must beTrue) and (dropped(log, b, 20) must beTrue)
      }
    }

    "not demote the last admin through a Google or Wikimedia acceptance (acceptByProvider)" in {
      testDbApp { implicit app =>
        createContests(10)
        // no password: the provider's verified address accepts the link
        val b = account("b@example.com", Some(10), User.ADMIN_ROLE, password = None)
        invitation(b, "jury", b)
        val (accepted, log) = accountLog(AccountTokenService.acceptByProvider[String](b.getId, b.email)((_, _) => Right(())))
        (accepted must beRight) and (role(b) === Some(User.ADMIN_ROLE)) and (dropped(log, b) must beTrue)
      }
    }

    "not demote the last admin when root sets their password with the invitation pending (setPasswordByAdmin)" in {
      testDbApp { implicit app =>
        createContests(10)
        val b = admin("b@example.com", verified = false)
        invitation(b, "jury", b)
        val (set, log) = accountLog(AccountTokenService.setPasswordByAdmin(rootAccount, b.getId, Some(10),
          hash("a new secret 1"), wikimediaSignIn = false))
        (set must beRight) and (role(b) === Some(User.ADMIN_ROLE)) and (dropped(log, b) must beTrue)
      }
    }
  }

  "a role change by who may not change roles" should {

    "change nothing: another contest's admin, an organizer, a juror, an inactive membership, signed out" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val a = admin("a@example.com")
        val otherAdmin = admin("other@example.com", contestId = 20)
        val organizer = account("org@example.com", Some(10), "organizer", verified = true)
        val juror = account("juror@example.com", Some(10), "jury", verified = true)
        val inactive = account("inactive@example.com", Some(10), "no", verified = true)
        val outcomes = Seq(
          "another contest's admin" -> status(save(otherAdmin, 20, form(a, 10, "no"))),
          "an organizer" -> status(save(organizer, 10, form(a, 10, "no"))),
          "a juror" -> status(save(juror, 10, form(a, 10, "no"))),
          "an inactive membership" -> status(save(inactive, 10, form(a, 10, "no"))),
          "signed out" -> status(save(a, 10, form(a, 10, "no"), signedIn = false)))
        // an inactive membership is denied; the others' saves change no role (Edit user writes one only for an admin
        // of the account's contest, or root) and go back; signed out, to the sign-in page
        (outcomes === Seq("another contest's admin" -> SEE_OTHER, "an organizer" -> SEE_OTHER, "a juror" -> SEE_OTHER,
          "an inactive membership" -> FORBIDDEN, "signed out" -> SEE_OTHER)) and (role(a) === Some(User.ADMIN_ROLE))
      }
    }
  }
}
