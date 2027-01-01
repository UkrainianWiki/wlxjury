package controllers

import db.scalikejdbc.{
  ContestChangeJdbc,
  ContestJuryJdbc,
  ImageJdbc,
  MonumentJdbc,
  PoolTxRunner,
  Round,
  RoundChanges,
  RoundConflicts,
  RoundImageJdbc,
  RoundStatLinks,
  TxRunner,
  User,
  WriteTx
}
import db.scalikejdbc.{CriterionJdbc, RoundCriterion}
import flow.{Availability, RoundFacts}
import flow.{MenuTab, Phase, RoundActions, Viewer}
import modules.BlockingExecutionContext
import play.api.data.Form
import play.api.data.Forms.{boolean, mapping, number, of, optional, seq, single, text}
import play.api.http.HeaderNames
import play.api.i18n.I18nSupport
import play.api.i18n.Messages
import play.api.mvc.{AnyContent, ControllerComponents, EssentialAction, Request, RequestHeader, Result}
import play.twirl.api.Html
import scalikejdbc.DBSession
import services.distribution.{
  Passes,
  RoundDistributionHandler,
  RoundImageCheckHandler,
  RoundRebalanceHandler,
  RoundRebalanceService,
  SourcePreview
}
import services.distribution.{RoundSourceSnapshot, RoundStartBlock, UploadTally}
import services.jobs.{Job, JobJdbc}
import services.places.{Place, PlaceScheme}
import services.{CriteriaSwitch, RoundLineage}
import services.{GalleryService, LocalImageCacheService, RoundService}
import ua.org.wikimedia.wlx.jury.{AverageRule, Comment, Criterion}
import ua.org.wikimedia.wlx.jury.{CommentJdbc, ContestJury}
import views.{Plural, RoundLabel, TileChunk}

import javax.inject.Inject

/** A round's review before its files go to its jurors (P3 of
  * docs/plans/2026-11-02-round-images-two-step.md, §6 "UI"; P3-3 of
  * docs/plans/2026-11-16-round-editing.md): the round's files (`round_image`) laid out as the
  * contest files page ([[ImageJdbc.FileList.RoundImages]]: tiles, pager, place menu, large view),
  * by status (in, deleted on Commons, disqualified), with a summary, and a list version's lines on its List lines tab
  * (`tab=lines`, [[linesVersion]], design D step 4, part 3), root's repair of its file list under the first tab's files
  * ([[RoundReview.repair]]); and its **jurors form**
  * ([[jurors]], the maintainer's decision of 2026-11-16, superseding D4's checkbox), where its
  * admins choose the jurors and the file distribution and Distribute.
  *
  * The place menu is the contest's one level of places ([[PlaceScheme]]): an international
  * contest's countries, a national one's regions, each counted in the status tab shown, so each
  * country's (region's) number of files can be checked before distributing.
  *
  * Authorization (D20): the pages for the round's contest's admins and organizers (organizers read
  * only) and root, the round checked in its own contest ([[Secured.inContest]]), 404 if there is
  * none; the jurors form and Distribute for its admins and root, Distribute a POST with the CSRF
  * token, never switching the session's contest, refused unless the round is in review
  * ([[Round.inReview]]) with no job. Jurors never see a round in review: it is `distributing`,
  * hidden from them everywhere. Staff comment on its files in the review's large view
  * ([[ImageDiscussionController.addComment]]): ordinary round comments.
  *
  * The jurors form: the round form's juror picker and "file distribution" select
  * ([[distributeForm]]), the round's jurors chosen (else the contest's), saved with the distribute
  * under the round's lock ([[RoundService.distributeReviewed]]); read only once the round has a
  * vote (a partial distribution). It shows the number of images that passed the filters, and per
  * place. While the round's fill runs it shows the job, and the page reloads as it ends: a new
  * round's jurors are chosen here, step 3 of its setup. A POST without the picker distributes to the round's
  * jurors, refused if it has none. The previous rounds' warning (D18, with its confirmation) and
  * an unfinished re-apply show there too.
  */
