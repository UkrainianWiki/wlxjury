package security
package data

import org.specs2.mutable.Specification

/** The airtight pause's tripwire (docs/plans/2026-12-01-airtight-round-pause.md): in `app/`, a juror's vote is written
  * only through the gated writers, [[db.scalikejdbc.VoteJdbc.rateIfOpen]] and
  * [[ua.org.wikimedia.wlx.jury.CriteriaRate.rateCriterionIfOpen]], which share-lock the round and check it in the vote's own
  * transaction. The ungated writers (`VoteJdbc.rate` / `rateIn`, `CriteriaRate.updateRate` / `updateRateIn` /
  * `rateCriterion` / `rateCriterionIn`) stay for the tests and data setup. A call or a reference of them elsewhere in
  * `app/` (with spaces around the dot, an eta-expansion such as `VoteJdbc.rate _`), and an import of their objects'
  * members (`import …VoteJdbc._`, `import …CriteriaRate.{…}`), after which a plain `rate(` would name them, fail here
  * until routed through a gated writer or listed with a reason.
  */
class JurorVoteWritesSpec extends Specification {
  sequential

  /** file -> why it may name an ungated vote writer. None: the writers' own objects (`VoteJdbc`, `CriteriaRate`)
    * call them by their plain names (`rateIn(`), which the scan doesn't read as a reference, and name them only in
    * comments, which it drops; an entry the scan no longer finds fails.
    */
  private val Allowed: Map[String, String] = Map.empty

  /** A reference of an ungated writer: `\b` after the name, so `rateIfOpen` and `rateCriterionIfOpen` don't match. */
  private val ungated =
    """\bVoteJdbc\s*\.\s*(rate|rateIn)\b|\bCriteriaRate\s*\.\s*(updateRate|updateRateIn|rateCriterion|rateCriterionIn)\b""".r

  /** An import of the objects' members: all of them, a selection, or an ungated writer by name. */
  private val memberImport =
    """\bimport\s+[\w.]*\b(VoteJdbc|CriteriaRate)\s*\.\s*(_|\{[^}]*\}|rate\b|rateIn\b|updateRate\w*|rateCriterion\b|rateCriterionIn\b)""".r

  /** A call of a gated writer, the way the voting pages write a juror's vote. */
  private val gated = """\bVoteJdbc\s*\.\s*rateIfOpen\b|\bCriteriaRate\s*\.\s*rateCriterionIfOpen\b""".r

  /** The files of `sources` that name an ungated writer or import the objects' members. */
  private def callers(sources: Seq[SourceScan.Source]): Set[String] =
    sources
      .filter(s => ungated.findFirstIn(s.text).isDefined || memberImport.findFirstIn(s.text).isDefined)
      .map(_.path).toSet

  private lazy val app = SourceScan.files("app", ".scala")

  /** One planted file per text. */
  private def planted(texts: Seq[String]): Seq[SourceScan.Source] =
    texts.zipWithIndex.map { case (t, i) => SourceScan.Source(s"app/controllers/T$i.scala", t) }

  "a juror's vote in app/" should {
    "be written only through the gated writers" in {
      val found = callers(app)
      ((found -- Allowed.keySet) must beEmpty) and
        ((Allowed.keySet -- found) aka "allowed files where the scan finds no ungated writer" must beEmpty)
    }

    "be seen by the scan where the voting pages write it, through the gated writers (it is not vacuous)" in {
      SourceScan.hits(app, gated).keySet must contain(
        allOf("app/controllers/GalleryController.scala", "app/controllers/LargeViewController.scala"))
    }

    "be flagged in each way around the gated writers, and not in a gated call (it is not vacuous)" in {
      val evasions = planted(Seq("VoteJdbc.rate(1, 2, 3, 1)", "VoteJdbc . rate (1, 2, 3)", "val f = VoteJdbc.rate _",
        "VoteJdbc.rateIn(1, 2, 3, 1)", "CriteriaRate.updateRate(v, c, r)", "CriteriaRate.updateRateIn(v, c, r)",
        "CriteriaRate.rateCriterionIn(v, c, r)", "CriteriaRate.rateCriterion(v, c, r)"))
      val imports = planted(Seq("import db.scalikejdbc.VoteJdbc._", "import ua.org.wikimedia.wlx.jury.CriteriaRate._",
        "import ua.org.wikimedia.wlx.jury.CriteriaRate.{rateCriterion => rc}", "import db.scalikejdbc.VoteJdbc.rate",
        "import db.scalikejdbc.VoteJdbc.rateIn", "import ua.org.wikimedia.wlx.jury.CriteriaRate.updateRate",
        "import ua.org.wikimedia.wlx.jury.CriteriaRate.updateRateIn",
        "import ua.org.wikimedia.wlx.jury.CriteriaRate.rateCriterionIn"))
      val gatedCalls = planted(Seq("VoteJdbc.rateIfOpen(1, 2, 3, 1)", "CriteriaRate.rateCriterionIfOpen(r, v, c, 1)",
        "import db.scalikejdbc.VoteJdbc"))
      (callers(evasions) === evasions.map(_.path).toSet) and
        (callers(imports) === imports.map(_.path).toSet) and
        (callers(gatedCalls) must beEmpty) and
        (SourceScan.hits(gatedCalls, gated).keySet === gatedCalls.take(2).map(_.path).toSet)
    }
  }
}
