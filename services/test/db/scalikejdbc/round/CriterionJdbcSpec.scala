package db.scalikejdbc
package round

import scalikejdbc._
import testkit.ScopedRollbackDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.Vote
import ua.org.wikimedia.wlx.jury.{Criterion, Image}

/** The criteria catalogue ([[CriterionJdbc]]) and a round's criteria ([[RoundCriterion]]),
  * each example in a transaction rolled back after it.
  */
class CriterionJdbcSpec extends ScopedRollbackDbSpec {

  private val rated = Round(None, 1, contestId = 1, rates = Round.ratesById(10))

  /** The round inserted in a contest of its own ([[TestDb.newContest]]). */
  private def insertRated(round: Round)(implicit session: DBSession): Round =
    TestData.insertRound(round.copy(contestId = newContest().getId))

  private def rates(voteId: Long)(implicit session: DBSession): Map[Long, Int] =
    sql"SELECT criterion_id, rate FROM criteria_rate WHERE vote_id = $voteId"
      .map(rs => rs.long(1) -> rs.int(2)).list().toMap

  private def voteOf(roundId: Long)(implicit session: DBSession): Long =
    sql"SELECT id FROM vote WHERE round_id = $roundId".map(_.long(1)).single().get

  "the catalogue" should {

    "have the criteria V83 ships, under their ids, with their keys" in AutoRollbackDb { implicit session =>
      // the first rows: the criteria other specs commit (`RoundCriteriaSpec`, `RoundRulesPageSpec`,
      // `CriteriaResultsPageSpec`, `LargeImageSpec`, not serial) stay until the fork's next cleanup, above the
      // shipped ids
      CriterionJdbc.all().map(c => c.id -> c.messageKey).take(Criterion.Shipped.size) === Criterion.Shipped
      CriterionJdbc.findById(6).map(_.fallbackName) must beSome("Технічна якість")
      CriterionJdbc.existing(Seq(6L, 7L, 12345L)) === Set(6L, 7L)
      CriterionJdbc.existing(Nil) must beEmpty
    }

    "add a criterion under a key of its own, refusing a name it has, in any case" in AutoRollbackDb {
      implicit session =>
        val name = Unique.name("Composition") // fallback_name is unique
        val Seq(creator) = newJurorIds(1)
        val added = CriterionJdbc.addIn(name, Some(creator))
        added must beRight.like { case c =>
          (c.messageKey === Criterion.customKey(c.id)) and (c.id must be_>(9L)) and
            (CriterionJdbc.findById(c.id) must beSome(c))
        }
        sql"SELECT created_by FROM criterion WHERE fallback_name = $name".map(_.longOpt(1)).single() ===
          Some(Some(creator))
        CriterionJdbc.addIn(name.toLowerCase, None) must beLeft(
          CriterionJdbc.AddRefusal.Exists: CriterionJdbc.AddRefusal)
        CriterionJdbc.addIn("Технічна ЯКІСТЬ", None) must beLeft(
          CriterionJdbc.AddRefusal.Exists: CriterionJdbc.AddRefusal)
        // the refused adds added no row of either name
        CriterionJdbc.all().map(_.fallbackName.toLowerCase).filter(Set(name.toLowerCase, "технічна якість")).size === 2
    }

    "refuse a criterion once it has its limit" in AutoRollbackDb { implicit session =>
      // the catalogue filled up to the limit: a spec in flight beside it may commit a criterion of its own
      // (`RoundCriteriaSpec`, `RoundRulesPageSpec`, `CriteriaResultsPageSpec`, `LargeImageSpec`) at any time, so the
      // table can only be past the limit, never short of it; what is asserted is the example's own rows. The other
      // way, this example's rows are not committed: at READ COMMITTED `addIn`'s count beside it doesn't see them.
      val more = Criterion.MaxEntries - CriterionJdbc.all().size
      // the keys and names are unique: the example's own
      val tag = Unique.tag()
      sql"INSERT INTO criterion (message_key, fallback_name) VALUES (?, ?)"
        .batch((1 to more).map(i => Seq(s"criterion.test$tag.$i", s"Test$tag $i")): _*).apply()
      CriterionJdbc.all().size must be_>=(Criterion.MaxEntries)
      val refused = Unique.name("One more")
      CriterionJdbc.addIn(refused, None) must beLeft(CriterionJdbc.AddRefusal.Full: CriterionJdbc.AddRefusal)
      // the refused add wrote no row
      sql"SELECT COUNT(*) FROM criterion WHERE fallback_name = $refused".map(_.int(1)).single() === Some(0)
    }
  }

