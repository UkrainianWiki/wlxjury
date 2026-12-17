package controllers
package round.jurors

import db.scalikejdbc._
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.TestRoundServices
import services.distribution.{RoundQuorum, RoundRebalanceHandler, RoundRebalanceService}
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.SignIn._
import testkit.TestData.member
import testkit.{AppDbSpec, AuthzCast}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Changing a round's jurors per file ([[RoundQuorumController]], R5, docs/plans/2026-11-30-round-quorum.md §5)
  * through the router (jobs run inline): the preview in place on "Jurors and voting" (`?perFile=`, part 2 of
  * docs/plans/2026-12-04-jurors-and-voting.md) for the round's contest's admins and root, the old preview's address
  * sending there (an organizer, let through by it, then refused by the page: the plan's question 1); the POST for its
  * admins and root, with the CSRF token, landing on the page. Refused: a juror (403), an organizer's POST (403),
  * another contest's admin and another contest's round under one's own contest (403), a series admin below their
  * start year (403), an inactive membership (403), signed out (sign-in), a missing round (404); the GETs write
  * nothing; a retired contest, a finished round and a stale page are refused or shown again, nothing queued. The
  * round form's "Change…" (F33 of the round-editing workflow review), and in its place for an admin who is a juror of
  * the round the reason (F26); such an admin's old address sends to the page's reason, their POST is 404.
  */
class RoundQuorumAuthorizationSpec extends AppDbSpec {

  private implicit val autoSession: DBSession = AutoSession

  private val thisYear = java.time.Year.now().getValue

  /** @param now   the contest of this year, in a series: three jurors, a round of 2 jurors per file
    * @param old   the series' 2019 contest: a round of one juror
    * @param other another contest with its admin and a round
    */
  private final case class Fixture(now: Long, old: Long, other: Long, round: Round, oldRound: Round, otherRound: Round,
      cast: AuthzCast)

  private def setUp(): Fixture = {
    val root = User.create(User("Root", "root@example.com", None, Set(User.ROOT_ROLE), isRoot = true))
    val seriesId = services.series.ContestSeries.createSeriesTx("Nepal", Some("wlm"), Some("Nepal"), None, root.getId)
      .toOption.get
    val Seq(old, now) = Seq(2019, thisYear).map { y =>
      val c = ContestJuryJdbc.create(None, "Wiki Loves Monuments", y, "Nepal")
      services.series.ContestSeries.setSeries(c.getId, Some(seriesId), root.getId, None)
      val category = TestDb.setSource(c.getId, Some(s"Images from ${c.name} $y"))
      val imgs = (1L to 4L).map(i =>
        Image(c.getId * 100 + i, s"File:C${c.getId}-$i.jpg", None, None, 3000, 2000, Some(s"12-345-$i")))
      imageDao.batchInsert(imgs)
      CategoryLinkJdbc.addToCategory(category, imgs)
      c.getId
    }
    val other = createContests(20).head.getId
    val cast = AuthzCast(now, other, jurors = (1 to 3).map(i => s"juror$i"), inactive = AuthzCast.Inactive.NoRole(),
      others = Seq("admin", "jury"), root = false)
    val members = cast.create()
    val (jurors, otherJuror) = (members.jurors, members.otherJuror.get)
    val oldJuror = member("old-juror@example.com", "jury", old)
    val sa = member("series@example.com", "organizer", now)
    services.series.SeriesAdmins.grant(root, seriesId, sa.getId, None, None) must beRight
    UserContestJdbc.delete(sa.getId, now)
    val service = TestRoundServices.roundService()
    val round =
      service.createNewRound(Round(None, 0, Some("Open"), now, distribution = 2, active = true), jurors.map(_.getId))
    val oldRound = service.createNewRound(Round(None, 0, Some("Old"), old, active = true), Seq(oldJuror.getId))
    val otherRound = service.createNewRound(Round(None, 0, Some("Other"), other, active = true), Seq(otherJuror.getId))
    Fixture(now, old, other, Round.findById(round.getId).get, oldRound, otherRound, cast)
  }

  /** The contest given, else the series' old contest for its juror (`old-`); the cast's for everyone else. */
  private def contestOf(f: Fixture, email: Option[String], contest: Option[Long]): Option[Long] =
    contest.orElse(Option.when(email.exists(_.startsWith("old-")))(f.old))

  private def get(app: Application, f: Fixture, email: Option[String], path: String, contest: Option[Long] = None)
      : Future[Result] =
    route(app, FakeRequest(GET, path).signedInTo(f.cast, email, contestOf(f, email, contest)).withCSRFToken).get

  private def post(app: Application, f: Fixture, email: Option[String], r: Long, body: Seq[(String, String)],
      contest: Option[Long] = None, query: String = ""): Future[Result] = {
    val req = FakeRequest(POST, s"/admin/rounds/$r/quorum$query").withFormUrlEncodedBody(body: _*)
    route(app, req.signedInTo(f.cast, email, contestOf(f, email, contest)).withCSRFToken).get
  }

  /** "Jurors and voting" with the preview of `to`; the old preview's address. */
  private def page(r: Long, to: Option[Int] = None) = s"/admin/rounds/$r/jurors" + to.fold("")(n => s"?perFile=$n")
  private def old(r: Long, to: Option[Int] = None) = s"/admin/rounds/$r/quorum" + to.fold("")(n => s"?to=$n")

  /** The form's fields as the page shows them, for N `to`. */
  private def body(round: Round, to: Int): Seq[(String, String)] = {
    val fresh = Round.findById(round.getId).get
    Seq("from" -> fresh.distribution.toString, "to" -> to.toString,
      "jury" -> RoundRebalanceService.signature(RoundRebalanceService.juryOf(fresh).jurors),
      "outcome" -> RoundQuorum.preview(fresh, Some(to)).plan.fold("-")(_.outcome))
  }

  private def rebalanceJobs(): Long =
    sql"SELECT COUNT(*) FROM job WHERE kind = ${RoundRebalanceHandler.Kind}".map(_.long(1)).single().getOrElse(0L)

  private def changeCount: Long = sql"SELECT COUNT(*) FROM contest_change".map(_.long(1)).single().getOrElse(0L)

  private def distribution(r: Long): Int = Round.findById(r).get.distribution

  /** The round form's "Change…" link, as rendered (its id attribute). */
  private val FormLink = "id=\"round-quorum-form-link\""

  "the jurors per file page [A-38]" should {

    "show its admin and root the figures and the confirm; send an organizer from the old address to the page's refusal; write nothing" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val (jobs, changes) = (rebalanceJobs(), changeCount)
        val admin = get(app, f, Some("admin@example.com"), page(r, Some(1)))
        val organizerOld = get(app, f, Some("organizer@example.com"), old(r, Some(1)))
        val organizer = get(app, f, Some("organizer@example.com"), page(r, Some(1)))
        val root = get(app, f, Some("root@example.com"), page(r, Some(3)), contest = Some(f.now))
        val form = get(app, f, Some("admin@example.com"), page(r))
        (status(admin) === OK) and (contentAsString(admin) must contain("round-quorum-figures")) and
          (contentAsString(admin) must contain("round-quorum-form")) and
          (status(organizerOld) === SEE_OTHER) and
          (redirectLocation(organizerOld) must beSome(page(r, Some(1)) + "#round-jurors-per-file")) and
          (status(organizer) === FORBIDDEN) and
          (status(root) === OK) and (contentAsString(root) must contain("round-quorum-form")) and
          (status(form) === OK) and (contentAsString(form) must contain("round-quorum-choose")) and
          (contentAsString(form) must not(contain("round-quorum-figures"))) and
          (rebalanceJobs() === jobs) and (changeCount === changes) and (distribution(r) === 2)
      }
    }

    "be refused to a juror, an inactive member and another contest's admin, also for another contest's round; 404 for none (the page and the old address)" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        Seq((r: Long, to: Option[Int]) => page(r, to), (r: Long, to: Option[Int]) => old(r, to)).map { at =>
          val refused = Seq("juror1@example.com", "inactive@example.com", "other-admin@example.com")
            .map(e => e -> status(get(app, f, Some(e), at(r, Some(1)))))
          // another contest's round under one's own contest
          val otherRound = status(get(app, f, Some("admin@example.com"), at(f.otherRound.getId, Some(1))))
          val signedOut = get(app, f, None, at(r, None))
          (refused.filterNot(_._2 == FORBIDDEN) must beEmpty) and (otherRound === FORBIDDEN) and
            (status(get(app, f, Some("admin@example.com"), at(99999L, None))) === NOT_FOUND) and
            (status(signedOut) === SEE_OTHER) and (redirectLocation(signedOut).exists(_.startsWith("/auth")) must beTrue)
        }.reduce(_ and _)
      }
    }
  }

  "the jurors per file page's texts" should {

    "say first what the change does, then one table of jurors per file, with no second table (2026-12-02)" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        // 4 files, 3 jurors, 2 per file, nothing rated
        val lowerHtml = contentAsString(get(app, f, Some("admin@example.com"), page(r, Some(1))))
        val lower = Jsoup.parse(lowerHtml)
        val raise = Jsoup.parse(contentAsString(get(app, f, Some("admin@example.com"), page(r, Some(3)))))
        val all = Jsoup.parse(contentAsString(get(app, f, Some("admin@example.com"), page(r, Some(0)))))
        def summary(d: org.jsoup.nodes.Document) = d.select("#round-quorum-summary > li").asScala.map(_.id).toSeq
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

    "word the number, the stale hint and paused jurors' tasks, the Reassign hint only on a running round (F35–F37)" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        // juror3 paused: their open tasks stay theirs
        sql"UPDATE round_user SET active = FALSE WHERE round_id = $r AND user_id = (SELECT id FROM users WHERE email = 'juror3@example.com')"
          .update()
        val all = contentAsString(get(app, f, Some("admin@example.com"), page(r, Some(0))))
        val one = contentAsString(get(app, f, Some("admin@example.com"), page(r, Some(1))))
        require(Round.setActiveGuarded(r, active = false))
        val stopped = contentAsString(get(app, f, Some("admin@example.com"), page(r, Some(1))))
        (all must contain("Give each file to all jurors")) and (all must not(contain("Every file to all jurors"))) and
          (one must contain("Change to 1 juror per file")) and (one must contain("The number changed: click")) and
          (one must not(contain("The ticks changed"))) and
          (one must contain("round-quorum-departed")) and (one must contain("round-quorum-departed-reassign")) and
          (stopped must contain("round-quorum-departed")) and (stopped must not(contain("round-quorum-departed-reassign")))
      }
    }
  }

  "the jurors per file POST [A-38]" should {

    "queue the change for the round's admin: done inline, the round's N saved, its change logged" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val result = post(app, f, Some("admin@example.com"), r, body(f.round, 1))
        // back to the page's jurors per file
        (status(result) === SEE_OTHER) and (distribution(r) === 1) and (rebalanceJobs() === 1L) and
          (redirectLocation(result) must beSome(page(r) + "#round-jurors-per-file")) and (flash(result).get(
            "success") must beSome) and
          (sql"SELECT COUNT(*) FROM vote WHERE round_id = $r".map(_.long(1)).single() must beSome(4L)) and
          (sql"""SELECT COUNT(*) FROM contest_change WHERE JSON_UNQUOTE(JSON_EXTRACT(detail, '$$.path')) = 'quorum'"""
            .map(_.long(1)).single() must beSome(1L))
      }
    }

    "land on the page whatever origin is posted, keeping the filter; the preview's forms keep the filter, the confirm's `from` the N shown" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val opened = Jsoup.parse(
          contentAsString(get(app, f, Some("admin@example.com"), page(r, Some(1)) + "&from=form&status=active")))
        val result = post(app, f, Some("admin@example.com"), r, body(f.round, 1), query = "?from=form&status=active")
        (opened.getElementById("round-quorum-form").attr("action") === s"/admin/rounds/$r/quorum?status=active") and
          (opened.select("#round-quorum-form input[name=from]").attr("value") === "2") and
          (opened.select("#round-quorum-choose input[type=hidden]").asScala.map(i =>
            i.attr("name") -> i.attr("value")).toSet ===
            Set("status" -> "active")) and
          (opened.getElementById("round-quorum-cancel").attr("href") === page(
            r) + "?status=active#round-jurors-per-file") and
          (redirectLocation(result) must beSome(page(r) + "?status=active#round-jurors-per-file")) and
          (flash(result).get("success") must beSome)
      }
    }

    "be refused to an organizer, a juror, another contest's admin, an inactive member and signed out, nothing queued" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val b = body(f.round, 1)
        val refused =
          Seq("organizer@example.com", "juror1@example.com", "other-admin@example.com", "inactive@example.com")
            .map(e => e -> status(post(app, f, Some(e), r, b)))
        val otherRound = status(post(app, f, Some("admin@example.com"), f.otherRound.getId, body(f.otherRound, 1)))
        val signedOut = post(app, f, None, r, b)
        (refused.filterNot(_._2 == FORBIDDEN) must beEmpty) and (otherRound === FORBIDDEN) and
          (status(signedOut) === SEE_OTHER) and (rebalanceJobs() === 0L) and (distribution(r) === 2)
      }
    }

    "let a series admin change it from their start year on, and not below it (the page is for those who administer the round)" in {
      testDbApp { app =>
        val f = setUp()
        val oldPage = get(app, f, Some("series@example.com"), page(f.oldRound.getId, Some(1)), contest = Some(f.old))
        val oldPost =
          post(app, f, Some("series@example.com"), f.oldRound.getId, body(f.oldRound, 1), contest = Some(f.old))
        val nowPost = post(app, f, Some("series@example.com"), f.round.getId, body(f.round, 1), contest = Some(f.now))
        (status(oldPage) === FORBIDDEN) and
          (status(oldPost) === FORBIDDEN) and (distribution(f.oldRound.getId) === f.oldRound.distribution) and
          (status(nowPost) === SEE_OTHER) and (distribution(f.round.getId) === 1)
      }
    }

    "show the page again with the round's current N when it changed since the page (review of #261)" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val shownAt2 = body(f.round, 1)
        sql"UPDATE round SET distribution = 3 WHERE id = $r".update()
        val result = post(app, f, Some("admin@example.com"), r, shownAt2)
        val page = contentAsString(result)
        (status(result) === CONFLICT) and (page must contain("name=\"from\" value=\"3\"")) and
          (page must contain("data-distribution=\"3\"")) and (rebalanceJobs() === 0L) and (distribution(r) === 3)
      }
    }

    "show the page again for stale figures, and refuse a retired contest's or a finished round, nothing queued" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        // each answered before the next change of the round or its contest
        val stale = post(app, f, Some("admin@example.com"), r,
          body(f.round, 1).map {
            case ("outcome", _) => "outcome" -> "9:9:9:9:9"
            case other          => other
          })
        val (staleStatus, stalePage) = (status(stale), contentAsString(stale))
        sql"UPDATE contest_jury SET retired_at = NOW() WHERE id = ${f.now}".update()
        val retired = status(post(app, f, Some("admin@example.com"), r, body(f.round, 1)))
        sql"UPDATE contest_jury SET retired_at = NULL WHERE id = ${f.now}".update()
        DB.localTx { implicit autoSession => Round.setStatus(r, Round.Status.Finalized) }
        val finished = post(app, f, Some("admin@example.com"), r, body(f.round, 1))
        (staleStatus === CONFLICT) and (stalePage must contain("round-quorum-notice")) and
          (retired must beOneOf(CONFLICT, FORBIDDEN)) and (status(finished) === CONFLICT) and
          (contentAsString(finished) must contain("round-quorum-refused")) and
          (rebalanceJobs() === 0L) and (distribution(r) === 2)
      }
    }

    "need the CSRF token" in {
      withCsrfApp { app =>
        val f = setUp()
        val r = f.round.getId
        val sessionToken = token(app)
        def send(fields: (String, String)*) =
          route(app,
            FakeRequest(POST, old(r))
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> "admin@example.com", Secured.CurrentContestId -> f.now.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(fields: _*))
            .get
        val b = body(f.round, 1)
        (status(send(b: _*)) === FORBIDDEN) and (status(send(b :+ ("csrfToken" -> "forged"): _*)) === FORBIDDEN) and
          (rebalanceJobs() === 0L) and
          (status(send(b :+ ("csrfToken" -> sessionToken): _*)) === SEE_OTHER) and (distribution(r) === 1)
      }
    }
  }

  "a viewer who is a juror of the open round [A-38]" should {

    "be sent by the old address to the page, get the preview and the change as an admin who isn't a juror (the maintainer, 2026-12-10; was its reason and a 404), its 403 as an organizer, and no link" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val juring = Seq("admin-juror@example.com" -> "admin", "organizer-juror@example.com" -> "organizer").map {
          case (e, role) =>
            val u = member(e, role, f.now)
            sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES ($r, ${u.getId}, 'jury', TRUE)".update()
            e
        }
        val b = body(f.round, 1)
        val seen = juring.map { e =>
          val sent = get(app, f, Some(e), old(r, Some(1)))
          val shown = get(app, f, Some(e), page(r, Some(1)))
          // the preview and its form, as for the admin (was round.own.votes.changes in the place of "Change…")
          (status(sent), redirectLocation(sent).contains(page(r, Some(1)) + "#round-jurors-per-file"), status(shown),
            Option.when(status(shown) == OK)(Jsoup.parse(contentAsString(shown))).exists(d =>
              d.select("#round-jurors-per-file #round-quorum-locked").isEmpty &&
                d.select("#round-quorum-figures, #round-quorum-form").size == 2),
            status(post(app, f, Some(e), r, b)),
            contentAsString(get(app, f, Some(e), s"/roundstat/$r")).contains("round-quorum-link"))
        }
        (seen === Seq((SEE_OTHER, true, OK, true, SEE_OTHER, false),
          (SEE_OTHER, true, FORBIDDEN, false, FORBIDDEN, false))) and
          (rebalanceJobs() === 1L) and
          (distribution(r) === 1)
      }
    }

    "be answered a quorum job's poll, Cancel and Retry as an admin who isn't a juror (the maintainer, 2026-12-10)" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        status(post(app, f, Some("admin@example.com"), r, body(f.round, 1))) must_=== SEE_OTHER
        val job = sql"SELECT id FROM job WHERE kind = ${RoundRebalanceHandler.Kind}".map(_.long(1)).single().get
        val u = member("admin-juror@example.com", "admin", f.now)
        sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES ($r, ${u.getId}, 'jury', TRUE)".update()
        def jobPost(action: String) =
          route(app,
            FakeRequest(POST, s"/admin/jobs/$job/$action").withSession(Secured.UserName -> "admin-juror@example.com",
              Secured.CurrentContestId -> f.now.toString).withCSRFToken)
            .get
        (status(get(app, f, Some("admin-juror@example.com"), s"/admin/jobs/$job")) === OK) and
          (status(jobPost("cancel")) === SEE_OTHER) and (status(jobPost("retry")) === SEE_OTHER) and
          (status(get(app, f, Some("admin@example.com"), s"/admin/jobs/$job")) === OK)
      }
    }
  }

  "the round statistics' jurors per file line [A-38]" should {

    "show the number as text to the round's admin and organizer, with no Change… (it is on Jurors and voting); a juror nothing" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val admin = contentAsString(get(app, f, Some("admin@example.com"), s"/roundstat/$r"))
        val organizer = contentAsString(get(app, f, Some("organizer@example.com"), s"/roundstat/$r"))
        val juror = contentAsString(get(app, f, Some("juror1@example.com"), s"/roundstat/$r"))
        (admin must contain("round-quorum-line")) and (organizer must contain("round-quorum-line")) and
          (juror must not(contain("round-quorum-line"))) and
          Seq(admin, organizer, juror).map(b =>
            (b must not(contain("round-quorum-link"))) and
              (b must not(contain("round-quorum-own-juror"))) and (b must not(
                contain("data-help-topic=\"jurors-per-file\""))) and
              (b must not(contain("#round-jurors-per-file")))).reduce(_ and _)
      }
    }

    "give an admin who is a juror of the round the change on Jurors and voting as to any admin (the maintainer, 2026-12-10; was F26's reason), and the statistics' number as to anyone" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        Seq("admin-juror@example.com" -> "admin", "organizer-juror@example.com" -> "organizer").foreach {
          case (e, role) =>
            val u = member(e, role, f.now)
            sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES ($r, ${u.getId}, 'jury', TRUE)".update()
        }
        val adminJuror = contentAsString(get(app, f, Some("admin-juror@example.com"), s"/roundstat/$r"))
        val organizerJuror = contentAsString(get(app, f, Some("organizer-juror@example.com"), s"/roundstat/$r"))
        val adminJurorPage = contentAsString(get(app, f, Some("admin-juror@example.com"), s"/admin/rounds/$r/jurors"))
        (adminJurorPage must not(contain("round-quorum-locked"))) and (adminJurorPage must contain(
          "round-quorum-choose")) and
          Seq(adminJuror, organizerJuror).map(b =>
            (b must contain("round-quorum-line")) and
              (b must not(contain("round-quorum-own-juror"))) and (b must not(contain("round-quorum-link")))).reduce(
            _ and _)
      }
    }
  }

  "the jurors per file, not on File rules since design D's step 5 (question B3) [A-38]" should {

    def form(r: Long, contest: Long) = s"/admin/rounds/$r/rules"

    "be on no File rules, for the round's admin, root or an admin juror; the change on Jurors and voting for the admin and the admin juror (F33; 2026-12-10)" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val u = member("admin-juror@example.com", "admin", f.now)
        sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES ($r, ${u.getId}, 'jury', TRUE)".update()
        val admin = get(app, f, Some("admin@example.com"), form(r, f.now))
        val root = get(app, f, Some("root@example.com"), form(r, f.now), contest = Some(f.now))
        val adminJuror = get(app, f, Some("admin-juror@example.com"), form(r, f.now))
        val jurorsAdmin = contentAsString(get(app, f, Some("admin@example.com"), s"/admin/rounds/$r/jurors"))
        val jurorsAdminJuror = contentAsString(get(app, f, Some("admin-juror@example.com"), s"/admin/rounds/$r/jurors"))
        forall(Seq(admin, root, adminJuror)) { p =>
          (status(p) === OK) and (contentAsString(p) must not(contain(FormLink))) and
            (contentAsString(p) must not(contain("id=\"distribution_field\"")))
        } and
          (jurorsAdmin must contain("round-quorum-choose")) and
          (jurorsAdminJuror must not(contain("round-quorum-locked"))) and (jurorsAdminJuror must contain(
            "round-quorum-choose"))
      }
    }

    "show the number as text on Statistics, never a disabled select with a note pointing elsewhere (2026-12-03)" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val doc = org.jsoup.Jsoup.parse(contentAsString(get(app, f, Some("admin@example.com"), form(r, f.now))))
        val stat = org.jsoup.Jsoup.parse(contentAsString(get(app, f, Some("admin@example.com"), s"/roundstat/$r")))
        (doc.select("select[name=distribution], #distribution_field").size === 0) and
          (stat.select("#round-quorum-line").attr("data-distribution") === f.round.distribution.toString) and
          (doc.text must not(contain("this number changes on its own page")))
      }
    }

    "read the viewer in the round's own contest: an admin of two contests, the session in the other, gets the page's form, no juror reason" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val two = member("two-admin@example.com", "admin", f.now)
        UserContestJdbc.createMembership(two.getId, f.other, User.ADMIN_ROLE)
        val formPage = get(app, f, Some("two-admin@example.com"), form(r, f.now), contest = Some(f.other))
        val stats = get(app, f, Some("two-admin@example.com"), s"/roundstat/$r", contest = Some(f.other))
        val jurors = get(app, f, Some("two-admin@example.com"), s"/admin/rounds/$r/jurors", contest = Some(f.other))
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

    "read the viewer in the round's own contest: an admin of two contests who is a juror of the round, the session in the other, gets the preview and the change as any admin (the maintainer, 2026-12-10; was the reason and the POST's 404)" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val two = member("two-admin@example.com", "admin", f.now)
        UserContestJdbc.createMembership(two.getId, f.other, User.ADMIN_ROLE)
        sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES ($r, ${two.getId}, 'jury', TRUE)".update()
        val formPage = get(app, f, Some("two-admin@example.com"), form(r, f.now), contest = Some(f.other))
        val stats = get(app, f, Some("two-admin@example.com"), s"/roundstat/$r", contest = Some(f.other))
        val quorum = get(app, f, Some("two-admin@example.com"), old(r, Some(1)), contest = Some(f.other))
        val jurors = contentAsString(get(app, f, Some("two-admin@example.com"), page(r, Some(1)), contest = Some(f.other)))
        val posted = post(app, f, Some("two-admin@example.com"), r, body(f.round, 1), contest = Some(f.other))
        (status(formPage) === OK) and (contentAsString(formPage) must not(contain(FormLink))) and
          (contentAsString(formPage) must not(contain("You are a juror of this round"))) and
          (status(stats) === OK) and (contentAsString(stats) must contain("round-quorum-line")) and
          (contentAsString(stats) must not(contain("round-quorum-own-juror"))) and
          (contentAsString(stats) must not(contain("round-quorum-link"))) and
          (status(quorum) === SEE_OTHER) and (status(posted) === SEE_OTHER) and
          (jurors must not(contain("round-quorum-locked"))) and (jurors must contain("round-quorum-figures")) and
          (rebalanceJobs() === 1L) and
          // never switching the session's contest to the round's
          (session(posted).get(Secured.CurrentContestId) must not(beSome(f.now.toString)))
      }
    }

    "show no link on a finished round, only the locked text" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        DB.localTx { implicit autoSession => Round.setStatus(r, Round.Status.Finalized) }
        val finished = get(app, f, Some("admin@example.com"), form(r, f.now))
        (status(finished) === OK) and (contentAsString(finished) must not(contain(FormLink))) and
          (contentAsString(finished) must not(contain("You are a juror of this round")))
      }
    }

    "give an organizer no form (its File rules is Round info's content since design D's step 5); refuse a juror, another contest's admin, an inactive member and signed out" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val refused =
          Seq("organizer@example.com", "juror1@example.com", "other-admin@example.com", "inactive@example.com")
            .map(e => e -> get(app, f, Some(e), form(r, f.now)))
        val signedOut = get(app, f, None, form(r, f.now))
        // an organizer's File rules is Round info's content since design D's step 5: it opens, with no form and no link
        (refused.filter(x => status(x._2) == OK).map(_._1) === Seq("organizer@example.com")) and
          (refused.filter(x => contentAsString(x._2).contains(FormLink)) must beEmpty) and
          (contentAsString(refused.head._2) must not(contain("id=\"round-form\""))) and
          (status(signedOut) === SEE_OTHER) and (redirectLocation(signedOut).exists(_.startsWith("/auth")) must beTrue)
      }
    }
  }
}
