package controllers
package account.members

import db.scalikejdbc.{PoolTxRunner, User}
import testkit.CleanTablesEachExample
import testkit.SerialGroup
import testkit.{AccountTestSupport, DbSpec, Unique}

/** The first root's auth version (S2's independent review): `User.createFirstRoot` creates the root only on a database
  * without accounts. The review's other fixes on the database: [[AccountReviewFixesDbSpec]].
  */
class FirstRootAuthVersionSpec extends DbSpec with AccountTestSupport with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "empties the tables before each example (CleanTablesEachExample)"

  override protected def cleanTablesReason: String =
    "User.createFirstRoot creates the root only on a database without accounts"

  "the follow-up review" should {
    "give the first root a non-zero auth version" in {
      PoolTxRunner.quiet.autoCommit(implicit s =>
        User.createFirstRoot(Unique.email("first"), hash("root-password"))).map(
        _.authVersion) must beSome(be_>(0))
    }
  }
}
