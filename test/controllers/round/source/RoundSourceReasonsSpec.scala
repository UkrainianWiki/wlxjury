package controllers
package round.source

import db.scalikejdbc.{Round, TestDb, User, UserContestJdbc}
import org.jsoup.Jsoup
import play.api.Application
import play.api.i18n.{Lang, MessagesApi}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.DistributionSource
import services.imports.{FakeCommonsSource, FakeFile}
import services.series.{ContestSeries, SeriesAdmins}
import testkit.SharedWikimedia.Fakes
import testkit.TestData
import testkit.{CsvRows, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.Image

import scala.jdk.CollectionConverters._

/** Why a listed file is not eligible, on the round's file list (Matching files' lines tab) and in the review page's source summary
  * (fix/file-list-reasons, V124): each not-eligible line says which rule left it out, a conflict of interest only to
  * those who may see the round's conflicts (`User.canViewRoundConflicts`); the summaries count the files not eligible
  * by reason; a line decided before V124 (no reason) says "Not eligible" alone. Who reaches the pages is unchanged.
  */
class RoundSourceReasonsSpec extends ScopedAppDbSpec {

  /** Of the page ids given (an example's own, [[Unique.pageIds]]), titled by them (keys no other example's fakes
    * hold, testing practices §2.6): the 1st eligible; the 2nd under 1 Mpx; the 3rd by
    * the contest's board member `board` (a conflict of interest); the 4th under 1 Mpx, its reason cleared below as a
    * version written before V124 has none.
    */
  private def filesOf(ids: Seq[Long], board: String) = Seq(
    FakeFile(Image(ids(0), s"File:One ${ids(0)}.jpg", None, None, 2000, 1600)),
    FakeFile(Image(ids(1), s"File:Small ${ids(1)}.jpg", None, None, 100, 80)),
    FakeFile(Image(ids(2), s"File:Three ${ids(2)}.jpg", None, None, 2000, 1600),
      text = Some(s"{{Information|author=[[User:${board.replace(' ', '_')}|$board]]}}")),
    FakeFile(Image(ids(3), s"File:Old ${ids(3)}.jpg", None, None, 100, 80)))

  "a list round's not-eligible files" should {

    "say why on Matching files' List lines tab and in the summaries, a conflict of interest to those who see the round's conflicts, " +
      "and stay hidden from everyone else" in {
        val ids = Unique.pageIds(4)
        val board = Unique.wikiName("Board member")
        val files = filesOf(ids, board)
        testDbAppFaking(Fakes.commons(new FakeCommonsSource(files))) { implicit app =>
          val contest = TestData.insertContest("WLE", 2026, "Nepal")
          val other = TestData.insertContest("WLM", 2026, "Nepal")
          TestDb.setSource(contest.getId, Some("Category:Contest"))
          val admin =
            TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id))
          val organizer =
            TestData.createAccount(User("Org", Unique.email("org"), None, Set("organizer"), contestId = contest.id))
          val rootEmail = Unique.email("root")
          val root =
            TestData.createAccount(User(rootEmail, rootEmail, None, Set(User.ROOT_ROLE), Some("hash"), isRoot = true))
          // a series admin of the contest's series, with no membership of it: an admin there by a derived role
          val seriesId =
            ContestSeries.createSeriesTx(Unique.name("WLE in Nepal"), Some("wle"), Some("Nepal"), None,
              root.getId).toOption.get
          ContestSeries.setSeries(contest.getId, Some(seriesId), root.getId, None) must beRight
          val seriesEmail = Unique.email("series")
          val seriesAdmin =
            TestData.createAccount(User(seriesEmail, seriesEmail, None, Set("organizer"), Some("hash"), contest.id))
          SeriesAdmins.grant(root, seriesId, seriesAdmin.getId, None, None) must beRight
          TestData.removeMembership(seriesAdmin.getId, contest.getId)
          val juror =
            TestData.createAccount(User("Jury", Unique.email("jury"), None, Set("jury"), contestId = contest.id))
          val outsider =
            TestData.createAccount(User("Other", Unique.email("other"), None, Set("admin"), contestId = other.id))
          val inactive =
            TestData.createAccount(User("Former", Unique.email("former"), None, Set("admin"), contestId = other.id))
          TestData.addMembership(inactive.getId, contest.getId, User.NO_ROLE)
          TestData.createAccount(User("Board", Unique.email("board"), None, Set(User.BOARD_ROLE), Some("h"), contest.id,
            wikiAccount = Some(board.replace(' ', '_'))))
          val fields = Seq("number" -> "0", "name" -> "Final", "contest" -> contest.getId.toString, "roles" -> "jury",
            "rates" -> "1", "minMpx" -> "1", "minSize" -> "No", "mediaType" -> "all", "sourceMode" -> "list",
            "excludeCoi" -> "true", "sourceControlsShown" -> "true",
            "sourceFileList" -> files.map(_.image.title).mkString("\n"))
          val saved = route(app,
            FakeRequest(POST, "/admin/rounds/save").withFormUrlEncodedBody(fields: _*)
              .withSession(Secured.UserName -> admin.email).withCSRFToken)
            .get
          status(saved) must_== SEE_OTHER
          val round = Round.findByContest(contest.getId).head
          val sourceId = DistributionSource.currentList(round.getId).get
          // as a version written before V124: no reason
          sql"UPDATE round_source_file SET reason = NULL WHERE page_id = ${ids(3)}".update()
          val m = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
          // Matching files' lines tab (design D, step 4, part 3; the page /admin/rounds/source/{id} before), the version named
          val link = s"/admin/rounds/${round.getId}/files?tab=lines&version=$sourceId"
          // its line report keeps its own address
          val reportPath = s"/admin/rounds/source/$sourceId/report"
          def page(user: User) = Jsoup.parse(contentAsString(getAs(app, user, link, Some(contest.getId))))
          def statuses(user: User): Map[String, String] = page(user).select("#round-source-lines tbody tr").asScala
            .map(tr => tr.select("td").get(3).text -> tr.select("td").get(2).text).toMap
          def review(user: User) = Jsoup.parse(contentAsString(getAs(app, user, s"/admin/rounds/${round.getId}/files",
            Some(contest.getId))))
          // the line report's status text: the same reason as the page
          def report(user: User): Map[String, String] = CsvRows(
            contentAsString(getAs(app, user, reportPath, Some(contest.getId)))(defaultAwaitTimeout, app.materializer))
            .drop(1).collect { case row if row.size >= 7 => row(6) -> row(5) }.toMap
          val shown = Map(
            files(0).image.title -> m("round.source.status.eligible"),
            files(1).image.title -> m("round.source.status.ineligible.mpx"),
            files(2).image.title -> m("round.source.status.ineligible.coi"),
            files(3).image.title -> m("round.source.status.ineligible"))
          val breakdown = m("round.source.reasons",
            Seq(
              m("round.source.reasons.part", m("round.source.reason.coi"), 1),
              m("round.source.reasons.part", m("round.source.reason.mpx"), 1),
              m("round.source.reasons.part", m("round.source.reason.none"), 1)).mkString(", "))
          def browse(user: Option[User], current: Long) = {
            val request = FakeRequest(GET, link)
            route(app,
              user.fold(request)(u =>
                request.withSession(Secured.UserName -> u.email,
                  Secured.CurrentContestId -> current.toString)))
              .get
          }
          val signedOut = browse(None, contest.getId)
          // each kind of viewer the page admits sees the round's conflicts (the review page's roles are the conflicts
          // page's): the reason in full, and the not-eligible count by reason, here and on the review page
          Seq(admin, organizer, root, seriesAdmin).map { user =>
            (statuses(user) aka user.email must_== shown) and (report(user) aka user.email must_== shown) and
              (page(user).select("#round-source-reasons").text === breakdown) and
              (review(user).select("#round-review-source-reasons").text === breakdown)
          }.reduce(_ and _) and
            // the reason names no member of the contest
            (page(admin).text must not(contain("Board"))) and
            (m("round.source.status.ineligible.coi") must not(contain("{"))) and
            // the "Not eligible" filter stays one filter: its lines whatever their reason
            (Jsoup.parse(contentAsString(getAs(app, admin, s"$link&show=ineligible"))).select(
              "#round-source-lines tbody tr")
              .size === 3) and
            // anyone else gets no page: the page's refusal, as on its other tabs (the old address's 404s: RoundFilesLinesSpec)
            (status(browse(Some(juror), contest.getId)) === FORBIDDEN) and
            (status(browse(Some(outsider), other.getId)) === FORBIDDEN) and
            (status(browse(Some(inactive), other.getId)) === FORBIDDEN) and
            (status(signedOut) === SEE_OTHER) and (redirectLocation(signedOut) must beSome(startWith("/auth")))
        }
      }
  }

  "a viewer who may not see the round's conflicts" should {

    "be shown \"Not eligible\" for a conflict of interest, and no conflict in the count by reason" in {
      import services.distribution.RoundSourceSnapshot
      def line(reason: Option[String], disposition: String = "ineligible") = RoundSourceSnapshot.Line(1, "File:A.jpg",
        "found",
        Some(RoundSourceSnapshot.File(1L, "File:A.jpg", disposition, Image(1L, "File:A.jpg"), localDifferent = false,
          reason)))
      val counts = Map[(String, Option[String]), Int](("ineligible", Some("coi")) -> 2, ("ineligible", Some("mpx")) -> 3,
        ("ineligible", None) -> 1,
        ("deleted", None) -> 1)
      (line(Some("coi")).statusKeyFor(showCoi = false) === "round.source.status.ineligible") and
        (line(Some("coi")).statusKeyFor(showCoi = true) === "round.source.status.ineligible.coi") and
        (line(Some("mpx")).statusKeyFor(showCoi = false) === "round.source.status.ineligible.mpx") and
        (line(None).statusKeyFor(showCoi = true) === "round.source.status.ineligible") and
        (line(None, "deleted").statusKeyFor(showCoi = true) === "round.source.status.deleted") and
        (RoundSourceSnapshot.breakdown(counts, showCoi = true) === Seq("coi" -> 2, "mpx" -> 3, "deleted" -> 1,
          "none" -> 1)) and
        (RoundSourceSnapshot.breakdown(counts, showCoi = false) === Seq("mpx" -> 3, "deleted" -> 1, "none" -> 3)) and
        // nothing more than the count: no line
        (RoundSourceSnapshot.breakdown(Map(("ineligible", None) -> 4), showCoi = true) must beEmpty) and
        (RoundSourceSnapshot.breakdown(Map(("ineligible", Some("coi")) -> 4), showCoi = false) must beEmpty)
    }
  }

  private def getAs(app: Application, user: User, path: String, current: Option[Long] = None) =
    route(app,
      FakeRequest(GET, path).withSession(
        ((Secured.UserName -> user.email) +: current.toSeq.map(Secured.CurrentContestId -> _.toString)): _*))
      .get
}
