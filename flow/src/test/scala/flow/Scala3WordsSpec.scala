package flow

import java.nio.file.{Files, Paths}

import scala.jdk.CollectionConverters._

import org.specs2.mutable.Specification

/** The module moves to Scala 3 by a recompile (docs/plans/2026-12-04-round-pages-d.md §4.1): no name of its own may
  * be a word Scala 3 reserves and 2.13 does not.
  */
class Scala3WordsSpec extends Specification {

  private val Reserved = "given|enum|export|then"
  private val Named    = s"""\\b(?:val|var|def|object|class|trait|type)\\s+(?:$Reserved)\\b|\\.(?:$Reserved)\\b""".r

  private def sources = {
    val walk = Files.walk(Paths.get("flow/src"))
    try walk.iterator().asScala.filter(_.toString.endsWith(".scala")).toList
    finally walk.close()
  }

  "the module's sources" should {
    "be found, so that the check reads something" in {
      sources.size must beGreaterThan(10)
    }
    "name nothing by a word Scala 3 reserves" in {
      val uses = for {
        file          <- sources if file.getFileName.toString != "Scala3WordsSpec.scala"
        (line, index) <- Fixtures.read(file.toString).split("\n").toSeq.zipWithIndex
        if Named.findFirstIn(line.replaceAll("//.*", "")).isDefined
      } yield s"$file:${index + 1}"
      uses must beEmpty
    }
  }
}
