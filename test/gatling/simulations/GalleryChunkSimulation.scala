package gatling.simulations

import gatling.setup.{GatlingConfig, PoolWatcher}
import gatling.setup.{GatlingTestFixture, StringParams}
import io.gatling.core.Predef._
import io.gatling.http.Predef._

import scala.concurrent.duration._
import scala.util.Random

/** Continuous loading's batches (the own-gallery plan §3.6, G-5 (b)): a juror scrolls their gallery or list by rate a
  * batch at a time (`/…/page/:page/tiles`, GalleryController.listTiles / byRateTiles). The first batch after the page
  * by its page's offset, the next ones by the cursor of the batch before (`after=`, a juror's list is keyed), as
  * tile-loader.js follows them; marked by `X-Wlx-Chunk`. Beside them, an organizer scrolls the contest's files or a
  * round's Matching files (`/contest/:id/files/tiles`, `/admin/rounds/:id/files/tiles`, G-5's lists of the contest),
  * each batch by its page's offset. Batch size `-Dgatling.batch` (default 24).
  */
class GalleryChunkSimulation extends Simulation with StringParams {

  private val baseUrl = GatlingTestFixture.baseUrl
  private val cfg = GatlingConfig
  private val batch = sys.props.get("gatling.batch").flatMap(_.toIntOption).getOrElse(24)

  private val jurorFeeder = Iterator.continually(GatlingTestFixture.jurorsIn(None)).flatten.map {
    case (id, email, pass) =>
      Map("userId" -> id.toString, "email" -> email, "password" -> pass)
  }

  private val organizerFeeder = Iterator.continually(GatlingTestFixture.organizers).flatten.map {
    case (_, email, pass) => Map("email" -> email, "password" -> pass)
  }

  /** The contest's files and the two rounds' Matching files: the lists an organizer scrolls. */
  private val contestLists: IndexedSeq[String] =
    (s"/contest/${GatlingTestFixture.contestId}/files/tiles" +:
      Seq(GatlingTestFixture.roundBinaryId, GatlingTestFixture.roundRatingId).map(r => s"/admin/rounds/$r/files/tiles"))
      .toIndexedSeq

  /** A batch's request, its next batch's URL saved (none at the list's end). */
  private def chunk(name: String, url: String) =
    http(name)
      .get(url)
      .header("X-Requested-With", "XMLHttpRequest")
      .header("X-Timing-Label", name)
      .check(status.is(200), header(named("X-Wlx-Chunk")).is("1"),
        regex("""data-next-chunk="([^"]+)"""").optional.saveAs("next"))

  private val scn = scenario("Gallery Chunks")
    .feed(jurorFeeder)
    .exec(http("login")
      .post("/auth")
      .formParam("login", "#{email}")
      .formParam("password", "#{password}")
      .check(status.is(303)))
    .exitHereIfFailed // no unauthenticated requests "succeeding" on the login page
    .repeat(3) {
      exec { session =>
        val own = GatlingTestFixture.roundsOf(session("userId").as[String].toLong)
        session.set("roundId", own(Random.nextInt(own.length)))
          .set("view", if (Random.nextBoolean()) "gallery" else "byrate").remove("next")
      }
        .exec(chunk("batch by page", s"/#{view}/round/#{roundId}/user/#{userId}/region/all/page/2/tiles?n=$batch"))
        .repeat(3) {
          doIf(session => session.contains("next")) {
            exec(session => session.set("nextUrl", session("next").as[String].replace("&amp;", "&")))
              .exec(session => session.remove("next"))
              .exec(chunk("batch by cursor", "#{nextUrl}"))
          }
        }
    }

  private val organizerScn = scenario("Contest Files Chunks")
    .feed(organizerFeeder)
    .exec(http("login organizer")
      .post("/auth")
      .formParam("login", "#{email}")
      .formParam("password", "#{password}")
      .check(status.is(303)))
    .exitHereIfFailed
    .repeat(3) {
      exec(session => session.set("list", contestLists(Random.nextInt(contestLists.length))).remove("next"))
        .exec(chunk("files batch", s"#{list}?page=2&n=$batch"))
        .repeat(3) {
          doIf(session => session.contains("next")) {
            exec(session => session.set("nextUrl", session("next").as[String].replace("&amp;", "&")))
              .exec(session => session.remove("next"))
              .exec(chunk("files batch by offset", "#{nextUrl}"))
          }
        }
    }

  // with -Dgatling.timing=true, the app's DB pool and the GC beside the timing log
  before(if (cfg.timing) PoolWatcher.start())
  after(if (cfg.timing) PoolWatcher.stop("chunks"))

  setUp(
    scn.inject(
      rampUsers(cfg.users).during(cfg.rampUpSeconds.seconds),
      constantUsersPerSec(cfg.users.toDouble / 10).during(cfg.durationSeconds.seconds)
    ),
    // a few organizers beside the jurors, as a contest has
    organizerScn.inject(rampUsers(math.max(1, cfg.users / 10)).during(cfg.rampUpSeconds.seconds))
  ).protocols(http.baseUrl(baseUrl).disableFollowRedirect)
}
