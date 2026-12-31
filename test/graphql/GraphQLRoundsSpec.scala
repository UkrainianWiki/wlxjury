package graphql

import controllers.{ListOrder, Secured, VoteFilter}
import db.scalikejdbc.{Round, RoundUser, User, UserContestJdbc}
import org.specs2.execute.{Failure, FailureException}
import play.api.Application
import play.api.libs.json.{JsArray, JsNull, JsObject, JsString, JsValue, Json}
import play.api.mvc.Result
import scalikejdbc._
import services.ApiTokenService
import services.distribution.{RoundDistributionHandler, RoundRebalanceHandler}
import services.jobs.{JobJdbc, NewJob}
import services.series.{ContestSeries, SeriesAdmins}
import testkit.LogCapture
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{Image, Vote}

import java.time.Year
import java.util.Base64
import scala.concurrent.Future

/** GraphQL's round queries through the router, as served (plan §6, slices 2 and 3), the examples that
  * change votes, rounds or memberships, or ask with a token (which writes its `last_used_at`):
  * `round(id)`, `roundStat(roundId)`, `roundImages` and `image` with a juror stopped, the
  * conflict-of-interest rule, a retired contest, a deleted round, a stopped or paused round, a cursor
  * after votes changed, a cursor refused and the page size clamped, and a series grant from a session
  * and a token. The examples that only read are [[GraphQLRoundsReadSpec]]'s.
  */
class GraphQLRoundsSpec extends ScopedAppDbSpec {

  /** The lines that name one of these accounts: a denial's line and its repeats (`authorization_denied_repeated`)
    * name the caller's `accountId`, a round's refusal (`round_access_refused`) its `accountId` too, so that an
    * example's count of the lines with its denial's reference, or of none, is of its own lines.
    */
  private def mine(accounts: Seq[Long]): LogCapture.Capture = LogCapture.ids(accounts = accounts)

  import GraphQLRoundsFixture.{
    account,
    codes,
    data,
    deniedAs,
    errors,
    idsQuery,
    imagesIn,
    imagesQuery,
    jurorRows,
    messages,
    missingAs,
    pageIdsOf,
    pageInfo,
    pagingRound,
    post,
    ratesOf,
    roundQuery,
    setUp,
    statQuery,
    userId,
    wholeList,
    withLog
  }

  private def asToken(app: Application, user: User, query: String, variables: JsObject = Json.obj()): Future[Result] =
    post(app, query, headers = Seq(AUTHORIZATION -> s"Bearer ${TestData.createApiToken(user.getId, "cli", Some(90))}"),
      variables = variables)

  private val imageQuery =
    "query I($r: ID!, $p: ID!, $u: ID) { image(roundId: $r, pageId: $p, userId: $u) { pageId vote { rate } } }"

