package views

import play.api.i18n.Messages
import play.api.libs.json.{JsObject, JsString}
import play.twirl.api.Html

/** Localised texts for a page's script, as a JSON object: in a `<script type="application/json">`
  * data block (editRound), the strings JSON-escaped, not HTML-escaped (the block's text is read
  * as it is), and every `<` written as its JSON unicode escape, so no text ends the element; or,
  * as a String, in an attribute, which Twirl escapes (`data-multi-select`, monuments).
  */
object JsTexts {

  private val Backslash = 92.toChar.toString
  private val EscapedLt = Backslash + "u003c"

  def apply(texts: (String, String)*): Html =
    Html(JsObject(texts.map { case (k, v) => k -> JsString(v) }).toString.replace("<", EscapedLt))

  /** job-status.js's labels of a job's counts that have message keys, by the key of the count in the job's
    * details; `{0}` is the count (snippets/jobStatus's `data-count-texts`). The older counts' labels are
    * still English in the script (ui practices §9, U24).
    */
  def jobCounts(implicit messages: Messages): Html = apply(
    "firstUploadsUnchecked"  -> Messages("job.count.first.uploads.unchecked"),
    "firstUploadsRecorded"   -> Messages("job.count.first.uploads.recorded"),
    "firstUploadsUnanswered" -> Messages("job.count.first.uploads.unanswered"),
    // a fill's files left out by the round's upload-date rule (V121)
    "uploadsEarly"           -> Messages("job.count.uploads.early"),
    "uploadsLate"            -> Messages("job.count.uploads.late"),
    "uploadsUnknown"         -> Messages("job.count.uploads.unknown"),
    "uploadsNoTime"          -> Messages("job.count.uploads.no.time")
  )

  /** select-search.js's texts (`data-select-search`): what the list says when nothing matches. */
  def selectSearch(implicit messages: Messages): Html = apply(
    "noResults" -> Messages("select.search.no.results")
  )

  /** multi-select.js's texts, bootstrap-multiselect's before. */
  def multiSelect(implicit messages: Messages): Html = apply(
    "selectAll" -> Messages("select.all"),
    "none"      -> Messages("none.selected"),
    "n"         -> Messages("selected"),
    "all"       -> Messages("all.selected")
  )
}
