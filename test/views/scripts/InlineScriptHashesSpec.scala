package views
package scripts

import play.api.i18n.{Lang, Messages}
import play.api.mvc.{Flash, RequestHeader}
import play.api.test.CSRFTokenHelper._
import play.api.test.{FakeRequest, Helpers}
import play.twirl.api.Html
import security.ProductionFilters
import testkit.AppSpec

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.Base64

/** The inline scripts that the content security policy allows by their SHA-256
  * (conf/application.conf's `play.filters.csp.directives.script-src`): the layout's theme script
  * and the large views' section restore (views.scripts.NoInlineScriptsSpec lists why they stay inline).
  * This renders the
  * pages that hold them, each in several states (its texts, who is signed in), hashes each inline script as a
  * browser does and checks that its hash is in the policy, that a page's states render the same scripts (a script
  * Twirl writes into would otherwise give a hash of one fixture only), and that the policy has no hash that no page
  * renders. Any change to a script's text fails here until its new hash replaces the old one.
  *
  * A browser hashes a script's text as parsed: HTML parsing turns CRLF and CR into LF. The
  * templates are checked out with LF everywhere (.gitattributes), so Windows and Linux builds
  * render the same bytes anyway.
  */
class InlineScriptHashesSpec extends AppSpec {

  private val scriptSrc: Seq[String] = ProductionFilters.cspDirectives.getOrElse("script-src", Nil)

  private val Script = """(?is)<script\b([^>]*)>(.*?)</script>""".r
  private val Src = """(?i)(?<![\w-])src\s*=""".r
  private val Json = """(?i)(?<![\w-])type\s*=\s*["']application/json["']""".r

  /** The text of each script element in `html` that a browser runs from the page itself: no
    * `src`, and not a JSON data block.
    */
  private def inlineScripts(html: String): Seq[String] =
    Script.findAllMatchIn(html).toSeq
      .filter(m => Src.findFirstIn(m.group(1)).isEmpty && Json.findFirstIn(m.group(1)).isEmpty)
      .map(_.group(2))

  /** The CSP source expression for `script`, as a browser computes it. */
  private def hash(script: String): String = {
    val parsed = script.replace("\r\n", "\n").replace('\r', '\n')
    "'sha256-" + Base64.getEncoder.encodeToString(
      MessageDigest.getInstance("SHA-256").digest(parsed.getBytes(UTF_8))) + "'"
  }

  private val stub: Messages = Helpers.stubMessagesApi().preferred(Seq(Lang("en")))
  private val real: Messages = LargeViewRenders.realMessages

  /** The layout alone, and around a page signed out and signed in (main), in `texts`. */
  private def layoutPages(texts: Messages): Seq[(String, String)] = {
    implicit val request: RequestHeader = FakeRequest("GET", "/").withCSRFToken
    implicit val messages: Messages = texts
    implicit val flash: Flash = Flash()
    val juror = LargeViewRenders.juror
    Seq(
      "layout" -> contentAsString(views.html.layout("A title")(Html(""))(Html("<p>body</p>"))),
      "signed out" -> contentAsString(views.html.main("gallery")(Html(""))),
      "signed in" -> contentAsString(views.html.main("gallery", juror, juror.getId)(Html("")))
    )
  }

  private lazy val layout: String = layoutPages(stub).head._2

  /** Each page that holds an inline script, in several states: stub messages (the keys) and the English texts, and
    * the layout signed out and in, a round's large view as a juror and as an organiser. A script whose text Twirl
    * writes from these would hash differently in two of them, a hash valid for one fixture only.
    */
  private lazy val pageStates: Seq[(String, Seq[(String, String)])] = {
    import LargeViewRenders._
    Seq(
      "layout" -> (layoutPages(stub).map { case (s, p) => s"$s, keys" -> p } ++
        layoutPages(real).map { case (s, p) => s"$s, English" -> p }),
      "large (binary)" -> Seq(
        "juror, keys" -> large(binaryRound, middle),
        "juror, English" -> large(binaryRound, middle, texts = Some(real)),
        "organizer, English" -> large(binaryRound, middle, user = organizer, texts = Some(real))),
      "large (rated)" -> Seq(
        "juror, keys" -> large(ratedRound, middle),
        "juror, English" -> large(ratedRound, middle, texts = Some(real)),
        "organizer, English" -> large(ratedRound, middle, user = organizer, texts = Some(real))),
      "contest file" -> Seq(
        "keys" -> contestFile(middle),
        "English" -> contestFile(middle, texts = Some(real)))
    )
  }

  private lazy val pages: Seq[(String, String)] =
    pageStates.flatMap { case (page, states) => states.map { case (state, html) => s"$page ($state)" -> html } }

  "the content security policy's script-src" should {
    "allow scripts from this host and inline ones by hash only" in {
      scriptSrc must contain("'self'")
      scriptSrc.filterNot(_ == "'self'") must contain(beMatching("'sha256-[A-Za-z0-9+/]{43}='")).forall
    }

    "list the hash of every inline script that the layout and the large views render" in {
      forall(pages) { case (name, html) =>
        val scripts = inlineScripts(html)
        scripts must not(beEmpty)
        forall(scripts) { script =>
          (scriptSrc must contain(hash(script)))
            .updateMessage(_ =>
              s"$name renders an inline script whose hash ${hash(script)} isn't in " +
                s"conf/application.conf's script-src: ${script.trim.take(80)}")
        }
      }
    }

    "list no hash that no page renders" in {
      val rendered = pages.flatMap { case (_, html) => inlineScripts(html) }.map(hash).toSet
      scriptSrc.filter(_.startsWith("'sha256-")).toSet must_== rendered
    }

    "match each script to its page: the theme script on every page, the restore in both large views" in {
      val theme = inlineScripts(layout).map(hash)
      theme must haveSize(1)
      val restore =
        inlineScripts(LargeViewRenders.contestFile(LargeViewRenders.middle)).map(hash).filterNot(theme.contains)
      restore must haveSize(1)
      forall(pages) { case (_, html) => inlineScripts(html).map(hash) must contain(theme.head) }
      forall(pages.filterNot(_._1.startsWith("layout"))) { case (_, html) =>
        inlineScripts(html).map(hash) must contain(restore.head)
      }
    }
  }

  "each page's inline scripts" should {
    "be the same in every state of the page: its texts, who is signed in" in {
      forall(pageStates) { case (page, states) =>
        val hashes = states.map { case (state, html) => state -> inlineScripts(html).map(hash) }
        (states.size must be_>=(2)) and
          (hashes.map(_._2).distinct aka s"$page's inline scripts' hashes by state: $hashes" must haveSize(1))
      }
    }
  }

  "the hash" should {
    "be a browser's, over the parsed text (line ends as LF)" in {
      // the example of the CSP spec's hash-source: sha256 of "alert('Hello, world.');"
      hash("alert('Hello, world.');") must_== "'sha256-qznLcsROx4GACP2dm0UCKCzCG+HiZ1guq6ZZDob/Tng='"
      hash("a\r\nb") must_== hash("a\nb")
    }
  }
}
