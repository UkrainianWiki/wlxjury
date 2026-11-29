package controllers

/** A new round's form needs its File source (R1, the review of 2026-11-29: never saved without one). The
  * specs written before it post new-round forms without the choice: this adds the one their fields
  * establish, as an admin would pick it (Previous round(s) with previous rounds, Category within contest
  * files with a category to take files from, else All contest files). A form that chooses its source,
  * an existing round's form (an `id`) and any other form are posted as they are.
  */
object RoundFormSource {

  def withSource(body: Seq[(String, String)]): Seq[(String, String)] = {
    val keys = body.map(_._1).toSet
    val existing = body.exists { case (k, v) => k == "id" && v.trim.nonEmpty }
    if (!keys("number") || !keys("contest") || existing || keys("sourceMode")) body
    else {
      def filled(name: String => Boolean) = body.exists { case (k, v) => name(k) && v.trim.nonEmpty }
      val mode = if (filled(_.startsWith("previousRound"))) "previous" else if (filled(_ == "source")) "category" else "all"
      body.filterNot(_._1 == "sourceControlsShown") ++ Seq("sourceControlsShown" -> "true", "sourceMode" -> mode)
    }
  }
}
