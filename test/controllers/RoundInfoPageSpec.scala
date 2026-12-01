package controllers

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.distribution.RoundMembershipHandler

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A round's info page (round info plan §5, I2; [[RoundInfoController]]): its settings read only, grouped as the round
  * form, for root and the round's contest's admins and organizers; the Edit links (or the reasons) for its admins and
  * root only, each to the place the round form's own locks ([[RoundEditState]]) name; a juror, an inactive membership,
  * another contest's admin or organizer: the 403 page; signed out: the sign-in page; a missing round: 404. The
  * entry points: the Rounds page's round name, the statistics, the review page and the round form.
  */
class RoundInfoPageSpec extends PlaySpecification with PlayTestDb {

  sequential

  private val contestId = 10L
  private val otherId = 20L

  private def member(email: String, role: String, contest: Long = contestId): User =
    User.create(User(email, email, None, Set(role), Some("hash"), Some(contest)))

  private case class Fixture(running: Round, setUp: Round, other: Round, juror: User, adminJuror: User)

  /** Contest 10: a running rated round with its juror and an admin who is a juror of it too, a yes/no round held in
    * review (being set up); its admin, organizer, juror and members without access (auditor, no role); contest 20
    * with its admin, organizer and round; root.
    */
  private def setUp(): Fixture = {
    createContests(contestId, otherId)
    member("admin@example.com", "admin")
    member("organizer@example.com", "organizer")
    val juror = member("juror@example.com", "jury")
    val adminJuror = member("admin-juror@example.com", "admin")
    member("auditor@example.com", User.AUDITOR_ROLE)
    member("norole@example.com", "no")
    member("other-admin@example.com", "admin", otherId)
    member("other-organizer@example.com", "organizer", otherId)
    User.create(User("root@example.com", "root@example.com", None, Set(User.ROOT_ROLE), Some("hash"), isRoot = true))
    val running = roundDao.create(Round(None, 1, Some("Stars"), contestId, active = true,
      status = Some(Round.Status.Active), rates = Round.ratesById(5), distribution = 2, excludeCoi = true,
      directions = Some("Look at the light"), coordinatorNote = Some("Ask the board first"), track = Some("Quality")))
    val setUp = roundDao.create(Round(None, 2, Some("Next"), contestId, active = false,
      status = Some(Round.Status.Paused), distributing = true, rates = Round.binaryRound,
      previous = Some(running.getId.toString), prevSelectedBy = Some(2)))
    val other = roundDao.create(Round(None, 1, Some("Elsewhere"), otherId, active = true, status = Some(Round.Status.Active)))
    running.addUsers(Seq(RoundUser(running.getId, juror.getId, "jury", active = true),
      RoundUser(running.getId, adminJuror.getId, "jury", active = true)))
    Fixture(running, setUp, other, juror, adminJuror)
  }

  private def get(app: Application, email: Option[String], path: String): Future[Result] = {
    val contest = if (email.exists(_.startsWith("other-"))) otherId else contestId
    val r = FakeRequest(GET, path).withHeaders(ACCEPT_LANGUAGE -> "en")
    route(app, email.fold(r)(e => r.withSession(Secured.UserName -> e, Secured.CurrentContestId -> contest.toString))
      .withCSRFToken).get
  }

  private def page(app: Application, email: String, path: String): Document = {
    val result = get(app, Some(email), path)
    status(result) aka s"$email $path" must_== OK
    Jsoup.parse(contentAsString(result))
  }

  private def info(r: Round) = s"/admin/rounds/${r.getId}/info"

  private def text(doc: Document, field: String): String =
    Option(doc.selectFirst(s"dd[data-field=$field]")).fold("")(_.text)

  private def href(doc: Document, css: String): Option[String] = Option(doc.selectFirst(css)).map(_.attr("href"))

