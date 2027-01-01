package security
package access

import org.specs2.mutable.Specification
import security.SourceScan.Source

import scala.util.matching.Regex

/** The guard specs of series admins (contest series plan §3.3, §8; CY-2), over all of `app/`:
  *
  *  - `withSeries` (a session's series reach) is called only from `Secured.sessionUser` and
  *    `LoginResults`: never for an API token (`ApiTokenService`) or root's edit form
  *    (`UserController.editableUser`), which keep `ContestMemberships.inCurrentContest`, raw;
  *  - the session's series reach (`seriesContests`, `derivedRoles`, `seriesGranted`, and what reads
  *    them) is read only by `Secured`, `JurorContests`, the series controller and GraphQL's context
  *    (the last two through Secured's helpers: `seriesReachOf`, `seriesContestIds`), `User` defining it;
  *  - `seriesAccountContests`, the account rules' only input from the series (CA17), is read only by
  *    those rules;
  *  - every action that opts in to derived roles (`derived = true`) or to account reach
  *    (`accountReach = true`, `accountAdminPermission`) is listed here: a new one needs this list and
  *    its review updated;
  *  - a bare `isRoot` on a target account, or SQL filtering target accounts on `is_root`, is not
  *    added: a target is checked with `User.isProtectedTarget` (root or a series admin); the sites
  *    left are listed with why.
  */
class SeriesReachGuardSpec extends Specification {
  sequential

  private lazy val sources = SourceScan.files("app", ".scala", ".html")

  private def counts(pattern: Regex): Map[String, Int] =
    SourceScan.hits(sources, pattern).map { case (file, lines) => file -> lines.size }

  /** The files of `in` where `pattern` matches: each scan below is a function of its sources, so the planted samples
    * go through the same function as the real sources.
    */
  private def readers(pattern: Regex)(in: Seq[Source]): Set[String] = SourceScan.hits(in, pattern).keySet

  /** One planted file per text, its comments blanked as the real sources' are (so a comment is no hit). */
  private def planted(texts: Seq[String], suffix: String = ".scala"): Seq[Source] =
    texts.zipWithIndex.map { case (t, i) => Source(s"app/services/T$i$suffix", SourceScan.stripComments(t)) }

  /** A read of the session's series reach: one of `User`'s five accessors after a dot (`User`'s own definitions and
    * fields, and a named argument of `copy`, are none).
    */
  private val SeriesReach = """\.(seriesContests|derivedRoles|seriesGranted|inSeriesContest|derivedOptIn)\b""".r

  /** The files that may read it (`User` defines it; the series controller and GraphQL's context read it through
    * Secured's helpers).
    */
  private val SeriesReachReaders = Set("app/controllers/Secured.scala", "app/controllers/JurorContests.scala")

  /** A read of `seriesAccountContests`: a call, a reference, an import, its definition. */
  private val AccountContests = """\bseriesAccountContests\b""".r

  /** The account rules (CA17) that may read it. */
  private val AccountRules = Set(
    "app/db/scalikejdbc/SeriesAdminJdbc.scala", "app/controllers/Secured.scala",
    "app/controllers/UserController.scala",
    "app/services/AccountEditing.scala", "app/services/AccountSearch.scala", "app/services/ShareLinkService.scala",
    "app/services/AccountTokenService.scala",
    "app/services/AccountJoin.scala",
    // whether another account's grant administers a contest whose last Admin membership changes (LastAdminGuard)
    "app/services/LastAdminGuard.scala",
    // whether the actor, read again under the removed account's lock, administers the contest (the remove-member plan)
    "app/services/MembershipRemoval.scala",
    // a series admin grants only members of the contests their grant reaches (review of #140, L5)
    "app/services/series/SeriesAdmins.scala"
  )

