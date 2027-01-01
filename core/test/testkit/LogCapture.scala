package testkit

import ch.qos.logback.classic.spi.{ILoggingEvent, LoggerContextListener, LoggingEvent, ThrowableProxyUtil}
import ch.qos.logback.classic.turbo.TurboFilter
import ch.qos.logback.classic.{Level, Logger, LoggerContext}
import ch.qos.logback.core.spi.FilterReply
import org.slf4j.Logger.ROOT_LOGGER_NAME
import org.slf4j.{LoggerFactory, Marker}
import scalikejdbc.GlobalSettings

import java.util.concurrent.{ConcurrentLinkedQueue, CopyOnWriteArrayList, TimeUnit}
import scala.annotation.tailrec
import scala.jdk.CollectionConverters._

/** What a block logs, for a spec's assertions: the lines of some loggers ([[Capture.apply]], [[Capture.lines]],
  * [[Capture.events]]), every event the loggers' levels pass ([[Capture.all]], [[Capture.errors]]), or ScalikeJDBC's
  * statement lines ([[EveryThreadCapture.sql]], on every thread only); each capture keeps the lines by whose they
  * are, so that specs in flight (`-Dwlxjury.test.specs-in-flight`, testing practices §8.5) don't read each other's
  * (testing practices §2.6a):
  *   - [[ids]]: the lines that name one of the example's own contests, rounds, accounts or tokens in a field of the
  *     log line format (`contestId=12`, `roundId=34`, `accountId=56`, `tokenId=78`; [[LogIds]]): database-assigned
  *     ids are the example's own, and log lines identify accounts by id (secure-coding §13); and every line of the
  *     block's own thread;
  *   - [[onThread]]: the lines of the block's own thread only, for work that stays on it (a spec without the app);
  *   - [[everyThread]]: every thread's lines, for a spec of the serial group only (testing practices §2.7; its
  *     guard holds it), which runs alone in its JVM: for a line that carries no id (a signed-out request's, a
  *     statement's) logged on a thread of the app;
  *   - [[byValues]]: every thread's lines, read only by the values of the example's own they name (a `Unique` email
  *     or name, a token it was given): for a check that no line of any thread names one, beside other specs, whose
  *     lines can't contain it.
  *
  * A line of another thread that names none of the ids is dropped. So an assertion that a line is not logged holds
  * for the lines that would name the ids: a scoped capture's negative assertion is about a line that names them (its
  * mutation shows it: the line logged with the example's id fails the example), and one about a line that may carry
  * none is made on [[everyThread]], in the serial group.
  *
  * A capture sees a logger's calls before its level does (a logback turbo filter), so no logger's level is set:
  * while a capture of a logger at DEBUG is open, the logger answers `isDebugEnabled` with true, on any thread, and
  * gives its calls below its own level to the open captures, not to its appenders; when the last capture of it ends,
  * it answers by its own level again. Captures nest and overlap, each with its own lines and level, and the block
  * waits for the work it starts (a result's body, a job) before it returns. The filter is put back when logback is
  * reset (a Play app's start reconfigures it), so a capture keeps its lines through an app built inside the block.
  * The filter sees the lines of SLF4J's classic calls (`logger.debug(…)`, Play's `Logger`), which the app makes; not
  * those of SLF4J 2's fluent API (`logger.atDebug().log(…)`, none in the app), whose events logback hands to the
  * appenders without its turbo filters: a capture misses those lines, and while a capture takes a logger below its
  * level, a fluent call's level check passes and its line goes to the logger's appenders.
  */
object LogCapture {

  /** Every thread's lines: for a spec of the serial group (testing practices §2.7). */
  val everyThread: EveryThreadCapture = new EveryThreadCapture

  /** Every thread's lines, read only by the values of the example's own they name ([[NamingLines.naming]]): for a
    * check that no line names one, beside other specs (testing practices §2.6a).
    */
  val byValues: NamingCapture = new NamingCapture

  /** The block's own thread's lines. */
  val onThread: Capture = new Capture(OnThread)

