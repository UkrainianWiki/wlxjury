package testkit

import org.specs2.mutable.Specification
import testkit.ClassRefs.{Call, ClassInfo, MethodInfo, Text}

/** No specs2 spec runs its examples at once without a reason (testing practices §2.7a): a spec runs them one after
  * another when it or a test class it extends says `sequential`, and at once otherwise, which it may only with a
  * [[ExamplesAtOnce.parallelReason]] of its own or a base's. And a spec that says `sequential` under a base that
  * gives such a reason (a base converted to examples at once) keeps it only with a reason of its own
  * ([[SequentialExamples.sequentialReason]], or its serial group's or cleanup's). Read from the compiled test classes'
  * bytecode ([[ClassRefs]]): a call of specs2's `sequential` in the body of the spec's class or of a test class it
  * extends (its constructor, a trait's or an object's initialiser, or an acceptance spec's `is`), and the reasons'
  * methods, each a one-line string literal; never the sources, and no spec is run or initialised. A spec written as
  * an `object` counts too (its class `Name$`), as specs2 runs those as well.
  *
  * Written for both ends of the explicit-sessions plan's `parallel-specs`: today the bases say `sequential` and give
  * no reason; a package's PR that converts a base drops its `sequential` and gives it a `parallelReason`, and this
  * guard then asks a reason of each spec under it that still says `sequential`, with no change here.
  */
class ExamplesAtOnceSpec extends Specification with ExamplesAtOnce {
  import ExamplesAtOnceSpec._

  override protected def parallelReason: String = "scans the compiled classes once; its examples share only caches"

  private lazy val scan = new Scan(ClassRefs.testClasses())

  "a specs2 spec" should {

    "say sequential, or why its examples may run at once" in {
      // by problem, each with its specs: a whole package without `sequential` is one line, not one a spec
      val problems = scan.specs.flatMap(s => scan.problem(s).map(_ -> s)).groupBy(_._1).toSeq.sortBy(_._1)
      problems.map { case (problem, specs) => s"$problem: ${specs.map(_._2).mkString(", ")}" } must beEmpty
    }

    "find the bases sequential, the specs on them, and a converted one at once (it is not vacuous)" in {
      (scan.specs.size must beGreaterThan(400)) and
        (Seq("testkit.DbSpec", "testkit.RollbackDbSpec", "testkit.AppSpec", "testkit.AppDbSpec")
          .filterNot(scan.saysSequential) must beEmpty) and
        (scan.sequential("db.scalikejdbc.round.files.RoundImageCountsDbSpec") must beSome("testkit.DbSpec")) and
        (scan.sequential("db.ColumnLengthSpec") must beSome("testkit.RollbackDbSpec")) and
        (scan.sequential("controllers.contest.ContestFilesPageSpec") must beSome("testkit.AppDbSpec")) and
        // a spec of the default package, converted
        (scan.sequential("ErrorHandlerSpec") must beNone) and
        (scan.parallelReason("ErrorHandlerSpec") must beSome("testkit.ScopedAppDbSpec")) and
        (scan.sequential("controllers.round.edit.form.MinJurorsChoiceSpec") must beSome("testkit.AppSpec")) and
        (scan.sequential("controllers.gallery.PagerSpec") must beNone) and
        // a converted package's spec: its base gives the reason, and nothing in its lineage says sequential
        (scan.sequential("db.scalikejdbc.round.RoundStatusSpec") must beNone) and
        (scan.parallelReason("db.scalikejdbc.round.RoundStatusSpec") must beSome("testkit.ScopedDbSpec")) and
        (scan.sequential("db.scalikejdbc.image.ImageDbNewDbSpec") must beNone) and
        (scan.parallelReason("db.scalikejdbc.image.ImageDbNewDbSpec") must beSome("testkit.ScopedRollbackDbSpec")) and
        (scan.sequential("controllers.round.RoundOriginSpec") must beNone) and
        (scan.parallelReason("controllers.round.RoundOriginSpec") must beSome("testkit.ScopedAppDbSpec")) and
        (scan.sequential("testkit.SerialGroupSpec") must beSome("testkit.SerialGroupSpec")) and
        (scan.sequential(classOf[ExamplesAtOnceSpec].getName) must beNone) and
        (scan.parallelReason(classOf[ExamplesAtOnceSpec].getName) must beSome)
    }

    "flag the probes as the rule says, for today's bases and a converted one" in {
      def problem(probe: Class[_]) = scan.problem(probe.getName)
      import ExamplesAtOnceProbes._
      (problem(classOf[AtOnce]) must beSome(startWith("runs its examples at once with no reason"))) and
        (problem(classOf[SaysSequential]) must beNone) and
        (problem(classOf[OnSequentialBase]) must beNone) and
        (problem(classOf[WithReason]) must beNone) and
        (problem(classOf[ReasonComputed]) must beSome(startWith("a parallelReason that is not a string literal"))) and
        (problem(classOf[ReasonOnTwoLines]) must beSome("a parallelReason of more than one line")) and
        (problem(classOf[ReasonEmpty]) must beSome("an empty parallelReason")) and
        (problem(classOf[ReasonFromTrait]) must beNone) and
        (problem(classOf[OnConvertedBase]) must beNone) and
        (problem(classOf[KeepsSequentialNoReason]) must
          beSome(startWith("says sequential beside a parallelReason (testkit.ExamplesAtOnceProbes$ConvertedBase)"))) and
        (problem(classOf[KeepsSequentialWithReason]) must beNone) and
        (problem(classOf[KeepsSequentialAsSerial]) must beNone) and
        (problem(classOf[KeepsSequentialComputed]) must
          beSome(startWith("a sequentialReason that is not a string literal"))) and
        (problem(AtOnceObject.getClass) must beSome(startWith("runs its examples at once with no reason"))) and
        (problem(SequentialObject.getClass) must beNone) and
        (problem(classOf[SequentialOnlyInAMethod]) must beSome(startWith("runs its examples at once with no reason")))
    }

    "be on DbSpec or AppDbSpec only in the serial group, as a ReadOnlyFixtureSpec or listed: one outside them is scoped" in {
      // since last-specs-scoped (testing practices §2.7a) the two sequential bases are the serial group's and
      // ReadOnlyFixtureSpec's, and three listed specs' beside the group; a new spec outside it goes on ScopedDbSpec or
      // ScopedAppDbSpec
      val onBases = scan.specs.filter(scan.onSequentialDbBase)
      val outside = onBases.filterNot(scan.serialOrReadOnly)
      (outside.filterNot(OnSequentialBaseBeside.contains) must beEmpty) and
        (OnSequentialBaseBeside.keySet.filterNot(outside.contains) must beEmpty) and
        (onBases must contain(allOf("controllers.contest.ContestFilesPageSpec",
          "db.scalikejdbc.round.files.RoundImageCountsDbSpec",
          "controllers.round.edit.form.CutPickerFormReadSpec"))) and
        (onBases.size must beGreaterThan(50))
    }

    "take a spec written as an object, and no nested class" in {
      (Seq("a/BSpec", "a/b/CSpec$", "CSpec").filterNot(topLevel) must beEmpty) and
        (Seq("a/BSpec$Inner", "a/BSpec$Inner$", "a/BSpec$$anon$1", "a/BSpec$$anonfun$1").filter(topLevel) must
          beEmpty)
    }
  }
}

