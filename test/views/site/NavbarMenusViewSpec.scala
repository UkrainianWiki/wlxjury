package views
package site

import controllers.{CommentScope, GalleryView, ListOrder, RateDistribution, RoundList, VoteFilter}
import db.scalikejdbc.{Round, User}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.i18n.Messages
import play.api.test.FakeRequest
import play.twirl.api.Html
import testkit.{AppSpec, NavMenus}
import ua.org.wikimedia.wlx.jury.Criterion

import scala.jdk.CollectionConverters._

/** The navbar's Votes, Comments and Pages menus (navbar.scala.html) rendered from values, with no app and no database
  * (testing practices §1.5): each kind of viewer (a juror, an organizer, an admin, root, the board, auditor and staff
  * roles, a deactivated member, another contest's organizer, signed out) on a round's lists (their own, another
  * juror's, all the jurors' together), and the facts the menus read ([[views.NavbarFacts]]: whether the viewer sees
  * others' votes in the round, its jurors, whether the contest has a round, the monument's row). The expectations are
  * the rules written out here, not computed by the code: a juror's menus only ever open their own list (CLAUDE.md,
  * "Own votes"); the organisers' bar (another juror's votes, all of them) only for root and the contest's admins and
  * organizers (`User.canViewOrgInfo`) who see others' votes in the round; the Pages menu's items by role.
  *
  * The pages pass the navbar its values (`NavbarFacts.load` in main and mainAdmin, the controllers' lists and
  * counts): the page specs hold that wiring and every refusal (`NavbarMenusReadSpec`, `NavbarMenusSpec`, the
  * comments specs, `GalleryOrderSpec`).
  */
class NavbarMenusViewSpec extends AppSpec {

  private implicit val messages: Messages = LargeViewRenders.realMessages

  private val C = 5L
  private val binary = Round(Some(7), 1, Some("Yes or no"), C, rates = Round.binaryRound, active = true)
  private val rated = Round(Some(8), 2, Some("Stars"), C, rates = Round.ratesById(5), active = true)
  private val commentsOnly = Round(Some(9), 3, Some("Talk"), C, rates = Round.commentsOnlyRound, active = true)
  private val rounds = Seq(binary, rated)

  private def user(id: Long, roles: Set[String], contest: Option[Long] = Some(C)) =
    User(s"Person $id", s"person$id@example.org", Some(id), roles, contestId = contest)

  private val juror = user(11, Set(User.JURY_ROLE))
  private val organizer = user(12, Set("organizer"))
  private val admin = user(13, Set(User.ADMIN_ROLE))
  private val root = user(14, Set(User.ROOT_ROLE))
  private val board = user(15, Set(User.BOARD_ROLE))
  private val auditor = user(16, Set(User.AUDITOR_ROLE))
  private val staffRole = user(17, Set(User.STAFF_ROLE))
  private val inactive = user(18, Set(User.NO_ROLE))
  private val elsewhere = user(19, Set("organizer"), Some(6))
  private val OtherJuror = 21L
  private val otherJuror = user(OtherJuror, Set(User.JURY_ROLE))

  /** Root who is also a juror of the contest (a jury membership): the juror's bar and the organiser info both. */
  private val rootJuror = user(20, Set(User.ROOT_ROLE, User.JURY_ROLE))

  private val viewers = Seq(juror, organizer, admin, root, board, auditor, staffRole, inactive, elsewhere, rootJuror)

  /** 8 files: 4 unrated, 3 selected, 1 rejected. */
  private val counted = RateDistribution.ofChoices(
    Map(VoteFilter.All -> 8, VoteFilter.Unrated -> 4, VoteFilter.Rate(1) -> 3, VoteFilter.Rate(-1) -> 1),
    hasFiles = true)
  private val ratedCounts = RateDistribution.ofChoices(
    Map(VoteFilter.All -> 20, VoteFilter.Unrated -> 19, VoteFilter.Rated -> 1), hasFiles = true)

  /** What the organisers' bar reads: others' votes visible, the round's jurors. */
  private val staffFacts = NavbarFacts(othersVotesVisible = true, roundJurors = Seq(juror, otherJuror))

