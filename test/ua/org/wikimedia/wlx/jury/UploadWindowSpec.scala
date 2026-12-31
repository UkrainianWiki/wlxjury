package ua.org.wikimedia.wlx.jury

import org.specs2.mutable.Specification

import java.time.{Instant, LocalDate, ZoneId}

/** A round's upload window (V121, round editing parity R3a; the maintainer's decision 4 of 2026-11-30):
  * from local midnight of the first day, inclusive, to the local midnight after the last day,
  * exclusive, in the contest's named timezone, daylight-saving changes included; an unknown first
  * upload is its own decision, never late.
  */
class UploadWindowSpec extends Specification {
  sequential

  private val kyiv = ZoneId.of("Europe/Kyiv")

  /** A checked first upload at `text`. */
  private def ms(text: String) = Some(Some(Instant.parse(text).toEpochMilli))

  "an upload window" should {

    "take a file at its first boundary and refuse one at its exclusive end and one just before it starts [A-34]" in {
      // May in Kyiv is UTC+3: 1 May 00:00 local is 30 April 21:00 UTC
      val w = UploadWindow.of(UploadWindow.Custom, LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31), kyiv)
      (w.start === Instant.parse("2026-04-30T21:00:00Z")) and (w.end === Instant.parse("2026-05-31T21:00:00Z")) and
        (w.decide(ms("2026-04-30T21:00:00Z")) === UploadWindow.InWindow) and
        (w.decide(ms("2026-04-30T20:59:59.999Z")) === UploadWindow.Early) and
        (w.decide(ms("2026-05-31T20:59:59.999Z")) === UploadWindow.InWindow) and
        (w.decide(ms("2026-05-31T21:00:00Z")) === UploadWindow.Late) and
        (w.decide(None) === UploadWindow.Unknown) and (w.decide(Some(None)) === UploadWindow.NoTime) and
        (w.firstDay === LocalDate.of(2026, 5, 1)) and (w.lastDay === LocalDate.of(2026, 5, 31))
    }

    "keep local midnights across a summer time change inside the period, in Europe/Kyiv [A-34]" in {
      // the last Sunday of March 2026 (29th): 03:00 local becomes 04:00, UTC+2 to UTC+3
      val spring = UploadWindow.of(UploadWindow.Custom, LocalDate.of(2026, 3, 20), LocalDate.of(2026, 4, 5), kyiv)
      // the last Sunday of October 2026 (25th): 04:00 local becomes 03:00, UTC+3 to UTC+2
      val autumn = UploadWindow.of(UploadWindow.Custom, LocalDate.of(2026, 10, 20), LocalDate.of(2026, 10, 31), kyiv)
      (spring.start === Instant.parse("2026-03-19T22:00:00Z")) and
        (spring.end === Instant.parse("2026-04-05T21:00:00Z")) and
        (autumn.start === Instant.parse("2026-10-19T21:00:00Z")) and
        (autumn.end === Instant.parse("2026-10-31T22:00:00Z")) and
        (spring.decide(ms("2026-04-05T20:30:00Z")) === UploadWindow.InWindow) and
        (spring.decide(ms("2026-04-05T21:00:00Z")) === UploadWindow.Late) and
        (autumn.decide(ms("2026-10-31T21:30:00Z")) === UploadWindow.InWindow) and
        (autumn.lastDay === LocalDate.of(2026, 10, 31)) and (spring.firstDay === LocalDate.of(2026, 3, 20))
    }

    "read its days in another timezone, a midnight skipped by its summer time change included [A-34]" in {
      val newYork = UploadWindow.of(UploadWindow.Contest, LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 30),
        ZoneId.of("America/New_York"))
      val kathmandu = UploadWindow.of(UploadWindow.Custom, LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 1),
        ZoneId.of("Asia/Kathmandu"))
      // Santiago skips midnight on its spring change (6 September 2026): the day starts at 01:00 local
      val santiago = UploadWindow.of(UploadWindow.Custom, LocalDate.of(2026, 9, 6), LocalDate.of(2026, 9, 6),
        ZoneId.of("America/Santiago"))
      (newYork.start === Instant.parse("2026-09-01T04:00:00Z")) and
        (newYork.end === Instant.parse("2026-10-01T04:00:00Z")) and
        (kathmandu.start === Instant.parse("2026-08-31T18:15:00Z")) and
        (kathmandu.end === Instant.parse("2026-09-01T18:15:00Z")) and
        (santiago.firstDay === LocalDate.of(2026, 9, 6)) and (santiago.lastDay === LocalDate.of(2026, 9, 6))
    }

    "take an overwritten file by its first upload only: the decision reads nothing else [A-34]" in {
      // the file's first version on 10 May, a new version uploaded in June: only the first upload is stored
      val w = UploadWindow.of(UploadWindow.Custom, LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31), kyiv)
      w.decide(ms("2026-05-10T12:00:00Z")) === UploadWindow.InWindow
    }

    "be stored and read back, and refuse an unknown mode, a missing value or an invalid zone" in {
      val w = UploadWindow.of(UploadWindow.Contest, LocalDate.of(2026, 5, 1), LocalDate.of(2026, 5, 31), kyiv)
      (UploadWindow.stored(Some(w.mode), Some(w.startMs), Some(w.endMs), Some("Europe/Kyiv")) must beSome(w)) and
        (UploadWindow.stored(Some("other"), Some(w.startMs), Some(w.endMs), Some("Europe/Kyiv")) must beNone) and
        (UploadWindow.stored(Some(w.mode), None, Some(w.endMs), Some("Europe/Kyiv")) must beNone) and
        (UploadWindow.stored(Some(w.mode), Some(w.startMs), Some(w.endMs), Some("Mars/Base")) must beNone) and
        (UploadWindow.stored(None, None, None, None) must beNone)
    }
  }

  "a timezone name" should {
    "be an IANA region id, not an offset or an unknown name" in {
      (UploadWindow.zoneOf("Europe/Kyiv") must beSome(kyiv)) and
        (UploadWindow.zoneOf(" UTC ").map(_.getId) must beSome("UTC")) and
        (UploadWindow.zoneOf("+02:00") must beNone) and (UploadWindow.zoneOf("Kyiv") must beNone) and
        (UploadWindow.zoneOf("") must beNone)
    }
  }

  "a day" should {
    "be an ISO date from 2000 to 2099" in {
      (UploadWindow.day("2026-05-01") must beSome(LocalDate.of(2026, 5, 1))) and
        (UploadWindow.day("20026-05-01") must beNone) and
        (UploadWindow.day("1999-12-31") must beNone) and (UploadWindow.day("May 1") must beNone)
    }
  }
}