object ExamplesAtOnceSpec {

  /** specs2's `sequential` (`ArgumentsShortcuts`): a call of it in a spec's code sets the spec's arguments. */
  private val Sequential = ("sequential", "()Lorg/specs2/main/Arguments;")

  private val StringGetter = "()Ljava/lang/String;"

  /** Where a spec's body is in its bytecode: a class's constructor, a trait's initialiser, an object's (its
    * constructor or its static initialiser), and an acceptance spec's `is`. A call in another method, which may never
    * run, doesn't make the spec sequential.
    */
  private val BodyMethods = Set("<init>", "<clinit>", "$init$", "is")

  /** A top-level class (`a/b/C`) or object (`a/b/C$`), not a nested one, an anonymous one or a lambda's. */
  private[testkit] def topLevel(name: String): Boolean = {
    val simple = name.substring(name.lastIndexOf('/') + 1)
    !simple.stripSuffix("$").contains('$')
  }

  /** The reasons a spec that says `sequential` may give for it under a converted base. */
  private val SequentialReasons = Seq("sequentialReason", "serialReason", "cleanTablesReason")

  /** The database bases that say `sequential`, the serial group's since `last-specs-scoped`. */
  private val SequentialDbBases = Set("testkit.DbSpec", "testkit.AppDbSpec")

  /** The specs beside the serial group still on a sequential base, each with what its examples share: they say
    * `sequential` through the base until they are converted (the test plan of 2026-12-23, §2, `bases-end-state`).
    */
  private val OnSequentialBaseBeside: Map[String, String] = Map(
    "controllers.account.own.LinkPageProvidersSpec" ->
      "its examples share FakeOAuth's sign-in tag, a var set before each, and the spec's two fake providers",
    "controllers.account.signin.OAuthAcceptSpec" ->
      "its examples share FakeOAuth's sign-in tag, a var set before each, and the spec's two fake providers",
    "db.migrations.VoteGalleryIndexSpec" -> "its examples run their DDL in turn on one scratch database of the spec's",
    "db.scalikejdbc.platform.TxRunnerSpec" -> "its examples' titles take a suffix the spec keeps in a var set before each",
    "services.jobs.JobSchedulerSpec" -> "its examples' schedulers are in one buffer of the spec's, stopped after each"
  )

