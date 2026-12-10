package controllers

import db.scalikejdbc._
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.libs.json.{JsNumber, JsObject, Json}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.distribution.{RoundDistributionHandler, RoundRebalanceHandler}
import services.jobs.{JobJdbc, NewJob, Progress}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** What the add of a juror and the reassign of a juror's files show an admin who judges the open round, who sees only
  * their own votes in it (docs/security/secure-coding.md §22, `GalleryService.othersVotesVisible`), beside an admin who
  * does not judge it. A characterisation: it pins what the pages, the confirmations and the jobs' answers say today.
  * The jurors per file, the source and filters and the rating are refused to such an admin; these two changes are not
  * (docs/plans/2026-12-04-jurors-and-voting.md, Review Focus 3), on purpose (the maintainer, 2026-12-08: a contest's
  * only admin who also judges must be able to administer it, assigning files included; secure-coding §22). A change
  * of what these flows show such an admin changes this spec with it.
  *
  * Through the router, jobs run inline. Three open rounds of one contest, each judged by two jurors and by an admin:
  *  - `all`: yes/no, every file to every juror (8 files); juror1 selected 2 and rejected 1, juror2 selected 1;
  *  - `shares`: yes/no, one juror per file; juror1 has files 1-3 (1 selected), juror2 4-6 (1 rejected), the admin 7-8;
  *    two files deleted on Commons with juror1's votes set aside (one cast, one not); file 11 waits for a juror;
  *  - `rated`: rated 1-5, every file to every juror (3 files); juror1 rated 2.
  */
class OwnVotesJurorChangesSpec extends PlaySpecification with PlayTestDb {

  sequential

  private val contestId = 10L

  private case class Fx(admin: User, judge: User, juror1: User, juror2: User, candidate: User, root: User,
      all: Round, shares: Round, rated: Round)

  private def member(name: String, role: String): User =
    User.create(User(name, s"$name@example.com", None, Set(role), Some(services.PasswordHasher.default.hash("secret")),
      Some(contestId)))

  private def setUp(): Fx = {
    createContests(contestId)
    imageDao.batchInsert((1L to 11L).map(i => Image(i, s"File:Image$i.jpg", None, None, 640, 480, Some(s"12-345-$i"))))
    val admin = member("admin", "admin")
    // an admin of the contest with a row among each round's jurors and files of their own
    val judge = member("judge", "admin")
    val juror1 = member("juror1", "jury")
    val juror2 = member("juror2", "jury")
    // a juror of the contest in none of its rounds: the one to add
    val candidate = member("candidate", "jury")
    val root = User.create(User("root", "root@example.com", None, Set(User.ROOT_ROLE), Some("hash")))
    def round(number: Int, name: String, distribution: Int, rates: Rates): Round = {
      val r = roundDao.create(Round(None, number, Some(name), contestId, distribution = distribution, rates = rates, active = true))
      r.addUsers(Seq(juror1, juror2, judge).map(u => RoundUser(r.getId, u.getId, "jury", active = true)))
      roundDao.findById(r.getId).get
    }
    def give(r: Round, u: User, rates: (Long, Int)*): Unit =
      rates.foreach { case (page, rate) => VoteJdbc.create(page, rate, u.getId, r.getId) }
    val all = round(1, "All", 0, Round.binaryRound)
    give(all, juror1, (1L to 8L).map(p => p -> (if (p <= 2) 1 else if (p == 3) -1 else 0)): _*)
    give(all, juror2, (1L to 8L).map(p => p -> (if (p == 1) 1 else 0)): _*)
    give(all, judge, (1L to 8L).map(p => p -> (if (p == 8) 1 else 0)): _*)
    val shares = round(2, "Shares", 1, Round.binaryRound)
    give(shares, juror1, 1L -> 1, 2L -> 0, 3L -> 0)
    give(shares, juror2, 4L -> -1, 5L -> 0, 6L -> 0)
    give(shares, judge, 7L -> 1, 8L -> 0)
    DB.autoCommit { implicit s =>
      sql"UPDATE images SET deleted_at = NOW() WHERE page_id IN (9, 10)".update()
      sql"""INSERT INTO round_image (round_id, page_id, status) VALUES (${shares.getId}, 9, 'deleted'),
            (${shares.getId}, 10, 'deleted'), (${shares.getId}, 11, 'in')""".update()
      sql"""INSERT INTO vote_aside (page_id, jury_id, round_id, rate) VALUES (9, ${juror1.getId}, ${shares.getId}, 1),
            (10, ${juror1.getId}, ${shares.getId}, 0)""".update()
    }
    val rated = round(3, "Rated", 0, Round.ratesById(5))
    give(rated, juror1, 1L -> 4, 2L -> 5, 3L -> 0)
    give(rated, juror2, 1L -> 0, 2L -> 0, 3L -> 0)
    give(rated, judge, 1L -> 0, 2L -> 0, 3L -> 3)
    Fx(admin, judge, juror1, juror2, candidate, root, all, shares, rated)
  }

