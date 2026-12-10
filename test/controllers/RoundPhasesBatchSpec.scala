package controllers

import db.scalikejdbc._
import flow.Phase
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.distribution.{RoundConflictsHandler, RoundDistributionHandler, RoundFreezes, RoundJobHold,
  RoundMembershipHandler, RoundRebalanceHandler, RoundStartBlock}

/** The phases of many rounds read together ([[RoundPhases.readings]]): each round's reading is the one of that round
  * alone ([[RoundPhases.reading]] and its two forms with what the caller read), in a fixed number of statements however
  * many rounds; the Rounds page reads them so.
  */
class RoundPhasesBatchSpec extends PlaySpecification with PlayTestDb with RoundPhaseFixtures {

  sequential

  /** The statements `run` sends, each with its parameters. */
  private def statements(run: => Any): Seq[(String, Seq[Any])] = {
    val seen     = scala.collection.mutable.ListBuffer.empty[(String, Seq[Any])]
    val previous = GlobalSettings.queryCompletionListener
    GlobalSettings.queryCompletionListener = (sql, params, ms) => {
      seen.synchronized(seen += (sql -> params.toSeq)); previous(sql, params, ms)
    }
    try run
    finally GlobalSettings.queryCompletionListener = previous
    seen.synchronized(seen.toList)
  }

  /** The statements of one GET of `path` for `who`, after a first GET that fills the caches. */
  private def pageStatements(app: Application, who: User, path: String): Seq[(String, Seq[Any])] = {
    def get() = status(route(app, FakeRequest(GET, path)
      .withSession(Secured.signedInSession(who, who.email, keep = false): _*).withCSRFToken).get) === OK
    get()
    statements(get())
  }

  /** A contest with a round of each phase (15 rounds: a frozen one's next round is one more) and 5 more: ready, open, a
    * re-apply that failed, stopped, and one closed (finalized): 20. With more jobs, as RoundsPageReadsSpec makes them:
    * the extra ready round's latest job a juror's add (not its distribution), the extra open one's a failed fill and a
    * queued conflicts job.
    */
  private def twentyRounds(): (PhaseContest, Seq[Round]) = {
    val c = phaseContest()
    Phase.all.foreach(roundIn(c, _))
    val ready = roundIn(c, Phase.Ready)
    job(c, ready, RoundMembershipHandler.Kind, Some("failed"), "roundId" -> ready.getId)
    job(c, ready, RoundRebalanceHandler.Kind, Some("done"), "add" -> c.jurors.head.getId)
    val open = roundIn(c, Phase.Open)
    job(c, open, RoundDistributionHandler.Kind, Some("failed"), "mode" -> RoundDistributionHandler.Mode.Fill)
    job(c, open, RoundConflictsHandler.Kind, None)
    roundIn(c, Phase.Unfinished)
    roundIn(c, Phase.Stopped)
    val closed = roundIn(c, Phase.Stopped)
    DB.autoCommit { implicit s =>
      sql"UPDATE round SET status = ${Round.Status.Finalized} WHERE id = ${closed.getId}".update()
    }
    (c, Round.findByContest(c.id))
  }

