package deployment

import ch.qos.logback.classic.joran.JoranConfigurator
import ch.qos.logback.classic.{Level, LoggerContext}
import ch.qos.logback.core.status.Status
import com.typesafe.config.{Config, ConfigException, ConfigFactory, ConfigParseOptions, ConfigResolveOptions}
import controllers.{GalleryView, RoundList, Theme, ThemeCookies}
import db.Migrations
import db.scalikejdbc.{Round, User}
import modules.AllowedHosts
import org.apache.pekko.stream.testkit.NoMaterializer
import org.mariadb.jdbc.{Configuration => DriverConfiguration}
import org.specs2.mutable.Specification
import org.w3c.dom.Element
import play.api.http.{HttpConfiguration, HttpErrorHandler}
import play.api.libs.crypto.CookieSignerProvider
import play.api.libs.streams.Accumulator
import play.api.mvc.{
  DefaultFlashCookieBaker,
  DefaultSessionCookieBaker,
  EssentialAction,
  Flash,
  RequestHeader,
  Result,
  Results,
  Session
}
import play.api.test.FakeRequest
import play.api.{Configuration, Environment, Mode}
import play.filters.csp.CSPConfig
import play.filters.hosts.AllowedHostsFilter
import security.ProductionFilters
import services.AllowedHostNames

import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory
import scala.concurrent.duration._
import scala.concurrent.{Await, Future}
import scala.jdk.CollectionConverters._

class ProductionConfigSpec extends Specification {
  sequential

  private def production = ConfigFactory.parseFile(new File("conf/wlxjury/production.conf"))
    .withFallback(ConfigFactory.defaultReference())
  private val variables = Map(
    "WLXJURY_DB_HOST" -> "localhost:3307", "WLXJURY_DB" -> "jury_copy",
    "WLXJURY_DB_USER" -> "jury", "WLXJURY_DB_PASSWORD" -> "space $ # ` \\ \" password",
    "PLAY_HTTP_SECRET_KEY" -> "an-existing-signing-key-at-least-32-bytes",
    "WLXJURY_ALLOWED_HOSTS" -> "jury.example.org, jury.example.net")
  private def resolved(vars: Map[String, String]) = ConfigFactory.parseMap(vars.asJava)
    .withFallback(production).resolve(ConfigResolveOptions.noSystem())

  /** production.conf over the release's own conf/application.conf: on the test classpath,
    * `classpath("application.conf")` is test/resources/application.conf, which has neither the
    * content security policy nor the release's filter settings.
    */
  private def releaseConfig(vars: Map[String, String] = variables): Config = {
    val conf = new URLClassLoader(Array(new File("conf").toURI.toURL), null)
    ConfigFactory.parseMap(vars.asJava)
      .withFallback(ConfigFactory.parseFile(new File("conf/wlxjury/production.conf"),
        ConfigParseOptions.defaults().setClassLoader(conf)))
      .withFallback(ConfigFactory.defaultReference())
      .resolve(ConfigResolveOptions.noSystem())
  }

  /** The status for a request with `host`, through the filter as the production app builds it
    * (modules.AllowedHostsModule), before an action that answers 200, with an error handler that
    * answers the status it's given.
    */
  private def hostStatus(config: Config, host: String, path: String = "/"): Int = {
    val errors = new HttpErrorHandler {
      def onClientError(request: RequestHeader, statusCode: Int, message: String): Future[Result] =
        Future.successful(Results.Status(statusCode))
      def onServerError(request: RequestHeader, exception: Throwable): Future[Result] =
        Future.successful(Results.InternalServerError)
    }
    val filter = AllowedHostsFilter(AllowedHosts.config(Configuration(config), Mode.Prod), errors)
    val ok = EssentialAction(_ => Accumulator.done(Results.Ok))
    val result = filter(ok)(FakeRequest("GET", path).withHeaders("Host" -> host)).run()(NoMaterializer)
    Await.result(result, 10.seconds).header.status
  }