  private def signed[A](request: FakeRequest[A], user: User): FakeRequest[A] =
    request.withSession(Secured.UserName -> user.email, Secured.CurrentContestId -> contestId.toString)

  private def get(app: Application, user: User, path: String, flash: Seq[(String, String)] = Nil): Future[Result] =
    route(app, signed(FakeRequest(GET, path), user).withFlash(flash: _*).withCSRFToken).get

  private def post(app: Application, user: User, path: String, body: Seq[(String, String)]): Future[Result] =
    route(app, signed(FakeRequest(POST, path).withFormUrlEncodedBody(body: _*), user).withCSRFToken).get

  private def doc(result: Future[Result]): Document = Jsoup.parse(contentAsString(result))

  private def jurorsPath(r: Round) = s"/admin/rounds/${r.getId}/jurors"

  private val Absent = "(absent)"

  /** The words of the elements `css` finds, as shown (no help link's hidden text). */
  private def textOf(d: Document, css: String): String = {
    val found = d.select(css).asScala.map(views.HelpLinksCheck.visibleText).toSeq
    if (found.isEmpty) Absent else found.mkString(" ‖ ")
  }

  /** The jurors' table: for each juror, the cells from Files on and the row's links to a gallery or a list (not the
    * jury's changes' own links); then the totals.
    */
  private def table(d: Document): String = {
    val t = d.selectFirst("table.wlx-stat-table")
    val rows = t.select("tbody tr").asScala.map { tr =>
      val cells = tr.select("td").asScala.map(_.text).toSeq
      val lists = tr.select("a").asScala.count(a => !a.hasClass("round-juror-reassign") && !a.hasClass("round-juror-share"))
      s"${cells(1)}: ${cells.drop(4).mkString(" | ")} [lists $lists]"
    }
    val total = t.select("tfoot th").asScala.map(_.text).toSeq.drop(1).mkString(" | ") + s" [lists ${t.select("tfoot a").size}]"
    (rows.toSeq :+ s"total: $total").mkString("\n")
  }

  /** A form's address and hidden fields, as its button posts them (the CSRF token the request's own). */
  private def hidden(d: Document, formId: String): (String, Seq[(String, String)]) = {
    val form = d.getElementById(formId)
    form.attr("action") -> form.select("input[type=hidden]").asScala.map(i => i.attr("name") -> i.attr("value")).toSeq
      .filterNot(_._1 == "csrfToken")
  }

  private def said(result: Future[Result]): String = s"${status(result)} ${flash(result).get("success").getOrElse("")}"

  private def latestJob(): Long =
    DB.readOnly(implicit s => sql"SELECT MAX(id) FROM job".map(_.long(1)).single().get)

  private val Ids = Set("roundId", "jurorId", "fromId")

  /** The job's status as its poll answers `user`: the HTTP status and, answered, the job's status, progress and its
    * details' counts (the files each receiver or donor gave or got as their sum; no account's or round's id).
    */
  private def jobSeen(app: Application, user: User, id: Long): String = {
    val result = get(app, user, s"/admin/jobs/$id")
    if (status(result) != OK) status(result).toString
    else {
      val json = Json.parse(contentAsString(result))
      val counts = (json \ "details").asOpt[JsObject].fold(Seq.empty[String])(_.fields.toSeq.collect {
        case (k, JsNumber(n)) if !Ids(k) => s"$k=$n"
        case ("given", o: JsObject)      => s"given=${o.values.collect { case JsNumber(n) => n }.sum}"
      }).sorted
      s"200 ${(json \ "status").as[String]} ${(json \ "progressDone").asOpt[Long].getOrElse(0L)}/" +
        s"${(json \ "progressTotal").asOpt[Long].getOrElse(0L)} ${(json \ "progressUnit").asOpt[String].getOrElse("")}: " +
        counts.mkString(", ")
    }
  }

