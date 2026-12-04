package flow

import org.specs2.mutable.Specification
import Fixtures._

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
      errors(withControls(Form, Seq(Button("save", Label("save"), "Rounds.save", Landing.On(Nowhere), Landing.Origin)))) must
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
        Link("go", Label("form"), Form, shown = Shown(phases = Some(Phase.given))))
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
    "name a button whose first click is no control of its page" in {
      val save = Button("save", Label("save"), "Rounds.save", Landing.On(Form), Landing.On(Form), after = Some("edit"))
      errors(withControls(Form, Seq(save))) must contain(allOf(contain("form") and contain("save") and contain("edit")))
    }
  }
}
