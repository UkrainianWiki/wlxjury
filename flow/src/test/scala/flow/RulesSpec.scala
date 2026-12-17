package flow

import Fixtures._
import org.specs2.mutable.Specification

class RulesSpec extends Specification {

  private val real = new Texts(Texts.parse(read("conf/messages.en")))

  private def expected(file: String) =
    read(s"flow/src/test/resources/flow/$file").split("\n").toSeq.filter(_.nonEmpty).filterNot(_.startsWith("V")).sorted

  private def lines(model: FlowModel) = Rules.check(model, real).map(_.line).sorted

  /** The pages of `rule`'s findings on the small model after `change`. */
  private def broken(rule: String)(change: FlowModel => FlowModel): Seq[String] =
    Rules.check(change(small), texts).filter(_.rule == rule).map(_.page)

  private def onPage(id: PageId)(change: Page => Page)(model: FlowModel) =
    model.copy(pages = model.pages.map(p => if (p.id == id) change(p) else p))

  private def withControls(id: PageId)(controls: Seq[Control] => Seq[Control]) =
    onPage(id)(p => p.copy(controls = controls(p.controls))) _

  /** B2's findings on the small model with two pages more, open to an admin and an organizer: src opens dst, shown
    * as `in` says, and dst, with no Back, links back to src, shown as `back` says.
    */
  private def b2(in: Shown, back: Shown, everyone: Boolean = false): Seq[Finding] =
    b2Links(Seq(Link("to-dst", Label("files"), PageId("dst"), shown = in)), Some(back), everyone)

  /** B2's findings as [[b2]]'s, src opening dst by `in` and dst linking back as `back` says (None: no link back);
    * `everyone`: both pages open to every viewer in every phase, so that only the model's walked viewers and phases
    * narrow what a link asks.
    */
  private def b2Links(in: Seq[Link], back: Option[Shown], everyone: Boolean = false): Seq[Finding] = {
    val (src, dst) = (PageId("src"), PageId("dst"))
    val viewers = if (everyone) Viewer.all.toSet else Set[Viewer](Viewer.Admin, Viewer.Organizer)
    def page(id: PageId, name: String, controls: Seq[Control]) =
      if (everyone) Page(id, name, s"Rounds.${id.id}", viewers = viewers, phases = Phase.all.toSet, controls = controls)
      else Page(id, name, s"Rounds.${id.id}", viewers = viewers, controls = controls)
    val pages =
      Seq(page(src, "list", in), page(dst, "files", back.toSeq.map(b => Link("to-src", Label("list"), src, shown = b))))
    Rules.check(small.copy(pages = small.pages ++ pages), texts).filter(_.rule == "B2")
  }

  "the rules" should {
    "be the pilot's twelve, in its order, and the two of the buttons" in {
      Rules.titles.map(_._1) must_== Seq("N1", "N2", "N3", "T1", "F1", "B1", "B2", "D1", "A1", "R1", "S1", "P1", "O1",
        "O2")
    }
    "give on today's pages the pilot's findings, and the buttons the pages show where they would be refused" in {
      lines(models.AsBuilt.model) must_== expected("round-pages.findings.tsv")
    }
    "give the pilot's findings on design D: none, and four accepted (Matching files' Next beside its menu; the Rounds row's next step beside its menu of tabs, three); no button shown where it would not be done" in {
      val found = Rules.check(models.DesignD.model, real)
      found.map(_.line).sorted must_== expected("round-pages.variant-d.findings.tsv")
      found.filter(_.accepted.isEmpty) must beEmpty
      found.size must_== 4
    }
    "find nothing on a model that keeps them" in {
      Rules.check(small, texts) must beEmpty
    }
    "write a finding as one line of four fields" in {
      Finding("N1", "list", "words", None).line must_== "N1\tlist\t-\twords"
      Finding("D1", "list", "words", Some("why")).line must_== "D1\tlist\twhy\twords"
    }
  }

