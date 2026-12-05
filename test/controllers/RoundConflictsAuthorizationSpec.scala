package controllers

import controllers.CsrfTestApp.{token, withCsrfApp}
import db.scalikejdbc._
import org.intracer.wmua.Image
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A round's conflicts page and its forms (P1b, [[RoundConflictsController]]): the page for
  * its contest's admins, organizers (read only) and root; disqualify and requalify for its
  * contest's admins and root, checked in the round's contest, POSTs with the CSRF token,
  * refused while the round is open. Nothing is written when refused.
  */
class RoundConflictsAuthorizationSpec extends PlaySpecification with PlayTestDb {

  sequential

  private val contestId = 10L

  private def member(email: String, role: String, contest: Long = contestId, account: Option[String] = None): User =
    User.create(User(email, email, None, Set(role), Some(services.PasswordHasher.default.hash("secret")), Some(contest),
      wikiAccount = account))

  /** Contest 10: files 1 and 2 by its board member, 3 by nobody, in a stopped round with its
    * juror's votes; its organizer and admin; contest 20 with its own admin and round; root.
    */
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

  private def page(r: Long) = s"/admin/rounds/$r/conflicts"
  private def disqualify(r: Long) = s"/admin/rounds/$r/conflicts/disqualify"
  private def requalify(r: Long) = s"/admin/rounds/$r/conflicts/requalify"

  private val both = Seq("pageId[]" -> "1", "pageId[]" -> "2")
  private val mistaken = "reason" -> RoundConflicts.RequalifyReason.MistakenMatch