  /** The lines that name one of these contests, rounds, accounts or tokens ([[LogIds]]), and the block's own
    * thread's.
    */
  def ids(contests: Iterable[Long] = Nil, rounds: Iterable[Long] = Nil, accounts: Iterable[Long] = Nil,
      tokens: Iterable[Long] = Nil): Capture = {
    val named = LogIds(contests.toSet, rounds.toSet, accounts.toSet, tokens.toSet)
    require(named.nonEmpty, "a capture by ids names at least one id: onThread is the block's own thread's lines")
    new Capture(Named(named))
  }

  /** An event as `LEVEL message`. */
  def leveled(e: ILoggingEvent): String = s"${e.getLevel} ${e.getFormattedMessage}"

  /** An event's message, then its exception if it has one, with its causes and suppressed exceptions, their
    * classes, messages and frames: the values a log line shows (the log pattern's `%xException` prints the causes'
    * messages too).
    */
  def withException(e: ILoggingEvent): String =
    e.getFormattedMessage + Option(e.getThrowableProxy).fold("")(t => " " + ThrowableProxyUtil.asString(t))

  /** A capture's ways to take a block's lines, each keeping the lines by whose they are ([[LogCapture]]). */
  sealed class Capture private[LogCapture] (whose: Whose) {

    /** The lines logged on some loggers while a block runs, by logger name, at any level. */
    def apply[T](names: String*)(f: => T): (T, Map[String, Seq[String]]) = {
      val (result, taken) = captured(names.map(n => Interest.Named(n, Level.DEBUG)))(f)
      (result, names.zip(taken.map(_.map(_.getFormattedMessage))).toMap)
    }

    /** The lines logged on `name` (and the loggers below it) at `level` and up while `f` runs (DEBUG, every line;
      * INFO, the lines at INFO and up), whatever the logger's own level.
      */
    def lines[T](name: String, level: Level = Level.DEBUG)(f: => T): (T, Seq[String]) = {
      val (result, logged) = events(name, level)(f)
      (result, logged.map(_.getFormattedMessage))
    }

    /** The events logged on `name` (and the loggers below it) while `f` runs, as [[lines]]: for a spec that reads an
      * event's level or exception.
      */
    def events[T](name: String, level: Level = Level.DEBUG)(f: => T): (T, Seq[ILoggingEvent]) = {
      val (result, taken) = captured(Seq(Interest.Named(name, level)))(f)
      (result, taken.head)
    }

    /** Every event from any logger while `f` runs that the loggers' own levels pass (the test config's: WARN and up
      * but on the loggers it names), and the `debug` loggers' at DEBUG and up. For a check that nothing logs a value.
      */
    def all[T](debug: String*)(f: => T): (T, Seq[ILoggingEvent]) = {
      val (result, taken) = captured(Seq(Interest.Passed(debug)))(f)
      (result, taken.head)
    }

    /** The events logged at ERROR on any logger while `f` runs: each as [[withException]]. */
    def errors[T](f: => T): (T, Seq[String]) = {
      val (result, logged) = all()(f)
      (result, logged.filter(_.getLevel.isGreaterOrEqual(Level.ERROR)).map(withException))
    }

    /** `f`'s result and the events each interest took while it ran, also when `f` throws. */
    private def captured[T](interests: Seq[Interest])(f: => T): (T, Seq[Seq[ILoggingEvent]]) = {
      val owner = Thread.currentThread
      val opened = interests.map(new Open(_, whose, owner))
      Hook.open(opened)
      try {
        val result = f
        (result, opened.map(_.events))
      } finally Hook.close(opened)
    }
  }

  /** Every thread's capture ([[everyThread]]), the one that also takes ScalikeJDBC's statement lines: [[sql]] sets the
    * JVM's settings, which a spec in flight beside others must not (testing practices §2.7).
    */
  final class EveryThreadCapture private[LogCapture] extends Capture(EveryThread) {

