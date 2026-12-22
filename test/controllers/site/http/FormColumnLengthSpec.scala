package controllers
package site.http

import db.scalikejdbc.{ContestJuryJdbc, SharedTestDb, User}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc.{scalikejdbcSQLInterpolationImplicitDef, sqls}
import testkit.Fixtures.adminContest
import testkit.SignIn.sessionFor
import testkit.{AccountTestSupport, AppDbSpec, LogCapture, SerialGroup, Unique}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A form's text longer than the VARCHAR column it is saved to (controllers.ColumnLength): refused at its field in the
  * page's language, what was typed kept, nothing written, never the database's "Data too long" (a 500); a text of
  * exactly the column's length, in characters (an emoji is one), saved; the input's `maxlength` the column's length.
  * The add-contest form, the account form and the setup form; the round form's name is RoundFormRefusalSpec's.
  */
class FormColumnLengthSpec extends AppDbSpec with AccountTestSupport with SerialGroup {
  override protected def serialReason: String =
    "builds and stops a Play app of its own and empties the tables inside an example or a fixture"

  /** A camera emoji (U+1F4F7): one character of a utf8mb4 column, two UTF-16 units, four bytes. */
  private val Emoji = "\uD83D\uDCF7"

  private def post(app: Application, path: String, user: Option[User], contestId: Option[Long],
      body: (String, String)*): Future[Result] =
    route(app,
      FakeRequest(POST, path).withSession(user.toSeq.flatMap(sessionFor(_, contestId)): _*)
        .withFormUrlEncodedBody(body: _*).withCSRFToken)
      .get

  private def page(app: Application, path: String, user: User, contestId: Option[Long]): Document = {
    val result = route(app, FakeRequest(GET, path).withSession(sessionFor(user, contestId): _*).withCSRFToken).get
    status(result) aka path must_== OK
    Jsoup.parse(contentAsString(result))
  }

  /** The field `id` refused for its length: marked, Play's reason in English, the text as typed kept. */
  private def refusedAt(result: Future[Result], id: String, typed: String, limit: Int) = {
    val doc = Jsoup.parse(contentAsString(result))
    (status(result) === BAD_REQUEST) and (doc.select(s"input#$id.is-invalid").size === 1) and
      (doc.select(s"input#$id").attr("value") === typed) and
      (doc.select(s"#${id}_field .invalid-feedback").text === s"Maximum length is $limit")
  }

  private def maxlength(doc: Document, id: String): Seq[String] =
    doc.select(s"input#$id").eachAttr("maxlength").asScala.toSeq

  "the add-contest form" should {

    /** The form, its name `named` unless `fields` set one: the example's own, as other examples' contests stay
      * (testing practices §2.1a).
      */
    def contest(named: String, fields: (String, String)*): Seq[(String, String)] = {
      val base = Seq("name" -> named, "country" -> "Ukraine", "year" -> "2026", "useGreeting" -> "true")
      base.filterNot(f => fields.exists(_._1 == f._1)) ++ fields
    }

    /** The contests named `name`, or with a name that starts as one of `typed` does (a refused value, perhaps cut). */
    def contestsNamed(name: String, typed: String*): Seq[String] = {
      val matches = sqls"name = $name" +: typed.map(t => sqls"name LIKE ${t.take(20) + "%"}")
      sql"SELECT name FROM contest_jury WHERE ${sqls.joinWithOr(matches: _*)}".map(_.string(1)).list()
    }

    "refuse a name, a country, an id template or a campaign longer than its column at the field, writing nothing" in {
      testDbApp { implicit app =>
        val root = account(Unique.email("root"), None, "root", root = true)
        val named = Unique.name("Wiki Loves Earth")
        def tooLong(field: String, limit: Int) = {
          val typed = "x" * (limit + 1)
          val result = post(app, "/contests/save", Some(root), None, contest(named, field -> typed): _*)
          (field, status(result), field == "campaign" || refusedAt(result, field, typed, limit).isSuccess)
        }
        val refused = Seq("name" -> ContestJuryJdbc.NameMaxLength, "country" -> ContestJuryJdbc.CountryMaxLength,
          "monumentIdTemplate" -> ContestJuryJdbc.MonumentIdTemplateMaxLength,
          "campaign" -> ContestJuryJdbc.CampaignMaxLength)
          .map { case (field, limit) => tooLong(field, limit) }
        (refused === refused.map { case (field, _, _) => (field, BAD_REQUEST, true) }) and
          (refusedAt(post(app, "/contests/save", Some(root), None, contest(named, "name" -> "N" * 600): _*), "name",
            "N" * 600, ContestJuryJdbc.NameMaxLength)) and
          (contestsNamed(named, "x" * 30, "N" * 30) must beEmpty)
      }
    }

    "save a name and a country of exactly the column's length in emoji, and give the inputs their columns' lengths" in {
      testDbApp { implicit app =>
        val root = account(Unique.email("root"), None, "root", root = true)
        val name = Emoji * ContestJuryJdbc.NameMaxLength
        // the name can't take a suffix (it fills the column): other specs' contests of it stay, so one more
        val before = contestsNamed(name).size
        val saved = post(app, "/contests/save", Some(root), None,
          contest(name, "country" -> Emoji * ContestJuryJdbc.CountryMaxLength): _*)
        val doc = page(app, "/contests", root, None)
        (status(saved) === SEE_OTHER) and (contestsNamed(name) === Seq.fill(before + 1)(name)) and
          (maxlength(doc, "name") === Seq(ContestJuryJdbc.NameMaxLength.toString)) and
          (maxlength(doc, "country") === Seq(ContestJuryJdbc.CountryMaxLength.toString)) and
          (maxlength(doc, "monumentIdTemplate") === Seq(ContestJuryJdbc.MonumentIdTemplateMaxLength.toString))
      }
    }
  }

