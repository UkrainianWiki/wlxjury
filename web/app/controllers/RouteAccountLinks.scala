package controllers

import services.AccountLinks

/** The account links' pages by the application's routes. */
class RouteAccountLinks extends AccountLinks {
  override def signIn: String = routes.LoginController.index.url
  override def invitation(token: String): String = routes.LoginController.invitation(token).url
  override def emailConfirm(token: String): String = routes.LoginController.emailConfirmPage(token).url
}
