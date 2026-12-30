package testkit

import db.scalikejdbc.User
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.TestData.{createRoot, createUser, newFiles}

/** The shared fixtures take the ids the database assigns and values no other example has (testing practices §1.9a):
  * each is built twice in one example, as two examples running at once would build it, and both succeed apart.
  */
class FixtureIdsSpec extends ScopedDbSpec with RoundPhaseFixtures {

  /** The first id the database assigns in the tests (testing practices §2.1a). */
  private val FirstAssignedId = 1000000L

  "the contests" should {

    "take the ids the database assigns" in {
      val Seq(a, b) = newContests(2)
      val c = newContest()
      val ids = Seq(a, b, c).map(_.getId)
      (ids.distinct.size === 3) and (ids.min must be_>=(FirstAssignedId)) and
        (Seq(a, b, c).map(_.name).distinct.size === 3) and
        (contestDao.findById(c.getId).map(_.name) must beSome(c.name))
    }
  }

  "adminContest" should {

    "build its contests, admin, root and jurors apart each time" in {
      val one = adminContest(contests = 2, alsoAdminOf = Seq(1), root = true, jurors = Seq("K"))
      val two = adminContest(contests = 2, alsoAdminOf = Seq(1), root = true, jurors = Seq("K"))
      val emails = Seq(one, two).flatMap(ac => Seq(ac.admin, ac.root, ac.juror("K")).map(_.email))
      (emails.distinct.size === 6) and
        (one.contests.map(_.getId).intersect(two.contests.map(_.getId)) must beEmpty) and
        (one.contests.map(_.getId).min must be_>=(FirstAssignedId)) and
        (User.findById(one.admin.getId).map(_.email) must beSome(one.admin.email)) and
        (userContestDao.find(one.admin.getId, one.contests(1).getId).map(_.role) must beSome(User.ADMIN_ROLE)) and
        (userContestDao.find(one.juror("K").getId, one.contest.getId).map(_.role) must beSome(User.JURY_ROLE))
    }
  }

  "the accounts' builders" should {

    "give each account an email of its own" in {
      val contest = newContest()
      val users = Seq(createUser("Juror 1", "jury", contest.id), createUser("Juror 1", "jury", contest.id),
        verifiedRoot(), verifiedRoot(), createRoot(), createRoot()) ++
        createUsers(1, 2)(contest, s) ++ createUsers(1, 2)(contest, s)
      (users.map(_.email).distinct.size === users.size) and
        (users.head.email must beMatching("""juror1-\d+@example\.com"""))
    }
  }

  "newFiles" should {

    "insert files of page ids no other call has" in {
      val a = newFiles(3)(n => s"80-361-000$n")
      val b = newFiles(3)(n => s"80-361-000$n")
      (a.map(_.pageId).intersect(b.map(_.pageId)) must beEmpty) and
        (a.flatMap(_.monumentId) === Seq("80-361-0001", "80-361-0002", "80-361-0003")) and
        (imageDao.findByPageIds((a ++ b).map(_.pageId)).keySet === (a ++ b).map(_.pageId).toSet)
    }
  }

  "phaseContest" should {

    "build the same contest twice apart: its files, accounts, root, series, viewers and outsiders" in {
      val one = phaseContest()
      val two = phaseContest()
      def accounts(c: PhaseContest) = Seq(c.admin, c.adminJuror, c.organizer, c.root) ++ c.jurors
      val files = Seq(one, two).map(c => imageDao.findByContest(c.contest).map(_.pageId).toSet)
      (accounts(one).map(_.email).intersect(accounts(two).map(_.email)) must beEmpty) and
        (files.head.size === 8) and (files.head.intersect(files(1)) must beEmpty) and
        (files.head === (1L to 8L).map(_ + 1000L * one.id).toSet) and
        (seriesAdmin(one).email !== seriesAdmin(two).email) and {
          def signedIn(v: Viewers) = v.all.flatMap(_.user).map(_.email)
          val viewed = Seq(one, two).map(c => signedIn(viewers(c)))
          val outside = Seq(one, two).map { c =>
            val o = outsiders(c); Seq(o.otherAdmin, o.inactiveHere).map(_.email)
          }
          (viewed.head.intersect(viewed(1)) must beEmpty) and (outside.head.intersect(outside(1)) must beEmpty)
        }
    }
  }

  "an AuthzCast with a tag" should {

    "write its accounts at emails of their own, each found by its name" in {
      val Seq(a, b) = newContests(2)
      val casts = Seq(Unique.tag(), Unique.tag()).map(t => AuthzCast(contest = a.getId, other = b.getId, tag = t))
      val members = casts.map(_.create())
      val emails = members.flatMap(_.byName.values.map(_.email))
      (emails.distinct.size === emails.size) and
        (members.head.byName.keySet === Set("juror", "organizer", "admin", "other-admin", "root")) and
        (casts.head.contestOf(casts.head.email("other-admin")) === b.getId) and
        (casts.head.contestOf(casts.head.email("admin")) === a.getId)
    }
  }
}
