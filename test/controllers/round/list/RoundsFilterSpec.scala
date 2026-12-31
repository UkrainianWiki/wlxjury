package controllers
package round.list

import db.scalikejdbc._
import org.jsoup.Jsoup
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc.DB
import testkit.TestData
import testkit.{ScopedAppDbSpec, Unique}
import ua.org.wikimedia.wlx.jury._

import scala.jdk.CollectionConverters._

/** The Rounds page's and the round statistics page's Status, Type and Order menus (the maintainer's
  * decisions of 2026-11-18), the examples that write or build their own data: the filter kept through
  * Start/Stop, a saved round form, root's Release of a frozen round, a juror paused or resumed from the
  * statistics, and the File rules tab of the round's header to its form; and the default grouping by
  * track. The examples that only read are [[RoundsFilterReadSpec]]'s.
  */
class RoundsFilterSpec extends ScopedAppDbSpec {

  import RoundsFilterPages.{build, get, page, rounds}

  "the Rounds page [A-28]" should {

    "come back to the same filtered list after Start/Stop" in {
      testDbApp { app =>
        val f = build()
        def post(fields: (String, String)*) =
          route(app,
            FakeRequest(POST, "/admin/setround")
              .withFormUrlEncodedBody(Seq("currentId" -> f.fin.getId.toString, "setActive" -> "false") ++ fields: _*)
              .withSession(Secured.UserName -> f.admin.email).withCSRFToken)
            .get
        val filtered = post("status" -> "active", "order" -> "newest")
        status(filtered) === SEE_OTHER
        redirectLocation(filtered) === Some(s"/admin/rounds?contestId=${f.a.getId}&status=active&order=newest")
        roundDao.findById(f.fin.getId).map(_.active) must beSome(false)
        val plain = post("status" -> "nonsense")
        redirectLocation(plain) === Some(s"/admin/rounds?contestId=${f.a.getId}")
      }
    }

    "keep the filter when the round form is saved, and in the form shown again after an invalid save" in {
      testDbApp { app =>
        val f = build()
        // Name and track's own form (task B5): an invalid save, a track label over its length
        def save(track: String) = route(app,
          FakeRequest(POST, "/admin/rounds/save?status=active&type=rated")
            .withSession(Secured.UserName -> f.admin.email)
            .withFormUrlEncodedBody("section" -> "name", "trackLabel" -> track, "trackShown" -> "true",
              "id" -> f.stars.getId.toString, "number" -> "2", "name" -> "Stars renamed",
              "contest" -> f.a.getId.toString, "roles" -> "jury", "distribution" -> "0", "rates" -> "5",
              "minMpx" -> "", "minSize" -> "", "mediaType" -> "all", "jurors[0]" -> f.juror.getId.toString)
            .withCSRFToken)
          .get
        val saved = save("")
        status(saved) === SEE_OTHER
        flash(saved).get("error") must beNone
        redirectLocation(saved) === Some(s"/admin/rounds/${f.stars.getId}/rules?status=active&type=rated")
        roundDao.findById(f.stars.getId).flatMap(_.name) must beSome("Stars renamed")
        val invalid = save("x" * 300)
        status(invalid) === BAD_REQUEST
        val form = Jsoup.parse(contentAsString(invalid))
        form.selectFirst("#round-rules-name form").attr("action") === "/admin/rounds/save?status=active&type=rated"
        // no Cancel on an existing round's File rules (design D, step 5)
        form.select("a.btn").asScala.find(_.text == "Cancel") must beNone
      }
    }

    "post the Rounds page's filter with root's Release of a round left frozen, so that it lands on the list as filtered [design D, step 6]" in {
      testDbApp { app =>
        val f = build()
        val root = TestData.createAccount(User("Root", Unique.email("root"), None, Set(User.ROOT_ROLE)))
        // frozen once with no job holding it, as a job's first step leaves it: left frozen
        DB.localTx { implicit s => Round.lock(Seq(f.fin.getId)); Round.freeze(Seq(f.fin.getId)) }
        val doc = page(app, root, rounds(f, "&type=binary&order=newest"))
        val form = doc.selectFirst(s".round-left-frozen[data-round=${f.fin.getId}] form")
        val fields = form.select("input[type=hidden]").asScala.map(i => i.attr("name") -> i.attr("value")).toList
        val posted = route(app,
          FakeRequest(POST, form.attr("action"))
            .withFormUrlEncodedBody(fields.filterNot(_._1 == "csrfToken"): _*)
            .withSession(Secured.UserName -> root.email).withCSRFToken)
          .get
        (form.attr("action") === s"/admin/rounds/${f.fin.getId}/release-freeze") and
          (fields.filterNot(_._1 == "csrfToken") === List("from" -> "rounds", "type" -> "binary",
            "order" -> "newest")) and
          (status(posted) === SEE_OTHER) and
          (redirectLocation(posted) === Some(s"/admin/rounds?contestId=${f.a.getId}&type=binary&order=newest")) and
          (roundDao.findById(f.fin.getId).map(_.freezeCount) must beSome(0))
      }
    }
  }

