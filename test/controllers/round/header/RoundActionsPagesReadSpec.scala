package controllers
package round.header

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc.DBSession
import testkit.{PageLoads, ReadOnlyFixtureSpec, RoundPhaseFixtures}

import scala.jdk.CollectionConverters._

/** The examples of [[RoundActionsPagesSpec]] that only read: Pause/Resume and the jury's changes on the statistics, and
  * the round's header on each page of its menu as `RoundHeader.load` gives it to an admin and an organizer, for a round
  * of every phase (with the page's own checks); the new-round form's header; a Start or Stop's messages where it lands.
  * What the header shows for each phase and viewer is `views.round.RoundHeaderViewSpec`'s, rendered from values; here each
  * page renders the header it is given (the wiring).
  *
  * The contest with a round of each phase, each with a list version (Matching files' lines tab) and a source preview,
  * is built once ([[testkit.ReadOnlyFixtureSpec]]), and each page is loaded once ([[testkit.PageLoads]]): the
  * statistics' examples and File rules' frame read the same pages.
  */
class RoundActionsPagesReadSpec extends ReadOnlyFixtureSpec[RoundActionsPages.Fixture] with RoundPhaseFixtures {

  import RoundActionsPages.{formPath, headerOf, pauseForms, wired}

  override protected def buildFixture(app: Application): RoundActionsPages.Fixture = {
    val c = phaseContest()
    val made = Phase.all.map(phase => phase -> roundIn(c, phase))
    val versions = made.map { case (_, r) => r.getId -> listVersion(c, r) }.toMap
    val previews = made.map { case (_, r) => r.getId -> previewJob(c, r) }.toMap
    RoundActionsPages.Fixture(c, made.map { case (phase, r) => phase -> roundDao.findById(r.getId).get }.toMap,
      versions, previews, new PageLoads)
  }

  /** The page at `path` as `email` gets it, where it opens (200). */
  private def get(app: Application, email: String, path: String): Option[Document] = {
    val result = fixture.pages(app, FakeRequest(GET, path).withSession(Secured.UserName -> email))
    Option.when(status(result) == OK)(Jsoup.parse(contentAsString(result)))
  }

  /** Whether `href` leads to round `id`'s Matching files, but to its Disqualified tab (`tab=dq`): that tab is the section
    * of the round's disqualified files and conflicts of interest, which the pages link as a section (design D, step 4,
    * part 2; the flow model's variant "the Disqualified tab").
    */
  private def toFilesPage(href: String, id: Long): Boolean =
    href.startsWith(s"/admin/rounds/$id/files") && !href.contains("tab=dq")

  /** The jury's changes and their reasons, which are on "Jurors and voting" only (part 2 of
    * docs/plans/2026-12-04-jurors-and-voting.md).
    */
  private val JuryLinks =
    """#round-juror-add-link, #round-quorum-link, #round-quorum-own-juror, a.round-juror-share, """ +
      """a.round-juror-reassign, a[href*="add="], a[href*="reassign="], a[href*="perFile="], """ +
      """a[href*="#round-jurors-add"], a[href*="#round-jurors-per-file"]"""