  "the external production configuration" should {
    "require the signing key even though the included app has a development default" in {
      resolved(variables - "PLAY_HTTP_SECRET_KEY") must throwA[ConfigException.UnresolvedSubstitution]
    }
    "inherit READ COMMITTED for the pool from the release (W1 of the write-path plan)" in {
      releaseConfig().getString("db.default.hikaricp.transactionIsolation") mustEqual "TRANSACTION_READ_COMMITTED"
    }
    "require DB credentials and preserve special characters without shell expansion" in {
      resolved(variables).getString("db.default.password") mustEqual variables("WLXJURY_DB_PASSWORD")
      resolved(variables - "WLXJURY_DB_PASSWORD") must throwA[ConfigException.UnresolvedSubstitution]
    }
    "inherit release defaults, migrate automatically, validate history and prohibit baselining or cleaning" in {
      val config = resolved(variables)
      config.getInt("db.default.hikaricp.maximumPoolSize") mustEqual 30
      config.getBoolean("db.default.migration.auto") must beTrue
      config.getBoolean("db.default.migration.validateOnMigrate") must beTrue
      config.getBoolean("db.default.migration.initOnMigrate") must beFalse
      config.getBoolean("db.default.migration.cleanDisabled") must beTrue
      config.getBoolean("db.default.migration.cleanOnValidationError") must beFalse
      config.getStringList("db.default.migration.ignoreMigrationPatterns").asScala must beEmpty
    }

    "have the driver read table metadata of the app's database only (nullDatabaseMeansCurrent, db §5.6a)" in {
      // production.conf's own URL, and the release default's (development), as the driver parses them
      val release = ConfigFactory.parseMap(variables.asJava)
        .withFallback(ConfigFactory.parseFile(new File("conf/application.conf")))
        .resolve(ConfigResolveOptions.noSystem())
      forall(Seq(releaseConfig(), release)) { config =>
        DriverConfiguration.parse(config.getString("db.default.url")).nullDatabaseMeansCurrent() must beTrue
      }
    }

    "be read by db.Migrations as the settings db.migrations.FlywayUpgradeSpec upgrades with" in {
      Migrations.Settings.fromConfig(Configuration(releaseConfig())) mustEqual Migrations.Settings(auto = true)
    }
  }

  "the allowed hosts in production" should {
    "require the jury's host names" in {
      resolved(variables - "WLXJURY_ALLOWED_HOSTS") must throwA[ConfigException.UnresolvedSubstitution]
      releaseConfig(variables - "WLXJURY_ALLOWED_HOSTS") must throwA[ConfigException.UnresolvedSubstitution]
    }

    "turn the filter on, with the module that reads wlxjury.allowedHosts" in {
      val config = releaseConfig()
      config.getStringList("play.filters.enabled").asScala must contain("play.filters.hosts.AllowedHostsFilter")
      config.getStringList("play.filters.disabled").asScala must not(
        contain(beEqualTo("play.filters.hosts.AllowedHostsFilter")))
      config.getStringList("play.modules.enabled").asScala must contain("modules.AllowedHostsModule")
      config.getStringList("play.modules.disabled").asScala must contain("play.filters.hosts.AllowedHostsModule")
    }

    "allow the configured names only (no loopback names, not Play's *.local)" in {
      AllowedHosts.config(Configuration(releaseConfig()), Mode.Prod).allowed must_==
        Seq("jury.example.org", "jury.example.net")
    }

    "refuse an unknown or loopback Host with a 400 and pass a configured one, on a route without anyhost" in {
      val config = releaseConfig()
      hostStatus(config, "jury.example.org") must_== 200
      hostStatus(config, "JURY.example.net:443") must_== 200
      // Apache's default vhost passes these through: only the readiness route (+ anyhost,
      // controllers.site.http.AllowedHostsSpec) answers them
      hostStatus(config, "127.0.0.1:9000") must_== 400
      hostStatus(config, "localhost") must_== 400
      hostStatus(config, "other.example") must_== 400
      hostStatus(config, "jury.example.org.evil.example") must_== 400
      hostStatus(config, "printer.local") must_== 400
      hostStatus(config, "") must_== 400
    }
  }

