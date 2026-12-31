package plans

import controllers.{GalleryView, ListOrder, Pager, RoundList, VoteFilter}
import db.scalikejdbc.{CategoryLinkJdbc, ContestJuryJdbc, MonumentJdbc, Round, RoundStatLinks, RoundUser, User, VoteJdbc}
import plans.PlanSeed.{Corner, CornerFiles, Images}
import plans.StatementCapture.within
import scalikejdbc.{AutoSession, DB, DBSession}
import services.imports.DeletedFiles
import services.{GalleryService, TestRoundServices}
import testkit.TestData
import ua.org.wikimedia.wlx.jury.{CommentJdbc, Image}

/** What QueryPlanSpec runs, as the corner's juror, each in its own capture context. The SQL is
  * the code's; the list of calls follows the juror's pages (GalleryController.galleryOf, the
  * large view's show and vote): kept by hand, so a new page or job adds a scenario here.
  */
object PlanScenarios {

  /** The auto session of the fixture's reads and writes outside a transaction (the test bases' `s`). */
  private implicit val s: DBSession = AutoSession

  private val gallery = new GalleryService

  /** The juror's gallery in every order and tab (first and last page), a region, a file's
    * page, the large view, a vote from the large view, and the juror's counts.
    */
  def juror(corner: Corner): Seq[String] = {
    val round = corner.round
    val juror = corner.juror
    val jurorId = corner.jurorId
    val orders = Seq(ListOrder.FileOrder, ListOrder.ByRate, ListOrder.LatestVote, ListOrder.OldestVote)
    def list(order: ListOrder, filter: VoteFilter = VoteFilter.All, region: Option[String] = None) =
      RoundList(round, jurorId, region, filter, order, GalleryView.Gallery)

    def page(l: RoundList): Unit = {
      gallery.mayViewRound(juror, round, gallery.viewerRounds(juror, round))
      val counts = l.jurorCounts()
      val total = counts.map(_.total(l.filter, l.region)).getOrElse(l.count())
      val first = Pager(1, total, l.pageSize)
      // the Comments menu's number (with the filter on, the list's own total); the Votes choices
      // count what they open, from the counts above (decision 2 = A: no count of all the juror's
      // files)
      if (!l.comments) l.commentedCount()
      val files = l.files(first)
      // the page's comment badges
      CommentJdbc.countsByRoom(corner.contestId, files.map(_.pageId))
      if (first.pages > 1) l.files(Pager(first.pages, total, l.pageSize))
    }

    val galleries = for {
      order <- orders
      filter <- VoteFilter.ofRound(round)
    } yield {
      val name = s"gallery ${order.param} ${filter.param}"
      within(name)(page(list(order, filter)))
      name
    }

    // the toggle "Only with comments" (stack/128): the juror's files with a comment in the contest
    val withComments = orders.map { order =>
      val name = s"gallery ${order.param} with comments"
      within(name)(page(list(order).withComments(true)))
      name
    }

    val more = Seq(
      "gallery region" -> (() => page(list(ListOrder.FileOrder, region = Some("07")))),
      "gallery at a file" -> (() => { list(ListOrder.ByRate).position(corner.pageId); () }),
      "large view" -> (() => {
        val hood = list(ListOrder.FileOrder).around(corner.pageId)
        list(ListOrder.LatestVote).around(corner.pageId)
        // the strip's comment badges
        hood.foreach(h => CommentJdbc.countsByRoom(corner.contestId, h.following.map(_.pageId)))
        VoteJdbc.findBy(corner.pageId, jurorId, corner.roundId)
        CommentJdbc.findBySubjectAndContest(corner.pageId, corner.contestId)
        MonumentJdbc.find(f"${corner.pageId % 27 + 1}%02d-101-${corner.pageId}%05d")
        ()
      }),
      "vote" -> (() => {
        // from the large view by rate: the file's place, the vote, where it moved
        val byRate = list(ListOrder.ByRate)
        val unrated = corner.pageId + 1
        val hood = byRate.around(unrated)
        RoundUser.isStopped(corner.roundId, jurorId)
        TestData.rateVote(unrated, jurorId, corner.roundId, 3)
        hood.foreach(h => byRate.voteMoved(unrated, h.position, 3))
        // and from the unrated tab
        val next = unrated + 1
        val tab = list(ListOrder.FileOrder, VoteFilter.Unrated)
        val hood2 = tab.around(next)
        TestData.rateVote(next, jurorId, corner.roundId, 2)
        hood2.foreach(h => tab.voteMoved(next, h.position, 2))
        ()
      }),
      "counts" -> (() => {
        gallery.rateDistribution(juror, round)
        User.findRoundJurorsToView(corner.roundId)
        ()
      })
    ).map { case (name, run) => within(name)(run()); name }

    // the monument filter (the round filters proposal v4, PR-2): a gallery of one monument, the
    // large view's line into it, a large view and a vote inside it; a file the scenarios above
    // don't vote on. The seed gives every file its own monument id.
    def monumentOf(pageId: Long) = f"${pageId % 27 + 1}%02d-101-$pageId%05d"
    val inMonument = corner.pageId + 3
    val monument = Seq(
      "gallery monument" -> (() => page(list(ListOrder.FileOrder).withMonument(Some(monumentOf(inMonument))))),
      "large view in monument filter" -> (() => {
        val all = list(ListOrder.FileOrder)
        all.around(inMonument).foreach(h => all.monumentLine(h.file))
        all.withMonument(Some(monumentOf(inMonument))).around(inMonument)
        ()
      }),
      "vote in monument filter" -> (() => {
        val tab = list(ListOrder.FileOrder, VoteFilter.Unrated).withMonument(Some(monumentOf(inMonument)))
        val hood = tab.around(inMonument)
        TestData.rateVote(inMonument, jurorId, corner.roundId, 4)
        hood.foreach(h => tab.voteMoved(inMonument, h.position, 4))
        ()
      })
    ).map { case (name, run) => within(name)(run()); name }

    // the author filter (the round filters proposal v4, PR-4; staff only, a juror's `author=` is
    // dropped): the corner juror's list as staff view it, of the seed's heavy author (3,000 of its
    // 20,000 files), a large view and a vote inside it (as a root juror's own list would vote), and
    // all the jurors' list of the author; images' author index (V104) reads the author's files
    // an unrated file of the author's in the corner round that no scenario above votes on
    val inAuthor: Long = (Images - CornerFiles + 1 until Images).map(_.toLong)
      .find(p => p % 40 < 6 && p % 10 != 0 && p > corner.pageId + 3).getOrElse(corner.pageId + 4)
    val author = Seq(
      "gallery author" -> (() => page(list(ListOrder.FileOrder).withAuthor(Some(PlanSeed.HeavyAuthor)))),
      "gallery author by rate" -> (() => page(list(ListOrder.ByRate).withAuthor(Some(PlanSeed.HeavyAuthor)))),
      "large view in author filter" -> (() => {
        val inList = list(ListOrder.FileOrder).withAuthor(Some(PlanSeed.HeavyAuthor))
        inList.around(inAuthor)
        list(ListOrder.LatestVote).withAuthor(Some(PlanSeed.HeavyAuthor)).around(inAuthor)
        ()
      }),
      "vote in author filter" -> (() => {
        val tab = list(ListOrder.FileOrder, VoteFilter.Unrated).withAuthor(Some(PlanSeed.HeavyAuthor))
        val hood = tab.around(inAuthor)
        TestData.rateVote(inAuthor, jurorId, corner.roundId, 4)
        hood.foreach(h => tab.voteMoved(inAuthor, h.position, 4))
        ()
      }),
      "gallery author all jurors" -> (() => {
        val all = RoundList(round, 0, order = ListOrder.FileOrder).withAuthor(Some(PlanSeed.HeavyAuthor))
        val total = all.count()
        all.files(Pager(1, total, all.pageSize))
        all.regionCounts()
        ()
      })
    ).map { case (name, run) => within(name)(run()); name }

    // the juror's comments report of their own list (the round filters proposal v4 §2.4): its
    // files with a comment in the contest by the latest comment, its total and tabs from the
    // juror's counts with comments, the page's comments and the report's comment total, and a
    // large view in it
    val report = Seq(
      "juror comments report" -> (() => {
        gallery.mayViewRound(juror, round, gallery.viewerRounds(juror, round))
        val l = list(ListOrder.FileOrder).withComments(true).recentComments
        val counts = l.jurorCounts()
        val total = counts.map(_.total(l.filter, l.region)).getOrElse(l.count())
        val files = l.files(Pager(1, total, l.pageSize))
        l.commentsOf(files)
        l.commentCount()
        l.around(files.headOption.fold(corner.pageId)(_.pageId))
        ()
      })
    ).map { case (name, run) => within(name)(run()); name }

    galleries ++ withComments ++ more ++ monument ++ author ++ report
  }

