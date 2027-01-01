package testkit

import controllers.Greeting
import db.scalikejdbc.{
  ApiTokenScope,
  CategoryJdbc,
  CategoryLinkJdbc,
  ContestJuryJdbc,
  ImageJdbc,
  PoolTxRunner,
  Rates,
  Round,
  RoundUser,
  SpecSessions,
  User,
  UserContestJdbc,
  VoteJdbc,
  WriteTx
}
import db.scalikejdbc.{MonumentJdbc, RoundImageJdbc}
import org.scalawiki.wlx.dto.Monument
import scalikejdbc.{AutoSession, DB, DBSession, scalikejdbcSQLInterpolationImplicitDef}
import services.{AccountTokenService, ApiTokenService, ImageService}
import ua.org.wikimedia.wlx.jury.CategoryLink
import ua.org.wikimedia.wlx.jury.{Comment, CommentJdbc, ContestJury, Image, Vote}

import java.time.{LocalDate, ZonedDateTime}

/** One-line builders of a spec's data, written through the DAOs, so that a fixture reads as its scenario (who, which
  * files, which votes and comments) rather than as the rows it writes:
  *
  * {{{
  * import testkit.TestData._
  * val a = createContest()
  * val round = createRound(a, 2, "Round 2")
  * val juror = createUser("Juror 1", "jury", a.id)
  * val images = newFiles(8)(n => s"12-345-$n")
  * addJurors(round, juror)
  * saveVotes(votes(round, juror, images.take(3), 1, 0, -1))
  * addComment(juror, round, 1, "one by juror 1")
  * }}}
  *
  * Each builder writes in the caller's session (`AutoSession` by default), so a rollback spec (`AutoRollbackDb`)
  * that passes its session has the rows rolled back with its own. A spec's own setup stays where it is the spec's
  * subject (a raw row a migration must read, a state no DAO writes). The spec bases and `RoundPhaseFixtures` (a
  * round in each phase) are beside it.
  *
  * Ids are the database's: a builder returns what it inserted, with the id its insert returned, and the spec passes
  * that on. Emails and Commons page ids a builder picks are its example's own ([[Unique]]; testing practices §1.9a).
  */
object TestData {

  /** A contest, by default "WLM" of 2026 in Ukraine (a national contest with regions). */
  def createContest(name: String = "WLM", year: Int = 2026, country: String = "Ukraine")(implicit session: DBSession =
        AutoSession): ContestJury =
    insertContest(name, year, country)

  /** A contest inserted as given ([[ContestJuryJdbc.create]]), with the id the database assigns, in the caller's
    * session, else the auto session. It takes no id: a fixture has no path to a contest of an id it picks (testing
    * practices §1.9a).
    */
  def insertContest(name: String, year: Int, country: String, images: Option[String] = None,
      categoryId: Option[Long] = None, monumentIdTemplate: Option[String] = None, campaign: Option[String] = None)(
      implicit session: DBSession = AutoSession): ContestJury =
    ContestJuryJdbc.create(None, name, year, country, images, categoryId, monumentIdTemplate, campaign)

  /** Contests inserted as given, in one batch ([[ContestJuryJdbc.batchInsert]]), in the caller's session, else the auto
    * session: without ids, which the database assigns (testing practices §1.9a); a contest with an id fails.
    */
  def insertContests(contests: Seq[ContestJury])(implicit session: DBSession = AutoSession): Seq[Int] = {
    require(contests.forall(_.id.isEmpty), "contests without ids: the database assigns them (testing practices §1.9a)")
    ContestJuryJdbc.batchInsert(contests)
  }

  /** The contest's eligible upload period and timezone ([[ContestJuryJdbc.setUploadPeriod]]), in the caller's session,
    * else the auto session.
    */
  def setUploadPeriod(contestId: Long, firstDay: Option[LocalDate], lastDay: Option[LocalDate],
      timezone: String)(implicit session: DBSession = AutoSession): Boolean =
    ContestJuryJdbc.setUploadPeriod(contestId, firstDay, lastDay, timezone)

