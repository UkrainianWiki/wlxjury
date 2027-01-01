package controllers

import db.scalikejdbc.{ContestJuryJdbc, Round, RoundChanges, RoundImageJdbc, User}
import flow.{Availability, Phase, RoundActions, RoundFacts, Viewer}
import play.api.libs.typedmap.TypedKey
import play.api.mvc.RequestHeader
import scalikejdbc.DBSession
import services.distribution.{RoundDistributionHandler, RoundJobGate, RoundSourceSnapshot}
import ua.org.wikimedia.wlx.jury.ContestJury

/** File rules, the round's first tab (design D, step 5; task B3 of
  * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): its sections, each open (its fields in the round form)
  * where `flow.RoundActions` offers the section's action, read (its values as rows, [[views.RoundInfoRows]]) with the
  * action's reason where it refuses it, read where it hides it. An organizer reads every section, with no form; those
  * who administer the round get the round form with each open section in it while the round is set up or created, and,
  * once it is given out, each open section as a form of its own ([[forms]]; task B5): Name and track, Which files (to
  * the preview), Conflicts of interest and New and extra files.
  *
  * @param round    the round
  * @param rounds   its contest's rounds (the previous rounds' names, the track)
  * @param phase    its phase, read once by the page ([[RoundPhases.reading]])
  * @param sections each section's action's availability for the viewer ([[RoundRulesPage.availability]])
  * @param source   the round's file source in one line
  * @param snapshot the round's settings as the change log stores them (the read rows' values)
  * @param disqualified its files disqualified (`round_image`), the conflicts' section's link to Matching files'
  *                     Disqualified tab; none while its files are being found
  * @param administers   the viewer administers the round (an admin, root: the round form's page), whom a hidden files
  *                     action of a round still set up is explained ([[reason]])
  * @param contestRetired its contest is retired: a given-out round's Which files read, for those who administer it,
  *                     says so ([[reason]], the old source edit page's own key)
  */
final case class RoundRulesPage(
    round: Round,
    rounds: Seq[Round],
    phase: Phase,
    sections: Map[String, Availability],
    source: Option[RoundSourceSnapshot.Summary],
    snapshot: RoundChanges.Snapshot,
    disqualified: Option[Int] = None,
    administers: Boolean = false,
    contestRetired: Boolean = false
) {
  import RoundRulesPage._

  /** The section is open: its fields, in the round form or (given out, [[forms]]) its own form. */
  def open(section: String): Boolean = sections.get(section).contains(Availability.Offered)

  /** Each section its own form (task B5 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, question B1): for
    * those who administer a round given out. While the round is set up or created, one form.
    */
  def forms: Boolean = givenOut && administers

  /** Every section read: nothing on the page posts (an organizer). */
  def allRead: Boolean = !Sections.filterNot(_ == Cache).exists(open)

  /** The reason the section's action is refused, its message key. Its files' action hidden while the round is still set
    * up (its files being matched, or votes in a round held in review), for one who administers it: the old form's
    * sentence, [[RoundEditState.FiltersLockedKey]] (the filters change only while the round waits for review, with no
    * votes and no job running); a round given out of a retired contest, the source edit page's own answer,
    * [[RoundSourcePreviewController.RetiredKey]]; an organizer, offered nothing anywhere, none.
    */
  def reason(section: String): Option[String] = sections.get(section) match {
    case Some(Availability.Refused(k))                                                      => Some(k)
    case Some(Availability.Hidden) if section == Files && administers && Phase.setup(phase) =>
      Some(RoundEditState.FiltersLockedKey)
    // a round given out of a retired contest: what the source edit page answered (task B5's fix round, F7)
    case Some(Availability.Hidden) if section == Files && administers && givenOut && contestRetired =>
      Some(RoundSourcePreviewController.RetiredKey)
    case _ => None
  }

  /** A round past its setup and its creation: given out, held or frozen. */
  def givenOut: Boolean = !Phase.setup(phase) && !Phase.creating(phase)

  /** The round's previous rounds (the source's and the vote filters'), in the order stored, those still there. */
  def previous: Seq[Round] = round.previousIds.flatMap(p => rounds.find(_.id.contains(p)))

  /** The rounds whose files it leaves out ("Leave out files in rounds", V95), those still there. */
  def excluded: Seq[Round] = round.excludeRounds.flatMap(p => rounds.find(_.id.contains(p)))
}

