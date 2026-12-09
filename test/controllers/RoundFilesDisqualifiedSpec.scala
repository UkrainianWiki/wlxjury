package controllers

import controllers.CsrfTestApp.{token, withCsrfApp}
import db.scalikejdbc._
import flow.{Availability, Phase, RoundActions, Viewer}
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.i18n.{Lang, MessagesApi}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.series.{ContestSeries, SeriesAdmins}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Matching files' Disqualified tab, `…/files?tab=dq` (design D, step 4, part 2; docs/plans/2026-12-05-matching-files.md,
  * task 4), and the forms it posts: the round's conflicts of interest, its disqualified files with why and "now", and
  * its history, as the retired page "Disqualified files" (`…/conflicts`, now a redirect) showed them, inside the page
  * (its header, its head, its tabs). Disqualify and Requalify as `flow.RoundActions` offers them (the reason in the
  * button's place where refused, nothing to an organizer), each file's name a link to its large view in the list it is
  * in now, which leads back to the tab (`back=dq`); the header's Stop lands back on the tab it was pressed on. The
  * examples of the retired page's spec (`RoundConflictsAuthorizationSpec`) are here, at the tab, each named as it was.
  */
class RoundFilesDisqualifiedSpec extends PlaySpecification with PlayTestDb with RoundPhaseFixtures {

  sequential

  // ---------------------------------------------------------------------------------------------------------------
  // The retired page's fixture: contest 10, files 1 and 2 by its board member, 3 by nobody, in a stopped round with
  // its juror's votes; its organizer and admin; contest 20 with its own admin and round; root.

  private val contestId = 10L

  private def member(email: String, role: String, contest: Long = contestId, account: Option[String] = None): User =
    User.create(User(email, email, None, Set(role), Some(services.PasswordHasher.default.hash("secret")), Some(contest),
      wikiAccount = account))

  private def setUp(): (Round, Round) = {
    createContests(contestId, 20)
    imageDao.batchInsert(Seq(1L, 2L, 3L).map(i => Image(i, s"File:Image$i.jpg", None, None, 640, 480, Some(s"12-345-$i"),
      author = Option.when(i < 3)("Board member"))))
    val juror = member("juror@example.com", "jury")
    member("organizer@example.com", "organizer")
    member("admin@example.com", "admin")
    member("board@example.com", User.BOARD_ROLE, account = Some("Board member"))
    member("other-admin@example.com", "admin", contest = 20)
    User.create(User("root@example.com", "root@example.com", None, Set(User.ROOT_ROLE), Some("hash")))
    val round = roundDao.create(Round(None, 1, Some("R"), contestId, active = false))
    val other = roundDao.create(Round(None, 1, Some("O"), 20, active = false))
    Seq(1L, 2L, 3L).foreach(p => VoteJdbc.create(p, p.toInt, juror.getId, round.getId))
    (round, other)
  }

  private def disqualified(round: Round): Seq[Long] = RoundImageJdbc.disqualified(round.getId).map(_.pageId)

  private def voted(round: Round): Set[Long] = VoteJdbc.byRound(round.getId).map(_.pageId).toSet

  private def request(method: String, email: Option[String], path: String, body: Seq[(String, String)]) = {
    val r = FakeRequest(method, path).withFormUrlEncodedBody(body: _*)
    // another contest's admin signs in to theirs
    val contest = if (email.exists(_.startsWith("other-"))) 20L else contestId
    email.fold(r)(e => r.withSession(Secured.UserName -> e, Secured.CurrentContestId -> contest.toString)).withCSRFToken
  }

  private def post(app: Application, email: Option[String], path: String, body: (String, String)*): Future[Result] =
    route(app, request(POST, email, path, body)).get

  private def get(app: Application, email: String, path: String): Future[Result] =
    route(app, request(GET, Some(email), path, Nil)).get

  private def doc(app: Application, email: String, path: String): Document = Jsoup.parse(contentAsString(get(app, email, path)))

  private def tab(r: Long) = s"/admin/rounds/$r/files?tab=dq"
  private def files(r: Long) = s"/admin/rounds/$r/files"
  private def old(r: Long) = s"/admin/rounds/$r/conflicts"
  private def disqualify(r: Long) = s"/admin/rounds/$r/conflicts/disqualify"
  private def requalify(r: Long) = s"/admin/rounds/$r/conflicts/requalify"

  private val both = Seq("pageId[]" -> "1", "pageId[]" -> "2")
  private val mistaken = "reason" -> RoundConflicts.RequalifyReason.MistakenMatch

  private def messages(app: Application) = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))

  /** The levels of the page's headings in order, and the first one that skips a level (h2 after h4 is fine). */
  private def skipped(d: Document): Option[String] = {
    val levels = d.select("h1, h2, h3, h4, h5, h6").asScala.toSeq.map(_.tagName.drop(1).toInt)
    levels.zip(levels.drop(1)).collectFirst { case (a, b) if b > a + 1 => s"h$a then h$b" }
  }

  // ---------------------------------------------------------------------------------------------------------------
  // The accounts of a phase contest, as RoundFilesPageSpec makes them.

  private final case class Who(name: String, user: Option[User], current: Option[Long])

  private final case class Accounts(admin: Who, root: Who, organizer: Who, juror: Who, adminJuror: Who, seriesAdmin: Who,
      seriesOrganizer: Who, otherAdmin: Who, inactive: Who, signedOut: Who) {
    def all: Seq[Who]   = Seq(admin, root, organizer, juror, adminJuror, seriesAdmin, seriesOrganizer, otherAdmin, inactive, signedOut)
    def staff: Set[Who] = Set(admin, root, organizer, adminJuror, seriesAdmin, seriesOrganizer)
  }

  private def accounts(c: PhaseContest): Accounts = {
    val other  = phaseContest("WLE", "Nepal")
    val series = ContestSeries.createSeriesTx("Ukraine", Some("wlm"), Some("Ukraine"), None, c.root.getId).toOption.get
    require(ContestSeries.setSeries(c.id, Some(series), c.root.getId, None).isRight, "the contest in the series")
    def grantee(account: String) =
      User.create(User(s"$account@example.com", s"$account@example.com", None, Set(User.ORG_COM_ROLES.head), Some("hash"), c.contest.id))
    def granted(account: String, fromYear: Int) = {
      val u = grantee(account)
      require(SeriesAdmins.grant(c.root, series, u.getId, Some(fromYear), None).isRight, s"the grant from $fromYear")
      UserContestJdbc.delete(u.getId, c.id)
      u
    }
    val seriesAdmin     = granted("series-admin", c.contest.year)
    val seriesOrganizer = granted("series-organizer", c.contest.year + 1)
    val former          = User.create(User("former-admin@example.com", "former-admin@example.com", None, Set(User.ADMIN_ROLE), Some("hash"), c.contest.id))
    UserContestJdbc.updateRole(former.getId, c.id, User.NO_ROLE)
    def in(name: String, u: User) = Who(name, Some(u), Some(c.id))
    Accounts(in("admin", c.admin), in("root", c.root), in("organizer", c.organizer), in("juror", c.jurors.head),
      in("admin-juror", c.adminJuror), in("series-admin", seriesAdmin), in("series-organizer", seriesOrganizer),
      Who("other-admin", Some(other.admin), Some(other.id)), in("inactive", former), Who("signed-out", None, None))
  }

  private def signed(who: Who, base: FakeRequest[play.api.mvc.AnyContentAsEmpty.type]) =
    who.user.fold(base)(u => base.withSession((Seq(Secured.UserName -> u.email) ++
      who.current.map(Secured.CurrentContestId -> _.toString)): _*)).withCSRFToken

  private def getAs(app: Application, who: Who, path: String): Future[Result] = route(app, signed(who, FakeRequest(GET, path))).get

  /** What a page answers: "200", "403", "404", "sign-in" (a redirect to the sign-in page), or "303 to …". */
  private def answer(result: Future[Result]): String = status(result) match {
    case SEE_OTHER | FOUND if redirectLocation(result).exists(_.startsWith("/auth")) => "sign-in"
    case SEE_OTHER | FOUND => s"${status(result)} to ${redirectLocation(result).getOrElse("")}"
    case code => code.toString
  }

  /** A conflict of interest in each of `c`'s rounds that have its file 2 (a file of its board member's), and its file 3
    * disqualified (left out by a change of the round's files) in `r`.
    */
  private def conflictsIn(c: PhaseContest, rounds: Seq[Round]): Unit = {
    if (User.findByEmail(s"board-${c.id}@example.com").isEmpty)
      User.create(User(s"board-${c.id}@example.com", s"board-${c.id}@example.com", None, Set(User.BOARD_ROLE), Some("hash"),
        c.contest.id, wikiAccount = Some("Board member")))
    DB.autoCommit { implicit s =>
      sql"UPDATE images SET author = 'Board member' WHERE page_id = ${c.id * 1000 + 2}".update()
      rounds.foreach(r => sql"""UPDATE round_image SET status = ${RoundImageJdbc.Status.Dq}, dq_code = 'source',
        dq_detail = 'job 1', dq_at = NOW(3) WHERE round_id = ${r.getId} AND page_id = ${c.id * 1000 + 3}""".update())
    }
  }

  "the Disqualified tab of Matching files" should {

    "open for exactly those who open the page: the old page's check and the page's answer the same for every kind of account, a series' derived roles too [the tab's viewers]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val r = roundIn(c, Phase.Stopped)
        val checks = for (who <- a.all; user <- who.user) yield {
          // the user as the action's builder passes them, with a series grant's derived role (`derived = true` on both)
          val inRound = Secured.inContest(Secured.withDerivedRoles(sessionOf(user, who.current.getOrElse(c.id))), r.contestId)
          (who.name, inRound.canViewRoundConflicts(r.contestId), RoundReviewController.mayOpen(inRound, r))
        }
        val pages = a.all.map { who =>
          val expected = if (a.staff(who)) "200" else if (who == a.signedOut) "sign-in" else "403"
          (who.name, answer(getAs(app, who, tab(r.getId))), expected)
        }
        // the two builders' roles are one set, and the two checks after them answer the same for every account
        (RoundReviewController.ViewRoles === User.RoundConflictsRoles) and
          (checks.filter { case (_, conflicts, page) => conflicts != page } must beEmpty) and
          (checks.collect { case (name, true, true) => name }.toSet === a.staff.map(_.name)) and
          (pages.filter { case (_, got, expected) => got != expected } must beEmpty)
      }
    }

    "show Disqualify and Requalify exactly where flow.RoundActions offers them, the reason in their place where it refuses, nothing to an organizer; no note of its own about stopping; no Stop of its own; for a round of every phase [Review Focus: offered means allowed]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val rounds = Phase.all.map(phase => phase -> roundIn(c, phase))
        conflictsIn(c, rounds.map(_._2))
        val m = messages(app)
        val viewers = Seq(a.admin, a.root, a.organizer, a.adminJuror, a.seriesAdmin, a.seriesOrganizer)
        val seen = for ((phase, round) <- rounds; who <- viewers) yield {
          val session  = Secured.withDerivedRoles(sessionOf(who.user.get, c.id))
          val viewer   = RoundViewers.of(session, round)
          val stored   = Round.findById(round.getId).get
          val expected = viewer.fold(Map.empty[String, Availability])(v =>
            RoundActions.of(RoundPhases.read(stored), v, RoundActionFacts.read(session, stored)))
          val res = getAs(app, who, tab(round.getId))
          val d   = Jsoup.parse(contentAsString(res))
          def shown(action: String, table: String): Option[String] = {
            val rows    = d.select(s"#$table tbody tr").size
            val form    = Option(d.getElementById(action)).filter(_.tagName == "form")
            val boxes   = d.select(s"input[form=$action]").size
            val reason  = Option(d.getElementById(s"$action-refused")).map(_.text.trim)
            val want    = expected.getOrElse(action, Availability.Hidden)
            val ok = if (rows == 0) form.isEmpty && reason.isEmpty && boxes == 0
              else want match {
                case Availability.Offered     => form.isDefined && boxes == rows && reason.isEmpty
                case Availability.Refused(key) => form.isEmpty && boxes == 0 && reason.contains(m(key, stored.number))
                case Availability.Hidden      => form.isEmpty && boxes == 0 && reason.isEmpty
              }
            Option.when(!ok)(s"${phase.id}, ${who.name}: $action is $want, the tab has form ${form.isDefined}, " +
              s"$boxes boxes of $rows rows, reason $reason")
          }
          (phase, who.name, status(res), viewer,
            Seq(shown("coi-disqualify", "coi-people"), shown("coi-requalify", "coi-disqualified")).flatten ++
              // the reason in the buttons' place is the one message (no note of its own about stopping the round)
              Option.when(d.select(".alert").asScala.exists(_.text.contains("Stop the round")))(s"${phase.id}, ${who.name}: a note to stop") ++
              Option.when(d.getElementById("coi-round-stop") != null)(s"${phase.id}, ${who.name}: a Stop of its own") ++
              Option.when(contentAsString(res).contains("confirm-submit.js"))(s"${phase.id}, ${who.name}: confirm-submit.js") ++
              Option.when(d.select("h1").size != 1)(s"${phase.id}, ${who.name}: ${d.select("h1").size} h1") ++
              skipped(d).map(s => s"${phase.id}, ${who.name}: $s") ++
              Option.when(d.getElementById("coi") == null || d.getElementById("coi").tagName != "h2")(s"${phase.id}, ${who.name}: no h2#coi") ++
              Option.when(d.getElementById("gallery") != null)(s"${phase.id}, ${who.name}: a gallery") ++
              Option.when(d.getElementById("round-review-dq-why") != null)(s"${phase.id}, ${who.name}: why they were disqualified"))
        }
        val problems = seen.flatMap(_._5)
        def offered(v: Viewer) = seen.collect { case (phase, _, _, Some(`v`), _) if phase == Phase.Stopped => phase }
        // the phases whose fixture round had rows in both tables (a conflict and a disqualified file): every phase but those
        // whose round has no file (no files matched; a creation that failed, was cancelled or did not finish), where
        // neither table has a row to act on
        val withRows = rounds.collect { case (phase, round) if {
            val d = Jsoup.parse(contentAsString(getAs(app, a.admin, tab(round.getId))))
            d.select("#coi-matches tbody tr").size > 0 && d.select("#coi-disqualified tbody tr").size > 0
          } => phase }.toSet
        (withRows === (Phase.all.toSet -- Set[Phase](Phase.NoFiles, Phase.CreationFailed, Phase.CreationCancelled,
          Phase.CreationIncomplete))) and
        (seen.filter(_._3 != OK).map(s => s"${s._1.id}, ${s._2}: ${s._3}") must beEmpty) and (problems must beEmpty) and
          // not by seeing nothing: the forms in a stopped round and in an open one (part 3) for its admin, the reason in
          // the open one for the admin who judges it
          (Jsoup.parse(contentAsString(getAs(app, a.admin, tab(rounds.toMap.apply(Phase.Stopped).getId))))
            .select("form#coi-disqualify, form#coi-requalify").size === 2) and
          (Jsoup.parse(contentAsString(getAs(app, a.admin, tab(rounds.toMap.apply(Phase.Open).getId))))
            .select("form#coi-disqualify, form#coi-requalify").size === 2) and
          (Jsoup.parse(contentAsString(getAs(app, a.adminJuror, tab(rounds.toMap.apply(Phase.Open).getId))))
            .select("#coi-disqualify-refused, #coi-requalify-refused").asScala.map(_.text).toSeq.distinct ===
            Seq(m("round.own.votes.changes"))) and
          (offered(Viewer.Admin) must not(beEmpty)) and
          // a round held by a job of its own: the tab's own words, about its job (review C1)
          (Jsoup.parse(contentAsString(getAs(app, a.admin, tab(rounds.toMap.apply(Phase.HeldOpen).getId))))
            .select("#coi-disqualify-refused").text === s"Round ${rounds.toMap.apply(Phase.HeldOpen).number}: a job is " +
            "changing its files or jurors. Disqualify or requalify once it has finished.") and
          // the organizer's tab: the tables, no form, no reason
          (Jsoup.parse(contentAsString(getAs(app, a.organizer, tab(rounds.toMap.apply(Phase.Stopped).getId))))
            .select("#coi-matches, #coi-disqualified").size === 2)
      }
    }

    "link each file's name to its large view in the list it is in now, which leads back to the tab, with the filter; a file in none of the lists is text [file links, back=dq]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        // file 4: a conflict deleted on Commons; file 3: disqualified (left out by a change of the files); file 1 in the
        // history (disqualified, then requalified: in); file 5: in the history, no longer in the round
        imageDao.batchInsert(Seq(4L, 5L).map(i => Image(i, s"File:Image$i.jpg", None, None, 640, 480, Some(s"12-345-$i"),
          author = Some("Board member"))))
        VoteJdbc.create(4L, 0, User.findByEmail("juror@example.com").head.getId, r)
        status(post(app, Some("admin@example.com"), disqualify(r), boardPerson)) === SEE_OTHER
        status(post(app, Some("admin@example.com"), requalify(r), "pageId[]" -> "1", "pageId[]" -> "2", mistaken)) === SEE_OTHER
        val admin = User.findByEmail("admin@example.com").head
        DB.autoCommit { implicit s =>
          sql"UPDATE round_image SET status = 'deleted' WHERE round_id = $r AND page_id = 4".update()
          sql"UPDATE round_image SET status = 'dq', dq_code = 'source', dq_detail = 'job 1', dq_at = NOW(3) WHERE round_id = $r AND page_id = 3".update()
          sql"""INSERT INTO round_image_event (round_id, page_id, action, code, prior_status, new_status, created_by)
                VALUES ($r, 5, 'disqualify', 'coi', 'in', 'dq', ${admin.getId})""".update()
        }
        val q = "status=active&type=rated"
        val d = doc(app, "admin@example.com", s"${tab(r)}&$q")
        def link(sel: String) = Option(d.selectFirst(sel)).map(_.attr("href"))
        // the first tab, `in`, is the route's default: not written
        def large(p: Long, t: String) = s"${files(r)}/file/$p?${if (t == "in") "" else s"tab=$t&"}back=dq&$q"
        val expected = Seq(
          "tr[data-coi-match=2] a" -> large(2, "in"),
          "tr[data-coi-match=4] a" -> large(4, "deleted"),
          "tr[data-dq=3] a"        -> large(3, "dq"))
        val opened = expected.map { case (_, url) =>
          val v = Jsoup.parse(contentAsString(get(app, "admin@example.com", url)))
          (status(get(app, "admin@example.com", url)), v.select("h1").text, v.select("[data-nav=gallery]").attr("href"),
            v.select("[data-nav=up], [data-nav=down]").asScala.map(_.attr("href")).filter(_ != "#").toSeq)
        }
        (expected.map { case (sel, _) => link(sel) } === expected.map { case (_, url) => Some(url) }) and
          // the history: file 1 is in the round, file 5 in none of its lists (text)
          (d.select("tr[data-event-page=1] a").asScala.map(_.attr("href")).toSet === Set(large(1, "in"))) and
          (d.select("tr[data-event-page=5] a").size === 0) and (d.select("tr[data-event-page=5]").size === 1) and
          (opened.map(_._1) === Seq(OK, OK, OK)) and
          (opened.map(_._2) === Seq("Image2.jpg", "Image4.jpg", "Image3.jpg")) and
          forall(opened)(o => o._3 === s"${tab(r)}&$q") and
          // previous and next keep the way back
          forall(opened.flatMap(_._4))(u => u must contain("back=dq"))
      }
    }

    "ignore a crafted back (a URL, dq with more, an unknown word) as if absent, never echoing it [file links, back=dq]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val plain = Jsoup.parse(contentAsString(get(app, "admin@example.com", s"${files(r)}/file/1?tab=in")))
          .select("[data-nav=gallery]").attr("href")
        val crafted = Seq("https%3A%2F%2Fevil.example%2F", "%2F%2Fevil.example", "dq%26x%3D1", "dqx", "nope")
        val seen = crafted.map { b =>
          val res  = get(app, "admin@example.com", s"${files(r)}/file/1?tab=in&back=$b")
          val html = contentAsString(res)
          val v    = Jsoup.parse(html)
          (b, status(res), v.select("[data-nav=gallery]").attr("href"), html.contains("evil.example"), html.contains("back="))
        }
        (plain === files(r)) and
          (seen.filterNot { case (_, code, back, evil, any) => code == OK && back == plain && !evil && !any } must beEmpty)
      }
    }

    "send a comment posted from a file's large view reached from the tab back to that large view, the way back to the tab kept, with the filter, for a round in review; a crafted back as today [file links, back=dq]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Ready)
        conflictsIn(c, Seq(round))
        val r = round.getId
        val q = "status=inactive&order=newest"
        val d = Jsoup.parse(contentAsString(getAs(app, a.admin, s"${tab(r)}&$q")))
        val large = d.select(s"tr[data-dq=${c.id * 1000 + 3}] a").attr("href")
        val form = Jsoup.parse(contentAsString(getAs(app, a.admin, large))).select("form#addComment").attr("action")
        def send(action: String) = route(app, FakeRequest(POST, action).withSession(Secured.UserName -> c.admin.email,
          Secured.CurrentContestId -> c.id.toString).withFormUrlEncodedBody("id" -> "0", "text" -> "a note").withCSRFToken).get
        val sent = send(form)
        val crafted = send(form.replace("back=dq", "back=https%3A%2F%2Fevil.example"))
        (large must contain("back=dq")) and (form must contain("back=dq")) and
          (status(sent) === SEE_OTHER) and
          (redirectLocation(sent) must beSome(s"${files(r)}/file/${c.id * 1000 + 3}?tab=dq&back=dq&$q#comments")) and
          (redirectLocation(crafted).getOrElse("") must startWith(s"${files(r)}/file/${c.id * 1000 + 3}?tab=dq")) and
          (redirectLocation(crafted).getOrElse("") must not(contain("evil"))) and
          (redirectLocation(crafted).getOrElse("") must not(contain("back=")))
      }
    }

    "answer its place menu's JSON for tab=dq with the 404 of an unknown tab (it has no place menu); a disqualified file's large view still opens among its neighbours [concern 7]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        DB.autoCommit(implicit s => sql"UPDATE round_image SET status = ${RoundImageJdbc.Status.Dq} WHERE round_id = $r AND page_id = 3".update())
        val dqJson  = get(app, "admin@example.com", s"${files(r)}/regions?tab=dq")
        val inJson  = get(app, "admin@example.com", s"${files(r)}/regions?tab=in")
        val unknown = get(app, "admin@example.com", s"${files(r)}/regions?tab=nope")
        val large   = get(app, "admin@example.com", s"${files(r)}/file/3?tab=dq&back=dq")
        (status(dqJson) === NOT_FOUND) and (contentAsString(dqJson) === contentAsString(unknown)) and
          (status(unknown) === NOT_FOUND) and (status(inJson) === OK) and
          (status(large) === OK) and
          (Jsoup.parse(contentAsString(large)).select("[data-nav=gallery]").attr("href") === tab(r))
      }
    }

    "read the tables only for its own tab, and no gallery for it; the statements per GET printed for the report [each tab reads its own data]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Open)
        conflictsIn(c, Seq(round))
        val r = round.getId
        def statements(who: Who, path: String): Seq[String] = {
          status(getAs(app, who, path)) // the first request warms what is cached
          val seen     = scala.collection.mutable.ListBuffer.empty[String]
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener = (sql, params, ms) => {
            seen.synchronized(seen += (sql + " " + params.mkString("[", ", ", "]"))); previous(sql, params, ms)
          }
          try status(getAs(app, who, path))
          finally GlobalSettings.queryCompletionListener = previous
          seen.synchronized(seen.toList)
        }
        val inAdmin  = statements(a.admin, files(r))
        val inOrg    = statements(a.organizer, files(r))
        val dqAdmin  = statements(a.admin, tab(r))
        val dqOrg    = statements(a.organizer, tab(r))
        val oldAdmin = statements(a.admin, old(r))
        val oldOrg   = statements(a.organizer, old(r))
        println(s"statements per GET: tab=in admin ${inAdmin.size}, organizer ${inOrg.size}; tab=dq admin ${dqAdmin.size}, " +
          s"organizer ${dqOrg.size}; …/conflicts admin ${oldAdmin.size}, organizer ${oldOrg.size}")
        def events(s: Seq[String]) = s.count(_.contains("FROM round_image_event"))
        def gallery(s: Seq[String]) = s.count(q => q.contains("ri.status = ?") && q.contains("[" + r))
        (events(inAdmin) === 0) and (events(inOrg) === 0) and (events(dqAdmin) === 1) and (events(dqOrg) === 1) and
          (gallery(dqAdmin) === 0) and (gallery(dqOrg) === 0) and (gallery(inAdmin) must beGreaterThan(0))
      }
    }
  }

  "the comment form on the files' large view [final review F8]" should {

    "be shown exactly where its POST takes the comment: a round given out, a file in it, while open; not for a disqualified or a deleted file, nor a stopped round; a round in review as before" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val open = roundIn(c, Phase.Open)
        val o = open.getId
        val (inFile, dqFile, deletedFile) = (c.id * 1000 + 1, c.id * 1000 + 3, c.id * 1000 + 4)
        DB.autoCommit { implicit s =>
          sql"UPDATE round_image SET status = 'dq', dq_code = 'manual', dq_at = NOW(3) WHERE round_id = $o AND page_id = $dqFile".update()
          sql"UPDATE round_image SET status = 'deleted' WHERE round_id = $o AND page_id = $deletedFile".update()
        }
        def view(who: Who, path: String) = Jsoup.parse(contentAsString(getAs(app, who, path)))
        def form(d: Document) = Option(d.selectFirst("form#addComment")).map(_.attr("action"))
        def send(action: String) = route(app, FakeRequest(POST, action).withSession(Secured.UserName -> c.admin.email,
          Secured.CurrentContestId -> c.id.toString).withFormUrlEncodedBody("id" -> "0", "text" -> "a note").withCSRFToken).get
        val inAction = form(view(a.admin, s"${files(o)}/file/$inFile?tab=in"))
        val organizerForm = form(view(a.organizer, s"${files(o)}/file/$inFile?tab=in"))
        val viewCodes = Seq(s"${files(o)}/file/$dqFile?tab=dq&back=dq", s"${files(o)}/file/$deletedFile?tab=deleted")
          .map(p => status(getAs(app, a.admin, p)))
        val dqView = view(a.admin, s"${files(o)}/file/$dqFile?tab=dq&back=dq")
        val deletedView = view(a.admin, s"${files(o)}/file/$deletedFile?tab=deleted")
        // a crafted POST for those files, from the in-file's form: refused as today
        val crafted = inAction.toSeq.flatMap(act => Seq(dqFile, deletedFile).map(p => status(send(act.replace(s"/pageid/$inFile", s"/pageid/$p")))))
        val accepted = inAction.map(act => status(send(act)))
        // stopped: no form, nor a POST taken
        Round.setActive(o, active = false)
        val stoppedView = view(a.admin, s"${files(o)}/file/$inFile?tab=in")
        val stoppedPost = inAction.map(act => status(send(act)))
        // a round in review: as before, its staff's form
        val ready = roundIn(c, Phase.Ready)
        val readyForm = form(view(a.admin, s"${files(ready.getId)}/file/${c.id * 1000 + 1}?tab=in"))
        (viewCodes === Seq(OK, OK)) and
          (inAction must beSome) and (organizerForm must beSome) and (accepted must beSome(SEE_OTHER)) and
          (form(dqView) must beNone) and (form(deletedView) must beNone) and (crafted === Seq(FORBIDDEN, FORBIDDEN)) and
          (form(stoppedView) must beNone) and (stoppedPost must beSome(FORBIDDEN)) and
          (readyForm must beSome) and
          // the comments stay shown where there is no form (the accepted one above, on the stopped round's view)
          (stoppedView.select("section.large-comments").text must contain("a note"))
      }
    }
  }

  "the comment form on the files' large view, against its POST [re-review R2]" should {

    "be rendered, and the comment taken, exactly where expected: a file in an open round, any file of a round in review; for every staff account, a round of every given-out phase and one in review, a file in the round, a deleted one and a disqualified one; each large view answering 200 [re-review R2; CodeRabbit K2–K4]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val phases = Seq(Phase.Open, Phase.Stopped, Phase.HeldOpen, Phase.HeldStopped, Phase.FrozenForOther, Phase.LeftFrozen,
          Phase.Ready)
        val rounds = phases.map(phase => phase -> roundIn(c, phase))
        val (inFile, deletedFile, dqFile) = (c.id * 1000 + 1, c.id * 1000 + 4, c.id * 1000 + 3)
        DB.autoCommit { implicit s =>
          rounds.foreach { case (_, r) =>
            sql"UPDATE round_image SET status = 'deleted' WHERE round_id = ${r.getId} AND page_id = $deletedFile".update()
            sql"""UPDATE round_image SET status = 'dq', dq_code = 'manual', dq_at = NOW(3)
                  WHERE round_id = ${r.getId} AND page_id = $dqFile""".update()
          }
        }
        val staff = Seq(a.admin, a.root, a.organizer, a.adminJuror, a.seriesAdmin, a.seriesOrganizer)
        val files3 = Seq("in" -> inFile, "deleted" -> deletedFile, "dq" -> dqFile)
        // what each case should get, from the rule as the guide states it (not from the predicate under test)
        def expected(phase: Phase, t: String): Boolean = phase == Phase.Ready || (phase == Phase.Open && t == "in")
        def written(r: Long, p: Long, who: Who, text: String): Boolean =
          org.intracer.wmua.CommentJdbc.findBySubjectAndContest(p, c.id)
            .exists(cm => cm.roundId == r && who.user.exists(_.id.contains(cm.userId)) && cm.body == text)
        val seen = for ((phase, round) <- rounds; who <- staff; (t, p) <- files3) yield {
          val r     = round.getId
          val res   = getAs(app, who, s"${files(r)}/file/$p?tab=$t")
          val code  = status(res)
          val form  = Option(Jsoup.parse(contentAsString(res)).selectFirst("form#addComment"))
          val text  = s"a note: ${phase.id}, ${who.name}, $t"
          // where the form is rendered, its own action and hidden fields; else the address it would have, built here
          val (action, fields) = form.fold((s"/comment/region/all/pageid/$p?round=$r&review=$t", Seq("id" -> "0"))) { f =>
            (f.attr("action"), f.select("input[type=hidden]").asScala.toSeq.filter(_.attr("name") != "csrfToken")
              .map(i => i.attr("name") -> i.attr("value")))
          }
          val posted = status(route(app, who.user.fold(FakeRequest(POST, action))(u => FakeRequest(POST, action).withSession(
            (Seq(Secured.UserName -> u.email) ++ who.current.map(Secured.CurrentContestId -> _.toString)): _*))
            .withFormUrlEncodedBody((fields :+ ("text" -> text)): _*).withCSRFToken).get)
          val taken = written(r, p, who, text)
          val want  = expected(phase, t)
          Option.when(code != OK || form.isDefined != want || taken != want || (posted == SEE_OTHER) != want)(
            s"${phase.id}, ${who.name}, $t: expected ${if (want) "taken" else "refused"}; the view $code, " +
              s"form ${form.isDefined}, the POST $posted, a comment written $taken")
        }
        (seen.flatten must beEmpty) and (seen.size === phases.size * staff.size * files3.size)
      }
    }
  }

  "the retired page's address, …/conflicts" should {

    "answer a redirect to the tab with the Rounds page's filter, dropping from and anything else, after the old page's own check [Review Focus 1]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val r = roundIn(c, Phase.Stopped).getId
        def to(who: Who, path: String) = answer(getAs(app, who, path))
        val seen = a.all.map { who =>
          val expected = if (a.staff(who)) s"303 to ${tab(r)}&status=active" else if (who == a.signedOut) "sign-in" else "403"
          (who.name, to(who, s"${old(r)}?from=info&status=active"), expected)
        }
        (seen.filter { case (_, got, expected) => got != expected } must beEmpty) and
          (to(a.admin, old(r)) === s"303 to ${tab(r)}") and
          (to(a.admin, s"${old(r)}?from=stat&status=active&type=binary&track=main&order=newest&group=track&foo=bar") ===
            s"303 to ${tab(r)}&status=active&type=binary&track=main&order=newest&group=track") and
          (to(a.admin, s"${old(r)}?status=//evil.example&from=//evil.example") === s"303 to ${tab(r)}") and
          (to(a.admin, old(99999)) === "404") and
          (status(getAs(app, a.organizer, s"${tab(r)}&status=active")) === OK)
      }
    }
  }

  "a POST from the tab refused or out of date [Review Focus 3]" should {

    "land on the tab again with the reason and the filter, nothing changed: the round frozen for another round's job meanwhile, a person with no conflict left, a file no longer disqualified, more than a page ticked" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val filter = Seq("status" -> "active", "type" -> "rated")
        val landing = s"${tab(r)}&status=active&type=rated"
        // the page shown with the forms, then the round frozen by a next round's distribution (an open round is taken
        // since part 3)
        val shown = doc(app, "admin@example.com", s"${tab(r)}&status=active&type=rated")
        DB.autoCommit(implicit s => sql"UPDATE round SET freeze_count = 1, active_before_freeze = 0 WHERE id = $r".update())
        val started = post(app, Some("admin@example.com"), disqualify(r), (boardPerson +: filter): _*)
        val startedFlash = flash(started).get("error")
        val again = Jsoup.parse(contentAsString(route(app, FakeRequest(GET, landing)
          .withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> contestId.toString)
          .withFlash("error" -> startedFlash.getOrElse("")).withCSRFToken).get))
        DB.autoCommit(implicit s => sql"UPDATE round SET freeze_count = 0, active_before_freeze = NULL WHERE id = $r".update())
        // file 1 no longer a conflict (its author changed since the page was shown): the person ticked, file 2 only
        DB.autoCommit(implicit s => sql"UPDATE images SET author = 'Someone else' WHERE page_id = 1".update())
        val first  = post(app, Some("admin@example.com"), disqualify(r), (boardPerson +: filter): _*)
        val firstCode = status(first)
        // a double submit (or a second admin): the same form sent again, none of the person's files left
        val again2 = post(app, Some("admin@example.com"), disqualify(r), (boardPerson +: filter): _*)
        // file 3 ticked to requalify, but not disqualified (another admin requalified it meanwhile)
        val staleRequalify = post(app, Some("admin@example.com"), requalify(r), (("pageId[]" -> "3") +: filter) :+ mistaken: _*)
        val tooMany = post(app, Some("admin@example.com"), requalify(r),
          ((1 to RoundConflicts.PageSize + 1).map(p => "pageId[]" -> p.toString) ++ filter :+ mistaken): _*)
        val staleText = "Round 1: none of the ticked people's files is left to disqualify: each is already disqualified or no " +
          "longer a conflict of interest. Nothing changed."
        (shown.select("form#coi-disqualify").size === 1) and
          (redirectLocation(started) must beSome(landing)) and (startedFlash must beSome(contain("Try again once it has finished"))) and
          (again.select("#flash-error").text must contain("Try again once it has finished")) and
          // announced (review C3): an error as an alert
          (again.select("#flash-error").attr("role") === "alert") and
          (again.select("#round-review-tabs [aria-current]").asScala.map(_.id).toSeq === Seq("round-review-tab-dq")) and
          (firstCode === SEE_OTHER) and (flash(first).get("success") must beSome(contain("1 file is"))) and
          (redirectLocation(again2) must beSome(landing)) and
          // not "0 files disqualified": nothing changed, and why, whichever of the two it is
          (flash(again2).get("error") must beSome(staleText)) and (flash(again2).get("success") must beNone) and
          (disqualified(round) === Seq(2L)) and
          (redirectLocation(staleRequalify) must beSome(landing)) and
          (flash(staleRequalify).get("error") must beSome("Round 1: none of the ticked files is disqualified now. Nothing changed.")) and
          (flash(staleRequalify).get("success") must beNone) and
          (redirectLocation(tooMany) must beSome(landing)) and (flash(tooMany).get("error") must beSome("Invalid value")) and
          (voted(round) === Set(1L, 3L))
      }
    }

    "name each table's region by its heading's own words: the conflicts, the disqualified files, the history [final review F9]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val disqualified = status(post(app, Some("admin@example.com"), disqualify(r), boardPerson))
        // a conflict of another person since: the people and their files again
        crowd(round, byBoard = 0, byJuror = 1, byOrganizer = 0)
        val d = doc(app, "admin@example.com", tab(r))
        (disqualified === SEE_OTHER) and
          (d.select("#round-files-dq [role=region]").asScala.map(e =>
            Option(d.getElementById(e.attr("aria-labelledby"))).map(_.text).getOrElse("")).toSeq ===
            Seq("Conflicts of interest in the round", "Their files", "Disqualified files", "History"))
      }
    }

    "cut the history at 500, saying so [Review Focus 6]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val admin = User.findByEmail("admin@example.com").head
        DB.autoCommit { implicit s =>
          (1 to RoundConflicts.HistoryLimit + 1).foreach(_ => sql"""INSERT INTO round_image_event (round_id, page_id, action,
            code, prior_status, new_status, created_by) VALUES ($r, 1, 'disqualify', 'coi', 'in', 'dq', ${admin.getId})""".update())
        }
        val d = doc(app, "organizer@example.com", tab(r))
        (d.select("#coi-history tbody tr").size === RoundConflicts.HistoryLimit) and
          (d.select("#coi-history-limited").text === s"Only the latest ${RoundConflicts.HistoryLimit} are shown.")
      }
    }
  }

  "the header's buttons on Matching files [Review Focus 4]" should {

    "post the tab they were pressed on, and land back on it with the filter and the flash; a crafted tab on the first tab; from another page, the tab ignored" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val q = Seq("status" -> "active", "type" -> "rated")
        val qs = "status=active&type=rated"
        def press(round: Round, fields: (String, String)*) =
          route(app, FakeRequest(POST, "/admin/setround").withFormUrlEncodedBody((Seq("currentId" -> round.getId.toString,
            "setActive" -> "false") ++ fields ++ q): _*).withSession(Secured.UserName -> c.admin.email,
            Secured.CurrentContestId -> c.id.toString).withCSRFToken).get
        val open = roundIn(c, Phase.Open)
        val onDq = Jsoup.parse(contentAsString(getAs(app, a.admin, s"${tab(open.getId)}&$qs")))
        val onDeleted = Jsoup.parse(contentAsString(getAs(app, a.admin, s"${files(open.getId)}?tab=deleted&$qs")))
        val onStat = Jsoup.parse(contentAsString(getAs(app, a.admin, s"/roundstat/${open.getId}?$qs")))
        def tabField(d: Document) = d.select("#round-header form input[name=tab]").asScala.map(_.attr("value")).toSet
        val stopped = press(open, "from" -> "review", "tab" -> "dq")
        // a round held by a job of its own: the Stop saved for the job's end, said in a flash
        val held = roundIn(c, Phase.HeldOpen)
        val saved = press(held, "from" -> "review", "tab" -> "deleted")
        val other = roundIn(c, Phase.Open)
        val crafted = Seq("nope", "//evil.example", "https://evil.example/").map(t => press(other, "from" -> "review", "tab" -> t))
        Round.setActive(other.getId, active = true)
        val fromStat = press(other, "from" -> "stat", "tab" -> "dq")
        Round.setActive(other.getId, active = true)
        val fromJurors = press(other, "from" -> "jurors", "tab" -> "dq")
        (tabField(onDq) === Set("dq")) and (tabField(onDeleted) === Set("deleted")) and (tabField(onStat) must beEmpty) and
          (redirectLocation(stopped) must beSome(s"${tab(open.getId)}&$qs")) and
          (Round.findById(open.getId).map(_.active) must beSome(false)) and
          (redirectLocation(saved) must beSome(s"${files(held.getId)}?tab=deleted&$qs")) and
          (flash(saved).get("success") must beSome) and
          forall(crafted)(res => redirectLocation(res) must beSome(s"${files(other.getId)}?$qs")) and
          (redirectLocation(fromStat) must beSome(s"/roundstat/${other.getId}?$qs")) and
          (redirectLocation(fromJurors) must beSome(s"/admin/rounds/${other.getId}/jurors?$qs"))
      }
    }

    "land root's release on the tab it was pressed on; one rule for the landing of every header button" in {
      testDbApp { app =>
        val c = phaseContest()
        val frozen = roundIn(c, Phase.LeftFrozen)
        val released = route(app, FakeRequest(POST, s"/admin/rounds/${frozen.getId}/release-freeze")
          .withFormUrlEncodedBody("from" -> "review", "tab" -> "dq", "status" -> "active")
          .withSession(Secured.UserName -> c.root.email, Secured.CurrentContestId -> c.id.toString).withCSRFToken).get
        val f = RoundsFilter.of(Map("status" -> "active").get)
        (redirectLocation(released) must beSome(s"${tab(frozen.getId)}&status=active")) and
          (RoundOrigin.landing(RoundOrigin.Review, frozen, Some("deleted"), f) === s"${files(frozen.getId)}?tab=deleted&status=active") and
          (RoundOrigin.landing(RoundOrigin.Review, frozen, Some("in"), f) === s"${files(frozen.getId)}?status=active") and
          // the lines tab is the page's since part 3, with the version it showed (RoundFilesLinesSpec)
          (RoundOrigin.landing(RoundOrigin.Review, frozen, Some("lines"), f) === s"${files(frozen.getId)}?tab=lines&status=active") and
          (RoundOrigin.landing(RoundOrigin.Review, frozen, Some("lines"), f, Some(7L)) === s"${files(frozen.getId)}?tab=lines&version=7&status=active") and
          (RoundOrigin.landing(RoundOrigin.Review, frozen, Some("dq"), f, Some(7L)) === s"${files(frozen.getId)}?tab=dq&status=active") and
          (RoundOrigin.landing(RoundOrigin.Review, frozen, None, f) === s"${files(frozen.getId)}?status=active") and
          (RoundOrigin.landing(RoundOrigin.Stat, frozen, Some("dq"), f) === s"/roundstat/${frozen.getId}?status=active")
      }
    }

    "land root's abandon (done and refused) and a refused release on the tab they were pressed on, with the filter and the flash [review C5]" in {
      testDbApp { app =>
        val c = phaseContest()
        def asRoot(path: String, fields: (String, String)*) =
          route(app, FakeRequest(POST, path).withFormUrlEncodedBody((Seq("from" -> "review", "tab" -> "dq", "status" -> "active") ++
            fields): _*).withSession(Secured.UserName -> c.root.email, Secured.CurrentContestId -> c.id.toString).withCSRFToken).get
        // a change of the round's files that failed after it was saved: root may abandon it (RoundHeaderSpec's)
        def failedChange(r: Round): Long = DB.localTx { implicit s =>
          val state  = """{"phase": "remove", "committed": true, "sourceVersion": 999999}"""
          val params = s"""{"roundId": ${r.getId}, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Why"}"""
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
                VALUES (${services.distribution.RoundMembershipHandler.Kind}, ${c.id}, 'round', ${r.getId},
                        ${services.jobs.JobStatus.Failed}, $params, $state)""".updateAndReturnGeneratedKey()
        }
        val open    = roundIn(c, Phase.Open)
        val job     = failedChange(open)
        // refused first (no reason), then done
        val refused = asRoot(s"/admin/jobs/$job/abandon", "reason" -> "")
        val done    = asRoot(s"/admin/jobs/$job/abandon", "reason" -> "Wrong filters")
        // a round not frozen: nothing to release, said in a flash
        val stopped   = roundIn(c, Phase.Stopped)
        val notFrozen = asRoot(s"/admin/rounds/${stopped.getId}/release-freeze")
        (redirectLocation(refused) must beSome(s"${tab(open.getId)}&status=active")) and
          (flash(refused).get("error") must beSome) and
          (redirectLocation(done) must beSome(s"${tab(open.getId)}&status=active")) and
          (flash(done).get("success") must beSome) and
          (redirectLocation(notFrozen) must beSome(s"${tab(stopped.getId)}&status=active")) and
          (flash(notFrozen).get("error") must beSome(s"Round ${stopped.number} had nothing to release."))
      }
    }
  }

  // ---------------------------------------------------------------------------------------------------------------
  // The retired page's examples (RoundConflictsAuthorizationSpec), each at the tab

  "a round's conflicts page [A-10], now Matching files' Disqualified tab" should {

    "list its conflicts to its contest's admin with the forms, and to its organizer without them" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val admin = get(app, "admin@example.com", tab(r))
        val organizer = get(app, "organizer@example.com", tab(r))
        (status(admin) === OK) and (contentAsString(admin) must contain("data-coi-match=\"1\"")) and
          (contentAsString(admin) must contain("Board member — Board")) and
          (contentAsString(admin) must contain(disqualify(r))) and
          (contentAsString(admin) must contain("name=\"person[]\"")) and
          (status(organizer) === OK) and (contentAsString(organizer) must contain("data-coi-match=\"2\"")) and
          (contentAsString(organizer) must not(contain(disqualify(r)))) and
          (contentAsString(organizer) must not(contain("name=\"person[]\"")))
      }
    }

    "name each person's role in the user's language, never by its code" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val juror = member("juror2@example.com", "jury", account = Some("Juror one"))
        imageDao.batchInsert(Seq(Image(4L, "File:Image4.jpg", None, None, 640, 480, Some("12-345-4"), author = Some("Juror one"))))
        VoteJdbc.create(4L, 0, juror.getId, round.getId)
        def text(lang: String): String = contentAsString(route(app, FakeRequest(GET, tab(round.getId))
          .withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> contestId.toString)
          .withHeaders("Accept-Language" -> lang).withCSRFToken).get)
        val (en, fr) = (text("en"), text("fr"))
        val dqStatus = status(post(app, Some("admin@example.com"), disqualify(round.getId), boardPerson, "person[]" -> juror.getId.toString))
        val stored = RoundImageJdbc.disqualified(round.getId).flatMap(_.detail).sorted
        def disqualifiedTable(html: String) = html.substring(html.indexOf("id=\"coi-disqualified\""))
        val (enDq, frDq) = (disqualifiedTable(text("en")), disqualifiedTable(text("fr")))
        (en must contain("Juror one — Juror")) and (en must contain("Board member — Board")) and
          (en must not(contain("— jury"))) and (en must not(contain("— board"))) and
          (fr must contain("Juror one — Juré")) and (fr must not(contain("— jury"))) and
          (dqStatus === SEE_OTHER) and (stored === Seq("Board member — board", "Board member — board", "Juror one — jury")) and
          (enDq must contain(": Juror one — Juror")) and (enDq must contain(": Board member — Board")) and
          (frDq must contain(": Juror one — Juré")) and (frDq must contain(": Board member — Conseil d&#x27;administration")) and
          (frDq must not(contain("— jury"))) and (frDq must not(contain("— board")))
      }
    }

    "be refused to a juror, the board and another contest's admin; 404 for a missing round" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        forall(Seq(tab(r), old(r))) { path =>
          (status(get(app, "juror@example.com", path)) === FORBIDDEN) and
            (status(get(app, "board@example.com", path)) === FORBIDDEN) and
            (status(get(app, "other-admin@example.com", path)) === FORBIDDEN)
        } and (status(get(app, "admin@example.com", tab(99999L))) === NOT_FOUND) and
          (status(get(app, "admin@example.com", old(99999L))) === NOT_FOUND)
      }
    }

    "show root the tab, and the round form its link" in {
      testDbApp { app =>
        val (round, _) = setUp()
        (status(get(app, "root@example.com", tab(round.getId))) === OK) and
          (doc(app, "admin@example.com", s"/admin/rounds/${round.getId}/rules")
            .select(s"a[href^='${tab(round.getId)}']").asScala.map(_.attr("href")).toSeq === Seq(s"${tab(round.getId)}#coi"))
      }
    }

    "keep the filter through its forms, no origin: the header's Matching files tab is the page's own (text), File rules leads back to it [D1; design D, step 4, part 2]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val form = s"/admin/rounds/$r/rules"
        val adminDoc = doc(app, "admin@example.com", s"${tab(r)}&from=info&status=active&type=rated")
        val organizerDoc = doc(app, "organizer@example.com", s"${tab(r)}&from=stat&status=active")
        def tabOf(d: Document, id: String) = Option(d.selectFirst(s"#round-header-tab-$id")).map(e => (e.tagName, e.attr("href"), e.attr("aria-current")))
        val dq = post(app, Some("admin@example.com"), disqualify(r), boardPerson, "from" -> "info", "status" -> "active")
        (tabOf(adminDoc, "files") must beSome(("span", "", "page"))) and
          (tabOf(organizerDoc, "files") must beSome(("span", "", "page"))) and
          (tabOf(adminDoc, "rules") must beSome(("a", s"$form?status=active&type=rated", ""))) and
          (tabOf(organizerDoc, "rules") must beSome(("a", s"$form?status=active", ""))) and
          (adminDoc.select("#coi-disqualify input[name=from]").size === 0) and
          (adminDoc.select("#coi-disqualify input[name=status]").attr("value") === "active") and
          (adminDoc.select("#coi-disqualify input[name=type]").attr("value") === "rated") and
          (redirectLocation(dq) must beSome(s"${tab(r)}&status=active"))
      }
    }

    "take no crafted origin: no from field in its forms and no link built from it" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val d = doc(app, "admin@example.com", s"${tab(r)}&from=%2F%2Fevil.example&status=active")
        (d.select("#coi-disqualify, #coi-requalify").size must be_>(0)) and
          // the tab's forms (the header's post Matching files as their origin, from=review)
          (d.select("#round-files-dq form input[name=from]").size === 0) and
          (d.select("form#coi-disqualify input[name=status]").asScala.map(_.attr("value")).toSet === Set("active")) and
          // only in the page's own address, as the top bar's way back here (returnTo), never a destination
          (d.select("a[href], form[action]").asScala.filter(e => (e.attr("href") + e.attr("action")).contains("evil") &&
            !e.attr("href").contains("returnTo=")).map(_.outerHtml.take(120)) must beEmpty) and
          (d.select("input[value*=evil]").asScala.map(_.attr("name")).toSet.subsetOf(Set("returnTo")) must beTrue)
      }
    }

    "be linked from the round's statistics for its organizer and admin, never for a juror" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val stat = s"/roundstat/${round.getId}?status=active"
        def link(email: String) = doc(app, email, stat).select("#round-conflicts-link a").attr("href")
        (link("organizer@example.com") === s"${tab(round.getId)}&status=active") and
          (link("admin@example.com") === s"${tab(round.getId)}&status=active") and
          (contentAsString(get(app, "juror@example.com", stat)) must not(contain(tab(round.getId))))
      }
    }

    "have its conflicts of interest as a section (#coi) that the links about them open, under the page's own title and h1; the links into it name the page they lead to, Matching files [2026-12-02; the model's N1]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        def page(path: String, flash: (String, String)*) = Jsoup.parse(contentAsString(route(app,
          FakeRequest(GET, path).withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> contestId.toString)
            .withFlash(flash: _*).withCSRFToken).get))
        val dq = page(tab(r))
        val stat = page(s"/roundstat/$r")
        val in = page(files(r))
        val rounds = page(s"/admin/rounds?contestId=$contestId", "error" -> "x", "coiRound" -> r.toString)
        // Round info's content: an organizer's File rules (design D, step 5)
        val info = Jsoup.parse(contentAsString(route(app, FakeRequest(GET, s"/admin/rounds/$r/rules").withSession(
          Secured.UserName -> "organizer@example.com", Secured.CurrentContestId -> contestId.toString).withCSRFToken).get))
        val form = page(s"/admin/rounds/$r/rules")
        val name = "Matching files: disqualified files and conflicts of interest"
        (dq.title must startWith("Matching files: round")) and
          (dq.select("h1").text === "Round “R”") and
          (views.HelpLinksCheck.visibleText(dq.selectFirst("h2#coi")) === "Conflicts of interest in the round") and
          // each table's region named by its heading's own words, not its help link's (review C4)
          (dq.select("#round-files-dq [role=region]").asScala.map(e =>
            Option(dq.getElementById(e.attr("aria-labelledby"))).map(_.text).getOrElse("")).toSeq ===
            Seq("Conflicts of interest in the round", "Their files")) and
          (dq.select("h2").asScala.map(e => views.HelpLinksCheck.visibleText(e)).toSeq must not(contain("Disqualified files and conflicts of interest"))) and
          (stat.select("#round-conflicts-link a").text === name) and
          (stat.select("#round-conflicts-link a").attr("href") === tab(r)) and
          // the In tab's count of conflicts of interest opens their section; the Disqualified tab has none (its section)
          (in.select("#round-review-conflicts a").attr("href") === s"${tab(r)}#coi") and
          (dq.select("#round-review-conflicts").size === 0) and
          (rounds.select("#flash-coi-round").text === name) and
          (rounds.select("#flash-coi-round").attr("href") === s"${tab(r)}#coi") and
          // the round form's and Round info's links to the conflicts' section
          (info.select("#round-rules-conflicts-link").text === "Matching files: conflicts of interest of this round") and
          (form.select(s"a[href='${tab(r)}#coi']").text === "Matching files: conflicts of interest of this round")
      }
    }
  }

  "disqualifying and requalifying [A-10], from the tab" should {

    "say of a file disqualified for another reason that it is or isn't a conflict now, never \"no longer\" [2026-12-02]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        DB.autoCommit { implicit s =>
          SQL(s"UPDATE round_image SET status = 'dq', dq_code = 'source', dq_detail = 'job 142', dq_at = NOW(3) WHERE round_id = $r AND page_id = 3").update.apply()
        }
        val now = doc(app, "admin@example.com", tab(r)).select("tr[data-dq=3] td").last().text
        (now must not(contain("No longer"))) and (now must beOneOf("—") or startWith("A conflict of interest: ")) and (now must not(contain("Not a conflict")))
      }
    }

    "be the Disqualified tab itself, with no link to another page about why; no other tab shows the tables [2026-12-02]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        DB.autoCommit { implicit s =>
          SQL(s"UPDATE round_image SET status = 'dq', dq_code = 'source', dq_detail = 'job 142', dq_at = NOW(3) WHERE round_id = $r AND page_id = 3").update.apply()
        }
        def at(t: String) = doc(app, "admin@example.com", s"${files(r)}?tab=$t")
        forall(Seq("in", "deleted", "dq"))(t => at(t).select("#round-review-dq-why").size === 0) and
          (at("dq").select("tr[data-dq=3]").size === 1) and
          forall(Seq("in", "deleted"))(t => at(t).select("#coi-matches, #coi-disqualified, #coi-history, #coi-history-none").size === 0)
      }
    }

    "work for its contest's admin and root, in the round's contest, with the reason shown" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val first = post(app, Some("admin@example.com"), disqualify(r), boardPerson)
        (status(first) === SEE_OTHER) and (redirectLocation(first) must beSome(tab(r))) and
          (flash(first).get("success") must beSome(contain("2"))) and
          (disqualified(round) === Seq(1L, 2L)) and (voted(round) === Set(3L)) and
          (contentAsString(get(app, "admin@example.com", tab(r))) must contain("data-dq=\"1\"")) and
          // the success flash on the tab, announced as a status (review C3)
          (Jsoup.parse(contentAsString(route(app, FakeRequest(GET, tab(r)).withSession(Secured.UserName -> "admin@example.com",
            Secured.CurrentContestId -> contestId.toString).withFlash(flash(first).data.toSeq: _*).withCSRFToken).get))
            .select("#flash-success[role=status]").text must contain("2 files are being disqualified")) and {
            val back = post(app, Some("root@example.com"), requalify(r), "pageId[]" -> "1", mistaken)
            (status(back) === SEE_OTHER) and (redirectLocation(back) must beSome(tab(r))) and
              (disqualified(round) === Seq(2L)) and (voted(round) === Set(1L, 3L))
          } and
          (VoteJdbc.byRound(r).find(_.pageId == 1L).map(_.rate) === Some(1)) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }
    }

    "be refused to a juror, an organizer, the board, another contest's admin (also for this contest's round), an inactive membership; nothing written" in {
      testDbApp { app =>
        val (round, other) = setUp()
        val r = round.getId
        val former = member("former@example.com", "admin")
        UserContestJdbc.updateRole(former.getId, contestId, User.NO_ROLE)
        val refused = for {
          email <- Seq("juror@example.com", "organizer@example.com", "board@example.com", "other-admin@example.com", "former@example.com")
          path <- Seq(disqualify(r), requalify(r))
        } yield (email, path, status(post(app, Some(email), path, (if (path == disqualify(r)) Seq(boardPerson) else both :+ mistaken): _*)))
        (refused.filter(_._3 != FORBIDDEN) must beEmpty) and
          (status(post(app, Some("admin@example.com"), disqualify(other.getId), boardPerson)) === FORBIDDEN) and
          (status(post(app, Some("admin@example.com"), disqualify(99999L), boardPerson)) === NOT_FOUND) and
          (status(post(app, Some("admin@example.com"), requalify(99999L), both :+ mistaken: _*)) === NOT_FOUND) and
          (disqualified(round) must beEmpty) and (voted(round) === Set(1L, 2L, 3L))
      }
    }

    "check a user of two contests in the round's contest, never switching the session on a POST" in {
      testDbApp { app =>
        val (round, other) = setUp()
        val r = round.getId
        val both = User.findByEmail("admin@example.com").head
        UserContestJdbc.createMembership(both.getId, 20L, "jury") must beTrue
        val juror = User.findByEmail("juror@example.com").head
        UserContestJdbc.createMembership(juror.getId, 20L, "admin") must beTrue
        def as(email: String, current: Long, method: String, path: String, body: (String, String)*) =
          route(app, FakeRequest(method, path).withFormUrlEncodedBody(body: _*)
            .withSession(Secured.UserName -> email, Secured.CurrentContestId -> current.toString).withCSRFToken).get
        val view = as("admin@example.com", 20L, GET, tab(r))
        val posted = as("admin@example.com", 20L, POST, disqualify(r), boardPerson)
        (status(view) === OK) and (status(posted) === SEE_OTHER) and
          (session(posted).get(Secured.CurrentContestId) must not(beSome(contestId.toString))) and
          (disqualified(round) === Seq(1L, 2L)) and
          (status(as("juror@example.com", 20L, POST, disqualify(r), boardPerson)) === FORBIDDEN) and
          (status(as("juror@example.com", contestId, POST, requalify(r), "pageId[]" -> "1", mistaken)) === FORBIDDEN) and
          (status(as("juror@example.com", 20L, GET, tab(r))) === FORBIDDEN) and
          (disqualified(round) === Seq(1L, 2L)) and (other.contestId === 20L)
      }
    }

    "be refused when signed out" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val first = post(app, None, disqualify(round.getId), boardPerson)
        val second = post(app, None, requalify(round.getId), both :+ mistaken: _*)
        (redirectLocation(first) must not(beSome(tab(round.getId)))) and (status(first) must not(beEqualTo(OK))) and
          (redirectLocation(second) must not(beSome(tab(round.getId)))) and
          (disqualified(round) must beEmpty) and (voted(round) === Set(1L, 2L, 3L))
      }
    }

    "be offered on an open round (part 3): each POST queues the job, said paused for its jurors meanwhile; the round open after, the files disqualified with their votes aside, then back, a task open to its juror again; a juror's vote on a disqualified file answered as no longer theirs" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val juror = idOf("juror@example.com")
        // file 1 an open task of the juror's (rate 0)
        DB.autoCommit(implicit s => sql"UPDATE vote SET rate = 0 WHERE round_id = $r AND page_id = 1".update())
        Round.setActive(r, active = true)
        def vote(p: Long) = route(app, FakeRequest(POST, s"/rate/round/$r/pageid/$p/select/1?rates=${round.rates.id}")
          .withSession(Secured.UserName -> "juror@example.com", Secured.CurrentContestId -> contestId.toString)
          .withHeaders("X-Requested-With" -> "XMLHttpRequest").withCSRFToken).get
        val before = doc(app, "admin@example.com", tab(r))
        val first = sent(app, Some("admin@example.com"), disqualify(r), boardPerson)
        val firstFlash = flash(first).get("success")
        val afterDq = (Round.findById(r).map(x => (x.active, x.freezeCount)), disqualified(round), voted(round))
        // the gallery's script vote and the large view's on the disqualified file, each answered before the requalify;
        // the large view's on a file that was never the juror's (file 4, in no round) answered the same (H1)
        val onDq = vote(1L)
        val onDqAnswer = (status(onDq), contentAsString(onDq))
        imageDao.batchInsert(Seq(Image(4L, "File:Image4.jpg", None, None, 640, 480, Some("12-345-4"))))
        def largeVote(p: Long) = route(app, FakeRequest(POST, s"/large/round/$r/pageid/$p/select/1")
          .withSession(Secured.UserName -> "juror@example.com", Secured.CurrentContestId -> contestId.toString)
          .withFormUrlEncodedBody(LargeViewController.RatesField -> round.rates.id.toString).withCSRFToken).get
        def largeAnswer(p: Long) = { val res = largeVote(p); (status(res), Jsoup.parse(contentAsString(res))) }
        val (largeDqCode, largeDq) = largeAnswer(1L)
        val (largeNeverCode, largeNever) = largeAnswer(4L)
        val m = messages(app)
        val back = sent(app, Some("admin@example.com"), requalify(r), "pageId[]" -> "1", mistaken)
        val backFlash = flash(back).get("success")
        val afterBack = (Round.findById(r).map(x => (x.active, x.freezeCount)), disqualified(round), voted(round),
          VoteJdbc.findBy(1L, juror, r).map(_.rate))
        val onBack = vote(1L)
        (before.select("form#coi-disqualify").size === 1) and (before.select("#coi-disqualify-refused").size === 0) and
          (firstFlash must beSome(endWith("Round 1 is paused for its jurors meanwhile."))) and
          (conflictJobs(r).map(_.status) === Seq(services.jobs.JobStatus.Done, services.jobs.JobStatus.Done)) and
          (afterDq === ((Some((true, 0)), Seq(1L, 2L), Set(3L)))) and
          (onDqAnswer._1 === NOT_FOUND) and (onDqAnswer._2 must contain("not_found")) and
          // the large view: a 404 page saying what the gallery says, with the way back to the juror's files of the round;
          // the same for a file never theirs, so that nothing is revealed
          (largeDqCode === NOT_FOUND) and (largeDq.select(".alert p").first.text === m("vote.error.not.found.page")) and
          (largeDq.select(s".alert a[href*=/round/$r]").text === m("vote.error.not.found.back")) and
          (largeNeverCode === NOT_FOUND) and (largeNever.select(".alert").outerHtml === largeDq.select(".alert").outerHtml) and
          (backFlash must beSome(endWith("Round 1 is paused for its jurors meanwhile."))) and
          (afterBack === ((Some((true, 0)), Seq(2L), Set(1L, 3L), Some(0)))) and
          (status(onBack) === OK) and (VoteJdbc.findBy(1L, juror, r).map(_.rate) must beSome(1)) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }
    }

    "requalify on an open round a file deleted on Commons since its disqualify: it stays deleted, its votes aside; the other back with its votes [part 3, question 7]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        status(sent(app, Some("admin@example.com"), disqualify(r), boardPerson)) === SEE_OTHER
        // file 1 deleted on Commons while disqualified (the round stopped), then the round opened
        DB.localTx(implicit s => services.imports.DeletedFiles.markDeleted(Seq(1L)))
        Round.setActive(r, active = true)
        val back = sent(app, Some("admin@example.com"), requalify(r), both :+ mistaken: _*)
        val aside = DB.readOnly(implicit s => sql"SELECT page_id FROM vote_aside WHERE round_id = $r".map(_.long(1)).list())
        (redirectLocation(back) must beSome(tab(r))) and (flash(back).get("success") must beSome) and
          (DB.readOnly(implicit s => RoundImageJdbc.statuses(r, Seq(1L, 2L))) === Map(1L -> RoundImageJdbc.Status.Deleted, 2L -> RoundImageJdbc.Status.In)) and
          (aside === Seq(1L)) and (voted(round) === Set(2L, 3L)) and (disqualified(round) must beEmpty) and
          (Round.findById(r).map(_.active) must beSome(true)) and (RoundImageInvariants.violations(r) must beEmpty)
      }
    }

    "refuse the admin who judges the open round at each of the tab's POSTs, saying why, nothing queued, the reason in the buttons' place; its job's status, Cancel and Retry too; the same admin offered all on the stopped round [part 3, question 4 (5)]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val admin = User.findByEmail("admin@example.com").head
        round.addUsers(Seq(RoundUser(r, admin.getId, "jury", active = true)))
        val m = messages(app)
        // on the stopped round: offered, done
        val stopped = sent(app, Some("admin@example.com"), disqualify(r), boardPerson)
        // file 2's conflict ended since
        DB.autoCommit(implicit s => sql"UPDATE images SET author = 'Former member' WHERE page_id = 2".update())
        Round.setActive(r, active = true)
        val refused = Seq(
          post(app, Some("admin@example.com"), disqualify(r), "all" -> "true"),
          post(app, Some("admin@example.com"), requalify(r), "pageId[]" -> "1", mistaken),
          post(app, Some("admin@example.com"), requalify(r), "ended" -> "true")).map(res => flash(res).get("error"))
        val d = doc(app, "admin@example.com", tab(r))
        // its job, failed: neither its status nor Cancel nor Retry while the round is open
        val id = queuedJob(round, services.distribution.RoundConflictsHandler.Action.Requalify, held = false)
        DB.autoCommit(implicit s => sql"""UPDATE job SET status = 'failed',
          error = ${services.jobs.JobError(services.distribution.RoundConflictsHandler.FrozenKey, Seq("1")).encode} WHERE id = $id""".update())
        val job = (status(get(app, "admin@example.com", s"/admin/jobs/$id")),
          status(post(app, Some("admin@example.com"), s"/admin/jobs/$id/cancel", "returnTo" -> tab(r))),
          status(post(app, Some("admin@example.com"), s"/admin/jobs/$id/retry", "returnTo" -> tab(r))))
        val jobTab = doc(app, "admin@example.com", tab(r))
        Round.setActive(r, active = false)
        val jobStopped = status(get(app, "admin@example.com", s"/admin/jobs/$id"))
        (status(stopped) === SEE_OTHER) and (flash(stopped).get("success") must beSome) and
          (refused === Seq.fill(3)(Some(m("round.own.votes.changes")))) and
          (conflictJobs(r).size === 2) and (disqualified(round) === Seq(1L, 2L)) and
          (d.select("#coi-requalify-refused").text === m("round.own.votes.changes")) and
          (d.select("form#coi-requalify, form#coi-requalify-ended, form#coi-disqualify").size === 0) and
          (job._1 must not(beEqualTo(OK))) and (job._2 must not(beEqualTo(SEE_OTHER))) and (job._3 must not(beEqualTo(SEE_OTHER))) and
          (jobStatusOf(id) === services.jobs.JobStatus.Failed) and
          (jobTab.select("#coi-job form, #coi-job .job-status").size === 0) and
          (jobStopped === OK)
      }
    }

    "keep every refusal of the two POSTs on an open round: a juror, an organizer, the board, another contest's admin, an inactive membership, signed out; nothing queued [part 3]" in {
      testDbApp { app =>
        val (round, other) = setUp()
        val r = round.getId
        val former = member("former@example.com", "admin")
        UserContestJdbc.updateRole(former.getId, contestId, User.NO_ROLE)
        Round.setActive(r, active = true)
        val refused = for {
          email <- Seq("juror@example.com", "organizer@example.com", "board@example.com", "other-admin@example.com", "former@example.com")
          path <- Seq(disqualify(r), requalify(r))
        } yield (email, path, status(post(app, Some(email), path, (if (path == disqualify(r)) Seq(boardPerson) else both :+ mistaken): _*)))
        val signedOut = Seq(post(app, None, disqualify(r), boardPerson), post(app, None, requalify(r), both :+ mistaken: _*))
        (refused.filter(_._3 != FORBIDDEN) must beEmpty) and
          (status(post(app, Some("admin@example.com"), disqualify(other.getId), boardPerson)) === FORBIDDEN) and
          forall(signedOut)(res => (redirectLocation(res) must not(beSome(tab(r)))) and (status(res) must not(beEqualTo(OK)))) and
          (conflictJobs(r) must beEmpty) and (disqualified(round) must beEmpty) and (voted(round) === Set(1L, 2L, 3L))
      }
    }

    "say a round being set up is being set up, in the buttons' place, with one state; a disqualify refused so" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        def setState(status: String) = DB.autoCommit { implicit s =>
          sql"UPDATE round SET distributing = TRUE, status = $status WHERE id = $r".update()
        }
        def pageOf() = {
          val html = contentAsString(get(app, "admin@example.com", tab(r)))
          (html, Jsoup.parse(html))
        }
        val setup = "Round 1 is being set up: its jurors don't see it yet, and files can't be disqualified or requalified " +
          "here until it has been distributed."
        setState(Round.Status.Paused)
        val (html, d) = pageOf()
        val result = post(app, Some("admin@example.com"), disqualify(r), boardPerson)
        setState(Round.Status.Draft)
        val (draftHtml, draft) = pageOf()
        (d.select("#coi-disqualify-refused").text === setup) and
          (Option(d.getElementById("round-header-state")).map(_.text) must beSome(startWith("Setting up – step 3 of 3: choose jurors"))) and
          (html must not(contain("waiting for distribution"))) and (html must not(contain("is open to its jurors"))) and
          (d.getElementById("coi-round-stop") must beNull) and (d.select("#round-files-dq .alert").size === 0) and
          (flash(result).get("error") must beSome(setup)) and (redirectLocation(result) must beSome(tab(r))) and
          (disqualified(round) must beEmpty) and (voted(round) === Set(1L, 2L, 3L)) and
          (draft.select("#coi-disqualify-refused").text === setup) and
          (Option(draft.getElementById("round-header-state")).map(_.text) must beSome("Not started – its creation didn't finish")) and
          (draftHtml must not(contain("is open to its jurors")))
      }
    }

    "be refused while a change of its files or jurors per file is half applied (Q2), saying so in the buttons' place and on a POST, nothing written" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        status(post(app, Some("admin@example.com"), disqualify(r), boardPerson)) === SEE_OTHER
        DB.localTx(implicit s => sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
          VALUES (${services.distribution.RoundMembershipHandler.Kind}, $contestId, 'round', $r, 'failed',
            ${s"""{"roundId": $r, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Why"}"""},
            '{"phase": "remove", "committed": true}')""".update())
        // a conflict of another person since, to disqualify
        val juror = crowd(round, byBoard = 0, byJuror = 1, byOrganizer = 0).juror
        val more = post(app, Some("admin@example.com"), disqualify(r), "person[]" -> idOf("juror-one@example.com").toString)
        val moreCode = status(more)
        val back = post(app, Some("admin@example.com"), requalify(r), "pageId[]" -> "1", mistaken)
        val backCode = status(back)
        val d = doc(app, "admin@example.com", tab(r))
        (moreCode === SEE_OTHER) and (backCode === SEE_OTHER) and
          forall(Seq(more, back))(res => (redirectLocation(res) must beSome(tab(r))) and
            (flash(res).get("error") must beSome(contain("is half applied")))) and
          (d.select("#coi-disqualify-refused").text must contain("is half applied")) and
          (d.select("#coi-requalify-refused").text must contain("is half applied")) and
          (d.select("form#coi-disqualify, form#coi-requalify").size === 0) and
          (disqualified(round) === Seq(1L, 2L)) and (voted(round) === Set(3L)) and (juror.size === 1)
      }
    }

    "refuse a requalify without a known reason, and an empty selection" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        status(post(app, Some("admin@example.com"), disqualify(r), boardPerson)) === SEE_OTHER
        (flash(post(app, Some("admin@example.com"), requalify(r), "pageId[]" -> "1")).get("error") must beSome) and
          (flash(post(app, Some("admin@example.com"), requalify(r), "pageId[]" -> "1", "reason" -> "because")).get("error") must
            beSome) and
          (flash(post(app, Some("admin@example.com"), disqualify(r))).get("error") must beSome) and
          (redirectLocation(post(app, Some("admin@example.com"), disqualify(r), "status" -> "active")) must beSome(s"${tab(r)}&status=active")) and
          (disqualified(round) === Seq(1L, 2L))
      }
    }

    "refuse more than a page of files (101) whole, never cut, a file's id on Disqualify, and a malformed id, writing nothing [task 6]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        status(post(app, Some("admin@example.com"), disqualify(r), boardPerson)) === SEE_OTHER
        val tooMany = (1 to RoundConflicts.PageSize + 1).map(p => "pageId[]" -> p.toString)
        val requalifyRefused = post(app, Some("admin@example.com"), requalify(r), tooMany :+ mistaken: _*)
        val byFile = post(app, Some("admin@example.com"), disqualify(r), "pageId[]" -> "1")
        val malformed = post(app, Some("admin@example.com"), disqualify(r), boardPerson, "person[]" -> "x")
        val malformedRequalify = post(app, Some("admin@example.com"), requalify(r), "pageId[]" -> "1", "pageId[]" -> "x", mistaken)
        (status(requalifyRefused) === SEE_OTHER) and (redirectLocation(requalifyRefused) must beSome(tab(r))) and
          (flash(requalifyRefused).get("error") must beSome("Invalid value")) and
          (flash(byFile).get("error") must beSome("Invalid value")) and
          (flash(malformed).get("error") must beSome) and (flash(malformedRequalify).get("error") must beSome) and
          (conflictJobs(r).size === 1) and
          (disqualified(round) === Seq(1L, 2L)) and (voted(round) === Set(3L))
      }
    }

    "show the round's history (V88) to its admin and organizer, also on an open round, never to a juror or another contest's admin" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        status(post(app, Some("admin@example.com"), disqualify(r), boardPerson)) === SEE_OTHER
        status(post(app, Some("root@example.com"), requalify(r), "pageId[]" -> "1", mistaken)) === SEE_OTHER
        val events = RoundImageEventJdbc.byRound(r)
        def shows(body: String) =
          (body must contain("id=\"coi-history\"")) and
            (body must contain("data-event-action=\"requalify\"")) and
            (body must contain("data-event-action=\"disqualify\"")) and
            events.map(e => body must contain(s"data-event=\"${e.id}\"")).reduce(_ and _) and
            (body must contain("A mistaken match")) and (body must contain("In the round → Disqualified"))
        val admin = contentAsString(get(app, "admin@example.com", tab(r)))
        val organizer = contentAsString(get(app, "organizer@example.com", tab(r)))
        Round.setActive(r, active = true)
        val open = get(app, "organizer@example.com", tab(r))
        (events.map(e => (e.pageId, e.action)) === Seq(1L -> "requalify", 2L -> "disqualify", 1L -> "disqualify")) and
          shows(admin) and shows(organizer) and (status(open) === OK) and shows(contentAsString(open)) and
          Seq("juror@example.com", "board@example.com", "other-admin@example.com").map { email =>
            val refused = get(app, email, tab(r))
            (status(refused) === FORBIDDEN) and (contentAsString(refused) must not(contain("coi-history")))
          }.reduce(_ and _)
      }
    }

    "show a deleted account in the history as its id, not its name" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val admin = User.findByEmail("admin@example.com").head
        status(post(app, Some("admin@example.com"), disqualify(r), boardPerson)) === SEE_OTHER
        def rows(d: Document) = d.select("tr[data-event]").asScala.toSeq.map(_.select("td").last().text)
        val named = rows(doc(app, "organizer@example.com", tab(r)))
        DB.autoCommit(implicit s => sql"UPDATE users SET deleted_at = NOW() WHERE id = ${admin.getId}".update())
        val deleted = doc(app, "organizer@example.com", tab(r))
        (named === Seq("admin@example.com", "admin@example.com")) and (rows(deleted) === Seq(s"#${admin.getId}", s"#${admin.getId}")) and
          (deleted.select("#coi-history").outerHtml must not(contain("admin@example.com")))
      }
    }

    "say when the round has no history yet" in {
      testDbApp { app =>
        val (round, _) = setUp()
        contentAsString(get(app, "organizer@example.com", tab(round.getId))) must contain("coi-history-none")
      }
    }
  }

  "stopping the round, now by the header's Stop on the tab" should {

    def stop(r: Long, more: (String, String)*) = Seq("currentId" -> r.toString, "setActive" -> "false") ++ more

    "be the header's only: no Stop of the tab's own, no question; the header's Stop for its admin while the round is open, never for an organizer" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val stopped = contentAsString(get(app, "admin@example.com", tab(r)))
        Round.setActive(r, active = true)
        val admin = Jsoup.parse(contentAsString(get(app, "admin@example.com", tab(r))))
        val organizer = Jsoup.parse(contentAsString(get(app, "organizer@example.com", tab(r))))
        (stopped must not(contain("coi-round-stop"))) and (stopped must not(contain("Stop the round to"))) and
          (admin.getElementById("coi-round-stop") must beNull) and (admin.select("[data-confirm]").size === 0) and
          (admin.select("#round-header-start-stop form input[name=tab]").attr("value") === "dq") and
          (admin.html must not(contain("confirm-submit.js"))) and
          (organizer.select("#round-header form").size === 0) and (organizer.html must not(contain("confirm-submit.js")))
      }
    }

    "stop the round for its admin, back to the tab, and then allow disqualifying; without an origin, the Rounds page" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        Round.setActive(r, active = true)
        val result = post(app, Some("admin@example.com"), "/admin/setround", stop(r, "from" -> "review", "tab" -> "dq"): _*)
        (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(tab(r))) and
          (Round.findById(r).map(_.active) must beSome(false)) and
          (status(post(app, Some("admin@example.com"), disqualify(r), boardPerson)) === SEE_OTHER) and
          (disqualified(round) === Seq(1L, 2L)) and
          // the old page's returnTo is read no more: the Rounds page, as without it
          (redirectLocation(post(app, Some("admin@example.com"), "/admin/setround",
            "currentId" -> r.toString, "setActive" -> "false", "returnTo" -> "conflicts")) must beSome(s"/admin/rounds?contestId=$contestId"))
      }
    }

    "be refused to a juror, an organizer, the board and another contest's admin; the round stays open" in {
      testDbApp { app =>
        val (round, other) = setUp()
        val r = round.getId
        Round.setActive(r, active = true)
        val body = stop(r, "from" -> "review", "tab" -> "dq")
        val refused = Seq("juror@example.com", "organizer@example.com", "board@example.com", "other-admin@example.com")
          .map(email => email -> status(post(app, Some(email), "/admin/setround", body: _*)))
        (refused.filter(_._2 != FORBIDDEN) must beEmpty) and
          (status(post(app, Some("admin@example.com"), "/admin/setround", stop(other.getId, "from" -> "review", "tab" -> "dq"): _*)) === FORBIDDEN) and
          (Round.findById(r).map(_.active) must beSome(true)) and
          (redirectLocation(post(app, None, "/admin/setround", body: _*)) must not(beSome(tab(r)))) and
          (Round.findById(r).map(_.active) must beSome(true))
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        Round.setActive(r, active = true)
        val sessionToken = token(app)
        def send(body: (String, String)*) =
          route(app, FakeRequest(POST, "/admin/setround")
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> contestId.toString,
              "csrfToken" -> sessionToken)
            .withFormUrlEncodedBody(body: _*)).get
        val body = stop(r, "from" -> "review", "tab" -> "dq")
        (status(send(body: _*)) === FORBIDDEN) and (Round.findById(r).map(_.active) must beSome(true)) and
          (status(send(body :+ ("csrfToken" -> sessionToken): _*)) === SEE_OTHER) and
          (Round.findById(r).map(_.active) must beSome(false))
      }
    }
  }

  "the tab's forms" should {

    "need the CSRF token on an open round too [part 3]" in {
      withCsrfApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        Round.setActive(r, active = true)
        val sessionToken = token(app)
        def send(path: String, body: (String, String)*) =
          route(app, FakeRequest(POST, path)
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> contestId.toString,
              "csrfToken" -> sessionToken)
            .withFormUrlEncodedBody(body: _*)).get
        (status(send(disqualify(r), boardPerson)) === FORBIDDEN) and
          (status(send(disqualify(r), boardPerson, "csrfToken" -> "forged")) === FORBIDDEN) and
          (status(send(requalify(r), "pageId[]" -> "1", mistaken)) === FORBIDDEN) and
          (conflictJobs(r) must beEmpty) and (disqualified(round) must beEmpty) and
          (status(send(disqualify(r), boardPerson, "csrfToken" -> sessionToken)) === SEE_OTHER) and
          (disqualified(round) === Seq(1L, 2L)) and (Round.findById(r).map(_.active) must beSome(true))
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val sessionToken = token(app)
        def send(path: String, body: (String, String)*) =
          route(app, FakeRequest(POST, path)
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> contestId.toString,
              "csrfToken" -> sessionToken)
            .withFormUrlEncodedBody(body: _*)).get
        (status(send(disqualify(r), boardPerson)) === FORBIDDEN) and
          (status(send(disqualify(r), boardPerson, "csrfToken" -> "forged")) === FORBIDDEN) and
          (disqualified(round) must beEmpty) and
          (status(send(disqualify(r), boardPerson, "csrfToken" -> sessionToken)) === SEE_OTHER) and
          (disqualified(round) === Seq(1L, 2L)) and
          (status(send(requalify(r), Seq("pageId[]" -> "1", mistaken): _*)) === FORBIDDEN) and
          (disqualified(round) === Seq(1L, 2L)) and
          (status(send(requalify(r), Seq("pageId[]" -> "1", mistaken, "csrfToken" -> sessionToken): _*)) === SEE_OTHER) and
          (disqualified(round) === Seq(2L))
      }
    }
  }


  // ---------------------------------------------------------------------------------------------------------------
  // Part 1 of docs/plans/2026-12-06-disqualify-open-round.md, tasks 3 and 4: the tab's POSTs queue a round_conflicts job
  // (run inline in the tests: each example asserts the job's row, then its effect), and the tab shows the job.

  /** The round's round_conflicts jobs, oldest first. */
  private def conflictJobs(r: Long): Seq[services.jobs.Job] =
    DB.readOnly(implicit s => sql"""SELECT id FROM job WHERE kind = ${services.distribution.RoundConflictsHandler.Kind}
      AND subject_id = $r ORDER BY id""".map(_.long(1)).list()).flatMap(services.jobs.JobJdbc.findById(_))

  /** A round_conflicts job of `action` on files 1 and 2 of `round`, queued and never run (as a job a scheduler has not
    * taken yet), and the round frozen by it as its "pause" leaves it, unless `held` is false.
    */
  private def queuedJob(round: Round, action: String, held: Boolean = true,
      ask: Option[services.distribution.NewFilesAsk] = None): Long = {
    val admin = User.findByEmail("admin@example.com").head
    val reason = Option.when(action == services.distribution.RoundConflictsHandler.Action.Requalify)(
      RoundConflicts.RequalifyReason.MistakenMatch)
    val id = DB.autoCommit(implicit s => services.jobs.JobJdbc.insert(services.distribution.RoundConflictsHandler.newJob(
      round, action, Seq(1L, 2L), reason, services.distribution.RoundConflictsHandler.Source.Tab, admin.getId, ask), owner = None))
    // held: as its "pause" leaves it, the round frozen and listed in its state (its Cancel releases it)
    if (held) DB.localTx { implicit s =>
      Round.lock(Seq(round.getId)); Round.freeze(Seq(round.getId))
      sql"""UPDATE job SET state = ${s"""{"phase": "apply", "frozen": [${round.getId}], "started": true}"""}
            WHERE id = $id""".update()
    }
    id
  }

  private def jobStatusOf(id: Long): String = services.jobs.JobJdbc.findById(id).get.status

  "the tab's Disqualify and Requalify, as a job [part 1, tasks 3 and 4]" should {

    "queue one job of the ticked files that are conflicts, land on the tab saying it is queued; the job's row, then its effect" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val admin = User.findByEmail("admin@example.com").head
        // the organizer has no wiki account, 999999 is no account: neither adds a file to the job
        val first = post(app, Some("admin@example.com"), disqualify(r), boardPerson,
          "person[]" -> idOf("organizer@example.com").toString, "person[]" -> "999999")
        val firstFlash = flash(first).get("success")
        val dqJobs = conflictJobs(r)
        val back = post(app, Some("admin@example.com"), requalify(r), "pageId[]" -> "1", mistaken)
        val backFlash = flash(back).get("success")
        val all = conflictJobs(r)
        def param(j: services.jobs.Job, key: String) = (j.params \ key).asOpt[play.api.libs.json.JsValue].map(_.toString)
        (redirectLocation(first) must beSome(tab(r))) and
          (firstFlash must beSome("Round 1: 2 files are being disqualified as conflicts of interest, their votes kept " +
            "aside; its progress is on the Disqualified tab of the round's Matching files.")) and
          (dqJobs.size === 1) and (param(dqJobs.head, "action") must beSome("\"disqualify\"")) and
          (param(dqJobs.head, "asked") must beSome("2")) and (param(dqJobs.head, "source") must beSome("\"tab\"")) and
          (dqJobs.head.createdBy === admin.id) and
          (services.distribution.RoundConflictsHandler.pagesParam(dqJobs.head).ids === Seq(1L, 2L)) and
          // run inline here: done, its files disqualified
          (dqJobs.head.status === services.jobs.JobStatus.Done) and
          (redirectLocation(back) must beSome(tab(r))) and
          (backFlash must beSome("Round 1: 1 file is being requalified, back with their votes (a file deleted on Commons " +
            "stays out, its votes kept aside; on a stopped round, one deleted only after it was disqualified comes back with " +
            "its votes until the round is started); its progress is on the Disqualified tab of the round's Matching files.")) and
          (all.size === 2) and (param(all.last, "action") must beSome("\"requalify\"")) and
          (param(all.last, "reason") must beSome("\"mistaken_match\"")) and
          (all.last.status === services.jobs.JobStatus.Done) and
          (disqualified(round) === Seq(2L)) and (voted(round) === Set(1L, 3L)) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }
    }

    "find the job of a press before on a second press, nothing more queued, nothing changed [Review Focus 2]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val queued = queuedJob(round, services.distribution.RoundConflictsHandler.Action.Disqualify, held = false)
        val again = post(app, Some("admin@example.com"), disqualify(r), boardPerson)
        val back = post(app, Some("admin@example.com"), requalify(r), "pageId[]" -> "1", mistaken)
        val busy = "Round 1: a job is changing its files or jurors. Disqualify or requalify once it has finished."
        (redirectLocation(again) must beSome(tab(r))) and (flash(again).get("error") must beSome(busy)) and
          (flash(back).get("error") must beSome(busy)) and
          (conflictJobs(r).map(_.id) === Seq(queued)) and (jobStatusOf(queued) === services.jobs.JobStatus.Queued) and
          (disqualified(round) must beEmpty) and (voted(round) === Set(1L, 2L, 3L))
      }
    }

    "queue nothing for a POST of no conflict and of files of no round of its (crafted or stale) [Review Focus 2]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val none = post(app, Some("admin@example.com"), disqualify(r), "person[]" -> idOf("organizer@example.com").toString,
          "person[]" -> "999999")
        val notDq = post(app, Some("admin@example.com"), requalify(r), "pageId[]" -> "1", mistaken)
        (flash(none).get("error") must beSome(contain("none of the ticked people's files is left to disqualify"))) and
          (flash(notDq).get("error") must beSome("Round 1: none of the ticked files is disqualified now. Nothing changed.")) and
          (conflictJobs(r) must beEmpty) and (disqualified(round) must beEmpty)
      }
    }

    "show the job's status while it is queued or running, the buttons' places saying a job runs, the header's held state; Cancel and Retry for the admin, the status only for an organizer [Review Focus 4]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val id = queuedJob(round, services.distribution.RoundConflictsHandler.Action.Disqualify)
        val filtered = s"${tab(r)}&status=active"
        val d = doc(app, "admin@example.com", filtered)
        val o = doc(app, "organizer@example.com", filtered)
        val status = d.select("#coi-job .job-status")
        (status.size === 1) and (status.attr("data-status") === "queued") and
          (status.attr("data-src") === s"/admin/jobs/$id") and
          // on Done the page goes to the tab's own address with the filter, the new tables
          (status.attr("data-done-url") === filtered) and
          // failed while the tab is open, the tab is opened again once: the notice of a distribution that waits is the
          // server's (CodeRabbit C3)
          (status.attr("data-reload-on-failed") === "true") and
          (d.select("#coi-job .job-status-label").text === "Disqualifying conflicts of interest in round 1") and
          (d.select(s"#coi-job form.job-cancel[action=/admin/jobs/$id/cancel]").size === 1) and
          (d.select(s"#coi-job form.job-retry[action=/admin/jobs/$id/retry]").size === 1) and
          (d.select("script[src*=job-status]").size === 1) and
          // the forms not offered meanwhile: a job holds the round's key
          (d.select("form#coi-disqualify").size === 0) and (d.select("input[name='pageId[]'], input[name='person[]']").size === 0) and
          (d.select("#coi-disqualify-refused").text === "Round 1: a job is changing its files or jurors. Disqualify or " +
            "requalify once it has finished.") and
          (Option(d.getElementById("round-header-state")).map(_.text) must
            beSome(startWith("Stopped – conflicts of interest are being disqualified"))) and
          // an organizer: the job's label and state, no Cancel, no Retry, no poll (its status is for the admins)
          (o.select("#coi-job").text must contain("Disqualifying conflicts of interest in round 1")) and
          (o.select("#coi-job").text must contain("Queued")) and
          (o.select("#coi-job form, #coi-job .job-status").size === 0) and
          (o.select("script[src*=job-status]").size === 0)
      }
    }

    "show a failed job with its Retry, the forms offered again; nothing for a job done or cancelled" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val id = queuedJob(round, services.distribution.RoundConflictsHandler.Action.Requalify, held = false)
        DB.autoCommit(implicit s => sql"""UPDATE job SET status = 'failed',
          error = ${services.jobs.JobError(services.distribution.RoundConflictsHandler.FrozenKey, Seq("1")).encode} WHERE id = $id""".update())
        val failed = doc(app, "admin@example.com", tab(r))
        val failedOrg = doc(app, "organizer@example.com", tab(r))
        DB.autoCommit(implicit s => sql"UPDATE job SET status = 'done', error = NULL WHERE id = $id".update())
        val done = doc(app, "admin@example.com", tab(r))
        (failed.select("#coi-job .job-status").attr("data-status") === "failed") and
          (failed.select("#coi-job form.job-retry").attr("style") must contain("inline")) and
          (failed.select("#coi-job .job-status-text").text must contain("Retry once it has finished")) and
          (failed.select("form#coi-disqualify").size === 1) and
          (failedOrg.select("#coi-job").text must contain("Retry once it has finished")) and
          (failedOrg.select("#coi-job form").size === 0) and
          (done.select("#coi-job").size === 0) and (done.select("form#coi-disqualify").size === 1)
      }
    }

    "say beside a failed job asked with the round form's distribution that those files are not distributed until a Retry finishes it [final review Y1]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val ask = services.distribution.NewFilesAsk(newFiles = true, titles = Nil, topUpWaiting = false, extrasToContest = false)
        val id = queuedJob(round, services.distribution.RoundConflictsHandler.Action.Disqualify, held = false, ask = Some(ask))
        DB.autoCommit(implicit s => sql"""UPDATE job SET status = 'failed',
          error = ${services.jobs.JobError(services.distribution.RoundConflictsHandler.FrozenKey, Seq("1")).encode} WHERE id = $id""".update())
        val failed = doc(app, "admin@example.com", tab(r))
        val org = doc(app, "organizer@example.com", tab(r))
        (failed.select("#coi-job-then").text === "The new files asked for with it on the round form are not distributed: " +
          "they are when a Retry finishes the job.") and (org.select("#coi-job-then").size === 1)
      }
    }

    "show a done job whose distribution asked with it was refused at its end: why, naming the round it names, until a newer distribution job [refix V1]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val ask = services.distribution.NewFilesAsk(newFiles = true, titles = Nil, topUpWaiting = false, extrasToContest = false)
        val id = queuedJob(round, services.distribution.RoundConflictsHandler.Action.Disqualify, held = false, ask = Some(ask))
        // done, its follow-up refused at its end: a round leaving out this round's files was being filled by then
        val state = """{"phase": "done", "started": true, "followUpRefused": {"key": "error.exclude.rounds.excluder.busy",
          "args": ["Excluding round"]}}"""
        DB.autoCommit(implicit s => sql"UPDATE job SET status = 'done', state = $state WHERE id = $id".update())
        val done = doc(app, "admin@example.com", tab(r))
        val org = doc(app, "organizer@example.com", tab(r))
        // a distribution of the round queued since: the files asked for are being distributed, the line gone
        DB.autoCommit(implicit s => services.jobs.JobJdbc.insert(services.jobs.NewJob(
          services.distribution.RoundDistributionHandler.Kind, Some(round.contestId),
          Some(services.distribution.RoundDistributionHandler.SubjectType), Some(r)), owner = None))
        val later = doc(app, "admin@example.com", tab(r))
        (done.select("#coi-job-then-refused").text === "The files asked for with it on the round form were not distributed: " +
          "A round that leaves out this round's files, Excluding round, is still being filled. Distribute again when it " +
          "has finished. Distribute them from the round form.") and
          (done.select("#coi-job .job-status").attr("data-status") === "done") and
          (org.select("#coi-job-then-refused").size === 1) and
          (later.select("#coi-job").size === 0) and (later.select("#coi-job-then-refused").size === 0)
      }
    }

    "show the refusal of a job that ended after a distribution with a larger id: a Retry keeps the job's id, so the distribution that ran before its end does not hide it" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val ask = services.distribution.NewFilesAsk(newFiles = true, titles = Nil, topUpWaiting = false, extrasToContest = false)
        // the conflicts job failed; a distribution of the round was then queued and done (a larger id); a Retry then
        // finished the conflicts job, its follow-up refused at that end
        val id = queuedJob(round, services.distribution.RoundConflictsHandler.Action.Disqualify, held = false, ask = Some(ask))
        val between = DB.autoCommit(implicit s => services.jobs.JobJdbc.insert(services.jobs.NewJob(
          services.distribution.RoundDistributionHandler.Kind, Some(round.contestId),
          Some(services.distribution.RoundDistributionHandler.SubjectType), Some(r)), owner = None))
        val state = """{"phase": "done", "started": true, "followUpRefused": {"key": "job.error.coi.then.jury", "args": ["1"]}}"""
        DB.autoCommit { implicit s =>
          sql"""UPDATE job SET status = 'done', created_at = NOW(3) - INTERVAL 2 HOUR, finished_at = NOW(3) - INTERVAL 1 HOUR
                WHERE id = $between""".update()
          sql"""UPDATE job SET status = 'done', state = $state, created_at = NOW(3) - INTERVAL 3 HOUR, finished_at = NOW(3)
                WHERE id = $id""".update()
        }
        val shown = doc(app, "admin@example.com", tab(r))
        // a distribution queued after the job's end: the files asked for are being distributed, the line gone
        DB.autoCommit(implicit s => sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state, created_at)
          VALUES (${services.distribution.RoundDistributionHandler.Kind}, ${round.contestId},
            ${services.distribution.RoundDistributionHandler.SubjectType}, $r, 'queued', '{}', '{}', NOW(3) + INTERVAL 1 SECOND)""".update())
        val later = doc(app, "admin@example.com", tab(r))
        (between must be_>(id)) and (shown.select("#coi-job-then-refused").size === 1) and
          (later.select("#coi-job").size === 0) and (later.select("#coi-job-then-refused").size === 0)
      }
    }

    "show a failed conflicts job also behind a newer job of another kind, its Retry kept [final review Y3]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val id = queuedJob(round, services.distribution.RoundConflictsHandler.Action.Disqualify, held = false)
        DB.autoCommit { implicit s =>
          sql"""UPDATE job SET status = 'failed',
            error = ${services.jobs.JobError(services.distribution.RoundConflictsHandler.FrozenKey, Seq("1")).encode} WHERE id = $id""".update()
          // a newer job of another pausing kind on the round, done
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
            VALUES (${services.distribution.RoundRebalanceHandler.Kind}, $contestId, 'round', $r, 'done', '{"add": 1}', '{}')""".update()
        }
        val d = doc(app, "admin@example.com", tab(r))
        (d.select("#coi-job .job-status").attr("data-src") === s"/admin/jobs/$id") and
          (d.select("#coi-job form.job-retry").attr("style") must contain("inline"))
      }
    }

    "let its contest's admin cancel it, the round released; refuse its status, Cancel and Retry to another contest's admin, an organizer, a juror, the board, an inactive membership and the signed out, nothing changed" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val former = member("former@example.com", "admin")
        UserContestJdbc.updateRole(former.getId, contestId, User.NO_ROLE)
        val id = queuedJob(round, services.distribution.RoundConflictsHandler.Action.Disqualify)
        val refused = for {
          email <- Seq("other-admin@example.com", "organizer@example.com", "juror@example.com", "board@example.com",
            "former@example.com")
        } yield (email,
          status(route(app, request(GET, Some(email), s"/admin/jobs/$id", Nil)).get),
          status(post(app, Some(email), s"/admin/jobs/$id/cancel", "returnTo" -> tab(r))),
          status(post(app, Some(email), s"/admin/jobs/$id/retry", "returnTo" -> tab(r))))
        val signedOut = (status(route(app, request(GET, None, s"/admin/jobs/$id", Nil)).get),
          redirectLocation(post(app, None, s"/admin/jobs/$id/cancel", "returnTo" -> tab(r))))
        val unchanged = (jobStatusOf(id), Round.findById(r).get.freezeCount)
        val cancel = post(app, Some("admin@example.com"), s"/admin/jobs/$id/cancel", "returnTo" -> tab(r))
        (refused.filter { case (_, s, c, t) => s == OK || c == SEE_OTHER || t == SEE_OTHER } must beEmpty) and
          (signedOut._1 === UNAUTHORIZED) and (signedOut._2 must not(beSome(tab(r)))) and
          (unchanged === ((services.jobs.JobStatus.Queued, 1))) and
          (redirectLocation(cancel) must beSome(tab(r))) and (jobStatusOf(id) === services.jobs.JobStatus.Cancelled) and
          (Round.findById(r).get.freezeCount === 0) and (Round.findById(r).get.active must beFalse) and
          (disqualified(round) must beEmpty)
      }
    }
  }


  // ---------------------------------------------------------------------------------------------------------------
  // Part 3 of docs/plans/2026-12-06-disqualify-open-round.md, task 8: an open round, with the jobs in the background as in
  // production (the POST's transaction queues the job; a worker of the scheduler takes it after the commit and runs its
  // steps, "pause" first), the worker held after the pause's commit ([[CoiPauseLatch]]) while the spec looks at the round.

  "the tab's Disqualify on an open round, jobs in the background (part 3) [J-29]" should {

    "queue only in the request; once the job's pause has committed, show its juror the paused page and answer a vote round_paused, writing nothing; then open again, the files disqualified with their votes aside" in {
      CoiPauseLatch.reset()
      testDbAppWith(play.api.inject.bind[services.distribution.RoundConflictsHandler].to[CoiPauseLatch]) { app =>
        val (round, _) = setUp()
        val r = round.getId
        val juror = idOf("juror@example.com")
        round.addUsers(Seq(RoundUser(r, juror, "jury", active = true)))
        Round.setActive(r, active = true)
        val scheduler = app.injector.instanceOf[services.jobs.JobScheduler]
        try {
          val result = post(app, Some("admin@example.com"), disqualify(r), boardPerson)
          val code = status(result)
          val paused = CoiPauseLatch.paused.await(30, java.util.concurrent.TimeUnit.SECONDS)
          val jobs = conflictJobs(r)
          val gallery = contentAsString(get(app, "juror@example.com", s"/gallery/round/$r/user/$juror/page/1"))
          val vote = route(app, FakeRequest(POST, s"/rate/round/$r/pageid/3/select/1?rates=${round.rates.id}")
            .withSession(Secured.UserName -> "juror@example.com", Secured.CurrentContestId -> contestId.toString)
            .withHeaders("X-Requested-With" -> "XMLHttpRequest").withCSRFToken).get
          val voteAnswer = (status(vote), contentAsString(vote))
          val during = (Round.isPaused(r), Round.findById(r).map(x => (x.active, x.freezeCount)), disqualified(round),
            VoteJdbc.findBy(3L, juror, r).map(_.rate))
          CoiPauseLatch.release.countDown()
          val done = jobs.map(j => scheduler.await(j.id).status)
          (code === SEE_OTHER) and (paused must beTrue) and (jobs.size === 1) and
            (gallery must contain("id=\"round-paused\"")) and
            (voteAnswer._1 === CONFLICT) and (voteAnswer._2 must contain("round_paused")) and
            (during === ((true, Some((false, 1)), Nil, Some(3)))) and
            (done === Seq(services.jobs.JobStatus.Done)) and
            (Round.findById(r).map(x => (x.active, x.freezeCount)) must beSome((true, 0))) and
            (disqualified(round) === Seq(1L, 2L)) and (voted(round) === Set(3L)) and
            (RoundImageInvariants.violations(r) must beEmpty)
        } finally CoiPauseLatch.release.countDown()
      }(Map("jobs.mode" -> "background", "jobs.pollInterval" -> "100 milliseconds"))
    }
  }


  // ---------------------------------------------------------------------------------------------------------------
  // Part 2 of docs/plans/2026-12-06-disqualify-open-round.md, task 6: the people whose files are conflicts, both tables
  // 100 a page (`coiPage`, `dqPage`), and the rules posted (`person[]` or `all`; a page's `pageId[]` or `ended`).

  private def idOf(email: String): Long = User.findByEmail(email).head.getId

  /** The board member of setUp's contest, as the people table ticks them. */
  private def boardPerson: (String, String) = "person[]" -> idOf("board@example.com").toString

  /** What [[crowd]] made: the files by each person, and the disqualified ones, by page id. */
  private final case class Crowd(board: Seq[Long], juror: Seq[Long], organizer: Seq[Long], ended: Seq[Long], still: Seq[Long]) {
    def conflicts: Seq[Long] = (board ++ juror ++ organizer).sorted
  }

  /** setUp's round with more conflicts of three people, made with SQL (no page, no vote): `byBoard` more files by its
    * board member's account (who has files 1 and 2 already), `byJuror` by "Juror one" (a juror of the contest), and
    * `byOrganizer` by "Org one" (an organizer), each `in` the round; then `ended` disqualified files (code coi) by an
    * account of no one now, and `still` disqualified files by the board member. Page ids from 10,000 on, in that order.
    * Rows without votes are consistent rows (no vote to keep aside or bring back).
    */
  private def crowd(round: Round, byBoard: Int, byJuror: Int, byOrganizer: Int, ended: Int = 0, still: Int = 0): Crowd = {
    if (User.findByEmail("juror-one@example.com").isEmpty) member("juror-one@example.com", "jury", account = Some("Juror one"))
    if (User.findByEmail("org-one@example.com").isEmpty) member("org-one@example.com", "organizer", account = Some("Org one"))
    val r = round.getId
    var next = 10000L
    def files(n: Int, author: String, status: String): Seq[Long] = if (n == 0) Nil else {
      val from = next
      val to   = from + n - 1
      next = to + 1
      val seq  = SQLSyntax.createUnsafely(s"seq_${from}_to_$to") // MariaDB's sequence engine
      val dq   = status == RoundImageJdbc.Status.Dq
      DB.autoCommit { implicit s =>
        sql"""INSERT INTO images (page_id, title, width, height, author)
              SELECT seq, CONCAT('File:Crowd ', seq, '.jpg'), 640, 480, $author FROM $seq""".update()
        if (dq)
          sql"""INSERT INTO round_image (round_id, page_id, status, added_how, dq_code, dq_detail, dq_at)
                SELECT $r, seq, $status, 'legacy', 'coi', ${s"$author — board"}, NOW(3) FROM $seq""".update()
        else
          sql"INSERT INTO round_image (round_id, page_id, status, added_how) SELECT $r, seq, $status, 'legacy' FROM $seq".update()
      }
      from to to
    }
    Crowd(files(byBoard, "Board member", RoundImageJdbc.Status.In) ++ Seq(1L, 2L),
      files(byJuror, "Juror one", RoundImageJdbc.Status.In), files(byOrganizer, "Org one", RoundImageJdbc.Status.In),
      files(ended, "Former member", RoundImageJdbc.Status.Dq), files(still, "Board member", RoundImageJdbc.Status.Dq))
  }

  /** [[post]], its answer waited for: the job it queues is there (and, run inline, done) once it returns. */
  private def sent(app: Application, email: Option[String], path: String, body: (String, String)*): Future[Result] = {
    val result = post(app, email, path, body: _*)
    status(result)
    result
  }

  /** The page ids of a table's rows (`data-coi-match`, `data-dq`). */
  private def rowIds(d: Document, attr: String): Seq[Long] = d.select(s"tr[$attr]").asScala.toSeq.map(_.attr(attr).toLong)

  "the Disqualified tab's people and pages [part 2, task 6]" should {

    "list the people whose files are conflicts, with their role and number of files, all ticked, one button with their sum; the files 100 a page, with whose, no checkbox; an organizer the tables only" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val c = crowd(round, byBoard = 150, byJuror = 60, byOrganizer = 30)
        val d = doc(app, "admin@example.com", tab(r))
        val people = d.select("#coi-people tbody tr").asScala.toSeq.map(tr =>
          (tr.attr("data-coi-person").toLong, tr.select("td, th").asScala.map(_.text.trim).filter(_.nonEmpty).toSeq))
        val boxes = d.select("#coi-people input[type=checkbox][name='person[]'][form=coi-disqualify]").asScala.toSeq
        // every page of the files: 100, 100 and 42, and a page past the last clamped to it
        val pages = (1 to 3).map(p => rowIds(doc(app, "admin@example.com", s"${tab(r)}&coiPage=$p"), "data-coi-match"))
        val past = rowIds(doc(app, "admin@example.com", s"${tab(r)}&coiPage=9"), "data-coi-match")
        val o = doc(app, "organizer@example.com", tab(r))
        (people.map(_._2) === Seq(
          Seq("Board member", "Board", "152"), Seq("Juror one", "Juror", "60"), Seq("Org one", "Organizer", "30"))) and
          (people.map(_._1) === Seq(idOf("board@example.com"), idOf("juror-one@example.com"), idOf("org-one@example.com"))) and
          (boxes.map(_.attr("value").toLong) === people.map(_._1)) and forall(boxes)(_.hasAttr("checked") must beTrue) and
          // each box named by its person's name, a visible label
          forall(boxes)(b => d.select(s"label[for=${b.id}]").text must not(beEmpty)) and
          (d.select("form#coi-disqualify button[type=submit]").text === "Disqualify the files of the ticked people (242 files)") and
          (d.select("#coi-matches tbody tr").size === 100) and (d.select("#coi-matches input").size === 0) and
          (d.select("tr[data-coi-match=10000] td").last.text === "Board member — Board") and
          (pages.map(_.size) === Seq(100, 100, 42)) and (pages.flatten.sorted === c.conflicts) and
          (people.map(_._2.last.toInt).sum === pages.flatten.size) and
          (past === pages(2)) and
          (o.select("#coi-people tbody tr").size === 3) and (o.select("#coi-people input, #coi-matches input").size === 0) and
          (o.select("form#coi-disqualify, form#coi-requalify, form#coi-requalify-ended").size === 0) and
          (o.select("#coi-matches tbody tr").size === 100) and
          // what coi-people.js reads: each box's files its row's count, the button's language and its label's templates
          forall(d.select("#coi-people tbody tr").asScala.toSeq)(tr =>
            tr.select("input[data-coi-files]").attr("data-coi-files") === tr.select("td").last.text) and
          (d.select("#coi-disqualify-submit").attr("data-lang") === "en") and
          forall(views.Plural.Forms)(form => d.select("#coi-disqualify-submit").attr(s"data-label-$form") must contain("{0}"))
      }
    }

    "queue a disqualify of exactly the ticked people's files (two of three), of every conflict for `all`; a person of another contest, or with no conflict, selects nothing; a file's id, both rules at once or none refused [Review Focus 2]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val c = crowd(round, byBoard = 3, byJuror = 4, byOrganizer = 2)
        // another contest's admin with a wiki account and a file of theirs in this round (no conflict here), and a
        // member of this contest with a wiki account and no file in the round: neither adds a file
        val otherAdmin = idOf("other-admin@example.com")
        User.setWikiAccount(otherAdmin, Some("Other admin"))
        member("no-files@example.com", "jury", account = Some("No files"))
        DB.autoCommit { implicit s =>
          sql"INSERT INTO images (page_id, title, width, height, author) VALUES (9001, 'File:Other admin.jpg', 640, 480, 'Other admin')".update()
          sql"INSERT INTO round_image (round_id, page_id, status, added_how) VALUES ($r, 9001, 'in', 'legacy')".update()
        }
        val two = sent(app, Some("admin@example.com"), disqualify(r), boardPerson, "person[]" -> idOf("juror-one@example.com").toString,
          // a person twice, another contest's admin, a negative id: the two people's files only
          boardPerson, "person[]" -> otherAdmin.toString, "person[]" -> "-5")
        val twoJobs = conflictJobs(r)
        // another contest's admin, a member with no file, an account without a wiki account, one that does not exist:
        // nobody's files
        val nobody = sent(app, Some("admin@example.com"), disqualify(r), "person[]" -> otherAdmin.toString,
          "person[]" -> idOf("no-files@example.com").toString, "person[]" -> idOf("organizer@example.com").toString,
          "person[]" -> "999999")
        val huge = sent(app, Some("admin@example.com"), disqualify(r), "person[]" -> "99999999999999999999")
        val pageIds = sent(app, Some("admin@example.com"), disqualify(r), "pageId[]" -> c.organizer.head.toString)
        val bothRules = sent(app, Some("admin@example.com"), disqualify(r), boardPerson, "all" -> "true")
        val none = sent(app, Some("admin@example.com"), disqualify(r), "status" -> "active")
        val afterRefusals = conflictJobs(r).size
        val all = sent(app, Some("admin@example.com"), disqualify(r), "all" -> "true")
        (redirectLocation(two) must beSome(tab(r))) and (flash(two).get("success") must beSome(contain("9 files"))) and
          (twoJobs.size === 1) and
          (services.distribution.RoundConflictsHandler.pagesParam(twoJobs.head).ids === (c.board ++ c.juror).sorted) and
          (services.distribution.RoundConflictsHandler.pagesParam(twoJobs.head).ids must not(contain(9001L))) and
          (flash(huge).get("error") must beSome("Invalid value")) and
          (flash(nobody).get("error") must beSome(contain("none of the ticked people's files is left to disqualify"))) and
          (flash(pageIds).get("error") must beSome("Invalid value")) and
          (flash(bothRules).get("error") must beSome("Invalid value")) and
          (flash(none).get("error") must beSome("No person ticked.")) and
          (redirectLocation(none) must beSome(s"${tab(r)}&status=active")) and
          (afterRefusals === 1) and
          (flash(all).get("success") must beSome(contain("2 files"))) and
          (services.distribution.RoundConflictsHandler.pagesParam(conflictJobs(r).last).ids === c.organizer) and
          (disqualified(round) === c.conflicts) and (RoundImageInvariants.violations(r) must beEmpty)
      }
    }

    "requalify the files ticked on a page, at most 100 (101 refused whole), and those whose conflict has ended by their own button, with that reason [task 6]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val c = crowd(round, byBoard = 0, byJuror = 0, byOrganizer = 0, ended = 30, still = 120)
        val d = doc(app, "admin@example.com", tab(r))
        val boxes = d.select("input[name='pageId[]'][form=coi-requalify]").asScala.map(_.attr("value").toLong).toSeq
        val tooMany = sent(app, Some("admin@example.com"), requalify(r),
          (c.still.take(101).map(p => "pageId[]" -> p.toString) :+ mistaken): _*)
        val endedAndPages = sent(app, Some("admin@example.com"), requalify(r), "ended" -> "true", "pageId[]" -> c.ended.head.toString)
        val refusedJobs = conflictJobs(r).size
        // a reason posted with `ended`: not a code, refused; a code, the rule's own reason all the same
        val endedUnknown = sent(app, Some("admin@example.com"), requalify(r), "ended" -> "true", "reason" -> "because")
        val unknownJobs = conflictJobs(r).size
        val ended = sent(app, Some("admin@example.com"), requalify(r), "ended" -> "true", mistaken)
        val endedJob = conflictJobs(r).last
        val again = sent(app, Some("admin@example.com"), requalify(r), "ended" -> "true")
        val page = sent(app, Some("admin@example.com"), requalify(r), (c.still.take(100).map(p => "pageId[]" -> p.toString) :+ mistaken): _*)
        (boxes === c.ended ++ c.still.take(70)) and
          (d.select("#coi-disqualified tbody tr").size === 100) and
          (d.select("form#coi-requalify-ended button[type=submit]").text === "Requalify the 30 files whose conflict has ended") and
          (d.select("form#coi-requalify-ended input[name=ended]").attr("value") === "true") and
          (d.select("form#coi-requalify-ended select, form#coi-requalify-ended input[name='pageId[]']").size === 0) and
          (flash(tooMany).get("error") must beSome("Invalid value")) and
          (flash(endedAndPages).get("error") must beSome("Invalid value")) and (refusedJobs === 0) and
          (flash(endedUnknown).get("error") must beSome) and (unknownJobs === 0) and
          (flash(ended).get("success") must beSome(contain("30 files"))) and
          (services.distribution.RoundConflictsHandler.pagesParam(endedJob).ids === c.ended) and
          (services.distribution.RoundConflictsHandler.reasonOf(endedJob) must beSome(RoundConflicts.RequalifyReason.ConflictEnded)) and
          (flash(again).get("error") must beSome("Round 1: no disqualified file's conflict of interest has ended now. Nothing changed.")) and
          (flash(page).get("success") must beSome(contain("100 files"))) and
          (disqualified(round) === c.still.drop(100)) and (RoundImageInvariants.violations(r) must beEmpty)
      }
    }

    "page both tables by coiPage and dqPage, clamped to the last; each pager beside its table, named apart, its links keeping the other's page, the tab and the filter; the forms post both pages and land on them" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        crowd(round, byBoard = 200, byJuror = 0, byOrganizer = 0, ended = 5, still = 145)
        val d = doc(app, "admin@example.com", s"${tab(r)}&coiPage=2&dqPage=9&status=active")
        val coiPager = d.select("nav#coi-matches-pager")
        val dqPager  = d.select("nav#coi-disqualified-pager")
        def links(nav: org.jsoup.select.Elements) =
          nav.select("a[href]").asScala.map(_.attr("href")).toSeq ++ nav.select("form[data-page-url]").asScala.map(_.attr("data-page-url"))
        val forms = d.select("form#coi-disqualify, form#coi-requalify, form#coi-requalify-ended").asScala.toSeq
        def hidden(f: org.jsoup.nodes.Element, name: String) = f.select(s"input[type=hidden][name=$name]").attr("value")
        val crafted = doc(app, "admin@example.com", s"${tab(r)}&coiPage=x&dqPage=-3")
        val landed = sent(app, Some("admin@example.com"), requalify(r), "pageId[]" -> "10300", mistaken, "coiPage" -> "2",
          "dqPage" -> "2", "status" -> "active")
        val endedLanded = sent(app, Some("admin@example.com"), requalify(r), "ended" -> "true", "coiPage" -> "2",
          "dqPage" -> "2", "status" -> "active")
        (coiPager.size === 1) and (dqPager.size === 1) and
          (coiPager.attr("aria-label") must not(beEmpty)) and (coiPager.attr("aria-label") !== dqPager.attr("aria-label")) and
          // beside their tables, after each one
          (d.select("div:has(#coi-matches) + nav#coi-matches-pager").size === 1) and
          (d.select("div:has(#coi-disqualified) + nav#coi-disqualified-pager").size === 1) and
          // each pager's links lead to its own table's heading: the conflicts' files (under the people), the disqualified
          forall(links(coiPager))(u => u must endWith("#coi-files")) and (d.select("h3#coi-files").size === 1) and
          forall(links(dqPager))(u => u must endWith("#coi-disqualified-heading")) and
          (d.select("#coi-matches-pager [aria-current], #coi-matches-pager .pager-range").text must contain("101")) and
          // the files of the pages asked for: the second of the conflicts, the last (second) of the disqualified
          // (the conflicts in page order: 1, 2, then 10,000 on; the disqualified files 10,200 on)
          (rowIds(d, "data-coi-match").head === 10098L) and (rowIds(d, "data-dq").head === 10300L) and
          (links(coiPager) must not(beEmpty)) and (links(dqPager) must not(beEmpty)) and
          forall(links(coiPager) ++ links(dqPager))(u => (u must contain("tab=dq")) and (u must contain("status=active"))) and
          forall(links(coiPager))(u => u must contain("dqPage=2")) and
          forall(links(dqPager))(u => u must contain("coiPage=2")) and
          (links(coiPager).exists(_.contains("coiPage=3")) must beTrue) and
          (links(dqPager).exists(u => !u.contains("dqPage=")) must beTrue) and
          (forms.size === 3) and forall(forms)(f => (hidden(f, "coiPage") === "2") and (hidden(f, "dqPage") === "2")) and
          (redirectLocation(landed) must beSome(s"${tab(r)}&coiPage=2&dqPage=2&status=active")) and
          (redirectLocation(endedLanded) must beSome(s"${tab(r)}&coiPage=2&dqPage=2&status=active")) and
          (flash(endedLanded).get("success") must beSome(contain("5 files"))) and
          (rowIds(crafted, "data-coi-match").head === 1L) and (rowIds(crafted, "data-dq").head === 10200L)
      }
    }

    "read the people in one grouped read and one page of each table, never every conflict or disqualified file: 3,000 conflicts of three people and 1,500 disqualified; the statements per GET printed for the report" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        crowd(round, byBoard = 1500, byJuror = 1000, byOrganizer = 500, ended = 500, still = 1000)
        def statements(email: String, path: String): Seq[(String, Seq[Any])] = {
          status(get(app, email, path)) // the first request warms what is cached
          val seen     = scala.collection.mutable.ListBuffer.empty[(String, Seq[Any])]
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener = (sql, params, ms) => {
            seen.synchronized(seen += (sql -> params.toSeq)); previous(sql, params, ms)
          }
          try status(get(app, email, path))
          finally GlobalSettings.queryCompletionListener = previous
          seen.synchronized(seen.toList)
        }
        val admin = statements("admin@example.com", tab(r))
        val organizer = statements("organizer@example.com", tab(r))
        val d = doc(app, "admin@example.com", tab(r))
        println(s"statements per GET of the Disqualified tab (3,002 conflicts, 1,500 disqualified): admin ${admin.size}, " +
          s"organizer ${organizer.size}; the most parameters of one ${(admin ++ organizer).map(_._2.size).max}")
        // the tab's reads of the round's rows (the people, a page of each table, the ended count), each EXPLAINed in this
        // database: round_image by its primary key, the round's rows only; images by its primary key, never scanned
        // each by a fragment of its own: the people, the conflicts' page, the disqualified files' page, the ended count
        val fragments = Seq("SELECT MIN(i.author), COUNT(*) FROM round_image ri", "AND BINARY i.author IN",
          "UNIX_TIMESTAMP(dq_at) FROM round_image", "rd.dq_code = ?")
        val tabReads = fragments.flatMap(f => admin.find(_._1.replaceAll("\\s+", " ").contains(f)))
        val plans = tabReads.map { case (sql, params) =>
          sql.replaceAll("\\s+", " ").take(120) -> DB.readOnly(implicit s => SQL("EXPLAIN " + sql).bind(params: _*)
            .map(rs => (rs.string("table"), rs.string("type"), rs.stringOpt("key"), rs.stringOpt("ref"), rs.long("rows"),
              rs.stringOpt("Extra"))).list())
        }
        plans.foreach { case (sql, rows) => println(s"EXPLAIN $sql\n  " + rows.mkString("\n  ")) }
        (d.select("#coi-people tbody tr").size === 3) and
          (d.select("form#coi-disqualify button[type=submit]").text === "Disqualify the files of the ticked people (3,002 files)") and
          (d.select("form#coi-requalify-ended button[type=submit]").text === "Requalify the 500 files whose conflict has ended") and
          (d.select("#coi-matches tbody tr").size === 100) and (d.select("#coi-disqualified tbody tr").size === 100) and
          // no list of a table's every file reaches SQL: at most a page of ids, and the history's (none here)
          ((admin ++ organizer).map(_._2.size).max must beLessThan(150)) and
          (plans.size === 4) and (tabReads.distinct.size === 4) and
          // the ended count only for a viewer offered its button: not for the organizer
          (organizer.exists(_._1.contains("rd.dq_code")) must beFalse) and
          forall(plans.flatMap(_._2)) { case (table, access, key, _, _, _) =>
            (key must beSome("PRIMARY")) and (access must not(beEqualTo("ALL"))) and
              (if (table == "i") access === "eq_ref" else access must beOneOf("ref", "range"))
          }
      }
    }
  }
}

/** The conflicts job with its worker held after the commit of its "pause" (jobs in the background), until the spec
  * releases it: the round as its jurors meet it while the job holds it open.
  */
class CoiPauseLatch @javax.inject.Inject() (config: play.api.Configuration,
    distribution: services.distribution.RoundDistributionHandler)
    extends services.distribution.RoundConflictsHandler(config, distribution) {
  override def step(job: services.jobs.Job, ctx: services.jobs.StepContext): services.jobs.StepResult = {
    val result = super.step(job, ctx)
    if (services.distribution.RoundConflictsHandler.stateOf(job).phase == services.distribution.RoundConflictsHandler.Phase.Pause)
      result match {
        case _: services.jobs.StepResult.Continue =>
          ctx.afterCommit {
            CoiPauseLatch.paused.countDown()
            CoiPauseLatch.release.await(30, java.util.concurrent.TimeUnit.SECONDS): Unit
          }
        case _ => ()
      }
    result
  }
}

object CoiPauseLatch {
  @volatile var paused  = new java.util.concurrent.CountDownLatch(1)
  @volatile var release = new java.util.concurrent.CountDownLatch(1)
  def reset(): Unit = { paused = new java.util.concurrent.CountDownLatch(1); release = new java.util.concurrent.CountDownLatch(1) }
}
