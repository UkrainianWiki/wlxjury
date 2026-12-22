package views
package round

import db.scalikejdbc.{ContestChange, ContestChangeJdbc, Round, RoundChanges, User}
import org.jsoup.Jsoup
import org.specs2.mutable.Specification
import play.api.i18n.Messages.{UrlMessageSource, parse}
import play.api.i18n.{DefaultMessagesApi, Lang, Messages, MessagesImpl}
import play.api.libs.json._

import java.nio.file.Paths
import java.time.Instant
import scala.jdk.CollectionConverters._

/** The text of a round's recorded changes ([[RoundChangeText]]) as the round's statistics and the change logs show it,
  * from stated entries and the messages files as shipped (loaded as `RoundLabelSpec` loads them): no app, no database.
  * Each kind and path of entry, its items and their arguments, the codes and values, the languages, the edge cases
  * (unknown fields, codes, kinds and outcomes, cut values) and the escaping, which the templates do
  * (`roundChangeItems`, `series/changeLog`): rendered here with Twirl. Which entries a save writes is the services'
  * (`RoundChangesServiceSpec`, `RoundJobChangesSpec`, `RoundJuryChangesSpec`), who sees them and the controllers'
  * wiring the page's (`RoundChangesSpec`).
  */
class RoundChangeTextSpec extends Specification {
  sequential

  private val langs = Seq("en", "fr", "uk", "ru")

  private lazy val api: DefaultMessagesApi = new DefaultMessagesApi(langs.map { l =>
    l -> (parse(UrlMessageSource(Paths.get(s"conf/messages.$l").toUri.toURL), s"messages.$l") match {
      case Right(m)    => m
      case Left(error) => throw error
    })
  }.toMap)

  private def messages(lang: String): Messages = MessagesImpl(Lang(lang), api)

  private implicit val en: Messages = messages("en")
  private val uk: Messages = messages("uk")

  private val round = Round(Some(7), 1, Some("R"), contestId = 10)
  private val by = "Ann Admin"
  private val (jane, bob) = (21L, 22L)
  private val names = Map(jane -> "Jane Juror", bob -> "Bob Juror")

  private def entry(path: String, more: JsObject = Json.obj(), kind: String = ContestChangeJdbc.RoundChanged,
      comment: Option[String] = None): ContestChange =
    ContestChange(1, Some(10), None, 1, kind, None,
      Json.obj("round" -> 7, "number" -> 1, "path" -> path, "changed" -> Json.obj()) ++ more, comment, Instant.EPOCH)

  /** An entry of settings changed: each field's stored from and to. */
  private def changed(path: String, kind: String, fields: (String, JsValue, JsValue)*): ContestChange =
    entry(path,
      Json.obj("changed" -> JsObject(fields.map { case (f, from, to) => f -> Json.obj("from" -> from, "to" -> to) })),
      kind)

  /** The items as `roundChangeItems` renders them, as text. */
  private def items(c: ContestChange, names: Map[Long, String] = names)(implicit m: Messages): String =
    Jsoup.parseBodyFragment(html.roundChangeItems(c, names)(m).body).text

  /** The entry's line on the round's statistics: its head, then its items. */
  private def line(c: ContestChange, names: Map[Long, String] = names)(implicit m: Messages): String = {
    val head = m(RoundChangeText.headKey(c), RoundLabel.of(round)(m), by)
    val shown = items(c, names)(m)
    if (shown.isEmpty) head else s"$head: $shown"
  }

  private def logText(c: ContestChange)(implicit m: Messages): String = m(RoundChangeText.logKey(c))

  private def ended(path: String, outcome: String, more: JsObject = Json.obj()) =
    entry(path, Json.obj("ended" -> (Json.obj("outcome" -> outcome) ++ more)))

  private def jury(path: String, more: JsObject) = entry(path, Json.obj("jury" -> more))

