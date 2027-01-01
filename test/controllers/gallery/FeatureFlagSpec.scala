package controllers
package gallery

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.i18n.MessagesApi
import play.api.mvc.Result
import play.api.test.FakeRequest
import scalikejdbc._
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.RoundPhaseFixtures.Who
import testkit.SignIn._
import testkit.{RoundPhaseFixtures, ScopedAppDbSpec, TestData, Unique}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A root account's trials ([[FeatureFlag]], the own-gallery plan's G-5 (d) and G-5b, decided 2026-12-26: "Show
  * earlier files" and the windowing behind root-only flags), each switch alike: POST `/feature-flag` switches one on or
  * off in the signed-in root account's own row, with the CSRF token, and refuses everyone else (another contest's
  * admin, the contest's admin, an organizer, a juror, an inactive membership; signed out to the sign-in page),
  * changing nothing; a GET changes nothing; the galleries' File display menu (`snippets/tileLoadingMenu`) shows root,
  * and only root, the switch with its state and its help. A flag takes effect for a root account only
  * ([[FeatureFlag.isOn]]): what the control shows, `GalleryChunkSpec` and `FilesChunkSpec`. The column:
  * `FlywayUpgradeSpec` (V130, V131).
  */
class FeatureFlagSpec extends ScopedAppDbSpec with RoundPhaseFixtures {

  /** POST `/feature-flag` with `fields` as a form does: as `user` (None: signed out) in the contest `contestId`, with
    * the session's CSRF token in the form unless `csrf` gives another (or None, no token).
    */
  private def switch(app: Application, user: Option[User], contestId: Option[Long], fields: Seq[(String, String)],
      csrf: Option[String] => Option[String] = identity): Future[Result] = {
    val sessionToken = token(app)
    val request = FakeRequest(POST, "/feature-flag")
      .withHeaders(COOKIE -> "PLAY_SESSION=signed-in")
      .withFormUrlEncodedBody(fields ++ csrf(Some(sessionToken)).map("csrfToken" -> _): _*)
    route(app,
      request.withSession(user.fold(Seq.empty[(String, String)])(sessionFor(_, contestId)) :+
        ("csrfToken" -> sessionToken): _*))
      .get
  }

  private val On = Seq("flag" -> FeatureFlag.ShowEarlier.value, "on" -> "true")

  /** `flag` switched on, as its switch posts it. */
  private def on(flag: FeatureFlag) = Seq("flag" -> flag.value, "on" -> "true")

  /** The row's value as stored, whatever the app makes of it. */
  private def stored(user: User): String =
    sql"SELECT feature_flags FROM users WHERE id = ${user.getId}".map(_.string(1)).single.apply().getOrElse("?")

  private def page(app: Application, user: User, contestId: Long, path: String): Document = {
    val result = route(app, FakeRequest(GET, path).signedInAs(user, Some(contestId))).get
    status(result) aka path must_=== OK
    Jsoup.parse(contentAsString(result))
  }

  /** The page's trial switches: each one's flag, state (aria-pressed), the value it posts, its action and the page it
    * comes back to.
    */
  private def switches(doc: Document): Seq[(String, String, String, String, Option[String])] =
    doc.select("form.feature-flag-switch").asScala.toSeq.map { form =>
      val button = form.selectFirst("button[name=on]")
      (form.select("input[name=flag]").attr("value"), button.attr("aria-pressed"), button.attr("value"),
        form.attr("action"), Option(form.selectFirst("input[name=returnTo]")).map(_.attr("value")))
    }

