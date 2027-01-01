package gatling.setup

import com.dimafeng.testcontainers.MariaDBContainer
import com.sun.net.httpserver.HttpServer
import db.scalikejdbc.{Round, SharedTestDb}
import db.{TestDbAddress, TestDocker}
import modules.{CspReportOnlyFilter, RoundCountsTask}
import org.testcontainers.utility.DockerImageName
import play.api.inject.guice.GuiceApplicationBuilder
import play.api.inject.guice.GuiceableModule
import play.api.inject.{Binding, bind}
import play.api.test.TestServer
import scalikejdbc._
import security.ProductionFilters
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.{ByteArrayOutputStream, File}
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import javax.imageio.ImageIO
import scala.concurrent.Await
import scala.concurrent.duration.Duration
import scala.util.Random
import scala.util.Try

/** Stops the fixture's app (its job scheduler and recount timer: jobs.mode and roundCounts.mode
  * background), server and container, once, if [[GatlingTestFixture]] started them. Apart from
  * it, so that a spec's afterAll stops the fixture without starting it (the fixture object starts
  * all of it when first touched).
  *
  * Why: the app outlived GatlingSmokeSpec for the whole JVM, and once the spec gave the shared
  * test database's pool back to ScalikeJDBC (SharedTestDb.reregisterDefault), its scheduler,
  * polling every 2 s through that default pool, claimed the queued jobs without an owner that
  * later specs insert to stand for another instance's (ExcludeRoundsSpec's).
  */
object GatlingFixtureLifecycle {
  private var stopper: Option[() => Unit] = None

  private[setup] def register(stop: () => Unit): Unit = synchronized { stopper = Some(stop) }

  def stop(): Unit = synchronized {
    stopper.foreach(_())
    stopper = None
  }
}

object GatlingTestFixture {

  private var localApplication: Option[_root_.play.api.Application] = None

  /** For controller benchmarks against the same disposable fixture and dependency graph. */
  def application: _root_.play.api.Application = {
    require(!GatlingConfig.external, "No application is exposed for an external target")
    val _ = data
    localApplication.get
  }

  private val loaded: (GatlingFixtureData, Seq[GatlingDbSetup.UncountedRound]) =
    if (GatlingConfig.external) (GatlingExternalTarget.load(), Nil) else init()

  private val data: GatlingFixtureData = loaded._1

  /** The rounds whose counts were incomplete in the fixture's database as it was dumped (a fresh
    * build: checked before the dump) or restored (checked right after the restore), before the
    * app's recount timer could catch up ([[GatlingDbSetup.uncountedRounds]]); none for an
    * external target. GatlingSmokeSpec requires none.
    */
  def uncountedRounds: Seq[GatlingDbSetup.UncountedRound] = loaded._2

