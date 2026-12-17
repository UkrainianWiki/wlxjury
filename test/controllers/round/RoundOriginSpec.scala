package controllers
package round

import db.scalikejdbc._
import org.intracer.wmua._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.specs2.mutable.Specification
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.AppDbSpec

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The page that opened a round's page ([[RoundOrigin]], docs/plans/2026-12-02-round-flow-navigation.md, D1): a fixed
  * name, never a URL; where each origin goes, with the Rounds page's filter (D3); the link into a page carrying it.
  */
class RoundOriginUnitSpec extends Specification {

  private val round = Round(Some(7L), 2, Some("R"), contestId = 3L)
  private val filter = RoundsFilter.Default.withStatus(RoundsFilter.Status.Active)

  "RoundOrigin" should {

    "take only its names, never a URL or another word; the retired pages' words, form and info, as none [design D, step 5, question C4]" in {
      (RoundOrigin.values.map(_.name) === Seq("rounds", "stat", "review", "rules", "jurors")) and
        (RoundOrigin.parse(Some("rules")) must beSome[RoundOrigin](RoundOrigin.Rules)) and
        (RoundOrigin.values.map(o => RoundOrigin.parse(Some(o.name))) === RoundOrigin.values.map(Some(_))) and
        (RoundOrigin.parse(Some("form")) must beNone) and (RoundOrigin.parse(Some("info")) must beNone) and
        (Seq("https://example.org/", "//evil.example", "/admin/rounds", "Form", "", "conflicts")
          .map(v => RoundOrigin.parse(Some(v))) must contain(beNone).forall) and
        (RoundOrigin.parse(None) must beNone)
    }

    "go to each origin's page of the round, with the filter, Matching files' with its Status too (its tabs are `tab`) [design D, step 4]" in {
      def to(o: RoundOrigin) = RoundOrigin.url(o, round, filter)
      (to(RoundOrigin.Rounds) === "/admin/rounds?contestId=3&status=active") and
        (to(RoundOrigin.Stat) === "/roundstat/7?status=active") and
        (to(RoundOrigin.Rules) === "/admin/rounds/7/rules?status=active") and
        (to(RoundOrigin.Review) === "/admin/rounds/7/files?status=active") and
        // the whole filter, as the header's Matching files tab carries it (design D, step 4)
        (RoundOrigin.url(RoundOrigin.Review, round,
          filter.withKind(RoundsFilter.Kind.Rated).withOrder(RoundsFilter.Order.Newest)
            .withTrack(Some("main"))) === "/admin/rounds/7/files?status=active&type=rated&track=main&order=newest") and
        (to(RoundOrigin.Jurors) === "/admin/rounds/7/jurors?status=active") and
        (RoundOrigin.Back(Some(RoundOrigin.Jurors), filter).key(RoundOrigin.Stat) === "round.back.jurors") and
        // a new round (no id): the Rounds page
        (RoundOrigin.url(RoundOrigin.Stat, 3L, None, filter) === "/admin/rounds?contestId=3&status=active")
    }

    "carry the page and the filter on a link, before its fragment; keep them as hidden fields" in {
      val back = RoundOrigin.Back(Some(RoundOrigin.Rules), filter)
      (RoundOrigin.link("/admin/rounds/7/source/edit", RoundOrigin.Rules,
        filter) === "/admin/rounds/7/source/edit?from=rules&status=active") and
        (RoundOrigin.link("/admin/rounds/7/source/edit?x=1#name_field", RoundOrigin.Review, RoundsFilter.Default) ===
          "/admin/rounds/7/source/edit?x=1&from=review#name_field") and
        (back.addTo("/x?a=1#f") === "/x?a=1&from=rules&status=active#f") and
        (back.fields === Seq("from" -> "rules", "status" -> "active")) and
        (RoundOrigin.Back(None, RoundsFilter.Default).fields must beEmpty) and
        (back.url(round, RoundOrigin.Stat) === "/admin/rounds/7/rules?status=active") and
        (RoundOrigin.Back(None, filter).url(round, RoundOrigin.Stat) === "/roundstat/7?status=active") and
        (back.key(RoundOrigin.Stat) === "round.back.form") and
        (RoundOrigin.Back(None, filter).key(RoundOrigin.Stat) === "round.juror.add.back")
    }

    "land a POST on the page its request names, else on the default, with the filter; a bookmark's from=info or from=form as none [question C4]" in {
      def landed(query: String) =
        RoundOrigin.landingOf(FakeRequest("POST", s"/round/setrounduser?$query"), round, RoundOrigin.Stat)
      (landed("from=jurors&status=active") === "/admin/rounds/7/jurors?status=active") and
        (landed("from=rules") === "/admin/rounds/7/rules") and
        (landed("from=info&status=active") === "/roundstat/7?status=active") and
        (landed("from=form") === "/roundstat/7") and
        (landed("from=%2F%2Fevil.example") === "/roundstat/7")
    }
  }
}

