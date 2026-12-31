package controllers
package round.edit.settings

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.imports.DeletedFiles
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.TestData
import testkit.TestData.{addToContestCategory, member}
import testkit.{AuthzCast, RoundFormSource, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.{ContestJury, CriteriaRate, Criterion}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A criteria round's criteria (C2, V83): chosen from the global catalogue in the round form,
  * written with a new round, prefilled from the contest's latest criteria round; once the round is
  * given out, in the Rating section of "Jurors and voting" (part 3 of
  * docs/plans/2026-12-04-jurors-and-voting.md: the round form of a round given out has no rating),
  * changed freely while the round is stopped and without votes, read only once it is started. Which criteria a save
  * takes for which vote type is `services.round.RatingEditSpec`'s; here a yes/no round's are refused once, those of a
  * legacy criteria round of V83. The catalogue: listed and added to by root and the admins of the session's contest.
  * Refusals: a juror, an organizer, another contest's admin (403, nothing written), no CSRF token.
  *
  * The catalogue is the database's one, beside other examples' criteria: an example reads the shipped ones (the first
  * rows, by id), its own by their names ([[Unique.name]]: a criterion's name is unique), the criteria rates of its own
  * rounds and the criteria its accounts added (testing practices §2.1a).
  */
class RoundCriteriaSpec extends ScopedAppDbSpec {

  /** What [[fixture]] made: contests A and B, A's jurors, the cast and the juror of A who is B's admin. */
  private final case class Fixture(a: ContestJury, b: ContestJury, jurors: Seq[User], cast: AuthzCast, both: User) {
    def parts: (ContestJury, ContestJury, Seq[User]) = (a, b, jurors)

    /** The email of the cast's account of that name ("admin", "root", "juror1", "organizer", "other-admin"). */
    def email(name: String): String = cast.email(name)
  }

  /** Contest A with an admin, an organizer, two jurors and four files in its category, a
    * juror who is also contest B's admin; contest B with its own admin; a root.
    */
  private def fixture(): Fixture = {
    val a = TestData.insertContest("WLE", 2024, "Ukraine")
    val b = TestData.insertContest("WLM", 2024, "Poland")
    TestDb.setSource(a.getId, Some("Category:WLE images"))
    val cast = AuthzCast(a.getId, b.getId, jurors = Seq("juror1", "juror2"), tag = Unique.tag())
    val jurors = cast.create().jurors
    val both = member(Unique.email("both"), "jury", a.getId)
    TestData.addMembership(both.getId, b.getId, "admin")
    val images = TestData.newFiles(4)(i => s"12-345-$i")
    addToContestCategory(a.getId, images)
    Fixture(a, b, jurors, cast, both)
  }

  private def session[A](r: FakeRequest[A], email: String, contest: Long): FakeRequest[A] =
    r.withSession(Secured.UserName -> email, Secured.CurrentContestId -> contest.toString)

  private def page(app: Application, email: String, contest: Long, url: String): Future[Result] =
    route(app, session(FakeRequest(GET, url), email, contest).withHeaders(ACCEPT -> "text/html").withCSRFToken).get

  /** The round form as the browser posts it: a new round (no `id`) of the jurors, or an edit. */
  private def roundForm(contest: Long, jurors: Seq[User], criteria: Seq[Long], rates: Int = 10,
      id: Option[Long] = None, name: String = "Criteria", shown: Boolean = true): Seq[(String, String)] =
    Seq("number" -> "0", "name" -> name, "contest" -> contest.toString, "roles" -> "jury",
      "distributeAfter" -> "true", "distribution" -> "0", "rates" -> rates.toString, "minMpx" -> "", "minSize" -> "",
      "mediaType" -> "all") ++
      id.map("id" -> _.toString) ++
      jurors.zipWithIndex.map { case (u, i) => s"jurors[$i]" -> u.getId.toString } ++
      (if (shown) Seq("criteriaShown" -> "true") else Nil) ++
      // the ten selects, the empty ones posted too
      (0 until math.max(Criterion.MaxPerRound, criteria.size)).map(i =>
        s"criteria[$i]" -> criteria.lift(i).fold("")(_.toString))

  private def save(app: Application, email: String, contest: Long, body: Seq[(String, String)]): Future[Result] =
    route(app,
      session(FakeRequest(POST, "/admin/rounds/save"), email, contest)
        .withHeaders(ACCEPT -> "text/html").withFormUrlEncodedBody(RoundFormSource.withSource(body): _*).withCSRFToken)
      .get

  /** The Rating section's fields of a round given out: its rating as stored, its criteria selects (`shown`), `extra`. */
  private def ratingForm(round: Round, criteria: Seq[Long], shown: Boolean = true,
      extra: Seq[(String, String)] = Nil): Seq[(String, String)] =
    RatingChoice.fields(round.rates.id).toSeq ++ (if (shown) Seq("criteriaShown" -> "true") else Nil) ++
      (if (shown) (0 until math.max(Criterion.MaxPerRound, criteria.size)).map(i =>
         s"criteria[$i]" -> criteria.lift(i).fold("")(_.toString))
       else Nil) ++ extra

  /** The Rating section's save of a round given out. */
  private def saveRating(app: Application, email: String, contest: Long, round: Round,
      body: Seq[(String, String)]): Future[Result] =
    route(app,
      session(FakeRequest(POST, s"/admin/rounds/${round.getId}/jurors/rating"), email, contest)
        .withHeaders(ACCEPT -> "text/html").withFormUrlEncodedBody(body: _*).withCSRFToken)
      .get

  /** Where a given-out round's criteria are shown: "Jurors and voting". */
  private def jurorsPage(app: Application, email: String, contest: Long, round: Round): Future[Result] =
    page(app, email, contest, s"/admin/rounds/${round.getId}/jurors")

  private def criteriaOf(round: Long): Seq[Long] = RoundCriterion.idsOf(round)
  private def hasCriteria(round: Long): Option[Boolean] = roundDao.findById(round).map(_.hasCriteria)

  /** The criteria rates of the round's votes. */
  private def ratesOf(round: Long): Long =
    sql"""SELECT COUNT(*) FROM criteria_rate cr JOIN vote v ON v.id = cr.vote_id
         WHERE v.round_id = $round""".map(_.long(1)).single().get

  /** A criterion name of the example's own: the catalogue's names are unique. */
  private def own(name: String): String = Unique.name(name)

  /** A criteria round of the jurors over the contest's files, as the form creates it (held in
    * review) and its jurors form distributes it.
    */
  private def created(app: Application, contest: ContestJury, jurors: Seq[User], criteria: Seq[Long])(
      implicit f: Fixture): Round = {
    status(save(app, f.email("admin"), contest.getId, roundForm(contest.getId, jurors, criteria))) === SEE_OTHER
    val round = roundDao.findByContest(contest.getId).last
    status(route(app,
      session(FakeRequest(POST, s"/admin/rounds/${round.getId}/distribute"), f.email("admin"),
        contest.getId).withHeaders(ACCEPT -> "text/html").withFormUrlEncodedBody(
        Seq("jurorsShown" -> "true", "distribution" -> "0") ++
          jurors.zipWithIndex.map { case (u, i) => s"jurors[$i]" -> u.getId.toString }: _*)
        .withCSRFToken)
      .get) === SEE_OTHER
    roundDao.findById(round.getId).get
  }

  /** The round stopped (or started) as setRound does: a stopped round without a vote has its
    * criteria editable, a running one not.
    */
  private def setActive(round: Round, active: Boolean): Round = {
    TestData.setRoundActive(round.getId, active)
    roundDao.findById(round.getId).get
  }

  /** The refusal of a started round's criteria change, and its form's help line. */
  private val Locked = "The round's criteria can't be changed while it is running or once it has votes."

  /** The page's text (entities decoded: the apostrophes are escaped in its HTML). */
  private def textOf(result: Future[Result]): String = Jsoup.parse(contentAsString(result)).text

  /** The selected value of each criteria select, by position. */
  private def selected(html: String): Seq[String] = {
    val doc = Jsoup.parse(html)
    (0 until doc.select("select[name^=criteria]").size).map { i =>
      doc.select(s"select[name='criteria[$i]'] option[selected]").asScala.headOption.fold("")(_.attr("value"))
    }
  }

  "the round form [A-01]" should {

    "create a criteria round with its criteria in their order, distributed without rates" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val round = created(app, a, jurors, Seq(8L, 6L, 7L))
        criteriaOf(round.getId) === Seq(8L, 6L, 7L)
        hasCriteria(round.getId) must beSome(true)
        VoteJdbc.byRound(round.getId).size === 8
        ratesOf(round.getId) === 0L
      }
    }

    "create a round without criteria with the selects left empty" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val round = created(app, a, jurors, Nil)
        criteriaOf(round.getId) must beEmpty
        hasCriteria(round.getId) must beSome(false)
      }
    }

    "create a round of one criterion and one of ten, the bounds of 1 to 10 (0: none)" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val one = created(app, a, jurors, Seq(6L))
        (criteriaOf(one.getId), hasCriteria(one.getId)) === ((Seq(6L), Some(true)))
        val custom = CriterionJdbc.add(own("Composition"), None).toOption.get.id
        val ten = (1L to 9L) :+ custom
        val tenRound = created(app, a, jurors, ten)
        criteriaOf(tenRound.getId) === ten
      }
    }

    "refuse criteria in a binary round, eleven, one twice, or one not in the catalogue, creating nothing" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val custom = Seq("Composition", "Lighting").map(n => CriterionJdbc.add(own(n), None).toOption.get.id)
        val refusals = Seq(
          roundForm(a.getId, jurors, Seq(6L, 7L), rates = 1) -> "Criteria are for rated rounds only.",
          roundForm(a.getId, jurors, Seq(6L), rates = 1) -> "Criteria are for rated rounds only.",
          roundForm(a.getId, jurors, (1L to 9L) ++ custom) -> "Choose 1 to 10 criteria, or none.",
          roundForm(a.getId, jurors, Seq(6L, 6L)) -> "Choose each criterion once.",
          roundForm(a.getId, jurors, Seq(6L, 12345L)) -> "Choose criteria from the catalogue.",
          (roundForm(a.getId, jurors, Nil).filterNot(_._1.startsWith("criteria[")) ++
            (0 to 10).map(i => s"criteria[$i]" -> (if (i < 9) (i + 1).toString else "x"))) ->
            "Choose 1 to 10 criteria, or none."
        )
        forall(refusals) { case (body, message) =>
          val result = save(app, f.email("admin"), a.getId, body)
          status(result) === BAD_REQUEST
          contentAsString(result) must contain(message)
        }
        roundDao.findByContest(a.getId) must beEmpty
      }
    }

    "prefill a new round's criteria and rating from the contest's latest round, if it has criteria (U3)" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val first = created(app, a, jurors, Seq(9L, 6L))
        val custom = CriterionJdbc.add(own("Composition"), None).toOption.get
        val html = contentAsString(page(app, f.email("admin"), a.getId, s"/admin/rounds/new?contestId=${a.getId}"))
        val newForm = Jsoup.parse(html)
        newForm.select("input[name^=criteria][name!=criteriaShown]").asScala.map(_.attr("value")).toSeq === Seq("9", "6")
        (newForm.select("input#voteType[type=hidden]").attr("value") === "rated") and
          (newForm.select("input#maxRate[type=hidden]").attr("value") === "10")
        newForm.select("select[name^=criteria]").size === 0

        // the latest round without criteria: none prefilled
        status(save(app, f.email("admin"), a.getId, roundForm(a.getId, jurors, Nil, rates = 1))) === SEE_OTHER
        val next = contentAsString(page(app, f.email("admin"), a.getId, s"/admin/rounds/new?contestId=${a.getId}"))
        selected(next).forall(_.isEmpty) must beTrue
        // a given-out round's own, on Jurors and voting (stopped: running, they would be read only)
        setActive(first, active = false)
        selected(contentAsString(jurorsPage(app, f.email("admin"), a.getId, first))).take(2) === Seq("9", "6")
        custom.messageKey === Criterion.customKey(custom.id)
      }
    }

    "open the round form's reference links in a new tab and the round's own pages in the same tab [D2, 2026-12-02]" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (contest, _, jurors) = f.parts
        val saved = created(app, contest, jurors, Seq(9L, 6L))
        val newUrl = s"/admin/rounds/new?contestId=${contest.getId}"
        val newForm = Jsoup.parse(contentAsString(page(app, f.email("admin"), contest.getId, newUrl)))
        setActive(saved, active = false)
        val editForm = Jsoup.parse(contentAsString(page(app, f.email("admin"), contest.getId,
          s"$newUrl&id=${saved.getId}")))
        // a given-out round's criteria and their catalogue: on Jurors and voting, its Rating section (part 3)
        val rating = Jsoup.parse(contentAsString(jurorsPage(app, f.email("admin"), contest.getId, saved)))
        def pageLinks(doc: Document) =
          doc.select("#round-form a[href], #round-rating-save a[href]").asScala.filterNot(
            _.attr("href").startsWith("#")).toSeq
        // the round's own pages (Cancel, its review page, jurors per file, the source edit): the form's draft keeps its
        // unsaved changes and asks before leaving (round-form-draft.js); reference pages (the criteria catalogue, the
        // guide) in a new tab
        val (own, reference) = (pageLinks(newForm) ++ pageLinks(editForm) ++ pageLinks(rating))
          .partition(a => a.attr("href").startsWith("/admin/rounds") || a.attr("href").startsWith("/roundstat"))

        (reference.exists(_.attr("href").startsWith("/admin/criteria")) must beTrue) and
          (reference.filterNot(a => a.attr("target") == "_blank" && a.attr("rel").split(" ").contains("noopener"))
            .map(_.attr("href")) must beEmpty) and
          (own.exists(_.id() == "round-form-cancel") must beTrue) and
          (own.filter(_.hasAttr("target")).map(_.attr("href")) must beEmpty) and
          (newForm.select("#round-form a[data-bs-toggle=collapse][target]").size === 0)
      }
    }

    "change a stopped round's criteria freely before its first vote, also to none" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val round = setActive(created(app, a, jurors, Seq(6L, 7L)), active = false)
        def edit(criteria: Seq[Long]) = saveRating(app, f.email("admin"), a.getId, round, ratingForm(round, criteria))
        status(edit(Seq(7L, 9L, 6L))) === SEE_OTHER
        criteriaOf(round.getId) === Seq(7L, 9L, 6L)
        status(edit(Nil)) === SEE_OTHER
        criteriaOf(round.getId) must beEmpty
        hasCriteria(round.getId) must beSome(false)
        status(edit(Seq(8L, 9L))) === SEE_OTHER
        criteriaOf(round.getId) === Seq(8L, 9L)
        hasCriteria(round.getId) must beSome(true)
      }
    }

    "leave an existing round's criteria as they are when the form has none of its selects" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val round = created(app, a, jurors, Seq(6L, 7L))
        status(save(app, f.email("admin"), a.getId,
          roundForm(a.getId, jurors, Nil, id = round.id, name = "Renamed", shown = false))) === SEE_OTHER
        criteriaOf(round.getId) === Seq(6L, 7L)
        roundDao.findById(round.getId).flatMap(_.name) must beSome("Renamed")
      }
    }

    "refuse any change of a round's criteria once it has votes, a replacement in its place too, nothing saved" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val round = setActive(created(app, a, jurors, Seq(6L, 7L)), active = false)
        val votes = VoteJdbc.byRound(round.getId).filter(_.juryId == jurors.head.getId).sortBy(_.pageId)
        CriteriaRate.updateRate(votes.head.getId, 6L, 3) must beTrue
        CriteriaRate.updateRate(votes.head.getId, 7L, 4) must beTrue
        def edit(criteria: Seq[Long], rule: String) =
          saveRating(app, f.email("admin"), a.getId, round,
            ratingForm(round, criteria, extra = Seq("averageRule" -> rule)))
        def rates(voteId: Long) = CriteriaRate.getRates(voteId).map(r => r.criterionId -> r.rate).toMap

        // added, moved, replaced in its place, both replaced, one, none (no longer a criteria round): with a score rule
        // that is not saved either
        forall(Seq(Seq(6L, 7L, 8L), Seq(7L, 6L), Seq(6L, 9L), Seq(8L, 9L), Seq(6L), Nil)) { criteria =>
          val result = edit(criteria, rule = "sum")
          status(result) === CONFLICT
          textOf(result) must contain(Locked)
          criteriaOf(round.getId) === Seq(6L, 7L)
        }
        roundDao.findById(round.getId).map(_.averageRule.param) must beSome("rated")
        rates(votes.head.getId) === Map(6L -> 3, 7L -> 4)
        // the same criteria posted: the rest of the section saved
        status(edit(Seq(6L, 7L), rule = "sum")) === SEE_OTHER
        roundDao.findById(round.getId).map(_.averageRule.param) must beSome("sum")
        criteriaOf(round.getId) === Seq(6L, 7L)
      }
    }

    "be refused to a juror, an organizer, another contest's admin and a juror who is another contest's admin, nothing written" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, b, jurors) = f.parts
        val round = setActive(created(app, a, jurors, Seq(6L, 7L)), active = false)
        val users = Seq(f.email("juror1") -> a, f.email("organizer") -> a, f.email("other-admin") -> b,
          f.both.email -> a)
        forall(users) { case (email, current) =>
          status(saveRating(app, email, current.getId, round, ratingForm(round, Seq(7L, 8L, 9L)))) === FORBIDDEN
          status(save(app, email, current.getId, roundForm(a.getId, jurors, Seq(7L, 8L)))) === FORBIDDEN
        }
        criteriaOf(round.getId) === Seq(6L, 7L)
        roundDao.findByContest(a.getId).size === 1
        // root may
        status(saveRating(app, f.email("root"), a.getId, round, ratingForm(round, Seq(8L, 9L)))) === SEE_OTHER
        criteriaOf(round.getId) === Seq(8L, 9L)
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val round = TestData.insertRound(Round(None, 1, Some("Criteria"), a.getId, rates = Round.ratesById(10),
          criterionIds = Seq(6L, 7L)))
        val sessionToken = token(app)
        def post(body: (String, String)*) =
          route(app,
            FakeRequest(POST, s"/admin/rounds/${round.getId}/jurors/rating")
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> f.email("admin"), Secured.CurrentContestId -> a.getId.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(body: _*))
            .get
        val body = ratingForm(round, Seq(8L, 9L))
        status(post(body: _*)) === FORBIDDEN
        status(post(body :+ ("csrfToken" -> "forged"): _*)) === FORBIDDEN
        criteriaOf(round.getId) === Seq(6L, 7L)
        status(post(body :+ ("csrfToken" -> sessionToken): _*)) === SEE_OTHER
        criteriaOf(round.getId) === Seq(8L, 9L)
      }
    }
  }

  "a legacy criteria round (V83) the form can't create" should {

    /** The round's Rating section (it is given out: Jurors and voting, part 3) shows its criteria as stored; saved so,
      * with a new score rule, they stay and the rule is saved.
      */
    def keptOnSave(app: Application, a: ContestJury, jurors: Seq[User], round: Round)(implicit f: Fixture) = {
      val stored = criteriaOf(round.getId)
      val html = contentAsString(jurorsPage(app, f.email("admin"), a.getId, round))
      val shown = selected(html).filter(_.nonEmpty).map(_.toLong)
      val result =
        saveRating(app, f.email("admin"), a.getId, round, ratingForm(round, shown, extra = Seq("averageRule" -> "sum")))
      (shown === stored) and (status(result) === SEE_OTHER) and (criteriaOf(round.getId) === stored) and
        (roundDao.findById(round.getId).map(_.averageRule.param) must beSome("sum"))
    }

    "keep one criterion (as the form now creates too), saving the rest of its form" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        keptOnSave(app, a, jurors,
          TestData.insertRound(Round(None, 1, Some("Legacy"), a.getId,
            rates = Round.ratesById(10), criterionIds = Seq(7L))))
      }
    }

    "keep eleven criteria, all shown" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val custom = Seq("Composition", "Lighting").map(n => CriterionJdbc.add(own(n), None).toOption.get.id)
        val round = TestData.insertRound(Round(None, 1, Some("Legacy"), a.getId, rates = Round.ratesById(10),
          criterionIds = (1L to 9L) ++ custom))
        keptOnSave(app, a, jurors, round)
      }
    }

    "keep the criteria of a yes/no round with has_criteria = 1, its page without criteria" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val round = TestData.insertRound(Round(None, 1, Some("Legacy"), a.getId,
          rates = Round.binaryRound, criterionIds = Seq(6L, 7L)))
        val doc = Jsoup.parse(contentAsString(page(app, f.email("admin"), a.getId,
          s"/admin/rounds/${round.getId}/rules")))
        // saved as its page posts it: no selects, no criteriaShown
        val result = save(app, f.email("admin"), a.getId,
          roundForm(a.getId, jurors, Nil, rates = 1, id = round.id, name = "Renamed", shown = false)
            .filterNot(_._1.startsWith("criteria")))
        (doc.select("select[name^=criteria], input[name=criteriaShown]").size === 0) and
          (status(result) === SEE_OTHER) and (criteriaOf(round.getId) === Seq(6L, 7L)) and
          (roundDao.findById(round.getId).flatMap(_.name) must beSome("Renamed"))
      }
    }

    "refuse removing the criteria of a yes/no round with has_criteria = 1 by a posted criteriaShown" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val round = TestData.insertRound(Round(None, 1, Some("Legacy"), a.getId,
          rates = Round.binaryRound, criterionIds = Seq(6L, 7L)))
        // a hand-made post: the marker with every select empty, to the Rating section (the round is given out); to the
        // round form, the rating is not that form's (part 3), nor of its Name and track (task B5): dropped, the rest saved
        val result = saveRating(app, f.email("admin"), a.getId, round, ratingForm(round, Nil))
        val byForm = save(app, f.email("admin"), a.getId,
          roundForm(a.getId, jurors, Nil, rates = 1, id = round.id, name = "Renamed"))
        (status(result) === CONFLICT) and
          (contentAsString(result) must contain("Criteria are for rated rounds only.")) and
          (status(byForm) === SEE_OTHER) and (flash(byForm).get(RoundController.WarningFlash) must beNone) and
          (criteriaOf(round.getId) === Seq(6L, 7L)) and (hasCriteria(round.getId) must beSome(true)) and
          (roundDao.findById(round.getId).flatMap(_.name) must beSome("Renamed"))
      }
    }
  }

  "a rated round's criteria on Jurors and voting, once it is given out (part 3)" should {

    def editPage(app: Application, a: ContestJury, round: Round)(implicit f: Fixture) =
      Jsoup.parse(contentAsString(jurorsPage(app, f.email("admin"), a.getId, round)))

    /** Each criteria select's offered values, by position. */
    def offered(doc: Document): Seq[Seq[String]] =
      doc.select("select[name^=criteria]").asScala.toSeq.map(_.select("option").asScala.toSeq.map(_.attr("value")))

    /** The read-only criteria of a started round (its help line there): the listed names. */
    def locked(doc: Document): Option[Seq[String]] =
      Option.when(doc.select("#round-criteria-locked").size == 1)(
        doc.select("#round-criteria-list li").asScala.toSeq.map(_.text))

    def noSelects(doc: Document) =
      doc.select("select[name^=criteria], input[name=criteriaShown]").size === 0

    /** A first vote: a juror's file rated (a round without criteria) or a criterion rated. */
    def voteIn(round: Round, juror: User, criterion: Option[Long] = None): Unit = {
      val vote = VoteJdbc.byRound(round.getId).filter(_.juryId == juror.getId).minBy(_.pageId)
      criterion.fold(TestData.rateVote(vote.pageId, juror.getId, round.getId, 5): Any)(c =>
        CriteriaRate.updateRate(vote.getId, c, 3) must beTrue)
    }

    /** The Rating section posted: with its criteria selects, or, `shown = false`, as a locked section posts it (no
      * selects, no criteriaShown).
      */
    def posted(app: Application, a: ContestJury, round: Round, criteria: Seq[Long], shown: Boolean = true,
        extra: Seq[(String, String)] = Nil)(implicit f: Fixture): Future[Result] =
      saveRating(app, f.email("admin"), a.getId, round, ratingForm(round, criteria, shown, extra))

    "lock a stopped round without criteria once it has votes: no selects, a line that none can be added" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val round = setActive(created(app, a, jurors, Nil), active = false)
        voteIn(round, jurors.head)
        RoundCriterion.hasVote(round.getId, criteriaRates = false) must beTrue
        val doc = editPage(app, a, round)
        noSelects(doc)
        locked(doc) must beSome(Seq.empty[String])
        doc.select("#round-criteria-locked").text === Locked
        doc.select("#round-criteria-none").text === "It has no criteria, and none can be added."

        // saved as its section posts it, with the worst mark (no criteriaShown): saved, no criteria
        doc.select("input[name=worstMarkShown]").size === 1
        status(posted(app, a, round, Nil, shown = false,
          extra = Seq("worstMarkShown" -> "true", "worstMark" -> "true"))) === SEE_OTHER
        roundDao.findById(round.getId).map(_.worstMark) must beSome(true)
        criteriaOf(round.getId) must beEmpty

        // criteria posted anyway (an older page): refused, nothing saved
        val result = posted(app, a, round, Seq(6L, 7L), extra = Seq("worstMarkShown" -> "true"))
        status(result) === CONFLICT
        textOf(result) must contain(Locked)
        criteriaOf(round.getId) must beEmpty
        hasCriteria(round.getId) must beSome(false)
        roundDao.findById(round.getId).map(_.worstMark) must beSome(true)
      }
    }

    "lock a stopped criteria round once it has votes: its criteria listed in order, read only" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val round = setActive(created(app, a, jurors, Seq(7L, 6L)), active = false)
        // the names as the editable form offers them
        val before = editPage(app, a, round)
        val names = before.select("select[name='criteria[0]'] option").asScala.map(o => o.attr("value") -> o.text).toMap
        voteIn(round, jurors.head, Some(7L))
        val doc = editPage(app, a, round)
        noSelects(doc)
        locked(doc) must beSome(Seq(names("7"), names("6")))
        doc.select("#round-criteria-none").size === 0

        // a replacement in its place posted (an older page): refused, nothing saved, read only again
        val result = posted(app, a, round, Seq(7L, 9L), extra = Seq("averageRule" -> "sum"))
        status(result) === CONFLICT
        textOf(result) must contain(Locked)
        locked(Jsoup.parse(contentAsString(result))) must beSome(Seq(names("7"), names("6")))
        criteriaOf(round.getId) === Seq(7L, 6L)
        roundDao.findById(round.getId).map(_.averageRule.param) must beSome("rated")
        // saved as its section posts it: kept, the score rule saved
        status(posted(app, a, round, Nil, shown = false, extra = Seq("averageRule" -> "sum"))) === SEE_OTHER
        criteriaOf(round.getId) === Seq(7L, 6L)
        roundDao.findById(round.getId).map(_.averageRule.param) must beSome("sum")
      }
    }

    "lock a running round without votes (active, or frozen while active), editable again once stopped" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val round = setActive(created(app, a, jurors, Seq(6L, 7L)), active = true)
        RoundCriterion.hasVote(round.getId, criteriaRates = true) must beFalse
        val doc = editPage(app, a, round)
        noSelects(doc)
        locked(doc).map(_.size) must beSome(2)
        val result = posted(app, a, round, Seq(6L, 9L))
        status(result) === CONFLICT
        textOf(result) must contain(Locked)
        criteriaOf(round.getId) === Seq(6L, 7L)

        // frozen while active (a job reads it): still running
        TestData.setRoundActive(round.getId, false)
        sql"UPDATE round SET freeze_count = 1, active_before_freeze = 1 WHERE id = ${round.getId}".update()(AutoSession)
        RoundCriterion.started(round.getId, criteriaRates = true) must beTrue
        noSelects(editPage(app, a, round))
        status(posted(app, a, round, Seq(6L, 9L))) === CONFLICT
        criteriaOf(round.getId) === Seq(6L, 7L)

        // stopped (unfrozen), no vote: the full form, and a change taken
        sql"UPDATE round SET freeze_count = 0, active_before_freeze = 0 WHERE id = ${round.getId}".update()(AutoSession)
        val stopped = editPage(app, a, round)
        locked(stopped) must beNone
        offered(stopped).size === Criterion.MaxPerRound
        status(posted(app, a, round, Seq(6L, 9L))) === SEE_OTHER
        criteriaOf(round.getId) === Seq(6L, 9L)
      }
    }

    "show a stopped round without votes and without criteria the ten selects with their empty option" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val round = setActive(created(app, a, jurors, Nil), active = false)
        RoundCriterion.started(round.getId, criteriaRates = false) must beFalse
        val doc = editPage(app, a, round)
        val options = offered(doc)
        options.size === Criterion.MaxPerRound
        forall(options)(values => values must contain(allOf("", "6", "7")))
        doc.select("input[name=criteriaShown]").size === 1
        locked(doc) must beNone
        // all ten shown without scripts; round-form.js shows the chosen ones and the add button,
        // whose row is hidden as rendered
        doc.select("#round-criteria-selects select").size === Criterion.MaxPerRound
        doc.select("#round-criteria-selects [hidden]").size === 0
        doc.getElementById("round-criteria-selects").attr("data-remove-label") === "Remove criterion $X"
        doc.getElementById("criteria-add-row").hasAttr("hidden") must beTrue
        val add = doc.getElementById("criteria-add")
        (add.tagName, add.attr("type"), add.text) === (("button", "button", "Add criteria"))
        add.attr("data-text-more") === "Add another criterion"
      }
    }

    "show a stopped criteria round without votes the ten selects, its criteria chosen, any criterion offered" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val round = setActive(created(app, a, jurors, Seq(6L, 7L)), active = false)
        // the jurors' vote rows, not rated (rate 0, no criterion rate), are no vote
        val rows = VoteJdbc.byRound(round.getId)
        rows must not(beEmpty)
        rows.map(_.rate).distinct === Seq(0)
        ratesOf(round.getId) === 0L
        RoundCriterion.started(round.getId, criteriaRates = true) must beFalse
        val doc = editPage(app, a, round)
        selected(doc.outerHtml).take(3) === Seq("6", "7", "")
        val options = offered(doc)
        options.size === Criterion.MaxPerRound
        forall(options)(values => values must contain(allOf("", "6", "7", "8")))
        locked(doc) must beNone
      }
    }

    "count a criterion rate of a vote moved aside (vote_aside) as a vote" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val round = setActive(created(app, a, jurors, Seq(6L, 7L)), active = false)
        val vote = VoteJdbc.byRound(round.getId).filter(_.juryId == jurors.head.getId).minBy(_.pageId)
        CriteriaRate.updateRate(vote.getId, 6L, 3) must beTrue
        DB.localTx(implicit s => DeletedFiles.markDeleted(Seq(vote.pageId)))
        RoundCriterion.hasVote(round.getId, criteriaRates = true) must beTrue
        locked(editPage(app, a, round)).map(_.size) must beSome(2)
      }
    }
  }

  "a partly rated criteria vote (U5) [J-23]" should {

    "stay in the juror's Unrated list and out of the round's rated votes until every criterion is rated" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, jurors) = f.parts
        val round = created(app, a, jurors, Seq(6L, 7L))
        val juror = jurors.head
        val vote = VoteJdbc.byRound(round.getId).filter(_.juryId == juror.getId).minBy(_.pageId)
        def listed(filter: String): Boolean = {
          val html = contentAsString(page(app, juror.email, a.getId,
            s"/gallery/round/${round.getId}/user/${juror.getId}/page/1?filter=$filter"))
          // the gallery's tiles (GalleryOrderSpec's way of reading them)
          """class="wlx-tile [^"]*" data-page-id="(\d+)"""".r.findAllMatchIn(html).map(_.group(1).toLong)
            .contains(vote.pageId)
        }
        listed("unrated") must beTrue
        CriteriaRate.updateRate(vote.getId, 6L, 3) must beTrue
        (listed("unrated"), listed("rated"), VoteJdbc.byRound(round.getId).count(_.rate > 0)) === ((true, false, 0))
        CriteriaRate.updateRate(vote.getId, 7L, 4) must beTrue
        (listed("unrated"), listed("rated"), VoteJdbc.byRound(round.getId).count(_.rate > 0)) === ((false, true, 1))
      }
    }
  }

  "the criteria catalogue" should {

    def add(app: Application, email: String, contest: Long, name: String): Future[Result] =
      route(app,
        session(FakeRequest(POST, "/admin/criteria"), email, contest)
          .withHeaders(ACCEPT -> "text/html").withFormUrlEncodedBody("name" -> name).withCSRFToken)
        .get

    def catalogue: Seq[Criterion] = CriterionJdbc.all()

    /** The catalogue's criteria of these names (the example's own: [[own]]). */
    def named(names: String*): Seq[Criterion] = catalogue.filter(c => names.contains(c.fallbackName))

    /** The criteria the accounts added (`criterion.created_by`). */
    def addedBy(users: Seq[User]): Seq[Long] =
      sql"SELECT id FROM criterion WHERE created_by IN (${users.map(_.getId)})".map(_.long(1)).list()

    /** The fixture's account of this name; a name not in the cast fails (an empty list would find no criteria). */
    def cast(name: String)(implicit f: Fixture): User =
      User.findByEmail(f.email(name)).headOption.getOrElse(sys.error(s"no account '$name' in the fixture's cast"))

    /** Every account of the fixture's cast, and the juror who is contest B's admin. */
    def everyone(implicit f: Fixture): Seq[User] =
      Seq("admin", "root", "juror1", "juror2", "organizer", "other-admin").map(n => cast(n)) :+ f.both

    "list the criteria to an admin and root, the shipped ones first by name in the viewer's language, then the added" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, _) = f.parts
        val custom = CriterionJdbc.add(own("Composition"), None).toOption.get
        forall(Seq(f.email("admin"), f.email("root"))) { email =>
          val result = page(app, email, a.getId, s"/admin/criteria?contestId=${a.getId}")
          status(result) === OK
          val rows = Jsoup.parse(contentAsString(result)).select("#criteria-catalogue tbody tr").asScala.toSeq
          // the shipped ones first, by id (the others' added ones after them, the example's own among them)
          rows.take(9).map(_.attr("data-criterion-id")) === (1 to 9).map(_.toString)
          rows.drop(9).map(_.attr("data-criterion-id").toLong).forall(_ > 9) must beTrue
          rows.map(_.child(0).text) must contain("Technical quality")
          rows.find(_.attr("data-criterion-id") == custom.id.toString).map(_.child(1).text) must
            beSome(custom.fallbackName)
        }
      }
    }

    "add a criterion for an admin, under a key of its own, its name trimmed" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, _) = f.parts
        val (composition, lighting) = (own("Composition"), own("Lighting"))
        val result = add(app, f.email("admin"), a.getId, s"  $composition  ")
        status(result) === SEE_OTHER
        redirectLocation(result) must beSome("/admin/criteria")
        val Seq(added) = named(composition)
        added.messageKey === Criterion.customKey(added.id)
        sql"SELECT created_by FROM criterion WHERE id = ${added.id}".map(_.longOpt(1)).single()
          .flatten === User.findByEmail(f.email("admin")).headOption.flatMap(_.id)
        // root too
        status(add(app, f.email("root"), a.getId, lighting)) === SEE_OTHER
        named(lighting).map(_.fallbackName) === Seq(lighting)
      }
    }

    "refuse a name a criterion has (its fallback text or its name shown, any case), an empty one and a long one" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, _) = f.parts
        val shipped = catalogue.filter(_.id <= 9)
        forall(Seq("технічна ЯКІСТЬ", "technical quality", "", "   ", "x" * 256)) { name =>
          status(add(app, f.email("admin"), a.getId, name)) === BAD_REQUEST
        }
        // nothing the admin added, the shipped ones as they were
        addedBy(Seq(cast("admin"))) must beEmpty
        catalogue.filter(_.id <= 9) === shipped
        contentAsString(add(app, f.email("admin"), a.getId, "Technical Quality")) must
          contain("A criterion of this name exists.")
      }
    }

    "refuse a juror, an organizer and a juror who is another contest's admin: 403, nothing added; signed out to sign in" in {
      testDbApp { app =>
        implicit val f: Fixture = fixture()
        val (a, b, _) = f.parts
        val (composition, signedOutName) = (own("Composition"), own("X"))
        forall(Seq(f.email("juror1"), f.email("organizer"), f.both.email)) { email =>
          (status(add(app, email, a.getId, composition)) === FORBIDDEN) and
            (status(page(app, email, a.getId, "/admin/criteria")) === FORBIDDEN)
        }
        // a contest named: the user's roles there
        status(page(app, f.email("admin"), a.getId, s"/admin/criteria?contestId=${b.getId}")) === FORBIDDEN
        (named(composition) must beEmpty) and (addedBy(everyone) must beEmpty)
        val signedOut = route(app,
          FakeRequest(POST, "/admin/criteria").withFormUrlEncodedBody("name" -> signedOutName)
            .withHeaders(ACCEPT -> "text/html").withCSRFToken)
          .get
        status(signedOut) === SEE_OTHER
        named(composition, signedOutName) must beEmpty
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        implicit val f: Fixture = fixture()
        val (a, _, _) = f.parts
        val sessionToken = token(app)
        val composition = own("Composition")
        def post(body: (String, String)*) =
          route(app,
            FakeRequest(POST, "/admin/criteria")
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> f.email("admin"), Secured.CurrentContestId -> a.getId.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(RoundFormSource.withSource(body): _*))
            .get
        status(post("name" -> composition)) === FORBIDDEN
        status(post("name" -> composition, "csrfToken" -> "forged")) === FORBIDDEN
        named(composition) must beEmpty
        status(post("name" -> composition, "csrfToken" -> sessionToken)) === SEE_OTHER
        named(composition).map(_.fallbackName) === Seq(composition)
      }
    }
  }
}