  /** The fixture mode: a MariaDB testcontainer with the generated fixture, and the app in
    * this JVM (TestServer); with the rounds [[uncountedRounds]] found.
    */
  private def init(): (GatlingFixtureData, Seq[GatlingDbSetup.UncountedRound]) = {
    val container = MariaDBContainer(
      dockerImageName = DockerImageName.parse(SharedTestDb.Image),
      dbName = "wlxjury",
      dbUsername = "WLXJURY_DB_USER",
      dbPassword = "WLXJURY_DB_PASSWORD"
    )
    // The fixture's vote table and indexes (~370 MB) don't fit the default
    // 128 MB buffer pool, so the smoke queries would read them from disk on every
    // request. Server options rather than a my.cnf override: MariaDB ignores a
    // world-writable config file, as a file bind-mounted from Windows is.
    // max_allowed_packet: MariaDB's own default (16M), as on a production server;
    // testcontainers' config lowers it to 1M, and the driver doesn't split a batch
    // insert to fit it, so distributing a round of more than ~25k vote rows
    // (RoundDistributionSimulation) fails with a "Socket error".
    container.container.withCommand(
      "--innodb-buffer-pool-size=512M",
      "--innodb-log-file-size=128M",
      "--max-allowed-packet=16M",
      "--skip-name-resolve"
    )
    TestDocker.start("the Gatling fixture database", container)
    // a failed choice (-Dwlxjury.test.db-direct=true where it can't be used) stops the container,
    // whose stop isn't registered yet
    val url =
      try TestDbAddress.jdbcUrl("the Gatling fixture database", container)
      catch { case e: Throwable => Try(container.stop()); throw e }

    val port = freePort()
    val app = new GuiceApplicationBuilder()
      .configure(Map[String, Any](
        "db.default.driver" -> container.driverClassName,
        "db.default.username" -> container.username,
        "db.default.password" -> container.password,
        "db.default.url" -> url,
        "play.filters.disabled" -> Seq.empty[String],
        "play.http.session.secure" -> false,
        // the test config runs jobs inline; the benchmark runs them as production does
        "jobs.mode" -> "background",
        "jobs.workers" -> GatlingConfig.Jobs.workers,
        "jobs.concurrency.round_distribution" -> GatlingConfig.Jobs.distributionConcurrency,
        "jobs.roundDistribution.chunkRows" -> GatlingConfig.Jobs.chunkRows,
        "jobs.pollInterval" -> "2 seconds",
        // the test config's short vote gate wait is for the specs; the benchmark and the browser tests vote as
        // production does
        Round.VoteGateWait.Key -> Round.VoteGateWait.DefaultSeconds,
        // round_image's counts recounted in the background, as production does (P2a);
        // -Dgatling.roundCounts.mode=manual for a benchmark that runs the recompute itself
        "roundCounts.mode" -> sys.props.getOrElse("gatling.roundCounts.mode", "background"),
        // P2b: all the jurors' lists from round_image's counts (-Dgatling.roundImage.read=true)
        "roundImage.read" -> sys.props.getOrElse("gatling.roundImage.read", "false").toBoolean,
        // region counts: the contest files page's cache, and the round galleries' counts
        "regions.countCache" -> GatlingConfig.regionCountCache
      ) ++ GatlingConfig.regionCounts.map("gallery.regionCounts" -> _) ++ timingConfig ++ csrfConfig ++ imagesConfig ++
        cspConfig ++ filtersConfig ++ providerConfig(port))
      .overrides(categoryStub.map(GuiceableModule.fromPlayBinding).toSeq: _*)
      .build()
    localApplication = Some(app)
    val server = TestServer(port, app)
    server.start()
    choosePool(app)

    // the app first (its stop hooks stop the job scheduler and the recount timer), then the
    // server and the container; once, from a spec (GatlingFixtureLifecycle) or at the JVM's exit
    GatlingFixtureLifecycle.register { () =>
      try Await.result(app.stop(), Duration(60, "s"))
      finally try server.stop()
        finally container.stop()
    }
    Runtime.getRuntime.addShutdownHook(new Thread(() => GatlingFixtureLifecycle.stop()))

    val cacheKey = GatlingDbCache.cacheKey(GatlingConfig)

    if (GatlingDbCache.exists(cacheKey)) {
      GatlingDbCache.restore(container, cacheKey)
      val uncounted = GatlingDbSetup.uncountedRounds()
      (GatlingDbSetup.loadFromDb(port), uncounted)
    } else {
      val started = System.nanoTime()
      val data = GatlingDbSetup.load(port, GatlingConfig, app.injector.instanceOf[RoundCountsTask].recompute)
      println(f"[GatlingDbSetup] fixture built in ${(System.nanoTime() - started) / 1e9}%.1f s")
      val uncounted = GatlingDbSetup.uncountedRounds()
      // a dump with a round partly counted would be restored by every later run: not saved
      if (uncounted.isEmpty) GatlingDbCache.save(container, cacheKey)
      else println(s"[GatlingDbCache] not saved, rounds not fully counted: ${uncounted.mkString(", ")}")
      (data, uncounted)
    }
  }

  /** ScalikeJDBC's default pool for the run (`-Dgatling.pool`). At start it is always Play's
    * HikariCP pool (db.default.hikaricp, 30 connections), which scalikejdbc.PlayDBApiAdapterModule
    * registers. "small" replaces it with a HikariCP pool of 8 connections (none kept idle, at
    * READ COMMITTED as Play's): the size of the commons-dbcp2 pool of ScalikeJDBC's defaults
    * that scalikejdbc.PlayFixtureModule's PlayInitializer registered until it was dropped from
    * play.modules.enabled (it raced the HikariCP pool, so earlier runs may have used either).
    * That option was "dbcp", until commons-dbcp2 left the build. It is not like-for-like with
    * "small" beyond the size: "dbcp" ran at the server's default, REPEATABLE READ, and a borrow
    * waited 5 s for a connection; "small" runs at READ COMMITTED and waits 30 s. Earlier "dbcp"
    * results compare only roughly. Any other value ("hikari", the default) keeps Play's pool.
    */
  private def choosePool(app: _root_.play.api.Application): Unit = {
    val started = ConnectionPool.get().dataSource.getClass.getName
    require(GatlingConfig.pool != "dbcp",
      "gatling.pool=dbcp is gone with commons-dbcp2: use small (HikariCP, 8 connections)")
    if (GatlingConfig.pool == "small") {
      val c = app.configuration
      ConnectionPool.singleton(_root_.db.scalikejdbc.HikariTestPool(c.get[String]("db.default.url"),
        c.get[String]("db.default.username"), c.get[String]("db.default.password"), name = "gatling-small",
        minimumIdle = 0, maximumPoolSize = 8))
    }
    println(s"[pool] at start: $started; for the run (gatling.pool=${GatlingConfig.pool}): " +
      ConnectionPool.get().dataSource.getClass.getName)
  }