class RoundReviewController @Inject() (
    cc: ControllerComponents,
    blocking: BlockingExecutionContext,
    roundsService: RoundService,
    criteriaSwitch: CriteriaSwitch,
    rebalance: RoundRebalanceService,
    galleryService: GalleryService,
    tx: TxRunner,
    cache: LocalImageCacheService
) extends SecuredController(cc)
    with I18nSupport {

  import RoundReviewController._

  private def mayView(user: User, round: Round): Boolean = RoundReviewController.mayOpen(user, round)

  private def mayDistribute(user: User, round: Round): Boolean = Secured.administersRound(user, round)

  /** "Matching files", the review page (design D, step 4: at `…/files`): the round's files of the tab `tab` (one of
    * [[Tabs]]), a page of them, in a region or of a country, or all; or its lines tab ([[LinesTab]], step 4 part 3): a
    * list version's lines, of the sub-tab `show`, a page of them ([[linesVersion]]: the version named, `version`, or the
    * round's current one). Another `tab`: 404. `status`, `type`, `track`, `order` and `group` are the Rounds page's
    * filter ([[RoundsFilter.fromRequest]]), read whole and carried on.
    */
  def files(id: Long, tab: String, page: Int, region: String, country: Option[String], version: Option[Long],
      show: String): EssentialAction =
    withAuthOn(blocking)(rolePermission(ViewRoles, derived = true)) { sessionUser => implicit request =>
      withRound(sessionUser, id) { (user, found) =>
        // every answer of the lines tab after the page's own check is not stored, as the page of its own was: its 200, its
        // 404s for a version or a round without lines and the page's own 404s (a country the contest has not); the other
        // tabs as they are (CodeRabbit Q1)
        val answer: Result = {
          // its latest distribution job, then the round read again: a distribute that ends between the two reads shows
          // the round as it left it, never its step 3 again beside the job done (a distribute writes the round and its
          // job in one transaction; one that ends after both reads is shown running, and its job status goes on)
          // (in one read, before the source's summary below, which reads in a read of its own), with the tab's list
          // (its contest, and its countries with a country)
          val filter = RoundsFilter.fromRequest(request)
          val (job, round, distributedNow, reviewed) = tx.read { implicit s =>
            val job = JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType,
              Seq(found.getId)).get(found.getId)
            val round = Round.findById(found.getId).getOrElse(found)
            (job, round, request.flash.get(DistributeFlash).flatMap(_.toLongOption).flatMap(distributedJob(round, _)),
              reviewView(round, tab, region, country, filter, PageTabs).map(_.withBatch(request, user)))
          }
          // just sent here by Distribute, whose job has ended meanwhile (a small round): on to the round's statistics,
          // as its job status would have gone (the maintainer's decision of 2026-12-01); a GET that changes nothing
          distributedNow.filter(_ => user.canViewOrgInfo(round)) match {
            case Some(job) => Redirect(
                RoundsFilter.fromRequest(request).addTo(routes.RoundController.roundStat(round.getId, Some(job.id)).url))
            case None =>
              // the round's source in one line (the head's), read before the tab's own data: the lines tab's current version
              val source = RoundSourceSnapshot.summariesFor(Seq(round)).get(round.getId)
              reviewed.fold(notFound(user, _),
                { view =>
                  linesVersion(user, round, tab, source, version).fold(identity,
                    { linesAt =>
                      val list = view.list.get
                      val status = view.reviewStatus.get
                      // the Disqualified tab (design D, step 4, part 2): the tables of the round's conflicts, its disqualified
                      // files and its history, no gallery; each tab reads its own data only
                      val dqTab = status == RoundImageJdbc.Status.Dq
                      // the lines tab (part 3): a list version's lines, read for that tab only; no gallery there
                      val lines = linesAt.map { case (v, previewJob) =>
                        linesTabView(user, round, v, previewJob, version, show, page, source, filter,
                          RoundOrigin.back(request))
                      }
                      // those the page's parts are for, before the page's read (their own lookups)
                      val mayManage =
                        (j: Job) => JobController.mayManage(sessionUser, j, roundsService.jobHandler(j.kind))
                      val sourceEditable = RoundSourcePreviewController.editsSource(sessionUser, round)
                      // D18's check reads the previous rounds' votes: once per page view, on the review's main view only
                      // (its first page of the round's files in all places), not on every page or place of the list
                      val mainView =
                        page <= 1 && region == "all" && country.isEmpty && status == RoundImageJdbc.Status.In
                      // the page's reads in one read, the viewer's first (the first read decided the redirect; the
                      // source's summary reads on its own between)
                      val (viewer, contestRounds, read) = tx.read { implicit s =>
                        val viewer = RoundViewers.of(sessionUser, round)
                        // the contest's rounds: the round's label's, and the frame's bar's
                        val contestRounds = Round.findByContest(round.contestId)
                        val counts = RoundImageJdbc.statusCounts(round.getId)
                        // the pager's total: of the place chosen, as its menu counts it (placeCounts), else the tab's
                        lazy val listCount = (list, view.region) match {
                          case (ImageJdbc.FileList.RoundImages(roundId, st, country @ Some(_)), _) =>
                            ImageJdbc.roundImageCount(roundId, st, country)
                          case (_, Some(r)) => ImageJdbc.regionCounts(list).getOrElse(r, 0)
                          case _            => counts.getOrElse(status, 0)
                        }
                        // a page of tiles at the list's batch (TileBatch: the URL's `n`, the window's in continuous loading)
                        val pager = lines.fold(
                          if (dqTab) Pager(1, 0) else Pager(math.max(page, 1), listCount, view.pageSize)
                        )(_.pager)
                        val files = if (dqTab || lines.isDefined) Nil
                        else ImageJdbc.listFiles(list, view.region, pager.pageSize, pager.offset)
                        // the header's phase from the latest distribution job and the counts read here (the job before
                        // the round, in that order on purpose), so the header and the page say the same, and its
                        // buttons' facts from the contest the view read; only the pausing kinds' latest jobs, the hold and
                        // the freeze are read for it. On the Disqualified tab the facts also hold what Disqualify and
                        // Requalify look at (a job on the round's key, a change half applied, in an open round whether
                        // the viewer judges it): the tab asks flow.RoundActions with the header's reading
                        val reading = viewer.map(_ =>
                          RoundPhases.reading(round, job, counts.getOrElse(RoundImageJdbc.Status.In, 0)))
                        val facts = for (v <- viewer; r <- reading if RoundHeader.factsNeeded(v, r.phase)) yield {
                          val base = RoundActionFacts.forHeader(view.contest, r.latestJob)
                          if (dqTab) RoundActionFacts.withConflicts(round, base) else base
                        }
                        val actions = conflictActions(reading.map(_.phase), viewer, facts)
                        // its two tables a page each (coiPage, dqPage: part 2 of
                        // docs/plans/2026-12-06-disqualify-open-round.md), each clamped to its last page; the disqualified
                        // files' total is the counts' read here; the files whose conflict has ended counted only where
                        // their button can show: Requalify offered
                        val conflicts = Option.when(dqTab) {
                          val pages = DisqualifiedTab.TabPages.of(name =>
                            DisqualifiedTab.TabPages.form(name).bindFromRequest().fold(_ => None, identity))
                          RoundConflicts.review(round, pages.coi, pages.dq,
                            Some(counts.getOrElse(RoundImageJdbc.Status.Dq, 0)),
                            withEnded = actions._2 == Availability.Offered)
                        }
                        val nextStep = RoundNextStep.of(round, job, counts.getOrElse(RoundImageJdbc.Status.In, 0))
                        (viewer, contestRounds,
                          FilesRead(counts, pager, files, reading, facts, actions, conflicts, nextStep,
                            // the fill whose left-out files the page shows: the round's latest, or, for a Commons category
                            // round whose newest reading isn't done, the latest fill of the version it shows (R6b, decided
                            // 2026-11-30) by the version the summary chose (not the current one read again: a re-read may
                            // have written one since); a round from before sources were recorded, its latest fill
                            shownFill = source.flatMap(s => s.shownId.orElse(s.id)).fold(
                              RoundService.latestFillJob(round)
                            )(version =>
                              JobJdbc.latestOfSubjectWithMode(RoundDistributionHandler.Kind,
                                RoundDistributionHandler.SubjectType, round.getId, RoundDistributionHandler.Mode.Fill,
                                Some(version))),
                            addedHow = RoundImageJdbc.addedHowCounts(round.getId),
                            // its conflicts' count, a link to their section on the Disqualified tab: on that tab none (its
                            // section)
                            conflictCount = if (dqTab) 0 else RoundStatLinks.counts(round).conflicts,
                            roundJurors = User.distributionJurors(round.getId).sortBy(_.getId),
                            prevChanged = mainView && round.inReview && RoundService.prevChanged(round),
                            // step 2's heading once the matching has ended: the contest's files (a count over its
                            // category), read only then, not on each view while the files are being matched
                            contestFiles =
                              if (nextStep.exists(_.state != RoundNextStep.Matching))
                                ImageJdbc.countByContest(view.contest)
                              else 0L,
                            sourceEdit = RoundSourcePreviewController.sourceEditStateIn(round, sourceEditable),
                            sourceChange = RoundSourcePreviewController.latestChangeOf(round),
                            // a round with a rule whose files' change can be previewed (as the preview's page asks it: given
                            // out, open or stopped, its contest not retired): its files whose first upload is not checked,
                            // kept by a change of its files (one statement, only for such a round)
                            uploadsUnchecked =
                              if (round.uploadWindow.isDefined && SourcePreview.editable(round) &&
                                  !view.contest.retired)
                                RoundImageJdbc.uncheckedUploadsIn(round.getId)
                              else 0L,
                            // "Also add these files to the contest's files" (R6a): what its latest fill linked (not the
                            // distribute that fill queued, which links nothing)
                            toContest = RoundService.latestAnyFill(round).map(j =>
                              RoundDistributionHandler.stateOf(j).passes)
                              .filter(p => p.toContest > 0 || p.toContestShared || p.toContestSwitched),
                            // root's repair of the round's file list (design D, step 4, task 7: Round info's before), on the
                            // first tab only, with the round's latest repair job: read for root on that tab only, in every
                            // phase (the action has no phase check)
                            repair = Option.when(sessionUser.isRoot && status == RoundImageJdbc.Status.In)(
                              JobJdbc.latestBySubjects(RoundImageCheckHandler.Kind, RoundImageCheckHandler.SubjectType,
                                Seq(round.getId)).get(round.getId))
                          ))
                      }
                      // who may open the latest change's preview, asked after the page's read (it reads whether the viewer
                      // sees other jurors' votes, which a round reopened meanwhile changes): its line only for them
                      val sourceChange =
                        read.sourceChange.filter(_ => RoundSourcePreviewController.mayOpenPreview(user, round))
                      val counts = read.counts
                      val pager = read.pager
                      val files = read.files
                      // the round's header and menu (round/menu, design D step 3), Matching files current: read for the user the
                      // action's builder passes (a series grant's derived role: RoundViewers.of), the facts only where it shows
                      // a button; with the Rounds page's whole filter (the page's own tabs of files are `tab`, which its buttons
                      // post to land back on it), from the page's read
                      val reading = read.reading
                      val facts = read.facts
                      val header = for (v <- viewer; r <- reading;
                        h <- RoundHeader.of(round, v, r, facts, MenuTab.Files,
                          Some(RoundOrigin.Review), filter, tab = Some(status), version = lines.flatMap(_.named)))
                        yield h
                      val disqualified = read.conflicts.map { review =>
                        val (disqualify, requalify) = read.actions
                        // the round's latest conflicts job while it is queued, running or failed (as the header read it, with the
                        // other pausing kinds' latest: no statement of its own, final review Y3), its status with Cancel and Retry
                        // for those JobController lets manage it (its own rule, final review Y6)
                        val conflictsJob = reading.flatMap(r => r.latestConflicts.filter(j => j.isActive || j.isFailed))
                        DisqualifiedTab(round, review, disqualify, requalify, filter, conflictsJob,
                          conflictsJob.exists(mayManage))
                      }
                      val lastFill = job.filter(j => j.isDone && RoundDistributionHandler.fillOnly(j))
                      val nextStep = read.nextStep
                      val shownFill = read.shownFill
                      val summary = RoundReview(
                        round = round,
                        statusCounts = counts,
                        addedHow = read.addedHow,
                        conflicts = read.conflictCount,
                        job = job,
                        jobTitle = job.map(roundsService.jobTitle(_, Seq(round))),
                        mayDistribute = mayDistribute(user, round) && round.inReview && !job.exists(_.isActive),
                        mayEdit = mayDistribute(user, round),
                        // its coordinator note (V119): for those who see the round's organisation info
                        showNote = user.canViewOrgInfo(round),
                        roundJurors = read.roundJurors,
                        prevChanged = read.prevChanged,
                        reapplied = lastFill.filter(RoundDistributionHandler.reapplyMode).map { j =>
                          val st = RoundDistributionHandler.stateOf(j)
                          ReapplyDiff(st.imagesAdded, st.removedTotal, st.removedTitles)
                        },
                        // a re-apply failed or cancelled: its filters saved, its files half chosen (Distribute refuses)
                        reapplyUnfinished = reapplyUnfinished(round, job),
                        // one read of the contest's rounds, the frame's bar's too
                        links = RoundLineage.links(round, contestRounds).visibleTo(user),
                        // being set up: its next step, and Distribute's state (#186)
                        nextStep = nextStep,
                        contestFiles = read.contestFiles,
                        source = source,
                        // a list's or Commons category's files not eligible by why (V124), of the version the summary shows, once
                        // looked up; a conflict of interest only for a viewer who may see the round's conflicts (as on its page)
                        // (counted with the summary's counts: no query of its own)
                        sourceReasons = source.filter(s =>
                          s.mode.exists(RoundSourceSnapshot.Checked) &&
                            s.pending == 0).fold(Seq.empty[(String, Int)])(s =>
                          RoundSourceSnapshot.breakdown(s.notEligible,
                            showCoi = user.canViewRoundConflicts(round.contestId))),
                        // beside a distributed round's source, a half-applied change's note (R4), and
                        // its latest change of source and filters, linked
                        sourceEdit = read.sourceEdit,
                        sourceChange = sourceChange,
                        // a list round's latest fill (also when it queued a distribute, which is the latest job then): the
                        // checked files it left out (decided 2026-11-29: skip and report); a Commons category round's, of the
                        // version it shows while a newer reading isn't done (R6b, the maintainer's decision of 2026-11-30)
                        listLeftOut = shownFill.map { j =>
                          val pruned = RoundDistributionHandler.stateOf(j).pruned
                          ListLeftOut(pruned.leftOut, pruned.leftOutTitles)
                        },
                        // the files its upload-date rule (V121) left out, as its latest fill counted them
                        uploadsLeftOut = round.uploadWindow.flatMap(_ => shownFill)
                          .map(j => RoundDistributionHandler.stateOf(j).pruned.uploads),
                        uploadsUnchecked = read.uploadsUnchecked,
                        toContest = read.toContest,
                        // its distribute running from the review: its statistics when it ends (decided 2026-12-01)
                        statsAfterJob = job.filter(_ => user.canViewOrgInfo(round)).flatMap(statsAfter(round, _)).map(
                          filter.addTo),
                        // the round's frame (part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): the bar of
                        // rounds, each its Matching files' first tab, from the contest's rounds read above with the lineage of
                        // the contest the view read; the header; the tab's help line, its step while the round is set up
                        frame = header.map(h =>
                          RoundFrame.of(h, user, round, contestRounds,
                            Some(RoundLineage.of(contestRounds, view.contest)), filter,
                            Some(RoundFrame.Help.files(h.setup)), RoundFrame.Width.Full)),
                        filter = filter,
                        disqualified = disqualified,
                        // the lines tab: listed where the round's current source has lines, and while a version named is shown
                        linesListed = lines.isDefined || source.exists(_.linesVersion.isDefined),
                        linesNamed = lines.flatMap(_.named),
                        lines = lines,
                        repair = read.repair
                      )
                      Secured.switchingContest(sessionUser, user)(
                        // the deleted files' widths on disk, after the read
                        Ok(views.html.contestFiles(user, files, pager,
                          view.copy(onDisk = cache.widthsOnDiskOfDeleted(files)), Some(summary)))
                          .withHeaders(GalleryController.hintsAsked(view.loadsContinuously): _*))
                    })
                })
          }
        }
        if (tab == LinesTab) answer.withHeaders(HeaderNames.CACHE_CONTROL -> "no-store") else answer
      }
    }

  /** The review list's places, the contest's one level of them ([[PlaceScheme]]: countries or
    * regions), with its files of the tab `tab` in each: the place menu's (region-menu.js), `region` or
    * `country` the place shown. For those who may see the review page (a juror gets JSON 403); a
    * script request, which never switches the session's contest. The Disqualified tab has no place menu: the 404 of
    * an unknown tab.
    */
  def regions(id: Long, tab: String, region: String, country: Option[String]): EssentialAction =
    withAuthJsonOn(blocking)(rolePermission(ViewRoles, derived = true)) { sessionUser => implicit request =>
      // the action's read: the round, its checks, then the list and its places' counts
      tx.read[Either[() => Result, (ContestFilesView, Option[(PlaceScheme, Map[String, Int])])]] { implicit s =>
        Round.findById(id) match {
          case None        => Left(() => Secured.jsonError(NOT_FOUND, "round_not_found", Some(sessionUser)))
          case Some(round) =>
            val user = Secured.inContest(sessionUser, round.contestId)
            if (!mayView(user, round))
              Left(() => onUnAuthorizedJson(sessionUser, request, Secured.Denial.round(round, ViewRoles)))
            // the Disqualified tab has no place menu (its tables, design D step 4, part 2): an unknown tab's 404
            else if (tab == RoundImageJdbc.Status.Dq) Left(() => Secured.jsonError(NOT_FOUND, "not_found", Some(user)))
            else reviewView(round, tab, "all", None, RoundsFilter.fromRequest(request)).map(view =>
              view -> placeCounts(view.contest, round, view.reviewStatus.get, view.countries))
              .left.map(_ => () => Secured.jsonError(NOT_FOUND, "not_found", Some(user)))
        }
      }.fold(
        _(),
        { case (view, placed) =>
          val messages: Messages = messagesApi.preferred(request)
          placed.fold(
            Ok(PlaceMenu.json(None, messages("region.all"), view.regionUrl("all"), Nil, view.regionUrl))) {
            case (scheme, counts) =>
              val places = scheme.places(counts.map { case (place, n) => place -> Some(n) })(messages)
              scheme match {
                case _: PlaceScheme.Countries =>
                  Ok(
                    PlaceMenu.json(country, messages("country.all"), view.countryUrl("all"), places, view.countryUrl))
                case _ =>
                  Ok(PlaceMenu.json(Some(region).filter(_ != "all"), messages("region.all"), view.regionUrl("all"),
                    places, view.regionUrl))
              }
          }
        })
    }

  /** A batch of continuous loading of Matching files' tab `tab` (its tiles after page `page`, tile-loader.js, the
    * own-gallery plan §3.6, Q22): the section tile-loader.js adds, marked ([[views.TileChunk.Header]]), by that page's
    * offset, `n` + 1 files read, its tiles the page's (snippets/contestTiles). The In and Deleted tabs only (the
    * Disqualified and lines tabs are tables and lines: JSON 404); while the round's files are being searched none, as
    * the page shows none. A script's request, by the page's own check (the round's contest's admins and organizers,
    * root), every refusal JSON; no such round, contest or country a JSON 404. It reads no counts, sets no cookie and
    * never switches the session's contest. Never cached.
    */
  def filesTiles(id: Long, tab: String, page: Int, region: String, country: Option[String]): EssentialAction =
    noStore(withAuthJsonOn(blocking)(rolePermission(ViewRoles, derived = true)) { sessionUser => implicit request =>
      // the action's read: the round's latest distribution job, then the round, as the page reads them (a distribute
      // that ends between the two reads shows the round as it left it, so header and list agree), its check, then the
      // list and the batch's files
      tx.read[Either[() => Result, (ContestFilesView, Seq[ImageJdbc.StoredFile], Boolean, Int)]] { implicit s =>
        val job = JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType, Seq(id))
          .get(id)
        Round.findById(id) match {
          case None        => Left(() => Secured.jsonError(NOT_FOUND, "round_not_found", Some(sessionUser)))
          case Some(round) =>
            val user = Secured.inContest(sessionUser, round.contestId)
            if (!mayView(user, round))
              Left(() => onUnAuthorizedJson(sessionUser, request, Secured.Denial.round(round, ViewRoles)))
            else
              reviewView(round, tab, region, country, RoundsFilter.fromRequest(request), ContestFilesView.TileTabs)
                .map(_.withBatch(request, user))
                .left.map(key => () => Secured.jsonError(NOT_FOUND, Secured.errorCode(key), Some(user)))
                .map { view =>
                  // the files of before a search are never shown while it runs (RoundReview.searching)
                  val searching = RoundStartBlock.of(round, job).contains(RoundStartBlock.Selecting)
                  val first = view.offsetOf(page)
                  val read = view.list.filterNot(_ => searching).fold(Seq.empty[ImageJdbc.StoredFile])(
                    ImageJdbc.listFiles(_, view.region, view.pageSize + 1, first)
                  )
                  (view, read.take(view.pageSize), read.sizeIs > view.pageSize, first)
                }
        }
      }.fold(
        _(),
        { case (view, files, more, first) =>
          // the deleted files' widths on disk, after the read
          TileChunk.result(views.html.contestFilesChunk(files,
            view.copy(onDisk = cache.widthsOnDiskOfDeleted(files)), view.next(math.max(1, page), more),
            view.earlier(math.max(1, page)), first))
        })
    })

  /** Matching files' tab `tab` at the file (`…/files/at/:pageId`, [[ContestFilesView.atUrl]]): a redirect to the page
    * that holds it now, at its batch's size, ending in its fragment ([[RoundList.fragmentAt]]); a file not in the tab,
    * the page where it would be. The In and Deleted tabs (another is the 404 page), by the page's own check.
    */
  def filesAt(id: Long, pageId: Long, tab: String, region: String, country: Option[String]): EssentialAction =
    withAuthOn(blocking)(rolePermission(ViewRoles, derived = true)) { sessionUser => implicit request =>
      tx.read { implicit s =>
        withRoundIn(sessionUser, id) { (user, round) =>
          // in the action's read, after its check: the list and the file's place in it
          reviewView(round, tab, region, country, RoundsFilter.fromRequest(request), ContestFilesView.TileTabs)
            .map(_.withBatch(request, user))
            .map(view => view -> view.list.fold(0)(ImageJdbc.fileRank(_, view.region, pageId)))
            .fold(
              key => () => notFound(user, key),
              { case (view, rank) =>
                () => Redirect(view.pageUrl(Pager.pageOf(rank, view.pageSize)) + RoundList.fragmentAt(pageId, request))
              })
        }
      }()
    }

  /** The large view of a file of the review list, among its neighbours: read only, but for its
    * comments, which its staff may write ([[ImageDiscussionController.addComment]]). `back`: the one word `dq` (else
    * ignored, [[RoundReviewController.backOf]]): opened from the Disqualified tab's tables, its way back to the list leads
    * to that tab, and its previous, next and comment form keep the word.
    */
  def file(id: Long, pageId: Long, tab: String, region: String, country: Option[String], back: Option[String])
      : EssentialAction =
    withAuthOn(blocking)(rolePermission(ViewRoles, derived = true)) { sessionUser => implicit request =>
      tx.read { implicit s =>
        withRoundIn(sessionUser, id) { (user, round) =>
          val `given` = !round.distributing && round.active
          // in the action's read, after its check: the list, the file's place and the files around it, and (the file in the list) its monument and its
          // comments in the contest with the other rounds they were written in, as a round's large view shows them, with
          // the comment form's checks (where the comment's POST takes it now, ImageDiscussionController.takesComment: the
          // user's rounds of an open round given out, the refusal, then the file in the viewer's view of the round)
          reviewView(round, tab, region, country, RoundsFilter.fromRequest(request), back = backOf(back))
            .map(_.withBatch(request, user)).map { view =>
              val list = view.list.get
              val offset = math.max(0, ImageJdbc.fileRank(list, view.region, pageId) - Neighbourhood.Side)
              val read = ImageJdbc.listFiles(list, view.region, Neighbourhood.Side + 1 + Neighbourhood.Following, offset)
              val files = read.take(Neighbourhood.Window)
              val index = files.indexWhere(_.image.pageId == pageId)
              val shown = Option.when(index >= 0) {
                val inReview = round.distributing && ImageDiscussionController.inReview(user, round, pageId)
                val refusal = Option.when(`given`)(
                  galleryService.refusal(user, Some(round), round.contestId, galleryService.viewerRounds(user, round)))
                  .flatten
                val comments = CommentJdbc.findBySubjectAndContest(pageId, round.contestId)
                val otherRounds = comments.map(_.roundId).filter(_ != round.getId).distinct
                (files(index).image.monumentId.filter(_.trim.nonEmpty).flatMap(MonumentJdbc.find(_)),
                  comments,
                  if (otherRounds.isEmpty) Map.empty[Long, Round]
                  else Round.findByIds(round.contestId, otherRounds).map(r => r.getId -> r).toMap,
                  ImageDiscussionController.takesComment(user, round, pageId, inReview, refusal))
              }
              (view, offset, read, files, index, shown)
            }.fold(
              error => () => notFound(user, error),
              { case (view, offset, read, files, index, shown) =>
                () =>
                  shown.fold(Redirect(view.listUrl(1))) { case (monument, comments, commentRounds, takesComment) =>
                    val following = read.drop(index + 1).take(Neighbourhood.Following)
                    Secured.switchingContest(sessionUser, user)(
                      Ok(views.html.large.contestFile(user,
                        // the deleted files' widths on disk, the file's and its strip's, after the read
                        view.copy(onDisk = cache.widthsOnDiskOfDeleted(files.lift(index).toSeq ++ following)), files,
                        // the list's page with the file at the list's batch (its way back), as its links carry it
                        index, following, Pager.pageOf(offset + index, view.pageSize),
                        monument,
                        // the form where the comment's POST takes it now (ImageDiscussionController.takesComment): a round in
                        // review for its staff; a round given out while open, for a file in it (not a disqualified or a deleted one)
                        Some(ReviewComments(comments, commentRounds, takesComment))))
                    )
                  }
              })
        }
      }()
    }

  /** "Jurors and voting", the round's jury page (docs/plans/2026-12-04-jurors-and-voting.md, part 1). For the
    * round's contest's admins and root (an organizer gets the 403 page). Held in review and ready: the jurors form,
    * its jurors and file distribution, Distribute. While the round's fill runs, its job's status (the page reloads as
    * it ends); a creation that failed, was cancelled or didn't finish (no job: its round and job are written in one
    * transaction), its state as the Rounds page says it. Given out (open, stopped, held by a job, frozen): its sections
    * ([[RoundJurorsPage]]), its buttons as `flow.RoundActions` offers them. `waited` is ignored: the old reload count,
    * kept so that its links still open the page.
    *
    * Part 2: `add`, `reassign` (a juror's id) or `perFile` (a number) opens that section's preview, at most one, in that
    * order ([[RoundJurorsPage.Choice]]); a GET that changes nothing. A reassign of one who is not a juror of the round
    * is the 404 page, as the old reassign page answered.
    */
  def jurors(id: Long, waited: Int, add: Option[Long], reassign: Option[Long], perFile: Option[Int]): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      val messages = messagesApi.preferred(request)
      // the action's read: the round, its checks, then the page's reads; the page rendered after it
      tx.read[() => Result] { implicit s =>
        Round.findById(id) match {
          case None        => () => notFound(sessionUser, "error.round.not.found")
          case Some(round) =>
            val user = Secured.inContest(sessionUser, round.contestId)
            val choice = RoundJurorsPage.Choice.of(add, reassign, perFile, request.queryString)
            if (!mayDistribute(user, round))
              () => onUnAuthorized(sessionUser, request, Secured.Denial.round(round, User.ADMIN_ROLES))
            else if (choice.exists {
                case RoundJurorsPage.Choice.Reassign(juror, _) => !RoundRebalanceHandler.isRoundJuror(round.getId, juror)
                case _ => false
              }) () => notFound(user, "error.juror.not.found")
            else jurorsPageRead(user, sessionUser, round, roundsService, rebalance, criteriaSwitch.enabled, choice,
              None)(request, messages, s)
              .fold[() => Result](() => notFound(user, "error.contest.not.found"))(html =>
                () => Secured.switchingContest(sessionUser, user)(Ok(html())))
        }
      }()
    }

  /** "Jurors and voting"'s texts for the jurors of a round given out: its directions, coordinator note and deadline,
    * saved in any state (also while its jurors vote, or a job holds it), in the round's change log as the round form's
    * save logs them. For the round's contest's admins and root, the round read in its own contest, never switching the
    * session's contest; a POST with the CSRF token. Saved: back to the page's texts, saying so there. A text over its limit
    * or a deadline out of range: the page again (400) with what was typed and the error at its field, logged as a
    * refused form. A round not given out (its texts are saved with its Distribute): back to the page, saying why.
    */
  def saveTexts(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      // the action's read, before the form is bound: the round, and for its admins the Save's own check, the viewer, the
      // phase and the facts (offered means allowed: the page's Save, as flow.RoundActions offers it), and where it isn't
      // offered, the refusal's key, by the phase just read
      val found = tx.read { implicit s =>
        Round.findById(id).map { round =>
          val checked = Option.when(mayDistribute(Secured.inContest(sessionUser, round.contestId), round)) {
            val offered =
              JurorsReading(sessionUser, round).availability(RoundJurorsPage.TextsSave) == Availability.Offered
            Option.unless(offered)(notGivenOutKey(TextsRefusedKey, round))
          }
          (round, checked)
        }
      }
      found match {
        case None                => notFound(sessionUser, "error.round.not.found")
        case Some((round, None)) =>
          onUnAuthorized(sessionUser, request, Secured.Denial.round(round, User.ADMIN_ROLES))
        case Some((round, Some(refusedKey))) =>
          val user = Secured.inContest(sessionUser, round.contestId)
          val messages = messagesApi.preferred(request)
          val page = RoundOrigin.filterOf(request).addTo(routes.RoundReviewController.jurors(round.getId).url)
          // its phase says why (set up, or being created): the action's read's, or after a save that found the round
          // not given out, the round as it is now, in a read after that transaction
          def refused(key: String) =
            Redirect(page).flashing("error" -> messages(key, RoundLabel.of(round)(messages)))
          def refusedNow = refused(tx.read(implicit s =>
            notGivenOutKey(TextsRefusedKey, Round.findById(round.getId).getOrElse(round))))
          refusedKey.fold {
            // refused at binding, the page shown again reads its own after the jurors' table's counts (jurorsPage), as
            // its GET does
            RoundJurorsPage.textsForm.bindFromRequest().fold(
              posted =>
                jurorsPage(user, sessionUser, round, roundsService, rebalance, criteriaSwitch.enabled, None, None,
                  texts = Some(posted))(request, messages)
                  .map(
                    FormRefusal.badRequest(RoundJurorsPage.TextsFormId, user, Some(round.contestId), round.id, posted)(_))
                  .getOrElse(refusedNow),
              texts => {
                // one transaction under the round's lock, the round read given out there (the page's check, against a
                // stale read); logged in the round's settings log as the round form's save logs them (RoundChanges)
                val saved = WriteTx.write { implicit s =>
                  Round.lock(Seq(round.getId))
                  val givenOut = Round.findById(round.getId).exists(!_.distributing)
                  if (givenOut) RoundChanges.logged(round.getId, user.id, ContestChangeJdbc.RoundChanged,
                    RoundChanges.Path.Jurors) {
                    Round.setDetails(round.getId, texts.directions, texts.coordinatorNote, texts.deadline)
                  }
                  givenOut
                }
                if (!saved) refusedNow
                // the receipt for the texts' draft key: the page it lands on forgets what was typed (round-form-draft.js);
                // the message at the texts
                else Redirect(page + "#" + RoundJurorsPage.TextsAnchor)
                  .flashing((RoundJurorsPage.succeeded(RoundJurorsPage.TextsAnchor,
                    messages(TextsSavedKey, RoundLabel.of(round)(messages))) ++
                    RoundFormDraft.textsSaved(user.getId, round.contestId, round.getId)): _*)
              }
            )
          }(refused)
      }
    }

  /** "Jurors and voting"'s Rating of a round given out (part 3 of docs/plans/2026-12-04-jurors-and-voting.md): its vote
    * type and highest rate, until its first cast vote, and its file score rule, worst mark and criteria, saved together
    * by [[RoundService.saveRating]] under the round's lock. For the round's contest's admins and root, the round read in
    * its own contest, never switching the session's contest; a POST with the CSRF token. Offered means allowed: refused
    * unless `flow.RoundActions` offers what the section saves ([[RoundJurorsPage.ratingSaveShown]]), and a new vote type
    * or highest rate unless it offers `round-rating-save` (a vote cast since the page was shown, say), the rule read
    * again under the lock. Saved: back at the section, saying so, and, for a new vote type or highest rate, that jurors
    * with the round open must reload its page. The form names the rating its page showed
    * ([[RoundService.ratingSectionSignature]]): another one now (a save from another tab or by another admin since) is
    * refused under the lock, so that a stale page reverts nothing. Refused: the page again (409) with the reason at the
    * section, nothing changed; the section as the round is now where the rating changed since the page or can't change
    * now, else with what was posted; a highest rate out of range: the page again (400) with the error at its field. A
    * round not given out (its rating is saved with its Distribute): back to the page, saying why.
    */
  def saveRating(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      // the action's read, before the form is bound: the round; for its admins, a round not given out's refusal key (by
      // its phase), else what flow.RoundActions offers now, and where it refuses the rating, the rule's arguments (a
      // later round's number) and the rounds its reason names
      val found = tx.read { implicit s =>
        Round.findById(id).map { round =>
          (round,
            Option.when(mayDistribute(Secured.inContest(sessionUser, round.contestId), round)) {
              if (!RoundEditState.givenOut(round)) Left(notGivenOutKey(RatingRefusedKey, round))
              else {
                val actions = RoundJurorsPage.actionsOf(sessionUser, round)
                Right((actions,
                  actions.get(RoundJurorsPage.RatingSave).collect { case Availability.Refused(key) =>
                    (key, RoundService.ratingChangeRefusal(round).filter(_.key == key).fold(Seq.empty[String])(_.args),
                      RoundController.labelRounds(round))
                  }))
              }
            })
        }
      }
      found match {
        case None                => notFound(sessionUser, "error.round.not.found")
        case Some((round, None)) =>
          onUnAuthorized(sessionUser, request, Secured.Denial.round(round, User.ADMIN_ROLES))
        case Some((round, Some(checked))) =>
          val user = Secured.inContest(sessionUser, round.contestId)
          val messages = messagesApi.preferred(request)
          val page = RoundOrigin.filterOf(request).addTo(routes.RoundReviewController.jurors(round.getId).url)
          def notGivenOutAs(key: String) =
            Redirect(page).flashing("error" -> messages(key, RoundLabel.of(round)(messages)))
          // the page again, as the round is now, the reason at the section (or the form as posted, its errors at its
          // fields): a read of its own, after the form's binding or the save's transaction
          def shown(notice: Option[String], posted: Option[Form[RoundJurorsPage.RatingPosted]])
              : Option[Html] =
            tx.read { implicit s =>
              jurorsPageRead(user, sessionUser, Round.findById(round.getId).getOrElse(round), roundsService, rebalance,
                criteriaSwitch.enabled, None, notice.map(RoundJurorsPage.Notice(RoundJurorsPage.Section.Rating, _)),
                posted)(request, messages, s)
            }.map(_())
          def again(status: Status, notice: Option[String]): Result =
            shown(notice, None).fold(notFound(user, "error.contest.not.found"))(status(_))
          checked.fold(notGivenOutAs,
            { case (actions, refusedRating) =>
              val ratingOffered = actions.get(RoundJurorsPage.RatingSave).contains(Availability.Offered)
              // the vote type's reason as the section says it
              def ratingRefused: String = refusedRating.fold(messages("error.invalid")) { case (key, args, rounds) =>
                RoundEditState.refusalText(RoundController.RatesLockedKey, key +: args, rounds)(messages)
              }
              // offered means allowed: nothing in the section can be saved now
              lazy val bound = RoundJurorsPage.ratingForm.bindFromRequest()
              if (!RoundJurorsPage.ratingSaveShown(round, actions)) again(Conflict, Some(ratingRefused))
              else bound.fold(
                posted =>
                  shown(None, Some(posted)).fold(notFound(user, "error.contest.not.found"))(html =>
                    FormRefusal.badRequest(RoundJurorsPage.RatingFormId, user, Some(round.contestId), round.id, posted)(
                      html)),
                p => {
                  // with criteria turned off, a rated round with criteria keeps Rating: another vote type ignored (as the
                  // round form and the jurors form do)
                  val rates = p.rates.flatMap(Round.ratesById.get).filterNot(r =>
                    RoundEditState.voteTypeHeld(round, criteriaSwitch.enabled) && RatingChoice.voteTypeOf(
                      r) != RatingChoice.Rated)
                  // a new rating where RoundActions refuses it (a vote cast since the page was shown): nothing saved
                  if (rates.exists(_ != round.rates) && !ratingOffered) again(Conflict, Some(ratingRefused))
                  else RoundService.saveRating(round.getId, user.id,
                    RoundService.RatingChange(
                      rates = rates.filter(_ => ratingOffered),
                      averageRule = p.averageRule.flatMap(AverageRule.parse),
                      worstMark = Option.when(p.worstMarkShown)(p.worstMark),
                      // criteria turned off (CriteriaSwitch): any posted ignored, the round's kept
                      criteria = Option.when(criteriaSwitch.enabled && p.criteriaShown)(
                        EditRound.criterionIdsOf(p.criteria)),
                      // the rating the page showed, compared under the round's lock: a stale page reverts nothing
                      shown = p.ratingSignature)) match {
                    case RoundService.RatingSaved.Saved(ratingChanged) =>
                      val saved = messages(RatingSavedKey, RoundLabel.of(round)(messages))
                      val text = if (ratingChanged) saved + " " + messages(RatingReloadKey) else saved
                      Redirect(page + "#" + RoundJurorsPage.RatingAnchor)
                        .flashing(RoundJurorsPage.succeeded(RoundJurorsPage.RatingAnchor, text): _*)
                    // the rating changed since the page, or it can't change now: the section as the round is now; another
                    // refusal (a duplicate criterion, a worst mark with criteria, a half-applied score rule): what was
                    // posted, as the round form keeps it on its refusals
                    case RoundService.RatingSaved.Refused(key, args) =>
                      val text = Some(RoundEditState.refusalText(key, args, RoundController.labelRoundsAfter(round))(
                        messages))
                      if (key == RoundService.RatingStaleKey || key == RoundController.RatesLockedKey)
                        again(Conflict, text)
                      else shown(text, Some(bound)).fold(notFound(user, "error.contest.not.found"))(Conflict(_))
                    // the round as it is now, after the save's transaction: its phase says why
                    case RoundService.RatingSaved.NotGivenOut =>
                      notGivenOutAs(tx.read(implicit s =>
                        notGivenOutKey(RatingRefusedKey, Round.findById(round.getId).getOrElse(round))))
                  }
                }
              )
            })
      }
    }

  /** Distribute: the round's files to its jurors, as a job (`round_distribution`, mode
    * `distribute`); the round opens to them when it ends. Started: to the review page, which
    * shows its progress and goes on to the round's statistics when it ends; already ended (a
    * small round, or jobs run inline): to the statistics, with the notice of the files given out
    * (the maintainer's decision of 2026-12-01); refused: back to the jurors form, saying why
    * (also a POST without the picker: the form of a round whose jurors are fixed, or an older
    * rounds list's button).
    */
  def distribute(id: Long): EssentialAction =
    withAuthOn(blocking)(rolePermission(User.ADMIN_ROLES, derived = true)) { sessionUser => implicit request =>
      // the POST's one read before its transaction: the round, and for its admins whether no file matched (nothing to
      // give out: the pages show Distribute disabled, RoundNextStep)
      val found = tx.read { implicit s =>
        Round.findById(id).map(round =>
          (round,
            Option.when(mayDistribute(Secured.inContest(sessionUser, round.contestId), round))(
              RoundNextStep.of(round, RoundService.latestJob(round), RoundNextStep.inCount(round))
                .exists(_.state == RoundNextStep.NoFiles))))
      }
      found match {
        case None                => notFound(sessionUser, "error.round.not.found")
        case Some((round, None)) =>
          onUnAuthorized(sessionUser, request, Secured.Denial.round(round, User.ADMIN_ROLES))
        case Some((round, Some(noFiles))) =>
          val user = Secured.inContest(sessionUser, round.contestId)
          val messages = messagesApi.preferred(request)
          // the jurors as picked (the picker shown: none picked is refused as no jurors), else the round's
          val posted = distributeForm.bindFromRequest()
          val bound = posted.fold(_ => None, Some(_))
          val choice = bound.getOrElse(DistributeChoice())
          // the Rounds page's filter, from the jurors form's action (round flow plan D3): kept to the statistics, to
          // Matching files and back to the form
          val filter = RoundOrigin.filterOf(request)
          val toReview = Redirect(filter.addTo(routes.RoundReviewController.files(round.getId).url))
          // a refusal: always the jurors form, which says why (with or without the picker)
          val back = Redirect(filter.addTo(routes.RoundReviewController.jurors(round.getId, 0).url))
          // the jurors form as it shows the round now, if it shows a form (in review, no job running), with its header
          // (round/menu, design D step 3), the round read once for both, so that the two say the same, as on its GET: a
          // read of its own, on a refusal's path (the form bound after the action's read, or after the service's
          // transaction)
          def readyView: Option[(JurorsFormView, Option[RoundHeader])] = tx.read { implicit s =>
            val read = JurorsReading(sessionUser, round)
            ContestJuryJdbc.findById(round.contestId).map(jurorsView(_, round, roundsService, criteriaSwitch.enabled,
              read.reading.latestDistribution)(messages, s))
              .filter(_.ready)
              .map(v =>
                (v,
                  read.viewer.flatMap(viewer =>
                    RoundHeader.of(round, viewer, read.reading,
                      Option.when(RoundHeader.factsNeeded(viewer, read.reading.phase))(read.facts), MenuTab.Jurors,
                      Some(RoundOrigin.Jurors), filter))))
          }
          // a refusal of the service (no juror, too many per file…) with texts for the jurors typed that the round
          // doesn't have (the setup steps plan §3): the form again, as the page reads it now, those texts kept as
          // posted and the refusal above it, so that nothing typed is lost; else back to the form, saying why
          def refused(key: String, text: String): Result =
            choice.details.filter(d => !RoundReviewController.sameDetails(d, round)).flatMap(_ => readyView)
              .fold(back.flashing("error" -> text)) { case (v, header) =>
                val form = v.form.copy(data = v.form.data ++ RoundReviewController.detailsData(posted.data))
                FormRefusal.refused(RoundReviewController.JurorsFormId, user, Some(round.contestId), round.id,
                  Seq(key))(BadRequest(views.html.round.jurorsForm(user, v.copy(form = form, error = Some(text)), None,
                  jurorsFrame(user, v, header, givenOut = false, filter))))
              }
          // the vote type or the highest rate refused (RatingChoice), while they can be chosen, or a text for the jurors
          // over its limit or a deadline out of range: the form again, as posted, its errors at the top and at their
          // fields; logged as a refused form
          if (bound.isEmpty && posted.errors.exists(e =>
              RatingChoice.isRatingError(e) || EditRound.DetailFields(e.key)))
            readyView
              .filter { case (v, _) => v.ratesEditable || !posted.errors.exists(RatingChoice.isRatingError) }
              .fold(back.flashing("error" -> messages("error.invalid"))) { case (v, header) =>
                FormRefusal.badRequest(RoundReviewController.JurorsFormId, user, Some(round.contestId), round.id, posted)(
                  views.html.round.jurorsForm(user, v.copy(form = posted), None,
                    jurorsFrame(user, v, header, givenOut = false, filter)))
              }
          else if (bound.isEmpty) back.flashing("error" -> messages("error.invalid"))
          // no file matched: nothing to give out (the pages show Distribute disabled, RoundNextStep)
          else if (noFiles) back.flashing("error" -> messages("round.next.no.files"))
          else roundsService.distributeReviewed(round.getId, user.id,
            jurors = Option.when(choice.jurorsShown)(choice.jurors.flatMap(_.toLongOption)),
            distribution = choice.distribution.filter(_ => choice.jurorsShown),
            confirmPrevChanged = choice.confirmPrevChanged,
            shownJury = choice.jury.filter(_ => choice.jurorsShown),
            // with criteria turned off, a rated round with criteria keeps Rating: another vote type ignored
            rates = choice.rates.flatMap(Round.ratesById.get).filter(r =>
              !RoundEditState.voteTypeHeld(round, criteriaSwitch.enabled) || RatingChoice.voteTypeOf(
                r) == RatingChoice.Rated),
            averageRule = choice.averageRule.flatMap(AverageRule.parse),
            // criteria turned off (CriteriaSwitch): any posted ignored, the round's kept
            criteria = Option.when(criteriaSwitch.enabled && choice.criteriaShown)(
              EditRound.criterionIdsOf(choice.criteria)),
            worstMark = Option.when(choice.worstMarkShown)(choice.worstMark),
            shownRating = choice.ratingSignature,
            // the texts for the jurors, in the distribution's transaction (the setup steps plan D2)
            details = choice.details) match {
            case RoundService.ReviewDistribution.Started(job) =>
              // read after the distribution's transaction committed (inline, after its job)
              tx.read(implicit s => Round.findById(round.getId).flatMap(distributedJob(_, job.id))) match {
                case Some(done) if user.canViewOrgInfo(round) =>
                  Redirect(filter.addTo(routes.RoundController.roundStat(round.getId, Some(done.id)).url))
                case _ =>
                  toReview.flashing(
                    "success" -> messages("round.review.distribute.started", RoundLabel.of(round)(messages)),
                    DistributeFlash -> job.id.toString)
              }
            case RoundService.ReviewDistribution.Running(_) =>
              back.flashing("error" -> messages("round.distribute.running", RoundLabel.of(round)(messages)))
            case RoundService.ReviewDistribution.Refused(key, args) =>
              refused(key, RoundEditState.refusalText(key, args, RoundController.labelRoundsAfter(round))(messages))
            case RoundService.ReviewDistribution.NotInReview =>
              back.flashing(
                "error" -> messages("round.review.distribute.not.in.review", RoundLabel.of(round)(messages)))
          }
      }
    }

  /** The round, checked in its own contest: `f` with the user in that contest; 404 for no round,
    * 403 (logged) for one the user may not view. The round in a read of its own, for the check before the page's reads
    * (the review page's, its source's summary reading on its own between them).
    */
  private def withRound(user: User, id: Long)(f: (User, Round) => Result)(
      implicit request: Request[AnyContent]): Result =
    tx.read(implicit s => withRoundIn(user, id)((inRound, round) => () => f(inRound, round)))()

  /** [[withRound]] in the action's read: `f`'s reads in it after the check, its answer rendered after the read. */
  private def withRoundIn(user: User, id: Long)(f: (User, Round) => () => Result)(
      implicit request: Request[AnyContent], session: DBSession): () => Result =
    Round.findById(id) match {
      case None        => () => notFound(user, "error.round.not.found")
      case Some(round) =>
        val inRound = Secured.inContest(user, round.contestId)
        if (mayView(inRound, round)) f(inRound, round)
        else () => onUnAuthorized(user, request, Secured.Denial.round(round, ViewRoles))
    }

  private def notFound(user: User, key: String)(implicit request: Request[AnyContent]): Result =
    NotFound(views.html.errorPage(Some(user), "error.title", key))

  /** The list version the lines tab shows (none for another tab), with its preview job if it is a source preview's
    * proposed version; or the 404 page. The page's own check has passed (the round's contest's admins and organizers,
    * root). Without `version`: the round's current version, or the one it shows while a newer Commons category reading
    * is not done ([[services.distribution.RoundSourceSnapshot.Summary.linesVersion]]); a round whose source has no lines,
    * 404. With `version`: a list version of this round (its round and contest the page's, never a `.get`), else 404; a
    * source preview's proposed one for everyone who may open the page, also a staff member who judges the open round
    * (the maintainer, 2026-12-08: its lines show no vote of the round; its preview stays hidden from them, and
    * [[linesTabView]] links it only for those who may open it).
    */
  private def linesVersion(user: User, round: Round, tab: String,
      source: Option[RoundSourceSnapshot.Summary], version: Option[Long])(implicit
      request: Request[AnyContent]): Either[Result, Option[(Long, Option[Long])]] =
    if (tab != LinesTab) Right(None)
    else version match {
      case None => source.flatMap(_.linesVersion).map(v => Option(v -> Option.empty[Long])).toRight(
          notFound(user, "error.not.found"))
      case Some(v) =>
        RoundSourceSnapshot.listRound(v)
          .filter { case (roundId, contestId, _) => roundId == round.getId && contestId == round.contestId } match {
          case None                     => Left(notFound(user, "error.not.found"))
          case Some((_, _, previewJob)) => Right(Some(v -> previewJob))
        }
    }

  /** The review list of the round's files of the tab `status` (one of [[Tabs]], a `round_image` status), in the region
    * ("all": every region) or of the country (an international contest's, [[PlaceScheme]]: one
    * not among the contest's files is not found); the message key of what isn't found otherwise.
    * The contest's countries are read (cached, db.scalikejdbc.CountryFilesCache) only with a country. Its addresses carry
    * the Rounds page's `filter`. Read in the action's read.
    */
  private def reviewView(round: Round, status: String, region: String, country: Option[String], filter: RoundsFilter,
      tabs: Seq[String] = Tabs, back: Option[String] = None)(implicit
      session: DBSession): Either[String, ContestFilesView] =
    if (!tabs.contains(status)) Left("error.not.found")
    else
      ContestJuryJdbc.findById(round.contestId).toRight("error.contest.not.found").flatMap { contest =>
        val countries = country.filter(_ => PlaceScheme.byCountries(contest))
          .flatMap(_ => PlaceScheme.countries(contest))
        val chosen = country.filter(_ => countries.isDefined)
        if (chosen.exists(c => !countries.exists(_.has(c)))) Left("error.not.found")
        else Right(ContestFilesView(contest, deletedOnly = false, Some(round), Some(region).filter(_ != "all"),
          country = chosen, countries = countries, reviewStatus = Some(status), filter = filter, back = back,
          thumbSizes = ContestJuryJdbc.thumbSizes(contest.getId)))
      }
}

