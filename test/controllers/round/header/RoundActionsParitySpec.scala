package controllers
package round.header

import db.scalikejdbc._
import flow.Availability.{Hidden, Offered, Refused}
import flow.{Availability, Phase, RoundActions, RoundFacts, Viewer}
import scalikejdbc._
import services.distribution._
import services.jobs.JobJdbc
import services.jobs.JobScheduler
import services.{RoundLineage, RoundService, TestRoundServices}
import testkit.TestData
import testkit.{RoundPhaseFixtures, ScopedDbSpec, Unique}

/** `flow.RoundActions` against the functions of the application that decide each action today
  * (docs/plans/2026-12-04-round-actions-core.md, task 7): for a round of every phase and an account of every kind,
  * the module's answer (from the round's phase, the account's viewer and the facts, as the adapters read them) is
  * the application's. A difference names the phase, the account and both answers.
  *
  * Its examples run at once (testing practices §2.7a): each builds its own phase contest (database-assigned ids,
  * [[Unique]] values) and reads and changes only its rounds, jobs and change log rows; the spec's one service
  * ([[RoundRebalanceService]]) keeps no state, and the schedulers it makes run only the job they queue (inline) or
  * none (never started).
  */
class RoundActionsParitySpec extends ScopedDbSpec with RoundPhaseFixtures {

  private val rebalance = new RoundRebalanceService(TestRoundServices.inlineScheduler())

