package controllers
package round.header

import db.scalikejdbc._
import flow.models.AsBuilt
import flow.{Button, PageId, Phase, Viewer}
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.TestData
import testkit.{AppDbSpec, RoundPhaseFixtures}

import scala.jdk.CollectionConverters._

/** The model of today's round pages (`flow.models.AsBuilt`) against the pages: for a round of every phase and an
  * account of each kind, a page shows a button's form exactly where the model's row lists it for that viewer and
  * phase (docs/plans/2026-12-04-round-actions-core.md, task 8). With the module's rules O1 and O2, which hold the
  * rows to `flow.RoundActions`, this is "a page shows a button where its action would be done", and the rules'
  * findings are the pages' own.
  *
  * A form whose submit is disabled, with its reason beside it, is not shown: the reason is in the button's place.
  *
  * Matching files' Disqualify and Requalify, on its Disqualified tab, under tables that have rows: each round gets a
  * conflict of interest (a file by the contest's board member) and a disqualified file. Not checked here, their rows
  * read from the templates: a preview's "Preview again" and "Apply the change" (they need a preview);
  * root's "Abandon the change" (it is a failed job's, `RoundMembershipAbandonSpec`). The round form has no Pause/Resume
  * (its Jurors panel went to "Jurors and voting", checked here).
  *
  * The round's header on each page of its menu: what it shows for a round of every phase and each viewer is
  * `views.round.RoundHeaderViewSpec`'s, rendered from values; here each page renders the header `RoundHeader.load` gives the
  * page's user (the wiring: the user with a series grant's derived role, the phase, the facts, the origin), with the
  * page's own checks, for an admin and an organizer in every phase ([[RoundActionsPagesReadSpec]], on a fixture built
  * once), and root, a series admin and an admin who judges the round on each page once (here: its fixture's series
  * grant and failed change would change the shared rounds' headers).
  *
  * Here the examples that write: the buttons' matrix (each round made a rating, with a disqualified file and a
  * conflict of interest), a job or a retired contest under a page, a Start pressed; those that only read are
  * [[RoundActionsPagesReadSpec]]'s.
  */
class RoundActionsPagesSpec extends AppDbSpec with RoundPhaseFixtures {

  import RoundActionsPages.{formPath, headerOf, pauseForms, wired}

  private val model = AsBuilt.model.resolved

  /** A button's form on its page: its `action` as the page writes it, POSTed; within `scope` of the page; `controller`:
    * of the model's rows of that id on the page, the one posting there (a button whose action two forms post, such as
    * the rating's: Distribute while the round is ready, the Rating section's Save once it is given out).
    */
  private final case class Form(page: PageId, button: String, action: String,
      scope: Document => Option[Element] = d => Some(d),
      submit: Option[String] = None, controller: Option[String] = None)

  private def buttonsOf(page: PageId, button: String, controller: Option[String]): Seq[Button] =
    model.page(page).get.controls.collect { case b: Button if b.id == button && controller.forall(_ == b.action) => b }

  private def shownTo(form: Form, viewer: Viewer, phase: Phase): Boolean =
    buttonsOf(form.page, form.button, form.controller).exists(b =>
      b.shown.viewers.get(viewer) && b.shown.phases.get(phase))

  /** The Rating section's form where one of its fields is open: `field` (a select or an input) neither disabled nor read
    * only. Its one Save is two rows of the model: the vote type and the highest rate's, and a rated round's file score's
    * (with its worst mark and criteria).
    */
  private def ratingWith(field: String)(d: Document): Option[Element] =
    Option(d.getElementById("round-rating-save")).filter(_.select(s"$field:not([disabled]):not([readonly])").size == 1)

  private def get(app: Application, email: String, path: String): Option[Document] = {
    val result = route(app, FakeRequest(GET, path).withSession(Secured.UserName -> email).withCSRFToken).get
    Option.when(status(result) == OK)(Jsoup.parse(contentAsString(result)))
  }

  /** Whether the page has the button's form: a POST form of that action with a submit that is not disabled, of
    * that text if two buttons share the action.
    */
  private def has(doc: Option[Document], form: Form): Boolean =
    doc.flatMap(form.scope).exists { within =>
      within.select(s"""form[action^="${form.action}"]""").asScala.exists { f =>
        val submits = f.select("button[type=submit], input[type=submit]").asScala.filterNot(_.hasAttr("disabled"))
        f.attr("method").equalsIgnoreCase("post") && submits.nonEmpty &&
          form.submit.forall(text => submits.exists(b => b.text() == text || b.attr("value") == text))
      }
    }

