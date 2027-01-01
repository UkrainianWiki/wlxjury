package db.scalikejdbc

import play.api.libs.json._
import scalikejdbc._

import java.nio.charset.StandardCharsets
import java.util.zip.CRC32

/** A round's settings saved (the maintainer's decision of 2026-11-25): a `contest_change` entry
  * ([[ContestChangeJdbc.RoundSettingKinds]], V114) with who (an account id, never an email) and, of
  * the settings ([[Fields]]) that changed, the old and new values as persisted: read before and
  * after the save in its transaction, under the round's lock, not taken from the form. A save that
  * changes nothing writes none; a save without an account (a job, a script) neither. Shown on the
  * round's statistics page and in the contest's change log.
  *
  * detail: `{"round": id, "number": n, "path": [[Path]], "changed": {field: {"from": old, "to": new}}}`;
  * a creation's `from` is null, and lists only the settings not left at their defaults. Values are
  * compared whole and stored short: ids, names, category titles, a text cut at [[MaxValueLength]]
  * code points; never lists of files. A cut text has its whole length and a short hash of it beside
  * it (`fromLength`, `fromHash`, `toLength`, `toHash`), and a list with a text cut the hash of the
  * whole list ([[valueHash]]), so two values that differ only past the cut still read as different.
  */
object RoundChanges {

  /** The request path that saved the change (the detail's `path`). */
  object Path {

    /** The round form's new round. */
    val Create = "create"

    /** The round form's edit of a round. */
    val Edit = "edit"

    /** The round form's "Re-apply filters" on a round held in review. */
    val Reapply = "reapply"

    /** The rounds list's (or a round page header's) start. */
    val Start = "start"

    /** The rounds list's (or a round page header's) stop. */
    val Stop = "stop"

    /** The rounds list's start of a round held by a job of its own (F11): saved for the job's end. */
    val StartDuringJob = "start_during_job"

    /** The rounds list's stop of a round held by a job of its own (F11): saved for the job's end. */
    val StopDuringJob = "stop_during_job"

    /** The round's jurors page ("Jurors and voting"): before its distribute, its jurors form's jurors per file, rating
      * and texts for the jurors (directions, coordinator note, deadline; the setup steps plan D2); once given out, the
      * page's save of those texts ([[controllers.RoundReviewController.saveTexts]]). The form's entry is written at
      * every Distribute, with the distribution ([[Distributed]]) as `extra`; older ones, and the texts' saves, have
      * none.
      */
    val Jurors = "jurors"

    /** "Jurors and voting"'s Rating section of a round given out ([[services.RoundService.saveRating]]): its vote type
      * and highest rate (the entry's `changed.rates`, from and to), file score rule, worst mark and criteria. Only a
      * round given out has the section, so an entry of this path with `changed.rates` is a change of a given-out
      * round's vote type or highest rate.
      */
    val Rating = "rating"

    /** "Distribute new files" on a cancelled creation: reinstated (`draft`). */
    val Reinstate = "reinstate"

    /** The job page's Cancel of a creation's job: the creation `cancelled`. */
    val Cancel = "cancel"

    /** R4's apply of a previewed source or filter change on a distributed round (`round_membership`): its entry is
      * written even when no setting changed (a new list), with the job, the preview and the counts
      * ([[record]]'s `extra`) and the admin's reason as its comment.
      */
    val SourceEdit = "source_edit"

    /** Root's Abandon of a source edit failed after saving its change, with no Retry possible: the change left
      * partly applied, the files it removed staying out ([[services.distribution.RoundMembershipService.abandon]]).
      */
    val SourceEditAbandoned = "source_edit_abandoned"

    /** R5's change of a running or stopped round's jurors per file (a `round_rebalance` quorum job, its "stop"): the
      * job and the preview's figures in the entry ([[record]]'s `extra`).
      */
    val Quorum = "quorum"

    /** Root's Abandon of a quorum change failed after saving the new N, with no Retry possible: the tasks left as the
      * job left them ([[services.distribution.RoundMembershipService.abandon]]).
      */
    val QuorumAbandoned = "quorum_abandoned"

    /** R4's apply ended out of date: the round changed since the preview, nothing changed (no setting in the entry;
      * the job, the preview and what changed in its detail, the admin's reason as its comment).
      */
    val SourceEditOutOfDate = "source_edit_out_of_date"

