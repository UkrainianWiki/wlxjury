package flow

import models.AsBuilt
import org.specs2.mutable.Specification

/** The live model's round menu against the rules the header follows (design D, step 3): its tabs are links the
  * header's controller builds (`controllers.RoundHeader`), which ViewScan can't read in the template, so they are held
  * here to `RoundMenuRule`, and its buttons to where the header shows them.
  *
  * On every page that shows the menu, for every phase and viewer the model lists links for (`walked`, `walkedBy`, as
  * every link of the model), a tab `Open` in `RoundMenuRule.of` is a `menu-<page>` link to its page, and a tab
  * `NotYet` or `Hidden`, or none, is no link. Outside those phases and viewers the model lists no link at all.
  */
class AsBuiltMenuSpec extends Specification {

  private val model = AsBuilt.model
  private val menu = model.menu.get
  private val m = model.resolved

  /** The page a tab leads to for a viewer, as `controllers.RoundHeader.url` builds it. */
  private def target(tab: MenuTab, viewer: Viewer): PageId = tab match {
    case MenuTab.Rules      => AsBuilt.Rules
    case MenuTab.Files      => AsBuilt.Review
    case MenuTab.Jurors     => AsBuilt.Jurors
    case MenuTab.Statistics => AsBuilt.Stat
  }

  private def menuControls(page: PageId) = m.page(page).toSeq.flatMap(_.controls).filter(_.shown.fromMenu)

  "the live model's round menu" should {

    "be on the four tabs' pages: Statistics, File rules (one page since design D's step 5), Matching files and Jurors and voting, and on the page of a tab, a preview (Disqualified files and a list's lines are Matching files' tabs since design D's step 4, parts 2 and 3; Edit source and filters is File rules' Which files since step 5, part 2); not on the new-round form, whose header has no link and no button" in {
      (menu.pages must_== Set(AsBuilt.Stat, AsBuilt.Rules, AsBuilt.Review, AsBuilt.Jurors,
        AsBuilt.Preview)) and (menuControls(AsBuilt.Add) must beEmpty) and
        // the pages no origin names (controllers.RoundHeader's origin none)
        (menu.noOrigin must_== Set(AsBuilt.Preview))
    }

    "link a tab's page exactly where RoundMenuRule has the tab open, on every page that shows it" in {
      val differences = for {
        page <- menu.pages.toSeq
        phase <- Phase.all
        viewer <- Viewer.all
        p = m.page(page).get
        if p.viewers(viewer) && p.phases(phase)
        listed = menuControls(page).collect {
          case l: Link if l.shown.viewers.exists(_(viewer)) && l.shown.phases.exists(_(phase)) => l.to
        }.toSet
        walked = m.walked(phase) && m.walkedBy(viewer)
        rule = RoundMenuRule.of(phase, viewer).getOrElse(Nil).collect {
          case (tab, TabState.Open) if target(tab, viewer) != page => target(tab, viewer)
        }.toSet
        expected = if (walked) rule else Set.empty[PageId]
        if listed != expected
      } yield s"${page.id}, ${phase.id}, ${viewer.id}: the model links ${listed.map(_.id)}, the rule ${expected.map(_.id)}"
      differences must beEmpty
    }

    "have each tab's link named menu-<page>, with the tab's words" in {
      val links = menuControls(AsBuilt.Stat).collect { case l: Link => l }
      def on(page: PageId) = menuControls(page).collect { case l: Link => l.id -> l.label.key }.toSet
      // on File rules, the other tabs; on Matching files and Jurors and voting every other tab; on a page of a tab (the
      // source edit, a preview) every tab, its own a link to the tab's page
      (on(AsBuilt.Rules) must_== Set("menu-review" -> "round.tab.files", "menu-jurors" -> "round.tab.jurors",
        "menu-stat" -> "statistics")) and
        (on(AsBuilt.Review) must_== Set("menu-rules" -> "round.tab.rules", "menu-jurors" -> "round.tab.jurors",
          "menu-stat" -> "statistics")) and
        (on(AsBuilt.Jurors) must_== Set("menu-rules" -> "round.tab.rules", "menu-review" -> "round.tab.files",
          "menu-stat" -> "statistics")) and
        (on(AsBuilt.Preview) must_== Set("menu-rules" -> "round.tab.rules", "menu-review" -> "round.tab.files",
          "menu-jurors" -> "round.tab.jurors", "menu-stat" -> "statistics")) and
        (links.map(l => l.id -> l.label.key).toSet must_== Set("menu-rules" -> "round.tab.rules",
          "menu-review" -> "round.tab.files", "menu-jurors" -> "round.tab.jurors")) and
        // not by seeing nothing: the admin's and the organizer's tabs while open
        (links.filter(_.shown.phases.exists(_(Phase.Open))).map(l => l.to -> l.shown.viewers.get).toSet must_==
          Set(AsBuilt.Rules -> Set[Viewer](Viewer.Admin, Viewer.Organizer),
            AsBuilt.Review -> Set[Viewer](Viewer.Admin, Viewer.Organizer), AsBuilt.Jurors -> Set[Viewer](Viewer.Admin)))
    }

    "carry the filter to every tab and no origin, File rules included since it is a tab (question B7 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md), from every page that shows the menu" in {
      val carried = menu.pages.toSeq.flatMap(menuControls).collect { case l: Link => l.to -> l.carries }.toSet
      (carried.map(_._2) must_== Set(Carries.Filter)) and (carried.map(_._1) must contain(AsBuilt.Rules))
    }

    "on the Rounds page, give each round a menu of the same tabs as links, a click after its button, and a name that leads where flow.RoundMenuRule.nameTab says, for every phase and viewer the model lists links for (design D, step 6)" in {
      val rounds = m.page(AsBuilt.Rounds).get
      def links(prefix: String) = rounds.controls.collect { case l: Link if l.id.startsWith(prefix) => l }
      val differences = for {
        phase <- Phase.all
        viewer <- Viewer.all
        if m.walked(phase) && m.walkedBy(viewer) && rounds.viewers(viewer)
        seen = (l: Link) => l.shown.viewers.exists(_(viewer)) && l.shown.phases.exists(_(phase))
        listed = links("round-tab-").filter(seen).map(_.to).toSet
        rule = RoundMenuRule.of(phase, viewer).getOrElse(Nil).collect { case (tab, TabState.Open) =>
          target(tab, viewer)
        }.toSet
        named = links("round-name-link").filter(seen).map(_.to)
        want = RoundMenuRule.nameTab(phase, viewer).map(target(_, viewer)).toSeq
        if listed != rule || named != want
      } yield s"${phase.id}, ${viewer.id}: the menu ${listed.map(_.id)}, the rule ${rule.map(_.id)}; the name ${named.map(_.id)}, the rule ${want.map(_.id)}"
      (differences must beEmpty) and
        (links("round-tab-").map(_.after) must contain(be_==(Option("round-tabs-menu"))).forall) and
        (links("round-tab-").size must_== 4) and
        (rounds.controls.collect { case s: Stay => s.id } must contain("round-tabs-menu")) and
        ((links("round-tab-") ++ links("round-name-link")).map(l => (l.carries, l.shown.built)).toSet must_== Set(
          (Carries.Filter, true)))
    }

    "show the header's buttons where the header shows them: Start or Stop to those who administer the round once it is given out, release and abandon to root where RoundActions offers them; landing on the page they are pressed on; none on a page no origin names" in {
      foreach((menu.pages -- menu.noOrigin).toSeq)(page => buttonsOn(page)) and
        foreach(menu.noOrigin.toSeq)(page =>
          menuControls(page).collect { case b: Button => b.id } aka page.id must beEmpty)
    }
  }

