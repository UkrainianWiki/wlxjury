package controllers

import db.scalikejdbc.{Round, User}
import flow.{Availability, MenuTab, Phase, RoundActions, RoundMenuRule, TabState, Viewer}
import scalikejdbc.{AutoSession, DBSession}
import services.distribution.{RoundJobHold, RoundStartBlock}
import services.jobs.Job

/** The header of a round's pages (design D, step 3; docs/plans/2026-12-04-round-pages-d.md §1): the round's name and
  * state, its Start or Stop, root's release of a round left frozen and root's abandon of a failed change, and the
  * round's menu of four tabs (`flow.RoundMenuRule`), read once by a controller and rendered by
  * `views.html.round.menu`. The buttons follow `flow.RoundActions`: a form where an action is offered, its reason where
  * it is refused, nothing where it is hidden. They post to the routes they have on the Rounds page, with this page as
  * their origin (`from`), so that they land back here.
  *
  * @param round       None: the new-round form, where no round exists yet
  * @param here        the tab of the page that shows the header
  * @param tabs        the tabs this viewer gets, in their order
  * @param state       the round's state in one line; None for a new round
  * @param startStop   Start or Stop
  * @param release     root's release of a round left frozen
  * @param abandon     root's abandon of a change that failed after saving
  * @param origin      the page that shows the header, as the buttons' origin: they land back on it; none (a page no
  *                    origin names: "Edit source and filters…", a preview): no button at all
  * @param filter      the Rounds page's filter, carried by the tabs and the buttons
  * @param active      what Start or Stop starts from: open (Stop), or not (Start); for a round a job holds, the state it
  *                    takes when the job ends, as the Rounds page shows it
  * @param whenJobEnds a job of its own holds the round: Start or Stop is saved for the job's end, and says so
  * @param abandonJob  the failed job that `abandon` abandons, where it is offered (the round's latest job)
  * @param tab         on Matching files, the tab shown (`tab`): the buttons post it, so that they land back on it
  *                    ([[RoundOrigin.landing]]); none on every other page
  * @param version     on Matching files' lines tab, the list version its address named: the buttons post it too
  */
final case class RoundHeader(
    round: Option[Round],
    here: MenuTab,
    tabs: Seq[RoundHeader.Tab],
    state: Option[RoundHeader.State],
    startStop: Availability,
    release: Availability,
    abandon: Availability,
    origin: Option[RoundOrigin],
    filter: RoundsFilter,
    active: Boolean = false,
    whenJobEnds: Boolean = false,
    abandonJob: Option[Job] = None,
    tab: Option[String] = None,
    version: Option[Long] = None
) {

  /** The round is being set up (or created in the new-round form): its first three tabs are numbered steps. */
  def setup: Boolean = tabs.exists(_.step.isDefined)

  /** The browser's title of the page that shows the header: its tab's name and the round, "Statistics: round 3" or
    * "Statistics: round “Final”" (views.RoundLabel); "Add round" for a new one.
    */
  def pageTitle(implicit messages: play.api.i18n.Messages): String =
    round.fold(messages("add.round"))(r =>
      messages(RoundHeader.TitleKey, messages(RoundHeader.labelKey(here)), views.RoundLabel.of(r)))

  /** The page's title for `main` and `mainAdmin`: the navbar names the page by its tab ("Matching files"), the browser
    * by the tab and the round ([[pageTitle]]); a new round's is "Add round" for both.
    */
  def title(implicit messages: play.api.i18n.Messages): views.PageTitle =
    round.fold(views.PageTitle("add.round"))(_ => views.PageTitle(RoundHeader.labelKey(here), Some(pageTitle)))

  /** The title of a page of a tab that is not the tab's own (Round info, ...): the navbar names it
    * by its own name, `nameKey`, the browser by that name and the round ("Round info: round 3"), as [[pageTitle]].
    */
  def titleOf(nameKey: String)(implicit messages: play.api.i18n.Messages): views.PageTitle =
    round.fold(views.PageTitle(nameKey))(r =>
      views.PageTitle(nameKey, Some(messages(RoundHeader.TitleKey, messages(nameKey), views.RoundLabel.of(r)))))
}

