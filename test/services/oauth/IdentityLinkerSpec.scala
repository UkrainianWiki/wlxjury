package services.oauth

import db.scalikejdbc.StoredPassword
import db.scalikejdbc.{AccountTokenJdbc, PasswordUse, User, UserContestJdbc, UserIdentity, UserIdentityJdbc}
import scalikejdbc._
import services.{AccountTokenService, PasswordHasher}
import testkit.ScopedDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

import java.time.ZonedDateTime

/** The original's IdentityLinkerSpec (oauth-login, 97cf9d07 + 405f6a7e), ported to S2's account
  * rules: a first sign-in links only to an account nobody else may hold.
  */
class IdentityLinkerSpec extends ScopedDbSpec {

  /** An account whose holder proved its email (an accepted invitation): it has a password. */
  private def user(email: String, wikiAccount: Option[String] = None): User =
    TestData.createAccount(
      User("name", email, password = Some("hash"), wikiAccount = wikiAccount, emailVerifiedAt = Some(ZonedDateTime.now)))

  /** An account with a password and an email nobody proved (a pre-S2 sign-up, say). */
  private def unverified(email: String, wikiAccount: Option[String] = None): User =
    TestData.createAccount(User("name", email, password = Some("hash"), wikiAccount = wikiAccount))

  /** An invitee who has not accepted yet: no password. */
  private def invitee(email: String, wikiAccount: Option[String] = None): User =
    TestData.createAccount(User("name", email, password = None, wikiAccount = wikiAccount))

  private def verifyWiki(u: User): User = {
    sql"UPDATE users SET wiki_account_verified_at = NOW(3) WHERE id = ${u.getId}".update.apply()
    u
  }

  /** A live invitation of the account to `email` into the contest as a juror, sent by a root of its own. */
  private def invite(u: User, email: String, contest: ContestJury): Long = {
    val root = TestData.createRoot()
    TestData.createLink(u.getId, AccountTokenJdbc.Invitation, email, contest.id, Some("jury"), root.id)._1
  }

  /** The account handed over: a mailed password link of it accepted with a password. */
  private def handOver(u: User): Unit = {
    val (_, token) = TestData.createLink(u.getId, AccountTokenJdbc.PasswordReset, u.emailLo)
    AccountTokenService.acceptPasswordLink(token, "new-holders-hash", passwords = PasswordUse.On) must beRight
    ()
  }

  private def wikiVerified(u: User): Boolean = User.findById(u.getId).exists(_.wikiAccountVerified)

  /** A placeholder's shared link accepted with a Google account, Wikimedia sign-in not offered: the account has a
    * holder, but no password, email or verified wiki account. The Google identity's subject.
    */
  private def acceptSharedWithGoogle(u: User, t: String): String = {
    val (_, token) = TestData.createLink(u.getId, AccountTokenJdbc.Invitation, "", newContest().id, Some("jury"),
      TestData.createRoot().id, shared = true)
    val profile = google(s"holder$t", s"holder$t@example.com")
    AccountTokenService.acceptLinkByProvider(AccountTokenService.hash(token), wikimediaSignIn = false)((a, s) =>
      IdentityLinker.linkAccepted(a.getId, profile)(s)) must beRight
    profile.subject
  }

  /** A Google profile; a Workspace account's (an `hd` claim) unless `hd` says otherwise (M4). */
  private def google(sub: String, email: String, verified: Boolean = true, hd: Option[String] = Some("example.com")) =
    ExternalProfile(OAuthProviders.Google, sub, Some(email), verified, hostedDomain = hd)

  private def wikimedia(sub: String, username: String, email: Option[String] = None, confirmed: Boolean = false) =
    ExternalProfile(OAuthProviders.Wikimedia, sub, email, confirmed, Some(username))

  private def softDelete(u: User): Unit =
    sql"UPDATE users SET deleted_at = CURRENT_TIMESTAMP WHERE id = ${u.getId}".update.apply()