  "each rule" should {
    "N1: name a link that says another name than its page's" in {
      broken("N1")(withControls(List)(_ :+ Link("other", Label("save"), Files2, Carries.Filter,
        variant = Some("other")))) must_== Seq("list")
    }
    "N2: name a way back that doesn't say its page's name" in {
      broken("N2")(onPage(Form)(_.copy(backText = Some("Back to the settings")))) must_== Seq("form")
    }
    "N3: name words that are a link here and a button there" in {
      broken("N3")(withControls(List)(_ :+ Link("stop-link", Label("stop"), Files2, Carries.Filter,
        variant = Some("other")))) must_== Seq("files")
    }
    "T1: name a new tab to a page that is no reference" in {
      broken("T1")(withControls(List)(_.map {
        case l: Link if l.id == "open-files" => l.copy(newTab = true)
        case other                           => other
      })) must_== Seq("list")
    }
    "F1: name a link that drops the filter between two pages that take it" in {
      broken("F1")(withControls(List)(_.map {
        case l: Link if l.id == "open-files" => l.copy(carries = Carries.Nothing)
        case other                           => other
      })) must_== Seq("list")
    }
    "B1: name a link into a page with a Back that doesn't say where from" in {
      val form = onPage(Form)(p =>
        p.copy(takesOrigin = true, defaultBack = Some(Files2),
          controls = p.controls :+ Back("cancel", Label("back")))) _
      broken("B1")(form) must_== Seq("list")
    }
    "B1: name a page that takes an origin and has no Back" in {
      val form = onPage(Form)(_.copy(takesOrigin = true, defaultBack = Some(List))) _
      broken("B1")(form) must contain("form")
    }
    "B1: name that page alone, not the links into it: it has no Back to send anywhere (a link with no way back is B2's)" in {
      val form = onPage(Form)(_.copy(takesOrigin = true, defaultBack = Some(Files2))) _
      broken("B1")(form) must_== Seq("form")
    }
    "B2: name a page with no Back and no link to a page that opens it" in {
      // the form links the list, the list no longer the form; the list also opens the files page, which has no
      // link back to it either
      val model = withControls(Form)(_ :+ Link("to-list", Label("list"), List, Carries.Filter)) andThen
        withControls(List)(_.filterNot(_.id == "open-form")) andThen onPage(List)(_.copy(inTopMenu = false))
      broken("B2")(model) must_== Seq("files", "list")
    }
    "B2: name a page that takes an origin but has no Back, opened from a page it has no link back to" in {
      // the list, out of the top menu, opens the form, which takes an origin with no Back to use it and links no list
      // (and the files page, as above)
      val form = onPage(Form)(_.copy(takesOrigin = true, defaultBack = Some(Files2))) _
      val list = onPage(List)(_.copy(inTopMenu = false)) _
      val model = form andThen list
      broken("B2")(model) must_== Seq("files", "form")
    }
    "B2: name the viewers left without a link back, where another viewer has one" in {
      // an admin and an organizer open dst from src; only the organizer has a link back
      val found = b2(Shown(), Shown(viewers = Some(Set(Viewer.Organizer))))
      found.map(_.page) must_== Seq("dst")
      found.map(_.text) must_== Seq("""opened from "Rounds" ("Round files"), it has no link back there (for admin)""")
    }
    "B2: find nothing where every viewer the link is shown to has a link back" in {
      b2(Shown(), Shown(viewers = Some(Set(Viewer.Admin, Viewer.Organizer)))) must beEmpty
      b2(Shown(), Shown()) must beEmpty
    }
    "B2: name the phases left without a link back, where it is there in others" in {
      val found =
        b2(Shown(phases = Some(Set[Phase](Phase.Ready, Phase.Open))), Shown(phases = Some(Set[Phase](Phase.Ready))))
      found.map(_.text) must_==
        Seq("""opened from "Rounds" ("Round files"), it has no link back there (for admin, organizer while the round is open)""")
    }
    "B2: name the viewers who lack it in all phases apart from those who lack it in some" in {
      val found = b2(Shown(phases = Some(Set[Phase](Phase.Ready, Phase.Open))),
        Shown(viewers = Some(Set(Viewer.Organizer)), phases = Some(Set[Phase](Phase.Ready))))
      found.map(_.text) must_== Seq("""opened from "Rounds" ("Round files"), it has no link back there """ +
        "(for admin; for organizer while the round is open)")
    }
    "B2: ask a link back only of the viewers and phases the model walks" in {
      // root and the phases of a round being created are not walked: a link shown to them asks nothing of them
      // (both pages open to every viewer in every phase: only the walked viewers and phases leave root and the phases
      // of a round being created out, not the pages' own viewers and phases)
      val wide = Shown(viewers = Some(Set(Viewer.Admin, Viewer.Root)), phases = Some(Phase.all.toSet))
      val back = Shown(viewers = Some(Set(Viewer.Admin)), phases = Some(Phase.all.toSet.filter(small.walked)))
      b2(wide, back, everyone = true) must beEmpty
    }
    "B2: accept a pair's finding only if every link left without a way back is accepted [fix round 1, M1]" in {
      // two links from src to dst, one shown to an admin, one to an organizer, and no link back: one finding for both
      def link(id: String, viewer: Viewer, accept: Option[String]) =
        Link(id, Label("files"), PageId("dst"), shown = Shown(viewers = Some(Set(viewer)), accept = accept))
      val one = b2Links(Seq(link("x", Viewer.Admin, Some("why x")), link("y", Viewer.Organizer, None)), None)
      val both = b2Links(Seq(link("x", Viewer.Admin, Some("why x")), link("y", Viewer.Organizer, Some("why y"))), None)
      (one.map(_.page) must_== Seq("dst")) and (one.map(_.accepted) must_== Seq(None)) and
        (both.map(_.accepted) must_== Seq(Some("why x")))
    }
    "B2: ask no link back for a viewer the link's own page is not open to [review of #344]" in {
      // src is open to an admin only; its link also names an organizer, who never sees src; dst links back for the admin
      val (src, dst) = (PageId("src"), PageId("dst"))
      val both = Set[Viewer](Viewer.Admin, Viewer.Organizer)
      val pages = Seq(
        Page(src, "list", "Rounds.src", viewers = Set[Viewer](Viewer.Admin),
          controls = Seq(Link("to-dst", Label("files"), dst, shown = Shown(viewers = Some(both))))),
        Page(dst, "files", "Rounds.dst", viewers = both,
          controls = Seq(Link("to-src", Label("list"), src, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)))))))
      Rules.check(small.copy(pages = small.pages ++ pages), texts).filter(_.rule == "B2") must beEmpty
    }
    "D1: name two links of one page to one target" in {
      broken("D1")(withControls(List)(_ :+ Link("again", Label("step.2"), Files2, Carries.Filter))) must_== Seq("list")
    }
    "A1: name a link to a page that has nothing to do in that phase" in {
      broken("A1")(onPage(Form)(_.copy(phases = Phase.givenOut))) must_== Seq("list")
    }
    "R1: name a page no path leads to" in {
      val lonely = Page(PageId("lonely"), "list", "Rounds.lonely", viewers = Set(Viewer.Admin))
      broken("R1")(m => m.copy(pages = m.pages :+ lonely)) must_== Seq("lonely")
    }
    "R1: name a dead end" in {
      val end = Page(PageId("end"), "list", "Rounds.end", viewers = Set(Viewer.Admin))
      val model = (m: FlowModel) =>
        withControls(List)(_ :+ Link("to-end", Label("list", generic = true), PageId("end")))(
          m.copy(pages = m.pages :+ end))
      Rules.check(model(small), texts).filter(f => f.rule == "R1" && f.page == "end").map(_.text) must_==
        Seq("a dead end for admin while the round is matching or nofiles or unfinished or ready or open or stopped")
    }
    "R1: walk only the phases the model says its links are for" in {
      val wide = onPage(Form)(_.copy(phases = Phase.all.toSet)) _
      Rules.check(wide(small), texts).filter(_.rule == "R1") must beEmpty
      Rules.check(wide(small).copy(walked = Phase.all.toSet), texts).filter(_.rule == "R1").map(_.page) must_== Seq(
        "form")
    }
    "R1: walk only for the viewers the model says its links are for" in {
      val lonely = Page(PageId("lonely"), "list", "Rounds.lonely", viewers = Set(Viewer.Root))
      val model = small.copy(pages = small.pages :+ lonely)
      Rules.check(model, texts).filter(_.rule == "R1") must beEmpty
      Rules.check(model.copy(walkedBy = Viewer.all.toSet), texts).filter(_.rule == "R1").map(_.page) must_== Seq(
        "lonely")
    }
    "O1: name a button shown where its action would be refused, by whom, when and why" in {
      // a juror's pause on a page open in every phase, to everyone who opens it
      val pause = Button("round-juror-pause", Label("save", generic = true), "Rounds.pause", Landing.On(Form),
        Landing.On(Form), Carries.Filter)
      val everywhere = onPage(Form)(p =>
        p.copy(viewers = Set(Viewer.Admin, Viewer.Root), phases = Phase.all.toSet, controls = Seq(pause))) _
      val found = Rules.check(everywhere(small), texts).filter(_.rule == "O1")
      found.map(_.page).distinct must_== Seq("form")
      found.map(_.text) must contain(
        "\"Save\" is shown to admin, root while the round is held_open or held_stopped, where it would be refused (round.juror.busy)")
      found.map(_.text).filter(_.contains("where it is not theirs, or there is nothing to do")) must haveSize(1)
    }
    "O1: find nothing for a button shown exactly where its action would be done, nor for one that is no round's action" in {
      val free = Set[Phase](Phase.Open, Phase.Stopped, Phase.FrozenForOther, Phase.LeftFrozen)
      val pause = Button("round-juror-pause", Label("save", generic = true), "Rounds.pause", Landing.On(Form),
        Landing.On(Form), Carries.Filter,
        shown = Shown(viewers = Some(Set(Viewer.Admin, Viewer.Root)), phases = Some(free)))
      val wide = onPage(Form)(p =>
        p.copy(viewers = Set(Viewer.Admin, Viewer.Root), phases = Phase.all.toSet, controls = Seq(pause))) _
      Rules.check(wide(small), texts).filter(_.rule.startsWith("O")) must beEmpty
      Rules.check(small, texts).filter(_.rule.startsWith("O")) must beEmpty
    }
    "O1: take the reason a row accepts it with" in {
      val pause = Button("round-juror-pause", Label("save", generic = true), "Rounds.pause", Landing.On(Form),
        Landing.On(Form), Carries.Filter,
        shown = Shown(accept = Some("the page says why above it")))
      val model = onPage(Form)(p => p.copy(phases = Phase.all.toSet, controls = Seq(pause))) _
      Rules.check(model(small), texts).filter(_.rule == "O1").map(_.accepted).distinct must_== Seq(
        Some("the page says why above it"))
    }
    "O2: name an action that would be done where no page shows its button" in {
      val pause = Button("round-juror-pause", Label("save", generic = true), "Rounds.pause", Landing.On(Form),
        Landing.On(Form), Carries.Filter,
        shown = Shown(phases = Some(Set[Phase](Phase.Open))))
      val model = onPage(Form)(p => p.copy(phases = Phase.all.toSet, controls = Seq(pause))) _
      val found = Rules.check(model(small), texts).filter(_.rule == "O2")
      found.map(_.page) must_== Seq("form", "form")
      found.map(_.text) must contain(
        "\"Save\" would be done for admin while the round is stopped or frozen_for_other or left_frozen, and no page shows it")
      found.map(_.text) must contain(
        "\"Save\" would be done for root while the round is open or stopped or frozen_for_other or left_frozen, and no page shows it")
    }
    "S1: name a page of a round being set up with no link to its next step" in {
      val model = ((m: FlowModel) => m.copy(next = Map(Phase.Ready -> Form))) andThen
        withControls(List)(_.filterNot(_.id == "open-form"))
      broken("S1")(model) must_== Seq("list")
    }
  }
}
