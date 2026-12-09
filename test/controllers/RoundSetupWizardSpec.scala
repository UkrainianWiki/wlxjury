package controllers

import db.scalikejdbc._
import org.intracer.wmua.{AverageRule, ContestJury, Image}
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.Application
import play.api.libs.json.{JsObject, Json}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.TestRoundServices
import services.distribution.RoundDistributionHandler

import java.time.LocalDate
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A round's setup steps, each owning its settings (docs/plans/2026-12-02-setup-wizard-steps.md, D1–D4):
  *  - the round form of a round being set up (a new round, one held in review) is step 1, "Which files": its name,
  *    track, source, filters, upload dates, conflicts and extra files only; no texts for the jurors, no rating, no
  *    jurors, no step-3 box nor Distribute, no "Distribute new files", no local image cache. Saved as rendered, it
  *    keeps what it doesn't show (the texts, the rating, the file score, the worst mark). Back at step 1 of a round
  *    at step 3, the header's numbered tabs mark the page and the passed steps, and a line says what saving does;
  *  - a distributed round's form is the full form (D4);
  *  - the jurors form (step 3) has the texts for the jurors, filled from the round, with the round form's limits and
  *    help; Distribute saves them in its transaction, in the round's change log; a text it refuses, or a refused
  *    Distribute, shows the form again with the texts as typed, saving and distributing nothing; refused, unchanged,
  *    to another contest's admin, an organizer, a juror, an inactive membership and the signed out;
  *  - Round info links the texts and the rating of a round being set up to its jurors form (once it may distribute),
  *    its name and files to the form.
  */
class RoundSetupWizardSpec extends PlaySpecification with PlayTestDb {

  sequential

