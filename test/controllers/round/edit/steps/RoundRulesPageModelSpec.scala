package controllers
package round.edit.steps

import db.scalikejdbc.{Round, RoundChanges}
import flow.models.AsBuilt
import flow.{Availability, Button, Phase, RoundActions, RoundFacts, Viewer}
import org.specs2.mutable.Specification
import play.api.libs.json.Json
import play.api.test.FakeRequest
import scalikejdbc.{DBSession, NoSession}
import services.distribution.RoundRebalanceHandler
import services.distribution.{RoundDistributionHandler, RoundMembershipHandler, RoundQuorum}
import services.jobs.{Job, JobStatus}
import ua.org.wikimedia.wlx.jury.ContestJury

import java.time.Instant

/** File rules' page model, [[controllers.RoundRulesPage]] (design D, step 5; tasks B3 and B5 of
  * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md), from values, with no app and no database (testing practices
  * §1.6): for a round of every phase (`flow.Phase.all`), each viewer (`flow.Viewer.all`) and the facts the actions read
  * (the favourable case and each fact turned against it), which section is open, which read, and the reason a read one
  * shows; the page's own values (its sections, the fields a section's POST saves, the facts it reads from the round form's
  * state). The answers of the actions themselves are `flow.RoundActionsSpec`'s: here each section follows its action, as
  * `flow.RoundActions.of` gives it, and the actions a section names are the flow model's File rules buttons.
  *
  * The page's spec, `RoundRulesPageSpec`, keeps what needs the app (the POSTs, the redirects of the retired addresses);
  * `RoundRulesPageReadSpec` the authorization and the wiring: each page shows what this model gives for the facts the
  * round's database reads, for a round of every phase and every account.
  */
class RoundRulesPageModelSpec extends Specification {
  sequential

  import RoundRulesPage._

  private val ContestId = 5L
  private val RoundId = 7L

  private val Reapply = "round-form-reapply"
  private val Save = "round-form-save"

  /** Each section's action (the plan's task B3, and B5 once given out), as the flow model's buttons: the first of them
    * the actions offer, else the last. While the round is set up, the name, the conflicts and the new files the form's
    * button (Re-apply where its filters can be re-applied, else Save), the files Re-apply; while it is created, every
    * section the form's button; given out or held, each section its own button. The cache its start throughout.
    */
  private def buttonsOf(phase: Phase): Map[String, Seq[String]] =
    if (Phase.setup(phase))
      Map(Name -> Seq(Reapply, Save), Files -> Seq(Reapply), Coi -> Seq(Reapply, Save), NewFiles -> Seq(Reapply, Save),
        Cache -> Seq("round-cache-start"))
    else if (Phase.creating(phase))
      Map(Name -> Seq(Reapply, Save), Files -> Seq(Reapply, Save), Coi -> Seq(Reapply, Save),
        NewFiles -> Seq(Reapply, Save), Cache -> Seq("round-cache-start"))
    else
      Map(Name -> Seq(Save), Files -> Seq("round-source-preview-submit"), Coi -> Seq("round-coi-save"),
        NewFiles -> Seq("round-new-files"), Cache -> Seq("round-cache-start"))

  /** The section's action and its availability: the first of its buttons offered, else the last. */
  private def actionOf(phase: Phase, actions: Map[String, Availability], section: String): (String, Availability) = {
    val buttons = buttonsOf(phase)(section)
    val id = buttons.find(actions(_) == Availability.Offered).getOrElse(buttons.last)
    id -> actions(id)
  }

  /** The facts: the favourable case, and each turned against it. */
  private val factsCases: Seq[(String, RoundFacts)] = Seq(
    "favourable" -> RoundFacts(),
    "retired" -> RoundFacts(contestRetired = true),
    "legacy" -> RoundFacts(legacy = true),
    "busy" -> RoundFacts(busy = true),
    "membership half applied" -> RoundFacts(halfApplied = Some(RoundMembershipHandler.HalfAppliedKey)),
    "quorum half applied" -> RoundFacts(halfApplied = Some(RoundQuorum.HalfAppliedKey)),
    "no real admin" -> RoundFacts(realAdmin = false),
    "no jurors" -> RoundFacts(hasJurors = false),
    "not review first" -> RoundFacts(reviewFirst = false),
    "re-apply cancelled" -> RoundFacts(reapplyCancelled = true),
    "votes" -> RoundFacts(hasVotes = true),
    "not reassignable" -> RoundFacts(reassignable = false),
    "abandonable" -> RoundFacts(abandonable = true),
    "failed list creation" -> RoundFacts(failedListCreation = true),
    "not in review" -> RoundFacts(inReview = false),
    "votes cast" -> RoundFacts(votesCast = true),
    "taken by a later round" -> RoundFacts(takenByLaterRound = true),
    "conflicts left out" -> RoundFacts(coiLeftOut = true),
    "no takers" -> RoundFacts(takers = false, resumable = true)
  )

