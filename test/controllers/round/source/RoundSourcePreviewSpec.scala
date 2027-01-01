package controllers
package round.source

import db.scalikejdbc._
import org.apache.pekko.util.Timeout
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.i18n.{Lang, MessagesApi}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.TestRoundServices
import services.TopNCandidates
import services.distribution.{DistributionSource, RoundDistributionHandler, RoundSourceSnapshot, SourcePreview}
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile}
import services.jobs.{JobJdbc, JobStatus}
import services.series.{ContestSeries, SeriesAdmins}
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.SharedWikimedia
import testkit.SharedWikimedia.Fakes
import testkit.SignIn._
import testkit.TestData
import testkit.TestData.{addContestFiles, member}
import testkit.{ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.Image
import ua.org.wikimedia.wlx.jury.{BinaryOrder, UploadWindow}
import views.UploadDates

import java.time.{Instant, LocalDate, Year, ZoneId}
import scala.concurrent.Future
import scala.concurrent.duration.Duration
import scala.jdk.CollectionConverters._

/** A distributed round's source preview through the router (R2b plan §6, [[RoundSourcePreviewController]]):
  * the form and the POST for the round's contest's admins and root, the page for them and its organizers
  * (read only); a juror refused everywhere, an organizer 403 on the form and the POST, another contest's
  * admin 404 (also with a mismatched round and job, or a distribution job's id), an inactive membership
  * refused, a series admin below their start year refused on the form, signed out sent to sign in; the
  * POST refused for an empty list, for a round in review, and without its CSRF token, with nothing written; a
  * list's preview queued with its proposed version (R2b PR 2, V120), which is shown with the preview page's
  * visibility; the GETs write nothing; the review page and the round form link it (decision 2: once R4 applies the
  * change). The examples that only read the common fixture (most refusals, the form's fields) are
  * [[RoundSourcePreviewReadSpec]]'s.
  */
class RoundSourcePreviewSpec extends ScopedAppDbSpec {

  import RoundSourcePreviews._

  private def setStatus(r: Round, status: String): Unit = DB.localTx(implicit s => Round.setStatus(r.getId, status, None))

  "the source edit form, File rules' Which files of a round given out" should {

    "keep a saved list too long for the form on the server, its box empty, and take it on the POST (#258)" in {
      // Commons stubbed (the preview's lookup of the 40,000 lines runs inline), 5,000 titles a step
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil, 5000))) { app =>
        implicit val f: Previews = setUp()
        val (open, _, _) = f.rounds
        val admin = User.findByEmail(f.email("admin")).head
        // titles of the example's own, which Commons doesn't know
        val saved = (1 to 40000).map(i => s"File:Saved $i of ${open.getId}.jpg")
        SharedWikimedia.own(saved: _*)
        val long = saved.mkString("\n")
        DB.localTx(implicit s =>
          RoundSourceSnapshot.write(open.getId, f.contestId, admin.getId, "list",
            Some(long)))
        val form = get(app, Some(f.email("admin")), edit(open.getId))
        val html = Jsoup.parse(contentAsString(form))
        val posted = post(app, Some(f.email("admin")), submit(open.getId),
          (narrowed.map { case ("sourceMode", _) => "sourceMode" -> "list"; case p => p } :+
            (RoundController.SourceListKeptField -> "true")): _*)
        val postedStatus = status(posted)(Timeout(Duration(5, "minutes")))
        // the preview's proposed version (V120) holds the kept list, read on the server
        val proposedLines = previews(open.getId).lastOption.flatMap { case (jobId, _) =>
          RoundSourceSnapshot.proposedOf(jobId)
        }.map { id =>
          sql"SELECT COUNT(*) FROM round_source_input WHERE source_id = $id".map(_.int(1)).single().get
        }
        (status(form) === OK) and (contentAsString(form).length must be_<(long.length)) and
          (html.select("textarea[name=sourceFileList]").text must beEmpty) and
          (html.select("#source-list-kept").size === 1) and
          (html.select(s"input[name=${RoundController.SourceListKeptField}]").size === 1) and
          (postedStatus === SEE_OTHER) and (proposedLines === Some(40000))
      }
    }

    "say a kept list is replaced by a CSV file, its box read only, and refuse lines typed into it (review F40; 2026-12-02)" in {
      testDbApp { app =>
        implicit val f: Previews = setUp()
        val (open, _, _) = f.rounds
        val admin = User.findByEmail(f.email("admin")).head
        val long = (1 to 40000).map(i => s"File:Saved $i.jpg").mkString("\n")
        DB.localTx(implicit s =>
          RoundSourceSnapshot.write(open.getId, f.contestId, admin.getId, "list",
            Some(long)))
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val html = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), edit(open.getId))))
        val before = jobCount
        val typed = post(app, Some(f.email("admin")), submit(open.getId),
          (narrowed.map { case ("sourceMode", _) => "sourceMode" -> "list"; case p => p } ++
            Seq("sourceFileList" -> "File:Typed.jpg", RoundController.SourceListKeptField -> "true")): _*)
        val page = Jsoup.parse(contentAsString(typed))
        (html.select("#source-list-kept").text === messages("round.source.list.kept")) and
          (html.select("textarea[name=sourceFileList][readonly]").size === 1) and
          (status(typed) === BAD_REQUEST) and (page.text must contain(messages(RoundController.KeptTypedKey))) and
          (jobCount === before) and
          (RoundSourceSnapshot.inputOf(open.getId).map(_.split("\n").length) must beSome(40000))
      }
    }

    "not be offered for a round in review, being created, finalized or cancelled: Which files read" in {
      testDbApp { app =>
        implicit val f: Previews = setUp()
        val (open, review, _) = f.rounds
        def offered(r: Round) =
          contentAsString(get(app, Some(f.email("admin")), edit(r.getId))).contains("round-source-preview-submit")
        val inReview = offered(review)
        setStatus(review, Round.Status.Draft)
        val creating = offered(review)
        setStatus(open, Round.Status.Finalized)
        val finalized = offered(open)
        setStatus(open, Round.Status.Cancelled)
        val cancelled = offered(open)
        (inReview must beFalse) and (creating must beFalse) and (finalized must beFalse) and (cancelled must beFalse)
      }
    }
  }

  "the preview POST" should {

    "queue the preview for the admin and show its page, changing nothing of the round" in {
      testDbApp { app =>
        implicit val f: Previews = setUp()
        val (open, _, _) = f.rounds
        val r = open.getId
        val rowsBefore = RoundImageJdbc.byRound(r)
        val votesBefore = VoteJdbc.byRound(r).map(v => (v.pageId, v.juryId, v.rate)).sorted
        val result = post(app, Some(f.email("admin")), submit(r), narrowed: _*)
        val code = status(result)
        val queued = previews(r)
        val job = JobJdbc.findById(queued.head._1).get
        val shown = get(app, Some(f.email("admin")), page(r, job.id))
        val organizer = get(app, Some(f.email("organizer")), page(r, job.id))
        (code === SEE_OTHER) and (redirectLocation(result) must beSome(
          s"/admin/rounds/$r/source/preview/${job.id}")) and
          (queued.map(_._2) === Seq(JobStatus.Done)) and (RoundImageJdbc.byRound(r) === rowsBefore) and
          (VoteJdbc.byRound(r).map(v => (v.pageId, v.juryId, v.rate)).sorted === votesBefore) and
          (Round.findById(r).flatMap(_.minMpx) must beNone) and
          (SourcePreview.stateOf(job).diff.ids(SourcePreview.Category.Unvoted) === Seq(f.files.id(1),
            f.files.id(2))) and
          (status(shown) === OK) and (contentAsString(shown) must contain(s"data-page-id=\"${f.files.id(1)}\"")) and
          (contentAsString(shown) must contain("id=\"round-source-preview-before\">6<")) and
          (status(organizer) === OK) and (contentAsString(organizer) must contain(
            s"data-page-id=\"${f.files.id(2)}\"")) and
          // the source before and after: "now" a link to Matching files as everywhere; the proposed one, all the contest's
          // files, has no lines of its own: text (its first tab would show the round's current files; final fix W9)
          (Jsoup.parse(contentAsString(shown)).select("#round-source-preview-source td").asScala.map(
            _.select("a.round-source-link").size).toSeq ===
            Seq(1, 0))
      }
    }

    "carry the page that opened the source edit, and the filter, to the preview: its Back, tabs and links [D1, 2026-12-02]" in {
      testDbApp { app =>
        implicit val f: Previews = setUp()
        val (open, _, _) = f.rounds
        val r = open.getId
        // File rules' Which files (task B5): this page as the preview's origin, and the Rounds page's filter, in its action
        val form = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), edit(r) + "?status=active")))
        val result =
          post(app, Some(f.email("admin")), submit(r), (narrowed ++ Seq("from" -> "rules", "status" -> "active")): _*)
        val code = status(result)
        // none queued: the refusal's status, for the failure message
        val job = previews(r).headOption.map(_._1).getOrElse(sys.error(s"no preview queued: $code"))
        val shownAt = redirectLocation(result).getOrElse("")
        val shown = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), shownAt)))
        val plain = Jsoup.parse(
          contentAsString(get(app, Some(f.email("admin")), s"/admin/rounds/$r/source/preview/$job")))
        val bogus = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")),
          s"/admin/rounds/$r/source/preview/$job?from=%2F%2Fevil.example")))
        (form.select("#round-form").attr("action") === s"/admin/rounds/$r/source/preview?from=rules&status=active") and
          (form.getElementById("round-source-edit-cancel") must beNull) and
          (shownAt === s"/admin/rounds/$r/source/preview/$job?from=rules&status=active") and
          (shown.getElementById("round-source-preview-back-link").attr(
            "href") === s"/admin/rounds/$r/rules?status=active") and
          (shown.getElementById("round-source-preview-back-link").text === "Back to File rules") and
          (shown.select("a[href*=show=]").asScala.forall(
            _.attr("href").contains("from=rules&status=active")) must beTrue) and
          (plain.getElementById("round-source-preview-back-link").attr("href") === s"/admin/rounds/$r/files") and
          (plain.getElementById("round-source-preview-back-link").text === "Back to Matching files") and
          // the marked tab is the one its Back leads to (final fix wave, minor 2): File rules from Round info, Matching
          // files without an origin
          (shown.select("#round-header-menu [aria-current]").asScala.map(_.id).toSeq === Seq(
            "round-header-tab-rules")) and
          (plain.select("#round-header-menu [aria-current]").asScala.map(_.id).toSeq === Seq(
            "round-header-tab-files")) and
          (bogus.getElementById("round-source-preview-back-link").attr("href") === s"/admin/rounds/$r/files") and
          // the header's File rules: the round form with the page's own way back (fix round 1, item 4); none without one,
          // never a crafted one
          // File rules itself (task B5): its own tab text
          (form.select("span#round-header-tab-rules[aria-current=page]").size === 1) and
          (shown.select("a#round-header-tab-rules").attr("href") === s"/admin/rounds/$r/rules?status=active") and
          (plain.select("a#round-header-tab-rules").attr("href") === s"/admin/rounds/$r/rules") and
          (bogus.select("a#round-header-tab-rules").attr("href") === s"/admin/rounds/$r/rules")
      }
    }

    "queue a dated top N's preview whose ranked files include one with no recorded upload time, and say so [A-34]" in {
      // file 5's first upload is looked up, on a Commons that has no files: never the live one (testing §5.3)
      testDbAppFaking(Fakes.offline) { app =>
        implicit val f: Previews = setUp()
        // the example's own files, which the offline Commons answers
        SharedWikimedia.ownPages(f.files.stored)
        val (open, _, _) = f.rounds
        val juror = User.findByEmail(f.email("juror")).head
        // file 3 approved in the open round: it ranks first, the others tie at 0 below it
        sql"UPDATE vote SET rate = 1 WHERE round_id = ${open.getId} AND page_id = ${f.files.id(3)}".update()
        val next = TestRoundServices.roundService().createNewRound(
          Round(None, 0, Some("Next"), f.contestId, active = true,
            previous = Some(open.getId.toString), topImages = Some(1),
            topBinaryOrder = Some(BinaryOrder.Default)),
          Seq(juror.getId))
        val window = UploadWindow.of(UploadWindow.Custom,
          LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31), ZoneId.of("Europe/Kyiv"))
        DB.localTx(implicit s =>
          Round.updateFilters(next.getId, Round.findById(next.getId).get.copy(uploadWindow = Some(window))))
        // every file's first upload in the window, but file 5's, not checked yet
        val inside = Instant.parse("2026-05-10T12:00:00Z").toEpochMilli
        sql"""UPDATE images SET first_upload_ms = $inside, first_upload_checked = TRUE
          WHERE page_id IN (${f.files.stored}) AND page_id <> ${f.files.id(5)}""".update()
        val result = post(app, Some(f.email("admin")), submit(next.getId),
          "sourceMode" -> "previous", "sourceControlsShown" -> "true", "previousRound[0]" -> open.getId.toString,
          "topImages" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> MediaType.All,
          "sourcePreview" -> "true")
        val code = status(result)
        val queued = previews(next.getId)
        val job = JobJdbc.findById(queued.head._1).get
        val shown = contentAsString(get(app, Some(f.email("admin")), page(next.getId, job.id)))
        (code === SEE_OTHER) and (queued.map(_._2) === Seq(JobStatus.Done)) and
          (SourcePreview.stateOf(job).unchecked === 1L) and
          (shown must contain("id=\"round-source-preview-unchecked\"")) and
          (shown must contain("1 candidates have no recorded upload time yet"))
      }
    }

    "be allowed to root" in {
      testDbApp { app =>
        implicit val f: Previews = setUp()
        val (open, _, _) = f.rounds
        val code = status(post(app, Some(f.email("root")), submit(open.getId), narrowed: _*))
        (code === SEE_OTHER) and (previews(open.getId).map(_._2) === Seq(JobStatus.Done))
      }
    }

    "refuse a finalized round and one being created, with nothing queued" in {
      testDbApp { app =>
        implicit val f: Previews = setUp()
        val (open, review, _) = f.rounds
        setStatus(review, Round.Status.Draft)
        setStatus(open, Round.Status.Finalized)
        val creating = status(post(app, Some(f.email("admin")), submit(review.getId), narrowed: _*))
        val finalized = status(post(app, Some(f.email("admin")), submit(open.getId), narrowed: _*))
        (creating === CONFLICT) and (finalized === CONFLICT) and (previews(open.getId) must beEmpty) and
          (previews(review.getId) must beEmpty)
      }
    }

    "queue a file list's preview with its proposed version (R2b PR 2), refuse an empty list and a round in review, " +
      "with nothing queued" in {
        val files = previewFiles()
        testDbAppFaking(Fakes.commons(files.commons)) { app =>
          implicit val f: Previews = setUp(files)
          val (open, review, _) = f.rounds
          val r = open.getId
          val empty = status(post(app, Some(f.email("admin")), submit(r), listed("https://example.org/x"): _*))
          val emptyQueued = previews(r)
          val list =
            post(app, Some(f.email("admin")), submit(r), listed(s"${f.files.title(3)}\n${f.files.title(7)}"): _*)
          val listCode = status(list)
          val job = previews(r).head._1
          val version = RoundSourceSnapshot.proposedOf(job)
          val shown = contentAsString(get(app, Some(f.email("admin")), page(r, job, "added")))
          // opened from Round info: the proposed source line passes the preview's origin to the tab (final fix W1)
          val fromInfo = Jsoup.parse(
            contentAsString(get(app, Some(f.email("admin")), page(r, job, "added") + "&from=rules")))
            .select("#round-source-preview-source td a.round-source-link").asScala.map(_.attr("href")).toSeq
          val inReview = post(app, Some(f.email("admin")), submit(review.getId), narrowed: _*)
          val inReviewCode = status(inReview)
          (empty === BAD_REQUEST) and (emptyQueued must beEmpty) and
            (listCode === SEE_OTHER) and (previews(r).map(_._2) === Seq(JobStatus.Done)) and (version must beSome) and
            (DistributionSource.currentSource(r) must beNone) and
            (SourcePreview.stateOf(JobJdbc.findById(job).get).diff.ids(SourcePreview.Category.Added) === Seq(
              f.files.missing)) and
            // its proposed list's lines: Matching files' lines tab with the version (design D, step 4, part 3)
            (shown must contain(s"/admin/rounds/$r/files?tab=lines&amp;version=${version.get}&amp;show=")) and
            (shown must not(contain("/admin/rounds/source/"))) and
            // the source before and after, each a link to Matching files (task 7): the proposed list its version's lines
            (Jsoup.parse(shown).select("#round-source-preview-source td a.round-source-link").asScala.map(
              _.attr("href")).toSeq ===
              Seq(s"/admin/rounds/$r/files", s"/admin/rounds/$r/files?tab=lines&version=${version.get}")) and
            // the round's own source line (before) without the origin: Matching files takes none but on a proposed list
            (fromInfo === Seq(s"/admin/rounds/$r/files",
              s"/admin/rounds/$r/files?tab=lines&version=${version.get}&from=rules")) and
            (shown must contain("id=\"round-source-preview-list\"")) and
            (inReviewCode === CONFLICT) and (previews(review.getId) must beEmpty)
        }
      }

    "show a list preview's proposed version on Matching files' lines tab: the page's 403 to another contest's admin, a " +
      "juror and an inactive member; to its admins, organizers and root with a link back, to an organizer who judges " +
      "the open round without it (the maintainer, 2026-12-08), to an admin who judges it with it (2026-12-10); its line report the same" in {
        val files = previewFiles()
        testDbAppFaking(Fakes.commons(files.commons)) { app =>
          implicit val f: Previews = setUp(files)
          val (open, _, _) = f.rounds
          val r = open.getId
          val judging = member(f.email("organizer-juror"), "organizer", f.contestId)
          val adminJudging = member(f.email("admin-juror"), "admin", f.contestId)
          // a title of the example's own that Commons doesn't know
          val missing = s"File:Missing ${f.files.id(1)}.jpg"
          SharedWikimedia.own(missing)
          status(post(app, Some(f.email("admin")), submit(r), listed(s"${f.files.title(3)}\n$missing"): _*))
          val job = previews(r).head._1
          val version = RoundSourceSnapshot.proposedOf(job).get
          Seq(judging, adminJudging).foreach(u =>
            sql"INSERT INTO round_user (user_id, round_id, role, active) VALUES (${u.getId}, $r, 'jury', TRUE)".update())
          // Matching files' lines tab with the version (design D, step 4, part 3); its old address's answers (the 404s of
          // the old page) are RoundFilesLinesSpec's
          val browse = s"/admin/rounds/$r/files?tab=lines&version=$version"
          val before = jobCount
          val admin = get(app, Some(f.email("admin")), browse + "&show=notfound")
          val judged = contentAsString(get(app, Some(f.email("organizer-juror")), browse + "&show=notfound"))
          val adminJudged = contentAsString(get(app, Some(f.email("admin-juror")), browse + "&show=notfound"))
          // an inactive member (no role in the contest): refused by the action's role gate before the version is looked up (403), as for any list
          val emails = Seq(f.email("organizer"), f.email("root"), f.email("organizer-juror"),
            f.email("admin-juror"),
            f.email("juror"), f.email("inactive"), f.email("other-admin"))
          val codes = emails.map(e => e -> status(get(app, Some(e), browse)))
          // its line report (R6a, #258) answers as its page
          val report = s"/admin/rounds/source/$version/report"
          val reportCodes = emails.map(e => e -> status(get(app, Some(e), report)))
          val signedOut = get(app, None, browse)
          val reportSignedOut = get(app, None, report)
          (status(admin) === OK) and (contentAsString(admin) must contain("id=\"round-source-proposed\"")) and
            (contentAsString(admin) must contain(s"/admin/rounds/$r/source/preview/$job")) and
            (contentAsString(admin) must contain(missing)) and
            (contentAsString(admin) must not(contain("id=\"round-source-review\""))) and
            // an organizer who judges the open round: the lines, nothing of the preview; an admin who judges it: the link too
            (judged must contain(missing)) and (judged must contain("id=\"round-source-proposed\"")) and
            (judged must not(contain("/source/preview/"))) and
            (adminJudged must contain(s"/admin/rounds/$r/source/preview/$job")) and
            // the page's refusal (a juror, an inactive member, another contest's admin: 403); the page's staff all open it
            (codes === Seq(f.email("organizer") -> OK, f.email("root") -> OK, f.email("organizer-juror") -> OK,
              f.email("admin-juror") -> OK, f.email("juror") -> FORBIDDEN, f.email("inactive") -> FORBIDDEN,
              f.email("other-admin") -> FORBIDDEN)) and
            // the line report answers as the old page did (its 404 for a juror and another contest's admin)
            (reportCodes === Seq(f.email("organizer") -> OK, f.email("root") -> OK,
              f.email("organizer-juror") -> OK,
              f.email("admin-juror") -> OK, f.email("juror") -> NOT_FOUND, f.email("inactive") -> FORBIDDEN,
              f.email("other-admin") -> NOT_FOUND)) and
            (status(signedOut) === SEE_OTHER) and (status(reportSignedOut) === SEE_OTHER) and (jobCount === before)
        }
      }

    "say on its proposed version's page why a listed file is not eligible, as a round's own list does (V124)" in {
      val smallId = Unique.pageIds(1).head
      val small = FakeFile(Image(smallId, s"File:Small $smallId.jpg", None, None, 1000, 800))
      val files = previewFiles()
      testDbAppFaking(Fakes.commons(new FakeCommonsSource((1 to 7).map(n => FakeFile(files.image(n))) :+ small))) {
        app =>
          implicit val f: Previews = setUp(files)
          val (open, _, _) = f.rounds
          val r = open.getId
          status(post(app, Some(f.email("admin")), submit(r),
            listed(s"${f.files.title(3)}\n${small.image.title}"): _*)) must_== SEE_OTHER
          val version = RoundSourceSnapshot.proposedOf(previews(r).head._1).get
          val m = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
          def statuses(email: String) = Jsoup.parse(
            contentAsString(get(app, Some(email), s"/admin/rounds/$r/files?tab=lines&version=$version")))
            .select("#round-source-lines tbody tr").asScala.map(tr =>
              tr.select("td").get(3).select("a").text -> tr.select("td").get(2).text).toMap
          def reasons(email: String) = Jsoup.parse(
            contentAsString(get(app, Some(email), s"/admin/rounds/$r/files?tab=lines&version=$version")))
            .select("#round-source-reasons").text
          val shown = Map(f.files.title(3) -> m("round.source.status.eligible"),
            small.image.title -> m("round.source.status.ineligible.mpx"))
          val counted = m("round.source.reasons", m("round.source.reasons.part", m("round.source.reason.mpx"), 1))
          Seq(f.email("admin"), f.email("organizer"), f.email("root")).map(e =>
            (statuses(e) aka e must_== shown) and (reasons(e) aka e must_== counted)).reduce(_ and _)
      }
    }

    "refuse while the round has a distribution job queued" in {
      testDbApp { app =>
        implicit val f: Previews = setUp()
        val (open, _, _) = f.rounds
        val r = open.getId
        DB.localTx(implicit s =>
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state)
          VALUES (${RoundDistributionHandler.Kind}, ${f.contestId}, 'round', $r, ${RoundDistributionHandler.dedupeKey(r)},
            'queued', '{"mode": "fill"}', '{}')""".update())
        val code = status(post(app, Some(f.email("admin")), submit(r), narrowed: _*))
        (code === BAD_REQUEST) and (previews(r) must beEmpty)
      }
    }

    "be refused without its CSRF token" in {
      withCsrfApp { app =>
        implicit val f: Previews = setUp()
        val (open, _, _) = f.rounds
        val r = open.getId
        val sessionToken = token(app)
        def send(body: Seq[(String, String)]) =
          route(app,
            FakeRequest(POST, submit(r))
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> f.email("admin"), Secured.CurrentContestId -> f.contestId.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(body: _*))
            .get
        (status(send(narrowed)) === FORBIDDEN) and (previews(r) must beEmpty) and
          (status(send(narrowed :+ ("csrfToken" -> sessionToken))) === SEE_OTHER) and (previews(r).size === 1)
      }
    }
  }

  "the upload dates of a round given out (design D, step 5, part 3)" should {

    val kyiv = ZoneId.of("Europe/Kyiv")
    def day(s: String) = LocalDate.parse(s)

    /** Files 1-6 first uploaded in May 2026 but file 4 (in April) and file 5 (in June). */
    def uploaded()(implicit f: Previews): Unit = {
      val at = (d: String) => Instant.parse(d).toEpochMilli
      sql"""UPDATE images SET first_upload_ms = ${at("2026-05-10T12:00:00Z")}, first_upload_checked = TRUE
        WHERE page_id IN (${f.files.stored})""".update()
      sql"UPDATE images SET first_upload_ms = ${at("2026-04-10T12:00:00Z")} WHERE page_id = ${f.files.id(4)}".update()
      sql"UPDATE images SET first_upload_ms = ${at("2026-06-10T12:00:00Z")} WHERE page_id = ${f.files.id(5)}".update(): Unit
    }

    "judge the preview by the posted window: the files outside it a tab and a count of their own, the rule's change in the settings [A-37]" in {
      val files = previewFiles()
      testDbAppFaking(Fakes.commons(files.commons)) { app =>
        implicit val f: Previews = setUp(files)
        val (open, _, _) = f.rounds
        val r = open.getId
        uploaded()
        val result = post(app, Some(f.email("admin")), submit(r), may: _*)
        val code = status(result)
        val job = JobJdbc.findById(previews(r).head._1).get
        val st = SourcePreview.stateOf(job)
        val shown = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), page(r, job.id, "outside"))))
        val m = messages(app)
        val window = UploadWindow.of(UploadWindow.Custom, day("2026-05-01"),
          day("2026-05-31"), kyiv)
        (code === SEE_OTHER) and (st.diff.ids(SourcePreview.Category.Outside) === Seq(f.files.id(4), f.files.id(5))) and
          (st.diff.count(SourcePreview.Category.Unvoted) === 0L) and
          (SourcePreview.proposedOf(job, Round.findById(r).get).uploadWindow must beSome(window)) and
          (Round.findById(r).get.uploadWindow must beNone) and
          (shown.select("#round-source-preview-tab-outside").text must contain("2")) and
          (shown.select("#round-source-preview-files li").asScala.map(_.attr("data-page-id")).toSeq ===
            Seq(f.files.id(4), f.files.id(5)).map(_.toString)) and
          (shown.select("#round-source-preview-outside").text === "2") and
          (shown.select("#round-source-preview-settings tbody tr").asScala.map(_.text).exists(row =>
            row.contains(m("round.change.field.uploadDates")) && row.contains(m("round.upload.summary.none")) &&
              row.contains(m("round.upload.summary.custom", UploadDates.window(window)(m)))) must beTrue)
      }
    }

    "take the contest's dates as they are when previewed, and say when they differ from the round's saved window" in {
      val files = previewFiles()
      testDbAppFaking(Fakes.commons(files.commons)) { app =>
        implicit val f: Previews = setUp(files)
        val (open, _, _) = f.rounds
        val r = open.getId
        uploaded()
        val april = UploadWindow.of(UploadWindow.Contest, day("2026-04-01"),
          day("2026-04-30"), kyiv)
        DB.localTx(implicit s => Round.updateFilters(r, Round.findById(r).get.copy(uploadWindow = Some(april))))
        TestData.setUploadPeriod(f.contestId, Some(day("2026-05-01")), Some(day("2026-05-31")), "Europe/Kyiv")
        val form = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), edit(r))))
        val code = status(post(app, Some(f.email("admin")), submit(r), dated("contest"): _*))
        val job = JobJdbc.findById(previews(r).head._1).get
        val m = messages(app)
        (form.select("#round-rules-files #upload-contest-changed").text ===
          m("round.upload.contest.changed.preview", UploadDates.window(april)(m))) and
          (form.select("#round-rules-files form#round-form input[name=uploadRule][checked]").attr(
            "value") === "contest") and
          (code === SEE_OTHER) and
          (SourcePreview.proposedOf(job, Round.findById(r).get).uploadWindow.map(w =>
            (w.mode, w.firstDay, w.lastDay)) must
            beSome((UploadWindow.Contest, day("2026-05-01"), day("2026-05-31"))))
      }
    }

    def storeWindow(r: Long, w: UploadWindow): Unit =
      DB.localTx(implicit s => Round.updateFilters(r, Round.findById(r).get.copy(uploadWindow = Some(w))))
    val april = UploadWindow.of(UploadWindow.Custom, day("2026-04-01"),
      day("2026-04-30"), kyiv)
    def latest(r: Long) = JobJdbc.findById(previews(r).last._1).get
    def shown(app: Application, r: Long, job: Long, tab: String)(implicit f: Previews) =
      Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), page(r, job, tab))))

    "count in the apply form's voted row every voted file that leaves, by a filter or by the dates, the dates' row its own" in {
      val files = previewFiles()
      testDbAppFaking(Fakes.commons(files.commons)) { app =>
        implicit val f: Previews = setUp(files)
        val (open, _, _) = f.rounds
        val r = open.getId
        uploaded()
        val m = messages(app)
        val juror = User.findByEmail(f.email("juror")).head
        // file 5 (June) voted: outside the dates only
        TestData.rateVote(f.files.id(5), juror.getId, r, 1)
        require(status(post(app, Some(f.email("admin")), submit(r), may: _*)) == SEE_OTHER)
        val onlyDates = shown(app, r, latest(r).id, "outside")
        // file 1 (small) voted too, and the filter of at least 1 Mpx: a voted file of each kind
        TestData.rateVote(f.files.id(1), juror.getId, r, 1)
        require(status(post(app, Some(f.email("admin")), submit(r),
          (may.filterNot(_._1 == "minMpx") :+ ("minMpx" -> "1")): _*)) == SEE_OTHER)
        val both = shown(app, r, latest(r).id, "outside")
        (onlyDates.select("#round-source-apply-voted").text === m("round.source.apply.count.voted.cast", 1, 1)) and
          (onlyDates.select("#round-source-apply-outside").text === m("round.source.apply.count.outside.voted", 2,
            1)) and
          (both.select("#round-source-apply-voted").text === m("round.source.apply.count.voted.cast", 2, 2)) and
          (both.select("#round-source-apply-outside").text === m("round.source.apply.count.outside.voted", 2, 1))
      }
    }

    "show the tab and the row of the files outside the dates only where the preview sets other dates: not for a filter's change, nor for the rule removed; their address the first tab then" in {
      val files = previewFiles()
      testDbAppFaking(Fakes.commons(files.commons)) { app =>
        implicit val f: Previews = setUp(files)
        val (open, _, _) = f.rounds
        val r = open.getId
        uploaded()
        require(status(post(app, Some(f.email("admin")), submit(r), narrowed: _*)) == SEE_OTHER)
        val filterOnly = shown(app, r, latest(r).id, "outside")
        storeWindow(r, april)
        require(status(post(app, Some(f.email("admin")), submit(r), dated("none"): _*)) == SEE_OTHER)
        val removed = shown(app, r, latest(r).id, "outside")
        require(status(post(app, Some(f.email("admin")), submit(r), may: _*)) == SEE_OTHER)
        val moved = shown(app, r, latest(r).id, "outside")
        def hidden(d: Document) = (d.select("#round-source-preview-tab-outside").size === 0) and
          (d.select("#round-source-preview-outside").size === 0) and (d.select(
            "#round-source-apply-outside").size === 0) and
          (d.select("#round-source-preview-tab-added[aria-current=page]").size === 1)
        hidden(filterOnly) and hidden(removed) and
          (moved.select("#round-source-preview-tab-outside[aria-current=page]").size === 1) and
          (moved.select("#round-source-preview-outside").size === 1)
      }
    }

    "say under the fields of a round saved with the contest's dates that the contest has no upload period now" in {
      val files = previewFiles()
      testDbAppFaking(Fakes.commons(files.commons)) { app =>
        implicit val f: Previews = setUp(files)
        val (open, _, _) = f.rounds
        val r = open.getId
        val contestDates = UploadWindow.of(UploadWindow.Contest, day("2026-04-01"),
          day("2026-06-30"), kyiv)
        storeWindow(r, contestDates)
        val m = messages(app)
        val form = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), edit(r))))
        form.select("#round-rules-files #upload-contest-changed").text ===
          m("round.upload.contest.gone", UploadDates.window(contestDates)(m))
      }
    }

    "preview a form without the choice by the round's own window; Preview again of a preview out of date carries its rule" in {
      val files = previewFiles()
      testDbAppFaking(Fakes.commons(files.commons)) { app =>
        implicit val f: Previews = setUp(files)
        val (open, _, _) = f.rounds
        val r = open.getId
        uploaded()
        storeWindow(r, april)
        // an older page: no upload fields
        require(status(post(app, Some(f.email("admin")), submit(r), narrowed: _*)) == SEE_OTHER)
        val old = SourcePreview.proposedOf(latest(r), Round.findById(r).get).uploadWindow
        require(status(post(app, Some(f.email("admin")), submit(r), may: _*)) == SEE_OTHER)
        val pv = latest(r).id
        // another window saved since: the preview out of date, its Preview again posts May again
        storeWindow(r,
          UploadWindow.of(UploadWindow.Custom, day("2026-06-01"),
            day("2026-06-30"), kyiv))
        val stale = shown(app, r, pv, "outside")
        val fields = stale.select("#round-source-preview-again input[type=hidden]").asScala
          .map(e => e.attr("name") -> e.attr("value")).toSeq.filterNot(_._1 == "csrfToken")
        val again = status(post(app, Some(f.email("admin")), submit(r), fields: _*))
        (old must beSome(april)) and (again === SEE_OTHER) and (latest(r).id must be_>(pv)) and
          (SourcePreview.proposedOf(latest(r), Round.findById(r).get).uploadWindow.map(w =>
            (w.firstDay, w.lastDay)) must
            beSome((day("2026-05-01"), day("2026-05-31"))))
      }
    }

    "refuse a stale post of File rules (no section) with a crafted upload rule: 400, the round's window kept" in {
      val files = previewFiles()
      testDbAppFaking(Fakes.commons(files.commons)) { app =>
        implicit val f: Previews = setUp(files)
        val (open, _, _) = f.rounds
        val r = open.getId
        storeWindow(r, april)
        val res = post(app, Some(f.email("admin")), "/admin/rounds/save",
          Seq("id" -> r.toString,
            "contest" -> f.contestId.toString, "number" -> open.number.toString, "roles" -> "jury",
            "voteType" -> "binary",
            "name" -> "Typed", "uploadRuleShown" -> "true", "uploadRule" -> "custom", "uploadFirstDay" -> "2026-02-01",
            "uploadLastDay" -> "2026-02-28") ++ narrowed: _*)
        (status(res) === BAD_REQUEST) and (Round.findById(r).get.uploadWindow must beSome(april))
      }
    }

    /** Commons answering every file's first upload in May but the `june`-th's, in June. */
    def answering(files: Files, june: Option[Int]) = new FakeCommonsSource((1 to 6).map { n =>
      val at = Instant.parse(if (june.contains(n)) "2026-06-10T12:00:00Z" else "2026-05-10T12:00:00Z")
      FakeFile(files.image(n), firstUpload = Some(CommonsSource.FirstUpload(Some(at), Some("Uploader"))))
    })

    /** A top 1 round given out from the open round, no date rule, none of its candidates' first uploads looked up:
      * file 3 approved there ranks first, the others tie at 0 below it. Posts May as its upload dates.
      */
    def topOneDated(app: Application, files: Files): (Previews, Long, Future[Result]) = {
      implicit val f: Previews = setUp(files)
      val (open, _, _) = f.rounds
      val juror = User.findByEmail(f.email("juror")).head
      sql"UPDATE vote SET rate = 1 WHERE round_id = ${open.getId} AND page_id = ${f.files.id(3)}".update()
      val next = TestRoundServices.roundService().createNewRound(
        Round(None, 0, Some("Next"), f.contestId, active = true,
          previous = Some(open.getId.toString), topImages = Some(1),
          topBinaryOrder = Some(BinaryOrder.Default)),
        Seq(juror.getId)).getId
      val body = may.filterNot(p => Set("sourceMode", "topImages")(p._1)) ++ Seq("sourceMode" -> "previous",
        "previousRound[0]" -> open.getId.toString, "topImages" -> "1")
      (f, next, post(app, Some(f.email("admin")), submit(next), body: _*))
    }

    "queue a top N's preview that sets upload dates while its candidates' first uploads are not checked: the job looks them up, then checks the cut [A-37]" in {
      val files = previewFiles()
      testDbAppFaking(Fakes.commons(answering(files, None))) { app =>
        val (_, r, result) = topOneDated(app, files)
        val code = status(result)
        val job = previews(r).headOption.flatMap(p => JobJdbc.findById(p._1))
        (code === SEE_OTHER) and (job.map(_.status) must beSome(JobStatus.Done)) and
          (job.map(j => SourcePreview.stateOf(j).unchecked) must beSome(0L)) and
          (job.map(j => SourcePreview.proposedOf(j, Round.findById(r).get).topImages) must beSome(Some(1)))
      }
    }

    "end that preview with the cut's refusal when the files looked up put the cut inside a tie: nothing proposed, the page says why" in {
      val files = previewFiles()
      testDbAppFaking(Fakes.commons(answering(files, june = Some(3)))) { app =>
        val (built, r, result) = topOneDated(app, files)
        implicit val f: Previews = built
        val code = status(result)
        val job = previews(r).headOption.flatMap(p => JobJdbc.findById(p._1))
        val shown = job.map(j => contentAsString(get(app, Some(f.email("admin")), page(r, j.id)))).getOrElse("")
        // without file 3 (June), files 1, 2, 4, 5 and 6 tie at 0: a top 1 falls inside the tie
        val refusal = messages(app)(TopNCandidates.InTieUpperKey, 1, 1, 5, 5)
        (code === SEE_OTHER) and (job.map(_.status) must beSome(JobStatus.Failed)) and
          (job.flatMap(_.failure).map(_.key) must beSome(TopNCandidates.InTieUpperKey)) and
          (Jsoup.parse(shown).select("#round-source-preview-job").text must contain(refusal)) and
          (Round.findById(r).get.uploadWindow must beNone)
      }
    }
  }

  "the preview page" should {

    "be 404 for another contest's admin, a mismatched round and job, and a distribution job; refused to a juror; writing nothing" in {
      testDbApp { app =>
        implicit val f: Previews = setUp()
        val (open, review, other) = f.rounds
        val r = open.getId
        await(post(app, Some(f.email("admin")), submit(r), narrowed: _*))
        val job = previews(r).head._1
        val fill =
          JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, Seq(r)).get(
            r).get.id
        val before = jobCount
        (status(get(app, Some(f.email("other-admin")), page(r, job))) === NOT_FOUND) and
          (status(get(app, Some(f.email("admin")), page(review.getId, job))) === NOT_FOUND) and
          (status(get(app, Some(f.email("other-admin")), page(other.getId, job))) === NOT_FOUND) and
          (status(get(app, Some(f.email("admin")), page(r, fill))) === NOT_FOUND) and
          (status(get(app, Some(f.email("juror")), page(r, job))) === FORBIDDEN) and
          (status(get(app, Some(f.email("root")), page(r, job))) === OK) and
          (jobCount === before)
      }
    }
  }

  "the preview page and other jurors' votes" should {

    "be 404 to an organizer who is a juror of the open round (any tab); 200 with the tiles' counts to an admin and " +
      "an organizer who isn't" in {
        testDbApp { app =>
          implicit val f: Previews = setUp()
          val (open, _, _) = f.rounds
          val r = open.getId
          val judging = member(f.email("organizer-juror"), "organizer", f.contestId)
          sql"INSERT INTO round_user (user_id, round_id, role, active) VALUES (${judging.getId}, $r, 'jury', TRUE)".update()
          status(post(app, Some(f.email("admin")), submit(r), narrowed: _*))
          val job = previews(r).head._1
          val admin = get(app, Some(f.email("admin")), page(r, job))
          val organizer = get(app, Some(f.email("organizer")), page(r, job))
          val tabs = Seq("unvoted", "voted", "added", "unchanged")
            .map(t => status(get(app, Some(f.email("organizer-juror")), page(r, job, t))))
          (status(admin) === OK) and (contentAsString(admin) must contain("data-tasks=")) and
            (status(organizer) === OK) and (contentAsString(organizer) must contain("data-tasks=")) and
            (tabs must contain(be_===(NOT_FOUND)).forall)
        }
      }
  }

  "an admin who is a juror of the open round" should {

    "be offered the Which files form on File rules, the POST, the page, the job's poll and its Cancel as an admin who isn't (the maintainer, 2026-12-10; the form, the POST and the page were refused)" in {
      testDbApp { app =>
        implicit val f: Previews = setUp()
        val (open, _, _) = f.rounds
        val r = open.getId
        val judging = member(f.email("admin-juror"), "admin", f.contestId)
        sql"INSERT INTO round_user (user_id, round_id, role, active) VALUES (${judging.getId}, $r, 'jury', TRUE)".update()
        val who = Some(f.email("admin-juror"))
        val form = offered(app, f.email("admin-juror"), r)
        val sent = status(post(app, who, submit(r), narrowed: _*))
        val queuedByThem = previews(r)
        val job = queuedByThem.head._1
        val shown = status(get(app, who, page(r, job)))
        val poll = status(get(app, who, s"/admin/jobs/$job"))
        val adminForm = offered(app, f.email("admin"), r)
        val adminPoll = status(get(app, Some(f.email("admin")), s"/admin/jobs/$job"))
        val adminPage = status(get(app, Some(f.email("admin")), page(r, job)))
        val cancel = status(post(app, who, s"/admin/jobs/$job/cancel"))
        (form must beTrue) and (sent === SEE_OTHER) and (queuedByThem.size === 1) and
          (shown === OK) and (poll === OK) and (cancel === SEE_OTHER) and
          (adminForm must beTrue) and (adminPoll === OK) and (adminPage === OK)
      }
    }
  }

  "the preview page of a preview still running" should {

    "show the admin the job's Cancel, and the organizer its state only, without buttons" in {
      testDbApp { app =>
        implicit val f: Previews = setUp()
        val (open, _, _) = f.rounds
        val r = open.getId
        val params = s"{\"roundId\": $r}"
        val job = DB.localTx(implicit s =>
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key,
            status, params, state) VALUES (${SourcePreview.Kind}, ${f.contestId}, 'round', $r, ${SourcePreview.dedupeKey(r)},
            'running', $params, '{"phase": "members"}')""".updateAndReturnGeneratedKey())
        val admin = contentAsString(get(app, Some(f.email("admin")), page(r, job)))
        val organizer = get(app, Some(f.email("organizer")), page(r, job))
        (admin must contain(s"/admin/jobs/$job/cancel")) and (status(organizer) === OK) and
          (contentAsString(organizer) must contain("id=\"round-source-preview-job\"")) and
          (contentAsString(organizer) must not(contain("/admin/jobs/")))
      }
    }
  }

  "the cut list posted from the source edit page" should {

    "refuse a finalized or cancelled round even with the flag (409)" in {
      testDbApp { app =>
        implicit val f: Previews = setUp()
        val (open, _, _) = f.rounds
        setStatus(open, Round.Status.Finalized)
        val finalized = status(cutList(app, f.email("admin"), f.contestId, open.getId, flag = true))
        setStatus(open, Round.Status.Cancelled)
        val cancelled = status(cutList(app, f.email("admin"), f.contestId, open.getId, flag = true))
        (finalized === CONFLICT) and (cancelled === CONFLICT)
      }
    }
  }

  "series admins" should {

    "edit in a contest of their series from their start year, and be refused below it (no account reach): " +
      "the form, the POST and the cut list; with reach, the job's poll and page, also once a juror of the open round (2026-12-10)" in {
        testDbApp { app =>
          val thisYear = Year.now().getValue
          val root =
            TestData.createAccount(User("Root", Unique.email("root"), None, Set(User.ROOT_ROLE), isRoot = true))
          val seriesId =
            ContestSeries.createSeriesTx(Unique.name("Nepal"), Some("wlm"), Some("Nepal"), None, root.getId)
              .toOption.get
          val Seq(old, now) = Seq(2019, thisYear).map { y =>
            val c = TestData.insertContest("Wiki Loves Monuments", y, "Nepal")
            ContestSeries.setSeries(c.getId, Some(seriesId), root.getId, None)
            TestDb.setSource(c.getId, Some(s"Images from ${c.name} $y"))
            val imgs =
              Seq(Image(Unique.pageIds(1).head, s"File:C${c.getId}.jpg", None, None, 3000, 2000, Some("12-345-1")))
            addContestFiles(c.getId, imgs)
            c.getId
          }
          val sa = member(Unique.email("series"), "organizer", contestId = now)
          SeriesAdmins.grant(root, seriesId, sa.getId, None, None) must beRight
          TestData.removeMembership(sa.getId, now)
          val jurorEmail = Unique.email("j")
          val juror = member(jurorEmail, "jury", contestId = now)
          member(s"$jurorEmail-old", "jury", contestId = old)
          val service = TestRoundServices.roundService()
          def openRound(c: Long) = service.createNewRound(Round(None, 0, Some("Open"), c, active = true),
            User.findByContest(c).filter(_.hasRole("jury")).flatMap(_.id)).getId
          val (rNow, rOld) = (openRound(now), openRound(old))
          def as(c: Long, path: String) = route(app,
            FakeRequest(GET, path).withSession(Secured.UserName -> sa.email,
              Secured.CurrentContestId -> c.toString).withCSRFToken)
            .get
          def postAs(c: Long, path: String, body: (String, String)*) = route(app,
            FakeRequest(POST, path)
              .withSession(Secured.UserName -> sa.email, Secured.CurrentContestId -> c.toString)
              .withFormUrlEncodedBody(body: _*).withCSRFToken)
            .get
          val postOld = status(postAs(old, submit(rOld), narrowed: _*))
          val cutOld = status(postAs(old, "/admin/rounds/cut-list", "contest" -> old.toString, "id" -> rOld.toString,
            "sourcePreview" -> "true"))
          // by account reach, no real row: the preview queued, its poll and page shown (the poll's user has no derived
          // role, the rule doesn't need one); once a juror of the open round, both still (the maintainer, 2026-12-10)
          val form = as(now, edit(rNow))
          val queued = status(postAs(now, submit(rNow), narrowed: _*))
          val job = previews(rNow).head._1
          val poll = status(as(now, s"/admin/jobs/$job"))
          val shown = status(as(now, page(rNow, job)))
          sql"INSERT INTO round_user (user_id, round_id, role, active) VALUES (${sa.getId}, $rNow, 'jury', TRUE)".update()
          val pollAsJuror = status(as(now, s"/admin/jobs/$job"))
          val shownAsJuror = status(as(now, page(rNow, job)))
          (juror.id must beSome) and (status(form) === OK) and
            (contentAsString(form) must contain("round-source-preview-submit")) and
            (contentAsString(as(old, edit(rOld))) must not(
              contain("round-source-preview-submit"))) and (postOld === FORBIDDEN) and (cutOld === FORBIDDEN) and
            (previews(rOld) must beEmpty) and (queued === SEE_OTHER) and (poll === OK) and (shown === OK) and
            (pollAsJuror === OK) and (shownAsJuror === OK)
        }
      }
  }

  "the source edit page's CSV file and \"Also add these files to the contest's files\" (the maintainer, 2026-12-02)" should {

    "have them as the round form has them: a multipart form, the File list's upload, the box with its confirmation" in {
      testDbApp { app =>
        implicit val f: Previews = setUp()
        val (open, _, _) = f.rounds
        val r = open.getId
        val off = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), edit(r))))
        DB.localTx(implicit s => Round.setAlsoToContest(r, alsoToContest = true))
        val on = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), edit(r))))
        (off.select("form#round-form").attr("enctype") === "multipart/form-data") and
          (off.select("#source-panel-list input[type=file][name=sourceFile]").size === 1) and
          (off.select("#source-panel-list input[type=checkbox][name=listToContest]").size === 1) and
          (off.select("#source-panel-list input[name=listToContest]").hasAttr("checked") must beFalse) and
          (off.select("#source-panel-list #listToContestConfirmed").size === 1) and
          (off.select("#source-panel-commons_category input[type=checkbox][name=categoryToContest]").size === 1) and
          (off.select("#source-panel-commons_category #categoryToContestConfirmed").size === 1) and
          (off.select(s"input[type=hidden][name=${RoundSourcePreviewController.ToContestShownField}]").size === 1) and
          // the round has it on: ticked, nothing to confirm
          (on.select("#source-panel-list input[name=listToContest]").hasAttr("checked") must beTrue) and
          (on.select("#listToContestConfirmed").isEmpty must beTrue)
      }
    }

    "take an uploaded CSV file as the proposed list, with its refusals on the page again, nothing queued" in {
      val files = previewFiles()
      testDbAppFaking(Fakes.commons(files.commons)) { app =>
        implicit val f: Previews = setUp(files)
        val (open, _, _) = f.rounds
        val r = open.getId
        val fields = listed("") ++ toContest(on = false)
        // a typed list and a file, and a file that isn't UTF-8: refused at the list, the form again
        val both =
          postMultipart(app, Some(f.email("admin")), submit(r), listed(f.files.title(3)) ++ toContest(on = false),
            Some(s"${f.files.title(4)}\n".getBytes("UTF-8")))
        val encoding =
          postMultipart(app, Some(f.email("admin")), submit(r), fields, Some(Array(0xc3, 0x28).map(_.toByte)))
        val bothPage = Jsoup.parse(contentAsString(both))
        val encodingPage = Jsoup.parse(contentAsString(encoding))
        val refusedQueued = previews(r)
        val uploaded = postMultipart(app, Some(f.email("admin")), submit(r), fields,
          Some(s"filename\nImage${f.files.id(3)}.jpg\nImage${f.files.missing}.jpg\n".getBytes("UTF-8")))
        val code = status(uploaded)
        val job = previews(r).head._1
        val version = RoundSourceSnapshot.proposedOf(job)
        (status(both) === BAD_REQUEST) and (bothPage.text must contain("A file and a typed list were both sent")) and
          (status(encoding) === BAD_REQUEST) and (encodingPage.text must contain("The file isn't UTF-8")) and
          (encodingPage.select("form#round-form").attr("enctype") === "multipart/form-data") and
          (refusedQueued must beEmpty) and
          (code === SEE_OTHER) and (version must beSome) and
          (RoundSourceSnapshot.versionInput(version.get).split("\n").count(_.trim.nonEmpty) === 2) and
          (SourcePreview.stateOf(JobJdbc.findById(job).get).diff.ids(SourcePreview.Category.Added) === Seq(
            f.files.missing))
      }
    }

    "carry the box with the preview and show it as part of the change; ask \u201cYes, add them\u201d to turn it on" in {
      val files = previewFiles()
      testDbAppFaking(Fakes.commons(files.commons)) { app =>
        implicit val f: Previews = setUp(files)
        val (open, _, _) = f.rounds
        val r = open.getId
        val unconfirmed =
          post(app, Some(f.email("admin")), submit(r), listed(f.files.title(3)) ++ toContest(on = true): _*)
        val refusedPage = Jsoup.parse(contentAsString(unconfirmed))
        val refusedQueued = previews(r)
        require(status(post(app, Some(f.email("admin")), submit(r),
          listed(f.files.title(3)) ++ toContest(on = true, confirmed = true): _*)) == SEE_OTHER)
        val job = JobJdbc.findById(previews(r).last._1).get
        val shown = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), page(r, job.id, "added"))))
        val row = shown.select("#round-source-preview-to-contest td").asScala.map(_.text)
        (status(unconfirmed) === BAD_REQUEST) and (refusedPage.select("#listToContestConfirmed-error").size === 1) and
          (refusedPage.select("#listToContestConfirmed").attr("aria-invalid") === "true") and
          (refusedPage.select("input[name=listToContest]").hasAttr(
            "checked") must beTrue) and (refusedQueued must beEmpty) and
          (SourcePreview.toContestOf(job) must beSome(SourcePreview.ToContest(on = true, confirmed = true))) and
          (shown.select(
            "#round-source-preview-to-contest th").text === "Also add these files to the contest's files") and
          (row === Seq("No", "Yes")) and
          // no box on the apply form any more
          (shown.select("#round-source-apply-form").size === 1) and
          (shown.select("#round-source-apply-form input[name=alsoToContest]").isEmpty must beTrue)
      }
    }

    "carry nothing for a form posted without the box (an older page), nor for another source" in {
      val files = previewFiles()
      testDbAppFaking(Fakes.commons(files.commons)) { app =>
        implicit val f: Previews = setUp(files)
        val (open, _, _) = f.rounds
        val r = open.getId
        require(status(post(app, Some(f.email("admin")), submit(r),
          listed(f.files.title(3)) :+ ("listToContest" -> "true"): _*)) == SEE_OTHER)
        val older = JobJdbc.findById(previews(r).last._1).get
        require(status(post(app, Some(f.email("admin")), submit(r),
          narrowed ++ toContest(on = true, confirmed = true): _*)) == SEE_OTHER)
        val all = JobJdbc.findById(previews(r).last._1).get
        val allPage = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), page(r, all.id, "added"))))
        (SourcePreview.toContestOf(older) must beNone) and (SourcePreview.toContestOf(all) must beNone) and
          // the round has it off and the change isn't a list: no row
          (allPage.select("#round-source-preview-to-contest").isEmpty must beTrue)
      }
    }
  }
}
