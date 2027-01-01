package services.series

import controllers.SeriesController
import db.scalikejdbc.{
  AccountChangeJdbc,
  CoiMembers,
  ContestJuryJdbc,
  PasswordUse,
  SeriesAdminJdbc,
  User,
  UserContestJdbc
}
import db.scalikejdbc.{AccountTokenJdbc, SeriesGrant}
import org.specs2.matcher.MatchResult
import scalikejdbc._
import services.AccountTokenService
import services.oauth.{ExternalProfile, IdentityLinker, OAuthProviders}
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

import java.lang.reflect.Modifier
import java.time.{Instant, Year}
import scala.util.Try

/** Series admins (contest series plan §3.3, §6; CY-2): who may be granted and by whom (CA19, CA22),
  * root-only re-grant and revoke, the chained revoke along `granted_by` on a three-level chain,
  * the start year (CA20: its default, the granter's bounds, root's later change), the contests a
  * grant reaches for the account rules (CA17), protection, COI, and what a join or a retirement
  * does to grants, and the database's key of one live grant per account and series (V112). Committed rows: the
  * service runs its own transactions.
  */
class SeriesAdminsSpec extends ScopedDbSpec {

  private val thisYear = Year.now().getValue

  private def root: User = TestData.createRoot()

  private def member(name: String, contest: ContestJury, role: String = "organizer", wiki: Option[String] = None)
      : User =
    TestData.createAccount(
      User(name, Unique.email(name, "example.org"), None, Set(role), Some("hash"), contest.id,
        wikiAccount = wiki))

  private def join(user: User, contest: ContestJury, role: String): Unit =
    TestData.addMembership(user.getId, contest.getId, role)

  /** A series of WLM Nepal with contests of the years given, assigned by root. */
  private def seriesWith(actor: User, years: Int*): (Long, Seq[ContestJury]) = {
    val sid =
      ContestSeries.createSeriesTx(Unique.name("Wiki Loves Monuments in Nepal"), Some("wlm"), Some("Nepal"),
        None, actor.getId).toOption.get
    val contests = years.map { y =>
      val c = TestData.insertContest("Wiki Loves Monuments", y, "Nepal")
      ContestSeries.setSeries(c.getId, Some(sid), actor.getId, None) must beRight
      c
    }
    sid -> contests
  }

  private def grantId(user: User, seriesId: Long): Long = SeriesAdminJdbc.liveGrant(user.getId, seriesId).get.id

  /** The account's unrevoked grant on the series, live or waiting for confirmation. */
  private def grantIdOf(user: User, seriesId: Long): Long =
    SeriesAdminJdbc.findBySeries(seriesId).filter(g => g.userId == user.getId && !g.revoked).map(_.id).head

