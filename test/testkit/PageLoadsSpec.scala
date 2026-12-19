package testkit

import controllers.Secured
import play.api.mvc.AnyContentAsEmpty
import play.api.mvc.Cookie
import play.api.test.FakeRequest

/** [[PageLoads]]: the same GET loaded once, another session loaded again, and a request its key can't tell apart
  * refused (a POST, a flash, cookies, Wikimedia faked) before it is routed.
  */
class PageLoadsSpec extends AppDbSpec {

  private val Login = "/auth"

  "PageLoads" should {

    "give the same GET its first answer, and load a GET with another session" in {
      testDbApp { app =>
        val pages = new PageLoads
        val first = await(pages(app, FakeRequest(GET, Login)))
        (await(pages(app, FakeRequest(GET, Login))) must beTheSameAs(first)) and
          (await(pages(app, FakeRequest(GET, Login).withSession(Secured.UserName -> "someone"))) must not(
            beTheSameAs(first)))
      }
    }

    "refuse a POST, a flash, cookies and a load while Wikimedia is faked" in {
      testDbApp { app =>
        val pages = new PageLoads
        def refused(request: FakeRequest[AnyContentAsEmpty.type]) =
          pages(app, request) must throwA[IllegalArgumentException]
        val faked =
          try {
            SharedWikimedia.set(SharedWikimedia.Fakes.offline)
            refused(FakeRequest(GET, Login))
          } finally SharedWikimedia.reset()
        refused(FakeRequest(POST, Login)) and refused(FakeRequest(GET, Login).withFlash("success" -> "done")) and
          refused(FakeRequest(GET, Login).withCookies(Cookie("style", "dark"))) and faked
      }
    }
  }
}