  "the statistics [A-04]" should {

    "show Pause/Resume as flow.RoundActions has it, and none of the jury's changes, for a round of every phase and every kind of account" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val accounts = Seq(c.root, c.admin, c.adminJuror, c.organizer, c.jurors.head)
        val seen = for {
          phase <- Phase.all
          round = f.rounds(phase)
          account <- accounts
          doc <- get(app, account.email, s"/roundstat/${round.getId}").toSeq
        } yield {
          val sessionUser = sessionOf(account, c.id)
          val stored = roundDao.findById(round.getId).get
          val pause = RoundViewers.of(sessionUser, stored).fold[flow.Availability](flow.Availability.Hidden)(viewer =>
            flow.RoundActions.of(RoundPhases.read(stored), viewer, RoundActionFacts.read(sessionUser, stored))
              .getOrElse("round-juror-pause", flow.Availability.Hidden))
          val forms = pauseForms(doc).size
          val reason = Option(doc.getElementById("round-juror-pause-refused")).map(_.text)
          val where = s"${phase.id}, ${account.email}"
          val shown = pause match {
            case flow.Availability.Offered =>
              Option.when(forms == 0 || reason.isDefined)(
                s"$where: offered; the page shows $forms forms, reason $reason")
            case flow.Availability.Refused(key) =>
              Option.when(forms > 0 || !reason.exists(_.nonEmpty) || doc.select("td.juror-voting").isEmpty)(
                s"$where: refused ($key); the page shows $forms forms, reason $reason")
            case flow.Availability.Hidden =>
              Option.when(forms > 0 || reason.isDefined)(s"$where: hidden; the page shows $forms forms, reason $reason")
          }
          val jury = Option.when(!doc.select(JuryLinks).isEmpty)(s"$where: the jury's changes on the statistics: " +
            doc.select(JuryLinks).asScala.map(_.outerHtml.take(120)).mkString("; "))
          (phase, account, pause, shown.toSeq ++ jury.toSeq)
        }
        def offeredTo(account: User) =
          seen.collect { case (phase, a, flow.Availability.Offered, _) if a == account => phase }.toSet
        def refusedTo(account: User) =
          seen.collect { case (phase, a, _: flow.Availability.Refused, _) if a == account => phase }.toSet
        // not by seeing nothing: the admins and root get the buttons where the round is free and the reason where a job
        // holds it; the organizer opens the page in every phase, the juror in none
        (seen.flatMap(_._4) must beEmpty) and
          (offeredTo(c.admin) must_== Set[Phase](Phase.Open, Phase.Stopped, Phase.FrozenForOther, Phase.LeftFrozen)) and
          (offeredTo(c.root) must_== offeredTo(c.admin)) and
          (offeredTo(c.adminJuror) must_== offeredTo(c.admin)) and
          (refusedTo(c.admin) must_== Set[Phase](Phase.HeldOpen, Phase.HeldStopped)) and
          (seen.count(_._2 == c.organizer) must_== Phase.all.size) and
          (seen.count(_._2 == c.jurors.head) must_== 0)
      }
    }

    "show the round's header as RoundHeader has it, its one h1, the browser's title of its tab and the round, no id twice and no removed link or line, for a round of every phase, for an admin and an organizer [design D, step 3]" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val accounts = Seq(c.admin, c.organizer)
        val seen = for {
          phase <- Phase.all
          round = f.rounds(phase)
          account <- accounts
        } yield {
          val id = round.getId
          val where = s"${phase.id}, ${account.email}"
          val shown = pageShown(app, c, account, round, s"/roundstat/$id", flow.MenuTab.Statistics, "stat") { d =>
            // no link of the page's own to another tab's page: the review page, Round info or the round form are the
            // header's tabs (its File rules tab is the one link to either); a link to Matching files' Disqualified tab
            // (its section of the round's disqualified files, design D step 4, part 2) is a section's, as the form's
            // pointers to Jurors and voting's sections
            Seq(Option.when(d.select("#round-setup-state").size > 0 || d.select("a[href]").asScala.exists(a =>
              !a.parents.asScala.exists(_.id == "round-header") && toFilesPage(a.attr("href"), id)) ||
              outsideHeader(d, s"/admin/rounds/$id/rules").nonEmpty)(
              s"a removed link or line: ${outsideHeader(d, s"/admin/rounds/$id/rules")}"
            ))
          }
          (phase, account, shown.map(_._1.startStop).toOption,
            shown.fold(code => Seq(s"$where: the statistics do not open ($code)"), _._2.map(p => s"$where: $p")))
        }
        // not by seeing nothing: the admin's header with Start or Stop where the round is given out or held, the
        // organizer's with none
        (seen.flatMap(_._4) must beEmpty) and
          (seen.collect { case (phase, a, Some(flow.Availability.Offered), _) if a == c.admin => phase }.toSet must_==
            (Phase.givenOut ++ Phase.held)) and
          (seen.collect { case (_, a, Some(s), _) if a == c.organizer => s }.toSet must_== Set[flow.Availability](
            flow.Availability.Hidden))
      }
    }

    "show a Start or Stop's success, error and warning where the header's button lands" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val round = f.rounds(Phase.Open)
        val result = route(app,
          FakeRequest(GET, s"/roundstat/${round.getId}").withSession(Secured.UserName -> c.admin.email)
            .withFlash("success" -> "Done here", "error" -> "Refused here",
              RoundController.WarningFlash -> "Warned here").withCSRFToken)
          .get
        val doc = Jsoup.parse(contentAsString(result))
        (status(result) === OK) and
          (Seq("flash-success", "flash-error", "flash-warning").map(i => Option(doc.getElementById(i)).map(_.text)) ===
            Seq(Some("Done here"), Some("Refused here"), Some("Warned here")))
      }
    }
  }

  "the round form, File rules [design D, step 3]" should {

    "show the round's header as RoundHeader has it, its one h1, its title, the help line, no id twice, for a round of every phase, for an admin; an organizer Round info's content there, read only, under the bar of rounds, its source line's link once [design D, step 5]" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val messages = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
        val seen = for {
          phase <- Phase.all
          round = f.rounds(phase)
          account <- Seq(c.admin, c.organizer)
        } yield {
          val id = round.getId
          val where = s"${phase.id}, ${account.email}"
          val shown = pageShown(app, c, account, round, formPath(c, round), flow.MenuTab.Rules, "rules") { d =>
            if (account == c.organizer) {
              // every address the page links or posts to answers the organizer: 200, or a redirect to a page that does
              // (the round's frame: the bar of rounds, the header, the help line and the tab; the top bar is every page's)
              val frame = d.select("#round-frame")
              val addresses = (frame.select("a[href]").asScala.map(_.attr("href")) ++ frame.select(
                "form[action]").asScala.map(_.attr("action")))
                .map(_.takeWhile(_ != '#')).filter(u =>
                  u.startsWith("/") && !u.startsWith("//") && !u.startsWith("/assets")).distinct.toSeq
              def opens(u: String, hops: Int = 2): Boolean = {
                val res = fixture.pages(app, FakeRequest(GET, u).withSession(Secured.UserName -> account.email))
                status(res) == OK || (hops > 0 && Set(SEE_OTHER, FOUND)(status(res)) &&
                  redirectLocation(res).exists(l =>
                    l.startsWith("/") && !l.startsWith("/auth") && opens(l.takeWhile(_ != '#'), hops - 1)))
              }
              Seq(
                Option.when(frame.isEmpty || frame.select(
                  "form, button[type=submit], input[type=submit], input[name=csrfToken]").size > 0)(
                  "a form or a button that posts"),
                Option.when(d.select("section.wlx-rules-section[data-mode=open], .wlx-rules-reason").size > 0)(
                  "an open section or a reason"),
                Option.when(d.select("a.round-source-link").size != 1 || d.select(
                  "#round-rules-row-source a.round-source-link").size != 1)(
                  s"the source line's link: ${d.select("a.round-source-link").size}"),
                Option.when(!(d.getElementById("round-stat-rounds") != null &&
                  d.html.indexOf("id=\"round-stat-rounds\"") < d.html.indexOf("id=\"round-header\"")))(
                  "the bar of rounds"),
                Option.when(addresses.isEmpty)("no address"),
                addresses.filterNot(u => opens(u)) match {
                  case Nil => None
                  case bad => Some(s"addresses the organizer can't open: $bad")
                }
              )
            } else
              Seq(
                // no link of the page's own to Round info or the review page (the header's tab is the one), and the header
                // outside the round form's form
                Option.when(d.select(s"a[href^='/admin/rounds/$id/info']").size > 0 ||
                  d.select("a[href]").asScala.exists(a =>
                    !a.parents.asScala.exists(_.id == "round-header") &&
                      !a.hasClass("round-source-link") && toFilesPage(a.attr("href"), id)))(
                  "a removed link"),
                // the one exception: the source line (design D, step 4, task 7), once, where the form shows it (a round
                // given out)
                Option.when(d.select("a.round-source-link").size != d.select(
                  "#round-rules-files[data-mode=read] #round-rules-row-source").size ||
                  d.select("a.round-source-link").asScala.exists(a =>
                    !a.parents.asScala.exists(_.id == "round-rules-row-source")))(
                  "the source line's link not once in its place"),
                // the one form, or (given out, task B5) the sections' own forms
                Option.when(d.select("#round-frame form #round-header").size > 0 ||
                  d.select("form#round-form, #round-rules-name form").isEmpty)(
                  "the header inside the round form's form, or no form"),
                Option.when(!Option(d.selectFirst("#round-header + #round-tab-help")).exists(
                  _.text.startsWith(messages("round.rules.help"))
                ))(
                  "no help line under the menu"
                )
              )
          }
          (phase, account, shown.map(_._1.startStop).toOption,
            shown.fold(code => Seq(s"$where: the form does not open ($code)"), _._2.map(p => s"$where: $p")))
        }
        // not by seeing nothing: the admin's header with Start or Stop where the round is given out or held
        (seen.flatMap(_._4) must beEmpty) and
          (seen.collect { case (phase, a, Some(flow.Availability.Offered), _) if a == c.admin => phase }.toSet must_==
            (Phase.givenOut ++ Phase.held)) and
          (seen.count(_._2 == c.organizer) === Phase.all.size)
      }
    }

    "show the new-round form its three steps, the first current, no state, no button and no link of a round, its h1 and title Add round, and the help line" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val doc = get(app, c.admin.email, s"/admin/rounds/new?contestId=${c.id}")
        doc must beSome[Document].like { case d =>
          (d.select("h1").asScala.map(h => h.id -> h.text).toSeq === Seq("round-header-name" -> "Add round")) and
            (d.title === "Add round") and
            (d.select("#round-header-menu li[data-tab]").asScala.map(li =>
              (li.attr("data-step"), li.select("[aria-current]").size)).toSeq ===
              Seq(("1", 1), ("2", 0), ("3", 0))) and
            (d.select("#round-header-menu a:not(.help-link), #round-header form, #round-header-state").size === 0) and
            (d.select("#round-setup-steps").size === 0) and
            (views.HelpLinksCheck.visibleText(
              d.selectFirst("#round-header + #round-tab-help")) === "Which files this round takes") and
            (skippedHeading(d) must beNone)
        }
      }
    }
  }

  /** A heading level skipped on the page: a heading more than one level below the heading before it (an h3 right after
    * the header's h1). None where each heading's level is at most one more than the one before it.
    */
  private def skippedHeading(d: Document): Option[String] = {
    val headings = d.select("h1, h2, h3, h4, h5, h6").asScala.toSeq.map(h => h.tagName.drop(1).toInt -> h.text.take(60))
    headings.zip(headings.drop(1)).collectFirst {
      case ((a, before), (b, heading)) if b > a + 1 =>
        s"heading h$b \"$heading\" right after h$a \"$before\""
    }
  }

  /** What a page of the round's menu shows, for `account` on the page of `round` at `path`: the header `RoundHeader.load`
    * gives it there ([[wired]]), the browser's title of its tab (or `titleKey`, a page's own name) and the round, one
    * h1, the menu's one list of steps (the step bar's gone), no heading level skipped, no id twice, and `extra`'s checks
    * of the page. Left: the page is refused (its status).
    */
  private def pageShown(app: Application, c: RoundPhaseFixtures#PhaseContest, account: User, round: Round, path: String,
      here: flow.MenuTab, from: String, titleKey: Option[String] = None, tab: Option[String] = None,
      version: Option[Long] = None)(
      extra: Document => Seq[Option[String]]): Either[Int, (RoundHeader, Seq[String])] = {
    val messages = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
    val result = fixture.pages(app, FakeRequest(GET, path).withSession(Secured.UserName -> account.email))
    val code = status(result)
    if (code != OK) Left(code)
    else {
      val d = Jsoup.parse(contentAsString(result))
      val header = headerOf(c, account, round, here, from, tab, version).get
      val title = titleKey.fold(header.pageTitle(messages))(k => header.titleOf(k)(messages).browser.getOrElse(""))
      val ids = d.select("[id]").asScala.map(_.id).toSeq
      val twice = ids.groupBy(identity).collect { case (i, n) if n.size > 1 => i }
      val problems = Seq(
        wired(app, d, header),
        Option.when(d.title != title)(s"title ${d.title}, not $title"),
        Option.when(d.select("h1").size != 1)(s"h1s ${d.select("h1").asScala.map(_.outerHtml.take(120)).mkString("; ")}"),
        Option.when(twice.nonEmpty)(s"ids twice: ${twice.mkString(", ")}"),
        // the step bar's list gone: the menu's is the one list of steps
        Option.when(d.select(".wlx-setup-steps").size != 1)("the step bar"),
        skippedHeading(d)
      ).flatten ++ extra(d).flatten
      Right(header -> problems)
    }
  }

  /** The links of `d` outside the round's header whose path (its query apart) is `path`: the page's own, not the top
    * bar's Pages menu's Statistics, which opens this round's (RoundMenuParitySpec).
    */
  private def outsideHeader(d: Document, path: String): Seq[String] =
    d.select("a[href]").asScala.toSeq.filter(a =>
      !a.parents.asScala.exists(_.id == "round-header") &&
        !(a.id == "menu-statistics" && a.parents.asScala.exists(_.id == "pages-menu")) &&
        a.attr("href").takeWhile(c => c != '?' && c != '#') == path).map(a =>
      Option(a.id).filter(_.nonEmpty).getOrElse(a.outerHtml.take(80)))

  /** The review page's links outside its header to the round's other tabs' pages, but its step's Next button. */
  private def others(d: Document, id: Long): Seq[String] =
    Seq(s"/admin/rounds/$id/rules", s"/roundstat/$id", s"/admin/rounds/$id/jurors")
      .flatMap(outsideHeader(d, _)).filterNot(_ == "round-review-distribute-link")

  "Matching files, the review page [design D, step 3]" should {

    "show the round's header as RoundHeader has it, with the tab shown (and on the lines tab its version), its one h1, its title, the help line while set up, no link of its own to another tab's page, no id twice, for a round of every phase, for an admin and an organizer" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val messages = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
        val accounts = Seq(c.admin, c.organizer)
        val seen = for {
          phase <- Phase.all
          round = f.rounds(phase)
          // a list version, so that the lines tab opens (design D, step 4, part 3)
          lines = f.versions(round.getId)
          account <- accounts
          // the first tab, the Disqualified tab (design D, step 4, part 2) and the lines tab (part 3), whose buttons post it
          tab <- Seq("in", "dq", "lines")
        } yield {
          val id = round.getId
          val where = s"${phase.id}, ${account.email}, $tab"
          val path = tab match {
            case "in"    => s"/admin/rounds/$id/files"
            case "lines" => s"/admin/rounds/$id/files?tab=lines&version=$lines"
            case _       => s"/admin/rounds/$id/files?tab=$tab"
          }
          val shown = pageShown(app, c, account, round, path, flow.MenuTab.Files, "review", tab = Some(tab),
            version = Some(lines)) { d =>
            Seq(
              // the tab's help line (the round's frame, part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md):
              // in every phase, its step's words while the round is set up
              Option.when(!Option(d.selectFirst("#round-header + #round-tab-help")).exists(_.text.startsWith(
                messages(if (Phase.setup(phase)) "round.files.help.setup" else "round.files.help")
              )))(
                "the help line"),
              // the other tabs' pages linked by the header only: no Round info, Edit round N, statistics' or Jurors and
              // voting link of the page's own, but the step's own Next button (design D keeps it, below)
              Option.when(others(d, id).nonEmpty)(s"links outside the header: ${others(d, id)}"),
              // the forward button stays, for those who administer the round, once its files are checked
              Option.when((phase == Phase.Ready && account != c.organizer) != (d.select(
                "a#round-review-distribute-link").size == 1))(
                "the forward button"),
              Option.when(d.getElementById("round-review-tabs") == null)("the page's own tabs of files"),
              // the contest's Import and Authors buttons, where the viewer has one, above the page's tabs of files
              Option.when(d.select("#round-review-contest-links").size > 0 &&
                d.select("#round-review > #round-review-contest-links ~ #round-review-tabs").size != 1)(
                "the contest's buttons not above the tabs of files"
              )
            )
          }
          (phase, account, shown.map(_._1.startStop).toOption,
            shown.fold(code => Seq(s"$where: refused ($code)"), _._2.map(p => s"$where: $p")))
        }
        // not by seeing nothing: the admin's header with Start or Stop where the round is given out or held, posting
        // the tab (RoundHeaderViewSpec), the organizer's with none
        (seen.flatMap(_._4) must beEmpty) and
          (seen.size === Phase.all.size * accounts.size * 3) and
          (seen.collect { case (phase, a, Some(flow.Availability.Offered), _) if a == c.admin => phase }.toSet must_==
            (Phase.givenOut ++ Phase.held)) and
          (seen.collect { case (_, a, Some(s), _) if a == c.organizer => s }.toSet must_== Set[flow.Availability](
            flow.Availability.Hidden))
      }
    }
  }

  "Jurors and voting [design D, step 3]" should {

    "show the round's header as RoundHeader has it, its one h1, its title, no link of its own to another tab's page or to Rounds, no id twice, for a round of every phase, for an admin; an organizer does not open it" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val seen = for {
          phase <- Phase.all
          round = f.rounds(phase)
          account <- Seq(c.admin, c.organizer)
        } yield {
          val id = round.getId
          val where = s"${phase.id}, ${account.email}"
          val shown = pageShown(app, c, account, round, s"/admin/rounds/$id/jurors", flow.MenuTab.Jurors, "jurors") {
            d =>
              val outside = Seq(s"/admin/rounds/$id/files", s"/admin/rounds/$id/rules").flatMap(outsideHeader(d, _))
              Seq(
                Option.when(outside.nonEmpty)(s"links outside the header: $outside"),
                // Rounds is in the top bar's Pages menu: no link of the page's own to it
                Option.when(d.select("#round-jurors a[href^='/admin/rounds?']").size > 0)("a link to Rounds"),
                Option.when(d.select("#round-header + #round-tab-help a.help-link").size != 1)("the help line"),
                // the job's hold said by the header's state
                Option.when(d.getElementById("round-jurors-hold") != null)("the hold's own line")
              )
          }
          val problems =
            if (account == c.organizer)
              Option.when(shown != Left(FORBIDDEN))(s"$where: the organizer gets $shown").toSeq
            else shown.fold(code => Seq(s"$where: refused ($code)"), _._2.map(p => s"$where: $p"))
          (phase, account, shown.map(_._1.startStop).toOption, problems)
        }
        (seen.flatMap(_._4) must beEmpty) and
          (seen.collect { case (phase, a, Some(flow.Availability.Offered), _) if a == c.admin => phase }.toSet must_==
            (Phase.givenOut ++ Phase.held))
      }
    }
  }

  "the pages of a tab: a preview [design D, step 3, part 2; Disqualified files a tab since step 4, part 2, a list's lines since part 3; Round info File rules since step 5, Edit source and filters its Which files since step 5, part 2]" should {

    "show the round's header as RoundHeader has it with no origin, so no button, the page's name as its title and h2, no link of the page's own to a tab's page, no heading level skipped, no id twice; for a round of every phase, for an admin and an organizer" in {
      readApp { app =>
        val f = fixture
        val c = f.c
        val messages = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
        val accounts = Seq(c.admin, c.organizer)
        val seen = for {
          phase <- Phase.all
          round = f.rounds(phase)
          id = round.getId
          job = f.previews(id)
          // page, address; a preview belongs to Matching files, opened without an origin (final fix wave, minor 2) or
          // from the review page, where its Back goes
          (page, path) <- Seq(
            "preview" -> s"/admin/rounds/$id/source/preview/$job",
            "preview from review" -> s"/admin/rounds/$id/source/preview/$job?from=review")
          account <- accounts
        } yield {
          val where = s"$page, ${phase.id}, ${account.email}"
          val nameKey = "round.source.preview.title"
          val shown = pageShown(app, c, account, round, path, flow.MenuTab.Files, "", Some(nameKey)) { d =>
            // the page's own links: outside the header and outside any nav (the top bar, the bar of rounds)
            val own = d.select("a[href]").asScala.toSeq
              .filterNot(a => a.parents.asScala.exists(p => p.id == "round-header" || p.tagName == "nav"))
            // the tabs' pages, linked by the header only: a preview keeps its Back
            val toTabs = own.filter { a =>
              val path = a.attr("href").takeWhile(ch => ch != '?' && ch != '#')
              // the source line links Matching files on purpose (design D, step 4, task 7: its lines tab where the source
              // has lines), as the links to the Disqualified tab
              (path == s"/admin/rounds/$id/files" && toFilesPage(a.attr("href"), id) && !a.id.startsWith(
                "round-source-preview-back") &&
                !a.hasClass("round-source-link") &&
                a.id != "round-source-edit-cancel") ||
                path == s"/roundstat/$id" ||
                (path == s"/admin/rounds/$id/rules" && !a.attr("href").contains("#"))
            }.map(a => Option(a.id).filter(_.nonEmpty).getOrElse(a.outerHtml.take(80)))
            Seq(
              Option.when(d.select("#round-setup-state").size > 0)(
                s"a removed line: ${d.select("#round-setup-state").asScala.map(_.outerHtml.take(80))}"),
              Option.when(toTabs.nonEmpty)(s"links to a tab's page outside the header: $toTabs"),
              // the source line's link, in its source row only (before and after, where the preview is done)
              Option.when(d.select("a.round-source-link").size > 2 ||
                d.select("a.round-source-link").asScala.exists(a =>
                  !a.parents.asScala.exists(_.id == "round-source-preview-source")))(
                s"the source line's link out of its place: ${d.select("a.round-source-link").size}"),
              // its name
              Option.when(!Option(d.getElementById("round-source-preview-title")).exists(h =>
                h.tagName == "h2" && h.text.startsWith(messages(nameKey))))(
                s"the page's h2: ${Option(d.getElementById("round-source-preview-title")).map(_.outerHtml.take(160))}"),
              // what the page keeps: its Back
              Option.when(d.getElementById("round-source-preview-back-link") == null)("no Back")
            )
          }
          (page, phase, account, shown.map(_._1).toOption, shown.fold(_ => Nil, _._2.map(p => s"$where: $p")))
        }
        (seen.flatMap(_._5) must beEmpty) and
          // no origin and so no button on a page of a tab (RoundHeaderViewSpec)
          (seen.collect { case (page, _, _, Some(h), _) if h.origin.nonEmpty => page } must beEmpty) and
          // not by seeing nothing: each page opens for an admin and an organizer somewhere
          foreach(for (page <- Seq("preview", "preview from review"); a <- accounts) yield page -> a) {
            case (page, a) =>
              seen.collect { case (`page`, phase, `a`, Some(_), _) => phase } aka s"$page, ${a.email}" must not(beEmpty)
          }
      }
    }
  }
}