object RoundReviewController {

  /** What Matching files ([[RoundReviewController.files]]) reads in its one read. */
  private[controllers] final case class FilesRead(counts: Map[String, Int], pager: Pager,
      files: Seq[ImageJdbc.StoredFile], reading: Option[RoundPhases.Reading], facts: Option[RoundFacts],
      actions: (Availability, Availability), conflicts: Option[RoundConflicts.Review], nextStep: Option[RoundNextStep],
      shownFill: Option[Job], addedHow: Map[String, Int], conflictCount: Int, roundJurors: Seq[User],
      prevChanged: Boolean, contestFiles: Long, sourceEdit: Option[SourceEditState], sourceChange: Option[SourceChange],
      uploadsUnchecked: Long, toContest: Option[Passes], repair: Option[Option[Job]])

  /** The jurors form's id in a `form_refused` line ([[FormRefusal]]). */
  val JurorsFormId = "round_jurors"

  /** "Jurors and voting"'s texts saved (the round's label). */
  val TextsSavedKey = "round.texts.saved"

  /** The texts' save of a round set up, not given out: its texts are saved with its Distribute (the round's label). */
  val TextsRefusedKey = "round.texts.refused"

  /** "Jurors and voting"'s rating saved (the round's label); for a new vote type or highest rate, the sentence after
    * it; and the save of a round set up, not given out (its label).
    */
  val RatingSavedKey = "round.rating.saved"
  val RatingReloadKey = "round.rating.saved.reload"
  val RatingRefusedKey = "round.rating.refused"

