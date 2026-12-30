package security
package output

import org.specs2.mutable.Specification

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import scala.collection.mutable.ListBuffer

/** `views.RoundLabel.relabel` names a round by its label where a message's English text puts an argument right after
  * the word "round" (`round {1}`): there the argument is a round's **number**. A round's **id** is written otherwise
  * ("This round (id {0})"), or a live round's number would be read from an id and the wrong round named (review N1
  * of fix/round-texts). This guard scans `app/` for three kinds of construction, each with its own rule, where an
  * argument sits right after "round" or "rounds" in the key's English text (`round {1}`, `Previous round {0}`,
  * `rounds {1}`, `round #{0}`, `round ({0})`):
  *  - refusals and job errors built with a key and a `Seq(…)` of arguments (`JobError`, `ExcludeRoundsRefusal`,
  *    `Refused`, `refuse`, `ReviewRefused`, `RetryRefusal`), relabelled where shown: the argument must not read as an
  *    id (`getId`, `roundId`, `ids`, `.id`);
  *  - a message looked up in Scala or a template (`Messages(…)`, `messages(…)`, a local `m(…)`, `messagesApi(…)`,
  *    `messagesApi.preferred(…)(…)`), shown
  *    as it is: the argument must read as a round's label or number (`RoundLabel.`, `label`, `number`), as `views`'
  *    helpers name them, or be in [[Allowed]] with its reason (a page's ids or names in a variable read as neither);
  *  - a job's title (`JobTitle.Plain`, `JobTitle.OfRound`): no argument of the job's sits after "round", but an
  *    `OfRound`'s `{0}`, the round's label put in where the title is shown (`views.JobTitleText`).
  *
  * What it doesn't cover (a text scan, not a parser; review covers the rest):
  *  - "round: {0}": after a colon comes a reason, a count or a list ("Could not create the round: {0}", "rounds: {0}"),
  *    not a round's name, so it isn't read as one;
  *  - a `Messages` under another name than those above, and a key passed on to a helper that looks it up
  *    (`withGlobalError`, `refused(…)`, `SettingLock.Locked`);
  *  - in a refusal, an id is spotted only by the argument's name (`getId`, `*Id`, `*Ids`, `.id`): a `Seq(x.toString)`
  *    holding an id gets through; in a message, a variable named `label` or `number` holding an id gets through;
  *  - only a literal `Seq(…)` second argument of those six constructors is read: not a varargs refusal
  *    (`RoundService.refused(key, args: String*)`), `reRender`, `withError` or `ValidationError`;
  *  - a key it can't resolve (a variable, a key built at run time, a constant it doesn't find) is skipped: the
  *    examples below count and print those constructions.
  */
class RoundArgIdsSpec extends Specification {
  sequential

  private val sources = SourceScan.files("app", ".scala")

  /** The Scala sources and the templates: where a message is looked up and shown. */
  private val pages = SourceScan.files("app", ".scala", ".scala.html")

  /** `conf/messages.en`: key → pattern. */
  private lazy val english: Map[String, String] =
    new String(Files.readAllBytes(Paths.get("conf/messages.en")), UTF_8).split('\n').toSeq
      .flatMap(l => """^\s*([^#=\s][^=\s]*)\s*=\s?(.*)$""".r.findFirstMatchIn(l).map(m => m.group(1) -> m.group(2)))
      .toMap

  /** `views.RoundLabel.roundArgs`' rule, `{i}` alone right after "round", and after "rounds" too (a list: "rounds
    * {1}–{2}"; a count of rounds, as "rounds {2}" in `wiki.taken.activity`, is in [[Allowed]]), and after "round #" or
    * "round (".
    */
  private def roundPositions(pattern: String): Set[Int] =
    """(?i)\brounds? [#(]?\{\s*(\d+)\s*\}""".r.findAllMatchIn(pattern).map(_.group(1).toInt).toSet

  /** Constants holding a message key: name → (the file's object, its key), every definition. */
  private lazy val constants: Map[String, Seq[(String, String, String)]] =
    sources.flatMap { s =>
      val obj = s.path.split('/').last.stripSuffix(".scala")
      """\bval\s+(\w+)\s*(?::\s*String)?\s*=\s*"([a-z][\w.-]*)"""".r.findAllMatchIn(s.text)
        .map(m => (m.group(1), (s.path, obj, m.group(2))))
    }.groupMap(_._1)(_._2)

