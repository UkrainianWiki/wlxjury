package testkit

import com.google.inject.util.{Modules => GuiceModules}
import com.google.inject.{Module => GuiceModule}
import db.ImageRepo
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
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages

import javax.inject.{Inject, Singleton}
import scala.concurrent.duration.FiniteDuration
import scala.jdk.CollectionConverters._

/** A test app's Wikimedia, keyed by what is asked (testing practices §2.6): the shared app
  * ([[db.scalikejdbc.SharedPlayApp]]), the apps of their own (`testDbAppWith`, a config's `testDbApp`,
  * [[db.scalikejdbc.OwnDbApp]], `security.ProductionFilters`' apps: [[under]]) bind [[CommonsSource]],
  * [[MonumentListSource]] and [[DistributeImages]]' category files to the classes here, which send each call to the
  * fakes of the example that owns its key ([[FakesRegistry]]): a file's page id or title, a category, a template, a
  * list page, a name probed. A key no example owns is refused ([[LiveWikimedia]]): a test can't reach the live
  * Wikimedia without a fake (testing practices §5.3). The live sources (anonymous) take those keys only under a flag
  * of [[LiveWikimedia.Flags]], for §5.3's live specs.
  *
  * A spec sets its fakes with `testDbAppFaking(fakes) { implicit app => }` ([[db.scalikejdbc.PlayTestDb]]), which
  * registers their keys ([[Fakes.keys]]) for its body ([[faking]]); they end with it, also on a failure. Nothing else
  * resets them: no cleanup, and no other example's start or end. Parallel runs: examples that run at once in one JVM
  * (`-Dwlxjury.test.specs-in-flight`, §8.5) each keep their own fakes, as each example's keys are its own ([[Unique]]
  * names and page ids); a key another running example holds is refused at the registration.
  */
object SharedWikimedia {

  /** The keys of an example's fakes: names (file titles, categories, templates, list pages, the names probed;
    * compared as [[name]] gives them) and page ids.
    */
  final case class Keys(names: Set[String] = Set.empty, pageIds: Set[Long] = Set.empty) {
    def ++(other: Keys): Keys = Keys(names ++ other.names, pageIds ++ other.pageIds)
    def isEmpty: Boolean = names.isEmpty && pageIds.isEmpty
  }

  /** A name as a key: underscores as spaces, the spaces collapsed and trimmed. Not all of Commons' rule: a title's
    * first letter and `Image:` are not folded, so a spec names its keys as its requests ask them.
    */
  def name(raw: String): String = raw.replace('_', ' ').replaceAll("""\s+""", " ").trim

  /** What an example's Wikimedia answers, for the keys it owns ([[keys]]); a source left out refuses
    * ([[LiveWikimedia]]), also for those.
    *
    * @param commons       Commons: imports, the files page's name check, a list round's look-ups, the file checks
    * @param monumentLists the monument lists of "Update monuments"
    * @param categoryFiles a category's files as a round's category rule reads them
    *                      ([[DistributeImages.categoryFileIds]]), by the category; an owned one not here has none
    * @param owned         the keys the example owns besides those its fakes know ([[keys]]): what it asks that
    *                      its fakes answer by their default (a missing file, a category of every file)
    * @param failedCategories the categories whose files' read fails, as when Commons doesn't answer
    *                      ([[KeyedCategoryFiles]] throws [[CategoryReadFailed]]), the example's own
    */
  final case class Fakes(
      commons: Option[CommonsSource] = None,
      monumentLists: Option[MonumentListSource] = None,
      categoryFiles: Option[Map[String, Seq[Long]]] = None,
      owned: Keys = Keys(),
      failedCategories: Set[String] = Set.empty
  ) {
    def withMonumentLists(lists: MonumentListSource): Fakes = copy(monumentLists = Some(lists))

    /** The files of each category; another category the example owns has none. */
    def withCategoryFiles(files: Map[String, Seq[Long]]): Fakes = copy(categoryFiles = Some(files))

    /** The categories' files' read fails ([[failedCategories]]). */
    def withFailedCategories(names: String*): Fakes = copy(failedCategories = failedCategories ++ names)

    /** The example's own `names` too, which its fakes don't know (a missing file's title, a category whose files
      * are all of the fake's): its fakes' defaults answer them.
      */
    def owning(names: String*): Fakes = copy(owned = owned ++ Keys(names = names.toSet))

    /** The example's own `pageIds` too, which its fakes don't know (a stored file Commons has no more). */
    def owningPages(pageIds: Iterable[Long]): Fakes = copy(owned = owned ++ Keys(pageIds = pageIds.toSet))

    /** What the example owns: [[owned]], and what its fakes know (a [[FakeCommonsSource]]'s and a
      * [[FakeMonumentListSource]]'s names and page ids, the categories of [[categoryFiles]] and their files).
      */
    def keys: Keys = {
      val ofCommons = commons.collect { case f: FakeCommonsSource => Keys(f.knownNames, f.knownPageIds) }
      val ofLists = monumentLists.collect { case f: FakeMonumentListSource => Keys(names = f.knownNames) }
      val ofCategories = categoryFiles.map(m => Keys(m.keySet, m.values.flatten.toSet))
      val all = Seq(ofCommons, ofLists, ofCategories).flatten.foldLeft(owned ++ Keys(names = failedCategories))(_ ++ _)
      all.copy(names = all.names.map(name))
    }
  }

