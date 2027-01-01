package controllers
package round.source

import org.specs2.mutable.Specification
import play.api.test.FakeRequest

/** [[FormFileParser]]'s size rules without an app (secure-coding §18): which multipart body takes one of the large
  * bodies' permits ([[FormFileParser.large]]), the length a body declares ([[FormFileParser.declared]]), what the 413
  * of a body over its whole cap says ([[FormFileParser.overCap]]), the limits, and the posted fields the action may
  * trust ([[FormFileParser.posted]]). The limits and lengths are stated here. That the parser uses them (one check
  * per call site) is `RoundListCsvSpec`'s: "refuse a signed-out multipart body before reading it, and more files at
  * once than MaxInFlight with a 503" (a body declared over the form's limit waits for a permit, one within it takes
  * none), "refuse a body larger than it declared" and "say a body over about 12 MB is a file too large" (the 413's
  * two messages), and "ignore a posted field named as the parser's conversion". The limits the stream applies as it
  * reads (a file over 10 MiB, a body past its cap) stay on those pages: "go through the release's filters" and the
  * two 413 examples, which also check that a large body's permit is given back once it is refused.
  */
class FormFileParserUnitSpec extends Specification {
  sequential

  private val KiB = 1024L
  private val MiB = 1024L * KiB

  /** The form's own limit (`maxBytes`) in most examples. */
  private val Max = 1000L

  private def request(headers: (String, String)*) = FakeRequest("POST", "/").withHeaders(headers: _*)
  private def declaring(n: Any): (String, String) = "Content-Length" -> n.toString
  private def large(headers: (String, String)*): Boolean = FormFileParser.large(request(headers: _*), Max)
  private def overCap(headers: (String, String)*): String = FormFileParser.overCap(request(headers: _*), Max)

  /** Lengths no body can use: none, empty, not a number, negative, a fraction, past a Long. */
  private val Unusable: Seq[Seq[(String, String)]] =
    Seq(Nil, Seq(declaring("")), Seq(declaring("abc")), Seq(declaring("-1")), Seq(declaring("1.5")),
      Seq(declaring("99999999999999999999")))

  "the limits" should {

    "be 10 MiB a file, 2 large bodies read at once, 64 KiB of framing, and 2 MiB for the round form's fields" in {
      (FormFileParser.MaxFileBytes === 10 * MiB) and (FormFileParser.MaxInFlight === 2) and
        (FormFileParser.Framing === 64 * KiB) and (RoundSourceController.MaxFormBytes === 2 * MiB)
    }
  }

  "a body's declared length" should {

    "be its Content-Length, trimmed" in {
      (FormFileParser.declared(request(declaring(0))) must beSome(0L)) and
        (FormFileParser.declared(request(declaring(Max))) must beSome(Max)) and
        (FormFileParser.declared(request(declaring(" 42 "))) must beSome(42L)) and
        (FormFileParser.declared(request("content-length" -> "7")) must beSome(7L))
    }

    "be none for a length it can't use" in {
      forall(Unusable)(headers => FormFileParser.declared(request(headers: _*)) must beNone)
    }
  }

  "a multipart body" should {

    "take no permit when it declares at most the form's limit" in {
      forall(
        Seq(declaring(0), declaring(1), declaring(Max - 1), declaring(Max), declaring(s" $Max "),
          "content-length" -> "100")
      )(header => large(header) must beFalse)
    }

    "take a permit when it declares more than the form's limit" in {
      (large(declaring(Max + 1)) must beTrue) and (large(declaring(Long.MaxValue)) must beTrue)
    }

    "take a permit when it declares no usable length" in {
      forall(Unusable)(headers => large(headers: _*) must beTrue)
    }

    "take a permit with a Transfer-Encoding, whatever length it declares beside it" in {
      (large(declaring(100), "Transfer-Encoding" -> "chunked") must beTrue) and
        (large("Transfer-Encoding" -> "chunked") must beTrue) and
        (large(declaring(0), "transfer-encoding" -> "identity") must beTrue)
    }

    "take its permit by the round form's 2 MiB: at 2 MiB none, a byte more one" in {
      def roundForm(n: Long) = FormFileParser.large(request(declaring(n)), 2 * MiB)
      (roundForm(2 * MiB) must beFalse) and (roundForm(2 * MiB + 1) must beTrue)
    }
  }

  "a body over its whole cap" should {

    "be said as the form too large when it declares at most the form's limit and the framing" in {
      forall(Seq(Seq(declaring(0)), Seq(declaring(Max + 1)), Seq(declaring(Max + 64 * KiB))) ++ Unusable)(headers =>
        overCap(headers: _*) === "")
    }

    "be said as a file too large when it declares more" in {
      (FormFileParser.FileTooLarge must not(beEmpty[String])) and (overCap(
        declaring(Max + 64 * KiB + 1)) === FormFileParser.FileTooLarge) and
        (overCap(declaring(Long.MaxValue)) === FormFileParser.FileTooLarge)
    }

    "be a file too large on the round form from 2 MiB and 64 KiB and a byte: a body of 13 MiB is one" in {
      def roundForm(n: Long) = FormFileParser.overCap(request(declaring(n)), 2 * MiB)
      (roundForm(2 * MiB + 1) === "") and (roundForm(2 * MiB + 64 * KiB) === "") and
        (roundForm(2 * MiB + 64 * KiB + 1) === FormFileParser.FileTooLarge) and
        (roundForm(13 * MiB) === FormFileParser.FileTooLarge)
    }
  }

  "a body's posted fields" should {

    "leave out a field named as a conversion's, keeping the others" in {
      FormFileParser.posted(Map("upload:sourceFile:list" -> Seq("File:Forged.jpg"), "upload:x" -> Seq("1"),
        "name" -> Seq("Final"), "upload" -> Seq("2"), "sourceFileList" -> Seq("File:A.jpg"))) ===
        Map("name" -> Seq("Final"), "upload" -> Seq("2"), "sourceFileList" -> Seq("File:A.jpg"))
    }
  }
}
