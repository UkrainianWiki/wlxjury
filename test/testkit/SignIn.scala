package testkit

import controllers.Secured
import db.scalikejdbc.User
import play.api.test.FakeRequest

/** A signed-in session as a sign-in issues it ([[Secured.signedInSession]]: the login, the account's id and auth
  * version, the sign-in's times), with the session's contest if one is given. A spec that sends an older or a partial
  * session on purpose (SessionsSpec's sessions from before S3, a forged login) builds that one itself.
  *
  * {{{
  * import testkit.SignIn._
  * FakeRequest(GET, "/users").signedInAs(admin, contest.id)  // contest.id: an Option[Long]
  * FakeRequest(GET, "/users").withSession(sessionFor(admin, Some(10)): _*)
  * }}}
  */
object SignIn {

  /** The session's keys of `user` signed in, in the contest if given. */
  def sessionFor(user: User, contestId: Option[Long] = None): Seq[(String, String)] =
    Secured.signedInSession(user, user.email, keep = false) ++ contestId.map(Secured.CurrentContestId -> _.toString)

  implicit class SignedInRequest[A](private val request: FakeRequest[A]) extends AnyVal {

    /** The request with `user`'s session, in the contest if given. */
    def signedInAs(user: User, contestId: Option[Long] = None): FakeRequest[A] =
      request.withSession(sessionFor(user, contestId): _*)
  }
}