  "a setting's label, code and value" should {

    "be its label in the viewer's language, a setting this build doesn't know by its stored name" in {
      (RoundChangeText.label("name") === "Name") and (RoundChangeText.label("name")(uk) === "Назва") and
        (RoundChangeText.label("name")(messages("fr")) === "Nom") and
        (RoundChangeText.label("name")(messages("ru")) === "Название") and
        (RoundChangeText.label("jurors") === "Jurors") and (RoundChangeText.label("laterField") === "laterField")
    }

    "show a code by the words the other pages use, an unknown code as it is" in {
      def code(field: String, c: String)(implicit m: Messages) = RoundChangeText.code(field, c)(m)
      (code("status", "active") === "Active") and (code("status", "paused") === "Not active") and
        (code("status", "frozen") === "frozen") and
        (code("rates", "Yes/No") === "Yes/No") and (code("rates", "1-5 rating") === "1-5 rating") and
        (code("rates", "Comments only") === "Comments only") and (code("rates", "1-99 rating") === "1-99 rating") and
        (code("averageRule", "sum") === "Total of the rates (a file a juror skipped adds nothing)") and
        (code("averageRule", "assigned") === "Average over its assigned jurors (unrated counts as 0)") and
        (code("averageRule", "median") === "median") and
        (code("prevRejectedMode", "only") === "Only files rejected by at least X jurors") and
        (code("prevRejectedMode", "some") === "some") and
        (code("topBinaryOrder", "difference") === "Approvals minus rejections") and
        (code("topBinaryOrder", "random") === "random") and
        (code("mediaType", "video") === "Video") and (code("mediaType", "image") === "Image") and
        // a message key that isn't a media type: as it is
        (code("mediaType", "yes") === "yes") and
        (code(RoundChanges.TrackField, "Main") === "Main") and (code(RoundChanges.TrackField, "Main")(
          uk) === "Основний") and
        (code(RoundChanges.TrackField, "Quality") === "Quality") and
        // another setting's text is never read as a code
        (code("name", "video") === "video") and (code("name", "active") === "active")
    }

    "read a stored value: none as a dash, yes/no, numbers plain, lists comma-separated, an object as stored" in {
      def value(field: String, v: JsValue)(implicit m: Messages) = RoundChangeText.value(field, v)(m)
      (value("name", JsNull) === "—") and (value("name", JsString("")) === "—") and
        (value("excludeCoi", JsBoolean(true)) === "Yes") and (value("excludeCoi", JsBoolean(false)) === "No") and
        (value("excludeCoi", JsBoolean(true))(uk) === "Так") and
        (value("excludeCoi", JsBoolean(false))(messages("fr")) === "Non") and
        (value("minMpx", JsNumber(BigDecimal("2.50"))) === "2.5") and (value("minMpx",
          JsNumber(BigDecimal("1E+1"))) === "10") and
        (value("minMpx", JsNumber(1240)) === "1240") and
        (value("regions", Json.arr("80", "07")) === "80, 07") and (value("regions", Json.arr()) === "—") and
        (value("previous", Json.arr(3, 4)) === "3, 4") and
        // a list's codes each in the viewer's language
        (value("status", Json.arr("active", "paused")) === "Active, Not active") and
        (value("laterField", Json.obj("a" -> 1)) === """{"a":1}""")
    }

    "say the contest's switch to its own file list as one sentence, by what it copied" in {
      val own = RoundChangeText.value(RoundChanges.ToContestOwnList, Json.obj("from" -> "Category:X", "copied" -> 3))
      (own === "The contest now uses its own file list (3 files copied from Category:X)") and
        (RoundChangeText.ownList(Some("Category:X"), 1) ===
          "The contest now uses its own file list (1 file copied from Category:X)") and
        (RoundChangeText.ownList(Some("Category:X"), 0) ===
          "The contest now uses its own file list (no files copied from Category:X)") and
        (RoundChangeText.value(RoundChanges.ToContestOwnList, Json.obj("from" -> JsNull, "copied" -> 0)) ===
          "The contest now has its own file list")
    }
  }

