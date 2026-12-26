package views
package scripts

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters._

/** The templates' sources, for the specs that check what no template may hold (`NoInlineScriptsSpec`,
  * `NoInlineStylesSpec`).
  */
object TemplateSources {

  /** Each template under app/views (its repository-relative path, `/`-separated) and its text without its Twirl
    * comments.
    */
  lazy val templates: Seq[(String, String)] = {
    val walk = Files.walk(Paths.get("app", "views"))
    try
      walk.iterator.asScala
        .filter(p => Files.isRegularFile(p) && p.toString.endsWith(".scala.html"))
        .toList
        .map { (p: Path) =>
          p.toString.replace('\\', '/') -> withoutComments(new String(Files.readAllBytes(p), UTF_8))
        }
    finally walk.close()
  }

  /** `text` without its Twirl comments (`@* … *@`). */
  def withoutComments(text: String): String = text.replaceAll("(?s)@\\*.*?\\*@", "")
}
