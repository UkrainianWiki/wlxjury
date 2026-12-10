package views

import controllers.{ListOrder, LoginController, Theme}
import db.scalikejdbc.{MediaType, User}
import org.intracer.wmua.{BinaryOrder, CategoryCombine, Criterion}
import org.specs2.mutable.Specification
import play.api.i18n.Messages.{parse, UrlMessageSource}

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters._

/** Every message key the app uses is in all four messages files, and the files have the same
  * keys, so no page falls back to a raw key or to English in one language.
  *
  * The keys are read from the sources in `app/`: literal `Messages("…")` calls, string literals
  * passed to the helpers that look them up (`main`, `snippets.submit`, `errorPage`, …), and,
  * for keys built at run time, the values they are built from ([[dynamicKeys]]). A new helper
  * taking a key, or a key built in a new way, needs a pattern or an entry here.
  */
class MessagesCompletenessSpec extends Specification {

  private val langs = Seq("en", "fr", "uk", "ru")

  private def file(lang: String) = Paths.get(s"conf/messages.$lang")

  /** What goes wrong with a message's apostrophes ("keep every apostrophe when formatted"): a lone
    * ', a pattern that does not format, or an output for 0, 1, 2 or 5 that differs from the one
    * with each '''' and '' as a marker character put back as '.
    */
  private def apostropheProblems(v: String, locale: java.util.Locale): Seq[String] = {
    val marker = '\u0001'
    def format(pattern: String, n: Long) =
      new java.text.MessageFormat(pattern, locale).format(Array.fill[AnyRef](10)(Long.box(n)))
    val marked = v.replace("''''", marker.toString).replace("''", marker.toString)
    if (marked.contains('\'')) Seq("a lone '")
    else
      Seq(0L, 1L, 2L, 5L).flatMap { n =>
        scala.util.Try((format(v, n), format(marked, n).replace(marker, '\''))) match {
          case scala.util.Failure(e)                         => Seq(s"does not format ($e)")
          case scala.util.Success((out, want)) if out != want => Seq(s"(n=$n) «$out», not «$want»")
          case _                                             => Nil
        }
      }.distinct
  }

  /** A file's messages, parsed by Play's own parser (comments, continuations, escapes). */
  private def messagesOf(lang: String): Map[String, String] =
    parse(UrlMessageSource(file(lang).toUri.toURL), s"messages.$lang") match {
      case Right(messages) => messages
      case Left(error)     => throw error
    }

  private lazy val parsed: Map[String, Map[String, String]] = langs.map(l => l -> messagesOf(l)).toMap
  private lazy val files: Map[String, Set[String]]          = parsed.view.mapValues(_.keySet).toMap
  private def values(lang: String): Map[String, String]     = parsed(lang)

  /** The keys of a file's lines, repeated ones included (the parser keeps the last). */
  private def keyLines(lang: String): Seq[String] =
    new String(Files.readAllBytes(file(lang)), UTF_8).linesIterator
      .flatMap("^\\s*([a-zA-Z0-9$_.-]+)\\s*=".r.findFirstMatchIn(_).map(_.group(1)))
      .toSeq

  /** The app's Scala and Twirl sources, without Twirl comments and whole-line `//` comments. */
  private lazy val sources: Seq[(String, String)] = {
    val walk = Files.walk(Paths.get("app"))
    try
      walk.iterator.asScala
        .filter(p => Files.isRegularFile(p) && (p.toString.endsWith(".scala") || p.toString.endsWith(".scala.html")))
        .toList
        .map { (p: Path) =>
          val text = new String(Files.readAllBytes(p), UTF_8)
            .replaceAll("(?s)@\\*.*?\\*@", "")
            .replaceAll("(?m)^\\s*//.*$", "")
          p.toString.replace('\\', '/') -> text
        }
    finally walk.close()
  }

  private val str = "\"([^\"\\\\]+)\""

  /** A literal key in a lookup; one followed by `+` is a prefix ([[prefixes]]). */
  private val lookup = ("\\b(?:Messages|messages)\\s*\\(\\s*" + str + "(\\s*\\+)?").r