  "today's pages" should {
    "show each button's form exactly where the model's row lists it, for a round of every phase and every kind of account" in {
      testDbApp { app =>
        val c = phaseContest()
        val candidate = TestData.createAccount(
          User("candidate@example.com", "candidate@example.com", None, Set("jury"), Some("hash"), c.contest.id))
        val accounts = Seq(Viewer.Root -> c.root, Viewer.Admin -> c.admin, Viewer.Organizer -> c.organizer,
          Viewer.Juror -> c.jurors.head)
        // a conflict of interest in every round that has the contest's file 2 (its board member's): Disqualify's table
        TestData.createAccount(
          User("board@example.com", "board@example.com", None, Set(User.BOARD_ROLE), Some("hash"), c.contest.id,
            wikiAccount = Some("Board member")))
        scalikejdbc.DB.autoCommit(implicit s =>
          scalikejdbc.SQL(s"UPDATE images SET author = 'Board member' WHERE page_id = ${c.id * 1000 + 2}").update.apply())
        val seen = for {
          phase <- Phase.all
          // rated: the Rating section's file score is a rated round's (a yes/no round's section has the vote type only)
          round = withDisqualified(rated(roundIn(c, phase)), c.id * 1000 + 3)
          id = round.getId
          row = (d: Document) => Option(d.getElementById(s"round-$id"))
          pages = Seq(
            AsBuilt.Rounds -> (s"/admin/rounds?contestId=${c.id}",
              Seq(
                Form(AsBuilt.Rounds, "round-start-stop", "/admin/setround", row),
                Form(AsBuilt.Rounds, "round-release-freeze", s"/admin/rounds/$id/release-freeze", row),
                Form(AsBuilt.Rounds, "round-find-again", s"/admin/rounds/$id/find-files-again", row))),
            AsBuilt.Stat -> (s"/roundstat/$id", Seq(Form(AsBuilt.Stat, "round-juror-pause", "/round/setrounduser"))),
            AsBuilt.Rules -> (s"/admin/rounds/$id/rules",
              Seq(
                // the one form's Save, or (given out) Name and track's own form's (task B5 of the frame-and-file-rules plan)
                Form(AsBuilt.Rules, "round-form-save", "/admin/rounds/save",
                  d => Option(d.getElementById("round-rules-name")).filter(_.select("form").size > 0).orElse(Some(d)),
                  submit = Some("Save")),
                Form(AsBuilt.Rules, "round-coi-save", "/admin/rounds/save",
                  d =>
                    Option(d.getElementById("round-rules-coi")).filter(
                      _.select("input[name=section][value=coi]").size == 1)),
                Form(AsBuilt.Rules, "round-new-files", "/admin/rounds/save",
                  d =>
                    Option(d.getElementById("round-rules-new-files")).filter(
                      _.select("input[name=section][value=new-files]").size == 1)),
                // Which files of a round given out: the source edit page's form, posting to the preview
                Form(AsBuilt.Rules, "round-source-preview-submit", s"/admin/rounds/$id/source/preview"),
                Form(AsBuilt.Rules, "round-form-reapply", "/admin/rounds/save", submit = Some("Re-apply filters")),
                Form(AsBuilt.Rules, "round-cache-start", s"/contest/${c.id}/round/$id/images/cache/start"),
                // none: the model has no such row on the round form
                Form(AsBuilt.Rules, "round-juror-pause", "/round/setrounduser"))),
            // Jurors and voting: the step's Distribute while ready; given out, the texts' Save and the table's Pause/Resume;
            // the jury's changes' confirms in their sections, each with its choice (part 2: the page with that preview)
            AsBuilt.Jurors -> (s"/admin/rounds/$id/jurors",
              Seq(
                Form(AsBuilt.Jurors, "round-jurors-form", s"/admin/rounds/$id/distribute"),
                Form(AsBuilt.Jurors, "round-texts-save", s"/admin/rounds/$id/jurors/texts"),
                Form(AsBuilt.Jurors, "round-juror-pause", "/round/setrounduser"),
                // part 3: the Rating section's Save, by the field it opens
                Form(AsBuilt.Jurors, "round-rating-save", s"/admin/rounds/$id/jurors/rating",
                  ratingWith("select#voteType"),
                  controller = Some("RoundReviewController.saveRating")),
                Form(AsBuilt.Jurors, "round-form-save", s"/admin/rounds/$id/jurors/rating",
                  ratingWith("select#averageRule")))),
            AsBuilt.Jurors -> (s"/admin/rounds/$id/jurors?add=${candidate.getId}",
              Seq(
                Form(AsBuilt.Jurors, "round-juror-add-form", s"/admin/rounds/$id/add-juror"))),
            AsBuilt.Jurors -> (s"/admin/rounds/$id/jurors?reassign=${c.jurors.head.getId}",
              Seq(
                Form(AsBuilt.Jurors, "round-juror-reassign-form", s"/admin/rounds/$id/reassign-juror"))),
            AsBuilt.Jurors -> (s"/admin/rounds/$id/jurors?perFile=${if (round.distribution == 1) 2 else 1}",
              Seq(
                Form(AsBuilt.Jurors, "round-quorum-form", s"/admin/rounds/$id/quorum"))),
            // root's repair of the round's file list, on the page's first tab (design D, step 4, task 7)
            AsBuilt.Review -> (s"/admin/rounds/$id/files",
              Seq(
                Form(AsBuilt.Review, "round-files-repair", s"/admin/rounds/$id/check-images"))),
            // the Disqualified tab of Matching files (design D, step 4, part 2): its two forms (no Stop of its own:
            // RoundFilesDisqualifiedSpec)
            AsBuilt.Review -> (s"/admin/rounds/$id/files?tab=dq",
              Seq(
                Form(AsBuilt.Review, "coi-disqualify", s"/admin/rounds/$id/conflicts/disqualify"),
                Form(AsBuilt.Review, "coi-requalify", s"/admin/rounds/$id/conflicts/requalify"))))
          (viewer, account) <- accounts
          (page, (url, forms)) <- pages
          doc = get(app, account.email, url)
          form <- forms
        } yield (page, form.button, phase, viewer, doc.isDefined, has(doc, form), shownTo(form, viewer, phase))
        val differences = seen.collect {
          case (page, button, phase, viewer, _, shown, listed) if shown != listed =>
            s"${page.id}/$button, ${phase.id}, ${viewer.id}: the page ${if (shown) "shows" else "does not show"} it, " +
              s"the model ${if (listed) "lists" else "does not list"} it"
        }
        def opened(viewer: Viewer) = seen.collect { case (page, _, _, `viewer`, true, _, _) => page.id }.toSet
        val buttons = seen.map(_._2).toSet
        // not by seeing nothing: every button's form is found somewhere, and each account opens what it may
        (differences must beEmpty) and
          (buttons -- seen.collect { case (_, button, _, Viewer.Admin, _, true, _) => button } must_== Set(
            "round-release-freeze", "round-files-repair")) and
          (buttons -- seen.collect { case (_, button, _, Viewer.Root, _, true, _) => button } must beEmpty) and
          (opened(Viewer.Admin) must_== opened(Viewer.Root)) and
          (opened(Viewer.Organizer) must_== Set("stat", "rules", "review")) and
          (opened(Viewer.Juror) must beEmpty)
      }
    }
  }

