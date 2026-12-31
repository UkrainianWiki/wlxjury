package controllers
package gallery

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.specs2.matcher.MustThrownMatchers
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import play.api.test.Helpers._
import testkit.AppRequests
import testkit.AppRequests.route
import testkit.TestData
import testkit.TestData._
import testkit.Unique
import ua.org.wikimedia.wlx.jury._

import scala.concurrent.Future

/** The contest, rounds, votes and accounts that [[NavbarMenusSpec]] and [[NavbarMenusReadSpec]] read,
  * and their page requests.
  */
private[gallery] object NavbarMenusPages extends TestDb with MustThrownMatchers {

  case class Fixture(
      contest: ContestJury,
      round: Round,
      commentsOnly: Round,
      viaRegia: Round,
      juror: User,
      quiet: User,
      organizer: User,
      orgJuror: User,
      admin: User,
      root: User
  )

  /** [[NavbarMenusReadSpec]]'s fixture: [[Fixture]], and a contest without rounds with its admin and
    * organizer.
    */
  case class WithEmptyContest(base: Fixture, empty: ContestJury, emptyAdmin: User, emptyOrg: User)

  /** A yes/no round with the juror on eight files 1-8 (in page id order): 1-4 in region 12 (selected, unrated, rejected,
    * unrated), 5-8 in region 14 (selected, selected, unrated, unrated); comments on 1 and 6. A
    * second juror on files 2 and 3 (no comments); an organizer without files, and one with two
    * unrated files of their own in the round. A comments-only round and a yes/no round of
    * sub-regions (Via Regia) with the juror on the same files and votes.
    */
  def build(): Fixture = {
    val a = createContest()
    val r = createRound(a, 1, "Round 1")
    val commentsOnly = createRound(a, 2, "Round 2", Round.commentsOnlyRound)
    val viaRegia = createRound(a, 3, "Round 3", specialNomination = Some("Віа Регіа"))
    def user(name: String, role: String) = createUser(name, role, a.id)
    val juror = user("Juror", "jury")
    val quiet = user("Quiet Juror", "jury")
    val organizer = user("Org", "organizer")
    val orgJuror = user("Org Juror", "organizer")
    val images = newFiles(8)(n => s"${if (n <= 4) 12 else 14}-345-$n")
    val rates = Seq(1, 0, -1, 0, 1, 1, 0, 0)
    for (rnd <- Seq(r, commentsOnly, viaRegia)) {
      addJurors(rnd, juror)
      saveVotes(votes(rnd, juror, images, (if (rnd == commentsOnly) Seq.fill(8)(0) else rates): _*))
    }
    addJurors(r, quiet)
    saveVotes(Seq(Vote(images(1), quiet, r, 0), Vote(images(2), quiet, r, 1),
      Vote(images(0), orgJuror, r, 0), Vote(images(1), orgJuror, r, 0)))
    addComment(juror, r, images(0).pageId, "a comment", "2026-11-12T14:05:00+02:00")
    addComment(organizer, r, images(5).pageId, "a comment", "2026-11-12T14:05:00+02:00")
    val admin = user("Admin", "admin")
    val root = TestData.createAccount(User("Root", Unique.email("root"), None, Set(User.ROOT_ROLE)))
    Fixture(a, r, commentsOnly, viaRegia, juror, quiet, organizer, orgJuror, admin, root)
  }

  def get(app: Application, viewer: User, path: String, headers: (String, String)*)(
      implicit requests: AppRequests): Future[Result] =
    route(app,
      FakeRequest(GET, path).withSession(Secured.UserName -> viewer.email).withHeaders(headers: _*)
        .withCSRFToken)
      .get

  def page(app: Application, viewer: User, path: String, headers: (String, String)*)(
      implicit requests: AppRequests): Document = {
    val result = get(app, viewer, path, headers: _*)
    status(result) aka path must_== OK
    Jsoup.parse(contentAsString(result))
  }

  def gallery(r: Round, asUserId: Long, region: String = "all", query: String = "") =
    (if (region == "all") s"/gallery/round/${r.getId}/user/$asUserId/page/1"
     else s"/gallery/round/${r.getId}/user/$asUserId/region/$region/page/1") + query
}
