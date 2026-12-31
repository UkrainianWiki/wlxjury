package services.imports

import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** A files source's name as typed on the files page, without a namespace prefix (support
  * diagnostics plan, DG11): such a name is checked on Commons as a page and as a category before
  * an import is queued. A name with a namespace prefix (`Category:`, `Template:`, `Commons:`, …)
  * is read as before ([[ImportSource.apply]]).
  */
object SourceName {

  /** Commons' namespace names and aliases, lowercased, with spaces. */
  val Namespaces: Set[String] = Set(
    "media", "special", "talk", "user", "user talk", "commons", "commons talk", "project", "project talk",
    "com", "file", "file talk", "image", "image talk", "mediawiki", "mediawiki talk", "template",
    "template talk", "help", "help talk", "category", "category talk", "creator", "creator talk",
    "timedtext", "timedtext talk", "sequence", "sequence talk", "institution", "institution talk",
    "module", "module talk", "translations", "translations talk", "campaign", "campaign talk",
    "data", "data talk", "gallery", "gallery talk"
  )

  /** The namespace the title starts with, if any (lowercased). */
  def namespaceOf(title: String): Option[String] = {
    val colon = title.indexOf(':')
    if (colon <= 0) None
    else Some(title.take(colon).trim.replace('_', ' ').toLowerCase).filter(Namespaces)
  }

  /** Whether `source` names a page or category without a namespace prefix. */
  def prefixless(source: String): Boolean = {
    val name = source.trim
    name.nonEmpty && namespaceOf(name).isEmpty
  }

  /** The category of a prefix-less name. */
  def category(name: String): String = "Category:" + name.trim

  /** The title's page on Commons, for the admin to look at. */
  def commonsUrl(title: String): String =
    "https://commons.wikimedia.org/wiki/" +
      URLEncoder.encode(title.trim.replace(' ', '_'), StandardCharsets.UTF_8).replace("+",
        "%20")
}
