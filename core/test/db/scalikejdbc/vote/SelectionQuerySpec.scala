package db.scalikejdbc
package vote

import db.scalikejdbc.rewrite.ImageDbNew.SelectionQuery
import db.scalikejdbc.vote.SelectionQuerySpec.{pageId, regionId, roundId, userId}
import org.specs2.mutable.Specification
import scalikejdbc._
import testkit.ExamplesAtOnce

class SelectionQuerySpec extends Specification with ExamplesAtOnce {

  override protected def parallelReason: String = "builds statements without running them; no shared state"

  /** The statements are built, never run: none of these reads (a read would fail). */
  private implicit val s: DBSession = NoSession

  "where" should {
    "no conditions" in {
      SelectionQuery().where() === sqls""
    }

    "userId" in {
      val w = SelectionQuery(userId = Some(userId)).where()
      (w.value === " where s.jury_id = ?") and (w.parameters.toSeq === Seq(userId))
    }

    "roundId" in {
      val w = SelectionQuery(roundId = Some(roundId)).where()
      (w.value === " where s.round_id = ?") and (w.parameters.toSeq === Seq(roundId))
    }

    "rate" in {
      val rate = 1
      val w = SelectionQuery(rate = Some(rate)).where()
      (w.value === " where s.rate = ?") and (w.parameters.toSeq === Seq(rate))
    }

    "rated" in {
      val w = SelectionQuery(rated = Some(true)).where()
      (w.value === " where s.rate > 0") and (w.parameters.toSeq === Seq.empty)
    }

    "not rated" in {
      val w = SelectionQuery(rated = Some(false)).where()
      (w.value === " where s.rate = 0") and (w.parameters.toSeq === Seq.empty)
    }

    "region — single short code uses LIKE with bind parameter (injection blocked)" in {
      // The index range and the exact region check must both bind the input.
      val injection = "u'"
      val w = SelectionQuery(regions = Set(injection)).where()
      w.value must contain("monument_id like ?")
      w.value must not contain injection
      w.parameters.toSeq must_=== Seq(injection + "%", injection)
    }

    "region — multi-code uses IN with bind parameters (injection blocked)" in {
      val injection = "uk' UNION SELECT 1,2,3--"
      val w = SelectionQuery(regions = Set(injection, "de")).where()
      w.value must contain("in (?, ?)")
      w.value must not contain "UNION SELECT"
      w.parameters.size must_=== 2
      w.parameters must contain(injection)
      w.parameters must contain("de")
    }

    "withPageId alone" in {
      SelectionQuery(withPageId = Some(pageId)).where() === sqls""
    }

    "userId and roundId" in {
      val w = SelectionQuery(userId = Some(userId), roundId = Some(roundId)).where()
      (w.value === " where s.jury_id = ? and s.round_id = ?") and (w.parameters.toSeq === Seq(userId, roundId))
    }

    "userId and roundId and rated" in {
      val w = SelectionQuery(
        userId = Some(userId), roundId = Some(roundId), rated = Some(true)
      ).where()
      (w.value === " where s.jury_id = ? and s.round_id = ? and s.rate > 0") and
        (w.parameters.toSeq === Seq(userId, roundId))
    }

    "userId and roundId and not rated" in {
      val w = SelectionQuery(
        userId = Some(userId), roundId = Some(roundId), rated = Some(false)
      ).where()
      (w.value === " where s.jury_id = ? and s.round_id = ? and s.rate = 0") and
        (w.parameters.toSeq === Seq(userId, roundId))
    }

    "userId and roundId and rated and withPageId" in {
      val w = SelectionQuery(
        userId = Some(userId), roundId = Some(roundId),
        rated = Some(true), withPageId = Some(pageId)
      ).where()
      (w.value === " where s.jury_id = ? and s.round_id = ? and (s.rate > 0 or s.page_id = ?)") and
        (w.parameters.toSeq === Seq(userId, roundId, pageId))
    }

    "userId and roundId and not rated and withPageId" in {
      val w = SelectionQuery(
        userId = Some(userId), roundId = Some(roundId),
        rated = Some(false), withPageId = Some(pageId)
      ).where()
      (w.value === " where s.jury_id = ? and s.round_id = ? and (s.rate = 0 or s.page_id = ?)") and
        (w.parameters.toSeq === Seq(userId, roundId, pageId))
    }

    "userId and roundId and rate and withPageId" in {
      val w = SelectionQuery(
        userId = Some(userId), roundId = Some(roundId),
        rate = Some(0), withPageId = Some(pageId)
      ).where()
      (w.value === " where s.jury_id = ? and s.round_id = ? and (s.rate = ? or s.page_id = ?)") and
        (w.parameters.toSeq === Seq(userId, roundId, 0, pageId))
    }

    "userId and roundId and withPageId, no vote filter" in {
      val w = SelectionQuery(userId = Some(userId), roundId = Some(roundId), withPageId = Some(pageId)).where()
      w.value === " where s.jury_id = ? and s.round_id = ?"
    }

    "userId and roundId and rated and region" in {
      val w = SelectionQuery(
        userId = Some(userId), roundId = Some(roundId),
        rated = Some(true), regions = Set(regionId)
      ).where()
      w.value must contain("s.jury_id = ?")
      w.value must contain("s.round_id = ?")
      w.value must contain("s.rate > 0")
      w.value must contain("monument_id like ?")
      w.parameters must contain(regionId + "%")
    }

    "userId and roundId and not rated and region" in {
      val w = SelectionQuery(
        userId = Some(userId), roundId = Some(roundId),
        rated = Some(false), regions = Set(regionId)
      ).where()
      w.value must contain("s.rate = 0")
      w.value must contain("monument_id like ?")
      w.parameters must contain(regionId + "%")
    }
  }

  "join" should {

    "use vote as the outer (driving) table" in {
      val j = SelectionQuery(userId = Some(userId), roundId = Some(roundId)).join(monuments = false)
      j.indexOf("vote s") must beLessThan(j.indexOf("images i"))
    }

    "emit STRAIGHT_JOIN" in {
      val j = SelectionQuery(userId = Some(userId), roundId = Some(roundId)).join(monuments = false)
      j must contain("STRAIGHT_JOIN")
    }

    "not include monument join when monuments = false" in {
      val j = SelectionQuery(userId = Some(userId), roundId = Some(roundId)).join(monuments = false)
      j must not(contain("monument"))
    }

    "append monument join when monuments = true" in {
      val j = SelectionQuery(userId = Some(userId), roundId = Some(roundId)).join(monuments = true)
      j must contain("join monument m on i.monument_id = m.id")
    }
  }

  "orderBy" should {

    "include monument_id asc when specified" in {
      SelectionQuery(userId = Some(userId), roundId = Some(roundId))
        .orderBy(Seq("s.monument_id" -> 1)) must contain("s.monument_id asc")
    }

    "include rate desc when specified" in {
      SelectionQuery(userId = Some(userId), roundId = Some(roundId))
        .orderBy(Seq("rate" -> -1)) must contain("rate desc")
    }

    "produce empty string when the order is empty" in {
      SelectionQuery(userId = Some(userId), roundId = Some(roundId))
        .orderBy(Seq.empty) === ""
    }
  }

}

object SelectionQuerySpec {
  private val userId = 1L
  private val roundId = 2L
  private val regionId = "80"
  private val pageId = 3L
}
