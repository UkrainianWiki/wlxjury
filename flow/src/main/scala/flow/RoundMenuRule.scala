package flow

/** A tab of the round's menu (design D, docs/plans/2026-12-04-round-pages-d.md §1): one of the round's pages. */
sealed abstract class MenuTab(val id: String)

object MenuTab {
  case object Rules      extends MenuTab("rules")
  case object Files      extends MenuTab("files")
  case object Jurors     extends MenuTab("jurors")
  case object Statistics extends MenuTab("stat")

  /** In the order of a round's setup. */
  val all: Seq[MenuTab] = Seq(Rules, Files, Jurors, Statistics)
}

/** How a tab of the round's menu is there for a viewer. */
sealed trait TabState

object TabState {

  /** A link to its page. */
  case object Open extends TabState

  /** Shown as text, not a link, with this message key as the reason. */
  final case class NotYet(key: String) extends TabState

  /** Not shown. */
  case object Hidden extends TabState
}

/** Which tab of the round's menu a viewer gets in a phase: what each page lets that viewer open today. A juror gets no
  * menu: no round page opens for them (the statistics refuse a juror, `RoundMenuParitySpec`). Those who administer the round get all four; "Jurors and voting" is
  * text until the round's files are checked, as the step bar has it. An organizer gets File rules (read only: Round
  * info), Matching files and Statistics, not Jurors and voting. Where a page refuses its viewer in a phase, the tab is
  * hidden there: the parity spec of the application is the judge, and this function is corrected to it.
  */
object RoundMenuRule {

  import MenuTab._
  import TabState._

  /** The reason "Jurors and voting" is not a link yet. */
  val JurorsNotYetKey = "round.menu.jurors.not.yet"

  /** "Jurors and voting" for those who administer the round. */
  private def jurors(phase: Phase): TabState = phase match {
    case Phase.Matching | Phase.NoFiles | Phase.Unfinished => NotYet(JurorsNotYetKey)
    case Phase.Ready | Phase.Distributing | Phase.CreationFailed | Phase.CreationCancelled | Phase.CreationIncomplete |
        Phase.Open | Phase.Stopped | Phase.HeldOpen | Phase.HeldStopped | Phase.FrozenForOther | Phase.LeftFrozen =>
      Open
  }

  /** None: this viewer gets no menu. Otherwise each of the four tabs, in their order. */
  def of(phase: Phase, viewer: Viewer): Option[Seq[(MenuTab, TabState)]] = viewer match {
    case Viewer.Admin | Viewer.Root =>
      Some(Seq(Rules -> Open, Files -> Open, Jurors -> jurors(phase), Statistics -> Open))
    case Viewer.Organizer =>
      Some(Seq(Rules -> Open, Files -> Open, Jurors -> Hidden, Statistics -> Open))
    case Viewer.Juror => None
  }

  /** The step numbers while the round is set up: Rules 1, Files 2, Jurors 3; none otherwise. */
  def step(tab: MenuTab, phase: Phase): Option[Int] =
    if (!Phase.setup(phase)) None
    else
      tab match {
        case Rules      => Some(1)
        case Files      => Some(2)
        case Jurors     => Some(3)
        case Statistics => None
      }
}
