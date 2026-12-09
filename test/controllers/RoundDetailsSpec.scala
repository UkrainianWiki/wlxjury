package controllers

import controllers.CsrfTestApp.{token, withCsrfApp}
import db.scalikejdbc._
import org.intracer.wmua._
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

/** A round's directions for jurors, coordinator note and informational deadline (V119, round editing
  * parity plan R2's first item): saved by the round form for a new round or a re-apply, as an older page posts them
  * (a round being set up's form sets them on its jurors form, RoundSetupWizardSpec), each change in the round change
  * log with who and the old and new values; kept by a client without the fields; limited (the texts'
  * length as a textarea counts it, line breaks normalized; the deadline a date in range), a refusal
  * saving nothing; refused, unchanged, to another contest's admin, an organizer, a juror, an inactive
  * membership and the signed out, and without the CSRF token. A distributed round's are on "Jurors and voting"
  * (RoundJurorsPageSpec; docs/plans/2026-12-04-jurors-and-voting.md, part 1, task 3): its round form has a line
  * linking them there, and its save leaves them as stored, also when a stale or crafted form posts them (with a
  * warning on the page it lands on when they differ from the stored ones). Shown as
  * plain text (a `<script>` as
  * text): directions and deadline to the round's jurors (galleries, large view) and its staff; the
  * coordinator note only to those who see its organisation info, never to a juror. In the galleries
  * and the large view, behind a Directions button and its dialog (the maintainer's decision of
  * 2026-12-01; javascript-test/round-directions.test.js has its unread dot), with no box above the
  * files or section of the large view's column; the statistics and review pages show them in place.
  */
class RoundDetailsSpec extends PlaySpecification with PlayTestDb {

  sequential

  private case class Fixture(contest: ContestJury, binary: Round, rated: Round, admin: User, organizer: User,
      juror: User, adminB: User, inactive: User)

