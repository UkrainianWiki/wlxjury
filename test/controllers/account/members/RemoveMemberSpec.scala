package controllers
package account.members

import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import db.scalikejdbc._
import org.apache.pekko.stream.Materializer
import org.intracer.wmua.{CommentJdbc, ContestJury, Image, Vote}
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.MembershipRemoval._
import services.series.{ContestSeries, SeriesAdmins}
import services.{AccountNotices, MembershipRemoval, TestRoundServices}
import testkit.{AccountTestSupport, AppDbSpec, RecordingMail}

import java.util.concurrent.CountDownLatch
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/** Removing a person from a contest (docs/plans/2026-12-10-remove-contest-member.md, step 2; D1-D8): who may remove
  * whom (root, an admin of the contest, a series admin by its reach; never another contest's admin, an organizer, a
  * juror, an inactive membership or anyone signed out), the refusals (a root user or series admin but by root, the
  * last admin but by root, a member with rounds, votes or comments, an account in a join, a round job, a pending
  * invitee), what a removal does (the membership, the contest's links, the change log, the owner's notice, the log
  * line, a lone placeholder retired), the CSRF token, a GET that changes nothing, and the races with a round creation.
  */
class RemoveMemberSpec extends AppDbSpec with AccountTestSupport {

  private implicit val autoSession: DBSession = AutoSession

  private def admin(email: String, contestId: Long = 10): User =
    account(email, Some(contestId), User.ADMIN_ROLE, verified = true)

  private def member(email: String, role: String = "jury", contestId: Long = 10): User =
    account(email, Some(contestId), role, verified = true)

  private def rootAccount: User = account("root@example.com", None, User.ROOT_ROLE, verified = true, root = true)

  private def role(u: User, contestId: Long = 10): Option[String] = UserContestJdbc.find(u.getId, contestId).map(_.role)

  private def request(method: String, by: User, sessionContest: Long, id: Long, contestId: Long,
      signedIn: Boolean = true) = {
    val r = FakeRequest(method, s"/users/$id/remove?contestId=$contestId")
    if (signedIn) r.withSession(Secured.UserName -> by.email, Secured.CurrentContestId -> sessionContest.toString) else r
  }