  "the account form" should {

    /** An email of `length` characters. */
    def email(length: Int) = "a" * (length - "@example.com".length) + "@example.com"

    "refuse a new account's name or email longer than its column at the field, adding no account" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        def add(fullname: String, mail: String) = post(app, "/users/save", Some(admin), Some(contestId), "id" -> "0",
          "contest" -> contestId.toString, "fullname" -> fullname, "email" -> mail, "roles" -> "jury")
        val longName = "N" * (User.FullnameMaxLength + 1)
        val longEmail = email(User.EmailMaxLength + 1)
        val person = Unique.email("person")
        (refusedAt(add(longName, person), "fullname", longName, User.FullnameMaxLength)) and
          (refusedAt(add("Person", longEmail), "email", longEmail, User.EmailMaxLength)) and
          // no account at either address, perhaps cut: other examples' accounts stay (testing practices §2.1a)
          (sql"SELECT email FROM users WHERE email LIKE ${person.takeWhile(_ != '@') + "%"} OR email LIKE ${longEmail.take(40) + "%"}"
            .map(_.string(1)).list() must beEmpty)
      }
    }

    "refuse an edit's name longer than its column, the account as stored; save one of exactly its length in emoji" in {
      testDbApp { implicit app =>
        val ac = adminContest()
        val (admin, contestId) = (ac.admin, ac.contest.getId)
        val juror = account(Unique.email("juror"), Some(contestId), "jury")
        def edit(fullname: String) = post(app, "/users/save", Some(admin), Some(contestId), "id" -> juror.getId.toString,
          "contest" -> contestId.toString, "fullname" -> fullname, "email" -> juror.email, "emailWas" -> juror.email,
          "roles" -> "jury")
        val longName = "N" * 600
        val refused = edit(longName)
        val refusedCheck = refusedAt(refused, "fullname", longName, User.FullnameMaxLength)
        val nameAfterRefusal = User.findById(juror.getId).map(_.fullname)
        val exact = Emoji * User.FullnameMaxLength
        val saved = status(edit(exact))
        val doc = page(app, s"/users/edit/${juror.getId}?contestId=$contestId", admin, Some(contestId))
        refusedCheck and (nameAfterRefusal must beSome(juror.fullname)) and (saved === SEE_OTHER) and
          (User.findById(juror.getId).map(_.fullname) must beSome(exact)) and
          (maxlength(doc, "fullname") === Seq(User.FullnameMaxLength.toString)) and
          (maxlength(doc, "email") === Seq(User.EmailMaxLength.toString))
      }
    }
  }

  "the users import" should {

    "list a line whose name or email is longer than its column, without a reference, add the other lines, and log " +
      "nothing at ERROR" in {
        testDbApp { implicit app =>
          val ac = adminContest()
          val (admin, contestId) = (ac.admin, ac.contest.getId)
          val longName = "N" * (User.FullnameMaxLength + 1)
          // refused, never written
          val longEmail = "a" * (User.EmailMaxLength + 1 - "@example.com".length) + "@example.com"
          val (first, named, last) = (Unique.email("first"), Unique.email("named"), Unique.email("last"))
          val lines = Seq(first, s"$longName <$named>", longEmail, last)
          val (imported, errors) = LogCapture.everyThread.errors {
            val r = post(app, s"/admin/importusers?contestId=$contestId", Some(admin), Some(contestId),
              "sendInvitation" -> "false",
              "userstoimport" -> lines.mkString("\n"), "role" -> "jury")
            status(r)
            r
          }
          val page = contentAsString(route(app,
            FakeRequest(GET, s"/admin/importusers?contestId=$contestId")
              .withSession(sessionFor(admin, Some(contestId)): _*).withFlash(
                flash(imported).data.toSeq: _*).withCSRFToken)
            .get)
          val problems = Jsoup.parse(page).select("#import-problems li").eachText.asScala.toSeq
          (status(imported) === SEE_OTHER) and
            (problems === Seq(
              s"Line 2: $named: the name is longer than ${User.FullnameMaxLength} characters.",
              s"Line 3: $longEmail: the email address is longer than ${User.EmailMaxLength} characters.")) and
            (page must not(contain("reference"))) and
            (Seq(first, last).map(User.findByEmail(_).size) === Seq(1, 1)) and
            (Seq(named, longEmail).map(User.findByEmail(_).size) === Seq(0, 0)) and
            (errors must beEmpty)
        }
      }
  }

  "the setup form" should {
    implicit val config: Map[String, String] = Map("wlxjury.setup.token" -> "s" * 40)

    "refuse an email longer than its column at the field, creating no account; the input its column's length" in {
      testDbApp { implicit app =>
        SharedTestDb.truncateAll() // a per-test app's database is not truncated
        val longEmail = "a" * User.EmailMaxLength + "@example.com"
        val refused = route(app,
          FakeRequest(POST, "/setup").withFormUrlEncodedBody("token" -> "s" * 40,
            "login" -> longEmail, "password" -> "root-password", "repeat.password" -> "root-password").withCSRFToken)
          .get
        val form = Jsoup.parse(contentAsString(route(app, FakeRequest(GET, "/setup").withCSRFToken).get))
        refusedAt(refused, "login", longEmail, User.EmailMaxLength) and (User.count() === 0L) and
          (maxlength(form, "login") === Seq(User.EmailMaxLength.toString))
      }
    }
  }
}
