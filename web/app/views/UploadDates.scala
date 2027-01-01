package views

import play.api.i18n.Messages
import ua.org.wikimedia.wlx.jury.UploadWindow

import java.time.LocalDate
import java.time.format.{DateTimeFormatter, FormatStyle}

/** An upload period's days as the pages show them (V121, round editing parity R3a): local dates in the
  * reader's language and the timezone they are read in, "1 May 2026 – 31 May 2026 (Europe/Kyiv)".
  */
object UploadDates {

  /** A day in the reader's language (its medium form). */
  def day(d: LocalDate)(implicit messages: Messages): String =
    d.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(messages.lang.locale))

  /** The days from `first` to `last` (both included) in `zone`. */
  def range(first: LocalDate, last: LocalDate, zone: String)(implicit messages: Messages): String =
    messages("upload.dates.range", day(first), day(last), zone)

  /** A round's window: its days and timezone. */
  def window(w: UploadWindow)(implicit messages: Messages): String = range(w.firstDay, w.lastDay, w.zone.getId)

  /** A round's rule as its summary says it: its days, timezone and where they came from; or no rule. */
  def rule(w: Option[UploadWindow])(implicit messages: Messages): String =
    w.fold(messages("round.upload.summary.none"))(x => messages(s"round.upload.summary.${x.mode}", window(x)))
}
