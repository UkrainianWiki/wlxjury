package controllers
package round.jurors

import controllers.round.jurors.ReviewPlacesJurorsFormFixture.setUp
import db.scalikejdbc._
import scalikejdbc._
import services.TestRoundServices
import services.imports.ContestCountries
import services.places.PlaceScheme
import testkit.TestData.addContestFiles
import testkit.{AuthzCast, ScopedDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

/** The shared place scheme ([[PlaceScheme]]) of the round-review improvements of 2026-11-16 on the database, without
  * the Play app: an international contest's countries, a national one's regions, counted one way. The examples that
  * render a page or send a request stay in [[ReviewPlacesJurorsFormSpec]].
  */
class ReviewPlacesJurorsFormDbSpec extends ScopedDbSpec {

  "the shared place scheme" should {

    "be countries for an international contest and regions for a national one, counted one way" in {
      val f = setUp()
      val nationalId = newContest().getId
      sql"UPDATE contest_jury SET monument_id_template = 'UkrainianMonument' WHERE id = $nationalId".update()
      val national = contestDao.findById(nationalId).get
      val countries = PlaceScheme.of(f.contest)
      (countries must beSome(beAnInstanceOf[PlaceScheme.Countries])) and
        (PlaceScheme.of(national) must beSome(beAnInstanceOf[PlaceScheme.Regions])) and
        (PlaceScheme.byRegions(national) must beTrue) and (PlaceScheme.byCountries(national) must beFalse) and
        (PlaceScheme.byCountries(f.contest) must beTrue) and
        (countries.collect { case c: PlaceScheme.Countries => c.counts(Seq(1, 2, 4, 6).map(f.file)) } must
          beSome(Map("Armenia" -> 2, "Bénin" -> 1))) and
        (countries.collect { case c: PlaceScheme.Countries => c.filesOf("Bénin") } must beSome(Seq(4, 5).map(f.file)))
    }
  }
}

/** The contests, files, accounts and round in review of [[ReviewPlacesJurorsFormSpec]] and
  * [[ReviewPlacesJurorsFormDbSpec]].
  */
private[jurors] object ReviewPlacesJurorsFormFixture extends TestDb {

  /** `files`: the six files' page ids, in order ([[file]]: the n-th, from 1). */
  final case class Fixture(round: Round, jurors: Seq[User], contest: ContestJury, cast: AuthzCast, files: Seq[Long]) {
    def contestId: Long = contest.getId
    def file(n: Int): Long = files(n - 1)
  }

  /** A contest, international (WLE of a year of its own, no monument ids): files 1-3 in Armenia, 4-5 in Bénin, 6
    * of no country, all in its category; two jurors, an organizer, an admin; a round in review
    * with all six files and no juror. Another contest with its own admin.
    */
  def setUp(): Fixture = {
    val Seq(contestId, otherId) = newContests(2).map(_.getId)
    val cast = AuthzCast(contestId, otherId, jurors = Seq("juror1", "juror2"), root = false, tag = Unique.tag())
    DB.autoCommit { implicit s =>
      // a year of the example's own: its country categories' titles are its own (Unique.year)
      sql"""UPDATE contest_jury SET name = 'Wiki Loves Earth', country = 'international', year = ${Unique.year()},
            monument_id_template = NULL WHERE id = $contestId""".update()
    }
    val contest = contestDao.findById(contestId).get
    val files = Unique.pageIds(6)
    val imgs = files.map(i => Image(i, s"File:Image$i.jpg", None, None, 640, 480, None))
    addContestFiles(contestId, imgs)
    val prefix = ContestCountries.prefixes(contest).head
    DB.autoCommit { implicit s =>
      CategoryLinkJdbc.addCountries(files.take(3).map(_ -> (prefix + "Armenia")) ++
        files.slice(3, 5).map(_ -> (prefix + "Bénin")))
    }
    val jurors = cast.create().jurors
    val round = TestRoundServices.roundService()
      .submit(Round(None, 0, Some("R"), contestId, active = true), Nil, None, review = true).round
    Fixture(roundDao.findById(round.getId).get, jurors, contest, cast, files)
  }
}
