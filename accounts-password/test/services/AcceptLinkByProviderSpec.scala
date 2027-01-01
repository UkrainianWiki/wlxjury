package services

import db.scalikejdbc.PasswordUse
import db.scalikejdbc.{
  AccountChangeJdbc,
  AccountJoinJdbc,
  AccountToken,
  AccountTokenJdbc,
  ApiTokenJdbc,
  User,
  UserContestJdbc,
  UserIdentityJdbc
}
import org.specs2.matcher.MatchResult
import scalikejdbc._
import services.oauth.{ExternalProfile, IdentityLinker, LinkError, OAuthProviders}
import testkit.{LogCapture, PasswordSignIns, ScopedDbSpec, TestData, TestPasswords, Unique}
import ua.org.wikimedia.wlx.jury.ContestJury

import java.time.ZonedDateTime

/** Accepting an invitation or a password link with a Google or Wikimedia identity
  * ([[AccountTokenService.acceptLinkByProvider]] with [[IdentityLinker.linkAccepted]]): what the link proves, whose
  * identity it may be, and that a refusal changes nothing.
  */
class AcceptLinkByProviderSpec extends ScopedDbSpec {

  private type Accepted = Either[Either[AccountTokenService.Refusal, LinkError], (AccountToken, User)]

  private def accept(token: String, profile: ExternalProfile): Accepted =
    AccountTokenService.acceptLinkByProvider(AccountTokenService.hash(token), wikimediaSignIn = true)((u, s) =>
      IdentityLinker.linkAccepted(u.getId, profile)(s))

  /** An account with the password [[TestPasswords.Secret]], its email and wiki account verified if `verified`. */
  private def account(verified: Boolean = false): User = {
    val at = if (verified) Some(ZonedDateTime.now) else None
    val created = TestData.createAccount(User("name", Unique.email("person"), password = Some(TestPasswords.secretHash),
      wikiAccount = Some(Unique.wikiName("Person")), emailVerifiedAt = at))
    if (verified) created.wikiAccount.foreach(User.verifyWikiAccount(created.getId, _))
    stored(created)
  }

  private def stored(user: User): User = User.findById(user.getId).get

  /** An identity whose address is nobody's account's. */
  private def google(): ExternalProfile =
    ExternalProfile(OAuthProviders.Google, s"g${Unique.tag()}", Some(Unique.email("other")), true,
      hostedDomain = Some("example.com"))

  private def invite(user: User, contest: ContestJury, shared: Boolean = false, by: User = TestData.createRoot())
      : (Long, String) =
    TestData.createLink(user.getId, AccountTokenJdbc.Invitation, user.emailLo, contest.id, Some("jury"), by.id,
      shared = shared)

  private def passwordLink(user: User): (Long, String) =
    TestData.createLink(user.getId, AccountTokenJdbc.PasswordReset, user.emailLo,
      createdBy = TestData.createRoot().id)

  private def live(linkId: Long): Boolean = AccountTokenJdbc.find(linkId).exists(_.live)

  private def role(user: User, contest: ContestJury): Option[String] =
    UserContestJdbc.find(user.getId, contest.getId).map(_.role)

  private def linkedTo(profile: ExternalProfile): Option[Long] =
    UserIdentityJdbc.find(profile.provider, profile.subject).map(_.userId)

  /** The account's change log: who, in which contest, what, its new value and whether the link was mailed. */
  private def changes(user: User): Seq[(Long, Option[Long], String, Option[String], Option[Boolean])] =
    AccountChangeJdbc.findByUser(user.getId, None, 100).map { c =>
      (c.oldValue, c.comment) === ((None, None))
      (c.actorId, c.contestId, c.field, c.newValue, c.mailSent)
    }

  private def neverLinked(profile: ExternalProfile): MatchResult[Any] =
    UserIdentityJdbc.findAny(profile.provider, profile.subject) must beNone

