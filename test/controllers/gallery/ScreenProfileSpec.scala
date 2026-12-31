package controllers
package gallery

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.FakeRequest
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.SignIn._
import testkit.{RoundPhaseFixtures, ScopedAppDbSpec}
import ua.org.wikimedia.wlx.jury.ScreenProfile

import scala.concurrent.Future

/** The account's coarse screen profile ([[ScreenProfile]], the own-gallery plan §3.5): a juror's own gallery and
  * by-rate list carry the stored one for `screen-profile.js` (no other viewer's page does), and POST
  * `/screen-profile` stores the signed-in account's own, its two values only: with the CSRF token, signed in, one of
  * the classes and buckets, else nothing stored. The table and its checks: `ScreenProfileJdbcSpec`; the script:
  * `screen-profile.test.js` and the browser test `screen-profile.spec.js`.
  */
class ScreenProfileSpec extends ScopedAppDbSpec with RoundPhaseFixtures {

  /** POST `/screen-profile` with `fields`, by script: as `user` (None: signed out), with the session's CSRF token in
    * the `Csrf-Token` header unless `header` gives another (or None, no header).
    */
  private def report(app: Application, user: Option[User], contestId: Long, fields: Seq[(String, String)],
      header: Option[String] => Option[String] = identity): Future[Result] = {
    val sessionToken = token(app)
    val request = FakeRequest(POST, "/screen-profile")
      .withHeaders(Seq(COOKIE -> "PLAY_SESSION=signed-in", "X-Requested-With" -> "XMLHttpRequest") ++
        header(Some(sessionToken)).map("Csrf-Token" -> _): _*)
      .withFormUrlEncodedBody(fields: _*)
    // signed out, the session holds the CSRF token alone, as a signed-out browser's does
    route(app,
      request.withSession(user.fold(Seq.empty[(String, String)])(sessionFor(_, Some(contestId))) :+
        ("csrfToken" -> sessionToken): _*))
      .get
  }

  private def stored(user: User): Option[ScreenProfile] = ScreenProfileJdbc.find(user.getId)

  /** The holder `#screen-profile` of `path`'s page as `user`: its stored density and width; None without one. */
  private def holder(app: Application, user: User, contestId: Long, path: String): Option[(String, String)] = {
    val result = route(app, FakeRequest(GET, path).signedInAs(user, Some(contestId))).get
    status(result) must_=== OK
    Option(Jsoup.parse(contentAsString(result)).getElementById("screen-profile")).map { h =>
      (h.attr("data-screen-density"), h.attr("data-screen-width"))
    }
  }

  "POST /screen-profile" should {

    "store the signed-in account's own profile, and replace it, whatever account the form names" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val (juror, other) = (c.jurors.head, c.jurors(1))
        val first = status(report(app, Some(juror), c.id,
          Seq("density" -> "2", "width" -> "laptop", "userId" -> other.getId.toString)))
        val firstStored = stored(juror)
        val second = status(report(app, Some(juror), c.id, Seq("density" -> "3", "width" -> "phone")))
        (first === NO_CONTENT) and (firstStored === Some(ScreenProfile(2, "laptop"))) and
          (second === NO_CONTENT) and (stored(juror) === Some(ScreenProfile(3, "phone"))) and
          (stored(other) must beNone)
      }
    }

    "store any signed-in account's: an organizer's, an admin's, root's" in {
      withCsrfApp { app =>
        val c = phaseContest()
        forall(Seq(c.organizer, c.admin, c.root)) { user =>
          (status(report(app, Some(user), c.id, Seq("density" -> "1", "width" -> "large"))) === NO_CONTENT) and
            (stored(user) === Some(ScreenProfile(1, "large")))
        }
      }
    }

    "store nothing for a value outside the classes and buckets: a JSON 400" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        forall(Seq(
          Seq("density" -> "4", "width" -> "laptop"),
          Seq("density" -> "0", "width" -> "laptop"),
          Seq("density" -> "02", "width" -> "laptop"),
          Seq("density" -> "1.5", "width" -> "laptop"),
          Seq("density" -> "2", "width" -> "Laptop"),
          Seq("density" -> "2", "width" -> "1440"),
          Seq("density" -> "2", "width" -> ""),
          Seq("density" -> "2"),
          Seq("width" -> "laptop"),
          Seq.empty
        )) { fields =>
          val result = report(app, Some(juror), c.id, fields)
          (status(result) === BAD_REQUEST) and (contentType(result) === Some("application/json")) and
            ((contentAsJson(result) \ "error").as[String] === "invalid_screen_profile") and (stored(juror) must beNone)
        }
      }
    }

    "refuse a request without the CSRF token, or with a forged one, storing nothing" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val fields = Seq("density" -> "2", "width" -> "laptop")
        val missing = report(app, Some(juror), c.id, fields, header = _ => None)
        val forged = report(app, Some(juror), c.id, fields, header = _ => Some("forged"))
        (status(missing) === FORBIDDEN) and (status(forged) === FORBIDDEN) and (stored(juror) must beNone)
      }
    }

    "refuse a signed-out request with a JSON 401, storing nothing" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val result = report(app, None, c.id, Seq("density" -> "2", "width" -> "laptop"))
        (status(result) === UNAUTHORIZED) and ((contentAsJson(result) \ "error").as[String] === "unauthenticated") and
          forall(c.jurors)(j => stored(j) must beNone)
      }
    }
  }

  "a juror's own gallery" should {

    "carry no stored profile before one is reported, then the stored one, on the gallery and by rate" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        val paths = Seq(s"/gallery/round/${round.getId}/user/${juror.getId}/page/1",
          s"/byrate/round/${round.getId}/user/${juror.getId}/page/1")
        val before = paths.map(holder(app, juror, c.id, _))
        ScreenProfileJdbc.save(juror.getId, ScreenProfile(2, "laptop"))
        (before === paths.map(_ => Some("" -> ""))) and
          (paths.map(holder(app, juror, c.id, _)) === paths.map(_ => Some("2" -> "laptop")))
      }
    }

    "carry none on the own list of a viewer who doesn't vote in the round: an admin's, an organizer's" in {
      testDbApp { app =>
        val c = phaseContest(organizer = true)
        val round = roundIn(c, Phase.Open)
        Seq(c.admin, c.organizer).foreach(u => ScreenProfileJdbc.save(u.getId, ScreenProfile(2, "laptop")))
        def own(u: User) = Seq(s"/gallery/round/${round.getId}/user/${u.getId}/page/1",
          s"/byrate/round/${round.getId}/user/${u.getId}/page/1").map(holder(app, u, c.id, _))
        (own(c.admin) === Seq(None, None)) and (own(c.organizer) === Seq(None, None))
      }
    }

    "carry none on another viewer's page: the jurors' lists as the round's admin views them" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        ScreenProfileJdbc.save(c.admin.getId, ScreenProfile(2, "laptop"))
        (holder(app, c.admin, c.id, s"/gallery/round/${round.getId}/user/0/page/1") must beNone) and
          (holder(app, c.admin, c.id, s"/byrate/round/${round.getId}/user/${juror.getId}/page/1") must beNone)
      }
    }
  }
}
