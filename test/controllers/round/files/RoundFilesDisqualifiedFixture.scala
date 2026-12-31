package controllers
package round.files

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.AnyContentAsEmpty
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.RoundConflictsHandler
import services.jobs.{Job, JobJdbc}
import testkit.RoundPhaseFixtures.Who
import testkit.SignIn._
import testkit.TestData.member
import testkit.{AppDbSpecBase, AuthzCast, RoundPhaseFixtures, TestData, Unique}
import ua.org.wikimedia.wlx.jury.Image

import scala.concurrent.Future

/** The Disqualified tab's fixtures and requests ([[RoundFilesDisqualifiedSpec]],
  * [[RoundFilesDisqualifiedStatementsSpec]], [[RoundFilesDisqualifiedJobSpec]]). The retired page's fixture: a contest,
  * files 1 and 2 by its board member, 3 by nobody, in a stopped round with its juror's votes; its organizer and admin;
  * another contest with its own admin and round; root. Its accounts are the cast's, and those the examples add are
  * named as the cast's are ([[Fx.email]]); their wiki accounts, and the files' authors that name them, are the
  * example's own ([[Unique.wikiName]]).
  */
trait RoundFilesDisqualifiedFixture { this: AppDbSpecBase with RoundPhaseFixtures =>

  /** The example's cast, the contest's round and the other contest's, and the page ids of files 1 to 5 (setUp makes
    * the first three, an example that needs 4 or 5 makes them); the wiki accounts of the board member (setUp's, the
    * author of files 1 and 2), the juror and the organizer [[crowd]] adds, and the author of files of no one now.
    */
  protected final case class Fx(cast: AuthzCast, round: Round, other: Round, pageIds: Seq[Long], board: String,
      jurorOne: String, orgOne: String, former: String) {
    def contestId: Long = cast.contest
    def otherId: Long = cast.other

    /** The email of the example's account of that name: `<name><tag>@example.com`. */
    def email(name: String): String = cast.email(name)

    /** The page id of file `n` (1 to 5). */
    def p(n: Int): Long = pageIds(n - 1)

    /** File `n` ([[image]]). */
    def file(n: Int, author: Option[String]): Image = image(p(n), n, author)
  }

  /** File `n` of setUp's contest at its page id: `File:Image<page id>.jpg`. */
  protected def image(pageId: Long, n: Int, author: Option[String]): Image =
    Image(pageId, s"File:Image$pageId.jpg", None, None, 640, 480, Some(s"12-345-$n"), author = author)

  protected def setUp(): Fx = {
    val Seq(contest, otherContest) = newContests(2)
    val contestId = contest.getId
    val cast = AuthzCast(contestId, other = otherContest.getId, tag = Unique.tag())
    val ids = Unique.pageIds(5)
    val board = Unique.wikiName("Board member")
    TestData.insertImages((1 to 3).map(i => image(ids(i - 1), i, Option.when(i < 3)(board))))
    val juror = cast.create().juror
    member(cast.email("board"), User.BOARD_ROLE, contestId, wikiAccount = Some(board))
    val round = TestData.insertRound(Round(None, 1, Some("R"), contestId, active = false))
    val other = TestData.insertRound(Round(None, 1, Some("O"), otherContest.getId, active = false))
    (1 to 3).foreach(i => TestData.insertVote(ids(i - 1), i, juror.getId, round.getId))
    Fx(cast, round, other, ids, board, Unique.wikiName("Juror one"), Unique.wikiName("Org one"),
      Unique.wikiName("Former member"))
  }

  protected def disqualified(round: Round): Seq[Long] = RoundImageJdbc.disqualified(round.getId).map(_.pageId)

  protected def voted(round: Round): Set[Long] = VoteJdbc.byRound(round.getId).map(_.pageId).toSet

  // another contest's admin signs in to theirs
  protected def request(method: String, email: Option[String], path: String, body: Seq[(String, String)])(implicit
      fx: Fx) =
    FakeRequest(method, path).withFormUrlEncodedBody(body: _*).signedInTo(fx.cast, email).withCSRFToken

  protected def post(app: Application, email: Option[String], path: String, body: (String, String)*)(implicit
      fx: Fx): Future[Result] =
    route(app, request(POST, email, path, body)).get

  protected def get(app: Application, email: String, path: String)(implicit fx: Fx): Future[Result] =
    route(app, request(GET, Some(email), path, Nil)).get

  protected def doc(app: Application, email: String, path: String)(implicit fx: Fx): Document =
    Jsoup.parse(contentAsString(get(app, email, path)))

  protected def tab(r: Long) = s"/admin/rounds/$r/files?tab=dq"

  protected def files(r: Long) = s"/admin/rounds/$r/files"

  protected def old(r: Long) = s"/admin/rounds/$r/conflicts"

  protected def disqualify(r: Long) = s"/admin/rounds/$r/conflicts/disqualify"

  protected def signed(who: Who, base: FakeRequest[AnyContentAsEmpty.type]) =
    who.user.fold(base)(base.signedInAs(_, who.current)).withCSRFToken

