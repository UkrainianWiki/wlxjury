package flow

/** A page's id, the same in a model's rows and in what it writes out. */
final case class PageId(id: String)

/** A control's or a page's words: a message key of conf/messages.en, or `text` where no one key has them.
  * `generic`: "Edit", "Cancel", a count, a round's name: not a page's name.
  */
final case class Label(key: String, text: Option[String] = None, generic: Boolean = false)

/** What a link, a button or a reload takes along to where it lands. */
sealed abstract class Carries(val keepsFilter: Boolean, val namesThisPage: Boolean, val passesOrigin: Boolean)

object Carries {

  /** Nothing. */
  case object Nothing extends Carries(false, false, false)

  /** The Rounds page's filter. */
  case object Filter extends Carries(true, false, false)

  /** This page as the way back, and the filter. */
  case object OriginAndFilter extends Carries(true, true, false)

  /** The origin this page was opened with (not this page), and the filter. */
  case object PassAndFilter extends Carries(true, false, true)

  /** Everything as it is: a page's own reload, a Back. */
  case object All extends Carries(true, false, true)
}

/** Where a button's press lands. */
sealed trait Landing

object Landing {
  final case class On(page: PageId) extends Landing

  /** The page that opened this one, its default Back without one. */
  case object Origin extends Landing
}

/** The round's phase after a button's success. */
sealed trait Becomes

object Becomes {
  final case class To(phase: Phase) extends Becomes

  /** Open to stopped, stopped to open. */
  case object Toggle extends Becomes
}

/** Who sees a control and when, and where it is. `viewers`, `phases`: None is its page's. `when`: a condition in
  * words; `view`: the template it is in, when not its page's first; `accept`: a finding about it is accepted, for
  * this reason; `fromMenu`: made from the round menu ([[FlowModel.resolved]]); `built`: a link whose address a
  * controller builds (`controllers.RoundHeader`'s tabs: the Rounds row's name and menu), not a route its template
  * writes, which the view scan therefore does not look for there (a spec of the application holds it, as the round
  * menu's).
  */
final case class Shown(
    viewers: Option[Set[Viewer]] = None,
    phases: Option[Set[Phase]] = None,
    when: Option[String] = None,
    view: Option[String] = None,
    accept: Option[String] = None,
    fromMenu: Boolean = false,
    built: Boolean = false
)

/** A link, a form's button, a Back or Cancel, or what reloads its own page. */
sealed trait Control {
  def id: String
  def label: Label
  def shown: Shown
  def withShown(shown: Shown): Control
}

/** `variant`: tells apart two uses of one target page (Add juror… and a paused juror's restart). `after`: the control of
  * its page clicked first (the button that opens the Rounds row's menu of the round's tabs), as a button's.
  */
final case class Link(
    id: String,
    label: Label,
    to: PageId,
    carries: Carries = Carries.Nothing,
    newTab: Boolean = false,
    variant: Option[String] = None,
    shown: Shown = Shown(),
    after: Option[String] = None
) extends Control {
  def withShown(shown: Shown): Link = copy(shown = shown)
}

/** `action`: the route it posts to. `after`: the control of its page clicked first (Edit, Preview the change).
  * `says`: what its success tells the user where it lands.
  */
final case class Button(
    id: String,
    label: Label,
    action: String,
    done: Landing,
    refused: Landing,
    carries: Carries = Carries.Nothing,
    becomes: Option[Becomes] = None,
    after: Option[String] = None,
    says: Option[String] = None,
    shown: Shown = Shown()
) extends Control {
  def withShown(shown: Shown): Button = copy(shown = shown)
}

/** Back or Cancel: to the page that opened this one, the page's default without one. */
final case class Back(id: String, label: Label, shown: Shown = Shown()) extends Control {
  def withShown(shown: Shown): Back = copy(shown = shown)
}

