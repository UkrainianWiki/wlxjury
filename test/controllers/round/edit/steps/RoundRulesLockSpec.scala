package controllers
package round.edit.steps

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.FormElement
import play.api.libs.json.Json
import play.api.mvc.Result
import scalikejdbc.{DB, SQL}
import services.distribution.{RoundConflictsHandler, RoundDistributionHandler}
import services.jobs.{JobJdbc, NewJob}
import testkit.RoundPhaseFixtures.Who
import testkit.{AppDbSpec, RoundPhaseFixtures, SerialGroup, TestData, Unique}
import views.RoundLabel

import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import scala.concurrent.duration.Duration
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.jdk.CollectionConverters._

/** File rules' saves that wait for the round's lock while another transaction holds it (part 2's fix
  * round, F3, F4, G1): the other section's change kept, a round given out meanwhile answered as a stale
  * post, a refusal under the lock answered as its first refusal. Each example holds the round's lock on a
  * thread of its own and waits, as root, until the save waits for it ([[LockWaits]]). File rules' other
  * examples are [[RoundRulesPageSpec]]'s.
  */
class RoundRulesLockSpec extends AppDbSpec with RoundPhaseFixtures with RoundRulesRequests with SerialGroup {
  override protected def serialReason: String =
    "waits on another transaction's locks, seen as root and runs its work on threads of its own"

