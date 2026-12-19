package warts

import org.specs2.mutable.Specification
import org.wartremover.Main

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import scala.collection.mutable.ListBuffer
import scala.reflect.internal.util.Position
import scala.tools.nsc.reporters.Reporter

/** NoQualifiedName compiled into a real compiler run (WartRemover's own `Main.compile`, the plugin and the typer)
  * on snippets: a line that ends in `// flagged` must be reported, once, and no other line.
  */
class NoQualifiedNameSpec extends Specification {

  private val Marker = "// flagged"

  /** The source compiled for every example: libraries and a local package beside the code under test. */
  private val Support =
    """package lib { class Thing; object Thing { def make: Thing = new Thing } }
      |package views { package html { object page { def apply(): String = "page" } } }
      |package other { object Holder { object Settings { val x = 1 } } }
      |""".stripMargin

  /** (line, message) of every report, and the compiler errors that are not the wart's. */
  private def compile(code: String): (List[(Int, String)], List[String]) = {
    val dir = Files.createTempDirectory("no-qualified-name")
    val support = dir.resolve("Support.scala")
    val file = dir.resolve("Code.scala")
    Files.write(support, Support.getBytes(StandardCharsets.UTF_8))
    Files.write(file, code.getBytes(StandardCharsets.UTF_8))
    val reports = ListBuffer.empty[(Int, String)]
    val others = ListBuffer.empty[String]
    val reporter = new Reporter {
      override protected def info0(pos: Position, msg: String, severity: Severity, force: Boolean): Unit =
        if (msg.contains("[wartremover:NoQualifiedName]")) reports += (pos.line -> msg)
        else if (severity == ERROR) others += s"${pos.line}: $msg"
    }
    Main.compile(Main.WartArgs(List("warts.NoQualifiedName"), List(support.toString, file.toString), Nil), Some(reporter))
    (reports.toList, others.toList)
  }

  /** The lines the snippet marks, numbered as the compiler numbers them. */
  private def marked(code: String): List[Int] =
    code.linesIterator.zipWithIndex.collect { case (l, i) if l.trim.endsWith(Marker) => i + 1 }.toList

  private def check(code: String) = {
    val (reports, others) = compile(code)
    (others must beEmpty) and (reports.map(_._1).sorted must_== marked(code))
  }

  "NoQualifiedName" should {
    "flag a full name written in a term, a type, `new`, an annotation, a type argument and an interpolation" in {
      check("""package app
              |object Written {
              |  val term = java.time.Instant.now() // flagged
              |  val typed: java.time.Instant = null // flagged
              |  val created = new java.util.ArrayList[Int]() // flagged
              |  @java.lang.Deprecated // flagged
              |  def annotated: Int = 1
              |  val argument = List.empty[java.time.Instant] // flagged
              |  val interpolated = s"${java.time.Duration.ZERO}" // flagged
              |  val local = lib.Thing.make // flagged
              |}
              |""".stripMargin)
    }

    "flag a chain once, also in a case class whose synthetic members copy it" in {
      check("""package app
              |case class Stamped(at: java.time.Instant) // flagged
              |object Once {
              |  val chained = java.time.Instant.now().plusSeconds(1).getEpochSecond // flagged
              |}
              |""".stripMargin)
    }

    "leave an imported name, a value's capitalised member, _root_, views.html and a package reached by an import" in {
      check("""package app
              |import java.time.Instant
              |import scala.collection.mutable
              |object Allowed {
              |  val imported = Instant.now()
              |  val ctx = other.Holder // flagged
              |  val member = ctx.Settings.x
              |  val rooted = _root_.java.time.Instant.EPOCH
              |  val template = views.html.page()
              |  val nested = mutable.ListBuffer.empty[Int]
              |  val text = "java.time.Instant in a string" // java.time.Instant in a comment
              |}
              |object Shadowed {
              |  val lib = Allowed.ctx
              |  val member = lib.Settings.x
              |}
              |""".stripMargin)
    }

    "leave the code a macro generates (play-json's Json.format)" in {
      check("""package app
              |import play.api.libs.json.{Json, OFormat}
              |case class Point(x: Int, y: Int)
              |object Point {
              |  implicit val format: OFormat[Point] = Json.format[Point]
              |}
              |""".stripMargin)
    }
  }
}
