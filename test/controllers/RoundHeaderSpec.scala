package controllers

import db.scalikejdbc._
import flow.{Availability, MenuTab, Phase, RoundActions, RoundMenuRule, TabState, Viewer}
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import play.api.Application
import play.api.i18n.{Lang, Messages, MessagesApi}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.distribution.{RoundFreezes, RoundMembershipHandler}
import services.jobs.{JobJdbc, JobStatus}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The header of a round's pages and its menu (design D, step 3, task 2; docs/plans/2026-12-04-round-pages-d.md §1):
  *  - `RoundHeader.load` for a round of every phase and an admin, root, an organizer, a juror and an admin who judges
  *    the round: the tabs of `flow.RoundMenuRule`, a state whose text exists, the three buttons as `flow.RoundActions`
  *    answers; none for a juror;
  *  - the template `round/menu`: one `h1`, the current tab marked, a form with the CSRF field exactly for each offered
  *    button, the reason in the place of a refused one; the tabs' addresses with the Rounds page's filter; the steps
  *    while the round is set up; the new-round form's three steps;
  *  - the buttons' landing: Start and Stop, root's release of a round left frozen and root's abandon of a failed change
  *    land on the page named by the request's origin (`from`), done or refused, with the message they give today;
  *    without one, as before; refused as before to those who may not press them; the session's contest unchanged.
  */
class RoundHeaderSpec extends PlaySpecification with PlayTestDb with RoundPhaseFixtures {

  sequential

  private val filter = RoundsFilter.Default.withStatus(RoundsFilter.Status.Active).withKind(RoundsFilter.Kind.Rated)

