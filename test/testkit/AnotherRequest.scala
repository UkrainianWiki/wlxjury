package testkit

/** Another request's work while the caller holds a session, on purpose: a juror's vote, an admin's change or a read
  * of what committed, made from a job's step or a hook inside a transaction to stand for a concurrent request. Run on
  * a thread of its own, as production's would be, and waited for: its connection is a second one by design, which the
  * nesting guard (`HikariTestPool`, testing practices §2.4a) refuses on the caller's thread. What `body` throws is
  * thrown here; a body that waits on a lock the caller holds waits as that request would, until the lock timeout
  * (testing practices §2.3: 10 s for rows, 60 s for metadata). One still running after [[TimeoutMillis]] (waiting on a
  * monitor or a latch the caller holds, which no lock timeout ends) fails the caller instead of hanging the fork; its
  * thread is a daemon, left behind.
  */
object AnotherRequest {

  /** Past the test server's lock timeouts. */
  val TimeoutMillis: Long = 90000L

  def apply[A](body: => A): A = {
    @volatile var result: Either[Throwable, A] = null
    val thread = new Thread(
      () =>
        result = try Right(body)
        catch { case e: Throwable => Left(e) },
      "another-request")
    thread.setDaemon(true)
    thread.start()
    thread.join(TimeoutMillis)
    if (thread.isAlive)
      throw new IllegalStateException(
        s"another request still running after $TimeoutMillis ms: it waits on something its caller holds")
    result.fold(throw _, identity)
  }
}
