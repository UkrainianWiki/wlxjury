package db.scalikejdbc

import play.api.Application

/** An app with `config` that a spec's examples share, for a config key the shared app doesn't have
  * (testing practices §2.6): started at its first use, the shared database truncated before each
  * example, stopped by [[stop]] (the spec's `afterAll`). So the app starts once per spec instead of
  * once per example, as `testDbApp`'s implicit config map does. As [[security.ProductionFilters.OwnApp]],
  * without the release's filters. For a `sequential` spec: the examples share the app.
  *
  * Like the shared app, it keeps no answer of Wikimedia's from one example to the next
  * ([[SharedPlayApp.forgetAnswers]]); its sources are the app's own (live, anonymous), not the
  * swappable ones.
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
    SharedTestDb.truncateAll()
    SharedPlayApp.forgetAnswers(started)
    body(started)
  }

  def stop(): Unit = synchronized {
    app.foreach(PlayTestDb.stop)
    app = None
  }
}
