package graphql

import controllers.{ListOrder, RoundQuery, VoteFilter}
import db.scalikejdbc.Round
import org.specs2.mutable.Specification
import play.api.libs.json.{JsArray, JsNull, JsNumber, JsObject, JsString, JsValue, Json}
import ua.org.wikimedia.wlx.jury.BinaryOrder

import java.lang.{Boolean => JBoolean, Long => JLong}
import java.math.BigInteger
import java.math.{BigDecimal => JBigDecimal}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64

/** `roundImages`' page cursors ([[ImageCursor]]) as values, without the app or the database: a cursor gives back the
  * place it was made for, in every order and filter, and only to the list it was made for: another round's, order's,
  * filter's or juror's list refuses it, as it refuses anything that is no cursor of the order's columns. The refusal
  * only checks that the cursor belongs to the list asked for; whose votes a page has is the query's, built from the
  * request's own arguments (`galleryAccess`, `RoundQuery(round, asUserId, filter, order)`), whatever the cursor says. A
  * value tampered with is a value of its column, never SQL text.
  *
  * That `roundImages` passes the request's round, order, filter and juror, and answers a refused cursor `BAD_INPUT`
  * `bad_cursor`, is [[GraphQLRoundsSpec]]'s: one request per field of the list.
  */
class ImageCursorUnitSpec extends Specification {
  sequential

  private val RoundId = 7L
  private val JurorId = 11L
  private val OtherJurorId = 12L
  private val Monument = "80-361-0002"

  private val binary = Round(Some(RoundId), 1, Some("R1"), contestId = 3, rates = Round.binaryRound)
  private val rated = Round(Some(RoundId), 1, Some("R1"), contestId = 3, rates = Round.rateRounds.head)

  /** The columns `roundImages` orders a juror's list by, as it builds it. */
  private def columns(round: Round, order: ListOrder, filter: VoteFilter): Seq[(String, Int)] =
    RoundQuery(round, JurorId, filter = filter, order = order).query.order

  /** A place's values for `columns`: the monument id, a vote's rate, the page id last. */
  private def place(columns: Seq[(String, Int)], pageId: Long, monument: Option[String] = Some(Monument)) =
    columns.map(_._1).map {
      case "s.monument_id" => monument
      case "s.page_id"     => Some(JLong.valueOf(pageId))
      case _               => Some(Integer.valueOf(1))
    }

  /** The values as decoded: whole numbers as longs. */
  private def asDecoded(values: Seq[Option[Any]]): Seq[Option[Any]] = values.map(_.map {
    case n: Integer => JLong.valueOf(n.longValue)
    case other      => other
  })

  /** A cursor of a JSON value, as a client could send one. */
  private def cursorOf(json: JsValue): String =
    Base64.getUrlEncoder.withoutPadding.encodeToString(Json.stringify(json).getBytes(UTF_8))

  private def jsonOf(cursor: String): JsObject = Json.parse(Base64.getUrlDecoder.decode(cursor)).as[JsObject]

  private val fileColumns = ListOrder.FileOrder.columns

  /** A cursor of the juror's list of the binary round, all files, in file order, after file 42. */
  private val fileJson = Json.obj("r" -> RoundId, "o" -> "file", "f" -> "all", "u" -> JurorId,
    "k" -> Json.arr(Monument, 42), "p" -> 42)

  private def decodeFile(cursor: String) =
    ImageCursor.decode(cursor, fileColumns, RoundId, ListOrder.FileOrder, VoteFilter.All, JurorId)

