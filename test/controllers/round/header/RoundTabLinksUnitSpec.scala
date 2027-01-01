package controllers
package round.header

import controllers.RoundsFilter.{Kind, Order, Status}
import db.scalikejdbc.{Round, User}
import flow.{MenuTab, Phase, RoundMenuRule, TabState, Viewer}
import org.specs2.mutable.Specification
import play.api.test.FakeRequest
import services.RoundLineage
import ua.org.wikimedia.wlx.jury.ContestJury

/** The Rounds page's filter carried on the links between a round's pages, as values, without the app or the database:
  * the header's tabs ([[RoundHeader.url]], [[RoundHeader.tabsOf]] through [[RoundHeader.of]] and [[RoundHeader.row]]) and
  * the bar of rounds with its top-bar menus ([[RoundFrame.tabUrl]], [[RoundFrame.bar]] through [[RoundFrame.of]]). Every
  * tab of `flow.MenuTab`, for every viewer and phase of `flow.RoundMenuRule`, with every shape of the filter: each link
  * is its tab's page with the whole filter and nothing else, and the filter a page reads back from it
  * ([[RoundOrigin.filterOf]]; Statistics and Matching files read it with `RoundsFilter.fromRequest`, the same for a
  * GET) is the one carried.
  *
  * That the templates render these values is each call site's own check: the header's tabs `RoundHeaderViewSpec`,
  * `RoundRulesPageSpec` (every tab's page) and `RoundRulesPageReadSpec` (File rules itself), the Rounds row's menu
  * `RoundsFilterReadSpec`, the bar and its menus `RoundFrameReadSpec` and `RoundFrameSpec` (a track the contest has).
  */
class RoundTabLinksUnitSpec extends Specification {
  sequential

  private val ContestId = 3L
  private val contest = ContestJury(Some(ContestId), "WLM", 2026, "Ukraine", None)

  private def round(id: Long, active: Boolean, track: Option[String], rated: Boolean = false) =
    Round(Some(id), id, Some(s"R$id"), contestId = ContestId, active = active, track = track,
      rates = if (rated) Round.rateRounds.head else Round.binaryRound)

  private val open = round(7, active = true, Some("Quality"), rated = true)
  private val stopped = round(5, active = false, Some("Quality"))
  private val other = round(9, active = true, Some("Main"))
  private val rounds = Seq(stopped, open, other)

  /** Each tab's page, by its reverse route: what a tab's link must lead to, whoever follows it. */
  private def page(tab: MenuTab, r: Round): String = tab match {
    case MenuTab.Rules      => routes.RoundController.rules(r.getId).url
    case MenuTab.Files      => routes.RoundReviewController.files(r.getId).url
    case MenuTab.Jurors     => routes.RoundReviewController.jurors(r.getId).url
    case MenuTab.Statistics => routes.RoundController.roundStat(r.getId).url
  }

  /** A track key that needs encoding in a query: reserved characters, a space, a percent sign and a non-ASCII letter. */
  private val Encoded = "label:Main & co/ü #1+2=3%"

  /** Every shape of the filter a viewer can choose: each field alone, any two, all of them, none. */
  private val filters: Seq[RoundsFilter] = for {
    s <- Status.values
    k <- Kind.values
    o <- Order.values
    t <- Seq(None, Some("label:Quality"), Some(Encoded))
    g <- Seq(None, Some(true), Some(false))
  } yield RoundsFilter(s, k, o, t, g)

  private val ParamNames = Set(RoundsFilter.StatusParam, RoundsFilter.TypeParam, RoundsFilter.TrackParam,
    RoundsFilter.OrderParam, RoundsFilter.GroupParam)

  private def request(url: String) = FakeRequest("GET", url)

  /** The filter the page the link opens reads, as its controller reads it. */
  private def readBack(url: String): RoundsFilter = RoundOrigin.filterOf(request(url))

  private def path(url: String): String = url.takeWhile(_ != '?')

  /** What is wrong with `url` as `tab`'s link of `r` with `filter`, if anything. */
  private def problems(where: String, url: String, tab: MenuTab, r: Round, filter: RoundsFilter): Seq[String] =
    Seq(
      Option.when(path(url) != page(tab, r))(s"$where: $url is not ${page(tab, r)}"),
      Option.when(readBack(url) != filter.copy(trackOf = Map.empty))(s"$where: $url reads back ${readBack(url)}"),
      Option.when(!request(url).queryString.keySet.subsetOf(ParamNames))(s"$where: $url carries more than the filter"),
      Option.when(url.contains('#'))(s"$where: $url has a fragment")
    ).flatten

