package graphql

import controllers.{Global, ListOrder, VoteFilter}
import db.scalikejdbc.{Round, RoundUser, User}
import play.api.Application
import play.api.libs.json.{JsNull, JsObject, JsValue, Json}
import play.api.mvc.Result
import scalikejdbc._
import testkit.FixtureRows
import testkit.LogCapture
import testkit.ReadOnlyFixtureSpec
import testkit.SerialGroup
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{Image, Vote}

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Future

/** The examples of [[GraphQLRoundsSpec]] that only read: `roundStat`, `round(id)`, `roundImages` (its
  * keyset paging and its statements a page) and `image` by role, and their denials. The fixture is built
  * once ([[testkit.ReadOnlyFixtureSpec]]), with the paging round and a round of 80 files in it; the
  * examples that change votes, rounds or memberships, or ask with a token (which writes its
  * `last_used_at`), stay in [[GraphQLRoundsSpec]].
  */
class GraphQLRoundsReadSpec extends ReadOnlyFixtureSpec[GraphQLRoundsFixture.WithPaging] with SerialGroup {
  override protected def serialReason: String =
    "captures every thread's log lines and sets ScalikeJDBC's JVM-wide statement listener, which another spec's would join"

  /** The lines of every thread: the spec is serial. */
  private val Every = LogCapture.everyThread

  import GraphQLRoundsFixture.{
    WithPaging,
    codes,
    data,
    deniedAs,
    errors,
    idsQuery,
    jurorRows,
    messages,
    missingAs,
    nodes,
    pageIdsOf,
    pageInfo,
    ratesOf,
    roundQuery,
    userId,
    wholeList,
    withLog
  }

  override protected def buildFixture(app: Application): WithPaging = {
    val rounds = GraphQLRoundsFixture.setUp()
    val paging = GraphQLRoundsFixture.pagingRound(rounds)
    // a rated round of juror A with 80 files ("read a constant number of statements a page")
    val a = User.findByEmail(rounds.jurorAEmail).head
    val big = TestData.insertRound(Round(None, 5, Some("big"), rounds.contest, rates = Round.ratesById(5), active = true))
    TestData.addRoundUsers(big, Seq(RoundUser(big.getId, a.getId, "jury", active = true)))
    val files = Unique.pageIds(80).zip(1001 to 1080).map { case (id, i) =>
      Image(id, s"File:B$i.jpg", Some(s"https://upload.wikimedia.org/wikipedia/commons/b/bc/B$i.jpg"), None, 800, 600,
        Some(f"80-361-${i % 7}%04d")) -> i
    }
    TestData.insertImages(files.map(_._1))
    TestData.insertVotes(files.map { case (image, i) => Vote(image, a, big, i % 6) })
    WithPaging(rounds, paging, big)
  }
  override protected def fixtureRows(f: WithPaging): FixtureRows.Roots = {
    val r = f.rounds
    FixtureRows.Roots(contests = Set(r.contest, r.otherContest),
      emails = Set(r.rootEmail, r.adminEmail,
        r.organizerEmail, r.jurorAEmail, r.jurorBEmail, r.outsiderEmail, r.inactiveEmail))
  }

