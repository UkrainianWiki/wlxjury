package services.diagnostics

import db.scalikejdbc.{Round, RoundUser, User}
import scalikejdbc._
import services.diagnostics.ContestHealth.Outcome
import services.diagnostics.HealthFixtures._
import services.imports.ImportState
import services.jobs.{JobError, JobStatus}
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique

/** The contest health report (support diagnostics plan, D-1a): each check of the Nepal case, its
  * results and hints, against committed rows (the report reads with `autoSession`).
  */
class ContestHealthSpec extends ScopedDbSpec {

  private def root: User = TestData.createRoot()

  private def keys(report: ContestHealth.Report, code: String): Seq[(Outcome, String, Seq[Long])] =
    report.check(code).toSeq.flatMap(_.hints.map(h => (h.outcome, h.key, h.args)))

  "the Nepal case [A-29]" should {

    "fire H1, H2, H4, H5, H7 and H8 on a reused WLE 2020 contest with WLM 2026 Nepal imports" in {
      val n = nepal()
      val report = ContestHealth.report(n.contest, n.admin)

      // H1: the contest's source and the two WLM 2026 imports name another type and year
      report.check("H1").map(_.outcome) must beSome(Outcome.Warn: Outcome)
      keys(report, "H1") === Seq((Outcome.Warn, "health.h1.warn", Seq(3L)))
      report.contestSource.map(_.differences) must beSome(Seq(ContestIdentity.OtherKind, ContestIdentity.OtherYear))
      report.imports.find(_.job.id == n.wleImport).map(_.identity.mismatch) must beSome(false)
      report.imports.find(_.job.id == n.nepalImport).map(_.identity.mismatch) must beSome(true)

      // H2: the 12 Nepal files are in no country category of this contest
      report.countries.map(_.byCountry) must beSome(Seq("Armenia" -> 8, "Bhutan" -> 6, "Sri Lanka" -> 6))
      report.countries.map(_.none) must beSome(12L)
      keys(report, "H2") === Seq((Outcome.Warn, "health.h2.warn", Seq(12L, 32L)))

      // H4: the page import kept nothing; the winners page left 12 files out as in no country
      keys(report, "H4") === Seq(
        (Outcome.Warn, "health.h4.notincountries", Seq(n.winnersImport, 12L)),
        (Outcome.Warn, "health.h4.nofiles", Seq(n.pageImport)))
      // H5: the prefix-less source was read as a page, and kept nothing
      keys(report, "H5") === Seq((Outcome.Warn, "health.h5.warn", Seq(n.pageImport)))

      // H7: round 1975 is empty, with its source round and filter; H8: round 1974 takes every file
      keys(report, "H7") === Seq((Outcome.Fail, "health.h7.empty", Seq(2L)))
      keys(report, "H8") === Seq((Outcome.Warn, "health.h8.warn", Seq(1L)))
      val r1975 = report.rounds.find(_.round.id == n.round1975.id).get
      r1975.files === 0
      r1975.sources.map(s => s.round.flatMap(_.id) -> s.files) === Seq(n.round1974.id -> 32L)
      r1975.filters.map(f => f.key -> f.value) === Seq("health.filter.selectedBy" -> "1")
      r1975.distribution.map(d => (d.job.status, d.candidatesSeen, d.imagesAdded)) must beSome((JobStatus.Done, 0L, 0L))
      r1975.flagged === Seq("H7")
      report.rounds.find(_.round.id == n.round1974.id).map(_.flagged) must beSome(Seq("H8"))
      // the others pass: no round being created, none frozen, jurors have a round
      Seq("H9", "H10", "H12").map(c => report.check(c).map(_.outcome)) === Seq.fill(3)(Some(Outcome.Pass))
      report.outcome === Outcome.Fail
    }

    "pass H1, H2, H4, H5, H7 and H8 on a contest whose imports match it" in {
      val p = new Pages(10)
      val contest = contestWithFiles("Wiki Loves Earth", 2026, "", Some("Category:Images from Wiki Loves Earth 2026"),
        p(1 to 10))
      inCountries("Category:Images from Wiki Loves Earth 2026 in ", "Nepal" -> p(1 to 6), "Bhutan" -> p(7 to 10))
      importJob(contest, "Category:Images from Wiki Loves Earth 2026", ImportState(seen = 10, inserted = 10))
      round(contest, 1, "First", files = p(1 to 10),
        jurors = Seq(TestData.createAccount(User("J", Unique.email("j", "example.org"), None,
          Set("jury"), contestId = contest.id))))
      val report = ContestHealth.report(contest, root)
      Seq("H1", "H2", "H4", "H5", "H7", "H8", "H9", "H10", "H12").map(c => c -> report.check(c).map(_.outcome)) ===
        Seq("H1", "H2", "H4", "H5", "H7", "H8", "H9", "H10", "H12").map(_ -> Some(Outcome.Pass))
      report.countries.map(_.none) must beSome(0L)
    }

    "not count a national contest's files by country, and compare its country with a source's" in {
      val contest = contestWithFiles("Wiki Loves Monuments", 2026, "Ukraine",
        Some("Category:Images from Wiki Loves Monuments 2026 in Nepal"), Unique.pageIds(3))
      val report = ContestHealth.report(contest, root)
      report.countries must beNone
      keys(report, "H2") === Seq((Outcome.Info, "health.h2.national", Nil))
      report.contestSource.map(_.differences) must beSome(Seq(ContestIdentity.OtherCountry))
      report.check("H1").map(_.outcome) must beSome(Outcome.Warn: Outcome)
    }

    "still catch it with round 1974 stopped lately, and an empty round stopped lately (H7, H8)" in {
      val n = nepal()
      sql"UPDATE round SET status = 'paused', active = FALSE, status_changed_at = NOW(3) WHERE id IN (${n.round1974.getId}, ${n.round1975.getId})"
        .update()
      val report = ContestHealth.report(n.contest, n.admin)
      keys(report, "H7") === Seq((Outcome.Fail, "health.h7.empty", Seq(2L)))
      keys(report, "H8") === Seq((Outcome.Warn, "health.h8.warn", Seq(1L)))
      report.check("H1").map(_.outcome) must beSome(Outcome.Warn: Outcome)
    }

    "catch a round of every file made before the later imports (H8: no source round, no filter)" in {
      val n = nepal()
      // made from the 20 old files, before the Nepal imports
      round(n.contest, 3, "Before the imports", files = n.pages(1 to 20))
      keys(ContestHealth.report(n.contest, n.admin), "H8") ===
        Seq((Outcome.Warn, "health.h8.warn", Seq(1L)), (Outcome.Warn, "health.h8.warn", Seq(3L)))
    }

    "count no file deleted on Commons by country (H2), as the contest's files leave them out" in {
      val n = nepal()
      val deleted = Seq(n.pages(1), n.pages(2), n.pages(101))
      sql"UPDATE images SET deleted_at = NOW(3) WHERE page_id IN ($deleted)".update()
      val report = ContestHealth.report(n.contest, n.admin)
      report.files === 29L
      report.countries.map(_.byCountry) must beSome(Seq("Armenia" -> 6, "Bhutan" -> 6, "Sri Lanka" -> 6))
      report.countries.map(_.none) must beSome(11L)
    }

    "fail H4 on a failed import, and show no other contest's jobs" in {
      val n = nepal()
      val other = contestWithFiles("Wiki Loves Earth", 2026, "", None, Unique.pageIds(1))
      val otherJob = importJob(other, "Category:Secret other contest", ImportState(), status = JobStatus.Failed,
        error = Some(JobError.crashed("ref-other").encode))
      val failed = importJob(n.contest, NepalCategory, ImportState(), status = JobStatus.Failed,
        error = Some(JobError.crashed("ref-1").encode))
      val report = ContestHealth.report(n.contest, n.admin)
      keys(report, "H4").head === ((Outcome.Fail, "health.h4.failed", Seq(failed)))
      report.imports.map(_.job.id) must not(contain(otherJob))
      report.imports.forall(_.job.contestId == n.contest.id) must beTrue
    }

    "note a failed or empty import that a later one of the same source made good (H4)" in {
      val files = Unique.pageIds(10)
      val contest = contestWithFiles("Wiki Loves Earth", 2026, "", None, files)
      inCountries("Category:Images from Wiki Loves Earth 2026 in ", "Nepal" -> files)
      val source = "Category:Images from Wiki Loves Earth 2026"
      val failed = importJob(contest, source, ImportState(), status = JobStatus.Failed,
        error = Some(JobError.crashed("ref-2").encode))
      val empty = importJob(contest, source, ImportState(seen = 0))
      val good = importJob(contest, source, ImportState(seen = 10, inserted = 10))
      keys(ContestHealth.report(contest, root), "H4") === Seq(
        (Outcome.Info, "health.h4.superseded", Seq(empty, good)),
        (Outcome.Info, "health.h4.superseded", Seq(failed, good)))
    }

    "note a winners page's few icons left out, and warn when many files were (H4)" in {
      val files = Unique.pageIds(10)
      val contest = contestWithFiles("Wiki Loves Earth", 2026, "", None, files)
      inCountries("Category:Images from Wiki Loves Earth 2026 in ", "Nepal" -> files)
      val icons = importJob(contest, "Commons:Wiki Loves Earth 2026/Winners",
        ImportState(seen = 200, inserted = 194, notInCountries = 6, byCountry = Some(true)))
      val many = importJob(contest, "Commons:Wiki Loves Earth 2026/Other",
        ImportState(seen = 100, inserted = 50, notInCountries = 50, byCountry = Some(true)))
      keys(ContestHealth.report(contest, root), "H4") === Seq(
        (Outcome.Warn, "health.h4.notincountries", Seq(many, 50L)),
        (Outcome.Info, "health.h4.notincountries.few", Seq(icons, 6L, 200L)))
    }
  }

