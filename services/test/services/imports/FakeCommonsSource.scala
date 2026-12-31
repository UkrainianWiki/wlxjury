package services.imports

import org.scalawiki.dto.{Image => CommonsImage}
import org.scalawiki.dto.{Namespace, Page}
import play.api.libs.json.JsObject
import play.api.libs.json.Json
import ua.org.wikimedia.wlx.jury.Image

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.FiniteDuration

/** A file on the fake Commons: its image info, its page text, its categories and the users
  * of its versions, the newest first (the last is its original uploader); `firstUpload`: its oldest
  * version as [[CommonsSource.firstUploads]] answers it (None: Commons answers it no history).
  */
final case class FakeFile(image: Image, text: Option[String] = None, categories: Seq[String] = Nil,
    uploaders: Seq[String] = Nil, firstUpload: Option[CommonsSource.FirstUpload] = None)

/** Commons for specs: the files of any source are `files`, listed by page id, `limit` at a
  * time with an offset as the cursor.
  *
  * @param maxIdsPerRequest the batch size its account allows (500: `apihighlimits`)
  * @param categoryCounts   the file counts of categories; any other has all the files
  * @param parents          the parent categories of categories, by title
  * @param renamed          renamed files: their old titles, which redirect to their current ones
  * @param templates        the text of templates' pages, by name without the namespace
  * @param names            what [[probeName]] finds under a prefix-less name (DG11); any other
  *                         name is neither a page nor a category
  * @param members          the files of categories by title (page ids, in the order Commons lists them, which may
  *                         name files Commons doesn't have, as a deleted file a category page still lists): a
  *                         category's files in [[listFiles]], [[listFileTitles]] and [[categoryFileCount]]; any
  *                         other source has all the files
  */
