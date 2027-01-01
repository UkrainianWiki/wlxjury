package controllers
package contest

import db.scalikejdbc._
import play.api.Application
import play.api.libs.json.JsObject
import play.api.test.FakeRequest
import scalikejdbc._
import services.imports.DeletedFiles
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

/** The contest files page's monument filter (`monument=`, decision D8 of 2026-11-13), and the
  * page refused to the contest's jurors (the maintainer's decision of 2026-11-14, reversing D9):
  * they browse within their round, whose lists take the monument filter.
  */
class ContestFilesMonumentSpec extends ScopedAppDbSpec {

  private val Author = "SecretAuthor"

  private case class Fixture(contest: ContestJury, admin: User, organizer: User, juror: User, round: Long,
      pages: Seq[Long]) {
    def base: String = s"/contest/${contest.getId}/files"

    /** The page id of file `n` (1 to 6), in the order of the fixture's description. */
    def p(n: Int): Long = pages(n - 1)
  }

  /** In the contest's category (a contest of monuments), files 1-6 at unique page ids in that order: 1-5 of region 07,
    * 6 of region 14.
    * 1, 2 and 5 of monument 07-101-0001, 2 deleted on Commons; 3 of 07-101-0002; 4 of 07-101-000A;
    * 6 of 14-101-0001. 1 and 2 by the secret author, 3 by another. The juror has 1 and 3 in an
    * open round.
    */
  private def fixture(): Fixture = {
    implicit val contest: ContestJury = newContest()
    def user(role: String) =
      TestData.createAccount(User(role, Unique.email(role), None, Set(role), contestId = contest.id))
    val Seq(admin, organizer, juror) = Seq("admin", "organizer", "jury").map(user)
    def image(id: Long, monument: String, author: Option[String] = None) =
      Image(id, s"File:F$id.jpg", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/F$id.jpg"), None, 800, 600,
        monumentId = Some(monument), author = author)
    val pages = Unique.pageIds(6)
    def p(n: Int) = pages(n - 1)
    val files = Seq(image(p(1), "07-101-0001", Some(Author)), image(p(2), "07-101-0001", Some(Author)),
      image(p(3), "07-101-0002", Some("HiddenOther")), image(p(4), "07-101-000A"), image(p(5), "07-101-0001"),
      image(p(6), "14-101-0001"))
    TestData.insertImages(files)
    val round = TestData.insertRound(Round(None, 1, None, contest.getId, createdAt = now, active = true))
    TestData.addRoundUsers(round, Seq(RoundUser(round.getId, juror.getId, "jury", active = true)))
    Seq(p(1), p(3)).foreach(p => TestData.insertVote(p, rate = 0, juryId = juror.getId, roundId = round.getId))
    TestData.addToContestCategory(contest.getId, files)
    DB.localTx { implicit s =>
      sql"UPDATE contest_jury SET monument_id_template = 'UkrainianMonument' WHERE id = ${contest.getId}".update()
      DeletedFiles.markDeleted(Seq(p(2)))
    }
    RegionCountCache.clear()
    Fixture(contest, admin, organizer, juror, round.getId, pages)
  }

  /** A juror of another contest, that contest the session's. */
  private def stranger(): User =
    TestData.createAccount(
      User("stranger", Unique.email("stranger"), None, Set("jury"), contestId = newContest().id))

  private def request(path: String, user: User) = FakeRequest(GET, path).withSession(Secured.UserName -> user.email)

  private def get(path: String, user: User)(implicit app: Application): (Int, String) = {
    val result = route(app, request(path, user)).get
    (status(result), contentAsString(result))
  }

  private def script(path: String, user: User)(implicit app: Application) =
    route(app, request(path, user).withHeaders("X-Requested-With" -> "XMLHttpRequest")).get

  private def tiles(page: String): List[Long] =
    """class="wlx-tile [^"]*" data-page-id="(\d+)"""".r.findAllMatchIn(page).map(_.group(1).toLong).toList

