package services.series

import controllers.Secured
import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.{ContestChangeJdbc, ContestJuryJdbc, Round, SeriesJdbc, User, UserContestJdbc}
import scalikejdbc._
import services.diagnostics.HealthFixtures
import services.imports.ImportState
import services.{AccountSearch, AddFromContest, ContestService}
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

import scala.util.Try

/** Root's work on contest series (contest series plan §3.1, §3.5; CY-1): the key of one live
  * contest per series and year, the derived previous year, assigning, moving and unassigning with
  * the identity check, retiring and un-retiring contests and series, the bulk assignment as one
  * batch and its undo, and the change log. Committed rows: the service runs its own transactions.
  */
class ContestSeriesSpec extends ScopedDbSpec {

  /** A limit of [[ContestChangeJdbc.recentBatches]] above every batch a fork holds. */
  private val AllBatches = 100000

  private def root: User = TestData.createRoot()

  private def contest(name: String, year: Int, country: String): ContestJury =
    TestData.insertContest(name, year, country)

  private def reload(c: ContestJury): ContestJury = ContestJuryJdbc.findById(c.getId).get

  /** A live series of the name given: the examples pass one of their own ([[Unique.name]]), as `live_name` is a
    * unique key.
    */
  private def series(name: String, kind: Option[String] = Some("wlm"), country: Option[String] = Some("Nepal"))(implicit
      actor: User): Long =
    ContestSeries.createSeriesTx(name, kind, country, None, actor.getId).toOption.get

