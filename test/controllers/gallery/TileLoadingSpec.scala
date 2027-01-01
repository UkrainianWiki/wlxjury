package controllers
package gallery

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.FakeRequest
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.SignIn._
import testkit.{RoundPhaseFixtures, ScopedAppDbSpec}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** How the account's tile galleries load their files ([[TileLoading]], the own-gallery plan §3.6, Q20): POST
  * `/tile-loading` stores the signed-in account's own choice, `pages` or `continuous`, with the CSRF token, also from a
  * session in no contest, and nothing else (another value, signed out, no or a forged token, another account named in
  * the form); every tile gallery's Loading files menu (`snippets/tileLoadingMenu`, before the pager) shows the stored
  * choice, Pages until one is made, and posts to it; the file list, the comments report and a list with no files have
  * none. The column and its check: `FlywayUpgradeSpec` (V129).
  */
class TileLoadingSpec extends ScopedAppDbSpec with RoundPhaseFixtures {

  /** POST `/tile-loading` with `fields` as a form does: as `user` (None: signed out), in the session's contest
    * `contestId` (None: a session in no contest), with the session's CSRF token in the form unless `csrf` gives
    * another (or None, no token).
    */
  private def choose(app: Application, user: Option[User], contestId: Option[Long], fields: Seq[(String, String)],
      csrf: Option[String] => Option[String] = identity): Future[Result] = {
    val sessionToken = token(app)
    val request = FakeRequest(POST, "/tile-loading")
      .withHeaders(COOKIE -> "PLAY_SESSION=signed-in")
      .withFormUrlEncodedBody(fields ++ csrf(Some(sessionToken)).map("csrfToken" -> _): _*)
    // signed out, the session holds the CSRF token alone, as a signed-out browser's does
    route(app,
      request.withSession(user.fold(Seq.empty[(String, String)])(sessionFor(_, contestId)) :+
        ("csrfToken" -> sessionToken): _*))
      .get
  }

  private def stored(user: User): Option[String] = User.findById(user.getId).flatMap(_.tileLoading)

  private def page(app: Application, user: User, contestId: Long, path: String): Document = {
    val result = route(app, FakeRequest(GET, path).signedInAs(user, Some(contestId))).get
    status(result) aka path must_=== OK
    Jsoup.parse(contentAsString(result))
  }

  /** The page's tile loading menu: the choice marked current (aria-current), the form's action, its choices' values
    * and the page it comes back to; None without the menu.
    */
  private def menu(doc: Document): Option[(Seq[String], String, Seq[String], Option[String])] =
    Option(doc.getElementById("tile-loading-switch")).map { form =>
      val buttons = form.select("button[name=loading]").asScala.toSeq
      (buttons.filter(_.attr("aria-current") == "true").map(_.attr("value")), form.attr("action"),
        buttons.map(_.attr("value")), Option(form.selectFirst("input[name=returnTo]")).map(_.attr("value")))
    }

