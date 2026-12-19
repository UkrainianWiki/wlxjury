package controllers
package round.files.list

import db.scalikejdbc.{Round, User}
import org.intracer.wmua.BinaryOrder
import org.specs2.mutable.Specification
import play.api.test.FakeRequest
import play.api.test.Helpers.GET
import scalikejdbc.{DBSession, NoSession}

/** A round's list's URLs ([[RoundList.pageUrl]], [[RoundList.atUrl]], [[RoundList.largeUrl]], [[RoundList.voteUrl]],
  * [[RoundList.voteQuery]], [[RoundList.regionsUrl]], [[RoundList.countriesUrl]], [[RoundList.commentUrl]]) as values,
  * without the app or the database: each leads to its page by the reverse route, for every view, viewer and region;
  * each carries the whole list (its filter, the comments toggle, the comments report's scope and filter by author,
  * the monument, the author and the order), which the page reads back as it was ([[RoundList.of]], as the organisers'
  * request), and nothing else; the defaults, and the report's parameters out of the report, are left out.
  *
  * [[RoundListSpec]]'s "a list's URLs" states a few URLs by hand; this spec goes over every shape.
  *
  * That the pages build their links from their own list is the page specs' check, one per call site: the comments
  * report's ([[controllers.gallery.comments.CommentsReportSpec]], [[controllers.gallery.comments.CommentsByPersonSpec]],
  * [[controllers.gallery.comments.JurorCommentsReportSpec]]), the large view's and the comment and vote redirects
  * ([[controllers.gallery.comments.CommentsFilterSpec]]). What a request reads for a juror, and the lists' files, are
  * the database specs' ([[controllers.gallery.comments.CommentsReportDbSpec]],
  * [[controllers.gallery.comments.CommentsByPersonDbSpec]], [[controllers.gallery.comments.CommentsFilterDbSpec]]).
  */
class RoundListUrlsUnitSpec extends Specification {

  // the lists are built, never read: a read fails
  private implicit val noReads: DBSession = NoSession

  private val ContestId = 3L
  private val R = 7L
  private val round = Round(Some(R), 2, Some("Round 2"), ContestId, rates = Round.binaryRound, active = true)

  private def user(name: String, id: Long, role: String) =
    User(name, s"${name.toLowerCase.replace(' ', '-')}@example.org", id = Some(id), roles = Set(role),
      contestId = Some(ContestId))

  private val organizer = user("Org", 21, "organizer")
  private val juror1 = user("Juror 1", 11, User.JURY_ROLE)
  private val juror2 = user("Juror 2", 12, User.JURY_ROLE)

  /** Values that need encoding in a query: reserved characters, a space, a percent sign and a non-ASCII letter. */
  private val EncodedMonument = "07-101 & co/ü #1+2=3%"
  private val EncodedAuthor = "Ivan & Petro = ü/#?%"

  /** The parameters a list's URL may carry, beside its page's route's own. */
  private val ListParams = Set("filter", RoundList.CommentsParam, RoundList.ScopeParam, RoundList.CommenterParam,
    RoundList.MonumentParam, RoundList.AuthorParam, RoundList.CountryParam, "sort", "module")

  private def request(url: String) = FakeRequest(GET, url)
  private def path(url: String): String = url.takeWhile(c => c != '?' && c != '#')
  private def query(url: String): Map[String, Seq[String]] = request(url.takeWhile(_ != '#')).queryString

  /** Every URL builder of the list, by name. */
  private def urls(l: RoundList): Seq[(String, String)] = Seq(
    "pageUrl" -> l.pageUrl(2),
    "atUrl" -> l.atUrl(1),
    "largeUrl" -> l.largeUrl(1),
    "voteUrl" -> l.voteUrl(1, 1),
    "regionsUrl" -> l.regionsUrl,
    "countriesUrl" -> l.countriesUrl,
    "commentUrl" -> l.commentUrl(1)
  )