  "signInWithWikimedia" should {
    "name the accounts that a Wikimedia sign-in by their wiki account signs in to, as resolve decides" in {
      val t = Unique.tag()
      def named(name: String) = Some(name + t)
      def placeholder(name: String) = invitee("", named(name))
      def linked(name: String, provider: String, username: Option[String] = None): User = {
        val u = placeholder(name)
        UserIdentityJdbc.create(
          UserIdentity(provider, s"$name$t", u.getId, username = username.orElse(u.wikiAccount)))
        u
      }
      def unlinked(u: User): User = { UserIdentityJdbc.deleteByUser(u.getId) === 1; u }
      def retired(u: User): User = {
        sql"UPDATE users SET password = ${StoredPassword.RetiredLegacy} WHERE id = ${u.getId}".update.apply()
        u
      }
      val both = linked("Both", OAuthProviders.Google)
      UserIdentityJdbc.create(UserIdentity(OAuthProviders.Wikimedia, s"Both$t", both.getId, username = both.wikiAccount))

      val expected = Seq(
        "never linked" -> (placeholder("Never") -> true),
        "a live Wikimedia identity" -> (linked("Wikimedia", OAuthProviders.Wikimedia) -> true),
        "and a verified wiki account" -> (verifyWiki(linked("Proven", OAuthProviders.Wikimedia)) -> true),
        "a live identity of each" -> (both -> true),
        "a retired password, a live Wikimedia identity" ->
          (retired(linked("Retired", OAuthProviders.Wikimedia)) -> true),
        "a root account, never linked" ->
          (TestData.createAccount(User("root", "", password = None, wikiAccount = named("Root"), isRoot = true)) -> true),
        "a live Google identity" -> (linked("Google", OAuthProviders.Google) -> false),
        "a Wikimedia identity unlinked" -> (unlinked(linked("Unlinked", OAuthProviders.Wikimedia)) -> false),
        "a live Wikimedia identity of another name" ->
          (linked("Other", OAuthProviders.Wikimedia, named("Someone")) -> false),
        "a verified wiki account, no identity" -> (verifyWiki(placeholder("Verified")) -> false),
        "a retired password, never linked" -> (retired(placeholder("Legacy")) -> false)
      )
      val accounts = expected.map { case (_, (u, _)) => User.findById(u.getId).get }

      val signedIn = IdentityLinker.signInWithWikimedia(accounts, PasswordUse.On)

      forall(expected) { case (what, (u, signsIn)) =>
        // the wiki account's user: with the subject linked before, if it was their own identity
        val subject = if (what.endsWith("another name")) s"new$t" else u.wikiAccount.get
        (signedIn.contains(u.getId) aka what must_== signsIn) and
          (IdentityLinker.resolve(wikimedia(subject, u.wikiAccount.get)).toOption.flatMap(_.id)
            .contains(u.getId) aka s"$what, resolved" must_== signsIn)
      }
    }
  }

