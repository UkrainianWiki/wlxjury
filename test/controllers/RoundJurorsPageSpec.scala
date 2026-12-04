package controllers

import controllers.CsrfTestApp.{token, withCsrfApp}
import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.libs.json.JsObject
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._

import java.time.LocalDate
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** "Jurors and voting" (`GET /admin/rounds/{id}/jurors`, docs/plans/2026-12-04-jurors-and-voting.md, part 1, task 2):
  * the round's jury page for its whole life, for those who administer the round (its contest's admins and root).
  *  - before its files are found, and for a creation that failed, was cancelled or did not finish: its state and
  *    next step, as before, no section; held in review and ready: setup step 3's form; given out (open, stopped,
  *    held by a job, frozen): six sections, each under its own heading: the jurors (the statistics' table with its
  *    actions row), the jurors per file, the files for each juror, the rating (read only), the directions and
  *    coordinator note, the deadline;
  *  - the texts' Save (`POST …/jurors/texts`) and Pause/Resume are shown where `flow.RoundActions` offers them; a
  *    refused one says why in its place;
  *  - the texts' save stores what was typed, in the round's change log, back on the page with a message; a refused
  *    save shows the page again with the typed values and the error; refused, unchanged, to another contest's admin,
  *    an organizer, a juror, an inactive membership, the signed out and without the CSRF token; never switching the
  *    session's contest; an unknown round's is a 404;
  *  - an admin who judges the round sees only their own votes in its table while it is open or held open;
  *  - the page and its actions (`RoundJurorsPage.load`, `offered`) are for the round's admins and root only;
  *  - the texts' form keeps what was typed (part 2, task 4a): the round form's draft script, under a key of the form's
  *    own (`RoundFormDraft.textsKey`), the receipt after a save that succeeded only.
  */
class RoundJurorsPageSpec extends PlaySpecification with PlayTestDb with RoundPhaseFixtures {

  sequential

  private val Sections = Seq("round-jurors-jurors", "round-jurors-per-file", "round-jurors-share", "round-jurors-rating",
    "round-jurors-texts", "round-jurors-deadline")

  private val Headings = Seq("Jurors", "Jurors per file", "Files for each juror", "Rating",
    "Directions and coordinator note", "Deadline")

  private def jurorsPath(r: Round) = s"/admin/rounds/${r.getId}/jurors"
  private def textsPath(r: Round) = s"/admin/rounds/${r.getId}/jurors/texts"

  private def signed[A](request: FakeRequest[A], user: Option[User], current: Option[Long]): FakeRequest[A] =
    user.fold(request)(u => request.withSession((Seq(Secured.UserName -> u.email) ++
      current.map(Secured.CurrentContestId -> _.toString)): _*))

  private def get(app: Application, user: Option[User], path: String, current: Option[Long] = None,
      flash: Seq[(String, String)] = Nil): Future[Result] =
    route(app, signed(FakeRequest(GET, path), user, current).withFlash(flash: _*).withCSRFToken).get

  private def doc(result: Future[Result]): Document = Jsoup.parse(contentAsString(result))

  private def page(app: Application, user: User, r: Round): Document = {
    val result = get(app, Some(user), jurorsPath(r))
    status(result) aka jurorsPath(r) must_== OK
    doc(result)
  }

  private def texts(directions: String, note: String, deadline: String): Seq[(String, String)] =
    Seq("directions" -> directions, "coordinatorNote" -> note, "deadline" -> deadline)

  private def post(app: Application, user: Option[User], r: Round, body: Seq[(String, String)],
      current: Option[Long] = None): Future[Result] =
    route(app, signed(FakeRequest(POST, textsPath(r)).withFormUrlEncodedBody(body: _*), user, current).withCSRFToken).get

  private def stored(r: Round): (Option[String], Option[String], Option[LocalDate]) = {
    val s = roundDao.findById(r.getId).get
    (s.directions, s.coordinatorNote, s.deadline)
  }