  "a grant" should {

    "be one live grant per account and series in the database too (series_admin_live_grant_uidx)" in {
      val r = root
      val (sid, Seq(c)) = seriesWith(r, thisYear)
      val a = member("a", c)
      def grant() = Try(
        sql"""INSERT INTO series_admin (series_id, user_id, admin_from_year, granted_by)
              VALUES ($sid, ${a.getId}, $thisYear, ${r.getId})""".update.apply()
      )
      (grant() must beSuccessfulTry) and (grant() must beFailedTry) and {
        sql"UPDATE series_admin SET revoked_at = NOW(3) WHERE series_id = $sid AND user_id = ${a.getId}".update.apply()
        grant() must beSuccessfulTry
      }
    }

    "be root's or a series admin's of the series, to an active member, never to a non-member, deleted, root, self or existing grantee" in {
      val r = root
      val (sid, Seq(c25, c26)) = seriesWith(r, thisYear - 1, thisYear)
      val (other, Seq(o26)) = seriesWith(r, thisYear)
      val a = member("a", c26)
      val b = member("b", c25, "jury")
      val outsider = member("outsider", o26)
      val inactive = member("inactive", c26, "no")
      val deleted = member("deleted", c26)
      sql"UPDATE users SET deleted_at = NOW() WHERE id = ${deleted.getId}".update()
      val otherRoot = root
      join(otherRoot, c26, "admin")

      (SeriesAdmins.grant(r, sid, a.getId, None, None) must beRight) and
        // a series admin adds within their series (CA19), any depth (CA22)
        (SeriesAdmins.grant(a, sid, b.getId, None, None) must beRight) and
        (SeriesAdmins.grant(r, sid, outsider.getId, None, None) === Left("series.admin.refused.not.member")) and
        (SeriesAdmins.grant(r, sid, inactive.getId, None, None) === Left("series.admin.refused.not.member")) and
        (SeriesAdmins.grant(r, sid, deleted.getId, None, None) === Left("series.admin.refused.account")) and
        (SeriesAdmins.grant(r, sid, otherRoot.getId, None, None) === Left("series.admin.refused.root")) and
        (SeriesAdmins.grant(a, sid, a.getId, None, None) === Left("series.admin.refused.self")) and
        (SeriesAdmins.grant(r, sid, a.getId, None, None) === Left("series.admin.refused.existing")) and
        // a series admin of another series, or a plain member, may not
        (SeriesAdmins.grant(a, other, outsider.getId, None, None) === Left("series.admin.refused.not.admin")) and
        (SeriesAdmins.grant(inactive, sid, member("c", c26).getId, None, None) === Left(
          "series.admin.refused.not.admin")) and
        (SeriesAdmins.grant(r, 999999L, a.getId, None, None) === Left("series.not.found")) and {
          // each grant logged on the grantee, with the series in its comment
          val rows = AccountChangeJdbc.findByUser(b.getId, None, 10)
          (rows.map(_.field) === Seq(AccountChangeJdbc.SeriesAdminGranted)) and
            (rows.flatMap(_.comment) === Seq(AccountChangeJdbc.seriesComment(sid))) and
            (rows.map(_.actorId) === Seq(a.getId))
        }
    }

    "be refused in a retired series, and its grants give no access or protection" in {
      val r = root
      val (sid, Seq(c26)) = seriesWith(r, thisYear)
      val a = member("a", c26)
      val b = member("b", c26)
      SeriesAdmins.grant(r, sid, a.getId, None, None) must beRight
      ContestSeries.retireSeries(sid, r.getId, None) must beRight
      (SeriesAdmins.grant(r, sid, b.getId, None, None) === Left("series.admin.refused.retired")) and
        (SeriesAdminJdbc.liveByUser(a.getId) must beEmpty) and
        (SeriesAdminJdbc.seriesContests(a.getId) must beEmpty) and
        // a grant that may come back still protects its holder (the security review of #140, M1)
        (User.isProtectedTarget(a) must beTrue)
    }

    "come back to confirm when its series is un-retired: nothing until root confirms it, the granter first" in {
      val r = root
      val (sid, Seq(c26)) = seriesWith(r, thisYear)
      val adminA = Unique.wikiName("Admin A")
      val (a, b, c, d) = (member("a", c26, wiki = Some(adminA)), member("b", c26), member("c", c26), member("d", c26))
      SeriesAdmins.grant(r, sid, a.getId, None, None) must beRight
      SeriesAdmins.grant(a, sid, b.getId, None, None) must beRight
      SeriesAdmins.grant(r, sid, c.getId, None, None) must beRight
      TestData.removeMembership(a.getId, c26.getId)
      ContestSeries.retireSeries(sid, r.getId, None) must beRight
      ContestSeries.unretireSeries(sid, r.getId, None) must beRight
      val waiting = SeriesAdminJdbc.findBySeries(sid)
      // an unconfirmed grant is exactly as a revoked one: no reach, no protection, no COI, no adding
      (waiting.map(_.toConfirm) === Seq(true, true, true)) and
        (SeriesAdminJdbc.liveBySeries(sid) must beEmpty) and (SeriesAdminJdbc.liveForContest(
          c26.getId) must beEmpty) and
        (SeriesAdminJdbc.seriesContests(a.getId) must beEmpty) and
        (SeriesAdminJdbc.seriesAccountContests(a.getId) must beEmpty) and
        // access none, protection kept (M1)
        (User.isProtectedTarget(a) must beTrue) and
        (CoiMembers.forContest(c26.getId).get(adminA) must beNone) and
        (SeriesAdmins.grant(a, sid, d.getId, None, None) === Left("series.admin.refused.not.admin")) and
        (SeriesAdmins.grant(r, sid, a.getId, None, None) === Left("series.admin.refused.existing")) and
        // root only; b's granter a still waits: refused, nothing revived
        (SeriesAdmins.confirm(a, grantIdOf(b, sid)) === Left("series.admin.refused.root.only")) and
        (SeriesAdmins.confirm(r, grantIdOf(b, sid)) === Left("series.admin.refused.granter.unconfirmed")) and
        (SeriesAdmins.confirm(r, grantIdOf(a, sid)) must beRight) and
        (SeriesAdminJdbc.seriesAccountContests(a.getId) === Set(c26.getId)) and
        (User.isProtectedTarget(a) must beTrue) and
        (SeriesAdminJdbc.liveBySeries(sid).map(_.userId) === Seq(a.getId)) and
        (SeriesAdmins.confirm(r, grantIdOf(a, sid)) === Left("series.admin.refused.confirmed")) and
        (SeriesAdmins.confirm(r, grantIdOf(b, sid)) must beRight) and
        // an unconfirmed grant is revoked as any
        (SeriesAdmins.revoke(r, grantIdOf(c, sid), chain = false).map(_.map(_.userId)) === Right(Seq(c.getId))) and
        (SeriesAdminJdbc.liveBySeries(sid).map(_.userId).toSet === Set(a.getId, b.getId)) and
        (AccountChangeJdbc.findByUser(a.getId, None, 10).map(_.field) must contain(
          AccountChangeJdbc.SeriesAdminConfirmed))
    }

    "be granted again after root revoked it by root only" in {
      val r = root
      val (sid, Seq(c26)) = seriesWith(r, thisYear)
      val a = member("a", c26)
      val b = member("b", c26)
      SeriesAdmins.grant(r, sid, a.getId, None, None) must beRight
      SeriesAdmins.grant(a, sid, b.getId, None, None) must beRight
      SeriesAdmins.revoke(r, grantId(b, sid), chain = false) must beRight
      (SeriesAdmins.grant(a, sid, b.getId, None, None) === Left("series.admin.refused.root.revoked")) and
        (SeriesAdmins.grant(r, sid, b.getId, None, None) must beRight)
    }

    "be revoked by root only, and a series admin changes no start year" in {
      val r = root
      val (sid, Seq(c26)) = seriesWith(r, thisYear)
      val a = member("a", c26)
      val b = member("b", c26)
      SeriesAdmins.grant(r, sid, a.getId, None, None) must beRight
      SeriesAdmins.grant(a, sid, b.getId, None, None) must beRight
      (SeriesAdmins.revoke(a, grantId(b, sid), chain = false) === Left("series.admin.refused.root.only")) and
        (SeriesAdmins.setFromYear(a, grantId(b, sid), thisYear) === Left("series.admin.refused.root.only")) and
        (SeriesAdminJdbc.liveGrant(b.getId, sid) must beSome)
    }
  }

