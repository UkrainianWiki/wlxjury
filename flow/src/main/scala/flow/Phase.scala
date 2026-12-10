package flow

/** A round's state as the round pages see it: what they offer depends on it. The first six are the pilot's
  * (docs/plans/2026-12-04-flow-model.md §3.1); the others are the states it left out
  * (docs/plans/2026-12-04-round-actions-core.md): a creation that goes on or went wrong, and a round a job holds.
  * An `id` has word characters only: the rules join phases by them.
  */
sealed abstract class Phase(val id: String, val says: String)

object Phase {
  case object Matching   extends Phase("matching", "being set up, step 2: its files are being found")
  case object NoFiles    extends Phase("nofiles", "being set up, step 2: no file matched")
  case object Unfinished extends Phase("unfinished", "being set up, step 2: a re-apply failed or was cancelled")
  case object Ready      extends Phase("ready", "being set up, step 3: files found, jurors next")
  case object Distributing
      extends Phase("distributing", "being created: a job gives it out and opens it when it ends")
  case object CreationFailed extends Phase("creation_failed", "being created: its last job failed")
  case object CreationCancelled extends Phase("creation_cancelled", "being created: its creation was cancelled")
  case object CreationIncomplete
      extends Phase("creation_incomplete", "being created: no job runs, none failed or was cancelled")
  case object Open    extends Phase("open", "given out, open to jurors")
  case object Stopped extends Phase("stopped", "given out, stopped")
  case object HeldOpen
      extends Phase("held_open", "given out, held by a job of its own: it opens again when the job ends")
  case object HeldStopped
      extends Phase("held_stopped", "given out, held by a job of its own: it stays stopped when the job ends")
  case object FrozenForOther
      extends Phase("frozen_for_other", "given out, frozen while a job of another round reads it: a next round being created")
  case object LeftFrozen extends Phase("left_frozen", "given out, left frozen with no job holding it")

  /** In the order a round passes them; the pilot's six keep their order among them. */
  val all: Seq[Phase] = Seq(Matching, NoFiles, Unfinished, Ready, Distributing, CreationFailed, CreationCancelled,
    CreationIncomplete, Open, Stopped, HeldOpen, HeldStopped, FrozenForOther, LeftFrozen)

  /** The six the pilot modelled: a page is open in these unless it says otherwise. */
  val pilot: Set[Phase] = Set(Matching, NoFiles, Unfinished, Ready, Open, Stopped)

  /** Being set up: saved, not yet given out to its jurors. */
  val setup: Set[Phase] = Set(Matching, NoFiles, Unfinished, Ready)

  /** Being created outside the setup's steps: given out by a job, or its creation failed, cancelled or unfinished. */
  val creating: Set[Phase] = Set(Distributing, CreationFailed, CreationCancelled, CreationIncomplete)

  /** Given out to its jurors, and nothing holds it. (`given` alone is a word Scala 3 reserves.) */
  val givenOut: Set[Phase] = Set(Open, Stopped)

  /** Given out, and frozen: by a job of its own, by a job of another round, or left so. */
  val held: Set[Phase] = Set(HeldOpen, HeldStopped, FrozenForOther, LeftFrozen)

  def byId(id: String): Option[Phase] = all.find(_.id == id)
}

/** Who looks at a round's page, by their role in its contest. Whether one of them judges the round while it is open
  * is no fact of the model: the actions are the same for one who does and one who does not (the maintainer's decision
  * of 2026-12-10); that such a viewer sees only their own votes there is the pages' rule
  * (`GalleryService.othersVotesVisible`), not an action's.
  */
sealed abstract class Viewer(val id: String, val says: String)

object Viewer {
  case object Admin extends Viewer("admin", "an admin of the round's contest")
  case object Root  extends Viewer("root", "root")
  case object Organizer extends Viewer("organizer", "an organizer: sees the organisation info, changes nothing")
  case object Juror     extends Viewer("juror", "a juror of the round")

  val all: Seq[Viewer] = Seq(Admin, Root, Organizer, Juror)

  /** The two the pilot modelled: a model lists its links for these unless it says otherwise. */
  val pilot: Set[Viewer] = Set(Admin, Organizer)

  def byId(id: String): Option[Viewer] = all.find(_.id == id)
}
