package services
package distribution
package source

import db.scalikejdbc._
import services.TestRoundServices
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.TestData.addContestFiles
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

/** The category rule's wiring: that the rule of a round's stored settings reaches each place that
  * filters by it (the reference [[DistributeImages.imagesByRound]], round creation's fill, "Count new
  * files" and a top-up), each operand's files read from its own category. The rule itself, its truth
  * tables, empty and identical operands and the clauses inferred from older rows, is
  * [[ua.org.wikimedia.wlx.jury.CategoryRuleSpec]]'s, as values. Here: a union and a minus through every place
  * (the union keeps its clause, which a reload without it would read as "minus", and its second
  * category's files outside the contest stay out; the minus tells the operands apart); an older,
  * never canonicalized row whose operand is not its column (an exclusion stored as the second
  * category, without a clause), so that a place reading the round's columns instead of the rule's
  * operands fails; and the scenarios after them.
  */
class CategoryClauseSpec extends ScopedDbSpec {

  private val categoryA = Some("Category:A")
  private val categoryB = Some("Category:B")
  private val a = Set[Long](2, 4, 6, 8)
  private val b = Set[Long](3, 4, 7, 8)
  private val cases = Seq[(String, Option[String], Option[String], Option[String], Set[Long])](
    ("union", categoryA, categoryB, Some("or"), Set[Long](2, 3, 4, 6, 7, 8)),
    ("minus", categoryA, categoryB, Some("minus"), Set[Long](2, 6))
  )

  private def add(contest: ContestJury, ids: Range.Inclusive)(implicit p: ExamplePages): Unit = {
    val images = ids.map(id =>
      Image(p(id.toLong), s"File:Category${p(id.toLong)}.jpg", None, None, 2000, 1000,
        Some(if (id % 2 == 0) "12-345-1" else "14-345-1")))
    addContestFiles(contest.getId, images)
  }

  private def distributor(implicit p: ExamplePages) = new DistributeImages(ImageJdbc) {
    override def categoryFileIds(category: Option[String]): Iterable[Long] = category match {
      case Some("Category:A") => p.set(a + 9L)
      case Some("Category:B") => p.set(b + 9L)
      case _                  => Nil
    }
  }

