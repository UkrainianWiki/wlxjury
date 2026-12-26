package controllers

import db.scalikejdbc.{PlayTestDb, Round, RoundUser, SharedTestDb, User, UserContest, UserContestJdbc}
import org.specs2.mock.Mockito
import org.specs2.mutable.Specification
import org.specs2.specification.{BeforeAll, BeforeEach}
import play.api.http.HttpEntity
import play.api.mvc.{ControllerComponents, RequestHeader, Session}
import play.api.test.{FakeRequest, Helpers, PlaySpecification}

class SecuredWithCc extends Secured(Helpers.stubControllerComponents())

class SecuredSpec extends PlaySpecification with Mockito with PlayTestDb
    with BeforeAll with BeforeEach {

  sequential

  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.truncateAll()

  "isPageRequest" should {
    "be a GET the browser navigates to, not one sent by script" in {
      Secured.isPageRequest(FakeRequest("GET", "/")) === true
      Secured.isPageRequest(FakeRequest("GET", "/").withHeaders("Sec-Fetch-Mode" -> "navigate")) === true
      Secured.isPageRequest(FakeRequest("GET", "/").withHeaders("Sec-Fetch-Mode" -> "cors")) === false
      Secured.isPageRequest(FakeRequest("GET", "/").withHeaders("Sec-Fetch-Mode" -> "same-origin")) === false
      Secured.isPageRequest(FakeRequest("GET", "/").withHeaders("X-Requested-With" -> "XMLHttpRequest")) === false
      Secured.isPageRequest(FakeRequest("POST", "/").withHeaders("Sec-Fetch-Mode" -> "navigate")) === false
    }

    "not be a prefetch, which the user may never open" in {
      Seq("Sec-Purpose" -> "prefetch", "Sec-Purpose" -> "prefetch;prerender", "Purpose" -> "prefetch",
        "Purpose" -> "Prefetch", "Sec-Purpose" -> "PREFETCH").foreach { header =>
        Secured.isPageRequest(FakeRequest("GET", "/").withHeaders(header, "Sec-Fetch-Mode" -> "navigate")) === false
      }
      Secured.isPageRequest(FakeRequest("GET", "/").withHeaders("Purpose" -> "other")) === true
    }
  }

  "the session's contest switch around an action (CodeRabbit and the security review on #287)" should {
    import play.api.mvc.Results.{NotFound, Ok}
    def in(contest: Long) = User("A", "a@example.org", None, Set("organizer"), contestId = Some(contest))
    val page = FakeRequest("GET", "/").withSession(Secured.CurrentContestId -> "1")
    def contestOf(r: play.api.mvc.Result) = r.newSession.flatMap(_.get(Secured.CurrentContestId))

    "keep an action's own switch, marked, over the builder's" in {
      val own = Secured.switchingContest(in(2), in(3))(Ok)(page)
      val around = Secured.switchingContestAround(in(1), in(2))(own)(page)
      (own.attrs.get(Secured.OwnContestSwitch) must beSome(3L)) and (contestOf(around) must beSome("3"))
    }

    "switch to the builder's contest when the action only copied the session to add another key" in {
      val copied = Ok.addingToSession("other" -> "x")(page)
      val around = Secured.switchingContestAround(in(1), in(2))(copied)(page)
      (contestOf(copied) must beSome("1")) and (contestOf(around) must beSome("2")) and
        (around.newSession.flatMap(_.get("other")) must beSome("x"))
    }

    "switch nothing for a script's request, nor on an action's error" in {
      val script = FakeRequest("GET", "/").withSession(Secured.CurrentContestId -> "1").withHeaders("Sec-Fetch-Mode" -> "cors")
      val own = Secured.switchingContest(in(2), in(3))(Ok)(script)
      val around = Secured.switchingContestAround(in(1), in(2))(own)(script)
      val error = Secured.switchingContest(in(2), in(3))(NotFound)(page)
      (contestOf(around) must beNone) and (own.attrs.get(Secured.OwnContestSwitch) must beNone) and
        (contestOf(error) must beNone) and (error.attrs.get(Secured.OwnContestSwitch) must beNone) and
        (contestOf(Secured.switchingContestAround(in(1), in(2))(error)(page)) must beSome("2"))
    }
  }

  "onUnAuthenticated [J-07]" should {
    val secured = new SecuredWithCc

    "answer a script's request with a JSON 401, not the login page" in {
      Seq("X-Requested-With" -> "XMLHttpRequest", "Sec-Fetch-Mode" -> "cors").foreach { header =>
        val result = secured.onUnAuthenticated(FakeRequest("GET", "/admin/rounds/1/stat-table").withHeaders(header))
        result.header.status === 401
        result.body.contentType must beSome("application/json")
      }
      ok
    }

    "send a page or a form to the login page, a page's with its address to come back to" in {
      val page = secured.onUnAuthenticated(FakeRequest("GET", "/roundstat/1").withHeaders("Sec-Fetch-Mode" -> "navigate"))
      page.header.status === 303
      page.header.headers.get("Location") must beSome(routes.LoginController.login(Some("/roundstat/1")).url)

      val form = secured.onUnAuthenticated(FakeRequest("POST", "/admin/setround").withHeaders("Sec-Fetch-Mode" -> "navigate"))
      form.header.status === 303
      form.header.headers.get("Location") must beSome(routes.LoginController.login(None).url)
    }
  }

  "safeLocalPath" should {
    "accept only local absolute paths" in {
      Secured.safeLocalPath(Some("/contest/628/files?page=2")) === Some("/contest/628/files?page=2")
      Secured.safeLocalPath(Some("https://example.com/")) === None
      Secured.safeLocalPath(Some("//example.com/")) === None
      Secured.safeLocalPath(Some("/\\\\example.com/")) === None
      Secured.safeLocalPath(Some("x" * 2049)) === None
    }

    // what a browser makes of each as a Location (WHATWG URL parsing): another host, or a path a
    // single decode turns into one; a tab, newline or carriage return is dropped before parsing
    "refuse what a browser reads as another host, also after one decode" in {
      foreach(Seq(
        "///evil.example/x", // no authority to Java, `https://evil.example/x` to a browser
        "////evil.example/x",
        "/\\evil.example/x",
        "\\/evil.example/x",
        "\\\\evil.example/x",
        "/\t/evil.example/x", // the tab dropped: `//evil.example/x`
        "/\n/evil.example/x",
        "/\r/evil.example/x",
        "\t//evil.example/x",
        " //evil.example/x", // leading spaces are trimmed
        "/x\\y", // a backslash anywhere
        "/%09/evil.example/x", // decoded once: a tab, then as above
        "/%2F/evil.example/x",
        "/%2f%2fevil.example/x",
        "/%5C/evil.example/x",
        "/%5c%5cevil.example/x",
        "//evil.example/x",
        "http:/evil.example/x",
        "https:evil.example/x",
        "https://evil.example/x",
        "javascript:alert(1)",
        "evil.example/x",
        "",
        "x"
      )) { raw =>
        Secured.safeLocalPath(Some(raw)) aka raw must beNone
      }
    }

    "keep a local path, its query, fragment and encoded characters" in {
      foreach(Seq(
        "/" -> "/",
        "/contest/628/files?page=2" -> "/contest/628/files?page=2",
        "/contest/628/files?page=2#tile-7" -> "/contest/628/files?page=2#tile-7",
        "/?returnTo=%2F%2Fanother" -> "/?returnTo=%2F%2Fanother",
        "/auth?returnTo=%2Fcontest%2F628%2Ffiles" -> "/auth?returnTo=%2Fcontest%2F628%2Ffiles",
        "/files/Caf%C3%A9.jpg" -> "/files/Caf%C3%A9.jpg",
        "/files/Café.jpg" -> "/files/Caf%C3%A9.jpg",
        "/files/a%2Fb" -> "/files/a%2Fb",
        "/rounds//later" -> "/rounds//later",
        "/rounds?q=a%5Cb" -> "/rounds?q=a%5Cb"
      )) { case (raw, expected) =>
        Secured.safeLocalPath(Some(raw)) aka raw must beSome(expected)
      }
    }
  }

  "access denial [J-35, S-01]" should {
    "return 403 and identify the signed-in account" in {
      testDbApp { implicit app =>
        val user = userDao.create(User("Wrong account", "wrong-account@server.com"))
        val request = FakeRequest("GET", "/contest/628/files")
        val controller = new Secured(app.injector.instanceOf[ControllerComponents]) {}
        val result = controller.onUnAuthorized(user, request)

        result.header.status === Helpers.FORBIDDEN
        val html = result.body.asInstanceOf[HttpEntity.Strict].data.utf8String
        html must contain("wrong-account@server.com")
      }
    }

    "suggest page one of a nonbinary gallery so its pager remains available" in {
      testDbApp { implicit app =>
        val contest = createContests(2025).head
        val user = userDao.create(
          User("Juror", "juror@server.com", None, Set("jury"), Some("hash"), Some(contest.getId))
        )
        val round = Round.create(
          Round(None, 1, None, contest.getId, rates = Round.commentsOnlyRound, active = true)
        )
        round.addUsers(Seq(RoundUser(round.getId, user.getId, "jury", active = true)))
        val signedIn = Secured.inCurrentContest(user, None)

        val controller = new Secured(app.injector.instanceOf[ControllerComponents]) {}
        val result = controller.onUnAuthorized(signedIn, FakeRequest("GET", "/contest/999/files"))
        val html = result.body.asInstanceOf[HttpEntity.Strict].data.utf8String
        // all the juror's files, in file order
        val firstGalleryPage = RoundList(round, signedIn.getId, order = ListOrder.FileOrder).pageUrl(1)

        result.header.status === Helpers.FORBIDDEN
        html must contain(firstGalleryPage)
      }
    }

    "suggest accessible contest files and keep that destination in the navigation" in {
      testDbApp { implicit app =>
        createContests(2025, 603)
        val organizer = User.create(
          User("Organizer", "organizer@server.com", None, Set("organizer"), Some("hash"), Some(2025L))
        )
        val signedIn = Secured.inCurrentContest(organizer, Some("2025"))
        val controller = new Secured(app.injector.instanceOf[ControllerComponents]) {}
        val result = controller.onUnAuthorized(signedIn, FakeRequest("GET", "/contest/603/files"))
        val html = result.body.asInstanceOf[HttpEntity.Strict].data.utf8String
        val accessibleFiles = routes.GalleryController.contestFiles(2025).url

        result.header.status === Helpers.FORBIDDEN
        html must contain(accessibleFiles)
        html must contain("menu-contest-files")
      }
    }
  }

  "access denial page [J-35]" should {
    def page(user: User, denial: Secured.Denial)(implicit app: play.api.Application) = {
      val controller = new Secured(app.injector.instanceOf[ControllerComponents]) {}
      val result = controller.onUnAuthorized(user, FakeRequest("GET", "/admin/rounds?contestId=603"), denial)
      (result.header.status, result.body.asInstanceOf[HttpEntity.Strict].data.utf8String)
    }

    "say what the page needs, the user's role here, whom to ask and the reference" in {
      testDbApp { implicit app =>
        createContests(2025)
        val juror = User.create(User("Juror", "juror@server.com", None, Set("jury"), Some("hash"), Some(2025L)))
        val (status, html) = page(Secured.inCurrentContest(juror, None),
          Secured.Denial.contest(Some(2025L), User.ADMIN_ROLES))

        status === Helpers.FORBIDDEN
        html must contain("This page is for: Admin, Root.")
        html must contain("Your role in contest2025 4025 in Andorra: Juror.")
        html must contain("If you need access, ask your contest admin.")
        html must beMatching("""(?s).*Reference: [0-9a-f]{8}, \d{4}-\d\d-\d\d \d\d:\d\d UTC.*""")
        html must not(contain("has been deactivated"))
        html must not(contain("belongs to a contest in which this account has no role"))
        // nothing to suggest: signing out is all there is
        html must not(contain("btn-primary"))
        html must contain("Sign out and sign in with another account")
      }
    }

    "say a page of another contest is one the account has no role in, without naming it" in {
      testDbApp { implicit app =>
        createContests(2025, 603)
        val juror = User.create(User("Juror", "juror@server.com", None, Set("jury"), Some("hash"), Some(2025L)))
        val (status, html) = page(Secured.inCurrentContest(juror, None),
          Secured.Denial.contest(Some(603L), User.ADMIN_ROLES))

        status === Helpers.FORBIDDEN
        html must contain("The requested page belongs to a contest in which this account has no role.")
        html must contain("<li>Juror in “contest2025 4025 in Andorra”</li>")
        html must contain("If you need this page, ask an admin of that contest to add this account to it.")
        html must beMatching("""(?s).*Reference: [0-9a-f]{8}, \d{4}-\d\d-\d\d \d\d:\d\d UTC.*""")
        // contest 603 is not the user's: not named; nor what the page needs there
        html must not(contain("contest603"))
        html must not(contain("This page is for"))
        html must not(contain("has been deactivated"))
      }
    }

    "tell a deactivated member so" in {
      testDbApp { implicit app =>
        createContests(2025, 603)
        val juror = User.create(User("Juror", "juror@server.com", None, Set("jury"), Some("hash"), Some(2025L)))
        UserContestJdbc.createMembership(juror.getId, 603L, User.NO_ROLE)
        val (_, html) = page(Secured.inCurrentContest(juror, None), Secured.Denial.contest(Some(603L), Set("jury")))

        html must contain("Your membership in this contest has been deactivated.")
      }
    }

    "suggest a gallery of the current contest before another contest's files" in {
      testDbApp { implicit app =>
        createContests(2025, 603)
        val juror = User.create(User("Juror", "juror@server.com", None, Set("jury"), Some("hash"), Some(2025L)))
        UserContestJdbc.createMembership(juror.getId, 603L, "organizer")
        val round = Round.create(Round(None, 1, None, 2025L, rates = Round.binaryRound, active = true))
        round.addUsers(Seq(RoundUser(round.getId, juror.getId, "jury", active = true)))
        val signedIn = Secured.inCurrentContest(juror, Some("2025"))
        val (_, html) = page(signedIn, Secured.Denial.empty)

        val gallery = RoundList(round, signedIn.getId, order = ListOrder.FileOrder).pageUrl(1)
        html must contain(s"""<a class="btn btn-primary" href="${gallery.replace("&", "&amp;")}">""")
        html must not(contain(routes.GalleryController.contestFiles(603).url))
        // without a known requirement, no "This page is for"
        html must not(contain("This page is for"))
      }
    }
  }

  "the denial's log line" should {
    val user = User("Ann", "Ann\"x\n@server.com", Some(7L), Set("admin", "USER_ID_7"), contestId = Some(10L),
      userContests = Seq(UserContest(7L, 10L, "admin"), UserContest(7L, 20L, User.NO_ROLE), UserContest(7L, 40L, "jury")))
    val request = FakeRequest("GET", "/admin/jobs/5?x=1")

    "have the request's, the account's and the target's fields, untrusted text quoted" in {
      val line = Secured.denialLogLine(user, request, Secured.Denial(Some(30L), Some("job:5"), User.ADMIN_ROLES), "0a1b2c3d")
      line === "authorization_denied ref=0a1b2c3d accountId=7 method=GET " +
        "path=\"/admin/jobs/5\" currentContestId=10 targetContestId=30 resource=\"job:5\" " +
        "requiredRoles=\"admin,root\" accountRoles=\"admin\" targetContestMembershipState=missing " +
        "targetContestRoles=\"none\" reason=not_member"
    }

    "derive the reason from the target contest's membership" in {
      def reason(denial: Secured.Denial) = Secured.denialLogLine(user, request, denial, "0a1b2c3d").split(" ").last

      reason(Secured.Denial(Some(20L))) === "reason=membership_inactive"
      reason(Secured.Denial(Some(40L), requiredRoles = User.ADMIN_ROLES)) === "reason=missing_role"
      reason(Secured.Denial(Some(40L), requiredRoles = Set("jury"))) === "reason=resource_in_other_contest"
      reason(Secured.Denial(Some(40L), requiredRoles = Set("jury"), reason = Some("custom"))) === "reason=custom"
      reason(Secured.Denial.empty) === "reason=permission_check_failed"
      Secured.denialReason(user.copy(userContests = Nil, contestId = None), Secured.Denial.empty) === "not_member"
      val formerOnly = user.copy(roles = Set("USER_ID_7"), contestId = None,
        userContests = Seq(UserContest(7L, 20L, User.NO_ROLE)))
      Secured.denialReason(formerOnly, Secured.Denial(requiredRoles = Secured.ViewerRoles)) === "membership_inactive"
    }

    "identify the account by its id only, without its email or name" in {
      val line = Secured.denialLogLine(user, request, Secured.Denial(Some(30L), Some("job:5"), User.ADMIN_ROLES), "0a1b2c3d")
      line must contain("accountId=7 ")
      line.toLowerCase must not(contain("server.com"))
      line must not(contain("Ann"))
      line must not(contain("account="))
    }

    "say what is unknown" in {
      val line = Secured.denialLogLine(user, request, Secured.Denial.empty, "0a1b2c3d")
      line must contain("targetContestId=unknown resource=unknown requiredRoles=\"unknown\"")
      line must contain("targetContestMembershipState=not_applicable targetContestRoles=\"not_applicable\"")
    }

    "be found by an 8-character hex reference" in {
      Secured.newReference() must beMatching("[0-9a-f]{8}")
    }

    "be logged for a role permission's denial with its roles" in {
      Secured.denialOf(Secured.RolePermission(User.ADMIN_ROLES)).requiredRoles === User.ADMIN_ROLES
      Secured.denialOf(Secured.ContestPermission(Set("jury"), Some(5L))) ===
        Secured.Denial(Some(5L), Some("contest:5"), Set("jury"))
      Secured.denialOf((_: User) => false) === Secured.Denial.empty
    }

    "be logged with the session's contest for a contest permission without one" in {
      val inFive = User("Ann", "ann@example.com", Some(1L), Set("admin"), contestId = Some(5L))
      Secured.forUser(inFive, Secured.ContestPermission(Set("admin"), None)) ===
        Secured.ContestPermission(Set("admin"), Some(5L))
      Secured.forUser(inFive, Secured.ContestPermission(Set("admin"), Some(7L))) ===
        Secured.ContestPermission(Set("admin"), Some(7L))
      Secured.forUser(inFive.copy(contestId = None), Secured.ContestPermission(Set("admin"), None)) ===
        Secured.ContestPermission(Set("admin"), None)
    }
  }

  def mockRequest(username: String, contestId: Option[Long] = None): RequestHeader = {
    val request = mock[RequestHeader]
    val session = mock[Session]
    session.get(Secured.UserName) returns Some(username)
    session.get(Secured.CurrentContestId) returns contestId.map(_.toString)
    session.get(Secured.AuthVersion) returns None // a session from before V77: version 0
    session.get(Secured.AccountId) returns None
    // a session from before S3: no times, counted as now (SessionLifetime)
    session.get(SessionLifetime.IssuedAt) returns None
    session.get(SessionLifetime.LastSeen) returns None
    request.session returns session
    request
  }

  "user" should {
    "load from db with contest membership" in {
      val username = "user@server.com"
      val user = User("fullname", username, None, Set.empty, Some("password hash"), createdAt = Some(now))
      val created = userDao.create(user)

      val contests = createContests(10L)
      UserContestJdbc.createMembership(created.getId, 10L, "jury")

      val request: RequestHeader = mockRequest(username, Some(10L))
      val result = new SecuredWithCc().userFromRequest(request)

      result must beSome
      result.get.contestId === Some(10L)
      result.get.roles must contain("jury")
      result.get.userContests === List(UserContest(created.getId, 10L, "jury"))
    }

    "be in the session's contest, with the role there" in {
      createContests(10L, 20L)
      val created = User.create(User("fullname", "multi@server.com", None, Set("jury"), Some("hash"), Some(10L)))
      UserContestJdbc.createMembership(created.getId, 20L, "admin")
      val secured = new SecuredWithCc()

      val in10 = secured.userFromRequest(mockRequest("multi@server.com", Some(10L))).get
      in10.contestId === Some(10L)
      in10.contestRoles === Set("jury")

      val in20 = secured.userFromRequest(mockRequest("multi@server.com", Some(20L))).get
      in20.contestId === Some(20L)
      in20.contestRoles === Set("admin")
    }

    "be in the latest contest when the session has none, or one the user isn't in" in {
      createContests(10L, 20L, 30L)
      val created = User.create(User("fullname", "multi@server.com", None, Set("jury"), Some("hash"), Some(10L)))
      UserContestJdbc.createMembership(created.getId, 20L, "organizer")
      val secured = new SecuredWithCc()

      secured.userFromRequest(mockRequest("multi@server.com")).flatMap(_.contestId) === Some(20L)
      val notMember = secured.userFromRequest(mockRequest("multi@server.com", Some(30L))).get
      notMember.contestId === Some(20L)
      notMember.isInContest(Some(30L)) === false
    }

    "be root without a contest" in {
      User.create(User("root", "root@server.com", None, Set(User.ROOT_ROLE), Some("hash")))
      val root = new SecuredWithCc().userFromRequest(mockRequest("root@server.com")).get
      root.isRoot === true
      root.hasRole(User.ROOT_ROLE) === true
      root.contestId === None
    }

    "be None for a session of an older version, another account, or past its limits (S3)" in {
      createContests(10L)
      val created = User.create(User("fullname", "sess@server.com", None, Set("jury"), Some("hash"), Some(10L),
        authVersion = 7))
      val now = SessionLifetime.nowSeconds()
      def request(changes: (String, String)*) = FakeRequest().withSession((Map(
        Secured.UserName -> "sess@server.com", Secured.AccountId -> created.getId.toString,
        Secured.AuthVersion -> "7", SessionLifetime.IssuedAt -> (now - 3600).toString,
        SessionLifetime.LastSeen -> (now - 60).toString) ++ changes).toSeq: _*)
      val secured = new SecuredWithCc()
      val day = 24 * 3600L

      secured.userFromRequest(request()).map(_.getId) === created.id
      // a stale version: a password change, a sign-out everywhere, root's "end sessions"
      secured.userFromRequest(request(Secured.AuthVersion -> "6")) === None
      // signed in to another account
      secured.userFromRequest(request(Secured.AccountId -> (created.getId + 1).toString)) === None
      // past the absolute limit (a year from sign-in), however recent its last request
      secured.userFromRequest(request(SessionLifetime.IssuedAt -> (now - 366 * day).toString)) === None
      secured.userFromRequest(request(SessionLifetime.IssuedAt -> (now - 364 * day).toString)).map(_.getId) === created.id
      // idle past the limit (a month)
      secured.userFromRequest(request(SessionLifetime.LastSeen -> (now - 31 * day).toString)) === None
      secured.userFromRequest(request(SessionLifetime.LastSeen -> (now - 29 * day).toString)).map(_.getId) === created.id
      // a malformed time never passes
      secured.userFromRequest(request(SessionLifetime.LastSeen -> "soon")) === None
      // a session from before S3 (no times) counts as now: the filter stamps them
      secured.userFromRequest(FakeRequest().withSession(Secured.UserName -> "sess@server.com",
        Secured.AccountId -> created.getId.toString, Secured.AuthVersion -> "7")).map(_.getId) === created.id
    }

    "be None if not in db" in {
      val username = "user login"
      val user = User("fullname", username, None, Set("jury"), Some("password hash"), Some(10))

      val created = userDao.create(user)

      val request: RequestHeader = mockRequest(username + " other")
      new SecuredWithCc().userFromRequest(request) === None
    }

  }

}
