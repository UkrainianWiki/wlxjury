package services.oauth

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.jwk.source.JWKSource
import com.nimbusds.jose.proc.{JWSVerificationKeySelector, SecurityContext}
import com.nimbusds.jwt.JWT
import com.nimbusds.oauth2.sdk.id.{ClientID, Issuer}
import com.nimbusds.openid.connect.sdk.Nonce
import com.nimbusds.openid.connect.sdk.claims.IDTokenClaimsSet
import com.nimbusds.openid.connect.sdk.validators.IDTokenValidator

import java.lang.{Boolean => JBoolean}
import scala.annotation.tailrec
import scala.util.{Failure, Success, Try}

/** The check of Google's ID tokens for one client, and the user they name: a token counts if it
  * is signed (RS256) with one of the issuer's keys, for this client, by this issuer, for this
  * sign-in's nonce, and is within its times. Google issues `https://accounts.google.com` or, in
  * older tokens, `accounts.google.com`.
  *
  * A value: [[GoogleProvider]] gives it the discovered issuer and the keys it fetches, a spec gives
  * it its own.
  */
final class GoogleIdTokens(issuer: Issuer, clientId: ClientID, keys: JWKSource[SecurityContext]) {

  /** A validator per issuer, all sharing the one key source. */
  private val validators: List[IDTokenValidator] = {
    val selector = new JWSVerificationKeySelector[SecurityContext](JWSAlgorithm.RS256, keys)
    (issuer :: GoogleIdTokens.legacyIssuer(issuer).toList).map(new IDTokenValidator(_, clientId, selector, null))
  }

  /** The ID token's user, if the token checks out; else an [[OAuthException]]. */
  def profile(idToken: JWT, nonce: Nonce): ExternalProfile = {
    val claims = validate(idToken, nonce)
    ExternalProfile(
      provider = OAuthProviders.Google,
      subject = claims.getSubject.getValue,
      email = Option(claims.getStringClaim("email")),
      emailVerified = GoogleIdTokens.isTrue(claims.getClaim("email_verified")),
      name = Option(claims.getStringClaim("name")),
      hostedDomain = Option(claims.getStringClaim("hd")).map(_.trim).filter(_.nonEmpty)
    )
  }

  private def validate(idToken: JWT, nonce: Nonce): IDTokenClaimsSet = {
    // the first issuer that checks out: almost always the current one, so one check. The
    // failure keeps the first error as its cause (logged by its class: users see a message key)
    @tailrec def firstValid(candidates: List[IDTokenValidator], error: Option[Throwable]): IDTokenClaimsSet =
      candidates match {
        case Nil       => throw new OAuthException("invalid ID token", error.orNull)
        case v :: rest =>
          Try(v.validate(idToken, nonce)) match {
            case Success(claims) => claims
            case Failure(e)      => firstValid(rest, error.orElse(Some(e)))
          }
      }
    firstValid(validators, None)
  }
}

object GoogleIdTokens {

  private def legacyIssuer(issuer: Issuer): Option[Issuer] =
    Some(issuer.getValue).filter(_ == "https://accounts.google.com").map(_ => new Issuer("accounts.google.com"))

  private def isTrue(claim: Any): Boolean = claim match {
    case b: JBoolean => b.booleanValue
    case s: String   => s.equalsIgnoreCase("true")
    case _           => false
  }
}
