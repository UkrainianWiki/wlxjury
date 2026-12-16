package db.scalikejdbc

import scalikejdbc._

/** A plain transaction on the default pool: the production runner's [[TxRunner.localTx]] ([[PoolTxRunner]]).
  * It set READ COMMITTED on its connection once; every connection of the pool is at that level
  * now (W1, db practices §5.1a, §6.1), so it sets none. Kept for its one caller
  * ([[org.intracer.wmua.CriteriaRate]]) until it takes the injected [[TxRunner]].
  */
object ReadCommitted {

  def localTx[A](execution: DBSession => A): A = PoolTxRunner.localTx(execution)
}
