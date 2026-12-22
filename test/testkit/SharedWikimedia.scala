package testkit

import com.google.inject.util.{Modules => GuiceModules}
import com.google.inject.{Module => GuiceModule}
import db.ImageRepo
import org.intracer.wmua.cmd.DistributeImages
import org.scalawiki.dto.Page
import org.scalawiki.wlx.dto.{Contest, Monument}
import play.api.inject.bind
import play.api.inject.guice.{BinderOption, GuiceableModule}
import play.api.libs.json.JsObject
import play.api.{Configuration, Environment}
import services.imports.{
  CommonsSource,
  FakeCommonsSource,
  FakeMonumentListSource,
  FilePage,
  FileTitlePage,
  ImportSource,
  MonumentListSource,
  MwCommonsSource,
  MwMonumentListSource,
  NameProbe
}
import services.{LocalImageCacheService, NoLiveThumbnails}

import javax.inject.{Inject, Singleton}
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters._

/** A test app's Wikimedia, as each example sets it (testing practices §2.6): the shared app
  * ([[db.scalikejdbc.SharedPlayApp]]), the apps of their own (`testDbAppWith`, a config's `testDbApp`,
  * [[db.scalikejdbc.OwnDbApp]], `security.ProductionFilters`' apps: [[under]]) bind [[CommonsSource]],
  * [[MonumentListSource]] and [[DistributeImages]]' category files to the classes here, which answer from the
  * example's [[SharedWikimedia.Fakes]]. Each one not set refuses ([[LiveWikimedia]]): a test can't reach the
  * live Wikimedia without a fake (testing practices §5.3). The live sources (anonymous) only under a flag of
  * [[LiveWikimedia.Flags]], for §5.3's live specs.
  *
  * A spec sets them with `testDbAppFaking(fakes) { implicit app => }` ([[db.scalikejdbc.PlayTestDb]]),
  * after `SharedTestDb.beforeExample`, for its body: they are reset when the body ends. What runs before each
  * example (`SharedTestDb.beforeExample`: `DbSpec`, `AutoRollbackDb`, `testDbApp` and the other apps) and every
  * cleanup (`SharedTestDb.truncateAll`) reset them too (`SharedTestDb.resetCaches`), with the shared app's caches
  * of their answers, so that no example's answers reach the next; a truncate inside the body resets them as
  * well (not the refusals recorded). One
  * JVM-wide setting, for `sequential` specs: a fork runs its specs one after another, and each fork has its
  * own shared app. Parallel runs: the fakes are JVM-wide state (unlike [[LiveWikimedia]]'s record of refusals, kept
  * by scope); examples that run at once in one JVM would need them per example.
  */
object SharedWikimedia {

  /** What an example's Wikimedia answers; each left out refuses ([[LiveWikimedia]]).
    *
    * @param commons       Commons: imports, the files page's name check, a list round's look-ups, the file checks
    * @param monumentLists the monument lists of "Update monuments"
    * @param categoryFiles a category's files as a round's category rule reads them ([[DistributeImages.categoryFileIds]])
    */
  final case class Fakes(
      commons: Option[CommonsSource] = None,
      monumentLists: Option[MonumentListSource] = None,
      categoryFiles: Option[Option[String] => Iterable[Long]] = None
  ) {
    def withMonumentLists(lists: MonumentListSource): Fakes = copy(monumentLists = Some(lists))
    def withCategoryFiles(files: Option[String] => Iterable[Long]): Fakes = copy(categoryFiles = Some(files))
  }

  object Fakes {

    /** Commons answered by `source`; the rest refuses. */
    def commons(source: CommonsSource): Fakes = Fakes(commons = Some(source))

    /** No Wikimedia at all, as [[services.NoLiveWikimedia]]: Commons has no files, there are no monument lists
      * and every category is empty. New fakes each call: a [[FakeCommonsSource]] counts its calls.
      */
    def offline: Fakes =
      Fakes(Some(new FakeCommonsSource(Nil)), Some(new FakeMonumentListSource()), Some(_ => Nil))
  }

  @volatile private var current: Fakes = Fakes()

  /** The example's Wikimedia, until the next cleanup. */
  def set(fakes: Fakes): Unit = current = fakes

  /** What the example set, or nothing (each source refuses). */
  def fakes: Fakes = current

  /** No fakes again: the cleanup before each example. The refusals recorded stay until the example's scope
    * has checked them ([[LiveWikimedia.checked]]).
    */
  def reset(): Unit = current = Fakes()

  /** The test apps' bindings of the sources, and of the thumbnail downloads ([[services.NoLiveThumbnails]]). */
  def bindings: Seq[GuiceableModule] = Seq(
    bind[CommonsSource].to[SwappableCommonsSource],
    bind[MonumentListSource].to[SwappableMonumentListSource],
    bind[DistributeImages].to[SwappableDistributeImages],
    bind[LocalImageCacheService].to[NoLiveThumbnails]
  ).map(GuiceableModule.fromPlayBinding)

  /** An app of its own's overrides: [[bindings]] under `overrides`, in one module, so that a key both bind takes
    * `overrides`' binding (a spec's `bind[CommonsSource].toInstance(fake)`) and the rest refuse without a fake.
    */
  def under(overrides: Seq[GuiceableModule]): Seq[GuiceableModule] = Seq(layered(overrides))

