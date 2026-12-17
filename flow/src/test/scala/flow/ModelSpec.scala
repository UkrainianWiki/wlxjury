package flow

import Fixtures._
import org.specs2.mutable.Specification

class ModelSpec extends Specification {

  private val resolved = small.resolved
  private def page(id: PageId) = resolved.page(id).get

  "a resolved model" should {
    "give a control its page's viewers and phases when it has none of its own" in {
      val save = page(Form).controls.find(_.id == "save").get
      save.shown.viewers must_== Some(Set[Viewer](Viewer.Admin))
      save.shown.phases must_== Some(Phase.pilot)
    }
    "keep a control's own viewers and phases" in {
      val model = small.copy(pages = small.pages.map(p =>
        if (p.id == Form) p.copy(controls = Seq(Back("cancel", Label("back"), Shown(phases = Some(Phase.setup)))))
        else p))
      model.resolved.page(Form).get.controls.find(_.id == "cancel").get.shown.phases must_== Some(Phase.setup)
    }
    "give a control its page's first view when it names none" in {
      page(Files2).controls.find(_.id == "tabs").get.shown.view must beSome("files")
    }
    "put the menu's links to the other pages first on each menu page" in {
      page(Form).controls.take(2).map(_.id) must_== Seq("menu-files", "menu-files")
      page(Files2).controls.head.id must_== "menu-form"
      page(List).controls.map(_.id) must_== Seq("open-files", "open-form")
    }
    "name a menu link by its step while the round is set up, by its page after" in {
      val links = page(Form).controls.collect { case l: Link if l.shown.fromMenu => l }
      links.map(l => l.label.key -> l.shown.phases.get) must_== Seq(
        "files" -> Phase.givenOut, "step.2" -> Phase.setup)
    }
    "show a menu link only to those who may open both pages" in {
      page(Files2).controls.find(_.id == "menu-form").get.shown.viewers must_== Some(Set[Viewer](Viewer.Admin))
    }
    "carry the filter on a menu link to a page that takes it" in {
      page(Form).controls.collect { case l: Link if l.shown.fromMenu => l.carries }.distinct must_== Seq(Carries.Filter)
    }
    "put the menu's button on each menu page, landing on that page" in {
      val stop = page(Form).controls.collect { case b: Button if b.shown.fromMenu => b }.head
      stop.done must_== Landing.On(Form)
      stop.refused must_== Landing.On(Form)
      stop.shown.phases must_== Some(Phase.givenOut)
      page(Files2).controls.collect { case b: Button if b.shown.fromMenu => b.done } must_== Seq(Landing.On(Files2))
    }
    "keep a link of a widened page within the phases the model walks, and give a button all of its page's" in {
      val wide = small.copy(pages = small.pages.map(p => if (p.id == Form) p.copy(phases = Phase.all.toSet) else p))
      val form = wide.resolved.page(Form).get
      form.controls.collect { case l: Link => l.shown.phases.get }.forall(_.subsetOf(Phase.pilot)) must beTrue
      form.controls.find(_.id == "save").get.shown.phases must_== Some(Phase.all.toSet)
      // walked everywhere, and both pages open everywhere: the menu's link between them is there everywhere
      val everywhere = small.copy(walked = Phase.all.toSet, pages = small.pages.map(_.copy(phases = Phase.all.toSet)))
      everywhere.resolved.page(Form).get.controls.collect {
        case l: Link if l.id == "menu-files" => l.shown.phases.get
      }.reduce(_ ++ _) must_== Phase.all.toSet
    }
    "keep a link of a widened page within the viewers the model walks, and give a button all of its page's" in {
      val wide = small.copy(pages = small.pages.map(p => p.copy(viewers = p.viewers + Viewer.Root)))
      def links(m: FlowModel, id: PageId) = m.resolved.page(id).get.controls.collect { case l: Link =>
        l.shown.viewers.get
      }.distinct
      links(wide, List) must_== Seq(Set[Viewer](Viewer.Admin))
      links(wide, Form) must_== Seq(Set[Viewer](Viewer.Admin)) // the menu's
      wide.resolved.page(Form).get.controls.find(_.id == "save").get.shown.viewers must_== Some(
        Set[Viewer](Viewer.Admin, Viewer.Root))
      links(wide.copy(walkedBy = Viewer.all.toSet), List) must_== Seq(Set[Viewer](Viewer.Admin, Viewer.Root))
      links(wide.copy(walkedBy = Viewer.all.toSet), Form) must_== Seq(Set[Viewer](Viewer.Admin, Viewer.Root))
    }
    "give a menu page no origin names no button, and pass on another page as the way back where a tab would name its own" in {
      val m = small.copy(menu = small.menu.map(menu =>
        menu.copy(
          items = menu.items.map(i => if (i.to == Files2) i.copy(carries = Some(Carries.OriginAndFilter)) else i),
          noOrigin = Set(Form))))
      val form = m.resolved.page(Form).get
      val files = m.resolved.page(Files2).get
      (form.controls.collect { case b: Button if b.shown.fromMenu => b } must beEmpty) and
        (form.controls.collect { case l: Link if l.shown.fromMenu => l.carries }.distinct must_== Seq(
          Carries.PassAndFilter)) and
        // a page with an origin keeps the button
        (files.controls.collect { case b: Button if b.shown.fromMenu => b.id } must_== Seq("stop"))
    }
    "find a page by its id" in {
      resolved.page(List).map(_.name) must beSome("list")
      resolved.page(PageId("nowhere")) must beNone
    }
  }
}
