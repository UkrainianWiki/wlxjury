package flow

import Fixtures._
import org.specs2.mutable.Specification

import java.nio.file.Paths

class FlowToolSpec extends Specification {

  private val texts = new Texts(Texts.parse(read("conf/messages.en")))
  private val scan = ViewScan.scan(Paths.get("web/app/views"))

  "the files the specs expect" should {
    "be the three the tool writes: each model's findings and the comparison" in {
      FlowTool.expectedFiles(texts, scan).map(_._1) must_== Seq(
        "round-pages.findings.tsv", "round-pages.variant-d.findings.tsv", "compare.md")
    }
    "be as the tool writes them now: a model changed on purpose has them written again" in {
      FlowTool.expectedFiles(texts, scan).map { case (name, text) =>
        name -> (read(s"flow/src/test/resources/flow/$name") == text)
      } must_== Seq("round-pages.findings.tsv" -> true, "round-pages.variant-d.findings.tsv" -> true,
        "compare.md" -> true)
    }
  }
}