  private def render(
      viewer: User,
      list: Option[RoundList],
      rates: RateDistribution = counted,
      commented: Option[Int] = None,
      facts: NavbarFacts = NavbarFacts.Empty,
      title: PageTitle = "gallery",
      path: Option[String] = None,
      selected: Option[Round] = None,
      contestId: Option[Long] = Some(C),
      pageRounds: Seq[Round] = rounds,
      commentsBy: Html = Html(""),
      commentsByName: Option[String] = None,
      pagesInline: Boolean = false,
      pager: Html = Html("<li class=\"page-item\">1</li>")): Document = {
    implicit val request: FakeRequest[_] = FakeRequest("GET", path.orElse(list.map(_.pageUrl(1))).getOrElse("/"))
    val round = selected.orElse(list.map(_.round))
    Jsoup.parse(
      views.html.navbar(title, viewer, list.fold(0L)(_.asUserId), round, pageRounds, list, pager, contestId, rates,
        Html(""), Html(""), commented, commentsBy, commentsByName, pagesInline, facts = facts).body)
  }

  private def gallery(r: Round, asUserId: Long, query: String = "", region: String = "") =
    s"/gallery/round/${r.getId}/user/$asUserId${Option(region).filter(_.nonEmpty).fold("")(g => s"/region/$g")}/page/1$query"

  private def hrefs(doc: Document, menuId: String): Seq[String] =
    doc.select(s"#$menuId a[href]").asScala.toSeq.map(_.attr("href"))

  private val MenuIds = Seq("round-menu", "juror-menu", "votes-menu", "comments-menu", "pages-menu")

  private def menus(doc: Document): Set[String] = MenuIds.filter(id => doc.getElementById(id) != null).toSet