object RoundRulesPage {

  val Name = "name"
  val Files = "files"
  val Coi = "coi"
  val NewFiles = "new-files"
  val Cache = "cache"

  /** The sections, in their order on the page. */
  val Sections: Seq[String] = Seq(Name, Files, Coi, NewFiles, Cache)

  /** A section's id, its fragment (`#round-rules-files`). */
  def anchor(section: String): String = s"round-rules-$section"

  /** The heading's message key of each section (the conflicts' and the cache's their old headings'). */
  def headingKey(section: String): String = section match {
    case Coi   => "coi.files"
    case Cache => "local.image.cache"
    case other => s"round.rules.section.$other"
  }

  /** The keys the sections show besides their actions' reasons (the messages files' completeness check). */
  val Keys: Seq[String] = Sections.map(headingKey) :+ "round.info.files.dq"

  /** The old round form's `section` a link may still name (the retired `…/edit`, Round info's Edit links before
    * design D's step 5): `files` opens the files section's filters here; `rating` is no longer on this page, its
    * rating is Jurors and voting's Rating section (question B3), where the retired address sends it.
    */
  val OldSections: Set[String] = Set(Files, "rating")

  /** The section a link names with `?section=` that this page opens: the filters (`files`). */
  def opened(request: RequestHeader): Option[String] = request.getQueryString("section").filter(_ == Files)

  /** Each section's action, by the plan's task B3: the name, the conflicts of interest and the new files the round
    * form's own button (Re-apply where its filters can be re-applied, else Save); the files Re-apply while the round is
    * set up, the form's button while it is created, "Preview the change" once given out; the cache its start.
    */
  def availability(phase: Phase, viewer: Viewer, facts: RoundFacts): Map[String, Availability] = {
    val actions = RoundActions.of(phase, viewer, facts)
    val button = if (actions("round-form-reapply") == Availability.Offered) actions("round-form-reapply")
    else actions("round-form-save")
    if (Phase.setup(phase) || Phase.creating(phase))
      Map(Name -> button, Files -> (if (Phase.setup(phase)) actions("round-form-reapply") else button), Coi -> button,
        NewFiles -> button, Cache -> actions("round-cache-start"))
    // given out, each section's own button (task B5): the name's Save, "Preview the change", the conflicts' own Save,
    // "Give out the files"
    else
      Map(Name -> actions("round-form-save"), Files -> actions("round-source-preview-submit"),
        Coi -> actions("round-coi-save"),
        NewFiles -> actions("round-new-files"), Cache -> actions("round-cache-start"))
  }

  /** The sections of a round given out that post to the round form's save (`RoundController.saveRound`, with
    * [[SectionField]]), and the fields each saves: a POST changes its section's fields only, the rest kept as stored
    * (task B5). Which files posts to the preview, which takes the source and filter fields only
    * (RoundSourcePreviewController.FilterKeys).
    */
  val SavedFields: Map[String, Set[String]] = Map(
    Name -> Set("name", "trackLabel", "trackShown"),
    Coi -> Set("excludeCoi"),
    NewFiles -> Set("fileList", "extrasToContest", "extrasToContestConfirmed", "newImages", "topUpWaiting"))

  /** The field naming the section a form of a round given out posts. */
  val SectionField = "section"

  /** The section a POST names, if it names exactly one of [[SavedFields]], as written: a repeated `section` (no form
    * of the page posts two) names none, as an unknown one does (task B5's fix round, F9).
    */
  def postedSection(data: Map[String, Seq[String]]): Option[String] =
    data.get(SectionField).collect { case Seq(one) => one }.filter(SavedFields.contains)