  "resolve" should {
    "link a verified Google email to its verified account, then find it by subject" in {
      val t = Unique.tag()
      val alice = user(s"alice$t@example.com")

      IdentityLinker.resolve(google(s"g-1$t", s"Alice$t@Example.com")).map(_.getId) === Right(alice.getId)
      UserIdentityJdbc.find("google", s"g-1$t").map(_.userId) === Some(alice.getId)

      // the email changed at Google: the subject still signs in to the account
      IdentityLinker.resolve(google(s"g-1$t", s"alice$t@new.example")).map(_.getId) === Right(alice.getId)
      UserIdentityJdbc.find("google", s"g-1$t").flatMap(_.email) === Some(s"alice$t@new.example")
    }

    "accept an invitee's live invitation by the provider-verified address (decision 1, B3)" in {
      val t = Unique.tag()
      val contest = newContest()
      val bob = invitee(s"bob$t@example.com")
      val invitation = invite(bob, s"bob$t@example.com", contest)

      IdentityLinker.resolve(google(s"g-2$t", s"bob$t@example.com")).map(_.getId) === Right(bob.getId)
      val reloaded = User.findById(bob.getId).get
      reloaded.emailVerified must beTrue
      reloaded.authVersion !== bob.authVersion
      AccountTokenJdbc.find(invitation).flatMap(_.usedAt) must beSome
      UserContestJdbc.find(bob.getId, contest.getId).map(_.role) === Some("jury")
      UserIdentityJdbc.find("google", s"g-2$t").map(_.userId) === Some(bob.getId)
    }

    "not link an invitee without a live invitation: none, revoked, expired, or to another address" in {
      val t = Unique.tag()
      val contest = newContest()
      val bob = invitee(s"bob$t@example.com")
      IdentityLinker.resolve(google(s"g-2$t", s"bob$t@example.com")) === Left(LinkError.Unverified)

      val revoked = invite(bob, s"bob$t@example.com", contest)
      AccountTokenJdbc.revokeUnused(bob.getId, AccountTokenJdbc.AllPurposes)
      IdentityLinker.resolve(google(s"g-2$t", s"bob$t@example.com")) === Left(LinkError.Unverified)

      val expired = invite(bob, s"bob$t@example.com", contest)
      sql"UPDATE account_token SET expires_at = NOW(3) - INTERVAL 1 SECOND WHERE id = $expired".update.apply()
      IdentityLinker.resolve(google(s"g-2$t", s"bob$t@example.com")) === Left(LinkError.Unverified)

      // an invitation sent to another address (before an email fix) is not this one's
      val other = invite(bob, s"old$t@example.com", contest)
      IdentityLinker.resolve(google(s"g-2$t", s"bob$t@example.com")) === Left(LinkError.Unverified)
      AccountTokenJdbc.find(other).flatMap(_.usedAt) must beNone
      UserContestJdbc.find(bob.getId, contest.getId) must beNone
      User.findById(bob.getId).get.emailVerified must beFalse
      UserIdentityJdbc.find("google", s"g-2$t") must beNone
      revoked !== expired
    }

    "not link an account with a password and an unverified email (S2's pre-claim)" in {
      val t = Unique.tag()
      // whoever registered the address without owning it holds the password
      unverified(s"alice$t@example.com")

      IdentityLinker.resolve(google(s"g-1$t", s"alice$t@example.com")) === Left(LinkError.Unverified)
      UserIdentityJdbc.find("google", s"g-1$t") must beNone
    }

    "take Google's verified email as proof only for Gmail or a Workspace account (M4, the user's decision)" in {
      val t = Unique.tag()
      val contest = newContest()
      val gmail = user(s"someone$t@gmail.com")
      IdentityLinker.resolve(google(s"g-1$t", s"Someone$t@GMail.com", hd = None)).map(_.getId) === Right(gmail.getId)

      val work = user(s"ann$t@example.org")
      IdentityLinker.resolve(google(s"g-2$t", s"ann$t@example.org", hd = Some("example.org"))).map(_.getId) === Right(
        work.getId)

      // no hd, not Gmail: refused even with email_verified, and nothing linked or verified
      val other = invitee(s"bob$t@example.net")
      invite(other, s"bob$t@example.net", contest)
      IdentityLinker.resolve(google(s"g-3$t", s"bob$t@example.net", hd = None)) === Left(LinkError.EmailNotAuthoritative)
      user(s"carol$t@example.net")
      IdentityLinker.resolve(google(s"g-4$t", s"carol$t@example.net", hd = None)) === Left(
        LinkError.EmailNotAuthoritative)
      UserIdentityJdbc.find("google", s"g-3$t") must beNone
      UserIdentityJdbc.find("google", s"g-4$t") must beNone
      User.findById(other.getId).get.emailVerified must beFalse

      // email_verified false: refused, even for Gmail
      IdentityLinker.resolve(google(s"g-5$t", s"someone$t@gmail.com", verified = false, hd = None)) === Left(
        LinkError.NoAccount)
      UserIdentityJdbc.find("google", s"g-5$t") must beNone
    }

    "not link an unverified Google email" in {
      val t = Unique.tag()
      user(s"alice$t@example.com")

      IdentityLinker.resolve(google(s"g-1$t", s"alice$t@example.com", verified = false)) === Left(LinkError.NoAccount)
      UserIdentityJdbc.find("google", s"g-1$t") must beNone
    }

    "never create an account for an uninvited email or wiki user" in {
      val t = Unique.tag()
      user(s"alice$t@example.com")

      IdentityLinker.resolve(google(s"g-1$t", s"stranger$t@example.com")) === Left(LinkError.NoAccount)
      IdentityLinker.resolve(wikimedia(s"9$t", s"Stranger$t", Some(s"stranger$t@example.org"), confirmed = true)) ===
        Left(LinkError.NoAccount)
      // no account under any value the sign-ins carried (other examples' accounts stay, testing practices §2.1a)
      User.findByEmail(s"stranger$t@example.com") must beEmpty
      User.findByEmail(s"stranger$t@example.org") must beEmpty
      User.findByAccount(s"Stranger$t") must beEmpty
      UserIdentityJdbc.find("google", s"g-1$t") must beNone
      UserIdentityJdbc.find("wikimedia", s"9$t") must beNone
    }

    "link a Wikimedia username to a placeholder's wiki account, however organizers typed it" in {
      val t = Unique.tag()
      val a = invitee("", Some(s"Jane doe$t"))
      val b = invitee("", Some(s"john_Smith$t"))
      val c = invitee("", Some(s"User:Ann Lee$t"))

      IdentityLinker.resolve(wikimedia(s"1$t", s"Jane doe$t")).map(_.getId) === Right(a.getId)
      IdentityLinker.resolve(wikimedia(s"2$t", s"John Smith$t")).map(_.getId) === Right(b.getId)
      IdentityLinker.resolve(wikimedia(s"3$t", s"Ann Lee$t")).map(_.getId) === Right(c.getId)
    }

    "not link by an unverified wiki account of an account someone can sign in to (H1)" in {
      val t = Unique.tag()
      // an admin's typo, or a name the account's holder set for themselves before S2
      user(s"a$t@example.com", Some(s"Jane Doe$t"))
      invitee(s"b$t@example.com", Some(s"John Smith$t"))

      IdentityLinker.resolve(wikimedia(s"1$t", s"Jane Doe$t")) === Left(LinkError.Unverified)
      IdentityLinker.resolve(wikimedia(s"2$t", s"John Smith$t")) === Left(LinkError.Unverified)
      UserIdentityJdbc.find("wikimedia", s"1$t") must beNone
      UserIdentityJdbc.find("wikimedia", s"2$t") must beNone
    }

    "link a wiki-only placeholder (no password, no email) and verify its wiki account" in {
      val t = Unique.tag()
      val board = invitee("", Some(s"Board Member$t"))

      IdentityLinker.resolve(wikimedia(s"5$t", s"Board Member$t")).map(_.getId) === Right(board.getId)
      wikiVerified(board) must beTrue
    }

    "not link by name an account held through Google, or held so before: a shared link accepted with it" in {
      val t = Unique.tag()
      val juror = invitee("", Some(s"Juror Name$t"))
      val subject = acceptSharedWithGoogle(juror, t)

      IdentityLinker.resolve(wikimedia(s"1$t", s"Juror Name$t")) === Left(LinkError.Unverified)
      UserIdentityJdbc.findAny("wikimedia", s"1$t") must beNone
      UserIdentityJdbc.findByUser(juror.getId).map(_.subject) === Seq(subject)
      wikiVerified(juror) must beFalse

      // unlinked since: its holder's still
      UserIdentityJdbc.deleteByUser(juror.getId) === 1
      IdentityLinker.resolve(wikimedia(s"1$t", s"Juror Name$t")) === Left(LinkError.Unverified)
      UserIdentityJdbc.findAny("wikimedia", s"1$t") must beNone
    }

    "not link by name an account claimed since it was read, nor one with another wiki account since" in {
      val t = Unique.tag()
      // `juror`, `renamed`: the accounts as a sign-in read them, before
      val juror = invitee("", Some(s"Juror Name$t"))
      acceptSharedWithGoogle(juror, t)
      IdentityLinker.linkByName(juror, wikimedia(s"1$t", s"Juror Name$t")) === Left(LinkError.Unverified)
      UserIdentityJdbc.findAny("wikimedia", s"1$t") must beNone
      wikiVerified(juror) must beFalse

      val renamed = invitee("", Some(s"Old Name$t"))
      sql"UPDATE users SET wiki_account = ${s"New Name$t"} WHERE id = ${renamed.getId}".update.apply()
      IdentityLinker.linkByName(renamed, wikimedia(s"2$t", s"Old Name$t")) === Left(LinkError.NoAccount)
      UserIdentityJdbc.findAny("wikimedia", s"2$t") must beNone
    }

    "sign in by name the same identity linked since the account was read: its two first sign-ins at once" in {
      val t = Unique.tag()
      val juror = invitee("", Some(s"Juror Name$t"))
      val profile = wikimedia(s"1$t", s"Juror Name$t")
      IdentityLinker.linkByName(juror, profile).map(_.id) === Right(juror.id)
      IdentityLinker.linkByName(juror, profile).map(_.id) === Right(juror.id)
      IdentityLinker.linkChosen(juror, profile, proven = false).map(_.id) === Right(juror.id)
      UserIdentityJdbc.findByUser(juror.getId).map(_.subject) === Seq(s"1$t")
      wikiVerified(juror) must beTrue
    }

    "verify the wiki account when its own Wikimedia account signs in by email" in {
      val t = Unique.tag()
      val alice = user(s"alice$t@example.com", Some(s"Alice W$t"))

      IdentityLinker.resolve(wikimedia(s"1$t", s"Alice W$t", Some(s"alice$t@example.com"), confirmed = true)).map(
        _.getId) ===
        Right(alice.getId)
      wikiVerified(alice) must beTrue
    }

    "link a Wikimedia account by its confirmed email if no wiki account matches" in {
      val t = Unique.tag()
      val alice = user(s"alice$t@example.com")

      IdentityLinker.resolve(wikimedia(s"1$t", s"Alice W$t", Some(s"alice$t@example.com"), confirmed = false)) ===
        Left(LinkError.NoAccount)
      IdentityLinker.resolve(wikimedia(s"1$t", s"Alice W$t", Some(s"alice$t@example.com"), confirmed = true)).map(
        _.getId) ===
        Right(alice.getId)
      // the account's wiki account is not this username: it stays unset
      User.findById(alice.getId).flatMap(_.wikiAccount) must beNone
    }

    "not link by a wiki account a Wikimedia identity has or had: a rename's name taken (M1)" in {
      val t = Unique.tag()
      val verified = verifyWiki(invitee("", Some(s"Jane Doe$t")))
      val linked = invitee("", Some(s"John Smith$t"))
      UserIdentityJdbc.create(UserIdentity("wikimedia", s"old$t", linked.getId, username = Some(s"John Smith$t")))

      IdentityLinker.resolve(wikimedia(s"1$t", s"Jane Doe$t")) === Left(LinkError.OtherWikimediaIdentity)
      IdentityLinker.resolve(wikimedia(s"2$t", s"John Smith$t")) === Left(LinkError.OtherWikimediaIdentity)
      UserIdentityJdbc.findByUser(verified.getId) must beEmpty
    }

    "unverify the wiki account when its Wikimedia account is renamed away from it (M1)" in {
      val t = Unique.tag()
      val jane = verifyWiki(invitee("", Some(s"Jane Doe$t")))
      UserIdentityJdbc.create(UserIdentity("wikimedia", s"1$t", jane.getId, username = Some(s"Jane Doe$t")))

      IdentityLinker.resolve(wikimedia(s"1$t", s"Jane Doe 2$t")).map(_.getId) === Right(jane.getId)
      wikiVerified(jane) must beFalse
      // and someone who registers the free name gets nothing
      IdentityLinker.resolve(wikimedia(s"2$t", s"Jane Doe$t")) === Left(LinkError.OtherWikimediaIdentity)
    }

    "match the rest of a wiki account exactly, as MediaWiki does" in {
      val t = Unique.tag()
      invitee("", Some(s"FooBar$t"))
      invitee("", Some(s"José Foo$t"))

      IdentityLinker.resolve(wikimedia(s"1$t", s"Foobar$t")) === Left(LinkError.NoAccount)
      IdentityLinker.resolve(wikimedia(s"2$t", s"Jose Foo$t")) === Left(LinkError.NoAccount)
      IdentityLinker.resolve(wikimedia(s"3$t", s"fooBar$t")).isRight must beTrue
    }

    "refuse a wiki account and an email of two different accounts" in {
      val t = Unique.tag()
      // a wiki account must not win over the signer's email
      user(s"alice$t@example.com")
      invitee("", Some(s"Alice W$t"))

      IdentityLinker.resolve(wikimedia(s"1$t", s"Alice W$t", Some(s"alice$t@example.com"), confirmed = true)) ===
        Left(LinkError.Ambiguous)
      UserIdentityJdbc.find("wikimedia", s"1$t") must beNone
    }

    "give a wiki account two accounts have to the chooser, linking nothing yet" in {
      val t = Unique.tag()
      val a = user(s"a$t@example.com", Some(s"Jane Doe$t"))
      val b = user(s"b$t@example.com", Some(s"Jane_Doe$t"))

      IdentityLinker.resolve(wikimedia(s"1$t", s"Jane Doe$t")) must beLike {
        case Left(LinkError.Choose(accounts)) => accounts.map(_.id).toSet === Set(a.id, b.id)
      }
      UserIdentityJdbc.find("wikimedia", s"1$t") must beNone
    }

    "not sign in to a deleted account" in {
      val t = Unique.tag()
      val linked = user(s"linked$t@example.com")
      UserIdentityJdbc.create(UserIdentity("google", s"g-1$t", linked.getId))
      softDelete(linked)
      softDelete(invitee("", Some(s"Gone$t")))

      IdentityLinker.resolve(google(s"g-1$t", s"linked$t@example.com")) === Left(LinkError.NoAccount)
      IdentityLinker.resolve(wikimedia(s"1$t", s"Gone$t")) === Left(LinkError.NoAccount)
    }
  }

