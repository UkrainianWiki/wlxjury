package controllers
package round.jurors

import controllers.round.jurors.RoundQuorumFixture.{
  Fixture,
  FormLink,
  body,
  changeCount,
  distribution,
  form,
  get,
  old,
  page,
  post,
  rebalanceJobs,
  setUp
}
import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import scalikejdbc._
import testkit.FixtureRows
import testkit.ReadOnlyFixtureSpec
import testkit.TestData.member

import scala.jdk.CollectionConverters._

/** Changing a round's jurors per file ([[RoundQuorumController]]), read: the preview on "Jurors and voting" for the
  * round's contest's admins and root and its texts, the refusals of the page, the old address and the POST, the
  * statistics' line and File rules without the number's select, for the accounts of [[RoundQuorumAuthorizationSpec]]'s
  * contests, and an admin of two contests. Its examples only read (a refused POST writes nothing): the contests are
  * built once ([[testkit.ReadOnlyFixtureSpec]]); those that change the round or add an account stay in
  * [[RoundQuorumAuthorizationSpec]].
  */
class RoundQuorumAuthorizationReadSpec extends ReadOnlyFixtureSpec[Fixture] {

  /** [[RoundQuorumFixture.setUp]]'s contests, and an admin of this year's contest and the other (`two-admin`), never
    * a juror of the round.
    */
  override protected def buildFixture(app: Application): Fixture = {
    val f = setUp()
    val two = member(f.cast.email("two-admin"), "admin", f.now)
    UserContestJdbc.createMembership(two.getId, f.other, User.ADMIN_ROLE)
    f
  }
  override protected def fixtureRows(f: Fixture): FixtureRows.Roots =
    FixtureRows.Roots(contests = Set(f.now, f.old, f.other), emails = Set(f.cast.email("root")))

  "the jurors per file page [A-38]" should {

    "show its admin and root the figures and the confirm; send an organizer from the old address to the page's refusal; write nothing" in {
      readApp { app =>
        val f = fixture
        val r = f.round.getId
        val (jobs, changes) = (rebalanceJobs(f), changeCount(f))
        val admin = get(app, f, Some(f.cast.email("admin")), page(r, Some(1)))
        val organizerOld = get(app, f, Some(f.cast.email("organizer")), old(r, Some(1)))
        val organizer = get(app, f, Some(f.cast.email("organizer")), page(r, Some(1)))
        val root = get(app, f, Some(f.cast.email("root")), page(r, Some(3)), contest = Some(f.now))
        val form = get(app, f, Some(f.cast.email("admin")), page(r))
        (status(admin) === OK) and (contentAsString(admin) must contain("round-quorum-figures")) and
          (contentAsString(admin) must contain("round-quorum-form")) and
          (status(organizerOld) === SEE_OTHER) and
          (redirectLocation(organizerOld) must beSome(page(r, Some(1)) + "#round-jurors-per-file")) and
          (status(organizer) === FORBIDDEN) and
          (status(root) === OK) and (contentAsString(root) must contain("round-quorum-form")) and
          (status(form) === OK) and (contentAsString(form) must contain("round-quorum-choose")) and
          (contentAsString(form) must not(contain("round-quorum-figures"))) and
          (rebalanceJobs(f) === jobs) and (changeCount(f) === changes) and (distribution(r) === 2)
      }
    }

    "be refused to a juror, an inactive member and another contest's admin, also for another contest's round; 404 for none (the page and the old address)" in {
      readApp { app =>
        val f = fixture
        val r = f.round.getId
        Seq((r: Long, to: Option[Int]) => page(r, to), (r: Long, to: Option[Int]) => old(r, to)).map { at =>
          val refused = Seq(f.cast.email("juror1"), f.cast.email("inactive"), f.cast.email("other-admin"))
            .map(e => e -> status(get(app, f, Some(e), at(r, Some(1)))))
          // another contest's round under one's own contest
          val otherRound = status(get(app, f, Some(f.cast.email("admin")), at(f.otherRound.getId, Some(1))))
          val signedOut = get(app, f, None, at(r, None))
          // 99999: a round id the database never assigns (generated ids start at 1,000,000, testing practices §2.1a)
          (refused.filterNot(_._2 == FORBIDDEN) must beEmpty) and (otherRound === FORBIDDEN) and
            (status(get(app, f, Some(f.cast.email("admin")), at(99999L, None))) === NOT_FOUND) and
            (status(signedOut) === SEE_OTHER) and (redirectLocation(signedOut).exists(_.startsWith("/auth")) must beTrue)
        }.reduce(_ and _)
      }
    }
  }

