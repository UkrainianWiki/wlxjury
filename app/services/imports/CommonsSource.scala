package services.imports

import controllers.Secured
import org.scalawiki.MwBot
import org.scalawiki.dto.Image
import org.scalawiki.dto.cmd.Action
import org.scalawiki.dto.cmd.query.list.ListArgs
import org.scalawiki.dto.cmd.query.prop.iiprop.{IiProp, IiPropArgs, Timestamp => IiTimestamp, User => IiUser}
import org.scalawiki.dto.cmd.query.prop.rvprop.{Content => RvContent, RvProp}
import org.scalawiki.dto.cmd.query.prop.{
  Categories,
  CategoryInfo,
  ClLimit,
  IiLimit,
  ImageInfo,
  Prop,
  PropArg,
  Revisions,
  RvPropArgs
}
import org.scalawiki.dto.cmd.query.{Generator, PageIdsParam, Query, QueryParam, RedirectsParam, TitlesParam}
import org.scalawiki.dto.{MwException, Namespace, Page}
import play.api.Logging
import play.api.libs.json.{JsObject, Json}

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.TimeoutException
import javax.inject.{Inject, Singleton}
import scala.concurrent.Await
import scala.concurrent.duration._
import scala.util.control.NonFatal
import scala.util.matching.Regex

/** Where a contest's files come from: the "source" field of the files page. */
sealed trait ImportSource {
  def title: String
}

object ImportSource {

  /** The category's files. */
  final case class Category(title: String) extends ImportSource

  /** The files that embed the template. */
  final case class Template(title: String) extends ImportSource

  /** The files used on the page, e.g. a list of winners: of a WLx contest, those in its
    * country categories only ([[ContestCountries]]), not the icons and logos it shows too.
    * A file the page names by an old title is the file it redirects to.
    */
  final case class PageFiles(title: String) extends ImportSource

  def apply(raw: String): ImportSource = {
    val source = WikiTitle.normalize(raw)
    val lower = source.toLowerCase
    if (lower.startsWith("category:")) Category(source)
    else if (lower.startsWith("template:")) Template(source)
    else PageFiles(source)
  }

  /** The titles of a pasted list, one per line, in whatever form they were pasted
    * ([[FileTitles]]), as Commons names them, without duplicates.
    */
  def titles(list: String): Seq[String] = FileTitles(list)
}

/** A files source's name as typed on the files page, without a namespace prefix (support
  * diagnostics plan, DG11): such a name is checked on Commons as a page and as a category before
  * an import is queued. A name with a namespace prefix (`Category:`, `Template:`, `Commons:`, …)
  * is read as before ([[ImportSource.apply]]).
  */
object SourceName {

  /** Commons' namespace names and aliases, lowercased, with spaces. */
  val Namespaces: Set[String] = Set(
    "media", "special", "talk", "user", "user talk", "commons", "commons talk", "project", "project talk",
    "com", "file", "file talk", "image", "image talk", "mediawiki", "mediawiki talk", "template",
    "template talk", "help", "help talk", "category", "category talk", "creator", "creator talk",
    "timedtext", "timedtext talk", "sequence", "sequence talk", "institution", "institution talk",
    "module", "module talk", "translations", "translations talk", "campaign", "campaign talk",
    "data", "data talk", "gallery", "gallery talk"
  )

  /** The namespace the title starts with, if any (lowercased). */
  def namespaceOf(title: String): Option[String] = {
    val colon = title.indexOf(':')
    if (colon <= 0) None
    else Some(title.take(colon).trim.replace('_', ' ').toLowerCase).filter(Namespaces)
  }

  /** Whether `source` names a page or category without a namespace prefix. */
  def prefixless(source: String): Boolean = {
    val name = source.trim
    name.nonEmpty && namespaceOf(name).isEmpty
  }

  /** The category of a prefix-less name. */
  def category(name: String): String = "Category:" + name.trim

