package views
package bs

import org.specs2.mutable.Specification
import ua.org.wikimedia.wlx.jury.UploadWindow

import java.time.{Instant, ZoneOffset}

/** The contest timezone select's options (views.Timezones): every id java.time knows, in order, each
  * with its offset from UTC at the given moment and its short English names, so a city, an offset or
  * an abbreviation ("EEST") finds it in the searchable list.
  */
class TimezonesSpec extends Specification {
  sequential

  private val winter = Instant.parse("2026-01-15T12:00:00Z")
  private val summer = Instant.parse("2026-07-15T12:00:00Z")

  "Timezones" should {
    "list every known id, in order, the value the id" in {
      val options = Timezones.options(winter)
      (options.map(_._1) === UploadWindow.ZoneIds) and (options.forall { case (id, text) =>
        text.startsWith(id + " (UTC")
      } must beTrue)
    }

    "write the offset of the moment, UTC as +00:00, and the standard and daylight names" in {
      (Timezones.text("Europe/Helsinki", winter) === "Europe/Helsinki (UTC+02:00, EET/EEST)") and
        (Timezones.text("Europe/Helsinki", summer) === "Europe/Helsinki (UTC+03:00, EET/EEST)") and
        (Timezones.text("Europe/London", winter) === "Europe/London (UTC+00:00, GMT/BST)") and
        (Timezones.text("America/Chicago", winter) === "America/Chicago (UTC-06:00, CST/CDT)") and
        (Timezones.text("Asia/Kolkata", winter) === "Asia/Kolkata (UTC+05:30, IST)") and
        (Timezones.utcOffset(ZoneOffset.UTC) === "UTC+00:00") and
        (Timezones.utcOffset(ZoneOffset.ofHoursMinutes(-3, -30)) === "UTC-03:30")
    }

    "read a listed zone's names from the table looked up once, Helsinki's EET and EEST" in {
      val names = Timezones.shortNames("Europe/Helsinki")
      (names === Seq("EET", "EEST")) and (names must beTheSameAs(Timezones.table("Europe/Helsinki"))) and
        (Timezones.shortNames("Europe/Helsinki") must beTheSameAs(names))
    }

    "look up an id outside the list on the spot: PST, the JDK's old name of Los Angeles" in {
      (Timezones.table.contains("PST") must beFalse) and (Timezones.shortNames("PST") === Seq("PST", "PDT"))
    }

    "leave out a daylight name the zone doesn't use, names that are only an offset, and UTC" in {
      (Timezones.text("Asia/Tokyo", winter) === "Asia/Tokyo (UTC+09:00, JST)") and
        (Timezones.text("Etc/GMT+5", winter) === "Etc/GMT+5 (UTC-05:00)") and
        (Timezones.text("UTC", winter) === "UTC (UTC+00:00)")
    }
  }
}
