package graphql

import controllers.{Global, ListOrder, VoteFilter}
import db.scalikejdbc.{Round, RoundUser, User}
import org.intracer.wmua.{Image, Vote}
import play.api.Application
import play.api.libs.json.{JsNull, JsObject, JsValue, Json}
import play.api.mvc.Result
import scalikejdbc._
import testkit.ReadOnlyFixtureSpec
import testkit.TestData

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Future

/** The examples of [[GraphQLRoundsSpec]] that only read: `roundStat`, `round(id)`, `roundImages` (its
  * keyset paging and its statements a page) and `image` by role, and their denials. The fixture is built
  * once ([[testkit.ReadOnlyFixtureSpec]]), with the paging round and a round of 80 files in it; the
  * examples that change votes, rounds or memberships, or ask with a token (which writes its
  * `last_used_at`), stay in [[GraphQLRoundsSpec]].
  */
class GraphQLRoundsReadSpec extends ReadOnlyFixtureSpec[GraphQLRoundsFixture.WithPaging] {

  import GraphQLRoundsFixture.{
    WithPaging,
    adminEmail,
    codes,
    data,
    deniedAs,
    errors,
    gql,
    idsQuery,
    images,
    inactiveEmail,
    jurorAEmail,
    jurorBEmail,
    jurorRows,
    messages,
    missingAs,
    nodes,
    organizerEmail,
    outsiderEmail,
    pageIdsOf,
    pageInfo,
    ratesOf,
    rootEmail,
    roundQuery,
    stat,
    userId,
    wholeList,
    withLog
  }

  override protected def buildFixture(app: Application): WithPaging = {
    val rounds = GraphQLRoundsFixture.setUp()
    val paging = GraphQLRoundsFixture.pagingRound()
    // a rated round of juror A with 80 files ("read a constant number of statements a page")
    val a = User.findByEmail(jurorAEmail).head
    val big = TestData.insertRound(Round(None, 5, Some("big"), 10, rates = Round.ratesById(5), active = true))
    TestData.addRoundUsers(big, Seq(RoundUser(big.getId, a.getId, "jury", active = true)))
    val files = (1001 to 1080).map(i =>
      Image(i.toLong, s"File:B$i.jpg",
        Some(s"https://upload.wikimedia.org/wikipedia/commons/b/bc/B$i.jpg"), None, 800, 600,
        Some(f"80-361-${i % 7}%04d")))
    TestData.insertImages(files)
    TestData.insertVotes(files.map(image => Vote(image, a, big, (image.pageId % 6).toInt)))
    WithPaging(rounds, paging, big)
  }

  /** All pages of a list, `first` at a time, following the cursors: each page's page ids. */
  private def allPages(app: Application, as: String, round: Long, first: Int, filter: Option[String],
      order: Option[String]): Seq[Seq[Long]] = {
    val pages = Seq.newBuilder[Seq[Long]]
    var after = Option.empty[String]
    var more = true
    var n = 0
    while (more && n < 100) {
      val result =
        images(app, as, round, filter = filter, order = order, first = Some(first), after = after, query = idsQuery)
      errors(result) must beEmpty
      val ids = pageIdsOf(result)
      val (end, hasNext) = pageInfo(result)
      if (hasNext) ids.size === first
      if (ids.nonEmpty) pages += ids
      after = end
      more = hasNext
      n += 1
    }
    // past the last page: nothing, no cursor
    val past =
      images(app, as, round, filter = filter, order = order, first = Some(first), after = after, query = idsQuery)
    pageIdsOf(past) must beEmpty
    pageInfo(past) === ((None, false))
    pages.result()
  }

