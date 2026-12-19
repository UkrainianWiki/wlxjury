package security
package data

import org.specs2.mutable.Specification

/** db practices §5.2 (the explicit-sessions plan, `docs/plans/2026-12-16-explicit-db-sessions.md`
  * §3.4): an auto session (`AutoSession`, an object's `autoSession`, `ReadOnlyAutoSession`, the
  * named ones, qualified or not) borrows a connection of its own for each call, outside the
  * caller's transaction. Two kinds of declaration hand one out, each counted per file in `app/`:
  *
  *  - a `DBSession` parameter defaulting to one ([[ParameterAllowance]]): new code takes
  *    `(implicit session: DBSession)` without a default;
  *  - an implicit provider of one, `implicit def`/`val`/`lazy val name: DBSession = autoSession`
  *    ([[ProviderAllowance]]): worse than a default, since it supplies an auto session to every
  *    call in its scope; new code adds none.
  *
  * Both allowances only shrink: a file may not gain one, and a file that loses some has its count
  * lowered (or its entry removed) in the same change, so the ratchet holds.
  *
  * A text scan (comments dropped): it doesn't see an auto session through an alias or an inferred
  * type. A plain `val`/`def` of an auto session (not implicit, so used by name) is neither kind.
  */
class SessionDefaultsSpec extends Specification {

  import SessionDefaultsSpec.Counts

  /** `DBSession` parameters defaulting to an auto session, per file, from master `35815b4c`. Only
    * shrinks: lower an entry when its file loses a default, remove it at zero; never raise one or
    * add a file.
    */
  private val ParameterAllowance: Map[String, Int] = Map(
    "app/controllers/RoundActionFacts.scala" -> 1,
    "app/controllers/RoundHeader.scala" -> 1,
    "app/controllers/RoundPhases.scala" -> 4,
    "app/controllers/UserController.scala" -> 1,
    "app/db/ImageRepo.scala" -> 1,
    "app/db/RoundRepo.scala" -> 1,
    "app/db/scalikejdbc/AccountChangeJdbc.scala" -> 3,
    "app/db/scalikejdbc/AccountJoinJdbc.scala" -> 16,
    "app/db/scalikejdbc/AccountJoinRequestJdbc.scala" -> 3,
    "app/db/scalikejdbc/AccountTokenJdbc.scala" -> 10,
    "app/db/scalikejdbc/ApiTokenJdbc.scala" -> 3,
    "app/db/scalikejdbc/AuthorStats.scala" -> 2,
    "app/db/scalikejdbc/CoiMembers.scala" -> 7,
    "app/db/scalikejdbc/ContestChangeJdbc.scala" -> 11,
    "app/db/scalikejdbc/CriterionJdbc.scala" -> 8,
    "app/db/scalikejdbc/FirstUploadJdbc.scala" -> 1,
    "app/db/scalikejdbc/ImageJdbc.scala" -> 24,
    "app/db/scalikejdbc/LegacyPasswordRetirementJdbc.scala" -> 3,
    "app/db/scalikejdbc/MonumentJdbc.scala" -> 2,
    "app/db/scalikejdbc/Round.scala" -> 18,
    "app/db/scalikejdbc/RoundConflicts.scala" -> 1,
    "app/db/scalikejdbc/RoundCounts.scala" -> 8,
    "app/db/scalikejdbc/RoundImageEventJdbc.scala" -> 2,
    "app/db/scalikejdbc/RoundImageInvariants.scala" -> 4,
    "app/db/scalikejdbc/RoundImageJdbc.scala" -> 20,
    "app/db/scalikejdbc/RoundStatLinks.scala" -> 2,
    "app/db/scalikejdbc/SeriesAdminJdbc.scala" -> 17,
    "app/db/scalikejdbc/SeriesJdbc.scala" -> 4,
    "app/db/scalikejdbc/SessionUpgradeWindowJdbc.scala" -> 1,
    "app/db/scalikejdbc/User.scala" -> 22,
    "app/db/scalikejdbc/UserContestJdbc.scala" -> 5,
    "app/db/scalikejdbc/UserIdentityJdbc.scala" -> 5,
    "app/db/scalikejdbc/VoteJdbc.scala" -> 2,
    "app/db/scalikejdbc/rewrite/ImageDbNew.scala" -> 15,
    "app/db/scalikejdbc/rewrite/RoundImageQuery.scala" -> 6,
    "app/org/intracer/wmua/Comment.scala" -> 9,
    "app/org/intracer/wmua/CriteriaRate.scala" -> 3,
    "app/org/intracer/wmua/CriteriaResults.scala" -> 1,
    "app/services/AccountJoin.scala" -> 3,
    "app/services/AccountNotices.scala" -> 1,
    "app/services/AccountRetirement.scala" -> 3,
    "app/services/AccountTokenService.scala" -> 1,
    "app/services/DuplicateAccounts.scala" -> 2,
    "app/services/ImageService.scala" -> 2,
    "app/services/MembershipRemoval.scala" -> 1,
    "app/services/RoundService.scala" -> 2,
    "app/services/ShareLinkService.scala" -> 4,
    "app/services/diagnostics/ContestHealth.scala" -> 4,
    "app/services/diagnostics/RecentActivity.scala" -> 1,
    "app/services/distribution/RoundDistributionHandler.scala" -> 8,
    "app/services/distribution/RoundFreezes.scala" -> 4,
    "app/services/distribution/RoundJobGate.scala" -> 4,
    "app/services/distribution/RoundJobHold.scala" -> 2,
    "app/services/distribution/RoundMembershipHandler.scala" -> 2,
    "app/services/distribution/RoundQuorum.scala" -> 3,
    "app/services/distribution/RoundReassign.scala" -> 6,
    "app/services/distribution/RoundRebalanceHandler.scala" -> 4,
    "app/services/distribution/RoundRebalanceService.scala" -> 2,
    "app/services/distribution/RoundSourceSnapshot.scala" -> 1,
    "app/services/distribution/RoundStartBlock.scala" -> 2,
    "app/services/distribution/SourcePreview.scala" -> 6,
    "app/services/jobs/Job.scala" -> 22,
    "app/services/series/ContestReuse.scala" -> 1,
    "app/services/series/ContestSeries.scala" -> 5,
    "app/services/series/ReuseScanHandler.scala" -> 3,
    "app/services/series/SeriesAdmins.scala" -> 7
  )

