package testkit

import ch.qos.logback.classic.spi.{ILoggingEvent, ThrowableProxyUtil}
import ch.qos.logback.classic.{Level, Logger}
import ch.qos.logback.core.read.ListAppender
import org.slf4j.Logger.ROOT_LOGGER_NAME
import org.slf4j.LoggerFactory
import scalikejdbc.GlobalSettings

import scala.jdk.CollectionConverters._

/** What a block logs, for a spec's assertions: the lines of some loggers ([[apply]], [[lines]], [[events]]), every
  * event the root logger passes ([[all]], [[errors]]), or ScalikeJDBC's statement lines ([[sql]]).
  *
  * A capture is an appender on a logger, so it gets the lines of every thread, not only the block's: the block waits
  * for the work it starts (a result's body, a job) before it returns, and a caller is a `sequential` spec
  * ([[DbSpec]], [[AppDbSpec]]), so that no other example's lines get in (sbt runs one spec at a time in a test
  * fork). The levels a capture sets are the logger's own, shared too, and restored after the block, also when it
  * throws. A capture only lowers a logger's level, never raises it, and keeps the lines at its own level by their
  * level, so captures nest: an inner `lines(name, Level.INFO)` inside an outer capture of `name` at DEBUG leaves the
  * logger at DEBUG and the outer one still gets the DEBUG lines. A Play app built inside the block reconfigures
  * logback, which drops the appender: build the app first.
  */
object LogCapture {

  /** The lines logged on some loggers while a block runs, by logger name, at any level (the loggers are lowered to
    * DEBUG meanwhile and restored after).
    */
  def apply[T](names: String*)(f: => T): (T, Map[String, Seq[String]]) = {
    val (result, captured) = atLevels(names.map(_ -> Level.DEBUG))(appended(names)(f))
    (result, names.zip(captured.map(_.map(_.getFormattedMessage))).toMap)
  }

  /** The lines logged on `name` (and the loggers below it) at `level` and up while `f` runs (DEBUG, every line;
    * INFO, the lines at INFO and up), the logger lowered to `level` meanwhile if it is above it, and restored after.
    */
  def lines[T](name: String, level: Level = Level.DEBUG)(f: => T): (T, Seq[String]) = {
    val (result, logged) = events(name, level)(f)
    (result, logged.map(_.getFormattedMessage))
  }

  /** The events logged on `name` (and the loggers below it) while `f` runs, as [[lines]]: for a spec that reads an
    * event's level or exception.
    */
  def events[T](name: String, level: Level = Level.DEBUG)(f: => T): (T, Seq[ILoggingEvent]) = {
    val (result, captured) = atLevels(Seq(name -> level))(appended(Seq(name))(f))
    (result, captured.head.filter(_.getLevel.isGreaterOrEqual(level)))
  }

  /** Every event the root logger's appenders get while `f` runs, from any logger, as the loggers' levels pass them
    * (the test config's: WARN and up but on the loggers it names); the `debug` loggers set to DEBUG meanwhile, so
    * that their lines below WARN are there too. For a check that nothing at all logs a value.
    */
  def all[T](debug: String*)(f: => T): (T, Seq[ILoggingEvent]) = {
    val (result, captured) = atLevels(debug.map(_ -> Level.DEBUG))(appended(Seq(ROOT_LOGGER_NAME))(f))
    (result, captured.head)
  }

  /** The events logged at ERROR on any logger while `f` runs (the root logger's appender, its levels unchanged):
    * each as [[withException]].
    */
  def errors[T](f: => T): (T, Seq[String]) = {
    val (result, logged) = all()(f)
    (result, logged.filter(_.getLevel.isGreaterOrEqual(Level.ERROR)).map(withException))
  }

  /** An event as `LEVEL message`. */
  def leveled(e: ILoggingEvent): String = s"${e.getLevel} ${e.getFormattedMessage}"

  /** An event's message, then its exception if it has one, with its causes and suppressed exceptions, their
    * classes, messages and frames: the values a log line shows (the log pattern's `%xException` prints the causes'
    * messages too).
    */
  def withException(e: ILoggingEvent): String =
    e.getFormattedMessage + Option(e.getThrowableProxy).fold("")(t => " " + ThrowableProxyUtil.asString(t))

  /** What ScalikeJDBC logs while `f` runs, with both its logs on: the statement log (the test config's
    * level) and the failure log (which the test config, as the app's, turns off), both of which print
    * the bound values. For a check that a statement binding a password hash is never logged: only a
    * quiet session ([[db.scalikejdbc.TxRunner.quiet]]) logs nothing here. The settings are global,
    * restored after. The lock makes these blocks run one at a time, and nothing else: a caller is a
    * `sequential` spec ([[DbSpec]], [[AppSpec]]), so no example of its own runs beside the block, and
    * sbt runs one spec at a time in a test fork, so no other spec's does.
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

  private object SqlSettings

  private def logger(name: String): Logger = LoggerFactory.getLogger(name).asInstanceOf[Logger]

  /** `f` with the loggers lowered to these levels where they are above them (a logger already at the level or below
    * keeps its own: an outer capture's lower level stays), restored after (in reverse order), also when `f` throws.
    */
  private def atLevels[T](levels: Seq[(String, Level)])(f: => T): T = {
    val saved = levels.map { case (name, level) =>
      val l = logger(name)
      val before = l.getLevel
      if (!level.isGreaterOrEqual(l.getEffectiveLevel)) l.setLevel(level)
      l -> before
    }
    try f
    finally saved.reverse.foreach { case (l, before) => l.setLevel(before) }
  }

  /** `f`'s result and the events each logger's own appender got meanwhile, detached after, also when `f` throws. */
  private def appended[T](names: Seq[String])(f: => T): (T, Seq[Seq[ILoggingEvent]]) = {
    val attached = names.map { name =>
      val appender = new ListAppender[ILoggingEvent]
      appender.start()
      val l = logger(name)
      l.addAppender(appender)
      l -> appender
    }
    try {
      val result = f
      (result, attached.map(_._2.list.asScala.toList))
    } finally attached.foreach { case (l, appender) => l.detachAppender(appender) }
  }
}