  "roundStat" should {

    "give root, the contest's admin and its organizer the statistics page's numbers" in {
      readApp { app =>
        val f = fixture.rounds
        val (a, b) = (userId(jurorAEmail), userId(jurorBEmail))
        forall(Seq(rootEmail, adminEmail, organizerEmail)) { email =>
          val result = stat(app, email, f.binary)
          errors(result) must beEmpty
          val s = data(result, "roundStat")
          (s \ "round" \ "id").as[String] === f.binary.toString
          (s \ "totalFiles").as[Int] === 6
          // files with at least one vote of each kind: selected 1, 2, 4; unrated 3, 4, 5, 6; rejected 2, 3
          ((s \ "selectedFiles").as[Int], (s \ "unratedFiles").as[Int], (s \ "rejectedFiles").as[Int]) === ((3, 4, 2))
          (s \ "deletedFiles").as[Int] === 0
          (s \ "noActiveJuror").as[Boolean] === false
          jurorRows(result) === Map(
            a -> ((6, 3, None, Some(2), Some(1), "ACTIVE")),
            b -> ((6, 3, None, Some(2), Some(1), "ACTIVE")))
        }
        // a rated round: each juror's rated (any vote, the cross too) and unrated, no yes/no counts
        val rated = stat(app, adminEmail, f.rated)
        jurorRows(rated) === Map(a -> ((6, 3, Some(3), None, None, "ACTIVE")))
        (data(rated, "roundStat") \ "selectedFiles").toOption must beSome(JsNull: JsValue)
      }
    }

    "show jurors' emails to root and the contest's admin only (decision Q6), not to its organizer" in {
      readApp { app =>
        val f = fixture.rounds
        def emails(as: String) = (data(stat(app, as, f.binary), "roundStat") \ "jurors").as[Seq[JsObject]]
          .map(o => (o \ "email").asOpt[String]).toSet
        emails(rootEmail) === Set(Some(jurorAEmail), Some(jurorBEmail))
        emails(adminEmail) === Set(Some(jurorAEmail), Some(jurorBEmail))
        emails(organizerEmail) === Set(None)
      }
    }

    "refuse a juror their own round's statistics with FORBIDDEN (the page's 403); another round as NOT_FOUND, both logged" in {
      readApp { app =>
        val f = fixture.rounds
        deniedAs("roundStat", "FORBIDDEN")(stat(app, jurorAEmail, f.binary))
        deniedAs("roundStat", "FORBIDDEN")(stat(app, jurorAEmail, f.rated))
        // a round the juror doesn't see: its existence not told
        deniedAs("roundStat", "NOT_FOUND")(stat(app, jurorBEmail, f.rated))
        deniedAs("roundStat", "NOT_FOUND")(stat(app, jurorAEmail, f.distributing))
      }
    }

    "let root see any contest's round, without a membership" in {
      readApp { app =>
        val f = fixture.rounds
        (data(stat(app, rootEmail, f.other20), "roundStat") \ "totalFiles").as[Int] === 6
      }
    }
  }

  "round(id)" should {

    "show a juror their rounds, once distributed; the organizer, the admin and root every round" in {
      readApp { app =>
        val f = fixture.rounds
        val r = data(gql(app, roundQuery(f.binary), jurorAEmail), "round")
        ((r \ "id").as[String], (r \ "contestId").as[String], (r \ "kind").as[String], (r \ "myStatus").as[String],
          (r \ "othersVotesVisible").as[Boolean]) === ((f.binary.toString, "10", "BINARY", "ACTIVE", false))
        (data(gql(app, roundQuery(f.rated), jurorAEmail), "round") \ "kind").as[String] === "RATED"
        forall(Seq(organizerEmail, adminEmail, rootEmail)) { email =>
          forall(Seq(f.binary, f.rated, f.distributing)) { id =>
            (data(gql(app, roundQuery(id), email), "round") \ "othersVotesVisible").as[Boolean] === true
          }
        }
        (data(gql(app, roundQuery(f.other20), rootEmail), "round") \ "contestId").as[String] === "20"
      }
    }

    "answer a round the juror doesn't judge, one being distributed, another contest's and an inactive member's as NOT_FOUND, logged" in {
      readApp { app =>
        val f = fixture.rounds
        deniedAs("round", "NOT_FOUND")(gql(app, roundQuery(f.rated), jurorBEmail))
        deniedAs("round", "NOT_FOUND")(gql(app, roundQuery(f.distributing), jurorAEmail))
        deniedAs("round", "NOT_FOUND")(gql(app, roundQuery(f.binary), outsiderEmail))
        deniedAs("round", "NOT_FOUND")(gql(app, roundQuery(f.other20), adminEmail))
        deniedAs("round", "NOT_FOUND")(gql(app, roundQuery(f.binary), inactiveEmail))
        missingAs("round")(gql(app, roundQuery(999999), adminEmail))
      }
    }
  }

