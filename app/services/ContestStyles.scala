package services

import controllers.Style
import db.scalikejdbc.{ContestJuryJdbc, PoolTxRunner, Series, SeriesJdbc}
import services.series.SeriesIdentity
import ua.org.wikimedia.wlx.jury.ContestJury

/** A contest's colour set, "As the contest" (docs/plans/2026-12-10-contest-themes.md, D1, "Which
  * colours a page shows"): derived, set by nobody. The type is the contest's series' `contest_type`
  * if it is in a series that has one, else [[SeriesIdentity.typeOf]] (its campaign's type, else its
  * name's); `wle` gives Spring, `wlm` Autumn, any other type or none Wikimedia Codex
  * ([[Style.ofContestType]]). A contest saved with a new name or campaign, or put in a series,
  * shows its new set on the next page.
  */
object ContestStyles {

  /** The set of `contest`, in `series` (its series, if it has one). */
  def of(contest: ContestJury, series: Option[Series]): Style =
    Style.ofContestType(series.flatMap(_.contestType).orElse(SeriesIdentity.typeOf(contest).map(_.code)))

  /** The set of the contest of this id, in one read (the request's own, before its action: Secured.styled): the contest
    * by primary key, and its series if it has one; Codex for a contest that doesn't exist.
    */
  def byId(contestId: Long): Style =
    PoolTxRunner.read { implicit s =>
      ContestJuryJdbc.findById(contestId).fold(Style.Default)(c => of(c, c.seriesId.flatMap(SeriesJdbc.findById(_))))
    }
}
