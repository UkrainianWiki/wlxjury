package testkit

import db.scalikejdbc.{SharedTestDb, SpikeTrial}
import org.specs2.execute.{AsResult, Result}
import org.specs2.specification.{Around, Context}
import org.specs2.specification.core.Env
import org.specs2.specification.create.{ContextualFragmentFactory, FragmentFactory, FragmentsFactory}

import java.util.concurrent.Semaphore

/** The spike's barrier cleanup (local patch; `-Dwlxjury.trial.cleanup=barrier`): each example's cleanup waits until
  * no example of another spec runs and holds new ones back while it runs, so specs in flight keep the cleanup before
  * each example. Mixed in before `BeforeEach`, so its context is the outermost: around the spec's own `before`.
  */
trait SpikeBarrierEach extends FragmentsFactory {
  private val barrier: Env => Context = _ =>
    new Around {
      def around[T: AsResult](t: => T): Result = {
        SpikeBarrierEach.cleanThenEnter()
        try AsResult(t)
        finally SpikeBarrierEach.leave()
      }
    }

  override protected def fragmentFactory: FragmentFactory =
    if (SpikeTrial.barrier) new ContextualFragmentFactory(super.fragmentFactory, barrier) else super.fragmentFactory
}

object SpikeBarrierEach {
  private val All = 1 << 20
  private val permits = new Semaphore(All, true)

  def cleanThenEnter(): Unit = {
    permits.acquire(All)
    try SharedTestDb.truncateAll()
    finally permits.release(All)
    permits.acquire(1)
  }

  def leave(): Unit = permits.release(1)
}