  /** The keys `expr` may be: a literal, or a constant: qualified by its object; else this file's; else an imported
    * object's (`import X._`, `import X.{…}`, `import X.Name`); else any (every candidate is checked).
    */
  private def keysOf(expr: String, path: String, text: String): Seq[String] = {
    val e = expr.trim
    val literals = """"([a-z][\w.-]*)"""".r.findAllMatchIn(e).map(_.group(1)).toSeq
    if (e.startsWith("\"") && !e.contains('+')) Seq(e.stripPrefix("\"").stripSuffix("\""))
    // a key chosen in place (`if (all) "a.missing" else "a.missing.some"`): each of them
    else if (literals.nonEmpty && !e.contains('+')) literals
    else if (literals.nonEmpty) Nil
    else {
      val parts = e.split('.')
      val name = parts.last
      val all = constants.getOrElse(name, Nil)
      def imported(obj: String) = s"""import\\s+(?:[\\w.]+\\.)?$obj\\.(?:_|\\{[^}]*\\b$name\\b[^}]*\\}|$name\\b)""".r
        .findFirstIn(text).isDefined
      val qualified = if (parts.length > 1) all.filter(_._2 == parts(parts.length - 2)) else Nil
      val local = all.filter(_._1 == path)
      val viaImport = all.filter(c => imported(c._2))
      Seq(qualified, local, viaImport, all).find(_.nonEmpty).getOrElse(Nil).map(_._3)
    }
  }

  /** `text`'s top-level, comma-separated parts. */
  private def split(text: String): Seq[String] = {
    val parts = ListBuffer.empty[String]
    var depth = 0
    var start = 0
    var quoted = false
    text.indices.foreach { i =>
      text.charAt(i) match {
        case '"'               => quoted = !quoted
        case _ if quoted       =>
        case '(' | '[' | '{'   => depth += 1
        case ')' | ']' | '}'   => depth -= 1
        case ',' if depth == 0 => parts += text.substring(start, i); start = i + 1
        case _                 =>
      }
    }
    (parts += text.substring(start)).toSeq.map(_.trim)
  }

  private val IdLike = """getId|\b[a-z]*Ids?\b|\bids?\b|\.id\b""".r

  private val Construction = """\b(?:JobError|ExcludeRoundsRefusal|Refused|refuse|ReviewRefused|RetryRefusal)\(""".r

  /** Each construction in `s` with a key and a `Seq(…)` of arguments: (where, its keys, its arguments). */
  private def constructionsIn(s: SourceScan.Source): Seq[(String, Seq[String], Seq[String])] =
    Construction.findAllMatchIn(s.text).toSeq.flatMap { m =>
      split(SourceScan.callText(s.text, m.end)) match {
        case key +: seqArg +: _ if seqArg.startsWith("Seq(") =>
          val args = split(SourceScan.callText(seqArg, 4).stripSuffix(")"))
          Some((s"${s.path}:${s.lineOf(m.start)}", keysOf(key, s.path, s.text), args))
        case _ => None
      }
    }

  private lazy val built: Seq[(String, Seq[String], Seq[String])] = sources.flatMap(constructionsIn)

  /** The constructions of `found` with an id-like argument where its key's English text names a round's number. */
  private def violations(found: Seq[(String, Seq[String], Seq[String])]): Seq[String] =
    for {
      (where, keys, args) <- found
      key <- keys
      pattern <- english.get(key).toSeq
      i <- roundPositions(pattern).toSeq.sorted
      arg <- args.lift(i).toSeq
      if IdLike.findFirstIn(arg).isDefined
    } yield s"$where: $key's {$i} is $arg"

  /** A message looked up where it is shown: `Messages(`, `messages(`, a local alias `m(`, `messagesApi(` (its key; the
    * language follows), `messagesApi.preferred(request)(`.
    */
  private val Lookup =
    """(?<![\w.])(?:Messages|messages|m|messagesApi)\(|\.preferred\([^()\n]*(?:\([^()\n]*\))?[^()\n]*\)\(""".r

  /** An argument that reads as a round's label or number, as `views` names them: `RoundLabel.of(…)`, a value named
    * `label`, anything with `number` in its name (`r.number`, `RoundChangeText.number(c)`, `form("number")`).
    */
  private val NamesRound = """RoundLabel\.|\blabel\b|(?i:number)""".r

