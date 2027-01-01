package controllers
package round.edit

import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.{Round, RoundLimits}
import modules.BlockingExecutionContext
import org.mockito.MockitoSugar.mock
import play.api.test.Helpers
import services.CriteriaSwitch
import services.RoundService
import services.distribution.RoundConflictsService
import testkit.AppSpec
import ua.org.wikimedia.wlx.jury.AverageRule
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages

import java.time.ZonedDateTime

class RoundControllerSpec extends AppSpec {

  "RoundForm" should {
    "copy round to form" in {
      val round = new Round(
        id = Some(1),
        number = 2,
        name = Some("name"),
        contestId = 4,
        roles = Set("jury"),
        distribution = 2,
        rates = Round.ratesById(10),
        limits = RoundLimits(),
        createdAt = ZonedDateTime.now,
        deletedAt = None,
        active = true,
        averageRule = AverageRule.Sum,
        minMpx = Some(4),
        previous = Some("20"),
        prevSelectedBy = None,
        prevMinAvgRate = None,
        category = Some("Category:include"),
        excludeCategory = Some("Category:exclude"),
        regions = None,
        minImageSize = Some(1),
        hasCriteria = true,
        halfStar = false,
        monuments = None,
        topImages = None,
        specialNomination = Some("special nomination")
      )

      val controller = new RoundController(
        Helpers.stubControllerComponents(),
        mock[ContestController],
        mock[RoundService],
        mock[BlockingExecutionContext],
        mock[FormFileParser],
        CriteriaSwitch.of(enabled = true),
        mock[RoundConflictsService], tx = PoolTxRunner
      )

      val editRound = EditRound(round, Nil, None, newImages = true)
      val filledForm = EditRound.editRoundForm.fill(editRound)
      val formRound = filledForm.value.get.round
      round === formRound
    }
  }

}
