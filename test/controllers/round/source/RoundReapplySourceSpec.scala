package controllers
package round.source

import db.scalikejdbc.{Round, RoundImageJdbc, TestDb, User}
import org.jsoup.Jsoup
import org.scalawiki.dto.Page
import play.api.Application
import play.api.i18n.{Lang, Messages, MessagesApi}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.RoundService
import services.distribution.{DistributionSource, RoundSourceSnapshot}
import services.imports.{FakeCommonsSource, FakeFile}
import testkit.SharedWikimedia.Fakes
import testkit.TestData
import testkit.TestData.addContestFiles
import testkit.{ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury.Image

/** "Re-apply filters" of a round in review posted without the source choice (no `sourceControlsShown`, no
  * `sourceMode`: an older page or a hand-made request; the round form always posts the choice when the filters are
  * editable). A round with a recorded source has the posted filters checked against that source, by the rules the
  * source choice checks ([[RoundService.validSource]]): a combination they refuse is refused with the key the form
  * would show, nothing saved, no job queued, the form shown again (400). A round with no recorded source (from before
  * sources were recorded) takes the filters as before: its source is what its settings establish.
  *
  * The other paths that take the round form's filters write none without a source (the plain save, "Distribute new
  * files"); the source edit's preview refuses a POST without one ([[RoundSourcePreviewSpec]]). Who may post the form:
  * [[RoundSourceCheckSpec]] ("not be saved by an organizer, another contest's admin or an inactive member, nor on
  * another contest's round", "need the CSRF token to be saved").
  */
class RoundReapplySourceSpec extends ScopedAppDbSpec {

  /** An example's files, their page ids its own ([[Unique.pageIds]]), allocated before its app (whose fake Commons
    * lists them): the n-th, from 1, `File:F<page id>.jpg`; the contest's 1-3, the 4th ([[outside]]) outside it; and
    * the category of its rounds, the example's own ([[Unique]]), as its fakes' keys are (testing practices §2.6).
    */
  private case class Files(ids: Seq[Long], intake: String) {
    def id(n: Int): Long = ids(n - 1)
    def title(n: Int): String = s"File:F${id(n)}.jpg"
    def image(n: Int): Image = Image(id(n), title(n), None, None, 1000, 800)
    def images: Seq[Image] = (1 to 3).map(image)
    def outside: Long = id(4)
    def all: Seq[FakeFile] = (1 to 4).map(n => FakeFile(image(n)))
  }

  private def newFiles(): Files = Files(Unique.pageIds(4), Unique.name("Category:Intake"))

  /** Commons: the contest's files 1-3 and file 4, outside the contest; the category [[Files.intake]] has 1 and 4. */
  private def commons(files: Files) =
    new FakeCommonsSource(files.all, members = Map(files.intake -> Seq(files.id(1), files.outside)))

  /** Commons that fails its lookups of a list while `down` (a list round's creation's fill fails). */
  private class FlakyCommons(files: Files) extends FakeCommonsSource(files.all) {
    @volatile var down = false
    override def filesByTitles(titles: Seq[String], info: Boolean, text: Boolean): Seq[Page] =
      if (down) throw new RuntimeException("Commons is down") else super.filesByTitles(titles, info, text)
  }

  /** The category filter's files, from the same members. */
  private def categoryFiles(files: Files): Map[String, Seq[Long]] = Map(files.intake -> Seq(files.id(1), files.outside))

  /** The example's app, with its files' Commons. */
  private def app[T](body: Files => Application => T): T = {
    val files = newFiles()
    testDbAppFaking(Fakes.commons(commons(files)).withCategoryFiles(categoryFiles(files)))(body(files))
  }

  private def messages(
      implicit app: Application): Messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))

  "a re-apply posted without the source choice" should {

    "be refused for a list round given previous rounds, with the form's key, nothing saved and no job queued" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val earlier = earlierRound(contest.getId, files)
        val round = saved(admin, withSource(contest.getId, "list", "sourceFileList" -> files.title(1)))
        val before = state(round)
        val refused = postAs(admin, crafted(round, "previousRound[0]" -> earlier.getId.toString))
        (status(refused) === BAD_REQUEST) and
          // said at the previous rounds, as the form says it
          (Jsoup.parse(contentAsString(refused)).select("#source-panel-previous").text must
            contain(messages.apply("round.source.previous.unused"))) and
          (state(round) === before) and (before._2.map(_._2) must beSome("list"))
      }
    }

    "be refused for a list round whose creation's fill failed, given previous rounds, nothing saved" in {
      val files = newFiles()
      val flaky = new FlakyCommons(files)
      testDbAppFaking(Fakes.commons(flaky).withCategoryFiles(categoryFiles(files))) {
        implicit app =>
          val (contest, admin) = contestWithFiles(files)
          val earlier = earlierRound(contest.getId, files)
          flaky.down = true
          status(postAs(admin, withSource(contest.getId, "list", "sourceFileList" -> files.title(1)))) must_== SEE_OTHER
          flaky.down = false
          val round = Round.findByContest(contest.getId).filterNot(_.id == earlier.id).head
          val failed = RoundService.failedListCreation(round)
          val before = state(round)
          val refused = postAs(admin, crafted(round, "previousRound[0]" -> earlier.getId.toString))
          (failed must beTrue) and (status(refused) === BAD_REQUEST) and
            (Jsoup.parse(contentAsString(refused)).text must contain(
              messages.apply("round.source.previous.unused"))) and
            (state(round) === before) and (before._2.map(_._2) must beSome("list"))
      }
    }

    "be refused for a category round given previous rounds, or left without a category it takes files from" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val earlier = earlierRound(contest.getId, files)
        val round = saved(admin, withSource(contest.getId, "category", "source" -> files.intake))
        val before = state(round)
        val withPrevious =
          postAs(admin, crafted(round, "source" -> files.intake, "previousRound[0]" -> earlier.getId.toString))
        val previousRefused = (status(withPrevious),
          Jsoup.parse(contentAsString(withPrevious)).text.contains(messages.apply("round.source.previous.unused")))
        // no category: the category source's own refusal, said at the source choice
        val noCategory = postAs(admin, crafted(round))
        (previousRefused === ((BAD_REQUEST, true))) and (status(noCategory) === BAD_REQUEST) and
          (Jsoup.parse(contentAsString(noCategory)).select("#sourceMode_field").text must
            contain(messages.apply("round.source.mode.required"))) and
          (state(round) === before) and (before._2.map(_._2) must beSome("category"))
      }
    }

    "be refused for a Commons category round given previous rounds, or with no category, nothing saved" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val earlier = earlierRound(contest.getId, files)
        val round = saved(admin, withSource(contest.getId, RoundSourceSnapshot.CommonsCategory, "source" -> files.intake))
        val before = state(round)
        val withPrevious =
          postAs(admin, crafted(round, "source" -> files.intake, "previousRound[0]" -> earlier.getId.toString))
        val previousRefused = (status(withPrevious),
          Jsoup.parse(contentAsString(withPrevious)).text.contains(messages.apply("round.source.previous.unused")))
        // no category the round takes its files from: said as at "Only files in category"
        val noCategory = postAs(admin, crafted(round))
        (previousRefused === ((BAD_REQUEST, true))) and (status(noCategory) === BAD_REQUEST) and
          // said at "Only files in category", as the form says it
          (Jsoup.parse(contentAsString(noCategory)).select("#category-first").text must
            contain(messages.apply(EditRound.CommonsCategoryRequiredKey))) and
          (state(round) === before) and (before._2.map(_._2) must beSome(RoundSourceSnapshot.CommonsCategory))
      }
    }

    "be refused for an all contest files round given a category it only takes files from, or previous rounds" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val earlier = earlierRound(contest.getId, files)
        val round = saved(admin, withSource(contest.getId, "all"))
        val before = state(round)
        val withCategory = postAs(admin, crafted(round, "source" -> "Category:Contest"))
        val categoryRefused = (status(withCategory),
          Jsoup.parse(contentAsString(withCategory)).select("#sourceMode_field").text
            .contains(messages.apply("round.source.all.category")))
        val withPrevious = postAs(admin, crafted(round, "previousRound[0]" -> earlier.getId.toString))
        (categoryRefused === ((BAD_REQUEST, true))) and (status(withPrevious) === BAD_REQUEST) and
          (Jsoup.parse(contentAsString(withPrevious)).text must contain(
            messages.apply("round.source.previous.unused"))) and
          (state(round) === before) and (before._2.map(_._2) must beSome("all"))
      }
    }

    "be refused for a previous rounds round with its previous rounds removed, and taken with them" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val earlier = earlierRound(contest.getId, files)
        val round = saved(admin, withSource(contest.getId, "previous", "previousRound[0]" -> earlier.getId.toString))
        val before = state(round)
        val removed = postAs(admin, crafted(round))
        val refused = (status(removed),
          Jsoup.parse(contentAsString(removed)).text.contains(messages.apply("round.source.mode.required")),
          state(round) == before)
        val kept = postAs(admin, crafted(round, "previousRound[0]" -> earlier.getId.toString, "minMpx" -> "1"))
        (refused === ((BAD_REQUEST, true, true))) and (status(kept) === SEE_OTHER) and
          (Round.findById(round.getId).flatMap(_.minMpx) must beSome(1)) and
          (Round.findById(round.getId).map(_.previousIds) must beSome(Seq(earlier.getId))) and
          // its source as recorded: no new version
          (DistributionSource.currentSource(round.getId) === before._2)
      }
    }

    "take a list round's other filters, its list kept as recorded" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val round = saved(admin, withSource(contest.getId, "list", "sourceFileList" -> files.title(1)))
        val before = DistributionSource.currentSource(round.getId)
        val reapplied = postAs(admin, crafted(round, "minMpx" -> "1"))
        (status(reapplied) === SEE_OTHER) and (Round.findById(round.getId).flatMap(_.minMpx) must beSome(1)) and
          (DistributionSource.currentSource(round.getId) === before) and (before.map(_._2) must beSome("list"))
      }
    }

    "take a round with no recorded source as before: its previous rounds saved, no source recorded" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val earlier = earlierRound(contest.getId, files)
        // created without a source choice (as rounds were before sources were recorded)
        val round = app.injector.instanceOf[RoundService]
          .submit(Round(None, 0, Some("Legacy"), contest.getId, active = true), Nil, review = true).round
        val inReview = Round.findById(round.getId).exists(_.inReview)
        val reapplied = postAs(admin, crafted(round, "previousRound[0]" -> earlier.getId.toString))
        (inReview must beTrue) and (status(reapplied) === SEE_OTHER) and
          (Round.findById(round.getId).map(_.previousIds) must beSome(Seq(earlier.getId))) and
          (DistributionSource.currentSource(round.getId) must beNone)
      }
    }
  }

  "the round form's other saves posted without the source choice" should {

    "write no previous rounds to a list round: the plain save and Distribute new files" in {
      app { files => implicit app =>
        val (contest, admin) = contestWithFiles(files)
        val earlier = earlierRound(contest.getId, files)
        val round = saved(admin, withSource(contest.getId, "list", "sourceFileList" -> files.title(1)))
        val before = Round.findById(round.getId).map(r => (r.previous, r.minMpx))
        val source = DistributionSource.currentSource(round.getId)
        val plain =
          crafted(round, "previousRound[0]" -> earlier.getId.toString, "minMpx" -> "1").filterNot(_._1 == "reapply")
        val save = status(postAs(admin, plain))
        val distribute = status(postAs(admin, plain :+ ("newImages" -> "true")))
        (save === SEE_OTHER) and (distribute === SEE_OTHER) and
          (Round.findById(round.getId).map(r => (r.previous, r.minMpx)) === before) and
          (DistributionSource.currentSource(round.getId) === source)
      }
    }
  }

  /** A round of the contest created before the round under test (a previous round is an earlier one), with file 2. */
  private def earlierRound(contestId: Long, files: Files): Round = {
    val earlier = TestData.insertRound(Round(None, 1, Some("Earlier"), contestId, active = true))
    sql"INSERT INTO round_image (round_id, page_id, status) VALUES (${earlier.getId}, ${files.id(2)}, 'in')".update()
    earlier
  }

  /** The round created by the round form's one button with `fields`, its fill done: in review. */
  private def saved(admin: User, fields: Seq[(String, String)])(implicit app: Application): Round = {
    val before = Round.findByContest(fields.toMap.apply("contest").toLong).map(_.getId).toSet
    status(postAs(admin, fields)) must_== SEE_OTHER
    val round = Round.findByContest(fields.toMap.apply("contest").toLong).filterNot(r => before(r.getId)).head
    require(round.inReview, s"round ${round.getId} not in review")
    round
  }

  /** What a refused re-apply leaves unchanged: the round's row, its source version, its jobs, its contest's change
    * log and its files.
    */
  private def state(round: Round) = (Round.findById(round.getId), DistributionSource.currentSource(round.getId),
    sql"SELECT id, status FROM job WHERE subject_type = 'round' AND subject_id = ${round.getId} ORDER BY id".map(rs =>
      rs.long(1) -> rs.string(2)).list(),
    sql"SELECT COUNT(*) FROM contest_change WHERE contest_id = ${round.contestId}".map(_.long(1)).single(),
    RoundImageJdbc.byRound(round.getId).map(_.pageId).toSet)

  /** A contest with files 1-3 in its category, and its admin. */
  private def contestWithFiles(files: Files) = {
    val contest = TestData.insertContest("WLE", 2026, "Nepal")
    TestDb.setSource(contest.getId, Some("Category:Contest"))
    addContestFiles(contest.getId, files.images)
    (contest, TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id)))
  }

  private def base(contestId: Long): Seq[(String, String)] =
    Seq("name" -> "Final", "contest" -> contestId.toString, "roles" -> "jury", "rates" -> "1",
      "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all")

  /** A new round's form with the source choice, as the page posts it. */
  private def withSource(contestId: Long, mode: String, more: (String, String)*): Seq[(String, String)] =
    (base(contestId) :+ ("number" -> "0")) ++ Seq("sourceMode" -> mode, "sourceControlsShown" -> "true") ++ more

  /** The round's re-apply without the source choice (no `sourceControlsShown`, no `sourceMode`), with `more`
    * replacing the base fields of the same name.
    */
  private def crafted(round: Round, more: (String, String)*): Seq[(String, String)] = {
    val names = more.map(_._1).toSet
    base(round.contestId).filterNot(p => names(p._1)) ++
      Seq("id" -> round.getId.toString, "number" -> round.number.toString, "reapply" -> "true") ++ more
  }

  private def postAs(user: User, fields: Seq[(String, String)])(implicit app: Application) =
    route(app,
      FakeRequest(POST, "/admin/rounds/save").withFormUrlEncodedBody(fields: _*)
        .withSession(Secured.UserName -> user.email).withCSRFToken)
      .get
}