  "a settings entry" should {

    "list what changed, from → to, known settings in their order, unknown ones after by name" in {
      val c = changed(RoundChanges.Path.Edit, ContestChangeJdbc.RoundChanged,
        ("zeta", JsString("a"), JsString("b")), ("status", JsString("active"), JsString("paused")),
        ("name", JsString("R"), JsString("R2")), ("alpha", JsNumber(1), JsNumber(2)))
      (line(
        c) === "Round “R” changed by Ann Admin: Name: R → R2; Status: Active → Not active; alpha: 1 → 2; zeta: a → b") and
        (RoundChangeText.items(c).map(_.field) === Seq("name", "status", "alpha", "zeta")) and
        (logText(c) === "Round settings changed") and (RoundChangeText.number(c) === "1")
    }

    "list a new round's settings without from, and a search's results by their values only" in {
      val created = changed(RoundChanges.Path.Create, ContestChangeJdbc.RoundCreated,
        ("name", JsNull, JsString("Next")), ("rates", JsNull, JsString("1-5 rating")), ("minMpx", JsNull, JsNumber(2)),
        ("previous", JsNull, Json.arr(3)))
      val search = changed(RoundChanges.Path.ToContest, ContestChangeJdbc.RoundChanged,
        (RoundChanges.ToContestAdded, JsNull, JsNumber(12)),
        (RoundChanges.ToContestOwnList, JsNull, Json.obj("from" -> "Category:X", "copied" -> 3)))
      (line(created) === "Round “R” created by Ann Admin: Name: Next; Rating type: 1-5 rating; Previous rounds: 3; " +
        "Minimum resolution (Mpx): 2") and (logText(created) === "Round created") and
        // the sentence cut at 60 like any value, whole in its title
        (line(search) === "Round “R”: files added to the contest's files by a search for its files started by " +
          "Ann Admin: Files added to the contest's files: 12; " +
          "The contest's file list: The contest now uses its own file list (3 files copied from…") and
        (Jsoup.parseBodyFragment(html.roundChangeItems(search).body).select("[data-field=toContestOwnList]")
          .attr("title") === "The contest now uses its own file list (3 files copied from Category:X)") and
        (logText(search) === "Round files added to the contest's files")
    }

    "cut a value past 60 characters, its whole text in the item's title; a value of 60 whole, without a title" in {
      val (from, to) = ("a" * 70, "b" * 70)
      val cut = Jsoup.parseBodyFragment(html.roundChangeItems(
        changed(RoundChanges.Path.Edit, ContestChangeJdbc.RoundChanged, ("name", JsString(from), JsString(to)))).body)
        .select("span.round-change-item")
      val whole = Jsoup.parseBodyFragment(html.roundChangeItems(
        changed(RoundChanges.Path.Edit, ContestChangeJdbc.RoundChanged, ("name", JsString("c" * 60),
            JsString("d"))))
        .body)
        .select("span.round-change-item")
      (cut.text === s"Name: ${"a" * 59}… → ${"b" * 59}…") and (cut.attr("title") === s"$from → $to") and
        (cut.attr("data-field") === "name") and
        (whole.text === s"Name: ${"c" * 60} → d") and (whole.hasAttr("title") must beFalse)
    }

    "say how a top N was chosen beside it, a threshold's beside the threshold, reading only the picker's keys" in {
      val reasons = Seq(Json.obj("key" -> "top.n.reason.drop", "args" -> Seq("7.2", "6.1")),
        Json.obj("key" -> "secret.key", "args" -> Seq.empty[String]))
      def cutEntry(basis: JsObject) = entry(RoundChanges.Path.Edit,
        Json.obj(
          "changed" -> Json.obj("prevMinAvgRate" -> Json.obj("from" -> 7, "to" -> 8),
            "topImages" -> Json.obj("from" -> 10, "to" -> 20)),
          RoundChanges.TopImagesBasis -> basis))
      val list = cutEntry(Json.obj("how" -> "list"))
      val candidate = cutEntry(Json.obj("how" -> "candidate", "reasons" -> reasons))
      val threshold = cutEntry(Json.obj("how" -> "candidate", "reasons" -> reasons, "threshold" -> 8, "chosen" -> 88))
      // a candidate whose reasons aren't the picker's: from the list
      val foreign = cutEntry(Json.obj("how" -> "candidate", "reasons" -> reasons.drop(1)))
      (items(list) === "Average file rating at least: 7 → 8; Top files: 10 → 20 (chosen from the list)") and
        (items(candidate) ===
          "Average file rating at least: 7 → 8; Top files: 10 → 20 (chosen from the candidate cuts: scores drop 7.2 → 6.1)") and
        (items(
          threshold) === "Average file rating at least: 7 → 8 (88 files when saved; chosen from the candidate cuts: " +
          "scores drop 7.2 → 6.1); Top files: 10 → 20") and
        (items(foreign) === "Average file rating at least: 7 → 8; Top files: 10 → 20 (chosen from the list)")
    }

    "show its codes in the viewer's language (uk): status, rating, score rule; a code that isn't one as it is" in {
      val c = changed(RoundChanges.Path.Edit, ContestChangeJdbc.RoundChanged,
        ("status", JsString("active"), JsString("paused")), ("rates", JsString("Yes/No"), JsString("1-5 rating")),
        ("averageRule", JsString("rated"), JsString("sum")), ("mediaType", JsString("yes"), JsString("video")))
      items(c)(uk) === "Тип оцінювання: Так/Ні → Оцінка: 1-5; " +
        "Оцінка файла: Середня за членами журі, які його оцінили → Сума оцінок (пропущений членом журі файл нічого не отримує); " +
        "Тип файлів: yes → Відео; Стан: Активний → Неактивний"
    }
  }

