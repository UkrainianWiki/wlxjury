package views

import ua.org.wikimedia.wlx.jury.ScreenProfile

/** What a juror's own gallery gives `screen-profile.js` to report the account's coarse screen profile with
  * ([[ScreenProfile]], the own-gallery plan §3.5): the stored one, which the script compares with the screen's and
  * reports only when it differs.
  *
  * @param stored the account's stored profile; None if it has reported none
  */
final case class ScreenProfileReport(stored: Option[ScreenProfile])
