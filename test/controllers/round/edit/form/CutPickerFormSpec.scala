package controllers
package round.edit.form

import db.scalikejdbc._
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.i18n.{Lang, MessagesApi, MessagesImpl}
import play.api.libs.json.JsObject
import play.api.test.FakeRequest
import scalikejdbc.SQL
import services.TestRoundServices
import services.distribution.RoundDistributionHandler
import services.jobs.JobJdbc
import testkit.CsrfTestApp.{token => csrfToken, withCsrfApp}
import testkit.RoundFormSource
import testkit.TestData
import testkit.Unique
import testkit.{AppDbSpec, SerialGroup}
import views.RoundChangeText

import scala.jdk.CollectionConverters._

/** The round form's one cut control, the cut picker (regional winners plan §10.4 place 1, §10.9 "Round
  * form (SN)"; decided 2026-11-26): the form, posted by script to the cut list (loaded in place, decided
  * 2026-11-26: no "Choose N"), gets back the cut box (an HTML fragment), which saves nothing and lists every
  * valid cut ("N / score"), the candidates labelled, "No top N" always, and for a rated source what the
  * round keeps; a save refuses an N inside a tie next to its field, and stores a valid cut as kept (a
  * threshold or the top N, never both), with how it was chosen in the round's settings log; the round
  * takes the picker's first N files. Legacy rounds: a crafted N on a started round's edit ignored, a
  * re-apply's held cut preselected or explained. The link to the rating view only where it shows the same
  * cut, and not to a juror of the open previous round; the cut list's CSRF check. The examples that only
  * read (the form's top N, the cut list's refusals, a started round's cut read only, the rating view's
  * divider, its page and its authorization) are [[CutPickerFormReadSpec]]'s.
  */
class CutPickerFormSpec extends AppDbSpec with SerialGroup {
  override protected def serialReason: String =
    "empties the tables inside an example or a fixture"

  import CutPickerForms._

  "the cut list (loaded in place)" should {

    "offer only reachable vote thresholds and count the files each choice keeps" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, rated) = (cut.contest, cut.prev)
        val binary =
          TestData.insertRound(Round(None, 2, Some("Yes/no"), contest.getId, rates = Round.binaryRound, active = false))
        val jurors = User.findRoundJurors(rated.getId).take(2)
        TestData.addRoundUsers(binary, jurors.map(u => RoundUser(binary.getId, u.getId, "jury", active = true)))
        for ((page, rates) <- Seq(1L -> Seq(1, 1), 2L -> Seq(1, -1), 3L -> Seq(-1, -1), 4L -> Seq(0, 0));
          (rate, juror) <- rates.zip(jurors))
          TestData.insertVote(pageId(contest, page), rate, juror.getId, binary.getId)

