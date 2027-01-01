package gatling.setup

import controllers.SessionLifetime
import db.scalikejdbc.{
  AccountTokenJdbc,
  ContestJuryJdbc,
  ImageJdbc,
  Rates,
  Round,
  RoundImageJdbc,
  User,
  UserIdentity,
  UserIdentityJdbc
}
import play.api.libs.json.Json
import play.api.mvc.RequestHeader
import play.api.test.FakeRequest
import scalikejdbc._
import services.diagnostics.ContestHealth
import services.distribution.{RoundDistributionHandler, RoundRebalanceHandler, RoundSourceSnapshot}
import services.{AccountTokenService, ImageService, PasswordHasher, RoundService}
import testkit.TestData
import ua.org.wikimedia.wlx.jury.CriteriaRate
import ua.org.wikimedia.wlx.jury.cmd.FilterReason

import java.io.File
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.sql.Timestamp
import java.time.{Duration, Instant, LocalDate, ZoneId, ZonedDateTime}

/** Serves the Gatling fixture (GatlingTestFixture: a MariaDB testcontainer restored from
  * `data/cache/`, the app in a TestServer) for UI screenshots
  * (docs/performance/practices.md §1.7; 98a8a79e:docs/plans/2026-10-31-theme-modes-and-design-system.md, "Screenshots") and for trying the
  * app locally ("Running the fixture locally" there).
  *
  * The fixture's images have titles but no url ([[GatlingDbSetup]] loads them from a CSV), so it
  * first sets each missing url to the file's on Commons ([[CommonsFileUrl]]), in this run's
  * container only, never in the cached dump the Gatling runs restore: the pages then show
  * thumbnails, through the image proxy or from upload.wikimedia.org (network needed).
  * `scripts/ui-shots.py` answers those requests with a placeholder, so its shots don't depend
  * on the network.
  *
  * It then writes `target/ui-shots/server.json`: the base URL, the contest and
  * round ids, a juror with images in both rounds (id, login, password), the organizer
  * (an admin of the contest), a root account (created here) and the juror's first page id in the binary and the rated round;
  * for the browser tests (browser-test/), an account with the contest's organizer role (created here) and up to
  * eight jurors with files in both rounds, each with its first page id in each, three accounts
  * in no contest for the users page's search (one per engine), three pairs for the Edit user
  * form's "wiki account taken" panel (one per engine), and per engine four groups of
  * possible duplicates for the duplicates report (their shared wiki accounts; none in docs mode), and per engine a
  * juror of both rounds for the screen profile's spec alone (`screenJurors`).
  * Then it serves until `target/ui-shots/server.stop` exists (or the process is killed) and exits,
  * stopping the server and the container.
  *
  * {{{
  * java -jar sbt-launch.jar 'set Test / unmanagedClasspath += Attributed.blank((Assets / packageBin).value)' \
  *     'Test/runMain gatling.setup.UiShotsServer'
  * }}}
  * `scripts/ui-shots.py shoot --start-server` runs it, waits for `server.json`, takes the
  * screenshots and stops it.
  */
object UiShotsServer {
  private val dir = new File("target/ui-shots")
  private val readyFile = new File(dir, "server.json")
  private val stopFile = new File(dir, "server.stop")

  def main(args: Array[String]): Unit = {
    val status = try { run(); 0 }
    catch {
      case error: Throwable => error.printStackTrace(); 1
    }
    sys.exit(status)
  }

  private def q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

