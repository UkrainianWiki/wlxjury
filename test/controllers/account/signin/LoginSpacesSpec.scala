package controllers
package account.signin

import db.scalikejdbc.{AccountTokenJdbc, User, UserContestJdbc}
import org.apache.pekko.stream.Materializer
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import testkit.Fixtures.adminContest
import testkit.SignIn._
import testkit.{AccountTestSupport, RecordingMail, ScopedAppDbSpec, Unique}

import scala.concurrent.Future

/** Logins, emails and wiki accounts pasted from spreadsheets and messengers, with a space, a
  * tab or a non-breaking space around them ([[ua.org.wikimedia.wlx.jury.LoginText]]): they sign in and
  * are stored without it. Passwords keep their ASCII trim.
  */
class LoginSpacesSpec extends ScopedAppDbSpec with AccountTestSupport {

  private val Nbsp = "\u00a0"

  private def signIn(login: String, password: String)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(loginController(new RecordingMail).auth(),
      FakeRequest(POST, "/auth").withFormUrlEncodedBody("login" -> login, "password" -> password).withCSRFToken)
  }

  /** The email with its local part and domain capitalized (`Alice-7@Example.com`), as pasted from a spreadsheet. */
  private def capitalized(email: String): String = email.split('@').map(_.capitalize).mkString("@")

  /** A wiki account name as typed with underscores (`Wiki_juror_7`). */
  private def underscored(name: String): String = name.replace(' ', '_')

  private def sessionName(result: Future[Result]): Option[String] = session(result).get(Secured.UserName)

  private def save(mail: RecordingMail, as: User, contestId: Long, fields: (String, String)*)(implicit
      app: Application
  ): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).saveUser(),
      FakeRequest(POST, "/users/save").signedInAs(as, Some(contestId)).withFormUrlEncodedBody(fields: _*).withCSRFToken)
  }

  private def importUsers(mail: RecordingMail, admin: User, contestId: Long, lines: String)(implicit
      app: Application
  ): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).importUsers(Some(contestId)),
      FakeRequest(POST, s"/admin/importusers?contestId=$contestId").signedInAs(admin, Some(contestId))
        .withFormUrlEncodedBody("sendInvitation" -> "true", "userstoimport" -> lines, "role" -> "jury").withCSRFToken)
  }

  /** The account the sign-in's session names on the next request ([[Secured.sessionUserOf]]). */
  private def nextRequestUser(result: Future[Result]): Option[Long] =
    Secured.sessionUserOf(FakeRequest().withSession(session(result).data.toSeq: _*)).flatMap(_.id)

  /** The stored emails of the example's accounts: the members of its contest, and any account whose email holds
    * the local part of an address it typed (stored in whatever form); other examples' accounts stay (testing
    * practices §2.1a).
    */
  /** A pattern for a value that holds `email`'s local part, not followed by a digit (a longer unique counter). */
  private def holding(email: String): String = s"\\Q${email.takeWhile(_ != '@')}\\E([^0-9]|$$)"

  private def storedEmails(contestId: Long, typed: String*): List[Option[String]] = {
    val byTyped = typed.map(e => sqls"email REGEXP ${holding(e)}")
    val orTyped = if (byTyped.isEmpty) sqls"" else sqls"OR ${sqls.joinWithOr(byTyped: _*)}"
    sql"""SELECT email FROM users
          WHERE id IN (SELECT user_id FROM user_contest WHERE contest_id = $contestId) $orTyped ORDER BY id"""
      .map(_.stringOpt(1)).list()
  }

  "sign-in" should {
    "accept an email with a leading space, a trailing tab or non-breaking spaces, and the next request too" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val alice = account(Unique.email("alice"), contest.id, "jury")
        val email = alice.email

        for (login <- Seq(s" $email", s"$email\t", s"$Nbsp${capitalized(email)}$Nbsp")) {
          val result = signIn(login, "secret")
          sessionName(result).map(_.toLowerCase) === Some(email)
          nextRequestUser(result) === alice.id
        }
        sessionName(signIn(s"$Nbsp$email\t", "secret")) === Some(email)
        status(signIn(s"$Nbsp$email", "wrong")) === BAD_REQUEST
        // inside the address a non-breaking space is another login, which names no one
        status(signIn(email.replace("@", s"$Nbsp@"), "secret")) === BAD_REQUEST
      }
    }

    "accept a wiki account name with underscores, spaces, a tab or non-breaking spaces, and the next request too" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val name = Unique.wikiName("Wiki juror")
        val wiki = account(Unique.email("wiki"), contest.id, "jury", wikiAccount = Some(name))

        for (login <- Seq(s" $name", s"${underscored(name)}\t", s"$Nbsp${underscored(name).toLowerCase}$Nbsp",
            underscored(name))) {
          val result = signIn(login, "secret")
          sessionName(result).map(_.toLowerCase) === Some(name.toLowerCase)
          nextRequestUser(result) === wiki.id
        }
        status(signIn(underscored(name), "wrong")) === BAD_REQUEST
      }
    }

    "keep the password's ASCII trim as it was: spaces around it are dropped, a non-breaking space is not" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val email = account(Unique.email("alice"), contest.id, "jury").email

        sessionName(signIn(email, " secret\t")) === Some(email)
        status(signIn(email, s"${Nbsp}secret")) === BAD_REQUEST
        sessionName(signIn(email, "secret")) === Some(email)
      }
    }
  }

  "the users page's add row" should {
    "accept an email pasted with non-breaking spaces and store it clean" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val mail = new RecordingMail
        val pasted = Unique.email("pasted")
        val wikiName = Unique.wikiName("Pasted name")

        val result = save(mail, admin, contestId, "id" -> "0", "sendInvitation" -> "true", "fullname" -> "Pasted",
          "email" -> s"$Nbsp${capitalized(pasted)}\t$Nbsp",
          "wikiAccount" -> s"$Nbsp${underscored(wikiName).toLowerCase} ", "roles" -> "jury",
          "contest" -> contestId.toString)

        status(result) === SEE_OTHER
        val added = User.findByEmail(pasted)
        added.map(_.wikiAccount) === Seq(Some(wikiName))
        storedEmails(contestId, pasted) === List(Some(admin.email), Some(pasted))
        UserContestJdbc.findByUser(added.head.getId).map(_.contestId) === Seq(contestId)
      }
    }

    "refuse an email with a non-breaking space inside it" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)

        val inner = Unique.email("inner")
        val result = save(new RecordingMail, admin, contestId, "id" -> "0", "sendInvitation" -> "true",
          "fullname" -> "Inner", "email" -> inner.replace("@", s"$Nbsp@"), "roles" -> "jury",
          "contest" -> contestId.toString)

        status(result) === BAD_REQUEST
        storedEmails(contestId, inner) === List(Some(admin.email))
      }
    }
  }

  "Edit user" should {
    "accept another account's email and wiki account pasted with non-breaking spaces, stored clean" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        // an invitee without a password: an admin may fix its address
        val invitee = account(Unique.email("old"), ac.contest.id, "jury", password = None)
        val mail = new RecordingMail
        val newEmail = Unique.email("new")
        val wikiName = Unique.wikiName("Invitee wiki")

        val result = save(mail, admin, contestId, "id" -> invitee.getId.toString, "fullname" -> "Invitee",
          "email" -> s"$Nbsp${capitalized(newEmail)}$Nbsp",
          "wikiAccount" -> s"\t${underscored(wikiName).toLowerCase}$Nbsp",
          "roles" -> "jury", "contest" -> contestId.toString)

        status(result) === SEE_OTHER
        val after = User.findById(invitee.getId).get
        after.email === newEmail
        after.wikiAccount === Some(wikiName)
      }
    }

    "keep the own email when it is sent back with a non-breaking space, and mail a clean new one" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val juror = account(Unique.email("juror"), contest.id, "jury", password = Some("pw-juror"), verified = true)
        val mail = new RecordingMail
        val newEmail = Unique.email("new")

        val same = save(mail, juror, contest.getId, "id" -> juror.getId.toString, "fullname" -> "Renamed",
          "email" -> s"$Nbsp${juror.email}\t")
        status(same) === SEE_OTHER
        User.findById(juror.getId).map(_.fullname) === Some("Renamed")
        mail.sent must beEmpty

        val changed = save(mail, juror, contest.getId, "id" -> juror.getId.toString, "fullname" -> "Renamed",
          "email" -> s"$Nbsp${capitalized(newEmail)}$Nbsp", "currentPassword" -> "pw-juror")
        status(changed) === SEE_OTHER
        mail.recipients === Seq(newEmail)
        sql"SELECT email FROM account_token WHERE purpose = ${AccountTokenJdbc.EmailChange} AND user_id = ${juror.getId}".map(
          _.string(1)).list() ===
          List(newEmail)
      }
    }

    "leave a legacy wiki account with a pasted space as it is on a save that doesn't change it" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val legacy = Unique.wikiName("Legacy wiki")
        val juror = account(Unique.email("juror"), ac.contest.id, "jury", password = Some("pw-juror"), verified = true,
          wikiAccount = Some(legacy))
        val padded = s"$Nbsp$legacy"
        sql"UPDATE users SET wiki_account = $padded WHERE id = ${juror.getId}".update.apply()
        def stored = User.findById(juror.getId).get
        val version = stored.authVersion
        val mail = new RecordingMail

        // one's own profile sends the name back as shown: not a change of the read-only field
        val own = save(mail, juror, contestId, "id" -> juror.getId.toString, "fullname" -> "Renamed",
          "email" -> juror.email, "wikiAccount" -> padded)
        status(own) === SEE_OTHER
        stored.fullname === "Renamed"

        // an admin's save of another field: the name is not rewritten, no sessions end
        val other = save(mail, admin, contestId, "id" -> juror.getId.toString, "fullname" -> "Renamed again",
          "email" -> juror.email, "wikiAccount" -> padded, "roles" -> "jury", "contest" -> contestId.toString)
        status(other) === SEE_OTHER
        stored.fullname === "Renamed again"
        stored.wikiAccount === Some(padded)
        stored.authVersion === version
      }
    }
  }

  "Import users" should {
    "take an email with non-breaking spaces as that email's account, not a wiki user named with it" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val admin = ac.admin
        val mail = new RecordingMail
        val imported = Unique.email("imported")
        val wikiName = Unique.wikiName("Imported wiki")

        status(importUsers(mail, admin, ac.contest.getId,
          s"$Nbsp$imported$Nbsp\n\tUser:${underscored(wikiName)}$Nbsp")) === SEE_OTHER

        User.findByEmail(imported).map(_.wikiAccount) === Seq(None)
        User.findByAccount(wikiName).map(_.email) === Seq("")
        storedEmails(ac.contest.getId, imported) === List(Some(admin.email), Some(imported), None)
        // the wiki accounts of the contest's members: no wiki user named with the email was added
        sql"""SELECT wiki_account FROM users WHERE wiki_account IS NOT NULL
              AND id IN (SELECT user_id FROM user_contest WHERE contest_id = ${ac.contest.getId}) ORDER BY id"""
          .map(_.string(1)).list() === List(wikiName)
        sql"SELECT COUNT(*) FROM users WHERE wiki_account REGEXP ${holding(imported)}"
          .map(_.int(1)).single() === Some(0)
      }
    }
  }
}