  /** What may stand on them: a spec of the serial group, or a read-only fixture spec (on `AppDbSpec`). */
  private val SerialOrReadOnly = Set("testkit.SerialGroup", "testkit.ReadOnlyFixtureSpec")

  private final class Scan(classes: Map[String, ClassInfo]) {
    private val loader = getClass.getClassLoader
    private val reach = new ClassRefs.Reach(classes, _ => false, loader)
    private val specBase = Class.forName("org.specs2.specification.core.SpecificationStructure", false, loader)

    private def internal(name: String): String = name.replace('.', '/')
    private def external(name: String): String = name.replace('/', '.')

    /** The concrete top-level specs2 specs, by their classes' names: `a.b.CSpec`, and `a.b.CSpec$` for one written as
      * an `object`.
      */
    lazy val specs: Seq[String] = classes.values.toSeq.filter { c =>
      !c.isAbstract && topLevel(c.name) && reach.subclassOf(c.name, Seq(specBase))
    }.map(c => external(c.name)).sorted

    /** Whether the class itself (not a parent) calls `sequential` in its body. */
    def saysSequential(name: String): Boolean =
      classes.get(internal(name)).exists(_.methods.exists(m =>
        BodyMethods(m.method.name) && m.refs.exists {
          case Call(_, n, d) => (n, d) == Sequential
          case _             => false
        }))

    /** The nearest of the spec and the test classes it extends that says `sequential`, if one does. */
    def sequential(spec: String): Option[String] =
      reach.lineage(internal(spec)).map(external).find(saysSequential)

    /** A trait's forwarder in a class that mixes it in: the trait's default, not the class's own. */
    private def forwarder(m: MethodInfo): Boolean =
      m.refs.nonEmpty && m.refs.forall { case Call(_, n, _) => n == m.method.name + "$"; case _ => false }

    /** The nearest definition of a reason's method among the spec and the test classes it extends. */
    private def reason(spec: String, name: String): Option[MethodInfo] =
      reach.lineage(internal(spec)).iterator.flatMap(c => classes(c).method(name, StringGetter))
        .find(m => !m.isAbstract && !forwarder(m))

    def parallelReason(spec: String): Option[String] = reason(spec, "parallelReason").map(m => external(m.method.owner))

    private def lineageOf(spec: String): Set[String] = reach.lineage(internal(spec)).map(external).toSet

    /** Whether the spec is on `DbSpec` or `AppDbSpec`, the bases that say `sequential`. */
    def onSequentialDbBase(spec: String): Boolean = lineageOf(spec).exists(SequentialDbBases)

    /** Whether the spec is of the serial group or a [[ReadOnlyFixtureSpec]]. */
    def serialOrReadOnly(spec: String): Boolean = lineageOf(spec).exists(SerialOrReadOnly)

    private def literalProblem(name: String, m: MethodInfo): Option[String] = m.refs match {
      case Seq(Text(r)) if r.trim.isEmpty   => Some(s"an empty $name")
      case Seq(Text(r)) if r.contains('\n') => Some(s"a $name of more than one line")
      case Seq(Text(_))                     => None
      case _                                => Some(s"a $name that is not a string literal (${m.method.show})")
    }

    /** What is wrong with how the spec runs its examples, if anything. */
    def problem(spec: String): Option[String] = {
      val parallel = reason(spec, "parallelReason")
      (sequential(spec), parallel) match {
        case (None, None) =>
          Some("runs its examples at once with no reason: say sequential (in it or a base) or give a parallelReason " +
            "(testkit.ExamplesAtOnce)")
        case (None, Some(m))        => literalProblem("parallelReason", m)
        case (Some(_), None)        => None
        case (Some(where), Some(m)) =>
          SequentialReasons.iterator.flatMap(n => reason(spec, n).map(n -> _)).nextOption() match {
            case None =>
              Some(s"says sequential beside a parallelReason (${external(m.method.owner)}) with no reason to keep " +
                s"it ($where): a sequentialReason (testkit.SequentialExamples), a serialReason or a cleanTablesReason")
            case Some(("sequentialReason", r)) => literalProblem("sequentialReason", r)
            case Some(_)                       => None // the serial group's guard and the cleanup's check theirs
          }
      }
    }
  }
}
