package controllers
package round.edit.steps

import db.scalikejdbc._
import flow.{Phase, Viewer}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.i18n.{Lang, Messages, MessagesApi}
import play.api.mvc.Result
import play.api.test.FakeRequest
import testkit.FixtureRows
import testkit.RoundPhaseFixtures.Who
import testkit.{PageLoads, ReadOnlyFixtureSpec, RoundPhaseFixtures}
import views.RoundLabel

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** File rules at `GET /admin/rounds/{id}/rules`, its examples that only read (testing practices §2.1b): who opens it
  * (the round form for those who administer the round, every section read for an organizer, the refusals), and for a
  * round of every phase and every account that opens it, that the page shows what its page model gives
  * ([[RoundRulesPage]]) for the facts the round's database reads: each section open or read, the reason, the Save, the
  * cache; an organizer's page with no form; nothing of the rating; its attributes. Which section is open for which
  * phase, viewer and facts, and its reason, is `RoundRulesPageModelSpec`'s, from values; the POSTs and the retired
  * addresses `RoundRulesPageSpec`'s.
  *
  * The contest with a round of each phase and its viewers (a series admin among them) is built once
  * ([[testkit.ReadOnlyFixtureSpec]]), and each page is loaded once ([[testkit.PageLoads]]), by its request: the
  * sections', the organizer's and the rating's examples load the pages with no contest in the session, as they did
  * before the split; who opens the page and the attributes with the session in the round's contest.
  */
class RoundRulesPageReadSpec extends ReadOnlyFixtureSpec[RoundRulesPages.Fixture] with RoundPhaseFixtures {

  override protected def buildFixture(app: Application): RoundRulesPages.Fixture = {
    val c = phaseContest()
    val a = viewers(c)
    val made = Phase.all.map(phase => phase -> roundIn(c, phase).getId)
    val rounds = made.map { case (phase, id) => phase -> roundDao.findById(id).get }.toMap
    // each round reads the phase it is made for, once all are made
    rounds.foreach { case (phase, r) =>
      require(RoundPhases.read(r) == phase, s"round ${r.getId} reads ${RoundPhases.read(r).id}, made ${phase.id}")
    }
    RoundRulesPages.Fixture(c, a, rounds, new PageLoads)
  }
  override protected def fixtureRows(f: RoundRulesPages.Fixture): FixtureRows.Roots =
    f.c.rows ++ f.a.other.rows