  "a series" should {

    "keep one live contest per series and year, derive the previous year, and log each assignment" in {
      implicit val actor: User = root
      val sid = series(Unique.name("Wiki Loves Monuments in Nepal"))
      val c24 = contest("Wiki Loves Monuments", 2024, "Nepal")
      val c25 = contest("Wiki Loves Monuments", 2025, "Nepal")
      val c26 = contest("Wiki Loves Monuments", 2026, "Nepal")
      val dup = contest("Wiki Loves Monuments", 2026, "Nepal")
      Seq(c24, c25, c26).map(c => ContestSeries.setSeries(c.getId, Some(sid), actor.getId, None)) must contain(
        be_==(Right(()))).forall
      ContestSeries.setSeries(dup.getId, Some(sid), actor.getId, None) === Left("series.year.taken")
      ContestSeries.previous(reload(c26)).map(_.getId) must beSome(c25.getId)
      ContestSeries.previous(reload(c24)) must beNone
      // the database key holds by itself too
      Try(sql"UPDATE contest_jury SET series_id = $sid WHERE id = ${dup.getId}".update())
        .isFailure must beTrue
      ContestChangeJdbc.findBySeries(sid, 10).map(_.kind).count(_ == ContestChangeJdbc.SeriesAssigned) === 3
      ContestChangeJdbc.findByContest(c26.getId, 10).map(_.actorId) === Seq(actor.getId)
    }

    "skip a retired contest for the previous year and the key; refuse un-retiring into a taken year" in {
      implicit val actor: User = root
      val sid = series(Unique.name("Wiki Loves Monuments in Nepal"))
      val c24 = contest("Wiki Loves Monuments", 2024, "Nepal")
      val c25 = contest("Wiki Loves Monuments", 2025, "Nepal")
      val c26 = contest("Wiki Loves Monuments", 2026, "Nepal")
      Seq(c24, c25, c26).foreach(c => ContestSeries.setSeries(c.getId, Some(sid), actor.getId, None))
      ContestSeries.retireContest(c25.getId, actor.getId, Some("reused")) === Right(())
      ContestSeries.previous(reload(c26)).map(_.getId) must beSome(c24.getId)
      // the retired 2025 doesn't hold the year: another 2025 contest may join
      val again = contest("Wiki Loves Monuments", 2025, "Nepal")
      ContestSeries.setSeries(again.getId, Some(sid), actor.getId, None) === Right(())
      ContestSeries.unretireContest(c25.getId, actor.getId, None) === Left("series.year.taken")
      ContestSeries.retireContest(c25.getId, actor.getId, None) === Left("contest.already.retired")
      ContestChangeJdbc.findByContest(c25.getId, 10).find(_.kind == ContestChangeJdbc.Retired).flatMap(
        _.comment) must beSome("reused")
    }

    "refuse a contest of another type or country, a retired series, and an unchanged series; move and unassign" in {
      implicit val actor: User = root
      val nepal = series(Unique.name("Wiki Loves Monuments in Nepal"))
      val other = series(Unique.name("WLM Nepal (second)"), Some("wlm"), Some("Nepal"))
      val wle = contest("Wiki Loves Earth", 2025, "Nepal")
      val armenia = contest("Wiki Loves Monuments", 2025, "Armenia")
      val c = contest("Wiki Loves Monuments", 2025, "Nepal")
      ContestSeries.setSeries(wle.getId, Some(nepal), actor.getId, None) === Left("series.identity.mismatch")
      ContestSeries.setSeries(armenia.getId, Some(nepal), actor.getId, None) === Left("series.identity.mismatch")
      ContestSeries.setSeries(c.getId, Some(nepal), actor.getId, None) === Right(())
      ContestSeries.setSeries(c.getId, Some(nepal), actor.getId, None) === Left("series.unchanged")
      ContestSeries.setSeries(c.getId, Some(other), actor.getId, Some("moved")) === Right(())
      reload(c).seriesId must beSome(other)
      ContestSeries.retireSeries(nepal, actor.getId, None) === Right(())
      ContestSeries.setSeries(c.getId, Some(nepal), actor.getId, None) === Left("series.retired.closed")
      ContestSeries.setSeries(c.getId, None, actor.getId, None) === Right(())
      reload(c).seriesId must beNone
      ContestChangeJdbc.findByContest(c.getId, 10).map(_.kind) ===
        Seq(ContestChangeJdbc.SeriesUnassigned, ContestChangeJdbc.SeriesChanged, ContestChangeJdbc.SeriesAssigned)
      // a series of no type or country takes any contest root assigns to it
      val special = series(Unique.name("Ukraine, Animals"), None, None)
      ContestSeries.setSeries(wle.getId, Some(special), actor.getId, None) === Right(())
    }

    "let root assign a contest whose type or country isn't recognised, logged so" in {
      implicit val actor: User = root
      val nepal = series(Unique.name("Wiki Loves Monuments in Nepal"))
      val unread = Seq(contest("WLM", 2021, "Nepal"), contest("Wiki Loves Monuments", 2022, "Непал"),
        contest("Photo contest", 2023, "Nepal"))
      unread.map(c => ContestSeries.setSeries(c.getId, Some(nepal), actor.getId, None)) === Seq(Right(()), Right(()),
        Right(()))
      unread.map(c =>
        ContestChangeJdbc.findByContest(c.getId, 1).head.detail.value.get("identity").map(_.as[String])) ===
        Seq(None, Some(ContestSeries.UnrecognisedIdentity), Some(ContestSeries.UnrecognisedIdentity))
    }

    "keep a contest's creation time when the contest changes later: created_at has no ON UPDATE (V109)" in {
      val c = contest("Wiki Loves Monuments", 2025, "Nepal")
      sql"UPDATE contest_jury SET created_at = '2020-01-02 03:04:05' WHERE id = ${c.getId}".update.apply()
      // a later change of the contest: its name, as the identity form writes it
      sql"UPDATE contest_jury SET name = 'Wiki Loves Earth' WHERE id = ${c.getId}".update.apply()
      val createdAt = sql"SELECT CAST(created_at AS CHAR) FROM contest_jury WHERE id = ${c.getId}"
        .map(_.string(1)).single.apply()
      val extra = sql"""SELECT EXTRA FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()
              AND TABLE_NAME = 'contest_jury' AND COLUMN_NAME = 'created_at'""".map(_.string(1)).single.apply()
      (createdAt === Some("2020-01-02 03:04:05.000")) and (extra === Some(""))
    }

    "keep one live series per name in the database too" in {
      implicit val actor: User = root
      val name = Unique.name("Wiki Loves Monuments in Nepal")
      series(name)
      DB.localTx(implicit s =>
        Try(SeriesJdbc.create(name.toUpperCase, None, None, None, actor.getId)))
        .isFailure must beTrue
    }

    "refuse a duplicate live name; retire, un-retire and rename a series, logged" in {
      implicit val actor: User = root
      val name = Unique.name("Wiki Loves Monuments in Nepal")
      val sid = series(name)
      ContestSeries.createSeriesTx(name.toLowerCase, Some("wlm"), None, None, actor.getId) === Left(
        "series.name.taken")
      ContestSeries.createSeriesTx("   ", None, None, None, actor.getId) === Left("series.name.invalid")
      ContestSeries.rename(sid, Unique.name("WLM in Nepal"), actor.getId) === Right(())
      ContestSeries.retireSeries(sid, actor.getId, None) === Right(())
      ContestSeries.retireSeries(sid, actor.getId, None) === Left("series.already.retired")
      SeriesJdbc.findById(sid).exists(_.retired) must beTrue
      ContestSeries.unretireSeries(sid, actor.getId, None) === Right(())
      ContestChangeJdbc.findBySeries(sid, 10).filter(_.contestId.isEmpty).map(_.kind) === Seq(
        ContestChangeJdbc.Unretired,
        ContestChangeJdbc.Retired, ContestChangeJdbc.Identity, ContestChangeJdbc.Created)
    }

    "refuse retiring a contest while a round is open, paused (frozen while open), being created, or held by a job" in {
      implicit val actor: User = root
      val c = HealthFixtures.contestWithFiles("Wiki Loves Monuments", 2025, "Nepal", None, Unique.pageIds(1))
      val open = HealthFixtures.round(c, 1, "Open")
      ContestSeries.retireContest(c.getId, actor.getId, None) === Left("contest.retire.live.round")
      sql"UPDATE round SET active = 0, freeze_count = 1, active_before_freeze = 1 WHERE id = ${open.getId}".update()
      ContestSeries.retireContest(c.getId, actor.getId, None) === Left("contest.retire.live.round")
      // a creation running, in review or failed: finish or cancel it
      sql"UPDATE round SET freeze_count = 0, distributing = 1 WHERE id = ${open.getId}".update()
      ContestSeries.retireContest(c.getId, actor.getId, None) === Left("contest.retire.draft.round")
      // a cancelled creation doesn't keep it
      sql"UPDATE round SET status = 'cancelled' WHERE id = ${open.getId}".update()
      ContestSeries.liveRoundRefusal(c.getId) must beNone
      sql"UPDATE round SET status = 'draft' WHERE id = ${open.getId}".update()
      // a stopped round (V105's paused, not open) doesn't keep it
      sql"UPDATE round SET distributing = 0, status = ${Round.Status.Paused} WHERE id = ${open.getId}".update()
      // unless a job holds it frozen while stopped (a juror being added to it, D3 revised 2026-11-25):
      // the job would find its contest retired between its steps
      sql"UPDATE round SET freeze_count = 1, active_before_freeze = 0 WHERE id = ${open.getId}".update()
      ContestSeries.retireContest(c.getId, actor.getId, None) === Left("contest.retire.busy.round")
      sql"UPDATE round SET freeze_count = 0, active_before_freeze = NULL WHERE id = ${open.getId}".update()
      ContestSeries.retireContest(c.getId, actor.getId, None) === Right(())
      reload(c).retired must beTrue
    }
  }