  "a round's criteria" should {

    "be written with the round, in their order, with has_criteria; none for a round without" in AutoRollbackDb {
      implicit session =>
        val round = insertRated(rated.copy(criterionIds = Seq(9L, 6L, 7L)))
        val plain = insertRated(rated)
        RoundCriterion.idsOf(round.getId) === Seq(9L, 6L, 7L)
        RoundCriterion.ofRound(round.getId).map(_.messageKey) ===
          Seq("criterion.extra.points", "criterion.technical.quality", "criterion.wikipedia.usefulness")
        RoundCriterion.countOf(round.getId) === 3
        roundDao.findById(round.getId).map(_.hasCriteria) must beSome(true)
        RoundCriterion.idsOf(plain.getId) must beEmpty
        roundDao.findById(plain.getId).map(_.hasCriteria) must beSome(false)
        // gone with their round
        sql"DELETE FROM round WHERE id = ${round.getId}".update()
        sql"SELECT COUNT(*) FROM round_criterion WHERE round_id = ${round.getId}".map(_.int(1)).single() === Some(0)
    }

    "change freely before the round's first vote, to none too, changing nothing when the same" in AutoRollbackDb {
      implicit session =>
        val file = Unique.pageIds(1).head
        TestData.insertImages(Seq(Image(file, "File:1.jpg")))
        val round = insertRated(rated.copy(criterionIds = Seq(6L, 7L)))
        // an unrated vote, as a distribution writes: no vote yet
        val Seq(juror) = newJurorIds(1)
        TestData.insertVotes(Seq(Vote(file, juror, round.getId, 0)))

        RoundCriterion.updateIn(round.getId, Seq(6L, 7L)) must beRight(false)
        RoundCriterion.updateIn(round.getId, Seq(8L, 6L, 7L)) must beRight(true)
        RoundCriterion.idsOf(round.getId) === Seq(8L, 6L, 7L)
        RoundCriterion.updateIn(round.getId, Nil) must beRight(true)
        RoundCriterion.idsOf(round.getId) must beEmpty
        roundDao.findById(round.getId).map(_.hasCriteria) must beSome(false)
        RoundCriterion.updateIn(round.getId, Seq(1L, 2L)) must beRight(true)
        roundDao.findById(round.getId).map(_.hasCriteria) must beSome(true)
        // no such round: an id below the database's first, 1,000,000
        RoundCriterion.updateIn(12345L, Seq(1L, 2L)) must beLeft(RoundCriterion.Refusal.NotFound: RoundCriterion.Refusal)
    }

    "refuse any change once the round has a vote, a replacement in its place too, its rates kept" in AutoRollbackDb {
      implicit session =>
        val Seq(p1, p2) = Unique.pageIds(2)
        TestData.insertImages(Seq(Image(p1, "File:1.jpg"), Image(p2, "File:2.jpg")))
        val round = insertRated(rated.copy(criterionIds = Seq(6L, 7L, 8L)))
        val other = insertRated(rated.copy(criterionIds = Seq(6L, 7L, 8L)))
        val Seq(juror) = newJurorIds(1)
        TestData.insertVotes(Seq(Vote(p1, juror, round.getId, 0), Vote(p1, juror, other.getId, 0),
          Vote(p2, juror, round.getId, 0)))
        val others = voteOf(other.getId)
        // the round's vote of file 2 moved aside, keeping the id the database gave it, with a criterion rate: the file
        // deleted on Commons first, as `DeletedFiles.markDeleted` does, so that the round's pairs stay consistent
        val aside =
          sql"SELECT id FROM vote WHERE round_id = ${round.getId} AND page_id = $p2".map(_.long(1)).single().get
        ImageJdbc.setDeleted(Seq(p2))
        ImageJdbc.archiveVotes(Seq(p2), Set(round.getId)) === Seq(round.getId)
        RoundImageInvariants.violations(round.getId) must beEmpty
        sql"INSERT INTO criteria_rate (vote_id, criterion_id, rate) VALUES ($aside, 7, 3)".update()
        RoundCriterion.hasVote(round.getId, criteriaRates = false) must beFalse
        RoundCriterion.hasVote(round.getId, criteriaRates = true) must beTrue
        RoundCriterion.hasVote(other.getId, criteriaRates = true) must beFalse

        val refused = RoundCriterion.Refusal.Started: RoundCriterion.Refusal
        RoundCriterion.updateIn(round.getId, Seq(6L, 7L, 8L, 9L)) must beLeft(refused) // added
        RoundCriterion.updateIn(round.getId, Seq(6L, 7L)) must beLeft(refused) // removed
        RoundCriterion.updateIn(round.getId, Seq(7L, 6L, 8L)) must beLeft(refused) // moved
        RoundCriterion.updateIn(round.getId, Seq(6L, 1L, 2L)) must beLeft(refused) // replaced in their places
        RoundCriterion.updateIn(round.getId, Nil) must beLeft(refused)
        RoundCriterion.updateIn(round.getId, Seq(6L, 7L, 8L)) must beRight(false) // the same: no change
        RoundCriterion.idsOf(round.getId) === Seq(6L, 7L, 8L)
        rates(aside) === Map(7L -> 3)

        // another round, without a vote: changed
        RoundCriterion.updateIn(other.getId, Seq(6L, 1L, 2L)) must beRight(true)
        RoundCriterion.idsOf(other.getId) === Seq(6L, 1L, 2L)
        rates(others) must beEmpty
    }

    "refuse any change while the round is running (active, or frozen while active), without a vote" in AutoRollbackDb {
      implicit session =>
        val round = insertRated(rated.copy(criterionIds = Seq(6L, 7L), active = true))
        RoundCriterion.started(round.getId, criteriaRates = true) must beTrue
        RoundCriterion.updateIn(round.getId, Seq(6L, 8L)) must beLeft(
          RoundCriterion.Refusal.Started: RoundCriterion.Refusal)
        sql"UPDATE round SET active = 0, freeze_count = 1, active_before_freeze = 1 WHERE id = ${round.getId}".update()
        RoundCriterion.started(round.getId, criteriaRates = true) must beTrue
        RoundCriterion.updateIn(round.getId, Seq(6L, 8L)) must beLeft(
          RoundCriterion.Refusal.Started: RoundCriterion.Refusal)
        RoundCriterion.idsOf(round.getId) === Seq(6L, 7L)
        // stopped: changed
        sql"UPDATE round SET freeze_count = 0, active_before_freeze = 0 WHERE id = ${round.getId}".update()
        RoundCriterion.started(round.getId, criteriaRates = true) must beFalse
        RoundCriterion.updateIn(round.getId, Seq(6L, 8L)) must beRight(true)
        RoundCriterion.idsOf(round.getId) === Seq(6L, 8L)
    }
  }
}
