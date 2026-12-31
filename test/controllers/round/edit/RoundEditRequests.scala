package controllers
package round.edit

import db.scalikejdbc.{Round, TestDb, User}
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.TestData.addContestFiles
import testkit.{AppDbSpecBase, RoundFormSource, TestData, Unique}
import ua.org.wikimedia.wlx.jury.{ContestJury, Image}

/** What [[RoundEditPageSpec]] and [[RoundEditPageOwnAppSpec]] share: the fixture of a contest of the example's own and
  * the requests of the round form.
  */
trait RoundEditRequests { this: AppDbSpecBase =>

  protected def image(id: Long) = Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"12-345-$id"))

  /** A contest with an admin, two jurors, four images in the contest's category (of the page ids `pages`, the
    * example's own) and a binary round holding the first two of them.
    */
  protected def fixture(pages: Seq[Long] = Unique.pageIds(4)): (ContestJury, User, Round) = {
    val contest = TestData.insertContest("WLE", 2024, "Ukraine")
    TestDb.setSource(contest.getId, Some("Category:WLE images"))
    val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id))
    val jurors = (1 to 2).map(i =>
      TestData.createAccount(User(s"Juror $i", Unique.email(s"juror$i"), None, Set("jury"), contestId = contest.id)))
    val images = pages.map(image)
    addContestFiles(contest.getId, images)
    val round = TestData.insertRound(
      Round(None, 1, Some("Round 1"), contest.getId, distribution = 0, active = true))
    for (img <- images.take(2); juror <- jurors)
      TestData.insertVote(img.pageId, rate = 0, juryId = juror.getId, roundId = round.getId)
    (contest, admin, round)
  }

  protected def get(url: String, user: User) =
    FakeRequest(GET, url).withSession(Secured.UserName -> user.email).withCSRFToken

  /** The new-round form as the browser submits it, with its submission token. */
  protected def saveNewRound(contestId: Long, jurors: Seq[Long], token: String, user: User,
      extra: Seq[(String, String)] = Nil) =
    FakeRequest(POST, "/admin/rounds/save")
      .withSession(Secured.UserName -> user.email)
      .withFormUrlEncodedBody(RoundFormSource.withSource(
        Seq("number" -> "0", "name" -> "Round 2", "contest" -> contestId.toString, "roles" -> "jury",
          "distribution" -> "1", "rates" -> "1", "minMpx" -> "", "minSize" -> "", "mediaType" -> "all",
          "submitToken" -> token).filterNot(f => extra.exists(_._1 == f._1)) ++ extra ++
          jurors.zipWithIndex.map { case (id, i) => s"jurors[$i]" -> id.toString }): _*)
      .withCSRFToken
}
