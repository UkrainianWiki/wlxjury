package security
package output

import org.specs2.mutable.Specification

/** G5 (Step 4, N8): raw HTML only where reviewed. In `app/` a Twirl `Html(…)` or
  * `HtmlFormat.raw` skips escaping; in `public/javascripts/` `.innerHTML`, `.html(`,
  * `insertAdjacentHTML`, `document.write`, `DOMParser`'s `parseFromString` and
  * `createContextualFragment` parse markup. Each file that has one is listed
  * with what it inserts. The vendored libraries (unitegallery, jquery.raty, jquery.hotkeys)
  * are excluded by name: no page loads unitegallery since the own-gallery plan's G-3 (it goes in G-6), and
  * raty and hotkeys are given no markup from data.
  */
class RawHtmlSinksSpec extends Specification {
  sequential

  private val Vendored = Set("unitegallery.js", "jquery.raty.js", "jquery.hotkeys.js")

  private val TileLoaderSink =
    "a batch's tiles from the same-origin batch route (GalleryController.listTiles / byRateTiles): a Twirl fragment, " +
      "escaped; only a 2xx text/html answer marked X-Wlx-Chunk, of exactly one section.wlx-tile-batch, parsed into " +
      "an inert document (DOMParser: no script runs) and only its tiles moved in"

  private val Allowed: Map[String, String] = Map(
    "app/views/bs/FieldView.scala" -> "attributes: names matched by AttrName, values HtmlFormat.escape'd",
    "app/views/ExternalLinks.scala" -> "a link's text (escaped, or a reviewed caller's Html) with the escaped mark snippet",
    "app/views/HelpLinks.scala" -> "a help link's text and its hidden words (Messages, HtmlFormat.escape'd) with the escaped mark snippet",
    "app/views/JsTexts.scala" -> "a JSON data block of message texts, '<' escaped",
    "app/views/WikiLinks.scala" -> "monument wikitext as links: text and hrefs escaped (WikiLinksSpec)",
    "app/views/contestFiles.scala.html" -> "constant class attributes of a tab",
    "app/views/large/contestFile.scala.html" -> "Messages(full.resolution) with numbers (resolution, megapixels)",
    "app/views/large/fullSizeUrl.scala.html" -> "Messages(full.resolution) with numbers (resolution, megapixels)",
    "app/views/large/navigationButtons.scala.html" -> "titles: Messages texts with constant key hints (&lt;Left&gt;)",
    "app/views/large/fileKeyboardNav.scala.html" -> "an empty default",
    "app/views/main.scala.html" -> "empty defaults",
    "app/views/mainAdmin.scala.html" -> "empty defaults",
    "app/views/navbar.scala.html" -> "empty defaults",
    "public/javascripts/cut-list.js" ->
      "the cut box from the same-origin cut list (RoundController.cutList): a Twirl fragment, escaped; only a 2xx text/html answer",
    "app/views/pageLinks.scala.html" -> "constant entities (&laquo; &lsaquo; &rsaquo; &raquo;)",
    "public/javascripts/tile-loader.js" -> TileLoaderSink
  )

  /** `Html(` not preceded by a name part or a dot (`Accepts.Html()`, `setHtml(`), its full name
    * `play.twirl.api.Html(` (the generated Twirl sources are outside the full-names wart, and
    * templates do write full names), `Html.apply` (or infix) and `HtmlFormat.raw`.
    */
  private val TwirlRaw = """(?<![\w.])Html\(|\btwirl\.api\.Html\s*\(|\bHtml(?:\s*\.\s*|\s+)apply\b|HtmlFormat\.raw""".r
  private val DomRaw =
    """\.innerHTML\b|\.outerHTML\b|\.html\(|insertAdjacentHTML|document\.write|parseFromString|createContextualFragment""".r

  private def sinksIn(app: Seq[SourceScan.Source], js: Seq[SourceScan.Source]): Set[String] =
    (SourceScan.hits(app, TwirlRaw) ++
      SourceScan.hits(js.filterNot(s => Vendored.exists(v => s.path.endsWith("/" + v))), DomRaw)).keySet

  /** One planted file per text, under `folder` with `suffix`. */
  private def planted(folder: String, suffix: String)(texts: Seq[String]): Seq[SourceScan.Source] =
    texts.zipWithIndex.map { case (t, i) => SourceScan.Source(s"$folder/t$i$suffix", t) }

  private def app(texts: Seq[String]) = planted("app/views", ".scala.html")(texts)
  private def js(texts: Seq[String]) = planted("public/javascripts", ".js")(texts)

  private lazy val sinks: Set[String] =
    sinksIn(SourceScan.files("app", ".scala", ".html"), SourceScan.files("public/javascripts", ".js"))

  "raw HTML sinks" should {
    "be only in the reviewed files" in {
      (sinks -- Allowed.keySet) must beEmpty
    }

    "be found by the scan in every reviewed file (it is not vacuous)" in {
      (Allowed.keySet -- sinks) aka "reviewed files where the scan finds no sink" must beEmpty
    }

    "be flagged in each form, and not in a name that only ends in Html (it is not vacuous)" in {
      val twirl = Seq("@Html(text)", "HtmlFormat.raw(text)", "@play.twirl.api.Html(text)",
        "_root_.play.twirl.api.Html(text)", "Html.apply(text)", "@{ Html apply text }")
      val dom = Seq(
        "el.innerHTML = text", "el.outerHTML = text", "$(el).html(text)", "el.insertAdjacentHTML('beforeend', text)",
        "document.write(text)", "new DOMParser().parseFromString(text, 'text/html')",
        "range.createContextualFragment(text)")
      (sinksIn(app(twirl), Nil) === app(twirl).map(_.path).toSet) and
        (sinksIn(Nil, js(dom)) === js(dom).map(_.path).toSet) and
        (sinksIn(app(Seq("Accepts.Html()", "builder.setHtml(text)")), Nil) must beEmpty) and
        (sinksIn(Nil,
          Vendored.toSeq.map(v => SourceScan.Source(s"public/javascripts/$v", "el.innerHTML = text"))) must beEmpty)
    }
  }
}
