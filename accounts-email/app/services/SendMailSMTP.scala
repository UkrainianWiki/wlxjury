package services

import db.scalikejdbc.User
import play.api.libs.mailer.{Email, MailerClient}

import javax.inject.Inject

/** [[SendMailSMTP]], to an account that has an address: nothing is sent to one without. */
class SMTPOrWikiMail @Inject() (sendMailSMTP: SendMailSMTP) extends SendMail {
  override def sendMail(from: User,
      to: User,
      subject: String,
      message: String): Unit = {
    if (to.email.nonEmpty) sendMailSMTP.sendMail(from, to, subject, message)
  }
}

/** By the mail server of `play.mailer`. */
class SendMailSMTP @Inject() (mailerClient: MailerClient) extends SendMail {

  override def sendMail(fromUser: User,
      toUser: User,
      subject: String,
      message: String): Unit = {
    val email = Email(
      from = s"${fromUser.fullname} <${fromUser.email}>",
      to = Seq(toUser.email),
      subject = subject,
      bodyText = Some(message)
    )
    mailerClient.send(email)
  }
}
