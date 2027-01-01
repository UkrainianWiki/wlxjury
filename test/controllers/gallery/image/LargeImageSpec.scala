package controllers
package gallery.image

import db.scalikejdbc._
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.libs.json.{JsArray, JsObject, JsValue, Json}
import play.api.mvc.RequestHeader
import play.api.mvc.{ControllerComponents, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, Helpers}
import play.filters.csrf.CSRF
import scalikejdbc.scalikejdbcSQLInterpolationImplicitDef
import services.{GalleryService, LocalImageCacheService}
import testkit.TestData
import testkit.Unique
import testkit.{CsrfTestApp, ScopedAppDbSpec, TestBlocking}
import ua.org.wikimedia.wlx.jury._

import scala.concurrent.Future

class LargeImageSpec extends ScopedAppDbSpec {

  /** The example's contest, round and juror (and its email), set by [[setUp]], and the page id of file 0 of its
    * [[createImages]] (file n is at `firstPageId + n`): one per example (`implicit val ex: Example = new Example`),
    * as the spec's examples run at once.
    */
  private final class Example {
    var contest: ContestJury = _
    var round: Round = _
    var user: User = _
    var email: String = _
    var firstPageId: Long = _
  }
  private def contest(implicit ex: Example): ContestJury = ex.contest
  private def round(implicit ex: Example): Round = ex.round
  private def user(implicit ex: Example): User = ex.user
  private def email(implicit ex: Example): String = ex.email
  private def firstPageId(implicit ex: Example): Long = ex.firstPageId
  private lazy val galleryService = new GalleryService
  private def controller =
    new LargeViewController(Helpers.stubControllerComponents(), galleryService, TestBlocking.votes, PoolTxRunner)

  /** File n: page id `firstPageId + n`, named and placed by n. */
  private def contestImage(n: Long)(implicit ex: Example): Image =
    Image(firstPageId + n, s"File:Image$n.jpg", None, None, 640, 480, Some(s"12-345-$n"))

  private def setUp(rates: Rates = Round.binaryRound)(implicit ex: Example): Unit = {
    ex.contest = TestData.insertContest("WLE", 2015, "Ukraine")
    ex.email = Unique.email("email")
    ex.round = TestData.insertRound(
      Round(None, 1, contestId = contest.getId, rates = rates, active = true)
    )
    ex.user = TestData.createAccount(
      User("fullname", email, None, Set("jury"), contestId = contest.id)
    )
    TestData.addRoundUsers(round, Seq(RoundUser(round.getId, user.getId, "jury", active = true)))
  }

  private def createImages(number: Long, startId: Long = 0)(implicit ex: Example): Seq[Image] = {
    ex.firstPageId = Unique.pageIds((startId + number).toInt).head
    val images = (startId until number + startId).map(contestImage)
    TestData.insertImages(images)
    images
  }

  /** The votes of `user` (else the example's juror) in `round` (else the example's) on `images`, at `rate`. */
  private def createSelection(images: Seq[Image],
      rate: Int = 0,
      user: Option[User] = None,
      round: Option[Round] = None)(implicit ex: Example) = {
    val selections = images.zipWithIndex.map { case (image, i) =>
      Vote(image, user.getOrElse(ex.user), round.getOrElse(ex.round), rate)
    }
    TestData.insertVotes(selections)
    selections
  }