  /** The suffix of [[TextsRefusedKey]]'s and [[RatingRefusedKey]]'s refusal for a round being created, or whose
    * creation failed, was cancelled or did not finish (`flow.Phase.creating`): no Distribute saves them there.
    */
  val CreatingSuffix = ".creating"

  /** The refusal `key` ([[TextsRefusedKey]], [[RatingRefusedKey]]) of a save of `round` not given out, as its phase
    * says why: set up, `key` (saved with its Distribute); being created, or its creation gone wrong, `key.creating`.
    */
  def notGivenOutKey(key: String, round: Round)(implicit session: DBSession): String =
    if (Phase.creating(RoundPhases.reading(round).phase)) key + CreatingSuffix else key

  /** Whether the posted texts for the jurors are the round's own (nothing typed would be lost by a refusal). */
  def sameDetails(posted: RoundService.Details, round: Round): Boolean =
    posted.directions == Round.detailText(round.directions) && posted.coordinatorNote == Round.detailText(
      round.coordinatorNote) &&
      posted.deadline == round.deadline

  /** The texts' fields of a posted form, as posted (a refused Distribute's form shows them again). */
  def detailsData(data: Map[String, String]): Map[String, String] =
    data.view.filterKeys(k => EditRound.DetailFields(k) || k == "detailsShown").toMap