/** Reloads its own page: a tab, a "Preview the change" step. `get`: the route, when the views name it. */
final case class Stay(
    id: String,
    label: Label,
    get: Option[String] = None,
    carries: Carries = Carries.All,
    shown: Shown = Shown()
) extends Control {
  def withShown(shown: Shown): Stay = copy(shown = shown)
}

/** A page. `name`: the message key of its one name; `also`: other keys that name it (a setup step's);
  * `backKey`, `backText`: its "Back to …"; `views`: its templates, the first its own; `takesOrigin`: its Back goes
  * to the page that opened it, `defaultBack` without one; `inTopMenu`: the tool's menu links it; `external`: not a
  * round page, not modelled further; `reference`: may open in a new tab; `partOf`: the page it is a tab of.
  */
final case class Page(
    id: PageId,
    name: String,
    route: String,
    title: Option[String] = None,
    also: Seq[String] = Nil,
    backKey: Option[String] = None,
    backText: Option[String] = None,
    views: Seq[String] = Nil,
    takesFilter: Boolean = false,
    takesOrigin: Boolean = false,
    defaultBack: Option[PageId] = None,
    defaultBackFor: Map[Viewer, PageId] = Map.empty,
    inTopMenu: Boolean = false,
    external: Boolean = false,
    reference: Boolean = false,
    partOf: Option[String] = None,
    viewers: Set[Viewer] = Viewer.all.toSet,
    phases: Set[Phase] = Phase.pilot,
    controls: Seq[Control] = Nil
) {

  /** Whether it goes back to the page that opened it: it takes its origin and has a Back (or Cancel) to use it. A page
    * that only takes an origin, with no Back to use it, does not (no page of today's models; the page Disqualified files
    * was one until design D's step 4 made it a tab of Matching files).
    */
  def backsToOrigin: Boolean = takesOrigin && controls.exists(_.isInstanceOf[Back])
}

/** A link of the round menu: `setupLabel`, its words while the round is being set up (its step's); `viewers`, those
  * it is for, where a tab leads to another page for another viewer (File rules: the round form for those who
  * administer the round, Round info for an organizer); None: everyone who may open both pages.
  */
final case class MenuItem(to: PageId, label: Label, setupLabel: Option[Label] = None, carries: Option[Carries] = None,
    viewers: Option[Set[Viewer]] = None)

/** The same links on each of the menu's pages, to the others, and the shared header's buttons, which land on the
  * page they were pressed on. `on`: the pages that show the menu, while not all of its pages do yet; empty: every
  * page it links. A page of `on` may be a tab's page or a page of a tab (Round info, a preview): on it, as on any
  * menu page, every item but its own is a link. `noOrigin`: the pages of the menu no origin names (a button pressed
  * there could not land back on it): their header has no button, and an item that would name its page as the way back
  * (`Carries.OriginAndFilter`) passes on another page instead (`Carries.PassAndFilter`: the page that opened it), which
  * the form's Back then goes to. `accept`: a finding about the menu's link on a page to a page (the pair), accepted
  * for the reason given, as a control's own `accept`.
  */
final case class RoundMenu(items: Seq[MenuItem], buttons: Seq[Button] = Nil, on: Set[PageId] = Set.empty,
    noOrigin: Set[PageId] = Set.empty, accept: Map[(PageId, PageId), String] = Map.empty) {

  /** The pages that show the menu. */
  def pages: Set[PageId] = if (on.isEmpty) items.map(_.to).toSet else on

  /** The items some page of the menu links: each one but on its own page. */
  def linked: Seq[MenuItem] = items.filter(i => pages.exists(_ != i.to))
}

/** Routes the views use that the model leaves out, with the reason. */
final case class Unmodelled(view: String, routes: Seq[String], why: String)

/** The pages of a round and what each offers. `proposed`: a design, not the pages as built (not compared with the
  * views). `entry`: a viewer's first page. `next`: the page a round being set up waits for, which every page that
  * shows the round offers, `nextSkip` apart. `ignoreRoutes`: routes of the views that are no navigation. `walked`
  * and `walkedBy`: the phases and the viewers the model lists its links for; a page may be open, and a button
  * offered, in other phases and to other viewers.
  */
