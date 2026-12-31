package controllers
package gallery

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.scalawiki.wlx.dto.Monument
import play.api.Application
import play.api.i18n.{Lang, Messages, MessagesApi, MessagesImpl}
import play.api.mvc.{Flash, Request}
import play.api.test.FakeRequest
import play.api.test.Helpers._
import scalikejdbc._
import services.imports.DeletedFiles
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.TestData._
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}
import views.ExternalLinksCheck

/** The monument page (decisions D5-D8 of 2026-11-13): the public list data for every signed-in
  * user; the monument's files in a contest and round only where the user may see them, checked
  * server-side; never an author or another juror's files. A juror gets the round line only, linking
  * their own gallery with the monument (the maintainer's decision of 2026-11-14). And the
  * monuments' entry.
  */
class MonumentControllerSpec extends ScopedAppDbSpec {

  private val Author = "SecretAuthor"

  /** The example's monuments' ids, in the lists' form (NN-NNN-NNNN), from a block of 9000-9899, which no other spec
    * uses (9999 is this spec's missing monument): the monument table is keyed by id, so each example's are its own,
    * beside the spec's other examples, which run at once, and a spec in flight that may write a row of the same id
    * (the parallel-tests plan's specs-ab: GroupedListSpec's 07-101-0001, named by its id, replaced this spec's name).
    * The monument and the nomination's.
    */
  private def monumentIds(): (String, String) = {
    val block = Unique.monuments(9000 until 9900)
    (block("07-101-0001"), block("99-101-0002"))
  }

  /** `id` and `nomination`: the example's monuments' ids ([[monumentIds]]). */
  private case class Fixture(contest: ContestJury, admin: User, organizer: User, juror: User, juror2: User,
      root: User, round: Long, otherRound: Long, foreignRound: Long, firstFile: Long, id: String, nomination: String)

