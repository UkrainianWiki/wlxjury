package testkit

import controllers.Secured
import db.scalikejdbc.User
import services.UserService

import java.nio.file.{Path, Paths}

/** The application's compiled classes, of every module that has the app's packages: a package (`services`) may have
  * classes in several, so what reads "the app's classes" reads all of them here. A new such module is a class of it
  * more in [[locations]].
  */
object AppClasses {

  /** Where a class was compiled to (a folder; a jar of a library); none for the JDK's own. */
  def locationOf(c: Class[_]): Option[Path] =
    Option(c.getProtectionDomain.getCodeSource).flatMap(cs => Option(cs.getLocation)).map(url => Paths.get(url.toURI))

  /** Where the application's classes are: `core`'s, `services`' and the root project's, not the tests'. */
  lazy val locations: Seq[Path] = Seq[Class[_]](classOf[User], classOf[UserService], classOf[Secured]).map { c =>
    locationOf(c).getOrElse(throw new IllegalStateException(s"No code source for ${c.getName}"))
  }.distinct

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
