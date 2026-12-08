package controllers

import db.scalikejdbc._
import flow.{Availability, MenuTab, Phase, RoundActions, RoundMenuRule, TabState, Viewer}
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.Application
import play.api.i18n.{Lang, Messages, MessagesApi}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.distribution.{RoundFreezes, RoundMembershipHandler}
import services.jobs.{JobJdbc, JobStatus}
import services.series.{ContestSeries, SeriesAdmins}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The header of a round's pages and its menu (design D, step 3, task 2; docs/plans/2026-12-04-round-pages-d.md §1):
  *  - `RoundHeader.load` for a round of every phase and an admin, root, an organizer, a juror and an admin who judges
  *    the round: the tabs of `flow.RoundMenuRule`, a state whose text exists, the three buttons as `flow.RoundActions`
  *    answers; none for a juror;
  *  - the template `round/menu`: one `h1`, the current tab marked, a form with the CSRF field exactly for each offered
  *    button, the reason in the place of a refused one; the tabs' addresses with the Rounds page's filter; the steps
  *    while the round is set up; the new-round form's three steps;
  *  - the buttons' landing: Start and Stop, root's release of a round left frozen and root's abandon of a failed change
  *    land on the page named by the request's origin (`from`), done or refused, with the message they give today;
  *    without one, as before; refused as before to those who may not press them; the session's contest unchanged.
  */
class RoundHeaderSpec extends PlaySpecification with PlayTestDb with RoundPhaseFixtures {

  sequential

  private val filter = RoundsFilter.Default.withStatus(RoundsFilter.Status.Active).withKind(RoundsFilter.Kind.Rated)