  private def entries(c: PhaseContest, r: Round): Seq[ContestChange] =
    ContestChangeJdbc.findByRound(c.id, r.getId, 50, ContestChangeJdbc.RoundSettingKinds)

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
          phase  <- Phase.all
          round   = roundIn(c, phase)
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
            Option.when(!text(d, "round-jurors-title").contains("Jurors and voting"))(s"heading ${text(d, "round-jurors-title")}"),
            // what it shows before: the files being matched, none matched, a re-apply unfinished, the state of a creation
            Option.when(phase == Phase.Matching && d.getElementById("round-jurors-filling") == null)("no filling line"),
            Option.when(phase == Phase.NoFiles && d.getElementById("round-jurors-no-files") == null)("no no-files line"),
            Option.when(phase == Phase.Unfinished && d.getElementById("round-jurors-reapply-unfinished") == null)("no re-apply line"),
            Option.when(Phase.creating(phase) && phase != Phase.Distributing && d.getElementById("round-jurors-state") == null)("no state"),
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
        val codes = Seq(c.organizer, c.jurors.head, otherAdmin, inactive).map(u => status(get(app, Some(u), jurorsPath(round))))
        val signedOut = get(app, None, jurorsPath(round))
        (codes === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth")))
      }
    }

    "show the statistics' table with its actions row, carrying the page as the way back" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val d = page(app, c.admin, round)
        val jurors = d.getElementById("round-jurors-jurors")
        val perFile = d.getElementById("round-jurors-per-file")
        val pause = liveForms(d, "/round/setrounduser")
        (jurors.select("table.wlx-stat-table tbody tr").size === 2) and
          (jurors.select("#round-juror-add-link").attr("href") must contain("from=jurors")) and
          (perFile.select("#round-quorum-line").text must startWith("Jurors per file: all — Change…")) and
          (perFile.select("#round-quorum-link").attr("href") must contain("from=jurors")) and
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

    "show the rating read only, with the lock's reason and the round form's field where it can change" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val rating = page(app, c.admin, round).getElementById("round-jurors-rating")
        (rating.select("form, select, input").size === 0) and
          (rating.select("[data-field=rates]").size must be_>=(1)) and
          (rating.select("#round-jurors-rates-note").text must contain("can’t change once the round is distributed"))
      }
    }

    "save the texts of an open and of a stopped round, in the round's change log, back at the texts with a message" in {
      testDbApp { app =>
        val c = phaseContest()
        val open = roundIn(c, Phase.Open)
        val stopped = roundIn(c, Phase.Stopped)
        val saved = post(app, Some(c.admin), open, texts("Look at the photo,\r\nnot the monument.", "From the lists.", "2026-12-15"))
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
          (stored(open) === ((Some("Look at the photo,\nnot the monument."), Some("From the lists."), Some(LocalDate.of(2026, 12, 15))))) and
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
          (text(back, "flash-error") must contain("isn’t given out")) and (stored(ready) === ((None, None, None)))
      }
    }

    "need the CSRF token for the texts' save" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val csrf = token(app)
        def send(extra: (String, String)*) = route(app, FakeRequest(POST, textsPath(round))
          .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
          .withSession(Secured.UserName -> c.admin.email, "csrfToken" -> csrf)
          .withFormUrlEncodedBody((texts("With token", "", "") ++ extra): _*)).get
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
          (status(posted) === SEE_OTHER) and (session(posted).get(Secured.CurrentContestId) must not(beSome(c.id.toString))) and
          (stored(round)._1 must beSome("From another contest"))
      }
    }

    "show a round a job holds with Pause/Resume's reason and no live pause form, the job, and still the texts' Save" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.HeldOpen)
        val d = page(app, c.admin, round)
        (liveForms(d, "/round/setrounduser") must beEmpty) and
          (text(d, "round-juror-pause-refused") must contain("has a job running")) and
          (d.select("td.juror-voting").size === 2) and
          (d.getElementById("round-jurors-hold") must not(beNull)) and
          (liveForms(d, textsPath(round)).map(_.id) === Seq("round-texts-save"))
      }
    }

    "keep Pause/Resume and the texts' Save for an admin who judges the open round, and tell them why there is no Change…" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val d = page(app, c.adminJuror, round)
        (liveForms(d, "/round/setrounduser").size === 2) and
          (liveForms(d, textsPath(round)).map(_.id) === Seq("round-texts-save")) and
          (d.getElementById("round-quorum-link") must beNull) and
          (text(d, "round-quorum-own-juror") must contain("You are a juror of this round"))
      }
    }

    "hide the other jurors' votes from an admin who judges the round while it is open or held open, and show them once it is stopped" in {
      testDbApp { app =>
        val c = phaseContest()
        val open = roundIn(c, Phase.Open)
        val held = roundIn(c, Phase.HeldOpen)
        // a vote of each kind cast by the first juror, so that the cells have something to hide
        Seq(open, held).foreach(r => DB.autoCommit { implicit s =>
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
        def load(u: User) = RoundJurorsPage.load(sessionOf(u, c.id), round, service, criteriaEnabled = false)
        def offered(u: User) = Seq(RoundJurorsPage.Pause, RoundJurorsPage.TextsSave).map(a =>
          RoundJurorsPage.offered(sessionOf(u, c.id), round, a))
        (load(c.admin).map(_.viewer) must beSome(flow.Viewer.Admin: flow.Viewer)) and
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
        val roundForm = doc(get(app, Some(c.admin), s"/admin/rounds/edit?id=${open.getId}&contestId=${c.id}"))
          .getElementById("round-form").attr("data-round-draft-key")
        val keys = Seq(key(c.admin, open), key(c.admin, stopped), key(c.root, open), roundForm)
        (keys.forall(_.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) must beTrue) and
          (keys.distinct.size === 4) and
          (roundForm === RoundFormDraft.key(c.admin.getId, c.id, open.id, None).get)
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
        val result = route(app, signed(FakeRequest(POST, form.attr("action")).withFormUrlEncodedBody(body: _*),
          Some(c.admin), None).withCSRFToken).get
        val back = doc(get(app, Some(c.admin), jurorsPath(round), flash = flash(result).data.toSeq))
        (body.contains("from" -> "jurors") must beTrue) and
          (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(jurorsPath(round))) and
          (text(back, "flash-warning") must contain("is stopped: they can't vote"))
      }
    }
  }
}
