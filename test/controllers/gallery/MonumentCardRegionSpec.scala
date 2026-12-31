package controllers
package gallery

import db.scalikejdbc._
import org.scalawiki.wlx.dto.Monument
import play.api.Application
import play.api.i18n.{Messages, MessagesApi}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.TestRoundServices
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.TestData.addContestFiles
import testkit.TestPasswords
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

/** The region a file's monument card names ([[services.regions.RegionScheme.monumentRegion]]):
  * for a special nomination's own monument (production's `92-232-4801`, the Bulgarian heritage
  * list of Zaporizhzhia Oblast, 2026-11-26) the nomination and the oblast its id carries, on the
  * round review's file page (the reported page) and in a round's large view: one check a page that
  * the contest's scheme reaches the card. How a scheme names any monument, a regional one's region
  * alone included, is [[services.regions.RegionSchemeSpec]]'s.
  */
class MonumentCardRegionSpec extends ScopedAppDbSpec {

  /** The example's two monuments' ids, the nomination's and a regional one, in a block of 8000-8099, which no other
    * spec uses (`Unique.monuments`): the monument table is keyed by id and upserted, and the spec's examples run at
    * once. Their first digits are what the card names: the nomination (92), its oblast (232) and the region (23).
    */
  private def monumentIds(): (String, String) = {
    val block = Unique.monuments(8000 to 8099)
    (block("92-232-0001"), block("23-248-0004"))
  }

  /** What [[setUp]] made: the contest, its round in review and open round, the juror and admin, and the page id of
    * the nomination's monument's file.
    */
  private case class Fixture(contestId: Long, review: Round, open: Round, juror: User, admin: User, nominated: Long)

  /** A WLM Ukraine 2026 contest with two files (the nomination's monument, then a regional one)
    * in its category, both monuments stored; its admin and juror; a round in review and an open
    * round with the juror's votes on both files.
    */
  private def setUp(): Fixture = {
    val contest: ContestJury = TestData.insertContest("Wiki Loves Monuments", 2026, "Ukraine")
    val contestId = contest.getId
    TestDb.setSource(contestId, Some("Images from Wiki Loves Monuments 2026 in Ukraine"))
    val Seq(p1, p2) = Unique.pageIds(2)
    val (nominated, regional) = monumentIds()
    val imgs = Seq(Image(p1, "File:Radolivka.jpg", None, None, 640, 480, Some(nominated)),
      Image(p2, "File:Church.jpg", None, None, 640, 480, Some(regional)))
    addContestFiles(contestId, imgs)
    TestData.insertMonuments(Seq(
      Monument(page = "Вікіпедія:Вікі любить пам'ятки/Болгарська спадщина/Запорізька область", id = nominated,
        name = "Стара церква", city = Some("[[Радолівка]]")),
      Monument(page = "Вікіпедія:Вікі любить пам'ятки/Запорізька область/Приморський район", id = regional,
        name = "Церква", city = Some("[[Приморськ]]"))
    ))
    def member(email: String, role: String) =
      TestData.createAccount(User(email, email, None, Set(role), Some(TestPasswords.secretHash), contest.id))
    val juror = member(Unique.email("juror"), "jury")
    val admin = member(Unique.email("admin"), "admin")
    val review = TestRoundServices.roundService()
      .submit(Round(None, 0, Some("R"), contestId, distribution = 1, active = true), Seq(juror.getId), None,
        review = true)
      .round
    val open = TestData.insertRound(Round(None, 1, Some("Open"), contestId, active = true))
    TestData.addRoundUsers(open, Seq(RoundUser(open.getId, juror.getId, "jury", active = true)))
    Seq(p1, p2).foreach(p => TestData.insertVote(p, rate = 0, juryId = juror.getId, roundId = open.getId))
    Fixture(contestId, roundDao.findById(review.getId).get, open, juror, admin, p1)
  }

  private def get(f: Fixture, user: User, path: String)(implicit app: Application): String = {
    val request = FakeRequest(GET, path)
      .withSession(Secured.UserName -> user.email, Secured.CurrentContestId -> f.contestId.toString).withCSRFToken
    val result = route(app, request).get
    if (status(result) != OK) sys.error(s"$path: ${status(result)}")
    contentAsString(result)
  }

  /** The card's region: its first line's text before the city's link, spaces joined. */
  private def regionLine(body: String): String =
    """(?s)id="monument-card">\s*(.*?), <a """.r.findFirstMatchIn(body).map(_.group(1))
      .getOrElse(sys.error("no monument card")).replaceAll("\\s+", " ").trim

  private def messages(implicit app: Application): Messages =
    app.injector.instanceOf[MessagesApi].preferred(FakeRequest())

  private def oblast(implicit app: Application): String = messages.apply("23").replaceAll("\\s+", " ")

  "a monument card" should {

    "name a nomination's own monument by the nomination and its oblast on the review's file page" in {
      testDbApp { implicit app =>
        val f = setUp()
        regionLine(get(f, f.admin, s"/admin/rounds/${f.review.getId}/files/file/${f.nominated}")) ===
          s"Болгарська спадщина, $oblast"
      }
    }

    "name it the same way in a round's large view" in {
      testDbApp { implicit app =>
        val f = setUp()
        regionLine(get(f, f.juror, s"/large/round/${f.open.getId}/user/${f.juror.getId}/pageid/${f.nominated}")) ===
          s"Болгарська спадщина, $oblast"
      }
    }
  }
}
