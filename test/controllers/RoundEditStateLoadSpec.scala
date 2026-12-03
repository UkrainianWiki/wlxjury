package controllers

import controllers.SettingLock.{Editable, Locked}
import db.scalikejdbc.{PlayTestDb, Round, TestDb, User}
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import org.scalawiki.dto.Page
import play.api.Application
import play.api.inject.bind
import play.api.libs.json.Json
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.RoundService
import services.distribution.{RoundDistributionHandler, RoundMembershipHandler, RoundRebalanceHandler}
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile}
import services.jobs.{JobJdbc, NewJob}

/** [[RoundEditState.load]] on the database: the facts it reads and the locks they give, and the rating type's rules
  * (RoundEditState.rates: the form's, also under the save's lock since I2, and the jurors form's), so that a change of
  * them is deliberate.
  */
class RoundEditStateLoadSpec extends PlaySpecification with PlayTestDb {

  sequential

  /** A source edit of the round that failed after saving its change: half applied. */
  private def halfAppliedJob(contestId: Long, roundId: Long): Long = DB.localTx { implicit s =>
    val state = """{"phase": "remove", "committed": true, "sourceVersion": 999999}"""
    val params = s"""{"roundId": $roundId, "previewJobId": 0, "action": "source_edit", "voted": "keep", "reason": "Why"}"""
    sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, status, params, state)
          VALUES (${RoundMembershipHandler.Kind}, $contestId, 'round', $roundId, 'failed', $params, $state)"""
      .updateAndReturnGeneratedKey()
  }

  "load" should {

    "read a half-applied change, the job holding the round and a later round's half-applied change" in {
      testDbApp { implicit app =>
        val contest = contestDao.create(None, "Wiki Loves Earth", 2026, "Nepal")
        val c = contest.getId
        val root = User.create(User("Root", "root@example.com", None, Set(User.ROOT_ROLE), isRoot = true))
        val first = roundDao.create(Round(None, 1, Some("First"), c, active = true, status = Some(Round.Status.Active),
          excludeCoi = true))
        val later = roundDao.create(Round(None, 2, Some("Later"), c, active = true, status = Some(Round.Status.Active),
          previous = Some(first.getId.toString)))
        val ownChange = halfAppliedJob(c, first.getId)
        halfAppliedJob(c, later.getId)
        // a juror's add holding the first round's key, the round frozen by it
        val holding = JobJdbc.insert(NewJob(RoundRebalanceHandler.Kind, contestId = Some(c),
          subjectType = Some(RoundDistributionHandler.SubjectType), subjectId = first.id,
          dedupeKey = Some(RoundDistributionHandler.dedupeKey(first.getId)), params = Json.obj("add" -> 0),
          createdBy = root.id), owner = None)(AutoSession)
        DB.localTx { implicit s => Round.lock(Seq(first.getId)); Round.freeze(Seq(first.getId)) }
        val stored = Round.findById(first.getId).get
        val state = RoundEditState.load(root, stored, Round.findByContest(c), criteriaEnabled = true)
        (state.isNew must beFalse) and (state.reapply must beFalse) and (state.takenFrom must beTrue) and
          (state.halfApplied.map(_.id) must beSome(ownChange)) and (state.coiHeld must beSome(true)) and
          (state.excludeCoi must_== Locked(RoundEditState.CoiLockedKey)) and
          (state.sourceEdit.collect { case h: SourceEditState.HalfApplied => h.job.id } must beSome(ownChange)) and
          (state.filters must_== Locked(RoundEditState.FiltersSourceNoteKey)) and
          // distributed, taken by a later round and held by a job: the first reason, distributed (2026-12-01)
          (state.rates must_== Locked(RoundEditState.RatesLockedDistributedKey)) and
          (state.jurorsPerFile must_== Locked(RoundEditState.QuorumLockedKey)) and
          (state.hold.value.map(h => (h.job.id, h.open)) must beSome((holding, true))) and
          (state.scoreRule must_== Locked(RoundEditState.ScoreRuleLockedKey, Seq("1", "2"))) and
          // the later round: its own change half applied, no round taking its files
          (RoundEditState.load(root, Round.findById(later.getId).get, Round.findByContest(c), criteriaEnabled = true).scoreRule must_== Editable)
      }
    }
  }

  "the rating's lock reason (the maintainer's decision of 2026-12-01)" should {

    "be the first that holds: distributed, a later round taking its files, a job, files given out, else setup" in {
      testDbApp { implicit app =>
        val contest = contestDao.create(None, "Wiki Loves Earth", 2026, "Nepal")
        val c = contest.getId
        val root = User.create(User("Root", "root@example.com", None, Set(User.ROOT_ROLE), isRoot = true))
        val juror = userDao.create(User("Juror", "juror@example.com", None, Set("jury"), contestId = Some(c)))
        imageDao.batchInsert(Seq(Image(501L, "File:Given.jpg", None, None, 1000, 800)))
        var number = 0L
        def round(distributing: Boolean, status: String): Round = {
          number += 1
          roundDao.create(Round(None, number, Some(s"R$number"), c, distributing = distributing, status = Some(status),
            active = status == Round.Status.Active))
        }
        def inReview() = round(distributing = true, Round.Status.Paused)
        def withJob(r: Round): Round = {
          JobJdbc.insert(NewJob(RoundDistributionHandler.Kind, contestId = Some(c),
            subjectType = Some(RoundDistributionHandler.SubjectType), subjectId = r.id,
            dedupeKey = Some(RoundDistributionHandler.dedupeKey(r.getId)), params = Json.obj(), createdBy = root.id),
            owner = None)(AutoSession)
          r
        }
        def withVote(r: Round): Round = { db.scalikejdbc.VoteJdbc.create(501L, 0, juror.getId, r.getId); r }
        def takenBy(r: Round): Long = {
          number += 1
          roundDao.create(Round(None, number, Some(s"R$number"), c, previous = Some(r.getId.toString)))
          number
        }
        // 1: distributed (open, or stopped after its distribution), even with a job of its own
        val open = withJob(round(distributing = false, Round.Status.Active))
        val stopped = round(distributing = false, Round.Status.Paused)
        // 2: in review, a later round taking its files: that round's number (the lowest of two), before its job
        val taken = withJob(inReview())
        val firstTaker = takenBy(taken)
        takenBy(taken)
        // 3: in review with a job, also with vote rows
        val job = withVote(withJob(inReview()))
        // 4: in review, files given out by a distribution that didn't finish
        val given = withVote(inReview())
        // 5: being created (draft), no job, nothing given out
        val setup = round(distributing = true, Round.Status.Draft)
        def reason(r: Round) = RoundEditState.load(root, Round.findById(r.getId).get, Round.findByContest(c), criteriaEnabled = true).rates
        (reason(open) must_== Locked(RoundEditState.RatesLockedDistributedKey)) and
          (reason(stopped) must_== Locked(RoundEditState.RatesLockedDistributedKey)) and
          (reason(taken) must_== Locked(RoundEditState.RatesLockedTakenKey, Seq(firstTaker.toString))) and
          (reason(job) must_== Locked(RoundEditState.RatesLockedJobKey)) and
          (reason(given) must_== Locked(RoundEditState.RatesLockedGivenKey)) and
          (reason(setup) must_== Locked(RoundEditState.RatesLockedSetupKey)) and
          // a round being set up: editable, its facts never read
          (reason(inReview()) must_== Editable)
      }
    }
  }

  "the rating type of a list round whose creation's fill failed (the form's rule, also under the save's lock; I2)" should {

    "be editable on the round form, taken by its re-apply and by a save without `reapply`, not offered by the jurors form" in {
      val commons = new FlakyCommons(Seq(FakeFile(Image(101L, "File:One.jpg", None, None, 1000, 800))))
      testDbAppWith(bind[CommonsSource].toInstance(commons)) { implicit app =>
        val contest = contestDao.create(None, "Wiki Loves Earth", 2026, "Nepal")
        TestDb.setSource(contest.getId, Some("Category:Contest"))
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = contest.id))
        commons.down = true
        status(postAs(app, admin, listFields(contest.getId, "File:One.jpg"))) must_== SEE_OTHER
        commons.down = false
        val round = Round.findByContest(contest.getId).head
        val failedCreation = RoundService.failedListCreation(round)
        val state = RoundEditState.load(admin, round, Round.findByContest(contest.getId), criteriaEnabled = true)
        val form = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/edit?id=${round.getId}&contestId=${contest.getId}")))
        val jurors = getAs(app, admin, s"/admin/rounds/${round.getId}/jurors")
        val jurorsStatus = status(jurors)
        val jurorsPage = Jsoup.parse(contentAsString(jurors))
        // not in review: no form there, so no rating type, the creation's state said instead
        val jurorsRates = jurorsPage.select("select#voteType, input#maxRate").size
        val jurorsSaid = jurorsPage.select("#round-jurors-state, #round-jurors-not-in-review").size
        // the form posted without its `reapply` field (saveEdit): taken under the round's lock by the same rule as the
        // form's (RoundService.reapplyable), no longer refused there by a rule of its own
        val plain = postAs(app, admin, editFields(round, "5"))
        val plainStatus = status(plain)
        val plainText = Jsoup.parse(contentAsString(plain)).text
        val ratesAfterPlain = Round.findById(round.getId).get.rates.id
        val stillSetUp = RoundService.failedListCreation(Round.findById(round.getId).get)
        // the form's own save, a re-apply: taken
        val reapplied = status(postAs(app, admin, editFields(round, "1") :+ ("reapply" -> "true")))
        // any of the rating's refusals (round.rates.locked with its reason)
        val refusedText = "The vote type and the highest rate can’t change"
        (failedCreation must beTrue) and (state.reapply must beTrue) and
          (state.rates must_== Editable) and
          (form.select("select#voteType[disabled], input#maxRate[readonly]").size === 0) and (form.select("input[name=reapply]").size === 1) and
          (jurorsStatus === OK) and (jurorsRates === 0) and (jurorsSaid === 1) and
          (plainStatus === SEE_OTHER) and (plainText must not(contain(refusedText))) and (ratesAfterPlain === 5) and
          (stillSetUp must beTrue) and
          (reapplied === SEE_OTHER) and (Round.findById(round.getId).get.rates.id === 1)
      }
    }
  }

  /** Commons that fails its lookups while `down`. */
  private class FlakyCommons(files: Seq[FakeFile]) extends FakeCommonsSource(files) {
    @volatile var down = false
    override def filesByTitles(titles: Seq[String], info: Boolean, text: Boolean): Seq[Page] =
      if (down) throw new RuntimeException("Commons is down") else super.filesByTitles(titles, info, text)
  }

  private def listFields(contestId: Long, list: String): Seq[(String, String)] =
    Seq("number" -> "0", "name" -> "Final", "contest" -> contestId.toString, "roles" -> "jury", "rates" -> "1",
      "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "sourceMode" -> "list",
      "sourceControlsShown" -> "true", "sourceFileList" -> list)

  /** The round's form posted with the rating type `rates`, without `reapply`. */
  private def editFields(round: Round, rates: String): Seq[(String, String)] =
    listFields(round.contestId, "File:One.jpg").filterNot(f => f._1 == "number" || f._1 == "rates") ++
      Seq("id" -> round.getId.toString, "number" -> round.number.toString, "rates" -> rates)

  private def getAs(app: Application, user: User, path: String) =
    route(app, FakeRequest(GET, path).withSession(Secured.UserName -> user.email)).get

  private def postAs(app: Application, user: User, fields: Seq[(String, String)]) =
    route(app, FakeRequest(POST, "/admin/rounds/save").withFormUrlEncodedBody(fields: _*)
      .withSession(Secured.UserName -> user.email).withCSRFToken).get
}