  /** Implicit providers of an auto session, per file, from master `35815b4c`. Only shrinks, as
    * [[ParameterAllowance]].
    */
  private val ProviderAllowance: Map[String, Int] = Map(
    "app/controllers/RoundController.scala" -> 1,
    "app/controllers/RoundEditState.scala" -> 1,
    "app/db/scalikejdbc/CategoryJdbc.scala" -> 1,
    "app/db/scalikejdbc/ContestJuryJdbc.scala" -> 1,
    "app/db/scalikejdbc/ImageJdbc.scala" -> 1,
    "app/db/scalikejdbc/Round.scala" -> 1,
    "app/db/scalikejdbc/User.scala" -> 1,
    "app/db/scalikejdbc/VoteJdbc.scala" -> 1,
    "app/db/scalikejdbc/rewrite/ImageDbNew.scala" -> 1
  )

  /** A declaration typed `DBSession` with an auto session on the right, and the keywords before
    * its name, matched explicitly (any whitespace between them): group 1 is `implicit` for a
    * provider, group 2 a plain `val`/`var`/`def`; neither, a parameter.
    */
  private val AutoSessionDeclaration =
    ("""(?:\b(implicit)\s+(?:(?:final|override|private|protected|lazy)\s+)*(?:val|var|def)\s+|\b(val|var|def)\s+)?""" +
      """\b\w+\s*(?:\(\s*\))?\s*:\s*(?:scalikejdbc\.)?DBSession\s*=\s*(?:[\w.]+\.)?""" +
      """(?:AutoSession|autoSession|ReadOnlyAutoSession|NamedAutoSession|ReadOnlyNamedAutoSession)\b""").r

