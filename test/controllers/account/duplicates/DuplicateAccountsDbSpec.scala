package controllers
package account.duplicates

import DuplicateAccountsFixture.{delete, groups, idsOf, keptRows, loaded}
import db.scalikejdbc.{AccountJoinRequestJdbc, Round, User, UserIdentity, UserIdentityJdbc}
import scalikejdbc._
import services.DuplicateAccounts
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.{AccountTestSupport, ScopedDbSpec}
import testkit.{TestData, Unique}

/** The duplicates report and "Keep separate" on the database alone, without the Play app ([[DuplicateAccounts]]): a
  * contest an account worked in as its contest, a verified address grouped with another account's sign-in of it
  * (root's only), the accounts' rows locked in ascending id, a deleted account dropped, and the reads on production's
  * size. The page, the POST and who may open them stay in [[DuplicateAccountsSpec]].
  */
class DuplicateAccountsDbSpec extends ScopedDbSpec with AccountTestSupport {

  "the duplicates report [A-24]" should {

    "take a contest the account worked in (a round) as its contest, for the scope and for Keep separate" in {
      val ac = adminContest(contests = 2, adminName = Some("Admin Ten"))
      val (admin, contest, other) = (ac.admin, ac.contests(0), ac.contests(1))
      // a wiki account of the example's own: other examples' accounts stay (testing practices §2.1a)
      val n = Unique.tag()
      val a = person("A", Unique.email("a", "example.org"), None, wiki = Some(s"Shared$n"))
      val b = person("B", Unique.email("b", "example.org"), None, wiki = Some(s"shared$n"))
      groups(admin, contest.id) must beEmpty
      val round10 = TestData.insertRound(Round(None, 1, Some("R1"), contest.getId)).getId
      sql"INSERT INTO round_user (user_id, round_id, role, active) VALUES (${a.getId}, $round10, 'jury', FALSE)".update()
      groups(admin, contest.id) === Seq(idsOf(a, b))
      DuplicateAccounts.report(loaded(admin), contest.id).groups.head.mayKeepSeparate must beTrue
      // b worked in the other contest too, which this admin doesn't administer
      val round20 = TestData.insertRound(Round(None, 1, Some("R1"), other.getId)).getId
      sql"INSERT INTO round_user (user_id, round_id, role, active) VALUES (${b.getId}, $round20, 'jury', TRUE)".update()
      DuplicateAccounts.report(loaded(admin), contest.id).groups.head.mayKeepSeparate must beFalse
      DuplicateAccounts.keepSeparate(loaded(admin), contest.id, idsOf(a, b), None) === DuplicateAccounts.NotAllowed
      keptRows(a, b) must beEmpty
    }

    "group a verified address with another account's sign-in of that address, for root only" in {
      val ac = adminContest(adminName = Some("Admin Ten"))
      val (admin, contest) = (ac.admin, ac.contest)
      val (same, proved2) = (Unique.email("same", "example.org"), Unique.email("proved2", "example.org"))
      val unverifiedEmail = Unique.email("unverified", "example.org")
      // the sign-ins' subjects: (provider, subject) is user_identity's key
      val t = Unique.tag()
      val proved = person("Proved", same, contest.id)
      val signIn = person("Sign-in", Unique.email("other", "example.org"), contest.id, verified = false)
      UserIdentityJdbc.create(UserIdentity("google", s"g-1$t", signIn.getId, Some(same), None))
      // unverified address, an unlinked sign-in, or the account's own: no group
      val unverified = person("Unverified", unverifiedEmail, contest.id, verified = false)
      val third = person("Third", Unique.email("third", "example.org"), contest.id)
      UserIdentityJdbc.create(UserIdentity("google", s"g-2$t", third.getId, Some(unverifiedEmail), None))
      val unlinked = person("Unlinked", Unique.email("unlinked", "example.org"), contest.id)
      UserIdentityJdbc.create(UserIdentity("google", s"g-3$t", unlinked.getId, Some(proved2), None))
      val provedTwo = person("Proved Two", proved2, contest.id)
      sql"UPDATE user_identity SET unlinked_at = NOW(3) WHERE subject = ${s"g-3$t"}".update()
      UserIdentityJdbc.create(UserIdentity("wikimedia", s"w-1$t", proved.getId, Some(same), None))
      unverified.getId must be_>(0L)

      // root's only, while that reading of the plan waits for the maintainer: no email group for
      // an admin, the address in full for root
      DuplicateAccounts.report(loaded(admin), contest.id).groups must beEmpty
      val root = verifiedRoot(named = true)
      // every group of the database: the example's, as other examples' accounts stay
      val ours = idsOf(proved, signIn, unverified, third, unlinked, provedTwo, admin).toSet
      val report = DuplicateAccounts.report(root, None)
      report.groups.filter(_.found.ids.exists(ours)).map(g => (g.found.criterion, g.shared, g.found.ids)) ===
        Seq((DuplicateAccounts.SameEmail, same, idsOf(proved, signIn)))
      // kept apart from both holders of its address: the holders stay a group, the address in full
      val other = person("Other sign-in", Unique.email("other2", "example.org"), contest.id, verified = false)
      UserIdentityJdbc.create(UserIdentity("google", s"g-4$t", other.getId, Some(same), None))
      DuplicateAccounts.keepSeparate(root, None, idsOf(proved, signIn, other), Some(proved.getId)) ===
        DuplicateAccounts.KeptApart(2)
      DuplicateAccounts.report(root, None).groups.filter(_.found.ids.exists(ours)).map(g => (g.shared, g.found.ids)) ===
        Seq((same, idsOf(signIn, other)))
    }

    "lock the accounts' rows in ascending id, and drop a deleted account from the groups" in {
      val ac = adminContest(adminName = Some("Admin Ten"))
      val (admin, contest) = (ac.admin, ac.contest)
      val n = Unique.tag()
      val a = person("A", Unique.email("a", "example.org"), contest.id, wiki = Some(s"Gone$n"))
      val b = person("B", Unique.email("b", "example.org"), contest.id, wiki = Some(s"Gone$n"))
      DB.localTx { implicit s =>
        AccountJoinRequestJdbc.lockAccounts(Seq(b.getId, a.getId, a.getId)).map(_.getId) === idsOf(a, b)
      }
      delete(b)
      groups(admin, contest.id) must beEmpty
      DuplicateAccounts.keepSeparate(loaded(admin), contest.id, idsOf(a, b), None) === DuplicateAccounts.Changed
      keptRows(a, b) must beEmpty
    }

    "read users once and account_join_request by its keys, on 2,800 accounts" in {
      val ac = adminContest(adminName = Some("Admin Ten"))
      val (admin, contest) = (ac.admin, ac.contest)
      // this example's own emails and wiki names
      val t = Unique.tag()
      // production's size (the copy of 2026-11-15: about 2,800 accounts, 278 in 86 wiki groups)
      DB.localTx { implicit s =>
        (1 to 2800).grouped(500).foreach { batch =>
          val rows = batch.map(i =>
            sqls"(${s"Person $i"}, ${s"p$i$t@example.org"}, ${if (i <= 280) Some(s"Wiki ${i % 86}$t") else None})")
          sql"INSERT INTO users (fullname, email, wiki_account) VALUES ${sqls.csv(rows: _*)}".update()
        }
        sql"""INSERT INTO user_contest (user_id, contest_id, role)
              SELECT id, ${contest.getId}, 'jury' FROM users WHERE email LIKE ${s"p%$t@example.org"}""".update()
        // a few sign-ins (production has few: OAuth is off there)
        sql"""INSERT INTO user_identity (provider, subject, user_id, email)
              SELECT 'google', CONCAT('g-', id), id, CONCAT('x', id, '@example.net') FROM users
              WHERE id % 500 = 0 AND email LIKE ${s"p%$t@example.org"}""".update()
      }
      val started = System.nanoTime()
      val report = DuplicateAccounts.report(loaded(admin), contest.id)
      val ms = (System.nanoTime() - started) / 1000000
      report.groups.size === 86
      report.accounts === 280
      val ids = report.groups.flatMap(_.found.ids)
      DuplicateAccounts.keepSeparate(loaded(admin), contest.id, report.groups.head.found.ids, None) must beLike {
        case DuplicateAccounts.KeptApart(n) => n must be_>(0)
      }
      def plan(statement: SQLSyntax): List[(String, String, Option[String], Long)] = sql"EXPLAIN $statement".map(rs =>
        (rs.string("table"), rs.string("type"), rs.stringOpt("key"),
          rs.longOpt("rows").getOrElse(0L))).list()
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
      // or a scan of at most all accounts: the example's 2,800 and those other examples left, testing practices
      // §2.1a), the email path driven by user_identity (a handful of rows) and users by their keys
      val accounts = sql"SELECT COUNT(*) FROM users".map(_.long(1)).single().getOrElse(0L)
      (wiki.map(_._1) === List("users")) and (wiki.head._4 must be_<=(accounts + 200L)) and
        (email.count(_._2 == "ALL") must be_<=(1)) and (email.size === 3)
    }
  }
}

