package controllers
package round.header

import controllers.round.header.RoundFrameFixture.{
  AdminTabs,
  Files,
  en,
  listVersion,
  page,
  params,
  previewJob,
  three,
  url
}
import org.jsoup.nodes.Element
import testkit.AppDbSpec

import java.nio.charset.StandardCharsets
import scala.jdk.CollectionConverters._

/** The round's four tabs as one page (docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, part A, tasks A1 and
  * A2): File rules, Matching files, Jurors and voting and Statistics render one frame (`#round-frame`,
  * `views.html.round.frame`) above the tab's content: the bar of rounds, the round's header and menu, the tab's help
  * line. On each tab the bar lists the contest's rounds, each a link to the same tab of that round with the Rounds
  * page's filter, and its Status, Type, Track and Order menus are in the top bar; the statistics' help is the help line,
  * no longer in the top bar. The acceptance test in HTML terms: for an admin the four tabs of one round render the same
  * frame markup, the same `body` classes and the same top bar, but what the plan's task A3 moves. The examples that
  * only read, the acceptance test among them, are [[RoundFrameReadSpec]]'s; here those that write (a preview, a list
  * version, a contest of monuments, the rounds' tracks) and the stylesheets' rules.
  */
class RoundFrameSpec extends AppDbSpec {