  "roundStat" should {

    "show a juror stopped on the round as STOPPED, and a round with no juror who can vote" in {
      testDbApp { app =>
        val f = setUp()
        sql"UPDATE round_user SET active = FALSE WHERE round_id = ${f.rated}".update.apply()
        val result = f.stat(app, f.organizerEmail, f.rated)
        jurorRows(result).values.map(_._6).toSeq === Seq("STOPPED")
        (data(result, "roundStat") \ "noActiveJuror").as[Boolean] === true
      }
    }

    "apply the conflict-of-interest rule: an organizer who is a juror of the open round sees others' progress, not their votes" in {
      testDbApp { app =>
        val f = setUp()
        val organizer = User.findByEmail(f.organizerEmail).head
        TestData.addRoundUsers(Round.findById(f.binary).get,
          Seq(RoundUser(f.binary, organizer.getId, "organizer", active = true)))
        TestData.insertVotes(
          Seq(Vote(f.file(1), organizer.getId, f.binary, 1), Vote(f.file(2), organizer.getId, f.binary, 0)))
        val (a, b) = (userId(f.jurorAEmail), userId(f.jurorBEmail))
        val open = f.stat(app, f.organizerEmail, f.binary)
        jurorRows(open) === Map(
          a -> ((6, 3, None, None, None, "ACTIVE")),
          b -> ((6, 3, None, None, None, "ACTIVE")),
          organizer.getId -> ((2, 1, None, Some(1), Some(0), "ACTIVE")))
        (data(open, "roundStat") \ "selectedFiles").toOption must beSome(JsNull: JsValue)
        // once the round is stopped, the rule no longer applies
        sql"UPDATE round SET active = FALSE WHERE id = ${f.binary}".update.apply()
        jurorRows(f.stat(app, f.organizerEmail, f.binary))(a) === ((6, 3, None, Some(2), Some(1), "ACTIVE"))
      }
    }

    "answer another contest's round, an inactive member's and a missing round as NOT_FOUND, the denials logged" in {
      testDbApp { app =>
        val f = setUp()
        val own = mine(f.accountIds)
        deniedAs(own)("roundStat", "NOT_FOUND")(f.stat(app, f.outsiderEmail, f.binary))
        deniedAs(own)("roundStat", "NOT_FOUND")(f.stat(app, f.adminEmail, f.otherRound))
        deniedAs(own)("roundStat", "NOT_FOUND")(f.stat(app, f.inactiveEmail, f.binary))
        missingAs(own)("roundStat")(f.stat(app, f.adminEmail, 999999))
        missingAs(own)("roundStat")(f.gql(app, statQuery, f.adminEmail, Json.obj("id" -> "x")))
        // a deleted round is a missing one
        sql"UPDATE round SET deleted_at = NOW() WHERE id = ${f.rated}".update.apply()
        missingAs(own)("roundStat")(f.stat(app, f.adminEmail, f.rated))
      }
    }
  }

  "round(id)" should {

    "keep a stopped juror's round, STOPPED" in {
      testDbApp { app =>
        val f = setUp()
        sql"UPDATE round_user SET active = FALSE WHERE round_id = ${f.binary} AND user_id = ${userId(f.jurorBEmail)}".update.apply()
        (data(f.gql(app, roundQuery(f.binary), f.jurorBEmail), "round") \ "myStatus").as[String] === "STOPPED"
      }
    }
  }

  "a series admin" should {

    /** Series A with this year's contest `now`, where `seriesAdmin`'s grant makes them a derived Admin;
      * a round `free` of nobody and a round `coi` they judge, open (conflict of interest).
      */
    case class Series(seriesAdmin: User, juror: User, free: Long, coi: Long)

    def seriesSetUp(): Series = {
      val thisYear = Year.now().getValue
      val root = account(Unique.email("root"), root = true)
      val seriesId = ContestSeries.createSeriesTx(Unique.name("Nepal"), Some("wlm"), Some("Nepal"), None, root.getId)
        .toOption.get
      val now = TestData.insertContest("Wiki Loves Monuments", thisYear, "Nepal").getId
      ContestSeries.setSeries(now, Some(seriesId), root.getId, None)
      val seriesAdmin = account(Unique.email("seriesadmin"))
      TestData.addMembership(seriesAdmin.getId, now, "organizer")
      SeriesAdmins.grant(root, seriesId, seriesAdmin.getId, None, None).toOption.get
      TestData.removeMembership(seriesAdmin.getId, now)
      val juror = account(Unique.email("juror-a"))
      TestData.addMembership(juror.getId, now, User.JURY_ROLE)
      def round(number: Long, jurors: Seq[User]) = {
        val r = TestData.insertRound(Round(None, number, Some(s"round $number"), now, active = true))
        TestData.addRoundUsers(r, jurors.map(j => RoundUser(r.getId, j.getId, "jury", active = true)))
        r
      }
      val free = round(1, Seq(juror))
      val coi = round(2, Seq(seriesAdmin, juror))
      val images = Unique.pageIds(3).zip(1 to 3).map { case (id, i) =>
        Image(id, s"File:S$i.jpg", None, None, 640, 480, None)
      }
      TestData.insertImages(images)
      TestData.insertVotes(images.flatMap(i =>
        Seq(Vote(i, juror, free, 1), Vote(i, juror, coi, -1),
          Vote(i, seriesAdmin, coi, 0))))
      Series(seriesAdmin, juror, free.getId, coi.getId)
    }

    "see a round's statistics from a session (derived Admin), its own votes only where they judge the open round" in {
      testDbApp { app =>
        val s = seriesSetUp()
        val session = Seq(Secured.UserName -> s.seriesAdmin.email)
        val free = post(app, statQuery, session, variables = Json.obj("id" -> s.free.toString))
        errors(free) must beEmpty
        (data(free, "roundStat") \ "jurors").as[Seq[JsObject]].map(o => (o \ "selected").asOpt[Int]) === Seq(Some(3))
        val coi = post(app, statQuery, session, variables = Json.obj("id" -> s.coi.toString))
        // the series admin has no membership row: the page's table, like this, lists the contest's members
        jurorRows(coi) === Map(s.juror.getId -> ((3, 0, None, None, None, "ACTIVE")))
        (data(post(app, roundQuery(s.free), session), "round") \ "othersVotesVisible").as[Boolean] === true
      }
    }

    "get no series reach through a personal token: NOT_FOUND, logged" in {
      testDbApp { app =>
        val s = seriesSetUp()
        val own = mine(Seq(s.seriesAdmin.getId, s.juror.getId))
        deniedAs(own)("roundStat", "NOT_FOUND")(
          asToken(app, s.seriesAdmin, statQuery, Json.obj("id" -> s.free.toString)))
        deniedAs(own)("round", "NOT_FOUND")(asToken(app, s.seriesAdmin, roundQuery(s.free)))
      }
    }
  }