/** [[RoundActionsPagesReadSpec]]'s fixture, and what it and [[RoundActionsPagesSpec]] both read. */
private[header] object RoundActionsPages {

  /** The contest, its round of each phase (as stored once all are made), each round's list version and preview (by the
    * round's id), and the pages the examples load.
    */
  final case class Fixture(c: RoundPhaseFixtures#PhaseContest, rounds: Map[Phase, Round], versions: Map[Long, Long],
      previews: Map[Long, Long], pages: PageLoads)

  /** A page's live Pause/Resume forms: POSTs to the pause endpoint with a submit that is not disabled. */
  def pauseForms(d: Document) =
    d.select("""form[action^="/round/setrounduser"]""").asScala.filter(f =>
      f.attr("method").equalsIgnoreCase("post") &&
        f.select("button[type=submit], input[type=submit]").asScala.exists(b => !b.hasAttr("disabled")))

  def formPath(c: RoundPhaseFixtures#PhaseContest, r: Round, more: String = ""): String =
    s"/admin/rounds/${r.getId}/rules$more"

  /** The header `RoundHeader.load` gives `account` for `round` on a page of `here` named by `from` ("": no origin), as the
    * page's builder passes the user (`RoundHeader.load`'s scaladoc), with Matching files' tab and version: what the page
    * should render (`views.round.RoundHeaderViewSpec` holds the rendering of its values).
    */
  def headerOf(c: RoundPhaseFixtures#PhaseContest, account: User, round: Round, here: flow.MenuTab, from: String,
      tab: Option[String], version: Option[Long])(implicit session: DBSession): Option[RoundHeader] =
    // the user as a session in the contest has them (RoundPhaseFixtures.sessionOf), with a series grant's derived role
    RoundHeader.load(Round.findById(round.getId).get,
      Secured.withDerivedRoles(Secured.withSeries(User.findById(account.getId).get, Some(c.id.toString))), here,
      RoundOrigin.parse(Some(from)), RoundsFilter.Default).map(h =>
      if (h.origin.contains(RoundOrigin.Review))
        h.copy(tab = tab, version = version.filter(_ => tab.contains(RoundReviewController.LinesTab)))
      else h)

  /** The header's markup with its CSRF tokens' values left out: each render has its own. */
  private def markup(e: Element): String = {
    val copy = e.clone()
    copy.select("input[name=csrfToken]").removeAttr("value")
    copy.outerHtml
  }

  /** Whether the page passes the header its values: its `#round-header` is the rendering of [[headerOf]]'s header. */
  def wired(app: Application, d: Document, header: RoundHeader): Option[String] = {
    val messages = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
    val expected = Jsoup.parse(views.html.round.menu(header)(messages, FakeRequest("GET", "/").withCSRFToken).body)
      .getElementById("round-header")
    val shown = Option(d.getElementById("round-header"))
    Option.when(!shown.map(markup).contains(markup(expected)))(
      s"the header is not RoundHeader's: ${shown.map(_.outerHtml.take(600))}")
  }
}
