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
      s"/admin/rounds/edit?contestId=$contestId&id=$r",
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

  /** The round form of an existing round as the browser posts it, "Leave out conflicts of
    * interest" ticked or not.
    */
  private def saveRound(round: Round, excludeCoi: Boolean): Seq[(String, String)] =
    Seq("id" -> round.getId.toString, "number" -> round.number.toString, "name" -> "R",
      "contest" -> round.contestId.toString, "roles" -> "jury", "distribution" -> "0", "rates" -> "1",
      "minMpx" -> "", "minSize" -> "", "mediaType" -> "all") ++
      User.findRoundJurors(round.getId).zipWithIndex.map { case (u, i) => s"jurors[$i]" -> u.getId.toString } ++
      (if (excludeCoi) Seq("excludeCoi" -> "true") else Nil)

  private def save(app: Application, email: String, body: Seq[(String, String)]): Future[Result] =
    route(app, FakeRequest(POST, "/admin/rounds/save")
      .withSession(Secured.UserName -> email, Secured.CurrentContestId -> contestId.toString)
      .withFormUrlEncodedBody(RoundFormSource.withSource(body): _*)
      .withCSRFToken).get

  /** The combined save of the Y1 scenario (refix V1): round 1 stopped, its juror's jury row, file 4 new in the contest's
    * files and file 5 a stored file outside them pasted, "Leave out conflicts of interest" ticked with "Distribute new
    * files" and the list. The tables emptied first (an app of its own).
    */
  private def combinedSave(app: Application): (Long, Future[Result]) = {
    SharedTestDb.truncateAll()
    val round = setUp()
    val r = round.getId
    val juror = User.findByEmail("juror@example.com").head
    round.addUsers(Seq(RoundUser(r, juror.getId, "jury", active = true)))
    Round.setActive(r, active = false)
    imageDao.batchInsert(Seq(image(4), image(5)))
    CategoryLinkJdbc.addToCategory(contestDao.findById(contestId).get.categoryId.get, Seq(image(4)))
    r -> save(app, "admin@example.com", saveRound(round, excludeCoi = true) ++
      Seq("newImages" -> "true", "fileList" -> "File:Image5.jpg"))
  }

  private def jobsOf(r: Long, kind: String): Seq[Long] = DB.readOnly(implicit s =>
    sql"SELECT id FROM job WHERE kind = $kind AND subject_id = $r ORDER BY id".map(_.long(1)).list())

  /** The round's fills: its distribution jobs of mode `fill`. */
  private def fills(r: Long): Int = jobsOf(r, services.distribution.RoundDistributionHandler.Kind)
    .flatMap(services.jobs.JobJdbc.findById(_)).count(j => (j.params \ "mode").asOpt[String].contains("fill"))

  /** The round's change log entries of a distribution's start ("Distribute new files"). */
  private def starts(r: Long): Int = DB.readOnly(implicit s => sql"""SELECT COUNT(*) FROM contest_change
    WHERE JSON_EXTRACT(detail, '$$.round') = $r AND JSON_EXTRACT(detail, '$$.path') = ${RoundChanges.Path.NewFiles}"""
    .map(_.int(1)).single().get)

  /** The round's distribution jobs waited for until none is left running (a fill queues its distribute as it ends). */
  private def settled(scheduler: services.jobs.JobScheduler, r: Long): Seq[String] = {
    val all = jobsOf(r, services.distribution.RoundDistributionHandler.Kind).map(scheduler.await(_))
    if (jobsOf(r, services.distribution.RoundDistributionHandler.Kind).size > all.size) settled(scheduler, r)
    else all.map(_.status)
  }

  /** The admin's POST to a job's Retry or Cancel. */
  private def jobPost(app: Application, path: String): Future[Result] =
    route(app, FakeRequest(POST, path).withFormUrlEncodedBody("returnTo" -> "/")
      .withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> contestId.toString)
      .withCSRFToken).get

  "the round form's \"Leave out conflicts of interest\" of an existing round" should {

    "show the round's own count, and ask before disqualifying them, on an open round too, saying it is paused meanwhile; not the admin who judges it [part 3]" in {
      testDbApp { app =>
        val round = setUp()
        def form(email: String) = org.jsoup.Jsoup.parse(contentAsString(page(app, email,
          s"/admin/rounds/edit?id=${round.getId}&contestId=$contestId"))).select("input[name=excludeCoi]")
        val open = form("admin@example.com")
        // its juror, an admin too: the save would refuse them, nothing to confirm
        val judge = member("judge@example.com", "admin")
        round.addUsers(Seq(RoundUser(round.getId, judge.getId, "jury", active = true)))
        val judging = form("judge@example.com")
        Round.setActive(round.getId, active = false)
        val stopped = form("admin@example.com")
        val judgingStopped = form("judge@example.com")
        (contentAsString(page(app, "admin@example.com", s"/admin/rounds/edit?id=${round.getId}&contestId=$contestId")) must
          contain("2 of this round")) and
          (open.attr("data-coi-round-files") === "2") and
          (open.attr("data-coi-confirm") must endWith("If the round is open, it is paused for its jurors meanwhile.")) and
          (judging.attr("data-coi-round-files") === "0") and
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

    "refuse the tick to the admin who judges the open round, saying why: nothing queued, the flag not set; their other settings saved (a crafted POST: the form locks the box for them, RoundEditStateLoadSpec) [part 3, question 4 (5)]" in {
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
        (status(result) === SEE_OTHER) and (flash(result).get("error") must beSome(m("round.own.votes.changes"))) and
          (jobs === 0) and (roundDao.findById(r).get.excludeCoi must beFalse) and
          (roundDao.findById(r).get.name must beSome("Renamed")) and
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
      testDbApp { app =>
        // an app of its own (its jobs in the background): the tables emptied here, as the shared app's are
        SharedTestDb.truncateAll()
        val round = setUp()
        val r = round.getId
        val juror = User.findByEmail("juror@example.com").head
        round.addUsers(Seq(RoundUser(r, juror.getId, "jury", active = true)))
        Round.setActive(r, active = false)
        // file 4 new in the contest's files, file 5 a stored file outside them (the pasted list)
        imageDao.batchInsert(Seq(image(4), image(5)))
        CategoryLinkJdbc.addToCategory(contestDao.findById(contestId).get.categoryId.get, Seq(image(4)))
        val scheduler = app.injector.instanceOf[services.jobs.JobScheduler]
        val result = save(app, "admin@example.com", saveRound(round, excludeCoi = true) ++
          Seq("newImages" -> "true", "fileList" -> "File:Image5.jpg"))
        val code = status(result) // the save done before its jobs are read
        def jobsOf(kind: String) = DB.readOnly(implicit s =>
          sql"SELECT id FROM job WHERE kind = $kind AND subject_id = $r ORDER BY id".map(_.long(1)).list())
        val conflicts = jobsOf("round_conflicts")
        val conflictsDone = conflicts.map(scheduler.await(_).status)
        // its follow-up, queued as it ended
        // the fill, and the distribute it queues as it ends: waited for until none is left running
        def settled(): Seq[String] = {
          val all = jobsOf(services.distribution.RoundDistributionHandler.Kind).map(scheduler.await(_))
          if (jobsOf(services.distribution.RoundDistributionHandler.Kind).size > all.size) settled() else all.map(_.status)
        }
        val distributionsDone = settled()
        val perPage = VoteJdbc.byRound(r).groupBy(_.pageId).map { case (p, vs) => p -> vs.size }
        (code === SEE_OTHER) and (flash(result).get("error") must beNone) and
          (flash(result).get("success") must beSome(contain("2 files are being disqualified"))) and
          (flash(result).get("success") must beSome(contain("The distribution asked for with it is queued once that has finished"))) and
          (conflictsDone === Seq(services.jobs.JobStatus.Done)) and
          // its fill, then the distribute that fill queues
          (distributionsDone.nonEmpty must beTrue) and (distributionsDone.forall(_ == services.jobs.JobStatus.Done) must beTrue) and
          (RoundImageJdbc.disqualified(r).map(_.pageId) === Seq(1L, 2L)) and
          // the new file and the pasted one given out once each, beside file 3
          (perPage === Map(3L -> 1, 4L -> 1, 5L -> 1)) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }(Map("jobs.mode" -> "background", "jobs.pollInterval" -> "100 milliseconds"))
    }

    "distribute the new files and the pasted list asked with the tick on an open round once its conflicts job has finished, jobs in the background: open again after both [part 3, question 10]" in {
      testDbApp { app =>
        SharedTestDb.truncateAll()
        val round = setUp()
        val r = round.getId
        val juror = User.findByEmail("juror@example.com").head
        round.addUsers(Seq(RoundUser(r, juror.getId, "jury", active = true)))
        imageDao.batchInsert(Seq(image(4), image(5)))
        CategoryLinkJdbc.addToCategory(contestDao.findById(contestId).get.categoryId.get, Seq(image(4)))
        val scheduler = app.injector.instanceOf[services.jobs.JobScheduler]
        val result = save(app, "admin@example.com", saveRound(round, excludeCoi = true) ++
          Seq("newImages" -> "true", "fileList" -> "File:Image5.jpg"))
        val code = status(result)
        val conflictsDone = jobsOf(r, "round_conflicts").map(scheduler.await(_).status)
        val distributions = settled(scheduler, r)
        (code === SEE_OTHER) and (flash(result).get("error") must beNone) and
          (flash(result).get("success") must beSome(contain("Round 1 is paused for its jurors meanwhile."))) and
          (flash(result).get("success") must beSome(contain("The distribution asked for with it is queued once that has finished"))) and
          (conflictsDone === Seq(services.jobs.JobStatus.Done)) and
          (distributions.nonEmpty must beTrue) and (distributions.forall(_ == services.jobs.JobStatus.Done) must beTrue) and
          (RoundImageJdbc.disqualified(r).map(_.pageId) === Seq(1L, 2L)) and
          (VoteJdbc.byRound(r).groupBy(_.pageId).map { case (p, vs) => p -> vs.size } === Map(3L -> 1, 4L -> 1, 5L -> 1)) and
          (Round.findById(r).map(x => (x.active, x.freezeCount, x.distributing)) must beSome((true, 0, false))) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }(Map("jobs.mode" -> "background", "jobs.pollInterval" -> "100 milliseconds"))
    }

    "refuse the distribution asked with the tick at the save when the jurors can't take the files: the form again with the list, the job queued without it [refix V1]" in {
      testDbApp { app =>
        val round = setUp()
        val r = round.getId
        // given out three per file to three jurors, one of them deactivated since, and stopped
        val jurors = User.findByEmail("juror@example.com").head +: (2 to 3).map(i => member(s"juror$i@example.com", "jury"))
        round.addUsers(jurors.map(j => RoundUser(r, j.getId, "jury", active = true)))
        DB.autoCommit(implicit s => sql"UPDATE round SET distribution = 3 WHERE id = $r".update())
        RoundUser.setActive(r, jurors.last.getId, active = false)
        Round.setActive(r, active = false)
        val pasted = (101 to 300).map(i => s"File:Pasted$i.jpg").mkString("\n")
        val result = save(app, "admin@example.com", saveRound(round, excludeCoi = true).map {
          case ("distribution", _) => "distribution" -> "3"
          case other               => other
        } ++ Seq("fileList" -> pasted))
        val page = org.jsoup.Jsoup.parse(contentAsString(result))
        val conflicts = DB.readOnly(implicit s => sql"""SELECT id FROM job WHERE kind = 'round_conflicts' AND subject_id = $r"""
          .map(_.long(1)).list()).flatMap(services.jobs.JobJdbc.findById(_))
        val distributions = DB.readOnly(implicit s => sql"""SELECT COUNT(*) FROM job WHERE kind =
          ${services.distribution.RoundDistributionHandler.Kind} AND subject_id = $r""".map(_.int(1)).single().get)
        (status(result) === BAD_REQUEST) and
          (page.text must contain("Round 1 is saved. Its new files weren’t distributed:")) and
          (page.text must contain("round 1's jurors can't take the files")) and
          // nothing promised; the job started is said
          (page.text must not(contain("queued once that has finished"))) and
          (page.text must contain("2 files are being disqualified")) and
          (page.select("textarea[name=fileList]").text.split("\\s+").toSeq.size === 200) and
          (conflicts.map(j => services.distribution.RoundConflictsHandler.thenOf(j).isDefined) === Seq(false)) and
          (conflicts.map((j: services.jobs.Job) => j.status) === Seq(services.jobs.JobStatus.Done)) and (distributions === 0) and
          (RoundImageJdbc.disqualified(r).map(_.pageId) === Seq(1L, 2L))
      }
    }

    "refuse the distribution asked with the tick at the save while a failed fill waits for its Retry: nothing resumed, the job queued without it, said [refix V1]" in {
      testDbApp { app =>
        val round = setUp()
        val r = round.getId
        val juror = User.findByEmail("juror@example.com").head
        round.addUsers(Seq(RoundUser(r, juror.getId, "jury", active = true)))
        Round.setActive(r, active = false)
        val fill = DB.autoCommit { implicit s =>
          val id = services.jobs.JobJdbc.insert(services.jobs.NewJob(services.distribution.RoundDistributionHandler.Kind,
            Some(contestId), Some(services.distribution.RoundDistributionHandler.SubjectType), Some(r),
            params = play.api.libs.json.Json.obj("roundId" -> r, "mode" -> "fill")), owner = None)
          sql"UPDATE job SET status = 'failed', active_dedupe_key = NULL WHERE id = $id".update()
          id
        }
        val result = save(app, "admin@example.com", saveRound(round, excludeCoi = true) ++
          Seq("newImages" -> "true", "fileList" -> "File:Image5.jpg"))
        val page = org.jsoup.Jsoup.parse(contentAsString(result))
        val conflicts = DB.readOnly(implicit s => sql"""SELECT id FROM job WHERE kind = 'round_conflicts' AND subject_id = $r"""
          .map(_.long(1)).list()).flatMap(services.jobs.JobJdbc.findById(_))
        (status(result) === BAD_REQUEST) and
          (page.text must contain("a failed distribution of round 1 waits for its Retry: retry it on the round form's page " +
            "or on the Rounds page once the conflicts job has finished, then ask for these files again")) and
          (page.select("textarea[name=fileList]").text === "File:Image5.jpg") and
          (services.jobs.JobJdbc.findById(fill).map(_.status) must beSome(services.jobs.JobStatus.Failed)) and
          (conflicts.map(j => services.distribution.RoundConflictsHandler.thenOf(j).isDefined) === Seq(false)) and
          (RoundImageJdbc.disqualified(r).map(_.pageId) === Seq(1L, 2L))
      }
    }

    "after a failure through the form, jobs in the background: no fill until a Retry finishes the job, then exactly one fill and one start entry [refix V1]" in {
      CoiFormCrash.crashes.set(1)
      testDbAppWith(play.api.inject.bind[services.distribution.RoundConflictsHandler].to[CoiFormCrash]) { app =>
        val (r, result) = combinedSave(app)
        val code = status(result)
        val scheduler = app.injector.instanceOf[services.jobs.JobScheduler]
        val conflicts = jobsOf(r, "round_conflicts")
        val failed = conflicts.map(scheduler.await(_).status)
        val atFailure = (fills(r), starts(r))
        status(jobPost(app, s"/admin/jobs/${conflicts.head}/retry")) === SEE_OTHER
        val retried = scheduler.await(conflicts.head).status
        val distributions = settled(scheduler, r)
        (code === SEE_OTHER) and (failed === Seq(services.jobs.JobStatus.Failed)) and (atFailure === ((0, 0))) and
          (retried === services.jobs.JobStatus.Done) and (distributions.forall(_ == services.jobs.JobStatus.Done) must beTrue) and
          (fills(r) === 1) and (starts(r) === 1) and
          (VoteJdbc.byRound(r).groupBy(_.pageId).map { case (p, vs) => p -> vs.size } === Map(3L -> 1, 4L -> 1, 5L -> 1)) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }(Map("jobs.mode" -> "background", "jobs.pollInterval" -> "100 milliseconds"))
    }

    "after a failure and a Cancel through the form, jobs in the background: no fill, no start entry, the end entry says so [refix V1]" in {
      CoiFormCrash.crashes.set(1)
      testDbAppWith(play.api.inject.bind[services.distribution.RoundConflictsHandler].to[CoiFormCrash]) { app =>
        val (r, result) = combinedSave(app)
        val code = status(result)
        val scheduler = app.injector.instanceOf[services.jobs.JobScheduler]
        val conflicts = jobsOf(r, "round_conflicts")
        val failed = conflicts.map(scheduler.await(_).status)
        status(jobPost(app, s"/admin/jobs/${conflicts.head}/cancel")) === SEE_OTHER
        val ends = DB.readOnly(implicit s => sql"""SELECT detail FROM contest_change
          WHERE JSON_EXTRACT(detail, '$$.round') = $r AND JSON_EXTRACT(detail, '$$.path') = 'coi_disqualify_end' ORDER BY id"""
          .map(rs => play.api.libs.json.Json.parse(rs.string(1))).list())
        (code === SEE_OTHER) and (failed === Seq(services.jobs.JobStatus.Failed)) and
          (services.jobs.JobJdbc.findById(conflicts.head).map(_.status) must beSome(services.jobs.JobStatus.Cancelled)) and
          (fills(r) === 0) and (starts(r) === 0) and (jobsOf(r, services.distribution.RoundDistributionHandler.Kind) must beEmpty) and
          (ends.map(e => (e \ "ended" \ "outcome").as[String]) === Seq("failed", "cancelled")) and
          (ends.map(e => (e \ "ended" \ "newFiles").as[String]).distinct === Seq("not_distributed")) and
          (RoundImageInvariants.violations(r) must beEmpty)
      }(Map("jobs.mode" -> "background", "jobs.pollInterval" -> "100 milliseconds"))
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
        contentAsString(page(app, "admin@example.com", s"/admin/rounds/edit?id=$r&contestId=$contestId")) must
          contain("data-coi-round-files=\"0\"")
        val again = save(app, "admin@example.com", saveRound(round, excludeCoi = true))
        status(again) === SEE_OTHER
        // the save said, nothing disqualified
        flash(again).get("success") must beSome("Round “R” is saved.")
        RoundImageJdbc.disqualified(r).map(_.pageId) === Seq(2L)
        VoteJdbc.byRound(r).map(_.pageId).toSet === Set(1L, 3L)
      }
    }

    "say the round is being distributed, also when it has no conflicts, and not set the flag" in {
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
        (status(result) === SEE_OTHER) and (flash(result).get("error") must beSome(contain("distributed"))) and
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

/** The `round_conflicts` handler with its first windows crashing, as many as [[CoiFormCrash.crashes]] says (refix V1: a
  * failure of the job queued by the round form's combined save, jobs in the background).
  */
@javax.inject.Singleton
class CoiFormCrash @javax.inject.Inject() (config: play.api.Configuration,
    distribution: services.distribution.RoundDistributionHandler)
    extends services.distribution.RoundConflictsHandler(config, distribution) {
  override protected def afterWindow(roundId: Long, pageIds: Seq[Long])(implicit session: DBSession): Unit =
    if (CoiFormCrash.crashes.getAndUpdate(n => math.max(0, n - 1)) > 0) throw new RuntimeException("simulated crash")
}

object CoiFormCrash {
  val crashes = new java.util.concurrent.atomic.AtomicInteger()
}