object RoundHeader {

  /** A tab of the menu.
    *
    * @param labelKey  its name's message key
    * @param url       where it leads; None: not open (a `NotYet` tab, or a new round's steps)
    * @param current   the page that shows the header is this tab's, its own page or a page of it (Round info, a list's
    *                  lines, ...): marked
    * @param own       its address is the page that shows the header ([[RoundHeader.ownPage]]): shown as text, not as a
    *                  link to itself; a current tab that is not its page's own (a page of the tab) is a link to the
    *                  tab's page, marked
    * @param step      its number while the round is set up
    * @param done      a step behind the round's current one
    * @param notYetKey why it is not a link yet
    */
  final case class Tab(tab: MenuTab, labelKey: String, url: Option[String], current: Boolean, step: Option[Int],
      done: Boolean, notYetKey: Option[String], own: Boolean = false)

  /** The round's state: a message key and its arguments (a [[Said]] is a key whose text is the argument), and what
    * happens next, if the state says so.
    */
  final case class State(key: String, args: Seq[Any] = Nil, afterKey: Option[String] = None)

  /** An argument of a [[State]] that is itself a message key. */
  final case class Said(key: String)

  /** An argument of a [[State]] that is the round, as its `h1` names it (views.RoundLabel: its name in quotes, else its
    * number), not by its number under a heading that names it by its name.
    */
  case object TheRound

  /** What "File rules" (the round form, for those who administer the round) names as the form's way back on a page no
    * origin names, which can't name itself: on one with a Back of its own (Edit source and filters, a preview) the page
    * that opened it ([[Passes.PageBack]], none without one); on one without (a list's lines) the
    * page of the tab it belongs to ([[Passes.TabPage]]: Matching files), so that the form's Cancel lands there. A page an
    * origin names passes itself.
    */
  sealed trait Passes

  object Passes {
    case object TabPage extends Passes
    final case class PageBack(from: Option[RoundOrigin]) extends Passes
  }

  /** The state of a round frozen while a job of another round reads it: no page has a text of its own for it. */
  val FrozenForOtherKey = "round.state.frozen.other"

  /** The nav's accessible name. */
  val MenuLabelKey = "round.menu.label"

  /** The browser's title of a page with the header ([[RoundHeader.pageTitle]]): the tab's name, then the round. */
  val TitleKey = "round.page.title"

  def labelKey(tab: MenuTab): String = tab match {
    case MenuTab.Rules      => "round.tab.rules"
    case MenuTab.Files      => "round.tab.files"
    case MenuTab.Jurors     => "round.tab.jurors"
    case MenuTab.Statistics => "statistics"
  }

  /** Every key the header shows besides those of `RoundStartBlock`, `RoundJobHold` and `flow.RoundActions` (the
    * messages files' completeness check).
    */
  val Keys: Seq[String] = MenuTab.all.map(labelKey) ++ Seq(MenuLabelKey, TitleKey, RoundMenuRule.JurorsNotYetKey, FrozenForOtherKey,
    "round.setup.state.2", "round.setup.state.3", "round.badge.active", "round.badge.inactive", "round.freeze.left",
    "round.setup.step.done", "add.round", "round.links.round")

  /** The page a tab is, as the buttons' origin. File rules is the round form for those who administer the round and
    * Round info for an organizer, until the form becomes the tab (step 5).
    */
  def originOf(tab: MenuTab, administers: Boolean): RoundOrigin = tab match {
    case MenuTab.Rules      => if (administers) RoundOrigin.Form else RoundOrigin.Info
    case MenuTab.Files      => RoundOrigin.Review
    case MenuTab.Jurors     => RoundOrigin.Jurors
    case MenuTab.Statistics => RoundOrigin.Stat
  }

  /** Whether `tab`'s address is the page that shows the header, the page `origin` names: a tab's own page
    * (Statistics, the round form, Matching files, Jurors and voting; for an organizer, Round info, their File rules).
    * A page of a tab that is not its own (Round info for those who administer the round, whose File rules is the form;
    * a page no origin names) is not: there the tab is a link to its page.
    */
  def ownPage(tab: MenuTab, administers: Boolean, origin: Option[RoundOrigin]): Boolean =
    origin.contains(originOf(tab, administers))

