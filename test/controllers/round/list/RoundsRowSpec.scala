package controllers
package round.list

import db.scalikejdbc._
import flow.Phase
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc.GlobalSettings
import testkit.TestData
import testkit.{AppDbSpec, RoundPhaseFixtures}

import scala.jdk.CollectionConverters._

/** The Rounds page's row as design D's step 6 builds it (docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, task
  * C1): what a GET of the page reads. Each round's phase and its menu of tabs come from what the page read before the
  * menu (the rounds' latest jobs, holds, freezes and setup steps): no statement per round more.
  */
class RoundsRowSpec extends AppDbSpec with RoundPhaseFixtures {

  /** The statements of one GET of `path` for `who`, after a first GET that fills the caches. The session is a sign-in's
    * ([[Secured.signedInSession]]), as the browser sends it: a session of the user name alone is one from before S3,
    * which [[modules.SessionLifetimeFilter]] upgrades, reading the account once more.
    */
  private def statements(app: Application, who: User, path: String, contestId: Option[Long] = None): Int = {
    def get() = status(route(app,
      FakeRequest(GET, path)
        .withSession(Secured.signedInSession(who, who.email, keep = false) ++
          contestId.map(id => Secured.CurrentContestId -> id.toString): _*)
        .withCSRFToken)
      .get)
    get()
    var seen = 0
    val previous = GlobalSettings.queryCompletionListener
    GlobalSettings.queryCompletionListener = (sql, params, ms) => { synchronized(seen += 1); previous(sql, params, ms) }
    try get()
    finally GlobalSettings.queryCompletionListener = previous
    synchronized(seen)
  }