final case class FlowModel(
    title: String,
    proposed: Boolean,
    commit: String,
    entry: Map[Viewer, PageId],
    next: Map[Phase, PageId],
    pages: Seq[Page],
    note: Option[String] = None,
    nextSkip: Set[PageId] = Set.empty,
    ignoreRoutes: Set[String] = Set.empty,
    unmodelled: Seq[Unmodelled] = Nil,
    menu: Option[RoundMenu] = None,
    walked: Set[Phase] = Phase.pilot,
    walkedBy: Set[Viewer] = Viewer.pilot
) {

  def page(id: PageId): Option[Page] = pages.find(_.id == id)

  /** Every control with its viewers, phases and view filled in from its page, and the menu's links and buttons in
    * front of each menu page's own controls. A link, a Back or a reload without viewers or phases of its own has
    * its page's within those the model walks: a page widened for a button doesn't widen its links. For a model as
    * it is written: not for its own result.
    */
  def resolved: FlowModel = {
    val filled = pages.map { p =>
      p.copy(controls = p.controls.map { c =>
        c.withShown(c.shown.copy(
          viewers = Some(c.shown.viewers.getOrElse(c match {
            case _: Button => p.viewers
            case _         => p.viewers intersect walkedBy
          })),
          phases = Some(c.shown.phases.getOrElse(c match {
            case _: Button => p.phases
            case _         => p.phases intersect walked
          })),
          view = c.shown.view.orElse(p.views.headOption)
        ))
      })
    }
    menu.fold(copy(pages = filled)) { m =>
      val byId = filled.map(p => p.id -> p).toMap
      val menuPages = m.pages
      copy(pages = filled.map { p =>
        if (!menuPages(p.id)) p
        else {
          val links = for {
            item <- m.items if item.to != p.id
            target <- byId.get(item.to).toSeq
            viewers =
              p.viewers intersect target.viewers intersect walkedBy intersect item.viewers.getOrElse(Viewer.all.toSet)
            phases = p.phases intersect target.phases intersect walked
            (label, shownIn) <- Seq(
              item.label -> (if (item.setupLabel.isDefined) phases -- Phase.setup else phases)
            ) ++ item.setupLabel.map(_ -> (phases intersect Phase.setup))
            if viewers.nonEmpty && shownIn.nonEmpty
          } yield Link(
            id = "menu-" + item.to.id,
            label = label,
            to = item.to,
            // on a page no origin names, a tab that would name its page as the way back passes on another: the page that
            // opened it (controllers.RoundHeader.url's `passes`)
            carries = item.carries.map(c => if (m.noOrigin(p.id) && c.namesThisPage) Carries.PassAndFilter else c)
              .getOrElse(if (target.takesFilter) Carries.Filter else Carries.Nothing),
            shown = Shown(viewers = Some(viewers), phases = Some(shownIn), view = Some(FlowModel.MenuView),
              accept = m.accept.get(p.id -> item.to), fromMenu = true)
          )
          // a page no origin names has no header button: it could not land back on it
          val buttons = for {
            b <- m.buttons if !m.noOrigin(p.id)
            viewers = b.shown.viewers.getOrElse(Viewer.all.toSet) intersect p.viewers
            phases = b.shown.phases.getOrElse(Phase.all.toSet) intersect p.phases
            if viewers.nonEmpty && phases.nonEmpty
          } yield b.copy(
            done = Landing.On(p.id),
            refused = Landing.On(p.id),
            carries = if (b.carries == Carries.Nothing) Carries.Filter else b.carries,
            shown = b.shown.copy(viewers = Some(viewers), phases = Some(phases), view = Some(FlowModel.MenuView),
              fromMenu = true)
          )
          p.copy(controls = links ++ buttons ++ p.controls)
        }
      })
    }
  }
}

object FlowModel {

  /** The template the round menu's links and buttons are in. */
  val MenuView = "round/menu"
}
