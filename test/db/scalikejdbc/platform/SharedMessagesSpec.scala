package db.scalikejdbc
package platform

import org.specs2.execute.{AsResult, Result, Skipped}
import play.api.i18n.{DefaultLangs, DefaultMessagesApi, Lang, Langs, MessagesApi}
import play.api.inject.bind
import play.i18n.{Lang => JavaLang, MessagesApi => JavaMessagesApi}
import security.ProductionFilters
import services.imports.{CommonsSource, FakeCommonsSource}
import testkit.{ScopedAppDbSpec, SpecGate}

/** The per-test apps bind the shared app's `Langs` and `MessagesApi` ([[SharedMessages]]),
  * unless their config changes them or their own overrides bind them; beside other specs they refuse a setting whose
  * effect is the JVM's ([[SharedDbApp.jvmWide]]).
  */
class SharedMessagesSpec extends ScopedAppDbSpec {

  private def sharedApi: MessagesApi = { SharedPlayApp.init(); SharedPlayApp.app.injector.instanceOf[MessagesApi] }
  private def sharedLangs: Langs = { SharedPlayApp.init(); SharedPlayApp.app.injector.instanceOf[Langs] }

  "a per-test app" should {
    "bind the shared app's Langs and MessagesApi, beside its own overrides" in {
      testDbAppWith(bind[CommonsSource].toInstance(new FakeCommonsSource(Nil))) { app =>
        (app.injector.instanceOf[MessagesApi] must beTheSameAs(sharedApi)) and
          (app.injector.instanceOf[Langs] must beTheSameAs(sharedLangs)) and
          (app.injector.instanceOf[CommonsSource] must beAnInstanceOf[FakeCommonsSource]) and
          (app.injector.instanceOf[JavaMessagesApi].get(JavaLang.forCode("uk"),
            "round.next.no.files") must_==
            sharedApi("round.next.no.files")(Lang("uk")))
      }
    }

    "keep its own when its config changes the messages' settings" in {
      testDbApp { app =>
        val api = app.injector.instanceOf[MessagesApi]
        (api must not(beTheSameAs(sharedApi))) and (api.langCookieName must_== "TEST_LANG")
      }(Map("play.i18n.langCookieName" -> "TEST_LANG"))
    }

    "keep a MessagesApi its own overrides bind" in {
      val own = new DefaultMessagesApi(Map("default" -> Map("only.here" -> "here")))
      testDbAppWith(bind[MessagesApi].toInstance(own)) { app =>
        app.injector.instanceOf[MessagesApi] must beTheSameAs(own)
      }
    }

    "build its own MessagesApi from a Langs its own overrides bind" in {
      val german = new DefaultLangs(Seq(Lang("de")))
      testDbAppWith(bind[Langs].toInstance(german)) { app =>
        val api = app.injector.instanceOf[MessagesApi]
        (app.injector.instanceOf[Langs] must beTheSameAs(german)) and
          (api must not(beTheSameAs(sharedApi))) and
          (api.preferred(Seq(Lang("uk"))).lang must_== Lang("de"))
      }
    }
  }

  "an app of its own beside other specs" should {
    // the settings' values are the test config's, so an app that a broken check let start changes nothing
    // only sbt's runner takes the JVM's gate (the build's frameworks): another runner (IntelliJ's) holds none, so a
    // spec there is not seen beside others and the refusal can't be checked
    def gated[R: AsResult](r: => R): Result =
      if (SpecGate.jvm.heldShared == 0) Skipped("not run through the JVM's gate (sbt's runner): no spec holds it shared")
      else AsResult(r)

    "be refused by testDbApp with a setting whose effect is the JVM's" in gated {
      testDbApp(_ => ())(Map("wlxjury.sql.slowStatementMillis" -> "1000")) must
        throwA[IllegalArgumentException](message = "wlxjury.sql.slowStatementMillis beside other specs")
    }

    "be refused by ProductionFilters.withAppWith with a setting whose effect is the JVM's" in gated {
      ProductionFilters.withAppWith(Map("scalikejdbc.global.loggingSQLErrors" -> false))(_ => ()) must
        throwA[IllegalArgumentException](message = "scalikejdbc.global.loggingSQLErrors beside other specs")
    }
  }

  "SharedDbApp.jvmWide" should {
    "name the settings whose effect at an app's start is the JVM's or every row's" in {
      SharedDbApp.jvmWide(Map(
        "jobs.mode" -> "background",
        "roundCounts.mode" -> "background",
        "wlxjury.legacyPasswords.retire" -> true,
        "wlxjury.sql.slowStatementMillis" -> "5",
        "scalikejdbc.global.loggingSQLAndTime.enabled" -> "false",
        "play.filters.enabled" -> Seq("modules.SessionLifetimeFilter", "modules.RequestTimingFilter"),
        "play.http.session.secure" -> "true"
      )) === Seq("jobs.mode", "play.filters.enabled", "roundCounts.mode",
        "scalikejdbc.global.loggingSQLAndTime.enabled", "wlxjury.legacyPasswords.retire",
        "wlxjury.sql.slowStatementMillis")
    }

    "leave the app's own settings and the test config's values of the others alone" in {
      SharedDbApp.jvmWide(Map(
        "jobs.mode" -> "inline",
        "roundCounts.mode" -> "manual",
        "wlxjury.legacyPasswords.retire" -> false,
        "play.filters.enabled" -> Seq("modules.SessionLifetimeFilter"),
        "play.http.session.secure" -> "true",
        "rounds.criteria.enabled" -> "false",
        "regions.countCache" -> "false",
        "wlxjury.setup.token" -> "a-token"
      )) must beEmpty
    }

    "be allowed to a spec alone in its JVM, refused beside others" in {
      val wide = Map[String, Any]("jobs.mode" -> "background")
      (SharedDbApp.requireAppScoped(wide, besideOthers = false) must not(throwA[Throwable])) and
        (SharedDbApp.requireAppScoped(wide, besideOthers = true) must throwA[IllegalArgumentException]) and
        (SharedDbApp.requireAppScoped(Map("play.http.session.secure" -> "true"), besideOthers = true) must
          not(throwA[Throwable]))
    }
  }

  "SharedMessages.changesMessages" should {
    "name the settings the i18n providers read, and paths or objects that hold them" in {
      Seq("play.i18n.langs", "play.i18n", "play", "application.langs", "messages.path",
        "play.http.session.path", "play.http.session", "play.http.context") must
        contain((key: String) => SharedMessages.changesMessages(key) must beTrue).forall
    }

    "leave other settings alone" in {
      Seq("play.http.session.secure", "play.http.secret.key", "play.filters.csp.directives",
        "regions.countCache", "wlxjury.allowedHosts", "play.i18nx") must
        contain((key: String) => SharedMessages.changesMessages(key) must beFalse).forall
    }
  }
}
