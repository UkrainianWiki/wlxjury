package graphql

import controllers.{ListOrder, VoteFilter}
import play.api.libs.json.{JsArray, JsNull, JsNumber, JsObject, JsString, JsValue, Json}

import java.lang.{Boolean => JBoolean, Long => JLong}
import java.math.BigInteger
import java.math.{BigDecimal => JBigDecimal}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64
import scala.util.Try

/** `roundImages`' cursors: base64url JSON of the list they continue (its round, order, filter and juror,
  * checked against the request's, so that a cursor of another list is refused) and the place of a
  * page's last file, its values of the order's columns ([[ListOrder.columns]]), the last its page id.
  * Each value is parsed by its column (a monument id a string or null, any other column a number)
  * and bound as a parameter, never read into SQL text; a tampered value selects another slice of the
  * same list only.
  */
object ImageCursor {

  final case class Place(values: Seq[Option[Any]], pageId: Long)

  /** A cursor longer than this is refused unread (a real one is about 100 characters). */
  val MaxLength = 1024

  private val MonumentColumn = "s.monument_id"

  def encode(roundId: Long, order: ListOrder, filter: VoteFilter, asUserId: Long, values: Seq[Option[Any]],
      pageId: Long): String = {
    val json = Json.obj("r" -> roundId, "o" -> order.param, "f" -> filter.param, "u" -> asUserId,
      "k" -> values.map(toJson), "p" -> pageId)
    Base64.getUrlEncoder.withoutPadding.encodeToString(Json.stringify(json).getBytes(UTF_8))
  }

  private def toJson(value: Option[Any]): JsValue = value match {
    case None | Some(null)    => JsNull
    case Some(s: String)      => JsString(s)
    case Some(b: JBoolean)    => JsNumber(if (b) 1 else 0)
    case Some(n: JBigDecimal) => JsNumber(BigDecimal(n))
    case Some(n: BigInteger)  => JsNumber(BigDecimal(n))
    case Some(n: Number)      => JsNumber(BigDecimal(n.toString))
    case Some(other)          => throw new IllegalStateException(s"cursor value of ${other.getClass.getName}")
  }

  /** The place `cursor` names in the list of `columns` (the query's order), if it is a cursor of this
    * list: the same order, filter and juror, a value per column of its type, the last the page id.
    */
  def decode(cursor: String, columns: Seq[(String, Int)], roundId: Long, order: ListOrder, filter: VoteFilter,
      asUserId: Long): Option[Place] =
    if (cursor.length > MaxLength) None
    else
      Try(Json.parse(new String(Base64.getUrlDecoder.decode(cursor), UTF_8))).toOption.collect { case o: JsObject => o }
        .filter(o =>
          (o \ "r").asOpt[Long].contains(roundId) && (o \ "o").asOpt[String].contains(order.param) && (o \ "f").asOpt[
            String].contains(filter.param) &&
            (o \ "u").asOpt[Long].contains(asUserId))
        .flatMap { o =>
          for {
            pageId <- (o \ "p").asOpt[Long]
            raw <- (o \ "k").asOpt[JsArray].map(_.value.toSeq)
            if raw.sizeIs == columns.size
            values = columns.map(_._1).zip(raw).map {
              case (MonumentColumn, JsNull)                          => Some(None)
              case (MonumentColumn, JsString(s))                     => Some(Some(s))
              case (column, JsNumber(n)) if column != MonumentColumn => Some(Some(bound(n)))
              case _                                                 => None
            }
            if values.forall(_.isDefined)
            place = values.flatten
            if place.lastOption.flatten.contains(JLong.valueOf(pageId))
          } yield Place(place, pageId)
        }

  /** A number as bound: a whole one as a long, else a decimal (a vote time, to the millisecond). */
  private def bound(n: BigDecimal): Any =
    if (n.isWhole && n.isValidLong) JLong.valueOf(n.toLong) else n.bigDecimal
}
