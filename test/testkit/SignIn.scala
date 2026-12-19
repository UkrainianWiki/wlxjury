package testkit

import controllers.Secured
import db.scalikejdbc.User
import play.api.test.FakeRequest
import scalikejdbc.DBSession

/** A signed-in session as a sign-in issues it ([[Secured.signedInSession]]: the login, the account's id and auth
  * version, the sign-in's times), with the session's contest if one is given. A spec that sends an older or a partial
  * session on purpose (SessionsSpec's sessions from before S3, a forged login) builds that one itself.
  *
  * {{{
  * import testkit.SignIn._
  * FakeRequest(GET, "/users").signedInAs(admin, contest.id)  // contest.id: an Option[Long]
  * FakeRequest(GET, "/users").withSession(sessionFor(admin, Some(10)): _*)
  * FakeRequest(GET, "/users").signedInTo(cast, Some("other-admin@example.com"))  // an AuthzCast's member, in theirs
  * }}}
  */
object SignIn {

  /** The account with the email, as stored now (its id and auth version for the session). */
  def account(email: String)(implicit session: DBSession): User =
    User.findByEmail(email).headOption.getOrElse(throw new IllegalArgumentException(s"no account $email"))

  /** The session's keys of `user` signed in, in the contest if given. */
  def sessionFor(user: User, contestId: Option[Long] = None): Seq[(String, String)] =
    Secured.signedInSession(user, user.email, keep = false) ++ contestId.map(Secured.CurrentContestId -> _.toString)

  implicit class SignedInRequest[A](private val request: FakeRequest[A]) extends AnyVal {

    /** The request with `user`'s session, in the contest if given. */
    def signedInAs(user: User, contestId: Option[Long] = None): FakeRequest[A] =
      request.withSession(sessionFor(user, contestId): _*)

    /** The request with the session of the account with the email (None: signed out), in the contest given, else in
      * the one the cast signs it in to ([[AuthzCast.contestOf]]: another contest's members in theirs).
      */
    def signedInTo(cast: AuthzCast, email: Option[String], contestId: Option[Long] = None)(implicit
        session: DBSession): FakeRequest[A] =
      email.fold(request)(e => signedInAs(account(e), Some(contestId.getOrElse(cast.contestOf(e)))))
  }
}
