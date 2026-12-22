package controllers
package round.edit

import controllers.RoundFormErrors.{Item, Shown}
import org.specs2.mutable.Specification
import play.api.data.Forms
import play.api.data.Forms.single
import play.api.data.{Form, FormError}
import play.api.i18n.Messages.{UrlMessageSource, parse}
import play.api.i18n.{DefaultMessagesApi, Lang, MessagesImpl}

import java.nio.file.Paths

/** [[RoundFormErrors]] without a database or an app: which field a refused round form's error is shown at (a form-level
  * error moved to its field by its message key, the old rejection and rating fields to the visible ones), which
  * section it opens, each field's label and the element its summary line links to, which fields the page shows, and
  * the summary's lines (the form's order, each once, linked only to a field the page shows). The expected keys, labels
  * and anchors are stated here; the keys are checked against the four `conf/messages.*` files. That the controllers
  * and templates use it (one check per call site): `RoundFormRefusalSpec` (the save's refusal, its log line, a field
  * the page doesn't show, the step-3 fields of a round being set up, Media filtering), `RoundSourcePreviewReadSpec`
  * (Which files' refusal, its log line), `RoundExcludeRoundsFormSpec` (a section's summary of a round given out),
  * `RoundDetailsSpec` (a new round's texts, listed unlinked), and `RoundJurorsPageSpec`, `RoundSetupWizardSpec` and
  * `RoundReviewJurorsReapplyPageSpec` (the jurors forms' summaries).
  */
class RoundFormErrorsUnitSpec extends Specification {
  sequential

  /** A form-level error's message key and the field the form shows it at. */
  private val KeyToField: Seq[(String, String)] = Seq(
    "error.category.first.required" -> "source",
    "error.category.second.required" -> "excludeCategory",
    "error.previous.rounds.mixed.type" -> "previousRound",
    "error.rejected.by.count.missing" -> "rejectionFilter",
    "error.rejected.by.without.mode" -> "rejectionFilter",
    "error.rejected.by.no.source" -> "rejectionFilter",
    "error.worst.mark.rated.only" -> "worstMark",
    "files.list.unreadable" -> "fileList",
    "round.source.mode.required" -> "sourceMode",
    "round.source.all.category" -> "sourceMode",
    "round.source.list.required" -> "sourceFileList",
    "round.source.list.too.long" -> "sourceFileList",
    "round.source.list.unused" -> "sourceFileList",
    "round.source.commons_category.category.required" -> "source",
    "round.source.previous.unused" -> "previousRound",
    "error.criteria.rated.only" -> "criteria",
    "error.criteria.count" -> "criteria",
    "error.criteria.distinct" -> "criteria",
    "error.criteria.unknown" -> "criteria",
    "criteria.locked" -> "criteria",
    "error.exclude.rounds.self" -> "excludeRounds",
    "error.exclude.rounds.other" -> "excludeRounds",
    "error.exclude.rounds.previous" -> "excludeRounds",
    "error.exclude.rounds.busy" -> "excludeRounds",
    "error.exclude.rounds.missing" -> "excludeRounds"
  )

  /** Form-level errors that stay at the top: a round leaving out this one's files is being filled, and a previous
    * round being rebalanced, are about another round; a key of no field.
    */
  private val TopOnly: Seq[String] =
    Seq("error.exclude.rounds.excluder.busy", "error.previous.round.rebalancing", "error.required", "no.such.key")

