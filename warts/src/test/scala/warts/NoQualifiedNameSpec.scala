package warts

import org.specs2.mutable.Specification
import org.wartremover.Main

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.Comparator
import scala.collection.mutable
import scala.collection.mutable.ListBuffer
import scala.reflect.internal.util.{CodeAction, Position}
import scala.tools.nsc.Settings
import scala.tools.nsc.reporters.FilteringReporter

/** NoQualifiedName compiled into a real compiler run (WartRemover's own `Main.compile`, the plugin and the typer)
  * on snippets: a line that ends in `// flagged` must be reported, once, and no other line.
  */
class NoQualifiedNameSpec extends Specification {

  private val Marker = "// flagged"

  /** The source compiled for every example: libraries and a local package beside the code under test. */
  private val Support =
    """package lib {
      |  class Thing; object Thing { def make: Thing = new Thing }; case class Point(x: Int, y: Int)
      |  class Marker(reason: String) extends annotation.StaticAnnotation
      |}
      |package views { package html { object page { def apply(): String = "page" } } }
      |package other { object Holder { object Settings { val x = 1 } } }
      |package box { object Box { def apply[A](a: A): List[A] = List(a) }; object Consts { final val Kind = "kind" } }
      |package object inject { def bind[T]: List[T] = Nil }
      |package defaults {
      |  object Q { def run[A](f: Int => A)(implicit d: Int = 1): A = f(d) }
      |  class R { def list()(implicit s: String, c: Int = 0): Int = c }
      |  object Urls { def url(): String = "" }
      |  object Make { def apply(s: String): R = new R }
      |  object Run { def all(xs: Any*)(f: Int => Int, d: Int = 0): Int = f(d) }
      |}
      |package dep {
      |  class Q[A] { type This = Q[A]; def single()(implicit ev: This =:= Q[Int]): Int = 1 }
      |  object Q { def apply[A](a: A): Q[A] = new Q[A]; val Kind = 1 }
      |}
      |package interp {
      |  object Sql { implicit class Interpolation(val sc: StringContext) extends AnyVal { def sql[A](args: Any*): List[A] = Nil } }
      |}
      |""".stripMargin