    /** A search for the round's files (a fill's `link` step) added files to the contest's files, by the round's "Also add
      * these files to the contest's files" (V123) or an add's extra files: what it actually added ([[ToContestAdded]]),
      * and the contest's switch to its own file list ([[ToContestOwnList]]), by the account that queued the search.
      */
    val ToContest = "to_contest"

    /** "Distribute new files" (or the round form's "Also give out the waiting files" alone) queued a distribution to
      * the round's jurors ([[services.RoundService.distributeNewFiles]]): what was asked ([[NewFilesAsked]]). A fill that only
      * finds files for review writes none.
      */
    val NewFiles = "new_files"

    /** A distribution whose start the round's log has ([[Jurors]]' `distributed`, [[NewFiles]]) ended: finished,
      * failed or cancelled ([[Ended]]), written by its job's own ending step.
      */
    val DistributionEnd = "distribution_end"

    /** A juror added to the round ([[Jury]]): an add's job (`round_rebalance`) at its first "stop", which writes the
      * juror's `round_user` row (the "Resume and give a fair share…" variant too: `restart`), or a round held in review
      * given the juror's row at once.
      */
    val JurorAdd = "juror_add"

    /** An add's job ended: finished, failed or cancelled ([[Ended]]). */
    val JurorAddEnd = "juror_add_end"

    /** A juror's unrated files reassigned ([[Jury]]): the reassign's job at its first "stop", which stops the juror. */
    val JurorReassign = "juror_reassign"

    /** A reassign's job ended: finished, failed or cancelled ([[Ended]]). */
    val JurorReassignEnd = "juror_reassign_end"

    /** A round's conflicts of interest being disqualified ([[Coi]]): a `round_conflicts` job's first "pause"
      * ([[services.distribution.RoundConflictsHandler]]), with the job, the files asked and where it was asked.
      */
    val CoiDisqualify = "coi_disqualify"

    /** A disqualify's job ended: finished, failed or cancelled ([[Ended]]), with its counts. */
    val CoiDisqualifyEnd = "coi_disqualify_end"

    /** A round's disqualified files being requalified ([[Coi]], with the reason code): as [[CoiDisqualify]]. */
    val CoiRequalify = "coi_requalify"

    /** A requalify's job ended: finished, failed or cancelled ([[Ended]]), with its counts. */
    val CoiRequalifyEnd = "coi_requalify_end"

    /** A juror paused by the jurors' table's Pause ([[Jury]]). */
    val JurorPause = "juror_pause"

    /** A juror resumed by the jurors' table's Resume ([[Jury]]). */
    val JurorResume = "juror_resume"

    val All: Seq[String] = Seq(Create, Edit, Reapply, Start, Stop, StartDuringJob, StopDuringJob, Jurors, Rating,
      Reinstate, Cancel, SourceEdit, SourceEditAbandoned,
      SourceEditOutOfDate, Quorum, QuorumAbandoned, ToContest, NewFiles, DistributionEnd, JurorAdd, JurorAddEnd,
      JurorReassign, JurorReassignEnd, JurorPause, JurorResume, CoiDisqualify, CoiDisqualifyEnd, CoiRequalify,
      CoiRequalifyEnd)
  }

  /** The track label (V115, round lineage slice A): its change is an entry of its own kind,
    * [[ContestChangeJdbc.RoundTrackChanged]] (§8.1), not part of the save's other entry.
    */
  val TrackField = "track"
  // (before Fields, which lists it: an object's vals are set in order)

  /** The round's stored "Also add these files to the contest's files" (V123). */
  val AlsoToContestField = "alsoToContest"

  /** The settings compared, in the order shown. */
  val Fields: Seq[String] = Seq(
    "name", "rates", "halfStar", "criteria", "averageRule", "worstMark",
    "previous", "prevSelectedBy", "prevRejectedBy", "prevRejectedMode", "prevMinAvgRate", "topImages", "topBinaryOrder",
    "category", "excludeCategory", "categoryClause", "regions", "monuments", "minImageSize", "minMpx", "mediaType",
    "specialNomination", "excludeRounds", "excludeCoi", "distribution", "active", "status", TrackField,
    // the directions, the coordinator note and the informational deadline (V119)
    "directions", "coordinatorNote", "deadline",
    // the upload-date rule as applied (V121): its mode, days and timezone
    "uploadDates",
    // "Also add these files to the contest's files" (V123, the workflow review's Q7a)
    AlsoToContestField)

