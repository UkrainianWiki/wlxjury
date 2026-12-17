package flow

import scala.collection.mutable

/** What a rule found: its page, its words, and the reason if the model accepts it. */
final case class Finding(rule: String, page: String, text: String, accepted: Option[String] = None) {

  /** Rule, page, the accepted reason or `-`, text, joined by tabs: one finding per line of the expected files. */
  def line: String = Seq(rule, page, accepted.getOrElse("-"), text).mkString("\t")
}

/** The rules a model of the round pages keeps (docs/plans/2026-12-04-flow-model.md §3.2), checked on the model
  * alone. Each is one of the project's decisions about the round pages, or what the earlier findings imply. O1 and
  * O2 hold a model's buttons to `RoundActions`, for every viewer and phase ("offered means allowed", UI-path plan
  * §3 a).
  */
object Rules {

  val titles: Seq[(String, String)] = Seq(
    "N1" -> "One name per page: a link says its page's name",
    "N2" -> "\"Back to …\" says the page's name",
    "N3" -> "One label, one thing: the same words never name a link and a button, or two pages",
    "T1" -> "Same tab: only reference pages open in a new one",
    "F1" -> "The Rounds page's filter is kept between pages that take it",
    "B1" -> "Back and Cancel return to the page the user came from",
    "B2" -> "A page with no Back has a link to every page that opens it",
    "D1" -> "One link per target on a page",
    "A1" -> "Offered means available: a link opens a page that has something to offer in that state",
    "R1" -> "Every page is reachable, and none is a dead end",
    "S1" -> "A round being set up: every page offers its next step",
    "P1" -> "Every form says where it lands",
    "O1" -> "A button is shown only where its action would be done",
    "O2" -> "An action has its button wherever it would be done"
  )

  /** The findings on `model` as it is written: it is resolved here. A button always says where it lands (its
    * type has both landings), so P1 holds for every model and has no check.
    */
  def check(model: FlowModel, texts: Texts): Seq[Finding] = new Check(model.resolved, texts).all

  /** A control on its page. */
  private final case class On(page: Page, control: Control) {
    def viewers: Set[Viewer] = control.shown.viewers.getOrElse(page.viewers)
    def phases: Set[Phase] = control.shown.phases.getOrElse(page.phases)
    def seenBy(viewer: Viewer, phase: Phase): Boolean = viewers(viewer) && phases(phase)
  }

  private final class Check(m: FlowModel, texts: Texts) {

    private val byId: Map[PageId, Page] = m.pages.map(p => p.id -> p).toMap
    private val controls: Seq[On] = m.pages.flatMap(p => p.controls.map(On(p, _)))
    private val links: Seq[(On, Link)] = controls.collect { case on @ On(_, l: Link) => on -> l }
    private val found = mutable.ListBuffer.empty[Finding]

    private def title(p: Page): String = p.title.getOrElse(texts(p.name))
    private def title(id: PageId): String = title(byId(id))
    private def words(c: Control): String = texts.of(c.label)
    private def phaseIds(ps: Iterable[Phase]): String = ps.map(_.id).mkString(", ")

    private def add(rule: String, page: PageId, text: String, about: Seq[Control] = Nil): Unit =
      found += Finding(rule, page.id, text, about.flatMap(_.shown.accept).headOption)

    /** One finding about several controls together, accepted only if each of them carries an accept (the first one's
      * reason): an accepted control must not hide another's gap.
      */
    private def addAll(rule: String, page: PageId, text: String, about: Seq[Control]): Unit =
      found += Finding(rule, page.id, text,
        if (about.nonEmpty && about.forall(_.shown.accept.isDefined)) about.flatMap(_.shown.accept).headOption else None)

    private def available(p: Page, viewer: Viewer, phase: Phase): Boolean =
      p.external || (p.viewers(viewer) && p.phases(phase))

    /** A viewer in a phase. */
    private type Cell = (Viewer, Phase)

    /** The viewers and phases a control is seen in, within those the model walks. */
    private def walkedCells(on: On): Seq[Cell] =
      for (v <- Viewer.all if m.walkedBy(v); ph <- Phase.all if m.walked(ph) && on.seenBy(v, ph)) yield (v, ph)

    private def defaultBack(p: Page, viewer: Viewer): Option[PageId] = p.defaultBackFor.get(viewer).orElse(p.defaultBack)

    /** Where a control leads, a button's landings on the page that opened this one apart. */
    private def targets(c: Control): Seq[PageId] = c match {
      case l: Link   => Seq(l.to)
      case b: Button => Seq(b.done, b.refused).collect { case Landing.On(id) => id }
      case _         => Nil
    }