  "link" should {
    "link an identity to the user, or keep it theirs" in {
      val t = Unique.tag()
      val alice = user(s"alice$t@example.com")

      IdentityLinker.link(alice.getId, google(s"g-1$t", s"personal$t@gmail.com")) === Right(())
      IdentityLinker.link(alice.getId, google(s"g-1$t", s"personal$t@gmail.com")) === Right(())
      UserIdentityJdbc.findByUser(alice.getId).map(_.subject) === Seq(s"g-1$t")
    }

    "refuse an identity linked to another user" in {
      val t = Unique.tag()
      val alice = user(s"alice$t@example.com")
      val bob = user(s"bob$t@example.com")
      IdentityLinker.link(alice.getId, google(s"g-1$t", s"personal$t@gmail.com"))

      IdentityLinker.link(bob.getId, google(s"g-1$t", s"personal$t@gmail.com")) === Left(
        LinkError.LinkedToOther)
      UserIdentityJdbc.find("google", s"g-1$t").map(_.userId) === Some(alice.getId)
    }

    "refuse a user who is gone as no account" in {
      val t = Unique.tag()
      IdentityLinker.link(Long.MaxValue, google(s"g-1$t", s"personal$t@gmail.com")) === Left(
        LinkError.NoAccount)
      UserIdentityJdbc.find("google", s"g-1$t") must beNone
    }
  }

