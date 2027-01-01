package controllers
package round

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.libs.json.Json
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.{RoundDistributionHandler, RoundMembershipHandler, RoundRebalanceHandler}
import services.jobs.{JobJdbc, NewJob}
import testkit.SignIn._
import testkit.TestData
import testkit.{AuthzCast, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.Image
import views.RoundInfoRows

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** What Round info showed (round info plan §5, I2), where it is since design D's step 5 (tasks B2 and B3 of
  * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, question B5): File rules at `…/rounds/{id}/rules`
  * ([[RoundController.rules]]), read for an organizer (name and track, the files' rules, the conflicts of interest), the
  * round form for root and the round's contest's admins; the texts for the jurors, the jurors per file and the rating on
  * Statistics (an organizer's rating line) and on Jurors and voting (its admins'); the files' count on Matching files' tabs;
  * a frozen round's Active or Inactive in the header's state. A juror, an inactive membership, another contest's admin or
  * organizer: the 403 page; signed out: the sign-in page; a missing round: 404. Its old address `…/info` redirects
  * (`RoundRulesPageSpec`). The report's inventory has a row of it per element of the old page.
  */
class RoundInfoPageSpec extends ScopedAppDbSpec {

  private def member(email: String, role: String, contest: Long): User =
    TestData.createAccount(User(email, email, None, Set(role), Some("hash"), Some(contest)))

  /** `cast`'s contests are the example's: `contestId` and `otherId`; the spec's own accounts are at the cast's
    * emails too (`cast.email("auditor")`), so no other example has them.
    */
  private case class Fixture(running: Round, setUp: Round, legacy: Round, other: Round, juror: User, adminJuror: User,
      cast: AuthzCast) {
    def contestId: Long = cast.contest
    def otherId: Long = cast.other
    def member(name: String, role: String, contest: Long = contestId): User =
      RoundInfoPageSpec.this.member(cast.email(name), role, contest)
  }

  /** A contest: a running rated round with its juror and an admin who is a juror of it too, a yes/no round held in
    * review (being set up), an unnamed stopped yes/no round from before round_user (no juror can be added); its admin,
    * organizer, juror and members without access (auditor, no role); another contest with its admin, organizer and round;
    * root.
    */
  private def setUp(): Fixture = {
    val Seq(contestId, otherId) = newContests(2).map(_.getId)
    val cast = AuthzCast(contestId, otherId, inactive = AuthzCast.Inactive.NoRole("norole"),
      others = Seq("admin", "organizer"), tag = Unique.tag())
    val juror = cast.create().juror
    val adminJuror = member(cast.email("admin-juror"), "admin", contestId)
    member(cast.email("auditor"), User.AUDITOR_ROLE, contestId)
    val running = TestData.insertRound(Round(None, 1, Some("Stars"), contestId, active = true,
      status = Some(Round.Status.Active), rates = Round.ratesById(5), distribution = 2, excludeCoi = true,
      directions = Some("Look at the light"), coordinatorNote = Some("Ask the board first"), track = Some("Quality")))
    val setUp = TestData.insertRound(Round(None, 2, Some("Next"), contestId, active = false,
      status = Some(Round.Status.Paused), distributing = true, rates = Round.binaryRound,
      previous = Some(running.getId.toString), prevSelectedBy = Some(2)))
    val legacy = TestData.insertRound(Round(None, 3, None, contestId, active = false, status = Some(Round.Status.Paused)))
    val other =
      TestData.insertRound(Round(None, 1, Some("Elsewhere"), otherId, active = true, status = Some(Round.Status.Active)))
    TestData.addRoundUsers(running,
      Seq(RoundUser(running.getId, juror.getId, "jury", active = true),
        RoundUser(running.getId, adminJuror.getId, "jury", active = true)))
    Fixture(running, setUp, legacy, other, juror, adminJuror, cast)
  }

  private def get(app: Application, email: Option[String], path: String)(implicit cast: AuthzCast): Future[Result] =
    route(app, FakeRequest(GET, path).withHeaders(ACCEPT_LANGUAGE -> "en").signedInTo(cast, email).withCSRFToken).get

  private def page(app: Application, email: String, path: String)(implicit cast: AuthzCast): Document = {
    val result = get(app, Some(email), path)
    status(result) aka s"$email $path" must_== OK
    Jsoup.parse(contentAsString(result))
  }

  /** File rules, Round info's address since design D's step 5. */
  private def info(r: Round) = s"/admin/rounds/${r.getId}/rules"

  /** The round form of `r` (its File rules for those who administer it), not Round info's content. */
  private def isForm(doc: Document, r: Round): Boolean =
    ((doc.select("form#round-form").size == 1 && Option(doc.getElementById("id")).exists(
      _.attr("value") == r.getId.toString)) ||
      // given out: its sections' own forms (task B5 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md)
      doc.select(s"#round-rules-name form input[name=id][value=${r.getId}]").size == 1) &&
      doc.select("section[data-mode=open]").size > 0

  private def text(doc: Document, field: String): String =
    Option(doc.selectFirst(s"dd[data-field=$field]")).fold("")(_.text)

  private def href(doc: Document, css: String): Option[String] = Option(doc.selectFirst(css)).map(_.attr("href"))

  "a round's info page, its authorization [O-12] [A-40]" should {

    "open for root, the contest's admins and organizers; refuse its juror, an inactive membership and another contest's members" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val allowed = Seq(cast.email("root"), cast.email("admin"), cast.email("organizer"), cast.email("admin-juror"))
        val refused = Seq(cast.email("juror"), cast.email("auditor"), cast.email("norole"), cast.email("other-admin"),
          cast.email("other-organizer"))
        forall(allowed)(e => status(get(app, Some(e), info(f.running))) aka e must_== OK) and
          forall(refused)(e => status(get(app, Some(e), info(f.running))) aka e must_== FORBIDDEN) and
          // the other contest's admin reaches their own round's page
          (status(get(app, Some(cast.email("other-admin")), info(f.other))) === OK) and
          (status(get(app, Some(cast.email("admin")), info(f.other))) === FORBIDDEN)
      }
    }

    "keep Round info's count of files where they are now: the count by state on Matching files' tabs (question B5: dropped from File rules), the disqualified ones linked from File rules' conflicts of interest [2026-12-02; task B3]" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val r = f.running.getId
        val Seq(p1, p2, p3) = Unique.pageIds(3)
        TestData.insertImages(Seq(p1, p2, p3).map(id => Image(id, s"File:Info$id.jpg", None, None, 640, 480, None)))
        SQL(
          s"INSERT INTO round_image (round_id, page_id, status) VALUES ($r, $p1, 'in'), ($r, $p2, 'in'), ($r, $p3, 'dq')").update.apply()
        val doc = page(app, cast.email("organizer"), info(f.running))
        val files = page(app, cast.email("organizer"), s"/admin/rounds/$r/files")
        (doc.select("dd[data-field=fileCount]").size === 0) and
          (files.select("#round-review-tabs").text must contain("2")) and
          (doc.select("a#round-header-tab-files").attr("href") === s"/admin/rounds/$r/files") and
          // the disqualified ones to Matching files' Disqualified tab, which says why
          (doc.select("#round-rules-coi #round-rules-files-dq-link").attr(
            "href") === s"/admin/rounds/$r/files?tab=dq") and
          (doc.select("#round-rules-files-dq-link").text === "1 disqualified")
      }
    }

    "send the signed out to the sign-in page, and answer 404 for a missing round" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val signedOut = get(app, None, info(f.running))
        // 999: a round id the database never assigns (generated ids start at 1,000,000, testing practices §2.1a)
        val missing = get(app, Some(cast.email("root")), "/admin/rounds/999/rules")
        (status(signedOut) === SEE_OTHER) and (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (status(missing) === NOT_FOUND)
      }
    }

    "give the admins and root the round form there, an organizer File rules read, with no form [design D, step 5, task B3: the Edit links' places are the form's own]" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val admin = page(app, cast.email("admin"), info(f.running))
        val root = page(app, cast.email("root"), info(f.running))
        val organizer = page(app, cast.email("organizer"), info(f.running))
        (isForm(admin, f.running) must beTrue) and (isForm(root, f.running) must beTrue) and
          // the places the Edit links opened: the form's name and conflicts of interest; the texts and the rating are
          // Jurors and voting's (question B3), no pointer to them on File rules
          (Seq("name_field", "excludeCoi_field").map(id => Option(admin.getElementById(id)).isDefined) === Seq(true,
            true)) and
          (admin.select("#round-form-texts-link, #round-form-rating-link").size === 0) and
          // File rules, the page's own tab, as text for both
          (admin.select("span#round-header-tab-rules[aria-current=page]").size === 1) and
          (organizer.select("span#round-header-tab-rules[aria-current=page]").size === 1) and
          (organizer.select("#round-frame form, a#round-header-tab-rules, .wlx-rules-reason").size === 0) and
          // no jury link for an organizer: Jurors and voting is for those who administer the round
          (organizer.select("a[href*='/jurors']").size === 0) and
          forall(Seq(admin, organizer)) { d =>
            (href(d, "#round-header-tab-stat") must beSome(s"/roundstat/${f.running.getId}")) and
              (href(d, "#round-header-tab-files") must beSome(s"/admin/rounds/${f.running.getId}/files")) and
              (d.select("h1").asScala.map(_.id).toSeq === Seq("round-header-name")) and
              (href(d, "#round-rules-conflicts-link") must beSome(
                s"/admin/rounds/${f.running.getId}/files?tab=dq#coi")) and
              (d.select("section.wlx-rules-section h2").asScala.map(_.id).toSeq.take(3) ===
                Seq("round-rules-name-heading", "round-rules-files-heading", "round-rules-coi-heading"))
          }
      }
    }

    "show the settings where they are now: name, track, the files' rules and the conflicts of interest on File rules read; the texts on Statistics; the jurors per file and the rating on Statistics (question B5)" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val doc = page(app, cast.email("organizer"), info(f.running))
        val stat = page(app, cast.email("organizer"), s"/roundstat/${f.running.getId}")
        val sections = doc.select("section.wlx-rules-section").asScala.map(_.id).toSeq
        (sections === Seq("round-rules-name", "round-rules-files", "round-rules-coi")) and
          (text(doc, "name") === "Stars") and (text(doc, "track") === "Quality") and
          (text(doc, "excludeCoi") must startWith("Yes")) and
          // no previous rounds: their vote filters left out
          (doc.select("dd[data-field=prevSelectedBy]").size === 0) and
          (doc.select("dt[data-field=category]").text must startWith("Category")) and
          // the texts for the jurors (snippets/roundDetails), the jurors per file and the rating on Statistics
          (stat.select("#round-directions").text === "Look at the light") and
          (stat.select("#round-coordinator-note").text === "Ask the board first") and
          (stat.select("#round-quorum-line").text must contain("2")) and
          (stat.select("#round-stat-rating [data-field=worstMark]").size === 1)
      }
    }

    "give an admin of a distributed round Edit source and filters in its File rules, an admin juror of it the same form (2026-12-10: no own-votes reason), its texts on Jurors and voting; an organizer the values with neither [design D, step 5: Round info's links moved to the form's]" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val admin = page(app, cast.email("admin"), info(f.running))
        val adminJuror = page(app, cast.email("admin-juror"), info(f.running))
        val organizer = page(app, cast.email("organizer"), info(f.running))
        // its Which files the source edit page's form (task B5): open, posting to the preview
        (admin.select(
          s"#round-rules-files[data-mode=open] form#round-form[action^=/admin/rounds/${f.running.getId}/source/preview]").size === 1) and
          (page(app, cast.email("admin"), s"/admin/rounds/${f.running.getId}/jurors").select(
            "#round-jurors-texts").size === 1) and
          (admin.select("a[href*='/add-juror'], a[href*='/quorum']").size === 0) and
          (isForm(adminJuror, f.running) must beTrue) and
          (adminJuror.select(
            s"#round-rules-files[data-mode=open] form#round-form[action^=/admin/rounds/${f.running.getId}/source/preview]").size === 1) and
          // no reason under its Which files (a refusal would say it there), as the admin's
          (adminJuror.select("#round-rules-files-reason").size === 0) and
          (admin.select("#round-rules-files-reason").size === 0) and
          // the organizer: no form posting to the preview, no button
          (organizer.select(
            "form[action*='/source/preview'], #round-source-preview-submit, a[href*='/source/edit']").size === 0) and
          // a round given out: the upload dates as fields of its Which files' form, posted to the preview (design D,
          // step 5, part 3)
          (admin.select("#round-rules-files #round-upload-saved").size === 0) and
          (admin.select("#round-rules-files form#round-form input[type=radio][name=uploadRule]").size === 3)
      }
    }

    "give an admin of a round being set up its form with Re-apply; an organizer its rows, its previous round on that round's File rules" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val admin = page(app, cast.email("admin"), info(f.setUp))
        val doc = page(app, cast.email("organizer"), info(f.setUp))
        val prev = Option(doc.selectFirst(s"dd[data-field=previous] a[data-round=${f.running.getId}]"))
        (isForm(admin, f.setUp) must beTrue) and (Option(admin.getElementById("sourceMode_field")) must beSome) and
          (prev.map(_.attr("href")) must beSome(info(f.running))) and
          (text(doc, "prevSelectedBy") === "2") and
          (doc.select(".wlx-rules-reason, #round-frame form").size === 0) and
          // a yes/no round's rating on Statistics: no file score, worst mark or criteria
          (page(app, cast.email("organizer"), s"/roundstat/${f.setUp.getId}").select(
            "#round-stat-rating [data-field=worstMark], #round-stat-rating [data-field=criteria]").size === 0)
      }
    }

    "show an organizer the rating on Statistics without the lock's reason, which its admins read on Jurors and voting in the rule's words: the first reason that holds (2026-12-04)" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val stat = page(app, cast.email("organizer"), s"/roundstat/${f.running.getId}")
        val jurors = page(app, cast.email("admin"), s"/admin/rounds/${f.running.getId}/jurors")
        (stat.select("#round-stat-rating [data-field=rates]").text must contain("Rating")) and
          (stat.select("#round-stat-rating .wlx-locked-reason").size === 0) and
          // a rated round: its vote type read only in the section's form, the reason under it
          (jurors.select("#round-jurors-rating #voteType_help").text ===
            "The vote type and the highest rate can’t change: round “Next” takes this round’s files.")
      }
    }

    "give an admin of a round whose change is half applied the source's own note in its form; an organizer neither reason nor link" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        DB.localTx { implicit s =>
          val state = """{"phase": "remove", "committed": true, "sourceVersion": 999999}"""
          val params =
            s"""{"roundId": ${f.running.getId}, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Why"}"""
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
                VALUES (${RoundMembershipHandler.Kind}, ${f.contestId}, 'round', ${f.running.getId}, 'failed', $params, $state)""".update()
        }
        val admin = page(app, cast.email("admin"), info(f.running))
        val organizer = page(app, cast.email("organizer"), info(f.running))
        (admin.select("#round-form-source-edit").size === 0) and
          (admin.select("#round-rules-files-reason #round-form-source-half-applied").size === 1) and
          // the conflicts of interest read, with why (task B5: its own Save refused, RoundActions' round-coi-save)
          (admin.select("#round-rules-coi[data-mode=read] .wlx-rules-reason").text must contain("half applied")) and
          (organizer.select(".wlx-rules-reason, #round-form-source-half-applied").size === 0)
      }
    }

    "show each of File rules' read sections' rows from RoundInfoRows, in its order" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val doc = page(app, cast.email("organizer"), info(f.running))
        // the rows not of a logged setting: the file source
        val extra = Set("source")
        forall(Seq("name" -> RoundInfoRows.Round, "files" -> RoundInfoRows.Files,
          "coi" -> RoundInfoRows.Conflicts)) { case (id, fields) =>
          val shown =
            doc.select(s"#round-rules-$id dd[data-field]").asScala.map(_.attr("data-field")).toSeq.filterNot(extra)
          (shown aka id must not(beEmpty)) and (shown === fields.filter(shown.contains)) and
            ((!Set("name", "coi")(id) || shown == fields) aka s"$id: all its rows" must beTrue)
        }
      }
    }

    "switch the session to the round's contest on a page GET, never on a script's request" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val both = f.member("both", "admin")
        TestData.addMembership(both.getId, f.otherId, "organizer")
        def open(headers: (String, String)*) = route(app,
          FakeRequest(GET, info(f.other)).withHeaders(headers: _*)
            .withSession(Secured.UserName -> both.email, Secured.CurrentContestId -> f.contestId.toString).withCSRFToken)
          .get
        val pageGet = open(ACCEPT_LANGUAGE -> "en")
        val script = open(ACCEPT_LANGUAGE -> "en", "Sec-Fetch-Mode" -> "cors")
        (status(pageGet) === OK) and (session(pageGet).get(Secured.CurrentContestId) must beSome(
          f.otherId.toString)) and
          (status(script) === OK) and (session(script).get(Secured.CurrentContestId) must not(beSome(f.otherId.toString)))
      }
    }

    "escape the round's texts" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        TestData.setRoundDetails(f.running.getId, Some("<b>bold</b> & more"), Some("<script>x</script>"), None)
        // the texts for the jurors on Statistics (question B5)
        val result = get(app, Some(cast.email("organizer")), s"/roundstat/${f.running.getId}")
        val doc = Jsoup.parse(contentAsString(result))
        (contentAsString(result) must contain("&lt;b&gt;bold&lt;/b&gt;")) and
          (doc.select("#round-directions b, #round-coordinator-note script").size === 0) and
          (doc.select("#round-directions").text === "<b>bold</b> & more")
      }
    }

    "name an unnamed round once, and give the file source without its \"Source:\"" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val doc = page(app, cast.email("organizer"), info(f.legacy))
        // the round's header names it, the page's h2 names the page (design D, step 3, part 2)
        (doc.select("h1").text === s"Round ${f.legacy.number}") and (doc.select(
          "h2#round-rules-name-heading").text === "Name and track") and
          (text(doc, "source") must not(startWith("Source"))) and (text(doc, "source") must not(beEmpty[String]))
      }
    }

    "show an organizer the rating of a stopped yes/no round a later round takes on Statistics, with no reason and no link; its admin the reason on Jurors and voting, its File rules the form" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        TestData.insertRound(Round(None, 4, Some("Later"), f.contestId, previous = Some(f.legacy.getId.toString)))
        val stat = page(app, cast.email("organizer"), s"/roundstat/${f.legacy.getId}")
        val jurors = page(app, cast.email("admin"), s"/admin/rounds/${f.legacy.getId}/jurors")
        (stat.select("#round-stat-rating [data-field=rates]").text must contain("Yes/No")) and
          (stat.select("#round-stat-rating a:not(.help-link)").size === 0) and
          (jurors.select("#round-jurors-rates-note").text must not(beEmpty[String])) and
          (isForm(page(app, cast.email("admin"), info(f.legacy)), f.legacy) must beTrue)
      }
    }
    "leave the session on the round's contest when the user came in through another (CodeRabbit on #287)" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val a = newContest().getId
        // a juror of A, the session's contest, and an organizer of B and C: the builder's coarse permission lets them
        // in through one of B and C; the round's own contest must be the session's after the page
        val abc = f.member("abc", "jury", a)
        TestData.addMembership(abc.getId, f.contestId, "organizer")
        TestData.addMembership(abc.getId, f.otherId, "organizer")
        def contestAfter(path: String, headers: (String, String)*) = {
          val result = route(app,
            FakeRequest(GET, path).withHeaders(ACCEPT_LANGUAGE -> "en").withHeaders(headers: _*)
              .withSession(Secured.UserName -> abc.email, Secured.CurrentContestId -> a.toString).withCSRFToken)
            .get
          (status(result), session(result).get(Secured.CurrentContestId))
        }
        val script = "Sec-Fetch-Mode" -> "cors"
        // both orders, whichever of B and C the coarse check finds first; the statistics as Round info
        (contestAfter(info(f.running)) === ((OK, Some(f.contestId.toString)))) and
          (contestAfter(info(f.other)) === ((OK, Some(f.otherId.toString)))) and
          (contestAfter(s"/roundstat/${f.running.getId}") === ((OK, Some(f.contestId.toString)))) and
          (contestAfter(s"/roundstat/${f.other.getId}") === ((OK, Some(f.otherId.toString)))) and
          // the review page switches the same way
          (contestAfter(s"/admin/rounds/${f.running.getId}/files") === ((OK, Some(f.contestId.toString)))) and
          (contestAfter(s"/admin/rounds/${f.other.getId}/files") === ((OK, Some(f.otherId.toString)))) and
          // a script's request switches nothing, the action's nor the builder's
          forall(
            Seq(info(f.running), info(f.other), s"/roundstat/${f.running.getId}", s"/roundstat/${f.other.getId}")) {
            p =>
              // no session written (None), or the request's own contest kept as it was
              contestAfter(p, script)._2.forall(_ == a.toString) aka p must beTrue
          } and
          // 999: a round id the database never assigns (testing practices §2.1a)
          (contestAfter("/admin/rounds/999/rules")._1 === NOT_FOUND)
      }
    }

    "show the header's Stop on an open round to its admin on File rules, posting it as its origin, and land there with its message; its success, error and warning shown [design D, step 3, part 2; step 5]" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val r = f.running.getId
        val doc = page(app, cast.email("admin"), info(f.running) + "?status=active")
        val stop = Option(doc.selectFirst("#round-header-start-stop form"))
        val fields = stop.toSeq.flatMap(_.select("input[name]").asScala).filterNot(_.attr("name") == "csrfToken")
          .map(i => i.attr("name") -> i.attr("value"))
        val pressed = route(app,
          FakeRequest(POST, stop.fold("/admin/setround")(_.attr("action"))).withFormUrlEncodedBody(fields: _*)
            .withSession(Secured.UserName -> cast.email("admin"),
              Secured.CurrentContestId -> f.contestId.toString).withCSRFToken)
          .get
        val flashed = route(app,
          FakeRequest(GET, info(f.running)).withSession(Secured.UserName -> cast.email("admin"))
            .withFlash("success" -> "Done here", "error" -> "Refused here",
              RoundController.WarningFlash -> "Warned here").withCSRFToken)
          .get
        val landed = Jsoup.parse(contentAsString(flashed))
        val organizer = page(app, cast.email("organizer"), info(f.running))
        (fields.toMap.get("from") must beSome("rules")) and (fields.toMap.get("setActive") must beSome("false")) and
          (redirectLocation(pressed) must beSome(s"/admin/rounds/$r/rules?status=active")) and
          (roundDao.findById(r).get.active must beFalse) and
          (Seq("flash-success", "flash-error", "flash-warning").map(i =>
            Option(landed.getElementById(i)).map(_.text)) ===
            Seq(Some("Done here"), Some("Refused here"), Some("Warned here"))) and
          // an organizer: the header's state, no button
          (organizer.select("#round-header form").size === 0) and
          (organizer.getElementById("round-header-state") must not(beNull))
      }
    }

    "name the job holding the round in its state" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val root = User.findByEmail(cast.email("root")).head
        JobJdbc.insert(
          NewJob(RoundRebalanceHandler.Kind, contestId = Some(f.contestId),
            subjectType = Some(RoundDistributionHandler.SubjectType), subjectId = f.running.id,
            dedupeKey = Some(RoundDistributionHandler.dedupeKey(f.running.getId)), params = Json.obj("add" -> 0),
            createdBy = root.id),
          owner = None)(AutoSession)
        DB.localTx { implicit s => Round.lock(Seq(f.running.getId)); Round.freeze(Seq(f.running.getId)) }
        val doc = page(app, cast.email("organizer"), info(f.running))
        // the header's state (design D, step 3, part 2): the page's own status line is gone
        (doc.select("#round-header-state").text must contain("a juror is being added")) and
          (doc.select("#round-header-state").text must not(contain("{0}"))) and
          (doc.select("#round-header-state-badge").size === 0)
      }
    }

    "say the round's vote type in words on Statistics' rating line, for an organizer (Round info's type and icon; question B5)" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        def line(r: Round) = page(app, cast.email("organizer"), s"/roundstat/${r.getId}").select(
          "#round-stat-rating [data-field=rates]").text
        val commentsOnly = TestData.insertRound(Round(None, 4, Some("Notes"), f.contestId, active = false,
          status = Some(Round.Status.Paused), rates = Round.commentsOnlyRound))
        (line(f.running) must contain("Rating")) and (line(f.setUp) must contain("Yes/No")) and
          (line(commentsOnly) must contain("Comments only"))
      }
    }
  }

  "the pages linking to a round's info [O-12] [A-40]" should {

    "be File rules: the Rounds page's File rules in each row's menu (its Round info button gone), the statistics' and the review page's File rules tab for an organizer, the page's own tab as text for an admin [design D, step 5]" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val rounds = page(app, cast.email("admin"), s"/admin/rounds?contestId=${f.contestId}")
        val stat = page(app, cast.email("organizer"), s"/roundstat/${f.running.getId}")
        val review = page(app, cast.email("organizer"), s"/admin/rounds/${f.running.getId}/files")
        val form = page(app, cast.email("admin"), info(f.running))
        (rounds.select("a.round-info-link, a.round-edit-link").size === 0) and
          (rounds.select(".round-tabs-menu li[data-tab=rules] > a").asScala.map(_.attr("href")).toSet === Set(
            info(f.running), info(f.setUp), info(f.legacy))) and
          (href(stat, "#round-header-tab-rules") must beSome(info(f.running))) and
          (review.select(s"a[href^='/admin/rounds/${f.running.getId}/rules']").asScala.map(_.id).toSeq === Seq(
            "round-header-tab-rules")) and
          (form.select("#round-header-tab-rules[aria-current]").size === 1) and
          (form.select("a#round-header-tab-rules").size === 0)
      }
    }

    "have the round's pages as the header's tabs, the jurors per file as text above the jurors table, and none of the jury's changes" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val stat = page(app, cast.email("admin"), s"/roundstat/${f.running.getId}?status=active")
        val organizer = page(app, cast.email("organizer"), s"/roundstat/${f.running.getId}")
        val row = stat.getElementById("round-quorum-line").parent
        val organizerRow = organizer.getElementById("round-quorum-line").parent
        def tabs(doc: Document) = doc.select("#round-header-menu [id^=round-header-tab-]").asScala.map(_.id).toSeq
        // the jury's changes are made on Jurors and voting (part 2 of docs/plans/2026-12-04-jurors-and-voting.md)
        val changes =
          "#round-juror-add-link, #round-quorum-link, #round-quorum-own-juror, a.round-juror-share, a.round-juror-reassign"
        // the round's other pages are the header's tabs (design D, step 3): the row has no link of them any more
        (tabs(stat) === Seq("round-header-tab-rules", "round-header-tab-files", "round-header-tab-jurors",
          "round-header-tab-stat")) and
          (stat.select("#round-stat-info, #round-stat-edit, #round-stat-jurors").size === 0) and
          (row.select("a").size === 0) and
          // the filter kept, no origin: the page has no Back
          (stat.select("#round-header-tab-jurors").attr(
            "href") === s"/admin/rounds/${f.running.getId}/jurors?status=active") and
          (row.select("#round-quorum-line").size === 1) and (row.select("#round-quorum-line a").size === 0) and
          (stat.select("#round-stat-table-actions").size === 0) and
          (stat.select(changes).size === 0) and
          // an organizer: File rules (Round info), Matching files and Statistics, and the number, as before
          (tabs(organizer) === Seq("round-header-tab-rules", "round-header-tab-files", "round-header-tab-stat")) and
          (organizerRow.select("a").size === 0) and
          (organizerRow.select("#round-quorum-line").text === row.select("#round-quorum-line").text) and
          (organizer.select(changes).size === 0)
      }
    }

    "open the round form's section a link names (`section`, which the retired …/edit carries on)" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val files = page(app, cast.email("admin"), s"/admin/rounds/${f.setUp.getId}/rules?section=files")
        val plain = page(app, cast.email("admin"), s"/admin/rounds/${f.setUp.getId}/rules")
        (files.select("#collapseImageFiltering.show").size === 1) and
          (plain.select("#collapseImageFiltering.show").size === 0)
      }
    }
  }
}
