package controllers

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import scalikejdbc._
import services.series.{ContestSeries, SeriesAdmins}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** A round's "Matching files" at `/admin/rounds/{id}/files` (design D, step 4, part 1; docs/plans/2026-12-05-matching-files.md,
  * tasks 2 and 3): its tabs of files chosen by `tab` (`in`, `deleted`, `dq`), its place menu's JSON and its large view
  * under the same address, for the same accounts as before (the round's contest's admins and organizers, root, series
  * grants with their derived roles; a juror of the round, another contest's admin and an inactive membership refused,
  * the signed out sent to sign in, a missing round 404); `status` there is the Rounds page's filter's, never a tab; the
  * old review addresses answer a redirect to their place on the page, after the page's own authorization.
  */
class RoundFilesPageSpec extends PlaySpecification with PlayTestDb with RoundPhaseFixtures {

  sequential

  /** An account as a request has it: signed in as `user` (None: signed out), the session's contest `current`. */
  private final case class Who(name: String, user: Option[User], current: Option[Long])

  private final case class Accounts(admin: Who, root: Who, organizer: Who, juror: Who, adminJuror: Who, seriesAdmin: Who,
      seriesOrganizer: Who, otherAdmin: Who, inactive: Who, signedOut: Who) {
    def all: Seq[Who]     = Seq(admin, root, organizer, juror, adminJuror, seriesAdmin, seriesOrganizer, otherAdmin, inactive, signedOut)
    def staff: Set[Who]   = Set(admin, root, organizer, adminJuror, seriesAdmin, seriesOrganizer)
  }

  /** The accounts of `c`'s rounds, as `RoundMenuParitySpec` makes them: its admin, root, its organizer, a juror of its
    * rounds given out, the admin who judges them; a series admin whose grant reaches `c` as its admin, and one reaching
    * it as its organizer (neither with a row of `c`'s members); another contest's admin; a former admin of `c` whose
    * membership is inactive; and the signed out.
    */
  private def accounts(c: PhaseContest): Accounts = {
    val other  = phaseContest("WLE", "Nepal")
    val series = ContestSeries.createSeriesTx("Ukraine", Some("wlm"), Some("Ukraine"), None, c.root.getId).toOption.get
    require(ContestSeries.setSeries(c.id, Some(series), c.root.getId, None).isRight, "the contest in the series")
    def member(account: String, role: String) =
      User.create(User(s"$account@example.com", s"$account@example.com", None, Set(role), Some("hash"), c.contest.id))
    def granted(account: String, fromYear: Int) = {
      val u = member(account, User.ORG_COM_ROLES.head)
      require(SeriesAdmins.grant(c.root, series, u.getId, Some(fromYear), None).isRight, s"the grant from $fromYear")
      UserContestJdbc.delete(u.getId, c.id)
      u
    }
    val seriesAdmin     = granted("series-admin", c.contest.year)
    val seriesOrganizer = granted("series-organizer", c.contest.year + 1)
    val former          = member("former-admin", User.ADMIN_ROLE)
    UserContestJdbc.updateRole(former.getId, c.id, User.NO_ROLE)
    def in(name: String, u: User) = Who(name, Some(u), Some(c.id))
    Accounts(in("admin", c.admin), in("root", c.root), in("organizer", c.organizer), in("juror", c.jurors.head),
      in("admin-juror", c.adminJuror), in("series-admin", seriesAdmin), in("series-organizer", seriesOrganizer),
      Who("other-admin", Some(other.admin), Some(other.id)), in("inactive", former), Who("signed-out", None, None))
  }

  private def signed(who: Who, base: FakeRequest[play.api.mvc.AnyContentAsEmpty.type]) =
    who.user.fold(base)(u => base.withSession((Seq(Secured.UserName -> u.email) ++
      who.current.map(Secured.CurrentContestId -> _.toString)): _*)).withCSRFToken

  private def get(app: Application, who: Who, path: String): Future[Result] = route(app, signed(who, FakeRequest(GET, path))).get

  /** A script's request (the place menu's), as region-menu.js sends it. */
  private def script(app: Application, who: Who, path: String): Future[Result] =
    route(app, signed(who, FakeRequest(GET, path).withHeaders("X-Requested-With" -> "XMLHttpRequest"))).get