  /** The monument (a regional id, with a Commons category and a Wikidata item) and one of a
    * nomination's (an id of its own, neither). In the contest's category, the monument's files 1,
    * 2 (deleted on Commons) and 5, and 3 of another monument; all by the secret author. In an open
    * round, the juror has 1 and 3, the second juror 5; another open round has only the second
    * juror; a round of another contest.
    */
  private def fixture(): Fixture = {
    implicit val contest: ContestJury = newContest()
    val Seq(admin, organizer, juror) = Seq("admin", "organizer", "jury").map(role => createUser(role, role, contest.id))
    val juror2 = createUser("jury2", "jury", contest.id)
    val root = createUser("root", "root", None)
    val (id, nomination) = monumentIds()
    TestData.insertMonuments(Seq(
      Monument(page = "Вікіпедія:Вікі любить пам'ятки/Волинська область", id = id, name = "[[Замок Любарта]]",
        city = Some("[[Луцьк]]"), place = Some("вул. Кафедральна, 1"), year = Some("XIV ст."), typ = Some("А-нац"),
        gallery = Some("Lubart's Castle"), otherParams = Map("wikidata" -> "Q1229950")),
      Monument(page = "Вікіпедія:Вікі любить пам'ятки/Єврейська спадщина", id = nomination, name = "Synagogue")
    ))
    def image(id: Long, monument: String) =
      Image(id, s"File:F$id.jpg", None, None, 800, 600, monumentId = Some(monument), author = Some(Author))
    val Seq(p1, p2, p3, p5) = Unique.pageIds(4)
    val images = Seq(image(p1, id), image(p2, id), image(p3, "07-101-0002"), image(p5, id))
    TestData.insertImages(images)
    val round = TestData.insertRound(Round(None, 1, Some("Main"), contest.getId, createdAt = now, active = true))
    addJurors(round, juror, juror2)
    Seq(p1 -> juror, p3 -> juror, p5 -> juror2).foreach { case (p, j) =>
      TestData.insertVote(p, rate = 0, juryId = j.getId, roundId = round.getId)
    }
    val otherRound = TestData.insertRound(Round(None, 2, Some("Other"), contest.getId, createdAt = now, active = true))
    addJurors(otherRound, juror2)
    TestData.insertVote(p5, rate = 0, juryId = juror2.getId, roundId = otherRound.getId)
    val foreign = newContest()
    val foreignRound = TestData.insertRound(Round(None, 1, None, foreign.getId, createdAt = now, active = true))
    addToContestCategory(contest.getId, images)
    DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(p2)))
    Fixture(contest, admin, organizer, juror, juror2, root, round.getId, otherRound.getId, foreignRound.getId, p1, id,
      nomination)
  }

  private def get(path: String, user: User)(implicit app: Application): (Int, String) = {
    val result = route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email)).get
    (status(result), contentAsString(result))
  }

  private def page(f: Fixture, user: User, query: String = "")(implicit app: Application): String = {
    val (code, body) = get(s"/monuments/id/${f.id}$query", user)
    code === OK
    body
  }

  /** The files line's text, tags dropped and spaces joined; None without one. */
  private def files(body: String): Option[String] =
    """(?s)<dd class="col-sm-10" id="monument-files">(.*?)</dd>""".r.findFirstMatchIn(body)
      .map(_.group(1).replaceAll("<[^>]*>", "").replace("&rarr;", "→").replaceAll("\\s+", " ").trim)

  /** The round line's link: the round's list with only the monument's files; None without one. */
  private def roundLink(body: String): Option[String] =
    """<a id="monument-round-files" href="([^"]*)"""".r.findFirstMatchIn(body).map(_.group(1).replace("&amp;", "&"))

  private def contestQuery(f: Fixture, round: Option[Long]) =
    s"?contest=${f.contest.getId}" + round.fold("")(r => s"&round=$r")

  "the monument lists [A-13]" should {
    "send a visitor who isn't signed in to the login page" in {
      testDbApp { implicit app =>
        val (id, _) = monumentIds()
        Seq("/monuments", s"/monuments/id/$id").map { path =>
          val result = route(app, FakeRequest("GET", path)).get
          (status(result), redirectLocation(result))
        } === Seq("/monuments", s"/monuments/id/$id")
          .map(path => (SEE_OTHER, Some(routes.LoginController.login(Some(path)).url)))
      }
    }
  }

  "a monument's page" should {

    "show the list's data and links to everyone signed in, without files out of a contest" in {
      testDbApp { implicit app =>
        val f = fixture()
        val body = page(f, f.juror)
        // the name's last character in the span with the link's mark (views.ExternalLinks.marked)
        Jsoup.parse(body).select("h1").text must contain("Замок Любарта")
        // a link that leaves the tool: a new tab, Wikipedia's mark after its text (snippets/externalMark)
        body must contain(
          """<a href="https://uk.wikipedia.org/wiki/%D0%9B%D1%83%D1%86%D1%8C%D0%BA" target="_blank" rel="noopener">Луць<span class="wlx-ext-nowrap">к<span class="wlx-ext-tail">&nbsp;<span class="wlx-ext-mark" data-site="wikipedia" aria-hidden="true">""")
        body must contain("вул. Кафедральна, 1")
        body must contain(s"${f.id} · А-нац · XIV ст.")
        // the list's row: its id is the anchor of the regional lists' rows
        """id="monument-list-link" href="([^"]*)"""".r.findFirstMatchIn(body).map(_.group(1)) must
          beSome(MonumentPage.wikiUrl("uk.wikipedia.org",
            "Вікіпедія:Вікі любить пам'ятки/Волинська область") + s"#${f.id}")
        body must contain(
          """href="https://uk.wikipedia.org/wiki/%D0%92%D1%96%D0%BA%D1%96%D0%BF%D0%B5%D0%B4%D1%96%D1%8F:""")
        body must contain(
          s"/%D0%92%D0%BE%D0%BB%D0%B8%D0%BD%D1%81%D1%8C%D0%BA%D0%B0_%D0%BE%D0%B1%D0%BB%D0%B0%D1%81%D1%82%D1%8C#${f.id}\"")
        body must contain(
          s""" #${f.id.init}<span class="wlx-ext-nowrap">${f.id.last}<span class="wlx-ext-tail">&nbsp;<span class="wlx-ext-mark" data-site="wikipedia" aria-hidden="true">""")
        body must contain(
          """id="monument-commons-link" href="https://commons.wikimedia.org/wiki/Category:Lubart%27s_Castle"""")
        body must contain("""id="monument-wikidata-link" href="https://www.wikidata.org/wiki/Q1229950"""")
        // every link that leaves the tool: a new tab, its site's mark (the list's, Commons', Wikidata's)
        val doc = Jsoup.parse(body)
        ExternalLinksCheck.problems(doc) must beEmpty
        ExternalLinksCheck.sites(doc) === Set("wikipedia", "commons", "wikidata")
        // no contest: no files
        body must not contain "monument-files"
        body must not contain Author
        // the same for an organizer and root without a contest
        Seq(f.organizer, f.root).map(u => files(page(f, u))) === Seq(None, None)
      }
    }

    "link a nomination's list without an anchor, and leave out a category or item it doesn't have" in {
      testDbApp { implicit app =>
        val f = fixture()
        val (code, body) = get(s"/monuments/id/${f.nomination}", f.juror)
        code === OK
        body must contain("Synagogue")
        """id="monument-list-link" href="([^"]*)"""".r.findFirstMatchIn(body).map(_.group(1)) must
          beSome(MonumentPage.wikiUrl("uk.wikipedia.org", "Вікіпедія:Вікі любить пам'ятки/Єврейська спадщина"))
        body must not contain s"#${f.nomination}"
        body must not contain "monument-commons-link"
        body must not contain "monument-wikidata-link"
      }
    }

    "be a 404 for an unknown monument" in {
      testDbApp { implicit app =>
        val f = fixture()
        val (code, body) = get("/monuments/id/07-101-9999", f.organizer)
        code === NOT_FOUND
        body must contain("There is no monument with this id.")
      }
    }

    "count the contest's and the round's files for organizers, admins and root, linking the contest's and all the jurors' list" in {
      testDbApp { implicit app =>
        val f = fixture()
        val expected = Some("In the contest: 3 → · In round “Main”: 2 →")
        Seq(f.organizer, f.admin, f.root).map(u => files(page(f, u, contestQuery(f, Some(f.round))))) === Seq.fill(3)(
          expected)
        val body = page(f, f.organizer, contestQuery(f, Some(f.round)))
        body must contain(
          s"""id="monument-contest-files" href="/contest/${f.contest.getId}/files?monument=${f.id}"""")
        // the round's list of all the jurors' votes (0), in its default order, with the monument
        roundLink(body) must beSome(s"/gallery/round/${f.round}/user/0/page/1?monument=${f.id}&sort=rate")
        // the round alone gives its contest
        files(page(f, f.organizer, s"?round=${f.round}")) === expected
      }
    }

    "count only a juror's own files in the round, linking their gallery; no contest count" in {
      testDbApp { implicit app =>
        val f = fixture()
        val body = page(f, f.juror, contestQuery(f, Some(f.round)))
        files(body) === Some("In round “Main”: 1 (yours) →")
        // their own gallery (their id, never 0), in their order, with the monument
        roundLink(body) must beSome(
          s"/gallery/round/${f.round}/user/${f.juror.getId}/page/1?monument=${f.id}&sort=file")
        body must not contain "monument-contest-files"
        // no link to the contest files page anywhere on a juror's page
        body must not contain "/contest/"
        body must not contain Author
        files(page(f, f.juror2, contestQuery(f, Some(f.round)))) === Some("In round “Main”: 1 (yours) →")
        roundLink(page(f, f.juror2, contestQuery(f, Some(f.round)))) must
          beSome(s"/gallery/round/${f.round}/user/${f.juror2.getId}/page/1?monument=${f.id}&sort=file")
        files(page(f, f.juror2, contestQuery(f, Some(f.otherRound)))) === Some("In round “Other”: 1 (yours) →")
      }
    }

    "show a juror's round without the monument's files as a count without a link" in {
      testDbApp { implicit app =>
        val f = fixture()
        val (code, body) = get(s"/monuments/id/${f.nomination}${contestQuery(f, Some(f.round))}", f.juror)
        code === OK
        files(body) === Some("In round “Main”: 0 (yours)")
        roundLink(body) must beNone
        body must not contain s"monument=${f.nomination}"
      }
    }

    "leave out a round the juror isn't in, a round of another contest, and an unknown one" in {
      testDbApp { implicit app =>
        val f = fixture()
        // the juror isn't in the other round: no count of its files, and no contest count for a
        // juror, so no files row at all
        files(page(f, f.juror, contestQuery(f, Some(f.otherRound)))) === None
        files(page(f, f.organizer, contestQuery(f, Some(f.foreignRound)))) === Some("In the contest: 3 →")
        // 999999: below the ids the database assigns (from 1,000,000), so no round has it
        files(page(f, f.organizer, contestQuery(f, Some(999999L)))) === Some("In the contest: 3 →")
        // a round being created is hidden from its jurors
        sql"UPDATE round SET distributing = 1 WHERE id = ${f.round}".update()
        files(page(f, f.juror, contestQuery(f, Some(f.round)))) === None
      }
    }

    "show no files to a juror of another contest, nor for an unknown contest or a round of another" in {
      testDbApp { implicit app =>
        val f = fixture()
        val stranger =
          TestData.createAccount(
            User("stranger", Unique.email("stranger"), None, Set("jury"), contestId = newContest().id))
        files(page(f, stranger, contestQuery(f, Some(f.round)))) === None
        files(page(f, stranger, s"?round=${f.round}")) === None
        files(page(f, f.organizer, "?contest=999999")) === None
        files(page(f, f.organizer, s"?round=${f.foreignRound}")) === None
        files(page(f, f.juror, s"?contest=${f.contest.getId}&round=${f.foreignRound}")) === None
        files(page(f, f.juror, s"?contest=${f.contest.getId}")) === None
      }
    }

    "show no files to an inactive membership of the contest, no role or one without access" in {
      testDbApp { implicit app =>
        val f = fixture()
        val former =
          TestData.createAccount(
            User("former", Unique.email("former"), None, Set("jury"), contestId = newContest().id))
        TestData.addMembership(former.getId, f.contest.getId, User.NO_ROLE)
        val board =
          TestData.createAccount(
            User("board", Unique.email("board"), None, Set("jury"), contestId = newContest().id))
        TestData.addMembership(board.getId, f.contest.getId, User.BOARD_ROLE)
        Seq(former, board).map(u => files(page(f, u, contestQuery(f, Some(f.round))))) === Seq(None, None)
      }
    }

    "count in another of a juror's contests than the session's, the round line only, without switching to it" in {
      testDbApp { implicit app =>
        val f = fixture()
        val bothContest = newContest()
        val both =
          TestData.createAccount(User("both", Unique.email("both"), None, Set("jury"), contestId = bothContest.id))
        TestData.addMembership(both.getId, f.contest.getId, "jury")
        TestData.addRoundUsers(Round.findById(f.round).get, Seq(RoundUser(f.round, both.getId, "jury", active = true)))
        TestData.insertVote(f.firstFile, rate = 0, juryId = both.getId, roundId = f.round)
        val result = route(app,
          FakeRequest(GET, s"/monuments/id/${f.id}${contestQuery(f, Some(f.round))}")
            .withSession(Secured.UserName -> both.email, Secured.CurrentContestId -> bothContest.getId.toString))
          .get
        status(result) === OK
        files(contentAsString(result)) === Some("In round “Main”: 1 (yours) →")
        roundLink(contentAsString(result)) must
          beSome(s"/gallery/round/${f.round}/user/${both.getId}/page/1?monument=${f.id}&sort=file")
        session(result).get(Secured.CurrentContestId) must not(beSome(f.contest.getId.toString)) // still bothContest
      }
    }

    "show a contest without the monument's files as a count without a link" in {
      testDbApp { implicit app =>
        val f = fixture()
        val (code, body) = get(s"/monuments/id/${f.nomination}${contestQuery(f, Some(f.round))}", f.organizer)
        code === OK
        files(body) === Some("In the contest: 0 · In round “Main”: 0")
        body must not contain "files?monument="
      }
    }
  }

  "the monuments' entry" should {
    "open a monument by its id, and say when there is none" in {
      testDbApp { implicit app =>
        val f = fixture()
        val (code, form) = get("/monuments", f.juror)
        code === OK
        form must contain("""<input id="monument-id" name="id"""")
        val found =
          route(app, FakeRequest(GET, s"/monuments?id=+${f.id}+").withSession(Secured.UserName -> f.juror.email)).get
        status(found) === SEE_OTHER
        redirectLocation(found) must beSome(s"/monuments/id/${f.id}")
        val (missing, body) = get("/monuments?id=07-000-0000", f.juror)
        missing === NOT_FOUND
        body must contain("There is no monument 07-000-0000.")
      }
    }
  }

  "a monument card's link" should {
    "open the monument's page in the round's contest and round" in {
      testDbApp { implicit app =>
        val f = fixture()
        val monument = MonumentJdbc.find(f.id)
        implicit val messages: Messages = MessagesImpl(Lang("en"),
          app.injector.instanceOf[MessagesApi])
        implicit val request: Request[Any] = FakeRequest()
        implicit val flash: Flash = Flash()
        val image = Image(1, "File:F1.jpg", None, None, 800, 600, monumentId = Some(f.id))
        views.html.large.monumentInfo(image, monument, f.contest.id, Some(f.round)).body must
          contain(s"""<span id="monument-id">${f.id}</span> &middot; <a id="monument-page" href="/monuments/id/${f.id}?contest=${f.contest.getId}&amp;round=${f.round}" title="Monument page">Page &rarr;</a></div>""")
        views.html.large.monumentInfo(image, monument).body must
          contain(s"""id="monument-page" href="/monuments/id/${f.id}" title="Monument page">""")
      }
    }

    "carry one line: the id, the gallery unless filtered or the only file, the page; a minimal card without a monument row" in {
      testDbApp { implicit app =>
        val f = fixture()
        val monument = MonumentJdbc.find(f.id)
        implicit val messages: Messages = MessagesImpl(Lang("en"),
          app.injector.instanceOf[MessagesApi])
        implicit val request: Request[Any] = FakeRequest()
        implicit val flash: Flash = Flash()
        val image = Image(1, "File:F1.jpg", None, None, 800, 600, monumentId = Some(f.id))
        val page =
          s"""<a id="monument-page" href="/monuments/id/${f.id}?contest=${f.contest.getId}&amp;round=${f.round}" title="Monument page">Page &rarr;</a>"""
        val linked = views.html.large.monumentInfo(image, monument, f.contest.id, Some(f.round),
          Some(MonumentLine(f.id, 3, Some(s"/gallery/round/1/user/2/page/1?monument=${f.id}&sort=file")))).body
        linked must contain(
          s"""<span id="monument-id">${f.id}</span> &middot; <a id="monument-round-list" href="/gallery/round/1/user/2/page/1?monument=${f.id}&amp;sort=file" title="Show only this monument&#x27;s photos in the gallery">Gallery<span class="wlx-count"> 3</span></a> &middot; """ + page)
        // the id once, "Monument" nowhere
        linked.split(s"${f.id}</span>").length === 2
        linked must not contain "Monument 07"
        // the only file: the id and the page
        val only = views.html.large.monumentInfo(image, monument, f.contest.id, Some(f.round),
          Some(MonumentLine(f.id, 1, None))).body
        only must contain(s"""<span id="monument-id">${f.id}</span> &middot; """ + page)
        only must not contain "monument-round-list"
        // the list already filtered to the monument (no line): the id and the page
        val filtered =
          views.html.large.monumentInfo(image, monument, f.contest.id, Some(f.round), None, Some(f.id)).body
        filtered must contain(s"""<span id="monument-id">${f.id}</span> &middot; """ + page)
        filtered must not contain "monument-round-list"
        // a monument without a row: its id and the gallery, no monument page (a 404 without a row)
        val bare = Image(9, "File:F9.jpg", None, None, 800, 600, monumentId = Some("07-101-9999"))
        val minimal = views.html.large.monumentInfo(bare, None, f.contest.id, Some(f.round),
          Some(MonumentLine("07-101-9999", 2, Some("/x")))).body
        minimal must contain("""id="monument-card"""")
        minimal must contain(
          """<span id="monument-id">07-101-9999</span> &middot; <a id="monument-round-list" href="/x" title="Show only this monument&#x27;s photos in the gallery">Gallery<span class="wlx-count"> 2</span></a></div>""")
        minimal must not contain "monument-page"
        // its only file, or the list filtered to it: just the id
        views.html.large.monumentInfo(bare, None, f.contest.id, Some(f.round),
          Some(MonumentLine("07-101-9999", 1, None))).body must
          contain("""<span id="monument-id">07-101-9999</span></div>""")
        views.html.large.monumentInfo(bare, None, f.contest.id, Some(f.round), None, Some("07-101-9999")).body must
          contain("""<span id="monument-id">07-101-9999</span></div>""")
        // filtered to another monument: no card
        views.html.large.monumentInfo(bare, None, f.contest.id, Some(f.round), None,
          Some(f.id)).body must not contain "monument-card"
        views.html.large.monumentInfo(bare, None, f.contest.id, Some(f.round)).body must not contain "monument-card"
      }
    }
  }
}