  private def count(text: String): Counts = {
    val matches = AutoSessionDeclaration.findAllMatchIn(text).toList
    Counts(
      parameters = matches.count(m => m.group(1) == null && m.group(2) == null),
      providers = matches.count(_.group(1) != null))
  }

  private lazy val found: Seq[(String, Counts)] =
    SourceScan.files("app", ".scala").map(s => s.path.replaceFirst("^.*?(app/)", "$1") -> count(s.text))

  private lazy val foundParameters: Map[String, Int] =
    found.map { case (f, c) => f -> c.parameters }.filter(_._2 > 0).toMap
  private lazy val foundProviders: Map[String, Int] =
    found.map { case (f, c) => f -> c.providers }.filter(_._2 > 0).toMap

  private def over(found: Map[String, Int], allowance: Map[String, Int]): Seq[String] =
    found.collect {
      case (file, n) if n > allowance.getOrElse(file, 0) => s"$file: $n (allowed ${allowance.getOrElse(file, 0)})"
    }
      .toSeq.sorted

  private def under(found: Map[String, Int], allowance: Map[String, Int]): Seq[String] =
    allowance.collect {
      case (file, n) if found.getOrElse(file, 0) < n => s"$file: ${found.getOrElse(file, 0)} (allowance $n)"
    }
      .toSeq.sorted

  "the scan of auto sessions" should {

    "tell parameters from implicit providers, whatever the whitespace (it is not vacuous)" in {
      val parameters =
        """def a(id: Long)(implicit session: DBSession = AutoSession) = ???
          |def b(implicit s: DBSession = autoSession): Int = 1
          |def c()(implicit session: scalikejdbc.DBSession = scalikejdbc.AutoSession) = ???
          |def d(implicit session: DBSession =
          |  RoundUser.autoSession) = ???
          |def e(implicit session: DBSession = ReadOnlyAutoSession) = ???
          |def f(implicit
          |    session: DBSession = NamedAutoSession("other")) = ???
          |""".stripMargin
      val providers =
        """implicit def session: DBSession = autoSession
          |implicit val session: scalikejdbc.DBSession = scalikejdbc.AutoSession
          |implicit val    session: DBSession = AutoSession
          |private implicit lazy val session: DBSession = AutoSession
          |implicit def
          |    session: DBSession = autoSession
          |implicit   lazy
          |  val s: DBSession = User.autoSession
          |""".stripMargin
      val neither =
        """def g(implicit session: DBSession) = ???
          |def h(implicit session: DBSession = ctx.session) = ???
          |implicit val session: DBSession = ctx.session
          |val session: DBSession = AutoSession
          |def   session: DBSession = AutoSession
          |val
          |  session: DBSession = AutoSession
          |""".stripMargin
      (count(parameters) === Counts(6, 0)) and (count(providers) === Counts(0, 6)) and (count(neither) === Counts(0, 0))
    }

    "find what the allowances list, while they list anything" in {
      ((ParameterAllowance.isEmpty || foundParameters.nonEmpty) must beTrue) and
        ((ProviderAllowance.isEmpty || foundProviders.nonEmpty) must beTrue)
    }
  }

  "DBSession parameters defaulting to an auto session" should {

    "not be added: no file has more than its allowance" in {
      val added = over(foundParameters, ParameterAllowance)
      (added must beEmpty).updateMessage(_ =>
        "Defaults to an auto session added (db practices §5.2: take (implicit session: DBSession) without a " +
          "default, and pass the caller's session): " + added.mkString("; "))
    }

    "only shrink: an allowance above its file's count is lowered in the same change" in {
      val removed = under(foundParameters, ParameterAllowance)
      (removed must beEmpty).updateMessage(_ =>
        "Defaults removed: lower these entries of SessionDefaultsSpec.ParameterAllowance to the count found " +
          "(remove an entry at 0) in this change, so they can't come back: " + removed.mkString("; "))
    }
  }

