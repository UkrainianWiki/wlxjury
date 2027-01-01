package controllers

import play.api.mvc.RequestHeader

import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID

/** The browser's tab owns the draft. This key scopes it to the signed-in actor and this form. */
object RoundFormDraft {
  val Saved = "roundFormDraftSaved"

  def initialTopImages(request: RequestHeader): Option[Int] =
    request.getQueryString("topImages").flatMap(_.toIntOption).filter(_ > 0)

  def key(actor: Long, contest: Long, round: Option[Long], token: Option[String]): Option[String] =
    round.map(id => s"round:$id").orElse(token.map(t => s"new:$t")).map(form => of(actor, contest, form))

  def saved(actor: Long, contest: Long, round: Option[Long], token: Option[String]): Seq[(String, String)] =
    key(actor, contest, round, token).map(Saved -> _).toSeq

  /** The texts' form of "Jurors and voting" (RoundJurorsPage), a form of its own: never the round form's key. */
  def textsKey(actor: Long, contest: Long, round: Long): String = of(actor, contest, s"texts:$round")

  def textsSaved(actor: Long, contest: Long, round: Long): Seq[(String, String)] =
    Seq(Saved -> textsKey(actor, contest, round))

  /** A section's form of File rules of a round given out (task B5 of
    * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): a draft of its own, never another section's or the one
    * form's.
    */
  def sectionKey(actor: Long, contest: Long, round: Long, section: String): String =
    of(actor, contest, s"round:$round:$section")

  private def of(actor: Long, contest: Long, form: String): String =
    UUID.nameUUIDFromBytes(s"$actor:$contest:$form".getBytes(UTF_8)).toString
}