    /** What ScalikeJDBC logs while `f` runs, with both its logs on: the statement log and the failure log (which the
      * test config, as the app's, turns off), both of which print the bound values. For a check that a statement
      * binding a password hash is never logged: only a quiet session ([[db.scalikejdbc.TxRunner.quiet]]) logs nothing
      * here. The settings are the JVM's, set for the block and restored after, one block at a time (a lock); the
      * statements other specs run meanwhile are logged too, and kept only by the capture's rule: a statement's line
      * names no id, so this is every thread's capture's alone.
      */
    def sql[T](f: => T): (T, Seq[String]) = SqlSettings.synchronized {
      val (statements, errors) = (GlobalSettings.loggingSQLAndTime, GlobalSettings.loggingSQLErrors)
      GlobalSettings.loggingSQLAndTime = statements.copy(enabled = true)
      GlobalSettings.loggingSQLErrors = true
      try {
        val (result, lines) = apply("scalikejdbc")(f)
        (result, lines.getOrElse("scalikejdbc", Nil))
      } finally {
        GlobalSettings.loggingSQLAndTime = statements
        GlobalSettings.loggingSQLErrors = errors
      }
    }
  }

  /** The capture by values ([[byValues]]): every thread's lines, which a spec reads only by the values of its
    * example's own that they name ([[NamingLines]]). A value of the example's own (a `Unique` email or name, a token
    * or a reference it was given) is in no line of another spec, so a check that no line names one holds beside the
    * specs in flight, which an id filter (`ids`) would not: a line that leaks the value may name no id. Not every
    * thread's capture ([[everyThread]]): its lines are not handed out whole, so a check that no line names a value
    * any spec may log (`@`, a fixed name) can't be made on it.
    */
  final class NamingCapture private[LogCapture] {
    private val every = new Capture(EveryThread)

    /** The lines logged on `name` (and the loggers below it) at `level` and up while `f` runs, as [[Capture.lines]]. */
    def lines[T](name: String, level: Level = Level.DEBUG)(f: => T): (T, NamingLines) = {
      val (result, events) = every.events(name, level)(f)
      (result, new NamingLines(events))
    }

    /** Every event the loggers' own levels pass, and the `debug` loggers' at DEBUG and up, as [[Capture.all]]. */
    def all[T](debug: String*)(f: => T): (T, NamingLines) = {
      val (result, events) = every.all(debug: _*)(f)
      (result, new NamingLines(events))
    }
  }

  /** The shortest value [[NamingLines.naming]] takes. */
  val MinValueLength = 8

  /** What a [[NamingCapture]] took, read by the values a line names. */
  final class NamingLines private[LogCapture] (events: Seq[ILoggingEvent]) {

    /** The lines that contain one of `values`, each as [[withException]] (its exception's text too), led by its level
      * (`WARN …`, as [[leveled]]). Each value is the example's own (reviewers check): a `Unique` email or name, a
      * token, a password or a reference it was given, in every form the code could log it. A value is
      * [[MinValueLength]] characters at least: a short one (`@`, `Same`) is in other specs' lines as well.
      */
    def naming(values: String*): Seq[String] = {
      require(values.nonEmpty && values.forall(_.trim.length >= MinValueLength),
        s"a line is named by values of the example's own, $MinValueLength characters at least")
      events.map(e => s"${e.getLevel} ${withException(e)}").filter(line => values.exists(line.contains))
    }
  }

  /** Whose lines a capture keeps. */
  private sealed trait Whose {
    def keeps(thread: Thread, owner: Thread, event: ILoggingEvent): Boolean
  }

  private case object EveryThread extends Whose {
    def keeps(thread: Thread, owner: Thread, event: ILoggingEvent): Boolean = true
  }

  private case object OnThread extends Whose {
    def keeps(thread: Thread, owner: Thread, event: ILoggingEvent): Boolean = thread eq owner
  }

  private final case class Named(ids: LogIds) extends Whose {
    def keeps(thread: Thread, owner: Thread, event: ILoggingEvent): Boolean =
      (thread eq owner) || ids.named(event.getFormattedMessage)
  }

  /** The loggers and levels a capture takes. */
  private sealed trait Interest {

    /** Whether a call on `logger` at `level` is the capture's. */
    def takes(logger: Logger, level: Level): Boolean

