package controllers
package round.source

import db.scalikejdbc.Round
import org.jsoup.Jsoup
import play.api.Application
import play.api.i18n.{Lang, MessagesApi}
import testkit.FixtureRows
import testkit.LogCapture
import testkit.ReadOnlyFixtureSpec
import testkit.SerialGroup
import testkit.SharedWikimedia.Fakes
import ua.org.wikimedia.wlx.jury.UploadWindow

import scala.jdk.CollectionConverters._

/** A distributed round's source preview through the router ([[RoundSourcePreviewController]]), the examples that
  * only read (the fixture built once, testkit.ReadOnlyFixtureSpec): File rules' Which files form for the round's
  * contest's admins and root, read only for its organizers, refused to a juror, an inactive member and another
  * contest's admin, signed out sent to sign in; the POST refused, with nothing queued, to them, to an admin of a
  * retired contest, for a previous round of another contest, without the source choice, for an empty list (File rules
  * again), for a bad upload window and as multipart; the upload dates' fields; the cut list posted from the page.
  * The examples that write, or need a round in another state, are [[RoundSourcePreviewSpec]]'s.
  */
class RoundSourcePreviewReadSpec extends ReadOnlyFixtureSpec[RoundSourcePreviews.Previews] with SerialGroup {
  override protected def serialReason: String =
    "captures every thread's support.event lines, which another spec's would join"

  import RoundSourcePreviews._

  override protected def buildFixture(app: Application): Previews = buildRead()

  override protected def fixtureRows(f: Previews): FixtureRows.Roots =
    FixtureRows.Roots(contests = Set(f.contestId, f.otherContest.getId, f.retired.getId),
      emails = Set(f.email("root")))

  "the source edit form, File rules' Which files of a round given out" should {

    "be shown to the round's contest's admin and root, the File source and Filters, writing nothing" in {
      readApp { app =>
        implicit val f: Previews = fixture
        val (open, _, _) = f.rounds
        val before = jobCount
        val admin = get(app, Some(f.email("admin")), edit(open.getId))
        val root = get(app, Some(f.email("root")), edit(open.getId))
        (status(admin) === OK) and (contentAsString(admin) must contain("id=\"round-source-preview-submit\"")) and
          (contentAsString(admin) must contain("name=\"sourceMode\"")) and
          (contentAsString(admin) must contain(submit(open.getId))) and
          (contentAsString(admin) must contain("name=\"sourcePreview\" value=\"true\"")) and
          (status(root) === OK) and (jobCount === before)
      }
    }

    "be offered to no one else: an organizer reads File rules with no form; a juror, an inactive member, another contest's admin refused File rules (403); sign-in when signed out" in {
      readApp { app =>
        implicit val f: Previews = fixture
        val (open, _, _) = f.rounds
        val r = open.getId
        val organizer = get(app, Some(f.email("organizer")), edit(r))
        (status(organizer) === OK) and (contentAsString(organizer) must not(contain("round-source-preview-submit"))) and
          (status(get(app, Some(f.email("juror")), edit(r))) === FORBIDDEN) and
          (status(get(app, Some(f.email("inactive")), edit(r))) === FORBIDDEN) and
          (status(get(app, Some(f.email("retired-admin")), edit(f.retiredRound.getId))) === FORBIDDEN) and
          (status(get(app, Some(f.email("other-admin")), edit(r))) === FORBIDDEN) and
          // 99999: a round id the database never assigns (generated ids start at 1,000,000, testing practices §2.1a)
          (status(get(app, Some(f.email("admin")), edit(99999L))) === NOT_FOUND) and
          (status(get(app, None, edit(r))) === SEE_OTHER)
      }
    }

    "be File rules' own section, which the review page reaches by its header's File rules tab only (D2, 2026-12-09), not the statistics or the Rounds page; the old address linked by none" in {
      readApp { app =>
        implicit val f: Previews = fixture
        val (open, _, _) = f.rounds
        val r = open.getId
        val review = contentAsString(get(app, Some(f.email("admin")), s"/admin/rounds/$r/files"))
        val unlinked = Seq(s"/roundstat/$r", s"/admin/rounds?contestId=${f.contestId}", s"/admin/rounds/$r/rules",
          s"/admin/rounds/$r/files")
        ((review must not(contain("#round-rules-files"))) +: (review must contain("id=\"round-header-tab-rules\"")) +:
          unlinked.map(p => contentAsString(get(app, Some(f.email("admin")), p)) must not(contain("/source/edit"))))
          .reduce(_ and _)
      }
    }
  }

