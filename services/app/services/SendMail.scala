package services

import db.scalikejdbc.User
import play.api.Configuration

/** How a mail goes out: what is bound for it in `modules.AppModule`. */
trait SendMail {
  def sendMail(from: User, to: User, subject: String, message: String): Unit

  /** Whether the installation sends no mail ([[SendMail.Off]]). [[UserService.mailOn]] is what the services and pages
    * ask.
    */
  def switchedOff: Boolean = false
}

object SendMail {

  val Key = "wlxjury.auth.mail"

  /** The mailer of an installation without mail. Nothing may ask it to send: who would have mailed checks
    * [[UserService.mailOn]] first, and a place that doesn't is an error, never an answer that the mail went out.
    */
  object Off extends SendMail {
    override def switchedOff: Boolean = true
    override def sendMail(from: User, to: User, subject: String, message: String): Unit =
      throw new IllegalStateException(s"$Key is off: no mail is sent")
  }

  /** Whether `wlxjury.auth.mail` is on, as it is when absent. Throws, failing the start, on a value other than `on`
    * and `off` ([[db.scalikejdbc.PasswordUse.from]] refuses a misspelt key).
    */
  def isOn(configuration: Configuration): Boolean =
    configuration.getOptional[String](Key) match {
      case None | Some("on") => true
      case Some("off")       => false
      case Some(other)       => throw new IllegalArgumentException(s"$Key must be on or off, not '$other'")
    }
}
