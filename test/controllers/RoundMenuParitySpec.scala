package controllers

import db.scalikejdbc._
import flow.{MenuTab, Phase, RoundMenuRule}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.i18n.{Lang, Messages, MessagesApi}
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, PlaySpecification}
import services.series.{ContestSeries, SeriesAdmins}

import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The round's menu against the round's pages (design D, step 3, task 3; docs/plans/2026-12-04-round-pages-d.md §1):
  * a tab shown is a page that opens. For a round of each of the 14 phases (`RoundPhaseFixtures`) and each kind of
  * account:
  *  - every tab `RoundHeader.load` gives as a link answers 200 at its address, as that round's page;
  *  - every tab it hides, and every tab when it gives no menu, is refused at the address it would have, with the
  *    status that page gives that account today (written below per page and account), never 200;
  *  - "Jurors and voting" while the round's files are not checked yet is text with its reason in the header, and its
  *    page answers as it does today in that phase: 200, with its own "not yet" content;
  *  - with the Rounds page's filter, each tab's address carries it, Matching files' too, its Status included (step 4).
  *
  * Where the menu and a page disagree, the page is right: `flow.RoundMenuRule` is corrected to it, never a page.
  *
  * A juror of the round has no menu, and the statistics page refuses them too (403, as `RoundActionsPagesSpec` has it):
  * a juror's own votes are on the round's gallery, not on `/roundstat`, so the menu and the pages agree for a juror
  * without an exception.
  *
  * The header is read for the user as the page's `Secured` builder passes them, with a series grant's derived role
  * (`Secured.withDerivedRoles`: each tab's page opts in to it). Read for the session's user without it, a series admin
  * gets no menu on pages that open for them.
  */
class RoundMenuParitySpec extends PlaySpecification with PlayTestDb with RoundPhaseFixtures {

  sequential

  private def en(app: Application): Messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))

  /** An account as a request has it: signed in as `user` (None: signed out), the session's contest `current`. */
  private final case class Who(name: String, user: Option[User], current: Option[Long]) {

    /** The user as the pages' `Secured` builder passes them: the session's user, with the derived role of a series
      * grant, since each of the tabs' pages opts in to it (`derived = true`).
      */
    def sessionUser: Option[User] =
      user.map(u => Secured.withDerivedRoles(current.fold(Secured.withSeries(User.findById(u.getId).get, None))(sessionOf(u, _))))
  }

  /** What a page answers: "200", "403", "404", "sign-in" (a redirect to the sign-in page), or another redirect. */
  private def answer(result: Future[Result]): String = status(result) match {
    case SEE_OTHER | FOUND if redirectLocation(result).exists(_.startsWith("/auth")) => "sign-in"
    case SEE_OTHER | FOUND => s"${status(result)} to ${redirectLocation(result).getOrElse("")}"
    case code => code.toString
  }

  private def get(app: Application, who: Who, path: String): Future[Result] = {
    val base = FakeRequest(GET, path)
    val signed = who.user.fold(base)(u =>
      base.withSession((Seq(Secured.UserName -> u.email) ++ who.current.map(Secured.CurrentContestId -> _.toString)): _*))
    route(app, signed.withCSRFToken).get
  }

  /** The accounts: those the menu is for, and those it is not for. */
  private final case class Accounts(admin: Who, root: Who, organizer: Who, juror: Who, adminJuror: Who, seriesAdmin: Who,
      seriesOrganizer: Who, otherAdmin: Who, inactive: Who, signedOut: Who) {
    def all: Seq[Who] = Seq(admin, root, organizer, juror, adminJuror, seriesAdmin, seriesOrganizer, otherAdmin, inactive, signedOut)
  }

  /** The accounts of `c`'s rounds: its admin, root, its organizer, a juror of its rounds given out, the admin who judges
    * them; a series admin whose grant reaches `c` as its admin (from `c`'s year on), and one whose grant starts the year
    * after `c`'s, reaching it as its organizer (neither with a row of `c`'s members); another contest's admin; a former
    * admin of `c` whose membership is inactive (the edit form's "no role"); and the signed out. Each session in `c`,
    * the other contest's admin's in theirs.
    */
  private def accounts(c: PhaseContest): Accounts = {
    val other  = phaseContest("WLE", "Nepal")
    val series = ContestSeries.createSeriesTx("Ukraine", Some("wlm"), Some("Ukraine"), None, c.root.getId).toOption.get
    require(ContestSeries.setSeries(c.id, Some(series), c.root.getId, None).isRight, "the contest in the series")
    def member(account: String, role: String) =
      User.create(User(s"$account@example.com", s"$account@example.com", None, Set(role), Some("hash"), c.contest.id))
    // a member of a contest of the series when granted (the grant's rule), then no longer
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

  /** A tab's page, as an address: File rules at one address for everyone since design D's step 5. */
  private sealed abstract class Page(val id: String)
  private case object Rules  extends Page("rules")
  private case object Review extends Page("review")
  private case object Jurors extends Page("jurors")
  private case object Stat   extends Page("stat")

  private def address(page: Page, r: Round): String = page match {
    case Rules  => RoundOrigin.url(RoundOrigin.Rules, r, RoundsFilter.Default)
    case Review => RoundOrigin.url(RoundOrigin.Review, r, RoundsFilter.Default)
    case Jurors => RoundOrigin.url(RoundOrigin.Jurors, r, RoundsFilter.Default)
    case Stat   => RoundOrigin.url(RoundOrigin.Stat, r, RoundsFilter.Default)
  }

  /** The addresses a tab the viewer does not get would have. */
  private def addresses(tab: MenuTab, organizer: Boolean, menu: Boolean): Seq[Page] = tab match {
    case MenuTab.Rules      => Seq(Rules)
    case MenuTab.Files      => Seq(Review)
    case MenuTab.Jurors     => Seq(Jurors)
    case MenuTab.Statistics => Seq(Stat)
  }

  /** The state `RoundMenuRule` gives `who` for `tab` of `r` in `phase` (None: no menu). */
  private def stateOf(who: Who, r: Round, phase: Phase, tab: MenuTab): Option[flow.TabState] =
    who.sessionUser.flatMap(RoundViewers.of(_, r)).flatMap(RoundMenuRule.of(phase, _)).flatMap(_.find(_._1 == tab)).map(_._2)

  /** What a page answers today to an account that gets no tab for it, from the pages' own checks:
    *  - signed out: every page sends to the sign-in page (`Secured`);
    *  - a juror, another contest's admin, an inactive membership: 403 from every page (the round form's contest
    *    permission; the review page's, Round info's and the statistics' admins and organizers of the round's contest;
    *    "Jurors and voting"'s admins of it);
    *  - an organizer, and a series admin reaching the contest as its organizer: 403 from "Jurors and voting" (its
    *    admins only).
    */
  private def refusal(who: Who, a: Accounts): String = if (who == a.signedOut) "sign-in" else "403"

  /** "Jurors and voting" before the round's files are checked, today: the page with its own "not yet" content, by
    * phase. Matching: its files being selected; no files: the form with its "no files" warning; a re-apply that did
    * not finish: the form with that warning.
    */
  private val NotYetContent: Map[Phase, String] = Map(
    Phase.Matching   -> "#round-jurors-filling",
    Phase.NoFiles    -> "#round-jurors-no-files",
    Phase.Unfinished -> "#round-jurors-reapply-unfinished")

  /** A page opened as `r`'s, as `who` should get it: File rules of `r`, its round form (not the new-round form) for one
    * who administers the round, every section read with no form for the others (an organizer); another page of `r` by
    * its address.
    */
  private def ofRound(page: Page, r: Round, doc: Document, who: Who): Boolean = page match {
    case Rules =>
      val administers = who.sessionUser.flatMap(RoundViewers.of(_, r)).exists(v => v == flow.Viewer.Admin || v == flow.Viewer.Root)
      // the one form, or (given out, task B5 of the frame-and-file-rules plan) its sections' own forms naming the round
      if (administers) (doc.select("form#round-form").size == 1 && Option(doc.getElementById("id")).exists(_.attr("value") == r.getId.toString)) ||
        doc.select(s"#round-rules-name form input[name=id][value=${r.getId}]").size == 1
      else doc.select("section#round-rules-name[data-mode=read]").size == 1 && doc.select("#round-frame form").isEmpty
    case _ => true
  }

  private def pageOf(url: String): Page =
    if (url.contains("/rules")) Rules
    else if (url.contains("/files")) Review
    else if (url.contains("/jurors")) Jurors
    else Stat

  /** What a page of a tab answered each account in each phase before the menu (design D, step 3, part 2), read by a
    * probe on the pages as they were, written as the pages' own checks say it:
    *  - signed out: the sign-in page everywhere;
    *  - Round info and Matching files' Disqualified tab (Disqualified files before): those who administer the round and its organizers, series grants with their
    *    derived roles, 200; a juror, another contest's admin, an inactive membership 403;
    *  - a list's lines, now Matching files' lines tab (design D, step 4, part 3): the page's answers, as the
    *    Disqualified tab (the old page's 404s for a juror and another contest's admin stay with its old address, now a
    *    redirect: RoundFilesLinesSpec);
    *  - ("Edit source and filters…" is File rules' Which files since design D's step 5, part 2: its old address a redirect,
    *    RoundRulesPageSpec);
    *  - a preview: those who administer the round and its organizers 200, the admin who judges it 404 where they see
    *    only their own votes; a juror and an inactive membership 403, another contest's admin 404.
    */
  private def today(page: String, phase: Phase, who: String): String = {
    val staff     = Set("admin", "root", "organizer", "admin-juror", "series-admin", "series-organizer")
    val ownVotes  = Set[Phase](Phase.Open, Phase.HeldOpen, Phase.FrozenForOther, Phase.LeftFrozen)
    val givenOut  = Phase.givenOut ++ Phase.held + Phase.FrozenForOther + Phase.LeftFrozen
    if (who == "signed-out") "sign-in"
    else page match {
      // Disqualified files, now Matching files' Disqualified tab (design D, step 4, part 2): the old page's answers
      case "rules" | "dq"       => if (staff(who)) "200" else "403"
      // a list's lines, now Matching files' lines tab (design D, step 4, part 3): the page's answers
      case "lines"              => if (staff(who)) "200" else "403"
      case "preview" => who match {
        case "admin-juror"            => if (ownVotes(phase)) "404" else "200"
        case w if staff(w)            => "200"
        case "other-admin"            => "404"
        case _                        => "403"
      }
    }
  }

  "the round's menu" should {

    "show a tab as a link exactly where its page opens, for a round of every phase and each kind of account; a hidden tab's page refuses as today" in {
      testDbApp { app =>
        val messages = en(app)
        val c        = phaseContest()
        val a        = accounts(c)
        val organizers = Set(a.organizer, a.seriesOrganizer)
        val seen = for {
          phase <- Phase.all
          round  = roundIn(c, phase)
          who   <- a.all
        } yield {
          val r      = roundDao.findById(round.getId).get
          val header = who.sessionUser.flatMap(RoundHeader.load(r, _, MenuTab.Statistics, Some(RoundOrigin.Stat), RoundsFilter.Default))
          val where  = s"${phase.id}, ${who.name}"
          val checks: Seq[(String, Option[String])] = MenuTab.all.flatMap { tab =>
            header.flatMap(_.tabs.find(_.tab == tab)) match {
              case Some(t) if t.url.isDefined =>
                val url    = t.url.get
                val result = get(app, who, url)
                val got    = answer(result)
                val opened = got == "200" && ofRound(pageOf(url), r, Jsoup.parse(contentAsString(result)), who)
                Seq("open" -> Option.when(!opened)(s"$where: ${tab.id} is a link to $url, which answers $got"))
              case Some(t) if stateOf(who, r, phase, tab).exists(_.isInstanceOf[flow.TabState.Text]) =>
                // text, not this viewer's (question B8: an organizer's step 3 while the round is set up): its reason in
                // the header, and its page refuses them as today
                val key      = t.notYetKey.getOrElse("")
                val doc      = Jsoup.parse(views.html.round.menu(header.get)(messages, FakeRequest(GET, "/").withCSRFToken).body)
                val shown    = Option(doc.getElementById(s"round-header-tab-${tab.id}"))
                val expected = refusal(who, a)
                val got      = answer(get(app, who, address(addresses(tab, organizers(who), menu = true).head, r)))
                Seq("text" -> Option.when(!(
                  key == RoundMenuRule.JurorsAdminsKey && shown.exists(e => e.tagName != "a" && !e.hasAttr("title")) &&
                    doc.select("#round-header-menu .wlx-round-header-menu-why").text.contains(messages(key)) &&
                    got == expected && got != "200"))(
                  s"$where: ${tab.id} as text ($key): shown ${shown.map(_.outerHtml.take(200))}, its page answers $got, today's refusal is $expected"))
              case Some(t) =>
                // not yet: text with its reason in the header; the page as it answers in that phase today
                val key     = t.notYetKey.getOrElse("")
                val doc     = Jsoup.parse(views.html.round.menu(header.get)(messages, FakeRequest(GET, "/").withCSRFToken).body)
                val shown   = Option(doc.getElementById(s"round-header-tab-${tab.id}"))
                val result  = get(app, who, address(addresses(tab, organizer = false, menu = true).head, r))
                val got     = answer(result)
                val content = NotYetContent.get(phase)
                Seq("not yet" -> Option.when(!(
                  shown.exists(e => e.tagName != "a" && !e.hasAttr("title")) &&
                    doc.select("#round-header-menu .wlx-round-header-menu-why").text.contains(messages(key)) &&
                    got == "200" && content.exists(sel => !Jsoup.parse(contentAsString(result)).select(sel).isEmpty)))(
                  s"$where: ${tab.id} not yet ($key): shown ${shown.map(_.outerHtml.take(200))}, its page answers $got"))
              case None =>
                val expected = refusal(who, a)
                addresses(tab, organizers(who), header.isDefined).map { page =>
                  val got = answer(get(app, who, address(page, r)))
                  "refused" -> Option.when(got != expected || got == "200")(
                    s"$where: ${tab.id} hidden; ${page.id} answers $got, today's refusal is $expected")
                }
            }
          }
          (phase, who, header.isDefined, checks)
        }
        def count(who: Who, kind: String) = seen.collect { case (_, `who`, _, cs) => cs.count(_._1 == kind) }.sum
        val problems = seen.flatMap(_._4.flatMap(_._2))
        val links    = a.all.map(w => w.name -> count(w, "open")).toMap
        val notYet   = Phase.all.count(p => RoundMenuRule.of(p, flow.Viewer.Admin).exists(_.exists(_._2.isInstanceOf[flow.TabState.NotYet])))
        // not by seeing nothing: those who administer the round follow every tab of every phase but the three "not yet";
        // organizers three tabs in every phase, and their step 3 as text in the four phases of the setup (refused at its
        // address); nobody else a link, and every hidden tab tried
        (problems must beEmpty) and
          (links === Map(
            "admin" -> (4 * Phase.all.size - notYet), "root" -> (4 * Phase.all.size - notYet),
            "admin-juror" -> (4 * Phase.all.size - notYet), "series-admin" -> (4 * Phase.all.size - notYet),
            "organizer" -> 3 * Phase.all.size, "series-organizer" -> 3 * Phase.all.size,
            "juror" -> 0, "other-admin" -> 0, "inactive" -> 0, "signed-out" -> 0)) and
          (notYet === 3) and
          (Seq(a.admin, a.root, a.adminJuror, a.seriesAdmin).map(count(_, "not yet")) === Seq(3, 3, 3, 3)) and
          (Seq(a.organizer, a.seriesOrganizer).map(count(_, "refused")) === Seq.fill(2)(Phase.all.size - Phase.setup.size)) and
          (Seq(a.organizer, a.seriesOrganizer).map(count(_, "text")) === Seq.fill(2)(Phase.setup.size)) and
          (a.all.filterNot(organizers).map(count(_, "text")).sum === 0) and
          (Seq(a.juror, a.otherAdmin, a.inactive, a.signedOut).map(count(_, "refused")) === Seq.fill(4)(4 * Phase.all.size)) and
          (seen.collect { case (_, w, true, _) => w.name }.toSet ===
            Set("admin", "root", "admin-juror", "series-admin", "organizer", "series-organizer"))
      }
    }

    "leave what the pages of a tab answer as it was, and render on each, where it opens, the tabs RoundMenuRule gives the viewer, the page's tab marked: Round info, Disqualified files (now Matching files' Disqualified tab, step 4), a list's lines (now its lines tab, step 4, part 3), Edit source and filters, a preview [design D, step 3, part 2]" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val seen = for {
          phase <- Phase.all
          round  = roundIn(c, phase)
          r      = roundDao.findById(round.getId).get
          id     = r.getId
          (page, path, here) <- Seq(
            ("rules", s"/admin/rounds/$id/rules", MenuTab.Rules),
            ("dq", s"/admin/rounds/$id/files?tab=dq", MenuTab.Files),
            ("lines", s"/admin/rounds/$id/files?tab=lines&version=${listVersion(c, r)}", MenuTab.Files),
            ("preview", s"/admin/rounds/$id/source/preview/${previewJob(c, r)}", MenuTab.Files))
          who <- a.all
        } yield {
          val result = get(app, who, path)
          val got    = answer(result)
          val where  = s"$page, ${phase.id}, ${who.name}"
          val problems =
            if (got != "200") Nil
            else {
              val doc    = Jsoup.parse(contentAsString(result))
              val viewer = who.sessionUser.flatMap(RoundViewers.of(_, r))
              val rule   = viewer.flatMap(RoundMenuRule.of(phase, _)).toSeq.flatten.collect {
                case (tab, state) if state != flow.TabState.Hidden => s"round-header-tab-${tab.id}"
              }
              val tabs   = doc.select("#round-header-menu [id^=round-header-tab-]").asScala.map(_.id).toSeq
              val marked = doc.select("#round-header-menu [aria-current]").asScala.map(_.id).toSeq
              Seq(
                Option.when(rule.isEmpty || tabs != rule)(s"$where: the tabs $tabs, the rule $rule"),
                Option.when(marked != Seq(s"round-header-tab-${here.id}"))(s"$where: marked $marked")
              ).flatten
            }
          ((page, phase, who.name), got, problems)
        }
        val answers = seen.map { case (key, got, _) => key -> got }.toMap
        val differences = answers.collect { case ((page, phase, who), got) if got != today(page, phase, who) =>
          s"$page, ${phase.id}, $who: answers $got, before the menu ${today(page, phase, who)}"
        }
        (differences.toSeq.sorted must beEmpty) and (seen.flatMap(_._3) must beEmpty) and
          // not by seeing nothing: each page opens for someone with the header
          (seen.collect { case ((page, _, _), "200", _) => page }.toSet === Set("rules", "dq", "lines", "preview"))
      }
    }

    "give each round of the Rounds page the frame's own tabs in its row's menu and a name that leads to its current step or Statistics, each link opening, for a round of every phase and each account that opens the page [design D, step 6]" in {
      testDbApp { app =>
        val messages = en(app)
        val c        = phaseContest()
        val a        = accounts(c)
        Phase.all.foreach(roundIn(c, _))
        // every round of the contest, the next round a frozen one's job creates included
        val rounds = Round.findByContest(c.id)
        // where the name leads (question C1 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md): while the round
        // is set up, its current step (the model's next: its files being matched or none matched, Matching files; a
        // re-apply unfinished, File rules; ready, Jurors and voting), else Statistics
        def nameTab(phase: Phase): MenuTab = phase match {
          case Phase.Matching | Phase.NoFiles => MenuTab.Files
          case Phase.Unfinished               => MenuTab.Rules
          case Phase.Ready                    => MenuTab.Jurors
          case _                              => MenuTab.Statistics
        }
        val opened = scala.collection.mutable.Map.empty[(String, String), String]
        def follow(who: Who, url: String): String = opened.getOrElseUpdate(who.name -> url, {
          val result = get(app, who, url)
          val got    = answer(result)
          val round  = rounds.find(r => url.contains(s"/${r.getId}?") || url.endsWith(s"/${r.getId}") || url.contains(s"/${r.getId}/")).get
          if (got == "200" && !ofRound(pageOf(url), round, Jsoup.parse(contentAsString(result)), who)) s"200, not the round's ${pageOf(url).id}"
          else got
        })
        val seen = for {
          who <- Seq(a.admin, a.root, a.adminJuror, a.seriesAdmin)
          doc  = Jsoup.parse(contentAsString(get(app, who, s"/admin/rounds?contestId=${c.id}")))
          r   <- rounds
        } yield {
          val phase  = RoundPhases.read(r)
          val where  = s"${phase.id}, round ${r.number}, ${who.name}"
          val header = who.sessionUser.flatMap(RoundHeader.load(r, _, MenuTab.Statistics, Some(RoundOrigin.Stat), RoundsFilter.Default)).get
          val row    = doc.selectFirst(s"tbody tr.round-row[data-round=${r.getId}]")
          val menu   = row.select(s".round-tabs-menu[data-round=${r.getId}]")
          val items  = menu.select(".dropdown-menu > li").asScala.toSeq
          // the frame's tabs as the row's menu shows them: each tab, its address where it is a link, its words (its
          // number while the round is set up), the reason of a tab shown as text
          val expected = header.tabs.map(t => (t.tab.id, t.url, (t.step.toSeq.map(_.toString) :+ messages(t.labelKey)).mkString(" "),
            t.notYetKey.map(k => s"(${messages(k)})")))
          val shown = items.map { li =>
            val link = Option(li.selectFirst("a.dropdown-item"))
            val why  = Option(li.selectFirst(".visually-hidden.round-tab-why")).map(_.text)
            val words = li.clone(); words.select(".visually-hidden").remove()
            (li.attr("data-tab"), link.map(_.attr("href")), words.text.trim, why)
          }
          val name     = Option(row.selectFirst("a.round-name-link"))
          val nameUrl  = header.tabs.find(_.tab == nameTab(phase)).flatMap(_.url)
          val button   = menu.select("button.dropdown-toggle[data-bs-toggle=dropdown]")
          val problems = Seq(
            Option.when(row.attr("data-phase") != phase.id)(s"$where: the row says ${row.attr("data-phase")}"),
            Option.when(shown != expected)(s"$where: the menu $shown, the frame's tabs $expected"),
            Option.when(button.size != 1 || button.attr("aria-label") != s"Tabs of round ${views.RoundLabel.of(r)(messages)}")(
              s"$where: the menu's button ${button.outerHtml.take(300)}"),
            Option.when(nameUrl.isEmpty || name.map(_.attr("href")) != nameUrl)(
              s"$where: the name leads to ${name.map(_.attr("href"))}, expected $nameUrl"),
            Option.when(name.exists(_.text != r.description))(s"$where: the name's words ${name.map(_.text)}")
          ).flatten ++ shown.flatMap(_._2).map(url => url -> follow(who, url)).collect {
            case (url, got) if got != "200" => s"$where: $url answers $got"
          }
          (who.name, phase, shown.count(_._2.isDefined), problems)
        }
        // the Rounds page refuses everyone else, as before: an organizer has no row, and so no name or menu
        val refusals = Seq(a.organizer, a.seriesOrganizer, a.juror, a.otherAdmin, a.inactive, a.signedOut)
          .map(w => w.name -> answer(get(app, w, s"/admin/rounds?contestId=${c.id}")))
        // not by seeing nothing: every round of every phase for the four accounts, and three tabs not yet for those who
        // administer the round (Jurors and voting while its files are not checked)
        (seen.flatMap(_._4) must beEmpty) and
          (seen.map(_._2).toSet === Phase.all.toSet) and
          (seen.count(s => s._1 == "admin" && s._3 == 3) === 3) and
          (refusals === Seq("organizer" -> "403", "series-organizer" -> "403", "juror" -> "403", "other-admin" -> "403",
            "inactive" -> "403", "signed-out" -> "sign-in"))
      }
    }

    "carry the Rounds page's whole filter on every tab, Matching files with its Status too [design D, step 4], and each tab so opens" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val r = roundDao.findById(roundIn(c, Phase.Open).getId).get
        val query  = Map("status" -> "active", "type" -> "binary", "track" -> "category:Quality", "order" -> "newest")
        val filter = RoundsFilter.of(query.get)
        def params(url: String): Map[String, String] =
          url.split('?').drop(1).headOption.toSeq.flatMap(_.split('&')).map { kv =>
            val Array(k, v) = kv.split("=", 2)
            k -> URLDecoder.decode(v, StandardCharsets.UTF_8)
          }.toMap
        val seen = for {
          who <- Seq(a.admin, a.organizer)
          tab <- RoundHeader.load(r, who.sessionUser.get, MenuTab.Statistics, Some(RoundOrigin.Stat), filter).toSeq.flatMap(_.tabs)
          url  = tab.url.get
        } yield (who.name, tab.tab, params(url), answer(get(app, who, url)))
        // Matching files' tabs of files are `tab` since design D's step 4: its `status` is the Rounds page's Status, as on
        // every other tab, with no exception
        (seen.map(s => (s._1, s._2.id)) === Seq("admin" -> "rules", "admin" -> "files", "admin" -> "jurors", "admin" -> "stat",
          "organizer" -> "rules", "organizer" -> "files", "organizer" -> "stat")) and
          forall(seen) { case (who, tab, ps, got) =>
            ((who, tab.id, query.toSeq.filterNot { case (k, v) => ps.get(k).contains(v) }) === ((who, tab.id, Nil))) and
              ((who, tab.id, got) === ((who, tab.id, "200")))
          }
      }
    }
  }

  "the top bar's Pages menu on a round's pages" should {

    "lead Statistics to that round's statistics on each tab and the preview, for each account that may see them; marked current on Statistics only" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        // what the item leads to: this round's statistics, the contest's current round's (its redirect), none, or another
        def kind(href: Option[String], id: Long): String = href match {
          case None                                                => "none"
          case Some(h) if h.takeWhile(_ != '?') == s"/roundstat/$id" => "this round"
          case Some(h) if h.startsWith("/roundstat?contestId=")    => "the current round"
          case Some(h)                                             => s"other: $h"
        }
        val mayStat = scala.collection.mutable.Map.empty[(Long, String), Boolean]
        val seen = for {
          phase <- Phase.all
          r      = roundDao.findById(roundIn(c, phase).getId).get
          id     = r.getId
          (page, path) <- Seq(
            "rules"   -> address(Rules, r),
            "files"   -> address(Review, r),
            "dq"      -> s"/admin/rounds/$id/files?tab=dq",
            "lines"   -> s"/admin/rounds/$id/files?tab=lines&version=${listVersion(c, r)}",
            "jurors"  -> address(Jurors, r),
            "stat"    -> address(Stat, r),
            "preview" -> s"/admin/rounds/$id/source/preview/${previewJob(c, r)}")
          who   <- a.all
          result = get(app, who, path)
          if status(result) == OK
        } yield {
          val doc     = Jsoup.parse(contentAsString(result))
          val item    = Option(doc.selectFirst("#pages-menu #menu-statistics")).map(_.attr("href"))
          val opens   = mayStat.getOrElseUpdate(id -> who.name, answer(get(app, who, s"/roundstat/$id")) == "200")
          val marked  = doc.select("nav.navbar #pages-menu [aria-current], nav.navbar .wlx-page-link [aria-current]").asScala
            .map(_.id).toSeq
          val where   = s"$page, ${phase.id}, ${who.name}"
          val problems = Seq(
            // the round's own statistics, with no filter here (the Rounds page's default), for everyone they open for
            Option.when(opens && item != Some(s"/roundstat/$id"))(s"$where: Statistics leads to ${item}, not /roundstat/$id"),
            Option.when(!opens && item.isDefined)(s"$where: Statistics ($item) for an account they refuse"),
            Option.when(item.isDefined && marked != (if (page == "stat") Seq("menu-statistics") else Nil))(
              s"$where: the Pages menu marks $marked")
          ).flatten
          (page, who.name, kind(item, id), problems)
        }
        val table = seen.groupBy(s => (s._1, s._2)).map { case (k, v) => k -> v.map(_._3).distinct.sorted }
        println(s"RoundMenuParitySpec Statistics item (page, account) -> where it leads: ${table.toSeq.sortBy(_._1).mkString("; ")}")
        // not by seeing nothing: every page opens with the item for those who administer the round and its organizers
        (seen.flatMap(_._4) must beEmpty) and
          (seen.map(_._1).toSet === Set("rules", "files", "dq", "lines", "jurors", "stat", "preview")) and
          (seen.collect { case (_, who, "this round", _) => who }.toSet ===
            Set("admin", "root", "organizer", "admin-juror", "series-admin", "series-organizer"))
      }
    }

    "keep the Rounds page's filter on the Statistics item of each tab and the preview, which leads to the round's statistics: on the preview the header's Statistics tab's filter" in {
      testDbApp { app =>
        val c = phaseContest()
        val a = accounts(c)
        val r = roundDao.findById(roundIn(c, Phase.Open).getId).get
        // the whole filter: the round's own track (one the contest has: the bar of rounds drops any other), and the grouping
        val track  = services.RoundLineage.of(Round.findByContest(c.id), c.contest).keys(r.getId)
        val query  = Map("status" -> "active", "type" -> "binary", "track" -> track, "order" -> "newest", "group" -> "none")
        val filter = RoundsFilter.of(query.get)
        def params(url: String): Map[String, String] =
          url.split('?').drop(1).headOption.toSeq.flatMap(_.split('&')).map { kv =>
            val Array(k, v) = kv.split("=", 2)
            k -> URLDecoder.decode(v, StandardCharsets.UTF_8)
          }.toMap
        val preview = filter.addTo(s"/admin/rounds/${r.getId}/source/preview/${previewJob(c, r)}")
        val seen = for {
          who           <- Seq(a.admin, a.organizer)
          (page, path)  <- Seq(RoundOrigin.Rules, RoundOrigin.Review, RoundOrigin.Jurors, RoundOrigin.Stat)
                             .map(o => o.toString -> RoundOrigin.url(o, r, filter)) :+ ("preview" -> preview)
          result         = get(app, who, path)
          if status(result) == OK
        } yield {
          val doc  = Jsoup.parse(contentAsString(result))
          val href = Option(doc.selectFirst("#pages-menu #menu-statistics")).map(_.attr("href"))
          val tab  = Option(doc.selectFirst("#round-header-tab-stat")).map(_.attr("href"))
          (who.name, page, href.map(_.takeWhile(_ != '?')), href.map(params), Option.when(page == "preview")(href == tab))
        }
        (seen.size === 9) and forall(seen) { case (who, page, path, ps, sameAsTab) =>
          ((who, page, path, ps, sameAsTab) ===
            ((who, page, Some(s"/roundstat/${r.getId}"), Some(query), Option.when(page == "preview")(true))))
        }
      }
    }
  }
}