  object Fakes {

    /** Commons answered by `source`; the rest refuses. */
    def commons(source: CommonsSource): Fakes = Fakes(commons = Some(source))

    /** No Wikimedia at all, as [[services.NoLiveWikimedia]], for the keys the example owns ([[Fakes.owning]]):
      * Commons has no files, there are no monument lists and every category is empty. New fakes each call: a
      * [[FakeCommonsSource]] counts its calls.
      */
    def offline: Fakes =
      Fakes(Some(new FakeCommonsSource(Nil)), Some(new FakeMonumentListSource()), Some(Map.empty))
  }

  /** A faked category read that failed ([[Fakes.failedCategories]]): no refusal, Commons not answering. */
  final class CategoryReadFailed(category: String) extends RuntimeException(s"fake: reading $category failed")

  /** The JVM's registry, which the test apps' sources read. */
  val registry: FakesRegistry = new FakesRegistry

  /** `body` with `fakes` answering the keys they own ([[FakesRegistry.faking]]). */
  def faking[T](fakes: Fakes)(body: => T): T = registry.faking(fakes)(body)

  /** Adds `names` to the fakes registered on this thread ([[FakesRegistry.own]]): names the example makes in its
    * body, such as a contest's source named after its id.
    */
  def own(names: String*): Unit = registry.own(Keys(names = names.toSet))

  /** Adds `pageIds` to the fakes registered on this thread ([[FakesRegistry.own]]). */
  def ownPages(pageIds: Iterable[Long]): Unit = registry.own(Keys(pageIds = pageIds.toSet))

  /** Whether an example registered fakes on this thread, now. */
  def fakingHere: Boolean = registry.fakingHere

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

  /** Where a key no example owns goes: the live source when `liveAllowed` (a flag, [[LiveWikimedia.allowed]]), else
    * `refusing`.
    */
  private[testkit] def unowned[S](live: => S, refusing: S, liveAllowed: Boolean): S =
    if (liveAllowed) live else refusing
}

/** [[CommonsSource]] by key ([[SharedWikimedia]]): each call's page ids or names go to the Commons fake of the example
  * that owns them ([[FakesRegistry]]), which answers a key it doesn't know by its default (a missing file).
  *   - **Keys of one example** (every call of an example's own request or job, its keys being its own): the call goes
  *     to that example's fake as it came.
  *   - **Keys of several examples** (the file checks' batch, [[services.imports.CommonsFileCheck]], which gathers the
  *     checks of every request within its window): each example's keys go to its fake, in the order they came, and
  *     the answers are put together.
  *   - **A key no example owns,** or one whose example set no Commons fake: the call goes to `unowned` first, before
  *     any fake is asked: refused, or the live source under a flag.
  *   - **No key:** an empty batch is answered empty, unasked; [[maxIdsPerRequest]] is the smallest of the Commons
  *     fakes registered now, so that a batch never exceeds its example's fake's, or `unowned`'s without one.
  */
