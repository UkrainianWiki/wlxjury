package testkit

import controllers.Global
import org.apache.pekko.http.scaladsl.model.{HttpResponse, Uri}
import org.intracer.wmua.cmd.DistributeImages
import org.scalawiki.MwBot
import org.scalawiki.dto.{MwException, Page, Site}
import org.scalawiki.http.HttpClient
import org.scalawiki.wlx.dto.{Contest, Monument}
import play.api.Logger
import play.api.libs.json.JsObject
import services.imports.{
  CommonsLogin,
  CommonsSource,
  FilePage,
  FileTitlePage,
  ImportSource,
  MonumentListSource,
  NameProbe
}

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters._

/** The tests' live Wikimedia: refused unless a flag of testing practices §5.3 allows it.
  *
  * A test that relies on the live Wikimedia passes or fails for reasons nobody controls (the maintainer,
  * 2026-12-20). So a test app's sources ([[SharedWikimedia]]'s swappable ones, on the shared app and on the
  * apps of their own) answer from the example's fakes, and without one they refuse ([[RefusingCommonsSource]],
  * [[RefusingMonumentListSource]], [[refusingCategoryFiles]]); scalawiki's bots of the test JVM (commons and
  * uk.wikipedia, `MwBot.cache`: [[controllers.Global.commons]], the app's `MwBot`, scalawiki's own default
  * calls) refuse every request ([[RefusingHttpClient]]). Each refusal throws [[Refused]] (a bot's: an
  * `MwException`, which `MwApi` doesn't retry) and is recorded: an example that caught one fails at its end
  * ([[checked]]), so that a refusal turned into an error page or a job's error isn't hidden.
  *
  * Live only under `-Dintegration=true`, `-Ddocker.tests=true` or `-Dimport.scale=true` ([[Flags]]), for the
  * flagged live specs of §5.3; the bots are anonymous there as everywhere (§5.1).
  */
object LiveWikimedia {

  private val logger = Logger("testkit.LiveWikimedia")

  /** The system properties that allow the live Wikimedia (testing practices §5.3). */
  val Flags: Seq[String] = Seq("integration", "docker.tests", "import.scale")

  /** Whether this JVM runs with a flag of [[Flags]]: read at each call. */
  def allowed: Boolean = Flags.exists(flag => sys.props.get(flag).contains("true"))

  /** What a refusal says: the source and the call, and what to do. */
  def message(source: String, call: String): String =
    s"live Wikimedia reached without a fake: $source.$call: set SharedWikimedia fakes or Fakes.offline (testing §5.3)"

  /** A source's refusal: `source` (Commons, the monument lists, the category files) and `call`. */
  final class Refused(val source: String, val call: String) extends IllegalStateException(message(source, call))

  private val refused = new ConcurrentLinkedQueue[String]

  private def record(source: String, call: String): Unit = {
    refused.add(s"$source.$call")
    logger.error(message(source, call))
  }

  /** Records and throws the refusal of `source`'s `call`. */
  def refuse(source: String, call: String): Nothing = {
    record(source, call)
    throw new Refused(source, call)
  }

  /** The calls refused since the last [[forget]], in order. */
  def refusals: Seq[String] = refused.asScala.toSeq

  /** Forgets the refusals: the start of a [[checked]] scope; and an example that expects its own. */
  def forget(): Unit = refused.clear()

  private var depth = 0

  /** `body`, an example's scope (`testDbApp`, `testDbAppFaking`, `testDbAppWith`, a config's `testDbApp`, an
    * `OwnDbApp`'s call, `readApp`, `ProductionFilters`' apps): the refusals forgotten when the outermost scope
    * starts, and [[requireNoneRefused]] once `body` returns. A cleanup inside `body` (a truncate) keeps them.
    */
  def checked[T](body: => T): T = {
    val outermost = synchronized { depth += 1; depth == 1 }
    if (outermost) forget()
    try {
      val result = body
      requireNoneRefused()
      result
    } finally synchronized { depth -= 1 }
  }

  /** Fails if a call was refused since the last [[forget]]: at the end of a [[checked]] scope that returned, whose
    * code caught the refusal.
    */
  def requireNoneRefused(): Unit = {
    val calls = refusals
    if (calls.nonEmpty)
      throw new IllegalStateException(
        s"live Wikimedia reached without a fake (${calls.size} calls refused and caught: " +
          s"${calls.distinct.mkString(", ")}): set SharedWikimedia fakes or Fakes.offline (testing §5.3)")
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

  /** A scalawiki bot's HTTP client that sends nothing: each request refused, as an `MwException` that `MwApi`
    * doesn't retry.
    */
  final class RefusingHttpClient(host: String) extends HttpClient {
    private def no[T](method: String): Future[T] = {
      record(host, method)
      Future.failed(MwException("live-wikimedia-refused", message(host, method)))
    }
    def get(url: String): Future[String] = no("get")
    def get(url: Uri): Future[String] = no("get")
    def getResponse(url: Uri): Future[HttpResponse] = no("get")
    def getResponse(url: String): Future[HttpResponse] = no("get")
    def post(url: String, params: Map[String, String]): Future[HttpResponse] = no("post")
    def postUri(url: Uri, params: Map[String, String]): Future[HttpResponse] = no("post")
    def postMultiPart(url: String, params: Map[String, String]): Future[HttpResponse] = no("post")
    def postMultiPart(url: Uri, params: Map[String, String]): Future[HttpResponse] = no("post")
    def postFile(url: String, params: Map[String, String], fileParam: String, filename: String): Future[HttpResponse] =
      no("post")
    def getBody(response: HttpResponse): Future[String] = no("getBody")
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