  /** String literals passed to code that looks them up as keys. */
  private val keyArguments = Seq(
    "\\b(?:main|mainAdmin)\\(\\s*" + str,                             // a page's title
    "snippets\\.(?:submit|collapsible)\\(\\s*" + str,
    "snippets\\.button\\([^\\n]*,\\s*" + str + "\\)",
    "sideSection\\(\"[^\"]*\",\\s*" + str,
    "errorPage\\([^\\n]*?" + str + ",\\s*" + str,                     // title and message
    "SelectionItem\\(" + str + "(?![^\\n]*localized = false)",
    "RegionMenu\\(\"[^\"]*\",\\s*" + str + ",\\s*" + str,
    "AccessSuggestion\\([^\\n]*?\"(access\\.[a-z.]+)\"",
    "JobTitle\\.(?:Plain|OfRound)\\(\\s*" + str,                       // a job's title (services.jobs.JobTitle)
    "reRender\\([^,\\n]+,\\s*" + str,
    "withGlobalError\\(\\s*" + str,
    "withError\\(\"[^\"]+\",\\s*" + str,
    "verifying\\s*\\(\\s*" + str,
    "@link\\([^\\n]*?\"(pager\\.[a-z]+)\"",
    "\"((?:error|vote\\.error|access\\.denied)\\.[a-zA-Z.]+)\"" // error keys, often held in a value first
  ).map(_.r)

  /** Keys built from a prefix and a value: the values each prefix takes. */
  private val prefixes: Map[String, Seq[String]] = Map(
    "role."  -> (User.FORM_ROLES.filterNot(_ == User.NO_ROLE) :+ User.ROOT_ROLE), // accessDenied
    "theme." -> Theme.All.map(_.value),
    "style." -> controllers.Style.All.map(_.value), // logged.scala.html's Appearance menu, Style.label
    "coi.requalify.reason." -> db.scalikejdbc.RoundConflicts.RequalifyReason.All, // round/files/disqualified.scala.html
    "coi.code." -> db.scalikejdbc.RoundImageJdbc.DqCode.All,                        // round/files/disqualified.scala.html
    "coi.event." -> db.scalikejdbc.RoundImageEventJdbc.Action.All,                  // round/files/disqualified.scala.html
    "coi.status." -> (db.scalikejdbc.RoundImageJdbc.Status.All :+ "removed"),       // round/files/disqualified.scala.html
    "round.review.added." -> db.scalikejdbc.RoundImageJdbc.AddedHow.All,             // roundReviewHead.scala.html
    "round.review.tab." -> controllers.RoundReviewController.PageTabs,           // roundReviewHead.scala.html
    "round.rules.section." -> Seq("name", "files", "new-files"),                     // round/rules/section.scala.html
    "round.review.match." -> views.Plural.Forms,                                     // roundReviewHead.scala.html, by N's plural form
    "round.distributed.files." -> views.Plural.Forms,                                // DistributedNotice: the files given out, by plural form
    "round.distributed.jurors." -> views.Plural.Forms,                               // DistributedNotice: to how many jurors, by plural form
    "round.source." -> services.distribution.RoundSourceSnapshot.Modes.filterNot(_ == "all"), // editRound: the source choices
    "round.source.all." -> views.Plural.Forms,                                       // editRound: all contest files, by N's plural form
    "round.source.show." -> services.distribution.RoundSourceSnapshot.Show.Values,                // round/files/lines' status tabs
    "round.source.reason." -> services.distribution.RoundSourceSnapshot.BreakdownCodes,           // snippets/sourceReasons (V124)
    "round.source.preview.tab." -> services.distribution.SourcePreview.Category.Tabs,       // round/sourcePreview's tabs
    "round.source.preview.about." -> services.distribution.SourcePreview.Category.Tabs,     // and each tab's line
    "round.source.preview.sub." -> Seq(services.distribution.SourcePreview.Category.AddedReplacing,
      services.distribution.SourcePreview.Category.DqPassing,
      services.distribution.SourcePreview.Category.ExceptionsNotMatching),                  // its sub-counts
    // linkStatus.scala.html: AccountToken.Status.key, and its time's text
    "link.status." -> Seq("active", "used", "expired", "revoked").flatMap(s => Seq(s, s"$s.at")),
    "link.purpose." -> db.scalikejdbc.AccountTokenJdbc.SetsPassword,                // editUser's set-password links
    "account.change.field." -> db.scalikejdbc.AccountChangeJdbc.Fields,             // accountChangeTable.scala.html
    "round.juror.change." -> db.scalikejdbc.ContestChangeJdbc.RoundJurorKinds,      // roundStat.scala.html, a round's juror entries
    "round.change." -> db.scalikejdbc.ContestChangeJdbc.RoundSettingKinds,          // roundStat.scala.html, its settings entries
    "round.state.text." -> services.GalleryService.RoundState.All.map(_.reason),    // roundState.scala.html
    "round.state.title." -> services.GalleryService.RoundState.All.map(_.reason),   // noRoundYet.scala.html
    "health.job.status." -> Seq("queued", "running", "done", "failed", "cancelled"), // contestHealth.scala.html
    "health.status." -> db.scalikejdbc.Round.Status.All,                            // contestHealth.scala.html
    "series.assign.left." -> services.series.SeriesProposals.Reasons,               // series/seriesProposals.scala.html
    "series.reuse.kind." -> services.series.ContestReuse.Kinds,                     // ContestReuse.kindKey
    "reuse.verdict." -> services.series.ReuseReport.Verdict.All,                    // series/reuseReport, reuseContest
    "reuse.kind." -> services.series.ReuseReport.Kind.All,                          // series/reuseReport, reuseContest
    "reuse.action." -> services.series.ReuseReport.Action.All,                      // series/reuseReport, reuseContest
    "reuse.disagree." -> services.series.ReuseReport.DisagreementParts,             // series/reuseContest
    "reuse.signal." -> services.series.ReuseReport.SignalCodes,                     // series/reuseContest
    "reuse.skip." -> services.series.ReuseReport.SkipReasons                        // series/reuseContest
  )

