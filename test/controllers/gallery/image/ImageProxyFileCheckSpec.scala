package controllers
package gallery.image

import db.scalikejdbc._
import org.specs2.specification.AfterAll
import play.api.test.FakeRequest
import play.api.test.Helpers._
import scalikejdbc._
import services.imports.{CommonsFileCheck, FakeCommonsSource, FakeFile}
import services.{FakeWikimedia, LocalImageCacheService}
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicLong}
import javax.imageio.ImageIO
import scala.concurrent.duration._

/** A thumbnail request for a stored file that Wikimedia doesn't have asks Commons
  * ([[CommonsFileCheck]]) whether the file was renamed or deleted. Wikimedia is a local
  * server ([[FakeWikimedia]]); Commons is a fake.
  */
class ImageProxyFileCheckSpec extends ScopedDbSpec with FakeWikimedia with AfterAll {

  /** The example's tag of its file names (`Gone_<n>`), one value per example: the proxy finds a stored file by its
    * title, and by a title it had before a rename, among every file, so each example's are its own beside the
    * spec's other examples, which run at once, and other specs.
    */
  private final case class Tag(n: Long)
  private def newTag(): Tag = Tag(Unique.next())

  /** The example's file `name` (underscores, as a url has it): `<name>_<n>`. FakeWikimedia answers by its prefix. */
  private def n(name: String)(implicit tag: Tag): String = s"${name}_${tag.n}"

  /** [[n]] as a title has it, with spaces. */
  private def t(name: String)(implicit tag: Tag): String = n(name).replace('_', ' ')

  override def afterAll(): Unit = stopWikimedia()

  private def thumb(name: String) = s"a/ab/$name.jpg/333px-$name.jpg"

  /** A session of the juror [[store]] made. */
  private def signedIn(juror: User) = FakeRequest().withSession(Secured.UserName -> juror.email)

  /** A session for the controllers whose user lookup is a stub: any user name. */
  private val stubSession = FakeRequest().withSession(Secured.UserName -> Unique.email("juror", "example.org"))

  /** A file of Commons, at a page id of its own. */
  private def file(name: String): Image = commonsImage(Unique.pageIds(1).head, name)

  /** The controller, with an empty local cache and the files Commons has. */
  private def controller(commons: Seq[Image]): (ImageProxyController, FakeCommonsSource, CommonsFileCheck) = {
    val (proxy, source, check, _) = withCache(commons)
    (proxy, source, check)
  }

  /** [[controller]], and its cache. */
  private def withCache(commons: Seq[Image])
      : (ImageProxyController, FakeCommonsSource, CommonsFileCheck, LocalImageCacheService) = {
    val source = new FakeCommonsSource(commons.map(FakeFile(_)))
    val check = new CommonsFileCheck(source, batchWindow = 20.millis)
    val cache = new LocalImageCacheService(thumbsConfig(), system, Some(check))
    (new ImageProxyController(stubControllerComponents(), cache), source, check, cache)
  }

  /** The image, voted on by one juror in one round; the juror. */
  private def store(img: Image): User = {
    implicit val contest: ContestJury = newContest()
    val round = TestData.insertRound(Round(None, 1, None, contest.getId, createdAt = now, active = true)).getId
    val juror =
      TestData.createAccount(
        User("Juror", Unique.email("juror", "example.org"), None, Set("jury"), contestId = contest.id))
    TestData.insertImages(Seq(img))
    TestData.insertVote(img.pageId, rate = 1, juryId = juror.getId, roundId = round, monumentId = img.monumentId)
    juror
  }

  private def count(query: SQL[Nothing, NoExtractor]): Int = query.map(_.int(1)).single().getOrElse(0)

