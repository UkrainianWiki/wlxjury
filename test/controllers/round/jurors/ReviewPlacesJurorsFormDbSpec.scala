package controllers
package round.jurors

import controllers.round.jurors.ReviewPlacesJurorsFormFixture.setUp
import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, Image}
import scalikejdbc._
import services.TestRoundServices
import services.imports.ContestCountries
import services.places.PlaceScheme
import testkit.{AuthzCast, DbSpec}

/** The shared place scheme ([[PlaceScheme]]) of the round-review improvements of 2026-11-16 on the database, without
  * the Play app: an international contest's countries, a national one's regions, counted one way. The examples that
  * render a page or send a request stay in [[ReviewPlacesJurorsFormSpec]].
  */
class ReviewPlacesJurorsFormDbSpec extends DbSpec {

  private val nationalId = 30L

  "the shared place scheme" should {

    "be countries for an international contest and regions for a national one, counted one way" in {
      val f = setUp()
      createContests(nationalId)
      DB.autoCommit(implicit s =>
        sql"UPDATE contest_jury SET monument_id_template = 'UkrainianMonument' WHERE id = $nationalId".update())
      val national = contestDao.findById(nationalId).get
      val countries = PlaceScheme.of(f.contest)
      (countries must beSome(beAnInstanceOf[PlaceScheme.Countries])) and
        (PlaceScheme.of(national) must beSome(beAnInstanceOf[PlaceScheme.Regions])) and
        (PlaceScheme.byRegions(national) must beTrue) and (PlaceScheme.byCountries(national) must beFalse) and
        (PlaceScheme.byCountries(f.contest) must beTrue) and
        (countries.collect { case c: PlaceScheme.Countries => c.counts(Seq(1L, 2L, 4L, 6L)) } must
          beSome(Map("Armenia" -> 2, "Bénin" -> 1))) and
        (countries.collect { case c: PlaceScheme.Countries => c.filesOf("Bénin") } must beSome(Seq(4L, 5L)))
    }
  }
}

/** The contests, files, accounts and round in review of [[ReviewPlacesJurorsFormSpec]] and
  * [[ReviewPlacesJurorsFormDbSpec]].
  */
private[jurors] object ReviewPlacesJurorsFormFixture extends TestDb {

  val contestId = 10L

  val cast = AuthzCast(contestId, other = 20, jurors = Seq("juror1", "juror2"), root = false)

  final case class Fixture(round: Round, jurors: Seq[User], contest: ContestJury)

  /** Contest 10, international (WLE 2026, no monument ids): files 1-3 in Armenia, 4-5 in Bénin, 6
    * of no country, all in its category; two jurors, an organizer, an admin; a round in review
    * with all six files and no juror. Contest 20 with its own admin.
    */
  def setUp(): Fixture = {
    createContests(contestId, 20)
    DB.autoCommit { implicit s =>
      sql"""UPDATE contest_jury SET name = 'Wiki Loves Earth', country = 'international', year = 2026,
            monument_id_template = NULL WHERE id = $contestId""".update()
    }
    val contest = contestDao.findById(contestId).get
    val imgs = (1L to 6L).map(i => Image(i, s"File:Image$i.jpg", None, None, 640, 480, None))
    imageDao.batchInsert(imgs)
    CategoryLinkJdbc.addToCategory(contest.categoryId.get, imgs)
    val prefix = ContestCountries.prefixes(contest).head
    DB.autoCommit { implicit s =>
      CategoryLinkJdbc.addCountries(Seq(1L, 2L, 3L).map(_ -> (prefix + "Armenia")) ++
        Seq(4L, 5L).map(_ -> (prefix + "Bénin")))
    }
    val jurors = cast.create().jurors
    val round = TestRoundServices.roundService()
      .submit(Round(None, 0, Some("R"), contestId, active = true), Nil, None, review = true).round
    Fixture(roundDao.findById(round.getId).get, jurors, contest)
  }
}