  "implicit providers of an auto session" should {

    "not be added: no file has more than its allowance" in {
      val added = over(foundProviders, ProviderAllowance)
      (added must beEmpty).updateMessage(_ =>
        "Implicit auto sessions added (db practices §5.2: no implicit DBSession = AutoSession in scope; take " +
          "the caller's session as an implicit parameter): " + added.mkString("; "))
    }

    "only shrink: an allowance above its file's count is lowered in the same change" in {
      val removed = under(foundProviders, ProviderAllowance)
      (removed must beEmpty).updateMessage(_ =>
        "Implicit auto sessions removed: lower these entries of SessionDefaultsSpec.ProviderAllowance to the " +
          "count found (remove an entry at 0) in this change, so they can't come back: " + removed.mkString("; "))
    }
  }

  /** `CRUDMapper`'s writers that `User`, `Round`, `ContestJuryJdbc`, `VoteJdbc`, `ImageJdbc` and `CategoryJdbc` inherit, each with an auto-session default that an override
    * can't take away (the explicit-sessions plan's `writers-no-default`: they keep extending it for their
    * finders). Not a writer of their own (`updateUser`, `createWithHash`, `updateColumns`, …): those take the caller's
    * session.
    */
  private val InheritedWriter =
    """(updateBy(?:Id(?:AndTimestamp|AndVersion)?|Handler)?|deleteBy(?:Id(?:AndOptionalTimestamp|AndTimestamp|AndVersion)?)?""" +
      """|deleteAll|createWith(?:Attributes|NamedValues|PermittedAttributes)|softDelete\w*)\b"""

  /** `JoinTable`'s writers (scalikejdbc-orm's `NoIdCUDFeature`), each with an auto-session default:
    * `UserContestJdbc` and `RoundUser` keep extending it for their finders and wrap them (`updateRole`, `delete`,
    * `RoundUser.setActive`).
    */
  private val JoinTableWriter =
    """(updateBy|deleteBy|deleteAll|createWith(?:Attributes|NamedValues|PermittedAttributes))\b"""

  /** A mapper whose inherited writers are called only through its own: its name, its file and the
    * writers' pattern.
    */
  private final case class Mapper(name: String, file: String, writers: String)

  private val Mappers = Seq(
    Mapper("User", "app/db/scalikejdbc/User.scala", InheritedWriter),
    Mapper("UserContestJdbc", "app/db/scalikejdbc/UserContestJdbc.scala", JoinTableWriter),
    Mapper("Round", "app/db/scalikejdbc/Round.scala", InheritedWriter),
    Mapper("RoundUser", "app/db/scalikejdbc/Round.scala", JoinTableWriter),
    Mapper("ContestJuryJdbc", "app/db/scalikejdbc/ContestJuryJdbc.scala", InheritedWriter),
    Mapper("VoteJdbc", "app/db/scalikejdbc/VoteJdbc.scala", InheritedWriter),
    Mapper("ImageJdbc", "app/db/scalikejdbc/ImageJdbc.scala", InheritedWriter),
    Mapper("CategoryJdbc", "app/db/scalikejdbc/CategoryJdbc.scala", InheritedWriter))

  /** A name standing for the mapper `name` (`val userDao: User.type = User`, testkit's `TestDb`): group 1. */
  private def aliasOf(name: String) = ("""\b(?:val|def|lazy\s+val)\s+(\w+)\s*:\s*(?:[\w.]+\.)?""" + name +
    """\.type\b""").r

  private val UserAlias = aliasOf("User")

  /** A step of a chain between the mapper and the writer (`.joins(…)`, `.withAlias(…)`,
    * `.withTableName(…)`): a name and its arguments, if any, nested one level.
    */
  private val ChainStep = """\s*\.\s*\w+\s*(?:\((?:[^()]|\([^()]*\))*\))?"""

