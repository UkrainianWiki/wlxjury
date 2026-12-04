package flow

/** The walker's page: a model to click through, with where Back would go and whether the Rounds page's filter is
  * still carried. The template reads the model as JSON in place of its `/*MODEL*/null` mark.
  */
object Walker {

  private val Mark = "/*MODEL*/null"

  /** `findings`: those not accepted are listed on the page. */
  def page(model: FlowModel, texts: Texts, findings: Seq[Finding], template: String): String =
    template.replace(Mark, data(model, texts, findings).replace("</", "<\\/"))

  private def str(s: String): String = {
    val out = new StringBuilder("\"")
    s.foreach {
      case '"'           => out ++= "\\\""
      case '\\'          => out ++= "\\\\"
      case '\n'          => out ++= "\\n"
      case '\r'          => out ++= "\\r"
      case '\t'          => out ++= "\\t"
      case c if c < ' '  => out ++= f"\\u${c.toInt}%04x"
      case c             => out += c
    }
    out.append('"').toString
  }

  private def obj(fields: (String, String)*): String = fields.map { case (k, v) => str(k) + ":" + v }.mkString("{", ",", "}")
  private def arr(values: Seq[String]): String       = values.mkString("[", ",", "]")
  private def opt(value: Option[String]): String     = value.fold("null")(str)
  private def bool(value: Boolean): String           = if (value) "true" else "null"

  private def carries(c: Carries): String = c match {
    case Carries.Nothing         => ""
    case Carries.Filter          => "filter"
    case Carries.OriginAndFilter => "origin+filter"
    case Carries.PassAndFilter   => "pass+filter"
    case Carries.All             => "all"
  }

  private def landing(l: Landing): String = l match {
    case Landing.Origin   => str("origin")
    case Landing.On(page) => str(page.id)
  }

  private def data(model: FlowModel, texts: Texts, findings: Seq[Finding]): String = {
    val m = model.resolved
    def control(p: Page, c: Control): String = {
      val shown = c.shown
      val (kind, to, ok, refused, carried, tab, becomes, says) = c match {
        case l: Link =>
          ("link", Some(l.to.id), "null", "null", carries(l.carries), if (l.newTab) Some("new") else None, None, None)
        case b: Button =>
          ("post", None, landing(b.done), landing(b.refused), carries(b.carries), None, b.becomes.map {
            case Becomes.Toggle    => "toggle"
            case Becomes.To(phase) => phase.id
          }, b.says)
        case _: Back => ("back", None, "null", "null", carries(Carries.All), None, None, None)
        case s: Stay => ("self", None, "null", "null", carries(s.carries), None, None, None)
      }
      obj(
        "id" -> str(c.id), "text" -> str(texts.of(c.label)), "kind" -> str(kind), "to" -> opt(to), "ok" -> ok,
        "refused" -> refused, "carries" -> str(carried), "tab" -> opt(tab),
        "roles"   -> arr(Viewer.all.filter(shown.viewers.getOrElse(p.viewers)).map(v => str(v.id))),
        "states"  -> arr(Phase.all.filter(shown.phases.getOrElse(p.phases)).map(ph => str(ph.id))),
        "if"      -> opt(shown.when), "becomes" -> opt(becomes), "generic" -> bool(c.label.generic),
        "menu"    -> bool(shown.fromMenu), "says" -> opt(says)
      )
    }
    val screens = m.pages.map { p =>
      p.id.id -> obj(
        "id" -> str(p.id.id), "title" -> str(p.title.getOrElse(texts(p.name))),
        "roles"  -> arr(Viewer.all.filter(p.viewers).map(v => str(v.id))),
        "states" -> arr(Phase.all.filter(p.phases).map(ph => str(ph.id))),
        "filter" -> bool(p.takesFilter), "origin" -> bool(p.takesOrigin), "nav" -> bool(p.inTopMenu),
        "external" -> bool(p.external), "default_back" -> opt(p.defaultBack.map(_.id)),
        "default_back_organizer" -> opt(p.defaultBackFor.get(Viewer.Organizer).map(_.id)),
        "controls" -> arr(p.controls.map(control(p, _)))
      )
    }
    val rules = Rules.titles ++ (if (m.proposed) Nil else ViewScan.titles)
    obj(
      "meta"     -> obj("title" -> str(m.title), "commit" -> str(m.commit)),
      "roles"    -> obj(Viewer.all.map(v => v.id -> str(v.says)): _*),
      "states"   -> obj(Phase.all.map(ph => ph.id -> str(ph.says)): _*),
      "entry"    -> obj(Viewer.all.flatMap(v => m.entry.get(v).map(id => v.id -> str(id.id))): _*),
      "rules"    -> obj(rules.map { case (rule, words) => rule -> str(words) }: _*),
      "findings" -> arr(findings.filter(_.accepted.isEmpty).map(f =>
        obj("rule" -> str(f.rule), "screen" -> str(f.page), "text" -> str(f.text)))),
      "proposed" -> (if (m.proposed) "true" else "false"),
      "screens"  -> obj(screens: _*)
    )
  }
}