  /** The region menu's counts (region id -> files) of the page's list. */
  private def regionCounts(page: String, user: User)(implicit app: Application): (Map[String, Int], String) = {
    val url =
      """id="regionmenu" data-regions-url="([^"]*)"""".r.findFirstMatchIn(page).get.group(1).replace("&amp;", "&")
    val result = script(url, user)
    status(result) === OK
    val body = contentAsString(result)
    (
      (contentAsJson(result) \ "regions").as[Seq[JsObject]]
        .collect { case r if (r \ "count").asOpt[Int].exists(_ > 0) => (r \ "id").as[String] -> (r \ "count").as[Int] }
        .toMap,
      body)
  }

  "the contest files page's monument filter" should {

    "list the monument's files only, by its id exactly, with a chip that removes it" in {
      testDbApp { implicit app =>
        val f = fixture()
        val (code, page) = get(s"${f.base}?monument=07-101-0001", f.organizer)
        code === OK
        tiles(page) === List(f.p(1), f.p(2), f.p(5)) // the deleted one too, for organizers
        page must contain(
          "Monument: 07-101-0001<span class=\"wlx-count wlx-count-pill\"><span class=\"visually-hidden\">, 3 files</span><span aria-hidden=\"true\">3</span></span>")
        page must contain(
          s"""id="monument-filter-remove" class="link-light text-decoration-none ms-1" href="${f.base}"""")
        page must contain(s"""href="/monuments/id/07-101-0001?contest=${f.contest.getId}"""")
        page must contain(s"""class="wlx-tile-link" href="${f.base}/${f.p(1)}?monument=07-101-0001"""")

        // exactly: not by case (images.monument_id is utf8mb4_general_ci) or by prefix
        tiles(get(s"${f.base}?monument=07-101-000A", f.organizer)._2) === List(f.p(4))
        tiles(get(s"${f.base}?monument=07-101-000a", f.organizer)._2) === Nil
        tiles(get(s"${f.base}?monument=07-101-000", f.organizer)._2) === Nil
        get(s"${f.base}?monument=07-101-000", f.organizer)._2 must contain(
          "Monument: 07-101-000<span class=\"wlx-count wlx-count-pill\"><span class=\"visually-hidden\">, 0 files</span><span aria-hidden=\"true\">0</span></span>")
        // empty: no filter
        tiles(get(s"${f.base}?monument=", f.admin)._2) === f.pages.toList
      }
    }

    "combine with the deleted files, the region, the author, and keep them in its links" in {
      testDbApp { implicit app =>
        val f = fixture()
        tiles(get(s"${f.base}?monument=07-101-0001&deleted=true", f.admin)._2) === List(f.p(2))
        tiles(get(s"${f.base}?monument=07-101-0001&region=14", f.admin)._2) === Nil
        tiles(get(s"${f.base}?monument=07-101-0001&region=07", f.admin)._2) === List(f.p(1), f.p(2), f.p(5))
        val (_, byAuthor) = get(s"${f.base}?author=$Author&monument=07-101-0001", f.admin)
        tiles(byAuthor) === List(f.p(1), f.p(2))
        // each chip removes only its own filter
        byAuthor must contain(
          s"""id="monument-filter-remove" class="link-light text-decoration-none ms-1" href="${f.base}?author=$Author"""")
        byAuthor must contain(
          s"""id="author-filter-remove" class="link-light text-decoration-none ms-1" href="${f.base}?monument=07-101-0001"""")
        // the region menu counts the monument's files only
        regionCounts(byAuthor, f.admin)._1 === Map("07" -> 2)
        // the large view moves among them
        val (code, large) = get(s"${f.base}/${f.p(1)}?author=$Author&monument=07-101-0001", f.admin)
        code === OK
        large must contain(s"${f.base}/${f.p(2)}?author=$Author&amp;monument=07-101-0001")
      }
    }
  }

  "the contest files page for the contest's jurors" should {

    "refuse the contest's juror: page, large view, regions and countries" in {
      testDbApp { implicit app =>
        val f = fixture()
        // the pages: the 403 page with its reference, no file of the contest named, and the
        // suggestion of the juror's round's gallery; the session's contest not switched
        Seq(f.base, s"${f.base}?monument=07-101-0001", s"${f.base}/${f.p(1)}",
          s"${f.base}/${f.p(1)}?monument=07-101-0001").map {
          path =>
            val result = route(app, request(path, f.juror)).get
            val page = contentAsString(result)
            (path, status(result), page.contains("Reference"), tiles(page),
              f.pages.exists(n => page.contains(s"F$n.jpg")),
              page.contains(s"/gallery/round/${f.round}/user/${f.juror.getId}/page/1"),
              session(result).get(Secured.CurrentContestId))
        } === Seq(f.base, s"${f.base}?monument=07-101-0001", s"${f.base}/${f.p(1)}",
          s"${f.base}/${f.p(1)}?monument=07-101-0001")
          .map(path => (path, FORBIDDEN, true, Nil, false, true, None))
        // the menus, a script's: JSON 403 with a reference, no region or file
        Seq(s"${f.base}/regions", s"${f.base}/countries", s"${f.base}/regions?monument=07-101-0001").map { path =>
          val result = script(path, f.juror)
          (status(result), (contentAsJson(result) \ "error").asOpt[String],
            (contentAsJson(result) \ "reference").asOpt[String].nonEmpty,
            contentAsString(result).contains("regions"))
        } === Seq.fill(3)((FORBIDDEN, Some("forbidden"), true, false))
      }
    }

    "refuse a juror of several contests another of theirs, without switching the session's contest" in {
      testDbApp { implicit app =>
        val f = fixture()
        val both = stranger() // a juror of another contest, the session's
        TestData.addMembership(both.getId, f.contest.getId, "jury")
        val result = route(app,
          request(f.base, both).withSession(Secured.UserName -> both.email,
            Secured.CurrentContestId -> both.contestId.get.toString))
          .get
        status(result) === FORBIDDEN
        tiles(contentAsString(result)) === Nil
        session(result).get(Secured.CurrentContestId) must not(beSome(f.contest.getId.toString))
        val regions = route(app,
          request(s"${f.base}/regions", both).withSession(Secured.UserName -> both.email,
            Secured.CurrentContestId -> both.contestId.get.toString).withHeaders("X-Requested-With" -> "XMLHttpRequest"))
          .get
        status(regions) === FORBIDDEN
        session(regions).get(Secured.CurrentContestId) must not(beSome(f.contest.getId.toString))
      }
    }

    "refuse an inactive membership of the contest, no role or one without access, on the page, its menus and large view" in {
      testDbApp { implicit app =>
        val f = fixture()
        // a former juror ("no": the edit form's no role), and a board member (a role without access)
        val former = stranger()
        TestData.addMembership(former.getId, f.contest.getId, User.NO_ROLE)
        val board = TestData.createAccount(User("board", Unique.email("board"), None, Set("jury"),
          contestId = newContest().id))
        TestData.addMembership(board.getId, f.contest.getId, User.BOARD_ROLE)
        Seq(former, board).flatMap { u =>
          Seq(status(route(app, request(f.base, u)).get), status(route(app, request(s"${f.base}/${f.p(1)}", u)).get),
            status(script(s"${f.base}/regions", u)))
        } === Seq.fill(6)(FORBIDDEN)
      }
    }

    "refuse a juror of another contest, its page, menus and large view" in {
      testDbApp { implicit app =>
        val f = fixture()
        val other = stranger()
        status(route(app, request(s"${f.base}?monument=07-101-0001", other)).get) === FORBIDDEN
        status(route(app, request(s"${f.base}/${f.p(1)}", other)).get) === FORBIDDEN
        status(script(s"${f.base}/regions", other)) === FORBIDDEN
        status(script(s"${f.base}/countries", other)) === FORBIDDEN
      }
    }

    "leave the organizers' and admins' page as it was" in {
      testDbApp { implicit app =>
        val f = fixture()
        Seq(f.admin, f.organizer).map { u =>
          val (code, page) = get(f.base, u)
          (code, tiles(page), page.contains("file-tabs"), page.contains("All files<span class=\"wlx-count\"> 6</span>"),
            page.contains("Deleted on Commons<span class=\"wlx-count\"> 1</span>"))
        } === Seq.fill(2)((OK, f.pages.toList, true, true, true))
        get(s"${f.base}?deleted=true", f.organizer)._2 must contain("wlx-deleted-label")
      }
    }
  }
}