  protected def getAs(app: Application, who: Who, path: String): Future[Result] =
    route(app, signed(who, FakeRequest(GET, path))).get

  /** A conflict of interest in each of `c`'s rounds that have its file 2 (a file of its board member's, whose wiki
    * account is the contest's own, [[Unique.wikiName]]), and its file 3 disqualified (left out by a change of the
    * round's files) in `r`.
    */
  protected def conflictsIn(c: PhaseContest, rounds: Seq[Round]): Unit = {
    val email = s"board-${c.id}@example.com"
    val board = User.findByEmail(email).flatMap(_.wikiAccount).headOption.getOrElse {
      val name = Unique.wikiName("Board member")
      TestData.createAccount(
        User(email, email, None, Set(User.BOARD_ROLE), Some("hash"), c.contest.id, wikiAccount = Some(name)))
      name
    }
    sql"UPDATE images SET author = $board WHERE page_id = ${c.id * 1000 + 2}".update()
    rounds.foreach(r => sql"""UPDATE round_image SET status = ${RoundImageJdbc.Status.Dq}, dq_code = 'source',
      dq_detail = 'job 1', dq_at = NOW(3) WHERE round_id = ${r.getId} AND page_id = ${c.id * 1000 + 3}""".update())
  }

  /** The round's round_conflicts jobs, oldest first. */
  protected def conflictJobs(r: Long): Seq[Job] =
    sql"""SELECT id FROM job WHERE kind = ${RoundConflictsHandler.Kind}
      AND subject_id = $r ORDER BY id""".map(_.long(1)).list().flatMap(JobJdbc.findById(_))

  protected def idOf(email: String): Long = User.findByEmail(email).head.getId

  /** The board member of setUp's contest, as the people table ticks them. */
  protected def boardPerson(implicit fx: Fx): (String, String) = "person[]" -> idOf(fx.email("board")).toString

  /** What [[crowd]] made: the files by each person, and the disqualified ones, by page id, from `start` on. */
  protected final case class Crowd(board: Seq[Long], juror: Seq[Long], organizer: Seq[Long], ended: Seq[Long],
      still: Seq[Long], start: Long) {
    def conflicts: Seq[Long] = (board ++ juror ++ organizer).sorted
  }

  /** setUp's round with more conflicts of three people, made with SQL (no page, no vote): `byBoard` more files by its
    * board member's account (who has files 1 and 2 already), `byJuror` by [[Fx.jurorOne]] (a juror of the contest),
    * and `byOrganizer` by [[Fx.orgOne]] (an organizer), each `in` the round; then `ended` disqualified files (code
    * coi) by [[Fx.former]], an account of no one now, and `still` disqualified files by the board member. Page ids
    * `Unique.pageIds` allocates, in
    * that order, from [[Crowd.start]] (after setUp's files).
    * Rows without votes are consistent rows (no vote to keep aside or bring back).
    */
  protected def crowd(round: Round, byBoard: Int, byJuror: Int, byOrganizer: Int, ended: Int = 0, still: Int = 0)(
      implicit fx: Fx): Crowd = {
    if (User.findByEmail(fx.email("juror-one")).isEmpty)
      member(fx.email("juror-one"), "jury", fx.contestId, wikiAccount = Some(fx.jurorOne))
    if (User.findByEmail(fx.email("org-one")).isEmpty)
      member(fx.email("org-one"), "organizer", fx.contestId, wikiAccount = Some(fx.orgOne))
    val r = round.getId
    val start = Unique.pageIds(byBoard + byJuror + byOrganizer + ended + still).headOption.getOrElse(0L)
    var next = start
    def files(n: Int, author: String, status: String): Seq[Long] = if (n == 0) Nil
    else {
      val from = next
      val to = from + n - 1
      next = to + 1
      val seq = SQLSyntax.createUnsafely(s"seq_${from}_to_$to") // MariaDB's sequence engine
      val dq = status == RoundImageJdbc.Status.Dq
      sql"""INSERT INTO images (page_id, title, width, height, author)
            SELECT seq, CONCAT('File:Crowd ', seq, '.jpg'), 640, 480, $author FROM $seq""".update()
      if (dq)
        sql"""INSERT INTO round_image (round_id, page_id, status, added_how, dq_code, dq_detail, dq_at)
              SELECT $r, seq, $status, 'legacy', 'coi', ${s"$author — board"}, NOW(3) FROM $seq""".update()
      else
        sql"INSERT INTO round_image (round_id, page_id, status, added_how) SELECT $r, seq, $status, 'legacy' FROM $seq".update()
      from to to
    }
    Crowd(files(byBoard, fx.board, RoundImageJdbc.Status.In) ++ Seq(fx.p(1), fx.p(2)),
      files(byJuror, fx.jurorOne, RoundImageJdbc.Status.In), files(byOrganizer, fx.orgOne, RoundImageJdbc.Status.In),
      files(ended, fx.former, RoundImageJdbc.Status.Dq), files(still, fx.board, RoundImageJdbc.Status.Dq),
      start)
  }
}