  /** The header's buttons on `page` against where the header shows them. */
  private def buttonsOn(page: PageId) = {
    val buttons = menuControls(page).collect { case b: Button => b.id -> b }.toMap
    def shown(id: String, phase: Phase, viewer: Viewer) =
      buttons(id).shown.viewers.exists(_(viewer)) && buttons(id).shown.phases.exists(_(phase))
    val acting = Set[Viewer](Viewer.Admin, Viewer.Root)
    val differences = for {
      phase <- Phase.all
      viewer <- Viewer.all
      (id, expected) <- Seq(
        "round-start-stop" -> (acting(viewer) && (Phase.givenOut ++ Phase.held)(phase)),
        "round-release-freeze" -> (RoundActions.of(phase, viewer, RoundActions.showing("round-release-freeze"))(
          "round-release-freeze") == Availability.Offered),
        "round-job-abandon" -> (RoundActions.of(phase, viewer, RoundActions.showing("round-job-abandon"))(
          "round-job-abandon") == Availability.Offered))
      if shown(id, phase, viewer) != expected
    } yield s"$id, ${phase.id}, ${viewer.id}: shown ${shown(id, phase, viewer)}, the header ${expected}"
    (buttons.keySet must_== Set("round-start-stop", "round-release-freeze", "round-job-abandon")) and
      (differences must beEmpty) and
      (buttons.values.map(b => (b.done, b.refused)).toSet must_== Set((Landing.On(page), Landing.On(page))))
  }
}