  /** Keys looked up from a value rather than a literal. */
  private val dynamicKeys: Seq[String] = Seq(
    db.scalikejdbc.ContestChangeJdbc.Kinds.map("series.change." + _),  // series/changeLog.scala.html, a contest's rows
    Seq("created", "identity", "retired", "unretired").map("series.change.series." + _), // and a series' own rows
    db.scalikejdbc.RoundChanges.Fields.map("round.change.field." + _), // RoundChangeText.label, a settings entry's fields
    views.RoundChangeText.Keys,                                 // headKey and logKey by path or distribution, its jurors' label
    User.FORM_ROLES.map("role." + _),                           // every role name, as Messages("role." + r)
    Seq("role." + User.ROOT_ROLE),                              // editUser offers root to root
    MediaType.mediaTypes,
    CategoryCombine.values.flatMap(c => Seq(c.labelKey, c.secondLabelKey)), // imageFiltering: the category choice
    BinaryOrder.all.map(_.messageKey),                          // the navbar's and round form's binary orders
    Seq(BinaryOrder.LegacyMessageKey),                          // the round form's top-N of a round from before V72
    LoginController.ErrorPageKeys.toSeq,
    Seq(controllers.RoundReviewController.TextsRefusedKey, controllers.RoundReviewController.RatingRefusedKey)
      .map(_ + controllers.RoundReviewController.CreatingSuffix), // notGivenOutKey: a round being created
    Seq("round", "juror").flatMap(w => Seq(s"$w.start", s"$w.stop")), // snippets.startStop
    Seq("round.start.when.job.ends", "round.stop.when.job.ends"),   // snippets.startStop on a held round (F11)
    Seq("selected", "rejected", "unrated", "rated"),                   // voteMoved, navbar tabs
    Seq("no"),                                                         // imageFiltering: "No".toLowerCase
    Seq("", ".resumed", ".distributing").map("round.resubmitted" + _), // RoundService.Resubmitted.messageKey
    Seq("round.distribute.running", "round.distribute.running.files", "round.distribute.resumed.files",
      "round.still.distributing", "import.already.running"),        // flashed by RoundController, ImageController
    services.distribution.RoundStartBlock.All.flatMap(b => Seq(b.stateKey, b.refusedKey)), // rounds list, setRound
    services.distribution.RoundJobHold.Keys,                               // rounds list, setRound: a round held by its job
    Seq(views.RoundLabel.NamedKey),                                        // views.RoundLabel: a named round's quotes
    services.distribution.RoundMembershipHandler.RefusalKeys.toSeq,        // a source edit's refusals, as stored (legacy ones too)
    services.distribution.RoundConflictsHandler.Keys,                      // a round_conflicts job's errors, title and cancel note
    Seq(services.jobs.JobTitle.KindKey),                                   // a job of a kind with no handler here
    views.CommentRound.Keys,                                               // a comment's other round: its badge, or a deleted round
    controllers.RoundEditState.Keys :+ services.distribution.RoundJobGate.ScoreRuleKey, // the round form's and Round info's lock reasons (SettingLock)
    Seq("round.change.field." + db.scalikejdbc.Round.ActiveWhenJobEndsField), // RoundChangeText.label: a held round's start or stop
    Seq("round.setup.state.2", "round.setup.state.3"),                     // RoundHeader.state
    Seq("retired", "changed", "incomplete.no.jurors", "cancelled.no.jurors", "incomplete.no.jurors.new",
      "cancelled.no.jurors.new").map("round.start.refused." + _),                                      // RoundController.setRound
    Seq("creation", "distribute").map(w => s"round.$w.failed.reference"), // RoundController.saveRound
    Seq("missing", "not.failed", "no.handler", "duplicate").map("job.retry." + _), // JobScheduler.retry
    Criterion.ShippedKeys,                                                 // V83's criteria, Criterion.name
    Seq("full", "exists").map("criteria.catalogue." + _),                  // CriterionJdbc.AddRefusal
    Plural.Forms.map("comments.count." + _),                               // CommentCount.label, by plural form
    Seq("authors.count.", "authors.files.count.").flatMap(k => Plural.Forms.map(k + _)), // authors.scala.html
    Plural.Forms.map("comments.report.files." + _),                        // CommentCount.files, by plural form
    Seq(ListOrder.LatestComment.messageKey),                               // commentsReport's order menu
    Seq("round", "contest").flatMap(w => Seq(s"comments.report.scope.$w", s"comments.report.empty.$w",
      s"comments.report.empty.commenter.$w")),                             // commentsReport, by scope
    Plural.Forms.map("comments.report.others." + _),                       // commentsReport's folded comments
    services.GalleryService.RoundState.All.map("round.state.title." + _.reason), // roundState.scala.html's title
    Seq("no.round.yet.closed"),                                                  // noRoundYet.scala.html's title
    db.scalikejdbc.ApiTokenScope.All.flatMap(s =>
      Seq(s"api.token.scope.${s.value}", s"api.token.scope.short.${s.value}")), // apiTokens, apiTokenScope
    services.distribution.RoundSourceSnapshot.Dispositions.map("round.source.status." + _), // RoundSourceController.Line.statusKey
    services.distribution.RoundSourceSnapshot.Outcomes.map("round.source.outcome." + _),    // and a line naming no file
    org.intracer.wmua.cmd.FilterReason.Order.map("round.source.status.ineligible." + _), // Line.statusKeyFor: why not eligible (V124)
    services.distribution.RoundSourceSnapshot.DerivedOutcomes.map("round.source.outcome." + _), // a line with a file_id (R6a)
    db.scalikejdbc.RoundChanges.ToContestFields.map("round.change.field." + _),  // RoundChangeText.label (R6a)
    Seq(services.imports.FirstUploadBackfillHandler.FailedKey),            // the backfill's JobError
    controllers.RoundOrigin.values.map(_.backKey),                         // a round page's "Back to …" (RoundOrigin)
    controllers.RoundHeader.Keys,                                          // round/menu: the tabs, the nav, the states
    controllers.RoundFrame.Keys,                                           // round/frame: the tabs' help lines
    controllers.RoundRulesPage.Keys,                                       // round/rules/section: the sections' headings
    ImageCheckSummary.Keys,                                                // a file list repair's messages, one round's or every round's
    QuorumSummary.Keys,                                                    // round/jurors/quorum's summary of a change of jurors per file
    HelpLinks.topics.keys.toSeq.map(HelpLinks.messageKey) :+ HelpLinks.EnglishKey // snippets/helpLink's texts
  ).flatten