  /** Each action that opts in to derived roles, by file: the count of `derived = true`. */
  private val DerivedOptIns: Map[String, (Int, String)] = Map(
    "app/controllers/RoundController.scala" -> (12,
      "rounds: list, Add round, File rules (the round form, or Round info's " +
        "content for an organizer, with the statistics' visibility), start, stop, statistics, round set, cut preview; " +
        "Find the matching files again (saveRound's reinstating path, as the round form); the round form's jurors' table " +
        "fragment went with its Jurors panel (\"Jurors and voting\" shows the table)"),
    "app/controllers/RoundJurorsController.scala" -> (2, "a round's jurors: the add's and the reassign's POSTs"),
    "app/controllers/RoundQuorumController.scala" -> (1,
      "a round's jurors per file: its POST (Secured.administersRound " +
        "decides)"),
    "app/controllers/RoundReviewController.scala" -> (9,
      "round review (Matching files, its batches of continuous loading, its list at a file, its place menu and large " +
        "view); " +
        "\"Jurors and voting\" and its texts' and rating's saves (Secured.administersRound decides)"),
    "app/controllers/RetiredRoundPages.scala" -> (10,
      "the retired addresses of a round's pages, each a redirect with " +
        "the check of the page it was: the add and reassign pages (Secured.administersRound decides), the jurors per file " +
        "preview (organizers too), the review page and its large view (its check, RoundReviewController.mayOpen), the " +
        "Disqualified files page (its check, User.canViewRoundConflicts), a list's lines (RoundSourceController.visibleList), " +
        "the round form (its contest permission), Round info (User.canViewOrgInfo) and the source edit page " +
        "(RoundSourcePreviewController.mayEditSource, Secured.realAdminOf deciding)"),
    "app/controllers/RoundSourceController.scala" -> (2,
      "download a round's file list's line report and the round's " +
        "entries (R6a), each with round review visibility (its lines are Matching files' lines tab)"),
    "app/controllers/RoundSourcePreviewController.scala" -> (3,
      "a distributed round's source preview: the POST of File " +
        "rules' Which files and the apply's POST (R4) a coarse gate (Secured.realAdminOf decides, by a real row or account " +
        "reach), the page with round review visibility; its form is File rules' since the source edit page was retired"),
    "app/controllers/RoundConflictsController.scala" -> (2,
      "conflicts of interest: disqualify and requalify (their page " +
        "is Matching files' Disqualified tab)"),
    "app/controllers/ImageController.scala" -> (11,
      "imports, the image cache and the upload period (V121); Switch to standard sizes, its page and its POST, and " +
        "the switch back's POST (as the image cache)"),
    "app/controllers/CriteriaController.scala" -> (2,
      "the criteria catalogue (404 while criteria are turned off: CriteriaSwitch)"),
    "app/controllers/GalleryController.scala" -> (11,
      "galleries, their batches of continuous loading, and contest files, their batches and their list at a file " +
        "(votes stay VotePermission)"),
    "app/controllers/LargeViewController.scala" -> (2, "the large view (votes stay VotePermission)"),
    "app/controllers/MonumentController.scala" -> (2, "monuments (galleries)"),
    "app/controllers/ImageDiscussionController.scala" -> (1, "comments (an Organizer comments)"),
    "app/controllers/AuthorsController.scala" -> (1, "authors (statistics)"),
    "app/controllers/ContestHealthController.scala" -> (1, "the contest's health (statistics)"),
    "app/controllers/SignInSwitchController.scala" -> (2,
      "a contest's passwords switched off or on: its page and its POST (a contest setting, as the upload period)"),
    "app/controllers/UserController.scala" -> (3,
      "the greeting (settings, twice); saveUser, whose body runs the account rules"),
    "app/controllers/JobController.scala" -> (2, "a coarse gate: adminOf decides, by a real row or account reach"),
    "app/controllers/AccountJoinController.scala" -> (1,
      "a coarse gate: mayManage decides, by a real row or account reach"),
    "app/graphql/GraphQLContext.scala" -> (1,
      "GraphQL's contests and rounds, as the round pages (a session's only: " +
        "a token has no series reach)")
  )