  /** A `round_rebalance` job of the round, running as its row says (never run here). */
  private def jobRow(r: Round, by: User, params: JsObject, state: JsObject, progress: Progress): Long = DB.autoCommit { implicit s =>
    val id = JobJdbc.insert(NewJob(RoundRebalanceHandler.Kind, Some(contestId), Some(RoundDistributionHandler.SubjectType), r.id,
      Some(RoundDistributionHandler.dedupeKey(r.getId)), params = params, state = state, progress = progress,
      createdBy = by.id), owner = None)
    sql"UPDATE job SET status = 'running' WHERE id = $id".update()
    id
  }

  private def pages(r: Round, u: User, aside: Boolean = false): Seq[Long] = DB.readOnly { implicit s =>
    val from = if (aside) sqls"vote_aside" else sqls"vote"
    sql"SELECT page_id FROM $from WHERE round_id = ${r.getId} AND jury_id = ${u.getId} ORDER BY page_id".map(_.long(1)).list()
  }

  /** The user as a session in the contest has them ([[Secured.sessionUser]]). */
  private def sessionOf(user: User): User = Secured.withSeries(User.findById(user.getId).get, Some(contestId.toString))

  private val AddShown      = "#round-juror-add-figures, #round-juror-add-refused, #round-juror-add-locked"
  private val ReassignShown = "#round-juror-reassign-figures, #round-juror-reassign-refused, #round-juror-reassign-locked"
  private val ChangeLog     = "#round-setting-changes li"

