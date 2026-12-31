package modules

import com.google.inject.{Injector, Key}
import db.Migrations
import db.scalikejdbc.MapperColumns
import play.api.inject.{Binding, Module}
import play.api.{Configuration, Environment}
import scalikejdbc.PlayDBApiAdapter

import javax.inject.{Inject, Singleton}

/** Runs the database migrations when the app starts ([[db.Migrations.onStart]]), then reads every mapper's column
  * names ([[MapperColumns.loadAtStart]]): an eager singleton (DatabaseMigrationsModule), built before the app serves,
  * so `/health/ready` answers only after both. Its place among the modules orders nothing: Guice
  * builds an eager provider binding (the job scheduler's) before an earlier module's eager
  * singleton, and in Prod's PRODUCTION stage Play builds the router and its controllers early.
  * What uses the database at the start takes this as a constructor dependency, so it is built
  * after the migrations have run and the column names are read: [[JobSchedulerProvider]],
  * [[LegacyPasswordRetirementTask]], [[RoundCountsTask]], [[PasswordUseStartupReport]] (modules.MigrationOrderSpec). A new one must do the same.
  *
  * The column names are read through ScalikeJDBC's default pool, which `PlayDBApiAdapter` registers at its
  * construction (Play's pool): it is built first here, since Guice doesn't order it before this either. An app
  * without it (the tests' `SharedDbApp`, which keeps the shared test pool as the default) reads through that pool.
  */
@Singleton
class DatabaseMigrations @Inject() (configuration: Configuration, environment: Environment, injector: Injector) {
  Migrations.onStart(configuration, environment.mode)
  if (configuration.has("db.default.url")) {
    Option(injector.getExistingBinding(Key.get(classOf[PlayDBApiAdapter]))).foreach(_.getProvider.get())
    MapperColumns.loadAtStart()
  }
}

class DatabaseMigrationsModule extends Module {
  override def bindings(environment: Environment, configuration: Configuration): Seq[Binding[_]] =
    Seq(bind[DatabaseMigrations].toSelf.eagerly())
}
