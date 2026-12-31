package testkit

import controllers.Global
import org.apache.pekko.http.scaladsl.model.{ContentTypes, HttpEntity, HttpResponse, Uri}
import org.scalawiki.MwBot
import org.scalawiki.dto.{Page, Site}
import org.scalawiki.http.HttpClient
import org.scalawiki.wlx.dto.{Contest, Monument}
import play.api.Logger
import play.api.libs.json.{JsObject, Json}
import services.imports.{
  CommonsLogin,
  CommonsSource,
  FilePage,
  FileTitlePage,
  ImportSource,
  MonumentListSource,
  NameProbe
}
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages

import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{ExecutionContext, Future}

/** The tests' live Wikimedia: refused unless a flag of testing practices §5.3 allows it.
  *
  * A test that relies on the live Wikimedia passes or fails for reasons nobody controls (the maintainer,
  * 2026-12-20). So a test app's sources ([[SharedWikimedia]]'s keyed ones, on the shared app and on the
  * apps of their own) answer from the fakes of the example that owns the key asked, and for a key no example owns
  * they refuse ([[RefusingCommonsSource]],
  * [[RefusingMonumentListSource]], [[refusingCategoryFiles]]); scalawiki's bots of the test JVM (commons and
  * uk.wikipedia, `MwBot.cache`: [[controllers.Global.commons]], the app's `MwBot`, scalawiki's own default
  * calls) refuse every request ([[RefusingHttpClient]]), and so do a test app's thumbnail downloads from
  * Wikimedia ([[services.NoLiveThumbnails]]). Each refusal throws [[Refused]] (a bot's: the API error
  * `live-wikimedia-refused`, which scalawiki and `MwApi` turn into an `MwException` at once, without a retry)
  * and is recorded: an example that caught one fails at its end ([[checked]]), so that a refusal turned into an
  * error page or a job's error isn't hidden.
  *
  * Live only under `-Dintegration=true` or `-Ddocker.tests=true` ([[Flags]]): JVM-wide, for the whole run while
  * the flag is set (the flagged runs carry only §5.3's live specs); the bots are anonymous there as everywhere
  * (§5.1).
  *
  * Parallel runs: the record is kept by example scope ([[RefusalRecord]]), not JVM-wide: a refusal on an example's
  * own thread fails that example only; one on a thread outside any scope (Play's dispatchers, a job's executor)
  * fails every example open at the moment, and says that one running at the same time may have caused it. An
  * example that expects a refusal takes it in [[expecting]], so that no other sees it. [[SharedWikimedia]]'s
  * fakes are by example too, keyed by what is asked.
  */
object LiveWikimedia {

  private val logger = Logger("testkit.LiveWikimedia")

  /** The system properties that allow the live Wikimedia (testing practices §5.3). */
  val Flags: Seq[String] = Seq("integration", "docker.tests")

  /** Whether `props` (a system property's value by name) set a flag of [[Flags]]. */
  def allowedBy(props: String => Option[String]): Boolean = Flags.exists(flag => props(flag).contains("true"))

  /** Whether this JVM runs with a flag of [[Flags]]: read at each call. */
  def allowed: Boolean = allowedBy(sys.props.get)

  /** What a refusal says: the source and the call, and what to do. */
  def message(source: String, call: String): String =
    s"live Wikimedia reached without a fake: $source.$call: set SharedWikimedia fakes or Fakes.offline (testing §5.3)"

  /** A source's refusal: `source` (Commons, the monument lists, the category files) and `call`. */
  final class Refused(val source: String, val call: String) extends IllegalStateException(message(source, call))

  /** The refusals a scope's failure names: the first ones; the rest are counted. */
  val Kept = 100

  /** The refusals, by example scope ([[RefusalRecord]]): each a call, `source.call`. */
  private val byScope = new RefusalRecord[String](Kept)

  private def record(source: String, call: String): Unit = {
    byScope.record(s"$source.$call")
    logger.error(message(source, call))
  }

  /** Records the refusal of `source`'s `call`, to be thrown or failed with. */
  def refusal(source: String, call: String): Refused = {
    record(source, call)
    new Refused(source, call)
  }

  /** Records and throws the refusal of `source`'s `call`. */
  def refuse(source: String, call: String): Nothing = throw refusal(source, call)

  /** The refusals recorded in this JVM, in a scope or not. */
  def recorded: Long = byScope.recorded

  /** `body`, an example's scope (the bases' `around`; `testDbApp`, `testDbAppFaking`, `testDbAppWith`, a config's
    * `testDbApp`, an `OwnDbApp`'s call, `readApp`, `ProductionFilters`' apps): fails once `body` returns if a call was
    * refused while it ran, on its own thread or on one outside any scope ([[RefusalRecord]]), whose code caught the
    * refusal. A cleanup inside `body` (a truncate) keeps them.
    */
  def checked[T](body: => T): T = {
    val (result, seen) = byScope.checked(body)
    if (!seen.isEmpty) {
      val calls = seen.first.map(_.what)
      throw new IllegalStateException(
        s"live Wikimedia reached without a fake (${seen.total} calls refused and caught: " +
          s"${calls.distinct.mkString(", ")}${seen.outsideNote}): set SharedWikimedia fakes or Fakes.offline " +
          "(testing §5.3)")
    }
    result
  }

  /** `body`, whose refusals the example expects (provokes on purpose, on its own thread): its result, and the calls
    * refused in it, in order, which no scope around it sees.
    */
  def expecting[T](body: => T): (T, Seq[String]) = {
    val (result, seen) = byScope.expecting(body)
    (result, seen.first.map(_.what))
  }

