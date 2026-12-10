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

  /** Shown as text, not a link, with this message key as the reason; its page opens with its own "not yet" content. */
  final case class NotYet(key: String) extends TabState

  /** Shown as text, not a link, with this message key as the reason; its page refuses this viewer (question B8 of
    * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md: an organizer's step 3 while the round is set up).
    */
  final case class Text(key: String) extends TabState

  /** Not shown. */
  case object Hidden extends TabState
}

/** Which tab of the round's menu a viewer gets in a phase: what each page lets that viewer open today. A juror gets no
  * menu: no round page opens for them (the statistics refuse a juror, `RoundMenuParitySpec`). Those who administer the round get all four; "Jurors and voting" is
  * text until the round's files are checked, as the step bar has it. An organizer gets File rules (read only: Round
  * info), Matching files and Statistics, not Jurors and voting: while the round is set up its step 3 is text with the
  * reason that the contest's admins choose the jurors, so that the steps the state line counts are all there; hidden
  * otherwise. Where a page refuses its viewer in a phase, the tab is
  * hidden there: the parity spec of the application is the judge, and this function is corrected to it.
  */
object RoundMenuRule {

  import MenuTab._
  import TabState._

  /** The reason "Jurors and voting" is not a link yet. */
  val JurorsNotYetKey = "round.menu.jurors.not.yet"

  /** The reason "Jurors and voting" is text for an organizer while the round is set up. */
  val JurorsAdminsKey = "round.menu.jurors.admins"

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
      Some(Seq(Rules -> Open, Files -> Open, Jurors -> (if (Phase.setup(phase)) Text(JurorsAdminsKey) else Hidden),
        Statistics -> Open))
    case Viewer.Juror => None
  }

  /** The tab of a round being set up that waits for its next step (design D's `next`, `flow.models.DesignD`): its files
    * being matched or none matched, Matching files; a re-apply that did not finish, File rules; its files checked,
    * Jurors and voting. None for a round not being set up.
    */
  def next(phase: Phase): Option[MenuTab] = phase match {
    case Phase.Matching | Phase.NoFiles => Some(Files)
    case Phase.Unfinished               => Some(Rules)
    case Phase.Ready                    => Some(Jurors)
    case Phase.Distributing | Phase.CreationFailed | Phase.CreationCancelled | Phase.CreationIncomplete | Phase.Open |
        Phase.Stopped | Phase.HeldOpen | Phase.HeldStopped | Phase.FrozenForOther | Phase.LeftFrozen =>
      None
  }

  /** Where the round's name leads on the Rounds page (design D §9, 1; question C1 of
    * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): while the round is set up, its [[next]] step, where that
    * tab is a link for the viewer; otherwise Statistics, also for a creation that failed, was cancelled or did not
    * finish. An organizer, whose Jurors and voting is text while the round is set up, gets Statistics for a round ready
    * for its jurors. None where the viewer gets no menu (a juror).
    */
  def nameTab(phase: Phase, viewer: Viewer): Option[MenuTab] =
    of(phase, viewer).map { tabs =>
      next(phase).filter(tab => tabs.contains(tab -> Open)).getOrElse(Statistics)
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
