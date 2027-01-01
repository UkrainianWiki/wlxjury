package controllers

import db.scalikejdbc.{Round, User}

/** A round's statistics.
  *
  * @param deletedFiles   the round's files deleted on Commons (ImageJdbc.roundDeletedFiles)
  * @param deletedCounted those of them still in its galleries and results
  */
case class RoundStat(
    jurors: Seq[User],
    round: Round,
    rounds: Seq[Round],
    byUserCount: Map[Long, Int],
    byUserRateCount: Map[Long, Map[Int, Int]],
    total: Int,
    totalByRate: Map[Int, Int],
    deletedFiles: Int = 0,
    deletedCounted: Int = 0
)