  /** What the page and the two changes show `viewer`, each under a name, in the order an admin meets them: the page,
    * the previews, the confirms with their jobs' answers and the change log, Pause/Resume, then a job that runs.
    */
  private def walk(app: Application, fx: Fx, viewer: User): Map[String, String] = {
    import fx._
    val seen = Map.newBuilder[String, String]
    def see(name: String, text: String): Unit = seen += name -> text

    val actions = RoundJurorsPage.actionsOf(sessionOf(viewer), all)
    see("actions", Seq("round-juror-add-form", "round-juror-reassign-form", "round-juror-pause", "round-start-stop",
      "round-texts-save", "round-quorum-form", "round-rating-save", "round-source-preview-submit", "round-source-apply-submit")
      .map(a => s"$a=${actions(a)}").mkString("\n"))
    val pageRated = doc(get(app, viewer, jurorsPath(rated)))
    see("all: table", table(doc(get(app, viewer, jurorsPath(all)))))
    see("shares: table", table(doc(get(app, viewer, jurorsPath(shares)))))
    see("rated: table", table(pageRated))
    see("all: statistics' table", table(doc(get(app, viewer, s"/roundstat/${all.getId}"))))
    see("shares: waiting", textOf(doc(get(app, viewer, jurorsPath(shares))), "#round-waiting"))

    // the add's preview: every file to every juror; then one juror per file, with its donors
    val addAll = doc(get(app, viewer, jurorsPath(all) + s"?add=${candidate.getId}"))
    see("all: add", textOf(addAll, AddShown))
    see("all: add, the table beside it", table(addAll))
    val addShares = doc(get(app, viewer, jurorsPath(shares) + s"?add=${candidate.getId}"))
    see("shares: add, donors", textOf(addShares, "#round-juror-add-jury li"))
    see("shares: add", textOf(addShares, AddShown))

    // the reassign's preview of juror1
    val reassignAll = doc(get(app, viewer, jurorsPath(all) + s"?reassign=${juror1.getId}"))
    see("all: reassign, files", textOf(reassignAll, "#round-juror-reassign-files"))
    see("all: reassign", textOf(reassignAll, ReassignShown))
    val reassignShares = doc(get(app, viewer, jurorsPath(shares) + s"?reassign=${juror1.getId}"))
    see("shares: reassign, files", textOf(reassignShares, "#round-juror-reassign-files"))
    see("shares: reassign, receivers", textOf(reassignShares, "#round-juror-reassign-receivers li"))
    see("shares: reassign", textOf(reassignShares, ReassignShown))

    // the add's confirm, its job and the change log
    val (addAction, addFields) = hidden(addAll, "round-juror-add-form")
    val added = post(app, viewer, addAction, addFields)
    see("all: add, confirm", said(added))
    see("all: add, on the page", textOf(doc(get(app, viewer, jurorsPath(all), flash(added).data.toSeq)), "#flash-success"))
    see("all: add, job", jobSeen(app, viewer, latestJob()))
    see("all: add, change log", textOf(doc(get(app, viewer, s"/roundstat/${all.getId}")), ChangeLog))

    // the reassign's confirm, its job and the change log: one juror per file; then every file to every juror, its
    // preview read again (the add above changed the jury)
    val (reassignAction, reassignFields) = hidden(reassignShares, "round-juror-reassign-form")
    val reassigned = post(app, viewer, reassignAction, reassignFields)
    see("shares: reassign, confirm", said(reassigned))
    see("shares: reassign, job", jobSeen(app, viewer, latestJob()))
    see("shares: reassign, table after", table(doc(get(app, viewer, jurorsPath(shares)))))
    see("shares: reassign, change log", textOf(doc(get(app, viewer, s"/roundstat/${shares.getId}")), ChangeLog))
    val (allAction, allFields) = hidden(doc(get(app, viewer, jurorsPath(all) + s"?reassign=${juror1.getId}")), "round-juror-reassign-form")
    val removed = post(app, viewer, allAction, allFields)
    see("all: reassign, confirm", said(removed))
    see("all: reassign, job", jobSeen(app, viewer, latestJob()))

    // Pause/Resume of juror2, and the paused juror's "Resume and give a fair share…"
    val pause = pageRated.select("""form[action^="/round/setrounduser"]""").asScala
      .find(_.select(s"""input[value="${juror2.getId}"]""").size > 0).get
    val paused = post(app, viewer, pause.attr("action"),
      pause.select("input[type=hidden]").asScala.map(i => i.attr("name") -> i.attr("value")).toSeq.filterNot(_._1 == "csrfToken"))
    see("rated: pause", status(paused).toString)
    see("rated: resume with a fair share", textOf(doc(get(app, viewer, jurorsPath(rated) + s"?add=${juror2.getId}")), AddShown))

    // a job as it runs: a reassign's, its poll and its Cancel; then a change of the jurors per file's
    val running = jobRow(rated, admin, Json.obj("roundId" -> rated.getId, "from" -> juror1.getId, "receivers" -> Seq(juror2.getId),
        "by" -> admin.getId),
      Json.obj("phase" -> "move", "stopped" -> true, "given" -> Json.obj(juror2.getId.toString -> 1), "waiting" -> 1,
        "movedAny" -> true, "total" -> 3),
      Progress(Some(2), Some(3), Some("files")))
    see("rated: running reassign, job", jobSeen(app, viewer, running))
    val cancelled = post(app, viewer, s"/admin/jobs/$running/cancel", Seq("returnTo" -> jurorsPath(rated)))
    see("rated: running reassign, Cancel", s"${status(cancelled)} ${flash(cancelled).get("success").isDefined}")
    val quorum = jobRow(rated, admin, Json.obj("roundId" -> rated.getId, "action" -> "quorum", "from" -> 0, "to" -> 1,
      "by" -> admin.getId), Json.obj("added" -> 0, "removed" -> 4), Progress(Some(2), Some(7), Some("tasks")))
    see("rated: running jurors per file, job", jobSeen(app, viewer, quorum))
    seen.result()
  }

  /** The walk of the admin who judges the rounds, and of the admin who does not: each on the same contest, made anew. */
  private lazy val (judgeSaw, adminSaw) = (
    testDbApp { app => val fx = setUp(); walk(app, fx, fx.judge) },
    testDbApp { app => val fx = setUp(); walk(app, fx, fx.admin) }
  )

  /** What the two changes themselves show: their previews, confirmations and jobs' answers. */
  private val Changes = Seq("all: add", "shares: add, donors", "shares: add", "all: reassign, files", "all: reassign",
    "shares: reassign, files", "shares: reassign, receivers", "shares: reassign", "all: add, confirm", "all: add, on the page",
    "all: add, job", "shares: reassign, confirm", "shares: reassign, job", "all: reassign, confirm", "all: reassign, job",
    "rated: pause", "rated: resume with a fair share", "rated: running reassign, job", "rated: running reassign, Cancel",
    "shares: waiting")