  /** With -Dui.provider=on (the browser tests' server only, [[UiShotsServer]]; not the guides' screenshots, which show
    * the pages without a provider): Google sign-in, offered on `127.0.0.1` only, so that the pages of the base URL's
    * `localhost` stay without it. Nothing reaches Google: the client is invented and the issuer an address nobody
    * listens on, so a page shows its buttons and following one fails.
    */
  private def providerConfig(port: Int): Map[String, Any] =
    if (!sys.props.get("ui.provider").contains("on") || docsPhotos.isDefined) Map.empty
    else
      Map(
        "oauth.scheme" -> "http",
        "oauth.google.issuer" -> "http://127.0.0.1:9",
        "oauth.google.clientId" -> "browser-tests",
        "oauth.google.clientSecret" -> "browser-tests",
        "oauth.google.hosts" -> Seq(s"127.0.0.1:$port")
      )

  /** The CSRF filter skips POSTs too, as the simulations send none of its tokens; with
    * -Dui.csrf=on (the browser tests, browser-test/fixture-server.mjs) it checks them as in
    * production (Play's default whitelist: GET, HEAD, OPTIONS). Lazy, as cspMode.
    */
  private lazy val csrfConfig: Map[String, Any] =
    if (sys.props.get("ui.csrf").contains("on")) { println("[csrf] POSTs checked"); Map.empty }
    else Map("play.filters.csrf.method.whiteList" -> Seq("GET", "HEAD", "OPTIONS", "POST"))

  /** With -Dui.images=stub (the browser tests): the image proxy fetches its thumbnails from a
    * stub in this JVM, which answers every path with one placeholder PNG, instead of from
    * upload.wikimedia.org, and caches them under target/ui-shots/thumbs. The browser tests' Back
    * checks run without Playwright's routes (which turn the browser's cache off), so their
    * thumbnails reach this server's proxy; with the stub it never fetches from Commons.
    */
  /** -Dui.images=docs (the user guides' screenshots only): the photos cached by
    * browser-test/docs-photos.py, which the stub serves instead of the grey placeholder once
    * UiShotsServer has told them the fixture's files (DocsPhotos.Photos.setFixture).
    */
  lazy val docsPhotos: Option[DocsPhotos.Photos] =
    if (!sys.props.get("ui.images").contains("docs")) None
    else Some(DocsPhotos.load(new File("target/docs-photos"), DocsPhotos.lists(sys.props.get("ui.photos"))))

  /** The image proxy's cache of the docs photos' thumbnails: emptied on every docs-mode start, as
    * which photo a file gets depends on the lists, their photos and the fixture.
    */
  // lazy, as cspMode: `data` (above) reads it during initialisation
  private lazy val docsThumbs = new File("target/ui-shots/thumbs-docs")

  private def emptyDocsThumbs(): Unit = {
    import scala.jdk.CollectionConverters._
    val dir = docsThumbs.toPath.toAbsolutePath
    if (Files.isDirectory(dir)) {
      val walk = Files.walk(dir)
      try walk.iterator().asScala.toSeq.sortBy(-_.getNameCount).filter(_ != dir).foreach(Files.delete)
      finally walk.close()
    }
    println(s"[images] emptied $dir")
  }

