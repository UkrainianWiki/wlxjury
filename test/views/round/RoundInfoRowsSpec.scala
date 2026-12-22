package views
package round

import db.scalikejdbc.RoundChanges
import org.specs2.mutable.Specification

/** The Round info page's guard (round info plan §5, "Guard"): every setting the round's change log compares
  * ([[RoundChanges.Fields]]) is a row of one of the page's groups, or left out with a reason, so a setting added to the
  * round form is not forgotten on the page; the rows' help links are topics of the guide's table. No database.
  */
class RoundInfoRowsSpec extends Specification {
  sequential

  private val rows: Seq[String] = RoundInfoRows.Groups.flatMap(_._2)

  "the Round info page's rows" should {

    "show each setting once, or leave it out with a reason" in {
      val known = RoundChanges.Fields.toSet
      (rows.diff(rows.distinct) must beEmpty) and
        (rows.toSet.intersect(RoundInfoRows.LeftOut.keySet) must beEmpty) and
        ((known -- rows -- RoundInfoRows.LeftOut.keySet) aka "settings neither shown nor left out" must beEmpty) and
        (((rows.toSet ++ RoundInfoRows.LeftOut.keySet) -- known) aka "rows of no setting" must beEmpty) and
        (RoundInfoRows.LeftOut.values.forall(_.trim.nonEmpty) must beTrue)
    }

    "be grouped as the round form, in its order" in {
      RoundInfoRows.Groups.map(_._1) === Seq("round", "about", "files", "conflicts", "rating", "jurors")
    }

    "link only the guide's topics, the rows' own" in {
      val topics = RoundInfoRows.Topics.values.toSet + RoundInfoRows.SourceTopic
      ((topics -- HelpLinks.topics.keySet) must beEmpty) and
        ((RoundInfoRows.Topics.keySet -- rows) must beEmpty) and
        // the name has none (D3's exception)
        (RoundInfoRows.Topics.contains("name") must beFalse)
    }
  }
}
