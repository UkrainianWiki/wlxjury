package views

import ua.org.wikimedia.wlx.jury.UploadWindow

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
    * not "UTC", which the offset says. A listed id's names come from [[table]]; any other id's are looked up
    * under the same lock.
    */
  def shortNames(id: String): Seq[String] =
    table.getOrElse(id, synchronized(lookUp(id)))

  /** Every listed id's short names ([[UploadWindow.ZoneIds]]), looked up once, one id after another under this
    * object's lock, and kept.
    *
    * Why not on each call: the JDK fills a zone's missing CLDR short names (all of Europe/Helsinki's in English)
    * in place, in an array that its caches share between threads, when the name is first asked for. Its
    * fallback (`CLDRTimeZoneNameProviderImpl.deriveFallbackName`) takes the old COMPAT name only while the slot
    * is still empty, and otherwise falls through to its last resort, a "GMT+03:00" style name, which it writes
    * over the name another thread has just put there. So two threads asking for a zone's names for the first
    * time at once (two admins opening the files page) could leave "GMT+03:00" as Helsinki's daylight name for
    * as long as the JDK keeps its cache, and the list would show "EET" without "EEST" (seen on JDK 17 and 21).
    * One thread asking, once, keeps the JDK's array to itself; this table then holds the names, whatever the
    * JDK's caches drop later. Nothing else in the app asks for English zone names.
    */
  private[views] lazy val table: Map[String, Seq[String]] =
    synchronized(UploadWindow.ZoneIds.map(id => id -> lookUp(id)).toMap)

  private def lookUp(id: String): Seq[String] = {
    val zone = TimeZone.getTimeZone(id)
    val standard = zone.getDisplayName(false, TimeZone.SHORT, Locale.ENGLISH)
    val daylight = Option.when(zone.observesDaylightTime)(zone.getDisplayName(true, TimeZone.SHORT, Locale.ENGLISH))
    (standard +: daylight.toSeq).filter(n => Letters.matches(n) && n != "UTC").distinct
  }
}