  /** The contest's source of files, the text only ([[ContestJuryJdbc.setImagesSource]]), in the caller's session, else
    * the auto session.
    */
  def setContestSource(contestId: Long, images: Option[String])(implicit session: DBSession = AutoSession): Int =
    ContestJuryJdbc.setImagesSource(contestId, images)

  /** The contest's category, its list of files ([[ContestJuryJdbc.setCategory]]), in the caller's session, else the
    * auto session.
    */
  def setContestCategory(contestId: Long, categoryId: Long)(implicit session: DBSession = AutoSession): Int =
    ContestJuryJdbc.setCategory(contestId, categoryId)

  /** The contest's greeting of new jurors ([[ContestJuryJdbc.updateGreeting]]), in the caller's session, else the auto
    * session.
    */
  def setGreeting(contestId: Long, greeting: Greeting)(implicit session: DBSession = AutoSession): Int =
    ContestJuryJdbc.updateGreeting(contestId, greeting)

  /** The contest's row deleted ([[ContestJuryJdbc.deleteContest]]), in the caller's session, else the auto session. */
  def deleteContest(contestId: Long)(implicit session: DBSession = AutoSession): Unit =
    ContestJuryJdbc.deleteContest(contestId)

  /** An account for a spec's setup outside a transaction, with a password hash or without
    * ([[User.createWithHash]]): committed at once, in a quiet auto-commit session of its own
    * ([[db.scalikejdbc.TxRunner.quiet]]), as `User.create`'s former default session did. A spec in a
    * session of its own takes [[createAccountIn]].
    */
  def createAccount(user: User): User = PoolTxRunner.quiet.autoCommit(implicit q => User.createWithHash(user))

  /** An account in the caller's session, as `User.create` did with its former default: the auto
    * session commits it at once as [[createAccount]] (quiet); a spec's own session (a rollback
    * example's) runs the insert itself, through [[User.createWithHash]] when there is a hash
    * ([[db.scalikejdbc.SpecSessions]]), else [[User.create]].
    */
  def createAccountIn(user: User)(implicit session: DBSession): User =
    session match {
      case AutoSession                    => createAccount(user)
      case own if user.password.isDefined => User.createWithHash(user)(SpecSessions.asQuiet(own))
      case own                            => User.create(user)(own)
    }

  /** An account with a password hash, roles and a contest, committed as [[createAccount]]: created now. */
  def createAccount(fullname: String, email: String, passwordHash: String, roles: Set[String],
      contestId: Option[Long]): User =
    createAccount(fullname, email, passwordHash, roles, contestId, None, Some(ZonedDateTime.now))

  /** The same, with a language. */
  def createAccount(fullname: String, email: String, passwordHash: String, roles: Set[String],
      contestId: Option[Long], lang: Option[String]): User =
    createAccount(fullname, email, passwordHash, roles, contestId, lang, Some(ZonedDateTime.now))

  /** The same, with a language and a creation time. */
  def createAccount(fullname: String, email: String, passwordHash: String, roles: Set[String],
      contestId: Option[Long], lang: Option[String], createdAt: Option[ZonedDateTime]): User =
    createAccount(User(fullname = fullname, email = email, password = Some(passwordHash), roles = roles,
      contestId = contestId, lang = lang, createdAt = createdAt))

  /** An account named `name`, without a password, with the role in the contest (if any); its email is the name in
    * lower case without spaces, with a suffix no other account has, at example.com ("Juror 1": `juror1-<n>@example.com`,
    * [[Unique.email]]).
    */
  def createUser(name: String, role: String, contestId: Option[Long], wikiAccount: Option[String] = None)(
      implicit session: DBSession = AutoSession): User =
    TestData.createAccountIn(User(name, Unique.email(name.toLowerCase.replace(" ", "")), None, Set(role),
      contestId = contestId, wikiAccount = wikiAccount))

