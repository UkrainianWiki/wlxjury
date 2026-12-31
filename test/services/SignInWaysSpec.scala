package services

import db.scalikejdbc.StoredPassword
import db.scalikejdbc.{AccountTokenJdbc, ContestJuryJdbc, PasswordUse, User, UserIdentity, UserIdentityJdbc}
import org.specs2.matcher.MatchResult
import scalikejdbc._
import services.SignInWays.LeftOut
import services.oauth.IdentityLinker
import services.oauth.OAuthProviders.{All, Google, Wikimedia}
import testkit.{ScopedDbSpec, TestData, TestPasswords, Unique}

/** Which members a contest's switched-off passwords would leave without a way to sign in ([[SignInWays]]). The whole
  * installation's count, and a legacy hash past its grace period, are [[SignInWaysInstallationSpec]]'s.
  */
class SignInWaysSpec extends ScopedDbSpec {

  private val Password = Some(TestPasswords.secretHash)

  private def contest(on: Boolean = true): Long = {
    val id = newContest().getId
    if (!on) ContestJuryJdbc.setPasswordsOn(id, on = false)
    id
  }

  private def account(password: Option[String]): User =
    TestData.createAccount(User(Unique.name("Member"), Unique.email("member"), password = password))

  /** A member of each contest with its role. */
  private def member(password: Option[String], memberships: (Long, String)*): User = {
    val created = account(password)
    memberships.foreach { case (id, role) => TestData.addMembership(created.getId, id, role) }
    created
  }

  /** A juror of the contest added by a wiki account only: no email, no password, never linked. */
  private def byWikiAccount(contestId: Long, name: String = Unique.wikiName("Added")): User = {
    val user = TestData.createAccount(User(Unique.name("Added"), "", wikiAccount = Some(name)))
    TestData.addMembership(user.getId, contestId, "jury")
    user
  }

  private def link(user: User, provider: String): String = {
    val subject = s"$provider${Unique.tag()}"
    UserIdentityJdbc.create(UserIdentity(provider, subject, user.getId))
    subject
  }

  /** Those left out of the contest, by id, with whether each has a password that signs in. */
  private def leftOut(contestId: Long, providers: Seq[String] = All,
      passwords: PasswordUse = PasswordUse.On): Seq[(Long, Boolean)] =
    SignInWays.leftOut(contestId, providers, passwords).map(l => l.user.getId -> l.hasPassword)

  private def onlyPassword(contestId: Long, user: User): MatchResult[Any] =
    leftOut(contestId) === Seq(user.getId -> true)
  private def neverIn(contestId: Long, user: User): MatchResult[Any] = leftOut(contestId) === Seq(user.getId -> false)
  private def notLeftOut(contestId: Long): MatchResult[Any] = leftOut(contestId) must beEmpty

