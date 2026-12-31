package views

import controllers.RoundList
import db.scalikejdbc.{MonumentJdbc, PoolTxRunner, Round, RoundCriterion, User}
import services.GalleryService
import services.RoundLineage.Lineage
import ua.org.wikimedia.wlx.jury.Criterion

/** What the navbar's menus read from the database (navbar.scala.html), read once for a page by [[NavbarFacts.load]]
  * (main and mainAdmin), so that the navbar renders values (CLAUDE.md, Conventions: templates get ready values).
  * Each fact is read only where the navbar shows what reads it, as the template read it before; elsewhere it is empty.
  *
  * @param othersVotesVisible
  *   whether the viewer sees other jurors' votes in the page's round
  *   ([[services.GalleryService.othersVotesVisible]], the conflict-of-interest rule): the organisers' bar
  *   ([[NavbarFacts.staffBarMayShow]])
  * @param lineage
  *   the contest's tracks, which group the round menu ([[TrackChip.menuLineage]])
  * @param jurorRounds
  *   of the page's rounds, those the shown list's juror (another than the viewer) is a juror of
  *   ([[db.scalikejdbc.User.roundsJuredIn]]): the round menu opens their votes only there
  * @param ownVotesOnlyRounds
  *   of the page's rounds, the open ones the viewer judges ([[services.GalleryService.ownVotesOnlyRounds]]): the
  *   round menu opens their own votes there
  * @param roundJurors
  *   the round's jurors, the organisers' juror menu ([[db.scalikejdbc.User.findRoundJurorsToView]])
  * @param contestHasRound
  *   whether the contest has a round, for the Pages menu's Statistics where the page's rounds have none of it
  * @param monumentListed
  *   whether a monument list has a row of the list's monument filter, which the monument chip links
  * @param criterion
  *   the criterion of the page's round where it has one alone (a round of one criterion, rated as a rated round:
  *   [[db.scalikejdbc.Round.singleCriterion]]), named beside the round's name (the own-gallery plan's §3.1)
  */
final case class NavbarFacts(
    othersVotesVisible: Boolean = false,
    lineage: Option[Lineage] = None,
    jurorRounds: Set[Long] = Set.empty,
    ownVotesOnlyRounds: Set[Long] = Set.empty,
    roundJurors: Seq[User] = Nil,
    contestHasRound: Boolean = false,
    monumentListed: Boolean = false,
    criterion: Option[Criterion] = None)

object NavbarFacts {

  val Empty: NavbarFacts = NavbarFacts()

  /** The juror's bar: the viewer's own gallery (or, for a juror of the round, all the jurors' votes). */
  def jurorBar(user: User, asUserId: Long, round: Round): Boolean =
    (asUserId == 0 || user.id.contains(asUserId)) && round.roles.intersect(user.roles).nonEmpty

  /** The organisers' bar before its one fact ([[NavbarFacts.othersVotesVisible]]): for those who may see the round's
    * results and aren't in the juror's bar, on a round's list (another juror's votes, all of them, or their own files);
    * not on the round's statistics, whose page has no list.
    */
  def staffBarMayShow(user: User, asUserId: Long, listShown: Boolean, round: Round): Boolean =
    user.canViewOrgInfo(round) && !jurorBar(user, asUserId, round) && (listShown || !user.id.contains(asUserId))

  /** The navbar's facts for `user` on a page: its arguments are the navbar's own. Signed out (`user` null): none. */
  def load(
      user: User,
      asUserId: Long,
      selectedRound: Option[Round],
      rounds: Seq[Round],
      list: Option[RoundList],
      contestId: Option[Long],
      pageRound: Option[Round]): NavbarFacts =
    if (user == null) Empty
    else {
      // the list the bar shows (navbar's shownList): its juror
      val shownViewer = list.fold(asUserId)(_.asUserId)
      val staffMay = selectedRound.filter(staffBarMayShow(user, asUserId, list.isDefined, _))
      // the round menu's condition (navbar's filterGroup): the organisers' bar, or the juror's bar for one who sees
      // the round's organiser info or has more than one round (root who judges the round, the juror's own lists)
      val jurorMenu = selectedRound.exists(r =>
        jurorBar(user, asUserId, r) && (user.canViewOrgInfo(r) || rounds.size > 1))
      val statOfRound = selectedRound.orElse(pageRound).exists(user.canViewOrgInfo)
      val monumentId = list.flatMap(_.monument)
      // the tracks of the round menu, where it may show (TrackChip.menuLineage reads them only for one who sees the
      // round's organiser info)
      val lineageMay = (staffMay.isDefined || jurorMenu) &&
        selectedRound.exists(r => rounds.nonEmpty && user.canViewOrgInfo(r))
      // the contest of the Pages menu's Statistics, where the page's rounds have none of it
      val statsContest = contestId.filter(c =>
        !statOfRound && user.canViewContestStats(c) && !rounds.exists(_.contestId == c))
      // a round with criteria, not two or more as the page read them (Round.criterionIds, read only by the galleries
      // and the large view: elsewhere empty), whose criterion the bar may name: beside the round's name (navbar's
      // filterGroup: for one who neither sees its organiser info nor has another round), or beside the round menu
      // (the juror's bar's, or the organisers' bar's once its others' votes are read below)
      val criteriaRound = selectedRound.filter(r => r.hasCriteria && r.criterionIds.sizeIs <= 1)
      val roundNamed = criteriaRound.exists(r => !(user.canViewOrgInfo(r) || rounds.size > 1))
      val criterionMay = roundNamed || jurorMenu || staffMay.isDefined
      // the navbar's reads in one read, after the page's own, and only where a fact shown needs the database
      val needsRead = staffMay.isDefined || (jurorMenu && !user.id.contains(shownViewer)) || monumentId.isDefined ||
        lineageMay || statsContest.isDefined || (criteriaRound.isDefined && criterionMay)
      val (others, jurorRounds, ownVotesOnlyRounds, roundJurors, monumentListed, lineage, contestHasRound, criterion) =
        if (!needsRead) (false, Set.empty[Long], Set.empty[Long], Seq.empty[User], false, None, false, None)
        else PoolTxRunner.read { implicit s =>
          val others = staffMay.exists(GalleryService.othersVotesVisible(user, _))
          val roundMenu = others || jurorMenu
          (others,
            if (roundMenu && shownViewer != 0 && !user.id.contains(shownViewer))
              User.roundsJuredIn(shownViewer, rounds.flatMap(_.id))
            else Set.empty[Long],
            if (roundMenu && !user.id.contains(shownViewer)) GalleryService.ownVotesOnlyRounds(user, rounds)
            else Set.empty[Long],
            if (others) selectedRound.toSeq.flatMap(r => User.findRoundJurorsToView(r.getId)) else Seq.empty[User],
            monumentId.exists(id => MonumentJdbc.find(id).isDefined),
            if (roundMenu && lineageMay) TrackChip.menuLineage(user, selectedRound, rounds) else None,
            statsContest.exists(Round.countByContest(_) > 0),
            criteriaRound.filter(_ => roundNamed || roundMenu).flatMap(r =>
              RoundCriterion.ofRound(r.getId) match {
                case Seq(only) => Some(only)
                case _         => None
              }))
        }
      NavbarFacts(
        othersVotesVisible = others,
        lineage = lineage,
        jurorRounds = jurorRounds,
        ownVotesOnlyRounds = ownVotesOnlyRounds,
        roundJurors = roundJurors,
        contestHasRound = contestHasRound,
        monumentListed = monumentListed,
        criterion = criterion
      )
    }
}