  "a retired contest" should {
    "give its members no access but keep their memberships for the account rules" in {
      implicit val actor: User = root
      val live = contest("Wiki Loves Monuments", 2026, "Nepal")
      val old = contest("Wiki Loves Monuments", 2020, "Nepal")
      val admin =
        TestData.createAccount(User("A", Unique.email("a", "example.org"), None, Set("admin"), contestId = old.id))
      TestData.addMembership(admin.getId, live.getId, "jury")
      ContestSeries.retireContest(old.getId, actor.getId, None) === Right(())
      val inOld = Secured.inCurrentContest(admin, Some(old.getId.toString))
      inOld.contestId must beSome(live.getId)
      Secured.inContest(inOld, old.getId).contestId must beSome(live.getId)
      inOld.userContests.find(_.contestId == old.getId).map(m => (m.active, m.opens)) must beSome((true, false))
      // only the retired contest: no contest at all
      UserContestJdbc.findByContest(live.getId).foreach(m =>
        sql"DELETE FROM user_contest WHERE user_id = ${m.userId} AND contest_id = ${m.contestId}".update())
      Secured.inCurrentContest(admin.copy(contestId = None), Some(old.getId.toString)).contestId must beNone
    }

    "give an admin of it no reach as an actor, and be no source to add people from, for root too" in {
      implicit val actor: User = root
      val live = contest("Wiki Loves Monuments", 2026, "Nepal")
      val old = contest("Wiki Loves Monuments", 2020, "Nepal")
      val other = contest("Wiki Loves Earth", 2026, "Nepal")
      val admin =
        TestData.createAccount(User("A", Unique.email("a2", "example.org"), None, Set("admin"), contestId = live.id))
      TestData.addMembership(admin.getId, old.getId, "admin")
      ContestSeries.retireContest(old.getId, actor.getId, None) === Right(())
      val session = Secured.inCurrentContest(admin.copy(contestId = None), Some(live.getId.toString))
      AccountSearch.administered(session) must beSome(Seq(live.getId))
      AddFromContest.sources(session, live.getId) must beEmpty
      AddFromContest.source(session, live.getId, old.getId) must beNone
      val asRoot = Secured.inCurrentContest(actor, None)
      // root's sources are every other contest: the example's own (other examples' rows stay, testing practices §2.1a)
      AddFromContest.sources(asRoot, live.getId).map(_.getId).filter(Set(live, old, other).map(_.getId)) ===
        Seq(other.getId)
      AddFromContest.source(asRoot, live.getId, old.getId) must beNone
    }
  }

