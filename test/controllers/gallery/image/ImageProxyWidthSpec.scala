package controllers
package gallery.image

import db.scalikejdbc._
import org.specs2.specification.AfterAll
import play.api.test.FakeRequest
import play.api.test.Helpers._
import services.{FakeWikimedia, LocalImageCacheService}
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image, ThumbSizes}
import views.TileImage

import java.awt.image.BufferedImage
import java.io.{ByteArrayInputStream, ByteArrayOutputStream, File}
import javax.imageio.ImageIO

/** The image proxy serves a stored file only at the widths the pages of either size scheme ask for
  * ([[LocalImageCacheService.servedWidths]]), or at a width on disk; another width is redirected to the nearest of
  * them, not scaled again on every request (P5). Wikimedia is a local server ([[FakeWikimedia]]).
  */
class ImageProxyWidthSpec extends ScopedDbSpec with FakeWikimedia with AfterAll {

  override def afterAll(): Unit = stopWikimedia()

  /** The paths Wikimedia was asked for that name one of the example's files (`names`, each the example's own, from
    * [[titled]]): the spec's examples run at once, so the requests of the others are beside them.
    */
  private def asked(names: String*): Seq[String] =
    wikimediaRequests.toArray.toSeq.map(_.toString).filter(path => names.exists(name => path.contains(s"/$name.")))

  /** A session of the juror [[store]] made. */
  private def signedIn(juror: User) = FakeRequest().withSession(Secured.UserName -> juror.email)

  /** `base` with a number of its own: the proxy finds a stored file by its title, among every example's files. */
  private def titled(base: String): String = s"${base}_${Unique.next()}"

  /** A file of Commons, at a page id of its own. */
  private def file(name: String): Image = commonsImage(Unique.pageIds(1).head, name)

  /** The images, voted on by one juror in one round; the juror (for the session). */
  private def store(imgs: Image*): User = {
    implicit val contest: ContestJury = newContest()
    val round = TestData.insertRound(Round(None, 1, None, contest.getId, createdAt = now, active = true)).getId
    val juror =
      TestData.createAccount(
        User("Juror", Unique.email("juror", "example.org"), None, Set("jury"), contestId = contest.id))
    TestData.insertImages(imgs)
    imgs.foreach(img =>
      TestData.insertVote(img.pageId, rate = 1, juryId = juror.getId, roundId = round, monumentId = img.monumentId))
    juror
  }

  private def proxy() = {
    val cache = new LocalImageCacheService(thumbsConfig(), system)
    (new ImageProxyController(stubControllerComponents(), cache), cache)
  }

  // an 800 × 600 file: shown at 150, 225, 300, 333, 450, 500, 600 and 666 in the legacy scheme (cached), at 250,
  // 330 and 500 (cached) and 960 in the standard one, at its own width, 800, as the file itself (cached), where a
  // standard tile at a pixel ratio of 2 would otherwise take the 960 wider than the file, and at its large view's
  // fallback, 960
  private val ShownAt = Seq(150, 225, 250, 300, 330, 333, 450, 500, 600, 666, 800, 960)