/** The round form's Cancel, Save and its Jurors panel's pause and resume (findings 1, 2), the review page's and the
  * statistics' links into the form, and its one link to the review page (D2); "Jurors and voting"'s table, its links and
  * its pause and resume, which come back to it (docs/plans/2026-12-04-jurors-and-voting.md, part 1).
  */
class RoundOriginSpec extends AppDbSpec {

  private case class Fixture(a: ContestJury, stars: Round, admin: User, juror: User)

  private def fixture(): Fixture = {
    val a = contestDao.create(None, "WLM", 2026, "Ukraine")
    val stars =
      roundDao.create(Round(None, 2, Some("Stars"), contestId = a.getId, rates = Round.rateRounds.find(_.id == 5).get,
        active = true))
    def user(name: String, role: String) =
      userDao.create(User(name, s"${name.toLowerCase}@example.com", None, Set(role), contestId = a.id))
    val admin = user("Admin", "admin")
    val juror = user("Juror", "jury")
    val images = (1L to 2L).map(id => Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"12-345-$id")))
    imageDao.batchInsert(images)
    stars.addUsers(Seq(RoundUser(stars.getId, juror.getId, "jury", active = true)))
    selectionDao.batchInsert(images.map(i => Vote(i, juror, stars, 0)))
    Fixture(a, stars, admin, juror)
  }

  private def get(app: Application, viewer: User, path: String): Future[Result] =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> viewer.email).withCSRFToken).get

  private def page(app: Application, viewer: User, path: String): Document = {
    val result = get(app, viewer, path)
    status(result) aka path must_== OK
    Jsoup.parse(contentAsString(result))
  }

  private def form(f: Fixture, query: String = "") = s"/admin/rounds/${f.stars.getId}/rules$query"
  private def addRound(f: Fixture, query: String = "") = s"/admin/rounds/new?contestId=${f.a.getId}$query"

  private def save(app: Application, f: Fixture, query: String) =
    route(app,
      FakeRequest(POST, s"/admin/rounds/save$query")
        .withSession(Secured.UserName -> f.admin.email)
        // Name and track's own form of the round given out (task B5 of the frame-and-file-rules plan)
        .withFormUrlEncodedBody("section" -> "name", "id" -> f.stars.getId.toString, "number" -> "2",
          "name" -> "Stars renamed",
          "contest" -> f.a.getId.toString, "roles" -> "jury", "distribution" -> "0", "rates" -> "5",
          "minMpx" -> "", "minSize" -> "", "mediaType" -> "all", "jurors[0]" -> f.juror.getId.toString)
        .withCSRFToken)
      .get

  "the round form [D1, 2026-12-02]" should {

    "have no Cancel on an existing round's File rules, a tab; Add round's Cancel to the Rounds page with the filter, whatever `from` it is given [design D, step 5, question B7]" in {
      testDbApp { app =>
        val f = fixture()
        def cancel(
            query: String) = page(app, f.admin, addRound(f, query)).getElementById("round-form-cancel").attr("href")
        // given out: Name and track's own form (task B5)
        def action(
            query: String) = page(app, f.admin, form(f, query)).selectFirst("#round-rules-name form").attr("action")
        (page(app, f.admin, form(f, "?from=stat&status=active")).select("#round-form-cancel").size === 0) and
          (cancel("&from=stat&status=active") === s"/admin/rounds?contestId=${f.a.getId}&status=active") and
          (cancel("&order=newest") === s"/admin/rounds?contestId=${f.a.getId}&order=newest") and
          (cancel("") === s"/admin/rounds?contestId=${f.a.getId}") and
          (cancel("&from=https%3A%2F%2Fexample.org%2F") === s"/admin/rounds?contestId=${f.a.getId}") and
          // the filter kept by the form's action, never an origin
          (action("?from=stat&status=active") === "/admin/rounds/save?status=active") and
          (action("?from=https%3A%2F%2Fexample.org%2F") === "/admin/rounds/save")
      }
    }

    "send a plain Save back to its File rules with its message, keeping the filter, whatever `from` it posts [design D, step 5, question B7]" in {
      testDbApp { app =>
        val f = fixture()
        val r = f.stars.getId
        val fromStat = save(app, f, "?from=stat&status=active")
        val fromInfo = save(app, f, "?from=info")
        val fromReview = save(app, f, "?from=review")
        val bogus = save(app, f, "?from=%2F%2Fevil.example&status=active")
        val shown = route(app,
          FakeRequest(GET, form(f)).withSession(Secured.UserName -> f.admin.email)
            .withFlash("success" -> flash(fromStat).get("success").getOrElse("")).withCSRFToken)
          .get
        (redirectLocation(fromStat) must beSome(s"/admin/rounds/$r/rules?status=active")) and
          (flash(fromStat).get("success") must beSome(contain("is saved"))) and
          (redirectLocation(fromInfo) must beSome(s"/admin/rounds/$r/rules")) and
          (redirectLocation(fromReview) must beSome(s"/admin/rounds/$r/rules")) and
          (redirectLocation(bogus) must beSome(s"/admin/rounds/$r/rules?status=active")) and
          // File rules shows the message
          (Jsoup.parse(contentAsString(shown)).select("#flash-success").text must contain("is saved"))
      }
    }

    "have no Jurors panel, nor a line to Jurors and voting's texts (question B3); a pause still comes back to the page that names itself [finding 1]" in {
      testDbApp { app =>
        val f = fixture()
        val r = f.stars.getId
        val doc = page(app, f.admin, form(f, "?status=active"))
        def pause(more: (String, String)*) = route(app,
          FakeRequest(POST, "/round/setrounduser")
            .withFormUrlEncodedBody(
              Seq("parentId" -> r.toString, "currentId" -> f.juror.getId.toString, "setActive" -> "false") ++
                more: _*)
            .withSession(Secured.UserName -> f.admin.email).withCSRFToken)
          .get
        // an older page's pause (the round form's panel, from=form): a word no page names now, the statistics as for none
        // (question C4); File rules' own name, from=rules, back to it
        val fromForm = pause("from" -> "form", "status" -> "active")
        // a bookmark of Round info's (from=info): none too (question C4)
        val fromInfo = pause("from" -> "info")
        val fromRules = pause("from" -> "rules", "status" -> "active")
        val plain = pause()
        val bogus = pause("from" -> "https://example.org/")
        val statTable =
          page(app, f.admin, s"/roundstat/$r").select(s"form#set-active-form-${f.juror.getId} input[name=from]")
        (doc.select("#round-stat-table, #headingJurors, form[id^=set-active-form-]").size === 0) and
          (doc.select("#round-form-texts-link").size === 0) and
          (redirectLocation(fromForm) must beSome(s"/roundstat/$r?status=active")) and
          (redirectLocation(fromInfo) must beSome(s"/roundstat/$r")) and
          (redirectLocation(fromRules) must beSome(form(f, "?status=active"))) and
          (redirectLocation(plain) must beSome(s"/roundstat/$r")) and
          (redirectLocation(bogus) must beSome(s"/roundstat/$r")) and
          (statTable.attr("value") === "stat")
      }
    }

    "link the round's own pages in the same tab: no jurors per file's link (question B3), the conflicts to the Disqualified tab; one link to the review page, the header's tab [D2]" in {
      testDbApp { app =>
        val f = fixture()
        val r = f.stars.getId
        val doc = page(app, f.admin, form(f, "?type=rated"))
        val quorum = Option(doc.getElementById("round-quorum-form-link"))
        // (its source line apart: a link to Matching files, the lines tab where the source has lines, design D step 4, task 7)
        (doc.select(s"a[href^='/admin/rounds/$r/files']:not([href*='tab=dq']):not(.round-source-link)").asScala.map(
          _.id).toSeq === Seq("round-header-tab-files")) and
          // given out: Which files its own form, no source line on an admin's File rules (task B5)
          (doc.select(s"#round-rules-row-source a.round-source-link[href^='/admin/rounds/$r/files']").size === 0) and
          (doc.select("#round-header-tab-files[target]").size === 0) and
          (doc.select("#round-next-settings").size === 0) and
          // the jurors per file are Jurors and voting's (question B3): no link of them here
          (quorum must beNone) and
          // the button about conflicts of interest opens their section of Matching files' Disqualified tab (no origin)
          (doc.select(s"a[href='/admin/rounds/$r/files?tab=dq&type=rated#coi']").size === 1)
      }
    }

    "be named as its tab, File rules, and its round, a new round's Add round, and link the review page as Matching files [design D, step 3]" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.admin, form(f))
        val added = page(app, f.admin, addRound(f))
        val label = views.RoundLabel.of(f.stars)(
          app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
        )
        (doc.select("h1").asScala.map(_.text).toSeq === Seq(s"Round $label")) and
          (doc.title === s"File rules: round $label") and
          (doc.select("#round-header-menu [aria-current]").text === "File rules") and
          (doc.getElementById("round-header-tab-files").text === "Matching files") and
          (added.select("h1").asScala.map(_.text).toSeq === Seq("Add round")) and
          (added.title === "Add round")
      }
    }
  }

  "Jurors and voting" should {

    "carry itself as the way back on its table's pause, its changes and its rating's Save keeping the filter with no origin, and be where they come back to" in {
      testDbApp { app =>
        val f = fixture()
        val r = f.stars.getId
        // a paused juror, whose row has Resume and give a fair share…
        RoundUser.setActive(r, f.juror.getId, active = false)
        val doc = page(app, f.admin, s"/admin/rounds/$r/jurors?status=active")
        val fields = doc.select(s"form#set-active-form-${f.juror.getId} input[type=hidden]").asScala
          .map(i => i.attr("name") -> i.attr("value")).toSet
        val changes = doc.select("a.round-juror-share, a.round-juror-reassign").asScala.map(_.attr("href"))
        val paused = route(app,
          FakeRequest(POST, "/round/setrounduser")
            .withFormUrlEncodedBody(fields.toSeq.filterNot(_._1 == "csrfToken"): _*)
            .withSession(Secured.UserName -> f.admin.email).withCSRFToken)
          .get
        val jurorsPage = s"/admin/rounds/$r/jurors?status=active"
        (fields must contain(allOf("from" -> "jurors", "status" -> "active"))) and
          (doc.getElementById("round-rating-save").attr(
            "action") === s"/admin/rounds/$r/jurors/rating?status=active") and
          (changes must contain(s"/admin/rounds/$r/jurors?add=${f.juror.getId}&status=active#round-jurors-add")) and
          (changes.filter(_.contains("from=")) must beEmpty) and
          (doc.select("a[href*=/add-juror], a[href*=/reassign-juror], a[href*=/quorum]").size === 0) and
          (redirectLocation(paused) must beSome(jurorsPage))
      }
    }
  }

  "the review page, Matching files [design D, step 3]" should {

    "link File rules by the header's tab, keeping the whole filter (its tabs are `tab`, design D step 4), with no origin (design D, step 5)" in {
      testDbApp { app =>
        val f = fixture()
        val r = f.stars.getId
        val doc = page(app, f.admin, s"/admin/rounds/$r/files?type=rated&order=newest")
        val tab = doc.getElementById("round-header-tab-rules").attr("href")
        val opened = page(app, f.admin, tab)
        // the page's tab of files is `tab`; its `status` the Rounds page's Status, carried on
        val deleted = page(app, f.admin, s"/admin/rounds/$r/files?tab=deleted&status=active&type=rated")
        (tab === form(f, "?type=rated&order=newest")) and
          (opened.select("#round-form-cancel").size === 0) and
          (doc.getElementById("round-header-tab-stat").attr("href") === s"/roundstat/$r?type=rated&order=newest") and
          (doc.select("#round-header-menu [aria-current=page]").asScala.map(e => e.id -> e.tagName).toSeq ===
            Seq("round-header-tab-files" -> "span")) and
          (deleted.getElementById("round-header-tab-stat").attr(
            "href") === s"/roundstat/$r?status=active&type=rated") and
          (deleted.getElementById("round-header-tab-rules").attr("href") === form(f, "?status=active&type=rated"))
      }
    }
  }

  "the statistics [D1]" should {

    "link File rules by the header's tab with the filter and no origin, its Save landing back on File rules (design D, step 5); and conflicts" in {
      testDbApp { app =>
        val f = fixture()
        val r = f.stars.getId
        val doc = page(app, f.admin, s"/roundstat/$r?order=newest")
        val tab = doc.getElementById("round-header-tab-rules").attr("href")
        val opened = page(app, f.admin, tab)
        val saved =
          save(app, f, opened.selectFirst("#round-rules-name form").attr("action").stripPrefix("/admin/rounds/save"))
        (doc.getElementById("round-stat-edit") must beNull) and
          (tab === form(f, "?order=newest")) and
          (opened.select("#round-form-cancel").size === 0) and
          (redirectLocation(saved) must beSome(form(f, "?order=newest"))) and
          (doc.select("#round-conflicts-link a").attr("href") === s"/admin/rounds/$r/files?tab=dq&order=newest")
      }
    }
  }
}
