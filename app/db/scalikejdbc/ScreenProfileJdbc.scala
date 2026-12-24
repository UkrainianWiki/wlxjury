package db.scalikejdbc

import org.intracer.wmua.ScreenProfile
import scalikejdbc._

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
