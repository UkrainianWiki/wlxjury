package gatling.simulations

import gatling.setup.{GatlingConfig, GatlingTestFixture, HeapWatcher, StringParams, TopNValid}
import io.gatling.core.Predef._
import io.gatling.http.Predef._
import scalikejdbc._

import java.util.UUID
import scala.concurrent.duration._
import scala.util.Try

/** Round creation and image distribution, the heaviest thing the app does in memory and
  * in database writes. In a real contest organizers do this before voting starts.
  *
  * One organizer, sequential steps, no concurrency: distribution is a rare, one at a time
  * admin action, so what matters is its latency and memory, not throughput. Each step is
  * a real POST /admin/rounds/save as the round form submits it, which starts the round's
  * distribution as a background job and returns at once; the step then polls the job's
  * status until it ends, checks the new round's vote rows (read from the DB: the
  * simulation runs in the app's JVM) and GETs its /roundstat page. A step's time is from
  * the submit to the job's end.
  *
  *  1. A first round from the contest category: every fixture image, `jurorsPerImage`
  *     jurors per image.
  *  2. A round from the binary round: the images selected by at least one juror.
  *  3. Optional (`fromRated`): a round from the rated round's top `topImages` images.
  *  4. Optional (`topUp`): "distribute new files" on round 1, a no-op top-up.
  *
  * The heap after each GC is recorded per step (see [[HeapWatcher]]) and appended to
  * target/gatling/distribution-memory.txt.
  */
class RoundDistributionSimulation extends Simulation with StringParams {

  private val baseUrl = GatlingTestFixture.baseUrl
  private val cfg = GatlingConfig.Distribution
  private val contestId = GatlingTestFixture.contestId
  private val binaryId = GatlingTestFixture.roundBinaryId
  private val ratedId = GatlingTestFixture.roundRatingId
  // the binary round's jurors (in the fixture: every juror)
  private val jurorIds = GatlingTestFixture.jurorsIn(Some(binaryId)).map(_._1)
  private val timeout = cfg.timeoutMinutes.minutes
  private val (_, orgEmail, orgPassword) = GatlingTestFixture.organizer

  private implicit val session: DBSession = AutoSession

  // ── expected image counts ─────────────────────────────────────────────────

  private def categoryImageCount: Int =
    sql"""SELECT COUNT(DISTINCT cm.page_id) FROM category_members cm
          JOIN contest_jury c ON c.category_id = cm.category_id
          JOIN images i ON i.page_id = cm.page_id
          WHERE c.id = $contestId""".map(_.int(1)).single().getOrElse(0)

  private def selectedImageCount(roundId: Long): Int =
    sql"""SELECT COUNT(DISTINCT page_id) FROM vote
          WHERE round_id = $roundId AND rate > 0""".map(_.int(1)).single().getOrElse(0)

  private def imageCount(roundId: Long): Int =
    sql"SELECT COUNT(DISTINCT page_id) FROM vote WHERE round_id = $roundId"
      .map(_.int(1)).single().getOrElse(0)

  private def rowCount(roundId: Long): Int =
    sql"SELECT COUNT(*) FROM vote WHERE round_id = $roundId".map(_.int(1)).single().getOrElse(0)

  private def roundIdByName(name: String): Option[Long] =
    sql"SELECT MAX(id) FROM round WHERE contest_id = $contestId AND name = $name"
      .map(_.longOpt(1)).single().flatten

  // ── requests ──────────────────────────────────────────────────────────────

  private val jurorParams: Seq[(String, Any)] =
    jurorIds.zipWithIndex.map { case (id, i) => s"jurors[$i]" -> id.toString }

  /** The round form's fields (controllers.EditRound.editRoundForm) for a new round. */
  private def newRoundForm(name: String, extra: (String, Any)*): Seq[(String, Any)] =
    Seq[(String, Any)](
      "number" -> "0", "name" -> name, "contest" -> contestId.toString, "roles" -> "jury",
      "distribution" -> cfg.jurorsPerImage.toString, "rates" -> "1",
      "minMpx" -> "", "minSize" -> "", "mediaType" -> "all",
      // the new-round form's one-time token (ignored when saving an existing round)
      "submitToken" -> UUID.randomUUID().toString
    ) ++ extra ++ jurorParams ++ Seq[(String, Any)]("sourceControlsShown" -> "true",
      // the File source (R1): the previous rounds' when given, else all contest files
      "sourceMode" -> (if (extra.exists(_._1.startsWith("previousRound"))) "previous" else "all"))

  private val login =
    exec(http("login organizer").post("/auth")
      .formParam("login", orgEmail).formParam("password", orgPassword)
      .check(status.is(303)))
      .exitHereIfFailed

  /** None on the code before background jobs (no job table): the submit itself distributed. */
  private def latestJobId(roundId: Long): Option[Long] =
    Try(sql"""SELECT MAX(id) FROM job WHERE kind = 'round_distribution' AND subject_type = 'round'
          AND subject_id = $roundId""".map(_.longOpt(1)).single().flatten).toOption.flatten

  private val activeStatuses = Set("queued", "running")