  /** The title's page on Commons, for the admin to look at. */
  def commonsUrl(title: String): String =
    "https://commons.wikimedia.org/wiki/" +
      URLEncoder.encode(title.trim.replace(' ', '_'), StandardCharsets.UTF_8).replace("+",
        "%20")
}

/** What Commons has under a prefix-less name ([[SourceName]]): a page of that title, a
  * category `Category:<name>` (with members, or a category page), the category's file count, and,
  * only when both exist, the number of files the page shows (one request, at most
  * [[NameProbe.PageFilesCap]]: `pageFilesCapped` when it shows more).
  */
final case class NameProbe(
    page: Boolean,
    category: Boolean,
    categoryFiles: Long = 0L,
    pageFiles: Option[Int] = None,
    pageFilesCapped: Boolean = false
)

object NameProbe {

  /** The files of a page counted at most, one API request's worth. */
  val PageFilesCap = 500
}

/** One page of a source's files: their page ids, and the cursor of the next page (None:
  * this was the last).
  */
final case class FilePage(pageIds: Seq[Long], next: Option[JsObject])

/** One page of a source's files with their titles (page id, title), in the order Commons lists them, and
  * the cursor of the next page (None: this was the last).
  */
final case class FileTitlePage(files: Seq[(Long, String)], next: Option[JsObject])

/** Commons, one bounded request at a time: what a step of a
  * [[ImageImportHandler]] job fetches. Blocking: called on the job scheduler's fetch lane.
  */
trait CommonsSource {

  /** Files per [[files]] or [[filesByTitles]] call: 500 when the account the requests
    * use has `apihighlimits`, 50 without ([[CommonsLogin]]).
    */
  def maxIdsPerRequest: Int

  /** One page of at most `limit` files of the source, from `cursor` (`{}`: the first). */
  def listFiles(source: ImportSource, cursor: JsObject, limit: Int): FilePage

  /** [[listFiles]] with the files' titles, in Commons' order: a round's Commons category source (R6b) lists
    * its category's files as the lines of its version, which the round's fill then looks up by title.
    */
  def listFileTitles(source: ImportSource, cursor: JsObject, limit: Int): FileTitlePage

  /** The files (at most [[maxIdsPerRequest]]), with their image info and/or their page text. */
  def files(pageIds: Seq[Long], info: Boolean, text: Boolean): Seq[Page]

  /** Of the page ids (at most [[maxIdsPerRequest]]), those Commons has no page of: the API
    * answers them `missing`. [[files]] can't tell them from pages it couldn't parse.
    */
  def missingFiles(pageIds: Seq[Long]): Seq[Long]

  /** The files (at most [[maxIdsPerRequest]]) by title; a missing file comes back without an id.
    * A title that redirects (a renamed file's old one) is the file it redirects to.
    */
  def filesByTitles(titles: Seq[String], info: Boolean, text: Boolean): Seq[Page]

  /** Of the titles (at most [[maxIdsPerRequest]]), those Commons normalizes or redirects, each with the
    * title it ends at (the API's `normalized` and `redirects`): which asked title a file of
    * [[filesByTitles]] answers. A title that leads nowhere else is left out.
    */
  def titleTargets(titles: Seq[String]): Map[String, String]

  /** The number of files in the category, if it is one. */
  def categoryFileCount(category: String): Option[Long]

  /** What Commons has under a name without a namespace prefix ([[NameProbe]]): at most two
    * requests, both within `timeout` together. Throws when Commons can't be reached, times out,
    * or answers with an error: the files page then says it could not check the name (DG11).
    * `countPageFiles`: false when the counts aren't shown (the admin chose already), so the
    * page's files are not asked for (`pageFiles` None).
    */
  def probeName(name: String, timeout: FiniteDuration, countPageFiles: Boolean = true): NameProbe

