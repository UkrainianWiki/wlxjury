package services.oauth

import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.jwk.{JWKSet, RSAKey}
import com.nimbusds.jose.proc.BadJOSEException
import com.nimbusds.jose.{JWSAlgorithm, JWSHeader}
import com.nimbusds.jwt.{JWTClaimsSet, SignedJWT}
import com.nimbusds.oauth2.sdk.pkce.{CodeChallenge, CodeChallengeMethod}
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAfterAll, BeforeEach}
import play.api.libs.json.Json
import play.api.mvc.{AnyContent, Request, Results}
import play.api.routing.sird._
import play.api.{Configuration, Mode}
import play.core.server.{NettyServer, Server, ServerConfig}
import testkit.SerialGroup

import java.net.{URI, URLDecoder}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Date
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.{CountDownLatch, TimeUnit}

/** The real Google and Wikimedia providers against a local fake provider: discovery, token,
  * JWKS and profile endpoints, ID tokens signed with a test key. One server for the spec, on a free
  * port; what it answers and what it got are reset before each example. Each Google example makes
  * its own provider, so discovery and keys are fetched afresh. The ID token's checks one by one are
  * [[GoogleIdTokensSpec]]'s.
  */
class ProvidersSpec extends Specification with BeforeAfterAll with BeforeEach with SerialGroup {
  override protected def serialReason: String =
    "runs its work on threads of its own"

  sequential

  private val key: RSAKey = new RSAKeyGenerator(2048).keyID("test-key").generate()
  private val client = OAuthClient("client-1", "secret-1")
  private val redirectUri = URI.create("https://jury.example.org/oauth/google/callback")

  /** The token request the fake provider got last. */
  private val tokenForm = new AtomicReference[Map[String, Seq[String]]](Map.empty)
  private val tokenAuth = new AtomicReference[Option[String]](None)

  /** The client the next ID token is for. */
  private val audience = new AtomicReference[String](client.clientId)

  /** What the ID token says, given the issuer and the nonce the example expects. */
  private def validClaims(issuer: String, nonce: String): JWTClaimsSet =
    new JWTClaimsSet.Builder()
      .issuer(issuer)
      .audience(audience.get())
      .subject("google-sub-1")
      .issueTime(new Date())
      .expirationTime(new Date(System.currentTimeMillis + 600000))
      .claim("nonce", nonce)
      .claim("email", "Alice@Example.com")
      .claim("email_verified", true)
      .claim("name", "Alice")
      .claim("hd", "example.com")
      .build()

  private val nonce = new AtomicReference[String]("")

  /** The key the next ID token is signed with: the published one, unless an example forges it. */
  private val signingKey = new AtomicReference[RSAKey](key)