  "File rules of a round given out, under the round's lock [F3, F4, G1]" should {

    "keep the other section's change when it commits while a section's save waits for the round's lock: Name never writes the box nor queues a job, the conflicts never the name, the new files neither [F3]" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val pool = Executors.newFixedThreadPool(1)
        implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
        // the other section's write, under the round's lock, held until the section's save waits for the lock
        def interleaved(id: Long, other: String, save: Seq[(String, String)]): (Int, Map[String, String]) = {
          val ready = new CountDownLatch(1)
          val go = new CountDownLatch(1)
          val holder = Future(DB.localTx { implicit s =>
            Round.lock(Seq(id))
            SQL(s"UPDATE round SET $other, created_at = created_at WHERE id = $id").update.apply()
            ready.countDown()
            go.await(30, TimeUnit.SECONDS)
          })
          ready.await(30, TimeUnit.SECONDS)
          val res = postAs(app, admin, "/admin/rounds/save", Seq("id" -> id.toString) ++ save)
          val waited = LockWaits.lockWait(res)
          go.countDown()
          Await.result(holder, Duration(30, "s"))
          (if (waited == "LOCK WAIT") status(res) else -1, roundRow(id))
        }
        try {
          val name = roundIn(c, Phase.Stopped)
          val (nameCode, nameRow) = interleaved(name.getId, "exclude_coi = 1",
            Seq("section" -> "name", "name" -> "Renamed", "trackShown" -> "true"))
          val coi = roundIn(c, Phase.Stopped)
          val (coiCode, coiRow) =
            interleaved(coi.getId, "name = 'Named meanwhile'", Seq("section" -> "coi", "excludeCoi" -> "true"))
          // "Give out the files" racing an untick: the box stays unticked, no conflicts job
          val files = roundIn(c, Phase.Stopped)
          SQL(
            s"UPDATE round SET exclude_coi = 1, created_at = created_at WHERE id = ${files.getId}").update.apply()
          val (filesCode, filesRow) = interleaved(files.getId, "exclude_coi = 0, name = 'Named meanwhile'",
            Seq("section" -> "new-files", "newImages" -> "true"))
          (nameCode === SEE_OTHER) and (nameRow("name") === "Renamed") and (nameRow("exclude_coi") === "true") and
            (jobsOf(name.getId).count(_ == RoundConflictsHandler.Kind) === 0) and
            (coiCode === SEE_OTHER) and (coiRow("name") === "Named meanwhile") and
            (coiRow("exclude_coi") === "true") and
            (filesCode === SEE_OTHER) and (filesRow("exclude_coi") === "false") and
            (filesRow("name") === "Named meanwhile") and
            (jobsOf(files.getId).count(_ == RoundConflictsHandler.Kind) === 0)
        } finally pool.shutdownNow(): Unit
      }
    }

    "answer the one form of a round still set up that is given out while its save waits for the round's lock as a stale post: 400, File rules again with round.rules.stale and the posted values in their sections, nothing saved, no job queued (the combined save reachable by no request) [F3, G1]" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val r = roundIn(c, Phase.Ready)
        val form = doc(app, admin, rules(r)).selectFirst("form#round-form").asInstanceOf[FormElement]
        val body = posted(form).filterNot(kv =>
          kv._1 == "csrfToken" || kv._1 == "excludeCoi" || kv._1 == "newImages" || kv._1 == "reapply") ++
          Seq("excludeCoi" -> "true", "newImages" -> "true")
        val raced = body.filterNot(_._1 == "name") :+ ("name" -> "Raced name")
        TestData.addRoundUsers(r, c.jurors.map(j => RoundUser(r.getId, j.getId, "jury", active = true)))
        // a conflict of interest in the round: a board member's file
        val boardEmail = Unique.email("board.rules")
        val board = Unique.wikiName("Board member")
        TestData.createAccount(
          User(boardEmail, boardEmail, None, Set(User.BOARD_ROLE), Some("hash"), c.contest.id,
            wikiAccount = Some(board)))
        SQL(s"UPDATE images SET author = '$board' WHERE page_id = ${1000L * c.id + 1}").update.apply()
        val jobsBefore = snapshot(r.getId)("~jobs")
        val pool = Executors.newFixedThreadPool(1)
        implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
        try {
          val ready = new CountDownLatch(1)
          val go = new CountDownLatch(1)
          // given out meanwhile: its jurors chosen, the round distributed, under its lock
          val holder = Future(DB.localTx { implicit s =>
            Round.lock(Seq(r.getId))
            SQL(
              s"UPDATE round SET distributing = 0, created_at = created_at WHERE id = ${r.getId}").update.apply()
            ready.countDown()
            go.await(30, TimeUnit.SECONDS)
          })
          ready.await(30, TimeUnit.SECONDS)
          val res = postAs(app, admin, "/admin/rounds/save", raced)
          val waited = LockWaits.lockWait(res)
          go.countDown()
          Await.result(holder, Duration(30, "s"))
          val code = status(res)
          val page = Jsoup.parse(contentAsString(res))
          val after = snapshot(r.getId)
          (waited === "LOCK WAIT") and (code === BAD_REQUEST) and
            (page.select("#round-rules-stale").text must contain(messagesEn(app)("round.rules.stale"))) and
            (page.select("#round-rules-name input[name=name]").attr("value") === "Raced name") and
            (after("name") !== "Raced name") and (after("exclude_coi") === "false") and
            (after("~jobs") === jobsBefore)
        } finally pool.shutdownNow(): Unit
      }
    }

    "answer a conflicts' tick refused under the lock, and \"Give out the files\" refused after it, as their first refusals: File rules again, 400, the reason in the section, no \"saved\"; the list typed shown read under the reason, escaped, to copy [F4, G6, G9]" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val messages = messagesEn(app)
        val pool = Executors.newFixedThreadPool(1)
        implicit val ec: ExecutionContext = ExecutionContext.fromExecutor(pool)
        // a distribution job takes the round's key while the section's save waits for the round's lock
        // (each request seen waiting for the lock: an example that did not interleave fails)
        def jobMeanwhile(r: Round, save: Seq[(String, String)]): (Future[Result], String) = {
          val ready = new CountDownLatch(1)
          val go = new CountDownLatch(1)
          val holder = Future(DB.localTx { implicit s =>
            Round.lock(Seq(r.getId))
            JobJdbc.insert(
              NewJob(RoundDistributionHandler.Kind, c.contest.id,
                Some(RoundDistributionHandler.SubjectType), r.id,
                Some(RoundDistributionHandler.dedupeKey(r.getId)),
                params = Json.obj("roundId" -> r.getId, "mode" -> "distribute")),
              owner = Some("spec"))
            ready.countDown()
            go.await(30, TimeUnit.SECONDS)
          })
          ready.await(30, TimeUnit.SECONDS)
          val res = postAs(app, admin, "/admin/rounds/save", Seq("id" -> r.getId.toString) ++ save)
          val waited = LockWaits.lockWait(res)
          go.countDown()
          Await.result(holder, Duration(30, "s"))
          (res, waited)
        }
        try {
          val coi = roundIn(c, Phase.Stopped)
          val (tick, tickWaited) = jobMeanwhile(coi, Seq("section" -> "coi", "excludeCoi" -> "true"))
          val tickDoc = Jsoup.parse(contentAsString(tick))
          val give = roundIn(c, Phase.Stopped)
          val typed = "File:Typed <b>one</b>.jpg\nFile:Typed two.jpg"
          val jobsBefore = jobsOf(give.getId).size
          val (givenResult, givenWaited) =
            jobMeanwhile(give, Seq("section" -> "new-files", "newImages" -> "true", "fileList" -> typed))
          val givenHtml = contentAsString(givenResult)
          val givenDoc = Jsoup.parse(givenHtml)
          val shown = givenDoc.select("#round-rules-new-files-posted")
          (tickWaited === "LOCK WAIT") and (givenWaited === "LOCK WAIT") and (status(
            tick) === BAD_REQUEST) and (roundRow(coi.getId)("exclude_coi") === "false") and
            (tickDoc.select("#round-rules-coi").text must contain(
              messages("coi.remove.distributing", RoundLabel.of(coi)(messages)))) and
            (tickDoc.text must not(contain("is saved"))) and
            (status(givenResult) === BAD_REQUEST) and
            (givenDoc.text must contain(messages("round.new.files.not.given", RoundLabel.of(give)(messages)))) and
            (givenDoc.text must contain(messages("round.distribute.running", RoundLabel.of(give)(messages)))) and
            (givenDoc.select("#round-rules-new-files #round-form-errors").text must contain(
              messages("round.distribute.running", RoundLabel.of(give)(messages)))) and
            (givenDoc.text must not(contain("is saved"))) and (givenDoc.select(".alert-success").size === 0) and
            // the list as posted, read (no field), escaped; the tick named
            (shown.select("pre").asScala.map(_.wholeText).toSeq === Seq(typed)) and
            (givenHtml must not(contain("<b>one</b>"))) and (shown.select("input, textarea").size === 0) and
            (shown.text must contain(messages("distribute.new.files"))) and
            // the holder's job only: the press queued none
            (jobsOf(give.getId).size === jobsBefore + 1)
        } finally pool.shutdownNow(): Unit
      }
    }
  }
}
