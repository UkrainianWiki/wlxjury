package controllers
package round.jurors

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.libs.json.JsObject
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.SignIn._
import testkit.TestData
import testkit.{AppDbSpec, RoundPhaseFixtures}

import java.time.LocalDate
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** "Jurors and voting" (`GET /admin/rounds/{id}/jurors`, docs/plans/2026-12-04-jurors-and-voting.md, part 1, task 2):
  * the round's jury page for its whole life, for those who administer the round (its contest's admins and root).
  *  - before its files are found, and for a creation that failed, was cancelled or did not finish: its state and
  *    next step, as before, no section; held in review and ready: setup step 3's form; given out (open, stopped,
  *    held by a job, frozen): six sections, each under its own heading: the jurors (the statistics' table with its
  *    actions row), the jurors per file, the files for each juror, the rating (its own form, part 3), the directions
  *    and coordinator note, the deadline;
  *  - the texts' Save (`POST …/jurors/texts`) and Pause/Resume are shown where `flow.RoundActions` offers them; a
  *    refused one says why in its place;
  *  - the texts' save stores what was typed, in the round's change log, back on the page with a message; a refused
  *    save shows the page again with the typed values and the error; refused, unchanged, to another contest's admin,
  *    an organizer, a juror, an inactive membership, the signed out and without the CSRF token; never switching the
  *    session's contest; an unknown round's is a 404;
  *  - an admin who judges the round sees only their own votes in its table while it is open or held open;
  *  - the page and its actions (`RoundJurorsPage.load`, `offered`) are for the round's admins and root only;
  *  - the texts' form keeps what was typed (part 2, task 4a): the round form's draft script, under a key of the form's
  *    own (`RoundFormDraft.textsKey`), the receipt after a save that succeeded only;
  *  - the jury's changes in place (part 2, task 5): add a juror (`?add=`), reassign a juror's files (`?reassign=`) and
  *    the jurors per file (`?perFile=`) open their preview in their section, each where `flow.RoundActions` offers it
  *    and its reason where it refuses; the confirm lands back on the page with the shares' sentence; a confirm out of
  *    date, refused or malformed shows the section again with its reason, changing nothing; the old addresses redirect
  *    here with the choice;
  *  - the rating (part 3, task 8): its form and Save where `flow.RoundActions` offers what it saves, each field by its
  *    own rule; a save lands at the section with its message; a vote cast since the page refuses a new rating; refused,
  *    unchanged, to the accounts the texts' save refuses, without the CSRF token, and never switching the contest.
  */
class RoundJurorsPageSpec extends AppDbSpec with RoundPhaseFixtures {

  private val Sections = Seq("round-jurors-jurors", "round-jurors-per-file", "round-jurors-share", "round-jurors-rating",
    "round-jurors-texts", "round-jurors-deadline")

  private val Headings = Seq("Jurors", "Jurors per file", "Files for each juror", "Rating",
    "Directions and coordinator note", "Deadline")

  private def jurorsPath(r: Round) = s"/admin/rounds/${r.getId}/jurors"
  private def textsPath(r: Round) = s"/admin/rounds/${r.getId}/jurors/texts"

  private def signed[A](request: FakeRequest[A], user: Option[User], current: Option[Long]): FakeRequest[A] =
    user.fold(request)(request.signedInAs(_, current))

  private def get(app: Application, user: Option[User], path: String, current: Option[Long] = None,
      flash: Seq[(String, String)] = Nil): Future[Result] =
    route(app, signed(FakeRequest(GET, path), user, current).withFlash(flash: _*).withCSRFToken).get

  private def doc(result: Future[Result]): Document = Jsoup.parse(contentAsString(result))

  private def get_(app: Application, user: User, r: Round): Future[Result] = get(app, Some(user), jurorsPath(r))

  private def page(app: Application, user: User, r: Round): Document = {
    val result = get(app, Some(user), jurorsPath(r))
    status(result) aka jurorsPath(r) must_== OK
    doc(result)
  }

  private def texts(directions: String, note: String, deadline: String): Seq[(String, String)] =
    Seq("directions" -> directions, "coordinatorNote" -> note, "deadline" -> deadline)

  private def post(app: Application, user: Option[User], r: Round, body: Seq[(String, String)],
      current: Option[Long] = None): Future[Result] =
    route(app,
      signed(FakeRequest(POST, textsPath(r)).withFormUrlEncodedBody(body: _*), user, current).withCSRFToken).get

  private def stored(r: Round): (Option[String], Option[String], Option[LocalDate]) = {
    val s = roundDao.findById(r.getId).get
    (s.directions, s.coordinatorNote, s.deadline)
  }

  /** The round's settings entries but the one its Distribute wrote (the fixture gives the round out through the
    * jurors form, which logs the distribution: `distributed` in the detail): those the page's own saves write.
    */
  private def entries(c: PhaseContest, r: Round): Seq[ContestChange] =
    ContestChangeJdbc.findByRound(c.id, r.getId, 50, ContestChangeJdbc.RoundSettingKinds)
      .filter(e => (e.detail \ "distributed").toOption.isEmpty && (e.detail \ "ended").toOption.isEmpty)

  /** The forms posting to a route that start with `action`, with a submit that is not disabled. */
  private def liveForms(d: Document, action: String) =
    d.select(s"""form[action^="$action"]""").asScala.filter(f =>
      f.attr("method").equalsIgnoreCase("post") &&
        f.select("button[type=submit], input[type=submit]").asScala.exists(b => !b.hasAttr("disabled")))

  /** An element's words as shown, without a help link's hidden text (the headings have one). */
  private def text(d: Document, id: String): String = views.HelpLinksCheck.visibleText(d.getElementById(id))

  /** Another contest's admin, and a member of the round's contest whose membership is inactive. */
  private def outsiders(): (User, User) = {
    val other = phaseContest("WLE", "Nepal")
    UserContestJdbc.createMembership(other.adminJuror.getId, other.id, User.ADMIN_ROLE)
    (other.admin, other.adminJuror)
  }

