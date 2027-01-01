package controllers

import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.Rates
import db.scalikejdbc.{ImageJdbc, LegacyJuryOrgView, Round, RoundCriterion, RoundUser, User, UserContestJdbc, VoteJdbc}
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import org.mockito.MockitoSugar.mock
import play.api.Application
import play.api.mvc.ControllerComponents
import play.api.mvc.{AnyContentAsEmpty, AnyContentAsFormUrlEncoded, Request, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, Helpers}
import scalikejdbc.{DB, DBSession}
import services.distribution.{RoundConflictsService, RoundDistributionHandler}
import services.jobs.{JobJdbc, JobStatus, NewJob}
import services.{CriteriaSwitch, TestRoundServices}
import services.{GalleryService, LocalImageCacheService, RoundService}
import testkit.TestData
import testkit.Unique
import testkit.{CsrfTestApp, LogCapture, RoundFormSource, ScopedAppDbSpec, TestBlocking}
import ua.org.wikimedia.wlx.jury.CriteriaRate
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import scala.concurrent.Future

class MutationAuthorizationSpec extends ScopedAppDbSpec {

  private val galleryService = new GalleryService

  private def galleryController(app: Application) =
    new GalleryController(galleryService, Helpers.stubControllerComponents(),
      new BlockingExecutionContext(app.actorSystem), TestBlocking.votes, PoolTxRunner,
      app.injector.instanceOf[LocalImageCacheService])

  private def largeViewController =
    new LargeViewController(Helpers.stubControllerComponents(), galleryService, TestBlocking.votes, PoolTxRunner)

  private def imageDiscussionController =
    new ImageDiscussionController(Helpers.stubControllerComponents(), galleryService)

  // the app's components: stubControllerComponents' body parser drops the form
  private def roundController(app: Application) =
    new RoundController(
      app.injector.instanceOf[ControllerComponents],
      mock[ContestController],
      TestRoundServices.roundService(),
      new BlockingExecutionContext(app.actorSystem),
      app.injector.instanceOf[FormFileParser],
      app.injector.instanceOf[CriteriaSwitch],
      app.injector.instanceOf[RoundConflictsService], tx = PoolTxRunner
    )

  // "Jurors and voting", the round's jury page, a GET of the same builder the round form's Jurors panel's table had
  // (withAuthOn(blocking), ADMIN_ROLES, derived): its page and script requests switch the session or not as that did
  private def jurorsPage(app: Application) = app.injector.instanceOf[RoundReviewController]

  /** The round form as the edit page posts it, with `juror` as the round's juror. */
  private def saveRoundRequest(email: String, contestId: Long, roundId: Option[Long], name: String, juror: User) =
    FakeRequest(POST, "/admin/rounds/save")
      .withFormUrlEncodedBody(RoundFormSource.withSource(
        Seq(
          "number" -> "1", "name" -> name, "contest" -> contestId.toString, "roles" -> "jury",
          "distributeAfter" -> "true", "distribution" -> "0", "rates" -> "1", "minMpx" -> "", "minSize" -> "",
          "mediaType" -> "all", "jurors[0]" -> juror.getId.toString
        ) ++ roundId.map(id => "id" -> id.toString)): _*
      )
      .withSession(Secured.UserName -> email)
      .withCSRFToken