  "POST /feature-flag" should {

    "switch the flag on and off in root's own row, whatever account the form names, back to the page" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val juror = c.jurors.head
        val back = "/gallery/round/1/user/2/page/3"
        val first = switch(app, Some(c.root), Some(c.id),
          On ++ Seq("returnTo" -> back, "userId" -> juror.getId.toString, "id" -> juror.getId.toString))
        val firstStatus = status(first) // the answer first, then what it stored
        val onStored = stored(c.root)
        val read = User.findById(c.root.getId).map(_.featureFlags)
        val off = status(switch(app, Some(c.root), None, Seq("flag" -> FeatureFlag.ShowEarlier.value, "on" -> "false")))
        (firstStatus === SEE_OTHER) and (redirectLocation(first) === Some(back)) and (onStored === "show_earlier") and
          (read === Some(Set(FeatureFlag.ShowEarlier))) and (stored(juror) === "") and
          (off === SEE_OTHER) and (stored(c.root) === "")
      }
    }

    "switch the windowing trial on and off beside Show earlier files, each kept as the other changes" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val answers = Seq(
          switch(app, Some(c.root), Some(c.id), On),
          switch(app, Some(c.root), Some(c.id), on(FeatureFlag.Windowing))).map(status(_))
        val both = (stored(c.root), User.findById(c.root.getId).map(_.featureFlags))
        val off =
          status(switch(app, Some(c.root), Some(c.id), Seq("flag" -> FeatureFlag.ShowEarlier.value, "on" -> "false")))
        val windowingOnly = stored(c.root)
        val user = User.findById(c.root.getId).get
        (answers === Seq(SEE_OTHER, SEE_OTHER)) and
          (both === (("show_earlier,windowing",
            Some(Set[FeatureFlag](FeatureFlag.ShowEarlier, FeatureFlag.Windowing))))) and
          (off === SEE_OTHER) and (windowingOnly === "windowing") and
          (FeatureFlag.isOn(user, FeatureFlag.Windowing) must beTrue) and
          (FeatureFlag.isOn(user, FeatureFlag.ShowEarlier) must beFalse)
      }
    }

    "refuse everyone but root, changing nothing: another contest's admin, the admin, a series admin, an organizer, board, auditor, staff, a juror, an inactive membership; signed out to the sign-in page" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val v = viewers(c)
        val others = Seq(User.BOARD_ROLE, User.AUDITOR_ROLE, User.STAFF_ROLE).map(role =>
          Who(role, Some(TestData.member(Unique.email(role), role, c.id)), Some(c.id)))
        val refused = Seq(v.otherAdmin, v.admin, v.seriesAdmin, v.seriesOrganizer, v.organizer, v.juror, v.adminJuror,
          v.inactive) ++ others
        // each trial's switch, the windowing trial's as Show earlier files'
        forall(FeatureFlag.All) { flag =>
          val answers = refused.map(w => status(switch(app, w.user, w.current, on(flag))))
          val signedOut = switch(app, None, Some(c.id), on(flag))
          (answers === refused.map(_ => FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
            (redirectLocation(signedOut).exists(_.startsWith("/auth")) must beTrue) and
            forall(refused.flatMap(_.user))(u => stored(u) === "")
        }
      }
    }

    "change nothing for another flag's value or none, and go back only to a local page" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val results = Seq(
          Seq("flag" -> "Show_Earlier", "on" -> "true"),
          Seq("flag" -> "show_earlier ", "on" -> "true"),
          Seq("flag" -> "window", "on" -> "true"),
          Seq("flag" -> "Windowing", "on" -> "true"),
          Seq("flag" -> "show_earlier,window", "on" -> "true"),
          Seq("flag" -> "", "on" -> "true"),
          Seq("on" -> "true"),
          Seq.empty
        ).map(fields => (status(switch(app, Some(c.root), Some(c.id), fields)), stored(c.root)))
        val external = switch(app, Some(c.root), Some(c.id), On :+ ("returnTo" -> "https://example.org/gallery"))
        val externalBack = redirectLocation(external)
        (results === results.map(_ => (SEE_OTHER, ""))) and (externalBack === Some("/")) and
          (stored(c.root) === "show_earlier")
      }
    }

    "switch it off for anything but on=true" in {
      withCsrfApp { app =>
        val c = phaseContest()
        forall(Seq(Seq("on" -> "TRUE"), Seq("on" -> "1"), Seq("on" -> "yes"), Seq.empty)) { on =>
          status(switch(app, Some(c.root), Some(c.id), On)) must_=== SEE_OTHER
          (status(switch(app, Some(c.root), Some(c.id), ("flag" -> FeatureFlag.ShowEarlier.value) +: on)) ===
            SEE_OTHER) and (stored(c.root) === "")
        }
      }
    }

    "refuse a request without the CSRF token, or with a forged one, changing nothing" in {
      withCsrfApp { app =>
        val c = phaseContest()
        val answers = FeatureFlag.All.flatMap(flag =>
          Seq(status(switch(app, Some(c.root), Some(c.id), on(flag), csrf = _ => None)),
            status(switch(app, Some(c.root), Some(c.id), on(flag), csrf = _ => Some("forged")))))
        (answers === FeatureFlag.All.flatMap(_ => Seq(FORBIDDEN, FORBIDDEN))) and (stored(c.root) === "")
      }
    }

    "be no GET: a link can't change it" in {
      testDbApp { app =>
        val c = phaseContest()
        val results = FeatureFlag.All.map(flag =>
          status(
            route(app, FakeRequest(GET, s"/feature-flag?flag=${flag.value}&on=true").signedInAs(c.root, Some(c.id))).get
          ))
        (results === FeatureFlag.All.map(_ => NOT_FOUND)) and (stored(c.root) === "")
      }
    }
  }

  "User.setFeatureFlag" should {

    "write a root account's own row only: none for an account that is not root, or a retired root" in {
      testDbApp { _ =>
        val c = phaseContest()
        val juror = c.jurors.head
        val retiredEmail = Unique.email("retired-root")
        val retired = TestData.createAccountIn(
          User(retiredEmail, retiredEmail, None, Set(User.ROOT_ROLE), Some("hash"), isRoot = true))
        sql"UPDATE users SET deleted_at = NOW(3) WHERE id = ${retired.getId}".update.apply()
        val written = Seq(c.root, juror, c.admin, retired).map(u =>
          User.setFeatureFlag(u.getId, FeatureFlag.ShowEarlier, on = true))
        (written === Seq(true, false, false, false)) and (stored(c.root) === "show_earlier") and
          forall(Seq(juror, c.admin, retired))(u => stored(u) === "")
      }
    }
  }

  "FeatureFlag.isOn" should {

    "take a flag for a root account only, and exactly its stored values" in {
      val root = User("R", "r@example.com", isRoot = true)
      val flagged = Set[FeatureFlag](FeatureFlag.ShowEarlier)
      (FeatureFlag.isOn(root.copy(featureFlags = flagged), FeatureFlag.ShowEarlier) must beTrue) and
        (FeatureFlag.isOn(root, FeatureFlag.ShowEarlier) must beFalse) and
        (FeatureFlag.isOn(root.copy(isRoot = false, featureFlags = flagged), FeatureFlag.ShowEarlier) must beFalse) and
        (FeatureFlag.isOn(null, FeatureFlag.ShowEarlier) must beFalse) and
        (FeatureFlag.parse(Some("show_earlier")) === flagged) and (FeatureFlag.parse(Some("")) must beEmpty) and
        (FeatureFlag.parse(None) must beEmpty) and (FeatureFlag.parse(Some("Show_Earlier")) must beEmpty) and
        (FeatureFlag.parse(Some("window,show_earlier")) === flagged) and
        (FeatureFlag.stored(flagged) === "show_earlier") and (FeatureFlag.stored(Set.empty) === "") and
        // the windowing trial likewise, each flag on its own
        (FeatureFlag.isOn(root.copy(featureFlags = Set(FeatureFlag.Windowing)), FeatureFlag.Windowing) must beTrue) and
        (FeatureFlag.isOn(root.copy(featureFlags = flagged), FeatureFlag.Windowing) must beFalse) and
        (FeatureFlag.isOn(root.copy(isRoot = false, featureFlags = Set(FeatureFlag.Windowing)), FeatureFlag.Windowing)
          must beFalse) and
        (FeatureFlag.parse(Some("show_earlier,windowing")) === Set[FeatureFlag](FeatureFlag.ShowEarlier,
          FeatureFlag.Windowing)) and
        (FeatureFlag.stored(Set(FeatureFlag.Windowing, FeatureFlag.ShowEarlier)) === "show_earlier,windowing")
    }
  }

  "a tile gallery's File display menu" should {

    "show root, and only root, the trial's switch with its state, posting back here" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val juror = c.jurors.head
        val path = s"/byrate/round/${round.getId}/user/${juror.getId}/page/1"
        val rootPage = page(app, c.root, c.id, path)
        val off = switches(rootPage)
        // one group of all the trials, named by its header
        val groups = rootPage.select("#tile-loading-menu [role=group][aria-labelledby=feature-flags-label]").size
        User.setFeatureFlag(c.root.getId, FeatureFlag.ShowEarlier, on = true)
        val on = switches(page(app, c.root, c.id, path))
        // a juror's row with the flag set by hand: no switch, as for every account that is not root
        sql"UPDATE users SET feature_flags = 'show_earlier' WHERE id = ${juror.getId}".update.apply()
        val others = Seq(c.admin, c.organizer, juror).map(u => switches(page(app, u, c.id, path)))
        // each switch described by its help (its message, as the page's language renders it)
        val helps = rootPage.select("form.feature-flag-switch button[name=on]").asScala.toSeq.map { b =>
          Option(b.attr("aria-describedby")).filter(_.nonEmpty).flatMap(id => Option(rootPage.getElementById(id)))
            .map(_.text).getOrElse("")
        }
        val messages = app.injector.instanceOf[MessagesApi].preferred(FakeRequest())
        (groups === 1) and
          (off === Seq(("show_earlier", "false", "true", "/feature-flag", Some(path)),
            ("windowing", "false", "true", "/feature-flag", Some(path)))) and
          (on === Seq(("show_earlier", "true", "false", "/feature-flag", Some(path)),
            ("windowing", "false", "true", "/feature-flag", Some(path)))) and
          (others === Seq(Nil, Nil, Nil)) and
          (helps === FeatureFlag.All.map(flag => messages("feature.help." + flag.value)))
      }
    }
  }
}