  "the round's tabs" should {

    "put each tab's content in the frame, the forms in their column with the round form's sections after its form, the gallery's grey only behind a round's tiles, the contest's files page as it was; a preview in the frame without the bar [task A2]" in {
      testDbApp { app =>
        val t = three()
        val id = t.open.getId
        val pages = AdminTabs.map(tab => tab.id -> page(app, t.c.admin, url(tab, t.open))).toMap
        val form = pages("rules")
        // the round form's column: the form, then the image cache and the conflicts' link after it, all in the forms'
        // column (the centred row and column closed inside the form's body before, so the sections after the form
        // were wider than it, left of it)
        val column = Option(form.selectFirst("#round-frame > .wlx-round-content.wlx-round-content-form"))
        def at(c: Element, selector: String) =
          c.children.asScala.indexWhere(e => e.is(selector) || e.select(selector).size > 0)
        val formShape = Seq(
          Option.when(column.isEmpty)("no forms' column"),
          Option.when(!column.exists(_.select("#round-form").size == 1))("the form outside the column"),
          Option.when(!column.exists(_.select("#round-cache-status").size == 1))("the image cache outside the column"),
          Option.when(!column.exists(_.select(s"a[href^='/admin/rounds/$id/files?tab=dq']").size == 1))(
            "the conflicts' link outside the column"),
          Option.when(form.select(".row.justify-content-center, .col-md-8 #round-form").size != 0)("the centred column"),
          Option.when(
            !column.exists(c => at(c, "#round-form") >= 0 && at(c, "#round-form") < at(c, "#round-cache-status"))
          )(
            "the image cache not after the form")
        ).flatten
        val tabShape = AdminTabs.flatMap { tab =>
          val d = pages(tab.id)
          Seq(
            Option.when(
              d.select("#round-frame").size != 1 || d.select("h1").size != 1 || d.select("#round-frame h1").size != 1
            )(
              s"${tab.id}: the frame and its one h1"),
            Option.when(d.select("#round-frame > .wlx-round-content").size != 1)(s"${tab.id}: the content"),
            Option.when(d.select(".container-xxl, .col-md-10").size != 0)(s"${tab.id}: a narrower container or column"),
            Option.when(d.body.hasClass("gallery"))(s"${tab.id}: the grey page")
          ).flatten
        }
        // Jurors and voting: the jurors' table at the frame's width, its sections with fields in the forms' column; the
        // texts' draft kept by the frame's forms (the header's buttons among them)
        val jurors = pages("jurors")
        val jurorsShape = Seq(
          Option.when(jurors.select("#round-frame > .wlx-round-content > #round-jurors").size != 1)(
            "its content outside the frame"),
          Option.when(jurors.select(".wlx-round-content-form #round-jurors-jurors").size != 0)(
            "the jurors' table in the forms' column"),
          Option.when(jurors.select(".wlx-round-content-form #round-texts-save").size != 1)(
            "the texts' form outside the forms' column"),
          Option.when(jurors.select("#round-texts-save[data-round-draft-keep=round-frame]").size != 1)(
            "the texts' draft not kept by the frame's forms")
        ).flatten
        // Matching files: the grey panel around the tiles on its In the round and Deleted tabs only
        def files(tab: String) = page(app, t.c.admin, s"/admin/rounds/$id/files?tab=$tab")
        val panels =
          Seq("in", "deleted", "dq").map(tab => tab -> files(tab).select(".wlx-image-panel #gallery").size).toMap
        val contestFiles = page(app, t.c.admin, s"/contest/${t.c.id}/files")
        // a preview: the frame without the bar and the help line, its own name its h2
        val preview = page(app, t.c.admin, s"/admin/rounds/$id/source/preview/${previewJob(t.c, t.open)}")
        (formShape must beEmpty) and (tabShape must beEmpty) and (jurorsShape must beEmpty) and
          (panels === Map("in" -> 1, "deleted" -> 1, "dq" -> 0)) and
          (contestFiles.body.hasClass("gallery") must beTrue) and (contestFiles.select(
            "#round-frame, .wlx-image-panel").size === 0) and
          (preview.select("#round-frame > #round-header").size === 1) and
          (preview.select("#round-stat-rounds, #round-tab-help").size === 0) and
          (preview.select("#round-frame > .wlx-round-content #round-source-preview-title").size === 1)
      }
    }

    "mark the current tab by its underline and aria-current, not by a bolder weight, which would change its width [task A2]" in {
      val css = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("public/stylesheets/main.css")),
        StandardCharsets.UTF_8)
      val rule = "\\.wlx-setup-current\\s*\\{([^}]*)\\}".r.findAllMatchIn(css).map(_.group(1)).toSeq
      (rule must not(beEmpty)) and (rule.exists(_.contains("font-weight")) must beFalse)
    }

    "put Matching files' place menu and pager in a tools row under its tabs, sticky with the top bar on all four tabs; none on a tab without tools; the contest's files page as it was [task A3]" in {
      testDbApp { app =>
        val t = three()
        val id = t.open.getId
        // a contest of monuments: its files by region, Matching files' place menu (the region menu)
        scalikejdbc.DB.autoCommit { implicit s =>
          scalikejdbc.SQL("UPDATE contest_jury SET monument_id_template = 'UkrainianMonument' WHERE id = ?").bind(
            t.c.id).update.apply()
        }
        def files(tab: String) = page(app, t.c.admin, s"/admin/rounds/$id/files?tab=$tab")
        val in = files("in")
        val tools = Option(in.selectFirst("#round-frame > #round-tab-help + nav#round-tools.navbar.wlx-round-tools"))
        val withoutTools =
          Seq(files("dq")) ++ AdminTabs.filter(_ != Files).map(tab => page(app, t.c.admin, url(tab, t.open)))
        val contestFiles = page(app, t.c.admin, s"/contest/${t.c.id}/files")
        val seen = Seq(
          Option.when(tools.isEmpty)("no tools row under the help line"),
          Option.when(!tools.exists(_.attr("aria-label") == en(app)("round.tools.label")))("the row's name"),
          Option.when(!tools.exists(_.select("#regionmenu, #countrymenu").size == 1))("the place menu not in the row"),
          Option.when(files("deleted").select("#round-tools #regionmenu, #round-tools #countrymenu").size != 1)(
            "the Deleted tab's place menu"),
          Option.when(in.select(
            "body > nav.navbar #regionmenu, body > nav.navbar #countrymenu, body > nav.navbar .wlx-nav-pager").size != 0)(
            "a tool in the top bar"),
          Option.when(withoutTools.exists(_.select("#round-tools").size != 0))("a tools row on a tab without tools"),
          // the List lines tab: its pager, where it has pages, in its tools row too, never in the top bar
          Option.when(files(s"lines&version=${listVersion(t.c, t.open)}").select(
            "body > nav.navbar .wlx-nav-pager, body > nav.navbar #pagenav").size != 0)(
            "the lines tab's pager in the top bar"),
          Option.when((in +: withoutTools).exists(d => !d.body.hasClass("wlx-topbar-sticky")))(
            "a tab without the sticky bar"),
          Option.when(contestFiles.select("#round-tools").size != 0 ||
            contestFiles.select("body > nav.navbar #regionmenu, body > nav.navbar #countrymenu").size != 1)(
            "the contest's files page changed")
        ).flatten
        seen must beEmpty
      }
    }

    "keep the Rounds page's whole filter, its type and track too, on the bar's links of each tab [F7]" in {
      testDbApp { app =>
        val t = three()
        // two tracks: the open and the stopped round on Quality, the one held in review on Main
        scalikejdbc.DB.autoCommit { implicit s =>
          scalikejdbc.SQL("UPDATE round SET track = 'Quality' WHERE id IN (?, ?)").bind(t.open.getId,
            t.stopped.getId).update.apply()
          scalikejdbc.SQL("UPDATE round SET track = 'Main' WHERE id = ?").bind(t.ready.getId).update.apply()
        }
        val seen = for (tab <- AdminTabs) yield {
          val u = url(tab, t.open)
          val d =
            page(app, t.c.admin, s"$u${if (u.contains('?')) "&" else "?"}type=binary&track=label%3AQuality&order=newest")
          val bar = d.select("#round-frame > #round-stat-rounds a.page-link").asScala.toSeq.map(_.attr("href"))
          val menu = d.select("body > nav.navbar #rounds-order-menu a.dropdown-item").asScala.toSeq.map(_.attr("href"))
          def carries(h: String) =
            params(h).get("type").contains("binary") && params(h).get("track").contains("label:Quality")
          Seq(
            Option.when(bar.isEmpty || !bar.forall(carries))(s"${tab.id}: the bar's links $bar"),
            Option.when(menu.isEmpty || !menu.forall(carries))(s"${tab.id}: the Order menu's links $menu")
          ).flatten
        }
        seen.flatten must beEmpty
      }
    }

    "mark the current step in forced colours too, where its number's filled background is dropped: underlined, as the other tabs [F5]" in {
      val css = new String(java.nio.file.Files.readAllBytes(java.nio.file.Paths.get("public/stylesheets/main.css")),
        StandardCharsets.UTF_8)
      val start = css.indexOf("@media (forced-colors: active)")
      val block = if (start < 0) "" else css.substring(start, css.indexOf("\n}", start))
      (block must contain("[aria-current=\"step\"]")) and (block must contain("border-block-end: 2px solid currentColor"))
    }
  }
}
