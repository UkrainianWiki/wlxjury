package db.scalikejdbc

import scalikejdbc._

import java.time.Instant

/** A round's latest change of its rating after it was given out (docs/plans/2026-12-04-jurors-and-voting.md, task
  * 8b): what the jurors' notice says on the round's galleries (`GalleryController.galleryOf`), its one caller. The vote
  * path never reads it: every vote names its page's rating, compared under the vote's gate ([[Round.voteGate]]), and a
  * request that names none is refused (the maintainer's decision of 2026-12-05). Nothing else may know how the change
  * is found: the caller takes [[latest]]'s answer only.
  */
object RoundRatingChanges {

  /** A change of the round's vote type or highest rate (`Rates`), when it was saved. A side is None only for a rating
    * name no longer known (`Round.rates`' names, as the change log stores them).
    */
  final case class Change(at: Instant, from: Option[Rates], to: Option[Rates])

  /** How many of the contest's newest change-log entries [[latest]] reads (the contest's entries of every kind: the
    * round's settings, its jurors' stops and starts, root's changes of the contest).
    */
  val RecentEntries = 200

  /** The latest rating change of the round `roundId` of contest `contestId` (from the round the page has: no read of
    * the round here): the change-log entry that "Jurors and voting"'s Rating section writes for a round given out
    * (`RoundService.saveRating`: kind `round_changed`, path [[RoundChanges.Path.Rating]], with
    * `changed.rates`); only a round given out has that section, so such an entry is a change made after the round was
    * given out. A change of the score rule, worst mark or criteria alone has no `changed.rates` and is none.
    *
    * '''Its limit:''' one read of the contest's [[RecentEntries]] newest entries, backwards on
    * `contest_change_contest_idx (contest_id, id)` (V109), whatever their kind; the entry's kind, round and path are in
    * its row and its JSON, which no index has, so nothing tighter to the round is possible without a schema change. A
    * change older than those entries is not found: a juror with no cast vote then gets no notice (the maintainer's
    * decision of 2026-12-05: no column on the round; the limit concerns the notice only). A vote never reads this: it
    * is compared with the round's own `rates`.
    */
  def latest(roundId: Long, contestId: Long)(implicit session: DBSession): Option[Change] =
    sql"""SELECT UNIX_TIMESTAMP(recent.created_at), JSON_UNQUOTE(JSON_EXTRACT(recent.detail, '$$.changed.rates.from')),
                 JSON_UNQUOTE(JSON_EXTRACT(recent.detail, '$$.changed.rates.to'))
          FROM (SELECT id, kind, detail, created_at FROM contest_change WHERE contest_id = $contestId
                ORDER BY id DESC LIMIT $RecentEntries) recent
          WHERE recent.kind = ${ContestChangeJdbc.RoundChanged} AND JSON_EXTRACT(recent.detail, '$$.round') = $roundId
            AND JSON_UNQUOTE(JSON_EXTRACT(recent.detail, '$$.path')) = ${RoundChanges.Path.Rating}
            AND JSON_EXTRACT(recent.detail, '$$.changed.rates') IS NOT NULL
          ORDER BY recent.id DESC LIMIT 1"""
      .map(rs => Change(DbTime.fromEpochSeconds(rs.bigDecimal(1)), rates(rs.stringOpt(2)), rates(rs.stringOpt(3))))
      .single()

  /** A rating by its name in the change log. */
  private def rates(name: Option[String]): Option[Rates] = name.flatMap(n => Round.rates.find(_.name == n))
}