    /** Whether the capture needs a call made that the logger's own level would skip. */
    def lowers(logger: Logger, level: Level): Boolean
  }

  private object Interest {
    def under(logger: Logger, name: String): Boolean =
      name == ROOT_LOGGER_NAME || logger.getName == name || logger.getName.startsWith(name + ".")

    /** A logger (and the loggers below it) at `level` and up. */
    final case class Named(name: String, level: Level) extends Interest {
      def takes(logger: Logger, at: Level): Boolean = at.isGreaterOrEqual(level) && under(logger, name)
      def lowers(logger: Logger, at: Level): Boolean = takes(logger, at)
    }

    /** What the loggers' own levels pass, and the `debug` loggers' calls at DEBUG and up. */
    final case class Passed(debug: Seq[String]) extends Interest {
      private def debugs(logger: Logger, at: Level) =
        at.isGreaterOrEqual(Level.DEBUG) && debug.exists(under(logger, _))
      def takes(logger: Logger, at: Level): Boolean =
        at.isGreaterOrEqual(logger.getEffectiveLevel) || debugs(logger, at)
      def lowers(logger: Logger, at: Level): Boolean = debugs(logger, at)
    }
  }

  /** An open capture's interest and the events it kept, in the order they were logged. */
  private final class Open(val interest: Interest, whose: Whose, owner: Thread) {
    private val kept = new ConcurrentLinkedQueue[ILoggingEvent]

    def offer(thread: Thread, event: ILoggingEvent): Unit = if (whose.keeps(thread, owner, event)) kept.add(event)

    def events: Seq[ILoggingEvent] = kept.asScala.toList
  }

  /** The turbo filter every logger's calls pass before their level: a call goes to each open capture that takes it,
    * and a level check passes where a capture lowers the logger. Put back by [[Reattach]] when logback is reset.
    */
  private object Hook extends TurboFilter {
    private val captures = new CopyOnWriteArrayList[Open]

    def open(opened: Seq[Open]): Unit = {
      install()
      captures.addAll(opened.asJava)
    }

    def close(opened: Seq[Open]): Unit = captures.removeAll(opened.asJava)

    /** The filter and its listener in the logger context, under the lock a Play app's reconfiguration holds. */
    private def install(): Unit = {
      val ctx = loggerContext()
      ctx.synchronized {
        if (!ctx.getCopyOfListenerList.contains(Reattach)) ctx.addListener(Reattach)
        attach(ctx)
      }
    }

    /** Logback's context, once SLF4J has started: while another thread starts it (the first capture of a JVM, opened
      * on two threads at once), SLF4J answers with a stand-in factory, so this waits for the context, at most 10 s.
      */
    private def loggerContext(): LoggerContext = {
      val deadline = System.nanoTime + TimeUnit.SECONDS.toNanos(10)
      @tailrec def await(): LoggerContext = LoggerFactory.getILoggerFactory match {
        case ctx: LoggerContext                  => ctx
        case _ if System.nanoTime - deadline < 0 => Thread.sleep(5); await()
        case other                               =>
          throw new IllegalStateException(s"SLF4J's logger factory is not logback's: ${other.getClass.getName}")
      }
      await()
    }

    def attach(ctx: LoggerContext): Unit =
      if (!ctx.getTurboFilterList.contains(this)) {
        setContext(ctx)
        start()
        ctx.addTurboFilter(this)
      }

    override def decide(marker: Marker, logger: Logger, level: Level, format: String, params: Array[AnyRef],
        t: Throwable): FilterReply =
      if (captures.isEmpty || logger == null || level == null) FilterReply.NEUTRAL
      else {
        val taking = captures.asScala.filter(_.interest.takes(logger, level))
        if (taking.isEmpty) FilterReply.NEUTRAL
        else if (format == null) {
          // a level check (isDebugEnabled): passed where a capture lowers the logger, so that the line is made
          if (taking.exists(_.interest.lowers(logger, level))) FilterReply.ACCEPT else FilterReply.NEUTRAL
        } else {
          val event = new LoggingEvent(classOf[Logger].getName, logger, level, format, t, params)
          event.prepareForDeferredProcessing()
          val thread = Thread.currentThread
          taking.foreach(_.offer(thread, event))
          // the captures have the line: the logger's own level decides whether its appenders get it too
          FilterReply.NEUTRAL
        }
      }
  }