  "a distribution to the jurors" should {

    // the jurors form's entries, as RoundChangesSpec stored them: before the distribution's own line, at the round's
    // setup (its rating read as chosen), pressed again after a cancelled distribute
    val older = entry(RoundChanges.Path.Jurors,
      Json.obj("changed" -> Json.obj("distribution" -> Json.obj("from" -> 0, "to" -> 2))))
    val atSetup = ContestChange(1, Some(10), None, 1, ContestChangeJdbc.RoundChanged, None,
      RoundChanges.detail(round, RoundChanges.Path.Jurors,
        Seq(("rates", JsString("Yes/No"), JsString("1-20 rating")))) ++
        RoundChanges.distributed(12, 0, atSetup = true,
          Seq("rates" -> JsString("1-20 rating"),
            "averageRule" -> JsString("rated"), "worstMark" -> JsBoolean(false))),
      None, Instant.EPOCH)
    val again = ContestChange(1, Some(10), None, 1, ContestChangeJdbc.RoundChanged, None,
      RoundChanges.detail(round, RoundChanges.Path.Jurors,
        Seq(("averageRule", JsString("rated"), JsString("sum")), ("distribution", JsNumber(0), JsNumber(3)))) ++
        RoundChanges.distributed(4, 3, atSetup = false),
      None, Instant.EPOCH)
    val (sum, rated) =
      ("Total of the rates (a file a juror skipped adds nothing)", "Average over the jurors who rated it")

    "read by its own line: its jurors, jurors per file and the settings chosen; a later one's changes from → to" in {
      (line(atSetup) === "Round “R”: distribution to its jurors started by Ann Admin: Jurors: 12; Jurors per file: " +
        s"All jurors; Rating type: 1-20 rating; File score: $rated; Worst mark: No") and
        (line(again) === "Round “R”: distribution to its jurors started by Ann Admin: Jurors: 4; " +
          s"Jurors per file: All jurors → 3; File score: $rated → $sum") and
        (logText(atSetup) === "Round distribution to its jurors started") and (logText(again) === logText(atSetup))
    }

    "read an older jurors form's entry, without its distribution, as a change of settings" in {
      (line(older) === "Round “R” changed by Ann Admin: Jurors per file: 0 → 2") and
        (logText(older) === "Round settings changed") and (RoundChangeText.distribution(older) must beNone)
    }

    "read in the viewer's language (uk)" in {
      (line(atSetup)(uk) === "Раунд «R»: розподіл між членами журі розпочато (Ann Admin): Члени журі: 12; " +
        "Кількість членів журі на файл: Усі члени журі; Тип оцінювання: Оцінка: 1-20; " +
        "Оцінка файла: Середня за членами журі, які його оцінили; Найгірша оцінка: Ні") and
        (logText(atSetup)(uk) === "Розпочато розподіл раунду між членами журі")
    }
  }

