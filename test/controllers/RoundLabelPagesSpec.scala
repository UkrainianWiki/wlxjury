package controllers

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** How the round pages name a round (`views.RoundLabel`, the maintainer, 2026-12-02): "Round 3" for a round with no
  * name, "Round “Final”" for a named one, the same in the heading and in every text of the page; never its number
  * after the word "round" for a named round, never its name in parentheses after its number. The four tabs (File
  * rules, Matching files, Jurors and voting, Statistics) of a round in every phase, as its contest's admin and as
  * root, who see the most of a page's refusals and notes.
  */
class RoundLabelPagesSpec extends PlaySpecification with PlayTestDb with RoundPhaseFixtures {

  sequential

  private val Name = "Finale"

  private def signed[A](request: FakeRequest[A], user: User): FakeRequest[A] =
    request.withSession(Secured.UserName -> user.email)

  private def get(app: Application, user: User, path: String): Future[Result] =
    route(app, signed(FakeRequest(GET, path), user).withCSRFToken).get

  private def tabs(r: Round): Seq[String] = Seq(
    routes.RoundController.rules(r.getId).url,
    routes.RoundReviewController.files(r.getId).url,
    routes.RoundReviewController.jurors(r.getId).url,
    routes.RoundController.roundStat(r.getId).url)

  /** The page's words a person reads or hears: its text, and its titles and accessible names. Not a job's title
    * (`.job-status-label`): the job handlers' titles are English texts of their own, naming the round by its id, an
    * open point of their own (not message keys yet).
    */
  private def words(d: Document): String = {
    val body = d.body.clone()
    body.select(".job-status-label").remove()
    (Seq(body.text) ++ body.select("[title], [aria-label]").asScala.flatMap(e => Seq(e.attr("title"), e.attr("aria-label"))))
      .mkString(" ‖ ")
  }

  /** "round 3", "Round 3", "rounds 3": a round named by its number after the word. */
  private val ByNumber = """(?iu)\brounds?\s+\d+\b""".r

  /** What reads so and names no round by its number: Matching files' tab "In the round" and its count. */
  private val Accepted = Seq("""In the round \d+$""").map(_.r)

  private def named(c: PhaseContest, name: Option[String]): Unit = DB.autoCommit { implicit s =>
    sql"UPDATE round SET name = $name WHERE contest_id = ${c.id}".update()
  }

  /** The round at hand named [[Name]], every other round of its contest [[Other]]: a text that names a round by
    * another's label is caught where it says what the page's round is or does.
    */
  private def namedAtHand(c: PhaseContest, round: Round): Unit = DB.autoCommit { implicit s =>
    sql"UPDATE round SET name = $Other WHERE contest_id = ${c.id}".update()
    sql"UPDATE round SET name = $Name WHERE id = ${round.getId}".update()
  }

  private val Other = "Semis"

  /** Each occurrence of `name` not right after the opening quote: the name said bare, or in parentheses. */
  private def unquoted(text: String, name: String): Seq[String] =
    s"(?<!“)${java.util.regex.Pattern.quote(name)}".r.findAllMatchIn(text)
      .map(m => text.substring((m.start - 40).max(0), (m.end + 5).min(text.length))).toSeq

  /** The page's own sentences about its round: its notices, alerts, and a refused action's reason in its place. */
  private val OwnTexts = ".alert, [role=status], [role=alert], .wlx-rules-reason, [id$=-refused], [id$=-locked], [id$=-notice]"

  "the round pages" should {

    "name a named round by its name in quotes on every tab, in every phase, never by its number" in {
      testDbApp { app =>
        val c = phaseContest()
        val rounds = Phase.all.map(p => p -> roundIn(c, p))
        def hits(d: Document): Seq[String] = {
          val text = words(d)
          // the bar's and the tabs' menus and a select's options list rounds by their names (r.description): items, not running text
          val running = { val b = d.clone(); b.select("nav, select").remove(); words(b) }
          val own = d.select(OwnTexts).asScala.map(_.text).mkString(" ‖ ")
          ByNumber.findAllMatchIn(text).map(m => text.substring((m.start - 40).max(0), m.end))
            .filterNot(h => Accepted.exists(_.findFirstIn(h).isDefined)).toSeq ++
            (unquoted(running, Name) ++ unquoted(running, Other)).map("unquoted: " + _) ++
            Option.when(own.contains(s"“$Other”"))("another round's label: " + own) ++
            Option.when(!d.select("h1").text.contains(s"“$Name”"))("h1: " + d.select("h1").text)
        }
        // one round at a time named Name, the others Other: its pages read before the next is named; a tab that
        // doesn't render is a hit, not left out (review of #373)
        val found = rounds.flatMap { case (phase, round) =>
          namedAtHand(c, round)
          for {
            user   <- Seq(c.admin, c.root)
            path   <- tabs(round)
            result = get(app, user, path)
            hit    <- if (status(result) != OK) Seq(s"status ${status(result)}") else hits(Jsoup.parse(contentAsString(result)))
          } yield s"${phase.id} ${user.email} $path: $hit"
        }
        found must beEmpty
      }
    }

    "name a round with no name by its number, as Round N, in its heading" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        named(c, None)
        foreach(tabs(round)) { path =>
          val result = get(app, c.admin, path)
          (status(result) aka path must_== OK) and
            (Jsoup.parse(contentAsString(result)).select("h1").text aka path must_== s"Round ${round.number}")
        }
      }
    }
  }
}
