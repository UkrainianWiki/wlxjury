package services

import db.scalikejdbc.{ContestJuryJdbc, ContestThumbSizes, TxRunner}
import org.intracer.wmua.{ContestJury, ThumbSizes}
import org.scalawiki.MwBot
import org.scalawiki.dto.Namespace
import org.scalawiki.wlx.CountryParser
import org.scalawiki.wlx.dto.Contest
import services.series.ContestSeries
import spray.util.pimpFuture

import javax.inject.Inject

class ContestService @Inject() (val commons: MwBot, tx: TxRunner) {

  def importContests(formContest: String, actorId: Option[Long] = None): Iterable[ContestJury] = {
    val imported =
      if (formContest.startsWith("Commons:")) {
        importListPage(formContest)
      } else {
        importCategory(formContest)
      }

    val existing = ContestJuryJdbc
      .findAll()
      .map(c => s"${c.name}/${c.year}/${c.country}")
      .toSet
    val newContests = imported
      .filterNot(c => existing.contains(s"${c.contestType.name}/${c.year}/${c.country.name}"))

    newContests.map { contest =>
      val contestJury = ContestJury(
        id = None,
        name = contest.contestType.name,
        year = contest.year,
        country = contest.country.name,
        images = Some(
          s"Category:Images from ${contest.contestType.name} ${contest.year} in ${contest.country.name}"
        ),
        monumentIdTemplate = contest.uploadConfigs.headOption.map(_.fileTemplate),
        campaign = Some(contest.campaign)
      )
      createContest(contestJury, actorId, "import")
    }
  }

  def importListPage(pageName: String): Seq[Contest] = {
    val wiki = commons.pageText(pageName).await
    CountryParser.parse(wiki)
  }

  def importCategory(categoryName: String): Iterable[Contest] = {
    val pages =
      commons.page(categoryName).categoryMembers(Set(Namespace.CATEGORY)).await

    pages.flatMap(p => CountryParser.fromCategoryName(p.title)) ++
      CountryParser
        .fromCategoryName(categoryName)
        .filter(_.country.name.nonEmpty)
  }

  /** Adds the contest; with its creator (root; `how`: the add form, an import, the API), records
    * its creation (V109: `created_at`, `created_by` and a `contest_change` row), in one transaction. Its thumbnail
    * size scheme is [[ContestService.NewContestThumbSizes]]; a scheme cached for its id before (a page asked for a
    * contest not found: legacy) is dropped once it commits (db practices §3.4).
    */
  def createContest(contest: ContestJury, actorId: Option[Long] = None, how: String = "api"): ContestJury = {
    val added = tx.localTx { implicit session =>
      val created = ContestJuryJdbc.create(
        contest.id,
        contest.name,
        contest.year,
        contest.country,
        contest.images,
        // none, whatever the caller sent: a contest's category is its own, given by its first
        // import (ImageService.importFiles), never another contest's (security.data.CategoryOwnershipGuardSpec)
        None,
        contest.monumentIdTemplate,
        contest.campaign
      )
      ContestJuryJdbc.setThumbSizes(created.getId, ContestService.NewContestThumbSizes): Unit
      actorId.foreach(ContestSeries.recordCreated(created, _, how))
      created
    }
    ContestThumbSizes.invalidate(added.getId)
    added
  }

  /** Updates the contest's identity and settings (the API's, root's): refused (`Left`, a message
    * key) if the contest is in a series its new type or country no longer fits, or the new year is
    * taken there (contest series plan §3.1); an identity change is logged (`identity`) with the
    * actor.
    */
  def updateContest(contest: ContestJury, actorId: Option[Long] = None): Either[String, Unit] =
    contest.id.fold[Either[String, Unit]](Left("error.contest.not.found")) { id =>
      ContestSeries.editIdentity(id, contest, actorId) { implicit session =>
        ContestJuryJdbc.updateIdentity(id, contest)
      }.left.map(k => if (k == "contest.not.found") "error.contest.not.found" else k)
    }

  def findContests(): List[ContestJury] = {
    ContestJuryJdbc.findAll() // .map(_.copy(messages = applicationMessages))
  }

  def getContest(id: Long): Option[ContestJury] = {
    ContestJuryJdbc.findById(id)
  }

}

object ContestService {

  /** A new contest's thumbnail size scheme: Wikimedia's own widths from the own-gallery plan's G-3 on (Q10, §3.5).
    * The column's default (V127) stays `legacy`, the scheme of every existing contest and of a contest an older
    * binary adds; root switches a contest back on its images page (ThumbSwitchService.switchBack).
    */
  val NewContestThumbSizes: ThumbSizes = ThumbSizes.Standard
}
