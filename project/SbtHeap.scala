package wlxjury.build

import java.lang.management.ManagementFactory

/** Gives back to the system the heap that a compile left committed in sbt's JVM, before the test
  * forks start (build.sbt, `Test / trimSbtHeap`; testing practices §8.5, plan §12).
  *
  * scalac runs in sbt's JVM: a cold `Test/compile` grows its committed heap toward the launcher's
  * `-Xmx` (3g), and G1 keeps it committed, unused, through the test run that follows. A full
  * collection gives it back, down to what the heap's free-ratio settings allow; at their defaults
  * (at most 70 % free) little of it. So the trim lowers them for its one collection and puts them
  * back: the heap then grows again as sbt needs it, as before. Both are manageable flags of
  * HotSpot, set here at run time, so the trim needs no launcher option and works the same from
  * the `sbt` script, the direct launcher and CI.
  *
  * Written for Scala 2.12 (sbt) and 3 alike.
  */
object SbtHeap {

  /** The free-ratio settings of the trim's collection: at most 20 % of the heap left free after it. */
  val TrimMinFreePercent = 10
  val TrimMaxFreePercent = 20

  /** What a trim did, in MB and milliseconds, for the build's log line. */
  final case class Trim(committedBefore: Long, committedAfter: Long, usedAfter: Long, millis: Long,
                        ratiosSet: Boolean) {
    def describe: String =
      s"sbt's heap after the compile: $committedBefore MB committed before a full GC, $committedAfter MB " +
        s"after it ($usedAfter MB in use), ${millis} ms" +
        (if (ratiosSet) "" else "; the heap's free ratios could not be set, so it shrank by the JVM's defaults")
  }

  /** One full collection with the free ratios lowered, then the ratios as they were. */
  def trim(): Trim = {
    val memory = ManagementFactory.getMemoryMXBean
    val before = memory.getHeapMemoryUsage.getCommitted
    val start = System.nanoTime
    val restore = lowerRatios()
    try System.gc()
    finally restore.foreach(_.apply())
    val after = memory.getHeapMemoryUsage
    Trim(mb(before), mb(after.getCommitted), mb(after.getUsed), (System.nanoTime - start) / 1000000,
      restore.isDefined)
  }

  private def mb(bytes: Long): Long = bytes / (1024 * 1024)

  /** Sets the ratios for the trim and returns what puts them back; None where the JVM refuses
    * (not HotSpot, or the flags not manageable). Min is set before Max going down and after it
    * going back, since the JVM refuses a Min above the Max.
    */
  private def lowerRatios(): Option[() => Unit] =
    try {
      val diagnostic = ManagementFactory.getPlatformMXBean(classOf[com.sun.management.HotSpotDiagnosticMXBean])
      val min = diagnostic.getVMOption("MinHeapFreeRatio").getValue
      val max = diagnostic.getVMOption("MaxHeapFreeRatio").getValue
      diagnostic.setVMOption("MinHeapFreeRatio", TrimMinFreePercent.toString)
      try diagnostic.setVMOption("MaxHeapFreeRatio", TrimMaxFreePercent.toString)
      catch { case e: Exception => diagnostic.setVMOption("MinHeapFreeRatio", min); throw e }
      Some { () =>
        diagnostic.setVMOption("MaxHeapFreeRatio", max)
        diagnostic.setVMOption("MinHeapFreeRatio", min)
      }
    } catch {
      case _: Exception | _: LinkageError => None
    }
}