  "the navbar's menus by viewer" should {

    "show each viewer the menus of their role on their own list, another juror's and all the jurors' votes" in {
      // the rules: the juror's bar for a juror on their own list or all the votes (their own votes); the organisers'
      // bar for root and the contest's admins and organizers when they see others' votes in the round; nothing for
      // the others; the Pages menu for root and the contest's admins and organizers
      def mayViewOrgInfo(v: User) = v.roles(User.ROOT_ROLE) || v.contestId.contains(C) &&
        (v.roles(User.ADMIN_ROLE) || v.roles("organizer"))
      val cases = for {
        viewer <- viewers
        asUserId <- Seq(viewer.getId, OtherJuror, 0L)
        othersVisible <- Seq(true, false)
      } yield (viewer, asUserId, othersVisible)
      forall(cases) { case (viewer, asUserId, othersVisible) =>
        val list = RoundList(binary, asUserId, order = ListOrder.FileOrder)
        val doc = render(viewer, Some(list), commented = Some(2),
          facts = staffFacts.copy(othersVotesVisible = othersVisible))
        val jurorBar = viewer.roles(User.JURY_ROLE) && (asUserId == viewer.getId || asUserId == 0)
        val staffBar = !jurorBar && mayViewOrgInfo(viewer) && othersVisible
        val expected =
          (if (jurorBar) Set("round-menu", "votes-menu") ++ Option.when(asUserId == viewer.getId)("comments-menu")
           else Set.empty[String]) ++
            (if (staffBar) Set("round-menu", "juror-menu", "votes-menu", "comments-menu") else Set.empty[String]) ++
            Option.when(mayViewOrgInfo(viewer))("pages-menu")
        // a juror's Votes and Comments menus only open their own list; the organisers' open the list shown
        val foreign =
          if (jurorBar)
            (hrefs(doc, "votes-menu") ++ hrefs(doc, "comments-menu")).filterNot(_.contains(s"/user/${viewer.getId}/"))
          else if (staffBar)
            (hrefs(doc, "votes-menu") ++ hrefs(doc, "comments-menu")).filterNot(_.contains(s"/user/$asUserId/"))
          else Nil
        (menus(doc), foreign) aka s"${viewer.roles} on $asUserId, others' votes $othersVisible" must_==
          ((expected, Nil))
      }
    }

    "give root who judges the round the juror's bar on their own list and all the votes, never the organisers'" in {
      // a closed round: others' votes visible to them; still their own bar, its round menu, no juror menu
      val own = render(rootJuror, Some(RoundList(binary.copy(active = false), rootJuror.getId)), commented = Some(1),
        facts = staffFacts)
      val all = render(rootJuror, Some(RoundList(binary.copy(active = false), 0)), facts = staffFacts)
      (menus(own) === Set("round-menu", "votes-menu", "comments-menu", "pages-menu")) and
        (menus(all) === Set("round-menu", "votes-menu", "pages-menu")) and
        (own.select("nav").hasClass("wlx-nav-results") must beFalse) and
        forall(hrefs(own, "votes-menu") ++ hrefs(own, "comments-menu") ++ hrefs(all, "votes-menu"))(
          _ must contain("/user/20/"))
    }

    "list the round's jurors in the organisers' juror menu, all of them first" in {
      val doc = render(organizer, Some(RoundList(binary, OtherJuror)), facts = staffFacts)
      (NavMenus.items(doc, "juror-menu").map(i => (i.name, i.href, i.active)) === Seq(
        ("All jurors", Some(gallery(binary, 0, "?sort=rate")), false),
        ("Person 11", Some(gallery(binary, 11, "?sort=rate")), false),
        ("Person 21", Some(gallery(binary, OtherJuror, "?sort=rate")), true))) and
        (NavMenus.button(doc, "juror-menu") === Some("Person 21"))
    }

    "open another round on the shown juror's votes where they judge it, else all the jurors', the viewer's own where they judge it open" in {
      def toRated(facts: NavbarFacts) =
        hrefs(render(organizer, Some(RoundList(binary, OtherJuror)), facts = facts), "round-menu")
          .filter(_.startsWith("/gallery/round/8/"))
      (toRated(staffFacts.copy(jurorRounds = Set(8))) === Seq(gallery(rated, OtherJuror, "?sort=rate"))) and
        (toRated(staffFacts) === Seq(gallery(rated, 0, "?sort=rate"))) and
        (toRated(staffFacts.copy(ownVotesOnlyRounds = Set(8))) === Seq(gallery(rated, organizer.getId, "?sort=file")))
    }

    "give the organisers' bar no menus without others' votes visible in the round (the conflict-of-interest rule)" in {
      val doc = render(organizer, Some(RoundList(binary, 0)), facts = staffFacts.copy(othersVotesVisible = false))
      (menus(doc) === Set("pages-menu")) and (doc.select("nav").hasClass("wlx-nav-results") must beFalse)
    }

    "show nothing signed out" in {
      render(null, None, pager = Html("")).select("nav").size === 0
    }
  }

  // a round of one criterion (the own-gallery plan's §3.1): the criterion named in the bar beside the round's name,
  // its menu's or its text's, the next item of the bar; the fact is NavbarFacts.load's (NavbarFactsLoadSpec)
  "the round's criterion" should {
    val science = Criterion(1, "criterion.science", "Scientific value")
    def beside(doc: Document, roundItem: String) =
      Option(doc.selectFirst(roundItem)).map(_.nextElementSibling).map(_.select(".wlx-round-criterion").text)

    "be named beside the round's menu, in the organisers' bar and in a juror's of several rounds" in {
      val staff = render(organizer, Some(RoundList(rated, 0)), facts = staffFacts.copy(criterion = Some(science)))
      val own = render(juror, Some(RoundList(rated, juror.getId)), facts = NavbarFacts(criterion = Some(science)))
      (beside(staff, "#round-menu") must beSome("Rate: Scientific value")) and
        (beside(own, "#round-menu") must beSome("Rate: Scientific value")) and
        (staff.select(".wlx-round-criterion").size === 1) and (own.select(".wlx-round-criterion").size === 1)
    }

    "be named beside the round's name for a juror of one round, who has no round menu" in {
      val doc = render(juror, Some(RoundList(rated, juror.getId)), pageRounds = Seq(rated),
        facts = NavbarFacts(criterion = Some(science)))
      (menus(doc) must not(contain(beEqualTo("round-menu")))) and
        (doc.select("li.nav-item > span.navbar-text").asScala.map(_.text).take(2).toSeq ===
          Seq("Stars", "Rate: Scientific value"))
    }

    "not be named without the fact (NavbarFacts.criterion empty)" in {
      forall(Seq(
        render(organizer, Some(RoundList(rated, 0)), facts = staffFacts),
        render(juror, Some(RoundList(rated, juror.getId)), pageRounds = Seq(rated))))(
        _.select(".wlx-round-criterion").size === 0)
    }
  }

