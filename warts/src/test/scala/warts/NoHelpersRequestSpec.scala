package warts

import org.specs2.mutable.Specification
import org.wartremover.Main

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Comparator
import scala.collection.mutable.ListBuffer
import scala.reflect.internal.util.{CodeAction, Position}
import scala.tools.nsc.Settings
import scala.tools.nsc.reporters.FilteringReporter

/** NoHelpersRequest compiled into a real compiler run (WartRemover's `Main.compile`) on snippets, against a stand-in
  * of Play's `play.api.test` (the warts' classpath has no Play): a line that ends in `// flagged` must be reported,
  * once, and no other line.
  */
class NoHelpersRequestSpec extends Specification {

  private val Marker = "// flagged"

  /** Play's `Helpers` as far as the wart reads it: an object that sends requests, and the same methods on a spec. */
  private val Support =
    """package play.api.test {
      |  trait RouteInvokers {
      |    def route(app: String, request: String): Option[Int] = Some(1)
      |    def route(app: String, rh: String, body: String): Option[Int] = Some(1)
      |    def call(action: String, request: String): Int = 1
      |    def jRoute(app: String, request: String): Option[Int] = Some(1)
      |    def status(result: Int): Int = result
      |  }
      |  object Helpers extends RouteInvokers
      |  abstract class PlaySpecification extends RouteInvokers
      |}
      |""".stripMargin

  /** The lines the wart reported, and the compiler errors that are not the wart's. */
  private def compile(code: String): (List[Int], List[String]) = {
    val dir = Files.createTempDirectory("no-helpers-request")
    try {
      val support = dir.resolve("Support.scala")
      val file = dir.resolve("Code.scala")
      Files.write(support, Support.getBytes(StandardCharsets.UTF_8))
      Files.write(file, code.getBytes(StandardCharsets.UTF_8))
      val reports = ListBuffer.empty[Int]
      val others = ListBuffer.empty[String]
      val reporter = new FilteringReporter {
        override val settings: Settings = new Settings()
        override def doReport(pos: Position, msg: String, severity: Severity, actions: List[CodeAction]): Unit =
          if (msg.contains("[wartremover:NoHelpersRequest]")) reports += pos.line
          else if (severity == ERROR) others += s"${pos.line}: $msg"
      }
      val options = List("-P:wartremover:only-warn-traverser:warts.NoHelpersRequest")
      Main.compile(Main.WartArgs(Nil, List(support.toString, file.toString), options), Some(reporter))
      (reports.toList, others.toList)
    } finally Files.walk(dir).sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.delete(p))
  }

  private def check(code: String) = {
    val (reports, others) = compile(code)
    val marked = code.linesIterator.zipWithIndex.collect { case (l, i) if l.trim.endsWith(Marker) => i + 1 }.toList
    (others must beEmpty) and (reports.sorted must_== marked)
  }

  "NoHelpersRequest" should {
    "flag a request through Helpers, written so or imported" in {
      check("""package app
              |import play.api.test.Helpers
              |object Written {
              |  val routed = Helpers.route("app", "GET /") // flagged
              |  val withBody = Helpers.route("app", "POST /", "body") // flagged
              |  val called = Helpers.call("action", "GET /") // flagged
              |  val java = Helpers.jRoute("app", "GET /") // flagged
              |  val full = play.api.test.Helpers.route("app", "GET /") // flagged
              |}
              |object Imported {
              |  import play.api.test.Helpers._
              |  def page(app: String) = route(app, "GET /").get // flagged
              |}
              |object Selected {
              |  import play.api.test.Helpers.{route => send}
              |  def page(app: String) = send(app, "GET /") // flagged
              |}
              |""".stripMargin)
    }

    "leave a spec's own route and call, the rest of Helpers, another object's route, a suppressed definition and class" in {
      check("""package app
              |import play.api.test.{Helpers, PlaySpecification}
              |class OwnSpec extends PlaySpecification {
              |  val routed = route("app", "GET /")
              |  val called = call("action", "GET /")
              |  val viaThis = this.route("app", "GET /")
              |  val status = Helpers.status(1)
              |}
              |class Requests(spec: PlaySpecification) {
              |  def page(app: String) = spec.route(app, "GET /")
              |}
              |object Excepted {
              |  // a benchmark of a controller, beside no spec
              |  @SuppressWarnings(Array("warts.NoHelpersRequest"))
              |  def timed(app: String) = Helpers.call(app, "GET /")
              |  def untimed(app: String) = Helpers.call(app, "GET /") // flagged
              |}
              |// a spec with an app of its own, no shared pool
              |@SuppressWarnings(Array("warts.NoHelpersRequest"))
              |class ExceptedSpec {
              |  val routed = Helpers.route("app", "GET /")
              |  def called(app: String) = Helpers.call(app, "GET /")
              |}
              |""".stripMargin)
    }
  }
}
