package services.jobs

/** `job.status`. */
object JobStatus {
  val Queued = "queued"
  val Running = "running"
  val Failed = "failed"
  val Done = "done"
  val Cancelled = "cancelled"

  /** The statuses in which a job holds its subject (the unique active_dedupe_key). */
  val active: Set[String] = Set(Queued, Running)
}
