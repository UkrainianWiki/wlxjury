package testkit

import api.ApiAuth
import controllers.{Secured, SecuredController}
import db.scalikejdbc.User
import graphql.GraphQLSchema
import services.UserService

import java.nio.charset.StandardCharsets.ISO_8859_1
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters._
import scala.util.matching.Regex

/** The application's compiled classes, of every module that has the app's packages: a package (`services`) may have
  * classes in several, so what reads "the app's classes" reads all of them here. A new such module is a class of it
  * more in [[locations]].
  */
object AppClasses {

  /** Where a class was compiled to (a folder; a jar of a library); none for the JDK's own. */
  def locationOf(c: Class[_]): Option[Path] =
    Option(c.getProtectionDomain.getCodeSource).flatMap(cs => Option(cs.getLocation)).map(url => Paths.get(url.toURI))

  /** Where the application's classes are: `core`'s, `services`', `web-auth`'s, `api`'s, `graphql`'s and the root
    * project's, not the tests'.
    */
  lazy val locations: Seq[Path] = Seq[Class[_]](classOf[User], classOf[UserService], Secured.getClass,
    ApiAuth.getClass, GraphQLSchema.getClass, classOf[SecuredController]).map(required).distinct

  /** Where the web layer's classes above `web-auth` are, which use all of [[WebPackages]] between them: what a module
    * below is refused is shown on these, so that its scan is not vacuous.
    */
  lazy val upperLocations: Seq[Path] =
    Seq[Class[_]](ApiAuth.getClass, GraphQLSchema.getClass, classOf[SecuredController]).map(required)

  private def required(c: Class[_]): Path =
    locationOf(c).getOrElse(throw new IllegalStateException(s"No code source for ${c.getName}"))

  /** Packages of requests, pages, routes, wiring and the API libraries, as class files name them: what a module below
    * the web layer doesn't use.
    */
  val WebPackages: Seq[String] =
    Seq("mvc", "routing", "http", "inject", "cache", "libs/ws").map(p => s"play/api/$p/") ++
      Seq("play/core/", "play/mvc/", "play/filters/", "play/twirl/", "org/apache/pekko/http/scaladsl/server/",
        "org/apache/pekko/http/javadsl/server/", "sttp/tapir/", "sangria/", "com/google/inject/")

  /** The class files under `dir` that name something `names` matches, and what they name. A class file names each
    * class it uses, and those of its members' types, by the full name with `/`, however the source imported it.
    */
  def naming(dir: Path, names: Regex): Map[String, Set[String]] = {
    val walk = Files.walk(dir)
    try
      walk.iterator.asScala.filter(_.toString.endsWith(".class")).map { file =>
        dir.relativize(file).toString.replace('\\', '/') ->
          names.findAllIn(new String(Files.readAllBytes(file), ISO_8859_1)).toSet
      }.filter(_._2.nonEmpty).toMap
    finally walk.close()
  }

  /** The application's classes, by internal name; read anew each time, held by the caller alone (as
    * [[ClassRefs.testClasses]]).
    */
  def read(): Map[String, ClassRefs.ClassInfo] =
    locations.map(ClassRefs.read).reduce { (all, more) =>
      // two modules with one class: the class path's order would decide which one runs
      val twice = all.keySet.intersect(more.keySet)
      if (twice.nonEmpty) throw new IllegalStateException(s"In two modules: ${twice.toSeq.sorted.mkString(", ")}")
      all ++ more
    }
}
