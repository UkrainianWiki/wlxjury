package controllers

import db.scalikejdbc.Round
import play.api.mvc.{AnyContent, Request, RequestHeader}

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** The page that opened one of a round's own pages (the round form, the source edit and its preview; a juror's
  * Pause/Resume; the round header's buttons), where its Back, Cancel and a success with a message go back to (the round
  * flow plan, docs/plans/2026-12-02-round-flow-navigation.md, decision D1). Named by a fixed word, never a URL, so that
  * a link can't send the browser elsewhere: carried as the `from` query parameter of the links into a page, and through
  * its forms as a hidden field. An unknown word is none: the page's own default. The jury's changes (Add juror,
  * Reassign, the jurors per file) take no origin since they are previewed on "Jurors and voting" and land there.
  * Disqualified files, now Matching files' Disqualified tab (design D, step 4), takes no origin. A value that no link
  * writes any more stays one of [[RoundOrigin.values]]: a bookmark may still carry it.
  *
  * The Rounds page's filter ([[RoundsFilter]], decision D3) goes along with it, as query parameters or hidden fields,
  * and comes back on the way back ([[RoundOrigin.Back]]): the review page, Matching files, takes it whole, its Status
  * too, since its own tabs of files are `tab` (design D, step 4), as the header's Matching files tab does.
  */
sealed abstract class RoundOrigin(val name: String, val backKey: String)

object RoundOrigin {

  /** The query parameter and the hidden field. */
  val Field = "from"

  /** The Rounds page. */
  case object Rounds extends RoundOrigin("rounds", "round.back.rounds")
  /** The round's statistics ([[RoundController.roundStat]]). */
  case object Stat extends RoundOrigin("stat", "round.juror.add.back")
  /** Round info ([[RoundInfoController.page]]). */
  case object Info extends RoundOrigin("info", "round.back.info")
  /** The round's review page, Matching files ([[RoundReviewController.files]]). */
  case object Review extends RoundOrigin("review", "round.back.review")
  /** The round form ([[RoundController.editRound]]). */
  case object Form extends RoundOrigin("form", "round.back.form")
  /** "Jurors and voting" ([[RoundReviewController.jurors]]): its table's Pause/Resume, and its rating's link to the
    * round form.
    */
  case object Jurors extends RoundOrigin("jurors", "round.back.jurors")

  val values: Seq[RoundOrigin] = Seq(Rounds, Stat, Info, Review, Form, Jurors)

  /** One of the names, else none. */
  def parse(value: Option[String]): Option[RoundOrigin] = value.flatMap(v => values.find(_.name == v))

  /** `sourceEditNote`'s id prefix (`round-form`, `round-info`, `round-review`): the page it is on. */
  def ofIdPrefix(idPrefix: String): Option[RoundOrigin] = parse(Some(idPrefix.stripPrefix("round-")))

  /** The request's origin: its query's, else a posted field's (a form posted from the page). */
  def of(request: RequestHeader): Option[RoundOrigin] =
    parse(request.getQueryString(Field).orElse(posted(request, Field)))

  /** The Rounds page's filter the request carries: a posted field's, else its query's. */
  def filterOf(request: RequestHeader): RoundsFilter =
    RoundsFilter.of(name => posted(request, name).orElse(request.getQueryString(name)))

  /** Where the request's page goes back to. */
  def back(request: RequestHeader): Back = Back(of(request), filterOf(request))

  /** The origin's page of the round (`roundId`; none, a new round: the Rounds page), with the filter; the review
    * page's (Matching files) too, its Status included.
    */
  def url(origin: RoundOrigin, contestId: Long, roundId: Option[Long], filter: RoundsFilter): String =
    (origin, roundId) match {
      case (Stat, Some(id))   => filter.addTo(routes.RoundController.roundStat(id).url)
      case (Info, Some(id))   => filter.addTo(routes.RoundInfoController.page(id).url)
      case (Review, Some(id)) => filter.addTo(routes.RoundReviewController.files(id).url)
      case (Form, Some(id))   => filter.addTo(routes.RoundController.editRound(Some(id), contestId).url)
      case (Jurors, Some(id)) => filter.addTo(routes.RoundReviewController.jurors(id).url)
      case _                  => filter.addTo(routes.RoundController.rounds(Some(contestId)).url)
    }

  def url(origin: RoundOrigin, round: Round, filter: RoundsFilter): String = url(origin, round.contestId, round.id, filter)

