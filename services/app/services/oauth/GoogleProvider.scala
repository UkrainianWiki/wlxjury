package services.oauth

import com.nimbusds.jose.jwk.source.JWKSourceBuilder
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jose.util.DefaultResourceRetriever
import com.nimbusds.oauth2.sdk._
import com.nimbusds.oauth2.sdk.auth.{ClientSecretBasic, Secret}
import com.nimbusds.oauth2.sdk.id.{ClientID, Issuer}
import com.nimbusds.oauth2.sdk.pkce.CodeChallengeMethod
import com.nimbusds.openid.connect.sdk._
import com.nimbusds.openid.connect.sdk.op.OIDCProviderMetadata

import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import javax.inject.{Inject, Singleton}
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future, Promise, blocking}
import scala.util.control.NonFatal

/** Sign-in with Google: OpenID Connect, its ID token checked against Google's keys.
  *
  * The endpoints come from the issuer's discovery document: fetched in the background at start
  * when Google is offered on a host, else at the first sign-in (L2). A sign-in waits for it at
  * most the connect and read timeouts; nothing holds a lock while it is fetched. A failed fetch
  * is tried again by the next sign-in.
  */
@Singleton
class GoogleProvider @Inject() (settings: OAuthSettings) extends OAuthProvider {

  val id: String = OAuthProviders.Google

  /** The discovery document, being fetched or fetched; None before the first fetch or after a
    * failed one.
    */
  private val discovery = new AtomicReference[Option[Future[OIDCProviderMetadata]]](None)

  /** Per client id, the ID-token check (a validator per issuer) and its cached signing keys. */
  private val idTokenChecks = TrieMap.empty[String, GoogleIdTokens]

  if (settings.googleConfigured) fetch()

  /** The fetch in progress or done, or a new one. */
  private def fetch(): Future[OIDCProviderMetadata] =
    discovery.get().getOrElse {
      val promise = Promise[OIDCProviderMetadata]()
      // one Some for both compareAndSets: they compare references, so a new Some(…) of the same
      // future would never clear the failed fetch
      val entry = Some(promise.future)
      if (discovery.compareAndSet(None, entry)) {
        promise.completeWith(Future(blocking(
          OIDCProviderMetadata.resolve(new Issuer(settings.googleIssuer), settings.connectTimeoutMillis,
            settings.readTimeoutMillis)
        ))(ExecutionContext.global))
        promise.future.failed.foreach(_ => discovery.compareAndSet(entry, None))(ExecutionContext.parasitic)
        promise.future
      } else fetch()
    }

  private def metadata: OIDCProviderMetadata =
    try Await.result(fetch(), (settings.connectTimeoutMillis + settings.readTimeoutMillis).millis)
    catch { case NonFatal(e) => throw new OAuthException("discovery failed", e) }

  def authorizationUri(client: OAuthClient, redirectUri: URI, flow: OAuthFlow): URI =
    new AuthenticationRequest.Builder(
      ResponseType.CODE,
      new Scope(OIDCScopeValue.OPENID, OIDCScopeValue.EMAIL, OIDCScopeValue.PROFILE),
      new ClientID(client.clientId),
      redirectUri
    ).endpointURI(metadata.getAuthorizationEndpointURI)
      .state(flow.state)
      .nonce(flow.nonce)
      .codeChallenge(flow.verifier, CodeChallengeMethod.S256)
      .prompt(Prompt.Type.SELECT_ACCOUNT)
      .build()
      .toURI

  def exchange(client: OAuthClient, redirectUri: URI, code: String, flow: OAuthFlow): ExternalProfile = {
    val request = new TokenRequest.Builder(
      metadata.getTokenEndpointURI,
      new ClientSecretBasic(new ClientID(client.clientId), new Secret(client.clientSecret)),
      new AuthorizationCodeGrant(new AuthorizationCode(code), redirectUri, flow.verifier)
    ).build()

    val response =
      try OIDCTokenResponseParser.parse(OAuthHttp.configured(request.toHTTPRequest, settings).send())
      catch { case NonFatal(e) => throw new OAuthException("token request failed", e) }

    if (!response.indicatesSuccess())
      throw new OAuthException(s"token error: ${response.toErrorResponse.getErrorObject.getCode}")

    val idToken = response.toSuccessResponse match {
      case oidc: OIDCTokenResponse => oidc.getOIDCTokens.getIDToken
      case _                       => throw new OAuthException("no ID token in the token response")
    }

    idTokenChecks.getOrElseUpdate(client.clientId, newIdTokenCheck(client)).profile(idToken, flow.nonce)
  }

  /** The client's ID-token check against the discovered issuer and its keys, fetched once and cached. */
  private def newIdTokenCheck(client: OAuthClient): GoogleIdTokens = {
    val m = metadata
    val retriever = new DefaultResourceRetriever(settings.connectTimeoutMillis, settings.readTimeoutMillis)
    val keys = JWKSourceBuilder.create[SecurityContext](m.getJWKSetURI.toURL, retriever).build()
    new GoogleIdTokens(m.getIssuer, new ClientID(client.clientId), keys)
  }
}
