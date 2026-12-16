package controllers
package round.files

import db.scalikejdbc._
import flow.Phase
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.libs.json.Json
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.series.{ContestSeries, SeriesAdmins}
import testkit.{AppDbSpec, RoundPhaseFixtures}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Matching files' lines tab, `…/files?tab=lines` (design D, step 4, part 3; docs/plans/2026-12-05-matching-files.md,
  * task 6): a file list's lines (or a Commons category's files) as the retired page `/admin/rounds/source/{id}` showed
  * them, inside the page (its header, its head, its tabs). Without `version` the round's current version (the one it
  * shows while a newer Commons category reading is not done); with `version` any list version of this round, a preview's
  * proposed one too (for everyone who may open the page, a staff member who judges the open round included: the
  * maintainer, 2026-12-08; its preview stays hidden from them). Who opens it: the page's check first (as for
  * every tab), then the version's 404s. The old address answers a redirect after the old page's own check, a 404 exactly
  * where the old page gave one. The examples of the old page's specs that are about the page itself are here or at the
  * tab in their own specs (`RoundSourceCheckSpec`, `RoundSourceReasonsSpec`, `CommonsCategorySourceSpec`,
  * `RoundListCsvSpec`, `RoundSourcePreviewSpec`, `RoundUploadDatesSpec`).
  */
class RoundFilesLinesSpec extends AppDbSpec with RoundPhaseFixtures {

  // ---------------------------------------------------------------------------------------------------------------
  // The accounts of a phase contest, as RoundFilesPageSpec makes them.

  private final case class Who(name: String, user: Option[User], current: Option[Long])

  private final case class Accounts(admin: Who, root: Who, organizer: Who, juror: Who, adminJuror: Who, seriesAdmin: Who,
      seriesOrganizer: Who, otherAdmin: Who, inactive: Who, signedOut: Who, other: PhaseContest) {
    def all: Seq[Who]   = Seq(admin, root, organizer, juror, adminJuror, seriesAdmin, seriesOrganizer, otherAdmin, inactive, signedOut)
    def staff: Set[Who] = Set(admin, root, organizer, adminJuror, seriesAdmin, seriesOrganizer)
  }

  private def accounts(c: PhaseContest): Accounts = {
    val other  = phaseContest("WLE", "Nepal")
    val series = ContestSeries.createSeriesTx("Ukraine", Some("wlm"), Some("Ukraine"), None, c.root.getId).toOption.get
    require(ContestSeries.setSeries(c.id, Some(series), c.root.getId, None).isRight, "the contest in the series")
    def grantee(account: String) =
      User.create(User(s"$account@example.com", s"$account@example.com", None, Set(User.ORG_COM_ROLES.head), Some("hash"), c.contest.id))
    def granted(account: String, fromYear: Int) = {
      val u = grantee(account)
      require(SeriesAdmins.grant(c.root, series, u.getId, Some(fromYear), None).isRight, s"the grant from $fromYear")
      UserContestJdbc.delete(u.getId, c.id)
      u
    }
    val seriesAdmin     = granted("series-admin", c.contest.year)
    val seriesOrganizer = granted("series-organizer", c.contest.year + 1)
    val former          = User.create(User("former-admin@example.com", "former-admin@example.com", None, Set(User.ADMIN_ROLE), Some("hash"), c.contest.id))
    UserContestJdbc.updateRole(former.getId, c.id, User.NO_ROLE)
    def in(name: String, u: User) = Who(name, Some(u), Some(c.id))
    Accounts(in("admin", c.admin), in("root", c.root), in("organizer", c.organizer), in("juror", c.jurors.head),
      in("admin-juror", c.adminJuror), in("series-admin", seriesAdmin), in("series-organizer", seriesOrganizer),
      Who("other-admin", Some(other.admin), Some(other.id)), in("inactive", former), Who("signed-out", None, None), other)
  }

  private def signed(who: Who, base: FakeRequest[play.api.mvc.AnyContentAsEmpty.type]) =
    who.user.fold(base)(u => base.withSession((Seq(Secured.UserName -> u.email) ++
      who.current.map(Secured.CurrentContestId -> _.toString)): _*)).withCSRFToken

  private def get(app: Application, who: Who, path: String): Future[Result] = route(app, signed(who, FakeRequest(GET, path))).get

  private def doc(app: Application, who: Who, path: String): Document = Jsoup.parse(contentAsString(get(app, who, path)))

  /** What a page answers: "200", "403", "404", "sign-in" (a redirect to the sign-in page), or "303 to …". */
  private def answer(result: Future[Result]): String = status(result) match {
    case SEE_OTHER | FOUND if redirectLocation(result).exists(_.startsWith("/auth")) => "sign-in"
    case SEE_OTHER | FOUND => s"${status(result)} to ${redirectLocation(result).getOrElse("")}"
    case code => code.toString
  }

  private def files(r: Long) = s"/admin/rounds/$r/files"
  private def tab(r: Long) = s"${files(r)}?tab=lines"
  private def tab(r: Long, version: Long) = s"${files(r)}?tab=lines&version=$version"
  private def old(version: Long) = s"/admin/rounds/source/$version"

  // ---------------------------------------------------------------------------------------------------------------
  // A list version written as a round's fill leaves it.

  /** A line of a list version: as submitted, its outcome, and the file it names with that file's disposition and why
    * it is not eligible.
    */
  private final case class L(submitted: String, outcome: String, pageId: Option[Long] = None,
      disposition: Option[String] = None, reason: Option[String] = None)

