package controllers

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, FormElement}
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** File rules at its own address (docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md, task B2; design D's plan
  * §9, 3): `GET /admin/rounds/{id}/rules` for everyone who opened Round info, the round form for those who administer
  * the round and, until task B3, Round info's content for an organizer; `GET /admin/rounds/new` for a new round; the
  * old addresses `…/edit` and `…/info` retired to them, each with the old page's own check first and carrying only what
  * the old page accepted and validated. File rules of an existing round takes no origin and has no Cancel: its Save and
  * the header's buttons land back on it with the Rounds page's filter, a re-apply on Matching files; Add round keeps
  * Cancel, to the Rounds page (question B7).
  */
class RoundRulesPageSpec extends PlaySpecification with PlayTestDb with RoundPhaseFixtures {

  sequential

  /** An account as a request has it: signed in as `user` (None: signed out), the session's contest `current`. */
  private final case class Who(name: String, user: Option[User], current: Option[Long])

  private def get(app: Application, who: Who, path: String): Future[Result] = {
    val base   = FakeRequest(GET, path).withHeaders(ACCEPT_LANGUAGE -> "en")
    val signed = who.user.fold(base)(u =>
      base.withSession((Seq(Secured.UserName -> u.email) ++ who.current.map(Secured.CurrentContestId -> _.toString)): _*))
    route(app, signed.withCSRFToken).get
  }

  /** What a page answers: "200", "403", "404", "sign-in" (a redirect to the sign-in page), "303 to <location>". */
  private def answer(result: Future[Result]): String = status(result) match {
    case SEE_OTHER | FOUND if redirectLocation(result).exists(_.startsWith("/auth")) => "sign-in"
    case SEE_OTHER | FOUND => s"${status(result)} to ${redirectLocation(result).getOrElse("")}"
    case code => code.toString
  }

  private def doc(app: Application, who: Who, path: String): Document = {
    val result = get(app, who, path)
    status(result) aka s"${who.name} $path" must_== OK
    Jsoup.parse(contentAsString(result))
  }

  /** The fields a browser posts for `form`: its enabled named controls, a checkbox or radio only checked, a multiple
    * select only its selected options (`FormElement.formData` gives an unselected multiple select its first option).
    */
  private def posted(form: FormElement): Seq[(String, String)] =
    form.elements.asScala.toSeq.filter(e => e.hasAttr("name") && !e.hasAttr("disabled") && e.tagName != "button").flatMap { e =>
      val name = e.attr("name")
      e.tagName match {
        case "select" =>
          val selected = e.select("option[selected]").asScala.toSeq
          val chosen   = if (selected.nonEmpty || e.hasAttr("multiple")) selected else e.select("option").asScala.toSeq.take(1)
          chosen.map(o => name -> (if (o.hasAttr("value")) o.attr("value") else o.text))
        case "textarea" => Seq(name -> e.wholeText)
        case _ => e.attr("type").toLowerCase match {
          case "checkbox" | "radio" => if (e.hasAttr("checked")) Seq(name -> (if (e.hasAttr("value")) e.attr("value") else "on")) else Nil
          case "submit" | "button" | "file" | "image" | "reset" => Nil
          case _ => Seq(name -> e.attr("value"))
        }
      }
    }

  /** A form of a page posted as a browser posts it ([[posted]]), to its action. */
  private def submit(app: Application, who: Who, form: FormElement): Future[Result] =
    route(app, FakeRequest(POST, form.attr("action"))
      .withFormUrlEncodedBody(posted(form).filterNot(_._1 == "csrfToken"): _*)
      .withSession(Secured.UserName -> who.user.get.email).withHeaders(ACCEPT_LANGUAGE -> "en").withCSRFToken).get

  /** The accounts: the contest's admin, root, an admin who judges its rounds, its organizer, a juror, another contest's
    * admin, a former admin whose membership is inactive (the edit form's "no role"), and the signed out.
    */
  private final case class Accounts(admin: Who, root: Who, adminJuror: Who, organizer: Who, juror: Who, otherAdmin: Who,
      inactive: Who, signedOut: Who, other: PhaseContest)