class FakeCommonsSource(
    files: Seq[FakeFile],
    val maxIdsPerRequest: Int = CommonsLogin.Limit,
    categoryCounts: Map[String, Long] = Map.empty,
    parents: Map[String, Seq[String]] = Map.empty,
    renamed: Map[String, String] = Map.empty,
    templates: Map[String, String] = Map.empty,
    names: Map[String, NameProbe] = Map.empty,
    members: Map[String, Seq[Long]] = Map.empty
) extends CommonsSource {

  private val sorted = files.sortBy(_.image.pageId)
  private val byId = files.map(f => f.image.pageId -> f).toMap
  private val byTitle = files.map(f => f.image.title -> f).toMap

  /** The names this fake answers for: its files' titles and categories, the old and new titles of `renamed`, the
    * categories of `categoryCounts`, `parents` and `members`, the titles [[listFileTitles]] gives a member Commons has
    * no file of, the templates, the names probed and their categories. With [[knownPageIds]], the keys an example that sets this fake
    * owns (`testkit.SharedWikimedia.Keys`, testing practices §2.6).
    */
  def knownNames: Set[String] =
    (files.flatMap(f => f.image.title +: f.categories) ++ renamed.keys ++ renamed.values ++ categoryCounts.keys ++
      parents.keys ++ parents.values.flatten ++ members.keys ++
      members.values.flatten.filterNot(byId.contains).map(id => s"File:Gone $id.jpg") ++ templates.keys ++
      names.keys ++ names.keys.map(SourceName.category)).toSet

  /** The page ids this fake answers for: its files' and the members' of `members` (see [[knownNames]]). */
  def knownPageIds: Set[Long] = (files.map(_.image.pageId) ++ members.values.flatten).toSet

  val listCalls = new AtomicInteger()

  /** Calls of [[files]], [[missingFiles]] and [[filesByTitles]], each one API request on the real Commons. */
  val detailCalls = new AtomicInteger()

  /** Fails the n-th call of [[listFiles]] (from 1), once. */
  @volatile var failListCall: Int = 0

  def listFiles(source: ImportSource, cursor: JsObject, limit: Int): FilePage = {
    val n = listCalls.incrementAndGet()
    if (n == failListCall) {
      failListCall = 0
      throw new RuntimeException(s"Commons is down (call $n)")
    }
    val from = (cursor \ "offset").asOpt[Int].getOrElse(0)
    val next = from + limit
    val listed = listedIds(source)
    FilePage(listed.slice(from, next), Option.when(next < listed.size)(Json.obj("offset" -> next)))
  }

  /** The page ids `source` lists: a category's of `members`, else all the files'. */
  private def listedIds(source: ImportSource): Seq[Long] = source match {
    case ImportSource.Category(t) if members.contains(t) => members(t)
    case _                                               => sorted.map(_.image.pageId)
  }

  /** As [[listFiles]], with each file's title (a listed id Commons has no file of: `File:Gone <id>.jpg`). */
  def listFileTitles(source: ImportSource, cursor: JsObject, limit: Int): FileTitlePage = {
    listCalls.incrementAndGet()
    val from = (cursor \ "offset").asOpt[Int].getOrElse(0)
    val next = from + limit
    val listed = listedIds(source)
    FileTitlePage(listed.slice(from, next).map(id => id -> byId.get(id).fold(s"File:Gone $id.jpg")(_.image.title)),
      Option.when(next < listed.size)(Json.obj("offset" -> next)))
  }

  def files(pageIds: Seq[Long], info: Boolean, text: Boolean): Seq[Page] = {
    detail(pageIds.size)
    pageIds.filterNot(unparsed).flatMap(byId.get).map(page(_, info, text))
  }

  /** Files [[files]] leaves out, as scalawiki's parser drops a page it can't parse. */
  @volatile var unparsed: Set[Long] = Set.empty

  def missingFiles(pageIds: Seq[Long]): Seq[Long] = {
    detail(pageIds.size)
    pageIds.filterNot(byId.contains)
  }

  def filesByTitles(titles: Seq[String], info: Boolean, text: Boolean): Seq[Page] = {
    detail(titles.size)
    // as the API with redirects: an old title is the file it redirects to
    titles.map(t => renamed.getOrElse(t, t)).map(t =>
      byTitle.get(t).map(page(_, info, text)).getOrElse(Page(None, Some(Namespace.FILE), t, missing = true)))
  }

  /** As the API's `query.redirects`: each asked title that redirects, with its target. */
  def titleTargets(titles: Seq[String]): Map[String, String] = {
    detail(titles.size)
    titles.flatMap(t => renamed.get(t).map(t -> _)).toMap
  }

  /** Counts a details request, refusing one larger than the account allows, as the API does. */
  private def detail(n: Int): Unit = {
    detailCalls.incrementAndGet()
    if (n > maxIdsPerRequest)
      throw new IllegalArgumentException(s"$n files in one request, the limit is $maxIdsPerRequest")
  }

  def categoryFileCount(category: String): Option[Long] =
    categoryCounts.get(category).orElse(members.get(category).map(_.size.toLong)).orElse(Some(files.size.toLong))

  /** Fails [[probeName]], as Commons down or timing out does, while set. */
  @volatile var probeFailure: Option[Throwable] = None

  /** The names [[probeName]] was asked about, in order. */
  val probed = new ConcurrentLinkedQueue[String]()

  /** Fails [[probeName]]'s count of a page's files (its second request), as a timeout does. */
  @volatile var pageCountFailure: Option[Throwable] = None

  def probeName(name: String, timeout: FiniteDuration,
      countPageFiles: Boolean = true): NameProbe = {
    probed.add(name)
    probeFailure.foreach(e => throw e)
    val found = names.getOrElse(name.trim, NameProbe(page = false, category = false))
    if (found.page && found.category && countPageFiles) pageCountFailure.foreach(e => throw e)
    if (countPageFiles) found else found.copy(pageFiles = None, pageFilesCapped = false)
  }

  def categoriesByTitle(titles: Seq[String]): Map[String, Seq[String]] = {
    categoryCalls.incrementAndGet()
    titles.flatMap(t => parents.get(t).map(t -> _)).toMap
  }

  /** Calls of [[categories]] and [[categoriesByTitle]]: one API request each on the real
    * Commons (not in [[detailCalls]]).
    */
  val categoryCalls = new AtomicInteger()

  def categories(pageIds: Seq[Long]): Map[Long, Seq[String]] = {
    categoryCalls.incrementAndGet()
    if (pageIds.size > maxIdsPerRequest)
      throw new IllegalArgumentException(s"${pageIds.size} files in one request, the limit is $maxIdsPerRequest")
    pageIds.flatMap(byId.get).filter(_.categories.nonEmpty).map(f => f.image.pageId -> f.categories).toMap
  }

  /** Calls of [[originalUploaders]] and [[creditTemplateUsers]]: one API request each per
    * [[CommonsSource.AuthorBatch]] (not in [[detailCalls]]).
    */
  val authorCalls = new AtomicInteger()

  def originalUploaders(pageIds: Seq[Long]): Map[Long, String] = {
    authorCalls.addAndGet(pageIds.grouped(CommonsSource.AuthorBatch).size)
    pageIds.flatMap(byId.get).flatMap(f => f.uploaders.lastOption.map(f.image.pageId -> _)).toMap
  }

  def creditTemplateUsers(names: Seq[String]): Map[String, String] = {
    authorCalls.addAndGet(names.grouped(CommonsSource.AuthorBatch).size)
    names.flatMap(n => templates.get(n).flatMap(CommonsImage.userIn).map(n -> _)).toMap
  }

  /** Batches of [[firstUploads]] asked, over all its calls: one request each on the real Commons. */
  val firstUploadBatches = new AtomicInteger()

  /** Fails these batches of [[firstUploads]] (numbered from 1 over all its calls), as the real source
    * counts a failed request: the other batches still answer.
    */
  @volatile var failFirstUploadBatches: Set[Int] = Set.empty

  def firstUploads(pageIds: Seq[Long]): CommonsSource.FirstUploads = {
    val distinct = pageIds.distinct
    val results = distinct.grouped(CommonsSource.AuthorBatch).toSeq.map { ids =>
      if (failFirstUploadBatches(firstUploadBatches.incrementAndGet())) None
      else Some(ids.flatMap(id => byId.get(id).flatMap(_.firstUpload).map(id -> _)).toMap)
    }
    CommonsSource.FirstUploads(results.flatten.flatten.toMap, asked = distinct.size, batches = results.size,
      failedBatches = results.count(_.isEmpty), reference = Option.when(results.exists(_.isEmpty))("fakeref"))
  }

  /** Files sent without their image info, which Commons does now and then. */
  @volatile var noInfo: Set[Long] = Set.empty

  private def page(f: FakeFile, info: Boolean, text: Boolean): Page = {
    val i = f.image
    Page(
      id = Some(i.pageId),
      ns = Some(Namespace.FILE),
      title = i.title,
      revisions = if (text) Page.revisionsFromText(f.text) else Nil,
      images =
        if (!info || noInfo.contains(i.pageId)) Nil
        else
          Seq(
            CommonsImage(
              title = i.title,
              url = i.url,
              pageUrl = i.pageUrl,
              size = i.size.map(_.toLong),
              width = Some(i.width),
              height = Some(i.height),
              mime = i.mime,
              mediaType = i.mediaType
            )
          )
    )
  }
}
