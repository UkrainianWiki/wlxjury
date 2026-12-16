package db

import _root_.scalikejdbc._

import java.nio.file.{Files, Paths}

/** V98's statements, and the production shape of users.password, for the specs that need them. */
object UsersPasswordNullableMigration {

  val Script = "conf/db/migration/default/V98__Users_password_nullable.sql"

  /** The script's statements, without its comment lines (none of them has a `;` in a string). */
  def statements: Seq[String] =
    new String(Files.readAllBytes(Paths.get(Script)), "UTF-8").linesIterator
      .filterNot(_.trim.startsWith("--")).mkString("\n")
      .split(";").map(_.trim).filter(_.nonEmpty).toSeq

  def run(): Unit = DB.autoCommit { implicit s => statements.foreach(st => SQL(st).execute.apply()) }

  /** users.password as production has it before V98: NOT NULL, no default. Every row must have one. */
  def productionShape(): Unit =
    DB.autoCommit(implicit s => sql"ALTER TABLE users MODIFY password VARCHAR(255) NOT NULL".execute.apply())

  /** The column as V2 created it (and V98 leaves it): the test database's own shape. */
  def restore(): Unit =
    DB.autoCommit(implicit s => sql"ALTER TABLE users MODIFY password VARCHAR(255) NULL DEFAULT NULL".execute.apply())

  final case class Column(nullable: Boolean, default: Option[String])

  def passwordColumn(): Column = DB.readOnly { implicit s =>
    sql"""SELECT IS_NULLABLE, COLUMN_DEFAULT FROM information_schema.COLUMNS
          WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'users' AND COLUMN_NAME = 'password'"""
      .map(rs => Column(rs.string(1) == "YES", rs.stringOpt(2).filterNot(_ == "NULL"))).single()
  }.get
}
