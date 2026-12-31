package services.imports

import db.scalikejdbc.CoiMembers
import org.scalawiki.dto.{Image => SImage}
import scalikejdbc._

/** Authors as `images.author` stores them: the account an import resolves
  * ([[ImageText.withText]], [[ImageText.withAuthors]]), never wiki markup. Files imported
  * before authors were resolved hold their page's `{{Information}}` author wikitext
  * (`[[User:X|Y]]`, a credit template `{{SergiyBobokPhotos}}`); the `author_normalize` job
  * ([[AuthorNormalizeHandler]]) stores their accounts, and [[shown]] keeps any such value
  * that is still stored from being shown raw.
  */
object StoredAuthors {

  /** The longest author `images.author` (`varchar(255)`) holds. */
  val MaxAuthor = 255

  /** Who a file's page text says its author is. */
  sealed trait Author

  object Author {

    /** The user it links to, else the author's text without markup (`Image.parseUser`); a
      * photographer's credit template (`{{Yuriy Kvach}}`) as it is, resolved by
      * [[ImageText.withAuthors]].
      */
    final case class Named(name: String) extends Author

    /** `{{Unknown|author}}` and the like: nobody, not even the uploader. */
    case object Unknown extends Author

    /** No author, or `Я` ("me", uk.wikipedia's `{{Зображення}}`): the original uploader. */
    case object Uploader extends Author
  }

  /** An author as stored: normalized as MediaWiki normalizes user names
    * ([[CoiMembers.normalize]]), at most [[MaxAuthor]] characters; none if empty.
    */
  def storedAuthor(name: String): Option[String] =
    Some(CoiMembers.normalize(name).take(MaxAuthor).trim).filter(_.nonEmpty)

  /** What an author with markup has: a wiki link, a template, an external link. */
  private val MarkupParts = Seq("[[", "]]", "{{", "}}", "[http", "[//")

  /** Whether the stored value is wiki markup, not an account name. */
  def hasMarkup(value: String): Boolean = MarkupParts.exists(value.contains)

  /** [[hasMarkup]] in SQL, of the `images` column `author` (no index: a scan): compared
    * case-sensitively, as [[hasMarkup]] does (the column is `utf8mb4_general_ci`, where
    * `[HTTP` would match `[http`).
    */
  def markupSql(author: SQLSyntax): SQLSyntax =
    sqls"(${sqls.joinWithOr(MarkupParts.map(part => sqls"$author LIKE BINARY ${"%" + part + "%"}"): _*)})"

  /** An account an old import's encoding loss turned into question marks
    * (`[[User:???????? ????????|…]]`): `??` in it, or nothing but `?` and spaces. Not a name
    * to store: Commons still has the real one.
    */
  def isMangled(name: String): Boolean =
    name.contains("??") || (name.contains('?') && name.forall(c => c == '?' || c.isWhitespace))

  /** `Автор = Я` ("me", uk.wikipedia's `{{Зображення}}`): the uploader, as scalawiki reads it. */
  private val SelfAuthors = Set("Я", "я")

  /** Who an author parameter's wikitext names, as an import reads it from the page
    * ([[ImageText.author]]): the user it links to, a credit template as it is (resolved by
    * [[ImageText.withAuthors]]), nobody (`{{Unknown|author}}`), or the uploader.
    */
  def author(value: String): Author = {
    val v = value.trim
    if (v.isEmpty) Author.Unknown
    else if (SelfAuthors.contains(v)) Author.Uploader
    else {
      val name = SImage.parseUser(v).trim
      if (name.isEmpty) Author.Unknown else Author.Named(name)
    }
  }

  /** A stored author as a plain account name, for display: the account of a value with
    * markup that an older import stored, without resolving a credit template (its name
    * without braces). Any other value as it is; None for none or an empty one.
    */
  def shown(stored: Option[String]): Option[String] =
    stored.map(_.trim).filter(_.nonEmpty).flatMap { value =>
      if (!hasMarkup(value)) Some(value)
      else
        author(value) match {
          case Author.Named(name) =>
            storedAuthor(name).flatMap { account =>
              SImage.creditTemplate(account).orElse(Some(account)).map(plain).filter(_.nonEmpty)
            }
          case _ => None
        }
    }

  /** The Commons account a stored author is, for a link to its user page: the value itself if
    * it has no markup; the account a link names (`[[User:X|Y]]` → X), as an import stores it;
    * none for a credit template (`{{SergiyBobokPhotos}}`, a template, not an account), for
    * nobody, or for an empty value.
    */
  def account(stored: String): Option[String] = {
    val value = stored.trim
    if (value.isEmpty) None
    else if (!hasMarkup(value)) Some(value)
    else
      author(value) match {
        case Author.Named(name) =>
          storedAuthor(name).filter(a => SImage.creditTemplate(a).isEmpty && !hasMarkup(a))
        case _ => None
      }
  }

  /** Text without what is left of markup: brackets and braces. */
  private def plain(text: String): String =
    text.replaceAll("\\[\\[|\\]\\]|\\{\\{|\\}\\}|\\[(?:https?:)?//\\S*\\s*|\\]", "").trim
}