  /** The round in `phase`, as its row reads: set up or created (`distributing`), open or not. */
  private def roundIn(phase: Phase): Round = {
    val r = Round(Some(RoundId), 3, Some("Third"), ContestId)
    if (Phase.setup(phase)) r.copy(distributing = true, status = Some(Round.Status.Paused))
    else if (Phase.creating(phase)) r.copy(distributing = true, status = Some(Round.Status.Draft))
    else r.copy(active = phase == Phase.Open || phase == Phase.HeldOpen)
  }

  private def administering(viewer: Viewer): Boolean = viewer == Viewer.Admin || viewer == Viewer.Root

  /** The page as the controller builds it for `viewer` ([[RoundRulesPage.forForm]]'s values; a reader's as
    * [[RoundRulesPage.forReader]] gives an organizer): its sections from the facts, those who administer it marked, the
    * contest's retired flag the facts'.
    */
  private def pageOf(phase: Phase, viewer: Viewer, facts: RoundFacts): RoundRulesPage = {
    val r = roundIn(phase)
    RoundRulesPage(r, Seq(r), phase, availability(phase, viewer, facts), None, RoundChanges.values(r, Nil),
      administers = administering(viewer), contestRetired = facts.contestRetired)
  }

  private val cases = for {
    phase <- Phase.all
    viewer <- Viewer.all
    (factsName, facts) <- factsCases
  } yield (phase, viewer, factsName, facts)

