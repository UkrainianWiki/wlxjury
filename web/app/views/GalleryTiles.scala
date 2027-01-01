package views

import db.scalikejdbc.{Round, User}

/** Whether the viewer votes on a round's gallery tiles: their own files in an active round, as a juror
  * ([[TileOptions.binary]]: a binary round's ✓ and ✗, tile-votes.js).
  */
object GalleryTiles {

  def jury(user: User, asUserId: Long, round: Option[Round]): Boolean =
    user != null && user.getId == asUserId && round.exists(_.active) && user.roles.contains("jury")
}