  /** A contest with 4 files in its category, two jurors, an organizer, an admin, another contest's admin and an
    * inactive membership of an admin of the other contest.
    */
  private def setUp(): ContestJury = {
    otherContest = None
    val contest = contestDao.create(None, "WLM", 2026, "Ukraine")
    val other = contestDao.create(None, "WLM", 2026, "Nepal")
    otherContest = other.id
    TestDb.setSource(contest.getId, Some("Category:WLM images"))
    val imgs = (1L to 4L).map(i => Image(i, s"File:Image$i.jpg", None, None, 1000, 800, Some(s"80-361-000$i")))
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contest.getId).get.categoryId.get, imgs)
    def member(email: String, role: String, c: ContestJury = contest) =
      User.create(User(email, email, None, Set(role), Some(services.PasswordHasher.default.hash("secret")), c.id))
    Seq("juror1", "juror2").foreach(j => member(s"$j@example.com", "jury"))
    member("organizer@example.com", "organizer")
    member("admin@example.com", "admin")
    member("other-admin@example.com", "admin", other)
    val inactive = member("inactive@example.com", "admin", other)
    UserContestJdbc.createMembership(inactive.getId, contest.getId, User.NO_ROLE)
    contestDao.findById(contest.getId).get
  }

  /** The other contest of [[setUp]]'s, whose admin posts it. */
  private var otherContest: Option[Long] = None

  private def user(email: String) = User.findByEmail(email).head
  private def jurorIds = Seq("juror1", "juror2").flatMap(j => User.findByEmail(s"$j@example.com").flatMap(_.id))

  /** A round held in review, its files matched (its fill runs inline), no juror: step 3 of its setup. Its source
    * all contest files, chosen as the form chooses it.
    */
  private def inReview(contest: ContestJury): Round = {
    val r = Round(None, 0, Some("Semi"), contest.getId, active = true)
    roundDao.findById(TestRoundServices.roundService().submit(r, Nil, None, createdBy = user("admin@example.com").id,
      review = true, explicitSource = Some("all")).round.getId).get
  }

  /** A round open to its jurors: held in review, then distributed to both jurors. */
  private def distributed(contest: ContestJury): Round = {
    val r = inReview(contest)
    TestRoundServices.roundService().distributeReviewed(r.getId, user("admin@example.com").id, jurors = Some(jurorIds))
    roundDao.findById(r.getId).get
  }

  /** A re-apply of `r`'s filters running (its files being matched again), never run here. */
  private def matching(contest: ContestJury, r: Round): Long =
    DB.autoCommit { implicit s =>
      services.jobs.JobJdbc.insert(services.jobs.NewJob(RoundDistributionHandler.Kind, contest.id,
        Some(RoundDistributionHandler.SubjectType), r.id, Some(RoundDistributionHandler.dedupeKey(r.getId)),
        params = Json.obj("mode" -> RoundDistributionHandler.Mode.Fill, "fromReview" -> true, "reapply" -> true)),
        owner = Some("spec"))
    }

  private def request(method: String, email: Option[String], contest: Long, path: String, body: Seq[(String, String)]) = {
    val r = FakeRequest(method, path).withFormUrlEncodedBody(body: _*)
    email.fold(r)(e => r.withSession(Secured.UserName -> e, Secured.CurrentContestId -> contest.toString)).withCSRFToken
  }

  private def get(app: Application, email: String, contest: ContestJury, path: String): Future[Result] =
    route(app, request(GET, Some(email), contest.getId, path, Nil)).get

  private def page(app: Application, email: String, contest: ContestJury, path: String): Document = {
    val result = get(app, email, contest, path)
    status(result) aka path must_== OK
    Jsoup.parse(contentAsString(result))
  }

  private def post(app: Application, email: Option[String], contest: Long, path: String,
      body: Seq[(String, String)]): Future[Result] =
    route(app, request(POST, email, contest, path, body)).get

  /** What a browser posts of `form` as rendered: its enabled named controls, a checkbox or radio when checked, a
    * select's selected options (a single one's first without), a textarea's text; no CSRF token (the request has its
    * own).
    */
  private def posted(form: Element): Seq[(String, String)] =
    form.select("input[name], select[name], textarea[name]").asScala.toSeq.filterNot(_.hasAttr("disabled")).flatMap { e =>
      val name = e.attr("name")
      e.tagName match {
        case "select" =>
          val selected = e.select("option[selected]").asScala.toSeq
          (if (selected.isEmpty && !e.hasAttr("multiple")) Option(e.selectFirst("option")).toSeq else selected)
            .map(o => name -> o.attr("value"))
        case "textarea" => Seq(name -> e.`val`())
        case _ => e.attr("type") match {
          case "checkbox" | "radio" => if (e.hasAttr("checked")) Seq(name -> (if (e.hasAttr("value")) e.attr("value") else "on")) else Nil
          case "file" | "submit" | "button" => Nil
          case _ => Seq(name -> e.attr("value"))
        }
      }
    }.filterNot(_._1 == "csrfToken")

  /** `body` with `changes` in place of the fields of the same names. */
  private def replaced(body: Seq[(String, String)], changes: (String, String)*): Seq[(String, String)] =
    body.filterNot(f => changes.exists(_._1 == f._1)) ++ changes

  private def formPath(contest: ContestJury, r: Option[Round]) =
    r.fold(s"/admin/rounds/new?contestId=${contest.getId}")(x => s"/admin/rounds/${x.getId}/rules")
  private def jurorsPath(r: Round) = s"/admin/rounds/${r.getId}/jurors"
  private def distributePath(r: Round) = s"/admin/rounds/${r.getId}/distribute"

  /** The round header's numbered tabs (design D, step 3): (step, current, done, linked to, without the query). */
  private def steps(doc: Document): Seq[(String, Boolean, Boolean, Option[String])] =
    doc.select("#round-header-menu li[data-step]").asScala.toSeq.map { li =>
      (li.attr("data-step"), li.select("[aria-current=step]").size == 1, li.hasClass("wlx-setup-done"),
        Option(li.selectFirst("a")).map(_.attr("href").takeWhile(_ != '?')))
    }

  /** The settings of step 3 and of a distributed round, none of which a round being set up's form has. */
  private val NotStep1 = Seq("[name=directions]", "[name=coordinatorNote]", "[name=deadline]", "[name=detailsShown]",
    "select[name=voteType]", "select[name=averageRule]", "select[name=distribution]", "select[name=criteria[0]]",
    "input[type=checkbox][name=worstMark]", "[name=newImages]", "[name=topUpWaiting]",
    "#round-criteria", "#round-worst-mark", "#round-stat-table", "#count-new-files", "#round-next-step",
    "#round-next-distribute", "#round-setup-state", "#round-cache-status")

  /** A stored round's settings that its step-1 form doesn't post at all, so that its save keeps them (a new round's
    * form posts its prefilled ones hidden).
    */
  private val NotPosted = Seq("[name=averageRule]", "[name=worstMark]", "[name=worstMarkShown]", "[name=criteriaShown]")

  private def absent(doc: Document, selectors: Seq[String]) =
    selectors.filter(s => doc.select(s).size > 0) must beEmpty

  private def stored(r: Round) = {
    val s = roundDao.findById(r.getId).get
    (s.directions, s.coordinatorNote, s.deadline)
  }

  private def entries(contest: ContestJury, r: Round): Seq[ContestChange] =
    ContestChangeJdbc.findByRound(contest.getId, r.getId, 50, ContestChangeJdbc.RoundSettingKinds)

  "the round form of a round being set up" should {

    "have step 1's settings only, for a new round and a round held in review (D1)" in {
      testDbApp { app =>
        val contest = setUp()
        val held = inReview(contest)
        val newForm = page(app, "admin@example.com", contest, formPath(contest, None))
        val form = page(app, "admin@example.com", contest, formPath(contest, Some(held)))
        def step1(doc: Document) =
          Seq("input[name=name]", "input[name=trackLabel]", "[name=sourceMode]", "[name=excludeCoi]", "[name=uploadRule]",
            "textarea[name=fileList]").filter(s => doc.select(s).isEmpty) must beEmpty
        step1(newForm) and step1(form) and absent(newForm, NotStep1) and absent(form, NotStep1 ++ NotPosted) and
          // the rating posted hidden, as stored (a save keeps it)
          (form.select("input[type=hidden][name=voteType]").size === 1) and
          // the header's numbered tabs (design D, step 3) mark the page (step 1), the steps the round has passed;
          // step 3 linked, its Distribute allowed; no step bar
          (steps(form) === Seq(("1", true, true, None), ("2", false, true, Some(s"/admin/rounds/${held.getId}/files")),
            ("3", false, false, Some(jurorsPath(held))))) and
          (form.select("#round-header-menu [aria-current]").size === 1) and (form.select("#round-setup-steps").size === 0) and
          // what saving does, back at step 1 (D3); not on a new round's form
          (form.select("#round-setup-again").text ===
            "Saving finds the round’s files again; you then check them at step 2.") and
          (newForm.select("#round-setup-again").size === 0) and
          (form.select("#round-form [type=submit]").attr("value") === "Re-apply filters") and
          // its conflicts of interest (step 1's) still linked
          (form.select(s"a[href='/admin/rounds/${held.getId}/files?tab=dq#coi']").size === 1)
      }
    }

    "while its files are being found again, still be step 1's, without the line about saving" in {
      testDbApp { app =>
        val contest = setUp()
        val held = inReview(contest)
        matching(contest, held)
        val form = page(app, "admin@example.com", contest, formPath(contest, Some(held)))
        absent(form, NotStep1) and (form.select("#round-setup-again").size === 0) and
          // the header's state: step 2, its files being found (design D, step 3)
          (form.select("#round-header-state").text === "Setting up – step 2 of 3: check the files")
      }
    }

    "save as rendered, keeping the texts, the rating, the file score and the worst mark it doesn't show" in {
      testDbApp { app =>
        val contest = setUp()
        val held = inReview(contest)
        Round.setDetails(held.getId, Some("Look closely."), Some("Held for review"), Some(LocalDate.of(2026, 12, 20)))
        DB.localTx { implicit s =>
          Round.updateRates(held.getId, Round.ratesById(5))
          Round.updateRound(held.getId, held.copy(averageRule = AverageRule.Sum, worstMark = true))
        }
        val before = roundDao.findById(held.getId).get
        val form = page(app, "admin@example.com", contest, formPath(contest, Some(held))).selectFirst("#round-form")
        val result = post(app, Some("admin@example.com"), contest.getId, form.attr("action"),
          replaced(posted(form), "name" -> "Semi renamed"))
        // the save done before anything is read
        val code = status(result)
        val after = roundDao.findById(held.getId).get
        (code === SEE_OTHER) and (redirectLocation(result) must beSome(s"/admin/rounds/${held.getId}/files")) and
          (after.name must beSome("Semi renamed")) and
          (stored(held) === ((Some("Look closely."), Some("Held for review"), Some(LocalDate.of(2026, 12, 20))))) and
          (after.rates === before.rates) and (after.rates.id === 5) and (after.averageRule === AverageRule.Sum) and
          (after.worstMark must beTrue) and (after.inReview must beTrue)
      }
    }
  }

  "a new round's upload-date rule (design D §9, 11)" should {

    val may = (LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31))
    def withDates(contest: ContestJury): Unit = {
      ContestJuryJdbc.setUploadPeriod(contest.getId, Some(may._1), Some(may._2), "Europe/Kyiv")
      // every file first uploaded in the dates: no lookup on Commons (the tests are anonymous to it)
      DB.autoCommit(implicit s => sql"""UPDATE images SET first_upload_ms = ${java.time.Instant.parse("2026-05-10T12:00:00Z").toEpochMilli},
        first_upload_checked = TRUE""".update(): Unit)
    }
    def checked(doc: Document): Seq[String] =
      doc.select("#round-form input[type=radio][name=uploadRule][checked]").asScala.map(_.attr("value")).toSeq
    val noCommons = play.api.inject.bind[services.imports.CommonsSource].toInstance(TestRoundServices.emptyCommons)

    "start at the contest's upload dates where it has them, at no date rule where it has none, also with a top N asked [A-34]" in {
      testDbAppWith(noCommons) { app =>
        val contest = setUp()
        val without = page(app, "admin@example.com", contest, formPath(contest, None))
        withDates(contest)
        val dated = page(app, "admin@example.com", contest, formPath(contest, None))
        val topN = page(app, "admin@example.com", contest, formPath(contest, None) + "&topImages=10")
        (checked(without) === Seq("none")) and (checked(dated) === Seq("contest")) and (checked(topN) === Seq("contest"))
      }
    }

    "keep what was posted when the form comes back refused, and save the contest's dates for a round from previous rounds" in {
      testDbAppWith(noCommons) { app =>
        val contest = setUp()
        val previous = distributed(contest)
        withDates(contest)
        val form = page(app, "admin@example.com", contest, formPath(contest, None)).selectFirst("#round-form")
        val tooLong = "x" * (Round.TrackMaxLength + 1)
        def refused(changes: (String, String)*) = {
          val res = post(app, Some("admin@example.com"), contest.getId, form.attr("action"),
            replaced(posted(form), (changes :+ ("trackLabel" -> tooLong)): _*))
          (status(res), checked(Jsoup.parse(contentAsString(res))))
        }
        val none = refused("uploadRule" -> "none")
        val custom = refused("uploadRule" -> "custom", "uploadFirstDay" -> "2026-05-02", "uploadLastDay" -> "2026-05-03")
        val saved = post(app, Some("admin@example.com"), contest.getId, form.attr("action"), replaced(posted(form),
          "name" -> "From previous", "sourceMode" -> "previous", "previousRound[0]" -> previous.getId.toString))
        val code = status(saved)
        val round = Round.findByContest(contest.getId).find(_.name.contains("From previous"))
        (none === (BAD_REQUEST -> Seq("none"))) and (custom === (BAD_REQUEST -> Seq("custom"))) and
          (code === SEE_OTHER) and (round.flatMap(_.uploadWindow).map(w => (w.mode, w.firstDay, w.lastDay)) must
            beSome((org.intracer.wmua.UploadWindow.Contest, may._1, may._2)))
      }
    }

    "leave a saved round's rule as it is: none on its re-apply form and on File rules once given out" in {
      testDbAppWith(noCommons) { app =>
        val contest = setUp()
        val held = inReview(contest)
        val given = distributed(contest)
        withDates(contest)
        (checked(page(app, "admin@example.com", contest, formPath(contest, Some(held)))) === Seq("none")) and
          (page(app, "admin@example.com", contest, formPath(contest, Some(given)))
            .select("#round-rules-files form#round-form input[type=radio][name=uploadRule][checked]").asScala.map(_.attr("value")).toSeq ===
            Seq("none"))
      }
    }
  }

  "a distributed round's form" should {

    "be File rules, with its new files and image cache, and no step bar (D4); its texts, rating, jurors and jurors per file on Jurors and voting, no line about them (question B3)" in {
      testDbApp { app =>
        val contest = setUp()
        val open = distributed(contest)
        val form = page(app, "admin@example.com", contest, formPath(contest, Some(open)))
        (Seq("[name=newImages]", "#round-cache-status").filter(s => form.select(s).isEmpty) must beEmpty) and
          absent(form, Seq("#round-form-rating", "[name=distribution]", "#round-quorum-form-link", "#round-form-jurors-texts")) and
          absent(form, Seq("#round-setup-steps", "#round-setup-again", "#round-next-step", "[name=directions]",
            "[name=coordinatorNote]", "[name=deadline]", "[name=detailsShown]", "#round-stat-table", "#headingJurors",
            "[name=averageRule]", "[name=voteType]", "[name=worstMarkShown]"))
      }
    }
  }

  "the jurors form of a round being set up" should {

    "show the texts for the jurors, filled from the round, with the round form's limits and help (D2)" in {
      testDbApp { app =>
        val contest = setUp()
        val held = inReview(contest)
        Round.setDetails(held.getId, Some("Look closely."), Some("Held for review"), Some(LocalDate.of(2026, 12, 20)))
        val doc = page(app, "admin@example.com", contest, jurorsPath(held))
        val form = doc.selectFirst("#round-jurors-form")
        val deadline = form.selectFirst("input[name=deadline]")
        (form.selectFirst("textarea#directions").`val`() === "Look closely.") and
          (form.selectFirst("textarea#coordinatorNote").`val`() === "Held for review") and
          (deadline.attr("value") === "2026-12-20") and (deadline.attr("type") === "date") and
          (deadline.attr("min") === "2000-01-01") and (deadline.attr("max") === "2099-12-31") and
          (form.selectFirst("#directions").attr("maxlength") === "2000") and
          (form.selectFirst("#coordinatorNote").attr("maxlength") === "2000") and
          (form.select("input[type=hidden][name=detailsShown]").attr("value") === "true") and
          (form.select("#directions_field a[data-help-topic=round-directions]").size === 1) and
          (form.select("#coordinatorNote_field a[data-help-topic=coordinator-note]").size === 1) and
          (form.select("#deadline_field a[data-help-topic=round-deadline]").size === 1) and
          // before Distribute, in the form
          (form.select("#deadline_field ~ button[type=submit]").size === 1)
      }
    }

    "save them with Distribute, in the round's change log with who and the old and new values" in {
      testDbApp { app =>
        val contest = setUp()
        val held = inReview(contest)
        val form = page(app, "admin@example.com", contest, jurorsPath(held)).selectFirst("#round-jurors-form")
        val result = post(app, Some("admin@example.com"), contest.getId, form.attr("action"),
          replaced(posted(form), "directions" -> "Rate the photo,\r\nnot the monument.", "coordinatorNote" -> "Jury of two.",
            "deadline" -> "2027-01-15"))
        val code = status(result)
        val after = roundDao.findById(held.getId).get
        val entry = entries(contest, held).find(e => (e.detail \ "path").asOpt[String].contains(RoundChanges.Path.Jurors))
        val changed = entry.flatMap(e => (e.detail \ "changed").asOpt[JsObject]).getOrElse(JsObject.empty)
        (flash(result).get("error") must beNone) and (code === SEE_OTHER) and (after.inReview must beFalse) and
          (stored(held) === ((Some("Rate the photo,\nnot the monument."), Some("Jury of two."), Some(LocalDate.of(2027, 1, 15))))) and
          (entry.map(_.actorId) must beSome(user("admin@example.com").getId)) and
          (changed.keys.toSet must containAllOf(Seq("directions", "coordinatorNote", "deadline"))) and
          ((changed \ "deadline" \ "to").as[String] === "2027-01-15") and
          ((changed \ "directions" \ "from").toOption.map(_.toString) must beSome("null"))
      }
    }

    "list Distribute in the round's changes once, by who pressed it, the rating chosen there read as chosen" in {
      testDbApp { app =>
        val contest = setUp()
        val held = inReview(contest)
        val before = entries(contest, held).map(_.id).toSet
        val form = page(app, "admin@example.com", contest, jurorsPath(held)).selectFirst("#round-jurors-form")
        val result = post(app, Some("admin@example.com"), contest.getId, form.attr("action"),
          replaced(posted(form), "voteType" -> RatingChoice.Rated, "maxRate" -> "20"))
        val code = status(result)
        // every entry the Distribute wrote: one, of the jurors form's path, then its job's end (newest first)
        val written = entries(contest, held).filterNot(e => before(e.id))
        val lines = page(app, "admin@example.com", contest, s"/roundstat/${held.getId}")
          .select("#round-setting-changes li.round-setting-change").eachText().asScala.map(_.replaceFirst("^.* UTC — ", ""))
        (flash(result).get("error") must beNone) and (code === SEE_OTHER) and
          (roundDao.findById(held.getId).get.rates.id === 20) and
          (written.map(e => (e.kind, (e.detail \ "path").asOpt[String], e.actorId)) ===
            Seq((ContestChangeJdbc.RoundChanged, Some(RoundChanges.Path.DistributionEnd), user("admin@example.com").getId),
              (ContestChangeJdbc.RoundChanged, Some(RoundChanges.Path.Jurors), user("admin@example.com").getId))) and
          (lines.lift(1) must beSome(s"Round ${held.number}: distribution to its jurors started by admin@example.com: " +
            "Jurors: 2; Jurors per file: All jurors; Rating type: 1-20 rating; " +
            "File score: Average over the jurors who rated it; Worst mark: No"))
      }
    }

    "list a Distribute that changes no setting, stating the rating kept" in {
      testDbApp { app =>
        val contest = setUp()
        val held = inReview(contest)
        val before = entries(contest, held).map(_.id).toSet
        val form = page(app, "admin@example.com", contest, jurorsPath(held)).selectFirst("#round-jurors-form")
        val result = post(app, Some("admin@example.com"), contest.getId, form.attr("action"), posted(form))
        val code = status(result)
        val written = entries(contest, held).filterNot(e => before(e.id))
        val lines = page(app, "admin@example.com", contest, s"/roundstat/${held.getId}")
          .select("#round-setting-changes li.round-setting-change").eachText().asScala.map(_.replaceFirst("^.* UTC — ", ""))
        (flash(result).get("error") must beNone) and (code === SEE_OTHER) and
          // its job's end, newest first, then the Distribute's line
          (written.map(e => (e.detail \ "path").asOpt[String]) ===
            Seq(Some(RoundChanges.Path.DistributionEnd), Some(RoundChanges.Path.Jurors))) and
          (lines.lift(1) must beSome(s"Round ${held.number}: distribution to its jurors started by admin@example.com: " +
            "Jurors: 2; Jurors per file: All jurors; Rating type: Yes/No"))
      }
    }

    "refuse a text over the limit or a date out of range, shown as typed, saving and distributing nothing" in {
      testDbApp { app =>
        val contest = setUp()
        val held = inReview(contest)
        Round.setDetails(held.getId, Some("Kept"), None, None)
        val form = page(app, "admin@example.com", contest, jurorsPath(held)).selectFirst("#round-jurors-form")
        val long = post(app, Some("admin@example.com"), contest.getId, form.attr("action"),
          replaced(posted(form), "directions" -> ("x" * 2001), "coordinatorNote" -> "Typed note"))
        val longDoc = Jsoup.parse(contentAsString(long))
        val late = post(app, Some("admin@example.com"), contest.getId, form.attr("action"),
          replaced(posted(form), "deadline" -> "2100-01-01"))
        val lateDoc = Jsoup.parse(contentAsString(late))
        (status(long) === BAD_REQUEST) and
          (longDoc.selectFirst("#directions").`val`() === "x" * 2001) and
          (longDoc.selectFirst("#coordinatorNote").`val`() === "Typed note") and
          (longDoc.select("#directions_field .invalid-feedback").text must contain("2,000")) and
          (longDoc.select("#round-jurors-errors a[href=#directions_field]").size === 1) and
          (status(late) === BAD_REQUEST) and
          (lateDoc.select("#deadline_field .invalid-feedback").text must contain("2000-01-01")) and
          (lateDoc.selectFirst("#deadline").attr("value") === "2100-01-01") and
          (stored(held) === ((Some("Kept"), None, None))) and (roundDao.findById(held.getId).get.inReview must beTrue) and
          (User.distributionJurors(held.getId) must beEmpty)
      }
    }

    "keep the typed texts when Distribute is refused" in {
      testDbApp { app =>
        val contest = setUp()
        val held = inReview(contest)
        val form = page(app, "admin@example.com", contest, jurorsPath(held)).selectFirst("#round-jurors-form")
        // no juror chosen: refused by the service
        val result = post(app, Some("admin@example.com"), contest.getId, form.attr("action"),
          replaced(posted(form).filterNot(_._1.startsWith("jurors[")), "directions" -> "Typed directions"))
        val doc = Jsoup.parse(contentAsString(result))
        // nothing typed: back to the form as before, saying why
        val plain = post(app, Some("admin@example.com"), contest.getId, form.attr("action"),
          posted(form).filterNot(_._1.startsWith("jurors[")))
        (status(result) === BAD_REQUEST) and (doc.selectFirst("#directions").`val`() === "Typed directions") and
          (doc.select("#flash-error").text must not(beEmpty)) and
          (status(plain) === SEE_OTHER) and (redirectLocation(plain) must beSome(startWith(jurorsPath(held)))) and
          (stored(held) === ((None, None, None))) and (roundDao.findById(held.getId).get.inReview must beTrue)
      }
    }

    "be refused, unchanged, to another contest's admin, an organizer, a juror, an inactive membership and the signed out" in {
      testDbApp { app =>
        val contest = setUp()
        val held = inReview(contest)
        val body = Seq("jurorsShown" -> "true", "distribution" -> "0", "directions" -> "Changed", "coordinatorNote" -> "Changed",
          "deadline" -> "2026-12-24", "detailsShown" -> "true") ++
          jurorIds.zipWithIndex.map { case (id, i) => s"jurors[$i]" -> id.toString }
        val refused = Seq("other-admin@example.com", "organizer@example.com", "juror1@example.com", "inactive@example.com")
          .map(e => status(post(app, Some(e), contest.getId, distributePath(held), body)))
        val other = status(post(app, Some("other-admin@example.com"), otherContest.get, distributePath(held), body))
        val signedOut = post(app, None, contest.getId, distributePath(held), body)
        (refused === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (other === FORBIDDEN) and
          (status(signedOut) === SEE_OTHER) and (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (stored(held) === ((None, None, None))) and (roundDao.findById(held.getId).get.inReview must beTrue) and
          (entries(contest, held).filter(_.kind == ContestChangeJdbc.RoundChanged) must beEmpty)
      }
    }
  }

  "Round info" should {

    "be the round form at File rules for an admin since design D's step 5: its name and files there, a held round's texts and rating on its jurors form (step 3), a given-out round's texts on Jurors and voting, no line about them (question B3)" in {
      testDbApp { app =>
        val contest = setUp()
        val held = inReview(contest)
        val info = page(app, "admin@example.com", contest, s"/admin/rounds/${held.getId}/rules")
        val open = distributed(contest)
        val openInfo = page(app, "admin@example.com", contest, s"/admin/rounds/${open.getId}/rules")
        val jurors = page(app, "admin@example.com", contest, jurorsPath(held))
        (Seq("name_field", "sourceMode_field").map(id => Option(info.getElementById(id)).isDefined) === Seq(true, true)) and
          (info.select("#round-info").size === 0) and
          (Seq("directions_field", "voteType_field").map(id => Option(jurors.getElementById(id)).isDefined) === Seq(true, true)) and
          (openInfo.select("#round-form-texts-link").size === 0) and
          (page(app, "admin@example.com", contest, jurorsPath(open)).select("#round-jurors-texts").size === 1)
      }
    }
  }
}
