package controllers
package round.files.list

import db.scalikejdbc.{Round, User}
import org.intracer.wmua.BinaryOrder
import org.specs2.mutable.Specification
import play.api.mvc.Cookie
import play.api.mvc.RequestHeader
import play.api.test.FakeRequest
import scalikejdbc.{DBSession, NoSession}

/** [[RoundList]]'s URLs and how a request names a list, without a database. */
class RoundListSpec extends Specification {

  // the lists are built, never read: a read fails
  private implicit val noReads: DBSession = NoSession

  private val round = Round(id = Some(7), number = 1, contestId = 1, active = true, rates = Round.ratesById(5))

  private val juror = User("Juror", "juror@example.org", id = Some(3), roles = Set("jury"), contestId = Some(1))
  private val organizer =
    User("Organizer", "org@example.org", id = Some(4), roles = Set("organizer"), contestId = Some(1))

  private def request(uri: String, sortCookie: Option[String]) =
    sortCookie.fold(FakeRequest("GET", uri))(v => FakeRequest("GET", uri).withCookies(Cookie(RoundList.SortCookie, v)))

  private def parse(uri: String, view: GalleryView = GalleryView.Gallery, asUserId: Long = 3, viewer: User = juror,
      sortCookie: Option[String] = None): RoundList =
    RoundList.of(round, viewer, asUserId, "all", view)(request(uri, sortCookie), noReads)

  "a list URL's filter" should {
    "be read from filter=" in {
      VoteFilter.of(FakeRequest("GET", "/?filter=unrated")) === VoteFilter.Unrated
      VoteFilter.of(FakeRequest("GET", "/?filter=rated")) === VoteFilter.Rated
      VoteFilter.of(FakeRequest("GET", "/?filter=selected")) === VoteFilter.Rate(1)
      VoteFilter.of(FakeRequest("GET", "/?filter=rejected")) === VoteFilter.Rate(-1)
      VoteFilter.of(FakeRequest("GET", "/?filter=4")) === VoteFilter.Rate(4)
      VoteFilter.of(FakeRequest("GET", "/?filter=all")) === VoteFilter.All
    }

    "be read from older URLs' rate= and rated=" in {
      VoteFilter.of(FakeRequest("GET", "/?rate=0")) === VoteFilter.Unrated
      VoteFilter.of(FakeRequest("GET", "/?rate=1")) === VoteFilter.Rate(1)
      VoteFilter.of(FakeRequest("GET", "/?rate=-1")) === VoteFilter.Rate(-1)
      VoteFilter.of(FakeRequest("GET", "/?rated=true")) === VoteFilter.Rated
      VoteFilter.of(FakeRequest("GET", "/?rated=false")) === VoteFilter.Unrated
    }

    "prefer filter= to rate=, and be all of the files without a valid one" in {
      VoteFilter.of(FakeRequest("GET", "/?filter=rated&rate=0")) === VoteFilter.Rated
      VoteFilter.of(FakeRequest("GET", "/?filter=nosuch")) === VoteFilter.All
      VoteFilter.of(FakeRequest("GET", "/")) === VoteFilter.All
    }

    "write each filter so it reads back" in {
      Seq(VoteFilter.All, VoteFilter.Unrated, VoteFilter.Rated, VoteFilter.Rate(1), VoteFilter.Rate(-1),
        VoteFilter.Rate(3)).map(f => VoteFilter.parse(f.param)) ===
        Seq(VoteFilter.All, VoteFilter.Unrated, VoteFilter.Rated, VoteFilter.Rate(1), VoteFilter.Rate(-1),
          VoteFilter.Rate(3)).map(Some(_))
    }
  }

  "a round switch" should {
    val binary = Round(id = Some(8), number = 2, contestId = 1, active = true, rates = Round.binaryRound)
    val rated = round.copy(id = Some(9))

    "keep all files and the unrated, each kind's filters in a round of that kind" in {
      Seq(VoteFilter.All, VoteFilter.Unrated, VoteFilter.Rate(1), VoteFilter.Rate(-1))
        .map(f => RoundList(binary, 3, filter = f).withRound(binary.copy(id = Some(10))).filter) ===
        Seq(VoteFilter.All, VoteFilter.Unrated, VoteFilter.Rate(1), VoteFilter.Rate(-1))
      Seq(VoteFilter.All, VoteFilter.Unrated, VoteFilter.Rated)
        .map(f => RoundList(round, 3, filter = f).withRound(rated).filter) ===
        Seq(VoteFilter.All, VoteFilter.Unrated, VoteFilter.Rated)
      RoundList(binary, 3, filter = VoteFilter.Unrated).withRound(rated).filter === VoteFilter.Unrated
    }

    "make the other kind's filter all files, by the round's kind, not the value's" in {
      // a binary round's selected is not a rated round's "rated 1"
      RoundList(binary, 3, filter = VoteFilter.Rate(1)).withRound(rated).filter === VoteFilter.All
      RoundList(binary, 3, filter = VoteFilter.Rate(-1)).withRound(rated).filter === VoteFilter.All
      RoundList(rated, 3, filter = VoteFilter.Rated).withRound(binary).filter === VoteFilter.All
      RoundList(binary, 3, filter = VoteFilter.Rate(1)).withRound(rated).pageUrl(
        1) === "/gallery/round/9/user/3/page/1?sort=rate"
    }
  }

