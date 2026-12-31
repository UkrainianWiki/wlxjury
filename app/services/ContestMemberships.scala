package services

import db.scalikejdbc.{User, UserContestJdbc}
import scalikejdbc.DBSession

/** The contest a user works in, by their real memberships only: a series grant is a session's
  * (`controllers.Secured.withSeries`), never an API token's.
  */
object ContestMemberships {

  /** The user with their memberships, in `currentContestId` (the session's) if they are an
    * active member of it, else in their latest contest where they are. A root user needs
    * no membership.
    */
  def inCurrentContest(user: User, currentContestId: Option[String])(implicit session: DBSession): User = {
    val memberships = UserContestJdbc.findByUser(user.getId)
    val withMemberships = user.copy(userContests = memberships)
    // a retired contest's membership opens nothing (contest series plan §3.1)
    val active = memberships.filter(_.opens)
    val requested = currentContestId.flatMap(_.toLongOption)
    requested
      .flatMap(id => active.find(_.contestId == id))
      .orElse(active.headOption)
      .fold(withMemberships)(withMemberships.inContest)
  }
}
