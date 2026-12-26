package controllers
package account.duplicates

import db.scalikejdbc._
import play.api.Application
import play.api.Configuration
import play.api.i18n.MessagesApi
import play.api.test._
import scalikejdbc._
import services.distribution.{RoundRebalanceHandler, RoundRebalanceService}
import services.jobs.{JobJdbc, JobStatus}
import services.{AccountJoin, AccountJoinHandler, AccountJoinMail, TestRoundServices}
import testkit.Fixtures.adminContest
import testkit.LogCapture
import testkit.SignIn.sessionFor
import testkit.TestData.addToContestCategory
import testkit.{AccountTestSupport, AnotherRequest, AppDbSpec, RecordingMail, SerialGroup, TestData, Unique}

/** [[AccountJoinSpec]]'s examples with another request inside a join's step: a vote or a membership change committed
  * on another connection while the step's transaction is open (`AnotherRequest`), so each example holds two of the
  * shared pool's connections at once. Moved unchanged, to run one at a time in the serial group (testing practices
  * §2.7a).
  */
class AccountJoinLockSpec extends AppDbSpec with AccountTestSupport with AccountJoinFixture with SerialGroup {

  override protected def serialReason: String =
    "another request, on a connection of its own, votes or changes a membership inside a join's open step"

  /** A handler whose hooks run code in its steps, with a recording mailer. */
  private class TestJoin(mail: RecordingMail)(implicit app: Application)
      extends AccountJoinHandler(new AccountJoinMail(userService(mail), app.injector.instanceOf[MessagesApi])) {
    @volatile var atRound: Option[Long => Unit] = None
    @volatile var atFinish: Option[() => Unit] = None
    // another request's work, committed while the step's transaction is open
    override protected def beforeRound(roundId: Long)(implicit session: DBSession): Unit =
      atRound.foreach(f => AnotherRequest(f(roundId)))
    override protected def beforeFinish()(implicit session: DBSession): Unit = atFinish.foreach(f => AnotherRequest(f()))
  }

  "the account_join job [A-26]" should {

    "move a vote of the retiring account cast during the join, and sweep one that lands after its round's step" in {
      testDbApp { implicit app =>
        val ac = adminContest(admin = false, named = true, root = true, jurors = Seq("K", "J"))
        val (root, k, j, contestId) = (ac.root, ac.juror("K"), ac.juror("J"), ac.contest.getId)
        val (r1, r2) = (roundOf(contestId, "One"), roundOf(contestId, "Two"))
        assign(r1, j); assign(r2, j)
        val p1 = image().pageId
        val p2 = image().pageId
        val late = image().pageId
        vote(r1, j, p1, 0)
        vote(r2, j, p2, 0)
        val h = new TestJoin(new RecordingMail)
        // during round 1's step, J's vote in round 2 commits (another connection): round 2's step moves it
        h.atRound = Some(roundId => if (roundId == r1.getId) TestData.rateVote(p2, j.getId, r2.getId, 1)(AutoSession))
        // during the last step, a row of J lands in round 1 (moved already): the sweep moves it too
        h.atFinish = Some(() =>
          sql"INSERT INTO vote (page_id, jury_id, round_id, rate) VALUES ($late, ${j.getId}, ${r1.getId}, 1)".update())
        val job = startedJob(serviceStart(h, root, Some(contestId), k, j)._1)
        job.status === JobStatus.Done
        rows("vote", r2.getId) === Seq((p2, k.getId, 1))
        rows("vote", r1.getId).map(_._2).distinct === Seq(k.getId)
        rows("vote", r1.getId).map(_._1) must contain(late)
        stored(j).deletedAt must beSome
        // adding the kept account to a round while the join ran: refused (read in its step)
        AccountJoinJdbc.joining(Seq(k.getId)) must beEmpty
      }
    }

    "refuse adding either account to a round while its step runs" in {
      testDbApp { implicit app =>
        val ac = adminContest(named = true, root = true, jurors = Seq("K", "J", "Y"))
        val (contest, root, admin) = (ac.contest, ac.root, ac.admin)
        val contestId = contest.getId
        val (k, j, y) = (ac.juror("K"), ac.juror("J"), ac.juror("Y"))
        val imgs = (1 to 2).map(_ => image())
        addToContestCategory(contest.getId, imgs)
        val open = TestRoundServices.roundService().createNewRound(
          Round(None, 0, Some("Open"), contest.getId, distribution = 0, rates = Round.binaryRound, active = true),
          Seq(y.getId))
        val r = roundOf(contestId, "Joined's")
        assign(r, j)
        vote(r, j, image().pageId, 1)
        val rebalance =
          new RoundRebalanceService(TestRoundServices.inlineScheduler(new RoundRebalanceHandler(Configuration())))
        val h = new TestJoin(new RecordingMail)
        @volatile var outcomes = Seq.empty[RoundRebalanceService.Outcome]
        h.atRound = Some(_ => {
          val fresh = Round.findById(open.getId).get
          outcomes = Seq(k, j).map(u => rebalance.add(fresh, u.getId, admin, rebalance.preview(fresh, 0L).signature))
        })
        startedJob(serviceStart(h, root, Some(contestId), k, j)._1).status === JobStatus.Done
        outcomes.collect { case RoundRebalanceService.Refused(e) => e.key } ===
          Seq(RoundRebalanceHandler.JoiningKey, RoundRebalanceHandler.JoiningKey)
        roundUsers(open.getId).map(_._1) === Seq(y.getId)
      }
    }
  }

