package flow

/** The words of conf/messages.en, as the model's reports say them: the round's number as N. */
final class Texts(val messages: Map[String, String]) {

  def has(key: String): Boolean = messages.contains(key)

  /** The key's words: a choice of counts as its last option, an argument as N. A key the messages lack: Back's
    * words for `back`, else the key in brackets, its dots as spaces.
    */
  def apply(key: String): String = messages.get(key) match {
    case None if key == Texts.BackKey => Texts.BackWords
    case None                         => "(" + key.replace(".", " ") + ")"
    case Some(value)                  =>
      value.replaceAll("""\{0,choice,[^}]*?([^#<|}]+)\}""", "$1").replaceAll("""\{(\d)[^}]*\}""", "N")
  }

  /** A label's words: its own, else its key's. */
  def of(label: Label): String = label.text.getOrElse(apply(label.key))
}

object Texts {

  /** The label of a Back or Cancel that says where it goes: no one key has its words. */
  val BackKey = "back"
  val BackWords = "Back to … (the page that opened this one)"

  private val Line = """([A-Za-z0-9_.]+)\s*=\s*(.*)""".r

  /** The `key = value` lines of a messages file; an apostrophe written twice is one. */
  def parse(file: String): Map[String, String] =
    file.split("\r?\n").iterator.flatMap { line =>
      Line.findPrefixMatchOf(line).map(m => m.group(1) -> m.group(2).trim.replace("''", "'"))
    }.toMap

  /** A name as compared: no round number, no dots or quotes, lower case. */
  def plain(text: String): String =
    text.replaceAll("""\bN\b|[….:'"()]""", " ").replaceAll("""\s+""", " ").trim.toLowerCase
}