  /** The categories of the files (at most [[maxIdsPerRequest]]), by page id; a file without
    * categories is left out.
    */
  def categories(pageIds: Seq[Long]): Map[Long, Seq[String]]

  /** The categories of the pages (at most [[maxIdsPerRequest]]), by title: of a category,
    * its parents. A page without categories is left out.
    */
  def categoriesByTitle(titles: Seq[String]): Map[String, Seq[String]]

  /** The original uploader of each file (the user of its oldest version), by page id: the
    * author of a file whose page names none ([[ImageText.withAuthors]]). A request per
    * [[CommonsSource.AuthorBatch]] files, with their whole upload history.
    */
  def originalUploaders(pageIds: Seq[Long]): Map[Long, String]

  /** When each file was first uploaded and by whom (its oldest version), by page id: only the files
    * Commons answered with their upload history ([[CommonsSource.FirstUploads.found]]). A file it
    * answered nothing for (deleted, a page the parser dropped, no image info) or whose batch failed is
    * left out, to be asked again later. A request (or more, for long histories) per
    * [[CommonsSource.AuthorBatch]] files; a failed batch is counted, not thrown, so that the others
    * still count.
    */
  def firstUploads(pageIds: Seq[Long]): CommonsSource.FirstUploads

  /** The user each photographer's credit template (`{{Yuriy Kvach}}` as a whole author)
    * links to on its page, by the template's name without its namespace, as the API names
    * it. A request per [[CommonsSource.AuthorBatch]] templates; a template that links to
    * nobody is left out.
    */
  def creditTemplateUsers(templates: Seq[String]): Map[String, String]
}

object CommonsSource {

  /** A file's oldest version on Commons: its time and its uploader (None: hidden or not given). */
  final case class FirstUpload(at: Option[Instant], uploader: Option[String])

  /** What a [[CommonsSource.firstUploads]] lookup got: of the `asked` files, those Commons answered
    * with their upload history, and how many of its batches failed (`reference`: the log line of the
    * first failure).
    */
  final case class FirstUploads(found: Map[Long, FirstUpload] = Map.empty, asked: Int = 0, batches: Int = 0,
      failedBatches: Int = 0, reference: Option[String] = None) {

    /** Every batch failed: nothing was learned. */
    def allFailed: Boolean = batches > 0 && failedBatches == batches

    /** Files asked that got no answer (not found, not parsed, no history, or a failed batch): left
      * unchecked for a later lookup.
      */
    def unanswered: Int = math.max(0, asked - found.size)
  }

  object FirstUploads {
    val empty: FirstUploads = FirstUploads()
  }

  /** Files or templates per request of [[CommonsSource.originalUploaders]] and
    * [[CommonsSource.creditTemplateUsers]], as scalawiki's `ImageQueryApi` asks for them:
    * a file's history (`iilimit=max`) or a template's text may be long.
    */
  val AuthorBatch = 50
}

/** [[CommonsSource]] over the API. A source's files are listed with a generator query
  * without props, one API page per call ([[MwApi.page]]), so its `continue` map is the
  * cursor of the next page; the files' details are fetched by page id, where `bot.run`
  * merges the pages that a `continue` splits (`rvcontinue`, `iicontinue`).
  *
  * The batch size comes from `login`, which checks before each step that the session
  * still allows it; a batch the API still refuses as too large (`toomanyvalues`) is
  * fetched again in batches of [[CommonsLogin.Limit]], and the next step checks again.
  */
@Singleton
class MwCommonsSource @Inject() (bot: MwBot, login: CommonsLogin) extends CommonsSource with Logging {

  import MwCommonsSource._

  def maxIdsPerRequest: Int = login.idsPerRequest

  def listFiles(source: ImportSource, cursor: JsObject, limit: Int): FilePage = {
    val (pages, next) = listPage(source, cursor, limit)
    FilePage(pages.flatMap(_.id).sorted, next)
  }