  "a list in another round from the round menu (inRound)" should {
    val other = round.copy(id = Some(11))
    val jurorList = RoundList(round, 3, Some("80"), VoteFilter.Rated, ListOrder.OldestVote, GalleryView.ByRate)

    "keep a juror's votes, as the organisers view them, in a round they are a juror of" in {
      jurorList.inRound(other, viewerId = 4, jurorOfRound = true) === jurorList.withRound(other)
    }

    "be all the jurors' votes, by rate, in a round they are not a juror of" in {
      val all = jurorList.inRound(other, viewerId = 4, jurorOfRound = false)
      (all.asUserId, all.order, all.filter, all.view, all.region) ===
        ((0L, ListOrder.ByRate, VoteFilter.Rated, GalleryView.ByRate, Some("80")))
      all.pageUrl(1) === "/byrate/round/11/user/0/region/80/page/1?filter=rated&sort=rate"
    }

    "leave the viewer's own list and all the jurors' votes as they were" in {
      jurorList.inRound(other, viewerId = 3, jurorOfRound = false) === jurorList.withRound(other)
      val all = RoundList(round, 0, order = ListOrder.Binary(BinaryOrder.Difference))
      all.inRound(other, viewerId = 4, jurorOfRound = false) === all.withRound(other)
    }
  }

  "a large view's way back" should {
    "be its module=, a gallery or by rate, else the gallery" in {
      GalleryView.of(FakeRequest("GET", "/?module=byrate")) === GalleryView.ByRate
      GalleryView.of(FakeRequest("GET", "/?module=gallery")) === GalleryView.Gallery
      GalleryView.of(FakeRequest("GET", "/?module=filelist")) === GalleryView.Gallery
      GalleryView.of(FakeRequest("GET", "/")) === GalleryView.Gallery
    }
  }

  "a list's URLs" should {
    val list = RoundList(round, 3, Some("80"), VoteFilter.Unrated, ListOrder.ByRate, GalleryView.ByRate)

    "keep its viewer, region, filter and order" in {
      list.pageUrl(2) === "/byrate/round/7/user/3/region/80/page/2?filter=unrated&sort=rate"
      list.atUrl(105) === "/byrate/round/7/user/3/region/80/pageid/105?filter=unrated&sort=rate#file-105"
    }

    "keep its view too in a large view's, its votes' and its comments'" in {
      list.largeUrl(105) === "/large/round/7/user/3/region/80/pageid/105?module=byrate&filter=unrated&sort=rate"
      list.voteUrl(105, 4) === "/large/round/7/region/80/pageid/105/select/4?module=byrate&filter=unrated&sort=rate"
      list.voteUrl(105, 4, Some(2L)) ===
        "/large/round/7/region/80/pageid/105/select/4?module=byrate&filter=unrated&sort=rate&criteria=2"
      list.votePrefix(105) + 4 + list.voteQuery() === list.voteUrl(105, 4)
      list.commentUrl(105) === "/comment/region/80/pageid/105?round=7&user=3&module=byrate&filter=unrated&sort=rate"
    }

    "leave out the defaults: the gallery, all files and all regions" in {
      val gallery = RoundList(round, 3)
      gallery.pageUrl(1) === "/gallery/round/7/user/3/page/1?sort=rate"
      gallery.largeUrl(105) === "/large/round/7/user/3/pageid/105?sort=rate"
      gallery.atUrl(105) === "/gallery/round/7/user/3/region/all/pageid/105?sort=rate#file-105"
    }

    "be paths, never absolute URLs" in {
      Seq(list.pageUrl(1), list.atUrl(1), list.largeUrl(1), list.voteUrl(1, 1), list.commentUrl(1))
        .filterNot(u => u.startsWith("/") && !u.startsWith("//")) must beEmpty
    }

    "read the removed grouped view's region as all regions, its URLs then those of all" in {
      val grouped = RoundList.of(round, juror, 3, "grouped", GalleryView.ByRate)(request("/", None), noReads)
      grouped.region must beNone
      grouped.pageUrl(1) === RoundList.of(round, juror, 3, "all", GalleryView.ByRate)(request("/", None),
        noReads).pageUrl(1)
      RoundList.of(round, juror, 3, "80", GalleryView.ByRate)(request("/", None), noReads).region must beSome("80")
    }

    "change one part at a time" in {
      list.withRegion("all").region must beNone
      list.withRegion("80").withFilter(VoteFilter.All).pageUrl(
        1) === "/byrate/round/7/user/3/region/80/page/1?sort=rate"
      list.withViewer(0).withView(GalleryView.FileList).pageUrl(1) ===
        "/filelist/round/7/user/0/region/80/page/1?filter=unrated&sort=rate"
      list.withView(GalleryView.Csv).pageUrl(1) must startWith("/query?module=csv&user=3")
    }
  }

