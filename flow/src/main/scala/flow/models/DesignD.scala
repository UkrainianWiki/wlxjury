package flow.models

import flow._

/** Design D of the round pages (docs/plans/2026-12-04-round-pages-d.md): one page per round with the tabs File
  * rules, Matching files, Jurors and voting and Statistics, and one way of editing. A proposed model: nothing uses
  * it but the reports and the rules. Each button is shown exactly where `RoundActions` says its action would be done
  * (the rules O1 and O2, with no finding: `ActionsMatrixSpec`); its links are listed for the pilot's two viewers and
  * six phases.
  *
  * One control per line, as the reports and a review read them: the lines are long on purpose.
  */
object DesignD {

  /** Those who administer a round. */
  private val Acting = Set[Viewer](Viewer.Admin, Viewer.Root)

  /** Given out with no job on its own key: open, stopped, or frozen for another round's job or left so. */
  private val Free = Phase.givenOut + Phase.FrozenForOther + Phase.LeftFrozen

  /** Why the Rounds row's next step's button and its menu of tabs link one page twice. */
  private val NextBesideMenu =
    "the row keeps its next step's button beside the menu of the round's tabs (§9, 1, the maintainer, 2026-12-04)"

  val Rounds = PageId("rounds")
  val Add = PageId("add")
  val Stat = PageId("stat")
  val Files = PageId("files")
  val Jurors = PageId("jurors")
  val Info = PageId("info")
  val Preview = PageId("preview")
  val Catalogue = PageId("catalogue")
  val Users = PageId("users")
  val Authors = PageId("authors")
  val ContestFiles = PageId("contestfiles")

