package testkit

import ch.qos.logback.classic.LoggerContext
import org.slf4j.LoggerFactory
import org.specs2.execute.Skipped
import org.specs2.mutable.Specification
import sbt.testing.{
  Event,
  EventHandler,
  Fingerprint,
  Logger,
  Runner,
  Selector,
  Status,
  SubclassFingerprint,
  SuiteSelector,
  Task,
  TaskDef
}
import testkit.SpecGateProbes.Ran

import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, CyclicBarrier, TimeUnit}
import scala.jdk.CollectionConverters._
import scala.util.{Try, Using}

/** The specs in flight and the serial group's gate ([[SpecGate]], testing practices §2.7): the gate's own rules, then
  * specs run through specs2's runner and [[GatedSpecs2Framework]] in flight at once, on threads of this spec's own
  * and through a gate of its own (the JVM's holds this spec).
  */
class SpecGateSpec extends Specification with SerialGroup {
  sequential

  override protected def serialReason: String = "runs probe specs at once on threads of its own"

  private val Timeout = 30L

  /** Runs each body on a thread of its own, all started together; their errors, if any. */
  private def together(bodies: (() => Unit)*): Seq[Throwable] = {
    val start = new CyclicBarrier(bodies.size)
    val errors = new ConcurrentLinkedQueue[Throwable]
    val threads = bodies.map { body =>
      val t = new Thread((() =>
            try { start.await(Timeout, TimeUnit.SECONDS); body() }
            catch { case e: Throwable => errors.add(e) }): Runnable)
      t.setDaemon(true)
      t.start()
      t
    }
    threads.foreach(_.join(TimeUnit.SECONDS.toMillis(Timeout)))
    if (threads.exists(_.isAlive)) errors.add(new AssertionError("a thread still runs: a deadlock at the gate"))
    errors.asScala.toSeq
  }

  private def awaited(latch: CountDownLatch): Unit =
    if (!latch.await(Timeout, TimeUnit.SECONDS)) throw new AssertionError("timed out")

  /** Waits until `gate` has `n` waiting, so that what comes next comes after them. */
  private def waitingAt(gate: SpecGate, n: Int): Unit = {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(Timeout)
    while (gate.waiting < n) {
      if (System.nanoTime() > deadline) throw new AssertionError(s"never $n waiting at the gate")
      Thread.sleep(5)
    }
  }

  "the gate" should {

    "let specs outside the serial group run beside one another" in {
      val gate = new SpecGate(4)
      val both = new CountDownLatch(2)
      val inside = () => gate.run(serial = false) { both.countDown(); awaited(both) }
      together(inside, inside) must beEmpty
    }

    "hold a serial spec until the specs in flight end" in {
      val gate = new SpecGate(4)
      val order = new ConcurrentLinkedQueue[String]
      val sharedIn = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val errors = together(
        () =>
          gate.run(serial = false) {
            order.add("shared in"); sharedIn.countDown(); awaited(release); order.add("shared out")
          },
        () => { awaited(sharedIn); gate.run(serial = true)(order.add("serial")) },
        () => { awaited(sharedIn); waitingAt(gate, 1); release.countDown() }
      )
      (errors must beEmpty) and (order.asScala.toSeq must_== Seq("shared in", "shared out", "serial"))
    }

    "hold the other specs while a serial spec runs" in {
      val gate = new SpecGate(4)
      val order = new ConcurrentLinkedQueue[String]
      val serialIn = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val errors = together(
        () =>
          gate.run(serial = true) {
            order.add("serial in"); serialIn.countDown(); awaited(release); order.add("serial out")
          },
        () => { awaited(serialIn); gate.run(serial = false)(order.add("shared")) },
        () => { awaited(serialIn); waitingAt(gate, 1); release.countDown() }
      )
      (errors must beEmpty) and (order.asScala.toSeq must_== Seq("serial in", "serial out", "shared"))
    }

    "be fair: a spec that comes after a waiting serial spec goes in after it" in {
      val gate = new SpecGate(4)
      val order = new ConcurrentLinkedQueue[String]
      val firstIn = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val errors = together(
        () => gate.run(serial = false) { firstIn.countDown(); awaited(release) },
        () => { awaited(firstIn); gate.run(serial = true)(order.add("serial")) },
        () => {
          awaited(firstIn)
          waitingAt(gate, 1) // the serial spec waits for the first one
          val late = new Thread((() => gate.run(serial = false)(order.add("late"))): Runnable)
          late.start()
          waitingAt(gate, 2) // and the late one behind it, though the gate is only shared now
          release.countDown()
          late.join(TimeUnit.SECONDS.toMillis(Timeout))
        }
      )
      (errors must beEmpty) and (order.asScala.toSeq must_== Seq("serial", "late"))
    }

    "not deadlock when a serial spec waits behind several in flight, and they end" in {
      val gate = new SpecGate(2)
      val bothIn = new CountDownLatch(2)
      val ran = new AtomicInteger
      val shared = () => gate.run(serial = false) { bothIn.countDown(); awaited(bothIn); Thread.sleep(50) }
      val errors = together(shared, shared, () => { awaited(bothIn); gate.run(serial = true)(ran.incrementAndGet()) })
      (errors must beEmpty) and (ran.get must_== 1) and (gate.waiting must_== 0)
    }

    "run no more specs at once than it has slots" in {
      val gate = new SpecGate(2)
      val now = new AtomicInteger
      val most = new AtomicInteger
      val spec = () =>
        gate.run(serial = false) {
          most.accumulateAndGet(now.incrementAndGet(), math.max)
          Thread.sleep(100)
          val _ = now.decrementAndGet()
        }
      (together(spec, spec, spec, spec) must beEmpty) and (most.get must_== 2)
    }

    "be uncontended one spec at a time, and give the gate back after a failure" in {
      val gate = new SpecGate(1)
      val failed = Try(gate.run(serial = true)(throw new IllegalStateException("the spec failed")))
      (failed.isFailure must beTrue) and (gate.heldAlone must beFalse) and (gate.waiting must_== 0) and
        (gate.run(serial = false)(gate.heldShared) must_== 1)
    }
  }

