package flow.models

import flow._

/** Today's round pages, as read on master at `4e8bc6da` (docs/plans/2026-12-04-flow-model.md §3): the live model.
  * A changed link, button, Back or page of the round pages changes this file in the same PR.
  *
  * A page says everyone who opens it and every phase it is open in; its links are listed for the pilot's two
  * viewers and six phases (`FlowModel.walked`, `walkedBy`). A button's row says to whom and in which phases the
  * page shows it, as built: where that is not where `RoundActions` says its action would be done, the rules O1 and
  * O2 say so, and the findings expected of this model list it.
  *
  * One control per line, as the reports and a review read them: the lines are long on purpose.
  */
object AsBuilt {

  /** Those who administer a round. */
  private val Acting = Set[Viewer](Viewer.Admin, Viewer.Root)

  /** Given out with no job on its own key: open, stopped, or frozen for another round's job or left so. */
  private val Free = Phase.givenOut + Phase.FrozenForOther + Phase.LeftFrozen

  val Rounds = PageId("rounds")
  val Add = PageId("add")
  val Form = PageId("form")
  val Info = PageId("info")
  val Stat = PageId("stat")
  val Review = PageId("review")
  val Jurors = PageId("jurors")
  val Quorum = PageId("quorum")
  val AddJuror = PageId("addjuror")
  val Reassign = PageId("reassign")
  val Conflicts = PageId("conflicts")
  val SourceEdit = PageId("srcedit")
  val Preview = PageId("preview")
  val Lines = PageId("lines")
  val Catalogue = PageId("catalogue")
  val Users = PageId("users")
  val Authors = PageId("authors")
  val ContestFiles = PageId("contestfiles")