  /** Each field the form labels, and its label's key (`excludeCategory`'s depends on the choice: below). */
  private val Labels: Seq[(String, String)] = Seq(
    "name" -> "round.name.optional",
    "trackLabel" -> "round.track.label",
    "directions" -> "round.directions.label",
    "coordinatorNote" -> "round.coordinator.note.label",
    "deadline" -> "round.deadline.field",
    "uploadRule" -> "round.upload.heading",
    "uploadFirstDay" -> "round.upload.first.day",
    "uploadLastDay" -> "round.upload.last.day",
    "previousRound" -> "previous.round",
    "minJurors" -> "selected.by.at.least.x.jurors",
    "topBinaryOrder" -> "top.images.binary.order",
    "rejectionFilter" -> "rejected.by.mode",
    "minAvgRate" -> "average.file.rating.is.at.least",
    "topImages" -> "top.images",
    "excludeRounds" -> "exclude.rounds",
    "mediaType" -> "media.type",
    "source" -> "category.only",
    "categoryCombine" -> "category.combine",
    "categoryClause" -> "category.combine",
    "regions" -> "regions",
    "monumentIds" -> "monument.ids.comma.separated",
    "minMpx" -> "minimum.megapixels",
    "minSize" -> "minimum.megabytes",
    "specialNomination" -> "special.nomination",
    "excludeCoi" -> "coi.exclude",
    "fileList" -> "add.files.list",
    "sourceMode" -> "round.source.heading",
    "sourceFileList" -> "round.source.list.input",
    "distribution" -> "file.distribution",
    "voteType" -> "round.vote.type",
    "rates" -> "round.vote.type",
    "maxRate" -> "round.max.rate",
    "averageRule" -> "round.average.rule",
    "worstMark" -> "round.worst.mark",
    "criteria" -> "criteria",
    "listToContestConfirmed" -> "round.to.contest",
    "categoryToContestConfirmed" -> "round.to.contest",
    "extrasToContestConfirmed" -> "round.to.contest"
  )

  /** The second category box's label by the choice under "More category options" (none, or one that is no choice:
    * "leave out").
    */
  private val SecondBox: Seq[(Option[String], String)] = Seq(None -> "category.leave.out",
    Some("minus") -> "category.leave.out", Some("and") -> "category.also.in", Some("or") -> "category.or.in",
    Some("xor") -> "category.leave.out")

  /** The labelled fields whose line links elsewhere than their own row (`<field>_field`). */
  private val OtherAnchors: Map[String, String] = Map("criteria" -> "round-criteria",
    "categoryCombine" -> "category-more_field", "categoryClause" -> "category-more_field",
    "worstMark" -> "round-worst-mark", "minAvgRate" -> "topImages_field", "rates" -> "voteType_field")

  /** The form's fields it never labels nor links (hidden inputs). */
  private val Hidden: Seq[String] = Seq("id", "contest", "number", "roles", "jurors", "")

  private val MediaFilteringFields = Seq("previousRound", "minJurors", "topBinaryOrder", "rejectionFilter",
    "minAvgRate", "topImages", "excludeRounds", "mediaType", "source", "excludeCategory", "categoryCombine",
    "categoryClause", "regions", "monumentIds", "minMpx", "minSize", "specialNomination")

  /** What the page shows: `Shown`'s facts, and whether the form has a top N (the binary order's row needs it). */
  private val Facts = Seq("rounds", "regions", "nominations", "unrated", "setup", "givenOut", "noTopN")

  /** The facts each field is off the page by; a field not listed is always on it. */
  private val HiddenBy: Map[String, Set[String]] = {
    val rounds = Seq("previousRound", "minJurors", "rejectionFilter", "minAvgRate", "excludeRounds", "topImages")
      .map(_ -> Set("rounds"))
    val texts = Seq("directions", "coordinatorNote", "deadline").map(_ -> Set("setup", "givenOut"))
    val rating = Seq("voteType", "rates", "maxRate", "averageRule", "distribution").map(_ -> Set("setup"))
    (rounds ++ texts ++ rating ++ Seq("topBinaryOrder" -> Set("rounds", "noTopN"), "regions" -> Set("regions"),
      "monumentIds" -> Set("regions"), "specialNomination" -> Set("nominations"),
      "criteria" -> Set("unrated", "setup"), "worstMark" -> Set("unrated", "setup"))).toMap
      .withDefaultValue(Set.empty)
  }

  private val blank = Form(single("name" -> Forms.text))

  private def form(data: Map[String, String], errors: FormError*): Form[String] =
    blank.copy(data = data, errors = errors)

  private def withErrors(errors: FormError*): Form[String] = form(Map.empty, errors: _*)

  /** Everything on the page, except `off` (one of [[Facts]]). */
  private def page(off: Option[String] = None): (Shown, Form[String]) = {
    def is(fact: String) = off.contains(fact)
    (
      Shown(rounds = !is("rounds"), regions = !is("regions"), nominations = !is("nominations"), unrated = is("unrated"),
        setup = is("setup"), givenOut = is("givenOut")),
      form(if (is("noTopN")) Map.empty else Map("topImages" -> "5")))
  }

