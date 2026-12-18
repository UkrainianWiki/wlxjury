package testkit

import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.{Level, Logger}
import ch.qos.logback.core.read.ListAppender
import scalikejdbc.GlobalSettings

import scala.jdk.CollectionConverters._

/** The lines logged on some loggers while a block runs, by logger name, at any level (the
  * loggers are set to DEBUG meanwhile and restored after).
  */
object LogCapture {

  def apply[T](names: String*)(f: => T): (T, Map[String, Seq[String]]) = {
    val attached = names.map { name =>
      val logger = org.slf4j.LoggerFactory.getLogger(name).asInstanceOf[Logger]
      val appender = new ListAppender[ILoggingEvent]
      appender.start()
      val level = logger.getLevel
      logger.setLevel(Level.DEBUG)
      logger.addAppender(appender)
      (name, logger, appender, level)
    }
    try {
      val result = f
      (result,
        attached.map { case (name, _, appender, _) =>
          name -> appender.list.asScala.toSeq.map(_.getFormattedMessage)
        }.toMap)
    } finally attached.foreach { case (_, logger, appender, level) =>
        logger.detachAppender(appender)
        logger.setLevel(level)
      }
  }

  /** The events logged at ERROR on any logger while `f` runs (the root logger's appender, its levels unchanged):
    * each its message and its exception's class and message.
    */
  def errors[T](f: => T): (T, Seq[String]) = {
    val root = org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).asInstanceOf[Logger]
    val appender = new ListAppender[ILoggingEvent]
    appender.start()
    root.addAppender(appender)
    try {
      val result = f
      (result,
        appender.list.asScala.toSeq.filter(_.getLevel.isGreaterOrEqual(Level.ERROR)).map { e =>
          e.getFormattedMessage + Option(e.getThrowableProxy).fold("")(t => s" ${t.getClassName}: ${t.getMessage}")
        })
    } finally root.detachAppender(appender)
  }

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
}
