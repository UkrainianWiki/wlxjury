package services.oauth

import com.nimbusds.jose.crypto.{MACSigner, RSASSASigner}
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.jwk.source.ImmutableJWKSet
import com.nimbusds.jose.jwk.{JWKSet, RSAKey}
import com.nimbusds.jose.proc.SecurityContext
import com.nimbusds.jose.{JWSAlgorithm, JWSHeader}
import com.nimbusds.jwt.{JWTClaimsSet, JWTParser, PlainJWT, SignedJWT}
import com.nimbusds.oauth2.sdk.id.{ClientID, Issuer}
import com.nimbusds.openid.connect.sdk.Nonce
import com.nimbusds.openid.connect.sdk.validators.IDTokenValidator
import org.specs2.mutable.Specification

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Date
import scala.util.Try

/** [[GoogleIdTokens]] as a value: ID tokens signed with a test key, checked against that key's
  * public half, with no server. Each refused token differs from the accepted one in one thing.
  * [[ProvidersSpec]] checks that a sign-in goes through this check.
  */
class GoogleIdTokensSpec extends Specification {
  sequential

  private val key: RSAKey = new RSAKeyGenerator(2048).keyID("test-key").generate()
  private val issuer = "https://issuer.example"
  private val clientId = "client-1"
  private val clientSecret = "secret-1"
  private val nonce = new Nonce()
  private val hour = 3600000L

  private def check(iss: String = issuer): GoogleIdTokens =
    new GoogleIdTokens(new Issuer(iss), new ClientID(clientId),
      new ImmutableJWKSet[SecurityContext](new JWKSet(key.toPublicJWK)))

  private def claims(iss: String = issuer): JWTClaimsSet.Builder =
    new JWTClaimsSet.Builder()
      .issuer(iss)
      .audience(clientId)
      .subject("google-sub-1")
      .issueTime(new Date())
      .expirationTime(new Date(System.currentTimeMillis + 600000))
      .claim("nonce", nonce.getValue)
      .claim("email", "Alice@Example.com")
      .claim("email_verified", true)
      .claim("name", "Alice")
      .claim("hd", "example.com")

  private def signedWith(rsa: RSAKey)(c: JWTClaimsSet): String = {
    val jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(rsa.getKeyID).build(), c)
    jwt.sign(new RSASSASigner(rsa))
    jwt.serialize()
  }

  /** The user a token names, read as the token response parser reads it. */
  private def profile(c: JWTClaimsSet.Builder, sign: JWTClaimsSet => String = signedWith(key),
      by: GoogleIdTokens = check(), forNonce: Nonce = nonce): ExternalProfile =
    by.profile(JWTParser.parse(sign(c.build())), forNonce)

  "a Google ID token" should {

    "name its user when signed with the issuer's key for this client and sign-in" in {
      val p = profile(claims())
      p === ExternalProfile("google", "google-sub-1", Some("Alice@Example.com"), emailVerified = true, None,
        Some("Alice"), Some("example.com"))
      p.verifiedEmail === Some("alice@example.com")
    }

    "be accepted from Google's older issuer name too, and only for Google" in {
      val google = "https://accounts.google.com"
      profile(claims("accounts.google.com"), by = check(google)).subject === "google-sub-1"
      profile(claims(google), by = check(google)).subject === "google-sub-1"
      profile(claims("issuer.example"), by = check(issuer)) must throwA[OAuthException]
    }

    "be refused for another sign-in, client or issuer" in {
      profile(claims(), forNonce = new Nonce("another-nonce")) must throwA[OAuthException]
      profile(claims().claim("nonce", null)) must throwA[OAuthException]
      profile(claims().audience("another-client")) must throwA[OAuthException]
      profile(claims("https://evil.example")) must throwA[OAuthException]
    }

    "be refused when signed with another key, an unknown key id, alg none or HS256" in {
      profile(claims(), signedWith(new RSAKeyGenerator(2048).keyID("test-key").generate())) must
        throwA[OAuthException]
      profile(claims(), signedWith(new RSAKeyGenerator(2048).keyID("unknown-kid").generate())) must
        throwA[OAuthException]
      profile(claims(), c => new PlainJWT(c).serialize()) must throwA[OAuthException]
      profile(claims(),
        { c =>
          val jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), c)
          // the client secret as the HMAC key, the classic confusion: padded to HS256's 256 bits
          jwt.sign(new MACSigner((clientSecret * 8).getBytes(UTF_8)))
          jwt.serialize()
        }) must throwA[OAuthException]
    }

    "be refused when expired or issued in the future" in {
      val now = System.currentTimeMillis
      profile(claims().issueTime(new Date(now - 2 * hour)).expirationTime(new Date(now - hour))) must
        throwA[OAuthException]
      profile(claims().issueTime(new Date(now + hour)).expirationTime(new Date(now + 2 * hour))) must
        throwA[OAuthException]
    }

    "keep the first issuer's error as the refusal's cause, not the legacy issuer's" in {
      val google = "https://accounts.google.com"
      val wrong = new Nonce("another-nonce")
      val token = JWTParser.parse(signedWith(key)(claims(google).build()))
      // what Google's two validators say of the token on their own
      def error(iss: String) =
        Try(new IDTokenValidator(new Issuer(iss), new ClientID(clientId), JWSAlgorithm.RS256,
          new JWKSet(key.toPublicJWK)).validate(token, wrong))
          .failed.get.getMessage
      val (first, legacy) = (error(google), error("accounts.google.com"))
      (first must not(beEqualTo(legacy))) and
        (check(google).profile(token, wrong) must throwA[OAuthException].like { case e =>
          e.getCause.getMessage === first
        })
    }

    "give an email as unverified when email_verified is false, \"false\" or missing" in {
      forall(Seq[Any](false, "false", null)) { v =>
        val p = profile(claims().claim("email_verified", v))
        (p.emailVerified must beFalse) and (p.verifiedEmail must beNone)
      }
    }

    "give an email as verified when email_verified is the string \"true\"" in {
      profile(claims().claim("email_verified", "true")).emailVerified must beTrue
    }

    "give no hosted domain for a blank hd, and trim one" in {
      profile(claims().claim("hd", " ")).hostedDomain must beNone
      profile(claims().claim("hd", " example.com ")).hostedDomain === Some("example.com")
    }
  }
}
