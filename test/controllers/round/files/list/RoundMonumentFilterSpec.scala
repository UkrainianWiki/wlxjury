package controllers
package round.files.list

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.scalawiki.wlx.dto.Monument
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import testkit.TestData
import testkit.{ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image, Vote}

import scala.concurrent.Future

/** A round's lists by monument through the router (`monument=`, the round filters proposal v4,
  * PR-2): the chip, the tabs within it, no region menu, the large view's chip and its monument
  * card's line, votes that stay within it, and the refusals, which are the gallery's as without it.
  */
class RoundMonumentFilterSpec extends ScopedAppDbSpec {

  private case class Fixture(contest: ContestJury, round: Round, juror: User, juror2: User, organizer: User,
      base: Long, m: String) {
    def gallery(user: Long, query: String = ""): String = s"/gallery/round/${round.getId}/user/$user/page/1$query"

    /** File `n`'s large view. */
    def large(user: Long, n: Long, query: String = ""): String =
      s"/large/round/${round.getId}/user/$user/pageid/${p(n)}$query"

    /** The page id of file `n` (1 to 7): `base + n`, from page ids [[Unique]] allocated for the example. */
    def p(n: Long): Long = base + n

    /** The file number of a page id. */
    def n(pageId: Long): Long = pageId - base
  }

  /** The vote form's field naming the page's rating, the round's (every vote names it). */
  private def pageRates(f: Fixture): (String, String) = LargeViewController.RatesField -> f.round.rates.id.toString

  /** A contest of monuments with an open yes/no round, its files 1 to 7 ([[Fixture.p]]). Monument `m` (a row in the monument list, the example's own):
    * files 1, 2 and 3 the juror's (2 selected), 7 the second juror's; 4 of 07-101-0002 and 5, 6 of
    * 07-101-9999 (neither in a monument list), the juror's; the second juror also has 1.
    */
  private def fixture(): Fixture = {
    implicit val contest: ContestJury = newContest()
    def user(name: String, role: String) =
      TestData.createAccount(User(name, Unique.email(name), None, Set(role), contestId = contest.id))
    val (juror, juror2, organizer) = (user("juror", "jury"), user("juror2", "jury"), user("organizer", "organizer"))
    sql"UPDATE contest_jury SET monument_id_template = 'UkrainianMonument' WHERE id = ${contest.getId}".update()
    // the example's own monument of region 07 (monument.id is unique, its upsert the whole JVM's), not another spec's
    // 07-101-0001, sorted as it was before 07-101-0002 and 07-101-9999
    val m = s"07-101-0001-${Unique.next()}"
    TestData.insertMonuments(Seq(Monument(page = "Lists", id = m, name = "Castle")))
    val monuments =
      Map(1L -> m, 2L -> m, 3L -> m, 7L -> m, 4L -> "07-101-0002", 5L -> "07-101-9999", 6L -> "07-101-9999")
    val base = Unique.pageIds(7).head - 1
    val images = (1L to 7L).map(id =>
      id -> Image(base + id, s"File:Image${base + id}.jpg", None, None, 640, 480, monuments.get(id))).toMap
    TestData.insertImages(images.values.toSeq.sortBy(_.pageId))
    val round =
      TestData.insertRound(Round(None, 1, Some("Main"), contest.getId, rates = Round.binaryRound, active = true))
    TestData.addRoundUsers(round, Seq(juror, juror2).map(j => RoundUser(round.getId, j.getId, "jury", active = true)))
    // each vote with its file's monument id, as the distribution writes it (vote.monument_id, V48)
    TestData.insertVotes(Seq(1L -> 0, 2L -> 1, 3L -> 0, 4L -> 0, 5L -> 0, 6L -> 0).map { case (p, r) =>
      Vote(images(p), juror, round, r)
    } ++ Seq(Vote(images(1L), juror2, round, 0), Vote(images(7L), juror2, round, 0)))
    Fixture(contest, round, juror, juror2, organizer, base, m)
  }

  private def get(path: String, user: User)(implicit app: Application): Future[Result] =
    route(app,
      FakeRequest(GET, path).withSession(Secured.UserName -> user.email).withHeaders(ACCEPT -> "text/html")).get

  private def page(path: String, user: User)(implicit app: Application): String = {
    val result = get(path, user)
    status(result) === OK
    contentAsString(result)
  }

  /** The files a gallery shows, by number. */
  private def tiles(page: String)(implicit f: Fixture): List[Long] =
    """data-page-id="(\d+)"""".r.findAllMatchIn(page).map(m => f.n(m.group(1).toLong)).toList.distinct

