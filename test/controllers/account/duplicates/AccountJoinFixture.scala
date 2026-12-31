package controllers
package account.duplicates

import db.scalikejdbc._
import play.api.Application
import play.api.i18n.MessagesApi
import scalikejdbc._
import services.jobs.{Job, JobJdbc, JobScheduler}
import services.{AccountJoin, AccountJoinHandler, AccountJoinMail, TestRoundServices}
import testkit.{AccountTestSupport, AppDbSpecBase, RecordingMail, TestData, Unique}
import ua.org.wikimedia.wlx.jury.{Image, Vote}

/** What [[AccountJoinSpec]] and [[AccountJoinLockSpec]] share: the example's files, rounds, assignments and votes,
  * their rows read back by round, and a join started through the service on an inline scheduler.
  */
trait AccountJoinFixture { this: AppDbSpecBase with AccountTestSupport =>

  protected def stored(u: User): User = User.findById(u.getId).get

  protected def image(): Image = {
    val page = Unique.pageIds(1).head
    val i = Image(page, s"File:Join$page.jpg", None, None, 640, 480, None)
    TestData.insertImages(Seq(i))
    i
  }

  protected def roundOf(contestId: Long, name: String = "R", rates: Rates = Round.binaryRound): Round =
    TestData.insertRound(Round(None, 1, Some(name), contestId, rates = rates, active = true))

  protected def assign(round: Round, users: User*): Unit =
    TestData.addRoundUsers(round, users.map(u => RoundUser(round.getId, u.getId, "jury", active = true)))

  protected def vote(round: Round, user: User, pageId: Long, rate: Int): Long = {
    TestData.insertVotes(Seq(Vote(pageId, user.getId, round.getId, rate)))
    VoteJdbc.findBy(pageId, user.getId, round.getId).get.getId
  }

  protected def rows(table: String, roundId: Long): Seq[(Long, Long, Int)] = {
    val t = SQLSyntax.createUnsafely(table)
    sql"SELECT page_id, jury_id, rate FROM $t WHERE round_id = $roundId ORDER BY page_id, jury_id"
      .map(rs => (rs.long(1), rs.long(2), rs.int(3))).list()
  }

  protected def roundUsers(roundId: Long): Seq[(Long, Boolean)] =
    sql"SELECT user_id, active FROM round_user WHERE round_id = $roundId ORDER BY user_id"
      .map(rs => rs.long(1) -> rs.boolean(2)).list()

  protected def serviceStart(h: AccountJoinHandler, by: User, contestId: Option[Long], kept: User, joined: User,
      notify: Boolean = false): (AccountJoin.Outcome, JobScheduler) = {
    val jobs = TestRoundServices.inlineScheduler(h)
    val loadedBy = User.withMemberships(Seq(stored(by))).head
    val p = AccountJoin.preview(loadedBy, stored(kept), stored(joined), contestId)
    (AccountJoin.start(loadedBy, contestId, kept.getId, joined.getId, p.signature, notify, jobs), jobs)
  }

  protected def startedJob(outcome: AccountJoin.Outcome): Job = outcome match {
    case AccountJoin.Started(job) => JobJdbc.findById(job.id).get
    case other                    => sys.error(s"not started: $other")
  }

  /** The join's handler, with a recording mailer. */
  protected def joinHandler(mail: RecordingMail)(implicit app: Application): AccountJoinHandler =
    new AccountJoinHandler(new AccountJoinMail(userService(mail), app.injector.instanceOf[MessagesApi]))
}
