package flow

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.jdk.CollectionConverters._

/** A `routes.Controller.method` of a template: where it is, what it is part of (`link`, `form`, `field`, a
  * definition `def`, or another expression `expr`), whether its element opens a new tab, and what its URL is
  * wrapped to carry (``, `filter`, `origin+filter`).
  */
final case class ViewUse(view: String, line: Int, route: String, kind: String, newTab: Boolean, carries: String)

/** The views' links and forms as built, and the model against them. The templates are read as text, not parsed:
  * exact for a route used in a link or a form written on one line, which is how the round templates are written.
  */
object ViewScan {

  val titles: Seq[(String, String)] = Seq(
    "V1" -> "The model and the views list the same links and forms",
    "V2" -> "The model and the views agree on new tabs and on what a link carries"
  )

  private val Suffix        = ".scala.html"
  private val Route         = """routes\.(\w+)\.(\w+)""".r
  private val CarriesBoth   = """RoundOrigin\.link\(|\bonward\(|\bfrom[A-Z]\w*\(|\b(back|origin)\.addTo\(""".r
  private val CarriesFilter = """\.addTo\(""".r
  private val Definition    = """\s*@\w+(\([^)]*\))?\s*=""".r

  /** Every route of the templates under `views`, `Assets` apart. Fails if the folder has no template, or if no
    * template uses a route: a scan that read nothing must not pass for views that agree with the model.
    */
  def scan(views: Path): Seq[ViewUse] = {
    val walk = Files.walk(views)
    val templates =
      try walk.iterator().asScala.filter(p => Files.isRegularFile(p) && p.getFileName.toString.endsWith(Suffix)).toList.sorted
      finally walk.close()
    if (templates.isEmpty) throw new IllegalStateException(s"no template (*$Suffix) under $views: nothing to compare")
    val uses = templates.flatMap { path =>
      val view = views.relativize(path).iterator().asScala.mkString("/").stripSuffix(Suffix)
      new String(Files.readAllBytes(path), StandardCharsets.UTF_8).split("\n", -1).toSeq.zipWithIndex.flatMap {
        case (line, index) =>
          Route.findAllMatchIn(line).filter(_.group(1) != "Assets").map { m =>
            val from = math.max(line.lastIndexOf("<", m.start - 1), 0)
            val rest = line.substring(from)
            val tag  = if (rest.contains("</a>")) rest.substring(0, rest.indexOf("</a>") + 4) else rest
            val wrap = line.substring(math.max(0, m.start - 90), m.start)
            ViewUse(
              view = view,
              line = index + 1,
              route = m.group(1) + "." + m.group(2),
              kind = element(line, m.start),
              newTab = tag.contains("target=\"_blank\""),
              carries =
                if (CarriesBoth.findFirstIn(wrap).isDefined) "origin+filter"
                else if (CarriesFilter.findFirstIn(wrap).isDefined) "filter"
                else ""
            )
          }
      }
    }
    if (uses.isEmpty) throw new IllegalStateException(s"no route in the ${templates.size} templates under $views: nothing to compare")
    uses
  }

  /** What the route at `col` of its line is part of: the nearest of a link, a form and a field before it. */
  private def element(line: String, col: Int): String = {
    val before = line.substring(0, col)
    val found = Seq(
      "link"  -> before.lastIndexOf("<a "),
      "form"  -> math.max(before.lastIndexOf("<form"), before.lastIndexOf("form(")),
      "field" -> before.lastIndexOf("<input")
    )
    val (kind, at) = found.reduceLeft((a, b) => if (b._2 > a._2) b else a)
    if (at >= 0) kind else if (Definition.findPrefixOf(line).isDefined) "def" else "expr"
  }