  "an admin who judges an open round" should {

    "be offered the add, the reassign and Pause/Resume, and refused the jurors per file, the rating and the source and filters" in {
      (judgeSaw("actions") ===
        """round-juror-add-form=Offered
          |round-juror-reassign-form=Offered
          |round-juror-pause=Offered
          |round-start-stop=Offered
          |round-texts-save=Offered
          |round-quorum-form=Refused(round.own.votes.changes)
          |round-rating-save=Refused(round.rates.locked.own.votes)
          |round-source-preview-submit=Refused(round.own.votes.changes)
          |round-source-apply-submit=Refused(round.own.votes.changes)""".stripMargin) and
        // the other admin: only the rating refused, as a vote is cast
        (adminSaw("actions").linesIterator.filterNot(_.endsWith("=Offered")).toSeq === Seq("round-rating-save=Refused(round.rates.locked.voted)"))
    }

    "see in the jurors' table each juror's progress (files and unrated; rated in a rated round), never the others' selections, rejections, lists or totals by vote" in {
      (judgeSaw("all: table") ===
        """judge: 8 | 1 | 7 |  [lists 6]
          |juror1: 8 | — | 5 | — [lists 0]
          |juror2: 8 | — | 7 | — [lists 0]
          |total: 8 | — | — | — [lists 0]""".stripMargin) and
        (adminSaw("all: table") ===
          """judge: 8 | 1 | 7 |  [lists 6]
            |juror1: 8 | 2 | 5 | 1 [lists 8]
            |juror2: 8 | 1 | 7 |  [lists 6]
            |total: 8 | 3 | 8 | 1 [lists 8]""".stripMargin) and
        (judgeSaw("shares: table") ===
          """judge: 2 | 1 | 1 |  [lists 6]
            |juror1: 3 | — | 2 | — [lists 0]
            |juror2: 3 | — | 2 | — [lists 0]
            |total: 9 | — | — | — [lists 0]""".stripMargin) and
        // a rated round: the others' rated and unrated files as counts, no list
        (judgeSaw("rated: table") ===
          """judge: 3 | 1 | 2 [lists 6]
            |juror1: 3 | 2 | 1 [lists 0]
            |juror2: 3 |  | 3 [lists 0]
            |total: 3 |  |  [lists 0]""".stripMargin) and
        (judgeSaw("all: statistics' table") === judgeSaw("all: table")) and
        // beside a preview and after a change the table is the same table
        (judgeSaw("all: add, the table beside it") === judgeSaw("all: table")) and
        (judgeSaw("shares: reassign, table after") ===
          """judge: 2 | 1 | 1 |  [lists 6]
            |juror1: 1 | — |  | — [lists 0]
            |juror2: 5 | — | 4 | — [lists 0]
            |total: 9 | — | — | — [lists 0]""".stripMargin)
    }

    "see the add's and the reassign's previews, confirmations and jobs' answers word for word as an admin who does not judge the round" in {
      Changes.filter(name => judgeSaw(name) != adminSaw(name)) must beEmpty
    }

    "see in the add's previews the files given and each donor's unrated files, as the table counts them" in {
      (judgeSaw("all: add") must startWith("candidate gets 8 files of the round: those they don't have yet.")) and
        (judgeSaw("shares: add, donors") === "judge 1 unrated ‖ juror1 2 unrated ‖ juror2 2 unrated") and
        (judgeSaw("shares: add") must startWith("candidate gets about 1 file: 1 waiting + 0 from others.")) and
        (judgeSaw("shares: waiting") must startWith("1 file is waiting for a juror")) and
        (judgeSaw("all: add, confirm") must startWith("303 candidate added to round “All”: 8 files given.")) and
        (judgeSaw("all: add, on the page") must startWith("candidate added to round “All”: 8 files given.")) and
        (judgeSaw("all: add, job") === "200 done 8/8 files: filesGiven=8, given=0, waiting=0") and
        (judgeSaw("rated: resume with a fair share") must startWith("juror2 gets 0 files of the round"))
    }

    "see in the reassign's previews the juror's files, rated, unrated and set aside, and each receiver's unrated files" in {
      // rated: the juror's files without their unrated ones, which the table has; the votes set aside the table has not
      (judgeSaw("all: reassign, files") must startWith("juror1 has 8 files in this round: 3 rated")) and
        (judgeSaw("all: reassign, files") must contain("5 unrated, and 0 set aside")) and
        (judgeSaw("all: reassign") must contain("juror1's 5 unrated files are removed from them")) and
        (judgeSaw("shares: reassign, files") must startWith("juror1 has 3 files in this round: 1 rated")) and
        (judgeSaw("shares: reassign, files") must contain("2 unrated, and 2 set aside")) and
        // an admin with no juror's membership of the contest takes no files
        (judgeSaw("shares: reassign, receivers") === "judge no active membership 1 unrated ‖ juror2 2 unrated") and
        (judgeSaw("shares: reassign") must startWith("2 unrated files → 1 juror: juror2 +2.")) and
        (judgeSaw("shares: reassign") must contain("1 unrated files set aside go to ticked jurors too (1 of them")) and
        (judgeSaw("shares: reassign, confirm") must startWith("303 juror1's files in round “Shares” reassigned: 3 given, 0 waiting for a juror.")) and
        (judgeSaw("shares: reassign, job") === "200 done 3/3 files: aside=1, given=2, moved=2, removed=0, waiting=0") and
        (judgeSaw("all: reassign, confirm") must contain("5 unrated files were removed from them.")) and
        (judgeSaw("all: reassign, job") === "200 done 5/5 files: aside=0, given=0, moved=0, removed=5, waiting=0")
    }

    "be answered the poll and the Cancel of a reassign's job as it runs, and 404 the poll of a change of the jurors per file" in {
      (judgeSaw("rated: running reassign, job") === "200 running 2/3 files: aside=0, given=1, moved=1, removed=0, waiting=1") and
        (judgeSaw("rated: running reassign, Cancel") === "303 true") and
        (judgeSaw("rated: running jurors per file, job") === "404") and
        (adminSaw("rated: running jurors per file, job") === "200 running 2/7 tasks: above=0, added=0, from=0, removed=4, short=0, to=1")
    }

    "see none of the changes' entries in the round's change log while it is open, which the other admin sees with their counts" in {
      (Seq("all: add, change log", "shares: reassign, change log").map(judgeSaw) === Seq(Absent, Absent)) and
        (adminSaw("all: add, change log") must contain("adding a juror finished: candidate; Files given out: 8")) and
        (adminSaw("shares: reassign, change log") must contain("reassigning a juror's files finished: juror1; Files moved: 3"))
    }
  }

