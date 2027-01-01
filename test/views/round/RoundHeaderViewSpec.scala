package views
package round

import controllers.routes
import controllers.{RoundActionFacts, RoundHeader, RoundOrigin, RoundPhases, RoundReviewController, RoundsFilter}
import db.scalikejdbc.Round
import flow.{Availability, MenuTab, Phase, RoundActions, RoundMenuRule, TabState, Viewer}
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.i18n.Messages
import play.api.libs.json.{JsObject, Json}
import play.api.mvc.Request
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.distribution.{RoundDistributionHandler, RoundJobHold, RoundMembershipHandler, RoundRebalanceHandler}
import services.jobs.{Job, JobStatus}
import testkit.AppSpec
import ua.org.wikimedia.wlx.jury.ContestJury

import java.time.Instant
import scala.jdk.CollectionConverters._

/** The header of a round's pages (`controllers.RoundHeader`, rendered by `views.html.round.menu`; design D, step 3,
  * docs/plans/2026-12-04-round-pages-d.md §1) from values, with no app and no database (testing practices §1.5): a round
  * of every phase (`flow.Phase.all`), each viewer (`flow.Viewer.all`), each page that shows the header (each tab's own
  * page, Matching files' three tabs, a page no origin names) and the facts its buttons read (the plain case, a retired
  * contest, a failed change root may abandon). What it shows is driven from the flow module, not restated:
  *  - no header for a viewer `flow.RoundMenuRule` gives no menu (a juror);
  *  - the menu's tabs in `RoundMenuRule`'s order and states: a link to the tab's page with the Rounds page's filter, the
  *    page's own tab as text, a tab not open yet or not this viewer's as text with its reason for a screen reader; the
  *    page's tab marked; the setup's numbered steps in an ordered list, the steps behind it done;
  *  - one `h1`, the round's name; the state line (its key a message, its badge for a frozen round, what happens next for a
  *    held one);
  *  - Start or Stop, root's release and root's abandon as `flow.RoundActions` answers them for the facts
  *    (`RoundActionFacts.forHeader`), Start or Stop only where the round is given out or held: a POST form with the CSRF
  *    field posting the page as its origin, the filter and Matching files' tab where offered; the reason in its place where
  *    refused; nothing where hidden, and nothing at all on a page no origin names.
  *
  * The pages pass the header its values (`RoundHeader.load` for the session's user): each page's own spec holds that
  * wiring (`RoundActionsPagesSpec`, `RoundMenuParitySpec`); the facts' reading is `RoundHeaderDbSpec`'s, the buttons'
  * POSTs and their refusals `RoundHeaderSpec`'s.
  */
class RoundHeaderViewSpec extends AppSpec {

  private implicit val request: Request[_] = FakeRequest("GET", "/").withCSRFToken
  private implicit val messages: Messages = LargeViewRenders.realMessages

  private val ContestId = 5L
  private val RoundId = 7L
  private val contest = ContestJury(Some(ContestId), "WLM", 2026, "Ukraine", None)
  private val filter =
    RoundsFilter.Default.withStatus(RoundsFilter.Status.Active).withKind(RoundsFilter.Kind.Rated)

  private def job(id: Long, kind: String, status: String, params: JsObject, state: JsObject = Json.obj())
      : Job =
    Job(id, kind, Some(ContestId), Some(RoundDistributionHandler.SubjectType), Some(RoundId), None, status, params,
      state, None, None, None, None, 0, None, None, Instant.EPOCH, None, None, None, None)

  /** A juror's add holding the round (a phase held by a job of its own). */
  private val adding = job(11, RoundRebalanceHandler.Kind, JobStatus.Running, Json.obj("add" -> 3))

  /** A change of the round's files that failed after saving: root may abandon it. */
  private val failedChange = job(12, RoundMembershipHandler.Kind, JobStatus.Failed,
    Json.obj("roundId" -> RoundId, "action" -> "source_edit"), Json.obj("phase" -> "remove", "committed" -> true))

  /** A change of the jurors per file that failed after saving: root may abandon it, with the quorum's own help. */
  private val failedQuorum = job(13, RoundRebalanceHandler.Kind, JobStatus.Failed,
    Json.obj("action" -> RoundRebalanceHandler.Action.Quorum, "to" -> 2), Json.obj("committed" -> true))

