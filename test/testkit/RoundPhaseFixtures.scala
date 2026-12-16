package testkit

import controllers.Secured
import db.scalikejdbc._
import flow.Phase
import org.intracer.wmua.{ContestJury, Image}
import play.api.libs.json.Json
import scalikejdbc._
import services.TestRoundServices
import services.distribution.{RoundDistributionHandler, RoundRebalanceHandler}
import services.jobs.{JobJdbc, NewJob}

/** A contest with an account of each kind and a round in each phase (`flow.Phase`), made as the specs of the
  * round's states make them: for specs that hold what a round page offers to `flow.RoundActions`. For a spec with
  * the test database, its tables truncated before each example.
  *
  * What the rounds are not: a job here is a row, never run, so a round "being matched" has its files already
  * (a re-apply queued), and a round whose creation failed, was cancelled or did not finish has no file, no juror
  * and no vote row (a distribution that failed half-way leaves some). The admin who judges the rounds given out has
  * a row among their jurors and no files. A spec of a page whose content is the jury or the files of such a round
  * makes its own.
  */
trait RoundPhaseFixtures { self: TestDb =>

  /** The contest with its accounts: an admin; an admin who is a juror of every round given out; an organizer; two
    * jurors; root.
    */
  final case class PhaseContest(contest: ContestJury, admin: User, adminJuror: User, organizer: User, jurors: Seq[User],
      root: User) {
    def id: Long = contest.getId
  }

  /** A contest with 8 files in its category (1-4 small, 5-8 large) and its accounts. */
  def phaseContest(name: String = "WLM", country: String = "Ukraine"): PhaseContest = {
    val contest = contestDao.create(None, name, 2026, country)
    val tag = s"${name.toLowerCase}-${country.toLowerCase}"
    TestDb.setSource(contest.getId, Some(s"Category:$name images"))
    val first = 1000L * contest.getId
    val imgs = (1L to 8L).map(i =>
      if (i <= 4) Image(first + i, s"File:$tag $i.jpg", None, None, 1000, 800, Some(s"80-361-000$i"))
      else Image(first + i, s"File:$tag $i.jpg", None, None, 3000, 2000, Some(s"80-361-000$i")))
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
    def member(account: String, role: String) = {
      val email = s"$account.$tag@example.com"
      User.create(User(email, email, None, Set(role), Some(services.PasswordHasher.default.hash("secret")), contest.id))
    }
    val jurors = Seq("juror1", "juror2").map(member(_, "jury"))
    val root = User.findByEmail("root@example.com").headOption.getOrElse(
      User.create(User("root@example.com", "root@example.com", roles = Set(User.ROOT_ROLE), password = Some("hash"))))
    PhaseContest(contestDao.findById(contest.getId).get, member("admin", "admin"), member("adminjuror", "admin"),
      member("organizer", "organizer"), jurors, root)
  }

  private var rounds = 0

  private def stored(id: Long): Round = roundDao.findById(id).get

  /** Held in review with its files matched (its fill runs inline), no juror; `monuments`: its filter. */
  private def inReview(c: PhaseContest, monuments: Option[String] = None): Round = {
    rounds += 1
    val r = Round(None, 0, Some(s"Round $rounds"), c.id, active = true, monuments = monuments)
    stored(TestRoundServices.roundService().submit(r, Nil, None, review = true).round.getId)
  }

  /** Given out to the two jurors and open; the admin juror judges it too (a row of its jurors, no files). */
  private def open(c: PhaseContest): Round = {
    val r = inReview(c)
    TestRoundServices.roundService().distributeReviewed(r.getId, c.admin.id, jurors = Some(c.jurors.flatMap(_.id)))
    r.addUsers(Seq(RoundUser(r.getId, c.adminJuror.getId, "jury", active = true)))
    stored(r.getId)
  }

  private def stopped(c: PhaseContest): Round = {
    val r = open(c)
    Round.setActiveOutcome(r.getId, active = false, c.admin.id)
    stored(r.getId)
  }

  /** A job of the round's key, never run here: queued, or ended with `status`. */
  def job(c: PhaseContest, r: Round, kind: String, status: Option[String], params: (String, Json.JsValueWrapper)*): Long =
    DB.autoCommit { implicit s =>
      val id = JobJdbc.insert(NewJob(kind, c.contest.id, Some(RoundDistributionHandler.SubjectType), r.id,
        Some(RoundDistributionHandler.dedupeKey(r.getId)), params = Json.obj(params: _*), createdBy = c.admin.id), owner = None)
      status.foreach(st => sql"UPDATE job SET status = $st WHERE id = $id".update())
      id
    }

  private val Reapply: Seq[(String, Json.JsValueWrapper)] =
    Seq("mode" -> RoundDistributionHandler.Mode.Fill, "fromReview" -> true, "reapply" -> true)

