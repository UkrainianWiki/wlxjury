package controllers

import controllers.CsrfTestApp.{token, withCsrfApp}
import db.scalikejdbc._
import org.intracer.wmua.Image
import org.specs2.mock.Mockito
import play.api.Application
import play.api.mvc.{ControllerComponents, Result}
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import services.{SMTPOrWikiMail, UserService}

import scalikejdbc._

import scala.concurrent.Future

/** Conflicts of interest and access: the board, auditors and staff (roles without access)
  * get nothing, on any page; the files page's conflicts are for the contest's organizers
  * and admins, and taking them out of a round, by its form, for its contest's admins.
  */
class CoiAuthorizationSpec extends PlaySpecification with PlayTestDb with Mockito {

  sequential

  private val contestId = 10L

  private def image(id: Long, author: Option[String] = None) =
    Image(id, s"File:Image$id.jpg", Some(s"url$id"), None, 640, 480, Some(s"12-345-$id"), author = author)

  private def member(email: String, role: String, contest: Long = contestId, account: Option[String] = None): User =
    User.create(User(email, email, None, Set(role), Some(services.PasswordHasher.default.hash("secret")), Some(contest), wikiAccount = account))

  /** Contest 10 with a category of 3 files (2 by its board member), a round of them with the
    * legacy `jury_org_view` flag set (ignored), a juror, an organizer and an admin;
    * contest 20 with its own admin.
    */
  private def setUp(): Round = {
    createContests(contestId, 20)
    val images = Seq(image(1, Some("Board member")), image(2, Some("Board member")), image(3))
    imageDao.batchInsert(images)
    CategoryLinkJdbc.addToCategory(contestDao.findById(contestId).get.categoryId.get, images)
    val juror = member("juror@example.com", "jury")
    member("organizer@example.com", "organizer")
    member("admin@example.com", "admin")
    member("other-admin@example.com", "admin", contest = 20)
    User.NON_ACCESS_ROLES.foreach(r =>
      member(s"$r@example.com", r, account = Some(if (r == User.BOARD_ROLE) "Board member" else s"$r account")))
    val round = roundDao.create(Round(None, 1, Some("R"), contestId, active = true))
    LegacyJuryOrgView.set(round.getId)
    images.foreach(i => VoteJdbc.create(i.pageId, 0, juror.getId, round.getId))
    round
  }