  "Jurors and voting" should {

    "answer its admin and root with each phase's content: no section before the round is given out, the step's form while it is ready, the six sections after" in {
      testDbApp { app =>
        val c = phaseContest()
        // the step's own submit keeps its action's name; the links to the page say "Next: jurors and voting"
        val distribute = app.injector.instanceOf[play.api.i18n.MessagesApi]
          .preferred(Seq(play.api.i18n.Lang("en")))("round.review.distribute")
        val seen = for {
          phase <- Phase.all
          round = roundIn(c, phase)
          viewer <- Seq(c.admin, c.root)
        } yield {
          val result = get(app, Some(viewer), jurorsPath(round))
          val d = doc(result)
          val givenOut = (Phase.givenOut ++ Phase.held)(phase)
          val sections = Sections.filter(id => d.getElementById(id) != null)
          val headings = Sections.map(id => text(d, s"$id-heading"))
          val step = liveForms(d, s"/admin/rounds/${round.getId}/distribute").nonEmpty
          val wrong = Seq(
            Option.when(status(result) != OK)(s"status ${status(result)}"),
            Option.when(sections != (if (givenOut) Sections else Nil))(s"sections $sections"),
            Option.when(givenOut && headings != Headings)(s"headings $headings"),
            Option.when(step != (phase == Phase.Ready))(s"the step's form ${if (step) "shown" else "missing"}"),
            Option.when(!d.title.contains("Jurors and voting"))(s"title ${d.title}"),
            // the round's header (design D, step 3): its h1 the page's one, its own tab current
            Option.when(d.select("h1").asScala.map(_.id).toSeq != Seq("round-header-name"))(s"h1s ${d.select("h1")}"),
            Option.when(
              d.select("#round-header-menu [aria-current]").asScala.map(_.id).toSeq != Seq("round-header-tab-jurors")
            )(
              "the current tab"),
            // what it shows before: the files being matched, none matched, a re-apply unfinished, the state of a creation
            Option.when(phase == Phase.Matching && d.getElementById("round-jurors-filling") == null)("no filling line"),
            Option.when(phase == Phase.NoFiles && d.getElementById("round-jurors-no-files") == null)("no no-files line"),
            Option.when(phase == Phase.Unfinished && d.getElementById("round-jurors-reapply-unfinished") == null)(
              "no re-apply line"),
            Option.when(
              Phase.creating(phase) && phase != Phase.Distributing && d.getElementById("round-jurors-state") == null
            )("no state"),
            Option.when(!givenOut && d.getElementById("round-texts-save") != null)("the texts' form before given out"),
            Option.when(Set[Phase](Phase.Ready, Phase.NoFiles, Phase.Unfinished)(phase) &&
              d.select("#round-jurors-form button[type=submit]").asScala.map(_.text).toSeq != Seq(distribute))(
              s"the step's submit ${d.select("#round-jurors-form button[type=submit]").asScala.map(_.text)}, not $distribute")
          ).flatten
          (phase.id, viewer.email) -> wrong
        }
        seen.filter(_._2.nonEmpty) must beEmpty
      }
    }

    "refuse an organizer, a juror, another contest's admin and an inactive membership; send the signed out to sign in" in {
      testDbApp { app =>
        val c = phaseContest()
        val (otherAdmin, inactive) = outsiders()
        UserContestJdbc.createMembership(inactive.getId, c.id, User.NO_ROLE)
        val round = roundIn(c, Phase.Open)
        val codes =
          Seq(c.organizer, c.jurors.head, otherAdmin, inactive).map(u => status(get(app, Some(u), jurorsPath(round))))
        val signedOut = get(app, None, jurorsPath(round))
        (codes === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth")))
      }
    }

    "show the statistics' table, its pause carrying the page as the way back, and the jury's changes as forms of the page" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        candidate(c)
        val d = page(app, c.admin, round, "?status=active")
        val jurors = d.getElementById("round-jurors-jurors")
        val perFile = d.getElementById("round-jurors-per-file")
        val pause = liveForms(d, "/round/setrounduser")
        def fields(id: String) =
          d.select(s"form#$id input[type=hidden]").asScala.map(i => i.attr("name") -> i.attr("value")).toSet
        (jurors.select("table.wlx-stat-table tbody tr").size === 2) and
          // no link to another page for the jury's changes: the page's own GET forms, keeping the Rounds page's filter
          (d.select(
            "#round-juror-add-link, #round-quorum-link, a[href*=/add-juror], a[href*=/reassign-juror], a[href*=/quorum]")
            .size === 0) and
          (jurors.select("form#round-juror-add-choose[method=get]").attr("action") === jurorsPath(
            round) + "#round-jurors-add") and
          (jurors.select("#round-juror-add-choose button[type=submit]").text === "Add juror…") and
          (fields("round-juror-add-choose") === Set("status" -> "active")) and
          (perFile.select("#round-quorum-line").text === "Jurors per file: all") and
          (perFile.select("form#round-quorum-choose[method=get]").attr("action") === jurorsPath(
            round) + "#round-jurors-per-file") and
          (perFile.select("#round-quorum-choose button[type=submit]").text === "Change…") and
          (fields("round-quorum-choose") === Set("status" -> "active")) and
          (jurors.select("a.round-juror-reassign").asScala.map(_.attr("href")).forall(
            _.contains("status=active")) must beTrue) and
          (pause.size === 2) and
          (pause.forall(_.select("input[name=from]").attr("value") == "jurors") must beTrue)
      }
    }

    "say the files for each juror: every file with no jurors per file; the files times the jurors per file over the active jurors; none active" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val all = text(page(app, c.admin, round), "round-jurors-share-line")
        DB.autoCommit { implicit s => sql"UPDATE round SET distribution = 2 WHERE id = ${round.getId}".update() }
        // juror1, juror2 and the admin juror are active: 8 files × 2 ÷ 3
        val some = text(page(app, c.admin, round), "round-jurors-share-line")
        (c.jurors :+ c.adminJuror).foreach(j =>
          services.distribution.RoundRebalanceService.setJurorActive(round.getId, j.getId, active = false))
        val none = text(page(app, c.admin, round), "round-jurors-share-line")
        (all === "Every juror gets every file (8).") and
          (some === "Files in the round: 8 × jurors per file: 2 ÷ active jurors: 3 — about 5 for each juror.") and
          (none === "No juror is active: nobody votes in the round now.")
      }
    }

    "show a yes/no round's rating read only, with the rule's reason, once a vote is cast: nothing in it can be saved" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val row = VoteJdbc.byRound(round.getId).head
        VoteJdbc.rate(row.pageId, row.juryId, round.getId, 1)
        val rating = page(app, c.admin, round).getElementById("round-jurors-rating")
        (rating.select("form, select, input").size === 0) and
          (rating.select("[data-field=rates]").size must be_>=(1)) and
          (rating.select("#round-jurors-rates-note").text must contain("can’t change once a vote is cast")) and
          (rating.select("a[href*=/rules]").size === 0)
      }
    }

    "save the texts of an open and of a stopped round, in the round's change log, back at the texts with a message" in {
      testDbApp { app =>
        val c = phaseContest()
        val open = roundIn(c, Phase.Open)
        val stopped = roundIn(c, Phase.Stopped)
        val saved = post(app, Some(c.admin), open,
          texts("Look at the photo,\r\nnot the monument.", "From the lists.", "2026-12-15"))
        val savedStopped = post(app, Some(c.root), stopped, texts("Rate composition.", "", "2027-01-31"))
        // both saves done before anything is read
        val codes = (status(saved), status(savedStopped))
        val entry = entries(c, open).find(_.kind == ContestChangeJdbc.RoundChanged)
        val changed = entry.flatMap(e => (e.detail \ "changed").asOpt[JsObject]).getOrElse(JsObject.empty)
        val stoppedEntry = entries(c, stopped).find(_.kind == ContestChangeJdbc.RoundChanged)
        val stoppedChanged = stoppedEntry.flatMap(e => (e.detail \ "changed").asOpt[JsObject]).getOrElse(JsObject.empty)
        val back = get(app, Some(c.admin), jurorsPath(open), flash = flash(saved).data.toSeq)
        val d = doc(back)
        // the statistics show the entry as they showed a change made on the round form
        val statResult = get(app, Some(c.organizer), s"/roundstat/${open.getId}")
        val stat = doc(statResult)
        (codes === ((SEE_OTHER, SEE_OTHER))) and
          (redirectLocation(saved) must beSome(s"/admin/rounds/${open.getId}/jurors#round-jurors-texts")) and
          (stored(open) === ((Some("Look at the photo,\nnot the monument."), Some("From the lists."),
            Some(LocalDate.of(2026, 12, 15))))) and
          (entry.map(_.actorId) must beSome(c.admin.getId)) and
          (changed.keys.toSet === Set("directions", "coordinatorNote", "deadline")) and
          // each text's old and new values
          ((changed \ "directions" \ "from").toOption.map(_.toString) must beSome("null")) and
          ((changed \ "directions" \ "to").as[String] === "Look at the photo,\nnot the monument.") and
          ((changed \ "coordinatorNote" \ "from").toOption.map(_.toString) must beSome("null")) and
          ((changed \ "coordinatorNote" \ "to").as[String] === "From the lists.") and
          ((changed \ "deadline" \ "from").toOption.map(_.toString) must beSome("null")) and
          ((changed \ "deadline" \ "to").as[String] === "2026-12-15") and
          (status(statResult) === OK) and
          (stat.select(".round-change-item[data-field=deadline]").text must contain("Deadline: — → 2026-12-15")) and
          // the stopped round's: its own message and entry (root's), only what changed
          (flash(savedStopped).get("success") must beSome(contain("saved"))) and
          (redirectLocation(savedStopped) must beSome(s"/admin/rounds/${stopped.getId}/jurors#round-jurors-texts")) and
          (stoppedEntry.map(_.actorId) must beSome(c.root.getId)) and
          (stoppedChanged.keys.toSet === Set("directions", "deadline")) and
          ((stoppedChanged \ "deadline" \ "to").as[String] === "2027-01-31") and
          (text(d, "flash-success") must contain("saved")) and
          (d.getElementById("directions").text === "Look at the photo,\nnot the monument.") and
          (d.getElementById("deadline").attr("value") === "2026-12-15") and
          (stored(stopped) === ((Some("Rate composition."), None, Some(LocalDate.of(2027, 1, 31)))))
      }
    }

    "refuse a text over the limit and a wrong date: the page again, 400, the typed values and the error kept, nothing saved" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        Round.setDetails(round.getId, Some("Kept"), Some("Kept note"), Some(LocalDate.of(2026, 12, 1)))
        val kept = stored(round)
        val long = post(app, Some(c.admin), round, texts("x" * 2001, "Typed note", ""))
        val longDoc = doc(long)
        val badDate = post(app, Some(c.admin), round, texts("Typed", "", "2026-02-30"))
        val badDoc = doc(badDate)
        (status(long) === BAD_REQUEST) and
          (longDoc.select("#directions_field .invalid-feedback").text must contain("2,000")) and
          (longDoc.getElementById("directions").text === "x" * 2001) and
          (longDoc.getElementById("coordinatorNote").text === "Typed note") and
          (longDoc.select("#round-texts-errors a[href=#directions_field]").size === 1) and
          (status(badDate) === BAD_REQUEST) and
          (badDoc.select("#deadline_field .invalid-feedback").text must contain("2000-01-01")) and
          (badDoc.getElementById("deadline").attr("value") === "2026-02-30") and
          (badDoc.getElementById("directions").text === "Typed") and
          (stored(round) === kept) and (entries(c, round) must beEmpty)
      }
    }

    "read the viewer, the phase and the facts on a refused texts' save once for its check and once for the page shown again (read after the jurors' table's counts, the GET's once), its header included [fix round 1; K3]" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val r = roundDao.findById(round.getId).get
        val user = Secured.withDerivedRoles(sessionOf(c.admin, c.id))
        def statements(run: => Any): Seq[String] = {
          val seen = scala.collection.mutable.ListBuffer.empty[String]
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener = (sql, params, ms) => {
            seen.synchronized(seen += (sql + " " + params.mkString("[", ", ", "]"))); previous(sql, params, ms)
          }
          try run
          finally GlobalSettings.queryCompletionListener = previous
          seen.synchronized(seen.toList)
        }
        // what reading the viewer, the phase and the facts runs
        val reads = statements {
          RoundViewers.of(user, r); val rd = RoundPhases.reading(r)
          RoundActionFacts.read(user, r, rd.latestJob, rd.latestDistribution)(AutoSession)
        }.toSet
        def counted(all: Seq[String]) = all.filter(reads).groupBy(identity).map { case (sql, n) => sql -> n.size }
        val get = counted(statements(contentAsString(get_(app, c.admin, round))))
        val refused = counted(statements(contentAsString(post(app, Some(c.admin), round, texts("x" * 2001, "", "")))))
        // each such statement no more often than twice the page's GET, which reads them once for its sections and header:
        // the Save's own check, and the page's own reading at its render
        val more = refused.collect {
          case (sql, n) if n > 2 * get.getOrElse(sql, 0) => s"${n}x (GET ${get.getOrElse(sql, 0)}x) $sql"
        }
        (reads.size must beGreaterThan(5)) and (get.nonEmpty must beTrue) and (more must beEmpty)
      }
    }

    "refuse the texts' save, unchanged, to another contest's admin, an organizer, a juror, an inactive membership and the signed out" in {
      testDbApp { app =>
        val c = phaseContest()
        val (otherAdmin, inactive) = outsiders()
        UserContestJdbc.createMembership(inactive.getId, c.id, User.NO_ROLE)
        val round = roundIn(c, Phase.Open)
        val body = texts("Changed", "Changed", "2026-12-24")
        val codes = Seq(otherAdmin, c.organizer, c.jurors.head, inactive).map(u => status(post(app, Some(u), round, body)))
        val signedOut = post(app, None, round, body)
        (codes === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (stored(round) === ((None, None, None))) and (entries(c, round) must beEmpty)
      }
    }

    "refuse the texts' save of a round not given out: the page's refusal, nothing saved" in {
      testDbApp { app =>
        val c = phaseContest()
        val ready = roundIn(c, Phase.Ready)
        val result = post(app, Some(c.admin), ready, texts("Early", "", ""))
        val back = doc(get(app, Some(c.admin), jurorsPath(ready), flash = flash(result).data.toSeq))
        (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(jurorsPath(ready))) and
          (text(back, "flash-error") must contain("isn’t given out")) and
          (text(back, "flash-error") must contain("saved with Distribute")) and (stored(ready) === ((None, None, None)))
      }
    }

    "refuse the texts' save of a round being created, or whose creation failed, was cancelled or did not finish, " +
      "with its own reason: Distribute saves them once its files are found (review M2)" in {
        testDbApp { app =>
          val c = phaseContest()
          val said = Seq(Phase.Distributing, Phase.CreationFailed, Phase.CreationCancelled,
            Phase.CreationIncomplete).map { phase =>
            val round = roundIn(c, phase)
            val result = post(app, Some(c.admin), round, texts("Early", "", ""))
            val back = doc(get(app, Some(c.admin), jurorsPath(round), flash = flash(result).data.toSeq))
            (phase, status(result), text(back, "flash-error"), stored(round))
          }
          foreach(said) { case (phase, code, error, kept) =>
            (code aka phase.id must_== SEE_OTHER) and (error aka phase.id must contain(
              "is being created, or its creation stopped")) and
              (error aka phase.id must contain(
                "here once it is given out, or with Distribute if its files are found again")) and (error aka phase.id must not(
                contain("yet"))) and (kept aka phase.id must_== ((None, None, None)))
          }
        }
      }

    "need the CSRF token for the texts' save" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val csrf = token(app)
        def send(extra: (String, String)*) = route(app,
          FakeRequest(POST, textsPath(round))
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> c.admin.email, "csrfToken" -> csrf)
            .withFormUrlEncodedBody((texts("With token", "", "") ++ extra): _*))
          .get
        val missing = status(send())
        val forged = status(send("csrfToken" -> "forged"))
        val unchanged = stored(round)
        (missing === FORBIDDEN) and (forged === FORBIDDEN) and (unchanged === ((None, None, None))) and
          (status(send("csrfToken" -> csrf)) === SEE_OTHER) and (stored(round)._1 must beSome("With token"))
      }
    }

    "switch the session to the round's contest on the page's GET, never on the texts' POST" in {
      testDbApp { app =>
        val c = phaseContest()
        val other = phaseContest("WLE", "Nepal")
        UserContestJdbc.createMembership(c.admin.getId, other.id, User.JURY_ROLE)
        val round = roundIn(c, Phase.Open)
        val view = get(app, Some(c.admin), jurorsPath(round), current = Some(other.id))
        val posted = post(app, Some(c.admin), round, texts("From another contest", "", ""), current = Some(other.id))
        (status(view) === OK) and (session(view).get(Secured.CurrentContestId) must beSome(c.id.toString)) and
          (status(posted) === SEE_OTHER) and
          (session(posted).get(Secured.CurrentContestId) must not(beSome(c.id.toString))) and
          (stored(round)._1 must beSome("From another contest"))
      }
    }

    "show a round a job holds with Pause/Resume's reason and no live pause form, the job, and still the texts' Save" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.HeldOpen)
        val d = page(app, c.admin, round)
        val messages = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
        // the hold as the line the header replaced read it (RoundJobHold.of the round, its key's active job)
        val hold = services.distribution.RoundJobHold.of(roundDao.findById(round.getId).get)
        (liveForms(d, "/round/setrounduser") must beEmpty) and
          (text(d, "round-juror-pause-refused") must contain("has a job running")) and
          (d.select("td.juror-voting").size === 2) and
          // the job's hold said once, by the header's state (its words and what happens when the job ends), not by a
          // line of the page's own that repeated them
          (d.getElementById("round-jurors-hold") must beNull) and
          (hold must beSome) and
          (text(d, "round-header-state") ===
            (messages(hold.get.stateKey, messages(hold.get.whatKey)) + " " + messages(hold.get.afterKey))) and
          (text(d, "round-header-state-after") === messages(hold.get.afterKey)) and
          (liveForms(d, textsPath(round)).map(_.id) === Seq("round-texts-save"))
      }
    }

    "keep Pause/Resume, the texts' Save and Change… for an admin who judges the open round (Change… since the maintainer's decision of 2026-12-10)" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val d = page(app, c.adminJuror, round)
        (liveForms(d, "/round/setrounduser").size === 2) and
          (liveForms(d, textsPath(round)).map(_.id) === Seq("round-texts-save")) and
          (d.select("#round-quorum-choose").size === 1) and (d.getElementById("round-quorum-locked") must beNull)
      }
    }

    "hide the other jurors' votes from an admin who judges the round while it is open or held open, and show them once it is stopped" in {
      testDbApp { app =>
        val c = phaseContest()
        val open = roundIn(c, Phase.Open)
        val held = roundIn(c, Phase.HeldOpen)
        // a vote of each kind cast by the first juror, so that the cells have something to hide
        Seq(open, held).foreach(r =>
          DB.autoCommit { implicit s =>
            sql"UPDATE vote SET rate = 1 WHERE round_id = ${r.getId} AND jury_id = ${c.jurors.head.getId} ORDER BY page_id LIMIT 1".update()
            sql"UPDATE vote SET rate = -1 WHERE round_id = ${r.getId} AND jury_id = ${c.jurors.head.getId} AND rate = 0 ORDER BY page_id LIMIT 1".update()
          })
        def cells(d: Document, css: String) = d.select(s"#round-jurors-jurors $css").eachText().asScala.toSeq
        def links(d: Document, juror: Long) = d.select(s"#round-jurors-jurors table a[href*=/user/$juror/]").size
        def hidden(d: Document) = {
          val rows = d.select("#round-jurors-jurors table.wlx-stat-table tbody tr").size
          (rows === 2) and
            (cells(d, "td.juror-selected") === Seq.fill(rows)("—")) and
            (cells(d, "td.juror-rejected") === Seq.fill(rows)("—")) and
            (c.jurors.map(j => links(d, j.getId)) === Seq(0, 0)) and (links(d, 0) === 0) and
            (cells(d, "th.round-total-rate") === Seq("—", "—", "—"))
        }
        val whileOpen = hidden(page(app, c.adminJuror, open))
        val whileHeld = hidden(page(app, c.adminJuror, held))
        Round.setActiveOutcome(open.getId, active = false, c.admin.id)
        val stopped = page(app, c.adminJuror, open)
        whileOpen and whileHeld and
          (cells(stopped, "td.juror-selected") must not(contain("—"))) and
          (cells(stopped, "td.juror-selected").exists(_.contains("1")) must beTrue) and
          (cells(stopped, "td.juror-rejected").exists(_.contains("1")) must beTrue) and
          (links(stopped, c.jurors.head.getId) must be_>(0)) and (links(stopped, 0) must be_>(0)) and
          (cells(stopped, "th.round-total-rate") must beEmpty)
      }
    }

    "answer 404 to the texts' save of an unknown round, saving nothing" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val unknown = round.copy(id = Some(round.getId + 1000))
        (status(post(app, Some(c.admin), unknown, texts("Lost", "", ""))) === NOT_FOUND) and
          (stored(round) === ((None, None, None)))
      }
    }

    "clear a stored text with an empty field, and leave an open round open with its votes as they were" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        Round.setDetails(round.getId, Some("Kept"), Some("Kept note"), Some(LocalDate.of(2026, 12, 1)))
        def votes = DB.readOnly { implicit s =>
          sql"SELECT id, page_id, jury_id, rate FROM vote WHERE round_id = ${round.getId} ORDER BY id"
            .map(rs => (rs.long(1), rs.long(2), rs.long(3), rs.int(4))).list()
        }
        val before = votes
        val result = post(app, Some(c.admin), round, texts("", "Kept note", ""))
        val code = status(result)
        val after = roundDao.findById(round.getId).get
        (code === SEE_OTHER) and (stored(round) === ((None, Some("Kept note"), None))) and
          (before must not(beEmpty)) and (votes === before) and
          (after.active must beTrue) and (after.lifecycle === Round.Status.Active) and
          (controllers.RoundPhases.read(after) === Phase.Open)
      }
    }

    "save the texts of a round a job holds and of one left frozen, as RoundActions offers it" in {
      testDbApp { app =>
        val c = phaseContest()
        val saved = Seq(Phase.HeldOpen, Phase.LeftFrozen).map { phase =>
          val round = roundIn(c, phase)
          val result = post(app, Some(c.admin), round, texts(s"In ${phase.id}", "", "2026-12-20"))
          (phase.id, status(result), redirectLocation(result), stored(round)) ->
            ((phase.id, SEE_OTHER, Some(s"/admin/rounds/${round.getId}/jurors#round-jurors-texts"),
              (Some(s"In ${phase.id}"), None, Some(LocalDate.of(2026, 12, 20)))))
        }
        saved.map(_._1) === saved.map(_._2)
      }
    }

    "show an open round with a job on its key that does not hold it with Pause/Resume's reason and no live pause form" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        job(c, round, services.distribution.RoundRebalanceHandler.Kind, None, "add" -> c.jurors.head.getId)
        val d = page(app, c.admin, round)
        (controllers.RoundPhases.read(roundDao.findById(round.getId).get) === Phase.Open) and
          (liveForms(d, "/round/setrounduser") must beEmpty) and
          (text(d, "round-juror-pause-refused") must contain("has a job running")) and
          (d.select("td.juror-voting").size === 2)
      }
    }

    "give the page and its actions to the round's admins and root only, also when called directly" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        implicit val messages: play.api.i18n.Messages =
          play.api.i18n.MessagesImpl(play.api.i18n.Lang("en"), app.injector.instanceOf[play.api.i18n.MessagesApi])
        val service = services.TestRoundServices.roundService()
        val rebalance = new services.distribution.RoundRebalanceService(services.TestRoundServices.inlineScheduler())
        def load(u: User) = RoundJurorsPage.load(sessionOf(u, c.id), round, service, rebalance, criteriaEnabled = false,
          choice = Some(RoundJurorsPage.Choice.PerFile(1)))
        def offered(u: User) = Seq(RoundJurorsPage.Pause, RoundJurorsPage.TextsSave).map(a =>
          RoundJurorsPage.offered(sessionOf(u, c.id), round, a))
        (load(c.admin).map(_.viewer) must beSome(flow.Viewer.Admin: flow.Viewer)) and
          (load(c.admin).flatMap(_.quorum).flatMap(_.plan) must beSome) and
          (load(c.root).map(_.viewer) must beSome(flow.Viewer.Root: flow.Viewer)) and
          (offered(c.admin) === Seq(true, true)) and
          (load(c.organizer) must beNone) and (load(c.jurors.head) must beNone) and
          (offered(c.organizer) === Seq(false, false)) and (offered(c.jurors.head) === Seq(false, false))
      }
    }

    "carry the texts' draft key on their form of a round given out and load the draft script; neither on the step's form" in {
      testDbApp { app =>
        val c = phaseContest()
        val open = roundIn(c, Phase.Open)
        val ready = roundIn(c, Phase.Ready)
        val d = page(app, c.admin, open)
        val form = d.getElementById("round-texts-save")
        val reset = form.getElementById("round-texts-reset")
        val step = page(app, c.admin, ready)
        (form.attr("data-round-draft-key") === RoundFormDraft.textsKey(c.admin.getId, c.id, open.getId)) and
          (form.hasAttr("data-round-draft-keep") must beTrue) and
          // the draft owns the values across navigation: no browser restores them on its own
          (form.attr("autocomplete") === "off") and
          (d.select("script[src*=round-form-draft.js]").size === 1) and
          (form.select("#round-draft-restored[hidden][role=status]").size === 1) and
          (reset must not(beNull)) and (reset.hasAttr("hidden") must beTrue) and
          (reset.attr("data-reset-url") === jurorsPath(open)) and
          (reset.hasAttr("data-round-draft-reset") must beTrue) and
          (step.select("[data-round-draft-key]").size === 0) and
          (step.select("script[src*=round-form-draft.js]").size === 0) and
          // a read-only form (its Save refused or hidden) has nothing to keep
          (Seq[Map[String, flow.Availability]](Map.empty, Map(RoundJurorsPage.TextsSave -> flow.Availability.Hidden),
            Map(RoundJurorsPage.TextsSave -> flow.Availability.Refused("round.texts.refused")))
            .map(RoundJurorsPage.textsDraft(c.admin.getId, open, _)) === Seq(None, None, None))
      }
    }

    "carry the receipt for the texts' key on the page after a save that succeeded, and none after a refused one" in {
      testDbApp { app =>
        val c = phaseContest()
        val open = roundIn(c, Phase.Open)
        val ready = roundIn(c, Phase.Ready)
        val key = RoundFormDraft.textsKey(c.admin.getId, c.id, open.getId)
        val saved = post(app, Some(c.admin), open, texts("Saved directions", "", ""))
        val back = doc(get(app, Some(c.admin), jurorsPath(open), flash = flash(saved).data.toSeq))
        val long = post(app, Some(c.admin), open, texts("x" * 2001, "", ""))
        val longDoc = doc(long)
        val notGivenOut = post(app, Some(c.admin), ready, texts("Early", "", ""))
        (flash(saved).get(RoundFormDraft.Saved) must beSome(key)) and
          (back.select("[data-round-draft-saved]").eachAttr("data-round-draft-saved").asScala.toSeq === Seq(key)) and
          // the layout loads the script for the receipt: the page not again
          (back.select("script[src*=round-form-draft.js]").size === 1) and
          (back.getElementById("round-texts-save").attr("data-round-draft-key") === key) and
          (status(long) === BAD_REQUEST) and (flash(long).get(RoundFormDraft.Saved) must beNone) and
          (longDoc.select("[data-round-draft-saved]").size === 0) and
          (longDoc.select("#round-texts-errors[data-round-draft-refused]").size === 1) and
          (longDoc.getElementById("round-texts-save").attr("data-round-draft-key") === key) and
          (status(notGivenOut) === SEE_OTHER) and (flash(notGivenOut).get(RoundFormDraft.Saved) must beNone)
      }
    }

    "give the texts' draft a key of each round's and each account's own, never the round form's of the same round" in {
      testDbApp { app =>
        val c = phaseContest()
        val open = roundIn(c, Phase.Open)
        val stopped = roundIn(c, Phase.Stopped)
        def key(u: User, r: Round) = page(app, u, r).getElementById("round-texts-save").attr("data-round-draft-key")
        // given out: File rules' Name and track, its own form with its own draft (task B5)
        val roundForm = doc(get(app, Some(c.admin), s"/admin/rounds/${open.getId}/rules"))
          .getElementById("round-rules-name-form").attr("data-round-draft-key")
        val keys = Seq(key(c.admin, open), key(c.admin, stopped), key(c.root, open), roundForm)
        (keys.forall(_.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) must beTrue) and
          (keys.distinct.size === 4) and
          (roundForm === RoundFormDraft.sectionKey(c.admin.getId, c.id, open.getId, RoundRulesPage.Name))
      }
    }

    "keep the texts' draft past a preview: no preview or confirm form carries the texts' fields" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val cand = candidate(c)
        val texts = Seq("directions", "coordinatorNote", "deadline")
        val forms = Seq(s"?add=${cand.getId}", s"?reassign=${c.jurors.head.getId}", "?perFile=1").flatMap { q =>
          page(app, c.admin, round, q).select("form").asScala.filterNot(_.id == "round-texts-save")
        }
        (forms.map(_.id).toSet must containAllOf(
          Seq("round-juror-add-choose", "round-juror-add-form", "round-juror-reassign-form",
            "round-quorum-choose", "round-quorum-form"))) and
          (forms.flatMap(f => texts.flatMap(t => f.select(s"[name=$t]").asScala)) must beEmpty)
      }
    }

    "come back here from Pause/Resume pressed on it, with its warning" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Stopped)
        // a paused juror resumed in a stopped round: done, with the warning that they can't vote until it starts
        services.distribution.RoundRebalanceService.setJurorActive(round.getId, c.jurors.head.getId, active = false)
        val form = liveForms(page(app, c.admin, round), "/round/setrounduser")
          .find(_.select("input[name=setActive]").attr("value") == "true").get
        val body = form.select("input[type=hidden]").asScala.map(i => i.attr("name") -> i.attr("value")).toSeq
          .filterNot(_._1 == "csrfToken")
        val result = route(app,
          signed(FakeRequest(POST, form.attr("action")).withFormUrlEncodedBody(body: _*),
            Some(c.admin), None).withCSRFToken)
          .get
        val back = doc(get(app, Some(c.admin), jurorsPath(round), flash = flash(result).data.toSeq))
        (body.contains("from" -> "jurors") must beTrue) and
          (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(jurorsPath(round))) and
          (text(back, "flash-warning") must contain("is stopped: they can't vote"))
      }
    }
  }

  // ── part 2: the jury's changes in place (docs/plans/2026-12-04-jurors-and-voting.md, task 5) ───────────────────

  private val Shares = "Each juror's share changed. Check the directions and the deadline below."

  /** A juror of the contest in none of its rounds: the one to add. */
  private def candidate(c: PhaseContest): User =
    TestData.createAccount(
      User(s"candidate.${c.id}@example.com", s"candidate.${c.id}@example.com", None, Set("jury"), Some("hash"),
        c.contest.id))

  private def page(app: Application, user: User, r: Round, query: String): Document = {
    val result = get(app, Some(user), jurorsPath(r) + query)
    status(result) aka (jurorsPath(r) + query) must_== OK
    doc(result)
  }

  /** A POST of the form `id` of the page as it is, its hidden fields as posted (the CSRF token the request's own). */
  private def confirm(app: Application, user: User, d: Document, id: String, extra: (String, String)*): Future[Result] = {
    val form = d.getElementById(id)
    val fields = form.select("input[type=hidden]").asScala.map(i => i.attr("name") -> i.attr("value")).toSeq
      .filterNot(_._1 == "csrfToken")
    route(app,
      signed(FakeRequest(POST, form.attr("action")).withFormUrlEncodedBody((fields ++ extra): _*), Some(user), None)
        .withCSRFToken)
      .get
  }

  private def postTo(app: Application, user: User, path: String, body: (String, String)*): Future[Result] =
    route(app, signed(FakeRequest(POST, path).withFormUrlEncodedBody(body: _*), Some(user), None).withCSRFToken).get

  private def votes(r: Round, u: User): Long =
    DB.readOnly(implicit s =>
      sql"SELECT COUNT(*) FROM vote WHERE round_id = ${r.getId} AND jury_id = ${u.getId}"
        .map(_.long(1)).single().getOrElse(0L))

  private def rebalanceJobs(): Long =
    DB.readOnly(implicit s =>
      sql"SELECT COUNT(*) FROM job WHERE kind = ${services.distribution.RoundRebalanceHandler.Kind}"
        .map(_.long(1)).single().getOrElse(0L))

  private def jury(r: Round): String = services.distribution.RoundRebalanceService.signature(
    services.distribution.RoundRebalanceService.juryOf(roundDao.findById(r.getId).get).jurors)

  /** A redirect's location as a request's path: without its fragment, which a browser keeps to itself. */
  private def path(location: Option[String]): String = location.getOrElse("").takeWhile(_ != '#')

  private def perFileOne(r: Round): Boolean =
    DB.autoCommit(implicit s => sql"UPDATE round SET distribution = 1 WHERE id = ${r.getId}".update()) == 1

  private def en(app: Application): play.api.i18n.Messages =
    play.api.i18n.MessagesImpl(play.api.i18n.Lang("en"), app.injector.instanceOf[play.api.i18n.MessagesApi])

  "Jurors and voting's changes" should {

    "offer the add, the reassign and the jurors per file exactly where RoundActions offers them, the reason in place where it refuses" in {
      testDbApp { app =>
        val c = phaseContest()
        val messages = en(app)
        // a juror of the contest outside its rounds, whom the add's select offers
        candidate(c)
        val seen = for (phase <- (Phase.givenOut ++ Phase.held).toSeq.sortBy(_.id)) yield {
          val round = roundIn(c, phase)
          val actions =
            flow.RoundActions.of(phase, flow.Viewer.Admin, RoundActionFacts.read(sessionOf(c.admin, c.id), round))
          val d = page(app, c.admin, round)
          def check(action: String, offered: Boolean, locked: String) = actions(action) match {
            case flow.Availability.Offered      => Option.when(!offered)(s"$action offered, not shown")
            case flow.Availability.Refused(key) =>
              Option.when(offered || !Option(d.getElementById(locked)).exists(_.text.contains(messages(key,
                views.RoundLabel.of(round)(messages)))))(
                s"$action refused ($key), its reason not in place")
            case flow.Availability.Hidden =>
              Option.when(offered || d.getElementById(locked) != null)(s"$action hidden, shown")
          }
          phase.id -> Seq(
            check("round-juror-add-form", d.select("form#round-juror-add-choose #round-juror-add-select").size == 1,
              "round-juror-add-locked"),
            check("round-quorum-form", d.select("form#round-quorum-choose #round-quorum-to").size == 1,
              "round-quorum-locked"),
            // beside a juror with unrated files; a refusal is said with the choice only (below)
            actions("round-juror-reassign-form") match {
              case flow.Availability.Offered =>
                Option.when(d.select("a.round-juror-reassign").isEmpty)("no reassign link")
              case _ => Option.when(!d.select("a.round-juror-reassign").isEmpty)("a reassign link")
            },
            // a preview's confirm only with a choice
            Option.when(d.select("#round-juror-add-form, #round-juror-reassign-form, #round-quorum-form").size > 0)(
              "a confirm")
          ).flatten
        }
        seen.filter(_._2.nonEmpty) must beEmpty
      }
    }

    "open the add's preview in place, and land the confirm back on the page with the sentence" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val cand = candidate(c)
        val d = page(app, c.admin, round, s"?add=${cand.getId}")
        val section = d.getElementById("round-jurors-jurors")
        val result = confirm(app, c.admin, d, "round-juror-add-form")
        val back = doc(get(app, Some(c.admin), jurorsPath(round), flash = flash(result).data.toSeq))
        (section.select("#round-jurors-add #round-juror-add-figures").size === 1) and
          (d.select("#round-juror-add-select option[selected]").attr("value") === cand.getId.toString) and
          (d.getElementById("round-juror-add-form").attr("action") === s"/admin/rounds/${round.getId}/add-juror") and
          (d.select("#round-juror-add-form input[name=from], #round-juror-add-choose input[name=from]").size === 0) and
          (d.getElementById("round-juror-add-form").attr("data-preview-form") === "round-juror-add-choose") and
          (d.select("script[src*=preview-confirm.js]").size === 1) and
          (d.getElementById("round-juror-add-cancel").attr("href") === jurorsPath(round) + "#round-jurors-add") and
          (status(result) === SEE_OTHER) and
          (redirectLocation(result) must beSome(jurorsPath(round) + "#round-jurors-add")) and
          (flash(result).get("success") must beSome(contain("added to round") and endWith(Shares))) and
          (votes(round, cand) === 8L) and
          (text(back, "flash-success") must endWith(Shares))
      }
    }

    "resume a paused juror with a fair share in place, saying the shares changed only if they did" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val paused = c.jurors.last
        services.distribution.RoundRebalanceService.setJurorActive(round.getId, paused.getId, active = false)
        val stat = page(app, c.admin, round)
        val link = stat.select(s"#round-jurors-jurors a.round-juror-share").attr("href")
        val d = page(app, c.admin, round, s"?add=${paused.getId}")
        val result = confirm(app, c.admin, d, "round-juror-add-form")
        (link === jurorsPath(round) + s"?add=${paused.getId}#round-jurors-add") and
          (d.select(s"#round-juror-add-subject[data-juror=${paused.getId}]").size === 1) and
          (d.select("#round-juror-add-form input[name=restart][value=true]").size === 1) and
          (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(
            jurorsPath(round) + "#round-jurors-add")) and
          // every file to every juror: the paused juror has them all, nothing is given
          (flash(result).get("success") must beSome(not(contain(Shares)))) and
          (services.distribution.RoundRebalanceHandler.jurorState(round.getId, paused.getId)(AutoSession) must beSome(
            true))
      }
    }

    "open a juror's reassign in place, land its confirm on the page with the sentence; 404 for one who is not a juror of the round" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val from = c.jurors.head
        val link =
          page(app, c.admin, round).select(s"#round-jurors-jurors a.round-juror-reassign").asScala.map(_.attr("href"))
        val d = page(app, c.admin, round, s"?reassign=${from.getId}")
        val result = confirm(app, c.admin, d, "round-juror-reassign-form")
        val strangers = Seq(candidate(c).getId, c.organizer.getId, 99999L)
          .map(id => status(get(app, Some(c.admin), jurorsPath(round) + s"?reassign=$id")))
        (link must contain(jurorsPath(round) + s"?reassign=${from.getId}#round-jurors-reassign")) and
          (d.select("#round-jurors-jurors #round-jurors-reassign #round-juror-reassign-figures").size === 1) and
          (d.getElementById("round-juror-reassign-cancel").attr("href") === jurorsPath(
            round) + "#round-jurors-jurors") and
          (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(
            jurorsPath(round) + "#round-jurors-jurors")) and
          (flash(result).get("success") must beSome(endWith(Shares))) and
          (services.distribution.RoundRebalanceHandler.jurorState(round.getId, from.getId)(AutoSession) must beSome(
            false)) and
          (strangers === Seq(NOT_FOUND, NOT_FOUND, NOT_FOUND))
      }
    }

    "open the jurors per file's preview in place, and land its confirm on the page with the sentence" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val plain = page(app, c.admin, round)
        val d = page(app, c.admin, round, "?perFile=1")
        val result = confirm(app, c.admin, d, "round-quorum-form")
        (plain.select("#round-jurors-per-file form#round-quorum-choose[method=get]").size === 1) and
          (plain.select("#round-quorum-figures, #round-quorum-form").size === 0) and
          (d.select("#round-jurors-per-file #round-quorum-figures").size === 1) and
          (d.select("#round-quorum-to option[selected]").attr("value") === "1") and
          (d.getElementById("round-quorum-form").attr("action") === s"/admin/rounds/${round.getId}/quorum") and
          (d.getElementById("round-quorum-cancel").attr("href") === jurorsPath(round) + "#round-jurors-per-file") and
          (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(
            jurorsPath(round) + "#round-jurors-per-file")) and
          (flash(result).get("success") must beSome(endWith(Shares))) and
          (roundDao.findById(round.getId).get.distribution === 1)
      }
    }

    "show an admin who judges the open round the preview of the jurors per file and take the POST, as for any admin (the maintainer, 2026-12-10; was the reason and a 404)" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val d = page(app, c.adminJuror, round, "?perFile=1")
        val reassign = page(app, c.adminJuror, round, s"?reassign=${c.jurors.head.getId}")
        val posted = confirm(app, c.adminJuror, d, "round-quorum-form")
        (d.select("#round-quorum-figures, #round-quorum-form").size === 2) and
          (d.getElementById("round-quorum-locked") must beNull) and
          // the add and the reassign stay theirs
          (d.select("#round-juror-add-choose").size === 1) and
          (reassign.select("#round-jurors-reassign #round-juror-reassign-form").size === 1) and
          (reassign.select("#round-juror-reassign-locked").size === 0) and
          (status(posted) === SEE_OTHER) and (roundDao.findById(
            round.getId).get.distribution === 1) and (rebalanceJobs() === 1L)
      }
    }

    "choose the round's own jurors per file, marked as now, until another is previewed; offer the numbers up to the jurors who can take files, saying so under the select where they are fewer than the round's; refuse the change before any number where none can" in {
      testDbApp { app =>
        val c = phaseContest()
        val messages = en(app)
        val api = app.injector.instanceOf[play.api.i18n.MessagesApi]
        def in(lang: String) = play.api.i18n.MessagesImpl(play.api.i18n.Lang(lang), api)
        def update(q: SQL[Nothing, NoExtractor]): Unit = DB.autoCommit(implicit s => q.update(): Unit)
        // the fixture's open round as it is: its admin who judges it is a juror of the round in the contest's jury by no
        // membership (it takes no files), none paused
        val judged = page(app, c.admin, roundIn(c, Phase.Open))
        // the round's two jurors only (the admin who judges it left out), 2 per file
        val round = roundIn(c, Phase.Open)
        update(sql"DELETE FROM round_user WHERE round_id = ${round.getId} AND user_id = ${c.adminJuror.getId}")
        update(sql"UPDATE round SET distribution = 2 WHERE id = ${round.getId}")
        def pause(juror: User): Unit =
          update(sql"UPDATE round_user SET active = FALSE WHERE round_id = ${round.getId} AND user_id = ${juror.getId}")
        def leaveJury(juror: User): Unit =
          update(sql"UPDATE user_contest SET role = 'no' WHERE user_id = ${juror.getId} AND contest_id = ${c.id}")
        def at(query: String = "", lang: String = "en"): Document = {
          val result = route(app,
            signed(FakeRequest(GET, jurorsPath(round) + query).withHeaders("Accept-Language" -> lang),
              Some(c.admin), None).withCSRFToken)
            .get
          status(result) aka (jurorsPath(round) + query) must_== OK
          doc(result)
        }
        def options(d: Document) = d.select("#round-quorum-to option").asScala.map(o => o.attr("value") -> o.text).toSeq
        def selected(d: Document) = d.select("#round-quorum-to option[selected]").asScala.map(_.attr("value")).toSeq
        def note(d: Document) = Option(d.getElementById("round-quorum-capped")).map(_.text)
        def describedBy(d: Document) = d.select("#round-quorum-to").attr("aria-describedby")
        def locked(d: Document) = (d.select("#round-quorum-choose, #round-quorum-to, #round-quorum-figures").size,
          Option(d.getElementById("round-quorum-locked")).map(_.text))
        def refused(key: String) = (0, Some(messages(key, views.RoundLabel.of(round)(messages))))
        def capped(lang: String, eligible: Int, jurors: Int, then: String) =
          Some(in(lang)("round.quorum.capped", eligible, jurors) + " " + in(lang)(then))

        val normal = at()
        val previewed = at("?perFile=1")
        // "Change…" with the number unchanged: the preview says the round has it already, and has no confirm
        val unchanged = at("?perFile=2")
        val negative = at("?perFile=-1")
        // 3 per file, one of the two jurors paused: 1 can take files; 2 is no longer offered, the round's 3 is, as now
        update(sql"UPDATE round SET distribution = 3 WHERE id = ${round.getId}")
        pause(c.jurors.head)
        val cappedPage = at()
        val tooMany = at("?perFile=5")
        val langs = Seq("fr", "ru", "uk").map(lang => lang -> note(at(lang = lang)))
        // the paused juror left the contest's jury: resuming them would not help
        leaveJury(c.jurors.head)
        val leftJury = at()
        // the other paused too: nobody can take files; resuming the one still in the jury would help, then nobody's
        pause(c.jurors(1))
        val none = Seq(at(), at("?perFile=1"))
        leaveJury(c.jurors(1))
        val noneToResume = at()

        (selected(normal) === Seq("2")) and
          (options(normal) === Seq("0" -> "All jurors", "1" -> "1", "2" -> "2 (now)")) and
          (note(normal) must beNone) and (describedBy(normal) === "") and
          (normal.select("#round-quorum-choose button[type=submit]").text === "Change…") and
          (selected(previewed) === Seq("1")) and (previewed.select("#round-quorum-figures").size === 1) and
          (selected(unchanged) === Seq("2")) and
          (unchanged.select("#round-quorum-refused").text must endWith("already gives each file to 2 jurors.")) and
          (unchanged.select("#round-quorum-form, #round-quorum-figures").size === 0) and
          (selected(negative) === Seq("2")) and
          (selected(cappedPage) === Seq("3")) and
          (options(cappedPage) === Seq("0" -> "All jurors", "1" -> "1", "3" -> "3 (now)")) and
          (note(cappedPage) === capped("en", 1, 2, "round.quorum.capped.paused")) and
          (note(cappedPage) must beSome(startWith("Only 1 of the 2 jurors of the round can take files now"))) and
          (describedBy(cappedPage) === "round-quorum-capped") and
          // a number asked for above the limit: chosen, listed, and refused in words that name resuming
          (selected(tooMany) === Seq("5")) and (options(tooMany).map(_._1) === Seq("0", "1", "3", "5")) and
          (tooMany.select("#round-quorum-refused").text === views.RoundLabel.message(
            services.jobs.JobError(services.distribution.RoundQuorum.TooManyPausedKey,
              Seq(round.number.toString, "5", "1")),
            Seq(round))(messages)) and
          (tooMany.select("#round-quorum-refused").text must contain(
            "too few for 5 per file. First resume a paused juror")) and
          (langs === Seq("fr", "ru", "uk").map(lang => lang -> capped(lang, 1, 2, "round.quorum.capped.paused"))) and
          (note(leftJury) === capped("en", 1, 2, "round.quorum.capped.add")) and
          (none.map(locked) === Seq.fill(2)(refused(services.distribution.RoundQuorum.NoneActivePausedKey))) and
          (none.head.getElementById("round-quorum-locked").text must startWith("None of the jurors of round")) and
          (locked(noneToResume) === refused(services.distribution.RoundQuorum.NoneActiveAddKey)) and
          // 2 of its 3 jurors take files, none paused: adding a juror is what raises the number
          (selected(judged) === Seq("0")) and (options(judged).head === ("0" -> "All jurors (now)")) and
          (note(judged) === capped("en", 2, 3, "round.quorum.capped.add"))
      }
    }

    "show the section again with its reason on a confirm out of date, a busy round, a change half applied, a refusal or a form error, changing nothing" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val cand = candidate(c)
        val add = s"/admin/rounds/${round.getId}/add-juror"
        val reassign = s"/admin/rounds/${round.getId}/reassign-juror"
        val quorum = s"/admin/rounds/${round.getId}/quorum"
        val juryNow = jury(round)
        def section(r: Future[Result], id: String) = Option(doc(r).getElementById(id)).map(_.text).getOrElse("")
        // the jury changed between the preview and the confirm
        val staleAdd = postTo(app, c.admin, add, "juror" -> cand.getId.toString, "jury" -> "1|")
        val staleReassign = postTo(app, c.admin, reassign, "juror" -> c.jurors.head.getId.toString, "jury" -> "1|",
          "receiver[]" -> c.jurors.last.getId.toString)
        val staleQuorum =
          postTo(app, c.admin, quorum, "from" -> "0", "to" -> "1", "jury" -> juryNow, "outcome" -> "9:9:9:9:9")
        // the service's refusal: an active juror of the round
        val refused = postTo(app, c.admin, add, "juror" -> c.jurors.head.getId.toString, "jury" -> juryNow)
        // form errors
        val badAdd = postTo(app, c.admin, add, "juror" -> cand.getId.toString)
        val badReassign = postTo(app, c.admin, reassign, "juror" -> c.jurors.head.getId.toString)
        val badQuorum = postTo(app, c.admin, quorum, "to" -> "1")
        val codes = Seq(staleAdd, staleReassign, staleQuorum, refused, badAdd, badReassign, badQuorum).map(status(_))
        val before = rebalanceJobs()
        // the reason taken into view: the notice focused on load; an ordinary GET of the page focuses nothing
        def focused(r: Future[Result]) = doc(r).select("[autofocus]").asScala.map(e => e.id -> e.attr("tabindex")).toSeq
        val plain = page(app, c.admin, round, s"?add=${cand.getId}")
        (codes === Seq(CONFLICT, CONFLICT, CONFLICT, CONFLICT, BAD_REQUEST, BAD_REQUEST, BAD_REQUEST)) and
          (section(staleAdd, "round-jurors-add") must contain("changed meanwhile")) and
          // the preview computed again, for the juror posted
          (doc(staleAdd).select("#round-jurors-add #round-juror-add-figures, #round-juror-add-form").size === 2) and
          (section(staleReassign, "round-jurors-reassign") must contain("changed meanwhile")) and
          (doc(staleReassign).select("#round-juror-reassign-form").size === 1) and
          (section(staleQuorum, "round-jurors-per-file") must contain("changed since the page was shown")) and
          (doc(staleQuorum).select("#round-quorum-form input[name=from]").attr("value") === "0") and
          (section(refused, "round-juror-add-notice") must contain("is already an active juror")) and
          (doc(badAdd).select("#round-juror-add-notice").size === 1) and
          (doc(badReassign).select("#round-juror-reassign-notice").size === 1) and
          (section(badQuorum, "round-quorum-notice") must contain("Choose the number")) and
          (focused(staleAdd) === Seq("round-juror-add-notice" -> "-1")) and
          (focused(staleReassign) === Seq("round-juror-reassign-notice" -> "-1")) and
          (focused(staleQuorum) === Seq("round-quorum-notice" -> "-1")) and
          (plain.select("[autofocus]").size === 0) and
          // the add's choose form is named by its own words, not the section's heading and its help link
          (plain.getElementById(
            plain.getElementById("round-juror-add-choose").attr("aria-labelledby")).text === "Add a juror") and
          (before === 0L) and (votes(round, cand) === 0L) and (jury(round) === juryNow) and
          (roundDao.findById(round.getId).get.distribution === 0) and
          // never switching the session's contest, by any of the three
          (Seq(staleAdd, staleReassign, staleQuorum).map(session(_).get(Secured.CurrentContestId)) === Seq(None, None,
            None))
      }
    }

    "name a named round in a service's refusal as its heading does, Round “Name”, not by its number [review I2]" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        DB.autoCommit { implicit s => sql"UPDATE round SET name = 'Finale' WHERE id = ${round.getId}".update() }
        // the service's refusal: an active juror of the round (RoundRebalanceService, job.error.rebalance.already.juror)
        val refused =
          postTo(app, c.admin, s"/admin/rounds/${round.getId}/add-juror", "juror" -> c.jurors.head.getId.toString,
            "jury" -> jury(round))
        val notice = Option(doc(refused).getElementById("round-juror-add-notice")).map(_.text).getOrElse("")
        (status(refused) === CONFLICT) and (notice must contain("is already an active juror of round “Finale”")) and
          (notice must not(contain(s"round ${round.number}")))
      }
    }

    "show an admin who judges the open round, on a refused confirm, the jurors' table without the others' votes" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val cand = candidate(c)
        DB.autoCommit { implicit s =>
          sql"UPDATE vote SET rate = 1 WHERE round_id = ${round.getId} AND jury_id = ${c.jurors.head.getId} ORDER BY page_id LIMIT 1".update()
        }
        // the add is theirs; the jury changed since the preview: the page again with the add's reason
        val refused =
          postTo(app, c.adminJuror, s"/admin/rounds/${round.getId}/add-juror", "juror" -> cand.getId.toString,
            "jury" -> "1|")
        val d = doc(refused)
        val rows = d.select("#round-jurors-jurors table.wlx-stat-table tbody tr").size
        (status(refused) === CONFLICT) and (d.select("#round-jurors-add #round-juror-add-notice").size === 1) and
          (rows === 2) and
          (d.select("#round-jurors-jurors td.juror-selected").eachText().asScala.toSeq === Seq.fill(rows)("—")) and
          (d.select(s"#round-jurors-jurors table a[href*=/user/${c.jurors.head.getId}/]").size === 0) and
          (d.select("#round-quorum-figures").size === 0) and
          (session(refused).get(Secured.CurrentContestId) must beNone) and (votes(round, cand) === 0L)
      }
    }

    "show a change's success message in the section its redirect lands on, not at the top; one with no section at the top" in {
      testDbApp { app =>
        val c = phaseContest()
        val (forAdd, forReassign, forQuorum, forTexts) =
          (roundIn(c, Phase.Open), roundIn(c, Phase.Open), roundIn(c, Phase.Open), roundIn(c, Phase.Open))
        val cand = candidate(c)
        val added = confirm(app, c.admin, page(app, c.admin, forAdd, s"?add=${cand.getId}"), "round-juror-add-form")
        val reassigned = confirm(app, c.admin, page(app, c.admin, forReassign, s"?reassign=${c.jurors.head.getId}"),
          "round-juror-reassign-form")
        val changed = confirm(app, c.admin, page(app, c.admin, forQuorum, "?perFile=1"), "round-quorum-form")
        val saved = post(app, Some(c.admin), forTexts, texts("Typed directions.", "", "2026-12-15"))
        def landed(r: Future[Result], round: Round) =
          doc(get(app, Some(c.admin), jurorsPath(round), flash = flash(r).data.toSeq))
        val seen = Seq((added, forAdd, "round-jurors-add"), (reassigned, forReassign, "round-jurors-jurors"),
          (changed, forQuorum, "round-jurors-per-file"), (saved, forTexts, "round-jurors-texts")).map {
          case (r, round, section) =>
            val d = landed(r, round)
            (section, redirectLocation(r).exists(_.endsWith("#" + section)),
              d.select(s"#$section #flash-success[role=status]").size,
              d.select("#flash-success").size)
        }
        // a success the flash places at no section (Pause/Resume's, an add to a round in review): at the top, as before
        val plain = doc(get(app, Some(c.admin), jurorsPath(forAdd), flash = Seq("success" -> "Done.")))
        val unknown = doc(get(app, Some(c.admin), jurorsPath(forAdd),
          flash = Seq("success" -> "Done.", RoundJurorsPage.SuccessAt -> "elsewhere")))
        (seen === Seq(("round-jurors-add", true, 1, 1), ("round-jurors-jurors", true, 1, 1),
          ("round-jurors-per-file", true, 1, 1),
          ("round-jurors-texts", true, 1, 1))) and
          Seq(plain, unknown).map(d =>
            (d.select("#round-jurors > #flash-success").text === "Done.") and
              (d.select("#flash-success").size === 1)).reduce(_ and _)
      }
    }

    "show a busy round's and a half-applied change's reason at the section on a confirm of each change, changing nothing" in {
      testDbApp { app =>
        val c = phaseContest()
        val busy = roundIn(c, Phase.Open)
        val half = roundIn(c, Phase.Stopped)
        val cand = candidate(c)
        job(c, busy, services.distribution.RoundRebalanceHandler.Kind, None, "add" -> c.jurors.head.getId)
        job(c, half, services.distribution.RoundMembershipHandler.Kind, Some("failed"), "roundId" -> half.getId)
        DB.autoCommit(implicit s =>
          sql"""UPDATE job SET state = '{"phase": "remove", "committed": true}' WHERE kind = ${services.distribution.RoundMembershipHandler.Kind}""".update())
        val jobs = rebalanceJobs()
        val results = Seq(busy, half).map { r =>
          val added =
            postTo(app, c.admin, s"/admin/rounds/${r.getId}/add-juror", "juror" -> cand.getId.toString, "jury" -> jury(r))
          val changed =
            postTo(app, c.admin, s"/admin/rounds/${r.getId}/quorum", "from" -> "0", "to" -> "1", "jury" -> jury(r),
              "outcome" -> "x")
          val reassigned = postTo(app, c.admin, s"/admin/rounds/${r.getId}/reassign-juror",
            "juror" -> c.jurors.head.getId.toString,
            "jury" -> jury(r), "receiver[]" -> c.jurors.last.getId.toString)
          (status(added), status(changed), doc(added), doc(changed), status(reassigned), doc(reassigned))
        }
        val Seq((busyAdd, busyQuorum, busyAddDoc, busyQuorumDoc, busyReassign, busyReassignDoc),
          (halfAdd, halfQuorum, halfAddDoc, _, halfReassign, halfReassignDoc)) = results
        def unchanged(r: Round) =
          (services.distribution.RoundRebalanceHandler.jurorState(r.getId, c.jurors.head.getId)(AutoSession) must beSome(
            true)) and
            (votes(r, c.jurors.head) === 8L)
        (Seq(busyAdd, busyQuorum, halfAdd, halfQuorum, busyReassign, halfReassign) === Seq.fill(6)(CONFLICT)) and
          (busyReassignDoc.select("#round-jurors-reassign #round-juror-reassign-notice").text must contain(
            "has a job running")) and
          (busyReassignDoc.select("#round-juror-reassign-form").size === 0) and
          (halfReassignDoc.select("#round-jurors-reassign #round-juror-reassign-notice").text must contain(
            "half applied")) and
          (halfReassignDoc.select("#round-juror-reassign-form").size === 0) and
          unchanged(busy) and unchanged(half) and
          (busyAddDoc.select("#round-jurors-add #round-juror-add-notice").text must contain("has a job running")) and
          // the busy reason said once in each section: the notice, not also the locked reason (part 2's fix wave)
          (busyAddDoc.select("#round-juror-add-locked").size === 0) and
          (busyReassignDoc.select("#round-juror-reassign-locked").size === 0) and
          (busyQuorumDoc.select("#round-quorum-locked").size === 0) and
          (busyQuorumDoc.select("#round-jurors-per-file").text.split("has a job running", -1).length - 1 === 1) and
          (busyAddDoc.select("#round-juror-add-form").size === 0) and
          (busyQuorumDoc.select("#round-jurors-per-file #round-quorum-notice").text must contain(
            "has a job running")) and
          (halfAddDoc.select("#round-jurors-add #round-juror-add-notice").text must contain("half applied")) and
          (halfAddDoc.select("#round-juror-add-form").size === 0) and
          (rebalanceJobs() === jobs) and (votes(busy, cand) === 0L) and (votes(half, cand) === 0L) and
          (Seq(busy, half).map(r => roundDao.findById(r.getId).get.distribution) === Seq(0, 0))
      }
    }

    "remind, after each change queued and not yet done, that each juror's share may change, and where the job shows" in {
      // jobs in the background with no worker free for them: a confirmed change stays queued (an app of its own,
      // whose tables are not truncated for it)
      testDbApp { app =>
        SharedTestDb.truncateAll()
        val c = phaseContest()
        val (forAdd, forReassign, forQuorum) = (roundIn(c, Phase.Open), roundIn(c, Phase.Open), roundIn(c, Phase.Open))
        val cand = candidate(c)
        val added = postTo(app, c.admin, s"/admin/rounds/${forAdd.getId}/add-juror", "juror" -> cand.getId.toString,
          "jury" -> jury(forAdd))
        val reassigned = postTo(app, c.admin, s"/admin/rounds/${forReassign.getId}/reassign-juror",
          "juror" -> c.jurors.head.getId.toString, "jury" -> jury(forReassign),
          "receiver[]" -> c.jurors.last.getId.toString)
        val changed = postTo(app, c.admin, s"/admin/rounds/${forQuorum.getId}/quorum", "from" -> "0", "to" -> "1",
          "jury" -> jury(forQuorum),
          "outcome" -> services.distribution.RoundQuorum.preview(forQuorum, Some(1)).plan.get.outcome)
        // a queued change may give nothing, or be refused when it runs: "may" (part 2's fix wave); the page shows a job
        // that runs by the hold line above the jurors, not a job column
        val will = "Each juror's share may change. Check the directions and the deadline below."
        val flashes = Seq(added, reassigned, changed).map(r => (status(r), flash(r).get("success")))
        (flashes.map(_._1) === Seq(SEE_OTHER, SEE_OTHER, SEE_OTHER)) and
          (flashes.map(_._2) must contain(beSome(contain("queued") and contain("a line above the jurors") and
            not(contain("job column")) and endWith(will)))
            .forall) and
          (flashes.flatMap(_._2) must contain(not(contain(Shares))).forall) and
          (votes(forAdd, cand) === 0L)
      }(Map("jobs.mode" -> "background", "jobs.defaultConcurrency" -> "0"))
    }

    "send the old addresses to the page with the choice and the section's anchor, dropping the origin" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val (j1, j2) = (c.jurors.head.getId, c.jurors.last.getId)
        val cand = candidate(c)
        def to(path: String, user: User = c.admin) = {
          val result = get(app, Some(user), s"/admin/rounds/$r/$path")
          (status(result), redirectLocation(result))
        }
        val jp = jurorsPath(round)
        (to("add-juror") === ((SEE_OTHER, Some(s"$jp#round-jurors-add")))) and
          (to(s"add-juror?juror=${cand.getId}&picked=1&donor=$j1&donor=$j2&from=stat&status=active") ===
            ((SEE_OTHER,
              Some(s"$jp?add=${cand.getId}&picked=1&donor=$j1&donor=$j2&status=active#round-jurors-add")))) and
          (to("reassign-juror") === ((SEE_OTHER, Some(s"$jp#round-jurors-jurors")))) and
          (to(s"reassign-juror?juror=$j1&picked=1&receiver=$j2&from=form") ===
            ((SEE_OTHER, Some(s"$jp?reassign=$j1&picked=1&receiver=$j2#round-jurors-reassign")))) and
          (to("quorum") === ((SEE_OTHER, Some(s"$jp#round-jurors-per-file")))) and
          (to("quorum?to=1&from=info") === ((SEE_OTHER, Some(s"$jp?perFile=1#round-jurors-per-file")))) and
          // the choice kept: the page shows it (a round of one juror per file, whose reassign has receivers to tick)
          (perFileOne(round) must beTrue) and (page(app, c.admin, round, s"?reassign=$j1&picked=1&receiver=$j2")
            .select(s"#round-juror-reassign-receivers input[value=$j2][checked]").size === 1) and
          // a juror not in the round: the page's 404
          (status(get(app, Some(c.admin), path(to(s"reassign-juror?juror=${cand.getId}")._2))) === NOT_FOUND)
      }
    }

    "refuse the old addresses as before: another contest's admin, a juror, signed out; an organizer's jurors per file at the page (403)" in {
      testDbApp { app =>
        val c = phaseContest()
        val (otherAdmin, inactive) = outsiders()
        UserContestJdbc.createMembership(inactive.getId, c.id, User.NO_ROLE)
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val paths = Seq("add-juror", s"reassign-juror?juror=${c.jurors.head.getId}", "quorum?to=1").map(p =>
          s"/admin/rounds/$r/$p")
        val refused = for (u <- Seq(otherAdmin, c.jurors.head, inactive); p <- paths) yield status(get(app, Some(u), p))
        val organizer = get(app, Some(c.organizer), paths(2))
        val signedOut = paths.map(p => get(app, None, p))
        (refused.distinct === Seq(FORBIDDEN)) and
          (status(organizer) === SEE_OTHER) and
          (status(get(app, Some(c.organizer), path(redirectLocation(organizer)))) === FORBIDDEN) and
          (status(get(app, Some(c.organizer), paths.head)) === FORBIDDEN) and
          (signedOut.map(s => redirectLocation(s).exists(_.startsWith("/auth"))) === Seq(true, true, true))
      }
    }
  }

  private def ratingPath(r: Round) = s"/admin/rounds/${r.getId}/jurors/rating"

  /** A POST of the Rating section's fields `body`. */
  private def postRating(app: Application, user: Option[User], r: Round, body: Seq[(String, String)],
      current: Option[Long] = None): Future[Result] =
    route(app,
      signed(FakeRequest(POST, ratingPath(r)).withFormUrlEncodedBody(body: _*), user, current).withCSRFToken).get

  private def rated(r: Round, rates: Int = 5): Round = {
    DB.localTx(implicit s => Round.updateRates(r.getId, Round.ratesById(rates)))
    roundDao.findById(r.getId).get
  }

  private def ratingEntries(c: PhaseContest, r: Round): Seq[ContestChange] =
    entries(c, r).filter(e => (e.detail \ "path").asOpt[String].contains(RoundChanges.Path.Rating))

  "Jurors and voting's Rating" should {

    "show its form and Save exactly where RoundActions offers what it saves, the vote type open where it offers the rating, for admins and root in each phase" in {
      testDbApp { app =>
        val c = phaseContest()
        val seen = for {
          phase <- (Phase.givenOut ++ Phase.held).toSeq.sortBy(_.id)
          ratedRound <- Seq(false, true)
          round = { val r = roundIn(c, phase); if (ratedRound) rated(r) else r }
          viewer <- Seq(c.admin, c.root, c.adminJuror)
        } yield {
          val session = sessionOf(viewer, c.id)
          val stored = roundDao.findById(round.getId).get
          val actions = flow.RoundActions.of(RoundPhases.read(stored), RoundViewers.of(session, stored).get,
            RoundActionFacts.read(session, stored))
          val rating = actions("round-rating-save") == flow.Availability.Offered
          val save = rating || (ratedRound && actions("round-form-save") == flow.Availability.Offered)
          val d = page(app, viewer, round)
          val form = liveForms(d, ratingPath(round)).nonEmpty
          val typeOpen = d.select("#round-rating-save select#voteType:not([disabled])").size == 1
          val score = d.select("#round-rating-save select#averageRule").size == 1
          (phase.id, ratedRound, viewer.email, form, typeOpen, score) -> ((phase.id, ratedRound, viewer.email, save,
            rating, save && ratedRound))
        }
        (seen.map(_._1) === seen.map(_._2)) and
          // not by seeing nothing: offered somewhere, and the Save without the vote type somewhere
          (seen.exists(s => s._1._4 && s._1._5) must beTrue) and (seen.exists(s => s._1._4 && !s._1._5) must beTrue)
      }
    }

    "save a new vote type of an open round with rows of rate 0 only: at the section with the message and the reload sentence, still open, in the change log" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val d = page(app, c.admin, round)
        val result = confirm(app, c.admin, d, "round-rating-save", "voteType" -> "rated", "maxRate" -> "7")
        val code = status(result)
        val back = doc(get(app, Some(c.admin), jurorsPath(round), flash = flash(result).data.toSeq))
        val after = roundDao.findById(round.getId).get
        val entry = ratingEntries(c, round)
        (d.getElementById("round-rating-save").attr("aria-labelledby") === "round-jurors-rating-title") and
          (code === SEE_OTHER) and (redirectLocation(result) must beSome(
            s"${jurorsPath(round)}#round-jurors-rating")) and
          (after.rates.id === 7) and (after.active must beTrue) and (RoundPhases.read(after) === Phase.Open) and
          (entry.map(_.actorId) === Seq(c.admin.getId)) and
          ((entry.head.detail \ "changed" \ "rates" \ "to").as[String] === Round.ratesById(7).name) and
          (back.select("#round-jurors-rating #flash-success").text must endWith(
            "is saved. Jurors who haven't voted in the round yet will see a notice of the change on its gallery, and a page " +
              "left open will ask them to reload it when they vote.")) and
          (back.select("#flash-success").size === 1) and
          (back.select("#round-rating-save select#voteType option[selected]").attr("value") === "rated")
      }
    }

    "save only the file score of a rated round with a cast vote, without the reload sentence" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = rated(roundIn(c, Phase.Open))
        val row = VoteJdbc.byRound(round.getId).head
        VoteJdbc.rate(row.pageId, row.juryId, round.getId, 3)
        val d = page(app, c.admin, round)
        val other = org.intracer.wmua.AverageRule.all.find(_ != round.averageRule).get
        // the read-only box posts its value, as a browser sends it
        val result = confirm(app, c.admin, d, "round-rating-save", "maxRate" -> "5", "averageRule" -> other.param)
        (d.select("#round-rating-save select#voteType[disabled]").size === 1) and
          (d.select("#voteType_help").text must contain("can’t change once a vote is cast")) and
          (status(result) === SEE_OTHER) and (flash(result).get("success") must beSome(endWith("is saved."))) and
          (roundDao.findById(round.getId).get.averageRule === other) and
          (roundDao.findById(round.getId).get.rates.id === 5)
      }
    }

    "refuse a new rating once a vote is cast between the page and the save: the page again with the reason in focus, nothing changed" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val d = page(app, c.admin, round)
        val row = VoteJdbc.byRound(round.getId).head
        VoteJdbc.rate(row.pageId, row.juryId, round.getId, 1)
        val result = confirm(app, c.admin, d, "round-rating-save", "voteType" -> "rated", "maxRate" -> "5")
        val refused = doc(result)
        (status(result) === CONFLICT) and
          (refused.select("#round-jurors-rating #round-rating-notice[autofocus][tabindex=-1]").text ===
            "The vote type and the highest rate can’t change once a vote is cast in the round. To use another rating, set up a new round. Nothing was saved.") and
          (roundDao.findById(round.getId).get.rates.id === Round.binaryRound.id) and
          (ratingEntries(c, round) must beEmpty)
      }
    }

    // the section's form names the rating it showed (RoundService.ratingSignature: the vote type and highest rate, the
    // file score rule, the worst mark, the criteria), compared under the round's lock: a stale section reverts nothing
    val ratingChangedText =
      "Nothing was saved: the rating or another setting of this section was changed since the page was " +
        "opened. The section shows the settings as they are now: check them and save again."

    "refuse a stale section after another admin changed the highest rate: the section again with the stored values and the reason, nothing changed; its Save then saves" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = rated(roundIn(c, Phase.Open))
        val stale = page(app, c.admin, round)
        val other = org.intracer.wmua.AverageRule.all.find(_ != round.averageRule).get
        // a second admin changes 1-5 to 1-10 before the first vote
        status(
          confirm(app, c.root, page(app, c.root, round), "round-rating-save", "voteType" -> "rated", "maxRate" -> "10",
            "averageRule" -> round.averageRule.param)) must_=== SEE_OTHER
        // the older tab saves only the file score: its form still posts 5
        val result = confirm(app, c.admin, stale, "round-rating-save", "voteType" -> "rated", "maxRate" -> "5",
          "averageRule" -> other.param)
        val refused = doc(result)
        // read before the second save is sent: a route's result is a Future, and that save logs an entry of its own
        val after = roundDao.findById(round.getId).get
        val logged = ratingEntries(c, round)
        val again = confirm(app, c.admin, refused, "round-rating-save", "voteType" -> "rated", "maxRate" -> "10",
          "averageRule" -> other.param)
        (status(result) === CONFLICT) and
          (refused.select(
            "#round-jurors-rating #round-rating-notice[autofocus][tabindex=-1]").text === ratingChangedText) and
          (refused.getElementById("maxRate").attr("value") === "10") and
          (after.rates.id === 10) and (after.averageRule === round.averageRule) and (logged.size === 1) and
          (status(again) === SEE_OTHER) and (roundDao.findById(round.getId).get.averageRule === other) and
          (roundDao.findById(round.getId).get.rates.id === 10) and (ratingEntries(c, round).size === logged.size + 1)
      }
    }

    "refuse a stale section after another admin changed only the file score, keeping that rule and the rating" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = rated(roundIn(c, Phase.Open))
        val stale = page(app, c.admin, round)
        val other = org.intracer.wmua.AverageRule.all.find(_ != round.averageRule).get
        status(
          confirm(app, c.root, page(app, c.root, round), "round-rating-save", "voteType" -> "rated", "maxRate" -> "5",
            "averageRule" -> other.param)) must_=== SEE_OTHER
        // the older tab changes the highest rate, posting the rule it showed
        val result = confirm(app, c.admin, stale, "round-rating-save", "voteType" -> "rated", "maxRate" -> "7",
          "averageRule" -> round.averageRule.param)
        status(result) // the refusal answered before the round is read
        val after = roundDao.findById(round.getId).get
        (status(result) === CONFLICT) and (doc(result).select("#round-rating-notice").text === ratingChangedText) and
          (after.averageRule === other) and (after.rates.id === 5) and (ratingEntries(c, round).size === 1)
      }
    }

    "refuse a duplicate criterion with the reason at the section, showing what was posted, nothing changed" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = rated(roundIn(c, Phase.Stopped))
        val a = CriterionJdbc.all().head.id
        val other = org.intracer.wmua.AverageRule.all.find(_ != round.averageRule).get
        val result = confirm(app, c.admin, page(app, c.admin, round), "round-rating-save", "voteType" -> "rated",
          "maxRate" -> "7", "averageRule" -> other.param, "criteria[0]" -> a.toString, "criteria[1]" -> a.toString)
        val d = doc(result)
        val after = roundDao.findById(round.getId).get
        (status(result) === CONFLICT) and (d.select("#round-rating-notice").text === "Choose each criterion once.") and
          // the admin's picks kept
          (d.getElementById("maxRate").attr("value") === "7") and
          (d.select("#round-rating-save select#averageRule option[selected]").attr("value") === other.param) and
          (d.select("#round-rating-save select[name=criteria[1]] option[selected]").attr("value") === a.toString) and
          (after.rates.id === 5) and (after.averageRule === round.averageRule) and
          (RoundCriterion.idsOf(round.getId) must beEmpty)
      }
    }

    "refuse a save the rule refuses under the lock (dropping a running round's criteria): the section with the reason, nothing changed" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = rated(roundIn(c, Phase.Open), 10)
        val Seq(a, b) = CriterionJdbc.all().take(2).map(_.id)
        DB.localTx(implicit s => RoundCriterion.insert(round.getId, Seq(a, b)))
        val result = postRating(app, Some(c.admin), round, Seq("voteType" -> "binary"))
        (status(result) === CONFLICT) and
          (doc(result).select(
            "#round-rating-notice").text === "The round's criteria can't be changed while it is running or once it has votes.") and
          (roundDao.findById(round.getId).get.rates.id === 10) and (RoundCriterion.idsOf(round.getId) === Seq(a, b))
      }
    }

    // the criteria change with the rating (the maintainer, 2026-12-18; services.RatingEdit): where the rating's rule
    // refuses a new rating, a change of the criteria alone is refused with its reason too, and the section lists them
    // read only with the criteria's wording of that reason
    "refuse a change of the criteria alone where the rating's rule refuses a new rating (a later round takes its files, half applied, left frozen), with its reason, nothing changed; list them locked, saying why (2026-12-18)" in {
      testDbApp { app =>
        val c = phaseContest()
        val Seq(a, b) = CriterionJdbc.all().take(2).map(_.id)
        def withCriterion(phase: Phase): Round = {
          val r = rated(roundIn(c, phase))
          DB.localTx(implicit s => RoundCriterion.insert(r.getId, Seq(a)))
          roundDao.findById(r.getId).get
        }
        val taken = withCriterion(Phase.Stopped)
        roundDao.create(Round(None, 0, Some("Later"), c.id, previous = Some(taken.getId.toString)))
        // a change of its jurors per file or of its files that failed after saving
        val half = withCriterion(Phase.Stopped)
        DB.localTx { implicit s =>
          val state = """{"phase": "remove", "committed": true, "sourceVersion": 999999}"""
          val params =
            s"""{"roundId": ${half.getId}, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Why"}"""
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
                VALUES (${services.distribution.RoundMembershipHandler.Kind}, ${c.id}, 'round', ${half.getId}, 'failed',
                $params, $state)""".update(): Unit
        }
        val frozen = withCriterion(Phase.LeftFrozen)
        val reasons = Seq(
          taken -> "The vote type and the highest rate can’t change: round “Later” takes this round’s files.",
          half -> ("The vote type and the highest rate can’t change while a change of this round’s files or of its " +
            "jurors per file is half applied. Retry it first (its job on the Rounds page)."),
          frozen -> ("The vote type and the highest rate can’t change while the round is frozen: a job of another " +
            "round reads it, or a job left it frozen (root can release it on the Rounds page).")
        )
        val takenPage = page(app, c.admin, taken)
        val refused = reasons.map { case (r, reason) =>
          val result = postRating(app, Some(c.admin), r,
            Seq("voteType" -> "rated", "maxRate" -> "5", "criteriaShown" -> "true", "criteria[0]" -> b.toString))
          (status(result) === CONFLICT) and
            (doc(result).select("#round-rating-notice").text === s"$reason Nothing was saved.") and
            (RoundCriterion.idsOf(r.getId) === Seq(a)) and (ratingEntries(c, r) must beEmpty)
        }
        refused.reduce(_ and _) and
          (takenPage.select("#round-rating-save select[name^=criteria]").size === 0) and
          (takenPage.select("#round-rating-save input[name=criteriaShown]").size === 0) and
          (takenPage.select("#round-criteria-locked").text ===
            "The criteria can’t change: round “Later” takes this round’s files.")
      }
    }

    // a worst mark the round can't have is cleared by a save that doesn't post it on (the maintainer, 2026-12-18)
    "save a legacy criteria round's section, its stored worst mark cleared; clear a yes/no round's when it becomes rated (2026-12-18)" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = CriterionJdbc.all().head.id
        val legacy = rated(roundIn(c, Phase.Stopped))
        DB.localTx(implicit s => RoundCriterion.insert(legacy.getId, Seq(a)))
        val yesNo = roundIn(c, Phase.Stopped)
        DB.autoCommit { implicit s =>
          sql"UPDATE round SET worst_mark = 1 WHERE id IN (${legacy.getId}, ${yesNo.getId})".update(): Unit
        }
        val other = org.intracer.wmua.AverageRule.all.find(_ != legacy.averageRule).get
        val savedLegacy = postRating(app, Some(c.admin), legacy,
          Seq("voteType" -> "rated", "maxRate" -> "5",
            "averageRule" -> other.param, "criteriaShown" -> "true", "criteria[0]" -> a.toString))
        val legacyStatus = status(savedLegacy)
        val yesNoStatus = status(postRating(app, Some(c.admin), yesNo, Seq("voteType" -> "rated", "maxRate" -> "5")))
        val (l, y) = (roundDao.findById(legacy.getId).get, roundDao.findById(yesNo.getId).get)
        (legacyStatus === SEE_OTHER) and (l.worstMark must beFalse) and (l.averageRule === other) and
          (RoundCriterion.idsOf(legacy.getId) === Seq(a)) and
          (yesNoStatus === SEE_OTHER) and (y.rates.id === 5) and (y.worstMark must beFalse)
      }
    }

    "refuse a highest rate out of range: the page again, 400, the error at its field, nothing changed" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Stopped)
        val result = postRating(app, Some(c.admin), round, Seq("voteType" -> "rated", "maxRate" -> "21"))
        val d = doc(result)
        (status(result) === BAD_REQUEST) and
          (d.select("#round-rating-errors a[href=#maxRate_field]").size === 1) and
          (d.getElementById("maxRate").attr("value") === "21") and
          (roundDao.findById(round.getId).get.rates.id === Round.binaryRound.id)
      }
    }

    "tell the admin who judges a round held open, frozen for another round or left frozen, after another juror's vote, Rating's and the jurors per file's reasons as the admin's (the maintainer, 2026-12-10; Rating's was the own-votes reason)" in {
      testDbApp { app =>
        val c = phaseContest()
        val messages =
          play.api.i18n.MessagesImpl(play.api.i18n.Lang("en"), app.injector.instanceOf[play.api.i18n.MessagesApi])
        val voted = messages("round.rates.locked.voted")
        val seen = for (phase <- Seq(Phase.HeldOpen, Phase.FrozenForOther, Phase.LeftFrozen)) yield {
          val r = roundIn(c, phase)
          DB.autoCommit { implicit s =>
            sql"UPDATE vote SET rate = 1 WHERE round_id = ${r.getId} AND jury_id = ${c.jurors.head.getId} ORDER BY page_id LIMIT 1".update()
          }
          val d = page(app, c.adminJuror, r)
          val admin = page(app, c.admin, r)
          val note = d.select("#round-jurors-rates-note").text
          def perFileOf(p: Document) = (p.select("#round-quorum-line").text, p.select("#round-quorum-locked").text,
            p.select("#round-quorum-choose").size)
          val perFile = perFileOf(d)
          Option.when(
            note != voted || note != admin.select("#round-jurors-rates-note").text || perFile != perFileOf(admin)
          )(
            s"${phase.id}: rating '$note', jurors per file $perFile")
        }
        seen.flatten must beEmpty
      }
    }

    "show an admin who judges the open round the vote type as an admin who does not, and take its change and a rated round's file score (the maintainer, 2026-12-10; the vote type was the own-votes reason)" in {
      testDbApp { app =>
        val c = phaseContest()
        val binary = roundIn(c, Phase.Open)
        val ratedRound = rated(roundIn(c, Phase.Open))
        def section(d: Document) = (liveForms(d, ratingPath(binary)).size, d.select("#round-jurors-rates-note").text,
          d.select("#round-rating-save select#voteType[disabled]").size, d.select("#voteType_help").text)
        val (b, r) = (page(app, c.adminJuror, binary), page(app, c.adminJuror, ratedRound))
        val (ba, ra) = (page(app, c.admin, binary), page(app, c.admin, ratedRound))
        val changed = postRating(app, Some(c.adminJuror), binary, Seq("voteType" -> "rated", "maxRate" -> "5"))
        val other = org.intracer.wmua.AverageRule.all.find(_ != ratedRound.averageRule).get
        val score = postRating(app, Some(c.adminJuror), ratedRound,
          Seq("voteType" -> "rated", "maxRate" -> "5", "averageRule" -> other.param))
        (section(b) === section(ba)) and (section(r) === section(ra)) and
          (liveForms(b, ratingPath(binary)).size === 1) and
          (status(changed) === SEE_OTHER) and
          (roundDao.findById(binary.getId).get.rates.id === Round.ratesById(5).id) and
          (status(score) === SEE_OTHER) and (roundDao.findById(ratedRound.getId).get.averageRule === other)
      }
    }

    "hold the vote type at Rating for an open rated round with criteria, saying why; leave it open for a stopped one, whose criteria can still be dropped" in {
      testDbApp { app =>
        val c = phaseContest()
        val Seq(a, b) = CriterionJdbc.all().take(2).map(_.id)
        def withCriteria(phase: Phase) = {
          val r = rated(roundIn(c, phase), 10)
          DB.localTx(implicit s => RoundCriterion.insert(r.getId, Seq(a, b)))
          roundDao.findById(r.getId).get
        }
        val open = page(app, c.admin, withCriteria(Phase.Open))
        val stopped = page(app, c.admin, withCriteria(Phase.Stopped))
        (open.select("#round-rating-save select#voteType[disabled] option[selected]").attr("value") === "rated") and
          (open.select("#round-rating-save input[type=hidden][name=voteType]").attr("value") === "rated") and
          (open.select("#voteType_help").text ===
            "The vote type stays Rating: the round’s criteria can’t be dropped while it is running or once it has votes. The highest rate can still change.") and
          // the highest rate still open
          (open.select("#round-rating-save input#maxRate:not([readonly])").size === 1) and
          (stopped.select("#round-rating-save select#voteType:not([disabled])").size === 1) and
          (stopped.select("#voteType_help").text must not(contain("stays Rating"))) and
          // the section's rating follows its vote type in the browser (round-form.js) where the section has its Save
          (open.select("script[src*=round-form.js]").size === 1)
      }
    }

    "refuse the save, unchanged, to another contest's admin, an organizer, a juror, an inactive membership and the signed out; 404 for an unknown round" in {
      testDbApp { app =>
        val c = phaseContest()
        val (otherAdmin, inactive) = outsiders()
        UserContestJdbc.createMembership(inactive.getId, c.id, User.NO_ROLE)
        val round = roundIn(c, Phase.Open)
        val body = Seq("voteType" -> "rated", "maxRate" -> "5")
        val codes =
          Seq(otherAdmin, c.organizer, c.jurors.head, inactive).map(u => status(postRating(app, Some(u), round, body)))
        val signedOut = postRating(app, None, round, body)
        val unknown = postRating(app, Some(c.admin), round.copy(id = Some(round.getId + 1000)), body)
        (codes === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and (status(unknown) === NOT_FOUND) and
          (roundDao.findById(round.getId).get.rates.id === Round.binaryRound.id) and
          (ratingEntries(c, round) must beEmpty)
      }
    }

    "refuse the save of a round not given out: the page's refusal, nothing saved" in {
      testDbApp { app =>
        val c = phaseContest()
        val ready = roundIn(c, Phase.Ready)
        val result = postRating(app, Some(c.admin), ready, Seq("voteType" -> "rated", "maxRate" -> "5"))
        val back = doc(get(app, Some(c.admin), jurorsPath(ready), flash = flash(result).data.toSeq))
        (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(jurorsPath(ready))) and
          (text(back, "flash-error") must contain("Its rating is saved with Distribute")) and
          (roundDao.findById(ready.getId).get.rates.id === Round.binaryRound.id)
      }
    }

    "refuse the save of a round being created, or whose creation failed, was cancelled or did not finish, with its " +
      "own reason: Distribute saves the rating once its files are found (review M2)" in {
        testDbApp { app =>
          val c = phaseContest()
          val said = Seq(Phase.Distributing, Phase.CreationFailed, Phase.CreationCancelled,
            Phase.CreationIncomplete).map { phase =>
            val round = roundIn(c, phase)
            val result = postRating(app, Some(c.admin), round, Seq("voteType" -> "rated", "maxRate" -> "5"))
            val back = doc(get(app, Some(c.admin), jurorsPath(round), flash = flash(result).data.toSeq))
            (phase, status(result), text(back, "flash-error"), roundDao.findById(round.getId).get.rates.id)
          }
          foreach(said) { case (phase, code, error, rates) =>
            (code aka phase.id must_== SEE_OTHER) and (error aka phase.id must contain(
              "is being created, or its creation stopped")) and
              (error aka phase.id must contain(
                "here once it is given out, or with Distribute if its files are found again")) and (error aka phase.id must not(
                contain("yet"))) and (rates aka phase.id must_== Round.binaryRound.id)
          }
        }
      }

    "need the CSRF token for the save" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val csrf = token(app)
        def send(extra: (String, String)*) = route(app,
          FakeRequest(POST, ratingPath(round))
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> c.admin.email, "csrfToken" -> csrf)
            .withFormUrlEncodedBody((Seq("voteType" -> "rated", "maxRate" -> "5") ++ extra): _*))
          .get
        val missing = status(send())
        val forged = status(send("csrfToken" -> "forged"))
        val unchanged = roundDao.findById(round.getId).get.rates.id
        (missing === FORBIDDEN) and (forged === FORBIDDEN) and (unchanged === Round.binaryRound.id) and
          (status(send("csrfToken" -> csrf)) === SEE_OTHER) and (roundDao.findById(round.getId).get.rates.id === 5)
      }
    }

    "never switch the session's contest on the save" in {
      testDbApp { app =>
        val c = phaseContest()
        val other = phaseContest("WLE", "Nepal")
        UserContestJdbc.createMembership(c.admin.getId, other.id, User.JURY_ROLE)
        val round = roundIn(c, Phase.Open)
        val posted =
          postRating(app, Some(c.admin), round, Seq("voteType" -> "rated", "maxRate" -> "5"), current = Some(other.id))
        (status(posted) === SEE_OTHER) and
          (session(posted).get(Secured.CurrentContestId) must not(beSome(c.id.toString))) and
          (roundDao.findById(round.getId).get.rates.id === 5)
      }
    }
  }

  "the jurors' table on Statistics and on Jurors and voting" should {

    /** The phases whose round is open to its jurors (`Round.openCond`: active, or frozen while active). */
    val OpenPhases: Set[Phase] = Set(Phase.Open, Phase.HeldOpen, Phase.FrozenForOther, Phase.LeftFrozen)

    "read whether the viewer sees the other jurors' votes after the counts the table shows, on both pages: a stopped round reopened and voted in while its counts are read shows the admin who judges it no other juror's votes" in {
      val c = new java.util.concurrent.atomic.AtomicReference[PhaseContest]
      val armed = new java.util.concurrent.atomic.AtomicLong(0L)
      // the counts' read (RoundService.getRoundStat), with the round reopened and another juror's vote cast just before
      // it, once: the order of one request's two reads, held deterministically
      val distribution = services.TestRoundServices.handler()
      val stub = new services.RoundService(Round, services.TestRoundServices.inlineScheduler(distribution), distribution) {
        override def getRoundStat(roundId: Long, round: Round, withDeletedFiles: Boolean): RoundStat = {
          if (armed.compareAndSet(roundId, 0L)) {
            Round.setActiveOutcome(roundId, active = true, c.get.admin.id)
            DB.autoCommit { implicit s =>
              sql"UPDATE vote SET rate = 1 WHERE round_id = $roundId AND jury_id = ${c.get.jurors.head.getId} ORDER BY page_id LIMIT 1".update()
            }
          }
          super.getRoundStat(roundId, round, withDeletedFiles)
        }
      }
      testDbAppWith(play.api.inject.bind[services.RoundService].toInstance(stub)) { app =>
        c.set(phaseContest())
        def shown(request: Round => Future[Result]) = {
          val r = roundIn(c.get, Phase.Stopped)
          armed.set(r.getId)
          val d = doc(request(r))
          val others =
            (c.get.jurors.map(_.getId) :+ 0L).map(id => d.select(s"table.wlx-stat-table a[href*=/user/$id/]").size).sum
          (armed.get, Round.findById(r.getId).exists(_.active), others)
        }
        // the hook ran, the round is open again, and no other juror's lists or the lists of all the jurors' votes; on
        // Jurors and voting; also on the texts' save refused at binding, which shows the page
        // again after its own check of the Save (a reading of its own, before the counts)
        (Seq(
          "statistics" -> shown(r => get(app, Some(c.get.adminJuror), s"/roundstat/${r.getId}")),
          "jurors" -> shown(r => get(app, Some(c.get.adminJuror), jurorsPath(r))),
          "texts refused" -> shown(r => post(app, Some(c.get.adminJuror), r, texts("x" * 2001, "", "")))) ===
          Seq("statistics" -> ((0L, true, 0)), "jurors" -> ((0L, true, 0)), "texts refused" -> ((0L, true, 0))))
      }
    }

    "take Jurors and voting's answer from the rule, never from facts that did not ask it (the header's, or none): the admin who judges the round sees only their own votes while it is open, whatever facts the page is given" in {
      testDbApp { app =>
        val c = phaseContest()
        implicit val messages: play.api.i18n.Messages =
          play.api.i18n.MessagesImpl(play.api.i18n.Lang("en"), app.injector.instanceOf[play.api.i18n.MessagesApi])
        val service = services.TestRoundServices.roundService()
        val rebalance = new services.distribution.RoundRebalanceService(services.TestRoundServices.inlineScheduler())
        val seen = for {
          phase <- Seq(Phase.Open, Phase.Stopped, Phase.HeldOpen, Phase.FrozenForOther, Phase.LeftFrozen)
          round = roundDao.findById(roundIn(c, phase).getId).get
          (who, account) <- Seq("admin" -> c.admin, "admin-juror" -> c.adminJuror)
          session = Secured.withDerivedRoles(sessionOf(account, c.id))
          // facts that did not ask the rule: none, and the header's with the conflicts'
          (kind, facts) <- Seq("none" -> flow.RoundFacts(),
            "header" -> RoundActionFacts.withConflicts(round,
              RoundActionFacts.forHeader(round, None)(AutoSession))(AutoSession))
          // the rule's answer as the page's reading asks it
          page <- RoundJurorsPage.loadAs(session, round, service, rebalance, criteriaEnabled = false, None, None,
            flow.Viewer.Admin, phase, facts, new RoundReviewController.JurorsReading(session, round).others)
          want = who == "admin" || !OpenPhases(phase)
          if page.others != want
        } yield s"${phase.id}, $who, facts $kind: others ${page.others}, want $want"
        seen must beEmpty
      }
    }

    "show the other jurors' votes (the totals' lists, the comments report of all the jurors) to an admin, root and an organizer, and to the admin who judges the round only once it is not open; a juror neither page, in every phase given out or held" in {
      testDbApp { app =>
        val c = phaseContest()
        def others(d: Document) = d.select("table.wlx-stat-table tfoot .wlx-links-count").size > 0
        val seen = for {
          phase <-
            Seq(Phase.Open, Phase.Stopped, Phase.HeldOpen, Phase.HeldStopped, Phase.FrozenForOther, Phase.LeftFrozen)
          r = roundIn(c, phase)
          // a comment on a file of the round: the statistics' link to its comments report
          _ = DB.autoCommit { implicit s =>
            sql"SELECT page_id FROM vote WHERE round_id = ${r.getId} ORDER BY page_id LIMIT 1".map(_.long(1)).single()
          }.foreach(page =>
            org.intracer.wmua.CommentJdbc.create(c.jurors.head.getId, "juror", r.getId, Some(c.id), page, "x"))
          (who, account) <- Seq("admin" -> c.admin, "root" -> c.root, "admin-juror" -> c.adminJuror,
            "organizer" -> c.organizer, "juror" -> c.jurors.head)
        } yield {
          val want = Set("admin", "root", "organizer")(who) || (who == "admin-juror" && !OpenPhases(phase))
          val stat = get(app, Some(account), s"/roundstat/${r.getId}")
          val jury = get(app, Some(account), jurorsPath(r))
          def shown(result: Future[Result], comments: Boolean) =
            if (status(result) != OK) status(result).toString
            else {
              val d = doc(result)
              val report = d.select("#round-comments-link a[href]").asScala.map(_.attr("href")).toSeq
              (others(d) :: (if (comments) List(report.nonEmpty && report.forall(_.contains("/user/0/")))
                             else Nil)).mkString("/")
            }
          val expected = (if (who == "juror") Seq("403", "403")
                          else Seq(s"$want/$want", if (who == "organizer") "403" else s"$want"))
          Option.when(Seq(shown(stat, comments = true), shown(jury, comments = false)) != expected)(
            s"${phase.id}, $who: statistics ${shown(stat, comments = true)}, jurors ${shown(jury, comments = false)}, want $expected")
        }
        seen.flatten must beEmpty
      }
    }
  }
}