  "the widths served" should {
    "be both schemes' thumbnails, the file itself at its own width and the large view's fallback, no other of Wikimedia's sizes" in {
      LocalImageCacheService.servedWidths(commonsImage(1L, "New_file")) === ShownAt
    }

    "be Wikimedia's 250, 330, 500 and 960 in the standard scheme, and 1280 for a file wider than 1.9:1 only" in {
      (Global.standardWidths(4000, 2000) === Seq(250, 330, 500, 960, 1280)) and
        (Global.standardWidths(3800, 2000) === Seq(250, 330, 500, 960)) and
        (Global.standardWidths(3000, 4000) === Seq(250, 330, 500, 960)) and
        (Global.standardWidths(800, 0) === Seq(250, 330, 500, 960))
    }

    "be none for a file of unknown size: the pages show the file itself" in {
      LocalImageCacheService.servedWidths(commonsImage(1L, "New_file").copy(width = 0, height = 0)) === Nil
    }

    "include every width the pages ask the proxy for" in {
      val files = for {
        // of unknown height too: the pages still compute widths from the width (review follow-up)
        (w, h) <- Seq((800, 600), (4000, 3000), (3000, 4000), (640, 480), (10000, 1000), (200, 150), (300, 400),
          (800, 0), (4000, 0))
        name <- Seq("Photo.jpg", "Doc.pdf")
      } yield Image(1L, s"File:$name", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name"), None, w, h)
      def proxied(url: String) =
        Option.when(url.startsWith("/wikipedia/commons/thumb/"))(url.substring(url.lastIndexOf('/') + 1))
          .flatMap(LocalImageCacheService.thumbnailPx)
      forall(files) { file =>
        // a file deleted on Commons is asked for at its widths on disk, which are served as they are
        def boxes(x: Int, y: Int) = Seq(Global.resizeTo(file, x, y)) ++
          Global.srcSet(file, x, y).split(", ").map(_.split(" ").head)
        val urls = boxes(Global.gallerySizeX, Global.gallerySizeY) ++ boxes(Global.thumbSizeX, Global.thumbSizeY) ++
          Seq(1.0, 1.5, 2.0).map(f => Global.resizeTo(file, (Global.gallerySizeY * f).toInt)) ++
          Global.largeImage(file).fallback
        val widths = urls.flatMap(proxied)
        widths must not(beEmpty)
        LocalImageCacheService.servedWidths(file) must containAllOf(widths.distinct)
      }
    }
  }

  "the file itself" should {

    /** A 400 × 300 file, which a tile shows at its own width: no thumbnail is as wide as twice its tile. */
    def small(name: String) = file(name).copy(width = 400, height = 300)

    "be served at its own width, downloaded from Wikimedia's original once and cached, then from disk: as the type its first bytes are, never sniffed, privately cached" in {
      // 800 × 600: only the standard scheme's 960 reaches its width, which a standard tile at a pixel ratio of 2 takes
      val name = titled("New_file")
      val image = file(name)
      val juror = store(image)
      val (controller, cache) = proxy()

      val first = controller.serve(s"a/ab/$name.jpg/800px-$name.jpg")(signedIn(juror))
      val firstType = contentType(first)
      val second = controller.serve(s"a/ab/$name.jpg/800px-$name.jpg")(signedIn(juror))
      (status(first) === OK) and (firstType must beSome("image/jpeg")) and
        (header(X_CONTENT_TYPE_OPTIONS, first) must beSome("nosniff")) and
        (header(CACHE_CONTROL, first) must beSome("private, max-age=2592000")) and
        (status(second) === OK) and (contentType(second) must beSome("image/jpeg")) and
        (header(X_CONTENT_TYPE_OPTIONS, second) must beSome("nosniff")) and
        (cache.fileIfCached(image, 800).exists(_.isFile) must beTrue) and
        (asked(name) === Seq(s"/wikipedia/commons/a/ab/$name.jpg"))
    }

    "redirect a width beside its own that the pages don't ask for to the nearest they do, nothing fetched or cached" in {
      val name = titled("New_small")
      val image = small(name)
      val juror = store(image)
      val (controller, cache) = proxy()

      val result = controller.serve(s"a/ab/$name.jpg/401px-$name.jpg")(signedIn(juror))
      (status(result) === FOUND) and
        (redirectLocation(result) must beSome(s"/wikipedia/commons/thumb/a/ab/$name.jpg/400px-$name.jpg")) and
        (cache.fileIfCached(image, 401) must beNone) and (cache.fileIfCached(image, 400) must beNone) and
        (asked(name).isEmpty must beTrue)
    }

    "never be fetched at its own width for a file wider than every thumbnail: redirected to the nearest width served" in {
      // 1000 × 750: the legacy scheme's widest, 666, and the standard 960 are narrower: no page links it at 1000
      val name = titled("New_wide")
      val image = file(name).copy(width = 1000, height = 750)
      val juror = store(image)
      val (controller, cache) = proxy()

      val result = controller.serve(s"a/ab/$name.jpg/1000px-$name.jpg")(signedIn(juror))
      (status(result) === FOUND) and
        (redirectLocation(result) must beSome(s"/wikipedia/commons/thumb/a/ab/$name.jpg/960px-$name.jpg")) and
        (cache.fileIfCached(image, 1000) must beNone) and (asked(name).isEmpty must beTrue)
    }

    "serve a PNG cached as it came as a PNG, and refuse a file on disk of another type (an SVG's script), Wikimedia asked nothing" in {
      val drawing = titled("New_drawing")
      val script = titled("New_script")
      val png = small(drawing).copy(title = s"File:${drawing.replace('_', ' ')}.png",
        url = Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$drawing.png"))
      val jpg = small(script)
      val juror = store(png, jpg)
      val (controller, cache) = proxy()
      val pngBytes = {
        val out = new ByteArrayOutputStream()
        ImageIO.write(new BufferedImage(400, 300, BufferedImage.TYPE_INT_ARGB), "PNG", out)
        out.toByteArray
      }
      FakeWikimedia.placeFile(cache, png, 400, pngBytes)
      FakeWikimedia.placeFile(cache, jpg, 400, "<svg><script>alert(1)</script></svg>".getBytes("UTF-8"))

      val asPng = controller.serve(s"a/ab/$drawing.png/400px-$drawing.png")(signedIn(juror))
      val asScript = controller.serve(s"a/ab/$script.jpg/400px-$script.jpg")(signedIn(juror))
      (status(asPng) === OK) and (contentType(asPng) must beSome("image/png")) and
        (header(X_CONTENT_TYPE_OPTIONS, asPng) must beSome("nosniff")) and
        (status(asScript) === NOT_FOUND) and (asked(drawing, script).isEmpty must beTrue)
    }

    "serve a file on disk as the type its first bytes are, not its name's: a JPEG under a PNG's name as a JPEG" in {
      val name = titled("New_named")
      val named = small(name).copy(title = s"File:${name.replace('_', ' ')}.png",
        url = Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name.png"))
      val juror = store(named)
      val (controller, cache) = proxy()
      val jpeg = {
        val out = new ByteArrayOutputStream()
        ImageIO.write(new BufferedImage(400, 300, BufferedImage.TYPE_INT_RGB), "jpg", out)
        out.toByteArray
      }
      FakeWikimedia.placeFile(cache, named, 400, jpeg)

      val result = controller.serve(s"a/ab/$name.png/400px-$name.png")(signedIn(juror))
      (status(result) === OK) and (contentType(result) must beSome("image/jpeg")) and
        (asked(name).isEmpty must beTrue)
    }

    "never be fetched for a file only thumbnails show: a PDF at its width is its page's thumbnail, not cached" in {
      val name = titled("New_doc")
      val pdf = Image(Unique.pageIds(1).head, s"File:${name.replace('_', ' ')}.pdf",
        Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name.pdf"), None, 400, 300, Some("07-101-0002"))
      val juror = store(pdf)
      val (controller, cache) = proxy()

      val result = controller.serve(s"a/ab/$name.pdf/page1-400px-$name.pdf.jpg")(signedIn(juror))
      (status(result) === OK) and (cache.fileIfCached(pdf, 400) must beNone) and
        (asked(name) === Seq(s"/wikipedia/commons/thumb/a/ab/$name.pdf/page1-500px-$name.pdf.jpg"))
    }
  }

  "the tiles' images" should {
    "be this server's proxy URLs only, at widths it serves, the file itself at its own width among them, in either scheme" in {
      val files = for {
        (w, h) <- Seq((800, 600), (400, 300), (300, 150), (320, 250), (700, 525), (1000, 750), (4000, 3000),
          (6000, 1000), (3000, 4000), (200, 150), (800, 0))
        name <- Seq("Photo.jpg", "Doc.pdf")
      } yield Image(1L, s"File:$name", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$name"), None, w, h)
      def proxied(url: String) = LocalImageCacheService.thumbnailPx(url.substring(url.lastIndexOf('/') + 1))
      forall(files) { file =>
        val urls = Seq(ThumbSizes.Legacy, ThumbSizes.Standard).flatMap { sizes =>
          Seq(TileImage.tile(file, sizes), TileImage.commentsThumb(file, sizes)).flatMap(t =>
            t.src +: t.candidates.map(_._2))
        }
        forall(urls)(_ must startWith("/wikipedia/commons/thumb/")) and
          (LocalImageCacheService.servedWidths(file) must containAllOf(urls.flatMap(proxied).distinct))
      }
    }
  }

  "a thumbnail request" should {
    "be redirected from a width the pages don't ask for to the nearest one, nothing fetched or cached" in {
      val newFile = titled("New_file")
      val image = file(newFile)
      val juror = store(image)
      val (controller, cache) = proxy()

      val result = controller.serve(s"a/ab/$newFile.jpg/400px-$newFile.jpg")(signedIn(juror))
      status(result) === FOUND
      redirectLocation(result) must beSome(s"/wikipedia/commons/thumb/a/ab/$newFile.jpg/450px-$newFile.jpg")
      header(CACHE_CONTROL, result) must beNone
      forall(ShownAt :+ 400)(px => cache.fileIfCached(image, px) must beNone)

      // the width redirected to is served
      status(controller.serve(s"a/ab/$newFile.jpg/450px-$newFile.jpg")(signedIn(juror))) === OK
    }

    "keep a PDF's page prefix in the redirect" in {
      val newDoc = titled("New_doc")
      val pdf = Image(Unique.pageIds(1).head, s"File:${newDoc.replace('_', ' ')}.pdf",
        Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/$newDoc.pdf"),
        None, 800, 600, Some("07-101-0002"))
      val juror = store(pdf)
      val (controller, _) = proxy()

      val result = controller.serve(s"a/ab/$newDoc.pdf/page1-401px-$newDoc.pdf.jpg")(signedIn(juror))
      status(result) === FOUND
      redirectLocation(result) must beSome(s"/wikipedia/commons/thumb/a/ab/$newDoc.pdf/page1-450px-$newDoc.pdf.jpg")
    }

    "serve a width the pages ask for: a cached one of each scheme and the large view's fallback" in {
      val newFile = titled("New_file")
      val juror = store(file(newFile))
      val (controller, _) = proxy()

      status(controller.serve(s"a/ab/$newFile.jpg/333px-$newFile.jpg")(signedIn(juror))) === OK
      status(controller.serve(s"a/ab/$newFile.jpg/330px-$newFile.jpg")(signedIn(juror))) === OK
      status(controller.serve(s"a/ab/$newFile.jpg/960px-$newFile.jpg")(signedIn(juror))) === OK
    }

    "serve a width on disk that neither scheme asks for as it is, nothing fetched" in {
      val newFile = titled("New_file")
      val image = file(newFile)
      val juror = store(image)
      val (controller, cache) = proxy()
      FakeWikimedia.placeCached(cache, image, 400)

      val result = controller.serve(s"a/ab/$newFile.jpg/400px-$newFile.jpg")(signedIn(juror))
      (status(result) === OK) and (header(CACHE_CONTROL, result) must beSome) and
        (asked(newFile).isEmpty must beTrue)
    }

    "send a wider Wikimedia size than the fallback to the fallback, nothing fetched (no amplification)" in {
      val newFile = titled("New_file")
      val image = file(newFile)
      val juror = store(image)
      val (controller, cache) = proxy()

      forall(Seq(1280, 1920, 3840)) { px =>
        val result = controller.serve(s"a/ab/$newFile.jpg/${px}px-$newFile.jpg")(signedIn(juror))
        status(result) === FOUND
        redirectLocation(result) must beSome(s"/wikipedia/commons/thumb/a/ab/$newFile.jpg/960px-$newFile.jpg")
      }
      forall(ShownAt)(px => cache.fileIfCached(image, px) must beNone)
    }

    "send a file of unknown size to Wikimedia at its next size up, nothing fetched here" in {
      val newFile = titled("New_file")
      val juror = store(file(newFile).copy(width = 0, height = 0))
      val (controller, _) = proxy()

      // Wikimedia refuses 400 wide (T414805): the narrowest of its sizes no narrower is 500
      val result = controller.serve(s"a/ab/$newFile.jpg/400px-$newFile.jpg")(signedIn(juror))
      status(result) === SEE_OTHER
      redirectLocation(result) must
        beSome(s"https://upload.wikimedia.org/wikipedia/commons/thumb/a/ab/$newFile.jpg/500px-$newFile.jpg")
      asked(newFile).isEmpty must beTrue
    }

    "send a file not stored to Wikimedia at its next size up, a PDF's page prefix kept; signed out 401" in {
      val newFile = titled("New_file")
      val absent = titled("Missing")
      val (controller, _) = proxy()
      val juror = store(file(newFile))

      val missing = controller.serve(s"x/xx/$absent.jpg/400px-$absent.jpg")(signedIn(juror))
      status(missing) === SEE_OTHER
      redirectLocation(missing) must beSome(
        s"https://upload.wikimedia.org/wikipedia/commons/thumb/x/xx/$absent.jpg/500px-$absent.jpg")
      val pdf = controller.serve(s"x/xx/$absent.pdf/page1-167px-$absent.pdf.jpg")(signedIn(juror))
      redirectLocation(pdf) must beSome(
        s"https://upload.wikimedia.org/wikipedia/commons/thumb/x/xx/$absent.pdf/page1-250px-$absent.pdf.jpg")
      // one of Wikimedia's sizes as it is
      redirectLocation(controller.serve(s"x/xx/$absent.jpg/330px-$absent.jpg")(signedIn(juror))) must
        beSome(s"https://upload.wikimedia.org/wikipedia/commons/thumb/x/xx/$absent.jpg/330px-$absent.jpg")
      status(controller.serve(s"a/ab/$newFile.jpg/400px-$newFile.jpg")(FakeRequest())) === UNAUTHORIZED
    }

    "only ever send the browser to, or fetch from, Wikimedia at one of its sizes or the original" in {
      val newFile = titled("New_file")
      val newUnknown = titled("New_unknown")
      val errorFile = titled("Error_file")
      val errorWide = titled("Error_wide")
      val errorSmall = titled("Error_small")
      val absent = titled("Missing")
      // the widths of production's redirects (824, 167), the pages' and odd ones
      val widths = Seq(1, 19, 21, 150, 167, 225, 300, 333, 400, 450, 600, 666, 824, 961, 1466, 2000, 3839, 3840)
      val (controller, _) = proxy()
      // Error_ files fail to fetch: redirected to Wikimedia, the 900 and 300 wide ones where
      // the next size up (960, 330) is wider than the file
      val stored = Seq(file(newFile), file(newUnknown).copy(width = 0, height = 0),
        file(errorFile), file(errorWide).copy(width = 900, height = 675),
        file(errorSmall).copy(width = 300, height = 225))
      val juror = store(stored: _*)

      val locations = for {
        name <- stored.map(_.url.get.split('/').last.stripSuffix(".jpg")) :+ absent
        px <- widths ++ stored.flatMap(LocalImageCacheService.servedWidths)
        result = controller.serve(s"a/ab/$name.jpg/${px}px-$name.jpg")(signedIn(juror))
        if status(result) == SEE_OTHER
        url <- redirectLocation(result)
      } yield (name, url)
      val onWikimedia = locations.filterNot(_._2.startsWith("/"))
      onWikimedia.filter(_._2.startsWith("https://upload.wikimedia.org/")) must not(beEmpty)
      forall(onWikimedia) { case (name, url) =>
        val file = stored.find(_.url.exists(_.endsWith(s"/$name.jpg"))).filter(_.width > 0)
        FakeWikimedia.thumbnailWidth(url) match {
          // one of Wikimedia's sizes, narrower than the file if its width is known
          case Some(w) => (Global.wikimediaSteps must contain(w)) and (file.forall(w < _.width) must beTrue)
          // else the file itself
          case None => file.flatMap(_.url) must beSome(url)
        }
      }
      // the files the next size up is wider than are sent to the file itself
      onWikimedia.map(_._2) must contain(allOf(stored(3).url.get, stored(4).url.get))
      asked(newFile, newUnknown, errorFile, errorWide, errorSmall, absent).isEmpty must beFalse
      forall(asked(newFile, newUnknown, errorFile, errorWide, errorSmall, absent))(path =>
        FakeWikimedia.refused(path) must beFalse)
    }

    "send a 900 wide file at 824, or a 300 wide one at 280, to the file itself, never to a wider size" in {
      val errorWide = titled("Error_wide")
      val errorSmall = titled("Error_small")
      val wide = file(errorWide).copy(width = 900, height = 675)
      val small = file(errorSmall).copy(width = 300, height = 225)
      val juror = store(wide, small)
      val (controller, _) = proxy()

      forall(Seq(wide -> 824, small -> 280)) { case (file, px) =>
        val name = file.url.get.split('/').last
        // a width not served is first redirected here, to a served one
        val first = controller.serve(s"a/ab/$name/${px}px-$name")(signedIn(juror))
        val location = redirectLocation(first).filter(_.startsWith(ImageProxyController.ThumbPrefix))
          .map(local =>
            redirectLocation(controller.serve(local.stripPrefix(ImageProxyController.ThumbPrefix))(signedIn(juror))))
          .getOrElse(redirectLocation(first))
        location must beSome[String].which { url =>
          url == file.url.get || FakeWikimedia.thumbnailWidth(url).exists(w =>
            w < file.width && Global.wikimediaSteps.contains(w))
        }
      }
    }

    "serve a file deleted on Commons, cached at the standard widths only, at a round list's legacy widths: scaled from the narrowest wider on disk, else sent to the widest, Wikimedia asked nothing" in {
      // a 4000 × 3000 file of a standard contest, cached at 250, 330 and 500, then deleted; a finished round's lists
      // ask for it at the legacy widths (333 at 1x, 666 at 2x)
      val goneFile = titled("Gone")
      val image = commonsImage(Unique.pageIds(1).head, goneFile).copy(width = 4000, height = 3000)
      val juror = store(image)
      val (controller, cache) = proxy()
      Seq(250, 330, 500).foreach(FakeWikimedia.placeCached(cache, image, _))
      ImageJdbc.setDeleted(Seq(image.pageId))
      def ask(px: Int) = controller.serve(s"a/ab/$goneFile.jpg/${px}px-$goneFile.jpg")(signedIn(juror))

      val at333 = ask(333)
      val decoded = Option(ImageIO.read(new ByteArrayInputStream(contentAsBytes(at333).toArray)))
      val at666 = ask(666)
      (status(at333) === OK) and (decoded.map(_.getWidth) must beSome(333)) and
        (status(at666) === FOUND) and (redirectLocation(at666) must beSome(endWith(s"/500px-$goneFile.jpg"))) and
        (asked(goneFile).isEmpty must beTrue)
    }

    "send a file deleted on Commons to its widest thumbnail on disk named as today, not to one named by an older rule" in {
      val goneFile = titled("Gone")
      val image = commonsImage(Unique.pageIds(1).head, goneFile).copy(width = 4000, height = 3000)
      val juror = store(image)
      val (controller, cache) = proxy()
      Seq(250, 330).foreach(FakeWikimedia.placeCached(cache, image, _))
      // read as 500 wide, but not the name the cache opens at 500: a redirect to it would come back (a loop)
      val stray = cache.fileOnDisk(image, 330).map(f => new File(f.getParentFile, s"page1-500px-$goneFile.jpg"))
      stray.foreach(ImageIO.write(new BufferedImage(500, 375, BufferedImage.TYPE_INT_RGB), "JPEG", _))
      ImageJdbc.setDeleted(Seq(image.pageId))

      val result = controller.serve(s"a/ab/$goneFile.jpg/333px-$goneFile.jpg")(signedIn(juror))
      (stray.exists(_.isFile) must beTrue) and (status(result) === FOUND) and
        (redirectLocation(result) must beSome(
          endWith(s"/330px-$goneFile.jpg"))) and (asked(goneFile).isEmpty must beTrue)
    }

    "be 404 for a file deleted on Commons with no thumbnail on disk, Wikimedia asked nothing" in {
      val goneFile = titled("Gone")
      val image = file(goneFile)
      val juror = store(image)
      val (controller, _) = proxy()
      ImageJdbc.setDeleted(Seq(image.pageId))

      (status(controller.serve(s"a/ab/$goneFile.jpg/333px-$goneFile.jpg")(signedIn(juror))) === NOT_FOUND) and
        (asked(goneFile).isEmpty must beTrue)
    }

    "be 404 with a trailing slash, as its last segment isn't a thumbnail's name" in {
      val newFile = titled("New_file")
      val absent = titled("Missing")
      val juror = store(file(newFile))
      val (controller, _) = proxy()

      status(controller.serve(s"a/ab/$newFile.jpg/333px-$newFile.jpg/")(signedIn(juror))) === NOT_FOUND
      status(controller.serve(s"x/xx/$absent.jpg/333px-$absent.jpg/")(signedIn(juror))) === NOT_FOUND
    }
  }
}