  private def accounts(c: PhaseContest): Accounts = {
    val other  = phaseContest("WLE", "Nepal")
    val former = User.create(User("former-admin@example.com", "former-admin@example.com", None, Set(User.ADMIN_ROLE),
      Some("hash"), c.contest.id))
    UserContestJdbc.updateRole(former.getId, c.id, User.NO_ROLE)
    def in(name: String, u: User) = Who(name, Some(u), Some(c.id))
    Accounts(in("admin", c.admin), in("root", c.root), in("admin-juror", c.adminJuror), in("organizer", c.organizer),
      in("juror", c.jurors.head), Who("other-admin", Some(other.admin), Some(other.id)), in("inactive", former),
      Who("signed-out", None, None), other)
  }

  private def rules(r: Round) = s"/admin/rounds/${r.getId}/rules"

  /** The round form of `r` (not the new-round form, not Round info). */
  private def isForm(d: Document, r: Round): Boolean =
    d.select("form#round-form").size == 1 && Option(d.getElementById("id")).exists(_.attr("value") == r.getId.toString) &&
      d.select("#round-info").isEmpty

  /** Round info's content of `r`, read only: no form but the header's. */
  private def isInfo(d: Document): Boolean =
    d.select("#round-info").size == 1 && d.select("form#round-form").isEmpty && d.select("a.round-info-edit").isEmpty