  "the bulk assignment" should {
    "assign the choices as one batch, new series first, and undo it but for contests changed since" in {
      implicit val actor: User = root
      val existing = series(Unique.name("Wiki Loves Earth in Nepal"), Some("wle"), Some("Nepal"))
      val armeniaName = Unique.name("Wiki Loves Monuments in Armenia")
      val e25 = contest("Wiki Loves Earth", 2025, "Nepal")
      val m24 = contest("Wiki Loves Monuments", 2024, "Armenia")
      val m25 = contest("Wiki Loves Monuments", 2025, "Armenia")
      val batch = ContestSeries.confirm(
        Seq(
          ContestSeries.Choice(Some(existing), "ignored", Some("wle"), Some("Nepal"), None, Seq(e25.getId)),
          ContestSeries.Choice(None, armeniaName, Some("wlm"), Some("Armenia"), Some("wlm-am"),
            Seq(m24.getId, m25.getId))
        ),
        actor.getId)
      batch must beRight
      val id = batch.toOption.get
      // the batch's new series, by its name (its own: Unique), not every series (testing practices §2.1a)
      val armenia = SeriesJdbc.liveByName(armeniaName).get
      armenia.campaign must beSome("wlm-am")
      reload(m25).seriesId must beSome(armenia.id)
      reload(e25).seriesId must beSome(existing)
      ContestChangeJdbc.findByBatch(id).count(_.kind == ContestChangeJdbc.SeriesAssigned) === 3
      // the example's batch among the recent ones, which other specs in flight may add after it: a limit above every
      // batch the fork holds, the example's read by its id (testing practices §2.1a)
      ContestChangeJdbc.recentBatches(AllBatches).filter(_.id == id).map(b => (b.id, b.contests, b.undoneBy)) ===
        Seq((id, 3, None))

      // m24 moved since: the undo leaves it
      ContestSeries.setSeries(m24.getId, None, actor.getId, None)
      val undone = ContestSeries.undoBatch(id, actor.getId)
      undone.map { case (u, l) => (u.sorted, l) } === Right((Seq(e25.getId, m25.getId).sorted, Seq(m24.getId)))
      reload(e25).seriesId must beNone
      reload(m25).seriesId must beNone
      ContestChangeJdbc.recentBatches(AllBatches).find(_.id == id).flatMap(_.undoneBy) must beSome
      ContestSeries.undoBatch(id, actor.getId) === Left("series.batch.undone.already")
    }

    "list the recent batches the newest first, at most the limit" in {
      implicit val actor: User = root
      def confirmed(country: String): Long = ContestSeries.confirm(
        Seq(ContestSeries.Choice(None, Unique.name(s"Wiki Loves Monuments in $country"), Some("wlm"), Some(country),
          None, Seq(contest("Wiki Loves Monuments", 2025, country).getId))),
        actor.getId).toOption.get
      val (first, second) = (confirmed("Armenia"), confirmed("Nepal"))
      // the order among the example's own two batches, whatever other specs in flight add (testing practices §2.1a)
      (ContestChangeJdbc.recentBatches(AllBatches).map(_.id).filter(Set(first, second)) === Seq(second, first)) and
        (ContestChangeJdbc.recentBatches(1).size must be_<=(1))
    }

    "refuse the whole batch if one contest can't be assigned" in {
      implicit val actor: User = root
      val sid = series(Unique.name("Wiki Loves Monuments in Nepal"))
      val held = contest("Wiki Loves Monuments", 2025, "Nepal")
      ContestSeries.setSeries(held.getId, Some(sid), actor.getId, None)
      val a = contest("Wiki Loves Monuments", 2024, "Nepal")
      val b = contest("Wiki Loves Monuments", 2025, "Nepal")
      val newName = Unique.name("A new one")
      ContestSeries.confirm(
        Seq(
          ContestSeries.Choice(None, newName, Some("wlm"), Some("Armenia"), None,
            Seq(contest("Wiki Loves Monuments", 2025, "Armenia").getId)),
          ContestSeries.Choice(Some(sid), "", None, None, None,
            Seq(a.getId, b.getId))
        ),
        actor.getId) === Left(("series.year.taken", Some(b.getId)))
      reload(a).seriesId must beNone
      // the batch's new series rolled back with it: none of its name, live or retired
      sql"SELECT COUNT(*) FROM series WHERE name = $newName".map(_.int(1)).single() must beSome(0)
    }
  }