  /** The texts of a few keys, stated here: the summary's lines are these texts with their arguments. */
  private implicit val messages: MessagesImpl = MessagesImpl(Lang("en"),
    new DefaultMessagesApi(Map("en" -> Map(
      "error.min" -> "Must be at least {0}",
      "error.wiki.title.invalid" -> "That is not a valid Commons title",
      "error.category.first.required" -> "Enter a category in the first box",
      "error.exclude.rounds.excluder.busy" -> "Round {0} is being filled",
      "error.exclude.rounds.busy" -> "Round {0}, to leave out, is being distributed",
      "error.criteria.count" -> "Choose {0} to {1} criteria",
      "round.max.rate.range" -> "Enter {0} to {1}",
      "files.list.unreadable" -> "{0} lines name no file: {1}"
    ))))

  private val langs = Seq("en", "fr", "uk", "ru")

  private lazy val shipped: DefaultMessagesApi = new DefaultMessagesApi(langs.map { l =>
    l -> (parse(UrlMessageSource(Paths.get(s"conf/messages.$l").toUri.toURL), s"messages.$l") match {
      case Right(m)    => m
      case Left(error) => throw error
    })
  }.toMap)

  "a form-level error" should {

    "belong to the field its message key names" in {
      foreach(KeyToField) { case (key, field) => RoundFormErrors.fieldOfKey(key) must beSome(field) }
    }

    "stay at the top when it is about another round, or no field's" in {
      foreach(TopOnly)(key => RoundFormErrors.fieldOfKey(key) must beNone)
    }

    "be a message in every language" in {
      foreach(langs)(l => foreach(KeyToField.map(_._1))(key => shipped.isDefinedAt(key)(Lang(l)) must beTrue))
    }
  }

  "placing a refused form's errors" should {

    "move a form-level error to its field, keep the rest where they are, in the form's order, messages and arguments kept" in {
      val errors = Seq(
        FormError("", "error.category.first.required"),
        FormError("topImages", "error.min", Seq(1)),
        FormError("", "error.exclude.rounds.excluder.busy", Seq("3")),
        FormError("rejectedMode", "error.required"),
        FormError("rejectedBy", "error.number"),
        FormError("", Seq("error.criteria.count", "error.invalid"), Seq(2, 10)),
        FormError("criteria[2]", "error.number"),
        FormError("rates", "error.invalid"),
        FormError("excludeRounds[1]", "error.number"))
      val placed = RoundFormErrors.placed(withErrors(errors: _*)).errors
      (placed.map(_.key) === Seq("source", "topImages", "", "rejectionFilter", "rejectionFilter", "criteria",
        "criteria[2]", "voteType", "excludeRounds[1]")) and
        (placed.map(e => e.messages -> e.args) === errors.map(e => e.messages -> e.args))
    }

    "move each form-level error of a field by its key" in {
      foreach(KeyToField) { case (key, field) =>
        RoundFormErrors.placed(withErrors(FormError("", key))).errors.map(_.key) === Seq(field)
      }
    }

    "go by an error's first message key, as it is logged" in {
      (RoundFormErrors.placed(withErrors(FormError("", Seq("error.category.first.required", "no.such.key"))))
        .errors.map(_.key) === Seq("source")) and
        (RoundFormErrors.placed(withErrors(FormError("", Seq("no.such.key", "error.category.first.required"))))
          .errors.map(_.key) === Seq(""))
    }

    "give the same form when placed again" in {
      val once = RoundFormErrors.placed(withErrors(FormError("", "files.list.unreadable"),
        FormError("rejectedBy", "error.number"), FormError("rates", "error.invalid")))
      RoundFormErrors.placed(once) === once
    }

    "show an older client's rating in the vote type and the box, and nothing else of the data changed" in {
      def data(posted: (String, String)*) = RoundFormErrors.placed(form(posted.toMap)).data
      (data("rates" -> "10", "name" -> "Final") ===
        Map("rates" -> "10", "name" -> "Final", "voteType" -> "rated", "maxRate" -> "10")) and
        (data("rates" -> " 1 ") === Map("rates" -> " 1 ", "voteType" -> "binary")) and
        (data("rates" -> "0") === Map("rates" -> "0", "voteType" -> "comments")) and
        // the page's own fields win; a rates that is no rating, or none, adds nothing
        (data("rates" -> "10", "voteType" -> "binary") === Map("rates" -> "10", "voteType" -> "binary")) and
        (data("rates" -> "2") === Map("rates" -> "2")) and (data("rates" -> "x") === Map("rates" -> "x")) and
        (data("name" -> "Final") === Map("name" -> "Final"))
    }
  }

