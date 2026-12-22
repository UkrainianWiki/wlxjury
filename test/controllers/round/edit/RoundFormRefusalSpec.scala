package controllers
package round.edit

import db.scalikejdbc._
import org.intracer.wmua.AverageRule
import org.intracer.wmua.{ContestJury, Image}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.i18n.{Lang, Messages, MessagesApi}
import play.api.libs.json.{JsObject, Json}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc.{AutoSession, DB, SQL}
import services.RoundService
import services.TestRoundServices
import services.distribution.{RoundDistributionHandler, RoundRebalanceHandler}
import services.jobs.{Job, JobJdbc, NewJob, Progress}
import services.series.{ContestSeries, SeriesAdmins}
import testkit.{AppDbSpec, LogCapture, RoundFormSource, RoundPhaseFixtures, Unique}
import testkit.{SerialGroup, TestData}

import java.time.Instant
import java.util.UUID
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.Future
import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext}
import scala.jdk.CollectionConverters._

/** The round form's refused saves, its saves and its resubmits (UI-path plan §0.5, §4 step 1;
  * problem-monitoring plan M-1), and the next step of a round being set up (#186, #184):
  *  - a refused save comes back through the GET's view (same mode, regions, re-apply, the round's
  *    jurors), every error in the summary at the top linking to its field and at its field, the
  *    section holding it open; logged once as `form_refused` with field names and message keys,
  *    never the values;
  *  - a token that already saved a round, posted or opened again: that round's Edit page with
  *    "Round N is saved. You can change its settings here.", no second round, `resubmit_dropped`
  *    logged (same or changed); the form's pages are `no-store`;
  *  - the confirmation on the review page it lands on and after an edit save, never "created";
  *  - the next step (matching, ready, no files) and Distribute allowed only when offered;
  *  - the rating type editable while the round is being set up (on its jurors form), locked once distributed;
  *  - an organizer, a juror and another contest's admin refused (403), nothing logged as a form.
  */