  /** Messages shown with an argument right after "round(s)" that reads as neither, each where and why it is fine. */
  private val Allowed: Map[(String, String), String] = Map(
    ("app/views/editUser.scala.html", "wiki.taken.activity") -> "\"rounds {2}\" is a count of the account's rounds",
    ("app/views/editUser.scala.html", "wiki.taken.activity.all") -> "\"rounds {2}\" is a count of the account's rounds",
    ("app/views/round/jurorsForm.scala.html", "round.average.rule.change.later") ->
      "ScoreRuleWarning.laterRoundsText: each later round by RoundLabel.of",
    ("app/views/round/jurors/rating.scala.html", "round.average.rule.change.later") ->
      "ScoreRuleWarning.laterRoundsText: each later round by RoundLabel.of"
  )

  /** Each message lookup in `s` with a key: (where, the file, its keys, its arguments after the key). */
  private def lookupsIn(s: SourceScan.Source): Seq[(String, String, Seq[String], Seq[String])] =
    Lookup.findAllMatchIn(s.text).toSeq.flatMap { m =>
      split(SourceScan.callText(s.text, m.end).stripSuffix(")")) match {
        case key +: args if key.nonEmpty =>
          Some((s"${s.path}:${s.lineOf(m.start)}", s.path, keysOf(key, s.path, s.text), args))
        case _ => None
      }
    }

  private lazy val looked: Seq[(String, String, Seq[String], Seq[String])] = pages.flatMap(lookupsIn)

  /** The lookups of `found` with an argument right after "round(s)" in the key's English text that reads as neither a
    * round's label nor its number, and isn't [[Allowed]].
    */
  private def lookupViolations(found: Seq[(String, String, Seq[String], Seq[String])]): Seq[String] =
    for {
      (where, path, keys, args) <- found
      key <- keys
      pattern <- english.get(key).toSeq
      i <- roundPositions(pattern).toSeq.sorted
      arg <- args.lift(i).toSeq
      if NamesRound.findFirstIn(arg).isEmpty && !Allowed.contains(path -> key)
    } yield s"$where: $key's {$i} is $arg"

  /** A title built (not a `case JobTitle.Plain(…)` that takes one apart). */
  private val TitleConstruction = """(?<!case )\bJobTitle\.(Plain|OfRound)\(""".r

  /** Each job title built in `s`: (where, its kind, its keys). */
  private def titlesIn(s: SourceScan.Source): Seq[(String, String, Seq[String])] =
    TitleConstruction.findAllMatchIn(s.text).toSeq.flatMap { m =>
      split(SourceScan.callText(s.text, m.end).stripSuffix(")")).headOption.filter(_.nonEmpty)
        .map(key => (s"${s.path}:${s.lineOf(m.start)}", m.group(1), keysOf(key, s.path, s.text)))
    }

  private lazy val titles: Seq[(String, String, Seq[String])] = sources.flatMap(titlesIn)

  /** The titles of `found` whose key's English text puts one of the job's arguments right after "round(s)": any of a
    * `Plain` title's, any but an `OfRound`'s `{0}` (the round's label, put in where shown).
    */
  private def titleViolations(found: Seq[(String, String, Seq[String])]): Seq[String] =
    for {
      (where, kind, keys) <- found
      key <- keys
      pattern <- english.get(key).toSeq
      i <- roundPositions(pattern).toSeq.sorted
      if kind == "Plain" || i != 0
    } yield s"$where: $key's {$i} is the job's argument, not the round's label ($kind)"

