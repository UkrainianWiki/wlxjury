package controllers

import db.scalikejdbc.{Round, User}
import flow.Viewer
import scalikejdbc.DBSession

/** Who a session's user is to a round, as the round pages' model names it (`flow.Viewer`), decided in the round's own
  * contest ([[Secured.inContest]]) whatever contest the session is in: root; one who administers it
  * ([[Secured.administersRound]]); one who sees its organizer info ([[User.canViewOrgInfo]]); an active member of
  * its contest who judges it ([[User.isRoundJuror]]). None: nobody to the round. It adds no permission and removes
  * none: each line is the function the pages use today. Read by "Jurors and voting" ([[RoundJurorsPage]]) and by
  * specs (docs/plans/2026-12-04-round-actions-core.md).
  *
  * `sessionUser` is the user as the calling action sees them: the one a [[SecuredController]] builder passes to the action's
  * body. A series admin has their derived role only in an action that opts in (`derived = true`, as the round
  * pages do: [[Secured.withDerivedRoles]]); given the session's user as stored, they are nobody here.
  *
  * A juror: with a row among the round's jurors, active or paused, or votes in it, in any phase. That is wider than
  * "may open the round" (the galleries' rule, `Round.activeRounds`): nothing is offered to a juror by it.
  */
object RoundViewers {

  def of(sessionUser: User, round: Round)(implicit session: DBSession): Option[Viewer] = {
    val user = Secured.inContest(sessionUser, round.contestId)
    if (user.hasRole(User.ROOT_ROLE)) Some(Viewer.Root)
    else if (Secured.administersRound(sessionUser, round)) Some(Viewer.Admin)
    else if (user.canViewOrgInfo(round)) Some(Viewer.Organizer)
    else if (user.contestId.contains(round.contestId) && user.hasRole(User.JURY_ROLE) &&
        round.id.exists(id => user.id.exists(User.isRoundJuror(id, _)))) Some(Viewer.Juror)
    else None
  }
}