  "a request's list" should {
    "be named by its path and query" in {
      val list = parse("/large/round/7/user/3/pageid/1?module=byrate&filter=rated&sort=rate", GalleryView.ByRate)
      list.filter === VoteFilter.Rated
      list.order === ListOrder.ByRate
      list.view === GalleryView.ByRate
      list.region must beNone
    }

    "have all files for the other kind's filter, older URLs' too" in {
      val binary = round.copy(rates = Round.binaryRound)
      def filter(r: Round, query: String) =
        RoundList.of(r, juror, 3, "all", GalleryView.Gallery)(request(s"/$query", None), noReads).filter
      Seq("?filter=selected", "?filter=rejected", "?filter=1", "?filter=4", "?rate=1", "?rate=-1").map(
        filter(round, _)) ===
        Seq.fill(6)(VoteFilter.All)
      Seq("?filter=rated", "?rated=true", "?filter=4", "?rate=2").map(filter(binary, _)) === Seq.fill(4)(VoteFilter.All)
      Seq("?filter=rated", "?rated=true", "?filter=unrated", "?rate=0").map(filter(round, _)) ===
        Seq(VoteFilter.Rated, VoteFilter.Rated, VoteFilter.Unrated, VoteFilter.Unrated)
      Seq("?filter=selected", "?rate=1", "?rate=-1", "?rated=false").map(filter(binary, _)) ===
        Seq(VoteFilter.Rate(1), VoteFilter.Rate(1), VoteFilter.Rate(-1), VoteFilter.Unrated)
    }
  }

  "a list's order" should {
    "be file order in a juror's own gallery, by rate in the others' and the results" in {
      parse("/").order === ListOrder.FileOrder
      parse("/", viewer = organizer).order === ListOrder.ByRate
      parse("/", asUserId = 0, viewer = organizer).order === ListOrder.ByRate
      parse("/", view = GalleryView.ByRate).order === ListOrder.ByRate
      parse("/", view = GalleryView.FileList).order === ListOrder.ByRate
    }

    "be the one the juror last chose, remembered in the cookie, unless the URL names one" in {
      parse("/", sortCookie = Some("rate")).order === ListOrder.ByRate
      parse("/?sort=file", sortCookie = Some("rate")).order === ListOrder.FileOrder
      parse("/", sortCookie = Some("nosuch")).order === ListOrder.FileOrder
      // not in the organisers' views, nor another juror's
      parse("/", viewer = organizer, sortCookie = Some("file")).order === ListOrder.ByRate
    }

    "be remembered when the juror's own gallery names another" in {
      def remembered(uri: String, cookie: Option[String], viewer: User = juror) = {
        implicit val req: RequestHeader = request(uri, cookie)
        RoundList.remembered(RoundList.of(round, viewer, 3, "all", GalleryView.Gallery), viewer, secure = false).map(
          _.value)
      }
      remembered("/?sort=rate", None) === Some("rate")
      remembered("/?sort=file", Some("rate")) === Some("file")
      remembered("/?sort=rate", Some("rate")) must beNone
      remembered("/", None) must beNone
      remembered("/?sort=rate", None, viewer = organizer) must beNone
    }

    "start a juror on all their files, in their order" in {
      val start = RoundList.landing(round, juror)(FakeRequest("GET", "/"))
      (start.asUserId, start.filter, start.order, start.view) ===
        ((3L, VoteFilter.All, ListOrder.FileOrder, GalleryView.Gallery))
      RoundList.landing(round, juror)(request("/", Some("rate"))).order === ListOrder.ByRate
    }
  }