  "the rounds' readings" should {

    "give each round the reading of that round alone, in every phase, with what it was read from" in {
      testDbApp { _ =>
        val (_, rounds) = twentyRounds()
        val read        = RoundPhases.readings(rounds)
        val alone       = rounds.map(r => r.getId -> RoundPhases.reading(r)).toMap
        val count       = (r: Round) => RoundImageJdbc.statusCounts(r.getId).getOrElse(RoundImageJdbc.Status.In, 0)
        val latest      = RoundStartBlock.latestJobs(rounds.flatMap(_.id))
        val phases      = alone.values.map(_.phase).toSet
        (rounds.size === 20) and (read.byRound === alone) and
          // the two forms with what the caller read: the same reading
          (rounds.map(r => RoundPhases.readingWith(r, count(r))) === rounds.map(r => alone(r.getId))) and
          (rounds.map(r => RoundPhases.reading(r, alone(r.getId).latestDistribution, count(r))(AutoSession)) ===
            rounds.map(r => alone(r.getId))) and
          // the phases asked for: being set up, matching, none matched, ready, open, a failed re-apply, stopped, closed
          (phases must containAllOf(Seq(Phase.CreationIncomplete, Phase.Matching, Phase.NoFiles, Phase.Ready, Phase.Open,
            Phase.Unfinished, Phase.Stopped))) and (phases === Phase.all.toSet) and
          // what they were read from, as the Rounds page read it before
          (read.jobs === latest) and (read.holds === RoundJobHold.of(rounds, latest)) and
          (read.leftFrozen === RoundFreezes.leftFrozen(rounds)) and
          (read.distributions ===
            RoundStartBlock.latestByKind(rounds.flatMap(_.id))(AutoSession)(RoundDistributionHandler.Kind)) and
          (alone.collect { case (id, rd) if rd.phase == Phase.Ready || rd.phase == Phase.NoFiles => id }.toSet
            .subsetOf(read.filesIn.keySet) must beTrue) and
          (read.filesIn.forall { case (id, n) => n === count(rounds.find(_.id.contains(id)).get) } must beTrue)
      }
    }

    "be read in a fixed number of statements, the Rounds page of 20 rounds as of 15 in the same phases, none per round" in {
      testDbApp { app =>
        val (c, rounds) = twentyRounds()
        val few         = phaseContest("WLE", "Nepal")
        // a round of each phase: the page's reads that only some phases ask for (a held round's stop saved during its
        // job, the jobs holding freezes, the jurors of a creation that may find its files again) made for both
        Phase.all.foreach(roundIn(few, _))
        val page    = pageStatements(app, c.admin, s"/admin/rounds?contestId=${c.id}")
        val pageFew = pageStatements(app, few.admin, s"/admin/rounds?contestId=${few.id}")
        val each    = statements(rounds.foreach(r => RoundPhases.reading(r)))
        val batch   = statements(RoundPhases.readings(rounds))
        val batchFew = statements(RoundPhases.readings(Round.findByContest(few.id)))
        println(s"RoundPhasesBatchSpec ${rounds.size} rounds: Rounds page GET ${page.size} statements (of 15 rounds " +
          s"${pageFew.size}); RoundPhases.reading of each round ${each.size}, RoundPhases.readings of all ${batch.size} " +
          s"(of 15 rounds ${batchFew.size})")
        // the Rounds page: 14 before (RoundsRowSpec's count; 14 here on master for these 20 rounds), the readings' reads
        // the ones it made: the latest jobs of each kind, the held rounds, the stops saved during their jobs, the jobs
        // holding freezes, the matching files
        (rounds.size === 20) and (page.size must be_<=(14)) and (page.size === pageFew.size) and
          // the readings: at most one statement of each of their six kinds, whatever the rounds (the latest jobs of
          // each kind, the matching files, the held rounds, the jobs holding a held round's key, the stops saved during
          // the jobs of one contest, the jobs holding freezes), some only where a round asks for them
          (batch.size must be_<=(6)) and (batchFew.size must be_<=(6)) and (batch.size must be_<(each.size))
      }
    }

    "read the round's latest distribution job once on File rules, for the form and the header [review note]" in {
      testDbApp { app =>
        val c    = phaseContest()
        val r    = roundIn(c, Phase.Ready)
        val jobs = pageStatements(app, c.admin, s"/admin/rounds/${r.getId}/rules").filter { case (sql, params) =>
          sql.contains("FROM job") &&
          params.flatMap { case xs: Iterable[_] => xs; case x => Seq(x) }.contains(RoundDistributionHandler.Kind) }
        println(s"RoundPhasesBatchSpec File rules GET: statements reading the distribution's latest job: ${jobs.size}")
        jobs.size === 1
      }
    }
  }
}