  /** An account named by its email, with the password "secret", a member of the contest with the role. */
  def member(email: String, role: String, contestId: Long, wikiAccount: Option[String] = None)(
      implicit session: DBSession = AutoSession): User =
    TestData.createAccountIn(User(email, email, None, Set(role), Some(TestPasswords.secretHash), Some(contestId),
      wikiAccount = wikiAccount))

  /** An account named by its email, with no usable password, a member of each contest with its role. */
  def memberOf(email: String, memberships: (Long, String)*)(implicit session: DBSession = AutoSession): User = {
    val created = TestData.createAccountIn(User(email, email, None, Set.empty, Some("hash")))
    memberships.foreach { case (contest, role) => addMembership(created.getId, contest, role) }
    created
  }

  /** The account's membership of the contest with the role, for a spec's setup ([[UserContestJdbc.createMembership]]):
    * false, changing nothing, if already a member. In the caller's session (a spec's own transaction), else at once
    * in the auto session, as the DAO's former default did.
    */
  def addMembership(userId: Long, contestId: Long, role: String)(implicit session: DBSession = AutoSession): Boolean =
    UserContestJdbc.createMembership(userId, contestId, role)

  /** The membership's role set, or the membership made ([[UserContestJdbc.setMembership]]), as [[addMembership]]. */
  def setMembership(userId: Long, contestId: Long, role: String)(implicit session: DBSession = AutoSession): Unit =
    UserContestJdbc.setMembership(userId, contestId, role)

  /** The member's role changed ([[UserContestJdbc.updateRole]]), as [[addMembership]]. */
  def setRole(userId: Long, contestId: Long, role: String)(implicit session: DBSession = AutoSession): Unit =
    UserContestJdbc.updateRole(userId, contestId, role)

  /** The membership ended ([[UserContestJdbc.delete]]), as [[addMembership]]. */
  def removeMembership(userId: Long, contestId: Long)(implicit session: DBSession = AutoSession): Unit =
    UserContestJdbc.delete(userId, contestId)

  /** A link of the account for a spec's setup ([[AccountTokenService.create]]): its id and token. In the caller's
    * session (a spec's own transaction), else at once in the auto session, as the service's former default did.
    */
  def createLink(userId: Long, purpose: String, email: String, contestId: Option[Long] = None,
      role: Option[String] = None, createdBy: Option[Long] = None, shared: Boolean = false, unsent: Boolean = false,
      logCreated: Boolean = true)(implicit session: DBSession = AutoSession): (Long, String) =
    AccountTokenService.create(userId, purpose, email, contestId, role, createdBy, shared, unsent, logCreated)

  /** An API token of the user for a spec's setup ([[ApiTokenService.create]]): its value. As [[createLink]]. */
  def createApiToken(userId: Long, name: String, expiresInDays: Option[Int], createNonce: Option[String] = None,
      scope: ApiTokenScope = ApiTokenScope.Full)(implicit session: DBSession = AutoSession): String =
    ApiTokenService.create(userId, name, expiresInDays, createNonce, scope)

  /** A root account of its own (a new email each time, [[Unique.email]]). */
  def createRoot()(implicit session: DBSession = AutoSession): User =
    TestData.createAccountIn(
      User("Root", Unique.email("root", "example.org"), None, Set(User.ROOT_ROLE), isRoot = true))

  /** A round of the contest, open unless `active` is false, binary unless `rates` says otherwise. */
  def createRound(contest: ContestJury, number: Long, name: String, rates: Rates = Round.binaryRound,
      active: Boolean = true, specialNomination: Option[String] = None)(implicit session: DBSession =
        AutoSession): Round =
    insertRound(Round(None, number, Some(name), contest.getId, rates = rates, active = active,
      specialNomination = specialNomination))

  /** The round inserted as given ([[Round.create]]: its criteria too), in the caller's session, else the auto session. */
  def insertRound(round: Round)(implicit session: DBSession = AutoSession): Round =
    Round.create(round)

