package flow

import org.specs2.mutable.Specification

/** The round's menu (design D, step 3; docs/plans/2026-12-04-round-pages-d.md §1): which of its four tabs a viewer gets
  * in a phase. One example per row of the rule, over every phase and viewer.
  */
class RoundMenuRuleSpec extends Specification {

  import MenuTab._
  import TabState._

  private val NotYetKey = "round.menu.jurors.not.yet"

  /** The jurors' tab is text until the round's files are checked: while they are matched, none matched, or a
    * re-apply did not finish.
    */
  private val jurorsNotYet: Set[Phase] = Set(Phase.Matching, Phase.NoFiles, Phase.Unfinished)

  private def tabs(phase: Phase, viewer: Viewer): Option[Map[MenuTab, TabState]] =
    RoundMenuRule.of(phase, viewer).map(_.toMap)

  "the menu's tabs" should {

    "be the four, in the order of a round's setup, with their ids" in {
      MenuTab.all.map(_.id) must_== Seq("rules", "files", "jurors", "stat")
    }

    "be answered for every phase and viewer (no case missing)" in {
      val answers = for (phase <- Phase.all; viewer <- Viewer.all) yield RoundMenuRule.of(phase, viewer)
      answers.size must_== Phase.all.size * Viewer.all.size
    }

    "list each of the four tabs once, in their order, where a viewer gets the menu" in {
      val orders = for {
        phase <- Phase.all
        viewer <- Viewer.all
        menu <- RoundMenuRule.of(phase, viewer).toSeq
      } yield menu.map(_._1)
      orders must contain(be_==(MenuTab.all)).forall
    }

    "give a juror no menu, in any phase" in {
      Phase.all.flatMap(RoundMenuRule.of(_, Viewer.Juror)) must beEmpty
    }

    "give those who administer the round all four tabs, the jurors' text with its reason until the files are checked" in {
      val wrong = for {
        phase <- Phase.all
        viewer <- Seq(Viewer.Admin, Viewer.Root)
        jurors = if (jurorsNotYet(phase)) NotYet(NotYetKey) else Open
        want = Map[MenuTab, TabState](Rules -> Open, Files -> Open, Jurors -> jurors, Statistics -> Open)
        got = tabs(phase, viewer) if !got.contains(want)
      } yield s"${phase.id}, ${viewer.id}: $got"
      wrong must beEmpty
    }

    "give an organizer File rules, Matching files and Statistics, never Jurors and voting as a link: while the round is set up its step 3 as text with the reason that the contest's admins choose the jurors, hidden otherwise (question B8)" in {
      val wrong = for {
        phase <- Phase.all
        jurors = if (Phase.setup(phase)) Text("round.menu.jurors.admins") else Hidden
        want = Map[MenuTab, TabState](Rules -> Open, Files -> Open, Jurors -> jurors, Statistics -> Open)
        got = tabs(phase, Viewer.Organizer) if !got.contains(want)
      } yield s"${phase.id}: $got"
      (wrong must beEmpty) and (RoundMenuRule.JurorsAdminsKey === "round.menu.jurors.admins")
    }

    "keep a tab shown as text apart from a tab not open yet: the one's page refuses its viewer, the other's opens with its own \"not yet\" content" in {
      (Text("k") must not(beEqualTo(NotYet("k")))) and
        (Phase.all.flatMap(p => RoundMenuRule.of(p, Viewer.Organizer).getOrElse(Nil)).collect { case (_, n: NotYet) =>
          n
        } must beEmpty)
    }
  }

  "the steps" should {

    "number File rules 1, Matching files 2 and Jurors and voting 3 while the round is set up" in {
      val numbers = for (phase <- Phase.all.filter(Phase.setup)) yield MenuTab.all.map(RoundMenuRule.step(_, phase))
      numbers must contain(be_==(Seq(Some(1), Some(2), Some(3), None))).forall
    }

    "number nothing in any other phase" in {
      val numbered = for {
        phase <- Phase.all.filterNot(Phase.setup)
        tab <- MenuTab.all if RoundMenuRule.step(tab, phase).isDefined
      } yield s"${phase.id}: ${tab.id}"
      numbered must beEmpty
    }
  }

  "the round's name on the Rounds page (design D §9, 1; question C1)" should {

    "lead, while the round is set up, to the tab of its next step as both models have it, and to none otherwise" in {
      // the models' `next`, their pages as the tabs
      val asBuilt = Map[PageId, MenuTab](models.AsBuilt.Review -> Files, models.AsBuilt.Rules -> Rules,
        models.AsBuilt.Jurors -> Jurors)
      val designD = Map[PageId, MenuTab](models.DesignD.Files -> Files, models.DesignD.Info -> Rules,
        models.DesignD.Jurors -> Jurors)
      val wrong = for {
        phase <- Phase.all
        (model, tabOf) <- Seq(models.AsBuilt.model -> asBuilt, models.DesignD.model -> designD)
        want = model.next.get(phase).map(tabOf)
        if RoundMenuRule.next(phase) != want
      } yield s"${phase.id}, ${model.title}: ${RoundMenuRule.next(phase)}, the model's $want"
      (wrong must beEmpty) and (Phase.all.flatMap(RoundMenuRule.next).toSet must_== Set[MenuTab](Files, Rules, Jurors))
    }

    "lead to its next step's tab where that tab is a link for the viewer, else to Statistics; nowhere for a juror" in {
      val wrong = for {
        phase <- Phase.all
        viewer <- Viewer.all
        open = RoundMenuRule.of(phase, viewer).getOrElse(Nil).collect { case (tab, Open) => tab }
        want =
          RoundMenuRule.of(phase, viewer).map(_ => RoundMenuRule.next(phase).filter(open.contains).getOrElse(Statistics))
        if RoundMenuRule.nameTab(phase, viewer) != want
      } yield s"${phase.id}, ${viewer.id}: ${RoundMenuRule.nameTab(phase, viewer)}"
      (wrong must beEmpty) and
        // those who administer the round: its current step while set up; an organizer Statistics while it is ready for its
        // jurors (Jurors and voting is not theirs)
        (Seq(Phase.Matching, Phase.NoFiles, Phase.Unfinished, Phase.Ready, Phase.Open, Phase.CreationFailed)
          .map(RoundMenuRule.nameTab(_, Viewer.Admin)) must_== Seq(Some(Files), Some(Files), Some(Rules), Some(Jurors),
          Some(Statistics), Some(Statistics))) and
        (RoundMenuRule.nameTab(Phase.Ready, Viewer.Organizer) must_== Some(Statistics)) and
        (RoundMenuRule.nameTab(Phase.Matching, Viewer.Organizer) must_== Some(Files)) and
        (Phase.all.flatMap(RoundMenuRule.nameTab(_, Viewer.Juror)) must beEmpty) and
        (RoundMenuRule.nameTab(Phase.Ready, Viewer.Root) must_== Some(Jurors))
    }
  }
}