  /** The hidden field by which the round header's buttons on Matching files post the tab they were pressed on
    * (`round/menu`, [[RoundHeader.tab]]).
    */
  val TabField = "tab"

  /** The hidden field by which they post, on the lines tab, the list version its address named ([[RoundHeader.version]]). */
  val VersionField = "version"

  /** Where a round header's button (Start or Stop, root's release and abandon) lands, done or refused: the page that
    * posted it (`origin`), with the filter; on Matching files the tab it was pressed on (`tab`), if it is one of
    * [[RoundReviewController.PageTabs]], else the page's first (an unknown word or a URL is ignored, never echoed), and
    * on its lines tab the version its address named (`version`, a number; the tab checks it again; none on the
    * unversioned tab, which means the round's current list before and after the button). Every other page ignores a
    * posted tab and version. The one rule of the header's landings.
    */
  def landing(origin: RoundOrigin, round: Round, tab: Option[String], filter: RoundsFilter,
      version: Option[Long] = None): String =
    (origin, tab.filter(RoundReviewController.PageTabs.contains)) match {
      case (Review, Some(t)) =>
        filter.addTo(routes.RoundReviewController.files(round.getId, t,
          version = version.filter(_ => t == RoundReviewController.LinesTab)).url)
      case _ => url(origin, round, filter)
    }

  /** [[landing]] of a header button's request: its origin's page, the posted tab and version, and the filter. */
  def landing(origin: RoundOrigin, round: Round, request: RequestHeader): String =
    landing(origin, round, posted(request, TabField), filterOf(request),
      posted(request, VersionField).flatMap(_.toLongOption).filter(_ > 0))

  /** A link from page `here` to another of the round's pages (`url`): `from` naming `here`, and the filter. */
  def link(url: String, here: RoundOrigin, filter: RoundsFilter): String =
    beforeFragment(url)(path => filter.addTo(withParam(path, here)))

  /** The hidden fields of a form on page `here` that posts to another of the round's pages' actions. */
  def fields(here: RoundOrigin, filter: RoundsFilter): Seq[(String, String)] = (Field -> here.name) +: filter.params

  private def withParam(url: String, origin: RoundOrigin): String =
    url + (if (url.contains('?')) "&" else "?") + Field + "=" + URLEncoder.encode(origin.name, StandardCharsets.UTF_8)

  /** `f` of the URL's path and query, its fragment (`#...`) kept at the end. */
  private def beforeFragment(url: String)(f: String => String): String = {
    val (path, fragment) = url.span(_ != '#')
    f(path) + fragment
  }

  /** A posted form field (URL-encoded or multipart), if the request has a body. */
  private def posted(request: RequestHeader, name: String): Option[String] = request match {
    case r: Request[_] =>
      r.body match {
        case body: AnyContent =>
          body.asFormUrlEncoded.flatMap(_.get(name)).flatMap(_.headOption)
            .orElse(body.asMultipartFormData.flatMap(_.dataParts.get(name)).flatMap(_.headOption))
        case _ => None
      }
    case _ => None
  }

  /** Where a round's page goes back to: the page that opened it (`from`; none, the page's default) and the Rounds
    * page's filter.
    */
  final case class Back(from: Option[RoundOrigin], filter: RoundsFilter) {

    /** Without `page` as its origin (a page is never its own way back). */
    def without(page: RoundOrigin): Back = copy(from = from.filterNot(_ == page))

    /** The origin, else the page's `default`. */
    def to(default: RoundOrigin): RoundOrigin = from.getOrElse(default)

    /** Back's (or Cancel's, or a success's) URL. */
    def url(round: Round, default: RoundOrigin): String = RoundOrigin.url(to(default), round, filter)

    def url(contestId: Long, roundId: Option[Long], default: RoundOrigin): String =
      RoundOrigin.url(to(default), contestId, roundId, filter)

    /** The Back link's text: it names the page. */
    def key(default: RoundOrigin): String = to(default).backKey

    /** The hidden fields that keep it through a form of the page (posted, or a GET form of the page itself). */
    def fields: Seq[(String, String)] = from.map(o => Field -> o.name).toSeq ++ filter.params

    /** `url` (the page's own, a form's action) keeping it. */
    def addTo(url: String): String = beforeFragment(url)(path => filter.addTo(from.fold(path)(withParam(path, _))))
  }
}