  /** All pages of a list, `first` at a time, following the cursors: each page's page ids. */
  private def allPages(f: GraphQLRoundsFixture.Fixture, app: Application, as: String, round: Long, first: Int,
      filter: Option[String], order: Option[String]): Seq[Seq[Long]] = {
    val pages = Seq.newBuilder[Seq[Long]]
    var after = Option.empty[String]
    var more = true
    var n = 0
    while (more && n < 100) {
      val result =
        f.images(app, as, round, filter = filter, order = order, first = Some(first), after = after, query = idsQuery)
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
      f.images(app, as, round, filter = filter, order = order, first = Some(first), after = after, query = idsQuery)
    pageIdsOf(past) must beEmpty
    pageInfo(past) === ((None, false))
    pages.result()
  }

  "roundStat" should {

    "give root, the contest's admin and its organizer the statistics page's numbers" in {
      readApp { app =>
        val f = fixture.rounds
        val (a, b) = (userId(f.jurorAEmail), userId(f.jurorBEmail))
        forall(Seq(f.rootEmail, f.adminEmail, f.organizerEmail)) { email =>
          val result = f.stat(app, email, f.binary)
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
        val rated = f.stat(app, f.adminEmail, f.rated)
        jurorRows(rated) === Map(a -> ((6, 3, Some(3), None, None, "ACTIVE")))
        (data(rated, "roundStat") \ "selectedFiles").toOption must beSome(JsNull: JsValue)
      }
    }

    "show jurors' emails to root and the contest's admin only (decision Q6), not to its organizer" in {
      readApp { app =>
        val f = fixture.rounds
        def emails(as: String) = (data(f.stat(app, as, f.binary), "roundStat") \ "jurors").as[Seq[JsObject]]
          .map(o => (o \ "email").asOpt[String]).toSet
        emails(f.rootEmail) === Set(Some(f.jurorAEmail), Some(f.jurorBEmail))
        emails(f.adminEmail) === Set(Some(f.jurorAEmail), Some(f.jurorBEmail))
        emails(f.organizerEmail) === Set(None)
      }
    }

    "refuse a juror their own round's statistics with FORBIDDEN (the page's 403); another round as NOT_FOUND, both logged" in {
      readApp { app =>
        val f = fixture.rounds
        deniedAs(Every)("roundStat", "FORBIDDEN")(f.stat(app, f.jurorAEmail, f.binary))
        deniedAs(Every)("roundStat", "FORBIDDEN")(f.stat(app, f.jurorAEmail, f.rated))
        // a round the juror doesn't see: its existence not told
        deniedAs(Every)("roundStat", "NOT_FOUND")(f.stat(app, f.jurorBEmail, f.rated))
        deniedAs(Every)("roundStat", "NOT_FOUND")(f.stat(app, f.jurorAEmail, f.distributing))
      }
    }

    "let root see any contest's round, without a membership" in {
      readApp { app =>
        val f = fixture.rounds
        (data(f.stat(app, f.rootEmail, f.otherRound), "roundStat") \ "totalFiles").as[Int] === 6
      }
    }
  }

  "round(id)" should {

    "show a juror their rounds, once distributed; the organizer, the admin and root every round" in {
      readApp { app =>
        val f = fixture.rounds
        val r = data(f.gql(app, roundQuery(f.binary), f.jurorAEmail), "round")
        ((r \ "id").as[String], (r \ "contestId").as[String], (r \ "kind").as[String], (r \ "myStatus").as[String],
          (r \ "othersVotesVisible").as[Boolean]) === ((f.binary.toString, f.contest.toString, "BINARY", "ACTIVE", false))
        (data(f.gql(app, roundQuery(f.rated), f.jurorAEmail), "round") \ "kind").as[String] === "RATED"
        forall(Seq(f.organizerEmail, f.adminEmail, f.rootEmail)) { email =>
          forall(Seq(f.binary, f.rated, f.distributing)) { id =>
            (data(f.gql(app, roundQuery(id), email), "round") \ "othersVotesVisible").as[Boolean] === true
          }
        }
        (data(f.gql(app, roundQuery(f.otherRound), f.rootEmail), "round") \ "contestId").as[
          String] === f.otherContest.toString
      }
    }

    "answer a round the juror doesn't judge, one being distributed, another contest's and an inactive member's as NOT_FOUND, logged" in {
      readApp { app =>
        val f = fixture.rounds
        deniedAs(Every)("round", "NOT_FOUND")(f.gql(app, roundQuery(f.rated), f.jurorBEmail))
        deniedAs(Every)("round", "NOT_FOUND")(f.gql(app, roundQuery(f.distributing), f.jurorAEmail))
        deniedAs(Every)("round", "NOT_FOUND")(f.gql(app, roundQuery(f.binary), f.outsiderEmail))
        deniedAs(Every)("round", "NOT_FOUND")(f.gql(app, roundQuery(f.otherRound), f.adminEmail))
        deniedAs(Every)("round", "NOT_FOUND")(f.gql(app, roundQuery(f.binary), f.inactiveEmail))
        missingAs(Every)("round")(f.gql(app, roundQuery(999999), f.adminEmail))
      }
    }
  }

  "roundImages" should {

    "list a juror's own files with their own votes, and the thumbnails the web galleries load" in {
      readApp { app =>
        val f = fixture.rounds
        val result = f.images(app, f.jurorAEmail, f.binary)
        errors(result) must beEmpty
        ratesOf(result) === f.files.zip(Seq(1, -1, 0, 1, 0, 0))
        (data(result, "roundImages") \ "totalCount").as[Int] === 6
        pageInfo(result)._2 === false
        val image =
          Image(f.file(1), "File:Image1.jpg", Some("https://upload.wikimedia.org/wikipedia/commons/a/ab/Image1.jpg"),
            None, 640, 480, Some("80-361-0001"))
        val first = nodes(result).head
        (first \ "thumbnail" \ "url").as[String] === Global.resizeTo(image, Global.gallerySizeX, Global.gallerySizeY)
        (first \ "thumbnail" \ "srcset").as[String] === Global.srcSet(image, Global.gallerySizeX, Global.gallerySizeY)
        (first \ "thumbnail" \ "url").as[String] must startWith("/wikipedia/commons/thumb/a/ab/Image1.jpg/")
        (first \ "row" \ "url").as[String] === Global.resizeTo(image, Global.gallerySizeY)
        (first \ "largeImage" \ "src").as[String] === Global.largeImage(image).src
        (first \ "vote" \ "voted").as[Boolean] === true
        // a filter of the round's tabs; another kind's is refused
        pageIdsOf(f.images(app, f.jurorAEmail, f.binary, filter = Some("UNRATED"))) === Seq(f.file(3), f.file(5),
          f.file(6))
        pageIdsOf(f.images(app, f.jurorAEmail, f.binary, filter = Some("SELECTED"))) === Seq(f.file(1), f.file(4))
        messages(f.images(app, f.jurorAEmail, f.binary, filter = Some("RATED"))) === Seq("filter_not_in_round")
        pageIdsOf(f.images(app, f.jurorAEmail, f.rated, filter = Some("RATED"), order = Some("RATE"))) ===
          Seq(f.file(1), f.file(2), f.file(3))
      }
    }

    "page by keyset in every order and tab: stable, ties by page id, no file twice or missing, the last page last" in {
      readApp { app =>
        val f = fixture.rounds
        val paging = fixture.paging
        val round = paging.round
        val a = userId(f.jurorAEmail)
        val orders =
          Seq("FILE" -> ListOrder.FileOrder, "RATE" -> ListOrder.ByRate, "LATEST_VOTE" -> ListOrder.LatestVote,
            "OLDEST_VOTE" -> ListOrder.OldestVote)
        val filters = Seq("ALL" -> VoteFilter.All, "UNRATED" -> VoteFilter.Unrated, "RATED" -> VoteFilter.Rated)
        // file order on its own: no monument id first, then by monument id, ties by page id
        val byFile = paging.files.zipWithIndex
          .sortBy { case (id, i) => (if (i == 3 || i == 8) "" else f"80-361-${i / 3}%04d", id) }.map(_._1)
        wholeList(round, a, VoteFilter.All, ListOrder.FileOrder) === byFile
        forall(for (o <- orders; flt <- filters; size <- Seq(1, 2, 5)) yield (o, flt, size)) {
          case ((orderName, order), (filterName, filter), size) =>
            val pages = allPages(f, app, f.jurorAEmail, round.getId, size, Some(filterName), Some(orderName))
            val all = pages.flatten[Long]
            val expected = wholeList(round, a, filter, order)
            (all === expected) and (all.distinct === all) and (pages.dropRight(1).forall(_.size == size) must beTrue)
        }
      }
    }

    "read a constant number of statements a page, whatever its size (no statement per file)" in {
      readApp { app =>
        val f = fixture.rounds
        val round = fixture.big
        val counter = new AtomicInteger
        def statements(first: Int, after: Option[String] = None): (Int, Future[Result]) = {
          val previous = GlobalSettings.queryCompletionListener
          GlobalSettings.queryCompletionListener =
            (sql, params, ms) => { counter.incrementAndGet(); previous(sql, params, ms) }
          counter.set(0)
          try {
            val result =
              f.images(app, f.jurorAEmail, round.getId, order = Some("RATE"), first = Some(first), after = after)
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
        deniedAs(Every)("roundImages", "FORBIDDEN")(
          f.images(app, f.jurorAEmail, f.binary, user = Some(userId(f.jurorBEmail))))
        deniedAs(Every)("roundImages", "FORBIDDEN")(f.images(app, f.jurorAEmail, f.binary, user = Some(0)))
        val (r, lines) =
          withLog(Every, "security.authz")(f.images(app, f.jurorAEmail, f.binary, user = Some(userId(f.jurorBEmail))))
        lines.head must contain("reason=other_users_votes")
        val imageQuery =
          "query I($r: ID!, $p: ID!, $u: ID) { image(roundId: $r, pageId: $p, userId: $u) { pageId vote { rate } } }"
        def image(as: String, page: Long, user: Option[Long] = None) =
          f.gql(app, imageQuery, as,
            Json.obj("r" -> f.binary.toString, "p" -> page.toString) ++
              user.fold(Json.obj())(u => Json.obj("u" -> u.toString)))
        (data(image(f.jurorAEmail, f.file(2)), "image") \ "vote" \ "rate").as[Int] === -1
        (data(image(f.organizerEmail, f.file(2), Some(userId(f.jurorBEmail))), "image") \ "vote" \ "rate").as[Int] === 1
        deniedAs(Every)("image", "FORBIDDEN")(image(f.jurorAEmail, f.file(2), Some(userId(f.jurorBEmail))))
        missingAs(Every)("image")(image(f.jurorAEmail, 999))
      }
    }

    "show the organizer, the admin and root a juror's list with that juror's votes; not a non-juror's, nor all jurors' yet" in {
      readApp { app =>
        val f = fixture.rounds
        forall(Seq(f.organizerEmail, f.adminEmail, f.rootEmail)) { email =>
          ratesOf(f.images(app, email, f.binary, user = Some(userId(f.jurorBEmail)))) ===
            f.files.zip(Seq(1, 1, -1, 0, 0, 0))
        }
        // their own list: they are not its jurors
        val own = f.images(app, f.organizerEmail, f.binary)
        (pageIdsOf(own), (data(own, "roundImages") \ "totalCount").as[Int]) === ((Nil, 0))
        val (notJuror, lines) =
          withLog(Every, "security.authz")(f.images(app, f.organizerEmail, f.binary, user = Some(userId(f.adminEmail))))
        (codes(notJuror), messages(notJuror), lines) === ((Seq("NOT_FOUND"), Seq("juror_not_found"), Nil))
        messages(f.images(app, f.organizerEmail, f.binary, user = Some(0))) === Seq("all_jurors_not_supported")
        ratesOf(f.images(app, f.rootEmail, f.otherRound, user = Some(userId(f.outsiderEmail)))).map(_._2) === Seq.fill(6)(
          0)
      }
    }

    "answer another contest's round, an inactive member's and a round the juror doesn't judge as NOT_FOUND, logged" in {
      readApp { app =>
        val f = fixture.rounds
        deniedAs(Every)("roundImages", "NOT_FOUND")(f.images(app, f.outsiderEmail, f.binary))
        deniedAs(Every)("roundImages", "NOT_FOUND")(
          f.images(app, f.adminEmail, f.otherRound, user = Some(userId(f.outsiderEmail))))
        deniedAs(Every)("roundImages", "NOT_FOUND")(f.images(app, f.inactiveEmail, f.binary))
        deniedAs(Every)("roundImages", "NOT_FOUND")(f.images(app, f.jurorBEmail, f.rated))
        missingAs(Every)("roundImages")(f.images(app, f.jurorAEmail, 999999))
      }
    }
  }

  "the round queries' further cases" should {

    "answer each round's checks once a request, however many aliases ask" in {
      readApp { app =>
        val f = fixture.rounds
        val query = (1 to 5).map(i => s"s$i: roundStat(roundId: ${f.binary}) { totalFiles }").mkString("{ ", " ", " }")
        val (result, lines) = withLog(Every, "security.authz")(f.gql(app, query, f.jurorAEmail))
        // one denial line for the five (the same error, its reference), no repeat count: one check
        codes(result) === Seq.fill(5)("FORBIDDEN")
        errors(result).map(e => (e \ "extensions" \ "reference").as[String]).distinct must haveSize(1)
        lines must haveSize(1)
        val many = (1 to 30).map(i => s"s$i: roundStat(roundId: ${f.binary}) { totalFiles }").mkString("{ ", " ", " }")
        messages(f.gql(app, many, f.adminEmail)) === Seq("query_too_complex")
      }
    }
  }
}
