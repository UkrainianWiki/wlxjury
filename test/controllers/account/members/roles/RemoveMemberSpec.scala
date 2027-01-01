package controllers
package account.members.roles

import RemoveMemberFixture.{admin, adminIn, changes, invitation, liveLinks, placeholder, retired, role}
import db.scalikejdbc._
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.AccountNotices
import services.distribution.RoundDistributionHandler
import services.series.{ContestSeries, SeriesAdmins}
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.Fixtures.verifiedRoot
import testkit.LogCapture
import testkit.TestData
import testkit.{AccountTestSupport, RecordingMail, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.{CommentJdbc, ContestJury, Image, Vote}

import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/** Removing a person from a contest (docs/plans/2026-12-10-remove-contest-member.md, step 2; D1-D8): who may remove
  * whom (root, an admin of the contest, a series admin by its reach; never another contest's admin, an organizer, a
  * juror, an inactive membership or anyone signed out), the refusals (a root user or series admin but by root, the
  * last admin but by root, a member with rounds, votes or comments, an account in a join, a round job, a pending
  * invitee), what a removal does (the membership, the contest's links, the change log, the owner's notice, the log
  * line, a lone placeholder retired), the CSRF token, a GET that changes nothing, and the races with a round creation.
  */
class RemoveMemberSpec extends ScopedAppDbSpec with AccountTestSupport {

  private def member(email: String, role: String = "jury")(implicit contest: ContestJury): User =
    memberOf(contest.getId, email, role)

  private def memberOf(contestId: Long, email: String, role: String = "jury"): User =
    account(email, Some(contestId), role, verified = true)

  private def request(method: String, by: User, sessionContest: Long, id: Long, contestId: Long,
      signedIn: Boolean) = {
    val r = FakeRequest(method, s"/users/$id/remove?contestId=$contestId")
    if (signedIn) r.withSession(Secured.UserName -> by.email, Secured.CurrentContestId -> sessionContest.toString)
    else r
  }

  /** The removal of `id` from the contest, by `by` signed in to the contest (or to `sessionContest`). */
  private def post(by: User, id: Long, sessionContest: Option[Long] = None, signedIn: Boolean = true)(
      implicit app: Application, contest: ContestJury): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(new RecordingMail).removeFromContest(id, contest.getId),
      request(POST, by, sessionContest.getOrElse(contest.getId), id, contest.getId, signedIn).withFormUrlEncodedBody()
        .withCSRFToken)
  }

  private def page(by: User, id: Long, sessionContest: Option[Long] = None, signedIn: Boolean = true)(
      implicit app: Application, contest: ContestJury): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(new RecordingMail).removeFromContestPage(id, contest.getId),
      request(GET, by, sessionContest.getOrElse(contest.getId), id, contest.getId, signedIn).withCSRFToken)
  }

  private def reason(result: Future[Result]): String =
    Option(Jsoup.parse(contentAsString(result)).selectFirst("#member-remove-refused")).map(_.attr("data-reason"))
      .getOrElse("")

  private def series(r: User, contestIds: Long*): Long = {
    val s = ContestSeries.createSeriesTx(Unique.name("Series"), None, None, None, r.getId).toOption.get
    contestIds.foreach(c => ContestSeries.setSeries(c, Some(s), r.getId, None) must beRight)
    s
  }

  private def image(): Image = {
    val pageId = Unique.pageIds(1).head
    val i = Image(pageId, s"File:Remove$pageId.jpg", None, None, 640, 480, None)
    TestData.insertImages(Seq(i))
    i
  }

  "removing a member [D1, D6]" should {

    "delete the membership, revoke the contest's invitations and password links, log it, and tell the owner" in {
      testDbApp { implicit app =>
        val contests = newContests(2)
        implicit val contest: ContestJury = contests.head
        val other = contests(1)
        val a = admin(Unique.email("a"))
        val j = member(Unique.email("j", "example.org"), "jury")
        UserContestJdbc.createMembership(j.getId, other.getId, "organizer")
        invitation(j, contest.getId)
        invitation(j, contest.getId, AccountTokenJdbc.PasswordReset)
        invitation(j, other.getId)
        val (result, log) =
          accountLog(LogCapture.ids(contests = contest.id, accounts = a.id ++ j.id))(
            Await.result(post(a, j.getId), 30.seconds)
          )
        val notices = AccountNotices.pending(j.getId, 0L)
        (result.header.status === SEE_OTHER) and
          (result.header.headers.get(LOCATION) must beSome(routes.UserController.users(contest.id).url)) and
          (result.newFlash.flatMap(_.get(UserController.MemberRemovedFlash)) must beSome(
            s"${j.email} was removed from this contest.")) and
          (role(j) must beNone) and (role(j, other.getId) must beSome("organizer")) and (retired(j) must beFalse) and
          // the other contest's invitation stays; this contest's invitation and password link go
          (liveLinks(j) === 1L) and
          (changes(j, AccountChangeJdbc.MembershipRemoved).map(c => (c.actorId, c.contestId, c.oldValue)) ===
            Seq((a.getId, contest.id, Some("jury")))) and
          (changes(j, AccountChangeJdbc.InvitationCancelled).map(_.contestId) === Seq(contest.id)) and
          (log === Seq(
            s"membership_removed accountId=${j.getId} byAccountId=${a.getId} contestId=${contest.getId} role=jury links=2 " +
              "retired=false")) and
          (notices.map(n => (n.removed, n.contestId, n.role)) === Seq((true, contest.id, "jury")))
      }
    }

    "write one invitation_cancelled row per invitation, and take the form sent twice as the removal done" in {
      testDbApp { implicit app =>
        implicit val contest: ContestJury = newContest()
        val a = admin(Unique.email("a"))
        val j = member(Unique.email("j", "example.org"), "jury")
        invitation(j, contest.getId)
        invitation(j, contest.getId)
        val first = Await.result(post(a, j.getId), 30.seconds)
        val second = Await.result(post(a, j.getId), 30.seconds)
        (first.header.status === SEE_OTHER) and (second.header.status === SEE_OTHER) and
          (second.header.headers.get(LOCATION) must beSome(routes.UserController.users(contest.id).url)) and
          (second.newFlash.flatMap(_.get(UserController.MemberRemovedFlash)) must
            beSome(s"${j.email} was removed from this contest.")) and
          (changes(j, AccountChangeJdbc.InvitationCancelled).size === 2) and
          (changes(j, AccountChangeJdbc.MembershipRemoved).size === 1)
      }
    }

    "let an admin remove themselves as the only Admin membership while another account's series grant reaches the contest" in {
      testDbApp { implicit app =>
        implicit val contest: ContestJury = newContest()
        val r = verifiedRoot()
        val a = admin(Unique.email("a"))
        val holder = member(Unique.email("holder"), "organizer")
        SeriesAdmins.grant(r, series(r, contest.getId), holder.getId, Some(contest.year), None,
          thisYear = contest.year) must beRight
        val self = Await.result(post(a, a.getId), 30.seconds)
        (self.header.status === SEE_OTHER) and
          (self.header.headers.get(LOCATION) must beSome(routes.LoginController.index.url)) and
          (role(a) must beNone)
      }
    }

    "remove board, auditor and staff members like any, saying their files stop being conflicts of interest [D7]" in {
      testDbApp { implicit app =>
        implicit val contest: ContestJury = newContest()
        val a = admin(Unique.email("a"))
        val people = Seq("board", "auditor", "staff", "no").map(r => r -> member(Unique.email(r, "example.org"), r))
        val coiLines = people.map { case (r, u) =>
          r -> (Jsoup.parse(contentAsString(page(a, u.getId))).selectFirst("#member-remove-coi") != null)
        }
        val statuses = people.map { case (_, u) => status(post(a, u.getId)) }
        (coiLines === Seq("board" -> true, "auditor" -> true, "staff" -> true, "no" -> false)) and
          (statuses === Seq(SEE_OTHER, SEE_OTHER, SEE_OTHER, SEE_OTHER)) and (people.flatMap(p =>
            role(p._2)) must beEmpty)
      }
    }

    "say a root user or a series admin of the series can still open the contest, and their files stay conflicts" in {
      testDbApp { implicit app =>
        implicit val contest: ContestJury = newContest()
        val r = verifiedRoot()
        admin(Unique.email("a"))
        val holder = member(Unique.email("holder"), "organizer")
        val otherRoot = verifiedRoot(Unique.email("root2"))
        UserContestJdbc.createMembership(otherRoot.getId, contest.getId, "jury")
        UserContestJdbc.createMembership(r.getId, contest.getId, "jury")
        val plain = member(Unique.email("plain", "example.org"), "organizer")
        SeriesAdmins.grant(r, series(r, contest.getId), holder.getId, Some(contest.year), None,
          thisYear = contest.year) must beRight
        def shown(u: User) = {
          val doc = Jsoup.parse(contentAsString(page(r, u.getId)))
          (doc.selectFirst("#member-remove-what").text(), doc.select("#member-remove-coi").size)
        }
        val kept = "As a root user or a series admin of this contest’s series, they can still open this contest."
        (shown(holder)._1 must endWith(kept)) and (shown(holder)._2 === 0) and
          (shown(otherRoot)._1 must endWith(kept)) and (shown(otherRoot)._2 === 0) and
          (shown(
            r)._1 === "As a root user or a series admin of this contest’s series, you can still open this contest.") and
          (shown(plain)._1 must startWith("They will no longer be able to open this contest.")) and
          (shown(plain)._2 === 1)
      }
    }

    "let an admin remove another admin, and themselves while another admin remains; not the last one [D2, D3, D8]" in {
      testDbApp { implicit app =>
        implicit val contest: ContestJury = newContest()
        val (a, b, c) = (admin(Unique.email("a")), admin(Unique.email("b")), admin(Unique.email("c")))
        val other = Await.result(post(a, b.getId), 30.seconds)
        val selfPage = contentAsString(page(c, c.getId))
        val self = Await.result(post(c, c.getId), 30.seconds)
        // awaited inside the capture: the refusal's line is written when the action runs
        val (lastResult, log) =
          accountLog(LogCapture.ids(contests = contest.id, accounts = a.id))(Await.result(post(a, a.getId), 30.seconds))
        val last = Future.successful(lastResult)
        (other.header.status === SEE_OTHER) and (selfPage must contain(
          "You will no longer be able to open this contest.")) and
          (self.header.status === SEE_OTHER) and
          (self.header.headers.get(LOCATION) must beSome(routes.LoginController.index.url)) and
          (status(last) === CONFLICT) and (reason(last) === "last_admin") and
          (contentAsString(last) must contain(s"${a.email} is this contest’s only admin.")) and
          ((role(a), role(b), role(c)) === ((Some("admin"), None, None))) and
          // one's own removal is in the change log too, but makes no notice
          (changes(c, AccountChangeJdbc.MembershipRemoved).map(_.actorId) === Seq(c.getId)) and
          (AccountNotices.pending(c.getId, 0L) must beEmpty) and
          (log === Seq(
            s"membership_remove_refused accountId=${a.getId} byAccountId=${a.getId} contestId=${contest.getId} " +
              "reason=last_admin"))
      }
    }

    "let root remove the last admin, a root account's membership, and a series admin [D2]" in {
      testDbApp { implicit app =>
        implicit val contest: ContestJury = newContest()
        val r = verifiedRoot()
        val a = admin(Unique.email("a"))
        val otherRoot = verifiedRoot(Unique.email("root2"))
        UserContestJdbc.createMembership(otherRoot.getId, contest.getId, "jury")
        val holder = member(Unique.email("holder"), "organizer")
        val series =
          ContestSeries.createSeriesTx(Unique.name("Series"), None, None, None, r.getId).toOption.get
        ContestSeries.setSeries(contest.getId, Some(series), r.getId, None) must beRight
        SeriesAdmins.grant(r, series, holder.getId, Some(contest.year), None, thisYear = contest.year) must beRight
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
        val contests = newContests(2)
        implicit val contest: ContestJury = contests.head
        val other = contests(1)
        val a = admin(Unique.email("a"))
        val round =
          TestData.insertRound(Round(None, 1, Some("R"), contest.getId, rates = Round.binaryRound, active = true))
        val elsewhere =
          TestData.insertRound(Round(None, 1, Some("R"), other.getId, rates = Round.binaryRound, active = true))
        val (voted, aside, assigned, commented, workedElsewhere) =
          (member(Unique.email("v", "example.org")), member(Unique.email("s", "example.org")),
            member(Unique.email("r", "example.org")), member(Unique.email("c", "example.org")),
            member(Unique.email("e", "example.org")))
        TestData.insertVotes(Seq(Vote(image().pageId, voted.getId, round.getId, 1),
          Vote(image().pageId, voted.getId, round.getId, 0)))
        TestData.insertAside(image().pageId, aside.getId, round.getId, 1)
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, assigned.getId, "jury", active = true)))
        TestData.insertComment(commented.getId, commented.fullname, round.getId, contest.id, image().pageId, "a comment")
        UserContestJdbc.createMembership(workedElsewhere.getId, other.getId, "jury")
        TestData.addRoundUsers(elsewhere, Seq(RoundUser(elsewhere.getId, workedElsewhere.getId, "jury", active = true)))
        val facts = Jsoup.parse(contentAsString(page(a, voted.getId))).selectFirst("#member-remove-facts").text()
        val refused = Seq(voted, aside, assigned, commented).map(u => post(a, u.getId))
        (facts === "Role in this contest: Juror. Rounds: 1, votes: 2, comments: 0.") and
          (Jsoup.parse(contentAsString(page(a, voted.getId))).select("#member-remove-no-role").size === 1) and
          (Jsoup.parse(contentAsString(page(a, voted.getId))).select("form#member-remove").size === 0) and
          (refused.map(f => status(f) -> reason(f)) === Seq.fill(4)(CONFLICT -> "work")) and
          (Seq(voted, aside, assigned, commented).map(role(_)) === Seq.fill(4)(Some("jury"))) and
          (changes(voted, AccountChangeJdbc.MembershipRemoved) must beEmpty) and
          (status(post(a, workedElsewhere.getId)) === SEE_OTHER) and (role(workedElsewhere, other.getId) must beSome(
            "jury"))
      }
    }
  }

  "other refusals" should {

    "refuse an account in a join and while a round job is queued or running in the contest" in {
      testDbApp { implicit app =>
        val contests = newContests(2)
        implicit val contest: ContestJury = contests.head
        val other = contests(1)
        val a = admin(Unique.email("a"))
        val (joining, plain) = (member(Unique.email("j", "example.org")), member(Unique.email("p", "example.org")))
        val otherMember = memberOf(other.getId, Unique.email("o", "example.org"))
        sql"""INSERT INTO job (kind, subject_type, subject_id, status, params, state)
              VALUES (${AccountJoinJdbc.Kind}, 'account', ${otherMember.getId}, 'queued',
                      JSON_OBJECT('joinedId', ${joining.getId}), '{}')"""
          .update()
        // each awaited before the next change: the action may run after its call returns (the blocking dispatcher)
        val inJoin = Future.successful(Await.result(post(a, joining.getId), 30.seconds))
        val job = sql"""INSERT INTO job (kind, contest_id, status, params, state)
                        VALUES (${RoundDistributionHandler.Kind}, ${contest.getId}, 'running', '{}', '{}')"""
          .updateAndReturnGeneratedKey()
        val busy = Future.successful(Await.result(post(a, plain.getId), 30.seconds))
        // a job of another contest, or one done, doesn't refuse
        sql"UPDATE job SET status = 'done' WHERE id = $job".update()
        sql"""INSERT INTO job (kind, contest_id, status, params, state)
              VALUES (${RoundDistributionHandler.Kind}, ${other.getId}, 'running', '{}', '{}')""".update()
        (status(inJoin) === CONFLICT) and (reason(inJoin) === "join") and
          (contentAsString(inJoin) must contain("This account is being joined with another account")) and
          (status(busy) === CONFLICT) and (reason(busy) === "round_job") and (role(plain) must beSome("jury")) and
          (status(post(a, plain.getId)) === SEE_OTHER) and (role(plain) must beNone)
      }
    }

    "send a pending invitee to Cancel, and give a 404 for a stranger, a retired account and a missing one" in {
      testDbApp { implicit app =>
        implicit val contest: ContestJury = newContest()
        val a = admin(Unique.email("a"))
        val invitee = account(Unique.email("invitee", "example.org"), None, "jury")
        invitation(invitee, contest.getId)
        val stranger = account(Unique.email("stranger", "example.org"), None, "jury")
        val gone = member(Unique.email("gone", "example.org"))
        sql"UPDATE users SET deleted_at = NOW(3) WHERE id = ${gone.getId}".update()
        val invited = page(a, invitee.getId)
        val invitedPost = post(a, invitee.getId)
        (status(invited) === OK) and (contentAsString(invited) must contain(
          "has only an invitation into this contest")) and
          (Jsoup.parse(contentAsString(invited)).select("form#member-remove").size === 0) and
          (status(invitedPost) === CONFLICT) and (liveLinks(invitee) === 1L) and
          // 999999: below the first id the database assigns (1,000,000, testing practices §2.1a), never an account's
          (Seq(stranger.getId, gone.getId, 999999L).map(id => (status(page(a, id)), status(post(a, id)))) ===
            Seq.fill(3)((NOT_FOUND, NOT_FOUND)))
      }
    }
  }

  "who may remove [§9]" should {

    "be refused, changing nothing: another contest's admin, an organizer, a juror, an inactive membership, signed out" in {
      testDbApp { implicit app =>
        val contests = newContests(2)
        implicit val contest: ContestJury = contests.head
        val other = contests(1)
        admin(Unique.email("a"))
        val target = member(Unique.email("t", "example.org"))
        val otherAdmin = adminIn(other.getId, Unique.email("other"))
        val organizer = member(Unique.email("org"), "organizer")
        val juror = member(Unique.email("juror"), "jury")
        val inactive = account(Unique.email("inactive"), contest.id, User.ADMIN_ROLE, verified = true)
        UserContestJdbc.updateRole(inactive.getId, contest.getId, User.NO_ROLE)
        def outcomes(f: (User, Long, Boolean) => Future[Result]) = Seq(
          status(f(otherAdmin, other.getId, true)), status(f(organizer, contest.getId, true)),
          status(f(juror, contest.getId, true)),
          status(f(inactive, contest.getId, true)), status(f(organizer, contest.getId, false)))
        val posts = outcomes((u, s, in) => post(u, target.getId, sessionContest = Some(s), signedIn = in))
        val pages = outcomes((u, s, in) => page(u, target.getId, sessionContest = Some(s), signedIn = in))
        (posts === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN, SEE_OTHER)) and
          (pages === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN, SEE_OTHER)) and
          (role(target) must beSome("jury")) and
          (changes(target, AccountChangeJdbc.MembershipRemoved) must beEmpty)
      }
    }

    "refuse a series admin whose grant doesn't reach the contest, and one with a Juror row there (CA17)" in {
      testDbApp { implicit app =>
        val contests = newContests(2)
        implicit val contest: ContestJury = contests.head
        val other = contests(1)
        val year = contests.head.year
        val r = verifiedRoot()
        admin(Unique.email("a"))
        val target = member(Unique.email("t", "example.org"))
        val elsewhere = member(Unique.email("elsewhere"), "organizer")
        UserContestJdbc.createMembership(elsewhere.getId, other.getId, "organizer")
        val juror = member(Unique.email("juror"), "jury")
        SeriesAdmins.grant(r, series(r, other.getId), elsewhere.getId, Some(year), None, thisYear = year) must beRight
        SeriesAdmins.grant(r, series(r, contest.getId), juror.getId, Some(year), None, thisYear = year) must beRight
        (Seq(elsewhere, juror).map(u => status(post(u, target.getId))) === Seq(FORBIDDEN, FORBIDDEN)) and
          (Seq(elsewhere, juror).map(u => status(page(u, target.getId))) === Seq(FORBIDDEN, FORBIDDEN)) and
          (role(target) must beSome("jury"))
      }
    }

    "let a series admin remove a member of a contest their grant reaches as Admin" in {
      testDbApp { implicit app =>
        implicit val contest: ContestJury = newContest()
        val r = verifiedRoot()
        val holder = member(Unique.email("holder"), "organizer")
        val target = member(Unique.email("t", "example.org"))
        val series =
          ContestSeries.createSeriesTx(Unique.name("Series"), None, None, None, r.getId).toOption.get
        ContestSeries.setSeries(contest.getId, Some(series), r.getId, None) must beRight
        SeriesAdmins.grant(r, series, holder.getId, Some(contest.year), None, thisYear = contest.year) must beRight
        (status(post(holder, target.getId)) === SEE_OTHER) and (role(target) must beNone)
      }
    }

    "show the page without changing anything, and need the CSRF token through the router" in {
      withCsrfApp { implicit app =>
        implicit val contest: ContestJury = newContest()
        val a = admin(Unique.email("a"))
        val target = member(Unique.email("t", "example.org"))
        val sessionToken = csrfToken(app)
        def through(method: String, body: Seq[(String, String)]) =
          route(app,
            FakeRequest(method, s"/users/${target.getId}/remove?contestId=${contest.getId}")
              .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> a.email, Secured.CurrentContestId -> contest.getId.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(body: _*))
            .get
        val shown = through(GET, Nil)
        val html = contentAsString(shown)
        val withoutToken = through(POST, Nil)
        (status(shown) === OK) and (html must contain(s"Remove ${target.email} from")) and
          (html must contain("They will no longer be able to open this contest.")) and
          (role(target) must beSome("jury")) and
          (status(withoutToken) === FORBIDDEN) and (role(target) must beSome("jury")) and
          (status(through(POST, Seq("csrfToken" -> sessionToken))) === SEE_OTHER) and (role(target) must beNone)
      }
    }

    "offer Remove… on the users page's member rows and on Edit user" in {
      testDbApp { implicit app =>
        implicit val contest: ContestJury = newContest()
        val a = admin(Unique.email("a"))
        val target = member(Unique.email("t", "example.org"))
        implicit val mat: Materializer = app.materializer
        val users = contentAsString(call(userController(new RecordingMail).users(contest.id),
          FakeRequest(GET, s"/admin/users?contestId=${contest.getId}").withSession(
            Secured.UserName -> a.email).withCSRFToken))
        val edit = contentAsString(call(userController(new RecordingMail).editUser(target.getId, contest.id),
          FakeRequest(GET, s"/users/edit/${target.getId}").withSession(Secured.UserName -> a.email,
            Secured.CurrentContestId -> contest.getId.toString).withCSRFToken))
        val url = routes.UserController.removeFromContestPage(target.getId, contest.getId).url
        (Jsoup.parse(users).select(s"""a.member-remove-link[href="$url"]""").size === 1) and
          (Jsoup.parse(users).select("a.member-remove-link").size === 2) and
          (Jsoup.parse(edit).select(s"""a#member-remove-link[href="$url"]""").size === 1)
      }
    }
  }

  "a placeholder [D4]" should {

    "be retired with its removal when it is in no other contest, and only removed otherwise" in {
      testDbApp { implicit app =>
        val contests = newContests(2)
        implicit val contest: ContestJury = contests.head
        val other = contests(1)
        val a = admin(Unique.email("a"))
        val (alone, elsewhere) = (placeholder("Lone Wiki"), placeholder("Twice Wiki"))
        UserContestJdbc.createMembership(elsewhere.getId, other.getId, "jury")
        val lonePage = contentAsString(page(a, alone.getId))
        val elsewherePage = contentAsString(page(a, elsewhere.getId))
        val (done, log) = accountLog(LogCapture.ids(contests = contest.id, accounts = a.id ++ alone.id))(
          Await.result(post(a, alone.getId), 30.seconds)
        )
        (lonePage must contain("so it will be closed too")) and (elsewherePage must not(contain("closed too"))) and
          (done.header.status === SEE_OTHER) and (retired(alone) must beTrue) and
          (changes(alone, AccountChangeJdbc.AccountRetired).size === 1) and
          (changes(alone, AccountChangeJdbc.MembershipRemoved).map(_.oldValue) === Seq(Some("jury"))) and
          (log === Seq(
            s"membership_removed accountId=${alone.getId} byAccountId=${a.getId} contestId=${contest.getId} role=jury " +
              "links=0 retired=true",
            s"account_retired accountId=${alone.getId} byAccountId=${a.getId} contestId=${contest.getId} via=membership_removed")) and
          (status(post(a, elsewhere.getId)) === SEE_OTHER) and (retired(elsewhere) must beFalse) and
          (role(elsewhere, other.getId) must beSome("jury"))
      }
    }
  }

  "a member without a password or an email who accepted a shared link with Google" should {

    "keep the account when removed from their only contest, also once Google is unlinked" in {
      testDbApp { implicit app =>
        implicit val contest: ContestJury = newContests(1).head
        val a = admin(Unique.email("a"))
        val (linked, unlinked) = (placeholder("Linked Wiki"), placeholder("Unlinked Wiki"))
        for (u <- Seq(linked, unlinked))
          UserIdentityJdbc.create(UserIdentity("google", s"g${Unique.tag()}", u.getId))
        UserIdentityJdbc.deleteByUser(unlinked.getId) === 1

        for (u <- Seq(linked, unlinked)) {
          contentAsString(page(a, u.getId)) must not(contain("closed too"))
          status(post(a, u.getId)) === SEE_OTHER
          role(u) must beNone
          retired(u) must beFalse
        }
        ok
      }
    }
  }

  "a placeholder with work elsewhere, and a round job queued during the removal" should {

    "remove a placeholder with votes in another contest's round, without closing the account" in {
      testDbApp { implicit app =>
        val contests = newContests(2)
        implicit val contest: ContestJury = contests.head
        val other = contests(1)
        val a = admin(Unique.email("a"))
        val p = placeholder("Voted Wiki")
        val elsewhere =
          TestData.insertRound(Round(None, 1, Some("R"), other.getId, rates = Round.binaryRound, active = true))
        TestData.insertVotes(Seq(Vote(image().pageId, p.getId, elsewhere.getId, 1)))
        val shown = contentAsString(page(a, p.getId))
        (shown must not(contain("closed too"))) and (status(post(a, p.getId)) === SEE_OTHER) and
          (role(p) must beNone) and
          (retired(p) must beFalse)
      }
    }
  }
}
