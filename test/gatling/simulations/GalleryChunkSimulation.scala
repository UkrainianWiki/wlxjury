package gatling.simulations

import gatling.setup.GatlingTestFixture
import gatling.setup.{GatlingConfig, PoolWatcher}
import io.gatling.core.Predef._
import io.gatling.http.Predef._

import scala.concurrent.duration._
import scala.util.Random

/** Continuous loading's batches (the own-gallery plan §3.6, G-5 (b)): a juror scrolls their gallery or list by rate a
  * batch at a time (`/…/page/:page/tiles`, GalleryController.listTiles / byRateTiles). The first batch after the page
  * by its page's offset, the next ones by the cursor of the batch before (`after=`, a juror's list is keyed), as
  * tile-loader.js follows them; marked by `X-Wlx-Chunk`. Batch size `-Dgatling.batch` (default 24).
  */
class GalleryChunkSimulation extends Simulation {

  private val baseUrl = GatlingTestFixture.baseUrl
  private val cfg = GatlingConfig
  private val batch = sys.props.get("gatling.batch").flatMap(_.toIntOption).getOrElse(24)

  private val jurorFeeder = Iterator.continually(GatlingTestFixture.jurorsIn(None)).flatten.map {
    case (id, email, pass) =>
      Map("userId" -> id.toString, "email" -> email, "password" -> pass)
  }

  /** A batch's request, its next batch's URL saved (none at the list's end). */
  private def chunk(name: String, url: String) =
    http(name)
      .get(url)
      .header("X-Requested-With", "XMLHttpRequest")
      .header("X-Timing-Label", name)
      .check(status.is(200), header("X-Wlx-Chunk").is("1"),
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

  // with -Dgatling.timing=true, the app's DB pool and the GC beside the timing log
  before(if (cfg.timing) PoolWatcher.start())
  after(if (cfg.timing) PoolWatcher.stop("chunks"))

  setUp(
    scn.inject(
      rampUsers(cfg.users).during(cfg.rampUpSeconds.seconds),
      constantUsersPerSec(cfg.users.toDouble / 10).during(cfg.durationSeconds.seconds)
    )
  ).protocols(http.baseUrl(baseUrl).disableFollowRedirect)
}