  "RoundHeader.url and RoundFrame.tabUrl" should {

    "lead each tab to its page with the whole filter, for those who administer the round and those who don't" in {
      val seen = for {
        tab <- MenuTab.all
        administers <- Seq(true, false)
        f <- filters
        url = RoundHeader.url(tab, open, administers, f)
        p <- problems(s"${tab.id}, administers $administers", url, tab, open, f) ++
          Option.when(url != RoundFrame.tabUrl(tab, open, f))(s"${tab.id}: the header's $url, the bar's other")
      } yield p
      (filters.size === 243) and (seen.distinct.take(20) must beEmpty)
    }

    "be the bare page with the default filter, and keep the params' order and encoding with all of it" in {
      val all = RoundsFilter(Status.Active, Kind.Rated, Order.Newest, Some(Encoded), Some(true))
      (MenuTab.all.map(RoundFrame.tabUrl(_, open, RoundsFilter.Default)) === MenuTab.all.map(page(_, open))) and
        (RoundFrame.tabUrl(MenuTab.Files, open, all) ===
          "/admin/rounds/7/files?status=active&type=rated&track=label%3AMain+%26+co%2F%C3%BC+%231%2B2%3D3%25" +
          "&order=newest&group=track") and
        (RoundFrame.tabUrl(MenuTab.Statistics, open, RoundsFilter.Default.withGroup(Some(false))) ===
          "/roundstat/7?group=none")
    }

    "carry the filter as a page reads it: a track's spaces trimmed, an empty one none, the contest's tracks not at all" in {
      val lineage = RoundLineage.of(rounds, contest)
      val spaced = RoundsFilter.Default.withTrack(Some(" label:Quality "))
      (readBack(RoundFrame.tabUrl(MenuTab.Jurors, open, spaced)) === spaced.withTrack(Some("label:Quality"))) and
        (readBack(RoundFrame.tabUrl(MenuTab.Jurors, open, RoundsFilter.Default.withTrack(Some("")))) ===
          RoundsFilter.Default) and
        (lineage.keys must not(beEmpty)) and
        (RoundFrame.tabUrl(MenuTab.Rules, open, RoundsFilter.Default.withLineage(lineage)) === page(MenuTab.Rules, open))
    }
  }

  "the header's tabs" should {

    val reading = (phase: Phase) => RoundPhases.Reading(phase, None, None, None)
    val f = RoundsFilter(Status.Inactive, Kind.Binary, Order.ActiveFirst, Some(Encoded), Some(false))

    "be links with the filter exactly where the menu opens them, on every page and for every viewer and phase; else none" in {
      val seen = for {
        phase <- Phase.all
        viewer <- Viewer.all
        menu <- RoundMenuRule.of(phase, viewer).toSeq
        here <- MenuTab.all
        origin <- None +: RoundOrigin.values.map(Some(_))
        header <- RoundHeader.of(open, viewer, reading(phase), None, here, origin, f).toSeq
        tab <- header.tabs
        state = menu.collectFirst { case (t, s) if t == tab.tab => s }
        where = s"${phase.id}, ${viewer.id}, on ${here.id} from ${origin.map(_.name)}, ${tab.tab.id}"
        p <- (state, tab.url) match {
          case (Some(TabState.Open), Some(url)) => problems(where, url, tab.tab, open, f)
          case (Some(TabState.Open), None)      => Seq(s"$where: open, no link")
          case (_, Some(url))                   => Seq(s"$where: $state, yet a link $url")
          case (_, None)                        => Nil
        }
      } yield p
      val shown = for {
        phase <- Phase.all
        viewer <- Viewer.all
        h <- RoundHeader.of(open, viewer, reading(phase), None, MenuTab.Rules, None, f).toSeq
        t <- h.tabs
      } yield t
      // not by seeing nothing: every tab is a link somewhere, and some tab is text somewhere
      (shown.filter(_.url.isDefined).map(_.tab).toSet === MenuTab.all.toSet) and
        (shown.exists(_.url.isEmpty) must beTrue) and
        (seen.distinct.take(20) must beEmpty)
    }

    "be the same links in the Rounds row's menu as in the round's own header" in {
      val seen = for {
        phase <- Phase.all
        viewer <- Viewer.all
        row <- RoundHeader.row(open, phase, viewer, f).toSeq
        header <-
          RoundHeader.of(open, viewer, reading(phase), None, MenuTab.Statistics, Some(RoundOrigin.Stat), f).toSeq
        if row.tabs.map(t => t.tab -> t.url) != header.tabs.map(t => t.tab -> t.url)
      } yield s"${phase.id}, ${viewer.id}: ${row.tabs.map(_.url)} vs ${header.tabs.map(_.url)}"
      (Phase.all.flatMap(RoundHeader.row(open, _, Viewer.Admin, f)) must not(beEmpty)) and (seen.distinct.take(
        20) must beEmpty)
    }

    "be no link on the new-round form, whatever the filter" in {
      RoundHeader.forNewRound(f).tabs.flatMap(_.url) must beEmpty
    }
  }

