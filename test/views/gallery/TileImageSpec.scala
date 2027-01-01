package views
package gallery

import org.specs2.mutable.Specification
import testkit.ExamplesAtOnce
import ua.org.wikimedia.wlx.jury.{Image, ThumbSizes}

/** The shared tile's image as values ([[TileImage]], the own-gallery plan §3.2–§3.4): its ratio class, its box before
  * it loads, its `sizes`, and its `srcset` of this server's proxy URLs at each size scheme, narrower than the file.
  * The expected widths are worked out by hand from the plan's rules, not by the code under test.
  */
class TileImageSpec extends Specification with ExamplesAtOnce {

  override protected def parallelReason: String = "pure: values in, values out; its examples share nothing"

  private def image(width: Int, height: Int, name: String = "A.jpg") =
    Image(pageId = 1, title = s"File:$name", url = Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name"),
      width = width, height = height)

  private def thumb(px: Int, name: String = "A.jpg") = s"/wikipedia/commons/thumb/a/ab/$name/${px}px-$name"
  private def widths(t: TileImage) = t.candidates.map(_._1)

  "the ratio class" should {
    "be the file's width over its height rounded down to 0.05" in {
      (TileImage.ratioOf(4000, 3000) === 130) and (TileImage.ratioOf(3000, 4000) === 75) and
        (TileImage.ratioOf(1500, 1000) === 150) and (TileImage.ratioOf(1999, 1000) === 195) and
        (TileImage.ratioOf(1000, 1000) === 100) and (TileImage.ratioOf(1920, 1080) === 175)
    }

    "be at least 0.30 and at most 4.00" in {
      (TileImage.ratioOf(500, 3000) === 30) and (TileImage.ratioOf(6000, 1000) === 400) and
        (TileImage.ratioOf(4000, 1000) === 400)
    }

    "be 4:3 (1.30) for a file of no stored size" in {
      (TileImage.ratioOf(0, 0) === 130) and (TileImage.ratioOf(4000, 0) === 130)
    }

    "name its class with three digits" in {
      (TileImage.tile(image(4000, 3000), ThumbSizes.Legacy).ratioClass === "wlx-r-130") and
        (TileImage.tile(image(500, 3000), ThumbSizes.Legacy).ratioClass === "wlx-r-030") and
        (TileImage.tile(image(6000, 1000), ThumbSizes.Legacy).ratioClass === "wlx-r-400")
    }
  }

  "a 4:3 file's tile" should {
    val file = image(4000, 3000)

    "be 200 px high before it loads, and shown at most 247 px high" in {
      val t = TileImage.tile(file, ThumbSizes.Legacy)
      (t.box must beSome((267, 200))) and (t.sizes must beSome(329)) and (t.small must beFalse)
    }

    "list the legacy scheme's height-250, -375 and -500 widths, the 1x one its src" in {
      val t = TileImage.tile(file, ThumbSizes.Legacy)
      (widths(t) === Seq(333, 500, 666)) and (t.src === thumb(333)) and
        (t.srcset === s"${thumb(333)} 333w, ${thumb(500)} 500w, ${thumb(666)} 666w")
    }

    "list the standard scheme's 250, 330, 500 and 960, the 1x one 330" in {
      val t = TileImage.tile(file, ThumbSizes.Standard)
      (widths(t) === Seq(250, 330, 500, 960)) and (t.src === thumb(330))
    }

    "list only this server's proxy URLs" in {
      forall(Seq(ThumbSizes.Legacy, ThumbSizes.Standard)) { sizes =>
        forall(TileImage.tile(file, sizes).candidates)(_._2 must startWith("/wikipedia/commons/thumb/"))
      }
    }
  }

  "a portrait's tile" should {
    "be 150 x 200, shown at most 185 wide, at 187, 281 and 375 in the legacy scheme" in {
      val t = TileImage.tile(image(3000, 4000), ThumbSizes.Legacy)
      (t.box must beSome((150, 200))) and (t.sizes must beSome(185)) and (widths(t) === Seq(187, 281, 375))
    }
  }

  "a panorama's tile" should {
    "add 1280 in the standard scheme, its widest the src when the tile is wider still" in {
      val t = TileImage.tile(image(6000, 1000), ThumbSizes.Standard)
      (widths(t) === Seq(250, 330, 500, 960, 1280)) and (t.sizes must beSome(1482)) and (t.src === thumb(1280)) and
        (t.box must beSome((1200, 200)))
    }

    "keep the legacy widths, wider than 1280" in {
      widths(TileImage.tile(image(6000, 1000), ThumbSizes.Legacy)) === Seq(1500, 2250, 3000)
    }

    "not add 1280 to a file of 1.9:1 or less" in {
      widths(TileImage.tile(image(1900, 1000), ThumbSizes.Standard)) === Seq(250, 330, 500, 960)
    }
  }