  private def get(app: Application, who: Who, path: String): Future[Result] = {
    val base = FakeRequest(GET, path).withHeaders(ACCEPT_LANGUAGE -> "en")
    fixture.pages(app,
      who.user.fold(base)(u =>
        base.withSession(
          (Seq(Secured.UserName -> u.email) ++ who.current.map(Secured.CurrentContestId -> _.toString)): _*)))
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

  private def rules(r: Round) = s"/admin/rounds/${r.getId}/rules"

  private def messagesEn(app: Application): Messages =
    app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))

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
      readApp { app =>
        val f = fixture
        val a = f.a
        val seen = for {
          phase <- Seq(Phase.Ready, Phase.Open, Phase.Stopped)
          r = f.rounds(phase)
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

    "carry the Rounds page's filter on its other tabs, for the form's admin and an organizer's read page (its own tab text; the other pages' File rules tab: RoundRulesPageSpec)" in {
      readApp { app =>
        val f = fixture
        val r = f.rounds(Phase.Open)
        val onRules = Seq(f.a.admin, f.a.organizer).map(who =>
          who.name -> doc(app, who, s"${rules(r)}?status=active").select("#round-header-tab-stat").attr("href"))
        onRules === Seq(f.a.admin, f.a.organizer).map(_.name -> s"/roundstat/${r.getId}?status=active")
      }
    }

    "refuse a juror, an inactive membership and another contest's admin as Round info did (403), send the signed out to the sign-in page, answer 404 for a missing round" in {
      readApp { app =>
        val a = fixture.a
        val r = fixture.rounds(Phase.Open)
        (Seq(a.juror, a.inactive, a.otherAdmin).map(w => w.name -> answer(get(app, w, rules(r)))) ===
          Seq("juror" -> "403", "inactive" -> "403", "other-admin" -> "403")) and
          (answer(get(app, a.signedOut, rules(r))) === "sign-in") and
          // 999999: a round id the database never assigns (testing practices §2.1a)
          (answer(get(app, a.root, "/admin/rounds/999999/rules")) === "404") and
          (answer(get(app, a.admin, "/admin/rounds/999999/rules")) === "404")
      }
    }
  }

  "File rules' sections [task B3; Review Focus 5]" should {

    "show what the page model gives for the facts the round's database reads: each section open where offered, read with its reason where refused or explained, read where hidden; the Save, the sections' own submits and the cache exactly where open; for a round of every phase, for an admin, root, a series admin, the admin who judges the open round and an organizer" in {
      readApp { app =>
        val f = fixture
        val a = f.a
        val messages = messagesEn(app)
        // no contest in the session, as these accounts' first request has it: the series admin's derived role from the
        // round's contest alone
        val accounts =
          Seq(a.admin, a.root, a.seriesAdmin, a.adminJuror, a.organizer).map(RoundRulesPages.sessionWithoutContest)
        val seen = for {
          phase <- Phase.all
          r = f.rounds(phase)
          who <- accounts
        } yield {
          // the model's page for the user's viewer, from the facts RoundActionFacts reads (the header's reading of them):
          // the page builds its own from the round form's state, RoundRulesPage.factsOf
          val user = Secured.withDerivedRoles(sessionOf(who.user.get, f.c.id))
          val viewer = RoundViewers.of(user, r).get
          val facts = RoundActionFacts.read(user, r)
          val read = RoundPhases.read(r)
          val model = RoundRulesPage(r, Nil, read, RoundRulesPage.availability(read, viewer, facts), None,
            RoundChanges.values(r, Nil), administers = viewer == Viewer.Admin || viewer == Viewer.Root,
            contestRetired = facts.contestRetired)
          val result = get(app, who, rules(r))
          val where = s"${phase.id}, ${who.name}"
          if (status(result) != OK) Seq(s"$where: ${status(result)}")
          else {
            val d = Jsoup.parse(contentAsString(result))
            def section(s: String) = Option(d.getElementById(RoundRulesPage.anchor(s)))
            val problems = Seq(RoundRulesPage.Name, RoundRulesPage.Files, RoundRulesPage.Coi).flatMap { s =>
              section(s) match {
                case None    => Seq(s"$where: no section $s")
                case Some(e) =>
                  val mode = e.attr("data-mode")
                  // the reason's element, whatever its text: a section without a reason has none
                  val reason = Option(e.selectFirst(".wlx-rules-reason")).map(_.text)
                  val wantMode = if (model.open(s)) "open" else "read"
                  val modeWrong = Option.when(mode != wantMode ||
                    (model.open(s) && e.select("input, select, textarea").isEmpty))(
                    s"$where: $s ${model.sections(s)}, $mode")
                  // a change half applied: the files' note says it in the source note's own words
                  val reasonWrong = model.reason(s) match {
                    case Some(key) =>
                      Option.when(reason.forall(_.isEmpty) || (key != "round.membership.half.applied" &&
                        key != "round.quorum.half.applied" &&
                        !reason.exists(_.contains(messages(key, RoundLabel.of(r)(messages)).take(40)))))(
                        s"$where: $s's reason $key, shown $reason")
                    case None => Option.when(reason.isDefined)(s"$where: $s has no reason, shown $reason")
                  }
                  modeWrong.toSeq ++ reasonWrong
              }
            }
            val cache = Option.when(model.open(RoundRulesPage.Cache) != section(RoundRulesPage.Cache).isDefined)(
              s"$where: the cache's section ${section(RoundRulesPage.Cache).isDefined}, " +
                s"${model.sections(RoundRulesPage.Cache)}")
            // the one form's Save, or (given out, task B5) each section's own submit, exactly where its section is open
            val save = if (model.givenOut)
              Seq(RoundRulesPage.Name, RoundRulesPage.Files, RoundRulesPage.Coi, RoundRulesPage.NewFiles).flatMap { s =>
                val shown = d.select(s"#${RoundRulesPage.anchor(s)} form button[type=submit]").size > 0
                Option.when(shown != model.open(s))(s"$where: $s's submit shown $shown, ${model.sections(s)}")
              }
            else {
              val saveShown =
                d.select("form#round-form button[type=submit], form#round-form input[type=submit]").size > 0
              Option.when(saveShown == model.allRead)(
                s"$where: Save shown $saveShown, every section read ${model.allRead}").toSeq
            }
            val one = Option.when(d.select("h1").size != 1)(s"$where: h1s")
            problems ++ cache ++ save ++ one
          }
        }
        // not by offering nothing: a section open somewhere, read with a reason somewhere
        val opened = for (phase <- Phase.all) yield doc(app, a.admin, rules(f.rounds(phase)))
          .select("section[data-mode=open]").size
        (seen.flatten[String] must beEmpty) and (opened.sum must beGreaterThan(0))
      }
    }

    "give an organizer every section read, with no form, no CSRF field, no button that posts, in every phase" in {
      readApp { app =>
        val f = fixture
        val seen = for (phase <- Phase.all) yield {
          val result = get(app, RoundRulesPages.sessionWithoutContest(f.a.organizer), rules(f.rounds(phase)))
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
        seen.flatten[String] must beEmpty
      }
    }

    "show the rating, the texts for the jurors and the jurors per file nowhere on File rules, in any phase, for an admin or an organizer (question B3)" in {
      readApp { app =>
        val f = fixture
        val gone = "#voteType_field, #maxRate_field, #averageRule_field, #worstMark_field, #round-criteria, select[name^=criteria], " +
          "#directions_field, #coordinatorNote_field, #deadline_field, select[name=distribution], #round-form-texts-link, " +
          "#round-form-rating-link, #round-quorum-form-link, #round-info-rating, #round-info-about, #round-info-jurors"
        val seen = for {
          phase <- Phase.all
          who <- Seq(f.a.admin, f.a.organizer).map(RoundRulesPages.sessionWithoutContest)
          d = Jsoup.parse(contentAsString(get(app, who, rules(f.rounds(phase)))))
          found = d.select(gone).asScala.map(e => Option(e.id).filter(_.nonEmpty).getOrElse(e.tagName + e.attr("name")))
          if found.nonEmpty
        } yield s"${phase.id}, ${who.name}: $found"
        seen must beEmpty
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
      readApp { app =>
        val f = fixture
        val a = f.a
        val seen = for {
          phase <- Phase.all
          who <- Seq(a.admin, a.root, a.adminJuror, a.organizer)
          fault <- attributeFaults(doc(app, who, rules(f.rounds(phase))))
        } yield s"${phase.id}, ${who.name}: $fault"
        val added = attributeFaults(doc(app, a.admin, s"/admin/rounds/new?contestId=${f.c.id}")).map("new round: " + _)
        // a locked field is described by the reason line, by its id exactly
        val locked = doc(app, a.admin, rules(f.rounds(Phase.Distributing)))
        def describedBy(css: String) = locked.select(css).attr("aria-describedby").split(" ").toSeq
        (seen ++ added must beEmpty) and
          (locked.select("#round-filters-locked").size === 1) and
          (describedBy("select#mediaType") must contain("round-filters-locked")) and
          (describedBy("#previousRound_locked") must contain("round-filters-locked"))
      }
    }
  }
}

/** [[RoundRulesPageReadSpec]]'s fixture. */
private[edit] object RoundRulesPages {

  /** The contest, its viewers, its round of each phase (as stored once all are made), and the pages the examples load. */
  final case class Fixture(c: RoundPhaseFixtures#PhaseContest, a: RoundPhaseFixtures#Viewers, rounds: Map[Phase, Round],
      pages: PageLoads)

  /** `who` with no contest in the session (a session signed in before one was chosen). */
  def sessionWithoutContest(who: Who): Who = who.copy(current = None)
}