  "a link accepted with a provider's identity" should {

    "prove the invited address if mailed, whatever the identity's address is, and clear the password" in {
      val contest = newContest()
      val user = account()
      sql"UPDATE users SET email_set_by_admin_at = NOW(3) WHERE id = ${user.getId}".update.apply()
      val (linkId, token) = invite(user, contest)
      val profile = google()

      val accepted = accept(token, profile)
      accepted.map { case (link, u) => link.id -> u } === Right(linkId -> stored(user))
      val now = stored(user)
      now.emailVerified must beTrue
      now.email === user.email // the link's address, not the identity's
      now.password must beNone
      User.emailSetByAdmin(user.getId) must beFalse
      linkedTo(profile) === user.id
      role(user, contest) === Some("jury")
      AccountTokenJdbc.find(linkId).flatMap(_.usedAt) must beSome
    }

    "prove no address if shared: a verified email and wiki account become unverified" in {
      val contest = newContest()
      val user = account(verified = true)
      (user.emailVerified, user.wikiAccountVerified) === ((true, true))
      val (_, token) = invite(user, contest, shared = true)
      val profile = google()

      accept(token, profile) must beRight
      val now = stored(user)
      now.emailVerified must beFalse
      now.wikiAccountVerified must beFalse
      now.password must beNone
      now.authVersion === user.authVersion + 1
      now.mayTakeAccessRole must beTrue
      linkedTo(profile) === user.id
      role(user, contest) === Some("jury")
    }

    "end the old password, the sessions and the API tokens (a password link)" in {
      val user = account(verified = true)
      TestData.createApiToken(user.getId, "cli", Some(90))
      val (_, token) = passwordLink(user)
      PasswordSignIns.login(user.email, TestPasswords.Secret, PasswordUse.On).flatMap(_.id) === user.id

      accept(token, google()) must beRight
      val now = stored(user)
      now.password must beNone
      PasswordSignIns.login(user.email, TestPasswords.Secret, PasswordUse.On) must beNone
      now.authVersion === user.authVersion + 1
      ApiTokenJdbc.findByUser(user.getId).map(_.revoked) === Seq(true)
    }

    "link the account's own identity again, linked or unlinked before" in {
      val user = account()
      val profile = google()
      IdentityLinker.link(user.getId, profile) must beRight

      accept(passwordLink(user)._2, profile) must beRight
      linkedTo(profile) === user.id

      UserIdentityJdbc.deleteByUser(user.getId) === 1
      linkedTo(profile) must beNone
      accept(passwordLink(user)._2, profile) must beRight
      linkedTo(profile) === user.id
    }
  }

  "the account change log" should {

    "have the acceptance, by the account itself: the link's kind, by a provider, and whether it was mailed" in {
      val contest = newContest()
      def field = AccountChangeJdbc.Password

      val invited = account()
      accept(invite(invited, contest)._2, google()) must beRight
      changes(invited) === Seq((invited.getId, contest.id, field, Some("invitation_by_provider"), Some(true)))

      val shared = account()
      accept(invite(shared, contest, shared = true)._2, google()) must beRight
      changes(shared) === Seq((shared.getId, contest.id, field, Some("invitation_by_provider"), Some(false)))

      // root's mailed reset is of no contest
      val reset = account()
      accept(passwordLink(reset)._2, google()) must beRight
      changes(reset) === Seq((reset.getId, None, field, Some("password_reset_by_provider"), Some(true)))
    }
  }

  /** `profile`, another account's, accepts nothing: the account, its own identity, its API token, the link and the
    * role it would give stay as they were.
    */
  private def refusedForAnother(profile: ExternalProfile): MatchResult[Any] = {
    val contest = newContest()
    val user = account(verified = true)
    val own = google()
    IdentityLinker.link(user.getId, own) must beRight
    TestData.createApiToken(user.getId, "cli", Some(90))
    val (linkId, token) = invite(user, contest)
    val before = stored(user)

    accept(token, profile) === Left(Right(LinkError.LinkedToOther))
    live(linkId) must beTrue
    stored(user) === before
    linkedTo(own) === user.id
    ApiTokenJdbc.findByUser(user.getId).map(_.revoked) === Seq(false)
    role(user, contest) must beNone
    changes(user) must beEmpty
  }

  "an identity of another account" should {

    "be refused, the link unused and the account unchanged" in {
      val other = account()
      val profile = google()
      IdentityLinker.link(other.getId, profile) must beRight

      refusedForAnother(profile)
      linkedTo(profile) === other.id
    }

    "be refused the same once unlinked: its tombstone still names the other account" in {
      val other = account()
      val profile = google()
      IdentityLinker.link(other.getId, profile) must beRight
      UserIdentityJdbc.deleteByUser(other.getId) === 1

      refusedForAnother(profile)
      UserIdentityJdbc.findAny(profile.provider, profile.subject).map { case (i, unlinked) => i.userId -> unlinked } ===
        Some(other.getId -> true)
    }
  }

