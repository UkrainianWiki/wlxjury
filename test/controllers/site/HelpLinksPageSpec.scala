package controllers
package site

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import org.scalawiki.wlx.dto.Monument
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc.SQL
import services.distribution.RoundSourceSnapshot
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury._
import views.{ExternalLinksCheck, HelpLinks, HelpLinksCheck}

import scala.jdk.CollectionConverters._

/** The help links on the pages (docs/plans/2026-11-26-help-links-and-guide-split.md §6) by role: the
  * admins' round form with its field and section links; the statistics' guide link for organizers
  * and admins, its pausing a juror for the round's admins only; a juror's gallery with the jurors'
  * Help and no results link, an organizer's gallery of all jurors with the results link and no
  * Help; changing a person for an admin, one's own profile to its own section. Each link leaves the tool as
  * every off-site link does (views.ExternalLinksCheck).
  */
class HelpLinksPageSpec extends ScopedAppDbSpec {

  private case class Fixture(contest: ContestJury, previous: Round, round: Round, admin: User, organizer: User,
      juror: User, pageIds: Seq[Long], monument: String)

  private def fixture(): Fixture = {
    val contest = TestData.insertContest("Wiki Loves Monuments", 2026, "Ukraine")
    val previous = TestData.insertRound(Round(None, 1, Some("Round 1"), contest.getId, rates = Round.binaryRound))
    val round =
      TestData.insertRound(Round(None, 2, Some("Round 2"), contest.getId, active = true, rates = Round.ratesById(5)))
    def user(name: String, role: String) =
      TestData.createAccount(User(name, Unique.email(name.toLowerCase), None, Set(role), contestId = contest.id))
    val admin = user("Admin", "admin")
    val organizer = user("Org", "organizer")
    val juror = user("Juror", "jury")
    // the example's own monument ids (the monument table is keyed by id, testing practices §1.9a)
    val monuments = Unique.monuments(4500 to 4699)
    val images = Unique.pageIds(2).zipWithIndex.map { case (id, i) =>
      Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(monuments(s"12-345-000${i + 1}")))
    }
    TestData.insertImages(images)
    TestData.insertMonuments(Seq(Monument(page = "List of monuments", id = images.head.monumentId.get,
      name = "Town hall")))
    TestData.addRoundUsers(round, Seq(RoundUser(round.getId, juror.getId, "jury", active = true)))
    TestData.insertVotes(images.map(i => Vote(i, juror, round, 0)))
    Fixture(contest, previous, round, admin, organizer, juror, images.map(_.pageId), images.head.monumentId.get)
  }

  private def page(app: Application, viewer: User, path: String): Document = {
    val result = route(app,
      FakeRequest(GET, path).withSession(Secured.UserName -> viewer.email)
        .withHeaders(ACCEPT_LANGUAGE -> "en").withCSRFToken)
      .get
    status(result) aka path must_== OK
    Jsoup.parse(contentAsString(result))
  }

  /** The page's help links' topics. */
  private def topics(doc: Document): Seq[String] =
    doc.select("a.help-link").asScala.toSeq.map(_.attr("data-help-topic"))

  /** Each help link is the table's URL, leaves the tool as every off-site link does, and the page's
    * off-site links are all right.
    */
  private def linksRight(doc: Document, ownNewTabs: Set[Element] = Set.empty) = {
    val links = doc.select("a.help-link").asScala.toSeq
    (links.filterNot(a => HelpLinks.url(a.attr("data-help-topic")).contains(a.attr("href"))).map(
      _.outerHtml) must beEmpty) and
      (links.filterNot(ExternalLinksCheck.marked).map(_.outerHtml) must beEmpty) and
      (ExternalLinksCheck.problems(doc, ownNewTabs) must beEmpty)
  }

  "the round form" should {
    "give a new round's hard fields and its sections their help links" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.admin, s"/admin/rounds/new?contestId=${f.contest.getId}")
        val review = TestData.insertRound(Round(None, 3, Some("Review"), f.contest.getId, distributing = true,
          status = Some(Round.Status.Paused)))
        val jurors = page(app, f.admin, s"/admin/rounds/${review.getId}/jurors")
        // the page's help on the help line under the round's header (design D, step 3); the setup's steps' help
        // ("setup-steps", the step bar's before) once, after the header's numbered steps
        (doc.select("#round-header + #round-tab-help a.help-link").attr("data-help-topic") === "create-round") and
          (topics(doc).count(_ == "setup-steps") === 1) and
          (doc.select("#round-header-menu a.help-link").attr("data-help-topic") === "setup-steps") and
          (topics(doc) must containAllOf(Seq("create-round", "tracks", "choose-files", "categories", "top-files",
            "rejection-filter", "leave-out-rounds", "add-files", "leave-out-conflicts", "previous-rounds", "selected-by",
            "media-type", "min-size"))) and
          (topics(jurors) must containAllOf(
            Seq("round-jurors", "rating-type", "score-rule", "worst-mark", "criteria"))) and
          // the page's help under the round's header (design D, step 3; its h1 is the round's) and the Jurors field to
          // "Choosing the jurors", the vote type to the rating type
          (jurors.select("#round-header + #round-tab-help a.help-link").attr("data-help-topic") === "round-jurors") and
          (jurors.select("h1 a.help-link").size === 0) and
          (jurors.select("#voteType_field a.help-link").attr("data-help-topic") === "rating-type") and
          // the field links in the fields' help, which describes the field
          (doc.select("#trackLabel_field a.help-link").attr("data-help-topic") === "tracks") and
          // the directions, the coordinator note and the deadline (V119), each to its own paragraph: on the jurors form
          // while the round is being set up (the setup steps plan D2)
          (jurors.select("#directions_field a.help-link").attr("data-help-topic") === "round-directions") and
          (jurors.select("#coordinatorNote_field a.help-link").attr("data-help-topic") === "coordinator-note") and
          (jurors.select("#deadline_field a.help-link").attr("data-help-topic") === "round-deadline") and
          (doc.select("#source_field a.help-link").attr("data-help-topic") === "categories") and
          (doc.select("#excludeCategory_field a.help-link").attr("data-help-topic") === "category-second") and
          (doc.select("#category-more_field a.help-link").attr("data-help-topic") === "category-options") and
          (jurors.select("#averageRule_field a.help-link").attr("data-help-topic") === "score-rule") and
          (doc.select("#topImages_field a.help-link").attr("data-help-topic") === "top-files") and
          linksRight(doc) and linksRight(jurors,
            jurors.select("#round-jurors-form a[href^='/admin/criteria?']").asScala.toSet)
      }
    }

    "give an existing round's new files and image cache their help links, and no repair of its file list (root's, on Matching files)" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.admin, s"/admin/rounds/${f.round.getId}/rules")
        // an existing round's help line under its header opens "Changing a round" (round flow plan D2; design D, step
        // 3); the round's own pages (the header's tabs, the jurors per file change, F33) open in the same tab
        (topics(doc) must containAllOf(Seq("edit-round", "distribute-new-files", "image-cache", "conflicts"))) and
          // its jurors, their texts and its rating are on Jurors and voting, which has their help (no Jurors panel, no
          // rating here: part 3 of the jurors and voting plan)
          (topics(doc) must not(contain(beEqualTo("round-jurors")))) and (topics(doc) must not(
            contain(beEqualTo("rating-type")))) and
          // the jurors per file are Jurors and voting's (question B3)
          (doc.select("#distribution_field").size === 0) and
          (topics(doc) must not(contain(beEqualTo("image-check")))) and
          (topics(doc) must not(contain(beEqualTo("create-round")))) and
          (doc.select("#round-header + #round-tab-help a.help-link").attr("data-help-topic") === "edit-round") and
          (doc.select("h1 a.help-link").size === 0) and
          (doc.select("#round-form #round-quorum-form-link").size === 0) and
          (doc.select("#round-header-menu a[target]").size === 0) and
          linksRight(doc)
      }
    }
  }

  "Jurors and voting" should {
    "link a given-out round's page and each section's heading to its paragraph of the guide, for the round's admin" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.admin, s"/admin/rounds/${f.round.getId}/jurors")
        def topic(heading: String) = doc.select(s"#$heading a.help-link").attr("data-help-topic")
        // the page's help under the round's header (design D, step 3)
        (doc.select("#round-header + #round-tab-help a.help-link").attr("data-help-topic") === "jurors-and-voting") and
          // a line of words carrying it, as the other two pages have under the menu
          (HelpLinksCheck.visibleText(doc.selectFirst("#round-tab-help")) ===
            "Who judges this round, how they vote and what they are told") and
          // the header's own help is the menu's, after the round's name ("the round's header" below)
          (doc.select("#round-header a.help-link").asScala.map(_.attr("data-help-topic")).toSeq === Seq(
            "round-menu")) and
          (topic("round-jurors-jurors-heading") === "add-juror") and
          (topic("round-jurors-per-file-heading") === "distribution") and
          (topic("round-jurors-share-heading") === "files-for-each-juror") and
          (topic("round-jurors-rating-heading") === "rating-type") and
          (topic("round-jurors-texts-heading") === "round-directions") and
          (topic("round-jurors-deadline-heading") === "round-deadline") and
          // the texts' form is named by its two headings' words, not by their help links
          (doc.select("#round-texts-save").attr(
            "aria-labelledby") === "round-jurors-texts-title round-jurors-deadline-title") and
          (doc.select("#round-jurors-texts-title a.help-link, #round-jurors-deadline-title a.help-link").size === 0) and
          linksRight(doc)
      }
    }
  }

  "the round's header" should {
    "link the round's name to the guide's header and menu on each of its pages, and its state to the setup's steps while the round is set up" in {
      testDbApp { app =>
        val f = fixture()
        // a round being set up: its jurors form (step 3), as in the round form's example above
        val setUp = TestData.insertRound(Round(None, 3, Some("Review"), f.contest.getId, distributing = true,
          status = Some(Round.Status.Paused)))
        val c = f.contest.getId
        def four(r: Round) = Seq(s"/admin/rounds/${r.getId}/rules", s"/admin/rounds/${r.getId}/files",
          s"/admin/rounds/${r.getId}/jurors", s"/roundstat/${r.getId}")
        val `given` = four(f.round).map(p => p -> page(app, f.admin, p)) ++
          Seq(s"/admin/rounds/${f.round.getId}/files", s"/roundstat/${f.round.getId}").map(p =>
            s"$p (organizer)" -> page(app, f.organizer, p))
        val settingUp = four(setUp).map(p => p -> page(app, f.admin, p)) :+
          (s"/roundstat/${setUp.getId} (organizer)" -> page(app, f.organizer, s"/roundstat/${setUp.getId}"))
        val newRound = page(app, f.admin, s"/admin/rounds/new?contestId=$c")
        def topicsOf(doc: Document, selector: String) = doc.select(selector).asScala.toSeq.map(_.attr("data-help-topic"))

        /** The header's help links: all of them, the one after the round's name (outside the h1, whose name is the
          * round's), the one after its state line's words.
          */
        def header(doc: Document) =
          (topicsOf(doc, "#round-header a.help-link"), topicsOf(doc, "#round-header-name ~ a.help-link"),
            topicsOf(doc, "#round-header-state ~ a.help-link"), doc.select("h1 a.help-link").size)
        val wrong = `given`.collect {
          case (p, d) if header(d) != ((Seq("round-menu"), Seq("round-menu"), Nil, 0)) => s"$p: ${header(d)}"
        } ++
          settingUp.collect {
            case (p, d)
                if header(d) != ((Seq("round-menu", "setup-steps"), Seq("round-menu"), Seq("setup-steps"), 0)) =>
              s"$p: ${header(d)}"
          } ++
          // a new round: no state line; the setup's steps' help after the steps
          Option.when(header(newRound) != ((Seq("round-menu", "setup-steps"), Seq("round-menu"), Nil, 0)) ||
            topicsOf(newRound, "#round-header-menu > ol + .wlx-round-header-menu-help a.help-link") != Seq(
              "setup-steps") ||
            newRound.select("#round-header-menu li a.help-link").size != 0)(
            s"new round: ${header(newRound)}")
        val links = ((`given` ++ settingUp).map(_._2) :+ newRound).map { d =>
          linksRight(d, d.select("#round-jurors-form a[href^='/admin/criteria?']").asScala.toSet).toResult
        }.reduce(_ and _)
        (wrong must beEmpty).toResult and
          // the state line's words are the state's only (the specs that read them, RoundSetupStepsSpec …)
          (settingUp.map(_._2.selectFirst("#round-header-state").select("a").size).distinct === Seq(0)).toResult and
          (HelpLinks.url("round-menu").getOrElse("") must endWith(
            "/docs/user/rounds.md#a-round-menu")).toResult and
          links
      }
    }
  }

  "the round's statistics" should {
    "link the guide's statistics for organizers and admins, its pausing a juror for admins only" in {
      testDbApp { app =>
        val f = fixture()
        val org = page(app, f.organizer, s"/roundstat/${f.round.getId}")
        val admin = page(app, f.admin, s"/roundstat/${f.round.getId}")
        (topics(org) must contain("statistics")) and (topics(org) must not(contain(beEqualTo("pause-juror")))) and
          (topics(admin) must containAllOf(Seq("statistics", "pause-juror", "score"))) and
          // the page's help on the tab's help line under the round's header, as on the round's other tabs (the round's
          // frame, part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md; in the top bar before), not in
          // the round's actions row beside the jurors per file, nor in the round's header, nor in the table's N column
          (Seq(org, admin).map(_.select("#round-header + #round-tab-help a.help-link").attr("data-help-topic")) ===
            Seq("statistics", "statistics")) and
          (Seq(org, admin).map(d => HelpLinksCheck.visibleText(d.selectFirst("#round-tab-help"))) ===
            Seq.fill(2)("The votes of each juror and the totals")) and
          (Seq(org, admin).map(_.select("#nav-page-help").size) === Seq(0, 0)) and
          (admin.select("#round-quorum-line").size === 1) and
          (admin.select("#round-quorum-line").parents.first.select(
            "a.help-link[data-help-topic=statistics]").size === 0) and
          (Seq(org, admin).map(_.select("#round-header a.help-link[data-help-topic=statistics]").size) === Seq(0,
            0)) and
          (org.select("table a.help-link[data-help-topic=statistics]").size === 0) and
          linksRight(org) and linksRight(admin)
      }
    }
  }

  "a round's info page" should {
    "link File rules read to the guide's section of it (Round info's topic) and each row to its form field's topic, for an organizer; the form's fields to theirs for an admin [task B3]" in {
      testDbApp { app =>
        val f = fixture()
        // File rules: Round info's content for an organizer, the round form for an admin (design D, step 5)
        val org = page(app, f.organizer, s"/admin/rounds/${f.round.getId}/rules")
        val admin = page(app, f.admin, s"/admin/rounds/${f.round.getId}/rules")
        // the help line under the round's header opens the guide's File rules read (round-info, Round info's anchor before)
        (org.select("#round-header + #round-tab-help a.help-link").attr("data-help-topic") === "round-info") and
          (topics(org) must containAllOf(Seq("round-info", "tracks", "file-source", "categories", "leave-out-rounds",
            "upload-dates", "leave-out-conflicts"))) and
          // the name has none (D3's exception)
          (org.select("dt[data-field=name] a.help-link").size === 0) and
          (org.select("dt[data-field=excludeCoi] a.help-link").attr("data-help-topic") === "leave-out-conflicts") and
          (admin.select("a.help-link[data-help-topic=leave-out-conflicts]").size must be_>=(1)) and
          // the repair of the round's file list is root's (its own test below)
          (topics(admin) must not(contain(beEqualTo("image-check")))) and
          linksRight(org) and linksRight(admin)
      }
    }
  }

  "a round's gallery" should {
    "give a juror the jurors' Help and no organizer's link" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.juror, s"/gallery/round/${f.round.getId}/user/${f.juror.getId}/page/1")
        (topics(doc) === Seq("guide")) and
          (doc.select("#nav-help a.help-link").text must startWith("Help")) and
          (doc.select("#nav-help a.help-link").attr("href") must endWith("/docs/user/juror-guide.md")) and
          linksRight(doc)
      }
    }

    "give an organizer the results' link in the gallery of all jurors, not the jurors' Help" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.organizer, s"/gallery/round/${f.round.getId}/user/0/page/1")
        (topics(doc) === Seq("results")) and linksRight(doc)
      }
    }

    "give the by-rate gallery and the file list their own sections" in {
      testDbApp { app =>
        val f = fixture()
        val byRate = page(app, f.organizer, s"/byrate/round/${f.round.getId}/user/0/page/1")
        val fileList = page(app, f.organizer, s"/filelist/round/${f.round.getId}/user/0/page/1")
        // the file list's own Commons links (its wiki output) have no mark yet: only its help link is checked
        val help = fileList.select("a.help-link").asScala.toSeq
        (topics(byRate) === Seq("by-rate")) and (topics(fileList) === Seq("file-list-results")) and
          linksRight(byRate) and
          (help.filterNot(a => HelpLinks.url(a.attr("data-help-topic")).contains(a.attr("href"))).map(
            _.outerHtml) must beEmpty) and
          (help.filterNot(ExternalLinksCheck.marked).map(_.outerHtml) must beEmpty)
      }
    }
  }

  "a round's Disqualified files, Matching files' Disqualified tab" should {
    "link each of its parts" in {
      testDbApp { app =>
        val f = fixture()
        val doc = page(app, f.admin, s"/admin/rounds/${f.round.getId}/files?tab=dq")
        // stopped, with a disqualified file: Requalify's reason, and its help, as the old page offered them
        TestData.setRoundActive(f.round.getId, active = false)
        SQL(s"UPDATE round_image SET status = 'dq', dq_code = 'manual', dq_at = NOW(3) " +
          s"WHERE round_id = ${f.round.getId} AND page_id = ${f.pageIds.head}")
          .update.apply()
        val stopped = page(app, f.admin, s"/admin/rounds/${f.round.getId}/files?tab=dq")
        (topics(doc) must containAllOf(
          Seq("conflicts", "conflicts-in-round", "disqualified-files", "disqualify-history"))) and
          linksRight(doc) and
          (topics(stopped) must containAllOf(
            Seq("conflicts", "conflicts-in-round", "disqualified-files", "disqualify-history",
              "disqualify"))) and linksRight(stopped)
      }
    }
  }

  "a file list's lines, Matching files' List lines tab" should {
    "link its name to the guide's file list's lines, a Commons category's to its own section, as the old page did" in {
      testDbApp { app =>
        val f = fixture()
        def version(mode: String): Long = {
          import scalikejdbc._
          sql"""INSERT INTO round_source (round_id, contest_id, checked_by, mode)
            VALUES (${f.round.getId}, ${f.contest.getId}, ${f.admin.getId}, $mode)""".updateAndReturnGeneratedKey()
        }
        val list = version("list")
        val listTab = page(app, f.organizer, s"/admin/rounds/${f.round.getId}/files?tab=lines&version=$list")
        val category = version(RoundSourceSnapshot.CommonsCategory)
        val categoryTab = page(app, f.organizer, s"/admin/rounds/${f.round.getId}/files?tab=lines&version=$category")
        (listTab.select("h2#round-source-title a.help-link").attr("data-help-topic") === "file-list-lines") and
          linksRight(listTab) and
          (categoryTab.select("h2#round-source-title a.help-link").attr("data-help-topic") === "commons-category") and
          linksRight(categoryTab)
      }
    }
  }

  "the role-specific help links" should {
    "hide staff help from a juror viewing their comments report and monument page" in {
      testDbApp { app =>
        val f = fixture()
        val commentsPath = s"/comments/round/${f.round.getId}/user/${f.juror.getId}/page/1"
        val monumentPath = s"/monuments/id/${f.monument}?contest=${f.contest.getId}&round=${f.round.getId}"
        val comments = page(app, f.juror, commentsPath)
        val monument = page(app, f.juror, monumentPath)
        (topics(comments) must not(contain(beEqualTo("comments-report")))) and
          (topics(monument) must not(contain(beEqualTo("monuments")))) and
          linksRight(comments) and linksRight(monument)
      }
    }

    "show an organizer the contest files help" in {
      testDbApp { app =>
        val f = fixture()
        val files = page(app, f.organizer, s"/contest/${f.contest.getId}/files")
        (topics(files) must contain("contest-files")) and linksRight(files)
      }
    }

    "show root the Contests, Series and file list repair topics" in {
      testDbApp { app =>
        val f = fixture()
        val root = TestData.createAccount(User("Root", Unique.email("root"), None, Set(User.ROOT_ROLE), isRoot = true))
        val contests = page(app, root, "/contests")
        val series = page(app, root, "/admin/series")
        val rounds = page(app, root, s"/admin/rounds?contestId=${f.contest.getId}")
        val info = page(app, root, s"/admin/rounds/${f.round.getId}/files")
        (topics(contests) must contain("contest-settings")) and
          // the repair on Matching files' first tab (design D, step 4, task 7)
          (info.select("#round-files-repair-heading a.help-link").attr("data-help-topic") === "image-check") and
          (topics(series) must contain("manage-series")) and
          (topics(rounds) must containAllOf(Seq("image-check", "normalize-authors", "rounds-list", "start-stop",
            "distribution", "rating-type", "distribution-job"))) and
          linksRight(contests) and linksRight(series) and linksRight(rounds) and linksRight(info)
      }
    }
  }

  "the account form" should {
    "link changing a person for an admin, and one's own profile to the guide's section about it" in {
      testDbApp { app =>
        val f = fixture()
        val admin = page(app, f.admin, s"/users/edit/${f.juror.getId}?contestId=${f.contest.getId}")
        val own = page(app, f.juror, s"/users/edit/${f.juror.getId}?contestId=${f.contest.getId}")
        val users = page(app, f.admin, s"/admin/users?contestId=${f.contest.getId}")
        (topics(admin) must containAllOf(Seq("edit-person", "roles", "edit-send-invitation", "change-comment"))) and
          (admin.select("h1 a.help-link").attr("data-help-topic") === "edit-person") and
          // one's own profile: the heading's link to "Your profile", and Appearance's to its section, nothing of the
          // admins' guide
          (topics(own) === Seq("own-profile", "appearance")) and
          (own.select("#appearance legend a.help-link").attr("href") must endWith("settings.md#j-theme")) and
          (own.select("h1 a.help-link").attr("data-help-topic") === "own-profile") and
          (own.select("h1 a.help-link").attr("href") must endWith("settings.md#j-profile")) and
          linksRight(own) and
          (topics(users) must containAllOf(Seq("add-person", "roles", "send-invitation", "find-account"))) and
          linksRight(admin) and linksRight(users)
      }
    }
  }
}