  "POST /tile-loading" should {

    "store the signed-in account's own choice, and change it back, whatever account the form names" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val (juror, other) = (c.jurors.head, c.jurors(1))
        val back = "/gallery/round/1/user/2/page/3"
        val first = choose(app, Some(juror), Some(c.id),
          Seq("loading" -> "continuous", "returnTo" -> back, "userId" -> other.getId.toString,
            "id" -> other.getId.toString))
        val firstStatus = status(first) // the answer first, then what it stored
        val firstStored = stored(juror)
        val second = status(choose(app, Some(juror), Some(c.id), Seq("loading" -> "pages")))
        (firstStatus === SEE_OTHER) and (redirectLocation(first) === Some(back)) and
          (firstStored === Some("continuous")) and (stored(other) must beNone) and
          (second === SEE_OTHER) and (stored(juror) === Some("pages"))
      }
    }

    "store any signed-in account's: an organizer's, an admin's, root's" in {
      withCsrfApp { app =>
        val c = phaseContest()
        forall(Seq(c.organizer, c.admin, c.root)) { user =>
          (status(choose(app, Some(user), Some(c.id), Seq("loading" -> "continuous"))) === SEE_OTHER) and
            (stored(user) === Some("continuous"))
        }
      }
    }

    "store it from a session that names no contest: root's, a juror's" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val results = Seq(c.root, juror).map { user =>
          val answer = status(choose(app, Some(user), None, Seq("loading" -> "continuous")))
          (answer, stored(user))
        }
        (results === Seq((SEE_OTHER, Some("continuous")), (SEE_OTHER, Some("continuous")))) and
          (stored(c.jurors(1)) must beNone)
      }
    }

    "change nothing for another value or none, and go back only to a local page" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        // each answered, and the account's value read after each: still none
        val results = Seq(
          Seq("loading" -> "Continuous"),
          Seq("loading" -> "continuous "),
          Seq("loading" -> "window"),
          Seq("loading" -> ""),
          Seq("loading" -> "pages'; --"),
          Seq.empty
        ).map { fields =>
          val answer = status(choose(app, Some(juror), Some(c.id), fields))
          (answer, stored(juror))
        }
        val external = choose(app, Some(juror), Some(c.id),
          Seq("loading" -> "continuous", "returnTo" -> "https://example.org/gallery"))
        val externalBack = redirectLocation(external)
        (results === results.map(_ => (SEE_OTHER, None))) and (externalBack === Some("/")) and
          (stored(juror) === Some("continuous")) and (stored(c.jurors(1)) must beNone)
      }
    }

    "refuse a request without the CSRF token, or with a forged one, changing nothing" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val fields = Seq("loading" -> "continuous")
        val missing = status(choose(app, Some(juror), Some(c.id), fields, csrf = _ => None))
        val forged = status(choose(app, Some(juror), Some(c.id), fields, csrf = _ => Some("forged")))
        (missing === FORBIDDEN) and (forged === FORBIDDEN) and (stored(juror) must beNone)
      }
    }

    "refuse a signed-out request, changing nothing" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val result = choose(app, None, Some(c.id), Seq("loading" -> "continuous"))
        // the page builder's answer to a signed-out form: to the sign-in page
        (status(result) === SEE_OTHER) and (redirectLocation(result).exists(_.startsWith("/auth")) must beTrue) and
          forall(c.jurors :+ c.admin)(u => stored(u) must beNone)
      }
    }

    "be no GET: a link can't change it" in {
      testDbApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val result = status(
          route(app, FakeRequest(GET, "/tile-loading?loading=continuous").signedInAs(juror, Some(c.id))).get
        )
        (result === NOT_FOUND) and (stored(juror) must beNone)
      }
    }
  }

  "a tile gallery's Loading files menu [J-41]" should {

    "show Pages until the account chooses, then its choice, on the gallery and by-rate lists, posting back here" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        val paths = Seq(s"/gallery/round/${round.getId}/user/${juror.getId}/page/1",
          s"/byrate/round/${round.getId}/user/${juror.getId}/page/1")
        val before = paths.map(p => menu(page(app, juror, c.id, p)))
        User.updateTileLoading(juror.getId, TileLoading.Continuous)
        val after = paths.map(p => menu(page(app, juror, c.id, p)).map(_._1))
        (before === paths.map(p => Some((Seq("pages"), "/tile-loading", Seq("pages", "continuous"), Some(p))))) and
          (after === paths.map(_ => Some(Seq("continuous"))))
      }
    }

    "show it to the organisers on a juror's and all the jurors' galleries, the contest's files and Matching files" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        User.updateTileLoading(c.admin.getId, TileLoading.Continuous)
        val paths = Seq(s"/gallery/round/${round.getId}/user/0/page/1",
          s"/byrate/round/${round.getId}/user/${c.jurors.head.getId}/page/1", s"/contest/${c.id}/files",
          s"/admin/rounds/${round.getId}/files")
        paths.map(p => menu(page(app, c.admin, c.id, p)).map(_._1)) === paths.map(_ => Some(Seq("continuous")))
      }
    }

    "be on no page without tiles: the file list, the comments report, Matching files' Disqualified tab, a list with no files" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        val paths = Seq(s"/filelist/round/${round.getId}/user/${juror.getId}/page/1",
          s"/comments/round/${round.getId}/user/${juror.getId}/page/1")
        // none of the contest's files is deleted on Commons, nor has a comment: those lists are empty, nothing to load
        val empty = Seq(s"/admin/rounds/${round.getId}/files?tab=dq", s"/contest/${c.id}/files?deleted=true",
          s"/admin/rounds/${round.getId}/files?tab=deleted")
        val uncommented = Seq(s"/gallery/round/${round.getId}/user/${juror.getId}/page/1?comments=1",
          s"/byrate/round/${round.getId}/user/${juror.getId}/page/1?comments=1")
        (paths.map(p => menu(page(app, juror, c.id, p))) === paths.map(_ => None)) and
          (empty.map(p => menu(page(app, c.admin, c.id, p))) === empty.map(_ => None)) and
          (uncommented.map(p => menu(page(app, juror, c.id, p))) === uncommented.map(_ => None))
      }
    }
  }

  "TileLoading.of" should {

    "take the stored value exactly, and Pages for none or any other" in {
      val user = User("A", "a@example.com")
      forall(Seq(
        None -> TileLoading.Pages,
        Some("pages") -> TileLoading.Pages,
        Some("continuous") -> TileLoading.Continuous,
        Some("Continuous") -> TileLoading.Pages,
        Some("window") -> TileLoading.Pages,
        Some("") -> TileLoading.Pages
      )) { case (value, loading) => TileLoading.of(user.copy(tileLoading = value)) === loading } and
        (TileLoading.of(null) === TileLoading.Pages)
    }
  }
}