  "a round's info page, its authorization [O-12] [A-40]" should {

    "open for root, the contest's admins and organizers; refuse its juror, an inactive membership and another contest's members" in {
      testDbApp { app =>
        val f = setUp()
        val allowed = Seq("root@example.com", "admin@example.com", "organizer@example.com", "admin-juror@example.com")
        val refused = Seq("juror@example.com", "auditor@example.com", "norole@example.com", "other-admin@example.com",
          "other-organizer@example.com")
        forall(allowed)(e => status(get(app, Some(e), info(f.running))) aka e must_== OK) and
          forall(refused)(e => status(get(app, Some(e), info(f.running))) aka e must_== FORBIDDEN) and
          // the other contest's admin reaches their own round's page
          (status(get(app, Some("other-admin@example.com"), info(f.other))) === OK) and
          (status(get(app, Some("admin@example.com"), info(f.other))) === FORBIDDEN)
      }
    }

    "send the signed out to the sign-in page, and answer 404 for a missing round" in {
      testDbApp { app =>
        val f = setUp()
        val signedOut = get(app, None, info(f.running))
        val missing = get(app, Some("root@example.com"), s"/admin/rounds/${f.other.getId + 1000}/info")
        (status(signedOut) === SEE_OTHER) and (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (status(missing) === NOT_FOUND)
      }
    }

    "give the Edit links to the admins and root only; an organizer reads the values without them" in {
      testDbApp { app =>
        val f = setUp()
        val admin = page(app, "admin@example.com", info(f.running))
        val root = page(app, "root@example.com", info(f.running))
        val organizer = page(app, "organizer@example.com", info(f.running))
        val form = s"/admin/rounds/edit?id=${f.running.getId}&contestId=$contestId"
        (admin.select("a.round-info-edit").size must be_>=(4)) and
          (href(admin, "#round-info-round-edit") must beSome(s"$form#name_field")) and
          (href(admin, "#round-info-about-edit") must beSome(s"$form#directions_field")) and
          (href(admin, "#round-info-conflicts-edit") must beSome(s"$form#excludeCoi_field")) and
          (href(admin, "#round-info-rating-edit") must beSome(s"$form&section=rating#averageRule_field")) and
          (href(admin, "#round-info-form") must beSome(form)) and
          (root.select("a.round-info-edit").size === admin.select("a.round-info-edit").size) and
          (organizer.select("a.round-info-edit, #round-info-form, .round-info-locked, .round-info-note").size === 0) and
          // the hub's links for every viewer (Q5), the conflicts page for both
          forall(Seq(admin, organizer)) { d =>
            (href(d, "#round-info-stat") must beSome(s"/roundstat/${f.running.getId}")) and
              (href(d, "#round-info-review") must beSome(s"/admin/rounds/${f.running.getId}/review")) and
              (href(d, "#round-info-conflicts-link") must beSome(s"/admin/rounds/${f.running.getId}/conflicts")) and
              (d.select("h1").size === 1) and (d.select("a.help-link[data-help-topic=round-info]").size === 1)
          }
      }
    }

    "show the settings, grouped as the form, with the change log's labels" in {
      testDbApp { app =>
        val f = setUp()
        val doc = page(app, "organizer@example.com", info(f.running))
        val groups = doc.select("section.wlx-round-info-group").asScala.map(_.id).toSeq
        (groups === Seq("round", "about", "files", "conflicts", "rating", "jurors").map("round-info-" + _)) and
          (text(doc, "name") === "Stars") and (text(doc, "track") === "Quality") and
          (text(doc, "directions") === "Look at the light") and (text(doc, "coordinatorNote") === "Ask the board first") and
          (text(doc, "excludeCoi") must startWith("Yes")) and
          (text(doc, "distribution") must startWith("Each file to 2 juror(s)")) and
          (text(doc, "jurors") must startWith("2")) and
          (doc.select("dd[data-field=worstMark]").size === 1) and
          // no previous rounds: their vote filters left out
          (doc.select("dd[data-field=prevSelectedBy]").size === 0) and
          (doc.select("dt[data-field=category]").text must startWith("Category"))
      }
    }

    "point a distributed round's files to Edit source and filters, but tell an admin juror of it why not" in {
      testDbApp { app =>
        val f = setUp()
        val admin = page(app, "admin@example.com", info(f.running))
        val adminJuror = page(app, "admin-juror@example.com", info(f.running))
        (href(admin, "#round-info-files-source-edit") must beSome(s"/admin/rounds/${f.running.getId}/source/edit")) and
          (href(admin, "#round-info-quorum-link") must beSome(s"/admin/rounds/${f.running.getId}/quorum")) and
          // the upload dates: not changed by the source edit, their own lock under them, in the form's locked look
          (admin.select("#round-info-uploadDates-note.wlx-locked-reason").size === 1) and
          (adminJuror.select("#round-info-uploadDates-note.wlx-locked-reason").size === 1) and
          (adminJuror.select("#round-info-files-source-edit, #round-info-quorum-link").size === 0) and
          (adminJuror.select("#round-info-source-juror").size === 1)
      }
    }

    "point a round being set up to the round form's files and the jurors form; list its previous round by its info page" in {
      testDbApp { app =>
        val f = setUp()
        val doc = page(app, "admin@example.com", info(f.setUp))
        val form = s"/admin/rounds/edit?id=${f.setUp.getId}&contestId=$contestId"
        val prev = Option(doc.selectFirst(s"dd[data-field=previous] a[data-round=${f.running.getId}]"))
        (href(doc, "#round-info-files-edit") must beSome(s"$form&section=files#sourceMode_field")) and
          (href(doc, "#round-info-rating-edit") must beSome(s"$form&section=rating#rates_field")) and
          (href(doc, "#round-info-jurors-edit") must beSome(s"/admin/rounds/${f.setUp.getId}/jurors")) and
          (prev.map(_.attr("href")) must beSome(info(f.running))) and
          (text(doc, "prevSelectedBy") === "2") and
          // being set up: the group's Edit (the re-apply) changes the upload dates, so no reason under them
          (doc.select("#round-info-uploadDates-note").size === 0) and
          // a yes/no round: no file score, worst mark or criteria
          (doc.select("dd[data-field=averageRule], dd[data-field=worstMark], dd[data-field=criteria]").size === 0)
      }
    }

    "say why conflicts of interest can't change while a change to the round is half applied" in {
      testDbApp { app =>
        val f = setUp()
        DB.localTx { implicit s =>
          val state = """{"phase": "remove", "committed": true, "sourceVersion": 999999}"""
          val params = s"""{"roundId": ${f.running.getId}, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Why"}"""
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
                VALUES (${RoundMembershipHandler.Kind}, $contestId, 'round', ${f.running.getId}, 'failed', $params, $state)""".update()
        }
        val doc = page(app, "admin@example.com", info(f.running))
        (doc.select("#round-info-conflicts-edit").size === 0) and
          (doc.select("#round-info-conflicts-locked").text must contain("half applied")) and
          // the files: the source's own note, not a link
          (doc.select("#round-info-files-source-edit").size === 0) and
          (doc.select("#round-info-source-half-applied").size === 1)
      }
    }
  }

  "the pages linking to a round's info [O-12] [A-40]" should {

    "be the Rounds page's round name, the statistics, the review page and the round form" in {
      testDbApp { app =>
        val f = setUp()
        val rounds = page(app, "admin@example.com", s"/admin/rounds?contestId=$contestId")
        val stat = page(app, "organizer@example.com", s"/roundstat/${f.running.getId}")
        val review = page(app, "organizer@example.com", s"/admin/rounds/${f.running.getId}/review")
        val form = page(app, "admin@example.com", s"/admin/rounds/edit?id=${f.running.getId}&contestId=$contestId")
        (rounds.select("a.round-info-link").asScala.map(_.attr("href")).toSet ===
          Set(info(f.running), info(f.setUp))) and
          (href(stat, "#round-stat-info") must beSome(info(f.running))) and
          (stat.select("#round-stat-edit").size === 0) and
          (href(review, "#round-review-info") must beSome(info(f.running))) and
          (href(form, "#round-form-info") must beSome(info(f.running)))
      }
    }

    "open the round form's section a Round info link names" in {
      testDbApp { app =>
        val f = setUp()
        val files = page(app, "admin@example.com", s"/admin/rounds/edit?id=${f.setUp.getId}&contestId=$contestId&section=files")
        val plain = page(app, "admin@example.com", s"/admin/rounds/edit?id=${f.setUp.getId}&contestId=$contestId")
        (files.select("#collapseImageFiltering.show").size === 1) and
          (plain.select("#collapseImageFiltering.show").size === 0)
      }
    }
  }
}
