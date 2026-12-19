package views
package site

import controllers.PageStyle
import controllers.{Style, Theme}
import db.scalikejdbc.User
import play.api.data.Form
import play.api.data.Forms.{nonEmptyText, tuple}
import play.api.i18n.{Lang, Messages}
import play.api.mvc.{Cookie, Flash, RequestHeader}
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, Helpers}
import play.twirl.api.Html
import testkit.AppSpec

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import scala.jdk.CollectionConverters._

/** The colour set on every shell (layout.scala.html, docs/plans/2026-12-10-contest-themes.md):
  * `data-wlx-style="spring"` or `"autumn"`, no attribute for Wikimedia Codex. A request without a
  * page's set (a signed-out page) shows the style cookie's, Codex with none and any other value; one
  * with a set (`Style.Page`, a signed-in page's or an invitation's) shows that, whatever the cookie.
  * The cookie's own text never reaches the page, and the set is apart from the colour mode (the theme
  * cookie). Which set a signed-in page gets: [[controllers.site.assets.PageStyleSpec]], [[controllers.site.assets.StyleSpec]].
  */
class StyleViewSpec extends AppSpec {

  private implicit val messages: Messages = Helpers.stubMessagesApi().preferred(Seq(Lang("en")))
  private implicit val flash: Flash = Flash()

  private val juror = User("Juror", "juror@example.org", id = Some(1), roles = Set("jury"), contestId = Some(1))

  private def cookiesWith(style: Option[String], theme: Option[String]): Seq[Cookie] =
    style.map(Cookie(Style.CookieName, _)).toSeq ++ theme.map(Cookie(Theme.CookieName, _))

  /** Each shell's page, signed in and out, the login page among them, rendered with the style cookie
    * `style` (and the theme cookie `theme`).
    */
  private def shells(style: Option[String], theme: Option[String] = None): Seq[(String, String)] = {
    val cookies = cookiesWith(style, theme)
    implicit val request: RequestHeader = FakeRequest("GET", "/").withCookies(cookies: _*).withCSRFToken
    val form = Form(tuple("login" -> nonEmptyText, "password" -> nonEmptyText))
    Seq(
      "main" -> contentAsString(views.html.main("gallery")(Html(""))),
      "main signed in" -> contentAsString(views.html.main("gallery", juror, juror.getId)(Html(""))),
      "main gallery" -> contentAsString(views.html.main("gallery", juror, juror.getId, gallery = true)(Html(""))),
      "mainAdmin" -> contentAsString(views.html.mainAdmin("users")(Html(""))),
      "login" -> contentAsString(views.html.login(form)),
      "main_large" -> LargeViewRenders.large(LargeViewRenders.ratedRound, LargeViewRenders.middle, cookies = cookies),
      "contestFile" -> LargeViewRenders.contestFile(LargeViewRenders.middle, cookies),
      "errorPage" -> contentAsString(views.html.errorPage(None, "error.title", "error.not.found")),
      "errorPage signed in" -> contentAsString(views.html.errorPage(Some(juror), "error.title", "error.not.found"))
    )
  }

  /** The <html> start tag. */
  private def htmlTag(page: String): String = {
    val start = page.indexOf("<html")
    page.substring(start, page.indexOf('>', start) + 1)
  }