  /** Each action that takes account reach (CA17: a real Admin row, or a contest the grant reaches). */
  private val AccountReach: Map[String, (Int, String)] = Map(
    "app/controllers/SecuredController.scala" -> (2, "the permission's definition (two lines)"),
    "app/controllers/Secured.scala" -> (3,
      "realAdminOf's definition (two lines); realAdminIn's, the same rule in the caller's read"),
    // realAdminOf: a real Admin row or account reach, checked on inContestReal (Secured.realAdminOf)
    "app/controllers/JobController.scala" -> (2,
      "a job's poll, Cancel and Retry (JobController.mayManage, which the " +
        "Disqualified tab of Matching files asks too, to show a conflicts job's buttons), and JobController.managed, the " +
        "same rule with realAdminOf asked once per contest: the Rounds page's job column"),
    "app/controllers/RoundController.scala" -> (1,
      "the cut list posted from File rules' Which files of a distributed round"),
    "app/controllers/RoundSourcePreviewController.scala" -> (1,
      "mayEditSource: a source preview's POST and apply " +
        "(withAdminRound's 403 or 404), the page's job buttons and apply form, File rules' Which files and the review " +
        "page's \"Edit source and filters…\" link, and mayOpenPreview beside the rule"),
    "app/controllers/RetiredRoundPages.scala" -> (1,
      "the source edit page's old address: the old page's own 403 or 404 " +
        "(an organizer of the contest, or anyone else), after RoundSourcePreviewController.mayEditSource"),
    "app/controllers/UserController.scala" -> (13,
      "users page, search, adds, import, invitations, share and password links, " +
        "edit, removing a member (its page and POST)"),
    "app/controllers/AccountChangeController.scala" -> (1, "the contest's change log"),
    "app/controllers/AccountJoinController.scala" -> (3, "account joins: preview, start, mayManage"),
    "app/controllers/DuplicateAccountsController.scala" -> (2, "duplicates: report, keep separate"),
    "app/controllers/AddFromContestController.scala" -> (2, "add people from another contest"),
    "app/controllers/RoundActionFacts.scala" -> (1,
      "the fact \"administers by a real row or account reach\" that " +
        "flow.RoundActions asks for about a change of a round's files (RoundFacts.realAdmin, realAdminIn: in the page's " +
        "read); the adapter grants nothing")
  )

  /** The files where `.isRoot` or `is_root` may stay: actor checks, the root flag itself, display. */
  private val RootSites: Map[String, (Int, String)] = Map(
    "app/db/scalikejdbc/User.scala" -> (11,
      "the flag, its writes, isProtectedTarget, searchAccounts' rootShown (root only, CA21); setFeatureFlag's own " +
        "row, written for an active root only (the actor)"),
    "app/controllers/FeatureFlag.scala" -> (1, "the viewer: a trial is on for a root account only"),
    "app/db/scalikejdbc/AccountJoinRequestJdbc.scala" -> (3, "join proposals: root accounts and live grants are root's"),
    "app/db/scalikejdbc/PasswordUse.scala" -> (2,
      "whose password may be used: root ignores the contests' switches, to be able to undo one (the group and the " +
        "rule of one query); no target of an action"),
    "app/services/SignInWays.scala" -> (2,
      "who would be left without a way to sign in: never root by a contest's switch, root too by the installation's; a " +
        "list and a count, no target of an action"),
    "app/db/scalikejdbc/CoiMembers.scala" -> (1, "COI: root users count in every contest"),
    "app/db/scalikejdbc/SeriesAdminJdbc.scala" -> (1, "the granter (an actor): root's notices of series admins' grants"),
    "app/services/series/SeriesAdmins.scala" -> (1, "the actor"),
    "app/services/series/ReuseReport.scala" -> (1, "display of a runner"),
    "app/controllers/OAuthController.scala" -> (5, "log lines; root's last way to sign in can't be unlinked"),
    "app/controllers/OAuthChooserController.scala" -> (1, "a log line"),
    "app/controllers/RoundController.scala" -> (1,
      "the actor: root's own jobs on the Rounds page (the all-rounds check, author normalization, first-upload backfill), read once"),
    "app/controllers/UserController.scala" -> (10,
      "the Root field (root's own form); a root account is never invited; " +
        "the share-link pre-filter (ShareLinkService decides with isProtectedTarget); " +
        "what a root account whose passwords are off is told, and its own card of linked accounts; " +
        "the viewer: root isn't told to ask root for a link"),
    "app/services/UserService.scala" -> (7,
      "actors; a root account is never invited; placeholders; the add's own row lock"),
    "app/services/AccountJoin.scala" -> (2, "the actor"),
    "app/services/AccountRetirement.scala" -> (1, "the helper, used on the target with isProtectedTarget next to it"),
    "app/services/MembershipRemoval.scala" -> (1,
      "the helper: on the actor read again, and on the target, whose " +
        "files stay conflicts of interest and who still opens the contest (the page's lines)"),
    "app/services/AccountSearch.scala" -> (2, "the actor; root accounts hidden from non-root (CA21 shows series admins)"),
    "app/services/AccountTokenService.scala" -> (1, "the inviter (an actor)"),
    "app/services/ShareLinkService.scala" -> (1, "the helper; a root account never gets an invitation, even from root"),
    "app/services/WikiTakenPanel.scala" -> (2, "the actor"),
    "app/services/imports/FirstUploadBackfillHandler.scala" -> (1, "the actor: root's job (mayManage)"),
    "app/services/distribution/RoundImageCheckHandler.scala" -> (1, "the actor: root's job, a round's too (mayManage)"),
    "app/controllers/RoundReviewController.scala" -> (1,
      "the viewer: the repair of the round's file list is root's (Matching files' first tab)"),
    "app/services/diagnostics/ContestHealth.scala" -> (1, "the viewer"),
    "app/views/users.scala.html" -> (4, "display and hints; the POSTs check isProtectedTarget"),
    "app/views/rounds.scala.html" -> (6,
      "the viewer; first-upload backfill status and a source edit's Abandon are root-only"),
    "app/services/distribution/RoundMembershipService.scala" -> (1,
      "the actor of a source edit's Abandon: root only (R4)"),
    "app/views/editUser.scala.html" -> (2,
      "the Root field's state (root's form); what is said of a root account whose passwords are off"),
    "app/views/addFromContest.scala.html" -> (1, "the viewer"),
    "app/views/duplicateAccounts.scala.html" -> (1, "the viewer"),
    "app/views/accountJoinJob.scala.html" -> (1, "the viewer"),
    "app/views/logged.scala.html" -> (1, "the signed-in user"),
    "app/views/snippets/tileLoadingMenu.scala.html" -> (1, "the viewer: the trials' switch is root's"),
    "app/views/series/seriesHome.scala.html" -> (1, "the viewer")
  )

