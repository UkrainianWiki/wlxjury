package controllers

import db.scalikejdbc._
import org.intracer.wmua.{ContestJury, CriteriaRate, Image}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.TestRoundServices

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Criteria turned off for new setups (services.CriteriaSwitch, `rounds.criteria.enabled = false`, production's
  * default; the maintainer's decision of 2026-12-01): the round form and the jurors form have no criteria selects and
  * no catalogue link, a new round is not prefilled with the latest round's criteria, posted criteria are ignored, and
  * the catalogue answers 404 to its admins (the others refused as before). A round that has criteria keeps them: its
  * forms and its Round info page list them read only, its saves keep them, and its jurors still vote per criterion.
  */
class CriteriaOffSpec extends PlaySpecification with PlayTestDb {

  sequential

  /** Production's default: criteria off (the tests' config turns them on). */
  private val off: Map[String, String] = Map(services.CriteriaSwitch.Key -> "false")

  private val OffNote = "Criteria are turned off for now: no round's criteria can be chosen or changed. " +
    "This round keeps its criteria."

  private def member(email: String, role: String, contest: Long): User =
    User.create(User(email, email, None, Set(role), Some(services.PasswordHasher.default.hash("secret")), Some(contest)))

  private val images = (1L to 4L).map(id => Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"12-345-$id")))

  /** Contest A with an admin, an organizer, two jurors and four files in its category; contest B's admin; a root. */
  private def fixture(): (ContestJury, Seq[User]) = {
    val a = contestDao.create(None, "WLE", 2024, "Ukraine")
    val b = contestDao.create(None, "WLM", 2024, "Poland")
    TestDb.setSource(a.getId, Some("Category:WLE images"))
    member("admin@example.com", "admin", a.getId)
    member("organizer@example.com", "organizer", a.getId)
    val jurors = (1 to 2).map(i => member(s"juror$i@example.com", "jury", a.getId))
    member("other-admin@example.com", "admin", b.getId)
    User.create(User("root@example.com", "root@example.com", None, Set(User.ROOT_ROLE), Some("hash")))
    imageDao.batchInsert(images)
    CategoryLinkJdbc.addToCategory(contestDao.findById(a.getId).get.categoryId.get, images)
    (a, jurors)
  }

  /** A round of contest A held in review (being set up), rated 1-5, with `criteria`. */
  private def inReview(a: ContestJury, criteria: Seq[Long]): Round = {
    val round = TestRoundServices.roundService()
      .submit(Round(None, 0, Some("R"), a.getId, active = true), Nil, None, review = true).round
    DB.localTx { implicit s =>
      Round.updateRates(round.getId, Round.ratesById(5))
      if (criteria.nonEmpty) RoundCriterion.updateIn(round.getId, criteria) must beRight
    }
    roundDao.findById(round.getId).get
  }

  private def request[A](r: FakeRequest[A], email: String, contest: Long): FakeRequest[A] =
    r.withSession(Secured.UserName -> email, Secured.CurrentContestId -> contest.toString)
      .withHeaders(ACCEPT -> "text/html")

  private def get(app: Application, email: String, contest: Long, path: String): Future[Result] =
    route(app, request(FakeRequest(GET, path), email, contest).withCSRFToken).get

  private def post(app: Application, email: String, contest: Long, path: String, body: (String, String)*): Future[Result] =
    route(app, request(FakeRequest(POST, path), email, contest).withFormUrlEncodedBody(body: _*).withCSRFToken).get

  private def page(app: Application, email: String, contest: Long, path: String): Document = {
    val result = get(app, email, contest, path)
    val code = status(result)
    if (code != OK) throw new AssertionError(s"GET $path: $code")
    Jsoup.parse(contentAsString(result))
  }

  /** What the page has of the criteria: their section, selects, hidden marker, catalogue links, listed names. */
  private def criteriaOf(doc: Document): (Int, Int, Int, Int, Seq[String]) =
    (doc.select("#round-criteria").size, doc.select("select[name^=criteria]").size,
      doc.select("input[name=criteriaShown], input[name^='criteria[']").size,
      doc.select("a[href^='/admin/criteria']").size, doc.select("#round-criteria-list li").asScala.map(_.text).toSeq)

  private val noCriteria: (Int, Int, Int, Int, Seq[String]) = (0, 0, 0, 0, Nil)

  private def stored(round: Round): Seq[Long] = RoundCriterion.idsOf(round.getId)

  "with criteria turned off, the round form" should {

    "offer a new round no criteria and no catalogue link, not even after a criteria round" in {
      testDbAppWith() { app =>
        val (a, _) = fixture()
        val fresh = criteriaOf(page(app, "admin@example.com", a.getId, s"/admin/rounds/edit?contestId=${a.getId}"))
        // the contest's latest round has criteria: a new round is not prefilled with them
        inReview(a, Seq(6L, 7L))
        val after = page(app, "admin@example.com", a.getId, s"/admin/rounds/edit?contestId=${a.getId}")
        (fresh === noCriteria) and (criteriaOf(after) === noCriteria) and
          (after.select("input[name=halfStar]").asScala.map(_.attr("value")).toSeq === Seq("false"))
      }(off)
    }

    "ignore criteria posted for a new round: created without them" in {
      testDbAppWith() { app =>
        val (a, _) = fixture()
        val result = post(app, "admin@example.com", a.getId, "/admin/rounds/save", RoundFormSource.withSource(Seq(
          "number" -> "1", "name" -> "Posted", "contest" -> a.getId.toString, "roles" -> "jury", "rates" -> "10",
          "minMpx" -> "", "minSize" -> "", "mediaType" -> "all", "criteriaShown" -> "true",
          "criteria[0]" -> "8", "criteria[1]" -> "6")): _*)
        val code = status(result)
        val round = Round.findByContest(a.getId).find(_.name.contains("Posted"))
        (code === SEE_OTHER) and (round.map(_.rates.id) must beSome(10)) and (round.map(stored) must beSome(beEmpty[Seq[Long]])) and
          (round.map(_.hasCriteria) must beSome(false))
      }(off)
    }

    "list a round's own criteria read only, with why, and keep them when the form posts others" in {
      testDbAppWith() { app =>
        val (a, _) = fixture()
        val round = inReview(a, Seq(6L, 7L))
        val doc = page(app, "admin@example.com", a.getId, s"/admin/rounds/edit?id=${round.getId}&contestId=${a.getId}")
        val (section, selects, hidden, links, listed) = criteriaOf(doc)
        val result = post(app, "admin@example.com", a.getId, "/admin/rounds/save",
          "id" -> round.getId.toString, "number" -> round.number.toString, "name" -> "R", "contest" -> a.getId.toString,
          "roles" -> "jury", "distribution" -> "0", "rates" -> "5", "minMpx" -> "No", "minSize" -> "No",
          "mediaType" -> "all", "criteriaShown" -> "true", "criteria[0]" -> "8")
        (section === 1) and (selects === 0) and (hidden === 0) and (links === 0) and
          (listed === Seq("Technical quality", "Usefulness for Wikipedia")) and
          (doc.select("#round-criteria-locked").text === OffNote) and
          (status(result) === SEE_OTHER) and (stored(round) === Seq(6L, 7L))
      }(off)
    }

    "leave a rated round without criteria with no criteria section, its worst mark offered" in {
      testDbAppWith() { app =>
        val (a, _) = fixture()
        val round = inReview(a, Nil)
        val doc = page(app, "admin@example.com", a.getId, s"/admin/rounds/edit?id=${round.getId}&contestId=${a.getId}")
        (criteriaOf(doc) === noCriteria) and (doc.select("#round-worst-mark input[name=worstMark]").size === 1)
      }(off)
    }
  }

  "with criteria turned off, the jurors form" should {

    "offer no criteria and no catalogue link, and Distribute ignore posted criteria" in {
      testDbAppWith() { app =>
        val (a, jurors) = fixture()
        val round = inReview(a, Nil)
        val doc = page(app, "admin@example.com", a.getId, s"/admin/rounds/${round.getId}/jurors")
        val result = post(app, "admin@example.com", a.getId, s"/admin/rounds/${round.getId}/distribute",
          "jurorsShown" -> "true", "jurors[0]" -> jurors.head.getId.toString, "distribution" -> "0", "rates" -> "5",
          "averageRule" -> "rated", "criteriaShown" -> "true", "criteria[0]" -> "1")
        (doc.select("#round-jurors-form select#voteType").size === 1) and (criteriaOf(doc) === noCriteria) and
          (status(result) === SEE_OTHER) and (stored(round) must beEmpty) and
          (Round.findById(round.getId).map(_.rates.id) must beSome(5))
      }(off)
    }

    "list a round's own criteria read only, and Distribute keep them" in {
      testDbAppWith() { app =>
        val (a, jurors) = fixture()
        val round = inReview(a, Seq(1L, 4L))
        val doc = page(app, "admin@example.com", a.getId, s"/admin/rounds/${round.getId}/jurors")
        val (section, selects, hidden, links, listed) = criteriaOf(doc)
        val result = post(app, "admin@example.com", a.getId, s"/admin/rounds/${round.getId}/distribute",
          "jurorsShown" -> "true", "jurors[0]" -> jurors.head.getId.toString, "distribution" -> "0", "rates" -> "5",
          "criteriaShown" -> "true", "criteria[0]" -> "8")
        (section === 1) and (selects === 0) and (hidden === 0) and (links === 0) and
          (listed === Seq("Scientific value", "Aesthetics")) and
          (doc.select("#round-criteria-locked").text === OffNote) and
          (status(result) === SEE_OTHER) and (stored(round) === Seq(1L, 4L))
      }(off)
    }
  }

  "with criteria turned off, the catalogue" should {

    "answer 404 to an admin and root, adding nothing" in {
      testDbAppWith() { app =>
        val (a, _) = fixture()
        val before = CriterionJdbc.all()
        val answers = Seq("admin@example.com", "root@example.com").map { email =>
          (status(get(app, email, a.getId, s"/admin/criteria?contestId=${a.getId}")),
            status(post(app, email, a.getId, "/admin/criteria", "name" -> "Composition")))
        }
        (answers === Seq((NOT_FOUND, NOT_FOUND), (NOT_FOUND, NOT_FOUND))) and (CriterionJdbc.all() === before)
      }(off)
    }

    "refuse as before a juror, an organizer, another contest's admin (403) and a signed-out visitor (to sign in)" in {
      testDbAppWith() { app =>
        val (a, _) = fixture()
        val before = CriterionJdbc.all()
        val refused = Seq("juror1@example.com", "organizer@example.com").map { email =>
          (status(get(app, email, a.getId, "/admin/criteria")),
            status(post(app, email, a.getId, "/admin/criteria", "name" -> "Composition")))
        }
        val otherContest = status(get(app, "admin@example.com", a.getId, s"/admin/criteria?contestId=${a.getId + 1}"))
        val signedOut = route(app, FakeRequest(POST, "/admin/criteria").withFormUrlEncodedBody("name" -> "X")
          .withHeaders(ACCEPT -> "text/html").withCSRFToken).get
        (refused === Seq((FORBIDDEN, FORBIDDEN), (FORBIDDEN, FORBIDDEN))) and (otherContest === FORBIDDEN) and
          (status(signedOut) === SEE_OTHER) and (CriterionJdbc.all() === before)
      }(off)
    }
  }

  "with criteria turned off, an existing criteria round" should {

    /** A running criteria round of Scientific value and Aesthetics, 1-10, its jurors with a vote per file. */
    def running(a: ContestJury, jurors: Seq[User]): Round = {
      val round = roundDao.create(Round(None, 1, Some("Criteria round"), contestId = a.getId, rates = Round.ratesById(10),
        active = true, criterionIds = Seq(1L, 4L)))
      round.addUsers(jurors.map(j => RoundUser(round.getId, j.getId, "jury", active = true)))
      selectionDao.batchInsert(for (j <- jurors; image <- images) yield org.intracer.wmua.Vote(image, j, round, rate = 0))
      roundDao.findById(round.getId).get
    }

    "still be voted per criterion in the large view, and show its criteria to its juror" in {
      testDbAppWith() { app =>
        val (a, jurors) = fixture()
        val round = running(a, jurors)
        val juror = jurors.head
        val view = page(app, juror.email, a.getId, s"/large/round/${round.getId}/user/${juror.getId}/pageid/1")
        val vote = status(post(app, juror.email, a.getId, s"/large/round/${round.getId}/pageid/1/select/7?criteria=1"))
        val stored = VoteJdbc.findBy(1L, juror.getId, round.getId).map(v => CriteriaRate.getRates(v.getId).map(_.rate))
        (view.select(".large-side .wlx-criterion-name").asScala.map(_.text).toSeq ===
          Seq("Scientific value", "Aesthetics")) and
          (vote === SEE_OTHER) and (stored must beSome(Seq(7)))
      }(off)
    }

    "show its results and criteria on the file list, its form and its Round info page, read only" in {
      testDbAppWith() { app =>
        val (a, jurors) = fixture()
        val round = running(a, jurors)
        val list = page(app, "organizer@example.com", a.getId, s"/filelist/round/${round.getId}/user/0/page/1")
        val form = page(app, "admin@example.com", a.getId, s"/admin/rounds/edit?id=${round.getId}&contestId=${a.getId}")
        val info = page(app, "admin@example.com", a.getId, s"/admin/rounds/${round.getId}/info")
        val (_, selects, hidden, links, listed) = criteriaOf(form)
        (list.select("thead th").asScala.map(_.text).toSeq must containAllOf(Seq("Scientific value", "Aesthetics"))) and
          (selects === 0) and (hidden === 0) and (links === 0) and (listed === Seq("Scientific value", "Aesthetics")) and
          (info.text must contain("Scientific value")) and (info.text must contain(OffNote)) and
          (info.select("select[name^=criteria], a[href^='/admin/criteria']").size === 0)
      }(off)
    }
  }
}