  /** The page each builder of `l` leads to, by its reverse route. */
  private def routeOf(name: String, l: RoundList): String = {
    val (u, region) = (l.asUserId, l.region.getOrElse("all"))
    name match {
      case "pageUrl" =>
        (l.view match {
          case GalleryView.Gallery     => routes.GalleryController.list(u, 2, region, R)
          case GalleryView.ByRate      => routes.GalleryController.byRate(u, 2, region, R)
          case GalleryView.FileList    => routes.GalleryController.fileList(u, 2, region, R)
          case GalleryView.Csv         => routes.GalleryController.query("csv", Some(u), 2, region, R)
          case GalleryView.Comments    => routes.GalleryController.comments(u, 2, region, R)
          case GalleryView.CommentsCsv => routes.GalleryController.commentsCsv(u, region, R)
        }).url
      case "atUrl" =>
        (l.view match {
          case GalleryView.ByRate                             => routes.GalleryController.byRateAt(u, 1, region, R)
          case GalleryView.Comments | GalleryView.CommentsCsv => routes.GalleryController.commentsAt(u, 1, region, R)
          case _                                              => routes.GalleryController.listAtId(u, 1, region, R)
        }).url
      case "largeUrl"     => routes.LargeViewController.large(u, 1, region, R).url
      case "voteUrl"      => routes.LargeViewController.rateByPageId(R, 1, 1, region).url
      case "regionsUrl"   => routes.GalleryController.regions(u, region, R).url
      case "countriesUrl" => routes.GalleryController.countries(u, region, R).url
      case "commentUrl"   => routes.ImageDiscussionController.addComment(1, region, Some(R), None, Some(u)).url
    }
  }

  /** The builders whose page goes back to the list in its view by `module` (the large view, a vote, a comment, the
    * region and country menus); the others are in their view's own path.
    */
  private val ByModule = Set("largeUrl", "voteUrl", "regionsUrl", "countriesUrl", "commentUrl")

  /** What is wrong with `url`, `name`'s URL of `l`, if anything: its page, its route's parameters, its fragment and
    * the parameters beside them.
    */
  private def problems(name: String, url: String, l: RoundList): Seq[String] = {
    val route = routeOf(name, l)
    val own = query(url) -- query(route).keySet
    Seq(
      Option.when(path(url) != path(route))(s"$name: $url is not on $route"),
      Option.when(query(route).exists { case (k, v) => !query(url).get(k).contains(v) })(
        s"$name: $url lost a parameter of $route"),
      Option.when(!own.keySet.subsetOf(ListParams))(s"$name: $url carries more than the list"),
      Option.when((name == "atUrl") != url.endsWith(RoundList.fileFragment(1)))(s"$name: $url's fragment"),
      Option.when(name != "atUrl" && url.contains('#'))(s"$name: $url has a fragment"),
      Option.when(ByModule(name) && own.get("module") != Option.when(l.view != GalleryView.Gallery)(Seq(l.view.name)))(
        s"$name: $url's module is not ${l.view.name}"),
      Option.when(!ByModule(name) && own.contains("module"))(s"$name: $url names a module")
    ).flatten
  }

  /** The list the organisers' request of `url` reads, on the page of `l`'s view, viewer and region. */
  private def readBack(url: String, l: RoundList): RoundList =
    RoundList.of(round, organizer, l.asUserId, l.region.getOrElse("all"), l.view)(request(url.takeWhile(_ != '#')),
      noReads)

  /** Lists of every view, viewer and region, with each of the list's parameters and orders the request keeps. */
  private val lists: Seq[RoundList] = for {
    view <- GalleryView.all
    asUserId <- Seq(0L, juror1.getId)
    region <- Seq(None, Some("80"))
    filter <- Seq(VoteFilter.All, VoteFilter.Rate(1))
    comments <- Seq(false, true)
    scope <- if (view.comments) CommentScope.all else Seq(CommentScope.ThisRound)
    commenter <- if (view.comments) Seq(None, Some(juror2.getId)) else Seq(None)
    (monument, author) <- Seq(None -> None, Some(EncodedMonument) -> Some(EncodedAuthor))
    order <-
      if (view.comments) Seq(ListOrder.LatestComment, ListOrder.FileOrder)
      // all the jurors' votes on a yes/no round in a binary order; a juror's in any of theirs
      else if (asUserId == 0) ListOrder.FileOrder +: BinaryOrder.all.map(ListOrder.Binary)
      else Seq(ListOrder.FileOrder, ListOrder.ByRate, ListOrder.LatestVote, ListOrder.OldestVote)
  } yield RoundList(round, asUserId, region, filter, order, view, comments, scope, commenter).withMonument(monument)
    .withAuthor(author)

  "a round's list's URLs" should {

    "lead each to its page by the reverse route, for every view, viewer and region, and carry nothing else" in {
      val seen = for (l <- lists; (name, url) <- urls(l)) yield problems(name, url, l)
      (lists.map(_.view).distinct must haveSize(GalleryView.all.size)) and (seen.flatten.distinct.take(5) === Nil)
    }

    "carry the whole list, which the page reads back as it was" in {
      val seen = for {
        l <- lists
        (name, url) <- urls(l) :+ ("voteQuery" -> ("/x" + l.voteQuery()))
        read = readBack(url, l)
      } yield Option.when(read != l)(s"$name: $url reads back $read, not $l")
      (lists.size must be_>(1000)) and (seen.flatten.take(3) === Nil)
    }

    "leave out the defaults: all files, the toggle off, this round's scope, no filter by author, monument or author" in {
      forall(urls(RoundList(round, 0, order = ListOrder.FileOrder))) { case (name, url) =>
        (name, query(url) -- query(routeOf(name, RoundList(round, 0))).keySet - "module") ===
          ((name, Map("sort" -> Seq("file"))))
      }
    }

    "carry a country for its staff's country menu" in {
      val l = RoundList(round, 0, order = ListOrder.FileOrder).withCountry(Some("Côte d'Ivoire"))
      forall(urls(l)) { case (name, url) =>
        (name, query(url).get(RoundList.CountryParam)) ===
          ((name, Some(Seq("Côte d'Ivoire"))))
      }
    }
  }

