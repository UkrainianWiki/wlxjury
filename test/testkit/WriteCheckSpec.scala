package testkit

import controllers.Secured
import db.scalikejdbc.{ApiTokenJdbc, User}
import org.specs2.execute.{AsResult, Result}
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc.DB
import testkit.TestData._

/** The write check of [[ReadOnlyFixtureSpec]] ([[WriteCheck]], testing practices §2.1b) on writes and
  * reads: an insert, an update (`ApiTokenJdbc.touch`, which a row count would miss), a delete and a
  * rolled-back write each fail the example, naming the counter and the table, and have the fixture
  * built again; a write between examples fails the next before it runs; page GETs and DAO reads pass;
  * the check's own reads move nothing. Each example cleans first (an [[AppDbSpec]]), since these write.
  */
class WriteCheckSpec extends AppDbSpec {

  /** `body` under a check whose baseline is taken now, and how often it asked for the fixture again. */
  private def checked[R: AsResult](body: => R): (Result, Int) = {
    var rebuilt = 0
    val check = new WriteCheck(() => rebuilt += 1)
    check.reset()
    (check(body), rebuilt)
  }

  private def token(user: User): Long = ApiTokenJdbc.create(user.getId, "t", "hash-t", "pt", None)

  private def page(app: Application, viewer: User, path: String): Int =
    play.api.test.Helpers.status(play.api.test.Helpers.route(app,
      FakeRequest(play.api.test.Helpers.GET, path).withSession(Secured.UserName -> viewer.email).withCSRFToken).get)

  "the write check" should {

    "read its counters and the checksums without moving the counters" in testDbApp { _ =>
      createContest()
      val before = DbWrites.counters()
      DbWrites.changed(DbWrites.checksums())
      (DbWrites.counters() - before).isZero must beTrue
    }

    "fail an insert, naming Handler_write and the table, and have the fixture built again" in testDbApp { _ =>
      val user = createUser("Juror", "jury", None)
      val (result, rebuilt) = checked { token(user); ok }
      (result.isFailure must beTrue) and
        (result.message must contain("written in this example")) and
        (result.message must contain("Handler_write +1")) and
        (result.message must contain("tables changed: api_token")) and
        (rebuilt === 1)
    }

    "fail an update a row count would miss (ApiTokenJdbc.touch), naming Handler_update" in testDbApp { _ =>
      val id = token(createUser("Juror", "jury", None))
      val (result, rebuilt) = checked { ApiTokenJdbc.touch(id); ok }
      (result.isFailure must beTrue) and
        (result.message must contain("Handler_update +1")) and
        (result.message must not(contain("Handler_write"))) and
        (result.message must contain("tables changed: api_token")) and
        (rebuilt === 1)
    }

    "fail a delete, naming Handler_delete and the table" in testDbApp { _ =>
      val contest = createContest()
      val juror = createUser("Juror", "jury", contest.id)
      val round = createRound(contest, 1, "Round 1")
      addJurors(round, juror)
      val (result, rebuilt) = checked { round.deleteUser(juror); ok }
      (result.isFailure must beTrue) and
        (result.message must contain("Handler_delete +1")) and
        (result.message must contain("tables changed: round_user")) and
        (rebuilt === 1)
    }

    "fail a write rolled back, though no table changed" in testDbApp { _ =>
      val user = createUser("Juror", "jury", None)
      val (result, _) = checked {
        scala.util.Try(DB.localTx { implicit s =>
          ApiTokenJdbc.create(user.getId, "t", "hash-t", "pt", None)
          throw new IllegalStateException("undo")
        })
        ok
      }
      (result.isFailure must beTrue) and
        (result.message must contain("Handler_write +1")) and
        (result.message must contain("no table's checksum changed"))
    }

    "fail a write before the example (a thread left running), with the fixture built again before it runs" in
      testDbApp { _ =>
        val user = createUser("Juror", "jury", None)
        var rebuilt = 0
        val check = new WriteCheck(() => rebuilt += 1)
        check.reset()
        token(user)
        var rebuiltBefore = -1
        val result = check { rebuiltBefore = rebuilt; ok }
        (result.isFailure must beTrue) and
          (result.message must contain("since the last check, before this example")) and
          (rebuiltBefore === 1) and (rebuilt === 1)
      }

    "keep the example's own failure beside the write" in testDbApp { _ =>
      val user = createUser("Juror", "jury", None)
      val (result, _) = checked { token(user); ko("the example's own") }
      (result.message must contain("the example's own")) and (result.message must contain("Handler_write +1"))
    }

    "pass page GETs and DAO reads, asking for no new fixture" in testDbApp { app =>
      val contest = createContest()
      val organizer = createUser("Organizer", "organizer", contest.id)
      val juror = createUser("Juror", "jury", contest.id)
      val round = createRound(contest, 1, "Round 1")
      addJurors(round, juror)
      val (result, rebuilt) = checked {
        (page(app, organizer, s"/roundstat/${round.getId}") === 200) and
          (page(app, juror, s"/gallery/round/${round.getId}/user/${juror.getId}/page/1") === 200) and
          (User.findById(juror.getId).map(_.getId) must beSome(juror.getId)) and
          (ApiTokenJdbc.findByUser(juror.getId) must beEmpty)
      }
      (result.isSuccess must beTrue) and (rebuilt === 0)
    }
  }
}
