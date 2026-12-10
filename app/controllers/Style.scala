package controllers

import play.api.mvc.RequestHeader

/** The colour set a page shows (docs/plans/2026-12-10-contest-themes.md): Wikimedia Codex, the
  * look the app always had, or Spring or Autumn, which override Codex's progressive tokens
  * (theme.css). Apart from the colour mode, [[Theme]] (light, dark, auto): a set has a light and
  * a dark version, and either goes with any mode.
  *
  * Read from the [[Style.CookieName]] cookie only (step 2 of the plan: a tester sets it; the
  * user's choice and the contest's default come later). No cookie, or any other value, is
  * [[Style.Default]], Codex. layout.scala.html renders `data-wlx-style` on `<html>` for Spring and
  * Autumn, nothing for Codex; only these fixed strings are ever written into a page, never the
  * cookie's text (secure-coding §6).
  */
sealed abstract class Style(val value: String)

object Style {
  case object Codex  extends Style("codex")
  case object Spring extends Style("spring")
  case object Autumn extends Style("autumn")

  val All: Seq[Style] = Seq(Codex, Spring, Autumn)

  /** The server only reads it, to pick the page's colours, never for authorisation. */
  val CookieName = "style"

  /** Today's look, for no cookie and any other value. */
  val Default: Style = Codex

  /** One of the three values, exactly (no trimming, no case folding), else none. */
  def find(value: String): Option[Style] = All.find(_.value == value)

  /** One of the three values, else [[Default]]. */
  def parse(value: String): Style = find(value).getOrElse(Default)

  def parse(value: Option[String]): Style = value.fold(Default)(parse)

  /** The request's colour set, from its cookie. */
  def of(request: RequestHeader): Style = parse(request.cookies.get(CookieName).map(_.value))
}
