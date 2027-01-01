package testkit

import org.specs2.mutable.Specification
import security.SourceScan

/** A spec's own members are `private` (testing practices §1.4a): a top-level member of a spec
  * class or of its companion object (a template named `...Spec` in a `*Spec.scala` file under
  * `test/`) is `private`, `protected` or an `override`. Nothing outside a spec reads its helpers,
  * and once they are private, scalac reports the ones nothing reads (`-Wunused:privates`, an error
  * in Test). Other templates of such a file (a helper object beside the spec) are not checked.
  */
class SpecMembersSpec extends Specification {
  sequential

  /** Files whose spec keeps a member public because another spec reads it; one reason each. */
  private val Allowed: Map[String, String] = Map(
    "test/security/access/RouteAuthSpec.scala" -> "RouteAuthSpec.Public: SignedOutSpec skips the public routes by it",
    "test/db/migrations/MigrationNamingSpec.scala" -> "MigrationNamingSpec.version: MigrationSchemaSpec picks its migrations by it"
  )

  private val Template = """^(?:\w+\s+)*(?:class|object|trait)\s+(\w+)""".r
  private val Modifier =
    """(?:implicit|lazy|final|sealed|case|abstract|override|(?:private|protected)\s*(?:\[\s*\w+\s*\])?)"""
  private val Member =
    ("""^(?: {2}|\t)(?:@\S+\s+)*((?:""" + Modifier + """\s+)*)(def|val|var|class|object|trait|type)\s+([^\s:(\[=]+)""").r
  private val Restricted = """\b(?:private|protected|override)\b""".r

  /** The top-level members of a source's spec templates, each with its line and whether it is restricted. */
  private def members(text: String): Seq[(Int, String, Boolean)] = {
    var template: Option[String] = None
    text.split("\n", -1).toSeq.zipWithIndex.flatMap { case (line, i) =>
      Template.findPrefixMatchOf(line) match {
        case Some(m) =>
          template = Some(m.group(1)); None
        case None if line.startsWith("}") =>
          template = None; None
        case None if template.exists(_.endsWith("Spec")) =>
          Member.findPrefixMatchOf(line).map(m => (i + 1, m.group(3), Restricted.findFirstIn(m.group(1)).nonEmpty))
        case None => None
      }
    }
  }

  private def publicMembers(text: String): Seq[String] =
    members(text).collect { case (line, name, false) => s"$line: $name" }

  private lazy val specs = SourceScan.files("test", "Spec.scala")

  "a spec's top-level members" should {

    "be private, protected or an override, unless the file is allowed" in {
      val hits =
        specs.filterNot(s => Allowed.contains(s.path)).flatMap(s => publicMembers(s.text).map(h => s"${s.path}:$h"))
      hits must beEmpty
    }

    "be found by the scan (it is not vacuous)" in {
      val seen = specs.map(s => members(s.text))
      (specs.size must beGreaterThan(400)) and
        (seen.count(_.nonEmpty) must beGreaterThan(200)) and
        (seen.flatten[(Int, String, Boolean)].count(_._3) must beGreaterThan(300))
    }

    "flag a public member, whatever its spacing, and pass restricted ones and other templates" in {
      val source =
        """class ExampleSpec extends Specification {
          |  val a = 1
          |  implicit   lazy  val b: Int = 2
          |  @nowarn("x")  def c(): Unit = ()
          |  final  case class D(x: Int)
          |<TAB>def e = 5
          |  private  val f = 1
          |  private[this]  def g = 1
          |  protected [testkit] def h = 1
          |  override<TAB>def i = 1
          |  implicit  private val j = 1
          |    val local = 1
          |}
          |object Helper {
          |  val k = 1
          |}
          |object ExampleSpec {
          |  def l = 1
          |}
          |""".stripMargin.replace("<TAB>", "\t")
      publicMembers(source) must beEqualTo(Seq("2: a", "3: b", "4: c", "5: D", "6: e", "18: l"))
    }

    "list only files that still need it" in {
      val byPath = specs.map(s => s.path -> s).toMap
      Allowed.keys.toSeq.filterNot(p => byPath.get(p).exists(s => publicMembers(s.text).nonEmpty)) must beEmpty
    }
  }
}
