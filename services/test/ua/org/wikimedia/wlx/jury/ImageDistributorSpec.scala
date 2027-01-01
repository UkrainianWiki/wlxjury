package ua.org.wikimedia.wlx.jury

import db.scalikejdbc._
import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import scalikejdbc._
import services.RoundService
import services.TestRoundServices
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.TestData.addToContestCategory
import testkit.Unique
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages
import ua.org.wikimedia.wlx.jury.cmd.InMemoryDistribution._

class ImageDistributorSpec extends ScopedDbSpec with IdiomaticMockito with ArgumentMatchersSugar {

  private lazy val di = new DistributeImages(ImageJdbc)
  private lazy val roundService = TestRoundServices.roundService()

  private def image(id: Long) =
    Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"12-345-$id"))

  private def createJurors(
      jurorsNum: Int,
      otherContestId: Long,
      preJurors: Boolean = true,
      orgCom: Boolean = true,
      start: Int = 1
  )(implicit contest: ContestJury) = {

    val jurors = (start until jurorsNum + start).map(contestUser(_))
    val dbJurors = jurors.map(TestData.createAccount)

    val preJurors = (start until jurorsNum + start).map(i => contestUser(i + 100, User.NO_ROLE)) // members, not jurors
    preJurors.foreach(TestData.createAccount)

    if (start == 1) {
      val orgCom = contestUser(200, "organizer")
      TestData.createAccount(orgCom)

      val otherContestJurors =
        (1 to jurorsNum).map(i => contestUser(i + 300, "jury")(contest.copy(id = Some(otherContestId))))
      otherContestJurors.foreach(TestData.createAccount)
    }

    dbJurors
  }

  /** The votes of the rounds of the example's contests (both, so that a vote in the wrong one shows): other
    * examples' rows stay (testing practices §2.1a).
    */
  private def votesOf(contestIds: Long*): Seq[Vote] =
    VoteJdbc.findAllBy(sqls"round_id IN (SELECT id FROM round WHERE contest_id IN ($contestIds))")

  /** The contest of the example and another one, with the ids the database assigns. */
  private def twoContests(): (ContestJury, Long) = {
    val Seq(contest, other) = newContests(2)
    (contest, other.getId)
  }

  /** `number` files of the example's own ([[Unique.pageIds]]) in `contest1`'s category, as many in `contest2`'s. */
  private def createImages(number: Int, contest1: Long, contest2: Long) = {
    val Seq(images1, images2) = Unique.pageIds(number * 2).map(id => image(id)).grouped(number).toSeq

    TestData.insertImages(images1 ++ images2)

    addToContestCategory(contest1, images1)
    addToContestCategory(contest2, images2)

    images1
  }

  "ImageDistributor" should {

    "first round 1 juror to image, one juror" in {
      locally {
        val distribution = 1

        val (c, contest2) = twoContests()

        implicit val contest: ContestJury = c

        val contest1 = contest.getId
        val images = createImages(9, contest1, contest2)

        val oneJuror = createJurors(1, contest2)
        oneJuror.size === 1
        val juryIds = oneJuror.map(_.getId)

        val round = Round(
          None,
          1,
          Some("Round 1"),
          contest1,
          Set("jury"),
          distribution,
          Round.ratesById(10),
          active = true
        )
        val dbRound = roundService.createNewRound(round, juryIds)

        val selection1 = votesOf(contest.getId, contest2)
        selection1.size === 9

        selection1.map(_.roundId).toSet === Set(dbRound.getId)
        selection1.map(_.rate).toSet === Set(0)
        selection1.map(_.pageId) === images.map(_.pageId)
        selection1.map(_.juryId).toSet === juryIds.toSet

        // the round's jurors, read explicitly (the Round mapper joins nothing): its round_user rows, and the
        // jurors as the pages see them (vote jurors and round_user rows)
        RoundUser.byRoundId(dbRound.getId).map(_.userId) === juryIds
        User.findRoundJurorsToView(dbRound.getId).map(_.id) === oneJuror.map(_.id)
      }
    }

    "create first round 1 juror to image" in {
      locally {
        val distribution = 1

        val (c, contest2) = twoContests()

        implicit val contest: ContestJury = c

        val contest1 = contest.getId
        val images = createImages(9, contest1, contest2)

        val round = Round(
          None,
          1,
          Some("Round 1"),
          contest1,
          Set("jury"),
          distribution,
          Round.ratesById(10),
          active = true
        )
        val dbRound = TestData.insertRound(round)

        val dbJurors = createJurors(3, contest2)
        dbJurors.size === 3
        val juryIds = dbJurors.map(_.getId)

        di.distributeImages(dbRound, dbJurors, Nil)

        val selection = votesOf(contest.getId, contest2)

        selection.size === 9

        selection.map(_.roundId).toSet === Set(dbRound.getId)
        selection.map(_.rate).toSet === Set(0)
        selection.map(_.pageId) === images.map(_.pageId)
        selection.map(_.juryId) === juryIds ++ juryIds ++ juryIds
      }
    }

    "first round 1 juror to image, add jurors" in {
      locally {
        val distribution = 1

        val (c, contest2) = twoContests()

        implicit val contest: ContestJury = c

        val contest1 = contest.getId
        val images = createImages(9, contest1, contest2)

        val round = Round(
          None,
          1,
          Some("Round 1"),
          contest1,
          Set("jury"),
          distribution,
          Round.ratesById(10),
          active = true
        )
        val dbRound = TestData.insertRound(round)

        val firstJuror = createJurors(1, contest2)
        di.distributeImages(dbRound, firstJuror, Nil)

        val selection1 = votesOf(contest.getId, contest2)
        selection1.size === 9

        val moreJurors = createJurors(2, contest2, start = 2)
        val allJurors = firstJuror ++ moreJurors
        val allJuryIds = allJurors.map(_.getId)

        di.distributeImages(dbRound, allJurors, Nil, removeUnrated = true)

        val selection2 = votesOf(contest.getId, contest2)
        selection2.size === 9

        selection2.map(_.roundId).toSet === Set(dbRound.getId)
        selection2.map(_.rate).toSet === Set(0)
        selection2.map(_.pageId) === images.map(_.pageId)
        selection2.map(_.juryId) === allJuryIds ++ allJuryIds ++ allJuryIds
      }
    }

    "first round 1 juror to image, rate and add jurors" in {
      locally {
        val distribution = 1

        val (c, contest2) = twoContests()

        implicit val contest: ContestJury = c

        val contest1 = contest.getId
        val images = createImages(9, contest1, contest2)

        val round = Round(
          None,
          1,
          Some("Round 1"),
          contest1,
          Set("jury"),
          distribution,
          Round.ratesById(10),
          active = true
        )
        val dbRound = TestData.insertRound(round)

        val firstJuror = createJurors(1, contest2)
        val juryIds1 = firstJuror.map(_.getId)

        di.distributeImages(dbRound, firstJuror, Nil)

        TestData.rateVote(images(0).pageId, juryIds1(0), dbRound.getId, 1)
        TestData.rateVote(images(1).pageId, juryIds1(0), dbRound.getId, -1)

        val moreJurors = createJurors(2, contest2, start = 2)

        val allJurors = firstJuror ++ moreJurors
        val allJuryIds = allJurors.map(_.getId)

        di.distributeImages(dbRound, allJurors, Nil)

        val selection2 = votesOf(contest.getId, contest2)

        selection2.size === 9

        selection2.map(_.roundId).toSet === Set(dbRound.getId)
        selection2.map(_.rate).toSet === Set(0)
        selection2.map(_.pageId) === images.map(_.pageId)
        selection2.map(_.juryId) === allJuryIds ++ allJuryIds ++ allJuryIds
      }
    }.pendingUntilFixed

    "create first round 2 jurors to image" in {
      locally {
        val distribution = 2
        val numImages = 9
        val numJurors = 3

        val (c, contest2) = twoContests()

        implicit val contest: ContestJury = c

        val contest1 = contest.getId
        val images = createImages(numImages, contest1, contest2)

        val round = Round(
          None,
          1,
          Some("Round 1"),
          contest1,
          Set("jury"),
          distribution,
          Round.ratesById(10),
          active = true
        )
        val dbRound = TestData.insertRound(round)

        val dbJurors = createJurors(numJurors, contest2)

        di.distributeImages(dbRound, dbJurors, Nil)

        val selection = votesOf(contest.getId, contest2)

        selection.size === numImages * distribution

        selection.map(_.roundId).toSet === Set(dbRound.getId)
        selection.map(_.rate).toSet === Set(0)

        val jurorsPerImage = selection.groupBy(_.pageId).values.map(_.size)
        jurorsPerImage.size === numImages
        jurorsPerImage.toSet === Set(2)

        val imagesPerJuror = selection.groupBy(_.juryId).values.map(_.size)
        imagesPerJuror.size === numJurors
        imagesPerJuror.toSet === Set(distribution * numImages / numJurors)
      }
    }

    "create second round 1 juror to image in the first" in {
      locally {
        val distribution = 1

        val (c, contest2) = twoContests()

        implicit val contest: ContestJury = c

        val contest1 = contest.getId
        val images = createImages(9, contest1, contest2)

        val round = Round(
          None,
          1,
          Some("Round 1"),
          contest1,
          Set("jury"),
          distribution,
          Round.binaryRound,
          active = true
        )
        val dbRound = TestData.insertRound(round)

        val dbJurors = createJurors(3, contest2)
        val juryIds = dbJurors.map(_.getId)

        di.distributeImages(dbRound, dbJurors, Nil)

        val selection = votesOf(contest.getId, contest2)
        val byJuror = selection.groupBy(_.juryId)

        val selectedPageIds = (for ((juryId, numSelected) <- juryIds.zipWithIndex;
          i <- 0 until numSelected) yield {
          val pageId = byJuror(juryId)(i).pageId
          TestData.rateVote(pageId, juryId, dbRound.getId, 1)
          pageId
        }).toSet

        val round2 = Round(
          None,
          2,
          Some("Round 2"),
          contest1,
          Set("jury"),
          0,
          Round.ratesById(10),
          active = true,
          prevSelectedBy = Some(1)
        )
        val dbRound2 = TestData.insertRound(round2)

        di.distributeImages(dbRound2, dbJurors, Seq(dbRound))

        val secondRoundPageIds = votesOf(contest.getId, contest2)
          .filter(_.roundId == dbRound2.getId)
          .map(_.pageId)
          .toSet

        secondRoundPageIds === selectedPageIds
      }
    }

    "createNewRound copies every selected image from all previous rounds and freezes them" in {
      locally {
        val numImages = 12
        val (c, contest2) = twoContests()
        implicit val contest: ContestJury = c
        val contest1 = contest.getId
        val images = createImages(numImages, contest1, contest2)

        val dbJurors = createJurors(3, contest2)
        val juryIds = dbJurors.map(_.getId)

        val r1 = TestData.insertRound(
          Round(None, 1, Some("R1"), contest1, Set("jury"), 0, Round.binaryRound, active = true)
        )
        val r2 = TestData.insertRound(
          Round(None, 2, Some("R2"), contest1, Set("jury"), 0, Round.binaryRound, active = true)
        )
        di.distributeImages(r1, dbJurors, Nil)
        di.distributeImages(r2, dbJurors, Nil)

        // r1 selects images 0..3, r2 selects images 3..7 (image 3 advances from both)
        (0 to 3).foreach(i => TestData.rateVote(images(i).pageId, juryIds.head, r1.getId, 1))
        (3 to 7).foreach(i => TestData.rateVote(images(i).pageId, juryIds.head, r2.getId, 1))
        val expected = (0 to 7).map(images(_).pageId).toSet

        val created = roundService.createNewRound(
          Round(
            None, 3, Some("R3"), contest1, Set("jury"), 1, Round.ratesById(10),
            active = true, previous = Some(s"${r1.getId},${r2.getId}"),
            prevSelectedBy = Some(1)
          ),
          juryIds
        )

        val gotPageIds =
          votesOf(contest.getId, contest2).filter(_.roundId == created.getId).map(_.pageId).toSet
        gotPageIds === expected
        ImageJdbc.imageCountByRounds(Seq(created.getId)).values.sum.toLong === expected.size.toLong

        roundDao.findById(r1.getId).get.active === false
        roundDao.findById(r2.getId).get.active === false
        roundDao.findById(created.getId).get.active === true
      }
    }

    "distributeNewImages adds only images that appeared in previous rounds after creation" in {
      locally {
        val numImages = 12
        val (c, contest2) = twoContests()
        implicit val contest: ContestJury = c
        val contest1 = contest.getId
        val images = createImages(numImages, contest1, contest2)

        val dbJurors = createJurors(3, contest2)
        val juryIds = dbJurors.map(_.getId)

        val r1 = TestData.insertRound(
          Round(None, 1, Some("R1"), contest1, Set("jury"), 0, Round.binaryRound, active = true)
        )
        di.distributeImages(r1, dbJurors, Nil)
        (0 to 3).foreach(i => TestData.rateVote(images(i).pageId, juryIds.head, r1.getId, 1))

        val created = roundService.createNewRound(
          Round(
            None, 2, Some("R2"), contest1, Set("jury"), 1, Round.ratesById(10),
            active = true, previous = Some(s"${r1.getId}"),
            prevSelectedBy = Some(1)
          ),
          juryIds
        )
        ImageJdbc.imageCountByRounds(Seq(created.getId)).values.sum.toLong === 4L
        roundService.distributeNewImages(created.getId) === 0

        // a straggler is selected in the (now inactive) previous round
        TestData.rateVote(images(4).pageId, juryIds.head, r1.getId, 1)

        roundService.distributeNewImages(created.getId) === 1
        ImageJdbc.imageCountByRounds(Seq(created.getId)).values.sum.toLong === 5L
        roundService.distributeNewImages(created.getId) === 0
      }
    }

    "createNewRound rejects an empty jury instead of creating a broken round" in {
      locally {
        val (c, contest2) = twoContests()
        implicit val contest: ContestJury = c
        val contest1 = contest.getId
        createImages(3, contest1, contest2)
        roundService.createNewRound(
          Round(None, 1, Some("R1"), contest1, Set("jury"), 0, Round.binaryRound, active = true),
          Nil
        ) must throwAn[IllegalArgumentException]
      }
    }

    "create second round 2 jurors to image in the first" in {
      locally {

        val distribution = 2
        val numImages = 2
        val numJurors = 2
        val (c, contest2) = twoContests()
        implicit val contest: ContestJury = c
        val contest1 = contest.getId
        val images = createImages(numImages, contest1, contest2)

        val round = Round(
          None,
          1,
          Some("Round 1"),
          contest1,
          Set("jury"),
          distribution,
          Round.ratesById(10),
          active = true
        )
        val dbRound = TestData.insertRound(round)

        val dbJurors = createJurors(numJurors, contest2)
        val juryIds = dbJurors.map(_.getId)

        di.distributeImages(dbRound, dbJurors, Nil)

        TestData.rateVote(images(0).pageId, juryIds(0), dbRound.getId, 1)
        TestData.rateVote(images(0).pageId, juryIds(1), dbRound.getId, -1)

        TestData.rateVote(images(1).pageId, juryIds(0), dbRound.getId, 0)
        TestData.rateVote(images(1).pageId, juryIds(1), dbRound.getId, -1)

        val round2 = Round(
          None,
          2,
          Some("Round 2"),
          contest1,
          Set("jury"),
          0,
          Round.ratesById(10),
          active = true,
          prevSelectedBy = Some(1)
        )
        val dbRound2 = TestData.insertRound(round2)

        di.distributeImages(dbRound2, dbJurors, Seq(dbRound))

        val selection2 = votesOf(contest.getId, contest2).filter(_.roundId == dbRound2.getId)

        selection2.map(_.pageId).toSet === Set(images(0).pageId)
      }
    }

    "create a round from two previous rounds using the union of their selected images" in {
      locally {
        val numImages = 4
        val numJurors = 2
        val (c, contest2) = twoContests()
        implicit val contest: ContestJury = c
        val contest1 = contest.getId
        val images = createImages(numImages, contest1, contest2)

        def binaryRound(number: Long) =
          TestData.insertRound(
            Round(
              None,
              number,
              Some(s"Round $number"),
              contest1,
              Set("jury"),
              0,
              Round.binaryRound,
              active = true
            )
          )

        val dbRoundA = binaryRound(1)
        val dbRoundB = binaryRound(2)

        val dbJurors = createJurors(numJurors, contest2)
        val juryIds = dbJurors.map(_.getId)

        di.distributeImages(dbRoundA, dbJurors, Nil)
        di.distributeImages(dbRoundB, dbJurors, Nil)

        // image 0 is selected only in round A, image 2 only in round B
        TestData.rateVote(images(0).pageId, juryIds(0), dbRoundA.getId, 1)
        TestData.rateVote(images(2).pageId, juryIds(0), dbRoundB.getId, 1)

        val dbRound3 = TestData.insertRound(
          Round(
            None,
            3,
            Some("Round 3"),
            contest1,
            Set("jury"),
            0,
            Round.ratesById(10),
            active = true,
            previous = Some(s"${dbRoundA.getId},${dbRoundB.getId}"),
            prevSelectedBy = Some(1)
          )
        )

        di.distributeImages(dbRound3, dbJurors, Seq(dbRoundA, dbRoundB))

        val round3PageIds =
          votesOf(contest.getId, contest2).filter(_.roundId == dbRound3.getId).map(_.pageId).toSet

        round3PageIds === Set(images(0).pageId, images(2).pageId)
      }
    }

    "count selections in each previous round on its own and not duplicate the image" in {
      locally {
        val numImages = 4
        val numJurors = 2
        val (c, contest2) = twoContests()
        implicit val contest: ContestJury = c
        val contest1 = contest.getId
        val images = createImages(numImages, contest1, contest2)

        def binaryRound(number: Long) =
          TestData.insertRound(
            Round(
              None,
              number,
              Some(s"Round $number"),
              contest1,
              Set("jury"),
              0,
              Round.binaryRound,
              active = true
            )
          )

        val dbRoundA = binaryRound(1)
        val dbRoundB = binaryRound(2)

        val dbJurors = createJurors(numJurors, contest2)
        val juryIds = dbJurors.map(_.getId)

        di.distributeImages(dbRoundA, dbJurors, Nil)
        di.distributeImages(dbRoundB, dbJurors, Nil)

        // image 0: selected by both jurors in round A and by one in round B
        TestData.rateVote(images(0).pageId, juryIds(0), dbRoundA.getId, 1)
        TestData.rateVote(images(0).pageId, juryIds(1), dbRoundA.getId, 1)
        TestData.rateVote(images(0).pageId, juryIds(1), dbRoundB.getId, 1)
        // image 1: selected by one juror in round A and by another in round B
        TestData.rateVote(images(1).pageId, juryIds(0), dbRoundA.getId, 1)
        TestData.rateVote(images(1).pageId, juryIds(1), dbRoundB.getId, 1)

        val dbRound3 = TestData.insertRound(
          Round(
            None,
            3,
            Some("Round 3"),
            contest1,
            Set("jury"),
            0,
            Round.ratesById(10),
            active = true,
            previous = Some(s"${dbRoundA.getId},${dbRoundB.getId}"),
            prevSelectedBy = Some(2)
          )
        )

        di.distributeImages(dbRound3, dbJurors, Seq(dbRoundA, dbRoundB))

        val round3 = votesOf(contest.getId, contest2).filter(_.roundId == dbRound3.getId)

        // image 0 reaches the threshold of 2 in round A; image 1 in neither round (each round on
        // its own, triage R196-1)
        (round3.map(_.pageId).toSet === Set(images(0).pageId)) and
          // distributed once per juror, not once per previous round the image came from
          (round3.count(_.pageId == images(0).pageId) === numJurors)
      }
    }

    "reject previous rounds of mixed rate type" in {
      locally {
        val (c, contest2) = twoContests()
        implicit val contest: ContestJury = c
        val contest1 = contest.getId
        createImages(4, contest1, contest2)

        val binary = TestData.insertRound(
          Round(None, 1, Some("bin"), contest1, Set("jury"), 0, Round.binaryRound, active = true)
        )
        val rated = TestData.insertRound(
          Round(None, 2, Some("rated"), contest1, Set("jury"), 0, Round.ratesById(10), active = true)
        )
        val next = TestData.insertRound(
          Round(
            None,
            3,
            Some("next"),
            contest1,
            Set("jury"),
            0,
            Round.ratesById(10),
            active = true,
            previous = Some(s"${binary.getId},${rated.getId}")
          )
        )

        di.imagesByRound(next, Seq(binary, rated)) must throwA[IllegalArgumentException]
      }
    }
  }
}