  /** Left out of a creation's entry: every new round starts in the same state. */
  private val Lifecycle = Set("active", "status")

  /** A text value's longest stored length, in code points; longer ones are cut, ending in "…". */
  val MaxValueLength = 200

  /** The settings' values, by [[Fields]]' names. */
  type Snapshot = Map[String, JsValue]

  /** `text` cut to `max` code points (never inside a surrogate pair), ending in "…", if longer. */
  def cut(text: String, max: Int): String =
    if (text.codePointCount(0, text.length) <= max) text
    else text.substring(0, text.offsetByCodePoints(0, max - 1)) + "…"

  /** The text's CRC-32 as 8 hex digits: tells two cut values apart (a checksum, not a secret, so
    * no MessageDigest: `security.data.RawSqlSpec` keeps those to passwords and tokens).
    */
  def hash(text: String): String = {
    val crc = new CRC32()
    crc.update(text.getBytes(StandardCharsets.UTF_8))
    f"${crc.getValue}%08x"
  }

  /** A stored value's hash ([[hash]]): a text's of the text, any other value's (a list) of its JSON, so
    * a list `["A, B"]` and `["A", "B"]` differ though they read the same, comma-separated.
    */
  def valueHash(v: JsValue): String = v match {
    case JsString(t) => hash(t)
    case other       => hash(Json.stringify(other))
  }

  /** The round's settings as compared, whole: None and blank texts, and empty lists, are null. */
  def values(r: Round, criteria: Seq[String]): Snapshot = {
    def text(v: Option[String]): JsValue = v.map(_.trim).filter(_.nonEmpty).fold[JsValue](JsNull)(JsString(_))
    def number(v: Option[Int]): JsValue = v.fold[JsValue](JsNull)(JsNumber(_))
    def ids(v: Seq[Long]): JsValue = if (v.isEmpty) JsNull else JsArray(v.map(JsNumber(_)).toIndexedSeq)
    Map(
      "name" -> text(r.name),
      "rates" -> JsString(r.rates.name),
      "halfStar" -> JsBoolean(r.halfStar),
      "criteria" -> (if (criteria.isEmpty) JsNull else JsArray(criteria.map(JsString(_)).toIndexedSeq)),
      "averageRule" -> JsString(r.averageRule.param),
      "worstMark" -> JsBoolean(r.worstMark),
      "previous" -> ids(r.previousIds),
      "prevSelectedBy" -> number(r.prevSelectedBy),
      "prevRejectedBy" -> number(r.prevRejectedBy),
      "prevRejectedMode" -> JsString(r.prevRejectedMode.param),
      "prevMinAvgRate" -> r.prevMinAvgRate.fold[JsValue](JsNull)(JsNumber(_)),
      "topImages" -> number(r.topImages),
      "topBinaryOrder" -> r.topBinaryOrder.fold[JsValue](JsNull)(o => JsString(o.param)),
      "category" -> text(r.category),
      "excludeCategory" -> text(r.excludeCategory),
      "categoryClause" -> text(r.categoryClause),
      "regions" -> text(r.regions),
      "monuments" -> text(r.monuments),
      "minImageSize" -> number(r.minImageSize),
      "minMpx" -> number(r.minMpx),
      "mediaType" -> text(r.mediaType),
      "specialNomination" -> text(r.specialNomination),
      "excludeRounds" -> ids(r.excludeRounds),
      "excludeCoi" -> JsBoolean(r.excludeCoi),
      "distribution" -> JsNumber(r.distribution),
      "active" -> JsBoolean(r.active),
      "status" -> text(r.status),
      TrackField -> text(r.track),
      "directions" -> text(r.directions),
      "coordinatorNote" -> text(r.coordinatorNote),
      // a date as ISO 8601 (yyyy-MM-dd): no time, no timezone
      "deadline" -> r.deadline.fold[JsValue](JsNull)(d => JsString(d.toString)),
      "uploadDates" -> r.uploadWindow.fold[JsValue](JsNull)(w => JsString(w.describe)),
      AlsoToContestField -> JsBoolean(r.alsoToContest)
    )
  }

  /** A new round's settings, for a creation's entry: those that differ are listed (the rating always). */
  private lazy val Defaults: Snapshot = values(Round(None, 0, contestId = 0), Nil)

