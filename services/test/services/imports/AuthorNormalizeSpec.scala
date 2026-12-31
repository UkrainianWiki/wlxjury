package services.imports

import db.scalikejdbc.User
import scalikejdbc._
import services.TestRoundServices
import services.jobs.{Job, JobJdbc, JobScheduler, JobStatus}
import testkit.CleanTablesEachExample
import testkit.TestData
import testkit.Unique
import testkit.{DbSpec, SerialGroup}
import ua.org.wikimedia.wlx.jury.Image

import java.util.concurrent.atomic.AtomicInteger

/** The `author_normalize` job ([[AuthorNormalizeHandler]]): the authors older imports stored
  * as wikitext become the accounts an import stores today, by page id, window by window; a
  * second run changes nothing. Commons is faked: no test calls it.
  */
class AuthorNormalizeSpec extends DbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "runs the author normalisation, a root-wide job over every file, under its one global dedupe key"

  override protected def cleanTablesReason: String =
    "the normalisation (one root-wide job with one dedupe key) rewrites every file's author in the database: its steps and counts take them all"

  /** A root account of its own, who starts the job. */
  private def root: User = TestData.createRoot()

  private def image(id: Long, author: Option[String]) =
    Image(id, s"File:Image $id.jpg", None, None, 640, 480, author = author)

  /** Stored authors, as older imports and today's left them, by the file's number (its page id: [[Files]]). */
  private val stored: Seq[(Long, Option[String])] = Seq(
    1L -> Some("[[User:AbC|x]]"), // these two are equal in utf8mb4_general_ci
    2L -> Some("[[User:ABC|x]]"),
    3L -> Some("Plain Name"), // as an import stores it today
    4L -> Some("[[User:Петро_Грушко|Петро]]"), // the target, not the label; `_` a space
    5L -> Some("{{SergiyBobokPhotos}}"), // a credit template that links to a user
    6L -> None,
    7L -> Some("{{MO}}"), // links to nobody: the original uploader
    8L -> Some("{{MO}}"), // and deleted on Commons: none
    9L -> Some("{{unknown|author}}"), // nobody
    10L -> Some("{{own}} by [[w:Museum]]"), // no user: the uploader, a bot here: none
    11L -> Some("[[User:Liliia2022|Liliia2022]]"),
    12L -> Some("Liliia2022"),
    13L -> Some("[[User:???????? ????????|Петро]]"), // an encoding loss: read again from Commons
    14L -> Some("[[User:???? ????|x]]"), // the same, deleted on Commons: left as it is
    15L -> Some("[[User:?????|x]]"), // its page names no author: the uploader
    16L -> Some("[HTTPS://example.com Site]") // not markup ([http is): not read
  )

  private val expected: Map[Long, Option[String]] = Map(
    1L -> Some("AbC"),
    2L -> Some("ABC"),
    3L -> Some("Plain Name"),
    4L -> Some("Петро Грушко"),
    5L -> Some("Sergiy Bobok"),
    6L -> None,
    7L -> Some("Original Uploader"),
    8L -> None,
    9L -> None,
    10L -> None,
    11L -> Some("Liliia2022"),
    12L -> Some("Liliia2022"),
    13L -> Some("Real Name"),
    14L -> Some("[[User:???? ????|x]]"),
    15L -> Some("Uploader15"),
    16L -> Some("[HTTPS://example.com Site]")
  )

  /** The example's files of [[stored]]: their page ids ([[Unique.pageIds]]), ascending in their numbers' order. */
  private final class Files {
    private val ids = Unique.pageIds(stored.size)
    private val numbers = ids.zip(stored.map(_._1)).toMap

    /** The page id of the file of number `n`. */
    def apply(n: Long): Long = ids(n.toInt - 1)

    /** The files' stored authors, by their numbers. */
    def authors: Map[Long, Option[String]] =
      sql"SELECT page_id, author FROM images WHERE page_id IN ($ids)".map(rs => numbers(rs.long(1)) -> rs.stringOpt(2))
        .list().toMap

    /** How many of the files have an author with markup. */
    def withMarkup: Long =
      sql"SELECT COUNT(*) FROM images WHERE page_id IN ($ids) AND ${StoredAuthors.markupSql(sqls"author")}"
        .map(_.long(1)).single().get
  }

  /** Commons: the credit templates' pages, and the files still there with their uploaders
    * (8 is deleted: not there).
    */
  private class Commons(f: Files) extends FakeCommonsSource(
        Seq(
          FakeFile(image(f(7L), None), uploaders = Seq("Retoucher", "Original Uploader")),
          FakeFile(image(f(10L), None), uploaders = Seq("MuseumUploadBot")),
          FakeFile(image(f(13L), None), text = Some("{{Information|description=d|author=[[User:Real_Name|Real]]}}")),
          FakeFile(image(f(15L), None), text = Some("{{Information|description=d}}"),
            uploaders = Seq("Uploader15"))
        ),
        templates = Map(
          "SergiyBobokPhotos" -> "Photo by [[User:Sergiy Bobok|Sergiy Bobok]]",
          "MO" -> "A photographer of the museum"
        )
      ) {

    /** Fails the n-th call of [[creditTemplateUsers]] (from 1), once. */
    @volatile var failTemplateCall: Int = 0
    private val templateCalls = new AtomicInteger()

    override def creditTemplateUsers(names: Seq[String]): Map[String, String] = {
      val n = templateCalls.incrementAndGet()
      if (n == failTemplateCall) {
        failTemplateCall = 0
        throw new RuntimeException(s"Commons is down (call $n)")
      }
      super.creditTemplateUsers(names)
    }
  }

  /** Windows of 3 files, at most 2 with markup: several steps. `beforeWrite` runs after each
    * fetch, with its number (from 1), before the step's write.
    */
  private class Handler(commons: CommonsSource, beforeWrite: Int => Unit = _ => ())
      extends AuthorNormalizeHandler(commons, scanRows = 3, chunkRows = 2) {
    val fetches = new AtomicInteger()
    override def fetch(job: Job): AuthorChunk = {
      val chunk = super.fetch(job)
      beforeWrite(fetches.incrementAndGet())
      chunk
    }
  }

  private def scheduler(handler: AuthorNormalizeHandler): JobScheduler = TestRoundServices.inlineScheduler(handler)

  private def run(jobs: JobScheduler): Job = {
    val by = root
    val queued = DB.localTx(implicit s => jobs.enqueue(AuthorNormalizeHandler.newJob(by))).toOption.get
    jobs.started(queued.id)
    JobJdbc.findById(queued.id).get
  }

  private def setUp(): Files = {
    val f = new Files
    TestData.insertImages(stored.map { case (n, author) => image(f(n), author) })
    val deleted = Seq(f(8L), f(14L))
    sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id IN ($deleted)".update()
    f
  }

  "the author_normalize job" should {

    "store each author as an import does, by page id, window by window" in {
      val f = setUp()
      val commons = new Commons(f)
      val handler = new Handler(commons)
      val job = run(scheduler(handler))
      val st = AuthorNormalizeHandler.stateOf(job)
      (job.status === JobStatus.Done) and
        (f.authors === expected) and
        // the question-mark account Commons names nobody for is left as it was
        (f.withMarkup === 1L) and
        (handler.fetches.get must beGreaterThan(3)) and
        (st.total === Some(12L)) and (st.read === 12L) and (st.changed === 11L) and
        (st.fromUploader === 2L) and (st.unresolved === 3L) and (st.restored === 2L) and
        (st.notRestored === 1L) and (st.unchanged === 0L) and (st.skipped === 0L) and
        (st.templates === Seq("MO")) and
        (job.progressDone === Some(12L)) and (job.progressTotal === Some(12L))
    }

    "change nothing when run again, nor ask Commons" in {
      val f = setUp()
      val commons = new Commons(f)
      run(scheduler(new Handler(commons)))
      val calls = commons.authorCalls.get
      val again = run(scheduler(new Handler(commons)))
      val st = AuthorNormalizeHandler.stateOf(again)
      // only the account Commons can't restore is read again, and left again
      (again.status === JobStatus.Done) and (f.authors === expected) and
        (st.total === Some(1L)) and (st.read === 1L) and (st.changed === 0L) and (st.notRestored === 1L) and
        (st.skipped === 0L) and (st.unchanged === 0L) and
        (commons.authorCalls.get === calls)
    }

    "leave an author an import wrote between the fetch and the write" in {
      val f = setUp()
      val handler = new Handler(new Commons(f),
        beforeWrite = n =>
          if (n == 1)
            sql"UPDATE images SET author = 'Reimported' WHERE page_id = ${f(1L)}".update(): Unit)
      val st = AuthorNormalizeHandler.stateOf(run(scheduler(handler)))
      (f.authors === expected.updated(1L,
        Some("Reimported"))) and (st.skipped === 1L) and (st.changed === 10L) and (st.unchanged === 0L)
    }

    "resume where it failed on Retry, and finish" in {
      val f = setUp()
      val commons = new Commons(f)
      // the window with file 5 asks for the credit template's user
      commons.failTemplateCall = 1
      val s = scheduler(new Handler(commons))
      val failed = run(s)
      val partly = f.authors
      val retried = s.retry(failed.id).toOption.get
      (failed.status === JobStatus.Failed) and
        (partly(1L) === Some("AbC")) and (partly(5L) === Some("{{SergiyBobokPhotos}}")) and
        (retried.status === JobStatus.Done) and (f.authors === expected) and
        (AuthorNormalizeHandler.stateOf(retried).changed === 11L)
    }

    "stop when cancelled, keeping what its steps wrote; a new run finishes" in {
      val f = setUp()
      val commons = new Commons(f)
      lazy val sch: JobScheduler = scheduler(new Handler(commons,
        beforeWrite = n =>
          if (n == 2) JobJdbc.activeByDedupeKey(AuthorNormalizeHandler.DedupeKey).foreach(j => sch.cancel(j.id))))
      val cancelled = JobJdbc.findById(run(sch).id).get
      val partly = f.authors
      val next = run(scheduler(new Handler(commons)))
      (cancelled.status === JobStatus.Cancelled) and
        (partly(1L) === Some("AbC")) and (partly(2L) === Some("ABC")) and
        (partly(11L) === Some("[[User:Liliia2022|Liliia2022]]")) and
        (next.status === JobStatus.Done) and (f.authors === expected)
    }

    "run one at a time" in {
      val jobs = scheduler(new Handler(new Commons(new Files)))
      val by = root
      val first = DB.localTx(implicit s => jobs.enqueue(AuthorNormalizeHandler.newJob(by)))
      val second = DB.localTx(implicit s => jobs.enqueue(AuthorNormalizeHandler.newJob(by)))
      (first must beRight) and (second.left.toOption.map(_.id) === first.toOption.map(_.id))
    }
  }
}