  /** A signed-in browser's page request, in contest 10. */
  private def page(app: Application, email: String, path: String, method: String = GET): Future[Result] =
    route(app, FakeRequest(method, path)
      .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contestId.toString)
      .withCSRFToken).get

  private def pages(round: Round, userId: Long): Seq[String] = {
    val r = round.getId
    Seq(
      "/",
      s"/gallery/round/$r/user/$userId/page/1",
      s"/gallery/round/$r/user/0/page/1",
      s"/byrate/round/$r/user/0/page/1",
      s"/filelist/round/$r/user/0/page/1",
      s"/large/round/$r/user/$userId/pageid/1",
      s"/large/round/$r/user/0/pageid/1",
      "/gallery/page/1",
      s"/roundstat/$r",
      s"/roundstat?contestId=$contestId",
      s"/admin/rounds?contestId=$contestId",
      s"/admin/rounds/$r/rules",
      s"/admin/users?contestId=$contestId",
      s"/admin/importusers?contestId=$contestId",
      s"/contest/$contestId/files",
      s"/contest/$contestId/files?coi=true",
      s"/contest/$contestId/files/1",
      s"/contest/$contestId/images",
      "/monuments"
    )
  }

  "a member whose only role is board, auditor or staff [S-01]" should {

    "be refused every page, as a non-member is" in {
      testDbApp { app =>
        val round = setUp()
        val results = for {
          role <- User.NON_ACCESS_ROLES.toSeq.sorted
          user = User.findByEmail(s"$role@example.com").head
          path <- pages(round, user.getId)
        } yield (role, path, status(page(app, s"$role@example.com", path)))
        results.filter(_._3 != FORBIDDEN) must beEmpty
      }
    }

    "be refused votes and the round's JSON" in {
      testDbApp { app =>
        val round = setUp()
        val r = round.getId
        val staff = "staff@example.com"
        // naming the page's rating, the round's, as every vote does
        status(page(app, staff, s"/rate/round/$r/pageid/1/select/1?rates=${round.rates.id}", POST)) === FORBIDDEN
        status(route(app, FakeRequest(POST, s"/large/round/$r/pageid/1/select/1")
          .withSession(Secured.UserName -> staff, Secured.CurrentContestId -> contestId.toString)
          .withFormUrlEncodedBody(LargeViewController.RatesField -> round.rates.id.toString).withCSRFToken).get) === FORBIDDEN
        status(page(app, staff, s"/regions/round/$r/user/0/region/all")) === FORBIDDEN
        VoteJdbc.byRound(r).map(_.rate).toSet === Set(0)
      }
    }

    "not be in the contest: no current contest, nothing to switch to" in {
      testDbApp { app =>
        setUp()
        val board = Secured.sessionUser("board@example.com", Some(contestId.toString), None, None).get
        board.contestId must beNone
        Secured.inContest(board, contestId).contestId must beNone
        status(page(app, "board@example.com", s"/switch-contest/$contestId", POST)) === FORBIDDEN
      }
    }
  }

  "the contest files page's conflicts of interest [A-10]" should {

    "list the files by members in conflict-of-interest roles to organizers and admins, with whose they are" in {
      testDbApp { app =>
        setUp()
        Seq("organizer@example.com", "admin@example.com").forall { email =>
          val result = page(app, email, s"/contest/$contestId/files?coi=true")
          status(result) === OK
          val html = contentAsString(result)
          html must contain("File:Image1.jpg")
          html must contain("File:Image2.jpg")
          html must not(contain("File:Image3.jpg"))
          html must contain("data-coi=\"Board member — Board\"")
          true
        } must beTrue
      }
    }

    "be refused to a juror and to another contest's admin" in {
      testDbApp { app =>
        setUp()
        status(page(app, "juror@example.com", s"/contest/$contestId/files?coi=true")) === FORBIDDEN
        status(page(app, "other-admin@example.com", s"/contest/$contestId/files?coi=true")) === FORBIDDEN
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

  private def save(app: Application, email: String, body: Seq[(String, String)]): Future[Result] =
    route(app, FakeRequest(POST, "/admin/rounds/save")
      .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contestId.toString)
      .withFormUrlEncodedBody(RoundFormSource.withSource(body): _*)
      .withCSRFToken).get

  "the round form's \"Leave out conflicts of interest\" of an existing round" should {

    "show the round's own count, and ask before disqualifying them, on an open round too, saying it is paused meanwhile; not the admin who judges it [part 3]" in {
      testDbApp { app =>
        val round = setUp()
        def form(email: String) = org.jsoup.Jsoup.parse(contentAsString(page(app, email,
          s"/admin/rounds/${round.getId}/rules"))).select("input[name=excludeCoi]")
        val open = form("admin@example.com")
        // its juror, an admin too: the save would refuse them, nothing to confirm
        val judge = member("judge@example.com", "admin")
        round.addUsers(Seq(RoundUser(round.getId, judge.getId, "jury", active = true)))
        val judging = form("judge@example.com")
        Round.setActive(round.getId, active = false)
        val stopped = form("admin@example.com")
        val judgingStopped = form("judge@example.com")
        (contentAsString(page(app, "admin@example.com", s"/admin/rounds/${round.getId}/rules")) must
          contain("2 of this round")) and
          (open.attr("data-coi-round-files") === "2") and
          (open.attr("data-coi-confirm") must endWith("If the round is open, it is paused for its jurors meanwhile.")) and
          // its admin who judges the open round: the section read, its reason said (task B5), no box to tick
          (judging.size === 0) and
          (stopped.attr("data-coi-round-files") === "2") and (judgingStopped.attr("data-coi-round-files") === "2")
      }
    }

    "be refused to a juror, an organizer, another contest's admin and the board" in {
      testDbApp { app =>
        val round = setUp()
        Seq("juror@example.com", "organizer@example.com", "other-admin@example.com", "board@example.com").map { email =>
          status(save(app, email, saveRound(round, excludeCoi = true)))
        } === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN, FORBIDDEN)
        VoteJdbc.byRound(round.getId).map(_.pageId).toSet === Set(1L, 2L, 3L)
        roundDao.findById(round.getId).get.excludeCoi must beFalse
      }
    }

    "queue the job on an open round at the save, saying the round is paused for its jurors meanwhile: open again after, the files disqualified with their votes aside, the flag set [part 3, question 10]" in {
      testDbApp { app =>
        val round = setUp()
        val r = round.getId
        val result = save(app, "admin@example.com", saveRound(round, excludeCoi = true))
        status(result) // the save done before its job is read
        val jobs = DB.readOnly(implicit s => sql"""SELECT id FROM job WHERE kind = 'round_conflicts' AND subject_id = $r"""
          .map(_.long(1)).list()).flatMap(services.jobs.JobJdbc.findById(_))
        (status(result) === SEE_OTHER) and (flash(result).get("error") must beNone) and
          (flash(result).get("success") must beSome(contain("Round 1: 2 files are being disqualified as conflicts of interest"))) and
          (flash(result).get("success") must beSome(contain("Round 1 is paused for its jurors meanwhile."))) and
          (flash(result).get("coiRound") must beNone) and
          (jobs.map(j => ((j.params \ "source").as[String], j.status)) === Seq(("form", services.jobs.JobStatus.Done))) and
          (Round.findById(r).map(x => (x.active, x.freezeCount)) must beSome((true, 0))) and
          (RoundImageJdbc.disqualified(r).map(_.pageId) === Seq(1L, 2L)) and
          (VoteJdbc.byRound(r).map(_.pageId).toSet === Set(3L)) and
          (roundDao.findById(r).get.excludeCoi must beTrue) and (RoundImageInvariants.violations(r) must beEmpty)
      }
    }

    "refuse the tick to the admin who judges the open round, saying why in the section: nothing queued, the flag not set, nothing else of the post saved (a crafted POST: the section is read for them, RoundRulesPage; task B5) [part 3, question 4 (5)]" in {
      testDbApp { app =>
        val round = setUp()
        val r = round.getId
        val judge = member("judge@example.com", "admin")
        round.addUsers(Seq(RoundUser(r, judge.getId, "jury", active = true)))
        val result = save(app, "judge@example.com", saveRound(round, excludeCoi = true).map {
          case ("name", _) => "name" -> "Renamed"
          case other       => other
        })
        val m = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
        status(result) // the save done before its job is counted
        val jobs = DB.readOnly(implicit s => sql"SELECT COUNT(*) FROM job WHERE kind = 'round_conflicts' AND subject_id = $r"
          .map(_.int(1)).single().get)
        (status(result) === BAD_REQUEST) and
          (org.jsoup.Jsoup.parse(contentAsString(result)).select("#round-rules-coi .wlx-rules-reason").text must
            contain(m("round.own.votes.changes"))) and
          (jobs === 0) and (roundDao.findById(r).get.excludeCoi must beFalse) and
          (roundDao.findById(r).get.name must beSome("R")) and
          (RoundImageJdbc.disqualified(r) must beEmpty) and (VoteJdbc.byRound(r).map(_.pageId).toSet === Set(1L, 2L, 3L))
      }
    }

    "disqualify them, keeping their votes, when its contest's admin saves a stopped round ticked, and for root" in {
      testDbApp { app =>
        val round = setUp()
        Round.setActive(round.getId, active = false)
        val result = save(app, "admin@example.com", saveRound(round, excludeCoi = true))
        status(result) === SEE_OTHER
        flash(result).get("success") must beSome(contain("Round 1: 2 files are being disqualified as conflicts of interest"))
        // one round_conflicts job of the round's conflicts, from the form, by the admin (run inline here), then its effect
        val jobs = DB.readOnly(implicit s => sql"""SELECT id FROM job WHERE kind = 'round_conflicts'
          AND subject_id = ${round.getId}""".map(_.long(1)).list()).flatMap(services.jobs.JobJdbc.findById(_))
        jobs.map(j => ((j.params \ "action").as[String], (j.params \ "source").as[String], (j.params \ "asked").as[Long])) ===
          Seq(("disqualify", "form", 2L))
        jobs.map(_.createdBy) === Seq(User.findByEmail("admin@example.com").head.id)
        jobs.map(_.status) === Seq(services.jobs.JobStatus.Done)
        VoteJdbc.byRound(round.getId).map(_.pageId).toSet === Set(3L)
        RoundImageJdbc.disqualified(round.getId).map(_.pageId) === Seq(1L, 2L)
        DB.readOnly(implicit s => sql"SELECT page_id FROM vote_aside WHERE round_id = ${round.getId}".map(_.long(1)).list())
          .toSet === Set(1L, 2L)
        roundDao.findById(round.getId).get.excludeCoi must beTrue

        val other = roundDao.create(Round(None, 2, Some("R2"), contestId, active = false))
        VoteJdbc.create(1L, 0, User.findByEmail("juror@example.com").head.getId, other.getId)
        User.create(User("root@example.com", "root@example.com", None, Set(User.ROOT_ROLE), Some("hash")))
        status(save(app, "root@example.com", saveRound(other, excludeCoi = true))) === SEE_OTHER
        VoteJdbc.byRound(other.getId) must beEmpty
        RoundImageJdbc.disqualified(other.getId).map(_.pageId) === Seq(1L)
      }
    }

    "distribute the new files and the pasted list asked with the tick once its conflicts job has finished, jobs in the background [final review Y1]" in {
      skipped("the one form's combined save (the tick with \"Distribute new files\" or a list in one press, final review Y1 and refix V1) is reachable by no request since File rules of a round given out has each section its own form (task B5, question B1): the conflicts' Save posts its box only, \"Give out the files\" its new files only, a body that is not a form is refused, and the one form asks the new files with the tick only of a round still set up under the lock, where no conflicts job is queued (RoundRulesPageSpec's [F1] and [F3] examples); RoundConflictsService.leaveOutIn's ask and the job's follow-up are left to the maintainer's ruling")
    }

    "distribute the new files and the pasted list asked with the tick on an open round once its conflicts job has finished, jobs in the background: open again after both [part 3, question 10]" in {
      skipped("the one form's combined save (the tick with \"Distribute new files\" or a list in one press, final review Y1 and refix V1) is reachable by no request since File rules of a round given out has each section its own form (task B5, question B1): the conflicts' Save posts its box only, \"Give out the files\" its new files only, a body that is not a form is refused, and the one form asks the new files with the tick only of a round still set up under the lock, where no conflicts job is queued (RoundRulesPageSpec's [F1] and [F3] examples); RoundConflictsService.leaveOutIn's ask and the job's follow-up are left to the maintainer's ruling")
    }

    "refuse the distribution asked with the tick at the save when the jurors can't take the files: the form again with the list, the job queued without it [refix V1]" in {
      skipped("the one form's combined save (the tick with \"Distribute new files\" or a list in one press, final review Y1 and refix V1) is reachable by no request since File rules of a round given out has each section its own form (task B5, question B1): the conflicts' Save posts its box only, \"Give out the files\" its new files only, a body that is not a form is refused, and the one form asks the new files with the tick only of a round still set up under the lock, where no conflicts job is queued (RoundRulesPageSpec's [F1] and [F3] examples); RoundConflictsService.leaveOutIn's ask and the job's follow-up are left to the maintainer's ruling")
    }

    "refuse the distribution asked with the tick at the save while a failed fill waits for its Retry: nothing resumed, the job queued without it, said [refix V1]" in {
      skipped("the one form's combined save (the tick with \"Distribute new files\" or a list in one press, final review Y1 and refix V1) is reachable by no request since File rules of a round given out has each section its own form (task B5, question B1): the conflicts' Save posts its box only, \"Give out the files\" its new files only, a body that is not a form is refused, and the one form asks the new files with the tick only of a round still set up under the lock, where no conflicts job is queued (RoundRulesPageSpec's [F1] and [F3] examples); RoundConflictsService.leaveOutIn's ask and the job's follow-up are left to the maintainer's ruling")
    }

    "after a failure through the form, jobs in the background: no fill until a Retry finishes the job, then exactly one fill and one start entry [refix V1]" in {
      skipped("the one form's combined save (the tick with \"Distribute new files\" or a list in one press, final review Y1 and refix V1) is reachable by no request since File rules of a round given out has each section its own form (task B5, question B1): the conflicts' Save posts its box only, \"Give out the files\" its new files only, a body that is not a form is refused, and the one form asks the new files with the tick only of a round still set up under the lock, where no conflicts job is queued (RoundRulesPageSpec's [F1] and [F3] examples); RoundConflictsService.leaveOutIn's ask and the job's follow-up are left to the maintainer's ruling")
    }

    "after a failure and a Cancel through the form, jobs in the background: no fill, no start entry, the end entry says so [refix V1]" in {
      skipped("the one form's combined save (the tick with \"Distribute new files\" or a list in one press, final review Y1 and refix V1) is reachable by no request since File rules of a round given out has each section its own form (task B5, question B1): the conflicts' Save posts its box only, \"Give out the files\" its new files only, a body that is not a form is refused, and the one form asks the new files with the tick only of a round still set up under the lock, where no conflicts job is queued (RoundRulesPageSpec's [F1] and [F3] examples); RoundConflictsService.leaveOutIn's ask and the job's follow-up are left to the maintainer's ruling")
    }

    "not disqualify again on a later save, so a requalified file stays in (review finding 2)" in {
      testDbApp { app =>
        val round = setUp()
        val r = round.getId
        Round.setActive(r, active = false)
        status(save(app, "admin@example.com", saveRound(round, excludeCoi = true))) === SEE_OTHER
        RoundImageJdbc.disqualified(r).map(_.pageId) === Seq(1L, 2L)
        // file 1 requalified on the tab (a job)
        status(route(app, FakeRequest(POST, s"/admin/rounds/$r/conflicts/requalify")
          .withFormUrlEncodedBody("pageId[]" -> "1", "reason" -> "mistaken_match")
          .withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> contestId.toString)
          .withCSRFToken).get) === SEE_OTHER
        RoundImageJdbc.disqualified(r).map(_.pageId) === Seq(2L)
        // the form, the flag set: no confirm, and a save changes nothing
        contentAsString(page(app, "admin@example.com", s"/admin/rounds/$r/rules")) must
          contain("data-coi-round-files=\"0\"")
        val again = save(app, "admin@example.com", saveRound(round, excludeCoi = true))
        status(again) === SEE_OTHER
        // the save said, nothing disqualified
        flash(again).get("success") must beSome("Round “R” is saved.")
        RoundImageJdbc.disqualified(r).map(_.pageId) === Seq(2L)
        VoteJdbc.byRound(r).map(_.pageId).toSet === Set(1L, 3L)
      }
    }

    "say in the section that the round is being distributed, also when it has no conflicts, and not set the flag (task B5: the section read with the reason, the POST refused)" in {
      testDbApp { app =>
        setUp()
        val juror = User.findByEmail("juror@example.com").head
        val clean = roundDao.create(Round(None, 2, Some("R2"), contestId, active = false))
        VoteJdbc.create(3L, 0, juror.getId, clean.getId)
        DB.autoCommit { implicit s =>
          services.jobs.JobJdbc.insert(services.jobs.NewJob(services.distribution.RoundDistributionHandler.Kind,
            Some(contestId), Some(services.distribution.RoundDistributionHandler.SubjectType), clean.id,
            Some(services.distribution.RoundDistributionHandler.dedupeKey(clean.getId))), owner = None)
        }
        val result = save(app, "admin@example.com", saveRound(clean, excludeCoi = true))
        (status(result) === BAD_REQUEST) and
          (org.jsoup.Jsoup.parse(contentAsString(result)).select("#round-rules-coi .wlx-rules-reason").text must contain("distributed")) and
          (roundDao.findById(clean.getId).get.excludeCoi must beFalse)
      }
    }

    "keep the files saved unticked, and stop leaving them out" in {
      testDbApp { app =>
        val round = setUp()
        Round.setExcludeCoi(round.getId, excludeCoi = true)
        val result = save(app, "admin@example.com", saveRound(round, excludeCoi = false))
        status(result) === SEE_OTHER
        // the save said, nothing disqualified
        flash(result).get("success") must beSome("Round “R” is saved.")
        VoteJdbc.byRound(round.getId).map(_.pageId).toSet === Set(1L, 2L, 3L)
        roundDao.findById(round.getId).get.excludeCoi must beFalse
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        val round = setUp()
        Round.setActive(round.getId, active = false)
        val sessionToken = token(app)
        def post(body: (String, String)*) =
          route(app, FakeRequest(POST, "/admin/rounds/save")
            .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
            .withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> contestId.toString,
              "csrfToken" -> sessionToken)
            .withFormUrlEncodedBody(RoundFormSource.withSource(body): _*)).get
        status(post(saveRound(round, excludeCoi = true): _*)) === FORBIDDEN
        VoteJdbc.byRound(round.getId).size === 3
        status(post(saveRound(round, excludeCoi = true) :+ ("csrfToken" -> sessionToken): _*)) === SEE_OTHER
        VoteJdbc.byRound(round.getId).map(_.pageId).toSet === Set(3L)
      }
    }
  }

  "importing users with a role [A-07]" should {

    "add the board, auditors and staff by wiki account, two without emails, and greet none of them" in {
      testDbApp { implicit app =>
        implicit val mat: org.apache.pekko.stream.Materializer = app.materializer
        createContests(contestId)
        ContestJuryJdbc.updateGreeting(contestId, Greeting(Some("Hello {{RecipientName}}"), use = true))
        val admin = member("admin@example.com", "admin")
        val mail = mock[SMTPOrWikiMail]
        val controller = new UserController(app.injector.instanceOf[ControllerComponents],
          new UserService(mail, app.configuration), app.injector.instanceOf[modules.BlockingExecutionContext])

        val result = call(controller.importUsers(Some(contestId)),
          FakeRequest(POST, s"/admin/importusers?contestId=$contestId")
            .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> contestId.toString)
            .withFormUrlEncodedBody("userstoimport" -> "User:Board one\nUser:Board_two", "role" -> "board")
            .withCSRFToken)

        status(result) === SEE_OTHER
        val board = User.findByContestAndRoles(contestId, Seq("board"))
        // stored as MediaWiki names them (S2, N4): underscores as spaces
        board.flatMap(_.wikiAccount).toSet === Set("Board one", "Board two")
        board.map(_.email).toSet === Set("")
        there was no(mail).sendMail(any[User], any[User], any[String], any[String])
      }
    }

    "refuse a role that is not offered" in {
      testDbApp { implicit app =>
        implicit val mat: org.apache.pekko.stream.Materializer = app.materializer
        createContests(contestId)
        val admin = member("admin@example.com", "admin")
        val controller = new UserController(app.injector.instanceOf[ControllerComponents],
          new UserService(mock[SMTPOrWikiMail], app.configuration), app.injector.instanceOf[modules.BlockingExecutionContext])
        val result = call(controller.importUsers(Some(contestId)),
          FakeRequest(POST, s"/admin/importusers?contestId=$contestId")
            .withSession(Secured.UserName -> admin.email, Secured.CurrentContestId -> contestId.toString)
            .withFormUrlEncodedBody("userstoimport" -> "User:Someone", "role" -> "root")
            .withCSRFToken)
        status(result) === BAD_REQUEST
        User.findByAccount("Someone") must beEmpty
      }
    }
  }
}