  "the session's series reach" should {

    "be added by withSeries only from Secured's session and LoginResults, never for API tokens or root's edit form" in {
      // calls only: a definition (`def withSeries(`, ContestsFilter's own) is none
      val callers = counts("""(?<![\w.])(?<!def )withSeries\(|Secured\.withSeries\(""".r).keySet
      (callers === Set("app/controllers/Secured.scala", "app/controllers/LoginResults.scala")) and
        (callers must not(contain(beEqualTo("app/services/ApiTokenService.scala")))) and
        (callers must not(contain(beEqualTo("app/controllers/UserController.scala"))))
    }

    "be read only by Secured and JurorContests (User defines it), each of them still read by the scan" in {
      val found = readers(SeriesReach)(sources)
      ((found -- SeriesReachReaders) must beEmpty) and
        ((SeriesReachReaders -- found) aka "listed files where the scan finds no read" must beEmpty)
    }

    "be found when read, by each accessor, in Scala and in a view, and not where User defines it (it is not vacuous)" in {
      val reads = planted(Seq("user.seriesContests.map(_.contestId)", "u.derivedRoles.get(contestId)",
        "if (user.seriesGranted.nonEmpty) 1 else 2", "user.inSeriesContest(contestId)", "u.derivedOptIn && admin")) ++
        planted(Seq("@if(user.seriesGranted.nonEmpty) { <a href=\"#\">series</a> }"), ".scala.html")
      val lookAlikes = planted(Seq("seriesContests: Seq[SeriesContest] = Nil,",
        "def derivedRoles: Map[Long, Set[String]] = Map.empty", "def inSeriesContest(contestId: Long): User = this",
        "if (derivedOptIn) derivedRoles.get(1) else None", "user.copy(derivedOptIn = true)",
        "user.seriesGrantedAt", "// user.seriesContests (Secured's helper)",
        "/** As [[User.derivedRoles]], `u.derivedOptIn`. */"))
      (readers(SeriesReach)(reads) === reads.map(_.path).toSet) and (readers(SeriesReach)(lookAlikes) must beEmpty)
    }
  }

  "seriesAccountContests" should {
    "be read only by the account rules, each of them still read by the scan" in {
      val found = readers(AccountContests)(sources)
      ((found -- AccountRules) must beEmpty) and
        ((AccountRules -- found) aka "listed files where the scan finds no read" must beEmpty)
    }

    "be found when read, in each form, and not in a look-alike (it is not vacuous)" in {
      val reads = planted(Seq("SeriesAdminJdbc.seriesAccountContests(user.id)", "seriesAccountContests(actor.id)",
        "import db.scalikejdbc.SeriesAdminJdbc.seriesAccountContests",
        "import db.scalikejdbc.SeriesAdminJdbc.{seriesAccountContests => reach}", "ids.flatMap(seriesAccountContests)",
        "def seriesAccountContests(userId: Long): Seq[Long] = Nil"))
      val lookAlikes = planted(Seq("seriesAccountContestsOf(user)", "mySeriesAccountContests(user)",
        "SeriesAdminJdbc.seriesContests(user.id)", "// as SeriesAdminJdbc.seriesAccountContests(user.id)"))
      (readers(AccountContests)(reads) === reads.map(_.path).toSet) and
        (readers(AccountContests)(lookAlikes) must beEmpty)
    }
  }