  private def en(app: Application): Messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))

  private def render(app: Application, header: RoundHeader): Document =
    Jsoup.parse(views.html.round.menu(header)(en(app), FakeRequest(GET, "/").withCSRFToken).body)

  private def stored(r: Round): Round = roundDao.findById(r.getId).get

  /** The forms of the element `id` (a form itself, or forms in it). */
  private def formsOf(doc: Document, id: String): Seq[Element] =
    Option(doc.getElementById(id)).toSeq.flatMap(e => if (e.tagName == "form") Seq(e) else e.select("form").asScala.toSeq)

  /** What the page shows of a button: a form, posted with the CSRF field and the page as its origin, where it is
    * offered; the reason, no form, where it is refused; nothing where it is hidden. A problem, if not so.
    */
  private def shown(doc: Document, id: String, availability: Availability, origin: RoundOrigin, reason: String => String)
      : Option[String] = {
    val forms = formsOf(doc, id)
    val element = Option(doc.getElementById(id))
    availability match {
      case Availability.Offered =>
        Option.when(!(forms.size == 1 && forms.head.attr("method").equalsIgnoreCase("post") &&
          forms.head.select("input[name=csrfToken]").size == 1 &&
          forms.head.select(s"input[type=hidden][name=from][value=${origin.name}]").size == 1))(
          s"$id offered: ${element.map(_.outerHtml.take(300))}")
      case Availability.Refused(key) =>
        Option.when(!(forms.isEmpty && element.exists(_.text.contains(reason(key)))))(
          s"$id refused ($key): ${element.map(_.outerHtml.take(300))}")
      case Availability.Hidden =>
        element.map(e => s"$id hidden: ${e.outerHtml.take(300)}")
    }
  }

  "the header" should {

    "have the menu's tabs, a state with its text and the buttons as flow.RoundActions has them, for a round of every phase and each kind of account; rendered so" in {
      testDbApp { app =>
        val c = phaseContest()
        val messages = en(app)
        val accounts = Seq(c.admin, c.root, c.organizer, c.jurors.head, c.adminJuror)
        val seen = for {
          phase   <- Phase.all
          round    = roundIn(c, phase)
          account <- accounts
        } yield {
          val user   = sessionOf(account, c.id)
          val r      = stored(round)
          val viewer = RoundViewers.of(user, r)
          val header = RoundHeader.load(r, user, MenuTab.Files, filter)
          val label  = views.RoundLabel.of(r)(messages)
          val problems: Seq[String] = (viewer.flatMap(RoundMenuRule.of(phase, _)), header) match {
            case (None, None)    => Nil
            case (None, Some(_)) => Seq("a header for a viewer with no menu")
            case (Some(_), None) => Seq("no header")
            case (Some(menu), Some(h)) =>
              val actions = RoundActions.of(phase, viewer.get, RoundActionFacts.read(user, r))
              val tabs = h.tabs.map(t => t.tab -> t.url.fold[TabState](TabState.NotYet(t.notYetKey.getOrElse("")))(_ => TabState.Open))
              val doc = render(app, h)
              val current = doc.select("#round-menu [aria-current]").asScala.toSeq
              Seq(
                Option.when(RoundPhases.read(r) != phase)(s"phase ${RoundPhases.read(r).id}"),
                Option.when(tabs != menu.filter(_._2 != TabState.Hidden))(s"tabs $tabs"),
                Option.when(!h.state.exists(s => messages.isDefinedAt(s.key) && s.afterKey.forall(messages.isDefinedAt)))(
                  s"state ${h.state}"),
                Option.when(h.startStop != actions("round-start-stop"))(s"start/stop ${h.startStop}"),
                Option.when(h.release != actions("round-release-freeze"))(s"release ${h.release}"),
                Option.when(h.abandon != actions("round-job-abandon"))(s"abandon ${h.abandon}"),
                Option.when(doc.select("h1").size != 1 || doc.select("h1").text != messages("round.links.round", label))(
                  s"h1 ${doc.select("h1")}"),
                Option.when(current.map(_.id) != Seq("round-menu-files") ||
                    current.head.attr("aria-current") != (if (Phase.setup(phase)) "step" else "page"))(s"current $current"),
                Option.when(doc.getElementById("round-header-state") == null)("no state line"),
                Option.when(doc.select("#round-menu a").size != h.tabs.count(_.url.isDefined))("the tabs' links"),
                shown(doc, "round-header-start-stop", h.startStop, h.origin, messages(_, label)),
                shown(doc, "round-header-release", h.release, h.origin, messages(_, label)),
                shown(doc, "round-header-abandon", h.abandon, h.origin, messages(_, label))
              ).flatten
          }
          (phase, account, header, problems.map(p => s"${phase.id}, ${account.email}: $p"))
        }
        def headers(account: User) = seen.collect { case (_, `account`, h, _) => h }
        def offered(account: User) = seen.collect { case (phase, `account`, Some(h), _) if h.startStop == Availability.Offered => phase }.toSet
        // not by seeing nothing: Start/Stop offered in the given-out phases, refused before; root's release where left
        // frozen; a header for every phase but none for the juror
        (seen.flatMap(_._4) must beEmpty) and
          (offered(c.admin) must_== (Phase.givenOut ++ Phase.held)) and
          (seen.collect { case (phase, _, Some(h), _) if h.startStop.isInstanceOf[Availability.Refused] => phase }.toSet must_==
            (Phase.setup ++ Phase.creating)) and
          (seen.collect { case (phase, a, Some(h), _) if h.release == Availability.Offered => phase -> a.email } must_==
            Seq(Phase.LeftFrozen -> c.root.email)) and
          (headers(c.jurors.head).flatten must beEmpty) and
          (headers(c.organizer).flatten.size must_== Phase.all.size) and
          (headers(c.adminJuror).flatten.map(_.tabs.map(_.tab)) must contain(be_==(MenuTab.all)).forall)
      }
    }

    "lead each tab to its page with the Rounds page's filter (the review page without its Status), File rules to the round form for an admin and to Round info for an organizer" in {
      testDbApp { app =>
        val c  = phaseContest()
        val r  = stored(roundIn(c, Phase.Open))
        val id = r.getId
        def urls(account: User) =
          RoundHeader.load(r, sessionOf(account, c.id), MenuTab.Statistics, filter).toSeq.flatMap(_.tabs).map(t => t.tab.id -> t.url).toMap
        def origin(account: User, here: MenuTab) = RoundHeader.load(r, sessionOf(account, c.id), here, filter).map(_.origin)
        val q = "status=active&type=rated"
        (urls(c.admin) === Map(
          "rules"  -> Some(s"/admin/rounds/edit?id=$id&contestId=${c.id}&$q"),
          "files"  -> Some(s"/admin/rounds/$id/review?type=rated"),
          "jurors" -> Some(s"/admin/rounds/$id/jurors?$q"),
          "stat"   -> Some(s"/roundstat/$id?$q"))) and
          (urls(c.root) === urls(c.admin)) and
          (urls(c.organizer) === Map(
            "rules" -> Some(s"/admin/rounds/$id/info?$q"),
            "files" -> Some(s"/admin/rounds/$id/review?type=rated"),
            "stat"  -> Some(s"/roundstat/$id?$q"))) and
          (MenuTab.all.map(origin(c.admin, _)) === Seq(RoundOrigin.Form, RoundOrigin.Review, RoundOrigin.Jurors, RoundOrigin.Stat).map(Some(_))) and
          (origin(c.organizer, MenuTab.Rules) must beSome[RoundOrigin](RoundOrigin.Info)) and
          (RoundHeader.load(r, sessionOf(c.jurors.head, c.id), MenuTab.Statistics, filter) must beNone)
      }
    }

    "number the first three tabs while the round is set up, the steps behind it done, and make Jurors and voting text with its reason until the files are checked" in {
      testDbApp { app =>
        val c        = phaseContest()
        val messages = en(app)
        val matching = stored(roundIn(c, Phase.Matching))
        val ready    = stored(roundIn(c, Phase.Ready))
        def header(r: Round, here: MenuTab = MenuTab.Rules) = RoundHeader.load(r, sessionOf(c.admin, c.id), here, filter).get
        def steps(h: RoundHeader) = h.tabs.map(t => (t.tab.id, t.step, t.done, t.url.isDefined, t.notYetKey))
        val doc = render(app, header(matching))
        val jurors = doc.getElementById("round-menu-jurors")
        val open = render(app, header(stored(roundIn(c, Phase.Open)), MenuTab.Statistics))
        (steps(header(matching)) === Seq(("rules", Some(1), true, true, None), ("files", Some(2), false, true, None),
          ("jurors", Some(3), false, false, Some(RoundMenuRule.JurorsNotYetKey)), ("stat", None, false, true, None))) and
          (steps(header(ready)) === Seq(("rules", Some(1), true, true, None), ("files", Some(2), true, true, None),
            ("jurors", Some(3), false, true, None), ("stat", None, false, true, None))) and
          (header(matching).state.map(_.key) must beSome("round.setup.state.2")) and
          (header(ready).state.map(_.key) must beSome("round.setup.state.3")) and
          // the reason for a screen reader and on hover; the steps' numbers
          (jurors.tagName must_!= "a") and (jurors.attr("title") === messages(RoundMenuRule.JurorsNotYetKey)) and
          (doc.select("#round-menu .wlx-round-menu-why").text must contain(messages(RoundMenuRule.JurorsNotYetKey))) and
          (doc.select("#round-menu .wlx-setup-num").asScala.map(_.text).toSeq === Seq("1", "2", "3")) and
          (doc.select("#round-menu [aria-current=step]").asScala.map(_.id).toSeq === Seq("round-menu-rules")) and
          (doc.getElementById("round-menu").attr("aria-label") === messages("round.menu.label")) and
          // given out: no numbers, the current tab a page
          (open.select("#round-menu .wlx-setup-num").size === 0) and
          (open.select("#round-menu a[aria-current=page]").asScala.map(_.id).toSeq === Seq("round-menu-stat"))
      }
    }

    "show the new-round form three numbered steps, the first current, no link, no state and no form" in {
      testDbApp { app =>
        val doc = render(app, RoundHeader.forNewRound(filter))
        (doc.select("h1").asScala.map(_.text).toSeq === Seq("Add round")) and
          (doc.select("#round-menu li").size === 3) and
          (doc.select("#round-menu .wlx-setup-num").asScala.map(_.text).toSeq === Seq("1", "2", "3")) and
          (doc.select("#round-menu [aria-current=step]").asScala.map(_.id).toSeq === Seq("round-menu-rules")) and
          (doc.select("a").size === 0) and (doc.select("form").size === 0) and
          (doc.getElementById("round-header-state") must beNull)
      }
    }

    "show root the release of a round left frozen and the abandon of a failed change, each a form to its route; neither to an admin" in {
      testDbApp { app =>
        val c      = phaseContest()
        val frozen = stored(roundIn(c, Phase.LeftFrozen))
        val open   = stored(roundIn(c, Phase.Open))
        val job    = failedChange(c, open)
        def doc(r: Round, u: User) = render(app, RoundHeader.load(r, sessionOf(u, c.id), MenuTab.Statistics, filter).get)
        val release = formsOf(doc(frozen, c.root), "round-header-release")
        val abandon = formsOf(doc(open, c.root), "round-header-abandon")
        (release.map(_.attr("action")) === Seq(s"/admin/rounds/${frozen.getId}/release-freeze")) and
          (abandon.map(_.attr("action")) === Seq(s"/admin/jobs/$job/abandon")) and
          (abandon.head.select("input[name=reason][required]").size === 1) and
          (abandon.head.select("input[type=hidden][name=from][value=stat]").size === 1) and
          (abandon.head.select("input[type=hidden][name=status][value=active]").size === 1) and
          (formsOf(doc(frozen, c.admin), "round-header-release") must beEmpty) and
          (formsOf(doc(open, c.admin), "round-header-abandon") must beEmpty)
      }
    }

    "name Start or Stop of a round a job holds as the Rounds page does: for when its job ends, with what the job does" in {
      testDbApp { app =>
        val c        = phaseContest()
        val messages = en(app)
        val held     = stored(roundIn(c, Phase.HeldOpen))
        val h        = RoundHeader.load(held, sessionOf(c.admin, c.id), MenuTab.Statistics, filter).get
        val doc      = render(app, h)
        val label    = views.RoundLabel.of(held)(messages)
        (h.whenJobEnds must beTrue) and (h.active must beTrue) and
          (doc.select("#round-header-start-stop button").attr("aria-label") ===
            messages("rounds.action.stop.when.job.ends", label)) and
          (doc.getElementById("round-header-state").text must contain(messages("round.held.paused", messages("round.held.add")))) and
          (doc.getElementById("round-header-state").text must contain(messages("round.held.after.open")))
      }
    }
  }

  private def signed[A](request: FakeRequest[A], user: Option[User], current: Option[Long]): FakeRequest[A] =
    user.fold(request)(u => request.withSession((Seq(Secured.UserName -> u.email) ++
      current.map(Secured.CurrentContestId -> _.toString)): _*))

  private def post(app: Application, user: Option[User], path: String, body: Seq[(String, String)],
      current: Option[Long] = None): Future[Result] =
    route(app, signed(FakeRequest(POST, path).withFormUrlEncodedBody(body: _*), user, current).withCSRFToken).get

  /** Start (`active`) or Stop of `r`, as the header's form posts it from page `from`. */
  private def startStop(r: Round, active: Boolean, from: Option[String], extra: (String, String)*): Seq[(String, String)] =
    Seq("currentId" -> r.getId.toString, "parentId" -> r.contestId.toString, "setActive" -> active.toString) ++
      from.map("from" -> _) ++ filter.params ++ extra

  /** Where page `from` of `r` is, with the filter where it takes one. */
  private def page(from: String, r: Round): String = RoundOrigin.url(RoundOrigin.parse(Some(from)).get, r, filter)

  /** A change of `r`'s files that failed after saving it: root may abandon it. */
  private def failedChange(c: PhaseContest, r: Round): Long = DB.localTx { implicit s =>
    val state  = """{"phase": "remove", "committed": true, "sourceVersion": 999999}"""
    val params = s"""{"roundId": ${r.getId}, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Why"}"""
    sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
          VALUES (${RoundMembershipHandler.Kind}, ${c.id}, 'round', ${r.getId}, ${JobStatus.Failed}, $params, $state)"""
      .updateAndReturnGeneratedKey()
  }

  /** Another contest's admin, and a member of `c` whose membership is inactive. */
  private def outsiders(c: PhaseContest): (User, User) = {
    val other = phaseContest("WLE", "Nepal")
    UserContestJdbc.createMembership(other.adminJuror.getId, other.id, User.ADMIN_ROLE)
    UserContestJdbc.createMembership(other.adminJuror.getId, c.id, User.NO_ROLE)
    (other.admin, other.adminJuror)
  }

  private val Origins = Seq("stat", "review", "form", "jurors")

  "Start and Stop with an origin" should {

    "land on that page when done: the statistics, the review page, the round form and Jurors and voting" in {
      testDbApp { app =>
        val c = phaseContest()
        val r = stored(roundIn(c, Phase.Open))
        val seen = Origins.zipWithIndex.map { case (from, i) =>
          val active = i % 2 == 1 // stop, start, stop, start
          val result = post(app, Some(c.admin), "/admin/setround", startStop(r, active, Some(from)))
          (from, status(result), redirectLocation(result), stored(r).active == active)
        }
        seen === Origins.map(from => (from, SEE_OTHER, Some(page(from, r)), true))
      }
    }

    "land on that page when refused, with the refusal's message; and for a round a job holds, with \"will be started when its job ends\"" in {
      testDbApp { app =>
        val c        = phaseContest()
        val messages = en(app)
        val ready    = stored(roundIn(c, Phase.Ready))
        val held     = stored(roundIn(c, Phase.HeldStopped))
        val open     = stored(roundIn(c, Phase.Open))
        val refused  = Origins.map(from => from -> post(app, Some(c.admin), "/admin/setround", startStop(ready, active = true, Some(from))))
        val saved    = post(app, Some(c.admin), "/admin/setround", startStop(held, active = true, Some("stat")))
        // started by someone else since the page was drawn: Start again, on the page it was pressed on
        val again    = post(app, Some(c.admin), "/admin/setround", startStop(open, active = true, Some("review")))
        forall(refused) { case (from, result) =>
          (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(page(from, ready))) and
            (flash(result).get("error") must beSome(messages("round.start.refused.not.distributed", views.RoundLabel.of(ready)(messages))))
        } and (stored(ready).active must beFalse) and
          (redirectLocation(saved) must beSome(page("stat", held))) and
          (flash(saved).get("success") must beSome(contain("will be started when its job ends"))) and
          (status(again) === SEE_OTHER) and (redirectLocation(again) must beSome(page("review", open))) and
          (stored(open).active must beTrue)
      }
    }

    "answer as before without an origin, and for the conflicts page's Stop" in {
      testDbApp { app =>
        val c       = phaseContest()
        val r       = stored(roundIn(c, Phase.Open))
        val plain   = post(app, Some(c.admin), "/admin/setround", startStop(r, active = false, None))
        val started = post(app, Some(c.admin), "/admin/setround", startStop(r, active = true, None))
        val coi     = post(app, Some(c.admin), "/admin/setround", startStop(r, active = false, Some("stat"), "returnTo" -> "conflicts"))
        (redirectLocation(plain) must beSome(s"/admin/rounds?contestId=${c.id}&status=active&type=rated")) and
          (redirectLocation(started) must beSome(s"/admin/rounds?contestId=${c.id}&status=active&type=rated")) and
          (redirectLocation(coi) must beSome(s"/admin/rounds/${r.getId}/conflicts?from=stat&status=active&type=rated")) and
          (flash(coi).get("success") must beSome)
      }
    }

    "be refused as before to another contest's admin, an organizer, a juror, an inactive membership and the signed out, nothing changed" in {
      testDbApp { app =>
        val c                  = phaseContest()
        val (other, inactive)  = outsiders(c)
        val r                  = stored(roundIn(c, Phase.Open))
        val body               = startStop(r, active = false, Some("stat"))
        val codes              = Seq(other, c.organizer, c.jurors.head, inactive).map(u => status(post(app, Some(u), "/admin/setround", body)))
        val signedOut          = post(app, None, "/admin/setround", body)
        (codes === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and (stored(r).active must beTrue)
      }
    }

    "never switch the session's contest" in {
      testDbApp { app =>
        val c     = phaseContest()
        val other = phaseContest("WLE", "Nepal")
        UserContestJdbc.createMembership(c.admin.getId, other.id, User.JURY_ROLE)
        val r      = stored(roundIn(c, Phase.Open))
        val result = post(app, Some(c.admin), "/admin/setround", startStop(r, active = false, Some("stat")), current = Some(other.id))
        (status(result) === SEE_OTHER) and (redirectLocation(result) must beSome(page("stat", r))) and
          (session(result).get(Secured.CurrentContestId) must not(beSome(c.id.toString))) and (stored(r).active must beFalse)
      }
    }
  }

  "root's release of a round left frozen, with an origin" should {

    "land on that page, done or refused, with the message it gives today; without one, on the Rounds page as before" in {
      testDbApp { app =>
        val c        = phaseContest()
        val messages = en(app)
        val frozen   = stored(roundIn(c, Phase.LeftFrozen))
        val open     = stored(roundIn(c, Phase.Open))
        val frozen2  = stored(roundIn(c, Phase.LeftFrozen))
        def release(r: Round, body: (String, String)*) = post(app, Some(c.root), s"/admin/rounds/${r.getId}/release-freeze", body)
        val done     = release(frozen, ("from" -> "jurors") +: filter.params: _*)
        val none     = release(open, ("from" -> "stat") +: filter.params: _*)
        val plain    = release(frozen2)
        (redirectLocation(done) must beSome(page("jurors", frozen))) and
          (flash(done).get("success") must beSome(messages("round.freeze.released", frozen.number))) and
          (RoundFreezes.leftFrozen(Seq(stored(frozen))) must beEmpty) and
          (redirectLocation(none) must beSome(page("stat", open))) and
          (flash(none).get("error") must beSome(messages("round.freeze.none", open.number))) and
          (redirectLocation(plain) must beSome(s"/admin/rounds?contestId=${c.id}"))
      }
    }

    "be refused as before to an admin, another contest's admin, an organizer, a juror, an inactive membership and the signed out, nothing released" in {
      testDbApp { app =>
        val c                 = phaseContest()
        val (other, inactive) = outsiders(c)
        val r                 = stored(roundIn(c, Phase.LeftFrozen))
        val path              = s"/admin/rounds/${r.getId}/release-freeze"
        val body              = Seq("from" -> "stat")
        val codes             = Seq(c.admin, other, c.organizer, c.jurors.head, inactive).map(u => status(post(app, Some(u), path, body)))
        val signedOut         = post(app, None, path, body)
        (codes === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (RoundFreezes.leftFrozen(Seq(stored(r))) must not(beEmpty))
      }
    }
  }

  "root's abandon of a failed change, with an origin" should {

    "land on that page, done or refused, with the message it gives today; without one, at its return address as before" in {
      testDbApp { app =>
        val c        = phaseContest()
        val messages = en(app)
        val r        = stored(roundIn(c, Phase.Open))
        def abandon(job: Long, body: (String, String)*) = post(app, Some(c.root), s"/admin/jobs/$job/abandon", body)
        val first    = failedChange(c, r)
        val refused  = abandon(first, Seq("reason" -> "   ", "from" -> "form") ++ filter.params: _*)
        val done     = abandon(first, Seq("reason" -> "Stuck", "from" -> "stat") ++ filter.params: _*)
        val second   = failedChange(c, r)
        val plain    = abandon(second, "reason" -> "   ", "returnTo" -> s"/admin/rounds?contestId=${c.id}")
        (redirectLocation(refused) must beSome(page("form", r))) and (flash(refused).get("error") must beSome) and
          (redirectLocation(done) must beSome(page("stat", r))) and
          (flash(done).get("success") must beSome(messages(RoundMembershipHandler.AbandonedKey))) and
          (JobJdbc.findById(first).map(_.status) must beSome(JobStatus.Cancelled)) and
          (redirectLocation(plain) must beSome(s"/admin/rounds?contestId=${c.id}"))
      }
    }

    "be refused as before to an admin, another contest's admin, an organizer, a juror, an inactive membership and the signed out, nothing abandoned" in {
      testDbApp { app =>
        val c                 = phaseContest()
        val (other, inactive) = outsiders(c)
        val r                 = stored(roundIn(c, Phase.Open))
        val job               = failedChange(c, r)
        val path              = s"/admin/jobs/$job/abandon"
        val body              = Seq("reason" -> "Stuck", "from" -> "stat")
        val codes             = Seq(c.admin, other, c.organizer, c.jurors.head, inactive).map(u => status(post(app, Some(u), path, body)))
        val signedOut         = post(app, None, path, body)
        (codes === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (status(signedOut) === SEE_OTHER) and
          (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (JobJdbc.findById(job).map(_.status) must beSome(JobStatus.Failed))
      }
    }
  }
}