  "a GET of the Rounds page" should {

    "read no more statements with each round's name and menu than before, for a contest of 15 rounds and of 30 [design D, step 6]" in {
      testDbApp { app =>
        // a round of each phase (15 rounds: a frozen one's next round is one more), then the same twice (30)
        val fifteen = phaseContest("WLE", "Nepal")
        Phase.all.foreach(roundIn(fifteen, _))
        val thirty = phaseContest()
        Seq(1, 2).foreach(_ => Phase.all.foreach(roundIn(thirty, _)))
        val sizes = Seq(fifteen, thirty).map(c => Round.findByContest(c.id).size)
        val counts = Seq(fifteen, thirty).map(c => statements(app, c.admin, s"/admin/rounds?contestId=${c.id}"))
        println(s"RoundsRowSpec statements per GET of Rounds (an admin; ${sizes.mkString(" and ")} rounds): ${counts.mkString(" and ")}")
        // 15 for each, none per round (docs/db/practices.md §3.6): the account (User.byUserName), its retiring join
        // (AccountJoinJdbc.retiring), memberships (UserContestJdbc.findByUser) and series grants
        // (SeriesAdminJdbc.liveByUser) of Secured.sessionUser; the contest's colour set, read once before the action
        // (services.ContestStyles.byId, the contest by primary key; its series too if it is in one: contest themes,
        // step 3, #393; also for a user with a choice of their own, whose Appearance menu names it, step 4); the
        // contest; the rounds; their latest jobs of each kind
        // (RoundStartBlock.latestByKind: JobJdbc.latestBySubjectsOfKinds); the jobs holding freezes
        // (RoundFreezes.holders); the matching files of the rounds in review with nothing to wait for
        // (RoundPhases.readings: RoundImageJdbc.statusCountsOf); the held rounds (Round.heldByJob) and the stops saved
        // during their jobs (ContestChangeJdbc.latestRoundPathsSinceJobs); the open rounds with no active juror
        // (RoundUser.openWithoutActiveJuror); the jurors of the creations that may find their files again
        // (RoundStartBlock.mayFindFilesAgainOf: User.roundsWithJurors); the rounds' sources
        // (RoundSourceSnapshot.summaries). Before (34fe92ec), with this session: 22 and 29, the latest jobs read once
        // per kind and again for the distributions, and the matching files, the saved stop and the jurors once per round
        // that needed them. The row's phase and tabs read nothing here: they read the setup step's count, also for a
        // round whose latest job is not its distribution's (the next example)
        (sizes === Seq(15, 30)) and (counts(0) must be_<=(15)) and (counts(1) === counts(0))
      }
    }

    "give a round in review whose latest job is not its distribution's one reading, the one Distribute's refusal holds: in its row, its phase and its own page [fix/round-one-reading]" in {
      testDbApp { app =>
        val c = phaseContest()
        // a re-apply that failed (its setup step: unfinished), then a newer job of another kind on the round's key, its
        // row written here (no action is known to queue one for a round in review). Its files are still half chosen:
        // Distribute refuses it (RoundService.reviewJury reads the latest distribution job), and its row's Active
        // column, its phase, where its name leads and its own page's header and body say so too, each from that job
        // (RoundStartBlock.of); the Rounds page reads no statement more for it
        val r = roundIn(c, Phase.Unfinished)
        val path = s"/admin/rounds?contestId=${c.id}"
        val without = statements(app, c.admin, path)
        job(c, r, services.distribution.RoundRebalanceHandler.Kind, Some("done"), "add" -> c.jurors.head.getId)
        val withJob = statements(app, c.admin, path)
        def page(p: String) = org.jsoup.Jsoup.parse(contentAsString(route(app,
          FakeRequest(GET, p).withSession(Secured.UserName -> c.admin.email).withCSRFToken).get))
        val row = page(path).selectFirst(s"tbody tr.round-row[data-round=${r.getId}]")
        val jurors = page(s"/admin/rounds/${r.getId}/jurors")
        val stored = roundDao.findById(r.getId).get
        val phase = RoundPhases.read(stored)
        val en = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
        val refused = services.TestRoundServices.roundService().distributeReviewed(r.getId, c.admin.id,
          jurors = Some(c.jurors.flatMap(_.id)))
        println(s"RoundsRowSpec statements per GET of Rounds, a round in review whose latest job is not its distribution's: $without, then $withJob")
        (refused === services.RoundService.ReviewDistribution.Refused(services.RoundService.ReapplyUnfinishedKey,
          Seq(stored.number.toString))) and
          (phase === Phase.Unfinished) and (row.attr("data-phase") === phase.id) and
          (row.selectFirst(".wlx-round-start-state").attr("data-state") ===
            services.distribution.RoundStartBlock.ReapplyFailed.reason) and
          (row.selectFirst("a.round-name-link").attr("href") === s"/admin/rounds/${r.getId}/rules") and
          (jurors.getElementById("round-header-state").text ===
            en(services.distribution.RoundStartBlock.ReapplyFailed.stateKey)) and
          (jurors.getElementById("round-jurors-reapply-unfinished") must not(beNull)) and
          (withJob must be_<=(without))
      }
    }

    "read no statement more for the job column's buttons (JobController.mayManage, once per job: no handler of the column's kinds reads anything since 2026-12-10), for the contest's admin and the admin who judges its rounds [fix/rounds-job-manage]" in {
      testDbApp { app =>
        val c = phaseContest()
        Phase.all.foreach(roundIn(c, _))
        val rounds = Round.findByContest(c.id)
        // a failed source edit (round_membership) as each round's latest job
        rounds.foreach(r =>
          scalikejdbc.DB.localTx { implicit s =>
            scalikejdbc.SQL("""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
              VALUES (?, ?, ?, ?, 'failed', ?, '{}')""").bind(services.distribution.RoundMembershipHandler.Kind, c.id,
              services.distribution.RoundDistributionHandler.SubjectType, r.getId,
              s"""{"roundId": ${r.getId}}""").update.apply()
          })
        val counts = Seq(c.admin, c.adminJuror).map(statements(app, _, s"/admin/rounds?contestId=${c.id}"))
        println(s"RoundsRowSpec statements per GET of Rounds, ${rounds.size} rounds each with a failed source edit " +
          s"(its admin, the admin who judges): ${counts.mkString(" and ")}")
        counts must contain(be_<=(SourceEditsBefore)).forall
      }
    }

    "read the series admin's reach once for the job column, not once per job (JobController.managed: Secured.realAdminOf by contest), the buttons the same [review of 2026-12-10, point d]" in {
      testDbApp { app =>
        val c = phaseContest()
        Phase.all.foreach(roundIn(c, _))
        val rounds = Round.findByContest(c.id)
        // a series admin whose live grant reaches the contest, without a real Admin row (RoundsJobManageSpec's)
        val series =
          services.series.ContestSeries.createSeriesTx("Ukraine", Some("wlm"), Some("Ukraine"), None, c.root.getId)
            .toOption.get
        require(services.series.ContestSeries.setSeries(c.id, Some(series), c.root.getId, None).isRight,
          "the contest in the series")
        val sa =
          TestData.createAccount(
            User("series-admin@example.com", "series-admin@example.com", None, Set(User.ORG_COM_ROLES.head),
              Some("hash"), c.contest.id))
        require(services.series.SeriesAdmins.grant(c.root, series, sa.getId, Some(c.contest.year), None).isRight,
          "the grant")
        TestData.removeMembership(sa.getId, c.id)
        def failedEdit(r: Round): Unit = scalikejdbc.DB.localTx { implicit s =>
          scalikejdbc.SQL("""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
              VALUES (?, ?, ?, ?, 'failed', ?, '{}')""").bind(services.distribution.RoundMembershipHandler.Kind, c.id,
            services.distribution.RoundDistributionHandler.SubjectType, r.getId,
            s"""{"roundId": ${r.getId}}""").update.apply()
        }
        val path = s"/admin/rounds?contestId=${c.id}"
        // the job column's Cancel and Retry forms as `who` gets them
        def buttons(who: User) = org.jsoup.Jsoup.parse(contentAsString(route(app,
          FakeRequest(GET, path)
            .withSession(
              Secured.signedInSession(who, who.email, keep = false) :+ (Secured.CurrentContestId -> c.id.toString): _*)
            .withCSRFToken)
          .get))
          .select("form[action*=/admin/jobs/]").asScala.map(_.attr("action")).toSeq.sorted
        // a failed source edit as the latest job of 2 rounds, then of every round
        // the statements of the series admin and of the contest's admin (whose real row reads nothing more), with the
        // buttons each gets
        def seen() = (statements(app, sa, path, Some(c.id)), statements(app, c.admin, path, Some(c.id)), buttons(sa),
          buttons(c.admin))
        rounds.take(2).foreach(failedEdit)
        val few = seen()
        rounds.drop(2).foreach(failedEdit)
        val all = seen()
        println(s"RoundsRowSpec statements per GET of Rounds, 2 failed source edits, then ${rounds.size} (the series " +
          s"admin, the admin): ${few._1} and ${few._2}, then ${all._1} and ${all._2}; job forms ${few._3.size}, then ${all._3.size}")
        // the series admin's buttons are the admin's, more of them with more jobs; their statements more than the admin's
        // by as many with more jobs (the grant's reads of the session, its reach once). The admin's own may grow by the
        // page's fixed reads a job's state calls for (#369: a held round's holding job), none per job
        (few._3 === few._4) and (all._3 === all._4) and (all._3.size must be_>(few._3.size)) and
          (all._1 - all._2 === few._1 - few._2)
      }
    }
  }

  /** The statements of the example above on the page without the job column's `mayManage` (the most of the two
    * viewers: 28 on master at 34fe92ec; 15 since master's #369 reads the page in a fixed number, counted with the
    * column's set taken as every job; 16 since the contest's colour set is read once per page, #393).
    */
  private val SourceEditsBefore = 16
}
