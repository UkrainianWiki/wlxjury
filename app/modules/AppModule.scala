package modules

import com.google.inject.{AbstractModule, Provides, Singleton}
import controllers.{KOATUU, RouteAccountLinks}
import db.scalikejdbc.SqlLogging
import db.scalikejdbc.{ImageJdbc, PasswordUse, PoolTxRunner, Round, TxRunner}
import db.{ImageRepo, RoundRepo}
import org.scalawiki.MwBot
import play.api.inject.ApplicationLifecycle
import play.api.{Configuration, Environment, Logging}
import services.imports.{
  AnonymousBots,
  CommonsFileCheck,
  CommonsLogin,
  CommonsSource,
  MonumentListSource,
  MwCommonsSource,
  MwMonumentListSource
}
import services.jobs.JobScheduler
import services.oauth.{GoogleProvider, OAuthProviders, OAuthSettings, WikimediaProvider}
import services.{
  AccountLinks,
  CriteriaSwitch,
  LocalImageCacheService,
  PasswordHasher,
  Passwords,
  SMTPOrWikiMail,
  SendMail
}

import scala.concurrent.Future

class AppModule(environment: Environment, configuration: Configuration)
    extends AbstractModule
    with Logging {

  override def configure(): Unit = {
    logger.info("Application has started")
    // before anything (scalawiki's own code included) makes a bot that logs in from the
    // environment: services.imports.AnonymousBots
    AnonymousBots.seed(configuration.get[String]("commons.host"))

    bind(classOf[RoundRepo]).toInstance(Round)
    bind(classOf[ImageRepo]).toInstance(ImageJdbc)
    // where transactions and sessions start (db practices §5.1); a test may bind another runner
    bind(classOf[TxRunner]).toInstance(PoolTxRunner)
    // whether passwords may be used at all (wlxjury.auth.passwords): made here, so that an unknown value, a misspelt
    // key, or off with no provider to sign in with fails the start before the database is touched
    val oauth = new OAuthSettings(configuration)
    val passwords = PasswordUse.from(configuration, oauth.googleConfigured || oauth.wikimediaConfigured)
    bind(classOf[PasswordUse]).toInstance(passwords)
    // what the account mails need of the application: how a mail goes out, if any does (wlxjury.auth.mail: an
    // unknown value fails the start here), and their links' pages
    if (SendMail.isOn(configuration)) bind(classOf[SendMail]).to(classOf[SMTPOrWikiMail])
    else bind(classOf[SendMail]).toInstance(SendMail.Off)
    bind(classOf[AccountLinks]).to(classOf[RouteAccountLinks])
    bind(classOf[CommonsSource]).to(classOf[MwCommonsSource])
    bind(classOf[MonumentListSource]).to(classOf[MwMonumentListSource])
    // eager: started with the app, it takes over the jobs a previous run left
    bind(classOf[JobScheduler]).toProvider(classOf[JobSchedulerProvider]).asEagerSingleton()
    // eager: replaces the legacy password hashes left after their grace period (P8, V81)
    bind(classOf[LegacyPasswordRetirementTask]).asEagerSingleton()
    // eager: keeps round_image's counts in line with the votes in the background (P2a, V89)
    bind(classOf[RoundCountsTask]).asEagerSingleton()
    // eager: checks the Commons login once in the background, for /health/ready's "commons"
    bind(classOf[CommonsLoginStartupCheck]).asEagerSingleton()
    // eager: logs once, in the background, how many accounts depend on a password (modularization P2)
    bind(classOf[PasswordUseStartupReport]).asEagerSingleton()
    // eager: a misspelt or mistyped rounds.criteria setting fails the start (services.CriteriaSwitch)
    bind(classOf[CriteriaSwitch]).asEagerSingleton()

    KOATUU.load()

    // slow and failed statements logged without their bound values
    SqlLogging.install(
      configuration.getOptional[Long](SqlLogging.SlowMillisKey)
        .getOrElse(SqlLogging.DefaultSlowMillis))

    // how long a vote's gate waits for its round (wlxjury.votes.gateWaitSeconds, 3 s): a value out of its bounds
    // (1 to 10 whole seconds) fails the start
    Round.VoteGateWait.install(Round.VoteGateWait.from(configuration.underlying))

    // an invalid jobs.* setting (jobs.statusPollInterval's bounds) fails the start before the migrations run, not
    // only when the scheduler is made (JobSchedulerProvider reads the same settings again)
    JobScheduler.Settings.from(configuration)

    // an invalid wlxjury.thumbs.* setting of the download gate, the decode pool or the downloads (fetches, miss-wait,
    // miss-queue, decoders, rate-per-second, max-attempts, own-file-max-bytes,
    // download-max-bytes, no larger than pekko.http.parsing.max-to-strict-bytes, parallelism) fails the start, not the first thumbnail (the cache reads
    // the same settings again)
    LocalImageCacheService.Limits.from(configuration)

    // an invalid bcrypt.* setting fails the start, not the first sign-in
    val hashing = PasswordHasher.Settings.from(configuration.underlying)
    // one hasher for the application: its turns are the limit
    bind(classOf[Passwords]).toInstance(
      if (passwords.installation) PasswordHasher.default else new Passwords.Off(hashing.maxQueued))
  }

  /** The providers a client is configured for. Made here and not asked of Guice, which in production makes every
    * singleton it knows of at start: nothing runs of one that isn't configured.
    */
  @Provides @Singleton
  def oauthProviders(settings: OAuthSettings): OAuthProviders =
    new OAuthProviders(
      Option.when(settings.googleConfigured)(new GoogleProvider(settings)).toSeq ++
        Option.when(settings.wikimediaConfigured)(new WikimediaProvider(settings)),
      settings.maxConcurrent)

  /** The Commons bot. `MwBot.fromHost` keeps one per host, so the session [[CommonsLogin]]
    * logs in is the one every request uses, [[controllers.Global.commons]]'s included (both
    * `commons.wikimedia.org`). Created anonymous ([[AnonymousBots]]): scalawiki's default
    * would log it in at once as `SCALAWIKI_LOGIN` / `SCALAWIKI_PASSWORD` from the
    * environment, in tests too. The app's only account is `commons.user`, through
    * [[CommonsLogin]].
    */
  @Provides
  def bot: MwBot = AnonymousBots.bot(configuration.get[String]("commons.host"))

  /** One for the app: it keeps what the session is between import steps. No account in
    * Mode.Test unless `commons.allowTestLogin` ([[CommonsLogin.credentials]]).
    */
  @Provides @Singleton
  def commonsLogin(bot: MwBot): CommonsLogin =
    new CommonsLogin(bot, CommonsLogin.credentials(configuration, environment.mode))

  /** One for the app: it batches the checks of all requests and keeps their answers. */
  @Provides @Singleton
  def commonsFileCheck(source: CommonsSource, lifecycle: ApplicationLifecycle): CommonsFileCheck = {
    val check = new CommonsFileCheck(source)
    lifecycle.addStopHook(() => Future.successful(check.stop()))
    check
  }
}