  /** Runs the probes through specs2's runner and the gated framework at once, each on a thread of its own, with a
    * gate of `inFlight` slots; their examples' runs, and each probe's failures.
    */
  private def runProbes(inFlight: Int, probes: Class[_]*): (Seq[Ran], Seq[String]) =
    runProbesWith(new GatedSpecs2Framework(_), inFlight, probes: _*)

  /** [[runProbes]] through the framework `frameworkOf` makes for the probes' gate. */
  private def runProbesWith(frameworkOf: (() => SpecGate) => GatedSpecs2Framework, inFlight: Int, probes: Class[_]*)
      : (Seq[Ran], Seq[String]) = {
    SpecGateProbes.forget()
    val gate = new SpecGate(inFlight)
    val framework = frameworkOf(() => gate)
    val fingerprint = framework.fingerprints().collectFirst {
      case f: SubclassFingerprint if !f.isModule => f
    }.getOrElse(throw new AssertionError("specs2 has no fingerprint for a class"))
    val loader = this.getClass.getClassLoader
    val runner = framework.runner(Array(), Array(), loader)
    val tasks = runner.tasks(
      probes.map(p => new TaskDef(p.getName, fingerprint, true, Array[Selector](new SuiteSelector))).toArray)
    val failures = new ConcurrentLinkedQueue[String]
    val handler: EventHandler = (e: Event) =>
      if (e.status() != Status.Success) failures.add(s"${e.fullyQualifiedName()}: ${e.status()}")
    val quiet = new Logger {
      def ansiCodesSupported(): Boolean = false
      def error(msg: String): Unit = ()
      def warn(msg: String): Unit = ()
      def info(msg: String): Unit = ()
      def debug(msg: String): Unit = ()
      def trace(t: Throwable): Unit = ()
    }
    val errors = together(tasks.toSeq.map(task => () => { val _ = task.execute(handler, Array(quiet)) }): _*)
    runner.done()
    (SpecGateProbes.runs, failures.asScala.toSeq ++ errors.map(_.toString))
  }

  /** A fingerprint for a task def that no framework reads (a runner of the spec's own). */
  private val AnyFingerprint: Fingerprint = new SubclassFingerprint {
    def isModule: Boolean = false
    def superclassName(): String = classOf[Specification].getName
    def requireNoArgConstructor(): Boolean = true
  }

  private def overlapping(runs: Seq[Ran]): Seq[(String, String)] =
    runs.combinations(2).collect { case Seq(a, b) if a.overlaps(b) => (a.spec, b.spec) }.toSeq

  "specs run through the gated framework at once" should {
    import SpecGateProbes._

    "overlap when neither is of the serial group (the probes do run at once)" in {
      val (runs, failures) = runProbes(4, classOf[OnBase], classOf[OnBaseToo])
      (failures must beEmpty) and (runs.map(_.spec).sorted must_== Seq("OnBase", "OnBaseToo")) and
        (overlapping(runs) must not(beEmpty))
    }

    "never overlap when both are of the serial group" in {
      val (runs, failures) = runProbes(4, classOf[SerialOne], classOf[SerialTwo])
      (failures must beEmpty) and (runs.size must_== 2) and (overlapping(runs) must beEmpty)
    }

    "never overlap a serial spec with a spec on a base" in {
      val (runs, failures) = runProbes(4, classOf[SerialOne], classOf[OnBase], classOf[OnBaseToo])
      val withSerial = overlapping(runs).filter { case (a, b) => a == "SerialOne" || b == "SerialOne" }
      (failures must beEmpty) and (runs.size must_== 3) and (withSerial must beEmpty)
    }
  }

