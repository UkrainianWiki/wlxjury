package security
package data

import org.specs2.mutable.Specification

/** The airtight pause's tripwire (docs/plans/2026-12-01-airtight-round-pause.md): in `app/`, a juror's vote is written
  * only through the gated writers, [[db.scalikejdbc.VoteJdbc.rateIfOpen]] and
  * [[org.intracer.wmua.CriteriaRate.rateCriterionIfOpen]], which share-lock the round and check it in the vote's own
  * transaction. The ungated writers (`VoteJdbc.rate` / `rateIn`, `CriteriaRate.updateRate` / `updateRateIn` /
  * `rateCriterion` / `rateCriterionIn`) stay for the tests and data setup. A call or a reference of them elsewhere in
  * `app/` (with spaces around the dot, an eta-expansion such as `VoteJdbc.rate _`), and an import of their objects'
  * members (`import …VoteJdbc._`, `import …CriteriaRate.{…}`), after which a plain `rate(` would name them, fail here
  * until routed through a gated writer or listed with a reason.
  */
class JurorVoteWritesSpec extends Specification {
  sequential

  /** file -> why it may name an ungated vote writer. */
  private val Allowed: Map[String, String] = Map(
    "app/db/scalikejdbc/VoteJdbc.scala" -> "the writers themselves (rateIfOpen gates, then calls the shared body)",
    "app/org/intracer/wmua/CriteriaRate.scala" -> "the writers themselves (rateCriterionIfOpen gates, then calls rateCriterionIn)"
  )

  /** A reference of an ungated writer: `\b` after the name, so `rateIfOpen` and `rateCriterionIfOpen` don't match. */
  private val ungated =
    """\bVoteJdbc\s*\.\s*(rate|rateIn)\b|\bCriteriaRate\s*\.\s*(updateRate|updateRateIn|rateCriterion|rateCriterionIn)\b""".r

  /** An import of the objects' members: all of them, a selection, or an ungated writer by name. */
  private val memberImport =
    """\bimport\s+[\w.]*\b(VoteJdbc|CriteriaRate)\s*\.\s*(_|\{[^}]*\}|rate\b|rateIn\b|updateRate\w*|rateCriterion\b|rateCriterionIn\b)""".r

  private def callers: Set[String] =
    SourceScan.files("app", ".scala")
      .filter(s => ungated.findFirstIn(s.text).isDefined || memberImport.findFirstIn(s.text).isDefined)
      .map(_.path).toSet

  "a juror's vote in app/" should {
    "be written only through the gated writers" in {
      (callers -- Allowed.keySet) must beEmpty
    }
    "catch the ways around the plain call" in {
      val evasions = Seq("VoteJdbc.rate(1, 2, 3, 1)", "VoteJdbc . rate (1, 2, 3)", "val f = VoteJdbc.rate _",
        "CriteriaRate.updateRateIn(v, c, r)", "CriteriaRate.rateCriterionIn(v, c, r)",
        "CriteriaRate.rateCriterion(v, c, r)")
      val imports =
        Seq("import db.scalikejdbc.VoteJdbc._", "import org.intracer.wmua.CriteriaRate.{rateCriterion => rc}",
          "import db.scalikejdbc.VoteJdbc.rate")
      val gated = Seq("VoteJdbc.rateIfOpen(1, 2, 3, 1)", "CriteriaRate.rateCriterionIfOpen(r, v, c, 1)",
        "import db.scalikejdbc.VoteJdbc")
      (evasions.filterNot(e => ungated.findFirstIn(e).isDefined) must beEmpty) and
        (imports.filterNot(i => memberImport.findFirstIn(i).isDefined) must beEmpty) and
        (gated.filter(g => ungated.findFirstIn(g).isDefined || memberImport.findFirstIn(g).isDefined) must beEmpty)
    }
  }
}
