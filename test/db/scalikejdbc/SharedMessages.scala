package db.scalikejdbc

import com.google.inject.spi.Elements
import com.google.inject.util.{Modules => GuiceModules}
import com.google.inject.{Binding, Key, Module => GuiceModule}
import play.api.i18n.{Langs, MessagesApi}
import play.api.inject.bind
import play.api.inject.guice.{BinderOption, GuiceableModule}
import play.api.{Configuration, Environment}

import scala.jdk.CollectionConverters._

/** One `Langs` and one `MessagesApi` for the test apps of a JVM: the shared app's
  * ([[SharedPlayApp]]).
  *
  * Play's `I18nModule` binds both through providers that every app runs again, and
  * `DefaultMessagesApiProvider` reads and parses the four `conf/messages.*` files each time
  * (`loadAllMessages`): about 190 ms of a per-test app's start. The files don't change during a
  * run, and every test app reads them from the same class path. So a per-test app
  * ([[PlayTestDb.testDbAppWith]], `testDbApp` with a config) and `security.ProductionFilters`' apps
  * bind the shared app's two instances ([[overrides]]). `Langs` and `MessagesApi` come from the
  * same app, so they agree; Play's Java `play.i18n.Langs` and `play.i18n.MessagesApi` are built
  * from them as usual.
  *
  * An app keeps its own when:
  *  - its config sets one of [[Paths]], the settings the two providers read (the languages, the
  *    messages' path, the language cookie, and the session cookie's path and domain, which that
  *    cookie takes), deprecated names included. A spec that tests the loading of the messages
  *    sets one of them, e.g. `play.i18n.path`, or builds its own app with `GuiceApplicationBuilder`;
  *  - a spec's own overrides bind `Langs`: then it shares neither, and Play's provider builds its
  *    `MessagesApi` from that `Langs`, so the two agree ([[layered]]);
  *  - a spec's own overrides bind `MessagesApi`: they are laid over the shared bindings
  *    ([[layered]]), so the spec's wins.
  */
object SharedMessages {

  /** The config paths that change what an app's `Langs` or `MessagesApi` is. */
  val Paths: Seq[String] = Seq(
    "play.i18n", "application.langs", "application.lang", "messages.path",
    "play.http.session.path", "play.http.session.domain", "session.domain",
    "play.http.context", "application.context"
  )

  /** Whether setting `key` (a path, or an object that holds paths) changes one of [[Paths]]. */
  def changesMessages(key: String): Boolean =
    Paths.exists(path => key == path || key.startsWith(path + ".") || path.startsWith(key + "."))

  /** The overrides to build an app with: `overrides` over the shared `Langs` and `MessagesApi`,
    * or `overrides` alone when one of `configKeys` (the config the app adds to the test config)
    * changes the messages.
    */
  def overrides(configKeys: Iterable[String], overrides: Seq[GuiceableModule]): Seq[GuiceableModule] =
    if (configKeys.exists(changesMessages)) overrides
    else Seq(layered(shared, overrides))

  private lazy val shared: GuiceableModule = {
    SharedPlayApp.init()
    val injector = SharedPlayApp.app.injector
    GuiceableModule.fromPlayBindings(Seq(
      bind[Langs].toInstance(injector.instanceOf[Langs]),
      bind[MessagesApi].toInstance(injector.instanceOf[MessagesApi])
    ))
  }

  /** `over` laid over `under` in one module: a key bound in both takes `over`'s binding. When
    * `over` binds `Langs`, `under` is left out: the shared `MessagesApi` keeps the shared app's
    * languages, so the app's own provider builds one from the overridden `Langs`.
    */
  private def layered(under: GuiceableModule, over: Seq[GuiceableModule]): GuiceableModule =
    new GuiceableModule {
      def guiced(env: Environment, conf: Configuration, binderOptions: Set[BinderOption]): Seq[GuiceModule] = {
        def toGuice(modules: Seq[GuiceableModule]): Seq[GuiceModule] =
          GuiceableModule.guiced(env, conf, binderOptions)(modules)
        val own = toGuice(over)
        if (binds(own, classOf[Langs])) own
        else Seq(GuiceModules.`override`(toGuice(Seq(under)).asJava).`with`(own.asJava))
      }

      def disable(classes: Seq[Class[_]]): GuiceableModule =
        layered(under.disable(classes), over.map(_.disable(classes)))
    }

  /** Whether `modules` bind `cls` (its plain key, as Play's own bindings use). */
  private def binds(modules: Seq[GuiceModule], cls: Class[_]): Boolean =
    Elements.getElements(modules.asJava).asScala.exists {
      case binding: Binding[_] => binding.getKey == Key.get(cls)
      case _                   => false
    }
}