  "the chained revoke" should {

    def chain(): (User, Long, User, User, User) = {
      val r = root
      val (sid, Seq(c26)) = seriesWith(r, thisYear)
      val (a, b, c) = (member("a", c26), member("b", c26), member("c", c26))
      SeriesAdmins.grant(r, sid, a.getId, None, None) must beRight
      SeriesAdmins.grant(a, sid, b.getId, None, None) must beRight
      SeriesAdmins.grant(b, sid, c.getId, None, None) must beRight
      (r, sid, a, b, c)
    }

    "add at any depth, notify root of each addition by a series admin, and remove the whole branch from the top" in {
      val (r, sid, a, b, c) = chain()
      // root's notices hold every series' grants, the newest first: the example's series, under a limit above every
      // grant the fork holds, as other specs in flight may grant after it, in their order (two grants in one
      // millisecond: the later id first) (testing practices §2.1a)
      val notices = SeriesAdminJdbc.recentBySeriesAdmins(30, 100000).filter(_.seriesId == sid)
        .map(g => g.grantedBy -> g.userId)
      val limited = SeriesAdminJdbc.recentBySeriesAdmins(30, 1)
      val revoked = SeriesAdmins.revoke(r, grantId(a, sid), chain = true)
      (notices === Seq(b.getId -> c.getId, a.getId -> b.getId)) and (limited.size must be_<=(1)) and
        (revoked.map(_.map(_.userId).toSet) === Right(Set(a.getId, b.getId, c.getId))) and
        (SeriesAdminJdbc.liveBySeries(sid) must beEmpty) and
        (SeriesAdminJdbc.findBySeries(sid).forall(_.revokedByRoot) must beTrue)
    }

    "keep the top when the middle is revoked, with the middle's branch" in {
      val (r, sid, a, b, c) = chain()
      SeriesAdmins.revoke(r, grantId(b, sid), chain = true).map(_.map(_.userId).toSet) === Right(Set(b.getId, c.getId))
      SeriesAdminJdbc.liveBySeries(sid).map(_.userId) === Seq(a.getId)
    }

    "keep the rest when revoking one without the chain, and still reach a branch whose middle went first" in {
      val (r, sid, a, b, c) = chain()
      SeriesAdmins.revoke(r, grantId(b, sid), chain = false).map(_.map(_.userId)) must beRight(Seq(b.getId))
      SeriesAdminJdbc.liveBySeries(sid).map(_.userId).toSet === Set(a.getId, c.getId)
      SeriesAdmins.revoke(r, grantId(a, sid), chain = true).map(_.map(_.userId).toSet) === Right(Set(a.getId, c.getId))
      SeriesAdminJdbc.liveBySeries(sid) must beEmpty
    }
  }

