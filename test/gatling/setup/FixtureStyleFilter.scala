package gatling.setup

import controllers.{PageStyle, Style}
import org.apache.pekko.stream.Materializer
import play.api.mvc.{EssentialAction, EssentialFilter}

import javax.inject.{Inject, Singleton}

/** The browser fixture's colour set for a test ([[GatlingTestFixture]]'s filters): a request with
  * the [[FixtureStyleFilter.CookieName]] cookie, one of `Style`'s three values, shows that set on
  * any page, signed in or not, whatever the user's choice and the contest's default
  * (`PageStyle.Page`, which `SecuredController`'s builders keep). The colour checks (theme.spec.js, pages.spec.js)
  * then run every set on the fixture's pages in parallel, where the accounts are shared and the
  * fixture contest's own default is Autumn (WLM). The app's own cookie, `style`, keeps its meaning:
  * a signed-in page still writes it with the set it showed. Never in the app: a test's filter only,
  * and only in the browser fixture's server ([[UiShotsServer]] sets [[FixtureStyleFilter.Property]]
  * before the fixture builds its app): the load tests' server keeps the release's filters.
  */
@Singleton
class FixtureStyleFilter @Inject() ()(implicit val mat: Materializer) extends EssentialFilter {
  override def apply(next: EssentialAction): EssentialAction = EssentialAction { request =>
    request.cookies.get(FixtureStyleFilter.CookieName).flatMap(c => Style.find(c.value))
      .fold(next(request))(style => next(request.addAttr(PageStyle.Page, PageStyle.fixed(style))))
  }
}

object FixtureStyleFilter {
  val CookieName = "wlx-fixture-style"

  /** The system property that adds the filter to the fixture's app ("on"): set by [[UiShotsServer]] only. */
  val Property = "ui.fixtureStyle"
}