  "every shell" should {

    "render spring and autumn from the cookie" in {
      forall(Seq("spring", "autumn")) { style =>
        forall(shells(Some(style))) { case (name, page) =>
          val tag = s"$name: ${htmlTag(page)}"
          tag must contain(s""" data-wlx-style="$style"""")
          tag.split("data-wlx-style").length === 2 // once
        }
      }
    }

    "render no attribute for codex and without a cookie" in {
      forall(Seq(Some("codex"), None)) { style =>
        forall(shells(style)) { case (name, page) =>
          s"$name: ${htmlTag(page)}" must not(contain("data-wlx-style"))
        }
      }
    }

    "render codex for any other value, never echoing the cookie" in {
      val hostile = Seq(
        "\"><script>alert(1)</script>",
        "spring\" onload=\"x",
        "spring\"><img src=x onerror=alert(2)>",
        "SPRING",
        " autumn",
        "autumn ",
        "spring;autumn",
        "<b>autumn</b>",
        "auto",
        ""
      )
      forall(hostile) { value =>
        forall(shells(Some(value))) { case (name, page) =>
          val tag = s"$name [$value]: ${htmlTag(page)}"
          tag must not(contain("data-wlx-style"))
          page must not(contain("alert(1)"))
          page must not(contain("alert(2)"))
          page must not(contain("onload=\"x"))
          page must not(contain("<b>autumn</b>"))
        }
      }
    }

    "keep the colour mode apart from the set" in {
      forall(Seq("light", "dark")) { mode =>
        forall(shells(Some("autumn"), Some(mode))) { case (name, page) =>
          val tag = s"$name: ${htmlTag(page)}"
          tag must contain(s"""data-bs-theme="$mode"""")
          tag must contain("""data-wlx-style="autumn"""")
        }
      }
      // auto: no data-bs-theme (the script sets it), the set still rendered
      forall(shells(Some("spring"), Some("auto"))) { case (name, page) =>
        val tag = s"$name: ${htmlTag(page)}"
        tag must not(contain("data-bs-theme"))
        tag must contain("""data-wlx-style="spring"""")
      }
      // a set's cookie value as the theme, and a mode's as the style, are the defaults
      forall(shells(Some("dark"), Some("spring"))) { case (name, page) =>
        val tag = s"$name: ${htmlTag(page)}"
        tag must contain("""data-bs-theme="dark"""")
        tag must not(contain("data-wlx-style"))
      }
    }
  }

  "a page's set on the request" should {
    "win over the cookie on every shell" in {
      forall(Seq(Style.Spring, Style.Autumn)) { set =>
        implicit val request: RequestHeader = FakeRequest("GET", "/").withCookies(cookiesWith(Some("codex"), None): _*)
          .withCSRFToken.addAttr(Style.Page, PageStyle.fixed(set))
        val pages = Seq(
          contentAsString(views.html.main("gallery", juror, juror.getId)(Html(""))),
          contentAsString(views.html.mainAdmin("users")(Html(""))),
          contentAsString(views.html.errorPage(Some(juror), "error.title", "error.not.found")))
        forall(pages)(page => htmlTag(page) must contain(s""" data-wlx-style="${set.value}""""))
      }
      val codexPage = {
        implicit val codex: RequestHeader = FakeRequest("GET", "/").withCookies(cookiesWith(Some("autumn"), None): _*)
          .withCSRFToken.addAttr(Style.Page, PageStyle.fixed(Style.Codex))
        contentAsString(views.html.mainAdmin("users")(Html("")))
      }
      htmlTag(codexPage) must not(contain("data-wlx-style"))
    }
  }

  "layout.scala.html" should {
    "be the only template that renders <html>, so that every page gets the set" in {
      val views = Paths.get("app/views")
      val templates = Files.walk(views).iterator().asScala.filter(_.toString.endsWith(".scala.html")).toList
      templates must not(beEmpty)
      val withRoot = templates.filter(p => new String(Files.readAllBytes(p), UTF_8).contains("<html"))
      withRoot.map(p => views.relativize(p).toString.replace('\\', '/')) === List("layout.scala.html")
    }
  }

  "the parser" should {
    "take codex, spring and autumn exactly, else the default, codex" in {
      Style.Default === Style.Codex
      Style.All.map(_.value) === Seq("codex", "spring", "autumn")
      Style.parse("codex") === Style.Codex
      Style.parse("spring") === Style.Spring
      Style.parse("autumn") === Style.Autumn
      Style.parse("Spring") === Style.Codex
      Style.parse(" autumn") === Style.Codex
      Style.parse("autumn ") === Style.Codex
      Style.parse("") === Style.Codex
      Style.parse("dark") === Style.Codex
      Style.parse(Option.empty[String]) === Style.Codex
      Style.parse(Some("autumn")) === Style.Autumn
      Style.find("wlm") must beNone
      Style.find("spring") must beSome(Style.Spring: Style)
    }

    "read the request's style cookie only" in {
      Style.of(FakeRequest().withCookies(Cookie(Style.CookieName, "spring"))) === Style.Spring
      Style.of(FakeRequest().withCookies(Cookie(Theme.CookieName, "spring"))) === Style.Codex
      Style.of(FakeRequest("GET", "/?style=autumn")) === Style.Codex
      Style.of(FakeRequest()) === Style.Codex
    }
  }
}