  "a file less than 247 px high, the tallest row" should {
    val file = image(300, 150)

    "be shown at its own size, never enlarged" in {
      val t = TileImage.tile(file, ThumbSizes.Legacy)
      (t.small must beTrue) and (t.box must beSome((300, 150)))
    }

    "keep the file itself as its src, through the proxy at its own width, without a srcset, where no width is narrower than it" in {
      val t = TileImage.tile(file, ThumbSizes.Legacy)
      (t.candidates must beEmpty) and (t.sizes must beNone) and (t.src === thumb(300))
    }

    "keep the file itself in the standard scheme too: its one narrower width, 250, is less than it is shown" in {
      val t = TileImage.tile(file, ThumbSizes.Standard)
      (t.candidates must beEmpty) and (t.sizes must beNone) and (t.src === thumb(300))
    }

    "keep its url as before where it is not on Commons, which the proxy doesn't cache" in {
      val elsewhere = file.copy(url = Some("https://example.org/files/A.jpg"))
      TileImage.tile(elsewhere, ThumbSizes.Legacy).src === "https://example.org/files/A.jpg"
    }

    "be shown at its own size between the base row's 200 px and the tallest row's 247, where a row would enlarge it" in {
      forall(Seq(ThumbSizes.Legacy, ThumbSizes.Standard)) { sizes =>
        val t = TileImage.tile(image(400, 230), sizes)
        (t.small must beTrue) and (t.box must beSome((400, 230))) and (t.candidates must beEmpty)
      }
    }

    "not be a small one from 247 px high" in {
      TileImage.tile(image(4000, 247), ThumbSizes.Standard).small must beFalse
    }
  }

  "a file only a little wider than it is shown" should {
    "keep the file itself, without a srcset, where no narrower width is as wide as it is shown" in {
      // 320 x 250: shown 316 wide at 247 px high; of the standard widths only 250 is narrower than the file
      val t = TileImage.tile(image(320, 250), ThumbSizes.Standard)
      (t.small must beFalse) and (t.candidates must beEmpty) and (t.sizes must beNone) and
        (t.src === thumb(320)) and (t.box must beSome((256, 200)))
    }
  }

  "a file of no stored size" should {
    "have the 4:3 box, a src and no srcset nor sizes" in {
      forall(Seq(ThumbSizes.Legacy, ThumbSizes.Standard)) { sizes =>
        val t = TileImage.tile(image(0, 0), sizes)
        (t.box must beSome((260, 200))) and (t.candidates must beEmpty) and (t.sizes must beNone) and
          (t.src must not(beEmpty[String]))
      }
    }

    "with a width but no height, have the 4:3 box and fit the 300 x 250 gallery box, not ask for the file's width" in {
      val file = image(6000, 0)
      val legacy = TileImage.tile(file, ThumbSizes.Legacy)
      val standard = TileImage.tile(file, ThumbSizes.Standard)
      (legacy.box must beSome((260, 200))) and (legacy.ratioClass === "wlx-r-130") and
        (legacy.sizes must beSome(300)) and (widths(legacy) === Seq(300, 450, 600)) and (legacy.src === thumb(300)) and
        (standard.sizes must beSome(300)) and (widths(standard) === Seq(250, 330, 500, 960)) and
        (standard.src === thumb(330))
    }
  }

  "a file between the thumbnails a pixel ratio of 2 takes" should {
    // the file itself through the proxy at its own width, cached there
    val own = thumb(400)

    "list the file itself as its widest candidate, through the proxy at its own width: no thumbnail is as wide as twice the tile" in {
      // 400 x 300: shown 329 wide; the legacy 500 and 666 and the standard 500 and 960 are wider than the file
      val legacy = TileImage.tile(image(400, 300), ThumbSizes.Legacy)
      val standard = TileImage.tile(image(400, 300), ThumbSizes.Standard)
      (legacy.candidates === Seq(333 -> thumb(333), 400 -> own)) and (legacy.src === thumb(333)) and
        (standard.candidates === Seq(250 -> thumb(250), 330 -> thumb(330), 400 -> own)) and
        (standard.src === thumb(330))
    }

    "in the standard scheme up to the 960 a pixel ratio of 2 would take: a 700 x 525 file" in {
      (widths(TileImage.tile(image(700, 525), ThumbSizes.Standard)) === Seq(250, 330, 500, 700)) and
        (widths(TileImage.tile(image(700, 525), ThumbSizes.Legacy)) === Seq(333, 500, 666))
    }

    "not list the file itself once a thumbnail is twice as wide as the tile, nor a file only thumbnails show" in {
      (widths(TileImage.tile(image(4000, 3000), ThumbSizes.Standard)) must not(contain(4000))) and
        (widths(TileImage.tile(image(6000, 1000), ThumbSizes.Standard)) === Seq(250, 330, 500, 960, 1280)) and
        forall(TileImage.tile(image(400, 300, "V.webm"), ThumbSizes.Standard).candidates)(
          _._2 must startWith("/wikipedia/commons/thumb/"))
    }
  }