  private def signed(claims: JWTClaimsSet): String = {
    val rsa = signingKey.get()
    val jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(rsa.getKeyID).build(), claims)
    jwt.sign(new RSASSASigner(rsa))
    jwt.serialize()
  }

  /** Refused by the ID token's check: not a failed token request, discovery or key fetch. */
  private def refusedToken = throwA[OAuthException].like { case e => e.getCause must beAnInstanceOf[BadJOSEException] }

  private def form(request: Request[AnyContent]): Map[String, Seq[String]] =
    request.body.asFormUrlEncoded.getOrElse(Map.empty)

  /** Released to let the slow endpoint answer: by its example when done (its client gave up),
    * before the next example and before the server stops, not after a fixed time.
    */
  private val slowAnswer = new AtomicReference(new CountDownLatch(1))

  /** The fake provider, started by `beforeAll` and stopped by `afterAll`. */
  private lazy val server: Server =
    NettyServer.fromRouterWithComponents(ServerConfig(port = Some(0), mode = Mode.Test)) { components =>
      import Results._
      import components.{defaultActionBuilder => Action}
      {
        case GET(p"/.well-known/openid-configuration") =>
          Action { request =>
            val base = s"http://${request.host}"
            Ok(
              Json.obj(
                "issuer" -> base,
                "authorization_endpoint" -> s"$base/authorize",
                "token_endpoint" -> s"$base/token",
                "jwks_uri" -> s"$base/jwks",
                "response_types_supported" -> Seq("code"),
                "subject_types_supported" -> Seq("public"),
                "id_token_signing_alg_values_supported" -> Seq("RS256")
              )
            )
          }
        case GET(p"/jwks") =>
          Action(Ok(new JWKSet(key).toString(true)).as("application/json"))
        case POST(p"/token") =>
          Action { request =>
            tokenForm.set(form(request))
            tokenAuth.set(request.headers.get("Authorization"))
            if (!form(request).get("code").contains(Seq("good-code")))
              BadRequest(Json.obj("error" -> "invalid_grant"))
            else {
              val idToken = signed(validClaims(s"http://${request.host}", nonce.get()))
              Ok(Json.obj("access_token" -> "g-token", "token_type" -> "Bearer", "expires_in" -> 3600,
                "id_token" -> idToken))
            }
          }
        case POST(p"/w/rest.php/oauth2/access_token") =>
          Action { request =>
            tokenForm.set(form(request))
            tokenAuth.set(request.headers.get("Authorization"))
            if (!form(request).get("code").contains(Seq("good-code")))
              BadRequest(Json.obj("error" -> "invalid_grant"))
            else Ok(Json.obj("access_token" -> "wm-token", "token_type" -> "Bearer", "expires_in" -> 3600))
          }
        case GET(p"/w/rest.php/oauth2/resource/profile") =>
          Action { request =>
            if (!request.headers.get("Authorization").contains("Bearer wm-token")) Unauthorized
            else
              Ok(
                Json.obj(
                  "sub" -> "12345",
                  "username" -> "Jane Doe",
                  "editcount" -> 100,
                  "confirmed_email" -> true,
                  "email" -> "jane@example.org",
                  "realname" -> "Jane"
                )
              )
          }
        case POST(p"/slow/w/rest.php/oauth2/access_token") =>
          Action {
            slowAnswer.get().await(10, TimeUnit.SECONDS)
            Ok
          }
      }
    }

  private lazy val base: String =
    s"http://localhost:${server.httpPort.getOrElse(sys.error("the fake provider has no HTTP port"))}"

  private lazy val settings: OAuthSettings = new OAuthSettings(
    Configuration.from(
      Map(
        "oauth.google.issuer" -> base,
        "oauth.wikimedia.baseUrl" -> s"$base/w/rest.php",
        "oauth.readTimeout" -> "1s"
      )
    )
  )

  override def beforeAll(): Unit = require(base.startsWith("http://localhost:"))

  override def afterAll(): Unit = {
    slowAnswer.get().countDown()
    server.stop()
  }

  /** Each example starts from the valid answers and an empty record of requests. */
  override protected def before: Any = {
    slowAnswer.getAndSet(new CountDownLatch(1)).countDown()
    tokenForm.set(Map.empty)
    tokenAuth.set(None)
    nonce.set("")
    audience.set(client.clientId)
    signingKey.set(key)
  }

  private def withProvider[T](block: (String, OAuthSettings) => T): T =
    try block(base, settings)
    finally slowAnswer.get().countDown()

  private def query(uri: URI): Map[String, String] =
    uri.getRawQuery
      .split("&")
      .map(_.split("=", 2))
      .map(kv => kv(0) -> URLDecoder.decode(kv(1), UTF_8))
      .toMap

  "GoogleProvider" should {
    "send the user to the discovered authorization endpoint with state, nonce and PKCE" in withProvider {
      (base, settings) =>
        val flow = OAuthFlow.random()
        val uri = new GoogleProvider(settings).authorizationUri(client, redirectUri, flow)
        val params = query(uri)

        uri.toString must startWith(s"$base/authorize?")
        params("client_id") === client.clientId
        params("redirect_uri") === redirectUri.toString
        params("response_type") === "code"
        params("scope").split(" ").toSet === Set("openid", "email", "profile")
        params("state") === flow.state.getValue
        params("nonce") === flow.nonce.getValue
        params("code_challenge_method") === "S256"
        params("code_challenge") === CodeChallenge.compute(CodeChallengeMethod.S256, flow.verifier).getValue
        params("prompt") === "select_account"
    }

    "trade the code for the ID token's user, sending the PKCE verifier" in withProvider { (_, settings) =>
      val flow = OAuthFlow.random()
      nonce.set(flow.nonce.getValue)

      val profile = new GoogleProvider(settings).exchange(client, redirectUri, "good-code", flow)

      profile === ExternalProfile("google", "google-sub-1", Some("Alice@Example.com"), emailVerified = true, None,
        Some("Alice"),
        Some("example.com"))
      profile.verifiedEmail === Some("alice@example.com")
      tokenForm.get().get("code_verifier") === Some(Seq(flow.verifier.getValue))
      tokenForm.get().get("redirect_uri") === Some(Seq(redirectUri.toString))
      tokenAuth.get() must beSome(startWith("Basic "))
    }

    "refuse an ID token for another sign-in: the exchange checks the token" in withProvider { (_, settings) =>
      val flow = OAuthFlow.random()
      nonce.set("another-nonce")
      new GoogleProvider(settings).exchange(client, redirectUri, "good-code", flow) must refusedToken
    }

    "refuse an ID token signed with another key or an unknown key id, against the fetched keys" in withProvider {
      (_, settings) =>
        val flow = OAuthFlow.random()
        nonce.set(flow.nonce.getValue)
        val provider = new GoogleProvider(settings)
        forall(Seq("test-key", "unknown-kid")) { kid =>
          signingKey.set(new RSAKeyGenerator(2048).keyID(kid).generate())
          provider.exchange(client, redirectUri, "good-code", flow) must refusedToken
        }
    }

    "check each client's ID tokens for that client, on one provider" in withProvider { (_, settings) =>
      val flow = OAuthFlow.random()
      nonce.set(flow.nonce.getValue)
      val provider = new GoogleProvider(settings)
      val other = OAuthClient("client-2", "secret-2")
      def exchange(as: OAuthClient, tokenFor: OAuthClient) = {
        audience.set(tokenFor.clientId)
        provider.exchange(as, redirectUri, "good-code", flow)
      }
      exchange(client, client).subject === "google-sub-1"
      exchange(other, other).subject === "google-sub-1"
      exchange(other, client) must refusedToken
      exchange(client, other) must refusedToken
    }

    "fail on the provider's error" in withProvider { (_, settings) =>
      new GoogleProvider(settings).exchange(client, redirectUri, "bad-code", OAuthFlow.random()) must
        throwA[OAuthException](message = "invalid_grant")
    }
  }

  "WikimediaProvider" should {
    "send the user to the authorization endpoint with state and PKCE" in withProvider { (base, settings) =>
      val flow = OAuthFlow.random()
      val uri = new WikimediaProvider(settings).authorizationUri(client, redirectUri, flow)
      val params = query(uri)

      uri.toString must startWith(s"$base/w/rest.php/oauth2/authorize?")
      params("client_id") === client.clientId
      params("redirect_uri") === redirectUri.toString
      params("state") === flow.state.getValue
      params("code_challenge_method") === "S256"
      params("code_challenge") === CodeChallenge.compute(CodeChallengeMethod.S256, flow.verifier).getValue
    }

    "trade the code for the profile's user" in withProvider { (_, settings) =>
      val flow = OAuthFlow.random()
      val profile = new WikimediaProvider(settings).exchange(client, redirectUri, "good-code", flow)

      profile === ExternalProfile("wikimedia", "12345", Some("jane@example.org"), emailVerified = true, Some("Jane Doe"),
        Some("Jane"))
      tokenForm.get().get("client_id") === Some(Seq(client.clientId))
      tokenForm.get().get("client_secret") === Some(Seq(client.clientSecret))
      tokenForm.get().get("code_verifier") === Some(Seq(flow.verifier.getValue))
    }

    "fail on the provider's error" in withProvider { (_, settings) =>
      new WikimediaProvider(settings).exchange(client, redirectUri, "bad-code", OAuthFlow.random()) must
        throwA[OAuthException](message = "invalid_grant")
    }

    "give up on a provider that does not answer" in withProvider { (base, _) =>
      val slow = new OAuthSettings(
        Configuration.from(Map("oauth.wikimedia.baseUrl" -> s"$base/slow/w/rest.php", "oauth.readTimeout" -> "500ms"))
      )
      new WikimediaProvider(slow).exchange(client, redirectUri, "good-code", OAuthFlow.random()) must
        throwA[OAuthException]
    }

    "read a profile without email" in {
      val provider = new WikimediaProvider(new OAuthSettings(Configuration.empty))
      provider.parseProfile(Json.obj("sub" -> 7, "username" -> "Jane")) ===
        ExternalProfile("wikimedia", "7", None, emailVerified = false, Some("Jane"), None)
      provider.parseProfile(Json.obj("username" -> "Jane")) must throwA[OAuthException]
      // an email the wiki has not confirmed is not a verified one
      val unconfirmed = provider.parseProfile(Json.obj("sub" -> "8", "username" -> "Jane", "email" -> "j@example.org",
        "confirmed_email" -> false))
      (unconfirmed.emailVerified must beFalse) and (unconfirmed.verifiedEmail must beNone)
    }
  }
}