  "a section" should {

    "open Media filtering for an error at one of its fields, indexed or not, or a form-level one that belongs there" in {
      val fields = MediaFilteringFields ++ Seq("previousRound[0]", "excludeRounds[1]", "regions[0]")
      val keys = KeyToField.collect { case (key, field) if MediaFilteringFields.contains(field) => key }
      (foreach(fields)(f =>
        RoundFormErrors.inMediaFiltering(withErrors(FormError(f, "error.invalid"))) must beTrue)) and
        (foreach(keys)(k => RoundFormErrors.inMediaFiltering(withErrors(FormError("", k))) must beTrue)) and
        (foreach(Seq("rejectedMode", "rejectedBy"))(f =>
          RoundFormErrors.inMediaFiltering(withErrors(FormError(f, "error.number"))) must beTrue))
    }

    "keep Media filtering closed for the others" in {
      val others = Labels.map(_._1).filterNot(MediaFilteringFields.contains) ++ Hidden
      val keys = KeyToField.collect { case (key, field) if !MediaFilteringFields.contains(field) => key } ++ TopOnly
      (foreach(others)(f =>
        RoundFormErrors.inMediaFiltering(withErrors(FormError(f, "error.invalid"))) must beFalse)) and
        (foreach(keys)(k => RoundFormErrors.inMediaFiltering(withErrors(FormError("", k))) must beFalse)) and
        (RoundFormErrors.inMediaFiltering(withErrors()) must beFalse)
    }

    "open Add files for the list's error or an unreadable list, and nothing else" in {
      val opens = Seq(FormError("fileList", "error.maxLength"), FormError("", "files.list.unreadable", Seq(1, "x")))
      val not = Seq(FormError("sourceFileList", "round.source.list.required"),
        FormError("", "round.source.list.too.long"), FormError("fileListShown", "error.invalid"),
        FormError("", "no.such.key"))
      (foreach(opens)(e => RoundFormErrors.inAddFiles(withErrors(e)) must beTrue)) and
        (foreach(not)(e => RoundFormErrors.inAddFiles(withErrors(e)) must beFalse))
    }

    "open the criteria for a criterion's error, the criteria's, or a form-level one of the criteria; not the worst mark's" in {
      val criteriaKeys = KeyToField.collect { case (key, "criteria") => key }
      (foreach(Seq("criteria", "criteria[0]", "criteria[9]"))(f =>
        RoundFormErrors.inCriteria(withErrors(FormError(f, "error.number"))) must beTrue)) and
        (foreach(criteriaKeys)(k => RoundFormErrors.inCriteria(withErrors(FormError("", k))) must beTrue)) and
        (foreach(Seq(FormError("worstMark", "error.invalid"), FormError("", "error.worst.mark.rated.only"),
          FormError("criteriaShown", "error.invalid"), FormError("voteType", "error.required")))(
          e =>
            RoundFormErrors.inCriteria(withErrors(e)) must beFalse))
    }
  }

