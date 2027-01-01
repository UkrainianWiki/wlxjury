package controllers
package account.members.passwords

import db.scalikejdbc.{AccountChange, AccountChangeJdbc, AccountTokenJdbc, PoolTxRunner, User, UserContestJdbc}
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.{ControllerComponents, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.AccountTokenService
import services.oauth.{ExternalProfile, IdentityLinker, OAuthProviders}
import services.series.{ContestSeries, SeriesAdmins}
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.SignIn._
import testkit.TestData
import testkit.{AccountTestSupport, RecordingMail, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.ContestJury

import java.time.Year
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The users page's table of set-password links (the maintainer, 2026-12-05): invitations and New
  * password links of the contest's people, each with its kind, as the viewer would see that link on
  * the person's edit page and never one of another contest; and the account change log's entry for
  * a link's use ("Password set", by the account itself, with the link's kind).
  */
class PasswordLinksListSpec extends ScopedAppDbSpec with AccountTestSupport {

  private val LinkInPage = """/invitation/([A-Za-z0-9_-]{43})""".r

  private def linkIn(page: Future[Result])(implicit app: Application): String = {
    implicit val mat: Materializer = app.materializer
    val Seq(token) = LinkInPage.findAllMatchIn(contentAsString(page)).map(_.group(1)).toSeq
    token
  }

  private def shareReset(by: User, id: Long, contestId: Option[Long])(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(new RecordingMail).sharePasswordLink(id, contestId),
      FakeRequest(POST, s"/users/$id/password/share").signedInAs(by, contestId.orElse(by.contestId)).withCSRFToken)
  }

  private def shareInvitation(by: User, id: Long, contestId: Long)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(new RecordingMail).shareInvitation(id, contestId),
      FakeRequest(POST, s"/users/$id/invitation/share?contestId=$contestId").signedInAs(by,
        Some(contestId)).withCSRFToken)
  }

  private def resetByMail(mail: RecordingMail, root: User, id: Long)(implicit app: Application): String = {
    implicit val mat: Materializer = app.materializer
    status(call(userController(mail).resetPassword(id),
      FakeRequest(POST, s"/users/resetpasswd/$id").signedInAs(root).withCSRFToken)) === SEE_OTHER
    mail.lastToken
  }

  private def add(mail: RecordingMail, admin: User, contestId: Long, email: String)(implicit
      app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).saveUser(),
      FakeRequest(POST, "/users/save").signedInAs(admin, Some(contestId)).withFormUrlEncodedBody(
        "contest" -> contestId.toString, "id" -> "0", "sendInvitation" -> "true", "fullname" -> "Person",
        "email" -> email, "roles" -> "jury").withCSRFToken)
  }

  private def accept(token: String, password: String)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(loginController(new RecordingMail).acceptInvitation(),
      FakeRequest(POST, "/invitation")
        .withFormUrlEncodedBody("token" -> token, "password" -> password, "repeat.password" -> password)
        .withCSRFToken)
  }

  private def usersResult(by: User, contestId: Long)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(new RecordingMail).users(Some(contestId)),
      FakeRequest(GET, s"/admin/users?contestId=$contestId").signedInAs(by, Some(contestId)).withCSRFToken)
  }

  private def usersPage(by: User, contestId: Long)(implicit app: Application): Document = {
    implicit val mat: Materializer = app.materializer
    val result = usersResult(by, contestId)
    status(result) === OK
    Jsoup.parse(contentAsString(result))
  }

  private def editPage(by: User, id: Long, contestId: Option[Long])(implicit app: Application): Document = {
    implicit val mat: Materializer = app.materializer
    Jsoup.parse(contentAsString(call(userController(new RecordingMail).editUser(id, contestId),
      FakeRequest(GET, s"/users/edit/$id").signedInAs(by, contestId).withCSRFToken)))
  }

  private def changesPage(by: User, contestId: Long, session: Option[Long])(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(new AccountChangeController(app.injector.instanceOf[ControllerComponents], PoolTxRunner).changes(contestId),
      FakeRequest(GET, s"/admin/account-changes?contestId=$contestId").signedInAs(by, session).withCSRFToken)
  }

  /** The links table's rows: each row's class and text. */
  private def linkRows(page: Document): Seq[(String, String)] =
    page.select("table.pending-invitations tbody tr").asScala.toSeq.map(r => r.className -> r.text)

  /** The rows of the account's address (or name), as (class, text). */
  private def rowsOf(page: Document, who: String): Seq[(String, String)] = linkRows(page).filter(_._2.contains(who))

  private def passwordSet(userId: Long): Seq[AccountChange] =
    AccountChangeJdbc.findByUser(userId, None, 100).filter(_.field == AccountChangeJdbc.Password)

  private def setExpired(token: String): Unit =
    sql"UPDATE account_token SET expires_at = NOW(3) - INTERVAL 1 SECOND WHERE token_hash = ${AccountTokenService.hash(token)}"
      .update.apply()

  private def setRevoked(token: String): Unit =
    sql"UPDATE account_token SET revoked_at = NOW(3) WHERE token_hash = ${AccountTokenService.hash(token)}".update.apply()

  "the users page's table of invitations and password links" should {
    "list an account with only a New password link, its kind, how it was sent and its status, for the admin and root" in {
      testDbApp { implicit app =>
        val ac = adminContest(root = true)
        val (root, admin, contestId) = (ac.root, ac.admin, ac.contest.getId)
        val juror =
          account(Unique.email("juror"), Some(contestId), "jury", password = Some("old-password"), verified = true)
        val mail = new RecordingMail
        val inviteeEmail = Unique.email("invitee")
        status(add(mail, admin, contestId, inviteeEmail)) === SEE_OTHER
        val invitee = User.findByEmail(inviteeEmail).head
        val invitationToken = mail.lastToken

        val token = linkIn(shareReset(admin, juror.getId, Some(contestId)))

        for (viewer <- Seq(admin, root)) {
          val page = usersPage(viewer, contestId)
          page.select("h2#invitations-title").text must startWith("Invitations and password links")
          page.select("table.pending-invitations thead th").asScala.map(_.text) must contain("Link")
          val Seq((cls, text)) = rowsOf(page, juror.email)
          cls must contain("password-link-active")
          text must contain("New password").and(contain("Link to share")).and(contain("active"))
          // the invitation is listed as before, with its kind
          val Seq((invCls, invText)) = rowsOf(page, invitee.email)
          invCls must contain("invitation-active")
          invText must contain("Invitation").and(contain("By email"))
          page.select(
            s"""table.pending-invitations form[action="${routes.UserController.cancelInvitation(invitee.getId, contestId).url}"]""")
            .size === 1
          // a password link's row: no cancel; a new link to share where the edit page offers it,
          // and the person's edit page
          val row = page.select("table.pending-invitations tbody tr.password-link-active").first()
          row.select("button.cancel-invitation").size === 0
          row.select(
            s"""form[action="${routes.UserController.sharePasswordLink(juror.getId, Some(contestId)).url}"]""").size === 1
          val edit = row.select(s"""a[href="${routes.UserController.editUser(juror.getId, Some(contestId)).url}"]""")
          edit.size === 1
          // its name says whose page it opens (the row's address, hidden but read out)
          edit.text === s"Edit user: ${juror.email}"
          edit.select("span.visually-hidden").text === s": ${juror.email}"
        }

        status(accept(token, "new-password")) === SEE_OTHER
        val used = rowsOf(usersPage(admin, contestId), juror.email)
        used.map(_._1) must contain(contain("password-link-used"))
        // used: nothing to act on, the edit page only
        val usedRow = usersPage(admin, contestId).select("table.pending-invitations tbody tr.password-link-used").first()
        usedRow.select("form").size === 0
        usedRow.select("a").size === 1

        // a used invitation: shown as used, with nothing to act on
        status(accept(invitationToken, "invitee-password")) === SEE_OTHER
        val Seq((invUsedCls, invUsedText)) = rowsOf(usersPage(admin, contestId), invitee.email)
        invUsedCls === "link-purpose-invitation invitation-used"
        invUsedText must contain("Invitation").and(contain("used"))
        usersPage(admin, contestId).select("table.pending-invitations tbody tr.invitation-used form").size === 0
      }
    }

    "list a series admin's contest's links as an admin's, never one made in another contest of the series" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val thisYear = Year.now().getValue
        val root = verifiedRoot()
        val seriesId =
          ContestSeries.createSeriesTx(Unique.name("Series"), Some("wlm"), Some("Nepal"), None, root.getId)
            .toOption.get
        val Seq(last, now) = Seq(thisYear - 1, thisYear).map { y =>
          val c = TestData.insertContest("Wiki Loves Monuments", y, "Nepal")
          ContestSeries.setSeries(c.getId, Some(seriesId), root.getId, None)
          c
        }
        // a series admin with no real row in either contest: a derived Admin role in both
        val seriesAdmin = account(Unique.email("series.admin"), now.id, "organizer", verified = true)
        SeriesAdmins.grant(root, seriesId, seriesAdmin.getId, None, None) must beRight
        TestData.removeMembership(seriesAdmin.getId, now.getId)
        // made in this contest: listed; made in last year's contest of the series, for a member of
        // both: not listed in this year's table (it is that contest's), though it is in the series
        val juror = account(Unique.email("juror"), now.id, "jury", verified = true)
        TestData.createLink(juror.getId, AccountTokenJdbc.PasswordReset, juror.email, now.id,
          createdBy = root.id, shared = true)
        val both = account(Unique.email("both"), now.id, "jury", verified = true)
        TestData.addMembership(both.getId, last.getId, "jury")
        TestData.createLink(both.getId, AccountTokenJdbc.PasswordReset, both.email, last.id,
          createdBy = root.id, shared = true)

        def page(contest: ContestJury) = {
          val r = route(app,
            FakeRequest(GET, s"/admin/users?contestId=${contest.getId}")
              .withSession(Secured.UserName -> seriesAdmin.email, Secured.CurrentContestId -> contest.getId.toString)
              .withCSRFToken)
            .get
          status(r) === OK
          Jsoup.parse(contentAsString(r))
        }
        val forNow = page(now)
        rowsOf(forNow, juror.email).map(_._1) === Seq("link-purpose-password_reset password-link-active")
        rowsOf(forNow, both.email) must beEmpty
        // last year's table lists it: there it is that contest's link
        rowsOf(page(last), both.email).map(_._1) === Seq("link-purpose-password_reset password-link-active")
      }
    }

    "show expired and revoked links of both kinds" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val people = Seq("a", "b", "c", "d").map(n => account(Unique.email(n), Some(contestId), "jury"))
        val Seq(invExpired, invRevoked, pwExpired, pwRevoked) = people.zip(Seq(AccountTokenJdbc.Invitation,
          AccountTokenJdbc.Invitation, AccountTokenJdbc.PasswordReset, AccountTokenJdbc.PasswordReset))
          .map {
            case (p, purpose) =>
              TestData.createLink(p.getId, purpose, p.email, Some(contestId), createdBy = admin.id)._2
          }
        setExpired(invExpired); setRevoked(invRevoked); setExpired(pwExpired); setRevoked(pwRevoked)

        val page = usersPage(admin, contestId)
        rowsOf(page, people(0).email).map(_._1) === Seq("link-purpose-invitation invitation-expired")
        rowsOf(page, people(1).email).map(_._1) === Seq("link-purpose-invitation invitation-revoked")
        rowsOf(page, people(2).email).map(_._1) === Seq("link-purpose-password_reset password-link-expired")
        rowsOf(page, people(3).email).map(_._1) === Seq("link-purpose-password_reset password-link-revoked")
        rowsOf(page, people(2).email).head._2 must contain("New password").and(contain("expired"))
        rowsOf(page, people(3).email).head._2 must contain("New password").and(contain("revoked"))
      }
    }

    "list a password link only where the viewer sees it on the edit page, and never one of another contest" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2, root = true)
        val (root, admin10, contestId, otherId) = (ac.root, ac.admin, ac.contest.getId, ac.contests(1).getId)
        val admin20 = account(Unique.email("admin20"), Some(otherId), "admin", verified = true)
        // a member of both contests, whose password link was created in the other
        val both = account(Unique.email("both"), Some(contestId), "jury", verified = true)
        TestData.addMembership(both.getId, otherId, "jury")
        TestData.createLink(both.getId, AccountTokenJdbc.PasswordReset, both.email, Some(otherId),
          createdBy = admin20.id, shared = true)
        // invited into the first, a member of no contest: nobody but root opens its edit page in the first
        val invitedOnly = account(Unique.email("invited"), None, "no")
        TestData.createLink(invitedOnly.getId, AccountTokenJdbc.Invitation, invitedOnly.email, Some(contestId),
          Some("jury"), admin10.id)
        TestData.createLink(invitedOnly.getId, AccountTokenJdbc.PasswordReset, invitedOnly.email, Some(contestId),
          createdBy = root.id, shared = true)
        // the admin's own account: their own profile shows no links
        TestData.createLink(admin10.getId, AccountTokenJdbc.PasswordReset, admin10.email, Some(contestId),
          createdBy = root.id, shared = true)
        // a person of the other contest only, whose link names the first contest
        val outsider = account(Unique.email("outsider"), Some(otherId), "jury", verified = true)
        TestData.createLink(outsider.getId, AccountTokenJdbc.PasswordReset, outsider.email, Some(contestId),
          createdBy = root.id, shared = true)
        // root's mailed reset, of no contest, for a member of the first: the admin sees it on the edit page
        val juror =
          account(Unique.email("juror"), Some(contestId), "jury", password = Some("old-password"), verified = true)
        resetByMail(new RecordingMail, root, juror.getId)

        val forAdmin = usersPage(admin10, contestId)
        rowsOf(forAdmin, both.email) must beEmpty
        rowsOf(forAdmin, invitedOnly.email).map(_._1) === Seq("link-purpose-invitation invitation-active")
        rowsOf(forAdmin, admin10.email) must beEmpty
        rowsOf(forAdmin, outsider.email) must beEmpty
        val Seq((jurorCls, jurorText)) = rowsOf(forAdmin, juror.email)
        jurorCls must contain("password-link-active")
        jurorText must contain("New password").and(contain("By email"))
        // root sees what root sees on the edit page: every password link of the contest's people
        val forRoot = usersPage(root, contestId)
        rowsOf(forRoot, both.email).map(_._1) === Seq("link-purpose-password_reset password-link-active")
        rowsOf(forRoot, invitedOnly.email).map(_._1).toSet ===
          Set("link-purpose-invitation invitation-active", "link-purpose-password_reset password-link-active")
        rowsOf(forRoot, admin10.email).map(_._1) === Seq("link-purpose-password_reset password-link-active")
        rowsOf(forRoot, outsider.email) must beEmpty
        rowsOf(forRoot, juror.email).size === 1
        // the other contest's admin: not the link created in the first, nor root's links into the first
        val forAdmin20 = usersPage(admin20, otherId)
        rowsOf(forAdmin20, outsider.email) must beEmpty
        rowsOf(forAdmin20, both.email).map(_._1) === Seq("link-purpose-password_reset password-link-active")
        linkRows(forAdmin20).map(_._2).mkString must not(contain(juror.email))
      }
    }

    "show no table to an organizer, a juror, another contest's admin, an inactive member or a signed-out request" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2)
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        val organizer = account(Unique.email("organizer"), Some(contestId), "organizer", verified = true)
        val juror =
          account(Unique.email("juror"), Some(contestId), "jury", password = Some("old-password"), verified = true)
        val inactive = account(Unique.email("inactive"), Some(contestId), "no", verified = true)
        val otherAdmin = account(Unique.email("other.admin"), Some(otherId), "admin", verified = true)
        linkIn(shareReset(admin, juror.getId, Some(contestId)))

        for (viewer <- Seq(organizer, juror, inactive)) {
          val r = usersResult(viewer, contestId)
          status(r) === FORBIDDEN
          // (the juror's own address is in the denial page's navbar)
          contentAsString(r) must not(contain("pending-invitations")).and(not(contain("New password")))
        }
        val other = call(userController(new RecordingMail).users(Some(contestId)),
          FakeRequest(GET, s"/admin/users?contestId=$contestId").signedInAs(otherAdmin, Some(otherId)).withCSRFToken)
        status(other) === FORBIDDEN
        contentAsString(other) must not(contain("pending-invitations"))
        val signedOut = route(app, FakeRequest(GET, s"/admin/users?contestId=$contestId")).get
        status(signedOut) === SEE_OTHER
        redirectLocation(signedOut) must beSome(startWith("/auth"))
      }
    }
  }

  "a set-password link's use" should {
    "write one Password set entry, by the account itself, with the link's kind, mailed or shared" in {
      testDbApp { implicit app =>
        val ac = adminContest(root = true)
        val (root, admin, contestId) = (ac.root, ac.admin, ac.contest.getId)
        val juror =
          account(Unique.email("juror"), Some(contestId), "jury", password = Some("old-password"), verified = true)
        val mail = new RecordingMail

        // a mailed invitation
        val inviteeEmail = Unique.email("invitee")
        status(add(mail, admin, contestId, inviteeEmail)) === SEE_OTHER
        val invitee = User.findByEmail(inviteeEmail).head
        val invitationToken = mail.lastToken
        status(accept(invitationToken, "invitee-password")) === SEE_OTHER
        passwordSet(invitee.getId).map(e => (e.actorId, e.contestId, e.newValue, e.mailSent, e.oldValue, e.comment)) ===
          Seq((invitee.getId, Some(contestId), Some(AccountTokenJdbc.Invitation), Some(true), None, None))

        // a shared invitation
        // the example's own wiki account: the name it signs in with, held by no other account (testing practices §1.9a)
        val wiki = TestData.createAccount(
          User("Wiki juror", "", None, Set("jury"), None, Some(contestId),
            wikiAccount = Some(Unique.wikiName("Wiki juror"))))
        status(accept(linkIn(shareInvitation(admin, wiki.getId, contestId)), "wiki-password")) === SEE_OTHER
        passwordSet(wiki.getId).map(e => (e.actorId, e.contestId, e.newValue, e.mailSent)) ===
          Seq((wiki.getId, Some(contestId), Some(AccountTokenJdbc.Invitation), Some(false)))

        // a New password link shared by the contest's admin: in the contest it was created in
        val sharedToken = linkIn(shareReset(admin, juror.getId, Some(contestId)))
        status(accept(sharedToken, "shared-password")) === SEE_OTHER
        passwordSet(juror.getId).map(e => (e.actorId, e.contestId, e.newValue, e.mailSent)) ===
          Seq((juror.getId, Some(contestId), Some(AccountTokenJdbc.PasswordReset), Some(false)))

        // root's mailed reset, of no contest: logged without one
        val mailedToken = resetByMail(mail, root, juror.getId)
        status(accept(mailedToken, "mailed-password")) === SEE_OTHER
        passwordSet(juror.getId).map(e => (e.actorId, e.contestId, e.newValue, e.mailSent)) === Seq(
          (juror.getId, None, Some(AccountTokenJdbc.PasswordReset), Some(true)),
          (juror.getId, Some(contestId), Some(AccountTokenJdbc.PasswordReset), Some(false)))

        // never a token, its hash, or any part of a link, in any entry
        val tokens = Seq(invitationToken, sharedToken, mailedToken)
        val secrets = tokens ++ tokens.map(AccountTokenService.hash)
        val texts = AccountChangeJdbc.findByUser(invitee.getId, None, 100) ++ AccountChangeJdbc.findByUser(juror.getId,
          None, 100) ++
          AccountChangeJdbc.findByUser(wiki.getId, None, 100)
        texts.flatMap(e => e.oldValue ++ e.newValue ++ e.comment).filter(v =>
          secrets.exists(v.contains) ||
            v.contains("/invitation")) must beEmpty
      }
    }

    "write none for a refused or expired link, and keep the admin-set password's own entry" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val juror =
          account(Unique.email("juror"), Some(contestId), "jury", password = Some("old-password"), verified = true)

        val expired = linkIn(shareReset(admin, juror.getId, Some(contestId)))
        setExpired(expired)
        status(accept(expired, "new-password")) === NOT_FOUND
        val revoked = linkIn(shareReset(admin, juror.getId, Some(contestId)))
        setRevoked(revoked)
        status(accept(revoked, "new-password")) === NOT_FOUND
        status(accept(AccountTokenService.generate(), "new-password")) === NOT_FOUND
        passwordSet(juror.getId) must beEmpty

        // used once: the second use is refused and writes nothing
        val live = linkIn(shareReset(admin, juror.getId, Some(contestId)))
        status(accept(live, "new-password")) === SEE_OTHER
        status(accept(live, "other-password")) === NOT_FOUND
        passwordSet(juror.getId).size === 1

        // the admin sets the password on the edit page: their entry, without a kind
        status(call(userController(new RecordingMail).saveUser(),
          FakeRequest(POST, "/users/save").signedInAs(admin, Some(contestId))
            .withFormUrlEncodedBody("id" -> juror.getId.toString, "fullname" -> juror.fullname, "email" -> juror.email,
              "wikiAccount" -> "", "roles" -> "jury", "contest" -> contestId.toString,
              "password" -> "admin-set-pw").withCSRFToken)) ===
          SEE_OTHER
        passwordSet(juror.getId).map(e => (e.actorId, e.newValue, e.mailSent)) === Seq(
          (admin.getId, None, None), (juror.getId, Some(AccountTokenJdbc.PasswordReset), Some(false)))
      }
    }

    "be shown as accepted with Google or Wikimedia, not as a password set, when a provider's identity accepted it" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(root = true)
        val (root, admin, contestId) = (ac.root, ac.admin, ac.contest.getId)
        val juror =
          account(Unique.email("juror"), Some(contestId), "jury", password = Some("old-password"), verified = true)
        def acceptWithGoogle(token: String) = {
          val profile = ExternalProfile(OAuthProviders.Google, s"g${Unique.tag()}", Some(Unique.email("other")), true)
          AccountTokenService.acceptLinkByProvider(AccountTokenService.hash(token), wikimediaSignIn = false)((u, s) =>
            IdentityLinker.linkAccepted(u.getId, profile)(s)) must beRight
          profile
        }

        /** The entries' cells from "what" on: what, from, to, mail, comment. */
        def cells(page: Document): Seq[Seq[String]] =
          page.select("tr.account-change-password").asScala.toSeq.map(_.select("td").asScala.toSeq.map(_.text)
            .takeRight(5))
        val what = "Link accepted with Google or Wikimedia"

        val shared = acceptWithGoogle(linkIn(shareReset(admin, juror.getId, Some(contestId))))
        val mailed = acceptWithGoogle(resetByMail(new RecordingMail, root, juror.getId))

        val sharedRow = Seq(what, "", "New password", "Link to share", "")
        cells(editPage(admin, juror.getId, Some(contestId))) === Seq(sharedRow)
        val log = Jsoup.parse(contentAsString(changesPage(admin, contestId, Some(contestId))))
        cells(log) === Seq(sharedRow)
        val rootsPage = editPage(root, juror.getId, Some(contestId))
        cells(rootsPage) === Seq(Seq(what, "", "New password", "By email", ""), sharedRow)
        // nor whose identity it was
        val entries = rootsPage.select("#account-changes, .account-changes").text + log.select(".account-changes").text
        Seq(shared, mailed).flatMap(p => p.subject +: p.email.toSeq).filter(entries.contains(_)) must beEmpty
      }
    }

    "be shown to who sees the account's other entries, and to nobody else" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2, root = true)
        val (root, admin10, contestId, otherId) = (ac.root, ac.admin, ac.contest.getId, ac.contests(1).getId)
        val admin20 = account(Unique.email("admin20"), Some(otherId), "admin", verified = true)
        val organizer = account(Unique.email("organizer"), Some(contestId), "organizer", verified = true)
        // in both contests: root's shared link in the first
        val both =
          account(Unique.email("both"), Some(contestId), "jury", password = Some("old-password"), verified = true)
        TestData.addMembership(both.getId, otherId, "jury")
        status(accept(linkIn(shareReset(root, both.getId, Some(contestId))), "shared-password")) === SEE_OTHER
        // root's mailed reset: of no contest, root's alone
        val juror =
          account(Unique.email("juror"), Some(contestId), "jury", password = Some("old-password"), verified = true)
        status(accept(resetByMail(new RecordingMail, root, juror.getId), "mailed-password")) === SEE_OTHER

        def passwordRows(page: Document) =
          page.select("#account-changes tr.account-change-password").asScala.map(_.text).toSeq

        // the first contest's admin: the edit page and the contest's log
        val Seq(row) = passwordRows(editPage(admin10, both.getId, Some(contestId)))
        row must contain("Password set").and(contain("New password")).and(contain("Link to share"))
        row must contain(both.email) // by the account itself (its name)
        val log10 = changesPage(admin10, contestId, Some(contestId))
        status(log10) === OK
        Jsoup.parse(contentAsString(log10)).select("tr.account-change-password").size === 1
        passwordRows(editPage(admin10, juror.getId, Some(contestId))) must beEmpty
        // the other contest's admin: the same account's page in the other has none, nor its log
        passwordRows(editPage(admin20, both.getId, Some(otherId))) must beEmpty
        Jsoup.parse(contentAsString(changesPage(admin20, otherId, Some(otherId)))).select(
          "tr.account-change-password").size === 0
        status(changesPage(admin20, contestId, Some(otherId))) === FORBIDDEN
        status(changesPage(organizer, contestId, Some(contestId))) === FORBIDDEN
        // root: both
        passwordRows(editPage(root, both.getId, Some(contestId))).size === 1
        val Seq(mailedRow) = passwordRows(editPage(root, juror.getId, Some(contestId)))
        mailedRow must contain("New password").and(contain("By email"))
      }
    }
  }
}