  "linkChosen" should {
    "link the identity to the account chosen and verify its wiki account" in {
      val t = Unique.tag()
      val jane = invitee("", Some(s"Jane Doe$t"))

      IdentityLinker.linkChosen(jane, wikimedia(s"1$t", s"Jane Doe$t"), proven = false).map(_.id) === Right(jane.id)
      UserIdentityJdbc.find("wikimedia", s"1$t").map(_.userId) === jane.id
      wikiVerified(jane) must beTrue
    }

    "refuse an account held through Google since the choice was offered, unless its control was proven" in {
      val t = Unique.tag()
      val jane = invitee("", Some(s"Jane Doe$t"))
      IdentityLinker.choosableDirectly(jane) must beTrue
      acceptSharedWithGoogle(jane, t)

      IdentityLinker.choosableDirectly(User.findById(jane.getId).get) must beFalse
      // `jane`: the account as the chooser read it, before
      IdentityLinker.linkChosen(jane, wikimedia(s"4$t", s"Jane Doe$t"), proven = false) === Left(LinkError.Unverified)
      UserIdentityJdbc.findAny("wikimedia", s"4$t") must beNone
      wikiVerified(jane) must beFalse

      // proven for the account as it was before the acceptance: not for its holder now
      IdentityLinker.linkChosen(jane, wikimedia(s"4$t", s"Jane Doe$t"), proven = true) ===
        Left(LinkError.AccountChanged)
      UserIdentityJdbc.findAny("wikimedia", s"4$t") must beNone

      val held = User.findById(jane.getId).get
      IdentityLinker.linkChosen(held, wikimedia(s"4$t", s"Jane Doe$t"), proven = true).map(_.id) === Right(jane.id)
      UserIdentityJdbc.find("wikimedia", s"4$t").map(_.userId) === jane.id
    }

    "never link root so: nothing linked, its wiki account not verified" in {
      val t = Unique.tag()
      val root =
        TestData.createAccount(User("root", s"root$t@example.com", isRoot = true, wikiAccount = Some(s"Root Wiki$t"),
          emailVerifiedAt = Some(ZonedDateTime.now)))

      IdentityLinker.linkChosen(root, wikimedia(s"2$t", s"Root Wiki$t"), proven = false) === Left(LinkError.NoAccount)
      UserIdentityJdbc.find("wikimedia", s"2$t") must beNone
      wikiVerified(root) must beFalse
    }

    "refuse an account made root after it was chosen, read again under its lock: nothing linked, nothing verified" in {
      val t = Unique.tag()
      val jane = invitee("", Some(s"Jane Doe$t"))
      // the chooser's copy of the account (not root) is stale: the link reads the account's row under its lock
      sql"UPDATE users SET is_root = 1 WHERE id = ${jane.getId}".update.apply()

      IdentityLinker.linkChosen(jane, wikimedia(s"3$t", s"Jane Doe$t"), proven = false) === Left(LinkError.NoAccount)
      UserIdentityJdbc.find("wikimedia", s"3$t") must beNone
      wikiVerified(jane) must beFalse
    }
  }