  "an old contest" should {

    "show nothing wrong: countries not recorded, no import jobs, its past rounds paused years ago" in {
      val contest = oldContest(new Pages(230))
      val report = ContestHealth.report(contest, root)
      report.checks.filter(_.outcome.rank >= Outcome.Warn.rank).map(_.code) must beEmpty
      keys(report, "H2") === Seq((Outcome.Info, "health.h2.unrecorded", Nil))
      keys(report, "H4") === Seq((Outcome.Info, "health.h4.none", Nil))
      keys(report, "H12") === Seq((Outcome.Info, "health.h12.quiet", Seq(14L)))
      Seq("H1", "H5", "H7", "H8", "H9", "H10").map(c => report.check(c).map(_.outcome)) ===
        Seq.fill(6)(Some(Outcome.Pass))
      report.rounds.map(_.open) === Seq(false, false, false)
    }

    "fire H1 when it is reused for WLM 2026 in Nepal, as contest 466 was, and H8 by H1 alone" in {
      val p = new Pages(230)
      val contest = oldContest(p)
      importJob(contest, NepalCategory, ImportState(seen = 12, inserted = 12))
      val report = ContestHealth.report(contest, root)
      keys(report, "H1") === Seq((Outcome.Warn, "health.h1.warn", Seq(1L)))
      // its countries still unrecorded: H2 says so, and no past round is flagged
      keys(report, "H2") === Seq((Outcome.Info, "health.h2.unrecorded", Nil))
      report.check("H8").map(_.outcome) must beSome(Outcome.Pass: Outcome)
      // the real path: a new round of every file, no source round, no filter, running
      round(contest, 4, "Nepal jurying", files = p(201 to 230))
      val after = ContestHealth.report(contest, root)
      keys(after, "H8") === Seq((Outcome.Warn, "health.h8.warn", Seq(4L)))
      keys(after, "H2") === Seq((Outcome.Info, "health.h2.unrecorded", Nil))
    }

    "not count an older contest's files as in no country after one recent import recorded a few (H2, H8)" in {
      val p = new Pages(235)
      val contest = oldContest(p)
      // a winners page imported lately: its 5 files have their countries; the 30 older ones have none
      HealthFixtures.addFiles(contest, p(231 to 235))
      inCountries("Category:Images from Wiki Loves Earth 2019 in ", "Nepal" -> p(231 to 235))
      importJob(contest, "Commons:Wiki Loves Earth 2019/Winners",
        ImportState(seen = 8, inserted = 5, notInCountries = 3, byCountry = Some(true)))
      // with a juror: an open round nobody can vote in is H12's warning
      round(contest, 4, "Every file", files = p(201 to 235),
        jurors = Seq(TestData.createAccount(
          User("J", Unique.email("j", "example.org"), None, Set("jury"), contestId = contest.id))))
      val report = ContestHealth.report(contest, root)
      report.countries.map(c => (c.none, c.noneRecorded)) must beSome((30L, 0L))
      keys(report, "H2") === Seq((Outcome.Info, "health.h2.partly", Seq(30L)))
      report.check("H8").map(_.outcome) must beSome(Outcome.Pass: Outcome)
      report.checks.filter(_.outcome.rank >= Outcome.Warn.rank).map(_.code) must beEmpty
    }
  }

