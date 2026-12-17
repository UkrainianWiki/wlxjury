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
  * `views.RoundHeaderViewSpec`'s, rendered from values; here each page renders the header `RoundHeader.load` gives the
  * page's user (the wiring: the user with a series grant's derived role, the phase, the facts, the origin), with the
  * page's own checks, for an admin and an organizer in every phase, and root, a series admin and an admin who judges
  * the round on each page once.
  */
class RoundActionsPagesSpec extends AppDbSpec with RoundPhaseFixtures {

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
        val candidate = User.create(
          User("candidate@example.com", "candidate@example.com", None, Set("jury"), Some("hash"), c.contest.id))
        val accounts = Seq(Viewer.Root -> c.root, Viewer.Admin -> c.admin, Viewer.Organizer -> c.organizer,
          Viewer.Juror -> c.jurors.head)
        // a conflict of interest in every round that has the contest's file 2 (its board member's): Disqualify's table
        User.create(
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

  /** Whether `href` leads to round `id`'s Matching files, but to its Disqualified tab (`tab=dq`): that tab is the section
    * of the round's disqualified files and conflicts of interest, which the pages link as a section (design D, step 4,
    * part 2; the flow model's variant "the Disqualified tab").
    */
  private def toFilesPage(href: String, id: Long): Boolean =
    href.startsWith(s"/admin/rounds/$id/files") && !href.contains("tab=dq")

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

  /** A page's live Pause/Resume forms: POSTs to the pause endpoint with a submit that is not disabled. */
  private def pauseForms(d: Document) =
    d.select("""form[action^="/round/setrounduser"]""").asScala.filter(f =>
      f.attr("method").equalsIgnoreCase("post") &&
        f.select("button[type=submit], input[type=submit]").asScala.exists(b => !b.hasAttr("disabled")))

  /** The jury's changes and their reasons, which are on "Jurors and voting" only (part 2 of
    * docs/plans/2026-12-04-jurors-and-voting.md).
    */
  private val JuryLinks =
    """#round-juror-add-link, #round-quorum-link, #round-quorum-own-juror, a.round-juror-share, """ +
      """a.round-juror-reassign, a[href*="add="], a[href*="reassign="], a[href*="perFile="], """ +
      """a[href*="#round-jurors-add"], a[href*="#round-jurors-per-file"]"""

  "the statistics [A-04]" should {

    "show Pause/Resume as flow.RoundActions has it, and none of the jury's changes, for a round of every phase and every kind of account" in {
      testDbApp { app =>
        val c = phaseContest()
        val accounts = Seq(c.root, c.admin, c.adminJuror, c.organizer, c.jurors.head)
        val seen = for {
          phase <- Phase.all
          round = roundIn(c, phase)
          account <- accounts
          doc <- get(app, account.email, s"/roundstat/${round.getId}").toSeq
        } yield {
          val sessionUser = sessionOf(account, c.id)
          val stored = roundDao.findById(round.getId).get
          val pause = RoundViewers.of(sessionUser, stored).fold[flow.Availability](flow.Availability.Hidden)(viewer =>
            flow.RoundActions.of(RoundPhases.read(stored), viewer, RoundActionFacts.read(sessionUser, stored))
              .getOrElse("round-juror-pause", flow.Availability.Hidden))
          val forms = pauseForms(doc).size
          val reason = Option(doc.getElementById("round-juror-pause-refused")).map(_.text)
          val where = s"${phase.id}, ${account.email}"
          val shown = pause match {
            case flow.Availability.Offered =>
              Option.when(forms == 0 || reason.isDefined)(
                s"$where: offered; the page shows $forms forms, reason $reason")
            case flow.Availability.Refused(key) =>
              Option.when(forms > 0 || !reason.exists(_.nonEmpty) || doc.select("td.juror-voting").isEmpty)(
                s"$where: refused ($key); the page shows $forms forms, reason $reason")
            case flow.Availability.Hidden =>
              Option.when(forms > 0 || reason.isDefined)(s"$where: hidden; the page shows $forms forms, reason $reason")
          }
          val jury = Option.when(!doc.select(JuryLinks).isEmpty)(s"$where: the jury's changes on the statistics: " +
            doc.select(JuryLinks).asScala.map(_.outerHtml.take(120)).mkString("; "))
          (phase, account, pause, shown.toSeq ++ jury.toSeq)
        }
        def offeredTo(account: User) =
          seen.collect { case (phase, a, flow.Availability.Offered, _) if a == account => phase }.toSet
        def refusedTo(account: User) =
          seen.collect { case (phase, a, _: flow.Availability.Refused, _) if a == account => phase }.toSet
        // not by seeing nothing: the admins and root get the buttons where the round is free and the reason where a job
        // holds it; the organizer opens the page in every phase, the juror in none
        (seen.flatMap(_._4) must beEmpty) and
          (offeredTo(c.admin) must_== Set[Phase](Phase.Open, Phase.Stopped, Phase.FrozenForOther, Phase.LeftFrozen)) and
          (offeredTo(c.root) must_== offeredTo(c.admin)) and
          (offeredTo(c.adminJuror) must_== offeredTo(c.admin)) and
          (refusedTo(c.admin) must_== Set[Phase](Phase.HeldOpen, Phase.HeldStopped)) and
          (seen.count(_._2 == c.organizer) must_== Phase.all.size) and
          (seen.count(_._2 == c.jurors.head) must_== 0)
      }
    }

    "show the round's header as RoundHeader has it, its one h1, the browser's title of its tab and the round, no id twice and no removed link or line, for a round of every phase, for an admin and an organizer [design D, step 3]" in {
      testDbApp { app =>
        val c = phaseContest()
        val accounts = Seq(c.admin, c.organizer)
        val seen = for {
          phase <- Phase.all
          round = roundIn(c, phase)
          account <- accounts
        } yield {
          val id = round.getId
          val where = s"${phase.id}, ${account.email}"
          val shown = pageShown(app, c, account, round, s"/roundstat/$id", flow.MenuTab.Statistics, "stat") { d =>
            // no link of the page's own to another tab's page: the review page, Round info or the round form are the
            // header's tabs (its File rules tab is the one link to either); a link to Matching files' Disqualified tab
            // (its section of the round's disqualified files, design D step 4, part 2) is a section's, as the form's
            // pointers to Jurors and voting's sections
            Seq(Option.when(d.select("#round-setup-state").size > 0 || d.select("a[href]").asScala.exists(a =>
              !a.parents.asScala.exists(_.id == "round-header") && toFilesPage(a.attr("href"), id)) ||
              outsideHeader(d, s"/admin/rounds/$id/rules").nonEmpty)(
              s"a removed link or line: ${outsideHeader(d, s"/admin/rounds/$id/rules")}"
            ))
          }
          (phase, account, shown.map(_._1.startStop).toOption,
            shown.fold(code => Seq(s"$where: the statistics do not open ($code)"), _._2.map(p => s"$where: $p")))
        }
        // not by seeing nothing: the admin's header with Start or Stop where the round is given out or held, the
        // organizer's with none
        (seen.flatMap(_._4) must beEmpty) and
          (seen.collect { case (phase, a, Some(flow.Availability.Offered), _) if a == c.admin => phase }.toSet must_==
            (Phase.givenOut ++ Phase.held)) and
          (seen.collect { case (_, a, Some(s), _) if a == c.organizer => s }.toSet must_== Set[flow.Availability](
            flow.Availability.Hidden))
      }
    }

    "show a Start or Stop's success, error and warning where the header's button lands" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val result = route(app,
          FakeRequest(GET, s"/roundstat/${round.getId}").withSession(Secured.UserName -> c.admin.email)
            .withFlash("success" -> "Done here", "error" -> "Refused here",
              RoundController.WarningFlash -> "Warned here").withCSRFToken)
          .get
        val doc = Jsoup.parse(contentAsString(result))
        (status(result) === OK) and
          (Seq("flash-success", "flash-error", "flash-warning").map(i => Option(doc.getElementById(i)).map(_.text)) ===
            Seq(Some("Done here"), Some("Refused here"), Some("Warned here")))
      }
    }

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
    val u = User.create(User("series-admin@example.com", "series-admin@example.com", None, Set(User.ORG_COM_ROLES.head),
      Some("hash"), c.contest.id))
    require(SeriesAdmins.grant(c.root, series, u.getId, Some(c.contest.year), None).isRight, "the grant")
    UserContestJdbc.delete(u.getId, c.id)
    u
  }

  private def formPath(c: PhaseContest, r: Round, more: String = ""): String =
    s"/admin/rounds/${r.getId}/rules$more"

  "the round form, File rules [design D, step 3]" should {

    "show the round's header as RoundHeader has it, its one h1, its title, the help line, no id twice, for a round of every phase, for an admin; an organizer Round info's content there, read only, under the bar of rounds, its source line's link once [design D, step 5]" in {
      testDbApp { app =>
        val c = phaseContest()
        val messages = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
        val seen = for {
          phase <- Phase.all
          round = roundIn(c, phase)
          account <- Seq(c.admin, c.organizer)
        } yield {
          val id = round.getId
          val where = s"${phase.id}, ${account.email}"
          val shown = pageShown(app, c, account, round, formPath(c, round), flow.MenuTab.Rules, "rules") { d =>
            if (account == c.organizer) {
              // every address the page links or posts to answers the organizer: 200, or a redirect to a page that does
              // (the round's frame: the bar of rounds, the header, the help line and the tab; the top bar is every page's)
              val frame = d.select("#round-frame")
              val addresses = (frame.select("a[href]").asScala.map(_.attr("href")) ++ frame.select(
                "form[action]").asScala.map(_.attr("action")))
                .map(_.takeWhile(_ != '#')).filter(u =>
                  u.startsWith("/") && !u.startsWith("//") && !u.startsWith("/assets")).distinct.toSeq
              def opens(u: String, hops: Int = 2): Boolean = {
                val res =
                  route(app, FakeRequest(GET, u).withSession(Secured.UserName -> account.email).withCSRFToken).get
                status(res) == OK || (hops > 0 && Set(SEE_OTHER, FOUND)(status(res)) &&
                  redirectLocation(res).exists(l =>
                    l.startsWith("/") && !l.startsWith("/auth") && opens(l.takeWhile(_ != '#'), hops - 1)))
              }
              Seq(
                Option.when(frame.isEmpty || frame.select(
                  "form, button[type=submit], input[type=submit], input[name=csrfToken]").size > 0)(
                  "a form or a button that posts"),
                Option.when(d.select("section.wlx-rules-section[data-mode=open], .wlx-rules-reason").size > 0)(
                  "an open section or a reason"),
                Option.when(d.select("a.round-source-link").size != 1 || d.select(
                  "#round-rules-row-source a.round-source-link").size != 1)(
                  s"the source line's link: ${d.select("a.round-source-link").size}"),
                Option.when(!(d.getElementById("round-stat-rounds") != null &&
                  d.html.indexOf("id=\"round-stat-rounds\"") < d.html.indexOf("id=\"round-header\"")))(
                  "the bar of rounds"),
                Option.when(addresses.isEmpty)("no address"),
                addresses.filterNot(u => opens(u)) match {
                  case Nil => None
                  case bad => Some(s"addresses the organizer can't open: $bad")
                }
              )
            } else
              Seq(
                // no link of the page's own to Round info or the review page (the header's tab is the one), and the header
                // outside the round form's form
                Option.when(d.select(s"a[href^='/admin/rounds/$id/info']").size > 0 ||
                  d.select("a[href]").asScala.exists(a =>
                    !a.parents.asScala.exists(_.id == "round-header") &&
                      !a.hasClass("round-source-link") && toFilesPage(a.attr("href"), id)))(
                  "a removed link"),
                // the one exception: the source line (design D, step 4, task 7), once, where the form shows it (a round
                // given out)
                Option.when(d.select("a.round-source-link").size != d.select(
                  "#round-rules-files[data-mode=read] #round-rules-row-source").size ||
                  d.select("a.round-source-link").asScala.exists(a =>
                    !a.parents.asScala.exists(_.id == "round-rules-row-source")))(
                  "the source line's link not once in its place"),
                // the one form, or (given out, task B5) the sections' own forms
                Option.when(d.select("#round-frame form #round-header").size > 0 ||
                  d.select("form#round-form, #round-rules-name form").isEmpty)(
                  "the header inside the round form's form, or no form"),
                Option.when(!Option(d.selectFirst("#round-header + #round-tab-help")).exists(
                  _.text.startsWith(messages("round.rules.help"))
                ))(
                  "no help line under the menu"
                )
              )
          }
          (phase, account, shown.map(_._1.startStop).toOption,
            shown.fold(code => Seq(s"$where: the form does not open ($code)"), _._2.map(p => s"$where: $p")))
        }
        // not by seeing nothing: the admin's header with Start or Stop where the round is given out or held
        (seen.flatMap(_._4) must beEmpty) and
          (seen.collect { case (phase, a, Some(flow.Availability.Offered), _) if a == c.admin => phase }.toSet must_==
            (Phase.givenOut ++ Phase.held)) and
          (seen.count(_._2 == c.organizer) === Phase.all.size)
      }
    }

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

    "show the new-round form its three steps, the first current, no state, no button and no link of a round, its h1 and title Add round, and the help line" in {
      testDbApp { app =>
        val c = phaseContest()
        val doc = get(app, c.admin.email, s"/admin/rounds/new?contestId=${c.id}")
        doc must beSome[Document].like { case d =>
          (d.select("h1").asScala.map(h => h.id -> h.text).toSeq === Seq("round-header-name" -> "Add round")) and
            (d.title === "Add round") and
            (d.select("#round-header-menu li[data-tab]").asScala.map(li =>
              (li.attr("data-step"), li.select("[aria-current]").size)).toSeq ===
              Seq(("1", 1), ("2", 0), ("3", 0))) and
            (d.select("#round-header-menu a:not(.help-link), #round-header form, #round-header-state").size === 0) and
            (d.select("#round-setup-steps").size === 0) and
            (views.HelpLinksCheck.visibleText(
              d.selectFirst("#round-header + #round-tab-help")) === "Which files this round takes") and
            (skippedHeading(d) must beNone)
        }
      }
    }

    "show the warning of a Start pressed in its header with no active juror, and a refused Start's reason, on the form, which keeps the round and the filter" in {
      testDbApp { app =>
        val c = phaseContest()
        val stopped = roundIn(c, Phase.Stopped)
        val ready = roundIn(c, Phase.Ready)
        c.jurors.foreach(j => RoundUser.setActive(stopped.getId, j.getId, active = false))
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

  /** A heading level skipped on the page: a heading more than one level below the heading before it (an h3 right after
    * the header's h1). None where each heading's level is at most one more than the one before it.
    */
  private def skippedHeading(d: Document): Option[String] = {
    val headings = d.select("h1, h2, h3, h4, h5, h6").asScala.toSeq.map(h => h.tagName.drop(1).toInt -> h.text.take(60))
    headings.zip(headings.drop(1)).collectFirst {
      case ((a, before), (b, heading)) if b > a + 1 =>
        s"heading h$b \"$heading\" right after h$a \"$before\""
    }
  }

  /** The header `RoundHeader.load` gives `account` for `round` on a page of `here` named by `from` ("": no origin), as the
    * page's builder passes the user (`RoundHeader.load`'s scaladoc), with Matching files' tab and version: what the page
    * should render (`views.RoundHeaderViewSpec` holds the rendering of its values).
    */
  private def headerOf(c: PhaseContest, account: User, round: Round, here: flow.MenuTab, from: String,
      tab: Option[String], version: Option[Long]): Option[RoundHeader] =
    RoundHeader.load(roundDao.findById(round.getId).get, Secured.withDerivedRoles(sessionOf(account, c.id)), here,
      RoundOrigin.parse(Some(from)), RoundsFilter.Default).map(h =>
      if (h.origin.contains(RoundOrigin.Review))
        h.copy(tab = tab, version = version.filter(_ => tab.contains(RoundReviewController.LinesTab)))
      else h)

  /** The header's markup with its CSRF tokens' values left out: each render has its own. */
  private def markup(e: Element): String = {
    val copy = e.clone()
    copy.select("input[name=csrfToken]").removeAttr("value")
    copy.outerHtml
  }

  /** Whether the page passes the header its values: its `#round-header` is the rendering of [[headerOf]]'s header. */
  private def wired(app: Application, d: Document, header: RoundHeader): Option[String] = {
    val messages = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
    val expected = Jsoup.parse(views.html.round.menu(header)(messages, FakeRequest(GET, "/").withCSRFToken).body)
      .getElementById("round-header")
    val shown = Option(d.getElementById("round-header"))
    Option.when(!shown.map(markup).contains(markup(expected)))(
      s"the header is not RoundHeader's: ${shown.map(_.outerHtml.take(600))}")
  }

  /** What a page of the round's menu shows, for `account` on the page of `round` at `path`: the header `RoundHeader.load`
    * gives it there ([[wired]]), the browser's title of its tab (or `titleKey`, a page's own name) and the round, one
    * h1, the menu's one list of steps (the step bar's gone), no heading level skipped, no id twice, and `extra`'s checks
    * of the page. Left: the page is refused (its status).
    */
  private def pageShown(app: Application, c: PhaseContest, account: User, round: Round, path: String,
      here: flow.MenuTab, from: String, titleKey: Option[String] = None, tab: Option[String] = None,
      version: Option[Long] = None)(
      extra: Document => Seq[Option[String]]): Either[Int, (RoundHeader, Seq[String])] = {
    val messages = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
    val result = route(app, FakeRequest(GET, path).withSession(Secured.UserName -> account.email).withCSRFToken).get
    val code = status(result)
    if (code != OK) Left(code)
    else {
      val d = Jsoup.parse(contentAsString(result))
      val header = headerOf(c, account, round, here, from, tab, version).get
      val title = titleKey.fold(header.pageTitle(messages))(k => header.titleOf(k)(messages).browser.getOrElse(""))
      val ids = d.select("[id]").asScala.map(_.id).toSeq
      val twice = ids.groupBy(identity).collect { case (i, n) if n.size > 1 => i }
      val problems = Seq(
        wired(app, d, header),
        Option.when(d.title != title)(s"title ${d.title}, not $title"),
        Option.when(d.select("h1").size != 1)(s"h1s ${d.select("h1").asScala.map(_.outerHtml.take(120)).mkString("; ")}"),
        Option.when(twice.nonEmpty)(s"ids twice: ${twice.mkString(", ")}"),
        // the step bar's list gone: the menu's is the one list of steps
        Option.when(d.select(".wlx-setup-steps").size != 1)("the step bar"),
        skippedHeading(d)
      ).flatten ++ extra(d).flatten
      Right(header -> problems)
    }
  }

  /** The links of `d` outside the round's header whose path (its query apart) is `path`: the page's own, not the top
    * bar's Pages menu's Statistics, which opens this round's (RoundMenuParitySpec).
    */
  private def outsideHeader(d: Document, path: String): Seq[String] =
    d.select("a[href]").asScala.toSeq.filter(a =>
      !a.parents.asScala.exists(_.id == "round-header") &&
        !(a.id == "menu-statistics" && a.parents.asScala.exists(_.id == "pages-menu")) &&
        a.attr("href").takeWhile(c => c != '?' && c != '#') == path).map(a =>
      Option(a.id).filter(_.nonEmpty).getOrElse(a.outerHtml.take(80)))

  /** The review page's links outside its header to the round's other tabs' pages, but its step's Next button. */
  private def others(d: Document, id: Long): Seq[String] =
    Seq(s"/admin/rounds/$id/rules", s"/roundstat/$id", s"/admin/rounds/$id/jurors")
      .flatMap(outsideHeader(d, _)).filterNot(_ == "round-review-distribute-link")

  "Matching files, the review page [design D, step 3]" should {

    "show the round's header as RoundHeader has it, with the tab shown (and on the lines tab its version), its one h1, its title, the help line while set up, no link of its own to another tab's page, no id twice, for a round of every phase, for an admin and an organizer" in {
      testDbApp { app =>
        val c = phaseContest()
        val messages = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
        val accounts = Seq(c.admin, c.organizer)
        val seen = for {
          phase <- Phase.all
          round = roundIn(c, phase)
          // a list version, so that the lines tab opens (design D, step 4, part 3)
          lines = listVersion(c, round)
          account <- accounts
          // the first tab, the Disqualified tab (design D, step 4, part 2) and the lines tab (part 3), whose buttons post it
          tab <- Seq("in", "dq", "lines")
        } yield {
          val id = round.getId
          val where = s"${phase.id}, ${account.email}, $tab"
          val path = tab match {
            case "in"    => s"/admin/rounds/$id/files"
            case "lines" => s"/admin/rounds/$id/files?tab=lines&version=$lines"
            case _       => s"/admin/rounds/$id/files?tab=$tab"
          }
          val shown = pageShown(app, c, account, round, path, flow.MenuTab.Files, "review", tab = Some(tab),
            version = Some(lines)) { d =>
            Seq(
              // the tab's help line (the round's frame, part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md):
              // in every phase, its step's words while the round is set up
              Option.when(!Option(d.selectFirst("#round-header + #round-tab-help")).exists(_.text.startsWith(
                messages(if (Phase.setup(phase)) "round.files.help.setup" else "round.files.help")
              )))(
                "the help line"),
              // the other tabs' pages linked by the header only: no Round info, Edit round N, statistics' or Jurors and
              // voting link of the page's own, but the step's own Next button (design D keeps it, below)
              Option.when(others(d, id).nonEmpty)(s"links outside the header: ${others(d, id)}"),
              // the forward button stays, for those who administer the round, once its files are checked
              Option.when((phase == Phase.Ready && account != c.organizer) != (d.select(
                "a#round-review-distribute-link").size == 1))(
                "the forward button"),
              Option.when(d.getElementById("round-review-tabs") == null)("the page's own tabs of files"),
              // the contest's Import and Authors buttons, where the viewer has one, above the page's tabs of files
              Option.when(d.select("#round-review-contest-links").size > 0 &&
                d.select("#round-review > #round-review-contest-links ~ #round-review-tabs").size != 1)(
                "the contest's buttons not above the tabs of files"
              )
            )
          }
          (phase, account, shown.map(_._1.startStop).toOption,
            shown.fold(code => Seq(s"$where: refused ($code)"), _._2.map(p => s"$where: $p")))
        }
        // not by seeing nothing: the admin's header with Start or Stop where the round is given out or held, posting
        // the tab (RoundHeaderViewSpec), the organizer's with none
        (seen.flatMap(_._4) must beEmpty) and
          (seen.size === Phase.all.size * accounts.size * 3) and
          (seen.collect { case (phase, a, Some(flow.Availability.Offered), _) if a == c.admin => phase }.toSet must_==
            (Phase.givenOut ++ Phase.held)) and
          (seen.collect { case (_, a, Some(s), _) if a == c.organizer => s }.toSet must_== Set[flow.Availability](
            flow.Availability.Hidden))
      }
    }
  }

  "Jurors and voting [design D, step 3]" should {

    "show the round's header as RoundHeader has it, its one h1, its title, no link of its own to another tab's page or to Rounds, no id twice, for a round of every phase, for an admin; an organizer does not open it" in {
      testDbApp { app =>
        val c = phaseContest()
        val seen = for {
          phase <- Phase.all
          round = roundIn(c, phase)
          account <- Seq(c.admin, c.organizer)
        } yield {
          val id = round.getId
          val where = s"${phase.id}, ${account.email}"
          val shown = pageShown(app, c, account, round, s"/admin/rounds/$id/jurors", flow.MenuTab.Jurors, "jurors") {
            d =>
              val outside = Seq(s"/admin/rounds/$id/files", s"/admin/rounds/$id/rules").flatMap(outsideHeader(d, _))
              Seq(
                Option.when(outside.nonEmpty)(s"links outside the header: $outside"),
                // Rounds is in the top bar's Pages menu: no link of the page's own to it
                Option.when(d.select("#round-jurors a[href^='/admin/rounds?']").size > 0)("a link to Rounds"),
                Option.when(d.select("#round-header + #round-tab-help a.help-link").size != 1)("the help line"),
                // the job's hold said by the header's state
                Option.when(d.getElementById("round-jurors-hold") != null)("the hold's own line")
              )
          }
          val problems =
            if (account == c.organizer)
              Option.when(shown != Left(FORBIDDEN))(s"$where: the organizer gets $shown").toSeq
            else shown.fold(code => Seq(s"$where: refused ($code)"), _._2.map(p => s"$where: $p"))
          (phase, account, shown.map(_._1.startStop).toOption, problems)
        }
        (seen.flatMap(_._4) must beEmpty) and
          (seen.collect { case (phase, a, Some(flow.Availability.Offered), _) if a == c.admin => phase }.toSet must_==
            (Phase.givenOut ++ Phase.held))
      }
    }
  }

  "the pages of a tab: a preview [design D, step 3, part 2; Disqualified files a tab since step 4, part 2, a list's lines since part 3; Round info File rules since step 5, Edit source and filters its Which files since step 5, part 2]" should {

    "show the round's header as RoundHeader has it with no origin, so no button, the page's name as its title and h2, no link of the page's own to a tab's page, no heading level skipped, no id twice; for a round of every phase, for an admin and an organizer" in {
      testDbApp { app =>
        val c = phaseContest()
        val messages = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
        val accounts = Seq(c.admin, c.organizer)
        val seen = for {
          phase <- Phase.all
          round = roundIn(c, phase)
          id = round.getId
          job = previewJob(c, round)
          // page, address; a preview belongs to Matching files, opened without an origin (final fix wave, minor 2) or
          // from the review page, where its Back goes
          (page, path) <- Seq(
            "preview" -> s"/admin/rounds/$id/source/preview/$job",
            "preview from review" -> s"/admin/rounds/$id/source/preview/$job?from=review")
          account <- accounts
        } yield {
          val where = s"$page, ${phase.id}, ${account.email}"
          val nameKey = "round.source.preview.title"
          val shown = pageShown(app, c, account, round, path, flow.MenuTab.Files, "", Some(nameKey)) { d =>
            // the page's own links: outside the header and outside any nav (the top bar, the bar of rounds)
            val own = d.select("a[href]").asScala.toSeq
              .filterNot(a => a.parents.asScala.exists(p => p.id == "round-header" || p.tagName == "nav"))
            // the tabs' pages, linked by the header only: a preview keeps its Back
            val toTabs = own.filter { a =>
              val path = a.attr("href").takeWhile(ch => ch != '?' && ch != '#')
              // the source line links Matching files on purpose (design D, step 4, task 7: its lines tab where the source
              // has lines), as the links to the Disqualified tab
              (path == s"/admin/rounds/$id/files" && toFilesPage(a.attr("href"), id) && !a.id.startsWith(
                "round-source-preview-back") &&
                !a.hasClass("round-source-link") &&
                a.id != "round-source-edit-cancel") ||
                path == s"/roundstat/$id" ||
                (path == s"/admin/rounds/$id/rules" && !a.attr("href").contains("#"))
            }.map(a => Option(a.id).filter(_.nonEmpty).getOrElse(a.outerHtml.take(80)))
            Seq(
              Option.when(d.select("#round-setup-state").size > 0)(
                s"a removed line: ${d.select("#round-setup-state").asScala.map(_.outerHtml.take(80))}"),
              Option.when(toTabs.nonEmpty)(s"links to a tab's page outside the header: $toTabs"),
              // the source line's link, in its source row only (before and after, where the preview is done)
              Option.when(d.select("a.round-source-link").size > 2 ||
                d.select("a.round-source-link").asScala.exists(a =>
                  !a.parents.asScala.exists(_.id == "round-source-preview-source")))(
                s"the source line's link out of its place: ${d.select("a.round-source-link").size}"),
              // its name
              Option.when(!Option(d.getElementById("round-source-preview-title")).exists(h =>
                h.tagName == "h2" && h.text.startsWith(messages(nameKey))))(
                s"the page's h2: ${Option(d.getElementById("round-source-preview-title")).map(_.outerHtml.take(160))}"),
              // what the page keeps: its Back
              Option.when(d.getElementById("round-source-preview-back-link") == null)("no Back")
            )
          }
          (page, phase, account, shown.map(_._1).toOption, shown.fold(_ => Nil, _._2.map(p => s"$where: $p")))
        }
        (seen.flatMap(_._5) must beEmpty) and
          // no origin and so no button on a page of a tab (RoundHeaderViewSpec)
          (seen.collect { case (page, _, _, Some(h), _) if h.origin.nonEmpty => page } must beEmpty) and
          // not by seeing nothing: each page opens for an admin and an organizer somewhere
          foreach(for (page <- Seq("preview", "preview from review"); a <- accounts) yield page -> a) {
            case (page, a) =>
              seen.collect { case (`page`, phase, `a`, Some(_), _) => phase } aka s"$page, ${a.email}" must not(beEmpty)
          }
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
