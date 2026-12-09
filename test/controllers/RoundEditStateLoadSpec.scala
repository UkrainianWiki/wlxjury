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
          // given out, taken by a later round, held by a job, half applied: the first reason, the later round (2026-12-04)
          (state.rates must_== Locked(RoundEditState.RatesLockedTakenKey, Seq("2"))) and
          (state.jurorsPerFile must_== Locked(RoundEditState.QuorumLockedKey)) and
          (state.hold.value.map(h => (h.job.id, h.open)) must beSome((holding, true))) and
          (state.scoreRule must_== Locked(RoundEditState.ScoreRuleLockedKey, Seq("1", "2"))) and
          // the later round: its own change half applied, no round taking its files
          (RoundEditState.load(root, Round.findById(later.getId).get, Round.findByContest(c), criteriaEnabled = true).scoreRule must_== Editable)
      }
    }
  }

  "\"Leave out conflicts of interest\" for an admin who judges the round (part 3 of docs/plans/2026-12-06-disqualify-open-round.md)" should {

    "be locked with its reason while the round is open and the box unticked, on File rules as it renders it (its section read); on the form once the round is stopped, and for another admin" in {
      testDbApp { implicit app =>
        val contest = contestDao.create(None, "Wiki Loves Earth", 2026, "Nepal")
        val c = contest.getId
        def admin(email: String) = User.create(User(email, email, None, Set(User.ADMIN_ROLE), Some("hash"), Some(c)))
        val judge = admin("judge@example.com")
        val other = admin("admin@example.com")
        val round = roundDao.create(Round(None, 1, Some("R"), c, active = true, status = Some(Round.Status.Active)))
        round.addUsers(Seq(db.scalikejdbc.RoundUser(round.getId, judge.getId, "jury", active = true)))
        def state(u: User) = RoundEditState.load(Secured.withSeries(u, Some(c.toString)), Round.findById(round.getId).get,
          Round.findByContest(c), criteriaEnabled = true)
        def box(u: User) = Jsoup.parse(contentAsString(route(app, FakeRequest(GET, s"/admin/rounds/${round.getId}/rules")
          .withSession(Secured.UserName -> u.email, Secured.CurrentContestId -> c.toString).withCSRFToken).get))
        val messages = app.injector.instanceOf[play.api.i18n.MessagesApi].preferred(Seq(play.api.i18n.Lang("en")))
        val open = (state(judge).excludeCoi, state(other).excludeCoi)
        val openBox = box(judge)
        val otherBox = box(other)
        Round.setActive(round.getId, active = false)
        val stopped = state(judge).excludeCoi
        val stoppedBox = box(judge)
        (open === ((Locked(RoundEditState.OwnVotesKey), Editable))) and (stopped === Editable) and
          // locked: File rules' conflicts section read with the reason under its heading, no box to tick (task B5 of
          // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md: flow.RoundActions' round-coi-save refuses it)
          (openBox.select("input[name=excludeCoi][type=checkbox]").size === 0) and
          (openBox.select("#round-rules-coi[data-mode=read] .wlx-rules-reason").text === messages(RoundEditState.OwnVotesKey)) and
          (otherBox.select("input[name=excludeCoi][type=checkbox]").size === 1) and
          (otherBox.select("input[name=excludeCoi][type=checkbox]").hasAttr("disabled") must beFalse) and
          (stoppedBox.select("input[name=excludeCoi][type=checkbox]").hasAttr("disabled") must beFalse)
      }
    }
  }

  "the rating's lock (RoundService.ratingChangeRefusal: until the first cast vote, the maintainer's decisions of 2026-12-01 and 2026-12-04)" should {

    "be the rule's reason per state, rows of rate 0 no votes, and on Jurors and voting for a round given out with none cast" in {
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
        def open() = round(distributing = false, Round.Status.Active)
        def stopped() = round(distributing = false, Round.Status.Paused)
        def withJob(r: Round): Round = {
          JobJdbc.insert(NewJob(RoundDistributionHandler.Kind, contestId = Some(c),
            subjectType = Some(RoundDistributionHandler.SubjectType), subjectId = r.id,
            dedupeKey = Some(RoundDistributionHandler.dedupeKey(r.getId)), params = Json.obj(), createdBy = root.id),
            owner = None)(AutoSession)
          r
        }
        // a vote row of `rate`: 0 is a task a distribution adds, no vote
        def withVote(r: Round, rate: Int = 0): Round = { db.scalikejdbc.VoteJdbc.create(501L, rate, juror.getId, r.getId); r }
        def takenBy(r: Round): Long = {
          number += 1
          roundDao.create(Round(None, number, Some(s"R$number"), c, previous = Some(r.getId.toString)))
          number
        }
        // set aside, as a file deleted on Commons moves its votes
        def aside(r: Round): Round = {
          DB.localTx { implicit s =>
            val id = sql"SELECT id FROM vote WHERE round_id = ${r.getId}".map(_.long(1)).single().get
            sql"INSERT INTO vote_aside SELECT * FROM vote WHERE id = $id".update()
            sql"DELETE FROM vote WHERE id = $id".update(): Unit
          }
          r
        }
        // a rated round with two criteria, one marked on a vote whose own rate is still 0 (partly rated)
        def marked(r: Round): Round = {
          val Seq(a, b) = db.scalikejdbc.CriterionJdbc.all().take(2).map(_.id)
          withVote(r)
          DB.localTx { implicit s =>
            Round.updateRates(r.getId, Round.ratesById(5))
            db.scalikejdbc.RoundCriterion.insert(r.getId, Seq(a, b))
            val id = sql"SELECT id FROM vote WHERE round_id = ${r.getId}".map(_.long(1)).single().get
            sql"INSERT INTO criteria_rate (vote_id, criterion_id, rate) VALUES ($id, $a, 3)".update(): Unit
          }
          r
        }
        def frozen(r: Round): Round = { DB.localTx { implicit s => Round.lock(Seq(r.getId)); Round.freeze(Seq(r.getId)) }; r }
        def half(r: Round): Round = { halfAppliedJob(c, r.getId); r }
        def reason(r: Round, viewer: User = root) =
          RoundEditState.load(viewer, Round.findById(r.getId).get, Round.findByContest(c), criteriaEnabled = true).rates
        val elsewhere = SettingLock.Elsewhere(RoundEditState.RatesElsewhereKey)
        val voted = Locked(RoundEditState.RatesLockedVotedKey)
        val takenOpen = open()
        val takenNumber = takenBy(takenOpen)
        takenBy(takenOpen)
        val all = withVote(withJob(open()), rate = 1)
        takenBy(all)
        // in review, also with rows of rate 0 (a distribution that didn't finish: no votes); with a cast vote; a job
        (reason(inReview()) must_== Editable) and
          (reason(withVote(inReview())) must_== Editable) and
          (reason(withVote(inReview(), rate = 1)) must_== voted) and
          (reason(withJob(inReview())) must_== Locked(RoundEditState.RatesLockedJobKey)) and
          // given out, open with rows of rate 0 only, stopped with none cast: on Jurors and voting, not on this form
          (reason(withVote(open())) must_== elsewhere) and
          (reason(stopped()) must_== elsewhere) and
          // one cast vote; a criterion's mark only; a vote aside; a no (-1) is a cast vote too
          (reason(withVote(stopped(), rate = 1)) must_== voted) and
          (reason(marked(stopped())) must_== voted) and
          (reason(aside(withVote(stopped(), rate = 1))) must_== voted) and
          (reason(withVote(open(), rate = -1)) must_== voted) and
          // a job; a later round (the lowest number of two); half applied; frozen with no job of its own
          (reason(withJob(open())) must_== Locked(RoundEditState.RatesLockedJobKey)) and
          (reason(takenOpen) must_== Locked(RoundEditState.RatesLockedTakenKey, Seq(takenNumber.toString))) and
          (reason(half(stopped())) must_== Locked(RoundEditState.RatesLockedHalfAppliedKey)) and
          (reason(frozen(stopped())) must_== Locked(RoundEditState.RatesLockedFrozenKey)) and
          // the first that holds: a vote cast before a later round and a job
          (reason(all) must_== voted) and
          // being created (draft), no job: its files not found
          (reason(round(distributing = true, Round.Status.Draft)) must_== Locked(RoundEditState.RatesLockedSetupKey))
      }
    }

    "tell an admin who judges the open round why not, whatever else holds; once it is stopped, the rule's reason" in {
      testDbApp { implicit app =>
        val contest = contestDao.create(None, "Wiki Loves Earth", 2026, "Nepal")
        val c = contest.getId
        val admin = userDao.create(User("Admin", "admin@example.com", None, Set("admin"), contestId = Some(c)))
        imageDao.batchInsert(Seq(Image(501L, "File:Given.jpg", None, None, 1000, 800)))
        val r = roundDao.create(Round(None, 1, Some("R1"), c, distributing = false, status = Some(Round.Status.Active), active = true))
        r.addUsers(Seq(db.scalikejdbc.RoundUser(r.getId, admin.getId, "jury", active = true)))
        db.scalikejdbc.VoteJdbc.create(501L, 1, admin.getId, r.getId)
        def reason() = RoundEditState.load(admin, Round.findById(r.getId).get, Round.findByContest(c), criteriaEnabled = true).rates
        val judging = reason()
        Round.setActiveOutcome(r.getId, active = false, admin.id)
        (judging must_== Locked(RoundEditState.RatesLockedOwnVotesKey)) and
          (reason() must_== Locked(RoundEditState.RatesLockedVotedKey))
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
        // read now, before the saves below change the round (the rule is read on demand)
        val rates = state.rates
        val form = Jsoup.parse(contentAsString(getAs(app, admin, s"/admin/rounds/${round.getId}/rules")))
        val jurors = getAs(app, admin, s"/admin/rounds/${round.getId}/jurors")
        val jurorsStatus = status(jurors)
        val jurorsPage = Jsoup.parse(contentAsString(jurors))
        // not in review: no form there, so no rating type, the creation's state said instead
        val jurorsRates = jurorsPage.select("select#voteType, input#maxRate").size
        val jurorsSaid = jurorsPage.select("#round-jurors-state, #round-jurors-not-in-review").size
        // the form posted without its `reapply` field (saveEdit): taken under the round's lock by the same rule as the
        // form's (RoundService.ratingChangeRefusal), no longer refused there by a rule of its own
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
          (rates must_== Editable) and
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
