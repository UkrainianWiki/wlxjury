package services

import play.api.libs.json._

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/** The fingerprint of a round's settings (R2b plan §5): the SHA-256 of their canonical JSON
  * ([[RoundService.canonicalSettings]]). Compared for equality, not a secret; the only use of
  * `MessageDigest` here (`security.data.RawSqlSpec` allowlists this file).
  */
object SettingsHash {

  /** `settings` in canonical form ([[canonical]]), hashed with SHA-256, as hex. */
  def of(settings: JsObject): String =
    MessageDigest.getInstance("SHA-256")
      .digest(Json.stringify(canonical(settings)).getBytes(StandardCharsets.UTF_8))
      .map(b => f"${b & 0xff}%02x").mkString

  /** A JSON value with each object's keys sorted and each number without trailing zeros (a DECIMAL's
    * 1.5000 and a form's 1.5 are one value), so that one setting always gives one text.
    */
  def canonical(v: JsValue): JsValue = v match {
    case o: JsObject => JsObject(o.fields.sortBy(_._1).map { case (k, x) => k -> canonical(x) })
    case a: JsArray  => JsArray(a.value.map(canonical))
    case n: JsNumber => JsNumber(BigDecimal(n.value.bigDecimal.stripTrailingZeros))
    case other       => other
  }
}