  /** A version of `r`'s source (`mode`), with `lines`; a proposed one of the source preview `preview`. Written after the
    * round's others: its current source unless it is proposed or another is written after it.
    */
  private def version(c: PhaseContest, r: Round, lines: Seq[L], mode: String = "list", preview: Option[Long] = None): Long =
    DB.autoCommit { implicit s =>
      val id = sql"""INSERT INTO round_source (round_id, contest_id, checked_by, mode, preview_job_id)
        VALUES (${r.getId}, ${c.id}, ${c.admin.getId}, $mode, $preview)""".updateAndReturnGeneratedKey()
      lines.zipWithIndex.foreach { case (l, i) =>
        sql"""INSERT INTO round_source_input (source_id, line_number, submitted, outcome, page_id)
          VALUES ($id, ${i + 1}, ${l.submitted}, ${l.outcome}, ${l.pageId})""".update()
        for (p <- l.pageId; d <- l.disposition) {
          val info = Json.stringify(Json.toJson(Image(p, l.submitted))(services.distribution.RoundSourceSnapshot.imageFormat))
          sql"""INSERT INTO round_source_file (source_id, page_id, checked_title, checked_info, disposition, reason)
            VALUES ($id, $p, ${l.submitted}, $info, $d, ${l.reason})""".update()
        }
      }
      id
    }

  /** Five lines, one of each sub-tab: eligible, not eligible for its size and as a conflict of interest, not found, and
    * an entries export's row not taken (skipped).
    */
  private def five(c: PhaseContest): Seq[L] = Seq(
    L("File:Eligible.jpg", "found", Some(c.id * 1000 + 1), Some("eligible")),
    L("File:Small.jpg", "found", Some(c.id * 1000 + 2), Some("ineligible"), Some("mpx")),
    L("File:Author.jpg", "found", Some(c.id * 1000 + 3), Some("ineligible"), Some("coi")),
    L("File:Missing.jpg", "missing"),
    L("File:Gone.jpg\tfile_id=7\tround_status=dq", "unreadable"))

  private def rows(d: Document): Seq[String] =
    d.select("#round-source-lines tbody tr").asScala.map(_.select("td").get(1).text).toSeq

  private def statements(app: Application, who: Who, path: String): Seq[String] = {
    status(get(app, who, path)) // the first request warms what is cached
    val seen     = scala.collection.mutable.ListBuffer.empty[String]
    val previous = GlobalSettings.queryCompletionListener
    GlobalSettings.queryCompletionListener = (sql, params, ms) => {
      seen.synchronized(seen += (sql + " " + params.mkString("[", ", ", "]"))); previous(sql, params, ms)
    }
    try status(get(app, who, path))
    finally GlobalSettings.queryCompletionListener = previous
    seen.synchronized(seen.toList)
  }

  /** A page of a list's lines: the lines' own read (not the summaries' counts). */
  private def readsLines(s: Seq[String]): Boolean = s.exists(_.contains("round_source_input i LEFT JOIN"))

  private val Filter = Seq("status" -> "active", "type" -> "binary", "order" -> "newest")
  private val qs = "status=active&type=binary&order=newest"

