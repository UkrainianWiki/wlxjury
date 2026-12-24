package modules

import play.api.Configuration
import play.api.db.DBApi
import play.api.inject.ApplicationLifecycle
import services.distribution.{
  RoundConflictsHandler,
  RoundDistributionHandler,
  RoundImageCheckHandler,
  RoundMembershipHandler,
  RoundRebalanceHandler,
  RoundSourcePreviewHandler
}
import services.imports.{
  AuthorNormalizeHandler,
  FirstUploadBackfillHandler,
  ImageImportHandler,
  MonumentListImportHandler
}
import services.jobs.JobScheduler
import services.series.ReuseScanHandler
import services.{AccountJoinHandler, ThumbPrefetchHandler, ThumbSwitchHandler}

import javax.inject.{Inject, Provider, Singleton}
import scala.concurrent.Future

/** The app's [[JobScheduler]], with a handler per job kind, started with the app (it
  * recovers the jobs an earlier run left) and stopped before the database: the DBApi is
  * injected so that its stop hook, registered before this one, runs after it.
  *
  * `migrations` is injected so that the database is migrated before the scheduler starts:
  * Guice doesn't order eager bindings by module (modules.MigrationOrderSpec).
  */
@Singleton
class JobSchedulerProvider @Inject() (
    migrations: DatabaseMigrations,
    config: Configuration,
    lifecycle: ApplicationLifecycle,
    dbApi: DBApi,
    roundDistribution: RoundDistributionHandler,
    imageImport: ImageImportHandler,
    monumentLists: MonumentListImportHandler,
    roundImageCheck: RoundImageCheckHandler,
    authorNormalize: AuthorNormalizeHandler,
    firstUploadBackfill: FirstUploadBackfillHandler,
    roundRebalance: RoundRebalanceHandler,
    accountJoin: AccountJoinHandler,
    reuseScan: ReuseScanHandler,
    sourcePreview: RoundSourcePreviewHandler,
    membership: RoundMembershipHandler,
    conflicts: RoundConflictsHandler,
    thumbSwitch: ThumbSwitchHandler,
    thumbPrefetch: ThumbPrefetchHandler
) extends Provider[JobScheduler] {

  lazy val get: JobScheduler = {
    val scheduler = new JobScheduler(
      Seq(roundDistribution, imageImport, monumentLists, roundImageCheck, authorNormalize,
        firstUploadBackfill, roundRebalance, accountJoin, reuseScan, sourcePreview, membership, conflicts, thumbSwitch,
        thumbPrefetch),
      JobScheduler.Settings.from(config))
    scheduler.start()
    lifecycle.addStopHook(() => Future.successful(scheduler.stop()))
    scheduler
  }
}