  private def reapply(status: String) =
    job(14, RoundDistributionHandler.Kind, status,
      Json.obj("mode" -> RoundDistributionHandler.Mode.Fill,
        "fromReview" -> true, "reapply" -> true))

  /** The round in `phase`, as its row reads: being set up or created (`distributing`), open or not, frozen. */
  private def roundIn(phase: Phase, name: Option[String] = None): Round = {
    val r = Round(Some(RoundId), 3, name, ContestId)
    phase match {
      case Phase.Matching | Phase.NoFiles | Phase.Unfinished | Phase.Ready | Phase.Distributing =>
        r.copy(distributing = true, status = Some(Round.Status.Paused))
      case Phase.CreationFailed | Phase.CreationIncomplete =>
        r.copy(distributing = true, status = Some(Round.Status.Draft))
      case Phase.CreationCancelled                 => r.copy(distributing = true, status = Some(Round.Status.Cancelled))
      case Phase.Open | Phase.HeldOpen             => r.copy(active = true)
      case Phase.Stopped | Phase.HeldStopped       => r
      case Phase.FrozenForOther | Phase.LeftFrozen => r.copy(freezeCount = 1)
    }
  }

  /** The phase's reading: a re-apply that failed for a round whose re-apply did not finish, the job holding a held round,
    * `latest` the round's latest job otherwise.
    */
  private def readingOf(phase: Phase, latest: Option[Job]): RoundPhases.Reading = phase match {
    case Phase.Unfinished                   => RoundPhases.Reading(phase, latest, Some(reapply(JobStatus.Failed)), None)
    case Phase.HeldOpen | Phase.HeldStopped =>
      RoundPhases.Reading(phase, latest.orElse(Some(adding)), None,
        Some(RoundJobHold(adding, open = phase == Phase.HeldOpen)))
    case _ => RoundPhases.Reading(phase, latest, None, None)
  }

  /** A page that shows the header: its tab, its origin (none: a page no origin names, a preview), and what Matching files
    * passes, its tab of files and on its lines tab the version.
    */
  private final case class Page(name: String, here: MenuTab, origin: Option[RoundOrigin], tab: Option[String] = None,
      version: Option[Long] = None)

  private val pages = Seq(
    Page("stat", MenuTab.Statistics, Some(RoundOrigin.Stat)),
    Page("rules", MenuTab.Rules, Some(RoundOrigin.Rules)),
    Page("files", MenuTab.Files, Some(RoundOrigin.Review), Some("in")),
    Page("dq", MenuTab.Files, Some(RoundOrigin.Review), Some("dq")),
    Page("lines", MenuTab.Files, Some(RoundOrigin.Review), Some(RoundReviewController.LinesTab), Some(42L)),
    // a tab and a version passed on another page are not its buttons' fields
    Page("jurors", MenuTab.Jurors, Some(RoundOrigin.Jurors), Some("dq"), Some(42L)),
    Page("preview", MenuTab.Files, None),
    Page("preview from File rules", MenuTab.Rules, None)
  )

  /** What the header's buttons read beside the phase: the contest, and the round's latest job. */
  private final case class Facts(name: String, contest: ContestJury, latest: Option[Job])

  private val factsCases = Seq(
    Facts("plain", contest, None),
    Facts("retired", contest.copy(retired = true), None),
    Facts("a failed change", contest, Some(failedChange)))

  /** The page each tab is, its address with the filter. */
  private def tabOrigin(tab: MenuTab): RoundOrigin = tab match {
    case MenuTab.Rules      => RoundOrigin.Rules
    case MenuTab.Files      => RoundOrigin.Review
    case MenuTab.Jurors     => RoundOrigin.Jurors
    case MenuTab.Statistics => RoundOrigin.Stat
  }

  private def render(h: RoundHeader): Document = Jsoup.parse(views.html.round.menu(h).body)

  private def formsOf(doc: Document, id: String): Seq[Element] =
    Option(doc.getElementById(id)).toSeq.flatMap(e =>
      if (e.tagName == "form") Seq(e) else e.select("form").asScala.toSeq)