  val model: FlowModel = FlowModel(
    title = "Variant D: one page per round, one form",
    proposed = true,
    commit = "4e8bc6da",
    note = Some("the plan's section 10"),
    entry = Map(Viewer.Admin -> Rounds, Viewer.Organizer -> Stat, Viewer.Root -> Rounds, Viewer.Juror -> Stat),
    next = Map(Phase.Matching -> Files, Phase.NoFiles -> Files, Phase.Unfinished -> Info, Phase.Ready -> Jurors),
    nextSkip = Set(Add),
    menu = Some(RoundMenu(
      items = Seq(
        MenuItem(Info, Label("round.tab.rules", text = Some("File rules"))),
        MenuItem(Files, Label("round.tab.files", text = Some("Matching files"))),
        MenuItem(Jurors, Label("round.tab.jurors", text = Some("Jurors and voting"))),
        MenuItem(Stat,
          Label("statistics"))
      ),
      buttons = Seq(
        Button("round-start-stop", Label("rounds.action.start"), "RoundController.setRound", Landing.Origin,
          Landing.Origin, becomes = Some(Becomes.Toggle),
          shown = Shown(viewers = Some(Acting),
            phases = Some(Phase.givenOut ++ Phase.held)))
      )
    )),
    pages = Seq(
      // Rounds
      Page(Rounds, "rounds", "RoundController.rounds", takesFilter = true, inTopMenu = true, viewers = Acting,
        phases = Phase.all.toSet,
        controls = Seq(
          Link("add-round", Label("add.round"), Add, Carries.Filter),
          // the round's name (§9, 1; question C1 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): its current
          // step while it is set up (the model's next), else Statistics
          Link("round-link", Label("round.links.round", generic = true), Files, Carries.Filter,
            shown = Shown(phases = Some(Set[Phase](Phase.Matching, Phase.NoFiles)), when = Some("the round's name"))),
          Link("round-link", Label("round.links.round", generic = true), Info, Carries.Filter,
            shown = Shown(phases = Some(Set[Phase](Phase.Unfinished)), when = Some("the round's name"))),
          Link("round-link", Label("round.links.round", generic = true), Jurors, Carries.Filter,
            shown = Shown(phases = Some(Set[Phase](Phase.Ready)), when = Some("the round's name"))),
          Link("round-link", Label("round.links.round", generic = true), Stat, Carries.Filter,
            shown = Shown(phases = Some(Phase.givenOut), when = Some("the round's name"))),
          // one popup menu of its four tabs beside the name (§9, 1; question C2, option (a)): its links a click after its
          // button's; Jurors and voting text with its reason until the round's files are checked
          Stay("round-tabs-menu", Label("rounds.tabs.menu", generic = true),
            shown = Shown(when = Some("beside the round's name: opens the menu of its tabs"))),
          Link("round-tab-rules", Label("round.tab.rules"), Info, Carries.Filter, after = Some("round-tabs-menu")),
          Link("round-tab-files", Label("round.tab.files"), Files, Carries.Filter, after = Some("round-tabs-menu")),
          Link("round-tab-jurors", Label("round.tab.jurors"), Jurors, Carries.Filter,
            shown = Shown(phases = Some(Phase.givenOut + Phase.Ready)), after = Some("round-tabs-menu")),
          Link("round-tab-stat", Label("statistics"), Stat, Carries.Filter, after = Some("round-tabs-menu")),
          // its next step's button while it is set up, named as the page it opens (question C3)
          Link("round-start-check-files", Label("round.next.files"), Files, Carries.Filter,
            shown = Shown(phases = Some(Set[Phase](Phase.Matching, Phase.NoFiles)), accept = Some(NextBesideMenu))),
          Link("round-start-settings", Label("round.next.rules"), Info, Carries.Filter,
            shown = Shown(phases = Some(Set[Phase](Phase.Unfinished)), accept = Some(NextBesideMenu))),
          Link("round-start-jurors", Label("round.next.jurors"), Jurors, Carries.Filter,
            shown = Shown(phases = Some(Set[Phase](Phase.Ready)), accept = Some(NextBesideMenu))),
          Button("round-start-stop", Label("rounds.action.start"), "RoundController.setRound", Landing.On(Rounds),
            Landing.On(Rounds), carries = Carries.Filter, becomes = Some(Becomes.Toggle),
            shown = Shown(phases = Some(Phase.givenOut ++ Phase.held))),
          Link("flash-coi-round", Label("round.tab.files", text = Some("Matching files: disqualified")), Files,
            Carries.Filter, variant = Some("the Disqualified tab"),
            shown = Shown(when = Some("after a save that disqualified files"))),
          Button("round-release-freeze", Label("round.freeze.release"), "RoundJurorsController.releaseFreeze",
            Landing.On(Rounds), Landing.On(Rounds), carries = Carries.Filter,
            shown = Shown(viewers = Some(Set[Viewer](Viewer.Root)), phases = Some(Set[Phase](Phase.LeftFrozen)))),
          Button("round-find-again", Label("round.find.again"), "RoundController.findFilesAgain", Landing.On(Rounds),
            Landing.On(Rounds), carries = Carries.Filter,
            shown = Shown(phases = Some(Set[Phase](Phase.CreationCancelled, Phase.CreationIncomplete)),
              when = Some("its creation was to hold it in review, and it has no jurors; as today"))),
          Button("round-job-abandon", Label("round.membership.abandon"), "RoundMembershipJobController.abandon",
            Landing.On(Rounds), Landing.On(Rounds), carries = Carries.Filter,
            shown = Shown(viewers = Some(Set[Viewer](Viewer.Root)), phases = Some(Phase.givenOut ++ Phase.held),
              when = Some(
                "in its job's row: a change of its files or of its jurors per file that failed after saving; as today")))
        )),
      // Add
      Page(Add, "add.round", "RoundController.newRound", partOf = Some("round"), takesFilter = true, takesOrigin = true,
        defaultBack = Some(Rounds), viewers = Set[Viewer](Viewer.Admin),
        controls = Seq(
          Button("round-form-save-find", Label("round.form.save.find"), "RoundController.saveRound", Landing.On(Files),
            Landing.On(Add), carries = Carries.Filter, becomes = Some(Becomes.To(Phase.Matching))),
          Back("round-form-cancel",
            Label("cancel", generic = true))
        )),
      // Stat
      Page(Stat, "statistics", "RoundController.roundStat", partOf = Some("round"), takesFilter = true, inTopMenu = true,
        viewers = Acting + Viewer.Organizer, phases = Phase.all.toSet,
        controls = Seq(
          Button("round-juror-pause", Label("juror.pause.resume"), "RoundController.setRoundUser", Landing.On(Stat),
            Landing.On(Stat), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting), phases = Some(Free),
              when = Some("beside a juror's votes: the one change repeated here"))),
          Stay("round-links", Label("round.links.round", generic = true), get = Some("RoundController.roundStat"),
            shown = Shown(when = Some("the rounds it was created from, and those created from it: their statistics"))),
          Link("round-authors-link", Label("authors.round.link"), Authors, Carries.Filter),
          Link("round-deleted-files",
            Label("round.stat.deleted", text = Some("the count of files deleted on Commons"), generic = true),
            ContestFiles,
            shown = Shown(when = Some("files deleted on Commons")))
        )),
      // Files
      Page(Files, "round.tab.files", "RoundReviewController.files", title = Some("Matching files"),
        backText = Some("Back to Matching files"), partOf = Some("round"), takesFilter = true,
        viewers = Acting + Viewer.Organizer, phases = Phase.all.toSet,
        controls = Seq(
          Link("round-review-next", Label("round.next.jurors", text = Some("Next: jurors and voting")), Jurors,
            Carries.Filter,
            shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Set[Phase](Phase.Ready)),
              accept = Some("the step's own Next button, its main action (decided 2026-11-25), beside the menu's step 3"))),
          Link("round-review-source-change", Label("round.review.source.change.view"), Preview, Carries.OriginAndFilter,
            shown = Shown(phases = Some(Phase.givenOut),
              when = Some("its source or filters were changed, or a change previewed"))),
          Stay("round-review-tab",
            Label("round.review.tab",
              text = Some("its tabs (In the round, Deleted on Commons, Disqualified with why and the conflicts of interest, a file list's lines)"),
              generic = true),
            get = Some("RoundReviewController.files")),
          Button("coi-disqualify", Label("coi.disqualify"), "RoundConflictsController.disqualify", Landing.On(Files),
            Landing.On(Files), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting), phases = Some(Set[Phase](Phase.Open, Phase.Stopped)),
              when = Some("on the Disqualified tab"))),
          Button("coi-requalify", Label("coi.requalify"), "RoundConflictsController.requalify", Landing.On(Files),
            Landing.On(Files), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting), phases = Some(Set[Phase](Phase.Open, Phase.Stopped)),
              when = Some("on the Disqualified tab"))),
          // root's repair of the round's file list, on the first tab (design D, step 4, task 7, as built)
          Button("round-files-repair", Label("round.images.check"), "RoundImageCheckController.checkRound",
            Landing.On(Files), Landing.On(Files), carries = Carries.OriginAndFilter,
            shown = Shown(viewers = Some(Set[Viewer](Viewer.Root)),
              when = Some("on the first tab, In the round")))
        )),
      // Jurors
      Page(Jurors, "round.tab.jurors", "RoundReviewController.jurors", title = Some("Jurors and voting"),
        partOf = Some("round"), also = Seq("round.setup.step.3", "round.next.jurors"), takesFilter = true,
        viewers = Acting, phases = Phase.givenOut ++ Phase.held + Phase.Ready,
        controls = Seq(
          Button("round-jurors-form", Label("round.review.distribute"), "RoundReviewController.distribute",
            Landing.On(Stat), Landing.On(Jurors), carries = Carries.Filter, becomes = Some(Becomes.To(Phase.Open)),
            shown = Shown(phases = Some(Set[Phase](Phase.Ready)))),
          // the vote type and the highest rate until the first cast vote (part 3 of docs/plans/2026-12-04-jurors-and-voting.md): the Rating section's own Save, its fields open where the round's state allows a change (design D's "one way of editing", the same while it is set up and once it is given out)
          Button("round-rating-save", Label("save", generic = true), "RoundReviewController.saveRating",
            Landing.On(Jurors), Landing.On(Jurors), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting),
              phases = Some(Set[Phase](Phase.NoFiles, Phase.Unfinished, Phase.Ready, Phase.Open, Phase.Stopped)),
              when = Some("the Rating section: the vote type and the highest rate, until the first vote is cast"))),
          Link("round-jurors-invite", Label("round.review.jurors.invite"), Users,
            shown = Shown(phases = Some(Set[Phase](Phase.Ready)), when = Some("the contest has no jurors"))),
          Link("criteria-catalogue", Label("criteria.catalogue"), Catalogue, newTab = true,
            shown = Shown(phases = Some(Set[Phase](Phase.Ready)))),
          Button("round-texts-save", Label("save", generic = true), "RoundReviewController.saveTexts", Landing.On(Jurors),
            Landing.On(Jurors), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting), phases = Some(Phase.givenOut ++ Phase.held),
              when = Some("the section of the directions, the coordinator note and the deadline"))),
          Button("round-juror-pause", Label("juror.pause.resume"), "RoundController.setRoundUser", Landing.On(Jurors),
            Landing.On(Jurors), carries = Carries.Filter, shown = Shown(phases = Some(Free))),
          Stay("round-juror-add-choose", Label("round.juror.add", generic = true),
            shown = Shown(phases = Some(Phase.givenOut),
              when = Some("Add juror…, or a paused juror's Resume and give a fair share…: its preview opens in place"))),
          Button("round-juror-add-form", Label("round.juror.add.confirm"), "RoundJurorsController.add",
            Landing.On(Jurors), Landing.On(Jurors), carries = Carries.Filter, after = Some("round-juror-add-choose"),
            says = Some("Each juror's share changed. Check the directions and the deadline below."),
            shown = Shown(phases = Some(Phase.givenOut))),
          Stay("round-juror-reassign-choose", Label("round.juror.reassign", generic = true),
            shown = Shown(phases = Some(Set[Phase](Phase.Open)),
              when = Some("a juror with unrated files: its preview opens in place"))),
          Button("round-juror-reassign-form", Label("round.juror.reassign.confirm"), "RoundJurorsController.reassign",
            Landing.On(Jurors), Landing.On(Jurors), carries = Carries.Filter, after = Some("round-juror-reassign-choose"),
            says = Some("Each juror's share changed. Check the directions and the deadline below."),
            shown = Shown(phases = Some(Set[Phase](Phase.Open)))),
          Stay("round-quorum-choose", Label("round.quorum.change", generic = true),
            shown = Shown(phases = Some(Phase.givenOut),
              when = Some("beside the jurors per file: its preview opens in place"))),
          Button("round-quorum-form", Label("round.quorum.confirm"), "RoundQuorumController.change", Landing.On(Jurors),
            Landing.On(Jurors), carries = Carries.Filter, after = Some("round-quorum-choose"),
            says = Some("Each juror's share changed. Check the directions and the deadline below."),
            shown = Shown(viewers = Some(Acting),
              phases = Some(Phase.givenOut)))
        )),
      // Info: File rules at …/rounds/{id}/rules (design D, step 5: RoundController.rules, as built)
      Page(Info, "round.tab.rules", "RoundController.rules", title = Some("File rules"),
        backText = Some("Back to File rules"), partOf = Some("round"), takesFilter = true,
        viewers = Acting + Viewer.Organizer, phases = Phase.all.toSet,
        controls = Seq(
          Button("round-form-reapply", Label("round.form.reapply"), "RoundController.saveRound", Landing.On(Files),
            Landing.On(Info), carries = Carries.Filter, becomes = Some(Becomes.To(Phase.Matching)),
            shown = Shown(viewers = Some(Acting), phases = Some(Phase.setup - Phase.Matching))),
          // given out, four sections each its own form (questions B1 and B2 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md,
          // as built): Name and track's Save; Which files' "Preview the change"; the conflicts of interest's own Save, after
          // Which files (B2: the round's files of a juror disqualified, votes kept, asked first); New and extra files' "Give out
          // the files". While the round is set up or created, one form and its one button
          Button("round-form-save", Label("save", generic = true), "RoundController.saveRound", Landing.On(Info),
            Landing.On(Info), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting), phases = Some(Phase.all.toSet -- (Phase.setup - Phase.Matching)),
              when = Some("the section of the name and track; while the round is created, its one form"))),
          Button("round-source-preview-submit", Label("round.source.preview.submit"),
            "RoundSourcePreviewController.preview", Landing.On(Preview), Landing.On(Info),
            carries = Carries.OriginAndFilter,
            shown = Shown(viewers = Some(Acting), phases = Some(Free), when = Some("the source and filters section"))),
          Button("round-coi-save", Label("save", generic = true), "RoundController.saveRound", Landing.On(Info),
            Landing.On(Info), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting), phases = Some(Free),
              when = Some("the conflicts of interest's own Save, after the source and filters section"))),
          Button("round-new-files", Label("round.rules.save.new.files"), "RoundController.saveRound", Landing.On(Info),
            Landing.On(Info), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting), phases = Some(Free),
              when = Some("the section of the new and extra files"))),
          Link("round-info-files-dq-link", Label("round.info.files.dq", text = Some("N disqualified"), generic = true),
            Files, Carries.Filter, shown = Shown(when = Some("disqualified files"))),
          Button("round-cache-start", Label("local.image.cache", generic = true), "ImageController.startRoundImageCache",
            Landing.On(Info), Landing.On(Info), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting), phases = Some(Phase.all.toSet -- Phase.setup - Phase.Distributing))),
          // no criteria catalogue link: a round given out has its criteria on Jurors and voting's Rating section (design D,
          // step 2, part 3, as built)
          Stay("round-info-rounds", Label("round.links.round", generic = true), get = Some("RoundController.rules"),
            shown = Shown(when = Some("its previous rounds, on their File rules")))
        )),
      // Preview
      Page(Preview, "round.source.preview.title", "RoundSourcePreviewController.page",
        also = Seq("round.review.source.change.view"), takesFilter = true, takesOrigin = true, defaultBack = Some(Info),
        viewers = Acting + Viewer.Organizer, phases = Free,
        controls = Seq(
          Back("round-source-preview-back-link", Label("back", generic = true)),
          Button("round-source-preview-again", Label("round.source.preview.again"),
            "RoundSourcePreviewController.preview", Landing.On(Preview), Landing.On(Preview),
            carries = Carries.PassAndFilter,
            shown = Shown(viewers = Some(Acting), when = Some("the preview is out of date"))),
          Button("round-source-apply-submit", Label("round.source.apply.submit"),
            "RoundSourcePreviewController.applyChange", Landing.On(Preview), Landing.On(Preview),
            carries = Carries.PassAndFilter,
            shown = Shown(viewers = Some(Acting), phases = Some(Free - Phase.FrozenForOther))),
          Stay("round-source-preview-tab",
            Label("round.source.preview.tab",
              text = Some("its tabs (added, removed, conflicts, a proposed list's lines)"), generic = true),
            get = Some("RoundSourcePreviewController.page"))
        )),
      // Catalogue
      Page(Catalogue, "criteria.catalogue", "CriteriaController.list", external = true, reference = true),
      // Users
      Page(Users, "users", "UserController.users", external = true),
      // Authors
      Page(Authors, "authors.round.link", "AuthorsController.list", external = true),
      // ContestFiles
      Page(ContestFiles, "contest.files", "GalleryController.contestFiles", external = true)
    )
  )
}
