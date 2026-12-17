package controllers
package round.edit

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, FormElement}
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.RoundPhaseFixtures.Who
import testkit.SharedWikimedia.Fakes
import testkit.{AppDbSpec, CsrfTestApp, RoundPhaseFixtures}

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
class RoundRulesPageSpec extends AppDbSpec with RoundPhaseFixtures {

  private def get(app: Application, who: Who, path: String): Future[Result] = {
    val base = FakeRequest(GET, path).withHeaders(ACCEPT_LANGUAGE -> "en")
    val signed = who.user.fold(base)(u =>
      base.withSession((Seq(Secured.UserName -> u.email) ++ who.current.map(Secured.CurrentContestId -> _.toString)): _*))
    route(app, signed.withCSRFToken).get
  }

  /** What a page answers: "200", "403", "404", "sign-in" (a redirect to the sign-in page), "303 to <location>". */
  private def answer(result: Future[Result]): String = status(result) match {
    case SEE_OTHER | FOUND if redirectLocation(result).exists(_.startsWith("/auth")) => "sign-in"
    case SEE_OTHER | FOUND => s"${status(result)} to ${redirectLocation(result).getOrElse("")}"
    case code              => code.toString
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
    form.elements.asScala.toSeq.filter(e =>
      e.hasAttr("name") && !e.hasAttr("disabled") && e.tagName != "button").flatMap { e =>
      val name = e.attr("name")
      e.tagName match {
        case "select" =>
          val selected = e.select("option[selected]").asScala.toSeq
          val chosen =
            if (selected.nonEmpty || e.hasAttr("multiple")) selected else e.select("option").asScala.toSeq.take(1)
          chosen.map(o => name -> (if (o.hasAttr("value")) o.attr("value") else o.text))
        case "textarea" => Seq(name -> e.wholeText)
        case _          => e.attr("type").toLowerCase match {
            case "checkbox" | "radio" =>
              if (e.hasAttr("checked")) Seq(name -> (if (e.hasAttr("value")) e.attr("value") else "on")) else Nil
            case "submit" | "button" | "file" | "image" | "reset" => Nil
            case _                                                => Seq(name -> e.attr("value"))
          }
      }
    }

  /** A form of a page posted as a browser posts it ([[posted]]), to its action. */
  private def submit(app: Application, who: Who, form: FormElement): Future[Result] =
    route(app,
      FakeRequest(POST, form.attr("action"))
        .withFormUrlEncodedBody(posted(form).filterNot(_._1 == "csrfToken"): _*)
        .withSession(Secured.UserName -> who.user.get.email).withHeaders(ACCEPT_LANGUAGE -> "en").withCSRFToken)
      .get

  private def rules(r: Round) = s"/admin/rounds/${r.getId}/rules"

  /** The round form of `r` (not the new-round form, not Round info): its one form, or (given out, task B5) its sections'
    * own forms, each naming the round.
    */
  private def isForm(d: Document, r: Round): Boolean =
    (d.select("form#round-form").size == 1 && Option(d.getElementById("id")).exists(
      _.attr("value") == r.getId.toString)) ||
      d.select(s"#round-rules-name form input[name=id][value=${r.getId}]").size == 1

  /** File rules read (Round info's content before task B3): every section read, no form. */
  private def isInfo(d: Document): Boolean =
    d.select("section#round-rules-name[data-mode=read]").size == 1 && d.select("#round-frame form").isEmpty

  "File rules at …/rounds/{id}/rules" should {

    "open the round form for those who administer the round (an admin, root, an admin who judges it) and File rules read for an organizer, in a phase of the setup and once given out; File rules marked as the page's own tab" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c, series = false)
        val seen = for {
          phase <- Seq(Phase.Ready, Phase.Open, Phase.Stopped)
          r = roundIn(c, phase)
          who <- Seq(a.admin, a.root, a.adminJuror, a.organizer)
        } yield {
          val d = doc(app, who, rules(r))
          val form = who != a.organizer
          val own = d.select("span#round-header-tab-rules[aria-current]").size == 1 && d.select(
            "a#round-header-tab-rules").isEmpty
          Option.when(!(if (form) isForm(d, r) else isInfo(d)) || !own)(
            s"${phase.id}, ${who.name}: form ${isForm(d, r)}, info ${isInfo(d)}, own tab $own")
        }
        seen.flatten must beEmpty
      }
    }

    "refuse a juror, an inactive membership and another contest's admin as Round info did (403), send the signed out to the sign-in page, answer 404 for a missing round" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c, series = false)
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
        val a = viewers(c, series = false)
        val r = roundIn(c, Phase.Open)
        UserContestJdbc.createMembership(a.other.admin.getId, c.id, User.ADMIN_ROLE)
        val result = get(app, a.otherAdmin, rules(r))
        (status(result) === OK) and (session(result).get(Secured.CurrentContestId) must beSome(c.id.toString))
      }
    }

    "take no origin and have no Cancel; its Save land back on it with its message and the Rounds page's filter, whatever `from` it posts; a re-apply on Matching files" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c, series = false)
        val stopped = roundIn(c, Phase.Stopped)
        val ready = roundIn(c, Phase.Ready)
        val page = doc(app, a.admin, rules(stopped) + "?status=active&from=stat")
        // given out: Name and track's own form (task B5)
        val form = page.selectFirst("#round-rules-name form").asInstanceOf[FormElement]
        val saved = submit(app, a.admin, form)
        val reapplyPage = doc(app, a.admin, rules(ready) + "?status=active")
        val reapplied = submit(app, a.admin, reapplyPage.selectFirst("form#round-form").asInstanceOf[FormElement])
        (page.select("#round-form-cancel").size === 0) and
          (form.attr("action") === "/admin/rounds/save?status=active") and
          (form.select("input[name=from]").size === 0) and
          (answer(saved) === s"303 to ${rules(stopped)}?status=active") and
          (flash(saved).get("success") must beSome(contain("is saved"))) and
          (reapplyPage.select("input[name=reapply][value=true]").size === 1) and
          (answer(reapplied) === s"303 to /admin/rounds/${ready.getId}/files?status=active")
      }
    }

    "name the round in a re-apply's confirmation by the name it saves, not the one it had (review of #373)" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c, series = false)
        val ready = roundIn(c, Phase.Ready)
        val form = doc(app, a.admin, rules(ready)).selectFirst("form#round-form").asInstanceOf[FormElement]
        form.selectFirst("input[name=name]").`val`("Renamed on re-apply")
        val reapplied = submit(app, a.admin, form)
        val m = messagesEn(app)
        (status(reapplied) === SEE_OTHER) and
          (Round.findById(ready.getId).flatMap(_.name) must beSome("Renamed on re-apply")) and
          (flash(reapplied).get("success") must beSome(
            m("round.reapply.started", m("round.label.named", "Renamed on re-apply"))))
      }
    }

    "land the header's Start pressed on it back on it, with the Rounds page's filter" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c, series = false)
        val stopped = roundIn(c, Phase.Stopped)
        val page = doc(app, a.admin, rules(stopped) + "?status=active")
        val start = page.selectFirst("#round-header-start-stop form").asInstanceOf[FormElement]
        val fields = posted(start).toMap
        (fields.get("from") must beSome("rules")) and
          (answer(submit(app, a.admin, start)) === s"303 to ${rules(stopped)}?status=active")
      }
    }

    "be the File rules tab of every tab, with the Rounds page's filter and no origin, for an admin and an organizer" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c, series = false)
        val r = roundIn(c, Phase.Open)
        val id = r.getId
        val tabs = for {
          who <- Seq(a.admin, a.organizer)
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
        val c = phaseContest()
        val a = viewers(c, series = false)
        val add = s"/admin/rounds/new?contestId=${c.id}"
        val d = doc(app, a.admin, add + "&status=active&from=stat")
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
        val c = phaseContest()
        val a = viewers(c, series = false)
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
        val a = viewers(c, series = false)
        val r = roundIn(c, Phase.Ready)
        val id = r.getId
        def edit(query: String) = answer(get(app, a.admin, s"/admin/rounds/edit?id=$id&contestId=${c.id}$query"))
        (edit(
          "&from=info&status=active&section=files") === s"303 to /admin/rounds/$id/rules?section=files&status=active") and
          // the rating is Jurors and voting's since task B3 (question B3)
          (edit("&section=rating") === s"303 to /admin/rounds/$id/jurors#round-jurors-rating") and
          (edit(
            "&section=%3Cscript%3E&from=https%3A%2F%2Fevil.example&status=bogus") === s"303 to /admin/rounds/$id/rules") and
          (edit("&topImages=5&submitToken=" + java.util.UUID.randomUUID()) === s"303 to /admin/rounds/$id/rules") and
          (answer(
            get(app, a.root, s"/admin/rounds/edit?id=$id&contestId=${c.id}")) === s"303 to /admin/rounds/$id/rules")
      }
    }

    "redirect without an id, or with a round of another contest or none, to the new-round form of the contest it names, with topImages and a token of its own format; a token a saved round holds to that round's File rules" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c, series = false)
        val r = roundIn(c, Phase.Open)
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
        val a = viewers(c, series = false)
        val r = roundIn(c, Phase.Open)
        val withId = s"/admin/rounds/edit?id=${r.getId}&contestId=${c.id}"
        val noId = s"/admin/rounds/edit?contestId=${c.id}"
        (Seq(a.organizer, a.juror, a.inactive, a.otherAdmin).flatMap(w =>
          Seq(withId, noId).map(p => w.name -> answer(get(app, w, p)))) ===
          Seq("organizer", "juror", "inactive", "other-admin").flatMap(n => Seq(n -> "403", n -> "403"))) and
          (answer(get(app, a.admin, s"/admin/rounds/edit?id=${r.getId}&contestId=${a.other.id}")) === "403") and
          (answer(get(app, a.signedOut, withId)) === "sign-in")
      }
    }
  }

  "the retired address …/info" should {

    "redirect to File rules with the Rounds page's filter, nothing else, for whom Round info opened; refuse the others as it did; 404 for a missing round" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c, series = false)
        val r = roundIn(c, Phase.Open)
        val id = r.getId
        val info = s"/admin/rounds/$id/info?status=active&type=rated&from=stat&section=files"
        val to = s"303 to /admin/rounds/$id/rules?status=active&type=rated"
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
    val button = if (actions("round-form-reapply") == flow.Availability.Offered) actions("round-form-reapply")
    else actions("round-form-save")
    if (Phase.setup(phase) || Phase.creating(phase))
      Map("name" -> button, "files" -> (if (Phase.setup(phase)) actions("round-form-reapply") else button),
        "coi" -> button,
        "new-files" -> button, "cache" -> actions("round-cache-start"))
    // given out (task B5): each section its own form and button
    else Map("name" -> actions("round-form-save"), "files" -> actions("round-source-preview-submit"),
      "coi" -> actions("round-coi-save"), "new-files" -> actions("round-new-files"),
      "cache" -> actions("round-cache-start"))
  }

  "File rules' sections [task B3; Review Focus 5]" should {

    "show each section open where flow.RoundActions offers its action, read with the action's reason where it refuses it, read where it hides it, for a round of every phase, for an admin, root, a series admin, the admin who judges the open round and an organizer; no Save or Re-apply it does not offer" in {
      testDbApp { app =>
        val c = phaseContest()
        val messages = messagesEn(app)
        val series = seriesAdmin(c)
        val accounts = Seq(c.admin, c.root, series, c.adminJuror, c.organizer)
        val seen = for {
          phase <- Phase.all
          round = roundIn(c, phase)
          account <- accounts
        } yield {
          val r = roundDao.findById(round.getId).get
          val user = Secured.withDerivedRoles(sessionOf(account, c.id))
          val viewer = RoundViewers.of(user, r).get
          val want = expected(phase, flow.RoundActions.of(phase, viewer, RoundActionFacts.read(user, r)))
          val result = route(app,
            FakeRequest(GET, rules(r)).withSession(Secured.UserName -> account.email)
              .withHeaders(ACCEPT_LANGUAGE -> "en").withCSRFToken)
            .get
          val where = s"${phase.id}, ${account.email}"
          if (status(result) != OK) Seq(s"$where: ${status(result)}")
          else {
            val d = Jsoup.parse(contentAsString(result))
            def section(s: String) = Option(d.getElementById(s"round-rules-$s"))
            val problems = Seq("name", "files", "coi").flatMap { s =>
              section(s) match {
                case None    => Seq(s"$where: no section $s")
                case Some(e) =>
                  val mode = e.attr("data-mode")
                  val reason = Option(e.selectFirst(".wlx-rules-reason")).map(_.text)
                  want(s) match {
                    case flow.Availability.Offered =>
                      Option.when(mode != "open" || e.select("input, select, textarea").isEmpty)(
                        s"$where: $s offered, $mode").toSeq
                    case flow.Availability.Refused(key) =>
                      Option.when(mode != "read" || reason.forall(_.isEmpty) ||
                        (key != "round.membership.half.applied" && key != "round.quorum.half.applied" &&
                          !reason.exists(_.contains(messages(key, views.RoundLabel.of(r)(messages)).take(40)))))(
                        s"$where: $s refused ($key), $mode, $reason").toSeq
                    // the files of a round still set up: the old form's sentence for those who administer it (R6)
                    case flow.Availability.Hidden if s == "files" && Phase.setup(phase) && account != c.organizer =>
                      Option.when(mode != "read" || !reason.contains(messages("round.filters.locked")))(
                        s"$where: $s hidden while set up, $mode, $reason").toSeq
                    case flow.Availability.Hidden =>
                      Option.when(mode != "read" || reason.isDefined)(s"$where: $s hidden, $mode, $reason").toSeq
                  }
              }
            }
            val cache = Option.when((want("cache") == flow.Availability.Offered) != section("cache").isDefined)(
              s"$where: the cache's section ${section("cache").isDefined}, ${want("cache")}")
            // the one form's Save, or (given out, task B5) each section's own submit, exactly where its section is open
            val givenOut = !Phase.setup(phase) && !Phase.creating(phase)
            val save = if (givenOut)
              Seq("name", "files", "coi", "new-files").flatMap { s =>
                val shown = d.select(s"#round-rules-$s form button[type=submit]").size > 0
                Option.when(shown != (want(s) == flow.Availability.Offered))(
                  s"$where: $s's submit shown $shown, ${want(s)}")
              }
            else {
              val saveShown =
                d.select("form#round-form button[type=submit], form#round-form input[type=submit]").size > 0
              val anyOpen = want.filter { case (k, _) => k != "cache" }.values.exists(_ == flow.Availability.Offered)
              Option.when(saveShown != anyOpen)(s"$where: Save shown $saveShown, a section open $anyOpen").toSeq
            }
            val one = Option.when(d.select("h1").size != 1)(s"$where: h1s")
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
          val result =
            route(app, FakeRequest(GET, rules(r)).withSession(Secured.UserName -> c.organizer.email).withCSRFToken).get
          val d = Jsoup.parse(contentAsString(result))
          // the round's frame and its tab (the top bar's own forms, the theme's and the account's, are every page's)
          val frame = d.select("#round-frame")
          Seq(
            Option.when(status(result) != OK || frame.isEmpty)(s"${phase.id}: ${status(result)}"),
            Option.when(frame.select(
              "form, input[name=csrfToken], button[type=submit], input[type=submit]").size > 0 || frame.outerHtml.contains(
              "csrfToken"
            ))(
              s"${phase.id}: a form, a CSRF field or a submit button"),
            Option.when(d.select("section[data-mode=open]").size > 0)(s"${phase.id}: an open section"),
            Option.when(d.select("#round-rules-name[data-mode=read] dd[data-field=name]").size != 1)(
              s"${phase.id}: no read name"),
            Option.when(d.select("#round-rules-files[data-mode=read] [data-field=source]").size != 1)(
              s"${phase.id}: no read source")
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
          phase <- Phase.all
          r = roundIn(c, phase)
          account <- Seq(c.admin, c.organizer)
          d = Jsoup.parse(contentAsString(
            route(app, FakeRequest(GET, rules(r)).withSession(Secured.UserName -> account.email).withCSRFToken).get))
          found = d.select(gone).asScala.map(e => Option(e.id).filter(_.nonEmpty).getOrElse(e.tagName + e.attr("name")))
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
          (d.select("#round-rules-coi #round-rules-files-dq-link").attr("href"),
            d.select("#round-rules-coi #round-rules-files-dq-link").text)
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
        def edit(q: String) =
          answer(get(app, Who("admin", Some(c.admin), Some(c.id)), s"/admin/rounds/edit?id=$id&contestId=${c.id}$q"))
        (edit(
          "&section=rating&status=active") === s"303 to /admin/rounds/$id/jurors?status=active#round-jurors-rating") and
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
          phase <- Phase.all
          r = roundIn(c, phase)
          account <- Seq(c.admin, c.organizer)
          d = Jsoup.parse(contentAsString(route(app,
            FakeRequest(GET, s"/roundstat/${r.getId}")
              .withSession(Secured.UserName -> account.email).withHeaders(ACCEPT_LANGUAGE -> "en").withCSRFToken)
            .get))
          want = account == c.organizer || !ratingPhases(phase)
          line = Option(d.getElementById("round-stat-rating"))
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
          r = roundDao.findById(roundIn(c, phase).getId).get
          d = doc(app, Who("organizer", Some(c.organizer), Some(c.id)), rules(r))
        } yield phase.id -> Option(d.getElementById("round-header-state-badge")).map(_.text)
        seen === Seq("frozen_for_other" -> Some("Inactive"), "left_frozen" -> Some("Inactive"), "open" -> None,
          "stopped" -> None)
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
          val state =
            RoundFormState(edit = RoundEditState(stored = Some(r), isNew = false, reapply = true), rules = Some(page))
          Jsoup.parse(views.html.editRound(c.admin, EditRound.editRoundForm.fill(EditRound(r, Nil)), rounds = Seq(r),
            contestId = Some(c.id), jurors = Nil, jurorsMapping = EditRound.jurorsMapping, state = state).body)
        }
        def seen(d: Document) =
          (d.select("form#round-form input[name=reapply]").size, d.select("#sourceMode_field").size,
            d.select("#uploadRule_field").size, d.select("form#round-form input[type=submit]").attr("value"))
        val r = roundDao.findById(roundIn(c, Phase.Ready).getId).get
        (seen(render(r, Phase.Matching, flow.RoundFacts(failedListCreation = true))) === ((0, 0, 0, "Save"))) and
          (seen(render(r, Phase.Ready, flow.RoundFacts(failedListCreation = true))) === ((1, 1, 1, "Re-apply filters")))
      }
    }

    "keep, on a Save of File rules as a browser posts it, every stored value the form no longer shows, in every phase: only the name changes [R3]" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val criterion = CriterionJdbc.add("Composition", None).toOption.get
        def row(id: Long): Map[String, String] = scalikejdbc.DB.autoCommit { implicit s =>
          scalikejdbc.SQL(s"SELECT * FROM round WHERE id = $id").map(_.toMap().map { case (k, v) =>
            k -> String.valueOf(v)
          })
            .single.apply().get
        }
        val seen = for (phase <- Phase.all) yield {
          val id = roundIn(c, phase).getId
          // other than the defaults: a rating of 10 with its file score rule and worst mark, two jurors per file, the
          // texts for the jurors, a criterion
          scalikejdbc.DB.localTx { implicit s =>
            scalikejdbc.SQL(
              s"""UPDATE round SET rates = 10, distribution = 2, average_rule = 'assigned', worst_mark = 1,
              directions = 'Directions', coordinator_note = 'Note', deadline = '2027-01-02', created_at = created_at
              WHERE id = $id""").update.apply()
            RoundCriterion.insert(id, Seq(criterion.id))
          }
          val before = row(id)
          // the one form, or (given out, task B5) Name and track's own form
          val page = doc(app, admin, rules(roundDao.findById(id).get))
          val form = Option(page.selectFirst("#round-rules-name form")).getOrElse(
            page.selectFirst("form#round-form")).asInstanceOf[FormElement]
          val saved = route(app,
            FakeRequest(POST, form.attr("action"))
              .withFormUrlEncodedBody((posted(form).filterNot(f =>
                f._1 == "csrfToken" || f._1 == "name") :+ ("name" -> s"Renamed ${phase.id}")): _*)
              .withSession(Secured.UserName -> c.admin.email, Secured.CurrentContestId -> c.id.toString)
              .withHeaders(ACCEPT_LANGUAGE -> "en").withCSRFToken)
            .get
          val code = status(saved) // the save done before its row is read again
          val after = row(id)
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
        val c = phaseContest()
        val other = phaseContest("WLE", "Nepal")
        val two = User.create(User("two-contests@example.com", "two-contests@example.com", None, Set(User.ADMIN_ROLE),
          Some("hash"), other.contest.id))
        UserContestJdbc.createMembership(two.getId, c.id, User.ORG_COM_ROLES.head)
        val who = Who("two-contests", Some(two), Some(other.id))
        val r = roundIn(c, Phase.Open)
        val result = get(app, who, rules(r))
        val d = Jsoup.parse(contentAsString(result))
        val frame = d.select("#round-frame")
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
        def stat(account: User, r: Round) = Jsoup.parse(contentAsString(route(app,
          FakeRequest(GET, s"/roundstat/${r.getId}")
            .withSession(Secured.UserName -> account.email).withHeaders(ACCEPT_LANGUAGE -> "en").withCSRFToken)
          .get))
        val seen = for {
          phase <- Phase.all
          round = roundIn(c, phase)
          r = roundDao.findById(round.getId).get
          _ = if (r.distributing && RoundUser.byRoundId(r.getId).isEmpty)
            r.addUsers(c.jurors.map(j => RoundUser(r.getId, j.getId, "jury", active = true)))
          account <- Seq(c.admin, c.organizer)
          d = stat(account, r)
          count = Option(d.getElementById("round-jurors-count-line")).map(_.text)
          perFile = Option(d.getElementById("round-quorum-line")).map(_.text)
          want = if (r.distributing) Some("Jurors: 2") else None
          if count != want || !perFile.exists(_.startsWith("Jurors per file"))
        } yield s"${phase.id}, ${account.email}: $count, $perFile"
        val none = roundIn(c, Phase.Ready)
        val bare =
          Seq(c.admin, c.organizer).map(a => stat(a, none).select("#round-jurors-count-line, #round-quorum-line").size)
        (seen must beEmpty) and (bare === Seq(0, 0))
      }
    }

    "say under an admin's Which files why it is read while the round's files are being matched or its review has votes (round.filters.locked, as the old form said it); an organizer's no reason [R6]" in {
      testDbApp { app =>
        val c = phaseContest()
        val messages = messagesEn(app)
        val matching = roundIn(c, Phase.Matching)
        val voted = roundIn(c, Phase.Ready)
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

  // ---- task B5: the sections of a round given out as their own forms; "Edit source and filters…" retired ----

  /** A POST of `body` to `path` as `who` (None: signed out), the session in `current`. */
  private def postAs(app: Application, who: Who, path: String, body: Seq[(String, String)]): Future[Result] = {
    val base = FakeRequest(POST, path).withFormUrlEncodedBody(body: _*).withHeaders(ACCEPT_LANGUAGE -> "en")
    route(app,
      who.user.fold(base)(u =>
        base.withSession((Seq(Secured.UserName -> u.email) ++
          who.current.map(Secured.CurrentContestId -> _.toString)): _*))
        .withCSRFToken)
      .get
  }

  /** The round's stored row, every column as text. */
  private def roundRow(id: Long): Map[String, String] = scalikejdbc.DB.autoCommit { implicit s =>
    scalikejdbc.SQL(s"SELECT * FROM round WHERE id = $id").map(_.toMap().map { case (k, v) => k -> String.valueOf(v) })
      .single.apply().get
  }

  /** The columns of `before` that `after` changed. */
  private def changed(before: Map[String, String], after: Map[String, String]): Seq[String] =
    before.keys.toSeq.sorted.filter(k => before(k) != after(k))

  /** The jobs of round `id`, by kind. */
  private def jobsOf(id: Long): Seq[String] = scalikejdbc.DB.autoCommit { implicit s =>
    scalikejdbc.SQL(s"SELECT kind FROM job WHERE subject_id = $id ORDER BY id").map(_.string(1)).list.apply()
  }

  /** Other than the defaults: a rating of 10 with its file score rule and worst mark, two jurors per file, the texts for
    * the jurors, a track, a name, the conflicts left out or not: what no section of a round given out may change but its own.
    */
  private def storedOtherwise(id: Long, coi: Boolean): Unit = scalikejdbc.DB.localTx { implicit s =>
    scalikejdbc.SQL(s"""UPDATE round SET rates = 10, distribution = 2, average_rule = 'assigned', worst_mark = 1,
      directions = 'Directions', coordinator_note = 'Note', deadline = '2027-01-02', track = 'Finals', name = 'Stored',
      exclude_coi = ${if (coi) 1 else 0}, created_at = created_at WHERE id = $id""").update.apply()
  }

  /** Every field a section of File rules has, and some that left the form: a crafted post of all of them. */
  private val everyField: Seq[(String, String)] = Seq("name" -> "Crafted", "trackLabel" -> "Crafted track",
    "trackShown" -> "true",
    "excludeCoi" -> "true", "fileList" -> "File:Crafted.jpg", "extrasToContest" -> "true",
    "extrasToContestConfirmed" -> "true",
    "newImages" -> "true", "topUpWaiting" -> "true", "directions" -> "Crafted", "coordinatorNote" -> "Crafted",
    "deadline" -> "2030-01-01", "detailsShown" -> "true", "voteType" -> "rated", "maxRate" -> "3",
    "averageRule" -> "mean",
    "worstMark" -> "false", "worstMarkShown" -> "true", "distribution" -> "1", "minMpx" -> "5", "minSize" -> "No",
    "mediaType" -> "all", "sourceMode" -> "list", "sourceFileList" -> "File:Crafted.jpg",
    "sourceControlsShown" -> "true",
    "reapply" -> "true", "uploadRule" -> "custom", "uploadRuleShown" -> "true", "uploadFirstDay" -> "2026-01-01",
    "uploadLastDay" -> "2026-01-31", "roles" -> "jury")

  /** An upload-date rule other than [[rich]]'s, as Which files' form would post it: no section's save may take it. */
  private val CraftedUpload: Seq[(String, String)] = Seq("uploadRule" -> "none", "uploadRuleShown" -> "true",
    "uploadFirstDay" -> "2026-02-01", "uploadLastDay" -> "2026-02-28")

  "File rules of a round given out [task B5]" should {

    "give those who administer it four forms, each its own submit inside it and named by its section's heading: Name and track and the conflicts of interest's Save and New and extra files' \"Give out the files\" to the save with their section, Which files to the preview with the old source edit page's fields; a round still set up keeps its one form" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c, series = false)
        val open = roundIn(c, Phase.Open)
        val ready = roundIn(c, Phase.Ready)
        val seen = for (who <- Seq(a.admin, a.root)) yield {
          val d = doc(app, who, rules(open) + "?status=active")
          def form(section: String) = Option(d.selectFirst(s"#round-rules-$section form"))
          def described(section: String) = form(section).map(f =>
            (f.attr("action"), f.select(s"input[name=section]").attr("value"),
              f.attr("aria-labelledby"), f.select("button[type=submit], input[type=submit]").asScala.map(_.id).toSeq))
          Seq(
            described("name") -> Some(
              ("/admin/rounds/save?status=active", "name", "round-rules-name-title", Seq("round-form-save"))),
            described("coi") -> Some(
              ("/admin/rounds/save?status=active", "coi", "round-rules-coi-title", Seq("round-coi-save"))),
            described("new-files") -> Some(
              ("/admin/rounds/save?status=active", "new-files", "round-rules-new-files-title",
                Seq("round-new-files"))),
            described("files") -> Some((s"/admin/rounds/${open.getId}/source/preview?from=rules&status=active", "",
              "round-rules-files-title",
              Seq("round-source-preview-submit")))
          ).collect { case (got, want) if got != want => s"${who.name}: $got, expected $want" } ++
            Seq("input[name=sourceMode]", "input[name=sourcePreview][value=true]",
              s"input[name=${RoundSourcePreviewController.ToContestShownField}][value=true]", "select[name=mediaType]",
              "#round-rules-files-help").filter(sel => d.select(s"#round-rules-files form#round-form $sel").isEmpty)
              .map(sel => s"${who.name}: Which files has no $sel") ++
            Option.when(d.select("#round-rules-files a#round-form-source-edit, a[href*=/source/edit]").size > 0)(
              s"${who.name}: a link to the old page") ++
            Option.when(d.select("h2").asScala.count(_.parents.asScala.exists(_.hasClass("wlx-rules-section"))) != 5)(
              s"${who.name}: h2s")
        }
        val setUp = doc(app, a.admin, rules(ready))
        (seen.flatten must beEmpty) and (setUp.select("form#round-form").attr("action") === "/admin/rounds/save") and
          (setUp.select("#round-frame form[action^=/admin/rounds/save]").size === 1) and
          (setUp.select("input[name=section]").size === 0)
      }
    }

    "change only its section's fields on each section's POST: a crafted post of another section's field, or of a field that left the form, changes nothing, queues nothing it does not ask" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val r = roundIn(c, Phase.Stopped)
        val id = r.getId
        storedOtherwise(id, coi = false)
        def send(section: String, fields: (String, String)*) =
          postAs(app, admin, "/admin/rounds/save",
            (Seq("id" -> id.toString, "section" -> section) ++ everyField.filterNot(f =>
              fields.exists(_._1 == f._1))) ++ fields)
        val before = roundRow(id)
        val jobs = jobsOf(id)
        // the name: the name and the track only
        val named = send("name", "name" -> "Renamed", "trackLabel" -> "Renamed track")
        status(named)
        val afterName = roundRow(id)
        val nameJobs = jobsOf(id)
        // the conflicts: the box only (its job queued)
        val coi = send("coi")
        status(coi)
        val afterCoi = roundRow(id)
        // the new files with nothing asked: refused, nothing written
        val nothing = postAs(app, admin, "/admin/rounds/save",
          Seq("id" -> id.toString, "section" -> "new-files",
            "name" -> "Crafted", "excludeCoi" -> "false", "trackLabel" -> "x", "trackShown" -> "true"))
        status(nothing)
        val afterNothing = roundRow(id)
        (status(named) === SEE_OTHER) and (redirectLocation(named) must beSome(rules(r))) and
          (changed(before, afterName) === Seq("name", "track")) and (afterName("name") === "Renamed") and
          (nameJobs === jobs) and
          // the flag only: the fixture's round has no conflict of interest to disqualify, so no job
          (status(coi) === SEE_OTHER) and (changed(afterName, afterCoi) === Seq("exclude_coi")) and
          (jobsOf(id) === jobs) and
          (status(nothing) === BAD_REQUEST) and (changed(afterCoi, afterNothing) must beEmpty) and
          (Jsoup.parse(contentAsString(nothing)).select("#round-rules-new-files #round-form-errors").text must
            contain(messagesEn(app)("round.new.files.nothing")))
      }
    }

    "give out new files from its section, the name and the box left as stored, with its own message" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val r = roundIn(c, Phase.Stopped)
        val id = r.getId
        storedOtherwise(id, coi = true)
        val form = doc(app, admin, rules(r)).selectFirst("#round-rules-new-files form").asInstanceOf[FormElement]
        // renamed by Name and track's save after this form was loaded: the confirmation names it as saved (review of #373)
        Round.updateById(id).withAttributes("name" -> "Renamed meanwhile")
        val before = roundRow(id)
        val given = route(app,
          FakeRequest(POST, form.attr("action"))
            .withFormUrlEncodedBody((posted(form).filterNot(f => f._1 == "csrfToken") :+ ("newImages" -> "true")): _*)
            .withSession(Secured.UserName -> c.admin.email).withHeaders(ACCEPT_LANGUAGE -> "en").withCSRFToken)
          .get
        status(given)
        val after = roundRow(id)
        (status(given) === SEE_OTHER) and (redirectLocation(given) must beSome(rules(r))) and
          (flash(given).get("success") must beSome(messagesEn(app)("round.new.files.started",
            messagesEn(app)("round.label.named", "Renamed meanwhile")))) and
          (Seq("name", "track", "exclude_coi", "rates", "distribution", "average_rule", "directions").map(after) ===
            Seq("name", "track", "exclude_coi", "rates", "distribution", "average_rule", "directions").map(before)) and
          (jobsOf(id).last === services.distribution.RoundDistributionHandler.Kind)
      }
    }

    "answer a post without a section, or with an unknown one, for a round given out (an old tab of the one form) with File rules again: the reason, nothing saved, the posted values in their sections" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val r = roundIn(c, Phase.Stopped)
        val id = r.getId
        storedOtherwise(id, coi = false)
        val before = roundRow(id)
        val jobs = jobsOf(id)
        val old = Seq("id" -> id.toString, "contest" -> c.id.toString, "number" -> r.number.toString, "roles" -> "jury",
          "voteType" -> "binary", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "name" -> "Typed name",
          "trackLabel" -> "Typed track", "trackShown" -> "true", "excludeCoi" -> "true", "fileList" -> "File:Typed.jpg")
        val results = Seq(postAs(app, admin, "/admin/rounds/save", old),
          postAs(app, admin, "/admin/rounds/save?status=active", old :+ ("section" -> "rating")))
        val messages = messagesEn(app)
        val seen = results.map { res =>
          val d = Jsoup.parse(contentAsString(res))
          (status(res),
            d.select("#round-rules-stale").text.contains(messages("round.rules.stale", views.RoundLabel.of(r)(messages))),
            d.select("#round-rules-name form input[name=name]").attr("value"),
            d.select("#round-rules-coi form input[name=excludeCoi][checked]").size,
            d.select("#round-rules-new-files form textarea[name=fileList]").text)
        }
        (seen === Seq.fill(2)((BAD_REQUEST, true, "Typed name", 1, "File:Typed.jpg"))) and
          (changed(before, roundRow(id)) must beEmpty) and (jobsOf(id) === jobs)
      }
    }

    "answer a stale tab with File rules again, the reason, nothing half saved, the posted values kept: the setup's form posted after the round was given out, a section's tick after a job took the round [Review Focus 3]" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val messages = messagesEn(app)
        // the setup's form, its GET while the round was ready, its POST once given out
        val ready = roundIn(c, Phase.Ready)
        val setup = doc(app, admin, rules(ready)).selectFirst("form#round-form").asInstanceOf[FormElement]
        services.TestRoundServices.roundService().distributeReviewed(ready.getId, c.admin.id,
          jurors = Some(c.jurors.flatMap(_.id)))
        val givenOut = roundRow(ready.getId)
        val jobs = jobsOf(ready.getId)
        val setupPost = route(app,
          FakeRequest(POST, setup.attr("action"))
            .withFormUrlEncodedBody(
              (posted(setup).filterNot(f => f._1 == "csrfToken" || f._1 == "name") :+ ("name" -> "Typed")): _*)
            .withSession(Secured.UserName -> c.admin.email).withHeaders(ACCEPT_LANGUAGE -> "en").withCSRFToken)
          .get
        val setupDoc = Jsoup.parse(contentAsString(setupPost))
        // the conflicts' tick, its page read before a job took the round's key
        val stopped = roundIn(c, Phase.Stopped)
        val tick = doc(app, admin, rules(stopped)).selectFirst("#round-rules-coi form").asInstanceOf[FormElement]
        job(c, stopped, services.distribution.RoundDistributionHandler.Kind, None, "roundId" -> stopped.getId,
          "mode" -> services.distribution.RoundDistributionHandler.Mode.Distribute)
        val coiBefore = roundRow(stopped.getId)
        val ticked = route(app,
          FakeRequest(POST, tick.attr("action"))
            .withFormUrlEncodedBody(
              (posted(tick).filterNot(f => f._1 == "csrfToken" || f._1 == "excludeCoi") :+ ("excludeCoi" -> "true")): _*)
            .withSession(Secured.UserName -> c.admin.email).withHeaders(ACCEPT_LANGUAGE -> "en").withCSRFToken)
          .get
        val tickDoc = Jsoup.parse(contentAsString(ticked))
        (status(setupPost) === BAD_REQUEST) and (changed(givenOut, roundRow(ready.getId)) must beEmpty) and
          (jobsOf(ready.getId) === jobs) and
          (setupDoc.select("#round-rules-stale").text must contain(
            messages("round.rules.stale", views.RoundLabel.of(ready)(messages)))) and
          (setupDoc.select("#round-rules-name form input[name=name]").attr("value") === "Typed") and
          (status(ticked) === BAD_REQUEST) and (changed(coiBefore, roundRow(stopped.getId)) must beEmpty) and
          (tickDoc.select("#round-rules-coi .wlx-rules-reason").text must contain(
            messages("coi.remove.distributing", views.RoundLabel.of(stopped)(messages))))
      }
    }

    "refuse each section's POST as the save and the preview refused them: another contest's admin, an organizer, a juror, an inactive membership, the signed out; a missing round 404; the conflicts' tick taken from an admin who judges the open round (the maintainer, 2026-12-10)" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c, series = false)
        val r = roundIn(c, Phase.Open)
        val id = r.getId
        val before = roundRow(id)
        val jobs = jobsOf(id)
        def save(who: Who, section: String, rid: Long = id) = answer(postAs(app, who, "/admin/rounds/save",
          Seq("id" -> rid.toString, "section" -> section, "name" -> "Crafted", "excludeCoi" -> "true",
            "newImages" -> "true")))
        def preview(who: Who, rid: Long = id) = answer(postAs(app, who, s"/admin/rounds/$rid/source/preview",
          Seq("sourceMode" -> "all", "sourceControlsShown" -> "true", "minMpx" -> "No", "minSize" -> "No",
            "mediaType" -> "all",
            "sourcePreview" -> "true")))
        val refused = for (who <- Seq(a.otherAdmin, a.organizer, a.juror, a.inactive, a.signedOut);
          section <- Seq("name", "coi", "new-files"))
          yield (who.name, section, save(who, section))
        val previews = Seq(a.otherAdmin, a.organizer, a.juror, a.inactive, a.signedOut).map(w => w.name -> preview(w))
        val unchanged = (changed(before, roundRow(id)), jobsOf(id))
        val judged = answer(postAs(app, a.adminJuror, "/admin/rounds/save",
          Seq("id" -> id.toString, "section" -> "coi", "excludeCoi" -> "true")))
        (refused.filterNot { case (n, _, got) =>
          got == (if (n == "signed-out") "sign-in" else "403")
        } must beEmpty) and
          (Seq("name", "coi", "new-files").map(save(a.admin, _, id + 1000)) === Seq.fill(3)("404")) and
          (previews === Seq("other-admin" -> "404", "organizer" -> "403", "juror" -> "403", "inactive" -> "403",
            "signed-out" -> "sign-in")) and
          (preview(a.admin, id + 1000) === "404") and
          (unchanged._1 must beEmpty) and (unchanged._2 === jobs) and
          // the admin who judges it: the tick saved and its job queued, as for the admin (was 400 with round.own.votes.changes)
          (judged must startWith("303")) and (roundRow(id) must not(be_==(before)))
      }
    }

    "show a refused preview on File rules: the Which files section with the posted values and the errors, 400, nothing queued" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val r = roundIn(c, Phase.Stopped)
        val jobs = jobsOf(r.getId)
        val res = postAs(app, admin, s"/admin/rounds/${r.getId}/source/preview?from=rules&status=active",
          Seq("sourceControlsShown" -> "true", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all",
            "sourcePreview" -> "true",
            "monumentIds" -> "80-361-0001"))
        val d = Jsoup.parse(contentAsString(res))
        (status(res) === BAD_REQUEST) and (d.select("#round-frame #round-header").size === 1) and
          (d.select("#round-rules-files form#round-form #round-form-errors").size === 1) and
          (d.select("#round-rules-files form#round-form input[name=monumentIds]").attr("value") === "80-361-0001") and
          (d.select("#round-form-errors").size === 1) and (jobsOf(r.getId) === jobs)
      }
    }
  }

  "the retired address …/source/edit [task B5]" should {

    "redirect, for whom the old page opened, to File rules' Which files with the Rounds page's filter, nothing else; refuse the others as it did; 404 for a missing round" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c, series = false)
        val r = roundIn(c, Phase.Open)
        val id = r.getId
        val old = s"/admin/rounds/$id/source/edit?from=review&status=active&type=rated&section=x"
        val to = s"303 to /admin/rounds/$id/rules?status=active&type=rated#round-rules-files"
        // the admin who judges the open round: as the admin (the maintainer, 2026-12-10; was 404)
        (Seq(a.admin, a.root, a.adminJuror).map(w => w.name -> answer(get(app, w, old))) ===
          Seq("admin" -> to, "root" -> to, "admin-juror" -> to)) and
          (Seq(a.organizer, a.juror, a.inactive, a.otherAdmin).map(w => w.name -> answer(get(app, w, old))) ===
            Seq("organizer" -> "403", "juror" -> "403", "inactive" -> "403", "other-admin" -> "404")) and
          (answer(get(app, a.signedOut, old)) === "sign-in") and
          (answer(get(app, a.admin, s"/admin/rounds/${id + 1000}/source/edit")) === "404")
      }
    }

    "be linked by nothing: Matching files has no \"Edit source and filters…\" since D2 (2026-12-09), only its header's File rules tab, with the filter" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val r = roundIn(c, Phase.Stopped)
        val files = doc(app, admin, s"/admin/rounds/${r.getId}/files?status=active")
        (files.select("a#round-review-source-edit").size === 0) and
          (files.select("a[href*=/rules]").asScala.map(_.id).toSeq === Seq("round-header-tab-rules")) and
          (files.getElementById("round-header-tab-rules").attr(
            "href") === s"/admin/rounds/${r.getId}/rules?status=active") and
          (files.select("a[href*=/source/edit]").size === 0)
      }
    }
  }

  // ---- the fix round after part 2's review (F1, F3, F4, F5, F7, F9) ----

  /** The round's row and what hangs on it: every column, its jurors, its criteria, its jobs by kind. */
  private def snapshot(id: Long): Map[String, String] = scalikejdbc.DB.readOnly { implicit s =>
    def rows(sql: String) = scalikejdbc.SQL(sql).map(_.toMap().toSeq.sortBy(_._1).map { case (k, v) =>
      s"$k=$v"
    }.mkString(","))
      .list.apply().mkString(" | ")
    val row = scalikejdbc.SQL(s"SELECT * FROM round WHERE id = $id").map { rs =>
      (1 to rs.metaData.getColumnCount).map(i =>
        rs.metaData.getColumnLabel(i).toLowerCase -> String.valueOf(rs.any(i))).toMap
    }.single.apply().get
    row ++ Map(
      "~round_user" -> rows(s"SELECT user_id, role, active FROM round_user WHERE round_id = $id ORDER BY user_id"),
      "~round_criterion" -> rows(
        s"SELECT position, criterion_id FROM round_criterion WHERE round_id = $id ORDER BY position"),
      "~jobs" -> rows(s"SELECT kind FROM job WHERE subject_id = $id ORDER BY id"))
  }

  /** Values other than the defaults in every column a section must not touch (the review's probe's fixture). */
  private def rich(id: Long, coi: Boolean, prev: Long, excl: Long, criterion: Long): Unit = scalikejdbc.DB.localTx {
    implicit s =>
      scalikejdbc.SQL(s"""UPDATE round SET name = 'Stored  name ', track = 'Finals', rates = 10, average_rule = 'assigned',
      worst_mark = 1, half_star = 1, directions = 'Dir line 1\r\nline 2 ', coordinator_note = ' Note', deadline = '2027-01-02',
      min_mpx = 4, min_image_size = 2, media_type = 'image', category = 'Category:Stored cat',
      exclude_category = 'Category:Out cat', regions = '80,81', monuments = '80-361-0001,80-361-0002', previous = '$prev',
      prev_selected_by = 1, prev_rejected_by = 1, prev_rejected_mode = 'only', top_images = 3, top_binary_order = 'approvals',
      exclude_rounds = '$excl', upload_rule = 'custom', upload_start_ms = 1767225600000, upload_end_ms = 1769903999000,
      upload_zone = 'Europe/Kyiv', also_to_contest = 1, has_criteria = 1, distribution = 2,
      exclude_coi = ${if (coi) 1 else 0}, created_at = created_at WHERE id = $id""").update.apply()
      scalikejdbc.SQL(
        s"INSERT INTO round_criterion (round_id, position, criterion_id) VALUES ($id, 1, $criterion)").update.apply(): Unit
  }

  /** What changed between two snapshots: its keys. */
  private def moved(before: Map[String, String], after: Map[String, String]): Set[String] =
    (before.keySet ++ after.keySet).filter(k => before.get(k) != after.get(k))

  "File rules of a round given out, the fix round [F1, F3, F4, F5, F7, F9]" should {

    "change on each section's POST only that section's columns, in each of the six phases given out, the box off and on, on a round of non-default values everywhere else: the whole row, its jurors, its criteria and its jobs [F9]" in {
      // the new files' jobs run inline and read the round's categories and upload dates: never on the live Commons
      // (testing §5.3)
      testDbAppFaking(Fakes.offline) { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val criterion = CriterionJdbc.add("Composition", None).toOption.get.id
        val prev = roundIn(c, Phase.Stopped).getId
        val excl = roundIn(c, Phase.Stopped).getId
        // what each section may change: its own columns, the jobs its button queues (what a job then writes to the row,
        // counts_gen, is the job's)
        val own = Map("name" -> Set("name", "track"), "coi" -> Set("exclude_coi"), "new-files" -> Set.empty[String])
        // not by refusing everything: each section saved somewhere
        val offeredSaves = scala.collection.mutable.ListBuffer.empty[String]
        val jobsOf = Map("name" -> Set.empty[String], "coi" -> Set(services.distribution.RoundConflictsHandler.Kind),
          "new-files" -> Set(services.distribution.RoundDistributionHandler.Kind))
        val seen = for {
          phase <-
            Seq(Phase.Open, Phase.Stopped, Phase.HeldOpen, Phase.HeldStopped, Phase.FrozenForOther, Phase.LeftFrozen)
          coi <- Seq(false, true)
          section <- Seq("name", "coi", "new-files")
        } yield {
          val id = roundIn(c, phase).getId
          rich(id, coi, prev, excl, criterion)
          val d = doc(app, admin, rules(roundDao.findById(id).get))
          val before = snapshot(id)
          // as the section's form posts it where it is open; else crafted, as a stale page would post it (refused)
          val fields = Option(d.selectFirst(s"#round-rules-$section form")).map(_.asInstanceOf[FormElement]).map { f =>
            val base = posted(f).filterNot(_._1 == "csrfToken")
            section match {
              case "name" => base.filterNot(kv => kv._1 == "name" || kv._1 == "trackLabel") ++ Seq("name" -> "Renamed",
                  "trackLabel" -> "Two")
              case "coi" => if (coi) base.filterNot(_._1 == "excludeCoi") else base :+ ("excludeCoi" -> "true")
              case _     => base :+ ("newImages" -> "true")
            }
          }
          val offered = fields.isDefined
          if (offered) offeredSaves += section
          // and a crafted upload-date rule, which only Which files' preview binds (design D, step 5, part 3): no section's
          // save writes the window
          val res = postAs(app, admin, "/admin/rounds/save",
            fields.getOrElse(Seq("id" -> id.toString, "section" -> section,
              "name" -> "Renamed", "excludeCoi" -> (!coi).toString, "newImages" -> "true")) ++ CraftedUpload)
          val code = status(res)
          val after = snapshot(id)
          val changed = moved(before, after) - "counts_gen"
          val jobs = after("~jobs").split(" \\| ").drop(before("~jobs").split(" \\| ").count(_.nonEmpty)).map(
            _.stripPrefix("kind=")).toSet
          val wrong =
            if (!offered)
              Option.when(code != BAD_REQUEST || changed.nonEmpty)(s"refused, answered $code, changed $changed")
            else {
              // what the section asked, applied (G7): the name and the track; the box; the new files' job
              val applied = section match {
                case "name" => after("name") == "Renamed" && after("track") == "Two"
                case "coi"  => after("exclude_coi") == (!coi).toString
                case _      => jobs.contains(services.distribution.RoundDistributionHandler.Kind)
              }
              Option.when(code != SEE_OTHER || !applied || !changed.subsetOf(own(section) + "~jobs") || !jobs.subsetOf(
                jobsOf(section)
              ))(
                s"answered $code, applied $applied, changed ${changed -- Set("~jobs")} ${after.filter(kv => changed(kv._1)).take(4)}, jobs $jobs")
            }
          wrong.map(w => s"${phase.id}, box ${if (coi) "on" else "off"}, $section: $w")
        }
        (seen.flatten must beEmpty) and (offeredSaves.toSet === Set("name", "coi", "new-files"))
      }
    }

    "answer a crafted section as a stale page, nothing saved: repeated (the first a section, the second another), upper case, empty, padded, files, cache, absent; a multipart section saved as a url-encoded one; another contest's round with this contest in the session refused (403), root as before [F9]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c, series = false)
        val r = roundIn(c, Phase.Stopped)
        val id = r.getId
        storedOtherwise(id, coi = false)
        val before = roundRow(id)
        def send(
            body: Seq[(String, String)]) = postAs(app, a.admin, "/admin/rounds/save", Seq("id" -> id.toString) ++ body)
        val crafted = Seq(
          Seq("section" -> "name", "section" -> "coi", "name" -> "Crafted"),
          Seq("section" -> "NAME", "name" -> "Crafted"), Seq("section" -> "", "name" -> "Crafted"),
          Seq("section" -> " name ", "name" -> "Crafted"), Seq("section" -> "files", "name" -> "Crafted"),
          Seq("section" -> "cache", "name" -> "Crafted"), Seq("name" -> "Crafted"))
        val answers = crafted.map(body => status(send(body)))
        val afterCrafted = roundRow(id)
        // a query-string section decides nothing on a POST: the binding reads the body only
        val query = postAs(app, a.admin, "/admin/rounds/save?section=name", Seq("id" -> id.toString, "name" -> "Crafted"))
        val queryCode = status(query)
        // read before the next request, so that a name the query wrote isn't overwritten unseen (G8)
        val afterQuery = roundRow(id)
        // multipart, as a browser may send a form: the same section's save
        val boundary = "----wlxRulesBoundary"
        val parts = Seq("id" -> id.toString, "section" -> "name", "name" -> "By multipart", "trackLabel" -> "Finals",
          "trackShown" -> "true")
        val body = parts.map { case (k, v) =>
          s"--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n"
        }.mkString +
          s"--$boundary--\r\n"
        val multipart = route(app,
          FakeRequest(POST, "/admin/rounds/save")
            .withHeaders(CONTENT_TYPE -> s"multipart/form-data; boundary=$boundary", ACCEPT_LANGUAGE -> "en")
            .withSession(Secured.UserName -> c.admin.email, Secured.CurrentContestId -> c.id.toString).withCSRFToken,
          org.apache.pekko.util.ByteString(body)).get
        val multipartCode = status(multipart)
        val afterMultipart = roundRow(id)
        // another contest's round, the session in this one: the save's own check (403), root as before (saved)
        val foreign = roundIn(a.other, Phase.Stopped)
        val foreignSave = postAs(app, a.admin, "/admin/rounds/save",
          Seq("id" -> foreign.getId.toString, "section" -> "name", "name" -> "Crafted"))
        val rootSave = postAs(app, a.root, "/admin/rounds/save",
          Seq("id" -> foreign.getId.toString, "section" -> "name", "name" -> "By root"))
        (answers === Seq.fill(crafted.size)(BAD_REQUEST)) and (moved(before, afterCrafted) must beEmpty) and
          (queryCode === BAD_REQUEST) and (moved(afterCrafted, afterQuery) must beEmpty) and
          (multipartCode === SEE_OTHER) and (moved(afterQuery, afterMultipart) === Set("name")) and
          (afterMultipart("name") === "By multipart") and
          (status(foreignSave) === FORBIDDEN) and (status(rootSave) === SEE_OTHER) and
          (roundRow(foreign.getId)("name") === "By root")
      }
    }

    "refuse a body that is not a form before reading it, under the release's filters: a JSON body with no section, or with a section and another section's fields, on a round given out, and on a round still set up; nothing saved, no job [F1]" in {
      CsrfTestApp.withCsrfApp { app =>
        val c = phaseContest()
        val csrf = CsrfTestApp.token(app)
        def json(id: Long, fields: (String, String)*) = route(app,
          FakeRequest(POST, "/admin/rounds/save")
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html", "Csrf-Token" -> csrf,
              ACCEPT_LANGUAGE -> "en")
            .withSession(Secured.UserName -> c.admin.email, Secured.CurrentContestId -> c.id.toString,
              "csrfToken" -> csrf)
            .withJsonBody(
              play.api.libs.json.Json.toJson((Seq("id" -> id.toString, "contest" -> c.id.toString, "number" -> "1",
                "roles" -> "jury", "voteType" -> "binary", "minMpx" -> "No", "minSize" -> "No",
                "mediaType" -> "all") ++ fields).toMap)))
          .get
        val bodies = Seq(Seq("name" -> "Json", "excludeCoi" -> "true", "newImages" -> "true"),
          Seq("section" -> "name", "name" -> "Json", "excludeCoi" -> "true", "newImages" -> "true"),
          Seq("section" -> "coi", "name" -> "Json"),
          Seq("section" -> "new-files", "name" -> "Json", "excludeCoi" -> "true"))
        val seen = for ((phase, body) <-
            Seq(Phase.Stopped, Phase.Open).flatMap(p => bodies.map(p -> _)) :+ (Phase.Ready -> bodies.head)) yield {
          val id = roundIn(c, phase).getId
          if (body.contains("section" -> "coi")) scalikejdbc.DB.autoCommit { implicit s =>
            scalikejdbc.SQL(s"UPDATE round SET exclude_coi = 1, created_at = created_at WHERE id = $id").update.apply()
          }
          val before = snapshot(id)
          val code = status(json(id, body: _*))
          Option.when(code != BAD_REQUEST || moved(before, snapshot(id)).nonEmpty)(
            s"${phase.id}, $body: $code, changed ${moved(before, snapshot(id))}")
        }
        seen.flatten must beEmpty
      }
    }

    "keep the other section's change when it commits while a section's save waits for the round's lock: Name never writes the box nor queues a job, the conflicts never the name, the new files neither [F3]" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val pool = java.util.concurrent.Executors.newFixedThreadPool(1)
        implicit val ec: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.fromExecutor(pool)
        // the other section's write, under the round's lock, held until the section's save waits for the lock
        def interleaved(id: Long, other: String, save: Seq[(String, String)]): (Int, Map[String, String]) = {
          val ready = new java.util.concurrent.CountDownLatch(1)
          val go = new java.util.concurrent.CountDownLatch(1)
          val holder = Future(scalikejdbc.DB.localTx { implicit s =>
            Round.lock(Seq(id))
            scalikejdbc.SQL(s"UPDATE round SET $other, created_at = created_at WHERE id = $id").update.apply()
            ready.countDown()
            go.await(30, java.util.concurrent.TimeUnit.SECONDS)
          })
          ready.await(30, java.util.concurrent.TimeUnit.SECONDS)
          val res = postAs(app, admin, "/admin/rounds/save", Seq("id" -> id.toString) ++ save)
          val waited = LockWaits.lockWait(res)
          go.countDown()
          scala.concurrent.Await.result(holder, scala.concurrent.duration.Duration(30, "s"))
          (if (waited == "LOCK WAIT") status(res) else -1, roundRow(id))
        }
        try {
          val name = roundIn(c, Phase.Stopped)
          val (nameCode, nameRow) = interleaved(name.getId, "exclude_coi = 1",
            Seq("section" -> "name", "name" -> "Renamed", "trackShown" -> "true"))
          val coi = roundIn(c, Phase.Stopped)
          val (coiCode, coiRow) =
            interleaved(coi.getId, "name = 'Named meanwhile'", Seq("section" -> "coi", "excludeCoi" -> "true"))
          // "Give out the files" racing an untick: the box stays unticked, no conflicts job
          val files = roundIn(c, Phase.Stopped)
          scalikejdbc.DB.autoCommit { implicit s =>
            scalikejdbc.SQL(
              s"UPDATE round SET exclude_coi = 1, created_at = created_at WHERE id = ${files.getId}").update.apply()
          }
          val (filesCode, filesRow) = interleaved(files.getId, "exclude_coi = 0, name = 'Named meanwhile'",
            Seq("section" -> "new-files", "newImages" -> "true"))
          (nameCode === SEE_OTHER) and (nameRow("name") === "Renamed") and (nameRow("exclude_coi") === "true") and
            (jobsOf(name.getId).count(_ == services.distribution.RoundConflictsHandler.Kind) === 0) and
            (coiCode === SEE_OTHER) and (coiRow("name") === "Named meanwhile") and
            (coiRow("exclude_coi") === "true") and
            (filesCode === SEE_OTHER) and (filesRow("exclude_coi") === "false") and
            (filesRow("name") === "Named meanwhile") and
            (jobsOf(files.getId).count(_ == services.distribution.RoundConflictsHandler.Kind) === 0)
        } finally pool.shutdownNow(): Unit
      }
    }

    "answer the one form of a round still set up that is given out while its save waits for the round's lock as a stale post: 400, File rules again with round.rules.stale and the posted values in their sections, nothing saved, no job queued (the combined save reachable by no request) [F3, G1]" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val r = roundIn(c, Phase.Ready)
        val form = doc(app, admin, rules(r)).selectFirst("form#round-form").asInstanceOf[FormElement]
        val body = posted(form).filterNot(kv =>
          kv._1 == "csrfToken" || kv._1 == "excludeCoi" || kv._1 == "newImages" || kv._1 == "reapply") ++
          Seq("excludeCoi" -> "true", "newImages" -> "true")
        val raced = body.filterNot(_._1 == "name") :+ ("name" -> "Raced name")
        r.addUsers(c.jurors.map(j => RoundUser(r.getId, j.getId, "jury", active = true)))
        // a conflict of interest in the round: a board member's file
        User.create(User("board.rules@example.com", "board.rules@example.com", None, Set(User.BOARD_ROLE), Some("hash"),
          c.contest.id, wikiAccount = Some("Board member")))
        scalikejdbc.DB.autoCommit { implicit s =>
          scalikejdbc.SQL(s"UPDATE images SET author = 'Board member' WHERE page_id = ${1000L * c.id + 1}").update.apply()
        }
        val jobsBefore = snapshot(r.getId)("~jobs")
        val pool = java.util.concurrent.Executors.newFixedThreadPool(1)
        implicit val ec: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.fromExecutor(pool)
        try {
          val ready = new java.util.concurrent.CountDownLatch(1)
          val go = new java.util.concurrent.CountDownLatch(1)
          // given out meanwhile: its jurors chosen, the round distributed, under its lock
          val holder = Future(scalikejdbc.DB.localTx { implicit s =>
            Round.lock(Seq(r.getId))
            scalikejdbc.SQL(
              s"UPDATE round SET distributing = 0, created_at = created_at WHERE id = ${r.getId}").update.apply()
            ready.countDown()
            go.await(30, java.util.concurrent.TimeUnit.SECONDS)
          })
          ready.await(30, java.util.concurrent.TimeUnit.SECONDS)
          val res = postAs(app, admin, "/admin/rounds/save", raced)
          val waited = LockWaits.lockWait(res)
          go.countDown()
          scala.concurrent.Await.result(holder, scala.concurrent.duration.Duration(30, "s"))
          val code = status(res)
          val page = Jsoup.parse(contentAsString(res))
          val after = snapshot(r.getId)
          (waited === "LOCK WAIT") and (code === BAD_REQUEST) and
            (page.select("#round-rules-stale").text must contain(messagesEn(app)("round.rules.stale"))) and
            (page.select("#round-rules-name input[name=name]").attr("value") === "Raced name") and
            (after("name") !== "Raced name") and (after("exclude_coi") === "false") and
            (after("~jobs") === jobsBefore)
        } finally pool.shutdownNow(): Unit
      }
    }

    "answer a conflicts' tick refused under the lock, and \"Give out the files\" refused after it, as their first refusals: File rules again, 400, the reason in the section, no \"saved\"; the list typed shown read under the reason, escaped, to copy [F4, G6, G9]" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val messages = messagesEn(app)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(1)
        implicit val ec: scala.concurrent.ExecutionContext = scala.concurrent.ExecutionContext.fromExecutor(pool)
        // a distribution job takes the round's key while the section's save waits for the round's lock
        // (each request seen waiting for the lock: an example that did not interleave fails)
        def jobMeanwhile(r: Round, save: Seq[(String, String)]): (Future[Result], String) = {
          val ready = new java.util.concurrent.CountDownLatch(1)
          val go = new java.util.concurrent.CountDownLatch(1)
          val holder = Future(scalikejdbc.DB.localTx { implicit s =>
            Round.lock(Seq(r.getId))
            services.jobs.JobJdbc.insert(
              services.jobs.NewJob(services.distribution.RoundDistributionHandler.Kind, c.contest.id,
                Some(services.distribution.RoundDistributionHandler.SubjectType), r.id,
                Some(services.distribution.RoundDistributionHandler.dedupeKey(r.getId)),
                params = play.api.libs.json.Json.obj("roundId" -> r.getId, "mode" -> "distribute")),
              owner = Some("spec"))
            ready.countDown()
            go.await(30, java.util.concurrent.TimeUnit.SECONDS)
          })
          ready.await(30, java.util.concurrent.TimeUnit.SECONDS)
          val res = postAs(app, admin, "/admin/rounds/save", Seq("id" -> r.getId.toString) ++ save)
          val waited = LockWaits.lockWait(res)
          go.countDown()
          scala.concurrent.Await.result(holder, scala.concurrent.duration.Duration(30, "s"))
          (res, waited)
        }
        try {
          val coi = roundIn(c, Phase.Stopped)
          val (tick, tickWaited) = jobMeanwhile(coi, Seq("section" -> "coi", "excludeCoi" -> "true"))
          val tickDoc = Jsoup.parse(contentAsString(tick))
          val give = roundIn(c, Phase.Stopped)
          val typed = "File:Typed <b>one</b>.jpg\nFile:Typed two.jpg"
          val jobsBefore = jobsOf(give.getId).size
          val (given, givenWaited) =
            jobMeanwhile(give, Seq("section" -> "new-files", "newImages" -> "true", "fileList" -> typed))
          val givenHtml = contentAsString(given)
          val givenDoc = Jsoup.parse(givenHtml)
          val shown = givenDoc.select("#round-rules-new-files-posted")
          (tickWaited === "LOCK WAIT") and (givenWaited === "LOCK WAIT") and (status(
            tick) === BAD_REQUEST) and (roundRow(coi.getId)("exclude_coi") === "false") and
            (tickDoc.select("#round-rules-coi").text must contain(
              messages("coi.remove.distributing", views.RoundLabel.of(coi)(messages)))) and
            (tickDoc.text must not(contain("is saved"))) and
            (status(given) === BAD_REQUEST) and
            (givenDoc.text must contain(messages("round.new.files.not.given", views.RoundLabel.of(give)(messages)))) and
            (givenDoc.text must contain(messages("round.distribute.running", views.RoundLabel.of(give)(messages)))) and
            (givenDoc.select("#round-rules-new-files #round-form-errors").text must contain(
              messages("round.distribute.running", views.RoundLabel.of(give)(messages)))) and
            (givenDoc.text must not(contain("is saved"))) and (givenDoc.select(".alert-success").size === 0) and
            // the list as posted, read (no field), escaped; the tick named
            (shown.select("pre").asScala.map(_.wholeText).toSeq === Seq(typed)) and
            (givenHtml must not(contain("<b>one</b>"))) and (shown.select("input, textarea").size === 0) and
            (shown.text must contain(messages("distribute.new.files"))) and
            // the holder's job only: the press queued none
            (jobsOf(give.getId).size === jobsBefore + 1)
        } finally pool.shutdownNow(): Unit
      }
    }

    "hold, in the wait box of a refusal that waits for another round's job, the form whose POST was refused: Which files' for its preview, New and extra files' for its \"Give out the files\" [F5]" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val r = roundIn(c, Phase.Stopped)
        // a round it leaves out, being distributed: a job on its key
        val busy = roundDao.create(Round(None, 9, Some("Busy"), c.id, distributing = true))
        job(c, busy, services.distribution.RoundDistributionHandler.Kind, None, "roundId" -> busy.getId,
          "mode" -> services.distribution.RoundDistributionHandler.Mode.Distribute)
        scalikejdbc.DB.autoCommit { implicit s =>
          scalikejdbc.SQL(
            s"UPDATE round SET exclude_rounds = '${busy.getId}', created_at = created_at WHERE id = ${r.getId}").update.apply()
        }
        val preview = postAs(app, admin, s"/admin/rounds/${r.getId}/source/preview?from=rules",
          Seq("sourceMode" -> "all",
            "sourceControlsShown" -> "true", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all",
            "sourcePreview" -> "true",
            "excludeRounds[]" -> busy.getId.toString))
        val given = postAs(app, admin, "/admin/rounds/save",
          Seq("id" -> r.getId.toString, "section" -> "new-files", "newImages" -> "true"))
        def holds(res: Future[Result]) = Jsoup.parse(contentAsString(res)).select("#round-form-wait").attr("data-form")
        (status(preview) === BAD_REQUEST) and (holds(preview) === "round-form") and
          (status(given) === BAD_REQUEST) and (holds(given) === "round-rules-new-files-form")
      }
    }

    "say, where \"Give out the files\" with a list resumed a failed distribution waiting for its Retry, what happened: the waiting distribution resumed, the listed files not added and kept in the form to send again; not that nothing was given out [G2]" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        val messages = messagesEn(app)
        val r = roundIn(c, Phase.Stopped)
        val failed = job(c, r, services.distribution.RoundDistributionHandler.Kind, Some("failed"), "roundId" -> r.getId,
          "mode" -> services.distribution.RoundDistributionHandler.Mode.Fill)
        val res = postAs(app, admin, "/admin/rounds/save",
          Seq("id" -> r.getId.toString, "section" -> "new-files",
            "newImages" -> "true", "fileList" -> "File:Listed for later.jpg"))
        val page = Jsoup.parse(contentAsString(res))
        val retried = scalikejdbc.DB.readOnly { implicit s =>
          scalikejdbc.SQL(s"SELECT status FROM job WHERE id = $failed").map(_.string(1)).single.apply()
        }
        (status(res) === OK) and
          (page.select("#round-rules-new-files #round-form-errors").text must contain(
            messages("round.new.files.resumed", views.RoundLabel.of(r)(messages)))) and
          (page.select("#round-rules-new-files #round-form-errors").text must contain(
            messages("round.new.files.resumed.kept"))) and
          (page.text must not(contain(messages("round.new.files.not.given", views.RoundLabel.of(r)(messages))))) and
          (page.select(
            "#round-rules-new-files textarea[name=fileList]").first.wholeText.trim === "File:Listed for later.jpg") and
          (retried must not(beSome("failed")))
      }
    }

    "make New and extra files' \"Yes, add them\" of a round given out depend on its own form only (no box of Which files' form exempts it); the setup's one form keeps its exemptions, posted with it [G5]" in {
      testDbApp { app =>
        val c = phaseContest()
        val admin = Who("admin", Some(c.admin), Some(c.id))
        def confirm(d: Document, scope: String) =
          Option(d.selectFirst(s"$scope [data-to-contest-confirm=extrasToContest]"))
        val given = doc(app, admin, rules(roundIn(c, Phase.Stopped)))
        val setUp = doc(app, admin, rules(roundIn(c, Phase.Ready)))
        (confirm(given, "#round-rules-new-files-form").map(_.hasAttr("data-to-contest-unless")) must beSome(false)) and
          (confirm(given, "#round-rules-new-files-form").map(_.attr("data-to-contest-list")) must beSome(
            "fileList")) and
          (confirm(setUp, "form#round-form").map(_.attr("data-to-contest-unless")) must beSome(
            "listToContest categoryToContest"))
      }
    }

    "say, under a retired contest's given-out round's Which files, for root (its members have no access), what the source edit page said (round.source.preview.retired); not under a contest that isn't retired [F7]" in {
      testDbApp { app =>
        val c = phaseContest()
        val messages = messagesEn(app)
        val r = roundIn(c, Phase.Stopped)
        val root = Who("root", Some(c.root), Some(c.id))
        def reason = doc(app, root, rules(r)).select("#round-rules-files[data-mode=read] .wlx-rules-reason").text
        val live = reason
        scalikejdbc.DB.autoCommit { implicit s =>
          scalikejdbc.SQL(s"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ${c.id}").update.apply()
        }
        (reason must contain(messages("round.source.preview.retired"))) and
          (live must not(contain(messages("round.source.preview.retired"))))
      }
    }
  }

  /** What is wrong with a page's attributes: an id that an `aria-describedby`, `aria-labelledby`, `aria-controls` or
    * `for` names and the page has not, and a value rendered from a Scala value's `toString` (`Some(…)`, `None`,
    * `List(…)`, `Vector(…)`).
    */
  private def attributeFaults(d: Document): Seq[String] = {
    val ids = d.select("[id]").asScala.map(_.id).toSet
    val missing = for {
      attr <- Seq("aria-describedby", "aria-labelledby", "aria-controls", "for")
      e <- d.select(s"[$attr]").asScala.toSeq
      id <- e.attr(attr).split("\\s+").toSeq.filter(_.nonEmpty) if !ids(id)
    } yield s"${e.tagName}#${e.id} $attr names $id, not in the page"
    val shown = for {
      e <- d.getAllElements.asScala.toSeq
      a <- e.attributes.asScala.toSeq if ScalaToString.findFirstIn(a.getValue).isDefined
    } yield s"${e.tagName}#${e.id} ${a.getKey}=\"${a.getValue}\""
    missing ++ shown
  }

  private val ScalaToString = """\b(Some|List|Vector)\(|\bNone\b""".r

  "the round form's attributes" should {

    "name only ids the page has, and hold no Option or Seq by its toString, in every phase (the filters locked in the setup's one form while the round is distributed and for a creation that failed, was cancelled or did not finish), for an admin, root, the admin who judges it and an organizer; and on the new-round form" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = viewers(c, series = false)
        val seen = for {
          phase <- Phase.all
          r = roundIn(c, phase)
          who <- Seq(a.admin, a.root, a.adminJuror, a.organizer)
          fault <- attributeFaults(doc(app, who, rules(r)))
        } yield s"${phase.id}, ${who.name}: $fault"
        val added = attributeFaults(doc(app, a.admin, s"/admin/rounds/new?contestId=${c.id}")).map("new round: " + _)
        // a locked field is described by the reason line, by its id exactly
        val locked = doc(app, a.admin, rules(roundIn(c, Phase.Distributing)))
        def describedBy(css: String) = locked.select(css).attr("aria-describedby").split(" ").toSeq
        (seen ++ added must beEmpty) and
          (locked.select("#round-filters-locked").size === 1) and
          (describedBy("select#mediaType") must contain("round-filters-locked")) and
          (describedBy("#previousRound_locked") must contain("round-filters-locked"))
      }
    }
  }
}
