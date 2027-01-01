package controllers
package account.members

import db.UsersPasswordNullableMigration
import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.{PasswordUse, User, UserContest, UserContestJdbc}
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import play.api.Application
import play.api.mvc.ControllerComponents
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.PasswordHasher
import services.UserService
import testkit.CleanTablesEachExample
import testkit.Fixtures.adminContest
import testkit.LogCapture
import testkit.SignIn._
import testkit.{AccountTestSupport, AppDbSpec, RecordingMail, SerialGroup, Unique}

import java.io.IOException
import java.sql.{SQLException, SQLIntegrityConstraintViolationException}
import scala.concurrent.Future

/** Production's users.password was NOT NULL (a 2015 Play evolution; fresh databases get V2's
  * nullable column), so from 26.11 a non-root admin's add of a person whose email no account
  * has ended in a server error ("Column 'password' cannot be null") and Import Users skipped
  * them. On that shape, after V98, the add form (mail off and on, a wiki account only) and an
  * import create the accounts without a password (NULL, the code's "none").
  */
class NewAccountProductionSchemaSpec extends AppDbSpec with AccountTestSupport with SerialGroup
    with CleanTablesEachExample {
  override protected def serialReason: String =
    "runs DDL or locks tables"

  override protected def cleanTablesReason: String =
    "it alters users.password back to production's NOT NULL of before V98, which the accounts without a password other examples left refuse"

  import UsersPasswordNullableMigration.{productionShape, restore, run => v98}

  /** The users page's add row, as the browser posts it ("Send an invitation email" unticked: absent). */
  private def add(mail: RecordingMail, admin: User, contestId: Long, email: String, wikiAccount: String = "",
      sendInvitation: Boolean = false)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    val fields = Seq("id" -> "0", "contest" -> contestId.toString, "fullname" -> "Сергій Тестовий",
      "wikiAccount" -> wikiAccount, "email" -> email, "roles" -> "jury") ++
      (if (sendInvitation) Seq("sendInvitation" -> "true") else Nil)
    call(userController(mail).saveUser(),
      FakeRequest(POST, "/users/save").signedInAs(admin, Some(contestId)).withFormUrlEncodedBody(
        fields: _*).withCSRFToken)
  }

  private def importUsers(mail: RecordingMail, admin: User, contestId: Long, lines: String,
      sendInvitation: Boolean = false)(implicit app: Application): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    val fields = Seq("userstoimport" -> lines, "role" -> "jury") ++
      (if (sendInvitation) Seq("sendInvitation" -> "true") else Nil)
    call(userController(mail).importUsers(Some(contestId)),
      FakeRequest(POST, s"/admin/importusers?contestId=$contestId").signedInAs(admin, Some(contestId))
        .withFormUrlEncodedBody(fields: _*).withCSRFToken)
  }

  /** The account's stored password is SQL NULL (not an empty string). */
  private def passwordIsNull(id: Long): Boolean =
    sql"SELECT password IS NULL FROM users WHERE id = $id".map(_.boolean(1)).single()
      .contains(true)

  private def created(email: String): User = User.findByEmail(email).head

  /** The import page after an import's redirect, with the flash it set. */
  private def importPage(mail: RecordingMail, admin: User, contestId: Long, after: Future[Result])(implicit
      app: Application
  ): Future[Result] = {
    implicit val mat: Materializer = app.materializer
    call(userController(mail).showImportUsers(Some(contestId)),
      FakeRequest(GET, s"/admin/importusers?contestId=$contestId").signedInAs(admin, Some(contestId))
        .withFlash(flash(after).data.toSeq: _*).withCSRFToken)
  }

  /** The account's invitation entries in the account change log: whether each was mailed. */
  private def invitationEntries(userId: Long): Seq[Option[Boolean]] =
    sql"SELECT mail_sent FROM account_change WHERE user_id = $userId AND field = 'invitation' ORDER BY id"
      .map(_.booleanOpt(1)).list()

  /** The import form's text area's content, as the page has it (HTML-escaped). */
  private def textarea(page: String): String =
    """(?s)<textarea[^>]*id="userstoimport"[^>]*>(.*?)</textarea>""".r.findFirstMatchIn(page).map(_.group(1)).getOrElse(
      "")

  "Import Users" should {
    "add the lines it can, and show each line not added after a redirect, with the reference of its log line" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2)
        val (admin, contestId, otherId) = (ac.admin, ac.contest.getId, ac.contests(1).getId)
        val otherAdmin = account(Unique.email("admin2"), Some(contestId), "admin", verified = true)
        val existing = account(Unique.email("existing"), Some(otherId), "jury", verified = true)
        // an account with a password and no verified email: invited into the contest (O2)
        val invitee = account(Unique.email("invitee"), Some(otherId), "jury")
        val (newTag, plainNew) = (Unique.email("new+tag"), Unique.email("plain-new"))
        val mail = new RecordingMail
        try {
          productionShape() // a new account fails, as on production before V98
          val lines = s"${existing.email}\nСергій Тестовий <$newTag>, User:Bad#name\n\n" +
            s"$plainNew\n${invitee.email}"
          val (posted, log) = accountLog(LogCapture.everyThread) {
            val r = importUsers(mail, admin, contestId, lines, sendInvitation = true)
            status(r)
            r
          }
          val failedLines = log.filter(_.startsWith("user_import_line_failed"))
          val refs = failedLines.flatMap(l => "ref=([0-9a-f]{8})".r.findFirstMatchIn(l).map(_.group(1)))

          // post/redirect/get: the result is the import page's, once, and only for its admin
          val othersPage = contentAsString(importPage(mail, otherAdmin, contestId, posted))
          val page = contentAsString(importPage(mail, admin, contestId, posted))
          val again = contentAsString(importPage(mail, admin, contestId, posted))

          (status(posted) === SEE_OTHER) and
            (redirectLocation(posted) must beSome(s"/admin/importusers?contestId=$contestId")) and
            (flash(posted).data.values.mkString must not(contain(newTag))) and
            (failedLines.size === 2) and (refs.size === 2) and
            (failedLines.head must contain("line=2")) and (failedLines(1) must contain("line=4")) and
            (failedLines.head must contain("error=java.sql.SQLIntegrityConstraintViolationException")) and
            (page must contain(s"Line 2: $newTag: an error on our side (reference ${refs.head}).")) and
            (page must contain(s"Line 4: $plainNew: an error on our side (reference ${refs(1)}).")) and
            (page must contain("Line 2: Bad#name: not an email address or a valid Wikimedia account name.")) and
            // both kinds of lines, both pieces of advice
            (page must contain("Correct the entries that are not valid")) and
            (page must contain("tell whoever runs the jury tool its reference")) and
            // the form again with only the people not added, the name kept
            (textarea(page).linesIterator.toSeq.map(_.trim).filter(_.nonEmpty) must beLike {
              case Seq(named, "Bad#name", `plainNew`) =>
                (named must contain("Сергій Тестовий")) and (named must endWith(s"&lt;$newTag&gt;"))
            }) and
            (page must contain("Existing accounts added to the contest: 1.")) and
            (othersPage must not(contain(newTag))) and
            (again must not(contain(newTag))) and
            (again must contain("Lines not added: 3. Their list is no longer available")) and
            // the lines that could be added are, and committed; one invitation mailed, once; no mail
            // to anyone not added
            (UserContestJdbc.findByUser(existing.getId).map(_.contestId).sorted === Seq(contestId, otherId)) and
            (User.findByEmail(newTag) must beEmpty) and
            (User.findByEmail(plainNew) must beEmpty) and
            (mail.recipients.count(_ == invitee.email) === 1) and
            (mail.recipients must not(containAnyOf(Seq(newTag, plainNew))))
        } finally restore()
      }
    }

    "go back to the users page when every line is added" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val result = importUsers(new RecordingMail, admin, contestId,
          s"${Unique.email("first")}\nUser:Wiki_first${Unique.tag()}")
        (status(result) === SEE_OTHER) and
          (redirectLocation(result) must beSome(s"/admin/users?contestId=$contestId")) and
          (flash(result).get("users-added") must beSome(contain("New accounts: 2.")))
      }
    }
  }

  "the invitation's change log entry" should {
    "say whether the mail went out, written after it" in {
      testDbApp { implicit app =>
        val ac = adminContest(contests = 2)
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        // with a password and no verified email: the role waits for an invitation, kept unsent
        // without "Send an invitation email" (a new account gets none then: nothing to log)
        val waiting = account(Unique.email("waiting"), Some(ac.contests(1).getId), "jury")
        val mailed = Unique.email("mailed")
        val mail = new RecordingMail
        status(add(mail, admin, contestId, mailed, sendInvitation = true)) === SEE_OTHER
        status(add(mail, admin, contestId, waiting.email)) === SEE_OTHER
        (invitationEntries(created(mailed).getId) === Seq(Some(true))) and
          (invitationEntries(waiting.getId) === Seq(Some(false))) and
          (mail.recipients === Seq(mailed))
      }
    }

    "stay, without the flag, if the flag can't be written once the mail is out: the add succeeds" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val flaggedEmail = Unique.email("flagged")
        val mail = new RecordingMail
        val failingFlag = new UserService(mail, app.configuration, passwords = PasswordUse.On, tx = PoolTxRunner,
          links = new RouteAccountLinks) {
          override protected def mailInBackground(send: => Unit): Unit = send
          override protected def recordMailSent(changeId: Long, sent: Boolean): Unit =
            throw new SQLException(s"flag of $flaggedEmail", new IOException("connection reset"))
        }
        val controller = new UserController(app.injector.instanceOf[ControllerComponents], failingFlag,
          app.injector.instanceOf[BlockingExecutionContext], passwords = PasswordUse.On, tx = PoolTxRunner,
          hasher = PasswordHasher.default)
        val (result, entries) = accountLogWithThrowables(LogCapture.everyThread) {
          val r = call(controller.saveUser(),
            FakeRequest(POST, "/users/save").signedInAs(admin, Some(contestId))
              .withFormUrlEncodedBody("id" -> "0", "contest" -> contestId.toString, "fullname" -> "Flagged",
                "email" -> flaggedEmail,
                "roles" -> "jury", "sendInvitation" -> "true").withCSRFToken)
          status(r)
          r
        }
        val flagged = User.findByEmail(flaggedEmail).headOption
        // the account's edit page lists the entry with its mail "not known"
        val editPage = contentAsString(call(controller.editUser(flagged.get.getId, Some(contestId)),
          FakeRequest(GET, s"/users/edit/${flagged.get.getId}?contestId=$contestId").signedInAs(admin, Some(contestId))
            .withCSRFToken))
        val notRecorded = entries.filter(_._1.startsWith("account_change_mail_flag_not_recorded"))
        val logged = entries.flatMap { case (line, trace) => line +: trace.toSeq }.mkString("\n")
        (status(result) === SEE_OTHER) and
          (flagged must beSome) and
          (mail.recipients === Seq(flaggedEmail)) and
          (invitationEntries(flagged.get.getId) === Seq(None)) and
          ("""(?s)<td>Invitation</td>.*?<td>not known</td>""".r.findFirstIn(editPage) must beSome) and
          (notRecorded.size === 1) and
          (notRecorded.head._1 must contain("mailSent=true error=java.sql.SQLException causes=java.io.IOException")) and
          // the exception and its cause, classes and stacks only (R220-1)
          (notRecorded.head._2 must beSome(
            contain("Caused by: java.lang.Exception: java.io.IOException (message not logged)"))) and
          (logged must not(contain(flaggedEmail))) and (logged must not(contain("connection reset")))
      }
    }
  }

  "a non-root admin's add of a new person on production's users table" should {
    "fail before V98, as on production since 26.11" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val admin = ac.admin
        val email = Unique.email("first+tag")
        try {
          productionShape()
          val formUser = User("Сергій Тестовий", email, roles = Set("jury"), contestId = ac.contest.id)
          (userService(new RecordingMail).createNewUser(admin, formUser)(messagesOf) must
            throwA[SQLIntegrityConstraintViolationException](message = "password")) and
            (User.findByEmail(email) must beEmpty)
        } finally restore()
      }
    }

    "after V98, create each account without a password: mail off and on, a wiki account only, and an import" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val (newTag, plain, imported) = (Unique.email("new+tag"), Unique.email("plain"), Unique.email("imported+tag"))
        val wikiPerson = s"Wiki person${Unique.tag()}"
        val mail = new RecordingMail
        try {
          productionShape()
          v98()

          // each answered before the next is sent, as from a browser
          val plusOff = add(mail, admin, contestId, newTag)
          val plusOffStatus = status(plusOff)
          val plainOnStatus = status(add(mail, admin, contestId, plain, sendInvitation = true))
          val wikiOnlyStatus = status(add(mail, admin, contestId, "", wikiAccount = wikiPerson))
          val importedStatus = status(importUsers(mail, admin, contestId, s"Сергій Тестовий <$imported>"))

          val emails = Seq(newTag, plain, imported)
          val wikiUser = User.findByAccount(wikiPerson).headOption
          val accounts = emails.flatMap(User.findByEmail(_).headOption) ++ wikiUser

          (Seq(plusOffStatus, plainOnStatus, wikiOnlyStatus, importedStatus) === Seq.fill(4)(SEE_OTHER)) and
            (accounts.size === 4) and
            (redirectLocation(plusOff) must beSome(s"/admin/users?contestId=$contestId")) and
            (accounts.map(_.password) === Seq.fill(4)(None)) and
            (accounts.forall(a => passwordIsNull(a.getId)) must beTrue) and
            (accounts.map(a => UserContestJdbc.findByUser(a.getId)) ===
              accounts.map(a => Seq(UserContest(a.getId, contestId, "jury")))) and
            (created(newTag).fullname === "Сергій Тестовий") and
            (mail.recipients === Seq(plain))
        } finally restore()
      }
    }
  }
}
