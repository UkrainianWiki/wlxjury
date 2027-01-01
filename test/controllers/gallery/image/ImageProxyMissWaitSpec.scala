package controllers
package gallery.image

import org.apache.pekko.actor.ActorSystem
import org.specs2.specification.AfterAll
import play.api.test.FakeRequest
import play.api.test.Helpers._
import services.{HeldWikimedia, LocalImageCacheService}
import testkit.{ScopedDbSpec, TestData, Unique}

import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext}

/** A thumbnail miss that waited too long for one of the cache's few downloads at a time ([[services.DownloadGate]])
  * is redirected to Wikimedia, as one that gave up on its 429s; Wikimedia is a local server that holds its answers
  * ([[HeldWikimedia]]).
  */
class ImageProxyMissWaitSpec extends ScopedDbSpec with AfterAll {

  private implicit val system: ActorSystem = ActorSystem("ImageProxyMissWaitSpec")
  private implicit val ec: ExecutionContext = system.dispatcher

  override def afterAll(): Unit = Await.result(system.terminate(), 10.seconds)

  private val session = FakeRequest().withSession(Secured.UserName -> Unique.email("juror", "example.org"))

  "a thumbnail miss" should {

    "be redirected to Wikimedia once it has waited too long for a download, asking nothing" in {
      val wikimedia = new HeldWikimedia()
      try {
        val cache =
          new LocalImageCacheService(wikimedia.thumbsConfig("fetches" -> 1, "miss-wait" -> "1 second"), system)
        val proxy =
          new ImageProxyController(stubControllerComponents(), cache, () => System.currentTimeMillis(), _ => true)
        val tag = Unique.tag()
        val Seq(ahead, behind) = Unique.pageIds(2).zip(Seq("Ahead", "Behind")).map { case (id, n) =>
          HeldWikimedia.file(id, s"${n}_$tag")
        }
        TestData.insertImages(Seq(ahead, behind))
        def path(name: String) = s"a/ab/${name}_$tag.jpg/330px-${name}_$tag.jpg"

        val first = proxy.serve(path("Ahead"))(session)
        val deadline = 10.seconds.fromNow
        while (wikimedia.heldPaths.isEmpty && deadline.hasTimeLeft()) Thread.sleep(5)
        val aheadUnderWay = wikimedia.heldPaths.size == 1
        val second = proxy.serve(path("Behind"))(session)
        val (secondStatus, location) = (status(second), header("Location", second))
        wikimedia.releaseOldest()
        (aheadUnderWay must beTrue) and (secondStatus === SEE_OTHER) and
          (location must beSome(contain("/wikipedia/commons/thumb/a/ab/Behind_"))) and
          (wikimedia.asked(s"Behind_$tag") must beFalse) and (status(first) === OK)
      } finally wikimedia.stop()
    }
  }
}