  /** Being created outside review: `status` draft or cancelled, its fill ended `jobStatus` (None: no job), meant to
    * be held in review after it.
    */
  private def creating(c: PhaseContest, status: String, jobStatus: Option[String]): Round = {
    rounds += 1
    val r = roundDao.create(Round(None, rounds, Some(s"Round $rounds"), c.id, distribution = 0, active = false,
      distributing = true, status = Some(status)))
    jobStatus.foreach(st => job(c, r, RoundDistributionHandler.Kind, Some(st), "roundId" -> r.getId,
      "mode" -> RoundDistributionHandler.Mode.Fill, "distributeAfter" -> false, "completingCreation" -> true))
    stored(r.getId)
  }

  /** Frozen once, as a job's first step leaves it. */
  private def freeze(r: Round): Unit =
    DB.localTx { implicit s => Round.lock(Seq(r.getId)); Round.freeze(Seq(r.getId)) }

  /** Frozen by the job `id`, as its first step leaves both: the round frozen, and listed in the job's state. */
  private def frozenBy(id: Long, r: Round): Unit = {
    DB.autoCommit { implicit s => sql"UPDATE job SET state = ${Json.stringify(Json.obj("frozen" -> Seq(r.getId)))} WHERE id = $id".update() }
    freeze(r)
  }

  /** Held by a juror's add of its own. */
  private def held(c: PhaseContest, r: Round): Round = {
    frozenBy(job(c, r, RoundRebalanceHandler.Kind, None, "add" -> c.jurors.head.getId), r)
    stored(r.getId)
  }

  /** A round of the contest in `phase`. */
  def roundIn(c: PhaseContest, phase: Phase): Round = phase match {
    case Phase.Ready   => inReview(c)
    case Phase.NoFiles => inReview(c, monuments = Some("99-999-9999"))
    case Phase.Matching =>
      val r = inReview(c)
      job(c, r, RoundDistributionHandler.Kind, None, Reapply: _*)
      stored(r.getId)
    case Phase.Unfinished =>
      val r = inReview(c)
      job(c, r, RoundDistributionHandler.Kind, Some("failed"), Reapply: _*)
      stored(r.getId)
    case Phase.Distributing =>
      // the review's Distribute, queued: the round still in review, its jurors chosen, no file given out yet
      val r = inReview(c)
      r.addUsers(c.jurors.map(j => RoundUser(r.getId, j.getId, "jury", active = true)))
      job(c, r, RoundDistributionHandler.Kind, None, "roundId" -> r.getId, "mode" -> RoundDistributionHandler.Mode.Distribute,
        "completingCreation" -> true)
      stored(r.getId)
    case Phase.CreationFailed     => creating(c, Round.Status.Draft, Some("failed"))
    case Phase.CreationCancelled  => creating(c, Round.Status.Cancelled, Some("cancelled"))
    case Phase.CreationIncomplete => creating(c, Round.Status.Draft, None)
    case Phase.Open               => open(c)
    case Phase.Stopped            => stopped(c)
    case Phase.HeldOpen           => held(c, open(c))
    case Phase.HeldStopped        => held(c, stopped(c))
    case Phase.FrozenForOther =>
      // a next round being created reads it: that round's job lists it among those it froze
      val r    = open(c)
      rounds += 1
      val next = stored(roundDao.create(Round(None, rounds, Some(s"Round $rounds"), c.id, distribution = 0, active = false,
        distributing = true, status = Some(Round.Status.Draft), previous = Some(r.getId.toString))).getId)
      frozenBy(job(c, next, RoundDistributionHandler.Kind, None, "roundId" -> next.getId,
        "mode" -> RoundDistributionHandler.Mode.Distribute), r)
      stored(r.getId)
    case Phase.LeftFrozen =>
      val r = open(c)
      freeze(r)
      stored(r.getId)
  }

  /** A source preview of `r`, queued (never run here): its page shows the job's progress. */
  def previewJob(c: PhaseContest, r: Round): Long = DB.autoCommit { implicit s =>
    JobJdbc.insert(NewJob(services.distribution.SourcePreview.Kind, c.contest.id, Some(services.distribution.SourcePreview.SubjectType),
      r.id, Some(services.distribution.SourcePreview.dedupeKey(r.getId)), createdBy = c.admin.id), owner = None)
  }

  /** A list version of `r`'s source with no line (`round_source`, V117): Matching files' List lines tab opens, empty. */
  def listVersion(c: PhaseContest, r: Round): Long = DB.autoCommit { implicit s =>
    sql"""INSERT INTO round_source (round_id, contest_id, checked_by, mode)
      VALUES (${r.getId}, ${c.id}, ${c.admin.getId}, 'list')""".updateAndReturnGeneratedKey()
  }

  /** The user as a session in `contestId` has them ([[Secured.sessionUser]]): with their memberships and series reach. */
  def sessionOf(user: User, contestId: Long): User =
    Secured.withSeries(User.findById(user.getId).get, Some(contestId.toString))
}