  "a round's conflicts page [A-10]" should {

    "list its conflicts to its contest's admin with the forms, and to its organizer without them" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val admin = get(app, "admin@example.com", page(r))
        val organizer = get(app, "organizer@example.com", page(r))
        (status(admin) === OK) and (contentAsString(admin) must contain("data-coi-match=\"1\"")) and
          (contentAsString(admin) must contain("Board member — Board")) and
          (contentAsString(admin) must contain(disqualify(r))) and
          (contentAsString(admin) must contain("name=\"pageId[]\"")) and
          (status(organizer) === OK) and (contentAsString(organizer) must contain("data-coi-match=\"2\"")) and
          (contentAsString(organizer) must not(contain(disqualify(r)))) and
          (contentAsString(organizer) must not(contain("name=\"pageId[]\"")))
      }
    }

    "name each person's role in the user's language, never by its code" in {
      testDbApp { app =>
        val (round, _) = setUp()
        // a second juror, the author of file 4, in the round
        val juror = member("juror2@example.com", "jury", account = Some("Juror one"))
        imageDao.batchInsert(Seq(Image(4L, "File:Image4.jpg", None, None, 640, 480, Some("12-345-4"), author = Some("Juror one"))))
        VoteJdbc.create(4L, 0, juror.getId, round.getId)
        def text(lang: String): String = contentAsString(route(app, FakeRequest(GET, page(round.getId))
          .withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> contestId.toString)
          .withHeaders("Accept-Language" -> lang).withCSRFToken).get)
        val (en, fr) = (text("en"), text("fr"))
        // disqualified, the files keep the stored detail ("Juror one — jury"), shown translated
        val dqStatus = status(post(app, Some("admin@example.com"), disqualify(round.getId), "pageId[]" -> "1", "pageId[]" -> "4"))
        val stored = RoundImageJdbc.disqualified(round.getId).flatMap(_.detail).sorted
        def disqualifiedTable(html: String) = html.substring(html.indexOf("id=\"coi-disqualified\""))
        val (enDq, frDq) = (disqualifiedTable(text("en")), disqualifiedTable(text("fr")))
        (en must contain("Juror one — Juror")) and (en must contain("Board member — Board")) and
          (en must not(contain("— jury"))) and (en must not(contain("— board"))) and
          (fr must contain("Juror one — Juré")) and (fr must not(contain("— jury"))) and
          (dqStatus === SEE_OTHER) and (stored === Seq("Board member — board", "Juror one — jury")) and
          (enDq must contain(": Juror one — Juror")) and (enDq must contain(": Board member — Board")) and
          (frDq must contain(": Juror one — Juré")) and (frDq must contain(": Board member — Conseil d&#x27;administration")) and
          (frDq must not(contain("— jury"))) and (frDq must not(contain("— board")))
      }
    }

    "be refused to a juror, the board and another contest's admin; 404 for a missing round" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        (status(get(app, "juror@example.com", page(r))) === FORBIDDEN) and
          (status(get(app, "board@example.com", page(r))) === FORBIDDEN) and
          (status(get(app, "other-admin@example.com", page(r))) === FORBIDDEN) and
          (status(get(app, "admin@example.com", page(99999L))) === NOT_FOUND)
      }
    }

    "show root the page, and the round form its link" in {
      testDbApp { app =>
        val (round, _) = setUp()
        (status(get(app, "root@example.com", page(round.getId))) === OK) and
          (contentAsString(get(app, "admin@example.com", s"/admin/rounds/edit?contestId=$contestId&id=${round.getId}")) must
            contain(page(round.getId)))
      }
    }

    "keep the page that opened it and the filter through its forms, with no Back of its own: the header's Matching files tab, marked, leads back to the round's files, with the filter [D1, 2026-12-02; design D, step 3, part 2]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        def doc(email: String, query: String) = org.jsoup.Jsoup.parse(contentAsString(get(app, email, page(r) + query)))
        val form = s"/admin/rounds/edit?id=$r&contestId=$contestId"
        val adminDoc = doc("admin@example.com", "?from=info&status=active&type=rated")
        val organizerDoc = doc("organizer@example.com", "?from=stat&status=active")
        def tab(d: org.jsoup.nodes.Document, id: String) =
          Option(d.selectFirst(s"a#round-header-tab-$id")).map(a => (a.attr("href"), a.attr("aria-current")))
        // a disqualify keeps them (the form's hidden fields) on its way back to the page
        val dq = post(app, Some("admin@example.com"), disqualify(r), (both ++ Seq("from" -> "info", "status" -> "active")): _*)
        (adminDoc.getElementById("coi-round-back") must beNull) and (organizerDoc.getElementById("coi-round-back") must beNull) and
          // the page belongs to Matching files: its tab a link to it, marked; the review page without the Status
          (tab(adminDoc, "files") must beSome((s"/admin/rounds/$r/review?type=rated", "true"))) and
          (tab(organizerDoc, "files") must beSome((s"/admin/rounds/$r/review", "true"))) and
          // File rules: the form for its admin, its way back the page of the tab this page belongs to, Matching files (no
          // origin names this page: fix round 1, item 4), Round info for its organizer
          (tab(adminDoc, "rules") must beSome((s"$form&from=review&status=active&type=rated", ""))) and
          (tab(organizerDoc, "rules") must beSome((s"/admin/rounds/$r/info?status=active", ""))) and
          (adminDoc.select("#coi-disqualify input[name=from]").attr("value") === "info") and
          (adminDoc.select("#coi-disqualify input[name=status]").attr("value") === "active") and
          (redirectLocation(dq) must beSome(s"${page(r)}?from=info&status=active"))
      }
    }

    "take no crafted origin: no from field in its forms and no link built from it, only names [fix round 1, item 5]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val html = contentAsString(get(app, "admin@example.com", page(r) + "?from=%2F%2Fevil.example&status=active"))
        val doc  = org.jsoup.Jsoup.parse(html)
        // not by seeing nothing: the forms are there, keeping the filter
        (doc.select("#coi-disqualify, #coi-requalify").size must be_>(0)) and
          (doc.select("form input[name=from]").size === 0) and
          (doc.select("form input[name=status]").asScala.map(_.attr("value")).toSet === Set("active")) and
          // no link or form address built from it: the crafted word is only in the page's own address as the top bar's
          // way back here (returnTo), never a destination
          (doc.select("a[href], form[action]").asScala.filter(e => (e.attr("href") + e.attr("action")).contains("evil") &&
            !e.attr("href").contains("returnTo=")).map(_.outerHtml.take(120)) must beEmpty) and
          (doc.select("input[value*=evil]").asScala.map(_.attr("name")).toSet.subsetOf(Set("returnTo")) must beTrue)
      }
    }

    "be linked from the round's statistics for its organizer and admin, never for a juror" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val stat = s"/roundstat/${round.getId}"
        // its way back is the statistics (RoundOrigin, round flow plan D1)
        val link = s"""id="round-conflicts-link"><a href="${page(round.getId)}?from=stat""""
        (contentAsString(get(app, "organizer@example.com", stat)) must contain(link)) and
          (contentAsString(get(app, "admin@example.com", stat)) must contain(link)) and
          (contentAsString(get(app, "juror@example.com", stat)) must not(contain(page(round.getId))))
      }
    }

    "be named Disqualified files, its conflicts of interest a section (#coi) that the links about them open [2026-12-02]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        def doc(path: String, flash: (String, String)*) = org.jsoup.Jsoup.parse(contentAsString(route(app,
          FakeRequest(GET, path).withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> contestId.toString)
            .withFlash(flash: _*).withCSRFToken).get))
        val conflicts = doc(page(r))
        val stat = doc(s"/roundstat/$r")
        val review = doc(s"/admin/rounds/$r/review")
        val rounds = doc(s"/admin/rounds?contestId=$contestId", "error" -> "x", "coiRound" -> r.toString)
        // the page's full name, as the links to it say it: not its section's "Disqualified files" (final fix wave, B)
        (conflicts.title must startWith("Disqualified files and conflicts of interest: round")) and
          // the round its h1 (the header's), the page's name its h2, its parts h3 (design D, step 3, part 2)
          (conflicts.select("h1").text === "Round “R”") and
          (views.HelpLinksCheck.visibleText(conflicts.selectFirst("h2#coi-round-title")) ===
            "Disqualified files and conflicts of interest") and
          (views.HelpLinksCheck.visibleText(conflicts.selectFirst("h3#coi")) === "Conflicts of interest in the round") and
          // the statistics' link names both, and opens the page at its top
          (stat.select("#round-conflicts-link a").text === "Disqualified files and conflicts of interest") and
          (stat.select("#round-conflicts-link a").attr("href") === s"${page(r)}?from=stat") and
          // the review page's count of conflicts of interest opens their section
          (review.select("#round-review-conflicts a").attr("href") === s"${page(r)}?from=review#coi") and
          // the Rounds page's flash after "Leave out conflicts of interest" on an open round: where to disqualify them
          (rounds.select("#flash-coi-round").text === "Disqualified files and conflicts of interest") and
          (rounds.select("#flash-coi-round").attr("href") must endWith("#coi"))
      }
    }
  }

  "disqualifying and requalifying [A-10]" should {

    "say of a file disqualified for another reason that it is or isn't a conflict now, never \"no longer\" [2026-12-02]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        // left out by a change of the round's files (R4's apply, "disqualify" for voted files), not a conflict
        scalikejdbc.DB.autoCommit { implicit s =>
          scalikejdbc.SQL(s"UPDATE round_image SET status = 'dq', dq_code = 'source', dq_detail = 'job 142', dq_at = NOW(3) WHERE round_id = $r AND page_id = 3").update.apply()
        }
        val now = org.jsoup.Jsoup.parse(contentAsString(get(app, "admin@example.com", page(r))))
          .select("tr[data-dq=3] td").last().text
        (now must not(contain("No longer"))) and (now must beOneOf("—") or startWith("A conflict of interest: ")) and (now must not(contain("Not a conflict")))
      }
    }

    "be linked from Matching files' Disqualified tab, which says why there, and from no other tab [2026-12-02]" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        scalikejdbc.DB.autoCommit { implicit s =>
          scalikejdbc.SQL(s"UPDATE round_image SET status = 'dq', dq_code = 'source', dq_detail = 'job 142', dq_at = NOW(3) WHERE round_id = $r AND page_id = 3").update.apply()
        }
        def tab(status: String) = org.jsoup.Jsoup.parse(contentAsString(get(app, "admin@example.com", s"/admin/rounds/$r/review?status=$status")))
        (tab("dq").select("#round-review-dq-why a").attr("href") must startWith(s"/admin/rounds/$r/conflicts?from=review")) and
          (tab("in").select("#round-review-dq-why").size === 0)
      }
    }

    "work for its contest's admin and root, in the round's contest, with the reason shown" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val first = post(app, Some("admin@example.com"), disqualify(r), both: _*)
        (status(first) === SEE_OTHER) and (redirectLocation(first) must beSome(page(r))) and
          (flash(first).get("success") must beSome(contain("2"))) and
          (disqualified(round) === Seq(1L, 2L)) and (voted(round) === Set(3L)) and
          (contentAsString(get(app, "admin@example.com", page(r))) must contain("data-dq=\"1\"")) and {
            val back = post(app, Some("root@example.com"), requalify(r), "pageId[]" -> "1", mistaken)
            (status(back) === SEE_OTHER) and (disqualified(round) === Seq(2L)) and (voted(round) === Set(1L, 3L))
          } and
          (VoteJdbc.byRound(r).find(_.pageId == 1L).map(_.rate) === Some(1)) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }
    }

    "be refused to a juror, an organizer, the board, another contest's admin (also for this contest's round); nothing written" in {
      testDbApp { app =>
        val (round, other) = setUp()
        val r = round.getId
        val refused = for {
          email <- Seq("juror@example.com", "organizer@example.com", "board@example.com", "other-admin@example.com")
          path <- Seq(disqualify(r), requalify(r))
        } yield (email, path, status(post(app, Some(email), path, both :+ mistaken: _*)))
        (refused.filter(_._3 != FORBIDDEN) must beEmpty) and
          (status(post(app, Some("admin@example.com"), disqualify(other.getId), both: _*)) === FORBIDDEN) and
          (status(post(app, Some("admin@example.com"), disqualify(99999L), both: _*)) === NOT_FOUND) and
          (disqualified(round) must beEmpty) and (voted(round) === Set(1L, 2L, 3L))
      }
    }

    "check a user of two contests in the round's contest, never switching the session on a POST" in {
      testDbApp { app =>
        val (round, other) = setUp()
        val r = round.getId
        // an admin of contest 10 whose session is in contest 20, where they are a juror
        val both = User.findByEmail("admin@example.com").head
        UserContestJdbc.createMembership(both.getId, 20L, "jury") must beTrue
        // a juror of contest 10 who is an admin of contest 20
        val juror = User.findByEmail("juror@example.com").head
        UserContestJdbc.createMembership(juror.getId, 20L, "admin") must beTrue
        def as(email: String, current: Long, method: String, path: String, body: (String, String)*) =
          route(app, FakeRequest(method, path).withFormUrlEncodedBody(body: _*)
            .withSession(Secured.UserName -> email, Secured.CurrentContestId -> current.toString).withCSRFToken).get
        val view = as("admin@example.com", 20L, GET, page(r))
        val posted = as("admin@example.com", 20L, POST, disqualify(r), "pageId[]" -> "1")
        (status(view) === OK) and (status(posted) === SEE_OTHER) and
          (session(posted).get(Secured.CurrentContestId) must not(beSome(contestId.toString))) and
          (disqualified(round) === Seq(1L)) and
          (status(as("juror@example.com", 20L, POST, disqualify(r), "pageId[]" -> "2")) === FORBIDDEN) and
          (status(as("juror@example.com", contestId, POST, requalify(r), "pageId[]" -> "1", mistaken)) === FORBIDDEN) and
          (status(as("juror@example.com", 20L, GET, page(r))) === FORBIDDEN) and
          (disqualified(round) === Seq(1L)) and (other.contestId === 20L)
      }
    }

    "be refused when signed out" in {
      testDbApp { app =>
        val (round, _) = setUp()
        // to the login page: never the conflicts page, nothing written
        val first = post(app, None, disqualify(round.getId), both: _*)
        val second = post(app, None, requalify(round.getId), both :+ mistaken: _*)
        (redirectLocation(first) must not(beSome(page(round.getId)))) and (status(first) must not(beEqualTo(OK))) and
          (redirectLocation(second) must not(beSome(page(round.getId)))) and
          (disqualified(round) must beEmpty) and (voted(round) === Set(1L, 2L, 3L))
      }
    }

    "be refused while the round is open to its jurors (W7), saying so, nothing written" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        Round.setActive(r, active = true)
        val result = post(app, Some("admin@example.com"), disqualify(r), both: _*)
        (status(result) === SEE_OTHER) and (flash(result).get("error") must beSome(contain("stop it"))) and
          (disqualified(round) must beEmpty) and (voted(round) === Set(1L, 2L, 3L)) and
          (contentAsString(get(app, "admin@example.com", page(r))) must contain("coi-round-open"))
      }
    }

    "say a round being set up is being set up, not open to its jurors, with one state; a disqualify refused so" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        def setState(status: String) = DB.autoCommit { implicit s =>
          sql"UPDATE round SET distributing = TRUE, status = $status WHERE id = $r".update()
        }
        def pageOf() = {
          val html = contentAsString(get(app, "admin@example.com", page(r)))
          (html, org.jsoup.Jsoup.parse(html))
        }
        val setup = "Round 1 is being set up: its jurors don't see it yet, and files can't be disqualified or requalified " +
          "here until it has been distributed."
        // held in review (P3): distributing, paused, no job, its three files matched (step 3); the header's state is
        // its step, the alert adds none (never "waiting for distribution" beside the step)
        setState(Round.Status.Paused)
        val (html, doc) = pageOf()
        val result = post(app, Some("admin@example.com"), disqualify(r), both: _*)
        // a creation that didn't finish, no job: no setup step, its RoundStartBlock state in the header, not the alert
        setState(Round.Status.Draft)
        val (draftHtml, draft) = pageOf()

        (Option(doc.getElementById("coi-round-setup")).map(_.ownText) must beSome(setup)) and
          // its state is the header's (design D, step 3, part 2): no setup line of its own
          (Option(doc.getElementById("round-header-state")).map(_.text) must beSome(startWith("Setting up – step 3 of 3: choose jurors"))) and
          (doc.getElementById("round-setup-state") must beNull) and
          (doc.select("#coi-round-setup .wlx-round-start-state").isEmpty must beTrue) and
          (html must not(contain("waiting for distribution"))) and
          (doc.getElementById("coi-round-open") must beNull) and (html must not(contain("is open to its jurors"))) and
          (doc.getElementById("coi-round-stop") must beNull) and
          (flash(result).get("error") must beSome(setup)) and
          (disqualified(round) must beEmpty) and (voted(round) === Set(1L, 2L, 3L)) and
          (Option(draft.getElementById("coi-round-setup")).map(_.ownText) must beSome(setup)) and
          (draft.getElementById("round-setup-state") must beNull) and
          (draft.select("#coi-round-setup .wlx-round-start-state").isEmpty must beTrue) and
          (Option(draft.getElementById("round-header-state")).map(_.text) must beSome("Not started – its creation didn't finish")) and
          (draftHtml must not(contain("is open to its jurors")))
      }
    }

    "be refused while a change of its files or jurors per file is half applied (Q2), saying so, nothing written" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        status(post(app, Some("admin@example.com"), disqualify(r), "pageId[]" -> "1")) === SEE_OTHER
        // a source edit failed after saving its change: its Retry would undo a requalify or a disqualify
        DB.localTx(implicit s => sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
          VALUES (${services.distribution.RoundMembershipHandler.Kind}, $contestId, 'round', $r, 'failed',
            ${s"""{"roundId": $r, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Why"}"""},
            '{"phase": "remove", "committed": true}')""".update())
        // each awaited before the next is sent
        val more = post(app, Some("admin@example.com"), disqualify(r), "pageId[]" -> "2")
        val moreCode = status(more)
        val back = post(app, Some("admin@example.com"), requalify(r), "pageId[]" -> "1", mistaken)
        val backCode = status(back)
        (moreCode === SEE_OTHER) and (backCode === SEE_OTHER) and
          forall(Seq(more, back))(res => (redirectLocation(res) must beSome(page(r))) and
            (flash(res).get("error") must beSome(contain("is half applied")))) and
          (disqualified(round) === Seq(1L)) and (voted(round) === Set(2L, 3L))
      }
    }

    "refuse a requalify without a known reason, and an empty selection" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        status(post(app, Some("admin@example.com"), disqualify(r), both: _*)) === SEE_OTHER
        (flash(post(app, Some("admin@example.com"), requalify(r), "pageId[]" -> "1")).get("error") must beSome) and
          (flash(post(app, Some("admin@example.com"), requalify(r), "pageId[]" -> "1", "reason" -> "because")).get("error") must
            beSome) and
          (flash(post(app, Some("admin@example.com"), disqualify(r))).get("error") must beSome) and
          (disqualified(round) === Seq(1L, 2L))
      }
    }

    "refuse more files than MaxFiles whole (never cut), and a malformed id, writing nothing" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val tooMany = (1 to RoundConflictsController.MaxFiles + 1).map(p => "pageId[]" -> p.toString)
        val refused = post(app, Some("admin@example.com"), disqualify(r), tooMany: _*)
        val requalifyRefused = post(app, Some("admin@example.com"), requalify(r), tooMany :+ mistaken: _*)
        val malformed = post(app, Some("admin@example.com"), disqualify(r), "pageId[]" -> "1", "pageId[]" -> "x")
        (status(refused) === SEE_OTHER) and (flash(refused).get("error") must beSome(contain("More than"))) and
          (flash(requalifyRefused).get("error") must beSome(contain("More than"))) and
          (flash(malformed).get("error") must beSome) and (disqualified(round) must beEmpty) and
          (voted(round) === Set(1L, 2L, 3L))
      }
    }

    "show the round's history (V88) to its admin and organizer, also on an open round, never to a juror or another contest's admin" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        status(post(app, Some("admin@example.com"), disqualify(r), both: _*)) === SEE_OTHER
        status(post(app, Some("root@example.com"), requalify(r), "pageId[]" -> "1", mistaken)) === SEE_OTHER
        val events = RoundImageEventJdbc.byRound(r)
        def shows(body: String) =
          (body must contain("id=\"coi-history\"")) and
            (body must contain("data-event-action=\"requalify\"")) and
            (body must contain("data-event-action=\"disqualify\"")) and
            events.map(e => body must contain(s"data-event=\"${e.id}\"")).reduce(_ and _) and
            (body must contain("A mistaken match")) and (body must contain("In the round → Disqualified"))
        val admin = contentAsString(get(app, "admin@example.com", page(r)))
        val organizer = contentAsString(get(app, "organizer@example.com", page(r)))
        Round.setActive(r, active = true)
        val open = get(app, "organizer@example.com", page(r))
        (events.map(e => (e.pageId, e.action)) === Seq(1L -> "requalify", 2L -> "disqualify", 1L -> "disqualify")) and
          shows(admin) and shows(organizer) and (status(open) === OK) and shows(contentAsString(open)) and
          Seq("juror@example.com", "board@example.com", "other-admin@example.com").map { email =>
            val refused = get(app, email, page(r))
            (status(refused) === FORBIDDEN) and (contentAsString(refused) must not(contain("coi-history")))
          }.reduce(_ and _)
      }
    }

    "show a deleted account in the history as its id, not its name" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val admin = User.findByEmail("admin@example.com").head
        status(post(app, Some("admin@example.com"), disqualify(r), "pageId[]" -> "1")) === SEE_OTHER
        def rows(body: String) = """(?s)data-event="\d+".*?</tr>""".r.findAllIn(body).toSeq
        val named = rows(contentAsString(get(app, "organizer@example.com", page(r))))
        DB.autoCommit(implicit s => sql"UPDATE users SET deleted_at = NOW() WHERE id = ${admin.getId}".update())
        val deleted = rows(contentAsString(get(app, "organizer@example.com", page(r))))
        // the cell's whole text (it wraps: class text-break)
        (named.size === 1) and (named.head must contain(""""text-break">admin@example.com</td>""")) and
          (deleted.size === 1) and (deleted.head must contain(s""""text-break">#${admin.getId}</td>""")) and
          (deleted.head must not(contain("admin@example.com")))
      }
    }

    "say when the round has no history yet" in {
      testDbApp { app =>
        val (round, _) = setUp()
        contentAsString(get(app, "organizer@example.com", page(round.getId))) must contain("coi-history-none")
      }
    }
  }

  "\"Stop the round\" on the conflicts page" should {

    def stop(r: Long) = Seq("currentId" -> r.toString, "setActive" -> "false", "returnTo" -> "conflicts")

    "be offered to its admin while the round is open, never to an organizer or on a stopped round" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        val stopped = contentAsString(get(app, "admin@example.com", page(r)))
        Round.setActive(r, active = true)
        val admin = contentAsString(get(app, "admin@example.com", page(r)))
        val organizer = contentAsString(get(app, "organizer@example.com", page(r)))
        (stopped must not(contain("coi-round-stop"))) and
          (admin must contain("id=\"coi-round-stop\"")) and (admin must contain("data-confirm=\"Stop round 1?")) and
          (admin must contain("javascripts/confirm-submit.js")) and
          (organizer must not(contain("coi-round-stop"))) and (organizer must not(contain("confirm-submit.js")))
      }
    }

    "stop the round for its admin, back to the conflicts page, and then allow disqualifying" in {
      testDbApp { app =>
        val (round, _) = setUp()
        val r = round.getId
        Round.setActive(r, active = true)
        val result = post(app, Some("admin@example.com"), "/admin/setround", stop(r): _*)
        (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(page(r))) and
          (flash(result).get("success") must beSome(contain("stopped"))) and
          (Round.findById(r).map(_.active) must beSome(false)) and
          (status(post(app, Some("admin@example.com"), disqualify(r), both: _*)) === SEE_OTHER) and
          (disqualified(round) === Seq(1L, 2L)) and
          // without returnTo: the rounds list, as before
          (redirectLocation(post(app, Some("admin@example.com"), "/admin/setround",
            "currentId" -> r.toString, "setActive" -> "false")) must beSome(s"/admin/rounds?contestId=$contestId"))
      }
    }

    "be refused to a juror, an organizer, the board and another contest's admin; the round stays open" in {
      testDbApp { app =>
        val (round, other) = setUp()
        val r = round.getId
        Round.setActive(r, active = true)
        val refused = Seq("juror@example.com", "organizer@example.com", "board@example.com", "other-admin@example.com")
          .map(email => email -> status(post(app, Some(email), "/admin/setround", stop(r): _*)))
        (refused.filter(_._2 != FORBIDDEN) must beEmpty) and
          // this contest's admin, for another contest's round
          (status(post(app, Some("admin@example.com"), "/admin/setround", stop(other.getId): _*)) === FORBIDDEN) and
          (Round.findById(r).map(_.active) must beSome(true)) and
          (redirectLocation(post(app, None, "/admin/setround", stop(r): _*)) must not(beSome(page(r)))) and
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
        (status(send(stop(r): _*)) === FORBIDDEN) and (Round.findById(r).map(_.active) must beSome(true)) and
          (status(send(stop(r) :+ ("csrfToken" -> sessionToken): _*)) === SEE_OTHER) and
          (Round.findById(r).map(_.active) must beSome(false))
      }
    }
  }

  "the conflicts page's forms" should {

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
        (status(send(disqualify(r), both: _*)) === FORBIDDEN) and
          (status(send(disqualify(r), both :+ ("csrfToken" -> "forged"): _*)) === FORBIDDEN) and
          (disqualified(round) must beEmpty) and
          (status(send(disqualify(r), both :+ ("csrfToken" -> sessionToken): _*)) === SEE_OTHER) and
          (disqualified(round) === Seq(1L, 2L)) and
          (status(send(requalify(r), Seq("pageId[]" -> "1", mistaken): _*)) === FORBIDDEN) and
          (disqualified(round) === Seq(1L, 2L)) and
          (status(send(requalify(r), Seq("pageId[]" -> "1", mistaken, "csrfToken" -> sessionToken): _*)) === SEE_OTHER) and
          (disqualified(round) === Seq(2L))
      }
    }
  }
}
