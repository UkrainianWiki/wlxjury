package ua.org.wikimedia.wlx.jury

import play.api.Logger

import java.time.ZoneOffset
import java.time.{Instant, LocalDate, ZoneId}
import scala.util.Try

/** A round's upload-date rule as applied (V121; round editing parity plan R3a, the maintainer's decision 4
  * of 2026-11-30): a file is taken only if its first upload on Commons (V118's `first_upload_ms`, its
  * oldest version, so a later overwrite never makes an on-time entry late) is in `[start, end)`. The window
  * runs from local midnight of the first day to the local midnight after the last day, in `zone`, the
  * contest's named timezone when the round was saved (daylight-saving changes included: `atStartOfDay`
  * takes the first valid time of a day whose midnight is skipped). A file whose first upload is unknown is
  * not taken: it is reported apart ([[UploadWindow.Unknown]]), never as late.
  *
  * @param mode  [[UploadWindow.Contest]] (the contest's dates when the round was saved) or
  *              [[UploadWindow.Custom]] (the round's own days)
  * @param start the first instant taken (inclusive)
  * @param end   the first instant after the window (exclusive)
  * @param zone  the timezone the days were read in, to show them as dates
  */
final case class UploadWindow(mode: String, start: Instant, end: Instant, zone: ZoneId) {

  /** The window's first local day. */
  def firstDay: LocalDate = start.atZone(zone).toLocalDate

  /** The window's last local day (the day before `end`'s, `end` being the next local midnight). */
  def lastDay: LocalDate = end.atZone(zone).toLocalDate.minusDays(1)

  def startMs: Long = start.toEpochMilli
  def endMs: Long = end.toEpochMilli

  /** The decision for a file whose first upload is `checked`: None if not checked yet ([[UploadWindow.Unknown]],
    * looked up again by the next fill of the round's source), Some(None) if Commons answered its history
    * without a time ([[UploadWindow.NoTime]], never asked again), else Some(its time).
    */
  def decide(checked: Option[Option[Long]]): UploadWindow.Decision = checked match {
    case None                           => UploadWindow.Unknown
    case Some(None)                     => UploadWindow.NoTime
    case Some(Some(ms)) if ms < startMs => UploadWindow.Early
    case Some(Some(ms)) if ms >= endMs  => UploadWindow.Late
    case Some(Some(_))                  => UploadWindow.InWindow
  }

  /** The window as the change log stores it: its mode, days and timezone. */
  def describe: String = s"$mode $firstDay..$lastDay $zone"
}

object UploadWindow {

  /** The contest's upload dates. */
  val Contest = "contest"

  /** The round's own upload days. */
  val Custom = "custom"
  val Modes: Seq[String] = Seq(Contest, Custom)

  /** The round form's choice of no date rule. */
  val NoRule = "none"

  /** A new contest's timezone (V121's default). */
  val DefaultZone = "Europe/Kyiv"

  private val logger = Logger(getClass)

  /** The zone of a contest whose stored timezone this Java doesn't know: [[DefaultZone]]; on a Java whose
    * time zone data predates `Europe/Kyiv` (2022b) its older name `Europe/Kiev`, the same zone; else UTC.
    * A fallback is logged once.
    */
  lazy val FallbackZone: ZoneId =
    zoneOf(DefaultZone).getOrElse {
      val older = zoneOf("Europe/Kiev")
      logger.warn(s"upload_zone_fallback zone=$DefaultZone unknown to this Java's time zone data; " +
        s"using ${older.fold("UTC")(_.getId)}")
      older.getOrElse(ZoneOffset.UTC)
    }

  /** The earliest and latest days of a period: a typo such as year 20026 is refused. */
  val MinDay: LocalDate = LocalDate.of(2000, 1, 1)
  val MaxDay: LocalDate = LocalDate.of(2099, 12, 31)

  /** A file's decision under a rule. */
  sealed abstract class Decision(val disposition: String)

  /** Uploaded within the window: taken. */
  case object InWindow extends Decision("eligible")

  /** First uploaded before the window. */
  case object Early extends Decision("early")

  /** First uploaded at or after the window's end. */
  case object Late extends Decision("late")

  /** The first upload is not checked yet: not taken, looked up again by the next fill of the round's source. */
  case object Unknown extends Decision("unknown")

  /** Commons answered the file's history with no upload time: not taken, not counted as late, never asked
    * again (a hard block, as the others).
    */
  case object NoTime extends Decision("no_time")

  /** The list dispositions the rule gives ([[Decision.disposition]]), besides `eligible`. */
  val Dispositions: Seq[String] = Seq(Early.disposition, Late.disposition, Unknown.disposition, NoTime.disposition)

  /** The window from local midnight of `firstDay` to the local midnight after `lastDay`, in `zone`. */
  def of(mode: String, firstDay: LocalDate, lastDay: LocalDate, zone: ZoneId): UploadWindow =
    UploadWindow(mode, firstDay.atStartOfDay(zone).toInstant, lastDay.plusDays(1).atStartOfDay(zone).toInstant, zone)

  /** A stored window (V121's columns): all three values, a known mode and a valid zone; else None. */
  def stored(mode: Option[String], startMs: Option[Long], endMs: Option[Long], zone: Option[String])
      : Option[UploadWindow] =
    for {
      m <- mode.filter(Modes.contains)
      s <- startMs
      e <- endMs
      z <- zone.flatMap(zoneOf)
    } yield UploadWindow(m, Instant.ofEpochMilli(s), Instant.ofEpochMilli(e), z)

  /** A named timezone: an IANA region id `java.time.ZoneId` knows (`Europe/Kyiv`, `UTC`), not an offset
    * such as `+02:00`; else None.
    */
  def zoneOf(text: String): Option[ZoneId] = {
    val t = text.trim
    Option.when(t.nonEmpty && t.length <= 64 && ZoneIds.contains(t))(t).flatMap(z => Try(ZoneId.of(z)).toOption)
  }

  /** The region ids `java.time` knows, sorted: the contest form's suggestions. */
  lazy val ZoneIds: Seq[String] = {
    import scala.jdk.CollectionConverters._
    ZoneId.getAvailableZoneIds.asScala.toSeq.sorted
  }

  /** A day as posted (an `<input type="date">`'s value, ISO 8601 yyyy-MM-dd) from [[MinDay]] to [[MaxDay]]. */
  def day(text: String): Option[LocalDate] =
    Try(LocalDate.parse(text.trim)).toOption.filter(d => !d.isBefore(MinDay) && !d.isAfter(MaxDay))
}
