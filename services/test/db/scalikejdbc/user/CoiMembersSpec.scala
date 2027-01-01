package db.scalikejdbc
package user

import scalikejdbc._
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.TestData.addContestFiles
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury
import ua.org.wikimedia.wlx.jury.Image

/** The people whose files are conflicts of interest in a contest ([[CoiMembers]]): its
  * members in [[User.COI_ROLES]] and the root users, by their normalized wiki accounts.
  */
class CoiMembersSpec extends ScopedDbSpec {

  private def user(name: String, account: Option[String], contestRole: Option[(Long, String)] = None,
      root: Boolean = false): User = {
    val u = TestData.createAccount(User(name, Unique.email(name), None,
      contestRole.map(_._2).toSet ++ (if (root) Set(User.ROOT_ROLE) else Set.empty),
      Some("hash"), contestRole.map(_._1), wikiAccount = account))
    u
  }

  /** The members of `coi` among the example's `accounts`: [[CoiMembers.forContest]] holds every root user,
    * other examples' too, whose rows stay (testing practices §2.1a).
    */
  private def ofExample(coi: Map[String, CoiMembers.Member], accounts: User*): Map[String, CoiMembers.Member] =
    coi.filter { case (_, m) => accounts.exists(_.getId == m.userId) }

  "normalize" should {
    "normalize a user name as MediaWiki does" in {
      (CoiMembers.normalize("User:Some_user") === "Some user") and
        (CoiMembers.normalize("user: some  user ") === "Some user") and
        (CoiMembers.normalize("example") === "Example") and
        (CoiMembers.normalize("ǆungla") === "ǅungla") and // title case, not upper case
        (CoiMembers.normalize("ირაკლი") === "ირაკლი") and // Georgian Mkhedruli stays as it is
        (CoiMembers.normalize("ёлка") === "Ёлка")
    }
  }

  "forContest" should {

    "give the contest's members in conflict-of-interest roles, by account, and every root user" in {
      val Seq(contest, other) = newContests(2).map(_.getId)
      val roles = Seq("admin", "organizer", "jury", "board", "auditor", "staff")
      // each role's account by its name (`Admin account <n>`), stored as `admin_account_<n>`: keyed by the name
      val names = roles.map(r => r -> Unique.wikiName(s"${r.capitalize} account")).toMap
      def stored(r: String) = r + names(r).stripPrefix(r.capitalize).replace(' ', '_')
      val members = roles.map(r => r -> user(r, Some(stored(r)), Some(contest -> r))).toMap
      val no = user("no", Some(Unique.wikiName("No account")), Some(contest -> User.NO_ROLE))
      val otherJuror = user("other", Some(Unique.wikiName("Other contest")), Some(other -> "jury"))
      val noAccount = user("noaccount", None, Some(contest -> "board"))
      // every root user is in every contest's map: a wiki account of the example's own (other examples' roots stay)
      val rootAccount = Unique.wikiName("Root user")
      val root = user("root", Some(rootAccount), root = true)

      val coi =
        ofExample(CoiMembers.forContest(contest), members.values.toSeq ++ Seq(no, otherJuror, noAccount, root): _*)
      (coi.keySet === names.values.toSet + rootAccount) and
        (coi.get(names("board")) === Some(CoiMembers.Member(members("board").getId, stored("board"), "board"))) and
        (coi.get(rootAccount) === Some(CoiMembers.Member(root.getId, rootAccount, "root")))
    }

    "report a root user who is a member with their contest role, and leave out deleted users" in {
      val contest = newContest().getId
      val rooty = Unique.wikiName("Rooty")
      val rootJuror = user("rootjuror", Some(rooty), Some(contest -> "jury"), root = true)
      val deletedRoot = user("deletedroot", Some(Unique.wikiName("Gone")), root = true)
      val deletedJuror = user("deletedjuror", Some(Unique.wikiName("Gone juror")), Some(contest -> "jury"))
      sql"UPDATE users SET deleted_at = NOW() WHERE id IN (${Seq(deletedRoot.getId, deletedJuror.getId)})".update()

      ofExample(CoiMembers.forContest(contest), rootJuror, deletedRoot, deletedJuror) ===
        Map(rooty -> CoiMembers.Member(rootJuror.getId, rooty, "jury"))
    }

    "count a membership's change at once" in {
      val contest = newContest().getId
      val name = Unique.wikiName("Board member")
      val board = user("board", Some(name), Some(contest -> "board"))
      val before = ofExample(CoiMembers.forContest(contest), board).keySet
      TestData.setRole(board.getId, contest, User.NO_ROLE)
      (before === Set(name)) and (ofExample(CoiMembers.forContest(contest), board) must beEmpty)
    }
  }

  "files" should {
    "match the category's files by their stored author, exactly" in {
      implicit val contest: ContestJury = newContest()
      val staff = Unique.wikiName("Staff member")
      user("staff", Some(staff.replace(' ', '_')), Some(contest.getId -> "staff"))
      val Seq(p1, p2, p3, p4) = Unique.pageIds(4)
      val images = Seq(
        Image(p1, "File:1.jpg", author = Some(staff)),
        Image(p2, "File:2.jpg", author = Some(staff.replace("member", "Member"))), // equal in the column's collation only
        Image(p3, "File:3.jpg", author = Some(s"[[User:$staff|Staff]]")), // not imported again
        Image(p4, "File:4.jpg")
      )
      addContestFiles(contest.getId, images)
      val categoryId = contestDao.findById(contest.getId).get.categoryId.get

      (CoiMembers.files(categoryId, CoiMembers.forContest(contest.getId)).keySet === Set(p1)) and
        (CoiMembers.filesWithoutAuthor(categoryId) === 1L)
    }
  }

  "users without an email" should {
    "be stored, two of them, with a NULL email" in {
      val contest = newContest().id
      val a = TestData.createAccount(
        User("", "", None, Set("board"), Some("hash"), contest, wikiAccount = Some(Unique.wikiName("A"))))
      val b = TestData.createAccount(
        User("", "", None, Set("staff"), Some("hash"), contest, wikiAccount = Some(Unique.wikiName("B")))
      )
      (User.findById(a.getId).map(_.email) === Some("")) and (User.findById(b.getId).map(_.email) === Some("")) and
        (sql"SELECT COUNT(*) FROM users WHERE email IS NULL AND id IN (${a.getId}, ${b.getId})".map(
          _.int(1)).single() ===
          Some(2))
    }
  }

  "a membership with only a role without access" should {
    "not be active: never the contest a request runs in" in {
      (User.NON_ACCESS_ROLES.forall(r => !UserContest(1, 10, r).active) must beTrue) and
        (UserContest(1, 10, User.NO_ROLE).active must beFalse) and
        (Seq("jury", "organizer", "admin").forall(r => UserContest(1, 10, r).active) must beTrue)
    }
  }
}