  "roundImages" should {

    "list a juror's own files with their own votes, and the thumbnails the web galleries load" in {
      readApp { app =>
        val f = fixture.rounds
        val result = images(app, jurorAEmail, f.binary)
        errors(result) must beEmpty
        ratesOf(result) === Seq(1L -> 1, 2L -> -1, 3L -> 0, 4L -> 1, 5L -> 0, 6L -> 0)
        (data(result, "roundImages") \ "totalCount").as[Int] === 6
        pageInfo(result)._2 === false
        val image = Image(1L, "File:Image1.jpg", Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/Image1.jpg"),
          None, 640, 480, Some("80-361-0001"))
        val first = nodes(result).head
        (first \ "thumbnail" \ "url").as[String] === Global.resizeTo(image, Global.gallerySizeX, Global.gallerySizeY)
        (first \ "thumbnail" \ "srcset").as[String] === Global.srcSet(image, Global.gallerySizeX, Global.gallerySizeY)
        (first \ "thumbnail" \ "url").as[String] must startWith("/wikipedia/commons/thumb/a/ab/Image1.jpg/")
        (first \ "row" \ "url").as[String] === Global.resizeTo(image, Global.gallerySizeY)
        (first \ "largeImage" \ "src").as[String] === Global.largeImage(image).src
        (first \ "vote" \ "voted").as[Boolean] === true
        // a filter of the round's tabs; another kind's is refused
        pageIdsOf(images(app, jurorAEmail, f.binary, filter = Some("UNRATED"))) === Seq(3L, 5L, 6L)
        pageIdsOf(images(app, jurorAEmail, f.binary, filter = Some("SELECTED"))) === Seq(1L, 4L)
        messages(images(app, jurorAEmail, f.binary, filter = Some("RATED"))) === Seq("filter_not_in_round")
        pageIdsOf(images(app, jurorAEmail, f.rated, filter = Some("RATED"), order = Some("RATE"))) === Seq(1L, 2L, 3L)
      }
    }

    "page by keyset in every order and tab: stable, ties by page id, no file twice or missing, the last page last" in {
      readApp { app =>
        val round = fixture.paging
        val a = userId(jurorAEmail)
        val orders =
          Seq("FILE" -> ListOrder.FileOrder, "RATE" -> ListOrder.ByRate, "LATEST_VOTE" -> ListOrder.LatestVote,
            "OLDEST_VOTE" -> ListOrder.OldestVote)
        val filters = Seq("ALL" -> VoteFilter.All, "UNRATED" -> VoteFilter.Unrated, "RATED" -> VoteFilter.Rated)
        // file order on its own: no monument id first, then by monument id, ties by page id
        val byFile = (101L to 113L).sortBy(i => (if (i == 104 || i == 109) "" else f"80-361-${(i - 101) / 3}%04d", i))
        wholeList(round, a, VoteFilter.All, ListOrder.FileOrder) === byFile
        forall(for (o <- orders; flt <- filters; size <- Seq(1, 2, 5)) yield (o, flt, size)) {
          case ((orderName, order), (filterName, filter), size) =>
            val pages = allPages(app, jurorAEmail, round.getId, size, Some(filterName), Some(orderName))
            val all = pages.flatten
            val expected = wholeList(round, a, filter, order)
            (all === expected) and (all.distinct === all) and (pages.dropRight(1).forall(_.size == size) must beTrue)
        }
      }
    }

    "read a constant number of statements a page, whatever its size (no statement per file)" in {
      readApp { app =>
        val round = fixture.big
        val counter = new AtomicInteger
        def statements(first: Int, after: Option[String] = None): (Int, Future[Result]) = {
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener =
            (sql, params, ms) => { counter.incrementAndGet(); previous(sql, params, ms) }
          counter.set(0)
          try {
            val result = images(app, jurorAEmail, round.getId, order = Some("RATE"), first = Some(first), after = after)
            errors(result) must beEmpty
            (counter.get, result)
          } finally GlobalSettings.queryCompletionListener = previous
        }
        statements(5) // warm-up: caches of the caller's lookups
        val (small, smallResult) = statements(5)
        val (large, largeResult) = statements(50)
        val (next, _) = statements(50, pageInfo(smallResult)._1)
        println(s"roundImages statements per request (totalCount and the checks included): first 5: $small, " +
          s"first 50: $large, first 50 after a cursor: $next")
        nodes(largeResult) must haveSize(50)
        // 10 is a deliberate budget (the caller's lookup, the checks, the page, the count): raise it only on
        // purpose, with the reason in the review
        small must beBetween(1, 10)
        large === small
        next === small
      }
    }
  }