  "the jury's changes and a distribution's start and end" should {

    "read by their own lines, the accounts by the names given, an unknown one by its id" in {
      import RoundChanges.Path._
      val lines = Seq(
        jury(JurorAdd, Json.obj("juror" -> jane, "donors" -> Seq(bob))),
        ended(JurorAddEnd, "finished", Json.obj("juror" -> jane, "files" -> 4)),
        jury(JurorAdd, Json.obj("juror" -> jane, "restart" -> true)),
        jury(JurorReassign, Json.obj("juror" -> bob, "receivers" -> Seq(jane))),
        jury(JurorReassign, Json.obj("juror" -> bob, "toAll" -> true)),
        ended(JurorReassignEnd, "failed", Json.obj("juror" -> bob, "reference" -> "abc123")),
        ended(JurorReassignEnd, "cancelled", Json.obj("juror" -> bob)),
        jury(JurorPause, Json.obj("juror" -> jane)),
        jury(JurorResume, Json.obj("juror" -> jane)),
        entry(NewFiles, Json.obj("newFiles" -> Json.obj("files" -> true, "listed" -> 3, "waiting" -> true))),
        entry(NewFiles, Json.obj("newFiles" -> Json.obj("listed" -> 2))),
        ended(DistributionEnd, "finished", Json.obj("files" -> 1240, "jurors" -> 12, "toppedUp" -> 5)),
        ended(DistributionEnd, "finished", Json.obj("moved" -> 2, "waiting" -> 3, "removed" -> 1)),
        ended(DistributionEnd, "failed", Json.obj("reference" -> "ref1")),
        ended(DistributionEnd, "cancelled"),
        jury(JurorAdd, Json.obj("juror" -> 999999)))
      lines.map(line(_)) === Seq(
        "Round “R”: juror added by Ann Admin: Jane Juror; Files taken from: Bob Juror",
        "Round “R”: adding a juror finished: Jane Juror; Files given out: 4",
        "Round “R”: juror resumed with a fair share of files by Ann Admin: Jane Juror",
        "Round “R”: juror's files reassigned by Ann Admin: Bob Juror; Files to: Jane Juror",
        "Round “R”: juror's files reassigned by Ann Admin: Bob Juror; Files to: all the other jurors",
        "Round “R”: reassigning a juror's files failed: Bob Juror; Reference: abc123",
        "Round “R”: reassigning a juror's files cancelled by Ann Admin: Bob Juror",
        "Round “R”: juror paused by Ann Admin: Jane Juror",
        "Round “R”: juror resumed by Ann Admin: Jane Juror",
        "Round “R”: distribution of new files to its jurors started by Ann Admin: New files matching the round: Yes; " +
          "Files of a list: 3; Also give out the files waiting for a juror: Yes",
        "Round “R”: distribution of new files to its jurors started by Ann Admin: Files of a list: 2",
        "Round “R”: distribution to its jurors finished: Files given out: 1240; Jurors: 12; Waiting files given out: 5",
        "Round “R”: distribution to its jurors finished: Files moved: 2; Files left waiting for a juror: 3; " +
          "Files removed (every juror has them): 1",
        "Round “R”: distribution to its jurors failed: Reference: ref1",
        "Round “R”: distribution to its jurors cancelled by Ann Admin",
        "Round “R”: juror added by Ann Admin: #999999")
    }

    "be named in the change log by their path and outcome" in {
      import RoundChanges.Path._
      Seq(jury(JurorAdd, Json.obj("juror" -> jane)), jury(JurorAdd, Json.obj("juror" -> jane, "restart" -> true)),
        ended(JurorAddEnd, "finished"), ended(JurorAddEnd, "failed"), ended(JurorAddEnd, "cancelled"),
        jury(JurorReassign, Json.obj("juror" -> bob)), ended(JurorReassignEnd, "failed"),
        jury(JurorPause, Json.obj("juror" -> jane)), jury(JurorResume, Json.obj("juror" -> jane)),
        entry(NewFiles), ended(DistributionEnd, "finished"), ended(DistributionEnd, "cancelled"))
        .map(logText(_)) === Seq("Round juror added", "Round juror resumed with a fair share of files",
        "Round juror add finished", "Round juror add failed", "Round juror add cancelled",
        "Round juror's files reassigned", "Round juror's files reassign failed", "Round juror paused",
        "Round juror resumed", "Round distribution of new files to its jurors started",
        "Round distribution to its jurors finished", "Round distribution to its jurors cancelled")
    }

    "read a jury's change, an end or what a distribution asked only on their own paths" in {
      val strayJury = entry(RoundChanges.Path.Edit, Json.obj("jury" -> Json.obj("juror" -> jane)))
      val strayEnd = entry(RoundChanges.Path.JurorAdd,
        Json.obj("jury" -> Json.obj("juror" -> jane), "ended" -> Json.obj("outcome" -> "finished", "files" -> 4)))
      val strayAsk = entry(RoundChanges.Path.DistributionEnd,
        Json.obj("newFiles" -> Json.obj("files" -> true), "ended" -> Json.obj("outcome" -> "finished")))
      // an outcome this build doesn't know: the entry read by its kind
      val unknownOutcome = ended(RoundChanges.Path.DistributionEnd, "exploded", Json.obj("files" -> 4))
      (line(strayJury) === "Round “R” changed by Ann Admin") and
        (line(strayEnd) === "Round “R”: juror added by Ann Admin: Jane Juror") and
        (line(strayAsk) === "Round “R”: distribution to its jurors finished") and
        (line(unknownOutcome) === "Round “R” changed by Ann Admin: Files given out: 4") and
        (logText(unknownOutcome) === "Round settings changed")
    }
  }