  private lazy val imagesConfig: Map[String, Any] =
    if (!Set("stub", "docs").exists(sys.props.get("ui.images").contains)) Map.empty
    else {
      val docs = docsPhotos.isDefined
      if (docs) emptyDocsThumbs()
      val png = {
        val image = new BufferedImage(640, 480, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        g.setColor(new Color(120, 140, 160))
        g.fillRect(0, 0, 640, 480)
        g.dispose()
        val out = new ByteArrayOutputStream()
        ImageIO.write(image, "png", out)
        out.toByteArray
      }
      val stub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
      stub.createContext("/",
        exchange => {
          // docs mode: 503 until the fixture's files are known, so nothing is cached unprotected
          val (status, contentType, body) = docsPhotos match {
            case None         => (200, "image/png", png)
            case Some(photos) =>
              photos.photo(exchange.getRequestURI.getPath)
                .fold((503, "text/plain", "docs photos not ready".getBytes(StandardCharsets.UTF_8)))(b =>
                  (200, "image/jpeg", b))
          }
          exchange.getResponseHeaders.set("Content-Type", contentType)
          exchange.sendResponseHeaders(status, body.length.toLong)
          try exchange.getResponseBody.write(body)
          finally exchange.close()
        })
      stub.start()
      val base = s"http://127.0.0.1:${stub.getAddress.getPort}"
      println(s"[images] thumbnails from the ${if (docs) "docs photos" else "stub"} at $base")
      Map(
        "wlxjury.thumbs.wiki-base-url" -> base,
        "wlxjury.thumbs.local-path" -> (if (docs) docsThumbs
                                        else new File("target/ui-shots/thumbs")).getAbsolutePath
      )
    }

  /** With -Dui.csp=production (the screenshot harness's --csp), the production content security
    * policy (play.filters.csp from conf/application.conf, security.ProductionFilters), which the
    * tests' config doesn't include. With -Dui.csp=strict (--csp-strict), that policy with its
    * script-src replaced by this host's files only, without the inline scripts' hashes: the
    * browser then reports each inline script as a violation, which lists them. Either mode also sends the
    * release's report-only policy (`wlxjury.headers.cspReportOnly`, modules.CspReportOnlyFilter: that policy
    * with its own directives in place), whose violations the browser reports without blocking.
    */
  // lazy: `data` (above) builds the app with filtersConfig, which reads it during initialisation
  private lazy val cspMode: Option[String] = sys.props.get("ui.csp").filter(Set("production", "strict"))

  // lazy, as cspMode: the browser fixture's colour set filter, only where UiShotsServer asked for it
  private lazy val fixtureStyle: Boolean = sys.props.get(FixtureStyleFilter.Property).contains("on")

  private def cspConfig: Map[String, Any] =
    cspMode.fold(Map.empty[String, Any]) { mode =>
      val directives = ProductionFilters.cspDirectives.map { case (name, values) =>
        name -> (if (mode == "strict" && name == "script-src") "'self'" else values.mkString(" "))
      }
      println(s"[csp] " + directives.map { case (n, v) => s"$n $v" }.mkString("; "))
      import scala.jdk.CollectionConverters._
      val reportOnly = ProductionFilters.release.getConfig(CspReportOnlyFilter.Key).entrySet.asScala.toSeq
        .map(e => e.getKey -> e.getValue.unwrapped)
      println(s"[csp] report only, in place of the policy's own: " + reportOnly.map { case (n, v) => s"$n $v" }
        .mkString("; "))
      Map("play.filters.csp.nonce.enabled" -> false) ++
        directives.map { case (name, value) => s"play.filters.csp.directives.$name" -> value } ++
        reportOnly.map { case (name, value) => s"${CspReportOnlyFilter.Key}.$name" -> value }
    }

  /** The release's filters in its order (security.ProductionFilters), without the content
    * security policies' (enforced and report-only) unless -Dui.csp is set, with the timing log
    * (modules.RequestTimingFilter) after the sessions' limits if enabled, and, in the browser fixture's server only
    * ([[UiShotsServer]], [[FixtureStyleFilter.Property]]), the browser tests' colour set ([[FixtureStyleFilter]], only
    * for a request with its cookie) after them: the load tests' server runs the release's filters.
    */
  private def filtersConfig: Map[String, Any] = {
    import scala.jdk.CollectionConverters._
    val release = ProductionFilters.release.getStringList("play.filters.enabled").asScala.toSeq
      .filter(f => cspMode.isDefined || !Set("play.filters.csp.CSPFilter", classOf[CspReportOnlyFilter].getName)(f))
    Map("play.filters.enabled" -> release.flatMap { f =>
      if (f == "modules.SessionLifetimeFilter")
        Seq(f) ++ (if (GatlingConfig.timing) Seq("modules.RequestTimingFilter") else Nil) ++
          (if (fixtureStyle) Seq(classOf[FixtureStyleFilter].getName) else Nil)
      else Seq(f)
    })
  }

  /** `-Dgatling.categoryStub=true`: a round's category filter reads its files from the fixture's own
    * category links ([[StubCategoryFiles]]), not from Commons: a measurement of the cut picker with a
    * category filter stays offline. Off by default.
    */
  private def categoryStub: Option[Binding[_]] =
    Option.when(sys.props.get("gatling.categoryStub").contains("true")) {
      println("[categoryStub] a category filter's files from the fixture's category links, not Commons")
      bind[DistributeImages].to[StubCategoryFiles]
    }

  /** The timing log's file, if enabled. */
  private def timingConfig: Map[String, Any] =
    if (!GatlingConfig.timing) Map.empty
    else {
      println(s"[timing] logging requests to ${GatlingConfig.timingFile}")
      Map("timing.file" -> GatlingConfig.timingFile)
    }

  private def freePort(): Int = {
    val s = new ServerSocket(0)
    try s.getLocalPort
    finally s.close()
  }

  val port: Int = data.port
  val baseUrl: String = if (GatlingConfig.external) GatlingConfig.External.baseUrl else s"http://localhost:$port"
  val contestId: Long = data.contestId
  val roundBinaryId: Long = data.roundBinaryId
  val roundRatingId: Long = data.roundRatingId
  val jurors: Seq[(Long, String, String)] = data.jurors
  val organizer: (Long, String, String) = data.organizer
  val imagePageIds: Seq[Long] = data.imagePageIds
  val regions: Seq[String] = data.regions
  val votingPairs: Seq[(Long, Long, Long, Int)] = data.votingPairs

  /** The fixture organizer first, then extra organizer accounts for concurrent sessions.
    * External target: the contest's own organizer accounts, repeated when the flows have
    * more sessions than the contest has organizers (each session logs in on its own).
    */
  val organizers: Seq[(Long, String, String)] =
    if (GatlingConfig.external) {
      val all = organizer +: data.extraOrganizers
      Iterator.continually(all).flatten.take(math.max(GatlingConfig.organizerAccounts, all.size)).toSeq
    } else
      organizer +: GatlingDbSetup.ensureExtraOrganizers(contestId, GatlingConfig.organizerAccounts - 1)

  /** (id, number, name, rates) of the binary and the rated round: saving a round with its
    * own values (RoundManagement) changes nothing.
    */
  val managedRounds: Seq[(Long, Int, String, Int)] = {
    implicit val s: DBSession = AutoSession
    val ids = Seq(roundBinaryId, roundRatingId)
    val byId = sql"SELECT id, number, name, rates FROM round WHERE id IN ($ids)"
      .map(rs => rs.long(1) -> ((rs.long(1), rs.int(2), rs.stringOpt(3).getOrElse(""), rs.int(4)))).list().toMap
    ids.map(byId)
  }

  /** A round's rating (its rates id), which the pages send with each vote (tile-votes.js' `rates`, the large view's
    * vote form's field `rates`): a vote without it is refused, as from a page opened before they sent it.
    */
  def ratesOf(roundId: Long): Int = managedRounds.find(_._1 == roundId).map(_._4).getOrElse(
    sys.error(s"round $roundId is none of the fixture's"))

  /** The rated round's highest rate. */
  val ratedMaxRate: Int =
    managedRounds.find(_._1 == roundRatingId).map(_._4).getOrElse(GatlingConfig.maxRate)

  /** Per juror, the (page, round) pairs the juror has in the two rounds: a vote or a
    * gallery view is of the juror's own images, as a real juror's.
    */
  private val votesByJuror: Map[Long, IndexedSeq[(Long, Long)]] =
    votingPairs.groupBy(_._1).map { case (j, ps) => j -> ps.map(p => (p._2, p._3)).toIndexedSeq }

  /** The juror's rounds among the binary and the rated round. */
  def roundsOf(juryId: Long): Seq[Long] =
    votesByJuror.get(juryId).map(_.map(_._2).distinct.sorted).getOrElse(Nil)

  /** Jurors with images in `round` (in either round when None). */
  def jurorsIn(round: Option[Long]): Seq[(Long, String, String)] =
    jurors.filter(j => round.fold(roundsOf(j._1).nonEmpty)(roundsOf(j._1).contains))

  /** A random vote of the juror (in `round` if given): (pageId, roundId, rate). The rate is
    * random as the round allows: binary 1 or -1, rated 1 to its highest rate.
    */
  def nextVote(juryId: Long, round: Option[Long] = None): (Long, Long, Int) = {
    val own = votesByJuror.getOrElse(juryId, IndexedSeq.empty)
    val ps = round.fold(own)(r => own.filter(_._2 == r))
    val (page, r) = ps(Random.nextInt(ps.size))
    val rate = if (r == roundRatingId) Random.nextInt(ratedMaxRate) + 1 else if (Random.nextBoolean()) 1 else -1
    (page, r, rate)
  }
}