  "the start year" should {

    "default to the earliest real Admin year in the series, capped at last year; else last year" in {
      val r = root
      val (sid, Seq(c20, c22, c24, cNow)) = seriesWith(r, 2020, 2022, 2024, thisYear)
      val a = member("a", cNow)
      join(a, c22, "admin")
      join(a, c24, "admin")
      join(a, c20, "organizer") // Organizer rows don't count
      val recent = member("recent", cNow, "admin")
      val none = member("none", cNow)
      val retiredAdmin = member("retired", cNow)
      join(retiredAdmin, c20, "admin")
      ContestSeries.retireContest(c20.getId, r.getId, None) must beRight
      (SeriesAdminJdbc.defaultFromYear(a.getId, sid, thisYear) === 2022) and
        (SeriesAdminJdbc.defaultFromYear(recent.getId, sid, thisYear) === thisYear - 1) and
        (SeriesAdminJdbc.defaultFromYear(none.getId, sid, thisYear) === thisYear - 1) and
        (SeriesAdminJdbc.defaultFromYear(retiredAdmin.getId, sid, thisYear) === thisYear - 1)
    }

    "keep a series admin's grantee within their own start year and next year, the default raised; root any year" in {
      val r = root
      val (sid, Seq(c20, cNow)) = seriesWith(r, 2020, thisYear)
      val a = member("a", cNow)
      val b = member("b", cNow)
      join(b, c20, "admin")
      SeriesAdmins.grant(r, sid, a.getId, Some(thisYear), None) must beRight
      (SeriesAdmins.defaultYear(a, sid, b.getId, thisYear) === thisYear) and
        (SeriesAdmins.grant(a, sid, b.getId, Some(thisYear - 1), None) === Left("series.admin.refused.year")) and
        (SeriesAdmins.grant(a, sid, b.getId, Some(thisYear + 2), None) === Left("series.admin.refused.year")) and
        (SeriesAdmins.grant(a, sid, b.getId, None, None).map(_.fromYear) must beRight(thisYear)) and {
          SeriesAdmins.revoke(r, grantId(b, sid), chain = false) must beRight
          SeriesAdmins.grant(r, sid, b.getId, Some(2000), None).map(_.fromYear) must beRight(2000)
        }
    }

    "be changed by root only, logged with old and new values, and change the reach at once" in {
      val r = root
      val (sid, Seq(c20, cNow)) = seriesWith(r, 2020, thisYear)
      val a = member("a", cNow)
      SeriesAdmins.grant(r, sid, a.getId, None, None) must beRight
      val before = SeriesAdminJdbc.seriesAccountContests(a.getId)
      SeriesAdmins.setFromYear(r, grantId(a, sid), 2020) must beRight
      val row = AccountChangeJdbc.findByUser(a.getId, None, 10).find(_.field == AccountChangeJdbc.SeriesAdminFromYear)
      (before === Set(cNow.getId)) and
        (SeriesAdminJdbc.seriesAccountContests(a.getId) === Set(c20.getId, cNow.getId)) and
        (row.map(r => (r.oldValue, r.newValue)) must beSome((Some((thisYear - 1).toString), Some("2020"))))
    }
  }

  "the contests a grant reaches (seriesAccountContests)" should {

    "be the series' live contests from the start year on, before the grant too, and none below it, retired, revoked or as a juror" in {
      val r = root
      val (sid, Seq(c19, cLast, cNow)) = seriesWith(r, 2019, thisYear - 1, thisYear)
      val (_, Seq(elsewhere)) = seriesWith(r, thisYear)
      val a = member("a", cNow)
      SeriesAdmins.grant(r, sid, a.getId, None, None) must beRight
      join(a, elsewhere, "organizer")
      val reach1 = SeriesAdminJdbc.seriesAccountContests(a.getId)
      val roles1 = SeriesAdminJdbc.seriesContests(a.getId).map(sc => sc.contestId -> sc.role).toMap
      // a real Juror row: the series doesn't apply there (CA7)
      join(a, cLast, "jury")
      val reach2 = SeriesAdminJdbc.seriesAccountContests(a.getId)
      ContestSeries.retireContest(cNow.getId, r.getId, None) must beRight
      val reach3 = SeriesAdminJdbc.seriesAccountContests(a.getId)
      ContestSeries.unretireContest(cNow.getId, r.getId, None) must beRight
      SeriesAdmins.revoke(r, grantId(a, sid), chain = false) must beRight
      (reach1 === Set(cLast.getId, cNow.getId)) and
        (roles1 === Map(c19.getId -> "organizer", cLast.getId -> "admin", cNow.getId -> "admin")) and
        (reach2 === Set(cNow.getId)) and (reach3 must beEmpty) and
        (SeriesAdminJdbc.seriesAccountContests(a.getId) must beEmpty)
    }
  }

  "protection and COI" should {

    "protect a live grantee, root's only, and count it for COI in the series' contests, not of a retired series" in {
      val r = root
      val (sid, Seq(c26)) = seriesWith(r, thisYear)
      val (_, Seq(other)) = seriesWith(r, thisYear)
      val seriesAdminA = Unique.wikiName("Series Admin A")
      val a = member("a", other, wiki = Some(seriesAdminA))
      join(a, c26, "organizer")
      SeriesAdmins.grant(r, sid, a.getId, None, None) must beRight
      TestData.removeMembership(a.getId, c26.getId) // no real row in the contest any more
      val coi = CoiMembers.forContest(c26.getId)
      val protectedNow = User.isProtectedTarget(a)
      ContestSeries.retireSeries(sid, r.getId, None) must beRight
      (coi.get(seriesAdminA).map(_.role) must beSome(CoiMembers.SeriesAdminRole)) and
        (protectedNow must beTrue) and
        (CoiMembers.forContest(c26.getId).get(seriesAdminA) must beNone) and
        (User.isProtectedTarget(a) must beTrue) and {
          SeriesAdmins.revoke(r, grantIdOf(a, sid), chain = false) must beRight
          User.isProtectedTarget(a) must beFalse
        }
    }
  }