  "the order of all the jurors' votes on a yes/no round" should {
    val binary = round.copy(rates = Round.binaryRound)

    def of(r: Round, uri: String, cookie: Option[String] = None, asUserId: Long = 0,
        view: GalleryView = GalleryView.ByRate): RoundList = {
      val req = cookie.fold(FakeRequest("GET", uri))(v =>
        FakeRequest("GET", uri).withCookies(Cookie(RoundList.BinarySortCookie, v)))
      RoundList.of(r, organizer, asUserId, "all", view)(req, noReads)
    }

    "be read from sort=, each written so it reads back" in {
      BinaryOrder.all.map(b => ListOrder.parse(ListOrder.Binary(b).param)) === BinaryOrder.all.map(b =>
        Some(ListOrder.Binary(b)))
      of(binary, "/?sort=difference").order === ListOrder.Binary(BinaryOrder.Difference)
      of(binary, "/?sort=approvals-only").pageUrl(1) === "/byrate/round/7/user/0/page/1?sort=approvals-only"
    }

    "be approvals then fewest rejections by default, by rate the one last chosen" in {
      of(binary, "/").order === ListOrder.Binary(BinaryOrder.ApprovalsThenRejections)
      of(binary, "/?sort=rate").order === ListOrder.Binary(BinaryOrder.ApprovalsThenRejections)
      of(binary, "/", Some("difference")).order === ListOrder.Binary(BinaryOrder.Difference)
      of(binary, "/?sort=rate", Some("approvals-only")).order === ListOrder.Binary(BinaryOrder.ApprovalsOnly)
      of(binary, "/?sort=approvals", Some("difference")).order === ListOrder.Binary(BinaryOrder.ApprovalsThenRejections)
      of(binary, "/", Some("nosuch"), view = GalleryView.FileList).order === ListOrder.Binary(BinaryOrder.Default)
      // file order stays file order
      of(binary, "/?sort=file", Some("difference")).order === ListOrder.FileOrder
    }

    "count the approvals and rejections apart (tally) in every round: a rated round's rated votes too" in {
      // only a grouped query reads it: all the jurors' gallery and by-rate lists; a rated round's
      // approvals are its rated votes, the `rated` score rule's denominator (V90)
      forall(Seq(binary, round)) { r =>
        (forall(Seq(GalleryView.ByRate, GalleryView.Gallery, GalleryView.FileList))(v =>
          of(r, "/", view = v).query.tally must beTrue)) and
          (of(r, "/", asUserId = 3).query.tally must beTrue)
      }
    }

    "be by rate in a juror's list and in a rated round" in {
      of(binary, "/?sort=difference", asUserId = 3).order === ListOrder.ByRate
      of(round, "/?sort=difference").order === ListOrder.ByRate
      of(round, "/", Some("difference")).order === ListOrder.ByRate
    }

    "be remembered when the URL names another" in {
      def remembered(uri: String, cookie: Option[String], r: Round = binary) = {
        val req = cookie.fold(FakeRequest("GET", uri))(v =>
          FakeRequest("GET", uri).withCookies(Cookie(RoundList.BinarySortCookie, v)))
        RoundList.remembered(RoundList.of(r, organizer, 0, "all", GalleryView.FileList)(req, noReads), organizer,
          secure = false)(
          req)
          .map(c => (c.name, c.value))
      }
      remembered("/?sort=difference", None) === Some((RoundList.BinarySortCookie, "difference"))
      remembered("/?sort=approvals", Some("difference")) === Some((RoundList.BinarySortCookie, "approvals"))
      remembered("/?sort=difference", Some("difference")) must beNone
      remembered("/", None) must beNone
      remembered("/?sort=rate", None) must beNone
      remembered("/?sort=difference", None, r = round) must beNone
    }
  }