  private def run(): Unit = {
    require(!GatlingConfig.external, "Use the disposable fixture, never an external target")
    dir.mkdirs()
    readyFile.delete()
    stopFile.delete()
    // Play's Assets serves public/ from the classpath, which the test classpath lacks unless
    // the run adds the packaged assets (scripts/ui-shots.py does): pages without their CSS
    // and scripts are no use for screenshots
    require(getClass.getClassLoader.getResource("public/stylesheets/main.css") != null,
      "public/ assets aren't on the classpath: run with " +
        "'set Test / unmanagedClasspath += Attributed.blank((Assets / packageBin).value)'")

    // the browser tests' colour set filter (FixtureStyleFilter), in this server's app only: set before the fixture
    // object builds its app, which the next line starts; the load tests never set it
    sys.props(FixtureStyleFilter.Property) = "on"
    // Google sign-in on 127.0.0.1 (GatlingTestFixture.providerConfig), for passwords.spec.js
    sys.props("ui.provider") = "on"
    val f = GatlingTestFixture
    implicit val session: DBSession = AutoSession

    val (jurorId, jurorEmail, jurorPassword) = f.jurorsIn(Some(f.roundBinaryId))
      .find(j => f.roundsOf(j._1).contains(f.roundRatingId))
      .orElse(f.jurorsIn(Some(f.roundBinaryId)).headOption)
      .getOrElse(sys.error("No juror with images in the binary round"))
    // a juror's first file in a round (0 without one)
    def firstPage(juror: Long, round: Long): Long =
      sql"SELECT MIN(page_id) FROM vote WHERE jury_id = $juror AND round_id = $round"
        .map(_.longOpt(1)).single().flatten.getOrElse(0L)
    val pageId = Some(firstPage(jurorId, f.roundBinaryId)).filter(_ > 0)
      .getOrElse(sys.error("The juror has no images"))
    // the juror's first file in the rated round, for the large view's stars (0 without one)
    val ratedPageId = firstPage(jurorId, f.roundRatingId)
    // the user guides' screenshots (-Dui.images=docs): this juror's email is verified, as a
    // person's is who accepted an invitation, so that the profile shows no "unverified" badge
    if (sys.props.get("ui.images").contains("docs"))
      sql"UPDATE users SET email_verified_at = NOW() WHERE id = $jurorId".update()
    // and the binary round has a conflict of interest: its last file is by Juror 12 (its author
    // that juror's wiki account), so that its statistics page's "Matching files: disqualified files
    // and conflicts of interest" stays a link with a count (with none, roundstat-counts.js makes it
    // plain text) and Matching files' Disqualified tab, which the organizer guide shows next, lists the file. In this run's container
    // only; the browser tests' rounds have no conflicts (a left-out conflict takes the round form's cut its link to the
    // rated round's view: cut-picker.spec.js; their table of people is the conflicts round's, below)
    if (sys.props.get("ui.images").contains("docs")) {
      val (coiEmail, coiAccount) = ("juror12@gatling.test", "Juror 12")
      val coiJuror = f.jurors.find(_._2 == coiEmail).map(_._1).getOrElse(sys.error(s"No juror $coiEmail"))
      val coiPage = sql"""SELECT MAX(page_id) FROM round_image WHERE round_id = ${f.roundBinaryId}
                          AND status = ${RoundImageJdbc.Status.In}"""
        .map(_.longOpt(1)).single().flatten.getOrElse(sys.error("The binary round has no files"))
      sql"UPDATE images SET author = $coiAccount WHERE page_id = $coiPage".update()
      User.setWikiAccount(coiJuror, Some(coiAccount))
    }
    // the rated round's directions for jurors, coordinator note and informational deadline (V119): the
    // browser tests' pages of it (the accessibility tour's large view, large-side.spec.js's organizer
    // view, the galleries) have its Directions button and dialog. Not for the guides' screenshots, which show the
    // rounds as before
    if (!sys.props.get("ui.images").contains("docs"))
      Round.setDetails(f.roundRatingId,
        Some("Rate the photograph, not the monument's fame.\nUse the whole scale: 1 is weak, 5 is excellent."),
        Some("Set up from the regional lists; results due to the national jury."),
        Some(LocalDate.of(2026, 12, 15)))
    // the browser tests' change of a running round's upload dates (source-apply.spec.js): every file's first upload
    // recorded and checked, so that no preview or apply asks Commons; an even page id's on 10 September 2025, an odd
    // one's on 10 August 2025 (noon UTC), so that a custom range of September 2025 leaves the odd ones out. Not for the
    // guides' screenshots, whose files are uploaded within the contest's period (docsStates, F2)
    if (!sys.props.get("ui.images").contains("docs")) {
      val (september, august) = (Instant.parse("2025-09-10T12:00:00Z").toEpochMilli,
        Instant.parse("2025-08-10T12:00:00Z").toEpochMilli)
      sql"""UPDATE images SET first_upload_ms = IF(MOD(page_id, 2) = 0, $september, $august), first_upload_checked = TRUE
            WHERE first_upload_checked = FALSE""".update()
    }
    // the browser tests (browser-test/): jurors with files in both rounds, each engine voting
    // as its own juror and signing in and out as another, so engines may share one server
    val listedJurors = f.jurorsIn(Some(f.roundBinaryId)).filter(j => f.roundsOf(j._1).contains(f.roundRatingId)).take(8)
    val jurors = listedJurors.map { case (id, email, password) =>
      s"""{"id": $id, "login": ${q(email)}, "password": ${q(password)}, """ +
        s""""pageId": ${firstPage(id, f.roundBinaryId)}, "ratedPageId": ${firstPage(id, f.roundRatingId)}}"""
    }
    // a file of the binary round that none of the listed jurors (nor the first juror) has there,
    // and a juror who has it: where voting.spec.js writes a comment for the comments links, so the
    // listed jurors' views keep having none (navbar.spec.js). Comments are the contest's, every
    // round's views count them, so the file the fewest listed jurors have in the other rounds
    // (none if there is one; the fixture's rated round may give every file to one of them, then
    // their rated-round views count it: commentFile's otherRounds says how many); (0, 0, 0) if
    // every binary file is theirs
    val listedIds = (jurorId +: listedJurors.map(_._1)).distinct
    val (commentJuror, commentPage, commentOthers) =
      sql"""SELECT v.jury_id, v.page_id,
                  (SELECT COUNT(*) FROM vote o WHERE o.page_id = v.page_id AND o.jury_id IN ($listedIds)) AS others
           FROM vote v WHERE v.round_id = ${f.roundBinaryId}
           AND NOT EXISTS (SELECT 1 FROM vote w WHERE w.round_id = v.round_id AND w.page_id = v.page_id
                           AND w.jury_id IN ($listedIds))
           ORDER BY others, v.page_id LIMIT 1""".map(r => (r.long(1), r.long(2), r.long(3))).single().getOrElse(
        (0L, 0L, 0L))
    // Jurors and voting's typed-text test (browser-test/tests/organizer.spec.js) pauses and resumes a juror of the
    // binary round: one for each engine, whom no spec signs in as or reads (none of the listed jurors, the first
    // juror, the comment file's juror, nor juror20, whose row organizer.spec.js reads)
    val pauseJurors = f.jurorsIn(Some(f.roundBinaryId))
      .filterNot { case (id, email, _) =>
        listedIds.contains(id) || id == commentJuror || email == "juror20@gatling.test"
      }
      .take(3)
    // screen-profile.spec.js's jurors, one for each engine, with files in both rounds, whom no other spec signs in as:
    // an account's stored screen profile is the account's, and every other juror's page stores its own screen's (the
    // browser tests' default 1920 x 1080 screen), which would reach the spec's pages between its visits. None of the
    // listed jurors, the comment file's juror, the pause jurors, juror20 (organizer.spec.js reads its row) nor juror12
    // (the guides' conflict of interest)
    val pauseShown = pauseJurors.map { case (id, email, _) => s"""{"id": $id, "login": ${q(email)}}""" }
    val pausedIds = pauseJurors.map(_._1).toSet
    val screenJurors = f.jurorsIn(Some(f.roundBinaryId))
      .filter(j => f.roundsOf(j._1).contains(f.roundRatingId))
      .filterNot { case (id, email, _) =>
        listedIds.contains(id) || id == commentJuror || pausedIds.contains(id) ||
          Set("juror20@gatling.test", "juror12@gatling.test").contains(email)
      }
      .take(3).map { case (id, email, password) =>
        s"""{"id": $id, "login": ${q(email)}, "password": ${q(password)}}"""
      }
    val (_, orgEmail, orgPassword) = f.organizer
    // a root account, in this run's container only, for the root-only pages (the contests page)
    val (rootEmail, rootPassword) = ("root@ui-shots.test", "rootpass")
    if (User.findByEmail(rootEmail).isEmpty)
      TestData.createAccount(fullname = "Root", email = rootEmail,
        passwordHash = PasswordHasher.default.hash(rootPassword),
        roles = Set(User.ROOT_ROLE), contestId = None)
    // root accounts for the trials (controllers.FeatureFlag, root only), three per engine, each choosing Continuous
    // and switching a trial on in a session of its own: the first three tile-loading.spec.js's, the next three
    // files-loading.spec.js's, the last three tile-window.spec.js's (their tests run beside each other); no other
    // spec's root changes. In this run's container only; not in the guides' screenshot mode (the specs skip without
    // them)
    val trialRoots = if (f.docsPhotos.nonEmpty) Seq.empty[String]
    else (1 to 9).map { n =>
      val (email, password) = (s"trial-root-$n@ui-shots.test", s"trial-root-$n-pass")
      if (User.findByEmail(email).isEmpty)
        TestData.createAccount(fullname = s"Trial Root $n", email = email,
          passwordHash = PasswordHasher.default.hash(password), roles = Set(User.ROOT_ROLE), contestId = None)
      s"""{"login": ${q(email)}, "password": ${q(password)}}"""
    }
    // an account with the contest's organizer role (the fixture's organizer is its admin), in
    // this run's container only
    val (orgRoleEmail, orgRolePassword) = ("organizer-role@ui-shots.test", "orgrolepass")
    if (User.findByEmail(orgRoleEmail).isEmpty)
      TestData.createAccount(fullname = "Organizer role", email = orgRoleEmail,
        passwordHash = PasswordHasher.default.hash(orgRolePassword),
        roles = User.ORG_COM_ROLES, contestId = Some(f.contestId))
    // accounts in no contest, one per engine, for the users page's search (users.spec.js): an
    // unverified email with a password, so "Add to this contest" invites them (no membership) and
    // the test cancels the invitation; in this run's container only
    val searchTargets = (1 to 3).map { n =>
      val (name, email) = (s"Search Target $n", s"search-target-$n@ui-shots.test")
      val id = User.findByEmail(email).headOption.map(_.getId).getOrElse(
        TestData.createAccount(fullname = name, email = email,
          passwordHash = PasswordHasher.default.hash(s"target-$n-pass"), roles = Set.empty,
          contestId = None).getId)
      s"""{"id": $id, "name": ${q(name)}, "login": ${q(email)}}"""
    }
    // pairs, one per engine, for the Edit user form's "wiki account taken" panel (users.spec.js):
    // a member of the contest with no role (no juror list or count shows it) and no wiki account,
    // which the test edits, and an account in no contest with the wiki account it types, an
    // unverified email and a password, so that "Add that account instead" invites it and the test
    // cancels the invitation; the edited account is never saved. In this run's container only
    val wikiTaken = (1 to 3).map { n =>
      def account(name: String, email: String, contestId: Option[Long], roles: Set[String]) =
        User.findByEmail(email).headOption.map(_.getId).getOrElse(
          TestData.createAccount(fullname = name, email = email,
            passwordHash = PasswordHasher.default.hash(s"taken-$n-pass"), roles = roles,
            contestId = contestId).getId)
      val edited = account(s"Taken Edited $n", s"taken-edited-$n@ui-shots.test", Some(f.contestId),
        Set(User.NO_ROLE))
      val (targetName, targetEmail, wiki) = (s"Taken Target $n", s"taken-target-$n@ui-shots.test", s"Taken Wiki $n")
      val target = account(targetName, targetEmail, None, Set.empty)
      User.setWikiAccount(target, Some(wiki))
      s"""{"edited": {"id": $edited, "name": ${q(s"Taken Edited $n")}}, "target": {"id": $target, """ +
        s""""name": ${q(targetName)}, "login": ${q(targetEmail)}, "wiki": ${q(wiki)}}}"""
    }
    // pairs, one per engine, for adding by a wiki account nobody verified (users.spec.js, accounts
    // plan A-3): two accounts in no contest with one wiki account, each an unverified email and a
    // password, so that the confirmed one gets an invitation (no membership), which the test
    // cancels; in this run's container only
    val wikiConfirm = (1 to 3).map { n =>
      val wiki = s"Confirm Wiki $n"
      def account(name: String, email: String) =
        User.findByEmail(email).headOption.map(_.getId).getOrElse {
          val id = TestData.createAccount(fullname = name, email = email,
            passwordHash = PasswordHasher.default.hash(s"confirm-$n-pass"), roles = Set.empty,
            contestId = None).getId
          User.setWikiAccount(id, Some(wiki))
          id
        }
      val (targetName, targetEmail, otherName) =
        (s"Confirm Target $n", s"confirm-target-$n@ui-shots.test", s"Confirm Other $n")
      val target = account(targetName, targetEmail)
      val other = account(otherName, s"confirm-other-$n@ui-shots.test")
      s"""{"wiki": ${q(wiki)}, "target": {"id": $target, "name": ${q(targetName)}, "login": ${q(targetEmail)}}, """ +
        s""""other": {"id": $other, "name": ${q(otherName)}}}"""
    }
    // "Add people from another of your contests" (users.spec.js): a source contest and a target
    // contest of their own (the fixture's admin keeps one contest, so no other test's session lands
    // elsewhere), an admin of both, and in the source, per engine three jurors with a verified
    // email and a password (each added joins at once; a rerun takes the next) and one account
    // known only by a wiki account nobody verified (tickable there too). Not in the guides'
    // screenshot mode; in this run's container only
    val addFrom: String = if (f.docsPhotos.nonEmpty) "null"
    else {
      import db.scalikejdbc.{ContestJuryJdbc, User, UserContestJdbc}
      def contest(name: String, year: Int) =
        ContestJuryJdbc.findAll().find(c => c.name == name && c.year == year).map(_.getId)
          .getOrElse(TestData.insertContest(name, year, "Ukraine").getId)
      val (source, target) = (contest("UI add-from source", 2025), contest("UI add-from target", 2026))
      def account(name: String, email: String, password: String, contestId: Long, role: String,
          wiki: Option[String] = None): Long =
        User.findByEmail(email).headOption.map(_.getId).getOrElse(
          TestData.createAccountIn(User(name, email, None, Set(role), Some(PasswordHasher.default.hash(password)),
            Some(contestId), wikiAccount = wiki,
            emailVerifiedAt = Some(ZonedDateTime.now)))
            .getId)
      val (adminEmail, adminPassword) = ("addfrom-admin@ui-shots.test", "addfrompass")
      val admin = account("Add-from Admin", adminEmail, adminPassword, target, User.ADMIN_ROLE)
      UserContestJdbc.createMembership(admin, source, User.ADMIN_ROLE)
      val wikiOnlyName = "Add-from Wiki Only"
      if (User.findByAccount(wikiOnlyName).isEmpty)
        TestData.createAccountIn(
          User(wikiOnlyName, "", None, Set(User.JURY_ROLE), None, Some(source), wikiAccount = Some(wikiOnlyName)))
      val targets = (1 to 3).map { n =>
        (1 to 3).map { k =>
          val name = s"Add-from Juror $n-$k"
          val id = account(name, s"addfrom-$n-$k@ui-shots.test", s"addfrom-$n-$k-pass", source, User.JURY_ROLE)
          s"""{"id": $id, "name": ${q(name)}}"""
        }.mkString("[", ", ", "]")
      }
      s"""{"sourceId": $source, "targetId": $target, "admin": {"login": ${q(adminEmail)}, """ +
        s""""password": ${q(adminPassword)}}, "wikiOnly": ${q(wikiOnlyName)}, "targets": [${targets.mkString(", ")}]}"""
    }
    // pairs for retiring an account from the "wiki account taken" panel (users.spec.js, accounts
    // plan A-4), per engine three, as root in a contest of their own with no rounds (a round job another
    // test queues in the fixture's contest, review.spec.js's say, would refuse a retirement): an empty
    // member without a role, with a wiki account of its own (so the panel shows the
    // conflict-of-interest change), which the test retires, and an account in no contest with the
    // wiki account it types, which "Add that account instead" adds with that role. A retirement
    // can't be undone, so a rerun takes the next pair. Not in the guides' screenshot mode; in this
    // run's container only
    val retireContest: Option[Long] = Option.when(f.docsPhotos.isEmpty) {
      val name = "UI retire contest"
      ContestJuryJdbc.findAll().find(_.name == name).map(_.getId)
        .getOrElse(TestData.insertContest(name, 2026, "Ukraine").getId)
    }
    val retireTargets = (1 to 3).map { n =>
      val pairs = for (contestId <- retireContest.toSeq; k <- 1 to 3) yield {
        def account(name: String, email: String, contest: Option[Long], roles: Set[String], wiki: String) =
          User.findByEmail(email).headOption.map(_.getId).getOrElse(
            TestData.createAccountIn(User(name, email, None, roles,
              Some(PasswordHasher.default.hash(s"retire-$n-$k-pass")), contest,
              wikiAccount = Some(wiki)))
              .getId)
        val (editedName, oldWiki) = (s"Retire Edited $n-$k", s"Retire Old $n-$k")
        val (targetName, targetEmail, wiki) =
          (s"Retire Target $n-$k", s"retire-target-$n-$k@ui-shots.test", s"Retire Wiki $n-$k")
        val edited = account(editedName, s"retire-edited-$n-$k@ui-shots.test", Some(contestId),
          Set(User.NO_ROLE), oldWiki)
        val target = account(targetName, targetEmail, None, Set.empty, wiki)
        s"""{"contestId": $contestId, "edited": {"id": $edited, "name": ${q(editedName)}, "wiki": ${q(oldWiki)}}, """ +
          s""""target": {"id": $target, "name": ${q(targetName)}, "login": ${q(targetEmail)}, "wiki": ${q(wiki)}}}"""
      }
      pairs.mkString("[", ", ", "]")
    }
    // possible duplicates for the duplicates report (duplicates.spec.js), per engine four groups of
    // three accounts with one wiki account written three ways (the account join plan's J-1): the
    // first a member of the contest without a role (so the contest's report lists the group, its
    // email in full), the others in no contest (masked). A test keeps one group apart, so a rerun
    // takes the next. Not in the guides' screenshot mode (-Dui.images=docs), whose users page
    // shows the contest's members; in this run's container only
    val duplicateGroups = (1 to 3).map { n =>
      val names = (1 to 4).map { k =>
        val wiki = s"Dup Target $n-$k"
        Seq(("a", wiki, Some(f.contestId)), ("b", s"dup_target $n-$k", None), ("c", s"User:$wiki", None))
          .foreach { case (x, stored, contest) =>
            val email = s"dup-$n-$k-$x@ui-shots.test"
            if (f.docsPhotos.isEmpty && User.findByEmail(email).isEmpty)
              TestData.createAccountIn(User(s"Duplicate $n-$k ${x.toUpperCase}", email, None,
                if (contest.isDefined) Set("no") else Set.empty,
                Some(PasswordHasher.default.hash(s"dup-$n-$k-$x-pass")), contest, wikiAccount = Some(stored)))
          }
        q(wiki)
      }
      if (f.docsPhotos.isEmpty) names.mkString("[", ", ", "]") else "[]"
    }
    // accounts to join (the account join plan's J-2, duplicates.spec.js), per engine three pairs, as
    // root in a contest of their own with no rounds (a round job another test queues in the
    // fixture's contest would refuse a join): two members without a role and with one wiki account
    // written two ways, the joined one with a Google sign-in (the preview lists it as unlinked). A
    // join can't be undone, so a rerun takes the next pair. Not in the guides' screenshot mode
    val joinContest: Option[Long] = Option.when(f.docsPhotos.isEmpty) {
      val name = "UI join contest"
      ContestJuryJdbc.findAll().find(_.name == name).map(_.getId)
        .getOrElse(TestData.insertContest(name, 2026, "Ukraine").getId)
    }
    val joinPairs = (1 to 3).map { n =>
      val pairs = for (contestId <- joinContest.toSeq; k <- 1 to 3) yield {
        def account(name: String, email: String, wiki: String) =
          User.findByEmail(email).headOption.map(_.getId).getOrElse(
            TestData.createAccountIn(User(name, email, None, Set("no"),
              Some(PasswordHasher.default.hash(s"join-$n-$k-pass")), Some(contestId),
              wikiAccount = Some(wiki)))
              .getId)
        val (keptName, joinedName) = (s"Join Kept $n-$k", s"Join Joined $n-$k")
        val kept = account(keptName, s"join-kept-$n-$k@ui-shots.test", s"Join Wiki $n-$k")
        val joined = account(joinedName, s"join-joined-$n-$k@ui-shots.test", s"join_wiki $n-$k")
        if (UserIdentityJdbc.findByUser(joined).isEmpty)
          UserIdentityJdbc.create(UserIdentity("google", s"join-$n-$k", joined,
            Some(s"join-joined-$n-$k@gmail.ui-shots.test"), Some(s"Joined G $n-$k")))
        s"""{"contestId": $contestId, "wiki": ${q(s"Join Wiki $n-$k")}, "kept": {"id": $kept, "name": ${q(keptName)}}, """ +
          s""""joined": {"id": $joined, "name": ${q(joinedName)}}}"""
      }
      pairs.mkString("[", ", ", "]")
    }
    // the contest health page's Nepal case (health.spec.js, support diagnostics plan D-1a): an old
    // international WLE 2020 contest of its own, reused for WLM 2026 in Nepal: 20 of the fixture's
    // files in its country categories, 12 in none (imported from the WLM 2026 Nepal category), its
    // import jobs (done: the scheduler never takes them), round 1 of every file and round 2 from
    // round 1's selected files, empty, both without jurors (no juror's menus change). Root opens it
    // (no member's contest menu changes either). Not in the guides' screenshot mode
    val healthContest: Option[Long] = Option.when(f.docsPhotos.isEmpty) {
      val name = "Wiki Loves Earth"
      ContestJuryJdbc.findAll().find(c => c.name == name && c.year == 2020).map(_.getId).getOrElse {
        import db.scalikejdbc.{CategoryJdbc, CategoryLinkJdbc, ContestJuryJdbc, Round}
        import services.imports.{ImageImportHandler, ImportParams, ImportState}
        import services.jobs.{JobJdbc, JobStatus, NewJob, Progress}
        import play.api.libs.json.Json
        val nepalSource = "Category:Images from Wiki Loves Monuments 2026 in Nepal"
        val contest = TestData.insertContest(name, 2020, "")
        val id = contest.getId
        val files = sql"SELECT page_id FROM images ORDER BY page_id LIMIT 32".map(_.long(1)).list()
        val (old, nepal) = files.splitAt(20)
        DB.localTx { implicit session =>
          val categoryId = TestData.findOrInsertCategory(ImageService.ownCategory(id))
          TestData.setContestSource(id, Some(nepalSource))
          TestData.setContestCategory(id, categoryId)
          CategoryLinkJdbc.linkIgnore(categoryId, files)
          val prefix = "Category:Images from Wiki Loves Earth 2020 in "
          CategoryLinkJdbc.addCountries(old.zipWithIndex.map { case (p, i) =>
            p -> (prefix + (if (i < 8) "Armenia" else if (i < 14) "Sri Lanka" else "Bhutan"))
          })
          def job(source: String, st: ImportState, at: Option[Instant] = None): Long = {
            val params = ImportParams(id, ImageImportHandler.Mode.Import, source, Some(categoryId))
            val jobId = JobJdbc.insert(
              NewJob(ImageImportHandler.Kind, Some(id), Some(ImageImportHandler.SubjectType),
                Some(id), params = Json.toJsObject(params)),
              None)
            JobJdbc.update(jobId, JobStatus.Done, Json.toJsObject(st), Progress(), None)
            at.foreach(t => sql"UPDATE job SET created_at = ${Timestamp.from(t)} WHERE id = $jobId".update())
            jobId
          }
          // imported again since imports record countries (ContestHealth.Countries): its files have theirs
          job("Category:Images from Wiki Loves Earth 2020", ImportState(seen = 20, inserted = 20),
            at = Some(
              ContestHealth.Settings().countriesRecordedSince.plus(Duration.ofDays(1))))
          job("Wiki Loves Monuments 2026 in Nepal", ImportState(seen = 40, notInCountries = 40, byCountry = Some(true)))
          job(nepalSource, ImportState(seen = 12, inserted = 12))
          job("Commons:Wiki Loves Monuments 2026 in Nepal/Winners",
            ImportState(seen = 15, linked = 3, notInCountries = 12, byCountry = Some(true)))
        }
        val r1 = TestData.insertRound(Round(None, 1, Some("All files"), id, active = true)).getId
        val r2 = TestData.insertRound(Round(None, 2, Some("Selected"), id, active = true, previous = Some(r1.toString),
          prevSelectedBy = Some(1)))
          .getId
        DB.localTx { implicit session =>
          sql"UPDATE round SET status = 'active' WHERE id IN ($r1, $r2)".update()
          sql"INSERT INTO round_image (round_id, page_id, status, added_how) VALUES (?, ?, 'in', 'fill')"
            .batch(files.map(p => Seq(r1, p)): _*).apply()
          val jobId = JobJdbc.insert(
            NewJob(RoundDistributionHandler.Kind, Some(id),
              Some(RoundDistributionHandler.SubjectType), Some(r2)),
            None)
          JobJdbc.update(jobId, JobStatus.Done,
            Json.obj("phase" -> "verify", "candidatesSeen" -> 0, "imagesAdded" -> 0,
              "imagesBefore" -> 0),
            Progress(), None)
        }
        id
      }
    }
    // jurors whose only round is stopped (sign-in.spec.js, the sign-in's redirect of 2026-11-19):
    // per engine one, in a contest of its own with one stopped round, so that their start page
    // lists it as closed; each signs in and out in its own session. Not in the guides' screenshot
    // mode; in this run's container only
    val closedRoundJurors: Seq[String] = if (f.docsPhotos.nonEmpty) Nil
    else {
      import db.scalikejdbc.{ContestJuryJdbc, Round, RoundUser, User}
      val name = "UI closed rounds"
      val contest = ContestJuryJdbc.findAll().find(_.name == name).map(_.getId)
        .getOrElse(TestData.insertContest(name, 2026, "Ukraine").getId)
      val round = Round.findByContest(contest).headOption
        .getOrElse(TestData.insertRound(Round(None, 1, name = Some("Closed round"), contestId = contest, active = false)))
      (1 to 3).map { n =>
        val (email, password) = (s"closed-round-$n@ui-shots.test", s"closed-round-$n-pass")
        val id = User.findByEmail(email).headOption.map(_.getId).getOrElse(
          TestData.createAccountIn(User(s"Closed Round Juror $n", email, None, Set(User.JURY_ROLE),
            Some(PasswordHasher.default.hash(password)), Some(contest),
            emailVerifiedAt = Some(ZonedDateTime.now)))
            .getId)
        if (!User.isRoundJuror(round.getId, id))
          TestData.addRoundUsers(round, Seq(RoundUser(round.getId, id, User.JURY_ROLE, active = true)))
        s"""{"id": $id, "name": ${q(s"Closed Round Juror $n")}, "login": ${q(email)}, "password": ${q(password)}, """ +
          s""""roundId": ${round.getId}}"""
      }
    }
    // contests whose passwords passwords.spec.js switches off and on again (A-46): one per engine, with an admin and
    // a juror who have only a password, a juror who has one and a linked Google account, an organizer nobody has signed
    // in as, and somebody invited by a mailed link. Not in the guides' screenshot mode; in this run's container only
    val passwordContests: Seq[String] = if (f.docsPhotos.nonEmpty) Nil
    else (1 to 3).map { n =>
      val name = s"UI passwords $n"
      val contest = ContestJuryJdbc.findAll().find(_.name == name).map(_.getId)
        .getOrElse(TestData.insertContest(name, 2026, "Ukraine").getId)
      def account(who: String, role: Option[String], password: Boolean = true): (Long, String) = {
        val email = s"passwords-${who.toLowerCase.replace(' ', '-')}-$n@ui-shots.test"
        val id = User.findByEmail(email).headOption.map(_.getId).getOrElse(
          TestData.createAccountIn(User(s"$who $n", email, None, role.toSet,
            Option.when(password)(PasswordHasher.default.hash(s"passwords-$n-pass")), role.map(_ => contest),
            emailVerifiedAt = Option.when(password)(ZonedDateTime.now)))
            .getId)
        val login = s"""{"id": $id, "name": ${q(s"$who $n")}, "login": ${q(email)}, """ +
          s""""password": ${q(s"passwords-$n-pass")}}"""
        id -> login
      }
      val (_, admin) = account("Admin Olha", Some(User.ADMIN_ROLE))
      val (_, juror) = account("Juror Taras", Some(User.JURY_ROLE))
      val (linkedId, linked) = account("Juror Marta", Some(User.JURY_ROLE))
      if (UserIdentityJdbc.findByUser(linkedId).isEmpty)
        UserIdentityJdbc.create(UserIdentity("google", s"passwords-$n", linkedId,
          Some(s"marta-$n@gmail.ui-shots.test"), Some(s"Marta $n")))
      val (_, newcomer) = account("Organizer Ivan", Some("organizer"), password = false)
      val (invitedId, _) = account("Juror Lesia", None, password = false)
      val invited = User.findById(invitedId).getOrElse(sys.error(s"no account $invitedId"))
      val (_, token) = AccountTokenService.create(invitedId, AccountTokenJdbc.Invitation, invited.emailLo,
        contestId = Some(contest), role = Some(User.JURY_ROLE))
      s"""{"contestId": $contest, "admin": $admin, "juror": $juror, "linked": $linked, "newcomer": $newcomer, """ +
        s""""invitation": ${q(s"/invitation/$token")}}"""
    }
    // a running round of one juror per file with one juror, who has unrated files (organizer.spec.js,
    // the maintainer's note of 2026-11-19): no "Reassign files…" for them, and the reassign page opened
    // directly says there is nobody to reassign to. A contest of its own (no member's menus change);
    // root opens it, read only. Not in the guides' screenshot mode
    val aloneRound: Option[(Long, Long)] = Option.when(f.docsPhotos.isEmpty) {
      import db.scalikejdbc.{ContestJuryJdbc, Round, RoundUser, User, VoteJdbc}
      val name = "UI one juror"
      val contest = ContestJuryJdbc.findAll().find(_.name == name).map(_.getId)
        .getOrElse(TestData.insertContest(name, 2026, "Ukraine").getId)
      val email = "one-juror@ui-shots.test"
      val juror = User.findByEmail(email).headOption.map(_.getId).getOrElse(
        TestData.createAccountIn(User("One Juror", email, None, Set(User.JURY_ROLE), None, Some(contest))).getId)
      val round = Round.findByContest(contest).headOption.getOrElse {
        val r =
          TestData.insertRound(
            Round(None, 1, name = Some("One juror"), contestId = contest, distribution = 1, active = true))
        TestData.addRoundUsers(r, Seq(RoundUser(r.getId, juror, User.JURY_ROLE, active = true)))
        sql"SELECT page_id FROM images WHERE deleted_at IS NULL ORDER BY page_id LIMIT 3".map(_.long(1)).list()
          .foreach(p => TestData.insertVote(p, 0, juror, r.getId))
        r
      }
      round.getId -> juror
    }
    // Jurors and voting's "Juror to add" (organizer.spec.js): a running round of one juror in a contest of its own,
    // whose fifty other jurors are outside the round, so its add section lists fifty: Chrome's native list of them
    // scrolled, and opened upward over the field (the maintainer, 2026-12-10). Root opens it, read only (no add is
    // confirmed). Not in the guides' screenshot mode
    val addJurorRound: Option[Long] = Option.when(f.docsPhotos.isEmpty) {
      import db.scalikejdbc.{ContestJuryJdbc, Round, RoundUser, User, VoteJdbc}
      val name = "UI add juror"
      val contest = ContestJuryJdbc.findAll().find(_.name == name).map(_.getId)
        .getOrElse(TestData.insertContest(name, 2026, "Ukraine").getId)
      def juror(n: Int) = {
        val email = s"add-juror-$n@ui-shots.test"
        User.findByEmail(email).headOption.map(_.getId).getOrElse(
          TestData.createAccountIn(User(s"Add Juror $n", email, None, Set(User.JURY_ROLE), None, Some(contest))).getId)
      }
      val inRound = juror(1)
      (2 to 51).foreach(juror)
      val round = Round.findByContest(contest).headOption.getOrElse {
        val r =
          TestData.insertRound(
            Round(None, 1, name = Some("Add juror"), contestId = contest, distribution = 1, active = true))
        TestData.addRoundUsers(r, Seq(RoundUser(r.getId, inRound, User.JURY_ROLE, active = true)))
        sql"SELECT page_id FROM images WHERE deleted_at IS NULL ORDER BY page_id LIMIT 3 OFFSET 9".map(_.long(1)).list()
          .foreach(p => TestData.insertVote(p, 0, inRound, r.getId))
        r
      }
      round.getId
    }
    // the specs that set rounds up (review, round-form-back, round-menu, source-apply, rating, criteria-form and
    // cut-picker .spec.js; testing practices §10.4): a contest of their own, so that their fills, distributions and
    // source changes, background jobs that reload the Rounds page that shows them, never run in the fixture's contest,
    // whose Rounds page other specs read as loaded. Its files are the fixture's of two monuments (a monument filter
    // keeps fewer; existing images, linked by a category of its own, so no file's url or upload changes); a rated round
    // of every file, rated by two jurors whom no spec signs in as (a previous round with scores for the cut, a round
    // whose files a new round can leave out), who are also the jurors the specs give their rounds to; per engine a juror
    // with a password who signs in to vote in their own round (rating.spec.js); and an admin and an organizer of its
    // own (the fixture's admin keeps one contest). Not in the guides' screenshot mode
    val roundSetup: Option[String] = Option.when(f.docsPhotos.isEmpty) {
      import db.scalikejdbc.{ContestJuryJdbc, Round, RoundUser, User}
      import ua.org.wikimedia.wlx.jury.Vote
      val name = "UI round setup"
      val category = TestData.findOrInsertCategory("Category:UI round setup")
      val contest = ContestJuryJdbc.findAll().find(_.name == name).map(_.getId)
        .getOrElse(TestData.insertContest(name, 2025, "Ukraine", categoryId = Some(category)).getId)
      val files = sql"""SELECT page_id, monument_id FROM images
                        WHERE monument_id IN ('73-250-0001', '21-104-0001') AND deleted_at IS NULL ORDER BY page_id"""
        .map(r => (r.long(1), r.stringOpt(2))).list()
      require(files.nonEmpty, "the fixture has no files of the round setup contest's two monuments")
      files.foreach { case (p, _) =>
        sql"INSERT IGNORE INTO category_members (category_id, page_id) VALUES ($category, $p)".update()
      }
      def account(fullname: String, email: String, role: String, password: Option[String]): Long =
        User.findByEmail(email).headOption.map(_.getId).getOrElse(
          TestData.createAccountIn(
            User(fullname, email, None, Set(role), password.map(p => PasswordHasher.default.hash(p)),
              Some(contest), emailVerifiedAt = Some(ZonedDateTime.now)))
            .getId)
      val (adminEmail, adminPassword) = ("round-setup-admin@ui-shots.test", "round-setup-admin-pass")
      account("Round Setup Admin", adminEmail, User.ADMIN_ROLE, Some(adminPassword))
      val (orgEmail, orgPassword) = ("round-setup-organizer@ui-shots.test", "round-setup-organizer-pass")
      account("Round Setup Organizer", orgEmail, "organizer", Some(orgPassword))
      val jurors = (1 to 2).map(n =>
        account(s"Round Setup Juror $n", s"round-setup-juror-$n@ui-shots.test", User.JURY_ROLE, None))
      val raters = (1 to 3).map { n =>
        val (email, password) = (s"round-setup-rater-$n@ui-shots.test", s"round-setup-rater-$n-pass")
        (account(s"Round Setup Rater $n", email, User.JURY_ROLE, Some(password)), email, password)
      }
      val rated = Round.findByContest(contest).headOption.getOrElse {
        val r = TestData.insertRound(Round(None, 1, name = Some("Setup ratings"), contestId = contest,
          rates = Round.rateRounds(2), active = true))
        TestData.addRoundUsers(r, jurors.map(id => RoundUser(r.getId, id, User.JURY_ROLE, active = true)))
        // each juror's rate of each file, 1 to 5, from its page id: the files' mean scores spread over 1 to 5
        TestData.insertVotes(for {
          (p, monument) <- files
          (juror, k) <- jurors.zipWithIndex
        } yield Vote(pageId = p, juryId = juror, roundId = r.getId, rate = 1 + ((p / (1 + 4 * k)) % 5).toInt,
          monumentId = monument))
        r
      }
      val shownRaters = raters.map { case (id, email, password) =>
        s"""{"id": $id, "login": ${q(email)}, "password": ${q(password)}}"""
      }
      s"""{"contestId": $contest, "ratedRoundId": ${rated.getId}, "jurors": [${jurors.mkString(", ")}], """ +
        s""""admin": {"login": ${q(adminEmail)}, "password": ${q(adminPassword)}}, """ +
        s""""organizer": {"login": ${q(orgEmail)}, "password": ${q(orgPassword)}}, "raters": [${shownRaters.mkString(", ")}]}"""
    }
    // the Disqualified tab's table of people (pages.spec.js's tour; part 2 of
    // docs/plans/2026-12-06-disqualify-open-round.md): a stopped yes/no round in a contest of its own, whose files of
    // their own (new images, so no other contest's authors or files change) are by two of its members with a wiki
    // account, a juror with two and an organizer with one: conflicts of interest of no other contest, round or spec.
    // The organizer's file is disqualified, by root, with the writes of the tab's Disqualify
    // (RoundConflicts.disqualifyLocked in one transaction, the round locked; not its round_conflicts job), so that the
    // tab shows all three of its tables: the juror's conflicts and their person, the disqualified file with Requalify,
    // and the history's event. Root opens it. Not in the guides' screenshot mode, whose tab is the fixture round's
    // (above)
    val conflictsRound: Option[Long] = Option.when(f.docsPhotos.isEmpty) {
      import db.scalikejdbc.{ContestJuryJdbc, Round, RoundConflicts, RoundUser, User, VoteJdbc}
      val name = "UI conflicts of interest"
      val contest = ContestJuryJdbc.findAll().find(_.name == name).map(_.getId)
        .getOrElse(TestData.insertContest(name, 2026, "Ukraine").getId)
      def member(fullname: String, email: String, role: String, wiki: String) =
        User.findByEmail(email).headOption.map(_.getId).getOrElse(
          TestData.createAccountIn(
            User(fullname, email, None, Set(role), None, Some(contest), wikiAccount = Some(wiki))).getId)
      val juror = member("Conflicts Juror", "conflicts-juror@ui-shots.test", User.JURY_ROLE, "Conflicts tour juror")
      member("Conflicts Organizer", "conflicts-organizer@ui-shots.test", "organizer", "Conflicts tour organizer")
      val rootId = User.findByEmail(rootEmail).headOption.map(_.getId).getOrElse(sys.error(s"No account $rootEmail"))
      val round = Round.findByContest(contest).headOption.getOrElse {
        val r = TestData.insertRound(
          Round(None, 1, name = Some("Conflicts of interest"), contestId = contest, distribution = 1,
            active = false))
        TestData.addRoundUsers(r, Seq(RoundUser(r.getId, juror, User.JURY_ROLE, active = true)))
        val organizerFile = 990000003L
        val files = Seq(990000001L -> "Conflicts tour juror", 990000002L -> "Conflicts tour juror",
          organizerFile -> "Conflicts tour organizer")
        files.foreach { case (p, author) =>
          sql"""INSERT IGNORE INTO images (page_id, title, width, height, author)
                VALUES ($p, ${s"File:Conflicts tour $p.jpg"}, 640, 480, $author)""".update()
          TestData.insertVote(p, 0, juror, r.getId)
        }
        val disqualified = DB.localTx { tx =>
          RoundConflicts.disqualifyLocked(r.getId, contest, rootId, only = Some(Seq(organizerFile)))(tx)
        }
        if (disqualified.map(_._1) != Seq(organizerFile))
          sys.error(s"The conflicts round disqualified ${disqualified.size} files, not its organizer's one")
        RoundConflicts.logDisqualified(r.getId, rootId, disqualified)
        r
      }
      round.getId
    }
    // the contest files page's own marks (gallery-tiles.spec.js, the own-gallery plan's G-2): a contest of its own whose
    // files of its own (new images, so no other contest's files, counts or tabs change) are a 4:3 photo, a narrow
    // portrait (wlx-r-030) and a video, each deleted on Commons, and a photo by a board member with a wiki account (a
    // conflict of interest), so that the tiles show the server's own badges, video mark and conflict line. Root opens
    // it. Not in the guides' screenshot mode
    val marksContest: Option[(Long, Seq[Long])] = Option.when(f.docsPhotos.isEmpty) {
      import db.scalikejdbc.{ContestJuryJdbc, User}
      val name = "UI contest files marks"
      val category = TestData.findOrInsertCategory("Category:UI contest files marks")
      val contest = ContestJuryJdbc.findAll().find(_.name == name).map(_.getId)
        .getOrElse(TestData.insertContest(name, 2026, "Ukraine", categoryId = Some(category)).getId)
      val board = "Marks tour board"
      if (User.findByEmail("marks-board@ui-shots.test").isEmpty)
        TestData.createAccountIn(User("Marks Board", "marks-board@ui-shots.test", None, Set(User.BOARD_ROLE), None,
          Some(contest), wikiAccount = Some(board)))
      // page id, title, width, height, author, deleted on Commons
      val files = Seq(
        (990000101L, "File:Marks tour deleted photo.jpg", 4000, 3000, "Marks tour author", true),
        (990000102L, "File:Marks tour deleted narrow portrait.jpg", 300, 1000, "Marks tour author", true),
        (990000103L, "File:Marks tour deleted video.webm", 1920, 1080, "Marks tour author", true),
        (990000104L, "File:Marks tour conflict.jpg", 4000, 3000, board, false))
      files.foreach { case (p, title, w, h, author, deleted) =>
        sql"""INSERT IGNORE INTO images (page_id, title, width, height, author, deleted_at)
              VALUES ($p, $title, $w, $h, $author, ${Option.when(deleted)(Timestamp.from(Instant.now))})""".update()
        sql"INSERT IGNORE INTO category_members (category_id, page_id) VALUES ($category, $p)".update()
      }
      (contest, files.map(_._1))
    }
    // continuous loading of the contest's files and of a round's Matching files (files-loading.spec.js, the own-gallery
    // plan's G-5): a contest of its own whose 520 files of its own (new images, so no other contest's files, counts or
    // tabs change) are more than the Continuous cap of 480 tiles at batches of 80, a running round with all of them (one
    // juror's votes, which put them on its In tab), and one admin per engine, who signs in and chooses Continuous in a
    // session of their own (no other spec's account changes its way of loading). Not in the guides' screenshot mode
    val filesBatches: Option[(Long, Long, Seq[(Long, String, String)])] = Option.when(f.docsPhotos.isEmpty) {
      import db.scalikejdbc.{ContestJuryJdbc, Round, RoundUser, User}
      val name = "UI files batches"
      val category = TestData.findOrInsertCategory("Category:UI files batches")
      val contest = ContestJuryJdbc.findAll().find(_.name == name).map(_.getId)
        .getOrElse(TestData.insertContest(name, 2026, "Ukraine", categoryId = Some(category)).getId)
      val files = (1 to 520).map(n => 990001000L + n)
      files.foreach { p =>
        sql"""INSERT IGNORE INTO images (page_id, title, width, height)
              VALUES ($p, ${s"File:Files batches $p.jpg"}, 640, 480)""".update()
        sql"INSERT IGNORE INTO category_members (category_id, page_id) VALUES ($category, $p)".update()
      }
      val jurorEmail = "files-batches-juror@ui-shots.test"
      val juror = User.findByEmail(jurorEmail).headOption.map(_.getId).getOrElse(
        TestData.createAccountIn(User("Files Batches Juror", jurorEmail, None, Set(User.JURY_ROLE), None,
          Some(contest)))
          .getId)
      val round = Round.findByContest(contest).headOption.getOrElse {
        val r = TestData.insertRound(
          Round(None, 1, name = Some("Files batches"), contestId = contest, distribution = 1, active = true))
        TestData.addRoundUsers(r, Seq(RoundUser(r.getId, juror, User.JURY_ROLE, active = true)))
        files.foreach(p => TestData.insertVote(p, 0, juror, r.getId))
        r
      }
      val admins = (1 to 3).map { n =>
        val (email, password) = (s"files-batches-$n@ui-shots.test", s"files-batches-$n-pass")
        val id = User.findByEmail(email).headOption.map(_.getId).getOrElse(
          TestData.createAccountIn(User(s"Files Batches Admin $n", email, None, Set(User.ADMIN_ROLE),
            Some(PasswordHasher.default.hash(password)), Some(contest),
            emailVerifiedAt = Some(ZonedDateTime.now)))
            .getId
        )
        (id, email, password)
      }
      (contest, round.getId, admins)
    }
    // the comments report's Back checks (gallery-back.spec.js): a running yes/no round of one juror
    // with six files, in a contest of its own, so that the comments the spec writes on them (as
    // root, once per server) never reach another spec's files, lists or menus (comments are the
    // contest's). Not in the guides' screenshot mode
    val anchorRound: Option[(Long, Long, Seq[Long])] = Option.when(f.docsPhotos.isEmpty) {
      import db.scalikejdbc.{ContestJuryJdbc, Round, RoundUser, User, VoteJdbc}
      val name = "UI comments anchor"
      val contest = ContestJuryJdbc.findAll().find(_.name == name).map(_.getId)
        .getOrElse(TestData.insertContest(name, 2026, "Ukraine").getId)
      val email = "anchor-juror@ui-shots.test"
      val juror = User.findByEmail(email).headOption.map(_.getId).getOrElse(
        TestData.createAccountIn(User("Anchor Juror", email, None, Set(User.JURY_ROLE), None, Some(contest))).getId)
      val round = Round.findByContest(contest).headOption.getOrElse {
        val r = TestData.insertRound(
          Round(None, 1, name = Some("Comments anchor"), contestId = contest, distribution = 1, active = true))
        TestData.addRoundUsers(r, Seq(RoundUser(r.getId, juror, User.JURY_ROLE, active = true)))
        sql"SELECT page_id FROM images WHERE deleted_at IS NULL ORDER BY page_id LIMIT 6 OFFSET 3".map(_.long(1)).list()
          .foreach(p => TestData.insertVote(p, 0, juror, r.getId))
        r
      }
      val files = sql"SELECT page_id FROM vote WHERE round_id = ${round.getId} ORDER BY page_id".map(_.long(1)).list()
      (round.getId, juror, files)
    }
    // a round of one criterion (criteria-form.spec.js, the maintainer's decisions of 2026-11-20):
    // running, rated 1-10 on "Scientific value" (V83's criterion 1), in a contest of its own, with
    // one juror per engine, each with three files of their own vote rows, so that the gallery's
    // stars (which rate the criterion) are voted by no other spec. Not in the guides' screenshot mode
    val oneCriterion: String = if (f.docsPhotos.nonEmpty) "null"
    else {
      import db.scalikejdbc.{ContestJuryJdbc, Round, RoundUser, User, VoteJdbc}
      val name = "UI one criterion"
      val contest = ContestJuryJdbc.findAll().find(_.name == name).map(_.getId)
        .getOrElse(TestData.insertContest(name, 2026, "Ukraine").getId)
      val jurors = (1 to 3).map { n =>
        val (email, password) = (s"one-criterion-$n@ui-shots.test", s"one-criterion-$n-pass")
        val id = User.findByEmail(email).headOption.map(_.getId).getOrElse(
          TestData.createAccountIn(User(s"One Criterion Juror $n", email, None, Set(User.JURY_ROLE),
            Some(PasswordHasher.default.hash(password)), Some(contest),
            emailVerifiedAt = Some(ZonedDateTime.now)))
            .getId
        )
        (id, email, password)
      }
      val round = Round.findByContest(contest).headOption.getOrElse {
        val r = TestData.insertRound(Round(None, 1, name = Some("One criterion"), contestId = contest,
          rates = Round.ratesById(10), active = true, criterionIds = Seq(1L)))
        TestData.addRoundUsers(r,
          jurors.map { case (id, _, _) => RoundUser(r.getId, id, User.JURY_ROLE, active = true) })
        val files = sql"SELECT page_id FROM images WHERE deleted_at IS NULL ORDER BY page_id LIMIT 3 OFFSET 12"
          .map(_.long(1)).list()
        for ((id, _, _) <- jurors; p <- files) TestData.insertVote(p, 0, id, r.getId)
        r
      }
      val shown = jurors.map { case (id, email, password) =>
        s"""{"id": $id, "login": ${q(email)}, "password": ${q(password)}}"""
      }
      s"""{"contestId": $contest, "roundId": ${round.getId}, "jurors": [${shown.mkString(", ")}]}"""
    }
    // the rounds' type icons (rounds-filter.spec.js, the maintainer's decisions of 2026-11-19): a
    // contest of its own with many rounds, yes/no, rated and comments-only, active and not, their
    // names of very different lengths, so that the Rounds page, the statistics pager and the
    // galleries' round menu show the icons lined up and the round menu scrolls inside itself. No
    // files, no jurors (no member's menus change); root opens it. Not in the guides' screenshot mode
    val roundsContest: Option[Long] = Option.when(f.docsPhotos.isEmpty) {
      val name = "Round icons"
      ContestJuryJdbc.findAll().find(c => c.name == name && c.year == 2019).map(_.getId).getOrElse {
        import db.scalikejdbc.Round
        val id = TestData.insertContest(name, 2019, "").getId
        // each name says its type: yes/no, rated (stars), criteria (rated), comments only
        val binary = Round.binaryRound
        val (five, ten) = (Round.rateRounds(2), Round.rateRounds(7))
        val kinds: Seq[(String, Rates, Seq[Long])] = Seq(
          ("Pre-screening, yes/no", binary, Nil),
          ("Pre-screening of all the uploaded files of the national campaign, yes/no", binary, Nil),
          ("Stars", five, Nil),
          ("Stars of the national jury, monuments of Kyiv", ten, Nil),
          ("Criteria: science, caption, usefulness", ten, Seq(1L, 2L, 3L)),
          ("Comments", Round.commentsOnlyRound, Nil),
          ("Re-check, yes/no", binary, Nil),
          ("Stars, top 50", five, Nil),
          ("Comments of the jury on the special nomination: wooden churches", Round.commentsOnlyRound, Nil),
          ("Criteria", ten, Seq(4L, 6L)))
        (1 to 30).foreach { n =>
          val (name, rates, criteria) = kinds((n - 1) % kinds.size)
          val suffix = if (n > kinds.size) s" ${(n - 1) / kinds.size + 1}" else ""
          TestData.insertRound(Round(None, n, Some(name + suffix), id, rates = rates, criterionIds = criteria,
            active = n % 3 != 1))
        }
        id
      }
    }
    // the round tabs grouped by track (round-tabs.spec.js): a contest of its own whose rounds are
    // on tracks, as WLM Ukraine's: Quality and Quantity first rounds, a second Quality round, the
    // merge of both (Main) and a special nomination's round; its tabs' ids (round, track). In docs
    // mode too (F8 of docs/plans/2026-11-30-release-26-11-18-docs.md): the guides' round tabs, Track
    // menu, chips and authors list
    val tracksContest: Option[(Long, Seq[Long])] = Some {
      import db.scalikejdbc.Round
      val name = "Round tracks"
      val contest = ContestJuryJdbc.findAll().find(c => c.name == name && c.year == 2019).getOrElse {
        val c = TestData.insertContest(name, 2019, "Ukraine",
          Some("Category:Images from Round tracks 2019 in Ukraine"))
        val prefix = "Category:Round tracks in Ukraine 2019 - "
        def round(n: Int, name: String, previous: Seq[Round] = Nil, category: Option[String] = None,
            nomination: Option[String] = None, rates: Rates = Round.binaryRound) =
          TestData.insertRound(Round(None, n, Some(name), c.getId, rates = rates, category = category,
            specialNomination = nomination,
            previous = Option.when(previous.nonEmpty)(previous.map(_.getId).mkString(",")), active = n == 4))
        val q00 = round(1, "Q-00", category = Some(prefix + "Quality"))
        val qn00 = round(2, "Qn-00", category = Some(prefix + "Quantity"))
        val q01 = round(3, "Q-01", Seq(q00))
        round(4, "Q-02", Seq(q01, qn00), rates = Round.rateRounds(7))
        round(5, "Kha-00", nomination = Some("Харків"))
        c
      }
      contest.getId -> Round.findByContest(contest.getId).flatMap(_.id).sorted
    }
    // the round's four tabs under stress (round-frame.spec.js, Review Focus 4 of
    // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): a contest of its own with 30 rounds on four tracks (their
    // labels: Quality, Quantity, Nature and Main), one of them named with 200 characters, given out, no files, no jurors
    // (no member's menus change); root opens it. Not in the guides' screenshot mode; its rounds' ids, the long one's
    val frameContest: Option[(Long, Seq[Long], Long)] = Option.when(f.docsPhotos.isEmpty) {
      import db.scalikejdbc.Round
      val name = "Round frame"
      val longName = ("A round whose name is long, as a national campaign's final may be named: " * 3).take(200)
      val contest = ContestJuryJdbc.findAll().find(c => c.name == name && c.year == 2019).getOrElse {
        val c = TestData.insertContest(name, 2019, "Ukraine")
        val tracks = Seq("Quality", "Quantity", "Nature", "Main")
        (1 to 30).foreach { n =>
          TestData.insertRound(Round(None, n, Some(if (n == 30) longName else s"Round frame $n"), c.getId,
            track = Some(tracks((n - 1) % tracks.size)), active = n % 4 != 1))
        }
        c
      }
      val rounds = Round.findByContest(contest.getId)
      (contest.getId, rounds.flatMap(_.id).sorted, rounds.find(_.name.contains(longName)).flatMap(_.id).getOrElse(0L))
    }
    // File rules' read rows with unbroken values (round-frame.spec.js; R1 of the fix round of
    // docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): a contest of its own with two rounds given out, no files,
    // no jurors: the second named with one word of 131 characters, its track labelled with one of 56, taking the files of
    // the first (named with one of 129) in an unbroken category; an organizer of its own (no other member's menus
    // change), root its admin. Not in the guides' screenshot mode; the contest's, the second round's ids, the organizer
    val unbroken: Option[(Long, Long, String, String)] = Option.when(f.docsPhotos.isEmpty) {
      import db.scalikejdbc.Round
      val name = "Unbroken values"
      val contest = ContestJuryJdbc.findAll().find(c => c.name == name && c.year == 2019).getOrElse {
        val c = TestData.insertContest(name, 2019, "Ukraine")
        val first = TestData.insertRound(Round(None, 1, Some("Previous_" + "p" * 120), c.getId))
        TestData.insertRound(Round(None, 2, Some("Wiki_Loves_Monuments_" + "x" * 110), c.getId,
          track = Some("Track_" + "y" * 50),
          previous = first.id.map(_.toString), category = Some("Category:Unbroken_" + "z" * 100)))
        c
      }
      val (email, password) = ("unbroken-organizer@ui-shots.test", "unbrokenpass")
      if (User.findByEmail(email).isEmpty)
        TestData.createAccount(fullname = "Unbroken organizer", email = email,
          passwordHash = PasswordHasher.default.hash(password),
          roles = User.ORG_COM_ROLES, contestId = Some(contest.getId))
      (contest.getId, Round.findByContest(contest.getId).filter(_.number == 2).flatMap(_.id).headOption.getOrElse(0L),
        email, password)
    }
    // the guides' screenshots only (-Dui.images=docs): a running round rated by criteria in the
    // fixture's contest, Aesthetics, Technical quality and Usefulness for Wikipedia (V83's 4, 6
    // and 7, as the juror guide names them), five stars each, with the juror above and the
    // juror's first six files of the rated round; the first of them rated on every criterion, for
    // the large view of a round with criteria (juror guide, "Rating by criteria"). Its files are
    // among those the shots show at the top of a page (shownFiles), so none gets a degraded photo
    val docsCriteria: Option[(Long, Long)] = Option.when(f.docsPhotos.nonEmpty) {
      import db.scalikejdbc.{Round, RoundUser, User, VoteJdbc}
      val name = "Criteria"
      val round = Round.findByContest(f.contestId).find(_.name.contains(name)).getOrElse {
        val number = Round.findByContest(f.contestId).map(_.number).maxOption.getOrElse(0L) + 1
        val r = TestData.insertRound(Round(None, number, name = Some(name), contestId = f.contestId,
          rates = Round.rateRounds(2), active = true, criterionIds = Seq(4L, 6L, 7L)))
        TestData.addRoundUsers(r, Seq(RoundUser(r.getId, jurorId, User.JURY_ROLE, active = true)))
        val files = sql"""SELECT page_id FROM vote WHERE jury_id = $jurorId AND round_id = ${f.roundRatingId}
                          ORDER BY page_id LIMIT 6""".map(_.long(1)).list()
        files.foreach(p => TestData.insertVote(p, 0, jurorId, r.getId))
        for {
          first <- files.headOption.toSeq
          voteId <- VoteJdbc.findBy(first, jurorId, r.getId).flatMap(_.id).toSeq
          (criterion, rate) <- Seq(4L -> 4, 6L -> 5, 7L -> 3)
        } CriteriaRate.rateCriterion(voteId, criterion, rate)
        r
      }
      (round.getId, firstPage(jurorId, round.getId))
    }
    // F1 (docs plan §3.3): the docs criteria round's directions for jurors, coordinator note and deadline, for the
    // guides' round details (statistics, galleries, the large view's side column); the yes/no and rated rounds
    // stay as the other shots show them
    docsCriteria.foreach { case (roundId, _) =>
      Round.setDetails(roundId,
        Some("Rate how well each photo meets each criterion.\nUse the whole scale: 1 is weak, 5 is excellent."),
        Some("Shortlist for the national jury."), Some(LocalDate.of(2026, 12, 15)))
    }
    // in one transaction: as autocommitted statements (a commit per row) it took about 2.5 minutes
    val filled = DB.localTx { tx => CommonsFileUrl.fillMissing()(tx) }
    println(s"[ui-shots] set the Commons url of $filled images")

    // docs mode: the photos learn the fixture's files and which of them the guides' shots show at
    // the top of a page (docs-screenshots.spec.js), which never get a degraded photo
    f.docsPhotos.foreach { photos =>
      val files = sql"SELECT page_id, title FROM images ORDER BY page_id".map(r => (r.long(1), r.string(2))).list()
      val titles = files.map(_._2)
      val shown = shownFiles(f.roundBinaryId, f.roundRatingId, (jurorId +: listedJurors.map(_._1)).distinct,
        docsCriteria.map(_._1).toSeq)
      photos.setFixture(DocsPhotos.Fixture(titles, shown))
      println(s"[images] docs photos for ${titles.size} files (${photos.pool.good.size} photos, " +
        s"${photos.pool.bad.size} degraded); ${shown.size} files shown at the top of the shots get no degraded one")
      // each file keeps its stored width (the fixture's, its Commons original's, so the large
      // view's "Full resolution" stays plausible) and takes its photo's aspect ratio: the pages
      // size a thumbnail from the stored width and height, so a landscape photo standing in for a
      // portrait file came out narrow and short. A file without a width takes its photo's own
      // size. This run's container only, after the rounds were filled, so no round's size filter
      // sees the change
      val sizes = (photos.pool.good ++ photos.pool.bad).distinct.map(p => p -> DocsPhotos.dimensions(p)).toMap
      val byPhoto = files.groupBy { case (_, t) =>
        photos.fileForTitle(t).getOrElse(sys.error(s"no docs photo for $t"))
      }
      val resized: Int = DB.localTx { tx =>
        byPhoto.toSeq.flatMap { case (photo, group) =>
          val (w, h) = sizes(photo)
          group.map(_._1).grouped(1000).map { ids =>
            sql"UPDATE images SET height = ROUND(width * $h / $w) WHERE page_id IN ($ids) AND width > 0".update.apply()(
              tx) +
              sql"UPDATE images SET width = $w, height = $h WHERE page_id IN ($ids) AND (width IS NULL OR width <= 0)".update.apply()(
                tx)
          }
        }.sum
      }
      println(s"[images] $resized files take their docs photo's aspect ratio")
    }
    val docs = docsStates(f, jurorId)
    // the stub's mode, which docs-screenshots.spec.js checks: "docs", "stub", or "commons" (none)
    val images =
      if (f.docsPhotos.isDefined) "docs" else sys.props.get("ui.images").filter(_ == "stub").getOrElse("commons")

    val json =
      s"""{
         |  "baseUrl": ${q(f.baseUrl)},
         |  "images": ${q(images)},
         |  "sessionTouchMinutes": ${SessionLifetime.default.touchEvery.toMinutes},
         |  "contestId": ${f.contestId},
         |  "roundBinaryId": ${f.roundBinaryId},
         |  "roundRatingId": ${f.roundRatingId},
         |  "juror": {"id": $jurorId, "login": ${q(jurorEmail)}, "password": ${q(jurorPassword)}},
         |  "organizer": {"login": ${q(orgEmail)}, "password": ${q(orgPassword)}},
         |  "root": {"login": ${q(rootEmail)}, "password": ${q(rootPassword)}},
         |  "trialRoots": [${trialRoots.mkString(", ")}],
         |  "organizerRole": {"login": ${q(orgRoleEmail)}, "password": ${q(orgRolePassword)}},
         |  "jurors": [${jurors.mkString(", ")}],
         |  "searchTargets": [${searchTargets.mkString(", ")}],
         |  "wikiTaken": [${wikiTaken.mkString(", ")}],
         |  "wikiConfirm": [${wikiConfirm.mkString(", ")}],
         |  "addFrom": $addFrom,
         |  "duplicateGroups": [${duplicateGroups.mkString(", ")}],
         |  "retireTargets": [${retireTargets.mkString(", ")}],
         |  "joinPairs": [${joinPairs.mkString(", ")}],
         |  "healthContestId": ${healthContest.getOrElse(0L)},
         |  "roundsContestId": ${roundsContest.getOrElse(0L)},
         |  "tracksContest": ${tracksContest.fold("null") { case (c, rs) =>
          s"""{"contestId": $c, "roundIds": [${rs.mkString(", ")}]}"""
        }},
         |  "frameContest": ${frameContest.fold("null") { case (c, rs, long) =>
          s"""{"contestId": $c, "roundIds": [${rs.mkString(", ")}], "longRoundId": $long}"""
        }},
         |  "unbroken": ${unbroken.fold("null") { case (c, r, login, password) =>
          s"""{"contestId": $c, "roundId": $r, "organizer": {"login": ${q(login)}, "password": ${q(password)}}}"""
        }},
         |  "oneCriterion": $oneCriterion,
         |  "docsCriteria": ${docsCriteria.fold("null") { case (r, p) => s"""{"roundId": $r, "pageId": $p}""" }},
         |  "docs": ${docs.getOrElse("null")},
         |  "closedRoundJurors": [${closedRoundJurors.mkString(", ")}],
         |  "passwordContests": [${passwordContests.mkString(", ")}],
         |  "aloneRound": ${aloneRound.fold("null") { case (r, j) => s"""{"roundId": $r, "jurorId": $j}""" }},
         |  "conflictsRoundId": ${conflictsRound.getOrElse(0L)},
         |  "marksContest": ${marksContest.fold("null") { case (c, files) =>
          s"""{"contestId": $c, "pageIds": [${files.mkString(", ")}]}"""
        }},
         |  "filesBatches": ${filesBatches.fold("null") { case (c, r, admins) =>
          val shown = admins.map { case (id, email, password) =>
            s"""{"id": $id, "login": ${q(email)}, "password": ${q(password)}}"""
          }
          s"""{"contestId": $c, "roundId": $r, "admins": [${shown.mkString(", ")}]}"""
        }},
         |  "addJurorRoundId": ${addJurorRound.getOrElse(0L)},
         |  "roundSetup": ${roundSetup.getOrElse("null")},
         |  "commentFile": {"juror": $commentJuror, "pageId": $commentPage, "otherRounds": $commentOthers},
         |  "pauseJurors": [${pauseShown.mkString(", ")}],
         |  "screenJurors": [${screenJurors.mkString(", ")}],
         |  "anchorRound": ${anchorRound.fold("null") { case (r, j, files) =>
          s"""{"roundId": $r, "jurorId": $j, "pageIds": [${files.mkString(", ")}]}"""
        }},
         |  "pageId": $pageId,
         |  "ratedPageId": $ratedPageId
         |}
         |""".stripMargin
    Files.write(readyFile.toPath, json.getBytes(UTF_8))
    println(s"[ui-shots] serving ${f.baseUrl}; wrote ${readyFile.getPath}; create ${stopFile.getPath} to stop")

    while (!stopFile.exists()) Thread.sleep(500)
    stopFile.delete()
    readyFile.delete()
    println("[ui-shots] stopping")
  }

