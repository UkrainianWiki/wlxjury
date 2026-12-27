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

/** NoDirectActionCall compiled into a real compiler run (WartRemover's `Main.compile`) on snippets, against stand-ins
  * of Play's actions and of the spec bases (the warts' classpath has neither): a line that ends in `// flagged` must
  * be reported, once, and no other line.
  */
class NoDirectActionCallSpec extends Specification {

  private val Marker = "// flagged"

  /** Play's actions as far as the wart reads them, and the bases: the checked one with its checked path. */
  private val Support =
    """package play.api.mvc {
      |  trait RequestHeader
      |  trait Request[A] extends RequestHeader
      |  class Accumulator { def run(): Int = 1 }
      |  // its apply is Function1's, as Play's is
      |  trait EssentialAction extends (RequestHeader => Accumulator) {
      |    def apply(): EssentialAction = this
      |  }
      |  trait Action[A] extends EssentialAction {
      |    def apply(request: Request[A]): Int
      |    def apply(rh: RequestHeader): Accumulator = new Accumulator
      |    override def apply(): Action[A] = this
      |  }
      |}
      |package org.specs2.specification.core {
      |  trait SpecificationStructure
      |}
      |package testkit {
      |  import play.api.mvc._
      |  abstract class AppSpec extends org.specs2.specification.core.SpecificationStructure
      |  abstract class AppDbSpecBase extends org.specs2.specification.core.SpecificationStructure {
      |    def call(action: EssentialAction, rh: RequestHeader): Int = 1
      |  }
      |  abstract class AppDbSpec extends AppDbSpecBase
      |  abstract class ScopedAppDbSpec extends AppDbSpecBase {
      |    // the checked path: the check, then the action applied as the example wrote it
      |    @SuppressWarnings(Array("warts.NoDirectActionCall"))
      |    protected def runChecked(action: EssentialAction)(rh: RequestHeader): Int = action(rh).run()
      |  }
      |}
      |""".stripMargin

  /** The lines the wart reported, and the compiler errors that are not the wart's. */
  private def compile(code: String): (List[Int], List[String]) = {
    val dir = Files.createTempDirectory("no-direct-action-call")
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
          if (msg.contains("[wartremover:NoDirectActionCall]")) reports += pos.line
          else if (severity == ERROR) others += s"${pos.line}: $msg"
      }
      val options = List("-P:wartremover:only-warn-traverser:warts.NoDirectActionCall")
      Main.compile(Main.WartArgs(Nil, List(support.toString, file.toString), options), Some(reporter))
      (reports.toList, others.toList)
    } finally Files.walk(dir).sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.delete(p))
  }

  private def check(code: String) = {
    val (reports, others) = compile(code)
    val marked = code.linesIterator.zipWithIndex.collect { case (l, i) if l.trim.endsWith(Marker) => i + 1 }.toList
    (others must beEmpty) and (reports.sorted must_== marked)
  }

  "NoDirectActionCall" should {
    "flag an action applied to a request in a class on ScopedAppDbSpec, written so or by its apply" in {
      check("""package app
              |import play.api.mvc._
              |class ScopedSpec(action: Action[String], essential: EssentialAction, rh: RequestHeader,
              |    req: Request[String]) extends testkit.ScopedAppDbSpec {
              |  val applied = action.apply(rh).run() // flagged
              |  val bare = action(rh).run() // flagged
              |  val withBody = action(req) // flagged
              |  val essentialToo = essential(rh).run() // flagged
              |  def inHelper(a: EssentialAction) = a.apply(rh) // flagged
              |  object Nested { val again = essential(rh) } // flagged
              |  class Helper { def send = essential(rh) } // flagged
              |}
              |abstract class Middle extends testkit.ScopedAppDbSpec
              |class Deeper(action: EssentialAction, rh: RequestHeader) extends Middle {
              |  val applied = action(rh) // flagged
              |}
              |""".stripMargin)
    }

    "leave the checked path, call, Action.apply(), other bases, also nested, and a suppressed definition and class" in {
      check("""package app
              |import play.api.mvc._
              |class ScopedSpec(action: Action[String], rh: RequestHeader) extends testkit.ScopedAppDbSpec {
              |  val checked = runChecked(action)(rh)
              |  val called = call(action, rh)
              |  val itself = action.apply()
              |  val viaItself = runChecked(action())(rh)
              |  val essentialItself = (action: EssentialAction).apply()
              |  // a reason the request is applied directly
              |  @SuppressWarnings(Array("warts.NoDirectActionCall"))
              |  def excepted = action(rh).run()
              |  def unexcepted = action(rh).run() // flagged
              |}
              |class SerialSpec(action: Action[String], rh: RequestHeader) extends testkit.AppDbSpec {
              |  val applied = action(rh).run()
              |}
              |class ViewSpec(action: EssentialAction, rh: RequestHeader) extends testkit.AppSpec {
              |  val applied = action(rh).run()
              |}
              |class Outer(action: EssentialAction, rh: RequestHeader) extends testkit.ScopedAppDbSpec {
              |  class NestedSerial extends testkit.AppDbSpec {
              |    val applied = action(rh).run()
              |  }
              |  val afterIt = action(rh).run() // flagged
              |}
              |object Helper {
              |  def apply(action: EssentialAction, rh: RequestHeader) = action(rh).run()
              |}
              |// a class whose requests are applied directly on purpose
              |@SuppressWarnings(Array("warts.NoDirectActionCall"))
              |class ExceptedSpec(action: EssentialAction, rh: RequestHeader) extends testkit.ScopedAppDbSpec {
              |  val applied = action(rh).run()
              |}
              |""".stripMargin)
    }
  }
}