  "roundImages" should {

    "continue after a page's last file where it was when the page was read, whatever votes came after" in {
      testDbApp { app =>
        val f = setUp()
        val round = pagingRound(f).round
        val a = userId(f.jurorAEmail)
        // by rate: the page's last file voted down after the page was read
        val before = wholeList(round, a, VoteFilter.All, ListOrder.ByRate)
        val page1 = f.images(app, f.jurorAEmail, round.getId, order = Some("RATE"), first = Some(4), query = idsQuery)
        pageIdsOf(page1) === before.take(4)
        sql"UPDATE vote SET rate = -1 WHERE round_id = ${round.getId} AND page_id = ${before(3)}".update.apply()
        // the next pages up to the last: each with a page of files and a new cursor while there are more, at most
        // one request per file of the round and one more (a cursor that doesn't advance fails, never loops)
        def rest(after: Option[String], order: String, filter: Option[String] = None): Seq[Long] = {
          val bound = before.size + 1
          // fails the example here, ending the loop
          def stop(why: String): Nothing = throw FailureException(Failure(why))
          var cursor = after
          val ids = Seq.newBuilder[Long]
          var more = true
          var requests = 0
          while (more) {
            requests += 1
            if (requests > bound) stop(s"more than $bound requests: the cursor never reached the last page")
            val r = f.images(app, f.jurorAEmail, round.getId, order = Some(order), filter = filter, first = Some(3),
              after = cursor,
              query = idsQuery)
            val page = pageIdsOf(r)
            ids ++= page
            val (end, hasNext) = pageInfo(r)
            if (hasNext && (page.isEmpty || end.isEmpty || end == cursor))
              stop(s"a page with more after it gave no file or no new cursor (after $cursor: $page, $end)")
            cursor = end
            more = hasNext
          }
          ids.result()
        }
        // nothing skipped; the moved file not on the next page, but again at its new place further on (a client
        // drops a page id it already shows, as the web gallery's script does): the list as it is now, less the
        // page's files before it
        val moved = before(3)
        val now = wholeList(round, a, VoteFilter.All, ListOrder.ByRate)
        val continued = rest(pageInfo(page1)._1, "RATE")
        now.indexOf(moved) must be_>(3)
        continued === now.filterNot(before.take(3).contains)
        continued.take(3) must not(contain(moved))
        continued.count(_ == moved) === 1

        // the unrated tab: its first page voted, the next page starts at the next unrated file
        val unrated = wholeList(round, a, VoteFilter.Unrated, ListOrder.FileOrder)
        val u1 = f.images(app, f.jurorAEmail, round.getId, filter = Some("UNRATED"), first = Some(2), query = idsQuery)
        pageIdsOf(u1) === unrated.take(2)
        sql"UPDATE vote SET rate = 4 WHERE round_id = ${round.getId} AND page_id IN (${unrated.take(2)})".update.apply()
        rest(pageInfo(u1)._1, "FILE", Some("UNRATED")) === unrated.drop(2)
      }
    }

    "refuse a cursor that is no cursor, or one of another list, and clamp the page size to 1..200" in {
      testDbApp { app =>
        val f = setUp()
        val round = pagingRound(f).round
        // each refusal of a cursor of another list here proves one field roundImages passes to ImageCursor.decode
        // (ImageCursorUnitSpec has the rule's cases)
        val garbage = f.images(app, f.jurorAEmail, round.getId, after = Some("garbage"))
        messages(garbage) === Seq("bad_cursor")
        codes(garbage) === Seq("BAD_INPUT")
        val fileCursor = pageInfo(f.images(app, f.jurorAEmail, round.getId, first = Some(2), query = idsQuery))._1.get
        // another order: by rate has more columns than file order; by vote time the other way the same ones, so only
        // the order the cursor names refuses it
        messages(f.images(app, f.jurorAEmail, round.getId, order = Some("RATE"), after = Some(fileCursor))) === Seq(
          "bad_cursor")
        val latestCursor =
          pageInfo(
            f.images(app, f.jurorAEmail, round.getId, order = Some("LATEST_VOTE"), first = Some(2), query = idsQuery))
            ._1.get
        messages(f.images(app, f.jurorAEmail, round.getId, order = Some("OLDEST_VOTE"), after = Some(latestCursor))) ===
          Seq("bad_cursor")
        messages(f.images(app, f.jurorAEmail, round.getId, filter = Some("UNRATED"), after = Some(fileCursor))) === Seq(
          "bad_cursor")
        // another round's list of the same juror, order and tab
        val otherRound = f.images(app, f.jurorAEmail, f.rated, after = Some(fileCursor))
        messages(otherRound) === Seq("bad_cursor")
        codes(otherRound) === Seq("BAD_INPUT")
        // another juror's list
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, userId(f.jurorBEmail), "jury", active = true)))
        messages(
          f.images(app, f.organizerEmail, round.getId, user = Some(userId(f.jurorBEmail)),
            after = Some(fileCursor))) ===
          Seq("bad_cursor")
        // a cursor of the juror's list, its values tampered: another slice of the same list, never an error
        val tampered = {
          val json = Json.parse(Base64.getUrlDecoder.decode(fileCursor)).as[JsObject]
          val k = (json \ "k").as[JsArray].value.toSeq
          Base64.getUrlEncoder.withoutPadding.encodeToString(
            Json.stringify(json ++ Json.obj("k" -> (Seq(JsString("80-361-0002' OR 1=1 --")) ++ k.tail))).getBytes(
              "UTF-8"))
        }
        val slice = f.images(app, f.jurorAEmail, round.getId, after = Some(tampered), query = idsQuery)
        errors(slice) must beEmpty
        val list = wholeList(round, userId(f.jurorAEmail), VoteFilter.All, ListOrder.FileOrder).toSet
        pageIdsOf(slice).filterNot(list) must beEmpty
        pageIdsOf(f.images(app, f.jurorAEmail, round.getId, first = Some(0), query = idsQuery)) must haveSize(1)
        // more files than the cap: a page asked of 1000 is 200, with more after it, the rest on the next
        val juror = User.findByEmail(f.jurorAEmail).head
        val large =
          TestData.insertRound(Round(None, 6, Some("large"), f.contest, rates = Round.ratesById(5), active = true))
        TestData.addRoundUsers(large, Seq(RoundUser(large.getId, juror.getId, "jury", active = true)))
        val total = RoundQueries.MaxImagePage + 5
        val files = Unique.pageIds(total).zip(1 to total).map { case (id, i) =>
          Image(id, s"File:L$i.jpg", None, None, 800, 600, Some(f"80-361-$i%04d"))
        }
        TestData.insertImages(files)
        TestData.insertVotes(files.map(image => Vote(image, juror, large, 0)))
        val big = f.images(app, f.jurorAEmail, large.getId, first = Some(1000), query = idsQuery)
        val next =
          f.images(app, f.jurorAEmail, large.getId, first = Some(1000), after = pageInfo(big)._1, query = idsQuery)
        (RoundQueries.MaxImagePage === 200) and (GraphQLSchema.MaxPageSize === 200) and
          ((pageIdsOf(big).size, pageInfo(big)._2) === ((200, true))) and
          ((pageIdsOf(next).size, pageInfo(next)._2) === ((5, false))) and
          ((pageIdsOf(big) ++ pageIdsOf(next)).distinct.size === total)
      }
    }
  }

  "roundImages and image, who sees what" should {

    "apply the conflict-of-interest rule: an organizer who is a juror of the open round gets their own votes only" in {
      testDbApp { app =>
        val f = setUp()
        val own = mine(f.accountIds)
        val organizer = User.findByEmail(f.organizerEmail).head
        TestData.addRoundUsers(Round.findById(f.binary).get,
          Seq(RoundUser(f.binary, organizer.getId, "organizer", active = true)))
        TestData.insertVotes(Seq(Vote(f.file(1), organizer.getId, f.binary, 1)))
        ratesOf(f.images(app, f.organizerEmail, f.binary)) === Seq(f.file(1) -> 1)
        deniedAs(own)("roundImages", "FORBIDDEN")(
          f.images(app, f.organizerEmail, f.binary, user = Some(userId(f.jurorAEmail))))
        sql"UPDATE round SET active = FALSE WHERE id = ${f.binary}".update.apply()
        ratesOf(f.images(app, f.organizerEmail, f.binary, user = Some(userId(f.jurorAEmail)))).size === 6
      }
    }

    "answer a stopped juror and a juror of a round being created with CONFLICT round_closed and the state, not a denial" in {
      testDbApp { app =>
        val f = setUp()
        val own = mine(f.accountIds)
        sql"UPDATE round_user SET active = FALSE WHERE round_id = ${f.binary} AND user_id = ${userId(f.jurorBEmail)}".update.apply()
        def state(as: String, round: Long) = {
          val ((r, authz), access) =
            withLog(own, "round.access")(withLog(own, "security.authz")(f.images(app, as, round)))
          (data(r, "roundImages") === JsNull) and (codes(r) === Seq("CONFLICT")) and
            (messages(r) === Seq("round_closed")) and
            (authz must beEmpty) and (access must haveSize(1)) and
            ((errors(r).head \ "extensions" \ "reason").as[String] must beOneOf("juror_stopped", "round_distributing"))
        }
        state(f.jurorBEmail, f.binary)
        (errors(f.images(app, f.jurorBEmail, f.binary)).head \ "extensions" \ "reason").as[String] === "juror_stopped"
        state(f.jurorAEmail, f.distributing)
        (errors(f.images(app, f.jurorAEmail, f.distributing)).head \ "extensions" \ "reason").as[
          String] === "round_distributing"
      }
    }
  }

  "the round queries' further cases" should {

    "answer a retired contest's round as NOT_FOUND to its admin (logged), not to root" in {
      testDbApp { app =>
        val f = setUp()
        val own = mine(f.accountIds)
        sql"UPDATE contest_jury SET retired_at = NOW(3) WHERE id = ${f.contest}".update.apply()
        val a = Some(userId(f.jurorAEmail))
        deniedAs(own)("round", "NOT_FOUND")(f.gql(app, roundQuery(f.binary), f.adminEmail))
        deniedAs(own)("roundStat", "NOT_FOUND")(f.stat(app, f.adminEmail, f.binary))
        deniedAs(own)("roundImages", "NOT_FOUND")(f.images(app, f.adminEmail, f.binary, user = a))
        deniedAs(own)("roundImages", "NOT_FOUND")(f.images(app, f.jurorAEmail, f.binary))
        (data(f.gql(app, roundQuery(f.binary), f.rootEmail), "round") \ "id").as[String] === f.binary.toString
        (data(f.stat(app, f.rootEmail, f.binary), "roundStat") \ "totalFiles").as[Int] === 6
        ratesOf(f.images(app, f.rootEmail, f.binary, user = a)).size === 6
      }
    }

    "answer a deleted round as a missing one to round(id), roundImages and image" in {
      testDbApp { app =>
        val f = setUp()
        val own = mine(f.accountIds)
        sql"UPDATE round SET deleted_at = NOW() WHERE id = ${f.binary}".update.apply()
        missingAs(own)("round")(f.gql(app, roundQuery(f.binary), f.adminEmail))
        missingAs(own)("roundImages")(f.images(app, f.jurorAEmail, f.binary))
        missingAs(own)("roundImages")(f.images(app, f.adminEmail, f.binary, user = Some(userId(f.jurorAEmail))))
        missingAs(own)("image")(
          f.gql(app, imageQuery, f.jurorAEmail, Json.obj("r" -> f.binary.toString, "p" -> f.file(1).toString)))
      }
    }

    "tell a juror of a stopped round round_stopped, and of a round paused by a job round_paused, from both queries" in {
      testDbApp { app =>
        val f = setUp()
        sql"UPDATE round SET active = FALSE WHERE id = ${f.binary}".update.apply()
        def reasons(result: Future[Result]) =
          (codes(result), messages(result), errors(result).map(e => (e \ "extensions" \ "reason").as[String]))
        reasons(f.images(app, f.jurorAEmail, f.binary)) === ((Seq("CONFLICT"), Seq("round_closed"), Seq("round_stopped")))
        reasons(
          f.gql(app, imageQuery, f.jurorAEmail, Json.obj("r" -> f.binary.toString, "p" -> f.file(1).toString))) ===
          ((Seq("CONFLICT"), Seq("round_closed"), Seq("round_stopped")))
        // the organisers see a stopped round's files
        ratesOf(f.images(app, f.organizerEmail, f.binary, user = Some(userId(f.jurorAEmail)))).size === 6

        // the rated round paused by a rebalance: frozen while open, the job holding its key
        val rated = Round.findById(f.rated).get
        DB.localTx { s => Round.freeze(Seq(f.rated))(s) }
        JobJdbc.insert(
          NewJob(RoundRebalanceHandler.Kind,
            Some(rated.contestId), Some("round"), rated.id,
            Some(RoundDistributionHandler.dedupeKey(f.rated)),
            params = Json.obj("roundId" -> f.rated, "add" -> userId(f.jurorBEmail)),
            state = Json.obj("frozen" -> Seq(f.rated))),
          owner = None)(AutoSession)
        reasons(f.images(app, f.jurorAEmail, f.rated)) === ((Seq("CONFLICT"), Seq("round_closed"), Seq("round_paused")))
        reasons(f.gql(app, imageQuery, f.jurorAEmail, Json.obj("r" -> f.rated.toString, "p" -> f.file(1).toString))) ===
          ((Seq("CONFLICT"), Seq("round_closed"), Seq("round_paused")))
        ratesOf(f.images(app, f.organizerEmail, f.rated, user = Some(userId(f.jurorAEmail)))).size === 6
      }
    }

    "apply the conflict-of-interest rule to root as a juror of the open round, and to image" in {
      testDbApp { app =>
        val f = setUp()
        val own = mine(f.accountIds)
        val root = User.findByEmail(f.rootEmail).head
        val organizer = User.findByEmail(f.organizerEmail).head
        TestData.addRoundUsers(Round.findById(f.binary).get,
          Seq(RoundUser(f.binary, root.getId, "jury", active = true),
            RoundUser(f.binary, organizer.getId, "organizer", active = true)))
        TestData.insertVotes(Seq(Vote(f.file(1), root.getId, f.binary, -1), Vote(f.file(1), organizer.getId, f.binary, 1)))
        val a = userId(f.jurorAEmail)
        ratesOf(f.images(app, f.rootEmail, f.binary)) === Seq(f.file(1) -> -1)
        deniedAs(own)("roundImages", "FORBIDDEN")(f.images(app, f.rootEmail, f.binary, user = Some(a)))
        def image(as: String, user: Option[Long]) = f.gql(app, imageQuery, as,
          Json.obj("r" -> f.binary.toString, "p" -> f.file(1).toString) ++ user.fold(Json.obj())(u =>
            Json.obj("u" -> u.toString)))
        (data(image(f.organizerEmail, None), "image") \ "vote" \ "rate").as[Int] === 1
        deniedAs(own)("image", "FORBIDDEN")(image(f.organizerEmail, Some(a)))
        deniedAs(own)("image", "FORBIDDEN")(image(f.rootEmail, Some(a)))
        // the round's statistics: their own row's votes only
        (data(f.stat(app, f.rootEmail, f.binary), "roundStat") \ "selectedFiles").toOption must beSome(JsNull: JsValue)
        // a juror stopped on the round: image tells the state too
        sql"UPDATE round_user SET active = FALSE WHERE round_id = ${f.binary} AND user_id = ${userId(f.jurorBEmail)}".update.apply()
        val stopped = image(f.jurorBEmail, None)
        (codes(stopped), (errors(stopped).head \ "extensions" \ "reason").as[String]) === (("CONFLICT" :: Nil,
          "juror_stopped"))
      }
    }
  }

  "a series admin's roundImages" should {

    "follow the derived Admin role from a session, own votes only in the open round they judge; nothing from a token" in {
      testDbApp { app =>
        val root = account(Unique.email("root"), root = true)
        val thisYear = Year.now().getValue
        val seriesId =
          ContestSeries.createSeriesTx(Unique.name("Nepal"), Some("wlm"), Some("Nepal"), None, root.getId)
            .toOption.get
        val now = TestData.insertContest("Wiki Loves Monuments", thisYear, "Nepal").getId
        ContestSeries.setSeries(now, Some(seriesId), root.getId, None)
        val seriesAdmin = account(Unique.email("seriesadmin"))
        TestData.addMembership(seriesAdmin.getId, now, "organizer")
        SeriesAdmins.grant(root, seriesId, seriesAdmin.getId, None, None).toOption.get
        TestData.removeMembership(seriesAdmin.getId, now)
        val juror = account(Unique.email("juror-a"))
        TestData.addMembership(juror.getId, now, User.JURY_ROLE)
        def round(number: Long, jurors: Seq[User]) = {
          val r = TestData.insertRound(Round(None, number, Some(s"round $number"), now, active = true))
          TestData.addRoundUsers(r, jurors.map(j => RoundUser(r.getId, j.getId, "jury", active = true)))
          r
        }
        val free = round(1, Seq(juror))
        val coi = round(2, Seq(seriesAdmin, juror))
        val files = Unique.pageIds(3).zip(1 to 3).map { case (id, i) =>
          Image(id, s"File:S$i.jpg", None, None, 640, 480, None)
        }
        TestData.insertImages(files)
        TestData.insertVotes(files.flatMap(i =>
          Seq(Vote(i, juror, free, 1), Vote(i, juror, coi, -1),
            Vote(i, seriesAdmin, coi, 0))))
        val session = Seq(Secured.UserName -> seriesAdmin.email, Secured.CurrentContestId -> now.toString)
        ratesOf(imagesIn(app, session, free.getId, user = Some(juror.getId))).map(_._2) === Seq(1, 1, 1)
        ratesOf(imagesIn(app, session, coi.getId)).map(_._2) === Seq(0, 0, 0)
        val own = mine(Seq(seriesAdmin.getId, juror.getId))
        deniedAs(own)("roundImages", "FORBIDDEN")(imagesIn(app, session, coi.getId, user = Some(juror.getId)))
        val token = Seq(AUTHORIZATION -> s"Bearer ${TestData.createApiToken(seriesAdmin.getId, "cli", Some(90))}")
        deniedAs(own)("roundImages", "NOT_FOUND")(post(app, imagesQuery, headers = token,
          variables = Json.obj("round" -> free.getId.toString, "user" -> juror.getId.toString)))
      }
    }
  }
}