  "the opt-ins" should {
    "be exactly the listed derived = true actions" in {
      counts("""derived = true""".r) === DerivedOptIns.view.mapValues(_._1).toMap
    }
    "be exactly the listed account-reach actions (Secured.realAdminOf's callers among them)" in {
      counts("""accountReach = true|accountAdminPermission\(|realAdmin(Of|In)\(""".r) === AccountReach.view.mapValues(
        _._1).toMap
    }
  }

  // SeriesAdminJdbc's own readers, live and held, are run on the database instead: SeriesAdminsSpec's
  // "SeriesAdminJdbc's readers" (a waiting, a revoked, a deleted account's and a retired series' grant)
  "a grant waiting for root's confirmation" should {

    /** The writes and lookups of unrevoked grants in SeriesAdminJdbc, which may read `revoked_at IS
      * NULL` alone: the two conditions' definitions, the key's row (`unrevoked`), revoke,
      * markToConfirm, confirm, setFromYear, a join's `unrevokedOf` and `moveTo`, and the links a revoke
      * revokes (`revokeLinksIn`, on account_token).
      */
    val UnrevokedSites = 10

    /** A triple-quoted literal. */
    val Triple = "(?s)\"\"\"(.*?)\"\"\"".r

    /** A single-quoted literal, on one line: read in the text left once the triple-quoted ones are blanked. */
    val Single = "\"((?:[^\"\\\\\n]|\\\\.)*)\"".r

    /** The SQL literals (triple- or single-quoted) of `text` that name the `series_admin` table, any case. */
    def queries(text: String): Seq[String] =
      (Triple.findAllMatchIn(text).map(_.group(1)).toSeq ++
        Single.findAllMatchIn(Triple.replaceAllIn(text, " ")).map(_.group(1)))
        .filter(q => "(?i)\\b(?:from|join|update)\\s+series_admin\\b".r.findFirstIn(q).nonEmpty).toSeq

    /** SeriesAdminJdbc, whose own readers are counted ([[UnrevokedSites]]) instead of read per query. */
    val GrantsOwn = "app/db/scalikejdbc/SeriesAdminJdbc.scala"

    /** The files that read grants: SeriesAdminJdbc, COI (access: live grants), join proposals (protection: held grants). */
    val GrantReaders = Set(GrantsOwn, "app/db/scalikejdbc/CoiMembers.scala",
      "app/db/scalikejdbc/AccountJoinRequestJdbc.scala")

    /** A read of grants in SQL. */
    val GrantRead = """(?i)(?:from|join)\s+series_admin\b""".r

    /** The shared conditions a query of grants outside SeriesAdminJdbc takes. */
    val SharedCondition = "(liveGrantCondition|heldGrantCondition)\\(".r

    /** A grant read as unrevoked by its own condition, not a shared one. */
    val RevokedAlone = """(?i)sa\.revoked_at\s+IS\s+NULL""".r

    /** The queries of `in` that read grants outside SeriesAdminJdbc, each with its file. */
    def grantQueries(in: Seq[Source]): Seq[(String, String)] = {
      val grantReaders = readers(GrantRead)(in)
      in.filter(f => f.path.endsWith(".scala") && grantReaders(f.path) && f.path != GrantsOwn)
        .flatMap(f => queries(f.text).map(f.path -> _))
    }

    /** Those of [[grantQueries]] that take no shared condition. */
    def unshared(in: Seq[Source]): Seq[(String, String)] =
      grantQueries(in).filterNot { case (_, q) => SharedCondition.findFirstIn(q).nonEmpty }

    "count exactly as a revoked one for access: every query reading grants elsewhere takes a shared condition" in {
      (readers(GrantRead)(sources) === GrantReaders) and
        // per query: COI reads access (live grants), join proposals read protection (held grants)
        (unshared(sources) must beEmpty) and
        (grantQueries(sources).map(_._1).toSet aka "the files whose queries of grants the scan reads" must
          beEqualTo(GrantReaders - GrantsOwn)) and
        (readers(RevokedAlone)(sources) === Set(GrantsOwn)) and
        (counts("""(?i)revoked_at\s+IS\s+NULL""".r).get(GrantsOwn) must beSome(UnrevokedSites))
    }

    "be flagged in a query of grants without a shared condition, and in a read of sa.revoked_at IS NULL (it is not vacuous)" in {
      val tq = "\"\"\""
      def sql(queries: Seq[String], suffix: String = ".scala") =
        planted(queries.map(q => "object T {\n  def read = sql" + tq + q + tq + "\n}\n"), suffix)
      val unconditioned = sql(Seq("SELECT sa.user_id FROM series_admin sa WHERE sa.series_id = $seriesId",
        "select 1 from contest_jury c join series_admin sa on sa.series_id = c.series_id",
        "SELECT c.id FROM contest_jury c\n    JOIN   series_admin sa\n    ON sa.series_id = c.series_id"))
      // a file that reads grants and updates them: each query is read on its own, the UPDATE too
      val readAndUpdate = planted(Seq("object T {\n  def read = sql" + tq +
        "SELECT sa.user_id FROM series_admin sa WHERE sa.series_id = $seriesId" + tq + "\n  def write = sql" + tq +
        "UPDATE series_admin sa SET sa.from_year = $year WHERE sa.id = $id" + tq + "\n}\n"))
      // single-quoted literals, one line each
      val oneLine = planted(Seq(
        "object T {\n  def read = sql\"SELECT sa.user_id FROM series_admin sa WHERE sa.id = $id\"\n}\n",
        "object T {\n  def any = sqls\"EXISTS (SELECT 1 FROM series_admin sa WHERE sa.user_id = $id)\"\n}\n"))
      val conditioned = sql(Seq(
        "SELECT sa.user_id FROM series_admin sa WHERE ${SeriesAdminJdbc.liveGrantCondition(sqls\"sa\")}",
        "EXISTS (SELECT 1 FROM series_admin sa WHERE ${SeriesAdminJdbc.heldGrantCondition(sqls\"sa\")})"))
      // another table; SeriesAdminJdbc's own (counted instead); a view (no query)
      val notGrants = sql(Seq("SELECT n.id FROM series_admin_notice n WHERE n.user_id = $userId")) ++
        Seq(Source(GrantsOwn,
          "object SeriesAdminJdbc {\n  def all = sql" + tq + "SELECT * FROM series_admin sa" + tq +
            "\n}\n")) ++
        sql(Seq("SELECT 1 FROM series_admin sa"), ".scala.html")
      // a literal that names the table in no query (CoiMembers' role code), beside a conditioned query
      val roleCode = planted(Seq("object T {\n  val Role = \"series_admin\"\n  def read = sql" + tq +
        "SELECT 1 FROM series_admin sa WHERE ${SeriesAdminJdbc.liveGrantCondition(sqls\"sa\")}" + tq + "\n}\n"))
      val revoked = planted(Seq("WHERE sa.user_id = $u AND sa.revoked_at IS NULL", "where sa.revoked_at is null",
        "WHERE sa.series_id = $s AND sa.revoked_at\n      IS  NULL"))
      val notRevoked = planted(Seq("WHERE sa.revoked_at IS NOT NULL", "WHERE t.revoked_at IS NULL AND t.kind = $k",
        "// a grant is live while sa.revoked_at IS NULL"))
      (unshared(unconditioned).map(_._1).toSet === unconditioned.map(_.path).toSet) and
        (unshared(unconditioned).size === unconditioned.size) and
        (unshared(readAndUpdate).size === 2) and
        (unshared(oneLine).map(_._1) === oneLine.map(_.path)) and
        (grantQueries(roleCode).size === 1) and (unshared(roleCode) must beEmpty) and
        (grantQueries(conditioned).map(_._1).toSet === conditioned.map(_.path).toSet) and
        (unshared(conditioned) must beEmpty) and
        (grantQueries(notGrants) must beEmpty) and
        (readers(RevokedAlone)(revoked) === revoked.map(_.path).toSet) and
        (readers(RevokedAlone)(notRevoked) must beEmpty)
    }
  }