  "File rules at …/rounds/{id}/rules" should {

    "open the round form for those who administer the round (an admin, root, an admin who judges it) and Round info's content for an organizer, in a phase of the setup and once given out; File rules marked as the page's own tab" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val seen = for {
          phase <- Seq(Phase.Ready, Phase.Open, Phase.Stopped)
          r      = roundIn(c, phase)
          who   <- Seq(a.admin, a.root, a.adminJuror, a.organizer)
        } yield {
          val d    = doc(app, who, rules(r))
          val form = who != a.organizer
          val own  = d.select("span#round-header-tab-rules[aria-current]").size == 1 && d.select("a#round-header-tab-rules").isEmpty
          Option.when(!(if (form) isForm(d, r) else isInfo(d)) || !own)(
            s"${phase.id}, ${who.name}: form ${isForm(d, r)}, info ${isInfo(d)}, own tab $own")
        }
        seen.flatten must beEmpty
      }
    }

    "refuse a juror, an inactive membership and another contest's admin as Round info did (403), send the signed out to the sign-in page, answer 404 for a missing round" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val r = roundIn(c, Phase.Open)
        (Seq(a.juror, a.inactive, a.otherAdmin).map(w => w.name -> answer(get(app, w, rules(r)))) ===
          Seq("juror" -> "403", "inactive" -> "403", "other-admin" -> "403")) and
          (answer(get(app, a.signedOut, rules(r))) === "sign-in") and
          (answer(get(app, a.root, s"/admin/rounds/${r.getId + 1000}/rules")) === "404") and
          (answer(get(app, a.admin, s"/admin/rounds/${r.getId + 1000}/rules")) === "404")
      }
    }

    "switch the session to the round's contest on the page's GET" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val r = roundIn(c, Phase.Open)
        UserContestJdbc.createMembership(a.other.admin.getId, c.id, User.ADMIN_ROLE)
        val result = get(app, a.otherAdmin, rules(r))
        (status(result) === OK) and (session(result).get(Secured.CurrentContestId) must beSome(c.id.toString))
      }
    }

    "take no origin and have no Cancel; its Save land back on it with its message and the Rounds page's filter, whatever `from` it posts; a re-apply on Matching files" in {
      testDbApp { app =>
        val c       = phaseContest()
        val a       = accounts(c)
        val stopped = roundIn(c, Phase.Stopped)
        val ready   = roundIn(c, Phase.Ready)
        val page    = doc(app, a.admin, rules(stopped) + "?status=active&from=stat")
        val form    = page.selectFirst("form#round-form").asInstanceOf[FormElement]
        val saved   = submit(app, a.admin, form)
        val reapplyPage = doc(app, a.admin, rules(ready) + "?status=active")
        val reapplied   = submit(app, a.admin, reapplyPage.selectFirst("form#round-form").asInstanceOf[FormElement])
        (page.select("#round-form-cancel").size === 0) and
          (form.attr("action") === "/admin/rounds/save?status=active") and
          (form.select("input[name=from]").size === 0) and
          (answer(saved) === s"303 to ${rules(stopped)}?status=active") and
          (flash(saved).get("success") must beSome(contain("is saved"))) and
          (reapplyPage.select("input[name=reapply][value=true]").size === 1) and
          (answer(reapplied) === s"303 to /admin/rounds/${ready.getId}/files?status=active")
      }
    }

    "land the header's Start pressed on it back on it, with the Rounds page's filter" in {
      testDbApp { app =>
        val c       = phaseContest()
        val a       = accounts(c)
        val stopped = roundIn(c, Phase.Stopped)
        val page    = doc(app, a.admin, rules(stopped) + "?status=active")
        val start   = page.selectFirst("#round-header-start-stop form").asInstanceOf[FormElement]
        val fields  = posted(start).toMap
        (fields.get("from") must beSome("rules")) and
          (answer(submit(app, a.admin, start)) === s"303 to ${rules(stopped)}?status=active")
      }
    }

    "be the File rules tab of every tab, with the Rounds page's filter and no origin, for an admin and an organizer" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val r = roundIn(c, Phase.Open)
        val id = r.getId
        val tabs = for {
          who  <- Seq(a.admin, a.organizer)
          path <- Seq(s"/roundstat/$id?status=active", s"/admin/rounds/$id/files?status=active",
                    s"/admin/rounds/$id/files?tab=dq&status=active") ++
                    (if (who == a.admin) Seq(s"/admin/rounds/$id/jurors?status=active") else Nil)
        } yield (who.name, path, doc(app, who, path).select("#round-header-tab-rules").attr("href"))
        tabs.filterNot(_._3 == s"/admin/rounds/$id/rules?status=active") must beEmpty
      }
    }
  }

  "Add round at …/rounds/new" should {

    "open the new-round form for the contest's admins and root, its Cancel to the Rounds page with the filter; refuse its organizer, a juror, an inactive membership and another contest's admin (403), the signed out" in {
      testDbApp { app =>
        val c   = phaseContest()
        val a   = accounts(c)
        val add = s"/admin/rounds/new?contestId=${c.id}"
        val d   = doc(app, a.admin, add + "&status=active&from=stat")
        (d.select("h1").text === "Add round") and (d.getElementById("id").attr("value") === "") and
          (d.getElementById("round-form-cancel").attr("href") === s"/admin/rounds?contestId=${c.id}&status=active") and
          (answer(get(app, a.root, add)) === "200") and
          (Seq(a.organizer, a.juror, a.inactive, a.otherAdmin).map(w => w.name -> answer(get(app, w, add))) ===
            Seq("organizer" -> "403", "juror" -> "403", "inactive" -> "403", "other-admin" -> "403")) and
          (answer(get(app, a.signedOut, add)) === "sign-in")
      }
    }

    "send a token a saved round holds to that round's File rules, as the old address did" in {
      testDbApp { app =>
        val c     = phaseContest()
        val a     = accounts(c)
        val token = java.util.UUID.randomUUID().toString
        val saved = roundDao.create(Round(None, 9, Some("Saved"), c.id, submitToken = Some(token)))
        answer(get(app, a.admin, s"/admin/rounds/new?contestId=${c.id}&submitToken=$token&status=active")) ===
          s"303 to ${rules(saved)}?status=active"
      }
    }
  }

  "the retired address …/edit" should {

    "redirect, with the id of a round of its contest, to that round's File rules with the Rounds page's filter and a section of the form's list; `from`, an unknown section and anything else dropped" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val r = roundIn(c, Phase.Ready)
        val id = r.getId
        def edit(query: String) = answer(get(app, a.admin, s"/admin/rounds/edit?id=$id&contestId=${c.id}$query"))
        (edit("&from=info&status=active&section=files") === s"303 to /admin/rounds/$id/rules?section=files&status=active") and
          (edit("&section=rating") === s"303 to /admin/rounds/$id/rules?section=rating") and
          (edit("&section=%3Cscript%3E&from=https%3A%2F%2Fevil.example&status=bogus") === s"303 to /admin/rounds/$id/rules") and
          (edit("&topImages=5&submitToken=" + java.util.UUID.randomUUID()) === s"303 to /admin/rounds/$id/rules") and
          (answer(get(app, a.root, s"/admin/rounds/edit?id=$id&contestId=${c.id}")) === s"303 to /admin/rounds/$id/rules")
      }
    }

    "redirect without an id, or with a round of another contest or none, to the new-round form of the contest it names, with topImages and a token of its own format; a token a saved round holds to that round's File rules" in {
      testDbApp { app =>
        val c     = phaseContest()
        val a     = accounts(c)
        val r     = roundIn(c, Phase.Open)
        val fresh = java.util.UUID.randomUUID().toString
        val token = java.util.UUID.randomUUID().toString
        val saved = roundDao.create(Round(None, 9, Some("Saved"), c.id, submitToken = Some(token)))
        val other = a.other.id
        def edit(who: Who, query: String) = answer(get(app, who, s"/admin/rounds/edit?$query"))
        (edit(a.admin, s"contestId=${c.id}&topImages=10&submitToken=$fresh&status=active&from=stat") ===
          s"303 to /admin/rounds/new?contestId=${c.id}&topImages=10&submitToken=$fresh&status=active") and
          (edit(a.admin, s"contestId=${c.id}&submitToken=..%2F..%2Fx&topImages=0") ===
            s"303 to /admin/rounds/new?contestId=${c.id}&topImages=0") and
          // Back to a saved new round's address: one redirect to the round (the old page's answer)
          (edit(a.admin, s"contestId=${c.id}&topImages=10&submitToken=$token&status=active") ===
            s"303 to ${rules(saved)}?status=active") and
          // a round of another contest, or none: that contest's new-round form, as the old page showed it
          (edit(a.otherAdmin, s"id=${r.getId}&contestId=$other") === s"303 to /admin/rounds/new?contestId=$other") and
          (edit(a.admin, s"id=${r.getId + 1000}&contestId=${c.id}&topImages=3") ===
            s"303 to /admin/rounds/new?contestId=${c.id}&topImages=3")
      }
    }

    "refuse whom the round form refused, with its refusal: an organizer, a juror, an inactive membership, another contest's admin (403), a contestId the admin is not an admin of (403), the signed out" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val r = roundIn(c, Phase.Open)
        val withId = s"/admin/rounds/edit?id=${r.getId}&contestId=${c.id}"
        val noId   = s"/admin/rounds/edit?contestId=${c.id}"
        (Seq(a.organizer, a.juror, a.inactive, a.otherAdmin).flatMap(w => Seq(withId, noId).map(p => w.name -> answer(get(app, w, p)))) ===
          Seq("organizer", "juror", "inactive", "other-admin").flatMap(n => Seq(n -> "403", n -> "403"))) and
          (answer(get(app, a.admin, s"/admin/rounds/edit?id=${r.getId}&contestId=${a.other.id}")) === "403") and
          (answer(get(app, a.signedOut, withId)) === "sign-in")
      }
    }
  }

  "the retired address …/info" should {

    "redirect to File rules with the Rounds page's filter, nothing else, for whom Round info opened; refuse the others as it did; 404 for a missing round" in {
      testDbApp { app =>
        val c  = phaseContest()
        val a  = accounts(c)
        val r  = roundIn(c, Phase.Open)
        val id = r.getId
        val info = s"/admin/rounds/$id/info?status=active&type=rated&from=stat&section=files"
        val to   = s"303 to /admin/rounds/$id/rules?status=active&type=rated"
        (Seq(a.admin, a.root, a.adminJuror, a.organizer).map(w => w.name -> answer(get(app, w, info))) ===
          Seq("admin", "root", "admin-juror", "organizer").map(_ -> to)) and
          (Seq(a.juror, a.inactive, a.otherAdmin).map(w => w.name -> answer(get(app, w, info))) ===
            Seq("juror" -> "403", "inactive" -> "403", "other-admin" -> "403")) and
          (answer(get(app, a.signedOut, info)) === "sign-in") and
          (answer(get(app, a.root, s"/admin/rounds/${id + 1000}/info")) === "404")
      }
    }
  }
}
