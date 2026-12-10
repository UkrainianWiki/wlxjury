package controllers

import play.api.http.SessionConfiguration
import play.api.i18n.Messages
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

  /** The Colours choices in the order offered (the Appearance menu, the profile): "As the contest" (none of the user's
    * own), then the three sets.
    */
  val Choices: Seq[Option[Style]] = None +: All.map(Some(_))

  /** A choice's form value (POST `/style`, the profile): [[AsContest]] or the set's. */
  def choiceValue(choice: Option[Style]): String = choice.fold(AsContest)(_.value)

  /** The set "As the contest" gives the request's page ([[PageStyle.contestSet]]), if the builders read it: none on a
    * page without one (an error page, a request sent by script), whose menu then names no set.
    */
  def contestSet(request: RequestHeader): Option[Style] = request.attrs.get(Page).flatMap(_.contestSet)

  /** A choice's name as the menu and the profile show it (docs/plans/2026-12-10-contest-themes.md, "The messages"): a
    * set's own; "As the contest (Autumn)" with the set the contest gives, "As the contest" where that isn't known.
    * Only message keys of the fixed values: no stored or sent text.
    */
  def label(choice: Option[Style], contestSet: Option[Style])(implicit messages: Messages): String =
    choice match {
      case Some(set) => messages("style." + set.value)
      case None =>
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
  * request not sent by script, also for a user with a choice of their own: the Appearance menu's "As the contest (…)"
  * names it ([[contestSet]]). [[read]] and [[contestSet]] never read, so that a template (through [[Style.forPage]])
  * can't run the read: a request sent by script that renders a page anyway shows the cookie's set. [[moveTo]] reads
  * again at once if the set was read before.
  */
final class PageStyle private (choice: Option[Style], contestStyle: Long => Style, initialContest: Option[Long],
                               fixed: Option[Style]) {
  private var contestId: Option[Long] = initialContest
  // the contest's set once read (a fixed set's own)
  private var contestRead: Option[Style] = fixed

  /** The set, if it is known: the user's choice, else the contest's once [[resolve]] read it. */
  def read: Option[Style] = synchronized(choice.orElse(contestRead))

  /** The set "As the contest" gives this page, once [[resolve]] read it: the contest's, Codex without one. */
  def contestSet: Option[Style] = synchronized(contestRead)

  /** Reads the contest's set now, if it wasn't yet, and returns the page's set. */
  def resolve(): Style = synchronized {
    val contest = readContest()
    choice.getOrElse(contest)
  }

  private def readContest(): Style =
    contestRead.getOrElse {
      val set = contestId.fold(Style.Default)(contestStyle)
      contestRead = Some(set)
      set
    }

  /** The page runs in `contest` instead; a fixed set stays, and so does the user's own choice, which only the
    * contest's set beside it follows.
    */
  def moveTo(contest: Option[Long]): Unit = synchronized {
    if (fixed.isEmpty && contest != contestId) {
      val wasRead = contestRead.isDefined
      contestId = contest
      contestRead = None
      if (wasRead) readContest(): Unit
    }
  }
}

object PageStyle {

  /** The user's choice (a value of `users.style`: only [[Style.find]]'s), else the contest's. */
  def apply(choice: Option[String], contestId: Option[Long], contestStyle: Long => Style): PageStyle =
    new PageStyle(choice.flatMap(Style.find), contestStyle, contestId, None)

  /** One set, whatever the contest (an invitation's contest's, read already). */
  def fixed(style: Style): PageStyle = new PageStyle(None, _ => style, None, Some(style))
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
