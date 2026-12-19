package testkit

import controllers.{RoundEditState, RoundRulesPage}
import db.scalikejdbc.Round

/** A new round's form needs its File source (R1, the review of 2026-11-29: never saved without one). The
  * specs written before it post new-round forms without the choice: this adds the one their fields
  * establish, as an admin would pick it (Previous round(s) with previous rounds, Category within contest
  * files with a category to take files from, else All contest files). A form that chooses its source and any
  * other form are posted as they are; an existing round's form (an `id`) too, but for a round given out, which
  * names its section ([[RulesSection]]).
  */
object RoundFormSource {

  def withSource(body: Seq[(String, String)]): Seq[(String, String)] = {
    val keys = body.map(_._1).toSet
    val existing = body.exists { case (k, v) => k == "id" && v.trim.nonEmpty }
    // an existing round's form: of a round given out, a section's own form (RulesSection)
    if (existing) RulesSection.withSection(body)
    else if (!keys("number") || !keys("contest") || keys("sourceMode")) body
    else {
      def filled(name: String => Boolean) = body.exists { case (k, v) => name(k) && v.trim.nonEmpty }
      val mode =
        if (filled(_.startsWith("previousRound"))) "previous" else if (filled(_ == "source")) "category" else "all"
      body.filterNot(_._1 == "sourceControlsShown") ++ Seq("sourceControlsShown" -> "true", "sourceMode" -> mode)
    }
  }
}

/** File rules of a round given out has each section its own form (task B5 of
  * docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md), posting its `section`; a post without one is refused as a
  * stale page. The specs written before it post the one form's fields: this names the section their fields are about,
  * as that section's form posts it (the conflicts' box posted other than stored, the new and extra files, else Name and track), for a round given
  * out (`id` of a stored round not `distributing`) and a body that names none. Any other body is posted as it is.
  */
object RulesSection {

  def withSection(body: Seq[(String, String)]): Seq[(String, String)] = {
    val keys = body.map(_._1).toSet
    val stored = body.collectFirst { case ("id", v) => v.trim }.flatMap(_.toLongOption)
      .flatMap(Round.findById(_)).filter(RoundEditState.givenOut)
    if (stored.isEmpty || keys(RoundRulesPage.SectionField)) body
    else {
      // the box posted other than stored: the conflicts' own form
      val coiChanged = body.exists { case (k, v) => k == "excludeCoi" && v == "true" } != stored.exists(_.excludeCoi)
      val section =
        if (coiChanged) RoundRulesPage.Coi
        else if (Set("newImages", "fileList", "topUpWaiting").exists(keys)) RoundRulesPage.NewFiles
        else RoundRulesPage.Name
      body :+ (RoundRulesPage.SectionField -> section)
    }
  }
}