  private def image(id: Long, monumentId: String): Image =
    Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(monumentId))

  private def sessionRequest(method: String, url: String, email: String) =
    FakeRequest(method, url)
      .withSession(Secured.UserName -> email)
      .withCSRFToken

  /** The large view's vote form as its page posts it: the field naming the page's rating (`rates`, the round's rates
    * id), which every vote names (a form without it is refused before the gate), sent with the request's body
    * (`call`: an action applied to a request header alone gets an empty body).
    */
  private def voteForm[A](request: Request[A], round: Round) =
    request.withBody(
      AnyContentAsFormUrlEncoded(Map(LargeViewController.RatesField -> Seq(round.rates.id.toString))))

  /** The votes the example's request could have written: of its file, its juror or its round. */
  private def votesOf(pageId: Long, juror: User, round: Round): Int = {
    import scalikejdbc._
    sql"""SELECT COUNT(*) FROM vote WHERE page_id = $pageId OR jury_id = ${juror.getId}
          OR round_id = ${round.getId}""".map(_.int(1)).single().getOrElse(0)
  }

  /** The subject of a job an example queues: a round of the job's contest, stopped, so that no example's job names
    * another's round (the ids the database assigns, testing practices §1.9a); in the caller's session.
    */
  private def jobRound(contest: ContestJury, number: Int = 1)(implicit s: DBSession): Round =
    TestData.insertRound(Round(None, number, Some("Job's round"), contestId = contest.getId))

  private def expectUnauthorized(result: Future[Result]) = {
    status(result) mustEqual FORBIDDEN
  }

  "GalleryController.selectWS [S-07]" should {
    "reject cross-contest selection mutations" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val homeContest = TestData.insertContest("WLE", 2024, "Ukraine")
        val foreignContest = TestData.insertContest("WLM", 2024, "Poland")
        val foreignRound = TestData.insertRound(
          Round(None, 1, contestId = foreignContest.getId, rates = Round.binaryRound, active = true)
        )
        val juror = TestData.createAccount(
          User("Juror", Unique.email("juror"), None, Set("jury"), contestId = homeContest.id)
        )
        val pageId = Unique.pageIds(1).head
        TestData.insertImages(Seq(image(pageId, "PL-1001")))

        val result = runChecked(galleryController(app)
          .selectWS(foreignRound.getId, pageId, select = 1, rates = Some(foreignRound.rates.id)))(
          sessionRequest(POST, s"/rate/round/${foreignRound.getId}/pageid/$pageId/select/1?rate=0", juror.email))

        expectUnauthorized(result)
        votesOf(pageId, juror, foreignRound) === 0
      }
    }
  }

  "GalleryController.selectWS on the juror's own round [S-06]" should {
    "take votes only while the round is open to its jurors" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val contest = TestData.insertContest("WLE", 2024, "Ukraine")
        val juror =
          TestData.createAccount(User("Juror", Unique.email("juror"), None, Set("jury"), contestId = contest.id))
        val pageId = Unique.pageIds(1).head
        TestData.insertImages(Seq(image(pageId, "UA-1004")))

        def vote(round: Round) = {
          TestData.insertVote(pageId, 0, juror.getId, round.getId)
          val result = runChecked(galleryController(app)
            .selectWS(round.getId, pageId, select = 1, rates = Some(round.rates.id)))(
            sessionRequest(POST, s"/rate/round/${round.getId}/pageid/$pageId/select/1?rate=0", juror.email)
          )
          (status(result), VoteJdbc.findBy(pageId, juror.getId, round.getId).map(_.rate))
        }

        val open = TestData.insertRound(Round(None, 1, contestId = contest.getId, active = true))
        val stopped = TestData.insertRound(Round(None, 2, contestId = contest.getId, active = false))
        val distributing =
          TestData.insertRound(Round(None, 3, contestId = contest.getId, active = true, distributing = true))

        vote(open) === ((OK, Some(1)))
        vote(stopped) === ((CONFLICT, Some(0))) // e.g. a previous round frozen during a distribution
        vote(distributing) === ((CONFLICT, Some(0)))
      }
    }
  }

  // A vote's rate and file, the gallery's (selectWS, JSON) and the large view's (rateByPageId, a
  // page or a redirect): only a rate the round takes (Round.acceptsRate), stored in the
  // juror's own selection of the file; a file not assigned to the juror changes nothing (404).
  "a juror's vote, in the gallery and the large view" should {

    /** An example's contest, its juror and a file (`pageId`); `othersFile`, the page id of another juror's file,
      * and `noFile`, one no example writes: page ids from `Unique.pageIds`, the example's own. The helpers are its
      * methods, so that an example's `import w._` names its own file.
      */
    class Voting {
      val Seq(pageId, othersFile, noFile) = Unique.pageIds(3)

      val juror: User = {
        val contest = TestData.insertContest("WLE", 2024, "Ukraine")
        TestData.insertImages(Seq(image(pageId, "UA-1010")))
        TestData.createAccount(User("Juror", Unique.email("juror"), None, Set("jury"), contestId = contest.id))
      }

      /** A round of the juror's contest, of `rates` (half stars if `half`), the juror's selection
        * of the file there rated `rate`.
        */
      def roundOf(juror: User, rates: Rates, half: Boolean = false, active: Boolean = true,
          rate: Int = 0): Round = {
        val round = TestData.insertRound(
          Round(None, 1, contestId = juror.contestId.get, rates = rates, halfStar = half, active = active))
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, juror.getId, "jury", active = true)))
        TestData.insertVote(pageId, rate, juror.getId, round.getId)
        round
      }

      def stored(round: Round, juror: User, file: Long = pageId) =
        VoteJdbc.findBy(file, juror.getId, round.getId).map(_.rate)

      def gallery(app: Application, round: Round, juror: User, rate: Int, file: Long = pageId) = {
        implicit val materializer: Materializer = app.materializer
        runChecked(galleryController(app).selectWS(round.getId, file, rate, rates = Some(round.rates.id)))(
          sessionRequest(POST, s"/rate/round/${round.getId}/pageid/$file/select/$rate", juror.email))
      }

      def large(app: Application, round: Round, juror: User, rate: Int, file: Long = pageId,
          criteria: Option[Long] = None) = {
        implicit val materializer: Materializer = app.materializer
        call(largeViewController.rateByPageId(round.getId, file, rate, criteria = criteria),
          voteForm(sessionRequest(POST, s"/large/round/${round.getId}/pageid/$file/select/$rate", juror.email), round))
      }

      /** The gallery's answer to `rate` and the stored rate then; the same for the large view;
        * the file unrated before each.
        */
      def both(app: Application, round: Round, juror: User, rate: Int) = {
        TestData.rateVote(pageId, juror.getId, round.getId, 0)
        val inGallery = status(gallery(app, round, juror, rate))
        val afterGallery = stored(round, juror)
        TestData.rateVote(pageId, juror.getId, round.getId, 0)
        val inLarge = status(large(app, round, juror, rate))
        (inGallery, afterGallery, inLarge, stored(round, juror))
      }

      /** [[roundOf]] with criteria 1 and 2, the juror's vote's rates of them 3 and 4. */
      def criteriaRoundOf(juror: User): Round = {
        val round = roundOf(juror, Round.ratesById(10), rate = 7)
        import scalikejdbc._
        RoundCriterion.insert(round.getId, Seq(1L, 2L))
        val id = VoteJdbc.findBy(pageId, juror.getId, round.getId).get.getId
        sql"INSERT INTO criteria_rate (vote_id, criterion_id, rate) VALUES ($id, 1, 3), ($id, 2, 4)".update()
        roundDao.findById(round.getId).get
      }

      def criteriaOf(round: Round, juror: User, file: Long = pageId): Map[Long, Int] =
        VoteJdbc.findBy(file, juror.getId, round.getId).toSeq
          .flatMap(v => CriteriaRate.getRates(v.getId)).map(c => c.criterionId -> c.rate).toMap
    }

    "take -1, 0 and 1 in a binary round, and refuse 2 [S-08]" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = roundOf(juror, Round.binaryRound)
        both(app, round, juror, 1) === ((OK, Some(1), SEE_OTHER, Some(1)))
        both(app, round, juror, -1) === ((OK, Some(-1), SEE_OTHER, Some(-1)))
        both(app, round, juror, 0) === ((OK, Some(0), SEE_OTHER, Some(0)))
        both(app, round, juror, 2) === ((BAD_REQUEST, Some(0), BAD_REQUEST, Some(0)))
        (contentAsJson(gallery(app, round, juror, 2)) \ "error").as[String] === "invalid_rate"
        contentAsString(large(app, round, juror, 2)) must contain("vote.error.invalid.rate")
      }
    }

    "take 0 and 1..5 in a 1-5 round, and refuse 6 and negative rates [S-08]" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = roundOf(juror, Round.ratesById(5))
        both(app, round, juror, 0) === ((OK, Some(0), SEE_OTHER, Some(0)))
        both(app, round, juror, 1) === ((OK, Some(1), SEE_OTHER, Some(1)))
        both(app, round, juror, 5) === ((OK, Some(5), SEE_OTHER, Some(5)))
        both(app, round, juror, 6) === ((BAD_REQUEST, Some(0), BAD_REQUEST, Some(0)))
        both(app, round, juror, -1) === ((BAD_REQUEST, Some(0), BAD_REQUEST, Some(0)))
        both(app, round, juror, 99) === ((BAD_REQUEST, Some(0), BAD_REQUEST, Some(0)))
      }
    }

    "take half stars in a half-star round, in its stored units, up to all its stars" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        // 1-10 in half stars: five stars, a half star stored as 1, all five as 10
        val round = roundOf(juror, Round.ratesById(10), half = true)
        both(app, round, juror, 1) === ((OK, Some(1), SEE_OTHER, Some(1)))
        both(app, round, juror, 10) === ((OK, Some(10), SEE_OTHER, Some(10)))
        both(app, round, juror, 11) === ((BAD_REQUEST, Some(0), BAD_REQUEST, Some(0)))
        // 1-7 in half stars draws three stars: 6 at most
        val odd = roundOf(juror, Round.ratesById(7), half = true)
        both(app, odd, juror, 6) === ((OK, Some(6), SEE_OTHER, Some(6)))
        both(app, odd, juror, 7) === ((BAD_REQUEST, Some(0), BAD_REQUEST, Some(0)))
      }
    }

    "take no votes in a comments-only round [J-26]" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = roundOf(juror, Round.commentsOnlyRound)
        both(app, round, juror, 0) === ((BAD_REQUEST, Some(0), BAD_REQUEST, Some(0)))
        both(app, round, juror, 1) === ((BAD_REQUEST, Some(0), BAD_REQUEST, Some(0)))
      }
    }

    "check a criterion's rate as the file's" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = criteriaRoundOf(juror)
        status(large(app, round, juror, 11, criteria = Some(1L))) === BAD_REQUEST
        criteriaOf(round, juror) === Map(1L -> 3, 2L -> 4)
        status(large(app, round, juror, 10, criteria = Some(1L))) === SEE_OTHER
        criteriaOf(round, juror) === Map(1L -> 10, 2L -> 4)
        stored(round, juror) === Some(14)
      }
    }

    "take only criterion votes in a criteria round: 400 for the file's own rate, 404 for a criterion it hasn't" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = criteriaRoundOf(juror)
        // the file's own rate would overwrite the sum of its criteria: refused in both views
        val inGallery = gallery(app, round, juror, 5)
        status(inGallery) === BAD_REQUEST
        (contentAsJson(inGallery) \ "error").as[String] === "invalid_rate"
        val inLarge = large(app, round, juror, 5)
        status(inLarge) === BAD_REQUEST
        contentAsString(inLarge) must contain("vote.error.invalid.rate")
        // a criterion the round hasn't: not found, not a success
        val unknown = large(app, round, juror, 5, criteria = Some(3L))
        status(unknown) === NOT_FOUND
        contentAsString(unknown) must contain("error.not.found")
        stored(round, juror) === Some(7)
        criteriaOf(round, juror) === Map(1L -> 3, 2L -> 4)
      }
    }

    "refuse a criterion in a round without criteria, changing nothing" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = roundOf(juror, Round.ratesById(10), rate = 2)
        val result = large(app, round, juror, 5, criteria = Some(1L))
        status(result) === BAD_REQUEST
        contentAsString(result) must contain("vote.error.invalid.rate")
        stored(round, juror) === Some(2)
      }
    }

    "change only the juror's own criteria: 404 for another's file, 403 for an organiser and for another contest's juror [S-07]" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = criteriaRoundOf(juror)
        val other =
          TestData.createAccount(User("Other", Unique.email("other"), None, Set("jury"), contestId = juror.contestId))
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, other.getId, "jury", active = true)))
        TestData.insertImages(Seq(image(othersFile, "UA-1011")))
        val othersVote = TestData.insertVote(othersFile, 5, other.getId, round.getId)
        import scalikejdbc._
        sql"INSERT INTO criteria_rate (vote_id, criterion_id, rate) VALUES (${othersVote.getId}, 1, 5)".update()
        val organizer =
          TestData.createAccount(
            User("Organizer", Unique.email("organizer"), None, Set("organizer"), contestId = juror.contestId))
        val foreign = TestData.insertContest("WLM", 2024, "Poland")
        val outsider =
          TestData.createAccount(User("Outsider", Unique.email("outsider"), None, Set("jury"), contestId = foreign.id))

        // another juror's file: the juror has no selection of it
        status(large(app, round, juror, 1, file = othersFile, criteria = Some(1L))) === NOT_FOUND
        // an organiser never votes (Secured.VotePermission)
        status(large(app, round, organizer, 1, criteria = Some(1L))) === FORBIDDEN
        status(large(app, round, organizer, 1, file = othersFile, criteria = Some(1L))) === FORBIDDEN
        status(large(app, round, outsider, 1, criteria = Some(1L))) === FORBIDDEN
        // signed out: to the login page
        implicit val materializer: Materializer = app.materializer
        val signedOut = call(largeViewController.rateByPageId(round.getId, pageId, 1, criteria = Some(1L)),
          voteForm(FakeRequest(POST, s"/large/round/${round.getId}/pageid/$pageId/select/1?criteria=1").withCSRFToken,
            round))
        status(signedOut) === SEE_OTHER
        redirectLocation(signedOut) must beSome[String].which(_.startsWith(routes.LoginController.login(None).url))

        criteriaOf(round, juror) === Map(1L -> 3, 2L -> 4)
        criteriaOf(round, other, othersFile) === Map(1L -> 5)
        stored(round, juror) === Some(7)
        stored(round, other, othersFile) === Some(5)
      }
    }

    // Organizers are read-only (2026-11-10): a juror made an organizer keeps their round
    // assignment and votes, but votes no more, by any path (Secured.VotePermission).
    "refuse every vote of a juror made an organizer, keeping their votes, and still take a round juror's" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val w = new Voting()
        import w._
        val rated = roundOf(juror, Round.ratesById(5), rate = 3)
        val binary = roundOf(juror, Round.binaryRound, rate = 1)
        val criteria = criteriaRoundOf(juror)
        // the rated round's other juror, still one
        val other =
          TestData.createAccount(User("Other", Unique.email("other"), None, Set("jury"), contestId = juror.contestId))
        TestData.addRoundUsers(rated, Seq(RoundUser(rated.getId, other.getId, "jury", active = true)))
        TestData.insertVote(pageId, 0, other.getId, rated.getId)

        TestData.setRole(juror.getId, juror.contestId.get, "organizer")

        // the gallery's tiles and stars: a JSON 403 with the denial's reference, logged
        val (inGallery, lines) = LogCapture.ids(accounts = juror.id).lines("security.authz") {
          val result = gallery(app, rated, juror, 5)
          (status(result), contentAsJson(result))
        }
        inGallery._1 === FORBIDDEN
        (inGallery._2 \ "error").as[String] === "forbidden"
        lines.exists(line =>
          line.contains(s"""resource="round:${rated.getId}"""") &&
            line.contains("""requiredRoles="jury"""") && line.contains("reason=missing_role")) must beTrue
        status(gallery(app, binary, juror, -1)) === FORBIDDEN
        // the large view's buttons and stars: the denial page
        val inLarge = large(app, rated, juror, 5)
        status(inLarge) === FORBIDDEN
        contentAsString(inLarge) must not(contain("error.not.found"))
        status(large(app, binary, juror, -1)) === FORBIDDEN
        // its keys post the same form, by the region's path too (list.voteUrl)
        status(call(largeViewController.rateByPageId(rated.getId, pageId, 4, region = "all"),
          voteForm(sessionRequest(POST, s"/large/round/${rated.getId}/region/all/pageid/$pageId/select/4", juror.email),
            rated))) ===
          FORBIDDEN
        // a criterion's rate
        status(large(app, criteria, juror, 9, criteria = Some(1L))) === FORBIDDEN

        // their earlier votes stay
        stored(rated, juror) === Some(3)
        stored(binary, juror) === Some(1)
        stored(criteria, juror) === Some(7)
        criteriaOf(criteria, juror) === Map(1L -> 3, 2L -> 4)

        // the round's juror still votes, in both views
        status(gallery(app, rated, other, 4)) === OK
        stored(rated, other) === Some(4)
        status(large(app, rated, other, 2)) === SEE_OTHER
        stored(rated, other) === Some(2)

        // made a juror again, they vote again
        TestData.setRole(juror.getId, juror.contestId.get, User.JURY_ROLE)
        status(gallery(app, rated, juror, 5)) === OK
        stored(rated, juror) === Some(5)
        status(large(app, criteria, juror, 9, criteria = Some(1L))) === SEE_OTHER
        criteriaOf(criteria, juror) === Map(1L -> 9, 2L -> 4)
      }
    }

    "refuse the votes of an admin and of root, even with votes of their own in the round" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = roundOf(juror, Round.ratesById(5), rate = 3)
        // not addable by the round form (RoundService takes the contest's jurors only): as if
        // written before, or by hand
        val admin =
          TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = juror.contestId))
        val root =
          TestData.createAccount(User("Root", Unique.email("root"), roles = Set(User.ROOT_ROLE), password = Some("hash")))
        Seq(admin, root).foreach { user =>
          TestData.addRoundUsers(round, Seq(RoundUser(round.getId, user.getId, "jury", active = true)))
          TestData.insertVote(pageId, 1, user.getId, round.getId)
        }

        Seq(admin, root).foreach { user =>
          status(gallery(app, round, user, 5)) === FORBIDDEN
          status(large(app, round, user, 5)) === FORBIDDEN
          stored(round, user) === Some(1)
        }
        // the juror's own vote, untouched by theirs
        stored(round, juror) === Some(3)
        status(gallery(app, round, juror, 4)) === OK
        stored(round, juror) === Some(4)
      }
    }

    // The vote is checked by the role in the round's contest, whichever contest the session is
    // in (Secured.permitted tries the user's other active memberships).
    "check the role in the round's contest, not the session's: by membership, active only, root by its jury role" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val w = new Voting()
        import w._
        val a = juror.contestId.get
        val b = TestData.insertContest("WLM", 2024, "Poland").getId
        val round = roundOf(juror, Round.ratesById(5), rate = 0)

        /** The gallery's and the large view's answers to a vote of `rate`, the session in `contest`. */
        def votes(user: User, rate: Int, contest: Option[Long]) = {
          def request(url: String) = {
            val session = Seq(Secured.UserName -> user.email) ++ contest.map(Secured.CurrentContestId -> _.toString)
            FakeRequest(POST, url).withSession(session: _*).withCSRFToken
          }
          val inGallery =
            status(runChecked(galleryController(app).selectWS(round.getId, pageId, rate, rates = Some(round.rates.id)))(
              request(s"/rate/round/${round.getId}/pageid/$pageId/select/$rate")))
          val inLarge = status(call(largeViewController.rateByPageId(round.getId, pageId, rate),
            voteForm(request(s"/large/round/${round.getId}/pageid/$pageId/select/$rate"), round)))
          (inGallery, inLarge)
        }

        /** A user with a vote row of the file in A's round, as its round juror. */
        def assigned(user: User, rate: Int): User = {
          TestData.addRoundUsers(round, Seq(RoundUser(round.getId, user.getId, "jury", active = true)))
          TestData.insertVote(pageId, rate, user.getId, round.getId)
          user
        }

        // a juror of A, an organizer of B with the session there: votes in A's round
        TestData.addMembership(juror.getId, b, "organizer")
        votes(juror, 4, Some(b)) === ((OK, SEE_OTHER))
        stored(round, juror) === Some(4)

        // an organizer of A, a juror of B with the session there: refused in A's round
        val organizer = assigned(
          TestData.createAccount(
            User("Organizer", Unique.email("organizer"), None, Set("organizer"), contestId = Some(a))),
          rate = 2)
        TestData.addMembership(organizer.getId, b, User.JURY_ROLE)
        votes(organizer, 5, Some(b)) === ((FORBIDDEN, FORBIDDEN))
        votes(organizer, 5, Some(a)) === ((FORBIDDEN, FORBIDDEN))
        stored(round, organizer) === Some(2)

        // a round juror whose membership of A is deactivated (the edit form's "no role")
        val former = assigned(
          TestData.createAccount(
            User("Former", Unique.email("former"), None, Set("jury"), contestId = Some(a))),
          rate = 1)
        TestData.setRole(former.getId, a, User.NO_ROLE)
        votes(former, 5, Some(a)) === ((FORBIDDEN, FORBIDDEN))
        votes(former, 5, None) === ((FORBIDDEN, FORBIDDEN))
        stored(round, former) === Some(1)

        // root as a juror of A: votes, by that role
        val root = assigned(
          TestData.createAccount(
            User("Root", Unique.email("root"), roles = Set(User.ROOT_ROLE), password = Some("hash"))),
          rate = 0)
        TestData.addMembership(root.getId, a, User.JURY_ROLE)
        votes(root, 3, Some(a)) === ((OK, SEE_OTHER))
        stored(round, root) === Some(3)
        votes(root, 2, None) === ((OK, SEE_OTHER))
        stored(round, root) === Some(2)
      }
    }

    "change nothing in a stopped round: 409 in the gallery, back to the gallery from the large view [S-06]" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = roundOf(juror, Round.ratesById(5), active = false, rate = 2)
        status(gallery(app, round, juror, 4)) === CONFLICT
        val fromLarge = large(app, round, juror, 4)
        status(fromLarge) === SEE_OTHER
        redirectLocation(fromLarge) must beSome[String].which(_.startsWith(s"/gallery/round/${round.getId}/"))
        stored(round, juror) === Some(2)
      }
    }

    "change nothing for a juror stopped on the round (P6): 409 in the gallery, back to the gallery from the large view [S-06]" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = roundOf(juror, Round.ratesById(5), rate = 2)
        val other =
          TestData.createAccount(User("Other", Unique.email("other"), None, Set("jury"), contestId = juror.contestId))
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, other.getId, "jury", active = true)))
        TestData.insertVote(pageId, 3, other.getId, round.getId)
        TestData.setRoundUserActive(round.getId, juror.getId, active = false)

        val inGallery = gallery(app, round, juror, 4)
        status(inGallery) === CONFLICT
        (contentAsJson(inGallery) \ "error").as[String] === "round_closed"
        val fromLarge = large(app, round, juror, 4)
        status(fromLarge) === SEE_OTHER
        redirectLocation(fromLarge) must beSome[String].which(_.startsWith(s"/gallery/round/${round.getId}/"))
        stored(round, juror) === Some(2)

        // only the stopped juror: another juror of the round still votes
        status(gallery(app, round, other, 5)) === OK
        stored(round, other) === Some(5)

        // active again: the juror votes
        TestData.setRoundUserActive(round.getId, juror.getId, active = true)
        status(gallery(app, round, juror, 4)) === OK
        stored(round, juror) === Some(4)
      }
    }

    "be refused by the vote's statement itself for a stopped juror (a stop racing the vote, P6)" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = roundOf(juror, Round.ratesById(5), rate = 2)
        TestData.setRoundUserActive(round.getId, juror.getId, active = false)
        TestData.rateVote(pageId, juror.getId, round.getId, 4) === 0
        stored(round, juror) === Some(2)

      }
    }

    "be refused by the criterion vote's statement itself for a stopped juror (P6)" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = criteriaRoundOf(juror)
        TestData.setRoundUserActive(round.getId, juror.getId, active = false)
        val selection = VoteJdbc.findBy(pageId, juror.getId, round.getId).get
        CriteriaRate.updateRate(selection.getId, 1, 10) must beFalse
        criteriaOf(round, juror) === Map(1L -> 3, 2L -> 4)
        stored(round, juror) === Some(7)
      }
    }

    "change no criterion for a juror stopped on a criteria round (P6)" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = criteriaRoundOf(juror)
        TestData.setRoundUserActive(round.getId, juror.getId, active = false)

        val result = large(app, round, juror, 10, criteria = Some(1L))
        status(result) === SEE_OTHER
        redirectLocation(result) must beSome[String].which(_.startsWith(s"/gallery/round/${round.getId}/"))
        criteriaOf(round, juror) === Map(1L -> 3, 2L -> 4)
        stored(round, juror) === Some(7)
      }
    }

    "still take the votes of a juror with no round_user row (a legacy round's)" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = roundOf(juror, Round.ratesById(5), rate = 2)
        import scalikejdbc._
        sql"DELETE FROM round_user WHERE round_id = ${round.getId}".update()
        status(gallery(app, round, juror, 4)) === OK
        stored(round, juror) === Some(4)
        status(large(app, round, juror, 5)) === SEE_OTHER
        stored(round, juror) === Some(5)
      }
    }

    "change only the juror's own selection: a 404 for a file not assigned to them, another's kept" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = roundOf(juror, Round.ratesById(5), rate = 2)
        val other =
          TestData.createAccount(User("Other", Unique.email("other"), None, Set("jury"), contestId = juror.contestId))
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, other.getId, "jury", active = true)))
        TestData.insertImages(Seq(image(othersFile, "UA-1011")))
        TestData.insertVote(othersFile, 3, other.getId, round.getId)

        // the juror has no selection of the file: not found, and none created
        val inGallery = gallery(app, round, juror, 5, file = othersFile)
        status(inGallery) === NOT_FOUND
        (contentAsJson(inGallery) \ "error").as[String] === "not_found"
        val inLarge = large(app, round, juror, 4, file = othersFile)
        status(inLarge) === NOT_FOUND
        contentAsString(inLarge) must contain("error.not.found")
        // nor a file not in the round at all
        status(gallery(app, round, juror, 5, file = noFile)) === NOT_FOUND
        status(large(app, round, juror, 4, file = noFile)) === NOT_FOUND
        stored(round, juror, othersFile) must beNone
        stored(round, juror, noFile) must beNone
        stored(round, other, othersFile) === Some(3)
        stored(round, juror) === Some(2)
        // the juror's own file, voted again with its stored rate: found, not a 404
        status(gallery(app, round, juror, 2)) === OK
        status(large(app, round, juror, 2)) === SEE_OTHER
      }
    }

    "refuse another contest's juror, changing nothing [S-07]" in {
      testDbApp { app =>
        val w = new Voting()
        import w._
        val round = roundOf(juror, Round.ratesById(5), rate = 2)
        val foreign = TestData.insertContest("WLM", 2024, "Poland")
        val outsider =
          TestData.createAccount(User("Outsider", Unique.email("outsider"), None, Set("jury"), contestId = foreign.id))
        status(gallery(app, round, outsider, 4)) === FORBIDDEN
        status(large(app, round, outsider, 4)) === FORBIDDEN
        stored(round, juror) === Some(2)
        stored(round, outsider) must beNone
      }
    }
  }

  "JobController [A-06]" should {
    "let only the admins of the job's contest see, cancel or retry it" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val home = TestData.insertContest("WLE", 2024, "Ukraine")
        val foreign = TestData.insertContest("WLM", 2024, "Poland")
        val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = home.id))
        val scheduler = TestRoundServices.inlineScheduler(TestRoundServices.handler())
        val job = DB.localTx { implicit s =>
          scheduler.enqueue(NewJob(
            RoundDistributionHandler.Kind, contestId = foreign.id,
            subjectType = Some("round"),
            subjectId = jobRound(foreign).id))
            .toOption.get
        }
        val controller = new JobController(
          app.injector.instanceOf[ControllerComponents], scheduler, new BlockingExecutionContext(app.actorSystem),
          PoolTxRunner)

        // another contest's job is answered as a missing one
        status(runChecked(controller.status(job.id))(
          sessionRequest(GET, s"/admin/jobs/${job.id}", admin.email))) === NOT_FOUND
        status(runChecked(controller.cancel(job.id))(
          sessionRequest(POST, s"/admin/jobs/${job.id}/cancel", admin.email))) === NOT_FOUND
        JobJdbc.findById(job.id).map(_.status) === Some(JobStatus.Running)

        val own = TestData.createAccount(User("Own", Unique.email("own"), None, Set("admin"), contestId = foreign.id))
        val ok = runChecked(controller.status(job.id))(sessionRequest(GET, s"/admin/jobs/${job.id}", own.email))
        status(ok) === OK
        (contentAsJson(ok) \ "status").as[String] === "running"

        // a job that hasn't failed isn't retried; the admin is told why, in a message
        val retried =
          runChecked(controller.retry(job.id))(sessionRequest(POST, s"/admin/jobs/${job.id}/retry", own.email))
        status(retried) === SEE_OTHER
        flash(retried).get("error") must beSome("Can't retry: the job is running, not failed.")
      }
    }

    "answer another contest's job exactly as a missing one, logging the denial" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val home = TestData.insertContest("WLE", 2024, "Ukraine")
        val foreign = TestData.insertContest("WLM", 2024, "Poland")
        val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = home.id))
        val scheduler = TestRoundServices.inlineScheduler(TestRoundServices.handler())
        val job = DB.localTx { implicit s =>
          scheduler.enqueue(NewJob(
            RoundDistributionHandler.Kind, contestId = foreign.id,
            subjectType = Some("round"),
            subjectId = jobRound(foreign).id))
            .toOption.get
        }
        // below the ids the database assigns (from 1,000,000), so no job has it, whatever other examples queue
        val missing = 999999L
        val controller = new JobController(
          app.injector.instanceOf[ControllerComponents], scheduler, new BlockingExecutionContext(app.actorSystem),
          PoolTxRunner)

        val (answers, logged) = LogCapture.ids(accounts = admin.id).lines("security.authz") {
          for (id <- Seq(job.id, missing)) yield {
            val polled = runChecked(controller.status(id))(sessionRequest(GET, s"/admin/jobs/$id", admin.email))
            val cancelled =
              runChecked(controller.cancel(id))(sessionRequest(POST, s"/admin/jobs/$id/cancel", admin.email))
            // the page names no id; only its forms' CSRF tokens and the poll's log reference differ between requests
            def body(result: Future[Result]) =
              contentAsString(result).replaceAll("name=\"csrfToken\" value=\"[^\"]*\"", "csrfToken")
                .replaceAll("\"reference\":\"[0-9a-f]{8}\"", "reference")
            (status(polled), body(polled), status(cancelled), body(cancelled))
          }
        }
        val Seq(foreignJob, missingJob) = answers
        foreignJob === missingJob
        foreignJob._1 === NOT_FOUND
        foreignJob._3 === NOT_FOUND
        // the other contest's job's two requests are logged as denials, the missing one's not
        logged.size === 2
        forall(logged)(_ must contain(s"resource=\"job:${job.id}\""))
        forall(logged)(_ must contain(s"targetContestId=${foreign.getId}"))
        JobJdbc.findById(job.id).map(_.status) === Some(JobStatus.Running)
      }
    }

    "go back only to a local page after Cancel, else to the job's contest's rounds" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val contest = TestData.insertContest("WLE", 2024, "Ukraine")
        val admin =
          TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id))
        val scheduler = TestRoundServices.inlineScheduler(TestRoundServices.handler())
        val job = DB.localTx { implicit s =>
          scheduler.enqueue(NewJob(
            RoundDistributionHandler.Kind, contestId = contest.id,
            subjectType = Some("round"),
            subjectId = jobRound(contest).id))
            .toOption.get
        }
        val controller = new JobController(
          app.injector.instanceOf[ControllerComponents], scheduler, new BlockingExecutionContext(app.actorSystem),
          PoolTxRunner)
        def cancel(returnTo: String) = {
          val result = call(controller.cancel(job.id),
            adminPost(s"/admin/jobs/${job.id}/cancel", admin.email, "returnTo" -> returnTo))
          status(result) === SEE_OTHER
          redirectLocation(result)
        }
        val rounds = routes.RoundController.rounds(contest.id).url

        cancel("/admin/rounds?contestId=1") === Some("/admin/rounds?contestId=1")
        cancel("/\\evil.example") === Some(rounds)
        cancel("https://evil.example") === Some(rounds)
        cancel("//evil.example") === Some(rounds)
      }
    }
  }

  "an admin of two contests, with the session in the other one" should {
    // contest A's job and round, and three admins: of A and B, of B only, and of B with
    // A's membership deactivated
    def setup(app: Application) = {
      val a = TestData.insertContest("WLE", 2024, "Ukraine")
      val b = TestData.insertContest("WLM", 2024, "Poland")
      val both = TestData.createAccount(User("Both", Unique.email("both"), None, Set("admin"), contestId = a.id))
      TestData.addMembership(both.getId, b.getId, "admin")
      val bOnly = TestData.createAccount(User("B only", Unique.email("bonly"), None, Set("admin"), contestId = b.id))
      val former =
        TestData.createAccount(User("Former", Unique.email("former"), None, Set(User.NO_ROLE), contestId = a.id))
      TestData.addMembership(former.getId, b.getId, "admin")
      val scheduler = TestRoundServices.inlineScheduler(TestRoundServices.handler())
      val job = DB.localTx { implicit s =>
        scheduler.enqueue(NewJob(
          RoundDistributionHandler.Kind, contestId = a.id,
          subjectType = Some("round"),
          subjectId = jobRound(a, number = 2).id))
          .toOption.get
      }
      val round = TestData.insertRound(Round(None, 1, Some("A's round"), contestId = a.getId, active = true))
      val juror = TestData.createAccount(User("Juror", Unique.email("juror"), None, Set("jury"), contestId = a.id))
      TestData.addRoundUsers(round, Seq(RoundUser(round.getId, juror.getId, "jury", active = true)))
      val jobs = new JobController(
        app.injector.instanceOf[ControllerComponents], scheduler, new BlockingExecutionContext(app.actorSystem),
        PoolTxRunner)
      (b, both, bOnly, former, job, round, jobs)
    }

    def inContest(method: String, url: String, email: String, contestId: Long) =
      FakeRequest(method, url)
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contestId.toString)
        .withHeaders("X-Requested-With" -> "XMLHttpRequest")
        .withCSRFToken

    "see A's job status and count A's round's new files, without switching the session" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (b, both, _, _, job, round, jobs) = setup(app)

        val status1 = runChecked(jobs.status(job.id))(inContest(GET, s"/admin/jobs/${job.id}", both.email, b.getId))
        status(status1) === OK
        (contentAsJson(status1) \ "status").as[String] === "running"
        session(status1).get(Secured.CurrentContestId) must beNone

        val url = s"/admin/rounds/newfiles?id=${round.getId}"
        val count = runChecked(roundController(app).newFilesCount(round.getId))(inContest(GET, url, both.email, b.getId))
        status(count) === OK
        (contentAsJson(count) \ "count").as[Long] === 0L
        session(count).get(Secured.CurrentContestId) must beNone

        val table = runChecked(jurorsPage(app).jurors(round.getId, 0, None, None, None))(
          inContest(GET, s"/admin/rounds/${round.getId}/jurors", both.email, b.getId))
        status(table) === OK
        session(table).get(Secured.CurrentContestId) must beNone
      }
    }

    "still be denied A's job and round as an admin of B only, or with A's membership deactivated" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (b, _, bOnly, former, job, round, jobs) = setup(app)

        Seq(bOnly, former).foreach { admin =>
          // A's job is answered as a missing one
          val denied = runChecked(jobs.status(job.id))(inContest(GET, s"/admin/jobs/${job.id}", admin.email, b.getId))
          status(denied) === NOT_FOUND
          (contentAsJson(denied) \ "error").as[String] === "not_found"

          status(runChecked(jobs.cancel(job.id))(
            inContest(POST, s"/admin/jobs/${job.id}/cancel", admin.email, b.getId))) === NOT_FOUND

          val count = runChecked(roundController(app).newFilesCount(round.getId))(
            inContest(GET, s"/admin/rounds/newfiles?id=${round.getId}", admin.email, b.getId))
          status(count) === FORBIDDEN
          (contentAsJson(count) \ "error").as[String] === "forbidden"

          status(runChecked(jurorsPage(app).jurors(round.getId, 0, None, None, None))(
            inContest(GET, s"/admin/rounds/${round.getId}/jurors", admin.email, b.getId))) ===
            FORBIDDEN
        }
        JobJdbc.findById(job.id).map(_.status) === Some(JobStatus.Running)
      }
    }
  }

  "a juror of contest C who is an admin of contest A, with the session in C" should {
    // the admin permission is found only in A, so a page request switches the session to A
    def setup() = {
      val a = TestData.insertContest("WLE", 2024, "Ukraine")
      val c = TestData.insertContest("WLM", 2024, "Poland")
      val user =
        TestData.createAccount(User("Juror and admin", Unique.email("mixed"), None, Set("jury"), contestId = c.id))
      TestData.addMembership(user.getId, a.getId, "admin")
      val round = TestData.insertRound(Round(None, 1, Some("A's round"), contestId = a.getId, active = true))
      (a, c, user, round)
    }

    def inC(method: String, url: String, email: String, c: Long, headers: (String, String)*) =
      FakeRequest(method, url)
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> c.toString)
        .withHeaders(headers: _*)
        .withCSRFToken

    "load A's jurors page by script without switching the session, but switch it for a page" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (a, c, user, round) = setup()
        def table(headers: (String, String)*) = runChecked(jurorsPage(app).jurors(round.getId, 0, None, None, None))(
          inC(GET, s"/admin/rounds/${round.getId}/jurors", user.email, c.getId, headers: _*))

        val xhr = table("X-Requested-With" -> "XMLHttpRequest")
        status(xhr) === OK
        session(xhr).get(Secured.CurrentContestId) must beNone

        val fetched = table("Sec-Fetch-Mode" -> "cors")
        status(fetched) === OK
        session(fetched).get(Secured.CurrentContestId) must beNone

        val page = table()
        status(page) === OK
        session(page).get(Secured.CurrentContestId) === Some(a.getId.toString)

        val navigated = table("Sec-Fetch-Mode" -> "navigate")
        status(navigated) === OK
        session(navigated).get(Secured.CurrentContestId) === Some(a.getId.toString)
      }
    }

    "stop A's round by a form POST without switching the session" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (_, c, user, round) = setup()

        val result = call(
          roundController(app).setRound(),
          FakeRequest(POST, "/admin/setround")
            .withFormUrlEncodedBody("currentId" -> round.getId.toString, "setActive" -> "false")
            .withSession(Secured.UserName -> user.email, Secured.CurrentContestId -> c.getId.toString)
            .withCSRFToken
        )

        status(result) === SEE_OTHER
        roundDao.findById(round.getId).map(_.active) must beSome(false)
        session(result).get(Secured.CurrentContestId) must beNone
      }
    }
  }

  "the image cache status" should {
    "answer JSON: 401 signed out, 403 to a non-admin, the progress to an admin" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val a = TestData.insertContest("WLE", 2024, "Ukraine")
        val round = TestData.insertRound(Round(None, 1, Some("A's round"), contestId = a.getId, active = true))
        val juror = TestData.createAccount(User("Juror", Unique.email("juror"), None, Set("jury"), contestId = a.id))
        val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = a.id))
        val images = app.injector.instanceOf[ImageController]
        val contestUrl = s"/contest/${a.getId}/images/cache/status"
        val roundUrl = s"/contest/${a.getId}/round/${round.getId}/images/cache/status"
        def statuses(request: String => FakeRequest[AnyContentAsEmpty.type]) = Seq(
          runChecked(images.imageCacheStatus(a.getId))(request(contestUrl)),
          runChecked(images.roundImageCacheStatus(a.getId, round.getId))(request(roundUrl))
        )

        statuses(url => FakeRequest(GET, url)).foreach { signedOut =>
          status(signedOut) === UNAUTHORIZED
          (contentAsJson(signedOut) \ "error").as[String] === "unauthenticated"
        }
        statuses(url => FakeRequest(GET, url).withSession(Secured.UserName -> juror.email)).foreach { denied =>
          status(denied) === FORBIDDEN
          (contentAsJson(denied) \ "error").as[String] === "forbidden"
          (contentAsJson(denied) \ "reference").as[String] must beMatching("[0-9a-f]{8}")
        }
        statuses(url => FakeRequest(GET, url).withSession(Secured.UserName -> admin.email)).foreach { allowed =>
          status(allowed) === OK
          (contentAsJson(allowed) \ "running").as[Boolean] === false
        }
        ok
      }
    }
  }

  // "Download images locally" (the files page's and the round form's): posted by script
  // (async-form.js) a 204 and JSON refusals, so the page stays where it is; posted as a form, back to
  // the page's cache section (its heading's id) and the denial page
  "starting the local image cache [S-07]" should {
    "answer a script with 204 and a form with the page at its section; refuse the others, as JSON to a script" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val a = TestData.insertContest("WLE", 2024, "Ukraine")
        val b = TestData.insertContest("WLM", 2024, "Poland")
        val round = TestData.insertRound(Round(None, 1, Some("A's round"), contestId = a.getId, active = true))
        val bRound = TestData.insertRound(Round(None, 1, Some("B's round"), contestId = b.getId, active = true))
        val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = a.id))
        val organizer = TestData.createAccount(User("Org", Unique.email("org"), None, Set("organizer"), contestId = a.id))
        val juror = TestData.createAccount(User("Juror", Unique.email("juror"), None, Set("jury"), contestId = a.id))
        val images = app.injector.instanceOf[ImageController]
        val contestUrl = s"/contest/${a.getId}/images/cache/start"
        def roundUrl(r: Round) = s"/contest/${a.getId}/round/${r.getId}/images/cache/start"
        val script = "X-Requested-With" -> "XMLHttpRequest"
        def starts(email: Option[String], headers: (String, String)*) = {
          def req(url: String) = {
            val base = FakeRequest(POST, url).withHeaders(headers: _*)
            email.fold(base)(e => base.withSession(Secured.UserName -> e)).withCSRFToken
          }
          Seq(
            call(images.startImageCache(a.getId), req(contestUrl)),
            call(images.startRoundImageCache(a.getId, round.getId), req(roundUrl(round))))
        }

        // the admin: a form back to the section, a script 204 with no body
        starts(Some(admin.email)).map(redirectLocation(_)) === Seq(
          Some(s"/contest/${a.getId}/images#image-cache"),
          Some(s"/admin/rounds/${round.getId}/rules#round-rules-cache"))
        starts(Some(admin.email), script).foreach { started =>
          status(started) === NO_CONTENT
          contentAsString(started) === ""
        }
        // another contest's round: not found, as JSON to a script
        val other = call(images.startRoundImageCache(a.getId, bRound.getId),
          FakeRequest(POST, roundUrl(bRound)).withHeaders(script).withSession(
            Secured.UserName -> admin.email).withCSRFToken)
        status(other) === NOT_FOUND
        (contentAsJson(other) \ "error").as[String] === "round_not_found"

        // an organizer or a juror: the denial page to a form, JSON 403 with a reference to a script
        for (user <- Seq(organizer, juror)) {
          starts(Some(user.email)).foreach { denied =>
            status(denied) === FORBIDDEN
            contentType(denied) must beSome("text/html")
          }
          starts(Some(user.email), script).foreach { denied =>
            status(denied) === FORBIDDEN
            (contentAsJson(denied) \ "error").as[String] === "forbidden"
            (contentAsJson(denied) \ "reference").as[String] must beMatching("[0-9a-f]{8}")
          }
        }
        // signed out: the login page to a form, JSON 401 to a script
        starts(None).foreach(r => redirectLocation(r) must beSome(startWith("/auth")))
        starts(None, script).foreach { signedOut =>
          status(signedOut) === UNAUTHORIZED
          (contentAsJson(signedOut) \ "error").as[String] === "unauthenticated"
        }
        // a browser's own fetch says so by Sec-Fetch-Mode alone
        starts(Some(juror.email), "Sec-Fetch-Mode" -> "cors").foreach(r => contentType(r) must beSome("application/json"))
        ok
      }
    }
  }

  "starting the local image cache through the router, CSRF on [S-07]" should {
    "take a script's post with the token in the Csrf-Token header alone, refuse one without as JSON" in {
      CsrfTestApp.withCsrfApp { app =>
        implicit val materializer: Materializer = app.materializer
        val a = TestData.insertContest("WLE", 2024, "Ukraine")
        val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = a.id))
        val sessionToken = CsrfTestApp.token(app)
        def start(header: Option[String]) = route(app,
          FakeRequest(POST, s"/contest/${a.getId}/images/cache/start")
            .withHeaders(Seq(COOKIE -> "PLAY_SESSION=x", "X-Requested-With" -> "XMLHttpRequest") ++
              header.map("Csrf-Token" -> _): _*)
            .withSession(Secured.UserName -> admin.email, "csrfToken" -> sessionToken))
          .get
        val accepted = start(Some(sessionToken))
        status(accepted) === NO_CONTENT
        val refused = start(None)
        status(refused) === FORBIDDEN
        (contentAsJson(refused) \ "error").as[String] === "csrf"
      }
    }
  }

  "a round's cache, started or read through a contest" should {
    "be refused for a round of another contest, by its admin there or not" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val a = TestData.insertContest("WLE", 2024, "Ukraine")
        val b = TestData.insertContest("WLM", 2024, "Poland")
        val aRound = TestData.insertRound(Round(None, 1, Some("A's round"), contestId = a.getId, active = true))
        val bRound = TestData.insertRound(Round(None, 1, Some("B's round"), contestId = b.getId, active = true))
        val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = a.id))
        val images = app.injector.instanceOf[ImageController]
        def statusOf(round: Round) = runChecked(images.roundImageCacheStatus(a.getId, round.getId))(
          sessionRequest(GET, s"/contest/${a.getId}/round/${round.getId}/images/cache/status", admin.email))
        def start(round: Round) = call(images.startRoundImageCache(a.getId, round.getId),
          sessionRequest(POST, s"/contest/${a.getId}/round/${round.getId}/images/cache/start", admin.email))

        status(statusOf(bRound)) === NOT_FOUND
        (contentAsJson(statusOf(bRound)) \ "error").as[String] === "round_not_found"
        status(start(bRound)) === NOT_FOUND

        status(statusOf(aRound)) === OK
        status(start(aRound)) === SEE_OTHER
        redirectLocation(start(aRound)) must beSome(endWith("#round-rules-cache"))
      }
    }
  }

  "a round's organizer views" should {
    // contests A and B, B's rounds with and without the legacy jury_org_view flag (ignored)
    def setup() = {
      val a = TestData.insertContest("WLE", 2024, "Ukraine")
      val b = TestData.insertContest("WLM", 2024, "Poland")
      val open = TestData.insertRound(
        Round(None, 1, Some("B open round"), contestId = b.getId, active = true))
      LegacyJuryOrgView.set(open.getId)
      val closed = TestData.insertRound(Round(None, 2, Some("B closed round"), contestId = b.getId, active = true))
      (a, b, open, closed)
    }

    def roundStat(app: Application, round: Round, email: String) = {
      implicit val materializer: Materializer = app.materializer
      call(roundController(app).roundStat(round.getId),
        FakeRequest(GET, s"/roundstat/${round.getId}").withSession(Secured.UserName -> email).withCSRFToken)
    }

    "be refused to a juror of another contest, and to one deactivated in the round's" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (a, b, open, _) = setup()
        val outsider =
          TestData.createAccount(User("Outsider", Unique.email("outsider"), None, Set("jury"), contestId = a.id))
        val former = TestData.createAccount(User("Former", Unique.email("former"), None, Set("jury"), contestId = a.id))
        TestData.addMembership(former.getId, b.getId, User.NO_ROLE)

        Seq(outsider, former).foreach { juror =>
          status(roundStat(app, open, juror.email)) === FORBIDDEN
          Secured.inContest(Secured.inCurrentContest(juror, None), b.getId).canViewOrgInfo(open) === false

          val gallery = call(galleryController(app).list(0, 1, "all", open.getId),
            FakeRequest(GET, s"/gallery/round/${open.getId}").withSession(Secured.UserName -> juror.email))
          status(gallery) === FORBIDDEN
          contentAsString(gallery) must not(contain("B open round"))
        }
        ok
      }
    }

    "be refused to a juror of the round, with the legacy flag set or not, and open to its organizers and root" in {
      testDbApp { app =>
        val (_, b, open, closed) = setup()
        val juror = TestData.createAccount(User("Juror", Unique.email("juror"), None, Set("jury"), contestId = b.id))
        Seq(open, closed).foreach(r =>
          TestData.addRoundUsers(r, Seq(RoundUser(r.getId, juror.getId, "jury", active = true))))
        val organizer = TestData.createAccount(User("Org", Unique.email("org"), None, Set("organizer"), contestId = b.id))
        val root =
          TestData.createAccount(User("Root", Unique.email("root"), roles = Set(User.ROOT_ROLE), password = Some("hash")))

        status(roundStat(app, open, juror.email)) === FORBIDDEN
        status(roundStat(app, closed, juror.email)) === FORBIDDEN
        Seq(organizer, root).foreach { user =>
          status(roundStat(app, open, user.email)) === OK
          status(roundStat(app, closed, user.email)) === OK
        }
        ok
      }
    }

    // only those RoundController.setRoundUser lets in (Secured.administersRound): organizers
    // are read-only, and were refused on click
    "show the jurors' pause buttons to the contest's admins and root, not to its organizers" in {
      testDbApp { app =>
        val (a, b, open, _) = setup()
        val juror = TestData.createAccount(User("Juror", Unique.email("juror"), None, Set("jury"), contestId = b.id))
        TestData.addRoundUsers(open, Seq(RoundUser(open.getId, juror.getId, "jury", active = true)))
        // the table lists the jurors with votes in the round
        val pageId = Unique.pageIds(1).head
        TestData.insertImages(Seq(image(pageId, "PL-1020")))
        TestData.insertVote(pageId, 0, juror.getId, open.getId)
        val organizer = TestData.createAccount(User("Org", Unique.email("org"), None, Set("organizer"), contestId = b.id))
        val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = b.id))
        // an organizer of B who administers A
        val adminOfA =
          TestData.createAccount(User("Admin of A", Unique.email("admina"), None, Set("admin"), contestId = a.id))
        TestData.addMembership(adminOfA.getId, b.getId, "organizer")
        val root =
          TestData.createAccount(User("Root", Unique.email("root"), roles = Set(User.ROOT_ROLE), password = Some("hash")))

        def pauseButtons(user: User) = {
          val page = roundStat(app, open, user.email)
          status(page) === OK
          val doc = Jsoup.parse(contentAsString(page))
          (doc.select("form[id^=set-active-form-]").size, doc.select("thead th").text)
        }

        pauseButtons(admin)._1 === 1
        pauseButtons(admin)._2 must contain("Pause/Resume")
        pauseButtons(root)._1 === 1
        Seq(organizer, adminOfA).foreach { user =>
          pauseButtons(user)._1 === 0
          pauseButtons(user)._2 must not(contain("Pause/Resume"))
        }
        ok
      }
    }
  }

  "an admin of both contests, with the session in A" should {
    "be refused B's round's image cache through A's contest" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val a = TestData.insertContest("WLE", 2024, "Ukraine")
        val b = TestData.insertContest("WLM", 2024, "Poland")
        val aRound = TestData.insertRound(Round(None, 1, Some("A's round"), contestId = a.getId, active = true))
        val bRound = TestData.insertRound(Round(None, 1, Some("B's round"), contestId = b.getId, active = true))
        val both = TestData.createAccount(User("Both", Unique.email("both"), None, Set("admin"), contestId = a.id))
        TestData.addMembership(both.getId, b.getId, "admin")
        val images = app.injector.instanceOf[ImageController]
        def inA(method: String, url: String) =
          FakeRequest(method, url)
            .withSession(Secured.UserName -> both.email, Secured.CurrentContestId -> a.getId.toString)
            .withCSRFToken
        def statusOf(round: Round) = call(images.roundImageCacheStatus(a.getId, round.getId),
          inA(GET, s"/contest/${a.getId}/round/${round.getId}/images/cache/status"))
        def start(round: Round) = call(images.startRoundImageCache(a.getId, round.getId),
          inA(POST, s"/contest/${a.getId}/round/${round.getId}/images/cache/start"))

        status(statusOf(bRound)) === NOT_FOUND
        status(start(bRound)) === NOT_FOUND

        status(statusOf(aRound)) === OK
      }
    }
  }

  "a juror of A and B, with the session in A, and B's round with the legacy jury_org_view flag" should {
    // B's round with the flag set (ignored), the juror listed in it; a juror of A only
    def setup() = {
      val a = TestData.insertContest("WLE", 2024, "Ukraine")
      val b = TestData.insertContest("WLM", 2024, "Poland")
      val bRound = TestData.insertRound(
        Round(None, 1, Some("B open round"), contestId = b.getId, active = true))
      LegacyJuryOrgView.set(bRound.getId)
      val both = TestData.createAccount(User("Both", Unique.email("both"), None, Set("jury"), contestId = a.id))
      TestData.addMembership(both.getId, b.getId, "jury")
      TestData.addRoundUsers(bRound, Seq(RoundUser(bRound.getId, both.getId, "jury", active = true)))
      val aOnly = TestData.createAccount(User("A only", Unique.email("aonly"), None, Set("jury"), contestId = a.id))
      (a, b, bRound, both, aOnly)
    }

    def inA(url: String, email: String, a: Long) =
      FakeRequest(GET, url)
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> a.toString)
        .withCSRFToken

    "be refused B's round stat, though a juror of the round" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (a, _, bRound, both, _) = setup()

        val stat = call(roundController(app).roundStat(bRound.getId),
          inA(s"/roundstat/${bRound.getId}", both.email, a.getId))
        status(stat) === FORBIDDEN
      }
    }

    "still be refused to a juror of A only, B's current round stat too" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (a, b, bRound, _, aOnly) = setup()

        // a juror has no round stat: the 403 page at once, not a redirect to one
        val current = call(roundController(app).currentRoundStat(Some(b.getId)),
          inA(s"/roundstat?contestId=${b.getId}", aOnly.email, a.getId))
        status(current) === FORBIDDEN
        redirectLocation(current) must beNone
        contentAsString(current) must not(contain("B open round"))

        status(call(roundController(app).roundStat(bRound.getId),
          inA(s"/roundstat/${bRound.getId}", aOnly.email, a.getId))) === FORBIDDEN
      }
    }

    "never send an admin of A who is a juror of B to B's round stat, filter or not" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (a, b, bRound, _, _) = setup()
        val adminA = TestData.createAccount(User("Admin A", Unique.email("admina"), None, Set("admin"), contestId = a.id))
        TestData.addMembership(adminA.getId, b.getId, "jury")
        TestData.addRoundUsers(bRound, Seq(RoundUser(bRound.getId, adminA.getId, "jury", active = true)))

        // their open round in B is one they may vote in, not see the statistics of: B's
        // statistics refused at once (the 403 page), whatever the filter, never a redirect to it
        forall(Seq("", "&type=rated", "&status=active&order=newest")) { q =>
          val current = call(roundController(app).currentRoundStat(Some(b.getId)),
            inA(s"/roundstat?contestId=${b.getId}$q", adminA.email, a.getId))
          status(current) === FORBIDDEN
          redirectLocation(current) must beNone
          // nothing of B's round statistics: no link to them, no round row (the 403 page's bar
          // may name the round as their own juror round, which they may see)
          contentAsString(current) must not(contain(s"/roundstat/${bRound.getId}"))
          contentAsString(current) must not(contain("round-stat-rounds"))
        }
        status(call(roundController(app).roundStat(bRound.getId),
          inA(s"/roundstat/${bRound.getId}?type=rated", adminA.email, a.getId))) === FORBIDDEN
      }
    }

    "reach B's round stat as an organizer of B, a juror of A, by B's id and by the round's" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (a, b, bRound, _, _) = setup()
        val orgOfB = TestData.createAccount(User("Org of B", Unique.email("orgb"), None, Set("jury"), contestId = a.id))
        TestData.addMembership(orgOfB.getId, b.getId, "organizer")

        val current = call(roundController(app).currentRoundStat(Some(b.getId)),
          inA(s"/roundstat?contestId=${b.getId}", orgOfB.email, a.getId))
        status(current) === SEE_OTHER
        redirectLocation(current) === Some(routes.RoundController.roundStat(bRound.getId).url)
        session(current).get(Secured.CurrentContestId) === Some(b.getId.toString)

        val stat = call(roundController(app).roundStat(bRound.getId),
          inA(s"/roundstat/${bRound.getId}", orgOfB.email, a.getId))
        status(stat) === OK
        contentAsString(stat) must contain("B open round")
      }
    }
  }

  "a round's jurors page, signed out" should {
    "be a 401 to a script, and the login page to a page" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val contest = TestData.insertContest("WLE", 2024, "Ukraine")
        val round = TestData.insertRound(Round(None, 1, Some("Round"), contestId = contest.getId, active = true))
        val url = s"/admin/rounds/${round.getId}/jurors"
        def table(headers: (String, String)*) =
          call(jurorsPage(app).jurors(round.getId, 0, None, None, None), FakeRequest(GET, url).withHeaders(headers: _*))

        val xhr = table("X-Requested-With" -> "XMLHttpRequest")
        status(xhr) === UNAUTHORIZED
        (contentAsJson(xhr) \ "error").as[String] === "unauthenticated"

        val page = table()
        status(page) === SEE_OTHER
        redirectLocation(page) === Some(routes.LoginController.login(Some(url)).url)
      }
    }
  }

  "LargeViewController.rateByPageId" should {
    "reject cross-contest rating mutations" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val homeContest = TestData.insertContest("WLE", 2024, "Ukraine")
        val foreignContest = TestData.insertContest("WLM", 2024, "Poland")
        val foreignRound = TestData.insertRound(
          Round(None, 1, contestId = foreignContest.getId, rates = Round.ratesById(5), active = true)
        )
        val juror = TestData.createAccount(
          User("Juror", Unique.email("juror"), None, Set("jury"), contestId = homeContest.id)
        )
        val pageId = Unique.pageIds(1).head
        TestData.insertImages(Seq(image(pageId, "PL-1002")))

        val result = call(largeViewController.rateByPageId(foreignRound.getId, pageId, select = 5),
          voteForm(
            sessionRequest(POST, s"/large/round/${foreignRound.getId}/pageid/$pageId/select/5?rate=0", juror.email),
            foreignRound))

        expectUnauthorized(result)
        votesOf(pageId, juror, foreignRound) === 0
      }
    }
  }

  "RoundController.saveRound [A-01]" should {
    "save a round of the admin's own contest" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val homeContest = TestData.insertContest("WLE", 2024, "Ukraine")
        val homeRound = TestData.insertRound(Round(None, 1, Some("Home"), contestId = homeContest.getId, active = true))
        val admin = TestData.createAccount(
          User("Admin", Unique.email("admin"), None, Set(User.ADMIN_ROLE), contestId = homeContest.id)
        )

        val result = call(
          roundController(app).saveRound(),
          saveRoundRequest(admin.email, homeContest.getId, homeRound.id, "Renamed", jurorOf(homeContest))
        )

        status(result) mustEqual SEE_OTHER
        redirectLocation(result) must beSome[String].which(_.startsWith("/admin/rounds"))
        roundDao.findById(homeRound.getId).flatMap(_.name) must beSome("Renamed")
      }
    }

    "reject creating a round in another contest" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val homeContest = TestData.insertContest("WLE", 2024, "Ukraine")
        val foreignContest = TestData.insertContest("WLM", 2024, "Poland")
        val admin = TestData.createAccount(
          User("Admin", Unique.email("admin"), None, Set(User.ADMIN_ROLE), contestId = homeContest.id)
        )

        val result = call(
          roundController(app).saveRound(),
          saveRoundRequest(admin.email, foreignContest.getId, None, "Intruder", jurorOf(foreignContest))
        )

        expectUnauthorized(result)
        roundDao.findByContest(foreignContest.getId) must beEmpty
      }
    }

    "reject editing another contest's round" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val homeContest = TestData.insertContest("WLE", 2024, "Ukraine")
        val foreignContest = TestData.insertContest("WLM", 2024, "Poland")
        val foreignRound =
          TestData.insertRound(Round(None, 1, Some("Foreign"), contestId = foreignContest.getId, active = true))
        val admin = TestData.createAccount(
          User("Admin", Unique.email("admin"), None, Set(User.ADMIN_ROLE), contestId = homeContest.id)
        )

        // the admin's own contest in the form, another contest's round id
        val result = call(
          roundController(app).saveRound(),
          saveRoundRequest(admin.email, homeContest.getId, foreignRound.id, "Renamed", jurorOf(homeContest))
        )

        expectUnauthorized(result)
        roundDao.findById(foreignRound.getId).flatMap(_.name) must beSome("Foreign")
      }
    }
  }

  /** A juror of the contest, for the round form's jury. */
  private def jurorOf(contest: ContestJury): User =
    TestData.createAccount(User("Juror", Unique.email("juror"), None, Set(User.JURY_ROLE), contestId = contest.id))

  /** A POST of `form` to `url` with the user's session, as the round pages submit it. */
  private def adminPost(url: String, email: String, form: (String, String)*) =
    FakeRequest(POST, url)
      .withFormUrlEncodedBody(RoundFormSource.withSource(form): _*)
      .withSession(Secured.UserName -> email)
      .withCSRFToken

  /** An admin of a home contest, and a round of their own and of a foreign contest,
    * both active, each with the admin's juror active in it.
    */
  private def roundsOfTwoContests() = {
    val homeContest = TestData.insertContest("WLE", 2024, "Ukraine")
    val foreignContest = TestData.insertContest("WLM", 2024, "Poland")
    val homeRound = TestData.insertRound(Round(None, 1, Some("Home"), contestId = homeContest.getId, active = true))
    val foreignRound =
      TestData.insertRound(Round(None, 1, Some("Foreign"), contestId = foreignContest.getId, active = true))
    val admin = TestData.createAccount(
      User("Admin", Unique.email("admin"), None, Set(User.ADMIN_ROLE), contestId = homeContest.id)
    )
    val juror =
      TestData.createAccount(User("Juror", Unique.email("juror"), None, Set("jury"), contestId = homeContest.id))
    Seq(homeRound, foreignRound).foreach(r =>
      TestData.addRoundUsers(r, Seq(RoundUser(r.getId, juror.getId, "jury", active = true))))
    (admin, juror, homeRound, foreignRound)
  }

  private def roundUserActive(roundId: Long, userId: Long): Option[Boolean] =
    RoundUser.byRoundId(roundId).find(_.userId == userId).map(_.active)

  "RoundController.setRound [A-03]" should {
    "stop a round of the admin's own contest" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (admin, _, homeRound, _) = roundsOfTwoContests()

        val result = call(
          roundController(app).setRound(),
          adminPost("/admin/setround", admin.email, "currentId" -> homeRound.getId.toString, "setActive" -> "false")
        )

        status(result) mustEqual SEE_OTHER
        redirectLocation(result) must beSome[String].which(_.startsWith("/admin/rounds"))
        roundDao.findById(homeRound.getId).map(_.active) must beSome(false)
      }
    }

    "reject stopping another contest's round" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (admin, _, _, foreignRound) = roundsOfTwoContests()

        val result = call(
          roundController(app).setRound(),
          adminPost("/admin/setround", admin.email, "currentId" -> foreignRound.getId.toString, "setActive" -> "false")
        )

        expectUnauthorized(result)
        roundDao.findById(foreignRound.getId).map(_.active) must beSome(true)
      }
    }
  }

  "RoundController.setRoundUser [A-04]" should {
    "deactivate a juror in a round of the admin's own contest" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (admin, juror, homeRound, _) = roundsOfTwoContests()

        val result = call(
          roundController(app).setRoundUser(),
          adminPost("/round/setrounduser", admin.email,
            "parentId" -> homeRound.getId.toString, "currentId" -> juror.getId.toString, "setActive" -> "false")
        )

        status(result) mustEqual SEE_OTHER
        roundUserActive(homeRound.getId, juror.getId) must beSome(false)
      }
    }

    "reject deactivating a juror in another contest's round" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val (admin, juror, _, foreignRound) = roundsOfTwoContests()

        val result = call(
          roundController(app).setRoundUser(),
          adminPost("/round/setrounduser", admin.email,
            "parentId" -> foreignRound.getId.toString, "currentId" -> juror.getId.toString, "setActive" -> "false")
        )

        expectUnauthorized(result)
        roundUserActive(foreignRound.getId, juror.getId) must beSome(true)
      }
    }
  }

  "ImageDiscussionController.addComment [J-25]" should {
    "reject cross-contest comment mutations" in {
      testDbApp { app =>
        implicit val materializer: Materializer = app.materializer
        val homeContest = TestData.insertContest("WLE", 2024, "Ukraine")
        val foreignContest = TestData.insertContest("WLM", 2024, "Poland")
        val foreignRound = TestData.insertRound(
          Round(None, 1, contestId = foreignContest.getId, rates = Round.commentsOnlyRound, active = true)
        )
        val juror = TestData.createAccount(
          User("Juror", Unique.email("juror"), None, Set("jury"), contestId = homeContest.id)
        )
        val pageId = Unique.pageIds(1).head
        TestData.insertImages(Seq(image(pageId, "PL-1003")))

        val request = FakeRequest(POST, s"/comment/region/all/pageid/$pageId")
          .withFormUrlEncodedBody("id" -> "0", "text" -> "should not be saved")
          .withSession(Secured.UserName -> juror.email)
          .withCSRFToken

        val result = runChecked(imageDiscussionController
          .addComment(
            pageId = pageId,
            region = "all",
            round = Some(foreignRound.getId),
            contestId = Some(foreignContest.getId)
          ))(request)

        expectUnauthorized(result)
        import scalikejdbc._
        sql"""SELECT COUNT(*) FROM comment WHERE room = $pageId OR user_id = ${juror.getId}
              OR round_id = ${foreignRound.getId} OR contest_id = ${foreignContest.getId}"""
          .map(_.int(1)).single() === Some(0)
      }
    }
  }
}
