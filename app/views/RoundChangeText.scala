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
    * reasons, or "chosen from the list". Only the picker's own message keys are read.
    */
  def basis(b: JsObject)(implicit messages: Messages): String = {
    def own(msg: services.TopNCandidates.Msg): Option[services.TopNCandidates.Msg] =
      Option.when(msg.key.startsWith("top.n."))(msg.copy(args = msg.args.map {
        case m: services.TopNCandidates.Msg => own(m).fold[Any]("")(services.CutPicker.text)
        case other => other
      }))
    val reasons = (b \ "reasons").asOpt[Seq[JsValue]].getOrElse(Nil).flatMap(services.CutPicker.fromJson).flatMap(own)
    val how =
      if ((b \ "how").asOpt[String].contains(services.CutPicker.HowCandidate) && reasons.nonEmpty)
        messages("top.n.basis.candidate", reasons.map(services.CutPicker.text).mkString("; "))
      else messages("top.n.basis.list")
    // kept as a threshold: the files it took when saved first
    (b \ "threshold").toOption.flatMap(_ => (b \ "chosen").asOpt[Int])
      .fold(how)(n => messages("top.n.basis.threshold", n) + "; " + how)
  }

  /** The entry's changed settings, known ones first in their order; a creation's without "from". A jurors form's
    * distribution ([[distribution]]) first says its jurors and jurors per file (the latter, if it changed, as its
    * change); at the round's setup (its first distribute) it then states its rating settings, changed or kept, and its
    * settings read as chosen, without "from", since the round's values before it were a new round's placeholders,
    * never chosen (a yes/no rating, the default score rule).
    */
  def items(c: ContestChange)(implicit messages: Messages): Seq[Item] = {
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
    RoundChanges.Path.ToContest -> ("round.change.to.contest", "to_contest"))

  /** A jurors form's distribution ([[distribution]]): its line's keys, as [[PathKeys]]'. */
  private val DistributedKeys = ("round.change.distributed", "distributed")

  /** The keys [[headKey]] and [[logKey]] read by an entry's path or its distribution, and the label of a distribution's
    * jurors: each in the four messages files (`MessagesCompletenessSpec`).
    */
  val Keys: Seq[String] = (PathKeys.values.toSeq :+ DistributedKeys).flatMap { case (head, log) =>
    Seq(head, "series.change." + log) } :+ "round.change.field.jurors"

  private def pathKeys(c: ContestChange): Option[(String, String)] =
    (c.detail \ "path").asOpt[String].flatMap(PathKeys.get).orElse(distribution(c).map(_ => DistributedKeys))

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
