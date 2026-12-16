package controllers
package round.files

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.series.{ContestSeries, SeriesAdmins}
import testkit.{AppDbSpec, RoundFormSource, RoundPhaseFixtures}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A round's "Matching files" at `/admin/rounds/{id}/files` (design D, step 4, part 1; docs/plans/2026-12-05-matching-files.md,
  * tasks 2 and 3): its tabs of files chosen by `tab` (`in`, `deleted`, `dq`), its place menu's JSON and its large view
  * under the same address, for the same accounts as before (the round's contest's admins and organizers, root, series
  * grants with their derived roles; a juror of the round, another contest's admin and an inactive membership refused,
  * the signed out sent to sign in, a missing round 404); `status` there is the Rounds page's filter's, never a tab; the
  * old review addresses answer a redirect to their place on the page, after the page's own authorization. Every address
  * the page renders that leads to a page of the round carries the Rounds page's whole filter (task 3); the exceptions
  * are none of the round's pages: the contest's Import and Authors pages, Commons, help, the navbar's other pages. A
  * list's lines are the page's lines tab since part 3 (`RoundFilesLinesSpec`), collected here too.
  * Not collected, since the fixtures never render them: the links to a change's preview (a source change previewed or
  * applied: its jobs here run inline and leave no change to show) and the job status's way on (`data-done-url`: shown
  * only while a job runs). Both are built with the page's filter (`RoundOrigin.link`, `statsAfter` with `addTo`).
  */
class RoundFilesPageSpec extends AppDbSpec with RoundPhaseFixtures {

  /** An account as a request has it: signed in as `user` (None: signed out), the session's contest `current`. */
  private final case class Who(name: String, user: Option[User], current: Option[Long])

  private final case class Accounts(admin: Who, root: Who, organizer: Who, juror: Who, adminJuror: Who, seriesAdmin: Who,
      seriesOrganizer: Who, otherAdmin: Who, inactive: Who, signedOut: Who) {
    def all: Seq[Who]     = Seq(admin, root, organizer, juror, adminJuror, seriesAdmin, seriesOrganizer, otherAdmin, inactive, signedOut)
    def staff: Set[Who]   = Set(admin, root, organizer, adminJuror, seriesAdmin, seriesOrganizer)
  }

  /** The accounts of `c`'s rounds, as `RoundMenuParitySpec` makes them: its admin, root, its organizer, a juror of its
    * rounds given out, the admin who judges them; a series admin whose grant reaches `c` as its admin, and one reaching
    * it as its organizer (neither with a row of `c`'s members); another contest's admin; a former admin of `c` whose
    * membership is inactive; and the signed out.
    */
  private def accounts(c: PhaseContest): Accounts = {
    val other  = phaseContest("WLE", "Nepal")
    val series = ContestSeries.createSeriesTx("Ukraine", Some("wlm"), Some("Ukraine"), None, c.root.getId).toOption.get
    require(ContestSeries.setSeries(c.id, Some(series), c.root.getId, None).isRight, "the contest in the series")
    def member(account: String, role: String) =
      User.create(User(s"$account@example.com", s"$account@example.com", None, Set(role), Some("hash"), c.contest.id))
    def granted(account: String, fromYear: Int) = {
      val u = member(account, User.ORG_COM_ROLES.head)
      require(SeriesAdmins.grant(c.root, series, u.getId, Some(fromYear), None).isRight, s"the grant from $fromYear")
      UserContestJdbc.delete(u.getId, c.id)
      u
    }
    val seriesAdmin     = granted("series-admin", c.contest.year)
    val seriesOrganizer = granted("series-organizer", c.contest.year + 1)
    val former          = member("former-admin", User.ADMIN_ROLE)
    UserContestJdbc.updateRole(former.getId, c.id, User.NO_ROLE)
    def in(name: String, u: User) = Who(name, Some(u), Some(c.id))
    Accounts(in("admin", c.admin), in("root", c.root), in("organizer", c.organizer), in("juror", c.jurors.head),
      in("admin-juror", c.adminJuror), in("series-admin", seriesAdmin), in("series-organizer", seriesOrganizer),
      Who("other-admin", Some(other.admin), Some(other.id)), in("inactive", former), Who("signed-out", None, None))
  }

  private def signed(who: Who, base: FakeRequest[play.api.mvc.AnyContentAsEmpty.type]) =
    who.user.fold(base)(u => base.withSession((Seq(Secured.UserName -> u.email) ++
      who.current.map(Secured.CurrentContestId -> _.toString)): _*)).withCSRFToken

  private def get(app: Application, who: Who, path: String): Future[Result] = route(app, signed(who, FakeRequest(GET, path))).get

  /** A script's request (the place menu's), as region-menu.js sends it. */
  private def script(app: Application, who: Who, path: String): Future[Result] =
    route(app, signed(who, FakeRequest(GET, path).withHeaders("X-Requested-With" -> "XMLHttpRequest"))).get

  /** What a page answers: "200", "403", "404", "401", "sign-in" (a redirect to the sign-in page), or "303 to …". */
  private def answer(result: Future[Result]): String = status(result) match {
    case SEE_OTHER | FOUND if redirectLocation(result).exists(_.startsWith("/auth")) => "sign-in"
    case SEE_OTHER | FOUND => s"${status(result)} to ${redirectLocation(result).getOrElse("")}"
    case code => code.toString
  }