  /** The jurors form's figures and choices, as the page shows them; `job`, the round's latest distribution job as the
    * page's reading has it ([[JurorsReading]]: the header's phase read from the same job).
    */
  def jurorsView(contest: ContestJury, round: Round, roundsService: RoundService, criteriaEnabled: Boolean,
      job: Option[Job])(implicit messages: Messages, session: DBSession): JurorsFormView = {
    // its state as the Rounds page says it (RoundStartBlock): its images being selected (a fill held for
    // review running: the page shows the job and reloads as it ends), or, neither that nor in review,
    // being distributed or its creation failed, cancelled or not finished
    val block = RoundStartBlock.of(round, job)
    val filling = block.contains(RoundStartBlock.Selecting)
    val ready = round.inReview && !job.exists(_.isActive)
    val contestRounds = Round.findByContest(round.contestId)
    // the form's figures: the files that passed the filters, and per place (only once the fill ended), the round's
    // jurors and, while the form is shown, the contest's, whether it has votes, D18's check, the jurors' signature and
    // the score rule's warning
    val inCount = if (ready) RoundImageJdbc.statusCounts(round.getId).getOrElse(RoundImageJdbc.Status.In, 0) else 0
    val places =
      if (!ready) None
      else placeCounts(contest, round, RoundImageJdbc.Status.In, None).map { case (scheme, counts) =>
        (scheme, scheme.places(counts.map { case (p, n) => p -> Some(n) }))
      }
    val roundJurors = User.distributionJurors(round.getId).sortBy(_.getId)
    val loadedJurors = if (ready) User.loadJurors(round.contestId) else Nil
    val voted = ready && RoundImageJdbc.hasVotes(round.getId)
    val prevChanged = ready && RoundService.prevChanged(round)
    val jury = RoundService.jurySignature(round.getId)
    val scoreRuleWarning = RoundController.ScoreRuleWarning.of(round.getId, contestRounds)
    val criterionIds = RoundCriterion.idsOf(round.getId)
    val contestJurors = loadedJurors.filter(_.deletedAt.isEmpty)
    val chosen = if (roundJurors.nonEmpty) roundJurors.flatMap(_.id) else contestJurors.flatMap(_.id)
    // the rating's rule (RoundService.ratingChangeRefusal: no cast vote, no later round taking its files), read only
    // while the form is shown; locked: its reason, as the round form and Round info say it
    val ratingRefusal = if (ready) RoundService.ratingChangeRefusal(round) else None
    val ratesEditable = ready && ratingRefusal.isEmpty
    val ratesLock = ratingRefusal.fold[SettingLock](SettingLock.Editable)(e =>
      SettingLock.Locked(e.key, e.args, round +: contestRounds))
    JurorsFormView(
      round = round,
      job = job,
      jobTitle = job.map(roundsService.jobTitle(_, Seq(round))),
      filling = filling,
      ready = ready,
      inCount = inCount,
      placeLabel = places.map { case (scheme, _) => PlaceMenu.placeLabel(scheme) },
      places = places.fold(Seq.empty[Place])(_._2),
      roundJurors = roundJurors,
      contestJurors = contestJurors,
      jurorsEditable = ready && !voted,
      ratesEditable = ratesEditable,
      ratesLock = ratesLock,
      // with criteria turned off, a rated round with criteria stays a Rating (RoundEditState.voteType)
      voteTypeLock = if (!ratesLock.editable) ratesLock
      else if (RoundEditState.voteTypeHeld(round, criteriaEnabled))
        SettingLock.Locked(RoundEditState.VoteTypeCriteriaKey)
      else SettingLock.Editable,
      prevChanged = prevChanged,
      reapplyUnfinished = reapplyUnfinished(round, job),
      form = distributeForm.fill(DistributeChoice(jurorsShown = true, chosen.map(_.toString),
        Some(round.distribution), confirmPrevChanged = false, jury = Some(jury),
        rates = Some(round.rates.id), averageRule = Some(round.averageRule.param),
        criteria = criterionIds.map(_.toString),
        criteriaShown = true, worstMark = round.worstMark, worstMarkShown = true,
        ratingSignature = Some(RoundService.ratingSignature(round, criterionIds)),
        // the texts for the jurors as stored, also those saved on the round form before they moved here (D2)
        directions = round.directions, coordinatorNote = round.coordinatorNote, deadline = round.deadline.map(_.toString),
        detailsShown = true)),
      criteria = CriterionJdbc.all(),
      scoreRuleWarning = scoreRuleWarning,
      criteriaEnabled = criteriaEnabled,
      storedCriteria = criterionIds,
      // being set up: step 3's heading and the step bar
      nextStep = RoundNextStep.of(round, job, inCount),
      // the highest rate's prefill: 5, or its previous rounds' largest rated one
      ratePrefill = RatingChoice.prefill(
        if (round.previousIds.isEmpty) Nil else Round.findByIds(round.contestId, round.previousIds)),
      block = block,
      contestRounds = contestRounds,
      contest = Some(contest)
    )
  }