  def listFileTitles(source: ImportSource, cursor: JsObject, limit: Int): FileTitlePage = {
    val (pages, next) = listPage(source, cursor, limit)
    FileTitlePage(pages.flatMap(p => p.id.map(_ -> p.title)), next)
  }

  private def listPage(source: ImportSource, cursor: JsObject, limit: Int): (Seq[Page], Option[JsObject]) = {
    // an illegal title makes the API answer an error that scalawiki fails to read (`JsError.get`): refused here; a
    // category's counted without its prefix, as the round form and its job check it (R6b, WikiTitle.isLegalCategory)
    val legal = source match {
      case ImportSource.Category(t) => WikiTitle.isLegalCategory(t)
      case other                    => WikiTitle.isLegal(other.title)
    }
    if (!legal)
      throw MwException("invalidtitle", s"Not a title: ${Secured.logValue(source.title)}")
    val (module, generatorTitle, pageTitle) = source match {
      case ImportSource.Category(t)  => ("categorymembers", Some(t), None)
      case ImportSource.Template(t)  => ("embeddedin", Some(t), None)
      case ImportSource.PageFiles(t) => ("images", None, Some(t))
    }
    val generator = ListArgs.toDsl(module, generatorTitle, None, Set(Namespace.FILE), Some(limit.toString)).get
    val params: Seq[QueryParam[Any]] =
      pageTitle.toSeq.flatMap(t => Seq(TitlesParam(Seq(t)), RedirectsParam())) :+ Generator(generator)
    api.page(Action(Query(params: _*)), cursor)
  }

  def files(pageIds: Seq[Long], info: Boolean, text: Boolean): Seq[Page] =
    batch(pageIds)(ids => api.run(Query(PageIdsParam(ids), Prop(props(info, text): _*))))

  def missingFiles(pageIds: Seq[Long]): Seq[Long] =
    batch(pageIds)(api.missingPageIds)

  def filesByTitles(titles: Seq[String], info: Boolean, text: Boolean): Seq[Page] =
    batch(titles)(ts => api.run(Query(TitlesParam(ts), RedirectsParam(), Prop(props(info, text): _*))))

  def titleTargets(titles: Seq[String]): Map[String, String] =
    // a `|` would split the titles parameter; no title has one
    batch(titles.filterNot(_.contains('|')).distinct) { ts =>
      val params = Map("action" -> "query", "titles" -> ts.mkString("|"), "redirects" -> "", "format" -> "json",
        "formatversion" -> "2", "utf8" -> "")
      val json = api.withRetries(s"titleTargets of ${ts.size} titles") {
        val body = Await.result(bot.post(params), MwApi.RequestTimeout)
        if (!body.trim.startsWith("{")) throw new MwApi.RetryableException(s"not JSON: ${body.trim.take(200)}")
        val parsed = Json.parse(body).as[JsObject]
        (parsed \ "error" \ "code").asOpt[String].foreach(code => throw MwException(code, code))
        parsed
      }
      def steps(name: String): Map[String, String] = (json \ "query" \ name).asOpt[Seq[JsObject]].getOrElse(Nil)
        .flatMap(o => for (from <- (o \ "from").asOpt[String]; to <- (o \ "to").asOpt[String]) yield from -> to).toMap
      val step = steps("normalized") ++ steps("redirects")
      // normalized, then redirected (the API lists each hop); a loop ends after a few
      def end(title: String, left: Int): String = step.get(title).filter(_ => left > 0).fold(title)(end(_, left - 1))
      ts.map(t => t -> end(t, 5)).filter { case (t, target) => t != target }
    }.toMap

