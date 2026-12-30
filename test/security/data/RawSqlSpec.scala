package security
package data

import org.specs2.mutable.Specification

/** G4 (Vuln 1): request values are bound. `SQLSyntax.createUnsafely` and `SQL(s"…")` put text
  * into a statement unbound, so they are used only in the files listed here, with constants,
  * enumerated orders or numbers (a reviewer checks a new use in a listed file too).
  * G4b (Vuln 3, P8): passwords are hashed only by `PasswordHasher`; the only other digest is
  * the SHA-256 of an API token.
  */
class RawSqlSpec extends Specification {
  sequential

  private val Allowed: Map[String, String] = Map(
    "app/db/scalikejdbc/ImageJdbc.scala" -> "regionOf over a fixed column name",
    "app/db/scalikejdbc/rewrite/ImageDbNew.scala" ->
      "the gallery query builder: structure, group, order and limit from enumerated options and numbers; values bound",
    "app/services/distribution/RoundDistributionHandler.scala" -> "an order from an enumerated set",
    "app/db/scalikejdbc/rewrite/RoundImageQuery.scala" ->
      "the counts' list query (P2b): order and rank columns from a fixed vocabulary (translate), filters from fixed conditions; values and limits bound",
    "app/db/scalikejdbc/Round.scala" ->
      "the vote gate's lock wait: Round.VoteGateWait's seconds, an Int checked from 1 to 10 when set (SET STATEMENT takes no bound value)",
    "app/db/scalikejdbc/DbTime.scala" ->
      "UNIX_TIMESTAMP(column) AS <column>_epoch: a column name from code, checked against [a-z_]+(\\.[a-z_]+)?"
  )

  private val Digests: Map[String, String] = Map(
    "app/services/PasswordHasher.scala" -> "bcrypt, and checking a legacy SHA-1 hash",
    "app/services/ApiTokenService.scala" -> "SHA-256 of a random 256-bit token (stored hash only)",
    "app/controllers/LoginController.scala" ->
      "the setup token (P20): SHA-256 of both sides, compared in constant time; nothing stored",
    "app/services/SettingsHash.scala" ->
      "SHA-256 of a round's canonical settings, the source preview's fingerprint (R2b plan §5); not a secret"
  )

  "unbound SQL text" should {
    "be built only in the reviewed files" in {
      (SourceScan.hits(SourceScan.files("app", ".scala"),
        """createUnsafely\(|SQL\(s"""".r).keySet -- Allowed.keySet) must
        beEmpty
    }
  }

  "hashing" should {
    "use MessageDigest only in PasswordHasher, for tokens and for the settings fingerprint, and SHA-1 only in PasswordHasher" in {
      val sources = SourceScan.files("app", ".scala")
      ((SourceScan.hits(sources, """MessageDigest""".r).keySet -- Digests.keySet) must beEmpty) and
        ((SourceScan.hits(sources,
          """(?i)"sha-?1"|sha1Hex|DigestUtils""".r).keySet - "app/services/PasswordHasher.scala") must
          beEmpty)
    }
  }
}