  "a sign-in begun before its account was handed over" should {

    "not sign in by an identity unlinked since it was read, nor get the account's new version" in {
      val t = Unique.tag()
      val alice = user(s"alice$t@example.com", Some(s"Alice W$t"))
      val profile = wikimedia(s"1$t", s"Alice W$t")
      val identity = UserIdentity("wikimedia", s"1$t", alice.getId, username = Some(s"Alice W$t"))
      UserIdentityJdbc.create(identity)
      handOver(alice)

      IdentityLinker.known(identity, profile) === Left(LinkError.UnlinkedBefore)
      UserIdentityJdbc.find("wikimedia", s"1$t") must beNone
      wikiVerified(alice) must beFalse
    }

    "not sign in to the account an identity was linked to when it was read, once it is another's" in {
      val t = Unique.tag()
      val alice = user(s"alice$t@example.com")
      val bob = user(s"bob$t@example.com")
      UserIdentityJdbc.create(UserIdentity("google", s"g-1$t", bob.getId))

      IdentityLinker.known(UserIdentity("google", s"g-1$t", alice.getId), google(s"g-1$t", s"x$t@example.com")) ===
        Left(LinkError.UnlinkedBefore)
      UserIdentityJdbc.find("google", s"g-1$t").map(_.userId) === Some(bob.getId)
    }

    "sign in by an identity still linked, with the account's version as it is now" in {
      val t = Unique.tag()
      val alice = user(s"alice$t@example.com")
      val identity = UserIdentity("google", s"g-1$t", alice.getId)
      UserIdentityJdbc.create(identity)
      // its holder signed out everywhere meanwhile: the identity is still theirs
      User.endSessionsIn(alice.getId)

      IdentityLinker.known(identity, google(s"g-1$t", s"alice$t@example.com")).map(_.authVersion) ===
        Right(User.findById(alice.getId).get.authVersion)
    }

    "sign in with the version as it is now where the invitation was accepted by another sign-in meanwhile" in {
      val t = Unique.tag()
      val bob = invitee(s"bob$t@example.com")
      val identity = UserIdentity("google", s"g-2$t", bob.getId)
      val profile = google(s"g-2$t", s"bob$t@example.com")
      UserIdentityJdbc.create(identity)
      invite(bob, s"bob$t@example.com", newContest())

      // two tabs: both read the account, then one accepts the invitation
      val second = IdentityLinker.knownLocked(identity, profile).toOption.get
      IdentityLinker.known(identity, profile) must beRight
      val now = User.findById(bob.getId).get
      now.authVersion !== bob.authVersion

      IdentityLinker.invitationAccepted(second, identity, profile).map(_.authVersion) === Right(now.authVersion)

      // handed over meanwhile instead, the identity unlinked: no sign-in
      UserIdentityJdbc.deleteByUser(bob.getId)
      IdentityLinker.invitationAccepted(second, identity, profile) === Left(LinkError.UnlinkedBefore)
    }

    "not be linked by an address unverified, or changed, since the account was read" in {
      val t = Unique.tag()
      val alice = user(s"alice$t@example.com")
      sql"UPDATE users SET email_verified_at = NULL WHERE id = ${alice.getId}".update.apply()
      IdentityLinker.linkByEmail(alice, google(s"g-1$t", s"alice$t@example.com")) === Left(LinkError.Unverified)

      val carol = user(s"carol$t@example.com")
      User.setEmail(carol.getId, s"new$t@example.com", verified = true)
      IdentityLinker.linkByEmail(carol, google(s"g-2$t", s"carol$t@example.com")) === Left(LinkError.Unverified)

      UserIdentityJdbc.findAny("google", s"g-1$t") must beNone
      UserIdentityJdbc.findAny("google", s"g-2$t") must beNone
    }

    "not be linked by a proof given before it (the chooser's password or mailed link)" in {
      val t = Unique.tag()
      val alice = user(s"alice$t@example.com", Some(s"Alice W$t"))
      val profile = wikimedia(s"1$t", s"Alice W$t")
      handOver(alice)

      IdentityLinker.linkChosen(alice, profile, proven = true) === Left(LinkError.AccountChanged)
      UserIdentityJdbc.findAny("wikimedia", s"1$t") must beNone
      wikiVerified(alice) must beFalse

      // a proof given to the account as it is now links it
      val now = User.findById(alice.getId).get
      IdentityLinker.linkChosen(now, profile, proven = true).map(_.authVersion) === Right(now.authVersion)
      UserIdentityJdbc.find("wikimedia", s"1$t").map(_.userId) === Some(alice.getId)
    }
  }

  "wikiName" should {
    "write a Wikimedia username as MediaWiki does, and none for another provider" in {
      IdentityLinker.wikiName(wikimedia("1", " jane__doe ")) === Some("Jane doe")
      IdentityLinker.wikiName(wikimedia("1", "User:ann_lee")) === Some("Ann lee")
      IdentityLinker.wikiName(wikimedia("1", "")) must beNone
      IdentityLinker.wikiName(google("g", "a@b.c").copy(username = Some("Jane"))) must beNone
    }
  }
}