  "the comments report's URLs" should {

    "keep its scope, order and view" in {
      val l = RoundList(round, 0, filter = VoteFilter.Rate(1), order = ListOrder.LatestComment,
        view = GalleryView.Comments, commentScope = CommentScope.AllRounds)
      l.pageUrl(2) must startWith(s"/comments/round/$R/user/0/page/2?")
      forall(Seq(l.pageUrl(2), l.largeUrl(1), l.atUrl(1), l.regionsUrl, l.commentUrl(1),
        l.withView(GalleryView.CommentsCsv).pageUrl(1))) { url =>
        url must contain("scope=contest")
        url must contain("sort=latest-comment")
        url must contain("filter=selected")
      }
      l.largeUrl(1) must contain("module=comments")
      l.atUrl(1) must startWith(s"/comments/round/$R/user/0/region/all/pageid/1?")
      l.withView(GalleryView.CommentsCsv).pageUrl(1) must startWith(s"/comments/round/$R/user/0/region/all/csv?")
      // this round's scope is the default, not in the URL; nor the comments toggle, which the report doesn't need
      val report = RoundList(round, 0, order = ListOrder.FileOrder, view = GalleryView.Comments)
      report.pageUrl(1) must not(contain("scope="))
      report.pageUrl(1) must not(contain("comments="))
      // out of the report: no scope, and by rate instead of by the latest comment
      val gallery = l.withView(GalleryView.ByRate)
      (gallery.pageUrl(1) must not(contain("scope="))) and (gallery.order === ListOrder.ByRate)
      gallery.query.commentsIn must beNone
    }
  }

  "the comments report's filter by author's URLs" should {

    "be kept by every link of the list, in the report only" in {
      val l = RoundList(round, 0, filter = VoteFilter.Rate(1), order = ListOrder.LatestComment,
        view = GalleryView.Comments, commentScope = CommentScope.AllRounds, commenter = Some(juror1.getId))
      forall(Seq(l.pageUrl(2), l.largeUrl(1), l.atUrl(1), l.regionsUrl, l.commentUrl(1), l.voteQuery(),
        l.withView(GalleryView.CommentsCsv).pageUrl(1), l.withOrder(ListOrder.FileOrder).pageUrl(1),
        l.withScope(CommentScope.ThisRound).pageUrl(1), l.withRegion("80").pageUrl(1),
        l.withViewer(juror2.getId).pageUrl(1))) { url =>
        url must contain(s"commenter=${juror1.getId}")
      }
      val removed = l.withCommenter(None).pageUrl(1)
      removed must not(contain("commenter="))
      forall(Seq("scope=contest", "filter=selected", "sort=latest-comment"))(removed must contain(_))
      // out of the report: no filter by author
      l.withView(GalleryView.ByRate).pageUrl(1) must not(contain("commenter="))
      l.withView(GalleryView.ByRate).query.commentsBy must beNone
    }
  }

  "the list of only the files with comments' URLs" should {

    "all keep the toggle, and a request's comments=1 turn it on" in {
      val l = RoundList(round, juror1.getId, filter = VoteFilter.Rate(1), order = ListOrder.FileOrder, comments = true)
      forall(Seq(l.pageUrl(2), l.atUrl(1), l.largeUrl(1), l.voteUrl(1, 1), l.voteQuery(), l.commentUrl(1),
        l.regionsUrl, l.withView(GalleryView.ByRate).pageUrl(1), l.withRegion("12").pageUrl(1),
        l.withOrder(ListOrder.LatestVote).pageUrl(1), l.withFilter(VoteFilter.Unrated).pageUrl(1))) { url =>
        url must contain("comments=1")
      }
      l.withComments(false).largeUrl(1) must not(contain("comments="))
      def of(query: String) =
        RoundList.of(round, juror1, juror1.getId, "all", GalleryView.Gallery)(FakeRequest(GET, "/x" + query),
          noReads).comments
      (of("?comments=1"), of(""), of("?comments=0"), of("?filter=selected&comments=1")) === ((true, false, false, true))
    }
  }
}
