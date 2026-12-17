package controllers
package round.header

import controllers.round.header.RoundHeaderFixture.{StartStopPhases, builderUser, failedChange, filter, stored}
import db.scalikejdbc._
import flow.{Availability, MenuTab, Phase, RoundActions, Viewer}
import scalikejdbc._
import services.distribution.RoundMembershipHandler
import services.jobs.JobStatus
import testkit.{DbSpec, RoundPhaseFixtures}

/** The header of a round's pages on the database, without the Play app: its buttons against `flow.RoundActions` with
  * the full facts, its tabs' addresses, the statements `RoundHeader.load` runs and the round form's header
  * (`RoundController.formHeader`). The examples that render the header or send a request stay in [[RoundHeaderSpec]].
  */
class RoundHeaderDbSpec extends DbSpec with RoundPhaseFixtures {

  "the header" should {

    "answer its three buttons as flow.RoundActions does with the full facts also where the facts it reads matter: a retired contest, and rounds with a failed change root may abandon, for every phase and each kind of account [fix round 1]" in {
      val c = phaseContest()
      val (seriesAdmin, seriesOrganizer) = seriesAccounts(c)
      val accounts = Seq(c.admin, c.root, c.organizer, c.jurors.head, c.adminJuror, seriesAdmin, seriesOrganizer)
      val rounds = Phase.all.map(phase => phase -> roundIn(c, phase))
      // the header's answers against the full facts' (RoundActionFacts.read), one button at a time, the phase as read
      def compare(label: String) = for {
        (phase, round) <- rounds
        account <- accounts
        user = builderUser(account, c.id)
        r = stored(round)
        viewer <- RoundViewers.of(user, r).toSeq
        h <- RoundHeader.load(r, user, MenuTab.Files, Some(RoundOrigin.Review), filter).toSeq
      } yield {
        val read = RoundPhases.read(r)
        val actions = RoundActions.of(read, viewer, RoundActionFacts.read(user, r))
        val problems = Seq(
          Option.when(h.startStop != (if (StartStopPhases(read)) actions("round-start-stop") else Availability.Hidden))(
            s"start/stop ${h.startStop}"),
          Option.when(h.release != actions("round-release-freeze"))(s"release ${h.release}"),
          Option.when(h.abandon != actions("round-job-abandon"))(s"abandon ${h.abandon}")
        ).flatten.map(p => s"$label, ${phase.id}, ${account.email}: $p")
        (h, problems)
      }
      DB.autoCommit(implicit s => sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ${c.id}".update())
      val retired = compare("retired")
      DB.autoCommit(implicit s => sql"UPDATE contest_jury SET retired_at = NULL WHERE id = ${c.id}".update())
      // a change that failed after saving, on each round given out or held (where root may abandon one)
      rounds.filter { case (phase, _) => StartStopPhases(phase) }.foreach { case (_, r) => failedChange(c, stored(r)) }
      val failed = compare("failed change")
      // not by comparing nothing: the retired contest's Start refused somewhere, root offered an abandon somewhere
      (retired.flatMap(_._2) must beEmpty) and (failed.flatMap(_._2) must beEmpty) and
        (retired.exists(_._1.startStop == Availability.Refused("round.start.refused.retired")) must beTrue) and
        (failed.exists(_._1.abandon == Availability.Offered) must beTrue)
    }

    "lead each tab to its page with the Rounds page's whole filter (Matching files with its Status too, design D step 4), File rules to its one address for an admin and an organizer, with no origin [design D, step 5]" in {
      val c = phaseContest()
      val r = stored(roundIn(c, Phase.Open))
      val id = r.getId
      def urls(account: User) =
        RoundHeader.load(r, sessionOf(account, c.id), MenuTab.Statistics, Some(RoundOrigin.Stat), filter).toSeq.flatMap(
          _.tabs).map(t => t.tab.id -> t.url).toMap
      // the header on its tab's own page: the page the tab is for that account (File rules: the form, or an
      // organizer's Round info)
      def own(account: User, here: MenuTab) =
        RoundHeader.load(r, sessionOf(account, c.id), here, Some(RoundHeader.originOf(here, account != c.organizer)),
          filter)
      def origin(account: User, here: MenuTab) = own(account, here).flatMap(_.origin)
      val q = "status=active&type=rated"
      def rules(account: User, here: MenuTab) = own(account, here).toSeq.flatMap(_.tabs)
        .find(_.tab == MenuTab.Rules).flatMap(_.url)
      val form = s"/admin/rounds/$id/rules"
      (urls(c.admin) === Map(
        // File rules, a tab: the filter, no origin (design D, step 5, question B7)
        "rules" -> Some(s"$form?$q"),
        "files" -> Some(s"/admin/rounds/$id/files?$q"),
        "jurors" -> Some(s"/admin/rounds/$id/jurors?$q"),
        "stat" -> Some(s"/roundstat/$id?$q"))) and
        (urls(c.root) === urls(c.admin)) and
        (urls(c.organizer) === Map(
          "rules" -> Some(s"$form?$q"),
          "files" -> Some(s"/admin/rounds/$id/files?$q"),
          "stat" -> Some(s"/roundstat/$id?$q"))) and
        (MenuTab.all.map(origin(c.admin, _)) === Seq(RoundOrigin.Rules, RoundOrigin.Review, RoundOrigin.Jurors,
          RoundOrigin.Stat).map(Some(_))) and
        (origin(c.organizer, MenuTab.Rules) must beSome[RoundOrigin](RoundOrigin.Rules)) and
        // on its own page the current tab is the page itself (text, never a link to it)
        (MenuTab.all.map(t => own(c.admin, t).toSeq.flatMap(_.tabs).filter(_.current).map(x => (x.tab, x.own))) ===
          MenuTab.all.map(t => Seq(t -> true))) and
        // from each page the same address, with no origin
        (Seq(MenuTab.Files, MenuTab.Jurors, MenuTab.Statistics).map(rules(c.admin, _)) === Seq.fill(3)(
          Some(s"$form?$q"))) and
        (rules(c.admin, MenuTab.Rules) must beSome(s"$form?$q")) and
        (Seq(MenuTab.Files, MenuTab.Statistics).map(rules(c.organizer, _)) === Seq.fill(2)(Some(s"$form?$q"))) and
        (RoundHeader.load(r, sessionOf(c.jurors.head, c.id), MenuTab.Statistics, Some(RoundOrigin.Stat),
          filter) must beNone)
    }

    "lead File rules from a page no origin names to its one address with the filter, never an origin passed on: File rules has no Back [fix round 1, item 4; design D, step 5, question B7]" in {
      val c = phaseContest()
      val open = stored(roundIn(c, Phase.Open))
      val id = open.getId
      val q = "status=active&type=rated"
      def rules(here: MenuTab, account: User = c.admin) =
        RoundHeader.load(open, builderUser(account, c.id), here, None, filter).toSeq.flatMap(_.tabs)
          .find(_.tab == MenuTab.Rules).flatMap(_.url)
      (rules(MenuTab.Rules) must beSome(s"/admin/rounds/$id/rules?$q")) and
        (rules(MenuTab.Files) must beSome(s"/admin/rounds/$id/rules?$q")) and
        (rules(MenuTab.Files, c.organizer) must beSome(s"/admin/rounds/$id/rules?$q"))
    }

    "read the round, its jobs and its hold once: no statement run twice with the same values, for an open round and a held one" in {
      val c = phaseContest()
      val open = stored(roundIn(c, Phase.Open))
      val held = stored(roundIn(c, Phase.HeldOpen))
      val user = builderUser(c.admin, c.id)
      def statements(r: Round): Seq[String] = {
        val seen = scala.collection.mutable.ListBuffer.empty[String]
        val previous = GlobalSettings.queryCompletionListener
        GlobalSettings.queryCompletionListener = (sql, params, ms) => {
          seen.synchronized(seen += (sql + " " + params.mkString("[", ", ", "]"))); previous(sql, params, ms)
        }
        try RoundHeader.load(r, user, MenuTab.Statistics, Some(RoundOrigin.Stat), filter) must beSome
        finally GlobalSettings.queryCompletionListener = previous
        seen.synchronized(seen.toList)
      }
      val (o, h) = (statements(open), statements(held))
      def repeated(all: Seq[String]) = all.groupBy(identity).collect { case (sql, n) if n.size > 1 => s"${n.size}x $sql" }
      // the counts, for the report
      println(s"RoundHeader.load statements: open round ${o.size}, held round ${h.size}")
      // the listener fired: an empty list would have no statement run twice either (the narrowed facts,
      // RoundActionFacts.forHeader: 6 for the open round, 7 for the held one since round_conflicts joined the pausing kinds)
      (o.size must beGreaterThan(2)) and (h.size must beGreaterThan(2)) and
        (repeated(o) must beEmpty) and (repeated(h) must beEmpty)
    }

    "read no fact where it shows no button: an organizer's on an open round, an admin's on a round being set up (only the viewer and the phase's reading)" in {
      val c = phaseContest()
      val open = stored(roundIn(c, Phase.Open))
      val ready = stored(roundIn(c, Phase.Ready))
      def statements(run: => Any): Set[String] = {
        val seen = scala.collection.mutable.ListBuffer.empty[String]
        val previous = GlobalSettings.queryCompletionListener
        GlobalSettings.queryCompletionListener = (sql, params, ms) => {
          seen.synchronized(seen += (sql + " " + params.mkString("[", ", ", "]"))); previous(sql, params, ms)
        }
        try run
        finally GlobalSettings.queryCompletionListener = previous
        seen.synchronized(seen.toSet)
      }
      def check(account: User, r: Round, viewer: Viewer) = {
        val user = builderUser(account, c.id)
        // the viewer and the phase's reading first, then the facts, then load: a statement load runs is one of the first
        val base = statements { RoundViewers.of(user, r); RoundPhases.reading(r) }
        val facts = statements {
          val rd = RoundPhases.reading(r);
          RoundActionFacts.read(user, r, rd.latestJob, rd.latestDistribution)(AutoSession)
        }
        val load = statements(RoundHeader.load(r, user, MenuTab.Statistics, Some(RoundOrigin.Stat), filter))
        // not by counting nothing: the reading has statements (its latest jobs of every kind in one,
        // JobJdbc.latestBySubjectsOfKinds, and its hold: two at least), and the facts' read has statements of its own,
        // which load runs none of
        (RoundViewers.of(user, r) must beSome(viewer)) and (RoundHeader.factsNeeded(viewer,
          RoundPhases.read(r)) must beFalse) and
          (base.size must beGreaterThan(1)) and ((facts -- base).size must beGreaterThan(5)) and
          ((load -- base) must beEmpty) and (load.intersect(facts -- base) must beEmpty)
      }
      check(c.organizer, open, Viewer.Organizer) and check(c.admin, ready, Viewer.Admin) and
        // and where it shows one, it reads them (the buttons as before)
        (RoundHeader.factsNeeded(Viewer.Admin, Phase.Open) must beTrue) and
        (RoundHeader.load(open, builderUser(c.admin, c.id), MenuTab.Statistics, Some(RoundOrigin.Stat), filter).map(
          _.startStop) must beSome(Availability.Offered: Availability))
    }

    "read, where it shows a button, only what its three buttons look at: the contest's retired flag (the latest job's abandon read with the phase), none of the other facts" in {
      val c = phaseContest()
      val open = stored(roundIn(c, Phase.Open))
      val user = builderUser(c.admin, c.id)
      def statements(run: => Any): Seq[String] = {
        val seen = scala.collection.mutable.ListBuffer.empty[String]
        val previous = GlobalSettings.queryCompletionListener
        GlobalSettings.queryCompletionListener = (sql, params, ms) => {
          seen.synchronized(seen += (sql + " " + params.mkString("[", ", ", "]"))); previous(sql, params, ms)
        }
        try run
        finally GlobalSettings.queryCompletionListener = previous
        seen.synchronized(seen.toList)
      }
      val base = statements { RoundViewers.of(user, open); RoundPhases.reading(open) }.toSet
      val facts = statements {
        val rd = RoundPhases.reading(open);
        RoundActionFacts.read(user, open, rd.latestJob, rd.latestDistribution)(AutoSession)
      }.toSet
      val load = statements(RoundHeader.load(open, user, MenuTab.Statistics, Some(RoundOrigin.Stat), filter))
      val beyond = load.filterNot(base)
      // not by counting nothing: the full facts read many statements of their own; load runs one of them, the contest's
      (RoundHeader.factsNeeded(Viewer.Admin, Phase.Open) must beTrue) and ((facts -- base).size must beGreaterThan(
        5)) and
        (beyond.size aka beyond.mkString("; ") must beLessThanOrEqualTo(1)) and
        (beyond.forall(_.contains("contest_jury")) must beTrue)
    }

    "be picked on the round form by the round's id: a new round's three steps; an existing round's as stored; none where its stored row is gone (the form's own h1 then), never a new round's over an edit form" in {
      val c = phaseContest()
      val open = stored(roundIn(c, Phase.Open))
      val user = builderUser(c.admin, c.id)
      val fresh = Round(None, 0, None, contestId = c.id)
      val gone = open.copy(id = Some(open.getId + 1000))
      val created = RoundController.formHeader(fresh, None, user, filter, None)
      val edited = RoundController.formHeader(open, Some(open), user, filter, Some(RoundPhases.reading(open)))
      (created.map(h => (h.round, h.tabs.map(_.step))) must beSome((None, Seq(Some(1), Some(2), Some(3))))) and
        (edited.flatMap(_.round).flatMap(_.id) must beSome(open.getId)) and
        (edited.map(_.here) must beSome(MenuTab.Rules: MenuTab)) and
        (RoundController.formHeader(gone, None, user, filter, None) must beNone)
    }
  }
}

/** The filter, the stored round, the builder's user, the phases with Start and Stop and a failed change of
  * [[RoundHeaderSpec]] and [[RoundHeaderDbSpec]].
  */
private[header] object RoundHeaderFixture extends TestDb with RoundPhaseFixtures {

  val filter: RoundsFilter =
    RoundsFilter.Default.withStatus(RoundsFilter.Status.Active).withKind(RoundsFilter.Kind.Rated)

  def stored(r: Round): Round = roundDao.findById(r.getId).get

  /** The user as a round page's `Secured` builder passes them: the session's in `contestId`, with the derived role of
    * a series grant (each tab's page opts in to it, `derived = true`).
    */
  def builderUser(u: User, contestId: Long): User = Secured.withDerivedRoles(sessionOf(u, contestId))

  /** Where the header has Start and Stop: the phases the design's menu has the button in (flow.models.DesignD). */
  val StartStopPhases: Set[Phase] = Phase.givenOut ++ Phase.held

  /** A change of `r`'s files that failed after saving it: root may abandon it. `subject`: the job's row names the round
    * as its subject, as the application writes it; without, a job of no round. Of any spec's contest (its
    * `RoundPhaseFixtures`).
    */
  def failedChange(c: RoundPhaseFixtures#PhaseContest, r: Round, subject: Boolean = true): Long = DB.localTx {
    implicit s =>
      val state = """{"phase": "remove", "committed": true, "sourceVersion": 999999}"""
      val params =
        s"""{"roundId": ${r.getId}, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Why"}"""
      val (subjectType, subjectId) = if (subject) (Some("round"), r.id) else (None, None)
      sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
          VALUES (${RoundMembershipHandler.Kind}, ${c.id}, $subjectType, $subjectId, ${JobStatus.Failed}, $params, $state)"""
        .updateAndReturnGeneratedKey()
  }
}