  /** The users as the round's active jurors. */
  def addJurors(round: Round, users: User*)(implicit session: DBSession = AutoSession): Unit = {
    val rows = users.map(u => RoundUser(round.getId, u.getId, "jury", active = true))
    session match {
      case AutoSession => addRoundUsers(round, rows) // in a transaction of its own
      case _           => round.addUsersIn(rows)
    }
  }

  /** The round's `round_user` rows, inserted in a transaction of their own (as `Round.addUsers` did). */
  def addRoundUsers(round: Round, users: Seq[RoundUser]): Unit =
    PoolTxRunner.localTx(implicit s => round.addUsersIn(users))

  /** Starts or stops the round, unguarded ([[Round.setActive]]), in the caller's session, else the auto session. */
  def setRoundActive(id: Long, active: Boolean)(implicit session: DBSession = AutoSession): Unit =
    Round.setActive(id, active)

  /** Starts or stops the juror on the round ([[RoundUser.setActive]]), in the caller's session, else the auto session. */
  def setRoundUserActive(roundId: Long, userId: Long, active: Boolean)(implicit session: DBSession = AutoSession)
      : Int =
    RoundUser.setActive(roundId, userId, active)

  /** "Leave out conflicts of interest" set on the round ([[Round.writeExcludeCoi]]), in the caller's session, else the
    * auto session.
    */
  def setExcludeCoi(roundId: Long, excludeCoi: Boolean)(implicit session: DBSession = AutoSession): Unit =
    Round.writeExcludeCoi(roundId, excludeCoi)

  /** The round's name, average rule and worst mark as `round` has them ([[Round.updateRound]]), in the caller's
    * session, else the auto session.
    */
  def updateRound(roundId: Long, round: Round)(implicit session: DBSession = AutoSession): Unit =
    Round.updateRound(roundId, round)

  /** The round's manual track label ([[Round.setTrack]]), in the caller's session, else the auto session. */
  def setRoundTrack(roundId: Long, track: Option[String])(implicit session: DBSession = AutoSession): Boolean =
    Round.setTrack(roundId, track)

  /** The round's directions, coordinator note and deadline ([[Round.setDetails]]), in the caller's session, else the
    * auto session.
    */
  def setRoundDetails(roundId: Long, directions: Option[String], coordinatorNote: Option[String],
      deadline: Option[LocalDate])(implicit session: DBSession = AutoSession): Boolean =
    Round.setDetails(roundId, directions, coordinatorNote, deadline)

  /** The user's `round_user` row of the round deleted ([[Round.deleteUser]]), in the caller's session, else the auto
    * session.
    */
  def removeRoundUser(round: Round, user: User)(implicit session: DBSession = AutoSession): Unit =
    round.deleteUser(user)

  /** The round's columns set as given, a state no page makes ([[Round.updateColumns]]), in the caller's session, else
    * the auto session.
    */
  def setRoundColumns(roundId: Long, columns: (String, Any)*)(implicit session: DBSession = AutoSession): Unit =
    Round.updateColumns(roundId, columns: _*)

  /** `count` files of their own, `File:Image<page id>.jpg` of `width`×`height` (640×480 unless given), inserted: their
    * page ids from [[Unique.pageIds]], so no other example has them (testing practices §1.9a); the n-th file's
    * monument id is `monumentId(n)`, from 1.
    */
  def newFiles(count: Int, width: Int = 640, height: Int = 480)(monumentId: Int => String)(
      implicit session: DBSession = AutoSession): Seq[Image] = {
    val images = Unique.pageIds(count).zipWithIndex.map { case (id, i) =>
      Image(id, s"File:Image$id.jpg", None, None, width, height, Some(monumentId(i + 1)))
    }
    ImageJdbc.batchInsert(images)
    images
  }

  /** The files put into the contest's own category (as its import does), the category made its files' one. */
  def addToContestCategory(contestId: Long, images: Seq[Image])(implicit session: DBSession = AutoSession): Unit = {
    val categoryId = CategoryJdbc.findOrInsert(ImageService.ownCategory(contestId))
    ContestJuryJdbc.setCategory(contestId, categoryId)
    CategoryLinkJdbc.addToCategory(categoryId, images)
  }

