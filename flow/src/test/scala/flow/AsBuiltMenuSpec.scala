package flow

import org.specs2.mutable.Specification
import models.AsBuilt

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
  private val menu  = model.menu.get
  private val m     = model.resolved

  /** The page a tab leads to for a viewer, as `controllers.RoundHeader.url` builds it. */
  private def target(tab: MenuTab, viewer: Viewer): PageId = tab match {
    case MenuTab.Rules      => if (viewer == Viewer.Admin || viewer == Viewer.Root) AsBuilt.Form else AsBuilt.Info
    case MenuTab.Files      => AsBuilt.Review
    case MenuTab.Jurors     => AsBuilt.Jurors
    case MenuTab.Statistics => AsBuilt.Stat
  }

  private def menuControls(page: PageId) = m.page(page).toSeq.flatMap(_.controls).filter(_.shown.fromMenu)

  "the live model's round menu" should {

    "be on the four tabs' pages: Statistics, the round form, Matching files and Jurors and voting, and on the pages of a tab: Round info, Edit source and filters and a preview (Disqualified files and a list's lines are Matching files' tabs since design D's step 4, parts 2 and 3); not on the new-round form, whose header has no link and no button" in {
      (menu.pages must_== Set(AsBuilt.Stat, AsBuilt.Form, AsBuilt.Review, AsBuilt.Jurors, AsBuilt.Info,
        AsBuilt.SourceEdit, AsBuilt.Preview)) and (menuControls(AsBuilt.Add) must beEmpty) and
        // the pages no origin names (controllers.RoundHeader's origin none): Round info has one
        (menu.noOrigin must_== Set(AsBuilt.SourceEdit, AsBuilt.Preview))
    }

    "link a tab's page exactly where RoundMenuRule has the tab open, on every page that shows it" in {
      val differences = for {
        page   <- menu.pages.toSeq
        phase  <- Phase.all
        viewer <- Viewer.all
        p       = m.page(page).get
        if p.viewers(viewer) && p.phases(phase)
        listed  = menuControls(page).collect {
                    case l: Link if l.shown.viewers.exists(_(viewer)) && l.shown.phases.exists(_(phase)) => l.to
                  }.toSet
        walked  = m.walked(phase) && m.walkedBy(viewer)
        rule    = RoundMenuRule.of(phase, viewer).toSeq.flatten.collect {
                    case (tab, TabState.Open) if target(tab, viewer) != page => target(tab, viewer)
                  }.toSet
        expected = if (walked) rule else Set.empty[PageId]
        if listed != expected
      } yield s"${page.id}, ${phase.id}, ${viewer.id}: the model links ${listed.map(_.id)}, the rule ${expected.map(_.id)}"
      differences must beEmpty
    }

    "have each tab's link named menu-<page>, with the tab's words" in {
      val links = menuControls(AsBuilt.Stat).collect { case l: Link => l }
      // on the round form (admin and root's File rules), the other tabs: Round info is an organizer's, who has no form
      val onForm = menuControls(AsBuilt.Form).collect { case l: Link => l.id -> l.label.key }.toSet
      // on Matching files, every other tab; on Jurors and voting (admin and root's), all but an organizer's Round info
      val onReview = menuControls(AsBuilt.Review).collect { case l: Link => l.id -> l.label.key }.toSet
      val onJurors = menuControls(AsBuilt.Jurors).collect { case l: Link => l.id -> l.label.key }.toSet
      // on Round info, every tab but an organizer's File rules, which is Round info itself (text); on a page of
      // Matching files (a preview opened from it), every tab, Matching files a link to the review page
      val onInfo      = menuControls(AsBuilt.Info).collect { case l: Link => l.id -> l.label.key }.toSet
      val onPreview   = menuControls(AsBuilt.Preview).collect { case l: Link => l.id -> l.label.key }.toSet
      (onForm must_== Set("menu-review" -> "round.tab.files", "menu-jurors" -> "round.tab.jurors", "menu-stat" -> "statistics")) and
      (onReview must_== Set("menu-form" -> "round.tab.rules", "menu-info" -> "round.tab.rules", "menu-jurors" -> "round.tab.jurors",
        "menu-stat" -> "statistics")) and
      (onJurors must_== Set("menu-form" -> "round.tab.rules", "menu-review" -> "round.tab.files", "menu-stat" -> "statistics")) and
      (onInfo must_== Set("menu-form" -> "round.tab.rules", "menu-review" -> "round.tab.files", "menu-jurors" -> "round.tab.jurors",
        "menu-stat" -> "statistics")) and
      (onPreview must_== Set("menu-form" -> "round.tab.rules", "menu-info" -> "round.tab.rules", "menu-review" -> "round.tab.files",
        "menu-jurors" -> "round.tab.jurors", "menu-stat" -> "statistics")) and
      (links.map(l => l.id -> l.label.key).toSet must_== Set("menu-form" -> "round.tab.rules", "menu-info" -> "round.tab.rules",
        "menu-review" -> "round.tab.files", "menu-jurors" -> "round.tab.jurors")) and
        // not by seeing nothing: the admin's and the organizer's tabs while open
        (links.filter(_.shown.phases.exists(_(Phase.Open))).map(l => l.to -> l.shown.viewers.get).toSet must_==
          Set(AsBuilt.Form -> Set[Viewer](Viewer.Admin), AsBuilt.Info -> Set[Viewer](Viewer.Organizer),
            AsBuilt.Review -> Set[Viewer](Viewer.Admin, Viewer.Organizer), AsBuilt.Jurors -> Set[Viewer](Viewer.Admin)))
    }

    "carry the page it is on to the round form, as the links it replaced did (its Back returns there), but from a page no origin names another page (its own origin, or its tab's page), and the filter to the other tabs" in {
      val carried = menu.pages.toSeq.flatMap(menuControls).collect { case l: Link => l.to -> l.carries }.toSet
      def toForm(pages: Set[PageId]) =
        pages.toSeq.flatMap(menuControls).collect { case l: Link if l.to == AsBuilt.Form => l.carries }.toSet
      (toForm(menu.pages -- menu.noOrigin) must_== Set(Carries.OriginAndFilter)) and
        (toForm(menu.noOrigin) must_== Set(Carries.PassAndFilter)) and
        (carried.filter(_._1 == AsBuilt.Info) must_== Set(AsBuilt.Info -> Carries.Filter)) and
        (carried.filter(_._1 == AsBuilt.Jurors) must_== Set(AsBuilt.Jurors -> Carries.Filter))
    }

    "show the header's buttons where the header shows them: Start or Stop to those who administer the round once it is given out, release and abandon to root where RoundActions offers them; landing on the page they are pressed on; none on a page no origin names" in {
      foreach((menu.pages -- menu.noOrigin).toSeq)(page => buttonsOn(page)) and
        foreach(menu.noOrigin.toSeq)(page => menuControls(page).collect { case b: Button => b.id } aka page.id must beEmpty)
    }
  }

  /** The header's buttons on `page` against where the header shows them. */
  private def buttonsOn(page: PageId) = {
    val buttons = menuControls(page).collect { case b: Button => b.id -> b }.toMap
    def shown(id: String, phase: Phase, viewer: Viewer) =
      buttons(id).shown.viewers.exists(_(viewer)) && buttons(id).shown.phases.exists(_(phase))
    val acting = Set[Viewer](Viewer.Admin, Viewer.Root)
    val differences = for {
      phase  <- Phase.all
      viewer <- Viewer.all
      (id, expected) <- Seq(
        "round-start-stop"     -> (acting(viewer) && (Phase.givenOut ++ Phase.held)(phase)),
        "round-release-freeze" -> (RoundActions.of(phase, viewer, RoundActions.showing("round-release-freeze"))("round-release-freeze") == Availability.Offered),
        "round-job-abandon"    -> (RoundActions.of(phase, viewer, RoundActions.showing("round-job-abandon"))("round-job-abandon") == Availability.Offered))
      if shown(id, phase, viewer) != expected
    } yield s"$id, ${phase.id}, ${viewer.id}: shown ${shown(id, phase, viewer)}, the header ${expected}"
    (buttons.keySet must_== Set("round-start-stop", "round-release-freeze", "round-job-abandon")) and
      (differences must beEmpty) and
      (buttons.values.map(b => (b.done, b.refused)).toSet must_== Set((Landing.On(page), Landing.On(page))))
  }
}