  "the bar of rounds and its menus" should {

    val admin = User("Admin", "admin@example.org", roles = Set(User.ADMIN_ROLE), contestId = Some(ContestId))
    val juror = User("Juror", "juror@example.org", roles = Set(User.JURY_ROLE), contestId = Some(ContestId))
    val lineage = RoundLineage.of(rounds, contest)
    val quality = lineage.keys(open.getId)
    def frame(here: MenuTab, user: User, filter: RoundsFilter) = {
      val header = RoundHeader.of(open, Viewer.Admin, RoundPhases.Reading(Phase.Open, None, None, None), None, here,
        Some(RoundHeader.originOf(here, administers = true)), filter).get
      RoundFrame.of(header, user, open, rounds, Some(lineage), filter, None, RoundFrame.Width.Full)
    }

    "lead each round of the bar to the same tab of it, and each menu's item to the round it opens, with the whole filter; a track the contest has kept" in {
      val f = RoundsFilter(Status.All, Kind.All, Order.Newest, Some(quality), Some(true))
      val seen = for {
        here <- MenuTab.all
        fr = frame(here, admin, f)
        tabs <- fr.rounds.toSeq
        bar <- fr.bar.toSeq
        links = tabs.rounds.map(r => r -> tabs.url(r)) ++
          Seq(Status.Inactive, Status.Active).map(s => bar.filter.withStatus(s)).map(g =>
            g.statRound(open, rounds) -> bar.url(g))
        (r, url) <- links
        // the menus' items carry their own choice of the filter
        carried = RoundsFilter.of(request(url).getQueryString)
        p <- problems(s"${here.id}, round ${r.getId}", url, here, r, carried) ++
          Option.when(carried.copy(status = f.status) != f.copy(trackOf = Map.empty))(
            s"${here.id}: $url drops the filter")
      } yield p
      // the bar lists the track's two rounds; Inactive opens the stopped one, this one being active
      (frame(MenuTab.Files, admin, f).rounds.map(_.rounds.map(_.getId)) must beSome(Seq(open.getId, stopped.getId))) and
        (frame(MenuTab.Files, admin, f).bar.map(b => path(b.url(b.filter.withStatus(Status.Inactive)))) must
          beSome(page(MenuTab.Files, stopped))) and (seen.distinct.take(20) must beEmpty)
    }

    "leave out of its links a track the contest doesn't have, the rest of the filter kept" in {
      val f = RoundsFilter.Default.withKind(Kind.Binary).withTrack(Some("label:Nowhere"))
      val links = MenuTab.all.flatMap(t => frame(t, admin, f).rounds.toSeq.flatMap(b => b.rounds.map(b.url)))
      (links must not(beEmpty)) and
        forall(links)(url => readBack(url) === RoundsFilter.Default.withKind(Kind.Binary))
    }

    "be there only for a viewer who sees the round's organisation information" in {
      (frame(MenuTab.Statistics, juror, RoundsFilter.Default).rounds must beNone) and
        (frame(MenuTab.Statistics, juror, RoundsFilter.Default).bar must beNone) and
        (frame(MenuTab.Statistics, admin, RoundsFilter.Default).rounds must beSome)
    }
  }
}