  "a thumbnail request" should {
    "be refused without signing in, without fetching or asking anything" in {
      implicit val tag: Tag = newTag()
      val gone = file(n("Gone"))
      store(gone)
      val (proxy, source, check) = controller(Nil)

      status(proxy.serve(thumb(n("Gone")))(FakeRequest())) === UNAUTHORIZED
      check.stop()
      source.detailCalls.get === 0
      count(sql"SELECT COUNT(*) FROM images WHERE page_id = ${gone.pageId} AND deleted_at IS NOT NULL") === 0
    }

    "be served to a session user name with spaces or capitals, as the pages are" in {
      implicit val tag: Tag = newTag()
      val juror = store(file(n("New_file")))
      val (proxy, _, check) = controller(Nil)
      val spelled = " " + juror.email.capitalize.replace("@example.org", "@Example.org")

      status(proxy.serve(thumb(n("New_file")))(FakeRequest().withSession(Secured.UserName -> spelled))) === OK
      check.stop()
      ok
    }

    "look the user up once for the thumbnails a gallery asks for at once" in {
      val lookups = new AtomicInteger()
      val asked = new CountDownLatch(1)
      val proxy = new ImageProxyController(stubControllerComponents(), new LocalImageCacheService(thumbsConfig(), system),
        () => System.currentTimeMillis(),
        { _ =>
          lookups.incrementAndGet(); asked.await(10, SECONDS); true
        })

      // the lookup still under way when all 20 have asked; let go whatever fails
      val results =
        try (1 to 20).map(n => proxy.serve(s"x/xx/Missing$n.jpg/250px-Missing$n.jpg")(stubSession))
        finally asked.countDown()
      results.map(status(_)).distinct === Seq(SEE_OTHER)
      lookups.get === 1
    }

    "look a refused user up again sooner than an allowed one, as they may have just been added" in {
      val clock = new AtomicLong(0L)
      val allowed = new AtomicBoolean(false)
      val proxy = new ImageProxyController(stubControllerComponents(), new LocalImageCacheService(thumbsConfig(), system),
        () => clock.get, _ => allowed.get)
      val missing = "x/xx/Missing.jpg/250px-Missing.jpg"

      status(proxy.serve(missing)(stubSession)) === UNAUTHORIZED
      allowed.set(true)
      status(proxy.serve(missing)(stubSession)) === UNAUTHORIZED // within the refusal's few seconds
      clock.set(ImageProxyController.RefusedTtl.toMillis)
      status(proxy.serve(missing)(stubSession)) === SEE_OTHER

      allowed.set(false)
      clock.set(ImageProxyController.RefusedTtl.toMillis * 2)
      status(proxy.serve(missing)(stubSession)) === SEE_OTHER // an access is kept the whole ViewerTtl
    }
  }