  "a round's id in a refusal or a job error" should {

    "never sit where the key's English text puts a round's number, right after \"round\" (review N1)" in {
      violations(built) must beEmpty
    }

    "be flagged by the scan, a round's number not (a bad and a good example, testing practices §4.2)" in {
      // "error.exclude.rounds.busy" is "Round {0}, to leave out, …": its {0} names a round by its number
      def scan(arg: String, key: String) =
        violations(constructionsIn(SourceScan.Source("app/Example.scala",
          s"""object Example { def refuse(round: Round) = ExcludeRoundsRefusal($key, Seq($arg)) }""")))
      val (literal, constant) = ("\"error.exclude.rounds.busy\"", "RoundDistributionHandler.ExcludeRoundsBusy")
      (english.get("error.exclude.rounds.busy").toSeq.flatMap(roundPositions) === Seq(0)) and
        (scan("round.getId.toString", literal) must haveSize(1)) and
        (scan("round.getId.toString", constant) must haveSize(1)) and
        (scan("roundId.toString", literal) must haveSize(1)) and
        (scan("round.number.toString", literal) must beEmpty) and
        (scan("round.number.toString", constant) must beEmpty)
    }

    "be flagged in each construction the scan reads, and in each way an id is named (it is not vacuous)" in {
      // "error.exclude.rounds.busy" is "Round {0}, to leave out, …": its {0} names a round by its number
      def scan(construction: String, arg: String) =
        violations(constructionsIn(SourceScan.Source("app/Example.scala",
          s"""object Example { def refuse(round: Round) = $construction("error.exclude.rounds.busy", Seq($arg)) }""")))
      val constructions = Seq("JobError", "ExcludeRoundsRefusal", "Refused", "refuse", "ReviewRefused", "RetryRefusal")
      val ids = Seq("round.getId.toString", "roundId.toString", "roundIds.head.toString", "ids.mkString(\", \")",
        "id.toString", "round.id.toString")
      (constructions.filterNot(c => scan(c, "round.getId.toString").size == 1) aka "constructions not flagged" must
        beEmpty) and
        (ids.filterNot(i => scan("JobError", i).size == 1) aka "ids not flagged" must beEmpty) and
        (constructions.flatMap(c => scan(c, "round.number.toString")) must beEmpty)
    }

    "read the constructions it guards (a scan that finds nothing guards nothing), and list those it skips" in {
      val unresolved = built.filterNot(_._2.exists(english.contains))
      println(
        s"RoundArgIdsSpec: ${unresolved.size} of ${built.size} constructions with a key not resolved, not checked:" +
          unresolved.map { case (where, keys, _) => s"\n  $where ${keys.mkString("[", ", ", "]")}" }.mkString
      )
      (built.size must beGreaterThan(50)) and (built.size - unresolved.size must beGreaterThan(40))
    }
  }

  "a round's id in a message a page shows (a template or Scala)" should {

    "never sit right after \"round\": there a round is named by its label or number (RoundLabel)" in {
      lookupViolations(looked) must beEmpty
    }

    "be flagged by the scan, a round's label or number not (bad and good examples, testing practices §4.2)" in {
      // "round.wait.link" is "Round {0} on the Rounds list"; "round.wait.done" is "Round {0} has finished. …"
      def scan(call: String) =
        lookupViolations(lookupsIn(SourceScan.Source("app/views/example.scala.html", s"<p>@$call</p>")))
      (english.get("round.wait.link").toSeq.flatMap(roundPositions) === Seq(0)) and
        (roundPositions("Round #{0}, round ({1}), rounds {2}–{3}; the round: {4}, round {5,number}") === Set(0, 1,
          2)) and
        (scan("""m("round.wait.link", r.getId)""") must haveSize(1)) and
        (scan("""Messages("round.wait.link", round.getId)""") must haveSize(1)) and
        // the shape of round.track.previous.missing before fix/round-names-not-ids: ids in a name that says nothing
        (scan("""Messages("round.wait.link", gone.mkString(", "))""") must haveSize(1)) and
        (scan("""Messages(if (done) "round.wait.done" else "round.wait.link", round.id)""") must haveSize(2)) and
        (scan("""messagesApi.preferred(request)("round.wait.link", roundId.toString)""") must haveSize(1)) and
        (scan("""Messages("round.wait.link", views.RoundLabel.of(round))""") must beEmpty) and
        (scan("""Messages("round.wait.link", round.number.toString)""") must beEmpty) and
        (scan("""Messages("round.wait.link", label)""") must beEmpty)
    }

    "be flagged in each form of a lookup, and not in a call that only ends in m (it is not vacuous)" in {
      // "round.wait.link" is "Round {0} on the Rounds list"
      def scan(call: String) =
        lookupViolations(lookupsIn(SourceScan.Source("app/views/example.scala.html", s"<p>@$call</p>")))
      val lookups = Seq("""Messages("round.wait.link", round.getId)""", """messages("round.wait.link", round.getId)""",
        """m("round.wait.link", round.getId)""", """messagesApi("round.wait.link", round.getId)(lang)""",
        """messagesApi.preferred(request)("round.wait.link", round.getId)""",
        """messagesApi.preferred(Seq(lang))("round.wait.link", round.getId)""")
      (lookups.filterNot(l => scan(l).size == 1) aka "lookups not flagged" must beEmpty) and
        (scan("""form("round.wait.link", round.getId)""") must beEmpty) and
        (scan("""texts.m("round.wait.link", round.getId)""") must beEmpty)
    }

    "read the lookups it guards, templates' too, and list the allowed ones it no longer finds" in {
      val checked = looked.filter(_._3.exists(english.contains))
      println(s"RoundArgIdsSpec: ${checked.size} of ${looked.size} message lookups with a key it resolves, checked")
      val stale = Allowed.keySet.filterNot { case (path, key) =>
        looked.exists(l => l._2 == path && l._3.contains(key))
      }
      (looked.count(_._2.endsWith(".scala.html")) must beGreaterThan(1000)) and
        (checked.size must beGreaterThan(1000)) and
        (stale aka "allowed lookups no longer in app/" must beEmpty)
    }
  }

