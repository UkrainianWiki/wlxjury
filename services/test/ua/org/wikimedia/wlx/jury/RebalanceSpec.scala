package ua.org.wikimedia.wlx.jury

import db.scalikejdbc.{ImageJdbc, Round, User}
import org.specs2.mutable.Specification
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages.{NoRebalance, Rebalance}

class RebalanceSpec extends Specification {
  sequential

  private val round = new Round(Some(1), number = 1, contestId = 1)
  private val selection = Vote(1, 1, 1)
  private val juror = User("", "", Some(1))
  private val image = Image(1, "")
  private lazy val di = new DistributeImages(ImageJdbc)

  "Rebalance" should {

    "do nothing" in {
      di.rebalanceImages(round, Nil, Nil, Nil) === NoRebalance
      di.rebalanceImages(round, Seq(juror), Seq(image), Seq(selection)) === NoRebalance
    }

    "init one juror" in {
      di.rebalanceImages(round, Seq(juror), Seq(image), Nil) === Rebalance(Seq(selection), Nil)
    }
  }

}
