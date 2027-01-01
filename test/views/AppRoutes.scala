package views

import play.api.routing.Router
import play.core.routing.GeneratedRouter
import router.Routes

import java.util.regex.Pattern

/** The app's routes as conf/routes and the routes files it includes define them, matched without a Play app: the generated
  * router's `documentation` (method, path pattern, controller method), read from a
  * `router.Routes` built with no controllers (only its documentation is used, which needs
  * none).
  */
object AppRoutes {

  final case class RouteDoc(method: String, pattern: String, controller: String) {
    private val regex = {
      val param = """\$\w+<([^>]+)>""".r
      val sb = new StringBuilder("^")
      var last = 0
      param.findAllMatchIn(pattern).foreach { m =>
        sb.append(Pattern.quote(pattern.substring(last, m.start)))
        sb.append("(").append(m.group(1)).append(")")
        last = m.end
      }
      sb.append(Pattern.quote(pattern.substring(last))).append("$")
      sb.toString.r
    }

    def matches(method: String, path: String): Boolean =
      this.method == method && regex.pattern.matcher(path).matches()

    /** `controllers.LargeViewController.rateByPageId`, without the parameters. */
    def action: String = controller.takeWhile(_ != '(').replace("@", "")
  }

  lazy val all: Seq[RouteDoc] =
    generated(classOf[Routes]).documentation.map { case (m, p, c) => RouteDoc(m, p, c) }

  /** The router that Play generates from a routes file, without its controllers. */
  private def generated(router: Class[_ <: Router]): Router = {
    val ctor = router.getConstructors.maxBy(_.getParameterCount)
    val types = ctor.getParameterTypes
    require(types.last == classOf[String],
      s"${router.getName}'s last constructor parameter is not its prefix: ${types.toSeq}")
    // an included router is prefixed when this one is built. Another routes file's (`-> / web.Routes`) is made as
    // this one is; one of our own (`-> /api api.ApiRouter`) without its dependencies: its documentation is
    // empty (the API's paths are not matched here)
    def included(router: Class[_]): AnyRef =
      if (classOf[GeneratedRouter].isAssignableFrom(router)) generated(router.asSubclass(classOf[Router]))
      else {
        val routerCtor = router.getConstructors.head
        routerCtor.newInstance(Array.fill[AnyRef](routerCtor.getParameterCount)(null): _*).asInstanceOf[AnyRef]
      }
    val args = types.indices.map { i =>
      if (i == types.length - 1) "/"
      else if (classOf[Router].isAssignableFrom(types(i))) included(types(i))
      else null
    }.toArray[AnyRef]
    ctor.newInstance(args: _*).asInstanceOf[Router]
  }

  /** The actions a request for `url` (a path, maybe with a query and fragment) routes to:
    * the first route that matches, as Play picks it, if any.
    */
  def actionFor(method: String, url: String): Option[String] = {
    val path = url.takeWhile(c => c != '?' && c != '#')
    all.find(_.matches(method, path)).map(_.action)
  }
}
