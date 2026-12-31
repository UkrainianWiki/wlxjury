package controllers
package site.assets

import org.specs2.mutable.Specification
import ua.org.wikimedia.wlx.jury.Image

class GlobalLegacyThumbUrlSpec extends Specification {
  sequential

  private def jpegImage(url: String, width: Int = 800, height: Int = 600): Image =
    Image(pageId = 1L, title = "File:Corallus.jpg", url = Some(url), width = width, height = height)

  private def pdfImage(url: String): Image =
    Image(pageId = 2L, title = "File:Report.pdf", url = Some(url), width = 800, height = 600)

  private def tifImage(url: String): Image =
    Image(pageId = 3L, title = "File:Painting.tif", url = Some(url), width = 800, height = 600)

  private def tiffImage(url: String): Image =
    Image(pageId = 4L, title = "File:Painting.tiff", url = Some(url), width = 800, height = 600)

  private val httpsUrl = "https://upload.wikimedia.org/wikipedia/commons/9/9e/Corallus.jpg"
  private val protoUrl = "//upload.wikimedia.org/wikipedia/commons/9/9e/Corallus.jpg"
  private val pdfHttps = "https://upload.wikimedia.org/wikipedia/commons/a/ab/Report.pdf"
  private val tifHttps = "https://upload.wikimedia.org/wikipedia/commons/b/bc/Painting.tif"
  private val tiffHttps = "https://upload.wikimedia.org/wikipedia/commons/c/cd/Painting.tiff"

  // Long title: > 165 UTF-8 bytes → thumbnail.jpg replaces the filename
  private val longTitle = "File:" + "А" * 100 // 100 Cyrillic chars = 200 UTF-8 bytes
  private def longTitleImage(url: String): Image =
    Image(pageId = 5L, title = longTitle, url = Some(url), width = 800, height = 600)

  "legacyThumbUrl" should {

    "produce a root-relative URL (no scheme or host)" in {
      val result = Global.legacyThumbUrl(jpegImage(httpsUrl), px = 250)
      result must startWith("/wikipedia/commons/thumb/")
      result must not contain "upload.wikimedia.org"
      result must not contain "http"
    }

    "produce a root-relative URL from a protocol-relative source URL" in {
      val result = Global.legacyThumbUrl(jpegImage(protoUrl), px = 250)
      result must startWith("/wikipedia/commons/thumb/")
      result must not contain "upload.wikimedia.org"
    }

    "include the hash path segments from the original URL" in {
      val result = Global.legacyThumbUrl(jpegImage(httpsUrl), px = 250)
      result must contain("/9/9e/Corallus.jpg/")
    }

    "produce the correct full relative URL" in {
      val result = Global.legacyThumbUrl(jpegImage(httpsUrl), px = 250)
      result mustEqual "/wikipedia/commons/thumb/9/9e/Corallus.jpg/250px-Corallus.jpg"
    }

    "embed the requested pixel width in the filename segment" in {
      val result = Global.legacyThumbUrl(jpegImage(httpsUrl), px = 324)
      result must endWith("/324px-Corallus.jpg")
    }

    "add page1- prefix for PDF files" in {
      val result = Global.legacyThumbUrl(pdfImage(pdfHttps), px = 250)
      result must contain("page1-")
    }

    "append .jpg suffix for PDF thumbnails" in {
      val result = Global.legacyThumbUrl(pdfImage(pdfHttps), px = 250)
      result must endWith(".jpg")
    }

    "add lossy-page1- prefix for TIF files" in {
      val result = Global.legacyThumbUrl(tifImage(tifHttps), px = 250)
      result must contain("lossy-page1-")
    }

    "add lossy-page1- prefix for TIFF files" in {
      val result = Global.legacyThumbUrl(tiffImage(tiffHttps), px = 250)
      result must contain("lossy-page1-")
    }

    "append .jpg suffix for TIF thumbnails" in {
      val result = Global.legacyThumbUrl(tifImage(tifHttps), px = 250)
      result must endWith(".jpg")
    }

    "use thumbnail.jpg for images with title longer than 165 UTF-8 bytes" in {
      val url = "https://upload.wikimedia.org/wikipedia/commons/d/de/" + ("A" * 50) + ".jpg"
      val result = Global.legacyThumbUrl(longTitleImage(url), px = 250)
      result must contain("thumbnail.jpg")
    }

    "use the actual filename for images with title within 165 UTF-8 bytes" in {
      val result = Global.legacyThumbUrl(jpegImage(httpsUrl), px = 250)
      result must contain("Corallus.jpg")
      result must not contain "thumbnail.jpg"
    }

    "render an SVG as PNG, as Wikimedia names it" in {
      val svg = Image(6L, "File:1 green.svg", Some("https://upload.wikimedia.org/wikipedia/commons/c/c0/1_green.svg"),
        width = 212, height = 212)
      Global.legacyThumbUrl(svg, px = 250) mustEqual "/wikipedia/commons/thumb/c/c0/1_green.svg/250px-1_green.svg.png"
    }

    "show a video by its still, as Wikimedia names it" in {
      val webm = Image(7L, "File:Rio Pando 1.webm",
        Some("https://upload.wikimedia.org/wikipedia/commons/5/5c/Rio_Pando_1.webm?utm_source=commons.wikimedia.org"),
        width = 4096, height = 2160)
      Global.legacyThumbUrl(webm, px = 250) mustEqual
        "/wikipedia/commons/thumb/5/5c/Rio_Pando_1.webm/250px--Rio_Pando_1.webm.jpg"
    }

    "name a long-titled file's thumbnail by its extension" in {
      val title = "File:" + "А" * 100 + ".svg"
      val url = "https://upload.wikimedia.org/wikipedia/commons/d/de/" + ("A" * 50) + ".svg"
      Global.legacyThumbUrl(Image(8L, title, Some(url), width = 800, height = 600), px = 250) must
        endWith("/250px-thumbnail.svg.png")
    }
  }
}