  /** SeriesAdminJdbc's readers of live grants: access (not revoked, not waiting for root's confirmation, its series
    * live, its account not deleted).
    */
  private val LiveReaders = Set("liveBySeries", "liveInSeries", "liveByUser", "liveGrant", "seriesContests",
    "seriesAccountContests", "liveForContest", "holdsLiveGrant")

  /** SeriesAdminJdbc's readers of held grants: protection (every unrevoked grant). */
  private val HeldReaders = Set("hasHeldGrant", "withHeldGrant", "holdsGrantOnContest")

  /** SeriesAdminJdbc's other public methods, each with why it reads neither live nor held grants alone. A new
    * public method is classed here: a reader that gives access or protection joins the lists above and the example
    * that runs them.
    */
  private val NeitherReader: Map[String, String] = Map(
    "CommentMaxLength" -> "a constant",
    "liveGrantCondition" -> "the live readers' condition itself (SQL; SeriesReachGuardSpec: CoiMembers' too)",
    "heldGrantCondition" -> "the held readers' condition itself (SQL; AccountJoinRequestJdbc's too)",
    "findById" -> "one grant by id in any state: the writes' and root's lookup of the grant they act on",
    "findBySeries" -> "every grant of the series, revoked ones too: root's view of the series",
    "unrevoked" -> "the key's row, live or not, locked: a grant's write checks no second is added beside it",
    "lastRevokedByRoot" -> "the revoked history: whether only root may grant again (CA19)",
    "recentBySeries" -> "root's view of the grants added in the last hours, revoked ones too (CA22): display only",
    "recentBySeriesAdmins" -> "root's notices of the grants series admins added (CA19): display only",
    "create" -> "a write",
    "revoke" -> "a write",
    "markToConfirm" -> "a write (the series un-retired)",
    "confirm" -> "a write (root's confirmation)",
    "setFromYear" -> "a write",
    "chainOf" -> "the chained revoke's walk through revoked grants too (CA22), locked: a write's read",
    "defaultFromYear" -> "reads user_contest, not grants",
    "accountChangedWhileWaiting" -> "root's confirmation's check of a waiting grant's account (M1)",
    "revokeLinksIn" -> "a write, on account_token",
    "moveRevokedTo" -> "a write (a join)",
    "unrevokedOf" -> "a join's locked read of the account's unrevoked grants, live or not, to move them",
    "moveTo" -> "a write (a join)",
    "regrantedBy" -> "a write (a join)"
  )