  "a field's label and link" should {

    "be its label's key and its row, an indexed field's its list's" in {
      foreach(Labels) { case (field, key) =>
        val anchor = OtherAnchors.getOrElse(field, s"${field}_field")
        (RoundFormErrors.labelKey(field, blank) must beSome(key)) and
          (RoundFormErrors.labelKey(s"$field[3]", blank) must beSome(key)) and
          (RoundFormErrors.anchor(field) must beSome(anchor)) and (RoundFormErrors.anchor(s"$field[3]") must beSome(
            anchor))
      }
    }

    "name the second category box by the choice it has" in {
      foreach(SecondBox) { case (choice, key) =>
        (RoundFormErrors.labelKey("excludeCategory", form(choice.map("categoryCombine" -> _).toMap)) must beSome(
          key)) and
          (RoundFormErrors.anchor("excludeCategory") must beSome("excludeCategory_field"))
      }
    }

    "be none for a hidden field" in {
      foreach(Hidden)(f => (RoundFormErrors.labelKey(f, blank) must beNone) and (RoundFormErrors.anchor(f) must beNone))
    }

    "be a message in every language" in {
      val keys = (Labels.map(_._2) ++ SecondBox.map(_._2)).distinct
      foreach(langs)(l => foreach(keys)(key => shipped.isDefinedAt(key)(Lang(l)) must beTrue))
    }
  }

  "the page" should {

    "show every field when it has every part" in {
      val (shown, f) = page()
      foreach(Labels.map(_._1) :+ "excludeCategory")(field => RoundFormErrors.onPage(field, f, shown) must beTrue)
    }

    "leave out each field by the facts it depends on, and only by those" in {
      foreach(Facts) { fact =>
        val (shown, f) = page(Some(fact))
        foreach(Labels.map(_._1) :+ "excludeCategory") { field =>
          (RoundFormErrors.onPage(field, f, shown) aka s"$field without $fact") must be_==(!HiddenBy(field)(fact))
        }
      }
    }

    "go by an indexed field's list" in {
      val (unrated, f) = page(Some("unrated"))
      val (noRounds, _) = page(Some("rounds"))
      (RoundFormErrors.onPage("criteria[2]", f, unrated) must beFalse) and
        (RoundFormErrors.onPage("previousRound[0]", f, noRounds) must beFalse) and
        (RoundFormErrors.onPage("previousRound[0]", f, page()._1) must beTrue)
    }

    "take an empty top N as none" in {
      RoundFormErrors.onPage("topBinaryOrder", form(Map("topImages" -> "")), page()._1) must beFalse
    }
  }

  "the summary's lines" should {

    "be every error in the form's order, each once, with its field's label, linked to it, and its text" in {
      val (shown, f) = page()
      val errors = Seq(
        FormError("topImages", "error.min", Seq(1)),
        FormError("source", "error.wiki.title.invalid"),
        FormError("", "error.category.first.required"),
        FormError("topImages", "error.min", Seq(1)),
        FormError("criteria[1]", "error.criteria.count", Seq(3, 10)),
        FormError("rates", "round.max.rate.range", Seq(3, 20)),
        FormError("", "error.exclude.rounds.busy", Seq("4")))
      RoundFormErrors.items(f.copy(errors = errors), shown) === Seq(
        Item(Some("top.images"), Some("topImages_field"), "Must be at least 1"),
        Item(Some("category.only"), Some("source_field"), "That is not a valid Commons title"),
        Item(Some("category.only"), Some("source_field"), "Enter a category in the first box"),
        Item(Some("criteria"), Some("round-criteria"), "Choose 3 to 10 criteria"),
        Item(Some("round.vote.type"), Some("voteType_field"), "Enter 3 to 20"),
        Item(Some("exclude.rounds"), Some("excludeRounds_field"), "Round 4, to leave out, is being distributed"))
    }

    "name a field the page doesn't show without a link, and a form-level or hidden field's error by its text alone" in {
      val (noRounds, f) = page(Some("rounds"))
      val errors = Seq(
        FormError("topImages", "error.min", Seq(1)),
        FormError("", "error.exclude.rounds.excluder.busy", Seq("3")),
        FormError("jurors", "error.min", Seq(1)),
        FormError("", "files.list.unreadable", Seq(2, "a · b")))
      RoundFormErrors.items(f.copy(errors = errors), noRounds) === Seq(
        Item(Some("top.images"), None, "Must be at least 1"),
        Item(None, None, "Round 3 is being filled"),
        Item(None, None, "Must be at least 1"),
        Item(Some("add.files.list"), Some("fileList_field"), "2 lines name no file: a · b"))
    }

    "be none for a form without errors" in {
      RoundFormErrors.items(blank, page()._1) must beEmpty
    }
  }
}