  /** One request of `values`. One the API refuses as too large for the session (it has
    * become anonymous) is fetched again [[CommonsLogin.Limit]] values per request, so the
    * step still succeeds, and the next step checks the session again.
    */
  private def batch[V, R](values: Seq[V])(request: Seq[V] => Seq[R]): Seq[R] =
    if (values.isEmpty) Nil
    else
      try request(values)
      catch {
        case e: MwException if e.code == TooManyValues && values.size > CommonsLogin.Limit =>
          login.invalidate()
          logger.warn(s"${bot.host}: ${values.size} values refused (${Secured.logValue(String.valueOf(e.info))}); fetching ${CommonsLogin.Limit} per request")
          values.grouped(CommonsLogin.Limit).flatMap(request).toSeq
      }

  def categories(pageIds: Seq[Long]): Map[Long, Seq[String]] =
    batch(pageIds)(ids => api.run(Query(PageIdsParam(ids), Prop(Categories(ClLimit("max"))))))
      .flatMap(page => page.id.filter(_ => page.categories.nonEmpty).map(_ -> page.categories))
      .toMap

  def categoriesByTitle(titles: Seq[String]): Map[String, Seq[String]] =
    batch(titles)(ts => api.run(Query(TitlesParam(ts), Prop(Categories(ClLimit("max"))))))
      .filter(_.categories.nonEmpty)
      .map(page => page.title -> page.categories)
      .toMap

  def originalUploaders(pageIds: Seq[Long]): Map[Long, String] =
    pageIds
      .grouped(CommonsSource.AuthorBatch)
      .flatMap(ids => api.run(Query(PageIdsParam(ids), Prop(ImageInfo(IiProp(IiUser), IiLimit("max"))))))
      // imageinfo lists the versions newest first; `bot.run` merges those an `iicontinue` splits
      .flatMap(page => page.id.zip(page.images.lastOption.flatMap(_.uploader).flatMap(_.login)))
      .toMap

  def firstUploads(pageIds: Seq[Long]): CommonsSource.FirstUploads = {
    val batches = pageIds.distinct.grouped(CommonsSource.AuthorBatch).toSeq
    val results = batches.map { ids =>
      try {
        val pages = api.run(Query(PageIdsParam(ids), Prop(ImageInfo(IiProp(IiTimestamp, IiUser), IiLimit("max")))))
        val asked = ids.toSet
        // imageinfo lists the versions newest first; `bot.run` merges those an `iicontinue` splits.
        // Only a file answered with its history counts: a missing page (scalawiki drops it), one it
        // couldn't parse, or one without image info is not "checked, unknown", only not answered.
        // Not detectable here (round editing parity plan, R3 checkpoint): scalawiki drops one part's
        // image info it can't parse and merges the rest without saying so, so a history whose oldest
        // part failed to parse would give a later version as the first upload
        Right(pages.flatMap(page =>
          for {
            id <- page.id.filter(asked)
            oldest <- page.images.lastOption
          } yield id -> CommonsSource.FirstUpload(oldest.date.map(_.toInstant), oldest.uploader.flatMap(_.login))).toMap)
      } catch {
        case NonFatal(e) =>
          val reference = Secured.newReference()
          // the API error's code only, never its text or the request: no titles, no user names. A
          // parse failure comes as an MwException whose "code" is the parser's message (with the body)
          val code = e match {
            case mw: MwException if MwCommonsSource.ApiCode.matches(String.valueOf(mw.code)) => mw.code
            case _: MwException                                                              => "unparsed"
            case other => other.getClass.getSimpleName
          }
          logger.warn(
            s"first_upload_lookup_failed files=${ids.size} code=${Secured.logValue(code)} ref=$reference")
          Left(reference)
      }
    }
    CommonsSource.FirstUploads(
      found = results.collect { case Right(found) => found }.flatten.toMap,
      asked = batches.map(_.size).sum,
      batches = batches.size,
      failedBatches = results.count(_.isLeft),
      reference = results.collectFirst { case Left(reference) => reference })
  }

