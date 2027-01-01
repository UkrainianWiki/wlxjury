package views

import play.twirl.api.Html

/** The name of the navbar's pager group (navbar.scala.html) and of a round tab's (round/tools): "Pages" while it holds
  * the pager (pageLinks' `pagenav`); else, on a gallery of one page, it holds only the Loading files menu, whose choice
  * is itself "Pages" or "Continuous", and is named for that ("File display"), not "Pages" twice in a row to a screen
  * reader.
  */
object PagerGroup {

  /** the message key of the group's name, by what it holds */
  def labelKey(items: Html): String =
    if (items.body.contains("""id="pagenav"""")) "nav.group.pager" else "nav.group.loading"
}