  /** The inherited writers (`writers`) called on the mapper `name` or on one of `aliases`, directly or
    * at the end of a chain of up to four steps (`User.joins(…).deleteById(id)`).
    */
  private def inheritedWriter(name: String, aliases: Set[String], writers: String) =
    ("""\b(?:""" + (aliases + name).toSeq.sorted.mkString("|") + """)(?:""" + ChainStep + """){0,4}?\s*\.\s*""" +
      writers).r

  private def userInheritedWriter(aliases: Set[String]) = inheritedWriter("User", aliases, InheritedWriter)

  private def aliasesIn(sources: Seq[SourceScan.Source], alias: scala.util.matching.Regex = UserAlias): Set[String] =
    sources.flatMap(s => alias.findAllMatchIn(s.text).map(_.group(1))).toSet

  /** Inside the mapper's file, the inherited writers called bare, and the declarations they may be in. */
  private def bareWriter(writers: String) = ("""(?<![\w.])""" + writers).r
  private val BareInheritedWriter = bareWriter(InheritedWriter)
  private val Def = """(?m)^\s*(?:(?:private|protected|override|final|implicit)(?:\[\w+\])?\s+)*def\s""".r
  private val SessionParameter = """implicit\s+session\s*:\s*DBSession\s*\)""".r

  /** The bare inherited writers in `text` not in a method that takes the caller's session, by line. */
  private def bareWithoutSession(source: SourceScan.Source, bare: scala.util.matching.Regex = BareInheritedWriter)
      : Seq[Int] =
    bare.findAllMatchIn(source.text).toList.filterNot { m =>
      Def.findAllMatchIn(source.text.substring(0, m.start)).toList.lastOption
        .exists(d => SessionParameter.findFirstIn(source.text.substring(d.start, m.start)).nonEmpty)
    }.map(m => source.lineOf(m.start))

