package views

import db.scalikejdbc.Round
import play.api.i18n.Messages

/** The round a comment was written in, where a page names it (the badge of a comment from another round, the comments
  * report's gallery link, the comments CSV): by its label ([[RoundLabel]]), "Round 3" or "Round “Final”"; a round that
  * no longer exists as "a deleted round", never by its id (the maintainer's decision on #381).
  *
  * @param round the round, None when it no longer exists
  */
final case class CommentRound(round: Option[Round]) {

  /** The badge's words, and the comments CSV's round column: "Round 3", "Round “Final”", "a deleted round". */
  def badge(implicit messages: Messages): String =
    round.fold(messages(CommentRound.DeletedKey))(r => messages(CommentRound.BadgeKey, RoundLabel.of(r)))

  /** The badge's title and its words for screen readers: "Written in round 3", "Written in a deleted round". */
  def written(implicit messages: Messages): String =
    round.fold(messages(CommentRound.WrittenDeletedKey))(r => messages(CommentRound.WrittenKey, RoundLabel.of(r)))
}

object CommentRound {

  val BadgeKey          = "comment.round.badge"
  val DeletedKey        = "comment.round.deleted"
  val WrittenKey        = "comment.round.other"
  val WrittenDeletedKey = "comment.round.other.deleted"

  val Keys: Seq[String] = Seq(BadgeKey, DeletedKey, WrittenKey, WrittenDeletedKey)

  /** The comment's round, of `rounds` (the contest's rounds the page read, by id). */
  def of(rounds: Map[Long, Round], roundId: Long): CommentRound = CommentRound(rounds.get(roundId))
}