  /** `f`'s result and the lines logged on `security.authz` meanwhile. */
  private def authzLog[T](f: => T): (T, Seq[String]) = {
    val logger   = org.slf4j.LoggerFactory.getLogger("security.authz").asInstanceOf[ch.qos.logback.classic.Logger]
    val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]
    appender.start()
    logger.addAppender(appender)
    try {
      val result = f
      (result, appender.list.asScala.toSeq.map(_.getFormattedMessage))
    } finally logger.detachAppender(appender)
  }

  "the lines tab of Matching files" should {

    "show the round's current list inside the page: the list's name as its h2, the four sub-tabs with their counts, the reasons, each line with its status and reason, the CSV link; the page's header, head and tabs, the lines tab marked; not stored [S7, V124, R6a]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val v = version(c, round, five(c))
        val res = get(app, a.admin, tab(r))
        val d = Jsoup.parse(contentAsString(res))
        val m = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
        def count(show: String) = d.select(s"#round-source-tab-$show").text
        def statuses = d.select("#round-source-lines tbody tr").asScala.map(tr => tr.select("td").get(1).text -> tr.select("td").get(2).text).toMap
        (status(res) === OK) and (header(CACHE_CONTROL, res) must beSome("no-store")) and
          (d.select("#round-source-title").first.tagName === "h2") and
          (d.select("#round-source-title").text must startWith(m("round.source.page.title", views.RoundLabel.of(round)(m)))) and
          (count("all") must endWith("5")) and (count("eligible") must endWith("1")) and (count("ineligible") must endWith("2")) and
          (count("notfound") must endWith("1")) and (count("skipped") must endWith("1")) and
          (d.select("#round-source-tabs [aria-current]").asScala.map(_.id).toSeq === Seq("round-source-tab-all")) and
          (rows(d) === Seq("File:Eligible.jpg", "File:Small.jpg", "File:Author.jpg", "File:Missing.jpg", "File:Gone.jpg (" + m("round.source.given.id", "7") + ")")) and
          (statuses("File:Author.jpg") === m("round.source.status.ineligible.coi")) and
          (statuses("File:Small.jpg") === m("round.source.status.ineligible.mpx")) and
          (d.select("#round-source-reasons").text must contain(m("round.source.reason.coi"))) and
          (d.select("#round-source-report").attr("href") === s"/admin/rounds/source/$v/report") and
          (d.select("#round-source-line-help").size === 1) and
          // inside the page: its header (one h1), its head and its tabs, the lines tab marked; no gallery, no place menu
          (d.select("h1").size === 1) and (d.select("#round-header").size === 1) and (d.select("#round-review-tabs").size === 1) and
          (d.select("#round-review-tabs a").asScala.map(_.id).toSeq ===
            Seq("round-review-tab-in", "round-review-tab-deleted", "round-review-tab-dq", "round-review-tab-lines")) and
          (d.select("#round-review-tabs [aria-current]").asScala.map(_.id).toSeq === Seq("round-review-tab-lines")) and
          (d.select("#round-review-tab-lines").attr("href") === tab(r)) and
          (d.select("#gallery, [data-regions-url]").size === 0) and
          // the header's buttons post the tab
          (d.select("#round-header form input[name=tab]").asScala.map(_.attr("value")).toSet === Set("lines")) and
          // one sub-tab: its lines only; an unknown one: all
          (rows(doc(app, a.admin, s"${tab(r)}&show=ineligible")) === Seq("File:Small.jpg", "File:Author.jpg")) and
          (rows(doc(app, a.admin, s"${tab(r)}&show=nope")).size === 5) and
          (doc(app, a.admin, s"${tab(r)}&show=eligible").select("#round-source-tab-all").text must endWith("5")) and
          // the tab is listed on the page's other tabs too, with no count of its own
          (doc(app, a.admin, files(r)).select("#round-review-tab-lines").attr("href") === tab(r)) and
          (doc(app, a.admin, files(r)).select("#round-review-tab-lines .badge, #round-review-tab-lines .wlx-count").size === 0)
      }
    }

    "name a Commons category's files as such, and show the version a round shows while a newer reading is not done [R6b]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Ready)
        val r = round.getId
        version(c, round, five(c).take(2), mode = services.distribution.RoundSourceSnapshot.CommonsCategory)
        val m = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
        val d = doc(app, a.admin, tab(r))
        (d.select("#round-source-title").text must startWith(m("round.source.page.title.commons_category", views.RoundLabel.of(round)(m)))) and
          (rows(d).size === 2)
      }
    }

    "open an older version and a preview's proposed one by `version`, each with its own lines; the proposed one says so and links back to its preview with the origin it was opened with [question 6]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Stopped)
        val r = round.getId
        val older = version(c, round, five(c).take(2))
        val current = version(c, round, five(c))
        val job = previewJob(c, round)
        val proposed = version(c, round, five(c).drop(3), preview = Some(job))
        val o = doc(app, a.admin, tab(r, older))
        val p = doc(app, a.organizer, s"${tab(r, proposed)}&from=rules&$qs")
        val cur = doc(app, a.admin, tab(r, current))
        (rows(o) === Seq("File:Eligible.jpg", "File:Small.jpg")) and (o.select("#round-source-tab-all").text must endWith("2")) and
          (o.select("#round-source-proposed, #round-source-preview").size === 0) and
          (o.select("#round-source-report").attr("href") === s"/admin/rounds/source/$older/report") and
          // the version named is shown, marked; the tab's link keeps it
          (o.select("#round-review-tabs [aria-current]").asScala.map(_.id).toSeq === Seq("round-review-tab-lines")) and
          (o.select("#round-review-tab-lines").attr("href") === tab(r, older)) and
          (rows(p).size === 2) and (p.select("#round-source-proposed").size === 1) and
          (p.select("#round-source-preview").attr("href") === s"/admin/rounds/$r/source/preview/$job?from=rules&$qs") and
          // named after the page it goes back to (flow rule N2)
          (p.select("#round-source-preview").text === "Back to Preview of a file change") and
          (rows(cur).size === 5) and (cur.select("#round-source-proposed").size === 0) and
          // the header's buttons post the version shown too
          (o.select("#round-header form input[name=version]").asScala.map(_.attr("value")).toSet === Set(older.toString))
      }
    }

    "on a preview's proposed list, link the preview once: its Back to the preview; the head's latest-change line about the same preview says it without its link, and keeps it on the other tabs [task 8, ruling A1]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Stopped)
        val r = round.getId
        version(c, round, five(c))
        val job = previewJob(c, round)
        // done: the round's latest change of source and filters, previewed, not applied
        DB.autoCommit(implicit s => sql"UPDATE job SET status = 'done', finished_at = NOW(3) WHERE id = $job".update())
        val proposed = version(c, round, five(c).take(1), preview = Some(job))
        val preview = s"/admin/rounds/$r/source/preview/$job"
        val onTab = doc(app, a.admin, tab(r, proposed))
        val first = doc(app, a.admin, files(r))
        val older = doc(app, a.admin, tab(r))
        def links(d: Document) = d.select(s"a[href^='$preview']").asScala.map(_.id).toSeq
        (onTab.select("#round-review-source-change").size === 1) and
          (onTab.select("#round-review-source-change").text must contain("not applied")) and
          (links(onTab) === Seq("round-source-preview")) and
          (links(first) === Seq("")) and (first.select("#round-review-source-change a").size === 1) and
          // the round's current list (no preview of its own): the line's link as on the other tabs
          (older.select("#round-review-source-change a").size === 1)
      }
    }

    "keep the preview's origin on the tab's own links while a proposed list is shown, so that Back to the preview keeps it after a sub-tab or a page; not on another version's [review V2]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Stopped)
        val r = round.getId
        val older = version(c, round, (1 to 20).map(i => L(s"File:Missing $i.jpg", "missing")))
        version(c, round, five(c))
        val job = previewJob(c, round)
        val proposed = version(c, round, (1 to 20).map(i => L(s"File:Gone $i.jpg", "missing")), preview = Some(job))
        val opened = doc(app, a.admin, s"${tab(r, proposed)}&show=notfound&from=rules&$qs")
        def own(d: Document) = (d.select("#round-files-lines a[href^='/admin/rounds/']").asScala ++
          d.select("#round-review-tab-lines").asScala ++ d.select("a.page-link[href]").asScala)
          .map(_.attr("href")).toSeq.filter(_.contains("tab=lines"))
        val all = opened.select("#round-source-tab-all").attr("href")
        val page2 = opened.select("a.page-link[href*='page=2']").attr("href")
        val afterAll = doc(app, a.admin, all)
        val afterPage = doc(app, a.admin, page2)
        val notProposed = doc(app, a.admin, s"${tab(r, older)}&from=rules&$qs")
        val back = s"/admin/rounds/$r/source/preview/$job?from=rules&$qs"
        (own(opened) must not(beEmpty)) and forall(own(opened))(u => (u must contain("from=rules")) and (u must contain(qs))) and
          (afterAll.select("#round-source-preview").attr("href") === back) and
          (afterPage.select("#round-source-preview").attr("href") === back) and
          (own(notProposed) must not(beEmpty)) and forall(own(notProposed))(u => u must not(contain("from=")))
      }
    }

    "on another version's tab, link the current version's lines by the source line, text on the current version's; show the head's reasons of the current version on the other tabs only [review V3]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Stopped)
        val r = round.getId
        val older = version(c, round, five(c).take(2))
        val current = version(c, round, five(c))
        def sourceLinks(d: Document) = d.select("#round-review-source a.round-source-link").asScala.map(_.attr("href")).toSeq
        val onOlder = doc(app, a.admin, tab(r, older))
        val onCurrent = doc(app, a.admin, tab(r))
        val onCurrentNamed = doc(app, a.admin, tab(r, current))
        val first = doc(app, a.admin, files(r))
        (sourceLinks(onOlder) === Seq(tab(r))) and (sourceLinks(onCurrent) must beEmpty) and
          (sourceLinks(onCurrentNamed) must beEmpty) and (sourceLinks(first) === Seq(tab(r))) and
          (first.select("#round-review-source-reasons").size === 1) and
          forall(Seq(onOlder, onCurrent, onCurrentNamed))(d => (d.select("#round-review-source-reasons").size === 0) and
            (d.select("#round-source-reasons").size === 1))
      }
    }

    "not store any answer of the lines tab after the page's own check, also the page's 404 for a country the contest has not (CodeRabbit Q1)" in {
      testDbApp { app =>
        // a contest of many countries, its file 1 in Armenia: the place menu's countries
        val c = phaseContest("WLE", "international")
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val prefix = services.imports.ContestCountries.prefixes(c.contest).head
        DB.autoCommit(implicit s => CategoryLinkJdbc.addCountries(Seq((c.id * 1000 + 1) -> (prefix + "Armenia"))))
        val round = roundIn(c, Phase.Stopped)
        val r = round.getId
        version(c, round, five(c))
        val unknown = get(app, admin, s"${tab(r)}&country=Atlantis")
        val other = get(app, admin, s"${files(r)}?country=Atlantis")
        (answer(unknown) === "404") and (header(CACHE_CONTROL, unknown) must beSome("no-store")) and
          // the other tabs as they were
          (status(other) === NOT_FOUND) and (header(CACHE_CONTROL, other) must beNone)
      }
    }

    "make the source line text on an older or a proposed list of a round whose current source has no lines, as for a source without lines on the other tabs (CodeRabbit Q3)" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Stopped)
        val r = round.getId
        val older = version(c, round, five(c))
        version(c, round, Nil, mode = "all")
        val proposed = version(c, round, five(c).take(1), preview = Some(previewJob(c, round)))
        forall(Seq(tab(r, older), tab(r, proposed), files(r))) { path =>
          val d = doc(app, a.admin, path)
          (d.select("#round-review-source").size === 1) and (d.select("#round-review-source a.round-source-link").size === 0)
        }
      }
    }

    "open a proposed and an older list of a round whose current source has no lines, and be the 404 page there without `version`; the tab listed only while one is shown [question 6, addition of 2026-12-05]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Stopped)
        val r = round.getId
        val older = version(c, round, five(c))
        // the source changed since: all the contest's files
        version(c, round, Nil, mode = "all")
        val job = previewJob(c, round)
        val proposed = version(c, round, five(c).take(1), preview = Some(job))
        val first = doc(app, a.admin, files(r))
        (answer(get(app, a.admin, tab(r))) === "404") and
          (first.select("#round-review-tab-lines").size === 0) and
          (answer(get(app, a.admin, tab(r, older))) === "200") and (rows(doc(app, a.admin, tab(r, older))).size === 5) and
          (answer(get(app, a.admin, tab(r, proposed))) === "200") and
          (doc(app, a.admin, tab(r, proposed)).select("#round-review-tab-lines[aria-current]").attr("href") === tab(r, proposed)) and
          // a round with no recorded source at all
          (answer(get(app, a.admin, tab(roundIn(c, Phase.Open).getId))) === "404")
      }
    }

    "answer the page's refusal first, then the version's 404: every kind of account, the current, an older and a proposed version, a proposed one for all the page's staff, a juror of the open round too, with no denial logged (the maintainer, 2026-12-08) [who may see it]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val older = version(c, round, five(c).take(2))
        val current = version(c, round, five(c))
        val job = previewJob(c, round)
        // done: the round's latest change, which the head shows to those who see other jurors' votes (final fix W3)
        DB.autoCommit(implicit s => sql"UPDATE job SET status = 'done', finished_at = NOW(3) WHERE id = $job".update())
        val proposed = version(c, round, five(c).take(1), preview = Some(job))
        val seen = for {
          (kind, path) <- Seq("current" -> tab(r), "current named" -> tab(r, current), "older" -> tab(r, older),
            "proposed" -> tab(r, proposed))
          who <- a.all
        } yield {
          val expected =
            if (who == a.signedOut) "sign-in"
            else if (!a.staff(who)) "403"
            // a proposed list's lines follow the page's own access (the maintainer, 2026-12-08): also for a staff
            // member who judges the open round, who sees only their own votes (its preview stays hidden from them)
            else "200"
          val got = answer(get(app, who, path))
          Option.when(got != expected)(s"${who.name}, $kind: $got, expected $expected")
        }
        // no denial logged for the lines any more
        val (opened, denials) = authzLog(answer(get(app, a.adminJuror, tab(r, proposed))))
        // the admin who judges the open round: the latest change's line as the admin (the maintainer, 2026-12-10; was
        // nothing of the proposed list or its preview); an organizer who judges it: RoundFilesLinesSpec's next example
        val judgingPage = Jsoup.parse(contentAsString(get(app, a.adminJuror, files(r))))
        // the staff who see other jurors' votes get the latest change's line (not vacuous)
        val adminPage = Jsoup.parse(contentAsString(get(app, a.admin, files(r))))
        (seen.flatten must beEmpty) and
          (answer(get(app, a.admin, tab(99999))) === "404") and
          (answer(get(app, a.admin, tab(99999, current))) === "404") and
          (answer(get(app, a.adminJuror, tab(r, 987654321L))) === "404") and
          (opened === "200") and (denials must beEmpty) and
          (adminPage.select("#round-review-source-change").size === 1) and
          (judgingPage.select("#round-review-source-change").outerHtml === adminPage.select("#round-review-source-change").outerHtml)
      }
    }

    "show a proposed list's lines to an organizer who judges the open round without anything of its preview: no Back to the preview, no latest-change line, no link to a preview, no preview's origin on the tab's links, none of the preview's counts; the old address and the CSV too; the preview itself still the 404, its apply refused (the maintainer, 2026-12-08); to an admin who judges it as to the admin (2026-12-10)" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        version(c, round, five(c))
        val job = previewJob(c, round)
        // done: the round's latest change, which the head shows to those who see other jurors' votes
        DB.autoCommit(implicit s => sql"UPDATE job SET status = 'done', finished_at = NOW(3) WHERE id = $job".update())
        val proposed = version(c, round, five(c).take(2), preview = Some(job))
        // an organizer who is a juror of the open round (the fixture's admin who is one is answered as the admin, 2026-12-10)
        val orgJuror = User.create(User("organizer-juror@example.com", "organizer-juror@example.com", None,
          Set(User.ORG_COM_ROLES.head), Some("hash"), c.contest.id))
        round.addUsers(Seq(RoundUser(r, orgJuror.getId, "jury", active = true)))
        val judging = Seq(Who("organizer-juror", Some(orgJuror), Some(c.id)))
        val m = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
        val previewWords = Seq("round.source.preview.tab.voted", "round.source.preview.tab.unvoted",
          "round.source.preview.counts.after.kept", "round.source.preview.counts.after.disqualified").map(m(_))
        def jobs = DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM job".map(_.long(1)).single().getOrElse(0L))
        val opened = judging.map { who =>
          val res = get(app, who, s"${tab(r, proposed)}&from=rules&$qs")
          (who, res, contentAsString(res))
        }
        def own(d: Document) = (d.select("#round-files-lines a[href^='/admin/rounds/']").asScala ++
          d.select("#round-review-tab-lines").asScala ++ d.select("a.page-link[href]").asScala)
          .map(_.attr("href")).toSeq.filter(_.contains("tab=lines"))
        val before = jobs
        val applied: Seq[Future[Result]] = judging.map(who => route(app, FakeRequest(POST, s"/admin/rounds/$r/source/apply/$job")
          .withFormUrlEncodedBody("reason" -> "a change", "voted" -> "keep")
          .withSession(Secured.UserName -> who.user.get.email, Secured.CurrentContestId -> c.id.toString).withCSRFToken).get)
        // the admin who sees other jurors' votes: the Back link, as before (not vacuous)
        val admin = doc(app, a.admin, s"${tab(r, proposed)}&from=rules&$qs")
        val adminJudging = doc(app, a.adminJuror, s"${tab(r, proposed)}&from=rules&$qs")
        forall(opened) { case (who, res, html) =>
          val d = Jsoup.parse(html)
          (s"${who.name}: ${status(res)}" === s"${who.name}: 200") and (rows(d) === Seq("File:Eligible.jpg", "File:Small.jpg")) and
            (d.select("#round-source-proposed").size === 1) and (d.select("#round-source-preview").size === 0) and
            (d.select("#round-review-source-change, #round-review-source-newer").size === 0) and
            (d.select("[id^=round-source-preview], [id^=round-source-apply]").size === 0) and
            (html must not(contain("/source/preview/"))) and (html must not(contain("/source/apply/"))) and
            (own(d) must not(beEmpty)) and forall(own(d))(u => (u must not(contain("from="))) and (u must contain(qs))) and
            forall(previewWords)(w => html must not(contain(w))) and
            // the old address and the CSV
            (answer(get(app, who, old(proposed))) === s"303 to ${tab(r, proposed)}") and
            (status(get(app, who, s"/admin/rounds/source/$proposed/report")) === OK) and
            // the preview itself: still the 404
            (answer(get(app, who, s"/admin/rounds/$r/source/preview/$job")) === "404")
        } and
          forall(applied)(res => status(res) must beOneOf(FORBIDDEN, NOT_FOUND)) and (jobs === before) and
          (admin.select("#round-source-preview").attr("href") === s"/admin/rounds/$r/source/preview/$job?from=rules&$qs") and
          (adminJudging.select("#round-source-preview").attr("href") === admin.select("#round-source-preview").attr("href"))
      }
    }

    "be the 404 page for a version of another round of the contest, of another contest, a number that is no version, a version that has no lines (another source), for root too [who may see it]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Stopped)
        val r = round.getId
        version(c, round, five(c))
        val otherRound = roundIn(c, Phase.Stopped)
        val ofOtherRound = version(c, otherRound, five(c))
        val ofOtherContest = version(a.other, roundIn(a.other, Phase.Stopped), five(a.other))
        val all = DB.autoCommit(implicit s => sql"""INSERT INTO round_source (round_id, contest_id, checked_by, mode)
          VALUES ($r, ${c.id}, ${c.admin.getId}, 'all')""".updateAndReturnGeneratedKey())
        val versions = Seq(ofOtherRound, ofOtherContest, 987654321L, all)
        val seen = for (who <- Seq(a.admin, a.root, a.organizer); v <- versions) yield
          Option.when(answer(get(app, who, tab(r, v))) != "404")(s"${who.name}, version $v: ${answer(get(app, who, tab(r, v)))}")
        (seen.flatten must beEmpty) and
          // not by refusing everything: the other round's version opens on its own round
          (answer(get(app, a.admin, tab(otherRound.getId, ofOtherRound))) === "200")
      }
    }

    "show a list still being looked up as being looked up, and leave the In-the-round tab as it was: open, its gallery, no line of the list read [Review Focus 5]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Ready)
        val r = round.getId
        version(c, round, five(c).take(1) ++ Seq(L("File:Later.jpg", "pending"), L("File:Later 2.jpg", "pending")))
        val d = doc(app, a.admin, tab(r))
        val first = get(app, a.admin, files(r))
        val firstDoc = Jsoup.parse(contentAsString(first))
        // a Commons category not read yet: no line to show; the first tab as it was
        val unread = roundIn(c, Phase.Ready)
        version(c, unread, Nil, mode = services.distribution.RoundSourceSnapshot.CommonsCategory)
        (d.select("#round-source-pending").text must contain("2")) and (rows(d).size === 3) and
          (status(first) === OK) and (firstDoc.select("#gallery img[data-pageId]").size === 8) and
          (readsLines(statements(app, a.admin, files(r))) must beFalse) and
          (answer(get(app, a.admin, tab(unread.getId))) === "404") and
          (status(get(app, a.admin, files(unread.getId))) === OK) and
          (doc(app, a.admin, files(unread.getId)).select("#round-review-tab-lines").size === 0)
      }
    }

    "page the lines as the old page did, its page clamped to the list's, each pager link with the tab, the version, the sub-tab and the filter [Review Focus 6]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Stopped)
        val r = round.getId
        val v = version(c, round, (1 to 40).map(i => L(s"File:Missing $i.jpg", "missing")))
        def numbers(path: String) = doc(app, a.admin, path).select("#round-source-lines tbody tr").asScala.map(_.select("td").first.text.toInt).toSeq
        val base = s"${tab(r, v)}&show=notfound&$qs"
        val pager = doc(app, a.admin, s"$base&page=2").select("a.page-link[href]").asScala.filterNot(_.parents.asScala.exists(_.id == "round-stat-rounds")).map(_.attr("href")).toSeq
          .filter(_.startsWith(files(r)))
        (numbers(s"$base&page=2") === (16 to 30)) and (numbers(s"$base&page=99") === (31 to 40)) and
          (numbers(s"$base&page=0") === (1 to 15)) and (numbers(s"$base&page=-3") === (1 to 15)) and
          (pager must not(beEmpty)) and
          forall(pager)(u => (u must contain("tab=lines")) and (u must contain(s"version=$v")) and (u must contain("show=notfound")) and
            (u must contain(qs))) and
          (pager.exists(_.contains("page=3")) must beTrue)
      }
    }

    "carry the Rounds page's filter, the tab, the version named and the sub-tab on every address of the tab; never the old address [the filter through the page]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val older = version(c, round, five(c))
        version(c, round, five(c).take(2))
        val d = doc(app, a.admin, s"${tab(r, older)}&show=ineligible&$qs")
        val links = d.select("#round-files-lines a[href]").asScala.map(_.attr("href")).toSeq
        // the tab's own addresses and its link in the page's tabs (the source line in the head links the round's current
        // version, without one)
        val toTab = d.select("#round-files-lines a[href], #round-review-tabs a[href]").asScala.map(_.attr("href")).toSeq
          .filter(_.contains("tab=lines"))
        val forms = d.select("#round-header form").asScala.toSeq
        def hidden(f: org.jsoup.nodes.Element, name: String) = Option(f.selectFirst(s"input[type=hidden][name=$name]")).map(_.attr("value"))
        (d.select("#round-source-tab-eligible").attr("href") === s"${files(r)}?tab=lines&version=$older&show=eligible&$qs") and
          (d.select("#round-source-tab-all").attr("href") === s"${files(r)}?tab=lines&version=$older&$qs") and
          (d.select("#round-source-report").attr("href") === s"/admin/rounds/source/$older/report?$qs") and
          (toTab must not(beEmpty)) and forall(toTab)(u => (u must contain(s"version=$older")) and (u must contain(qs))) and
          forall(links.filter(_.startsWith(files(r))))(u => u must contain(qs)) and
          (forms must not(beEmpty)) and
          forall(forms)(f => (hidden(f, "status") must beSome("active")) and (hidden(f, "tab") must beSome("lines")) and
            (hidden(f, "version") must beSome(older.toString))) and
          (contentAsString(get(app, a.admin, s"${tab(r, older)}&$qs")) must not(beMatching("""(?s).*/admin/rounds/source/\d+(?!\d|/report).*""")))
      }
    }

    "read the lines only for its own tab, and no gallery for it; the statements per GET printed for the report [each tab reads its own data]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val v = version(c, round, five(c))
        def gallery(s: Seq[String]) = s.count(q => q.contains("ri.status = ?") && q.contains("[" + r))
        val inAdmin    = statements(app, a.admin, files(r))
        val inOrg      = statements(app, a.organizer, files(r))
        val linesAdmin = statements(app, a.admin, tab(r))
        val linesOrg   = statements(app, a.organizer, tab(r))
        val oldAdmin   = statements(app, a.admin, old(v))
        val oldOrg     = statements(app, a.organizer, old(v))
        println(s"statements per GET: tab=in admin ${inAdmin.size}, organizer ${inOrg.size}; tab=lines admin ${linesAdmin.size}, " +
          s"organizer ${linesOrg.size}; /admin/rounds/source/{id} admin ${oldAdmin.size}, organizer ${oldOrg.size}")
        (readsLines(inAdmin) must beFalse) and (readsLines(inOrg) must beFalse) and
          (readsLines(linesAdmin) must beTrue) and (readsLines(linesOrg) must beTrue) and
          (gallery(linesAdmin) === 0) and (gallery(linesOrg) === 0) and (gallery(inAdmin) must beGreaterThan(0))
      }
    }
  }

  "the old address of a list's lines, /admin/rounds/source/{id}" should {

    "answer a redirect to the tab with the version, the sub-tab, the page and the Rounds page's filter, nothing else, for a current, an older and a proposed version [Review Focus 1]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Stopped)
        val r = round.getId
        val older = version(c, round, five(c))
        val current = version(c, round, five(c))
        val proposed = version(c, round, five(c), preview = Some(previewJob(c, round)))
        def to(path: String) = answer(get(app, a.admin, path))
        forall(Seq(older, current, proposed)) { v =>
          (to(s"${old(v)}?show=ineligible&page=2&status=active") === s"303 to ${files(r)}?tab=lines&page=2&version=$v&show=ineligible&status=active") and
            (to(old(v)) === s"303 to ${files(r)}?tab=lines&version=$v") and
            // an unknown sub-tab, the origin and anything else dropped
            (to(s"${old(v)}?show=nope&from=rules&foo=bar&type=rated") === s"303 to ${files(r)}?tab=lines&version=$v&type=rated")
        } and
          // where it leads opens
          (status(get(app, a.admin, s"${files(r)}?tab=lines&page=2&version=$older&show=ineligible&status=active")) === OK) and
          (to(old(987654321L)) === "404") and
          // not stored, as the old page was: its redirect and its 404 (review V4)
          (header(CACHE_CONTROL, get(app, a.admin, old(older))) must beSome("no-store")) and
          (header(CACHE_CONTROL, get(app, a.admin, old(987654321L))) must beSome("no-store")) and
          // the tab's own 404s too: a version of no list, a round with no lines
          (header(CACHE_CONTROL, get(app, a.admin, tab(r, 987654321L))) must beSome("no-store")) and
          (header(CACHE_CONTROL, get(app, a.admin, tab(roundIn(c, Phase.Open).getId))) must beSome("no-store"))
      }
    }

    "refuse exactly where the old page refused: a 404 for a juror and another contest's admin, a 403 for an inactive membership, the sign-in page signed out; a proposed list for all the page's staff, a juror of the open round too (the maintainer, 2026-12-08) [Review Focus 1]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val older = version(c, round, five(c).take(2))
        val current = version(c, round, five(c))
        val proposed = version(c, round, five(c).take(1), preview = Some(previewJob(c, round)))
        val seen = for {
          (kind, v) <- Seq("current" -> current, "older" -> older, "proposed" -> proposed)
          who <- a.all
        } yield {
          val path = s"${old(v)}?show=ineligible&page=2&status=active"
          val expected =
            if (who == a.signedOut) "sign-in"
            else if (who == a.inactive) "403"
            else if (who == a.juror || who == a.otherAdmin) "404"
            else s"303 to ${files(r)}?tab=lines&page=2&version=$v&show=ineligible&status=active"
          val got = answer(get(app, who, path))
          Option.when(got != expected)(s"${who.name}, $kind: $got, expected $expected")
        }
        seen.flatten must beEmpty
      }
    }
  }

  "the header's buttons on a preview's proposed list" should {

    "post the tab and the version named there too, so that Start and Stop land back on the proposed list with the filter: an admin's Stop, and the Start of an admin who judges the round, who still sees the list after it (the maintainer, 2026-12-08; final fix W2's first tab gone)" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val stopped = roundIn(c, Phase.Stopped)
        val r = stopped.getId
        val current = version(c, stopped, five(c))
        val proposed = version(c, stopped, five(c).take(1), preview = Some(previewJob(c, stopped)))
        /** The header's Start or Stop form on `path` for `who`, posted with its own fields; its landing. */
        def press(who: Who, path: String): (Map[String, String], Future[Result]) = {
          val d = doc(app, who, path)
          val form = d.selectFirst("#round-header-start-stop form")
          val fields = form.select("input[type=hidden]").asScala.map(i => i.attr("name") -> i.attr("value")).toMap
          val res = route(app, FakeRequest(POST, form.attr("action")).withFormUrlEncodedBody(fields.toSeq: _*)
            .withSession(Secured.UserName -> who.user.get.email, Secured.CurrentContestId -> c.id.toString).withCSRFToken).get
          (fields, res)
        }
        // an admin who is a juror of the round: Start opens it, and the proposed list stays theirs to see
        val (startFields, started) = press(a.adminJuror, s"${tab(r, proposed)}&$qs")
        val startedAt = redirectLocation(started).getOrElse("")
        status(started)
        val landed = get(app, a.adminJuror, startedAt)
        val openedByStart = Round.findById(r).exists(_.active)
        val landedDoc = Jsoup.parse(contentAsString(landed))
        // Stop pressed on the proposed list by its admin
        val (stopFields, stoppedRes) = press(a.admin, s"${tab(r, proposed)}&$qs")
        status(stoppedRes)
        // on the current version's tab: the tab again, as before
        val (currentFields, onCurrent) = press(a.admin, s"${tab(r, current)}&$qs")
        (startFields.get("tab") must beSome("lines")) and (startFields.get("version") must beSome(proposed.toString)) and
          (startFields.get("from") must beSome("review")) and
          (startedAt === s"${tab(r, proposed)}&$qs") and (status(landed) === OK) and openedByStart and
          (landedDoc.select("#round-header-state").text === "Active") and (rows(landedDoc) === Seq("File:Eligible.jpg")) and
          (stopFields.get("tab") must beSome("lines")) and (stopFields.get("version") must beSome(proposed.toString)) and
          (redirectLocation(stoppedRes) must beSome(s"${tab(r, proposed)}&$qs")) and
          (currentFields.get("tab") must beSome("lines")) and (currentFields.get("version") must beSome(current.toString)) and
          (redirectLocation(onCurrent) must beSome(s"${tab(r, current)}&$qs"))
      }
    }
  }

  "the header's buttons on the lines tab [Review Focus 4]" should {

    "post the tab and the version shown, and land back on it with the filter; a version that is no number ignored" in {
      testDbApp { app =>
        val c = phaseContest()
        val q = Seq("status" -> "active", "type" -> "rated")
        def press(round: Round, fields: (String, String)*) =
          route(app, FakeRequest(POST, "/admin/setround").withFormUrlEncodedBody((Seq("currentId" -> round.getId.toString,
            "setActive" -> "false") ++ fields ++ q): _*).withSession(Secured.UserName -> c.admin.email,
            Secured.CurrentContestId -> c.id.toString).withCSRFToken).get
        val first = roundIn(c, Phase.Open)
        val v = version(c, first, five(c))
        val withVersion = press(first, "from" -> "review", "tab" -> "lines", "version" -> v.toString)
        val second = roundIn(c, Phase.Open)
        version(c, second, five(c))
        val without = press(second, "from" -> "review", "tab" -> "lines")
        Round.setActive(second.getId, active = true)
        val crafted = press(second, "from" -> "review", "tab" -> "lines", "version" -> "//evil.example")
        Round.setActive(second.getId, active = true)
        val fromStat = press(second, "from" -> "stat", "tab" -> "lines", "version" -> v.toString)
        (redirectLocation(withVersion) must beSome(s"${tab(first.getId, v)}&status=active&type=rated")) and
          (Round.findById(first.getId).map(_.active) must beSome(false)) and
          (redirectLocation(without) must beSome(s"${tab(second.getId)}&status=active&type=rated")) and
          (redirectLocation(crafted) must beSome(s"${tab(second.getId)}&status=active&type=rated")) and
          (redirectLocation(fromStat) must beSome(s"/roundstat/${second.getId}?status=active&type=rated")) and
          // where they land opens, the round now stopped
          (status(get(app, Who("admin", Some(c.admin), Some(c.id)), redirectLocation(withVersion).get)) === OK)
      }
    }
  }
}
