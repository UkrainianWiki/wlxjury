package db.scalikejdbc
package platform

import play.api.i18n.{DefaultLangs, DefaultMessagesApi, Lang, Langs, MessagesApi}
import play.api.inject.bind
import play.i18n.{Lang => JavaLang, MessagesApi => JavaMessagesApi}
import services.imports.{CommonsSource, FakeCommonsSource}
import testkit.{AppDbSpec, SerialGroup}

/** The per-test apps bind the shared app's `Langs` and `MessagesApi` ([[SharedMessages]]),
  * unless their config changes them or their own overrides bind them.
  */
class SharedMessagesSpec extends AppDbSpec with SerialGroup {
  override protected def serialReason: String =
    "builds and stops a Play app of its own"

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