  /** The link is refused for `reason`, the account unchanged and the identity linked to nobody. */
  private def refused(user: User, token: String, reason: AccountTokenService.Refusal): MatchResult[Any] = {
    val before = stored(user)
    val profile = google()
    accept(token, profile) === Left(Left(reason))
    stored(user) === before
    neverLinked(profile)
  }

  "a refused link" should {

    "be a used, a revoked or an expired one" in {
      val user = account()
      val (used, usedToken) = passwordLink(user)
      AccountTokenJdbc.markUsed(used) must beTrue
      refused(user, usedToken, AccountTokenService.NotLive)

      val (_, revokedToken) = passwordLink(user)
      AccountTokenJdbc.revokeUnused(user.getId, AccountTokenJdbc.SetsPassword) === 1
      refused(user, revokedToken, AccountTokenService.NotLive)

      val (expired, expiredToken) = passwordLink(user)
      sql"UPDATE account_token SET expires_at = NOW(3) - INTERVAL 1 SECOND WHERE id = $expired".update.apply()
      refused(user, expiredToken, AccountTokenService.NotLive)
    }

    "be one of another purpose, which stays live" in {
      val user = account()
      val (linkId, token) = TestData.createLink(user.getId, AccountTokenJdbc.EmailChange, user.emailLo)
      refused(user, token, AccountTokenService.WrongPurpose)
      live(linkId) must beTrue
    }

    "be an unknown one" in {
      val profile = google()
      accept(AccountTokenService.generate(), profile) === Left(Left(AccountTokenService.Unknown))
      neverLinked(profile)
    }

    "be one of an account an account join holds" in {
      val contest = newContest()
      val user = account()
      val kept = account()
      val (linkId, token) = passwordLink(user)
      sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state)
            VALUES (${AccountJoinJdbc.Kind}, ${contest.getId}, 'user', ${kept.getId}, ${"join-test" + Unique.tag()},
              'running', ${s"""{"joinedId": ${user.getId}}"""}, '{}')""".update.apply()

      refused(user, token, AccountTokenService.InJoin)
      live(linkId) must beTrue
    }

    "be a shared one whose creator is no longer an admin" in {
      val contest = newContest()
      val user = account()
      val admin = account()
      TestData.setMembership(admin.getId, contest.getId, User.ADMIN_ROLE)
      val (linkId, token) = invite(user, contest, shared = true, by = admin)
      // refused for the creator's role alone: good while they are an admin
      AccountTokenService.check(token, AccountTokenJdbc.SetsPassword, wikimediaSignIn = true) must beRight

      TestData.setMembership(admin.getId, contest.getId, "jury")
      refused(user, token, AccountTokenService.CreatorNotAllowed)
      live(linkId) must beTrue
      role(user, contest) must beNone
    }

    "be a shared one of an account without an email, where Wikimedia sign-in is offered" in {
      val contest = newContest()
      val user = TestData.createAccount(User("name", "", wikiAccount = Some(Unique.wikiName("Person"))))
      val (linkId, token) = invite(user, contest, shared = true)

      refused(user, token, AccountTokenService.SignsInWithWikimedia)
      live(linkId) must beTrue
    }

    "be one accepted before, with another identity" in {
      val user = account()
      val (_, token) = passwordLink(user)
      val first = google()
      accept(token, first) must beRight

      refused(user, token, AccountTokenService.NotLive)
      UserIdentityJdbc.findByUser(user.getId).map(_.subject) === Seq(first.subject)
    }
  }

  "the log" should {

    "name the link and the account by id, never the link's value or hash, and one line an outcome" in {
      val user = account()
      val (linkId, token) = passwordLink(user)
      def linesOf(profile: ExternalProfile): Seq[String] =
        LogCapture.onThread.lines("security.account")(accept(token, profile))._2

      val lines = Seq(linesOf(google()), linesOf(google()))
      lines.map(_.size) === Seq(1, 1)
      lines.head.head must startWith(
        s"account_link_accepted purpose=password_reset tokenId=$linkId accountId=${user.getId} by=provider " +
          "emailProven=true ")
      lines.last.head ===
        s"account_token_refused reason=used_revoked_or_expired tokenId=$linkId accountId=${user.getId}"
      val all = lines.flatten[String].mkString("\n")
      all must not(contain(token))
      all must not(contain(AccountTokenService.hash(token)))
    }

    "say nothing was accepted when the identity is refused" in {
      val other = account()
      val profile = google()
      IdentityLinker.link(other.getId, profile) must beRight
      val (_, token) = passwordLink(account())

      LogCapture.onThread.lines("security.account")(accept(token, profile))._2 must beEmpty
    }
  }
}
