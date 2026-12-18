package graphql

import controllers.{ListOrder, RoundList, Secured, VoteFilter}
import db.scalikejdbc.{Round, RoundUser, TestDb, User, UserContestJdbc}
import org.intracer.wmua.{Image, Vote}
import org.specs2.matcher.MustThrownMatchers
import play.api.Application
import play.api.libs.json.{JsArray, JsNull, JsObject, JsValue, Json}
import play.api.mvc.Result
import play.api.test.FakeRequest
import play.api.test.Helpers._
import scalikejdbc._
import testkit.TestData

import scala.concurrent.duration._
import scala.concurrent.{Await, Future}
import scala.jdk.CollectionConverters._

/** The contests, accounts, rounds, files and votes that [[GraphQLRoundsSpec]] and
  * [[GraphQLRoundsReadSpec]] query, and their requests to `/api/graphql` with what they check of the
  * answers.
  */
private[graphql] object GraphQLRoundsFixture extends TestDb with MustThrownMatchers {

  val rootEmail = "root@example.com"
  val adminEmail = "admin@example.com" // admin of 10
  val organizerEmail = "organizer@example.com" // organizer of 10
  val jurorAEmail = "juror-a@example.com" // juror of 10: the binary, rated and distributing rounds
  val jurorBEmail = "juror-b@example.com" // juror of 10: the binary round
  val outsiderEmail = "outsider@example.com" // juror of 20 only
  val inactiveEmail = "inactive@example.com" // "no" role in 10

  /** Rounds: in 10 an open binary round (jurors A and B), an open rated round of 1-5 stars (A), a round
    * being distributed (A); in 20 an open round (the outsider).
    */
  case class Fixture(binary: Long, rated: Long, distributing: Long, other20: Long)

  def account(email: String, root: Boolean = false): User =
    TestData.createAccount(User(email, email, password = Some(testkit.TestPasswords.secretHash), isRoot = root))

  def userId(email: String): Long = User.findByEmail(email).head.getId

  /** The accounts above, the rounds, files 1..6 and the jurors' votes:
    *  - binary: A selects 1 and 4, rejects 2, leaves 3, 5 and 6; B selects 1 and 2, rejects 3, leaves the rest;
    *  - rated: A gives 1 five stars, 2 three stars and 3 the cross, leaves 4 to 6.
    */
  def setUp(): Fixture = {
    createContests(10, 20)
    account(rootEmail, root = true)
    val admin = account(adminEmail)
    UserContestJdbc.createMembership(admin.getId, 10, User.ADMIN_ROLE)
    UserContestJdbc.createMembership(account(organizerEmail).getId, 10, "organizer")
    val a = account(jurorAEmail)
    UserContestJdbc.createMembership(a.getId, 10, User.JURY_ROLE)
    val b = account(jurorBEmail)
    UserContestJdbc.createMembership(b.getId, 10, User.JURY_ROLE)
    val outsider = account(outsiderEmail)
    UserContestJdbc.createMembership(outsider.getId, 20, User.JURY_ROLE)
    UserContestJdbc.createMembership(account(inactiveEmail).getId, 10, User.NO_ROLE)

    def round(contest: Long, number: Long, jurors: Seq[User], rates: db.scalikejdbc.Rates = Round.binaryRound,
        distributing: Boolean = false) = {
      val r = Round.create(Round(None, number, Some(s"round $number of $contest"), contest, rates = rates,
        active = !distributing, distributing = distributing))
      r.addUsers(jurors.map(j => RoundUser(r.getId, j.getId, "jury", active = true)))
      if (distributing) DB.autoCommit(implicit s =>
        sql"UPDATE round SET distributing = 1 WHERE id = ${r.getId}".update.apply())
      r
    }
    val binary = round(10, 1, Seq(a, b))
    val rated = round(10, 2, Seq(a), rates = Round.ratesById(5))
    val distributing = round(10, 3, Seq(a), distributing = true)
    val other20 = round(20, 1, Seq(outsider))
    val images = (1 to 6).map(i =>
      Image(i.toLong, s"File:Image$i.jpg", Some(s"https://upload.wikimedia.org/wikipedia/commons/a/ab/Image$i.jpg"),
        None, 640, 480, Some(f"80-361-${(i + 1) / 2}%04d")))
    imageDao.batchInsert(images)
    def votes(r: Round, juror: User, rates: Seq[Int]) = images.zip(rates).map { case (image, rate) =>
      Vote(image, juror, r, rate)
    }
    selectionDao.batchInsert(
      votes(binary, a, Seq(1, -1, 0, 1, 0, 0)) ++ votes(binary, b, Seq(1, 1, -1, 0, 0, 0)) ++
        votes(rated, a, Seq(5, 3, -1, 0, 0, 0)) ++ votes(distributing, a, Seq.fill(6)(0)) ++
        votes(other20, outsider, Seq.fill(6)(0)))
    Fixture(binary.getId, rated.getId, distributing.getId, other20.getId)
  }

  def signedIn(email: String, contest: Long = 10): Seq[(String, String)] =
    Seq(Secured.UserName -> email, Secured.CurrentContestId -> contest.toString)

  def post(app: Application, query: String, session: Seq[(String, String)] = Nil,
      headers: Seq[(String, String)] = Nil, variables: JsObject = Json.obj()): Future[Result] = {
    val result = route(app,
      FakeRequest(POST, "/api/graphql").withHeaders(headers: _*).withSession(session: _*)
        .withJsonBody(Json.obj("query" -> query, "variables" -> variables)))
      .get
    Await.ready(result, 30.seconds)
    result
  }

  def gql(app: Application, query: String, as: String, variables: JsObject = Json.obj()): Future[Result] =
    post(app, query, signedIn(as), variables = variables)

  def json(result: Future[Result]): JsValue = contentAsJson(result)

  def data(result: Future[Result], field: String): JsValue = (json(result) \ "data" \ field).get

  def errors(result: Future[Result]): Seq[JsValue] =
    (json(result) \ "errors").asOpt[JsArray].fold(Seq.empty[JsValue])(_.value.toSeq)

  def codes(result: Future[Result]): Seq[String] = errors(result).map(e => (e \ "extensions" \ "code").as[String])

  def messages(result: Future[Result]): Seq[String] = errors(result).map(e => (e \ "message").as[String])

  def reference(result: Future[Result]): String = (errors(result).head \ "extensions" \ "reference").as[String]

  def logger(name: String) =
    org.slf4j.LoggerFactory.getLogger(name).asInstanceOf[ch.qos.logback.classic.Logger]

  /** `f`'s result and the lines logged meanwhile on `name`. */
  def withLog[T](name: String)(f: => T): (T, Seq[String]) = {
    val log = logger(name)
    val level = log.getLevel
    // INFO lines too (round.access), whatever the test config's level
    log.setLevel(ch.qos.logback.classic.Level.INFO)
    val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]
    appender.start()
    log.addAppender(appender)
    try {
      val result = f
      (result, appender.list.asScala.toSeq.map(e => s"${e.getLevel} ${e.getFormattedMessage}"))
    } finally {
      log.detachAppender(appender)
      log.setLevel(level)
    }
  }

  /** `field` is null with one error of `code`, whose reference is on exactly one `security.authz` line. */
  def deniedAs(field: String, code: String)(result: => Future[Result]) = {
    val (r, lines) = withLog("security.authz")(result)
    val withRef = lines.filter(_.contains(s"ref=${reference(r)}"))
    (data(r, field) === JsNull) and (codes(r) === Seq(code)) and (withRef must haveSize(1)) and
      (withRef.head must startWith("WARN"))
  }

  /** `field` is null with `NOT_FOUND`, a reference, and no denial logged (a missing resource). */
  def missingAs(field: String)(result: => Future[Result]) = {
    val (r, lines) = withLog("security.authz")(result)
    (data(r, field) === JsNull) and (codes(r) === Seq("NOT_FOUND")) and
      ((errors(r).head \ "extensions" \ "reference").asOpt[String] must beSome) and (lines must beEmpty)
  }

  val statQuery =
    """query S($id: ID!) { roundStat(roundId: $id) {
      |  round { id title } totalFiles selectedFiles unratedFiles rejectedFiles deletedFiles deletedFilesCounted
      |  commentsInRound commentsAllRounds noActiveJuror
      |  jurors { id fullname email status files unrated rated selected rejected } } }""".stripMargin

  def stat(app: Application, as: String, round: Long): Future[Result] =
    gql(app, statQuery, as, Json.obj("id" -> round.toString))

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

  def images(app: Application, as: String, round: Long, user: Option[Long] = None, filter: Option[String] = None,
      order: Option[String] = None, first: Option[Int] = None, after: Option[String] = None,
      query: String = imagesQuery, session: Option[Seq[(String, String)]] = None): Future[Result] = {
    val variables = Json.obj("round" -> round.toString) ++
      user.fold(Json.obj())(u => Json.obj("user" -> u.toString)) ++
      filter.fold(Json.obj())(v => Json.obj("filter" -> v)) ++ order.fold(Json.obj())(v => Json.obj("order" -> v)) ++
      first.fold(Json.obj())(v => Json.obj("first" -> v)) ++ after.fold(Json.obj())(v => Json.obj("after" -> v))
    post(app, query, session.getOrElse(signedIn(as)), variables = variables)
  }

  def nodes(result: Future[Result]): Seq[JsObject] = (data(result, "roundImages") \ "nodes").as[Seq[JsObject]]

  def pageIdsOf(result: Future[Result]): Seq[Long] = nodes(result).map(o => (o \ "pageId").as[String].toLong)

  def ratesOf(result: Future[Result]): Seq[(Long, Int)] =
    nodes(result).map(o => (o \ "pageId").as[String].toLong -> (o \ "vote" \ "rate").as[Int])

  def pageInfo(result: Future[Result]): (Option[String], Boolean) = {
    val info = data(result, "roundImages") \ "pageInfo"
    ((info \ "endCursor").asOpt[String], (info \ "hasNextPage").as[Boolean])
  }

  /** A rated round (1-5 stars) of juror A in 10, files 101..113: monument ids in threes, two files with none,
    * rates with ties, vote times with ties (some untimed).
    */
  def pagingRound(): Round = {
    val a = User.findByEmail(jurorAEmail).head
    val round = Round.create(Round(None, 4, Some("paging"), 10, rates = Round.ratesById(5), active = true))
    round.addUsers(Seq(RoundUser(round.getId, a.getId, "jury", active = true)))
    val files = (101 to 113).map { i =>
      Image(i.toLong, s"File:P$i.jpg", None, None, 800, 600,
        if (i == 104 || i == 109) None else Some(f"80-361-${(i - 101) / 3}%04d"))
    }
    imageDao.batchInsert(files)
    val rates = Seq(5, 5, 3, 0, 3, 5, -1, 0, 0, 3, 5, -1, 0)
    selectionDao.batchInsert(files.zip(rates).map { case (image, rate) => Vote(image, a, round, rate) })
    def at(time: String, pages: Int*) = DB.autoCommit(implicit s =>
      sql"UPDATE vote SET voted_at = TIMESTAMP($time) WHERE round_id = ${round.getId} AND page_id IN ($pages)".update.apply())
    at("2026-11-01 10:00:00.123", 101, 102, 105)
    at("2026-11-02 10:00:00.456", 103, 106)
    at("2026-11-03 10:00:00", 107, 110)
    DB.autoCommit(implicit s =>
      sql"UPDATE vote SET voted_at = NULL WHERE round_id = ${round.getId} AND page_id IN (111, 112)".update.apply())
    round
  }

  /** The juror's whole list as the galleries read it (one query, no paging). */
  def wholeList(round: Round, juror: Long, filter: VoteFilter, order: ListOrder): Seq[Long] =
    RoundList(round, juror, filter = filter, order = order).query.list().map(_.pageId)

  /** [[GraphQLRoundsReadSpec]]'s fixture: [[Fixture]], the paging round ([[pagingRound]]) and `big`, a rated
    * round of juror A in 10 with files 1001..1080.
    */
  case class WithPaging(rounds: Fixture, paging: Round, big: Round)
}
