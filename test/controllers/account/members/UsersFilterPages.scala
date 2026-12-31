package controllers
package account.members

import db.scalikejdbc.User
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.AppDbSpecBase
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.ContestJury

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Root's all-users page, its fixture and its menus as the page renders them ([[UsersFilterSpec]],
  * [[UsersFilterAllAccountsSpec]]).
  */
trait UsersFilterPages { this: AppDbSpecBase =>

  protected val WLM = "Wiki Loves Monuments"
  protected val WLE = "Wiki Loves Earth"
  protected val Page = "/admin/allUsers"

  /** What [[fixture]] made. `word` is in the name of each of its accounts and contest types (`Ann <word>`,
    * `Wiki Loves Earth <word>`), so that an example beside others reads its own; empty, the names and types as they
    * are.
    */
  protected case class Fixture(
      word: String,
      wlmUa2024: ContestJury,
      wlmUa2025: ContestJury,
      wleAm2025: ContestJury,
      wleIntl2025: ContestJury,
      wleAnimals2025: ContestJury,
      root: User
  ) {

    /** What the fixture appends to a name or a contest type: ` <word>`, or nothing. */
    val suffix: String = if (word.isEmpty) "" else s" $word"

    val wlm: String = WLM + suffix
    val wle: String = WLE + suffix

    /** A type as a link's `contestType` param spells it. */
    def param(kind: String): String = kind.replace(' ', '+')

    /** An account's name, with the fixture's word. */
    def named(name: String): String = name + suffix

    /** The names without the fixture's word (another example's keep theirs). */
    def short(names: Seq[String]): Seq[String] = names.map(_.stripSuffix(suffix))

    /** The fixture's own names among those listed, without its word, in their order. */
    def own(names: Seq[String]): Seq[String] =
      if (word.isEmpty) names else names.filter(_.endsWith(suffix)).map(_.stripSuffix(suffix))
  }

  /** A word of the example's own, for [[fixture]]. */
  protected def ownWord(): String = s"w${Unique.next()}"

  /** Accounts, in the order created (the page's order), each name with the fixture's word:
    *  - Root: root, no membership;
    *  - Ann: admin of WLM Ukraine 2024, juror of WLE Armenia 2025;
    *  - Bob: organizer of WLM Ukraine 2025;
    *  - Cat: juror of WLE International 2025;
    *  - Dan: juror of WLE "Ukraine, Animals" 2025 (a country text the tool doesn't know);
    *  - Eve: no membership;
    *  - Fay: "no role" in WLM Ukraine 2025 and board of WLE Armenia 2025 (inactive memberships);
    *  - Gus: admin of WLE International 2025, juror of WLM Ukraine 2025.
    */
  protected def fixture(word: String): Fixture = {
    val suffix = if (word.isEmpty) "" else s" $word"
    val (wlm, wle) = (WLM + suffix, WLE + suffix)
    val wlmUa2024 = TestData.insertContest(wlm, 2024, "Ukraine")
    val wlmUa2025 = TestData.insertContest(wlm, 2025, "Ukraine")
    val wleAm2025 = TestData.insertContest(wle, 2025, "Armenia")
    val wleIntl2025 = TestData.insertContest(wle, 2025, "International")
    val wleAnimals2025 = TestData.insertContest(wle, 2025, "Ukraine, Animals")
    val root = TestData.createAccount(
      User("Root" + suffix, Unique.email("root"), roles = Set(User.ROOT_ROLE), password = Some("hash")))
    def account(name: String, memberships: (ContestJury, String)*): User = {
      val u = TestData.createAccount(User(name + suffix, Unique.email(name.toLowerCase), password = Some("hash")))
      memberships.foreach { case (c, role) => TestData.addMembership(u.getId, c.getId, role) }
      u
    }
    account("Ann", wlmUa2024 -> "admin", wleAm2025 -> "jury")
    account("Bob", wlmUa2025 -> "organizer")
    account("Cat", wleIntl2025 -> "jury")
    account("Dan", wleAnimals2025 -> "jury")
    account("Eve")
    account("Fay", wlmUa2025 -> User.NO_ROLE, wleAm2025 -> User.BOARD_ROLE)
    account("Gus", wleIntl2025 -> "admin", wlmUa2025 -> "jury")
    Fixture(word, wlmUa2024, wlmUa2025, wleAm2025, wleIntl2025, wleAnimals2025, root)
  }

  protected val Everyone = Seq("Root", "Ann", "Bob", "Cat", "Dan", "Eve", "Fay", "Gus")

  protected def get(app: Application, viewer: Option[User], path: String): Future[Result] = {
    val base = FakeRequest(GET, path)
    route(app, viewer.fold(base)(u => base.withSession(Secured.UserName -> u.email)).withCSRFToken).get
  }

  protected def page(app: Application, viewer: User, path: String): Document = {
    val result = get(app, Some(viewer), path)
    status(result) aka path must_== OK
    Jsoup.parse(contentAsString(result))
  }

  /** The listed accounts' names, in order. */
  protected def names(doc: Document): Seq[String] =
    doc.select("div.table-responsive > table.table-striped > tbody > tr").asScala.toSeq
      .map(_.select("> td").get(1).text.trim)

  protected def listed(app: Application, f: Fixture, query: String): Seq[String] =
    names(page(app, f.root, Page + query))

  protected def toggle(doc: Document, menu: String): String = doc.select(s"#$menu > button").text.trim

  /** A menu's items: text (without its count) -> count, in order. */
  protected def items(doc: Document, menu: String): Seq[(String, Option[Int])] =
    doc.select(s"#$menu .dropdown-item").asScala.toSeq.map { a =>
      val count = Option(a.selectFirst(".wlx-menu-count")).map(_.text.trim.replaceAll("\\D", "").toInt)
      val text = Option(a.selectFirst("span:not(.wlx-menu-count)")).fold(a.text)(_.text).trim
      text -> count
    }

  protected def href(doc: Document, menu: String, item: String): String =
    doc.select(s"#$menu .dropdown-item").asScala.find { a =>
      Option(a.selectFirst("span:not(.wlx-menu-count)")).fold(a.text)(_.text).trim == item
    }.map(_.attr("href")).getOrElse(sys.error(s"no $item in $menu"))

  protected def active(doc: Document, menu: String): String =
    Option(doc.selectFirst(s"#$menu .dropdown-item.active[aria-current=page]"))
      .map(a => Option(a.selectFirst("span:not(.wlx-menu-count)")).fold(a.text)(_.text).trim).getOrElse("")

  protected val Menus = Seq("users-type-menu", "users-country-menu", "users-year-menu", "users-role-menu")
}
