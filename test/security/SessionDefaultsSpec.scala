package security

import org.specs2.mutable.Specification

/** db practices §5.2 (the explicit-sessions plan, `docs/plans/2026-12-16-explicit-db-sessions.md`
  * §3.4): a `DBSession` parameter defaulting to an auto session (`AutoSession`, an object's
  * `autoSession`, `ReadOnlyAutoSession`, the named ones, qualified or not) borrows a connection of
  * its own for each call, outside the caller's transaction. New code takes
  * `(implicit session: DBSession)` without a default; the defaults left are counted per file in
  * [[Allowance]], which only shrinks: a file may not gain one, and a file that loses some has its
  * count lowered (or its entry removed) in the same change, so the ratchet holds.
  *
  * A text scan of `app/` (comments dropped): it counts parameters, not `implicit val`s, and does
  * not see a default written through an alias.
  */
class SessionDefaultsSpec extends Specification {

  /** Defaults left per file, from master `35815b4c`. Only shrinks: lower an entry when its file
    * loses a default, remove it at zero; never raise one or add a file.
    */
  private val Allowance: Map[String, Int] = Map(
    "app/controllers/RoundActionFacts.scala" -> 1,
    "app/controllers/RoundHeader.scala" -> 1,
    "app/controllers/RoundPhases.scala" -> 4,
    "app/controllers/UserController.scala" -> 1,
    "app/db/ImageRepo.scala" -> 1,
    "app/db/RoundRepo.scala" -> 2,
    "app/db/scalikejdbc/AccountChangeJdbc.scala" -> 5,
    "app/db/scalikejdbc/AccountJoinJdbc.scala" -> 16,
    "app/db/scalikejdbc/AccountJoinRequestJdbc.scala" -> 3,
    "app/db/scalikejdbc/AccountTokenJdbc.scala" -> 15,
    "app/db/scalikejdbc/ApiTokenJdbc.scala" -> 7,
    "app/db/scalikejdbc/AuthorStats.scala" -> 2,
    "app/db/scalikejdbc/CategoryJdbc.scala" -> 4,
    "app/db/scalikejdbc/CoiMembers.scala" -> 7,
    "app/db/scalikejdbc/ContestChangeJdbc.scala" -> 11,
    "app/db/scalikejdbc/ContestJuryJdbc.scala" -> 6,
    "app/db/scalikejdbc/CriterionJdbc.scala" -> 8,
    "app/db/scalikejdbc/FirstUploadJdbc.scala" -> 1,
    "app/db/scalikejdbc/ImageJdbc.scala" -> 26,
    "app/db/scalikejdbc/LegacyPasswordRetirementJdbc.scala" -> 3,
    "app/db/scalikejdbc/MonumentJdbc.scala" -> 4,
    "app/db/scalikejdbc/Round.scala" -> 26,
    "app/db/scalikejdbc/RoundConflicts.scala" -> 1,
    "app/db/scalikejdbc/RoundCounts.scala" -> 8,
    "app/db/scalikejdbc/RoundImageEventJdbc.scala" -> 2,
    "app/db/scalikejdbc/RoundImageInvariants.scala" -> 4,
    "app/db/scalikejdbc/RoundImageJdbc.scala" -> 20,
    "app/db/scalikejdbc/RoundStatLinks.scala" -> 2,
    "app/db/scalikejdbc/SeriesAdminJdbc.scala" -> 17,
    "app/db/scalikejdbc/SeriesJdbc.scala" -> 4,
    "app/db/scalikejdbc/SessionUpgradeWindowJdbc.scala" -> 1,
    "app/db/scalikejdbc/User.scala" -> 31,
    "app/db/scalikejdbc/UserContestJdbc.scala" -> 9,
    "app/db/scalikejdbc/UserIdentityJdbc.scala" -> 10,
    "app/db/scalikejdbc/VoteJdbc.scala" -> 6,
    "app/db/scalikejdbc/rewrite/ImageDbNew.scala" -> 16,
    "app/db/scalikejdbc/rewrite/RoundImageQuery.scala" -> 6,
    "app/org/intracer/wmua/Comment.scala" -> 10,
    "app/org/intracer/wmua/CriteriaRate.scala" -> 3,
    "app/org/intracer/wmua/CriteriaResults.scala" -> 1,
    "app/services/AccountChangeLog.scala" -> 1,
    "app/services/AccountJoin.scala" -> 3,
    "app/services/AccountNotices.scala" -> 1,
    "app/services/AccountRetirement.scala" -> 3,
    "app/services/AccountTokenService.scala" -> 2,
    "app/services/ApiTokenService.scala" -> 1,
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
    "app/services/jobs/Job.scala" -> 25,
    "app/services/oauth/IdentityLinker.scala" -> 1,
    "app/services/series/ContestReuse.scala" -> 1,
    "app/services/series/ContestSeries.scala" -> 5,
    "app/services/series/ReuseScanHandler.scala" -> 3,
    "app/services/series/SeriesAdmins.scala" -> 7
  )

  private val AutoDefault =
    """(?<!\bval\s)(?<!\bvar\s)\b\w+\s*:\s*(?:scalikejdbc\.)?DBSession\s*=\s*(?:[\w.]+\.)?""" +
      """(?:AutoSession|autoSession|ReadOnlyAutoSession|NamedAutoSession|ReadOnlyNamedAutoSession)\b"""

  private def count(text: String): Int = AutoDefault.r.findAllMatchIn(text).size

  private lazy val found: Map[String, Int] =
    SourceScan.files("app", ".scala")
      .map(s => s.path.replaceFirst("^.*?(app/)", "$1") -> count(s.text))
      .filter(_._2 > 0)
      .toMap

  "DBSession parameters defaulting to an auto session" should {

    "be counted by the scan (it is not vacuous)" in {
      val sample =
        """def a(id: Long)(implicit session: DBSession = AutoSession) = ???
          |def b(implicit s: DBSession = autoSession): Int = 1
          |def c()(implicit session: scalikejdbc.DBSession = scalikejdbc.AutoSession) = ???
          |def d(implicit session: DBSession =
          |  RoundUser.autoSession) = ???
          |def e(implicit session: DBSession = ReadOnlyAutoSession) = ???
          |def f(implicit session: DBSession = NamedAutoSession("other")) = ???
          |def g(implicit session: DBSession) = ???
          |def h(implicit session: DBSession = ctx.session) = ???
          |implicit val session: DBSession = AutoSession
          |""".stripMargin
      (count(sample) === 6) and (found.values.sum must be_>(0)) and
        (found.get("app/db/scalikejdbc/User.scala") must beSome(be_>(0)))
    }

    "not be added: no file has more than its allowance" in {
      val over = found.collect { case (file, n) if n > Allowance.getOrElse(file, 0) =>
        s"$file: $n (allowed ${Allowance.getOrElse(file, 0)})"
      }
      (over must beEmpty).updateMessage(_ =>
        "Defaults to AutoSession added (db practices §5.2: take (implicit session: DBSession) without a default, " +
          "and pass the caller's session): " + over.toSeq.sorted.mkString("; "))
    }

    "only shrink: an allowance above its file's count is lowered in the same change" in {
      val under = Allowance.collect { case (file, n) if found.getOrElse(file, 0) < n =>
        s"$file: ${found.getOrElse(file, 0)} (allowance $n)"
      }
      (under must beEmpty).updateMessage(_ =>
        "Defaults removed: lower these entries of SessionDefaultsSpec.Allowance to the count found " +
          "(remove an entry at 0) in this change, so they can't come back: " + under.toSeq.sorted.mkString("; "))
    }
  }
}
