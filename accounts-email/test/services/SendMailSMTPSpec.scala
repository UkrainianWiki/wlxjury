package services

import db.scalikejdbc.User
import org.specs2.mutable.Specification
import play.api.libs.mailer.{Email, MailerClient}
import testkit.ExamplesAtOnce

import scala.collection.mutable.ArrayBuffer

/** What the application's mailer gives to play-mailer, whose client here sends nothing. */
class SendMailSMTPSpec extends Specification with ExamplesAtOnce {

  override protected def parallelReason: String = "pure: each example has a client of its own"

  private class Client extends MailerClient {
    val sent: ArrayBuffer[Email] = ArrayBuffer.empty
    override def send(email: Email): String = {
      sent += email
      "id"
    }
  }

  private val from = User("The Admin", "admin@example.com")

  private def sentTo(to: User): Seq[Email] = {
    val client = new Client
    new SMTPOrWikiMail(new SendMailSMTP(client)).sendMail(from, to, "The subject", "The text")
    client.sent.toSeq
  }

  "the application's mailer" should {

    "send the text to the account's address, from the sender's name and address" in {
      sentTo(User("Juror", "juror@example.com")) === Seq(Email("The subject", "The Admin <admin@example.com>",
        Seq("juror@example.com"), bodyText = Some("The text")))
    }

    "send nothing to an account without an address" in {
      sentTo(User("Placeholder", "")) must beEmpty
    }
  }
}
