package services

import db.scalikejdbc.User

/** How a mail goes out: what is bound for it in `modules.AppModule`. */
trait SendMail {
  def sendMail(from: User, to: User, subject: String, message: String): Unit
}
