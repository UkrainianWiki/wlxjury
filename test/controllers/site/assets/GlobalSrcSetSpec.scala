package controllers
package site.assets

import org.intracer.wmua.{Image, ThumbSizes}
import org.specs2.mutable.Specification

/** A gallery tile's larger sizes: of a file deleted on Commons, only those the cache keeps; in each size scheme. */
class GlobalSrcSetSpec extends Specification {
  sequential

  private def image(width: Int, height: Int): Image =
    Image(1L, "File:Photo.jpg", Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/Photo.jpg"), None, width,
      height)

  private def cached(px: Int) = s"/wikipedia/commons/thumb/a/ab/Photo.jpg/${px}px-Photo.jpg"

  "cachedSrcSet" should {

    "offer the thumbnails at both sizes of a file wider than them" in {
      Global.cachedSrcSet(image(4000, 3000), Global.gallerySizeX, Global.gallerySizeY) ===
        s"${cached(450)} 1.5x, ${cached(600)} 2x"
    }

    "leave out a size the file itself would be shown at, which srcSet offers" in {
      val small = image(500, 375)
      Global.srcSet(small, Global.gallerySizeX, Global.gallerySizeY) must contain("/a/ab/Photo.jpg 2x")
      Global.cachedSrcSet(small, Global.gallerySizeX, Global.gallerySizeY) === s"${cached(450)} 1.5x"
    }

    "be empty for a file no wider than its 1x size" in {
      Global.cachedSrcSet(image(300, 225), Global.gallerySizeX, Global.gallerySizeY) === ""
    }
  }

  "the standard scheme's thumbnails" should {
    import ThumbSizes.{Legacy, Standard}

    "take the narrowest standard width at least as wide as the tile: a 4:3 file 250, 375 and 500 high at 500, 500, 960" in {
      val photo = image(4000, 3000)
      (Global.resizeTo(photo, Global.gallerySizeY, Standard) === cached(500)) and
        (Global.heightSrcSet(photo, Global.gallerySizeY, Standard) === s"${cached(500)} 1.5x, ${cached(960)} 2x")
    }

    "take 330 and 500, 960 for the 300 × 250 box, and 250 and 250, 330 for the large view's strip" in {
      val photo = image(4000, 3000)
      (Global.resizeTo(photo, Global.gallerySizeX, Global.gallerySizeY, Standard) === cached(330)) and
        (Global.srcSet(photo, Global.gallerySizeX, Global.gallerySizeY, Standard) ===
          s"${cached(500)} 1.5x, ${cached(960)} 2x") and
        (Global.resizeTo(photo, Global.thumbSizeX, Global.thumbSizeY, Standard) === cached(250)) and
        (Global.srcSet(photo, Global.thumbSizeX, Global.thumbSizeY,
          Standard) === s"${cached(250)} 1.5x, ${cached(330)} 2x")
    }

    "take a panorama's 1280, its widest, also where it is shown wider" in {
      val panorama = image(5000, 1000)
      (Global.resizeTo(panorama, Global.gallerySizeY, Standard) === cached(1280)) and
        (Global.heightSrcSet(panorama, Global.gallerySizeY, Standard) === s"${cached(1280)} 1.5x, ${cached(1280)} 2x")
    }

    "show a file narrower than the standard width it would take as itself, as the legacy scheme does at its own" in {
      (Global.resizeTo(image(300, 225), Global.gallerySizeY,
        Standard) === "https://upload.wikimedia.org/wikipedia/commons/a/ab/Photo.jpg") and
        (Global.resizeTo(image(0, 0), Global.gallerySizeY, Standard) === Global.resizeTo(image(0, 0),
          Global.gallerySizeY))
    }

    "leave the legacy scheme's as they were" in {
      val photo = image(4000, 3000)
      (Global.resizeTo(photo, Global.gallerySizeY, Legacy) === cached(333)) and
        (Global.heightSrcSet(photo, Global.gallerySizeY, Legacy) === s"${cached(500)} 1.5x, ${cached(666)} 2x") and
        (Global.srcSet(photo, Global.gallerySizeX, Global.gallerySizeY, Legacy) ===
          Global.srcSet(photo, Global.gallerySizeX, Global.gallerySizeY)) and
        (Global.srcSet(photo, Global.gallerySizeX, Global.gallerySizeY) === s"${cached(450)} 1.5x, ${cached(600)} 2x")
    }
  }

}
