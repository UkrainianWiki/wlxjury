package views

import db.scalikejdbc.{ContestChange, MediaType, Round, RoundChanges}
import org.intracer.wmua.{AverageRule, BinaryOrder, RejectedMode}
import play.api.i18n.Messages
import play.api.libs.json._

/** How a round's settings entry ([[RoundChanges]]) reads on the round's statistics page and in the
  * contest's change log: each changed setting by its label, "old → new", in [[RoundChanges.Fields]]'
  * order; a setting this binary doesn't know (an entry of a later one) by its stored name. Codes
  * (status, rating, score rule, rejected files, top-N order, media type) are stored as they are and
  * shown in the viewer's language by the keys the other pages use; an unknown code as it is. A value
  * longer than [[Shown]] characters is cut, its whole stored text in the item's title; two values
  * that read the same although they differ (cut past the stored length, or lists whose texts hold
  * commas) get their hashes, of the stored values (never of the text shown).
  */
object RoundChangeText {

  /** One changed setting as shown: its stored name, label, and old and new values (full and cut). */
  final case class Item(field: String, label: String, from: Option[String], to: String, fromFull: Option[String],
      toFull: String, note: Option[String] = None) {
    /** Whether a value is cut: the item then has a title with the whole text. */
    def cut: Boolean = from != fromFull || to != toFull
    def title: String = fromFull.fold(toFull)(f => s"$f → $toFull")
  }

  val Shown = 60

  /** The label of a setting: its message, else its stored name. */
  def label(field: String)(implicit messages: Messages): String = {
    val key = "round.change.field." + field
    if (messages.isDefinedAt(key)) messages(key) else field
  }

  private def known(key: String, code: String)(implicit messages: Messages): String =
    if (messages.isDefinedAt(key)) messages(key) else code

  /** A setting's code in the viewer's language, by the key the other pages show it with. */
  def code(field: String, code: String)(implicit messages: Messages): String = field match {
    case "status"           => known(s"health.status.$code", code)
    case "rates"            => Round.rates.find(_.name == code).fold(code)(RatingType.label)
    case "averageRule"      => AverageRule.parse(code).fold(code)(r => known(r.messageKey, code))
    case "prevRejectedMode" => RejectedMode.parse(code).fold(code)(m => known(m.messageKey, code))
    case "topBinaryOrder"   => BinaryOrder.parse(code).fold(code)(o => known(o.messageKey, code))
    case "mediaType"        => if (MediaType.mediaTypes.contains(code)) known(code, code) else code
    case RoundChanges.TrackField => if (code == services.RoundLineage.MainLabel) messages("round.track.main") else code
    case _                  => code
  }

  /** A stored value as text: none "—", yes/no, a code translated ([[code]]), a list comma-separated; a
    * [[RoundChanges.ToContestOwnList]] result as the sentence Q9 decided ("the contest now uses its own file list (N
    * files copied from Category:…)").
    */
  def value(field: String, v: JsValue)(implicit messages: Messages): String = v match {
    case o: JsObject if field == RoundChanges.ToContestOwnList =>
      ownList((o \ "from").asOpt[String], (o \ "copied").asOpt[Long].getOrElse(0L))
    case JsNull | JsString("") => "—"
    case JsBoolean(b)          => messages(if (b) "yes" else "no")
    case JsString(s)           => code(field, s)
    case JsNumber(n)           => n.bigDecimal.stripTrailingZeros.toPlainString
    case JsArray(items)        => if (items.isEmpty) "—" else items.map(value(field, _)).mkString(", ")
    case other                 => Json.stringify(other)
  }

  private def short(text: String): String = RoundChanges.cut(text, Shown)

  /** The contest's switch to its own file list (Q9): "the contest now uses its own file list (N files copied from
    * Category:…)", or, for a contest that had none, "the contest now has its own file list".
    */
  def ownList(from: Option[String], copied: Long)(implicit messages: Messages): String =
    from.fold(messages("round.to.contest.own.list.new"))(title => messages("round.to.contest.own.list", copied, title))