class KeyedCommonsSource(registry: FakesRegistry, live: => CommonsSource, liveAllowed: () => Boolean)
    extends CommonsSource {

  /** Where a key no example owns goes when a live flag is set, or not. */
  def unownedWhen(liveAllowed: Boolean): CommonsSource =
    SharedWikimedia.unowned(live, LiveWikimedia.RefusingCommonsSource, liveAllowed)

  private def unowned: CommonsSource = unownedWhen(liveAllowed())

  private def sourceOf(owner: Option[FakesRegistry.Registration]): CommonsSource =
    owner.flatMap(_.fakes.commons).getOrElse(unowned)

  /** `keys` asked of their owners' fakes, each owner's in one `call`, the answers put together by `merge`. */
  private def ask[K, R](keys: Seq[K], owner: K => Option[FakesRegistry.Registration], empty: => R)(
      call: (CommonsSource, Seq[K]) => R)(merge: (R, R) => R): R =
    if (keys.isEmpty) empty
    else
      // an owner without a Commons fake is no owner here: its keys go with the unowned ones, first
      FakesRegistry.byOwner(keys)(k => owner(k).filter(_.fakes.commons.isDefined))
        .map { case (o, ks) => call(sourceOf(o), ks) }.reduce(merge)

  private def byId(id: Long) = registry.ownerOfPage(id)
  private def byName(name: String) = registry.ownerOf(name)

  def maxIdsPerRequest: Int =
    registry.registered.flatMap(_.fakes.commons).map(_.maxIdsPerRequest).minOption
      .getOrElse(unowned.maxIdsPerRequest)

  def listFiles(source: ImportSource, cursor: JsObject, limit: Int): FilePage =
    sourceOf(byName(source.title)).listFiles(source, cursor, limit)

  def listFileTitles(source: ImportSource, cursor: JsObject, limit: Int): FileTitlePage =
    sourceOf(byName(source.title)).listFileTitles(source, cursor, limit)

  def files(pageIds: Seq[Long], info: Boolean, text: Boolean): Seq[Page] =
    ask(pageIds, byId, Seq.empty[Page])(_.files(_, info, text))(_ ++ _)

  def missingFiles(pageIds: Seq[Long]): Seq[Long] = ask(pageIds, byId, Seq.empty[Long])(_.missingFiles(_))(_ ++ _)

  def filesByTitles(titles: Seq[String], info: Boolean, text: Boolean): Seq[Page] =
    ask(titles, byName, Seq.empty[Page])(_.filesByTitles(_, info, text))(_ ++ _)

  def titleTargets(titles: Seq[String]): Map[String, String] =
    ask(titles, byName, Map.empty[String, String])(_.titleTargets(_))(_ ++ _)

  def categoryFileCount(category: String): Option[Long] = sourceOf(byName(category)).categoryFileCount(category)

  def probeName(name: String, timeout: FiniteDuration, countPageFiles: Boolean = true): NameProbe =
    sourceOf(byName(name)).probeName(name, timeout, countPageFiles)

  def categories(pageIds: Seq[Long]): Map[Long, Seq[String]] =
    ask(pageIds, byId, Map.empty[Long, Seq[String]])(_.categories(_))(_ ++ _)

  def categoriesByTitle(titles: Seq[String]): Map[String, Seq[String]] =
    ask(titles, byName, Map.empty[String, Seq[String]])(_.categoriesByTitle(_))(_ ++ _)

  def originalUploaders(pageIds: Seq[Long]): Map[Long, String] =
    ask(pageIds, byId, Map.empty[Long, String])(_.originalUploaders(_))(_ ++ _)

  def firstUploads(pageIds: Seq[Long]): CommonsSource.FirstUploads =
    ask(pageIds, byId, CommonsSource.FirstUploads.empty)(_.firstUploads(_)) { (a, b) =>
      CommonsSource.FirstUploads(a.found ++ b.found, a.asked + b.asked, a.batches + b.batches,
        a.failedBatches + b.failedBatches, a.reference.orElse(b.reference))
    }

  def creditTemplateUsers(templates: Seq[String]): Map[String, String] =
    ask(templates, byName, Map.empty[String, String])(_.creditTemplateUsers(_))(_ ++ _)
}