  "File rules' sections [task B3; Review Focus 5]" should {

    "be the page's five, in their order, each with its anchor and heading" in {
      (Sections === Seq(Name, Files, Coi, NewFiles, Cache)) and
        (Sections.map(anchor) === Sections.map("round-rules-" + _)) and
        (Sections.map(headingKey) === Seq("round.rules.section.name", "round.rules.section.files", "coi.files",
          "round.rules.section.new-files", "local.image.cache")) and
        (Keys must contain(allOf(Sections.map(headingKey) :+ "round.info.files.dq": _*)))
    }

    "each follow its action as flow.RoundActions answers it, for a round of every phase, every viewer and the facts turned each way" in {
      val wrong = for {
        (phase, viewer, factsName, facts) <- cases
        actions = RoundActions.of(phase, viewer, facts)
        sections = availability(phase, viewer, facts)
        section <- Sections
        (id, want) = actionOf(phase, actions, section)
        if !sections.get(section).contains(want)
      } yield s"${phase.id}, ${viewer.id}, $factsName: $section ${sections.get(section)}, its action $id $want"
      (wrong must beEmpty) and
        (cases.forall { case (phase, viewer, _, facts) => availability(phase, viewer, facts).keySet == Sections.toSet }
          must beTrue)
    }

    // The flow model's buttons say in which phases and to whom the page shows them, not which section draws them, and only
    // for the favourable facts: this checks the table's buttons against the page's, and that once given out no two
    // sections share one (each its own form); which section's form holds which button is RoundActionsPagesSpec's, on the
    // pages (Name and track's Save, the conflicts' and New and extra files' forms by their `section`).
    "name only buttons of the flow model's File rules page, a section of its own each once given out, and, with the favourable facts, be offered exactly where that page shows the section's button to the viewer in the phase" in {
      val page = AsBuilt.model.resolved.page(AsBuilt.Rules).get
      val buttons = page.controls.collect { case b: Button => b.id -> b }.toMap
      val named = Phase.all.flatMap(buttonsOf(_).values.flatten[String]).toSet
      def shown(id: String, viewer: Viewer, phase: Phase) =
        buttons.get(id).exists(b => b.shown.viewers.exists(_(viewer)) && b.shown.phases.exists(_(phase)))
      val differences = for {
        phase <- Phase.all
        viewer <- Viewer.all
        actions = RoundActions.of(phase, viewer, RoundFacts())
        section <- Sections
        (id, availability) = actionOf(phase, actions, section)
        offered = availability == Availability.Offered
        if offered != shown(id, viewer, phase)
      } yield s"${phase.id}, ${viewer.id}: $section's $id ${if (offered) "offered" else "not offered"}, the model " +
        s"${if (shown(id, viewer, phase)) "shows" else "does not show"} it"
      val shared = for {
        phase <- Phase.all if (Phase.givenOut ++ Phase.held)(phase)
        (id, sections) <- buttonsOf(phase).toSeq.flatMap { case (s, ids) => ids.map(_ -> s) }.groupMap(_._1)(_._2)
        if sections.size > 1
      } yield s"${phase.id}: $id is ${sections.mkString(" and ")}'s"
      (named -- buttons.keySet must beEmpty) and (differences must beEmpty) and (shared must beEmpty)
    }

    "be open exactly where offered; read where refused, with the action's reason; read without a reason where hidden, but Which files for those who administer the round: while it is set up the old form's sentence, given out of a retired contest the source edit page's" in {
      val wrong = for {
        (phase, viewer, factsName, facts) <- cases
        page = pageOf(phase, viewer, facts)
        section <- Sections
        want = page.sections(section) match {
          case Availability.Offered    => None
          case Availability.Refused(k) => Some(k)
          case Availability.Hidden     =>
            if (section != Files || !administering(viewer)) None
            else if (Phase.setup(phase)) Some(RoundEditState.FiltersLockedKey)
            else if ((Phase.givenOut ++ Phase.held)(phase) && facts.contestRetired)
              Some(RoundSourcePreviewController.RetiredKey)
            else None
        }
        if page.open(section) != (page.sections(section) == Availability.Offered) || page.reason(section) != want
      } yield s"${phase.id}, ${viewer.id}, $factsName: $section ${page.sections(section)}, open ${page.open(section)}, " +
        s"reason ${page.reason(section)}, expected $want"
      // not by having nothing to say: each kind of reason given somewhere
      val reasons = cases.flatMap { case (phase, viewer, _, facts) =>
        val page = pageOf(phase, viewer, facts)
        Sections.flatMap(page.reason)
      }.toSet
      (wrong must beEmpty) and
        (reasons must contain(allOf(RoundEditState.FiltersLockedKey, RoundSourcePreviewController.RetiredKey))) and
        (reasons.size must beGreaterThan(4))
    }

    "say why an admin's and root's Which files is read while the round's files are matched, and while its review has votes; an organizer's none [R6]" in {
      val votes = RoundFacts(hasVotes = true)
      def files(phase: Phase, viewer: Viewer, facts: RoundFacts) = {
        val page = pageOf(phase, viewer, facts)
        (page.open(Files), page.reason(Files))
      }
      val locked = (false, Some(RoundEditState.FiltersLockedKey))
      (Seq(Viewer.Admin, Viewer.Root).flatMap(v =>
        Seq(files(Phase.Matching, v, RoundFacts()),
          files(Phase.Ready, v, votes))) === Seq.fill(4)(locked)) and
        (Seq(files(Phase.Matching, Viewer.Organizer, RoundFacts()), files(Phase.Ready, Viewer.Organizer, votes)) ===
          Seq.fill(2)((false, None)))
    }

    "say under root's Which files of a round given out of a retired contest what the source edit page said; not of a contest that isn't retired [F7]" in {
      val retired = RoundFacts(contestRetired = true)
      (pageOf(Phase.Stopped, Viewer.Root, retired).reason(Files) must beSome(
        RoundSourcePreviewController.RetiredKey)) and
        (pageOf(Phase.Stopped, Viewer.Root, RoundFacts()).reason(Files) must not(
          beSome(RoundSourcePreviewController.RetiredKey)))
    }

    "give an organizer and a juror every section read, with no reason, in every phase, whatever the facts; no form of their own" in {
      val wrong = for {
        (phase, viewer, factsName, facts) <- cases if viewer == Viewer.Organizer || viewer == Viewer.Juror
        page = pageOf(phase, viewer, facts)
        if !page.allRead || Sections.exists(page.open) || Sections.exists(page.reason(_).isDefined) || page.forms
      } yield s"${phase.id}, ${viewer.id}, $factsName: ${page.sections}"
      wrong must beEmpty
    }

    "be all read exactly where no section but the cache is open" in {
      val wrong = for {
        (phase, viewer, factsName, facts) <- cases
        page = pageOf(phase, viewer, facts)
        if page.allRead != Sections.filterNot(_ == Cache).forall(s => !page.open(s))
      } yield s"${phase.id}, ${viewer.id}, $factsName: allRead ${page.allRead}, ${page.sections}"
      (wrong must beEmpty) and
        (cases.exists { case (p, v, _, f) => !pageOf(p, v, f).allRead } must beTrue)
    }
  }