  "a juror's order by vote time" should {
    val binary = round.copy(id = Some(8), rates = Round.binaryRound)

    "be read from sort=latest-vote and sort=oldest-vote, and the older values still read" in {
      (parse("/?sort=latest-vote").order === ListOrder.LatestVote) and
        (parse("/?sort=oldest-vote").order === ListOrder.OldestVote) and
        (parse("/?sort=file").order === ListOrder.FileOrder) and
        (parse("/?sort=rate").order === ListOrder.ByRate) and
        (parse("/?sort=latest-vote").pageUrl(1) === "/gallery/round/7/user/3/page/1?sort=latest-vote") and
        (Seq(ListOrder.LatestVote, ListOrder.OldestVote).map(o => ListOrder.parse(o.param)) ===
          Seq(Some(ListOrder.LatestVote), Some(ListOrder.OldestVote)))
    }

    "be remembered in the juror's own gallery, and their default when the URL names none" in {
      implicit val req: RequestHeader = request("/?sort=oldest-vote", Some("rate"))
      (RoundList.remembered(RoundList.of(round, juror, 3, "all", GalleryView.Gallery), juror, secure = false)
        .map(_.value) === Some("oldest-vote")) and
        (parse("/", sortCookie = Some("latest-vote")).order === ListOrder.LatestVote) and
        (RoundList.landing(round, juror)(request("/", Some("oldest-vote"))).order === ListOrder.OldestVote)
    }

    "be by rate for all the jurors' votes together, the binary order on a yes/no round" in {
      def all(r: Round, uri: String) =
        RoundList.of(r, organizer, 0, "all", GalleryView.ByRate)(FakeRequest("GET", uri), noReads)
      (all(round, "/?sort=latest-vote").order === ListOrder.ByRate) and
        (all(round, "/?sort=oldest-vote").order === ListOrder.ByRate) and
        (all(binary, "/?sort=latest-vote").order === ListOrder.Binary(BinaryOrder.Default)) and
        // a juror's list viewed by an organiser keeps it
        (RoundList.of(round, organizer, 3, "all", GalleryView.Gallery)(
          FakeRequest("GET", "/?sort=latest-vote"), noReads).order ===
          ListOrder.LatestVote) and
        // all the jurors' rated list built with it orders by the round's rank, as by rate
        (RoundList(round, 0, order = ListOrder.LatestVote, view = GalleryView.ByRate).query.order ===
          RoundList(round, 0, order = ListOrder.ByRate, view = GalleryView.ByRate).query.order)
    }

    "order the rated by time, the unrated last, ties in file order" in {
      val latest = RoundList(round, 3, order = ListOrder.LatestVote).query.order
      val oldest = RoundList(round, 3, order = ListOrder.OldestVote).query.order
      (latest === Seq("(s.rate = 0)" -> 1, ListOrder.VoteTime -> -1, "s.monument_id" -> 1, "s.page_id" -> 1)) and
        (oldest === Seq("(s.rate = 0)" -> 1, ListOrder.VoteTime -> 1, "s.monument_id" -> 1, "s.page_id" -> 1)) and
        (RoundList(round, 3, order = ListOrder.LatestVote).query.keyed must beTrue)
    }

    "show no ranks in the by-rate view, which they wouldn't follow" in {
      (RoundList(round, 3, order = ListOrder.LatestVote, view = GalleryView.ByRate).ranked must beFalse) and
        (RoundList(round, 3, order = ListOrder.ByRate, view = GalleryView.ByRate).ranked must beTrue)
    }

    "be offered with file order and by rating on all and rated files, without by rating on selected or rejected, not on unrated" in {
      def choices(r: Round, filter: VoteFilter) = RoundList(r, 3, filter = filter).orderChoices
      val four = Seq(ListOrder.FileOrder, ListOrder.ByRate, ListOrder.LatestVote, ListOrder.OldestVote)
      val three = Seq(ListOrder.FileOrder, ListOrder.LatestVote, ListOrder.OldestVote)
      (choices(round, VoteFilter.All) === four) and
        (choices(round, VoteFilter.Rated) === four) and
        (choices(binary, VoteFilter.All) === four) and
        (choices(binary, VoteFilter.Rate(1)) === three) and
        (choices(binary, VoteFilter.Rate(-1)) === three) and
        (choices(binary, VoteFilter.Unrated) === Seq(ListOrder.FileOrder)) and
        (choices(round, VoteFilter.Unrated) === Seq(ListOrder.FileOrder))
    }

    "show by rating on a tab of one rate as file order, which it is there" in {
      (RoundList(binary, 3, filter = VoteFilter.Rate(1),
        order = ListOrder.ByRate).shownOrder === ListOrder.FileOrder) and
        (RoundList(binary, 3, filter = VoteFilter.Rate(1),
          order = ListOrder.LatestVote).shownOrder === ListOrder.LatestVote) and
        (RoundList(binary, 3, order = ListOrder.OldestVote).shownOrder === ListOrder.OldestVote) and
        (RoundList(binary, 3, filter = VoteFilter.Unrated,
          order = ListOrder.LatestVote).shownOrder === ListOrder.FileOrder)
    }

    "have their labels' message keys" in {
      Seq(ListOrder.FileOrder, ListOrder.ByRate, ListOrder.LatestVote, ListOrder.OldestVote,
        ListOrder.Binary(BinaryOrder.Difference)).map(_.messageKey) ===
        Seq("sort.file", "sort.rate", "sort.latest-vote", "sort.oldest-vote", "binary.order.difference")
    }
  }
}