  /** "Jurors and voting"'s frame (part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): the bar of rounds,
    * each its Jurors and voting, from the contest's rounds `v` read, with their lineage; the round's header; the tab's
    * help line, the guide's page of the tab once the round is given out (`givenOut`: the page's sections shown). As
    * `user`, in the round's contest; the Rounds page's `filter`. None without a header.
    */
  def jurorsFrame(user: User, v: JurorsFormView, header: Option[RoundHeader], givenOut: Boolean,
      filter: RoundsFilter): Option[RoundFrame] =
    header.map(h =>
      RoundFrame.of(h, user, v.round, v.contestRounds,
        v.contest.map(RoundLineage.of(v.contestRounds, _)), filter, Some(RoundFrame.Help.jurors(givenOut)),
        RoundFrame.Width.Full))

  /** A re-apply failed or cancelled: its filters saved, its files half chosen (Distribute refuses). */
  def reapplyUnfinished(round: Round, job: Option[Job]): Boolean =
    round.inReview && job.exists(j => RoundDistributionHandler.reapplyMode(j) && !j.isDone && !j.isActive)

  /** "Jurors and voting" as `user` (in the round's contest) sees it, its sections for `sessionUser` (the user as the
    * action's builder passes them, [[RoundJurorsPage.load]]), `choice`'s section previewed and a refused confirm's
    * `notice` at its section, a success the flash places at a section there ([[RoundJurorsPage.successOf]]); a round
    * not given out, its jurors form, the notice as its error. Shared by the page and
    * the POSTs of the jury's changes, which show it again on a refusal without switching the session's contest. None:
    * the round's contest is gone. The viewer, the phase, the facts and the own-votes answer are read here, at the
    * render, the answer after the jurors' table's counts ([[RoundJurorsPage.loadAs]]): a POST whose own check read them
    * before does not pass that reading, so the page shows nothing read before its counts (as the table's template
    * asked the rule at its render).
    */
  def jurorsPage(user: User, sessionUser: User, round: Round, roundsService: RoundService,
      rebalance: RoundRebalanceService,
      criteriaEnabled: Boolean, choice: Option[RoundJurorsPage.Choice], notice: Option[RoundJurorsPage.Notice],
      rating: Option[Form[RoundJurorsPage.RatingPosted]] = None, texts: Option[Form[RoundService.Details]] = None)(
      implicit
      request: RequestHeader,
      messages: Messages): Option[Html] =
    PoolTxRunner.read { implicit s =>
      jurorsPageRead(user, sessionUser, round, roundsService, rebalance, criteriaEnabled, choice, notice, rating, texts)
    }.map(_())

  /** [[jurorsPage]] in the action's read: the page's reads, and its render to run after the read. */
  def jurorsPageRead(user: User, sessionUser: User, round: Round, roundsService: RoundService,
      rebalance: RoundRebalanceService, criteriaEnabled: Boolean, choice: Option[RoundJurorsPage.Choice],
      notice: Option[RoundJurorsPage.Notice], rating: Option[Form[RoundJurorsPage.RatingPosted]] = None,
      texts: Option[Form[RoundService.Details]] = None)(implicit request: RequestHeader, messages: Messages,
      session: DBSession): Option[() => Html] =
    ContestJuryJdbc.findById(round.contestId).map { contest =>
      // the viewer, the phase and the facts read once, for the page's body, its sections and its header (a POST that
      // read them for its own check reads them again here, after the counts): every fact where the sections show (a
      // round given out or held, RoundJurorsPage.Phases), which is also where the header shows a button
      // (RoundHeader.factsNeeded); none before
      val r = JurorsReading(sessionUser, round)
      val view = jurorsView(contest, round, roundsService, criteriaEnabled, r.reading.latestDistribution)
      val page = r.viewer.flatMap(v =>
        RoundJurorsPage.loadAs(sessionUser, round, roundsService, rebalance, criteriaEnabled,
          choice, notice, v, r.reading.phase, r.facts, r.others))
        .map(p =>
          p.copy(success = RoundJurorsPage.successOf(request.flash), rating = rating.getOrElse(p.rating),
            texts = texts.getOrElse(p.texts)))
      // the round's header and menu (round/menu, design D step 3), Jurors and voting current, with the Rounds page's
      // filter the page keeps
      val header = r.viewer.flatMap(v =>
        RoundHeader.of(round, v, r.reading,
          Option.when(RoundHeader.factsNeeded(v, r.reading.phase))(r.facts), MenuTab.Jurors,
          Some(RoundOrigin.Jurors),
          RoundOrigin.filterOf(request)))
      () =>
        views.html.round.jurorsForm(user,
          if (page.isEmpty) view.copy(error = notice.map(_.text).orElse(view.error)) else view,
          page, jurorsFrame(user, view, header, page.isDefined, RoundOrigin.filterOf(request)))(request.flash, messages,
          request)
    }

  /** "Jurors and voting"'s reading of `round` for `sessionUser` (the user as the action's builder passes them): the
    * viewer, the phase with what it was read from, and the facts, read once (the facts on first use) for the page's
    * sections, its header and a POST's own check of what it offers; and whether the user sees the other jurors' votes
    * (`others`), the rule asked once, for the jurors' table (no fact of `flow.RoundActions` asks it since the
    * maintainer's decision of 2026-12-10). The viewer and the phase are read in the action's read
    * ([[JurorsReading.apply]]); the facts and the rule on first use, each in the read of the one who asks (a session
    * given, never kept), then kept.
    */
  final class JurorsReading private (sessionUser: User, round: Round, val viewer: Option[Viewer],
      val reading: RoundPhases.Reading) {
    private var factsRead: Option[RoundFacts] = None
    private var othersRead: Option[Boolean] = None

    /** The conflict-of-interest rule for the user in the round's contest: the jurors' table's answer
      * ([[RoundJurorsPage.others]]), never one derived from facts, which may not have asked it.
      */
    def others(implicit session: DBSession): Boolean = othersRead.getOrElse {
      val read = GalleryService.othersVotesVisible(Secured.inContest(sessionUser, round.contestId), round)
      othersRead = Some(read)
      read
    }

    def facts(implicit session: DBSession): RoundFacts = factsRead.getOrElse {
      val read = RoundActionFacts.read(sessionUser, round, reading.latestJob, reading.latestDistribution)
      factsRead = Some(read)
      read
    }

    /** What `flow.RoundActions` says of `action` now, as [[RoundJurorsPage.availability]] does: Hidden for anyone but the
      * round's admins and root, whose facts are then not read.
      */
    def availability(action: String)(implicit session: DBSession): Availability =
      viewer.filter(RoundJurorsPage.Viewers).fold[Availability](Availability.Hidden)(v =>
        RoundActions.of(reading.phase, v, facts).getOrElse(action, Availability.Hidden))
  }

  object JurorsReading {

    /** The viewer and the phase of `round` for `sessionUser`, in the action's read. */
    def apply(sessionUser: User, round: Round)(implicit session: DBSession): JurorsReading =
      new JurorsReading(sessionUser, round, RoundViewers.of(sessionUser, round), RoundPhases.reading(round))
  }

  /** Who may open the review pages, in the round's contest (D20): its admins and organizers. */
  val ViewRoles: Set[String] = User.ADMIN_ROLES ++ User.ORG_COM_ROLES

  /** Whether `user` (in the round's contest, `Secured.inContest`) may open the round's review page, Matching files: the
    * page's own check, for the links to it on other pages.
    */
  def mayOpen(user: User, round: Round): Boolean =
    Secured.ContestPermission(ViewRoles, Some(round.contestId))(user)

  /** The views of a round's votes that are empty until it is distributed: its gallery, by rate and file list. */
  val VoteViews: Set[GalleryView] = Set(GalleryView.Gallery, GalleryView.ByRate, GalleryView.FileList)

  /** Where a link to the round's `view` goes for `user` while the round is not yet distributed (`distributing`: in
    * review or being set up; the maintainer, 2026-12-02): its Matching files, for those who may open that page, as one of
    * the [[VoteViews]] would only be empty. None: the view's own page (a distributed round, another view, or someone
    * who may not open Matching files).
    */
  def filesPageFor(user: User, round: Round, view: GalleryView): Option[String] =
    Option.when(round.distributing && VoteViews.contains(view) && mayOpen(user, round))(
      routes.RoundReviewController.files(round.getId).url)

  /** The flash key by which Distribute tells the review page its job (the id): if it has ended by the time the
    * page is opened, the page goes on to the round's statistics.
    */
  val DistributeFlash = "distributeJob"

  /** The round's distribute (mode `distribute`, from its review, not a top-up of waiting files) of id `jobId`, if it
    * has ended and opened the round (no longer `distributing`); None for any other job, of this round or another.
    */
  def distributedJob(round: Round, jobId: Long)(implicit session: DBSession): Option[Job] =
    if (round.distributing) None
    else JobJdbc.findById(jobId).filter { j =>
      j.kind == RoundDistributionHandler.Kind && j.subjectType.contains(RoundDistributionHandler.SubjectType) &&
        j.subjectId == round.id && RoundDistributionHandler.distributeMode(j) && !RoundDistributionHandler.topUpWaiting(
          j) &&
        j.isDone
    }

  /** The statistics page's notice after the distribute `jobId` ([[distributedJob]]): the round's files given out, by
    * all its distributions (not the job's own count, which a distribute run again after a failure, or retried, keeps
    * for its own run only), and its jurors now; both read when the notice is shown.
    */
  def distributedNotice(round: Round, jobId: Long)(implicit session: DBSession): Option[DistributedNotice] =
    distributedJob(round, jobId).map(_ =>
      DistributedNotice(round, RoundImageJdbc.givenOutCount(round.getId), User.distributionJurors(round.getId).size))

  /** Where the review page's job status goes when the round's distribute ends: the round's statistics with its
    * notice; None for any other job (a fill, a re-apply, a distributed round's top-up: the page reloads).
    */
  def statsAfter(round: Round, job: Job): Option[String] =
    Option.when(round.distributing && job.isActive && job.kind == RoundDistributionHandler.Kind &&
      RoundDistributionHandler.distributeMode(job) && !RoundDistributionHandler.topUpWaiting(job))(
      routes.RoundController.roundStat(round.getId, Some(job.id)).url)