  /** One distribution step: POST the form (it returns at once: the distribution is a
    * background job), poll the job's status (GET /admin/jobs/:id) until it ends, then
    * check the round's vote rows. The step's time is from the submit to the job's end.
    *
    * @param roundName  the name of the round the step creates or saves
    * @param expected   (images, rows) the round should have afterwards
    */
  private def step(title: String, roundName: String, form: Seq[(String, Any)])(
      expected: => (Int, Int)) =
    exec { s =>
      HeapWatcher.start(title)
      s.remove("roundId").remove("jobId").set("t0", System.currentTimeMillis()).set("jobStatus", "queued")
    }
      .exec(http(title).post("/admin/rounds/save")
        .formParamSeq(form)
        .requestTimeout(timeout)
        .check(status.is(303), header(named("Location")).saveAs("location")))
      .exec { s =>
        val roundId = roundIdByName(roundName)
        val jobId = roundId.flatMap(latestJobId)
        val withIds = roundId.fold(s)(id => s.set("roundId", id))
        if (roundId.isEmpty) withIds.markAsFailed
        else jobId.fold(withIds.set("jobStatus", "done").set("jobId", -1L))(id => withIds.set("jobId", id)) // -1: in the request
      }
      .exitHereIfFailed
      .asLongAs(s =>
        activeStatuses.contains(s("jobStatus").as[String]) &&
          System.currentTimeMillis() - s("t0").as[Long] < timeout.toMillis) {
        pause(cfg.pollMillis.millis)
          .exec(http("job status").get("/admin/jobs/#{jobId}")
            .check(status.is(200), jsonPath("$.status").saveAs("jobStatus")))
      }
      // a new round waits in review after its fill: its jurors form distributes it
      .exec(ReviewDistribute.chain(title, jurorIds, cfg.jurorsPerImage, timeout, cfg.pollMillis))
      .exec { s =>
        val mem = HeapWatcher.end()
        val millis = System.currentTimeMillis() - s("t0").as[Long]
        val roundId = s("roundId").as[Long]
        val jobStatus = s("jobStatus").as[String]
        val (expImages, expRows) = expected
        val images = imageCount(roundId)
        val rows = rowCount(roundId)
        val ok = jobStatus == "done" && images == expImages && rows == expRows
        HeapWatcher.report(
          s"step='$title' round=$roundId job=${s("jobId").as[Long]} status=$jobStatus ok=$ok " +
            s"submitToDone=${millis}ms images=$images (expected $expImages) rows=$rows (expected $expRows) " +
            mem.fold("") { m =>
              s"gcs=${m.gcs} fullGcs=${m.fullGcs} " +
                s"maxHeapAfterGc=${m.maxAfterGcMb.fold("n/a")(mb => s"${mb}MB")} usedAtEnd=${m.usedAtEndMb}MB"
            })
        if (ok) s else s.markAsFailed
      }
      .exitHereIfFailed
      .exec(http(s"$title: round stats")
        .get("/roundstat/#{roundId}")
        .check(status.is(200), substring("/roundstat/")))

  private def iterationScn(i: Int) = {
    val roundA = s"Distribution round A$i"
    val roundB = s"Distribution round B$i"
    val roundC = s"Distribution round C$i"

    val createFromCategory =
      step("create round: from contest category", roundA, newRoundForm(roundA)) {
        val n = categoryImageCount
        (n, n * cfg.jurorsPerImage)
      }.exec(s => s.set("roundAId", s("roundId").as[Long]))

    val createFromBinary =
      step("create round: from binary round", roundB,
        newRoundForm(roundB, "previousRound[0]" -> binaryId.toString, "minJurors" -> "1")) {
        val n = selectedImageCount(binaryId)
        (n, n * cfg.jurorsPerImage)
      }

    // a top N the form's save takes: not inside a tie of the rated round's ranking (the cut picker)
    lazy val topN = TopNValid.atLeast(contestId, ratedId, cfg.topImages)
    val createFromRated =
      step("create round: top images of rated round", roundC,
        newRoundForm(roundC, "previousRound[0]" -> ratedId.toString, "topImages" -> topN.toString)) {
        val n = math.min(topN, imageCount(ratedId))
        (n, n * cfg.jurorsPerImage)
      }

    // "Distribute new files" on round A, saved as an existing round with newImages = true: round A is given out, so
    // New and extra files' own form ("Give out the files", section new-files; task B5 of
    // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md). Round A already has every category image, so nothing is added.
    val topUp =
      step("top up round: distribute new files", roundA,
        newRoundForm(roundA, "id" -> "#{roundAId}", "section" -> "new-files", "newImages" -> "true")) {
        val n = categoryImageCount
        (n, n * cfg.jurorsPerImage)
      }

    exec(createFromCategory)
      .exec(createFromBinary)
      .doIf(_ => cfg.fromRated)(exec(createFromRated))
      .doIf(_ => cfg.topUp)(exec(topUp))
  }

  private val scn = scenario("Round Distribution")
    .exec(login)
    .exec((1 to cfg.iterations).map(iterationScn))

  setUp(scn.inject(atOnceUsers(1)))
    .protocols(http.baseUrl(baseUrl).disableFollowRedirect)
    .maxDuration(60.minutes)
}
