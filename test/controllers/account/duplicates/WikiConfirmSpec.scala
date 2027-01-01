package controllers
package account.duplicates

import db.scalikejdbc.{AccountChangeJdbc, AccountTokenJdbc, User, UserContest, UserContestJdbc}
import org.apache.pekko.stream.Materializer
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test._
import scalikejdbc._
import services.{AccountNotices, UserService}
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.Fixtures.{adminContest, verifiedRoot}
import testkit.LogCapture
import testkit.SignIn.sessionFor
import testkit.{AccountTestSupport, RecordingMail, ScopedAppDbSpec}
import testkit.{TestData, Unique}

import scala.concurrent.Future

/** Adding by an unverified wiki account (accounts plan A-3, decision A2: confirm any account): the
  * add row given a wiki account and no email that names accounts whose wiki account nobody
  * verified adds nothing; it shows those accounts by name only, none preselected, and the admin
  * picks one and ticks "This is the person I mean". The server requires both, re-checks that the
  * wiki account still names the account, then adds it with the search's add by id (the email
  * path's rule), logged on `security.account` and in the change log with the comment that makes
  * the owner's notice. A placeholder (no password, no email) takes the same confirmation and never
  * joins unconfirmed; an import only counts such rows. Signed-out users, organizers, jurors,
  * inactive members and other contests' admins get nothing; the POST needs the CSRF token.
  */
class WikiConfirmSpec extends ScopedAppDbSpec with AccountTestSupport {

  /** The example's wiki accounts (testing practices §1.9a), one tag for all of them, made in the example (examples at
    * once share no tag of the spec's): the confirm page and its log count the accounts that hold one among every
    * account, and other examples' accounts stay (§2.1a).
    */
  private def wikiNames(): String => String = {
    val tag = Unique.tag()
    base => s"$base$tag"
  }

  /** The add row: a wiki account, no email. */
  private def addRow(by: User, contestId: Long, wiki: String, role: String = "jury", send: Boolean = false,
      name: String = "Typed Name")(implicit app: Application): Future[Result] =
    route(app,
      FakeRequest(POST, "/users/save")
        .withSession(sessionFor(by, Some(contestId)): _*)
        .withFormUrlEncodedBody(Seq("id" -> "0", "contest" -> contestId.toString, "fullname" -> name,
          "wikiAccount" -> wiki, "email" -> "", "roles" -> role) ++
          (if (send) Seq("sendInvitation" -> "true") else Nil): _*)
        .withCSRFToken)
      .get

  private def confirm(by: User, contestId: Long, wiki: String, accountId: Option[Long], confirmed: Boolean = true,
      role: String = "jury", tell: Boolean = false, current: Option[Long] = None)(
      implicit app: Application): Future[Result] =
    route(app,
      FakeRequest(POST, s"/admin/users/add-wiki-confirmed?contestId=$contestId")
        .withSession(sessionFor(by, current.orElse(Some(contestId))): _*)
        .withFormUrlEncodedBody(Seq("wikiAccount" -> wiki, "role" -> role) ++
          accountId.map("accountId" -> _.toString) ++ (if (confirmed) Seq("confirmed" -> "true") else Nil) ++
          (if (tell) Seq("tellOwner" -> "true") else Nil): _*)
        .withCSRFToken)
      .get

  private def changes(account: User): Seq[(String, Option[String], Option[String])] =
    AccountChangeJdbc.findByUser(account.getId, None, 20).map(c => (c.field, c.newValue, c.comment))

  "the add row given an unverified wiki account [A-27]" should {

    "add nothing yet and show the matching accounts by name only, none preselected" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2, named = true)
        val (admin, contest, otherContest) = (ac.admin, ac.contests(0), ac.contests(1))
        val c = contest.getId
        // a wiki account of the example's own: other examples' accounts stay (testing practices §2.1a)
        val wiki = Unique.wikiName("Same Wiki")
        val n = wiki.stripPrefix("Same Wiki ")
        val first = person("Olena First", Unique.email("olena", "example.org"), otherContest.id, wiki = Some(wiki))
        val second =
          person("Olena Second", Unique.email("second", "example.org"), None, verified = false, wiki = Some(wiki))

