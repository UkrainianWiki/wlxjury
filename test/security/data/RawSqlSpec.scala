package security
package data

import org.specs2.mutable.Specification

import scala.util.matching.Regex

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

  private val Unbound = """createUnsafely\(|SQL\(s"""".r
  private val Digest = """MessageDigest""".r
  private val Sha1 = """(?i)"sha-?1"|sha1Hex|DigestUtils""".r

  private def hitsIn(sources: Seq[SourceScan.Source], pattern: Regex): Set[String] =
    SourceScan.hits(sources, pattern).keySet

  private lazy val app = SourceScan.files("app", ".scala")

  /** One planted file per text, each a sink the scan must flag. */
  private def planted(texts: String*) =
    texts.zipWithIndex.map { case (t, i) => SourceScan.Source(s"app/db/scalikejdbc/T$i.scala", t) }

  "unbound SQL text" should {
    "be built only in the reviewed files" in {
      (hitsIn(app, Unbound) -- Allowed.keySet) must beEmpty
    }

    "be found by the scan in every reviewed file (it is not vacuous)" in {
      (Allowed.keySet -- hitsIn(app, Unbound)) aka "reviewed files where the scan finds no unbound SQL" must beEmpty
    }

    "be flagged in each form, and not in a constant SQL(\"…\") (it is not vacuous)" in {
      val sinks = planted("SQLSyntax.createUnsafely(column)", "SQL(s\"SELECT * FROM t WHERE c = $value\")")
      (hitsIn(sinks, Unbound) === sinks.map(_.path).toSet) and
        (hitsIn(planted("SQL(\"SELECT 1\")", "sql\"SELECT * FROM t WHERE c = $value\""), Unbound) must beEmpty)
    }
  }

  "hashing" should {
    "use MessageDigest only in PasswordHasher, for tokens and for the settings fingerprint, and SHA-1 only in PasswordHasher" in {
      ((hitsIn(app, Digest) -- Digests.keySet) must beEmpty) and
        ((hitsIn(app, Sha1) - "app/services/PasswordHasher.scala") must beEmpty)
    }

    "be found by the scan in every reviewed file (it is not vacuous)" in {
      val digests = hitsIn(app, Digest)
      ((Digests.keySet -- digests) aka "reviewed files where the scan finds no MessageDigest" must beEmpty) and
        (hitsIn(app, Sha1) must contain("app/services/PasswordHasher.scala"))
    }

    "be flagged as a digest, and in each form of SHA-1 (it is not vacuous)" in {
      val sha1 = planted("MessageDigest.getInstance(\"SHA-1\")", "digest(\"sha1\")", "Hex.sha1Hex(text)",
        "DigestUtils.md5Hex(text)")
      (hitsIn(planted("MessageDigest.getInstance(\"SHA-256\")"), Digest) must haveSize(1)) and
        (hitsIn(sha1, Sha1) === sha1.map(_.path).toSet)
    }
  }
}