  "the Votes menu" should {

    "show a juror the choices of a yes/no round with their counts, the unrated on all files" in {
      val own = RoundList(binary, juror.getId, order = ListOrder.FileOrder)
      val doc = render(juror, Some(own))
      (NavMenus.votes(doc).map(i => (i.name, i.count, i.href, i.active)) === Seq(
        ("All", Some(8), Some(gallery(binary, 11, "?sort=file")), true),
        ("Unrated", Some(4), Some(gallery(binary, 11, "?filter=unrated&sort=file")), false),
        ("Selected", Some(3), Some(gallery(binary, 11, "?filter=selected&sort=file")), false),
        ("Rejected", Some(1), Some(gallery(binary, 11, "?filter=rejected&sort=file")), false))) and
        (NavMenus.button(doc, "votes-menu") === Some("Votes: All 8 · 4 unrated")) and
        (doc.selectFirst("#votes-menu > button").attr("title") === "Votes: All 8 · 4 unrated") and
        (doc.select("#votes-menu .dropdown-item.active").attr("aria-current") === "page") and
        // the icons: all the round's marks on All, each choice its own, hidden from screen readers
        (doc.select("#votes-menu > button > span[aria-hidden=true] > i").asScala.map(_.className).toList === List(
          "bi bi-circle wlx-vote-icon-unrated", "bi bi-check-lg wlx-vote-icon-selected",
          "bi bi-x-lg wlx-vote-icon-rejected")) and
        (doc.select("#votes-menu .dropdown-item").asScala.toList.map(
          _.select("> span[aria-hidden=true] > i").asScala.map(_.className).toList) === List(
          List("bi bi-circle wlx-vote-icon-unrated", "bi bi-check-lg wlx-vote-icon-selected",
            "bi bi-x-lg wlx-vote-icon-rejected"),
          List("bi bi-circle wlx-vote-icon-unrated"),
          List("bi bi-check-lg wlx-vote-icon-selected"),
          List("bi bi-x-lg wlx-vote-icon-rejected")))
    }

    "show the current choice on the button, tinted for the selected and rejected, without the unrated" in {
      forall(Seq(
        (VoteFilter.Unrated, "Votes: Unrated 4", ""),
        (VoteFilter.Rate(1), "Votes: Selected 3", "vote-selected"),
        (VoteFilter.Rate(-1), "Votes: Rejected 1", "vote-rejected"))) { case (filter, button, tint) =>
        val doc = render(juror, Some(RoundList(binary, juror.getId, filter = filter, order = ListOrder.FileOrder)))
        (NavMenus.button(doc, "votes-menu") === Some(button)) and
          (NavMenus.current(doc, "votes-menu").map(_.name) === Some(
            button.stripPrefix("Votes: ").takeWhile(_ != ' '))) and
          (if (tint.isEmpty) doc.select("#votes-menu.vote-selected, #votes-menu.vote-rejected").size === 0
           else doc.select(s"#votes-menu.$tint").size === 1)
      }
    }

    "offer a rated round's choices, its icons the circle and the star, a filter of the other kind as all files" in {
      val doc = render(juror, Some(RoundList(rated, juror.getId, order = ListOrder.FileOrder)), rates = ratedCounts)
      val other = render(juror,
        Some(RoundList(rated, juror.getId, filter = VoteFilter.Rate(1), order = ListOrder.FileOrder)),
        rates = ratedCounts)
      (NavMenus.votes(doc).map(i => (i.name, i.count)) ===
        Seq(("All", Some(20)), ("Unrated", Some(19)), ("Rated", Some(1)))) and
        (doc.select("#votes-menu > button > span").first.className ===
          "wlx-vote-icons wlx-vote-icons-rated wlx-lead-icon") and
        (NavMenus.current(other, "votes-menu").map(_.name) === Some("All"))
    }

    "keep the region, the comments filter, the monument and the order in each choice" in {
      val own = RoundList(binary, juror.getId, region = Some("14"), order = ListOrder.ByRate, comments = true,
        monument = Some("80-361-0001"))
      forall(hrefs(render(juror, Some(own)), "votes-menu")) { href =>
        (href must startWith(gallery(binary, 11, region = "14"))) and (href must contain("comments=1")) and
          (href must contain("monument=80-361-0001")) and (href must contain("sort=rate"))
      }
    }

    "stay in the file list from the file list" in {
      val own = RoundList(binary, juror.getId, view = GalleryView.FileList, order = ListOrder.FileOrder)
      (hrefs(render(juror, Some(own)), "votes-menu") must not(beEmpty)) and
        forall(hrefs(render(juror, Some(own)), "votes-menu"))(_ must startWith(s"/filelist/round/7/user/11/"))
    }

    "open a juror's own gallery from all the jurors' votes, their report from their report (own votes)" in {
      // a juror's bar on all the jurors' votes (asUserId 0): the choices open their own gallery; in their own comments
      // report, the report's choices
      val onAll = hrefs(render(juror, Some(RoundList(binary, 0)), commented = Some(1)), "votes-menu")
      val report = hrefs(
        render(juror, Some(RoundList(binary, juror.getId, view = GalleryView.Comments)),
          commented = Some(1)),
        "votes-menu")
      (onAll must not(beEmpty)) and forall(onAll)(_ must startWith(gallery(binary, 11))) and
        (report must not(beEmpty)) and forall(report)(_ must startWith("/comments/round/7/user/11/page/1"))
    }

    "not be shown in a comments-only round, nor to a juror without files there" in {
      val talk = render(juror, Some(RoundList(commentsOnly, juror.getId)), commented = Some(0))
      val none = render(juror, Some(RoundList(binary, juror.getId)), rates = RateDistribution.empty)
      (menus(talk) must not(contain(beEqualTo("votes-menu")))) and (menus(talk) must contain("comments-menu")) and
        (menus(none) must not(contain(beEqualTo("votes-menu"))))
    }

    "count one juror's votes for the organisers, not all the jurors' together" in {
      val one = render(organizer, Some(RoundList(binary, OtherJuror)), facts = staffFacts)
      val all = render(organizer, Some(RoundList(binary, 0)), rates = RateDistribution.empty, facts = staffFacts)
      (NavMenus.votes(one).map(_.count) === Seq(Some(8), Some(4), Some(3), Some(1))) and
        (NavMenus.button(one, "votes-menu") === Some("Votes: All 8 · 4 unrated")) and
        (one.select("#votes-menu > button .wlx-nav-suffix").text === "· 4 unrated") and
        (NavMenus.votes(all).map(_.count) === Seq(None, None, None, None)) and
        (NavMenus.button(all, "votes-menu") === Some("Votes: All")) and
        (one.select("nav").hasClass("wlx-nav-results") must beTrue)
    }
  }