  /** How a top N was chosen, from the entry's `topImagesBasis` (the cut picker): its candidate cut's
    * reasons, or "chosen from the list"; a candidate cut without its reasons for a viewer who doesn't see its
    * scores ([[withoutScores]]). Only the picker's own message keys are read.
    */
  def basis(b: JsObject)(implicit messages: Messages): String = {
    def own(msg: services.TopNCandidates.Msg): Option[services.TopNCandidates.Msg] =
      Option.when(msg.key.startsWith("top.n."))(msg.copy(args = msg.args.map {
        case m: services.TopNCandidates.Msg => own(m).fold[Any]("")(services.CutPicker.text)
        case other => other
      }))
    val reasons = (b \ "reasons").asOpt[Seq[JsValue]].getOrElse(Nil).flatMap(services.CutPicker.fromJson).flatMap(own)
    val candidate = (b \ "how").asOpt[String].contains(services.CutPicker.HowCandidate)
    val how =
      if (candidate && (b \ ScoresHidden).asOpt[Boolean].contains(true)) messages("top.n.basis.candidate.unshown")
      else if (candidate && reasons.nonEmpty)
        messages("top.n.basis.candidate", reasons.map(services.CutPicker.text).mkString("; "))
      else messages("top.n.basis.list")
    // kept as a threshold: the files it took when saved first
    (b \ "threshold").toOption.flatMap(_ => (b \ "chosen").asOpt[Int])
      .fold(how)(n => messages("top.n.basis.threshold", n) + "; " + how)
  }

  /** The mark [[withoutScores]] leaves in an entry's `topImagesBasis`. */
  val ScoresHidden = "scoresHidden"

  /** `c` without the scores of how its cut was chosen (the review of #372): its `topImagesBasis`'s candidate reasons
    * (scores and their drops) and rank key go, marked [[ScoresHidden]], for a viewer who sees only their own votes
    * in a previous round the cut ranked (controllers.RoundController.withVisibleScores); the entry, what changed and
    * that it was a candidate cut stay.
    */
  def withoutScores(c: ContestChange): ContestChange =
    (c.detail \ RoundChanges.TopImagesBasis).asOpt[JsObject].fold(c)(b => c.copy(detail = c.detail +
      (RoundChanges.TopImagesBasis -> ((b - "reasons" - "key") + (ScoresHidden -> JsBoolean(true))))))

  /** The entry's changed settings, known ones first in their order; a creation's without "from". A jurors form's
    * distribution ([[distribution]]) first says its jurors and jurors per file (the latter, if it changed, as its
    * change); at the round's setup (its first distribute) it then states its rating settings, changed or kept, and its
    * settings read as chosen, without "from", since the round's values before it were a new round's placeholders,
    * never chosen (a yes/no rating, the default score rule).
    */
  def items(c: ContestChange, names: Map[Long, String] = Map.empty)(implicit messages: Messages): Seq[Item] =
    eventItems(c, names) ++ settingItems(c)