  val RoundStatScenario = "roundstat"

  /** An organizer's round statistics page (RoundController.roundStat and roundStatCounts) on
    * the corner round: the comments link's counts (inline), and the authors and conflicts
    * links' grouped pass and the history count (the counts endpoint, which reads the history
    * only without conflicts: here always).
    */
  def organizer(corner: Corner): Seq[String] = {
    within(RoundStatScenario) {
      CommentJdbc.roundCounts(corner.contestId, corner.roundId)
      RoundStatLinks.counts(corner.round)
      RoundStatLinks.historyCount(corner.roundId)
      ()
    }
    Seq(RoundStatScenario)
  }

  val MoveAsideInRound = "vote moves: aside in a round"
  val MoveBackInRound = "vote moves: back in a round"
  val MoveArchive = "vote moves: archive of deleted files"
  val MoveRestore = "vote moves: restore of deleted files"

  /** The function of the move itself in each scenario (`StatementCapture`'s group): a scenario must leave a plan of
    * its own function's statements, not only of the sync's or the rates' read, which every scenario runs.
    */
  val MoveGroupOf: Map[String, String] = Map(
    MoveAsideInRound -> "ImageJdbc.moveVotesAside", MoveArchive -> "ImageJdbc.moveVotesAside",
    MoveBackInRound -> "ImageJdbc.moveVotesBack", MoveRestore -> "ImageJdbc.moveVotesBack")