  "the Comments menu" should {

    val own = RoundList(binary, juror.getId, order = ListOrder.FileOrder)

    "be off with the choice's number of commented files, each state a link keeping the Votes choice" in {
      val doc = render(juror, Some(own.withFilter(VoteFilter.Rate(1))), commented = Some(1))
      (NavMenus.button(doc, "comments-menu") === Some("Comments 1")) and
        (doc.selectFirst("#comments-menu > button").hasClass("active") must beFalse) and
        (NavMenus.comments(doc).map(i => (i.name, i.count, i.href, i.active)) === Seq(
          ("All files", None, Some(gallery(binary, 11, "?filter=selected&sort=file")), true),
          ("Only with comments", Some(1), Some(gallery(binary, 11, "?filter=selected&comments=1&sort=file")), false),
          ("Recent comments list", Some(1),
            Some(s"/comments/round/7/user/11/page/1?filter=selected&scope=contest&sort=latest-comment"), false)))
    }

    "be on with its number, its current item this page" in {
      val doc = render(juror, Some(own.withComments(true)), commented = Some(3))
      (NavMenus.button(doc, "comments-menu") === Some("With comments 3")) and
        (doc.selectFirst("#comments-menu > button").hasClass("active") must beTrue) and
        (NavMenus.current(doc, "comments-menu").map(i => (i.name, i.count)) === Some(
          ("Only with comments", Some(3)))) and
        (doc.select("#comments-menu a.active").attr("aria-current") === "page")
    }

    "grey out its items at 0, no number on the button" in {
      val doc = render(juror, Some(own), commented = Some(0))
      (NavMenus.button(doc, "comments-menu") === Some("Comments")) and
        (NavMenus.comments(doc).map(i => (i.name, i.count, i.href.isDefined, i.active, i.disabled)) === Seq(
          ("All files", None, true, true, false),
          ("Only with comments", Some(0), false, false, true),
          ("Recent comments list", Some(0), false, false, true))) and
        (doc.select("#comments-menu span.dropdown-item.disabled[aria-disabled=true]").size === 2)
    }

    "stay on at 0, its current item a link, the empty report greyed out" in {
      val doc = render(juror, Some(own.withComments(true)), commented = Some(0))
      (NavMenus.button(doc, "comments-menu") === Some("With comments 0")) and
        (NavMenus.comments(doc).map(i => (i.name, i.count, i.href.isDefined, i.active, i.disabled)) === Seq(
          ("All files", None, true, false, false),
          ("Only with comments", Some(0), true, true, false),
          ("Recent comments list", Some(0), false, false, true)))
    }

    "be the comments list in the report, its gallery with comments one choice away" in {
      val report = RoundList(binary, juror.getId, view = GalleryView.Comments, order = ListOrder.LatestComment,
        commentScope = CommentScope.AllRounds)
      val doc = render(juror, Some(report), commented = Some(2))
      (NavMenus.button(doc, "comments-menu") === Some("Comments list 2")) and
        (NavMenus.current(doc, "comments-menu").map(i => (i.name, i.count)) === Some(
          ("Recent comments list", Some(2)))) and
        (NavMenus.comments(doc).find(_.name == "Only with comments").flatMap(_.href) ===
          Some(gallery(binary, 11, "?comments=1&sort=file")))
    }

    "have no number on the button for all the jurors' votes, its items have" in {
      val doc = render(organizer, Some(RoundList(binary, 0, comments = true)), commented = Some(4), facts = staffFacts)
      (NavMenus.button(doc, "comments-menu") === Some("With comments")) and
        (NavMenus.current(doc, "comments-menu").flatMap(_.count) === Some(4))
    }

    "offer only the report while the round is not given out, to those who may open its Matching files" in {
      val review = binary.copy(distributing = true)
      val doc = render(admin, Some(RoundList(review, OtherJuror)), commented = Some(2), facts = staffFacts)
      NavMenus.comments(doc).map(_.name) === Seq("Recent comments list")
    }

    "add the organisers' comments by author, and the author it is filtered by on the button" in {
      val report = RoundList(binary, 0, view = GalleryView.Comments, order = ListOrder.LatestComment)
      val by = Html("""<li><a class="dropdown-item wlx-comments-by-item" href="/x">Everyone</a></li>""")
      val doc = render(organizer, Some(report), facts = staffFacts, commentsBy = by, commentsByName = Some("Person 11"))
      (NavMenus.commentsBy(doc).map(_.name) === Seq("Everyone")) and
        (NavMenus.button(doc, "comments-menu") === Some("Comments list · Person 11"))
    }

    "not be shown without the list's commented files, nor off a round's list" in {
      (menus(render(juror, Some(own))) must not(contain(beEqualTo("comments-menu")))) and
        (menus(render(organizer, None, selected = Some(binary), facts = staffFacts, commented = Some(1))) must
          not(contain(beEqualTo("comments-menu"))))
    }
  }

