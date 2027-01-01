package views
package large

import db.scalikejdbc.Round
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, Element}
import org.specs2.mutable.Specification
import org.specs2.specification.core.Fragment

import scala.jdk.CollectionConverters._

/** Every URL a large view votes or moves to is a path on the page's own origin, never an
  * absolute http:// URL: behind production HTTPS a vote form posted to http:// is redirected
  * to https as a GET, and the vote is lost (fixed in c4a6c6b1, where the keys' URLs were
  * built with `Call.absoluteURL(false)`). Rendered as served at https://jury.example, so a
  * URL built from the request shows the host. No database or Play app.
  */
class LargeViewUrlsSpec extends Specification {
  sequential

  import LargeViewRenders._

  private val VoteAction = "controllers.LargeViewController.rateByPageId"

  /** What a rendered large view votes and moves to. */
  private final case class Urls(
      keyVotes: Seq[String],
      ratyVotePrefixes: Seq[String],
      dataVoteUrls: Seq[String],
      locations: Seq[String],
      hrefs: Seq[(Element, String)],
      formActions: Seq[String],
      doc: Document,
      html: String
  ) {

    /** The votes, with a sample score for the stars'. */
    def votes: Seq[String] = keyVotes ++ dataVoteUrls ++ ratyVotePrefixes.map(_ + "3?sort=rate")
  }

  /** The values of `el`'s attributes whose names start with `prefix`, in their order. */
  private def attributes(el: Element, prefix: String): Seq[String] =
    Option(el).toSeq.flatMap(_.attributes.asScala.toSeq).filter(_.getKey.startsWith(prefix)).map(_.getValue)

  private def urls(html: String): Urls = {
    val doc = Jsoup.parse(html)
    // large-keys.js's keys and large-stars.js's stars read their paths from these attributes
    val keys = doc.getElementById("large-keys")
    Urls(
      keyVotes = attributes(keys, "data-vote-key-"),
      ratyVotePrefixes = doc.select(".large-stars[data-vote-prefix]").asScala.map(_.attr("data-vote-prefix")).toSeq,
      dataVoteUrls = doc.select("[data-vote-url]").asScala.map(_.attr("data-vote-url")).toSeq,
      locations = attributes(keys, "data-key-"),
      hrefs = doc.select("a[href]").asScala.map(a => a -> a.attr("href")).toSeq,
      formActions = doc.select("form[action]").asScala.map(_.attr("action")).toSeq,
      doc = doc,
      html = html
    )
  }

  /** A path on this origin: not absolute, not protocol-relative. */
  private def isPath(url: String) = url.startsWith("/") && !url.startsWith("//")

  /** A link is "#", a path, or an https link elsewhere (Commons, Wikimedia's images). */
  private def isFineHref(href: String) =
    href == "#" || isPath(href) ||
      href.startsWith("https://") && !href.startsWith(s"https://$Host")

  /** The round views' Up / Down buttons (navigationButtons.scala.html), still absolute: see
    * the pending example below.
    */
  private def isUpDownButton(a: Element) =
    (a.attr("data-nav") == "up" || a.attr("data-nav") == "down") &&
      a.parents().asScala.exists(_.hasClass("large-nav"))

  private def checkCommon(u: Urls, roundView: Boolean) = {
    // no absolute URL is voted or moved to, in an attribute; and no script holds one: the
    // body's only inline script restores the side sections
    """(data-vote-url|data-key-[a-z]+|data-vote-key-[a-z0-9]+|data-vote-prefix)=['"](https?:)?//[^'"]*""".r
      .findAllIn(u.html).toSeq must beEmpty
    u.doc.select("body script:not([src])").asScala.map(_.data().trim)
      .filterNot(_ == "if (window.wlxLargeSections) wlxLargeSections.restore(document);") must beEmpty
    (u.votes ++ u.locations ++ u.formActions).filterNot(isPath) must beEmpty
    u.hrefs.filterNot { case (a, _) => roundView && isUpDownButton(a) }.map(_._2).filterNot(isFineHref).map(h =>
      s"'$h'") must beEmpty

    // a vote routes as a POST to the vote action; a GET of it doesn't vote
    u.votes.map(v => v -> AppRoutes.actionFor("POST", v)).filterNot(_._2.contains(VoteAction)) must beEmpty
    u.votes.map(v => v -> AppRoutes.actionFor("GET", v)).filter(_._2.contains(VoteAction)) must beEmpty
    // a move routes as a GET
    (u.locations ++ u.hrefs.map(_._2).filter(isPath))
      .map(l => l -> AppRoutes.actionFor("GET", l)).filter(_._2.isEmpty) must beEmpty
  }

  private def checkVoteForm(u: Urls, readOnly: Boolean) =
    if (readOnly) {
      u.doc.select("#vote-form").size must_== 0
      u.votes must beEmpty
    } else {
      val forms = u.doc.select("form#vote-form").asScala
      forms must haveSize(1)
      forms.head.attr("method") must_== "post"
      forms.head.hasAttr("action") must beFalse
      forms.head.select("input[type=hidden][name=csrfToken]").attr("value") must not(beEmpty[String])
    }

  private val indices = Seq(0, middle, fileCount - 1)
  // the juror's rates: rated in, at the first; rated out, at the last; none in the middle
  private val binaryRates = Map(0 -> 1, (fileCount - 1) -> -1)

