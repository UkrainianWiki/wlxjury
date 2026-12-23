package testkit

import org.specs2.mutable.Specification
import security.SourceScan
import security.SourceScan.Source

/** A spec on the shared test database extends a base of `testkit` ([[DbSpec]] or [[ScopedDbSpec]], [[RollbackDbSpec]]
  * or [[ScopedRollbackDbSpec]], [[AppDbSpec]] or [[ScopedAppDbSpec]], [[ReadOnlyFixtureSpec]], or [[AppSpec]] with
  * `PlayTestDb`), not the raw `Specification` or `PlaySpecification` with the database's traits mixed in (testing
  * practices §1.4). The scan reads every class header under `test/`, line breaks and all, and flags a raw spec that
  * mixes in `TestDb`, `PlayTestDb` or a trait of the tests' own built on them, or that truncates the
  * database (`truncateAll()`), which is [[DbSpec]]'s. The bases' files have the raw ones, [[DbSpecBase]] (under
  * [[DbSpec]] and [[ScopedDbSpec]]) and [[RollbackDbSpecBase]] (under [[RollbackDbSpec]] and [[ScopedRollbackDbSpec]])
  * in `DbSpec.scala`, [[AppDbSpecBase]] (under [[AppDbSpec]] and [[ScopedAppDbSpec]]) in `AppSpec.scala`.
  */
class SpecBasesSpec extends Specification {
  sequential

  /** The files allowed a raw spec on the database, each with its reason. */
  private val Allowed: Map[String, String] = Map.empty

  "a spec on the shared test database" should {

    "extend a base of testkit, not the raw Specification with the database's traits" in {
      val found = SpecBasesSpec.hits(sources).filterNot(h => Allowed.contains(h.path))
      found.map(_.toString) must beEmpty
    }

    "be found by the scan: the bases are its hits in the real sources (it is not vacuous)" in {
      val bases = SpecBasesSpec.rawHits(sources).filter(h => SpecBasesSpec.BasesFiles.contains(h.path))
      bases.map(h => h.name -> h.why) must contain(exactly(
        "DbSpecBase" -> "mixes in TestDb",
        "RollbackDbSpecBase" -> "mixes in TestDb",
        "AppDbSpecBase" -> "mixes in PlayTestDb"
      ))
      SpecBasesSpec.dbTraits(sources) must contain(allOf("TestDb", "PlayTestDb", "AutoRollbackDb"))
      SpecBasesSpec.headers(sources).count(_.raw) must beGreaterThan(100)
    }

    "be flagged with its header across lines, a trait built on TestDb, or its own truncation" in {
      def src(path: String, text: String) = Source(path, SourceScan.stripComments(text))
      val bad = Seq(
        src("test/a/MultiLineSpec.scala",
          """class MultiLineSpec
            |    extends Specification
            |    with FakeWikimedia
            |    with
            |      TestDb
            |    with BeforeAll {
            |}""".stripMargin),
        src("test/a/TruncatingSpec.scala",
          """class TruncatingSpec extends org.specs2.mutable.Specification with BeforeAll with
            |  BeforeEach {
            |  override protected def before: Any = SharedTestDb.truncateAll()
            |}""".stripMargin),
        src("test/a/PlaySpec.scala", "class PlaySpec extends PlaySpecification with PlayTestDb {}"),
        src("test/a/OwnDb.scala", "trait OwnDb extends Fixtures with db.scalikejdbc.TestDb { }"),
        src("test/a/OwnDbSpec.scala", "class OwnDbSpec extends mutable.Specification with OwnDb")
      )
      val good = Seq(
        src("test/b/OnBaseSpec.scala", "class OnBaseSpec extends DbSpec with JuryTestHelpers {}"),
        src("test/b/HelpersSpec.scala", "class HelpersSpec extends Specification with TestDbHelpers {}"),
        src("test/b/PlayDbSpec.scala", "class PlayDbSpec extends AppSpec with PlayTestDb {}"),
        src("test/b/Commented.scala",
          "// class Old extends Specification with TestDb\nclass UnitSpec extends Specification {}"),
        src("test/b/TwoSpecs.scala",
          """class UnitPartSpec extends Specification {
            |  "x" in { 1 === 1 }
            |}
            |
            |class DbPartSpec extends DbSpec {
            |  "y" in { SharedTestDb.truncateAll(); ok }
            |}""".stripMargin)
      )
      SpecBasesSpec.hits(bad ++ good).map(h => h.name -> h.why) must contain(exactly(
        "MultiLineSpec" -> "mixes in TestDb",
        "TruncatingSpec" -> "truncates the database",
        "PlaySpec" -> "mixes in PlayTestDb",
        "OwnDbSpec" -> "mixes in OwnDb"
      ))
    }

    "not keep an allowance a file no longer needs" in {
      val hitPaths = SpecBasesSpec.hits(sources).map(_.path).toSet
      Allowed.keySet.filterNot(hitPaths.contains) must beEmpty
    }
  }

