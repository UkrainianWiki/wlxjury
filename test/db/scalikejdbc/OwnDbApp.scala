package db.scalikejdbc

import play.api.Application
import testkit.LiveWikimedia

import scala.util.{Failure, Try}

/** An app with `config` that a spec's examples share, for a config key the shared app doesn't have
  * (testing practices §2.6): started at its first use, the shared database truncated before each
  * example, stopped by [[stop]] (the spec's `afterAll`). So the app starts once per spec instead of
  * once per example, as `testDbApp`'s implicit config map does. As [[security.ProductionFilters.OwnApp]],
  * without the release's filters. For a `sequential` spec: the examples share the app.
  *
  * Like the shared app, it keeps no answer of Wikimedia's from one example to the next
  * ([[SharedPlayApp.forgetAnswers]]), and its sources are the swappable ones ([[testkit.SharedWikimedia.under]]):
  * without the example's fakes (`SharedWikimedia.set` in the body, after the cleanup) they refuse.
  */
final class OwnDbApp(config: Map[String, String]) {
  private var app: Option[Application] = None

  def apply[T](body: Application => T): T = {
    val started = synchronized {
      app.getOrElse {
        SharedTestDb.init()
        val built = PlayTestDb.build(config, Nil)
        app = Some(built)
        built
      }
    }
    require(!started.actorSystem.whenTerminated.isCompleted,
      "an OwnDbApp's app was stopped by a spec: never use running(app) or app.stop() on it, only stop()")
    SharedTestDb.truncateAll()
    SharedPlayApp.forgetAnswers(started)
    LiveWikimedia.checked(body(started))
  }

  def stop(): Unit = synchronized {
    try app.foreach(PlayTestDb.stop)
    finally app = None
  }
}

object OwnDbApp {

  /** Stops each of `apps`, also when stopping one fails (else the rest would keep their pools for the
    * rest of the fork), then throws the first failure.
    */
  def stopAll(apps: Iterable[OwnDbApp]): Unit =
    apps.toList.map(app => Try(app.stop())).collectFirst { case Failure(e) => e }.foreach(e => throw e)
}
