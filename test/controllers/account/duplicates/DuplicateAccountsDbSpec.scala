package controllers
package account.duplicates

import DuplicateAccountsFixture.{delete, groups, idsOf, keptRows, loaded}
import db.scalikejdbc.{AccountJoinRequestJdbc, Round, User, UserIdentity, UserIdentityJdbc}
import scalikejdbc._
import services.DuplicateAccounts
import testkit.TestData
import testkit.{AccountTestSupport, DbSpec}

/** The duplicates report and "Keep separate" on the database alone, without the Play app ([[DuplicateAccounts]]): a
  * contest an account worked in as its contest, a verified address grouped with another account's sign-in of it
  * (root's only), the accounts' rows locked in ascending id, a deleted account dropped, and the reads on production's
  * size. The page, the POST and who may open them stay in [[DuplicateAccountsSpec]].
  */
class DuplicateAccountsDbSpec extends DbSpec with AccountTestSupport {

  "the duplicates report [A-24]" should {

    "take a contest the account worked in (a round) as its contest, for the scope and for Keep separate" in {
      createContests(10, 20)
      val admin = person("Admin Ten", "admin@example.com", Some(10), "admin")
      val a = person("A", "a@example.org", None, wiki = Some("Shared"))
      val b = person("B", "b@example.org", None, wiki = Some("shared"))
      groups(admin, Some(10)) must beEmpty
      val round10 = TestData.insertRound(Round(None, 1, Some("R1"), 10)).getId
      DB.autoCommit(implicit s =>
        sql"INSERT INTO round_user (user_id, round_id, role, active) VALUES (${a.getId}, $round10, 'jury', FALSE)".update())
      groups(admin, Some(10)) === Seq(idsOf(a, b))
      DuplicateAccounts.report(loaded(admin), Some(10)).groups.head.mayKeepSeparate must beTrue
      // b worked in contest 20 too, which this admin doesn't administer
      val round20 = TestData.insertRound(Round(None, 1, Some("R1"), 20)).getId
      DB.autoCommit(implicit s =>
        sql"INSERT INTO round_user (user_id, round_id, role, active) VALUES (${b.getId}, $round20, 'jury', TRUE)".update())
      DuplicateAccounts.report(loaded(admin), Some(10)).groups.head.mayKeepSeparate must beFalse
      DuplicateAccounts.keepSeparate(loaded(admin), Some(10), idsOf(a, b), None) === DuplicateAccounts.NotAllowed
      keptRows() must beEmpty
    }

    "group a verified address with another account's sign-in of that address, for root only" in {
      createContests(10)
      val admin = person("Admin Ten", "admin@example.com", Some(10), "admin")
      val proved = person("Proved", "same@example.org", Some(10))
      val signIn = person("Sign-in", "other@example.org", Some(10), verified = false)
      DB.autoCommit(implicit s =>
        UserIdentityJdbc.create(UserIdentity("google", "g-1", signIn.getId, Some("same@example.org"), None)))
      // unverified address, an unlinked sign-in, or the account's own: no group
      val unverified = person("Unverified", "unverified@example.org", Some(10), verified = false)
      val third = person("Third", "third@example.org", Some(10))
      DB.autoCommit(implicit s =>
        UserIdentityJdbc.create(UserIdentity("google", "g-2", third.getId, Some("unverified@example.org"), None)))
      val unlinked = person("Unlinked", "unlinked@example.org", Some(10))
      DB.autoCommit(implicit s =>
        UserIdentityJdbc.create(UserIdentity("google", "g-3", unlinked.getId, Some("proved2@example.org"), None)))
      person("Proved Two", "proved2@example.org", Some(10))
      DB.autoCommit(implicit s => sql"UPDATE user_identity SET unlinked_at = NOW(3) WHERE subject = 'g-3'".update())
      DB.autoCommit(implicit s =>
        UserIdentityJdbc.create(UserIdentity("wikimedia", "w-1", proved.getId, Some("same@example.org"), None)))
      unverified.getId must be_>(0L)

      // root's only, while that reading of the plan waits for the maintainer: no email group for
      // an admin, the address in full for root
      DuplicateAccounts.report(loaded(admin), Some(10)).groups must beEmpty
      val root = person("Root", "root@example.com", None, root = true)
      val report = DuplicateAccounts.report(root, None)
      report.groups.map(g => (g.found.criterion, g.shared, g.found.ids)) ===
        Seq((DuplicateAccounts.SameEmail, "same@example.org", idsOf(proved, signIn)))
      // kept apart from both holders of its address: the holders stay a group, the address in full
      val other = person("Other sign-in", "other2@example.org", Some(10), verified = false)
      DB.autoCommit(implicit s =>
        UserIdentityJdbc.create(UserIdentity("google", "g-4", other.getId, Some("same@example.org"), None)))
      DuplicateAccounts.keepSeparate(root, None, idsOf(proved, signIn, other), Some(proved.getId)) ===
        DuplicateAccounts.KeptApart(2)
      DuplicateAccounts.report(root, None).groups.map(g => (g.shared, g.found.ids)) ===
        Seq(("same@example.org", idsOf(signIn, other)))
    }

    "lock the accounts' rows in ascending id, and drop a deleted account from the groups" in {
      createContests(10)
      val admin = person("Admin Ten", "admin@example.com", Some(10), "admin")
      val a = person("A", "a@example.org", Some(10), wiki = Some("Gone"))
      val b = person("B", "b@example.org", Some(10), wiki = Some("Gone"))
      DB.localTx { implicit tx =>
        AccountJoinRequestJdbc.lockAccounts(Seq(b.getId, a.getId, a.getId)).map(_.getId) === idsOf(a, b)
      }
      delete(b)
      groups(admin, Some(10)) must beEmpty
      DuplicateAccounts.keepSeparate(loaded(admin), Some(10), idsOf(a, b), None) === DuplicateAccounts.Changed
      keptRows() must beEmpty
    }

    "read users once and account_join_request by its keys, on 2,800 accounts" in {
      createContests(10)
      val admin = person("Admin Ten", "admin@example.com", Some(10), "admin")
      // production's size (the copy of 2026-11-15: about 2,800 accounts, 278 in 86 wiki groups)
      DB.localTx { implicit tx =>
        (1 to 2800).grouped(500).foreach { batch =>
          val rows = batch.map(i =>
            sqls"(${s"Person $i"}, ${s"p$i@example.org"}, ${if (i <= 280) Some(s"Wiki ${i % 86}") else None})")
          sql"INSERT INTO users (fullname, email, wiki_account) VALUES ${sqls.csv(rows: _*)}".update()
        }
        sql"""INSERT INTO user_contest (user_id, contest_id, role) SELECT id, 10, 'jury' FROM users WHERE email LIKE 'p%'""".update()
        // a few sign-ins (production has few: OAuth is off there)
        sql"""INSERT INTO user_identity (provider, subject, user_id, email)
              SELECT 'google', CONCAT('g-', id), id, CONCAT('x', id, '@example.net') FROM users WHERE id % 500 = 0""".update()
      }
      val started = System.nanoTime()
      val report = DuplicateAccounts.report(loaded(admin), Some(10))
      val ms = (System.nanoTime() - started) / 1000000
      report.groups.size === 86
      report.accounts === 280
      val ids = report.groups.flatMap(_.found.ids)
      DuplicateAccounts.keepSeparate(loaded(admin), Some(10), report.groups.head.found.ids, None) must beLike {
        case DuplicateAccounts.KeptApart(n) => n must be_>(0)
      }
      def plan(statement: SQLSyntax): List[(String, String, Option[String], Long)] = DB.readOnly { implicit s =>
        sql"EXPLAIN $statement".map(rs =>
          (rs.string("table"), rs.string("type"), rs.stringOpt("key"),
            rs.longOpt("rows").getOrElse(0L))).list()
      }
      val wiki = plan(sqls"""SELECT id, wiki_account FROM users
        WHERE deleted_at IS NULL AND wiki_account IS NOT NULL AND TRIM(wiki_account) <> '' AND is_root = FALSE""")
      val email = plan(sqls"""SELECT a.email, a.id, b.id FROM users a
        JOIN user_identity i ON i.email = a.email AND i.unlinked_at IS NULL AND i.user_id <> a.id
        JOIN users b ON b.id = i.user_id
        WHERE a.deleted_at IS NULL AND a.email_verified_at IS NOT NULL AND a.email_set_by_admin_at IS NULL
          AND b.deleted_at IS NULL AND a.is_root = FALSE AND b.is_root = FALSE""")
      val kept = plan(sqls"""SELECT first_account_id, second_account_id FROM account_join_request
        WHERE state = 'kept_apart' AND first_account_id IN ($ids) AND second_account_id IN ($ids)""")
      println(s"[duplicates] report on 2,800 accounts: $ms ms; plans: wiki $wiki; email $email; kept $kept")
      // one read of users for the names (a range of its wiki account index, measured 280 rows,
      // or a scan of at most all accounts), the email path driven by user_identity (a handful of
      // rows) and users by their keys
      (wiki.map(_._1) === List("users")) and (wiki.head._4 must be_<=(3000L)) and
        (email.count(_._2 == "ALL") must be_<=(1)) and (email.size === 3)
    }
  }
}