  "ImageCursor" should {

    "give back the place it was made for, in every order and filter of a binary and a rated round" in {
      val cases = for {
        round <- Seq(binary, rated)
        order <- ListOrder.all
        filter <- VoteFilter.ofRound(round)
        monument <- Seq(Some(Monument), None)
      } yield (round, order, filter, monument)
      cases must haveSize(ListOrder.all.size * (4 + 3) * 2)
      forall(cases) { case (round, order, filter, monument) =>
        val cols = columns(round, order, filter)
        val values = place(cols, 42, monument)
        val cursor = ImageCursor.encode(RoundId, order, filter, JurorId, values, 42)
        (order.param, filter.param, ImageCursor.decode(cursor, cols, RoundId, order, filter, JurorId)) ===
          ((order.param, filter.param, Some(ImageCursor.Place(asDecoded(values), 42))))
      }
    }

    "name its round, order, filter and juror, and the place, in base64url JSON without padding" in {
      val cursor = ImageCursor.encode(RoundId, ListOrder.ByRate, VoteFilter.Rate(1), JurorId,
        Seq(Some(Integer.valueOf(-1)), None, Some(JLong.valueOf(42))), 42)
      (cursor must beMatching("[A-Za-z0-9_-]+")) and
        (jsonOf(cursor) === Json.obj("r" -> RoundId, "o" -> "rate", "f" -> "selected", "u" -> JurorId,
          "k" -> Json.arr(-1, JsNull, 42), "p" -> 42))
    }

    "keep a vote time to the millisecond, a flag as 1 or 0, and refuse a value of no column's type" in {
      val time = new JBigDecimal("1734520000.123")
      val big = BigInteger.valueOf(Long.MaxValue).add(BigInteger.ONE)
      val k = jsonOf(ImageCursor.encode(RoundId, ListOrder.FileOrder, VoteFilter.All, JurorId,
        Seq(Some(time), Some(JBoolean.TRUE), Some(JBoolean.FALSE), Some(big), Some(null)), 42)) \ "k"
      (k.as[JsArray] === Json.arr(JsNumber(BigDecimal("1734520000.123")), 1, 0, JsNumber(BigDecimal(big)), JsNull)) and
        (ImageCursor.encode(RoundId, ListOrder.FileOrder, VoteFilter.All, JurorId, Seq(Some(new Object)), 42) must
          throwAn[IllegalStateException]) and {
          // read back: a whole number a long, any other a decimal
          val cols = Seq("COALESCE(UNIX_TIMESTAMP(s.voted_at), 0)" -> -1, "s.page_id" -> 1)
          val cursor = cursorOf(fileJson ++ Json.obj("k" -> Json.arr(JsNumber(BigDecimal("1734520000.123")), 42)))
          ImageCursor.decode(cursor, cols, RoundId, ListOrder.FileOrder, VoteFilter.All, JurorId) ===
            Some(ImageCursor.Place(Seq(Some(time), Some(JLong.valueOf(42))), 42))
        }
    }

    "accept the cursor of its own list, stated by hand" in {
      decodeFile(cursorOf(fileJson)) === Some(ImageCursor.Place(Seq(Some(Monument), Some(42L)), 42))
    }

    "refuse a cursor of another round's, order's, filter's or juror's list, each alone" in {
      val made = ImageCursor.encode(RoundId, ListOrder.FileOrder, VoteFilter.All, JurorId,
        place(fileColumns, 42), 42)
      val others = Seq(
        "another round" -> ImageCursor.decode(made, fileColumns, RoundId + 1, ListOrder.FileOrder, VoteFilter.All,
          JurorId),
        "another order" -> ImageCursor.decode(made, fileColumns, RoundId, ListOrder.ByRate, VoteFilter.All, JurorId),
        "another binary order" -> ImageCursor.decode(made, fileColumns, RoundId,
          ListOrder.Binary(BinaryOrder.Default), VoteFilter.All, JurorId),
        "another filter" -> ImageCursor.decode(made, fileColumns, RoundId, ListOrder.FileOrder, VoteFilter.Unrated,
          JurorId),
        "another juror" -> ImageCursor.decode(made, fileColumns, RoundId, ListOrder.FileOrder, VoteFilter.All,
          OtherJurorId),
        "all the jurors" -> ImageCursor.decode(made, fileColumns, RoundId, ListOrder.FileOrder, VoteFilter.All, 0L)
      )
      (decodeFile(made) must beSome) and forall(others) { case (what, decoded) => (what, decoded) === ((what, None)) }
    }

    "refuse a cursor that names its list in another type, or not at all" in {
      val shapes = Seq(
        "round as text" -> (fileJson ++ Json.obj("r" -> RoundId.toString)),
        "juror as text" -> (fileJson ++ Json.obj("u" -> JurorId.toString)),
        "order as a number" -> (fileJson ++ Json.obj("o" -> 1)),
        "filter as null" -> (fileJson ++ Json.obj("f" -> JsNull))
      ) ++ Seq("r", "o", "f", "u", "k", "p").map(key => s"no $key" -> (fileJson - key))
      forall(shapes) { case (what, json) => (what, decodeFile(cursorOf(json))) === ((what, None)) }
    }

    "refuse anything that is no cursor of the order's columns" in {
      def withK(k: JsValue*): JsObject = fileJson ++ Json.obj("k" -> JsArray(k))
      val refused = Seq(
        "empty" -> "",
        "not base64url" -> "not a cursor!",
        "base64 of no JSON" -> Base64.getUrlEncoder.encodeToString("garbage".getBytes(UTF_8)),
        "a JSON array" -> cursorOf(Json.arr(fileJson)),
        "a value short" -> cursorOf(withK(JsNumber(42))),
        "a value over" -> cursorOf(withK(JsString(Monument), JsNumber(1), JsNumber(42))),
        "a monument id as a number" -> cursorOf(withK(JsNumber(80), JsNumber(42))),
        "a page id as text" -> cursorOf(withK(JsString(Monument), JsString("42"))),
        "a page id as null" -> cursorOf(withK(JsString(Monument), JsNull)),
        "a flag" -> cursorOf(withK(JsString(Monument), Json.toJson(true))),
        "places as an object" -> cursorOf(fileJson ++ Json.obj("k" -> Json.obj("p" -> 42))),
        "the last value not its page id" -> cursorOf(withK(JsString(Monument), JsNumber(43))),
        "a page id as a decimal" -> cursorOf(fileJson ++ Json.obj("k" -> Json.arr(Monument, 42.5), "p" -> 42.5))
      )
      forall(refused) { case (what, cursor) => (what, decodeFile(cursor)) === ((what, None)) }
    }

    "refuse unread a cursor longer than its limit, a real one being far shorter" in {
      // the juror's cursor in file order, its monument id padded with `i` characters
      def padded(i: Int): String = cursorOf(fileJson ++ Json.obj("k" -> Json.arr("x" * i, 42)))
      val atLimit = Iterator.from(0).map(padded).takeWhile(_.length <= ImageCursor.MaxLength).toSeq.last
      val over = Iterator.from(0).map(padded).find(_.length > ImageCursor.MaxLength).get
      val real = ImageCursor.encode(RoundId, ListOrder.LatestVote, VoteFilter.Unrated, JurorId,
        place(columns(rated, ListOrder.LatestVote, VoteFilter.Unrated), 1234567), 1234567)
      (ImageCursor.MaxLength === 1024) and (decodeFile(atLimit) must beSome) and
        (over.length must be_>(ImageCursor.MaxLength)) and (decodeFile(over) must beNone) and
        (real.length must be_<(200))
    }

    "read a value tampered with as a value of its column: another place in the same list, never SQL text" in {
      val sql = "80-361-0002' OR 1=1 --"
      val tampered = cursorOf(fileJson ++ Json.obj("k" -> Json.arr(sql, 7), "p" -> 7))
      decodeFile(tampered) === Some(ImageCursor.Place(Seq(Some(sql), Some(7L)), 7))
    }
  }
}