  "an identity edit" should {
    "be refused when it no longer fits the series, and logged otherwise" in {
      implicit val actor: User = root
      val sid = series(Unique.name("Wiki Loves Monuments in Nepal"))
      val c = contest("Wiki Loves Monuments", 2025, "Nepal")
      ContestSeries.setSeries(c.getId, Some(sid), actor.getId, None)
      val service = new ContestService(null, tx = PoolTxRunner)
      service.updateContest(reload(c).copy(country = "Armenia"), Some(actor.getId)) === Left("series.identity.mismatch")
      service.updateContest(reload(c).copy(year = 2024), Some(actor.getId)) === Right(())
      ContestChangeJdbc.findByContest(c.getId, 5).head.kind === ContestChangeJdbc.Identity
    }

    "record the creator and a created entry for a contest root adds" in {
      implicit val actor: User = root
      val added =
        new ContestService(null, tx = PoolTxRunner).createContest(
          ContestJury(None, "Wiki Loves Earth", 2026, "Nepal", None),
          Some(actor.getId), "form")
      ContestSeries.createdInfo(Seq(added.getId)).get(added.getId).map(i => (i._1, i._2.isDefined)) must beSome(
        (Some(actor.getId), true))
      ContestChangeJdbc.findByContest(added.getId, 5).map(_.kind) === Seq(ContestChangeJdbc.Created)
      // an import job unrelated to this check
      HealthFixtures.importJob(added, "Category:Images from Wiki Loves Earth 2026 in Nepal", ImportState()) must be_>(0L)
    }
  }
}
