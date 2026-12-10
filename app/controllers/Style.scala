package controllers

import play.api.http.SessionConfiguration
import play.api.libs.typedmap.TypedKey
import play.api.mvc.{Cookie, RequestHeader, Result}

import java.util.Locale
import javax.inject.Inject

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
  case object Codex  extends Style("codex")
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

  /** The request's colour set, from its cookie. */
  def of(request: RequestHeader): Style = parse(request.cookies.get(CookieName).map(_.value))

  /** The choice that clears the user's own (POST `/style`): "As the contest". */
  val AsContest = "contest"

  /** A choice as POST `/style` takes it, exactly: [[AsContest]] (none of its own) or one of the
    * three values; anything else is not a choice.
    */
  def choice(value: String): Option[Option[Style]] =
    if (value == AsContest) Some(None) else find(value).map(Option(_))

  /** The set of a contest of this type (D1): `wle` Spring, `wlm` Autumn, any other type or none
    * Codex. The code is scalawiki's (`series.contest_type`, `SeriesIdentity.typeOf`).
    */
  def ofContestType(code: Option[String]): Style =
    code.map(_.trim.toLowerCase(Locale.ROOT)) match {
      case Some("wle") => Spring
      case Some("wlm") => Autumn
      case _           => Codex
    }

  /** A page's set ([[PageStyle]]), on the request: put there by `Secured`'s page builders, or by
    * code before them that fixes it.
    */
  val Page: TypedKey[PageStyle] = TypedKey("wlxPageStyle")

  /** The set a signed-in page GET showed, on its result: [[modules.StyleCookieFilter]] writes the
    * cookie if the request's differs.
    */
  val Shown: TypedKey[Style] = TypedKey("wlxStyleShown")

  /** The page's set: the request's [[PageStyle]] if it has one and its set is read (a signed-in
    * page, an invitation), else the cookie's (a signed-out page; a request sent by script, whose
    * contest's set the builders don't read). Never reads the database: a template calls it.
    */
  def forPage(request: RequestHeader): Style = request.attrs.get(Page).flatMap(_.read).getOrElse(of(request))
}

/** The colour set of one request's page ([[Style.Page]]): the user's own choice if any, else the
  * set of the contest the page runs in (`contestStyle`, a database read: [[services.ContestStyles]]),
  * else, with no contest, [[Style.Default]]. An action that moves to its resource's contest
  * (`Secured.switchingContest`) moves it too ([[moveTo]]), so that a link into another contest shows
  * that contest's set. The contest's set is read only by [[resolve]], which the builders call before the action of any
  * request not sent by script; [[read]] never reads, so that a template (through [[Style.forPage]]) can't run the read:
  * a request sent by script that renders a page anyway shows the cookie's set. [[moveTo]] reads again at once if the
  * set was read before.
  */
final class PageStyle private (choice: Option[Style], contestStyle: Long => Style, initialContest: Option[Long]) {
  private var contestId: Option[Long] = initialContest
  // the user's own choice needs no read
  private var resolved: Option[Style] = choice

  /** The set, if it is known: the user's choice, or the contest's once [[resolve]] read it. */
  def read: Option[Style] = synchronized(resolved)

  /** Reads the set now, if it wasn't yet, and returns it. */
  def resolve(): Style = synchronized {
    resolved.getOrElse {
      val set = contestId.fold(Style.Default)(contestStyle)
      resolved = Some(set)
      set
    }
  }

  /** The page runs in `contest` instead; a fixed set or the user's own choice stays. */
  def moveTo(contest: Option[Long]): Unit = synchronized {
    if (choice.isEmpty && contest != contestId) {
      val wasRead = resolved.isDefined
      contestId = contest
      resolved = None
      if (wasRead) resolve(): Unit
    }
  }
}

object PageStyle {

  /** The user's choice (a value of `users.style`: only [[Style.find]]'s), else the contest's. */
  def apply(choice: Option[String], contestId: Option[Long], contestStyle: Long => Style): PageStyle =
    new PageStyle(choice.flatMap(Style.find), contestStyle, contestId)

  /** One set, whatever the contest (an invitation's contest's, read already). */
  def fixed(style: Style): PageStyle = new PageStyle(Some(style), _ => style, None)
}

/** Sets the [[Style.CookieName]] cookie: HttpOnly, `SameSite=Lax`, `Secure` when the session cookie
  * is (`play.http.session.secure`), path `/`, kept for a year (renewed whenever it is set): as
  * [[ThemeCookies]], but HttpOnly (secure-coding §6: no script needs it).
  */
class StyleCookies @Inject() (session: SessionConfiguration) {

  def cookie(style: Style): Cookie =
    Cookie(
      Style.CookieName,
      style.value,
      maxAge = Some(ThemeCookies.MaxAge.toSeconds.toInt),
      path = "/",
      secure = session.secure,
      httpOnly = true,
      sameSite = Some(Cookie.SameSite.Lax)
    )

  /** `result` with the cookie of `shown`, unless the request's cookie holds that value already. */
  def update(request: RequestHeader, result: Result, shown: Style): Result =
    if (request.cookies.get(Style.CookieName).exists(_.value == shown.value)) result
    else result.withCookies(cookie(shown))
}