  private def post(by: User, id: Long, contestId: Long = 10, sessionContest: Long = 10, signedIn: Boolean = true)(
      implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(new RecordingMail).removeFromContest(id, contestId),
      request(POST, by, sessionContest, id, contestId, signedIn).withFormUrlEncodedBody().withCSRFToken)
  }

  private def page(by: User, id: Long, contestId: Long = 10, sessionContest: Long = 10, signedIn: Boolean = true)(
      implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(new RecordingMail).removeFromContestPage(id, contestId),
      request(GET, by, sessionContest, id, contestId, signedIn).withCSRFToken)
  }

  private def reason(result: Future[Result]): String =
    Option(Jsoup.parse(contentAsString(result)).selectFirst("#member-remove-refused")).map(_.attr("data-reason"))
      .getOrElse("")

  private def changes(u: User, field: String): Seq[AccountChange] =
    AccountChangeJdbc.findByUser(u.getId, None, 50).filter(_.field == field)

  private def invitation(u: User, contestId: Long, purpose: String = AccountTokenJdbc.Invitation): Long =
    AccountTokenJdbc.create(u.getId, purpose, s"hash-${u.getId}-$contestId-$purpose-${System.nanoTime()}", u.email,
      Some(contestId), Option.when(purpose == AccountTokenJdbc.Invitation)("jury"), None, 3600)

  private def liveLinks(u: User): Long =
    sql"SELECT COUNT(*) FROM account_token WHERE user_id = ${u.getId} AND revoked_at IS NULL AND used_at IS NULL"
      .map(_.long(1)).single().getOrElse(0L)

  private def retired(u: User): Boolean = User.findById(u.getId).exists(_.deletedAt.nonEmpty)

  private def placeholder(name: String): User =
    User.create(User(name, "", None, Set("jury"), None, Some(10L), wikiAccount = Some(name)))

  private def series(r: User, contestIds: Long*): Long = {
    val s = ContestSeries.createSeriesTx(s"Series ${System.nanoTime()}", None, None, None, r.getId).toOption.get
    contestIds.foreach(c => ContestSeries.setSeries(c, Some(s), r.getId, None) must beRight)
    s
  }

  private var nextPage = 7000L

  private def image(): Image = {
    nextPage += 1
    val i = Image(nextPage, s"File:Remove$nextPage.jpg", None, None, 640, 480, None)
    imageDao.batchInsert(Seq(i))
    i
  }

  "removing a member [D1, D6]" should {

    "delete the membership, revoke the contest's invitations and password links, log it, and tell the owner" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val a = admin("a@example.com")
        val j = member("j@example.org", "jury")
        UserContestJdbc.createMembership(j.getId, 20, "organizer")
        invitation(j, 10)
        invitation(j, 10, AccountTokenJdbc.PasswordReset)
        invitation(j, 20)
        val (result, log) = accountLog(Await.result(post(a, j.getId), 30.seconds))
        val notices = AccountNotices.pending(j.getId, 0L)
        (result.header.status === SEE_OTHER) and
          (result.header.headers.get(LOCATION) must beSome(routes.UserController.users(Some(10)).url)) and
          (result.newFlash.flatMap(_.get(UserController.MemberRemovedFlash)) must beSome("j@example.org was removed from this contest.")) and
          (role(j) must beNone) and (role(j, 20) must beSome("organizer")) and (retired(j) must beFalse) and
          // contest 20's invitation stays; contest 10's invitation and password link go
          (liveLinks(j) === 1L) and
          (changes(j, AccountChangeJdbc.MembershipRemoved).map(c => (c.actorId, c.contestId, c.oldValue)) ===
            Seq((a.getId, Some(10L), Some("jury")))) and
          (changes(j, AccountChangeJdbc.InvitationCancelled).map(_.contestId) === Seq(Some(10L))) and
          (log === Seq(s"membership_removed accountId=${j.getId} byAccountId=${a.getId} contestId=10 role=jury links=2 " +
            "retired=false")) and
          (notices.map(n => (n.removed, n.contestId, n.role)) === Seq((true, Some(10L), "jury")))
      }
    }

    "write one invitation_cancelled row per invitation, and take the form sent twice as the removal done" in {
      testDbApp { implicit app =>
        createContests(10)
        val a = admin("a@example.com")
        val j = member("j@example.org", "jury")
        invitation(j, 10)
        invitation(j, 10)
        val first = Await.result(post(a, j.getId), 30.seconds)
        val second = Await.result(post(a, j.getId), 30.seconds)
        (first.header.status === SEE_OTHER) and (second.header.status === SEE_OTHER) and
          (second.header.headers.get(LOCATION) must beSome(routes.UserController.users(Some(10)).url)) and
          (second.newFlash.flatMap(_.get(UserController.MemberRemovedFlash)) must
            beSome("j@example.org was removed from this contest.")) and
          (changes(j, AccountChangeJdbc.InvitationCancelled).size === 2) and
          (changes(j, AccountChangeJdbc.MembershipRemoved).size === 1)
      }
    }

    "let an admin remove themselves as the only Admin membership while another account's series grant reaches the contest" in {
      testDbApp { implicit app =>
        val contest: ContestJury = createContests(10).head
        val r = rootAccount
        val a = admin("a@example.com")
        val holder = member("holder@example.com", "organizer")
        SeriesAdmins.grant(r, series(r, 10), holder.getId, Some(contest.year), None, thisYear = contest.year) must beRight
        val self = Await.result(post(a, a.getId), 30.seconds)
        (self.header.status === SEE_OTHER) and (self.header.headers.get(LOCATION) must beSome(routes.LoginController.index.url)) and
          (role(a) must beNone)
      }
    }

    "refuse the second of two admins removing each other at once: it waits, then finds the last admin [D2, D8]" in {
      testDbApp { implicit app =>
        createContests(10)
        val (a, b) = (admin("a@example.com"), admin("b@example.com"))
        val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
        val first = Future {
          DB.localTx { s =>
            val r = MembershipRemoval.removeIn(a, b.getId, 10)(s)
            held.countDown()
            release.await()
            r
          }
        }
        held.await()
        val second = Future(MembershipRemoval.remove(b, a.getId, 10))
        val waited = LockWaits.lockWait(second)
        release.countDown()
        Await.result(first, 30.seconds)
        (waited === "LOCK WAIT") and (Await.result(second, 30.seconds) === Left(LastAdmin)) and
          (role(a) must beSome("admin")) and (role(b) must beNone)
      }
    }

    "remove board, auditor and staff members like any, saying their files stop being conflicts of interest [D7]" in {
      testDbApp { implicit app =>
        createContests(10)
        val a = admin("a@example.com")
        val people = Seq("board", "auditor", "staff", "no").map(r => r -> member(s"$r@example.org", r))
        val coiLines = people.map { case (r, u) =>
          r -> (Jsoup.parse(contentAsString(page(a, u.getId))).selectFirst("#member-remove-coi") != null)
        }
        val statuses = people.map { case (_, u) => status(post(a, u.getId)) }
        (coiLines === Seq("board" -> true, "auditor" -> true, "staff" -> true, "no" -> false)) and
          (statuses === Seq(SEE_OTHER, SEE_OTHER, SEE_OTHER, SEE_OTHER)) and (people.flatMap(p => role(p._2)) must beEmpty)
      }
    }

    "say a root user or a series admin of the series can still open the contest, and their files stay conflicts" in {
      testDbApp { implicit app =>
        val contest: ContestJury = createContests(10).head
        val r = rootAccount
        admin("a@example.com")
        val holder = member("holder@example.com", "organizer")
        val otherRoot = account("root2@example.com", None, User.ROOT_ROLE, verified = true, root = true)
        UserContestJdbc.createMembership(otherRoot.getId, 10, "jury")
        UserContestJdbc.createMembership(r.getId, 10, "jury")
        val plain = member("plain@example.org", "organizer")
        SeriesAdmins.grant(r, series(r, 10), holder.getId, Some(contest.year), None, thisYear = contest.year) must beRight
        def shown(u: User) = {
          val doc = Jsoup.parse(contentAsString(page(r, u.getId)))
          (doc.selectFirst("#member-remove-what").text(), doc.select("#member-remove-coi").size)
        }
        val kept = "As a root user or a series admin of this contest’s series, they can still open this contest."
        (shown(holder)._1 must endWith(kept)) and (shown(holder)._2 === 0) and
          (shown(otherRoot)._1 must endWith(kept)) and (shown(otherRoot)._2 === 0) and
          (shown(r)._1 === "As a root user or a series admin of this contest’s series, you can still open this contest.") and
          (shown(plain)._1 must startWith("They will no longer be able to open this contest.")) and (shown(plain)._2 === 1)
      }
    }

    "let an admin remove another admin, and themselves while another admin remains; not the last one [D2, D3, D8]" in {
      testDbApp { implicit app =>
        createContests(10)
        val (a, b, c) = (admin("a@example.com"), admin("b@example.com"), admin("c@example.com"))
        val other = Await.result(post(a, b.getId), 30.seconds)
        val selfPage = contentAsString(page(c, c.getId))
        val self = Await.result(post(c, c.getId), 30.seconds)
        // awaited inside the capture: the refusal's line is written when the action runs
        val (lastResult, log) = accountLog(Await.result(post(a, a.getId), 30.seconds))
        val last = Future.successful(lastResult)
        (other.header.status === SEE_OTHER) and (selfPage must contain("You will no longer be able to open this contest.")) and
          (self.header.status === SEE_OTHER) and
          (self.header.headers.get(LOCATION) must beSome(routes.LoginController.index.url)) and
          (status(last) === CONFLICT) and (reason(last) === "last_admin") and
          (contentAsString(last) must contain("a@example.com is this contest’s only admin.")) and
          ((role(a), role(b), role(c)) === ((Some("admin"), None, None))) and
          // one's own removal is in the change log too, but makes no notice
          (changes(c, AccountChangeJdbc.MembershipRemoved).map(_.actorId) === Seq(c.getId)) and
          (AccountNotices.pending(c.getId, 0L) must beEmpty) and
          (log === Seq(s"membership_remove_refused accountId=${a.getId} byAccountId=${a.getId} contestId=10 " +
            "reason=last_admin"))
      }
    }

    "let root remove the last admin, a root account's membership, and a series admin [D2]" in {
      testDbApp { implicit app =>
        val contest: ContestJury = createContests(10).head
        val r = rootAccount
        val a = admin("a@example.com")
        val otherRoot = account("root2@example.com", None, User.ROOT_ROLE, verified = true, root = true)
        UserContestJdbc.createMembership(otherRoot.getId, 10, "jury")
        val holder = member("holder@example.com", "organizer")
        val s = ContestSeries.createSeriesTx(s"Series ${System.nanoTime()}", None, None, None, r.getId).toOption.get
        ContestSeries.setSeries(10, Some(s), r.getId, None) must beRight
        SeriesAdmins.grant(r, s, holder.getId, Some(contest.year), None, thisYear = contest.year) must beRight
        // as an admin: a root account and a series admin are root's only
        val byAdmin = Seq(post(a, otherRoot.getId), post(a, holder.getId)).map(f => status(f) -> reason(f))
        (byAdmin === Seq(CONFLICT -> "protected", CONFLICT -> "protected")) and
          (Seq(otherRoot, holder).map(role(_)) === Seq(Some("jury"), Some("organizer"))) and
          (Seq(post(r, otherRoot.getId), post(r, holder.getId)).map(status(_)) === Seq(SEE_OTHER, SEE_OTHER)) and
          // a holds the only Admin membership: root removes it all the same
          (status(post(r, a.getId)) === SEE_OTHER) and (role(a) must beNone)
      }
    }
  }

  "a member with rounds, votes or comments in the contest [D1]" should {

    "be refused, with the counts and the way to No role; their work elsewhere doesn't count" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val a = admin("a@example.com")
        val round = roundDao.create(Round(None, 1, Some("R"), 10, rates = Round.binaryRound, active = true))
        val elsewhere = roundDao.create(Round(None, 1, Some("R"), 20, rates = Round.binaryRound, active = true))
        val (voted, aside, assigned, commented, workedElsewhere) = (member("v@example.org"), member("s@example.org"),
          member("r@example.org"), member("c@example.org"), member("e@example.org"))
        selectionDao.batchInsert(Seq(Vote(image().pageId, voted.getId, round.getId, 1),
          Vote(image().pageId, voted.getId, round.getId, 0)))
        sql"""INSERT INTO vote_aside (page_id, jury_id, round_id, rate)
              VALUES (${image().pageId}, ${aside.getId}, ${round.getId}, 1)""".update()
        round.addUsers(Seq(RoundUser(round.getId, assigned.getId, "jury", active = true)))
        CommentJdbc.create(commented.getId, commented.fullname, round.getId, Some(10), image().pageId, "a comment")
        UserContestJdbc.createMembership(workedElsewhere.getId, 20, "jury")
        elsewhere.addUsers(Seq(RoundUser(elsewhere.getId, workedElsewhere.getId, "jury", active = true)))
        val facts = Jsoup.parse(contentAsString(page(a, voted.getId))).selectFirst("#member-remove-facts").text()
        val refused = Seq(voted, aside, assigned, commented).map(u => post(a, u.getId))
        (facts === "Role in this contest: Juror. Rounds: 1, votes: 2, comments: 0.") and
          (Jsoup.parse(contentAsString(page(a, voted.getId))).select("#member-remove-no-role").size === 1) and
          (Jsoup.parse(contentAsString(page(a, voted.getId))).select("form#member-remove").size === 0) and
          (refused.map(f => status(f) -> reason(f)) === Seq.fill(4)(CONFLICT -> "work")) and
          (Seq(voted, aside, assigned, commented).map(role(_)) === Seq.fill(4)(Some("jury"))) and
          (changes(voted, AccountChangeJdbc.MembershipRemoved) must beEmpty) and
          (status(post(a, workedElsewhere.getId)) === SEE_OTHER) and (role(workedElsewhere, 20) must beSome("jury"))
      }
    }
  }

  "other refusals" should {

    "refuse an account in a join and while a round job is queued or running in the contest" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val a = admin("a@example.com")
        val (joining, plain) = (member("j@example.org"), member("p@example.org"))
        val other = member("o@example.org", contestId = 20)
        sql"""INSERT INTO job (kind, subject_type, subject_id, status, params, state)
              VALUES (${AccountJoinJdbc.Kind}, 'account', ${other.getId}, 'queued',
                      JSON_OBJECT('joinedId', ${joining.getId}), '{}')"""
          .update()
        // each awaited before the next change: the action may run after its call returns (the blocking dispatcher)
        val inJoin = Future.successful(Await.result(post(a, joining.getId), 30.seconds))
        val job = sql"""INSERT INTO job (kind, contest_id, status, params, state)
                        VALUES (${services.distribution.RoundDistributionHandler.Kind}, 10, 'running', '{}', '{}')"""
          .updateAndReturnGeneratedKey()
        val busy = Future.successful(Await.result(post(a, plain.getId), 30.seconds))
        // a job of another contest, or one done, doesn't refuse
        sql"UPDATE job SET status = 'done' WHERE id = $job".update()
        sql"""INSERT INTO job (kind, contest_id, status, params, state)
              VALUES (${services.distribution.RoundDistributionHandler.Kind}, 20, 'running', '{}', '{}')""".update()
        (status(inJoin) === CONFLICT) and (reason(inJoin) === "join") and
          (contentAsString(inJoin) must contain("This account is being joined with another account")) and
          (status(busy) === CONFLICT) and (reason(busy) === "round_job") and (role(plain) must beSome("jury")) and
          (status(post(a, plain.getId)) === SEE_OTHER) and (role(plain) must beNone)
      }
    }

    "send a pending invitee to Cancel, and give a 404 for a stranger, a retired account and a missing one" in {
      testDbApp { implicit app =>
        createContests(10)
        val a = admin("a@example.com")
        val invitee = account("invitee@example.org", None, "jury")
        invitation(invitee, 10)
        val stranger = account("stranger@example.org", None, "jury")
        val gone = member("gone@example.org")
        sql"UPDATE users SET deleted_at = NOW(3) WHERE id = ${gone.getId}".update()
        val invited = page(a, invitee.getId)
        val invitedPost = post(a, invitee.getId)
        (status(invited) === OK) and (contentAsString(invited) must contain("has only an invitation into this contest")) and
          (Jsoup.parse(contentAsString(invited)).select("form#member-remove").size === 0) and
          (status(invitedPost) === CONFLICT) and (liveLinks(invitee) === 1L) and
          (Seq(stranger.getId, gone.getId, 999999L).map(id => (status(page(a, id)), status(post(a, id)))) ===
            Seq.fill(3)((NOT_FOUND, NOT_FOUND)))
      }
    }
  }

  "who may remove [§9]" should {

    "be refused, changing nothing: another contest's admin, an organizer, a juror, an inactive membership, signed out" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        admin("a@example.com")
        val target = member("t@example.org")
        val otherAdmin = admin("other@example.com", contestId = 20)
        val organizer = member("org@example.com", "organizer")
        val juror = member("juror@example.com", "jury")
        val inactive = account("inactive@example.com", Some(10), User.ADMIN_ROLE, verified = true)
        UserContestJdbc.updateRole(inactive.getId, 10, User.NO_ROLE)
        def outcomes(f: (User, Long, Boolean) => Future[Result]) = Seq(
          status(f(otherAdmin, 20, true)), status(f(organizer, 10, true)), status(f(juror, 10, true)),
          status(f(inactive, 10, true)), status(f(organizer, 10, false)))
        val posts = outcomes((u, s, in) => post(u, target.getId, sessionContest = s, signedIn = in))
        val pages = outcomes((u, s, in) => page(u, target.getId, sessionContest = s, signedIn = in))
        (posts === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN, SEE_OTHER)) and
          (pages === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN, SEE_OTHER)) and (role(target) must beSome("jury")) and
          (changes(target, AccountChangeJdbc.MembershipRemoved) must beEmpty)
      }
    }

    "refuse a series admin whose grant doesn't reach the contest, and one with a Juror row there (CA17)" in {
      testDbApp { implicit app =>
        val contests = createContests(10, 20)
        val year = contests.head.year
        val r = rootAccount
        admin("a@example.com")
        val target = member("t@example.org")
        val elsewhere = member("elsewhere@example.com", "organizer")
        UserContestJdbc.createMembership(elsewhere.getId, 20, "organizer")
        val juror = member("juror@example.com", "jury")
        SeriesAdmins.grant(r, series(r, 20), elsewhere.getId, Some(year), None, thisYear = year) must beRight
        SeriesAdmins.grant(r, series(r, 10), juror.getId, Some(year), None, thisYear = year) must beRight
        (Seq(elsewhere, juror).map(u => status(post(u, target.getId))) === Seq(FORBIDDEN, FORBIDDEN)) and
          (Seq(elsewhere, juror).map(u => status(page(u, target.getId))) === Seq(FORBIDDEN, FORBIDDEN)) and
          (role(target) must beSome("jury"))
      }
    }

    "let a series admin remove a member of a contest their grant reaches as Admin" in {
      testDbApp { implicit app =>
        val contest: ContestJury = createContests(10).head
        val r = rootAccount
        val holder = member("holder@example.com", "organizer")
        val target = member("t@example.org")
        val s = ContestSeries.createSeriesTx(s"Series ${System.nanoTime()}", None, None, None, r.getId).toOption.get
        ContestSeries.setSeries(10, Some(s), r.getId, None) must beRight
        SeriesAdmins.grant(r, s, holder.getId, Some(contest.year), None, thisYear = contest.year) must beRight
        (status(post(holder, target.getId)) === SEE_OTHER) and (role(target) must beNone)
      }
    }

    "show the page without changing anything, and need the CSRF token through the router" in {
      withCsrfApp { implicit app =>
        createContests(10)
        val a = admin("a@example.com")
        val target = member("t@example.org")
        val sessionToken = csrfToken(app)
        def through(method: String, body: Seq[(String, String)]) =
          route(app, FakeRequest(method, s"/users/${target.getId}/remove?contestId=10")
            .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> a.email, Secured.CurrentContestId -> "10", "csrfToken" -> sessionToken)
            .withFormUrlEncodedBody(body: _*)).get
        val shown = through(GET, Nil)
        val html = contentAsString(shown)
        val withoutToken = through(POST, Nil)
        (status(shown) === OK) and (html must contain(s"Remove t@example.org from")) and
          (html must contain("They will no longer be able to open this contest.")) and (role(target) must beSome("jury")) and
          (status(withoutToken) === FORBIDDEN) and (role(target) must beSome("jury")) and
          (status(through(POST, Seq("csrfToken" -> sessionToken))) === SEE_OTHER) and (role(target) must beNone)
      }
    }

    "offer Remove… on the users page's member rows and on Edit user" in {
      testDbApp { implicit app =>
        createContests(10)
        val a = admin("a@example.com")
        val target = member("t@example.org")
        implicit val mat: Materializer = app.materializer
        val users = contentAsString(call(userController(new RecordingMail).users(Some(10)),
          FakeRequest(GET, "/admin/users?contestId=10").withSession(Secured.UserName -> a.email).withCSRFToken))
        val edit = contentAsString(call(userController(new RecordingMail).editUser(target.getId, Some(10)),
          FakeRequest(GET, s"/users/edit/${target.getId}").withSession(Secured.UserName -> a.email,
            Secured.CurrentContestId -> "10").withCSRFToken))
        val url = routes.UserController.removeFromContestPage(target.getId, 10).url
        (Jsoup.parse(users).select(s"""a.member-remove-link[href="$url"]""").size === 1) and
          (Jsoup.parse(users).select("a.member-remove-link").size === 2) and
          (Jsoup.parse(edit).select(s"""a#member-remove-link[href="$url"]""").size === 1)
      }
    }
  }

  "a placeholder [D4]" should {

    "be retired with its removal when it is in no other contest, and only removed otherwise" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val a = admin("a@example.com")
        val (alone, elsewhere) = (placeholder("Lone Wiki"), placeholder("Twice Wiki"))
        UserContestJdbc.createMembership(elsewhere.getId, 20, "jury")
        val lonePage = contentAsString(page(a, alone.getId))
        val elsewherePage = contentAsString(page(a, elsewhere.getId))
        val (done, log) = accountLog(Await.result(post(a, alone.getId), 30.seconds))
        (lonePage must contain("so it will be closed too")) and (elsewherePage must not(contain("closed too"))) and
          (done.header.status === SEE_OTHER) and (retired(alone) must beTrue) and
          (changes(alone, AccountChangeJdbc.AccountRetired).size === 1) and
          (changes(alone, AccountChangeJdbc.MembershipRemoved).map(_.oldValue) === Seq(Some("jury"))) and
          (log === Seq(s"membership_removed accountId=${alone.getId} byAccountId=${a.getId} contestId=10 role=jury " +
            "links=0 retired=true",
            s"account_retired accountId=${alone.getId} byAccountId=${a.getId} contestId=10 via=membership_removed")) and
          (status(post(a, elsewhere.getId)) === SEE_OTHER) and (retired(elsewhere) must beFalse) and
          (role(elsewhere, 20) must beSome("jury"))
      }
    }
  }

  "a placeholder with work elsewhere, and a round job queued during the removal" should {

    "remove a placeholder with votes in another contest's round, without closing the account" in {
      testDbApp { implicit app =>
        createContests(10, 20)
        val a = admin("a@example.com")
        val p = placeholder("Voted Wiki")
        val elsewhere = roundDao.create(Round(None, 1, Some("R"), 20, rates = Round.binaryRound, active = true))
        selectionDao.batchInsert(Seq(Vote(image().pageId, p.getId, elsewhere.getId, 1)))
        val shown = contentAsString(page(a, p.getId))
        (shown must not(contain("closed too"))) and (status(post(a, p.getId)) === SEE_OTHER) and (role(p) must beNone) and
          (retired(p) must beFalse)
      }
    }

    "refuse as a round job, writing nothing, when the placeholder's retirement finds a job queued after the rules' read" in {
      testDbApp { implicit app =>
        createContests(10)
        val a = admin("a@example.com")
        val p = placeholder("Raced Wiki")
        val link = invitation(p, 10, AccountTokenJdbc.PasswordReset)
        val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
        // holds the password link's row: the removal reads its rules, then waits to revoke it
        val holding = Future {
          DB.localTx { s =>
            s.single("SELECT id FROM account_token WHERE id = ? FOR UPDATE", link)(_.long(1))
            held.countDown()
            release.await()
          }
        }
        held.await()
        val (removing, log) = {
          val f = Future(accountLog(MembershipRemoval.remove(a, p.getId, 10)))
          val waited = LockWaits.lockWait(f)
          sql"""INSERT INTO job (kind, contest_id, status, params, state)
                VALUES (${services.distribution.RoundDistributionHandler.Kind}, 10, 'running', '{}', '{}')""".update()
          release.countDown()
          Await.result(holding, 30.seconds)
          val (result, lines) = Await.result(f, 30.seconds)
          ((waited, result), lines)
        }
        (removing === ("LOCK WAIT" -> Left(RoundJob))) and (role(p) must beSome("jury")) and (retired(p) must beFalse) and
          (liveLinks(p) === 1L) and (changes(p, AccountChangeJdbc.MembershipRemoved) must beEmpty) and
          (log === Seq(s"membership_remove_refused accountId=${p.getId} byAccountId=${a.getId} contestId=10 reason=round_job"))
      }
    }
  }

  "a removal and a round's jurors" should {

    def setUp(): (ContestJury, Seq[User], User, User) = {
      implicit val contest: ContestJury = createContests(10).head
      val imgs = (1 to 4).map(i => Image(i.toLong, s"File:Image$i.jpg", None, None, 640, 480, monumentId = Some(s"12-345-$i")))
      imageDao.batchInsert(imgs)
      CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
      val js = createUsers("jury", 1 to 2).sortBy(_.getId)
      val extra = createUsers("jury", 100).head
      (contest, js, extra, admin("a@example.com"))
    }

    def roundUsers(roundId: Long): Seq[Long] =
      sql"SELECT user_id FROM round_user WHERE round_id = $roundId ORDER BY user_id".map(_.long(1)).list()

    def newRound(contest: ContestJury, jurors: Seq[User]): Round =
      TestRoundServices.roundService().createNewRound(
        Round(None, 0, Some("R"), contest.getId, distribution = 0, rates = Round.binaryRound, active = true),
        jurors.map(_.getId))

    "make a round creation wait for a removal in progress, then leave the removed person out" in {
      testDbApp { implicit app =>
        val (contest, js, extra, a) = setUp()
        val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
        val removing = Future {
          DB.localTx { s =>
            val r = MembershipRemoval.removeIn(a, extra.getId, 10)(s)
            held.countDown()
            release.await()
            r
          }
        }
        held.await()
        val creating = Future(newRound(contest, js :+ extra))
        val waited = LockWaits.lockWait(creating)
        release.countDown()
        Await.result(removing, 30.seconds).role === "jury"
        val created = Await.result(creating, 60.seconds)
        (waited === "LOCK WAIT") and (roundUsers(created.getId) === js.map(_.getId)) and (role(extra) must beNone)
      }
    }

    "make a removal wait for a round creation holding the person's row, then refuse it" in {
      testDbApp { implicit app =>
        val (contest, js, extra, a) = setUp()
        val round = newRound(contest, js)
        val (release, held) = (new CountDownLatch(1), new CountDownLatch(1))
        // as every round_user writer that gives a juror tasks does: the jury membership under a shared lock, then the row
        val inserting = Future {
          DB.localTx { s =>
            User.lockLiveJurors(10, Seq(extra.getId))(s) must contain(extra.getId)
            sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES (${round.getId}, ${extra.getId}, 'jury', TRUE)"
              .update.apply()(s)
            held.countDown()
            release.await()
          }
        }
        held.await()
        val removing = Future(MembershipRemoval.remove(a, extra.getId, 10))
        val waited = LockWaits.lockWait(removing)
        release.countDown()
        Await.result(inserting, 30.seconds)
        (waited === "LOCK WAIT") and (Await.result(removing, 30.seconds) === Left(Work)) and (role(extra) must beSome("jury"))
      }
    }
  }
}