  /** The round's settings as persisted now, read in the caller's session (its transaction). */
  def snapshot(roundId: Long)(implicit session: DBSession): Option[(Round, Snapshot)] =
    Round.findById(roundId).map(r => r -> values(r, RoundCriterion.ofRound(roundId).map(_.fallbackName)))

  /** What changed from `before` to `after`, in [[Fields]]' order: (field, from, to). Without a
    * `before` (a creation), the settings not at their defaults, from null, the lifecycle left out.
    */
  def diff(before: Option[Snapshot], after: Snapshot): Seq[(String, JsValue, JsValue)] =
    before match {
      case Some(b) =>
        Fields.flatMap { f =>
          val (from, to) = (b.getOrElse(f, JsNull), after.getOrElse(f, JsNull))
          Option.when(from != to)((f, from, to))
        }
      case None =>
        Fields.filterNot(Lifecycle).flatMap { f =>
          val to = after.getOrElse(f, JsNull)
          Option.when(f == "rates" || to != Defaults.getOrElse(f, JsNull))((f, JsNull, to))
        }
    }

  /** A value as stored: a text cut ([[cut]]), with its whole length and hash under `side`Length and
    * `side`Hash if it was; a list's texts cut, each, with the whole list's hash ([[valueHash]]) under
    * `side`Hash if any was.
    */
  private def stored(side: String, v: JsValue): JsObject = v match {
    case JsString(t) if cut(t, MaxValueLength) != t =>
      Json.obj(side -> cut(t, MaxValueLength), s"${side}Length" -> t.codePointCount(0, t.length),
        s"${side}Hash" -> hash(t))
    case list @ JsArray(items) =>
      val short = JsArray(items.map {
        case JsString(t) => JsString(cut(t, MaxValueLength))
        case other       => other
      })
      if (short == list) Json.obj(side -> list) else Json.obj(side -> short, s"${side}Hash" -> valueHash(list))
    case other => Json.obj(side -> other)
  }

  /** The detail's key of how a top N was chosen (the cut picker, regional winners plan §10.4):
    * `services.CutPicker.basis`, beside a change of `topImages` only.
    */
  val TopImagesBasis = "topImagesBasis"

  /** The settings a cut is stored in (one control, decided 2026-11-26): a top N, or a rated source's
    * threshold. How it was chosen is kept beside a change of either.
    */
  val CutFields: Set[String] = Set("topImages", "prevMinAvgRate")

  /** The entry's detail: the values compared whole, stored short ([[stored]]); with a changed top N,
    * how it was chosen (`topImagesBasis`), if given.
    */
  def detail(round: Round, path: String, changes: Seq[(String, JsValue, JsValue)],
      topImagesBasis: Option[JsObject] = None): JsObject =
    Json.obj("round" -> round.getId, "number" -> round.number, "path" -> path,
      "changed" -> JsObject(changes.map { case (f, from, to) => f -> (stored("from", from) ++ stored("to", to)) })) ++
      topImagesBasis.filter(_ => changes.exists(c => CutFields(c._1))).fold(Json.obj())(b =>
        Json.obj(TopImagesBasis -> b))

  /** An action of the save that is no stored setting, as an entry's change (R6a: "Also add these files to the
    * contest's files", [[ToContestFields]]): from nothing to yes.
    */
  def action(field: String): (String, JsValue, JsValue) = (field, JsNull, JsBoolean(true))

  /** The change log's names of R6a's choices: a list source's files (entries written before V123 made it the round's
    * setting, [[AlsoToContestField]]), and an add's extra files, also added to the contest's files.
    */
  val ToContestFields: Seq[String] = Seq("listToContest", "extrasToContest")

  /** A [[Path.ToContest]] entry's results (Q7b, Q9): the files the search actually added to the contest's files (a
    * number), and, when the contest switched to its own file list for them, what it copied (`{"from": title or null,
    * "copied": n}`). Shown with their values only, never "from → to" ([[ResultFields]]).
    */
  val ToContestAdded = "toContestAdded"
  val ToContestOwnList = "toContestOwnList"

  /** Entry fields that are results, not settings changed: shown as their value only. */
  val ResultFields: Set[String] = Set(ToContestAdded, ToContestOwnList)

  /** A [[Path.ToContest]] entry's changes: `added` files, and the switch to the contest's own list (the category it
    * copied, if any, and how many files), if it switched.
    */
  def toContestResult(added: Long, ownList: Option[(Option[String], Long)]): Seq[(String, JsValue, JsValue)] =
    Seq((ToContestAdded, JsNull, JsNumber(added))) ++ ownList.map { case (from, copied) =>
      (ToContestOwnList, JsNull, Json.obj("from" -> from, "copied" -> copied))
    }

