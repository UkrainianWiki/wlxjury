package controllers

import db.scalikejdbc.{CriterionJdbc, TxRunner, User}
import play.api.Logging
import play.api.data.Form
import play.api.data.Forms._
import play.api.i18n.{I18nSupport, Messages}
import play.api.mvc.{ControllerComponents, EssentialAction, RequestHeader, Result}
import services.CriteriaSwitch
import ua.org.wikimedia.wlx.jury.Criterion

import javax.inject.Inject

/** The global criteria catalogue (U3, V83): its list, and adding a criterion to it, which
  * every contest's round form then offers. For root and the admins of the session's contest
  * (or of `contestId`, which also picks the page's contest): the catalogue belongs to no
  * contest, so any contest's admin may add to it. Nobody changes or removes an entry here:
  * rounds of every contest and their rates refer to it. A criterion added gets a message key
  * of its own ([[Criterion.customKey]]), shown by its fallback text until translated.
  *
  * Criteria turned off ([[services.CriteriaSwitch]]): both answer 404 to those the permission lets in (the others
  * as before: the sign-in page, 403), and nothing is added.
  */
class CriteriaController @Inject() (cc: ControllerComponents, criteriaSwitch: CriteriaSwitch, tx: TxRunner)
    extends SecuredController(cc) with I18nSupport with Logging {

  import CriteriaController.addForm

  def list(contestId: Option[Long] = None): EssentialAction =
    withAuth(contestPermission(User.ADMIN_ROLES, contestId, derived = true)) { user => implicit request =>
      if (!criteriaSwitch.enabled) turnedOff(user)
      else {
        val catalogue = tx.read(implicit s => CriterionJdbc.all())
        Ok(views.html.criteriaCatalogue(user, catalogue, addForm, contestId.orElse(user.currentContest)))
      }
    }

  def add(contestId: Option[Long] = None): EssentialAction =
    withAuth(contestPermission(User.ADMIN_ROLES, contestId, derived = true)) { user => implicit request =>
      if (!criteriaSwitch.enabled) turnedOff(user)
      else {
        val pageContest = contestId.orElse(user.currentContest)
        // the action's read, before the form is bound and the criterion added
        val catalogue = tx.read(implicit s => CriterionJdbc.all())
        def refused(form: Form[String]) =
          BadRequest(views.html.criteriaCatalogue(user, catalogue, form, pageContest))
        addForm.bindFromRequest().fold(
          refused,
          name =>
            if (CriteriaController.named(catalogue, name))
              refused(addForm.fill(name).withError("name", CriterionJdbc.AddRefusal.Exists.messageKey))
            else
              CriterionJdbc.add(name, user.id) match {
                case Left(refusal)    => refused(addForm.fill(name).withError("name", refusal.messageKey))
                case Right(criterion) =>
                  logger.info(s"Criterion ${criterion.id} added to the catalogue by user ${user.getId}")
                  Redirect(routes.CriteriaController.list(contestId)).flashing("success" -> criterion.id.toString)
              }
        )
      }
    }

  /** Criteria turned off: the catalogue is not found. */
  private def turnedOff(user: User)(implicit request: RequestHeader): Result =
    NotFound(views.html.errorPage(Some(user), "error.title", "error.not.found"))
}

object CriteriaController {

  /** A new criterion's name: its fallback text, trimmed. */
  val addForm: Form[String] = Form(
    single(
      "name" -> text
        .transform[String](_.trim, identity)
        .verifying("error.required", _.nonEmpty)
        .verifying("error.criteria.name.length", _.length <= Criterion.MaxNameLength)
    )
  )

  /** Whether a criterion of the catalogue has that name, as shown in the viewer's language
    * or as its fallback text, ignoring case: the round form would list two of one name.
    */
  def named(catalogue: Seq[Criterion], name: String)(implicit messages: Messages): Boolean =
    catalogue.exists(c => c.name.equalsIgnoreCase(name) || c.fallbackName.equalsIgnoreCase(name))
}
