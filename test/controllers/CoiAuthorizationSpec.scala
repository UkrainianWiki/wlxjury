package controllers

import db.scalikejdbc.PasswordUse
import db.scalikejdbc._
import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import play.api.Application
import play.api.mvc.{ControllerComponents, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.RoundDistributionHandler
import services.jobs.{JobJdbc, JobStatus, NewJob}
import services.{PasswordHasher, SMTPOrWikiMail, UserService}
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.TestData
import testkit.TestData.{addContestFiles, member}
import testkit.{AuthzCast, RoundFormSource, ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Conflicts of interest and access: the board, auditors and staff (roles without access)
  * get nothing, on any page; the files page's conflicts are for the contest's organizers
  * and admins, and taking them out of a round, by its form, for its contest's admins.
  */
class CoiAuthorizationSpec extends ScopedAppDbSpec with IdiomaticMockito with ArgumentMatchersSugar {

  /** The example's contest (with its other contest, the cast's), its round, its 3 files (the page ids the
    * example writes) and the board, auditor and staff members' emails by role.
    */
  private final case class World(contest: ContestJury, cast: AuthzCast, round: Round, files: Seq[Image],
      roleEmails: Map[String, String], boardAccount: String) {
    def contestId: Long = contest.getId

    /** The page id of the `n`th file (1 to 3). */
    def p(n: Int): Long = files(n - 1).pageId

    /** The `n`th file's title. */
    def title(n: Int): String = files(n - 1).title

    def email(name: String): String = cast.email(name)
  }

  private def image(id: Long, n: Int, author: Option[String] = None) =
    Image(id, s"File:Image$id.jpg", Some(s"url$id"), None, 640, 480, Some(s"12-345-$n"), author = author)

  /** A contest with a category of 3 files (2 by its board member), a round of them with the
    * legacy `jury_org_view` flag set (ignored), a juror, an organizer and an admin;
    * another contest with its own admin.
    */
  private def setUp(): World = {
    val contest = newContest()
    val other = newContest()
    val contestId = contest.getId
    val cast = AuthzCast(contestId, other = other.getId, root = false, tag = Unique.tag())
    val boardAccount = Unique.wikiName("Board member")
    val Seq(p1, p2, p3) = Unique.pageIds(3)
    val images = Seq(image(p1, 1, Some(boardAccount)), image(p2, 2, Some(boardAccount)), image(p3, 3))
    addContestFiles(contestId, images)
    val juror = cast.create().juror
    val roleEmails = User.NON_ACCESS_ROLES.toSeq.map(r => r -> Unique.email(r)).toMap
    roleEmails.foreach { case (r, email) =>
      member(email, r, contestId,
        wikiAccount = Some(if (r == User.BOARD_ROLE) boardAccount else s"$r account${Unique.tag()}"))
    }
    val round = TestData.insertRound(Round(None, 1, Some("R"), contestId, active = true))
    LegacyJuryOrgView.set(round.getId)
    images.foreach(i => TestData.insertVote(i.pageId, 0, juror.getId, round.getId))
    World(contest, cast, round, images, roleEmails, boardAccount)
  }

  /** A signed-in browser's page request, in the example's contest. */
  private def page(app: Application, email: String, path: String, method: String = GET)(implicit
      w: World): Future[Result] =
    route(app,
      FakeRequest(method, path)
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> w.contestId.toString)
        .withCSRFToken)
      .get

  private def pages(userId: Long)(implicit w: World): Seq[String] = {
    val r = w.round.getId
    val contestId = w.contestId
    val p1 = w.p(1)
    Seq(
      "/",
      s"/gallery/round/$r/user/$userId/page/1",
      s"/gallery/round/$r/user/0/page/1",
      s"/byrate/round/$r/user/0/page/1",
      s"/filelist/round/$r/user/0/page/1",
      s"/large/round/$r/user/$userId/pageid/$p1",
      s"/large/round/$r/user/0/pageid/$p1",
      "/gallery/page/1",
      s"/roundstat/$r",
      s"/roundstat?contestId=$contestId",
      s"/admin/rounds?contestId=$contestId",
      s"/admin/rounds/$r/rules",
      s"/admin/users?contestId=$contestId",
      s"/admin/importusers?contestId=$contestId",
      s"/contest/$contestId/files",
      s"/contest/$contestId/files?coi=true",
      s"/contest/$contestId/files/$p1",
      s"/contest/$contestId/images",
      "/monuments"
    )
  }

  "a member whose only role is board, auditor or staff [S-01]" should {

    "be refused every page, as a non-member is" in {
      testDbApp { app =>
        implicit val w: World = setUp()
        val results = for {
          role <- User.NON_ACCESS_ROLES.toSeq.sorted
          email = w.roleEmails(role)
          user = User.findByEmail(email).head
          path <- pages(user.getId)
        } yield (role, path, status(page(app, email, path)))
        results.filter(_._3 != FORBIDDEN) must beEmpty
      }
    }

    "be refused votes and the round's JSON" in {
      testDbApp { app =>
        implicit val w: World = setUp()
        val round = w.round
        val r = round.getId
        val p1 = w.p(1)
        val staff = w.roleEmails(User.STAFF_ROLE)
        // naming the page's rating, the round's, as every vote does
        status(page(app, staff, s"/rate/round/$r/pageid/$p1/select/1?rates=${round.rates.id}", POST)) === FORBIDDEN
        status(route(app,
          FakeRequest(POST, s"/large/round/$r/pageid/$p1/select/1")
            .withSession(Secured.UserName -> staff, Secured.CurrentContestId -> w.contestId.toString)
            .withFormUrlEncodedBody(LargeViewController.RatesField -> round.rates.id.toString).withCSRFToken)
          .get) === FORBIDDEN
        status(page(app, staff, s"/regions/round/$r/user/0/region/all")) === FORBIDDEN
        VoteJdbc.byRound(r).map(_.rate).toSet === Set(0)
      }
    }

    "not be in the contest: no current contest, nothing to switch to" in {
      testDbApp { app =>
        implicit val w: World = setUp()
        val boardEmail = w.roleEmails(User.BOARD_ROLE)
        val board = Secured.sessionUser(boardEmail, Some(w.contestId.toString), None, None).get
        board.contestId must beNone
        Secured.inContest(board, w.contestId).contestId must beNone
        status(page(app, boardEmail, s"/switch-contest/${w.contestId}", POST)) === FORBIDDEN
      }
    }
  }

  "the contest files page's conflicts of interest [A-10]" should {

    "list the files by members in conflict-of-interest roles to organizers and admins, with whose they are" in {
      testDbApp { app =>
        implicit val w: World = setUp()
        Seq(w.email("organizer"), w.email("admin")).forall { email =>
          val result = page(app, email, s"/contest/${w.contestId}/files?coi=true")
          status(result) === OK
          val html = contentAsString(result)
          html must contain(w.title(1))
          html must contain(w.title(2))
          html must not(contain(w.title(3)))
          val doc = Jsoup.parse(html)
          // the person and role on their file's tile: seen under its image, and in its link's name
          doc.select(".wlx-tile-coi").eachText().asScala must contain(s"${w.boardAccount} — Board")
          doc.select("a.wlx-tile-link .visually-hidden").eachText().asScala must
            contain(s", A conflict of interest: ${w.boardAccount} — Board")
          true
        } must beTrue
      }
    }

    "be refused to a juror and to another contest's admin" in {
      testDbApp { app =>
        implicit val w: World = setUp()
        status(page(app, w.email("juror"), s"/contest/${w.contestId}/files?coi=true")) === FORBIDDEN
        status(page(app, w.email("other-admin"), s"/contest/${w.contestId}/files?coi=true")) === FORBIDDEN
      }
    }
  }

  /** The conflicts of interest's own form of File rules of a round given out as the browser posts it (task B5 of
    * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md: its `section`, its box ticked or not), with the one form's
    * other fields a stale page posted, which a section's save ignores.
    */
  private def saveRound(round: Round, excludeCoi: Boolean): Seq[(String, String)] =
    Seq("section" -> "coi", "id" -> round.getId.toString, "number" -> round.number.toString, "name" -> "R",
      "contest" -> round.contestId.toString, "roles" -> "jury", "distribution" -> "0", "rates" -> "1",
      "minMpx" -> "", "minSize" -> "", "mediaType" -> "all") ++
      User.findRoundJurors(round.getId).zipWithIndex.map { case (u, i) => s"jurors[$i]" -> u.getId.toString } ++
      (if (excludeCoi) Seq("excludeCoi" -> "true") else Nil)

  private def save(app: Application, email: String, body: Seq[(String, String)])(implicit
      w: World): Future[Result] =
    route(app,
      FakeRequest(POST, "/admin/rounds/save")
        .withSession(Secured.UserName -> email, Secured.CurrentContestId -> w.contestId.toString)
        .withFormUrlEncodedBody(RoundFormSource.withSource(body): _*)
        .withCSRFToken)
      .get

  "the round form's \"Leave out conflicts of interest\" of an existing round" should {

    "show the round's own count, and ask before disqualifying them, on an open round too, saying it is paused meanwhile; also to the admin who judges it (the maintainer, 2026-12-10) [part 3]" in {
      testDbApp { app =>
        implicit val w: World = setUp()
        val round = w.round
        def form(email: String) = Jsoup.parse(contentAsString(page(app, email,
          s"/admin/rounds/${round.getId}/rules")))
          .select("input[name=excludeCoi]")
        val open = form(w.email("admin"))
        // its juror, an admin too: the same box and question
        val judge = member(Unique.email("judge"), "admin", w.contestId)
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, judge.getId, "jury", active = true)))
        val judging = form(judge.email)
        TestData.setRoundActive(round.getId, active = false)
        val stopped = form(w.email("admin"))
        val judgingStopped = form(judge.email)
        (contentAsString(page(app, w.email("admin"), s"/admin/rounds/${round.getId}/rules")) must
          contain("2 of this round")) and
          (open.attr("data-coi-round-files") === "2") and
          (open.attr("data-coi-confirm") must endWith(
            "If the round is open, it is paused for its jurors meanwhile.")) and
          // its admin who judges the open round: the box to tick, as for the admin (was read with a reason, task B5)
          (judging.attr("data-coi-round-files") === "2") and
          (judging.attr("data-coi-confirm") === open.attr("data-coi-confirm")) and
          (stopped.attr("data-coi-round-files") === "2") and (judgingStopped.attr("data-coi-round-files") === "2")
      }
    }

    "be refused to a juror, an organizer, another contest's admin and the board" in {
      testDbApp { app =>
        implicit val w: World = setUp()
        val round = w.round
        Seq(w.email("juror"), w.email("organizer"), w.email("other-admin"), w.roleEmails(User.BOARD_ROLE)).map {
          email =>
            status(save(app, email, saveRound(round, excludeCoi = true)))
        } === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)
        VoteJdbc.byRound(round.getId).map(_.pageId).toSet === Set(w.p(1), w.p(2), w.p(3))
        roundDao.findById(round.getId).get.excludeCoi must beFalse
      }
    }

    "queue the job on an open round at the save, saying the round is paused for its jurors meanwhile: open again after, the files disqualified with their votes aside, the flag set [part 3, question 10]" in {
      testDbApp { app =>
        implicit val w: World = setUp()
        val round = w.round
        val r = round.getId
        val result = save(app, w.email("admin"), saveRound(round, excludeCoi = true))
        status(result) // the save done before its job is read
        val jobs =
          sql"""SELECT id FROM job WHERE kind = 'round_conflicts' AND subject_type = 'round' AND subject_id = $r"""
            .map(_.long(1)).list().flatMap(JobJdbc.findById(_))
        (status(result) === SEE_OTHER) and (flash(result).get("error") must beNone) and
          (flash(result).get("success") must beSome(
            contain("Round “R”: 2 files are being disqualified as conflicts of interest"))) and
          (flash(result).get("success") must beSome(contain("Round “R” is paused for its jurors meanwhile."))) and
          (flash(result).get("coiRound") must beNone) and
          (jobs.map(j => ((j.params \ "source").as[String], j.status)) === Seq(
            ("form", JobStatus.Done))) and
          (Round.findById(r).map(x => (x.active, x.freezeCount)) must beSome((true, 0))) and
          (RoundImageJdbc.disqualified(r).map(_.pageId) === Seq(w.p(1), w.p(2))) and
          (VoteJdbc.byRound(r).map(_.pageId).toSet === Set(w.p(3))) and
          (roundDao.findById(r).get.excludeCoi must beTrue) and (RoundImageInvariants.violations(r) must beEmpty)
      }
    }

    "take the tick from the admin who judges the open round as from any admin: the job queued and done, the flag set, the files disqualified (the maintainer, 2026-12-10; was refused, part 3, question 4 (5))" in {
      testDbApp { app =>
        implicit val w: World = setUp()
        val round = w.round
        val r = round.getId
        val judge = member(Unique.email("judge"), "admin", w.contestId)
        TestData.addRoundUsers(round, Seq(RoundUser(r, judge.getId, "jury", active = true)))
        val result = save(app, judge.email,
          saveRound(round, excludeCoi = true).map {
            case ("name", _) => "name" -> "Renamed"
            case other       => other
          })
        status(result) // the save done before its job is counted
        val jobs =
          sql"SELECT COUNT(*) FROM job WHERE kind = 'round_conflicts' AND subject_type = 'round' AND subject_id = $r"
            .map(_.int(1)).single().get
        (status(result) === SEE_OTHER) and (flash(result).get("error") must beNone) and
          (jobs === 1) and (roundDao.findById(r).get.excludeCoi must beTrue) and
          // the section's save takes its own field only, as for any admin
          (roundDao.findById(r).get.name must beSome("R")) and
          (RoundImageJdbc.disqualified(r).map(_.pageId) === Seq(w.p(1), w.p(2))) and
          (VoteJdbc.byRound(r).map(_.pageId).toSet === Set(w.p(3))) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }
    }

    "disqualify them, keeping their votes, when its contest's admin saves a stopped round ticked, and for root" in {
      testDbApp { app =>
        implicit val w: World = setUp()
        val round = w.round
        TestData.setRoundActive(round.getId, active = false)
        val result = save(app, w.email("admin"), saveRound(round, excludeCoi = true))
        status(result) === SEE_OTHER
        flash(result).get("success") must beSome(
          contain("Round “R”: 2 files are being disqualified as conflicts of interest"))
        // one round_conflicts job of the round's conflicts, from the form, by the admin (run inline here), then its effect
        val jobs = sql"""SELECT id FROM job WHERE kind = 'round_conflicts'
          AND subject_type = 'round' AND subject_id = ${round.getId}"""
          .map(_.long(1)).list().flatMap(JobJdbc.findById(_))
        jobs.map(j =>
          ((j.params \ "action").as[String], (j.params \ "source").as[String], (j.params \ "asked").as[Long])) ===
          Seq(("disqualify", "form", 2L))
        jobs.map(_.createdBy) === Seq(User.findByEmail(w.email("admin")).head.id)
        jobs.map(_.status) === Seq(JobStatus.Done)
        VoteJdbc.byRound(round.getId).map(_.pageId).toSet === Set(w.p(3))
        RoundImageJdbc.disqualified(round.getId).map(_.pageId) === Seq(w.p(1), w.p(2))
        sql"SELECT page_id FROM vote_aside WHERE round_id = ${round.getId}".map(_.long(1)).list()
          .toSet === Set(w.p(1), w.p(2))
        roundDao.findById(round.getId).get.excludeCoi must beTrue

        val other = TestData.insertRound(Round(None, 2, Some("R2"), w.contestId, active = false))
        TestData.insertVote(w.p(1), 0, User.findByEmail(w.email("juror")).head.getId, other.getId)
        val rootEmail = Unique.email("root")
        TestData.createAccount(User(rootEmail, rootEmail, None, Set(User.ROOT_ROLE), Some("hash")))
        status(save(app, rootEmail, saveRound(other, excludeCoi = true))) === SEE_OTHER
        VoteJdbc.byRound(other.getId) must beEmpty
        RoundImageJdbc.disqualified(other.getId).map(_.pageId) === Seq(w.p(1))
      }
    }

    "not disqualify again on a later save, so a requalified file stays in (review finding 2)" in {
      testDbApp { app =>
        implicit val w: World = setUp()
        val round = w.round
        val r = round.getId
        TestData.setRoundActive(r, active = false)
        status(save(app, w.email("admin"), saveRound(round, excludeCoi = true))) === SEE_OTHER
        RoundImageJdbc.disqualified(r).map(_.pageId) === Seq(w.p(1), w.p(2))
        // file 1 requalified on the tab (a job)
        status(route(app,
          FakeRequest(POST, s"/admin/rounds/$r/conflicts/requalify")
            .withFormUrlEncodedBody("pageId[]" -> w.p(1).toString, "reason" -> "mistaken_match")
            .withSession(Secured.UserName -> w.email("admin"), Secured.CurrentContestId -> w.contestId.toString)
            .withCSRFToken)
          .get) === SEE_OTHER
        RoundImageJdbc.disqualified(r).map(_.pageId) === Seq(w.p(2))
        // the form, the flag set: no confirm, and a save changes nothing
        contentAsString(page(app, w.email("admin"), s"/admin/rounds/$r/rules")) must
          contain("data-coi-round-files=\"0\"")
        val again = save(app, w.email("admin"), saveRound(round, excludeCoi = true))
        status(again) === SEE_OTHER
        // the save said, nothing disqualified
        flash(again).get("success") must beSome("Round “R” is saved.")
        RoundImageJdbc.disqualified(r).map(_.pageId) === Seq(w.p(2))
        VoteJdbc.byRound(r).map(_.pageId).toSet === Set(w.p(1), w.p(3))
      }
    }

    "say in the section that the round is being distributed, also when it has no conflicts, and not set the flag (task B5: the section read with the reason, the POST refused)" in {
      testDbApp { app =>
        implicit val w: World = setUp()
        val juror = User.findByEmail(w.email("juror")).head
        val clean = TestData.insertRound(Round(None, 2, Some("R2"), w.contestId, active = false))
        TestData.insertVote(w.p(3), 0, juror.getId, clean.getId)
        JobJdbc.insert(
          NewJob(RoundDistributionHandler.Kind,
            Some(w.contestId), Some(RoundDistributionHandler.SubjectType), clean.id,
            Some(RoundDistributionHandler.dedupeKey(clean.getId))),
          owner = None)
        val result = save(app, w.email("admin"), saveRound(clean, excludeCoi = true))
        (status(result) === BAD_REQUEST) and
          (Jsoup.parse(contentAsString(result)).select("#round-rules-coi .wlx-rules-reason").text must contain(
            "distributed")) and
          (roundDao.findById(clean.getId).get.excludeCoi must beFalse)
      }
    }

    "keep the files saved unticked, and stop leaving them out" in {
      testDbApp { app =>
        implicit val w: World = setUp()
        val round = w.round
        TestData.setExcludeCoi(round.getId, excludeCoi = true)
        val result = save(app, w.email("admin"), saveRound(round, excludeCoi = false))
        status(result) === SEE_OTHER
        // the save said, nothing disqualified
        flash(result).get("success") must beSome("Round “R” is saved.")
        VoteJdbc.byRound(round.getId).map(_.pageId).toSet === Set(w.p(1), w.p(2), w.p(3))
        roundDao.findById(round.getId).get.excludeCoi must beFalse
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        implicit val w: World = setUp()
        val round = w.round
        TestData.setRoundActive(round.getId, active = false)
        val sessionToken = token(app)
        def post(body: (String, String)*) =
          route(app,
            FakeRequest(POST, "/admin/rounds/save")
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> w.email("admin"), Secured.CurrentContestId -> w.contestId.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(RoundFormSource.withSource(body): _*))
            .get
        status(post(saveRound(round, excludeCoi = true): _*)) === FORBIDDEN
        VoteJdbc.byRound(round.getId).size === 3
        status(post(saveRound(round, excludeCoi = true) :+ ("csrfToken" -> sessionToken): _*)) === SEE_OTHER
        VoteJdbc.byRound(round.getId).map(_.pageId).toSet === Set(w.p(3))
      }
    }
  }

  "importing users with a role [A-07]" should {

    "add the board, auditors and staff by wiki account, two without emails, and greet none of them" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val contestId = newContest().getId
        TestData.setGreeting(contestId, Greeting(Some("Hello {{RecipientName}}"), use = true))
        val admin = member(Unique.email("admin"), "admin", contestId)
        val t = Unique.tag() // wiki accounts no other example imports
        val mail = mock[SMTPOrWikiMail]
        val controller = new UserController(app.injector.instanceOf[ControllerComponents],
          new UserService(mail, app.configuration, passwords = PasswordUse.On, tx = PoolTxRunner,
            links = new RouteAccountLinks),
          app.injector.instanceOf[BlockingExecutionContext],
          passwords = PasswordUse.On, tx = PoolTxRunner, hasher = PasswordHasher.default)

        val result = call(controller.importUsers(Some(contestId)),
          FakeRequest(POST, s"/admin/importusers?contestId=$contestId")
            .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> contestId.toString)
            .withFormUrlEncodedBody("userstoimport" -> s"User:Board one$t\nUser:Board_two$t", "role" -> "board")
            .withCSRFToken)

        status(result) === SEE_OTHER
        val board = User.findByContestAndRoles(contestId, Seq("board"))
        // stored as MediaWiki names them (S2, N4): underscores as spaces
        board.flatMap(_.wikiAccount).toSet === Set(s"Board one$t", s"Board two$t")
        board.map(_.email).toSet === Set("")
        mail.sendMail(any[User], any[User], any[String], any[String]) wasNever called
        ok
      }
    }

    "refuse a role that is not offered" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val contestId = newContest().getId
        val admin = member(Unique.email("admin"), "admin", contestId)
        val someone = Unique.wikiName("Someone")
        val controller = new UserController(app.injector.instanceOf[ControllerComponents],
          new UserService(mock[SMTPOrWikiMail], app.configuration, passwords = PasswordUse.On, tx = PoolTxRunner,
            links = new RouteAccountLinks),
          app.injector.instanceOf[BlockingExecutionContext], passwords = PasswordUse.On, tx = PoolTxRunner,
          hasher = PasswordHasher.default)
        val result = call(controller.importUsers(Some(contestId)),
          FakeRequest(POST, s"/admin/importusers?contestId=$contestId")
            .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> contestId.toString)
            .withFormUrlEncodedBody("userstoimport" -> s"User:$someone", "role" -> "root")
            .withCSRFToken)
        status(result) === BAD_REQUEST
        User.findByAccount(someone) must beEmpty
      }
    }
  }
}