  /** A [[Path.Jurors]] entry's key of the distribution its Distribute queued (`{"jurors": n, "perFile": n, "atSetup":
    * bool, "settings": {field: {"to": value}}}`), written whether or not a setting changed: entries of that path written
    * before it have none, and read as before (`round_changed`).
    */
  val Distributed = "distributed"

  /** The [[Distributed]] object's key of the settings stated at the round's first distribute ([[chosenAtSetup]]). */
  val DistributedSettings = "settings"

  /** A jurors form's distribution ([[Distributed]]), as `record`'s `extra`: the jurors the round's files go to, the
    * jurors per file (0: every juror gets every file), whether it is the round's first distribute (its setup), whose
    * settings were first chosen on that form, and at that first distribute those settings as chosen ([[chosenAtSetup]],
    * stored short as a change's `to`), changed or kept: they read as chosen, never as changed from a new round's
    * placeholders ([[views.RoundChangeText]]).
    */
  def distributed(jurors: Int, perFile: Int, atSetup: Boolean, chosen: Seq[(String, JsValue)] = Nil): JsObject =
    Json.obj(Distributed -> (Json.obj("jurors" -> jurors, "perFile" -> perFile, "atSetup" -> atSetup) ++
      (if (chosen.isEmpty) Json.obj()
       else Json.obj(DistributedSettings -> JsObject(chosen.map { case (f, v) => f -> stored("to", v) })))))

  /** The jurors form's rating settings of `round` (its settings `after` the distribute's writes) that apply to it, as
    * stated at its first distribute: the rating type; for a rating also its file score, and its criteria, or without
    * criteria its worst mark (a worst mark is a rating's without criteria: `EditRound.WorstMarkRatedOnly`).
    */
  def chosenAtSetup(round: Round, after: Snapshot): Seq[(String, JsValue)] = {
    def of(f: String) = f -> after.getOrElse(f, JsNull)
    val criteria = after.getOrElse("criteria", JsNull)
    Seq(of("rates")) ++
      (if (!round.isRated) Nil
       else Seq(of("averageRule")) :+ (if (criteria == JsNull) of("worstMark") else of("criteria")))
  }

  /** The jury's change of a [[Path.JurorAdd]], [[Path.JurorReassign]], [[Path.JurorPause]] or [[Path.JurorResume]]
    * entry (`{"juror": id, ...}`): accounts by their ids only, never a name or an email (the page names them).
    */
  val Jury = "jury"

  /** A [[Path.CoiDisqualify]] or [[Path.CoiRequalify]] entry's object of what was asked (`{"asked": n, "source":
    * "form" | "tab", "reason": code}`): how many files, where the admin asked, a requalify's reason code. Never a file
    * list (the round's history, `round_image_event`, has the files).
    */
  val Coi = "coi"

  /** A [[Coi]] object. */
  def coi(asked: Long, source: String, reason: Option[String]): JsObject =
    Json.obj(
      Coi -> (Json.obj("asked" -> asked, "source" -> source) ++ reason.fold(Json.obj())(r => Json.obj("reason" -> r))))

  /** A [[Path.NewFiles]] entry's object of what was asked (`{"files": true}` the round's new matching files, `"listed":
    * n` files of a pasted list, `"waiting": true` the files waiting for a juror also given out).
    */
  val NewFilesAsked = "newFiles"

  /** An end entry's object ([[Path.DistributionEnd]], [[Path.JurorAddEnd]], [[Path.JurorReassignEnd]]): `outcome`
    * ([[Outcome]]) and what the job knows without a new scan: a distribution's files given out and its jurors (and the
    * waiting files it gave out), an add's files given, a reassign's files moved, left waiting or removed; a failure's
    * reference (the one its job error carries, never an exception's text); an add's or a reassign's juror (an id).
    */
  val Ended = "ended"

  object Outcome {
    val Finished = "finished"
    val Failed = "failed"
    val Cancelled = "cancelled"
    val All: Seq[String] = Seq(Finished, Failed, Cancelled)
  }

  /** The jury's change ([[Jury]]): the juror's account id and the change's other accounts' ids (an add's donors, a
    * reassign's receivers), or flags (`restart`, `toAll`).
    */
  def jury(juror: Long, more: JsObject = Json.obj()): JsObject = Json.obj(Jury -> (Json.obj("juror" -> juror) ++ more))