  /** Texts in a key's place that are shown as they are, not keys, each with its reason. */
  private val literalTexts: Map[String, String] = Map.empty

  private lazy val literalKeys: Map[String, Set[String]] =
    sources
      .flatMap { case (file, text) =>
        lookup.findAllMatchIn(text).flatMap { m =>
          val key = m.group(1)
          if (m.group(2) == null) Seq(key -> file)
          else prefixes.getOrElse(key, Seq(s"$key<unknown values: add to prefixes>")).map(v => (key + v) -> file)
        } ++ keyArguments.flatMap(_.findAllMatchIn(text).flatMap(_.subgroups).filter(_ != null).map(_ -> file))
      }
      .groupMap(_._1)(_._2)
      .view
      .mapValues(_.toSet)
      .toMap

  private lazy val usedKeys: Set[String] = literalKeys.keySet ++ dynamicKeys

  "the messages files" should {

    "have the same keys in every language" in {
      val en = files("en")
      foreach(langs.tail) { lang =>
        val keys = files(lang)
        (en.diff(keys).toSeq.sorted aka s"keys missing in messages.$lang" must beEmpty) and
          (keys.diff(en).toSeq.sorted aka s"keys only in messages.$lang" must beEmpty)
      }
    }

    "define each key once" in {
      foreach(langs) { lang =>
        keyLines(lang).groupBy(identity).collect { case (k, ks) if ks.size > 1 => k } aka
          s"keys repeated in messages.$lang" must beEmpty
      }
    }

    "have the same placeholders as in English" in {
      val en = values("en")
      // MessageFormat: '' is a quote, {n} or {n,type} an argument
      def args(v: String) = "\\{(\\d+)".r.findAllMatchIn(v.replace("''", "")).map(_.group(1)).toSet
      foreach(langs.tail) { lang =>
        values(lang).collect { case (k, v) if en.get(k).exists(e => args(e) != args(v)) => k }.toSeq.sorted aka
          s"keys with other placeholders in messages.$lang" must beEmpty
      }
    }

    // Play formats every message with MessageFormat, arguments or not: a lone ' starts a quote and
    // is dropped, and in a choice segment holding an argument ({0,choice,…|1<{0,number} …}) a ''
    // is dropped too (the segment is formatted twice: there it takes ''''), while a '''' anywhere
    // else comes out as two. Each '''' or '' of a message must come out as one ', whatever is around
    // it: the message is formatted as it is and with each of them as a marker character (which
    // MessageFormat leaves alone) put back as ', for 0, 1, 2 and 5 (each choice segment of the
    // files), and the two must be the same; a message that does not format fails
    "keep every apostrophe when formatted" in {
      foreach(langs) { lang =>
        val locale = java.util.Locale.forLanguageTag(lang)
        val lost = values(lang).toSeq.sortBy(_._1).flatMap { case (k, v) => apostropheProblems(v, locale).map(p => s"$k: $p") }
        lost aka s"messages.$lang that lose an apostrophe or don't format" must beEmpty
      }
    }

    "find the apostrophe mistakes the check above is for (it is not vacuous)" in {
      def broken(v: String) = apostropheProblems(v, java.util.Locale.FRENCH).nonEmpty
      // a '' in a choice segment holding an argument, a '''' outside one, a lone ', a pattern
      // that does not format: broken; a '''' in such a segment, a '' elsewhere, before or after an
      // argument or in a choice segment without one: fine
      (broken("{0,choice,1#1 fichier|1<{0,number,integer} fichiers d''origine}") must beTrue) and
        (broken("{0,choice,1#l''{1}|1<les {1}} d''origine") must beTrue) and
        (broken("Le fichier d''''origine") must beTrue) and
        (broken("Le fichier d'origine") must beTrue) and
        (broken("{0,choice,") must beTrue) and
        (broken("{0,choice,1#1 fichier|1<{0,number,integer} fichiers d''''origine}") must beFalse) and
        (broken("{0}''s files, l''{1}") must beFalse) and
        (broken("{0,choice,1#l''enregistre|1<les enregistre} d''origine") must beFalse)
    }

    "have every key the app uses" in {
      val en      = files("en")
      val missing = usedKeys.diff(en).diff(literalTexts.keySet).toSeq.sorted
      missing.map(k => s"$k (${literalKeys.getOrElse(k, Set("dynamicKeys")).mkString(", ")})") aka
        "keys used in app/ but missing in messages.en" must beEmpty
    }

    "list as literal texts only texts the app still uses that are not keys" in {
      (literalTexts.keySet.diff(literalKeys.keySet).toSeq.sorted aka "literal texts no longer used" must beEmpty) and
        (literalTexts.keySet.intersect(files("en")).toSeq.sorted aka "literal texts that are keys" must beEmpty)
    }

    "be read from the sources at all" in {
      (literalKeys.size must be_>(200)) and (literalKeys.keySet must contain(allOf("theme.dark", "role.jury", "pager.next")))
    }
  }
}