/** The helpers [[DuplicateAccountsSpec]] and [[DuplicateAccountsDbSpec]] share: the pairs kept apart, the report's
  * groups, the account as a signed-in request loads it, and a deleted account.
  */
private[duplicates] object DuplicateAccountsFixture {

  /** The requests on pairs of `accounts`: the example's own, as other examples' rows stay (testing practices §2.1a). */
  def keptRows(accounts: User*): List[(Long, Long, String, Long, Option[Long], Option[Long])] = DB.readOnly {
    implicit s =>
      val ids = accounts.map(_.getId)
      sql"""SELECT first_account_id, second_account_id, state, requested_by, decided_by, contest_id
          FROM account_join_request WHERE first_account_id IN ($ids) OR second_account_id IN ($ids)
          ORDER BY first_account_id, second_account_id"""
        .map(rs => (rs.long(1), rs.long(2), rs.string(3), rs.long(4), rs.longOpt(5), rs.longOpt(6))).list()
  }

  def idsOf(users: User*): Seq[Long] = users.map(_.getId).sorted

  /** The account with its memberships, as a signed-in request loads it ([[Secured]]). */
  def loaded(user: User)(implicit session: DBSession): User = User.withMemberships(Seq(user)).head

  def groups(by: User, contestId: Option[Long])(implicit session: DBSession): Seq[Seq[Long]] =
    DuplicateAccounts.report(loaded(by), contestId).groups.map(_.found.ids)

  def delete(user: User): Unit =
    DB.autoCommit(implicit s => sql"UPDATE users SET deleted_at = NOW() WHERE id = ${user.getId}".update.apply())
}
