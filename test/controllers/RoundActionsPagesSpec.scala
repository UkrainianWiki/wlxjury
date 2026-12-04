package controllers

import db.scalikejdbc._
import flow.models.AsBuilt
import flow.{Button, PageId, Phase, Viewer}
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.Application
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}

import scala.jdk.CollectionConverters._

/** The model of today's round pages (`flow.models.AsBuilt`) against the pages: for a round of every phase and an
  * account of each kind, a page shows a button's form exactly where the model's row lists it for that viewer and
  * phase (docs/plans/2026-12-04-round-actions-core.md, task 8). With the module's rules O1 and O2, which hold the
  * rows to `flow.RoundActions`, this is "a page shows a button where its action would be done", and the rules'
  * findings are the pages' own.
  *
  * A form whose submit is disabled, with its reason beside it, is not shown: the reason is in the button's place.
  *
  * Not checked here, their rows read from the templates: the conflicts page's Disqualify and Requalify (they need
  * files with a conflict of interest); a preview's "Preview again" and "Apply the change" (they need a preview);
  * root's "Abandon the change" (it is a failed job's, `RoundMembershipAbandonSpec`). The round form has no Pause/Resume
  * (its Jurors panel went to "Jurors and voting", checked here).
  */
class RoundActionsPagesSpec extends PlaySpecification with PlayTestDb with RoundPhaseFixtures {

  sequential

  private val model = AsBuilt.model.resolved

  /** A button's form on its page: its `action` as the page writes it, POSTed; within `scope` of the page. */
  private final case class Form(page: PageId, button: String, action: String, scope: Document => Option[Element] = d => Some(d),
      submit: Option[String] = None)

  private def buttonsOf(page: PageId): Map[String, Button] =
    model.page(page).get.controls.collect { case b: Button => b.id -> b }.toMap

  private def shownTo(page: PageId, button: String, viewer: Viewer, phase: Phase): Boolean =
    buttonsOf(page).get(button).exists(b => b.shown.viewers.get(viewer) && b.shown.phases.get(phase))

  private def get(app: Application, email: String, path: String): Option[Document] = {
    val result = route(app, FakeRequest(GET, path).withSession(Secured.UserName -> email).withCSRFToken).get
    Option.when(status(result) == OK)(Jsoup.parse(contentAsString(result)))
  }

  /** Whether the page has the button's form: a POST form of that action with a submit that is not disabled, of
    * that text if two buttons share the action.
    */
  private def has(doc: Option[Document], form: Form): Boolean =
    doc.flatMap(form.scope).exists { within =>
      within.select(s"""form[action^="${form.action}"]""").asScala.exists { f =>
        val submits = f.select("button[type=submit], input[type=submit]").asScala.filterNot(_.hasAttr("disabled"))
        f.attr("method").equalsIgnoreCase("post") && submits.nonEmpty &&
        form.submit.forall(text => submits.exists(b => b.text() == text || b.attr("value") == text))
      }
    }