  /** `r` with its file `pageId`, if it has it, disqualified (left out by a change of its files): Requalify's table. */
  private def withDisqualified(r: Round, pageId: Long): Round = {
    scalikejdbc.DB.autoCommit(implicit s =>
      scalikejdbc.SQL(s"UPDATE round_image SET status = 'dq', dq_code = 'source', " +
        s"dq_detail = 'job 1', dq_at = NOW(3) WHERE round_id = ${r.getId} AND page_id = $pageId")
        .update.apply())
    roundDao.findById(r.getId).get
  }

  /** `r` made a 1-5 rating, as stored. */
  private def rated(r: Round): Round = {
    scalikejdbc.DB.localTx(implicit s => Round.updateRates(r.getId, Round.ratesById(5)))
    roundDao.findById(r.getId).get
  }

  "the statistics [A-04]" should {

    "show an open round with a job on its key that does not hold it with Pause/Resume's reason and no live pause form" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        job(c, round, services.distribution.RoundRebalanceHandler.Kind, None, "add" -> c.jurors.head.getId)
        val doc = get(app, c.admin.email, s"/roundstat/${round.getId}")
        (RoundPhases.read(roundDao.findById(round.getId).get) === Phase.Open) and
          (doc.map(pauseForms(_).size) must beSome(0)) and
          (doc.map(_.getElementById("round-juror-pause-refused")).flatMap(Option(_)).map(_.text) must
            beSome(contain("has a job running"))) and
          (doc.map(_.select("td.juror-voting").size) must beSome(2))
      }
    }
  }

  /** A member of `c`'s series without a row of `c`, whose grant reaches `c` as its admin (as `RoundMenuParitySpec`
    * makes one).
    */
  private def seriesAdmin(c: PhaseContest): User = {
    import services.series.{ContestSeries, SeriesAdmins}
    val series = ContestSeries.createSeriesTx("Ukraine", Some("wlm"), Some("Ukraine"), None, c.root.getId).toOption.get
    require(ContestSeries.setSeries(c.id, Some(series), c.root.getId, None).isRight, "the contest in the series")
    val u = TestData.createAccount(
      User("series-admin@example.com", "series-admin@example.com", None, Set(User.ORG_COM_ROLES.head),
        Some("hash"), c.contest.id))
    require(SeriesAdmins.grant(c.root, series, u.getId, Some(c.contest.year), None).isRight, "the grant")
    TestData.removeMembership(u.getId, c.id)
    u
  }

  "the round form, File rules [design D, step 3]" should {

    "show root a retired contest's round with Stop where it is open, and Start's reason, no form, where it is not: on the statistics, the form, Matching files and Jurors and voting" in {
      testDbApp { app =>
        import scalikejdbc._
        val c = phaseContest()
        val messages = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
        val rounds =
          (Phase.givenOut ++ Phase.held).toSeq.sortBy(Phase.all.indexOf(_)).map(phase => phase -> roundIn(c, phase))
        DB.autoCommit(implicit s => sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ${c.id}".update())
        val seen = for {
          (phase, round) <- rounds
          (from, path) <- Seq("stat" -> s"/roundstat/${round.getId}", "rules" -> formPath(c, round),
            "review" -> s"/admin/rounds/${round.getId}/files", "jurors" -> s"/admin/rounds/${round.getId}/jurors")
        } yield {
          val stored = roundDao.findById(round.getId).get
          val label = views.RoundLabel.of(stored)(messages)
          val doc = get(app, c.root.email, path)
          val place = doc.flatMap(d => Option(d.getElementById("round-header-start-stop")))
          val forms = doc.toSeq.flatMap(_.select("""#round-header form[action^="/admin/setround"]""").asScala)
          val shown =
            if (forms.size == 1 && forms.head.select(s"input[type=hidden][name=from][value=$from]").size == 1 &&
                forms.head.select("input[name=setActive][value=false]").size == 1) "stop"
            else if (forms.isEmpty && place.exists(_.text.contains(messages("round.start.refused.retired", label))))
              "refused"
            else s"neither: ${place.map(_.outerHtml.take(300))}"
          (phase, from) -> shown
        }
        val expected = for {
          (phase, _) <- rounds
          from <- Seq("stat", "rules", "review", "jurors")
        } yield (phase, from) -> (if (phase == Phase.Open || phase == Phase.HeldOpen) "stop" else "refused")
        seen.toMap must_== expected.toMap
      }
    }

    "show the warning of a Start pressed in its header with no active juror, and a refused Start's reason, on the form, which keeps the round and the filter" in {
      testDbApp { app =>
        val c = phaseContest()
        val stopped = roundIn(c, Phase.Stopped)
        val ready = roundIn(c, Phase.Ready)
        c.jurors.foreach(j => TestData.setRoundUserActive(stopped.getId, j.getId, active = false))
        val filter = "?status=active&type=rated"
        val form = get(app, c.admin.email, formPath(c, stopped, filter)).get
        val start = form.selectFirst("#round-header-start-stop form")
        val fields = start.select("input[name]").asScala.toSeq.filterNot(_.attr("name") == "csrfToken")
          .map(i => i.attr("name") -> i.attr("value"))
        def press(body: Seq[(String, String)]) = route(app,
          FakeRequest(POST, start.attr("action"))
            .withFormUrlEncodedBody(body: _*).withSession(Secured.UserName -> c.admin.email).withCSRFToken)
          .get
        val started = press(fields)
        // a Start of a round not given out (a crafted POST: its header shows none), from the form
        val refused = press(Seq("currentId" -> ready.getId.toString, "parentId" -> c.id.toString, "setActive" -> "true",
          "from" -> "rules", "status" -> "active", "type" -> "rated"))
        def landed(result: scala.concurrent.Future[play.api.mvc.Result]) = Jsoup.parse(contentAsString(route(app,
          FakeRequest(GET, redirectLocation(result).get).withSession(Secured.UserName -> c.admin.email)
            .withFlash(flash(result).data.toSeq: _*).withCSRFToken)
          .get))
        (fields.toMap.get("from") must beSome("rules")) and
          (redirectLocation(started) must beSome(formPath(c, stopped, filter))) and
          (roundDao.findById(stopped.getId).get.active must beTrue) and
          (Option(landed(started).getElementById("flash-warning")).map(_.text) must beSome(
            startWith("No juror can vote in round"))) and
          (redirectLocation(refused) must beSome(formPath(c, ready, filter))) and
          (Option(landed(refused).getElementById("flash-error")).map(_.text) must beSome(
            contain("hasn't been distributed to jurors yet")))
      }
    }
  }

  "each page of the round's menu" should {

    "pass its header the values RoundHeader.load gives root, a series admin and an admin who judges the round: a round left frozen (root's release) and an open one with a failed change (root's abandon), on the statistics, File rules, Matching files' three tabs, Jurors and voting and a preview" in {
      testDbApp { app =>
        val c = phaseContest()
        val series = seriesAdmin(c)
        val frozen = roundIn(c, Phase.LeftFrozen)
        val open = roundIn(c, Phase.Open)
        val failed = RoundHeaderFixture.failedChange(c, open)
        val abandon = routes.RoundMembershipJobController.abandon(failed).url
        val seen = for {
          round <- Seq(frozen, open)
          id = round.getId
          lines = listVersion(c, round)
          job = previewJob(c, round)
          (path, here, from, tab) <- Seq(
            (s"/roundstat/$id", flow.MenuTab.Statistics, "stat", None),
            (formPath(c, round), flow.MenuTab.Rules, "rules", None),
            (s"/admin/rounds/$id/files", flow.MenuTab.Files, "review", Some("in")),
            (s"/admin/rounds/$id/files?tab=dq", flow.MenuTab.Files, "review", Some("dq")),
            (s"/admin/rounds/$id/files?tab=lines&version=$lines", flow.MenuTab.Files, "review", Some("lines")),
            (s"/admin/rounds/$id/jurors", flow.MenuTab.Jurors, "jurors", None),
            (s"/admin/rounds/$id/source/preview/$job", flow.MenuTab.Files, "", None))
          account <- Seq(c.root, series, c.adminJuror)
        } yield {
          val result =
            route(app, FakeRequest(GET, path).withSession(Secured.UserName -> account.email).withCSRFToken).get
          val header = headerOf(c, account, round, here, from, tab, Some(lines))
          val problems =
            if (status(result) != OK) Seq(s"answers ${status(result)}")
            else {
              val d = Jsoup.parse(contentAsString(result))
              // root's Abandon on the open round posts to the failed job itself, on a page an origin names (not on a
              // preview): the job the header reads, not one the job's own fields name
              val abandons = d.select("#round-header form#round-header-abandon").asScala.map(_.attr("action")).toSeq
              val wanted = if (account == c.root && round == open && from.nonEmpty) Seq(abandon) else Nil
              header.fold(Seq("no header"))(h => wired(app, d, h).toSeq) ++
                Option.when(abandons != wanted)(s"Abandon posts to $abandons, not $wanted")
            }
          (account, header, problems.map(p => s"$path, ${account.email}: $p"))
        }
        // not by comparing nothing: root's release and abandon offered, the series admin's Start or Stop
        (seen.flatMap(_._3) must beEmpty) and
          (seen.exists { case (a, h, _) =>
            a == c.root && h.exists(_.release == flow.Availability.Offered)
          } must beTrue) and
          (seen.exists { case (a, h, _) =>
            a == c.root && h.exists(_.abandon == flow.Availability.Offered)
          } must beTrue) and
          (seen.exists { case (a, h, _) =>
            a == series && h.exists(_.startStop == flow.Availability.Offered)
          } must beTrue)
      }
    }
  }
}