  "a conflicts job's start and end" should {

    "read by their own lines, with the files asked, the reason and the counts" in {
      import RoundChanges.Path._
      val entries = Seq(
        entry(CoiDisqualify, Json.obj("coi" -> Json.obj("asked" -> 1200, "source" -> "tab"))),
        ended(CoiDisqualifyEnd, "finished", Json.obj("done" -> 1199, "already" -> 0, "skipped" -> 1)),
        entry(CoiRequalify, Json.obj("coi" -> Json.obj("asked" -> 3, "source" -> "tab", "reason" -> "conflict_ended"))),
        ended(CoiRequalifyEnd, "failed", Json.obj("done" -> 2, "already" -> 0, "skipped" -> 0, "reference" -> "ref7")),
        ended(CoiRequalifyEnd, "cancelled", Json.obj("done" -> 1, "already" -> 1, "skipped" -> 0)),
        // a reason this build doesn't know: as stored
        entry(CoiRequalify, Json.obj("coi" -> Json.obj("asked" -> 1, "reason" -> "later_reason"))))
      val skipped = "Files skipped (no longer a conflict of interest, or no longer in the round)"
      (entries.map(line(_)) === Seq(
        "Round “R”: disqualifying conflicts of interest, started by Ann Admin: Files asked: 1200",
        s"Round “R”: disqualifying conflicts of interest finished: Files changed: 1199; Files already as asked: 0; $skipped: 1",
        "Round “R”: requalifying files, started by Ann Admin: Files asked: 3; Reason: The conflict has ended",
        s"Round “R”: requalifying files failed: Files changed: 2; Files already as asked: 0; $skipped: 0; Reference: ref7",
        s"Round “R”: requalifying files cancelled by Ann Admin: Files changed: 1; Files already as asked: 1; $skipped: 0",
        "Round “R”: requalifying files, started by Ann Admin: Files asked: 1; Reason: later_reason")) and
        (entries.take(5).map(logText(_)) === Seq("Round conflicts of interest disqualifying started",
          "Round conflicts of interest disqualifying finished", "Round files requalifying started",
          "Round files requalifying failed", "Round files requalifying cancelled"))
    }

    "read an older build's end entry as it was written: the files asked for with it, distributed next or not and why" in {
      def end(more: JsObject) = ended(RoundChanges.Path.CoiDisqualifyEnd, "finished", Json.obj("done" -> 2) ++ more)
      val asked = "New files asked for with it"
      // the reason's arguments as stored (the round it names), else the round's number
      (items(end(Json.obj("newFiles" -> "not_distributed", "newFilesReason" -> "job.error.coi.then.jury",
        "newFilesArgs" -> Seq("3")))) ===
        s"Files changed: 2; $asked: not distributed: round 3's jurors can't take the files (check its jurors and jurors per file)") and
        (items(end(Json.obj("newFiles" -> "not_distributed", "newFilesReason" -> "job.error.coi.then.topup"))) ===
          s"Files changed: 2; $asked: not distributed: round 1 has no waiting files to give out " +
          "(it is not a distributed round of one or more jurors per file)") and
        (items(end(Json.obj("newFiles" -> "queued"))) === s"Files changed: 2; $asked: distributed next") and
        // a reason that is no message, and a word this build doesn't know: as stored, the reason left out
        (items(end(Json.obj("newFiles" -> "not_distributed", "newFilesReason" -> "no.such.key"))) ===
          s"Files changed: 2; $asked: not distributed") and
        (items(end(Json.obj("newFiles" -> "later"))) === s"Files changed: 2; $asked: later") and
        (RoundChangeText.Keys must containAllOf(Seq("round.change.coi.newfiles.queued",
          "round.change.coi.newfiles.not_distributed", "job.error.coi.then.failed", "job.error.coi.then.jury",
          "job.error.coi.then.topup", "job.error.coi.then.previous")))
    }
  }

