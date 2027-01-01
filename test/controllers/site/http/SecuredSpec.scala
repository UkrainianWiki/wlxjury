package controllers
package site.http

import db.scalikejdbc.{Round, RoundUser, SharedTestDb, User, UserContest, UserContestJdbc}
import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import org.specs2.specification.{BeforeAll, BeforeEach}
import play.api.Application
import play.api.http.HttpEntity
import play.api.mvc.Result
import play.api.mvc.{ControllerComponents, RequestHeader, Session}
import play.api.test.{FakeRequest, Helpers}
import testkit.ScopedAppDbSpec
import testkit.TestData
import testkit.Unique

class SecuredWithCc extends SecuredController(Helpers.stubControllerComponents())

class SecuredSpec extends ScopedAppDbSpec with IdiomaticMockito with ArgumentMatchersSugar with BeforeAll
    with BeforeEach {
  override def beforeAll(): Unit = SharedTestDb.init()
  override protected def before: Any = SharedTestDb.beforeExample()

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
    def contestOf(r: Result) = r.newSession.flatMap(_.get(Secured.CurrentContestId))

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
      val script =
        FakeRequest("GET", "/").withSession(Secured.CurrentContestId -> "1").withHeaders("Sec-Fetch-Mode" -> "cors")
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

      val form =
        secured.onUnAuthenticated(FakeRequest("POST", "/admin/setround").withHeaders("Sec-Fetch-Mode" -> "navigate"))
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
        val user = TestData.createAccount(User("Wrong account", Unique.email("wrong-account", "server.com")))
        val request = FakeRequest("GET", "/contest/628/files")
        val controller = new SecuredController(app.injector.instanceOf[ControllerComponents]) {}
        val result = controller.onUnAuthorized(user, request)

        result.header.status === Helpers.FORBIDDEN
        val html = result.body.asInstanceOf[HttpEntity.Strict].data.utf8String
        html must contain(user.email)
      }
    }

    "suggest page one of a nonbinary gallery so its pager remains available" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val user = TestData.createAccount(
          User("Juror", Unique.email("juror", "server.com"), None, Set("jury"), Some("hash"), Some(contest.getId))
        )
        val round = TestData.insertRound(
          Round(None, 1, None, contest.getId, rates = Round.commentsOnlyRound, active = true)
        )
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, user.getId, "jury", active = true)))
        val signedIn = Secured.inCurrentContest(user, None)

        val controller = new SecuredController(app.injector.instanceOf[ControllerComponents]) {}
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
        val Seq(contest, other) = newContests(2)
        val organizer = TestData.createAccount(
          User("Organizer", Unique.email("organizer", "server.com"), None, Set("organizer"), Some("hash"), contest.id)
        )
        val signedIn = Secured.inCurrentContest(organizer, Some(contest.getId.toString))
        val controller = new SecuredController(app.injector.instanceOf[ControllerComponents]) {}
        val result = controller.onUnAuthorized(signedIn, FakeRequest("GET", s"/contest/${other.getId}/files"))
        val html = result.body.asInstanceOf[HttpEntity.Strict].data.utf8String
        val accessibleFiles = routes.GalleryController.contestFiles(contest.getId).url

        result.header.status === Helpers.FORBIDDEN
        html must contain(accessibleFiles)
        html must contain("menu-contest-files")
      }
    }
  }

  "access denial page [J-35]" should {
    def page(user: User, denial: Secured.Denial)(implicit app: Application) = {
      val controller = new SecuredController(app.injector.instanceOf[ControllerComponents]) {}
      // the request's path only: the page reads the denial, not the path (603: no contest's id, below 1,000,000)
      val result = controller.onUnAuthorized(user, FakeRequest("GET", "/admin/rounds?contestId=603"), denial)
      (result.header.status, result.body.asInstanceOf[HttpEntity.Strict].data.utf8String)
    }

    "say what the page needs, the user's role here, whom to ask and the reference" in {
      testDbApp { implicit app =>
        val contest = newContest()
        val juror = TestData.createAccount(
          User("Juror", Unique.email("juror", "server.com"), None, Set("jury"), Some("hash"), contest.id))
        val (status, html) = page(Secured.inCurrentContest(juror, None),
          Secured.Denial.contest(contest.id, User.ADMIN_ROLES))

        status === Helpers.FORBIDDEN
        html must contain("This page is for: Admin, Root.")
        html must contain(s"Your role in ${contest.name} ${contest.year} in Andorra: Juror.")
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
        val Seq(contest, other) = newContests(2)
        val juror = TestData.createAccount(
          User("Juror", Unique.email("juror", "server.com"), None, Set("jury"), Some("hash"), contest.id))
        val (status, html) = page(Secured.inCurrentContest(juror, None),
          Secured.Denial.contest(other.id, User.ADMIN_ROLES))

        status === Helpers.FORBIDDEN
        html must contain("The requested page belongs to a contest in which this account has no role.")
        html must contain(s"<li>Juror in “${contest.name} ${contest.year} in Andorra”</li>")
        html must contain("If you need this page, ask an admin of that contest to add this account to it.")
        html must beMatching("""(?s).*Reference: [0-9a-f]{8}, \d{4}-\d\d-\d\d \d\d:\d\d UTC.*""")
        // the other contest is not the user's: not named; nor what the page needs there
        html must not(contain(other.name))
        html must not(contain("This page is for"))
        html must not(contain("has been deactivated"))
      }
    }

    "tell a deactivated member so" in {
      testDbApp { implicit app =>
        val Seq(contest, other) = newContests(2)
        val juror = TestData.createAccount(
          User("Juror", Unique.email("juror", "server.com"), None, Set("jury"), Some("hash"), contest.id))
        TestData.addMembership(juror.getId, other.getId, User.NO_ROLE)
        val (_, html) = page(Secured.inCurrentContest(juror, None), Secured.Denial.contest(other.id, Set("jury")))

        html must contain("Your membership in this contest has been deactivated.")
      }
    }

    "suggest a gallery of the current contest before another contest's files" in {
      testDbApp { implicit app =>
        val Seq(contest, other) = newContests(2)
        val juror = TestData.createAccount(
          User("Juror", Unique.email("juror", "server.com"), None, Set("jury"), Some("hash"), contest.id))
        TestData.addMembership(juror.getId, other.getId, "organizer")
        val round = TestData.insertRound(Round(None, 1, None, contest.getId, rates = Round.binaryRound, active = true))
        TestData.addRoundUsers(round, Seq(RoundUser(round.getId, juror.getId, "jury", active = true)))
        val signedIn = Secured.inCurrentContest(juror, Some(contest.getId.toString))
        val (_, html) = page(signedIn, Secured.Denial.empty)

        val gallery = RoundList(round, signedIn.getId, order = ListOrder.FileOrder).pageUrl(1)
        html must contain(s"""<a class="btn btn-primary" href="${gallery.replace("&", "&amp;")}">""")
        html must not(contain(routes.GalleryController.contestFiles(other.getId).url))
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
      val line =
        Secured.denialLogLine(user, request, Secured.Denial(Some(30L), Some("job:5"), User.ADMIN_ROLES), "0a1b2c3d")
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
      val line =
        Secured.denialLogLine(user, request, Secured.Denial(Some(30L), Some("job:5"), User.ADMIN_ROLES), "0a1b2c3d")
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

  private def mockRequest(username: String, contestId: Option[Long] = None): RequestHeader = {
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
      val username = Unique.email("user", "server.com")
      val user = User("fullname", username, None, Set.empty, Some("password hash"), createdAt = Some(now))
      val created = TestData.createAccount(user)

      val contest = newContest()
      TestData.addMembership(created.getId, contest.getId, "jury")

      val request: RequestHeader = mockRequest(username, contest.id)
      val result = new SecuredWithCc().userFromRequest(request)

      result must beSome
      result.get.contestId === contest.id
      result.get.roles must contain("jury")
      result.get.userContests === List(UserContest(created.getId, contest.getId, "jury"))
    }

    "be in the session's contest, with the role there" in {
      val Seq(first, second) = newContests(2)
      val created = TestData.createAccount(
        User("fullname", Unique.email("multi", "server.com"), None, Set("jury"), Some("hash"), first.id))
      TestData.addMembership(created.getId, second.getId, "admin")
      val secured = new SecuredWithCc()

      val inFirst = secured.userFromRequest(mockRequest(created.email, first.id)).get
      inFirst.contestId === first.id
      inFirst.contestRoles === Set("jury")

      val inSecond = secured.userFromRequest(mockRequest(created.email, second.id)).get
      inSecond.contestId === second.id
      inSecond.contestRoles === Set("admin")
    }

    "be in the latest contest when the session has none, or one the user isn't in" in {
      val Seq(first, latest, notTheirs) = newContests(3)
      val created = TestData.createAccount(
        User("fullname", Unique.email("multi", "server.com"), None, Set("jury"), Some("hash"), first.id))
      TestData.addMembership(created.getId, latest.getId, "organizer")
      val secured = new SecuredWithCc()

      secured.userFromRequest(mockRequest(created.email)).flatMap(_.contestId) === latest.id
      val notMember = secured.userFromRequest(mockRequest(created.email, notTheirs.id)).get
      notMember.contestId === latest.id
      notMember.isInContest(notTheirs.id) === false
    }

    "be root without a contest" in {
      val created =
        TestData.createAccount(User("root", Unique.email("root", "server.com"), None, Set(User.ROOT_ROLE), Some("hash")))
      val root = new SecuredWithCc().userFromRequest(mockRequest(created.email)).get
      root.isRoot === true
      root.hasRole(User.ROOT_ROLE) === true
      root.contestId === None
    }

    "be None for a session of an older version, another account, or past its limits (S3)" in {
      val contest = newContest()
      val created = TestData.createAccount(User("fullname", Unique.email("sess", "server.com"), None, Set("jury"),
        Some("hash"), contest.id, authVersion = 7))
      val now = SessionLifetime.nowSeconds()
      def request(changes: (String, String)*) = FakeRequest().withSession((Map(
        Secured.UserName -> created.email, Secured.AccountId -> created.getId.toString,
        Secured.AuthVersion -> "7", SessionLifetime.IssuedAt -> (now - 3600).toString,
        SessionLifetime.LastSeen -> (now - 60).toString) ++ changes).toSeq: _*)
      val secured = new SecuredWithCc()
      val day = 24 * 3600L

      secured.userFromRequest(request()).map(_.getId) === created.id
      // a stale version: a password change, a sign-out everywhere, root's "end sessions"
      secured.userFromRequest(request(Secured.AuthVersion -> "6")) === None
      // signed in to another account: 999999, below the ids the database assigns (from 1,000,000), so no account has
      // it (the next id may be another example's account, created beside this one)
      secured.userFromRequest(request(Secured.AccountId -> "999999")) === None
      // past the absolute limit (a year from sign-in), however recent its last request
      secured.userFromRequest(request(SessionLifetime.IssuedAt -> (now - 366 * day).toString)) === None
      secured.userFromRequest(request(SessionLifetime.IssuedAt -> (now - 364 * day).toString)).map(
        _.getId) === created.id
      // idle past the limit (a month)
      secured.userFromRequest(request(SessionLifetime.LastSeen -> (now - 31 * day).toString)) === None
      secured.userFromRequest(request(SessionLifetime.LastSeen -> (now - 29 * day).toString)).map(
        _.getId) === created.id
      // a malformed time never passes
      secured.userFromRequest(request(SessionLifetime.LastSeen -> "soon")) === None
      // a session from before S3 (no times) counts as now: the filter stamps them
      secured.userFromRequest(FakeRequest().withSession(Secured.UserName -> created.email,
        Secured.AccountId -> created.getId.toString, Secured.AuthVersion -> "7"))
        .map(_.getId) === created.id
    }

    "be None if not in db" in {
      val username = s"user login${Unique.tag()}"
      val user = User("fullname", username, None, Set("jury"), Some("password hash"), newContest().id)

      val created = TestData.createAccount(user)

      val request: RequestHeader = mockRequest(username + " other")
      new SecuredWithCc().userFromRequest(request) === None
    }

  }

}
