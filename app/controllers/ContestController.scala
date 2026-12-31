package controllers

import db.scalikejdbc.{ContestJuryJdbc, SeriesJdbc, TxRunner, User}
import org.scalawiki.MwBot
import org.scalawiki.wlx.CampaignList
import org.scalawiki.wlx.dto.{Contest, ContestType, Country, NoAdmDivision}
import play.api.Configuration
import play.api.data.Form
import play.api.data.Forms._
import play.api.i18n.I18nSupport
import play.api.mvc.{ControllerComponents, RequestHeader}
import services.ContestService
import services.imports.{AnonymousBots, WikiTitle}
import services.regions.RegionScheme
import services.series.ContestReuse
import ua.org.wikimedia.wlx.jury.ContestJury

import javax.inject.Inject
import scala.concurrent.Future

class ContestController @Inject() (
    val commons: MwBot,
    cc: ControllerComponents,
    contestService: ContestService,
    config: Configuration,
    tx: TxRunner
) extends SecuredController(cc)
    with I18nSupport {

  def fetchContests(
      contestType: Option[String],
      year: Option[Int],
      country: Option[String]
  ): Future[Iterable[Contest]] = {
    // CampaignList's bot is scalawiki's default commons one: make sure it is the anonymous one
    AnonymousBots.seed()
    if (contestType.isEmpty) {
      CampaignList.yearsContests()
    } else {
      (for (ct <- contestType; y <- year) yield {
        val contest = Contest(ContestType.byCode(ct).get, NoAdmDivision, y)
        CampaignList.contestsFromCategory(contest.imagesCategory)
      }).getOrElse(Future.successful(Nil))
    }
  }

  /** The contests page, root's: the contests of the Type, Country, Year and Order menus
    * ([[ContestsFilter]]; by default those of the latest year of the contests, oldest first).
    */
  def list(contestType: Option[String], year: Option[String], country: Option[String], order: Option[String],
      series: Option[String], status: Option[String]) =
    withAuth(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
      val (bar, info) = listPage(ContestsFilter.of(contestType, year, country, order, series, status))

      Ok(
        views.html.contests(
          user,
          bar.shown,
          editContestForm,
          importContestsForm,
          Some(bar),
          info
        )
      )
    }

  private val reuseSettings = ContestReuse.Settings(config)

  /** The contests page's list and menus with this filter, the countries named in the request's language, and its series
    * columns ([[ContestsSeriesInfo]]): the page's reads in one read.
    */
  private def listPage(filter: ContestsFilter)(implicit
      request: RequestHeader): (ContestsFilterBar, ContestsSeriesInfo) =
    tx.read { implicit s =>
      val bar = ContestsFilterBar(filter, f => f.addTo(routes.ContestController.list().url), ContestJuryJdbc.findAll(),
        request2Messages(request).lang.locale, SeriesJdbc.findAll())
      (bar, ContestsSeriesInfo.of(bar.shown, bar.contests, reuseSettings))
    }

  /** Adds a contest; then the list in the new contest's year, with the type, country and order the
    * add form carried (ContestsFilter.fromForm) where the new contest is of them, so it is listed.
    */
  def saveContest() = withAuth(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
    val form = request.body.asFormUrlEncoded.getOrElse(Map.empty)
    val carried = ContestsFilter.fromForm(name => form.get(name).flatMap(_.headOption))
    editContestForm
      .bindFromRequest()
      .fold(
        formWithErrors => {
          val (bar, info) = listPage(carried)
          BadRequest(
            views.html.contests(
              user,
              bar.shown,
              formWithErrors,
              importContestsForm,
              Some(bar),
              info
            )
          )
        },
        formContest => {
          // outside a series a duplicate name, year and country is only a warning (plan §3.1)
          val duplicate = contestService.findContests().find(c =>
            c.name.trim.equalsIgnoreCase(formContest.name.trim) && c.year == formContest.year &&
              c.country.trim.equalsIgnoreCase(formContest.country.trim))
          val added = contestService.createContest(formContest, Some(user.getId), "form")
          val back = Redirect(ContestsFilter.afterAdd(carried, added).addTo(routes.ContestController.list().url))
          duplicate.fold(back)(d => back.flashing("contest-duplicate" -> d.getId.toString))
        }
      )
  }

  def importContests() = withAuth(rolePermission(Set(User.ROOT_ROLE))) { user => implicit request =>
    importContestsForm
      .bindFromRequest()
      .fold(
        formWithErrors => {
          val (bar, info) = listPage(ContestsFilter.Default)
          BadRequest(
            views.html.contests(
              user,
              bar.shown,
              editContestForm,
              formWithErrors,
              Some(bar),
              info
            )
          )
        },
        formContest => {
          // the imported contests' year if they share one, else all years, so they are listed
          val imported = contestService.importContests(formContest, Some(user.getId))
          Redirect(ContestsFilter.afterImport(imported).addTo(routes.ContestController.list().url))
        }
      )
  }

  /** The round form uses the same campaign/country resolution as the gallery's [[RegionScheme]]. */
  def regions(contestId: Long): Map[String, String] = {
    ContestJuryJdbc
      .findById(contestId)
      .filter(c => RegionScheme.of(c).country.exists(_.code == Country.Ukraine.code))
      .map(_ => KOATUU.regions)
      .getOrElse(Map.empty)
  }

  val editContestForm = Form(
    mapping(
      "id" -> optional(longNumber),
      // the texts at most their columns' lengths (contest_jury, V4, V36): a longer one is a field error
      "name" -> nonEmptyText.verifying(ColumnLength(ContestJuryJdbc.NameMaxLength)),
      "year" -> number,
      "country" -> nonEmptyText.verifying(ColumnLength(ContestJuryJdbc.CountryMaxLength)),
      "images" -> WikiTitle.optionalMapping,
      "monumentIdTemplate" -> optional(text.verifying(ColumnLength(ContestJuryJdbc.MonumentIdTemplateMaxLength))),
      "greetingText" -> optional(text),
      "useGreeting" -> boolean,
      "campaign" -> optional(text.verifying(ColumnLength(ContestJuryJdbc.CampaignMaxLength)))
    )(
      (
          id,
          name,
          year,
          country,
          images,
          monumentIdTemplate,
          greetingText,
          useGreeting,
          campaign
      ) =>
        ContestJury(
          id,
          name,
          year,
          country,
          images,
          None,
          monumentIdTemplate,
          Greeting(greetingText, useGreeting),
          campaign
        )
    )((c: ContestJury) =>
      Some(
        c.id,
        c.name,
        c.year,
        c.country,
        c.images,
        c.monumentIdTemplate,
        c.greeting.text,
        c.greeting.use,
        c.campaign
      )
    )
  )

  val importContestsForm = Form(
    single(
      "source" -> nonEmptyText
    )
  )
}