  "File rules of a round given out [task B5]" should {

    "be given out in the phases given out and held, not while set up or created; each section its own form there for those who administer it only, one form before" in {
      val wrong = for {
        phase <- Phase.all
        viewer <- Viewer.all
        page = pageOf(phase, viewer, RoundFacts())
        givenOut = (Phase.givenOut ++ Phase.held)(phase)
        if page.givenOut != givenOut || page.forms != (givenOut && administering(viewer))
      } yield s"${phase.id}, ${viewer.id}: given out ${page.givenOut}, forms ${page.forms}"
      (wrong must beEmpty) and
        ((Phase.setup ++ Phase.creating ++ Phase.givenOut ++ Phase.held) === Phase.all.toSet)
    }

    "save each section's own fields; Which files posts to the preview, no section the cache" in {
      (SavedFields.keySet === Set(Name, Coi, NewFiles)) and
        (SavedFields(Name) === Set("name", "trackLabel", "trackShown")) and
        (SavedFields(Coi) === Set("excludeCoi")) and
        (SavedFields(NewFiles) === Set("fileList", "extrasToContest", "extrasToContestConfirmed", "newImages",
          "topUpWaiting")) and
        (SavedFields.values.reduce(_ intersect _) must beEmpty)
    }

    "take the section a POST names only if it names exactly one section that saves, as written: repeated, upper case, empty, padded, files, cache, unknown or absent none [F9]" in {
      def posted(sections: String*) = postedSection(Map(SectionField -> sections, "name" -> Seq("Crafted")))
      (Seq(Name, Coi, NewFiles).map(s => posted(s)) === Seq(Some(Name), Some(Coi), Some(NewFiles))) and
        (Seq(posted(Name, Coi), posted(Name, Name), posted("NAME"), posted(""), posted(" name "), posted(Files),
          posted(Cache), posted("rating"), posted(Stale)) must contain(beNone).forall) and
        (postedSection(Map("name" -> Seq("Crafted"))) must beNone) and
        (postedSection(Map(SectionField -> Nil)) must beNone)
    }

    "show again, in a refused POST's section, the fields it posted: its own; Which files' source and filters; a stale post's every section's and the filters" in {
      val filter = RoundSourcePreviewController.FilterKeys.head
      (Seq(Name, Coi, NewFiles).forall(s => SavedFields(s).forall(shownFields(s))) must beTrue) and
        (shownFields(Name)("excludeCoi") must beFalse) and (shownFields(Name)(filter) must beFalse) and
        (shownFields(Coi)("name") must beFalse) and
        (shownFields(Files)(filter) must beTrue) and (shownFields(Files)(s"$filter[0]") must beTrue) and
        (shownFields(Files)("name") must beFalse) and
        (SavedFields.values.flatten.forall(shownFields(Stale)) must beTrue) and (shownFields(Stale)(
          filter) must beTrue) and
        (shownFields(Stale)("directions") must beFalse) and (shownFields(Cache)("name") must beFalse)
    }
  }

  "the page's links and values" should {

    "open the files section a link names (the retired …/edit's `section=files`), no other" in {
      def opened(query: String) = RoundRulesPage.opened(FakeRequest("GET", s"/admin/rounds/$RoundId/rules$query"))
      (opened("?section=files") must beSome(Files)) and (opened("?section=rating") must beNone) and
        (opened("?section=name") must beNone) and (opened("") must beNone) and
        (OldSections === Set(Files, "rating"))
    }

    "list the previous rounds and the rounds left out in the order stored, those still there" in {
      val rounds = Seq(1L, 2L, 3L).map(id => Round(Some(id), id.toInt, Some(s"Round $id"), ContestId))
      val r = Round(Some(RoundId), 4, None, ContestId, previous = Some("3,9,1"), excludeRounds = Seq(2L, 8L))
      val page = RoundRulesPage(r, rounds, Phase.Stopped, Map.empty, None, RoundChanges.values(r, Nil))
      (page.previous.flatMap(_.id) === Seq(3L, 1L)) and (page.excluded.flatMap(_.id) === Seq(2L)) and
        (page.copy(round = r.copy(previous = None, excludeRounds = Nil)).previous must beEmpty)
    }

    "read the retired flag from the contest the page read" in {
      val contest = ContestJury(Some(ContestId), "WLM", 2026, "Ukraine", None)
      val r = roundIn(Phase.Stopped)
      // the contest given: nothing read
      implicit val noReads: DBSession = NoSession
      (retired(Some(contest), r) must beFalse) and (retired(Some(contest.copy(retired = true)), r) must beTrue)
    }
  }

