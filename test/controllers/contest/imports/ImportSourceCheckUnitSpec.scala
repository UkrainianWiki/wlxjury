package controllers
package contest.imports

import controllers.ImageController.{
  BothExist,
  Checked,
  NoSuchName,
  SourceOutcome,
  UnknownAction,
  UnknownChoice,
  Unreachable
}
import org.specs2.mutable.Specification
import services.imports.NameProbe

import java.util.concurrent.TimeoutException
import scala.collection.mutable.Buffer
import scala.util.{Failure, Success, Try}

/** The files page's check of a source name ([[ImageController.sourceOutcome]], support diagnostics plan DG11),
  * as a value: which sends ask Commons, what each answer imports or shows, the form's choice of page or
  * category, and the actions it refuses. No app; Commons is a map of names. The request's wiring, its refusals
  * and its log line: [[ImportSourceCheckSpec]].
  */
class ImportSourceCheckUnitSpec extends Specification {
  sequential

  private val names = Map(
    "Only a page" -> NameProbe(page = true, category = false),
    "Only a category" -> NameProbe(page = false, category = true, categoryFiles = 12),
    "Both" -> NameProbe(page = true, category = true, categoryFiles = 1234, pageFiles = Some(500),
      pageFilesCapped = true),
    "Both uncapped" -> NameProbe(page = true, category = true, categoryFiles = 7, pageFiles = Some(3))
  )

  /** A Commons of [[names]] (any other name is neither), failing every probe with `failure`. */
  private final class Probe(failure: Option[Throwable] = None) {
    val asked = Buffer.empty[(String, Boolean)]

    def apply(name: String, countPageFiles: Boolean): Try[NameProbe] = {
      asked += name -> countPageFiles
      failure.fold[Try[NameProbe]] {
        val found = names.getOrElse(name, NameProbe(page = false, category = false))
        // as Commons does: the page's files are counted only when asked for
        Success(if (countPageFiles) found else found.copy(pageFiles = None, pageFilesCapped = false))
      }(Failure(_))
    }
  }

  /** The outcome of a send of `source` (by default an import with no pasted list), and what Commons was asked. */
  private def check(source: String, list: String = "", action: String = "import.files",
      sourceAs: Option[String] = None, sourceFor: Option[String] = None,
      probe: Probe = new Probe()): (SourceOutcome, Seq[(String, Boolean)]) = {
    val outcome = ImageController.sourceOutcome(source, list, action, sourceAs, sourceFor)(probe.apply)
    (outcome, probe.asked.toSeq)
  }

  "a source the send doesn't read as a name" should {

    "be taken as typed, Commons not asked: a prefixed source, for an import and an update" in {
      forall(Seq("Category:Images from Nepal", "Template:Monument Nepal", "Commons:Wiki Loves Monuments 2026/Winners",
        "category:lower case", "File:Nepal 1.jpg", "Talk:Something")) { source =>
        (check(source) === (Checked(source) -> Nil)) and
          (check(source, action = "update.monuments") === (Checked(source) -> Nil))
      }
    }

    "be taken as typed, Commons not asked: a blank source" in {
      (check("") === (Checked("") -> Nil)) and (check("   ") === (Checked("   ") -> Nil))
    }

    "be taken as typed when an import has a pasted list, a name of nothing too" in {
      check("Wiki Loves Mistakes", list = "File:Nepal 1.jpg") === (Checked("Wiki Loves Mistakes") -> Nil)
    }
  }

  "an action that the form doesn't offer (neither of its buttons)" should {
    "be refused, Commons not asked, for a name, a prefixed source and a pasted list alike" in {
      forall(Seq("something.else", "", "Import.files", "update.monuments ")) { action =>
        (check("Wiki Loves Mistakes", action = action) === (UnknownAction -> Nil)) and
          (check("Category:Nepal", action = action) === (UnknownAction -> Nil)) and
          (check("Wiki Loves Mistakes", list = "File:Nepal 1.jpg", action = action) === (UnknownAction -> Nil))
      }
    }
  }