  /** The tests' sources, but this file: its bad examples are strings. */
  private lazy val sources: Seq[Source] =
    SourceScan.files("test", ".scala").filterNot(_.path == "test/testkit/SpecBasesSpec.scala")
}

object SpecBasesSpec {

  private final case class Header(path: String, offset: Int, name: String, kind: String, parent: String,
      mixins: Seq[String], body: String) {

    /** A specs2 or Play specification itself, not one of the bases. */
    def raw: Boolean = kind == "class" && RawParents.contains(parent)
  }

  private final case class Hit(path: String, line: Int, name: String, why: String) {
    override def toString: String =
      s"$path:$line: $name $why: extend testkit's DbSpec, RollbackDbSpec, AppDbSpec or ReadOnlyFixtureSpec"
  }

  private val RawParents = Set(
    "Specification", "mutable.Specification", "org.specs2.mutable.Specification",
    "PlaySpecification", "play.api.test.PlaySpecification"
  )

  private val TypeName = """[\w.]+(?:\[[^\]]*\])?"""

  /** A definition's header: its kind and name, its type and value parameters, the parent and the
    * `with` list, whatever whitespace or line breaks separate them.
    */
  private val HeaderPattern =
    ("""\b(class|trait|object)\s+(\w+)(?:\[[^\]]*\])?(?:\s*\([^)]*\))*\s+extends\s+(""" + TypeName +
      """)(?:\([^)]*\))?((?:\s+with\s+""" + TypeName + """)*)""").r

  private val Mixin = ("""with\s+(""" + TypeName + """)""").r

  /** Where a top-level definition starts: a header's body runs to the next one. */
  private val TopLevel =
    """(?m)^(?:(?:abstract|final|sealed|case|private|protected|implicit)\s+)*(?:class|trait|object)\b""".r

  private val Truncation = """\btruncateAll\s*\(""".r

  private def simple(typeName: String): String = typeName.takeWhile(_ != '[').split('.').last

  private def headers(sources: Seq[Source]): Seq[Header] =
    sources.flatMap { s =>
      val starts = TopLevel.findAllMatchIn(s.text).map(_.start).toList
      HeaderPattern.findAllMatchIn(s.text).map { m =>
        val end = starts.find(_ > m.start).getOrElse(s.text.length)
        val mixins = Mixin.findAllMatchIn(m.group(4)).map(w => simple(w.group(1))).toList
        Header(s.path, m.start, m.group(2), m.group(1), m.group(3).takeWhile(_ != '['), mixins,
          s.text.substring(m.start, end))
      }.toList
    }

  /** `TestDb`, `PlayTestDb` and the tests' traits that extend them, directly or through another. */
  private def dbTraits(sources: Seq[Source]): Set[String] = {
    val traits = headers(sources).filter(_.kind == "trait")
    @annotation.tailrec
    def grow(known: Set[String]): Set[String] = {
      val more = known ++ traits.filter(t => (simple(t.parent) +: t.mixins).exists(known.contains)).map(_.name)
      if (more == known) known else grow(more)
    }
    grow(Set("TestDb", "PlayTestDb"))
  }

  /** The raw specs on the database, the bases of `testkit` among them. */
  private def rawHits(sources: Seq[Source]): Seq[Hit] = {
    val db = dbTraits(sources)
    val byPath = sources.map(s => s.path -> s).toMap
    headers(sources).filter(_.raw).flatMap { h =>
      val line = byPath(h.path).lineOf(h.offset)
      h.mixins.find(db.contains).map(t => Hit(h.path, line, h.name, s"mixes in $t"))
        .orElse(Truncation.findFirstIn(h.body).map(_ => Hit(h.path, line, h.name, "truncates the database")))
    }
  }

  /** The raw specs on the database but the bases themselves (`testkit`'s `DbSpec.scala` and `AppSpec.scala`). */
  private def hits(sources: Seq[Source]): Seq[Hit] = rawHits(sources).filterNot(h => BasesFiles.contains(h.path))

  private val BasesFiles = Set("test/testkit/DbSpec.scala", "test/testkit/AppSpec.scala")
}