  "after a spec of the serial group, the gated framework" should {
    import SpecGateProbes._

    "do its after-serial step once for each serial spec, while the spec still holds the gate alone" in {
      val alone = new ConcurrentLinkedQueue[Boolean]
      val (runs, failures) = runProbesWith(g => new GatedSpecs2Framework(g, () => { val _ = alone.add(g().heldAlone) }),
        4, classOf[SerialOne], classOf[OnBase], classOf[OnBaseToo])
      (failures must beEmpty) and (runs.size must_== 3) and (alone.asScala.toSeq must_== Seq(true))
    }

    "put the tests' logging back after one that moved logback to production's config (Mode.Prod)" in {
      val (_, failures) =
        try runProbes(1, classOf[ProdLogging])
        finally prodHome.foreach { home =>
            // the after-serial step's reset has closed the file appender by then
            Using.resource(Files.walk(home))(_.iterator().asScala.toSeq.reverse.foreach(p => Files.deleteIfExists(p)))
          }
      // the probe saw production's logback (its file appender); after it, the tests' (the console only, the mark set)
      (failures must beEmpty) and (appendersInProd must contain("ASYNCFILE")) and
        (TestLogging.rootAppenders === Seq("ASYNCSTDOUT")) and (TestLogging.configured must beTrue)
    }

    "report the spec's failure, the after-serial step's beside it, when both fail" in {
      val spec = new IllegalStateException("the spec")
      val step = new IllegalStateException("the after-serial step")
      val failing: Task = new Task {
        def tags(): Array[String] = Array()
        def taskDef(): TaskDef = new TaskDef(classOf[SerialOne].getName, AnyFingerprint, true, Array(new SuiteSelector))
        def execute(handler: EventHandler, loggers: Array[Logger]): Array[Task] = throw spec
      }
      val delegate: Runner = new Runner {
        def tasks(taskDefs: Array[TaskDef]): Array[Task] = Array(failing)
        def done(): String = ""
        def remoteArgs(): Array[String] = Array()
        def args(): Array[String] = Array()
      }
      val gate = new SpecGate(1)
      val runner = new GatedFramework.GatedRunner(delegate, this.getClass.getClassLoader, () => gate, () => throw step)
      val thrown = Try(runner.tasks(Array(failing.taskDef())).head.execute((_: Event) => (), Array())).failed.toOption
      (thrown must beSome(beTheSameAs[Throwable](spec))) and (spec.getSuppressed.toSeq must_== Seq(step)) and
        (gate.heldAlone must beFalse)
    }
  }

  "the gated framework's runner" should {
    "put the tests' logging in place when it is made, before any spec runs" in {
      // logback as a reset leaves it (no appender, the mark gone), then a runner made (no spec run, no after-serial)
      LoggerFactory.getILoggerFactory.asInstanceOf[LoggerContext].reset()
      val before = (TestLogging.configured, TestLogging.rootAppenders)
      val runner =
        new GatedSpecs2Framework(() => new SpecGate(1), () => ()).runner(Array(), Array(), getClass.getClassLoader)
      runner.done()
      (before must_== ((false, Nil))) and (TestLogging.configured must beTrue) and
        (TestLogging.rootAppenders must_== Seq("ASYNCSTDOUT"))
    }
  }

  "the framework" should {
    "run this spec, of the serial group, through the JVM's gate, alone (the build's frameworks)" in {
      // Only sbt's forked runner (sbt.ForkMain) takes the build's frameworks; another runner (IntelliJ's) runs the
      // spec through specs2's own, so the gate isn't held there and the example is skipped.
      val bySbt = Thread.getAllStackTraces.values.asScala.exists(_.exists(_.getClassName.startsWith("sbt.ForkMain")))
      if (!bySbt) Skipped("not run by sbt's forked runner, which alone takes the build's frameworks")
      else ((SpecGate.jvm.heldAlone must beTrue) and (SpecGate.jvm.inFlight must_== SpecGate.specsInFlight)).toResult
    }

    "tell a spec of the serial group by its class, without initialising it" in {
      import SpecGateProbes._
      val loader = this.getClass.getClassLoader
      (Seq(classOf[SerialOne], classOf[OnBase]).map(c => GatedFramework.isSerial(c.getName, loader)) must_==
        Seq(true, false)) and
        (GatedFramework.isSerial("testkit.NoSuchSpec", loader) must beTrue) and
        (GatedFramework.isSerial(classOf[SerialGroupSpec].getName, loader) must beFalse) and
        (GatedFramework.isSerial(classOf[SpecGateSpec].getName, loader) must beTrue)
    }
  }
}