  /** What a page answers: "200", "403", "404", "401", "sign-in" (a redirect to the sign-in page), or "303 to …". */
  private def answer(result: Future[Result]): String = status(result) match {
    case SEE_OTHER | FOUND if redirectLocation(result).exists(_.startsWith("/auth")) => "sign-in"
    case SEE_OTHER | FOUND => s"${status(result)} to ${redirectLocation(result).getOrElse("")}"
    case code => code.toString
  }

  /** What the page refuses each account that may not open it: as the review page did. */
  private def refusal(who: Who, a: Accounts, json: Boolean = false): String =
    if (who == a.signedOut) (if (json) "401" else "sign-in") else "403"

  private def files(r: Long) = s"/admin/rounds/$r/files"

  "Matching files at …/files" should {

    "open for each tab, its place menu's JSON and its large view, to those who opened the review page, and be refused to the others as before [Review Focus 1]" in {
      testDbApp { app =>
        val c    = phaseContest()
        val a    = accounts(c)
        val r    = roundIn(c, Phase.Open).getId
        val file = c.id * 1000 + 1
        val seen = for (who <- a.all) yield {
          val expected     = if (a.staff(who)) "200" else refusal(who, a)
          val expectedJson = if (a.staff(who)) "200" else refusal(who, a, json = true)
          val got = RoundReviewController.Tabs.map(t => s"tab $t" -> answer(get(app, who, s"${files(r)}?tab=$t"))) ++ Seq(
            "default tab" -> answer(get(app, who, files(r))),
            "large view" -> answer(get(app, who, s"${files(r)}/file/$file?tab=in")),
            "regions" -> answer(script(app, who, s"${files(r)}/regions?tab=deleted")))
          got.collect { case (what, ans) if ans != (if (what == "regions") expectedJson else expected) =>
            s"${who.name}: $what answers $ans" }
        }
        (seen.flatten must beEmpty) and
          (RoundReviewController.Tabs === Seq("in", "deleted", "dq")) and
          // not by seeing nothing: the page as the review page was, its tiles and its tabs
          (contentAsString(get(app, a.organizer, files(r))) must contain("id=\"round-review-tab-deleted\""))
      }
    }

    "be 404 for a missing round and for a tab it does not have" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val r = roundIn(c, Phase.Ready).getId
        (answer(get(app, a.admin, files(99999))) === "404") and
          (answer(get(app, a.admin, s"${files(99999)}/file/1")) === "404") and
          (answer(script(app, a.admin, s"${files(99999)}/regions")) === "404") and
          (answer(get(app, a.admin, s"${files(r)}?tab=nope")) === "404") and
          // the lines tab comes with part 3
          (answer(get(app, a.admin, s"${files(r)}?tab=lines")) === "404") and
          (answer(get(app, a.admin, s"${files(r)}/file/${c.id * 1000 + 1}?tab=nope")) === "404") and
          (answer(script(app, a.admin, s"${files(r)}/regions?tab=nope")) === "404")
      }
    }

    "read `status` as the Rounds page's filter, never as a tab: …/files?status=dq is the first tab, the filter at its default [Review Focus 2]" in {
      testDbApp { app =>
        val c   = phaseContest()
        val a   = accounts(c)
        val r   = roundIn(c, Phase.Ready).getId
        val res = get(app, a.admin, s"${files(r)}?status=dq")
        val doc = Jsoup.parse(contentAsString(res))
        (status(res) === OK) and
          (doc.select("#round-review-tabs [aria-current]").asScala.map(_.id).toSeq === Seq("round-review-tab-in")) and
          // its files are the In tab's
          (doc.select("#gallery img[data-pageId]").size === 8) and
          // the Rounds page's Status of the page carried to the header's tabs, a value it has
          (Jsoup.parse(contentAsString(get(app, a.admin, s"${files(r)}?status=active&tab=deleted")))
            .select("#round-review-tabs [aria-current]").asScala.map(_.id).toSeq === Seq("round-review-tab-deleted"))
      }
    }

    "link its tabs, its tiles' large views and its place menu at the new address, and nothing at the old one" in {
      testDbApp { app =>
        val c    = phaseContest()
        val a    = accounts(c)
        val r    = roundIn(c, Phase.Ready).getId
        // a contest of monuments: the place menu is its regions'
        DB.autoCommit(implicit s => sql"UPDATE contest_jury SET monument_id_template = 'UkrainianMonument' WHERE id = ${c.id}".update())
        val page = contentAsString(get(app, a.admin, s"${files(r)}?tab=in"))
        val doc  = Jsoup.parse(page)
        val tabs = doc.select("#round-review-tabs a").asScala.map(e => e.id -> e.attr("href")).toSeq
        (tabs === RoundReviewController.Tabs.map(t => s"round-review-tab-$t" -> (if (t == "in") files(r) else s"${files(r)}?tab=$t"))) and
          (page must contain(s"""data-largeUrl="${files(r)}/file/${c.id * 1000 + 1}"""")) and
          (page must contain(s"${files(r)}/regions")) and
          (page must not(contain(s"/admin/rounds/$r/review"))) and
          // the large view's way back to the list, at the tab it was opened from
          (Jsoup.parse(contentAsString(get(app, a.admin, s"${files(r)}/file/${c.id * 1000 + 1}?tab=in")))
            .select("[data-nav=gallery]").attr("href") === files(r))
      }
    }
  }

  "the review page's old addresses" should {

    "answer a redirect to their place on the page: `status` a tab if it is one, else the Rounds page's; page, region, country and the filter kept, nothing else [Review Focus 1]" in {
      testDbApp { app =>
        val c    = phaseContest()
        val a    = accounts(c)
        val r    = roundIn(c, Phase.Ready).getId
        val file = c.id * 1000 + 1
        val old  = s"/admin/rounds/$r/review"
        def to(path: String) = answer(get(app, a.admin, path))
        (to(old) === s"303 to ${files(r)}") and
          (to(s"$old?status=in") === s"303 to ${files(r)}") and
          (to(s"$old?status=deleted&page=2") === s"303 to ${files(r)}?tab=deleted&page=2") and
          (to(s"$old?status=active&type=rated") === s"303 to ${files(r)}?status=active&type=rated") and
          (to(s"$old?status=dq&page=3&region=80&country=Ukraine&type=binary&track=main&order=newest&group=track&from=stat&foo=bar") ===
            s"303 to ${files(r)}?tab=dq&page=3&region=80&country=Ukraine&type=binary&track=main&order=newest&group=track") and
          // a value that is neither a tab nor a filter's: the default
          (to(s"$old?status=nope") === s"303 to ${files(r)}") and
          // never elsewhere: the target is built from parsed values
          (to(s"$old?status=//evil.example.com&region=https://evil.example.com") ===
            s"303 to ${files(r)}?region=https%3A%2F%2Fevil.example.com") and
          (to(s"$old/file/$file") === s"303 to ${files(r)}/file/$file") and
          (to(s"$old/file/$file?status=deleted&region=80&country=Ukraine&type=rated&page=4") ===
            s"303 to ${files(r)}/file/$file?tab=deleted&region=80&country=Ukraine&type=rated") and
          (to(s"$old/file/$file?status=inactive") === s"303 to ${files(r)}/file/$file?status=inactive") and
          // the place menu's old address had no reader but the page's own script: gone
          (status(script(app, a.admin, s"$old/regions")) === NOT_FOUND)
      }
    }

    "refuse as the page does, before any redirect, each account that may not open it; 404 for a missing round" in {
      testDbApp { app =>
        val c    = phaseContest()
        val a    = accounts(c)
        val r    = roundIn(c, Phase.Open).getId
        val file = c.id * 1000 + 1
        val seen = for (who <- a.all; path <- Seq(s"/admin/rounds/$r/review?status=deleted", s"/admin/rounds/$r/review/file/$file")) yield {
          val got      = answer(get(app, who, path))
          val expected = if (a.staff(who)) "303 to " + path.replace("/review", "/files").replace("status=", "tab=") else refusal(who, a)
          Option.when(got != expected)(s"${who.name}: $path answers $got, expected $expected")
        }
        (seen.flatten must beEmpty) and
          (answer(get(app, a.admin, "/admin/rounds/99999/review")) === "404") and
          (answer(get(app, a.admin, "/admin/rounds/99999/review/file/1")) === "404")
      }
    }
  }
}