  "roundImages and image, who sees what" should {

    "refuse a juror another juror's list or all jurors' (FORBIDDEN, logged), and a file not in their list (NOT_FOUND)" in {
      readApp { app =>
        val f = fixture.rounds
        deniedAs("roundImages", "FORBIDDEN")(images(app, jurorAEmail, f.binary, user = Some(userId(jurorBEmail))))
        deniedAs("roundImages", "FORBIDDEN")(images(app, jurorAEmail, f.binary, user = Some(0)))
        val (r, lines) = withLog("security.authz")(images(app, jurorAEmail, f.binary, user = Some(userId(jurorBEmail))))
        lines.head must contain("reason=other_users_votes")
        val imageQuery =
          "query I($r: ID!, $p: ID!, $u: ID) { image(roundId: $r, pageId: $p, userId: $u) { pageId vote { rate } } }"
        def image(as: String, page: Long, user: Option[Long] = None) =
          gql(app, imageQuery, as,
            Json.obj("r" -> f.binary.toString, "p" -> page.toString) ++
              user.fold(Json.obj())(u => Json.obj("u" -> u.toString)))
        (data(image(jurorAEmail, 2), "image") \ "vote" \ "rate").as[Int] === -1
        (data(image(organizerEmail, 2, Some(userId(jurorBEmail))), "image") \ "vote" \ "rate").as[Int] === 1
        deniedAs("image", "FORBIDDEN")(image(jurorAEmail, 2, Some(userId(jurorBEmail))))
        missingAs("image")(image(jurorAEmail, 999))
      }
    }

    "show the organizer, the admin and root a juror's list with that juror's votes; not a non-juror's, nor all jurors' yet" in {
      readApp { app =>
        val f = fixture.rounds
        forall(Seq(organizerEmail, adminEmail, rootEmail)) { email =>
          ratesOf(images(app, email, f.binary, user = Some(userId(jurorBEmail)))) ===
            Seq(1L -> 1, 2L -> 1, 3L -> -1, 4L -> 0, 5L -> 0, 6L -> 0)
        }
        // their own list: they are not its jurors
        val own = images(app, organizerEmail, f.binary)
        (pageIdsOf(own), (data(own, "roundImages") \ "totalCount").as[Int]) === ((Nil, 0))
        val (notJuror, lines) =
          withLog("security.authz")(images(app, organizerEmail, f.binary, user = Some(userId(adminEmail))))
        (codes(notJuror), messages(notJuror), lines) === ((Seq("NOT_FOUND"), Seq("juror_not_found"), Nil))
        messages(images(app, organizerEmail, f.binary, user = Some(0))) === Seq("all_jurors_not_supported")
        ratesOf(images(app, rootEmail, f.other20, user = Some(userId(outsiderEmail)))).map(_._2) === Seq.fill(6)(0)
      }
    }

    "answer another contest's round, an inactive member's and a round the juror doesn't judge as NOT_FOUND, logged" in {
      readApp { app =>
        val f = fixture.rounds
        deniedAs("roundImages", "NOT_FOUND")(images(app, outsiderEmail, f.binary))
        deniedAs("roundImages", "NOT_FOUND")(images(app, adminEmail, f.other20, user = Some(userId(outsiderEmail))))
        deniedAs("roundImages", "NOT_FOUND")(images(app, inactiveEmail, f.binary))
        deniedAs("roundImages", "NOT_FOUND")(images(app, jurorBEmail, f.rated))
        missingAs("roundImages")(images(app, jurorAEmail, 999999))
      }
    }
  }

  "the round queries' further cases" should {

    "answer each round's checks once a request, however many aliases ask" in {
      readApp { app =>
        val f = fixture.rounds
        val query = (1 to 5).map(i => s"s$i: roundStat(roundId: ${f.binary}) { totalFiles }").mkString("{ ", " ", " }")
        val (result, lines) = withLog("security.authz")(gql(app, query, jurorAEmail))
        // one denial line for the five (the same error, its reference), no repeat count: one check
        codes(result) === Seq.fill(5)("FORBIDDEN")
        errors(result).map(e => (e \ "extensions" \ "reference").as[String]).distinct must haveSize(1)
        lines must haveSize(1)
        val many = (1 to 30).map(i => s"s$i: roundStat(roundId: ${f.binary}) { totalFiles }").mkString("{ ", " ", " }")
        messages(gql(app, many, adminEmail)) === Seq("query_too_complex")
      }
    }
  }
}