  /** The guides' screenshots' own states (docs mode only, docs/plans/2026-11-30-release-26-11-18-docs.md §3.3), in
    * this run's container only, as JSON for `server.json`'s `docs` (None outside docs mode):
    *  - F2: the contest's upload period (September of its year, Europe/Kyiv), every file's first upload inside it
    *    and checked (so no fill asks Commons), and a round set up to step 2 ("Regional selection": all contest
    *    files, the contest's upload dates, a deadline), its files found by its fill job, no juror;
    *  - F3: a file-list round whose list version is stored with each line status (eligible, not eligible, not found,
    *    a duplicate), as a fill would leave it: no lookup, so no network;
    *  - F6: a round paused for its jurors ("Paused", the juror above one of its jurors): frozen open, its round key
    *    held by a `round_rebalance` job row that no scheduler claims (its lease renewed ten years ahead);
    *  - F7: a few comments by two jurors on two of the juror's yes/no files past the first page of the gallery
    *    (the top of the galleries' shots shows none of them), for the comments report and the Comments menu.
    *  - F4: the yes/no round's files as its filters' fill adds them ('fill'), not as the fixture's votes left them
    *    ('manual', which a change of the round's files keeps as exceptions), so that the spec's preview of a change
    *    (F4, F5: made by the spec, not applied) takes some of them out.
    *  - F9: a round given out and open whose rating changed before its first vote ("Rating changed", part 3 of
    *    docs/plans/2026-12-04-jurors-and-voting.md): the juror among its jurors with six files and no cast vote, a
    *    yes/no round made a 1-5 rating by the Rating section's save (`RoundService.saveRating`, which logs the change),
    *    for that section on Jurors and voting (its fields open, its Save) and the juror's notice on its gallery.
    * F1 and F8 above.
    */
  private def docsStates(f: GatlingTestFixture.type, jurorId: Long)(implicit session: DBSession): Option[String] =
    f.docsPhotos.map { _ =>
      import db.scalikejdbc.{ContestJuryJdbc, Round, RoundUser, User, VoteJdbc}
      import ua.org.wikimedia.wlx.jury.UploadWindow
      val contestId = f.contestId
      val year = ContestJuryJdbc.findById(contestId).map(_.year).getOrElse(2026)
      val zone = ZoneId.of(UploadWindow.DefaultZone)
      val (first, last) = (LocalDate.of(year, 9, 1), LocalDate.of(year, 9, 30))
      val organizerId = f.organizer._1
      def nextNumber = Round.findByContest(contestId).map(_.number).maxOption.getOrElse(0L) + 1
      def named(name: String) = Round.findByContest(contestId).find(_.name.contains(name))

      // F2: the contest's upload period, every file uploaded inside it, and a round at step 2
      TestData.setUploadPeriod(contestId, Some(first), Some(last), zone.getId)
      val inside = first.plusDays(9).atStartOfDay(zone).toInstant.toEpochMilli
      sql"UPDATE images SET first_upload_ms = $inside, first_upload_checked = TRUE WHERE first_upload_ms IS NULL".update()
      val setUp = named("Regional selection").getOrElse {
        val rounds = f.application.injector.instanceOf[RoundService]
        val round = rounds.submit(
          Round(None, nextNumber, Some("Regional selection"), contestId, active = true,
            uploadWindow = Some(UploadWindow.of(UploadWindow.Contest, first, last, zone))),
          Nil, createdBy = Some(organizerId), review = true, explicitSource = Some("all")).round
        Round.setDetails(round.getId, None, None, Some(LocalDate.of(year, 12, 1)))
        round
      }

      // F4: the yes/no round's files as a fill adds them, so that a preview's filter takes some out
      sql"""UPDATE round_image SET added_how = ${RoundImageJdbc.AddedHow.Fill}
            WHERE round_id = ${f.roundBinaryId} AND added_how = ${RoundImageJdbc.AddedHow.Manual}""".update()

      // F3: a file-list round, its version's lines with each status (its current source: Matching files' lines tab shows
      // it without a version, so the shots need only the round's id)
      val listRound =
        named("File list").getOrElse(TestData.insertRound(Round(None, nextNumber, Some("File list"), contestId,
          active = false)))
      sql"SELECT MAX(id) FROM round_source WHERE round_id = ${listRound.getId} AND mode = 'list'"
        .map(_.longOpt(1)).single().flatten.getOrElse {
          val files = sql"SELECT page_id, title FROM images ORDER BY page_id LIMIT 4 OFFSET 40"
            .map(r => (r.long(1), r.string(2))).list()
          val lines = (files.map(_._2) :+ "File:Not on Commons 2026.jpg" :+ files.head._2).mkString("\n")
          DB.localTx { tx =>
            Round.lock(Seq(listRound.getId))(tx)
            val id = RoundSourceSnapshot.write(listRound.getId, contestId, organizerId, "list",
              Some(lines))(tx)
            // the lookup's outcome: the files found (the last of them not eligible), the made-up name not found;
            // the repeated line stays a duplicate, as saving made it. Each found file's information as Commons gave
            // it (checked_info), here the shared row's
            val known = ImageJdbc.findByPageIds(files.map(_._1))(tx)
            files.zipWithIndex.foreach { case ((pageId, title), i) =>
              sql"""UPDATE round_source_input SET outcome = 'found', page_id = $pageId
                    WHERE source_id = $id AND line_number = ${i + 1}""".update.apply()(tx)
              val disposition = if (i == files.size - 1) "ineligible" else "eligible"
              // the not-eligible line's reason (V124), as a list step records it: the guide's shot shows it
              val reason = Option.when(disposition == "ineligible")(FilterReason.Mpx)
              val info = known.get(pageId).map(im =>
                Json.stringify(
                  Json.toJson(im)(RoundSourceSnapshot.imageFormat)))
              sql"""INSERT INTO round_source_file (source_id, page_id, checked_title, checked_info, disposition, reason)
                    VALUES ($id, $pageId, $title, $info, $disposition, $reason)""".update.apply()(tx)
            }
            sql"""UPDATE round_source_input SET outcome = 'missing'
                  WHERE source_id = $id AND line_number = ${files.size + 1}""".update.apply()(tx)
            id
          }
        }

      // F6: a round paused for its jurors, the juror among them
      val paused = named("Paused").getOrElse {
        val r = TestData.insertRound(Round(None, nextNumber, Some("Paused"), contestId, active = true))
        // the job a round is paused by: a juror being added (round_rebalance's params name them)
        val added = f.jurorsIn(Some(f.roundBinaryId)).map(_._1).find(_ != jurorId).getOrElse(jurorId)
        TestData.addRoundUsers(r, Seq(RoundUser(r.getId, jurorId, User.JURY_ROLE, active = true)))
        sql"SELECT page_id FROM images ORDER BY page_id LIMIT 6 OFFSET 60".map(_.long(1)).list()
          .foreach(p => TestData.insertVote(p, 0, jurorId, r.getId))
        DB.localTx { tx =>
          Round.freeze(Seq(r.getId))(tx)
          sql"""INSERT INTO job (kind, contest_id, subject_type, subject_id, dedupe_key, status, params, state, owner,
                  started_at, heartbeat_at, attempts, updated_at)
                VALUES (${RoundRebalanceHandler.Kind}, $contestId,
                  ${RoundDistributionHandler.SubjectType}, ${r.getId},
                  ${RoundDistributionHandler.dedupeKey(r.getId)}, 'running',
                  ${s"""{"roundId": ${r.getId}, "add": $added}"""}, '{}',
                  'docs-fixture', NOW(3), NOW(3) + INTERVAL 10 YEAR, 1, NOW(3))""".update.apply()(tx)
        }
        r
      }

      // F9: a round given out and open, its rating changed from yes/no to a 1-5 rating before any vote, the juror
      // among its jurors with no cast vote (the distribution's rows of rate 0 are no votes)
      val ratingChanged = named("Rating changed").getOrElse {
        val r = TestData.insertRound(Round(None, nextNumber, Some("Rating changed"), contestId, active = true))
        TestData.addRoundUsers(r, Seq(RoundUser(r.getId, jurorId, User.JURY_ROLE, active = true)))
        sql"SELECT page_id FROM images ORDER BY page_id LIMIT 6 OFFSET 70".map(_.long(1)).list()
          .foreach(p => TestData.insertVote(p, 0, jurorId, r.getId))
        RoundService.saveRating(r.getId, Some(organizerId),
          RoundService.RatingChange(rates = Some(Round.rateRounds(2)))) match {
          case RoundService.RatingSaved.Saved(true) => r
          case other => sys.error(s"the docs round ${r.getId}'s rating was not changed: $other")
        }
      }

      // F7: comments by two jurors on two of the juror's yes/no files past the gallery's first page
      val commentFiles = sql"""SELECT page_id FROM vote WHERE jury_id = $jurorId AND round_id = ${f.roundBinaryId}
                               ORDER BY page_id LIMIT 2 OFFSET ${DocsPhotos.ShownPerList + 10}"""
        .map(_.long(1)).list()
      val other = f.jurorsIn(Some(f.roundBinaryId)).map(_._1).find(_ != jurorId)
      if (sql"SELECT COUNT(*) FROM comment WHERE room IN ($commentFiles)".map(_.long(1)).single().contains(0L))
        for {
          (page, i) <- commentFiles.zipWithIndex
          (author, body) <- Seq(
            jurorId -> (if (i == 0) "The monument is cut off on the left." else "Strong light, good detail."),
            other.getOrElse(jurorId) -> (if (i == 0) "Agreed: a crop would help." else "One of the best of this set."))
          name = User.findById(author).map(_.fullname).getOrElse("Juror")
        } TestData.insertComment(author, name, f.roundBinaryId, Some(contestId), page, body)

      s"""{"setUpRoundId": ${setUp.getId}, "listRoundId": ${listRound.getId}, """ +
        s""""pausedRoundId": ${paused.getId}, "ratingRoundId": ${ratingChanged.getId}, """ +
        s""""commentPageIds": [${commentFiles.mkString(", ")}]}"""
    }

