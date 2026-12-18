package db.scalikejdbc

import scalikejdbc.DBSession

/** A spec's own session as a [[QuietSession]], for [[User.createWithHash]] inside it (a rollback
  * example's transaction, [[testkit.TestData.createAccountIn]]). Its statements are logged as that
  * session's settings say: a spec's hashes are fixtures, never a real password's. For specs only:
  * the app can't reach it, and `security.data.SessionDefaultsSpec` allows a `QuietSession` to be made
  * here and in `TxRunner.scala` only.
  */
object SpecSessions {

  def asQuiet(session: DBSession): QuietSession = new QuietSession(session)
}