  "a thumbnail Wikimedia doesn't have [J-18]" should {

    "be served under the file's new name when Commons renamed it, and stored so" in {
      implicit val tag: Tag = newTag()
      val old = file(n("Old_name"))
      val juror = store(old)
      val (proxy, _, check) = controller(Seq(renamed(old, n("New_name"))))

      val result = proxy.serve(thumb(n("Old_name")))(signedIn(juror))
      status(result) === OK
      contentType(result) must beSome("image/jpeg")
      header("Cache-Control", result) must beSome(startWith("private"))
      ImageJdbc.findById(old.pageId).map(_.title) must beSome(s"File:${t("New_name")}.jpg")
      check.stop()

      // a page rendered before the rename still links the old name, also after a restart
      val (restarted, source, again) = controller(Nil)
      status(restarted.serve(thumb(n("Old_name")))(signedIn(juror))) === OK
      again.stop()
      source.detailCalls.get === 0
    }

    "redirect to the file's new name on Wikimedia when that can't be fetched either" in {
      implicit val tag: Tag = newTag()
      val old = file(n("Old_name"))
      val juror = store(old)
      val (proxy, _, check) = controller(Seq(renamed(old, n("Error_new_name"))))

      val result = proxy.serve(thumb(n("Old_name")))(signedIn(juror))
      status(result) === SEE_OTHER
      check.stop()
      // 333 wide is not one of Wikimedia's sizes, which it only serves
      redirectLocation(result) must beSome(
        endWith(s"/wikipedia/commons/thumb/c/cd/${n("Error_new_name")}.jpg/500px-${n("Error_new_name")}.jpg"))
    }

    "redirect to a renamed file's large view size on Wikimedia, without fetching it" in {
      implicit val tag: Tag = newTag()
      val old = file(n("Old_name")).copy(width = 2000, height = 1500)
      val juror = store(old)
      // New_ files are on this Wikimedia: the redirect is not for a failed fetch
      val (proxy, _, check) = controller(Seq(renamed(old, n("New_name")).copy(width = 4000, height = 3000)))

      // the stored 2000-wide file's large view fallback (P5: the widest size served), wider than every thumbnail of
      // the renamed 4:3 file in either scheme (its 960 is a standard one, cached)
      val result = proxy.serve(s"a/ab/${n("Old_name")}.jpg/1280px-${n("Old_name")}.jpg")(signedIn(juror))
      status(result) === SEE_OTHER
      check.stop()
      redirectLocation(result) must beSome(
        endWith(s"/wikipedia/commons/thumb/c/cd/${n("New_name")}.jpg/1280px-${n("New_name")}.jpg"))
    }

    "serve a renamed 4:3 file's 960 from the cache, now a standard width: scaled here and stored" in {
      implicit val tag: Tag = newTag()
      val old = file(n("Old_name")).copy(width = 4000, height = 3000)
      val juror = store(old)
      val (proxy, _, check) = controller(Seq(renamed(old, n("New_name")).copy(width = 4000, height = 3000)))

      val result = proxy.serve(s"a/ab/${n("Old_name")}.jpg/960px-${n("Old_name")}.jpg")(signedIn(juror))
      val served = Option(ImageIO.read(new ByteArrayInputStream(contentAsBytes(result).toArray))).map(_.getWidth)
      check.stop()
      // stored: served again after a restart, Commons not asked
      val (restarted, source, again) = controller(Nil)
      val after = status(restarted.serve(s"a/ab/${n("Old_name")}.jpg/960px-${n("Old_name")}.jpg")(signedIn(juror)))
      again.stop()
      (status(result) === OK) and (contentType(result) must beSome("image/jpeg")) and (served must beSome(960)) and
        (after === OK) and (source.detailCalls.get === 0)
    }

    "be no wider than the file now is when it was uploaded again smaller" in {
      implicit val tag: Tag = newTag()
      val old = file(n("Reuploaded_small"))
      val juror = store(old)
      val (proxy, _, check) = controller(Seq(old.copy(width = 200, height = 150, size = Some(1000))))

      // Wikimedia doesn't have its original here: redirected to it, not to a 333px thumbnail
      val result = proxy.serve(thumb(n("Reuploaded_small")))(signedIn(juror))
      status(result) === SEE_OTHER
      check.stop()
      redirectLocation(result) must beSome(
        s"https://upload.wikimedia.org/wikipedia/commons/a/ab/${n("Reuploaded_small")}.jpg")
    }

    "redirect to a thumbnail of a renamed PDF that can't be fetched, not to the file itself" in {
      implicit val tag: Tag = newTag()
      val old = file(n("Old_name"))
      val juror = store(old)
      val pdf = old.copy(title = s"File:${t("Error_new_name")}.pdf",
        url = Some(s"https://upload.wikimedia.org/wikipedia/commons/c/cd/${n("Error_new_name")}.pdf"), width = 300,
        height = 400)
      val (proxy, _, check) = controller(Seq(pdf))

      val result = proxy.serve(thumb(n("Old_name")))(signedIn(juror))
      status(result) === SEE_OTHER
      check.stop()
      redirectLocation(result) must beSome(
        endWith(s"/wikipedia/commons/thumb/c/cd/${n("Error_new_name")}.pdf/page1-500px-${n("Error_new_name")}.pdf.jpg"))
    }

    "refuse a session whose user is no longer in any contest" in {
      implicit val tag: Tag = newTag()
      val gone = file(n("Gone"))
      val juror = store(gone)
      sql"DELETE FROM user_contest WHERE user_id = ${juror.getId}".update()
      val (proxy, source, check) = controller(Nil)

      status(proxy.serve(thumb(n("Gone")))(signedIn(juror))) === UNAUTHORIZED
      check.stop()
      source.detailCalls.get === 0
    }

    "be served for the file's new size when it was uploaded again on Commons, and stored so" in {
      implicit val tag: Tag = newTag()
      val old = file(n("Reuploaded_file"))
      val juror = store(old)
      val (proxy, _, check) = controller(Seq(reuploaded(old)))

      val result = proxy.serve(thumb(n("Reuploaded_file")))(signedIn(juror))
      status(result) === OK
      contentType(result) must beSome("image/jpeg")
      check.stop()
      ImageJdbc.findById(old.pageId).map(i => (i.width, i.height)) must beSome((8000, 6000))
    }

    "be 404 when Commons deleted the file, which no longer shows in the galleries" in {
      implicit val tag: Tag = newTag()
      val gone = file(n("Gone"))
      val juror = store(gone)
      val (proxy, _, check) = controller(Nil)

      status(proxy.serve(thumb(n("Gone")))(signedIn(juror))) === NOT_FOUND
      check.stop()
      count(sql"SELECT COUNT(*) FROM images WHERE page_id = ${gone.pageId} AND deleted_at IS NOT NULL") === 1
      count(sql"SELECT COUNT(*) FROM vote WHERE page_id = ${gone.pageId}") === 0
      count(sql"SELECT COUNT(*) FROM vote_aside WHERE page_id = ${gone.pageId}") === 1
    }

    "serve it from its thumbnails on disk when Commons deleted the file: scaled from a wider one, not 404" in {
      implicit val tag: Tag = newTag()
      val gone = file(n("Gone"))
      val juror = store(gone)
      val (proxy, _, check, cache) = withCache(Nil)
      // cached at 500 only: too narrow a source for the legacy set's widest, 666, so the miss asks Wikimedia first
      FakeWikimedia.placeCached(cache, gone, 500)

      val result = proxy.serve(thumb(n("Gone")))(signedIn(juror))
      val decoded = Option(ImageIO.read(new ByteArrayInputStream(contentAsBytes(result).toArray)))
      check.stop()
      (status(result) === OK) and (decoded.map(_.getWidth) must beSome(333)) and
        (count(sql"SELECT COUNT(*) FROM images WHERE page_id = ${gone.pageId} AND deleted_at IS NOT NULL") === 1)
    }

    "redirect to Wikimedia at its next size up when Commons has the file as stored" in {
      implicit val tag: Tag = newTag()
      val same = file(n("Same"))
      val juror = store(same)
      val (proxy, _, check) = controller(Seq(same))

      val result = proxy.serve(thumb(n("Same")))(signedIn(juror))
      status(result) === SEE_OTHER
      // 333 wide is not one of Wikimedia's sizes (T414805)
      redirectLocation(result) must beSome(
        endWith(s"/wikipedia/commons/thumb/a/ab/${n("Same")}.jpg/500px-${n("Same")}.jpg"))
      check.stop()
      count(sql"SELECT COUNT(*) FROM images WHERE page_id = ${same.pageId} AND deleted_at IS NULL") === 1
      count(sql"SELECT COUNT(*) FROM vote WHERE page_id = ${same.pageId}") === 1
    }
  }