        // "Send an invitation email" ticked in the add row: chosen for another recipient, so unticked here
        val (page, lines) = accountLog(LogCapture.ids(accounts = Seq(admin.getId, first.getId))) {
          val r = addRow(admin, c, s"User:Same_wiki_$n", send = true, name = "Olena <b>Typed</b>"); status(r); r
        }
        status(page) === OK
        val html = contentAsString(page)
        // the wiki account as MediaWiki writes it: the first letter upper case, spaces
        html must contain(s"Confirm the account with the wiki account Same wiki $n")
        html must contain("Olena First")
        html must contain("Olena Second")
        html must contain("This is the person I mean")
        html must contain(s"""action="/admin/users/add-wiki-confirmed?contestId=$c"""")
        // by name only: no address, not even masked
        html must not(contain(first.email))
        html must not(contain("o***@example.org"))
        html must not(contain("s***@example.org"))
        // none preselected, nor the box ticked; no mail ticked
        """<input[^>]*type="radio"[^>]*checked""".r.findFirstIn(html) must beNone
        """id="wiki-confirm-check"[^>]*checked""".r.findFirstIn(html) must beNone
        """id="wiki-confirm-tell"[^>]*checked""".r.findFirstIn(html) must beNone
        """id="wiki-confirm-send"[^>]*checked""".r.findFirstIn(html) must beNone
        // the name typed in the add row, escaped
        html must contain("You typed: Olena &lt;b&gt;Typed&lt;/b&gt;")
        html must not(contain("<b>Typed</b>"))

        // nothing written
        UserContestJdbc.find(first.getId, c) must beNone
        UserContestJdbc.findByUser(second.getId) must beEmpty
        AccountTokenJdbc.findByUser(second.getId) must beEmpty
        changes(first) must beEmpty
        changes(second) must beEmpty
        User.findByAccount(wiki).map(_.getId) === Seq(first.getId, second.getId)
        sql"SELECT COUNT(*) FROM users WHERE fullname = 'Olena <b>Typed</b>'".map(_.int(1)).single() === Some(0)
        lines.exists(_.startsWith(s"add_refused reason=wiki_account_unverified accountId=${first.getId}")) must beTrue
        lines must contain(s"wiki_confirm_page byAccountId=${admin.getId} contestId=$c matches=2")
      }
    }

    "require the pick and the box on the server, then add the account with the email path's rule" in {
      testDbApp { implicit app =>
        implicit val mat: Materializer = app.materializer
        // a mail domain of the example's own: a line with any of its addresses, whole or masked, names it
        val domain = s"example${Unique.tag()}.org"
        val ac = adminContest(contests = 2, named = true, adminEmail = Some(Unique.email("admin", domain)))
        val (admin, contest, otherContest) = (ac.admin, ac.contests(0), ac.contests(1))
        val c = contest.getId
        // a wiki account of the example's own: other examples' accounts stay (testing practices §2.1a)
        val wiki = Unique.wikiName("Same Wiki")
        val first = person("Olena First", Unique.email("olena", domain), otherContest.id, wiki = Some(wiki))
        val second =
          person("Olena Second", Unique.email("second", domain), None, verified = false, wiki = Some(wiki))

        // the box unticked, or no account picked: the page again, nothing added
        val (unticked, shownAgain) = accountLog(LogCapture.ids(accounts = Seq(admin.getId))) {
          val r = confirm(admin, c, wiki, first.id, confirmed = false); status(r); r
        }
        status(unticked) === BAD_REQUEST
        shownAgain must contain(s"wiki_confirm_page byAccountId=${admin.getId} contestId=$c matches=2")
        contentAsString(unticked) must contain("Nothing was added: pick an account and tick")
        // the account picked stays picked
        s"""value="${first.getId}" id="wiki-confirm-${first.getId}" required\\s+checked""".r
          .findFirstIn(contentAsString(unticked)) must beSome
        status(confirm(admin, c, wiki, None)) === BAD_REQUEST
        UserContestJdbc.find(first.getId, c) must beNone

        // confirmed: a verified account with a password joins, its owner told in the tool
        val (done, lines, named) = accountLogNaming(LogCapture.ids(accounts = Seq(admin.getId))) {
          val r = confirm(admin, c, s"User:$wiki", first.id); status(r); r
        }
        status(done) === SEE_OTHER
        redirectLocation(done) must beSome(routes.UserController.users(contest.id).url)
        val text = flash(done).get("users-added").getOrElse("")
        text must contain("Existing accounts added to the contest: 1")
        // its address as the search shows it, read before the add: masked outside the admin's contests
        text must contain(s"The account you confirmed for the wiki account $wiki: Olena First, o***@$domain.")
        text must not(contain(first.email))
        text must contain("Its owner will see a notice in the tool when they sign in.")
        UserContestJdbc.find(first.getId, c) must beSome(UserContest(first.getId, c, "jury"))
        changes(first) === Seq((AccountChangeJdbc.Role, Some("jury"), Some(UserService.WikiConfirmedComment)))
        lines must contain(s"add_confirmed_unverified_wiki accountId=${first.getId} byAccountId=${admin.getId} " +
          s"contestId=$c role=jury matches=2 placeholder=false outcome=added verified=false")
        // never the text typed, never an address
        // on no thread: the wiki account in any form it is written in (a space, an underscore, a form's or a
        // URL's encoding of a space between its words), the example's addresses whole or masked
        val n = wiki.stripPrefix("Same Wiki ")
        val gaps = Seq(" ", "_", "+", "%20")
        val wikiForms =
          for (w <- Seq("Wiki", "wiki"); a <- gaps; b <- gaps) yield s"Same$a$w$b$n"
        named.naming(wikiForms :+ s"@$domain": _*) must beEmpty
        AccountNotices.pending(first.getId, 0L).map(n => (n.contestId, n.role, n.invited)) === Seq(
          (contest.id, "jury", false))

        // the other account: an unverified email with a password waits for an invitation
        val invited = confirm(admin, c, wiki, second.id, role = "organizer")
        status(invited) === SEE_OTHER
        flash(invited).get("users-added") must beSome(contain("Invited (role given once they accept): 1."))
        UserContestJdbc.findByUser(second.getId) must beEmpty
        AccountTokenJdbc.findByUser(second.getId).map(t => (t.purpose, t.role)) ===
          Seq((AccountTokenJdbc.Invitation, Some("organizer")))
        AccountNotices.pending(second.getId, 0L).map(n => (n.role, n.invited)) === Seq(("organizer", true))
      }
    }

    "route a placeholder through the confirmation, never joining it unconfirmed" in {
      testDbApp { implicit app =>
        val w = wikiNames()
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(contests = 2, named = true)
        val (admin, contest, otherContest) = (ac.admin, ac.contests(0), ac.contests(1))
        val c = contest.getId
        // no password, no email, in another contest: this admin may not share its link
        val placeholder = person("Placeholder Person", "", otherContest.id, "jury", verified = false, password = None,
          wiki = Some(w("Placeholder Wiki")))

        val page = addRow(admin, c, w("Placeholder Wiki"))
        status(page) === OK
        contentAsString(page) must contain("Placeholder Person")
        UserContestJdbc.find(placeholder.getId, c) must beNone

        // an import only counts it, and links the users page
        val imported = route(app,
          FakeRequest(POST, s"/admin/importusers?contestId=$c")
            .withSession(sessionFor(admin, contest.id): _*)
            .withFormUrlEncodedBody("userstoimport" -> s"User:${w("Placeholder Wiki").replace(' ', '_')}\na#b",
              "role" -> "jury")
            .withCSRFToken)
          .get
        status(imported) === SEE_OTHER
        flash(imported).get("users-added") must beSome(contain("Not added yet, as the wiki account is on an account"))
        flash(imported).get(UserController.WikiConfirmFlash) must beSome("1")
        UserContestJdbc.find(placeholder.getId, c) must beNone
        val importPage = route(app,
          FakeRequest(GET, s"/admin/importusers?contestId=$c")
            .withSession(sessionFor(admin, contest.id): _*)
            .withFlash(flash(imported).data.toSeq: _*))
          .get
        contentAsString(importPage) must contain("Confirm them on the users page")

        // confirmed: it joins (no password: nobody else can sign in to it), and the page says who can
        // give it a sign-in link
        val (done, lines) = accountLog(LogCapture.ids(accounts = Seq(admin.getId))) {
          val r = confirm(admin, c, w("Placeholder Wiki"), placeholder.id); status(r); r
        }
        status(done) === SEE_OTHER
        val text = flash(done).get("users-added").getOrElse("")
        text must contain("Existing accounts added to the contest: 1")
        text must contain("Placeholder Person, no email")
        text must contain("the person can sign in only with a link that root creates")
        UserContestJdbc.find(placeholder.getId, c) must beSome(UserContest(placeholder.getId, c, "jury"))
        lines must contain(s"add_confirmed_unverified_wiki accountId=${placeholder.getId} byAccountId=${admin.getId} " +
          s"contestId=$c role=jury matches=1 placeholder=true outcome=added verified=false")
      }
    }

    "say nothing about root's link to root, and keep a role without access as before" in {
      testDbApp { implicit app =>
        val w = wikiNames()
        val Seq(contest, otherContest) = newContests(2)
        val c = contest.getId
        val root = verifiedRoot(named = true)
        val placeholder = person("Root Placeholder", "", otherContest.id, "jury", verified = false, password = None,
          wiki = Some(w("Root Placeholder Wiki")))
        val done = confirm(root, c, w("Root Placeholder Wiki"), placeholder.id)
        status(done) === SEE_OTHER
        flash(done).get("users-added") must beSome(not(contain("root creates")))
        UserContestJdbc.find(placeholder.getId, c) must beSome(UserContest(placeholder.getId, c, "jury"))

        // board gives no access: it joins directly, no confirmation, as before A-3
        val admin = person("Admin", Unique.email("admin"), contest.id, "admin")
        val board =
          person("Board Member", Unique.email("board", "example.org"), None, verified = false,
            wiki = Some(w("Board Wiki")))
        val r = addRow(admin, c, w("Board Wiki"), "board")
        status(r) === SEE_OTHER
        UserContestJdbc.find(board.getId, c) must beSome(UserContest(board.getId, c, "board"))
      }
    }

    "add in the contest named by the URL, never switching the session's; without one, the session's" in {
      testDbApp { implicit app =>
        val w = wikiNames()
        val ac = adminContest(contests = 2, named = true)
        val (admin, contest, otherContest) = (ac.admin, ac.contests(0), ac.contests(1))
        val (c, o) = (contest.getId, otherContest.getId)
        TestData.addMembership(admin.getId, o, "admin")
        val target = person("Target", Unique.email("target", "example.org"), None, wiki = Some(w("Target Wiki")))
        val other = person("Other", Unique.email("other", "example.org"), None, wiki = Some(w("Other Wiki")))

        // the session's contest is the other one, the URL's this one: added to this one, the session's contest stays
        val r = confirm(admin, c, w("Target Wiki"), target.id, current = otherContest.id)
        status(r) === SEE_OTHER
        UserContestJdbc.findByUser(target.getId).map(_.contestId) === Seq(c)
        session(r).get(Secured.CurrentContestId).forall(_ == o.toString) must beTrue

        // no contest in the URL: the session's
        val bare = route(app,
          FakeRequest(POST, "/admin/users/add-wiki-confirmed")
            .withSession(sessionFor(admin, otherContest.id): _*)
            .withFormUrlEncodedBody("wikiAccount" -> w("Other Wiki"), "accountId" -> other.getId.toString,
              "role" -> "jury", "confirmed" -> "true").withCSRFToken)
          .get
        status(bare) === SEE_OTHER
        redirectLocation(bare) must beSome(routes.UserController.users(otherContest.id).url)
        UserContestJdbc.findByUser(other.getId).map(_.contestId) === Seq(o)
      }
    }

    "list only the accounts that aren't root, for an admin, where a root account shares the wiki account" in {
      testDbApp { implicit app =>
        val w = wikiNames()
        implicit val mat: Materializer = app.materializer
        val contest = newContest()
        val c = contest.getId
        // the root account first by id: the add row's match, yet never shown to an admin
        val rootAccount = person("Root Holder", Unique.email("root"), None, root = true, wiki = Some(w("Shared Wiki")))
        val admin = person("Admin", Unique.email("admin"), contest.id, "admin")
        val plain = person("Plain Holder", Unique.email("plain", "example.org"), None, wiki = Some(w("Shared Wiki")))
        val (page, lines) = accountLog(LogCapture.ids(accounts = Seq(admin.getId))) {
          val r = addRow(admin, c, w("Shared Wiki")); status(r); r
        }
        status(page) === OK
        val html = contentAsString(page)
        html must contain("Plain Holder")
        html must not(contain("Root Holder"))
        html must not(contain(s"""value="${rootAccount.getId}""""))
        lines must contain(s"wiki_confirm_page byAccountId=${admin.getId} contestId=$c matches=1")
        status(confirm(admin, c, w("Shared Wiki"), rootAccount.id)) === NOT_FOUND
        status(confirm(admin, c, w("Shared Wiki"), plain.id)) === SEE_OTHER
        UserContestJdbc.findByUser(rootAccount.getId) must beEmpty
      }
    }

    "mail the invitation only with Send an invitation email ticked on the page" in {
      testDbApp { implicit app =>
        val w = wikiNames()
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(named = true)
        val (admin, contest) = (ac.admin, ac.contest)
        val c = contest.getId
        val quiet =
          person("Quiet", Unique.email("quiet", "example.org"), None, verified = false, wiki = Some(w("Quiet Wiki")))
        val mailed =
          person("Mailed", Unique.email("mailed", "example.org"), None, verified = false, wiki = Some(w("Mailed Wiki")))
        val mail = new RecordingMail
        def post(wiki: String, account: User, send: Boolean) =
          call(userController(mail).confirmWikiAccount(contest.id),
            FakeRequest(POST, s"/admin/users/add-wiki-confirmed?contestId=$c")
              .withSession(sessionFor(admin, contest.id): _*)
              .withFormUrlEncodedBody(Seq("wikiAccount" -> wiki, "accountId" -> account.getId.toString,
                "role" -> "jury", "confirmed" -> "true") ++ (if (send) Seq("sendInvitation" -> "true") else Nil): _*)
              .withCSRFToken)

        val (notMailed, lines) = accountLog(LogCapture.ids(accounts = Seq(admin.getId))) {
          val r = post(w("Quiet Wiki"), quiet, send = false); status(r); r
        }
        status(notMailed) === SEE_OTHER
        mail.sent must beEmpty
        AccountTokenJdbc.findByUser(quiet.getId).map(t => (t.purpose, t.role)) ===
          Seq((AccountTokenJdbc.Invitation, Some("jury")))
        lines must contain(s"add_confirmed_unverified_wiki accountId=${quiet.getId} byAccountId=${admin.getId} " +
          s"contestId=$c role=jury matches=1 placeholder=false outcome=invited verified=false")

        status(post(w("Mailed Wiki"), mailed, send = true)) === SEE_OTHER
        mail.recipients === Seq(mailed.email)
        mail.sent.exists(_._4.contains("/invitation/")) must beTrue
      }
    }

    "log an account with an email but no password, which joins, as added, and count it as joined without a password" in {
      testDbApp { implicit app =>
        val w = wikiNames()
        val ac = adminContest(named = true)
        val (admin, contest) = (ac.admin, ac.contest)
        val c = contest.getId
        val noPassword =
          person("No Password", Unique.email("nopass", "example.org"), None, verified = false, password = None,
            wiki = Some(w("No Password Wiki")))
        val (r, lines) = accountLog(LogCapture.ids(accounts = Seq(admin.getId))) {
          val r = confirm(admin, c, w("No Password Wiki"), noPassword.id); status(r); r
        }
        status(r) === SEE_OTHER
        UserContestJdbc.find(noPassword.getId, c) must beSome(UserContest(noPassword.getId, c, "jury"))
        lines must contain(s"add_confirmed_unverified_wiki accountId=${noPassword.getId} byAccountId=${admin.getId} " +
          s"contestId=$c role=jury matches=1 placeholder=false outcome=added verified=false")
        // no mail ticked: no invitation to set its password is made
        AccountTokenJdbc.findByUser(noPassword.getId) must beEmpty
        // the page counts it as joined, without a way to sign in yet, not as invited
        val text = flash(r).get("users-added").get
        text must contain("Existing accounts added to the contest: 1.")
        text must contain("Of those who joined, without a way to sign in yet: 1. The role is theirs already; " +
          "the invitation only gives them a way to sign in.")
        text must not(contain("Invited (role given once they accept)"))
      }
    }

    "confirm after a name of the column's length typed in the add row, which refuses a longer one at its field" in {
      testDbApp { implicit app =>
        val w = wikiNames()
        implicit val mat: Materializer = app.materializer
        val ac = adminContest(named = true)
        val (admin, contest) = (ac.admin, ac.contest)
        val c = contest.getId
        val target = person("Target", Unique.email("target", "example.org"), None, wiki = Some(w("Long Name Wiki")))
        // longer than users.fullname: the add row's field error (controllers.ColumnLength), no confirmation asked
        val longer = addRow(admin, c, w("Long Name Wiki"), name = "N" * (User.FullnameMaxLength + 1))
        status(longer) === BAD_REQUEST
        contentAsString(longer) must contain(s"Maximum length is ${User.FullnameMaxLength}")
        val page = addRow(admin, c, w("Long Name Wiki"), name = "N" * User.FullnameMaxLength)
        status(page) === OK
        val kept = """name="typedName" value="([^"]*)"""".r.findFirstMatchIn(contentAsString(page)).map(_.group(1))
        kept must beSome("N" * User.FullnameMaxLength)
        val r = route(app,
          FakeRequest(POST, s"/admin/users/add-wiki-confirmed?contestId=$c")
            .withSession(sessionFor(admin, contest.id): _*)
            .withFormUrlEncodedBody("wikiAccount" -> w("Long Name Wiki"), "accountId" -> target.getId.toString,
              "role" -> "jury", "typedName" -> kept.get, "confirmed" -> "true").withCSRFToken)
          .get
        status(r) === SEE_OTHER
        UserContestJdbc.find(target.getId, c) must beSome(UserContest(target.getId, c, "jury"))
      }
    }

    "keep a typed name of the column's length in emoji whole, never cut inside a character, and confirm with it" in {
      testDbApp { implicit app =>
        val w = wikiNames()
        val ac = adminContest(named = true)
        val (admin, contest) = (ac.admin, ac.contest)
        val c = contest.getId
        val target = person("Target", Unique.email("target", "example.org"), None, wiki = Some(w("Emoji Name Wiki")))
        // a camera emoji (U+1F4F7): one character of users.fullname, two UTF-16 units
        val name = "\uD83D\uDCF7" * User.FullnameMaxLength
        val page = addRow(admin, c, w("Emoji Name Wiki"), name = name)
        val kept = Jsoup.parse(contentAsString(page)).select("input[name=typedName]").attr("value")
        val r = route(app,
          FakeRequest(POST, s"/admin/users/add-wiki-confirmed?contestId=$c")
            .withSession(sessionFor(admin, contest.id): _*)
            .withFormUrlEncodedBody("wikiAccount" -> w("Emoji Name Wiki"), "accountId" -> target.getId.toString,
              "role" -> "jury", "typedName" -> name, "confirmed" -> "true").withCSRFToken)
          .get
        (status(page) === OK) and (kept === name) and (status(r) === SEE_OTHER) and
          (UserContestJdbc.find(target.getId, c) must beSome(UserContest(target.getId, c, "jury")))
      }
    }

    "refuse a pick the wiki account doesn't name, a deleted or root account, and a role that isn't one" in {
      testDbApp { implicit app =>
        val w = wikiNames()
        val ac = adminContest(named = true)
        val (admin, contest) = (ac.admin, ac.contest)
        val c = contest.getId
        val named = person("Named", Unique.email("named", "example.org"), None, wiki = Some(w("Named Wiki")))
        val other = person("Other", Unique.email("other", "example.org"), None, wiki = Some(w("Other Wiki")))

        // a forged id: an account the wiki account doesn't name
        status(confirm(admin, c, w("Named Wiki"), other.id)) === NOT_FOUND
        // an id no account has: the database assigns ids from 1,000,000 (testing practices §2.1a)
        status(confirm(admin, c, w("Named Wiki"), Some(999999L))) === NOT_FOUND
        UserContestJdbc.findByUser(other.getId) must beEmpty

        // its wiki account changed meanwhile: no longer one it names
        User.setWikiAccount(named.getId, Some(w("Renamed Wiki")))
        status(confirm(admin, c, w("Named Wiki"), named.id)) === NOT_FOUND
        UserContestJdbc.findByUser(named.getId) must beEmpty

        // deleted (retired)
        val gone = person("Gone", Unique.email("gone", "example.org"), None, wiki = Some(w("Gone Wiki")))
        sql"UPDATE users SET deleted_at = NOW() WHERE id = ${gone.getId}".update.apply()
        status(confirm(admin, c, w("Gone Wiki"), gone.id)) === NOT_FOUND
        UserContestJdbc.findByUser(gone.getId) must beEmpty

        // a root account, for an admin (L1): never shown, never added; the add row says add by email
        val rootAccount = person("Root Holder", Unique.email("root"), None, root = true, wiki = Some(w("Root Wiki")))
        status(confirm(admin, c, w("Root Wiki"), rootAccount.id)) === NOT_FOUND
        val row = addRow(admin, c, w("Root Wiki"))
        status(row) === SEE_OTHER
        flash(row).get("users-added") must beSome(contain("Add them by email."))
        UserContestJdbc.findByUser(rootAccount.getId) must beEmpty

        // not a role, not a wiki account
        val target = person("Target", Unique.email("target", "example.org"), None, wiki = Some(w("Target Wiki")))
        status(confirm(admin, c, w("Target Wiki"), target.id, role = "root")) === BAD_REQUEST
        status(confirm(admin, c, "a|b", target.id)) === BAD_REQUEST
        UserContestJdbc.findByUser(target.getId) must beEmpty
        changes(target) must beEmpty
      }
    }

    "give signed-out users, organizers, jurors, inactive members and other contests' admins nothing" in {
      testDbApp { implicit app =>
        val w = wikiNames()
        val Seq(contest, otherContest) = newContests(2)
        val (c, o) = (contest.getId, otherContest.getId)
        val target = person("Target", Unique.email("target", "example.org"), None, wiki = Some(w("Target Wiki")))
        val signedOut = route(app,
          FakeRequest(POST, s"/admin/users/add-wiki-confirmed?contestId=$c")
            .withFormUrlEncodedBody("wikiAccount" -> w("Target Wiki"), "accountId" -> target.getId.toString,
              "role" -> "jury", "confirmed" -> "true"))
          .get
        status(signedOut) === SEE_OTHER
        redirectLocation(signedOut) must beSome(startWith("/auth"))
        for (role <- Seq("organizer", "jury", "no", "staff")) {
          val user = person(role, Unique.email(role), contest.id, role)
          status(confirm(user, c, w("Target Wiki"), target.id)) === FORBIDDEN
          // nor the add row's page: an organizer's or a juror's save adds nobody
          status(addRow(user, c, w("Target Wiki"))) !== OK
        }
        val otherAdmin = person("Other Admin", Unique.email("admin20"), otherContest.id, "admin")
        for (current <- Seq(o, c))
          status(confirm(otherAdmin, c, w("Target Wiki"), target.id, current = Some(current))) === FORBIDDEN
        UserContestJdbc.findByUser(target.getId) must beEmpty
        changes(target) must beEmpty
      }
    }

    "make the notice's comment one the edit form refuses" in {
      for (typed <- Seq(UserService.WikiConfirmedComment, " Wiki account unverified,  confirmed by the ADMIN "))
        UserController.editExtrasForm.bind(Map("comment" -> typed)).hasErrors must beTrue
      UserController.editExtrasForm.bind(Map("comment" -> "wiki account confirmed")).hasErrors must beFalse
    }

    "need the CSRF token, through the router" in {
      withCsrfApp { app =>
        val w = wikiNames()
        implicit val a: Application = app
        val root = verifiedRoot()
        val contest = newContest()
        val target = person("Target", Unique.email("target", "example.org"), None, wiki = Some(w("Target Wiki")))
        val sessionToken = csrfToken(app)
        def request(
            token: Option[String]) = FakeRequest(POST, s"/admin/users/add-wiki-confirmed?contestId=${contest.getId}")
          .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
          .withSession(Secured.UserName -> root.email, "csrfToken" -> sessionToken)
          .withFormUrlEncodedBody(Seq("wikiAccount" -> w("Target Wiki"), "accountId" -> target.getId.toString,
            "role" -> "jury", "confirmed" -> "true") ++ token.map("csrfToken" -> _): _*)
        status(route(app, request(None)).get) === FORBIDDEN
        UserContestJdbc.findByUser(target.getId) must beEmpty
        status(route(app, request(Some(sessionToken))).get) === SEE_OTHER
        UserContestJdbc.findByUser(target.getId).map(_.contestId) === Seq(contest.getId)
      }
    }
  }
}
