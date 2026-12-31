package db.scalikejdbc

import _root_.play.api.i18n.Messages
import controllers.Greeting
import scalikejdbc._
import scalikejdbc.orm.{Alias, CRUDMapper}
import ua.org.wikimedia.wlx.jury.ContestJury
import ua.org.wikimedia.wlx.jury.ThumbSizes
import ua.org.wikimedia.wlx.jury.UploadWindow

import java.time.LocalDate

object ContestJuryJdbc extends CRUDMapper[ContestJury] {

  var messages: Messages = _

  override val tableName = "contest_jury"

  /** The longest texts stored (V4's VARCHAR columns, V36's `campaign`; utf8mb4), in characters (code points). */
  val NameMaxLength = 255
  val CountryMaxLength = 255
  val ImagesMaxLength = 4000
  val MonumentIdTemplateMaxLength = 128
  val CampaignMaxLength = 32

  /** Whether each text of `c` fits its column (the API's body, which no form checked): at most its length in
    * characters (code points), as a utf8mb4 VARCHAR counts them.
    */
  def fitsColumns(c: ContestJury): Boolean =
    (Seq(c.name -> NameMaxLength, c.country -> CountryMaxLength) ++ c.images.map(_ -> ImagesMaxLength) ++
      c.monumentIdTemplate.map(_ -> MonumentIdTemplateMaxLength) ++ c.campaign.map(_ -> CampaignMaxLength))
      .forall { case (text, max) => text.codePointCount(0, text.length) <= max }

  override lazy val defaultAlias: Alias[ContestJury] = createAlias("m")

  override def extract(rs: WrappedResultSet, c: ResultName[ContestJury]): ContestJury = ContestJury(
    id = rs.longOpt(c.id),
    name = rs.string(c.name),
    year = rs.int(c.year),
    country = rs.string(c.country),
    images = rs.stringOpt(c.images),
    categoryId = rs.longOpt(c.categoryId),
    monumentIdTemplate = rs.stringOpt(c.monumentIdTemplate),
    greeting = Greeting(
      rs.stringOpt(c.column("greeting")),
      rs.booleanOpt(c.column("use_greeting")).getOrElse(true)
    ),
    campaign = rs.stringOpt(c.campaign),
    seriesId = rs.longOpt(c.seriesId),
    // only whether it is set: a JDBC timestamp read is zone-dependent (DbTime); the time is read
    // where it is shown (ContestSeries.createdInfo)
    retired = rs.anyOpt(c.column("retired_at")).isDefined,
    uploadFirstDay = rs.localDateOpt(c.column("upload_first_day")),
    uploadLastDay = rs.localDateOpt(c.column("upload_last_day")),
    timezone = rs.stringOpt(c.column("timezone")).getOrElse(UploadWindow.DefaultZone)
  )

  /** Sets the contest's eligible upload period (both days, or neither: none) and its timezone (V121),
    * on the contest's files page. A round keeps the window it saved: only a new round or a re-apply
    * reads these again (round editing parity plan R3a).
    *
    * @return whether a stored value changed
    */
  def setUploadPeriod(id: Long, firstDay: Option[LocalDate], lastDay: Option[LocalDate],
      timezone: String)(implicit session: DBSession): Boolean =
    sql"""UPDATE contest_jury SET upload_first_day = $firstDay, upload_last_day = $lastDay, timezone = $timezone
          WHERE id = $id AND NOT (upload_first_day <=> $firstDay AND upload_last_day <=> $lastDay
            AND timezone <=> $timezone)""".update() > 0

  /** The contest's thumbnail size scheme (V127, the own-gallery plan §3.5), read in the caller's session unless
    * read within the last minute ([[ContestThumbSizes]]); legacy for a contest not found.
    */
  def thumbSizes(contestId: Long)(implicit session: DBSession): ThumbSizes =
    ContestThumbSizes.get(contestId)(storedThumbSizes(contestId))

  /** The contest's thumbnail size scheme as stored, read in the caller's session, never the cached one: for a decision
    * in a transaction (db practices §5.4), which a write committed since the cache read would change. Legacy for a
    * contest not found.
    */
  def storedThumbSizes(contestId: Long)(implicit session: DBSession): ThumbSizes =
    sql"SELECT thumb_sizes FROM contest_jury WHERE id = $contestId".map(_.string(1)).single()
      .flatMap(ThumbSizes.parse).getOrElse(ThumbSizes.Legacy)

  /** Sets the contest's thumbnail size scheme (V127), in the caller's session. Once that commits, the caller drops its
    * cached one, `ContestThumbSizes.invalidate` (db practices §3.4): dropped before the commit, a read in between
    * would keep the old one.
    *
    * @return whether it changed
    */
  def setThumbSizes(contestId: Long, sizes: ThumbSizes)(implicit session: DBSession): Boolean =
    sql"UPDATE contest_jury SET thumb_sizes = ${sizes.key} WHERE id = $contestId AND thumb_sizes <> ${sizes.key}"
      .update() > 0