  /** SeriesAdminJdbc's readers: access reads live grants only (not revoked, not waiting for root's confirmation,
    * its series live, its account not deleted); protection reads every unrevoked grant, a waiting one and one of
    * a retired series too (the security review of #140, M1).
    */
  "SeriesAdminJdbc's readers" should {

    "give access by a live grant only, and protection by every unrevoked one, waiting or of a retired series" in {
      val r = root
      val (sid, Seq(c)) = seriesWith(r, thisYear)
      val (retiredSid, Seq(rc)) = seriesWith(r, thisYear)
      val (waiting, live, revoked, deleted) = (member("waiting", c), member("live", c), member("revoked", c),
        member("deleted", c))
      val inRetired = member("inRetired", rc)
      join(live, rc, "organizer")
      // waiting: granted, then its series retired and un-retired (root has not confirmed it)
      SeriesAdmins.grant(r, sid, waiting.getId, None, None) must beRight
      ContestSeries.retireSeries(sid, r.getId, None) must beRight
      ContestSeries.unretireSeries(sid, r.getId, None) must beRight
      Seq(live, revoked, deleted).foreach(u => SeriesAdmins.grant(r, sid, u.getId, None, None) must beRight)
      SeriesAdmins.revoke(r, grantId(revoked, sid), chain = false) must beRight
      sql"UPDATE users SET deleted_at = NOW() WHERE id = ${deleted.getId}".update()
      Seq(live, inRetired).foreach(u => SeriesAdmins.grant(r, retiredSid, u.getId, None, None) must beRight)
      ContestSeries.retireSeries(retiredSid, r.getId, None) must beRight

      val liveGrant = SeriesAdminJdbc.findBySeries(sid).filter(_.userId == live.getId).map(_.id)
      val others = Seq(waiting, revoked, deleted, inRetired)
      def none[T](read: User => Iterable[T]): MatchResult[Any] =
        forall(others)(u => (u.fullname -> read(u).toSeq) === (u.fullname -> Nil))
      // access: the live grant alone, whatever the reader (each of LiveReaders, by name)
      val access: Map[String, MatchResult[Any]] = Map(
        "liveBySeries" -> ((SeriesAdminJdbc.liveBySeries(sid).map(_.id) === liveGrant) and
          (SeriesAdminJdbc.liveBySeries(retiredSid) must beEmpty)),
        "liveInSeries" -> (SeriesAdminJdbc.liveInSeries(Seq(sid, retiredSid)).map(_.id) === liveGrant),
        "liveByUser" -> ((SeriesAdminJdbc.liveByUser(live.getId).map(_.id) === liveGrant) and
          none(u => SeriesAdminJdbc.liveByUser(u.getId))),
        "liveGrant" -> ((SeriesAdminJdbc.liveGrant(live.getId, sid).map(_.id).toSeq === liveGrant) and
          none(u => SeriesAdminJdbc.liveGrant(u.getId, sid))),
        "seriesContests" -> ((SeriesAdminJdbc.seriesContests(live.getId).map(_.contestId) === Seq(c.getId)) and
          none(u => SeriesAdminJdbc.seriesContests(u.getId))),
        "seriesAccountContests" -> ((SeriesAdminJdbc.seriesAccountContests(live.getId) === Set(c.getId)) and
          none(u => SeriesAdminJdbc.seriesAccountContests(u.getId))),
        "liveForContest" -> ((SeriesAdminJdbc.liveForContest(c.getId).map(_.id) === liveGrant) and
          (SeriesAdminJdbc.liveForContest(rc.getId) must beEmpty)),
        // a condition for a query of accounts, which leaves the deleted ones out itself
        "holdsLiveGrant" -> (sql"""SELECT u.id FROM users u WHERE u.id IN (${(live +: others).map(_.getId)})
            AND u.deleted_at IS NULL AND ${SeriesAdminJdbc.holdsLiveGrant(sqls"u.id")}""".map(
          _.long(1)).list() === Seq(live.getId))
      )
      // protection: every unrevoked grant, the waiting one, those of the retired series and the deleted account's
      // too (the held condition reads revoked_at alone), not the revoked one
      val held = Seq(live, waiting, revoked, deleted, inRetired)
      val protection: Map[String, MatchResult[Any]] = Map(
        "hasHeldGrant" -> (held.map(u => u.fullname -> SeriesAdminJdbc.hasHeldGrant(u.getId)) ===
          Seq("live" -> true, "waiting" -> true, "revoked" -> false, "deleted" -> true, "inRetired" -> true)),
        "withHeldGrant" -> (SeriesAdminJdbc.withHeldGrant(held.map(_.getId)) ===
          Set(live.getId, waiting.getId, deleted.getId, inRetired.getId)),
        "holdsGrantOnContest" -> (Seq(waiting -> c, revoked -> c, deleted -> c, live -> rc, waiting -> rc).map {
          case (u, k) => u.fullname -> SeriesAdminJdbc.holdsGrantOnContest(u.getId, k.getId)
        } === Seq("waiting" -> true, "revoked" -> false, "deleted" -> true, "live" -> true, "waiting" -> false))
      )
      (liveGrant must haveSize(1)) and
        // the readers run here are exactly the classed ones (the next example classes every public method)
        (access.keySet === LiveReaders) and (protection.keySet === HeldReaders) and
        forall(access.toSeq ++ protection.toSeq) { case (reader, result) => result.updateMessage(reader + ": " + _) }
    }

    "class every public method of SeriesAdminJdbc as a live reader, a held reader or neither (with why)" in {
      val declared = SeriesAdminJdbc.getClass.getDeclaredMethods.toSeq
        .filter(m => Modifier.isPublic(m.getModifiers) && !m.isSynthetic && !m.isBridge && !m.getName.contains("$"))
        .map(_.getName).toSet
      val classed = LiveReaders.toSeq ++ HeldReaders.toSeq ++ NeitherReader.keys.toSeq
      (declared must contain(allOf("liveByUser", "hasHeldGrant", "create"))) and
        (classed.diff(classed.distinct) aka "classed twice" must beEmpty) and
        ((declared -- classed) aka "public methods not classed here" must beEmpty) and
        ((classed.toSet -- declared) aka "classed methods that are gone" must beEmpty)
    }
  }