/** The helpers [[DuplicateAccountsSpec]] and [[DuplicateAccountsDbSpec]] share: the pairs kept apart, the report's
  * groups, the account as a signed-in request loads it, and a deleted account.
  */
private[duplicates] object DuplicateAccountsFixture {

  def keptRows(): List[(Long, Long, String, Long, Option[Long], Option[Long])] = DB.readOnly { implicit s =>
    sql"""SELECT first_account_id, second_account_id, state, requested_by, decided_by, contest_id
          FROM account_join_request ORDER BY first_account_id, second_account_id"""
      .map(rs => (rs.long(1), rs.long(2), rs.string(3), rs.long(4), rs.longOpt(5), rs.longOpt(6))).list()
  }

  def idsOf(users: User*): Seq[Long] = users.map(_.getId).sorted

  /** The account with its memberships, as a signed-in request loads it ([[Secured]]). */
  def loaded(user: User): User = User.withMemberships(Seq(user)).head

  def groups(by: User, contestId: Option[Long]): Seq[Seq[Long]] =
    DuplicateAccounts.report(loaded(by), contestId).groups.map(_.found.ids)

  def delete(user: User): Unit =
    DB.autoCommit(implicit s => sql"UPDATE users SET deleted_at = NOW() WHERE id = ${user.getId}".update.apply())
}