  /** Puts [[Hook]] back after a reset of logback (a Play app's start reconfigures it, after removing every turbo
    * filter), before the new configuration is read.
    */
  private object Reattach extends LoggerContextListener {
    override def isResetResistant: Boolean = true
    override def onStart(context: LoggerContext): Unit = ()
    override def onReset(context: LoggerContext): Unit = Hook.attach(context)
    override def onStop(context: LoggerContext): Unit = ()
    override def onLevelChange(logger: Logger, level: Level): Unit = ()
  }

  private object SqlSettings
}

/** The ids a scoped capture keeps the lines of ([[LogCapture.ids]]): an example's own contests, rounds, accounts and
  * tokens, as a line's `key=value` fields name them (the log line format, operations practices §1.1). A field whose
  * key ends in `contestId` or is `contest` names contests (`contestId`, `currentContestId`, `targetContestId`,
  * `sourceContestId`); one that ends in `roundId` or is `round`, rounds (`roundId`, `byRoundId`); one that ends in
  * `accountId` or is `userId`, `jurorId`, `targetId`, `rootId`, `by`, `startedBy` or `account`, accounts
  * (`accountId`, `byAccountId`, `keptAccountId`, `joinedAccountId`); one that ends in `tokenId`, tokens: an API
  * token's id (`services.ApiTokenService`'s lines) and an account token's (`services.AccountTokenService`'s) alike, two
  * tables' ids, so a capture by tokens takes the logger whose tokens they are. Keys are compared ignoring case; a
  * value is an id, or ids separated by commas. A number elsewhere names nothing (a path's `/round/12`, a count, a
  * page id, a job's id, `from=` and `to=`, which name accounts in some lines and series in others), and an id of one
  * kind never matches a number of another: a contest's 12 is not a round's 12.
  */
final case class LogIds(contests: Set[Long], rounds: Set[Long], accounts: Set[Long], tokens: Set[Long] = Set.empty) {

  def nonEmpty: Boolean = contests.nonEmpty || rounds.nonEmpty || accounts.nonEmpty || tokens.nonEmpty

  /** Whether `line` names one of these ids in a field of its kind. */
  def named(line: String): Boolean = LogIds.fields(line).exists {
    case (LogIds.Contest, id) => contests(id)
    case (LogIds.Round, id)   => rounds(id)
    case (LogIds.Account, id) => accounts(id)
    case (LogIds.Token, id)   => tokens(id)
  }
}

object LogIds {
  sealed trait Kind
  case object Contest extends Kind
  case object Round extends Kind
  case object Account extends Kind
  case object Token extends Kind

  private val AccountKeys = Set("userid", "jurorid", "targetid", "rootid", "by", "startedby", "account")

  /** The kind of entity a field's key names, if any. */
  def kind(key: String): Option[Kind] = {
    val k = key.toLowerCase
    if (k.endsWith("contestid") || k == "contest") Some(Contest)
    else if (k.endsWith("roundid") || k == "round") Some(Round)
    else if (k.endsWith("accountid") || AccountKeys(k)) Some(Account)
    else if (k.endsWith("tokenid")) Some(Token)
    else None
  }

  /** A `key=value` field at the line's start or after a space, a comma or an opening bracket, its value one or more
    * ids, ending the field.
    */
  private val Field = """(?:^|(?<=[\s(\[{,;]))([A-Za-z][A-Za-z0-9]*)=([0-9]+(?:,[0-9]+)*)(?![0-9A-Za-z_.:/-])""".r

  /** The entity ids `line` names, each with its kind. */
  def fields(line: String): Seq[(Kind, Long)] =
    Field.findAllMatchIn(line).toSeq.flatMap { m =>
      kind(m.group(1)).toSeq.flatMap(k => m.group(2).split(',').toSeq.flatMap(_.toLongOption).map(k -> _))
    }
}
