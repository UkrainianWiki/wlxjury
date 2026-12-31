package controllers

import play.api.http.SessionConfiguration
import play.api.libs.typedmap.TypedKey
import play.api.mvc.{Cookie, RequestHeader, Result}

import javax.inject.Inject

/** The colour set of one request's page ([[PageStyle.Page]]): the user's own choice if any, else the
  * set of the contest the page runs in (`contestStyle`, a database read: [[services.ContestStyles]]),
  * else, with no contest, [[Style.Default]]. An action that moves to its resource's contest
  * (`Secured.switchingContest`) moves it too ([[moveTo]]), so that a link into another contest shows
  * that contest's set. The contest's set is read only by [[resolve]], which the builders call before the action of any
  * request not sent by script, also for a user with a choice of their own: the Appearance menu's "As the contest (…)"
  * names it ([[contestSet]]). [[read]] and [[contestSet]] never read, so that a template (through [[PageStyle.forPage]])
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

  /** The request's colour set, from its cookie. */
  def of(request: RequestHeader): Style = Style.parse(request.cookies.get(Style.CookieName).map(_.value))

  /** The set "As the contest" gives the request's page (the class's `contestSet`), if the builders read it: none on a
    * page without one (an error page, a request sent by script), whose menu then names no set.
    */
  def contestSet(request: RequestHeader): Option[Style] = request.attrs.get(Page).flatMap(_.contestSet)

  /** A page's set ([[PageStyle]]), on the request: put there by `SecuredController`'s builders, or by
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