  "the cookies in production" should {
    lazy val http = HttpConfiguration.fromConfiguration(Configuration(releaseConfig()), Environment.simple())
    lazy val signer = new CookieSignerProvider(http.secret).get

    "be Secure: the session, the flash and the language cookie" in {
      new DefaultSessionCookieBaker(http.session, http.secret, signer)
        .encodeAsCookie(Session(Map("username" -> "juror@example.org"))).secure must beTrue
      new DefaultFlashCookieBaker(http.flash, http.secret, signer)
        .encodeAsCookie(Flash(Map("message" -> "saved"))).secure must beTrue
      releaseConfig().getBoolean("play.i18n.langCookieSecure") must beTrue
    }

    "be Secure: the theme cookie, which follows the session cookie" in {
      new ThemeCookies(http.session).cookie(Theme.Dark).secure must beTrue
    }

    "be Secure: the galleries' sort cookies, which follow the session cookie" in {
      // GalleryController passes play.http.session.secure to RoundList.remembered
      val secure = releaseConfig().getBoolean("play.http.session.secure")
      val juror = User("Juror", "juror@example.org", id = Some(3), roles = Set("jury"), contestId = Some(1))
      val rated = Round(id = Some(8), number = 1, contestId = 1, active = true, rates = Round.ratesById(5))
      // the juror's own gallery, in an order the URL names (SortCookie)
      implicit val request: RequestHeader = FakeRequest("GET", "/gallery/round/8/user/3/page/1?sort=rate")
      val cookie = RoundList.remembered(RoundList.parse(rated, juror, 3, "all", GalleryView.Gallery), juror, secure)
      cookie.map(_.name) must beSome(RoundList.SortCookie)
      cookie.map(_.secure) must beSome(true)
    }

    "trust X-Forwarded-Proto from Apache on loopback only" in {
      releaseConfig().getStringList("play.http.forwarded.trustedProxies").asScala must
        containTheSameElementsAs(Seq("127.0.0.1", "::1"))
    }
  }

  "the security headers and CSRF in production (security batch S7)" should {
    "be the release's: production.conf changes none of the filters' settings" in {
      val release = ProductionFilters.release
      // play.filters.csrf as a whole differs: its cookie follows play.http.session.secure
      forall(Seq("play.filters.enabled", "play.filters.disabled", "play.filters.csp", "play.filters.headers",
        "play.filters.csrf.header", "wlxjury.headers")) { path =>
        releaseConfig().getValue(path).unwrapped() must_== release.getValue(path).unwrapped()
      }
    }

    "send the content security policy through Play's CSPFilter, not the deprecated key" in {
      releaseConfig().getIsNull("play.filters.headers.contentSecurityPolicy") must beTrue
      releaseConfig().getStringList("play.filters.enabled").asScala must contain("play.filters.csp.CSPFilter")
      CSPConfig.fromConfiguration(Configuration(releaseConfig())).directives
        .map(d => s"${d.name} ${d.value}").mkString("; ") must_== ProductionFilters.cspHeader
    }

    "check the CSRF token of every POST, with cookies or without (N6)" in {
      releaseConfig().getIsNull("play.filters.csrf.header.protectHeaders") must beTrue
    }
  }

  "the production logback (conf/logback-production.xml, shipped in the release)" should {
    val source = new File("conf/logback-production.xml")
    lazy val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(source)
    def elements(name: String) = {
      val nodes = xml.getElementsByTagName(name)
      (0 until nodes.getLength).map(nodes.item(_).asInstanceOf[Element])
    }
    def text(name: String) = elements(name).map(_.getTextContent.trim)
    lazy val levels = elements("logger").map(e => e.getAttribute("name") -> e.getAttribute("level")).toMap

    "be the only production copy: no conf/wlxjury/logback.xml beside it" in {
      source.isFile must beTrue
      new File("conf/wlxjury/logback.xml").exists must beFalse
    }

    "neither rescan itself nor print logback's own status (no scan or debug attribute)" in {
      val root = xml.getDocumentElement
      root.getTagName must_== "configuration"
      root.hasAttribute("scan") must beFalse
      root.hasAttribute("scanPeriod") must beFalse
      root.hasAttribute("debug") must beFalse
    }

    "write to /var/log/wlxjury, rolled and capped, and to the console (the journal)" in {
      text("file") must_== Seq("/var/log/wlxjury/application.log")
      text("fileNamePattern") must_== Seq("/var/log/wlxjury/application.%d{yyyy-MM-dd}.%i.log.gz")
      text("maxFileSize") must_== Seq("50MB")
      text("maxHistory") must_== Seq("30")
      text("totalSizeCap") must_== Seq("1GB")
      elements("root") must haveSize(1)
      val root = elements("root").head
      root.getAttribute("level") must_== "WARN"
      val refs = root.getElementsByTagName("appender-ref")
      (0 until refs.getLength).map(refs.item(_).asInstanceOf[Element].getAttribute("ref")) must
        containTheSameElementsAs(Seq("STDOUT", "FILE"))
    }

    "enable the app's INFO loggers and silence the noisy or value-quoting ones" in {
      levels must havePairs("application" -> "INFO", "coi" -> "INFO", "services.ApiTokenService" -> "INFO",
        "db.scalikejdbc.MapperColumns" -> "INFO", "play.filters.hosts.AllowedHostsFilter" -> "ERROR",
        "play.filters.CSRF" -> "ERROR",
        "org.mariadb.jdbc" -> "ERROR")
      levels.values.toSeq must not(contain(beEqualTo("DEBUG")))
      levels.values.toSeq must not(contain(beEqualTo("TRACE")))
    }

    "enable the support diagnostics' INFO loggers, and keep round.counts at WARN (D-0b)" in {
      levels must havePairs("services.imports" -> "INFO", "services.jobs" -> "INFO",
        "security.account" -> "INFO", "security.roles" -> "INFO", "round.admin" -> "INFO",
        "round.access" -> "INFO")
      levels.get("round.counts") must beNone // the root's WARN
    }

    "be read by logback without errors" in {
      val directory = Files.createTempDirectory("logback-production")
      val copy = directory.resolve("logback.xml").toFile
      val content = Files.readString(source.toPath)
        .replace("/var/log/wlxjury", directory.toString.replace('\\', '/'))
      Files.write(copy.toPath, content.getBytes("UTF-8"))
      val context = new LoggerContext
      try {
        val configurator = new JoranConfigurator
        configurator.setContext(context)
        configurator.doConfigure(copy)
        val errors = context.getStatusManager.getCopyOfStatusList.asScala
          .filter(_.getLevel >= Status.WARN).map(_.getMessage)
        errors must beEmpty
        context.getLogger("coi").getEffectiveLevel must_== Level.INFO
        // the class loggers under the packages: the import handler's summary and the scheduler's
        context.getLogger(
          "services.imports.ImageImportHandler").getEffectiveLevel must_== Level.INFO
        context.getLogger("services.jobs.JobScheduler").getEffectiveLevel must_== Level.INFO
        context.getLogger("round.access").getEffectiveLevel must_== Level.INFO
        // the start's column_names_loaded line
        context.getLogger("db.scalikejdbc.MapperColumns").getEffectiveLevel must_== Level.INFO
        context.getLogger("round.counts").getEffectiveLevel must_== Level.WARN
        context.getLogger("services.distribution.RoundDistributionHandler").getEffectiveLevel must_==
          Level.WARN
        context.getLogger("play.api.Play").getEffectiveLevel must_== Level.WARN
      } finally context.stop()
    }
  }