  "the jurors per file page's texts" should {

    "say first what the change does, then one table of jurors per file, with no second table (2026-12-02)" in {
      readApp { app =>
        val f = fixture
        val r = f.round.getId
        // 4 files, 3 jurors, 2 per file, nothing rated
        val lowerHtml = contentAsString(get(app, f, Some(f.cast.email("admin")), page(r, Some(1))))
        val lower = Jsoup.parse(lowerHtml)
        val raise = Jsoup.parse(contentAsString(get(app, f, Some(f.cast.email("admin")), page(r, Some(3)))))
        val all = Jsoup.parse(contentAsString(get(app, f, Some(f.cast.email("admin")), page(r, Some(0)))))
        def summary(d: Document) = d.select("#round-quorum-summary > li").asScala.map(_.id).toSeq
        val (summaryAt, tableAt) =
          (lowerHtml.indexOf("id=\"round-quorum-summary\""), lowerHtml.indexOf("id=\"round-quorum-files\""))
        (lower.getElementById("round-quorum-now").text ===
          "The round has 3 jurors; 3 of them can get files now (active in the round and in the contest's jury). Each file now goes to 2 jurors.") and
          (summary(lower) === Seq("added", "removed", "votes", "at").map("round-quorum-summary-" + _)) and
          (lower.getElementById("round-quorum-summary-removed").text ===
            "4 unrated tasks are removed, from jurors who have not voted on those files.") and
          (lower.getElementById("round-quorum-summary-at").text === "After the change, 4 files have 1 juror.") and
          (summaryAt must be_>(0)) and (tableAt must be_>(summaryAt)) and
          (lower.select("#round-quorum-files thead th").asScala.map(_.text).toSeq === Seq("Jurors per file", "Files now",
            "Files after")) and
          (lower.select("#round-quorum-files tbody tr").asScala.map(_.attr("data-jurors")).toSeq === Seq("1", "2")) and
          (lower.getElementById("round-quorum-files-caption").text must contain(
            "those who voted on it and those with an unrated task")) and
          (lower.select("#round-quorum-above-table, #round-quorum-above").size === 0) and
          (raise.getElementById("round-quorum-summary-added").text must startWith("4 tasks are added")) and
          (raise.getElementById("round-quorum-summary-at").text === "After the change, 4 files have 3 jurors.") and
          (summary(all).last === "round-quorum-summary-all")
      }
    }
  }

  "the jurors per file POST [A-38]" should {

    "be refused to an organizer, a juror, another contest's admin, an inactive member and signed out, nothing queued" in {
      readApp { app =>
        val f = fixture
        val r = f.round.getId
        val b = body(f.round, 1)
        val refused =
          Seq(f.cast.email("organizer"), f.cast.email("juror1"), f.cast.email("other-admin"), f.cast.email("inactive"))
            .map(e => e -> status(post(app, f, Some(e), r, b)))
        val otherRound = status(post(app, f, Some(f.cast.email("admin")), f.otherRound.getId, body(f.otherRound, 1)))
        val signedOut = post(app, f, None, r, b)
        (refused.filterNot(_._2 == FORBIDDEN) must beEmpty) and (otherRound === FORBIDDEN) and
          (status(signedOut) === SEE_OTHER) and (rebalanceJobs(f) === 0L) and (distribution(r) === 2)
      }
    }
  }