  private def request(url: String)(implicit ex: Example): RequestHeader = {
    FakeRequest(GET, url)
      .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contest.getId.toString)
      .withHeaders("Accept" -> "application/json")
      .withCSRFToken
  }

  /** A vote as the large view's vote form posts it: its field naming the page's rating, the round's (every vote
    * names it: a form without it is refused before the gate); sent with its body by [[call]].
    */
  private def voteRequest(url: String)(implicit ex: Example) =
    FakeRequest(POST, url)
      .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contest.getId.toString)
      .withFormUrlEncodedBody(LargeViewController.RatesField -> round.rates.id.toString)
      .withCSRFToken

  /** The large view's JSON of file `id` (of [[createImages]]) with the vote of [[user]] in [[round]]: its ids read
    * back, as the cleanup between examples doesn't reset AUTO_INCREMENT (testing practices §2.1a).
    */
  private def imageJson(id: Int, rate: Int = 0)(implicit ex: Example) = {
    val pageId = firstPageId + id
    val voteId =
      sql"SELECT id FROM vote WHERE page_id = $pageId AND round_id = ${round.getId} AND jury_id = ${user.getId}"
        .map(_.long(1)).single().get
    s"""{"image":{"pageId":$pageId,"title":"File:Image$id.jpg","width":640,"height":480,"monumentId":"12-345-$id"},
       |"selection":[{"pageId":$pageId,"juryId":${user.getId},"roundId":${round.getId},"rate":$rate,"id":$voteId,"monumentId":"12-345-$id"}],
       |"countFromDb":0}""".stripMargin
  }

  private def mkJson(elems: String*) = Json.parse(elems.mkString("[", ",", "]"))

  /** The large view's JSON without its votes' times (V97: a rated vote's is when it was voted,
    * VoteVotedAtSpec), each rated vote checked to have one and each unrated none.
    */
  private def untimed(json: JsValue): JsValue = {
    val votes = json.as[Seq[JsObject]].flatMap(f => (f \ "selection").as[Seq[JsObject]])
    votes.foreach { v =>
      require((v \ "votedAt").toOption.isDefined == ((v \ "rate").as[Int] != 0), s"the vote time of $v")
    }
    JsArray(json.as[Seq[JsObject]].map(f =>
      f + ("selection" -> JsArray((f \ "selection").as[Seq[JsObject]].map(_ - "votedAt")))))
  }

  "get 1 unrated image" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(1)
      createSelection(images)

      val result = runChecked(controller.large(user.id.get, images.head.pageId, roundId = round.id.get))(
        request(s"/large/round/${round.id.get}/user/${user.id.get}/pageid/${images.head.pageId}?rate=0"))

      status(result) mustEqual OK
      untimed(contentAsJson(result)) mustEqual mkJson(imageJson(0))
    }
  }

  "get 1 rated image" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(1)
      createSelection(images, rate = 5)

      val result = runChecked(controller.large(user.id.get, images.head.pageId, roundId = round.id.get))(
        request(s"/large/round/${round.id.get}/user/${user.id.get}/pageid/${images.head.pageId}?module=byrate"))

      status(result) mustEqual OK
      untimed(contentAsJson(result)) mustEqual mkJson(imageJson(0, rate = 5))
    }
  }

  "get 2 unrated images" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(2)
      createSelection(images)

      val result = runChecked(controller.large(user.id.get, images.head.pageId, roundId = round.id.get))(
        request(s"/large/round/${round.id.get}/user/${user.id.get}/pageid/${images.head.pageId}?rate=0"))

      status(result) mustEqual OK
      untimed(contentAsJson(result)) mustEqual mkJson(imageJson(0), imageJson(1))
    }
  }

  "get 2 rated images" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(2)
      createSelection(images.init, 3)
      createSelection(images.tail, 5)

      val result = runChecked(controller.large(user.id.get, images.last.pageId, roundId = round.id.get))(
        request(s"/large/round/${round.id.get}/user/${user.id.get}/pageid/${images.last.pageId}?module=byrate"))

      status(result) mustEqual OK
      untimed(contentAsJson(result)) mustEqual mkJson(imageJson(1, rate = 5), imageJson(0, rate = 3))
    }
  }

  "get first unrated image from 2" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(2)
      createSelection(images.init, 0)
      createSelection(images.tail, 5)

      val result = runChecked(controller.large(user.id.get, images.head.pageId, roundId = round.id.get))(
        request(s"/large/round/${round.id.get}/user/${user.id.get}/pageid/${images.head.pageId}?rate=0"))

      status(result) mustEqual OK
      untimed(contentAsJson(result)) mustEqual mkJson(imageJson(0))
    }
  }

  "get last unrated image from 2" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(2)
      createSelection(images.init, 5)
      createSelection(images.tail, 0)

      val result = runChecked(controller.large(user.id.get, images.last.pageId, roundId = round.id.get))(
        request(s"/large/round/${round.id.get}/user/${user.id.get}/pageid/${images.last.pageId}?rate=0"))

      status(result) mustEqual OK
      untimed(contentAsJson(result)) mustEqual mkJson(imageJson(1))
    }
  }

  "get first rated image from 2" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(2)
      createSelection(images.init, 5)
      createSelection(images.tail, 0)

      val result = runChecked(controller.large(user.id.get, images.head.pageId, roundId = round.id.get))(
        request(s"/large/round/${round.id.get}/user/${user.id.get}/pageid/${images.head.pageId}?module=byrate"))

      status(result) mustEqual OK
      untimed(contentAsJson(result)) mustEqual mkJson(imageJson(0, rate = 5), imageJson(1, rate = 0))
    }
  }

  "get last rated image from 2" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(2)
      createSelection(images.init, 0)
      createSelection(images.tail, 5)

      val result = runChecked(controller.large(user.id.get, images.last.pageId, roundId = round.id.get))(
        request(s"/large/round/${round.id.get}/user/${user.id.get}/pageid/${images.last.pageId}?module=byrate"))

      status(result) mustEqual OK
      untimed(contentAsJson(result)) mustEqual mkJson(imageJson(1, rate = 5), imageJson(0, rate = 0))
    }
  }

  "rate 1 unrated image" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(1)
      createSelection(images)

      val result = call(controller.rateByPageId(round.id.get, images.head.pageId, select = 5),
        voteRequest(s"/large/round/${round.id.get}/pageid/${images.head.pageId}/select/5?rate=0"))

      status(result) mustEqual SEE_OTHER
      redirectLocation(result) must beSome[String].which(
        _ === s"/gallery/round/${round.id.get}/user/${user.id.get}/page/1?filter=unrated&sort=file")
    }
  }

  "unrate 1 rated image" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(1)
      createSelection(images, rate = 5)

      val result = call(controller.rateByPageId(round.id.get, images.head.pageId, select = 0),
        voteRequest(s"/large/round/${round.id.get}/pageid/${images.head.pageId}/select/0"))

      status(result) mustEqual SEE_OTHER
      redirectLocation(result) must beSome[String].which(
        _ === s"/gallery/round/${round.id.get}/user/${user.id.get}/page/1?sort=file")
    }
  }

  // the large view's pressed ✓ or ✗ undoes a yes/no vote (select 0): on to the next file, as
  // after any vote (the maintainer's decision of 2026-11-16)
  "undo a yes/no vote by the pressed button: on to the next file, the vote cleared [J-20]" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp()

      val images = createImages(3)
      createSelection(images, rate = 1)
      val first = images.head.pageId

      val undone = call(controller.rateByPageId(round.id.get, first, select = 0),
        voteRequest(s"/large/round/${round.id.get}/pageid/$first/select/0"))

      (status(undone) mustEqual SEE_OTHER) and
        (redirectLocation(undone) must beSome(
          s"/large/round/${round.id.get}/user/${user.id.get}/pageid/${images(1).pageId}?sort=file")) and
        (VoteJdbc.findBy(first, user.id.get, round.id.get).map(_.rate) must beSome(0))
    }
  }

  "rerate 1 rated image" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(1)
      createSelection(images, rate = 5)

      val result = call(controller.rateByPageId(round.id.get, images.head.pageId, select = 3),
        voteRequest(s"/large/round/${round.id.get}/pageid/${images.head.pageId}/select/0?module=byrate"))

      status(result) mustEqual SEE_OTHER
      redirectLocation(result) must beSome[String].which(
        _ === s"/byrate/round/${round.id.get}/user/${user.id.get}/page/1?sort=rate")
    }
  }

  "rerate 1st rated image from two rated" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(2)
      createSelection(images.init, rate = 5)
      createSelection(images.tail, rate = 3)

      val result = call(controller.rateByPageId(round.id.get, images.head.pageId, select = 2),
        voteRequest(s"/large/round/${round.id.get}/pageid/${images.head.pageId}/select/0?module=byrate"))

      status(result) mustEqual SEE_OTHER
      redirectLocation(result) must beSome[String].which(
        _ === s"/large/round/${round.id.get}/user/${user.id.get}/pageid/${images.last.pageId}?module=byrate&sort=rate")
    }
  }

  "rerate 2nd rated image from two rated" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(2)
      createSelection(images.init, rate = 3)
      createSelection(images.tail, rate = 2)

      val result = call(controller.rateByPageId(round.id.get, images.last.pageId, select = 4),
        voteRequest(s"/large/round/${round.id.get}/pageid/${images.last.pageId}/select/0?module=byrate"))

      status(result) mustEqual SEE_OTHER
      redirectLocation(result) must beSome[String].which(
        _ === s"/large/round/${round.id.get}/user/${user.id.get}/pageid/${images.head.pageId}?module=byrate&sort=rate")
    }
  }

  "rate 1st unrated image from two" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(2)
      createSelection(images.init, 0)
      createSelection(images.tail, 5)

      val result = call(controller.rateByPageId(round.id.get, images.head.pageId, select = 5),
        voteRequest(s"/large/round/${round.id.get}/pageid/${images.head.pageId}/select/5?rate=0"))

      status(result) mustEqual SEE_OTHER
      redirectLocation(result) must beSome[String].which(
        _ === s"/gallery/round/${round.id.get}/user/${user.id.get}/page/1?filter=unrated&sort=file")
    }
  }

  "rate 2nd unrated image from two" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(2)
      createSelection(images.init, 5)
      createSelection(images.tail, 0)

      val result = call(controller.rateByPageId(round.id.get, images.last.pageId, select = 5),
        voteRequest(s"/large/round/${round.id.get}/pageid/${images.last.pageId}/select/5?rate=0"))

      status(result) mustEqual SEE_OTHER
      redirectLocation(result) must beSome[String].which(
        _ === s"/gallery/round/${round.id.get}/user/${user.id.get}/page/1?filter=unrated&sort=file")
    }
  }

  "rate 1st unrated image from two unrated" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(2)
      createSelection(images)

      val result = call(controller.rateByPageId(round.id.get, images.head.pageId, select = 5),
        voteRequest(s"/large/round/${round.id.get}/pageid/${images.head.pageId}/select/5?rate=0"))

      status(result) mustEqual SEE_OTHER
      redirectLocation(result) must beSome[String].which(
        _ === s"/large/round/${round.id.get}/user/${user.id.get}/pageid/${images.last.pageId}?filter=unrated&sort=file")
    }
  }

  "rate 2nd unrated image from two unrated" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(2)
      createSelection(images)

      val result = call(controller.rateByPageId(round.id.get, images.last.pageId, select = 5),
        voteRequest(s"/large/round/${round.id.get}/pageid/${images.last.pageId}/select/5?rate=0"))

      status(result) mustEqual SEE_OTHER
      redirectLocation(result) must beSome[String].which(
        _ === s"/large/round/${round.id.get}/user/${user.id.get}/pageid/${images.head.pageId}?filter=unrated&sort=file")
    }
  }

  "rate unrated image from the middle of many" in {
    implicit val ex: Example = new Example
    testDbApp { app =>
      implicit val materializer: Materializer = app.materializer

      setUp(rates = Round.ratesById(5))

      val images = createImages(15)
      createSelection(images)

      val pageId = images(7).pageId
      val nextPageId = images(8).pageId

      val result = call(controller.rateByPageId(round.id.get, pageId, select = 5),
        voteRequest(s"/large/round/${round.id.get}/pageid/$pageId/select/5?rate=0"))

      status(result) mustEqual SEE_OTHER
      redirectLocation(result) must beSome[String].which(
        _ === s"/large/round/${round.id.get}/user/${user.id.get}/pageid/$nextPageId?filter=unrated&sort=file")
    }
  }

  "a round with criteria [J-23]" should {
    // a rated round with criteria 1 and 2 (V83's), the juror's current one; criteria 1 and 2
    // of the juror's vote of file 0 rated 3 and 4. File 1 is only another juror's.
    def setUpCriteria(criteria: Seq[Long] = Seq(1L, 2L))(implicit ex: Example): (Image, Image, User) = {
      setUp(rates = Round.ratesById(10))
      RoundCriterion.insert(round.getId, criteria)
      ex.round = roundDao.findById(round.getId).get
      val Seq(mine, others) = createImages(2)
      createSelection(Seq(mine))
      val other = TestData.createAccount(User("Other", Unique.email("other"), None, Set("jury"), contestId = contest.id))
      TestData.addRoundUsers(round, Seq(RoundUser(round.getId, other.getId, "jury", active = true)))
      createSelection(Seq(others), user = Some(other))
      val selection = VoteJdbc.findBy(mine.pageId, user.getId, round.getId).get
      val othersSelection = VoteJdbc.findBy(others.pageId, other.getId, round.getId).get
      sql"""INSERT INTO criteria_rate (vote_id, criterion_id, rate) VALUES
              (${selection.getId}, 1, 3), (${selection.getId}, 2, 4), (${othersSelection.getId}, 1, 5)"""
        .update()
      (mine, others, other)
    }
    def criteriaRates(pageId: Long, juror: User)(implicit ex: Example): Map[Long, Int] =
      VoteJdbc.findBy(pageId, juror.getId, round.getId).toSeq
        .flatMap(v => CriteriaRate.getRates(v.getId)).map(c => c.criterionId -> c.rate).toMap
    def viewRequest(roundId: Long, pageId: Long, lang: String = "uk")(implicit ex: Example) =
      FakeRequest(GET, s"/large/round/$roundId/user/${user.getId}/pageid/$pageId")
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contest.getId.toString)
        .withHeaders("Accept" -> "text/html", "Accept-Language" -> lang)
        .withCSRFToken

    "show the juror's criteria rates in the current round's view (round 0), which failed before" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (mine, _, _) = setUpCriteria()
        val appController =
          new LargeViewController(app.injector.instanceOf[ControllerComponents], galleryService,
            TestBlocking.votes, PoolTxRunner)

        forall(Seq(0L, round.getId)) { roundId =>
          val result = call(appController.large(user.getId, mine.pageId, "all", roundId),
            viewRequest(roundId, mine.pageId))
          status(result) === OK
          val page = contentAsString(result)
          page must contain("Науковість")
          page must contain("Підпис")
        }
      }
    }

    "draw each file's stars in the by-rate gallery per criterion: the round's ten, 20 for two criteria before" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        val (mine, others, other) = setUpCriteria()
        // the other juror's selection rated in both criteria too, as a distribution gives them
        val othersSelection = VoteJdbc.findBy(others.pageId, other.getId, round.getId).get
        sql"INSERT INTO criteria_rate (vote_id, criterion_id, rate) VALUES (${othersSelection.getId}, 2, 0)"
          .update()
        // the file's rate, the sum of its criteria's: 3 + 4
        CriteriaRate.updateRate(VoteJdbc.findBy(mine.pageId, user.getId, round.getId).get.getId, 1, 3)
        val page = route(app,
          FakeRequest(GET, s"/byrate/round/${round.getId}/user/${user.getId}/page/1")
            .withHeaders(ACCEPT -> "text/html")
            .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contest.getId.toString))
          .get
        status(page) === OK
        val tile = Jsoup.parse(contentAsString(page)).selectFirst(s".wlx-tile[data-page-id=${mine.pageId}]")
        tile.select(".rate-stars i.wlx-star").size === 10
        // the rate, 7, over the two criteria: 3.5, rounded to 4 full stars (no half stars here),
        // and said beside them with the sum
        tile.select(".rate-stars i.bi-star-fill").size === 4
        tile.select(".rate-stars").text() must contain("3.50 (Σ 7)")
      }
    }

    "show the round's criteria at 0 for a vote without rates (none pre-created, U6), each with its stars" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (mine, _, _) = setUpCriteria()
        // the example's own round's rates only
        sql"DELETE FROM criteria_rate WHERE vote_id IN (SELECT id FROM vote WHERE round_id = ${round.getId})".update()
        val appController =
          new LargeViewController(app.injector.instanceOf[ControllerComponents], galleryService,
            TestBlocking.votes, PoolTxRunner)

        val result = call(appController.large(user.getId, mine.pageId, "all", 0L),
          viewRequest(0L, mine.pageId))
        status(result) === OK
        val doc = Jsoup.parse(contentAsString(result))
        doc.text must contain("Науковість")
        doc.getElementById("rate-number1").text === "–"
        doc.getElementById("rate-number2").text === "–"
        doc.getElementById("rate-image2").attr("data-vote-query") must contain("criteria=2")
      }
    }

    "show the round's criteria in their order, by name in the viewer's language, whatever their ids" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (mine, _, _) = setUpCriteria(criteria = Seq(9L, 6L))
        val custom = CriterionJdbc.add("Composition", None).toOption.get
        sql"DELETE FROM round_criterion WHERE round_id = ${round.getId}".update()
        RoundCriterion.insert(round.getId, Seq(9L, custom.id, 6L))
        val vote = VoteJdbc.findBy(mine.pageId, user.getId, round.getId).get
        CriteriaRate.updateRate(vote.getId, custom.id, 8) must beTrue
        val appController =
          new LargeViewController(app.injector.instanceOf[ControllerComponents], galleryService,
            TestBlocking.votes, PoolTxRunner)

        def page(lang: String) = {
          val result = call(appController.large(user.getId, mine.pageId, "all", round.getId),
            viewRequest(round.getId, mine.pageId, lang))
          status(result) === OK
          Jsoup.parse(contentAsString(result))
        }
        def names(doc: Document) =
          (1 to 3).map(i => doc.getElementById(s"rate-number$i").parents.first.previousElementSibling.text)
        // the shipped ones translated, the one added by its fallback text in every language
        names(page("en")) === Seq("Extra points", "Composition", "Technical quality")
        val uk = page("uk")
        names(uk) === Seq("Додаткові бали", "Composition", "Технічна якість")
        (1 to 3).map(i => uk.getElementById(s"rate-number$i").text) === Seq("–", "8", "–")
        uk.getElementById("rate-image2").attr("data-vote-query") must contain(s"criteria=${custom.id}")
      }
    }

    "rate a criterion of the juror's selection" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (mine, _, _) = setUpCriteria()

        val result = call(controller.rateByPageId(round.getId, mine.pageId, select = 7, criteria = Some(2L)),
          voteRequest(s"/large/round/${round.getId}/pageid/${mine.pageId}/select/7?criteria=2"))

        status(result) === SEE_OTHER
        criteriaRates(mine.pageId, user) === Map(1L -> 3, 2L -> 7)
      }
    }

    "refuse a vote of the file's own rate (400), which overwrote the sum of its criteria before" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (mine, _, _) = setUpCriteria()
        CriteriaRate.updateRate(VoteJdbc.findBy(mine.pageId, user.getId, round.getId).get.getId, 1, 3)

        val result = call(controller.rateByPageId(round.getId, mine.pageId, select = 9),
          voteRequest(s"/large/round/${round.getId}/pageid/${mine.pageId}/select/9"))

        status(result) === BAD_REQUEST
        contentAsString(result) must contain("vote.error.invalid.rate")
        criteriaRates(mine.pageId, user) === Map(1L -> 3, 2L -> 4)
        VoteJdbc.findBy(mine.pageId, user.getId, round.getId).map(_.rate) === Some(7)
      }
    }

    "change nothing for a criterion the juror's selection hasn't (404), a success before" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (mine, _, _) = setUpCriteria()

        val result = call(controller.rateByPageId(round.getId, mine.pageId, select = 7, criteria = Some(9L)),
          voteRequest(s"/large/round/${round.getId}/pageid/${mine.pageId}/select/7?criteria=9"))

        status(result) === NOT_FOUND
        criteriaRates(mine.pageId, user) === Map(1L -> 3, 2L -> 4)
      }
    }

    "change nothing for a file the juror has no selection for (404), which failed before" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (_, others, other) = setUpCriteria()

        val result = call(controller.rateByPageId(round.getId, others.pageId, select = 1, criteria = Some(1L)),
          voteRequest(s"/large/round/${round.getId}/pageid/${others.pageId}/select/1?criteria=1"))

        status(result) === NOT_FOUND
        criteriaRates(others.pageId, other) === Map(1L -> 5)
        VoteJdbc.findBy(others.pageId, user.getId, round.getId) must beNone
      }
    }

    "refuse a vote in round 0, as the gallery's votes, changing nothing" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (mine, _, _) = setUpCriteria()

        val result = call(controller.rateByPageId(0L, mine.pageId, select = 7, criteria = Some(1L)),
          voteRequest(s"/large/round/0/pageid/${mine.pageId}/select/7?criteria=1"))

        status(result) === FORBIDDEN
        criteriaRates(mine.pageId, user) === Map(1L -> 3, 2L -> 4)
      }
    }
  }

  "the large view of a round [J-19, J-27]" should {
    // contests A and B, each with a rated round; two jurors of A and one of B, each with a
    // vote on two files in their round; A's organizer and admin, a root, and a juror of B
    // whose membership of A is deactivated, still listed in A's round
    def setUpContests()(implicit ex: Example) = {
      val a = TestData.insertContest("WLE", 2024, "Ukraine")
      val b = TestData.insertContest("WLM", 2024, "Poland")
      val roundA =
        TestData.insertRound(
          Round(None, 1, Some("A round"), contestId = a.getId, rates = Round.ratesById(5), active = true))
      val roundB =
        TestData.insertRound(
          Round(None, 1, Some("B round"), contestId = b.getId, rates = Round.ratesById(5), active = true))
      val juror1 = TestData.createAccount(User("Juror 1", Unique.email("juror1"), None, Set("jury"), contestId = a.id))
      val juror2 = TestData.createAccount(User("Juror 2", Unique.email("juror2"), None, Set("jury"), contestId = a.id))
      val jurorB = TestData.createAccount(User("Juror B", Unique.email("jurorb"), None, Set("jury"), contestId = b.id))
      val former = TestData.createAccount(User("Former", Unique.email("former"), None, Set("jury"), contestId = b.id))
      TestData.addMembership(former.getId, a.getId, User.NO_ROLE)
      val organizer = TestData.createAccount(User("Org", Unique.email("org"), None, Set("organizer"), contestId = a.id))
      val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = a.id))
      val root =
        TestData.createAccount(User("Root", Unique.email("root"), roles = Set(User.ROOT_ROLE), password = Some("hash")))
      val images = createImages(2)
      Seq(roundA -> Seq(juror1, juror2, former), roundB -> Seq(jurorB)).foreach { case (r, jurors) =>
        TestData.addRoundUsers(r, jurors.map(j => RoundUser(r.getId, j.getId, "jury", active = true)))
        jurors.foreach(j => createSelection(images, rate = 3, user = Some(j), round = Some(r)))
      }
      (roundA, roundB, juror1, juror2, jurorB, former, organizer, admin, root, images)
    }

    def large(app: Application, email: String, roundId: Long, asUserId: Long, pageId: Long,
        json: Boolean = false) = {
      implicit val materializer: Materializer = app.materializer
      val req = FakeRequest(GET, s"/large/round/$roundId/user/$asUserId/pageid/$pageId")
        .withSession(Secured.UserName -> email)
        .withHeaders("Accept" -> (if (json) "application/json" else "text/html"))
        .withCSRFToken
      call(appController(app).large(asUserId, pageId, "all", roundId), req)
    }

    // the app's components, for the pages' messages
    def appController(app: Application) =
      new LargeViewController(app.injector.instanceOf[ControllerComponents], galleryService,
        TestBlocking.votes, PoolTxRunner)

    "be refused to a juror of another contest, as a page and as JSON" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        val (_, roundB, juror1, _, jurorB, _, _, _, _, images) = setUpContests()

        Seq(jurorB.getId, juror1.getId).foreach { asUserId =>
          val page = large(app, juror1.email, roundB.getId, asUserId, images.head.pageId)
          status(page) === FORBIDDEN
          contentAsString(page) must not(contain("File:Image0.jpg"))

          val json = large(app, juror1.email, roundB.getId, asUserId, images.head.pageId, json = true)
          status(json) === FORBIDDEN
          (contentAsJson(json) \ "error").as[String] === "forbidden"
        }
        ok
      }
    }

    "be refused to a juror whose membership of the round's contest is deactivated" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        val (roundA, _, _, _, _, former, _, _, _, images) = setUpContests()

        status(large(app, former.email, roundA.getId, former.getId, images.head.pageId)) === FORBIDDEN
        status(large(app, former.email, roundA.getId, former.getId, images.head.pageId, json = true)) === FORBIDDEN
      }
    }

    "be open to the round's juror, its contest's organizer and admin, and root" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        val (roundA, _, juror1, _, _, _, organizer, admin, root, images) = setUpContests()

        Seq(juror1, organizer, admin, root).foreach { viewer =>
          val page = large(app, viewer.email, roundA.getId, juror1.getId, images.head.pageId)
          status(page) === OK
          contentAsString(page) must contain("File:Image0.jpg")
          status(large(app, viewer.email, roundA.getId, juror1.getId, images.head.pageId, json = true)) === OK
        }
        ok
      }
    }

    // the files' authors and descriptions, as JSON, only to those the page shows authors to
    // (User.canViewOrgInfo, secure-coding.md §22)
    def withAuthors(images: Seq[Image]): Unit =
      sql"""update images set author = 'Photographer Name', description = 'Taken by Photographer Name'
            WHERE page_id IN (${images.map(_.pageId)})""".update.apply()

    def jsonImages(result: Future[Result]) =
      contentAsJson(result).as[Seq[JsValue]].map(f => (f \ "image").as[JsObject])

    "not show a round's juror the files' authors or descriptions, as JSON or as the page" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        val (roundA, _, juror1, _, _, _, _, _, _, images) = setUpContests()
        withAuthors(images)

        val json = large(app, juror1.email, roundA.getId, juror1.getId, images.head.pageId, json = true)
        status(json) === OK
        val files = jsonImages(json)
        files.map(f => (f \ "pageId").as[Long]) === images.map(_.pageId)
        files.flatMap(_.keys).toSet must not(contain(beEqualTo("author")))
        files.flatMap(_.keys).toSet must not(contain(beEqualTo("description")))
        contentAsString(json) must not(contain("Photographer"))

        val page = large(app, juror1.email, roundA.getId, juror1.getId, images.head.pageId)
        status(page) === OK
        contentAsString(page) must not(contain("Photographer"))
      }
    }

    "show the files' authors and descriptions as JSON to the contest's organizer and admin, and root, as the page does" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        val (roundA, _, juror1, _, _, _, organizer, admin, root, images) = setUpContests()
        withAuthors(images)

        Seq(organizer, admin, root).foreach { viewer =>
          val json = large(app, viewer.email, roundA.getId, juror1.getId, images.head.pageId, json = true)
          status(json) === OK
          jsonImages(json).map(f => (f \ "author").asOpt[String]) === images.map(_ => Some("Photographer Name"))
          jsonImages(json).map(f => (f \ "description").asOpt[String]) === images.map(_ =>
            Some("Taken by Photographer Name"))
          contentAsString(large(app, viewer.email, roundA.getId, juror1.getId, images.head.pageId)) must
            contain("Photographer Name")
        }
        ok
      }
    }

    "not show a juror of a round with the legacy juryOrgView flag set the authors or others' votes, as JSON or as the page" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        val (roundA, _, juror1, juror2, _, _, _, _, _, images) = setUpContests()
        withAuthors(images)
        LegacyJuryOrgView.set(roundA.getId)

        val json = large(app, juror1.email, roundA.getId, juror1.getId, images.head.pageId, json = true)
        status(json) === OK
        val files = jsonImages(json)
        files.flatMap(_.keys).toSet must not(contain(beEqualTo("author")))
        files.flatMap(_.keys).toSet must not(contain(beEqualTo("description")))
        contentAsString(json) must not(contain("Photographer"))
        contentAsJson(json).as[Seq[JsValue]]
          .flatMap(f => (f \ "selection").as[Seq[JsValue]].map(v => (v \ "juryId").as[Long]))
          .toSet === Set(juror1.getId)

        val page = large(app, juror1.email, roundA.getId, juror1.getId, images.head.pageId)
        status(page) === OK
        contentAsString(page) must not(contain("Photographer"))
        contentAsString(page) must not(contain(juror2.fullname))

        Seq(juror2.getId, 0L).foreach { asUserId =>
          status(large(app, juror1.email, roundA.getId, asUserId, images.head.pageId)) === FORBIDDEN
          status(large(app, juror1.email, roundA.getId, asUserId, images.head.pageId, json = true)) === FORBIDDEN
        }
        ok
      }
    }

    "not show an organizer of one contest, a juror of another, the authors in the other's round, as JSON or as the page" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        val (_, roundB, _, _, _, _, organizer, _, _, images) = setUpContests()
        withAuthors(images)
        TestData.addMembership(organizer.getId, roundB.contestId, "jury")
        TestData.addRoundUsers(roundB, Seq(RoundUser(roundB.getId, organizer.getId, "jury", active = true)))
        createSelection(images, rate = 4, user = Some(organizer), round = Some(roundB))

        val json = large(app, organizer.email, roundB.getId, organizer.getId, images.head.pageId, json = true)
        status(json) === OK
        val files = jsonImages(json)
        files.map(f => (f \ "pageId").as[Long]) === images.map(_.pageId)
        files.flatMap(_.keys).toSet must not(contain(beEqualTo("author")))
        files.flatMap(_.keys).toSet must not(contain(beEqualTo("description")))
        contentAsString(json) must not(contain("Photographer"))

        val page = large(app, organizer.email, roundB.getId, organizer.getId, images.head.pageId)
        status(page) === OK
        contentAsString(page) must not(contain("Photographer"))
      }
    }

    "refuse another juror of the round that juror's votes, as the round's gallery does" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (roundA, _, juror1, juror2, _, _, _, _, _, images) = setUpContests()
        val gallery = new GalleryController(galleryService, Helpers.stubControllerComponents(),
          new BlockingExecutionContext(app.actorSystem), TestBlocking.votes, PoolTxRunner,
          app.injector.instanceOf[LocalImageCacheService])

        val galleryStatus = status(call(gallery.list(juror1.getId, 1, "all", roundA.getId),
          FakeRequest(GET, s"/gallery/round/${roundA.getId}/user/${juror1.getId}/page/1")
            .withSession(Secured.UserName -> juror2.email).withCSRFToken))
        val largeStatus = status(large(app, juror2.email, roundA.getId, juror1.getId, images.head.pageId))

        galleryStatus === FORBIDDEN
        largeStatus === FORBIDDEN
        status(large(app, juror2.email, roundA.getId, juror1.getId, images.head.pageId, json = true)) === FORBIDDEN
      }
    }

    "be a page saying so for a missing round, not a server error" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        val (_, _, juror1, _, _, _, _, _, _, images) = setUpContests()

        val missing = large(app, juror1.email, 999999L, juror1.getId, images.head.pageId)
        status(missing) === NOT_FOUND
        contentAsString(missing) must contain("There is no such round.")
        status(large(app, juror1.email, 999999L, juror1.getId, images.head.pageId, json = true)) === NOT_FOUND
      }
    }

    "be a page saying so without an active round, not a server error" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val contestC = TestData.insertContest("WLE", 2024, "Ukraine")
        val idle = TestData.createAccount(User("Idle", Unique.email("idle"), None, Set("jury"), contestId = contestC.id))
        val req = FakeRequest(GET, s"/large/user/${idle.getId}/pageid/1").withSession(Secured.UserName -> idle.email)

        val result = call(appController(app).large(idle.getId, 1L, "all", 0L), req)
        status(result) === OK
        contentAsString(result) must contain("No round configured yet.")
        status(call(appController(app).largeCurrentUser(1L, "all"),
          FakeRequest(GET, "/large/pageid/1").withSession(Secured.UserName -> idle.email))) === OK
      }
    }
  }

  private def withCsrfApp[T](body: Application => T): T = CsrfTestApp.withCsrfApp(body)

  "a vote in the large view, through the router and the filters [J-20, S-02]" should {
    // a rated round with two unrated files; the session has a CSRF token, as a signed-in
    // browser's has, and sends a cookie, which makes the filter check the request
    // the example's two files and the session's token: [[setUpVote]]'s, the example's own
    final class VoteSetUp(val images: Seq[Image], val token: String)
    def images(implicit v: VoteSetUp): Seq[Image] = v.images
    def token(implicit v: VoteSetUp): String = v.token
    def setUpVote(app: Application)(implicit ex: Example): VoteSetUp = {
      setUp(rates = Round.ratesById(5))
      val images = createImages(2)
      createSelection(images)
      new VoteSetUp(images, app.injector.instanceOf[CSRF.TokenProvider].generateToken)
    }
    def send(app: Application, method: String, body: (String, String)*)(implicit ex: Example, v: VoteSetUp) =
      route(app,
        FakeRequest(method, s"/large/round/${round.getId}/pageid/${images.head.pageId}/select/5?rate=0")
          .withHeaders(COOKIE -> "PLAY_SESSION=signed-in")
          .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contest.getId.toString,
            "csrfToken" -> token)
          .withFormUrlEncodedBody(body :+ pageRates: _*))
        .get
    // the vote form's field naming the page's rating, the round's (every vote names it)
    def pageRates(implicit ex: Example) = LargeViewController.RatesField -> round.rates.id.toString
    def rate()(implicit ex: Example, v: VoteSetUp) =
      VoteJdbc.findBy(images.head.pageId, user.getId, round.getId).map(_.rate)

    "not be cast by a GET" in {
      implicit val ex: Example = new Example
      withCsrfApp { app =>
        implicit val v: VoteSetUp = setUpVote(app)

        status(send(app, GET)) must beOneOf(NOT_FOUND, METHOD_NOT_ALLOWED)
        rate() === Some(0)
      }
    }

    "be refused without the CSRF token" in {
      implicit val ex: Example = new Example
      withCsrfApp { app =>
        implicit val v: VoteSetUp = setUpVote(app)

        status(send(app, POST)) === FORBIDDEN
        status(send(app, POST, "csrfToken" -> "forged")) === FORBIDDEN
        rate() === Some(0)
      }
    }

    "be refused without the CSRF token for a criterion too" in {
      implicit val ex: Example = new Example
      withCsrfApp { app =>
        implicit val v: VoteSetUp = setUpVote(app)
        // a round of one criterion (the vote's rate is the criterion's)
        RoundCriterion.insert(round.getId, Seq(1L))
        val vote = VoteJdbc.findBy(images.head.pageId, user.getId, round.getId).get
        sql"INSERT INTO criteria_rate (vote_id, criterion_id, rate) VALUES (${vote.getId}, 1, 0)".update()
        def sendCriterion(body: (String, String)*) =
          route(app,
            FakeRequest(POST, s"/large/round/${round.getId}/pageid/${images.head.pageId}/select/5?criteria=1")
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in")
              .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contest.getId.toString,
                "csrfToken" -> token)
              .withFormUrlEncodedBody(body :+ pageRates: _*))
            .get
        def criterion() = CriteriaRate.getRates(vote.getId).map(_.rate)

        status(sendCriterion()) === FORBIDDEN
        status(sendCriterion("csrfToken" -> "forged")) === FORBIDDEN
        criterion() === Seq(0)
        rate() === Some(0)
        // with the token: voted
        status(sendCriterion("csrfToken" -> token)) === SEE_OTHER
        criterion() === Seq(5)
        rate() === Some(5)
      }
    }

    "be refused without the token with a page that says to reload it, and to sign in if signed out" in {
      implicit val ex: Example = new Example
      withCsrfApp { app =>
        implicit val v: VoteSetUp = setUpVote(app)

        val refused = send(app, POST)
        status(refused) === FORBIDDEN
        val page = contentAsString(refused)
        page must contain("This page has expired or you were signed out. Go back, reload the page and try again.")
        page must beMatching("(?s).*Reference: [0-9a-f]{8}, .*")
        page must not(contain(routes.LoginController.login().url + "\""))

        // signed out: the session (and its token) is gone, the form is the old page's
        val signedOut = route(app,
          FakeRequest(POST, s"/large/round/${round.getId}/pageid/${images.head.pageId}/select/5?rate=0")
            .withHeaders(COOKIE -> "PLAY_SESSION=expired")
            .withFormUrlEncodedBody("csrfToken" -> token, pageRates))
          .get
        status(signedOut) === FORBIDDEN
        contentAsString(signedOut) must contain("This page has expired or you were signed out.")
        contentAsString(signedOut) must contain("href=\"" + routes.LoginController.login().url + "\"")
        rate() === Some(0)
      }
    }

    "be refused, as in a stopped round, to a juror stopped on the round, with the token (P6) [S-06]" in {
      implicit val ex: Example = new Example
      withCsrfApp { app =>
        implicit val v: VoteSetUp = setUpVote(app)
        TestData.setRoundUserActive(round.getId, user.getId, active = false)

        val result = send(app, POST, "csrfToken" -> token)
        status(result) === SEE_OTHER
        redirectLocation(result) must beSome[String].which(_.startsWith(s"/gallery/round/${round.getId}/"))
        rate() === Some(0)
      }
    }

    "be cast by a POST with the token, going on to the next file" in {
      implicit val ex: Example = new Example
      withCsrfApp { app =>
        implicit val v: VoteSetUp = setUpVote(app)

        val result = send(app, POST, "csrfToken" -> token)
        status(result) === SEE_OTHER
        redirectLocation(result) === Some(
          s"/large/round/${round.getId}/user/${user.getId}/pageid/${images.last.pageId}?filter=unrated&sort=file")
        rate() === Some(5)
      }
    }
  }

  "a vote on a gallery tile, through the router and the filters [J-16, J-17, S-02]" should {
    // a binary round with an unrated file; a session with a CSRF token, as a signed-in
    // browser's has, and a cookie, which makes the filter check the request
    // the example's file: [[setUpTile]]'s, the example's own
    final class TileSetUp(val image: Image)
    def image(implicit t: TileSetUp): Image = t.image
    def setUpTile()(implicit ex: Example): TileSetUp = {
      setUp()
      val image = createImages(1).head
      createSelection(Seq(image))
      new TileSetUp(image)
    }
    def vote(app: Application, sessionToken: String, headers: (String, String)*)(implicit ex: Example, t: TileSetUp) =
      // the page's rating in the query, as tile-votes.js sends it (every vote names it)
      route(app,
        FakeRequest(POST, s"/rate/round/${round.getId}/pageid/${image.pageId}/select/1?rates=${round.rates.id}")
          .withHeaders(Seq(COOKIE -> "PLAY_SESSION=signed-in", "X-Requested-With" -> "XMLHttpRequest") ++ headers: _*)
          .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contest.getId.toString,
            "csrfToken" -> sessionToken))
        .get
    def rate()(implicit ex: Example, t: TileSetUp) = VoteJdbc.findBy(image.pageId, user.getId, round.getId).map(_.rate)

    "be refused without the CSRF token, or with a forged one" in {
      implicit val ex: Example = new Example
      withCsrfApp { app =>
        implicit val t: TileSetUp = setUpTile()
        val token = app.injector.instanceOf[CSRF.TokenProvider].generateToken

        status(vote(app, token)) === FORBIDDEN
        status(vote(app, token, "Csrf-Token" -> "forged")) === FORBIDDEN
        rate() === Some(0)
      }
    }

    "be refused without the token as JSON the gallery explains (vote-errors.js)" in {
      implicit val ex: Example = new Example
      withCsrfApp { app =>
        implicit val t: TileSetUp = setUpTile()
        val refused = vote(app, CsrfTestApp.token(app))
        status(refused) === FORBIDDEN
        (contentAsJson(refused) \ "error").as[String] === "csrf"
        (contentAsJson(refused) \ "reference").as[String] must beMatching("[0-9a-f]{8}")
        rate() === Some(0)
      }
    }

    "be answered as JSON when the round is closed, or the juror signed out" in {
      implicit val ex: Example = new Example
      withCsrfApp { app =>
        implicit val t: TileSetUp = setUpTile()
        val sessionToken = CsrfTestApp.token(app)
        TestData.setRoundColumns(round.getId, "active" -> false)
        val closed = vote(app, sessionToken, "Csrf-Token" -> sessionToken)
        status(closed) === CONFLICT
        (contentAsJson(closed) \ "error").as[String] === "round_closed"

        // the session has its token, but no user: signed out elsewhere
        val signedOut = route(app,
          FakeRequest(POST, s"/rate/round/${round.getId}/pageid/${image.pageId}/select/1?rates=${round.rates.id}")
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", "X-Requested-With" -> "XMLHttpRequest",
              "Csrf-Token" -> sessionToken)
            .withSession("csrfToken" -> sessionToken))
          .get
        status(signedOut) === UNAUTHORIZED
        (contentAsJson(signedOut) \ "error").as[String] === "unauthenticated"
        rate() === Some(0)
      }
    }

    "be refused as JSON, as in a closed round, to a juror stopped on the round, with the token (P6) [S-06]" in {
      implicit val ex: Example = new Example
      withCsrfApp { app =>
        implicit val t: TileSetUp = setUpTile()
        val sessionToken = CsrfTestApp.token(app)
        TestData.setRoundUserActive(round.getId, user.getId, active = false)
        val stopped = vote(app, sessionToken, "Csrf-Token" -> sessionToken)
        status(stopped) === CONFLICT
        (contentAsJson(stopped) \ "error").as[String] === "round_closed"
        rate() === Some(0)

        // active again: the vote is taken
        TestData.setRoundUserActive(round.getId, user.getId, active = true)
        status(vote(app, sessionToken, "Csrf-Token" -> sessionToken)) === OK
        rate() === Some(1)
      }
    }

    "be explained to the juror in the page's language: the gallery renders the texts" in {
      implicit val ex: Example = new Example
      withCsrfApp { app =>
        implicit val t: TileSetUp = setUpTile()
        val path = s"/gallery/round/${round.getId}/user/${user.getId}/page/1?rate=0"
        val page = route(app,
          FakeRequest(GET, path)
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html", ACCEPT_LANGUAGE -> "fr")
            .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contest.getId.toString))
          .get
        status(page) === OK
        val html = contentAsString(page)
        html must contain("data-vote-expired=\"Cette page a expiré. Rechargez-la et votez à nouveau.\"")
        html must contain("data-vote-closed=\"Ce tour n&#x27;est plus ouvert au vote.\"")
        html must contain("data-vote-not-found=\"Ce fichier ne vous est plus attribué. Rechargez la page.\"")
        html must contain("data-vote-forbidden=\"Vous ne pouvez plus voter dans ce tour. Rechargez la page.\"")
        html must contain("data-vote-reference=\"Référence : {0}\"")
        html must contain("data-vote-login-url=\"" + routes.LoginController.login(Some(path)).url + "\"")
        html must contain("javascripts/vote-errors.js")
      }
    }

    "be cast with the token the gallery page renders, in the Csrf-Token header" in {
      implicit val ex: Example = new Example
      withCsrfApp { app =>
        implicit val t: TileSetUp = setUpTile()
        // the juror's gallery, as the browser opens it: the filter gives the session a token
        val page = route(app,
          FakeRequest(GET, s"/gallery/round/${round.getId}/user/${user.getId}/page/1?rate=0")
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contest.getId.toString))
          .get
        status(page) === OK
        val rendered = """data-csrf-token="([^"]+)"""".r.findFirstMatchIn(contentAsString(page)).map(_.group(1))
        rendered must beSome
        val sessionToken = session(page).get("csrfToken")
        sessionToken must beSome

        val result = vote(app, sessionToken.get, "Csrf-Token" -> rendered.get)
        status(result) === OK
        contentAsString(result) === "success"
        rate() === Some(1)
      }
    }
  }

  "going back from the large view to the gallery [J-19]" should {

    def gallery(app: Application) =
      new GalleryController(galleryService, Helpers.stubControllerComponents(),
        new BlockingExecutionContext(app.actorSystem), TestBlocking.votes, PoolTxRunner,
        app.injector.instanceOf[LocalImageCacheService])

    def back(app: Application, pageId: Long, query: String = "")(implicit ex: Example) = {
      implicit val materializer: Materializer = app.materializer
      val path = s"/gallery/round/${round.getId}/user/${user.getId}/region/all/pageid/$pageId$query"
      call(gallery(app).listAtId(user.getId, pageId, "all", round.getId),
        FakeRequest(GET, path).withSession(Secured.UserName -> email, Secured.CurrentContestId -> contest.getId.toString))
    }

    "open the page with the file: the 15th file's is page 1, the 16th's page 2, which failed before" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        setUp()
        createSelection(createImages(20))
        val order = RoundList(round, user.getId).query.list().map(_.pageId)

        redirectLocation(back(app, order(14))) === Some(
          s"/gallery/round/${round.getId}/user/${user.getId}/page/1?sort=file#file-${order(14)}")
        redirectLocation(back(app, order(15))) === Some(
          s"/gallery/round/${round.getId}/user/${user.getId}/page/2?sort=file#file-${order(15)}")
      }
    }

    "open the page a file just voted out of the list was on, in file order" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        setUp()
        createSelection(createImages(40))
        val order = RoundList(round, user.getId).query.list().map(_.pageId)
        TestData.rateVote(order(20), user.getId, round.getId, 1)

        // 20 unrated files before it: page 2, where the juror was, not page 1
        redirectLocation(back(app, order(20), "?rate=0")) ===
          Some(s"/gallery/round/${round.getId}/user/${user.getId}/page/2?filter=unrated&sort=file#file-${order(20)}")
      }
    }

    "keep the list's filter, and open page 1 for a file not in the round" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        setUp()
        createSelection(createImages(20))
        val order = RoundList(round, user.getId).query.list().map(_.pageId)

        redirectLocation(back(app, order(16), "?rate=0")) ===
          Some(s"/gallery/round/${round.getId}/user/${user.getId}/page/2?filter=unrated&sort=file#file-${order(16)}")
        redirectLocation(back(app, 99999L)) === Some(
          s"/gallery/round/${round.getId}/user/${user.getId}/page/1?sort=file")
      }
    }
  }

  "the large view of a file just voted out of its list [J-36]" should {
    "show that file, not the list's first, which it went to before" in {
      implicit val ex: Example = new Example
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        setUp()
        val images = createImages(5)
        createSelection(images)
        val order = RoundList(round, user.getId).query.list().map(_.pageId)
        TestData.rateVote(order(3), user.getId, round.getId, -1)

        val result = runChecked(controller.large(user.getId, order(3), "all", round.getId))(
          request(s"/large/round/${round.getId}/user/${user.getId}/pageid/${order(3)}?rate=0"))
        status(result) mustEqual OK
        // in the juror's file order, in its place: the two files before it and the one after
        contentAsJson(result).as[Seq[JsValue]].map(f => (f \ "image" \ "pageId").as[Long]) ===
          Seq(order(1), order(2), order(3), order(4))

        // by rate, where its new rate puts it: after the unrated files
        val byRate = runChecked(controller.large(user.getId, order(3), "all", round.getId))(
          request(s"/large/round/${round.getId}/user/${user.getId}/pageid/${order(3)}?rate=0&sort=rate"))
        contentAsJson(byRate).as[Seq[JsValue]].map(f => (f \ "image" \ "pageId").as[Long]) ===
          Seq(order(2), order(4), order(3))
      }
    }
  }
}
