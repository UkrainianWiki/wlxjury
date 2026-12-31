package ua.org.wikimedia.wlx.jury.cmd

import db.scalikejdbc.{ImageJdbc, MediaType, Round}
import org.specs2.mutable.Specification
import ua.org.wikimedia.wlx.jury.{CategoryOperation, CategoryRule, Image, ImageWithRating, Vote}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

/** A round's per-image filters named one by one (fix/file-list-reasons, V124): `PerImageFilters.failed` asks each
  * filter alone and says why a file is left out, without changing what the chain as a whole takes, which the fill,
  * the previews, "Count new files", the cut picker and R4's apply call. A source scan and pure functions: no database.
  */
class PerImageFiltersSpec extends Specification {
  sequential

  private val distributeImages = new DistributeImages(ImageJdbc)

  /** File `i` of a mixed set: by turns of a monument of region 14 or 80, large or small, heavy or light, a photo or a
    * video, by one of the COI accounts or not; every third in the category.
    */
  private def file(i: Long): Image = {
    val (w, h) = if (i % 2 == 0) (3000, 2000) else (1000, 800)
    Image(i, if (i % 5 == 0) s"File:F$i.webm" else s"File:F$i.jpg", None, None, w, h,
      Some(if (i % 7 == 0) s"80-101-$i" else s"14-101-$i"), author = Some(if (i % 4 == 0) "Member" else s"Author$i"),
      size = Some(if (i % 3 == 1) 100 * 1024 else 5 * 1024 * 1024))
  }

  private val files = (1L to 120L).map(file)
  private val inCategory = files.map(_.pageId).filter(_ % 3 != 2).toSet
  private val monuments = files.flatMap(_.monumentId).filterNot(_.endsWith("-22"))

  private val round = Round(Some(9), 1, Some("R"), 3, minMpx = Some(2), minImageSize = Some(1),
    mediaType = Some(MediaType.Image), regions = Some("14"), monuments = Some(monuments.mkString(",")))
  private val rule = CategoryRule(CategoryOperation.Include, Some("Category:X"), None)

  private def filters(r: Round = round, prev: Seq[Round] = Nil) =
    distributeImages.perImageFilters(r, prev, inCategory, Nil, Set("Member"), filterRule = Some(rule))

  private def rows(images: Seq[Image]) = images.map(ImageWithRating(_, Nil))

  "a round's per-image filters, named" should {

    "take, as a chain, exactly the files that fail no filter asked alone, on a mixed set" in {
      val f = filters()
      val taken = f(rows(files)).map(_.pageId)
      val none = rows(files).filter(f.failed(_).isEmpty).map(_.pageId)
      (taken === none) and (taken must not(beEmpty)) and (taken.size must be_<(files.size)) and
        // each file alone too
        (rows(files).forall(r => f(Seq(r)).nonEmpty == f.failed(r).isEmpty) must beTrue) and
        // each reason occurs in the set
        (rows(files).flatMap(f.failed).distinct.sorted === Seq("category", "coi", "media_type", "monument", "mpx",
          "region",
          "size").sorted)
    }

    "take each file once from rows of previous rounds, as the chain did, and name their thresholds" in {
      val prev = Round(Some(5), 1, Some("P"), 3)
      val r = round.copy(previous = Some("5"), prevSelectedBy = Some(2))
      val f = filters(r, Seq(prev))
      // two rows of each file (two previous rounds' votes): one with two approvals, one with one
      def voted(image: Image, approvals: Int) =
        ImageWithRating(image, (1 to approvals).map(j => Vote(image.pageId, j.toLong, 5L, 1)))
      val twoRounds = files.flatMap(i => Seq(voted(i, if (i.pageId % 6 == 0) 2 else 1), voted(i, 1)))
      val taken = f(twoRounds).map(_.pageId)
      (taken === twoRounds.filter(f.failed(_).isEmpty).map(_.pageId).distinct) and (taken must not(beEmpty)) and
        (f.failed(voted(file(6), 1)) === Seq("previous")) and (f.failed(voted(file(6), 2)) must beEmpty)
    }

    "give the first reason in the documented order: conflict of interest, a round left out, the category rule, " +
      "region, monument, special nomination, media type, size, megapixels, previous rounds" in {
        val f = filters()
        // 1: small, light, region 14, not by a member, in the category: size before megapixels
        // 4: by a member, light (4 % 3 == 1), large: conflict of interest first
        // 5: a video, small, out of the category (5 % 3 == 2): the category rule first
        // 7: region 80, small, light (7 % 3 == 1): region first
        // 22: its monument not listed, light: monument first
        // 6: passes every filter
        def first(i: Long) = FilterReason.first(f.failed(ImageWithRating(file(i), Nil)))
        val nomination = filters(round.copy(specialNomination = Some("No such nomination")))
        (FilterReason.Order === Seq("coi", "excluded_round", "category", "region", "monument", "nomination",
          "media_type",
          "size", "mpx", "previous", "other")) and
          (first(1) === Some("size")) and (first(4) === Some("coi")) and (first(5) === Some("category")) and
          (first(7) === Some("region")) and (first(22) === Some("monument")) and
          (first(6) must beNone) and
          (nomination.failed(ImageWithRating(file(6), Nil)) === Seq("nomination")) and
          (FilterReason.first(Seq("mpx", "excluded_round", "coi")) === Some("coi")) and
          (FilterReason.first(Seq("previous", "excluded_round")) === Some("excluded_round")) and
          (FilterReason.first(Nil) must beNone)
      }

    "be the values V124's check allows, no more and no fewer" in {
      val sql =
        new String(Files.readAllBytes(Paths.get("conf/db/migration/default/V124__Round_source_file_reason.sql")), UTF_8)
      val allowed = """(?s)CHECK \(BINARY reason IN \(([^)]*)\)\)""".r.findFirstMatchIn(sql).map(_.group(1)).toSeq
        .flatMap(_.split(",").map(_.trim.stripPrefix("'").stripSuffix("'")))
      allowed === FilterReason.Order
    }
  }
}