  "the preview POST" should {

    "be refused to an organizer (403), a juror, inactive members, another contest's admin (404), with nothing queued" in {
      readApp { app =>
        implicit val f: Previews = fixture
        val (open, _, _) = f.rounds
        val r = open.getId
        val retired = f.retiredRound.getId
        (status(post(app, Some(f.email("organizer")), submit(r), narrowed: _*)) === FORBIDDEN) and
          (status(post(app, Some(f.email("juror")), submit(r), narrowed: _*)) === FORBIDDEN) and
          (status(post(app, Some(f.email("inactive")), submit(r), narrowed: _*)) === FORBIDDEN) and
          (status(post(app, Some(f.email("retired-admin")), submit(retired), narrowed: _*)) === FORBIDDEN) and
          (status(post(app, Some(f.email("other-admin")), submit(r), narrowed: _*)) === NOT_FOUND) and
          (status(post(app, None, submit(r), narrowed: _*)) === SEE_OTHER) and (previews(r) must beEmpty) and
          (previews(retired) must beEmpty)
      }
    }

    "be refused to an admin of the contest and of the retired contest, signed into the first, on the retired " +
      "one's round: past the coarse gate, refused by realAdminOf (inContestReal: a retired contest's row opens nothing)" in {
        readApp { app =>
          implicit val f: Previews = fixture
          val retired = f.retiredRound.getId
          val form = offered(app, f.email("dual-admin"), retired)
          val result = status(post(app, Some(f.email("dual-admin")), submit(retired), narrowed: _*))
          // the coarse gate lets them in (an admin in the contest, their session's): the round's own check refuses
          val own = offered(app, f.email("dual-admin"), Round.findByContest(f.contestId).head.getId)
          (form must beFalse) and (result === NOT_FOUND) and (own must beTrue) and (previews(retired) must beEmpty)
        }
      }

    "have no Cancel on File rules, a tab; a refused form shown again on File rules, its Which files with the errors and this page as the preview's origin [task B5]" in {
      readAppFaking(Fakes.commons(fixture.files.commons)) { app =>
        implicit val f: Previews = fixture
        val (open, _, _) = f.rounds
        val r = open.getId
        val page = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), edit(r) + "?from=review")))
        // an empty list, refused: File rules again
        val refused =
          post(app, Some(f.email("admin")), submit(r) + "?from=rules", listed("https://example.org/x"): _*)
        val again = Jsoup.parse(contentAsString(refused))
        (page.getElementById("round-source-edit-cancel") must beNull) and
          (page.select("#round-form").attr("action") === s"/admin/rounds/$r/source/preview?from=rules") and
          (status(refused) === BAD_REQUEST) and (again.getElementById("round-source-edit-cancel") must beNull) and
          (again.select("#round-rules-files form#round-form #round-form-errors").size === 1) and
          (again.select("#round-form").attr("action") === s"/admin/rounds/$r/source/preview?from=rules")
      }
    }

    "refuse a previous round of another contest with a message key and a logged reference, never the check's text" in {
      readApp { app =>
        implicit val f: Previews = fixture
        val (open, _, other) = f.rounds
        val body = narrowed.filterNot(_._1 == "sourceMode") ++
          Seq("sourceMode" -> "previous", "previousRound[0]" -> other.getId.toString)
        val result = post(app, Some(f.email("admin")), submit(open.getId), body: _*)
        val code = status(result)
        val html = contentAsString(result)
        (code === BAD_REQUEST) and (html must contain("The settings could not be checked")) and
          (html must not(contain("not all found"))) and (html must not(contain("requirement"))) and
          (html must beMatching("(?s).*this reference: [0-9a-f]{8}\\..*")) and (previews(open.getId) must beEmpty)
      }
    }

    "refuse a POST without the source choice (an older page or a hand-made request), nothing queued; the error at " +
      "the source's field, logged there" in {
        readApp { app =>
          implicit val f: Previews = fixture
          val (open, _, _) = f.rounds
          val r = open.getId
          val jobs = jobCount
          val required = app.injector.instanceOf[MessagesApi]
            .preferred(Seq(Lang("en")))("round.source.mode.required")
          val body = narrowed.filterNot(p => p._1 == "sourceMode" || p._1 == "sourceControlsShown")
          val (result, lines) = LogCapture.everyThread("support.event") {
            val res = post(app, Some(f.email("admin")), submit(r), body: _*)
            status(res)
            res
          }
          // a form-level error, on File rules again at the source's field (RoundFormErrors.placed), logged at it
          val page = Jsoup.parse(contentAsString(result))
          (status(result) === BAD_REQUEST) and (contentAsString(result) must contain(required)) and
            (page.select("#round-form-errors li a").asScala.map(_.attr("href")).toSeq === Seq("#sourceMode_field")) and
            (page.select("#sourceMode_field").text must contain(required)) and
            (lines("support.event").filter(_.startsWith("form_refused ")).map(l =>
              l.contains("fields=sourceMode ") && l.contains("keys=round.source.mode.required")) === Seq(true)) and
            (previews(r) must beEmpty) and (jobCount === jobs) and (Round.findById(r).flatMap(_.minMpx) must beNone)
        }
      }
  }

  "the upload dates of a round given out (design D, step 5, part 3)" should {

    "show the rule as fields in Which files' form, never the distributed round's lock; an organizer the stored rule as a row" in {
      readAppFaking(Fakes.commons(fixture.files.commons)) { app =>
        implicit val f: Previews = fixture
        val (open, _, _) = f.rounds
        val r = open.getId
        val m = messages(app)
        val admin = Jsoup.parse(contentAsString(get(app, Some(f.email("admin")), edit(r))))
        val organizer = Jsoup.parse(contentAsString(get(app, Some(f.email("organizer")), edit(r))))
        (admin.select("#round-rules-files form#round-form input[type=radio][name=uploadRule]").asScala.map(
          _.attr("value")).toSeq ===
          Seq("none", "contest", "custom")) and
          (admin.select("#round-rules-files form#round-form input[name=uploadRule][checked]").attr(
            "value") === "none") and
          (admin.select("#round-rules-files form#round-form input[type=hidden][name=uploadRuleShown]").attr(
            "value") === "true") and
          (admin.select("#round-rules-files form#round-form input[type=date][name=uploadFirstDay]").size === 1) and
          (admin.select("#round-upload-saved").size === 0) and
          (organizer.select("#round-rules-row-uploadDates").text === m("round.upload.summary.none"))
      }
    }

    "refuse a first day after the last, a malformed day, the contest's dates where it has none: File rules again with what was posted, nothing queued" in {
      readAppFaking(Fakes.commons(fixture.files.commons)) { app =>
        implicit val f: Previews = fixture
        val (open, _, _) = f.rounds
        val r = open.getId
        val m = messages(app)
        def refused(body: Seq[(String, String)], key: String, args: Any*) = {
          val res = post(app, Some(f.email("admin")), submit(r), body: _*)
          val d = Jsoup.parse(contentAsString(res))
          (status(res) === BAD_REQUEST) and
            (d.select("#round-rules-files form#round-form").text must contain(m(key, args: _*))) and
            (d.select("#round-rules-files form#round-form input[name=uploadRule][checked]").attr("value") ===
              body.toMap.apply("uploadRule"))
        }
        val order = dated("custom", "2026-05-31", "2026-05-01")
        val orderPage = Jsoup.parse(contentAsString(post(app, Some(f.email("admin")), submit(r), order: _*)))
        refused(order, EditRound.UploadDaysOrderKey) and
          (orderPage.select("input[name=uploadFirstDay]").attr("value") === "2026-05-31") and
          refused(dated("custom", "2026-13-45", "2026-05-31"), EditRound.UploadDayInvalidKey,
            UploadWindow.MinDay, UploadWindow.MaxDay) and
          refused(dated("contest"), EditRound.UploadNoContestPeriodKey) and (previews(r) must beEmpty)
      }
    }

    "be refused with a changed window to an organizer (403), a juror, an inactive member, another contest's admin, a missing round (404); sign-in when signed out; nothing queued (an admin who judges the open round: as the admin, 2026-12-10)" in {
      readAppFaking(Fakes.commons(fixture.files.commons)) { app =>
        implicit val f: Previews = fixture
        val (open, _, _) = f.rounds
        val r = open.getId
        def as(email: Option[String], round: Long = r) = status(post(app, email, submit(round), may: _*))
        (as(Some(f.email("organizer"))) === FORBIDDEN) and (as(Some(f.email("juror"))) === FORBIDDEN) and
          (as(Some(f.email("inactive"))) === FORBIDDEN) and (as(Some(f.email("other-admin"))) === NOT_FOUND) and
          // 999999: a round id the database never assigns (generated ids start at 1,000,000)
          (as(Some(f.email("admin")), 999999L) === NOT_FOUND) and
          (as(None) === SEE_OTHER) and (previews(r) must beEmpty) and (Round.findById(r).get.uploadWindow must beNone)
      }
    }
  }

  "the cut list posted from the source edit page" should {

    "take a distributed round with the page's flag, as its admin; 409 without the flag" in {
      readApp { app =>
        implicit val f: Previews = fixture
        val (open, _, _) = f.rounds
        (status(cutList(app, f.email("admin"), f.contestId, open.getId, flag = true)) === OK) and
          (status(cutList(app, f.email("admin"), f.contestId, open.getId, flag = false)) === CONFLICT)
      }
    }

    "be refused to an organizer and another contest's admin (403)" in {
      readApp { app =>
        implicit val f: Previews = fixture
        val (open, _, _) = f.rounds
        (status(cutList(app, f.email("organizer"), f.contestId, open.getId, flag = true)) === FORBIDDEN) and
          (status(cutList(app, f.email("other-admin"), f.contestId, open.getId, flag = true)) === FORBIDDEN)
      }
    }
  }

  "the source edit page's CSV file and \"Also add these files to the contest's files\" (the maintainer, 2026-12-02)" should {

    "be refused to an organizer (403), another contest's admin (404) and signed out (to sign in) as multipart, nothing queued" in {
      readApp { app =>
        implicit val f: Previews = fixture
        val (open, _, _) = f.rounds
        val r = open.getId
        val csv = Some(s"${f.files.title(3)}\n".getBytes("UTF-8"))
        val fields = listed("") ++ toContest(on = true, confirmed = true)
        (status(postMultipart(app, Some(f.email("organizer")), submit(r), fields, csv)) === FORBIDDEN) and
          (status(postMultipart(app, Some(f.email("juror")), submit(r), fields, csv)) must beOneOf(FORBIDDEN,
            NOT_FOUND)) and
          (status(postMultipart(app, None, submit(r), fields, csv)) === SEE_OTHER) and
          (previews(r) must beEmpty) and (Round.findById(r).map(_.alsoToContest) must beSome(false))
      }
    }
  }
}
