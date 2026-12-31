package services
package distribution
package source

import org.specs2.mutable.Specification
import services.distribution.RoundDistributionHandler.ResolveChunk
import ua.org.wikimedia.wlx.jury.Image

/** A list round's line outcomes as values (R1, R6a): those known on saving
  * ([[RoundSourceSnapshot.savedOutcomes]]: unreadable, a duplicate title, else pending) and those the fill's
  * lookup gives a chunk of pending lines from Commons' answer ([[ResolveChunk.outcomes]]: found, renamed,
  * duplicate, missing, unresolved, unreadable). No app, no Commons. The request through the form and the fill
  * that stores them: [[controllers.round.source.RoundSourceCheckSpec]].
  */
class ListLineOutcomesUnitSpec extends Specification {
  sequential

  private val one = Image(101L, "File:One.jpg", None, None, 1000, 800)
  private val two = Image(102L, "File:New two.jpg", None, None, 1000, 800)
  private val three = Image(103L, "File:Three.jpg", None, None, 1000, 800)

  /** Commons' answer for a chunk: its files by title, the titles it has no page of, and its redirects. */
  private def chunk(lines: Seq[String], files: Seq[Image] = Seq(one, two, three), missing: Set[String] = Set.empty,
      targets: Map[String, String] = Map.empty): ResolveChunk = {
    val numbered = lines.zipWithIndex.map { case (raw, i) => (i + 1, raw) }
    ResolveChunk(1, numbered, files.map(f => f.title -> f).toMap, missing, targets)
  }

  /** Each line's (number, outcome, page id of the file it names). */
  private def outcomes(c: ResolveChunk, listed: Set[Long] = Set.empty): Seq[(Int, String, Option[Long])] =
    c.outcomes(listed).map { case (n, outcome, file) => (n, outcome, file.map(_.pageId)) }

  "a line Commons answers by its title" should {

    "be found, with its file, also named without its namespace" in {
      outcomes(chunk(Seq("File:One.jpg", "Three.jpg"))) === Seq((1, "found", Some(101L)), (2, "found", Some(103L)))
    }

    "be found when the page id it gives is the file's" in {
      outcomes(chunk(Seq("One.jpg\tfile_id=101"))) === Seq((1, "found", Some(101L)))
    }
  }

  "a line Commons answers by a redirect" should {
    "be renamed, with the file it redirects to" in {
      outcomes(chunk(Seq("File:Old two.jpg"), targets = Map("File:Old two.jpg" -> "File:New two.jpg"))) ===
        Seq((1, "renamed", Some(102L)))
    }
  }

  "a line naming a file another line named" should {

    "be a duplicate of an earlier line, by its old or its new name, with the file" in {
      val c = chunk(Seq("File:Old two.jpg", "File:New two.jpg", "File:Older two.jpg"),
        targets = Map("File:Old two.jpg" -> "File:New two.jpg", "File:Older two.jpg" -> "File:New two.jpg"))
      outcomes(c) === Seq((1, "renamed", Some(102L)), (2, "duplicate", Some(102L)), (3, "duplicate", Some(102L)))
    }

    "be a duplicate of a file an earlier chunk of the version listed, the first line too" in {
      outcomes(chunk(Seq("File:One.jpg", "File:Three.jpg")), listed = Set(101L)) ===
        Seq((1, "duplicate", Some(101L)), (2, "found", Some(103L)))
    }

    "be a duplicate of a line that gave the file's page id" in {
      outcomes(chunk(Seq("One.jpg\tfile_id=101", "One.jpg\tfile_id=101"))) ===
        Seq((1, "found", Some(101L)), (2, "duplicate", Some(101L)))
    }
  }

  "a line whose page id isn't Commons' for its name" should {

    "be unresolved, with Commons' file, never taken as a duplicate" in {
      outcomes(chunk(Seq("One.jpg\tfile_id=999")), listed = Set(101L)) === Seq((1, "unresolved", Some(101L)))
    }

    "not make a later line naming the file a duplicate" in {
      outcomes(chunk(Seq("One.jpg\tfile_id=999", "One.jpg\tfile_id=101", "File:One.jpg"))) ===
        Seq((1, "unresolved", Some(101L)), (2, "found", Some(101L)), (3, "duplicate", Some(101L)))
    }
  }

  "a line Commons has no file for" should {

    "be missing when Commons has no page of the title, or of the one it redirects to" in {
      outcomes(chunk(Seq("File:Gone.jpg", "File:Old gone.jpg"), missing = Set("File:Gone.jpg"),
        targets = Map("File:Old gone.jpg" -> "File:Gone.jpg"))) === Seq((1, "missing", None), (2, "missing", None))
    }

    "be unresolved when Commons answers the title with no file, not even one it gives under another title" in {
      // Commons gives a file without saying which title it answers: never guessed
      outcomes(
        chunk(Seq("File:Asked.jpg"), files = Seq(Image(102L, "File:Something else.jpg", None, None, 1000, 800)))) ===
        Seq((1, "unresolved", None))
    }

    "be unresolved when it redirects to a title Commons has no file of" in {
      outcomes(chunk(Seq("File:Old four.jpg"), targets = Map("File:Old four.jpg" -> "File:Four.jpg"))) ===
        Seq((1, "unresolved", None))
    }
  }

  "a line that names no file" should {
    "be unreadable: no file title, a page id that is none, a skipped entry" in {
      outcomes(chunk(Seq("https://example.org/x", "One.jpg\tfile_id=abc", "One.jpg\tround_status=dq"))) ===
        Seq((1, "unreadable", None), (2, "unreadable", None), (3, "unreadable", None))
    }
  }

  "the outcomes" should {
    "keep the lines' numbers and order" in {
      val c =
        ResolveChunk(7, Seq(7 -> "File:Three.jpg", 9 -> "File:One.jpg"), Map(one.title -> one, three.title -> three),
          Set.empty, Map.empty)
      c.outcomes(Set.empty).map { case (n, o, f) => (n, o, f.map(_.pageId)) } ===
        Seq((7, "found", Some(103L)), (9, "found", Some(101L)))
    }
  }

  "a list's lines on saving" should {

    "be unreadable with no file title, a duplicate with an earlier line's title, else pending" in {
      RoundSourceSnapshot.savedOutcomes(Seq("File:One.jpg", "https://example.org/x", "One.jpg", "File:Two.jpg")) ===
        Seq("pending", "unreadable", "duplicate", "pending")
    }

    "never be a duplicate by its title when a line gives a page id, nor make a later line one" in {
      RoundSourceSnapshot.savedOutcomes(Seq("One.jpg\tfile_id=999", "One.jpg", "One.jpg\tfile_id=101", "One.jpg")) ===
        Seq("pending", "pending", "pending", "duplicate")
    }
  }
}