  /** A spec's own files (their titles, sizes, monuments and authors as its examples read them) inserted and put into
    * the contest's own category ([[addToContestCategory]]); the files [[newFiles]] makes are in the category
    * with `addToContestCategory`.
    */
  def addContestFiles(contestId: Long, images: Seq[Image])(implicit session: DBSession = AutoSession): Seq[Image] = {
    ImageJdbc.batchInsert(images)
    addToContestCategory(contestId, images)
    images
  }

  /** The juror's votes in the round: the n-th file's rate is the n-th rate (not written: [[saveVotes]]). */
  def votes(round: Round, juror: User, images: Seq[Image], rates: Int*): Seq[Vote] =
    images.zip(rates).map { case (image, rate) => Vote(image, juror, round, rate) }

  /** A vote inserted as given ([[VoteJdbc.create]]: its file added to the round with it), in the caller's session, else
    * the auto session (then `create` opens a retried transaction of its own, as its default did).
    */
  def insertVote(pageId: Long, rate: Int, juryId: Long, roundId: Long,
      createdAt: Option[ZonedDateTime] = None, monumentId: Option[String] = None)(implicit
      session: DBSession = AutoSession): Vote =
    VoteJdbc.create(pageId, rate, juryId, roundId, createdAt, monumentId)

  /** Vote rows inserted in one batch ([[VoteJdbc.batchInsert]]: their files added to their rounds as `origin` added
    * them), in the caller's session, else the auto session (then `batchInsert` opens a retried transaction of its own,
    * as its default did).
    */
  def insertVotes(selections: Iterable[Vote],
      origin: RoundImageJdbc.Origin = RoundImageJdbc.Origin.Manual)(implicit
      session: DBSession = AutoSession): Unit =
    VoteJdbc.batchInsert(selections, origin)

  /** A juror's vote set aside, under an id of `vote`'s, as the app's rows aside have (`ImageJdbc.moveVotesAside` moves
    * a vote row with its id): the id is taken from `vote`'s AUTO_INCREMENT by a placeholder row of no juror (0:
    * `vote.jury_id` has no foreign key; so a vote of the same file, juror and round may be there too, as after a file
    * distributed to the juror again), deleted at once, then given to the row in `vote_aside`, in one transaction (the
    * caller's, else one of its own). No other table is written: the fixture sets the file's `round_image` row itself.
    * A row inserted in `vote_aside` without an id took that table's own AUTO_INCREMENT before V132, which gave ids that
    * votes of other examples and specs have too (both tables counted from the same first id, testing practices §1.9a):
    * the app's move of such a vote aside (`REPLACE INTO vote_aside`) replaced the fixture's row, or, once the fixture's
    * row held the id, a copy of that vote to `vote_aside` failed as a duplicate key. Since V132 the column has no
    * counter: such an insert is refused under `STRICT_TRANS_TABLES` (MariaDB's default `sql_mode`, which the tests'
    * server keeps: neither the app nor the tests set one), and without it MariaDB writes id 0 with a warning.
    *
    * @return the row's id
    */
  def insertAside(pageId: Long, juryId: Long, roundId: Long, rate: Int = 0)(implicit
      session: DBSession = AutoSession): Long = {
    def insert(tx: DBSession): Long = {
      val id = sql"INSERT INTO vote (page_id, jury_id, round_id, rate) VALUES ($pageId, 0, $roundId, 0)"
        .updateAndReturnGeneratedKey()(tx)
      sql"DELETE FROM vote WHERE id = $id".update()(tx)
      sql"""INSERT INTO vote_aside (id, page_id, jury_id, round_id, rate)
            VALUES ($id, $pageId, $juryId, $roundId, $rate)""".update()(tx)
      id
    }
    session match {
      case _: AutoSession => DB.localTx(insert)
      case s              => insert(s)
    }
  }