  /** The scenarios whose statements read `vote` and `vote_aside` by round and file; [[MoveRestore]] reads them by file,
    * in every round.
    */
  val MoveByRound: Seq[String] = Seq(MoveAsideInRound, MoveBackInRound, MoveArchive)

  private def rolledBack(name: String)(move: DBSession => Any): String = {
    within(name)(DB.localTx { implicit s => move(s); s.connection.rollback() })
    name
  }

  /** The vote moves by round and file on their fixture ([[PlanSeed.moves]]), each caller's shape in a transaction
    * rolled back (the fixture stays as prepared, which is the state each statement is EXPLAINed in): a disqualify's
    * and a requalify's window in a stopped round (`ImageJdbc.moveVotesAsideInRound`, `moveVotesBackInRound`, the round
    * locked first; a source edit's removal runs the first too), and the archive of 1,100 files deleted on Commons
    * (`services.imports.DeletedFiles.markDeleted`).
    */
  def voteMovesByRound(m: PlanSeed.Moves): Seq[String] = {
    import db.scalikejdbc.{ImageJdbc, RoundWrites}
    Seq(
      rolledBack(MoveAsideInRound) { implicit s =>
        RoundWrites.lock(Seq(m.a)); ImageJdbc.moveVotesAsideInRound(m.a, m.aside)
      },
      rolledBack(MoveBackInRound) { implicit s => RoundWrites.lock(Seq(m.a)); ImageJdbc.moveVotesBackInRound(m.a, m.back) },
      rolledBack(MoveArchive)(s => DeletedFiles.markDeleted(m.archive)(s)))
  }

  /** The restore of 1,100 deleted files ([[PlanSeed.movesRestore]]: by file, in every round), rolled back. */
  def voteMoveRestore(m: PlanSeed.Moves): Seq[String] =
    Seq(rolledBack(MoveRestore)(s => DeletedFiles.restore(m.restore)(s)))

  val HandlerLocks = "handler locks: a round's files and votes by their ids"