  /** What a refused POST of File rules shows again: the section that posted it (its errors in it), or a post that
    * named no section of a round given out ([[Stale]]: an old tab, the setup's form of a round given out since).
    */
  val Posted: TypedKey[String] = TypedKey[String]("roundRulesPosted")

  /** [[Posted]]'s value for a post without a section of a round given out. */
  val Stale = "stale"

  /** Its reason: the round given out since the page was opened, nothing saved. */
  val StaleKey = "round.rules.stale"

  /** "Give out the files" with nothing ticked or listed: refused, nothing written. */
  val NothingKey = "round.new.files.nothing"

  /** The fields a section's form shows posted values of (its own, and Which files' source and filters). */
  def shownFields(section: String): String => Boolean =
    if (section == Files) RoundSourcePreviewController.isFilterKey
    else if (section == Stale) k => SavedFields.values.exists(_(k)) || RoundSourcePreviewController.isFilterKey(k)
    else SavedFields.getOrElse(section, Set.empty[String])

  /** The facts the sections' actions look at, from what the round form read already (no statement): the contest's
    * retired flag; the form's own state ([[RoundEditState]]: a re-apply allowed, `reapply`, is RoundService.reapplyable;
    * the source's state beside it, `sourceEdit`, is RoundSourcePreviewController.sourceEditState; a change half
    * applied); a job on the round's key from the phase's reading.
    */
  def factsOf(round: Round, edit: RoundEditState, contestRetired: Boolean, reading: RoundPhases.Reading,
      hasJurors: Boolean = true): RoundFacts =
    RoundFacts(
      contestRetired = contestRetired,
      hasJurors = hasJurors,
      coiLeftOut = round.excludeCoi,
      busy = reading.latestJob.exists(j =>
        j.isActive && j.dedupeKey.contains(RoundDistributionHandler.dedupeKey(round.getId))),
      halfApplied = edit.halfApplied.map(RoundJobGate.keyOf),
      realAdmin = contestRetired || edit.sourceEdit.isDefined || !RoundEditState.givenOut(round),
      hasVotes = !edit.reapply,
      failedListCreation = edit.reapply,
      inReview = round.inReview
    )

  /** The page of `round` for one who administers it, from the round form's reads ([[RoundController]]'s form view). */
  def forForm(round: Round, rounds: Seq[Round], viewer: Viewer, edit: RoundEditState, contestRetired: Boolean,
      reading: RoundPhases.Reading, source: Option[RoundSourceSnapshot.Summary], disqualified: Option[Int],
      hasJurors: Boolean = true): RoundRulesPage =
    RoundRulesPage(round, rounds, reading.phase,
      availability(reading.phase, viewer, factsOf(round, edit, contestRetired, reading, hasJurors)),
      source, RoundChanges.values(round, Nil), disqualified,
      administers = viewer == Viewer.Admin || viewer == Viewer.Root,
      contestRetired = contestRetired)

  /** The page of `round` read only, for one who sees its organizer info but does not administer it (an organizer: every
    * action hidden), with the phase's `reading`, its files by status (`counts`) and the contest's `rounds` the page read.
    */
  def forReader(round: Round, rounds: Seq[Round], reading: RoundPhases.Reading, counts: Map[String, Int])(implicit
      session: DBSession): RoundRulesPage =
    RoundRulesPage(round, rounds, reading.phase, availability(reading.phase, Viewer.Organizer, RoundFacts()),
      RoundSourceSnapshot.summariesForIn(Seq(round)).get(round.getId), RoundChanges.values(round, Nil),
      Option.when(reading.phase != Phase.Matching)(counts.getOrElse(RoundImageJdbc.Status.Dq, 0)))

  /** Whether `user` reads `round`'s files' disqualified ones on Matching files' Disqualified tab. */
  def mayOpenDisqualified(user: User, round: Round): Boolean = user.canViewRoundConflicts(round.contestId)

  /** The contest's retired flag, from the contest the page read (None: read it, in the page's read). */
  def retired(contest: Option[ContestJury], round: Round)(implicit session: DBSession): Boolean =
    contest.fold(ContestJuryJdbc.findById(round.contestId)(session).exists(_.retired))(_.retired)
}