  "the inherited writers of a wrapped mapper (User's, Round's, ContestJuryJdbc's, VoteJdbc's, ImageJdbc's and CategoryJdbc's CRUDMapper, UserContestJdbc's and RoundUser's JoinTable)" should {

    "find the calls, qualified, chained and bare (it is not vacuous)" in {
      val called = SourceScan.Source("Sample.scala",
        """User.deleteById(1)
          |db.scalikejdbc.User .updateById(id).withAttributes("theme" -> "dark")
          |User.createWithAttributes("email" -> "a")
          |val dao: db.scalikejdbc.User.type = User
          |dao.deleteById(2)
          |UserContestJdbc.deleteById(3)
          |User.createWithHash(user)
          |User.deleteByIdAndVersion(4, 1)
          |""".stripMargin)
      val user = SourceScan.Source("User.scala",
        """def setTheme(id: Long)(implicit session: DBSession): Unit =
          |  updateById(id).withAttributes("theme" -> "dark")
          |def drop(id: Long): Unit =
          |  deleteById(id)
          |def ok(id: Long)(implicit session: DBSession): Unit = UserContestJdbc.deleteByUser(id)
          |def set(id: Long)(implicit session: DBSession): Unit = ()
          |implicit def session: DBSession = autoSession
          |  deleteAll()
          |""".stripMargin)
      val chained = SourceScan.Source("Chained.scala",
        """User.joins(User.contestsRef).deleteById(5)
          |userDao.withAlias(u => u).updateById(1).withAttributes("theme" -> "dark")
          |User
          |  .withTableName("users")
          |  .deleteAll()
          |User.findById(1).map(u => UserContestJdbc.deleteById(u.getId))
          |User.where("email" -> "a").apply().map(_.id)
          |""".stripMargin)
      (SourceScan.hits(Seq(chained), userInheritedWriter(Set("userDao"))) ===
        Map("Chained.scala" -> Seq(1, 2, 3))) and
        (aliasesIn(Seq(called)) === Set("dao")) and
        (SourceScan.hits(Seq(called), userInheritedWriter(aliasesIn(Seq(called)))) ===
          Map("Sample.scala" -> Seq(1, 2, 3, 5, 8))) and
        (bareWithoutSession(user) === Seq(4, 8))
    }

    "find UserContestJdbc's JoinTable writers too, qualified, through a name for it, chained and bare" in {
      val called = SourceScan.Source("Sample.scala",
        """UserContestJdbc.deleteBy(sqls.eq(column.userId, 1))
          |val members: UserContestJdbc.type = UserContestJdbc
          |members.updateBy(sqls.eq(column.userId, 1)).withAttributes("role" -> "jury")
          |UserContestJdbc.withAlias(uc => uc).deleteAll()
          |UserContestJdbc.delete(1, 2)
          |UserContestJdbc.createMembership(1, 2, "jury")
          |UserContestJdbc.deleteByUser(1)
          |""".stripMargin)
      val own = SourceScan.Source("UserContestJdbc.scala",
        """def delete(userId: Long, contestId: Long)(implicit session: DBSession): Unit =
          |  deleteBy(sqls.eq(column.userId, userId))
          |def purge(contestId: Long): Unit =
          |  deleteBy(sqls.eq(column.contestId, contestId))
          |""".stripMargin)
      val aliases = aliasesIn(Seq(called), aliasOf("UserContestJdbc"))
      (aliases === Set("members")) and
        (SourceScan.hits(Seq(called), inheritedWriter("UserContestJdbc", aliases, JoinTableWriter)) ===
          Map("Sample.scala" -> Seq(1, 3, 4))) and
        (bareWithoutSession(own, bareWriter(JoinTableWriter)) === Seq(4))
    }

    "find Round's CRUDMapper writers and RoundUser's JoinTable writers, through a name for Round, and bare in their shared file" in {
      val called = SourceScan.Source("Sample.scala",
        """Round.updateById(1).withAttributes("active" -> false)
          |val roundDao: db.scalikejdbc.Round.type = Round
          |roundDao.deleteById(2)
          |RoundUser.updateBy(sqls.eq(RoundUser.column.roundId, 1)).withAttributes("active" -> true)
          |Round.updateColumns(1, "active" -> false)
          |RoundUser.setActive(1, 2, active = true)
          |Round.updateRound(1, round)
          |""".stripMargin)
      val own = SourceScan.Source("Round.scala",
        """def updateColumns(id: Long, columns: (String, Any)*)(implicit session: DBSession): Unit =
          |  updateById(id).withAttributes(columns: _*): Unit
          |def setActive(roundId: Long, userId: Long, active: Boolean)(implicit session: DBSession): Int =
          |  updateBy(sqls.eq(ru.roundId, roundId)).withAttributes("active" -> active)
          |def reset(roundId: Long): Int =
          |  updateBy(sqls.eq(ru.roundId, roundId)).withAttributes("active" -> false)
          |""".stripMargin)
      val aliases = aliasesIn(Seq(called), aliasOf("Round"))
      (aliases === Set("roundDao")) and
        (SourceScan.hits(Seq(called), inheritedWriter("Round", aliases, InheritedWriter)) ===
          Map("Sample.scala" -> Seq(1, 3))) and
        (SourceScan.hits(Seq(called),
          inheritedWriter("RoundUser", aliasesIn(Seq(called), aliasOf("RoundUser")),
            JoinTableWriter)) === Map("Sample.scala" -> Seq(4))) and
        (bareWithoutSession(own, bareWriter(InheritedWriter)) === Seq(6)) and
        (bareWithoutSession(own, bareWriter(JoinTableWriter)) === Seq(6))
    }

    "find ContestJuryJdbc's CRUDMapper writers, qualified, through a name for it, and bare in its file" in {
      val called = SourceScan.Source("Sample.scala",
        """ContestJuryJdbc.updateById(1).withAttributes("name" -> "WLE")
          |val contestDao: db.scalikejdbc.ContestJuryJdbc.type = ContestJuryJdbc
          |contestDao.deleteById(2)
          |ContestJuryJdbc.updateIdentity(1, contest)
          |ContestJuryJdbc.deleteContest(2)
          |""".stripMargin)
      val own = SourceScan.Source("ContestJuryJdbc.scala",
        """def setCategory(id: Long, categoryId: Long)(implicit session: DBSession): Int =
          |  updateById(id).withAttributes("categoryId" -> categoryId)
          |def updateGreeting(id: Long, greeting: Greeting): Int =
          |  updateById(id).withAttributes("greeting" -> greeting.text)
          |""".stripMargin)
      val aliases = aliasesIn(Seq(called), aliasOf("ContestJuryJdbc"))
      (aliases === Set("contestDao")) and
        (SourceScan.hits(Seq(called), inheritedWriter("ContestJuryJdbc", aliases, InheritedWriter)) ===
          Map("Sample.scala" -> Seq(1, 3))) and
        (bareWithoutSession(own) === Seq(4))
    }

    "not be called on a wrapped mapper (User, UserContestJdbc, Round, RoundUser, ContestJuryJdbc, VoteJdbc, ImageJdbc, CategoryJdbc), or a name for it, in app/ or test/ (they default to an auto session): its own writers take one" in {
      val sources = (SourceScan.files("app", ".scala") ++ SourceScan.files("test", ".scala"))
        .filterNot(_.path.endsWith("security/data/SessionDefaultsSpec.scala"))
      val calls = Mappers.flatMap { m =>
        SourceScan.hits(sources, inheritedWriter(m.name, aliasesIn(sources, aliasOf(m.name)), m.writers)).toSeq
          .map { case (f, lines) => s"${m.name} in $f:${lines.mkString(",")}" }
      }.sorted
      (calls must beEmpty).updateMessage(_ =>
        "Inherited CRUDMapper/JoinTable writers called (they default to an auto session; db practices §5.2): " +
          calls.mkString("; "))
    }

    "inside each wrapped mapper's file, be called only in a method that takes the caller's session" in {
      val found = Mappers.map { m =>
        m -> SourceScan.files("app/db/scalikejdbc", ".scala").filter(_.path.endsWith("/" + m.file.split('/').last))
      }
      val bare = found.flatMap { case (m, files) =>
        files.flatMap(bareWithoutSession(_, bareWriter(m.writers))).map(line => s"${m.file}:$line")
      }
      (found.forall(_._2.size == 1) must beTrue) and (bare must beEmpty).updateMessage(_ =>
        "An inherited writer is called outside a method taking (implicit session: DBSession), so an auto " +
          "session runs it: " + bare.mkString(", "))
    }
  }