  /** V1: every route a round template uses is a control of the model in that template, and every control is found
    * in its template, but a link of the round menu and a link marked `built` (the Rounds row's name and menu): its
    * address is a value the header's controller builds (`controllers.RoundHeader`), not a route its template writes,
    * so the second half can't see it; a flow spec holds those links to `RoundMenuRule` instead (`AsBuiltMenuSpec`). A route the menu's template writes that the model
    * lacks is still found. V2: new tabs, and what a link carries where its URL is written in the `href` itself. Nothing
    * for a proposed model, which the views don't follow yet.
    */
  def check(model: FlowModel, uses: Seq[ViewUse]): Seq[Finding] =
    if (model.proposed) Nil
    else {
      val m          = model.resolved
      val byId       = m.pages.map(p => p.id -> p).toMap
      val unmodelled = m.unmodelled.flatMap(u => u.routes.map(u.view -> _)).toSet
      val controls   = m.pages.flatMap(p => p.controls.map(p -> _))
      val views      = m.pages.flatMap(_.views).toSet ++ controls.flatMap(_._2.shown.view)

      val built = uses.filter(u => views(u.view) && !m.ignoreRoutes(u.route)).groupBy(u => u.view -> u.route)
      val modelled = controls.flatMap { case (page, c) =>
        val route = c match {
          case l: Link   => byId.get(l.to).map(_.route)
          case b: Button => Some(b.action)
          case s: Stay   => s.get
          case _: Back   => None
        }
        route.map(r => (c.shown.view.getOrElse(""), r) -> (page -> c))
      }.groupBy(_._1).map { case (key, rows) => key -> rows.map(_._2) }

      def lines(key: (String, String)) = built(key).map(_.line).mkString(", ")
      val order                        = Ordering.Tuple2[String, String]

      val unlisted = (built.keySet -- modelled.keySet -- unmodelled).toSeq.sorted(order).map { key =>
        Finding("V1", key._1, s"${key._1} (line ${lines(key)}) uses ${key._2}, which the model does not list")
      }
      // a menu link: built by the header's controller, not written in its template (above); so are the Rounds row's
      // name and menu (`built`)
      val fromMenu = modelled.toSeq.collect {
        case (key, rows) if rows.forall { case (_, l: Link) => l.shown.fromMenu || l.shown.built; case _ => false } => key
      }.toSet
      val unused = (modelled.keySet -- built.keySet -- fromMenu).toSeq.sorted(order).map { key =>
        val rows = modelled(key)
        Finding("V1", rows.head._1.id.id,
          s"the model lists ${key._2} in ${key._1} (${rows.map(_._2.id).mkString(", ")}), which the view does not use")
      }
      val differing = (modelled.keySet intersect built.keySet).toSeq.sorted(order).flatMap { key =>
        val rows      = modelled(key)
        val page      = rows.head._1.id.id
        val links     = rows.collect { case (_, l: Link) => l }
        val wantTab   = rows.map { case (_, l: Link) => l.newTab; case _ => false }.toSet
        val seenLinks = built(key).filter(_.kind == "link")
        val hasTab    = if (seenLinks.isEmpty) Set(false) else seenLinks.map(_.newTab).toSet
        val tabs =
          if (wantTab != hasTab && links.nonEmpty)
            Seq(Finding("V2", page, s"${key._1} → ${key._2}: new tab in the model ${bools(wantTab)}, in the view ${bools(hasTab)}"))
          else Nil
        val want = links.map(l => carried(l.carries)).toSet
        val has  = seenLinks.map(_.carries).toSet
        val carries =
          if (want.nonEmpty && has.nonEmpty && !want.subsetOf(has))
            Seq(Finding("V2", page, s"${key._1} → ${key._2} (line ${lines(key)}): the model says it carries ${words(want)}, " +
              s"the view's URL is wrapped as ${words(has)}; read the template"))
          else Nil
        tabs ++ carries
      }
      unlisted ++ unused ++ differing
    }

  /** A link's carrying as the scan can see it: anything that names an origin wraps the URL the same way. */
  private def carried(c: Carries): String = c match {
    case Carries.Nothing => ""
    case Carries.Filter  => "filter"
    case _               => "origin+filter"
  }

  private def bools(values: Set[Boolean]): String = values.toSeq.sorted.map(b => if (b) "True" else "False").mkString("[", ", ", "]")
  private def words(values: Set[String]): String   = values.toSeq.sorted.map("'" + _ + "'").mkString("[", ", ", "]")
}
