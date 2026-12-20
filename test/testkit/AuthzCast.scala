package testkit

import db.scalikejdbc.{User, UserContestJdbc}
import scalikejdbc.{AutoSession, DBSession}

/** The accounts an authorization spec refuses and lets in: a contest's jurors, organizer and admin (unless the
  * spec's own admin comes with its contest), an inactive member if the spec has one, the other contest's members
  * (another contest's admin, and its juror or organizer if the spec has them), and root. Each is named by its email,
  * `<name><tag>@example.com`, a member written by [[TestData.member]] (named by the email, the password "secret"); root
  * has no contest.
  *
  * The description is built in the example, with its contests' ids; [[create]] writes the accounts. The contests are the spec's own: it creates them and passes their ids. What differs
  * from spec to spec is a parameter: the jurors' names, whether the admin is the cast's, the kind of inactive
  * membership ([[AuthzCast.Inactive]]), the other contest's roles and whether root is in the cast. Anyone else (a
  * board member, an admin who judges, a series admin) is the spec's own.
  *
  * {{{
  * val Seq(a, b) = newContests(2)                             // the ids the database assigns
  * val cast = AuthzCast(contest = a.getId, other = b.getId, inactive = AuthzCast.Inactive.NoRole(), tag = Unique.tag())
  * val members = cast.create()
  * FakeRequest(POST, path).signedInTo(cast, Some(cast.email("other-admin")))  // in contest b
  * }}}
  *
  * The specs not moved yet keep the cast a value of the spec with fixed contests (`AuthzCast(contest = 10, other =
  * 20)`, `createContests(10, 20)`) and no tag, its emails `<name>@example.com` (testing practices §1.9a).
  *
  * @param contest  the contest the spec tests
  * @param other    another contest, whose members are refused in [[contest]]
  * @param jurors   the names of [[contest]]'s jurors, in the order they are created
  * @param inactive the inactive member, if any
  * @param others   the roles of [[other]]'s members: `other-admin<tag>@example.com` (always the first), and
  *                 `other-juror<tag>@` and `other-organizer<tag>@` if given
  * @param root     whether the cast has root (`root<tag>@example.com`)
  * @param admin    whether the cast has [[contest]]'s admin (`admin<tag>@example.com`); false where the spec's helper that
  *                 makes the contest makes its admin too (an example that adds the cast to that contest)
  * @param tag      appended to each email's name (`admin<tag>@example.com`): `Unique.tag()` for a cast built in its
  *                 example, with the contests' assigned ids, so that no other example has its emails (testing practices
  *                 §1.9a); empty for the casts of the specs not moved yet (a spec's value with contest 10)
  */
final case class AuthzCast(contest: Long, other: Long, jurors: Seq[String] = Seq("juror"),
    inactive: AuthzCast.Inactive = AuthzCast.Inactive.Absent,
    others: Seq[String] = Seq(User.ADMIN_ROLE), root: Boolean = true, admin: Boolean = true, tag: String = "") {
  import AuthzCast.{email => _, _}

  require(others.headOption.contains(User.ADMIN_ROLE), "the other contest's admin comes first")

  /** The email of the cast's account of that name: `<name><tag>@example.com`. */
  def email(name: String): String = AuthzCast.email(name + tag)

  /** The emails of [[other]]'s members, `other-<role><tag>@example.com` (the jury role's: `other-juror<tag>@`). */
  val otherEmails: Seq[String] = others.map(role => email(s"other-${if (role == User.JURY_ROLE) "juror" else role}"))

  /** The contest a session of `email` is in: [[other]] for the other contest's members, [[contest]] for everyone
    * else (root, the inactive member, and accounts the spec adds).
    *
    * An `other-…@` email that is not one of [[otherEmails]] fails: it names another contest's member the cast does
    * not have (a role missing from [[others]]), which would otherwise be signed in to [[contest]].
    */
  def contestOf(email: String): Long =
    if (otherEmails.contains(email)) other
    else {
      require(!email.startsWith("other-"),
        s"$email is not in the cast's other contest ${otherEmails.mkString("(", ", ", ")")}: add its role to others")
      contest
    }

  /** The accounts, written in this order: the jurors, the organizer, the admin (if any), the inactive member, the
    * other contest's members, root.
    */
  def create()(implicit session: DBSession = AutoSession): Members = {
    val jurorUsers = jurors.map(name => TestData.member(email(name), User.JURY_ROLE, contest))
    val organizer = TestData.member(email("organizer"), "organizer", contest)
    val adminUser = Option.when(admin)(TestData.member(email("admin"), User.ADMIN_ROLE, contest))
    val inactiveUser = inactive match {
      case Inactive.Absent           => None
      case Inactive.NoRole(name)     => Some(TestData.member(email(name), User.NO_ROLE, contest))
      case Inactive.NoRoleHere(role) =>
        val u = TestData.member(email("inactive"), role, other)
        UserContestJdbc.createMembership(u.getId, contest, User.NO_ROLE)
        Some(u)
    }
    val otherUsers = others.zip(otherEmails).map { case (role, e) => role -> TestData.member(e, role, other) }.toMap
    val rootUser = Option.when(root)(
      TestData.createAccountIn(User(email("root"), email("root"), None, Set(User.ROOT_ROLE), Some("hash"), isRoot = true)))
    Members(jurorUsers, organizer, adminUser, inactiveUser, otherUsers(User.ADMIN_ROLE), otherUsers.get(User.JURY_ROLE),
      otherUsers.get("organizer"), rootUser, tag)
  }
}

object AuthzCast {

  /** `<name>@example.com`: an email of a cast without a tag. */
  def email(name: String): String = s"$name@example.com"

  /** The inactive member: a membership that opens nothing in the contest. */
  sealed trait Inactive

  object Inactive {

    /** None in the cast. */
    case object Absent extends Inactive

    /** A member of the contest with the role "no" (`<name><tag>@example.com`). */
    final case class NoRole(name: String = "inactive") extends Inactive

    /** `inactive<tag>@example.com`: a member of the other contest with `role`, and of this one with the role "no". */
    final case class NoRoleHere(role: String) extends Inactive
  }

  /** The accounts [[AuthzCast.create]] wrote. */
  final case class Members(jurors: Seq[User], organizer: User, admin: Option[User], inactive: Option[User],
      otherAdmin: User, otherJuror: Option[User], otherOrganizer: Option[User], root: Option[User], tag: String = "") {

    /** The first juror. */
    def juror: User = jurors.head

    /** Each account by its email's name ("juror", "juror2", "inactive", "other-admin", "root", …). */
    def byName: Map[String, User] =
      (jurors ++ Seq(organizer) ++ admin ++ inactive ++ Seq(otherAdmin) ++ otherJuror ++ otherOrganizer ++ root)
        .map(u => u.email.stripSuffix(s"$tag@example.com") -> u).toMap
  }
}
