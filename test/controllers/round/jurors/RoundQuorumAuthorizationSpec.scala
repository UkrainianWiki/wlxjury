package controllers
package round.jurors

import controllers.round.jurors.RoundQuorumFixture.{
  FormLink,
  body,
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
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.RoundRebalanceHandler
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.ScopedAppDbSpec
import testkit.TestData.member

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
  * the round the reason (F26); such an admin's old address sends to the page's reason, their POST is 404. The examples
  * that only read are [[RoundQuorumAuthorizationReadSpec]]'s; here those that write, or change the round or add an
  * account first.
  */
class RoundQuorumAuthorizationSpec extends ScopedAppDbSpec {

  "the jurors per file page's texts" should {

    "word the number, the stale hint and paused jurors' tasks, the Reassign hint only on a running round (F35–F37)" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        // juror3 paused: their open tasks stay theirs
        sql"UPDATE round_user SET active = FALSE WHERE round_id = $r AND user_id = (SELECT id FROM users WHERE email = ${f.cast.email("juror3")})"
          .update()
        val all = contentAsString(get(app, f, Some(f.cast.email("admin")), page(r, Some(0))))
        val one = contentAsString(get(app, f, Some(f.cast.email("admin")), page(r, Some(1))))
        require(Round.setActiveGuarded(r, active = false))
        val stopped = contentAsString(get(app, f, Some(f.cast.email("admin")), page(r, Some(1))))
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
        val result = post(app, f, Some(f.cast.email("admin")), r, body(f.round, 1))
        // back to the page's jurors per file
        (status(result) === SEE_OTHER) and (distribution(r) === 1) and (rebalanceJobs(f) === 1L) and
          (redirectLocation(result) must beSome(page(r) + "#round-jurors-per-file")) and
          (flash(result).get("success") must beSome) and
          (sql"SELECT COUNT(*) FROM vote WHERE round_id = $r".map(_.long(1)).single() must beSome(4L)) and
          (sql"""SELECT COUNT(*) FROM contest_change WHERE contest_id = ${f.now}
                  AND JSON_UNQUOTE(JSON_EXTRACT(detail, '$$.path')) = 'quorum'""".map(_.long(1)).single() must beSome(1L))
      }
    }

    "land on the page whatever origin is posted, keeping the filter; the preview's forms keep the filter, the confirm's `from` the N shown" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val opened = Jsoup.parse(
          contentAsString(get(app, f, Some(f.cast.email("admin")), page(r, Some(1)) + "&from=form&status=active")))
        val result = post(app, f, Some(f.cast.email("admin")), r, body(f.round, 1), query = "?from=form&status=active")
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

    "let a series admin change it from their start year on, and not below it (the page is for those who administer the round)" in {
      testDbApp { app =>
        val f = setUp()
        val oldPage = get(app, f, Some(f.cast.email("series")), page(f.oldRound.getId, Some(1)), contest = Some(f.old))
        val oldPost =
          post(app, f, Some(f.cast.email("series")), f.oldRound.getId, body(f.oldRound, 1), contest = Some(f.old))
        val nowPost = post(app, f, Some(f.cast.email("series")), f.round.getId, body(f.round, 1), contest = Some(f.now))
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
        val result = post(app, f, Some(f.cast.email("admin")), r, shownAt2)
        val page = contentAsString(result)
        (status(result) === CONFLICT) and (page must contain("name=\"from\" value=\"3\"")) and
          (page must contain("data-distribution=\"3\"")) and (rebalanceJobs(f) === 0L) and (distribution(r) === 3)
      }
    }

    "show the page again for stale figures, and refuse a retired contest's or a finished round, nothing queued" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        // each answered before the next change of the round or its contest
        val stale = post(app, f, Some(f.cast.email("admin")), r,
          body(f.round, 1).map {
            case ("outcome", _) => "outcome" -> "9:9:9:9:9"
            case other          => other
          })
        val (staleStatus, stalePage) = (status(stale), contentAsString(stale))
        sql"UPDATE contest_jury SET retired_at = NOW() WHERE id = ${f.now}".update()
        val retired = status(post(app, f, Some(f.cast.email("admin")), r, body(f.round, 1)))
        sql"UPDATE contest_jury SET retired_at = NULL WHERE id = ${f.now}".update()
        DB.localTx { implicit s => Round.setStatus(r, Round.Status.Finalized) }
        val finished = post(app, f, Some(f.cast.email("admin")), r, body(f.round, 1))
        (staleStatus === CONFLICT) and (stalePage must contain("round-quorum-notice")) and
          (retired must beOneOf(CONFLICT, FORBIDDEN)) and (status(finished) === CONFLICT) and
          (contentAsString(finished) must contain("round-quorum-refused")) and
          (rebalanceJobs(f) === 0L) and (distribution(r) === 2)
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
              .withSession(Secured.UserName -> f.cast.email("admin"), Secured.CurrentContestId -> f.now.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(fields: _*))
            .get
        val b = body(f.round, 1)
        (status(send(b: _*)) === FORBIDDEN) and (status(send(b :+ ("csrfToken" -> "forged"): _*)) === FORBIDDEN) and
          (rebalanceJobs(f) === 0L) and
          (status(send(b :+ ("csrfToken" -> sessionToken): _*)) === SEE_OTHER) and (distribution(r) === 1)
      }
    }
  }

  "a viewer who is a juror of the open round [A-38]" should {

    "be sent by the old address to the page, get the preview and the change as an admin who isn't a juror (the maintainer, 2026-12-10; was its reason and a 404), its 403 as an organizer, and no link" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val juring = Seq(f.cast.email("admin-juror") -> "admin", f.cast.email("organizer-juror") -> "organizer").map {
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
          (rebalanceJobs(f) === 1L) and
          (distribution(r) === 1)
      }
    }

    "be answered a quorum job's poll, Cancel and Retry as an admin who isn't a juror (the maintainer, 2026-12-10)" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        status(post(app, f, Some(f.cast.email("admin")), r, body(f.round, 1))) must_=== SEE_OTHER
        val job = sql"SELECT id FROM job WHERE kind = ${RoundRebalanceHandler.Kind} AND subject_id = $r"
          .map(_.long(1)).single().get
        val u = member(f.cast.email("admin-juror"), "admin", f.now)
        sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES ($r, ${u.getId}, 'jury', TRUE)".update()
        def jobPost(action: String) =
          route(app,
            FakeRequest(POST, s"/admin/jobs/$job/$action").withSession(Secured.UserName -> f.cast.email("admin-juror"),
              Secured.CurrentContestId -> f.now.toString).withCSRFToken)
            .get
        (status(get(app, f, Some(f.cast.email("admin-juror")), s"/admin/jobs/$job")) === OK) and
          (status(jobPost("cancel")) === SEE_OTHER) and (status(jobPost("retry")) === SEE_OTHER) and
          (status(get(app, f, Some(f.cast.email("admin")), s"/admin/jobs/$job")) === OK)
      }
    }
  }

  "the round statistics' jurors per file line [A-38]" should {

    "give an admin who is a juror of the round the change on Jurors and voting as to any admin (the maintainer, 2026-12-10; was F26's reason), and the statistics' number as to anyone" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        Seq(f.cast.email("admin-juror") -> "admin", f.cast.email("organizer-juror") -> "organizer").foreach {
          case (e, role) =>
            val u = member(e, role, f.now)
            sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES ($r, ${u.getId}, 'jury', TRUE)".update()
        }
        val adminJuror = contentAsString(get(app, f, Some(f.cast.email("admin-juror")), s"/roundstat/$r"))
        val organizerJuror = contentAsString(get(app, f, Some(f.cast.email("organizer-juror")), s"/roundstat/$r"))
        val adminJurorPage = contentAsString(get(app, f, Some(f.cast.email("admin-juror")), s"/admin/rounds/$r/jurors"))
        (adminJurorPage must not(contain("round-quorum-locked"))) and
          (adminJurorPage must contain("round-quorum-choose")) and
          Seq(adminJuror, organizerJuror).map(b =>
            (b must contain("round-quorum-line")) and
              (b must not(contain("round-quorum-own-juror"))) and (b must not(contain("round-quorum-link")))).reduce(
            _ and _)
      }
    }
  }

  "the jurors per file, not on File rules since design D's step 5 (question B3) [A-38]" should {

    "be on no File rules, for the round's admin, root or an admin juror; the change on Jurors and voting for the admin and the admin juror (F33; 2026-12-10)" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val u = member(f.cast.email("admin-juror"), "admin", f.now)
        sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES ($r, ${u.getId}, 'jury', TRUE)".update()
        val admin = get(app, f, Some(f.cast.email("admin")), form(r, f.now))
        val root = get(app, f, Some(f.cast.email("root")), form(r, f.now), contest = Some(f.now))
        val adminJuror = get(app, f, Some(f.cast.email("admin-juror")), form(r, f.now))
        val jurorsAdmin = contentAsString(get(app, f, Some(f.cast.email("admin")), s"/admin/rounds/$r/jurors"))
        val jurorsAdminJuror = contentAsString(get(app, f, Some(f.cast.email("admin-juror")), s"/admin/rounds/$r/jurors"))
        forall(Seq(admin, root, adminJuror)) { p =>
          (status(p) === OK) and (contentAsString(p) must not(contain(FormLink))) and
            (contentAsString(p) must not(contain("id=\"distribution_field\"")))
        } and
          (jurorsAdmin must contain("round-quorum-choose")) and
          (jurorsAdminJuror must not(contain("round-quorum-locked"))) and
          (jurorsAdminJuror must contain("round-quorum-choose"))
      }
    }

    "read the viewer in the round's own contest: an admin of two contests who is a juror of the round, the session in the other, gets the preview and the change as any admin (the maintainer, 2026-12-10; was the reason and the POST's 404)" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        val two = member(f.cast.email("two-admin"), "admin", f.now)
        UserContestJdbc.createMembership(two.getId, f.other, User.ADMIN_ROLE)
        sql"INSERT INTO round_user (round_id, user_id, role, active) VALUES ($r, ${two.getId}, 'jury', TRUE)".update()
        val formPage = get(app, f, Some(f.cast.email("two-admin")), form(r, f.now), contest = Some(f.other))
        val stats = get(app, f, Some(f.cast.email("two-admin")), s"/roundstat/$r", contest = Some(f.other))
        val quorum = get(app, f, Some(f.cast.email("two-admin")), old(r, Some(1)), contest = Some(f.other))
        val jurors =
          contentAsString(get(app, f, Some(f.cast.email("two-admin")), page(r, Some(1)), contest = Some(f.other)))
        val posted = post(app, f, Some(f.cast.email("two-admin")), r, body(f.round, 1), contest = Some(f.other))
        (status(formPage) === OK) and (contentAsString(formPage) must not(contain(FormLink))) and
          (contentAsString(formPage) must not(contain("You are a juror of this round"))) and
          (status(stats) === OK) and (contentAsString(stats) must contain("round-quorum-line")) and
          (contentAsString(stats) must not(contain("round-quorum-own-juror"))) and
          (contentAsString(stats) must not(contain("round-quorum-link"))) and
          (status(quorum) === SEE_OTHER) and (status(posted) === SEE_OTHER) and
          (jurors must not(contain("round-quorum-locked"))) and (jurors must contain("round-quorum-figures")) and
          (rebalanceJobs(f) === 1L) and
          // never switching the session's contest to the round's
          (session(posted).get(Secured.CurrentContestId) must not(beSome(f.now.toString)))
      }
    }

    "show no link on a finished round, only the locked text" in {
      testDbApp { app =>
        val f = setUp()
        val r = f.round.getId
        DB.localTx { implicit s => Round.setStatus(r, Round.Status.Finalized) }
        val finished = get(app, f, Some(f.cast.email("admin")), form(r, f.now))
        (status(finished) === OK) and (contentAsString(finished) must not(contain(FormLink))) and
          (contentAsString(finished) must not(contain("You are a juror of this round")))
      }
    }
  }
}