  "an entry read by its path" should {

    "be a source edit, a change of the jurors per file and their Abandon, not its kind (F18), with the reason given" in {
      import ContestChangeJdbc.{RoundChanged, RoundFiltersReapplied}
      import RoundChanges.Path._
      val paths = Seq(
        (Reapply, RoundFiltersReapplied, "Round “R”: filters re-applied by Ann Admin", "Round filters re-applied", false),
        (SourceEdit, RoundFiltersReapplied, "Round “R”: source and filters changed by Ann Admin",
          "Round source and filters changed", true),
        (SourceEditAbandoned, RoundFiltersReapplied, "Round “R”: change of files abandoned by Ann Admin",
          "Round change of files abandoned", true),
        (SourceEditOutOfDate, RoundFiltersReapplied,
          "Round “R”: a change of files by Ann Admin was not applied (the round had changed since its preview)",
          "Round change of files not applied (the round had changed since its preview)", true),
        (Quorum, RoundChanged, "Round “R”: jurors per file changed by Ann Admin", "Round jurors per file changed", false),
        (QuorumAbandoned, RoundChanged, "Round “R”: change of jurors per file abandoned by Ann Admin",
          "Round change of jurors per file abandoned", true))
      foreach(paths) { case (path, kind, head, logged, hasReason) =>
        val c = entry(path, kind = kind, comment = Some(s" Why $path "))
        (line(c) aka path must_== head) and (logText(c) aka path must_== logged) and
          (RoundChangeText.reason(c) aka path must_== Option.when(hasReason)(s"Why $path"))
      }
    }

    "give no reason for a blank comment or none" in {
      (RoundChangeText.reason(entry(RoundChanges.Path.SourceEdit, comment = Some("   "))) must beNone) and
        (RoundChangeText.reason(entry(RoundChanges.Path.SourceEdit)) must beNone)
    }

    "name a kind this build doesn't know by its own key, its round's number '?' when not stored" in {
      val later = ContestChange(1, Some(10), None, 1, "round_later_kind", None, Json.obj(), None, Instant.EPOCH)
      (RoundChangeText.headKey(later) === "round.change.round_later_kind") and
        (RoundChangeText.logKey(later) === "series.change.round_later_kind") and
        (RoundChangeText.items(later) must beEmpty) and (RoundChangeText.number(later) === "?")
    }

    "read in every language with its round, its actor and no key left: each path and outcome" in {
      import RoundChanges.Path._
      val outcomes = RoundChanges.Outcome.All
      val all = Seq(entry(Edit), entry(Create, kind = ContestChangeJdbc.RoundCreated),
        entry(Reapply, kind = ContestChangeJdbc.RoundFiltersReapplied),
        entry(Edit, kind = ContestChangeJdbc.RoundTrackChanged),
        entry(SourceEdit), entry(SourceEditAbandoned), entry(SourceEditOutOfDate), entry(Quorum), entry(QuorumAbandoned),
        entry(ToContest),
        entry(NewFiles, Json.obj("newFiles" -> Json.obj("files" -> true, "listed" -> 2, "waiting" -> true))),
        jury(JurorAdd, Json.obj("juror" -> jane, "donors" -> Seq(bob))),
        jury(JurorAdd, Json.obj("juror" -> jane, "restart" -> true)),
        jury(JurorReassign, Json.obj("juror" -> bob, "toAll" -> true)), jury(JurorPause, Json.obj("juror" -> jane)),
        jury(JurorResume, Json.obj("juror" -> jane)),
        entry(CoiDisqualify, Json.obj("coi" -> Json.obj("asked" -> 3))),
        entry(CoiRequalify, Json.obj("coi" -> Json.obj("asked" -> 3, "reason" -> "mistaken_match"))),
        atSetupOf(12)) ++
        Seq(DistributionEnd, JurorAddEnd, JurorReassignEnd, CoiDisqualifyEnd, CoiRequalifyEnd).flatMap(p =>
          outcomes.map(o =>
            ended(p, o,
              Json.obj("files" -> 1, "jurors" -> 2, "toppedUp" -> 1, "moved" -> 1,
                "waiting" -> 1, "removed" -> 1, "done" -> 1, "already" -> 1, "skipped" -> 1, "reference" -> "ref",
                "newFiles" -> "queued"))))
      foreach(langs) { l =>
        val m = messages(l)
        foreach(all) { c =>
          val (text, logged) = (line(c)(m), logText(c)(m))
          val label = RoundLabel.of(round)(m)
          (text aka s"$l ${c.detail}" must contain(label)) and
            (text must not(beMatching("(?s).*(round\\.change|series\\.change|\\{\\d).*"))) and
            (logged aka s"$l log ${c.detail}" must not(beMatching("(?s).*(round\\.change|series\\.change|\\{\\d).*")))
        }
      }
    }
  }

  "the accounts an entry names" should {

    "be its juror, donors and receivers, and an end's juror, once each" in {
      val c = entry(RoundChanges.Path.JurorReassign,
        Json.obj("jury" -> Json.obj("juror" -> bob, "donors" -> Seq(jane), "receivers" -> Seq(jane, 23))))
      val end = ended(RoundChanges.Path.JurorAddEnd, "finished", Json.obj("juror" -> 24))
      (RoundChangeText.accountIds(c) === Seq(bob, jane, 23L)) and (RoundChangeText.accountIds(end) === Seq(24L)) and
        (RoundChangeText.accountIds(entry(RoundChanges.Path.Edit)) must beEmpty)
    }

    "name an account by its name, else by its wiki account, else by its id, never by its email" in {
      val named = User(" Jane Juror ", "jane@example.com", Some(21))
      val wiki = User("", "wiki@example.com", Some(22), wikiAccount = Some("WikiJuror"))
      val bare = User(" ", "bare@example.com", Some(23), wikiAccount = Some(" "))
      val accounts = RoundChangeText.accountNames(Seq(named, wiki, bare))
      (accounts === Map(21L -> "Jane Juror", 22L -> "WikiJuror", 23L -> "#23")) and
        (RoundChangeText.account(24, accounts) === "#24") and (RoundChangeText.account(21,
          Map(21L -> " ")) === "#21") and
        (accounts.values.mkString must not(contain("@")))
    }
  }