  private final case class Case(phase: Phase, account: String, session: User, round: Round, c: PhaseContest,
      candidate: User,
      viewer: Option[Viewer], facts: RoundFacts, answers: Map[String, Availability]) {
    def administers: Boolean = Secured.administersRound(session, round)
    def keyActive: Boolean = JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(round.getId)).isDefined
    def distribution = JobJdbc.latestBySubjects(RoundDistributionHandler.Kind, RoundDistributionHandler.SubjectType,
      Seq(round.getId)).get(round.getId)
  }

  /** A juror of `c` in none of its rounds, at an email no other example has. */
  private def candidateOf(c: PhaseContest): User = {
    val email = Unique.email("candidate")
    TestData.createAccount(User(email, email, None, Set("jury"), Some("hash"), c.contest.id))
  }

  /** A contest with a round of every phase, each seen by each account. */
  private def cases(): Seq[Case] = {
    val c = phaseContest()
    // a juror of the contest in none of its rounds: the one to add
    val candidate = candidateOf(c)
    casesOf(c, candidate, Phase.all.map(phase => phase -> roundIn(c, phase)))
  }

  /** Each of `rounds` (in its phase) seen by each account of `c`. */
  private def casesOf(c: PhaseContest, candidate: User, rounds: Seq[(Phase, Round)]): Seq[Case] = {
    val accounts =
      Seq("root" -> c.root, "admin" -> c.admin, "admin who judges it" -> c.adminJuror, "organizer" -> c.organizer,
        "juror" -> c.jurors.head)
    for ((phase, round) <- rounds; (account, user) <- accounts) yield {
      val session = sessionOf(user, c.id)
      val viewer = RoundViewers.of(session, round)
      val facts = RoundActionFacts.read(session, round)
      val answers = viewer.fold(RoundActions.all.map(_ -> (Hidden: Availability)).toMap)(
        RoundActions.of(RoundPhases.read(round), _, facts))
      Case(phase, account, session, round, c, candidate, viewer, facts, answers)
    }
  }

  /** Before its files are found (RoundStartBlock: matched now, or a creation that failed, was cancelled or did not
    * finish), the rating is no action of the round.
    */
  private val FilesNotFound: Set[RoundStartBlock] =
    Set(RoundStartBlock.Selecting, RoundStartBlock.Failed, RoundStartBlock.Cancelled, RoundStartBlock.Incomplete)

  /** The rating's change as the application decides it: for those who administer the round, once its files are found,
    * RoundService.ratingChangeRefusal (one who judges the open round as one who does not, the maintainer, 2026-12-10).
    */
  private def rating(c: Case): Availability =
    acting(c) {
      if (RoundStartBlock.of(c.round).exists(FilesNotFound)) Hidden
      else RoundService.ratingChangeRefusal(c.round)(AutoSession).fold[Availability](Offered)(e => Refused(e.key))
    }

  /** A source edit of the round that failed after saving its change: half applied. */
  private def halfApplied(c: PhaseContest, r: Round): Unit = DB.localTx { implicit s =>
    val state = """{"phase": "remove", "committed": true, "sourceVersion": 999999}"""
    val params =
      s"""{"roundId": ${r.getId}, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Why"}"""
    sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
          VALUES (${RoundMembershipHandler.Kind}, ${c.id}, 'round', ${r.getId}, 'failed', $params, $state)""".update(): Unit
  }

  /** Where the module's answer for `action` is not `application`'s, over `of` (default: a contest made now). An
    * action the application offers in no case is a difference too: the comparison would hold for a spec that set
    * nothing up.
    */
  private def differences(action: String, of: Seq[Case] = cases())(application: Case => Availability): Seq[String] = {
    val said = of.map(c => c -> application(c))
    said.collect {
      case (c, a) if c.answers(action) != a =>
        s"${c.phase.id}, ${c.account}: $action is ${c.answers(action)}, the application says $a"
    } ++ Option.when(!said.exists(_._2 == Offered))(s"$action: the application offers it in no case")
  }

  /** For those who administer the round; hidden from the others. */
  private def acting(c: Case)(answer: => Availability): Availability = if (c.administers) answer else Hidden

  /** What a press of Disqualify or Requalify is really answered on the round as stored now (part 1 of
    * docs/plans/2026-12-06-disqualify-open-round.md): `RoundConflictsService.queueIn` itself, as the account, with no file
    * ticked, in a transaction rolled back: refused in the tab's words, or offered (it gets as far as "no file to do",
    * nothing queued).
    */
  private def refusal(c: Case): Availability = {
    val service = new RoundConflictsService(
      new JobScheduler(Nil,
        JobScheduler.Settings(mode = JobScheduler.Mode.Inline)))
    DB.localTx { implicit s =>
      val answer = service.queueIn(c.session, Round.findById(c.round.getId).get,
        RoundConflictsHandler.Action.Disqualify,
        RoundConflictsService.Selection.Pages(Nil),
        None, RoundConflictsHandler.Source.Tab)
      s.connection.rollback()
      answer
    } match {
      case Left(e) if e.key == "coi.disqualify.stale" => Offered
      case Left(e)                                    => Refused(e.key)
      case Right(job)                                 => sys.error(s"a job queued for no file: $job")
    }
  }

  "RoundActions" should {
    "agree with the fixtures on each round's phase" in {
      cases().filter(_.account == "admin").map(c => RoundPhases.read(c.round)) must_== Phase.all
    }

    "compare for the viewers meant: each account's in every phase, a juror's where the round has its jurors" in {
      val all = cases()
      def viewers(account: String) = all.filter(_.account == account).map(_.viewer).distinct
      Seq("root", "admin", "admin who judges it", "organizer").map(viewers) must_==
        Seq(Seq(Some(Viewer.Root)), Seq(Some(Viewer.Admin)), Seq(Some(Viewer.Admin)), Seq(Some(Viewer.Organizer)))
      all.filter(c => c.account == "juror" && c.viewer.contains(Viewer.Juror)).map(_.phase).toSet must_==
        Phase.givenOut ++ Phase.held + Phase.Distributing
      // the admin who judges it: the admin's facts in every phase (no fact of judging since the maintainer's
      // decision of 2026-12-10), the round being the same
      (all.filter(_.account == "admin who judges it").map(c => (c.phase, c.round.getId, c.facts)).toSet must_==
        all.filter(_.account == "admin").map(c => (c.phase, c.round.getId, c.facts)).toSet)
    }

    "say of adding a juror what its page says (RoundRebalanceService.preview) and its link (addOffered)" in {
      differences("round-juror-add-form") { c =>
        acting(c) {
          rebalance.preview(c.round, c.candidate.getId).refusal.map(e => Refused(e.key): Availability)
            .getOrElse(if (RoundRebalanceHandler.addOffered(c.round)) Offered else Hidden)
        }
      } must beEmpty
    }

    "say of a reassign what its page says (reassignPreview) and its link (reassignableJurors)" in {
      differences("round-juror-reassign-form") { c =>
        acting(c) {
          rebalance.reassignPreview(c.round, c.c.jurors.head.getId).refusal.map(e => Refused(e.key): Availability)
            .getOrElse(if (RoundReassign.reassignableJurors(c.round).nonEmpty) Offered else Hidden)
        }
      } must beEmpty
    }

    "say of the jurors per file what the round form shows (RoundQuorum.offered) and what the change answers each number (RoundQuorum.refusal, through the preview), for the admin who judges it too (2026-12-10), also of rounds where no juror can take files" in {
      val c = phaseContest()
      val candidate = candidateOf(c)
      def update(q: SQL[Nothing, NoExtractor]): Unit = q.update(): Unit
      // an open and a stopped round whose jurors are all paused, each of whom would take files once resumed
      val paused = Seq(Phase.Open, Phase.Stopped).map { phase =>
        val r = roundIn(c, phase)
        update(sql"UPDATE round_user SET active = FALSE WHERE round_id = ${r.getId}")
        phase -> Round.findById(r.getId).get
      }
      // an open round whose only juror's row is the admin who judges it (in the contest's jury by no membership), paused
      val noTaker = {
        val r = roundIn(c, Phase.Open)
        update(sql"DELETE FROM round_user WHERE round_id = ${r.getId} AND user_id <> ${c.adminJuror.getId}")
        update(sql"UPDATE round_user SET active = FALSE WHERE round_id = ${r.getId}")
        Phase.Open -> Round.findById(r.getId).get
      }
      val all = casesOf(c, candidate, Phase.all.map(phase => phase -> roundIn(c, phase)) ++ paused :+ noTaker)
      def answersOf(r: Round) =
        all.filter(cs => cs.round.getId == r.getId && cs.administers).map(_.answers("round-quorum-form")).distinct
      (paused.flatMap(p => answersOf(p._2)).distinct === Seq(Refused(RoundQuorum.NoneActivePausedKey))) and
        (answersOf(noTaker._2) === Seq(Refused(RoundQuorum.NoneActiveAddKey))) and
        (differences("round-quorum-form", all) { c =>
          acting(c) {
            if (RoundQuorum.offered(c.round)) {
              // what the change itself answers every number from all jurors to one above the round's: offered if one
              // passes; refused, in its one reason, if none does
              val answers =
                (0 to c.round.distribution + 1).map(n => RoundQuorum.preview(c.round, Some(n)).refusal.map(_.key))
              if (answers.contains(None)) Offered
              else Refused(answers.flatten.distinct.mkString(" | "))
            } else if (c.round.distributing) Hidden
            else RoundQuorum.preview(c.round, Some(if (c.round.distribution == 1) 2 else 1)).refusal
              .fold[Availability](Hidden)(e => Refused(e.key))
          }
        } must beEmpty)
    }

    "say of a change of the files what the round form shows beside the source (sourceEditState), then a job on the key" in {
      def state(c: Case, busyKey: String, linked: => Option[String]): Availability =
        RoundSourcePreviewController.sourceEditState(c.session, c.round) match {
          case None                                 => Hidden
          case Some(h: SourceEditState.HalfApplied) => Refused(RoundJobGate.keyOf(h.job))
          case Some(SourceEditState.Offered)        =>
            if (c.keyActive) Refused(busyKey) else linked.fold[Availability](Offered)(Refused(_))
        }
      // a round that takes this one's files, or leaves them out, has a job (RoundMembershipHandler.refusal)
      def linkedBusy(c: Case): Option[String] = {
        val rounds = Round.findByContest(c.round.contestId)
        Option.when((RoundLineage.links(c.round, rounds).next ++ RoundLineage.excluders(c.round, rounds))
          .exists(r => JobJdbc.activeByDedupeKey(RoundDistributionHandler.dedupeKey(r.getId)).isDefined))(
          RoundMembershipHandler.LinkedBusyKey)
      }
      val all = cases()
      (differences("round-source-preview-submit", all)(state(_, RoundSourcePreviewController.BusyKey, None)) ++
        differences("round-source-apply-submit", all)(c =>
          state(c, RoundMembershipHandler.BusyKey, linkedBusy(c)))) must beEmpty
    }

    "say of Distribute what the round's setup step says (RoundNextStep)" in {
      differences("round-jurors-form") { c =>
        acting(c) {
          RoundNextStep.of(c.round, c.distribution, RoundNextStep.inCount(c.round)) match {
            case None                                 => Hidden
            case Some(step) if step.distributeAllowed => Offered
            case Some(step)                           => Refused(step.state.reasonKey.get)
          }
        }
      } must beEmpty
    }

    "say of a start or a stop what RoundStartBlock says" in {
      differences("round-start-stop") { c =>
        acting(c) {
          RoundStartBlock.of(c.round).fold[Availability](Offered)(block =>
            Refused(RoundStartBlock.refusedKey(block, User.findRoundJurors(c.round.getId).nonEmpty,
              RoundStartBlock.reviewFirst(c.distribution))))
        }
      } must beEmpty
    }

    "say of a start or a stop in a retired contest what Round.setActiveOutcome answers, for every round given out or held" in {
      val c = phaseContest()
      val rounds =
        (Phase.givenOut ++ Phase.held).toSeq.sortBy(Phase.all.indexOf(_)).map(phase => phase -> roundIn(c, phase))
      sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ${c.id}".update()
      val all = casesOf(c, c.jurors.head, rounds)
      // what the page posts (snippets/startStop): a Stop of a round open, or held to open again when its job ends
      // (RoundJobHold, the state it takes then); a Start of any other (a frozen round is inactive: Round.freeze).
      // Asked once per round, after every account's answer is read: a Stop done changes the round
      lazy val outcome: Map[Long, Round.StartStop] = rounds.map { case (_, r) =>
        val stored = Round.findById(r.getId).get
        val open = RoundJobHold.of(stored).fold(stored.active)(_.open)
        r.getId -> Round.setActiveOutcome(r.getId, active = !open, c.admin.id)
      }.toMap
      val diffs = differences("round-start-stop", all) { c =>
        acting(c)(
          if (outcome(c.round.getId) == Round.StartStop.Refused) Refused("round.start.refused.retired") else Offered)
      }
      // root: a retired contest's admins administer it no more (ContestPermission), so they have no Start or Stop
      val byPhase = all.filter(_.account == "root").map(c => c.phase -> c.answers("round-start-stop")).toMap
      (all.map(_.facts.contestRetired).distinct must_== Seq(true)) and (diffs must beEmpty) and
        (byPhase must_== Map[Phase, Availability](Phase.Open -> Offered, Phase.HeldOpen -> Offered,
          Phase.Stopped -> Refused("round.start.refused.retired"),
          Phase.HeldStopped -> Refused("round.start.refused.retired"),
          Phase.FrozenForOther -> Refused("round.start.refused.retired"),
          Phase.LeftFrozen -> Refused("round.start.refused.retired")))
    }

    "say of \"Find the matching files again\" what RoundStartBlock.mayFindFilesAgain says" in {
      differences("round-find-again")(c =>
        acting(c)(if (RoundStartBlock.mayFindFilesAgain(c.round)) Offered else Hidden)) must beEmpty
    }

    "say of a juror's pause what the POST answers (setJurorActive), where the jurors' table has the button" in {
      differences("round-juror-pause") { c =>
        // the table has no Pause/Resume for a round being created (roundStatTable: `round.distributing`); else the
        // POST's answer, asked with the juror's state as it is: nothing changes
        def refused = !RoundRebalanceService.setJurorActive(c.round.getId, c.c.jurors.head.getId, active = true)
        acting(c)(if (c.round.distributing) Hidden else if (refused) Refused("round.juror.busy") else Offered)
      } must beEmpty
    }

    "say of disqualifying and requalifying what a press is answered (RoundConflictsService.queueIn, the tab's words), for every phase and viewer, the admin who judges the open round included [part 3]" in {
      def gate(c: Case): Availability = acting(c)(refusal(c))
      val all = cases()
      (differences("coi-disqualify", all)(gate) ++ differences("coi-requalify", all)(gate)) must beEmpty
    }

    "say on Matching files' Disqualified tab, from the facts its header reads, what a press is answered: in every phase, and for a round with a job on its key or a change half applied [design D, step 4, part 2]" in {
      val c = phaseContest()
      // beside a round of every phase: a stopped round and an open one with a job on their key that does not hold them,
      // a stopped round with a change half applied
      val busyStopped = roundIn(c, Phase.Stopped)
      val busyOpen = roundIn(c, Phase.Open)
      Seq(busyStopped, busyOpen).foreach(r =>
        job(c, r, RoundDistributionHandler.Kind, None, "roundId" -> r.getId,
          "mode" -> RoundDistributionHandler.Mode.Distribute))
      val half = roundIn(c, Phase.Stopped)
      halfApplied(c, half)
      val rounds = Phase.all.map(phase => phase -> roundIn(c, phase)) ++
        Seq(busyStopped, busyOpen, half).map(r =>
          RoundPhases.read(Round.findById(r.getId).get) -> Round.findById(r.getId).get)
      val all = casesOf(c, c.jurors.head, rounds)
      // the tab's own reading (RoundReviewController.files): the header's phase and facts, with what the two actions need
      def tab(cs: Case, action: Int): Availability = {
        val reading = RoundPhases.reading(cs.round)
        val facts = cs.viewer.filter(RoundHeader.factsNeeded(_, reading.phase)).map(_ =>
          RoundActionFacts.withConflicts(cs.round,
            RoundActionFacts.forHeader(cs.round, reading.latestJob)(AutoSession))(AutoSession))
        val (disqualify, requalify) = RoundReviewController.conflictActions(Some(reading.phase), cs.viewer, facts)
        if (action == 0) disqualify else requalify
      }
      def gate(cs: Case): Availability = acting(cs)(refusal(cs))
      val diffs = all.flatMap { cs =>
        val (d, r, g) = (tab(cs, 0), tab(cs, 1), gate(cs))
        Option.when(d != g || r != g)(
          s"${cs.phase.id} (round ${cs.round.getId}), ${cs.account}: the tab says $d and $r, the gate $g")
      }
      val admin = all.filter(_.account == "admin").drop(Phase.all.size).map(gate)
      (diffs must beEmpty) and
        // not by seeing nothing: the three extra rounds are refused by their job and their half-applied change
        (admin.take(2) must_== Seq(Refused("coi.action.busy"), Refused("coi.action.busy"))) and
        (admin(2) must_== Refused(RoundJobGate.keyOf(RoundJobGate.halfApplied(half.getId).get))) and
        (all.exists(cs => cs.phase == Phase.Stopped && gate(cs) == Offered) must beTrue) and
        // part 3: an open round offered as a stopped one, also to the admin who judges it (the maintainer, 2026-12-10)
        (all.filter(cs => cs.phase == Phase.Open && cs.round.getId == rounds.find(_._1 == Phase.Open).get._2.getId)
          .map(cs => cs.account -> gate(cs)).toMap.view.filterKeys(
            Set("admin", "root", "admin who judges it")).toMap must_==
          Map[String, Availability]("admin" -> Offered, "root" -> Offered, "admin who judges it" -> Offered))
    }

    "say of the round form's two saves and its image cache what the form decides (RoundService.reapplyable; settingUp)" in {
      def reapplyable(c: Case) = RoundService.reapplyable(c.round)(AutoSession)
      val all = cases()
      (differences("round-form-reapply", all)(c => acting(c)(if (reapplyable(c)) Offered else Hidden)) ++
        differences("round-form-save", all)(c => acting(c)(if (reapplyable(c)) Hidden else Offered)) ++
        differences("round-cache-start", all)(c =>
          acting(c)(if (reapplyable(c) || c.round.inReview) Hidden else Offered))) must beEmpty
    }

    "say of the conflicts' own Save what RoundEditState.excludeCoi locks and the save refuses of the tick (RoundConflictsService.leaveOutIn, as the account, rolled back), for a round of every phase, its box off and on [task B5]" in {
      val c = phaseContest()
      val off = Phase.all.map(phase => phase -> roundIn(c, phase))
      // the same phases with the box on, and a stopped round with a change half applied
      val on = Phase.all.map { phase =>
        val r = roundIn(c, phase)
        TestData.setExcludeCoi(r.getId, excludeCoi = true)
        phase -> Round.findById(r.getId).get
      }
      val half = roundIn(c, Phase.Stopped)
      halfApplied(c, half)
      val all = casesOf(c, c.jurors.head, off ++ on :+ (Phase.Stopped -> Round.findById(half.getId).get))
      val service = new RoundConflictsService(
        new JobScheduler(Nil,
          JobScheduler.Settings(mode = JobScheduler.Mode.Inline)))
      def save(cs: Case): Availability = acting(cs) {
        val stored = Round.findById(cs.round.getId).get
        if (!RoundEditState.givenOut(stored)) Hidden
        else RoundEditState.load(stored, Round.findByContest(stored.contestId), criteriaEnabled = true,
          sourceNote = RoundSourcePreviewController.editsSource(cs.session, stored)).excludeCoi.reason match {
          case Some((key, _))            => Refused(key)
          case None if stored.excludeCoi => Offered
          case None                      =>
            val outcome = DB.localTx { implicit s =>
              val o = service.leaveOutIn(cs.session, stored)
              s.connection.rollback()
              o
            }
            outcome match {
              case Left(e) if e.key == "coi.action.busy" || e.key == "coi.action.setup" =>
                Refused("coi.remove.distributing")
              case Left(e) if RoundConflictsService.FlagUnset(e.key) => Refused(e.key)
              case _                                                 => Offered
            }
        }
      }
      val diffs = differences("round-coi-save", all)(save)
      val admin = all.filter(_.account == "admin").map(cs => cs.phase -> cs.answers("round-coi-save"))
      (diffs must beEmpty) and
        // not by seeing nothing: held rounds refuse the tick, offer the untick; the half-applied round refuses both
        (admin.count(_._2 == Refused("coi.remove.distributing")) === 2) and
        (admin.last._2 === Refused(RoundEditState.CoiLockedKey)) and
        // the admin who judges the open round is offered the box as the admin is (the maintainer, 2026-12-10)
        (all.filter(cs => cs.account == "admin who judges it" && cs.phase == Phase.Open).map(
          _.answers("round-coi-save")) must
          contain(be_==(Offered: Availability)).forall)
    }

    "say of \"Give out the files\" what RoundService.distributeNewFiles itself answers the account, for a round of every phase and one with a change half applied: the job it queues taken out again [D1, 2026-12-09]" in {
      val c = phaseContest()
      // a round given out with no juror (its jurors' rows and votes taken out): the "no jurors" refusal
      // (round.new.files.locked; distributeNewFiles' DistributeImages.checkJury) compared too (fix round G6)
      val bare = roundIn(c, Phase.Stopped)
      sql"DELETE FROM criteria_rate WHERE vote_id IN (SELECT id FROM vote WHERE round_id = ${bare.getId})".update()
      sql"DELETE FROM vote WHERE round_id = ${bare.getId}".update()
      sql"DELETE FROM round_user WHERE round_id = ${bare.getId}".update(): Unit
      val half = roundIn(c, Phase.Stopped)
      halfApplied(c, half)
      val all = casesOf(c, c.jurors.head,
        Phase.all.map(phase => phase -> roundIn(c, phase)) :+
          (Phase.Stopped -> Round.findById(bare.getId).get) :+ (Phase.Stopped -> Round.findById(half.getId).get))
      // Refusals of distributeNewFiles no fixture round here reaches, each held by a spec of its own: a failed fill given
      // up after its attempts (GivenUp: RoundDistributionJobSpec), the previous rounds unreadable (previousRounds:
      // PreviousRoundsMergeSpec), a round it leaves out or one leaving it out being filled (excludedRounds,
      // requireNoExcluderBusy: ExcludeRoundsSpec), more jurors per file than jurors (checkJury: DistributeImagesSpec, and
      // RoundEditPageSpec through the form), "Also give out the waiting files" alone on a round without such files (the
      // top-up's require: no spec refuses it; File rules shows that tick only where a round has them)
      // the save's own service on a scheduler that never runs a job: what it queues stays queued until taken out below
      val service = new RoundService(Round,
        new JobScheduler(Seq(TestRoundServices.handler()),
          JobScheduler.Settings(mode = JobScheduler.Mode.Background)),
        TestRoundServices.handler(), PoolTxRunner)
      def lastId(table: SQLSyntax): Long =
        sql"SELECT COALESCE(MAX(id), 0) FROM $table".map(_.long(1)).single().get
      // the press as RoundController's save makes it ("Distribute new files" ticked, nothing listed), read as the page
      // reads an answer: a job queued or resumed, offered; any refusal by its key (a require's text by its own, so that a
      // refusal of another kind shows as a difference); the job and the change log's rows it wrote taken out, so that each
      // account presses the round as stored
      def give(cs: Case): Availability = acting(cs) {
        val stored = Round.findById(cs.round.getId).get
        if (!RoundEditState.givenOut(stored)) Hidden
        else {
          val (jobs, changes) = (lastId(sqls"job"), lastId(sqls"contest_change"))
          val answer: Availability =
            try service.distributeNewFiles(stored.getId, cs.session.id, newFiles = true) match {
                case RoundService.AlreadyRunning(_)                    => Refused("round.distribute.running")
                case RoundService.GivenUp(_)                           => Refused("round.distribute.attempts")
                case RoundService.Started(_) | RoundService.Resumed(_) => Offered
              }
            catch {
              case e: RoundDistributionHandler.ExcludeRoundsRefused => Refused(e.refusal.key)
              case e: IllegalArgumentException
                  if User.findRoundJurors(stored.getId).isEmpty &&
                    String.valueOf(e.getMessage).contains("empty jury") => Refused("round.new.files.locked")
              case e: IllegalArgumentException => Refused(s"require: ${e.getMessage}")
            }
          // the round's contest's rows only: other examples' rows stay (testing practices §2.1a)
          sql"DELETE FROM contest_change WHERE id > $changes AND contest_id = ${stored.contestId}".update()
          sql"DELETE FROM job WHERE id > $jobs AND contest_id = ${stored.contestId}".update(): Unit
          answer
        }
      }
      val admin = all.filter(_.account == "admin").map(_.answers("round-new-files"))
      (differences("round-new-files", all)(give) must beEmpty) and
        // not by seeing nothing: the held rounds' job, the half-applied round's key, and offered where nothing refuses
        (admin.count(_ == Refused("round.distribute.running")) === 2) and
        (admin.last must beLike { case Refused(k) => RoundJobGate.HalfAppliedKeys(k) must beTrue }) and
        (admin(admin.size - 2) === Refused("round.new.files.locked")) and
        (admin.count(_ == Offered) must be_>=(3))
    }

    "say of the vote type and the highest rate what RoundService.ratingChangeRefusal says, in every phase" in {
      differences("round-rating-save")(rating) must beEmpty
    }

    "say of the vote type and the highest rate what ratingChangeRefusal says in each state that refuses it" in {
      val c = phaseContest()
      def rows(r: Round) = VoteJdbc.byRound(r.getId)
      // given out with a cast vote; with a criterion's mark only (partly rated: its vote's rate still 0); with a vote
      // aside only (its file deleted on Commons)
      val cast = roundIn(c, Phase.Open)
      TestData.rateVote(rows(cast).head.pageId, rows(cast).head.juryId, cast.getId, 1)
      val marked = roundIn(c, Phase.Stopped)
      val Seq(criterion, other) = CriterionJdbc.all().take(2).map(_.id)
      DB.localTx { implicit s =>
        Round.updateRates(marked.getId, Round.ratesById(5))
        RoundCriterion.insert(marked.getId, Seq(criterion, other))
        sql"INSERT INTO criteria_rate (vote_id, criterion_id, rate) VALUES (${rows(marked).head.getId}, $criterion, 3)".update(): Unit
      }
      val aside = roundIn(c, Phase.Stopped)
      DB.localTx { implicit s =>
        val id = rows(aside).head.getId
        sql"INSERT INTO vote_aside SELECT * FROM vote WHERE id = $id".update()
        sql"UPDATE vote_aside SET rate = 1 WHERE id = $id".update()
        sql"DELETE FROM vote WHERE id = $id".update(): Unit
      }
      // a later round taking its files, of a round held in review and of one given out
      val takenReady = roundIn(c, Phase.Ready)
      val takenOpen = roundIn(c, Phase.Open)
      Seq(takenReady, takenOpen).foreach(r =>
        TestData.insertRound(Round(None, 0, Some(s"After ${r.getId}"), c.id, previous = Some(r.getId.toString))))
      // a job on its key that does not hold it (queued); a change half applied
      val busy = roundIn(c, Phase.Open)
      job(c, busy, RoundDistributionHandler.Kind, None, "roundId" -> busy.getId,
        "mode" -> RoundDistributionHandler.Mode.Distribute)
      val half = roundIn(c, Phase.Stopped)
      halfApplied(c, half)
      // and one with rows of rate 0 only, which offers it
      val free = roundIn(c, Phase.Stopped)
      val all = casesOf(c, c.jurors.head,
        Seq(cast, marked, aside, takenReady, takenOpen, busy, half, free)
          .map(r => RoundPhases.read(Round.findById(r.getId).get) -> Round.findById(r.getId).get))
      val keys = all.filter(_.account == "admin").map(_.answers("round-rating-save"))
      (differences("round-rating-save", all)(rating) must beEmpty) and
        (keys must_== Seq(RoundService.RatingVotedKey, RoundService.RatingVotedKey, RoundService.RatingVotedKey,
          RoundService.RatingTakenKey, RoundService.RatingTakenKey, RoundService.RatingJobKey,
          RoundService.RatingHalfAppliedKey)
          .map(Refused(_)) :+ Offered)
    }

    "offer root's repair of the round's file list to root in every phase and to nobody else (the module's answer; the builder's refusals of every other account are RoundImageCheckAuthorizationSpec's) [design D, step 4, task 7]" in {
      differences("round-files-repair") { c =>
        if (c.session.hasRole(User.ROOT_ROLE)) Offered else Hidden
      } must beEmpty
    }

    "say of root's Release what RoundFreezes.leftFrozen says" in {
      differences("round-release-freeze") { c =>
        if (c.session.hasRole(User.ROOT_ROLE) && RoundFreezes.leftFrozen(Seq(c.round)).nonEmpty) Offered else Hidden
      } must beEmpty
    }

    "name its refusals by the application's message keys" in {
      val all = RoundFacts(busy = true)
      def keys(action: String, facts: RoundFacts = RoundFacts()) =
        (for (p <- Phase.all; v <- Viewer.all) yield RoundActions.of(p, v, facts)(action)).collect {
          case Refused(key) => key
        }.toSet
      keys("round-juror-add-form") ++ keys("round-juror-add-form", all) must_== Set(RoundRebalanceHandler.BusyKey,
        RoundRebalanceHandler.FrozenKey, RoundRebalanceHandler.SettingUpKey)
      keys("round-juror-add-form", RoundFacts(contestRetired = true)) must contain(RoundRebalanceHandler.RetiredKey)
      keys("round-juror-add-form", RoundFacts(legacy = true)) must contain(RoundRebalanceHandler.LegacyKey)
      keys("round-juror-reassign-form") must_== Set(RoundRebalanceHandler.BusyKey, RoundRebalanceHandler.FrozenKey,
        RoundRebalanceHandler.ReassignNotRunningKey)
      keys("round-juror-reassign-form", RoundFacts(legacy = true)) must contain(RoundRebalanceHandler.ReassignLegacyKey)
      keys("round-quorum-form") ++ keys("round-quorum-form", all) must_== Set(RoundQuorum.BusyKey,
        RoundRebalanceHandler.FrozenKey)
      keys("round-quorum-form", RoundFacts(takers = false)) ++ keys("round-quorum-form",
        RoundFacts(takers = false, resumable = true)) must
        contain(allOf(RoundQuorum.NoneActiveAddKey, RoundQuorum.NoneActivePausedKey))
      keys("round-source-preview-submit", all) must_== Set(RoundSourcePreviewController.BusyKey)
      keys("round-source-apply-submit") ++ keys("round-source-apply-submit", all) must_==
        Set(RoundMembershipHandler.BusyKey, RoundMembershipHandler.LinkedBusyKey)
      keys("round-start-stop", RoundFacts(reapplyCancelled = true)) ++ keys("round-start-stop") must_==
        RoundStartBlock.All.map(_.refusedKey).toSet
      // the rating's: every state's key of RoundService.ratingChangeRefusal but "files not found" (hidden there)
      Seq(RoundFacts(votesCast = true), RoundFacts(takenByLaterRound = true), RoundFacts(halfApplied = Some("x")), all)
        .flatMap(keys("round-rating-save", _)).toSet ++ keys("round-rating-save") must_==
        (RoundService.RatingKeys.toSet - RoundService.RatingSetupKey)
    }
  }
}