  "the round statistics page [O-07]" should {

    "keep the filter when a juror is paused or resumed from the statistics" in {
      testDbApp { app =>
        val f = build()
        val doc = page(app, f.admin, s"/roundstat/${f.stars.getId}?status=active&order=newest")
        val form = doc.selectFirst(s"form#set-active-form-${f.juror.getId}")
        form.select("input[type=hidden][name=status]").attr("value") === "active"
        form.select("input[type=hidden][name=order]").attr("value") === "newest"
        form.select("input[name=type]").size === 0
        def post(fields: (String, String)*) =
          route(app,
            FakeRequest(POST, "/round/setrounduser")
              .withFormUrlEncodedBody(Seq("parentId" -> f.stars.getId.toString, "currentId" -> f.juror.getId.toString,
                "setActive" -> "false") ++ fields: _*)
              .withSession(Secured.UserName -> f.admin.email).withCSRFToken)
            .get
        val paused = post("status" -> "active", "order" -> "newest")
        status(paused) === SEE_OTHER
        redirectLocation(paused) === Some(s"/roundstat/${f.stars.getId}?status=active&order=newest")
        redirectLocation(post()) === Some(s"/roundstat/${f.stars.getId}")
        // unknown values are the defaults: a plain statistics page, never another host or path
        redirectLocation(post("status" -> "//evil.example", "order" -> "x")) === Some(s"/roundstat/${f.stars.getId}")
        // without a filter, the form has no such fields
        page(app, f.admin, s"/roundstat/${f.stars.getId}").select(
          s"form#set-active-form-${f.juror.getId} input[name=status]").size === 0
      }
    }

    "show the contest's admins the header's File rules tab to the round form; never an organizer [2026-12-01]" in {
      testDbApp { app =>
        val f = build()
        // the round's header (design D, step 3) in place of the page's own Edit round button
        val stat = page(app, f.admin, s"/roundstat/${f.stars.getId}")
        val edit = stat.selectFirst("a#round-header-tab-rules")
        edit must not(beNull)
        stat.select("#round-stat-edit").size === 0
        // File rules, a tab: the filter, no origin (design D, step 5)
        edit.attr("href") === s"/admin/rounds/${f.stars.getId}/rules"
        edit.text === "File rules"
        // the filter on it: RoundTabLinksUnitSpec as values, RoundRulesPageSpec on every tab's page
        // and the form opens for them, with no Cancel
        page(app, f.admin, edit.attr("href")).select("#round-form-cancel").size === 0
        // an organizer reads the statistics, File rules being Round info's content at the same address (no form)
        val org = page(app, f.organizer, s"/roundstat/${f.stars.getId}")
        org.select("#round-stat-edit").size === 0
        org.selectFirst("a#round-header-tab-rules").attr("href") === s"/admin/rounds/${f.stars.getId}/rules"
        page(app, f.organizer, edit.attr("href")).select("form#round-form").size === 0
        // root: the tab too, and the form
        val root = TestData.createAccount(User("Root", Unique.email("root"), None, Set(User.ROOT_ROLE), isRoot = true))
        page(app, root, s"/roundstat/${f.stars.getId}").selectFirst("a#round-header-tab-rules").attr("href") ===
          s"/admin/rounds/${f.stars.getId}/rules"
        status(get(app, root, edit.attr("href"))) === OK
        // a juror, another contest's admin and an admin of B whose membership in A is inactive (no
        // role) have no statistics page of it at all, nor its form
        val inactive =
          TestData.createAccount(User("Inactive", Unique.email("inactive"), None, Set("admin"), contestId = f.b.id))
        TestData.addMembership(inactive.getId, f.a.getId, User.NO_ROLE)
        forall(Seq(f.juror, f.adminB, inactive)) { u =>
          (status(get(app, u, s"/roundstat/${f.stars.getId}")) === FORBIDDEN) and
            (status(get(app, u, edit.attr("href"))) === FORBIDDEN)
        }
      }
    }
  }

  "the filter [A-28]" should {

    "group by track by default only where a track has two rounds or more (hasLongTrack), as chosen otherwise" in {
      import services.RoundLineage
      val prefix = "Category:WLM 2026 in Ukraine - "
      // rounds in memory only, never written: their ids are the lineage's links
      def r(id: Long, name: String, previous: Seq[Long] = Nil, category: Option[String] = None) =
        Round(Some(id), id, Some(name), 1, category = category,
          previous = Option.when(previous.nonEmpty)(previous.mkString(",")))
      val context =
        RoundLineage.Context(contestCategory = Some("Category:Images from Wiki Loves Monuments 2026 in Ukraine"))
      def lineage(rs: Round*) = RoundLineage(rs, context)
      val q00 = r(1, "Q-00", category = Some(prefix + "Quality"))
      val qn00 = r(2, "Qn-00", category = Some(prefix + "Quantity"))
      // Quality has two rounds
      val long = lineage(q00, qn00, r(3, "Q-01", Seq(1)))
      // two tracks of one round each
      val short = lineage(q00, qn00)
      // two unlinked rounds of one name: a track named after them, which doesn't count
      val selfNamed = lineage(q00, qn00, r(4, "ROUND 2"), r(5, "ROUND 2"))
      (RoundsFilter.hasLongTrack(long) must beTrue) and
        (RoundsFilter.hasLongTrack(short) must beFalse) and
        (RoundsFilter.hasLongTrack(selfNamed) must beFalse) and
        (short.showsTracks() must beTrue) and
        (RoundsFilter.Default.grouped(Some(long)) must beTrue) and
        (RoundsFilter.Default.grouped(Some(short)) must beFalse) and
        (RoundsFilter.Default.withGroup(Some(true)).grouped(Some(short)) must beTrue) and
        (RoundsFilter.Default.withGroup(Some(false)).grouped(Some(long)) must beFalse) and
        (RoundsFilter.Default.withGroup(Some(true)).grouped(None) must beFalse)
    }
  }
}