  /** An end's object ([[Ended]]): its outcome and `more`. */
  def ended(outcome: String, more: JsObject = Json.obj()): JsObject = {
    require(Outcome.All.contains(outcome), "unknown outcome")
    Json.obj(Ended -> (Json.obj("outcome" -> outcome) ++ more))
  }

  /** A job's id as an entry keeps it (`job`), beside what it did. */
  def job(id: Long): JsObject = Json.obj("job" -> id)

  /** Writes an entry of something the round's settings don't hold (a distribution's start or end, the jury's change:
    * `extra`) on [[ContestChangeJdbc.RoundChanged]] and `path`, by `actorId` (none without one): its id. In the caller's
    * transaction, which holds the round's lock (`contest_change` after the round, db practices §7.1); no read.
    */
  def event(round: Round, actorId: Option[Long], path: String, extra: JsObject)(
      implicit session: DBSession): Option[Long] = {
    require(Path.All.contains(path), "unknown round change path")
    actorId.map(actor =>
      ContestChangeJdbc.create(Some(round.contestId), None, actor, ContestChangeJdbc.RoundChanged,
        detail = detail(round, path, Nil) ++ extra))
  }

  /** Writes the entry, if anything changed and an account did it: its id. A changed track label is
    * an entry of its own ([[ContestChangeJdbc.RoundTrackChanged]], with the same path), after the
    * entry of the other settings, if any: the id of the first written.
    */
  def record(kind: String, before: Option[Snapshot], round: Round, after: Snapshot, actorId: Option[Long], path: String,
      topImagesBasis: Option[JsObject] = None, extra: JsObject = Json.obj(), comment: Option[String] = None,
      actions: Seq[(String, JsValue, JsValue)] = Nil)(implicit
      session: DBSession): Option[Long] = {
    require(ContestChangeJdbc.RoundSettingKinds.contains(kind) && kind != ContestChangeJdbc.RoundTrackChanged,
      "not a round settings kind")
    require(Path.All.contains(path), "unknown round change path")
    // `actions` (the save's choices that are no stored setting, R6a [[action]]) as changes of the main entry
    val (track, others) = (diff(before, after) ++ actions).partition(_._1 == TrackField)
    // `extra` (what the change did besides its settings, R4) writes the main entry even with no setting changed
    def write(k: String, changes: Seq[(String, JsValue, JsValue)], more: JsObject = Json.obj(),
        text: Option[String] = None) =
      actorId.filter(_ => changes.nonEmpty || more.fields.nonEmpty).map { actor =>
        ContestChangeJdbc.create(Some(round.contestId), None, actor, k,
          detail = detail(round, path, changes, topImagesBasis) ++ more, comment = text)
      }
    val main = write(kind, others, extra, comment)
    val label = write(ContestChangeJdbc.RoundTrackChanged, track)
    main.orElse(label)
  }

  /** `writes`, with the round's settings read before and after them in the caller's transaction,
    * and an entry of what they changed ([[record]]). The caller holds the round's lock. An
    * exception from `writes` rolls the entry back with them.
    */
  def logged[A](roundId: Long, actorId: Option[Long], kind: String, path: String,
      topImagesBasis: Option[JsObject] = None, extra: JsObject = Json.obj(), comment: Option[String] = None,
      actions: Seq[(String, JsValue, JsValue)] = Nil)(writes: => A)(implicit session: DBSession): A = {
    val before = actorId.flatMap(_ => snapshot(roundId))
    val result = writes
    for (b <- before; (round, after) <- snapshot(roundId))
      record(kind, Some(b._2), round, after, actorId, path, topImagesBasis, extra, comment, actions)
    result
  }

  /** A new round's entry ([[ContestChangeJdbc.RoundCreated]]): its settings, read in the creating
    * transaction.
    */
  def recordCreated(roundId: Long, actorId: Option[Long], topImagesBasis: Option[JsObject] = None,
      actions: Seq[(String, JsValue, JsValue)] = Nil)(implicit session: DBSession): Option[Long] =
    actorId.flatMap { _ =>
      snapshot(roundId).flatMap { case (round, after) =>
        record(ContestChangeJdbc.RoundCreated, None, round, after, actorId, Path.Create, topImagesBasis,
          actions = actions)
      }
    }
}