  "a name without a namespace prefix that the send reads" should {

    "be asked about, trimmed, for an import with no list or a list naming no file, and for any update" in {
      (check("Wiki Loves Mistakes")._2 === Seq("Wiki Loves Mistakes" -> true)) and
        (check(" Wiki Loves Mistakes ", list = "  \n ")._2 === Seq("Wiki Loves Mistakes" -> true)) and
        (check("Wiki Loves Mistakes", list = "File:Nepal 1.jpg", action = "update.monuments")._2 ===
          Seq("Wiki Loves Mistakes" -> true))
    }

    "be the page when only the page exists, kept as typed" in {
      (check("Only a page")._1 === Checked("Only a page")) and
        (check(" Only a page ")._1 === Checked(" Only a page "))
    }

    "be its category when only the category exists" in {
      (check("Only a category")._1 === Checked("Category:Only a category")) and
        (check(" Only a category ")._1 === Checked("Category:Only a category")) and
        (check("Only a category", action = "update.monuments")._1 === Checked("Category:Only a category"))
    }

    "be refused when neither exists, by its trimmed name" in {
      (check(" Wiki Loves Mistakes ")._1 === NoSuchName("Wiki Loves Mistakes")) and
        (check("Wiki Loves Mistakes", action = "update.monuments")._1 === NoSuchName("Wiki Loves Mistakes"))
    }

    "be asked about with both counts when both exist and no choice is made" in {
      (check("Both") === (BothExist("Both", 1234, 500, pageFilesCapped = true) -> Seq("Both" -> true))) and
        (check("Both uncapped")._1 === BothExist("Both uncapped", 7, 3, pageFilesCapped = false))
    }

    "be said to be unreachable when Commons fails, choice or not" in {
      val down = Some(new TimeoutException("Commons is slow"))
      (check(" Only a category ", probe = new Probe(down)) ===
        (Unreachable("Only a category") -> Seq("Only a category" -> true))) and
        (check("Both", sourceAs = Some("page"), sourceFor = Some("Both"), probe = new Probe(down)) ===
          (Unreachable("Both") -> Seq("Both" -> false)))
    }
  }

  "the form's choice of page or category" should {

    "pick what both are read as, the page's files not counted" in {
      (check("Both", sourceAs = Some("page"), sourceFor = Some("Both")) ===
        (Checked("Both") -> Seq("Both" -> false))) and
        (check("Both", sourceAs = Some("category"), sourceFor = Some("Both")) ===
          (Checked("Category:Both") -> Seq("Both" -> false)))
    }

    "count for the name it was given for, both trimmed" in {
      check(" Both ", sourceAs = Some("page"), sourceFor = Some(" Both ")) ===
        (Checked(" Both ") -> Seq("Both" -> false))
    }

    "be asked again, with the counts, when given for another name" in {
      check("Both", sourceAs = Some("page"), sourceFor = Some("Other")) ===
        (BothExist("Both", 1234, 500, pageFilesCapped = true) -> Seq("Both" -> true))
    }

    "be asked again, with the counts, when given for no name" in {
      check("Both", sourceAs = Some("page")) ===
        (BothExist("Both", 1234, 500, pageFilesCapped = true) -> Seq("Both" -> true))
    }

    "never pick what Commons doesn't have: a page for a category-only name, nor anything for a name of nothing" in {
      (check("Only a category", sourceAs = Some("page"), sourceFor = Some("Only a category"))._1 ===
        Checked("Category:Only a category")) and
        (check("Only a page", sourceAs = Some("category"), sourceFor = Some("Only a page"))._1 ===
          Checked("Only a page")) and
        (check("Wiki Loves Mistakes", sourceAs = Some("page"), sourceFor = Some("Wiki Loves Mistakes"))._1 ===
          NoSuchName("Wiki Loves Mistakes"))
    }

    "be refused, Commons not asked, when it is neither the page nor the category" in {
      (check("Both", sourceAs = Some("both"), sourceFor = Some("Both")) === (UnknownChoice("Both") -> Nil)) and
        (check(" Only a page ", sourceAs = Some("Page"), sourceFor = Some("Only a page")) ===
          (UnknownChoice("Only a page") -> Nil))
    }

    "never skip the check" in {
      check("Only a category", sourceAs = Some("page"), sourceFor = Some("Only a category"))._2 ===
        Seq("Only a category" -> false)
    }
  }

  "the both-exist choice's page count" should {
    "show a capped count with a plus" in {
      (BothExist("Both", 1234, 500, pageFilesCapped = true).pageFilesText === "500+") and
        (BothExist("Both", 7, 3, pageFilesCapped = false).pageFilesText === "3")
    }
  }
}