  private def href(page: String, id: String): Option[String] =
    s"""id="$id"[^>]*href="([^"]*)"""".r.findFirstMatchIn(page).map(_.group(1).replace("&amp;", "&"))
      .orElse(s"""href="([^"]*)"[^>]*id="$id"""".r.findFirstMatchIn(page).map(_.group(1).replace("&amp;", "&")))

  "a juror's gallery of one monument" should {

    "list only their files of it with a chip in the bar's filter group, the Votes choices counting within it, without the region menu" in {
      testDbApp { implicit app =>
        implicit val f: Fixture = fixture()
        val body = page(f.gallery(f.juror.getId, s"?monument=${f.m}"), f.juror)
        tiles(body) === List(1L, 2L, 3L)
        // the chip in the filter group, where the region menu would be: the id, no count (D9 of
        // the navigation proposal v3: the pager and the Votes menu have it), then the order group
        val doc = Jsoup.parse(body)
        doc.select(".wlx-nav-filters #monument-filter .wlx-chip-text").text === s"Monument: ${f.m}"
        doc.select(".wlx-nav-groups > ul").eachAttr("class").toArray.toSeq.map(
          _.toString.split(" ").find(_.startsWith("wlx-nav-")).get) ===
          // the pager's group (one page: the Loading files menu), the jurors' Help last (HelpLinks)
          Seq("wlx-nav-filters", "wlx-nav-order", "wlx-nav-pager", "wlx-nav-help")
        doc.select(".wlx-nav-order").hasClass("border-start") must beTrue
        doc.select("#monument-page-link").attr("aria-label") === "The monument's page"
        doc.select("#monument-filter-remove").attr("aria-label") === "Show the files of all monuments"
        href(body, "monument-filter-remove") must beSome(f.gallery(f.juror.getId, "?sort=file"))
        href(body, "monument-page-link") must beSome(
          s"/monuments/id/${f.m}?contest=${f.contest.getId}&round=${f.round.getId}")
        body must contain("""All <span class="wlx-menu-count">3</span>""")
        body must contain("""Unrated <span class="wlx-menu-count">2</span>""")
        body must contain("""Selected <span class="wlx-menu-count">1</span>""")
        body must contain(s"filter=unrated&amp;monument=${f.m}&amp;sort=file")
        body must not contain """id="regionmenu""""
        // the same gallery without the filter has the region menu, and all the juror's files
        val plain = page(f.gallery(f.juror.getId), f.juror)
        plain must contain("""id="regionmenu"""")
        plain must contain("""All <span class="wlx-menu-count">6</span>""")
        // a region in the path is dropped by the filter
        tiles(
          page(s"/gallery/round/${f.round.getId}/user/${f.juror.getId}/region/14/page/1?monument=${f.m}", f.juror)) ===
          List(1L, 2L, 3L)
        // a monument without a monument row: the chip without the monument page's link
        val bare = page(f.gallery(f.juror.getId, "?monument=07-101-9999"), f.juror)
        tiles(bare) === List(5L, 6L)
        bare must not contain "monument-page-link"
      }
    }

    "refuse it as without it: another juror's votes, all the jurors', another contest's round, a round being created" in {
      testDbApp { implicit app =>
        implicit val f: Fixture = fixture()
        val q = s"?monument=${f.m}"
        val other = newContest()
        val foreign = TestData.insertRound(Round(None, 1, None, other.getId, active = true))
        status(get(f.gallery(f.juror2.getId, q), f.juror)) === FORBIDDEN
        status(get(f.gallery(0, q), f.juror)) === FORBIDDEN
        status(get(s"/gallery/round/${foreign.getId}/user/${f.juror.getId}/page/1$q", f.juror)) === FORBIDDEN
        status(get(f.large(f.juror2.getId, 7L, q), f.juror)) === FORBIDDEN
        // never another juror's file of the monument in their own list
        tiles(page(f.gallery(f.juror.getId, q), f.juror)) must not contain 7L
        sql"UPDATE round SET distributing = 1 WHERE id = ${f.round.getId}".update()
        // its juror: the round's state page, without its files (DG7 of the support diagnostics plan)
        val creating = get(f.gallery(f.juror.getId, q), f.juror)
        status(creating) === OK
        tiles(contentAsString(creating)) must beEmpty
      }
    }

    "list all the jurors' files of it for an organizer, and refuse a user who isn't a juror of the round as without it" in {
      testDbApp { implicit app =>
        implicit val f: Fixture = fixture()
        val body = page(f.gallery(0, s"?monument=${f.m}"), f.organizer)
        tiles(body).sorted === List(1L, 2L, 3L, 7L)
        Jsoup.parse(body).select(
          ".wlx-nav-filters #monument-filter .wlx-chip-text").text === s"Monument: ${f.m}"
        tiles(page(f.gallery(f.juror.getId, s"?monument=${f.m}"), f.organizer)).sorted === List(1L, 2L, 3L)
        status(get(f.gallery(f.organizer.getId, s"?monument=${f.m}"), f.organizer)) ===
          status(get(f.gallery(f.organizer.getId), f.organizer))
      }
    }
  }

  "a large view in a list of one monument" should {

    "show the compact chip, move and vote within it by paths" in {
      testDbApp { implicit app =>
        implicit val f: Fixture = fixture()
        val body = page(f.large(f.juror.getId, 1L, s"?monument=${f.m}&sort=file"), f.juror)
        body must contain("""id="monument-filter"""")
        body must contain(s"Monument: ${f.m}")
        href(body, "monument-filter-remove") must beSome(f.large(f.juror.getId, 1L, "?sort=file"))
        // no gallery link into the list it already is: the card's line is the id and the page
        body must not contain "monument-round-list"
        body must contain(s"""<span id="monument-id">${f.m}</span> &middot; <a id="monument-page"""")
        body must contain(s"""data-nav="down" href="${f.large(f.juror.getId, 2L, s"?monument=${f.m}&amp;sort=file")}"""")
        // a vote for the monument's last file goes on to the one before it, by a path
        val vote = route(app,
          FakeRequest(POST, s"/large/round/${f.round.getId}/pageid/${f.p(3)}/select/1?monument=${f.m}&sort=file")
            .withSession(Secured.UserName -> f.juror.email).withFormUrlEncodedBody(pageRates(f)).withCSRFToken)
          .get
        redirectLocation(vote) must beSome(f.large(f.juror.getId, 2L, s"?monument=${f.m}&sort=file"))
        // a file of another monument: the filtered list's first page
        val outside = get(f.large(f.juror.getId, 4L, s"?monument=${f.m}&sort=file"), f.juror)
        status(outside) === SEE_OTHER
        redirectLocation(outside) must beSome(f.gallery(f.juror.getId, s"?monument=${f.m}&sort=file"))
      }
    }

    "send a vote in a stopped round to the first page of the same list, its tab, order and monument kept" in {
      testDbApp { implicit app =>
        implicit val f: Fixture = fixture()
        sql"UPDATE round SET active = 0 WHERE id = ${f.round.getId}".update()
        val vote = route(app,
          FakeRequest(POST,
            s"/large/round/${f.round.getId}/pageid/${f.p(1)}/select/1?filter=unrated&monument=${f.m}&sort=latest-vote")
            .withSession(Secured.UserName -> f.juror.email).withFormUrlEncodedBody(pageRates(f)).withCSRFToken)
          .get
        status(vote) === SEE_OTHER
        redirectLocation(vote) must beSome(f.gallery(f.juror.getId, s"?filter=unrated&monument=${f.m}&sort=latest-vote"))
        // nothing voted
        VoteJdbc.findBy(f.p(1), f.juror.getId, f.round.getId).map(_.rate) must beSome(0)
      }
    }

    "link the gallery of its file's monument from the card's line, a minimal card without a monument row" in {
      testDbApp { implicit app =>
        implicit val f: Fixture = fixture()
        val body = page(f.large(f.juror.getId, 1L, "?sort=file"), f.juror)
        href(body, "monument-round-list") must beSome(f.gallery(f.juror.getId, s"?monument=${f.m}&sort=file"))
        body must contain("""Gallery<span class="wlx-count"> 3</span></a>""")
        href(body, "monument-page") must beSome(
          s"/monuments/id/${f.m}?contest=${f.contest.getId}&round=${f.round.getId}")
        // a juror's card links the round's list and the monument page, never the contest's files
        body must not contain "/contest/"
        // the tab is kept: on the unrated tab, 2 (selected) is off it
        val unrated = page(f.large(f.juror.getId, 1L, "?filter=unrated&sort=file"), f.juror)
        href(unrated, "monument-round-list") must beSome(
          f.gallery(f.juror.getId, s"?filter=unrated&monument=${f.m}&sort=file"))
        unrated must contain("""Gallery<span class="wlx-count"> 2</span></a>""")
        // without a monument row: the id and the gallery, no monument page
        val bare = page(f.large(f.juror.getId, 5L, "?sort=file"), f.juror)
        bare must contain("""<span id="monument-id">07-101-9999</span> &middot; <a id="monument-round-list"""")
        href(bare, "monument-round-list") must beSome(f.gallery(f.juror.getId, "?monument=07-101-9999&sort=file"))
        bare must not contain """id="monument-page""""
        // the only file of its monument in the list: no gallery part
        val only = page(f.large(f.juror.getId, 4L, "?sort=file"), f.juror)
        only must not contain "monument-round-list"
        only must contain("""id="monument-id"""")
        // filtered to a monument without a row: just its id
        page(f.large(f.juror.getId, 5L, "?monument=07-101-9999&sort=file"), f.juror) must
          contain("""<span id="monument-id">07-101-9999</span></div>""")
      }
    }
  }
}