  "the Pages menu" should {

    def items(doc: Document) = NavMenus.items(doc, "pages-menu").map(i => i.href.getOrElse(""))

    "list the pages each role may open" in {
      val files = "/contest/5/files"
      val users = "/admin/users?contestId=5"
      val roundsPage = "/admin/rounds?contestId=5"
      val stat = "/roundstat?contestId=5"
      val expected = Map(
        juror -> Nil,
        organizer -> Seq(files, stat),
        admin -> Seq(files, users, roundsPage, stat),
        root -> Seq("/contests", files, users, roundsPage, stat),
        board -> Nil,
        auditor -> Nil,
        staffRole -> Nil,
        inactive -> Nil,
        elsewhere -> Nil,
        rootJuror -> Seq("/contests", files, users, roundsPage, stat))
      forall(viewers) { viewer =>
        items(render(viewer, None, path = Some("/somewhere"))) aka viewer.roles.mkString must_== expected(viewer)
      }
    }

    "list root's contests, all users and passwords outside a contest" in {
      items(render(root, None, contestId = None, pageRounds = Nil, path = Some("/x"))) ===
        Seq("/contests", "/admin/allUsers", "/admin/sign-in")
    }

    "open the round's statistics, else the current round's where the contest has a round" in {
      val onRound = render(organizer, Some(RoundList(binary, OtherJuror)), facts = staffFacts)
      val preview = render(organizer, None, title = PageTitle("statistics", round = Some(rated)), path = Some("/p"))
      def stat(doc: Document) = Option(doc.getElementById("menu-statistics")).map(_.attr("href"))
      (stat(onRound) === Some("/roundstat/7")) and
        (stat(preview) === Some("/roundstat/8")) and
        // a page without rounds: the current round's, if the contest has one (a fact)
        (stat(render(admin, None, pageRounds = Nil, facts = NavbarFacts(contestHasRound = true), path = Some("/p"))) ===
          Some("/roundstat?contestId=5")) and
        (stat(render(admin, None, pageRounds = Nil, path = Some("/p"))) === None) and
        // a juror: never
        (stat(render(juror, None, pageRounds = Nil, facts = NavbarFacts(contestHasRound = true), path = Some("/p"))) ===
          None)
    }

    "mark this page current, its name on the button, and be links too in a bar without filters" in {
      val users = render(admin, None, title = "users", path = Some("/admin/users"), pager = Html(""),
        pagesInline = true)
      val other = render(admin, None, title = "gallery", path = Some("/x"))
      (NavMenus.button(users, "pages-menu") === Some("Go to: Users")) and
        (users.select("#pages-menu a[aria-current=page]").asScala.map(_.id).toList === List("menu-users")) and
        (users.select(".wlx-nav-pages-inline > li.wlx-page-link > a.nav-link").asScala.map(_.id).toList ===
          List("page-contest-files", "page-users", "page-rounds", "page-statistics")) and
        (users.select(".wlx-nav-pages-inline > li.wlx-page-link > a.active[aria-current=page]").asScala.map(
          _.id).toList ===
          List("page-users")) and
        (NavMenus.button(other, "pages-menu") === Some("Go to: Gallery")) and
        (other.select("#pages-menu [aria-current]").size === 0) and
        (other.select(".wlx-nav-pages-inline").size === 0)
    }
  }

  "the monument chip" should {

    "link the monument's page only where a monument list has its row" in {
      val list = RoundList(binary, juror.getId, monument = Some("80-361-0001"))
      (render(juror, Some(list), facts = NavbarFacts(monumentListed = true)).select(
        "#monument-page-link").size === 1) and
        (render(juror, Some(list)).select("#monument-page-link").size === 0) and
        (render(juror, Some(list)).select("#monument-filter-remove").size === 1)
    }
  }
}
