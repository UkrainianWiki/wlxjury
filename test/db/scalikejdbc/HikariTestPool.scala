package db.scalikejdbc

import com.zaxxer.hikari.{HikariConfig, HikariDataSource}
import scalikejdbc.{DataSourceCloser, DataSourceConnectionPool}

import java.lang.reflect.{InvocationHandler, InvocationTargetException, Method, Proxy}
import java.sql.Connection
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

/** A HikariCP pool as ScalikeJDBC's pool, for the tests and tools that register their own pool
  * (SharedTestDb, the Gatling setups, WritePathStress): production's pool is Play's HikariCP
  * pool (db.default.hikaricp in conf/application.conf, ConnectionPoolConfigSpec), so the tests
  * run on the same one. ScalikeJDBC's own default pool (commons-dbcp2) is not on the classpath.
  *
  * The settings follow Play's (play-jdbc's reference.conf, db.default.hikaricp): autoCommit on,
  * a connection timeout of 30 seconds, idle timeout 10 minutes, max lifetime 30 minutes, and
  * no failure at start if the database is not up yet (initializationFailTimeout -1). The sizes
  * are each caller's; production's are 10 idle and 30 at most.
  *
  * Unlike a plain DataSourceConnectionPool, it closes its HikariDataSource on `close`
  * (ConnectionPool.closeAll, or ScalikeJDBC replacing it as the default pool) and reports its
  * active and idle connections, which ScalikeJDBC waits on before it closes a replaced pool.
  *
  * The nesting guard, with `refuseNested` (the specs' pools: SharedTestDb's and those a spec
  * registers for its examples): it refuses a borrow from a thread inside a session of the runner
  * ([[OpenSessions]]: `PoolTxRunner`'s transactions, reads and auto-commit sessions, and the
  * examples' own transactions of `AutoRollbackDb` and `dbTest`), a second connection where a request
  * would hold two of the pool's ([[NestedBorrows]]; testing practices §2.4a). Production's pool
  * (Play's) doesn't check, nor do the Gatling setups' and `WritePathStress`'s pools, which measure
  * what production does (performance practices §1).
  *
  * With `refuseNested`, each borrowed connection is also counted for its thread until it is closed
  * ([[HikariTestPool.heldOnThread]]): `testkit.ScopedAppDbSpec` refuses an example's call of the app while its thread holds one
  * (its request would borrow a second on the app's threads, testing practices §2.4a), and [[PoolPeak]] counts the
  * holders by thread.
  */
final class HikariTestPool private (val hikari: HikariDataSource, refuseNested: Boolean)
    extends DataSourceConnectionPool(hikari, closer = new DataSourceCloser { def close(): Unit = hikari.close() }) {

  private def mx = Option(hikari.getHikariPoolMXBean)

  override def borrow(): Connection = {
    if (refuseNested && OpenSessions.isOpen) throw NestedBorrows.refusal()
    if (refuseNested) {
      val start = System.nanoTime()
      val conn = super.borrow()
      PoolPeak.waited(System.nanoTime() - start)
      HikariTestPool.counted(conn)
    } else super.borrow()
  }

  override def numActive: Int = mx.fold(0)(_.getActiveConnections)
  override def numIdle: Int = mx.fold(0)(_.getIdleConnections)
  override def maxActive: Int = hikari.getMaximumPoolSize
  override def maxIdle: Int = hikari.getMaximumPoolSize
  override def toString: String = s"HikariTestPool(${hikari.getPoolName}, max ${hikari.getMaximumPoolSize})"
}

object HikariTestPool {

  /** The connections of the specs' pools (`refuseNested`) each thread holds: borrowed, not yet closed. */
  private val held: ThreadLocal[AtomicInteger] = ThreadLocal.withInitial(() => new AtomicInteger)

  /** The connections of the specs' pools (`refuseNested`) the current thread holds: borrowed and not yet closed (the
    * statements of an auto session each borrow and close one; a transaction or a read holds one to its end).
    */
  def heldOnThread: Int = held.get().get()

  /** `conn`, counted for the current thread until its first `close` ([[heldOnThread]], [[PoolPeak]]): a proxy of
    * `java.sql.Connection` that passes every other call on. Its `equals` and `hashCode` are its own identity's.
    */
  private def counted(conn: Connection): Connection = {
    val count = held.get()
    val thread = Thread.currentThread()
    count.incrementAndGet()
    val token = PoolPeak.borrowed(thread)
    val closed = new AtomicBoolean(false)
    val handler = new InvocationHandler {
      def invoke(proxy: AnyRef, method: Method, args: Array[AnyRef]): AnyRef = method.getName match {
        case "equals" if method.getParameterCount == 1   => Boolean.box(proxy eq args(0))
        case "hashCode" if method.getParameterCount == 0 => Int.box(System.identityHashCode(proxy))
        case name                                        =>
          if (name == "close" && method.getParameterCount == 0 && closed.compareAndSet(false, true)) {
            count.decrementAndGet()
            PoolPeak.returned(thread, token)
          }
          try method.invoke(conn, (if (args == null) Array.empty[AnyRef] else args): _*)
          catch { case e: InvocationTargetException => throw e.getCause }
      }
    }
    Proxy.newProxyInstance(classOf[Connection].getClassLoader, Array(classOf[Connection]), handler)
      .asInstanceOf[Connection]
  }

  /** Production's isolation (db.default.hikaricp.transactionIsolation). */
  val ReadCommitted = "TRANSACTION_READ_COMMITTED"

  /** @param isolation    a `java.sql.Connection` TRANSACTION_* name, or None for the server's
    *                     default (WritePathStress sets it per variant with SET GLOBAL)
    * @param refuseNested the nesting guard on (the specs' pools; off for the benchmarks' and tools')
    */
  def apply(url: String, user: String, password: String, name: String,
      minimumIdle: Int, maximumPoolSize: Int,
      isolation: Option[String] = Some(ReadCommitted), refuseNested: Boolean = false): HikariTestPool = {
    val c = new HikariConfig()
    c.setJdbcUrl(url)
    c.setUsername(user)
    c.setPassword(password)
    c.setPoolName(name)
    c.setMinimumIdle(minimumIdle)
    c.setMaximumPoolSize(maximumPoolSize)
    c.setAutoCommit(true)
    c.setConnectionTimeout(30000L)
    c.setIdleTimeout(600000L)
    c.setMaxLifetime(1800000L)
    c.setInitializationFailTimeout(-1L)
    isolation.foreach(c.setTransactionIsolation)
    new HikariTestPool(new HikariDataSource(c), refuseNested)
  }
}