  "the templates" should {

    "escape what an account typed in the items: the name setting's values, an account's name, a cut value's " +
      "title, a basis' text (the statistics' head and the change log's actor column: RoundChangesSpec)" in {
        val c = entry(RoundChanges.Path.JurorAdd,
          Json.obj("jury" -> Json.obj("juror" -> jane),
            "changed" -> Json.obj(
              "name" -> Json.obj("from" -> "<b>Old</b>", "to" -> "R & \"D\" <script>x</script>"),
              "monuments" -> Json.obj("from" -> JsNull, "to" -> ("\" onmouseover=\"alert(1)" * 4)),
              "topImages" -> Json.obj("from" -> 1, "to" -> 2)),
            RoundChanges.TopImagesBasis -> Json.obj("how" -> "candidate",
              "reasons" -> Seq(Json.obj("key" -> "top.n.reason.drop", "args" -> Seq("<i>7</i>", "6"))))))
        val body = html.roundChangeItems(c, Map(jane -> "<img src=x onerror=alert(1)>")).body
        val spans = Jsoup.parseBodyFragment(body).select("span.round-change-item").asScala
        val monuments = spans.find(_.attr("data-field") == "monuments")
        (body must not(contain("<b>"))) and (body must not(contain("<script"))) and (body must not(contain("<img"))) and
          (body must not(contain("<i>"))) and (body must contain("&lt;script&gt;")) and
          (spans.map(_.text) === Seq("<img src=x onerror=alert(1)>", "Name: <b>Old</b> → R & \"D\" <script>x</script>",
            s"Top files: 1 → 2 (chosen from the candidate cuts: scores drop <i>7</i> → 6)",
            s"Monument ids: — → ${("\" onmouseover=\"alert(1)" * 4).take(59)}…")) and
          (monuments.map(_.attr("title")) must beSome(s"— → ${"\" onmouseover=\"alert(1)" * 4}")) and
          (spans.exists(_.hasAttr("onmouseover")) must beFalse)
      }

    "show a round's entries in the change log: its kind by path, its round's number, the accounts it names and its " +
      "reason as plain text" in {
        // a comment on an entry of no reason's path: not shown
        val edit = entry(RoundChanges.Path.Edit,
          Json.obj("number" -> 3, "changed" -> Json.obj("name" -> Json.obj("from" -> "R", "to" -> "R2"))),
          comment = Some("Not shown"))
        val add = jury(RoundChanges.Path.JurorAdd, Json.obj("juror" -> jane))
        val source = entry(RoundChanges.Path.SourceEdit, kind = ContestChangeJdbc.RoundFiltersReapplied,
          comment = Some("<b>Only</b> 1 Mpx"))
        // the actors' names apart from the accounts an entry names: each read where it belongs
        val body = html.series.changeLog(Seq(edit, add, source), Map(1L -> "Ann Admin", jane -> "Actor name"), "log",
          Map(jane -> "Jane Juror")).body
        val rows = Jsoup.parse(body).select("tr.contest-change").asScala.toSeq
        (rows.map(_.select("td").asScala.map(_.ownText).toSeq.drop(1)) === Seq(
          Seq("Round settings changed", "", "Ann Admin", "Round 3:"),
          Seq("Round juror added", "", "Ann Admin", "Round 1:"),
          Seq("Round source and filters changed", "", "Ann Admin", "Round 1"))) and
          (rows.map(_.select("td").last.select(".round-change-item").text) === Seq("Name: R → R2", "Jane Juror",
            "")) and
          (rows.map(_.select("td").get(2).text) === Seq("#10", "#10", "#10")) and
          (rows.map(_.select(".round-change-reason").text) === Seq("", "", "Reason: <b>Only</b> 1 Mpx")) and
          (body must contain("&lt;b&gt;Only&lt;/b&gt; 1 Mpx")) and (body must not(contain("<b>Only"))) and
          (body must not(contain("Not shown")))
      }
  }

  private def atSetupOf(jurors: Int): ContestChange =
    ContestChange(1, Some(10), None, 1, ContestChangeJdbc.RoundChanged, None,
      RoundChanges.detail(round, RoundChanges.Path.Jurors, Nil) ++ RoundChanges.distributed(jurors, 0, atSetup = true,
        Seq("rates" -> JsString("Yes/No"))),
      None, Instant.EPOCH)
}
