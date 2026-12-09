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
  * the round and every section read for an organizer (task B3); `GET /admin/rounds/new` for a new round; the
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
    d.select("form#round-form").size == 1 && Option(d.getElementById("id")).exists(_.attr("value") == r.getId.toString)

  /** File rules read (Round info's content before task B3): every section read, no form. */
  private def isInfo(d: Document): Boolean =
    d.select("section#round-rules-name[data-mode=read]").size == 1 && d.select("#round-frame form").isEmpty

  "File rules at …/rounds/{id}/rules" should {

    "open the round form for those who administer the round (an admin, root, an admin who judges it) and File rules read for an organizer, in a phase of the setup and once given out; File rules marked as the page's own tab" in {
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
          // the rating is Jurors and voting's since task B3 (question B3)
          (edit("&section=rating") === s"303 to /admin/rounds/$id/jurors#round-jurors-rating") and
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

  // ---- task B3: the sections, open or read by flow.RoundActions; Round info's parts moved ----

  private def messagesEn(app: Application): play.api.i18n.Messages =
    app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))

  /** A series admin with a derived Admin role in `c` (a grant from its year, no row of its members). */
  private def seriesAdmin(c: PhaseContest): User = {
    import services.series.{ContestSeries, SeriesAdmins}
    val series = ContestSeries.createSeriesTx("Ukraine", Some("wlm"), Some("Ukraine"), None, c.root.getId).toOption.get
    require(ContestSeries.setSeries(c.id, Some(series), c.root.getId, None).isRight, "the contest in the series")
    val u = User.create(User("series-admin@example.com", "series-admin@example.com", None, Set(User.ORG_COM_ROLES.head),
      Some("hash"), c.contest.id))
    require(SeriesAdmins.grant(c.root, series, u.getId, Some(c.contest.year), None).isRight, "the grant")
    UserContestJdbc.delete(u.getId, c.id)
    u
  }

  /** The action each section of File rules shows, as the plan's task B3 names them: the name, the conflicts of
    * interest and the new files the form's own button (Re-apply where the round's filters can be re-applied, else
    * Save); the files Re-apply while the round is set up, the form's button while it is created, "Preview the change"
    * once given out; the image cache its start.
    */
  private def expected(phase: Phase, actions: Map[String, flow.Availability]): Map[String, flow.Availability] = {
    val button = if (actions("round-form-reapply") == flow.Availability.Offered) actions("round-form-reapply") else actions("round-form-save")
    val files =
      if (Phase.setup(phase)) actions("round-form-reapply")
      else if (Phase.creating(phase)) button
      else actions("round-source-preview-submit")
    Map("name" -> button, "files" -> files, "coi" -> button, "new-files" -> button, "cache" -> actions("round-cache-start"))
  }

  "File rules' sections [task B3; Review Focus 5]" should {

    "show each section open where flow.RoundActions offers its action, read with the action's reason where it refuses it, read where it hides it, for a round of every phase, for an admin, root, a series admin, the admin who judges the open round and an organizer; no Save or Re-apply it does not offer" in {
      testDbApp { app =>
        val c        = phaseContest()
        val messages = messagesEn(app)
        val series   = seriesAdmin(c)
        val accounts = Seq(c.admin, c.root, series, c.adminJuror, c.organizer)
        val seen = for {
          phase   <- Phase.all
          round    = roundIn(c, phase)
          account <- accounts
        } yield {
          val r       = roundDao.findById(round.getId).get
          val user    = Secured.withDerivedRoles(sessionOf(account, c.id))
          val viewer  = RoundViewers.of(user, r).get
          val want    = expected(phase, flow.RoundActions.of(phase, viewer, RoundActionFacts.read(user, r)))
          val result  = route(app, FakeRequest(GET, rules(r)).withSession(Secured.UserName -> account.email)
            .withHeaders(ACCEPT_LANGUAGE -> "en").withCSRFToken).get
          val where   = s"${phase.id}, ${account.email}"
          if (status(result) != OK) Seq(s"$where: ${status(result)}")
          else {
            val d = Jsoup.parse(contentAsString(result))
            def section(s: String) = Option(d.getElementById(s"round-rules-$s"))
            val problems = Seq("name", "files", "coi").flatMap { s =>
              section(s) match {
                case None => Seq(s"$where: no section $s")
                case Some(e) =>
                  val mode   = e.attr("data-mode")
                  val reason = Option(e.selectFirst(".wlx-rules-reason")).map(_.text)
                  // a round given out keeps today's way into its files, "Edit source and filters…", until part 2
                  val givenOutFiles = s == "files" && !Phase.setup(phase) && !Phase.creating(phase)
                  want(s) match {
                    case flow.Availability.Offered if givenOutFiles =>
                      Option.when(mode != "read" || e.select("a#round-form-source-edit").size != 1)(s"$where: $s offered, $mode, no way in").toSeq
                    case flow.Availability.Offered =>
                      Option.when(mode != "open" || e.select("input, select, textarea").isEmpty)(s"$where: $s offered, $mode").toSeq
                    case flow.Availability.Refused(key) =>
                      Option.when(mode != "read" || reason.forall(_.isEmpty) ||
                          (key != "round.membership.half.applied" && key != "round.quorum.half.applied" &&
                            !reason.exists(_.contains(messages(key, r.number).take(40)))))(s"$where: $s refused ($key), $mode, $reason").toSeq
                    // the files of a round still set up: the old form's sentence for those who administer it (R6)
                    case flow.Availability.Hidden if s == "files" && Phase.setup(phase) && account != c.organizer =>
                      Option.when(mode != "read" || !reason.contains(messages("round.filters.locked")))(s"$where: $s hidden while set up, $mode, $reason").toSeq
                    case flow.Availability.Hidden =>
                      Option.when(mode != "read" || reason.isDefined)(s"$where: $s hidden, $mode, $reason").toSeq
                  }
              }
            }
            val cache = Option.when((want("cache") == flow.Availability.Offered) != section("cache").isDefined)(
              s"$where: the cache's section ${section("cache").isDefined}, ${want("cache")}")
            val saveShown = d.select("form#round-form button[type=submit], form#round-form input[type=submit]").size > 0
            val anyOpen   = want.filter { case (k, _) => k != "cache" }.values.exists(_ == flow.Availability.Offered)
            val save = Option.when(saveShown != anyOpen)(s"$where: Save shown $saveShown, a section open $anyOpen")
            val one  = Option.when(d.select("h1").size != 1)(s"$where: h1s")
            problems ++ cache ++ save ++ one
          }
        }
        seen.flatten must beEmpty
      }
    }

    "give an organizer every section read, with no form, no CSRF field, no button that posts, in every phase" in {
      testDbApp { app =>
        val c = phaseContest()
        val seen = for (phase <- Phase.all) yield {
          val r = roundIn(c, phase)
          val result = route(app, FakeRequest(GET, rules(r)).withSession(Secured.UserName -> c.organizer.email).withCSRFToken).get
          val d = Jsoup.parse(contentAsString(result))
          // the round's frame and its tab (the top bar's own forms, the theme's and the account's, are every page's)
          val frame = d.select("#round-frame")
          Seq(
            Option.when(status(result) != OK || frame.isEmpty)(s"${phase.id}: ${status(result)}"),
            Option.when(frame.select("form, input[name=csrfToken], button[type=submit], input[type=submit]").size > 0 || frame.outerHtml.contains("csrfToken"))(
              s"${phase.id}: a form, a CSRF field or a submit button"),
            Option.when(d.select("section[data-mode=open]").size > 0)(s"${phase.id}: an open section"),
            Option.when(d.select("#round-rules-name[data-mode=read] dd[data-field=name]").size != 1)(s"${phase.id}: no read name"),
            Option.when(d.select("#round-rules-files[data-mode=read] [data-field=source]").size != 1)(s"${phase.id}: no read source")
          ).flatten
        }
        seen.flatten must beEmpty
      }
    }

    "show the rating, the texts for the jurors and the jurors per file nowhere on File rules, in any phase, for an admin or an organizer (question B3)" in {
      testDbApp { app =>
        val c = phaseContest()
        val gone = "#voteType_field, #maxRate_field, #averageRule_field, #worstMark_field, #round-criteria, select[name^=criteria], " +
          "#directions_field, #coordinatorNote_field, #deadline_field, select[name=distribution], #round-form-texts-link, " +
          "#round-form-rating-link, #round-quorum-form-link, #round-info-rating, #round-info-about, #round-info-jurors"
        val seen = for {
          phase   <- Phase.all
          r        = roundIn(c, phase)
          account <- Seq(c.admin, c.organizer)
          d        = Jsoup.parse(contentAsString(route(app, FakeRequest(GET, rules(r)).withSession(Secured.UserName -> account.email).withCSRFToken).get))
          found    = d.select(gone).asScala.map(e => Option(e.id).filter(_.nonEmpty).getOrElse(e.tagName + e.attr("name")))
          if found.nonEmpty
        } yield s"${phase.id}, ${account.email}: $found"
        seen must beEmpty
      }
    }

    "show the conflicts of interest's disqualified files as a link to Matching files' Disqualified tab, with the filter, for an admin and an organizer" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = roundIn(c, Phase.Stopped)
        val id = r.getId
        scalikejdbc.DB.autoCommit { implicit s =>
          scalikejdbc.SQL(s"UPDATE round_image SET status = 'dq' WHERE round_id = $id LIMIT 1").update.apply()
        }
        val links = Seq(c.admin, c.organizer).map { u =>
          val d = doc(app, Who(u.email, Some(u), Some(c.id)), rules(r) + "?status=active")
          (d.select("#round-rules-coi #round-rules-files-dq-link").attr("href"), d.select("#round-rules-coi #round-rules-files-dq-link").text)
        }
        links === Seq.fill(2)((s"/admin/rounds/$id/files?tab=dq&status=active", "1 disqualified"))
      }
    }

    "carry the Rounds page's filter on the lineage links (findings 18 to 20)" in {
      testDbApp { app =>
        val c = phaseContest()
        val first = roundIn(c, Phase.Stopped)
        val next = roundDao.create(Round(None, 9, Some("Next"), c.id, previous = Some(first.getId.toString)))
        val d = doc(app, Who("admin", Some(c.admin), Some(c.id)), rules(next) + "?status=active")
        d.select("#round-links a").asScala.map(_.attr("href")).toSeq === Seq(s"/roundstat/${first.getId}?status=active")
      }
    }

    "send the retired …/edit's old `section=rating` to Jurors and voting's Rating section, and `section=files` to File rules' filters (RoundRulesPage)" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = roundIn(c, Phase.Stopped)
        val id = r.getId
        def edit(q: String) = answer(get(app, Who("admin", Some(c.admin), Some(c.id)), s"/admin/rounds/edit?id=$id&contestId=${c.id}$q"))
        (edit("&section=rating&status=active") === s"303 to /admin/rounds/$id/jurors?status=active#round-jurors-rating") and
          (edit("&section=files&status=active") === s"303 to /admin/rounds/$id/rules?section=files&status=active")
      }
    }
  }

  "the round's other tabs, given Round info's parts [task B3; question B5]" should {

    "say the rating on Statistics, #round-stat-rating, to an organizer in every phase, and to an admin wherever Jurors and voting gives it no Rating through a link (its tab not yet a link: files being matched, none matched, a re-apply unfinished; while the round is created)" in {
      testDbApp { app =>
        val c = phaseContest()
        // Jurors and voting a link with the rating on it: the jurors form at step 3, the Rating section given out or held
        val ratingPhases = Phase.givenOut ++ Phase.held + Phase.Ready
        val seen = for {
          phase   <- Phase.all
          r        = roundIn(c, phase)
          account <- Seq(c.admin, c.organizer)
          d        = Jsoup.parse(contentAsString(route(app, FakeRequest(GET, s"/roundstat/${r.getId}")
                       .withSession(Secured.UserName -> account.email).withHeaders(ACCEPT_LANGUAGE -> "en").withCSRFToken).get))
          want     = account == c.organizer || !ratingPhases(phase)
          line     = Option(d.getElementById("round-stat-rating"))
          if line.isDefined != want || line.exists(!_.text.contains("Yes/No"))
        } yield s"${phase.id}, ${account.email}: ${line.map(_.text)}, expected ${if (want) "a line" else "none"}"
        seen must beEmpty
      }
    }

    "say Active or Inactive in the header's state of a round frozen for another round's job or left frozen, which the state's words do not say" in {
      testDbApp { app =>
        val c = phaseContest()
        val seen = for {
          phase <- Seq(Phase.FrozenForOther, Phase.LeftFrozen, Phase.Open, Phase.Stopped)
          r      = roundDao.findById(roundIn(c, phase).getId).get
          d      = doc(app, Who("organizer", Some(c.organizer), Some(c.id)), rules(r))
        } yield phase.id -> Option(d.getElementById("round-header-state-badge")).map(_.text)
        seen === Seq("frozen_for_other" -> Some("Inactive"), "left_frozen" -> Some("Inactive"), "open" -> None, "stopped" -> None)
      }
    }
  }

  "the fix round after the whole-branch review [R2 to R6]" should {

    "post `reapply`, name the button Re-apply and have the filters to change from one value: a round form whose state allows a re-apply but whose Which files is read (a job read by the phase) posts neither [R2]" in {
      testDbApp { implicit app =>
        val c = phaseContest()
        implicit val messages: play.api.i18n.Messages = messagesEn(app)
        implicit val request: play.api.mvc.RequestHeader = FakeRequest(GET, "/").withCSRFToken
        implicit val flash: play.api.mvc.Flash = play.api.mvc.Flash()
        def render(r: Round, phase: Phase, facts: flow.RoundFacts): Document = {
          val page = RoundRulesPage(r, Seq(r), phase, RoundRulesPage.availability(phase, flow.Viewer.Admin, facts), None,
            RoundChanges.values(r, Nil))
          val state = RoundFormState(edit = RoundEditState(stored = Some(r), isNew = false, reapply = true), rules = Some(page))
          Jsoup.parse(views.html.editRound(c.admin, EditRound.editRoundForm.fill(EditRound(r, Nil)), rounds = Seq(r),
            contestId = Some(c.id), jurors = Nil, jurorsMapping = EditRound.jurorsMapping, state = state).body)
        }
        def seen(d: Document) = (d.select("form#round-form input[name=reapply]").size, d.select("#sourceMode_field").size,
          d.select("#uploadRule_field").size, d.select("form#round-form input[type=submit]").attr("value"))
        val r = roundDao.findById(roundIn(c, Phase.Ready).getId).get
        (seen(render(r, Phase.Matching, flow.RoundFacts(failedListCreation = true))) === ((0, 0, 0, "Save"))) and
          (seen(render(r, Phase.Ready, flow.RoundFacts(failedListCreation = true))) === ((1, 1, 1, "Re-apply filters")))
      }
    }

    "keep, on a Save of File rules as a browser posts it, every stored value the form no longer shows, in every phase: only the name changes [R3]" in {
      testDbApp { app =>
        val c     = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val criterion = CriterionJdbc.add("Composition", None).toOption.get
        def row(id: Long): Map[String, String] = scalikejdbc.DB.autoCommit { implicit s =>
          scalikejdbc.SQL(s"SELECT * FROM round WHERE id = $id").map(_.toMap().map { case (k, v) => k -> String.valueOf(v) })
            .single.apply().get
        }
        val seen = for (phase <- Phase.all) yield {
          val id = roundIn(c, phase).getId
          // other than the defaults: a rating of 10 with its file score rule and worst mark, two jurors per file, the
          // texts for the jurors, a criterion
          scalikejdbc.DB.localTx { implicit s =>
            scalikejdbc.SQL(s"""UPDATE round SET rates = 10, distribution = 2, average_rule = 'assigned', worst_mark = 1,
              directions = 'Directions', coordinator_note = 'Note', deadline = '2027-01-02', created_at = created_at
              WHERE id = $id""").update.apply()
            RoundCriterion.insert(id, Seq(criterion.id))
          }
          val before = row(id)
          val form   = doc(app, admin, rules(roundDao.findById(id).get)).selectFirst("form#round-form").asInstanceOf[FormElement]
          val saved  = route(app, FakeRequest(POST, form.attr("action"))
            .withFormUrlEncodedBody((posted(form).filterNot(f => f._1 == "csrfToken" || f._1 == "name") :+ ("name" -> s"Renamed ${phase.id}")): _*)
            .withSession(Secured.UserName -> c.admin.email, Secured.CurrentContestId -> c.id.toString)
            .withHeaders(ACCEPT_LANGUAGE -> "en").withCSRFToken).get
          val code    = status(saved) // the save done before its row is read again
          val after   = row(id)
          val changed = before.keys.toSeq.sorted.filter(k => before(k) != after(k))
          Option.when(code != SEE_OTHER || changed != Seq("name") || after("name") != s"Renamed ${phase.id}" ||
              RoundCriterion.idsOf(id) != Seq(criterion.id))(
            s"${phase.id}: $code to ${redirectLocation(saved)} ${flash(saved).data}, changed ${changed.map(k => s"$k ${before(k)} -> ${after(k)}")}, criteria ${RoundCriterion.idsOf(id)}")
        }
        seen.flatten must beEmpty
      }
    }

    "give a member of two contests, an admin in another and an organizer in the round's, whose session is in the other, File rules read, with no form and no CSRF field, the session switched; Add round and the retired …/edit refuse them (403) [R4]" in {
      testDbApp { app =>
        val c     = phaseContest()
        val other = phaseContest("WLE", "Nepal")
        val two   = User.create(User("two-contests@example.com", "two-contests@example.com", None, Set(User.ADMIN_ROLE),
          Some("hash"), other.contest.id))
        UserContestJdbc.createMembership(two.getId, c.id, User.ORG_COM_ROLES.head)
        val who    = Who("two-contests", Some(two), Some(other.id))
        val r      = roundIn(c, Phase.Open)
        val result = get(app, who, rules(r))
        val d      = Jsoup.parse(contentAsString(result))
        val frame  = d.select("#round-frame")
        (status(result) === OK) and (isInfo(d) must beTrue) and (isForm(d, r) must beFalse) and
          (frame.select("form, input[name=csrfToken]").size === 0) and
          (session(result).get(Secured.CurrentContestId) must beSome(c.id.toString)) and
          (answer(get(app, who, s"/admin/rounds/new?contestId=${c.id}")) === "403") and
          (answer(get(app, who, s"/admin/rounds/edit?id=${r.getId}&contestId=${c.id}")) === "403") and
          (answer(get(app, who, s"/admin/rounds/edit?contestId=${c.id}")) === "403")
      }
    }

    "say on Statistics, to an admin and an organizer, the jurors' number and the jurors per file of a round not yet given out once its jurors are chosen, in every phase; the jurors per file alone once given out; neither before a juror is chosen [R5]" in {
      testDbApp { app =>
        val c = phaseContest()
        def stat(account: User, r: Round) = Jsoup.parse(contentAsString(route(app, FakeRequest(GET, s"/roundstat/${r.getId}")
          .withSession(Secured.UserName -> account.email).withHeaders(ACCEPT_LANGUAGE -> "en").withCSRFToken).get))
        val seen = for {
          phase   <- Phase.all
          round    = roundIn(c, phase)
          r        = roundDao.findById(round.getId).get
          _        = if (r.distributing && RoundUser.byRoundId(r.getId).isEmpty)
                       r.addUsers(c.jurors.map(j => RoundUser(r.getId, j.getId, "jury", active = true)))
          account <- Seq(c.admin, c.organizer)
          d        = stat(account, r)
          count    = Option(d.getElementById("round-jurors-count-line")).map(_.text)
          perFile  = Option(d.getElementById("round-quorum-line")).map(_.text)
          want     = if (r.distributing) Some("Jurors: 2") else None
          if count != want || !perFile.exists(_.startsWith("Jurors per file"))
        } yield s"${phase.id}, ${account.email}: $count, $perFile"
        val none = roundIn(c, Phase.Ready)
        val bare = Seq(c.admin, c.organizer).map(a => stat(a, none).select("#round-jurors-count-line, #round-quorum-line").size)
        (seen must beEmpty) and (bare === Seq(0, 0))
      }
    }

    "say under an admin's Which files why it is read while the round's files are being matched or its review has votes (round.filters.locked, as the old form said it); an organizer's no reason [R6]" in {
      testDbApp { app =>
        val c        = phaseContest()
        val messages = messagesEn(app)
        val matching = roundIn(c, Phase.Matching)
        val voted    = roundIn(c, Phase.Ready)
        scalikejdbc.DB.autoCommit { implicit s =>
          scalikejdbc.SQL(s"""INSERT INTO vote (page_id, jury_id, round_id, rate)
            SELECT page_id, ${c.jurors.head.getId}, round_id, 1 FROM round_image WHERE round_id = ${voted.getId} LIMIT 1""").update.apply()
        }
        def files(account: User, r: Round) = {
          val d = doc(app, Who(account.email, Some(account), Some(c.id)), rules(r))
          (d.select("#round-rules-files").attr("data-mode"), d.select("#round-rules-files .wlx-rules-reason").text)
        }
        val locked = messages("round.filters.locked")
        (Seq(matching, voted).map(files(c.admin, _)) === Seq(("read", locked), ("read", locked))) and
          (Seq(matching, voted).map(files(c.root, _)) === Seq(("read", locked), ("read", locked))) and
          (Seq(matching, voted).map(files(c.organizer, _)) === Seq(("read", ""), ("read", "")))
      }
    }
  }
}