  "the round statistics' jurors per file line [A-38]" should {

    "show the number as text to the round's admin and organizer, with no Change… (it is on Jurors and voting); a juror nothing" in {
      readApp { app =>
        val f = fixture
        val r = f.round.getId
        val admin = contentAsString(get(app, f, Some(f.cast.email("admin")), s"/roundstat/$r"))
        val organizer = contentAsString(get(app, f, Some(f.cast.email("organizer")), s"/roundstat/$r"))
        val juror = contentAsString(get(app, f, Some(f.cast.email("juror1")), s"/roundstat/$r"))
        (admin must contain("round-quorum-line")) and (organizer must contain("round-quorum-line")) and
          (juror must not(contain("round-quorum-line"))) and
          Seq(admin, organizer, juror).map(b =>
            (b must not(contain("round-quorum-link"))) and
              (b must not(contain("round-quorum-own-juror"))) and (b must not(
                contain("data-help-topic=\"jurors-per-file\""))) and
              (b must not(contain("#round-jurors-per-file")))).reduce(_ and _)
      }
    }
  }

  "the jurors per file, not on File rules since design D's step 5 (question B3) [A-38]" should {

    "show the number as text on Statistics, never a disabled select with a note pointing elsewhere (2026-12-03)" in {
      readApp { app =>
        val f = fixture
        val r = f.round.getId
        val doc = Jsoup.parse(contentAsString(get(app, f, Some(f.cast.email("admin")), form(r, f.now))))
        val stat = Jsoup.parse(contentAsString(get(app, f, Some(f.cast.email("admin")), s"/roundstat/$r")))
        (doc.select("select[name=distribution], #distribution_field").size === 0) and
          (stat.select("#round-quorum-line").attr("data-distribution") === f.round.distribution.toString) and
          (doc.text must not(contain("this number changes on its own page")))
      }
    }

    "read the viewer in the round's own contest: an admin of two contests, the session in the other, gets the page's form, no juror reason" in {
      readApp { app =>
        val f = fixture
        val r = f.round.getId
        // two-admin, an admin of both contests: the fixture's
        val formPage = get(app, f, Some(f.cast.email("two-admin")), form(r, f.now), contest = Some(f.other))
        val stats = get(app, f, Some(f.cast.email("two-admin")), s"/roundstat/$r", contest = Some(f.other))
        val jurors = get(app, f, Some(f.cast.email("two-admin")), s"/admin/rounds/$r/jurors", contest = Some(f.other))
        // "Jurors and voting" (where the round form's panel's table went): no false reason, whatever the session's
        // contest
        (status(formPage) === OK) and (contentAsString(formPage) must not(contain(FormLink))) and
          (contentAsString(formPage) must not(contain("You are a juror of this round"))) and
          // the statistics: the number as text, the change on Jurors and voting
          (status(stats) === OK) and (contentAsString(stats) must contain("round-quorum-line")) and
          (contentAsString(stats) must not(contain("round-quorum-link"))) and
          (contentAsString(stats) must not(contain("round-quorum-own-juror"))) and
          (status(jurors) === OK) and (contentAsString(jurors) must contain("round-quorum-choose")) and
          (contentAsString(jurors) must not(contain("round-quorum-locked")))
      }
    }

    "give an organizer no form (its File rules is Round info's content since design D's step 5); refuse a juror, another contest's admin, an inactive member and signed out" in {
      readApp { app =>
        val f = fixture
        val r = f.round.getId
        val refused =
          Seq(f.cast.email("organizer"), f.cast.email("juror1"), f.cast.email("other-admin"), f.cast.email("inactive"))
            .map(e => e -> get(app, f, Some(e), form(r, f.now)))
        val signedOut = get(app, f, None, form(r, f.now))
        // an organizer's File rules is Round info's content since design D's step 5: it opens, with no form and no link
        (refused.filter(x => status(x._2) == OK).map(_._1) === Seq(f.cast.email("organizer"))) and
          (refused.filter(x => contentAsString(x._2).contains(FormLink)) must beEmpty) and
          (contentAsString(refused.head._2) must not(contain("id=\"round-form\""))) and
          (status(signedOut) === SEE_OTHER) and (redirectLocation(signedOut).exists(_.startsWith("/auth")) must beTrue)
      }
    }
  }
}