  "category clauses" should {
    cases.foreach { case (name, first, second, clause, expected) =>
      s"preserve $name through reload, creation, count and redistribution" in {
        implicit val contest: ContestJury = newContest()
        implicit val p: ExamplePages = new ExamplePages
        val jurors = createUsers("jury", 1, 2)
        add(contest, 1 to 4)
        if (name == "union") add(newContest(), 9 to 9)
        val di = distributor
        val service = TestRoundServices.roundService(new RoundDistributionHandler(
          di, TestRoundServices.config(3), TestRoundServices.emptyCommons))
        val settings = Round(None, 0, Some(name), contest.getId, category = first,
          excludeCategory = second, categoryClause = clause, active = true)
        val reference = TestData.insertRound(settings.copy(number = 1))
        roundDao.findById(reference.getId).flatMap(_.categoryClause) === clause
        di.imagesByRound(reference).map(_.pageId).toSet === p.set(expected.filter(_ <= 4))
        val created = service.createNewRound(settings, jurors.map(_.getId))
        VoteJdbc.byRound(created.getId).map(_.pageId).toSet === p.set(expected.filter(_ <= 4))
        VoteJdbc.byRound(created.getId).headOption.foreach { vote =>
          TestData.rateVote(vote.pageId, vote.juryId, created.getId, 1)
        }
        val original = VoteJdbc.byRound(created.getId).toSet
        add(contest, 5 to 8)
        service.newFilesCount(created.getId) === expected.count(_ > 4).toLong
        service.distributeNewImages(created.getId) === expected.count(_ > 4)
        val after = VoteJdbc.byRound(created.getId)
        after.map(_.pageId).toSet === p.set(expected)
        after.filter(v => p.index(v.pageId) <= 4).toSet === original
        service.newFilesCount(created.getId) === 0L
        service.distributeNewImages(created.getId) === 0
      }
    }

    "apply other filters after a category union" in {
      implicit val contest: ContestJury = newContest()
      implicit val p: ExamplePages = new ExamplePages
      val jurors = createUsers("jury", 1, 2)
      add(contest, 1 to 8)
      val service = TestRoundServices.roundService(new RoundDistributionHandler(
        distributor, TestRoundServices.config(3), TestRoundServices.emptyCommons))
      val created = service.createNewRound(
        Round(None, 0, Some("Union and region"), contest.getId,
          category = categoryA, excludeCategory = categoryB, categoryClause = Some("or"), regions = Some("14")),
        jurors.map(_.getId))
      VoteJdbc.byRound(created.getId).map(_.pageId).toSet === p.set(Set[Long](3, 7))
    }

    "honor legacy exclusion when topping up an already correctly populated round" in {
      implicit val contest: ContestJury = newContest()
      implicit val p: ExamplePages = new ExamplePages
      val jurors = createUsers("jury", 1, 2)
      add(contest, 1 to 4)
      val round = TestData.insertRound(Round(None, 1, Some("Legacy"), contest.getId,
        category = categoryA, categoryClause = Some("-1"), active = true))
      TestData.addRoundUsers(round, jurors.map(j => RoundUser(round.getId, j.getId, "jury", active = true)))
      for (pageId <- p(Seq(1L, 3L)); juror <- jurors) TestData.insertVote(pageId, 1, juror.getId, round.getId)
      add(contest, 5 to 8)
      val service = TestRoundServices.roundService(new RoundDistributionHandler(
        distributor, TestRoundServices.config(3), TestRoundServices.emptyCommons))
      service.newFilesCount(round.getId) === 2L
      service.distributeNewImages(round.getId) === 2
      VoteJdbc.byRound(round.getId).map(_.pageId).toSet === p.set(Set[Long](1, 3, 5, 7))
    }

    // an older row, never canonicalized: its one category in the second box, no clause. Each place reads the rule's
    // operand (its first, B), not the round's columns (no first category), which would leave nothing out
    "read an older exclusion stored as the second category, without a clause, in every place that filters" in {
      implicit val contest: ContestJury = newContest()
      implicit val p: ExamplePages = new ExamplePages
      val jurors = createUsers("jury", 1, 2)
      add(contest, 1 to 4)
      val round = TestData.insertRound(Round(None, 1, Some("Older"), contest.getId,
        excludeCategory = categoryB, active = true))
      TestData.addRoundUsers(round, jurors.map(j => RoundUser(round.getId, j.getId, "jury", active = true)))
      for (pageId <- p(Seq(1L, 2L)); juror <- jurors) TestData.insertVote(pageId, 1, juror.getId, round.getId)
      add(contest, 5 to 8)
      val di = distributor
      val service = TestRoundServices.roundService(new RoundDistributionHandler(
        di, TestRoundServices.config(3), TestRoundServices.emptyCommons))
      di.imagesByRound(roundDao.findById(round.getId).get).map(_.pageId).toSet === p.set(Set[Long](5, 6))
      service.newFilesCount(round.getId) === 2L
      service.distributeNewImages(round.getId) === 2
      VoteJdbc.byRound(round.getId).map(_.pageId).toSet === p.set(Set[Long](1, 2, 5, 6))
    }

    "apply a category union before top-N ranking" in {
      implicit val contest: ContestJury = newContest()
      implicit val p: ExamplePages = new ExamplePages
      val jurors = createUsers("jury", 1, 2)
      add(contest, 1 to 4)
      val service = TestRoundServices.roundService(new RoundDistributionHandler(
        distributor, TestRoundServices.config(3), TestRoundServices.emptyCommons))
      val previous = service.createNewRound(
        Round(None, 0, Some("Rated"), contest.getId,
          rates = Round.ratesById(5)),
        jurors.map(_.getId))
      VoteJdbc.byRound(previous.getId).foreach { row =>
        TestData.rateVote(row.pageId, row.juryId, previous.getId, 6 - p.index(row.pageId).toInt)
      }
      val created = service.createNewRound(
        Round(None, 0, Some("Union top"), contest.getId,
          previous = Some(previous.getId.toString), topImages = Some(2),
          category = categoryA, excludeCategory = categoryB, categoryClause = Some("or")),
        jurors.map(_.getId))
      VoteJdbc.byRound(created.getId).map(_.pageId).toSet === p.set(Set[Long](2, 3))
    }

    "reject invalid script settings before creating any round" in {
      implicit val contest: ContestJury = newContest()
      implicit val p: ExamplePages = new ExamplePages
      val jurors = createUsers("jury", 1, 2)
      val service = TestRoundServices.roundService(new RoundDistributionHandler(
        distributor, TestRoundServices.config(3), TestRoundServices.emptyCommons))
      val invalid = Round(None, 0, Some("Invalid"), contest.getId, category = categoryA)
      service.createNewRound(invalid.copy(categoryClause = Some("unexpected")), jurors.map(_.getId)) must
        throwA[IllegalArgumentException]
      service.createNewRound(invalid.copy(categoryClause = Some("and")), jurors.map(_.getId)) must
        throwA[IllegalArgumentException]
      roundDao.findByContest(contest.getId) must beEmpty
    }

    "store canonical named operations for new submissions and their job snapshots" in {
      implicit val contest: ContestJury = newContest()
      implicit val p: ExamplePages = new ExamplePages
      val jurors = createUsers("jury", 1, 2)
      add(contest, 1 to 4)
      val service = TestRoundServices.roundService(new RoundDistributionHandler(
        distributor, TestRoundServices.config(3), TestRoundServices.emptyCommons))
      val cases = Seq(
        (categoryA, None, Some("-1"), Some("exclude"), categoryA, None),
        (None, categoryB, None, Some("exclude"), categoryB, None),
        (categoryA, categoryB, None, Some("minus"), categoryA, categoryB))
      cases.map { case (first, second, input, operation, storedFirst, storedSecond) =>
        val created = service.createNewRound(
          Round(None, 0, Some("Canonical"), contest.getId,
            category = first, excludeCategory = second, categoryClause = input),
          jurors.map(_.getId))
        val saved = roundDao.findById(created.getId).get
        (saved.categoryClause === operation) and (saved.category === storedFirst) and
          (saved.excludeCategory === storedSecond) and
          ((service.distributionJob(saved.getId).get.params \ "settings" \ "categoryClause").asOpt[String] === operation)
      }.reduce(_ and _)
    }
  }
}
