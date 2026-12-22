package controllers
package round.edit.form

import db.scalikejdbc._
import org.intracer.wmua.Vote
import org.intracer.wmua.{ContestJury, CriteriaRate, Image}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.specs2.specification.AfterAll
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.CriteriaSwitch
import services.TestRoundServices
import testkit.TestData.addContestFiles
import testkit.{AppDbSpec, AuthzCast, RoundFormSource, Unique}
import testkit.{SerialGroup, TestData}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Criteria turned off for new setups (services.CriteriaSwitch, `rounds.criteria.enabled = false`, production's
  * default; the maintainer's decision of 2026-12-01): the round form and the jurors form have no criteria selects and
  * no catalogue link, a new round is not prefilled with the latest round's criteria, posted criteria are ignored, and
  * the catalogue answers 404 to its admins (the others refused as before). A round that has criteria keeps them: its
  * forms and its Round info page list them read only, its saves keep them, and its jurors still vote per criterion.
  */
class CriteriaOffSpec extends AppDbSpec with AfterAll with SerialGroup {
  override protected def serialReason: String =
    "builds and stops a Play app of its own and empties the tables inside an example or a fixture"

  /** Production's default: criteria off (the tests' config turns them on). */
  private val off: Map[String, String] = Map(CriteriaSwitch.Key -> "false")

  /** The app with criteria off, that the examples share (testing practices §2.6). */
  private val offApp = new OwnDbApp(off)

  override def afterAll(): Unit = offApp.stop()

  private val OffNote = "Criteria are turned off for now: no round's criteria can be chosen or changed. " +
    "This round keeps its criteria."

  /** What [[fixture]] built: contests A and B, A's jurors, its four files and the cast. */
  private final case class F(a: ContestJury, b: ContestJury, jurors: Seq[User], images: Seq[Image], cast: AuthzCast) {
    def email(name: String): String = cast.email(name)
  }

  /** Contest A with an admin, an organizer, two jurors and four files in its category; contest B's admin; a root. */
  private def fixture(): F = {
    val a = TestData.insertContest("WLE", 2024, "Ukraine")
    val b = TestData.insertContest("WLM", 2024, "Poland")
    TestDb.setSource(a.getId, Some("Category:WLE images"))
    val cast = AuthzCast(a.getId, b.getId, jurors = Seq("juror1", "juror2"), inactive = AuthzCast.Inactive.NoRole(),
      tag = Unique.tag())
    val jurors = cast.create().jurors
    val images = Unique.pageIds(4).map(id => Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"12-345-$id")))
    addContestFiles(a.getId, images)
    F(a, b, jurors, images, cast)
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

  /** A round of contest A stopped after its distribution (the round form is the full form), rated 1-5, with
    * `criteria`. A round being set up has its rating and criteria on its jurors form only (the setup steps plan D1).
    */
  private def distributed(a: ContestJury, criteria: Seq[Long]): Round = {
    val number = Round.findByContest(a.getId).map(_.number).maxOption.getOrElse(0L) + 1
    val round = TestData.insertRound(Round(None, number, Some("R"), a.getId, active = false, rates = Round.ratesById(5)))
    if (criteria.nonEmpty) DB.localTx(implicit s => RoundCriterion.updateIn(round.getId, criteria) must beRight)
    roundDao.findById(round.getId).get
  }

  private def request[A](r: FakeRequest[A], email: String, contest: Long): FakeRequest[A] =
    r.withSession(Secured.UserName -> email, Secured.CurrentContestId -> contest.toString)
      .withHeaders(ACCEPT -> "text/html")

  private def get(app: Application, email: String, contest: Long, path: String): Future[Result] =
    route(app, request(FakeRequest(GET, path), email, contest).withCSRFToken).get

  private def post(app: Application, email: String, contest: Long, path: String, body: (String, String)*)
      : Future[Result] =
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

  /** Where a given-out round's criteria are: "Jurors and voting", its Rating section (part 3 of
    * docs/plans/2026-12-04-jurors-and-voting.md; the round form of a round given out has no rating).
    */
  private def jurorsPath(r: Round): String = s"/admin/rounds/${r.getId}/jurors"

  /** The Rating section's fields: the rating as stored, with `extra` replacing or adding. */
  private def rating(r: Round, extra: (String, String)*): Seq[(String, String)] = {
    val base = RatingChoice.fields(r.rates.id).toSeq
    base.filterNot(f => extra.exists(_._1 == f._1)) ++ extra
  }

  /** The round form's fields for an existing round of contest A, with `extra` replacing or adding. */
  private def edit(r: Round, extra: (String, String)*): Seq[(String, String)] = {
    val base = Seq("id" -> r.getId.toString, "number" -> r.number.toString, "name" -> "R",
      "contest" -> r.contestId.toString,
      "roles" -> "jury", "distribution" -> "0", "rates" -> r.rates.id.toString, "minMpx" -> "No", "minSize" -> "No",
      "mediaType" -> "all")
    base.filterNot(f => extra.exists(_._1 == f._1)) ++ extra
  }

  "with criteria turned off, the round form" should {

    "offer a new round no criteria and no catalogue link, not even after a criteria round" in {
      offApp { app =>
        val f = fixture()
        val a = f.a
        val fresh = criteriaOf(page(app, f.email("admin"), a.getId, s"/admin/rounds/new?contestId=${a.getId}"))
        // the contest's latest round has criteria: a new round is not prefilled with them
        inReview(a, Seq(6L, 7L))
        val after = page(app, f.email("admin"), a.getId, s"/admin/rounds/new?contestId=${a.getId}")
        (fresh === noCriteria) and (criteriaOf(after) === noCriteria) and
          (after.select("input[name=halfStar]").asScala.map(_.attr("value")).toSeq === Seq("false"))
      }
    }

    "ignore criteria posted for a new round: created without them" in {
      offApp { app =>
        val f = fixture()
        val a = f.a
        val result = post(app, f.email("admin"), a.getId, "/admin/rounds/save",
          RoundFormSource.withSource(Seq(
            "number" -> "1", "name" -> "Posted", "contest" -> a.getId.toString, "roles" -> "jury", "rates" -> "10",
            "minMpx" -> "", "minSize" -> "", "mediaType" -> "all", "criteriaShown" -> "true",
            "criteria[0]" -> "8", "criteria[1]" -> "6")): _*)
        val code = status(result)
        val round = Round.findByContest(a.getId).find(_.name.contains("Posted"))
        (code === SEE_OTHER) and (round.map(_.rates.id) must beSome(10)) and
          (round.map(stored) must beSome(beEmpty[Seq[Long]])) and
          (round.map(_.hasCriteria) must beSome(false))
      }
    }

    "list a round's own criteria read only, with why, and keep them when the section posts others" in {
      offApp { app =>
        val f = fixture()
        val a = f.a
        val round = distributed(a, Seq(6L, 7L))
        val doc = page(app, f.email("admin"), a.getId, jurorsPath(round))
        val (section, selects, hidden, links, listed) = criteriaOf(doc)
        val result = post(app, f.email("admin"), a.getId, s"${jurorsPath(round)}/rating",
          rating(round, "criteriaShown" -> "true", "criteria[0]" -> "8"): _*)
        (section === 1) and (selects === 0) and (hidden === 0) and (links === 0) and
          (listed === Seq("Technical quality", "Usefulness for Wikipedia")) and
          (doc.select("#round-criteria-locked").text === OffNote) and
          (status(result) === SEE_OTHER) and (stored(round) === Seq(6L, 7L))
      }
    }

    "ignore criteria posted with a re-apply: a round's own kept, a round without them given none" in {
      offApp { app =>
        val f = fixture()
        val a = f.a
        val own = inReview(a, Seq(6L, 7L))
        val without = inReview(a, Nil)
        def reapply(r: Round) = status(post(app, f.email("admin"), a.getId, "/admin/rounds/save",
          edit(r,
            "reapply" -> "true", "criteriaShown" -> "true", "criteria[0]" -> "8", "criteria[1]" -> "1"): _*))
        val codes = Seq(reapply(own), reapply(without))
        (codes === Seq(SEE_OTHER, SEE_OTHER)) and (stored(own) === Seq(6L, 7L)) and (stored(without) must beEmpty)
      }
    }

    "still list a round's own criteria when its save is refused and the section shown again" in {
      offApp { app =>
        val f = fixture()
        val a = f.a
        val round = distributed(a, Seq(6L, 7L))
        // a highest rate out of range: the section's own error, the page shown again with the posted values
        val result = post(app, f.email("admin"), a.getId, s"${jurorsPath(round)}/rating",
          rating(round, "maxRate" -> "99", "criteriaShown" -> "true", "criteria[0]" -> "8"): _*)
        val code = status(result)
        val (section, selects, hidden, links, listed) = criteriaOf(Jsoup.parse(contentAsString(result)))
        (code === BAD_REQUEST) and (section === 1) and (selects === 0) and (hidden === 0) and (links === 0) and
          (listed === Seq("Technical quality", "Usefulness for Wikipedia")) and (stored(round) === Seq(6L, 7L))
      }
    }

    "leave a rated round without criteria with no criteria section, its worst mark offered" in {
      offApp { app =>
        val f = fixture()
        val a = f.a
        val round = distributed(a, Nil)
        val doc = page(app, f.email("admin"), a.getId, jurorsPath(round))
        (criteriaOf(doc) === noCriteria) and (doc.select("#round-worst-mark input[name=worstMark]").size === 1)
      }
    }
  }

  "with criteria turned off, the jurors form" should {

    "offer no criteria and no catalogue link, and Distribute ignore posted criteria" in {
      offApp { app =>
        val f = fixture()
        val (a, jurors) = (f.a, f.jurors)
        val round = inReview(a, Nil)
        val doc = page(app, f.email("admin"), a.getId, s"/admin/rounds/${round.getId}/jurors")
        val result = post(app, f.email("admin"), a.getId, s"/admin/rounds/${round.getId}/distribute",
          "jurorsShown" -> "true", "jurors[0]" -> jurors.head.getId.toString, "distribution" -> "0", "rates" -> "5",
          "averageRule" -> "rated", "criteriaShown" -> "true", "criteria[0]" -> "1")
        (doc.select("#round-jurors-form select#voteType").size === 1) and (criteriaOf(doc) === noCriteria) and
          (status(result) === SEE_OTHER) and (stored(round) must beEmpty) and
          (Round.findById(round.getId).map(_.rates.id) must beSome(5))
      }
    }

    "list a round's own criteria while a later round takes its files (its rating locked)" in {
      offApp { app =>
        val f = fixture()
        val a = f.a
        val round = inReview(a, Seq(1L, 4L))
        TestData.insertRound(Round(None, round.number + 1, Some("Later"), a.getId, previous = Some(round.getId.toString)))
        val doc = page(app, f.email("admin"), a.getId, s"/admin/rounds/${round.getId}/jurors")
        val (section, selects, hidden, links, listed) = criteriaOf(doc)
        (doc.select("select#voteType[disabled]").size === 1) and (section === 1) and (selects === 0) and
          (hidden === 0) and (links === 0) and (listed === Seq("Scientific value", "Aesthetics")) and
          (doc.select("#round-criteria-locked").text === OffNote)
      }
    }

    "list a round's own criteria read only, and Distribute keep them" in {
      offApp { app =>
        val f = fixture()
        val (a, jurors) = (f.a, f.jurors)
        val round = inReview(a, Seq(1L, 4L))
        val doc = page(app, f.email("admin"), a.getId, s"/admin/rounds/${round.getId}/jurors")
        val (section, selects, hidden, links, listed) = criteriaOf(doc)
        val result = post(app, f.email("admin"), a.getId, s"/admin/rounds/${round.getId}/distribute",
          "jurorsShown" -> "true", "jurors[0]" -> jurors.head.getId.toString, "distribution" -> "0", "rates" -> "5",
          "criteriaShown" -> "true", "criteria[0]" -> "8")
        (section === 1) and (selects === 0) and (hidden === 0) and (links === 0) and
          (listed === Seq("Scientific value", "Aesthetics")) and
          (doc.select("#round-criteria-locked").text === OffNote) and
          (status(result) === SEE_OTHER) and (stored(round) === Seq(1L, 4L))
      }
    }
  }

  "with criteria turned off, a round with criteria being set up" should {

    val VoteTypeHeld =
      "The vote type stays Rating: the round has criteria, and while criteria are turned off a round " +
        "can’t get them back once they are dropped. The highest rate can still change."

    /** The vote type's select: read only (disabled, its value posted by a hidden input), and the box's. */
    def controls(doc: Document): (Boolean, Boolean) =
      (doc.select("select#voteType[disabled]").size == 1, doc.select("input#maxRate[readonly]").size == 1)

    "keep its list on the jurors form when a refused rating shows the form again" in {
      offApp { app =>
        val f = fixture()
        val (a, jurors) = (f.a, f.jurors)
        val round = inReview(a, Seq(1L, 4L))
        val result = post(app, f.email("admin"), a.getId, s"/admin/rounds/${round.getId}/distribute",
          "jurorsShown" -> "true", "jurors[0]" -> jurors.head.getId.toString, "distribution" -> "0",
          "voteType" -> "rated", "maxRate" -> "99")
        val code = status(result)
        val doc = Jsoup.parse(contentAsString(result))
        (code === BAD_REQUEST) and (criteriaOf(doc)._5 === Seq("Scientific value", "Aesthetics")) and
          (doc.select("#round-worst-mark").size === 1) and (controls(doc) === ((true, false))) and
          (stored(round) === Seq(1L, 4L)) and (Round.findById(round.getId).map(_.rates.id) must beSome(5))
      }
    }

    "hold Rating on the jurors form, saying why, ignoring another vote type and taking a highest rate" in {
      offApp { app =>
        val f = fixture()
        val (a, jurors) = (f.a, f.jurors)
        val binary = inReview(a, Seq(1L, 4L))
        val doc = page(app, f.email("admin"), a.getId, s"/admin/rounds/${binary.getId}/jurors")
        def distribute(r: Round, rating: (String, String)*) = status(post(app, f.email("admin"), a.getId,
          s"/admin/rounds/${r.getId}/distribute",
          Seq("jurorsShown" -> "true", "jurors[0]" -> jurors.head.getId.toString,
            "distribution" -> "0") ++ rating: _*))
        val toBinary = distribute(binary, "voteType" -> "binary")
        val tenStars = inReview(a, Seq(6L))
        val toTen = distribute(tenStars, "voteType" -> "rated", "maxRate" -> "10")
        def rates(r: Round) = Round.findById(r.getId).map(_.rates.id)
        (controls(doc) === ((true, false))) and (doc.text must contain(VoteTypeHeld)) and
          (toBinary === SEE_OTHER) and (rates(binary) must beSome(5)) and (stored(binary) === Seq(1L, 4L)) and
          (toTen === SEE_OTHER) and (rates(tenStars) must beSome(10)) and (stored(tenStars) === Seq(6L))
      }
    }

    "hold Rating in a round form's save and its re-apply (an older page's), ignoring another vote type, taking a highest rate" in {
      offApp { app =>
        val f = fixture()
        val a = f.a
        val saved = inReview(a, Seq(6L, 7L))
        val reapplied = inReview(a, Seq(6L, 7L))
        val stars = inReview(a, Seq(6L, 7L))
        val doc = page(app, f.email("admin"), a.getId, s"/admin/rounds/${saved.getId}/rules")
        def save(r: Round, extra: (String, String)*) =
          status(post(app, f.email("admin"), a.getId, "/admin/rounds/save", edit(r, extra: _*): _*))
        val codes =
          Seq(save(saved, "voteType" -> "binary"), save(reapplied, "voteType" -> "comments", "reapply" -> "true"),
            save(stars, "voteType" -> "rated", "maxRate" -> "7"))
        def rates(r: Round) = Round.findById(r.getId).map(_.rates.id)
        // its form has no vote type (the jurors form's: the setup steps plan D1), the stored one posted hidden
        (doc.select("select#voteType").size === 0) and
          (doc.select("input[type=hidden]#voteType").attr("value") === "rated") and
          (codes === Seq(SEE_OTHER, SEE_OTHER, SEE_OTHER)) and
          (Seq(saved, reapplied, stars).map(rates) === Seq(Some(5), Some(5), Some(7))) and
          forall(Seq(saved, reapplied, stars))(r => stored(r) === Seq(6L, 7L))
      }
    }

    "leave a rated round without criteria free to change its vote type" in {
      offApp { app =>
        val f = fixture()
        val a = f.a
        val round = inReview(a, Nil)
        val doc = page(app, f.email("admin"), a.getId, s"/admin/rounds/${round.getId}/jurors")
        val code =
          status(post(app, f.email("admin"), a.getId, "/admin/rounds/save", edit(round, "voteType" -> "binary"): _*))
        (controls(doc) === ((false, false))) and (doc.text must not(contain(VoteTypeHeld))) and (code === SEE_OTHER) and
          (Round.findById(round.getId).map(_.rates.id) must beSome(1))
      }
    }
  }

  "with criteria turned off, the catalogue" should {

    "answer 404 to an admin and root, adding nothing" in {
      offApp { app =>
        val f = fixture()
        val a = f.a
        // a name of the example's own: the catalogue is the database's, other examples' criteria stay (testing §2.1a)
        val name = Unique.name("Composition")
        val answers = Seq("admin", "root").map(f.email).map { email =>
          (status(get(app, email, a.getId, s"/admin/criteria?contestId=${a.getId}")),
            status(post(app, email, a.getId, "/admin/criteria", "name" -> name)))
        }
        (answers === Seq((NOT_FOUND, NOT_FOUND), (NOT_FOUND, NOT_FOUND))) and
          (CriterionJdbc.all().map(_.fallbackName) must not(contain(name)))
      }
    }

    "refuse as before a juror, an organizer, an inactive member, another contest's admin (403) and a signed-out visitor (to sign in)" in {
      offApp { app =>
        val f = fixture()
        val a = f.a
        // names of the example's own: the catalogue is the database's, other examples' criteria stay (testing §2.1a)
        val (name, signedOutName) = (Unique.name("Composition"), Unique.name("X"))
        val refused = Seq("juror1", "organizer", "inactive").map(f.email).map { email =>
          (status(get(app, email, a.getId, "/admin/criteria")),
            status(post(app, email, a.getId, "/admin/criteria", "name" -> name)))
        }
        val otherContest = status(get(app, f.email("admin"), a.getId, s"/admin/criteria?contestId=${f.b.getId}"))
        val signedOut = route(app,
          FakeRequest(POST, "/admin/criteria").withFormUrlEncodedBody("name" -> signedOutName)
            .withHeaders(ACCEPT -> "text/html").withCSRFToken)
          .get
        (refused === Seq.fill(3)((FORBIDDEN, FORBIDDEN))) and (otherContest === FORBIDDEN) and
          (status(signedOut) === SEE_OTHER) and
          (CriterionJdbc.all().map(_.fallbackName) must not(containAnyOf(Seq(name, signedOutName))))
      }
    }
  }

  "with criteria turned off, the Round info page" should {

    "have no criteria row for a rated round without criteria" in {
      offApp { app =>
        val f = fixture()
        val a = f.a
        val round = inReview(a, Nil)
        // Round info's rating: an organizer's on Statistics since design D's step 5 (question B5): the file score and the
        // rating line, no criteria in it
        val info = page(app, f.email("organizer"), a.getId, s"/roundstat/${round.getId}")
        (info.select("#round-average-rule").size === 1) and (info.select("#round-stat-rating").size === 1) and
          (info.select("#round-stat-rating [data-field=criteria]").size === 0)
      }
    }
  }

  "with criteria turned off, an existing criteria round" should {

    /** A running criteria round of Scientific value and Aesthetics, 1-10, its jurors with a vote per file. */
    def running(f: F): Round = {
      val (a, jurors) = (f.a, f.jurors)
      val round =
        TestData.insertRound(Round(None, 1, Some("Criteria round"), contestId = a.getId, rates = Round.ratesById(10),
          active = true, criterionIds = Seq(1L, 4L)))
      TestData.addRoundUsers(round, jurors.map(j => RoundUser(round.getId, j.getId, "jury", active = true)))
      TestData.insertVotes(for (j <- jurors; image <- f.images) yield Vote(image, j, round, rate = 0))
      roundDao.findById(round.getId).get
    }

    "still be voted per criterion in the large view, and show its criteria to its juror" in {
      offApp { app =>
        val f = fixture()
        val (a, jurors) = (f.a, f.jurors)
        val round = running(f)
        val juror = jurors.head
        val view = page(app, juror.email, a.getId,
          s"/large/round/${round.getId}/user/${juror.getId}/pageid/${f.images(0).pageId}")
        // the vote form, its field naming the page's rating, the round's (every vote names it)
        val vote = status(post(app, juror.email, a.getId,
          s"/large/round/${round.getId}/pageid/${f.images(0).pageId}/select/7?criteria=1",
          LargeViewController.RatesField -> round.rates.id.toString))
        val stored = VoteJdbc.findBy(f.images(0).pageId, juror.getId, round.getId).map(v =>
          CriteriaRate.getRates(v.getId).map(_.rate))
        (view.select(".large-side .wlx-criterion-name").asScala.map(_.text).toSeq ===
          Seq("Scientific value", "Aesthetics")) and
          (vote === SEE_OTHER) and (stored must beSome(Seq(7)))
      }
    }

    "be voted per criterion in its juror's gallery (selectWS)" in {
      offApp { app =>
        val f = fixture()
        val (a, jurors) = (f.a, f.jurors)
        val round = running(f)
        val juror = jurors.head
        val vote = status(route(app,
          FakeRequest(POST,
            s"/rate/round/${round.getId}/pageid/${f.images(1).pageId}/select/8?criteria=4&rates=${round.rates.id}")
            .withSession(Secured.UserName -> juror.email, Secured.CurrentContestId -> a.getId.toString)
            .withHeaders("X-Requested-With" -> "XMLHttpRequest").withCSRFToken)
          .get)
        val rates = VoteJdbc.findBy(f.images(1).pageId, juror.getId, round.getId).map(v =>
          CriteriaRate.getRates(v.getId).map(_.rate))
        (vote === OK) and (rates must beSome(Seq(8)))
      }
    }

    "show its results and criteria on the file list, on Jurors and voting with the note that criteria are turned off, and on Statistics' rating line, read only" in {
      offApp { app =>
        val f = fixture()
        val (a, jurors) = (f.a, f.jurors)
        val round = running(f)
        val list = page(app, f.email("organizer"), a.getId, s"/filelist/round/${round.getId}/user/0/page/1")
        // its criteria where a given-out round's are changed: Jurors and voting (part 3)
        val form = page(app, f.email("admin"), a.getId, jurorsPath(round))
        // Round info's criteria: an organizer's on Statistics' rating line, an admin's (with the note) on Jurors and voting's
        // Rating section since design D's step 5 (question B5)
        val info = page(app, f.email("organizer"), a.getId, s"/roundstat/${round.getId}")
        val (_, selects, hidden, links, listed) = criteriaOf(form)
        (list.select("thead th").asScala.map(_.text).toSeq must containAllOf(Seq("Scientific value", "Aesthetics"))) and
          (selects === 0) and (hidden === 0) and (links === 0) and
          (listed === Seq("Scientific value", "Aesthetics")) and
          (info.select("#round-stat-rating [data-field=criteria]").text must contain("Scientific value")) and
          (info.text must not(contain(OffNote))) and
          (form.select("#round-jurors-rating").text must contain(OffNote)) and
          (info.select("select[name^=criteria], a[href^='/admin/criteria']").size === 0)
      }
    }
  }
}
