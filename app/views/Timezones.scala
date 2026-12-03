package views

import org.intracer.wmua.UploadWindow

import java.time.{Instant, ZoneId, ZoneOffset}
import java.util.{Locale, TimeZone}

/** The contest's timezone choice (the files page's upload period, V121): every region id `java.time`
  * knows ([[UploadWindow.ZoneIds]]), each shown with its offset from UTC now and its short names, as
  * "Europe/Kyiv (UTC+02:00, EET/EEST)", so a city, an offset or an abbreviation finds it in the
  * searchable list (select-search.js). The value posted is the id; the server checks it
  * ([[UploadWindow.zoneOf]]).
  */
object Timezones {

  private val Letters = "[A-Za-z]+".r

  /** The select's options: (id, its text), in the ids' order; the offsets those of `now`. */
  def options(now: Instant = Instant.now): Seq[(String, String)] =
    UploadWindow.ZoneIds.map(id => id -> text(id, now))

  /** "Europe/Kyiv (UTC+02:00, EET/EEST)"; "Asia/Kolkata (UTC+05:30, IST)"; "UTC (UTC+00:00)". */
  def text(id: String, now: Instant): String = {
    val offset = utcOffset(ZoneId.of(id).getRules.getOffset(now))
    val names = Option(shortNames(id)).filter(_.nonEmpty).map(_.mkString("/"))
    s"$id (${(offset +: names.toSeq).mkString(", ")})"
  }

  /** "UTC+02:00", "UTC-03:30", "UTC+00:00" (`ZoneOffset` itself writes UTC as "Z"). */
  def utcOffset(offset: ZoneOffset): String =
    "UTC" + (if (offset.getTotalSeconds == 0) "+00:00" else offset.getId)

  /** The zone's short English names, standard then daylight (the latter only while it observes daylight
    * time): "EET", "EEST"; only names of letters ("GMT-05:00" style names say no more than the offset),
    * not "UTC", which the offset says.
    */
  def shortNames(id: String): Seq[String] = {
    val zone = TimeZone.getTimeZone(id)
    val standard = zone.getDisplayName(false, TimeZone.SHORT, Locale.ENGLISH)
    val daylight = Option.when(zone.observesDaylightTime)(zone.getDisplayName(true, TimeZone.SHORT, Locale.ENGLISH))
    (standard +: daylight.toSeq).filter(n => Letters.matches(n) && n != "UTC").distinct
  }
}