  /** A tab's address, with the Rounds page's whole filter, so that the next tab has it too; Matching files' too, its
    * Status included, since its own tabs of files are `tab` (design D, step 4). File rules of those who administer the round,
    * the round form, also names the page it is on (`from`, its `origin`), as the links it replaced did, so that the
    * form's Save and Cancel come back there; on the form itself none (a page is never its own way back). A page no
    * origin names passes another ([[Passes]]): a list's lines the page of its tab (Matching
    * files), Edit source and filters and a preview the page that opened them, none without one; never the form. An
    * organizer's, Round info, takes no origin: the filter, as the link it replaced.
    */
  def url(tab: MenuTab, round: Round, administers: Boolean, filter: RoundsFilter, origin: Option[RoundOrigin],
      here: MenuTab = MenuTab.Rules, passes: Passes = Passes.TabPage): String =
    tab match {
      case MenuTab.Rules if administers && !origin.contains(RoundOrigin.Form) =>
        val form = routes.RoundController.editRound(round.id, round.contestId).url
        val back = origin.orElse(passes match {
          case Passes.TabPage        => Some(originOf(here, administers))
          case Passes.PageBack(from) => from
        }).filterNot(_ == RoundOrigin.Form)
        back.fold(filter.addTo(form))(RoundOrigin.link(form, _, filter))
      case _ => RoundOrigin.url(originOf(tab, administers), round, filter)
    }

  /** The tab a preview of a file change belongs to: the one its Back leads to, the page that opened it (its origin, kept
    * by the source edit and the preview): File rules from the round form or Round info; Matching files from the review
    * page, and without an origin, where the Back goes then.
    */
  def tabOf(origin: Option[RoundOrigin]): MenuTab = origin match {
    case Some(RoundOrigin.Form) | Some(RoundOrigin.Info) => MenuTab.Rules
    case _                                               => MenuTab.Files
  }

  /** The round's state in one line, for each phase, from the texts the round's pages show today: the setup's state
    * line and the Rounds page's state of a round not given out (`RoundStartBlock`), a job's hold as the Rounds page
    * says it (`RoundJobHold`), a round left frozen as the Rounds page flags it; Active or Inactive otherwise, as Round
    * info says it.
    *
    * @param reapplyCancelled a round whose re-apply did not finish was cancelled, not failed
    * @param hold             the job of its own holding the round, read for a round held
    */
  def stateOf(phase: Phase, round: Round, reapplyCancelled: Boolean, hold: Option[RoundJobHold]): State = phase match {
    case Phase.Matching | Phase.NoFiles => State("round.setup.state.2")
    case Phase.Ready                    => State("round.setup.state.3")
    case Phase.Unfinished =>
      State((if (reapplyCancelled) RoundStartBlock.ReapplyCancelled else RoundStartBlock.ReapplyFailed).stateKey)
    case Phase.Distributing       => State(RoundStartBlock.Distributing.stateKey)
    case Phase.CreationFailed     => State(RoundStartBlock.Failed.stateKey)
    case Phase.CreationCancelled  => State(RoundStartBlock.Cancelled.stateKey)
    case Phase.CreationIncomplete => State(RoundStartBlock.Incomplete.stateKey)
    case Phase.Open               => State("round.badge.active")
    case Phase.Stopped            => State("round.badge.inactive")
    case Phase.HeldOpen | Phase.HeldStopped =>
      hold match {
        case Some(h) => State(h.stateKey, Seq(Said(h.whatKey)), Some(h.afterKey))
        // its job ended since the phase was read: said in general
        case None if phase == Phase.HeldOpen =>
          State(RoundJobHold.PausedKey, Seq(Said(RoundJobHold.OtherKey)), Some(RoundJobHold.AfterOpenKey))
        case None => State(RoundJobHold.StoppedKey, Seq(Said(RoundJobHold.OtherKey)), Some(RoundJobHold.AfterStaysStoppedKey))
      }
    case Phase.FrozenForOther => State(FrozenForOtherKey)
    case Phase.LeftFrozen     => State("round.freeze.left", Seq(TheRound))
  }