  val model: FlowModel = FlowModel(
    title = "Round pages",
    proposed = false,
    commit = "4e8bc6da",
    entry = Map(Viewer.Admin -> Rounds, Viewer.Organizer -> Stat, Viewer.Root -> Rounds, Viewer.Juror -> Stat),
    next = Map(Phase.Matching -> Review, Phase.NoFiles -> Review, Phase.Unfinished -> Form, Phase.Ready -> Jurors),
    nextSkip = Set(Add, Lines),
    ignoreRoutes = Set(
      "RoundController.roundStatTable",
      "RoundController.roundStatCounts",
      "RoundController.newFilesCount",
      "RoundController.cutList",
      "JobController.status",
      "ImageController.roundImageCacheStatus",
      "RoundSourceController.entries",
      "RoundSourceController.report"
    ),
    unmodelled = Seq(
      Unmodelled("rounds", Seq("RoundImageCheckController.checkAll", "AuthorNormalizeController.start", "FirstUploadBackfillController.start"), "root's maintenance jobs"),
      Unmodelled("roundInfo", Seq("RoundImageCheckController.checkRound"), "root's repair of the round's file list"),
      Unmodelled("roundReviewHead", Seq("RoundController.editRound"), "\"Edit round N\" under the tabs: only for a round neither being set up nor given out (its creation failed or was cancelled), a state the pilot leaves out"),
      Unmodelled("editRound", Seq("RoundController.editRound", "RoundController.rounds"), "the form's own URL (Reset) and the Rounds page's as the default of Cancel and of its jobs' return: Cancel is modelled as a Back"),
      Unmodelled("roundStat", Seq("RoundController.roundStat"), "the page's own URL for its filter bar and round menu"),
      Unmodelled("rounds", Seq("RoundController.rounds"), "the page's own URL for its filter bar and its jobs' return")
    ),
    pages = Seq(
      // Rounds
      Page(Rounds, "rounds", "RoundController.rounds", backKey = Some("round.back.rounds"), views = Seq("rounds"), takesFilter = true, inTopMenu = true, viewers = Acting, phases = Phase.all.toSet, controls = Seq(
        Link("add-round", Label("add.round"), Add, Carries.Filter),
        Link("round-info-link", Label("rounds.action.info"), Info, Carries.Filter),
        Link("round-stat-link", Label("rounds.action.stat"), Stat, Carries.Filter),
        Link("round-edit-link", Label("rounds.action.edit"), Form, Carries.Filter),
        Link("round-start-check-files", Label("round.next.files"), Review, shown = Shown(phases = Some(Set[Phase](Phase.Matching, Phase.NoFiles)))),
        Link("round-start-settings", Label("edit.round.n"), Form, Carries.Filter, shown = Shown(phases = Some(Set[Phase](Phase.Unfinished)))),
        Link("round-start-distribute", Label("round.review.distribute"), Jurors, Carries.Filter, shown = Shown(phases = Some(Set[Phase](Phase.Ready)))),
        Link("round-review", Label("round.review"), Review, shown = Shown(phases = Some(Set[Phase](Phase.Ready)), when = Some("beside \"Matching files: N\""))),
        Button("round-start-stop", Label("rounds.action.start"), "RoundController.setRound", Landing.On(Rounds), Landing.On(Rounds), carries = Carries.Filter, becomes = Some(Becomes.Toggle), shown = Shown(phases = Some(Phase.givenOut ++ Phase.held))),
        Link("flash-coi-round", Label("coi.round.page.link"), Conflicts, Carries.OriginAndFilter, shown = Shown(when = Some("after a save that disqualified files"))),
        Button("round-release-freeze", Label("round.freeze.release"), "RoundJurorsController.releaseFreeze", Landing.On(Rounds), Landing.On(Rounds), shown = Shown(viewers = Some(Set[Viewer](Viewer.Root)), phases = Some(Set[Phase](Phase.LeftFrozen)))),
        Button("round-find-again", Label("round.find.again"), "RoundController.findFilesAgain", Landing.On(Rounds), Landing.On(Rounds), carries = Carries.Filter, shown = Shown(phases = Some(Set[Phase](Phase.CreationCancelled, Phase.CreationIncomplete)), when = Some("its creation was to hold it in review, and it has no jurors"))),
        Button("round-job-abandon", Label("round.membership.abandon"), "RoundMembershipJobController.abandon", Landing.On(Rounds), Landing.On(Rounds), carries = Carries.Filter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Root)), phases = Some(Phase.givenOut ++ Phase.held), when = Some("in its job's row: a change of its files or of its jurors per file that failed after saving")))
      )),
      // Add
      Page(Add, "add.round", "RoundController.editRound", views = Seq("editRound", "round/edit/waitBox"), takesFilter = true, takesOrigin = true, defaultBack = Some(Rounds), viewers = Set[Viewer](Viewer.Admin), controls = Seq(
        Button("round-form-save-find", Label("round.form.save.find"), "RoundController.saveRound", Landing.On(Review), Landing.On(Add), carries = Carries.Filter, becomes = Some(Becomes.To(Phase.Matching))),
        Back("round-form-cancel", Label("cancel", generic = true)),
        Link("round-form-wait-link", Label("round.wait.link"), Rounds, newTab = true, shown = Shown(when = Some("the save waits for another round's job"), view = Some("round/edit/waitBox")))
      )),
      // Form
      Page(Form, "edit.round.n", "RoundController.editRound", backKey = Some("round.back.form"), also = Seq("round.setup.step.1"), views = Seq("editRound", "round/edit/imageFiltering", "round/edit/quorumChange", "round/edit/waitBox"), takesFilter = true, takesOrigin = true, defaultBack = Some(Rounds), viewers = Acting, phases = Phase.all.toSet, controls = Seq(
        Link("round-form-info", Label("round.info"), Info, Carries.Filter),
        Link("round-links", Label("round.links.round", generic = true), Stat, shown = Shown(when = Some("the rounds it was created from, and those created from it"), view = Some("snippets/roundLinks"))),
        Link("round-form-source-edit", Label("round.source.edit.link"), SourceEdit, Carries.OriginAndFilter, shown = Shown(phases = Some(Phase.givenOut), view = Some("round/sourceEditNote"))),
        Link("round-form-to-contest-edit", Label("round.to.contest.state.change"), SourceEdit, Carries.OriginAndFilter, shown = Shown(phases = Some(Phase.givenOut), when = Some("a file list or a Commons category is the source"))),
        Link("round-filters-source-edit", Label("round.source.edit.link"), SourceEdit, Carries.OriginAndFilter, shown = Shown(phases = Some(Phase.givenOut), when = Some("in the Filters section"))),
        Link("round-form-source-lines", Label("round.source.lines", generic = true), Lines, shown = Shown(when = Some("a file list is the source"), view = Some("snippets/roundSource"))),
        Link("round-setup-step-2", Label("round.setup.step.2"), Review, shown = Shown(phases = Some(Phase.setup), view = Some("round/setupSteps"))),
        Link("round-setup-step-3", Label("round.setup.step.3"), Jurors, Carries.Filter, shown = Shown(phases = Some(Set[Phase](Phase.Ready)), view = Some("round/setupSteps"))),
        Link("round-quorum-form-link", Label("round.quorum.change", generic = true), Quorum, Carries.OriginAndFilter, shown = Shown(phases = Some(Phase.givenOut), when = Some("at the Jurors per file field"), view = Some("round/edit/quorumChange"))),
        Link("round-quorum-link", Label("round.quorum.change", generic = true), Quorum, Carries.OriginAndFilter, shown = Shown(phases = Some(Phase.givenOut), when = Some("in the Jurors panel"), view = Some("round/statActions"))),
        Link("round-juror-add-link", Label("round.juror.add"), AddJuror, Carries.OriginAndFilter, shown = Shown(phases = Some(Phase.givenOut), when = Some("in the Jurors panel"), view = Some("round/statActions"))),
        Link("round-juror-share", Label("round.juror.share"), AddJuror, Carries.OriginAndFilter, variant = Some("restart"), shown = Shown(phases = Some(Phase.givenOut), when = Some("in the Jurors panel, a paused juror"), view = Some("roundStatTable"))),
        Link("round-juror-reassign", Label("round.juror.reassign"), Reassign, Carries.OriginAndFilter, shown = Shown(phases = Some(Set[Phase](Phase.Open)), when = Some("in the Jurors panel, a juror with unrated files"), view = Some("roundStatTable"))),
        Button("round-juror-pause", Label("juror.pause.resume"), "RoundController.setRoundUser", Landing.On(Form), Landing.On(Form), carries = Carries.OriginAndFilter, shown = Shown(phases = Some(Phase.givenOut ++ Phase.held), when = Some("in the Jurors panel"), view = Some("roundStatTable"))),
        Button("round-form-reapply", Label("round.form.reapply"), "RoundController.saveRound", Landing.On(Review), Landing.On(Form), carries = Carries.Filter, becomes = Some(Becomes.To(Phase.Matching)), shown = Shown(phases = Some(Phase.setup - Phase.Matching))),
        Button("round-form-save", Label("save", generic = true), "RoundController.saveRound", Landing.Origin, Landing.On(Form), carries = Carries.Filter, shown = Shown(phases = Some(Phase.all.toSet -- (Phase.setup - Phase.Matching)))),
        Back("round-form-cancel", Label("cancel", generic = true)),
        Link("round-review-link", Label("round.review"), Review, shown = Shown(phases = Some(Phase.givenOut))),
        Button("round-cache-start", Label("local.image.cache", generic = true), "ImageController.startRoundImageCache", Landing.On(Form), Landing.On(Form), carries = Carries.Filter, shown = Shown(phases = Some(Phase.all.toSet -- Phase.setup - Phase.Distributing))),
        Link("round-form-conflicts", Label("coi.round.link"), Conflicts, Carries.OriginAndFilter),
        Link("criteria-catalogue", Label("criteria.catalogue"), Catalogue, newTab = true, shown = Shown(phases = Some(Phase.givenOut))),
        Link("round-form-wait-link", Label("round.wait.link"), Rounds, newTab = true, shown = Shown(when = Some("the save waits for another round's job"), view = Some("round/edit/waitBox")))
      )),
      // Info
      Page(Info, "round.info", "RoundInfoController.page", backKey = Some("round.back.info"), views = Seq("roundInfo"), takesFilter = true, viewers = Set[Viewer](Viewer.Admin, Viewer.Organizer), controls = Seq(
        Link("round-info-stat", Label("statistics"), Stat, Carries.Filter),
        Link("round-info-review", Label("round.review"), Review),
        Link("round-info-form", Label("edit.round.n"), Form, Carries.OriginAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)))),
        Link("round-setup-state-link-review", Label("round.next.files"), Review, shown = Shown(phases = Some(Set[Phase](Phase.Matching, Phase.NoFiles)), view = Some("round/setupState"))),
        Link("round-setup-state-link-review-organizer", Label("round.next.files"), Review, shown = Shown(viewers = Some(Set[Viewer](Viewer.Organizer)), phases = Some(Set[Phase](Phase.Unfinished, Phase.Ready)), view = Some("round/setupState"))),
        Link("round-setup-state-link-form", Label("edit.round.n"), Form, Carries.OriginAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Set[Phase](Phase.Unfinished)), view = Some("round/setupState"))),
        Link("round-setup-state-link-jurors", Label("round.review.distribute"), Jurors, Carries.Filter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Set[Phase](Phase.Ready)), view = Some("round/setupState"))),
        Link("round-info-files-edit", Label("edit", generic = true), Form, Carries.OriginAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Phase.setup), when = Some("Files group"))),
        Link("round-info-files-source-edit", Label("round.source.edit.link"), SourceEdit, Carries.OriginAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Phase.givenOut), when = Some("Files group"))),
        Link("round-info-files-link", Label("round.review"), Review, shown = Shown(when = Some("Files group, the count's row"))),
        Link("round-info-files-dq-link", Label("round.info.files.dq", text = Some("N disqualified"), generic = true), Conflicts, Carries.OriginAndFilter, shown = Shown(when = Some("disqualified files"))),
        Link("round-info-about-edit-jurors", Label("edit", generic = true), Jurors, Carries.Filter, variant = Some("texts and rating"), shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Set[Phase](Phase.Ready)), when = Some("About and Rating groups"))),
        Link("round-info-about-edit", Label("edit", generic = true), Form, Carries.OriginAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Phase.givenOut), when = Some("About and Rating groups"))),
        Link("round-info-conflicts-link", Label("coi.round.link"), Conflicts, Carries.OriginAndFilter),
        Link("round-info-jurors-edit", Label("edit", generic = true), Jurors, Carries.Filter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Phase.setup), when = Some("Jurors group"))),
        Link("round-info-jurors-add", Label("round.juror.add"), AddJuror, Carries.OriginAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Phase.givenOut), when = Some("Jurors group"))),
        Link("round-info-jurors-stat", Label("statistics"), Stat, Carries.Filter, shown = Shown(when = Some("Jurors group, the count's row"))),
        Link("round-info-quorum-link", Label("round.quorum.change", generic = true), Quorum, Carries.OriginAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Phase.givenOut))),
        Stay("round-info-rounds", Label("round.links.round", generic = true), get = Some("RoundInfoController.page"), shown = Shown(when = Some("its previous rounds, on their Round info")))
      )),
      // Stat
      Page(Stat, "statistics", "RoundController.roundStat", backKey = Some("round.juror.add.back"), views = Seq("roundStat", "roundStatTable", "round/statActions"), takesFilter = true, inTopMenu = true, viewers = Acting + Viewer.Organizer, phases = Phase.all.toSet, controls = Seq(
        Link("round-stat-info", Label("round.info"), Info, Carries.Filter),
        Link("round-stat-edit", Label("edit.round.n"), Form, Carries.OriginAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)))),
        Link("round-juror-add-link", Label("round.juror.add"), AddJuror, Carries.OriginAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Phase.givenOut), view = Some("round/statActions"))),
        Link("round-quorum-link", Label("round.quorum.change", generic = true), Quorum, Carries.OriginAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Phase.givenOut), view = Some("round/statActions"))),
        Button("round-juror-pause", Label("juror.pause.resume"), "RoundController.setRoundUser", Landing.On(Stat), Landing.On(Stat), carries = Carries.OriginAndFilter, shown = Shown(viewers = Some(Acting), phases = Some(Phase.givenOut ++ Phase.held), view = Some("roundStatTable"))),
        Link("round-juror-share", Label("round.juror.share"), AddJuror, Carries.OriginAndFilter, variant = Some("restart"), shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Phase.givenOut), when = Some("a paused juror"), view = Some("roundStatTable"))),
        Link("round-juror-reassign", Label("round.juror.reassign"), Reassign, Carries.OriginAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Set[Phase](Phase.Open)), when = Some("a juror with unrated files"), view = Some("roundStatTable"))),
        Link("round-review-link", Label("round.review"), Review, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Set[Phase](Phase.Unfinished, Phase.Ready)), view = Some("roundStatTable"))),
        Link("round-setup-state-link-review", Label("round.next.files"), Review, shown = Shown(phases = Some(Set[Phase](Phase.Matching, Phase.NoFiles)), view = Some("round/setupState"))),
        Link("round-setup-state-link-review-organizer", Label("round.next.files"), Review, shown = Shown(viewers = Some(Set[Viewer](Viewer.Organizer)), phases = Some(Set[Phase](Phase.Unfinished, Phase.Ready)), view = Some("round/setupState"))),
        Link("round-setup-state-link-form", Label("edit.round.n"), Form, Carries.OriginAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Set[Phase](Phase.Unfinished)), view = Some("round/setupState"))),
        Link("round-setup-state-link-jurors", Label("round.review.distribute"), Jurors, Carries.Filter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Set[Phase](Phase.Ready)), view = Some("round/setupState"))),
        Link("round-conflicts-link", Label("coi.round.page.link"), Conflicts, Carries.OriginAndFilter),
        Stay("round-links", Label("round.links.round", generic = true), get = Some("RoundController.roundStat"), carries = Carries.Nothing, shown = Shown(when = Some("the rounds it was created from, and those created from it: their statistics"), view = Some("snippets/roundLinks"))),
        Link("round-authors-link", Label("authors.round.link"), Authors, Carries.Filter),
        Link("round-deleted-files", Label("round.stat.deleted", text = Some("the count of files deleted on Commons"), generic = true), ContestFiles, shown = Shown(when = Some("files deleted on Commons")))
      )),
      // Review
      Page(Review, "round.review", "RoundReviewController.review", backKey = Some("round.back.review"), also = Seq("round.setup.step.2", "round.next.files"), views = Seq("roundReviewHead", "round/nextStep"), viewers = Set[Viewer](Viewer.Admin, Viewer.Organizer), controls = Seq(
        Link("round-setup-step-1", Label("round.setup.step.1"), Form, Carries.OriginAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Phase.setup), view = Some("round/setupSteps"))),
        Link("round-setup-step-3", Label("round.setup.step.3"), Jurors, Carries.Filter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Set[Phase](Phase.Ready)), view = Some("round/setupSteps"))),
        Link("round-next-settings", Label("edit.round.n"), Form, Carries.OriginAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Phase.setup), view = Some("round/nextStep"))),
        Link("round-review-distribute-link", Label("round.review.distribute"), Jurors, Carries.Filter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Set[Phase](Phase.Ready)), view = Some("round/nextStep"))),
        Link("round-review-stats", Label("round.review.stats.open"), Stat, shown = Shown(phases = Some(Phase.givenOut))),
        Link("round-review-source-edit", Label("round.source.edit.link"), SourceEdit, Carries.OriginAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Phase.givenOut), view = Some("round/sourceEditNote"))),
        Link("round-review-source-change", Label("round.review.source.change.view"), Preview, Carries.OriginAndFilter, shown = Shown(phases = Some(Phase.givenOut), when = Some("its source or filters were changed, or a change previewed"))),
        Link("round-review-source-lines", Label("round.source.lines", generic = true), Lines, shown = Shown(when = Some("a file list is the source"), view = Some("snippets/roundSource"))),
        Link("round-review-conflicts", Label("round.review.conflicts", generic = true), Conflicts, Carries.OriginAndFilter, shown = Shown(when = Some("conflicts of interest among its files"))),
        Link("round-review-dq-why", Label("round.review.dq.why"), Conflicts, Carries.OriginAndFilter, shown = Shown(when = Some("on the Disqualified tab"))),
        Link("round-review-info", Label("round.info"), Info),
        Link("round-links", Label("round.links.round", generic = true), Stat, shown = Shown(when = Some("the rounds it was created from, and those created from it"), view = Some("snippets/roundLinks"))),
        Stay("round-review-tab", Label("round.review.tab", text = Some("its tabs (In the round, Deleted on Commons, Disqualified)"), generic = true), get = Some("RoundReviewController.review"))
      )),
      // Jurors
      Page(Jurors, "round.tab.jurors", "RoundReviewController.jurors", backKey = Some("round.back.jurors"), also = Seq("round.setup.step.3"), views = Seq("round/jurorsForm", "round/jurors/juryTable", "round/jurors/perFile", "round/jurors/share", "round/jurors/rating", "round/jurors/texts"), takesFilter = true, viewers = Acting, phases = Phase.givenOut ++ Phase.held + Phase.Ready, controls = Seq(
        Link("round-setup-step-1", Label("round.setup.step.1"), Form, Carries.Filter, shown = Shown(phases = Some(Set[Phase](Phase.Ready)), view = Some("round/setupSteps"))),
        Link("round-setup-step-2", Label("round.setup.step.2"), Review, shown = Shown(phases = Some(Set[Phase](Phase.Ready)), view = Some("round/setupSteps"))),
        Button("round-jurors-form", Label("round.review.distribute"), "RoundReviewController.distribute", Landing.On(Stat), Landing.On(Jurors), carries = Carries.Filter, becomes = Some(Becomes.To(Phase.Open)), shown = Shown(phases = Some(Set[Phase](Phase.Ready)))),
        Link("round-jurors-invite", Label("round.review.jurors.invite"), Users, shown = Shown(phases = Some(Set[Phase](Phase.Ready)), when = Some("the contest has no jurors"))),
        Link("criteria-catalogue", Label("criteria.catalogue"), Catalogue, newTab = true, shown = Shown(phases = Some(Set[Phase](Phase.Ready)))),
        // given out: the statistics' table and its actions row (part 1 of docs/plans/2026-12-04-jurors-and-voting.md)
        Button("round-juror-pause", Label("juror.pause.resume"), "RoundController.setRoundUser", Landing.On(Jurors), Landing.On(Jurors), carries = Carries.OriginAndFilter, shown = Shown(phases = Some(Free), when = Some("in the Jurors section; held by a job, each juror's state and the reason instead"), view = Some("roundStatTable"))),
        Link("round-juror-add-link", Label("round.juror.add"), AddJuror, Carries.OriginAndFilter, shown = Shown(phases = Some(Phase.givenOut), when = Some("above the jurors' table"), view = Some("round/statActions"))),
        Link("round-juror-share", Label("round.juror.share"), AddJuror, Carries.OriginAndFilter, variant = Some("restart"), shown = Shown(phases = Some(Phase.givenOut), when = Some("a paused juror"), view = Some("roundStatTable"))),
        Link("round-juror-reassign", Label("round.juror.reassign"), Reassign, Carries.OriginAndFilter, shown = Shown(phases = Some(Set[Phase](Phase.Open)), when = Some("a juror with unrated files"), view = Some("roundStatTable"))),
        Link("round-quorum-link", Label("round.quorum.change", generic = true), Quorum, Carries.OriginAndFilter, shown = Shown(phases = Some(Phase.givenOut), when = Some("in the Jurors per file section; an admin who judges the open round is told why not"), view = Some("round/statActions"))),
        Link("round-jurors-rating-edit", Label("edit", generic = true), Form, Carries.OriginAndFilter, shown = Shown(phases = Some(Phase.givenOut), when = Some("in the Rating section: the round form's field of what can still change (a rated round's file score or worst mark)"), view = Some("round/jurors/rating"))),
        Button("round-texts-save", Label("save", generic = true), "RoundReviewController.saveTexts", Landing.On(Jurors), Landing.On(Jurors), carries = Carries.Filter, shown = Shown(phases = Some(Phase.givenOut ++ Phase.held), when = Some("the directions, the coordinator note and the deadline"), view = Some("round/jurors/texts"))),
        Link("round-jurors-review", Label("round.review"), Review),
        Link("round-jurors-rounds", Label("rounds"), Rounds, Carries.Filter)
      )),
      // Quorum
      Page(Quorum, "round.quorum.title", "RoundQuorumController.page", views = Seq("round/quorum"), takesFilter = true, takesOrigin = true, defaultBack = Some(Stat), viewers = Acting, phases = Phase.givenOut, controls = Seq(
        Stay("round-quorum-choose", Label("round.quorum.show"), get = Some("RoundQuorumController.page")),
        Button("round-quorum-form", Label("round.quorum.confirm"), "RoundQuorumController.change", Landing.Origin, Landing.On(Quorum), carries = Carries.PassAndFilter, after = Some("round-quorum-choose")),
        Back("round-quorum-back", Label("back", generic = true))
      )),
      // AddJuror
      Page(AddJuror, "round.juror.add", "RoundJurorsController.addPage", also = Seq("round.juror.share"), views = Seq("round/addJuror"), takesFilter = true, takesOrigin = true, defaultBack = Some(Stat), viewers = Acting, phases = Phase.givenOut ++ (Phase.setup - Phase.Matching), controls = Seq(
        Stay("round-juror-add-choose", Label("round.juror.add.show"), get = Some("RoundJurorsController.addPage")),
        Button("round-juror-add-form", Label("round.juror.add.confirm"), "RoundJurorsController.add", Landing.Origin, Landing.On(AddJuror), carries = Carries.PassAndFilter, after = Some("round-juror-add-choose")),
        Link("round-juror-add-next", Label("round.juror.add.next.round", generic = true), Stat, shown = Shown(when = Some("rounds created from this one: their statistics"))),
        Back("round-juror-add-back", Label("back", generic = true))
      )),
      // Reassign
      Page(Reassign, "round.juror.reassign", "RoundJurorsController.reassignPage", views = Seq("round/reassignJuror"), takesFilter = true, takesOrigin = true, defaultBack = Some(Stat), viewers = Acting, phases = Set[Phase](Phase.Open), controls = Seq(
        Stay("round-juror-reassign-choose", Label("round.juror.reassign.show"), get = Some("RoundJurorsController.reassignPage")),
        Button("round-juror-reassign-form", Label("round.juror.reassign.confirm"), "RoundJurorsController.reassign", Landing.Origin, Landing.On(Reassign), carries = Carries.PassAndFilter, after = Some("round-juror-reassign-choose")),
        Back("round-juror-reassign-back", Label("back", generic = true))
      )),
      // Conflicts
      Page(Conflicts, "coi.round.title", "RoundConflictsController.page", views = Seq("round/conflicts"), takesFilter = true, takesOrigin = true, defaultBack = Some(Form), defaultBackFor = Map(Viewer.Organizer -> Stat), viewers = Acting + Viewer.Organizer, phases = Phase.all.toSet, controls = Seq(
        Link("round-setup-state-link-review", Label("round.next.files"), Review, shown = Shown(phases = Some(Set[Phase](Phase.Matching, Phase.NoFiles)), view = Some("round/setupState"))),
        Link("round-setup-state-link-review-organizer", Label("round.next.files"), Review, shown = Shown(viewers = Some(Set[Viewer](Viewer.Organizer)), phases = Some(Set[Phase](Phase.Unfinished, Phase.Ready)), view = Some("round/setupState"))),
        Link("round-setup-state-link-form", Label("edit.round.n"), Form, Carries.Filter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Set[Phase](Phase.Unfinished)), view = Some("round/setupState"))),
        Link("round-setup-state-link-jurors", Label("round.review.distribute"), Jurors, Carries.Filter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Set[Phase](Phase.Ready)), view = Some("round/setupState"))),
        Button("coi-round-stop", Label("round.stop"), "RoundController.setRound", Landing.On(Conflicts), Landing.On(Conflicts), carries = Carries.PassAndFilter, becomes = Some(Becomes.To(Phase.Stopped)), shown = Shown(viewers = Some(Acting), phases = Some(Set[Phase](Phase.Open)))),
        Button("coi-disqualify", Label("coi.disqualify"), "RoundConflictsController.disqualify", Landing.On(Conflicts), Landing.On(Conflicts), carries = Carries.PassAndFilter, shown = Shown(viewers = Some(Acting), when = Some("files with a conflict of interest; in every phase, with the reason it would be refused above it"))),
        Button("coi-requalify", Label("coi.requalify"), "RoundConflictsController.requalify", Landing.On(Conflicts), Landing.On(Conflicts), carries = Carries.PassAndFilter, shown = Shown(viewers = Some(Acting), when = Some("disqualified files; in every phase, with the reason it would be refused above it"))),
        Back("coi-round-back", Label("back", generic = true))
      )),
      // SourceEdit
      Page(SourceEdit, "round.source.edit.link", "RoundSourcePreviewController.edit", views = Seq("round/sourceEdit"), takesFilter = true, takesOrigin = true, defaultBack = Some(Review), viewers = Acting, phases = Phase.givenOut ++ Phase.held, controls = Seq(
        Button("round-source-preview-submit", Label("round.source.preview.submit"), "RoundSourcePreviewController.preview", Landing.On(Preview), Landing.On(SourceEdit), carries = Carries.PassAndFilter),
        Back("round-source-edit-cancel", Label("cancel", generic = true))
      )),
      // Preview
      Page(Preview, "round.source.preview.title", "RoundSourcePreviewController.page", backKey = Some("round.source.preview.back"), also = Seq("round.review.source.change.view"), views = Seq("round/sourcePreview", "round/applyForm"), takesFilter = true, takesOrigin = true, defaultBack = Some(Review), viewers = Acting + Viewer.Organizer, phases = Free, controls = Seq(
        Back("round-source-preview-back-link", Label("back", generic = true)),
        Link("round-source-preview-edit-again", Label("round.source.edit.link"), SourceEdit, Carries.PassAndFilter, shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), when = Some("the preview is out of date or was refused"))),
        Button("round-source-preview-again", Label("round.source.preview.again"), "RoundSourcePreviewController.preview", Landing.On(Preview), Landing.On(Preview), carries = Carries.PassAndFilter, shown = Shown(viewers = Some(Acting), when = Some("the preview is out of date"))),
        Button("round-source-apply-submit", Label("round.source.apply.submit"), "RoundSourcePreviewController.applyChange", Landing.On(Preview), Landing.On(Preview), carries = Carries.PassAndFilter, shown = Shown(viewers = Some(Acting), phases = Some(Free - Phase.FrozenForOther), view = Some("round/applyForm"))),
        Link("round-source-preview-list", Label("round.source.show.all", generic = true), Lines, shown = Shown(when = Some("a file list is the proposed source"))),
        Link("round-source-preview-conflicts", Label("round.source.preview.conflicts"), Conflicts, Carries.PassAndFilter, shown = Shown(when = Some("on the conflicts tab"))),
        Stay("round-source-preview-tab", Label("round.source.preview.tab", text = Some("its tabs"), generic = true), get = Some("RoundSourcePreviewController.page"))
      )),
      // Lines
      Page(Lines, "round.source.page.title", "RoundSourceController.browse", views = Seq("roundSource", "snippets/roundSource"), viewers = Set[Viewer](Viewer.Admin, Viewer.Organizer), controls = Seq(
        Link("round-source-preview", Label("round.source.preview.back"), Preview, shown = Shown(phases = Some(Phase.givenOut), when = Some("a preview's proposed list"))),
        Link("round-source-review", Label("round.review"), Review, shown = Shown(when = Some("the round's own list"))),
        Stay("round-source-tab", Label("round.source.tab", text = Some("its tabs"), generic = true), get = Some("RoundSourceController.browse"))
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