class RoundFormRefusalSpec extends AppDbSpec with RoundPhaseFixtures with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  private val Secret = "zq7-secret-value"

  /** A Ukrainian contest (its round form has the regions menu): files 1-4 small (0.8 Mpx), 5-8
    * large (6 Mpx) in its category, two jurors and a third outside every round, an organizer and an
    * admin; another contest with its own admin.
    */
  private def setUp(): PhaseContest =
    phaseContest(jurors = 3, adminJuror = false, root = false, other = Some("WLE" -> "Ukraine"))

  private def admin(implicit c: PhaseContest): User = c.admin

  /** A round held in review (its files matched, no juror), with `filters`. */
  private def inReview(contest: ContestJury, round: Round = null): Round = {
    val r = Option(round).getOrElse(Round(None, 0, Some("Semi"), contest.getId, active = true))
    roundDao.findById(TestRoundServices.roundService().submit(r, Nil, None, review = true).round.getId).get
  }

  private def request(method: String, email: String, path: String, body: Seq[(String, String)]) =
    FakeRequest(method, path).withFormUrlEncodedBody(RoundFormSource.withSource(body): _*)
      .withSession(Secured.UserName -> email).withCSRFToken

  private def get(app: Application, email: String, path: String): Future[Result] =
    route(app, request(GET, email, path, Nil)).get

  private def save(app: Application, email: String, body: (String, String)*): Future[Result] =
    route(app, request(POST, email, "/admin/rounds/save", body)).get

  /** The new-round form's fields, with `extra` replacing or adding. */
  private def newRound(contest: ContestJury, token: String, extra: (String, String)*): Seq[(String, String)] = {
    val base = Seq("number" -> "0", "name" -> "Final", "contest" -> contest.getId.toString, "roles" -> "jury",
      "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "submitToken" -> token)
    base.filterNot(f => extra.exists(_._1 == f._1)) ++ extra
  }

  /** An existing round's fields, its rating as the page posts it (the vote type and a rating's maximum), with `extra`
    * replacing or adding; an older page's `rates` in `extra` replaces both.
    */
  private def edit(r: Round, extra: (String, String)*): Seq[(String, String)] = {
    val base = Seq("id" -> r.getId.toString, "number" -> r.number.toString, "name" -> r.name.getOrElse(""),
      "contest" -> r.contestId.toString, "roles" -> "jury", "distribution" -> "0",
      "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all") ++ RatingChoice.fields(r.rates.id).toSeq
    val rating = if (extra.exists(_._1 == "rates")) Set("voteType", "maxRate") else Set.empty[String]
    // a round given out: a section's own form of File rules (task B5 of
    // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md), Name and track's unless `extra` names another
    val section = Option.when(Round.findById(r.getId).exists(RoundEditState.givenOut) && !extra.exists(_._1 == "section"))(
      "section" -> "name")
    base.filterNot(f => extra.exists(_._1 == f._1) || rating(f._1)) ++ section ++ extra
  }

  private def token() = UUID.randomUUID().toString

  private def doc(result: Future[Result]): Document = Jsoup.parse(contentAsString(result))

  /** The summary's lines: (the link's target, the line's text). */
  private def summary(page: Document): Seq[(String, String)] =
    page.select("#round-form-errors li").asScala.toSeq.map(li => li.select("a").attr("href") -> li.text)

  private def open(page: Document, collapse: String): Boolean = page.getElementById(collapse).hasClass("show")

  private def errorsLogged[T](f: => T): (T, Seq[String]) = LogCapture.everyThread.errors(f)

  private def supportLines[T](f: => T): (T, Seq[String]) = {
    val (result, lines) = LogCapture.everyThread("support.event")(f)
    (result, lines("support.event"))
  }

  "a refused new round's save" should {

    "offer explicit file sources with no choice selected" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val page = doc(get(app, c.admin.email, s"/admin/rounds/new?contestId=${contest.getId}"))
        val modes = page.select("input[name=sourceMode]")
        // R6b: "Commons category (all its files)" offered beside "Category within contest files"
        (modes.asScala.map(_.attr("value")).toSet === Set("all", "category", "commons_category", "previous",
          "list")) and
          (page.select("input[name=sourceMode][checked]").size === 0) and
          (page.select("input[name=sourceControlsShown][value=true]").size === 1) and
          (page.select("textarea[name=sourceFileList]").size === 1) and
          (page.select("button[name=sourceCheckUi]").size === 0) and
          // each choice's label its text alone (no template text around it)
          (page.select("label[for=source-mode-category]").text === "Category within contest files") and
          (page.select("label[for=source-mode-commons_category]").text === "Commons category (all its files)") and
          (page.select("label[for=source-mode-previous]").text === "Previous round(s)") and
          (page.select("label[for=source-mode-list]").text === "File list") and
          (page.select("label[for=source-mode-all]").text must beMatching("""All contest files \([\d,]+ files?\)"""))
      }
    }

    "store the explicit all-contest source when creating a round" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val saved = save(app, c.admin.email,
          newRound(contest, token(),
            "sourceControlsShown" -> "true", "sourceMode" -> "all"): _*)
        val result = status(saved)
        val source = {
          import scalikejdbc._
          sql"SELECT mode FROM round_source WHERE contest_id = ${contest.getId} AND round_id IS NOT NULL"
            .map(_.string(1)).list()
        }
        (result === SEE_OTHER) and (source === Seq("all"))
      }
    }

    "refuse source choices without their required inputs" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val previous = inReview(contest)
        val allWithPrevious = status(save(app, c.admin.email,
          newRound(contest, token(),
            "sourceControlsShown" -> "true", "sourceMode" -> "all", "previousRound[0]" -> previous.getId.toString): _*))
        val missingPrevious = status(save(app, c.admin.email,
          newRound(contest, token(),
            "sourceControlsShown" -> "true", "sourceMode" -> "previous"): _*))
        val missingCategory = status(save(app, c.admin.email,
          newRound(contest, token(),
            "sourceControlsShown" -> "true", "sourceMode" -> "category"): _*))
        val exclusionOnly = status(save(app, c.admin.email,
          newRound(contest, token(),
            "sourceControlsShown" -> "true", "sourceMode" -> "category", "excludeCategory" -> "Category:Absent"): _*))
        Seq(allWithPrevious, missingPrevious, missingCategory, exclusionOnly) === Seq.fill(4)(BAD_REQUEST)
      }
    }

    "refuse an empty explicit list source without creating a round" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val refused = save(app, c.admin.email,
          newRound(contest, token(),
            "sourceControlsShown" -> "true", "sourceMode" -> "list", "sourceFileList" -> ""): _*)
        val message = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))(
          "round.source.list.required"
        )
        (status(refused) === BAD_REQUEST) and (doc(refused).text must contain(message)) and
          (Round.findByContest(contest.getId) must beEmpty)
      }
    }

    "come back as the GET's form: its token, the regions menu, every error at the top and at its field, Media filtering open" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        // a round of the contest: the form has the previous rounds' fields (the top-N among them)
        val previous = inReview(contest)
        val formUrl = s"/admin/rounds/new?contestId=${contest.getId}"
        val form = doc(get(app, c.admin.email, formUrl))
        val t = token()
        // a top-N below 1 and a category that is no title: two field errors inside Media filtering
        val refused = save(app, c.admin.email,
          newRound(contest, t, "previousRound[0]" -> previous.getId.toString,
            "topImages" -> "0", "source" -> s"Category:<$Secret>"): _*)
        val page = doc(refused)
        val lines = summary(page)
        (status(refused) === BAD_REQUEST) and
          (header("Cache-Control", refused) must beSome("no-store")) and
          (form.select("#collapseImageFiltering.show").size === 0) and
          (open(page, "collapseImageFiltering") must beTrue) and
          // the same mode as the GET: a new round's, its regions menu, its token kept
          (page.select("h1").text === form.select("h1").text) and
          (page.select("select#regions").size === 1) and (form.select("select#regions").size === 1) and
          (page.select(s"""input[name=submitToken][value=$t]""").size === 1) and
          (page.getElementById("round-form").attr("data-resolve-url") must contain(s"submitToken=$t")) and
          // every error, linked to its field, and shown at the field
          (lines.map(_._1) must containTheSameElementsAs(Seq("#topImages_field", "#source_field"))) and
          (lines.map(_._2).mkString(" ") must contain("Only files in category: That is not a valid Commons")) and
          (page.select("#topImages_field .invalid-feedback").size === 1) and
          (page.select("#source_field .invalid-feedback").text must contain("not a valid Commons")) and
          (Round.findByContest(contest.getId).size === 1)
      }
    }

    "name a field the form doesn't show without a link to it" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        // no round yet: no previous rounds' fields, a crafted top-N's error listed by its label only
        val page = doc(save(app, c.admin.email, newRound(contest, token(), "topImages" -> "0"): _*))
        (summary(page) === Seq("" -> page.select("#round-form-errors li").text)) and
          (page.select("#round-form-errors li").text must startWith("Number of top files"))
      }
    }

    "keep the initial cut in the history URL without turning a refused edit into its new default" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val previous = inReview(contest)
        val t = token()
        val opened =
          doc(get(app, c.admin.email, s"/admin/rounds/new?contestId=${contest.getId}&topImages=2&submitToken=$t"))
        val form = opened.select("#round-form")
        val action = form.attr("action")
        val body = newRound(contest, t, "previousRound[0]" -> previous.getId.toString, "topImages" -> "3",
          "source" -> s"Category:<$Secret>")
        val refused = route(app, request(POST, c.admin.email, action, body)).get
        val refusedPage = doc(refused)
        val history = refusedPage.select("#round-form").attr("data-resolve-url")
        val reset = refusedPage.select("#round-form-reset")
        (form.attr("autocomplete") === "off") and
          (action must contain("topImages=2")) and (status(refused) === BAD_REQUEST) and
          (history must contain("topImages=2")) and (history must not(contain("topImages=3"))) and
          (opened.select("#round-form-reset").attr("data-reset-url") === form.attr("data-resolve-url")) and
          (reset.attr("type") === "button") and (reset.attr("data-reset-url") === history)
      }
    }

    "be logged once as form_refused, with field names and keys, never the values; a form-level error at its field" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val (refused, lines) = supportLines {
          val r = save(app, c.admin.email,
            newRound(contest, token(), "topImages" -> "0",
              "source" -> s"Category:<$Secret>"): _*)
          status(r)
          r
        }
        val (ruleRefused, ruleLines) = supportLines {
          val r = save(app, c.admin.email,
            newRound(contest, token(), "categoryCombine" -> "and",
              "excludeCategory" -> s"Category:$Secret"): _*)
          status(r)
          r
        }
        val (unreadable, unreadableLines) = supportLines {
          val r = save(app, c.admin.email,
            newRound(contest, token(),
              "fileList" -> s"https://example.org/$Secret"): _*)
          status(r)
          r
        }
        val refusedLine = lines.filter(_.startsWith("form_refused "))
        // the second category box without the first, and an "Add files" line that names no file: form-level errors,
        // each shown and logged at its field (RoundFormErrors.placed), its section open
        val (rulePage, unreadablePage) = (doc(ruleRefused), doc(unreadable))
        (status(refused) === BAD_REQUEST) and (refusedLine.size === 1) and
          (refusedLine.head must contain("form=round")) and
          (refusedLine.head must contain(s"contestId=${contest.getId}")) and
          (refusedLine.head must contain("roundId=new")) and
          (refusedLine.head must contain(s"accountId=${admin.getId}")) and
          (refusedLine.head must contain("status=400")) and
          (refusedLine.head must contain("fields=")) and (refusedLine.head must contain("topImages")) and
          (refusedLine.head must contain("source")) and
          (refusedLine.head must contain("error.wiki.title.invalid")) and
          (refusedLine.head must contain("error.min")) and
          (lines.mkString("\n") must not(contain(Secret))) and
          (status(unreadable) === BAD_REQUEST) and
          (unreadableLines.filter(_.startsWith("form_refused ")).map(_.contains("keys=files.list.unreadable")) === Seq(
            true)) and
          (unreadableLines.mkString("\n") must not(contain(Secret))) and
          (status(ruleRefused) === BAD_REQUEST) and (ruleLines.mkString("\n") must not(contain(Secret))) and
          (ruleLines.filter(_.startsWith("form_refused ")).map(l =>
            l.contains("fields=source ") && l.contains("keys=error.category.first.required")) === Seq(true)) and
          (open(rulePage, "collapseImageFiltering") must beTrue) and
          (summary(rulePage).map(_._1) === Seq("#source_field")) and
          (rulePage.select("#source_field .invalid-feedback").text must contain("Enter a category in")) and
          (unreadableLines.filter(_.startsWith("form_refused ")).map(_.contains("fields=fileList ")) === Seq(true)) and
          (open(unreadablePage, "collapseAddFiles") must beTrue) and
          (summary(unreadablePage).map(_._1) === Seq("#fileList_field")) and
          (unreadablePage.select("#fileList_field .invalid-feedback").size === 1)
      }
    }
  }

  "a refused edit" should {

    "keep a round in review in re-apply mode, its filters editable, the error in the summary; logged with its id" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round = inReview(contest)
        val (refused, lines) = supportLines {
          // a rejected-by mode without its number: a form error of a field inside Media filtering
          val r = save(app, c.admin.email,
            edit(round, "reapply" -> "true", "rejectedMode" -> "exclude",
              "monumentIds" -> Secret): _*)
          status(r)
          r
        }
        val page = doc(refused)
        (status(refused) === BAD_REQUEST) and
          (page.select("#round-form").attr("data-resolve-url") ===
            s"/admin/rounds/${round.getId}/rules") and
          (page.select("#round-form-reset").attr("data-reset-url") === page.select("#round-form").attr(
            "data-resolve-url")) and
          (flash(refused).get(RoundFormDraft.Saved) must beNone) and
          (page.select("input[name=reapply]").size === 1) and
          (page.select("select#minMpx[disabled]").size === 0) and (page.select(
            "input#monumentIds[readonly]").size === 0) and
          (open(page, "collapseImageFiltering") must beTrue) and
          (summary(page).map(_._1) === Seq("#rejectionFilter_field")) and
          (page.select("#rejectionFilter_field .invalid-feedback").size === 1) and
          (page.select("input[name=submitToken]").size === 0) and
          (lines.filter(_.startsWith("form_refused ")).map(_.contains(s"roundId=${round.getId}")) === Seq(true)) and
          (lines.mkString("\n") must not(contain(Secret)))
      }
    }

    "list the round's jurors, not the contest's" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val jurors = User.findByContest(contest.getId).filter(_.email.startsWith("juror")).sortBy(_.email)
        val round = roundDao.findById(TestRoundServices.roundService().createNewRound(
          Round(None, 0, Some("Open"), contest.getId, active = true), jurors.take(2).flatMap(_.id)).getId)
          .get
        val refused = save(app, c.admin.email, edit(round, "trackLabel" -> "x" * 65, "trackShown" -> "true"): _*)
        val page = doc(refused)
        // given out, its sections post no jurors (task B5): no jurors' select at all, neither the round's nor the contest's
        val options = page.select("select#jurors option").asScala.map(_.attr("value")).toSet
        // the refused form keeps the round's header (design D, step 3): its one h1, File rules current (text), and its
        // Stop, offered for the open round, landing back on the form
        val stop = page.select("#round-header-start-stop form").asScala.toSeq
        (status(refused) === BAD_REQUEST) and (options must beEmpty) and
          (page.select("h1").asScala.map(_.id).toSeq === Seq("round-header-name")) and
          (page.select("#round-header-menu [aria-current]").asScala.map(e => e.id -> e.tagName).toSeq ===
            Seq("round-header-tab-rules" -> "span")) and
          (stop.size === 1) and (stop.head.select("input[type=hidden][name=from][value=rules]").size === 1) and
          (stop.head.select("input[name=setActive][value=false]").size === 1) and
          // given out, its rating is not this form's (part 3 of the jurors and voting plan): a vote type that is no valid
          // one, or an older page's rates that is no rating, refuses nothing
          (status(save(app, c.admin.email, edit(round, "voteType" -> "x"): _*)) === SEE_OTHER) and
          (status(save(app, c.admin.email, edit(round, "rates" -> "2"): _*)) === SEE_OTHER) and
          (roundDao.findById(round.getId).get.rates === round.rates)
      }
    }
  }

  "a new-round form's token that saved a round" should {

    "answer a repost with the round's Edit page and its line: no second round, resubmit_dropped same or changed" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val t = token()
        val formPage = doc(get(app, c.admin.email, s"/admin/rounds/new?contestId=${contest.getId}&submitToken=$t"))
        val draftKey = formPage.select("#round-form").attr("data-round-draft-key")
        val first = save(app, c.admin.email, newRound(contest, t, "monumentIds" -> "80-361-0001"): _*)
        val firstFlash = flash(first).get("success")
        val saved = Round.findByContest(contest.getId).head
        val edit = s"/admin/rounds/${saved.getId}/rules"
        val (again, sameLines) = supportLines {
          val r = save(app, c.admin.email, newRound(contest, t, "monumentIds" -> "80-361-0001"): _*)
          status(r)
          r
        }
        // Back, an invalid change, Save: no 400 any more, the saved round's Edit page
        val (changed, changedLines) = supportLines {
          val r =
            save(app, c.admin.email, newRound(contest, t, "monumentIds" -> "80-361-0002", "topImages" -> "0"): _*)
          status(r)
          r
        }
        val editPage = contentAsString(route(app,
          FakeRequest(GET, edit).withSession(Secured.UserName -> c.admin.email)
            .withFlash(flash(again).data.toSeq: _*).withCSRFToken)
          .get)
        def dropped(lines: Seq[String]) = lines.filter(_.startsWith("resubmit_dropped "))
        (firstFlash must beSome(
          "Round “Final” is saved. Step 2 of 3: its matching files are being found. Check them, then choose jurors.")) and
          (draftKey must not(beEmpty)) and (draftKey must not(contain(t))) and
          (flash(first).get(RoundFormDraft.Saved) must beSome(draftKey)) and
          (status(again) === SEE_OTHER) and (redirectLocation(again) must beSome(edit)) and
          (flash(again).get("success") must beSome("Round “Final” is saved. You can change its settings here.")) and
          (status(changed) === SEE_OTHER) and (redirectLocation(changed) must beSome(edit)) and
          (flash(changed).get(RoundFormDraft.Saved) must beNone) and
          (Round.findByContest(contest.getId).size === 1) and (Round.findById(
            saved.getId).get.monuments === saved.monuments) and
          (dropped(sameLines).size === 1) and (dropped(sameLines).head must contain("outcome=same")) and
          (dropped(sameLines).head must contain(s"roundId=${saved.getId}")) and
          (dropped(changedLines).size === 1) and (dropped(changedLines).head must contain("outcome=changed")) and
          ((sameLines ++ changedLines).mkString must not(contain("Final"))) and
          (changedLines.filter(_.startsWith("form_refused ")) must beEmpty) and
          (Jsoup.parse(editPage).select(
            "#flash-success").text === "Round “Final” is saved. You can change its settings here.") and
          (Jsoup.parse(editPage).select("[data-round-draft-saved]").attr("data-round-draft-saved") === draftKey)
      }
    }

    "answer the form's URL with its token (Back) with the Edit page; an unused token gets the form, no-store" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val t = token()
        val unused = get(app, c.admin.email, s"/admin/rounds/new?contestId=${contest.getId}&submitToken=$t")
        val unusedPage = doc(unused)
        status(save(app, c.admin.email, newRound(contest, t): _*)) must_== SEE_OTHER
        val saved = Round.findByContest(contest.getId).head
        val back = get(app, c.admin.email, s"/admin/rounds/new?contestId=${contest.getId}&submitToken=$t")
        (status(unused) === OK) and (header("Cache-Control", unused) must beSome("no-store")) and
          (unusedPage.select(s"input[name=submitToken][value=$t]").size === 1) and
          (status(back) === SEE_OTHER) and
          (redirectLocation(back) must beSome(s"/admin/rounds/${saved.getId}/rules")) and
          (flash(back).get("success") must beSome("Round “Final” is saved. You can change its settings here."))
      }
    }

    "give another contest's admin, opening their own contest's form with this token, a fresh token" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val t = token()
        status(save(app, c.admin.email, newRound(contest, t): _*)) must_== SEE_OTHER
        val otherContest = c.other.getId
        val page = get(app, c.otherAdmin.email, s"/admin/rounds/new?contestId=$otherContest&submitToken=$t")
        val shownToken = doc(page).select("input[name=submitToken]").attr("value")
        (status(page) === OK) and (shownToken must not(beEmpty)) and (shownToken !== t)
      }
    }

    "not lead to a deleted round: its token gets a fresh form, and its repost saves a new round" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val t = token()
        status(save(app, c.admin.email, newRound(contest, t): _*)) must_== SEE_OTHER
        val deleted = Round.findByContest(contest.getId).head
        SQL("UPDATE round SET deleted_at = NOW() WHERE id = ?").bind(deleted.getId).update()
        val opened = get(app, c.admin.email, s"/admin/rounds/new?contestId=${contest.getId}&submitToken=$t")
        val shownToken = doc(opened).select("input[name=submitToken]").attr("value")
        // refused, the form comes back with a fresh token (its double-submit and Back protection kept)
        val refused = save(app, c.admin.email, newRound(contest, t, "topImages" -> "0"): _*)
        val refusedToken = doc(refused).select("input[name=submitToken]").attr("value")
        val unreadable = save(app, c.admin.email, newRound(contest, t, "fileList" -> "https://example.org/x"): _*)
        val unreadableToken = doc(unreadable).select("input[name=submitToken]").attr("value")
        val again = save(app, c.admin.email, newRound(contest, t, "name" -> "Again"): _*)
        (status(opened) === OK) and (shownToken !== t) and
          (status(refused) === BAD_REQUEST) and (refusedToken must beMatching(
            "[0-9a-f-]{36}")) and (refusedToken !== t) and
          (status(unreadable) === BAD_REQUEST) and (unreadableToken must beMatching(
            "[0-9a-f-]{36}")) and (unreadableToken !== t) and
          (status(again) === SEE_OTHER) and
          (redirectLocation(again).get must beMatching("/admin/rounds/[0-9]+/files")) and
          (Round.findByContest(contest.getId).exists(r => r.name.contains("Again") && r.deletedAt.isEmpty) must beTrue)
      }
    }

    "keep the Rounds page's filter on the way to the saved round's File rules" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val t = token()
        status(save(app, c.admin.email, newRound(contest, t): _*)) must_== SEE_OTHER
        val saved = Round.findByContest(contest.getId).head
        val again = route(app,
          request(POST, c.admin.email, "/admin/rounds/save?type=binary&order=newest",
            newRound(contest, t)))
          .get
        (status(again) === SEE_OTHER) and
          (redirectLocation(again).get must startWith(s"/admin/rounds/${saved.getId}/rules?")) and
          (redirectLocation(again).get must contain("type=binary")) and
          (redirectLocation(again).get must contain("order=newest"))
      }
    }

    "refuse an organizer, a juror and another contest's admin, posting or opening it; nothing logged as a form" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val t = token()
        status(save(app, c.admin.email, newRound(contest, t): _*)) must_== SEE_OTHER
        val (statuses, lines) = supportLines {
          Seq(c.organizer.email, c.jurors.head.email, c.otherAdmin.email).flatMap(email =>
            Seq(
              status(save(app, email, newRound(contest, t): _*)),
              status(save(app, email, newRound(contest, token(), "topImages" -> "0"): _*)),
              status(get(app, email, s"/admin/rounds/new?contestId=${contest.getId}&submitToken=$t"))))
        }
        (statuses.forall(_ == FORBIDDEN) must beTrue) and (lines must beEmpty) and
          (Round.findByContest(contest.getId).size === 1)
      }
    }
  }

  "a saved round" should {

    "be confirmed on its review page, step 2 of its setup, never as created or ready" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val t = token()
        val form = doc(get(app, c.admin.email, s"/admin/rounds/new?contestId=${contest.getId}&submitToken=$t"))
        val draftKey = form.select("#round-form").attr("data-round-draft-key")
        val saved = save(app, c.admin.email, newRound(contest, t): _*)
        status(saved) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val review = doc(route(app,
          FakeRequest(GET, redirectLocation(saved).get)
            .withSession(Secured.UserName -> c.admin.email).withFlash(flash(saved).data.toSeq: _*).withCSRFToken)
          .get)
        val onReview = review.select("#flash-success").text
        (redirectLocation(saved) must beSome(s"/admin/rounds/${round.getId}/files")) and
          (onReview === "Round “Final” is saved. Step 2 of 3: its matching files are being found. Check them, then choose jurors.") and
          (onReview must not(contain("created"))) and (onReview must not(contain("ready"))) and
          (draftKey must not(beEmpty)) and
          (review.select("[data-round-draft-saved]").attr("data-round-draft-saved") === draftKey) and
          (review.select("script[src$=round-form-draft.js]").size === 1)
      }
    }

    "be confirmed after an edit save" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round = inReview(contest)
        val formPage = doc(get(app, c.admin.email, s"/admin/rounds/${round.getId}/rules"))
        val draftKey = formPage.select("#round-form").attr("data-round-draft-key")
        val saved = save(app, c.admin.email, edit(round, "name" -> "Renamed"): _*)
        (status(saved) === SEE_OTHER) and (flash(saved).get("success") must beSome("Round “Renamed” is saved.")) and
          (formPage.select("#round-form-reset").attr("data-reset-url") ===
            s"/admin/rounds/${round.getId}/rules") and
          (draftKey must not(beEmpty)) and (flash(saved).get(RoundFormDraft.Saved) must beSome(draftKey))
      }
    }
  }

  "a round being set up" should {

    "offer Distribute on review once its files matched, to its admin, and step 3 in the form's header; its organizer the line only" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round = inReview(contest)
        val editPage = doc(get(app, c.admin.email, s"/admin/rounds/${round.getId}/rules"))
        val review = doc(get(app, c.admin.email, s"/admin/rounds/${round.getId}/files"))
        val organizer = doc(get(app, c.organizer.email, s"/admin/rounds/${round.getId}/files"))
        val jurors = s"/admin/rounds/${round.getId}/jurors"
        // the form is step 1's (the setup steps plan D1): no step-3 box, its header's tabs (design D, step 3) link step 3
        (editPage.select("#round-next-step, #round-next-distribute").size === 0) and
          (editPage.select(s"#round-header-menu a[href='$jurors']").size === 1) and
          // on the form, one link to the review page (its header's tab) and none of the page's own to the form itself
          // (round flow plan D2)
          (editPage.select(s"a[href='/admin/rounds/${round.getId}/files']").asScala.map(_.id).toSeq === Seq(
            "round-header-tab-files")) and
          (review.select("#round-next-step").attr("data-state") === "ready") and
          (review.select("a#round-review-distribute-link").attr("href") === jurors) and
          // the form is the review page's header's File rules tab (design D, step 3), with no origin since step 5 (a tab);
          // the page's own Edit round N and Check the files went with it
          (review.select("a[href$='/rules'], a[href*='/rules?']").asScala.map(_.id).toSeq === Seq(
            "round-header-tab-rules")) and
          (review.select("#round-header-tab-rules").attr("href") === s"/admin/rounds/${round.getId}/rules") and
          (review.select("#round-header-tab-rules").text === "File rules") and
          (review.select("#round-next-step a:not(#round-review-distribute-link)").size === 0) and
          (review.select("h1").asScala.map(_.text).toSeq === Seq(s"Round “${round.description}”")) and
          (organizer.select("#round-next-step-text").size === 1) and
          (organizer.select(".round-next-distribute").size === 0)
      }
    }

    "show Distribute disabled when no file matches, step 3 not linked, and refuse it" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round =
          inReview(contest, Round(None, 0, Some("None"), contest.getId, active = true, monuments = Some("99-999-9999")))
        val editPage = doc(get(app, c.admin.email, s"/admin/rounds/${round.getId}/rules"))
        val jurorsForm = doc(get(app, c.admin.email, s"/admin/rounds/${round.getId}/jurors"))
        val juror = c.jurors.head
        val refused = route(app,
          request(POST, c.admin.email, s"/admin/rounds/${round.getId}/distribute",
            Seq("jurorsShown" -> "true", "jurors[0]" -> juror.getId.toString, "distribution" -> "0")))
          .get
        (editPage.select("#round-next-step").size === 0) and
          (editPage.select("#round-header-menu li[data-step=3] a").size === 0) and
          (editPage.select("#round-header-menu li[data-step=3]").size === 1) and
          (jurorsForm.select("#round-jurors-form button[type=submit][disabled]").size === 1) and
          (status(refused) === SEE_OTHER) and
          (flash(refused).get("error").getOrElse("") must contain("No file matches")) and
          (Round.findById(round.getId).get.inReview must beTrue)
      }
    }

    "say the matching runs, Distribute disabled, while its job is active" in {
      val round = Round(Some(1L), 1, Some("R"), 1L, distributing = true, status = Some(Round.Status.Paused))
      def job(status: String, mode: String, reapply: Boolean = false) =
        Job(1L, "round_distribution", Some(1L), Some("round"), Some(1L), None, status,
          Json.obj("mode" -> mode, "reapply" -> reapply), Json.obj(),
          None, None, None, None, 0, None, None, Instant.now(), None, None, None, None)
      val draft = round.copy(status = Some(Round.Status.Draft))
      (RoundNextStep.of(round, Some(job("running", "fill", reapply = true)), 5).map(_.state.id) must beSome(
        RoundNextStep.Matching.id)) and
        (RoundNextStep.of(draft, Some(job("running", "fill")), 0).map(_.state.id) must beSome(
          RoundNextStep.Matching.id)) and
        (RoundNextStep.of(round, Some(job("done", "fill")), 5).map(_.distributeAllowed) must beSome(true)) and
        (RoundNextStep.of(round, Some(job("done", "fill")), 0).map(_.state.id) must beSome(
          RoundNextStep.NoFiles.id)) and
        (RoundNextStep.of(round, Some(job("failed", "fill", reapply = true)), 5).map(_.state.id) must beSome(
          RoundNextStep.Unfinished.id)) and
        (RoundNextStep.of(round, Some(job("running", "distribute")), 5) must beNone) and
        (RoundNextStep.of(round.copy(distributing = false), None, 5) must beNone)
    }
  }

  /** A running job of `kind` on round `r`'s key, 1,200 of 1,800 files done. */
  private def runningJob(contest: ContestJury, r: Round, kind: String): Long =
    JobJdbc.insert(
      NewJob(kind, contest.id,
        Some(RoundDistributionHandler.SubjectType), r.id,
        Some(RoundDistributionHandler.dedupeKey(r.getId)),
        progress = Progress(Some(1200L), Some(1800L), Some("files"))),
      owner = Some("spec"))

  private def endJob(id: Long): Unit = SQL("UPDATE job SET status = 'done', owner = NULL WHERE id = ?").bind(id).update()

  private def jobStatus(app: Application, email: Option[String], id: Long): Future[Result] = {
    val req = FakeRequest(GET, s"/admin/jobs/$id").withHeaders("X-Requested-With" -> "XMLHttpRequest")
    route(app, email.fold(req)(e => req.withSession(Secured.UserName -> e))).get
  }

  "a save refused to wait for another round's job (Q7)" should {

    "show the distribution of a round to leave out, its progress and link, outside the form kept as entered" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val busy = TestData.insertRound(Round(None, 1, Some("Busy"), contest.getId, distributing = true))
        val jobId = runningJob(contest, busy, RoundDistributionHandler.Kind)
        val (refused, lines) = supportLines {
          val r = save(app, c.admin.email,
            newRound(contest, token(), "name" -> "Kept as entered",
              "excludeRounds[0]" -> busy.getId.toString): _*)
          status(r)
          r
        }
        val page = doc(refused)
        val box = page.getElementById("round-form-wait")
        (status(refused) === BAD_REQUEST) and (box must not(beNull)) and
          (page.select("#round-form #round-form-wait").size === 0) and
          (box.attr("data-src") === s"/admin/jobs/$jobId") and (box.attr("data-status") === "running") and
          (page.select("#round-form-wait-running").text must contain(
            "Round “Busy” is being distributed: 1,200 of 1,800 files")) and
          (page.select("#round-form-wait-running").hasAttr("hidden") must beFalse) and
          (page.select("#round-form-wait-link").attr(
            "href") === s"/admin/rounds?contestId=${contest.getId}#round-${busy.getId}") and
          (page.select("#round-form-wait-done").text === "Round “Busy” has finished. You can save now.") and
          (page.select("#round-form-wait-done").hasAttr("hidden") must beTrue) and
          (page.select("input#name").attr("value") === "Kept as entered") and
          (page.select(s"select#excludeRounds option[value=${busy.getId}][selected]").size === 1) and
          (lines.filter(_.startsWith("form_refused ")).map(_.contains("keys=error.exclude.rounds.busy")) === Seq(true))
      }
    }

    "show a previous round's juror add, its own wording" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val previous = inReview(contest)
        TestRoundServices.roundService().distributeReviewed(previous.getId, admin.id,
          jurors = Some(c.jurors.head.id.toSeq))
        val jobId = runningJob(contest, previous, RoundRebalanceHandler.Kind)
        val refused = save(app, c.admin.email,
          newRound(contest, token(), "name" -> "Next",
            "previousRound[0]" -> previous.getId.toString): _*)
        val page = doc(refused)
        (status(refused) === BAD_REQUEST) and
          (page.select("#round-form-wait").attr("data-src") === s"/admin/jobs/$jobId") and
          (page.select("#round-form-wait-running").text must contain(
            "Jurors’ files are being moved in round “Semi”: 1,200 of 1,800 files")) and
          (page.select(
            "#round-form-wait-done").text === "Moving jurors’ files in round “Semi” has finished. You can save now.") and
          (summary(page).map(_._2).mkString must contain("Jurors")) and
          (Round.findByContest(contest.getId).size === 1)
      }
    }

    "poll the job for its contest's admin only, say done when it ends, and then save" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val busy = TestData.insertRound(Round(None, 1, Some("Busy"), contest.getId, distributing = true))
        val jobId = runningJob(contest, busy, RoundDistributionHandler.Kind)
        val running = jobStatus(app, Some(c.admin.email), jobId)
        val denied = Seq(c.organizer.email, c.jurors.head.email, c.otherAdmin.email)
          .map(e => status(jobStatus(app, Some(e), jobId)))
        val signedOut = status(jobStatus(app, None, jobId))
        endJob(jobId)
        SQL("UPDATE round SET distributing = FALSE WHERE id = ?").bind(busy.getId).update()
        val done = jobStatus(app, Some(c.admin.email), jobId)
        val saved =
          save(app, c.admin.email, newRound(contest, token(), "excludeRounds[0]" -> busy.getId.toString): _*)
        (status(running) === OK) and ((contentAsJson(running) \ "status").as[String] === "running") and
          ((contentAsJson(running) \ "progressDone").as[Long] === 1200L) and
          (denied === Seq(NOT_FOUND, NOT_FOUND, NOT_FOUND)) and (signedOut === UNAUTHORIZED) and
          ((contentAsJson(done) \ "status").as[String] === "done") and
          (status(saved) === SEE_OTHER)
      }
    }
  }

  "a saved edit whose new files' distribution is refused" should {

    "say the files weren't given out in the section, show the wait's job, and log distribution_refused, not form_refused (task B5: New and extra files its own form)" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val jurors = User.findByContest(contest.getId).filter(_.email.startsWith("juror")).flatMap(_.id)
        val open = roundDao.findById(TestRoundServices.roundService().createNewRound(
          Round(None, 0, Some("Open"), contest.getId, active = true), jurors).getId)
          .get
        val busy = TestData.insertRound(Round(None, 2, Some("Busy"), contest.getId, distributing = true))
        val jobId = runningJob(contest, busy, RoundDistributionHandler.Kind)
        SQL("UPDATE round SET exclude_rounds = ? WHERE id = ?").bind(busy.getId.toString,
          open.getId).update()
        val (refused, lines) = supportLines {
          // "Give out the files" of File rules (task B5): its own section, nothing else saved with it
          val r = save(app, c.admin.email,
            edit(open, "section" -> "new-files", "name" -> "Renamed", "newImages" -> "true"): _*)
          status(r)
          r
        }
        val page = doc(refused)
        (status(refused) === BAD_REQUEST) and (Round.findById(open.getId).get.name must beSome("Open")) and
          (page.select(
            "#round-rules-new-files #round-form-errors h3").text === "The files of round “Open” weren\u2019t given out:") and
          (page.select("#round-form-errors li").text must contain("Could not distribute new files")) and
          (page.select("#round-form-wait").attr("data-src") === s"/admin/jobs/$jobId") and
          (lines.filter(_.startsWith("distribution_refused ")).map(_.contains(s"roundId=${open.getId}")) === Seq(
            true)) and
          (lines.filter(_.startsWith("distribution_refused ")).head must contain("error.exclude.rounds.busy")) and
          (lines.filter(_.startsWith("form_refused ")) must beEmpty)
      }
    }
  }

  "a series admin's wait box" should {

    "be shown, its job's JSON answering the series admin as the round form does" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val root = TestData.createAccount(User("Root", Unique.email("root"), None, Set(User.ROOT_ROLE), isRoot = true))
        val series = ContestSeries.createSeriesTx(Unique.name("Ukraine WLM"), Some("wlm"), Some("Ukraine WLM"), None,
          root.getId).toOption.get
        ContestSeries.setSeries(contest.getId, Some(series), root.getId, None) must beRight
        val sa =
          TestData.createAccount(User("Series", Unique.email("series"), None, Set("organizer"), Some("hash"), contest.id))
        SeriesAdmins.grant(root, series, sa.getId, None, None) must beRight
        TestData.removeMembership(sa.getId, contest.getId)
        val busy = TestData.insertRound(Round(None, 1, Some("Busy"), contest.getId, distributing = true))
        val jobId = runningJob(contest, busy, RoundDistributionHandler.Kind)
        val session = Seq(Secured.UserName -> sa.email, Secured.CurrentContestId -> contest.getId.toString)
        val refused = route(app,
          FakeRequest(POST, "/admin/rounds/save").withSession(session: _*)
            .withFormUrlEncodedBody(RoundFormSource.withSource(
              newRound(contest, token(), "excludeRounds[0]" -> busy.getId.toString)): _*)
            .withCSRFToken)
          .get
        val poll = route(app,
          FakeRequest(GET, s"/admin/jobs/$jobId").withSession(session: _*)
            .withHeaders("X-Requested-With" -> "XMLHttpRequest"))
          .get
        (status(refused) === BAD_REQUEST) and (doc(refused).select("#round-form-wait-unknown").size === 1) and
          (doc(refused).select("#round-form-wait").attr("data-src") === s"/admin/jobs/$jobId") and
          (status(poll) === OK) and ((contentAsJson(poll) \ "status").as[String] === "running")
      }
    }
  }

  "a round name longer than its column (round.name, VARCHAR(255): Round.NameMaxLength)" should {

    val tooLong = "N" * 600

    /** The name refused at its field: marked, the reason in the page's language, the name as typed kept, listed in the
      * summary linking to it.
      */
    def nameRefused(page: Document, typed: String) =
      (page.select("input#name.is-invalid").size === 1) and (page.select("input#name").attr("value") === typed) and
        (page.select("#name_field .invalid-feedback").text === s"Maximum length is ${Round.NameMaxLength}") and
        (summary(page).map(_._1) must contain("#name_field"))

    "be refused by a new round's save, no round written, nothing logged at ERROR" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val (refused, errors) = errorsLogged {
          val r = save(app, c.admin.email, newRound(contest, token(), "name" -> tooLong): _*)
          status(r)
          r
        }
        (status(refused) === BAD_REQUEST) and nameRefused(doc(refused), tooLong) and
          (Round.findByContest(contest.getId) must beEmpty) and (errors must beEmpty)
      }
    }

    "be refused by the form of a round being set up, its name as stored" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round = inReview(contest)
        val (refused, errors) = errorsLogged {
          val r = save(app, c.admin.email, edit(round, "name" -> tooLong): _*)
          status(r)
          r
        }
        (status(refused) === BAD_REQUEST) and nameRefused(doc(refused), tooLong) and
          (Round.findById(round.getId).flatMap(_.name) must beSome("Semi")) and (errors must beEmpty)
      }
    }

    "be refused by a given-out round's Name and track, in that section, its name as stored" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val jurors = User.findByContest(contest.getId).filter(_.email.startsWith("juror")).flatMap(_.id)
        val open = roundDao.findById(TestRoundServices.roundService().createNewRound(
          Round(None, 0, Some("Open"), contest.getId, active = true), jurors).getId)
          .get
        val (refused, errors) = errorsLogged {
          // edit() names the section: Name and track
          val r = save(app, c.admin.email, edit(open, "name" -> tooLong): _*)
          status(r)
          r
        }
        val page = doc(refused)
        (status(refused) === BAD_REQUEST) and nameRefused(page, tooLong) and
          (page.select(s"#${RoundRulesPage.anchor(RoundRulesPage.Name)} #name_field .invalid-feedback").size === 1) and
          (Round.findById(open.getId).flatMap(_.name) must beSome("Open")) and (errors must beEmpty)
      }
    }

    "save a name of exactly the column's length, counted in characters as the column counts them (Latin, Cyrillic, " +
      "an emoji of 4 bytes), and refuse one character more" in {
        testDbApp { implicit app =>
          implicit val c: PhaseContest = setUp()
          val contest = c.contest
          // the column as the test database has it: its characters' set and its length in characters
          val column = SQL("""SELECT CHARACTER_SET_NAME, CHARACTER_MAXIMUM_LENGTH FROM information_schema.COLUMNS
            WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'round' AND COLUMN_NAME = 'name'""")
            .map(rs => (rs.string(1), rs.long(2))).single.apply()
          val letters = Seq("x", "\u0457", "\uD83D\uDCF7") // x, Cyrillic yi, a camera emoji (U+1F4F7, 4 bytes in UTF-8)
          val saved = letters.map { l =>
            val name = l * Round.NameMaxLength
            status(save(app, c.admin.email, newRound(contest, token(), "name" -> name): _*)) ->
              Round.findByContest(contest.getId).exists(_.name.contains(name))
          }
          val longer = letters.map { l =>
            val r =
              save(app, c.admin.email, newRound(contest, token(), "name" -> l * (Round.NameMaxLength + 1)): _*)
            status(r) -> doc(r).select("input#name.is-invalid").size
          }
          (column must beSome(("utf8mb4", Round.NameMaxLength.toLong))) and
            (saved === Seq.fill(3)(SEE_OTHER -> true)) and (longer === Seq.fill(3)(BAD_REQUEST -> 1)) and
            (Round.findByContest(contest.getId).size === 3)
        }
      }

    "be given to the name's input as its maxlength, on a new round's form and on File rules" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round = inReview(contest)
        val jurors = User.findByContest(contest.getId).filter(_.email.startsWith("juror")).flatMap(_.id)
        val open = TestRoundServices.roundService().createNewRound(
          Round(None, 0, Some("Open"), contest.getId, active = true), jurors)
        def maxlength(path: String) =
          doc(get(app, c.admin.email, path)).select("input#name").eachAttr("maxlength").asScala.toSeq
        val limit = Seq(Round.NameMaxLength.toString)
        (maxlength(s"/admin/rounds/new?contestId=${contest.getId}") === limit) and
          (maxlength(s"/admin/rounds/${round.getId}/rules") === limit) and (maxlength(
            s"/admin/rounds/${open.getId}/rules") === limit)
      }
    }
  }

  "the rating type (#184)" should {

    "be editable while the round is being set up, saved and re-applied, and off the form once distributed" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round = inReview(contest)
        val formUrl = s"/admin/rounds/${round.getId}/rules"
        val editable =
          doc(get(app, c.admin.email, formUrl)).select("select#voteType[disabled], input#maxRate[readonly]").size
        val saved = save(app, c.admin.email, edit(round, "voteType" -> "rated", "maxRate" -> "5"): _*)
        val savedStatus = status(saved)
        val ratesAfterSave = Round.findById(round.getId).get.rates.id
        val reapplied = save(app, c.admin.email,
          edit(Round.findById(round.getId).get, "voteType" -> "comments", "reapply" -> "true"): _*)
        val reappliedStatus = status(reapplied)
        val ratesAfterReapply = Round.findById(round.getId).get.rates.id
        // distributed: not on the form (on Jurors and voting), a posted other rating ignored
        val juror = c.jurors.head
        TestRoundServices.roundService().distributeReviewed(round.getId, admin.id, jurors = Some(Seq(juror.getId)))
        val distributed = Round.findById(round.getId).get
        val fields = doc(get(app, c.admin.email, formUrl)).select("#voteType, #maxRate").size
        status(save(app, c.admin.email, edit(distributed, "voteType" -> "binary"): _*)) must_== SEE_OTHER
        (editable === 0) and (savedStatus === SEE_OTHER) and (ratesAfterSave === 5) and
          (reappliedStatus === SEE_OTHER) and (ratesAfterReapply === 0) and
          (distributed.openToJurors must beTrue) and (fields === 0) and (Round.findById(round.getId).get.rates.id === 0)
      }
    }

    "clear the criteria when a criteria round being set up becomes yes/no, as the page posts it and as an older page does" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val Seq(a, b) = CriterionJdbc.all().take(2).map(_.id)
        def criteriaRound(name: String) = {
          val r = inReview(contest, Round(None, 0, Some(name), contest.getId, active = true, rates = Round.ratesById(5)))
          DB.localTx { implicit s => RoundCriterion.updateIn(r.getId, Seq(a, b)) must beRight }
          Round.findById(r.getId).get
        }
        val scripted = criteriaRound("Scripted")
        val older = criteriaRound("Older")
        val reapplied = criteriaRound("Reapplied")
        // the page's script hides the criteria selects: not sent, the hidden criteriaShown is
        val bySelects =
          save(app, c.admin.email, edit(scripted, "voteType" -> "binary", "criteriaShown" -> "true"): _*)
        val bySelectsStatus = status(bySelects)
        // an older page or no script: the criteria posted unchanged
        val unchanged = save(app, c.admin.email,
          edit(older, "rates" -> "1", "criteriaShown" -> "true",
            "criteria[0]" -> a.toString, "criteria[1]" -> b.toString): _*)
        val unchangedStatus = status(unchanged)
        val reapply = save(app, c.admin.email,
          edit(reapplied, "voteType" -> "binary", "criteriaShown" -> "true",
            "reapply" -> "true"): _*)
        val reapplyStatus = status(reapply)
        (bySelectsStatus === SEE_OTHER) and (unchangedStatus === SEE_OTHER) and (reapplyStatus === SEE_OTHER) and
          forall(Seq(scripted, older, reapplied)) { r =>
            (Round.findById(r.getId).get.rates.id === 1) and (RoundCriterion.idsOf(r.getId) must beEmpty)
          }
      }
    }

    "save a new rating by the plain Save for a round in review whose only vote rows are of rate 0, logged, criteria and worst mark dropped for yes/no (2026-12-04)" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val juror = c.jurors.head
        val Seq(a, b) = CriterionJdbc.all().take(2).map(_.id)
        // in review, a file given to a juror by a distribution that didn't finish (a row of rate 0): its filters can't be
        // re-applied (a vote row), so the form's button is Save; no vote is cast, so the rule lets the rating change
        def partial(name: String): Round = {
          val r = inReview(contest, Round(None, 0, Some(name), contest.getId, active = true, rates = Round.ratesById(5)))
          TestData.insertVote(1000L * c.id + 1, 0, juror.getId, r.getId)
          Round.findById(r.getId).get
        }
        val criteria = partial("Criteria")
        DB.localTx { implicit s => RoundCriterion.updateIn(criteria.getId, Seq(a, b)) must beRight }
        val worst = partial("Worst")
        SQL("UPDATE round SET worst_mark = 1 WHERE id = ?").bind(worst.getId).update(): Unit
        val formUrl = s"/admin/rounds/${criteria.getId}/rules"
        val form = doc(get(app, c.admin.email, formUrl))
        val byCriteria = save(app, c.admin.email,
          edit(Round.findById(criteria.getId).get, "voteType" -> "binary",
            "criteriaShown" -> "true"): _*)
        val byWorst = save(app, c.admin.email, edit(Round.findById(worst.getId).get, "voteType" -> "binary"): _*)
        val codes = (status(byCriteria), status(byWorst))
        def logged(
            r: Round) = ContestChangeJdbc.findByRound(contest.getId, r.getId, 50, ContestChangeJdbc.RoundSettingKinds)
          .exists(e => (e.detail \ "changed").asOpt[JsObject].exists(_.keys.contains("rates")))
        (RoundService.reapplyable(criteria)(AutoSession) must beFalse) and
          (form.select("input[name=reapply]").size === 0) and
          (codes === ((SEE_OTHER, SEE_OTHER))) and (flash(byCriteria).get("error") must beNone) and
          (Round.findById(criteria.getId).get.rates.id === 1) and
          (RoundCriterion.idsOf(criteria.getId) must beEmpty) and
          (Round.findById(worst.getId).get.rates.id === 1) and
          (Round.findById(worst.getId).get.worstMark must beFalse) and
          (logged(criteria) must beTrue) and (logged(worst) must beTrue)
      }
    }

    "be locked while a later round takes its files" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round = inReview(contest)
        TestData.insertRound(Round(None, 2, Some("Later"), contest.getId, previous = Some(round.getId.toString)))
        // shown on its jurors form, where it is set (the setup steps plan D1)
        val locked = doc(get(app, c.admin.email, s"/admin/rounds/${round.getId}/jurors")).select(
          "select#voteType[disabled]").size
        status(
          save(app, c.admin.email, edit(round, "voteType" -> "rated", "maxRate" -> "5"): _*)) must_== SEE_OTHER
        // an older page's rates with "Re-apply filters": ignored too
        val legacyReapply = status(save(app, c.admin.email, edit(round, "rates" -> "5", "reapply" -> "true"): _*))
        (locked === 1) and (Seq(SEE_OTHER, BAD_REQUEST) must contain(legacyReapply)) and
          (Round.findById(round.getId).get.rates.id === round.rates.id)
      }
    }

    // the criteria change with the rating, and a worst mark the round can't have is cleared: Distribute's and the Rating
    // section's rule (services.RatingEdit; the maintainer, 2026-12-18), on the round form's Save and re-apply of a round
    // being set up, whose page posts neither its criteria nor its worst mark (an older or hand-made page does)
    "refuse a hand-made change of the criteria alone while a later round takes its files, on a Save and a re-apply, nothing changed (2026-12-18)" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val Seq(a, b) = CriterionJdbc.all().take(2).map(_.id)
        val round =
          inReview(contest, Round(None, 0, Some("Taken"), contest.getId, active = true, rates = Round.ratesById(5)))
        DB.localTx { implicit s => RoundCriterion.updateIn(round.getId, Seq(a)) must beRight }
        TestData.insertRound(Round(None, 2, Some("Later"), contest.getId, previous = Some(round.getId.toString)))
        val posted = Seq("name" -> "Renamed", "criteriaShown" -> "true", "criteria[0]" -> b.toString)
        // one after the other, the first done before the second
        val saved = save(app, c.admin.email, edit(round, posted: _*): _*)
        val savedStatus = status(saved)
        val reapplied = save(app, c.admin.email, edit(round, posted :+ ("reapply" -> "true"): _*): _*)
        val reason =
          "The vote type and the highest rate can’t change: round “Later” takes this round’s files. Nothing was saved."
        (savedStatus === BAD_REQUEST) and (doc(saved).text must contain(reason)) and
          (status(reapplied) === BAD_REQUEST) and (doc(reapplied).text must contain(reason)) and
          (RoundCriterion.idsOf(round.getId) === Seq(a)) and (Round.findById(round.getId).get.name must beSome("Taken"))
      }
    }

    "clear a stored worst mark the round can't have when a Save or a re-apply changes the rating or the criteria: a yes/no round's that becomes rated, a rated round's that gets criteria; keep it otherwise, as every value the form doesn't show (2026-12-18)" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val a = CriterionJdbc.all().head.id
        def withWorstMark(name: String, rates: Rates, criteria: Seq[Long]): Round = {
          val r = inReview(contest, Round(None, 0, Some(name), contest.getId, active = true, rates = rates))
          DB.localTx { implicit s => RoundCriterion.updateIn(r.getId, criteria) must beRight }
          SQL("UPDATE round SET worst_mark = 1 WHERE id = ?").bind(r.getId).update(): Unit
          Round.findById(r.getId).get
        }
        val yesNo = withWorstMark("Yes/no", Round.binaryRound, Nil)
        val yesNoReapplied = withWorstMark("Yes/no re-applied", Round.binaryRound, Nil)
        val criteriaCome = withWorstMark("Criteria come", Round.ratesById(5), Nil)
        val criteriaReapplied = withWorstMark("Criteria re-applied", Round.ratesById(5), Nil)
        // a rated round without criteria, and a legacy criteria round, saved without a change of either
        val kept = withWorstMark("Kept", Round.ratesById(5), Nil)
        val legacy = withWorstMark("Legacy", Round.ratesById(5), Seq(a))
        val toRated = Seq("voteType" -> "rated", "maxRate" -> "5")
        val withCriterion = Seq("criteriaShown" -> "true", "criteria[0]" -> a.toString)
        val posts = Seq(
          yesNo -> toRated,
          yesNoReapplied -> (toRated :+ ("reapply" -> "true")),
          criteriaCome -> withCriterion,
          criteriaReapplied -> (withCriterion :+ ("reapply" -> "true")),
          kept -> Nil,
          legacy -> Nil
        )
        // one after the other, each save done before the next
        val codes = posts.map { case (r, extra) => status(save(app, c.admin.email, edit(r, extra: _*): _*)) }
        def stored(r: Round) = Round.findById(r.getId).get
        (codes.distinct === Seq(SEE_OTHER)) and
          (posts.map { case (r, _) => stored(r).worstMark } === Seq(false, false, false, false, true, true)) and
          (Seq(yesNo, yesNoReapplied).map(stored(_).rates.id) === Seq(5, 5)) and
          (Seq(criteriaCome, criteriaReapplied, legacy).map(r => RoundCriterion.idsOf(r.getId)) === Seq.fill(3)(Seq(a)))
      }
    }

    // the rule before the criteria's own lock, as Distribute and the Rating section check them (review of #480)
    "answer a hand-made change of a voted round's criteria with the rating's reason, as the Rating section does (2026-12-18)" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val Seq(a, b) = CriterionJdbc.all().take(2).map(_.id)
        val juror = c.jurors.head
        val round =
          inReview(contest, Round(None, 0, Some("Voted"), contest.getId, active = true, rates = Round.ratesById(5)))
        DB.localTx { implicit s => RoundCriterion.updateIn(round.getId, Seq(a)) must beRight }
        TestData.insertVote(1000L * c.id + 1, 0, juror.getId, round.getId)
        SQL("UPDATE vote SET rate = 3 WHERE round_id = ?").bind(round.getId).update(): Unit
        val saved = save(app, c.admin.email,
          edit(round, "name" -> "Renamed", "criteriaShown" -> "true", "criteria[0]" -> b.toString): _*)
        (status(saved) === BAD_REQUEST) and (doc(saved).text must contain(
          "The vote type and the highest rate can’t change once a vote is cast in the round. To use another rating, set up a new round. Nothing was saved.")) and
          (RoundCriterion.idsOf(round.getId) === Seq(a)) and (Round.findById(round.getId).get.name must beSome("Voted"))
      }
    }

    // a lock spec (db practices §7.6): the round's row held while the save reads the round, then a Distribute's change
    // (yes/no to 1-5 with the worst mark) committed while the save waits for the round's lock. The save, a rename from
    // a page that showed the round as yes/no, changes neither its rating nor its criteria: it keeps the mark the row has
    // under the lock (review of #480)
    "keep a worst mark committed while a rename waits for the round's lock, the rating changed with it (2026-12-18)" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round = inReview(contest)
        val pool = Executors.newFixedThreadPool(2)
        implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
        try {
          val ready = new CountDownLatch(1)
          val go = new CountDownLatch(1)
          val holder = Future(DB.localTx { implicit s =>
            Round.lock(Seq(round.getId))
            ready.countDown()
            go.await(30, TimeUnit.SECONDS)
            Round.updateRates(round.getId, Round.ratesById(5))
            SQL("UPDATE round SET worst_mark = 1 WHERE id = ?").bind(round.getId).update(): Unit
          })
          ready.await(30, TimeUnit.SECONDS) must beTrue
          val renamed = save(app, c.admin.email, edit(round, "name" -> "Renamed"): _*)
          (LockWaits.rowLockWaits("round", round.getId, Seq("X"), renamed) === "LOCK WAIT") and {
            go.countDown()
            Await.result(holder, Duration(30, "s"))
            val code = status(renamed) // the save done before the row is read
            val after = Round.findById(round.getId).get
            (code === SEE_OTHER) and (after.name must beSome("Renamed")) and (after.rates.id === 5) and
              (after.worstMark must beTrue)
          }
        } finally pool.shutdownNow(): Unit
      }
    }

    "show a locked rating read only on the jurors form, its stored values posted, and the round form keep it when another is posted (2026-12-01)" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round =
          inReview(contest, Round(None, 0, Some("Rated"), contest.getId, active = true, rates = Round.ratesById(7)))
        TestData.insertRound(Round(None, 2, Some("Later"), contest.getId, previous = Some(round.getId.toString)))
        val page = doc(get(app, c.admin.email, s"/admin/rounds/${round.getId}/jurors"))
        val max = page.select("input#maxRate")
        val other = save(app, c.admin.email, edit(round, "voteType" -> "rated", "maxRate" -> "12"): _*)
        (page.select("select#voteType[disabled] option[selected]").attr("value") === "rated") and
          (page.select("input[type=hidden][name=voteType]").asScala.map(_.attr("value")).toSeq === Seq("rated")) and
          (max.attr("value") === "7") and (max.hasAttr("readonly") must beTrue) and
          (max.hasAttr("disabled") must beFalse) and
          (max.hasClass("wlx-locked") must beTrue) and
          (page.select(
            "#voteType_help").text === "The vote type and the highest rate can’t change: round “Later” takes this round’s files.") and
          (status(other) === SEE_OTHER) and (Round.findById(round.getId).get.rates.id === 7)
      }
    }

    "save each vote type and maximum while the round is being set up (2026-12-01)" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round = inReview(contest)
        def saved(fields: (String, String)*): Int = {
          status(
            save(app, c.admin.email, edit(Round.findById(round.getId).get, fields: _*): _*)) must_== SEE_OTHER
          Round.findById(round.getId).get.rates.id
        }
        (saved("voteType" -> "rated", "maxRate" -> "3") === 3) and
          (saved("voteType" -> "rated", "maxRate" -> "20") === 20) and
          (saved("voteType" -> "comments", "maxRate" -> "20") === 0) and (saved("voteType" -> "binary") === 1) and
          // an older page's rates
          (saved("rates" -> "10") === 10)
      }
    }

    "carry an older page's rates, as the two fields, when its save is refused for another reason; refuse one that is no rating" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round = inReview(contest)
        // refused for its score threshold: the rating as posted, in the form's hidden fields (its rating is the jurors
        // form's, the setup steps plan D1), which its next save posts
        val other = doc(save(app, c.admin.email, edit(round, "rates" -> "7", "minAvgRate" -> "x"): _*))
        // refused for its rates, which is no rating: said at the top, unlinked (the form has no vote type)
        val bad = doc(save(app, c.admin.email, edit(round, "rates" -> "2"): _*))
        (other.select("input[type=hidden]#voteType").attr("value") === "rated") and
          (other.select("input[type=hidden]#maxRate").attr("value") === "7") and
          (summary(bad) === Seq("" -> "Vote type: Invalid value")) and
          (Round.findById(round.getId).get.rates === round.rates)
      }
    }

    "prefill the jurors form's box with 5, or the largest highest rate of the rated previous rounds (2026-12-01)" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val ten = TestData.insertRound(Round(None, 1, Some("Ten"), contest.getId, rates = Round.ratesById(10)))
        val three = TestData.insertRound(Round(None, 2, Some("Three"), contest.getId, rates = Round.ratesById(3)))
        val yesNo = TestData.insertRound(Round(None, 3, Some("Yes/no"), contest.getId, rates = Round.binaryRound))
        val round = inReview(contest)
        def page(previous: Seq[Round]) = {
          DB.localTx { implicit s =>
            Round.updateFilters(round.getId,
              Round.findById(round.getId).get.copy(
                previous = Option.when(previous.nonEmpty)(previous.map(_.getId).mkString(","))))
          }
          doc(get(app, c.admin.email, s"/admin/rounds/${round.getId}/jurors"))
        }
        def box(previous: Seq[Round]) = {
          val max = page(previous).select("input#maxRate")
          (max.attr("value"), max.hasAttr("data-prefilled"), max.attr("data-prefill"))
        }
        (box(Seq(ten)) === (("10", true, "10"))) and (box(Seq(three)) === (("5", true, "5"))) and
          (box(Seq(yesNo)) === (("5", true, "5"))) and (box(Nil) === (("5", true, "5"))) and
          (box(Seq(three, ten, yesNo)) === (("10", true, "10"))) and
          // no previous rounds to choose there: the page's prefill stays (round-form.js)
          (page(Nil).select("input#maxRate").hasAttr("data-previous-max") must beFalse) and
          (page(Nil).select("input#maxRate").attr("data-default-max") === "5")
      }
    }

    "refuse a locked rating's change with its reason, then \"Nothing was saved.\" (2026-12-01)" in {
      testDbApp { implicit app =>
        implicit val messages: Messages =
          app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        (RoundEditState.refusalText(RoundController.RatesLockedKey, Seq(RoundEditState.RatesLockedTakenKey, "2")) ===
          "The vote type and the highest rate can’t change: round 2 takes this round’s files. Nothing was saved.") and
          (RoundEditState.refusalText(RoundController.RatesLockedKey, Seq(RoundEditState.RatesLockedVotedKey)) ===
            "The vote type and the highest rate can’t change once a vote is cast in the round. To use another rating, set up a new round. Nothing was saved.") and
          (RoundEditState.refusalText(RoundController.RatesLockedKey, Seq(RoundEditState.RatesElsewhereKey)) ===
            "The vote type and the highest rate change on Jurors and voting, until the first vote is cast. Nothing was saved.") and
          // another refusal: its own arguments
          (RoundEditState.refusalText("round.distribute.running", Seq("4")) === messages("round.distribute.running", "4"))
      }
    }

    "refuse a rating without a maximum or outside 3 to 20 posted to the round form, said at the top, the round unchanged (2026-12-01)" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round = inReview(contest)
        // an older page's rating: the form of a round being set up has none (the jurors form's, whose refusal shows at
        // the box: RoundReviewJurorsReapplyPageSpec), so the summary says it unlinked
        forall(Seq(Seq("voteType" -> "rated"), Seq("voteType" -> "rated", "maxRate" -> "2"),
          Seq("voteType" -> "rated", "maxRate" -> "21"), Seq("voteType" -> "rated", "maxRate" -> "abc"))) { fields =>
          val refused = save(app, c.admin.email, edit(round, fields: _*): _*)
          val page = doc(refused)
          val error = if (fields.exists(_._1 == "maxRate")) "The highest rate must be a whole number from 3 to 20."
          else "Enter the highest rate of the rating, a number from 3 to 20."
          (status(refused) === BAD_REQUEST) and (summary(page).map(_._1) === Seq("")) and
            (summary(page).map(_._2).mkString must contain(error)) and
            (page.select("input[type=hidden]#voteType").attr("value") === "rated") and
            (Round.findById(round.getId).get.rates === round.rates)
        }
      }
    }
  }

  "the rating of a round given out (part 3 of docs/plans/2026-12-04-jurors-and-voting.md)" should {

    "not be on its File rules, nor a line about it (question B3: Jurors and voting's Rating); a round being set up posts its own as stored" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val held = inReview(contest)
        val givenOut =
          inReview(contest, Round(None, 0, Some("Given"), contest.getId, active = true, rates = Round.ratesById(5)))
        val juror = c.jurors.head
        TestRoundServices.roundService().distributeReviewed(givenOut.getId, admin.id, jurors = Some(Seq(juror.getId)))
        val form = doc(get(app, c.admin.email, s"/admin/rounds/${givenOut.getId}/rules"))
        val setUpForm = doc(get(app, c.admin.email, s"/admin/rounds/${held.getId}/rules"))
        (form.select("[name=voteType], [name=maxRate], [name=averageRule], [name=worstMark], [name=worstMarkShown], " +
          "[name=criteriaShown], [name^=criteria]")
          .size === 0) and
          (form.select("#round-form-rating, #round-form-rating-link").size === 0) and
          (doc(get(app, c.admin.email, s"/admin/rounds/${givenOut.getId}/jurors")).select(
            "#round-jurors-rating").size === 1) and
          // being set up: the rating posted as stored, from hidden fields (its jurors form sets it), no line
          (setUpForm.select("input[type=hidden][name=voteType]").size === 1) and
          (setUpForm.select("#round-form-rating").size === 0)
      }
    }

    "keep the score rule and worst mark the Rating section saved while the round form's save of the round waited for its lock" in {
      // two pages write the round's score rule and worst mark once it is given out: the round form, which no longer
      // shows them, must not write back the values it read before its lock (review of part 3, task 8)
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val round =
          inReview(contest, Round(None, 0, Some("Rated"), contest.getId, active = true, rates = Round.ratesById(5)))
        val juror = c.jurors.head
        TestRoundServices.roundService().distributeReviewed(round.getId, admin.id, jurors = Some(Seq(juror.getId)))
        val stored = Round.findById(round.getId).get
        val other = AverageRule.all.find(_ != stored.averageRule).get
        val pool = Executors.newFixedThreadPool(1)
        implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
        try {
          val ready = new CountDownLatch(1)
          val go = new CountDownLatch(1)
          // the Rating section's save, under the round's lock, not committed yet
          val section = Future(DB.localTx { implicit s =>
            Round.lock(Seq(round.getId))
            Round.updateRound(round.getId, stored.copy(averageRule = other, worstMark = true))
            ready.countDown()
            go.await(30, TimeUnit.SECONDS)
          })
          ready.await(30, TimeUnit.SECONDS) must beTrue
          // the round form's save: its round read now (the old rule), then it waits for the round's lock
          val form = save(app, c.admin.email, edit(stored, "name" -> "Renamed"): _*)
          val waited = LockWaits.lockWait(form)
          go.countDown()
          Await.result(section, Duration(30, "s"))
          val code = status(form)
          val after = Round.findById(round.getId).get
          val formChanges =
            ContestChangeJdbc.findByRound(contest.getId, round.getId, 50, ContestChangeJdbc.RoundSettingKinds)
              .filter(e => (e.detail \ "path").asOpt[String].contains(RoundChanges.Path.Edit))
              .flatMap(e => (e.detail \ "changed").asOpt[JsObject].toSeq.flatMap(_.keys))
          (waited === "LOCK WAIT") and (code === SEE_OTHER) and (after.name must beSome("Renamed")) and
            (after.averageRule === other) and (after.worstMark must beTrue) and (formChanges === Seq("name"))
        } finally pool.shutdownNow(): Unit
      }
    }

    "ignore a rating posted to a given-out round's Name and track, the name saved; a field that left the form, so no warning (task B5: a section's POST changes its own fields only, RoundRulesPage.SavedFields)" in {
      testDbApp { implicit app =>
        implicit val c: PhaseContest = setUp()
        val contest = c.contest
        val givenOut =
          inReview(contest, Round(None, 0, Some("Given"), contest.getId, active = true, rates = Round.ratesById(5)))
        val juror = c.jurors.head
        TestRoundServices.roundService().distributeReviewed(givenOut.getId, admin.id, jurors = Some(Seq(juror.getId)))
        val stored = Round.findById(givenOut.getId).get
        val Seq(a, b) = CriterionJdbc.all().take(2).map(_.id)
        val other = AverageRule.all.find(_ != stored.averageRule).get
        def saved(name: String, extra: (String, String)*) = {
          val result =
            save(app, c.admin.email, edit(Round.findById(givenOut.getId).get, ("name" -> name) +: extra: _*): _*)
          (status(result), flash(result).get(RoundController.WarningFlash))
        }
        val byType = saved("By type", "voteType" -> "binary")
        val byRule = saved("By rule", "averageRule" -> other.param)
        val byWorst = saved("By worst mark", "worstMarkShown" -> "true", "worstMark" -> "true")
        val byCriteria =
          saved("By criteria", "criteriaShown" -> "true", "criteria[0]" -> a.toString, "criteria[1]" -> b.toString)
        // an older page's rates, and a highest rate out of range: neither refuses the form
        val legacy = saved("Legacy", "rates" -> "10")
        val outOfRange = saved("Out of range", "voteType" -> "rated", "maxRate" -> "99")
        val same = saved("Same", "averageRule" -> stored.averageRule.param, "worstMarkShown" -> "true")
        val after = Round.findById(givenOut.getId).get
        (Seq(byType, byRule, byWorst, byCriteria, legacy, outOfRange) === Seq.fill(6)((SEE_OTHER, None))) and
          (same === ((SEE_OTHER, None))) and (after.name must beSome("Same")) and
          (after.rates.id === 5) and (after.averageRule === stored.averageRule) and (after.worstMark must beFalse) and
          (RoundCriterion.idsOf(givenOut.getId) must beEmpty)
      }
    }
  }
}