  private def en(app: Application): Messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))

  private def render(app: Application, header: RoundHeader): Document =
    Jsoup.parse(views.html.round.menu(header)(en(app), FakeRequest(GET, "/").withCSRFToken).body)

  private def stored(r: Round): Round = roundDao.findById(r.getId).get

  /** The user as a round page's `Secured` builder passes them: the session's in `contestId`, with the derived role of
    * a series grant (each tab's page opts in to it, `derived = true`).
    */
  private def builderUser(u: User, contestId: Long): User = Secured.withDerivedRoles(sessionOf(u, contestId))

  /** Two members of `c`'s series without a row of `c`: one whose grant reaches `c` as its admin (from `c`'s year on),
    * one whose grant starts the year after, reaching it as its organizer (as `RoundMenuParitySpec` makes them).
    */
  private def seriesAccounts(c: PhaseContest): (User, User) = {
    val series = ContestSeries.createSeriesTx("Ukraine", Some("wlm"), Some("Ukraine"), None, c.root.getId).toOption.get
    require(ContestSeries.setSeries(c.id, Some(series), c.root.getId, None).isRight, "the contest in the series")
    def granted(account: String, fromYear: Int) = {
      val u = User.create(User(s"$account@example.com", s"$account@example.com", None, Set(User.ORG_COM_ROLES.head),
        Some("hash"), c.contest.id))
      require(SeriesAdmins.grant(c.root, series, u.getId, Some(fromYear), None).isRight, s"the grant from $fromYear")
      UserContestJdbc.delete(u.getId, c.id)
      u
    }
    (granted("series-admin", c.contest.year), granted("series-organizer", c.contest.year + 1))
  }

  /** Where the header has Start and Stop: the phases the design's menu has the button in (flow.models.DesignD). */
  private val StartStopPhases: Set[Phase] = Phase.givenOut ++ Phase.held

  /** The forms of the element `id` (a form itself, or forms in it). */
  private def formsOf(doc: Document, id: String): Seq[Element] =
    Option(doc.getElementById(id)).toSeq.flatMap(e => if (e.tagName == "form") Seq(e) else e.select("form").asScala.toSeq)

  /** What the page shows of a button: a form, posted with the CSRF field and the page as its origin, where it is
    * offered; the reason, no form, where it is refused; nothing where it is hidden. A problem, if not so.
    */
  private def shown(doc: Document, id: String, availability: Availability, origin: RoundOrigin, reason: String => String)
      : Option[String] = {
    val forms = formsOf(doc, id)
    val element = Option(doc.getElementById(id))
    availability match {
      case Availability.Offered =>
        Option.when(!(forms.size == 1 && forms.head.attr("method").equalsIgnoreCase("post") &&
          forms.head.select("input[name=csrfToken]").size == 1 &&
          forms.head.select(s"input[type=hidden][name=from][value=${origin.name}]").size == 1))(
          s"$id offered: ${element.map(_.outerHtml.take(300))}")
      case Availability.Refused(key) =>
        Option.when(!(forms.isEmpty && element.exists(_.text.contains(reason(key)))))(
          s"$id refused ($key): ${element.map(_.outerHtml.take(300))}")
      case Availability.Hidden =>
        element.map(e => s"$id hidden: ${e.outerHtml.take(300)}")
    }
  }

  "the header" should {

    "have the menu's tabs, a state with its text and the buttons as flow.RoundActions has them (Start and Stop only where the design's menu has them), for a round of every phase and each kind of account; rendered so" in {
      testDbApp { app =>
        val c = phaseContest()
        val messages = en(app)
        val (seriesAdmin, seriesOrganizer) = seriesAccounts(c)
        val accounts = Seq(c.admin, c.root, c.organizer, c.jurors.head, c.adminJuror, seriesAdmin, seriesOrganizer)
        val seen = for {
          phase   <- Phase.all
          round    = roundIn(c, phase)
          account <- accounts
        } yield {
          val user   = builderUser(account, c.id)
          val r      = stored(round)
          val viewer = RoundViewers.of(user, r)
          val header = RoundHeader.load(r, user, MenuTab.Files, Some(RoundOrigin.Review), filter)
          val label  = views.RoundLabel.of(r)(messages)
          val problems: Seq[String] = (viewer.flatMap(RoundMenuRule.of(phase, _)), header) match {
            case (None, None)    => Nil
            case (None, Some(_)) => Seq("a header for a viewer with no menu")
            case (Some(_), None) => Seq("no header")
            case (Some(menu), Some(h)) =>
              val actions = RoundActions.of(phase, viewer.get, RoundActionFacts.read(user, r))
              val tabs = h.tabs.map(t => t.tab -> t.url.fold[TabState](TabState.NotYet(t.notYetKey.getOrElse("")))(_ => TabState.Open))
              val doc = render(app, h)
              val current = doc.select("#round-header-menu [aria-current]").asScala.toSeq
              Seq(
                Option.when(RoundPhases.read(r) != phase)(s"phase ${RoundPhases.read(r).id}"),
                // a tab shown as text, not open yet or not this viewer's (question B8), is text with its reason alike
                Option.when(tabs != menu.filter(_._2 != TabState.Hidden).map {
                  case (t, TabState.Text(key)) => t -> TabState.NotYet(key)
                  case other                   => other
                })(s"tabs $tabs"),
                Option.when(!h.state.exists(s => messages.isDefinedAt(s.key) && s.afterKey.forall(messages.isDefinedAt)))(
                  s"state ${h.state}"),
                // before the round is given out, the refusals are the Rounds page's texts ("its row"): the state line
                // says why there is no Start
                Option.when(h.startStop != (if (StartStopPhases(phase)) actions("round-start-stop") else Availability.Hidden))(
                  s"start/stop ${h.startStop}"),
                Option.when(h.release != actions("round-release-freeze"))(s"release ${h.release}"),
                Option.when(h.abandon != actions("round-job-abandon"))(s"abandon ${h.abandon}"),
                Option.when(doc.select("h1").size != 1 || doc.select("h1").text != messages("round.links.round", label))(
                  s"h1 ${doc.select("h1")}"),
                // the current tab is text, not a link to the page's own address (following it would drop the page's
                // `from`, with no question asked)
                Option.when(current.map(_.id) != Seq("round-header-tab-files") || current.head.tagName == "a" ||
                    current.head.hasAttr("href") ||
                    current.head.attr("aria-current") != (if (Phase.setup(phase)) "step" else "page"))(s"current $current"),
                Option.when(doc.getElementById("round-header-state") == null)("no state line"),
                Option.when(doc.select("#round-header-menu a").size != h.tabs.count(t => t.url.isDefined && !t.own))("the tabs' links"),
                shown(doc, "round-header-start-stop", h.startStop, RoundOrigin.Review, messages(_, label)),
                shown(doc, "round-header-release", h.release, RoundOrigin.Review, messages(_, label)),
                shown(doc, "round-header-abandon", h.abandon, RoundOrigin.Review, messages(_, label))
              ).flatten
          }
          (phase, account, viewer, header, problems.map(p => s"${phase.id}, ${account.email}: $p"))
        }
        def headers(account: User) = seen.collect { case (_, `account`, _, h, _) => h }
        def phasesWhere(account: User)(p: RoundHeader => Boolean) = seen.collect { case (phase, `account`, _, Some(h), _) if p(h) => phase }.toSet
        // what an account's header shows in each phase, its links apart
        def shows(account: User) = headers(account).map(_.map(h => (h.tabs.map(t => (t.tab, t.url.isDefined, t.notYetKey)),
          h.state, h.startStop, h.release, h.abandon)))
        // not by seeing nothing: Start/Stop offered in the given-out phases, nothing in its place before (none refused:
        // no retired contest here); root's release where left frozen; a header for every phase but none for the juror,
        // who is a juror of the round once it has jurors; the series admin's as an admin's, the series organizer's as
        // an organizer's
        (seen.flatMap(_._5) must beEmpty) and
          (phasesWhere(c.admin)(_.startStop == Availability.Offered) must_== StartStopPhases) and
          (phasesWhere(c.admin)(_.startStop == Availability.Hidden) must_== (Phase.setup ++ Phase.creating)) and
          (seen.collect { case (phase, _, _, Some(h), _) if h.startStop.isInstanceOf[Availability.Refused] => phase } must beEmpty) and
          (seen.collect { case (phase, a, _, Some(h), _) if h.release == Availability.Offered => phase -> a.email } must_==
            Seq(Phase.LeftFrozen -> c.root.email)) and
          (headers(c.jurors.head).flatten must beEmpty) and
          (seen.collect { case (phase, a, Some(Viewer.Juror), _, _) if a == c.jurors.head => phase }.toSet must_==
            (StartStopPhases + Phase.Distributing)) and
          (headers(c.organizer).flatten.size must_== Phase.all.size) and
          (headers(c.adminJuror).flatten.map(_.tabs.map(_.tab)) must contain(be_==(MenuTab.all)).forall) and
          (shows(seriesAdmin) must_== shows(c.admin)) and (shows(seriesOrganizer) must_== shows(c.organizer)) and
          (seen.collect { case (_, a, v, _, _) if a == seriesAdmin => v }.toSet must_== Set(Some(Viewer.Admin))) and
          (seen.collect { case (_, a, v, _, _) if a == seriesOrganizer => v }.toSet must_== Set(Some(Viewer.Organizer)))
      }
    }

    "answer its three buttons as flow.RoundActions does with the full facts also where the facts it reads matter: a retired contest, and rounds with a failed change root may abandon, for every phase and each kind of account [fix round 1]" in {
      testDbApp { app =>
        val c = phaseContest()
        val (seriesAdmin, seriesOrganizer) = seriesAccounts(c)
        val accounts = Seq(c.admin, c.root, c.organizer, c.jurors.head, c.adminJuror, seriesAdmin, seriesOrganizer)
        val rounds = Phase.all.map(phase => phase -> roundIn(c, phase))
        // the header's answers against the full facts' (RoundActionFacts.read), one button at a time, the phase as read
        def compare(label: String) = for {
          (phase, round) <- rounds
          account        <- accounts
          user            = builderUser(account, c.id)
          r               = stored(round)
          viewer         <- RoundViewers.of(user, r).toSeq
          h              <- RoundHeader.load(r, user, MenuTab.Files, Some(RoundOrigin.Review), filter).toSeq
        } yield {
          val read    = RoundPhases.read(r)
          val actions = RoundActions.of(read, viewer, RoundActionFacts.read(user, r))
          val problems = Seq(
            Option.when(h.startStop != (if (StartStopPhases(read)) actions("round-start-stop") else Availability.Hidden))(s"start/stop ${h.startStop}"),
            Option.when(h.release != actions("round-release-freeze"))(s"release ${h.release}"),
            Option.when(h.abandon != actions("round-job-abandon"))(s"abandon ${h.abandon}")
          ).flatten.map(p => s"$label, ${phase.id}, ${account.email}: $p")
          (h, problems)
        }
        DB.autoCommit(implicit s => sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ${c.id}".update())
        val retired = compare("retired")
        DB.autoCommit(implicit s => sql"UPDATE contest_jury SET retired_at = NULL WHERE id = ${c.id}".update())
        // a change that failed after saving, on each round given out or held (where root may abandon one)
        rounds.filter { case (phase, _) => StartStopPhases(phase) }.foreach { case (_, r) => failedChange(c, stored(r)) }
        val failed = compare("failed change")
        // not by comparing nothing: the retired contest's Start refused somewhere, root offered an abandon somewhere
        (retired.flatMap(_._2) must beEmpty) and (failed.flatMap(_._2) must beEmpty) and
          (retired.exists(_._1.startStop == Availability.Refused("round.start.refused.retired")) must beTrue) and
          (failed.exists(_._1.abandon == Availability.Offered) must beTrue)
      }
    }

    "lead each tab to its page with the Rounds page's whole filter (Matching files with its Status too, design D step 4), File rules to the round form for an admin, carrying the page it is on, and to Round info for an organizer" in {
      testDbApp { app =>
        val c  = phaseContest()
        val r  = stored(roundIn(c, Phase.Open))
        val id = r.getId
        def urls(account: User) =
          RoundHeader.load(r, sessionOf(account, c.id), MenuTab.Statistics, Some(RoundOrigin.Stat), filter).toSeq.flatMap(_.tabs).map(t => t.tab.id -> t.url).toMap
        // the header on its tab's own page: the page the tab is for that account (File rules: the form, or an
        // organizer's Round info)
        def own(account: User, here: MenuTab) =
          RoundHeader.load(r, sessionOf(account, c.id), here, Some(RoundHeader.originOf(here, account != c.organizer)), filter)
        def origin(account: User, here: MenuTab) = own(account, here).flatMap(_.origin)
        val q = "status=active&type=rated"
        def rules(account: User, here: MenuTab) = own(account, here).toSeq.flatMap(_.tabs)
          .find(_.tab == MenuTab.Rules).flatMap(_.url)
        val form = s"/admin/rounds/edit?id=$id&contestId=${c.id}"
        (urls(c.admin) === Map(
          // the form's Save and Cancel come back to the page the tab is on, as the links it replaced did
          "rules"  -> Some(s"$form&from=stat&$q"),
          "files"  -> Some(s"/admin/rounds/$id/files?$q"),
          "jurors" -> Some(s"/admin/rounds/$id/jurors?$q"),
          "stat"   -> Some(s"/roundstat/$id?$q"))) and
          (urls(c.root) === urls(c.admin)) and
          (urls(c.organizer) === Map(
            "rules" -> Some(s"/admin/rounds/$id/info?$q"),
            "files" -> Some(s"/admin/rounds/$id/files?$q"),
            "stat"  -> Some(s"/roundstat/$id?$q"))) and
          (MenuTab.all.map(origin(c.admin, _)) === Seq(RoundOrigin.Form, RoundOrigin.Review, RoundOrigin.Jurors, RoundOrigin.Stat).map(Some(_))) and
          (origin(c.organizer, MenuTab.Rules) must beSome[RoundOrigin](RoundOrigin.Info)) and
          // on its own page the current tab is the page itself (text, never a link to it)
          (MenuTab.all.map(t => own(c.admin, t).toSeq.flatMap(_.tabs).filter(_.current).map(x => (x.tab, x.own))) ===
            MenuTab.all.map(t => Seq(t -> true))) and
          // from each page its own name; on the form, itself, the tab names no origin (a page is never its own way back)
          (Seq(MenuTab.Files, MenuTab.Jurors, MenuTab.Statistics).map(rules(c.admin, _)) ===
            Seq("review", "jurors", "stat").map(from => Some(s"$form&from=$from&$q"))) and
          (rules(c.admin, MenuTab.Rules) must beSome(s"$form&$q")) and
          // an organizer's Round info, as the link it replaced: the filter, no origin (Round info takes none)
          (Seq(MenuTab.Files, MenuTab.Statistics).map(rules(c.organizer, _)) === Seq.fill(2)(Some(s"/admin/rounds/$id/info?$q"))) and
          (RoundHeader.load(r, sessionOf(c.jurors.head, c.id), MenuTab.Statistics, Some(RoundOrigin.Stat), filter) must beNone)
      }
    }

    "on a page of a tab that is not the tab's own, make the tab a link to the tab's page, marked; give a page no origin names no button and read no fact for it; keep the buttons, landing there, on Round info [design D, step 3, part 2]" in {
      testDbApp { app =>
        val c        = phaseContest()
        val messages = en(app)
        val open     = stored(roundIn(c, Phase.Open))
        val ready    = stored(roundIn(c, Phase.Ready))
        val id       = open.getId
        val q        = "status=active&type=rated"
        val form     = s"/admin/rounds/edit?id=$id&contestId=${c.id}"
        def at(r: Round, account: User, here: MenuTab, origin: Option[RoundOrigin]) =
          RoundHeader.load(r, builderUser(account, c.id), here, origin, filter).get
        def marked(doc: Document) = doc.select("#round-header-menu [aria-current]").asScala.toSeq
          .map(e => (e.id, e.tagName, e.attr("aria-current"), e.attr("href")))
        // Round info: an admin's File rules is the form (from=info), a link, marked; an organizer's is Round info itself
        val infoAdmin     = at(open, c.admin, MenuTab.Rules, Some(RoundOrigin.Info))
        val infoOrganizer = at(open, c.organizer, MenuTab.Rules, Some(RoundOrigin.Info))
        // a page no origin names, of Matching files (a preview opened from it, its origin not passed here)
        val unnamed       = at(open, c.admin, MenuTab.Files, None)
        val unnamedReady  = at(ready, c.admin, MenuTab.Files, None)
        val unnamedRoot   = at(open, c.root, MenuTab.Files, None)
        val user          = builderUser(c.admin, c.id)
        def statements(run: => Any): Set[String] = {
          val seen     = scala.collection.mutable.ListBuffer.empty[String]
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener = (sql, params, ms) => { seen.synchronized(seen += (sql + " " + params.mkString("[", ", ", "]"))); previous(sql, params, ms) }
          try run
          finally GlobalSettings.queryCompletionListener = previous
          seen.synchronized(seen.toSet)
        }
        val base  = statements { RoundViewers.of(user, open); RoundPhases.reading(open) }
        val load  = statements(RoundHeader.load(open, user, MenuTab.Files, None, filter))
        val label = views.RoundLabel.of(open)(messages)
        (marked(render(app, infoAdmin)) === Seq(("round-header-tab-rules", "a", "true", s"$form&from=info&$q"))) and
          (marked(render(app, infoOrganizer)) === Seq(("round-header-tab-rules", "span", "page", ""))) and
          // Round info's buttons as on the tabs' pages, posting Round info as their origin
          (infoAdmin.startStop === Availability.Offered) and (infoAdmin.origin must beSome[RoundOrigin](RoundOrigin.Info)) and
          (shown(render(app, infoAdmin), "round-header-start-stop", infoAdmin.startStop, RoundOrigin.Info, messages(_, label)) must beNone) and
          // no origin: Matching files a link to the review page, marked; File rules the form, with no way back passed
          // (since a list's lines are a tab of Matching files, design D step 4 task 8, no page passes its tab's page)
          (marked(render(app, unnamed)) === Seq(("round-header-tab-files", "a", "true", s"/admin/rounds/$id/files?$q"))) and
          (unnamed.tabs.find(_.tab == MenuTab.Rules).flatMap(_.url) must beSome(s"$form&$q")) and
          // set up: the step's tab marked the same way, as a link
          (marked(render(app, unnamedReady)) === Seq(("round-header-tab-files", "a", "true", s"/admin/rounds/${ready.getId}/files?$q"))) and
          // no button and no form, the state kept; and no fact read for it
          (Seq(unnamed, unnamedRoot).flatMap(h => Seq(h.startStop, h.release, h.abandon)).toSet === Set[Availability](Availability.Hidden)) and
          (render(app, unnamed).select("#round-header form, #round-header-start-stop").size === 0) and
          (render(app, unnamed).getElementById("round-header-state") must not(beNull)) and
          ((load -- base) must beEmpty) and
          // the title of such a page: its own name and the round
          (infoAdmin.titleOf("round.info")(messages) === views.PageTitle("round.info", Some(s"Round info: round $label"))) and
          // a preview's tab: the one its Back leads to, the page that opened it; Matching files without one, as its Back
          (Seq(Some(RoundOrigin.Review), Some(RoundOrigin.Form), Some(RoundOrigin.Info), None).map(RoundHeader.tabOf) ===
            Seq(MenuTab.Files, MenuTab.Rules, MenuTab.Rules, MenuTab.Files))
      }
    }

    "lead File rules from a page no origin names to the round form with a way back: the source edit's and a preview's own origin, none without one, never the form itself [fix round 1, item 4]" in {
      testDbApp { app =>
        val c    = phaseContest()
        val open = stored(roundIn(c, Phase.Open))
        val id   = open.getId
        val q    = "status=active&type=rated"
        val form = s"/admin/rounds/edit?id=$id&contestId=${c.id}"
        def rules(here: MenuTab, passes: Option[RoundOrigin], account: User = c.admin) =
          RoundHeader.load(open, builderUser(account, c.id), here, None, filter, passes).toSeq.flatMap(_.tabs)
            .find(_.tab == MenuTab.Rules).flatMap(_.url)
        (rules(MenuTab.Rules, Some(RoundOrigin.Info)) must beSome(s"$form&from=info&$q")) and
          (rules(MenuTab.Files, Some(RoundOrigin.Review)) must beSome(s"$form&from=review&$q")) and
          (rules(MenuTab.Rules, None) must beSome(s"$form&$q")) and
          (rules(MenuTab.Files, None) must beSome(s"$form&$q")) and
          (rules(MenuTab.Rules, Some(RoundOrigin.Form)) must beSome(s"$form&$q")) and
          // an organizer's File rules: Round info with the filter, as everywhere
          (rules(MenuTab.Files, None, c.organizer) must beSome(s"/admin/rounds/$id/info?$q"))
      }
    }

    "number the first three tabs while the round is set up, the steps behind it done, and make Jurors and voting text with its reason until the files are checked" in {
      testDbApp { app =>
        val c        = phaseContest()
        val messages = en(app)
        val matching = stored(roundIn(c, Phase.Matching))
        val ready    = stored(roundIn(c, Phase.Ready))
        def header(r: Round, here: MenuTab = MenuTab.Rules) =
          RoundHeader.load(r, sessionOf(c.admin, c.id), here, Some(RoundHeader.originOf(here, administers = true)), filter).get
        def steps(h: RoundHeader) = h.tabs.map(t => (t.tab.id, t.step, t.done, t.url.isDefined, t.notYetKey))
        val doc = render(app, header(matching))
        val jurors = doc.getElementById("round-header-tab-jurors")
        val open = render(app, header(stored(roundIn(c, Phase.Open)), MenuTab.Statistics))
        (steps(header(matching)) === Seq(("rules", Some(1), true, true, None), ("files", Some(2), false, true, None),
          ("jurors", Some(3), false, false, Some(RoundMenuRule.JurorsNotYetKey)), ("stat", None, false, true, None))) and
          (steps(header(ready)) === Seq(("rules", Some(1), true, true, None), ("files", Some(2), true, true, None),
            ("jurors", Some(3), false, true, None), ("stat", None, false, true, None))) and
          (header(matching).state.map(_.key) must beSome("round.setup.state.2")) and
          (header(ready).state.map(_.key) must beSome("round.setup.state.3")) and
          // the reason read once, by a screen reader (no title to read it twice); the steps' numbers
          (jurors.tagName must_!= "a") and (jurors.hasAttr("title") must beFalse) and
          (doc.select("#round-header-menu .wlx-round-header-menu-why").text must contain(messages(RoundMenuRule.JurorsNotYetKey))) and
          (doc.select("#round-header-menu .wlx-setup-num").asScala.map(_.text).toSeq === Seq("1", "2", "3")) and
          (doc.select("#round-header-menu [aria-current=step]").asScala.map(_.id).toSeq === Seq("round-header-tab-rules")) and
          (doc.getElementById("round-header-menu").attr("aria-label") === messages("round.menu.label")) and
          // given out: no numbers, the current tab a page
          (open.select("#round-header-menu .wlx-setup-num").size === 0) and
          (open.select("#round-header-menu [aria-current=page]").asScala.map(e => e.id -> e.tagName).toSeq ===
            Seq("round-header-tab-stat" -> "span")) and
          // as text, every tab current on its page: the others are links
          (open.select("#round-header-menu a").asScala.map(_.id).toSeq ===
            Seq("round-header-tab-rules", "round-header-tab-files", "round-header-tab-jurors"))
      }
    }

    "show the new-round form three numbered steps, the first current, no link, no state and no form" in {
      testDbApp { app =>
        val doc = render(app, RoundHeader.forNewRound(filter))
        (doc.select("h1").asScala.map(_.text).toSeq === Seq("Add round")) and
          (doc.select("#round-header-menu li[data-tab]").size === 3) and
          (doc.select("#round-header-menu .wlx-setup-num").asScala.map(_.text).toSeq === Seq("1", "2", "3")) and
          (doc.select("#round-header-menu [aria-current=step]").asScala.map(_.id).toSeq === Seq("round-header-tab-rules")) and
          // no link that needs a round: the links are the menu's help after the name and the setup's steps' after the
          // steps (no state line to carry it), to the guide
          (doc.select("a:not(.help-link)").size === 0) and
          (doc.select("a.help-link").asScala.map(_.attr("data-help-topic")).toSeq === Seq("round-menu", "setup-steps")) and
          // right after the steps' list, inside the nav, not a fourth item of the list
          (doc.select("#round-header-menu > ol + .wlx-round-header-menu-help a.help-link").asScala.map(_.attr("data-help-topic")).toSeq === Seq("setup-steps")) and
          (doc.select("#round-header-menu li").size === 3) and
          (doc.select("form").size === 0) and
          (doc.getElementById("round-header-state") must beNull)
      }
    }

    "be a section labelled by its h1, not a header element (outside sectioning content that is the page's banner), on a round's page and the new-round form" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = stored(roundIn(c, Phase.Open))
        val headers = Seq(RoundHeader.load(r, builderUser(c.admin, c.id), MenuTab.Statistics, Some(RoundOrigin.Stat), filter).get, RoundHeader.forNewRound(filter))
        forall(headers.map(render(app, _))) { doc =>
          val top = doc.getElementById("round-header")
          (top.tagName === "section") and (top.attr("aria-labelledby") === "round-header-name") and
            (doc.select("h1").asScala.map(_.id).toSeq === Seq("round-header-name")) and
            (doc.select("header").size === 0)
        }
      }
    }

    "list the tabs in an ordered list while they are numbered steps, else in a plain one" in {
      testDbApp { app =>
        val c     = phaseContest()
        val open  = render(app, RoundHeader.load(stored(roundIn(c, Phase.Open)), sessionOf(c.admin, c.id), MenuTab.Statistics, Some(RoundOrigin.Stat), filter).get)
        val ready = render(app, RoundHeader.load(stored(roundIn(c, Phase.Ready)), sessionOf(c.admin, c.id), MenuTab.Statistics, Some(RoundOrigin.Stat), filter).get)
        val added = render(app, RoundHeader.forNewRound(filter))
        Seq(open, ready, added).map(d => d.select("#round-header-menu > ol, #round-header-menu > ul").asScala.map(_.tagName).toSeq) ===
          Seq(Seq("ul"), Seq("ol"), Seq("ol"))
      }
    }

    "name the round in the left-frozen state as its h1 does (its name in quotes), not by its number" in {
      testDbApp { app =>
        val c        = phaseContest()
        val messages = en(app)
        val frozen   = stored(roundIn(c, Phase.LeftFrozen))
        Round.updateRound(frozen.getId, frozen.copy(name = Some("Final")))
        val named    = stored(frozen)
        val doc      = render(app, RoundHeader.load(named, sessionOf(c.root, c.id), MenuTab.Statistics, Some(RoundOrigin.Stat), filter).get)
        (doc.getElementById("round-header-state").text === messages("round.freeze.left", views.RoundLabel.of(named)(messages))) and
          (doc.getElementById("round-header-state").text must startWith("Round “Final”"))
      }
    }

    "show root the release of a round left frozen and the abandon of a failed change, each a form to its route; neither to an admin" in {
      testDbApp { app =>
        val c      = phaseContest()
        val frozen = stored(roundIn(c, Phase.LeftFrozen))
        val open   = stored(roundIn(c, Phase.Open))
        val job    = failedChange(c, open)
        def header(r: Round, u: User) = RoundHeader.load(r, sessionOf(u, c.id), MenuTab.Statistics, Some(RoundOrigin.Stat), filter).get
        def doc(r: Round, u: User) = render(app, header(r, u))
        val release = formsOf(doc(frozen, c.root), "round-header-release")
        val abandon = formsOf(doc(open, c.root), "round-header-abandon")
        (release.map(_.attr("action")) === Seq(s"/admin/rounds/${frozen.getId}/release-freeze")) and
          // its name says what, the state line which round and why ("Round N is held inactive with no job holding it.")
          (release.head.select("button").attr("aria-describedby") === "round-header-state") and
          // the job from the one read of the round's latest job, the button as flow.RoundActions answers
          (header(open, c.root).abandon === Availability.Offered) and (header(open, c.root).abandonJob.map(_.id) must beSome(job)) and
          (abandon.map(_.attr("action")) === Seq(s"/admin/jobs/$job/abandon")) and
          (abandon.head.select("input[name=reason][required]").size === 1) and
          (abandon.head.select("input[type=hidden][name=from][value=stat]").size === 1) and
          (abandon.head.select("input[type=hidden][name=status][value=active]").size === 1) and
          (formsOf(doc(frozen, c.admin), "round-header-release") must beEmpty) and
          (formsOf(doc(open, c.admin), "round-header-abandon") must beEmpty)
      }
    }

    "name Start or Stop of a round a job holds as the Rounds page does: for when its job ends, with what the job does" in {
      testDbApp { app =>
        val c        = phaseContest()
        val messages = en(app)
        val held     = stored(roundIn(c, Phase.HeldOpen))
        val h        = RoundHeader.load(held, sessionOf(c.admin, c.id), MenuTab.Statistics, Some(RoundOrigin.Stat), filter).get
        val doc      = render(app, h)
        val label    = views.RoundLabel.of(held)(messages)
        (h.whenJobEnds must beTrue) and (h.active must beTrue) and
          // the button says its action in words (the header names the round), beside the state line
          (doc.select("#round-header-start-stop button").text === messages("round.stop.when.job.ends")) and
          (doc.select("#round-header-start-stop button[aria-label], #round-header-start-stop button[title]").size === 0) and
          (doc.select("#round-header-status #round-header-state, #round-header-status #round-header-start-stop").size === 2) and
          (label must not(beEmpty)) and
          (doc.getElementById("round-header-state").text must contain(messages("round.held.paused", messages("round.held.add")))) and
          (doc.getElementById("round-header-state").text must contain(messages("round.held.after.open"))) and
          // its form's own ids, apart from a juror's Pause/Resume form on the same page (snippets/startStop's prefix);
          // round-header-start-stop is the button's place: the form's wrapper where it is offered
          (doc.select("#round-header-start-stop > form").asScala.map(_.id).toSeq === Seq(s"round-header-set-active-form-${held.getId}")) and
          (Seq("current", "parent", "setActive").map(f => doc.getElementById(s"round-header-$f-${held.getId}") != null) ===
            Seq(true, true, true)) and
          (doc.getElementById(s"set-active-form-${held.getId}") must beNull)
      }
    }

    "show a refused Start or Stop's reason in its place where the button can be shown: a retired contest's, which speaks of no row; a POST of it lands on its page with that reason" in {
      testDbApp { app =>
        val c        = phaseContest()
        val messages = en(app)
        val r        = stored(roundIn(c, Phase.Stopped))
        DB.autoCommit(implicit s => sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ${c.id}".update())
        val h        = RoundHeader.load(r, sessionOf(c.root, c.id), MenuTab.Statistics, Some(RoundOrigin.Stat), filter).get
        val reason   = Option(render(app, h).getElementById("round-header-start-stop")).map(_.text)
        val label    = views.RoundLabel.of(r)(messages)
        // a start refused under the round's lock (Round.setActiveOutcome): back on the page, with the reason
        val result   = post(app, Some(c.root), "/admin/setround", startStop(r, active = true, Some("stat")))
        (h.startStop === Availability.Refused("round.start.refused.retired")) and
          (reason must beSome(messages("round.start.refused.retired", label))) and (reason.get must not(contain("row"))) and
          (redirectLocation(result) must beSome(page("stat", r))) and
          (flash(result).get("error") must beSome(messages("round.start.refused.retired", label))) and (stored(r).active must beFalse)
      }
    }

    "read the round, its jobs and its hold once: no statement run twice with the same values, for an open round and a held one" in {
      testDbApp { app =>
        val c    = phaseContest()
        val open = stored(roundIn(c, Phase.Open))
        val held = stored(roundIn(c, Phase.HeldOpen))
        val user = builderUser(c.admin, c.id)
        def statements(r: Round): Seq[String] = {
          val seen     = scala.collection.mutable.ListBuffer.empty[String]
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener = (sql, params, ms) => { seen.synchronized(seen += (sql + " " + params.mkString("[", ", ", "]"))); previous(sql, params, ms) }
          try RoundHeader.load(r, user, MenuTab.Statistics, Some(RoundOrigin.Stat), filter) must beSome
          finally GlobalSettings.queryCompletionListener = previous
          seen.synchronized(seen.toList)
        }
        val (o, h) = (statements(open), statements(held))
        def repeated(all: Seq[String]) = all.groupBy(identity).collect { case (sql, n) if n.size > 1 => s"${n.size}x $sql" }
        // the counts, for the report
        println(s"RoundHeader.load statements: open round ${o.size}, held round ${h.size}")
        // the listener fired: an empty list would have no statement run twice either (the narrowed facts,
        // RoundActionFacts.forHeader: 6 for the open round, 7 for the held one since round_conflicts joined the pausing kinds)
        (o.size must beGreaterThan(2)) and (h.size must beGreaterThan(2)) and
          (repeated(o) must beEmpty) and (repeated(h) must beEmpty)
      }
    }

    "read no fact where it shows no button: an organizer's on an open round, an admin's on a round being set up (only the viewer and the phase's reading)" in {
      testDbApp { app =>
        val c     = phaseContest()
        val open  = stored(roundIn(c, Phase.Open))
        val ready = stored(roundIn(c, Phase.Ready))
        def statements(run: => Any): Set[String] = {
          val seen     = scala.collection.mutable.ListBuffer.empty[String]
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener = (sql, params, ms) => { seen.synchronized(seen += (sql + " " + params.mkString("[", ", ", "]"))); previous(sql, params, ms) }
          try run
          finally GlobalSettings.queryCompletionListener = previous
          seen.synchronized(seen.toSet)
        }
        def check(account: User, r: Round, viewer: Viewer) = {
          val user  = builderUser(account, c.id)
          // the viewer and the phase's reading first, then the facts, then load: a statement load runs is one of the first
          val base  = statements { RoundViewers.of(user, r); RoundPhases.reading(r) }
          val facts = statements { val rd = RoundPhases.reading(r); RoundActionFacts.read(user, r, rd.latestJob, rd.latestDistribution)(AutoSession) }
          val load  = statements(RoundHeader.load(r, user, MenuTab.Statistics, Some(RoundOrigin.Stat), filter))
          // not by counting nothing: the facts' read has statements of its own, which load runs none of
          (RoundViewers.of(user, r) must beSome(viewer)) and (RoundHeader.factsNeeded(viewer, RoundPhases.read(r)) must beFalse) and
            (base.size must beGreaterThan(3)) and ((facts -- base).size must beGreaterThan(5)) and
            ((load -- base) must beEmpty) and (load.intersect(facts -- base) must beEmpty)
        }
        check(c.organizer, open, Viewer.Organizer) and check(c.admin, ready, Viewer.Admin) and
          // and where it shows one, it reads them (the buttons as before)
          (RoundHeader.factsNeeded(Viewer.Admin, Phase.Open) must beTrue) and
          (RoundHeader.load(open, builderUser(c.admin, c.id), MenuTab.Statistics, Some(RoundOrigin.Stat), filter).map(_.startStop) must beSome(Availability.Offered: Availability))
      }
    }

    "read, where it shows a button, only what its three buttons look at: the contest's retired flag (the latest job's abandon read with the phase), none of the other facts" in {
      testDbApp { app =>
        val c    = phaseContest()
        val open = stored(roundIn(c, Phase.Open))
        val user = builderUser(c.admin, c.id)
        def statements(run: => Any): Seq[String] = {
          val seen     = scala.collection.mutable.ListBuffer.empty[String]
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener = (sql, params, ms) => { seen.synchronized(seen += (sql + " " + params.mkString("[", ", ", "]"))); previous(sql, params, ms) }
          try run
          finally GlobalSettings.queryCompletionListener = previous
          seen.synchronized(seen.toList)
        }
        val base  = statements { RoundViewers.of(user, open); RoundPhases.reading(open) }.toSet
        val facts = statements { val rd = RoundPhases.reading(open); RoundActionFacts.read(user, open, rd.latestJob, rd.latestDistribution)(AutoSession) }.toSet
        val load  = statements(RoundHeader.load(open, user, MenuTab.Statistics, Some(RoundOrigin.Stat), filter))
        val beyond = load.filterNot(base)
        // not by counting nothing: the full facts read many statements of their own; load runs one of them, the contest's
        (RoundHeader.factsNeeded(Viewer.Admin, Phase.Open) must beTrue) and ((facts -- base).size must beGreaterThan(5)) and
          (beyond.size aka beyond.mkString("; ") must beLessThanOrEqualTo(1)) and
          (beyond.forall(_.contains("contest_jury")) must beTrue)
      }
    }

    "be picked on the round form by the round's id: a new round's three steps; an existing round's as stored; none where its stored row is gone (the form's own h1 then), never a new round's over an edit form" in {
      testDbApp { app =>
        val c       = phaseContest()
        val open    = stored(roundIn(c, Phase.Open))
        val user    = builderUser(c.admin, c.id)
        val fresh   = Round(None, 0, None, contestId = c.id)
        val gone    = open.copy(id = Some(open.getId + 1000))
        val created = RoundController.formHeader(fresh, None, user, filter, None)
        val edited  = RoundController.formHeader(open, Some(open), user, filter, Some(RoundPhases.reading(open)))
        (created.map(h => (h.round, h.tabs.map(_.step))) must beSome((None, Seq(Some(1), Some(2), Some(3))))) and
          (edited.flatMap(_.round).flatMap(_.id) must beSome(open.getId)) and
          (edited.map(_.here) must beSome(MenuTab.Rules: MenuTab)) and
          (RoundController.formHeader(gone, None, user, filter, None) must beNone)
      }
    }

    "give the statistics the browser title of the tab and the round, a round's name never read as a key, and escaped" in {
      testDbApp { app =>
        val c       = phaseContest()
        val asKey   = roundIn(c, Phase.Open)
        val markup  = roundIn(c, Phase.Open)
        DB.autoCommit { implicit s =>
          sql"UPDATE round SET name = 'statistics' WHERE id = ${asKey.getId}".update()
          sql"UPDATE round SET name = '<b>A & B</b>' WHERE id = ${markup.getId}".update(): Unit
        }
        def page(r: Round) = contentAsString(route(app, signed(FakeRequest(GET, s"/roundstat/${r.getId}"), Some(c.admin), Some(c.id))
          .withCSRFToken).get)
        val (keyPage, markupPage) = (page(asKey), page(markup))
        (Jsoup.parse(keyPage).title === "Statistics: round “statistics”") and
          (Jsoup.parse(markupPage).title === "Statistics: round “<b>A & B</b>”") and
          (markupPage must contain("<title>Statistics: round “&lt;b&gt;A &amp; B&lt;/b&gt;”</title>"))
      }
    }
  }

  private def signed[A](request: FakeRequest[A], user: Option[User], current: Option[Long]): FakeRequest[A] =
    user.fold(request)(u => request.withSession((Seq(Secured.UserName -> u.email) ++
      current.map(Secured.CurrentContestId -> _.toString)): _*))

  private def post(app: Application, user: Option[User], path: String, body: Seq[(String, String)],
      current: Option[Long] = None): Future[Result] =
    route(app, signed(FakeRequest(POST, path).withFormUrlEncodedBody(body: _*), user, current).withCSRFToken).get

  /** Start (`active`) or Stop of `r`, as the header's form posts it from page `from`. */
  private def startStop(r: Round, active: Boolean, from: Option[String], extra: (String, String)*): Seq[(String, String)] =
    Seq("currentId" -> r.getId.toString, "parentId" -> r.contestId.toString, "setActive" -> active.toString) ++
      from.map("from" -> _) ++ filter.params ++ extra

  /** Where page `from` of `r` is, with the filter where it takes one. */
  private def page(from: String, r: Round): String = RoundOrigin.url(RoundOrigin.parse(Some(from)).get, r, filter)

  /** A change of `r`'s files that failed after saving it: root may abandon it. `subject`: the job's row names the round
    * as its subject, as the application writes it; without, a job of no round.
    */
  private def failedChange(c: PhaseContest, r: Round, subject: Boolean = true): Long = DB.localTx { implicit s =>
    val state  = """{"phase": "remove", "committed": true, "sourceVersion": 999999}"""
    val params = s"""{"roundId": ${r.getId}, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Why"}"""
    val (subjectType, subjectId) = if (subject) (Some("round"), r.id) else (None, None)
    sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
          VALUES (${RoundMembershipHandler.Kind}, ${c.id}, $subjectType, $subjectId, ${JobStatus.Failed}, $params, $state)"""
      .updateAndReturnGeneratedKey()
  }

  /** Another contest's admin, and a member of `c` whose membership is inactive. */
  private def outsiders(c: PhaseContest): (User, User) = {
    val other = phaseContest("WLE", "Nepal")
    UserContestJdbc.createMembership(other.adminJuror.getId, other.id, User.ADMIN_ROLE)
    UserContestJdbc.createMembership(other.adminJuror.getId, c.id, User.NO_ROLE)
    (other.admin, other.adminJuror)
  }

  private val Origins = Seq("stat", "review", "form", "jurors")

  "Start and Stop with an origin" should {

    "land on that page when done: the statistics, the review page, the round form and Jurors and voting" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = stored(roundIn(c, Phase.Open))
        val seen = Origins.zipWithIndex.map { case (from, i) =>
          val active = i % 2 == 1 // stop, start, stop, start
          val result = post(app, Some(c.admin), "/admin/setround", startStop(r, active, Some(from)))
          (from, status(result), redirectLocation(result), stored(r).active == active)
        }
        seen === Origins.map(from => (from, SEE_OTHER, Some(page(from, r)), true))
      }
    }

    "land on that page when refused, with the refusal's message; and for a round a job holds, with \"will be started when its job ends\"" in {
      testDbApp { app =>
        val c        = phaseContest()
        val messages = en(app)
        val ready    = stored(roundIn(c, Phase.Ready))
        val held     = stored(roundIn(c, Phase.HeldStopped))
        val open     = stored(roundIn(c, Phase.Open))
        val refused  = Origins.map(from => from -> post(app, Some(c.admin), "/admin/setround", startStop(ready, active = true, Some(from))))
        val saved    = post(app, Some(c.admin), "/admin/setround", startStop(held, active = true, Some("stat")))
        // started by someone else since the page was drawn: Start again, on the page it was pressed on
        val again    = post(app, Some(c.admin), "/admin/setround", startStop(open, active = true, Some("review")))
        forall(refused) { case (from, result) =>
          (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(page(from, ready))) and
            (flash(result).get("error") must beSome(messages("round.start.refused.not.distributed", views.RoundLabel.of(ready)(messages))))
        } and (stored(ready).active must beFalse) and
          (redirectLocation(saved) must beSome(page("stat", held))) and
          (flash(saved).get("success") must beSome(contain("will be started when its job ends"))) and
          (status(again) === SEE_OTHER) and (redirectLocation(again) must beSome(page("review", open))) and
          (stored(open).active must beTrue)
      }
    }

    "answer as before without an origin; the old Disqualified files page's returnTo read no more; Matching files' tab kept [design D, step 4, part 2]" in {
      testDbApp { app =>
        val c       = phaseContest()
        val r       = stored(roundIn(c, Phase.Open))
        val plain   = post(app, Some(c.admin), "/admin/setround", startStop(r, active = false, None))
        val started = post(app, Some(c.admin), "/admin/setround", startStop(r, active = true, None))
        // the old page's Stop (returnTo=conflicts), from a page left open: the origin's page, as any header button
        val coi     = post(app, Some(c.admin), "/admin/setround", startStop(r, active = false, Some("stat"), "returnTo" -> "conflicts"))
        val dq      = post(app, Some(c.admin), "/admin/setround", startStop(stored(r), active = true, Some("review"), "tab" -> "dq"))
        (redirectLocation(plain) must beSome(s"/admin/rounds?contestId=${c.id}&status=active&type=rated")) and
          (redirectLocation(started) must beSome(s"/admin/rounds?contestId=${c.id}&status=active&type=rated")) and
          (redirectLocation(coi) must beSome(s"/roundstat/${r.getId}?status=active&type=rated")) and
          (redirectLocation(dq) must beSome(s"/admin/rounds/${r.getId}/files?tab=dq&status=active&type=rated"))
      }
    }

    "be refused as before to another contest's admin, an organizer, a juror, an inactive membership and the signed out, nothing changed" in {
      testDbApp { app =>
        val c                  = phaseContest()
        val (other, inactive)  = outsiders(c)
        val r                  = stored(roundIn(c, Phase.Open))
        val body               = startStop(r, active = false, Some("stat"))
        val codes              = Seq(other, c.organizer, c.jurors.head, inactive).map(u => status(post(app, Some(u), "/admin/setround", body)))
        val signedOut          = post(app, None, "/admin/setround", body)
        (codes === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and (stored(r).active must beTrue)
      }
    }

    "never switch the session's contest" in {
      testDbApp { app =>
        val c     = phaseContest()
        val other = phaseContest("WLE", "Nepal")
        UserContestJdbc.createMembership(c.admin.getId, other.id, User.JURY_ROLE)
        val r      = stored(roundIn(c, Phase.Open))
        val result = post(app, Some(c.admin), "/admin/setround", startStop(r, active = false, Some("stat")), current = Some(other.id))
        (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(page("stat", r))) and
          (session(result).get(Secured.CurrentContestId) must not(beSome(c.id.toString))) and (stored(r).active must beFalse)
      }
    }
  }

  "root's release of a round left frozen, with an origin" should {

    "land on that page, done or refused, with the message it gives today; without one, on the Rounds page as before" in {
      testDbApp { app =>
        val c        = phaseContest()
        val messages = en(app)
        val frozen   = stored(roundIn(c, Phase.LeftFrozen))
        val open     = stored(roundIn(c, Phase.Open))
        val frozen2  = stored(roundIn(c, Phase.LeftFrozen))
        val other    = phaseContest("WLE", "Nepal")
        // root's session in another contest: a POST never switches it
        def release(r: Round, body: (String, String)*) =
          post(app, Some(c.root), s"/admin/rounds/${r.getId}/release-freeze", body, current = Some(other.id))
        val done     = release(frozen, ("from" -> "jurors") +: filter.params: _*)
        val none     = release(open, ("from" -> "stat") +: filter.params: _*)
        val plain    = release(frozen2)
        (redirectLocation(done) must beSome(page("jurors", frozen))) and
          (flash(done).get("success") must beSome(messages("round.freeze.released", frozen.number))) and
          (RoundFreezes.leftFrozen(Seq(stored(frozen))) must beEmpty) and
          (redirectLocation(none) must beSome(page("stat", open))) and
          (flash(none).get("error") must beSome(messages("round.freeze.none", open.number))) and
          (redirectLocation(plain) must beSome(s"/admin/rounds?contestId=${c.id}")) and
          (Seq(done, none, plain).map(session(_).get(Secured.CurrentContestId)) must contain(not(beSome(c.id.toString))).forall)
      }
    }

    "be refused as before to an admin, another contest's admin, an organizer, a juror, an inactive membership and the signed out, nothing released" in {
      testDbApp { app =>
        val c                 = phaseContest()
        val (other, inactive) = outsiders(c)
        val r                 = stored(roundIn(c, Phase.LeftFrozen))
        val path              = s"/admin/rounds/${r.getId}/release-freeze"
        val body              = Seq("from" -> "stat")
        val codes             = Seq(c.admin, other, c.organizer, c.jurors.head, inactive).map(u => status(post(app, Some(u), path, body)))
        val signedOut         = post(app, None, path, body)
        (codes === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (RoundFreezes.leftFrozen(Seq(stored(r))) must not(beEmpty))
      }
    }
  }

  "root's abandon of a failed change, with an origin" should {

    "land on that page, done or refused, with the message it gives today; without one, at its return address as before" in {
      testDbApp { app =>
        val c        = phaseContest()
        val messages = en(app)
        val r        = stored(roundIn(c, Phase.Open))
        val other    = phaseContest("WLE", "Nepal")
        // root's session in another contest: a POST never switches it
        def abandon(job: Long, body: (String, String)*) =
          post(app, Some(c.root), s"/admin/jobs/$job/abandon", body, current = Some(other.id))
        val first    = failedChange(c, r)
        val refused  = abandon(first, Seq("reason" -> "   ", "from" -> "form") ++ filter.params: _*)
        val done     = abandon(first, Seq("reason" -> "Stuck", "from" -> "stat") ++ filter.params: _*)
        val second   = failedChange(c, r)
        val plain    = abandon(second, "reason" -> "   ", "returnTo" -> s"/admin/rounds?contestId=${c.id}")
        // a job of no round: an origin names no page, so its return address as before
        val roundless = failedChange(c, r, subject = false)
        val noRound  = abandon(roundless, "reason" -> "   ", "from" -> "stat", "returnTo" -> s"/admin/rounds?contestId=${c.id}")
        (redirectLocation(refused) must beSome(page("form", r))) and
          (flash(refused).get("error") must beSome(messages(RoundMembershipHandler.ReasonKey))) and
          (redirectLocation(noRound) must beSome(s"/admin/rounds?contestId=${c.id}")) and
          (Seq(refused, done, plain, noRound).map(session(_).get(Secured.CurrentContestId)) must
            contain(not(beSome(c.id.toString))).forall) and
          (redirectLocation(done) must beSome(page("stat", r))) and
          (flash(done).get("success") must beSome(messages(RoundMembershipHandler.AbandonedKey))) and
          (JobJdbc.findById(first).map(_.status) must beSome(JobStatus.Cancelled)) and
          (redirectLocation(plain) must beSome(s"/admin/rounds?contestId=${c.id}"))
      }
    }

    "be refused as before to an admin, another contest's admin, an organizer, a juror, an inactive membership and the signed out, nothing abandoned" in {
      testDbApp { app =>
        val c                 = phaseContest()
        val (other, inactive) = outsiders(c)
        val r                 = stored(roundIn(c, Phase.Open))
        val job               = failedChange(c, r)
        val path              = s"/admin/jobs/$job/abandon"
        val body              = Seq("reason" -> "Stuck", "from" -> "stat")
        val codes             = Seq(c.admin, other, c.organizer, c.jurors.head, inactive).map(u => status(post(app, Some(u), path, body)))
        val signedOut         = post(app, None, path, body)
        (codes === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (JobJdbc.findById(job).map(_.status) must beSome(JobStatus.Failed))
      }
    }
  }
}
