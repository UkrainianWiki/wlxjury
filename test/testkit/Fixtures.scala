package testkit

import db.scalikejdbc.{TestDb, User}
import org.intracer.wmua.ContestJury

import java.time.ZonedDateTime

/** Named fixtures for the scenarios that specs would otherwise build inline (testing practices §1.9). Each is built
  * per example, in the example's own app and database, and returns what it built.
  *
  * {{{
  * import testkit.Fixtures._
  * val ac = adminContest()                                     // a contest and its admin
  * val (contest, admin) = (ac.contest, ac.admin)               // contest.getId: the id the database assigned
  * val ac = adminContest(contests = 2, root = true)            // and another contest (ac.contests(1)), and root
  * val ac = adminContest(admin = false, named = true, root = true, jurors = Seq("K", "J"))
  * val root = verifiedRoot()                                   // root alone
  * }}}
  *
  * Contests take the ids the database assigns and accounts emails no other example has ([[Unique]]), so a spec
  * reads them from what the fixture returns; `adminContestAt` is the fixed-id path of the specs not moved yet.
  *
  * An authorization spec's cast is `AuthzCast`; accounts that are the example's point (a performer matrix, accounts that collide) stay in the example.
  */
object Fixtures {

  /** The admin's email in [[adminContestAt]], and the name of an admin named by its email. */
  val AdminEmail = "admin@example.com"

  /** Root's email in [[adminContestAt]], and the name of a root named by its email. */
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

  /** A contest with its admin, as most account specs start, built in this order, with the ids the database assigns
    * and emails no other example has (testing practices §1.9a):
    *
    *  - `contests` contests ([[TestDb.newContests]]): the admin's is the first;
    *  - root, with `root`: a verified account with the password "secret", at `root-<n>@example.com` unless
    *    `rootEmail` is given, named "Root" if `named`, else by its email;
    *  - the admin, unless `admin` is false: of the first contest and of the contests at the indexes `alsoAdminOf`
    *    (`Seq(1)`: the second), at `admin-<n>@example.com` unless `adminEmail` is given, named `adminName`, else
    *    "Admin" if `named`, else by its email; verified unless `verified` is false; signing in with `password`, or
    *    with none if `unusablePassword` (the stored value "hash", as [[TestData.memberOf]] writes it);
    *  - `jurors`: verified jurors of the first contest by name, each at its name in lower case with a suffix
    *    `@example.org` ("K": `k-<n>@example.org`), with the password "secret" (as `person` builds them).
    */
  def adminContest(contests: Int = 1, alsoAdminOf: Seq[Int] = Nil, admin: Boolean = true,
      adminEmail: Option[String] = None, adminName: Option[String] = None, named: Boolean = false,
      verified: Boolean = true, password: Option[String] = Some("secret"),
      unusablePassword: Boolean = false, root: Boolean = false, rootEmail: Option[String] = None,
      jurors: Seq[String] = Nil): AdminContest = {
    require(contests >= 1, s"contests $contests: the admin's contest at least")
    require(alsoAdminOf.forall(i => i > 0 && i < contests), s"alsoAdminOf $alsoAdminOf: indexes of the other contests")
    val created = Db.newContests(contests)
    build(created, alsoAdminOf.map(created(_).getId), admin, adminEmail.getOrElse(Unique.email("admin")), adminName,
      named, verified, password, unusablePassword, root, rootEmail.getOrElse(Unique.email("root")),
      jurors.map(name => name -> Unique.email(name.toLowerCase, "example.org")))
  }

  /** [[adminContest]] with the contest ids given (contest 10 unless given; `alsoAdminOf`: ids) and fixed emails
    * (`admin@example.com`, `root@example.com`, a juror "K" at `k@example.org`): the path of the specs not yet moved to
    * the database's ids; a new spec takes [[adminContest]] (testing practices §1.9a).
    */
  def adminContestAt(contests: Seq[Long] = Seq(10L), alsoAdminOf: Seq[Long] = Nil, admin: Boolean = true,
      adminEmail: String = AdminEmail, adminName: Option[String] = None, named: Boolean = false,
      verified: Boolean = true, password: Option[String] = Some("secret"),
      unusablePassword: Boolean = false, root: Boolean = false, rootEmail: String = RootEmail,
      jurors: Seq[String] = Nil): AdminContest =
    build(Db.createContests(contests: _*), alsoAdminOf, admin, adminEmail, adminName, named, verified, password,
      unusablePassword, root, rootEmail, jurors.map(name => name -> s"${name.toLowerCase}@example.org"))

  private def build(created: Seq[ContestJury], alsoAdminOf: Seq[Long], admin: Boolean, adminEmail: String,
      adminName: Option[String], named: Boolean, verified: Boolean, password: Option[String],
      unusablePassword: Boolean, root: Boolean, rootEmail: String, jurors: Seq[(String, String)]): AdminContest = {
    val first = created.head.getId
    val rootAccount = Option.when(root)(rootUser(rootEmail, if (named) "Root" else rootEmail))
    val adminAccount = Option.when(admin) {
      val name = adminName.getOrElse(if (named) "Admin" else adminEmail)
      val stored = if (unusablePassword) Some("hash") else password.map(Accounts.hash)
      val user = TestData.createAccount(User(name, adminEmail, None, Set(User.ADMIN_ROLE), stored, Some(first),
        emailVerifiedAt = Option.when(verified)(ZonedDateTime.now)))
      alsoAdminOf.foreach(TestData.addMembership(user.getId, _, User.ADMIN_ROLE))
      user
    }
    val jurorAccounts = jurors.map { case (name, email) => Accounts.person(name, email, Some(first)) }
    AdminContest(created, adminAccount, rootAccount, jurorAccounts)
  }

  /** A root account of its own: verified, with the password "secret", at `root-<n>@example.com` unless `email` is
    * given, named "Root" if `named`, else by its email.
    */
  def verifiedRoot(email: String = Unique.email("root"), named: Boolean = false): User =
    rootUser(email, if (named) "Root" else email)

  private def rootUser(email: String, name: String): User =
    Accounts.person(name, email, None, root = true)
}