  "merges and collisions (J1, the review)" should {

    "fail a round whose merge pair the kept account rated mid-join, writing nothing there; root abandons it" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, admin = false, named = true, root = true, jurors = Seq("K", "J"))
        val (root, k, j) = (ac.root, ac.juror("K"), ac.juror("J"))
        val (contestId, otherId) = (ac.contests(0).getId, ac.contests(1).getId)
        // round 1, moved before the failure, is in the other contest, where only J is a member (a juror)
        UserContestJdbc.createMembership(j.getId, otherId, "jury")
        val (r1, r2) = (roundOf(otherId, "One"), roundOf(contestId, "Two"))
        assign(r1, j); assign(r2, k, j)
        val p1 = image().pageId
        val p2 = image().pageId
        vote(r1, j, p1, 1)
        vote(r2, k, p2, 0); vote(r2, j, p2, 1)
        val h = new TestJoin(new RecordingMail)
        // during round 1's step the kept account rates its assignment in round 2: two votes now
        h.atRound = Some(roundId => if (roundId == r1.getId) TestData.rateVote(p2, k.getId, r2.getId, -1)(AutoSession))
        val failed = startedJob(serviceStart(h, root, Some(contestId), k, j)._1)
        failed.status === JobStatus.Failed
        failed.failure.map(_.key) === Some(AccountJoinHandler.CollisionKey)
        rows("vote", r1.getId) === Seq((p1, k.getId, 1))
        rows("vote", r2.getId) === Seq((p2, k.getId, -1), (p2, j.getId, 1)).sortBy(_._2)
        // after a round step: no Cancel; an admin can't abandon, root can
        val admin = person("Admin", Unique.email("admin"), Some(contestId), "admin")
        status(route(app,
          FakeRequest(POST, s"/admin/accounts/join/${failed.id}/abandon")
            .withSession(sessionFor(admin, Some(contestId)): _*))
          .get) === FORBIDDEN
        val (abandoned, log) = accountLog(LogCapture.ids(accounts = Seq(k.getId, j.getId))) {
          val r = route(app,
            FakeRequest(POST, s"/admin/accounts/join/${failed.id}/abandon")
              .withSession(sessionFor(root, None): _*))
            .get
          status(r)
          r
        }
        status(abandoned) === SEE_OTHER
        JobJdbc.findById(failed.id).get.status === JobStatus.Cancelled
        AccountJoinJdbc.joining(Seq(k.getId, j.getId)) must beEmpty
        stored(j).deletedAt must beNone
        rows("vote", r1.getId) === Seq((p1, k.getId, 1))
        Seq(k, j).forall(u =>
          AccountChangeJdbc.findByUser(u.getId, None, 10)
            .exists(c =>
              c.field == AccountChangeJdbc.AccountJoined && c.comment.exists(_.startsWith("abandoned")))) must beTrue
        log.exists(l =>
          l.startsWith(s"account_join_abandoned jobId=${failed.id}") && l.endsWith(
            s"contestsMerged=$otherId")) must beTrue
        // the kept account votes what it now holds: J's membership of round 1's contest, logged
        UserContestJdbc.find(k.getId, otherId).map(_.role) === Some("jury")
        UserContestJdbc.find(j.getId, otherId).map(_.role) === Some("jury")
        AccountChangeJdbc.findByUser(k.getId, Some(otherId), 10).exists(c =>
          c.field == AccountChangeJdbc.Role &&
            c.newValue.contains("jury") && c.comment.exists(_.contains("abandoned join"))) must beTrue
        // a second abandon: refused (not failed any more)
        AccountJoin.abandon(root, failed.id) === Left(AccountJoin.AbandonRefused("account.join.abandon.not.failed"))
      }
    }
  }
}
