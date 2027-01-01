package controllers

import play.api.i18n.Messages

import java.util.Locale

/** The colour set a page shows (docs/plans/2026-12-10-contest-themes.md): Wikimedia Codex, the
  * look the app always had, or Spring or Autumn, which override Codex's progressive tokens
  * (theme.css). Apart from the colour mode, [[Theme]] (light, dark, auto): a set has a light and
  * a dark version, and either goes with any mode.
  *
  * A signed-in page's set is the user's own choice (`users.style`, V126; POST `/style`), else the
  * default of the contest the page runs in ([[Style.ofContestType]]: WLE Spring, WLM Autumn, any
  * other Codex), else, with no contest (root without one), Codex: a [[PageStyle]], which `Secured`'s
  * page builders put on the request. A signed-out page has none: it shows the [[Style.CookieName]]
  * cookie's set, the one this browser last showed signed in, which [[modules.StyleCookieFilter]]
  * writes; no cookie, or any other value, is [[Style.Default]], Codex. An invitation page shows its
  * contest's default instead (`LoginController.invitation`). layout.scala.html renders
  * `data-wlx-style` on `<html>` for Spring and Autumn, nothing for Codex; only these fixed strings
  * are ever written into a page, never the cookie's or the column's text (secure-coding §6).
  */
sealed abstract class Style(val value: String)

object Style {
  case object Codex extends Style("codex")
  case object Spring extends Style("spring")
  case object Autumn extends Style("autumn")

  val All: Seq[Style] = Seq(Codex, Spring, Autumn)

  /** HttpOnly: no script reads or writes it. The server only reads it, to pick a signed-out page's
    * colours, never for authorisation.
    */
  val CookieName = "style"

  /** Today's look, for no cookie and any other value. */
  val Default: Style = Codex

  /** One of the three values, exactly (no trimming, no case folding), else none. */
  def find(value: String): Option[Style] = All.find(_.value == value)

  /** One of the three values, else [[Default]]. */
  def parse(value: String): Style = find(value).getOrElse(Default)

  def parse(value: Option[String]): Style = value.fold(Default)(parse)

  /** The choice that clears the user's own (POST `/style`): "As the contest". */
  val AsContest = "contest"

  /** A choice as POST `/style` takes it, exactly: [[AsContest]] (none of its own) or one of the
    * three values; anything else is not a choice.
    */
  def choice(value: String): Option[Option[Style]] =
    if (value == AsContest) Some(None) else find(value).map(Option(_))

  /** The Colours choices in the order offered (the Appearance menu, the profile): "As the contest" (none of the user's
    * own), then the three sets.
    */
  val Choices: Seq[Option[Style]] = None +: All.map(Some(_))

  /** A choice's form value (POST `/style`, the profile): [[AsContest]] or the set's. */
  def choiceValue(choice: Option[Style]): String = choice.fold(AsContest)(_.value)

  /** A choice's name as the menu and the profile show it (docs/plans/2026-12-10-contest-themes.md, "The messages"): a
    * set's own; "As the contest (Autumn)" with the set the contest gives, "As the contest" where that isn't known.
    * Only message keys of the fixed values: no stored or sent text.
    */
  def label(choice: Option[Style], contestSet: Option[Style])(implicit messages: Messages): String =
    choice match {
      case Some(set) => messages("style." + set.value)
      case None      =>
        contestSet.fold(messages("style.contest.plain"))(set => messages("style.contest", messages("style." + set.value)))
    }

  /** The set of a contest of this type (D1): `wle` Spring, `wlm` Autumn, any other type or none
    * Codex. The code is scalawiki's (`series.contest_type`, `SeriesIdentity.typeOf`).
    */
  def ofContestType(code: Option[String]): Style =
    code.map(_.trim.toLowerCase(Locale.ROOT)) match {
      case Some("wle") => Spring
      case Some("wlm") => Autumn
      case _           => Codex
    }
}