  /** A button as the header has it: where offered one POST form to exactly `action` (of the forms whose action starts
    * with `kind`), with the CSRF field, the page as its origin, the filter, and on Matching files its tab (and on its
    * lines tab the version); where refused its reason in its place, no such form; where hidden nothing.
    */
  private def button(doc: Document, id: String, kind: String, action: Option[String], expected: Availability,
      page: Page, label: String): Option[String] = {
    val forms = doc.select(s"""#round-header form[action^="$kind"]""").asScala.toSeq
    val place = Option(doc.getElementById(id))
    expected match {
      case Availability.Offered =>
        val f = forms.headOption
        def values(
            name: String) = f.toSeq.flatMap(_.select(s"input[type=hidden][name=$name]").asScala.map(_.attr("value")))
        val tab = page.tab.filter(_ => page.origin.contains(RoundOrigin.Review))
        val version = page.version.filter(_ => tab.contains(RoundReviewController.LinesTab))
        Option.when(
          !(forms.size == 1 && formsOf(doc, id) == forms && f.exists(_.attr("method").equalsIgnoreCase("post")) &&
            action.isDefined && f.map(_.attr("action")) == action &&
            values("csrfToken").size == 1 && values("from") == page.origin.map(_.name).toSeq &&
            values("status") == Seq("active") && values("type") == Seq("rated") && values("tab") == tab.toSeq &&
            values("version") == version.map(_.toString).toSeq)
        )(s"$id offered: ${place.map(_.outerHtml.take(400))}")
      case Availability.Refused(key) =>
        Option.when(!(forms.isEmpty && place.exists(_.text.contains(messages(key, label)))))(
          s"$id refused ($key): ${place.map(_.outerHtml.take(400))}")
      case Availability.Hidden =>
        Option.when(forms.nonEmpty || place.isDefined)(s"$id hidden: ${place.map(_.outerHtml.take(400))}")
    }
  }

  /** One case of the matrix: the header, the problems of its rendering against the flow module's values. */
  private final case class Seen(phase: Phase, viewer: Viewer, facts: Facts, page: Page, header: Option[RoundHeader],
      problems: Seq[String])