/** A test app's [[CommonsSource]]: [[KeyedCommonsSource]] on the JVM's registry ([[SharedWikimedia.registry]]), the
  * app's own source taking the keys no example owns under a flag ([[LiveWikimedia.allowed]]).
  */
@Singleton
final class SwappableCommonsSource @Inject() (live: MwCommonsSource)
    extends KeyedCommonsSource(SharedWikimedia.registry, live, () => LiveWikimedia.allowed)

/** [[MonumentListSource]] by key ([[SharedWikimedia]]): a list's template or page goes to the monument lists fake of
  * the example that owns it, as [[KeyedCommonsSource]] sends its keys; a key no example owns goes to `unowned`.
  */
class KeyedMonumentListSource(registry: FakesRegistry, live: => MonumentListSource, liveAllowed: () => Boolean)
    extends MonumentListSource {

  /** Where a key no example owns goes when a live flag is set, or not. */
  def unownedWhen(liveAllowed: Boolean): MonumentListSource =
    SharedWikimedia.unowned(live, LiveWikimedia.RefusingMonumentListSource, liveAllowed)

  private def sourceOf(owner: Option[FakesRegistry.Registration]): MonumentListSource =
    owner.flatMap(_.fakes.monumentLists).getOrElse(unownedWhen(liveAllowed()))

  def listPages(contest: Contest, template: String, cursor: JsObject, limit: Int): (Seq[String], Option[JsObject]) =
    sourceOf(registry.ownerOf(template)).listPages(contest, template, cursor, limit)

  def monuments(contest: Contest, titles: Seq[String], listTemplate: Option[String]): Seq[Monument] =
    if (titles.isEmpty) Nil
    else
      FakesRegistry.byOwner(titles)(registry.ownerOf).flatMap { case (owner, ts) =>
        sourceOf(owner).monuments(contest, ts, listTemplate)
      }
}

/** A test app's [[MonumentListSource]]: [[KeyedMonumentListSource]] on the JVM's registry, the app's own source under
  * a flag.
  */
@Singleton
final class SwappableMonumentListSource @Inject() (live: MwMonumentListSource)
    extends KeyedMonumentListSource(SharedWikimedia.registry, live, () => LiveWikimedia.allowed)

/** [[DistributeImages]]' category files by key: a category's files from the example that owns the category
  * ([[SharedWikimedia.Fakes.categoryFiles]]: none for one it owns and doesn't list), else `unowned` (refused,
  * [[LiveWikimedia.refusingCategoryFiles]], or the app's own under a flag); no category asks nothing.
  */
object KeyedCategoryFiles {

  def apply(registry: FakesRegistry, maybeCategory: Option[String], unowned: Option[String] => Iterable[Long])
      : Iterable[Long] =
    maybeCategory.filter(_.trim.nonEmpty) match {
      case None           => Nil
      case Some(category) =>
        val key = SharedWikimedia.name(category)
        val fakes = registry.ownerOf(category).map(_.fakes)
        if (fakes.exists(_.failedCategories.exists(SharedWikimedia.name(_) == key)))
          throw new SharedWikimedia.CategoryReadFailed(category)
        fakes.flatMap(_.categoryFiles) match {
          case Some(files) =>
            files.collectFirst { case (listed, ids) if SharedWikimedia.name(listed) == key => ids }.getOrElse(Nil)
          case None => unowned(maybeCategory)
        }
    }
}

/** A test app's [[DistributeImages]]: its category files by key ([[KeyedCategoryFiles]]) on the JVM's registry, the
  * app's own under a flag; the rest is the app's own.
  */
final class SwappableDistributeImages @Inject() (imageRepo: ImageRepo) extends DistributeImages(imageRepo) {

  /** Where a category no example owns goes when a live flag is set, or not. */
  def unownedWhen(liveAllowed: Boolean): Option[String] => Iterable[Long] =
    SharedWikimedia.unowned(super.categoryFileIds, LiveWikimedia.refusingCategoryFiles, liveAllowed)

  override def categoryFileIds(maybeCategory: Option[String]): Iterable[Long] =
    KeyedCategoryFiles(SharedWikimedia.registry, maybeCategory, unownedWhen(LiveWikimedia.allowed))
}
