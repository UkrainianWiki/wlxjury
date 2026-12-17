package flow

/** What is wrong with a model as written, before any rule looks at it: a row that points nowhere, a control nobody
  * sees, words that don't exist. Each error names its page and its control.
  */
object Validation {

  def errors(model: FlowModel, texts: Texts): Seq[String] = {
    val ids = model.pages.map(_.id).toSet
    def lost(id: PageId): Boolean = !ids(id)

    val twoPages = model.pages.groupBy(_.id).toSeq.collect {
      case (id, same) if same.size > 1 => s"${id.id}: two pages have this id"
    }.sorted
    val noEntry = Viewer.all.filterNot(model.entry.contains).map(v => s"${v.id} has no entry: no first page")

    val places =
      model.entry.toSeq.collect {
        case (viewer, id) if lost(id) => s"the entry of ${viewer.id} is ${id.id}, which is no page"
      } ++
        model.next.toSeq.collect {
          case (phase, id) if lost(id) => s"the next step of ${phase.id} is ${id.id}, which is no page"
        } ++
        model.menu.toSeq.flatMap(_.items).collect {
          case item if lost(item.to) => s"the round menu links ${item.to.id}, which is no page"
        } ++
        model.menu.toSeq.flatMap(_.on).collect {
          case id if lost(id) => s"the round menu is on ${id.id}, which is no page"
        }

    val perPage = model.pages.flatMap { p =>
      val at = p.id.id
      val name =
        if (p.title.isEmpty && !texts.has(p.name)) Seq(s"$at: its name ${p.name} is no message key, and it has no title")
        else Nil
      val backs = (p.defaultBack.toSeq ++ p.defaultBackFor.values).distinct.collect {
        case id if lost(id) => s"$at: its default Back is ${id.id}, which is no page"
      }
      val controls = p.controls.flatMap { c =>
        val where = s"$at/${c.id}"
        val target = c match {
          case l: Link =>
            Seq(s"$where: links ${l.to.id}, which is no page").filter(_ => lost(l.to)) ++
              l.after.filterNot(first => p.controls.exists(_.id == first)).map(first =>
                s"$where: comes after $first, which is no control of its page")
          case b: Button =>
            Seq(b.done, b.refused).distinct.collect {
              case Landing.On(id) if lost(id) => s"$where: lands on ${id.id}, which is no page"
            } ++ b.after.filterNot(first => p.controls.exists(_.id == first)).map(first =>
              s"$where: comes after $first, which is no control of its page")
          case _ => Nil
        }
        val unwalked = c match {
          case _: Button => Nil
          case _         =>
            c.shown.phases.toSeq.flatMap(own => Phase.all.filter(own).filterNot(model.walked)).map(_.id) match {
              case Nil     => Nil
              case outside => Seq(s"$where: a link in ${outside.mkString(", ")}, which the model does not walk")
            }
        }
        val unwalkedBy = c match {
          case _: Button => Nil
          case _         =>
            c.shown.viewers.toSeq.flatMap(own => Viewer.all.filter(own).filterNot(model.walkedBy)).map(_.id) match {
              case Nil     => Nil
              case outside => Seq(s"$where: a link for ${outside.mkString(", ")}, for whom the model does not walk")
            }
        }
        val unseen =
          if (c.shown.viewers.exists(v => (v intersect p.viewers).isEmpty) ||
              c.shown.phases.exists(ph => (ph intersect p.phases).isEmpty))
            Seq(s"$where: nobody ever sees it: its viewers or phases share nothing with its page's")
          else Nil
        val words =
          if (c.label.text.isEmpty && c.label.key != Texts.BackKey && !texts.has(c.label.key))
            Seq(s"$where: its label ${c.label.key} is no message key, and it has no text")
          else Nil
        target ++ unwalked ++ unwalkedBy ++ unseen ++ words
      }
      name ++ backs ++ controls
    }

    val found = twoPages ++ noEntry ++ places ++ perPage ++ menu(model, texts)
    // the menu is laid over the pages only when every row points somewhere
    if (found.nonEmpty) found else found ++ twice(model.resolved)
  }

  /** The round menu's own rows: its links' and buttons' words, and a button that no menu page would show. */
  private def menu(model: FlowModel, texts: Texts): Seq[String] =
    model.menu.toSeq.flatMap { m =>
      def wordless(label: Label) = label.text.isEmpty && !texts.has(label.key)
      val pages = m.pages.toSeq.flatMap(model.page)
      val links = m.items.flatMap { item =>
        (Seq(item.label) ++ item.setupLabel).filter(wordless).map(label =>
          s"the round menu's link to ${item.to.id}: its label ${label.key} is no message key, and it has no text")
      }
      val buttons = m.buttons.flatMap { b =>
        val words =
          if (wordless(b.label))
            Seq(s"the round menu's button ${b.id}: its label ${b.label.key} is no message key, and it has no text")
          else Nil
        val viewers = b.shown.viewers.getOrElse(Viewer.all.toSet)
        val phases = b.shown.phases.getOrElse(Phase.all.toSet)
        val unseen =
          if (pages.exists(p => (viewers intersect p.viewers).nonEmpty && (phases intersect p.phases).nonEmpty)) Nil
          else Seq(s"the round menu's button ${b.id}: no page of the menu ever shows it")
        words ++ unseen
      }
      links ++ buttons
    }

  /** Two controls of one page with one id that show together: a click by id would not know which. */
  private def twice(resolved: FlowModel): Seq[String] =
    resolved.pages.flatMap { p =>
      p.controls.groupBy(_.id).toSeq.sortBy(_._1).collect {
        case (id, same) if same.combinations(2).exists { pair =>
              val a = pair.head.shown
              val b = pair.last.shown
              (a.viewers.get intersect b.viewers.get).nonEmpty && (a.phases.get intersect b.phases.get).nonEmpty
            } =>
          s"${p.id.id}/$id: two controls of this id show together"
      }
    }
}