  /** The titles of the files the guides' shots (docs-screenshots.spec.js) show near the top of a
    * page: the first [[DocsPhotos.ShownPerList]] of each juror's gallery of both rounds (the
    * large views open a juror's first file, with its neighbours), and of all the jurors' by-rate
    * gallery and file list of both, each in the order its page has without a cookie.
    */
  private def shownFiles(binaryId: Long, ratedId: Long, jurorIds: Seq[Long], more: Seq[Long]): Set[String] = {
    import controllers.{GalleryView, Pager, RoundList}
    implicit val request: RequestHeader = FakeRequest()
    implicit val session: DBSession = AutoSession
    val rounds = (Seq(binaryId, ratedId) ++ more).map(id =>
      Round.findById(id).getOrElse(sys.error(s"no round $id")))
    def top(list: RoundList): Seq[String] =
      list.files(Pager(1, Int.MaxValue, DocsPhotos.ShownPerList)).map(_.image.title)
    val ofJurors = for {
      jurorId <- jurorIds
      juror = User.findById(jurorId).getOrElse(sys.error(s"no juror $jurorId"))
      round <- rounds
      title <- top(RoundList.of(round, juror, jurorId, "all", GalleryView.Gallery))
    } yield title
    val organizer = User.findById(GatlingTestFixture.organizer._1).getOrElse(sys.error("no organizer"))
    val ofAll = for {
      round <- rounds
      view <- Seq(GalleryView.ByRate, GalleryView.FileList)
      title <- top(RoundList.of(round, organizer, 0, "all", view))
    } yield title
    (ofJurors ++ ofAll).toSet
  }
}