  private def check(phase: Phase, viewer: Viewer, facts: Facts, page: Page): Seen = {
    val round = roundIn(phase)
    val reading = readingOf(phase, facts.latest)
    val forHeader = RoundActionFacts.forHeader(facts.contest, reading.latestJob)
    val header =
      RoundHeader.of(round, viewer, reading, Some(forHeader), page.here, page.origin, filter, page.tab, page.version)
    val menu = RoundMenuRule.of(phase, viewer)
    val label = RoundLabel.of(round)
    val problems: Seq[String] = (menu, header) match {
      case (None, None)          => Nil
      case (None, Some(_))       => Seq("a header for a viewer with no menu")
      case (Some(_), None)       => Seq("no header")
      case (Some(menu), Some(h)) =>
        val doc = render(h)
        val actions = RoundActions.of(phase, viewer, forHeader)
        def expected(id: String) = if (page.origin.isEmpty) Availability.Hidden else actions(id)
        val startStop =
          if (Phase.givenOut(phase) || Phase.held(phase)) expected("round-start-stop") else Availability.Hidden
        val shown = menu.filter(_._2 != TabState.Hidden)
        val setup = Phase.setup(phase)
        // the page's own tab: the tab of a page an origin names
        def own(tab: MenuTab) = page.origin.isDefined && tab == page.here
        val tabs: Seq[String] = shown.map { case (tab, state) =>
          val e = Option(doc.getElementById(s"round-header-tab-${tab.id}"))
          val li = e.map(_.parent)
          val why = li.toSeq.flatMap(_.select(".wlx-round-header-menu-why").asScala.map(_.text))
          val url = RoundOrigin.url(tabOrigin(tab), round, filter)
          val link = state == TabState.Open && !own(tab)
          val reason = state match {
            case TabState.NotYet(key) => Some(key)
            case TabState.Text(key)   => Some(key)
            case _                    => None
          }
          Seq(
            Option.when(e.isEmpty)(s"tab ${tab.id} missing"),
            Option.when(link && !e.exists(a => a.tagName == "a" && a.attr("href") == url))(
              s"tab ${tab.id} not a link to $url: ${e.map(_.outerHtml)}"),
            Option.when(!link && e.exists(x => x.tagName == "a" || x.hasAttr("href") || x.hasAttr("title")))(
              s"tab ${tab.id} not text: ${e.map(_.outerHtml)}"),
            Option.when(why != reason.map(k => s"(${messages(k)})").toSeq)(s"tab ${tab.id}'s reason $why, not $reason"),
            Option.when(link && !url.contains("status=active") || link && !url.contains("type=rated"))(
              s"tab ${tab.id} without the filter: $url")
          ).flatten
        }.flatten
        val ids = doc.select("[id]").asScala.map(_.id).toSeq
        val current = doc.select("#round-header-menu [aria-current]").asScala.toSeq
        val nums = doc.select("#round-header-menu li[data-step]").asScala.map(_.attr("data-step")).toSeq
        val done = doc.select("#round-header-menu li.wlx-setup-done").asScala.map(_.attr("data-step")).toSeq
        val state = Option(doc.getElementById("round-header-state"))
        val frozen = phase == Phase.FrozenForOther || phase == Phase.LeftFrozen
        val held = phase == Phase.HeldOpen || phase == Phase.HeldStopped
        val active = if (held) phase == Phase.HeldOpen else round.active
        Seq(
          Option.when(doc.select("section#round-header[aria-labelledby=round-header-name]").size != 1 ||
            doc.select("header").size != 0)(
            "not a section named by its h1"),
          Option.when(doc.select("h1").asScala.map(h => h.id -> h.text).toSeq != Seq(
            "round-header-name" -> messages("round.links.round", label)
          ))(s"h1 ${doc.select("h1")}"),
          Option.when(doc.select("#round-header-menu [id^=round-header-tab-]").asScala.map(_.id).toSeq !=
            shown.map(t => s"round-header-tab-${t._1.id}"))(
            s"tabs ${doc.select("#round-header-menu").outerHtml.take(300)}"),
          // the page's tab marked: text on its own page, a step while the round is set up (Statistics no step); a link
          // to the tab's page on
          // a page no origin names
          Option.when(current.map(_.id) != Seq(s"round-header-tab-${page.here.id}") || (
            if (own(page.here)) current.exists(c =>
              c.tagName == "a" || c.attr("aria-current") != (
                if (setup && page.here != MenuTab.Statistics) "step" else "page"))
            else current.exists(c => c.tagName != "a" || c.attr("aria-current") != "true")))(
            s"current ${current.map(_.outerHtml)}"),
          Option.when(doc.select(s"#round-header-menu > ${if (setup) "ol" else "ul"}").size != 1 ||
            doc.getElementById("round-header-menu").attr("aria-label") != messages(RoundHeader.MenuLabelKey))(
            "the menu's list"),
          // a step's number, a done step's mark but on the page's own step
          Option.when(doc.select("#round-header-menu li[data-step]").asScala.exists { li =>
            val num = li.select(".wlx-setup-num")
            if (li.hasClass("wlx-setup-done") && !li.hasClass("wlx-setup-current"))
              num.select("i.bi-check-lg").size != 1 || num.text.nonEmpty
            else num.text != li.attr("data-step")
          })("the steps' numbers"),
          // the steps while set up: File rules, Matching files and Jurors and voting numbered, the steps before the
          // round's done (its files checked: two)
          Option.when(nums != (if (setup) Seq("1", "2", "3") else Nil) ||
            done != (if (phase == Phase.Ready) Seq("1", "2") else if (setup) Seq("1") else Nil))(
            s"steps $nums, done $done"),
          Option.when(!h.state.exists(s => messages.isDefinedAt(s.key) && s.afterKey.forall(messages.isDefinedAt)) ||
            !state.exists(s => s.text.nonEmpty && !s.text.contains("{")))(
            s"state ${h.state}: ${state.map(_.text)}"),
          Option.when(Option(doc.getElementById("round-header-state-badge")).map(_.text) !=
            Option.when(frozen)(messages(if (round.active) "round.badge.active" else "round.badge.inactive")))(
            "the badge"),
          Option.when((doc.getElementById("round-header-state-after") != null) != held)("what happens next"),
          Option.when(ids.distinct.size != ids.size)(s"ids twice: ${ids.diff(ids.distinct)}"),
          button(doc, "round-header-start-stop", "/admin/setround", Some(routes.RoundController.setRound().url),
            startStop, page, label),
          // Start of a round not open (Stop of one open, or held to open again)
          Option.when(startStop == Availability.Offered && doc.select(
            s"#round-header-start-stop input[name=setActive][value=${!active}]").size != 1)(
            "Start or Stop's action"),
          button(doc, "round-header-release", s"/admin/rounds/$RoundId/",
            Some(
              routes.RoundJurorsController.releaseFreeze(RoundId).url),
            expected("round-release-freeze"), page,
            label),
          // the round's latest job, the one its facts found abandonable
          button(doc, "round-header-abandon", "/admin/jobs/",
            reading.latestJob.map(j => routes.RoundMembershipJobController.abandon(j.id).url),
            expected("round-job-abandon"), page, label),
          // the facts change nothing where the header does not read them (RoundHeader.factsNeeded)
          Option.when(!RoundHeader.factsNeeded(viewer, phase) &&
            RoundHeader.of(round, viewer, reading, None, page.here, page.origin, filter, page.tab, page.version) !=
            header)(
            "the facts read where they are not needed")
        ).flatten ++ tabs
    }
    Seen(phase, viewer, facts, page, header,
      problems.map(p => s"${phase.id}, ${viewer.id}, ${facts.name}, ${page.name}: $p"))
  }

  /** Whether the page of `here` opens for `viewer` in `phase`: its tab a link or not yet (its page's own "not yet"
    * content); not a tab hidden from the viewer or shown as text whose page refuses them (`RoundMenuParitySpec`). A
    * viewer with no menu (a juror) is tried everywhere: no header.
    */
  private def opens(phase: Phase, viewer: Viewer, here: MenuTab): Boolean =
    RoundMenuRule.of(phase, viewer).forall(_.exists {
      case (tab, TabState.Open | TabState.NotYet(_)) => tab == here
      case _                                         => false
    })

  private lazy val matrix: Seq[Seen] = for {
    phase <- Phase.all
    viewer <- Viewer.all
    facts <- factsCases
    page <- pages
    if opens(phase, viewer, page.here)
  } yield check(phase, viewer, facts, page)

  "the round's header" should {

    "show the menu's tabs, the state and the buttons as the flow module has them, for a round of every phase, each viewer, each page and the facts its buttons read" in {
      def where(p: Seen => Boolean)(button: RoundHeader => Availability, is: Availability => Boolean) =
        matrix.collect { case s @ Seen(phase, _, _, _, Some(h), _) if p(s) && is(button(h)) => phase }.toSet
      def as(viewer: Viewer, facts: String) = (s: Seen) =>
        s.viewer == viewer && s.facts.name == facts && s.page.origin.isDefined
      val offered = (a: Availability) => a == Availability.Offered
      val refused = (a: Availability) => a.isInstanceOf[Availability.Refused]
      val givenOutOrHeld = Phase.givenOut ++ Phase.held
      // not by seeing nothing: Start or Stop offered where the round is given out or held, refused in a retired contest
      // where it would start; root's release where it is left frozen; root's abandon of a failed change; no header for
      // a juror, none of a button for an organizer or on a page no origin names
      (matrix.flatMap(_.problems) must beEmpty) and
        // every page but Jurors and voting for an organizer, in every phase
        (matrix.count(_.viewer == Viewer.Admin) === Phase.all.size * factsCases.size * pages.size) and
        (matrix.collect { case Seen(_, Viewer.Organizer, _, p, _, _) => p.here }.toSet === Set[MenuTab](MenuTab.Rules,
          MenuTab.Files, MenuTab.Statistics)) and
        foreach(Seq(Viewer.Admin, Viewer.Root)) { v =>
          (where(as(v, "plain"))(_.startStop, offered) aka v.id must_== givenOutOrHeld) and
            (where(as(v, "retired"))(_.startStop, offered) must_== Set[Phase](Phase.Open, Phase.HeldOpen)) and
            (where(as(v, "retired"))(_.startStop, refused) must_== (givenOutOrHeld -- Set(Phase.Open, Phase.HeldOpen)))
        } and
        // a retired contest's reason speaks of no row of the Rounds page
        (messages("round.start.refused.retired", "3") must not(contain("row"))) and
        (matrix.collect {
          case Seen(phase, v, _, p, Some(h), _) if h.release == Availability.Offered =>
            (phase, v, p.origin.isDefined)
        }.toSet === Set[(Phase, Viewer, Boolean)]((Phase.LeftFrozen, Viewer.Root, true))) and
        (where(as(Viewer.Root, "a failed change"))(_.abandon, offered) === givenOutOrHeld) and
        (where(s => s.viewer != Viewer.Root || s.facts.name != "a failed change")(_.abandon, _ != Availability.Hidden)
          must beEmpty) and
        (matrix.collect { case Seen(_, Viewer.Juror, _, _, h, _) => h.isDefined }.toSet === Set(false)) and
        (matrix.collect {
          case Seen(_, v, _, p, Some(h), _) if v == Viewer.Organizer || p.origin.isEmpty =>
            Set(h.startStop, h.release, h.abandon)
        }.flatten.toSet === Set[Availability](Availability.Hidden)) and
        // and the tabs that are not links: Jurors and voting not yet in three phases for those who administer the round,
        // an organizer's step 3 the admins' in the four of the setup
        (matrix.collect {
          case Seen(phase, Viewer.Admin, _, _, Some(h), _)
              if h.tabs.exists(t => t.tab == MenuTab.Jurors && t.url.isEmpty) => phase
        }.toSet.size === 3) and
        (matrix.collect {
          case Seen(phase, Viewer.Organizer, _, _, Some(h), _)
              if h.tabs.exists(_.tab == MenuTab.Jurors) => phase
        }.toSet === Phase.setup)
    }

    "show the new-round form three numbered steps, the first current, no link but the help, no state and no form; a section named by its h1" in {
      val doc = render(RoundHeader.forNewRound(filter))
      (doc.select("h1").asScala.map(h => h.id -> h.text).toSeq === Seq(
        "round-header-name" -> messages("add.round"))) and
        (doc.select("section#round-header[aria-labelledby=round-header-name]").size === 1) and
        (doc.select("header").size === 0) and
        (doc.select("#round-header-menu > ol > li[data-tab]").size === 3) and
        (doc.select("#round-header-menu li").size === 3) and
        (doc.select("#round-header-menu .wlx-setup-num").asScala.map(_.text).toSeq === Seq("1", "2", "3")) and
        (doc.select("#round-header-menu [aria-current=step]").asScala.map(_.id).toSeq === Seq(
          "round-header-tab-rules")) and
        // no link that needs a round: the menu's help after the name and the setup's steps' after the steps, outside the
        // list (no state line to carry it)
        (doc.select("a:not(.help-link)").size === 0) and
        (doc.select("a.help-link").asScala.map(_.attr("data-help-topic")).toSeq === Seq("round-menu",
          "setup-steps")) and
        (doc.select("#round-header-menu > ol + .wlx-round-header-menu-help a.help-link").asScala.map(
          _.attr("data-help-topic")).toSeq === Seq("setup-steps")) and
        (doc.select("form").size === 0) and (doc.getElementById("round-header-state") must beNull)
    }

    "name a named round in the left-frozen state as its h1 does, in quotes, with Active or Inactive beside it" in {
      val named = roundIn(Phase.LeftFrozen, Some("Final"))
      val h = RoundHeader.of(named, Viewer.Root, readingOf(Phase.LeftFrozen, None),
        Some(RoundActionFacts.forHeader(contest, None)), MenuTab.Statistics, Some(RoundOrigin.Stat), filter).get
      val doc = render(h)
      (doc.getElementById("round-header-state").text === messages("round.freeze.left", RoundLabel.of(named)) + " · " +
        messages("round.badge.inactive")) and
        // the round as its h1 names it (views.RoundLabel: a named round by its name in quotes)
        (doc.getElementById("round-header-state").text must startWith(
          messages("round.links.round", RoundLabel.of(named)))) and
        (doc.select("h1").text === messages("round.links.round", RoundLabel.of(named))) and
        // its release names what it does, the state line which round and why
        (doc.select("#round-header-release button").attr("aria-describedby") === "round-header-state")
    }

    "name Start or Stop of a round a job holds as the Rounds page does, for when its job ends, with what the job does; its form's own ids" in {
      val held = roundIn(Phase.HeldOpen)
      val h = RoundHeader.of(held, Viewer.Admin, readingOf(Phase.HeldOpen, None),
        Some(RoundActionFacts.forHeader(contest, None)), MenuTab.Statistics, Some(RoundOrigin.Stat), filter).get
      val doc = render(h)
      (h.whenJobEnds must beTrue) and (h.active must beTrue) and
        (doc.select("#round-header-start-stop button").text === messages("round.stop.when.job.ends")) and
        (doc.select(
          "#round-header-start-stop button[aria-label], #round-header-start-stop button[title]").size === 0) and
        (doc.select("#round-header-status #round-header-state, #round-header-status #round-header-start-stop")
          .size === 2) and
        (doc.getElementById("round-header-state").text must contain(
          messages("round.held.paused", messages("round.held.add")))) and
        (doc.getElementById("round-header-state").text must contain(messages("round.held.after.open"))) and
        // apart from a juror's Pause/Resume form on the same page (snippets/startStop's prefix)
        (doc.select("#round-header-start-stop > form").asScala.map(_.id).toSeq === Seq(
          s"round-header-set-active-form-$RoundId")) and
        (Seq("current", "parent", "setActive").map(f => doc.getElementById(s"round-header-$f-$RoundId") != null) ===
          Seq(true, true, true)) and
        (doc.getElementById(s"set-active-form-$RoundId") must beNull)
    }

    "say a held round's job in general when it ended since the phase was read, and a re-apply cancelled, not failed" in {
      def stateOf(phase: Phase, reading: RoundPhases.Reading) =
        render(RoundHeader.of(roundIn(phase), Viewer.Admin, reading, Some(RoundActionFacts.forHeader(contest, None)),
          MenuTab.Statistics, Some(RoundOrigin.Stat), filter).get)
          .getElementById("round-header-state").text
      (stateOf(Phase.HeldStopped, RoundPhases.Reading(Phase.HeldStopped, None, None, None)) ===
        messages(RoundJobHold.StoppedKey, messages(RoundJobHold.OtherKey)) + " " +
        messages(RoundJobHold.AfterStaysStoppedKey)) and
        (stateOf(Phase.Unfinished,
          RoundPhases.Reading(Phase.Unfinished, None, Some(reapply(JobStatus.Cancelled)), None)) !==
          stateOf(Phase.Unfinished, readingOf(Phase.Unfinished, None)))
    }

    "give the page's title as its tab and the round, a page of a tab its own name and the round; a preview the tab its Back leads to" in {
      def header(r: Round, here: MenuTab) =
        RoundHeader.of(r, Viewer.Admin, readingOf(Phase.Open, None), Some(RoundActionFacts.forHeader(contest, None)),
          here, Some(RoundOrigin.Stat), filter).get
      val plain = header(roundIn(Phase.Open), MenuTab.Statistics)
      val named = header(roundIn(Phase.Open, Some("Final")), MenuTab.Rules)
      def titled(key: String, r: Round) = messages(RoundHeader.TitleKey, messages(key), RoundLabel.of(r))
      val statistics = titled(RoundHeader.labelKey(MenuTab.Statistics), plain.round.get)
      (plain.pageTitle === statistics) and
        (named.pageTitle === titled(RoundHeader.labelKey(MenuTab.Rules), named.round.get)) and
        (plain.title === PageTitle(RoundHeader.labelKey(MenuTab.Statistics), Some(statistics), plain.round, filter)) and
        (plain.titleOf("round.source.edit.link") === PageTitle("round.source.edit.link",
          Some(titled("round.source.edit.link", plain.round.get)), plain.round, filter)) and
        (RoundHeader.forNewRound(filter).title === PageTitle("add.round")) and
        (Seq(Some(RoundOrigin.Review), Some(RoundOrigin.Rules), None).map(RoundHeader.tabOf) ===
          Seq(MenuTab.Files, MenuTab.Rules, MenuTab.Files))
    }

    "give root's abandon a form to the failed job's route with a reason required and the help of the change it abandons" in {
      def abandon(j: Job) = {
        val h = RoundHeader.of(roundIn(Phase.Open), Viewer.Root, readingOf(Phase.Open, Some(j)),
          Some(RoundActionFacts.forHeader(contest, Some(j))), MenuTab.Statistics, Some(RoundOrigin.Stat), filter).get
        (h.abandonJob.map(_.id), formsOf(render(h), "round-header-abandon"))
      }
      val (changeJob, change) = abandon(failedChange)
      val (quorumJob, quorum) = abandon(failedQuorum)
      (changeJob must beSome(failedChange.id)) and (quorumJob must beSome(failedQuorum.id)) and
        (change.map(_.attr("action")) === Seq(s"/admin/jobs/${failedChange.id}/abandon")) and
        (quorum.map(_.attr("action")) === Seq(s"/admin/jobs/${failedQuorum.id}/abandon")) and
        (change.head.select("input[name=reason][required]").size === 1) and
        (change.head.select("#round-header-abandon-help").text === messages("round.membership.abandon.help")) and
        (quorum.head.select("#round-header-abandon-help").text === messages("round.quorum.abandon.help"))
    }
  }
}
