package views

import controllers.RoundsFilter
import db.scalikejdbc.Round

import scala.language.implicitConversions

/** A page's title for `main` and `mainAdmin`: the message key of the page's name, which the navbar's Pages button
  * shows, and the browser's title where it says more than that name, as text (a round's page with its header,
  * "Matching files: round 3", [[controllers.RoundHeader.pageTitle]]). Without one the browser's title is the name.
  * Never a user's text alone: the name is a key, the browser's title composed from one. `round`: the round of a page
  * with its header (a round's tabs, a preview: [[controllers.RoundHeader.title]]), whose statistics the navbar's Pages
  * menu opens (navbar.scala.html `pageRound`), and `filter`, the header's Rounds page filter, which that link carries
  * where the page has no bar of rounds (a preview); in the title because `main` has no parameter to spare (Twirl's 22).
  */
final case class PageTitle(name: String, browser: Option[String] = None, round: Option[Round] = None,
    filter: RoundsFilter = RoundsFilter.Default)

object PageTitle {

  /** A plain key is a page's name and its browser's title: `@main("users", …)`. In the companion, so that a call
    * site needs no import; written as an `implicit def` with the language import, which Scala 3 also takes.
    */
  implicit def fromKey(key: String): PageTitle = PageTitle(key)
}