  "a member of a contest" should {

    "be left out with only a password, whatever the access role, and be told by name and role" in {
      User.ACCESS_ROLES.toSeq.map { role =>
        val id = contest()
        val user = member(Password, id -> role)
        onlyPassword(id, user) and
          (SignInWays.leftOut(id, All, PasswordUse.On).map(l => (l.user.fullname, l.user.contestRoles)) ===
            Seq((user.fullname, Set(role))))
      }.reduce(_ and _)
    }

    "not be left out with a linked account of a provider offered, but be with one that isn't" in {
      val id = contest()
      val user = member(Password, id -> "jury")
      link(user, Google)
      (leftOut(id, Seq(Google)) must beEmpty) and (leftOut(id, All) must beEmpty) and
        (leftOut(id, Seq(Wikimedia)) === Seq(user.getId -> true)) and (leftOut(id, Nil) === Seq(user.getId -> true))
    }

    "be left out with an unlinked account" in {
      val id = contest()
      val user = member(Password, id -> "jury")
      UserIdentityJdbc.delete(user.getId, Google, link(user, Google))
      onlyPassword(id, user)
    }

    "not be left out with a password and another contest that is on, a retired one too" in {
      val (id, other) = (contest(), contest())
      member(Password, id -> "jury", other -> "jury")
      val before = notLeftOut(id)
      sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = $other".update.apply()
      before and notLeftOut(id)
    }

    "be left out with another contest that is off, or on without an access role there" in {
      val (off, on) = (contest(on = false), contest())
      val (first, second) = (contest(), contest())
      val user = member(Password, first -> "jury", off -> "jury")
      val inactive = member(Password, second -> "jury", on -> "no")
      onlyPassword(first, user) and onlyPassword(second, inactive)
    }

    "count a live invitation into another contest that is on, and only one that gives a role" in {
      val on = contest()
      def invited(role: Option[String]) = {
        val id = contest()
        val user = member(Password, id -> "jury")
        TestData.createLink(user.getId, AccountTokenJdbc.Invitation, user.email, Some(on), role)
        (id, user)
      }
      val (withRole, _) = invited(Some("jury"))
      val (without, user) = invited(None)
      notLeftOut(withRole) and onlyPassword(without, user)
    }

    "be left out without a password, or with a retired one, as never having had a way in" in {
      val (first, second) = (contest(), contest())
      val on = contest()
      // the other contest that is on helps nobody without a password
      val none = member(None, first -> "jury", on -> "jury")
      val retired = member(Some(StoredPassword.RetiredLegacy), second -> "jury")
      neverIn(first, none) and neverIn(second, retired)
    }

    "have a password to be told of whatever the switches say: the contest off already, or the installation" in {
      val (off, on) = (contest(on = false), contest())
      val user = member(Password, off -> "jury")
      val both = member(Password, on -> "jury", contest() -> "jury")
      onlyPassword(off, user) and (leftOut(on, passwords = PasswordUse.Off) === Seq(both.getId -> true))
    }

    "not be left out of a contest that is off already by a password another contest lets it use" in {
      val off = contest(on = false)
      member(Password, off -> "jury", contest() -> "jury")
      notLeftOut(off)
    }

    "never be left out without an access role, as root or deleted" in {
      val id = contest()
      User.INACTIVE_ROLES.foreach(role => member(None, id -> role))
      TestData.addMembership(TestData.createRoot().getId, id, "admin")
      val deleted = member(None, id -> "jury")
      sql"UPDATE users SET deleted_at = NOW(3) WHERE id = ${deleted.getId}".update.apply()
      notLeftOut(id)
    }

    "be told apart from the others, in the order of their ids" in {
      val id = contest()
      val first = member(Password, id -> "jury")
      link(member(Password, id -> "jury"), Google)
      val last = member(None, id -> "organizer")
      leftOut(id) === Seq(first.getId -> true, last.getId -> false)
    }
  }

