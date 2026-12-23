package controllers
package round.jurors

import db.scalikejdbc._
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.libs.json.{JsNumber, JsObject, Json}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.GalleryService
import services.distribution.{RoundConflictsHandler, RoundMembershipHandler, SourcePreview}
import services.distribution.{RoundDistributionHandler, RoundRebalanceHandler}
import services.jobs.{JobJdbc, JobStatus, NewJob, Progress}
import testkit.AppDbSpec
import testkit.SignIn._
import testkit.TestData
import testkit.TestData.addToContestCategory
import testkit.TestPasswords
import testkit.Unique
import views.HelpLinksCheck

import java.util.regex.{Matcher, Pattern}
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** What the add of a juror and the reassign of a juror's files show an admin who judges the open round, who sees only
  * their own votes in it (docs/security/secure-coding.md §22, `GalleryService.othersVotesVisible`), beside an admin who
  * does not judge it. A characterisation: it pins what the pages, the confirmations and the jobs' answers say today.
  * These two changes are offered to such an admin (docs/plans/2026-12-04-jurors-and-voting.md, Review Focus 3), on
  * purpose (the maintainer, 2026-12-08: a contest's only admin who also judges must be able to administer it, assigning
  * files included; secure-coding §22); since the maintainer's decision of 2026-12-10, the source and filters, the
  * jurors per file, the rating, disqualifying, those jobs and the change log too, their figures as an admin who does
  * not judge sees them (the maintainer's decisions of 2026-12-10, secure-coding §22). A change of what these flows show
  * such an admin changes this spec with it.
  *
  * Through the router, jobs run inline. Three open rounds of one contest, each judged by two jurors and by an admin:
  *  - `all`: yes/no, every file to every juror (8 files); juror1 selected 2 and rejected 1, juror2 selected 1;
  *  - `shares`: yes/no, one juror per file; juror1 has files 1-3 (1 selected), juror2 4-6 (1 rejected), the admin 7-8;
  *    two files deleted on Commons with juror1's votes set aside (one cast, one not); file 11 waits for a juror;
  *  - `rated`: rated 1-5, every file to every juror (3 files); juror1 rated 2.
  */
class OwnVotesJurorChangesSpec extends AppDbSpec {

  /** `files`: the contest's 11 files' page ids, in order: [[file]] the n-th (from 1), [[number]] a page id's n. */
  private case class Fx(admin: User, judge: User, juror1: User, juror2: User, candidate: User, root: User,
      all: Round, shares: Round, rated: Round, contestId: Long, files: Seq[Long]) {
    def file(n: Int): Long = files(n - 1)
    def number(pageId: Long): Int = files.indexOf(pageId) + 1
  }

  private def member(name: String, role: String, contestId: Long): User =
    TestData.createAccount(User(name, Unique.email(name), None, Set(role), Some(TestPasswords.secretHash),
      Some(contestId)))

  private def setUp(): Fx = {
    val contestId = newContest().getId
    val files = Unique.pageIds(11)
    def p(n: Int): Long = files(n - 1)
    TestData.insertImages(files.zipWithIndex.map { case (id, i) =>
      Image(id, s"File:Image${i + 1}.jpg", None, None, 640, 480, Some(s"12-345-${i + 1}"))
    })
    val admin = member("admin", "admin", contestId)
    // an admin of the contest with a row among each round's jurors and files of their own
    val judge = member("judge", "admin", contestId)
    val juror1 = member("juror1", "jury", contestId)
    val juror2 = member("juror2", "jury", contestId)
    // a juror of the contest in none of its rounds: the one to add
    val candidate = member("candidate", "jury", contestId)
    val root = TestData.createAccount(User("root", Unique.email("root"), None, Set(User.ROOT_ROLE), Some("hash")))
    def round(number: Int, name: String, distribution: Int, rates: Rates): Round = {
      val r = TestData.insertRound(
        Round(None, number, Some(name), contestId, distribution = distribution, rates = rates, active = true))
      TestData.addRoundUsers(r, Seq(juror1, juror2, judge).map(u => RoundUser(r.getId, u.getId, "jury", active = true)))
      roundDao.findById(r.getId).get
    }
    // the files by number (from 1), each with its rate
    def give(r: Round, u: User, rates: (Int, Int)*): Unit =
      rates.foreach { case (n, rate) => TestData.insertVote(p(n), rate, u.getId, r.getId) }
    val all = round(1, "All", 0, Round.binaryRound)
    give(all, juror1, (1 to 8).map(n => n -> (if (n <= 2) 1 else if (n == 3) -1 else 0)): _*)
    give(all, juror2, (1 to 8).map(n => n -> (if (n == 1) 1 else 0)): _*)
    give(all, judge, (1 to 8).map(n => n -> (if (n == 8) 1 else 0)): _*)
    val shares = round(2, "Shares", 1, Round.binaryRound)
    give(shares, juror1, 1 -> 1, 2 -> 0, 3 -> 0)
    give(shares, juror2, 4 -> -1, 5 -> 0, 6 -> 0)
    give(shares, judge, 7 -> 1, 8 -> 0)
    sql"UPDATE images SET deleted_at = NOW() WHERE page_id IN (${p(9)}, ${p(10)})".update()
    sql"""INSERT INTO round_image (round_id, page_id, status) VALUES (${shares.getId}, ${p(9)}, 'deleted'),
          (${shares.getId}, ${p(10)}, 'deleted'), (${shares.getId}, ${p(11)}, 'in')""".update()
    sql"""INSERT INTO vote_aside (page_id, jury_id, round_id, rate) VALUES (${p(9)}, ${juror1.getId}, ${shares.getId}, 1),
          (${p(10)}, ${juror1.getId}, ${shares.getId}, 0)""".update()
    val rated = round(3, "Rated", 0, Round.ratesById(5))
    give(rated, juror1, 1 -> 4, 2 -> 5, 3 -> 0)
    give(rated, juror2, 1 -> 0, 2 -> 0, 3 -> 0)
    give(rated, judge, 1 -> 0, 2 -> 0, 3 -> 3)
    Fx(admin, judge, juror1, juror2, candidate, root, all, shares, rated, contestId, files)
  }

  private def signed[A](request: FakeRequest[A], user: User)(implicit fx: Fx): FakeRequest[A] =
    request.signedInAs(user, Some(fx.contestId))

  private def get(app: Application, user: User, path: String, flash: Seq[(String, String)] = Nil)(implicit
      fx: Fx): Future[Result] =
    route(app, signed(FakeRequest(GET, path), user).withFlash(flash: _*).withCSRFToken).get

  private def post(app: Application, user: User, path: String, body: Seq[(String, String)])(implicit
      fx: Fx): Future[Result] =
    route(app, signed(FakeRequest(POST, path).withFormUrlEncodedBody(body: _*), user).withCSRFToken).get

  private def doc(result: Future[Result]): Document = Jsoup.parse(contentAsString(result))

  private def jurorsPath(r: Round) = s"/admin/rounds/${r.getId}/jurors"

  private val Absent = "(absent)"

  /** The words of the elements `css` finds, as shown (no help link's hidden text). */
  private def textOf(d: Document, css: String): String = {
    val found = d.select(css).asScala.map(HelpLinksCheck.visibleText).toSeq
    if (found.isEmpty) Absent else found.mkString(" ‖ ")
  }

  /** The jurors' table: for each juror, the cells from Files on and the row's links to a gallery or a list (not the
    * jury's changes' own links); then the totals.
    */
  private def table(d: Document): String = {
    val t = d.selectFirst("table.wlx-stat-table")
    val rows = t.select("tbody tr").asScala.map { tr =>
      val cells = tr.select("td").asScala.map(_.text).toSeq
      val lists =
        tr.select("a").asScala.count(a => !a.hasClass("round-juror-reassign") && !a.hasClass("round-juror-share"))
      s"${cells(1)}: ${cells.drop(4).mkString(" | ")} [lists $lists]"
    }
    val total =
      t.select("tfoot th").asScala.map(_.text).toSeq.drop(1).mkString(" | ") + s" [lists ${t.select("tfoot a").size}]"
    (rows.toSeq :+ s"total: $total").mkString("\n")
  }

  /** A form's address and hidden fields, as its button posts them (the CSRF token the request's own). */
  private def hidden(d: Document, formId: String): (String, Seq[(String, String)]) = {
    val form = d.getElementById(formId)
    form.attr("action") -> form.select("input[type=hidden]").asScala.map(i => i.attr("name") -> i.attr("value")).toSeq
      .filterNot(_._1 == "csrfToken")
  }

  private def said(result: Future[Result]): String = s"${status(result)} ${flash(result).get("success").getOrElse("")}"

  /** The example's contest's latest job: other examples' jobs stay (testing practices §2.1a). */
  private def latestJob()(implicit fx: Fx): Long =
    sql"SELECT MAX(id) FROM job WHERE contest_id = ${fx.contestId}".map(_.long(1)).single().get

  private val Ids = Set("roundId", "jurorId", "fromId")

  /** The job's status as its poll answers `user`: the HTTP status and, answered, the job's status, progress and its
    * details' counts (the files each receiver or donor gave or got as their sum; no account's or round's id).
    */
  private def jobSeen(app: Application, user: User, id: Long)(implicit fx: Fx): String = {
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
  private def jobRow(r: Round, by: User, params: JsObject, state: JsObject, progress: Progress)(implicit fx: Fx): Long = {
    val id = JobJdbc.insert(
      NewJob(RoundRebalanceHandler.Kind, Some(fx.contestId), Some(RoundDistributionHandler.SubjectType), r.id,
        Some(RoundDistributionHandler.dedupeKey(r.getId)), params = params, state = state, progress = progress,
        createdBy = by.id),
      owner = None)
    sql"UPDATE job SET status = 'running' WHERE id = $id".update()
    id
  }

  private def pages(r: Round, u: User, aside: Boolean = false): Seq[Long] = {
    val from = if (aside) sqls"vote_aside" else sqls"vote"
    sql"SELECT page_id FROM $from WHERE round_id = ${r.getId} AND jury_id = ${u.getId} ORDER BY page_id".map(
      _.long(1)).list()
  }

  /** The user as a session in the contest has them ([[Secured.sessionUser]]). */
  private def sessionOf(user: User)(implicit fx: Fx): User =
    Secured.withSeries(User.findById(user.getId).get, Some(fx.contestId.toString))

  private val AddShown = "#round-juror-add-figures, #round-juror-add-refused, #round-juror-add-locked"
  private val ReassignShown =
    "#round-juror-reassign-figures, #round-juror-reassign-refused, #round-juror-reassign-locked"
  private val ChangeLog = "#round-setting-changes li"

  /** What the page and the two changes show `viewer`, each under a name, in the order an admin meets them: the page,
    * the previews, the confirms with their jobs' answers and the change log, Pause/Resume, then a job that runs.
    */
  private def walk(app: Application, fx: Fx, viewer: User): Map[String, String] =
    // the jobs it leaves running ended: a running reassign or quorum change is seen by every later reader of the
    // active jobs in this JVM's database (an account join's check reads every running rebalance)
    try walkOn(app, fx, viewer)
    finally {
      val _ = sql"""UPDATE job SET status = ${JobStatus.Done}, owner = NULL
                    WHERE contest_id = ${fx.contestId} AND status IN (${JobStatus.active.toSeq})""".update()
    }

  private def walkOn(app: Application, fx: Fx, viewer: User): Map[String, String] = {
    import fx._
    implicit val inFx: Fx = fx
    val seen = Map.newBuilder[String, String]
    def see(name: String, text: String): Unit = seen += name -> text

    val actions = RoundJurorsPage.actionsOf(sessionOf(viewer), all)
    see("actions",
      Seq("round-juror-add-form", "round-juror-reassign-form", "round-juror-pause", "round-start-stop",
        "round-texts-save", "round-quorum-form", "round-rating-save", "round-source-preview-submit",
        "round-source-apply-submit")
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
    see("all: add, on the page",
      textOf(doc(get(app, viewer, jurorsPath(all), flash(added).data.toSeq)), "#flash-success"))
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
    val (allAction, allFields) =
      hidden(doc(get(app, viewer, jurorsPath(all) + s"?reassign=${juror1.getId}")), "round-juror-reassign-form")
    val removed = post(app, viewer, allAction, allFields)
    see("all: reassign, confirm", said(removed))
    see("all: reassign, job", jobSeen(app, viewer, latestJob()))

    // Pause/Resume of juror2, and the paused juror's "Resume and give a fair share…"
    val pause = pageRated.select("""form[action^="/round/setrounduser"]""").asScala
      .find(_.select(s"""input[value="${juror2.getId}"]""").size > 0).get
    val paused = post(app, viewer, pause.attr("action"),
      pause.select("input[type=hidden]").asScala.map(i => i.attr("name") -> i.attr("value")).toSeq.filterNot(
        _._1 == "csrfToken"))
    see("rated: pause", status(paused).toString)
    see("rated: resume with a fair share",
      textOf(doc(get(app, viewer, jurorsPath(rated) + s"?add=${juror2.getId}")), AddShown))

    // a job as it runs: a reassign's, its poll and its Cancel; then a change of the jurors per file's
    val running = jobRow(rated, admin,
      Json.obj("roundId" -> rated.getId, "from" -> juror1.getId, "receivers" -> Seq(juror2.getId),
        "by" -> admin.getId),
      Json.obj("phase" -> "move", "stopped" -> true, "given" -> Json.obj(juror2.getId.toString -> 1), "waiting" -> 1,
        "movedAny" -> true, "total" -> 3),
      Progress(Some(2), Some(3), Some("files")))
    see("rated: running reassign, job", jobSeen(app, viewer, running))
    val cancelled = post(app, viewer, s"/admin/jobs/$running/cancel", Seq("returnTo" -> jurorsPath(rated)))
    see("rated: running reassign, Cancel", s"${status(cancelled)} ${flash(cancelled).get("success").isDefined}")
    val quorum = jobRow(rated, admin,
      Json.obj("roundId" -> rated.getId, "action" -> "quorum", "from" -> 0, "to" -> 1,
        "by" -> admin.getId),
      Json.obj("added" -> 0, "removed" -> 4), Progress(Some(2), Some(7), Some("tasks")))
    see("rated: running jurors per file, job", jobSeen(app, viewer, quorum))
    seen.result()
  }

  /** The walk of the admin who judges the rounds, and of the admin who does not: each on the same contest, made anew. */
  private lazy val (judgeSaw, adminSaw) = (
    testDbApp { app =>
      val fx = setUp(); walk(app, fx, fx.judge)
    },
    testDbApp { app =>
      val fx = setUp(); walk(app, fx, fx.admin)
    }
  )

  // ---------------------------------------------------------------------------------------------------------------
  // The decision of 2026-12-10: an admin or root who judges an open round administers it as an admin who does not. Its
  // walk, of the six changes (source and filters, jurors per file, rating, disqualifying, those jobs, the change log),
  // and of what about votes stays closed.

  /** Who walks: the account that administers, and the account that judges the rounds in the judge's place (the judge,
    * or root, who then takes the judge's juror rows and votes, the judge's name too, so that every page names the same).
    */
  private final case class Walker(viewer: Fx => User, judging: Fx => User)

  private val AsJudge = Walker(_.judge, _.judge)
  private val AsRoot = Walker(_.root, _.root)
  private val AsAdmin = Walker(_.admin, _.judge)

  /** `x` takes `fx.judge`'s place in every round (its juror rows, its votes, its name). No membership: as the judge, an
    * admin, `x` is no eligible receiver of files (not in the contest's jury), so the changes' figures compare.
    */
  private def inJudgesPlace(fx: Fx, x: User): Unit = if (x.getId != fx.judge.getId) {
    sql"UPDATE round_user SET user_id = ${x.getId} WHERE user_id = ${fx.judge.getId}".update()
    sql"UPDATE vote SET jury_id = ${x.getId} WHERE jury_id = ${fx.judge.getId}".update()
    sql"UPDATE users SET fullname = 'spare' WHERE id = ${fx.judge.getId}".update()
    sql"UPDATE users SET fullname = 'judge' WHERE id = ${x.getId}".update()
  }

  /** The words of a change log's entries, without their times (`time — what`), the viewer's own name as "VIEWER" (the
    * walk's changes are the viewer's).
    */
  private def entries(d: Document, viewer: User): String = {
    val name = Pattern.quote(User.findById(viewer.getId).get.fullname)
    val found = d.select("#round-setting-changes li, #round-juror-changes li").asScala
      .map(_.text.replaceFirst("^.*? — ", "").replaceAll(s"\\bby $name\\b", "by VIEWER"))
      // a list of names in the order of the accounts' ids, which differ by walk: sorted
      .map(t =>
        "Files taken from: ([^;‖]+)".r.replaceAllIn(t,
          m =>
            Matcher.quoteReplacement(
              "Files taken from: " + m.group(1).split(", ").map(_.trim).sorted.mkString(", "))))
      .toSeq
    if (found.isEmpty) Absent else found.mkString(" ‖ ")
  }

  /** A POST's answer: its status and its message (success or error). */
  private def answered(result: Future[Result]): String =
    s"${status(result)} ${flash(result).get("success").orElse(flash(result).get("error")).getOrElse("")}"

  /** The round's latest job of `kind`, if it has one. */
  private def latestOf(kind: String, r: Round): Option[Long] =
    JobJdbc.latestBySubjects(kind, RoundDistributionHandler.SubjectType, Seq(r.getId)).get(r.getId).map(_.id)

  /** A failed job of `kind` on the round as stored (never run), asked by `by`. */
  private def failedRow(by: User, r: Round, kind: String, params: JsObject)(implicit fx: Fx): Long =
    sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state, created_by)
          VALUES ($kind, ${fx.contestId}, ${RoundDistributionHandler.SubjectType}, ${r.getId}, 'failed', ${Json.stringify(params)},
            '{}', ${by.getId})""".updateAndReturnGeneratedKey()

  /** What each of the six changes shows `walker`'s viewer of the open rounds, in the order an admin meets them, and
    * what of the votes they are shown. The contest: files 1-3 and 8 large, 4-7 small, all in its category; file 4 by a
    * board member; a fourth open round, `fresh`, with its jurors' tasks and no vote cast.
    */
  private def administer(app: Application, fx: Fx, walker: Walker): Map[String, String] = {
    import fx._
    implicit val inFx: Fx = fx
    val viewer = walker.viewer(fx)
    inJudgesPlace(fx, walker.judging(fx))
    val seen = Map.newBuilder[String, String]
    def see(name: String, text: String): Unit = seen += name -> text
    // given out by a fill (not added by hand, which a change of the source keeps)
    sql"UPDATE round_image SET added_how = ${RoundImageJdbc.AddedHow.Fill} WHERE round_id = ${all.getId}".update()
    sql"UPDATE images SET width = 3000, height = 2000 WHERE page_id IN (${file(1)}, ${file(2)}, ${file(3)}, ${file(8)})".update()
    sql"UPDATE images SET author = 'Board member' WHERE page_id = ${file(4)}".update()
    addToContestCategory(contestId, ImageJdbc.findByPageIds(files.take(8)).values.toSeq)
    TestData.createAccount(User("board", Unique.email("board"), None, Set(User.BOARD_ROLE), Some("hash"), Some(contestId),
      wikiAccount = Some("Board member")))
    val fresh = TestData.insertRound(
      Round(None, 4, Some("Fresh"), contestId, distribution = 0, rates = Round.binaryRound, active = true))
    TestData.addRoundUsers(fresh,
      Seq(juror1, juror2, walker.judging(fx)).map(u => RoundUser(fresh.getId, u.getId, "jury", active = true)))
    Seq(juror1, juror2, walker.judging(fx)).foreach(u =>
      (1 to 3).foreach(n => TestData.insertVote(file(n), 0, u.getId, fresh.getId)))
    // the files by number, as the expectations name them
    def inRound(r: Round) =
      RoundImageJdbc.pageIds(r.getId, RoundImageJdbc.Status.In).sorted.map(number).mkString(",")

    // the jurors per file's effect on the scores of the yes/no `all` and the rated `rated`, before anything changes
    // them: how many files with a grade above 0 a trim or a fill moves, shown to a judge as to any admin (the
    // maintainer's decision of 2026-12-10, secure-coding §22)
    Seq("yes/no" -> all, "rated" -> rated).foreach { case (name, r) =>
      val d = doc(get(app, viewer, jurorsPath(r) + "?perFile=2"))
      see(s"scores: $name, Assigned", textOf(d, "#round-quorum-scores [data-rule=assigned]"))
      see(s"scores: $name, the others", textOf(d, "#round-quorum-scores li:not([data-rule=assigned])"))
    }

    // 1. the source and filters of `all`: File rules' Which files, the preview (its page, its job), the apply (its job)
    val rules = doc(get(app, viewer, s"/admin/rounds/${all.getId}/rules"))
    // the button and Which files' reason, if any (a refusal would say it there)
    see("source: File rules",
      s"${rules.select("#round-source-preview-submit").size} " +
        textOf(rules, "#round-rules-files-reason"))
    val previewed = post(app, viewer, s"/admin/rounds/${all.getId}/source/preview",
      Seq("sourceMode" -> "all",
        "sourceControlsShown" -> "true", "minMpx" -> "1", "minSize" -> "No", "mediaType" -> MediaType.All,
        "sourcePreview" -> "true"))
    val previewStatus = status(previewed)
    val preview = SourcePreview.latestPreview(all.getId)
    see("source: preview", s"$previewStatus ${preview.map(_.status).getOrElse(Absent)}")
    val previewPage = preview.map(j =>
      get(app, viewer, s"/admin/rounds/${all.getId}/source/preview/${j.id}?show=unvoted"))
    see("source: preview page",
      previewPage.fold(Absent)(p =>
        s"${status(p)} " +
          (if (status(p) == OK)
             s"${doc(p).select("[data-tasks]").size} tiles; " + textOf(doc(p), "#round-source-apply-counts")
           else "")))
    see("source: preview job", preview.fold(Absent)(j => jobSeen(app, viewer, j.id)))
    val applied =
      for (p <- previewPage if status(p) == OK; form <- Option(doc(p).getElementById("round-source-apply-form")))
        yield {
          val (action, fields) = hidden(doc(p), "round-source-apply-form")
          val voted = if (form.select("input[name=voted]").isEmpty) Nil else Seq("voted" -> "keep")
          answered(post(app, viewer, action, fields ++ voted :+ ("reason" -> "a change")))
        }
    see("source: apply", applied.getOrElse(Absent))
    see("source: apply job",
      latestOf(RoundMembershipHandler.Kind, all).fold(Absent)(jobSeen(app, viewer, _)))
    see("source: files after", inRound(all))

    // 2. the jurors per file of `rated`: the preview on Jurors and voting, its confirm, its job
    val perFile = doc(get(app, viewer, jurorsPath(rated) + "?perFile=2"))
    see("quorum: preview", textOf(perFile, "#round-jurors-per-file"))
    val quorum = Option(perFile.getElementById("round-quorum-form")).map { _ =>
      val (action, fields) = hidden(perFile, "round-quorum-form")
      answered(post(app, viewer, action, fields))
    }
    see("quorum: confirm", quorum.getOrElse(Absent))
    see("quorum: job", latestOf(RoundRebalanceHandler.Kind, rated).fold(Absent)(jobSeen(app, viewer, _)))
    see("quorum: after", roundDao.findById(rated.getId).get.distribution.toString)

    // 3. the vote type and highest rate of `fresh` (no vote cast): its section, its save
    val rating = doc(get(app, viewer, jurorsPath(fresh)))
    see("rating: section",
      textOf(rating, "#round-jurors-rating") + s" [form ${rating.select("form#round-rating-save").size}]")
    val ratingSave = Option(rating.getElementById("round-rating-save")).map { _ =>
      val (action, fields) = hidden(rating, "round-rating-save")
      answered(post(app, viewer, action,
        fields.filterNot(f => Set("voteType", "maxRate")(f._1)) ++
          Seq("voteType" -> "rated", "maxRate" -> "5")))
    }
    see("rating: save", ratingSave.getOrElse(Absent))
    see("rating: after", roundDao.findById(fresh.getId).get.rates.id.toString)

    // 4. disqualifying `shares`' file of a contest member: the File rules' box, the Disqualified tab, the press, its job
    val coiRules = doc(get(app, viewer, s"/admin/rounds/${shares.getId}/rules"))
    see("coi: File rules' box",
      textOf(coiRules, "#round-rules-coi .wlx-rules-reason") +
        s" [disabled ${coiRules.select("#round-rules-coi input[name=excludeCoi][disabled]").size}]")
    val dqTab = doc(get(app, viewer, s"/admin/rounds/${shares.getId}/files?tab=dq"))
    see("coi: tab",
      s"${dqTab.select("form#coi-disqualify").size} " + textOf(dqTab, "#coi-disqualify-refused, #coi-requalify-refused"))
    see("coi: disqualify",
      answered(post(app, viewer, s"/admin/rounds/${shares.getId}/conflicts/disqualify", Seq("all" -> "true"))))
    see("coi: job",
      latestOf(RoundConflictsHandler.Kind, shares).fold(Absent)(jobSeen(app, viewer, _)))
    see("coi: disqualified", RoundImageJdbc.disqualified(shares.getId).map(d => number(d.pageId)).mkString(","))

    // 5. those jobs failed: their poll, Cancel and Retry, and the pages that draw them (the Rounds page, the Disqualified tab);
    // asked by another admin, whose name the change log's entries then show to each walker alike
    val other = member("other", "admin", contestId)
    val failed = Seq(
      "source edit" -> failedRow(other, fresh, RoundMembershipHandler.Kind,
        Json.obj("roundId" -> fresh.getId,
          "previewJobId" -> 0, "action" -> "source_edit", "voted" -> "keep", "reason" -> "Why")),
      "preview" -> failedRow(other, fresh, SourcePreview.Kind, Json.obj("roundId" -> fresh.getId)),
      "jurors per file" -> failedRow(other, fresh, RoundRebalanceHandler.Kind,
        Json.obj("roundId" -> fresh.getId,
          "action" -> RoundRebalanceHandler.Action.Quorum, "from" -> 0, "to" -> 2)),
      "conflicts" -> failedRow(other, fresh, RoundConflictsHandler.Kind,
        Json.obj("roundId" -> fresh.getId,
          "action" -> RoundConflictsHandler.Action.Disqualify, "asked" -> 1)))
    val conflictsId = failed.last._2
    val row = doc(get(app, viewer, s"/admin/rounds?contestId=$contestId")).selectFirst(
      s"tbody tr.round-row[data-round=${fresh.getId}]")
    see("jobs: Rounds page",
      Seq(s""".job-status[data-src="/admin/jobs/$conflictsId"]""",
        s"""form[action="/admin/jobs/$conflictsId/cancel"]""", s"""form[action="/admin/jobs/$conflictsId/retry"]""")
        .map(css => row.select(css).size).mkString(" "))
    see("jobs: Disqualified tab",
      doc(get(app, viewer, s"/admin/rounds/${fresh.getId}/files?tab=dq"))
        .select("#coi-job .job-status, #coi-job form").size.toString)
    see("jobs: answers",
      failed.map { case (name, id) =>
        val poll = status(get(app, viewer, s"/admin/jobs/$id"))
        val retry = status(post(app, viewer, s"/admin/jobs/$id/retry", Seq("returnTo" -> "/admin/rounds")))
        val cancel = status(post(app, viewer, s"/admin/jobs/$id/cancel", Seq("returnTo" -> "/admin/rounds")))
        s"$name: poll $poll, retry $retry, cancel $cancel"
      }.mkString("\n"))

    // 6. the change log on Statistics: the viewer's changes above, and an add of a juror by another admin
    val (addAction, addFields) =
      hidden(doc(get(app, other, jurorsPath(shares) + s"?add=${candidate.getId}")), "round-juror-add-form")
    status(post(app, other, addAction, addFields))
    Seq(all, shares, rated, fresh).foreach(r =>
      see(s"change log: ${r.name.getOrElse("")}", entries(doc(get(app, viewer, s"/roundstat/${r.getId}")), viewer)))

    // and of the votes: the galleries of all jurors and of another juror, the statistics' table
    see("votes: galleries",
      Seq(s"/gallery/round/${all.getId}/user/0/page/1",
        s"/gallery/round/${all.getId}/user/${juror1.getId}/page/1", s"/byrate/round/${all.getId}/user/0/page/1")
        .map(p => status(get(app, viewer, p))).mkString(" "))
    see("votes: statistics' table", table(doc(get(app, viewer, s"/roundstat/${rated.getId}"))))
    seen.result()
  }

  /** The walks of the admin who judges the rounds, of root in the judge's place, and of the admin who does not judge. */
  private lazy val (judgeDid, rootDid, adminDid) = (
    testDbApp { app =>
      val fx = setUp(); administer(app, fx, AsJudge)
    },
    testDbApp { app =>
      val fx = setUp(); administer(app, fx, AsRoot)
    },
    testDbApp { app =>
      val fx = setUp(); administer(app, fx, AsAdmin)
    }
  )

  /** The lines of an area of the walk where the admin who judges, or root who judges, saw other than the admin who does
    * not judge: each with the three, for the failure's message.
    */
  private def differing(prefix: String): Seq[String] =
    adminDid.keys.filter(_.startsWith(prefix)).toSeq.sorted.flatMap { name =>
      Option.when(judgeDid(name) != adminDid(name) || rootDid(name) != adminDid(name))(
        s"$name\n  judge: ${judgeDid(name)}\n  root:  ${rootDid(name)}\n  admin: ${adminDid(name)}")
    }

  /** What the two changes themselves show: their previews, confirmations and jobs' answers. */
  private val Changes = Seq("all: add", "shares: add, donors", "shares: add", "all: reassign, files", "all: reassign",
    "shares: reassign, files", "shares: reassign, receivers", "shares: reassign", "all: add, confirm",
    "all: add, on the page",
    "all: add, job", "shares: reassign, confirm", "shares: reassign, job", "all: reassign, confirm",
    "all: reassign, job",
    "rated: pause", "rated: resume with a fair share", "rated: running reassign, job", "rated: running reassign, Cancel",
    "shares: waiting")

  "an admin who judges an open round" should {

    "be offered every action of the round an admin who does not judge it is: the add, the reassign, Pause/Resume, the jurors per file, the source and filters; the rating refused for the same reason, a vote cast [2026-12-10]" in {
      (judgeSaw("actions") === adminSaw("actions")) and
        // the other admin: only the rating refused, as a vote is cast
        (adminSaw("actions").linesIterator.filterNot(_.endsWith("=Offered")).toSeq === Seq(
          "round-rating-save=Refused(round.rates.locked.voted)"))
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
        (judgeSaw("shares: reassign, confirm") must startWith(
          "303 juror1's files in round “Shares” reassigned: 3 given, 0 waiting for a juror.")) and
        (judgeSaw(
          "shares: reassign, job") === "200 done 3/3 files: aside=1, given=2, moved=2, removed=0, waiting=0") and
        (judgeSaw("all: reassign, confirm") must contain("5 unrated files were removed from them.")) and
        (judgeSaw("all: reassign, job") === "200 done 5/5 files: aside=0, given=0, moved=0, removed=5, waiting=0")
    }

    "be answered the poll and the Cancel of a reassign's job as it runs, and the poll of a change of the jurors per file, as the other admin [2026-12-10]" in {
      (judgeSaw(
        "rated: running reassign, job") === "200 running 2/3 files: aside=0, given=1, moved=1, removed=0, waiting=1") and
        (judgeSaw("rated: running reassign, Cancel") === "303 true") and
        (judgeSaw("rated: running jurors per file, job") === adminSaw("rated: running jurors per file, job")) and
        (adminSaw(
          "rated: running jurors per file, job") === "200 running 2/7 tasks: above=0, added=0, from=0, removed=4, short=0, to=1")
    }

    "see the changes' entries in the round's change log while it is open, with their names and counts, as the other admin [2026-12-10]" in {
      forall(Seq(judgeSaw, adminSaw)) { saw =>
        (saw("all: add, change log") must contain("adding a juror finished: candidate; Files given out: 8")) and
          (saw("shares: reassign, change log") must contain(
            "reassigning a juror's files finished: juror1; Files moved: 3"))
      }
    }
  }

  "an admin or root who judges an open round (the maintainer's decision of 2026-12-10)" should {

    "change its source and filters as an admin who does not judge it: File rules' Which files, the preview's page, tiles and job, the apply and its job [area 1]" in {
      (differing("source: ") must beEmpty) and
        (adminDid("source: File rules") === s"1 $Absent") and
        (adminDid("source: preview page") must startWith("200 ")) and
        (adminDid("source: apply") must startWith("303")) and (adminDid("source: files after") === "1,2,3,8")
    }

    "change its jurors per file as an admin who does not judge it: the preview's figures, the confirm, its job [area 2]" in {
      (differing("quorum: ") must beEmpty) and (adminDid("quorum: confirm") must startWith("303")) and
        (adminDid("quorum: after") === "2")
    }

    "see the jurors per file's effect on the scores with the same figures as an admin who does not judge it, on a yes/no and a rated round [the maintainer's decision of 2026-12-10]" in {
      val rounds = Seq("yes/no", "rated")
      // files 1, 2 and 8 (yes/no) and 1-3 (rated) have a grade above 0, each loses an unrated task: the three see it
      (rounds.flatMap(n => Seq(adminDid, judgeDid, rootDid).map(_(s"scores: $n, Assigned"))) must
        contain(contain("3 files' averages rise")).forall) and
        (differing("scores: ") must beEmpty)
    }

    "change its vote type and highest rate as an admin who does not judge it, while no vote is cast [area 3]" in {
      (differing("rating: ") must beEmpty) and (adminDid("rating: save") must startWith("303")) and
        (adminDid("rating: after") === "5")
    }

    "disqualify its files as an admin who does not judge it: File rules' box, the Disqualified tab, the press, its job [area 4]" in {
      (differing("coi: ") must beEmpty) and (adminDid("coi: File rules' box") === s"$Absent [disabled 0]") and
        (adminDid("coi: disqualify") must startWith("303")) and (adminDid("coi: disqualified") === "4")
    }

    "see, cancel and retry those jobs as an admin who does not judge it: their poll, Cancel and Retry, the Rounds page's and the Disqualified tab's buttons [area 5]" in {
      (differing("jobs: ") must beEmpty) and (adminDid("jobs: Rounds page") must not(beEqualTo("0 0 0"))) and
        (adminDid("jobs: Disqualified tab") must not(beEqualTo("0"))) and
        (adminDid("jobs: answers").linesIterator.toSeq must contain(startWith("conflicts: poll 200")).atLeastOnce)
    }

    "read the round's change log on Statistics, with its entries' names, as an admin who does not judge it [area 6]" in {
      (differing("change log: ") must beEmpty) and
        (adminDid("change log: Shares") must contain("adding a juror finished: candidate")) and
        (adminDid("change log: Shares") must contain(
          "juror added by other: candidate; Files taken from: judge, juror1, juror2"))
    }

    "still see no other juror's votes: the galleries of all jurors and of another juror refused, the statistics' table without the others' votes [what must hold, 2]" in {
      def othersListed(t: String) = t.linesIterator.filterNot(l => l.startsWith("judge:") || l.startsWith("total:"))
        .exists(l => !l.endsWith("[lists 0]"))
      // refused as today (GalleryService.viewAs: another juror's votes)
      (Seq(judgeDid, rootDid).map(_("votes: galleries")) === Seq("403 403 403", "403 403 403")) and
        (adminDid("votes: galleries") === "200 200 200") and
        // the same rows of the others, in each account's order (root, in the judge's place without the judge's
        // membership, has no row of its own)
        (Seq(judgeDid, rootDid).map(
          _("votes: statistics' table").linesIterator.filterNot(_.startsWith("judge:")).toSeq.sorted)
          .distinct.size === 1) and
        (othersListed(judgeDid("votes: statistics' table")) must beFalse) and
        (othersListed(adminDid("votes: statistics' table")) must beTrue)
    }
  }

  "root with a juror's membership in the contest, a juror of the open round" should {

    "get a juror's unrated files by ticking themself as the receiver, and read the reassign's counts in the contest's change log" in {
      testDbApp { app =>
        implicit val fx: Fx = setUp()
        import fx._
        TestData.addMembership(root.getId, contestId, User.JURY_ROLE)
        TestData.addRoundUsers(shares, Seq(RoundUser(shares.getId, root.getId, "jury", active = true)))
        val judges = !GalleryService.othersVotesVisible(sessionOf(root), shares)
        val preview =
          doc(get(app, root, jurorsPath(shares) + s"?reassign=${juror1.getId}&picked=1&receiver=${root.getId}"))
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
          (before must beEmpty) and (pages(shares, root) === Seq(file(2), file(3))) and
          (pages(shares, root, aside = true) === Seq(file(10))) and
          (pages(shares, juror1) === Seq(file(1))) and
          (log must contain("Round 2: juror1; Files moved: 3; Files left waiting for a juror: 0"))
      }
    }
  }
}