  "the facts File rules' actions read" should {

    def job(kind: String, status: String, key: Option[String]): Job =
      Job(11, kind, Some(ContestId), Some(RoundDistributionHandler.SubjectType), Some(RoundId), key, status, Json.obj(),
        Json.obj(), None, None, None, None, 0, None, None, Instant.EPOCH, None, None, None, None)

    val ownKey = Some(RoundDistributionHandler.dedupeKey(RoundId))
    def reading(phase: Phase, latest: Option[Job] = None) = RoundPhases.Reading(phase, latest, None, None)
    val setUp = roundIn(Phase.Ready)
    val givenOut = roundIn(Phase.Stopped)
    def edit(r: Round, reapply: Boolean = false) = RoundEditState(stored = Some(r), isNew = false, reapply = reapply)

    "be read from the round form's state, with no statement: the contest's flag, the jurors, the conflicts' box, a re-apply allowed, the review" in {
      val facts = factsOf(setUp.copy(excludeCoi = true), edit(setUp, reapply = true), contestRetired = true,
        reading(Phase.Ready), hasJurors = false)
      val plain = factsOf(givenOut, edit(givenOut), contestRetired = false, reading(Phase.Stopped))
      (facts.contestRetired must beTrue) and (facts.hasJurors must beFalse) and (facts.coiLeftOut must beTrue) and
        (facts.failedListCreation must beTrue) and (facts.hasVotes must beFalse) and (facts.inReview must beTrue) and
        (plain.contestRetired must beFalse) and (plain.hasJurors must beTrue) and (plain.coiLeftOut must beFalse) and
        (plain.failedListCreation must beFalse) and (plain.hasVotes must beTrue) and (plain.inReview must beFalse) and
        (plain.busy must beFalse) and (plain.halfApplied must beNone)
    }

    "be busy while an active job is on the round's key, not a finished one or another key's" in {
      def busy(j: Job) = factsOf(givenOut, edit(givenOut), contestRetired = false, reading(Phase.Stopped, Some(j))).busy
      (busy(job(RoundDistributionHandler.Kind, JobStatus.Running, ownKey)) must beTrue) and
        (busy(job(RoundDistributionHandler.Kind, JobStatus.Queued, ownKey)) must beTrue) and
        (busy(job(RoundDistributionHandler.Kind, JobStatus.Done, ownKey)) must beFalse) and
        (busy(job(RoundDistributionHandler.Kind, JobStatus.Running, Some(RoundDistributionHandler.dedupeKey(8L))))
          must beFalse) and
        (busy(job(RoundDistributionHandler.Kind, JobStatus.Running, None)) must beFalse)
    }

    "name a change half applied by its refusal: the files' or the jurors per file's" in {
      def half(kind: String) = factsOf(givenOut,
        edit(givenOut).copy(halfApplied = Some(job(kind, JobStatus.Failed, None))), contestRetired = false,
        reading(Phase.Stopped)).halfApplied
      (half(RoundMembershipHandler.Kind) must beSome(RoundMembershipHandler.HalfAppliedKey)) and
        (half(RoundRebalanceHandler.Kind) must beSome(RoundQuorum.HalfAppliedKey))
    }

    "count one who administers by a real row: a round not given out, a retired contest, a source edit read; not a given-out round otherwise" in {
      def real(r: Round, retired: Boolean) = factsOf(r, edit(r), retired, reading(Phase.Stopped)).realAdmin
      (real(setUp, retired = false) must beTrue) and (real(givenOut, retired = true) must beTrue) and
        (real(givenOut, retired = false) must beFalse)
    }

    "give the page of the round form its sections from those facts, the phase the reading's, those who administer it marked" in {
      def page(viewer: Viewer) = forForm(givenOut, Seq(givenOut), viewer, edit(givenOut), contestRetired = true,
        reading(Phase.Stopped), None, Some(2))
      val facts = factsOf(givenOut, edit(givenOut), contestRetired = true, reading(Phase.Stopped))
      (Viewer.all.map(v => page(v).administers) === Viewer.all.map(administering)) and
        (Viewer.all.map(v => page(v).sections) === Viewer.all.map(v => availability(Phase.Stopped, v, facts))) and
        (page(Viewer.Admin).phase === Phase.Stopped) and (page(Viewer.Admin).contestRetired must beTrue) and
        (page(Viewer.Admin).disqualified must beSome(2))
    }
  }
}