        def counts(field: String, extra: (String, String)*): Map[String, String] = {
          val page = doc(preview(app, cut.admin, newRound(contest, binary, extra: _*): _*))
          page.select(s"template[data-vote-filter=$field] option").asScala.map { o =>
            o.attr("value") -> o.text.split(" \\(").last.stripSuffix(" kept)")
          }.toMap
        }
        (counts("minJurors") === Map("" -> "4 files", "1" -> "2 files", "2" -> "1 file")) and
          (counts("rejectionFilter") === Map("none" -> "4 files", "exclude:1" -> "2 files", "exclude:2" -> "3 files",
            "only:1" -> "2 files", "only:2" -> "1 file")) and
          (counts("rejectionFilter", "minJurors" -> "1") ===
            Map("none" -> "2 files", "exclude:1" -> "1 file", "only:1" -> "1 file")) and
          (counts("minJurors", "rejectionFilter" -> "exclude:1") ===
            Map("" -> "2 files", "1" -> "1 file", "2" -> "1 file"))
      }
    }

    "count rated worst marks and count a file just once across previous rounds" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, rated) = (cut.contest, cut.prev)
        val jurors = User.findRoundJurors(rated.getId).take(2)
        def withMarks(number: Int, marks: Seq[(Long, Seq[Int])]): Round = {
          val source = TestData.insertRound(Round(None, number, Some(s"Rated $number"), contest.getId,
            rates = Round.ratesById(10), active = false, worstMark = true))
          TestData.addRoundUsers(source, jurors.map(u => RoundUser(source.getId, u.getId, "jury", active = true)))
          for ((page, rates) <- marks; (rate, juror) <- rates.zip(jurors))
            TestData.insertVote(pageId(contest, page), rate, juror.getId, source.getId)
          source
        }
        val first = withMarks(2, Seq(1L -> Seq(-1, -1), 2L -> Seq(-1, 5), 3L -> Seq(3)))
        val second = withMarks(3, Seq(1L -> Seq(5, 4), 4L -> Seq(-1)))
        val page = doc(preview(app, cut.admin,
          newRound(contest, first, "previousRound[1]" -> second.getId.toString, "rejectionFilter" -> "only:3"): _*))
        val choices = page.select("template[data-vote-filter=rejectionFilter] option").asScala
          .map(o => o.attr("value") -> o.text).toMap
        val onlyTwo = doc(preview(app, cut.admin,
          newRound(contest, first, "previousRound[1]" -> second.getId.toString, "rejectionFilter" -> "only:2"): _*))
        (choices.keySet === Set("none", "exclude:1", "exclude:2", "only:1", "only:2", "only:3")) and
          (choices.getOrElse("exclude:1", "") must contain("2 files")) and
          (choices.getOrElse("exclude:2", "") must contain("4 files")) and
          (choices.getOrElse("only:1", "") must contain("3 files")) and
          (choices.getOrElse("only:2", "") must contain("1 file")) and
          (choices.getOrElse("only:3", "") must contain("0 files")) and
          (page.select("template[data-vote-filter=minJurors]").size === 0) and (cuts(onlyTwo) === Seq("1"))
      }
    }

    "answer a script with the cut box alone, an HTML fragment, its count to announce" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val result = preview(app, cut.admin, newRound(contest, prev): _*)
        val html = contentAsString(result)
        (status(result) === OK) and (contentType(result) must beSome("text/html")) and
          (html must not(contain("<html"))) and (html must not(contain("round-form"))) and
          (html.trim must startWith("<div data-cut-announce=\"Cuts available: 5\" data-cut-count=\"5\">")) and
          (Jsoup.parse(html).select("#topImages-choose, #top-n, noscript").size === 0)
      }
    }

    "list the cuts whatever the round's own rating: Rating with the box empty or out of range too (2026-12-01)" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        forall(Seq(Seq("voteType" -> "rated", "maxRate" -> ""), Seq("voteType" -> "rated", "maxRate" -> "21"),
          Seq("voteType" -> "rated"), Seq("voteType" -> "x"), Seq("rates" -> "2"))) { rating =>
          val body = newRound(contest, prev).filterNot(_._1 == "rates") ++ rating
          val result = preview(app, cut.admin, body: _*)
          (status(result) === OK) and (cuts(doc(result)) === Valid)
        } and (Round.findByContest(contest.getId).map(_.getId) === Seq(prev.getId))
      }
    }

    "list the cuts for Rating with the box empty and the worst mark or criteria ticked (CodeRabbit on #286)" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        forall(Seq(Seq("worstMarkShown" -> "true", "worstMark" -> "true"),
          Seq("criteriaShown" -> "true", "criteria[0]" -> "1", "criteria[1]" -> "2"))) { options =>
          val body = newRound(contest, prev).filterNot(_._1 == "rates") ++
            Seq("voteType" -> "rated", "maxRate" -> "") ++ options
          val result = preview(app, cut.admin, body: _*)
          (status(result) === OK) and (cuts(doc(result)) === Valid)
        }
      }
    }

    "list every valid cut as N and score, the candidates labelled, no top N chosen, and save nothing" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val result = preview(app, cut.admin, newRound(contest, prev): _*)
        val page = doc(result)
        def text(n: String) = page.select(s"select#topImages option[value=$n]").text
        (status(result) === OK) and (header("Cache-Control", result) must beSome("no-store")) and
          (cuts(page) === Valid) and (options(page).head === "") and (selected(page) === Seq("")) and
          (page.select("select#topImages > option[value='']").text === "No top N: all matching files") and
          (text("4") === "top 4 · score ≥ 8.0") and (text("1") === "top 1 · score ≥ 9.0") and
          (page.select("select#topImages optgroup").size === 0) and
          (text("8") === "top 8 · score ≥ 5.0") and
          // a rated source: the round keeps the threshold by default
          (page.select("input[name=cutKeep][checked]").attr("value") === "threshold") and
          // the compact box: no gallery, no separate threshold field, no target
          (page.select(
            "#cut-gallery, [name=cutPick], [name=cutShow], #topImagesTarget, input[name=minAvgRate]").size === 0) and
          (Round.findByContest(contest.getId).size === 1)
      }
    }

    "preselect a posted valid cut as kept; explain a posted N inside a tie and keep it for the save to refuse" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val picked =
          doc(preview(app, cut.admin, newRound(contest, prev, "topImages" -> "4", "cutKeep" -> "top"): _*))
        val crafted = doc(preview(app, cut.admin, newRound(contest, prev, "topImages" -> "3"): _*))
        (selected(picked) === Seq("4")) and (picked.select("input[name=cutKeep][checked]").attr("value") === "top") and
          (selected(crafted) === Seq("3")) and (options(crafted).take(2) === Seq("3", "")) and
          (crafted.select("#top-n-held").text === "N = 3 is inside a tie (places 2–4); choose 1 or 4.")
      }
    }

    "keep a posted N when no file matches the filters, with \"No top N\" to pick" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val body = newRound(contest, prev, "regions[0]" -> "99", "topImages" -> "4")
        val page = doc(preview(app, cut.admin, body: _*))
        val refused = save(app, cut.admin, body: _*)
        val refusedStatus = status(refused)
        val none =
          status(save(app, cut.admin, newRound(contest, prev, "regions[0]" -> "99", "topImages" -> ""): _*))
        (options(page) === Seq("4", "")) and (selected(page) === Seq("4")) and
          (page.select("#topImages_help").text must contain("no cut to choose")) and
          (refusedStatus === BAD_REQUEST) and
          (doc(refused).select("#topImages_field .invalid-feedback").text must contain("no cut to choose")) and
          (none === SEE_OTHER) and (saved(contest, prev).topImages must beNone) and
          (saved(contest, prev).prevMinAvgRate must beNone)
      }
    }
  }

  "the save" should {

    "refuse a crafted N inside a tie next to its field, with the valid values loaded, and save nothing" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val result = save(app, cut.admin, newRound(contest, prev, "topImages" -> "3"): _*)
        val page = doc(result)
        (status(result) === BAD_REQUEST) and
          (page.select("#topImages_field .invalid-feedback").text ===
            "N = 3 is inside a tie (places 2–4); choose 1 or 4.") and
          (page.select("#round-form-errors a[href=#topImages_field]").size === 1) and
          // the refused N kept in the placeholder (posted again, refused again: never dropped), the cuts loaded
          (options(page).take(2) === Seq("3", "")) and (cuts(page).filterNot(_ == "3") === Valid) and
          (selected(page) === Seq("3")) and (page.select("#top-n-held").size === 0) and
          (Round.findByContest(contest.getId).size === 1)
      }
    }

    "accept exactly the N values the preview offers, and refuse every other one (offered == allowed)" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val offered = cuts(doc(preview(app, cut.admin, newRound(contest, prev): _*)))
        // one save per N, awaited before the next: 0 to m + 1
        val accepted = (0 to 9).filter { n =>
          status(save(app, cut.admin, newRound(contest, prev, "topImages" -> n.toString): _*)) == SEE_OTHER
        }.map(_.toString)
        (offered === Valid) and (accepted === Valid)
      }
    }

    "save a valid N: the round takes the picker's first N, how it was chosen in its settings log" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val result = save(app, cut.admin, newRound(contest, prev, "topImages" -> "4"): _*)
        val saved = status(result)
        val created = Round.findByContest(contest.getId).find(_.id != prev.id).get
        val entry = ContestChangeJdbc.findByRound(contest.getId, created.getId, 10)
          .find(_.kind == ContestChangeJdbc.RoundCreated).get
        val basis = (entry.detail \ "topImagesBasis").as[JsObject]
        val queued = JobJdbc.latestBySubjects(RoundDistributionHandler.Kind,
          RoundDistributionHandler.SubjectType, Seq(created.getId)).get(created.getId).get
        (saved === SEE_OTHER) and (created.topImages must beSome(4)) and
          // checked again by the job's Rank step, the votes frozen (the backstop)
          ((queued.params \ RoundDistributionHandler.TopNCheckedParam).asOpt[Boolean] must beSome(
            true)) and
          (RoundImageJdbc.countIn(created.getId) === 4L) and
          ((basis \ "chosen").as[Int] === 4) and ((basis \ "target").toOption must beNone) and
          ((basis \ "files").as[Int] === 8) and
          (created.prevMinAvgRate must beNone) and
          (RoundChangeText.items(entry)(MessagesImpl(Lang("en"),
            app.injector.instanceOf[MessagesApi]))
            .find(_.field == "topImages").flatMap(_.note) must
            beSome(contain("chosen from the list")))
      }
    }

    "keep a valid cut as its threshold when asked, never both: the same files, no tie check in the job" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        // a crafted threshold posted beside it is not kept too
        val result = status(save(app, cut.admin,
          newRound(contest, prev, "topImages" -> "4", "cutKeep" -> "threshold", "minAvgRate" -> "1"): _*))
        val created = saved(contest, prev)
        val entry = ContestChangeJdbc.findByRound(contest.getId, created.getId, 10)
          .find(_.kind == ContestChangeJdbc.RoundCreated).get
        val basis = (entry.detail \ "topImagesBasis").as[JsObject]
        val queued = JobJdbc.latestBySubjects(RoundDistributionHandler.Kind,
          RoundDistributionHandler.SubjectType, Seq(created.getId)).get(created.getId).get
        val note = RoundChangeText.items(entry)(MessagesImpl(Lang("en"),
          app.injector.instanceOf[MessagesApi]))
          .find(_.field == "prevMinAvgRate").flatMap(_.note)
        (result === SEE_OTHER) and (created.topImages must beNone) and
          (created.prevMinAvgRate must beSome(BigDecimal(8))) and (RoundImageJdbc.countIn(created.getId) === 4L) and
          ((queued.params \ RoundDistributionHandler.TopNCheckedParam).toOption must beNone) and
          ((basis \ "chosen").as[Int] === 4) and ((basis \ "threshold").as[BigDecimal] === BigDecimal(8)) and
          (note must beSome(contain("4 files when saved")))
      }
    }

    "keep any posted threshold alone (it can't split a tie)" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val result = status(save(app, cut.admin, newRound(contest, prev, "minAvgRate" -> "7.25"): _*))
        val created = saved(contest, prev)
        (result === SEE_OTHER) and (created.prevMinAvgRate must beSome(BigDecimal("7.25"))) and
          (created.topImages must beNone) and (RoundImageJdbc.countIn(created.getId) === 4L)
      }
    }

    "not store a threshold posted alone from a yes/no head previous round, nor without previous rounds" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val binary =
          TestData.insertRound(Round(None, 3, Some("Yes/no"), contest.getId, rates = Round.binaryRound, active = false))
        val fromBinary = status(save(app, cut.admin,
          newRound(contest, prev, "name" -> "From yes/no", "previousRound[0]" -> binary.getId.toString,
            "minAvgRate" -> "7.25"): _*))
        val withoutPrevious = status(save(app, cut.admin,
          newRound(contest, prev, "name" -> "No previous", "minAvgRate" -> "7.25").filterNot(
            _._1 == "previousRound[0]"): _*))
        def named(name: String) = Round.findByContest(contest.getId).find(_.name.contains(name)).get
        (fromBinary === SEE_OTHER) and (named("From yes/no").prevMinAvgRate must beNone) and
          (named("From yes/no").previousIds === Seq(binary.getId)) and
          (withoutPrevious === SEE_OTHER) and (named("No previous").prevMinAvgRate must beNone) and
          (named("No previous").previousIds must beEmpty)
      }
    }
  }

  "an existing round's top N" should {

    "ignore a crafted N posted on a plain edit of a started round" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val stored = TestData.insertRound(Round(None, 2, Some("Old"), contest.getId, rates = Round.ratesById(10),
          active = true, previous = Some(prev.getId.toString), topImages = Some(3)))
        val edit = Seq("id" -> stored.getId.toString, "number" -> "2", "name" -> "Old renamed",
          "contest" -> contest.getId.toString, "roles" -> "jury", "distribution" -> "0", "rates" -> "10",
          "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "previousRound[0]" -> prev.getId.toString,
          "topImages" -> "4")
        val result = save(app, cut.admin, edit: _*)
        (status(result) === SEE_OTHER) and (roundDao.findById(stored.getId).get.topImages must beSome(3))
      }
    }

    "on a re-apply, preselect a held threshold's cut, explain a legacy round's two cuts and require one" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val held = TestRoundServices.roundService().submit(
          Round(None, 0, Some("Semi"), contest.getId, active = true,
            rates = Round.ratesById(10), previous = Some(prev.getId.toString), topImages = Some(4)),
          Nil, None,
          review = true).round
        // a legacy round's both
        SQL("UPDATE round SET top_images = 5, prev_min_avg_rate = 7.5 WHERE id = ?").bind(
          held.getId).update()
        val edit = Seq("id" -> held.getId.toString, "number" -> held.number.toString, "name" -> "Semi",
          "contest" -> contest.getId.toString, "roles" -> "jury", "distribution" -> "0", "rates" -> "10",
          "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "reapply" -> "true",
          "previousRound[0]" -> prev.getId.toString)
        val form = doc(route(app,
          request(GET, cut.admin,
            s"/admin/rounds/${held.getId}/rules", Nil))
          .get)
        val both = edit ++ Seq("topImages" -> "5", "minAvgRate" -> "7.5")
        val explained = doc(preview(app, cut.admin, both: _*))
        val refused = save(app, cut.admin, both: _*)
        val refusedStatus = status(refused)
        val threshold = doc(preview(app, cut.admin, (edit :+ ("minAvgRate" -> "7.5")): _*))
        // picked as a threshold: the held 7.5 kept (it takes the same 4 files)
        val reapplied = status(save(app, cut.admin,
          (edit ++ Seq("topImages" -> "4", "cutKeep" -> "threshold", "cutHeldRate" -> "7.5")): _*))
        val after = roundDao.findById(held.getId).get
        (form.select("#topImages_field input[type=hidden][name=topImages]").attr("value") === "5") and
          (form.select("#topImages_field input[type=hidden][name=minAvgRate]").attr("value") === "7.5") and
          (explained.select("#top-n-held").text ===
            "This round kept both the top 5 and the files scoring at least 7.5 (4 files now). A round keeps one cut now: choose it.") and
          (explained.select("select#topImages[required]").size === 1) and (selected(explained) === Seq("")) and
          (refusedStatus === BAD_REQUEST) and
          (doc(refused).select("#topImages_field .invalid-feedback").text must contain("A round keeps one cut now")) and
          (selected(threshold) === Seq("4")) and
          (threshold.select("input[name=cutKeep][checked]").attr("value") === "threshold") and
          (threshold.select("input[name=cutHeldRate]").attr("value") === "7.5") and
          (reapplied === SEE_OTHER) and (after.topImages must beNone) and
          (after.prevMinAvgRate must beSome(BigDecimal("7.5")))
      }
    }

    "refuse a re-apply with a stored N inside a tie, until a valid N is chosen" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        // held with a valid N, then a stored N inside a tie (a round's N from before the picker: the job's
        // backstop refuses a fill with one)
        val held = TestRoundServices.roundService().submit(
          Round(None, 0, Some("Semi"), contest.getId, active = true,
            rates = Round.ratesById(10), previous = Some(prev.getId.toString), topImages = Some(4)),
          Nil, None,
          review = true).round
        SQL("UPDATE round SET top_images = 3 WHERE id = ?").bind(held.getId).update()
        val edit = Seq("id" -> held.getId.toString, "number" -> held.number.toString, "name" -> "Semi",
          "contest" -> contest.getId.toString, "roles" -> "jury", "distribution" -> "0", "rates" -> "10",
          "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "reapply" -> "true",
          "previousRound[0]" -> prev.getId.toString)
        val form = doc(route(app,
          request(GET, cut.admin,
            s"/admin/rounds/${held.getId}/rules", Nil))
          .get)
        val refused = save(app, cut.admin, (edit :+ ("topImages" -> "3")): _*)
        status(refused) // refused before the next save changes the round and re-applies its filters
        val reapplied = save(app, cut.admin, (edit :+ ("topImages" -> "4")): _*)
        (form.select("#topImages_field input[type=hidden][name=topImages]").attr("value") === "3") and
          // loaded as the form opens (no control with the page), the held N read only until then
          (form.select("#top-n[data-cut-url]:not([data-cut-loaded])").size === 1) and
          (form.select("select#topImages").size === 0) and
          (status(refused) === BAD_REQUEST) and
          (doc(refused).select("#topImages_field .invalid-feedback").text must contain("inside a tie")) and
          (status(reapplied) === SEE_OTHER) and (roundDao.findById(held.getId).get.topImages must beSome(4))
      }
    }
  }

  "the link to the previous round's rating view" should {

    def link(page: Document): Seq[String] = page.select("a#top-n-cut-link").asScala.toSeq.map(_.attr("href"))
    def hrefs(page: Document): Seq[String] =
      page.select("select#topImages option[data-cut-href]").asScala.toSeq.map(_.attr("data-cut-href"))

    "follow every cut in the simple case: one previous round, no filter, a viewer who sees its votes" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val page =
          doc(preview(app, cut.admin, newRound(contest, prev, "topImages" -> "4", "cutKeep" -> "top"): _*))
        (link(page) === Seq(s"/byrate/round/${prev.getId}/user/0/page/1?sort=rate&cut=4#cut")) and
          (page.select("a#top-n-cut-link[target=_blank][rel=noopener]:not([hidden])").size === 1) and
          (hrefs(page).size === Valid.size)
      }
    }

    "be absent for several previous rounds and for each filter the rating view doesn't apply" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val second =
          TestData.insertRound(
            Round(None, 3, Some("Rated 2"), contest.getId, rates = Round.ratesById(10), active = false))
        val other = TestRoundServices.roundService().submit(
          Round(None, 0, Some("Best"), contest.getId, active = true,
            rates = Round.ratesById(10), previous = Some(prev.getId.toString), topImages = Some(1)),
          Nil, None,
          review = true).round
        // (a category filter reads Commons: CutPickerViewSpec covers it, with the settings half of the rule)
        val filters = Seq(Seq("previousRound[1]" -> second.getId.toString), Seq("regions[0]" -> "80"),
          Seq("excludeRounds[0]" -> other.getId.toString),
          Seq("minMpx" -> "2"), Seq("minSize" -> "1"), Seq("mediaType" -> "image"),
          Seq("minJurors" -> "1"), Seq("rejectedMode" -> "exclude", "rejectedBy" -> "1"),
          Seq("monumentIds" -> "80-361-0001"))
        forall(filters) { extra =>
          val result = preview(app, cut.admin, newRound(contest, prev, extra: _*): _*)
          (extra -> status(result)) === (extra -> OK) and ((extra -> link(doc(result))) === (extra -> Nil))
        }
      }
    }

    "be there with conflicts of interest left out (the default) when none has a file there, and not when one has" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val body = newRound(contest, prev, "topImages" -> "4", "excludeCoi" -> "true")
        val clean = doc(preview(app, cut.admin, body: _*))
        SQL("UPDATE images SET author = 'Coiauthor' WHERE page_id = ?").bind(pageId(contest, 1)).update()
        User.setWikiAccount(cut.accounts.jurors.head.getId, Some("Coiauthor"))
        val conflicted = doc(preview(app, cut.admin, body: _*))
        (link(clean).size === 1) and (link(conflicted) === Nil) and (cuts(conflicted).nonEmpty must beTrue)
      }
    }

    "be absent for a juror of the open previous round (others' votes hidden there), the cuts still listed" in {
      testDbApp { implicit app =>
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val admin = cut.accounts.admin
        TestData.addRoundUsers(prev, Seq(RoundUser(prev.getId, admin.getId, "jury", active = true)))
        TestData.setRoundActive(prev.getId, active = true)
        val page = doc(preview(app, cut.admin, newRound(contest, prev, "topImages" -> "4"): _*))
        (link(page) === Nil) and (hrefs(page) === Nil) and (cuts(page) === Valid)
      }
    }
  }

  "the cut list's CSRF check" should {
    "refuse a post without the form's token" in {
      withCsrfApp { app =>
        val refused = route(app,
          FakeRequest(POST, CutList)
            .withHeaders(COOKIE -> "PLAY_SESSION=x", ACCEPT -> "text/html")
            // no account: the CSRF filter refuses the post before anyone is looked up
            .withSession(Secured.UserName -> Unique.email("admin"), "csrfToken" -> csrfToken(app))
            .withFormUrlEncodedBody("contest" -> "1"))
          .get
        status(refused) === FORBIDDEN
      }
    }

    "refuse a script's post without the Csrf-Token header as JSON, and answer one with it" in {
      withCsrfApp { app =>
        implicit val a: Application = app
        SharedTestDb.truncateAll()
        val cut = setUp()
        val (contest, prev) = (cut.contest, cut.prev)
        val sessionToken = csrfToken(app)
        def post(header: Option[String]) = route(app,
          FakeRequest(POST, CutList)
            .withHeaders(Seq(COOKIE -> "PLAY_SESSION=x", "X-Requested-With" -> "XMLHttpRequest") ++
              header.map("Csrf-Token" -> _): _*)
            .withSession(Secured.UserName -> cut.admin, "csrfToken" -> sessionToken)
            .withFormUrlEncodedBody(RoundFormSource.withSource(newRound(contest, prev)): _*))
          .get
        val refused = post(None)
        val forged = post(Some("forged"))
        val accepted = post(Some(sessionToken))
        (status(refused) === FORBIDDEN) and ((contentAsJson(refused) \ "error").as[String] === "csrf") and
          (status(forged) === FORBIDDEN) and
          (status(accepted) === OK) and (cuts(doc(accepted)) === Valid)
      }
    }
  }
}