  /** The tabs of the menu for a viewer, `here` marked, a link but on its own page (`origin`, [[ownPage]]). */
  def tabsOf(round: Round, phase: Phase, menu: Seq[(MenuTab, TabState)], administers: Boolean, here: MenuTab,
      filter: RoundsFilter, origin: Option[RoundOrigin], passes: Passes = Passes.TabPage): Seq[Tab] = {
    // the setup's step the round is at: its files checked (ready), the jurors next; else its files
    val reached = if (phase == Phase.Ready) 3 else 2
    menu.collect {
      case (tab, state) if state != TabState.Hidden =>
        val step = RoundMenuRule.step(tab, phase)
        Tab(
          tab = tab,
          labelKey = labelKey(tab),
          url = Option.when(state == TabState.Open)(url(tab, round, administers, filter, origin, here, passes)),
          current = tab == here,
          own = ownPage(tab, administers, origin),
          step = step,
          done = step.exists(_ < reached),
          notYetKey = state match {
            case TabState.NotYet(key) => Some(key)
            case _                    => None
          }
        )
    }
  }

  /** Where the header has Start and Stop: the phases in which the design's menu has the button
    * (`flow.models.DesignD`), a round given out. Before that, `flow.RoundActions` refuses it with the Rounds page's
    * texts, which point to the round's row there ("Retry its job in its row"); the header's state line says where the
    * round is instead, so nothing is shown in the button's place.
    */
  val StartStopPhases: Set[Phase] = Phase.givenOut ++ Phase.held

  /** Whether the header needs the round's facts ([[RoundActionFacts.read]], about twenty statements) for `viewer` in
    * `phase`: only where it can show a button, offered or refused. That is for those who administer the round, once it
    * is given out ([[StartStopPhases]]): Start or Stop there, and root's release (left frozen) and abandon (given out
    * or held) inside it. Elsewhere every button is hidden by the viewer and the phase alone (an organizer is offered
    * none; `flow.RoundActions` hides release and abandon outside those phases), so a page does not read them.
    */
  def factsNeeded(viewer: Viewer, phase: Phase): Boolean =
    (viewer == Viewer.Admin || viewer == Viewer.Root) && StartStopPhases(phase)

  /** The header of `round` from what its page read already: the viewer ([[RoundViewers.of]]), the phase with its
    * latest job and hold ([[RoundPhases.reading]]) and the facts ([[RoundActionFacts.read]], with that latest job),
    * read only where [[factsNeeded]] (None elsewhere: every button hidden, as the facts would have it). It reads
    * nothing. None where `flow.RoundMenuRule` gives the viewer no menu (a juror, who has no round page, or
    * nobody to the round). One who administers the round and also judges it is an admin here.
    *
    * The viewer and the facts are read for the user the action's [[Secured]] builder passes, with the derived role
    * of a series grant where the page opts in to it (each tab's page does, `derived = true`), never one read from the
    * session again: rebuilt without it, a series admin gets no menu on a page that opens for them.
    *
    * `here`: the tab the page belongs to, marked; `origin`: the page that shows the header, the buttons' landing (a
    * tab's own page, or Round info); none: a page no origin names, whose header has no button at all. `tab`: Matching
    * files' tab shown, which its buttons post (kept only with the origin `Review`), and `version`, on its lines tab the
    * list version the address named, which they post too.
    */
  def of(round: Round, viewer: Viewer, reading: RoundPhases.Reading, facts: Option[flow.RoundFacts], here: MenuTab,
      origin: Option[RoundOrigin], filter: RoundsFilter, passes: Passes = Passes.TabPage,
      tab: Option[String] = None, version: Option[Long] = None): Option[RoundHeader] =
    RoundMenuRule.of(reading.phase, viewer).map { menu =>
      val phase       = reading.phase
      val administers = viewer == Viewer.Admin || viewer == Viewer.Root
      // without the facts (not needed: factsNeeded), or on a page no origin names (a button could not land back on
      // it), every button hidden
      val actions     = facts.filter(_ => origin.isDefined).fold(Map.empty[String, Availability])(RoundActions.of(phase, viewer, _))
      def action(id: String) = actions.getOrElse(id, Availability.Hidden)
      // a re-apply that did not finish was cancelled, not failed: what the facts' reapplyCancelled reads, from the
      // reading's latest job (RoundActionFacts.read)
      val reapplyCancelled = RoundStartBlock.of(round, reading.latestJob).contains(RoundStartBlock.ReapplyCancelled)
      // the job of its own holding it, as the phase was read: only a round held (the phase's own reading)
      val hold    = reading.hold.filter(_ => phase == Phase.HeldOpen || phase == Phase.HeldStopped)
      val abandon = action("round-job-abandon")
      RoundHeader(
        round = Some(round),
        here = here,
        tabs = tabsOf(round, phase, menu, administers, here, filter, origin, passes),
        state = Some(stateOf(phase, round, reapplyCancelled, hold)),
        startStop = if (StartStopPhases(phase)) action("round-start-stop") else Availability.Hidden,
        release = action("round-release-freeze"),
        abandon = abandon,
        origin = origin,
        filter = filter,
        active = hold.fold(round.active)(_.open),
        whenJobEnds = hold.isDefined,
        // the job the facts found abandonable (the same latest job): the form posts to it
        abandonJob = reading.latestJob.filter(_ => abandon == Availability.Offered),
        tab = tab.filter(_ => origin.contains(RoundOrigin.Review)),
        version = version.filter(_ => origin.contains(RoundOrigin.Review) && tab.contains(RoundReviewController.LinesTab))
      )
    }

