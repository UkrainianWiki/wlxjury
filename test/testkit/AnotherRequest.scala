package testkit

/** Another request's work while the caller holds a session, on purpose: a juror's vote, an admin's change or a read
  * of what committed, made from a job's step or a hook inside a transaction to stand for a concurrent request. Run on
  * a thread of its own, as production's would be, and waited for: its connection is a second one by design, which the
  * nesting guard (`HikariTestPool`, testing practices §2.4a) refuses on the caller's thread. What `body` throws is
  * thrown here; a body that waits on a lock the caller holds waits as that request would, until the lock timeout.
  */
object AnotherRequest {

  def apply[A](body: => A): A = {
    var result: Either[Throwable, A] = null
    val thread = new Thread(
      () =>
        result = try Right(body)
        catch { case e: Throwable => Left(e) },
      "another-request")
    thread.start()
    thread.join()
    result.fold(throw _, identity)
  }
}