  /** What the page refuses each account that may not open it: as the review page did. */
  private def refusal(who: Who, a: Accounts, json: Boolean = false): String =
    if (who == a.signedOut) (if (json) "401" else "sign-in") else "403"

  private def files(r: Long) = s"/admin/rounds/$r/files"

  "Matching files at …/files" should {

    "open for each tab, its place menu's JSON and its large view, to those who opened the review page, and be refused to the others as before [Review Focus 1]" in {
      testDbApp { app =>
        val c    = phaseContest()
        val a    = accounts(c)
        val r    = roundIn(c, Phase.Open).getId
        val file = c.id * 1000 + 1
        val seen = for (who <- a.all) yield {
          val expected     = if (a.staff(who)) "200" else refusal(who, a)
          val expectedJson = if (a.staff(who)) "200" else refusal(who, a, json = true)
          val got = RoundReviewController.Tabs.map(t => s"tab $t" -> answer(get(app, who, s"${files(r)}?tab=$t"))) ++ Seq(
            "default tab" -> answer(get(app, who, files(r))),
            "large view" -> answer(get(app, who, s"${files(r)}/file/$file?tab=in")),
            "regions" -> answer(script(app, who, s"${files(r)}/regions?tab=deleted")))
          got.collect { case (what, ans) if ans != (if (what == "regions") expectedJson else expected) =>
            s"${who.name}: $what answers $ans" }
        }
        (seen.flatten must beEmpty) and
          (RoundReviewController.Tabs === Seq("in", "deleted", "dq")) and
          // not by seeing nothing: the page as the review page was, its tiles and its tabs
          (contentAsString(get(app, a.organizer, files(r))) must contain("id=\"round-review-tab-deleted\""))
      }
    }

    "be 404 for a missing round and for a tab it does not have" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val r = roundIn(c, Phase.Ready).getId
        (answer(get(app, a.admin, files(99999))) === "404") and
          (answer(get(app, a.admin, s"${files(99999)}/file/1")) === "404") and
          (answer(script(app, a.admin, s"${files(99999)}/regions")) === "404") and
          (answer(get(app, a.admin, s"${files(r)}?tab=nope")) === "404") and
          // the lines tab of a round whose source has no lines (part 3; RoundFilesLinesSpec)
          (answer(get(app, a.admin, s"${files(r)}?tab=lines")) === "404") and
          (answer(get(app, a.admin, s"${files(r)}/file/${c.id * 1000 + 1}?tab=lines")) === "404") and
          (answer(script(app, a.admin, s"${files(r)}/regions?tab=lines")) === "404") and
          (answer(get(app, a.admin, s"${files(r)}/file/${c.id * 1000 + 1}?tab=nope")) === "404") and
          (answer(script(app, a.admin, s"${files(r)}/regions?tab=nope")) === "404")
      }
    }

    "read `status` as the Rounds page's filter, never as a tab: …/files?status=dq is the first tab, the filter at its default [Review Focus 2]" in {
      testDbApp { app =>
        val c   = phaseContest()
        val a   = accounts(c)
        val r   = roundIn(c, Phase.Ready).getId
        val res = get(app, a.admin, s"${files(r)}?status=dq")
        val doc = Jsoup.parse(contentAsString(res))
        // the filter at its default: no address of the round on the page carries a filter value, `dq` or another
        val filtered = addresses(contentAsString(res)).filter(ofRound(_, r, Set.empty)).distinct
          .filter(u => paramsOf(u).exists { case (k, _) => FilterQuery.map(_._1).contains(k) })
        (status(res) === OK) and (filtered must beEmpty) and
          (addresses(contentAsString(res)).count(ofRound(_, r, Set.empty)) must beGreaterThan(3)) and
          (doc.select("#round-review-tabs [aria-current]").asScala.map(_.id).toSeq === Seq("round-review-tab-in")) and
          // its files are the In tab's
          (doc.select("#gallery img[data-pageId]").size === 8) and
          // the Rounds page's Status of the page carried to the header's tabs, a value it has
          (Jsoup.parse(contentAsString(get(app, a.admin, s"${files(r)}?status=active&tab=deleted")))
            .select("#round-review-tabs [aria-current]").asScala.map(_.id).toSeq === Seq("round-review-tab-deleted"))
      }
    }

    "link its tabs, its tiles' large views and its place menu at the new address, and nothing at the old one" in {
      testDbApp { app =>
        val c    = phaseContest()
        val a    = accounts(c)
        val r    = roundIn(c, Phase.Ready).getId
        // a contest of monuments: the place menu is its regions'
        DB.autoCommit(implicit s => sql"UPDATE contest_jury SET monument_id_template = 'UkrainianMonument' WHERE id = ${c.id}".update())
        val page = contentAsString(get(app, a.admin, s"${files(r)}?tab=in"))
        val doc  = Jsoup.parse(page)
        val tabs = doc.select("#round-review-tabs a").asScala.map(e => e.id -> e.attr("href")).toSeq
        (tabs === RoundReviewController.Tabs.map(t => s"round-review-tab-$t" -> (if (t == "in") files(r) else s"${files(r)}?tab=$t"))) and
          (page must contain(s"""data-largeUrl="${files(r)}/file/${c.id * 1000 + 1}"""")) and
          (page must contain(s"${files(r)}/regions")) and
          (page must not(contain(s"/admin/rounds/$r/review"))) and
          // the large view's way back to the list, at the tab it was opened from
          (Jsoup.parse(contentAsString(get(app, a.admin, s"${files(r)}/file/${c.id * 1000 + 1}?tab=in")))
            .select("[data-nav=gallery]").attr("href") === files(r))
      }
    }
  }

  "the review page's old addresses" should {

    "answer a redirect to their place on the page: `status` a tab if it is one, else the Rounds page's; page, region, country and the filter kept, nothing else [Review Focus 1]" in {
      testDbApp { app =>
        val c    = phaseContest()
        val a    = accounts(c)
        val r    = roundIn(c, Phase.Ready).getId
        val file = c.id * 1000 + 1
        val old  = s"/admin/rounds/$r/review"
        def to(path: String) = answer(get(app, a.admin, path))
        (to(old) === s"303 to ${files(r)}") and
          (to(s"$old?status=in") === s"303 to ${files(r)}") and
          (to(s"$old?status=deleted&page=2") === s"303 to ${files(r)}?tab=deleted&page=2") and
          (to(s"$old?status=active&type=rated") === s"303 to ${files(r)}?status=active&type=rated") and
          (to(s"$old?status=dq&page=3&region=80&country=Ukraine&type=binary&track=main&order=newest&group=track&from=stat&foo=bar") ===
            s"303 to ${files(r)}?tab=dq&page=3&region=80&country=Ukraine&type=binary&track=main&order=newest&group=track") and
          // a value that is neither a tab nor a filter's: the default
          (to(s"$old?status=nope") === s"303 to ${files(r)}") and
          // never elsewhere: the target is built from parsed values
          (to(s"$old?status=//evil.example.com&region=https://evil.example.com") ===
            s"303 to ${files(r)}?region=https%3A%2F%2Fevil.example.com") and
          (to(s"$old/file/$file") === s"303 to ${files(r)}/file/$file") and
          (to(s"$old/file/$file?status=deleted&region=80&country=Ukraine&type=rated&page=4") ===
            s"303 to ${files(r)}/file/$file?tab=deleted&region=80&country=Ukraine&type=rated") and
          (to(s"$old/file/$file?status=inactive") === s"303 to ${files(r)}/file/$file?status=inactive") and
          // the place menu's old address had no reader but the page's own script: gone
          (status(script(app, a.admin, s"$old/regions")) === NOT_FOUND)
      }
    }

    "refuse as the page does, before any redirect, each account that may not open it; 404 for a missing round" in {
      testDbApp { app =>
        val c    = phaseContest()
        val a    = accounts(c)
        val r    = roundIn(c, Phase.Open).getId
        val file = c.id * 1000 + 1
        val seen = for (who <- a.all; path <- Seq(s"/admin/rounds/$r/review?status=deleted", s"/admin/rounds/$r/review/file/$file")) yield {
          val got      = answer(get(app, who, path))
          val expected = if (a.staff(who)) "303 to " + path.replace("/review", "/files").replace("status=", "tab=") else refusal(who, a)
          Option.when(got != expected)(s"${who.name}: $path answers $got, expected $expected")
        }
        (seen.flatten must beEmpty) and
          (answer(get(app, a.admin, "/admin/rounds/99999/review")) === "404") and
          (answer(get(app, a.admin, "/admin/rounds/99999/review/file/1")) === "404")
      }
    }
  }

  /** The Rounds page's filter of task 3's examples: every value away from its default; the track crafted, with markup
    * and `&` in it, which no address may carry raw.
    */
  private val Crafted = "x\"<b>&order=oldest"
  private val FilterQuery: Seq[(String, String)] =
    Seq("status" -> "active", "type" -> "binary", "track" -> Crafted, "order" -> "newest", "group" -> "track")
  private def query(params: Seq[(String, String)]): String =
    params.map { case (k, v) => k + "=" + java.net.URLEncoder.encode(v, java.nio.charset.StandardCharsets.UTF_8) }.mkString("&")

  /** An address's query, decoded (the last of a repeated name, as the filter reads the first: none is repeated). */
  private def paramsOf(url: String): Seq[(String, String)] =
    url.takeWhile(_ != '#').split('?').drop(1).headOption.toSeq.flatMap(_.split('&')).filter(_.nonEmpty).map { kv =>
      val Array(k, v) = kv.split("=", 2) ++ (if (kv.contains('=')) Array.empty[String] else Array(""))
      k -> java.net.URLDecoder.decode(v, java.nio.charset.StandardCharsets.UTF_8)
    }

  /** Whether `url` leads to a page of round `r` (or a form posting for it): its pages under `/admin/rounds/{r}`, its
    * statistics, the round form, a comment on one of its files.
    */
  private def ofRound(url: String, r: Long, lineage: Set[Long]): Boolean = {
    val path = url.takeWhile(c => c != '?' && c != '#')
    val ids  = lineage + r
    ids.exists(id => path.startsWith(s"/admin/rounds/$id/") || path == s"/admin/rounds/$id" || path == s"/roundstat/$id") ||
      path.startsWith("/comment/")
  }

  /** The addresses a page of Matching files renders: every link, form action, tile's large view, place menu's JSON
    * address and job status's way on. A form carries what its action's query and its hidden fields of the filter
    * carry (the header's buttons post the filter as hidden fields: `RoundOrigin.fields`), so a form's address here is
    * its action with those fields added to its query. Not the round's frame's bar of rounds and its Status, Type,
    * Track and Order menus in the top bar (part A of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): their
    * links choose another round or another filter, by design, with the filter as RoundsFilter reads it against the
    * contest's tracks, as on Statistics (RoundFrameSpec holds them). Nor the top bar's Pages menu's Statistics, which
    * carries that same filter to this round's statistics (RoundMenuParitySpec holds it).
    */
  private def addresses(html: String): Seq[String] = {
    val doc = Jsoup.parse(html)
    doc.select("#round-stat-rounds, #rounds-filter-none, #rounds-status-menu, #rounds-type-menu, #rounds-track-menu, #rounds-order-menu, #pages-menu #menu-statistics").remove()
    def withFields(form: org.jsoup.nodes.Element): String = {
      val fields = FilterQuery.map(_._1).flatMap(name =>
        Option(form.selectFirst(s"input[type=hidden][name=$name]")).map(name -> _.attr("value")))
      val action = form.attr("action")
      if (fields.isEmpty) action else action + (if (action.contains('?')) "&" else "?") + query(fields)
    }
    doc.select("a[href]").asScala.map(_.attr("href")).toSeq ++
      doc.select("form[action]").asScala.map(withFields) ++
      doc.select("[data-largeUrl]").asScala.map(_.attr("data-largeUrl")) ++
      doc.select("[data-regions-url]").asScala.map(_.attr("data-regions-url")) ++
      doc.select("[data-done-url]").asScala.map(_.attr("data-done-url"))
  }

  /** The addresses of `urls` that lead to a page of round `r` and lack one of the filter's five values (or carry one
    * other than it), with what they carry.
    */
  private def withoutFilter(urls: Seq[String], r: Long, lineage: Set[Long] = Set.empty): Seq[String] =
    urls.filter(ofRound(_, r, lineage)).distinct.flatMap { url =>
      val ps = paramsOf(url).toMap
      Option.when(!FilterQuery.forall { case (k, v) => ps.get(k).contains(v) })(s"$url carries ${FilterQuery.map(_._1).map(k => k -> ps.get(k))}")
    }

  "every address of Matching files" should {

    "carry the Rounds page's whole filter: its tabs, the pager, the place menu and its JSON's links, the tiles' large views, the lineage, the CSV, the next step, the header [task 3]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        // twenty files: two pages of the pager (15 a page); a contest of monuments: the region menu
        val more = (9L to 20L).map(i => org.intracer.wmua.Image(c.id * 1000 + i, s"File:more $i.jpg", None, None, 3000, 2000, Some(s"80-361-00$i")))
        imageDao.batchInsert(more)
        CategoryLinkJdbc.addToCategory(c.contest.categoryId.get, more)
        DB.autoCommit(implicit s => sql"UPDATE contest_jury SET monument_id_template = 'UkrainianMonument' WHERE id = ${c.id}".update())
        val round = roundIn(c, Phase.Ready)
        val r     = round.getId
        // a conflict of interest (a file by a board member of the contest) and a disqualified file: the In tab's count of
        // conflicts, a link to the Disqualified tab's section, and that tab's tables with each file's large view
        User.create(User("board@example.com", "board@example.com", None, Set(User.BOARD_ROLE), Some("hash"), c.contest.id,
          wikiAccount = Some("Board member")))
        DB.autoCommit { implicit s =>
          sql"UPDATE images SET author = 'Board member' WHERE page_id = ${c.id * 1000 + 2}".update()
          sql"UPDATE round_image SET status = ${RoundImageJdbc.Status.Dq} WHERE round_id = $r AND page_id = ${c.id * 1000 + 3}".update()
        }
        // a round created from it: the lineage's link to its statistics
        val next = services.TestRoundServices.roundService().submit(Round(None, 0, Some("Next"), c.id, active = true,
          previous = Some(r.toString)), Nil, None, review = true).round.getId
        val q     = query(FilterQuery)
        val page1 = contentAsString(get(app, a.admin, s"${files(r)}?$q"))
        val page2 = contentAsString(get(app, a.admin, s"${files(r)}?tab=in&page=2&region=80&$q"))
        val dq    = contentAsString(get(app, a.admin, s"${files(r)}?tab=dq&$q"))
        // the Disqualified tab of a stopped round with the same conflict and a disqualified file: its two forms
        val stopped = roundIn(c, Phase.Stopped).getId
        DB.autoCommit(implicit s => sql"UPDATE round_image SET status = ${RoundImageJdbc.Status.Dq} WHERE round_id = $stopped AND page_id = ${c.id * 1000 + 3}".update())
        // and 150 more of each, so that both of the tab's tables have a pager (100 a page; part 2 of
        // docs/plans/2026-12-06-disqualify-open-round.md): on the second page of each
        DB.autoCommit { implicit s =>
          val more = SQLSyntax.createUnsafely("seq_900001_to_900300") // MariaDB's sequence engine
          sql"""INSERT INTO images (page_id, title, width, height, author)
                SELECT seq, CONCAT('File:Crowd ', seq, '.jpg'), 640, 480, 'Board member' FROM $more""".update()
          sql"""INSERT INTO round_image (round_id, page_id, status, added_how, dq_code, dq_detail, dq_at)
                SELECT $stopped, seq, IF(seq <= 900150, 'in', 'dq'), 'legacy', IF(seq <= 900150, NULL, 'coi'),
                  IF(seq <= 900150, NULL, 'Board member — board'), IF(seq <= 900150, NULL, NOW(3)) FROM $more""".update()
        }
        val dqForms = contentAsString(get(app, a.admin, s"${files(stopped)}?tab=dq&coiPage=2&dqPage=2&$q"))
        // the lines tab (part 3): a list version of the round, a sub-tab of it shown
        val list = DB.autoCommit { implicit s =>
          val v = sql"""INSERT INTO round_source (round_id, contest_id, checked_by, mode)
            VALUES ($r, ${c.id}, ${c.admin.getId}, 'list')""".updateAndReturnGeneratedKey()
          (1 to 20).foreach(i => sql"""INSERT INTO round_source_input (source_id, line_number, submitted, outcome)
            VALUES ($v, $i, ${s"File:Missing $i.jpg"}, 'missing')""".update())
          v
        }
        val lines = contentAsString(get(app, a.admin, s"${files(r)}?tab=lines&version=$list&show=notfound&page=2&$q"))
        val doc   = Jsoup.parse(page1)
        val large = doc.select("[data-largeUrl]").first.attr("data-largeUrl")
        val largePage = contentAsString(get(app, a.admin, large))
        val regionsUrl = doc.select("[data-regions-url]").attr("data-regions-url")
        val json  = contentAsJson(script(app, a.admin, regionsUrl))
        val jsonUrls = ((json \ "all" \ "url").as[String] +: (json \ "regions").as[Seq[play.api.libs.json.JsObject]].map(o => (o \ "url").as[String]))
        val seen  = Seq(page1, page2, dq, lines).flatMap(addresses) ++ addresses(largePage) ++ jsonUrls
        val ofIt  = seen.filter(ofRound(_, r, Set(next)))
        val dqTab = addresses(dqForms)
        def kinds(p: String => Boolean) = ofIt.count(p)
        (withoutFilter(seen, r, Set(next)) must beEmpty) and (withoutFilter(dqTab, stopped) must beEmpty) and
          // the Disqualified tab's two forms and its files' large views, each with the filter (above)
          (dqTab.count(_.startsWith(s"/admin/rounds/$stopped/conflicts/")) === 2) and
          // its two pagers: each link on the tab, keeping the other table's page (task 6 of part 2)
          (dqTab.count(u => u.startsWith(files(stopped)) && u.contains("tab=dq") && u.contains("dqPage=2") &&
            !u.contains("coiPage=2")) must beGreaterThan(0)) and
          (dqTab.count(u => u.startsWith(files(stopped)) && u.contains("tab=dq") && u.contains("coiPage=2") &&
            !u.contains("dqPage=2")) must beGreaterThan(0)) and
          (dqTab.count(u => u.startsWith(s"${files(stopped)}/file/") && u.contains("back=dq")) must beGreaterThan(1)) and
          // not by seeing nothing: each kind of address is among them
          (kinds(u => u.contains("tab=deleted")) must beGreaterThan(0)) and
          (kinds(u => u.contains("page=2")) must beGreaterThan(0)) and
          (kinds(u => u.contains("/files/regions")) must beGreaterThan(0)) and
          (kinds(u => u.contains("/files/file/")) must beGreaterThan(1)) and
          (jsonUrls.size must beGreaterThan(1)) and
          (kinds(u => u.startsWith(s"/roundstat/$next")) must beGreaterThan(0)) and
          (kinds(u => u.startsWith(s"/roundstat/$r")) must beGreaterThan(0)) and
          (kinds(u => u.contains(s"/admin/rounds/$r/jurors")) must beGreaterThan(0)) and
          (kinds(u => u.contains(s"/admin/rounds/$r/entries")) must beGreaterThan(0)) and
          (kinds(u => u.startsWith(s"/admin/rounds/$r/rules")) must beGreaterThan(0)) and
          (kinds(u => u.startsWith("/comment/")) must beGreaterThan(0)) and
          // the lines tab's sub-tabs and pager, each with its version and sub-tab
          (kinds(u => u.contains("tab=lines") && u.contains(s"version=$list") && u.contains("show=notfound") && u.contains("page=")) must beGreaterThan(0)) and
          (kinds(u => u.contains("tab=lines") && u.contains("show=eligible")) must beGreaterThan(0)) and
          // the conflicts' count links the Disqualified tab's section (on the other tabs; that tab has the section itself);
          // no link to another page about why they were disqualified
          (Jsoup.parse(page1).select("#round-review-conflicts a").attr("href") === s"${files(r)}?tab=dq&$q#coi") and
          (Jsoup.parse(dq).select("#round-review-conflicts, #round-review-dq-why").size === 0) and
          (Jsoup.parse(dq).select(s"#coi-disqualified a[href^='${files(r)}/file/${c.id * 1000 + 3}?tab=dq&back=dq']").size === 1) and
          // the crafted track never raw: encoded in every address, escaped in the page
          forall(Seq(page1, page2, dq, dqForms, largePage, lines))(html => html must not(contain("<b>&order")))
      }
    }

    "carry it on a round given out too: the header's File rules tab and buttons, the comment form's address" in {
      testDbApp { app =>
        val c     = phaseContest()
        val a     = accounts(c)
        val r     = roundIn(c, Phase.Open).getId
        val q     = query(FilterQuery)
        val page  = contentAsString(get(app, a.admin, s"${files(r)}?$q"))
        val large = Jsoup.parse(page).select("[data-largeUrl]").first.attr("data-largeUrl")
        val view  = contentAsString(get(app, a.admin, large))
        val form  = Jsoup.parse(view).select("form#addComment").attr("action")
        // the header's buttons (Stop for its admin): POSTs to the Rounds page's routes, the filter in hidden fields
        val buttons = Jsoup.parse(page).select("#round-header form[method=post]").asScala.toSeq
        def hidden(f: org.jsoup.nodes.Element) =
          FilterQuery.map { case (k, _) => k -> Option(f.selectFirst(s"input[type=hidden][name=$k]")).map(_.attr("value")).getOrElse("") }
        (buttons must not(beEmpty)) and forall(buttons)(f => hidden(f) === FilterQuery) and
          (withoutFilter(addresses(page) ++ addresses(view), r) must beEmpty) and
          // File rules by the header's tab, with the filter; no "Edit source and filters…" of the page's own since D2
          // (2026-12-09) of the frame-and-file-rules plan
          (addresses(page).exists(_.startsWith(s"/admin/rounds/$r/rules?")) must beTrue) and
          (addresses(page).exists(_.endsWith("#round-rules-files")) must beFalse) and
          (form must startWith("/comment/"))
      }
    }

    "send a comment on a file of a round in review back to its large view with the filter" in {
      testDbApp { app =>
        val c     = phaseContest()
        val a     = accounts(c)
        val r     = roundIn(c, Phase.Ready).getId
        val q     = query(FilterQuery)
        val large = Jsoup.parse(contentAsString(get(app, a.admin, s"${files(r)}?tab=in&$q"))).select("[data-largeUrl]").first.attr("data-largeUrl")
        val form  = Jsoup.parse(contentAsString(get(app, a.admin, large))).select("form#addComment").attr("action")
        val sent  = route(app, FakeRequest(POST, form).withSession(Secured.UserName -> c.admin.email,
          Secured.CurrentContestId -> c.id.toString).withFormUrlEncodedBody("id" -> "0", "text" -> "a note").withCSRFToken).get
        val back  = redirectLocation(sent).getOrElse("")
        (status(sent) === SEE_OTHER) and (back must startWith(s"${files(r)}/file/")) and (back must endWith("#comments")) and
          (withoutFilter(Seq(back), r) must beEmpty)
      }
    }

    "lead from the Rounds page into the page with the filter, and from the page by the header to Statistics, whose bar of rounds shows the same filter" in {
      testDbApp { app =>
        val c      = phaseContest()
        val a      = accounts(c)
        val r      = roundIn(c, Phase.Ready).getId
        // a round held in review is not active (it opens when given out): the filter that lists it
        val plain  = Seq("status" -> "inactive", "type" -> "binary", "order" -> "newest")
        val rounds = Jsoup.parse(contentAsString(get(app, a.admin, s"/admin/rounds?contestId=${c.id}&${query(plain)}")))
        val links  = rounds.select(s"a[href^='${files(r)}']").asScala.map(_.attr("href")).toSeq
        val stat   = Jsoup.parse(contentAsString(get(app, a.admin, s"${files(r)}?${query(plain)}"))).getElementById("round-header-tab-stat").attr("href")
        val bar    = Jsoup.parse(contentAsString(get(app, a.admin, stat)))
        (links must not(beEmpty)) and
          forall(links)(l => paramsOf(l).filter(p => plain.map(_._1).contains(p._1)) === plain) and
          (paramsOf(stat).filter(p => plain.map(_._1).contains(p._1)) === plain) and
          (bar.selectFirst("#rounds-status-menu > button").text === "Status: Not active") and
          (bar.selectFirst("#rounds-type-menu > button").text must startWith("Type: ")) and
          (bar.selectFirst("#rounds-order-menu > button").text === "Order: Newest first")
      }
    }

    "be where a new round's save and a re-apply land, with the filter the form carried (none without one)" in {
      testDbApp { app =>
        val c = phaseContest()
        def save(query: String, body: (String, String)*) =
          route(app, FakeRequest(POST, s"/admin/rounds/save$query").withFormUrlEncodedBody(RoundFormSource.withSource(body): _*)
            .withSession(Secured.UserName -> c.admin.email, Secured.CurrentContestId -> c.id.toString).withCSRFToken).get
        def created(name: String, query: String) = {
          val res = save(query, "number" -> "0", "name" -> name, "contest" -> c.id.toString, "roles" -> "jury", "rates" -> "1",
            "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "submitToken" -> java.util.UUID.randomUUID().toString)
          (status(res), redirectLocation(res).getOrElse(""))
        }
        val q          = query(FilterQuery)
        val (code, at) = created("With the filter", s"?from=rounds&$q")
        val (_, plain) = created("Without", "")
        val round      = Round.findByContest(c.id).find(_.name.contains("With the filter")).get
        val reapplied  = save(s"?$q", Seq("id" -> round.getId.toString, "number" -> round.number.toString, "name" -> "Again",
          "contest" -> c.id.toString, "roles" -> "jury", "distribution" -> "0", "minMpx" -> "No", "minSize" -> "No",
          "mediaType" -> "all", "reapply" -> "true") ++ RatingChoice.fields(round.rates.id).toSeq: _*)
        (code === SEE_OTHER) and (at must startWith(s"${files(round.getId)}?")) and (withoutFilter(Seq(at), round.getId) must beEmpty) and
          (plain must beMatching("/admin/rounds/[0-9]+/files")) and
          (status(reapplied) === SEE_OTHER) and (redirectLocation(reapplied).getOrElse("") must startWith(s"${files(round.getId)}?")) and
          (withoutFilter(redirectLocation(reapplied).toSeq, round.getId) must beEmpty)
      }
    }

    "leave the contest's own files page as it was: no filter in its addresses, whatever its request carries" in {
      testDbApp { app =>
        val c    = phaseContest()
        val a    = accounts(c)
        val page = contentAsString(get(app, a.admin, s"/contest/${c.id}/files?${query(FilterQuery)}"))
        val urls = addresses(page).filter(_.startsWith(s"/contest/${c.id}/files"))
        (urls must not(beEmpty)) and forall(urls)(u => paramsOf(u).map(_._1) must not(containAnyOf(Seq("status", "type", "track", "order", "group"))))
      }
    }
  }

  /** A version of `r`'s source (`mode`) with `lines` lines, each naming the round's file 1 (eligible), as a fill leaves
    * a list; written after the round's others: its current source.
    */
  private def sourceVersion(c: PhaseContest, r: Round, mode: String, lines: Int = 0): Long = DB.autoCommit { implicit s =>
    val v = sql"""INSERT INTO round_source (round_id, contest_id, checked_by, mode)
      VALUES (${r.getId}, ${c.id}, ${c.admin.getId}, $mode)""".updateAndReturnGeneratedKey()
    (1 to lines).foreach { i =>
      sql"""INSERT INTO round_source_input (source_id, line_number, submitted, outcome, page_id)
        VALUES ($v, $i, ${s"File:Listed $i.jpg"}, 'found', ${c.id * 1000 + 1})""".update()
    }
    if (lines > 0) {
      val info = play.api.libs.json.Json.stringify(play.api.libs.json.Json.toJson(org.intracer.wmua.Image(c.id * 1000 + 1,
        "File:Listed 1.jpg"))(services.distribution.RoundSourceSnapshot.imageFormat))
      sql"""INSERT INTO round_source_file (source_id, page_id, checked_title, checked_info, disposition)
        VALUES ($v, ${c.id * 1000 + 1}, 'File:Listed 1.jpg', $info, 'eligible')""".update()
    }
    v
  }

  "the source line [task 7]" should {

    "link Matching files for every kind of source, its lines tab where the source has lines, with the filter: on the Rounds page, Round info and the round form; on Matching files the lines tab from its other tabs, text where it would lead to the tab it is on" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        // a round given out of each kind (the round form shows the source of a round given out)
        def given(mode: Option[String], lines: Int = 0) = {
          val r = roundIn(c, Phase.Open)
          mode.foreach(m => sourceVersion(c, r, m, lines))
          r
        }
        val commons = services.distribution.RoundSourceSnapshot.CommonsCategory
        // kind -> (round, has lines)
        val kinds = Seq(
          "list" -> (given(Some("list"), 2), true),
          "commons category" -> (given(Some(commons), 2), true),
          "commons category not read" -> (given(Some(commons)), false),
          "all" -> (given(Some("all")), false),
          "category" -> (given(Some("category")), false),
          "previous" -> (given(Some("previous")), false),
          "not recorded (its settings')" -> (given(None), false))
        // the Rounds page's filter, plain: one that lists the rounds
        val plain = Seq("type" -> "binary", "order" -> "newest")
        val q     = query(plain)
        def target(r: Round, lines: Boolean) =
          (if (lines) s"${files(r.getId)}?tab=lines" else files(r.getId)) + (if (lines) "&" else "?") + q
        def links(doc: org.jsoup.nodes.Document, scope: String) = doc.select(s"$scope a.round-source-link").asScala.map(_.attr("href")).toSeq
        val rounds = Jsoup.parse(contentAsString(get(app, a.admin, s"/admin/rounds?contestId=${c.id}&$q")))
        val seen = kinds.flatMap { case (kind, (r, lines)) =>
          val id = r.getId
          val info  = Jsoup.parse(contentAsString(get(app, a.organizer, s"/admin/rounds/$id/rules?$q")))
          val form  = Jsoup.parse(contentAsString(get(app, a.admin, s"/admin/rounds/$id/rules?$q")))
          def onFiles(tab: String) = Jsoup.parse(contentAsString(get(app, a.admin,
            if (tab == "in") s"${files(id)}?$q" else s"${files(id)}?tab=$tab&$q")))
          val tabs = Seq("in", "deleted", "dq") ++ (if (lines) Seq("lines") else Nil)
          val expected = Seq(
            // the admin's File rules of a round given out: Which files its own form, no source line (task B5 of
            // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md); an organizer's File rules reads it with the line
            "Rounds" -> Seq(target(r, lines)), "Round info" -> Seq(target(r, lines)), "the round form" -> Nil) ++
            tabs.map(t => s"Matching files, tab $t" -> (if (lines && t != "lines") Seq(target(r, lines)) else Nil))
          val got = Seq("Rounds" -> links(rounds, s"#round-$id .round-source-summary"), "Round info" -> links(info, "#round-rules-row-source"),
            "the round form" -> links(form, "#round-rules-row-source")) ++
            tabs.map(t => s"Matching files, tab $t" -> links(onFiles(t), "#round-review-source"))
          expected.zip(got).collect { case ((where, want), (_, have)) if want != have => s"$kind, $where: $have, expected $want" }
        }
        (seen must beEmpty) and
          // the texts are the line's own, whatever the link: the source line on the Rounds page still reads "Source: …"
          (rounds.select(s"#round-${kinds.head._2._1.getId} .round-source-summary a.round-source-link").text must startWith("Source"))
      }
    }
  }

  "root's repair of the round's file list [task 7]" should {

    "be a section of Matching files' first tab for root only, in every phase, posting from=review and the filter; on no other tab, for no other account, not on Round info" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val q = query(FilterQuery)
        val seen = for (phase <- Phase.all) yield {
          val r = roundIn(c, phase)
          val id = r.getId
          sourceVersion(c, r, "list", 1)
          val root = Jsoup.parse(contentAsString(get(app, a.root, s"${files(id)}?$q")))
          val form = Option(root.selectFirst("#round-files-repair form#round-files-repair-form"))
          def hidden(name: String) = form.flatMap(f => Option(f.selectFirst(s"input[type=hidden][name=$name]"))).map(_.attr("value"))
          val others = Seq("deleted", "dq", "lines").map(t => Jsoup.parse(contentAsString(get(app, a.root, s"${files(id)}?tab=$t&$q"))))
          val notRoot = Seq(a.admin, a.organizer, a.seriesAdmin).map(w => Jsoup.parse(contentAsString(get(app, w, s"${files(id)}?$q"))))
          val info = Jsoup.parse(contentAsString(get(app, a.root, s"/admin/rounds/$id/rules")))
          Seq(
            Option.when(form.isEmpty)("no form on the first tab"),
            Option.when(!form.exists(f => f.attr("method") == "post" && f.attr("action") == s"/admin/rounds/$id/check-images" &&
              f.select("input[name=csrfToken]").size == 1 && f.attr("data-submit-once") == "true"))("the form"),
            Option.when(hidden("from") != Some("review") || hidden("status") != Some("active") || hidden("track") != Some(Crafted))("its hidden fields"),
            Option.when(root.select("#round-files-repair-heading a.help-link").attr("data-help-topic") != "image-check")("its help"),
            Option.when(root.select("#round-files-repair-button").text != "Repair the round's file list")("its button"),
            Option.when(others.exists(_.select("#round-files-repair").size > 0))("on another tab"),
            Option.when(notRoot.exists(d => d.select("#round-files-repair").size > 0 || d.html.contains(s"/admin/rounds/$id/check-images")))("for another account"),
            Option.when(info.select("#round-info-repair, #round-files-repair").size > 0 || info.html.contains("/check-images"))("on Round info")
          ).flatten.map(p => s"${phase.id}: $p")
        }
        seen.flatten must beEmpty
      }
    }

    "show the latest repair's state there, read for root on the first tab only; land the POST there with the filter and its flash, queued and already queued" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val r = roundIn(c, Phase.Stopped)
        val id = r.getId
        def statements(who: Who, path: String): Seq[String] = {
          status(get(app, who, path))
          val seen     = scala.collection.mutable.ListBuffer.empty[String]
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener = (sql, params, ms) => {
            seen.synchronized(seen += (sql + " " + params.mkString("[", ", ", "]"))); previous(sql, params, ms)
          }
          try status(get(app, who, path))
          finally GlobalSettings.queryCompletionListener = previous
          seen.synchronized(seen.toList)
        }
        def repairs(s: Seq[String]) = s.count(_.contains(services.distribution.RoundImageCheckHandler.Kind))
        // a repair queued and never run: the next POST finds it queued
        val queued = DB.autoCommit { implicit s =>
          services.jobs.JobJdbc.insert(services.distribution.RoundImageCheckHandler.roundJob(id, c.id, c.root), owner = None)
        }
        val page = Jsoup.parse(contentAsString(get(app, a.root, files(id))))
        // the GETs' statements counted first, in the state the assertions name (one repair queued), before any POST
        // runs: a POST's own statements are never among them (CodeRabbit Q5)
        val rootFirst   = repairs(statements(a.root, files(id)))
        val rootDeleted = repairs(statements(a.root, s"${files(id)}?tab=deleted"))
        val adminFirst  = repairs(statements(a.admin, files(id)))
        def press(fields: (String, String)*) = route(app, FakeRequest(POST, s"/admin/rounds/$id/check-images")
          .withFormUrlEncodedBody(fields: _*).withSession(Secured.UserName -> c.root.email, Secured.CurrentContestId -> c.id.toString)
          .withCSRFToken).get
        val running = press("from" -> "review", "status" -> "active")
        // the press done before the queued repair ends (a request runs apart from the spec's thread)
        status(running)
        DB.autoCommit(implicit s => sql"UPDATE job SET status = 'done' WHERE id = $queued".update())
        val done = press("from" -> "review", "status" -> "active")
        status(done)
        val plainPost = press()
        status(plainPost)
        (page.select("#round-files-repair .image-check-status").size === 1) and
          (page.select(s"#round-files-repair a[href='/admin/jobs/$queued']").size === 1) and
          (rootFirst === 1) and (rootDeleted === 0) and (adminFirst === 0) and
          (redirectLocation(running) must beSome(s"${files(id)}?status=active")) and
          (flash(running).get("error") must beSome(s"A repair of the round's file list is already queued or running (job $queued)")) and
          (redirectLocation(done) must beSome(s"${files(id)}?status=active")) and (flash(done).get("success") must beSome) and
          // its default landing: Matching files
          (redirectLocation(plainPost) must beSome(files(id)))
      }
    }
  }
}
