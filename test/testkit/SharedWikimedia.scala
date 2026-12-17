package testkit

import db.ImageRepo
import org.intracer.wmua.cmd.DistributeImages
import org.scalawiki.dto.Page
import org.scalawiki.wlx.dto.{Contest, Monument}
import play.api.inject.bind
import play.api.inject.guice.GuiceableModule
import play.api.libs.json.JsObject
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

import javax.inject.{Inject, Singleton}
import scala.concurrent.duration.FiniteDuration

/** The shared app's Wikimedia, as each example sets it (testing practices §2.6): the shared app
  * ([[db.scalikejdbc.SharedPlayApp]]) binds [[CommonsSource]], [[MonumentListSource]] and
  * [[DistributeImages]]' category files to the classes here, which answer from the example's
  * [[SharedWikimedia.Fakes]], each one not set from the app's own (the live sources, anonymous: no
  * spec of the default suite reaches them, testing practices §5.3).
  *
  * A spec sets them with `testDbAppFaking(fakes) { implicit app => }` ([[db.scalikejdbc.PlayTestDb]]),
  * after the example's cleanup, for its body: they are reset when the body ends. Every cleanup
  * (`SharedTestDb.cleanTables`, under `SharedPlayApp.truncateAll`, `SharedTestDb.truncateAll`, `DbSpec`
  * and `AutoRollbackDb`) resets them too, with the shared app's caches of their answers, so that no
  * example's answers reach the next; a truncate inside the body resets them as well. One JVM-wide
  * setting, for `sequential` specs: a fork runs its specs one after another, and each fork has its
  * own shared app.
  */
object SharedWikimedia {

  /** What an example's Wikimedia answers; each left out is the app's own.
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

    /** Commons answered by `source`; the rest the app's own. */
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

  /** What the example set, or nothing (the app's own). */
  def fakes: Fakes = current

  /** The app's own again: the cleanup before each example. */
  def reset(): Unit = current = Fakes()

  /** The shared app's bindings of the sources. */
  def bindings: Seq[GuiceableModule] = Seq(
    bind[CommonsSource].to[SwappableCommonsSource],
    bind[MonumentListSource].to[SwappableMonumentListSource],
    bind[DistributeImages].to[SwappableDistributeImages]
  ).map(GuiceableModule.fromPlayBinding)
}

/** The shared app's [[CommonsSource]]: the example's fake ([[SharedWikimedia.Fakes.commons]]), else `live`. */
@Singleton
final class SwappableCommonsSource @Inject() (live: MwCommonsSource) extends CommonsSource {

  /** Where this call goes. */
  def delegate: CommonsSource = SharedWikimedia.fakes.commons.getOrElse(live)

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

/** The shared app's [[MonumentListSource]]: the example's fake ([[SharedWikimedia.Fakes.monumentLists]]), else `live`. */
@Singleton
final class SwappableMonumentListSource @Inject() (live: MwMonumentListSource) extends MonumentListSource {

  /** Where this call goes. */
  def delegate: MonumentListSource = SharedWikimedia.fakes.monumentLists.getOrElse(live)

  def listPages(contest: Contest, template: String, cursor: JsObject, limit: Int): (Seq[String], Option[JsObject]) =
    delegate.listPages(contest, template, cursor, limit)
  def monuments(contest: Contest, titles: Seq[String], listTemplate: Option[String]): Seq[Monument] =
    delegate.monuments(contest, titles, listTemplate)
}

/** The shared app's [[DistributeImages]]: a category's files from the example's fake
  * ([[SharedWikimedia.Fakes.categoryFiles]]), else from Commons; the rest is the app's own.
  */
final class SwappableDistributeImages @Inject() (imageRepo: ImageRepo) extends DistributeImages(imageRepo) {
  override def categoryFileIds(maybeCategory: Option[String]): Iterable[Long] =
    SharedWikimedia.fakes.categoryFiles.fold(super.categoryFileIds(maybeCategory))(_(maybeCategory))
}
