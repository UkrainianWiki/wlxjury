package controllers
package round.jurors

import controllers.round.jurors.ReviewPlacesJurorsFormFixture.setUp
import db.scalikejdbc._
import org.jsoup.Jsoup
import play.api.Application
import play.api.libs.json.JsValue
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.TestRoundServices
import services.distribution.RoundDistributionHandler
import services.places.PlaceScheme
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.SignIn._
import testkit.TestData
import testkit.{AuthzCast, RoundFormSource, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.CommentJdbc

import scala.concurrent.Future

/** The round-review improvements of 2026-11-16 (the maintainer's decisions):
  *
  *  1. One shared place filter of one level ([[PlaceScheme]]): an international contest's countries,
  *     a national one's regions; the same counts on the contest files page, a round's review page
  *     (per status tab), its jurors form and, after distribution, its gallery; the country menu for
  *     the round's staff only (a juror gets none, nor its JSON, and a juror's `country=` is ignored).
  *  2. The jurors form ([[RoundReviewController.jurors]]): the round's admins only; its refusals
  *     back to it; the new-round form without jurors, file distribution or D4's box, with one button,
  *     "Save and find matching files" (step 1 of the round's setup), then the round's review page.
  *  3. Staff comments on a round in review: ordinary round comments, which jurors see once it is
  *     distributed, not before.
  *
  * The examples without the Play app are in [[ReviewPlacesJurorsFormDbSpec]].
  */
class ReviewPlacesJurorsFormSpec extends ScopedAppDbSpec {

  private def request(method: String, email: String, path: String, body: Seq[(String, String)] = Nil)(implicit
      cast: AuthzCast) =
    FakeRequest(method, path).withFormUrlEncodedBody(RoundFormSource.withSource(body): _*)
      .signedInTo(cast, Some(email)).withCSRFToken

  private def get(app: Application, email: String, path: String)(implicit cast: AuthzCast): Future[Result] =
    route(app, request(GET, email, path)).get
  private def post(app: Application, email: String, path: String, body: (String, String)*)(implicit
      cast: AuthzCast): Future[Result] =
    route(app, request(POST, email, path, body)).get
  private def script(app: Application, email: String, path: String)(implicit cast: AuthzCast): Future[Result] =
    route(app,
      FakeRequest(GET, path).withHeaders("X-Requested-With" -> "XMLHttpRequest", ACCEPT -> "application/json")
        .signedInTo(cast,
          Some(email)))
      .get

  /** A place menu's JSON as (name, count) pairs. */
  private def places(json: JsValue): Seq[(String, Option[Int])] =
    (json \ "regions").as[Seq[JsValue]].map(p => (p \ "name").as[String] -> (p \ "count").asOpt[Int])

  private def tiles(html: String): Set[Long] =
    "data-page-id=\"(\\d+)\"".r.findAllMatchIn(html).map(_.group(1).toLong).toSet

  private def review(r: Long) = s"/admin/rounds/$r/files"
  private def jurorsForm(r: Long) = s"/admin/rounds/$r/jurors"
  private def distribute(r: Long) = s"/admin/rounds/$r/distribute"

  /** Distributes the round to `jurors`, each file to all of them, from its jurors form. */
  private def distributeTo(app: Application, r: Long, jurors: Seq[User])(implicit cast: AuthzCast): Future[Result] =
    post(app, cast.email("admin"), distribute(r),
      Seq("jurorsShown" -> "true", "distribution" -> "0") ++
        jurors.zipWithIndex.map { case (u, i) => s"jurors[$i]" -> u.getId.toString }: _*)

  "an international round" should {

    "count each country's files alike on the contest files page, the review page, the jurors form and the gallery" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val r = f.round.getId
        val expected = Seq("Armenia" -> Some(3), "Bénin" -> Some(2))
        val contestFiles =
          places(contentAsJson(script(app, cast.email("admin"), s"/contest/${f.contestId}/files/countries")))
        val reviewPage = contentAsString(get(app, cast.email("admin"), review(r)))
        val reviewPlaces = places(contentAsJson(script(app, cast.email("organizer"), review(r) + "/regions")))
        val armenia = contentAsString(get(app, cast.email("admin"), review(r) + "?country=Armenia"))
        val form = contentAsString(get(app, cast.email("admin"), jurorsForm(r)))
        val distributed = status(distributeTo(app, r, f.jurors))
        val gallery = places(contentAsJson(script(app, cast.email("admin"), s"/countries/round/$r/user/0/region/all")))
        val galleryArmenia =
          contentAsString(get(app, cast.email("admin"), s"/gallery/round/$r/user/0/page/1?country=Armenia"))
        (contestFiles === expected) and (reviewPlaces === expected) and (gallery === expected) and
          (reviewPage must contain("id=\"countrymenu\"")) and (reviewPage must not(contain("id=\"regionmenu\""))) and
          (tiles(armenia) === Set(f.file(1), f.file(2), f.file(3))) and (armenia must contain(
            s"/admin/rounds/$r/files/file/${f.file(1)}?")) and
          (form must contain("id=\"round-jurors-places\"")) and
          (form must contain("""<li data-place="Armenia">Armenia<span class="wlx-count"> 3</span></li>""")) and
          (form must contain("""<li data-place="Bénin">Bénin<span class="wlx-count"> 2</span></li>""")) and
          (distributed === SEE_OTHER) and
          (tiles(galleryArmenia) === Set(f.file(1), f.file(2), f.file(3))) and (galleryArmenia must contain(
            "id=\"countrymenu\""))
      }
    }

    "count a status tab's files: none deleted, no country 404" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val r = f.round.getId
        val deleted = places(contentAsJson(script(app, cast.email("admin"), review(r) + "/regions?tab=deleted")))
        (deleted must beEmpty) and
          (status(get(app, cast.email("admin"), review(r) + "?country=Nowhere")) === NOT_FOUND)
      }
    }

    "give its country menu to its staff only: a juror gets none, nor its countries, and their filter is ignored" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val r = f.round.getId
        status(distributeTo(app, r, f.jurors))
        val j = f.jurors.head.getId
        val jurorGallery =
          contentAsString(get(app, cast.email("juror1"), s"/gallery/round/$r/user/$j/page/1?country=Armenia"))
        val organizerGallery = contentAsString(get(app, cast.email("organizer"), s"/gallery/round/$r/user/0/page/1"))
        (Round.findById(r).get.openToJurors must beTrue) and
          (jurorGallery must not(contain("countrymenu"))) and (tiles(jurorGallery) === f.files.toSet) and
          (status(script(app, cast.email("juror1"), s"/countries/round/$r/user/$j/region/all")) === FORBIDDEN) and
          (status(script(app, cast.email("other-admin"), s"/countries/round/$r/user/0/region/all")) === FORBIDDEN) and
          (organizerGallery must contain("id=\"countrymenu\"")) and
          (status(script(app, cast.email("organizer"), s"/countries/round/$r/user/0/region/all")) === OK) and
          (status(script(app, cast.email("juror1"), review(r) + "/regions")) === FORBIDDEN)
      }
    }
  }

  "the jurors form" should {

    "offer the round's admin the contest's jurors and the images that passed; refuse everyone else" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val r = f.round.getId
        val admin = contentAsString(get(app, cast.email("admin"), jurorsForm(r)))
        val reviewAdmin = contentAsString(get(app, cast.email("admin"), review(r)))
        val reviewOrganizer = contentAsString(get(app, cast.email("organizer"), review(r)))
        (admin must contain("id=\"round-jurors-form\"")) and (admin must contain("name=\"jurorsShown\"")) and
          (admin must contain("name=\"jury\" value=\"|\"")) and (admin must contain("id=\"jurors\"")) and
          (admin must contain(s"""<option value="${f.jurors.head.getId}" selected>""")) and
          (admin must contain(
            """id="round-jurors-images">Files that passed the filters<span class="wlx-count"> 6</span>""")) and
          (admin must contain("javascripts/round-form.js")) and
          (reviewAdmin must contain(s"""href="${jurorsForm(r)}"""")) and (reviewAdmin must not(
            contain("id=\"jurors\""))) and
          (reviewOrganizer must not(contain(jurorsForm(r)))) and
          (status(get(app, cast.email("organizer"), jurorsForm(r))) === FORBIDDEN) and
          (status(get(app, cast.email("juror1"), jurorsForm(r))) === FORBIDDEN) and
          (status(get(app, cast.email("other-admin"), jurorsForm(r))) === FORBIDDEN) and
          // 99999: a round id the database never assigns (generated ids start at 1,000,000, testing practices §2.1a)
          (status(get(app, cast.email("admin"), jurorsForm(99999L))) === NOT_FOUND)
      }
    }

    "send its refusals back to it, saying why, and a distribution to the review page" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val r = f.round.getId
        val (j1, j2) = (f.jurors(0).getId.toString, f.jurors(1).getId.toString)
        def refused(body: (String, String)*) = {
          val res = post(app, cast.email("admin"), distribute(r), ("jurorsShown" -> "true") +: body: _*)
          (redirectLocation(res), flash(res).get("error"))
        }
        val none = refused("distribution" -> "0")
        val tooMany = refused("jurors[0]" -> j1, "distribution" -> "2")
        val changed = refused("jurors[0]" -> j1, "jurors[1]" -> j2, "distribution" -> "0", "jury" -> s"$j1|")
        val stillInReview = Round.findById(r).get.inReview
        val roundsListPost = post(app, cast.email("admin"), distribute(r))
        val roundsListBack = redirectLocation(roundsListPost)
        val done = post(app, cast.email("admin"), distribute(r), "jurorsShown" -> "true", "jurors[0]" -> j1,
          "jurors[1]" -> j2, "distribution" -> "1", "jury" -> "|")
        val doneBack = redirectLocation(done)
        val after = contentAsString(get(app, cast.email("admin"), jurorsForm(r)))
        (none._1 must beSome(jurorsForm(r))) and (none._2 must beSome(contain("has no jurors"))) and
          (tooMany._1 must beSome(jurorsForm(r))) and (tooMany._2 must beSome(contain("only 1 jurors"))) and
          (changed._1 must beSome(jurorsForm(r))) and (changed._2 must beSome(contain("jurors have changed"))) and
          (stillInReview must beTrue) and (roundsListBack must beSome(jurorsForm(r))) and
          // its job ran inline: on to the round's statistics (the maintainer's decision of 2026-12-01)
          (doneBack must beSome(beMatching(s"/roundstat/$r[?]distributed=[0-9]+"))) and
          (Round.findById(r).get.openToJurors must beTrue) and (VoteJdbc.byRound(r).size === 6) and
          // given out: Jurors and voting's sections, no jurors form (docs/plans/2026-12-04-jurors-and-voting.md)
          (after must contain("id=\"round-jurors-jurors\"")) and (after must not(contain("id=\"round-jurors-form\"")))
      }
    }

    "send a refusal back to it also when the jurors are fixed (a partial distribution)" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val r = f.round.getId
        // a vote given out to a juror since stopped, so no active juror: the form shows the jurors as
        // they are, no picker; Distribute refuses
        val j = f.jurors.head.getId
        DB.localTx { implicit s =>
          RoundWrites.lock(Seq(r)); TestData.insertVote(f.file(1), 0, j, r)
          sql"INSERT INTO round_user (user_id, round_id, role, active) VALUES ($j, $r, 'jury', FALSE)".update()
        }
        val form = contentAsString(get(app, cast.email("admin"), jurorsForm(r)))
        val refused = post(app, cast.email("admin"), distribute(r))
        (form must contain("id=\"round-jurors-fixed\"")) and (form must not(contain("name=\"jurorsShown\""))) and
          (redirectLocation(refused) must beSome(jurorsForm(r))) and
          (flash(refused).get("error") must beSome(contain("has no jurors")))
      }
    }

    "say a creation that didn't finish (no job) as the Rounds page, without reloading or the form" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val r = f.round.getId
        sql"UPDATE round SET status = 'draft' WHERE id = $r".update()
        sql"DELETE FROM job WHERE subject_type = 'round' AND subject_id = $r".update()
        val page = contentAsString(get(app, cast.email("admin"), jurorsForm(r)))
        // a link from before, with its reload count: the same page
        val old = contentAsString(get(app, cast.email("admin"), jurorsForm(r) + "?waited=3"))
        (page must contain("id=\"round-jurors-state\"")) and (page must contain("data-state=\"incomplete\"")) and
          (page must not(contain("id=\"round-jurors-filling\""))) and
          (page must not(contain("http-equiv=\"refresh\""))) and
          (page must not(contain("id=\"round-jurors-form\""))) and (page must contain("id=\"round-header-menu\"")) and
          (old must contain("data-state=\"incomplete\""))
      }
    }

    "wait for the fill of a round being created, showing its job" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val r = f.round.getId
        sql"UPDATE round SET status = 'draft' WHERE id = $r".update()
        sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state)
          VALUES ('round_distribution', ${f.contestId}, 'round', $r, ${RoundDistributionHandler.dedupeKey(r)},
            'running', '{"mode": "fill"}', '{}')""".update()
        val page = contentAsString(get(app, cast.email("admin"), jurorsForm(r)))
        (page must contain("id=\"round-jurors-filling\"")) and (page must contain("class=\"job-status\"")) and
          (page must not(contain("id=\"round-jurors-form\"")))
      }
    }
  }

  "the new-round form" should {

    "have filters only, with one button, \"Save and find matching files\", then the review page" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        // each answered before the next
        def create(name: String, extra: (String, String)*) = {
          val res = post(app, cast.email("admin"), "/admin/rounds/save",
            Seq("number" -> "2", "name" -> name, "contest" -> f.contestId.toString, "roles" -> "jury",
              "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all") ++ extra: _*)
          status(res)
          res
        }
        val form = contentAsString(get(app, cast.email("admin"), s"/admin/rounds/new?contestId=${f.contestId}"))
        val first = create("First")
        // a form from before the one button posting "Choose jurors next": the review page all the same
        val next = create("Next", "next" -> "jurors")
        // an older page's D4 box and jurors: the round waits in review all the same, without them
        val old =
          create("Old", "distributeAfter" -> "true", "jurors[0]" -> f.jurors.head.getId.toString, "distribution" -> "1")
        def named(n: String) = Round.findByContest(f.contestId).find(_.name.contains(n)).get
        (form must contain("id=\"round-form-save-find\"")) and (form must contain("Save and find matching files")) and
          (form must not(contain("round-form-review-first"))) and (form must not(contain("round-form-jurors-next"))) and
          (form must not(contain("name=\"distributeAfter\""))) and (form must not(contain("id=\"jurors\""))) and
          (form must not(contain("id=\"distribution\""))) and
          (redirectLocation(first) must beSome(s"/admin/rounds/${named("First").getId}/files")) and
          (redirectLocation(next) must beSome(s"/admin/rounds/${named("Next").getId}/files")) and
          (named("First").inReview must beTrue) and (named("Next").inReview must beTrue) and
          (status(old) === SEE_OTHER) and (named("Old").inReview must beTrue) and
          (RoundUser.byRoundId(named("Old").getId) must beEmpty) and (VoteJdbc.byRound(named("Old").getId) must beEmpty)
      }
    }
  }

  "a comment on a round in review" should {

    "be written by its admin and organizer in the review's large view, refused to anyone else" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val r = f.round.getId
        // each answered before the next request (status and location read at once)
        def comment(email: String, pageId: Long, text: String): (Int, Option[String]) = {
          val res = post(app, email, s"/comment/region/all/pageid/$pageId?round=$r&review=in&country=Armenia",
            "id" -> "0", "text" -> text)
          (status(res), redirectLocation(res))
        }
        val byAdmin = comment(cast.email("admin"), f.file(1), "Check the licence")
        val byOrganizer = comment(cast.email("organizer"), f.file(2), "Nice")
        val byJuror = comment(cast.email("juror1"), f.file(1), "juror's")
        val byOther = comment(cast.email("other-admin"), f.file(1), "other's")
        // a page id no file has
        val notInRound = comment(cast.email("admin"), Unique.pageIds(1).head, "nowhere")
        val large = contentAsString(get(app, cast.email("admin"), s"/admin/rounds/$r/files/file/${f.file(1)}"))
        val texts = CommentJdbc.findBySubjectAndContest(f.file(1), f.contestId).map(c => (c.body, c.roundId))
        (byAdmin._2 must beSome(s"/admin/rounds/$r/files/file/${f.file(1)}?country=Armenia#comments")) and
          (byOrganizer._1 === SEE_OTHER) and
          (byJuror._1 === FORBIDDEN) and (byOther._1 === FORBIDDEN) and (notInRound._1 === FORBIDDEN) and
          (texts === Seq("Check the licence" -> r)) and
          (CommentJdbc.findBySubjectAndContest(f.file(2), f.contestId).map(_.body) === Seq("Nice")) and
          (large must contain("Check the licence")) and (large must contain("id=\"addComment\"")) and
          (large must contain(s"/comment/region/all/pageid/${f.file(1)}?round=$r&amp;review=in"))
      }
    }

    "be seen by jurors once the round is distributed, not before" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val r = f.round.getId
        val (juror1, juror2) = (f.jurors(0), f.jurors(1))
        // another round, open to juror2, with the same files
        val open = TestRoundServices.roundService()
          .submit(Round(None, 0, Some("Open"), f.contestId, active = true), Seq(juror2.getId), None,
            review = false).round
        status(post(app, cast.email("admin"), s"/comment/region/all/pageid/${f.file(1)}?round=$r&review=in", "id" -> "0",
          "text" -> "Review note"))
        val stored = CommentJdbc.findBySubjectAndContest(f.file(1), f.contestId).map(_.body)
        val beforeOther =
          contentAsString(
            get(app, cast.email("juror2"), s"/large/round/${open.getId}/user/${juror2.getId}/pageid/${f.file(1)}"))
        val beforeOwn =
          status(get(app, cast.email("juror1"), s"/large/round/$r/user/${juror1.getId}/pageid/${f.file(1)}"))
        val distributed = status(distributeTo(app, r, Seq(juror1)))
        val afterOther =
          contentAsString(
            get(app, cast.email("juror2"), s"/large/round/${open.getId}/user/${juror2.getId}/pageid/${f.file(1)}"))
        val afterOwn =
          contentAsString(get(app, cast.email("juror1"), s"/large/round/$r/user/${juror1.getId}/pageid/${f.file(1)}"))
        (stored === Seq("Review note")) and (Round.findById(open.getId).get.openToJurors must beTrue) and
          (beforeOther must contain("data-nav")) and (beforeOther must not(contain("Review note"))) and
          (beforeOwn must beOneOf(FORBIDDEN, SEE_OTHER)) and (distributed === SEE_OTHER) and
          (afterOther must contain("Review note")) and (afterOwn must contain("Review note"))
      }
    }

    "reach no juror of another round before it is distributed: no comments report, badge or filter" in {
      testDbApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val r = f.round.getId
        val juror2 = f.jurors(1)
        val j2 = juror2.getId
        val open = TestRoundServices.roundService()
          .submit(Round(None, 0, Some("Open"), f.contestId, active = true), Seq(j2), None, review = false).round
        val o = open.getId
        status(post(app, cast.email("admin"), s"/comment/region/all/pageid/${f.file(1)}?round=$r&review=in", "id" -> "0",
          "text" -> "Review note"))
        // what juror2 sees in their open round: the comments report, the gallery's badges, "only with comments"
        def seen() = {
          val report = contentAsString(get(app, cast.email("juror2"), s"/comments/round/$o/user/$j2/page/1"))
          val gallery = contentAsString(get(app, cast.email("juror2"), s"/gallery/round/$o/user/$j2/page/1"))
          val commented = contentAsString(get(app, cast.email("juror2"), s"/gallery/round/$o/user/$j2/page/1?comments=1"))
          (report.contains("Review note"), Jsoup.parse(gallery).select(".wlx-tile a.wlx-chip-comments").size > 0,
            tiles(commented))
        }
        val before = seen()
        val organizerReport =
          contentAsString(get(app, cast.email("organizer"), s"/comments/round/$o/user/0/page/1?scope=contest"))
        val distributed = status(distributeTo(app, r, Seq(f.jurors.head)))
        val after = seen()
        (Round.findById(o).get.openToJurors must beTrue) and
          (before === ((false, false, Set.empty[Long]))) and
          (organizerReport must contain("Review note")) and
          (distributed === SEE_OTHER) and
          (after === ((true, true, Set(f.file(1)))))
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        val f = setUp()
        implicit val cast: AuthzCast = f.cast
        val r = f.round.getId
        val sessionToken = token(app)
        def send(body: (String, String)*) =
          route(app,
            FakeRequest(POST, s"/comment/region/all/pageid/${f.file(1)}?round=$r&review=in")
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> cast.email("admin"), Secured.CurrentContestId -> f.contestId.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(RoundFormSource.withSource(body): _*))
            .get
        (status(send("id" -> "0", "text" -> "a")) === FORBIDDEN) and
          (status(send("id" -> "0", "text" -> "b", "csrfToken" -> "forged")) === FORBIDDEN) and
          (CommentJdbc.findBySubjectAndContest(f.file(1), f.contestId) must beEmpty) and
          (status(send("id" -> "0", "text" -> "c", "csrfToken" -> sessionToken)) === SEE_OTHER) and
          (CommentJdbc.findBySubjectAndContest(f.file(1), f.contestId).map(_.body) === Seq("c"))
      }
    }
  }
}