  "a job's title" should {

    "never put the job's argument right after \"round\": the round is the title's own, named where shown" in {
      titleViolations(titles) must beEmpty
    }

    "be flagged by the scan, a round's label not (bad and good examples, testing practices §4.2)" in {
      // "job.title.round.distribute" is "Distributing images to round {0}"; "comments.report.author.gallery" is
      // "Gallery of juror {0} in round {1}"
      def scan(title: String) =
        titleViolations(
          titlesIn(SourceScan.Source("app/Example.scala", s"object Example { def title(job: Job) = $title }"))
        )
      (scan(
        """JobTitle.Plain("job.title.round.distribute", Seq(job.subjectId.getOrElse("?").toString))""") must haveSize(
        1)) and
        (scan(
          """JobTitle.OfRound("comments.report.author.gallery", job.subjectId, Seq(roundId.toString))""") must haveSize(
          1)) and
        (scan("""JobTitle.OfRound("job.title.round.distribute", job.subjectId)""") must beEmpty) and
        (scan("""JobTitle.OfRound("job.title.round.reassign", job.subjectId, Seq(from.toString))""") must beEmpty) and
        (scan("""JobTitle.Plain("job.title.import", Seq(p.source))""") must beEmpty)
    }

    "be read where a title is built, not where one is taken apart (it is not vacuous)" in {
      def titlesOf(text: String) = titlesIn(SourceScan.Source("app/Example.scala", s"object Example { $text }"))
      (titlesOf("""def t = JobTitle.Plain("job.title.import", Seq(p.source))""").map(_._2) === Seq("Plain")) and
        (titlesOf("""def t(job: Job) = JobTitle.OfRound("job.title.round.distribute", job.subjectId)""").map(_._2) ===
          Seq("OfRound")) and
        // built in a case's body: only the pattern's own `case JobTitle.…(` is a title taken apart
        (titlesOf(
          """def t(p: Option[String]) = p match { case Some(p) => JobTitle.Plain("job.title.import", Seq(p)) }""")
          .map(_._2) === Seq("Plain")) and
        (titlesOf(
          """def k(t: JobTitle) = t match { case JobTitle.Plain(key, _) => key; case JobTitle.OfRound(key, _, _) => key }""") must beEmpty)
    }

    "read every handler's title, each key resolved" in {
      val resolved = titles.filter(_._3.exists(english.contains))
      // the handlers' titles: at least one construction each
      val handlers = """override def title\(job: Job\): JobTitle""".r.findAllMatchIn(sources.map(_.text).mkString).size
      println(s"RoundArgIdsSpec: ${titles.size - resolved.size} of ${titles.size} job titles with a key not resolved:" +
        titles.filterNot(resolved.contains).map { case (where, _, keys) =>
          s"\n  $where ${keys.mkString("[", ", ", "]")}"
        }.mkString)
      (handlers must beGreaterThanOrEqualTo(12)) and (titles.size must beGreaterThanOrEqualTo(handlers + 10)) and
        (titles.filterNot(resolved.contains) aka "titles whose key isn't resolved" must beEmpty)
    }
  }
}