  /** [[of]], with the viewer, the phase and, where [[factsNeeded]] on a page with an origin, the facts its buttons
    * look at read now ([[RoundActionFacts.forHeader]]: the contest's retired flag; not every fact of the round, which a
    * page that reads them anyway passes to [[of]]): once per page; a page no origin names reads no fact. `user`: as for
    * [[of]], the user the action's builder passes.
    */
  def load(round: Round, user: User, here: MenuTab, origin: Option[RoundOrigin], filter: RoundsFilter,
      passes: Passes = Passes.TabPage)(implicit session: DBSession = AutoSession): Option[RoundHeader] =
    RoundViewers.of(user, round).flatMap(viewer => loadFor(round, viewer, RoundPhases.reading(round), here, origin, filter, passes))

  /** [[load]], with the phase's reading as the page read it already (the round form's latest distribution job is the
    * reading's).
    */
  def load(round: Round, user: User, here: MenuTab, origin: Option[RoundOrigin], filter: RoundsFilter,
      reading: RoundPhases.Reading)(implicit session: DBSession): Option[RoundHeader] =
    RoundViewers.of(user, round).flatMap(viewer => loadFor(round, viewer, reading, here, origin, filter, Passes.TabPage))

  private def loadFor(round: Round, viewer: Viewer, reading: RoundPhases.Reading, here: MenuTab,
      origin: Option[RoundOrigin], filter: RoundsFilter, passes: Passes)(implicit session: DBSession): Option[RoundHeader] =
    RoundMenuRule.of(reading.phase, viewer).flatMap { _ =>
      val facts = Option.when(origin.isDefined && factsNeeded(viewer, reading.phase))(
        RoundActionFacts.forHeader(round, reading.latestJob))
      of(round, viewer, reading, facts, here, origin, filter, passes)
    }

  /** The header of the new-round form: the three steps of the setup, the first current, none a link (no round exists
    * yet), no state and no button.
    */
  def forNewRound(filter: RoundsFilter): RoundHeader =
    RoundHeader(
      round = None,
      here = MenuTab.Rules,
      tabs = Seq(MenuTab.Rules, MenuTab.Files, MenuTab.Jurors).zipWithIndex.map { case (tab, i) =>
        Tab(tab, labelKey(tab), url = None, current = tab == MenuTab.Rules, step = Some(i + 1), done = false, notYetKey = None,
          own = tab == MenuTab.Rules)
      },
      state = None,
      startStop = Availability.Hidden,
      release = Availability.Hidden,
      abandon = Availability.Hidden,
      origin = Some(RoundOrigin.Form),
      filter = filter
    )
}