  "modules.AllowedHosts" should {
    def config(entries: (String, Any)*) = Configuration(ConfigFactory.parseMap((Map[String, Any](
      "play.filters.hosts.allowed" -> List("127.0.0.1").asJava,
      "play.filters.hosts.routeModifiers.whiteList" -> List("anyhost").asJava,
      "play.filters.hosts.routeModifiers.blackList" -> List.empty[String].asJava
    ) ++ entries).asJava))

    "refuse to start in production without a host name" in {
      AllowedHosts.config(config(), Mode.Prod) must throwA[IllegalStateException](message = "WLXJURY_ALLOWED_HOSTS")
      AllowedHosts.config(config("wlxjury.allowedHosts" -> " , "), Mode.Prod) must throwA[IllegalStateException]
    }

    "take Play's list alone in development and tests" in {
      AllowedHosts.config(config(), Mode.Dev).allowed must_== Seq("127.0.0.1")
      AllowedHosts.config(config(), Mode.Test).allowed must_== Seq("127.0.0.1")
    }

    "split the names by commas and spaces" in {
      AllowedHostNames.parse(" jury.example.org,jury.example.net  .wle.example\tjury.example.org:8443 ") must_==
        Seq("jury.example.org", "jury.example.net", ".wle.example", "jury.example.org:8443")
    }

    "refuse what isn't a host name, the match-all \".\" included" in {
      forall(Seq(".", "*", "jury.example.org/", "https://jury.example.org", "a..b", "-a.example", "a.example:x")) {
        bad =>
          AllowedHostNames.parse("jury.example.org," + bad) must throwA[IllegalArgumentException]
      }
    }

    "refuse a suffix of one label, which would allow a whole top-level domain" in {
      AllowedHostNames.parse(".wle.example") must_== Seq(".wle.example")
      forall(Seq(".org", ".ua", ".localhost")) { bad =>
        AllowedHostNames.parse("jury.example.org," + bad) must throwA[IllegalArgumentException](
          message = "suffix of one label")
      }
    }

    "refuse a default port, which browsers leave out of Host, so the name would never match" in {
      AllowedHostNames.parse("jury.example.org:8443") must_== Seq("jury.example.org:8443")
      forall(Seq("jury.example.org:443", "jury.example.org:80", ".example.org:443")) { bad =>
        AllowedHostNames.parse(bad) must throwA[IllegalArgumentException](message = "default port")
      }
    }
  }
}
