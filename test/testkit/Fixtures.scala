package testkit

import db.scalikejdbc.{TestDb, User, UserContestJdbc}
import org.intracer.wmua.ContestJury

import java.time.ZonedDateTime

/** Named fixtures for the scenarios that specs would otherwise build inline (testing practices §1.9). Each is built
  * per example, in the example's own app and database, and returns what it built.
  *
  * {{{
  * import testkit.Fixtures._
  * val admin = adminContest().admin                           // contest 10 and its admin
  * val ac = adminContest(contests = Seq(10, 20), root = true)  // and contest 20, and root
  * val (root, admin) = (ac.root, ac.admin)
  * val ac = adminContest(admin = false, named = true, root = true, jurors = Seq("K", "J"))
  * val root = verifiedRoot()                                   // root alone
  * }}}
  *
  * An authorization spec's cast is `AuthzCast`; accounts that are the example's point (a performer matrix, accounts that collide) stay in the example.
  */
object Fixtures {

  /** The admin's email, and the name of an admin named by its email. */
  val AdminEmail = "admin@example.com"

  /** Root's email, and the name of a root named by its email. */
  val RootEmail = "root@example.com"

  /** What [[adminContest]] built: the contests (the admin's first), its admin, root and jurors. */
  final case class AdminContest(contests: Seq[ContestJury], adminAccount: Option[User], rootAccount: Option[User],
                                jurors: Seq[User]) {

    /** The first contest, the admin's. */
    def contest: ContestJury = contests.head

    def admin: User = adminAccount.getOrElse(sys.error("adminContest(admin = false) built no admin"))

    def root: User = rootAccount.getOrElse(sys.error("adminContest() builds root only with root = true"))

    /** The juror of that name. */
    def juror(name: String): User = jurors.find(_.fullname == name).getOrElse(sys.error(s"no juror $name"))
  }

  /** The accounts' and contests' builders: the account specs' own, so that these are hashed and stored as theirs are. */
  private object Accounts extends AccountTestSupport
  private object Db extends TestDb

  /** A contest with its admin, as most account specs start, built in this order:
    *
    *  - the `contests` ([[TestDb.createContests]]): the admin's is the first;
    *  - root, with `root`: a verified account with the password "secret", named "Root" if `named`, else by its
    *    email (as `person(..., root = true)` and `account(..., root = true, verified = true)` build it);
    *  - the admin, unless `admin` is false: of the first contest and of each of `alsoAdminOf`, named `adminName`,
    *    else "Admin" if `named`, else by its email (as `account` names it); verified unless `verified` is false;
    *    signing in with `password`, or with none if `unusablePassword` (the stored value "hash", as
    *    [[TestData.memberOf]] writes it);
    *  - `jurors`: verified jurors of the first contest by name, each at its name in lower case `@example.org`
    *    ("K": `k@example.org`), with the password "secret" (as `person` builds them).
    */
  def adminContest(contests: Seq[Long] = Seq(10L), alsoAdminOf: Seq[Long] = Nil, admin: Boolean = true,
                   adminEmail: String = AdminEmail, adminName: Option[String] = None, named: Boolean = false,
                   verified: Boolean = true, password: Option[String] = Some("secret"),
                   unusablePassword: Boolean = false, root: Boolean = false, rootEmail: String = RootEmail,
                   jurors: Seq[String] = Nil): AdminContest = {
    val created = Db.createContests(contests: _*)
    val rootAccount = Option.when(root)(rootUser(rootEmail, if (named) "Root" else rootEmail))
    val adminAccount = Option.when(admin) {
      val name = adminName.getOrElse(if (named) "Admin" else adminEmail)
      val stored = if (unusablePassword) Some("hash") else password.map(Accounts.hash)
      val user = User.create(User(name, adminEmail, None, Set(User.ADMIN_ROLE), stored, Some(contests.head),
        emailVerifiedAt = Option.when(verified)(ZonedDateTime.now)))
      alsoAdminOf.foreach(UserContestJdbc.createMembership(user.getId, _, User.ADMIN_ROLE))
      user
    }
    val jurorAccounts = jurors.map(name => Accounts.person(name, s"${name.toLowerCase}@example.org", Some(contests.head)))
    AdminContest(created, adminAccount, rootAccount, jurorAccounts)
  }

  /** A root account of its own: verified, with the password "secret", named "Root" if `named`, else by its email. */
  def verifiedRoot(email: String = RootEmail, named: Boolean = false): User =
    rootUser(email, if (named) "Root" else email)

  private def rootUser(email: String, name: String): User =
    Accounts.person(name, email, None, root = true)
}