  /** Matching files' tabs (`tab`): the round's files `in` it, deleted on Commons, disqualified; each the `round_image`
    * status it lists.
    */
  val Tabs: Seq[String] = Seq(RoundImageJdbc.Status.In, RoundImageJdbc.Status.Deleted, RoundImageJdbc.Status.Dq)

  /** Matching files' lines tab (`tab=lines`, design D step 4, part 3): a list version's lines, not a status of
    * `round_image`, so not one of [[Tabs]].
    */
  val LinesTab = "lines"

  /** The page's tabs (`tab`): its [[Tabs]] of files, then its lines tab. Only the page itself and the header's landing
    * take the lines tab; its large view, its place menu's JSON and a comment's return take [[Tabs]] only.
    */
  val PageTabs: Seq[String] = Tabs :+ LinesTab

  /** Matching files' lines tab of the list version `v` (its preview job if it is a proposed one), as the page of its own
    * read it: the lines of the sub-tab `show` (one of `RoundSourceSnapshot.Show.Values`, else all), a page of them
    * clamped to the list's, the count of all its lines, its summary (the round's `source` where it is the version shown,
    * else the version's own: a proposed, retained or older one) and its not-eligible count by why, a conflict of
    * interest only where [[RoundSourceController.showsCoi]]. `named`: the version the address names, kept by the tab's
    * addresses; `back`: the request's origin and filter, which "Back to the preview" carries. A proposed version links
    * its preview only for a viewer who may open it ([[RoundSourcePreviewController.mayOpenPreview]]: not an organizer who
    * judges the open round, the maintainer's decisions of 2026-12-08 and 2026-12-10).
    */
  def linesTabView(user: User, round: Round, v: Long, previewJob: Option[Long], named: Option[Long], show: String,
      page: Int,
      source: Option[RoundSourceSnapshot.Summary], filter: RoundsFilter, back: RoundOrigin.Back)
      : LinesTabView = {
    import services.distribution.RoundSourceSnapshot
    val shown = RoundSourceSnapshot.Show.Values.find(_ == show).getOrElse(RoundSourceSnapshot.Show.All)
    val count = RoundSourceSnapshot.lineCount(v, shown)
    val last = math.max(1, (count + Pager.pageSize - 1) / Pager.pageSize)
    val pager = Pager(math.min(math.max(1, page), last), count)
    val lines = RoundSourceSnapshot.linesPage(v, shown, pager.pageSize, pager.offset)
    // All lines' count on its tab (the maintainer, 2026-12-02: without it, a page of lines read as the whole list)
    val total = if (shown == RoundSourceSnapshot.Show.All) count
    else RoundSourceSnapshot.lineCount(v, RoundSourceSnapshot.Show.All)
    // the round's current version, or the version it shows while a newer Commons category reading isn't done (R6b,
    // decided 2026-11-30): the head's summary; the proposed one itself (never current); a retained or older version: its
    // own mode and counts (its Commons category title and help kept)
    val summary =
      if (previewJob.isDefined) RoundSourceSnapshot.summaryOf(v)
      else source.filter(s => s.shownId.orElse(s.id).contains(v)).orElse(RoundSourceSnapshot.summaryOf(v, own = true))
    val showCoi = RoundSourceController.showsCoi(user, round)
    // its files not eligible by why (V124), counted with the summary's counts (of this version)
    val reasons =
      RoundSourceSnapshot.breakdown(summary.fold(Map.empty[(String, Option[String]), Int])(_.notEligible), showCoi)
    val previewOpen = previewJob.isDefined && RoundSourcePreviewController.mayOpenPreview(user, round)
    LinesTabView(round, v, named, shown, pager, lines, summary, previewJob, total.toLong, showCoi, reasons, filter, back,
      previewOpen)
  }

  /** The large view's parameter (and a comment's) that names the page its way back to the list leads to. */
  val BackParam = "back"

  /** `back` as the large view reads it: the one word `dq` (the Disqualified tab), anything else none, never a URL. */
  def backOf(value: Option[String]): Option[String] = value.filter(_ == RoundImageJdbc.Status.Dq)

  /** Disqualify and Requalify on the Disqualified tab as `flow.RoundActions` answers them (`coi-disqualify`,
    * `coi-requalify`) for the viewer in the phase, from the facts the page's header read (with
    * [[RoundActionFacts.withConflicts]]); none read (not needed, [[RoundHeader.factsNeeded]]: a round not given out or
    * held, whose answer the phase alone decides, or a viewer offered nothing) the defaults. Hidden for no viewer.
    */
  def conflictActions(phase: Option[Phase], viewer: Option[Viewer], facts: Option[RoundFacts])
      : (Availability, Availability) =
    (for (p <- phase; v <- viewer) yield {
      val actions = RoundActions.of(p, v, facts.getOrElse(RoundFacts()))
      (actions("coi-disqualify"), actions("coi-requalify"))
    }).getOrElse((Availability.Hidden, Availability.Hidden))

  /** The round's files of `status` in each of the contest's places ([[PlaceScheme]]), with the
    * scheme: countries counted as every page counts them ([[PlaceScheme.Countries.counts]] of the
    * round's files, `countries` if already read), regions by the round's files' monument ids
    * ([[ImageJdbc.regionCounts]]); None for a contest of neither.
    */
  def placeCounts(contest: ContestJury, round: Round, status: String, countries: Option[PlaceScheme.Countries])(
      implicit session: DBSession): Option[(PlaceScheme, Map[String, Int])] =
    countries.orElse(Option.when(PlaceScheme.byCountries(contest))(PlaceScheme.countries(contest)).flatten) match {
      case Some(cs)                               => Some(cs -> cs.counts(RoundImageJdbc.pageIds(round.getId, status)))
      case None if PlaceScheme.byRegions(contest) =>
        Some(PlaceScheme.Regions(contest) -> ImageJdbc.regionCounts(ImageJdbc.FileList.RoundImages(round.getId, status)))
      case None => None
    }

  /** Distribute's form: the jurors form's juror picker (`jurors[]`, ids) and "file distribution"
    * select (jurors per file, 0 for all), `jurorsShown` when the page had them (a POST without, the
    * rounds list's, keeps the round's jurors), and the D18 confirmation.
    */
  val distributeForm: Form[DistributeChoice] = Form(mapping(
    "jurorsShown" -> boolean,
    "jurors" -> seq(text).verifying("error.invalid", _.size <= 10000),
    "distribution" -> optional(number(min = 0)),
    "confirmPrevChanged" -> boolean,
    // the round's jurors as the page showed them (RoundService.jurySignature)
    "jury" -> optional(text(maxLength = 20000)),
    // the vote type and a rating's highest rate (`voteType`, `maxRate`), or an older client's `rates`: the rates id;
    // none keeps the round's
    "" -> of(RatingChoice.optional),
    "averageRule" -> optional(text).verifying("error.invalid", _.forall(AverageRule.parse(_).isDefined)),
    "criteria" -> seq(text).verifying("error.invalid", _.size <= Criterion.MaxEntries),
    "criteriaShown" -> boolean,
    "worstMark" -> boolean,
    "worstMarkShown" -> boolean,
    "ratingSignature" -> optional(text(maxLength = 10000)),
    // the texts for the jurors (V119), set here while the round is being set up (the setup steps plan D2), with the
    // round form's limits; the hidden field says the form had them: a client without it keeps the stored ones
    "directions" -> EditRound.detailMapping,
    "coordinatorNote" -> EditRound.detailMapping,
    "deadline" -> EditRound.deadlineMapping,
    "detailsShown" -> boolean
  )(DistributeChoice.apply)(v => Some(Tuple.fromProductTyped(v))))
}

/** What Distribute's form posted ([[RoundReviewController.distributeForm]]). */
final case class DistributeChoice(
    jurorsShown: Boolean = false,
    jurors: Seq[String] = Nil,
    distribution: Option[Int] = None,
    confirmPrevChanged: Boolean = false,
    jury: Option[String] = None,
    rates: Option[Int] = None,
    averageRule: Option[String] = None,
    criteria: Seq[String] = Nil,
    criteriaShown: Boolean = false,
    worstMark: Boolean = false,
    worstMarkShown: Boolean = false,
    ratingSignature: Option[String] = None,
    directions: Option[String] = None,
    coordinatorNote: Option[String] = None,
    deadline: Option[String] = None,
    detailsShown: Boolean = false
) {

  /** The texts for the jurors as posted, as stored ([[Round.detailText]], the deadline a date): None without the
    * fields (a client without them keeps the round's).
    */
  def details: Option[RoundService.Details] = Option.when(detailsShown)(RoundService.Details(
    Round.detailText(directions), Round.detailText(coordinatorNote), deadline.flatMap(EditRound.deadline)))
}

/** The round statistics page's notice after a distribute ([[RoundReviewController.distributedNotice]]): round
  * `round`'s `files` given out to its `jurors`, each count by its plural form.
  */
final case class DistributedNotice(round: Round, files: Long, jurors: Int) {
  def text(implicit messages: Messages): String = {
    val lang = messages.lang.language
    messages("round.distributed.notice", RoundLabel.of(round),
      messages("round.distributed.files." + Plural.form(files, lang), files),
      messages("round.distributed.jurors." + Plural.form(jurors.toLong, lang), jurors))
  }
}

/** A re-apply's result (P3-5): files added, files removed (no longer passing, D16) and the first
  * of those removed.
  */
final case class ReapplyDiff(added: Long, removed: Long, removedTitles: Seq[String])

/** A list round's checked files a fill left out, and the first of their titles. */
final case class ListLeftOut(count: Long, titles: Seq[String])

/** The review page's summary: the round's files by status and by how they were added, its
  * conflicts of interest, its latest distribution job, its jurors, and whether the viewer may
  * distribute it now (the jurors form's link).
  */