  "target root checks" should {
    "be User.isProtectedTarget: the isRoot and is_root sites left are the listed ones" in {
      counts("""\.isRoot\b|\bis_root\b""".r) === RootSites.view.mapValues(_._1).toMap
    }
  }

  /** The places that show other jurors' votes of a round, or tell whether they may, each behind
    * `GalleryService.othersVotesVisible` or its batch form `othersVotesVisibleIn` (the conflict-of-interest rule, the maintainer's decision of
    * 2026-11-24: a juror of a round sees only their own votes in it while it is open, whatever their role).
    */
  private val OthersVotesSites: Map[String, (Int, String)] = Map(
    "app/services/GalleryService.scala" -> (4,
      "the definitions (othersVotesVisible delegating to its batch form " +
        "othersVotesVisibleIn: one rule); viewAs: every gallery view (gallery, by rate, file list, " +
        "CSV, comments report and its CSV, the JSON endpoints) and the large view as another juror or all (0)"),
    "app/graphql/GraphQLSchema.scala" -> (1,
      "GraphQL's Round.othersVotesVisible flag, for a contest's rounds " +
        "(roundImages and image apply the rule through GalleryService.viewAs)"),
    "app/graphql/RoundQueries.scala" -> (1,
      "GraphQL's roundStat: other jurors' selections, rejections and the " +
        "totals by vote, hidden as in roundStatTable"),
    "app/controllers/LargeViewController.scala" -> (1, "the large view's every-juror votes panel (juryStat)"),
    "app/controllers/MonumentController.scala" -> (1, "a monument's files in a round: own votes only"),
    "app/controllers/AuthorsController.scala" -> (1,
      "the contest's rounds where the user sees every juror's votes, read once: a round's authors with them, and the " +
        "accessible rounds in its Track menu"),
    "app/views/NavbarFacts.scala" -> (1,
      "the organisers' bar (navbar.scala.html): the juror menu and all the jurors' views"),
    "app/controllers/RoundReviewController.scala" -> (1,
      "Jurors and voting's reading (JurorsReading.others), asked once: " +
        "its jurors' table's other jurors' selections, rejections, lists and totals (RoundJurorsPage.others, which " +
        "loadAs takes as it is, never from facts; no fact of flow.RoundActions asks it since 2026-12-10)"),
    "app/controllers/RoundSourcePreviewController.scala" -> (1,
      "othersVotesSeen, in mayOpenPreview beside mayEditSource: " +
        "a source preview's page, the review page's latest-change line (latestChange) and the lines tab's Back to the " +
        "preview (RoundReviewController.linesTabView) for one who does not administer the round (an organizer): its voted " +
        "and unvoted files and the tiles' tasks and votes (VoteJdbc.taskCounts) count every juror's votes, 404 to an " +
        "organizer who judges the open round. Its form, POST and apply are an administrator's (mayEditSource), a juror of " +
        "the open round too (the maintainer, 2026-12-10). A preview's proposed file list itself (V120) follows Matching " +
        "files' own access (2026-12-08)"),
    "app/controllers/RoundController.scala" -> (2,
      "the statistics, read once: the jurors' table's other jurors' " +
        "selections, rejections, lists and totals (roundStatTable's `others`) and the comments report's link (the viewer's " +
        "own list in an open round they judge); the round's change log beside it, for those who administer the round " +
        "also while they judge it (Secured.administersRound, the maintainer, 2026-12-10; none for an organizer who judges " +
        "the open round); the round form's cut control's link to the previous round's " +
        "rating view (all the jurors' votes): none for a juror of that open round (withCutLinks)")
  )

