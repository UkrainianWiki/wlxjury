package controllers
package account.signin

import db.scalikejdbc.{PasswordUse, PoolTxRunner, User}
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import org.specs2.specification.BeforeEach
import play.api.mvc._
import play.api.test._
import play.api.{Application, Configuration}
import services.oauth._
import testkit.{AccountTestSupport, AppDbSpecBase, Unique}

import java.net.URI
import scala.concurrent.Future

/** Fake Google and Wikimedia providers, the settings that offer them on [[Host]] and a controller on them, for the
  * specs of [[OAuthController]]'s flows: no call leaves the JVM (the real ones are tested against a local fake,
  * ProvidersSpec).
  */
trait FakeOAuth extends AccountTestSupport with BeforeEach { this: AppDbSpecBase =>

  // the sign-ins' subjects ((provider, subject) is user_identity's key) and the wiki accounts of the example's own
  // (testing practices §1.9a): other examples' identities and accounts stay (§2.1a)
  @volatile private var tag = ""
  override protected def before: Any = tag = Unique.tag()
  protected def subj(subject: String): String = subject + tag
  protected def wiki(name: String): String = name + tag

  protected implicit def materializer(implicit app: Application): Materializer = app.materializer

  protected val Host = "jury.example.org"
  protected val Other = "jury.other.example"

  /** Signs in whoever `profile` says, for the code "good-code". */
  protected class FakeProvider(val id: String) extends OAuthProvider {
    @volatile var profile: ExternalProfile = ExternalProfile(id, "nobody")
    @volatile var exchanges = 0

    def authorizationUri(client: OAuthClient, redirectUri: URI, flow: OAuthFlow): URI =
      URI.create(s"https://$id.example/authorize?client_id=${client.clientId}&state=${flow.state.getValue}&redirect_uri=$redirectUri")

    def exchange(client: OAuthClient, redirectUri: URI, code: String, flow: OAuthFlow): ExternalProfile = {
      exchanges += 1
      if (code == "good-code") profile
      else if (code == "boom-code") throw new IllegalStateException("database down")
      else throw new OAuthException("token error: invalid_grant")
    }
  }

  protected val google = new FakeProvider(OAuthProviders.Google)
  protected val wikimedia = new FakeProvider(OAuthProviders.Wikimedia)

  protected val settings = new OAuthSettings(
    Configuration.from(
      Map(
        "oauth.google.clientId" -> "google-client",
        "oauth.google.clientSecret" -> "google-secret",
        "oauth.google.hosts" -> Seq(Host),
        "oauth.wikimedia.clients" -> Seq(Map("host" -> Host, "clientId" -> "wm-client", "clientSecret" -> "wm-secret"))
      )
    )
  )

  protected def controller(
      implicit app: Application): OAuthController = controllerWith(new OAuthProviders(Seq(google, wikimedia)))

  protected def controllerWith(providers: OAuthProviders, offered: OAuthSettings = settings,
      passwords: PasswordUse = PasswordUse.On)(
      implicit app: Application): OAuthController =
    new OAuthController(
      offered,
      providers,
      app.injector.instanceOf[BlockingExecutionContext],
      app.injector.instanceOf[ControllerComponents],
      ThemeCookies.default, passwords, tx = PoolTxRunner
    )

  protected def get(path: String, host: String = Host, session: Session = Session()) =
    FakeRequest(GET, path).withHeaders(HOST -> host).withSession(session.data.toSeq: _*)

  /** Leaves for the provider and comes back with `query`; the callback's result. */
  protected def signIn(provider: String, query: Map[String, String] => String, session: Session = Session(),
      returnTo: Option[String] = None)(implicit app: Application): Future[Result] = {
    val started = call(controller.login(provider, returnTo), get(s"/oauth/$provider/login", session = session))
    status(started) === SEE_OTHER
    val flowSession = Session(session.data ++ sessionOf(started).data)
    val callback = s"/oauth/$provider/callback?${query(flowSession.data)}"
    call(controller.callback(provider), get(callback, session = flowSession))
  }

  protected def sessionOf(result: Future[Result]): Session = session(result)

  protected def good(flow: Map[String, String]): String = s"code=good-code&state=${flow(OAuthController.StateKey)}"

  /** A signed-in session of `user`, as a password sign-in makes it. */
  protected def signedInAs(
      user: User): Session = Session(Secured.signedInSession(user, user.emailLo, keep = false).toMap)

  /** The account the session acts as, if any (Secured.sessionUserOf: id, version, S3's limits). */
  protected def actsAs(
      s: Session): Option[Long] = Secured.sessionUserOf(FakeRequest().withSession(s.data.toSeq: _*)).flatMap(_.id)

  /** A Google profile with a verified email Google is authoritative for (M4): a Gmail address, or
    * here a Workspace account's (an `hd` claim).
    */
  protected def googleProfile(sub: String, email: String) =
    ExternalProfile("google", sub, Some(email), emailVerified = true,
      hostedDomain = Option.when(!email.endsWith("@gmail.com"))(email.substring(email.indexOf('@') + 1)))
}
