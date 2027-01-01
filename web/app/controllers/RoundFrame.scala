package controllers

import db.scalikejdbc.{Round, User}
import flow.MenuTab
import services.RoundLineage.Lineage
import views.RoundTabs

/** What a round's four tabs, File rules, Matching files, Jurors and voting and Statistics, show the same on each, so
  * that they read as one page (docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, part A): the bar of rounds,
  * the round's header and menu, the tab's help line and the content's width. Each tab's controller builds it once from
  * what it read already (the contest's rounds, its lineage, the header) and `views.html.round.frame` renders it, inside
  * `main`, which gets the bar's menus (`bar`) as before.
  *
  * @param header the round's header and menu, the tab marked
  * @param rounds the bar of rounds (`snippets/roundTabs`, `#round-stat-rounds`): each round's link to the same tab of
  *               that round, with the Rounds page's filter; None on a page of a tab (a preview) and where the viewer may
  *               not see the round's organisation information
  * @param bar    the top bar's Status, Type, Track and Order menus that go with `rounds`
  * @param help   the tab's help line under its tabs: its words and its guide's topic
  * @param width  the content's width: the frame's, or the forms' column
  */
final case class RoundFrame(
    header: RoundHeader,
    rounds: Option[RoundTabs],
    bar: Option[RoundsFilterBar],
    help: Option[RoundFrame.Help],
    width: RoundFrame.Width)

object RoundFrame {

  /** A help line: its message key and its help topic (`views.HelpLinks`). */
  final case class Help(key: String, topic: String)

  object Help {

    /** File rules: which files the round takes; the guide's creating a round for a new one, changing it otherwise. */
    def rules(newRound: Boolean): Help = Help("round.rules.help", if (newRound) "create-round" else "edit-round")

    /** File rules read (an organizer's): the guide's section of it, Round info's topic before design D's step 5. */
    val rulesRead: Help = Help("round.rules.help", "round-info")

    /** Matching files: while the round is set up, its step; else what the tab lists. */
    def files(setup: Boolean): Help = Help(if (setup) "round.files.help.setup" else "round.files.help", "review")

    /** Jurors and voting: the guide's page of the tab once the round is given out, its choosing of jurors before. */
    def jurors(
        givenOut: Boolean): Help = Help("round.jurors.help", if (givenOut) "jurors-and-voting" else "round-jurors")

    /** Statistics (its help was in the top bar before the frame). */
    val statistics: Help = Help("round.stat.help", "statistics")
  }

  /** The content's width: the frame's (the window's, `main`'s fluid container), or a column of the forms' width
    * (`.wlx-round-content-form`, 60rem) from the frame's start edge.
    */
  sealed trait Width

  object Width {
    case object Full extends Width
    case object Form extends Width
  }

  /** The help lines' keys (the messages files' completeness check). */
  val Keys: Seq[String] = Seq("round.rules.help", "round.files.help.setup", "round.files.help", "round.jurors.help",
    "round.stat.help")

  /** The address of `tab`'s page of `round`, with `filter`: File rules at its one address (the round form for those who
    * administer the round, read for an organizer), Matching files at its first tab. Nothing of the page the link is on is carried: no origin, tab of files, page or
    * place.
    */
  def tabUrl(tab: MenuTab, round: Round, filter: RoundsFilter): String = tab match {
    case MenuTab.Rules      => RoundOrigin.url(RoundOrigin.Rules, round, filter)
    case MenuTab.Files      => RoundOrigin.url(RoundOrigin.Review, round, filter)
    case MenuTab.Jurors     => RoundOrigin.url(RoundOrigin.Jurors, round, filter)
    case MenuTab.Statistics => RoundOrigin.url(RoundOrigin.Stat, round, filter)
  }

  /** The bar of rounds for `tab` (as the statistics had it alone before: the maintainer's decisions of 2026-11-18 and
    * 2026-11-19): the rounds of `visible` that `filter` keeps, in its order, and `round` in its place in that order
    * however the filter has it (opened with a filter that leaves it out, marked as outside it), each a link to `tab` of
    * that round; grouped by track as the Order menu says. With it, the top bar's menus: each item opens `tab` of this
    * round if its filter keeps it, else of the first round of `visible` it keeps ([[RoundsFilter.statRound]]).
    * `filter`: with the contest's lineage ([[RoundsFilter.withLineage]]), for its tracks.
    */
  def bar(tab: MenuTab, round: Round, visible: Seq[Round], lineage: Option[Lineage],
      filter: RoundsFilter): (RoundTabs, RoundsFilterBar) = {
    val listed = filter.sort(visible.filter(r => filter.matches(r) || r.id == round.id))
    val outside = !filter.matches(round)
    val tabs = RoundTabs("round-stat-rounds", listed, round.id, r => tabUrl(tab, r, filter), lineage,
      filter.grouped(lineage), outside = _ => outside)
    val menus = RoundsFilterBar(filter, f => tabUrl(tab, f.statRound(round, visible), f), visible, lineage, tabs = true)
    (tabs, menus)
  }

  /** The frame of `header`'s tab of `round`, from the contest's rounds the page read (`rounds`) and their lineage: the
    * bar of rounds for a viewer who may see the round's organisation information, listing the rounds they may see
    * (as `user`, in the round's contest), with the Rounds page's `filter`.
    */
  def of(header: RoundHeader, user: User, round: Round, rounds: Seq[Round], lineage: Option[Lineage],
      filter: RoundsFilter,
      help: Option[Help], width: Width): RoundFrame = {
    val bars = Option.when(user.canViewOrgInfo(round))(
      bar(header.here, round, rounds.filter(user.canViewOrgInfo), lineage, lineage.fold(filter)(filter.withLineage)))
    RoundFrame(header, bars.map(_._1), bars.map(_._2.copy(pageNames = pageNameKeys(header))), help, width)
  }

  /** The names the top bar's Pages button shows on the viewer's tabs of a round (message keys, in the tabs' order): each
    * tab's page names itself, Statistics by the Pages menu's own item (File rules for an organizer too since design D's
    * step 5, task B3). The button reserves the widest one's room on each of them (navbar.scala.html), so that the top
    * bar is the same on the tabs, its height included: a page's own name made the bar wrap on some tabs only.
    */
  def pageNameKeys(header: RoundHeader): Seq[String] = header.tabs.map(_.labelKey)

  /** The frame of a page without the bar of rounds: a new round's form, a page of a tab (a preview, question A7). */
  def withoutBar(header: RoundHeader, help: Option[Help], width: Width): RoundFrame =
    RoundFrame(header, None, None, help, width)
}