  "the security review of #140" should {

    "refuse root's confirmation once the account changed while its grant waited (M1)" in {
      val r = root
      val (sid, Seq(c26)) = seriesWith(r, thisYear)
      val a = member("a", c26)
      SeriesAdmins.grant(r, sid, a.getId, None, None) must beRight
      ContestSeries.retireSeries(sid, r.getId, None) must beRight
      AccountChangeJdbc.create(a.getId, r.getId, None, AccountChangeJdbc.Email, Some(Unique.email("old", "example.org")),
        Some(Unique.email("new", "example.org")))
      ContestSeries.unretireSeries(sid, r.getId, None) must beRight
      (SeriesAdmins.confirm(r, grantIdOf(a, sid)) === Left("series.admin.refused.account.changed")) and
        (SeriesAdminJdbc.liveBySeries(sid) must beEmpty)
    }

    "refuse root's confirmation once a shared link made before the wait set the password during it (M1)" in {
      // a shared link's use leaves email_verified_at empty, and its creation's entry is older than the
      // wait: only the use's own "Password set" entry, by the account (AccountChangeLog.linkUsed), shows it
      val r = root
      val (sid, Seq(c26)) = seriesWith(r, thisYear)
      val a = member("a", c26)
      SeriesAdmins.grant(r, sid, a.getId, None, None) must beRight
      val (_, token) = TestData.createLink(a.getId, AccountTokenJdbc.PasswordReset,
        a.email, c26.id, createdBy = r.id, shared = true)
      ContestSeries.retireSeries(sid, r.getId, None) must beRight
      ContestSeries.unretireSeries(sid, r.getId, None) must beRight // the grant waits
      val before = SeriesAdminJdbc.accountChangedWhileWaiting(grantIdOf(a, sid))
      val accepted = AccountTokenService.acceptPasswordLink(token, "new-hash", passwords = PasswordUse.On)
      (before must beFalse) and (accepted must beRight) and
        (AccountChangeJdbc.findByUser(a.getId, None, 10).filter(_.field == AccountChangeJdbc.Password)
          .map(e => (e.actorId, e.newValue)) === Seq(
          (a.getId, Some(AccountTokenJdbc.PasswordReset)))) and
        (SeriesAdmins.confirm(r, grantIdOf(a, sid)) === Left("series.admin.refused.account.changed")) and
        (SeriesAdminJdbc.liveBySeries(sid) must beEmpty)
    }

    "refuse it too once such a link was accepted with an identity the account had before the wait" in {
      // neither the email's verification nor the identity's created_at shows the acceptance: only its entry
      val r = root
      val (sid, Seq(c26)) = seriesWith(r, thisYear)
      val a = member("a", c26)
      val profile = ExternalProfile(OAuthProviders.Google, s"g${Unique.tag()}")
      IdentityLinker.link(a.getId, profile) must beRight
      SeriesAdmins.grant(r, sid, a.getId, None, None) must beRight
      val (_, token) = TestData.createLink(a.getId, AccountTokenJdbc.PasswordReset,
        a.email, c26.id, createdBy = r.id, shared = true)
      ContestSeries.retireSeries(sid, r.getId, None) must beRight
      ContestSeries.unretireSeries(sid, r.getId, None) must beRight // the grant waits
      SeriesAdminJdbc.accountChangedWhileWaiting(grantIdOf(a, sid)) must beFalse

      AccountTokenService.acceptLinkByProvider(AccountTokenService.hash(token), wikimediaSignIn = false)((u, s) =>
        IdentityLinker.linkAccepted(u.getId, profile)(s)) must beRight
      SeriesAdminJdbc.accountChangedWhileWaiting(grantIdOf(a, sid)) must beTrue
      SeriesAdmins.confirm(r, grantIdOf(a, sid)) === Left("series.admin.refused.account.changed")
      SeriesAdminJdbc.liveBySeries(sid) must beEmpty
    }

    "revoke, not move, a joined account's grant that waits or whose series is retired (M1)" in {
      val r = root
      val (sid, Seq(c26)) = seriesWith(r, thisYear)
      val (t, Seq(d26)) = seriesWith(r, thisYear)
      val kept = member("kept", c26)
      val joined = member("joined", c26)
      join(joined, d26, "organizer")
      SeriesAdmins.grant(r, sid, joined.getId, None, None) must beRight
      SeriesAdmins.grant(r, t, joined.getId, None, None) must beRight
      ContestSeries.retireSeries(sid, r.getId, None) must beRight
      ContestSeries.unretireSeries(sid, r.getId, None) must beRight // sid's grant waits
      ContestSeries.retireSeries(t, r.getId, None) must beRight // t retired
      val (moved, revoked) = DB.localTx(implicit s => SeriesAdmins.onJoin(r, kept.getId, joined.getId))
      ((moved, revoked) === ((0, 2))) and
        (SeriesAdminJdbc.findBySeries(sid).filter(g => g.userId == kept.getId && !g.revoked) must beEmpty) and
        (SeriesAdminJdbc.findBySeries(t).filter(g => g.userId == kept.getId && !g.revoked) must beEmpty)
    }

    "keep root's revocation across a join: only root grants the kept account again (L3)" in {
      val r = root
      val (sid, Seq(c26)) = seriesWith(r, thisYear)
      val (a, x, k) = (member("a", c26), member("x", c26), member("k", c26))
      SeriesAdmins.grant(r, sid, a.getId, None, None) must beRight
      SeriesAdmins.grant(r, sid, x.getId, None, None) must beRight
      SeriesAdmins.revoke(r, grantIdOf(x, sid), chain = false) must beRight
      DB.localTx(implicit s => SeriesAdmins.onJoin(r, k.getId, x.getId))
      (SeriesAdmins.grant(a, sid, k.getId, None, None) === Left("series.admin.refused.root.revoked")) and
        (SeriesAdmins.grant(r, sid, k.getId, None, None) must beRight)
    }

    "refuse a series admin granting a protected account; root may (L4)" in {
      val r = root
      val (sid, Seq(c26)) = seriesWith(r, thisYear)
      val (t, Seq(d26)) = seriesWith(r, thisYear)
      val a = member("a", c26)
      val other = member("other", d26)
      join(other, c26, "jury")
      SeriesAdmins.grant(r, sid, a.getId, None, None) must beRight
      SeriesAdmins.grant(r, t, other.getId, None, None) must beRight
      (SeriesAdmins.grant(a, sid, other.getId, None, None) === Left("series.admin.refused.protected")) and
        (SeriesAdmins.grant(r, sid, other.getId, None, None) must beRight)
    }

    "list as candidates only members of the contests the granter reaches, never protected accounts (L5)" in {
      val r = root
      val (sid, Seq(c19, cLast, cNow)) = seriesWith(r, 2019, thisYear - 1, thisYear)
      val (t, Seq(d26)) = seriesWith(r, thisYear)
      val a = member("a", cNow)
      val old = member("old", c19)
      val inJuryContest = member("inJury", cLast)
      val reached = member("reached", cNow)
      val otherAdmin = member("otherAdmin", d26)
      join(otherAdmin, cNow, "organizer")
      SeriesAdmins.grant(r, sid, a.getId, Some(thisYear - 1), None) must beRight
      SeriesAdmins.grant(r, t, otherAdmin.getId, None, None) must beRight
      join(a, cLast, "jury") // CA7: cLast is out of a's reach
      (SeriesAdmins.candidates(a, sid).map(_.getId).toSet === Set(reached.getId)) and
        (SeriesAdmins.grant(a, sid, old.getId, None, None) === Left("series.admin.refused.not.member")) and
        (SeriesAdmins.grant(a, sid, inJuryContest.getId, None, None) === Left("series.admin.refused.not.member")) and
        (SeriesAdmins.candidates(r, sid).map(_.getId).toSet === Set(old.getId, inJuryContest.getId, reached.getId))
    }

    "show every grant once in root's tree, a granted_by cycle's too (L1)" in {
      def g(id: Long, user: Long, by: Long) =
        SeriesGrant(id, 1L, user, 2025, by, Instant.EPOCH, None, None, revokedByRoot = false,
          None)
      // A (user 10, by root 1) added B (11), B added C (12); a join of A into C left B and C adding each other
      val tree = SeriesController.grantTree(Seq(g(1, 11, 12), g(2, 12, 11), g(3, 13, 1)))
      (tree.map(_._1.id).sorted === Seq(1L, 2L, 3L)) and (tree.count(_._2 == 0) === 2)
    }
  }