  /** The locking statements of the jobs that move or remove votes by their ids (`RoundRebalanceHandler`'s move,
    * reassign, aside and trim; `RoundImageCheckHandler`'s monument step and its rates of no vote), on the vote moves'
    * fixture, in the order a step runs them, in a transaction rolled back: 600 files of round `a` (more than one
    * statement's 500), each in four rounds with three jurors; the first juror's votes of them removed.
    */
  def handlerLocks(m: PlanSeed.Moves): Seq[String] = {
    import db.scalikejdbc.{ImageJdbc, RoundImageJdbc, RoundWrites, VoteJdbc}
    import scalikejdbc._
    Seq(rolledBack(HandlerLocks) { implicit s =>
      RoundWrites.lock(Seq(m.a))
      val files = m.archive.take(600)
      ImageJdbc.lockShared(files)
      val votes = VoteJdbc.lockInRound(m.a, files)
      val ids = votes.map(_._1)
      // a move's and a reassign's rows by their ids: the first juror's of these files, and the round's rows aside
      VoteJdbc.lockInRoundByIds(m.a, votes.collect { case (id, page, juror, _) if juror == m.jurors.head => id -> page })
      VoteJdbc.lockInRoundByIds(m.a,
        sql"SELECT id, page_id FROM vote_aside WHERE round_id = ${m.a} ORDER BY id".map(rs =>
          rs.long(1) -> rs.long(2)).list(),
        aside = true)
      VoteJdbc.votedByCriteria(ids)
      // the check's rates of no vote: the fixture's rates of the first archive file's votes (found, left) and of
      // three vote ids that are in neither table (archived)
      VoteJdbc.archiveOrphanRates(
        sql"""SELECT cr.id, cr.vote_id FROM criteria_rate cr LEFT JOIN vote s ON s.id = cr.vote_id
              WHERE (s.round_id = ${m.a} AND s.page_id = ${m.archive.head}) OR cr.vote_id >= ${PlanSeed.AbsentVotes}
              ORDER BY cr.id""".map(rs => rs.long(1) -> rs.long(2)).list(),
        "query plans")
      val gone = votes.filter(_._3 == m.jurors.head)
      VoteJdbc.deleteRates(m.a, gone.map(_._1))
      VoteJdbc.deleteInRound(m.a, gone.map(v => v._1 -> v._2))
      RoundImageJdbc.syncPairs(files.map(m.a -> _))
    })
  }

  val PrefetchFiles = "prefetch: a round's files given to its jurors"

  /** The read of the paced prefetch of thumbnails (`ThumbPrefetchJdbc.jurorFiles`, a keyset scan of a round's files
    * given to some of its jurors) on the vote moves' fixture: a step's 50 files of round `a`, given to two of its three
    * jurors, from the start and from the middle of its files.
    */
  def prefetchFiles(m: PlanSeed.Moves): Seq[String] = {
    import db.scalikejdbc.ThumbPrefetchJdbc
    Seq(rolledBack(PrefetchFiles) { implicit s =>
      val jurors = m.jurors.take(2)
      ThumbPrefetchJdbc.jurorFiles(m.a, jurors, 0L, 50)
      ThumbPrefetchJdbc.jurorFiles(m.a, jurors, m.archive(m.archive.size / 2), 50)
    })
  }

  val DistributionScenario = "distribution"

  /** Last (the plan's §5): a small round of the corner's contest filled by
    * RoundDistributionHandler (a fake Commons with no files), then "Distribute new files". For
    * the statement inventory and R1 only: images and round_image aren't injected, and it writes
    * vote rows after the injection.
    */
  def distribution(corner: Corner): Unit = within(DistributionScenario) {
    val contest = ContestJuryJdbc.findById(corner.contestId).get
    val files = (PlanSeed.Images - 299 to PlanSeed.Images).map(id =>
      Image(id.toLong, s"File:Query plan $id.jpg", None, None, 4000, 3000, None))
    // the link alone (not TestData.addToContestCategory): its lookup and update would join the captured statements
    TestData.addToCategory(contest.categoryId.get, files)
    val others = (1 to 2).map(i =>
      TestData.createAccount(
        User(s"Distribution juror $i", s"distribution-juror-$i@plans.test", None, Set("jury"), contestId = contest.id)))
    val roundService = TestRoundServices.roundService()
    val round = roundService.createNewRound(
      Round(None, PlanSeed.PastRounds + 2, Some("Distributed round"), corner.contestId, distribution = 2, active = true),
      (corner.juror +: others).map(_.getId))
    roundService.distributeNewImages(round.getId)
    ()
  }
}
