package flow

import Fixtures._
import org.specs2.mutable.Specification

import java.nio.file.Paths

class ReportSpec extends Specification {

  private val texts = new Texts(Texts.parse(read("conf/messages.en")))
  private val scan = ViewScan.scan(Paths.get("web/app/views"))

  private def report(name: String, model: FlowModel): String = {
    val findings = Rules.check(model, texts) ++ ViewScan.check(model, scan)
    Report.markdown(model, name, texts, findings, Stats.of(model, texts, findings))
  }

  private def count(text: String, part: String) = text.sliding(part.length).count(_ == part)

  "the models the tool knows" should {
    "be today's pages and design D, by the names of their reports" in {
      FlowTool.models.map(_._1) must_== Seq("round-pages", "round-pages.variant-d")
    }
  }

  "a report" should {
    "draw the pilot's three diagrams" in {
      FlowTool.models.map { case (name, model) => count(report(name, model), "```mermaid") } must_== Seq(3, 3)
    }
    "say each rule's result: sixteen for the pages as built, fourteen for a design" in {
      FlowTool.models.map { case (name, model) =>
        report(name, model).split("\n").count(_.matches("""\*\*[A-Z]\d .*:\*\* .*"""))
      } must_== Seq(16, 14)
    }
    "have a section for each page of the round, with one row per control of its own" in {
      FlowTool.models.map { case (name, model) =>
        val text = report(name, model)
        val pages = model.pages.filterNot(_.external)
        val rows = text.split("\n").count(l =>
          l.startsWith("| ") && !l.startsWith("| Control") && !l.startsWith("| *the round menu*"))
        pages.forall(p => text.contains(s"(`${p.id.id}`)")) -> (rows == pages.map(_.controls.size).sum)
      } must_== Seq(true -> true, true -> true)
    }
    "be the one written beside the plans: a model changed is rendered again" in {
      FlowTool.models.map { case (name, model) =>
        read(s"docs/plans/flow-model/$name.md") == report(name, model)
      } must_== Seq(true, true)
    }
  }

  "a report's rows" should {
    val wide = small.copy(pages = small.pages.map(p =>
      if (p.id == List) p.copy(viewers = p.viewers + Viewer.Root, phases = Phase.all.toSet) else p))
    val text = Report.markdown(wide, "small", Fixtures.texts, Nil, Stats.of(wide, Fixtures.texts, Nil))
    "say who sees a control and when only where that differs from what its page gives it" in {
      text must contain("""| Round files | → "Round files" | filter |  |""")
      text must contain("admin, root; takes the filter")
    }
    "say to whom and when the round menu's button is shown" in {
      text must contain("- the button Stop (admin; given)")
    }
    "say whom and which phases the links are listed for" in {
      text must contain(
        "are listed for admin, organizer while the round is matching, nofiles, unfinished, ready, open, stopped;")
    }
    "draw a Back to the page that opened it only on a page that has a Back, not on one that only takes an origin" in {
      def drawn(back: Boolean) = {
        val model = wide.copy(pages = wide.pages.map(p =>
          if (p.id == Form) p.copy(takesOrigin = true, defaultBack = Some(List),
            controls = if (back) p.controls :+ Back("cancel", Label("back")) else p.controls)
          else p))
        val text = Report.markdown(model, "small", Fixtures.texts, Nil, Stats.of(model, Fixtures.texts, Nil))
        (text.contains("↩ Back to the page that opened it"), text.contains("Back to the page that opened it, else"))
      }
      (drawn(back = true) === ((true, true))) and (drawn(back = false) === ((false, false)))
    }
  }

  "the walker's page" should {
    "have the model in place of the template's mark" in {
      val page = Walker.page(small, Fixtures.texts, Nil, "x /*MODEL*/null y")
      page must startWith("x {")
      page must endWith("} y")
      page must contain("\"list\":")
      page must contain("\"findings\":[")
    }
    "keep a closing tag in a model's words from ending the script" in {
      val model = small.copy(pages = small.pages.map(p =>
        if (p.id == List)
          p.copy(controls = Seq(Link("x", Label("files", text = Some("</script>")), Files2, Carries.Filter)))
        else p))
      val page = Walker.page(model, Fixtures.texts, Nil, "/*MODEL*/null")
      page must contain("""<\/script>""")
      page must not(contain("</script>"))
    }
  }
}
