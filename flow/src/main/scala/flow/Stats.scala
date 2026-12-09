package flow

import scala.collection.mutable

/** A model in numbers. `controls` and `links` count the round menu once, not once per page; `originLinks`: the
  * controls that must carry the way back; `busiest`: the most controls an admin sees on one page at once;
  * `clicks`: for each of [[Stats.tasks]], the fewest clicks from the admin's first page to its button.
  */
final case class Stats(
    pages: Int,
    views: Int,
    controls: Int,
    links: Int,
    buttons: Int,
    actions: Int,
    originPages: Int,
    originLinks: Int,
    busiest: Int,
    busiestPage: String,
    findings: Int,
    accepted: Int,
    clicks: Seq[(String, Option[Int])]
)

object Stats {

  /** A task, the round's phase, and the id of the button that does it: the same id in every model. */
  val tasks: Seq[(String, Phase, String)] = Seq(
    ("Distribute a round to its jurors", Phase.Ready, "round-jurors-form"),
    ("Change a running round's settings", Phase.Open, "round-form-save"),
    ("Pause or resume a juror", Phase.Open, "round-juror-pause"),
    ("Add a juror", Phase.Open, "round-juror-add-form"),
    ("Reassign a juror's files", Phase.Open, "round-juror-reassign-form"),
    ("Change the jurors per file", Phase.Open, "round-quorum-form"),
    ("Change the source or filters", Phase.Open, "round-source-apply-submit"),
    ("Disqualify files", Phase.Open, "coi-disqualify")
  )

  /** The numbers of `model` as written, with the findings of its rules (the accepted ones among them). */
  def of(model: FlowModel, texts: Texts, findings: Seq[Finding]): Stats = {
    val m    = model.resolved
    val real = m.pages.filterNot(_.external)
    val own  = real.flatMap(_.controls).filterNot(_.shown.fromMenu)
    // the round menu's links and its buttons are on each of its pages: counted once (a link only where some page of the
    // menu has it: not one to the only page that shows the menu)
    val menuLinks   = model.menu.fold(0)(_.linked.size)
    val menuButtons = model.menu.toSeq.flatMap(_.buttons)
    val buttons     = own.collect { case b: Button => b } ++ menuButtons
    def seen(c: Control, phase: Phase) = c.shown.viewers.exists(_(Viewer.Admin)) && c.shown.phases.exists(_(phase))
    val shown = real.map(p => Phase.all.map(phase => p.controls.filter(seen(_, phase)).map(_.id).distinct.size).max)
    val busiest = real(shown.indexOf(shown.max))
    Stats(
      pages = real.map(p => p.partOf.getOrElse(p.id.id)).distinct.size,
      views = real.size,
      controls = own.size + menuLinks + menuButtons.size,
      links = own.count(_.isInstanceOf[Link]) + menuLinks,
      buttons = buttons.size,
      actions = buttons.map(_.action).distinct.size,
      originPages = real.count(_.backsToOrigin),
      originLinks = own.count {
        case l: Link   => namesAnOrigin(l.carries)
        case b: Button => namesAnOrigin(b.carries)
        case s: Stay   => namesAnOrigin(s.carries)
        case _: Back   => false
      },
      busiest = shown.max,
      busiestPage = busiest.title.getOrElse(texts(busiest.name)),
      findings = findings.count(_.accepted.isEmpty),
      accepted = findings.count(_.accepted.isDefined),
      clicks = tasks.map { case (task, phase, button) => task -> clicks(m, phase, button) }
    )
  }

  private def namesAnOrigin(c: Carries): Boolean = c == Carries.OriginAndFilter || c == Carries.PassAndFilter

  /** The fewest clicks for an admin from their first page to the button, the button's included; a button or a link
    * with `after` needs one more click on its page first (a menu opened). None if no path leads to it in that phase.
    */
  private def clicks(resolved: FlowModel, phase: Phase, button: String): Option[Int] = {
    val viewer = Viewer.Admin
    val byId   = resolved.pages.map(p => p.id -> p).toMap
    var best   = Option.empty[Int]
    resolved.entry.get(viewer).foreach { start =>
      val seen = mutable.LinkedHashMap(start -> 0)
      val todo = mutable.Queue(start)
      while (todo.nonEmpty) {
        val id = todo.dequeue()
        for (c <- byId(id).controls if c.shown.viewers.exists(_(viewer)) && c.shown.phases.exists(_(phase))) {
          val (after, target) = c match {
            case l: Link   => (l.after.isDefined, Some(l.to))
            case b: Button => (b.after.isDefined, Some(b.done).collect { case Landing.On(page) => page })
            case _         => (false, None)
          }
          val cost = seen(id) + 1 + (if (after) 1 else 0)
          if (c.isInstanceOf[Button] && c.id == button) best = Some(best.fold(cost)(math.min(_, cost)))
          // a page reached again in fewer clicks is walked again from there: a link after a menu's button costs two
          target.foreach { t =>
            val page = byId(t)
            if (seen.get(t).forall(cost < _) && (page.external || (page.viewers(viewer) && page.phases(phase)))) {
              seen(t) = cost
              todo.enqueue(t)
            }
          }
        }
      }
    }
    best
  }

  /** The models side by side, as a markdown table. */
  def table(models: Seq[(FlowModel, Stats)]): String = {
    val stats = models.map(_._2)
    def row(title: String, cells: Seq[String]) = s"| $title | " + cells.mkString(" | ") + " |"
    val counts = Seq[(String, Stats => String)](
      "Pages"                                            -> (_.pages.toString),
      "Views (a page's tabs counted each)"               -> (_.views.toString),
      "Controls (a round menu's counted once)"           -> (_.controls.toString),
      "of them links"                                    -> (_.links.toString),
      "of them buttons"                                  -> (_.buttons.toString),
      "Different actions behind the buttons"             -> (_.actions.toString),
      "Pages with a Back to the page that opened them"   -> (_.originPages.toString),
      "Links that must carry the way back"               -> (_.originLinks.toString),
      "Most controls an admin sees on one page"          -> (s => s"${s.busiest} (${s.busiestPage})"),
      "Findings"                                         -> (_.findings.toString),
      "Findings accepted with a reason"                  -> (_.accepted.toString)
    )
    val head = Seq("| | " + models.map(_._1.title).mkString(" | ") + " |", "|---|" + "---|" * models.size)
    val body = counts.map { case (title, cell) => row(title, stats.map(cell)) }
    val clicks = row("**Clicks from Rounds to the button, with it**", stats.map(_ => "")) +:
      tasks.map { case (task, _, _) => row(task, stats.map(_.clicks.toMap.apply(task).fold("–")(_.toString))) }
    (head ++ body ++ clicks).mkString("\n")
  }
}
