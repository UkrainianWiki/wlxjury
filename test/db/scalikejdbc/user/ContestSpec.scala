package db.scalikejdbc
package user

import api.JsonFormat
import munit.FunSuite
import play.api.libs.json.JsObject
import scalikejdbc._
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

/** Contests through `contestDao`, beside the other tests' contests: a test reads its own, by its id or the names of
  * its own (`findAllBy`, in `findAll()`'s order), never every contest filtered after (testing practices §2.1a);
  * `findAll()` itself on a fresh table: [[FindAllFreshTableSpec]].
  */
class ContestSpec extends FunSuite with AutoRollbackMunitDb {

  dbTest("create contest") { implicit session =>
    val images = Some("Category:Images from Wiki Loves Earth 2015 in Ukraine")

    val contest =
      TestData.insertContest(
        name = "WLE",
        year = 2015,
        country = "Ukraine",
        images = images,
        categoryId = None
      )

    assertEquals(contest.name, "WLE")
    assertEquals(contest.year, 2015)
    assertEquals(contest.country, "Ukraine")
    assertEquals(contest.images, images)

    assertEquals(contestDao.findById(contest.getId), Some(contest))

    assertEquals(contestDao.findAllBy(sqls.eq(contestDao.defaultAlias.id, contest.getId)), List(contest))
  }

  dbTest("a contest's JSON and writes carry no current round (the contest's open rounds are the Round queries')") {
    implicit session =>
      val contest = TestData.insertContest(name = "WLE", year = 2015, country = "Ukraine")
      val round = TestData.insertRound(
        Round(None, 1, Some("Round 1"), contest.getId, Set("jury"), 3, Round.ratesById(10), active = true,
          createdAt = TestDb.now)
      )
      // an open round does not set the contest's field (nothing writes it); the round is found by the contest
      assertEquals(
        sql"select count(*) from contest_jury where id = ${contest.getId} and current_round = ${round.getId}"
          .map(_.int(1)).single.apply(),
        Some(0)
      )
      assertEquals(roundDao.activeRounds(contest.getId).map(_.id), Seq(round.id))
      assertEquals(
        (new JsonFormat {}).contestFormat.writes(contest).as[JsObject].keys.contains(
          "currentRound"),
        false
      )
  }

  dbTest("create contests") { implicit session =>
    def images(contest: String, year: Int, country: String) =
      Some(s"Category:Images from $contest $year in $country")
    // the test's own names
    val (wle, wlm) = (Unique.name("WLE"), Unique.name("WLM"))

    val contests = List(
      ContestJury(
        id = None,
        name = wle,
        year = 2015,
        country = "Ukraine",
        images = images(wle, 2015, "Ukraine")
      ),
      ContestJury(
        id = None,
        name = wlm,
        year = 2015,
        country = "Ukraine",
        images = images(wlm, 2015, "Ukraine")
      ),
      ContestJury(
        id = None,
        name = wlm,
        year = 2015,
        country = "Poland",
        images = images(wlm, 2015, "Poland")
      )
    )
    TestData.insertContests(contests)

    assertEquals(contestDao.findAllBy(sqls.in(contestDao.defaultAlias.name, Seq(wle, wlm))).map(_.copy(id = None)),
      contests)
  }
}
