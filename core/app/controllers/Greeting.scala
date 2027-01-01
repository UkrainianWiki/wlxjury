package controllers

/** A contest's own text of the invitation mail (`contest_jury.greeting`), and whether it is used (`use_greeting`). */
case class Greeting(text: Option[String], use: Boolean)
