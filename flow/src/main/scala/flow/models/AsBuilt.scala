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

  /** Why the wait box's link to the Rounds page opens in a new tab (rows 33 and 34 of the plan's findings table). */
  private val WaitBoxTab =
    "the job's row on the Rounds page in a new tab, so that the form's typed values stay where they are"

  /** Given out with no job on its own key: open, stopped, or frozen for another round's job or left so. */
  private val Free = Phase.givenOut + Phase.FrozenForOther + Phase.LeftFrozen

  /** Why the Rounds row's next step's button and its menu of tabs link one page twice. */
  private val NextBesideMenu =
    "the row keeps its next step's button beside the menu of the round's tabs (design D §9, 1, the maintainer, 2026-12-04)"

  val Rounds = PageId("rounds")
  val Add = PageId("add")
  val Rules = PageId("rules")
  val Stat = PageId("stat")
  val Review = PageId("review")
  val Jurors = PageId("jurors")
  val Preview = PageId("preview")
  val Catalogue = PageId("catalogue")
  val Users = PageId("users")
  val Authors = PageId("authors")
  val ContestFiles = PageId("contestfiles")

  val model: FlowModel = FlowModel(
    title = "Round pages",
    proposed = false,
    commit = "4e8bc6da",
    entry = Map(Viewer.Admin -> Rounds, Viewer.Organizer -> Stat, Viewer.Root -> Rounds, Viewer.Juror -> Stat),
    next = Map(Phase.Matching -> Review, Phase.NoFiles -> Review, Phase.Unfinished -> Rules, Phase.Ready -> Jurors),
    nextSkip = Set(Add),
    ignoreRoutes = Set(
      "RoundController.roundStatCounts",
      "RoundController.newFilesCount",
      "RoundController.cutList",
      "JobController.status",
      "ImageController.roundImageCacheStatus",
      "RoundSourceController.entries",
      "RoundSourceController.report"
    ),
    unmodelled = Seq(
      Unmodelled("rounds",
        Seq("RoundImageCheckController.checkAll", "AuthorNormalizeController.start",
          "FirstUploadBackfillController.start"),
        "root's maintenance jobs"),
      Unmodelled("editRound", Seq("RoundController.rules", "RoundController.newRound", "RoundController.rounds"),
        "the form's own URL (Reset, a refused save's address) and the Rounds page's as Add round's Cancel and its jobs' return: Cancel is modelled as a Back"),
      Unmodelled("round/jurors/texts", Seq("RoundReviewController.jurors"), "the page's own URL (the texts' Reset form)"),
      Unmodelled("rounds", Seq("RoundController.rounds"), "the page's own URL for its filter bar and its jobs' return")
    ),
    // the round's header and menu (design D, step 3; controllers.RoundHeader, round/menu): on the four tabs' pages,
    // Statistics, File rules (the round form for those who administer the round, Round info's content for an organizer,
    // at one address since design D's step 5), the review page (Matching files) and Jurors and voting, and (part 2) on the
    // page of a tab, a preview (the tab that opened it; the source edit page retired in design D's step 5, part 2). A list's lines are Matching
    // files' lines tab since design D's step 4, part 3. On a page of a tab its tab is a link to the tab's page, marked, as
    // every other item. The new-round form (Add) shows
    // the header's three steps as text, with no link and no button, so nothing of the menu is on it. Its tabs are links
    // the header's controller builds (ViewScan does not see them in the template; AsBuiltMenuSpec holds them to
    // flow.RoundMenuRule); its buttons post this page as their origin and land back on it, but on a page no origin names
    // (noOrigin), which has none
    menu = Some(RoundMenu(
      items = Seq(
        // File rules, a tab: no origin (question B7 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md), the filter
        MenuItem(Rules, Label("round.tab.rules")),
        MenuItem(Review, Label("round.tab.files")),
        MenuItem(Jurors, Label("round.tab.jurors")),
        MenuItem(Stat,
          Label("statistics"))
      ),
      // on Matching files the buttons post the tab they are pressed on and land back on it (on its lines tab with the
      // version its address named, a preview's proposed list's too: its lines are for all the page's staff, the
      // maintainer's decision of 2026-12-08, which removed final fix W2's landing on the first tab)
      buttons = Seq(
        Button("round-start-stop", Label("round.start"), "RoundController.setRound", Landing.Origin, Landing.Origin,
          carries = Carries.OriginAndFilter, becomes = Some(Becomes.Toggle),
          shown = Shown(viewers = Some(Acting), phases = Some(Phase.givenOut ++ Phase.held))),
        Button("round-release-freeze", Label("round.freeze.release"), "RoundJurorsController.releaseFreeze",
          Landing.Origin, Landing.Origin, carries = Carries.OriginAndFilter,
          shown = Shown(viewers = Some(Set[Viewer](Viewer.Root)), phases = Some(Set[Phase](Phase.LeftFrozen)))),
        Button("round-job-abandon", Label("round.membership.abandon"), "RoundMembershipJobController.abandon",
          Landing.Origin, Landing.Origin, carries = Carries.OriginAndFilter,
          shown = Shown(viewers = Some(Set[Viewer](Viewer.Root)), phases = Some(Phase.givenOut ++ Phase.held),
            when = Some("a change of its files or of its jurors per file that failed after saving: its reason asked")))
      ),
      on = Set(Stat, Rules, Review, Jurors, Preview),
      // no RoundOrigin names them (an origin is a fixed word; a preview is addressed by an id): no button in their
      // header
      noOrigin = Set(Preview),
      // a preview in the round's frame without the bar of rounds (question A7 of
      // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): the tabs it links have no link back to it, by design;
      // File rules too since it has no Back (question B7)
      accept = Seq(Rules, Jurors, Stat).map(to =>
        (Preview, to) ->
          "a preview is reopened from Matching files' line of the latest change; the tabs link no preview (question A7)").toMap
    )),
    pages = Seq(
      // Rounds
      Page(Rounds, "rounds", "RoundController.rounds", backKey = Some("round.back.rounds"),
        views = Seq("rounds", "round/tabsMenu"), takesFilter = true, inTopMenu = true, viewers = Acting,
        phases = Phase.all.toSet,
        controls = Seq(
          Link("add-round", Label("add.round"), Add, Carries.Filter),
          // the round's name (design D, step 6; question C1 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): while
          // the round is set up its current step (flow.RoundMenuRule.nameTab), else Statistics; its address the tab's as
          // controllers.RoundHeader builds it (built: no route in the template), with the filter
          Link("round-name-link", Label("round.links.round", generic = true), Review, Carries.Filter,
            shown = Shown(phases = Some(Set[Phase](Phase.Matching, Phase.NoFiles)),
              when = Some("the round's name: its files being matched, or none matched"), built = true)),
          Link("round-name-link", Label("round.links.round", generic = true), Rules, Carries.Filter,
            shown = Shown(phases = Some(Set[Phase](Phase.Unfinished)),
              when = Some("the round's name: a re-apply that did not finish"), built = true)),
          Link("round-name-link", Label("round.links.round", generic = true), Jurors, Carries.Filter,
            shown = Shown(phases = Some(Set[Phase](Phase.Ready)), when = Some("the round's name: its files checked"),
              built = true)),
          Link("round-name-link", Label("round.links.round", generic = true), Stat, Carries.Filter,
            shown = Shown(phases = Some(Phase.givenOut),
              when = Some(
                "the round's name: given out (and in the phases the model walks no link in, being created or held)"),
              built = true)),
          // beside the name, one button that opens the menu of the round's tabs (question C2, option (a)): a Bootstrap dropdown
          // of links, the tabs the round's frame has for the viewer (controllers.RoundHeader's tabs, flow.RoundMenuRule), each
          // a click after the button's; a tab not open yet is text with its reason
          Stay("round-tabs-menu", Label("rounds.tabs.menu", generic = true),
            shown = Shown(when = Some("beside the round's name: opens the menu of its tabs"),
              view = Some("round/tabsMenu"))),
          Link("round-tab-rules", Label("round.tab.rules"), Rules, Carries.Filter,
            shown = Shown(view = Some("round/tabsMenu"), built = true), after = Some("round-tabs-menu")),
          Link("round-tab-files", Label("round.tab.files"), Review, Carries.Filter,
            shown = Shown(view = Some("round/tabsMenu"), built = true), after = Some("round-tabs-menu")),
          Link("round-tab-jurors", Label("round.tab.jurors"), Jurors, Carries.Filter,
            shown = Shown(phases = Some(Phase.givenOut + Phase.Ready),
              when = Some("its files checked; before, text with its reason"), view = Some("round/tabsMenu"),
              built = true),
            after = Some("round-tabs-menu")),
          Link("round-tab-stat", Label("statistics"), Stat, Carries.Filter,
            shown = Shown(view = Some("round/tabsMenu"), built = true), after = Some("round-tabs-menu")),
          // the next step's button of a round being set up, named as the page it opens (question C3)
          Link("round-start-check-files", Label("round.next.files"), Review, Carries.Filter,
            shown = Shown(phases = Some(Set[Phase](Phase.Matching, Phase.NoFiles)), accept = Some(NextBesideMenu))),
          Link("round-start-settings", Label("round.next.rules"), Rules, Carries.Filter,
            shown = Shown(phases = Some(Set[Phase](Phase.Unfinished)), accept = Some(NextBesideMenu))),
          Link("round-start-distribute", Label("round.next.jurors"), Jurors, Carries.Filter,
            shown = Shown(phases = Some(Set[Phase](Phase.Ready)), accept = Some(NextBesideMenu))),
          // each round's source line: its Matching files, its lines tab where the source has lines, with the filter (design D, step 4, task 7)
          Link("round-source-summary", Label("round.source.lines", generic = true), Review, Carries.Filter,
            variant = Some("the source line"),
            shown = Shown(
              when = Some("the round's source line: its lines tab where the source has lines, else the first tab"),
              view = Some("snippets/roundSource"))),
          // the count of its matching files while its jurors are next ("Matching files: N") is text: the menu's Matching files
          // leads there (one way to each page, the fix round of PR #362)
          Button("round-start-stop", Label("rounds.action.start"), "RoundController.setRound", Landing.On(Rounds),
            Landing.On(Rounds), carries = Carries.Filter, becomes = Some(Becomes.Toggle),
            shown = Shown(phases = Some(Phase.givenOut ++ Phase.held))),
          // the links to the round's disqualified files and conflicts of interest: Matching files' Disqualified tab (design D, step 4, part 2; before, the page "Disqualified files"), with the filter, no origin
          Link("flash-coi-round", Label("coi.round.page.link"), Review, Carries.Filter,
            variant = Some("the Disqualified tab"), shown = Shown(when = Some("after a save that disqualified files"))),
          // root's release posts the Rounds page as its origin and the filter, so that it lands on the list as filtered (task C1)
          Button("round-release-freeze", Label("round.freeze.release"), "RoundJurorsController.releaseFreeze",
            Landing.On(Rounds), Landing.On(Rounds), carries = Carries.Filter,
            shown = Shown(viewers = Some(Set[Viewer](Viewer.Root)), phases = Some(Set[Phase](Phase.LeftFrozen)))),
          Button("round-find-again", Label("round.find.again"), "RoundController.findFilesAgain", Landing.On(Rounds),
            Landing.On(Rounds), carries = Carries.Filter,
            shown = Shown(phases = Some(Set[Phase](Phase.CreationCancelled, Phase.CreationIncomplete)),
              when = Some("its creation was to hold it in review, and it has no jurors"))),
          Button("round-job-abandon", Label("round.membership.abandon"), "RoundMembershipJobController.abandon",
            Landing.On(Rounds), Landing.On(Rounds), carries = Carries.Filter,
            shown = Shown(viewers = Some(Set[Viewer](Viewer.Root)), phases = Some(Phase.givenOut ++ Phase.held),
              when = Some("in its job's row: a change of its files or of its jurors per file that failed after saving")))
        )),
      // Add
      Page(Add, "add.round", "RoundController.newRound", views = Seq("editRound", "round/edit/waitBox"),
        takesFilter = true, takesOrigin = true, defaultBack = Some(Rounds), viewers = Set[Viewer](Viewer.Admin),
        controls = Seq(
          Button("round-form-save-find", Label("round.form.save.find"), "RoundController.saveRound", Landing.On(Review),
            Landing.On(Add), carries = Carries.Filter, becomes = Some(Becomes.To(Phase.Matching))),
          Back("round-form-cancel", Label("cancel", generic = true)),
          Link("round-form-wait-link", Label("round.wait.link"), Rounds, Carries.Filter, newTab = true,
            shown = Shown(when = Some("the save waits for another round's job"), view = Some("round/edit/waitBox"),
              accept = Some(WaitBoxTab)))
        )),
      // Rules: File rules at …/rounds/{id}/rules (design D, step 5, tasks B2 and B3 of
      // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md), named as its tab and the browser's title name it: its
      // sections (Name and track, Which files, Conflicts of interest, New and extra files, Local image cache), each open in
      // the round form where flow.RoundActions offers its action, read with the action's reason where it refuses it, read
      // where it hides it (controllers.RoundRulesPage): those who administer the round get the form, an organizer every
      // section read (round/rules/read). A tab: no origin, no Cancel (question B7); its Save lands back on it, a re-apply on
      // Matching files. The rating, the texts for the jurors and the jurors per file are Jurors and voting's (question B3)
      // given out (task B5 of the plan): each section its own form, the source edit page's form its Which files, so the
      // links named "Edit source and filters…" (Matching files', a preview's) name this page's section
      Page(Rules, "round.tab.rules", "RoundController.rules", backKey = Some("round.back.form"),
        also = Seq("round.source.edit.link"),
        views = Seq("editRound", "round/edit/imageFiltering", "round/edit/waitBox", "round/rules/read",
          "round/rules/filesRead", "round/rules/readRows", "round/rules/coiLinks"),
        takesFilter = true, viewers = Acting + Viewer.Organizer, phases = Phase.all.toSet,
        controls = Seq(
          // the bar of rounds (the round's frame, round/frame; part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md):
          // each round's link to the same tab of that round, with the filter; built by controllers.RoundFrame, not written in
          // a template (no route for the view scan, as the menu's links); an organizer's too since task B3
          Stay("round-stat-rounds", Label("rounds", text = Some("the bar of rounds"), generic = true),
            carries = Carries.Filter,
            shown = Shown(when = Some("each round's File rules, the current one marked"), view = Some("round/frame"))),
          // the lineage links, with the filter since task B3 (finding 20): not compared by the view scan's V2 (snippets/roundLinks
          // builds the href in a def)
          Link("round-links", Label("round.links.round", generic = true), Stat, Carries.Filter,
            shown = Shown(when = Some("the rounds it was created from, and those created from it"),
              view = Some("snippets/roundLinks"))),
          // the source line, where the files section is read: Matching files, its lines tab where the source has lines, with the
          // filter (design D, step 4, tasks 6 and 7); for an organizer in every phase, for an admin where the section's action
          // is not offered (its files being found, a round held by its job; given out, Which files is its own form, task B5)
          Link("round-form-source-lines", Label("round.source.lines", generic = true), Review, Carries.Filter,
            variant = Some("the source line"),
            shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)),
              phases = Some(Set[Phase](Phase.Matching, Phase.Open, Phase.Stopped)),
              when = Some("the files section read: while its files are matched, and given out where its preview is refused (a change half applied, the open round to an admin who judges it, a retired contest; and in phases the model walks no link in, a round held by its job or frozen while busy): its lines tab where the source has lines, else the first tab"),
              view = Some("snippets/roundSource"))),
          Link("round-rules-source", Label("round.source.lines", generic = true), Review, Carries.Filter,
            variant = Some("the source line"),
            shown = Shown(viewers = Some(Set[Viewer](Viewer.Organizer)),
              when = Some("the files section, read: its lines tab where the source has lines, else the first tab"),
              view = Some("snippets/roundSource"))),
          // the previous rounds and the rounds left out, read: their File rules, with the filter
          Stay("round-rules-rounds", Label("round.links.round", generic = true), get = Some("RoundController.rules"),
            carries = Carries.Filter,
            shown = Shown(
              when = Some(
                "the files section read: its previous rounds and the rounds it leaves out, on their File rules"),
              view = Some("round/rules/readRows"))),
          Button("round-form-reapply", Label("round.form.reapply"), "RoundController.saveRound", Landing.On(Review),
            Landing.On(Rules), carries = Carries.Filter, becomes = Some(Becomes.To(Phase.Matching)),
            shown = Shown(viewers = Some(Acting), phases = Some(Phase.setup - Phase.Matching))),
          Button("round-form-save", Label("save", generic = true), "RoundController.saveRound", Landing.On(Rules),
            Landing.On(Rules), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting), phases = Some(Phase.all.toSet -- (Phase.setup - Phase.Matching)),
              when = Some("the one form's Save; given out, Name and track's own form's"))),
          // given out, each section its own form (task B5 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): Which
          // files, the source edit page's form, to the preview with this page as its origin; the conflicts' own Save; New and
          // extra files' "Give out the files". Open where flow.RoundActions offers each, read with its reason else
          Button("round-source-preview-submit", Label("round.source.preview.submit"),
            "RoundSourcePreviewController.preview", Landing.On(Preview), Landing.On(Rules),
            carries = Carries.OriginAndFilter,
            shown = Shown(viewers = Some(Acting), phases = Some(Free),
              when = Some("Which files of a round given out: its own form"))),
          Button("round-coi-save", Label("save", generic = true), "RoundController.saveRound", Landing.On(Rules),
            Landing.On(Rules), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting), phases = Some(Free),
              when = Some("the conflicts of interest of a round given out: its own form"))),
          Button("round-new-files", Label("round.rules.save.new.files"), "RoundController.saveRound", Landing.On(Rules),
            Landing.On(Rules), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting), phases = Some(Free),
              when = Some("New and extra files of a round given out: its own form"))),
          // the rating written by the form's save where it writes it (part 3 of docs/plans/2026-12-04-jurors-and-voting.md, task 7): a round held in review, its vote type and highest rate posted as stored (hidden fields; step 3 chooses them). Given out, the form has no rating (Jurors and voting's Rating section saves it), and drops a posted one
          Button("round-rating-save", Label("round.form.reapply"), "RoundController.saveRound", Landing.On(Review),
            Landing.On(Rules), carries = Carries.Filter, becomes = Some(Becomes.To(Phase.Matching)),
            shown = Shown(viewers = Some(Acting), phases = Some(Phase.setup - Phase.Matching),
              when = Some("the vote type and the highest rate, posted as stored and written with the re-apply; a round in review whose only vote rows are of rate 0 has Save instead, which writes them too"))),
          Button("round-cache-start", Label("local.image.cache", generic = true), "ImageController.startRoundImageCache",
            Landing.On(Rules), Landing.On(Rules), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting), phases = Some(Phase.all.toSet -- Phase.setup - Phase.Distributing))),
          // the conflicts of interest's section: the round's disqualified files, counted, and its conflicts of interest, on
          // Matching files' Disqualified tab, with the filter, for an admin and an organizer
          Link("round-rules-files-dq-link", Label("round.info.files.dq", text = Some("N disqualified"), generic = true),
            Review, Carries.Filter, variant = Some("the Disqualified tab"),
            shown = Shown(when = Some("disqualified files"), view = Some("round/rules/coiLinks"))),
          Link("round-rules-conflicts-link", Label("coi.round.link"), Review, Carries.Filter,
            variant = Some("the Disqualified tab"), shown = Shown(view = Some("round/rules/coiLinks"))),
          // no criteria catalogue link: the criteria are on Jurors and voting (question B3)
          Link("round-form-wait-link", Label("round.wait.link"), Rounds, Carries.Filter, newTab = true,
            shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)),
              when = Some("the save waits for another round's job"), view = Some("round/edit/waitBox"),
              accept = Some(WaitBoxTab)))
        )),
      // Stat
      Page(Stat, "statistics", "RoundController.roundStat", backKey = Some("round.juror.add.back"),
        views = Seq("roundStat", "roundStatTable", "round/statActions"), takesFilter = true, inTopMenu = true,
        viewers = Acting + Viewer.Organizer, phases = Phase.all.toSet,
        controls = Seq(
          // the bar of rounds (the round's frame, round/frame; part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md):
          // each round's link to the same tab of that round, with the filter; built by controllers.RoundFrame, not written in
          // a template (no route for the view scan, as the menu's links)
          Stay("round-stat-rounds", Label("rounds", text = Some("the bar of rounds"), generic = true),
            carries = Carries.Filter,
            shown = Shown(when = Some("each round's Statistics, the current one marked"), view = Some("round/frame"))),
          // a page to read (part 2 of docs/plans/2026-12-04-jurors-and-voting.md): the jury's changes are made on Jurors and voting only; Pause/Resume as flow.RoundActions has it
          Button("round-juror-pause", Label("juror.pause.resume"), "RoundController.setRoundUser", Landing.On(Stat),
            Landing.On(Stat), carries = Carries.OriginAndFilter,
            shown = Shown(viewers = Some(Acting), phases = Some(Free),
              when = Some("held by a job, each juror's state and the reason instead"), view = Some("roundStatTable"))),
          Link("round-conflicts-link", Label("coi.round.page.link"), Review, Carries.Filter,
            variant = Some("the Disqualified tab")),
          // the lineage links, with the filter as on the other tabs (finding F1): not compared by the view scan's V2
          // (snippets/roundLinks builds the href in a def); RoundLinksSpec holds their markup, with the filter and without
          Stay("round-links", Label("round.links.round", generic = true), get = Some("RoundController.roundStat"),
            carries = Carries.Filter,
            shown = Shown(when = Some("the rounds it was created from, and those created from it: their statistics"),
              view = Some("snippets/roundLinks"))),
          Link("round-authors-link", Label("authors.round.link"), Authors, Carries.Filter),
          Link("round-deleted-files",
            Label("round.stat.deleted", text = Some("the count of files deleted on Commons"), generic = true),
            ContestFiles,
            shown = Shown(when = Some("files deleted on Commons")))
        )),
      // Review
      // named as its tab and the browser's title name it, "Matching files" (design D, step 3): the page no longer says
      // "Round files" or "Check the files". Root opens it too (RoundReviewController.mayView), in every phase, as
      // Statistics and the form: the header's buttons are shown there in each phase they are offered in
      // its Disqualified tab (design D, step 4, part 2): the tables of the page "Disqualified files" before it, with Disqualify and Requalify where flow.RoundActions offers them (an open or a stopped round since part 3 of docs/plans/2026-12-06-disqualify-open-round.md), their reason in their place elsewhere; the header's Stop lands back on the tab
      // its lines tab (design D, step 4, part 3): a list version's lines, the page "File list of round N" before it (its address a redirect); a proposed list's "Back to Preview of a file change"; the header's buttons land back on the tab
      Page(Review, "round.tab.files", "RoundReviewController.files", backKey = Some("round.back.review"),
        views = Seq("roundReviewHead", "round/nextStep", "round/files/disqualified", "round/files/lines",
          "round/files/repair"),
        takesFilter = true, viewers = Acting + Viewer.Organizer, phases = Phase.all.toSet,
        controls = Seq(
          // the bar of rounds (the round's frame, round/frame; part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md):
          // each round's link to the same tab of that round, with the filter; built by controllers.RoundFrame, not written in
          // a template (no route for the view scan, as the menu's links)
          Stay("round-stat-rounds", Label("rounds", text = Some("the bar of rounds"), generic = true),
            carries = Carries.Filter,
            shown = Shown(
              when = Some("each round's Matching files, its first tab (nothing of this page's tab of files, page or place carried), the current one marked"),
              view = Some("round/frame"))),
          // the step's own Next button (design D keeps it, round-review-next), beside the menu's step 3
          Link("round-review-distribute-link", Label("round.next.jurors"), Jurors, Carries.Filter,
            shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)), phases = Some(Set[Phase](Phase.Ready)),
              view = Some("round/nextStep"),
              accept = Some("the step's own Next button, its main action (decided 2026-11-25), beside the menu's step 3 (design D's reason, finding 16: task C3)"))),
          // no "Edit source and filters…" beside the source since design D's step 6 (D2, the maintainer, 2026-12-09): File
          // rules' Which files is the round's tab; round/sourceEditNote says only why a change can't be made now
          Link("round-review-source-change", Label("round.review.source.change.view"), Preview, Carries.OriginAndFilter,
            shown = Shown(phases = Some(Phase.givenOut),
              when = Some("its source or filters were changed, or a change previewed; not on the lines tab of that preview's proposed list, where the line has no link"))),
          Stay("round-review-source-lines", Label("round.source.lines", generic = true),
            get = Some("RoundReviewController.files"), carries = Carries.Filter,
            shown = Shown(
              when = Some("the source line, where the source has lines: from the other tabs the lines tab; on the lines tab of an older or a proposed version the current version's lines; text on the lines tab of the current version and for a source without lines"),
              view = Some("snippets/roundSource"))),
          // the lines tab's own: back to a proposed list's preview, with the origin and the filter the preview passed; its sub-tabs and pager
          // its own variant: on that tab the head's latest-change line about the same preview drops its link (task 8, ruling A1), so the page never links one preview twice
          Link("round-source-preview", Label("round.source.preview.back"), Preview, Carries.PassAndFilter,
            variant = Some("a proposed list's own preview"),
            shown = Shown(phases = Some(Phase.givenOut),
              when = Some("on the lines tab: a preview's proposed list, for a viewer who may open the preview (not a staff member who judges the open round; the head's latest-change line about that preview without its link there)"),
              view = Some("round/files/lines"),
              accept = Some("the lines tab of a proposed list is a side page of its preview: it returns to the preview as the preview was opened, with its own origin, so the preview's Back goes where it went (task 8, ruling A2)"))),
          Stay("round-source-tab", Label("round.source.tab", text = Some("the lines tab's sub-tabs"), generic = true),
            get = Some("RoundReviewController.files"), carries = Carries.Filter,
            shown = Shown(
              when = Some("with the version named and the sub-tab; while a proposed list is shown with its Back to Preview of a file change also the preview's origin (with its pager and its link in the page's tabs)"),
              view = Some("round/files/lines"))),
          Stay("round-review-conflicts", Label("round.review.conflicts", generic = true),
            get = Some("RoundReviewController.files"), carries = Carries.Filter,
            shown = Shown(when = Some("conflicts of interest among its files, on the In and Deleted tabs: the Disqualified tab's section of them"))),
          // part 2 of docs/plans/2026-12-06-disqualify-open-round.md: Disqualify takes the people ticked (their files on every page),
          // Requalify the files ticked on a page, and "Requalify the N files whose conflict has ended" is the requalify action
          // with another selection (every disqualified conflict whose author is no one's now); both tables paged at 100, each
          // pager under its table keeping the other's page, the tab and the filter (round-dq-pager)
          Button("coi-disqualify", Label("coi.disqualify"), "RoundConflictsController.disqualify", Landing.On(Review),
            Landing.On(Review), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting), phases = Some(Set[Phase](Phase.Open, Phase.Stopped)),
              when = Some("on the Disqualified tab, under its table of the people whose files are conflicts of interest; refused, the reason in its place"),
              view = Some("round/files/disqualified"))),
          Button("coi-requalify", Label("coi.requalify"), "RoundConflictsController.requalify", Landing.On(Review),
            Landing.On(Review), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting), phases = Some(Set[Phase](Phase.Open, Phase.Stopped)),
              when = Some(
                "on the Disqualified tab, under a page of its disqualified files; refused, the reason in its place"),
              view = Some("round/files/disqualified"))),
          Button("coi-requalify-ended",
            Label("coi.requalify.ended.other", text = Some("Requalify the N files whose conflict has ended")),
            "RoundConflictsController.requalify", Landing.On(Review), Landing.On(Review), carries = Carries.Filter,
            shown = Shown(viewers = Some(Acting), phases = Some(Set[Phase](Phase.Open, Phase.Stopped)),
              when = Some("on the Disqualified tab, beside Requalify, while a disqualified conflict of interest's author is no one's now"),
              view = Some("round/files/disqualified"))),
          Stay("round-dq-pager",
            Label("coi.pager.matches", text = Some("the Disqualified tab's two pagers"), generic = true),
            get = Some("RoundReviewController.files"), carries = Carries.Filter,
            shown = Shown(when = Some("under the conflicts' table and under the disqualified files' table, each where it has more than a page: the tab at the other table's page"))),
          // the lineage links: snippets/roundLinks builds their href in a def (`statUrl`, the filter the page passes), so the
          // view scan's V2 compares no `round-links` row (the round form's, the statistics' and this one); controllers.
          // RoundFilesPageSpec holds this page's, with the filter
          Link("round-links", Label("round.links.round", generic = true), Stat, Carries.Filter,
            shown = Shown(when = Some("the rounds it was created from, and those created from it"),
              view = Some("snippets/roundLinks"))),
          Stay("round-review-tab",
            Label("round.review.tab",
              text = Some("its tabs (In the round, Deleted on Commons, Disqualified, List lines)"), generic = true),
            get = Some("RoundReviewController.files")),
          // root's repair of the round's file list (design D, step 4, task 7; Round info's before), on the first tab, in every phase
          Button("round-files-repair", Label("round.images.check"), "RoundImageCheckController.checkRound",
            Landing.On(Review), Landing.On(Review), carries = Carries.OriginAndFilter,
            shown = Shown(viewers = Some(Set[Viewer](Viewer.Root)),
              when = Some("on the first tab, In the round, with the latest repair's state"),
              view = Some("round/files/repair")))
        )),
      // Jurors
      Page(Jurors, "round.tab.jurors", "RoundReviewController.jurors", backKey = Some("round.back.jurors"),
        also = Seq("round.setup.step.3", "round.next.jurors"),
        views = Seq("round/jurorsForm", "round/jurors/juryTable", "round/jurors/addJuror", "round/jurors/reassignJuror",
          "round/jurors/perFile", "round/jurors/quorum", "round/jurors/share", "round/jurors/rating",
          "round/jurors/texts"),
        takesFilter = true, viewers = Acting, phases = Phase.givenOut ++ Phase.held + Phase.Ready,
        controls = Seq(
          // the bar of rounds (the round's frame, round/frame; part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md):
          // each round's link to the same tab of that round, with the filter; built by controllers.RoundFrame, not written in
          // a template (no route for the view scan, as the menu's links)
          Stay("round-stat-rounds", Label("rounds", text = Some("the bar of rounds"), generic = true),
            carries = Carries.Filter,
            shown = Shown(
              when = Some("each round's Jurors and voting (a round not given out yet: its own content in its phase), the current one marked"),
              view = Some("round/frame"))),
          Button("round-jurors-form", Label("round.review.distribute"), "RoundReviewController.distribute",
            Landing.On(Stat), Landing.On(Jurors), carries = Carries.Filter, becomes = Some(Becomes.To(Phase.Open)),
            shown = Shown(phases = Some(Set[Phase](Phase.Ready)))),
          // the jurors form's vote type and highest rate, editable as the rule allows and saved with Distribute (disabled while no file matched or a re-apply did not finish: then the round form's Re-apply writes them)
          Button("round-rating-save", Label("round.review.distribute"), "RoundReviewController.distribute",
            Landing.On(Stat), Landing.On(Jurors), carries = Carries.Filter, becomes = Some(Becomes.To(Phase.Open)),
            shown = Shown(phases = Some(Set[Phase](Phase.Ready)),
              when = Some("the jurors form's vote type and highest rate, saved with Distribute"))),
          Link("round-jurors-invite", Label("round.review.jurors.invite"), Users,
            shown = Shown(phases = Some(Set[Phase](Phase.Ready)), when = Some("the contest has no jurors"))),
          Link("criteria-catalogue", Label("criteria.catalogue"), Catalogue, newTab = true,
            shown = Shown(phases = Some(Set[Phase](Phase.Ready)))),
          // given out: the statistics' table and its actions row (part 1 of docs/plans/2026-12-04-jurors-and-voting.md)
          Button("round-juror-pause", Label("juror.pause.resume"), "RoundController.setRoundUser", Landing.On(Jurors),
            Landing.On(Jurors), carries = Carries.OriginAndFilter,
            shown = Shown(phases = Some(Free),
              when = Some("in the Jurors section; held by a job, each juror's state and the reason instead"),
              view = Some("roundStatTable"))),
          // part 2: the jury's changes in place, each a GET of the page opening its section's preview, then its confirm, landing back here
          Stay("round-juror-add-choose", Label("round.juror.add", generic = true),
            get = Some("RoundReviewController.jurors"),
            shown = Shown(phases = Some(Phase.givenOut),
              when = Some(
                "under the jurors' table, a juror chosen: its preview opens in place; refused, the reason in its place"),
              view = Some("round/jurors/addJuror"))),
          Stay("round-juror-share", Label("round.juror.share", generic = true),
            get = Some("RoundReviewController.jurors"), carries = Carries.Filter,
            shown = Shown(phases = Some(Phase.givenOut), when = Some("a paused juror: the add's preview opens in place"),
              view = Some("roundStatTable"))),
          Button("round-juror-add-form", Label("round.juror.add.confirm"), "RoundJurorsController.add",
            Landing.On(Jurors), Landing.On(Jurors), carries = Carries.Filter, after = Some("round-juror-add-choose"),
            says = Some("Each juror's share changed. Check the directions and the deadline below."),
            shown = Shown(phases = Some(Phase.givenOut), when = Some("the add's preview, its Resume for a paused juror"),
              view = Some("round/jurors/addJuror"))),
          Link("round-juror-add-next", Label("round.juror.add.next.round", generic = true), Stat, Carries.Filter,
            shown = Shown(phases = Some(Phase.givenOut),
              when = Some("the add's preview: the rounds created from this one, their statistics"),
              view = Some("round/jurors/addJuror"))),
          Stay("round-juror-add-cancel", Label("cancel", generic = true), get = Some("RoundReviewController.jurors"),
            carries = Carries.Filter,
            shown = Shown(phases = Some(Phase.givenOut), when = Some("the add's preview"),
              view = Some("round/jurors/addJuror"))),
          Stay("round-juror-reassign", Label("round.juror.reassign", generic = true),
            get = Some("RoundReviewController.jurors"), carries = Carries.Filter,
            shown = Shown(phases = Some(Set[Phase](Phase.Open)),
              when = Some("a juror with unrated files: the reassign's preview opens in place"),
              view = Some("roundStatTable"))),
          Stay("round-juror-reassign-choose", Label("round.juror.reassign.show"),
            get = Some("RoundReviewController.jurors"),
            shown = Shown(phases = Some(Set[Phase](Phase.Open)),
              when = Some("the reassign's preview: the receivers ticked"), view = Some("round/jurors/reassignJuror"))),
          Button("round-juror-reassign-form", Label("round.juror.reassign.confirm"), "RoundJurorsController.reassign",
            Landing.On(Jurors), Landing.On(Jurors), carries = Carries.Filter, after = Some("round-juror-reassign"),
            says = Some("Each juror's share changed. Check the directions and the deadline below."),
            shown = Shown(phases = Some(Set[Phase](Phase.Open)), when = Some("the reassign's preview"),
              view = Some("round/jurors/reassignJuror"))),
          Stay("round-juror-reassign-cancel", Label("cancel", generic = true), get = Some("RoundReviewController.jurors"),
            carries = Carries.Filter,
            shown = Shown(phases = Some(Phase.givenOut), when = Some("the reassign's preview, or why it is refused"),
              view = Some("round/jurors/reassignJuror"))),
          Stay("round-quorum-choose", Label("round.quorum.change", generic = true),
            get = Some("RoundReviewController.jurors"),
            shown = Shown(phases = Some(Phase.givenOut),
              when = Some("in the Jurors per file section, the round's number chosen first; a number chosen: its preview opens in place; no juror who can take files: why not, in its place"),
              view = Some("round/jurors/perFile"))),
          Button("round-quorum-form", Label("round.quorum.confirm"), "RoundQuorumController.change", Landing.On(Jurors),
            Landing.On(Jurors), carries = Carries.Filter, after = Some("round-quorum-choose"),
            says = Some("Each juror's share changed. Check the directions and the deadline below."),
            shown = Shown(phases = Some(Phase.givenOut), when = Some("the jurors per file's preview"),
              view = Some("round/jurors/quorum"))),
          Stay("round-quorum-cancel", Label("cancel", generic = true), get = Some("RoundReviewController.jurors"),
            carries = Carries.Filter,
            shown = Shown(phases = Some(Phase.givenOut), when = Some("the jurors per file's preview"),
              view = Some("round/jurors/quorum"))),
          // part 3: the Rating section's one Save, shown where RoundActions offers what it saves: the vote type and the highest rate until the first cast vote, or a rated round's file score, worst mark and criteria (the round form's save of them before; RoundJurorsPage.ratingSaveShown)
          Button("round-rating-save", Label("save", generic = true), "RoundReviewController.saveRating",
            Landing.On(Jurors), Landing.On(Jurors), carries = Carries.Filter,
            says = Some("The rating of round N is saved. Jurors who haven't voted in the round yet will see a notice of the change on its gallery, and a page left open will ask them to reload it when they vote."),
            shown = Shown(phases = Some(Set[Phase](Phase.Open, Phase.Stopped)),
              when = Some("the Rating section: the vote type and the highest rate, until the first vote is cast"),
              view = Some("round/jurors/rating"))),
          Button("round-form-save", Label("save", generic = true), "RoundReviewController.saveRating", Landing.On(Jurors),
            Landing.On(Jurors), carries = Carries.Filter,
            shown = Shown(phases = Some(Phase.givenOut ++ Phase.held),
              when = Some("the Rating section of a rated round: its file score, worst mark and criteria, each with the round form's lock"),
              view = Some("round/jurors/rating"))),
          Link("criteria-catalogue", Label("criteria.catalogue"), Catalogue, newTab = true,
            shown = Shown(phases = Some(Set[Phase](Phase.Stopped)),
              when = Some(
                "the Rating section of a rated round whose criteria can still change (stopped before its first vote)"),
              view = Some("round/edit/criteriaFields"))),
          Button("round-texts-save", Label("save", generic = true), "RoundReviewController.saveTexts", Landing.On(Jurors),
            Landing.On(Jurors), carries = Carries.Filter,
            shown = Shown(phases = Some(Phase.givenOut ++ Phase.held),
              when = Some("the directions, the coordinator note and the deadline"),
              view = Some("round/jurors/texts")))
        )),
      // Preview
      Page(Preview, "round.source.preview.title", "RoundSourcePreviewController.page",
        backKey = Some("round.source.preview.back"), also = Seq("round.review.source.change.view"),
        views = Seq("round/sourcePreview", "round/applyForm"), takesFilter = true, takesOrigin = true,
        defaultBack = Some(Review), viewers = Acting + Viewer.Organizer, phases = Free,
        controls = Seq(
          Back("round-source-preview-back-link", Label("back", generic = true)),
          // File rules' Which files, with the filter (task B5: the source edit page retired)
          Link("round-source-preview-edit-again", Label("round.source.edit.link"), Rules, Carries.Filter,
            variant = Some("the Which files section"),
            shown = Shown(viewers = Some(Set[Viewer](Viewer.Admin)),
              when = Some("the preview is out of date or was refused"),
              accept = Some("File rules is a tab without a Back (question B7): its Which files posts a new preview, which is the way on from this one"))),
          Button("round-source-preview-again", Label("round.source.preview.again"),
            "RoundSourcePreviewController.preview", Landing.On(Preview), Landing.On(Preview),
            carries = Carries.PassAndFilter,
            shown = Shown(viewers = Some(Acting), when = Some("the preview is out of date"))),
          Button("round-source-apply-submit", Label("round.source.apply.submit"),
            "RoundSourcePreviewController.applyChange", Landing.On(Preview), Landing.On(Preview),
            carries = Carries.PassAndFilter,
            shown = Shown(viewers = Some(Acting), phases = Some(Free - Phase.FrozenForOther),
              view = Some("round/applyForm"))),
          // a proposed list's lines: Matching files' lines tab with the version (design D, step 4, part 3), the preview's own origin passed for its Back to Preview of a file change
          // the source before and after: Matching files, its lines tab where the source has lines (the proposed list's version named), with the filter (design D, step 4, task 7)
          Link("round-source-preview-source", Label("round.source.lines", generic = true), Review, Carries.Filter,
            variant = Some("the source line"),
            shown = Shown(when = Some("the source now"), view = Some("snippets/roundSource"))),
          // the proposed source: its proposed version's lines, with the preview's own origin for the tab's Back to Preview of a file change (final fix W1); without lines of its own, text (W9)
          Link("round-source-preview-proposed", Label("round.source.lines", generic = true), Review,
            Carries.PassAndFilter, variant = Some("the proposed source line"),
            shown = Shown(when = Some("the proposed source, where it has lines of its own"),
              view = Some("snippets/roundSource"))),
          Link("round-source-preview-list", Label("round.source.show.all", generic = true), Review,
            Carries.PassAndFilter, variant = Some("the lines tab"),
            shown = Shown(when = Some("a file list is the proposed source"))),
          Link("round-source-preview-conflicts", Label("round.source.preview.conflicts"), Review, Carries.Filter,
            variant = Some("the Disqualified tab"), shown = Shown(when = Some("on the conflicts tab"))),
          Stay("round-source-preview-tab", Label("round.source.preview.tab", text = Some("its tabs"), generic = true),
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