  private def layered(over: Seq[GuiceableModule]): GuiceableModule = new GuiceableModule {
    def guiced(env: Environment, conf: Configuration, binderOptions: Set[BinderOption]): Seq[GuiceModule] = {
      def toGuice(modules: Seq[GuiceableModule]) = GuiceableModule.guiced(env, conf, binderOptions)(modules).asJava
      Seq(GuiceModules.`override`(toGuice(bindings)).`with`(toGuice(over)))
    }

    def disable(classes: Seq[Class[_]]): GuiceableModule = layered(over.map(_.disable(classes)))
  }

  /** Where a source's call goes: the example's fake, else the live source when `liveAllowed` (a flag,
    * [[LiveWikimedia.allowed]]), else `refusing`.
    */
  private[testkit] def source[S](fake: Option[S], live: => S, refusing: S, liveAllowed: Boolean): S =
    fake.getOrElse(if (liveAllowed) live else refusing)
}

/** A test app's [[CommonsSource]]: the example's fake ([[SharedWikimedia.Fakes.commons]]), else refused
  * ([[LiveWikimedia.RefusingCommonsSource]]), or `live` under a flag ([[LiveWikimedia.allowed]]).
  */
@Singleton
final class SwappableCommonsSource @Inject() (live: MwCommonsSource) extends CommonsSource {

  /** Where this call goes. */
  def delegate: CommonsSource = delegateWhen(LiveWikimedia.allowed)

  /** Where a call goes when a live flag is set, or not. */
  def delegateWhen(liveAllowed: Boolean): CommonsSource =
    SharedWikimedia.source(SharedWikimedia.fakes.commons, live, LiveWikimedia.RefusingCommonsSource, liveAllowed)

  def maxIdsPerRequest: Int = delegate.maxIdsPerRequest
  def listFiles(source: ImportSource, cursor: JsObject, limit: Int): FilePage = delegate.listFiles(source, cursor, limit)
  def listFileTitles(source: ImportSource, cursor: JsObject, limit: Int): FileTitlePage =
    delegate.listFileTitles(source, cursor, limit)
  def files(pageIds: Seq[Long], info: Boolean, text: Boolean): Seq[Page] = delegate.files(pageIds, info, text)
  def missingFiles(pageIds: Seq[Long]): Seq[Long] = delegate.missingFiles(pageIds)
  def filesByTitles(titles: Seq[String], info: Boolean, text: Boolean): Seq[Page] =
    delegate.filesByTitles(titles, info, text)
  def titleTargets(titles: Seq[String]): Map[String, String] = delegate.titleTargets(titles)
  def categoryFileCount(category: String): Option[Long] = delegate.categoryFileCount(category)
  def probeName(name: String, timeout: FiniteDuration, countPageFiles: Boolean = true): NameProbe =
    delegate.probeName(name, timeout, countPageFiles)
  def categories(pageIds: Seq[Long]): Map[Long, Seq[String]] = delegate.categories(pageIds)
  def categoriesByTitle(titles: Seq[String]): Map[String, Seq[String]] = delegate.categoriesByTitle(titles)
  def originalUploaders(pageIds: Seq[Long]): Map[Long, String] = delegate.originalUploaders(pageIds)
  def firstUploads(pageIds: Seq[Long]): CommonsSource.FirstUploads = delegate.firstUploads(pageIds)
  def creditTemplateUsers(templates: Seq[String]): Map[String, String] = delegate.creditTemplateUsers(templates)
}

/** A test app's [[MonumentListSource]]: the example's fake ([[SharedWikimedia.Fakes.monumentLists]]), else refused
  * ([[LiveWikimedia.RefusingMonumentListSource]]), or `live` under a flag.
  */
@Singleton
final class SwappableMonumentListSource @Inject() (live: MwMonumentListSource) extends MonumentListSource {

  /** Where this call goes. */
  def delegate: MonumentListSource = delegateWhen(LiveWikimedia.allowed)

  /** Where a call goes when a live flag is set, or not. */
  def delegateWhen(liveAllowed: Boolean): MonumentListSource =
    SharedWikimedia.source(SharedWikimedia.fakes.monumentLists, live, LiveWikimedia.RefusingMonumentListSource,
      liveAllowed)

  def listPages(contest: Contest, template: String, cursor: JsObject, limit: Int): (Seq[String], Option[JsObject]) =
    delegate.listPages(contest, template, cursor, limit)
  def monuments(contest: Contest, titles: Seq[String], listTemplate: Option[String]): Seq[Monument] =
    delegate.monuments(contest, titles, listTemplate)
}

/** A test app's [[DistributeImages]]: a category's files from the example's fake
  * ([[SharedWikimedia.Fakes.categoryFiles]]), else refused ([[LiveWikimedia.refusingCategoryFiles]]), or from
  * Commons under a flag; the rest is the app's own.
  */
final class SwappableDistributeImages @Inject() (imageRepo: ImageRepo) extends DistributeImages(imageRepo) {

  /** Where a category's files come from now. */
  def categoryFiles: Option[String] => Iterable[Long] = categoryFilesWhen(LiveWikimedia.allowed)

  /** Where a category's files come from when a live flag is set, or not. */
  def categoryFilesWhen(liveAllowed: Boolean): Option[String] => Iterable[Long] =
    SharedWikimedia.source(SharedWikimedia.fakes.categoryFiles, super.categoryFileIds,
      LiveWikimedia.refusingCategoryFiles, liveAllowed)

  override def categoryFileIds(maybeCategory: Option[String]): Iterable[Long] = categoryFiles(maybeCategory)
}