  "a thumbnail Wikimedia fails to serve for another reason" should {
    "not ask Commons" in {
      implicit val tag: Tag = newTag()
      val img = file(n("Error_file"))
      val juror = store(img)
      val (proxy, source, check) = controller(Nil)

      val result = proxy.serve(thumb(n("Error_file")))(signedIn(juror))
      status(result) === SEE_OTHER
      redirectLocation(result) must beSome(
        endWith(s"/wikipedia/commons/thumb/a/ab/${n("Error_file")}.jpg/500px-${n("Error_file")}.jpg"))
      check.stop()
      source.detailCalls.get === 0
      count(sql"SELECT COUNT(*) FROM images WHERE page_id = ${img.pageId} AND deleted_at IS NOT NULL") === 0
    }

    "redirect a former name's thumbnail to Wikimedia at its next size up when the file can't be fetched" in {
      implicit val tag: Tag = newTag()
      val old = file(n("Old_name"))
      val juror = store(old)
      // stored under its new name, which this Wikimedia fails to serve
      val (proxy, _, check) = controller(Seq(renamed(old, n("Error_new_name"))))
      status(proxy.serve(thumb(n("Old_name")))(signedIn(juror))) === SEE_OTHER
      check.stop()
      ImageJdbc.findById(old.pageId).map(_.title) must beSome(s"File:${t("Error_new_name")}.jpg")

      // a page rendered before the rename: found under the former name, not asked about again
      val (restarted, source, again) = controller(Nil)
      val result = restarted.serve(thumb(n("Old_name")))(signedIn(juror))
      status(result) === SEE_OTHER
      again.stop()
      // to the file as now stored, under its new name
      redirectLocation(result) must beSome(
        endWith(s"/wikipedia/commons/thumb/c/cd/${n("Error_new_name")}.jpg/500px-${n("Error_new_name")}.jpg"))
      source.detailCalls.get === 0
    }

    "redirect a former name's thumbnail to the file itself, not a wider size, when the next size up is that wide" in {
      implicit val tag: Tag = newTag()
      val old = file(n("Old_small")).copy(width = 300, height = 225)
      val juror = store(old)
      val current = renamed(old, n("Error_small"))
      val (proxy, _, check) = controller(Seq(current))
      val widths = LocalImageCacheService.servedWidths(old)
      status(proxy.serve(s"a/ab/${n("Old_small")}.jpg/${widths.head}px-${n("Old_small")}.jpg")(
        signedIn(juror))) === SEE_OTHER
      check.stop()

      val (restarted, _, again) = controller(Nil)
      // 280 as a page might ask: not served, so redirected to a served width first
      val locations =
        (widths :+ 280).map(px =>
          redirectLocation(restarted.serve(s"a/ab/${n("Old_small")}.jpg/${px}px-${n("Old_small")}.jpg")(signedIn(juror))))
      again.stop()
      forall(locations.flatten.filterNot(_.startsWith("/"))) { url =>
        FakeWikimedia.thumbnailWidth(url) match {
          case Some(w) => (w must be_<(300)) and (Global.wikimediaSteps must contain(w))
          case None    => url === current.url.get
        }
      }
      locations.flatten.filterNot(_.startsWith("/")) must contain(current.url.get)
    }
  }

  "a thumbnail Wikimedia serves" should {
    "not ask Commons" in {
      implicit val tag: Tag = newTag()
      val img = file(n("New_file"))
      val juror = store(img)
      val (proxy, source, check) = controller(Nil)

      status(proxy.serve(thumb(n("New_file")))(signedIn(juror))) === OK
      check.stop()
      source.detailCalls.get === 0
      count(sql"SELECT COUNT(*) FROM images WHERE page_id = ${img.pageId} AND deleted_at IS NOT NULL") === 0
    }
  }
}
