package flow

import Fixtures._
import org.specs2.mutable.Specification

class ValidationSpec extends Specification {

  private val Nowhere = PageId("nowhere")

  private def withControls(id: PageId, controls: Seq[Control]) =
    small.copy(pages = small.pages.map(p => if (p.id == id) p.copy(controls = controls) else p))

  private def errors(model: FlowModel) = Validation.errors(model, texts)

  "a model" should {
    "have no error when its rows hold together" in {
      errors(small) must beEmpty
    }
    "name a link to a page it lacks" in {
      errors(withControls(List, Seq(Link("lost", Label("files"), Nowhere)))) must contain(
        allOf(contain("list") and contain("lost") and contain("nowhere")))
    }
    "name a button that lands on a page it lacks" in {
      errors(
        withControls(Form, Seq(Button("save", Label("save"), "Rounds.save", Landing.On(Nowhere), Landing.Origin)))) must
        contain(allOf(contain("form") and contain("save") and contain("nowhere")))
    }
    "name a default Back, an entry, a next step and a menu item that are no pages" in {
      val model = small.copy(
        entry = Map(Viewer.Admin -> Nowhere),
        next = Map(Phase.Ready -> Nowhere),
        menu = small.menu.map(m => m.copy(items = m.items :+ MenuItem(Nowhere, Label("files")))),
        pages = small.pages.map(p => if (p.id == Form) p.copy(defaultBack = Some(Nowhere)) else p))
      errors(model).count(_.contains("nowhere")) must_== 4
    }
    "name a control nobody ever sees" in {
      val hidden = Link("hidden", Label("files"), Files2, shown = Shown(viewers = Some(Set(Viewer.Organizer))))
      errors(withControls(List, Seq(hidden))) must contain(allOf(contain("list") and contain("hidden")))
    }
    "name two controls of one id that show together" in {
      val twice = Seq(Link("go", Label("files"), Files2), Link("go", Label("form"), Form))
      errors(withControls(List, twice)) must contain(allOf(contain("list") and contain("go")))
    }
    "accept two controls of one id that never show together" in {
      val apart = Seq(Link("go", Label("files"), Files2, shown = Shown(phases = Some(Phase.setup))),
        Link("go", Label("form"), Form, shown = Shown(phases = Some(Phase.givenOut))))
      errors(withControls(List, apart)) must beEmpty
    }
    "name a label whose key the messages lack, unless it has its own words" in {
      errors(withControls(List, Seq(Link("named", Label("no.such.key"), Files2)))) must contain(
        allOf(contain("list") and contain("named") and contain("no.such.key")))
      errors(withControls(List, Seq(Link("named", Label("no.such.key", text = Some("Files")), Files2)))) must beEmpty
    }
    "accept Back's label, which has no key" in {
      errors(withControls(Form, Seq(Back("cancel", Label("back"))))) must beEmpty
    }
    "name a page whose name the messages lack, unless it has a title" in {
      def renamed(title: Option[String]) =
        small.copy(pages = small.pages.map(p => if (p.id == List) p.copy(name = "no.such.page", title = title) else p))
      errors(renamed(None)) must contain(allOf(contain("list") and contain("no.such.page")))
      errors(renamed(Some("Rounds"))) must beEmpty
    }
    "name a control whose phases are none of its page's" in {
      val late = Link("late", Label("files"), Files2, shown = Shown(phases = Some(Phase.givenOut)))
      val model = small.copy(pages = small.pages.map(p =>
        if (p.id == List) p.copy(phases = Phase.setup, controls = Seq(late)) else p))
      errors(model) must contain(allOf(contain("list") and contain("late")))
    }
    "name a round menu's link whose words the messages lack" in {
      def menu(item: MenuItem) = small.copy(menu = small.menu.map(m => m.copy(items = m.items.init :+ item)))
      errors(menu(MenuItem(Form, Label("no.such.key")))) must contain(
        allOf(contain("round menu") and contain("form") and contain("no.such.key")))
      errors(menu(MenuItem(Form, Label("form"), setupLabel = Some(Label("no.such.step"))))) must contain(
        allOf(contain("round menu") and contain("form") and contain("no.such.step")))
      errors(menu(MenuItem(Form, Label("no.such.key", text = Some("Edit round"))))) must beEmpty
    }
    "name a round menu's button whose words the messages lack" in {
      val model =
        small.copy(menu = small.menu.map(m => m.copy(buttons = m.buttons.map(_.copy(label = Label("no.such.key"))))))
      errors(model) must contain(allOf(contain("round menu") and contain("stop") and contain("no.such.key")))
    }
    "name a round menu's button that no menu page ever shows" in {
      val nobody = Shown(viewers = Some(Set[Viewer](Viewer.Organizer)), phases = Some(Phase.givenOut))
      val model = small.copy(
        menu = small.menu.map(m => m.copy(buttons = m.buttons.map(_.copy(shown = nobody)))),
        pages = small.pages.map(p => if (p.id == Files2) p.copy(viewers = Set(Viewer.Admin)) else p),
        entry = Map(Viewer.Admin -> List, Viewer.Organizer -> List))
      errors(model) must contain(allOf(contain("round menu") and contain("stop")))
    }
    "name a viewer with no first page" in {
      errors(small.copy(entry = Map(Viewer.Admin -> List))) must contain(allOf(contain("organizer") and contain("entry")))
    }
    "name a page id two pages have" in {
      errors(small.copy(pages = small.pages :+ small.pages.head)) must contain(
        allOf(contain("list") and contain("two pages")))
    }
    "name a link whose own phases reach outside those the model walks; a button's may" in {
      def form(control: Control) = small.copy(pages = small.pages.map(p =>
        if (p.id == Form) p.copy(phases = Phase.all.toSet, controls = Seq(control)) else p))
      val held = Shown(phases = Some(Set[Phase](Phase.Open, Phase.HeldOpen)))
      errors(form(Link("to-files", Label("files"), Files2, Carries.Filter, shown = held))) must contain(
        allOf(contain("form") and contain("to-files") and contain("held_open")))
      errors(form(Button("save", Label("save", generic = true), "Rounds.save", Landing.On(Form), Landing.On(Form),
        Carries.Filter, shown = held))) must beEmpty
    }
    "name a link whose own viewers reach outside those the model walks; a button's may" in {
      def form(control: Control) = small.copy(pages = small.pages.map(p =>
        if (p.id == Form) p.copy(viewers = Set(Viewer.Admin, Viewer.Root), controls = Seq(control)) else p))
      val root = Shown(viewers = Some(Set[Viewer](Viewer.Admin, Viewer.Root)))
      errors(form(Link("to-files", Label("files"), Files2, Carries.Filter, shown = root))) must contain(
        allOf(contain("form") and contain("to-files") and contain("root")))
      errors(form(Button("save", Label("save", generic = true), "Rounds.save", Landing.On(Form), Landing.On(Form),
        Carries.Filter, shown = root))) must beEmpty
    }
    "name a button whose first click is no control of its page" in {
      val save = Button("save", Label("save"), "Rounds.save", Landing.On(Form), Landing.On(Form), after = Some("edit"))
      errors(withControls(Form, Seq(save))) must contain(allOf(contain("form") and contain("save") and contain("edit")))
    }
    "name a link whose first click is no control of its page, and none whose first click is (a menu's button)" in {
      val open = Stay("menu", Label("save", generic = true))
      val link = Link("to-files", Label("files"), Files2, Carries.Filter, after = Some("menu"))
      (errors(withControls(Form, Seq(link))) must contain(
        allOf(contain("form") and contain("to-files") and contain("menu")))) and
        (errors(withControls(Form, Seq(open, link))) must beEmpty)
    }
  }
}