  "a join and a retirement" should {

    "move the joined account's grant with its start year, revoke a clashing one, and revoke a retired account's" in {
      val r = root
      val (sid, Seq(c20, cNow)) = seriesWith(r, 2020, thisYear)
      val (s2, Seq(d26)) = seriesWith(r, thisYear)
      val kept = member("kept", cNow)
      val joined = member("joined", cNow)
      join(joined, d26, "organizer")
      join(kept, d26, "organizer")
      val c = member("c", cNow)
      SeriesAdmins.grant(r, sid, joined.getId, Some(2020), None) must beRight
      SeriesAdmins.grant(r, s2, joined.getId, None, None) must beRight
      SeriesAdmins.grant(r, s2, kept.getId, None, None) must beRight
      SeriesAdmins.grant(joined, sid, c.getId, Some(2020), None) must beRight
      val (moved, clashed) = DB.localTx(implicit s => SeriesAdmins.onJoin(r, kept.getId, joined.getId))
      val keptGrants = SeriesAdminJdbc.liveByUser(kept.getId).map(g => g.seriesId -> g.adminFromYear).toMap
      // the grants the joined account added follow it: the chained revoke from the kept one reaches them
      val chained = SeriesAdmins.revoke(r, grantId(kept, sid), chain = true).map(_.map(_.userId).toSet)
      val retiredCount = DB.localTx(implicit s => SeriesAdmins.onRetire(r, kept.getId))
      ((moved, clashed) === (1, 1)) and
        (keptGrants === Map(sid -> 2020, s2 -> (thisYear - 1))) and
        (SeriesAdminJdbc.liveByUser(joined.getId) must beEmpty) and
        (chained === Right(Set(kept.getId, c.getId))) and
        (retiredCount === 1) and (SeriesAdminJdbc.liveByUser(kept.getId) must beEmpty) and
        (c20.getId must be_>(0L))
    }
  }
}
