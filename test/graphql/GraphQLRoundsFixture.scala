package graphql

import ch.qos.logback.classic.Level
import controllers.{ListOrder, RoundList, Secured, VoteFilter}
import db.scalikejdbc.Rates
import db.scalikejdbc.{Round, RoundUser, TestDb, User, UserContestJdbc}
import org.specs2.matcher.MustThrownMatchers
import play.api.Application
import play.api.libs.json.{JsArray, JsNull, JsObject, JsValue, Json}
import play.api.mvc.Result
import play.api.test.FakeRequest
import play.api.test.Helpers._
import scalikejdbc._
import testkit.AppRequests
import testkit.AppRequests.route
import testkit.LogCapture
import testkit.TestData
import testkit.TestPasswords
import testkit.Unique
import ua.org.wikimedia.wlx.jury.{Image, Vote}

import scala.concurrent.duration._
import scala.concurrent.{Await, Future}

/** The contests, accounts, rounds, files and votes that [[GraphQLRoundsSpec]] and
  * [[GraphQLRoundsReadSpec]] query, and their requests to `/api/graphql` with what they check of the
  * answers.
  */
private[graphql] object GraphQLRoundsFixture extends TestDb with MustThrownMatchers {

  // the fixture's reads, as the specs' bases' session (testkit.DbSpec)
  private implicit val s: DBSession = AutoSession

  /** The contests, accounts, rounds and files [[setUp]] made, with the requests signed in to the contest. The
    * emails are the example's own ([[Unique.email]]), the files' page ids too ([[Unique.pageIds]]).
    *
    * @param contest the contest of the rounds below, the session's: its admin, organizer, jurors A and B and the
    *   inactive ("no" role) member
    * @param otherContest another contest, the outsider's only one
    * @param binary an open binary round of jurors A and B
    * @param rated an open rated round of 1-5 stars of juror A
    * @param distributing a round being distributed, of juror A
    * @param otherRound the other contest's open round, of the outsider
    * @param files the six files, in page id order
    */
  case class Fixture(contest: Long, otherContest: Long, binary: Long, rated: Long, distributing: Long,
      otherRound: Long, files: Seq[Long], rootEmail: String, adminEmail: String, organizerEmail: String,
      jurorAEmail: String, jurorBEmail: String, outsiderEmail: String, inactiveEmail: String) {

    /** The n-th file's page id, from 1. */
    def file(n: Int): Long = files(n - 1)

    /** The ids of its accounts, which a denial's line names as the caller's `accountId` (its repeats' too), and a
      * round's refusal: a capture by them ([[testkit.LogCapture.ids]]) keeps an example's own lines.
      */
    def accountIds: Seq[Long] =
      Seq(rootEmail, adminEmail, organizerEmail, jurorAEmail, jurorBEmail, outsiderEmail, inactiveEmail).map(userId)

    def signedIn(email: String): Seq[(String, String)] = GraphQLRoundsFixture.signedIn(email, contest)

    def gql(app: Application, query: String, as: String, variables: JsObject = Json.obj())(
        implicit requests: AppRequests): Future[Result] =
      post(app, query, signedIn(as), variables = variables)

    def stat(app: Application, as: String, round: Long)(implicit requests: AppRequests): Future[Result] =
      gql(app, statQuery, as, Json.obj("id" -> round.toString))

    def images(app: Application, as: String, round: Long, user: Option[Long] = None, filter: Option[String] = None,
        order: Option[String] = None, first: Option[Int] = None, after: Option[String] = None,
        query: String = imagesQuery)(implicit requests: AppRequests): Future[Result] =
      imagesIn(app, signedIn(as), round, user, filter, order, first, after, query)
  }

  def account(email: String, root: Boolean = false): User =
    TestData.createAccount(User(email, email, password = Some(TestPasswords.secretHash), isRoot = root))

  def userId(email: String): Long = User.findByEmail(email).head.getId

  /** The contests with the ids the database assigns, the accounts, the rounds ([[Fixture]]), six files and the
    * jurors' votes:
    *  - binary: A selects the 1st and 4th file, rejects the 2nd, leaves the 3rd, 5th and 6th; B selects the 1st and
    *    2nd, rejects the 3rd, leaves the rest;
    *  - rated: A gives the 1st five stars, the 2nd three stars and the 3rd the cross, leaves the 4th to 6th.
    */
  def setUp(): Fixture = {
    val Seq(contest, otherContest) = newContests(2).map(_.getId)
    val root = account(Unique.email("root"), root = true)
    val admin = account(Unique.email("admin"))
    TestData.addMembership(admin.getId, contest, User.ADMIN_ROLE)
    val organizer = account(Unique.email("organizer"))
    TestData.addMembership(organizer.getId, contest, "organizer")
    val a = account(Unique.email("juror-a"))
    TestData.addMembership(a.getId, contest, User.JURY_ROLE)
    val b = account(Unique.email("juror-b"))
    TestData.addMembership(b.getId, contest, User.JURY_ROLE)
    val outsider = account(Unique.email("outsider"))
    TestData.addMembership(outsider.getId, otherContest, User.JURY_ROLE)
    val inactive = account(Unique.email("inactive"))
    TestData.addMembership(inactive.getId, contest, User.NO_ROLE)

    def round(contest: Long, number: Long, jurors: Seq[User], rates: Rates = Round.binaryRound,
        distributing: Boolean = false) = {
      val r = TestData.insertRound(Round(None, number, Some(s"round $number of $contest"), contest, rates = rates,
        active = !distributing, distributing = distributing))
      TestData.addRoundUsers(r, jurors.map(j => RoundUser(r.getId, j.getId, "jury", active = true)))
      if (distributing) DB.autoCommit(implicit s =>
        sql"UPDATE round SET distributing = 1 WHERE id = ${r.getId}".update.apply())
      r
    }
    val binary = round(contest, 1, Seq(a, b))
    val rated = round(contest, 2, Seq(a), rates = Round.ratesById(5))
    val distributing = round(contest, 3, Seq(a), distributing = true)
    val otherRound = round(otherContest, 1, Seq(outsider))
    val images = Unique.pageIds(6).zip(1 to 6).map { case (id, i) =>
      Image(id, s"File:Image$i.jpg", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/Image$i.jpg"),
        None, 640, 480, Some(f"80-361-${(i + 1) / 2}%04d"))
    }
    TestData.insertImages(images)
    def votes(r: Round, juror: User, rates: Seq[Int]) = images.zip(rates).map { case (image, rate) =>
      Vote(image, juror, r, rate)
    }
    TestData.insertVotes(
      votes(binary, a, Seq(1, -1, 0, 1, 0, 0)) ++ votes(binary, b, Seq(1, 1, -1, 0, 0, 0)) ++
        votes(rated, a, Seq(5, 3, -1, 0, 0, 0)) ++ votes(distributing, a, Seq.fill(6)(0)) ++
        votes(otherRound, outsider, Seq.fill(6)(0)))
    Fixture(contest, otherContest, binary.getId, rated.getId, distributing.getId, otherRound.getId,
      images.map(_.pageId), root.email, admin.email, organizer.email, a.email, b.email, outsider.email,
      inactive.email)
  }

  def signedIn(email: String, contest: Long): Seq[(String, String)] =
    Seq(Secured.UserName -> email, Secured.CurrentContestId -> contest.toString)

  def post(app: Application, query: String, session: Seq[(String, String)] = Nil,
      headers: Seq[(String, String)] = Nil, variables: JsObject = Json.obj())(
      implicit requests: AppRequests): Future[Result] = {
    val result = route(app,
      FakeRequest(POST, "/api/graphql").withHeaders(headers: _*).withSession(session: _*)
        .withJsonBody(Json.obj("query" -> query, "variables" -> variables)))
      .get
    Await.ready(result, 30.seconds)
    result
  }

  def json(result: Future[Result]): JsValue = contentAsJson(result)

  def data(result: Future[Result], field: String): JsValue = (json(result) \ "data" \ field).get

  def errors(result: Future[Result]): Seq[JsValue] =
    (json(result) \ "errors").asOpt[JsArray].fold(Seq.empty[JsValue])(_.value.toSeq)

  def codes(result: Future[Result]): Seq[String] = errors(result).map(e => (e \ "extensions" \ "code").as[String])

  def messages(result: Future[Result]): Seq[String] = errors(result).map(e => (e \ "message").as[String])

  def reference(result: Future[Result]): String = (errors(result).head \ "extensions" \ "reference").as[String]

  /** `f`'s result and the lines logged meanwhile on `name`, as `LEVEL message`: INFO lines too (round.access), whatever
    * the test config's level.
    */
  def withLog[T](whose: LogCapture.Capture, name: String)(f: => T): (T, Seq[String]) = {
    val (result, events) = whose.events(name, Level.INFO)(f)
    (result, events.map(LogCapture.leveled))
  }

  /** `field` is null with one error of `code`, whose reference is on exactly one `security.authz` line of those
    * `whose` keeps.
    */
  def deniedAs(whose: LogCapture.Capture)(field: String, code: String)(result: => Future[Result]) = {
    val (r, lines) = withLog(whose, "security.authz")(result)
    val withRef = lines.filter(_.contains(s"ref=${reference(r)}"))
    (data(r, field) === JsNull) and (codes(r) === Seq(code)) and (withRef must haveSize(1)) and
      (withRef.head must startWith("WARN"))
  }

  /** `field` is null with `NOT_FOUND`, a reference, and no denial logged (a missing resource). */
  def missingAs(whose: LogCapture.Capture)(field: String)(result: => Future[Result]) = {
    val (r, lines) = withLog(whose, "security.authz")(result)
    (data(r, field) === JsNull) and (codes(r) === Seq("NOT_FOUND")) and
      ((errors(r).head \ "extensions" \ "reference").asOpt[String] must beSome) and (lines must beEmpty)
  }

  val statQuery =
    """query S($id: ID!) { roundStat(roundId: $id) {
      |  round { id title } totalFiles selectedFiles unratedFiles rejectedFiles deletedFiles deletedFilesCounted
      |  commentsInRound commentsAllRounds noActiveJuror
      |  jurors { id fullname email status files unrated rated selected rejected } } }""".stripMargin

  /** Each juror's row of a stat, by email: (files, unrated, rated, selected, rejected, status). */
  def jurorRows(result: Future[Result]): Map[Long, (Int, Int, Option[Int], Option[Int], Option[Int], String)] =
    (data(result, "roundStat") \ "jurors").as[Seq[JsObject]].map { o =>
      (o \ "id").as[String].toLong -> ((o \ "files").as[Int], (o \ "unrated").as[Int], (o \ "rated").asOpt[Int],
        (o \ "selected").asOpt[Int], (o \ "rejected").asOpt[Int], (o \ "status").as[String])
    }.toMap

  def roundQuery(id: Long) = s"{ round(id: $id) { id contestId title kind myStatus othersVotesVisible } }"

  val imagesQuery =
    """query I($round: ID!, $user: ID, $filter: ImageFilter, $order: ImageOrder, $first: Int, $after: String) {
      |  roundImages(roundId: $round, userId: $user, filter: $filter, order: $order, first: $first, after: $after) {
      |    totalCount pageInfo { endCursor hasNextPage }
      |    nodes { pageId title width height monumentId isVideo vote { rate voted votedAt }
      |      thumbnail { url srcset width height } row: thumbnail(size: ROW) { url srcset } largeImage { src srcset fallback } } } }""".stripMargin

  /** The same list with a file's page id only: a page of 200 within the complexity budget. */
  val idsQuery =
    """query I($round: ID!, $user: ID, $filter: ImageFilter, $order: ImageOrder, $first: Int, $after: String) {
      |  roundImages(roundId: $round, userId: $user, filter: $filter, order: $order, first: $first, after: $after) {
      |    pageInfo { endCursor hasNextPage } nodes { pageId } } }""".stripMargin

  /** A page of the round's list asked in `session` ([[imagesQuery]] unless `query` says otherwise). */
  def imagesIn(app: Application, session: Seq[(String, String)], round: Long, user: Option[Long] = None,
      filter: Option[String] = None, order: Option[String] = None, first: Option[Int] = None,
      after: Option[String] = None, query: String = imagesQuery)(implicit requests: AppRequests): Future[Result] = {
    val variables = Json.obj("round" -> round.toString) ++
      user.fold(Json.obj())(u => Json.obj("user" -> u.toString)) ++
      filter.fold(Json.obj())(v => Json.obj("filter" -> v)) ++ order.fold(Json.obj())(v => Json.obj("order" -> v)) ++
      first.fold(Json.obj())(v => Json.obj("first" -> v)) ++ after.fold(Json.obj())(v => Json.obj("after" -> v))
    post(app, query, session, variables = variables)
  }

  def nodes(result: Future[Result]): Seq[JsObject] = (data(result, "roundImages") \ "nodes").as[Seq[JsObject]]

  def pageIdsOf(result: Future[Result]): Seq[Long] = nodes(result).map(o => (o \ "pageId").as[String].toLong)

  def ratesOf(result: Future[Result]): Seq[(Long, Int)] =
    nodes(result).map(o => (o \ "pageId").as[String].toLong -> (o \ "vote" \ "rate").as[Int])

  def pageInfo(result: Future[Result]): (Option[String], Boolean) = {
    val info = data(result, "roundImages") \ "pageInfo"
    ((info \ "endCursor").asOpt[String], (info \ "hasNextPage").as[Boolean])
  }

  /** The paging round and its files, in page id order. */
  case class Paging(round: Round, files: Seq[Long])

  /** A rated round (1-5 stars) of juror A in the fixture's contest, 13 files of their own: monument ids in threes,
    * two files (the 4th and 9th) with none, rates with ties, vote times with ties (some untimed).
    */
  def pagingRound(f: Fixture): Paging = {
    val a = User.findByEmail(f.jurorAEmail).head
    val round =
      TestData.insertRound(Round(None, 4, Some("paging"), f.contest, rates = Round.ratesById(5), active = true))
    TestData.addRoundUsers(round, Seq(RoundUser(round.getId, a.getId, "jury", active = true)))
    val files = Unique.pageIds(13).zipWithIndex.map { case (id, i) =>
      Image(id, s"File:P${101 + i}.jpg", None, None, 800, 600,
        if (i == 3 || i == 8) None else Some(f"80-361-${i / 3}%04d"))
    }
    TestData.insertImages(files)
    val rates = Seq(5, 5, 3, 0, 3, 5, -1, 0, 0, 3, 5, -1, 0)
    TestData.insertVotes(files.zip(rates).map { case (image, rate) => Vote(image, a, round, rate) })
    val ids = files.map(_.pageId)
    // the n-th files, from 1
    def pages(ns: Int*) = ns.map(n => ids(n - 1))
    def at(time: String, files: Seq[Long]) = DB.autoCommit(implicit s =>
      sql"UPDATE vote SET voted_at = TIMESTAMP($time) WHERE round_id = ${round.getId} AND page_id IN ($files)".update.apply())
    at("2026-11-01 10:00:00.123", pages(1, 2, 5))
    at("2026-11-02 10:00:00.456", pages(3, 6))
    at("2026-11-03 10:00:00", pages(7, 10))
    val untimed = pages(11, 12)
    DB.autoCommit(implicit s =>
      sql"UPDATE vote SET voted_at = NULL WHERE round_id = ${round.getId} AND page_id IN ($untimed)".update.apply())
    Paging(round, ids)
  }

  /** The juror's whole list as the galleries read it (one query, no paging). */
  def wholeList(round: Round, juror: Long, filter: VoteFilter, order: ListOrder)(
      implicit s: DBSession): Seq[Long] =
    RoundList(round, juror, filter = filter, order = order).query.list().map(_.pageId)

  /** [[GraphQLRoundsReadSpec]]'s fixture: [[Fixture]], the paging round ([[pagingRound]]) and `big`, a rated
    * round of juror A in the fixture's contest with 80 files.
    */
  case class WithPaging(rounds: Fixture, paging: Paging, big: Round)
}