  "the round checks" should {

    "warn on a slow distribution, fail a failed one and a round frozen with no job (H9, H10)" in {
      val files = Unique.pageIds(5)
      val contest = contestWithFiles("Wiki Loves Earth", 2026, "", None, files)
      inCountries("Category:Images from Wiki Loves Earth 2026 in ", "Nepal" -> files)
      val juror =
        TestData.createAccount(User("J", Unique.email("j", "example.org"), None, Set("jury"), contestId = contest.id))
      round(contest, 1, "Open", files = files, jurors = Seq(juror))
      val slow = round(contest, 2, "Slow", status = Round.Status.Draft, distributing = true)
      val slowJob = distributionJob(slow, JobStatus.Running, 2, 1, minutesAgo = 45)
      val failed = round(contest, 3, "Failed", status = Round.Status.Draft, distributing = true)
      val failedJob = distributionJob(failed, JobStatus.Failed, 5, 4,
        error = Some(JobError(JobError.CountMismatchKey, Seq(failed.getId.toString, "3", "4")).encode))
      round(contest, 4, "Frozen", status = Round.Status.Paused, files = files.take(1), freezeCount = 1)

      val report = ContestHealth.report(contest, root)
      // the minutes from the database's clock to the JVM's: 45, give or take the container's drift
      val h9 = keys(report, "H9")
      h9.map { case (o, k, args) => (o, k, args.head, args.last) } === Seq(
        (Outcome.Warn, "health.h9.slow", 2L, slowJob),
        (Outcome.Fail, "health.h9.failed", 3L, failedJob))
      h9.head._3(1) must beBetween(44L, 46L)
      keys(report, "H10") === Seq((Outcome.Fail, "health.h10.fail", Seq(4L)))
      report.rounds.find(_.round.id == failed.id).flatMap(_.distribution.flatMap(_.mismatch)) must beSome((3L, 4L))
      report.rounds.find(_.round.id == failed.id).flatMap(_.distribution.flatMap(_.endCheck)) must beNone
      // a round being created is no empty round (H7), and no round of every file (H8: no mix)
      report.check("H7").map(_.outcome) must beSome(Outcome.Pass: Outcome)
      report.check("H8").map(_.outcome) must beSome(Outcome.Pass: Outcome)
    }

    "show a distribute's failed end check as the job's own error, not as a count check" in {
      val files = Unique.pageIds(5)
      val contest = contestWithFiles("Wiki Loves Earth", 2026, "", None, files)
      val juror =
        TestData.createAccount(User("J", Unique.email("j", "example.org"), None, Set("jury"), contestId = contest.id))
      val left = round(contest, 1, "Left", files = files, jurors = Seq(juror))
      distributionJob(left, JobStatus.Failed, 5, 5,
        error = Some(JobError(JobError.DistributeLeftKey, Seq(left.getId.toString, "2")).encode))
      val waiting = round(contest, 2, "Waiting", files = files, jurors = Seq(juror))
      distributionJob(waiting, JobStatus.Failed, 5, 5,
        error = Some(JobError(JobError.DistributeWaitingKey, Seq(waiting.getId.toString, "1")).encode))

      // cancelled after its end check failed: it keeps the error, and is no failed job to retry
      val cancelled = round(contest, 3, "Cancelled", files = files, jurors = Seq(juror))
      distributionJob(cancelled, JobStatus.Cancelled, 5, 5,
        error = Some(JobError(JobError.DistributeLeftKey, Seq(cancelled.number.toString, "2")).encode))

      val report = ContestHealth.report(contest, root)
      def distribution(r: Round) = report.rounds.find(_.round.id == r.id).flatMap(_.distribution)
      (distribution(cancelled).flatMap(_.job.failure).map(_.key) must beSome(JobError.DistributeLeftKey)) and
        (distribution(cancelled).flatMap(_.endCheck) must beNone) and
        (distribution(left).flatMap(_.mismatch) must beNone) and
        (distribution(left).flatMap(_.endCheck) must beSome(
          JobError(JobError.DistributeLeftKey, Seq(left.getId.toString, "2")))) and
        (distribution(waiting).flatMap(_.mismatch) must beNone) and
        (distribution(waiting).flatMap(_.endCheck).map(_.key) must beSome(JobError.DistributeWaitingKey))
    }

    "warn on a round its filters left almost empty, not on a next round by votes nor a nomination (H7)" in {
      val p = new Pages(300)
      val contest = contestWithFiles("Wiki Loves Earth", 2026, "", None, p(1 to 300))
      inCountries("Category:Images from Wiki Loves Earth 2026 in ", "Nepal" -> p(1 to 300))
      val all = round(contest, 1, "All", files = p(1 to 300))
      round(contest, 2, "By region", files = Seq(p(1)), tweak = _.copy(regions = Some("14")))
      round(contest, 3, "Top", previous = Seq(all.getId), prevSelectedBy = Some(3), files = Seq(p(2)))
      // nominations: small on purpose, with a region filter too
      round(contest, 4, "Category nomination", category = Some("Category:Rare"), files = Seq(p(3)),
        tweak = _.copy(regions = Some("14")))
      round(contest, 5, "Category rule", files = Seq(p(4)),
        tweak = _.copy(categoryClause = Some("x"), regions = Some("14")))
      round(contest, 6, "Special nomination", files = Seq(p(5)),
        tweak = _.copy(specialNomination = Some("Trees"), regions = Some("14")))
      round(contest, 7, "Monuments", files = Seq(p(6)),
        tweak = _.copy(monuments = Some("14-101-0001"), regions = Some("14")))
      keys(ContestHealth.report(contest, root), "H7") === Seq((Outcome.Warn, "health.h7.tiny", Seq(2L, 1L, 300L)))
    }

    "count a round's source without the rounds it leaves out, and warn only up to a few files (H7)" in {
      val p = new Pages(300)
      val contest = contestWithFiles("Wiki Loves Earth", 2026, "", None, p(1 to 300))
      inCountries("Category:Images from Wiki Loves Earth 2026 in ", "Nepal" -> p(1 to 300))
      val big = round(contest, 1, "Big", files = p(1 to 280))
      // 300 files less round 1's 280: 20 it could get, 2 of them kept (not under 1%)
      round(contest, 2, "Leaves out round 1", files = p(281 to 282),
        tweak = _.copy(excludeRounds = Seq(big.getId), regions = Some("14")))
      keys(ContestHealth.report(contest, root), "H7") === Seq((Outcome.Pass, "health.h7.pass", Nil))
      // a half kept by its filter: tiny for a share of 0.9, but 20 files are more than the floor of 10
      val settings = ContestHealth.Settings(tinyRoundShare = 0.9)
      round(contest, 3, "By size", files = p(1 to 20), tweak = _.copy(minImageSize = Some(5000)))
      keys(ContestHealth.report(contest, root, settings), "H7").map(_._3.head) must not(contain(3L))
      round(contest, 4, "By size, few", files = p(1 to 5), tweak = _.copy(minImageSize = Some(9000)))
      keys(ContestHealth.report(contest, root, settings), "H7") === Seq(
        (Outcome.Warn, "health.h7.tiny", Seq(2L, 2L, 20L)),
        (Outcome.Warn, "health.h7.tiny", Seq(4L, 5L, 300L)))
    }

    "say jurors see no round only for a contest with recent activity (H12)" in {
      val quiet = contestWithFiles("Wiki Loves Earth", 2019, "", None, Unique.pageIds(1))
      round(quiet, 1, "Old", status = Round.Status.Finalized, daysAgo = 400)
      keys(ContestHealth.report(quiet, root), "H12") === Seq((Outcome.Info, "health.h12.quiet", Seq(14L)))

      val busyFiles = Unique.pageIds(1)
      val busy = contestWithFiles("Wiki Loves Earth", 2026, "", None, busyFiles)
      importJob(busy, "Category:Images from Wiki Loves Earth 2026", ImportState(seen = 1, inserted = 1))
      keys(ContestHealth.report(busy, root), "H12") === Seq((Outcome.Info, "health.h12.noactive", Nil))
      round(busy, 1, "Open, nobody", files = busyFiles)
      keys(ContestHealth.report(busy, root), "H12") === Seq((Outcome.Warn, "health.h12.jurorspaused", Seq(1L)))
    }

    "warn of each open round no juror can vote in, in a contest with recent activity (H12)" in {
      val p = new Pages(4)
      val contest = contestWithFiles("Wiki Loves Earth", 2026, "", None, p(1 to 2))
      def juror(n: Int) =
        TestData.createAccount(
          User(s"J$n", Unique.email(s"j$n", "example.org"), None, Set("jury"), contestId = contest.id))
      val (j1, j2, j3) = (juror(1), juror(2), juror(3))
      val voting = round(contest, 1, "Voting", files = Seq(p(1)), jurors = Seq(j1))
      val paused = round(contest, 2, "All paused", files = Seq(p(2)), jurors = Seq(j2, j3))
      val stopped = round(contest, 3, "Stopped", status = Round.Status.Paused, files = Seq(p(2)))
      keys(ContestHealth.report(contest, root), "H12") === Seq((Outcome.Pass, "health.h12.pass", Nil))

      // its jurors' voting paused
      sql"UPDATE round_user SET active = FALSE WHERE round_id = ${paused.getId} AND user_id IN (${j2.getId}, ${j3.getId})".update()
      val report = ContestHealth.report(contest, root)
      keys(report, "H12") === Seq((Outcome.Warn, "health.h12.jurorspaused", Seq(2L)))
      report.rounds.find(_.round.id == paused.id).map(_.flagged) must beSome(Seq("H12"))
      report.rounds.find(_.round.id == voting.id).map(_.flagged) must beSome(Seq.empty[String])
      report.rounds.find(_.round.id == stopped.id).map(_.flagged) must beSome(Seq.empty[String])

      // active round_user rows of jurors who can't vote: a deleted account, one removed from the
      // contest, one now its organizer; and a round frozen while open (a job reads it)
      val (gone, removed, organizer) = (juror(4), juror(5), juror(6))
      val noVoter = round(contest, 4, "No voter", files = Seq(p(1)), jurors = Seq(gone, removed, organizer))
      val frozen = round(contest, 5, "Frozen open", status = Round.Status.Paused, files = Seq(p(1)), freezeCount = 1)
      sql"UPDATE users SET deleted_at = NOW() WHERE id = ${gone.getId}".update()
      sql"DELETE FROM user_contest WHERE user_id = ${removed.getId} AND contest_id = ${contest.getId}".update()
      sql"UPDATE user_contest SET role = 'organizer' WHERE user_id = ${organizer.getId} AND contest_id = ${contest.getId}"
        .update()
      sql"UPDATE round SET active_before_freeze = 1 WHERE id = ${frozen.getId}".update()
      keys(ContestHealth.report(contest, root), "H12") === Seq(
        (Outcome.Warn, "health.h12.jurorspaused", Seq(2L)),
        (Outcome.Warn, "health.h12.jurorspaused", Seq(4L)),
        (Outcome.Warn, "health.h12.jurorspaused", Seq(5L)))
      RoundUser.activeCounts(Seq(voting.getId, noVoter.getId)) === Map(voting.getId -> 1)

      // a contest whose only open round is frozen while open, with a juror who can vote: it passes,
      // not "no round is open"
      val frozenOnly = contestWithFiles("Wiki Loves Earth", 2026, "", None, Seq(p(4)))
      val frozenJuror = TestData.createAccount(
        User("F", Unique.email("f", "example.org"), None, Set("jury"), contestId = frozenOnly.id))
      val frozenOpen = round(frozenOnly, 1, "Frozen open", status = Round.Status.Paused, files = Seq(p(4)),
        jurors = Seq(frozenJuror), freezeCount = 1)
      sql"UPDATE round SET active_before_freeze = 1 WHERE id = ${frozenOpen.getId}".update()
      keys(ContestHealth.report(frozenOnly, root), "H12") === Seq((Outcome.Pass, "health.h12.pass", Nil))

      // an old contest's open round nobody can vote in: not checked, as the other checks
      val old = contestWithFiles("Wiki Loves Earth", 2019, "", None, Seq(p(3)))
      round(old, 1, "Left open", files = Seq(p(3)), daysAgo = 400)
      keys(ContestHealth.report(old, root), "H12") === Seq((Outcome.Info, "health.h12.quiet", Seq(14L)))
    }
  }

  "the creators of import jobs" should {

    "be named for members, masked, and for root only outside the contest" in {
      val n = nepal()
      val named =
        TestData.createAccount(
          User("Ann ann@example.org", Unique.email("ann", "example.org"), None, Set("organizer"),
            contestId = n.contest.id))
      val outsider =
        TestData.createAccount(User("Outside Person", Unique.email("out", "example.org"), None, Set.empty))
      importJob(n.contest, NepalCategory, ImportState(), createdBy = named.id)
      importJob(n.contest, NepalCategory, ImportState(), createdBy = outsider.id)
      val asAdmin = ContestHealth.report(n.contest, n.admin).imports.flatMap(_.creator)
      asAdmin.take(2) === Seq(ContestHealth.Creator(None, member = false),
        ContestHealth.Creator(Some("Ann a***@example.org"), member = true))
      val asRoot = ContestHealth.report(n.contest, root).imports.flatMap(_.creator)
      asRoot.head === ContestHealth.Creator(Some("Outside Person"), member = false)
    }
  }
}
