package flow

import models.AsBuilt
import org.specs2.mutable.Specification

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}

class ViewScanSpec extends Specification {

  private lazy val scan = ViewScan.scan(Paths.get("web/app/views"))

  private def folder(templates: (String, String)*): Path = {
    val dir = Files.createTempDirectory("flow-views")
    templates.foreach { case (name, text) =>
      val file = dir.resolve(name)
      Files.createDirectories(file.getParent)
      Files.write(file, text.getBytes(StandardCharsets.UTF_8))
    }
    dir
  }

  private def changed(id: PageId)(controls: Seq[Control] => Seq[Control]): FlowModel =
    AsBuilt.model.copy(
      pages = AsBuilt.model.pages.map(p => if (p.id == id) p.copy(controls = controls(p.controls)) else p))

  "the scan" should {
    "say what each route of a template is part of, and what its URL is wrapped in" in {
      val uses = ViewScan.scan(folder("round/sample.scala.html" ->
        """<a href="@filter.addTo(routes.RoundController.rounds(None).url)">x</a>
          |<a target="_blank" href="@routes.CriteriaController.list(None)">c</a>
          |<form action="@routes.RoundController.saveRound()">
          |@url = @{ routes.RoundController.editRound(None, 1).url }
          |<a href="@controllers.RoundOrigin.link(routes.RoundInfoController.page(1).url, here, filter)">i</a>
          |<script src="@routes.Assets.versioned("x.js")"></script>
          |""".stripMargin))
      uses must_== Seq(
        ViewUse("round/sample", 1, "RoundController.rounds", "link", newTab = false, "filter"),
        ViewUse("round/sample", 2, "CriteriaController.list", "link", newTab = true, ""),
        ViewUse("round/sample", 3, "RoundController.saveRound", "form", newTab = false, ""),
        ViewUse("round/sample", 4, "RoundController.editRound", "def", newTab = false, ""),
        ViewUse("round/sample", 5, "RoundInfoController.page", "link", newTab = false, "origin+filter"))
    }
    "fail on a folder with no template" in {
      ViewScan.scan(folder()) must throwAn[IllegalStateException]
    }
    "fail when no template uses a route" in {
      ViewScan.scan(folder("empty.scala.html" -> "<p>nothing</p>\n")) must throwAn[IllegalStateException]
    }
    "read the application's views" in {
      scan.map(_.view).distinct must contain(allOf("rounds", "editRound", "round/jurorsForm"))
    }
  }

  "the model against the views" should {
    "agree for today's pages, as the pilot found" in {
      ViewScan.check(AsBuilt.model, scan) must beEmpty
    }
    "name a link of a view that the model does not list" in {
      val found = ViewScan.check(changed(AsBuilt.Stat)(_.filterNot(_.id == "round-conflicts-link")), scan)
      found.map(f => f.rule -> f.page) must_== Seq("V1" -> "roundStat")
      // its link to Matching files' Disqualified tab (design D, step 4, part 2)
      found.head.text must contain("RoundReviewController.files")
    }
    "name a new tab the view does not have" in {
      val found = ViewScan.check(
        changed(AsBuilt.Rounds) {
          case (first: Link) +: rest => first.copy(newTab = true) +: rest
          case other                 => other
        },
        scan)
      found.map(_.rule) must_== Seq("V2")
    }
    "name a link that carries more in the view than in the model" in {
      val found = ViewScan.check(
        changed(AsBuilt.Rounds)(_.map {
          case l: Link if l.id == "round-start-check-files" => l.copy(carries = Carries.Nothing)
          case other                                        => other
        }),
        scan)
      found.map(_.rule) must_== Seq("V2")
    }
    "not look for the round menu's links in its template, whose addresses the header's controller builds" in {
      val menuLinks = AsBuilt.model.resolved.pages.flatMap(_.controls).collect { case l: Link if l.shown.fromMenu => l }
      // the tabs are in the model (AsBuiltMenuSpec), and no template writes their routes: no finding for them
      (menuLinks must not(beEmpty)) and (ViewScan.check(AsBuilt.model, scan) must beEmpty)
    }
    "still name a link that is not the menu's, listed in the model and absent from its template, also beside a tab's route in the menu's template" in {
      // a page's own link its template does not write; and one put in the menu's template with a tab's route: only the
      // menu's own links are exempt, not a key a menu link shares
      val absent = Link("no-such-link", Label("users"), AsBuilt.Users, shown = Shown(view = Some("roundStat")))
      val beside =
        Link("no-such-tab", Label("round.tab.files"), AsBuilt.Review, shown = Shown(view = Some(FlowModel.MenuView)))
      val found = ViewScan.check(changed(AsBuilt.Stat)(_ ++ Seq(absent, beside)), scan)
      (found.map(_.rule) must_== Seq("V1", "V1")) and
        (found.map(_.text) must contain(allOf(contain("UserController.users in roundStat (no-such-link)"),
          contain("RoundReviewController.files in round/menu (") and contain("no-such-tab"))))
    }
    "still name a route the menu's template writes that the model lacks" in {
      val noRelease = AsBuilt.model.copy(
        menu = AsBuilt.model.menu.map(m => m.copy(buttons = m.buttons.filterNot(_.id == "round-release-freeze"))))
      val found = ViewScan.check(noRelease, scan)
      (found.map(f => f.rule -> f.page) must_== Seq("V1" -> "round/menu")) and
        (found.head.text must contain("RoundJurorsController.releaseFreeze"))
    }
    "say nothing of a proposed model" in {
      ViewScan.check(models.DesignD.model, scan) must beEmpty
    }
    "have the pilot's two rules" in {
      ViewScan.titles.map(_._1) must_== Seq("V1", "V2")
    }
  }
}