  private def settingItems(c: ContestChange)(implicit messages: Messages): Seq[Item] = {
    val changed = (c.detail \ "changed").asOpt[JsObject].getOrElse(Json.obj())
    val dist = distribution(c)
    // the settings a first distribute states as chosen, changed or kept (RoundChanges.chosenAtSetup)
    val stated = dist.flatMap(d => (d \ RoundChanges.DistributedSettings).asOpt[JsObject]).getOrElse(Json.obj())
    val statedFields = RoundChanges.Fields.filter(stated.keys.contains)
    val known = RoundChanges.Fields.filter(changed.keys.contains)
    // a distribution's jurors per file is said first, with its jurors, then the settings it states
    val order = (known ++ changed.keys.toSeq.filterNot(RoundChanges.Fields.contains).sorted)
      .filterNot(f => (dist.isDefined && f == PerFileField) || stated.keys.contains(f))
    val created = c.kind == db.scalikejdbc.ContestChangeJdbc.RoundCreated
    val asChosen = created || dist.exists(d => (d \ "atSetup").asOpt[Boolean].contains(true))
    val basisJson = (c.detail \ RoundChanges.TopImagesBasis).asOpt[JsObject]
    val topBasis = basisJson.map(basis)
    // beside the setting the cut is kept in: its threshold, or its top N
    val basisField = if (basisJson.exists(b => (b \ "threshold").toOption.isDefined)) "prevMinAvgRate" else "topImages"
    val settings = order.map { f =>
      val entry = changed \ f
      // a result (what a search added to the contest's files) has its value only
      val from = Option.when(!asChosen && !RoundChanges.ResultFields(f))(value(f, (entry \ "from").getOrElse(JsNull)))
      val to = value(f, (entry \ "to").getOrElse(JsNull))
      val item = Item(f, label(f), from.map(short), short(to), from, to, topBasis.filter(_ => f == basisField))
      // the same text shown for two different values (cut, or a list whose texts hold its commas): each
      // with its hash, the whole value's as stored beside a value cut on writing, else the stored value's
      // (RoundChanges.valueHash: a list's of its JSON, never of the text shown)
      if (!item.from.contains(item.to)) item
      else {
        def tagged(side: String, shown: String) = s"$shown #${(entry \ s"${side}Hash").asOpt[String]
          .getOrElse(RoundChanges.valueHash((entry \ side).getOrElse(JsNull)))}"
        item.copy(from = item.from.map(tagged("from", _)), to = tagged("to", item.to))
      }
    }
    val statedItems = statedFields.map { f =>
      val to = value(f, (stated \ f \ "to").getOrElse(JsNull))
      Item(f, label(f), None, short(to), None, to)
    }
    dist.fold(settings)(d => distributedItems(d, (changed \ PerFileField).asOpt[JsObject], asChosen) ++ statedItems ++
      settings)
  }

  /** An account an entry names by its id (a juror, an add's donor, a reassign's receiver): by the name `names` has for
    * it ([[accountNames]]: the page's viewers may see the round's jurors), else as an actor not found, "#id".
    */
  def account(id: Long, names: Map[Long, String]): String = names.get(id).filter(_.trim.nonEmpty).getOrElse(s"#$id")

  /** How an entry names an account it holds by id: its name; for one with none (an account imported by its wiki
    * account or a bare email) its wiki account, as the users page shows such an account; else "#id". Never its email.
    */
  def nameOf(u: db.scalikejdbc.User): String =
    Option(u.fullname).map(_.trim).filter(_.nonEmpty)
      .orElse(u.wikiAccount.map(_.trim).filter(_.nonEmpty)).getOrElse(s"#${u.getId}")

  /** [[nameOf]] of each account, by id: the names [[items]] takes. */
  def accountNames(users: Seq[db.scalikejdbc.User]): Map[Long, String] = users.map(u => u.getId -> nameOf(u)).toMap

  /** The accounts an entry names besides its actor (its juror, donors, receivers): the page loads their names. */
  def accountIds(c: ContestChange): Seq[Long] = {
    val jury = (c.detail \ RoundChanges.Jury).asOpt[JsObject]
    val ended = (c.detail \ RoundChanges.Ended).asOpt[JsObject]
    (jury.toSeq.flatMap(j => (j \ "juror").asOpt[Long].toSeq ++ ids(j, "donors") ++ ids(j, "receivers")) ++
      ended.flatMap(e => (e \ "juror").asOpt[Long])).distinct
  }

  private def ids(o: JsObject, key: String): Seq[Long] = (o \ key).asOpt[Seq[Long]].getOrElse(Nil)

  /** An item of a value only, no label: the juror the line names. */
  private def named(field: String, text: String): Item = Item(field, "", None, text, None, text)

  private def plain(field: String, text: String)(implicit messages: Messages): Item =
    Item(field, label(field), None, text, None, text)

  /** The items of an entry of a distribution's start by "Distribute new files" or its end, of the jury's change, or of a
    * disqualify's or requalify's start or end (none for any other): the juror first, by name ([[account]]), then the
    * other accounts and the counts, each with its label.
    */
  private def eventItems(c: ContestChange, names: Map[Long, String])(implicit messages: Messages): Seq[Item] = {
    val jury = (c.detail \ RoundChanges.Jury).asOpt[JsObject].filter(_ => JuryPaths(pathOf(c)))
    val ended = (c.detail \ RoundChanges.Ended).asOpt[JsObject].filter(_ => EndPaths.contains(pathOf(c)))
    val asked = (c.detail \ RoundChanges.NewFilesAsked).asOpt[JsObject].filter(_ => pathOf(c) == RoundChanges.Path.NewFiles)
    val coi = (c.detail \ RoundChanges.Coi).asOpt[JsObject].filter(_ => CoiPaths(pathOf(c)))
    def accounts(field: String, list: Seq[Long]) =
      Option.when(list.nonEmpty)(plain(field, list.map(account(_, names)).mkString(", ")))
    def number(o: JsObject, field: String, label: String) =
      (o \ field).asOpt[Long].map(n => plain(label, value(label, JsNumber(n))))
    val juryItems = jury.toSeq.flatMap { j =>
      (j \ "juror").asOpt[Long].map(id => named("juror", account(id, names))).toSeq ++
        accounts("donors", ids(j, "donors")) ++
        (if ((j \ "toAll").asOpt[Boolean].contains(true)) Seq(plain("receivers", messages("round.change.all.jurors")))
         else accounts("receivers", ids(j, "receivers")))
    }
    val endItems = ended.toSeq.flatMap { e =>
      (e \ "juror").asOpt[Long].map(id => named("juror", account(id, names))).toSeq ++
        number(e, "files", "filesGiven") ++ number(e, "jurors", "jurors") ++ number(e, "toppedUp", "toppedUp") ++
        number(e, "moved", "moved") ++ number(e, "waiting", "waiting") ++ number(e, "removed", "removed") ++
        number(e, "done", "coiDone") ++ number(e, "already", "coiAlready") ++ number(e, "skipped", "coiSkipped") ++
        // a conflicts job asked with the round form's distribution (the combined save, removed on 2026-12-09): an older
        // build's entries say queued as its follow-up, or not distributed (why); a job of an older build that ends now,
        // not distributed with RoundConflictsHandler.ThenNotGivenKey
        (e \ "newFiles").asOpt[String].map { v =>
          val said = known("round.change.coi.newfiles." + v, v)
          // its arguments as stored (the round a refusal names: refix V1); an entry from before them, the round's number
          val args = (e \ "newFilesArgs").asOpt[Seq[String]].getOrElse(Seq(RoundChangeText.number(c)))
          val why = (e \ "newFilesReason").asOpt[String].filter(messages.isDefinedAt).map(k => messages(k, args: _*))
          plain("coiNewFiles", why.fold(said)(w => s"$said: $w"))
        } ++
        (e \ "reference").asOpt[String].map(r => plain("reference", r))
    }
    // a disqualify's or requalify's start: the files asked, a requalify's reason by its words
    val coiItems = coi.toSeq.flatMap { o =>
      number(o, "asked", "coiAsked").toSeq ++ (o \ "reason").asOpt[String].map { code =>
        val key = "coi.requalify.reason." + code
        plain("coiReason", if (messages.isDefinedAt(key)) messages(key) else code)
      }
    }
    val askedItems = asked.toSeq.flatMap { a =>
      (if ((a \ "files").asOpt[Boolean].contains(true)) Seq(plain("newFiles", messages("yes"))) else Nil) ++
        number(a, "listed", "listed") ++
        (if ((a \ "waiting").asOpt[Boolean].contains(true)) Seq(plain("topUpWaiting", messages("yes"))) else Nil)
    }
    juryItems ++ endItems ++ askedItems ++ coiItems
  }

  private def pathOf(c: ContestChange): String = (c.detail \ "path").asOpt[String].getOrElse("")

  /** The paths whose entry has the jury's change ([[RoundChanges.Jury]]). */
  private val JuryPaths: Set[String] = Set(RoundChanges.Path.JurorAdd, RoundChanges.Path.JurorReassign,
    RoundChanges.Path.JurorPause, RoundChanges.Path.JurorResume)

  /** The paths whose entry has a disqualify's or requalify's start ([[RoundChanges.Coi]]). */
  private val CoiPaths: Set[String] = Set(RoundChanges.Path.CoiDisqualify, RoundChanges.Path.CoiRequalify)

  /** The end paths ([[RoundChanges.Ended]]): each with its `round.change.` key's stem and its `series.change.` suffix's,
    * followed by the outcome (".finished", "_finished").
    */
  private val EndPaths: Map[String, (String, String)] = Map(
    RoundChanges.Path.DistributionEnd -> ("round.change.distribution", "distribution"),
    RoundChanges.Path.JurorAddEnd -> ("round.change.juror.add", "juror_add"),
    RoundChanges.Path.JurorReassignEnd -> ("round.change.juror.reassign", "juror_reassign"),
    RoundChanges.Path.CoiDisqualifyEnd -> ("round.change.coi.disqualify", "coi_disqualify"),
    RoundChanges.Path.CoiRequalifyEnd -> ("round.change.coi.requalify", "coi_requalify"))

  /** The labels of the items [[eventItems]] gives (`round.change.field.`), and the text of a reassign "to all". */
  val EventFields: Seq[String] = Seq("donors", "receivers", "filesGiven", "toppedUp", "moved", "waiting", "removed",
    "reference", "newFiles", "listed", "topUpWaiting", "coiAsked", "coiReason", "coiDone", "coiAlready", "coiSkipped",
    "coiNewFiles")

  /** The jurors per file's setting (`round.distribution`). */
  private val PerFileField = "distribution"

  /** A jurors per file as a distribution's entry says it: for 0 (every juror gets every file) as Round info says it. */
  private def perFile(v: JsValue)(implicit messages: Messages): String = v match {
    case JsNumber(n) if n.signum == 0 => messages("each.file.to.all.jurors")
    case other                        => value(PerFileField, other)
  }

  /** A distribution's jurors and its jurors per file: the latter as its change (`perFileChange`, "from → to" unless
    * read `asChosen`), else as the distribution stored it.
    */
  private def distributedItems(d: JsObject, perFileChange: Option[JsObject], asChosen: Boolean)(implicit
      messages: Messages): Seq[Item] = {
    val jurors = value("jurors", (d \ "jurors").getOrElse(JsNull))
    val (from, to) = perFileChange match {
      case Some(change) => (Option.when(!asChosen)(perFile((change \ "from").getOrElse(JsNull))),
        perFile((change \ "to").getOrElse(JsNull)))
      case None => (None, perFile((d \ "perFile").getOrElse(JsNull)))
    }
    Seq(Item("jurors", label("jurors"), None, jurors, None, jurors), Item(PerFileField, label(PerFileField), from, to, from, to))
  }

  /** A jurors form's distribution ([[RoundChanges.Distributed]]), on its path only: the jurors form's entries written
    * before it have none and read as they did, as a change of settings.
    */
  def distribution(c: ContestChange): Option[JsObject] =
    (c.detail \ "path").asOpt[String].filter(_ == RoundChanges.Path.Jurors)
      .flatMap(_ => (c.detail \ RoundChanges.Distributed).asOpt[JsObject])

  /** The round's number, as the entry stored it. */
  def number(c: ContestChange): String = (c.detail \ "number").asOpt[Long].fold("?")(_.toString)

  /** The paths whose entry carries the admin's (or root's) reason as its comment: R4's source edit, its Abandon, and
    * an apply that ended out of date; root's Abandon of a change of the jurors per file (R5).
    */
  val ReasonPaths: Set[String] = Set(RoundChanges.Path.SourceEdit, RoundChanges.Path.SourceEditAbandoned,
    RoundChanges.Path.SourceEditOutOfDate, RoundChanges.Path.QuorumAbandoned)

  /** The paths whose entry reads by its path, not by its kind (a source edit and its Abandon are stored as
    * `round_filters_reapplied`, a change of the jurors per file and its Abandon as `round_changed`; review F18): each
    * path's `round.change.` key (the round's statistics) and its suffix of `series.change.` (the change logs' column).
    */
  private val PathKeys: Map[String, (String, String)] = Map(
    RoundChanges.Path.SourceEdit -> ("round.change.source.edit", "source_edit"),
    RoundChanges.Path.SourceEditAbandoned -> ("round.change.source.edit.abandoned", "source_edit_abandoned"),
    RoundChanges.Path.SourceEditOutOfDate -> ("round.change.source.edit.out.of.date", "source_edit_out_of_date"),
    RoundChanges.Path.Quorum -> ("round.change.quorum", "quorum"),
    RoundChanges.Path.QuorumAbandoned -> ("round.change.quorum.abandoned", "quorum_abandoned"),
    // what a search for the round's files added to the contest's files (V123): no setting changed by the account
    RoundChanges.Path.ToContest -> ("round.change.to.contest", "to_contest"),
    // a distribution started by "Distribute new files", and the jury's changes
    RoundChanges.Path.NewFiles -> ("round.change.new.files", "new_files"),
    RoundChanges.Path.JurorAdd -> ("round.change.juror.add", "juror_add"),
    RoundChanges.Path.JurorReassign -> ("round.change.juror.reassign", "juror_reassign"),
    RoundChanges.Path.JurorPause -> ("round.change.juror.pause", "juror_pause"),
    RoundChanges.Path.JurorResume -> ("round.change.juror.resume", "juror_resume"),
    // a disqualify's or requalify's start (a round_conflicts job's first "pause"); their ends are EndPaths'
    RoundChanges.Path.CoiDisqualify -> ("round.change.coi.disqualify", "coi_disqualify"),
    RoundChanges.Path.CoiRequalify -> ("round.change.coi.requalify", "coi_requalify"))

  /** An add that resumed a paused juror with a fair share ("Resume and give a fair share…": its jury's `restart`). */
  private val RestartKeys = ("round.change.juror.restart", "juror_restart")

  /** A jurors form's distribution ([[distribution]]): its line's keys, as [[PathKeys]]'. */
  private val DistributedKeys = ("round.change.distributed", "distributed")

  /** The keys [[headKey]] and [[logKey]] read by an entry's path or its distribution, and the label of a distribution's
    * jurors: each in the four messages files (`MessagesCompletenessSpec`).
    */
  val Keys: Seq[String] = ((PathKeys.values.toSeq :+ DistributedKeys :+ RestartKeys) ++ EndPaths.values.toSeq.flatMap {
    case (head, log) => RoundChanges.Outcome.All.map(o => (s"$head.$o", s"${log}_$o")) }).flatMap { case (head, log) =>
    Seq(head, "series.change." + log) } ++ ("jurors" +: EventFields).map("round.change.field." + _) :+
    "round.change.all.jurors" :+ "round.change.coi.newfiles.queued" :+ "round.change.coi.newfiles.not_distributed" :++
    LegacyNewFilesReasons

  /** The reasons an older build's conflicts job stored in its end entry (`newFilesReason`) when the distribution asked
    * with it was refused at its end (the combined save, removed on 2026-12-09): no code writes them now, and an entry
    * keeps its words. Besides these an entry may name a key still in use (a change half applied, a round it leaves out
    * being filled).
    */
  lazy val LegacyNewFilesReasons: Seq[String] =
    Seq("job.error.coi.then.failed", "job.error.coi.then.jury", "job.error.coi.then.topup", "job.error.coi.then.previous")

  private def pathKeys(c: ContestChange): Option[(String, String)] = {
    val path = pathOf(c)
    lazy val outcome = (c.detail \ RoundChanges.Ended \ "outcome").asOpt[String].filter(RoundChanges.Outcome.All.contains)
    EndPaths.get(path) match {
      case Some((head, log)) => outcome.map(o => (s"$head.$o", s"${log}_$o"))
      case None if path == RoundChanges.Path.JurorAdd &&
          (c.detail \ RoundChanges.Jury \ "restart").asOpt[Boolean].contains(true) => Some(RestartKeys)
      case None => PathKeys.get(path).orElse(distribution(c).map(_ => DistributedKeys))
    }
  }

  /** The entry's line's message key (its round's number and who are its arguments): by its kind, but R4's source
    * edit, its Abandon and an apply that ended out of date, and R5's change of the jurors per file and its Abandon,
    * by their path ([[PathKeys]]), and a jurors form's distribution by it ("distributed to its jurors").
    */
  def headKey(c: ContestChange): String = pathKeys(c).fold("round.change." + c.kind)(_._1)

  /** The entry's kind as a contest's or a series' change log names it (no arguments): `series.change.` and its kind,
    * or its path for those [[headKey]] reads by their path.
    */
  def logKey(c: ContestChange): String = "series.change." + pathKeys(c).fold(c.kind)(_._2)

  /** The reason given for the change, shown with its entry as plain text (escaped by the page), if it has one. */
  def reason(c: ContestChange): Option[String] =
    (c.detail \ "path").asOpt[String].filter(ReasonPaths.contains).flatMap(_ => c.comment.map(_.trim).filter(_.nonEmpty))
}