  "a tile" should {
    "never list a Wikimedia URL, nor have one as its src, in either scheme" in {
      val files = Seq(image(4000, 3000), image(400, 300), image(300, 150), image(320, 250), image(700, 525),
        image(6000, 1000), image(800, 0), image(400, 300, "V.webm"), image(400, 300, "D.svg"))
      forall(for (f <- files; sizes <- Seq(ThumbSizes.Legacy, ThumbSizes.Standard)) yield TileImage.tile(f, sizes)) {
        t => (t.src must startWith("/wikipedia/commons/thumb/")) and forall(t.candidates)(_._2 must startWith("/"))
      }
    }
  }

  "a video's tile" should {
    "list its stills, narrower than the video" in {
      val t = TileImage.tile(image(1920, 1080, "V.webm"), ThumbSizes.Legacy)
      (widths(t) === Seq(444, 666, 888)) and (t.src === "/wikipedia/commons/thumb/a/ab/V.webm/444px--V.webm.jpg")
    }
  }

  "the comments report's thumbnail, of the 300 x 250 box" should {
    val file = image(4000, 3000)

    "list the legacy box at 1x, 1.5x and 2x, its box the file's proportions" in {
      val t = TileImage.commentsThumb(file, ThumbSizes.Legacy)
      (widths(t) === Seq(300, 450, 600)) and (t.src === thumb(300)) and (t.box must beSome((300, 225)))
    }

    "be shown 200 px wide beside the text, the column's width at most 240 px high on a phone" in {
      // 4:3: 200 x 150 beside the text, 320 x 240 on a phone; a portrait 150 x 200 and 180 x 240
      (TileImage.commentsThumb(file, ThumbSizes.Legacy).sizesAttribute must
        beSome("(max-width: 575.98px) 320px, 200px")) and
        (TileImage.commentsThumb(image(3000, 4000), ThumbSizes.Legacy).sizesAttribute must
          beSome("(max-width: 575.98px) 180px, 150px"))
    }

    "be as wide as a phone's window for a panorama, which the column cuts" in {
      TileImage.commentsThumb(image(6000, 1000), ThumbSizes.Standard).sizesAttribute must
        beSome("(max-width: 575.98px) 100vw, 200px")
    }

    "list the standard widths in the standard scheme" in {
      val t = TileImage.commentsThumb(file, ThumbSizes.Standard)
      (widths(t) === Seq(250, 330, 500, 960)) and (t.src === thumb(250))
    }

    "have no box without a stored size, nor sizes" in {
      val t = TileImage.commentsThumb(image(0, 0), ThumbSizes.Legacy)
      (t.box must beNone) and (t.sizesAttribute must beNone)
    }
  }

  "a deleted file's tile" should {
    "list its widths on disk only, the narrowest at least as wide as it is shown its src, in the row's box" in {
      // a 4:3 file shown at most 329 px wide (247 high), 267 x 200 at the base row
      val t = TileImage.deleted(image(4000, 3000), Seq(120, 330, 500))
      (widths(t) === Seq(120, 330, 500)) and (t.src === thumb(330)) and (t.sizes must beSome(329)) and
        (t.box must beSome((267, 200))) and (t.ratioClass === "wlx-r-130") and
        (t.candidates.map(_._2) === Seq(thumb(120), thumb(330), thumb(500)))
    }

    "take its widest on disk where none is as wide as it is shown, never the file itself" in {
      val t = TileImage.deleted(image(4000, 3000), Seq(120, 250))
      (t.src === thumb(250)) and (t.candidates.map(_._2) must not(contain(beMatching(".*upload\\.wikimedia.*"))))
    }

    "be shown at its own size at most when it is less than 247 px high" in {
      val t = TileImage.deleted(image(400, 200), Seq(250, 333))
      (t.small must beTrue) and (t.sizes must beSome(400)) and (t.box must beSome((400, 200))) and
        (t.src === thumb(333))
    }

    "have no srcset with none on disk, its box kept, as before" in {
      val t = TileImage.deleted(image(4000, 3000), Nil)
      (t.candidates must beEmpty) and (t.sizesAttribute must beNone) and (t.box must beSome((267, 200))) and
        (t.src === thumb(333))
    }
  }

  "a tile's sizes attribute" should {
    "be its one width, with no phone's" in {
      TileImage.tile(image(4000, 3000), ThumbSizes.Legacy).sizesAttribute must beSome("329px")
    }
  }
}
