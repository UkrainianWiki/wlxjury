package db.scalikejdbc

import scalikejdbc._
import ua.org.wikimedia.wlx.jury.ScreenProfile

/** The accounts' coarse screen profiles (table `screen_profile`, V128; [[ScreenProfile]]), one row per account. */
object ScreenProfileJdbc {

  /** The account's profile, in the caller's session; None if it has reported none (or a stored value this binary
    * doesn't know).
    */
  def find(userId: Long)(implicit session: DBSession): Option[ScreenProfile] =
    sql"SELECT density, width FROM screen_profile WHERE user_id = $userId"
      .map(rs => ScreenProfile.parse(rs.int("density").toString, rs.string("width")))
      .single()
      .flatten

  /** The profiles of those of the accounts `userIds` that reported one, by account id, in one query. */
  def findAll(userIds: Seq[Long])(implicit session: DBSession): Map[Long, ScreenProfile] =
    if (userIds.isEmpty) Map.empty
    else
      sql"SELECT user_id, density, width FROM screen_profile WHERE user_id IN (${userIds.distinct})"
        .map(rs => ScreenProfile.parse(rs.int("density").toString, rs.string("width")).map(rs.long("user_id") -> _))
        .list()
        .flatten
        .toMap

  /** Stores the account's profile, in the caller's session: inserted, or its row's values replaced. */
  def save(userId: Long, profile: ScreenProfile)(implicit session: DBSession): Unit = {
    sql"""INSERT INTO screen_profile (user_id, density, width) VALUES ($userId, ${profile.density}, ${profile.width})
          ON DUPLICATE KEY UPDATE density = VALUES(density), width = VALUES(width), updated_at = CURRENT_TIMESTAMP"""
      .update(): Unit
  }

  /** Removes the account's profile, in the caller's session: a retirement's ([[services.AccountRetirement.retireIn]],
    * which an account join's retires the joined account by), after it has locked the account's row.
    */
  def delete(userId: Long)(implicit session: DBSession): Int =
    sql"DELETE FROM screen_profile WHERE user_id = $userId".update()
}
