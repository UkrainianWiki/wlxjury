package gatling

import com.typesafe.config.ConfigFactory
import db.scalikejdbc.{Round, SharedTestDb}
import gatling.setup.GatlingFixtureLifecycle
import gatling.setup.GatlingTestFixture
import org.specs2.mutable.Specification
import org.specs2.specification.AfterAll
import testkit.SerialGroup

import java.net.URLEncoder
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse.BodyHandlers
import java.net.http.{HttpClient, HttpRequest}
import java.net.{CookieManager, CookiePolicy, URI}

/** Single-request smoke test for each Gatling scenario.
  *  Verifies that one representative endpoint per simulation responds in < 1s
  *  against the full 38k-image fixture.
  *
  *  Run: sbt "testOnly gatling.GatlinSmokeSpec"
  *
  *  NOTE: First run triggers GatlingTestFixture initialisation (Docker + data load),
  *  which takes several minutes. Subsequent runs in the same JVM are instant.
  */
class GatlingSmokeSpec extends Specification with AfterAll with SerialGroup {
  override protected def serialReason: String =
    "starts a container or a database of its own, swaps the JVM's default pool, builds and stops a Play app of its own, opens a connection outside the pools and runs its work on threads of its own"

  sequential

  /** The fixture's app (TestServer) would stay up for the JVM, and PlayDBApiAdapterModule made
    * its pool, on the fixture's own container, ScalikeJDBC's default: the specs after this one in
    * the same JVM ran on that database (truncating it, and CriteriaRateSpec's lock specs
    * reading another server's INNODB_TRX). Stop the fixture first (its app's job scheduler and
    * recount timer with it: once the pool is the shared test database's, the scheduler claimed
    * the queued jobs ExcludeRoundsSpec inserts), then give the later specs the shared test
    * database's pool back.
    */
  override def afterAll(): Unit =
    try GatlingFixtureLifecycle.stop()
    finally {
      if (SharedTestDb.isStarted) SharedTestDb.reregisterDefault()
      // the fixture's app set production's vote gate wait for the JVM: the tests' again
      Round.VoteGateWait.install(Round.VoteGateWait.from(ConfigFactory.load()))
    }

  private val MaxMs = 1000L
  private lazy val base = s"http://localhost:${GatlingTestFixture.port}"
  private val f = GatlingTestFixture

  // ── HTTP helpers ──────────────────────────────────────────────────────────

  private def newClient(): HttpClient =
    HttpClient.newBuilder()
      .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
      .followRedirects(HttpClient.Redirect.NEVER)
      .build()

  private def enc(s: String) = URLEncoder.encode(s, "UTF-8")

  private def formBody(params: (String, String)*): String =
    params.map { case (k, v) => s"${enc(k)}=${enc(v)}" }.mkString("&")

  private case class Resp(status: Int, ms: Long)

  private def doGet(cl: HttpClient, path: String): Resp = {
    val t0 = System.currentTimeMillis()
    val r = cl.send(
      HttpRequest.newBuilder().uri(URI.create(s"$base$path")).GET().build(),
      BodyHandlers.discarding()
    )
    Resp(r.statusCode(), System.currentTimeMillis() - t0)
  }

  /** Times a GET of `path` after one untimed GET of it: the first request to a route
    *  pays one-off costs (class loading, template and JIT warm-up) that say nothing
    *  about the endpoint's latency on the fixture.
    */
  private def warmGet(cl: HttpClient, path: String): Resp = {
    doGet(cl, path)
    doGet(cl, path)
  }

  private def doPost(cl: HttpClient, path: String, body: String): Resp = {
    val t0 = System.currentTimeMillis()
    val r = cl.send(
      HttpRequest.newBuilder()
        .uri(URI.create(s"$base$path"))
        .header("Content-Type", "application/x-www-form-urlencoded")
        .POST(BodyPublishers.ofString(body))
        .build(),
      BodyHandlers.discarding()
    )
    Resp(r.statusCode(), System.currentTimeMillis() - t0)
  }

  private def jurorClient(): (HttpClient, Long) = {
    val (jurorId, email, pass) = f.jurors.head
    val cl = newClient()
    doPost(cl, "/auth", formBody("login" -> email, "password" -> pass))
    (cl, jurorId)
  }

  private def organizerClient(): HttpClient = {
    val (_, email, pass) = f.organizer
    val cl = newClient()
    doPost(cl, "/auth", formBody("login" -> email, "password" -> pass))
    cl
  }

  // ── The fixture ───────────────────────────────────────────────────────────

  "the fixture's rounds fully counted, as dumped or restored" in {
    // before any vote below: every round's round_image counts those of a full recount
    f.uncountedRounds must beEmpty
  }

  // ── Scenario smoke checks ─────────────────────────────────────────────────

  "JurorGallery smoke" in {
    val (cl, jurorId) = jurorClient()
    val r = warmGet(cl, s"/gallery/round/${f.roundBinaryId}/user/$jurorId/page/1")
    r.status must_== 200
    r.ms must be_<=(MaxMs)
  }

  "RegionFilter smoke" in {
    val (cl, jurorId) = jurorClient()
    val region = f.regions.head
    val r = warmGet(cl, s"/gallery/round/${f.roundBinaryId}/user/$jurorId/region/$region/page/1")
    r.status must_== 200
    r.ms must be_<=(MaxMs)
  }

  "RegionStat smoke" in {
    // byRegionStat is called during gallery page render when contest.monumentIdTemplate.isDefined
    // (set in GatlingDbSetup.load). This test verifies both that the query stays < 1s and that
    // it actually returns region data (body contains a known region code).
    val (cl, jurorId) = jurorClient()
    doGet(cl, s"/gallery/round/${f.roundBinaryId}/user/$jurorId/page/1") // warm-up, see warmGet
    val t0 = System.currentTimeMillis()
    val req = HttpRequest.newBuilder()
      .uri(URI.create(s"$base/gallery/round/${f.roundBinaryId}/user/$jurorId/page/1"))
      .GET().build()
    val resp = cl.send(req, BodyHandlers.ofString())
    val ms = System.currentTimeMillis() - t0
    resp.statusCode() must_== 200
    ms must be_<=(MaxMs)
    resp.body() must contain(f.regions.head)
  }

  "AggregatedRatings smoke" in {
    val cl = organizerClient()
    val r = warmGet(cl, s"/roundstat/${f.roundRatingId}")
    r.status must_== 200
    r.ms must be_<=(MaxMs)
  }

  "RoundManagement smoke" in {
    val cl = organizerClient()
    val r = warmGet(cl, s"/admin/rounds?contestId=${f.contestId}")
    r.status must_== 200
    r.ms must be_<=(MaxMs)
  }

  "Round edit page smoke" in {
    val cl = organizerClient()
    val r = warmGet(cl, s"/admin/rounds/${f.roundBinaryId}/rules")
    r.status must_== 200
    r.ms must be_<=(MaxMs)
  }

  "Voting smoke" in {
    val (cl, jurorId) = jurorClient()
    // one of this juror's own files: a vote on another's is a 404
    val (pageId, roundId, rate) = f.nextVote(jurorId)
    // naming the rating its page shows, as the gallery's votes do
    val r = doPost(cl, s"/rate/round/$roundId/pageid/$pageId/select/$rate?rates=${f.ratesOf(roundId)}", "")
    (r.status == 200 || r.status == 303) must beTrue
    r.ms must be_<=(MaxMs)
  }
}