  "a round's large view" should {

    for {
      (roundName, round) <- Seq("binary" -> binaryRound, "rated" -> ratedRound, "criteria" -> criteriaRound)
      index <- indices
    } {
      val rated = if (round.isBinary) binaryRates else Map(0 -> 4)
      val navCount = 5 + (if (index > 0) 1 else 0) + (if (index < fileCount - 1) 1 else 0)

      s"vote and move by paths in the juror's own $roundName view at index $index" in {
        val u = urls(large(round, index, rated = rated))
        checkCommon(u, roundView = true)
        checkVoteForm(u, readOnly = false)
        u.locations must haveSize(navCount)
        if (round.isBinary) {
          // Space to select an unselected file, Del to reject one not rejected
          val expected = (if (index == 0) Nil else Seq(1)) ++ (if (index == fileCount - 1) Nil else Seq(-1))
          u.keyVotes must_== expected.map(s => s"/large/round/1/pageid/${pageIdAt(index)}/select/$s?sort=rate")
          // the buttons: always ✓ then ✗, the file's vote pressed and undoing it (rate 0)
          val buttons = Seq(if (index == 0) 0 else 1, if (index == fileCount - 1) 0 else -1)
          u.dataVoteUrls must_== buttons.map(s => s"/large/round/1/pageid/${pageIdAt(index)}/select/$s?sort=rate")
        } else if (round.hasCriteria) {
          // no digit keys: they voted the file's own rate, which overwrote the sum of its
          // criteria (the server refuses it now); a criterion is voted by its stars
          u.keyVotes must beEmpty
        } else {
          u.keyVotes must_== (0 to 5).map(s => s"/large/round/1/pageid/${pageIdAt(index)}/select/$s?sort=rate")
        }
        if (!round.isBinary) {
          // the stars of each of the two criteria, or the file's own (the inline script before
          // large-stars.js also set up the file's own stars in a criteria round, which has none)
          u.ratyVotePrefixes must haveSize(if (round.hasCriteria) 2 else 1)
          if (round.hasCriteria)
            u.doc.select(".large-stars[data-vote-query]").asScala.map(_.attr("data-vote-query")).toSeq must_==
              Seq(1, 2).map(c => s"?sort=rate&criteria=$c")
          u.ratyVotePrefixes.head must_== s"/large/round/1/pageid/${pageIdAt(index)}/select/"
        }
        success
      }

      s"only move, by paths, in another juror's $roundName view at index $index" in {
        val u = urls(large(round, index, asUserId = otherJurorId))
        checkCommon(u, roundView = true)
        checkVoteForm(u, readOnly = true)
        u.locations must haveSize(navCount)
        u.keyVotes must beEmpty
        u.ratyVotePrefixes must beEmpty
      }

      s"only move, by paths, in the juror's own $roundName view of a closed round at index $index" in {
        val u = urls(large(round.copy(active = false), index, rated = rated))
        checkCommon(u, roundView = true)
        checkVoteForm(u, readOnly = true)
        u.locations must haveSize(navCount)
      }
    }

    "keep the module and rate filter in its key URLs, as paths" in {
      val u = urls(large(ratedRound, middle, module = "byrate", rate = Some(1)))
      checkCommon(u, roundView = true)
      u.keyVotes must not(beEmpty)
      u.keyVotes.forall(_.contains("module=byrate&filter=selected")) must beTrue
      u.locations.filter(_.startsWith("/large/")).forall(_.contains("module=byrate&filter=selected")) must beTrue
      // back to the gallery by rate, in the same list
      u.locations.filter(_.startsWith("/byrate/")) must haveSize(1)
      u.locations.filter(_.startsWith("/byrate/")).forall(_.contains("filter=selected")) must beTrue
    }

    "keep a rated round's Unrated tab in every link, which it lost before" in {
      // the gallery's tile opened the large view without the filter, and Esc went back to all
      // the files by rate (98a8a79e:docs/plans/2026-10-27-gallery-position-and-sorting.md, A)
      val u = urls(large(ratedRound, middle, rate = Some(0)))
      val moves = u.locations ++ u.hrefs.collect { case (a, href) if isUpDownButton(a) => href }
      moves must not(beEmpty)
      moves.filterNot(_.contains("filter=unrated")) must beEmpty
      u.keyVotes.filterNot(_.contains("filter=unrated")) must beEmpty
      u.html must contain("/gallery/round/1/user/1/region/all/pageid/107?filter=unrated&amp;sort=rate#file-107")
    }

    "link the previous and next files by paths, not http:// URLs" in {
      // navigationButtons.scala.html's Up / Down buttons: with Call.absoluteURL(false) a click
      // behind HTTPS went to http:// and was redirected
      val u = urls(large(binaryRound, middle))
      val upDown = u.hrefs.collect { case (a, href) if isUpDownButton(a) => href }
      upDown must not(beEmpty)
      upDown.filterNot(isPath) must beEmpty
    }
  }

  "a contest file's large view" should {
    Fragment.foreach(indices) { index =>
      s"move by paths, with no vote form, at index $index" in {
        val u = urls(contestFile(index))
        checkCommon(u, roundView = false)
        checkVoteForm(u, readOnly = true)
        u.locations must haveSize(5 + (if (index > 0) 1 else 0) + (if (index < fileCount - 1) 1 else 0))
        u.locations.filter(_.startsWith("/contest/1/files/")) must not(beEmpty)
      }
    }

    // the round's large view's row (main.css .large-nav): each button its own border, not a
    // Bootstrap button group's shared ones
    Fragment.foreach(Seq("contest file", "round")) { name =>
      s"have the round view's button row, not a button group, in the $name view" in {
        val doc = Jsoup.parse(if (name == "round") large(binaryRound, middle) else contestFile(middle))
        (doc.select(".large-nav").size === 1) and (doc.select(
          ".large-nav.btn-group, .large-nav .btn-group").size === 0) and
          (doc.select(".large-nav > a.btn[data-nav]").size === 3)
      }
    }
  }
}