  "a member added by a wiki account only" should {

    "not be left out where Wikimedia is offered: a first sign-in by that name is linked to them" in {
      val id = contest()
      val user = byWikiAccount(id)
      (leftOut(id) must beEmpty) and (leftOut(id, Seq(Wikimedia)) must beEmpty) and
        (leftOut(id, Seq(Google)) === Seq(user.getId -> false))
    }

    "be left out once they had an account linked, or another live account has the name" in {
      val (first, second) = (contest(), contest())
      val unlinked = byWikiAccount(first)
      UserIdentityJdbc.delete(unlinked.getId, Wikimedia, link(unlinked, Wikimedia))
      val name = Unique.wikiName("Two")
      val Seq(a, b) = Seq.fill(2)(byWikiAccount(second, name))
      val both = leftOut(second)
      sql"UPDATE users SET deleted_at = NOW(3) WHERE id = ${b.getId}".update.apply()
      neverIn(first, unlinked) and (both === Seq(a.getId -> false, b.getId -> false)) and notLeftOut(second)
    }

    "be left out, and counted, where they had a legacy password, retired since: somebody has held the account" in {
      val id = contest()
      val user = byWikiAccount(id)
      sql"UPDATE users SET password = ${StoredPassword.RetiredLegacy} WHERE id = ${user.getId}".update.apply()
      (leftOut(id, Seq(Wikimedia)) === Seq(user.getId -> false)) and
        (SignInWays.leftOutCounts(Seq(id), Seq(Wikimedia), PasswordUse.On) === Map(id -> 1))
    }

    "share the name only with an account of the same name, however it was typed" in {
      val (typed, near) = (contest(), contest())
      val (one, other) = (Unique.wikiName("Same"), Unique.wikiName("Near"))
      val first = byWikiAccount(typed, one)
      val second = byWikiAccount(typed, s"User:${one.head.toLower}${one.tail}")
      // the column's collation calls these two equal, MediaWiki doesn't
      byWikiAccount(near, other)
      byWikiAccount(near, other.head.toString + other.tail.toUpperCase)
      (leftOut(typed) === Seq(first.getId -> false, second.getId -> false)) and notLeftOut(near)
    }

    "be told as the users page tells who signs in with Wikimedia" in {
      val id = contest()
      def withWiki(change: User => Unit): Unit = change(byWikiAccount(id))
      withWiki(_ => ())
      withWiki(u =>
        UserIdentityJdbc.create(
          UserIdentity(Wikimedia, s"w${Unique.tag()}", u.getId, username = u.wikiAccount)))
      withWiki(u => link(u, Google): Unit)
      withWiki(u => UserIdentityJdbc.delete(u.getId, Wikimedia, link(u, Wikimedia)): Unit)
      withWiki(u => User.verifyWikiAccount(u.getId, u.wikiAccount.get))
      withWiki(u =>
        sql"UPDATE users SET password = ${StoredPassword.RetiredLegacy} WHERE id = ${u.getId}".update.apply(): Unit)
      withWiki(u => User.setEmail(u.getId, Unique.email("added"), verified = false))
      member(None, id -> "jury")
      val members = User.findByContest(id)
      val signsIn = IdentityLinker.signInWithWikimedia(members, PasswordUse.On)
      (signsIn.size === 2) and
        (leftOut(id, Seq(Wikimedia)).map(_._1) === members.map(_.getId).filterNot(signsIn.contains))
    }
  }

  "the list" should {
    "be of those who may use no password once the contest's are really off, and the same before" in {
      val (id, on, off) = (contest(), contest(), contest(on = false))
      val invited = member(Password, id -> "jury")
      TestData.createLink(invited.getId, AccountTokenJdbc.Invitation, invited.email, Some(on), Some("jury"))
      val members = Seq(invited, member(Password, id -> "jury"), member(Password, id -> "admin", on -> "jury"),
        member(Password, id -> "jury", off -> "jury"), member(Password, id -> "jury", on -> "no")).map(_.getId)
      val before = leftOut(id)
      ContestJuryJdbc.setPasswordsOn(id, on = false)
      val allowed = PasswordUse.On.allowedAmong(members)
      (allowed.size === 2) and (leftOut(id).map(_._1) === members.filterNot(allowed.contains)) and
        (leftOut(id) === before)
    }
  }

  "the counts" should {
    "be the lists' sizes, none for a contest with nobody left out or not found, and empty for no contest" in {
      val Seq(a, b, off, empty) = Seq(contest(), contest(), contest(on = false), contest())
      member(Password, a -> "jury")
      member(None, a -> "jury", b -> "jury")
      member(Password, a -> "jury", b -> "jury")
      member(Password, b -> "admin", off -> "jury")
      link(member(None, a -> "jury", b -> "jury", off -> "jury"), Wikimedia)
      byWikiAccount(a)
      val ids = Seq(a, b, off, empty)
      def same(providers: Seq[String], passwords: PasswordUse) =
        SignInWays.leftOutCounts(ids, providers, passwords) ===
          ids.map(id => id -> leftOut(id, providers, passwords).size).toMap
      (SignInWays.leftOutCounts(ids :+ -1L, All, PasswordUse.On) === Map(a -> 2, b -> 2, off -> 0, empty -> 0,
        -1L -> 0)) and
        same(All, PasswordUse.On) and same(Seq(Google), PasswordUse.On) and same(All, PasswordUse.Off) and
        (SignInWays.leftOutCounts(Nil, All, PasswordUse.On) must beEmpty)
    }
  }
}