  /** Whether the contest has passwords on (V133), None for a contest not found. Not a field of [[ContestJury]], so that
    * no other save of a contest writes it. Whether an account may use a password: [[PasswordUse]].
    */
  def passwordsOn(contestId: Long)(implicit session: DBSession): Option[Boolean] =
    sql"SELECT passwords_on FROM contest_jury WHERE id = $contestId".map(_.boolean(1)).single()

  /** The contests with passwords off (V133), retired ones too: their switches count as the others' do
    * ([[PasswordUse]]).
    */
  def passwordsOff()(implicit session: DBSession): Set[Long] =
    sql"SELECT id FROM contest_jury WHERE NOT passwords_on".map(_.long(1)).list().toSet

  /** Switches the contest's passwords on or off (V133), in the caller's session: no hash changes, no session ends.
    *
    * @return whether it changed
    */
  def setPasswordsOn(contestId: Long, on: Boolean)(implicit session: DBSession): Boolean =
    sql"UPDATE contest_jury SET passwords_on = $on WHERE id = $contestId AND passwords_on <> $on".update() > 0

  /** Sets the contest's source of files: the text only. Its category (its list of files) is
    * never looked up by the source's title: that made contests with the same source, or with none
    * (the empty title), share one list. Only an import sets it, to the contest's own
    * ([[setCategory]], services.ImageService.importFiles).
    */
  def setImagesSource(id: Long, images: Option[String])(implicit session: DBSession): Int =
    updateById(id).withAttributes("images" -> images)

  /** Sets the contest's category, its list of files: its own (services.ImageService.ownCategory),
    * as its import makes it.
    */
  def setCategory(id: Long, categoryId: Long)(implicit session: DBSession): Int =
    updateById(id).withAttributes("categoryId" -> categoryId)

  /** The contest's greeting of new jurors, in the caller's session. */
  def updateGreeting(id: Long, greeting: Greeting)(implicit session: DBSession): Int =
    updateById(id)
      .withAttributes(
        "greeting" -> greeting.text,
        "use_greeting" -> greeting.use
      )

  /** The contest's identity as `contest` has it (its name, year, country, source of files, monument id template and
    * campaign), in the caller's session: the contest form's edit ([[services.ContestService.updateContest]], in
    * [[services.series.ContestSeries.editIdentity]]'s transaction). The inherited `updateById` runs in it (the
    * explicit-sessions plan's `writers-no-default`: `CRUDMapper`'s writers are wrapped, never called directly,
    * `security.data.SessionDefaultsSpec`).
    */
  def updateIdentity(id: Long, contest: ContestJury)(implicit session: DBSession): Unit =
    updateById(id)
      .withAttributes(
        "name" -> contest.name,
        "year" -> contest.year,
        "country" -> contest.country,
        "images" -> contest.images,
        "monumentIdTemplate" -> contest.monumentIdTemplate,
        "campaign" -> contest.campaign
      ): Unit

  /** The contest's row deleted, in the caller's session: specs only (no page deletes a contest; the inherited
    * `deleteById`, wrapped).
    */
  def deleteContest(id: Long)(implicit session: DBSession): Unit =
    deleteById(id): Unit

  def create(
      id: Option[Long],
      name: String,
      year: Int,
      country: String,
      images: Option[String] = None,
      categoryId: Option[Long] = None,
      monumentIdTemplate: Option[String] = None,
      campaign: Option[String] = None
  )(implicit session: DBSession): ContestJury = {
    val dbId = withSQL {
      insert
        .into(ContestJuryJdbc)
        .namedValues(
          column.id -> id,
          column.name -> name,
          column.year -> year,
          column.country -> country,
          column.images -> images,
          column.categoryId -> categoryId,
          column.monumentIdTemplate -> monumentIdTemplate,
          column.campaign -> campaign
        )
    }.updateAndReturnGeneratedKey()

    ContestJury(
      id = Some(dbId),
      name = name,
      year = year,
      country = country,
      images = images,
      categoryId = categoryId,
      monumentIdTemplate = monumentIdTemplate,
      greeting = Greeting(None, use = true),
      campaign = campaign
    )
  }

  def batchInsert(contests: Seq[ContestJury])(implicit session: DBSession): Seq[Int] = {
    val column = ContestJuryJdbc.column
    val batchParams: Seq[Seq[Any]] = contests.map(c =>
      Seq(
        c.id,
        c.name,
        c.year,
        c.country,
        c.images,
        c.monumentIdTemplate,
        c.campaign
      )
    )
    withSQL {
      insert
        .into(ContestJuryJdbc)
        .namedValues(
          column.id -> sqls.?,
          column.name -> sqls.?,
          column.year -> sqls.?,
          column.country -> sqls.?,
          column.images -> sqls.?,
          column.monumentIdTemplate -> sqls.?,
          column.campaign -> sqls.?
        )
    }.batch(batchParams: _*).apply()
  }
}