  "a QuietSession (a session that logs nothing, for the statements that bind a password hash)" should {

    "be made only by the runner, in TxRunner.scala, and for specs' own sessions (secure-coding §13)" in {
      val made = SourceScan.hits(SourceScan.files("app", ".scala") ++ SourceScan.files("test", ".scala"),
        """\bnew\s+(?:[\w.]+\.)?QuietSession\b""".r)
      // and test/db/scalikejdbc/SpecSessions.scala: a spec's own (rollback) session, for its fixtures' hashes
      (made.keySet.map(_.replaceFirst("^.*?(app/|test/)", "$1")) ===
        Set("app/db/scalikejdbc/TxRunner.scala", "test/db/scalikejdbc/SpecSessions.scala"))
    }

    "be made from a spec's own session only by TestData (SpecSessions.asQuiet: its fixture hashes may be logged)" in {
      val called = SourceScan.hits(
        (SourceScan.files("app", ".scala") ++ SourceScan.files("test", ".scala"))
          .filterNot(_.path.endsWith("security/data/SessionDefaultsSpec.scala")),
        """\basQuiet\s*\(""".r)
      // its definition, and TestData.createAccountIn
      called.keySet.map(_.replaceFirst("^.*?(app/|test/)", "$1")) ===
        Set("test/db/scalikejdbc/SpecSessions.scala", "test/testkit/TestData.scala")
    }
  }
}

object SessionDefaultsSpec {

  /** A file's (or a sample's) auto-session parameters and implicit providers. */
  private final case class Counts(parameters: Int, providers: Int)
}
