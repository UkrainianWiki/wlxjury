package controllers
package round.jurors

import db.scalikejdbc._
import flow.Phase
import play.api.inject.bind
import play.api.mvc.Result
import scalikejdbc._
import services.distribution.RoundQuorum
import services.jobs.JobStatus
import services.{RoundService, TestRoundServices}
import testkit.{AnotherRequest, AppDbSpec, RoundPhaseFixtures, SerialGroup}

import java.util.concurrent.atomic.{AtomicLong, AtomicReference}
import scala.concurrent.Future

/** "Jurors and voting"'s examples on a Play app of their own: the jurors' table reads whether the viewer sees the other
  * jurors' votes after the counts it shows, held deterministically by a stubbed [[RoundService]] that commits another
  * request's change between the two reads; a change confirmed with the jobs in the background and no worker free stays
  * queued, and the page says each juror's share may change. The page's other examples are [[RoundJurorsPageSpec]]'s.
  */
class RoundJurorsOwnAppSpec extends AppDbSpec with RoundPhaseFixtures with RoundJurorsRequests with SerialGroup {
  override protected def serialReason: String =
    "builds and stops a Play app of its own and runs another request on a thread of its own"

  /** Cancels the rounds' queued or running jobs (an example's own rounds). */
  private def cancelQueued(roundIds: Seq[Long]): Unit = {
    val _ = sql"""UPDATE job SET status = ${JobStatus.Cancelled}
                  WHERE subject_type = 'round' AND subject_id IN ($roundIds) AND status IN (${JobStatus.active.toSeq})"""
      .update()
  }

  "Jurors and voting's changes, with the jobs in the background" should {

    "remind, after each change queued and not yet done, that each juror's share may change, and where the job shows" in {
      // jobs in the background with no worker free for them: a confirmed change stays queued (an app of its own)
      testDbApp { app =>
        val c = phaseContest()
        val (forAdd, forReassign, forQuorum) = (roundIn(c, Phase.Open), roundIn(c, Phase.Open), roundIn(c, Phase.Open))
        val cand = candidate(c)
        // the queued changes are cancelled at the end: a reassign or a quorum change left queued is seen by every later
        // reader of the active jobs in this JVM's database (an account join's check reads every queued rebalance)
        try {
          val added = postTo(app, c.admin, s"/admin/rounds/${forAdd.getId}/add-juror", "juror" -> cand.getId.toString,
            "jury" -> jury(forAdd))
          val reassigned = postTo(app, c.admin, s"/admin/rounds/${forReassign.getId}/reassign-juror",
            "juror" -> c.jurors.head.getId.toString, "jury" -> jury(forReassign),
            "receiver[]" -> c.jurors.last.getId.toString)
          val changed = postTo(app, c.admin, s"/admin/rounds/${forQuorum.getId}/quorum", "from" -> "0", "to" -> "1",
            "jury" -> jury(forQuorum),
            "outcome" -> RoundQuorum.preview(forQuorum, Some(1)).plan.get.outcome)
          // a queued change may give nothing, or be refused when it runs: "may" (part 2's fix wave); the page shows a job
          // that runs by the hold line above the jurors, not a job column
          val will = "Each juror's share may change. Check the directions and the deadline below."
          val flashes = Seq(added, reassigned, changed).map(r => (status(r), flash(r).get("success")))
          (flashes.map(_._1) === Seq(SEE_OTHER, SEE_OTHER, SEE_OTHER)) and
            (flashes.map(_._2) must contain(beSome(contain("queued") and contain("a line above the jurors") and
              not(contain("job column")) and endWith(will)))
              .forall) and
            (flashes.flatMap(_._2) must contain(not(contain(Shares))).forall) and
            (votes(forAdd, cand) === 0L)
        } finally cancelQueued(Seq(forAdd, forReassign, forQuorum).map(_.getId))
      }(Map("jobs.mode" -> "background", "jobs.defaultConcurrency" -> "0"))
    }
  }

  "the jurors' table on Statistics and on Jurors and voting" should {

    "read whether the viewer sees the other jurors' votes after the counts the table shows, on both pages: a stopped round reopened and voted in while its counts are read shows the admin who judges it no other juror's votes" in {
      val c = new AtomicReference[PhaseContest]
      val armed = new AtomicLong(0L)
      // the counts' read (RoundService.getRoundStat), with the round reopened and another juror's vote cast just before
      // it, once: the order of one request's two reads, held deterministically
      val distribution = TestRoundServices.handler()
      val stub = new RoundService(Round, TestRoundServices.inlineScheduler(distribution), distribution,
        PoolTxRunner) {
        override def getRoundStat(roundId: Long, round: Round, withDeletedFiles: Boolean)(implicit
            session: DBSession): RoundStat = {
          if (armed.compareAndSet(roundId, 0L)) AnotherRequest {
            Round.setActiveOutcome(roundId, active = true, c.get.admin.id)
            // committed on a connection of its own, before the counts are read in the page's read
            sql"UPDATE vote SET rate = 1 WHERE round_id = $roundId AND jury_id = ${c.get.jurors.head.getId} ORDER BY page_id LIMIT 1"
              .update()(AutoSession)
          }
          super.getRoundStat(roundId, round, withDeletedFiles)(session)
        }
      }
      testDbAppWith(bind[RoundService].toInstance(stub)) { app =>
        c.set(phaseContest())
        def shown(request: Round => Future[Result]) = {
          val r = roundIn(c.get, Phase.Stopped)
          armed.set(r.getId)
          val d = doc(request(r))
          val others =
            (c.get.jurors.map(_.getId) :+ 0L).map(id => d.select(s"table.wlx-stat-table a[href*=/user/$id/]").size).sum
          (armed.get, Round.findById(r.getId).exists(_.active), others)
        }
        // the hook ran, the round is open again, and no other juror's lists or the lists of all the jurors' votes; on
        // Jurors and voting; also on the texts' save refused at binding, which shows the page
        // again after its own check of the Save (a reading of its own, before the counts)
        (Seq(
          "statistics" -> shown(r => get(app, Some(c.get.adminJuror), s"/roundstat/${r.getId}")),
          "jurors" -> shown(r => get(app, Some(c.get.adminJuror), jurorsPath(r))),
          "texts refused" -> shown(r => post(app, Some(c.get.adminJuror), r, texts("x" * 2001, "", "")))) ===
          Seq("statistics" -> ((0L, true, 0)), "jurors" -> ((0L, true, 0)), "texts refused" -> ((0L, true, 0))))
      }
    }
  }
}
