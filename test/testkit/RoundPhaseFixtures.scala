package testkit

import controllers.Secured
import db.scalikejdbc._
import flow.Phase
import org.intracer.wmua.{ContestJury, Image}
import play.api.libs.json.Json
import scalikejdbc._
import services.TestRoundServices
import services.distribution.SourcePreview
import services.distribution.{RoundDistributionHandler, RoundRebalanceHandler}
import services.jobs.{JobJdbc, NewJob}
import services.series.{ContestSeries, SeriesAdmins}
import testkit.RoundPhaseFixtures.Who
import testkit.TestData.addContestFiles

import java.util.concurrent.atomic.AtomicInteger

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

  /** The contest with its accounts: an admin; an admin who is a juror of every round given out; an organizer; the
    * jurors; root; and another contest with its admin, if asked for. An account [[phaseContest]] was asked not to make
    * is an error to read.
    */
  final case class PhaseContest(contest: ContestJury, admin: User, adminJurorAccount: Option[User],
      organizerAccount: Option[User], jurors: Seq[User], rootAccount: Option[User], otherContest: Option[ContestJury],
      otherAdminAccount: Option[User]) {
    def id: Long = contest.getId
    def adminJuror: User = adminJurorAccount.getOrElse(sys.error("phaseContest(adminJuror = false)"))
    def organizer: User = organizerAccount.getOrElse(sys.error("phaseContest(organizer = false)"))
    def root: User = rootAccount.getOrElse(sys.error("phaseContest(root = false)"))
    def other: ContestJury = otherContest.getOrElse(sys.error("phaseContest() has another contest only with other"))
    def otherAdmin: User = otherAdminAccount.getOrElse(sys.error("phaseContest() has another contest only with other"))
  }

  /** A contest with files in its category and its accounts, by default 8 files (1-4 small, 5-8 large), two jurors,
    * root, then its admin, the admin who judges and its organizer.
    *
    *  - `files`, `smallFiles`: how many files (under 1000), the first `smallFiles` of them 1000×800, the rest
    *    3000×2000, the n-th of page id `1000 × contest id + n`, from the id the database assigned (so no other
    *    example's; the specs of its files compute them so), titled `File:<tag> <n>.jpg`;
    *  - the emails `<account>.<tag>@example.com`, the tag the contest's name and country with a suffix no other
    *    call has (`wlm-ukraine-<n>`), and root one of its own at `root.<tag>@example.com` (testing practices §1.9a);
    *  - `plain`: as the round form's specs not moved yet make theirs: the files numbered from 1
    *    (`File:Image1.jpg`), the emails fixed (`admin@example.com`, root `root@example.com`, made once), the
    *    organizer made before the admin;
    *  - `jurors`: how many (`juror1`, `juror2`, …); `organizer`, `adminJuror`, `root`: whether to make them;
    *  - `other`: another contest (name, country), made right after this one, and its admin (`other-admin`), made last.
    */
  def phaseContest(name: String = "WLM", country: String = "Ukraine", files: Int = 8, smallFiles: Int = 4,
      plain: Boolean = false, jurors: Int = 2, organizer: Boolean = true, adminJuror: Boolean = true,
      root: Boolean = true, other: Option[(String, String)] = None)(implicit session: DBSession): PhaseContest = {
    val contest = TestData.insertContest(None, name, 2026, country)
    val otherContest = other.map { case (otherName, otherCountry) =>
      TestData.insertContest(None, otherName, 2026, otherCountry)
    }
    val tag = s"${name.toLowerCase}-${country.toLowerCase}${Unique.tag()}"
    TestDb.setSource(contest.getId, Some(s"Category:$name images"))
    require(files < 1000, s"files $files: the page ids of the next contest's")
    val first = if (plain) 0L else 1000L * contest.getId
    val imgs = (1L to files.toLong).map { i =>
      val file = if (plain) s"File:Image$i.jpg" else s"File:$tag $i.jpg"
      if (i <= smallFiles) Image(first + i, file, None, None, 1000, 800, Some(s"80-361-000$i"))
      else Image(first + i, file, None, None, 3000, 2000, Some(s"80-361-000$i"))
    }
    addContestFiles(contest.getId, imgs)
    def member(account: String, role: String, in: ContestJury = contest) = {
      val email = if (plain) s"$account@example.com" else s"$account.$tag@example.com"
      TestData.createAccount(User(email, email, None, Set(role), Some(TestPasswords.secretHash), in.id))
    }
    val jurorAccounts = (1 to jurors).map(i => member(s"juror$i", "jury"))
    val rootEmail = if (plain) "root@example.com" else s"root.$tag@example.com"
    def newRoot = TestData.createAccount(User(rootEmail, rootEmail, roles = Set(User.ROOT_ROLE), password = Some("hash")))
    // the plain contest's root is shared by the example's contests; any other is the contest's own
    val rootAccount =
      Option.when(root)(if (plain) User.findByEmail(rootEmail).headOption.getOrElse(newRoot) else newRoot)
    val (admin, adminJurorAccount, organizerAccount) =
      if (plain) {
        val organizerAccount = Option.when(organizer)(member("organizer", "organizer"))
        val admin = member("admin", "admin")
        (admin, Option.when(adminJuror)(member("adminjuror", "admin")), organizerAccount)
      } else {
        val admin = member("admin", "admin")
        val adminJurorAccount = Option.when(adminJuror)(member("adminjuror", "admin"))
        (admin, adminJurorAccount, Option.when(organizer)(member("organizer", "organizer")))
      }
    val otherAdmin = otherContest.map(member("other-admin", "admin", _))
    PhaseContest(contestDao.findById(contest.getId).get, admin, adminJurorAccount, organizerAccount, jurorAccounts,
      rootAccount, otherContest, otherAdmin)
  }

  /** The viewers of a phase contest's rounds ([[viewers]]), each as a request has them. */
  final case class Viewers(admin: Who, root: Who, organizer: Who, juror: Who, adminJuror: Who,
      private val series: Option[(Who, Who)], otherAdmin: Who, inactive: Who, signedOut: Who, other: PhaseContest) {
    def seriesAdmin: Who = series.fold(sys.error("viewers(c, series = false)"))(_._1)
    def seriesOrganizer: Who = series.fold(sys.error("viewers(c, series = false)"))(_._2)
    def all: Seq[Who] = Seq(admin, root, organizer, juror, adminJuror) ++ series.toSeq.flatMap(s => Seq(s._1, s._2)) ++
      Seq(otherAdmin, inactive, signedOut)
    def staff: Set[Who] = Set(admin, root, organizer, adminJuror) ++ series.toSeq.flatMap(s => Seq(s._1, s._2))
  }

  /** The viewers of `c`'s rounds, made in this order: another contest ("WLE", Nepal) whose admin is one; with
    * `series`, a series of `c` and two members of it without a row of `c` ([[seriesAccounts]]); a former admin of `c`
    * whose membership is inactive (the edit form's "no role"). With `c`'s admin, root, organizer, first juror and the
    * admin who judges, and the signed out. Each session in `c`, the other contest's admin's in theirs.
    */
  def viewers(c: PhaseContest, series: Boolean = true)(implicit session: DBSession): Viewers = {
    val other = phaseContest("WLE", "Nepal")
    val grantees = Option.when(series)(seriesAccounts(c))
    val formerEmail = Unique.email("former-admin")
    val former =
      TestData.createAccount(User(formerEmail, formerEmail, None, Set(User.ADMIN_ROLE), Some("hash"), c.contest.id))
    TestData.setRole(former.getId, c.id, User.NO_ROLE)
    def in(name: String, u: User) = Who(name, Some(u), Some(c.id))
    Viewers(in("admin", c.admin), in("root", c.root), in("organizer", c.organizer), in("juror", c.jurors.head),
      in("admin-juror", c.adminJuror),
      grantees.map { case (admin, organizer) => (in("series-admin", admin), in("series-organizer", organizer)) },
      Who("other-admin", Some(other.admin), Some(other.id)), in("inactive", former), Who("signed-out", None, None),
      other)
  }

  /** Two members of `c`'s series (made for it) without a row of `c`: one whose grant reaches `c` as its admin (from
    * `c`'s year on), one whose grant starts the year after, reaching it as its organizer.
    */
  def seriesAccounts(c: PhaseContest): (User, User) = {
    val series = inSeries(c)
    (granted(c, series, "series-admin", c.contest.year), granted(c, series, "series-organizer", c.contest.year + 1))
  }

  /** The first of [[seriesAccounts]] alone, without the series organizer: `c` in a series made for it, and a member
    * of it without a row of `c` whose grant reaches `c` as its admin (from `c`'s year on). Each call makes its own series and account, so a spec calls it, or
    * [[seriesAccounts]], once per contest.
    */
  def seriesAdmin(c: PhaseContest): User = granted(c, inSeries(c), "series-admin", c.contest.year)

  /** A series made for `c` (by its root), with `c` in it, named `Ukraine <n>` (a live series' name is unique). */
  private def inSeries(c: PhaseContest): Long = {
    val series =
      ContestSeries.createSeriesTx(Unique.name("Ukraine"), Some("wlm"), Some("Ukraine"), None,
        c.root.getId).toOption.get
    require(ContestSeries.setSeries(c.id, Some(series), c.root.getId, None).isRight, "the contest in the series")
    series
  }

  /** `<account>-<n>@example.com` ([[Unique.email]]), granted the series from `fromYear`: a member of a contest of the
    * series when granted (the grant's rule), then no longer.
    */
  private def granted(c: PhaseContest, series: Long, account: String, fromYear: Int): User = {
    val email = Unique.email(account)
    val u =
      TestData.createAccount(User(email, email, None, Set(User.ORG_COM_ROLES.head), Some("hash"), c.contest.id))
    require(SeriesAdmins.grant(c.root, series, u.getId, Some(fromYear), None).isRight, s"the grant from $fromYear")
    TestData.removeMembership(u.getId, c.id)
    u
  }

  /** Two outsiders of `c`'s rounds, made with another contest ("WLE", Nepal, a [[phaseContest]]): that contest's
    * admin, a member of that contest only; and its admin who judges, an admin there whose membership of `c` has the role "no"
    * (`AuthzCast.Inactive.NoRoleHere(admin)`): refused in `c` for the inactive membership, not for having none.
    */
  final case class Outsiders(otherAdmin: User, inactiveHere: User, other: PhaseContest)

  /** [[Outsiders]] of `c`, made in this order: the other contest with its accounts, then the inactive membership. */
  def outsiders(c: PhaseContest)(implicit session: DBSession): Outsiders = {
    val other = phaseContest("WLE", "Nepal")
    TestData.addMembership(other.adminJuror.getId, c.id, User.NO_ROLE)
    Outsiders(other.admin, other.adminJuror, other)
  }

  /** The rounds' numbers in their names: a counter of the spec's, safe when its examples run at once. */
  private val rounds = new AtomicInteger(0)

  private def stored(id: Long): Round = roundDao.findById(id).get

  /** Held in review with its files matched (its fill runs inline), no juror; `monuments`: its filter. */
  private def inReview(c: PhaseContest, monuments: Option[String] = None): Round = {
    val r = Round(None, 0, Some(s"Round ${rounds.incrementAndGet()}"), c.id, active = true, monuments = monuments)
    stored(TestRoundServices.roundService().submit(r, Nil, None, review = true).round.getId)
  }

  /** Given out to the two jurors and open; the admin juror judges it too (a row of its jurors, no files). */
  private def open(c: PhaseContest): Round = {
    val r = inReview(c)
    TestRoundServices.roundService().distributeReviewed(r.getId, c.admin.id, jurors = Some(c.jurors.flatMap(_.id)))
    TestData.addRoundUsers(r, Seq(RoundUser(r.getId, c.adminJuror.getId, "jury", active = true)))
    stored(r.getId)
  }

  private def stopped(c: PhaseContest): Round = {
    val r = open(c)
    Round.setActiveOutcome(r.getId, active = false, c.admin.id)
    stored(r.getId)
  }

  /** A job of the round's key, never run here: queued, or ended with `status`. */
  def job(c: PhaseContest, r: Round, kind: String, status: Option[String], params: (String, Json.JsValueWrapper)*)
      : Long =
    DB.autoCommit { implicit s =>
      val id = JobJdbc.insert(
        NewJob(kind, c.contest.id, Some(RoundDistributionHandler.SubjectType), r.id,
          Some(RoundDistributionHandler.dedupeKey(r.getId)), params = Json.obj(params: _*), createdBy = c.admin.id),
        owner = None)
      status.foreach(st => sql"UPDATE job SET status = $st WHERE id = $id".update())
      id
    }

  private val Reapply: Seq[(String, Json.JsValueWrapper)] =
    Seq("mode" -> RoundDistributionHandler.Mode.Fill, "fromReview" -> true, "reapply" -> true)

  /** Being created outside review: `status` draft or cancelled, its fill ended `jobStatus` (None: no job), meant to
    * be held in review after it.
    */
  private def creating(c: PhaseContest, status: String, jobStatus: Option[String]): Round = {
    val number = rounds.incrementAndGet()
    val r = TestData.insertRound(Round(None, number, Some(s"Round $number"), c.id, distribution = 0, active = false,
      distributing = true, status = Some(status)))
    jobStatus.foreach(st =>
      job(c, r, RoundDistributionHandler.Kind, Some(st), "roundId" -> r.getId,
        "mode" -> RoundDistributionHandler.Mode.Fill, "distributeAfter" -> false, "completingCreation" -> true))
    stored(r.getId)
  }

  /** Frozen once, as a job's first step leaves it. */
  private def freeze(r: Round): Unit =
    DB.localTx { implicit s => Round.lock(Seq(r.getId)); Round.freeze(Seq(r.getId)) }

  /** Frozen by the job `id`, as its first step leaves both: the round frozen, and listed in the job's state. */
  private def frozenBy(id: Long, r: Round): Unit = {
    DB.autoCommit { implicit s =>
      sql"UPDATE job SET state = ${Json.stringify(Json.obj("frozen" -> Seq(r.getId)))} WHERE id = $id".update()
    }
    freeze(r)
  }

  /** Held by a juror's add of its own. */
  private def held(c: PhaseContest, r: Round): Round = {
    frozenBy(job(c, r, RoundRebalanceHandler.Kind, None, "add" -> c.jurors.head.getId), r)
    stored(r.getId)
  }

  /** A round of the contest in `phase`. */
  def roundIn(c: PhaseContest, phase: Phase): Round = phase match {
    case Phase.Ready    => inReview(c)
    case Phase.NoFiles  => inReview(c, monuments = Some("99-999-9999"))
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
      TestData.addRoundUsers(r, c.jurors.map(j => RoundUser(r.getId, j.getId, "jury", active = true)))
      job(c, r, RoundDistributionHandler.Kind, None, "roundId" -> r.getId,
        "mode" -> RoundDistributionHandler.Mode.Distribute,
        "completingCreation" -> true)
      stored(r.getId)
    case Phase.CreationFailed     => creating(c, Round.Status.Draft, Some("failed"))
    case Phase.CreationCancelled  => creating(c, Round.Status.Cancelled, Some("cancelled"))
    case Phase.CreationIncomplete => creating(c, Round.Status.Draft, None)
    case Phase.Open               => open(c)
    case Phase.Stopped            => stopped(c)
    case Phase.HeldOpen           => held(c, open(c))
    case Phase.HeldStopped        => held(c, stopped(c))
    case Phase.FrozenForOther     =>
      // a next round being created reads it: that round's job lists it among those it froze
      val r = open(c)
      val number = rounds.incrementAndGet()
      val next = stored(TestData.insertRound(Round(None, number, Some(s"Round $number"), c.id, distribution = 0,
        active = false,
        distributing = true, status = Some(Round.Status.Draft),
        previous = Some(r.getId.toString)))
        .getId)
      frozenBy(
        job(c, next, RoundDistributionHandler.Kind, None, "roundId" -> next.getId,
          "mode" -> RoundDistributionHandler.Mode.Distribute),
        r)
      stored(r.getId)
    case Phase.LeftFrozen =>
      val r = open(c)
      freeze(r)
      stored(r.getId)
  }

  /** A source preview of `r`, queued (never run here): its page shows the job's progress. */
  def previewJob(c: PhaseContest, r: Round): Long = DB.autoCommit { implicit s =>
    JobJdbc.insert(
      NewJob(SourcePreview.Kind, c.contest.id,
        Some(SourcePreview.SubjectType),
        r.id, Some(SourcePreview.dedupeKey(r.getId)), createdBy = c.admin.id),
      owner = None)
  }

  /** A list version of `r`'s source with no line (`round_source`, V117): Matching files' List lines tab opens, empty. */
  def listVersion(c: PhaseContest, r: Round): Long = DB.autoCommit { implicit s =>
    sql"""INSERT INTO round_source (round_id, contest_id, checked_by, mode)
      VALUES (${r.getId}, ${c.id}, ${c.admin.getId}, 'list')""".updateAndReturnGeneratedKey()
  }

  /** The user as a session in `contestId` has them ([[Secured.sessionUser]]): with their memberships and series reach. */
  def sessionOf(user: User, contestId: Long)(implicit session: DBSession): User =
    Secured.withSeries(User.findById(user.getId).get, Some(contestId.toString))
}

object RoundPhaseFixtures {

  /** An account as a request has it: signed in as `user` (None: signed out), the session's contest `current`. */
  final case class Who(name: String, user: Option[User], current: Option[Long])
}