  /** (line, message) of every report, and the compiler errors that are not the wart's. */
  private def compile(code: String): (List[(Int, String)], List[String]) = {
    val dir = Files.createTempDirectory("no-qualified-name")
    try compileIn(dir, code)
    finally Files.walk(dir).sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.delete(p))
  }

  private def compileIn(dir: Path, code: String): (List[(Int, String)], List[String]) = {
    val support = dir.resolve("Support.scala")
    val file = dir.resolve("Code.scala")
    Files.write(support, Support.getBytes(StandardCharsets.UTF_8))
    Files.write(file, code.getBytes(StandardCharsets.UTF_8))
    val reports = ListBuffer.empty[(Int, String)]
    val others = ListBuffer.empty[String]
    // As in the build at `-Dwlxjury.full-names=warn`: deprecations shown, the wart's reports warnings, and sbt's
    // reporter (zinc's LoggedReporter) keeping one message per file and point of at least a severity, so that a
    // compiler warning at the same point hides the wart's.
    val shown = mutable.Map.empty[(String, Int), Int]
    val reporter = new FilteringReporter {
      override val settings: Settings = new Settings()
      override def doReport(pos: Position, msg: String, severity: Severity, actions: List[CodeAction]): Unit = {
        val key = (pos.source.path, pos.point)
        if (!pos.isDefined || !shown.get(key).exists(_ >= severity.id)) {
          if (pos.isDefined) shown(key) = severity.id
          if (msg.contains("[wartremover:NoQualifiedName]")) reports += (pos.line -> msg)
          else if (severity == ERROR) others += s"${pos.line}: $msg"
        }
      }
    }
    val options = List("-deprecation", "-P:wartremover:only-warn-traverser:warts.NoQualifiedName")
    val args = Main.WartArgs(Nil, List(support.toString, file.toString), options)
    Main.compile(args, Some(reporter))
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

    "flag a full name the typer rewrites: an apply, a package object's member, a folded constant and classOf" in {
      check("""package app
              |object Rewritten {
              |  val applied = lib.Point(1, 2) // flagged
              |  val enumValue = java.util.concurrent.TimeUnit.SECONDS // flagged
              |  val constant = java.lang.Integer.MAX_VALUE // flagged
              |  val generic = box.Box("x") // flagged
              |    .map(identity)
              |  val packageObject = inject.bind[String] // flagged
              |  val inLambda = List(1).map(_ => inject.bind[Int]) // flagged
              |  val cls = classOf[lib.Thing] // flagged
              |  val nestedCls = classOf[java.util.Map.Entry[_, _]] // flagged
              |}
              |object Interpolated {
              |  import interp.Sql._
              |  val inSql = sql"a ${box.Consts.Kind}" // flagged
              |  val importedCls = classOf[Interpolation]
              |  val rootedCls = classOf[_root_.lib.Thing]
              |}
              |""".stripMargin)
    }

    "flag a full name in a qualifier the typer hoists into a stable value, and in a call with default or repeated parameters" in {
      check("""package app
              |import defaults.Q
              |import dep.{Q => DQ}
              |import defaults.Run
              |object Hoisted {
              |  implicit val s: String = ""
              |  val listed = defaults.Make("x") // flagged
              |    .list()
              |  val ran = Q.run(_ => box.Box(1)) // flagged
              |  val ran2 = Q.run(_ => box.Consts.Kind) // flagged
              |  val stabilized = dep.Q(1).single() // flagged
              |  val inside = DQ(List(1).map(_ => dep.Q.Kind).head).single() // flagged
              |  val imported = DQ(1).single()
              |  val rooted = _root_.dep.Q(1).single()
              |  val repeated = defaults.Run.all(1, 2)(identity) // flagged
              |  val repeatedArg = Run.all(1, dep.Q.Kind)(identity) // flagged
              |  val repeatedConstant = Run.all(1, box.Consts.Kind)(identity) // flagged
              |  val repeatedImported = Run.all(1, DQ.Kind)(identity)
              |  val autoApplied = defaults.Urls.url.length // flagged
              |}
              |""".stripMargin)
    }

    "flag a full name in a pattern, a type test, a parent type, a self-type, a type alias and an annotation's arguments" in {
      check("""package app
              |class Tagged(what: Class[_]) extends annotation.StaticAnnotation
              |object Positions {
              |  def matched(a: Any): Any = a match {
              |    case x: lib.Thing => x // flagged
              |    case other        => other
              |  }
              |  def tested(a: Any): Boolean = a.isInstanceOf[lib.Thing] // flagged
              |  type Alias = lib.Thing // flagged
              |  @Tagged(classOf[lib.Thing]) // flagged
              |  def tagged: Int = 1
              |  @lib.Marker("why") // flagged
              |  def marked: Int = 1
              |}
              |class Child extends lib.Thing // flagged
              |trait Selfish { self: lib.Thing => } // flagged
              |""".stripMargin)
    }

    "leave a definition that suppresses the wart, for a deliberate exception" in {
      check("""package app
              |object Clash {
              |  // java.lang.Long beside Scala's Long, which a renaming import would read worse
              |  @SuppressWarnings(Array("warts.NoQualifiedName"))
              |  def boxed(n: Long): java.lang.Long = java.lang.Long.valueOf(n)
              |  def unboxed(n: java.lang.Long): Long = n // flagged
              |}
              |@SuppressWarnings(Array("warts.NoQualifiedName"))
              |object Excepted {
              |  val now = java.time.Instant.now()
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
              |object Desugared {
              |  val (left, right) = (1, "one")
              |  val Seq(first, second) = Seq(1, 2)
              |  val pairs = for { a <- Seq(1, 2); b <- Option(a) } yield (a, b)
              |}
              |""".stripMargin)
    }

    "leave the code a macro generates (play-json's Json.format), and flag a full name in the macro's call" in {
      check("""package app
              |import play.api.libs.json.{Json, OFormat}
              |case class Point(x: Int, y: Int)
              |object Point {
              |  implicit val format: OFormat[Point] = Json.format[Point]
              |}
              |object Formats {
              |  val written: OFormat[lib.Point] = // flagged
              |    Json.format[lib.Point] // flagged
              |}
              |""".stripMargin)
    }
  }
}