  def creditTemplateUsers(templates: Seq[String]): Map[String, String] =
    templates
      .grouped(CommonsSource.AuthorBatch)
      .flatMap(ts => api.run(Query(TitlesParam(ts.map("Template:" + _)), Prop(Revisions(RvProp(RvContent))))))
      // a redirect's text links to its target, which is the user's page all the same
      .flatMap(page => page.text.flatMap(Image.userIn).map(page.title.stripPrefix("Template:") -> _))
      .toMap

  def categoryFileCount(category: String): Option[Long] =
    if (!category.toLowerCase.startsWith("category:")) None
    else api.run(Query(TitlesParam(Seq(category)), Prop(CategoryInfo))).headOption.flatMap(_.categoryInfo.map(_.files))

  def probeName(name: String, timeout: FiniteDuration, countPageFiles: Boolean = true): NameProbe = {
    val title = name.trim
    // a `|` would split the titles parameter; no title has one
    if (title.isEmpty || title.contains('|')) NameProbe(page = false, category = false)
    else {
      val deadline = timeout.fromNow
      def query(params: (String, String)*): JsObject = {
        val left = deadline.timeLeft
        if (left <= Duration.Zero) throw new TimeoutException(s"name check over $timeout")
        val body = Await.result(
          bot.post((params ++ Seq("action" -> "query", "format" -> "json",
            "formatversion" -> "2", "utf8" -> "")).toMap),
          left)
        val json = Json.parse(body).as[JsObject]
        (json \ "error" \ "code").asOpt[String].foreach(code => throw MwException(code, code))
        json
      }
      def present(p: JsObject) = !p.keys.contains("missing") && !p.keys.contains("invalid")
      val categoryTitle = SourceName.category(title)
      val pages =
        (query("titles" -> s"$title|$categoryTitle", "prop" -> "categoryinfo", "redirects" -> "") \ "query" \ "pages")
          .asOpt[Seq[JsObject]].getOrElse(Nil)
      val (categories, others) = pages.partition(p => (p \ "ns").asOpt[Int].contains(Namespace.CATEGORY))
      val categoryFiles = categories.flatMap(p => (p \ "categoryinfo" \ "files").asOpt[Long]).headOption.getOrElse(0L)
      // a category with members but no page of its own is a category all the same
      val category = categories.exists(p => present(p) || (p \ "categoryinfo" \ "size").asOpt[Long].exists(_ > 0))
      val page = others.exists(present)
      if (!(page && category) || !countPageFiles) NameProbe(page, category, categoryFiles)
      else {
        val shown = query("titles" -> title, "prop" -> "images", "redirects" -> "",
          "imlimit" -> NameProbe.PageFilesCap.toString)
        val files = (shown \ "query" \ "pages").asOpt[Seq[JsObject]].getOrElse(Nil)
          .flatMap(p => (p \ "images").asOpt[Seq[JsObject]].getOrElse(Nil)).size
        NameProbe(page, category, categoryFiles, Some(files), pageFilesCapped = (shown \ "continue").isDefined)
      }
    }
  }

  private def props(info: Boolean, text: Boolean): Seq[PropArg] =
    Option.when(info)(ImageInfo(IiProp(IiPropArgs.byNames(ImageInfoProps): _*))).toSeq ++
      Option.when(text)(Revisions(RvProp(RvPropArgs.byNames(TextProps): _*)))

  private lazy val api = new MwApi(bot, retryDelay)

  /** The wait before the first retry of a failed request; it doubles with each. */
  protected def retryDelay: FiniteDuration = MwApi.RetryDelay
}

object MwCommonsSource {
  val ImageInfoProps: Seq[String] = Seq("timestamp", "user", "size", "url", "mime", "mediatype")
  val TextProps: Seq[String] = Seq("content", "timestamp", "user", "comment")

  /** The API's error for more values than the session may send in one parameter. */
  val TooManyValues = "toomanyvalues"

  /** What an API error code looks like (`maxlag`, `internal_api_error_DBQueryError`): logged as is. */
  val ApiCode: Regex = "[A-Za-z0-9_-]{1,64}".r
}