  /** Commons without a fake: every call refused. Its batch size is the anonymous one, which asks nothing. */
  object RefusingCommonsSource extends CommonsSource {
    private def no(call: String): Nothing = refuse("Commons", call)
    def maxIdsPerRequest: Int = CommonsLogin.Limit
    def listFiles(source: ImportSource, cursor: JsObject, limit: Int): FilePage = no("listFiles")
    def listFileTitles(source: ImportSource, cursor: JsObject, limit: Int): FileTitlePage = no("listFileTitles")
    def files(pageIds: Seq[Long], info: Boolean, text: Boolean): Seq[Page] = no("files")
    def missingFiles(pageIds: Seq[Long]): Seq[Long] = no("missingFiles")
    def filesByTitles(titles: Seq[String], info: Boolean, text: Boolean): Seq[Page] = no("filesByTitles")
    def titleTargets(titles: Seq[String]): Map[String, String] = no("titleTargets")
    def categoryFileCount(category: String): Option[Long] = no("categoryFileCount")
    def probeName(name: String, timeout: FiniteDuration, countPageFiles: Boolean = true): NameProbe = no("probeName")
    def categories(pageIds: Seq[Long]): Map[Long, Seq[String]] = no("categories")
    def categoriesByTitle(titles: Seq[String]): Map[String, Seq[String]] = no("categoriesByTitle")
    def originalUploaders(pageIds: Seq[Long]): Map[Long, String] = no("originalUploaders")
    def firstUploads(pageIds: Seq[Long]): CommonsSource.FirstUploads = no("firstUploads")
    def creditTemplateUsers(templates: Seq[String]): Map[String, String] = no("creditTemplateUsers")
  }

  /** The monument lists without a fake: every call refused. */
  object RefusingMonumentListSource extends MonumentListSource {
    def listPages(contest: Contest, template: String, cursor: JsObject, limit: Int): (Seq[String], Option[JsObject]) =
      refuse("MonumentLists", "listPages")
    def monuments(contest: Contest, titles: Seq[String], listTemplate: Option[String]): Seq[Monument] =
      refuse("MonumentLists", "monuments")
  }

  /** A category's files without a fake: refused for a category, none for no category (which asks nothing, as
    * [[DistributeImages.categoryFileIds]]).
    */
  val refusingCategoryFiles: Option[String] => Iterable[Long] = maybeCategory =>
    if (maybeCategory.exists(_.trim.nonEmpty)) refuse("CategoryFiles", "categoryFileIds") else Nil

  /** The API error code of a bot's refusal. */
  val RefusedCode = "live-wikimedia-refused"

  /** A scalawiki bot's HTTP client that sends nothing: each request is recorded and answered at once with the API
    * error [[RefusedCode]]. An answer, not a failed request: scalawiki's `DslQuery` retries a failed request
    * (`retry.Backoff`, 8 times from 0.5 s) but takes a JSON body as an answer, and its parser and
    * `MwBotImpl.parseResponse` turn an `error` object into an `MwException`, which `MwApi` doesn't retry
    * (its code is neither a lag code nor its info). So a query fails at once, with one refusal recorded.
    */
  final class RefusingHttpClient(host: String) extends HttpClient {
    private def body(method: String): String = {
      record(host, method)
      Json.stringify(Json.obj("error" -> Json.obj("code" -> RefusedCode, "info" -> message(host, method))))
    }
    private def answer(method: String): Future[HttpResponse] =
      Future.successful(HttpResponse(entity = HttpEntity(ContentTypes.`application/json`, body(method))))
    def get(url: String): Future[String] = Future.successful(body("get"))
    def get(url: Uri): Future[String] = Future.successful(body("get"))
    def getResponse(url: Uri): Future[HttpResponse] = answer("get")
    def getResponse(url: String): Future[HttpResponse] = answer("get")
    def post(url: String, params: Map[String, String]): Future[HttpResponse] = answer("post")
    def postUri(url: Uri, params: Map[String, String]): Future[HttpResponse] = answer("post")
    def postMultiPart(url: String, params: Map[String, String]): Future[HttpResponse] = answer("post")
    def postMultiPart(url: Uri, params: Map[String, String]): Future[HttpResponse] = answer("post")
    def postFile(url: String, params: Map[String, String], fileParam: String, filename: String): Future[HttpResponse] =
      answer("post")

    /** The refusal's body: only this client's answers come here, each strict. */
    def getBody(response: HttpResponse): Future[String] = response.entity match {
      case HttpEntity.Strict(_, data) => Future.successful(data.utf8String)
      case other                      => Future.failed(new IllegalStateException(s"not a refusal's answer: $other"))
    }
  }

  /** The refusing bots of the hosts the app's anonymous bots are made for ([[services.imports.AnonymousBots.Hosts]]),
    * by host.
    */
  lazy val refusingBots: Map[String, MwBot] =
    Seq(MwBot.commons, MwBot.ukWiki).map(host => host -> MwBot.create(Site.host(host), None, new RefusingHttpClient(host)))
      .toMap

  private lazy val botsGuarded: Boolean = {
    if (!allowed) {
      // in scalawiki's cache before the app seeds its own (AppModule's AnonymousBots.seed takes what is there)
      refusingBots.foreach { case (host, bot) =>
        MwBot.cache.put(host, Future.successful(bot))(ExecutionContext.parasitic)
      }
      require(Global.commons eq refusingBots(MwBot.commons),
        "controllers.Global.commons was made before the tests' refusing bot (LiveWikimedia.guardBots): " +
          "something in this JVM reached Commons before SharedTestDb.init")
    }
    true
  }

  /** Puts the refusing bots in scalawiki's cache, once per JVM, unless a flag allows the live Wikimedia:
    * [[db.scalikejdbc.SharedTestDb.init]], before any test app is built.
    */
  def guardBots(): Unit = { val _ = botsGuarded }
}
