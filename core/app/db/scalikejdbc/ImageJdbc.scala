package db.scalikejdbc

import db.ImageRepo
import db.scalikejdbc.rewrite.ImageDbNew
import db.scalikejdbc.rewrite.ImageDbNew.{Limit, SelectionQuery}
import org.scalawiki.dto.Page
import scalikejdbc._
import scalikejdbc.interpolation.SQLSyntax.distinct
import scalikejdbc.orm.CRUDMapper
import scalikejdbc.orm.logging.LoggerProvider
import ua.org.wikimedia.wlx.jury._

import java.time.ZonedDateTime

object ImageJdbc extends CRUDMapper[Image]
    with ImageRepo
    with LoggerProvider {

  override val tableName = "images"

  override val primaryKeyFieldName = "page_id"

  /** The columns an [[Image]] is read from and written to, listed rather than loaded from the table's
    * metadata: a column added for other readers (V118's first-upload facts, read by [[FirstUploadJdbc]])
    * is not selected by every query of files (`i.result.*`).
    */
  override def columnNames: collection.Seq[String] = ImageColumns

  /** [[columnNames]], in the table's order (lazy: read while the object is being built). */
  lazy val ImageColumns: Seq[String] = Seq("page_id", "contest", "title", "url", "page_url", "last_round", "width",
    "height", "monument_id", "description", "size", "author", "mime", "media_type", "deleted_at")

  val i = ImageJdbc.syntax("i")
  val s = VoteJdbc.s
  val s1 = VoteJdbc.syntax("s1")
  val s2 = VoteJdbc.syntax("s2")
  val s3 = VoteJdbc.syntax("s3")
  val c = CriteriaRate.c
  val cl = CategoryLinkJdbc.cl

  def fromPage(page: Page, contest: ContestJury): Option[Image] = {
    try {
      for (imageInfo <- page.images.headOption)
        yield Image(
          page.id.get,
          page.title,
          imageInfo.url,
          imageInfo.pageUrl,
          imageInfo.width.get,
          imageInfo.height.get,
          None,
          size = imageInfo.size.map(_.toInt),
          mime = imageInfo.mime,
          mediaType = imageInfo.mediaType
        )
    } catch {
      case e: Throwable =>
        logger.error(
          s"Error getting image info for contest ${contest.id},  page id: ${page.id}, page title: ${page.title}",
          e
        )
        throw e
    }
  }

  override lazy val defaultAlias = createAlias("i")

  override def extract(rs: WrappedResultSet, c: ResultName[Image]): Image = Image(
    pageId = rs.long(c.pageId),
    title = rs.string(c.title),
    url = rs.stringOpt(c.url),
    pageUrl = None,
    width = rs.int(c.width),
    height = rs.int(c.height),
    monumentId = rs.stringOpt(c.monumentId),
    description = rs.stringOpt(c.description),
    size = rs.intOpt(c.size),
    author = rs.stringOpt(c.author),
    mime = rs.stringOpt(c.mime),
    mediaType = rs.stringOpt(c.mediaType)
  )

  def apply(c: ResultName[Image])(rs: WrappedResultSet): Image = extract(rs, c)

  def batchInsert(images: Seq[Image])(implicit session: DBSession): Unit = {
    val column = ImageJdbc.column
    val batchParams: Seq[Seq[Any]] = images.map(i =>
      Seq(
        i.pageId,
        i.title,
        i.url,
        i.pageUrl,
        i.width,
        i.height,
        i.monumentId,
        i.description,
        i.size,
        i.author,
        i.mime,
        i.mediaType
      )
    )
    withSQL {
      insert
        .into(ImageJdbc)
        .namedValues(
          column.pageId -> sqls.?,
          column.title -> sqls.?,
          column.url -> sqls.?,
          column.pageUrl -> sqls.?,
          column.width -> sqls.?,
          column.height -> sqls.?,
          column.monumentId -> sqls.?,
          column.description -> sqls.?,
          column.size -> sqls.?,
          column.author -> sqls.?,
          column.mime -> sqls.?,
          column.mediaType -> sqls.?
        )
    }.batch(batchParams: _*).apply()
  }

  /** Inserts the images, skipping those already stored (e.g. by another contest's import
    * of a shared file), so an import page repeated after a crash or a retry is a no-op.
    */
  def insertIgnore(images: Seq[Image])(implicit session: DBSession): Unit =
    if (images.nonEmpty) {
      val params = images.map(i =>
        Seq(i.pageId, i.title, i.url, i.pageUrl, i.width, i.height, i.monumentId, i.description, i.size,
          i.author, i.mime, i.mediaType))
      sql"""INSERT IGNORE INTO images (page_id, title, url, page_url, width, height, monument_id, description,
                                       size, author, mime, media_type)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""".batch(params: _*).apply()
    }

  /** The stored images with these titles, but those deleted on Commons (V63): a new upload
    * under the same name is another file, with another page id. Compared case-sensitively,
    * as [[findByFilename]] does (the general_ci index finds the candidates, BINARY picks).
    */
  def findByTitles(titles: Seq[String])(implicit session: DBSession): Seq[Image] =
    titles.distinct.grouped(1000).toSeq.flatMap { chunk =>
      sql"""SELECT ${i.result.*} FROM images i
            WHERE i.title IN ($chunk) AND BINARY i.title IN ($chunk) AND i.deleted_at IS NULL"""
        .map(rs => ImageJdbc(i)(rs)).list()
    }

  /** The stored images among `pageIds`, deleted on Commons or not, by page id. */
  def findByPageIds(pageIds: Seq[Long])(implicit session: DBSession): Map[Long, Image] =
    if (pageIds.isEmpty) Map.empty
    else
      sql"""SELECT ${i.result.*} FROM images i WHERE i.page_id IN (${pageIds.distinct})"""
        .map(rs => ImageJdbc(i)(rs)).list().map(image => image.pageId -> image).toMap

  /** The stored images among `pageIds`, each with whether it is in the category. */
  def findWithCategoryLink(pageIds: Seq[Long], categoryId: Long)(implicit session: DBSession): Seq[(Image, Boolean)] =
    if (pageIds.isEmpty) Nil
    else
      sql"""SELECT ${i.result.*}, cm.page_id IS NOT NULL AS linked FROM images i
            LEFT JOIN category_members cm ON cm.page_id = i.page_id AND cm.category_id = $categoryId
            WHERE i.page_id IN ($pageIds)"""
        .map(rs => (ImageJdbc(i)(rs), rs.boolean("linked")))
        .list()

  /** The stored images' monument ids, by page id (NULL ones as None). */
  def monumentIds(pageIds: Seq[Long])(implicit session: DBSession): Map[Long, Option[String]] =
    if (pageIds.isEmpty) Map.empty
    else
      sql"SELECT page_id, monument_id FROM images WHERE page_id IN ($pageIds)"
        .map(rs => rs.long(1) -> rs.stringOpt(2))
        .list()
        .toMap

  /** Updates the image, and its vote rows' copy of its monument id. */
  def update(image: Image): Unit = {
    WriteTx.write { implicit session => RoundWrites.lockForFiles(Seq(image.pageId)); updateIn(image) }
    RegionCountCache.invalidateMonumentIds()
  }

  /** [[update]] in the caller's transaction: the caller invalidates
    * [[RegionCountCache.invalidateMonumentIds]] after it commits. It writes the file's votes
    * in every round (their monument id copies): the caller has locked the file's rounds first
    * ([[RoundWrites.lockForFiles]]; checked).
    */
  def updateIn(image: Image)(implicit session: DBSession): Unit = {
    RoundWrites.requireFiles(Seq(image.pageId))
    updateById(image.pageId).withAttributes(
      fileAttributes(image) ++
        Seq("monumentId" -> image.monumentId, "description" -> image.description, "author" -> image.author): _*
    )
    syncSelectionMonumentId(image.pageId, image.monumentId)
  }

  /** What Commons says of the file itself, not of its page text: what an update writes
    * (with pageUrl, which reading an image back doesn't return), and so what the import
    * ([[services.ImageService.changedImages]]) and a file check
    * ([[services.imports.CommonsFileCheck]]) compare.
    */
  def fileInfo(image: Image): Seq[(String, Any)] =
    Seq(
      "title" -> image.title,
      "url" -> image.url,
      "width" -> image.width,
      "height" -> image.height,
      "size" -> image.size,
      "mime" -> image.mime,
      "mediaType" -> image.mediaType
    )

  private def fileAttributes(image: Image): Seq[(String, Any)] = fileInfo(image) :+ ("pageUrl" -> image.pageUrl)

  /** Sets the image's monument id, and its vote rows' copy of it. */
  def updateMonumentId(pageId: Long, monumentId: String): Unit = {
    WriteTx.write { implicit session => RoundWrites.lockForFiles(Seq(pageId)); updateMonumentIdIn(pageId, monumentId) }
    RegionCountCache.invalidateMonumentIds()
  }

  /** [[updateMonumentId]] in the caller's transaction: the caller invalidates
    * [[RegionCountCache.invalidateMonumentIds]] after it commits.
    */
  def updateMonumentIdIn(pageId: Long, monumentId: String)(implicit session: DBSession): Unit = {
    RoundWrites.requireFiles(Seq(pageId))
    updateById(pageId).withAttributes("monumentId" -> monumentId)
    syncSelectionMonumentId(pageId, Some(monumentId))
  }

  /** vote.monument_id (V48) is a copy of images.monument_id that the galleries
    * sort and filter by regions on; it must follow the image, also in the votes moved
    * aside (V63), which may come back, and in the file's rows in its rounds (round_image,
    * V84, last: the lock order). A page_id lookup on the unique (page_id, jury_id, round_id)
    * index (round_image_page_id_idx); rows already right aren't rewritten.
    */
  private def syncSelectionMonumentId(pageId: Long, monumentId: Option[String])(implicit
      session: DBSession
  ): Unit = {
    Seq(sqls"vote", sqls"vote_aside").foreach { table =>
      sql"""UPDATE $table SET monument_id = $monumentId
            WHERE page_id = $pageId AND NOT (monument_id <=> $monumentId)""".update()
    }
    RoundImageJdbc.syncMonumentId(pageId, monumentId)
  }

  /** The stored file of that name, unless it was deleted on Commons (V63): a new upload
    * under the same name is another file, with another page id. Compared case-sensitively,
    * as [[findRenamed]] does: Commons titles differ by case after the first letter (the
    * general_ci index finds the candidates, BINARY picks the one).
    */
  def findByFilename(filename: String)(implicit session: DBSession): Option[Image] = {
    val title = s"File:$filename"
    findBy(sqls.eq(column.title, title).and(sqls"BINARY title = $title AND deleted_at IS NULL"))
  }

  /** Stores what Commons now says of the file itself (after a rename or a new version):
    * its title, url, size and type. Its monument id, description and author, which come
    * from the page text, stay as they are.
    */
  def updateFileInfo(image: Image)(implicit session: DBSession): Unit =
    updateById(image.pageId).withAttributes(fileAttributes(image): _*)

  /** The file stored under a former title (V63), renamed on Commons since, unless it was
    * deleted there.
    */
  def findRenamed(filename: String)(implicit session: DBSession): Option[Image] =
    sql"""SELECT ${i.result.*} FROM image_renames r JOIN images i ON i.page_id = r.page_id
          WHERE r.title = ${s"File:$filename"} AND i.deleted_at IS NULL"""
      .map(ImageJdbc(i))
      .single()

  /** The file of that name deleted on Commons (V63), the latest marked if several were. */
  def findDeletedByFilename(filename: String)(implicit session: DBSession): Option[Image] = {
    val title = s"File:$filename"
    sql"""SELECT ${i.result.*} FROM images i
          WHERE i.title = $title AND BINARY i.title = $title AND i.deleted_at IS NOT NULL
          ORDER BY i.deleted_at DESC LIMIT 1"""
      .map(ImageJdbc(i))
      .single()
  }

  /** The file a thumbnail of `filename` shows: the stored file of that name
    * ([[findByFilename]]), else the one renamed from it ([[findRenamed]]), else the one of
    * that name deleted on Commons ([[findDeletedByFilename]]), whose thumbnails the finished
    * rounds still show from the cache. Each looked up only if the one before finds none:
    * nearly every thumbnail is of a file stored under its name.
    *
    * @return the file, whether it is stored under that name, and whether it is the one deleted on Commons
    */
  def findForThumbnail(filename: String)(implicit session: DBSession): Option[ThumbnailFile] =
    findByFilename(filename).map(ThumbnailFile(_, direct = true))
      .orElse(findRenamed(filename).map(ThumbnailFile(_, direct = false)))
      .orElse(findDeletedByFilename(filename).map(ThumbnailFile(_, direct = true, deleted = true)))

  /** The file a thumbnail's name finds ([[findForThumbnail]]).
    *
    * @param direct  whether it is stored under that name (not a former one)
    * @param deleted whether it is deleted on Commons: its thumbnails come from the cache's disk alone
    */
  final case class ThumbnailFile(image: Image, direct: Boolean, deleted: Boolean = false)

  /** Remembers a file's former title (V63), for [[findRenamed]]. */
  def recordRename(formerTitle: String, pageId: Long)(implicit session: DBSession): Unit =
    sql"REPLACE INTO image_renames (title, page_id) VALUES ($formerTitle, $pageId)".update()

  /** Marks the files deleted on Commons (V63). The image rows stay: deleting them would
    * cascade to the votes. Their votes are moved with [[archiveVotes]].
    */
  def setDeleted(pageIds: Seq[Long])(implicit session: DBSession): Unit =
    if (pageIds.nonEmpty)
      sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id IN ($pageIds) AND deleted_at IS NULL".update()

  /** Whether the file is marked deleted on Commons (V63). */
  def isDeleted(pageId: Long)(implicit session: DBSession): Boolean =
    sql"SELECT 1 FROM images WHERE page_id = $pageId AND deleted_at IS NOT NULL".map(_.int(1)).single().isDefined

  /** Of `pageIds`, those marked deleted on Commons (V63), a plain read. */
  def deletedAmong(pageIds: Seq[Long])(implicit session: DBSession): Set[Long] =
    if (pageIds.isEmpty) Set.empty
    else sql"SELECT page_id FROM images WHERE page_id IN ($pageIds) AND deleted_at IS NOT NULL".map(_.long(1)).list()
      .toSet

  /** Of `pageIds`, those marked deleted, read as committed and locked in share mode until
    * the transaction ends: a restore ([[clearDeleted]]) waits for it, or it for the restore.
    */
  def lockDeleted(pageIds: Seq[Long])(implicit session: DBSession): Seq[Long] =
    if (pageIds.isEmpty) Nil
    else
      sql"""SELECT page_id FROM images WHERE page_id IN ($pageIds) AND deleted_at IS NOT NULL
            ORDER BY page_id LOCK IN SHARE MODE"""
        .map(_.long(1))
        .list()

  /** Locks the files' rows for update, in page id order, as a distribution's chunk locks
    * them (in share mode, for vote's foreign key): a transaction that updates several
    * files in more than one statement locks them all with this first.
    */
  def lockFiles(pageIds: Seq[Long])(implicit session: DBSession): Unit =
    if (pageIds.nonEmpty)
      sql"SELECT page_id FROM images WHERE page_id IN (${pageIds.distinct}) ORDER BY page_id FOR UPDATE"
        .map(_.long(1))
        .list(): Unit

  /** A file's row as [[lockShared]] read it under its lock: marked deleted on Commons or not. */
  final case class LockedFile(pageId: Long, monumentId: Option[String], author: Option[String], deleted: Boolean)

  /** The files' rows locked in share mode, in page order (the lock order's `images`, before the files' votes), as
    * committed now: of `pageIds`, those that exist, by page id. Joined from the files ([[VoteMoveIndexes.files]])
    * through the table's primary key, named: one lookup for each file, its row locked and no other, 500 files at a
    * time (db practices §7.3, §7.3a). By primary key, as [[lockFiles]] and every writer of a file's row take it: read
    * through `images_page_monument_idx` (its entry, then the row) this deadlocked with a writer that held the row and
    * then changed the monument id (the row, then the entry).
    *
    * As a list of files in the `WHERE` (`SELECT … FROM images WHERE page_id IN (…) … LOCK IN SHARE MODE`) the read
    * was the optimizer's by the table's size and the select list: from 1,000 files it read the whole table where the
    * table was small beside the list (every file's row share-locked: a requalify of any round, an import and the
    * marking of a deleted file waited); with `deleted_at IS NULL` and some hundred files it read through the index of
    * `deleted_at` (the entry of every file not deleted locked: no file could be marked deleted meanwhile); and a
    * short list of page ids alone was read from `images_page_monument_idx` without the rows (the row itself not
    * locked).
    */
  def lockShared(pageIds: Seq[Long])(implicit session: DBSession): Seq[LockedFile] =
    pageIds.distinct.sorted.grouped(MoveChunk).flatMap { chunk =>
      sql"""SELECT i.page_id, i.monument_id, i.author, i.deleted_at IS NOT NULL FROM ${VoteMoveIndexes.files(chunk)}
            STRAIGHT_JOIN images i FORCE INDEX (${VoteMoveIndexes.ImagesByPage.sql}) ON i.page_id = f.page_id
            LOCK IN SHARE MODE"""
        .map(rs => LockedFile(rs.long(1), rs.stringOpt(2), rs.stringOpt(3), rs.boolean(4))).list()
    }.toSeq.sortBy(_.pageId)

  /** Of `pageIds`, those marked deleted or with votes moved aside, but for a disqualified
    * file's ([[disqualifiedJoin]]): those to restore.
    */
  def deletedOrArchived(pageIds: Seq[Long])(implicit session: DBSession): Seq[Long] =
    if (pageIds.isEmpty) Nil
    else
      sql"""SELECT page_id FROM images WHERE page_id IN ($pageIds) AND deleted_at IS NOT NULL
            UNION SELECT DISTINCT d.page_id FROM vote_aside d ${disqualifiedJoin(sqls"d")}
              WHERE d.page_id IN ($pageIds) AND $notDisqualified"""
        .map(_.long(1))
        .list()

  /** The row of the file of a vote aside `alias` in its round, as `dq`, where the file is disqualified there (P1b):
    * those votes stay aside until it is requalified ([[RoundConflicts.requalifyLocked]]); [[notDisqualified]] beside
    * it leaves them out.
    *
    * Read plainly: no disqualify or requalify of the pair commits while the restore runs. A requalify
    * ([[RoundConflicts.requalifyDecided]], its `lockFiles`) and a source edit's removal of files
    * (`RoundMembershipHandler`, in share mode) lock the files' `images` rows first, which the restore holds
    * ([[services.imports.DeletedFiles.restore]]'s `lockFiles`). A disqualify ([[RoundConflicts.disqualifyLocked]])
    * takes no `images` lock, but it waits for the pair's round, which the restore holds where the pair's rows aside
    * were not disqualified when [[lockRoundsOfArchived]] read them, or for the file's vote rows, which its
    * [[moveVotesAside]] locks and the restore holds ([[moveVotesBack]]'s first read, `FOR UPDATE`); and it leaves a
    * pair already disqualified as it is ([[RoundImageJdbc.disqualify]]).
    *
    * Joined through `round_image`'s primary key, named, round and file bound: one lookup for each row aside, at any
    * size of the table (db practices §7.3a; `QueryPlanSpec`'s vote moves). As `NOT EXISTS (SELECT 1 FROM round_image
    * dq …)` the server chose by the table's statistics: from about 2,000 rows that lookup (`unique_subquery`), on a
    * young table a materialized scan of every row of every round, which the restore's `DELETE` share-locked, and the
    * restore deadlocked with the sync of other files and with a round's delete (#575). Not in a locking read: there
    * `FOR UPDATE` would lock the joined rows of `round_image` too, before `criteria_rate` (§7.1); [[moveVotesBack]]'s
    * locking reads take every row aside of their files instead, and leave out the disqualified ones in the code.
    */
  private def disqualifiedJoin(alias: SQLSyntax): SQLSyntax =
    sqls"""LEFT JOIN round_image dq FORCE INDEX (${VoteMoveIndexes.RoundImageByRound.sql})
             ON dq.round_id = $alias.round_id AND dq.page_id = $alias.page_id AND dq.status = ${RoundImageJdbc.Status.Dq}"""

  /** Beside [[disqualifiedJoin]]: the row aside is not a disqualified file's. */
  private val notDisqualified: SQLSyntax = sqls"dq.round_id IS NULL"

  /** Clears the deleted mark of files Commons has again (an undeletion). */
  def clearDeleted(pageIds: Seq[Long])(implicit session: DBSession): Unit =
    if (pageIds.nonEmpty)
      sql"UPDATE images SET deleted_at = NULL WHERE page_id IN ($pageIds) AND deleted_at IS NOT NULL".update()

  /** The open rounds ([[Round.openCond]]) that `pageIds` have votes in, read as committed
    * and locked for update until the transaction ends (a structural write follows:
    * [[RoundWrites]], recorded). A file deleted on Commons leaves
    * these rounds only ([[archiveVotes]]); a round opened meanwhile ([[Round.setActiveGuarded]])
    * then either is open here, or waits for this transaction and sees the files deleted.
    * Call it before marking them deleted.
    */
  def lockOpenRoundsOf(pageIds: Seq[Long])(implicit session: DBSession): Set[Long] =
    if (pageIds.isEmpty) Set.empty
    else {
      // the rounds the files are in (round_image_page_id_idx), not their every vote row
      val roundIds = sql"""SELECT DISTINCT round_id FROM round_image
                           WHERE page_id IN ($pageIds) AND status = ${RoundImageJdbc.Status.In}"""
        .map(_.long(1)).list()
      if (roundIds.isEmpty) Set.empty
      else {
        val ids = roundIds.distinct.sorted
        val open = sql"""SELECT id, ${Round.openCond(sqls"round")} FROM round WHERE id IN ($ids)
              ORDER BY id FOR UPDATE"""
          .map(rs => rs.long(1) -> rs.booleanOpt(2).getOrElse(false))
          .list()
        RoundWrites.recordRounds(open.map(_._1))
        open.collect { case (id, true) => id }.toSet
      }
    }

  /** Locks, for update and in id order (recorded, [[RoundWrites]]), the rounds of the files' votes moved aside, before the
    * files and their votes: [[restoreVotes]] reads them (a vote goes back only to a round that
    * still exists), and a shared lock taken there, after the votes, deadlocked with the paths
    * that lock a round first (leaving out conflicts of interest, a distribution's chunk). Read
    * from the snapshot, as [[lockOpenRoundsOf]] reads the open rounds.
    */
  def lockRoundsOfArchived(pageIds: Seq[Long])(implicit session: DBSession): Unit =
    if (pageIds.nonEmpty) {
      // and the rounds where the files are `deleted` with no votes (P3-1: filled, not distributed;
      // RoundImageJdbc.restoreVoteless brings them back)
      val roundIds =
        sql"""SELECT d.round_id FROM vote_aside d ${disqualifiedJoin(sqls"d")} WHERE d.page_id IN ($pageIds) AND $notDisqualified
                           UNION SELECT ri.round_id FROM round_image ri
                             WHERE ri.page_id IN ($pageIds) AND ri.status = ${RoundImageJdbc.Status.Deleted}"""
          .map(_.long(1))
          .list()
      RoundWrites.lock(roundIds.distinct.sorted)
    }

  /** Moves the vote rows of `pageIds` in the `roundIds` rounds to vote_aside
    * (V63): every gallery, count and result reads vote, so they no longer show the
    * files. A row moved before (a file deleted, restored and deleted again) is replaced by
    * the current one.
    *
    * @return the rounds that lost rows (their cached image counts are stale)
    */
  def archiveVotes(pageIds: Seq[Long], roundIds: Set[Long])(implicit session: DBSession): Seq[Long] =
    if (pageIds.isEmpty || roundIds.isEmpty) Nil
    else {
      val rounds = roundIds.toSeq.sorted
      // some hundred files at a time (inChunks): their votes of each round aside, then the files `in` those rounds
      // with no votes (P3-1: filled, not distributed yet)
      inChunks(pageIds)(pages =>
        rounds.flatMap(roundId => moveVotesAside(roundId, pages)) ++ RoundImageJdbc.markVotelessDeleted(pages, roundIds))
    }

  /** [[archiveVotes]] of the files in the round that were deleted on Commons: when the round
    * opens ([[Round.setActiveGuarded]]), or those a distribution added to it as they were
    * being marked deleted.
    *
    * From the files marked deleted (V64's index), few, to their votes in the round: not
    * from the round's votes, up to some 760k rows, nearly always to none.
    *
    * The candidates are read plainly, then those still marked deleted are read again with a
    * share lock on their image rows ([[lockDeleted]], after the round's lock: h5): a restore
    * committing in between ([[services.imports.DeletedFiles.restore]], which locks the files
    * for update) is waited for and seen, instead of its file's votes being moved aside again.
    *
    * @return the files moved
    */
  def archiveDeletedVotesInRound(roundId: Long)(implicit session: DBSession): Seq[Long] = {
    val candidates = sql"""SELECT DISTINCT STRAIGHT_JOIN s.page_id FROM images i JOIN vote s ON s.page_id = i.page_id
                        WHERE i.deleted_at IS NOT NULL AND s.round_id = $roundId"""
      .map(_.long(1))
      .list()
    val pageIds = lockDeleted(candidates)
    inChunks(pageIds)(pages => moveVotesAside(roundId, pages))
    // the round's files `in` it with no votes (P3-1: filled, not distributed yet) whose image is
    // deleted: from the files marked deleted as above, to the round's row of each
    val voteless = lockDeleted(
      sql"""SELECT STRAIGHT_JOIN i.page_id FROM images i
            JOIN round_image ri ON ri.round_id = $roundId AND ri.page_id = i.page_id
            WHERE i.deleted_at IS NOT NULL AND ri.status = ${RoundImageJdbc.Status.In}
              AND NOT EXISTS (SELECT 1 FROM vote v WHERE v.round_id = ri.round_id AND v.page_id = ri.page_id)"""
        .map(_.long(1)).list())
    val marked = if (voteless.nonEmpty) RoundImageJdbc.markVotelessDeleted(voteless, Set(roundId)) else Nil
    if (marked.nonEmpty) (pageIds ++ voteless).distinct.sorted else pageIds
  }

  /** Moves aside the votes of the round's files `pageIds` (to disqualify them, P1b:
    * [[RoundConflicts.disqualifyLocked]]): their ids kept, so their rates and criteria rates come
    * back exactly with [[moveVotesBackInRound]]. The caller has locked the round
    * ([[RoundWrites]]; checked) and marks the rows `dq` after this
    * ([[RoundImageJdbc.disqualify]]).
    *
    * @return the round, if it lost rows
    */
  def moveVotesAsideInRound(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Seq[Long] =
    if (pageIds.isEmpty) Nil
    else {
      RoundWrites.requireRounds(Seq(roundId))
      inChunks(pageIds)(pages => moveVotesAside(roundId, pages))
    }

  /** `vote` as `s`, one vote by its unique key, all three columns bound by the join's condition. */
  private val OneVote = sqls"vote s FORCE INDEX (${VoteMoveIndexes.VoteByFile.sql})"

  /** A vote's criteria rates, by the vote's id: from the votes to their rates ([[VoteJdbc.deleteVotes]]). */
  private val RatesOf = sqls"criteria_rate cr FORCE INDEX (${VoteMoveIndexes.RatesByVote.sql})"

  /** Files per run of a vote move's statements, and vote ids per statement where a move names the rows to write by
    * their ids (a filter beside the move's join, never the access): well under the server's
    * `in_predicate_conversion_threshold` (1,000 values, from where an `IN` list becomes a subquery), and a bound on
    * what one statement reads and locks. Each chunk of files runs the same statements, in the caller's transaction.
    */
  private val MoveChunk = 500

  /** `move` for each [[MoveChunk]] of the files, in page order: the rounds each returns, once. */
  private def inChunks(pageIds: Seq[Long])(move: Seq[Long] => Seq[Long]): Seq[Long] =
    pageIds.distinct.sorted.grouped(MoveChunk).flatMap(move).toSeq.distinct

  /** Moves the votes of the files `pages` in the round to vote_aside.
    * They keep their ids, so their criteria rates follow them; those of an older row of the
    * same vote that the move replaces are deleted with it.
    *
    * Lock order, as every vote delete or move: vote, then vote_aside, then
    * criteria_rate ([[VoteJdbc.deleteVotes]], [[moveVotesBack]]), then the files' rows in
    * their rounds, `deleted` now ([[RoundImageJdbc.sync]]).
    *
    * Each statement joins from the files ([[VoteMoveIndexes.files]]) to `vote` or `vote_aside` through the index that
    * starts with the round, named, the round bound: one lookup by round and file for each file, so only the round's
    * rows of these files are read and locked, at any size of the tables. The optimizer's own choice, between that
    * index and the one that starts with the file and for a list of files also under a named index, changed with the
    * tables' sizes, the statistics and a statement's select list, and through the file's index a move reads, and
    * locks, the same files' rows of every other round (the reviews of 2026-12-06 and 12-07; `QueryPlanSpec` and
    * `VoteMovesLockSpec` hold it). `vote` again, for the same vote as a row aside, by its unique key with all its
    * columns bound.
    *
    * @return the round, if it had rows of the files
    */
  private def moveVotesAside(roundId: Long, pages: Seq[Long])(implicit session: DBSession): Seq[Long] = {
    val files = VoteMoveIndexes.files(pages)
    val votes = sqls"""$files STRAIGHT_JOIN vote s FORCE INDEX (${VoteMoveIndexes.VoteByRound.sql})
                         ON s.round_id = $roundId AND s.page_id = f.page_id"""
    // The latest rows, not the snapshot's, locked as the DELETE locks them: a shared lock
    // first would deadlock, on its upgrade, with a juror voting on one of them. Every row, not DISTINCT pairs: for
    // those the server may read one index entry of each pair only, and lock only it
    val pairs = sql"SELECT s.round_id, s.page_id FROM $votes FOR UPDATE"
      .map(rs => rs.long(1) -> rs.long(2))
      .list().distinct
    val roundIds = pairs.map(_._1).distinct
    RoundWrites.requireRounds(roundIds)
    // the rows aside that REPLACE drops: the same vote (page, juror, round) under another id,
    // moved aside before the file was distributed to the juror again; locked, then their
    // rates deleted. A join in this order, not a subquery on vote: a subquery's access is the optimizer's choice
    val replaced = sqls"""$files STRAIGHT_JOIN vote_aside v FORCE INDEX (${VoteMoveIndexes.AsideByRound.sql})
                            ON v.round_id = $roundId AND v.page_id = f.page_id
                          STRAIGHT_JOIN $OneVote
                            ON s.page_id = v.page_id AND s.jury_id = v.jury_id AND s.round_id = v.round_id AND s.id <> v.id"""
    sql"SELECT COUNT(*) FROM $replaced FOR UPDATE".map(_.int(1)).single()
    sql"DELETE cr FROM $replaced STRAIGHT_JOIN $RatesOf ON cr.vote_id = v.id".update()
    sql"REPLACE INTO vote_aside SELECT s.* FROM $votes".update()
    sql"DELETE s FROM $votes".update()
    RoundImageJdbc.syncPairs(pairs)
    roundIds
  }

  /** Moves back the vote rows of `pageIds` that [[archiveVotes]] moved aside, but a
    * disqualified file's ([[disqualifiedJoin]], P1b: they stay aside until it is requalified)
    * ([[moveVotesBack]]). By file, in every round: the files' rows of `vote` are locked in each of their rounds, as the
    * rows aside may be of any.
    *
    * @return the rounds that gained rows (their cached image counts are stale)
    */
  def restoreVotes(pageIds: Seq[Long])(implicit session: DBSession): Seq[Long] =
    if (pageIds.isEmpty) Nil
    else
      // some hundred files at a time (inChunks): their votes back, then a `deleted` row with no votes anywhere is `in`
      // again (P3-1)
      inChunks(pageIds)(pages =>
        moveVotesBack(pages, round = None, requalify = None) ++ RoundImageJdbc.restoreVoteless(pages))

  /** Moves back the votes aside of the round's disqualified files `pageIds`, to requalify
    * them ([[RoundConflicts.requalifyLocked]]), with their exact rates and criteria rates (their
    * ids kept). The caller has locked the round, and lifts their rows' `dq` after this
    * ([[RoundImageJdbc.requalifyRows]], which records it).
    *
    * @return the round, if it gained rows
    */
  def moveVotesBackInRound(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Seq[Long] =
    if (pageIds.isEmpty) Nil
    else {
      RoundWrites.requireRounds(Seq(roundId))
      inChunks(pageIds)(pages => moveVotesBack(pages, Some(roundId), requalify = Some(roundId -> pageIds.toSet)))
    }

  /** Moves the rows aside of the files `pages` back to vote: those of the round `round`, or (None: the restore of
    * deleted files) those of every round but a disqualified file's ([[disqualifiedJoin]]); but those of
    * rounds deleted meanwhile, which are dropped. Where the file was distributed again to the
    * same juror in the round meanwhile, the juror's vote wins: the moved row replaces an
    * unrated new one, and gives way to a rated one (the juror voted again). None of these rows
    * stays aside. Criteria rates follow their votes: the moved rows keep their
    * ids and so their rates; the rates of the rows replaced or dropped are deleted (those of a row aside whose id is
    * in `vote` after the move are kept: they are that vote's).
    *
    * Lock order: the rounds ([[lockRoundsOfArchived]], by the caller; read again plainly here, each held for update)
    * and the files before, then the files' vote rows (in the round, or in every round: for update), then vote_aside
    * (the files' rows), then the same votes in `vote` of those rows (by the unique key, all its columns bound: rows
    * locked already), then criteria_rate, as [[moveVotesAside]], [[VoteJdbc.deleteVotes]] and [[RoundConflicts]]:
    * locking vote_aside first deadlocked with them. Last, the files' rows in those rounds:
    * `in` again ([[RoundImageJdbc.sync]]; a `dq` row stays `dq`), but those `requalify` names.
    *
    * Each statement joins from the files ([[VoteMoveIndexes.files]]) to `vote` or `vote_aside` through a named index,
    * one lookup for each file: by round and file through the index that starts with the round for a move in a round
    * (no other round's row is read or locked), by file through the unique key for the restore (the files' rows of
    * every round, as its rows aside may be of any). No write reads `vote` in a subquery (the two `NOT EXISTS (… FROM
    * vote …)` of the insert and of the rates' delete took shared locks on other rounds' rows where the optimizer read
    * the table for them): which rows go back, and which rows' rates go, are read plainly first, after the locks above
    * are held, and the writes name them by id beside the join. Nor `round_image` (the restore's check of a
    * disqualified file's rows aside, [[disqualifiedJoin]]): the locking reads take every row aside of the files, the
    * disqualified pairs among them are read plainly once those are locked and left out here, and the other statements
    * join it through its primary key, one lookup for each row aside. Of those, the last `DELETE` of the rows aside
    * share-locks the one row of `round_image` it looks up for each (a multi-table `DELETE` reads its other tables with
    * shared locks, also at READ COMMITTED): after `criteria_rate`, in the lock order above. The rows aside of a file
    * disqualified in their round stay locked for update until the commit, by the locking reads above.
    *
    * @param round     the round of a move in a round; None for the restore, by file in every round
    * @param requalify the round and files being requalified, if any: their rows are left to the
    *                  caller, which lifts their `dq` next and records it
    *                  ([[RoundImageJdbc.requalifyRows]])
    * @return the rounds that gained rows
    */
  private def moveVotesBack(pages: Seq[Long], round: Option[Long], requalify: Option[(Long, Set[Long])])(implicit
      session: DBSession): Seq[Long] = {
    val sameVote = sqls"s.page_id = d.page_id AND s.jury_id = d.jury_id AND s.round_id = d.round_id"
    val files = VoteMoveIndexes.files(pages)
    // the files' rows of each table: in the round, by its index; or in every round, by the unique key. `kept`: the rows
    // aside that may go back, `where` beside it (the restore leaves out a disqualified file's, P1b)
    val (inVote, aside, kept, where) = round match {
      case Some(roundId) =>
        val aside = sqls"""$files STRAIGHT_JOIN vote_aside d FORCE INDEX (${VoteMoveIndexes.AsideByRound.sql})
                             ON d.round_id = $roundId AND d.page_id = f.page_id"""
        (
          sqls"""$files STRAIGHT_JOIN vote s FORCE INDEX (${VoteMoveIndexes.VoteByRound.sql})
                  ON s.round_id = $roundId AND s.page_id = f.page_id""",
          aside,
          aside,
          sqls"TRUE")
      case None =>
        val aside =
          sqls"$files STRAIGHT_JOIN vote_aside d FORCE INDEX (${VoteMoveIndexes.AsideByFile.sql}) ON d.page_id = f.page_id"
        (sqls"$files STRAIGHT_JOIN vote s FORCE INDEX (${VoteMoveIndexes.VoteByFile.sql}) ON s.page_id = f.page_id",
          aside,
          sqls"$aside ${disqualifiedJoin(sqls"d")}",
          notDisqualified)
    }
    sql"SELECT COUNT(*) FROM $inVote FOR UPDATE".map(_.int(1)).single()
    // every row aside of the files locked (not DISTINCT pairs, as in moveVotesAside), a disqualified file's too: joined
    // to round_image for the check, the locking read would lock its rows for update (`disqualifiedJoin`)
    val asidePairs = sql"SELECT d.round_id, d.page_id FROM $aside FOR UPDATE"
      .map(rs => rs.long(1) -> rs.long(2))
      .list().distinct
    // those of a file disqualified in their round, which stay aside (the restore; a move in a round moves its own
    // round's rows aside back): read plainly, now that the rows aside are locked, one lookup of round_image for each
    val dq: Set[(Long, Long)] =
      if (round.isDefined) Set.empty
      else sql"""SELECT d.round_id, d.page_id FROM $aside
                 STRAIGHT_JOIN round_image dq FORCE INDEX (${VoteMoveIndexes.RoundImageByRound.sql})
                   ON dq.round_id = d.round_id AND dq.page_id = d.page_id
                 WHERE dq.status = ${RoundImageJdbc.Status.Dq}""".map(rs => rs.long(1) -> rs.long(2)).list().toSet
    val moved = asidePairs.filterNot(dq)
    val roundIds = moved.map(_._1).distinct
    // the caller locked the rounds it read the votes aside in (lockRoundsOfArchived, unlocked
    // read); a round whose aside rows appeared since is locked now (W2's finding 3)
    RoundWrites.lockMissing(roundIds)
    RoundWrites.requireRounds(roundIds)
    // the new unrated rows a rated moved one replaces, with their criteria rates: rated is a
    // rate other than 0, or in a criteria round a criterion rated (a partly rated vote's rate
    // is 0, U5, but it holds the juror's work). Each row aside drives, its vote by the unique key; a disqualified
    // file's are left out here, not in the locking read (as above)
    val pairs = sql"""SELECT s.id, s.rate, d.id, d.rate, d.round_id, d.page_id FROM $aside STRAIGHT_JOIN $OneVote
                      ON $sameVote FOR UPDATE"""
      .map(rs => (rs.long(5) -> rs.long(6), (rs.long(1), rs.int(2), rs.long(3), rs.int(4)))).list()
      .collect { case (pair, row) if !dq(pair) => row }
    val byCriteria = VoteJdbc.votedByCriteria(pairs.flatMap { case (s, _, d, _) => Seq(s, d) })
    val replacedNew = pairs.collect {
      case (s, sRate, d, dRate) if sRate == 0 && !byCriteria(s) && (dRate != 0 || byCriteria(d)) => s
    }
    replacedNew.grouped(MoveChunk).foreach { chunk =>
      sql"DELETE cr FROM $inVote STRAIGHT_JOIN $RatesOf ON cr.vote_id = s.id WHERE s.id IN ($chunk)".update()
      sql"DELETE s FROM $inVote WHERE s.id IN ($chunk)".update()
    }
    // moved back: the rows aside of a round that still exists whose vote is not in `vote` now. Read plainly (no lock,
    // whatever its plan): the rounds, the files' votes and the rows aside are locked above
    val back = sql"""SELECT d.id FROM $kept STRAIGHT_JOIN round r ON r.id = d.round_id LEFT JOIN $OneVote ON $sameVote
                     WHERE $where AND s.id IS NULL""".map(_.long(1)).list()
    // by the ids read above (`kept` and `where` there)
    back.grouped(MoveChunk).foreach { chunk =>
      sql"INSERT INTO vote SELECT d.* FROM $aside WHERE d.id IN ($chunk)".update()
    }
    // the rows not moved back, with their criteria rates: those whose id is not in `vote` now, read plainly as above
    val dropped = sql"SELECT d.id FROM $kept LEFT JOIN vote s ON s.id = d.id WHERE $where AND s.id IS NULL"
      .map(_.long(1)).list()
    dropped.grouped(MoveChunk).foreach { chunk =>
      sql"DELETE cr FROM $aside STRAIGHT_JOIN $RatesOf ON cr.vote_id = d.id WHERE d.id IN ($chunk)".update()
    }
    sql"DELETE d FROM $kept WHERE $where".update()
    requalify match {
      // the requalified rows are the caller's to lift and record (RoundImageJdbc.requalifyRows)
      case Some((roundId, pages)) => RoundImageJdbc.syncPairs(moved.filterNot { case (r, p) =>
          r == roundId && pages(p)
        })
      case None => RoundImageJdbc.syncPairs(moved)
    }
    roundIds
  }

  def findByContestId(contestId: Long)(implicit session: DBSession): List[Image] =
    ContestJuryJdbc.findById(contestId).map(findByContest).getOrElse(Nil)

  def findByContest(contest: ContestJury)(implicit session: DBSession): List[Image] = {
    contest.categoryId.map(findByCategory).getOrElse(Nil)
  }

  def countByContest(contest: ContestJury)(implicit session: DBSession): Long =
    contest.categoryId.map(ImageJdbc.countByCategory).getOrElse(0L)

  /** The category's images, but those deleted on Commons (V63). */
  def findByCategory(categoryId: Long)(implicit session: DBSession): List[Image] =
    withSQL {
      select
        .from[Image](ImageJdbc as i)
        .innerJoin(CategoryLinkJdbc as cl)
        .on(i.pageId, cl.pageId)
        .where
        .eq(cl.categoryId, categoryId)
        .and
        .isNull(i.column("deleted_at"))
    }.map(ImageJdbc(i)).list()

  /** [[findByCategory]]'s images after the page id `after`, in page id order, at most `limit`: a keyset page, by the
    * index of `category_members` (category_id, page_id). Fewer than `limit`: the last.
    */
  def findByCategoryAfter(categoryId: Long, after: Long, limit: Int)(implicit session: DBSession): List[Image] =
    withSQL {
      select
        .from[Image](ImageJdbc as i)
        .innerJoin(CategoryLinkJdbc as cl)
        .on(i.pageId, cl.pageId)
        .where
        .eq(cl.categoryId, categoryId)
        .and
        .gt(cl.pageId, after)
        .and
        .isNull(i.column("deleted_at"))
        .orderBy(cl.pageId)
        .limit(limit)
    }.map(ImageJdbc(i)).list()

  /** The number of [[findByCategory]]'s images: those deleted on Commons are left out. */
  def countByCategory(categoryId: Long)(implicit session: DBSession): Long = {
    import sqls.{distinct, count => _count}

    withSQL {
      select(_count(distinct(i.pageId)))
        .from(ImageJdbc as i)
        .innerJoin(CategoryLinkJdbc as cl)
        .on(i.pageId, cl.pageId)
        .where
        .eq(cl.categoryId, categoryId)
        .and
        .isNull(i.column("deleted_at"))
    }.map(_.int(1)).single().get
  }

  /** A stored file, with when it was marked deleted on Commons (V63), if it was. */
  final case class StoredFile(image: Image, deletedAt: Option[ZonedDateTime])

  /** The files a contest files page lists ([[controllers.GalleryController.contestFiles]]),
    * each in its order: a category's files, all in page id order or only those deleted on
    * Commons, the latest deleted first; or a round's files deleted on Commons, likewise.
    * Each also in one region ([[ImageDbNew.regionOf]] of the file's monument id); a
    * category's also of one country ([[CountryFilter]]).
    */
  sealed trait FileList

  /** The files of a country, by page id (services.imports.ContestCountries.fileCountries); or
    * of any other set of the category's files a contest files page narrows its list to: the
    * conflicts of interest, an author's ([[categoryAuthorFiles]]), a monument's
    * ([[categoryMonumentFiles]]), or the files in all of them.
    */
  final case class CountryFilter(pageIds: Seq[Long])

  object FileList {

    /** [[categoryFiles]] */
    final case class Category(categoryId: Long, deletedOnly: Boolean, country: Option[CountryFilter] = None)
        extends FileList

    /** [[roundDeletedFiles]] */
    final case class RoundDeleted(roundId: Long) extends FileList

    /** A round's files of one status (`round_image`, V84: `in`, `deleted`, `dq`), by page id:
      * its review page (P3, [[controllers.RoundReviewController]]), votes or none; of one
      * country (an international contest's, services.places.PlaceScheme) or all.
      */
    final case class RoundImages(roundId: Long, status: String, country: Option[CountryFilter] = None) extends FileList
  }

  /** The list's files from `offset` on, in the region or all of them. */
  def listFiles(list: FileList, region: Option[String], limit: Int, offset: Int)(implicit
      session: DBSession
  ): Seq[StoredFile] =
    list match {
      case FileList.Category(categoryId, deletedOnly, country) =>
        categoryFiles(categoryId, deletedOnly, limit, offset, region, country)
      case FileList.RoundDeleted(roundId)                 => roundDeletedFiles(roundId, limit, offset, region)
      case FileList.RoundImages(roundId, status, country) =>
        roundImageFiles(roundId, status, limit, offset, region, country)
    }

  /** The number of the list's files in each region, those without one left out: for all a
    * category's files, from the category's index and the images' (page_id, monument_id)
    * index (V66) alone; for the others, from the few files marked deleted (V64's index).
    */
  def regionCounts(list: FileList)(implicit session: DBSession): Map[String, Int] = {
    val query = list match {
      case FileList.Category(categoryId, false, country) =>
        sql"""SELECT ${regionOf(sqls"r")} AS region, COUNT(*) FROM ${categoryMembers(categoryId, Some(sqls"r"), country)}
              GROUP BY region"""
      case FileList.RoundImages(roundId, status, country) =>
        sql"""SELECT ${regionOf(sqls"i")} AS region, COUNT(*) ${roundImages(roundId, status, country)} GROUP BY region"""
      case _ =>
        sql"SELECT ${regionOf(sqls"i")} AS region, COUNT(*) ${deletedFiles(list)} GROUP BY region"
    }
    query.map(rs => rs.stringOpt(1) -> rs.int(2)).list().collect { case (Some(region), n) => region -> n }.toMap
  }

  /** The number of the category's files in each region, and of those without one: from the
    * category's index and the images' (page_id, monument_id) index (V66) alone, as
    * [[regionCounts]] reads them. Every member has an image (FK_category_member_page_id, V65),
    * so their total is the category's number of files. Cached by [[RegionCountCache]].
    */
  def categoryRegionCounts(categoryId: Long)(implicit session: DBSession): RegionCountCache.Counts = {
    val rows = sql"""SELECT ${regionOf(sqls"r")} AS region, COUNT(*) FROM ${categoryMembers(categoryId, Some(sqls"r"))}
                     GROUP BY region ORDER BY NULL"""
      .map(rs => rs.stringOpt(1) -> rs.int(2)).list()
    RegionCountCache.Counts(rows.collect { case (Some(region), n) => region -> n }.toMap,
      rows.collect { case (None, n) => n }.sum)
  }

  /** The links of the category's files to the categories whose titles start with one of
    * `prefixes` (a contest's country categories, services.imports.ContestCountries):
    * `(page id, category id, title)`. From the category's members, each looking up its
    * categories by the members' page_id index (FK_category_member_page_id): for a contest's
    * few hundred files, not the countries' many.
    */
  def categoryCountryLinks(categoryId: Long, prefixes: Seq[String])(implicit
      session: DBSession
  ): Seq[(Long, Long, String)] =
    if (prefixes.isEmpty) Nil
    else {
      val titled = sqls.joinWithOr(prefixes.map(p => sqls"LEFT(c.title, ${p.length}) = $p"): _*)
      sql"""SELECT cc.page_id, c.id, c.title FROM category_members m
              STRAIGHT_JOIN category_members cc ON cc.page_id = m.page_id AND cc.category_id <> m.category_id
              STRAIGHT_JOIN category c ON c.id = cc.category_id
            WHERE m.category_id = $categoryId AND ($titled)"""
        .map(rs => (rs.long(1), rs.long(2), rs.string(3)))
        .list()
    }

  /** The category's files by the author, by page id: those whose stored author is `author`
    * byte for byte (`BINARY`), not in the column's `utf8mb4_general_ci` collation, where
    * "Ivan" would also match "ivan" and "Iván"; the same match as a round list's author filter
    * (ImageDbNew.SelectionQuery.byAuthor). The author's files by images' author index (V104,
    * the plain equality it reads; at most 7,654 files of one author on production's copy,
    * 2026-11-14), each checked for the category by category_members' key, as
    * [[categoryMonumentFiles]]; before V104 it read the category's members (32,531 in WLM UA
    * 2026, about 0.07 s).
    */
  def categoryAuthorFiles(categoryId: Long, author: String)(implicit
      session: DBSession
  ): Seq[Long] =
    sql"""SELECT i.page_id FROM images i
            STRAIGHT_JOIN category_members m ON m.category_id = $categoryId AND m.page_id = i.page_id
          WHERE i.author = $author AND BINARY i.author = $author ORDER BY i.page_id"""
      .map(_.long(1))
      .list()

  /** The category's files of the monument, by page id: those whose monument id is `monumentId`
    * exactly (`BINARY`, after the images' monument_id index finds them: `images.monument_id`
    * is `utf8mb4_general_ci`). At most 220 files of a monument in WLM UA 2026 (production's
    * copy, 2026-11-13).
    */
  def categoryMonumentFiles(categoryId: Long, monumentId: String)(implicit
      session: DBSession
  ): Seq[Long] =
    sql"""SELECT i.page_id FROM images i
            STRAIGHT_JOIN category_members m ON m.category_id = $categoryId AND m.page_id = i.page_id
          WHERE i.monument_id = $monumentId AND BINARY i.monument_id = $monumentId ORDER BY i.page_id"""
      .map(_.long(1))
      .list()

  /** The number of the round's files of the monument (its monument id exactly, as
    * [[categoryMonumentFiles]]): with `juryId`, those assigned to that juror (their own rows in
    * vote), else those any juror has (distinct files). Only the files counted in the round:
    * those moved aside (vote_aside) are not. Assignments only, never what anyone voted.
    *
    * From the monument's few files (the images' monument_id index), each looked up in vote: a
    * juror's by the unique (page_id, jury_id, round_id) key, forced, since MariaDB 10.6 picks
    * the juror gallery index (jury_id, round_id, ...) and reads the juror's whole round per file
    * (production's copy, 2026-11-13: 30 ms against 2 ms for a monument of 220 files and a juror
    * of 1,545 files); any juror's by vote_round_page_rate_idx (round_id, page_id, ...).
    */
  def roundMonumentFileCount(roundId: Long, monumentId: String, juryId: Option[Long] = None)(implicit
      session: DBSession
  ): Int = {
    val votes = juryId.fold(sqls"vote v ON v.page_id = i.page_id AND v.round_id = $roundId")(id =>
      // the name from the list the application checks at its start and in its readiness (VoteMoveIndexes)
      sqls"""vote v FORCE INDEX (${VoteMoveIndexes.VoteByFile.sql})
               ON v.page_id = i.page_id AND v.jury_id = $id AND v.round_id = $roundId""")
    sql"""SELECT COUNT(DISTINCT i.page_id) FROM images i STRAIGHT_JOIN $votes
          WHERE i.monument_id = $monumentId AND BINARY i.monument_id = $monumentId"""
      .map(_.int(1))
      .single()
      .getOrElse(0)
  }

  /** The number of the category's files deleted on Commons, of the country or all of them,
    * from the files marked deleted (V64's index).
    */
  def categoryDeletedCount(categoryId: Long, country: Option[CountryFilter] = None)(implicit
      session: DBSession
  ): Int =
    sql"""SELECT COUNT(*) ${deletedFiles(FileList.Category(categoryId, deletedOnly = true, country))}"""
      .map(_.int(1)).single().getOrElse(0)

  /** The number of the list's files, in the region or all of them, before the file `pageId`
    * in the list's order: its position, if it is in the list, as [[listFiles]] pages them.
    */
  def fileRank(list: FileList, region: Option[String], pageId: Long)(implicit session: DBSession): Int = {
    val query = list match {
      case FileList.Category(categoryId, false, country) =>
        val r = region.map(_ => sqls"r")
        sql"""SELECT COUNT(*) FROM ${categoryMembers(categoryId, r, country)} ${inRegion(r, region)}
              AND m.page_id < $pageId"""
      case FileList.RoundImages(roundId, status, country) =>
        sql"""SELECT COUNT(*) ${roundImages(roundId, status, country)} ${inRegion(Some(sqls"i"), region)} AND ri.page_id < $pageId"""
      case _ =>
        val deletedAt = sqls"(SELECT f.deleted_at FROM images f WHERE f.page_id = $pageId)"
        sql"""SELECT COUNT(*) ${deletedFiles(list)} ${inRegion(Some(sqls"i"), region)}
              AND (i.deleted_at > $deletedAt OR i.deleted_at = $deletedAt AND i.page_id < $pageId)"""
    }
    query.map(_.int(1)).single().getOrElse(0)
  }

  /** The category's files, those deleted on Commons too ([[findByCategory]] leaves them
    * out), or only those: in page id order, or the latest deleted first. In the region
    * (its id, [[ImageDbNew.regionOf]]) and of the country (its category), or all of them.
    *
    * All of them are paged over the category's index alone (in a region, with the images'
    * (page_id, monument_id) index, V66), then joined to their images (every member has one:
    * FK_category_member_page_id, which production has since V65): a deep page doesn't read
    * the images it skips. The deleted ones are found from the few files marked deleted
    * (V64's index).
    */
  def categoryFiles(
      categoryId: Long,
      deletedOnly: Boolean,
      limit: Int,
      offset: Int,
      region: Option[String] = None,
      country: Option[CountryFilter] = None
  )(implicit session: DBSession): Seq[StoredFile] =
    (if (deletedOnly)
       sql"""SELECT ${i.result.*}, UNIX_TIMESTAMP(i.deleted_at) AS file_deleted_at
             ${deletedFiles(FileList.Category(categoryId, deletedOnly, country))} ${inRegion(Some(sqls"i"), region)}
             ORDER BY $LatestDeletedFirst LIMIT $limit OFFSET $offset"""
     else {
       val r = region.map(_ => sqls"r")
       sql"""SELECT ${i.result.*}, UNIX_TIMESTAMP(i.deleted_at) AS file_deleted_at
             FROM (SELECT m.page_id FROM ${categoryMembers(categoryId, r, country)} ${inRegion(r, region)}
                   ORDER BY m.page_id LIMIT $limit OFFSET $offset) cm
             JOIN images i ON i.page_id = cm.page_id
             ORDER BY cm.page_id"""
     })
      .map(storedFile)
      .list()

  /** The round's files deleted on Commons: with votes of the round moved aside (V63), or
    * still counted in it (a round not open when they were deleted keeps them,
    * [[Round.openCond]]), the latest deleted first; in the region, or all of them. Found
    * from the few files marked deleted (V64's index).
    */
  def roundDeletedFiles(roundId: Long, limit: Int, offset: Int, region: Option[String] = None)(implicit
      session: DBSession
  ): Seq[StoredFile] =
    sql"""SELECT ${i.result.*}, UNIX_TIMESTAMP(i.deleted_at) AS file_deleted_at
          ${deletedFiles(FileList.RoundDeleted(roundId))} ${inRegion(Some(sqls"i"), region)}
          ORDER BY $LatestDeletedFirst LIMIT $limit OFFSET $offset"""
      .map(storedFile)
      .list()

  /** The round's files of `status` (`round_image`), by page id, in the region or all of them:
    * a range of the round's primary key, each joined to its image.
    */
  def roundImageFiles(roundId: Long, status: String, limit: Int, offset: Int, region: Option[String] = None,
      country: Option[CountryFilter] = None)(implicit session: DBSession): Seq[StoredFile] =
    sql"""SELECT ${i.result.*}, UNIX_TIMESTAMP(i.deleted_at) AS file_deleted_at
          ${roundImages(roundId, status, country)} ${inRegion(Some(sqls"i"), region)}
          ORDER BY ri.page_id LIMIT $limit OFFSET $offset"""
      .map(storedFile)
      .list()

  /** The number of the round's files of `status`, of the country or all of them: the review
    * list's pager total for a country (one range of the round's primary key, each joined to its
    * image, as [[roundImageFiles]] reads them).
    */
  def roundImageCount(roundId: Long, status: String, country: Option[CountryFilter])(implicit
      session: DBSession
  ): Int =
    sql"SELECT COUNT(*) ${roundImages(roundId, status, country)}".map(_.int(1)).single().getOrElse(0)

  /** `FROM ... WHERE` of the round's files of `status` (`ri`, joined to their images `i`), of
    * the country or all of them.
    */
  private def roundImages(roundId: Long, status: String, country: Option[CountryFilter] = None): SQLSyntax = {
    val inCountry = country.fold(sqls"")(c => sqls"AND ${ofCountry(c, sqls"ri")}")
    sqls"""FROM round_image ri STRAIGHT_JOIN images i ON i.page_id = ri.page_id
           WHERE ri.round_id = $roundId AND ri.status = $status $inCountry"""
  }

  /** The number of [[roundDeletedFiles]], and of those still counted in the round: with
    * votes in vote, which its galleries and results read.
    */
  def roundDeletedFileCounts(roundId: Long)(implicit session: DBSession): (Int, Int) =
    sql"""SELECT COUNT(*), COALESCE(SUM(${countedIn(roundId)}), 0) FROM images i
          WHERE i.deleted_at IS NOT NULL AND ${inRound(roundId)}"""
      .map(rs => rs.int(1) -> rs.int(2))
      .single()
      .getOrElse((0, 0))

  /** `... WHERE` of the category's members (`m`), in their (category_id, page_id) index's
    * order, of the country if there is one (in its category too, by the same index); with
    * `images`, joined to their images as that alias for their monument ids, which the images'
    * (page_id, monument_id) index (V66) has: neither reads an image row.
    */
  private def categoryMembers(categoryId: Long, images: Option[SQLSyntax], country: Option[CountryFilter] = None)
      : SQLSyntax = {
    val members = images.fold(sqls"category_members m WHERE m.category_id = $categoryId") { r =>
      sqls"""category_members m STRAIGHT_JOIN images $r FORCE INDEX ($PageMonumentIndex) ON $r.page_id = m.page_id
             WHERE m.category_id = $categoryId"""
    }
    country.fold(members)(c => sqls"$members AND ${ofCountry(c, sqls"m")}")
  }

  /** The images' (page_id, monument_id) index (V66). */
  private val PageMonumentIndex = VoteMoveIndexes.ImagesPageMonument.sql

  /** `FROM ... WHERE` of the list's files marked deleted (`i`), found from the few of them
    * (V64's index); not for all a category's files.
    */
  private def deletedFiles(list: FileList): SQLSyntax =
    list match {
      case FileList.Category(categoryId, _, country) =>
        val inCountry = country.fold(sqls"")(c => sqls"AND ${ofCountry(c, sqls"i")}")
        sqls"""FROM images i STRAIGHT_JOIN category_members cm ON cm.category_id = $categoryId AND cm.page_id = i.page_id
               WHERE i.deleted_at IS NOT NULL $inCountry"""
      case FileList.RoundDeleted(roundId) =>
        sqls"FROM images i WHERE i.deleted_at IS NOT NULL AND ${inRound(roundId)}"
      case FileList.RoundImages(roundId, status, country) => roundImages(roundId, status, country)
    }

  /** The file of `alias` (its page_id) is of the country: one of its files. */
  private def ofCountry(country: CountryFilter, alias: SQLSyntax): SQLSyntax =
    if (country.pageIds.isEmpty) sqls"FALSE" else sqls"$alias.page_id IN (${country.pageIds})"

  /** The region of the monument id of `images`' file ([[ImageDbNew.regionOf]]). */
  private def regionOf(images: SQLSyntax): SQLSyntax =
    SQLSyntax.createUnsafely(ImageDbNew.regionOf(s"${images.value}.monument_id"))

  /** `AND` the file of `images` is in the region, if there is one. */
  private def inRegion(images: Option[SQLSyntax], region: Option[String]): SQLSyntax =
    (images, region) match {
      case (Some(alias), Some(id)) => sqls"AND ${regionOf(alias)} = $id"
      case _                       => sqls""
    }

  /** The file `i` is in the round, its votes counted or moved aside: a row of it there
    * (round_image, V84), whatever its status. A primary key lookup per file.
    */
  private def inRound(roundId: Long): SQLSyntax =
    sqls"EXISTS (SELECT 1 FROM round_image ri WHERE ri.round_id = $roundId AND ri.page_id = i.page_id)"

  /** The file `i` is counted in the round: `in` it (its votes in vote). */
  private def countedIn(roundId: Long): SQLSyntax =
    sqls"""EXISTS (SELECT 1 FROM round_image ri WHERE ri.round_id = $roundId AND ri.page_id = i.page_id
                   AND ri.status = ${RoundImageJdbc.Status.In})"""

  private val LatestDeletedFirst = sqls"i.deleted_at DESC, i.page_id"

  private def storedFile(rs: WrappedResultSet): StoredFile =
    // the instant whatever the JVM's and the session's zones, shown in the JVM's (DbTime)
    StoredFile(ImageJdbc(i)(rs), rs.bigDecimalOpt("file_deleted_at").map(s => DbTime.local(DbTime.fromEpochSeconds(s))))

  /** Those of `ids` that have an `images` row. */
  def existingIds(ids: Set[Long])(implicit session: DBSession): List[Long] =
    if (ids.isEmpty) Nil
    else
      withSQL {
        select(distinct(i.pageId)).from(ImageJdbc as i).where.in(i.pageId, ids.toSeq)
      }.map(_.long(1)).list()

  def rateDistribution(userId: Long, roundId: Long)(implicit session: DBSession): Map[Int, Int] =
    sql"""SELECT s.rate, count(1)
  FROM vote s
  WHERE
  s.jury_id = $userId
  AND s.round_id = $roundId
  GROUP BY rate""".map(rs => rs.int(1) -> rs.int(2)).list().toMap

  /** Distinct images per round, for the given rounds (rounds without images are left
    * out): the files `in` each (round_image, V84), one primary key range per round rather
    * than a loose scan of the round's votes. Callers go through [[RoundImageCounts]].
    */
  def imageCountByRounds(roundIds: Seq[Long])(
      implicit session: DBSession): Map[Long, Int] = RoundImageJdbc.countsIn(roundIds)

  /** The files marked deleted on Commons (`deleted_at`, V63), whose cached thumbnails the image cache's cleanup never
    * touches (services.LocalImageCacheService): they can't be fetched again.
    */
  def deletedOnCommons()(implicit session: DBSession): List[Image] =
    sql"""SELECT ${i.result.*} FROM images i WHERE i.deleted_at IS NOT NULL""".map(ImageJdbc(i)).list()

  /** The round's images (those with votes there: `in` it), by page id. */
  def byRound(roundId: Long)(implicit session: DBSession): List[Image] =
    sql"""SELECT ${i.result.*} FROM round_image ri STRAIGHT_JOIN images i ON i.page_id = ri.page_id
          WHERE ri.round_id = $roundId AND ri.status = ${RoundImageJdbc.Status.In}
          ORDER BY ri.page_id"""
      .map(ImageJdbc(i))
      .list()

  /** The round's files, one row each with all their votes' sum and count; with `tally`, their
    * approvals and rejections apart too; with `grades` (a rated round's), the sum of their
    * grades (a ✗ as 0) and any vote as rated.
    */
  def byRoundMerged(
      roundId: Long,
      pageSize: Int = Int.MaxValue,
      offset: Int = 0,
      rated: Option[Boolean] = None,
      tally: Boolean,
      grades: Boolean = false
  )(implicit session: DBSession): Seq[ImageWithRating] =
    SelectionQuery(
      roundId = Some(roundId),
      grouped = true,
      order = Seq("rate" -> -1),
      rated = rated,
      tally = tally,
      grades = grades,
      limit = Some(Limit(pageSize = Some(pageSize),
        offset = Some(offset)))
    ).list()

}
