package security

import org.specs2.mutable.Specification

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

/** `views.RoundLabel.relabel` names a round by its label where a message's English text puts an argument right after
  * the word "round" (`round {1}`): there the argument is a round's **number**. A round's **id** is written otherwise
  * ("This round (id {0})"), or a live round's number would be read from an id and the wrong round named (review N1
  * of fix/round-texts). This guard scans `app/` for refusals and job errors built with a key and a `Seq(…)` of
  * arguments (`JobError`, `ExcludeRoundsRefusal`, `Refused`, `refuse`, `ReviewRefused`, `RetryRefusal`) and fails
  * where an argument that reads as an id (`getId`, `roundId`, `ids`, `.id`) sits at a position the key's English
  * text puts right after "round".
  *
  * What it doesn't cover (a text scan, not a parser; review covers the rest):
  *  - an id is spotted only by the argument's name (`getId`, `*Id`, `*Ids`, `.id`): a `Seq(x.toString)` holding an
  *    id gets through;
  *  - only a literal `Seq(…)` second argument of those six constructors is read: not a varargs refusal
  *    (`RoundService.refused(key, args: String*)`), `reRender`, `withError` or `ValidationError`, nor a template's
  *    `Messages(…)`;
  *  - a key it can't resolve (a variable, a key built at run time, a constant it doesn't find) is skipped: the
  *    second example counts and prints those constructions.
  */
class RoundArgIdsSpec extends Specification {

  private val sources = SourceScan.files("app", ".scala")

  /** `conf/messages.en`: key → pattern. */
  private lazy val english: Map[String, String] =
    new String(Files.readAllBytes(Paths.get("conf/messages.en")), UTF_8).split('\n').toSeq
      .flatMap(l => """^\s*([^#=\s][^=\s]*)\s*=\s?(.*)$""".r.findFirstMatchIn(l).map(m => m.group(1) -> m.group(2)))
      .toMap

  /** The same rule as `views.RoundLabel.roundArgs`: `{i}` alone right after "round". */
  private def roundPositions(pattern: String): Set[Int] =
    """(?i)\bround \{\s*(\d+)\s*\}""".r.findAllMatchIn(pattern).map(_.group(1).toInt).toSet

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
    if (e.startsWith("\"")) Seq(e.stripPrefix("\"").stripSuffix("\""))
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
    val parts = scala.collection.mutable.ListBuffer.empty[String]
    var depth = 0
    var start = 0
    text.indices.foreach { i =>
      text.charAt(i) match {
        case '(' | '[' | '{' => depth += 1
        case ')' | ']' | '}' => depth -= 1
        case ',' if depth == 0 => parts += text.substring(start, i); start = i + 1
        case _ =>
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
      key                 <- keys
      pattern             <- english.get(key).toSeq
      i                   <- roundPositions(pattern).toSeq.sorted
      arg                 <- args.lift(i).toSeq
      if IdLike.findFirstIn(arg).isDefined
    } yield s"$where: $key's {$i} is $arg"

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

    "read the constructions it guards (a scan that finds nothing guards nothing), and list those it skips" in {
      val unresolved = built.filterNot(_._2.exists(english.contains))
      println(s"RoundArgIdsSpec: ${unresolved.size} of ${built.size} constructions with a key not resolved, not checked:" +
        unresolved.map { case (where, keys, _) => s"\n  $where ${keys.mkString("[", ", ", "]")}" }.mkString)
      (built.size must beGreaterThan(50)) and (built.size - unresolved.size must beGreaterThan(40))
    }
  }
}
