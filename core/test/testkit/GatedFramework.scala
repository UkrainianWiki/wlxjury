package testkit

import munit.{Framework => MunitFramework}
import org.specs2.runner.Specs2Framework
import sbt.testing.{EventHandler, Fingerprint, Framework, Logger, Runner, Task, TaskDef}

import scala.util.Try

/** A test framework that runs each spec of another one through the JVM's [[SpecGate]] (testing practices §2.7,
  * §8.5): in one of its slots, and alone if the spec is of the serial group ([[SerialGroup]]). The build runs the
  * specs2 and munit specs through it (`Test / testFrameworks`: [[GatedSpecs2Framework]], [[GatedMunitFramework]]);
  * the rest is the framework's own (its fingerprints, its arguments, its runner and tasks).
  *
  * The gate is taken around the task's `execute`, on the thread of sbt's forked runner that runs the spec, for the
  * spec's whole run: its construction, its steps and examples, its reports. specs2 runs the spec on its own executor
  * meanwhile and the task waits for it, so a spec waiting at the gate holds no thread of specs2's executor (a
  * `BeforeAll` step or the spec's `map` would: a step that waits holds the executor's thread, and with the specs in
  * flight each holding one, the spec that holds the gate could find none to run its examples on). And it covers
  * every spec of the framework, the munit suites and the specs outside the shared bases included, without a line in
  * them.
  */
abstract class GatedFramework(delegate: Framework, gate: () => SpecGate, afterSerial: () => Unit) extends Framework {
  override def name(): String = delegate.name()
  override def fingerprints(): Array[Fingerprint] = delegate.fingerprints()
  override def runner(args: Array[String], remoteArgs: Array[String], testClassLoader: ClassLoader): Runner = {
    // the tests' logging in place before any spec runs: else the first app on SharedDbApp would configure it (a reset
    // of logback) beside the specs in flight
    TestLogging.restore()
    new GatedFramework.GatedRunner(delegate.runner(args, remoteArgs, testClassLoader), testClassLoader, gate,
      afterSerial)
  }
}

object GatedFramework {

  /** Whether the spec of this name is of the serial group: a class, or an object's (`Name$`), that extends
    * [[SerialGroup]], loaded from the test class loader without being initialised. One that can't be loaded runs
    * alone too: when in doubt, the gate holds it apart.
    */
  def isSerial(name: String, loader: ClassLoader): Boolean = {
    val marker = Class.forName(classOf[SerialGroup].getName, false, loader)
    Try(Class.forName(name, false, loader)).orElse(Try(Class.forName(name + "$", false, loader)))
      .map(marker.isAssignableFrom).getOrElse(true)
  }

  /** What the gate does after each spec of the serial group, while that spec still holds it alone: the tests' logging
    * put back ([[TestLogging.restore]]), which an app on Play's own environment may have changed (a reset, or
    * production's `logback.xml` in `Mode.Prod`), before the specs after it run beside one another.
    */
  val AfterSerial: () => Unit = () => TestLogging.restore()

  final class GatedRunner(delegate: Runner, loader: ClassLoader, gate: () => SpecGate, afterSerial: () => Unit)
      extends Runner {
    override def tasks(taskDefs: Array[TaskDef]): Array[Task] = delegate.tasks(taskDefs).map(gated)
    override def done(): String = delegate.done()
    override def remoteArgs(): Array[String] = delegate.remoteArgs()
    override def args(): Array[String] = delegate.args()

    private def gated(task: Task): Task = new GatedTask(task)

    private final class GatedTask(task: Task) extends Task {
      override def tags(): Array[String] = task.tags()
      override def taskDef(): TaskDef = task.taskDef()
      override def execute(handler: EventHandler, loggers: Array[Logger]): Array[Task] = {
        val serial = isSerial(task.taskDef().fullyQualifiedName(), loader)
        gate().run(serial) {
          val tasks =
            try task.execute(handler, loggers)
            catch {
              case failed: Throwable =>
                // the spec's failure is the one reported, the after-serial step's beside it
                if (serial) Try(afterSerial()).failed.foreach(failed.addSuppressed)
                throw failed
            }
          if (serial) afterSerial()
          tasks
        }.map(gated)
      }
    }
  }
}

/** specs2's framework, each spec through the JVM's [[SpecGate]] ([[GatedFramework]]). */
final class GatedSpecs2Framework(gate: () => SpecGate, afterSerial: () => Unit)
    extends GatedFramework(new Specs2Framework, gate, afterSerial) {
  def this(gate: () => SpecGate) = this(gate, GatedFramework.AfterSerial)
  def this() = this(() => SpecGate.jvm)
}

/** munit's framework, each suite through the JVM's [[SpecGate]] ([[GatedFramework]]). sbt's forked runner runs a
  * framework's specs as a block, one framework after another, so the munit suites never run beside the specs2 ones;
  * among themselves they take the gate as the specs2 specs do.
  */
final class GatedMunitFramework(gate: () => SpecGate)
    extends GatedFramework(new MunitFramework, gate, GatedFramework.AfterSerial) {
  def this() = this(() => SpecGate.jvm)
}
