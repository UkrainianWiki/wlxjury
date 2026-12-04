package flow

/** A round's state as the round pages see it: what they offer depends on it. The six the pilot modelled
  * (docs/plans/2026-12-04-flow-model.md §3.1); the states it left out come with the function that gives a round
  * its phase (docs/plans/2026-12-04-round-pages-d.md §6, step 1).
  */
sealed abstract class Phase(val id: String, val says: String)

object Phase {
  case object Matching   extends Phase("matching", "being set up, step 2: its files are being found")
  case object NoFiles    extends Phase("nofiles", "being set up, step 2: no file matched")
  case object Unfinished extends Phase("unfinished", "being set up, step 2: a re-apply failed or was cancelled")
  case object Ready      extends Phase("ready", "being set up, step 3: files found, jurors next")
  case object Open       extends Phase("open", "given out, open to jurors")
  case object Stopped    extends Phase("stopped", "given out, stopped")

  /** In a round's order. */
  val all: Seq[Phase] = Seq(Matching, NoFiles, Unfinished, Ready, Open, Stopped)

  /** Being set up: saved, not yet given out to its jurors. */
  val setup: Set[Phase] = Set(Matching, NoFiles, Unfinished, Ready)

  /** Given out to its jurors. (`given` alone is a word Scala 3 reserves.) */
  val givenOut: Set[Phase] = Set(Open, Stopped)

  def byId(id: String): Option[Phase] = all.find(_.id == id)
}

/** Who looks at a round's page. */
sealed abstract class Viewer(val id: String, val says: String)

object Viewer {
  case object Admin     extends Viewer("admin", "an admin of the round's contest (root the same)")
  case object Organizer extends Viewer("organizer", "an organizer: sees the organisation info, changes nothing")

  val all: Seq[Viewer] = Seq(Admin, Organizer)

  def byId(id: String): Option[Viewer] = all.find(_.id == id)
}