  "today's pages" should {
    "show each button's form exactly where the model's row lists it, for a round of every phase and every kind of account" in {
      testDbApp { app =>
        val c = phaseContest()
        val candidate = User.create(User("candidate@example.com", "candidate@example.com", None, Set("jury"), Some("hash"), c.contest.id))
        val accounts = Seq(Viewer.Root -> c.root, Viewer.Admin -> c.admin, Viewer.Organizer -> c.organizer, Viewer.Juror -> c.jurors.head)
        val seen = for {
          phase <- Phase.all
          round = roundIn(c, phase)
          id    = round.getId
          row   = (d: Document) => Option(d.getElementById(s"round-$id"))
          pages = Seq(
            AsBuilt.Rounds -> (s"/admin/rounds?contestId=${c.id}", Seq(
              Form(AsBuilt.Rounds, "round-start-stop", "/admin/setround", row),
              Form(AsBuilt.Rounds, "round-release-freeze", s"/admin/rounds/$id/release-freeze", row),
              Form(AsBuilt.Rounds, "round-find-again", s"/admin/rounds/$id/find-files-again", row))),
            AsBuilt.Stat -> (s"/roundstat/$id", Seq(Form(AsBuilt.Stat, "round-juror-pause", "/round/setrounduser"))),
            AsBuilt.Form -> (s"/admin/rounds/edit?id=$id&contestId=${c.id}", Seq(
              Form(AsBuilt.Form, "round-form-save", "/admin/rounds/save", submit = Some("Save")),
              Form(AsBuilt.Form, "round-form-reapply", "/admin/rounds/save", submit = Some("Re-apply filters")),
              Form(AsBuilt.Form, "round-cache-start", s"/contest/${c.id}/round/$id/images/cache/start"),
              // none: the model has no such row on the round form
              Form(AsBuilt.Form, "round-juror-pause", "/round/setrounduser"))),
            // Jurors and voting: the step's Distribute while ready; given out, the texts' Save and the table's Pause/Resume;
            // the jury's changes' confirms in their sections, each with its choice (part 2: the page with that preview)
            AsBuilt.Jurors -> (s"/admin/rounds/$id/jurors", Seq(
              Form(AsBuilt.Jurors, "round-jurors-form", s"/admin/rounds/$id/distribute"),
              Form(AsBuilt.Jurors, "round-texts-save", s"/admin/rounds/$id/jurors/texts"),
              Form(AsBuilt.Jurors, "round-juror-pause", "/round/setrounduser"))),
            AsBuilt.Jurors -> (s"/admin/rounds/$id/jurors?add=${candidate.getId}", Seq(
              Form(AsBuilt.Jurors, "round-juror-add-form", s"/admin/rounds/$id/add-juror"))),
            AsBuilt.Jurors -> (s"/admin/rounds/$id/jurors?reassign=${c.jurors.head.getId}", Seq(
              Form(AsBuilt.Jurors, "round-juror-reassign-form", s"/admin/rounds/$id/reassign-juror"))),
            AsBuilt.Jurors -> (s"/admin/rounds/$id/jurors?perFile=${if (round.distribution == 1) 2 else 1}", Seq(
              Form(AsBuilt.Jurors, "round-quorum-form", s"/admin/rounds/$id/quorum"))),
            AsBuilt.Conflicts -> (s"/admin/rounds/$id/conflicts", Seq(
              Form(AsBuilt.Conflicts, "coi-round-stop", "/admin/setround"))),
            AsBuilt.SourceEdit -> (s"/admin/rounds/$id/source/edit", Seq(
              Form(AsBuilt.SourceEdit, "round-source-preview-submit", s"/admin/rounds/$id/source/preview"))))
          (viewer, account)    <- accounts
          (page, (url, forms)) <- pages
          doc = get(app, account.email, url)
          form <- forms
        } yield (page, form.button, phase, viewer, doc.isDefined, has(doc, form), shownTo(page, form.button, viewer, phase))
        val differences = seen.collect { case (page, button, phase, viewer, _, shown, listed) if shown != listed =>
          s"${page.id}/$button, ${phase.id}, ${viewer.id}: the page ${if (shown) "shows" else "does not show"} it, " +
            s"the model ${if (listed) "lists" else "does not list"} it"
        }
        def opened(viewer: Viewer) = seen.collect { case (page, _, _, `viewer`, true, _, _) => page.id }.toSet
        val buttons = seen.map(_._2).toSet
        // not by seeing nothing: every button's form is found somewhere, and each account opens what it may
        (differences must beEmpty) and
          (buttons -- seen.collect { case (_, button, _, Viewer.Admin, _, true, _) => button } must_== Set("round-release-freeze")) and
          (buttons -- seen.collect { case (_, button, _, Viewer.Root, _, true, _) => button } must beEmpty) and
          (opened(Viewer.Admin) must_== opened(Viewer.Root)) and
          (opened(Viewer.Organizer) must_== Set("stat", "conflicts")) and
          (opened(Viewer.Juror) must beEmpty)
      }
    }
  }
}