  /** A juror's vote on the file in the round rated ([[VoteJdbc.rate]]): in the caller's session; with none in scope (the
    * auto session) in a transaction of its own, retried on a deadlock ([[db.scalikejdbc.WriteTx]]), as `rate`'s former
    * default did. The specs rely on that retried transaction: `rateVote(page, juror, round, 5)` outside a transaction is
    * one vote committed at once, retried like a juror's vote, beside the requests of a running app; the app never calls
    * `rate` (the gallery and the large view vote through `VoteJdbc.rateIfOpen`, a transaction of its own).
    */
  def rateVote(pageId: Long, juryId: Long, roundId: Long, rate: Int = 1)(implicit
      session: DBSession = AutoSession): Int =
    session match {
      case _: AutoSession => WriteTx.write(tx => VoteJdbc.rate(pageId, juryId, roundId, rate)(tx))
      case s              => VoteJdbc.rate(pageId, juryId, roundId, rate)(s)
    }

  /** The files' rows inserted as given ([[ImageJdbc.batchInsert]]), in the caller's session, else the auto session
    * (then each statement commits at once, as `batchInsert`'s former default did).
    */
  def insertImages(images: Seq[Image])(implicit session: DBSession = AutoSession): Unit =
    ImageJdbc.batchInsert(images)

  /** The votes written in one batch, in their order. */
  def saveVotes(votes: Seq[Vote]*)(implicit session: DBSession = AutoSession): Unit =
    VoteJdbc.batchInsert(votes.flatten)

  /** A comment of `by` (shown as `name`, by default theirs) on a file of the round, at `at`. */
  def addComment(by: User, round: Round, pageId: Long, text: String, at: String = CommentJdbc.now(),
      name: Option[String] = None)(implicit session: DBSession = AutoSession): Comment =
    CommentJdbc.create(by.getId, name.getOrElse(by.fullname), round.getId, Some(round.contestId), pageId, text, at)

  /** A comment inserted as given ([[CommentJdbc.create]]), in the caller's session, else the auto session (then it
    * commits at once, as `create`'s former default did).
    */
  def insertComment(userId: Long, username: String, roundId: Long, contestId: Option[Long], room: Long, body: String,
      createdAt: String = CommentJdbc.now())(implicit session: DBSession = AutoSession): Comment =
    CommentJdbc.create(userId, username, roundId, contestId, room, body, createdAt)

  /** The id of the category of `title`, added if there is none ([[CategoryJdbc.findOrInsert]]), in the caller's
    * session, else the auto session (each statement committing at once, as `findOrInsert`'s former default did).
    */
  def findOrInsertCategory(title: String)(implicit session: DBSession = AutoSession): Long =
    CategoryJdbc.findOrInsert(title)

  /** The files put into the category ([[CategoryLinkJdbc.addToCategory]]), in the caller's session, else the auto
    * session.
    */
  def addToCategory(categoryId: Long, images: Seq[Image])(implicit session: DBSession = AutoSession): Unit =
    CategoryLinkJdbc.addToCategory(categoryId, images)

  /** The category links inserted as given ([[CategoryLinkJdbc.batchInsert]]), in the caller's session, else the auto
    * session.
    */
  def insertCategoryLinks(links: Seq[CategoryLink])(implicit
      session: DBSession = AutoSession): Unit =
    CategoryLinkJdbc.batchInsert(links)

  /** The monuments upserted ([[db.scalikejdbc.MonumentJdbc.batchInsert]]), in the caller's session, else the auto
    * session.
    */
  def insertMonuments(monuments: Seq[Monument])(implicit
      session: DBSession = AutoSession): Unit =
    MonumentJdbc.batchInsert(monuments)

  /** The monuments inserted, duplicates ignored ([[db.scalikejdbc.MonumentJdbc.batchInsertFresh]]), in the caller's
    * session, else the auto session.
    */
  def insertFreshMonuments(monuments: Seq[Monument])(implicit
      session: DBSession = AutoSession): Unit =
    MonumentJdbc.batchInsertFresh(monuments)
}