  /** The queries that read every juror's votes of a round together outside [[controllers.RoundList]]
    * (whose all-jurors lists come from `GalleryService.viewAs`, behind the rule), and the only files
    * that may name each: its definition, and callers that show the result behind `othersVotesVisible`
    * or not at all (F2 of the conflict-of-interest review). A new caller is checked against the rule
    * and listed here.
    */
  private val AggregateVoteReaders: Seq[(String, Set[String], String)] = Seq(
    ("""\b(getRoundStat|RoundService\.roundStat)\(""",
      Set("app/services/RoundService.scala", "app/controllers/RoundController.scala", "app/graphql/RoundQueries.scala",
        "app/controllers/RoundJurorsPage.scala"),
      "each juror's tallies and the totals by vote: the round's stat table only (the " +
        "statistics and \"Jurors and voting\"), which hides other jurors' columns and the totals from a juror of the open round (roundStatTable); " +
        "GraphQL's roundStat (RoundQueries), which hides the same behind GalleryService.othersVotesVisible"),
    // a member import of the reader, after which a plain `roundStat(` call names it (CodeRabbit on #182): only
    // RoundService's class, which imports its companion's members
    ("""\bimport\s+(services\.)?RoundService\.([_*]|roundStat\b|\{[^}]*\broundStat\b[^}]*\})""",
      Set("app/services/RoundService.scala"),
      "a member import of RoundService.roundStat (or all of RoundService's members), which a plain roundStat( call " +
        "then names: RoundService's class only, for getRoundStat"),
    ("""\broundUserStat\(""",
      Set("app/db/RoundRepo.scala", "app/db/scalikejdbc/Round.scala", "app/services/RoundService.scala"),
      "every juror's count per rate: getRoundStat only"),
    ("""\bimageCountsByRate\(""",
      Set("app/db/RoundRepo.scala", "app/db/scalikejdbc/Round.scala", "app/services/RoundService.scala"),
      "a binary round's files with a vote of each rate: getRoundStat only"),
    ("""\bselectedImageCount\(""", Set("app/db/RoundRepo.scala", "app/db/scalikejdbc/Round.scala"),
      "a binary round's selected files: no caller"),
    ("""AuthorStats\.ofRound\(""", Set("app/controllers/AuthorsController.scala"),
      "a round's authors with every juror's votes: refused to a juror of the open round"),
    ("""\bbyRoundAndImageWithJury\(""",
      Set("app/db/scalikejdbc/VoteJdbc.scala", "app/controllers/LargeViewController.scala"),
      "a file's every juror's votes: the large view's panel, behind the rule"),
    ("""\bCriteriaRate\.averages\(""",
      Set("app/controllers/Csv.scala", "app/controllers/LargeViewController.scala",
        "app/ua/org/wikimedia/wlx/jury/CriteriaResults.scala"),
      "a file's criteria averages of every juror (no juror given): the CSV (all-jurors list, behind viewAs), the large view " +
        "(behind viewAs) and CriteriaResults.of (a gallery's tabs, behind viewAs); a new page needs the rule, not canViewOrgInfo alone"),
    ("""\bImageJdbc\.rateDistribution\(""",
      Set("app/controllers/GalleryController.scala", "app/services/GalleryService.scala"),
      "a round's files per rate of a juror, every juror's with asUserId 0: the gallery's tabs (asUserId from viewAs) and " +
        "GalleryService.rateDistribution; a new page needs the rule, not canViewOrgInfo alone"),
    ("""\btaskCounts\(""", Set("app/db/scalikejdbc/VoteJdbc.scala", "app/controllers/RoundSourcePreviewController.scala"),
      "every juror's open tasks and cast votes of a file, cast or not and never a vote's value: the source preview's " +
        "removal tiles, its page for the round's administrators, a juror of the open round too (2026-12-10), and " +
        "otherwise behind othersVotesVisible (mayOpenPreview)"),
    ("""RoundImageQuery\.of\(""", Set("app/controllers/RoundList.scala"),
      "a list's files with round_image's sums: RoundList only")
  )

  "the conflict-of-interest rule" should {
    "guard every place that shows other jurors' votes" in {
      counts("""othersVotesVisible(In)?\(""".r) === OthersVotesSites.view.mapValues(_._1).toMap
    }

    "keep the queries of every juror's votes together to their listed callers, each still found there" in {
      forall(AggregateVoteReaders) { case (pattern, allowed, _) =>
        (pattern -> counts(pattern.r).keySet) === (pattern -> allowed)
      }
    }

    "catch a member import of the aggregate reader, not an import of RoundService itself" in {
      val importPattern = AggregateVoteReaders.map(_._1).find(_.contains("import")).get.r
      val caught = Seq("import services.RoundService.roundStat", "import services.RoundService.{getX, roundStat}",
        "import services.RoundService.{roundStat => stat}", "import services.RoundService._", "import RoundService._",
        "import services.RoundService.*")
      val passed = Seq("import services.RoundService", "import services.RoundService.roundStatX",
        "import services.RoundServiceHelpers._")
      (readers(importPattern)(planted(caught)) === planted(caught).map(_.path).toSet) and
        (readers(importPattern)(planted(passed)) must beEmpty)
    }
  }
}