    /** O1, O2: each button that is a round's action, in every phase and for every viewer of its row, against
      * `RoundActions` under the facts the action shows with. A button of another id is no round's action: the
      * models' spec names those.
      */
    private def buttons(): Unit = {
      val rows = for (on <- controls; b <- Seq(on.control).collect { case b: Button => b };
        action <- RoundActions.buttons.get(b.id))
        yield (on, b, action)
      def answer(action: String)(cell: Cell): Availability =
        RoundActions.of(cell._2, cell._1, RoundActions.showing(action))(action)
      def cellsOf(on: On): Seq[Cell] =
        for (v <- Viewer.all if on.viewers(v); ph <- Phase.all if on.phases(ph)) yield (v, ph)
      // the viewers who share their phases together, in the families' order: (viewers' ids, phases' ids)
      def grouped(cells: Seq[Cell]): Seq[(String, String)] = {
        val byViewer = Viewer.all.map(v => v -> Phase.all.filter(ph => cells.contains((v, ph)))).filter(_._2.nonEmpty)
        byViewer.map(_._2).distinct.map(phases =>
          byViewer.filter(_._2 == phases).map(_._1.id).mkString(", ") -> phases.map(_.id).mkString(" or "))
      }
      for ((on, b, action) <- rows) {
        val answers = cellsOf(on).map(cell => cell -> answer(action)(cell)).filter(_._2 != Availability.Offered)
        for (why <- answers.map(_._2).distinct; (viewers, phases) <- grouped(answers.filter(_._2 == why).map(_._1))) {
          val reason = why match {
            case Availability.Refused(key) => s"it would be refused ($key)"
            case _                         => "it is not theirs, or there is nothing to do"
          }
          add("O1", on.page.id, s""""${words(b)}" is shown to $viewers while the round is $phases, where $reason""",
            Seq(b))
        }
      }
      // an action's own button, where the model has one: on some page wherever the action would be done
      for (action <- RoundActions.all; own = rows.filter(_._2.id == action) if own.nonEmpty) {
        val shown = own.flatMap(row => cellsOf(row._1)).toSet
        val missing =
          for (v <- Viewer.all; ph <- Phase.all if answer(action)((v, ph)) == Availability.Offered && !shown((v, ph)))
            yield (v, ph)
        for ((viewers, phases) <- grouped(missing))
          add("O2", own.head._1.page.id,
            s""""${words(own.head._2)}" would be done for $viewers while the round is $phases, and no page shows it""",
            own.map(_._2))
      }
    }

    def all: Seq[Finding] = {
      names(); backNames(); oneLabelOneThing(); tabs(); filter(); ways(); oneLinkPerTarget(); offered(); reach();
      buttons()
      merge(found.toList)
    }

