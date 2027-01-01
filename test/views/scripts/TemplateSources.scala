package views
package scripts

import security.SourceScan

/** The templates' sources, for the specs that check what no template may hold (`NoInlineScriptsSpec`,
  * `NoInlineStylesSpec`).
  */
object TemplateSources {

  /** Each template under app/views (its repository-relative path, `/`-separated) and its text without its Twirl
    * comments.
    */
  lazy val templates: Seq[(String, String)] =
    SourceScan.read("app/views", ".scala.html").map(s => s.path -> withoutComments(s.text))

  /** `text` without its Twirl comments (`@* … *@`). */
  def withoutComments(text: String): String = text.replaceAll("(?s)@\\*.*?\\*@", "")
}
