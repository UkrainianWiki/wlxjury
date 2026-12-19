package db

import _root_.scalikejdbc.DBSession
import db.scalikejdbc.Round
import db.scalikejdbc.Round.RoundStatRow

trait RoundRepo {

  def countByContest(contestId: Long)(implicit session: DBSession): Long

  def create(round: Round)(implicit session: DBSession): Round

  def findByContest(contest: Long)(implicit session: DBSession): Seq[Round]

  def findById(id: Long)(implicit s: DBSession): Option[Round]

  def findByIds(contestId: Long, roundIds: Seq[Long])(implicit session: DBSession): Seq[Round]

  def roundUserStat(roundId: Long)(implicit session: DBSession): Seq[RoundStatRow]

  def selectedImageCount(roundId: Long)(implicit session: DBSession): Int

  def imageCountsByRate(roundId: Long)(implicit session: DBSession): Map[Int, Int]

}