    private def names(): Unit =
      for ((on, link) <- links) {
        val target = byId(link.to)
        val named = (Seq(target.name) ++ target.backKey ++ target.also).contains(link.label.key)
        val within = Texts.plain(title(target)).nonEmpty && Texts.plain(words(link)).contains(Texts.plain(title(target)))
        if (!link.label.generic && !target.external && !named && !within)
          add("N1", on.page.id, s""""${words(link)}" opens "${title(target)}"""", Seq(link))
      }

    private def backNames(): Unit =
      for (p <- m.pages; back <- p.backText.orElse(p.backKey.map(texts(_)))) {
        val named = if (texts.has(p.name)) texts(p.name) else title(p) // a proposed page's name is its title
        if (!Texts.plain(back).contains(Texts.plain(named)))
          add("N2", p.id, s"""the way back to "${title(p)}" is named "$back"""")
      }

    private def oneLabelOneThing(): Unit = {
      val uses = mutable.LinkedHashMap.empty[String, mutable.LinkedHashMap[String, mutable.ListBuffer[On]]]
      for (on <- controls if !on.control.label.generic) {
        val thing = on.control match {
          case l: Link   => Some(s"""a link to "${title(l.to)}"""")
          case b: Button => Some(s"the button of ${b.action}")
          case _         => None
        }
        thing.foreach { t =>
          uses.getOrElseUpdate(on.control.label.key, mutable.LinkedHashMap.empty)
            .getOrElseUpdate(t, mutable.ListBuffer.empty) += on
        }
      }
      for ((label, things) <- uses.toSeq.sortBy(_._1) if things.size > 1) {
        val parts = things.toSeq.map { case (thing, ons) =>
          s"$thing (on ${ons.map(on => title(on.page)).distinct.mkString(", ")})"
        }
        val all = things.values.flatten.toSeq
        val at = all.find(_.control.isInstanceOf[Button]).getOrElse(all.head)
        add("N3", at.page.id, s""""${texts(label)}" is ${parts.mkString(" and ")}""")
      }
    }

    private def tabs(): Unit =
      for ((on, link) <- links if link.newTab && !byId(link.to).reference)
        add("T1", on.page.id, s""""${words(link)}" opens "${title(link.to)}" in a new tab""", Seq(link))

    private def filter(): Unit = {
      val ends = mutable.LinkedHashMap.empty[PageId, mutable.ListBuffer[String]]
      for (on <- controls) {
        val (to, carries) = on.control match {
          case l: Link                             => (Seq(l.to), l.carries)
          case b: Button                           => (targets(b).distinct, b.carries)
          case s: Stay if s.carries != Carries.All => (Seq(on.page.id), s.carries)
          case _                                   => (Nil, Carries.All)
        }
        for (t <- to; b = byId(t) if !b.external && b.takesFilter && !carries.keepsFilter) {
          if (on.page.takesFilter)
            add("F1", on.page.id, s""""${words(on.control)}" goes to "${title(b)}" without the filter""", Seq(on.control))
          else ends.getOrElseUpdate(on.page.id, mutable.ListBuffer.empty) += title(b)
        }
      }
      for ((id, titles) <- ends)
        add("F1", id,
          s""""${title(id)}" takes no filter, so it is lost on the way to """ +
            titles.distinct.map(t => s""""$t"""").mkString(", "))
    }

    /** B2's words for the viewers and phases left without a link back: the viewers who lack it in the same phases
      * together, in the families' order, with those phases where they are not all of `shown` (the phases a link
      * into the page is shown in).
      */
    private def leftOut(cells: Seq[Cell], shown: Set[Phase]): String = {
      val byViewer = Viewer.all.map(v => v -> Phase.all.filter(ph => cells.contains((v, ph)))).filter(_._2.nonEmpty)
      byViewer.map(_._2).distinct.map { phases =>
        val who = byViewer.filter(_._2 == phases).map(_._1.id).mkString(", ")
        if (phases.toSet == shown) s"for $who" else s"for $who while the round is ${phaseIds(phases)}"
      }.mkString("; ")
    }

    private def ways(): Unit = {
      val judged = mutable.Set.empty[(PageId, PageId)]
      for ((on, link) <- links; a = on.page; b = byId(link.to) if !b.external && a.id != b.id) {
        // a page that takes an origin with no Back to use it (none in today's models) has its own B1; a link into it
        // is judged as one into a page without an origin: whether a link leads back
        if (b.backsToOrigin) {
          if (link.carries.namesThisPage) ()
          else if (link.carries == Carries.PassAndFilter)
            add("B1", a.id,
              s""""${words(link)}" opens "${title(b)}" with this page's own origin: its Back skips "${title(a)}"""",
              Seq(link))
          else {
            val defaults = Viewer.all.filter(on.viewers).map(defaultBack(b, _)).toSet
            if (defaults != Set(Option(a.id)))
              add("B1", a.id,
                s""""${words(link)}" opens "${title(b)}" without saying where from: its Back goes to """ +
                  defaults.flatten.toSeq.sortBy(_.id).map(d => s""""${title(d)}"""").mkString(" or "),
                Seq(link))
          }
        } else if (!a.inTopMenu && judged.add(a.id -> b.id)) {
          // every link of a into b, judged together: a link back for each viewer and phase one of them is shown in
          val in = links.filter { case (o, l) => o.page.id == a.id && l.to == b.id }
          val returns = b.controls.collect { case d: Link if d.to == a.id => On(b, d) }
          // where both pages are open: a link that names a viewer or phase its own page is not open in asks nothing there
          def shownIn(o: On): Seq[Cell] =
            walkedCells(o).filter { case (v, ph) => available(a, v, ph) && available(b, v, ph) }
          val left = in.map { case (o, l) => l -> shownIn(o).filterNot { case (v, ph) => returns.exists(_.seenBy(v, ph)) } }
            .filter(_._2.nonEmpty)
          for (first <- left.headOption.map(_._1)) {
            val cells = left.flatMap(_._2).distinct
            // accepted only if every link left without a way back is
            addAll("B2", b.id,
              s"""opened from "${title(a)}" ("${words(first)}"), it has no link back there """ +
                s"(${leftOut(cells, in.flatMap(o => shownIn(o._1)).map(_._2).toSet)})",
              left.map(_._1))
          }
        }
      }
      for (p <- m.pages if p.takesOrigin && !p.backsToOrigin)
        add("B1", p.id, "takes an origin but has no Back or Cancel")
    }

    private def oneLinkPerTarget(): Unit =
      for (p <- m.pages) {
        val groups = mutable.LinkedHashMap.empty[(PageId, Option[String]), mutable.ListBuffer[Link]]
        p.controls.foreach {
          case l: Link => groups.getOrElseUpdate(l.to -> l.variant, mutable.ListBuffer.empty) += l
          case _       => ()
        }
        for (((target, _), group) <- groups) {
          def same(c: Link, d: Link) = c.label.key == d.label.key || !(c.label.generic || d.label.generic)
          var most = Seq.empty[Link]
          val phases = mutable.ListBuffer.empty[Phase]
          for (viewer <- Viewer.all; phase <- Phase.all) {
            val seen = group.toSeq.zipWithIndex.filter { case (c, _) => On(p, c).seenBy(viewer, phase) }
            val twice = seen.filter { case (c, i) => seen.exists { case (d, j) => i != j && same(c, d) } }.map(_._1)
            if (twice.size > 1 && !phases.contains(phase)) phases += phase
            if (twice.size > most.size) most = twice
          }
          if (most.nonEmpty)
            add("D1", p.id,
              s"""${most.size} links to "${title(target)}": """ + most.map(c => s""""${words(c)}"""").mkString(", ") +
                (if (phases.toSet == p.phases) "" else s" (while the round is ${phaseIds(phases)})"),
              most)
        }
      }

    private def offered(): Unit =
      for ((on, link) <- links; b = byId(link.to) if !b.external) {
        val missing = Phase.all.filter(on.phases).filterNot(b.phases)
        val viewers = Viewer.all.filter(on.viewers).filterNot(b.viewers)
        if (missing.nonEmpty)
          add("A1", on.page.id,
            s""""${words(link)}" opens "${title(b)}" while the round is ${phaseIds(missing)}, """ +
              "when that page has nothing to do",
            Seq(link))
        if (viewers.nonEmpty)
          add("A1", on.page.id,
            s""""${words(link)}" opens "${title(b)}" for ${viewers.map(_.id).mkString(", ")}, """ +
              "who may not open it",
            Seq(link))
      }

    private def reach(): Unit =
      // only the viewers and phases the model lists its links for: for others a page may be open with its buttons alone
      for (viewer <- Viewer.all if m.walkedBy(viewer); phase <- Phase.all if m.walked(phase);
        start <- m.entry.get(viewer)) {
        val reached = mutable.LinkedHashSet(start)
        val todo = mutable.Stack(start)
        for (p <- m.pages if p.inTopMenu && available(p, viewer, phase) && reached.add(p.id)) todo.push(p.id)
        while (todo.nonEmpty) {
          val p = byId(todo.pop())
          for (c <- p.controls if On(p, c).seenBy(viewer, phase); t <- targets(c))
            if (!reached(t) && available(byId(t), viewer, phase)) { reached += t; todo.push(t) }
        }
        for (p <- m.pages if !p.external) {
          if (available(p, viewer, phase) && !reached(p.id))
            add("R1", p.id, s"no path to it for ${viewer.id} while the round is ${phase.id}")
          if (reached(p.id) && !p.inTopMenu && !p.controls.exists {
              case c @ (_: Link | _: Back) => On(p, c).seenBy(viewer, phase)
              case _                       => false
            })
            add("R1", p.id, s"a dead end for ${viewer.id} while the round is ${phase.id}")
        }
        for (next <- m.next.get(phase) if viewer == Viewer.Admin; id <- reached.toSeq.sortBy(_.id)) {
          val p = byId(id)
          val linked = p.controls.exists {
            case l: Link => l.to == next && On(p, l).seenBy(viewer, phase)
            case _       => false
          }
          if (!p.external && id != next && !m.nextSkip(id) && available(p, viewer, phase) && !linked)
            add("S1", id, s"""while the round is ${phase.id}, no link to its next step, "${title(next)}"""")
        }
      }

    /** R1 and S1 repeat per phase: one finding per page and words, its phases joined. */
    private def merge(findings: Seq[Finding]): Seq[Finding] = {
      val Phased = """(.*)while the round is (\w+)(.*)""".r
      val order = mutable.ListBuffer.empty[Either[Finding, (String, String, String, String)]]
      val phases = mutable.LinkedHashMap.empty[(String, String, String, String), mutable.ListBuffer[String]]
      for (f <- findings) f.text match {
        case Phased(before, phase, after) if f.rule == "R1" || f.rule == "S1" =>
          val key = (f.rule, f.page, before, after)
          if (!phases.contains(key)) order += Right(key)
          phases.getOrElseUpdate(key, mutable.ListBuffer.empty) += phase
        case _ => order += Left(f)
      }
      order.toList.map {
        case Left(f)                                  => f
        case Right(key @ (rule, page, before, after)) =>
          Finding(rule, page, before + "while the round is " + phases(key).distinct.mkString(" or ") + after)
      }
    }
  }
}