final case class RoundReview(
    round: Round,
    statusCounts: Map[String, Int],
    addedHow: Map[String, Int],
    conflicts: Int,
    job: Option[Job],
    /** The job's title: its status's label (snippets/jobStatus). */
    jobTitle: Option[String] = None,
    mayDistribute: Boolean,
    mayEdit: Boolean = false,
    roundJurors: Seq[User] = Nil,
    prevChanged: Boolean = false,
    reapplied: Option[ReapplyDiff] = None,
    reapplyUnfinished: Boolean = false,
    /** The rounds it was created from and those created from it, those the viewer may see. */
    links: RoundLineage.Links = RoundLineage.Links.empty,
    nextStep: Option[RoundNextStep] = None,
    /** The contest's files (step 2's heading), if it is being set up. */
    contestFiles: Long = 0L,
    source: Option[RoundSourceSnapshot.Summary] = None,
    /** Its list's files not eligible by why (V124, [[services.distribution.RoundSourceSnapshot.breakdown]]). */
    sourceReasons: Seq[(String, Int)] = Nil,
    listLeftOut: Option[ListLeftOut] = None,
    /** The viewer sees the round's organisation info ([[User.canViewOrgInfo]]): its coordinator note. */
    showNote: Boolean = false,
    /** The files its upload-date rule left out in its latest fill (V121): a round with a rule only. */
    uploadsLeftOut: Option[UploadTally] = None,
    /** A round with an upload-date rule whose files' change can be previewed ([[services.distribution.SourcePreview.editable]]):
      * its files whose first upload is not checked (kept by a change of its files while Commons gave no upload time for
      * them), which a preview of a change looks up again; 0 for any other round (not read).
      */
    uploadsUnchecked: Long = 0L,
    /** Beside its source: why its source can't be changed now, if so ([[RoundSourcePreviewController.sourceEditState]];
      * nothing for one who may change it: File rules' Which files).
      */
    sourceEdit: Option[SourceEditState] = None,
    /** Its latest change of source and filters, for a viewer who sees other jurors' votes in it. */
    sourceChange: Option[SourceChange] = None,
    /** Its latest job's files also added to the contest's files (R6a), if it did any, and whether the box was
      * ticked but the contest's files are a shared category (none added).
      */
    toContest: Option[Passes] = None,
    /** Its distribute from the review running: the statistics page its job status opens when it ends. */
    statsAfterJob: Option[String] = None,
    /** The round's frame (part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): the bar of rounds, its
      * header and menu (design D, step 3), Matching files current, and the tab's help line; None for a viewer with no
      * menu (none of those who open the page).
      */
    frame: Option[RoundFrame] = None,
    /** The Rounds page's filter, Status included, carried by the page's links into the round's other pages and back. */
    filter: RoundsFilter = RoundsFilter.Default,
    /** Its Disqualified tab's tables and actions, on that tab only. */
    disqualified: Option[DisqualifiedTab] = None,
    /** Its lines tab is listed: the round's current source has lines, or a version named in the address is shown. */
    linesListed: Boolean = false,
    /** The version the lines tab's address names, while it is shown: the tab's link keeps it. */
    linesNamed: Option[Long] = None,
    /** Its lines tab's lines, on that tab only. */
    lines: Option[LinesTabView] = None,
    /** Root's "Repair the round's file list" ([[RoundImageCheckController.checkRound]]), with the round's latest repair
      * job if any: root's only, on the first tab only (none for anyone else, and on the other tabs).
      */
    repair: Option[Option[Job]] = None
) {

  /** The round's header and menu, the frame's. */
  def header: Option[RoundHeader] = frame.map(_.header)

  /** Its files given out (no longer `distributing`: open or stopped, also long ago or never reviewed): the review
    * page says so (its statistics are the header's tab), and keeps none of its edits (File rules is the header's tab).
    */
  def distributed: Boolean = !round.distributing

  def count(status: String): Int = statusCounts.getOrElse(status, 0)

  /** Its files being searched now (a fill or a re-apply running: RoundStartBlock.Selecting): the files of before, and
    * anything made of them (the page's gallery, its files' CSV), are not shown until the search ends.
    */
  def searching: Boolean =
    RoundStartBlock.of(round, job).contains(RoundStartBlock.Selecting)

  /** Its files' CSV is offered: the round has files and none are being searched (the maintainer, 2026-12-02: offered
    * during a search, it downloaded its header only).
    */
  def entriesOffered: Boolean = !searching && statusCounts.values.exists(_ > 0)
}

/** Matching files' Disqualified tab (design D, step 4, part 2; `round/files/disqualified`): the round's conflicts of
  * interest, disqualified files and history ([[RoundConflicts.review]]), Disqualify and Requalify as `flow.RoundActions`
  * answers them ([[RoundReviewController.conflictActions]]; an open round offers them as a stopped one, part 3): where
  * refused, the reason in their place is the one message, as on "Jurors and voting". Its two tables a page each
  * ([[RoundConflicts.PageSize]]; part 2 of docs/plans/2026-12-06-disqualify-open-round.md): the conflicts at `coiPage`,
  * the disqualified files at `dqPage`, each with its pager under it; every address of the tab itself (the pagers', the
  * forms' landing, the job's way on) keeps both pages, the tab and the Rounds page's filter.
  */
final case class DisqualifiedTab(round: Round, review: RoundConflicts.Review, disqualify: Availability,
    requalify: Availability, filter: RoundsFilter, job: Option[Job] = None,
    mayManage: Boolean = false) {
  import DisqualifiedTab.TabPages

  /** The pages of its two tables shown. */
  def pages: TabPages = TabPages(review.coiPage, review.dqPage)

  /** The tab's own address at its pages, with the Rounds page's filter: where the job's status goes when the job is
    * done (the new tables).
    */
  def url: String = DisqualifiedTab.urlOf(round, filter, pages)

  /** The conflicts' pager (under their table): its pages' addresses keep the disqualified files' page, and lead to the
    * table they page, under its heading "Their files" (not the section's: the people's table is above it).
    */
  def coiPager: Pager = Pager(review.coiPage, review.matchesTotal, RoundConflicts.PageSize)
  def coiPageUrl(page: Int): String = DisqualifiedTab.urlOf(round, filter, pages.copy(coi = page)) + "#coi-files"

  /** The disqualified files' pager (under their table): its pages' addresses keep the conflicts' page. */
  def dqPager: Pager = Pager(review.dqPage, review.disqualifiedTotal, RoundConflicts.PageSize)
  def dqPageUrl(page: Int): String =
    DisqualifiedTab.urlOf(round, filter, pages.copy(dq = page)) + "#coi-disqualified-heading"

  /** Whether the checkboxes and the form of an action are shown: where it is offered. */
  def offered(action: Availability): Boolean = action == Availability.Offered

  /** The large view of a file of the tables, in the list it is in now (`tab`: in, deleted or dq, its status in the round),
    * its way back the tab (`back=dq`), with the filter; None for a file in none of the lists (out of the round).
    */
  def fileUrl(pageId: Long): Option[String] =
    review.statusOf(pageId).filter(RoundReviewController.Tabs.contains).map(t =>
      filter.addTo(
        routes.RoundReviewController.file(round.getId, pageId, t, "all", None, Some(RoundImageJdbc.Status.Dq)).url))
}

object DisqualifiedTab {

  /** The pages of the tab's two tables: the conflicts' (`coiPage`) and the disqualified files' (`dqPage`), from 1. */
  final case class TabPages(coi: Int = 1, dq: Int = 1) {

    /** The parameters of the pages other than the first, in that order. */
    def params: Seq[(String, String)] =
      Seq(Option.when(coi > 1)(TabPages.Coi -> coi.toString), Option.when(dq > 1)(TabPages.Dq -> dq.toString)).flatten

    /** `url` with [[params]] added to its query. */
    def addTo(url: String): String =
      if (params.isEmpty) url
      else url + (if (url.contains('?')) "&" else "?") + params.map { case (k, v) => s"$k=$v" }.mkString("&")
  }

  object TabPages {
    val Coi = "coiPage"
    val Dq = "dqPage"

    /** A page's parameter as a typed field (secure-coding §1): a number, or none (also for anything else). */
    def form(name: String): Form[Option[Int]] = Form(single(name -> optional(number)))

    /** The pages `read` gives for the two names (a page's GET or a form's hidden fields), 1 where it gives none or
      * less; past the last, [[RoundConflicts.review]] clamps it.
      */
    def of(read: String => Option[Int]): TabPages =
      TabPages(read(Coi).fold(1)(math.max(_, 1)), read(Dq).fold(1)(math.max(_, 1)))
  }

  /** The tab's address at `pages`, with the Rounds page's filter. */
  def urlOf(round: Round, filter: RoundsFilter, pages: TabPages): String =
    filter.addTo(pages.addTo(routes.RoundReviewController.files(round.getId, RoundImageJdbc.Status.Dq).url))
}

/** Matching files' lines tab (design D, step 4, part 3; `round/files/lines`): a list version's lines (`sourceId`), as the
  * page of its own (`/admin/rounds/source/{id}`, now a redirect) showed them ([[RoundReviewController.linesTabView]]).
  * Its addresses carry the Rounds page's filter, the tab, the version the address named (`named`) and the sub-tab.
  * `previewOpen`: a proposed version (`previewJob`) whose preview the viewer may open, linked by "Back to the preview".
  */
final case class LinesTabView(round: Round, sourceId: Long, named: Option[Long], show: String, pager: Pager,
    lines: Seq[RoundSourceSnapshot.Line],
    summary: Option[RoundSourceSnapshot.Summary],
    previewJob: Option[Long], total: Long, showCoi: Boolean, reasons: Seq[(String, Int)], filter: RoundsFilter,
    back: RoundOrigin.Back, previewOpen: Boolean) {
  import services.distribution.RoundSourceSnapshot.Show

  /** `url` (an address of the tab itself) with the Rounds page's filter and, while a preview's proposed version is
    * shown with its "Back to the preview" ([[previewOpen]]), the preview's origin (`from`), so that the link keeps it
    * after a sub-tab, a page or the tab's own link (review V2); `from` rides on Matching files only then.
    */
  def addTo(url: String): String = if (previewOpen) back.addTo(url) else filter.addTo(url)

  /** The tab at the sub-tab `show` and the page `page`, with the version named, the filter and a preview's origin. */
  def url(show: String, page: Int): String =
    addTo(routes.RoundReviewController.files(round.getId, RoundReviewController.LinesTab, page, version = named,
      show = show).url)

  /** The pager's page `page` of the sub-tab shown. */
  def pageUrl(page: Int): String = url(show, page)

  /** The version's line report (CSV), with the filter as the page's other links (the download ignores it). */
  def reportUrl: String = filter.addTo(routes.RoundSourceController.report(sourceId).url)

  /** A Commons category's files (R6b): named as such. */
  def commonsCategory: Boolean =
    summary.exists(_.mode.contains(RoundSourceSnapshot.CommonsCategory))

  /** A sub-tab's count, from the summary (All: the count of its lines). */
  def counted(filter: String): Option[Long] =
    summary.flatMap(s =>
      filter match {
        case Show.Eligible      => Some(s.eligible)
        case Show.Ineligible    => Some(s.ineligible)
        case Show.NotFoundLines => Some(s.notFound)
        case Show.SkippedLines  => Some(s.skipped)
        case _                  => None
      }).map(_.toLong).orElse(Option.when(filter == Show.All)(total))

  /** The sub-tabs: an entries export's rows not taken (Q8) only where there are some. */
  def subTabs: Seq[String] = Show.Values.filter(f => f != Show.SkippedLines || summary.exists(_.skipped > 0))
}

/** The comments of a review list's file (its large view): the contest's on it, the names of the
  * other rounds they were written in, and whether the viewer may write one.
  */
final case class ReviewComments(comments: Seq[Comment], rounds: Map[Long, Round], mayComment: Boolean)

/** The jurors form of a round in review ([[RoundReviewController.jurors]]).
  *
  * @param filling     the round's fill runs (the form waits for it)
  * @param ready       the round is in review with no job: the form is shown
  * @param inCount     the images that passed the filters (`in` the round)
  * @param placeLabel  the message key of the contest's places (countries, regions), if it has any
  * @param places      those images in each place, if the contest has places
  */
final case class JurorsFormView(
    round: Round,
    job: Option[Job],
    /** The job's title: its status's label (snippets/jobStatus). */
    jobTitle: Option[String] = None,
    filling: Boolean,
    ready: Boolean,
    inCount: Int,
    placeLabel: Option[String],
    places: Seq[Place],
    roundJurors: Seq[User],
    contestJurors: Seq[User],
    jurorsEditable: Boolean,
    ratesEditable: Boolean,
    /** The rating's lock, with its reason when locked (RoundService.ratingChangeRefusal). */
    ratesLock: SettingLock = SettingLock.Editable,
    /** The vote type's own lock ([[RoundEditState.voteType]]): the rating's, or Rating held for a round with criteria
      * while criteria are turned off.
      */
    voteTypeLock: SettingLock = SettingLock.Editable,
    criteria: Seq[Criterion],
    /** Criteria offered ([[services.CriteriaSwitch]]); off: a round's own listed read only, none chosen. */
    criteriaEnabled: Boolean,
    /** The round's stored criteria, by position: listed read only while criteria are off, from the round itself (a
      * refused Distribute's form shown again carries what was posted, none while off).
      */
    storedCriteria: Seq[Long],
    scoreRuleWarning: Option[RoundController.ScoreRuleWarning],
    prevChanged: Boolean,
    reapplyUnfinished: Boolean,
    form: Form[DistributeChoice],
    /** Being set up: its setup step (the step bar, step 3's heading). */
    nextStep: Option[RoundNextStep] = None,
    /** Its state as the Rounds page says it (None: open or stopped). */
    block: Option[RoundStartBlock] = None,
    /** The highest rate's prefill ([[RatingChoice.prefill]] of its previous rounds). */
    ratePrefill: Int = RatingChoice.DefaultMax,
    /** A refused Distribute shown on the form again, its texts for the jurors kept (the refusal's text). */
    error: Option[String] = None,
    /** The contest's rounds, as the page read them (the score rule's later rounds; the frame's bar of rounds). */
    contestRounds: Seq[Round] = Nil,
    /** The round's contest, for its rounds' lineage (the frame's bar). */
    contest: Option[ContestJury] = None
)