  "root with a juror's membership in the contest, a juror of the open round" should {

    "get a juror's unrated files by ticking themself as the receiver, and read the reassign's counts in the contest's change log" in {
      testDbApp { app =>
        val fx = setUp()
        import fx._
        UserContestJdbc.createMembership(root.getId, contestId, User.JURY_ROLE)
        shares.addUsers(Seq(RoundUser(shares.getId, root.getId, "jury", active = true)))
        val judges = RoundActionFacts.read(sessionOf(root), shares).ownVotesOnly
        val preview = doc(get(app, root, jurorsPath(shares) + s"?reassign=${juror1.getId}&picked=1&receiver=${root.getId}"))
        val (action, fields) = hidden(preview, "round-juror-reassign-form")
        val before = pages(shares, root)
        // awaited before the pages below are read
        val confirmed = said(post(app, root, action, fields))
        val log = textOf(doc(get(app, root, s"/admin/contests/$contestId/series")), "tr.contest-change")
        (judges must beTrue) and
          (table(preview) must contain("juror1: 3 | — | 2 | — [lists 0]")) and
          (textOf(preview, ReassignShown) must startWith("2 unrated files → 1 juror: root +2.")) and
          (confirmed must startWith("303 juror1's files in round “Shares” reassigned: 3 given")) and
          // the files juror1 had and had not voted on: now root's own
          (before must beEmpty) and (pages(shares, root) === Seq(2L, 3L)) and (pages(shares, root, aside = true) === Seq(10L)) and
          (pages(shares, juror1) === Seq(1L)) and
          (log must contain("Round 2: juror1; Files moved: 3; Files left waiting for a juror: 0"))
      }
    }
  }
}