  private def fixture(): Fixture = {
    val contest = contestDao.create(None, "Wiki Loves Earth", 2026, "Ukraine")
    val other = contestDao.create(None, "Wiki Loves Earth", 2026, "Nepal")
    def user(name: String, role: String, c: ContestJury) =
      userDao.create(User(name, s"${name.toLowerCase}@example.com", None, Set(role), contestId = c.id))
    val admin = user("Admin", "admin", contest)
    val organizer = user("Org", "organizer", contest)
    val juror = user("Juror", "jury", contest)
    val adminB = user("AdminB", "admin", other)
    // an admin of the other contest whose membership in this one is inactive (no role)
    val inactive = user("Inactive", "admin", other)
    UserContestJdbc.createMembership(inactive.getId, contest.getId, User.NO_ROLE)
    // distributed and open: the juror votes in both
    val binary = roundDao.create(Round(None, 1, Some("Selection"), contest.getId, active = true))
    val rated = roundDao.create(Round(None, 2, Some("Rating"), contest.getId, active = true, rates = Round.ratesById(5)))
    val images = (1L to 2L).map(id => Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"12-345-$id")))
    imageDao.batchInsert(images)
    Seq(binary, rated).foreach { r =>
      r.addUsers(Seq(RoundUser(r.getId, juror.getId, "jury", active = true)))
      selectionDao.batchInsert(images.map(i => Vote(i, juror, r, if (i.pageId == 1L && r.isBinary) 1 else 0)))
    }
    Fixture(contest, binary, rated, admin, organizer, juror, adminB, inactive)
  }

  private def signedIn[A](request: FakeRequest[A], viewer: User, contestId: Long): FakeRequest[A] =
    request.withSession(Secured.UserName -> viewer.email, Secured.CurrentContestId -> contestId.toString)

  private def get(app: Application, viewer: User, path: String, contestId: Long): Future[Result] =
    route(app, signedIn(FakeRequest(GET, path), viewer, contestId).withCSRFToken).get

  private def page(app: Application, viewer: User, path: String, contestId: Long): Document = {
    val result = get(app, viewer, path, contestId)
    status(result) aka path must_== OK
    Jsoup.parse(contentAsString(result))
  }

  /** The round form's fields as its edit page posts them (a new round's with a source and a token). */
  private def form(round: Option[Round], contestId: Long, extra: (String, String)*): Seq[(String, String)] =
    RoundFormSource.withSource(
      (Seq("number" -> round.fold("0")(_.number.toString), "name" -> round.flatMap(_.name).getOrElse("New"),
        "contest" -> contestId.toString, "roles" -> "jury", "distribution" -> "0",
        "rates" -> round.fold("1")(_.rates.id.toString), "minMpx" -> "", "minSize" -> "", "mediaType" -> "all") ++
        round.map("id" -> _.getId.toString) ++
        Option.when(round.isEmpty)("submitToken" -> java.util.UUID.randomUUID().toString))
        .filterNot(f => extra.exists(_._1 == f._1)) ++ extra)

  private def save(app: Application, viewer: Option[User], round: Option[Round], contestId: Long,
      extra: (String, String)*): Future[Result] = {
    val request = FakeRequest(POST, "/admin/rounds/save").withFormUrlEncodedBody(form(round, contestId, extra: _*): _*)
    route(app, viewer.fold(request)(v => signedIn(request, v, contestId)).withCSRFToken).get
  }

  private def details(directions: String, note: String, deadline: String): Seq[(String, String)] =
    Seq("directions" -> directions, "coordinatorNote" -> note, "deadline" -> deadline, "detailsShown" -> "true")

  /** A distributed round's texts saved where they are now, on "Jurors and voting". */
  private def saveTexts(app: Application, viewer: User, round: Round, contestId: Long,
      directions: String, note: String, deadline: String): Future[Result] =
    route(app, signedIn(FakeRequest(POST, s"/admin/rounds/${round.getId}/jurors/texts")
      .withFormUrlEncodedBody("directions" -> directions, "coordinatorNote" -> note, "deadline" -> deadline),
      viewer, contestId).withCSRFToken).get

  /** The settings named in the round's change log entries. */
  private def changedFields(f: Fixture, r: Round): Seq[String] =
    entries(f, r).flatMap(e => (e.detail \ "changed").asOpt[JsObject]).flatMap(_.keys)

  private val TextFields = Seq("directions", "coordinatorNote", "deadline")

  private def stored(r: Round): (Option[String], Option[String], Option[LocalDate]) = {
    val s = roundDao.findById(r.getId).get
    (s.directions, s.coordinatorNote, s.deadline)
  }

  private def votes(r: Round): List[(Long, Int)] = DB.readOnly { implicit s =>
    sql"SELECT page_id, rate FROM vote WHERE round_id = ${r.getId} ORDER BY page_id".map(rs => rs.long(1) -> rs.int(2)).list()
  }

  /** The Directions dialog of a gallery or large view: its button, the dialog, and the inline copy
    * for a browser without scripts; checks how they are wired, and that nothing else shows the details.
    */
  private def directions(doc: Document) = {
    val button = doc.getElementById("round-directions-button")
    val dialog = doc.getElementById("round-directions-dialog")
    (button must not(beNull)) and (dialog must not(beNull)) and
      (button.tagName === "button") and (button.attr("type") === "button") and
      (button.attr("command") === "show-modal") and (button.attr("commandfor") === "round-directions-dialog") and
      (button.attr("aria-haspopup") === "dialog") and
      // the unread mark hidden as rendered: round-directions.js shows it
      (button.select("[data-directions-unread][hidden] .wlx-unread-dot[aria-hidden=true]").size === 1) and
      (button.select("[data-directions-unread] .visually-hidden").text === "(new)") and
      (button.ownText.trim === "Directions") and
      (dialog.tagName === "dialog") and (dialog.hasAttr("open") must beFalse) and
      (dialog.attr("aria-labelledby") === "round-directions-title") and
      (dialog.select("> .wlx-directions-dialog-head > h2#round-directions-title").size === 1) and
      (dialog.select("form[method=dialog] button.btn-close[aria-label=Close][autofocus]").size === 1) and
      (doc.select("head script[src*=round-directions.js]").size === 1) and
      // no box above the files nor section of the large view's column: the details in the dialog,
      // a copy without ids only for a browser without scripts
      (doc.select(".round-details").asScala.count(e =>
        !e.parents.asScala.exists(p => p.tagName == "dialog" || p.tagName == "noscript")) === 0) and
      (doc.select("noscript details.wlx-directions-noscript:not([open])").size === 1) and
      (doc.select("noscript [id]").size === 0) and
      (doc.getElementById("large-round-details") must beNull) and (doc.select("[data-large-section-transient]").size === 0)
  }

  /** A page with no Directions button, dialog, copy or box. */
  private def noDirections(doc: Document) =
    (doc.getElementById("round-directions-button") must beNull) and (doc.getElementById("round-directions-dialog") must beNull) and
      (doc.select(".round-details, .wlx-directions-noscript, #large-round-details").size === 0) and
      (doc.select("head script[src*=round-directions.js]").size === 0)

  private def entries(f: Fixture, r: Round): Seq[ContestChange] =
    ContestChangeJdbc.findByRound(f.contest.getId, r.getId, 50, ContestChangeJdbc.RoundSettingKinds)

  "the round form's directions, coordinator note and deadline" should {

    "be left as stored by a distributed round's save, open or stopped, posted by a stale or crafted form, and logged nowhere [A-32]" in {
      testDbApp { app =>
        val f = fixture()
        Round.setDetails(f.binary.getId, Some("Kept"), Some("Kept note"), Some(LocalDate.of(2026, 12, 1)))
        val kept = stored(f.binary)
        val before = votes(f.binary)
        val posted = save(app, Some(f.admin), Some(f.binary), f.contest.getId,
          (Seq("name" -> "Selection renamed") ++
            details("Look at the photo,\r\nnot the monument.", "Set up from the regional lists.", "2026-12-15")): _*)
        // the save done before anything is read
        val code = status(posted)
        val renamed = roundDao.findById(f.binary.getId).flatMap(_.name)
        val cleared = status(save(app, Some(f.admin), Some(f.binary), f.contest.getId, details("", "  ", ""): _*))
        Round.setActive(f.rated.getId, active = false)
        val stopped = status(save(app, Some(f.admin), Some(f.rated), f.contest.getId,
          details("Rate composition.", "", "2027-01-31"): _*))
        val saved = roundDao.findById(f.binary.getId).get
        (code === SEE_OTHER) and (flash(posted).get("error") must beNone) and (cleared === SEE_OTHER) and
          (stopped === SEE_OTHER) and
          // the rest of the form saved, the texts as they were
          (renamed must beSome("Selection renamed")) and
          (stored(f.binary) === kept) and (stored(f.rated) === ((None, None, None))) and
          (changedFields(f, f.binary) must contain("name")) and
          (changedFields(f, f.binary) must not(containAnyOf(TextFields))) and
          (changedFields(f, f.rated) must not(containAnyOf(TextFields))) and
          // still open to its jurors, its votes as they were
          (saved.active must beTrue) and (saved.lifecycle === Round.Status.Active) and (votes(f.binary) === before)
      }
    }

    "be saved on a new round [A-32]" in {
      testDbApp { app =>
        val f = fixture()
        val created = status(save(app, Some(f.admin), None, f.contest.getId,
          (Seq("name" -> "Final", "previousRound[0]" -> f.binary.getId.toString) ++
            details("Choose ten.", "Jury of five.", "2027-02-01")): _*))
        val fresh = roundDao.findByContest(f.contest.getId).find(_.name.contains("Final"))
        (created === SEE_OTHER) and (fresh.flatMap(_.directions) must beSome("Choose ten.")) and
          (fresh.flatMap(_.coordinatorNote) must beSome("Jury of five.")) and
          (fresh.flatMap(_.deadline) must beSome(LocalDate.of(2027, 2, 1)))
      }
    }

    "be saved with a re-apply of a round in review, in its re-apply entry [A-32]" in {
      testDbApp { app =>
        val f = fixture()
        val held = services.TestRoundServices.roundService().submit(Round(None, 0, Some("Semi"), f.contest.getId,
          active = true, previous = Some(f.binary.getId.toString)), Nil, None, review = true).round
        val code = status(save(app, Some(f.admin), Some(held), f.contest.getId,
          (Seq("reapply" -> "true", "previousRound[0]" -> f.binary.getId.toString, "minMpx" -> "No", "minSize" -> "No") ++
            details("Select the best.", "Held for review", "2026-12-31")): _*))
        val entry = entries(f, held).find(_.kind == ContestChangeJdbc.RoundFiltersReapplied)
        val changed = entry.flatMap(e => (e.detail \ "changed").asOpt[JsObject]).getOrElse(JsObject.empty)
        (code === SEE_OTHER) and
          (stored(held) === ((Some("Select the best."), Some("Held for review"), Some(LocalDate.of(2026, 12, 31))))) and
          (entry.map(_.actorId) must beSome(f.admin.getId)) and
          (changed.keys.toSet must containAllOf(Seq("directions", "coordinatorNote", "deadline"))) and
          ((changed \ "directions" \ "to").as[String] === "Select the best.")
      }
    }

    "not be on a distributed round's form, a line linking them on Jurors and voting in their place; nor on a new round's" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.admin, s"/admin/rounds/${f.binary.getId}/rules", f.contest.getId)
        (doc.select("[name=directions], [name=coordinatorNote], [name=deadline], [name=detailsShown]").size === 0) and
          (doc.select("#round-form-texts-link").attr("href") === s"/admin/rounds/${f.binary.getId}/jurors#round-jurors-texts") and
          (doc.select("#round-form-jurors-texts").text ===
            "The directions for jurors, the coordinator note and the deadline are on Jurors and voting.") and
          // where they were: after the jurors per file, before the rating's line (part 3); no Jurors panel
          (doc.select("#headingJurors, #name_field, #distribution_field, #round-form-jurors-texts, #round-form-rating")
            .asScala.map(_.id).toSeq === Seq("name_field", "distribution_field", "round-form-jurors-texts", "round-form-rating")) and
          // a new round's are set on its jurors form, step 3 (the setup steps plan D2; RoundSetupWizardSpec)
          (page(app, f.admin, s"/admin/rounds/new?contestId=${f.contest.getId}", f.contest.getId)
            .getElementById("directions") must beNull)
      }
    }

    "refuse a new round's text over the limit and a date out of range, saving nothing; count a line break once" in {
      // a new round's form has no such field (the jurors form, step 3, has them; an older page may post them): the
      // errors listed at the top, linking no field
      testDbApp { app =>
        val f = fixture()
        def create(name: String, texts: Seq[(String, String)]) = save(app, Some(f.admin), None, f.contest.getId,
          (Seq("name" -> name, "previousRound[0]" -> f.binary.getId.toString) ++ texts): _*)
        def created(name: String) = roundDao.findByContest(f.contest.getId).find(_.name.contains(name))
        val long = create("Long", details("x" * 2001, "", ""))
        val longDoc = Jsoup.parse(contentAsString(long))
        val longNote = status(create("Long note", details("", "y" * 2001, "")))
        val badDate = status(create("Bad date", details("", "", "2026-02-30")))
        val early = status(create("Early", details("", "", "1999-12-31")))
        val notDate = create("Not a date", details("", "", "next week"))
        val refused = Seq("Long", "Long note", "Bad date", "Early", "Not a date").flatMap(created)
        // 1,000 lines posted with CR LF: 2,999 characters sent, 1,999 stored
        val lines = Seq.fill(1000)("a").mkString("\r\n")
        val manyLines = status(create("Lines", details(lines, "", "")))
        (status(long) === BAD_REQUEST) and
          (longDoc.select("#round-form-errors li").text must contain("2,000")) and
          (longDoc.select("#round-form-errors a").size === 0) and (longDoc.getElementById("directions") must beNull) and
          (longNote === BAD_REQUEST) and (badDate === BAD_REQUEST) and (early === BAD_REQUEST) and
          (status(notDate) === BAD_REQUEST) and
          (Jsoup.parse(contentAsString(notDate)).select("#round-form-errors li").text must contain("2000-01-01")) and
          (refused must beEmpty) and
          (manyLines === SEE_OTHER) and (created("Lines").flatMap(_.directions).map(_.length) must beSome(1999))
      }
    }

    "ignore a distributed round's posted texts entirely, an over-limit direction and a wrong deadline too: the rest saved, no refusal [A-32]" in {
      // a stale or crafted form: its texts are on Jurors and voting now, neither checked nor saved by the round form
      testDbApp { app =>
        val f = fixture()
        Round.setDetails(f.binary.getId, Some("Kept"), Some("Kept note"), Some(LocalDate.of(2026, 12, 1)))
        val kept = stored(f.binary)
        val posted = save(app, Some(f.admin), Some(f.binary), f.contest.getId,
          (Seq("name" -> "Selection renamed") ++ details("x" * 2001, "y" * 2001, "next week")): _*)
        val code = status(posted)
        val early = status(save(app, Some(f.admin), Some(f.binary), f.contest.getId,
          (Seq("name" -> "Selection again") ++ details("Short", "", "1999-12-31")): _*))
        (code === SEE_OTHER) and (flash(posted).get("error") must beNone) and (early === SEE_OTHER) and
          (roundDao.findById(f.binary.getId).flatMap(_.name) must beSome("Selection again")) and
          (stored(f.binary) === kept) and
          (changedFields(f, f.binary) must contain("name")) and
          (changedFields(f, f.binary) must not(containAnyOf(TextFields)))
      }
    }

    "warn, the rest saved, when a distributed round's form posts texts other than the stored ones, on the page it lands on; not when they are the stored ones or none are posted" in {
      testDbApp { app =>
        val f = fixture()
        Round.setDetails(f.binary.getId, Some("Kept"), Some("Kept note"), Some(LocalDate.of(2026, 12, 1)))
        val kept = stored(f.binary)
        val warning = "The directions, coordinator note and deadline of round 1 were not changed here: " +
          "they are changed on Jurors and voting."
        def saved(name: String, extra: (String, String)*) = {
          val result = save(app, Some(f.admin), Some(f.binary), f.contest.getId, (Seq("name" -> name) ++ extra): _*)
          (status(result), flash(result).get(RoundController.WarningFlash), redirectLocation(result), flash(result))
        }
        def landing(location: Option[String], flashed: play.api.mvc.Flash) = {
          val result = route(app, signedIn(FakeRequest(GET, location.get), f.admin, f.contest.getId)
            .withFlash(flashed.data.toSeq: _*).withCSRFToken).get
          (status(result), Option(Jsoup.parse(contentAsString(result)).getElementById("flash-warning")).map(_.text))
        }
        val changed = saved("Changed texts", details("Other", "Kept note", "2026-12-01"): _*)
        val renamed = roundDao.findById(f.binary.getId).flatMap(_.name)
        val fromInfo = saved("From info", (details("Kept", "", "2026-12-01") :+ ("from" -> "info")): _*)
        val fromJurors = saved("From jurors", (details("Kept", "Kept note", "") :+ ("from" -> "jurors")): _*)
        // the stored texts posted back, spaces and a line break as typed; no texts posted
        val same = saved("Same", details(" Kept\r\n", "Kept note", "2026-12-01"): _*)
        val none = saved("None")
        (changed._1 === SEE_OTHER) and (changed._2 must beSome(warning)) and (renamed must beSome("Changed texts")) and
          (landing(changed._3, changed._4) === ((OK, Some(warning)))) and
          // a save lands on File rules whatever `from` it posts (design D, step 5, question B7)
          (fromInfo._3 must beSome(startWith(s"/admin/rounds/${f.binary.getId}/rules"))) and
          (landing(fromInfo._3, fromInfo._4) === ((OK, Some(warning)))) and
          (fromJurors._3 must beSome(startWith(s"/admin/rounds/${f.binary.getId}/rules"))) and
          (landing(fromJurors._3, fromJurors._4) === ((OK, Some(warning)))) and
          (same._1 === SEE_OTHER) and (same._2 must beNone) and (none._1 === SEE_OTHER) and (none._2 must beNone) and
          (roundDao.findById(f.binary.getId).flatMap(_.name) must beSome("None")) and (stored(f.binary) === kept)
      }
    }

    "be refused, the round unchanged, to another contest's admin, an organizer, a juror, an inactive membership and the signed out [A-32]" in {
      // the round form's own refusals: the name posted with the texts is not saved, and nothing is logged (a given-out
      // round's texts are never saved by this form; the texts' own POST refuses the same users, RoundJurorsPageSpec)
      testDbApp { app =>
        val f = fixture()
        val body = Seq("name" -> "Changed") ++ details("Changed", "Changed", "2026-12-24")
        val refused = Seq(f.adminB, f.organizer, f.juror, f.inactive).map(u =>
          status(save(app, Some(u), Some(f.binary), f.contest.getId, body: _*)))
        // another contest's admin posting their own contest with this round
        val otherContest = status(save(app, Some(f.adminB), Some(f.binary), f.adminB.currentContest.get, body: _*))
        val signedOut = save(app, None, Some(f.binary), f.contest.getId, body: _*)
        (refused === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (otherContest === FORBIDDEN) and
          (status(signedOut) === SEE_OTHER) and (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (roundDao.findById(f.binary.getId).flatMap(_.name) must beSome("Selection")) and
          (entries(f, f.binary) must beEmpty)
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        val f = fixture()
        val csrf = token(app)
        def send(extra: (String, String)*) = route(app, FakeRequest(POST, "/admin/rounds/save")
          .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
          .withSession(Secured.UserName -> f.admin.email, Secured.CurrentContestId -> f.contest.getId.toString,
            "csrfToken" -> csrf)
          .withFormUrlEncodedBody(form(Some(f.binary), f.contest.getId,
            (Seq("name" -> "With token") ++ details("With token", "", "2026-12-15") ++ extra): _*): _*)).get
        def name = roundDao.findById(f.binary.getId).flatMap(_.name)
        val missing = status(send())
        val forged = status(send("csrfToken" -> "forged"))
        val unchanged = (name, stored(f.binary))
        // a distributed round's texts aren't the form's any more: its name tells the save that was done
        (missing === FORBIDDEN) and (forged === FORBIDDEN) and (unchanged === ((Some("Selection"), (None, None, None)))) and
          (status(send("csrfToken" -> csrf)) === SEE_OTHER) and (name must beSome("With token"))
      }
    }
  }

  "a round's directions, coordinator note and deadline" should {

    "be shown to its juror where they vote, without the coordinator note [J-39]" in {
      testDbApp { app =>
        val f = fixture()
        Seq(f.binary, f.rated).foreach(r =>
          Round.setDetails(r.getId, Some("Look closely.\nTake your time."), Some("Organisers only"), Some(LocalDate.of(2026, 12, 15))))
        val binary = page(app, f.juror, s"/gallery/round/${f.binary.getId}/user/${f.juror.getId}/page/1", f.contest.getId)
        val rated = page(app, f.juror, s"/gallery/round/${f.rated.getId}/user/${f.juror.getId}/page/1", f.contest.getId)
        val large = page(app, f.juror, s"/large/round/${f.binary.getId}/user/${f.juror.getId}/pageid/1", f.contest.getId)
        forall(Seq(binary, rated, large)) { doc =>
          directions(doc) and
            (doc.select("#round-directions-dialog #round-directions").text === "Look closely. Take your time.") and
            (doc.getElementById("round-directions").wholeText === "Look closely.\nTake your time.") and
            (doc.select("#round-directions-dialog #round-deadline time").attr("datetime") === "2026-12-15") and
            (doc.select("#round-directions-dialog #round-deadline").text must contain("for information")) and
            (doc.getElementById("round-directions-title").text === "Directions for jurors") and
            (doc.getElementById("round-coordinator-note") must beNull) and
            (doc.outerHtml must not(contain("Organisers only")))
        } and
          // in the navbar of the galleries, before the help link; in the large view's row of buttons
          (binary.select("nav .wlx-nav-help > li#nav-directions + li#nav-help").size === 1) and
          (rated.select("nav .wlx-nav-help > li#nav-directions > #round-directions-button").size === 1) and
          (large.select(".large-nav > #round-directions-button").size === 1) and
          (large.select(".large-nav > #round-directions-button").hasClass("btn") must beTrue)
      }
    }

    "show the coordinator note to the contest's organizers and admins [O-09]" in {
      testDbApp { app =>
        val f = fixture()
        Round.setDetails(f.binary.getId, Some("Look closely."), Some("Organisers only"), Some(LocalDate.of(2026, 12, 15)))
        val stat = page(app, f.organizer, s"/roundstat/${f.binary.getId}", f.contest.getId)
        val review = page(app, f.organizer, s"/admin/rounds/${f.binary.getId}/files", f.contest.getId)
        val gallery = page(app, f.organizer, s"/gallery/round/${f.binary.getId}/user/0/page/1", f.contest.getId)
        val rounds = page(app, f.admin, s"/admin/rounds?contestId=${f.contest.getId}", f.contest.getId)
        forall(Seq(stat, review, gallery)) { doc =>
          (doc.select("#round-coordinator-note").text === "Organisers only") and
            (doc.select("#round-directions").text === "Look closely.") and
            (doc.select("#round-deadline time").text === "2026-12-15")
        } and directions(gallery) and
          // the statistics and review pages keep the details in place, with no button
          forall(Seq(stat, review)) { doc =>
            (doc.select("#round-details details.round-directions[open]").size === 1) and
              (doc.getElementById("round-directions-button") must beNull) and (doc.select("dialog").size === 0)
          } and (rounds.select(s".round-deadline[data-round=${f.binary.getId}] time").text === "2026-12-15") and
          (rounds.select(s".round-deadline[data-round=${f.rated.getId}]").size === 0)
      }
    }

    "show only what a round has, and nothing for a round without them" in {
      testDbApp { app =>
        val f = fixture()
        Round.setDetails(f.rated.getId, None, None, Some(LocalDate.of(2026, 12, 15)))
        val none = page(app, f.juror, s"/gallery/round/${f.binary.getId}/user/${f.juror.getId}/page/1", f.contest.getId)
        val noneLarge = page(app, f.juror, s"/large/round/${f.binary.getId}/user/${f.juror.getId}/pageid/1", f.contest.getId)
        val deadlineOnly = page(app, f.juror, s"/gallery/round/${f.rated.getId}/user/${f.juror.getId}/page/1", f.contest.getId)
        val deadlineLarge = page(app, f.juror, s"/large/round/${f.rated.getId}/user/${f.juror.getId}/pageid/1", f.contest.getId)
        Round.setDetails(f.rated.getId, Some("Look closely."), None, None)
        val directionsLarge = page(app, f.juror, s"/large/round/${f.rated.getId}/user/${f.juror.getId}/pageid/1", f.contest.getId)
        def title(doc: Document) = doc.getElementById("round-directions-title").text
        noDirections(none) and noDirections(noneLarge) and directions(deadlineOnly) and directions(deadlineLarge) and
          directions(directionsLarge) and
          (deadlineOnly.select("#round-directions-dialog #round-deadline").size === 1) and
          (deadlineOnly.getElementById("round-directions") must beNull) and
          // the dialog headed by what it has
          (title(deadlineOnly) === "About this round") and (title(deadlineLarge) === "About this round") and
          (title(directionsLarge) === "Directions for jurors") and
          (deadlineOnly.select("noscript summary").text === "About this round")
      }
    }

    "be shown in a rated round's by-rate gallery, its note to an organizer only [J-39] [O-09]" in {
      testDbApp { app =>
        val f = fixture()
        Round.setDetails(f.rated.getId, Some("Rate the photo."), Some("Organisers only"), Some(LocalDate.of(2026, 12, 15)))
        val juror = page(app, f.juror, s"/byrate/round/${f.rated.getId}/user/${f.juror.getId}/page/1", f.contest.getId)
        val organizer = page(app, f.organizer, s"/byrate/round/${f.rated.getId}/user/0/page/1", f.contest.getId)
        (juror.select("#round-directions").text === "Rate the photo.") and
          (juror.select("#round-deadline time").text === "2026-12-15") and
          (juror.getElementById("round-coordinator-note") must beNull) and
          (juror.outerHtml must not(contain("Organisers only"))) and
          (organizer.select("#round-directions").text === "Rate the photo.") and
          (organizer.select("#round-coordinator-note").text === "Organisers only")
      }
    }

    "show the coordinator note to an organizer in the large view [O-09]" in {
      testDbApp { app =>
        val f = fixture()
        Round.setDetails(f.binary.getId, None, Some("Organisers only"), None)
        val organizer = page(app, f.organizer, s"/large/round/${f.binary.getId}/user/0/pageid/1", f.contest.getId)
        val juror = page(app, f.juror, s"/large/round/${f.binary.getId}/user/${f.juror.getId}/pageid/1", f.contest.getId)
        (organizer.select("#round-directions-dialog #round-coordinator-note").text === "Organisers only") and
          (organizer.select("#round-directions-dialog #round-coordinator-note-label").text ===
            "Coordinator note (not shown to jurors)") and
          (organizer.getElementById("round-directions-title").text === "About this round") and directions(organizer) and
          // a note alone is nothing to show a juror: no button
          noDirections(juror) and (juror.outerHtml must not(contain("Organisers only")))
      }
    }

    "be saved and shown in a criteria round [A-32] [J-39]" in {
      testDbApp { app =>
        val f = fixture()
        val criteria = roundDao.create(Round(None, 3, Some("Criteria"), f.contest.getId, active = true,
          rates = Round.ratesById(5), criterionIds = Seq(6L, 7L)))
        criteria.addUsers(Seq(RoundUser(criteria.getId, f.juror.getId, "jury", active = true)))
        selectionDao.batchInsert((1L to 2L).map(id => Vote(Image(id, s"File:Image$id.jpg", None, None, 640, 480,
          Some(s"12-345-$id")), f.juror, criteria, 0)))
        val code = status(saveTexts(app, f.admin, criteria, f.contest.getId, "Rate each criterion.", "Two criteria",
          "2026-12-20"))
        val gallery = page(app, f.juror, s"/gallery/round/${criteria.getId}/user/${f.juror.getId}/page/1", f.contest.getId)
        val large = page(app, f.juror, s"/large/round/${criteria.getId}/user/${f.juror.getId}/pageid/1", f.contest.getId)
        (code === SEE_OTHER) and (RoundCriterion.idsOf(criteria.getId) === Seq(6L, 7L)) and
          (stored(criteria) === ((Some("Rate each criterion."), Some("Two criteria"), Some(LocalDate.of(2026, 12, 20))))) and
          (gallery.select("#round-directions").text === "Rate each criterion.") and
          (large.select("#round-directions-dialog #round-directions").text === "Rate each criterion.") and
          (gallery.getElementById("round-coordinator-note") must beNull)
      }
    }

    "have a Directions button only with something to show the viewer, its note only to the organisers [J-39] [O-09]" in {
      testDbApp { app =>
        val f = fixture()
        def gallery(viewer: User, asUser: Long) =
          page(app, viewer, s"/gallery/round/${f.binary.getId}/user/$asUser/page/1", f.contest.getId)
        def large(viewer: User, asUser: Long) =
          page(app, viewer, s"/large/round/${f.binary.getId}/user/$asUser/pageid/1", f.contest.getId)
        def version(doc: Document) = doc.getElementById("round-directions-button").attr("data-directions-version")
        // a note only: for the organisers, not the juror
        Round.setDetails(f.binary.getId, None, Some("Organisers only"), None)
        val noteJuror = Seq(gallery(f.juror, f.juror.getId), large(f.juror, f.juror.getId))
        val noteOrganizer = Seq(gallery(f.organizer, 0), large(f.organizer, 0), gallery(f.admin, 0))
        // directions: for everyone; the note to the organisers beside them
        Round.setDetails(f.binary.getId, Some("Look closely."), Some("Organisers only"), None)
        val juror1 = gallery(f.juror, f.juror.getId)
        val organizer1 = gallery(f.organizer, 0)
        // another note: the juror's version is the same, the organizer's changes
        Round.setDetails(f.binary.getId, Some("Look closely."), Some("Another note"), None)
        val juror2 = gallery(f.juror, f.juror.getId)
        val organizer2 = gallery(f.organizer, 0)
        // other directions: both change
        Round.setDetails(f.binary.getId, Some("Look again."), Some("Another note"), None)
        val juror3 = large(f.juror, f.juror.getId)
        forall(noteJuror)(noDirections) and
          forall(noteJuror)(doc => doc.outerHtml must not(contain("Organisers only"))) and
          forall(noteOrganizer)(doc => directions(doc) and
            (doc.select("#round-directions-dialog #round-coordinator-note").text === "Organisers only")) and
          directions(juror1) and (juror1.getElementById("round-coordinator-note") must beNull) and
          (organizer1.select("#round-directions-dialog #round-coordinator-note").text === "Organisers only") and
          (version(juror1) must beMatching("[0-9a-f]{8}")) and (version(juror2) === version(juror1)) and
          (version(organizer1) !== version(juror1)) and (version(organizer2) !== version(organizer1)) and
          (version(juror3) !== version(juror1)) and
          (juror1.getElementById("round-directions-button").attr("data-directions-round") === f.binary.getId.toString) and
          // the unread mark's storage per account: the viewer's own id
          (juror1.getElementById("round-directions-button").attr("data-directions-account") === f.juror.getId.toString) and
          (organizer1.getElementById("round-directions-button").attr("data-directions-account") === f.organizer.getId.toString)
      }
    }

    "be plain text: markup shown as typed, never run" in {
      testDbApp { app =>
        val f = fixture()
        val hostile = "<script>alert(1)</script> <b>bold</b> **md**"
        status(saveTexts(app, f.admin, f.binary, f.contest.getId, hostile, hostile, "")) must_== SEE_OTHER
        val gallery = contentAsString(get(app, f.juror, s"/gallery/round/${f.binary.getId}/user/${f.juror.getId}/page/1",
          f.contest.getId))
        val stat = contentAsString(get(app, f.organizer, s"/roundstat/${f.binary.getId}", f.contest.getId))
        forall(Seq(gallery, stat)) { html =>
          val doc = Jsoup.parse(html)
          (doc.select("#round-directions").text === hostile) and
            (doc.select("#round-directions script, #round-directions b, #round-coordinator-note script").size === 0) and
            (html must not(contain("<script>alert(1)"))) and
            (html must contain("&lt;script&gt;alert(1)&lt;/script&gt;"))
        } and (Jsoup.parse(stat).select("#round-coordinator-note").text === hostile)
      }
    }
  }
}
