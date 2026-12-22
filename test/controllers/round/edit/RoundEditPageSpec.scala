package controllers
package round.edit

import db.scalikejdbc.{Rates, Round, User, VoteJdbc}
import db.scalikejdbc.{RoundCriterion, RoundUser, TestDb}
import flow.Phase
import org.intracer.wmua.BinaryOrder
import org.intracer.wmua.{ContestJury, Image}
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.mockito.Mockito
import play.api.Application
import play.api.inject.bind
import play.api.libs.json.Json
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import services.RoundService
import services.imports.{FakeCommonsSource, FakeFile}
import services.{RoundService, TestRoundServices}
import testkit.SharedWikimedia.Fakes
import testkit.TestData.addContestFiles
import testkit.{AppDbSpec, RoundFormSource, RoundPhaseFixtures, Unique}
import testkit.{SerialGroup, TestData}

import java.util.UUID

/** The round edit page and the new files' count it loads on demand. Its jurors are on "Jurors and voting"
  * (docs/plans/2026-12-04-jurors-and-voting.md, part 1, task 3): no Jurors panel, and no fragment of the jurors' table.
  */
class RoundEditPageSpec extends AppDbSpec with RoundPhaseFixtures with SerialGroup {
  override protected def serialReason: String =
    "builds and stops a Play app of its own"

  private def image(id: Long) = Image(id, s"File:Image$id.jpg", None, None, 640, 480, Some(s"12-345-$id"))

  /** A contest with an admin, two jurors, four images in the contest's category (of the page ids `pages`, the
    * example's own) and a binary round holding the first two of them.
    */
  private def fixture(pages: Seq[Long] = Unique.pageIds(4)): (ContestJury, User, Round) = {
    val contest = TestData.insertContest("WLE", 2024, "Ukraine")
    TestDb.setSource(contest.getId, Some("Category:WLE images"))
    val admin = TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id))
    val jurors = (1 to 2).map(i =>
      TestData.createAccount(User(s"Juror $i", Unique.email(s"juror$i"), None, Set("jury"), contestId = contest.id)))
    val images = pages.map(image)
    addContestFiles(contest.getId, images)
    val round = TestData.insertRound(
      Round(None, 1, Some("Round 1"), contest.getId, distribution = 0, active = true))
    for (img <- images.take(2); juror <- jurors)
      TestData.insertVote(img.pageId, rate = 0, juryId = juror.getId, roundId = round.getId)
    (contest, admin, round)
  }

  /** Another contest ("WLM" 2024, Poland) and its admin, "Other" (`other-<n>@example.com`, no password). */
  private def otherContestAdmin(): User = {
    val other = TestData.insertContest("WLM", 2024, "Poland")
    TestData.createAccount(User("Other", Unique.email("other"), None, Set("admin"), contestId = other.id))
  }

  private def get(url: String, user: User) =
    FakeRequest(GET, url).withSession(Secured.UserName -> user.email).withCSRFToken

  /** The new-round form as the browser submits it, with its submission token. */
  private def saveNewRound(contestId: Long, jurors: Seq[Long], token: String, user: User,
      extra: Seq[(String, String)] = Nil) =
    FakeRequest(POST, "/admin/rounds/save")
      .withSession(Secured.UserName -> user.email)
      .withFormUrlEncodedBody(RoundFormSource.withSource(
        Seq("number" -> "0", "name" -> "Round 2", "contest" -> contestId.toString, "roles" -> "jury",
          "distribution" -> "1", "rates" -> "1", "minMpx" -> "", "minSize" -> "", "mediaType" -> "all",
          "submitToken" -> token).filterNot(f => extra.exists(_._1 == f._1)) ++ extra ++
          jurors.zipWithIndex.map { case (id, i) => s"jurors[$i]" -> id.toString }): _*)
      .withCSRFToken

  /** The top-N order select's option values and the selected ones. */
  private def topOrderChoices(html: String): (Seq[String], Seq[String]) = {
    import scala.jdk.CollectionConverters._
    val options = Jsoup.parse(html).select("select#topBinaryOrder option").asScala.toSeq
    (options.map(_.attr("value")), options.filter(_.hasAttr("selected")).map(_.attr("value")))
  }

  /** The fields a browser sends from the round form: inputs (a checkbox only if checked), selects'
    * chosen options, textareas.
    */
  private def sent(doc: Document, id: String): Seq[(String, String)] = {
    import scala.jdk.CollectionConverters._
    val form = doc.getElementById(id)
    val inputs = form.select("input[name]").asScala.toSeq
      .filterNot(i => Set("checkbox", "radio")(i.attr("type")) && !i.hasAttr("checked"))
      .filterNot(_.attr("type") == "submit")
      .map(i => i.attr("name") -> i.attr("value"))
    val selects = form.select("select[name]").asScala.toSeq.filterNot(_.hasAttr("disabled")).flatMap { s =>
      val chosen = s.select("option[selected]").asScala.toSeq
      (if (chosen.nonEmpty || s.hasAttr("multiple")) chosen else s.select("option").asScala.toSeq.take(1))
        .map(o => s.attr("name") -> o.attr("value"))
    }
    val texts = form.select("textarea[name]").asScala.toSeq.map(t => t.attr("name") -> t.text)
    inputs ++ selects ++ texts
  }

  "the new-round form [A-01]" should {

    "carry a fresh submission token" in {
      testDbApp { implicit app =>
        val (contest, admin, _) = fixture()
        def token() = """name="submitToken" value="([0-9a-f-]{36})"""".r
          .findFirstMatchIn(contentAsString(route(app, get(s"/admin/rounds/new?contestId=${contest.getId}", admin)).get))
          .map(_.group(1))
        val (first, second) = (token(), token())
        first must beSome
        first !== second
      }
    }

    "suggest Commons categories on both category fields (category-suggest.js)" in {
      testDbApp { implicit app =>
        val (contest, admin, _) = fixture()
        val html = contentAsString(route(app, get(s"/admin/rounds/new?contestId=${contest.getId}", admin)).get)
        html must contain("javascripts/category-suggest.js")
        forall(Seq("source", "excludeCategory")) { id =>
          s"""<input[^>]*id="$id"[^>]*>""".r.findFirstIn(html) must beSome.which(
            _.contains("""data-category-suggest="category""""))
        }
      }
    }

    "name the vote types Comments only, Yes/No and Rating on the jurors form, a rating's maximum in its box, 1-N rating on the rounds list, and a created round's on its statistics (its File rules has none: question B3)" in {
      testDbApp { implicit app =>
        import scala.jdk.CollectionConverters._
        val (contest, admin, round) = fixture()
        round.rates must_== Round.binaryRound
        // being created (neither set up nor given out): the rating read on the statistics' rating line (Jurors and voting
        // has no Rating section then); held in review: its jurors form (step 3) chooses it
        def creating(n: Long, rates: Rates) =
          TestData.insertRound(Round(None, n, Some(s"Round $n"), contest.getId, rates = rates,
            distributing = true, status = Some(Round.Status.Draft)))
        creating(2, Round.commentsOnlyRound)
        creating(3, Round.ratesById(5))
        creating(4, Round.binaryRound)
        val ready = TestRoundServices.roundService()
          .submit(Round(None, 0, Some("Semi"), contest.getId, active = true), Nil, None, review = true).round
        def page(url: String, lang: String = "en") = Jsoup.parse(contentAsString(route(app,
          FakeRequest(GET, url).withSession(Secured.UserName -> admin.email)
            .withHeaders("Accept-Language" -> lang).withCSRFToken)
          .get))
        def options(form: Document) = Seq("comments", "binary", "rated").map(value =>
          form.select(s"select#voteType option[value=$value]").asScala.map(_.text).mkString)
        def statLine(r: Round) = page(s"/roundstat/${r.getId}").select("#round-stat-rating [data-field=rates]").text
        def cells(list: Document) = list.select("td").asScala.map(_.text)
        val formUrl = s"/admin/rounds/${ready.getId}/jurors"
        val listUrl = s"/admin/rounds?contestId=${contest.getId}"
        val (form, list) = (page(formUrl), page(listUrl))
        options(form) must_== Seq("Comments only", "Yes/No", "Rating")
        val labels = Seq("Comments only", "Yes/No", "1-5 rating")
        forall(labels)(label => cells(list) must contain(label))
        val byNumber = Round.findByContest(contest.getId).map(r => r.number -> r).toMap
        (Seq(4L, 2L, 3L).map(n => statLine(byNumber(n))) must contain(
          allOf(contain("Yes/No"), contain("Comments only"), contain("5")))) and
          (Seq(4L, 2L, 3L).map(n =>
            page(s"/admin/rounds/${byNumber(n).getId}/rules").select("select#voteType, #maxRate_field").size) === Seq(0,
            0, 0))
        form.select("input#maxRate[type=number][min=3][max=20][step=1]").size must_== 1
        form.select("label[for=maxRate]").text must_== "Highest rate"
        forall(Seq(form, list))(_.text must not(contain("+/-")).and(not(contain("1-0 rating"))))
        // the labels are the message keys', in the page's language
        options(page(formUrl, "uk")) must_== Seq("Лише коментарі", "Так/Ні", "Оцінка")
        val ukLabels = Seq("Лише коментарі", "Так/Ні", "Оцінка: 1-5")
        forall(ukLabels)(label => cells(page(listUrl, "uk")) must contain(label))
      }
    }

    "create one round when saved twice [A-15]" in {
      testDbApp { implicit app =>
        val (contest, admin, round) = fixture()
        val jurors = User.findRoundJurors(round.getId).map(_.getId)
        val token = UUID.randomUUID().toString

        val first = route(app, saveNewRound(contest.getId, jurors, token, admin)).get
        status(first) must_== SEE_OTHER
        flash(first).get("error") must beNone

        // the form's token is checked first: the saved round's Edit page, saying so (UI-path plan §5 Q6)
        val second = route(app, saveNewRound(contest.getId, jurors, token, admin)).get
        status(second) must_== SEE_OTHER
        val saved = roundDao.findByContest(contest.getId).find(_.name.contains("Round 2")).get
        redirectLocation(second) must beSome(s"/admin/rounds/${saved.getId}/rules")
        // the round by its name in quotes (views.RoundLabel)
        flash(second).get("success") must beSome("Round “Round 2” is saved. You can change its settings here.")

        roundDao.findByContest(contest.getId).count(_.name.contains("Round 2")) === 1
      }
    }

    "show our own check's refusal of the settings, on the new round's jurors form" in {
      testDbApp { implicit app =>
        val (contest, admin, round) = fixture()
        val jurors = User.findRoundJurors(round.getId).map(_.getId)
        val token = UUID.randomUUID().toString
        // the new-round form has no jurors (2026-11-16): the round waits in review, its jurors form
        // refuses three jurors per image of two, back to it with the message
        status(route(app, saveNewRound(contest.getId, Nil, token, admin)).get) must_== SEE_OTHER
        val created = roundDao.findByContest(contest.getId).find(_.name.contains("Round 2")).get
        val result = route(app,
          FakeRequest(POST, s"/admin/rounds/${created.getId}/distribute")
            .withSession(Secured.UserName -> admin.email)
            .withFormUrlEncodedBody(Seq("jurorsShown" -> "true", "distribution" -> "3") ++
              jurors.zipWithIndex.map { case (id, i) => s"jurors[$i]" -> id.toString }: _*)
            .withCSRFToken)
          .get
        redirectLocation(result) must beSome(s"/admin/rounds/${created.getId}/jurors")
        flash(result).get("error") must beSome("Each file can't go to 3 jurors: only 2 jurors are chosen.")
        Round.findById(created.getId).map(_.inReview) must beSome(true)
      }
    }

    "show any other failure of the creation as a reference, not its text" in {
      val failing = Mockito.mock(classOf[RoundService])
      import org.mockito.ArgumentMatchers.any
      Mockito.when(failing.submit(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("Duplicate entry 'secret' for key 'round.name'"))
      testDbAppWith(bind[RoundService].toInstance(failing)) { implicit app =>
        val (contest, admin, round) = fixture()
        val jurors = User.findRoundJurors(round.getId).map(_.getId)
        val result = route(app, saveNewRound(contest.getId, jurors, UUID.randomUUID().toString, admin)).get
        status(result) must_== BAD_REQUEST
        val html = contentAsString(result)
        html must contain(
          "Could not create the round. If it happens again, send the tool&#x27;s administrators this reference:")
        html must not(contain("Duplicate entry"))
      }
    }

    "preserve older rating settings when a new round form is refused" in {
      testDbApp { implicit app =>
        val (contest, admin, round) = fixture()
        val jurors = User.findRoundJurors(round.getId).map(_.getId)
        val result = route(app,
          saveNewRound(contest.getId, jurors, UUID.randomUUID().toString, admin,
            Seq("voteType" -> "rated", "maxRate" -> "5", "averageRule" -> "sum", "worstMarkShown" -> "true",
              "worstMark" -> "true",
              "previousRound[0]" -> round.getId.toString, "topImages" -> "0")))
          .get
        val doc = Jsoup.parse(contentAsString(result))
        (status(result) === BAD_REQUEST) and (doc.select("input[name=averageRule]").attr("value") === "sum") and
          (doc.select("input[name=worstMark]").attr("value") === "true")
      }
    }

    "keep the number of top files off a new round's form without ?topImages, and refuse one below 1" in {
      testDbApp { implicit app =>
        val (contest, admin, round) = fixture()
        // no top N held: no field submits one (the cut picker's "Choose N" loads the valid values, §10.4)
        val html = contentAsString(route(app, get(s"/admin/rounds/new?contestId=${contest.getId}", admin)).get)
        html must not(contain("""name="topImages""""))

        val jurors = User.findRoundJurors(round.getId).map(_.getId)
        val zero = route(app,
          saveNewRound(contest.getId, jurors, UUID.randomUUID().toString, admin,
            Seq("previousRound[0]" -> round.getId.toString, "topImages" -> "0")))
          .get
        status(zero) must_== BAD_REQUEST
      }
    }

    "preselect the default order of a top-N and store it, not the legacy rule's NULL" in {
      testDbApp { implicit app =>
        val (contest, admin, round) = fixture()
        val html = contentAsString(route(app,
          get(s"/admin/rounds/new?contestId=${contest.getId}&topImages=1", admin)).get)
        topOrderChoices(html) === ((Seq("approvals", "difference", "approvals-only"), Seq("approvals")))

        val jurors = User.findRoundJurors(round.getId).map(_.getId)
        // a top N the save takes: the first that doesn't split a tie of the previous round's ranking (§10.4)
        val n = TestRoundServices.roundService().cutPicker(
          Round(None, 0, None, contest.getId,
            previous = Some(round.getId.toString)),
          None).get.result.validUpTo(1000).head.toString
        val saved = route(app,
          saveNewRound(contest.getId, jurors, UUID.randomUUID().toString, admin,
            Seq("previousRound[0]" -> round.getId.toString, "topImages" -> n, "topBinaryOrder" -> "approvals")))
          .get
        status(saved) must_== SEE_OTHER
        // a form without the field (an older page) stores the default too
        val omitted = route(app,
          saveNewRound(contest.getId, jurors, UUID.randomUUID().toString, admin,
            Seq("previousRound[0]" -> round.getId.toString, "topImages" -> n)))
          .get
        status(omitted) must_== SEE_OTHER
        roundDao.findByContest(contest.getId).filter(_.name.contains("Round 2")).map(_.topBinaryOrder) ===
          Seq(Some(BinaryOrder.Default), Some(BinaryOrder.Default))
      }
    }
  }

  "the round edit page [A-02]" should {

    "show the legacy rule of a top-N from before V72 (no order stored), selected, where the form shows its filters (a creation that did not finish; a round given out reads them, task B3)" in {
      testDbApp { implicit app =>
        val (contest, admin, previous) = fixture()
        val round = TestData.insertRound(Round(None, 2, Some("Old top"), contest.getId,
          previous = Some(previous.getId.toString), topImages = Some(1), distributing = true,
          status = Some(Round.Status.Draft)))
        val html = contentAsString(route(app,
          get(s"/admin/rounds/${round.getId}/rules", admin)).get)
        topOrderChoices(html) === ((Seq("approvals", "difference", "approvals-only", "legacy"), Seq("legacy")))
      }
    }

    "save a round stored with a top-N of 0 (legacy) from its own form, its N shown (read only) only for N > 0" in {
      import scala.jdk.CollectionConverters._
      testDbApp { implicit app =>
        val (contest, admin, previous) = fixture()
        val round = TestData.insertRound(Round(None, 2, Some("Zero top"), contest.getId,
          previous = Some(previous.getId.toString), topImages = Some(0), active = true))
        def page(query: String = "") = Jsoup.parse(contentAsString(route(app,
          get(s"/admin/rounds/${round.getId}/rules$query", admin)).get))
        val stored = page()
        // the round's jurors, as its select has them selected once it has some (this one is new)
        val jurors = User.findRoundJurors(previous.getId).map(_.getId).zipWithIndex.map { case (id, i) =>
          s"jurors[$i]" -> id.toString
        }
        val result = route(app,
          FakeRequest(POST, "/admin/rounds/save")
            .withSession(Secured.UserName -> admin.email)
            // given out: Name and track's own form (task B5 of docs/plans/2026-12-06-round-tabs-frame-and-file-rules.md)
            .withFormUrlEncodedBody(
              sent(stored, "round-rules-name-form").filterNot(_._1.startsWith("jurors")) ++ jurors: _*).withCSRFToken)
          .get
        // a started round of N = 3 (File rules takes no top N in its address since design D, step 5)
        val three = Jsoup.parse(contentAsString(route(app,
          get(
            s"/admin/rounds/${TestData.insertRound(Round(None, 3,
                Some("Three top"), contest.getId, previous = Some(previous.getId.toString), topImages = Some(3), active = true))
                .getId}/rules",
            admin))
          .get))
        (stored.select("[name=topImages]").size === 0) and
          // no free number box (the cut picker, §10.4): a started round's N held by Which files' own form until its cut
          // list loads (task B5: the source edit page's form)
          (three.select("#round-rules-files form#round-form input[type=hidden][name=topImages]").attr(
            "value") === "3") and
          (three.select("input[type=number][name=topImages]").size === 0) and
          // on a refusal, the form's errors say which field
          (status(result) aka Jsoup.parse(contentAsString(result))
            .select(".invalid-feedback, .alert-danger").asScala.map(e => e.parent().text).mkString(
              " | ") must_== SEE_OTHER) and
          (flash(result).get("error") must beNone) and
          // the stored 0 stays as it was: the form only doesn't show it
          (roundDao.findById(round.getId).flatMap(_.topImages) must beSome(0))
      }
    }

    "preserve every saved filter when the edit form omits read-only fields" in {
      testDbApp { implicit app =>
        val (contest, admin, previous) = fixture()
        val jurors = User.findRoundJurors(previous.getId).map(_.getId)
        val round = TestData.insertRound(Round(None, 2, Some("Filtered"), contest.getId,
          minMpx = Some(4), previous = Some(previous.getId.toString), prevSelectedBy = Some(2),
          prevMinAvgRate = Some(BigDecimal("3.5")), category = Some("Category:Included"),
          excludeCategory = Some("Category:Excluded"), categoryClause = Some("or"),
          regions = Some("12,14"), minImageSize = Some(2),
          monuments = Some("12-345-1"), topImages = Some(10), specialNomination = Some("Saved nomination"),
          mediaType = Some("image"), active = true))
        val before = roundDao.findById(round.getId).get
        before.excludeCategory must beSome("Category:Excluded")
        val save = FakeRequest(POST, "/admin/rounds/save")
          .withSession(Secured.UserName -> admin.email)
          .withFormUrlEncodedBody(
            Seq("section" -> "name", "id" -> round.getId.toString, "number" -> "2", "name" -> "Renamed",
              "contest" -> contest.getId.toString,
              "roles" -> "jury", "distribution" -> "0", "rates" -> "1", "minMpx" -> "", "minSize" -> "",
              "mediaType" -> "all") ++
              jurors.zipWithIndex.map { case (id, i) => s"jurors[$i]" -> id.toString }: _*)
          .withCSRFToken
        val result = route(app, save).get
        status(result) must_== SEE_OTHER
        flash(result).get("error") must beNone
        // The legacy created_at column updates automatically on any save.
        roundDao.findById(round.getId).map(_.copy(createdAt = before.createdAt)) must
          beSome(before.copy(name = Some("Renamed")))
      }
    }

    "keep a locked round's category when its form posts changed boxes and another choice" in {
      testDbApp { implicit app =>
        val (contest, admin, previous) = fixture()
        val jurors = User.findRoundJurors(previous.getId).map(_.getId)
        val round = TestData.insertRound(Round(None, 2, Some("Locked"), contest.getId,
          category = Some("Category:Included"), excludeCategory = Some("Category:Excluded"),
          categoryClause = Some("minus"), active = true))
        val before = roundDao.findById(round.getId).get
        val save = FakeRequest(POST, "/admin/rounds/save")
          .withSession(Secured.UserName -> admin.email)
          .withFormUrlEncodedBody(
            Seq("section" -> "name", "id" -> round.getId.toString, "number" -> "2", "name" -> "Locked",
              "contest" -> contest.getId.toString,
              "roles" -> "jury", "distribution" -> "0", "rates" -> "1", "minMpx" -> "", "minSize" -> "",
              "mediaType" -> "all", "source" -> "Category:Changed", "excludeCategory" -> "Category:Other",
              "categoryCombine" -> "or") ++
              jurors.zipWithIndex.map { case (id, i) => s"jurors[$i]" -> id.toString }: _*)
          .withCSRFToken
        val result = route(app, save).get
        status(result) must_== SEE_OTHER
        flash(result).get("error") must beNone
        roundDao.findById(round.getId).map(_.copy(createdAt = before.createdAt)) must beSome(before)
      }
    }

    "keep a stopped round stopped and a started one started when the form is saved" in {
      testDbApp { implicit app =>
        val (contest, admin, started) = fixture()
        val jurors = User.findRoundJurors(started.getId).map(_.getId)
        val stopped = TestData.insertRound(Round(None, 2, Some("Stopped"), contest.getId, active = false))
        def save(round: Round, name: String) = {
          val request = FakeRequest(POST, "/admin/rounds/save")
            .withSession(Secured.UserName -> admin.email)
            .withFormUrlEncodedBody(
              Seq("section" -> "name", "id" -> round.getId.toString, "number" -> round.number.toString, "name" -> name,
                "contest" -> contest.getId.toString, "roles" -> "jury", "distribution" -> "0", "rates" -> "1",
                "minMpx" -> "", "minSize" -> "", "mediaType" -> "all") ++
                jurors.zipWithIndex.map { case (id, i) => s"jurors[$i]" -> id.toString }: _*)
            .withCSRFToken
          status(route(app, request).get) must_== SEE_OTHER
        }
        save(stopped, "Stopped, renamed")
        save(started, "Started, renamed")
        roundDao.findById(stopped.getId).map(r => (r.name, r.active)) must beSome((Some("Stopped, renamed"), false))
        roundDao.findById(started.getId).map(r => (r.name, r.active)) must beSome((Some("Started, renamed"), true))
      }
    }

    "redistribute with the saved minimum megapixels when the edit form submits an empty filter" in {
      testDbApp { implicit app =>
        val (contest, admin, previous) = fixture()
        val jurors = User.findRoundJurors(previous.getId).map(_.getId)
        val service = app.injector.instanceOf[RoundService]
        val Seq(p5, p6, p7) = Unique.pageIds(3)
        val initial = image(p5).copy(width = 2000, height = 1000)
        addContestFiles(contest.getId, Seq(initial))
        val round = service.createNewRound(
          Round(None, 0, Some("Filtered"), contest.getId, minMpx = Some(1), active = true), jurors)
        val added = Seq(image(p6).copy(width = 2000, height = 1000), image(p7))
        addContestFiles(contest.getId, added)
        val original = VoteJdbc.byRound(round.getId).head
        TestData.rateVote(original.pageId, original.juryId, round.getId, 1)

        val count = route(app, get(s"/admin/rounds/newfiles?id=${round.getId}", admin)).get
        status(count) must_== OK
        (contentAsJson(count) \ "count").as[Long] must_== 1L
        val save = FakeRequest(POST, "/admin/rounds/save")
          .withSession(Secured.UserName -> admin.email)
          .withFormUrlEncodedBody(
            Seq("section" -> "new-files", "id" -> round.getId.toString, "number" -> round.number.toString,
              "name" -> "Filtered",
              "contest" -> contest.getId.toString, "roles" -> "jury", "distribution" -> "0", "rates" -> "1",
              "minMpx" -> "", "minSize" -> "", "mediaType" -> "all", "newImages" -> "true") ++
              jurors.zipWithIndex.map { case (id, i) => s"jurors[$i]" -> id.toString }: _*)
          .withCSRFToken
        val result = route(app, save).get
        status(result) must_== SEE_OTHER
        flash(result).get("error") must beNone
        roundDao.findById(round.getId).flatMap(_.minMpx) must beSome(1)
        val selections = VoteJdbc.byRound(round.getId)
        selections.map(_.pageId).toSet must_== Set(p5, p6)
        selections.find(s => s.pageId == original.pageId && s.juryId == original.juryId).map(_.rate) must beSome(1)
      }
    }

    "show the round without its new files count, and without a Jurors panel: its jurors are on Jurors and voting" in {
      testDbApp { implicit app =>
        val (contest, admin, round) = fixture()
        val page = route(app, get(s"/admin/rounds/${round.getId}/rules?status=active", admin)).get
        status(page) must_== OK
        val html = contentAsString(page)
        val doc = Jsoup.parse(html)
        html must contain(s"/admin/rounds/newfiles?id=${round.getId}")
        html must contain("value='Round 1'").or(contain("value=\"Round 1\""))
        html must not(contain("wlx-stat-table")) // the stat table isn't rendered
        html must contain("""name="fileList"""")
        // no panel, nothing loaded from the statistics
        html must not(contain(s"/roundstat/${round.getId}/table"))
        doc.select("#headingJurors, #collapseJurors, #round-stat-table, [data-src*='/roundstat/']").size === 0
        // the texts for its jurors: Jurors and voting's, no line about them here (question B3)
        doc.select("#round-form-texts-link, #round-form-jurors-texts").size === 0
      }
    }

    "add the pasted files to the round [A-14]" in {
      // Commons as the files are stored; real Commons has other files of these names
      val pages = Unique.pageIds(4)
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(pages.map(i => FakeFile(image(i)))))) {
        implicit app =>
          val (contest, admin, round) = fixture(pages)
          TestData.addRoundUsers(round,
            User.findRoundJurors(round.getId).map(u =>
              RoundUser(round.getId, u.getId, "jury", active = true)))
          val jurors = User.findRoundJurors(round.getId).map(_.getId)
          val save = FakeRequest(POST, "/admin/rounds/save")
            .withSession(Secured.UserName -> admin.email)
            .withFormUrlEncodedBody(
              Seq("section" -> "new-files", "id" -> round.getId.toString, "number" -> "1", "name" -> "Round 1",
                "contest" -> contest.getId.toString,
                "roles" -> "jury", "distribution" -> "0", "rates" -> "1", "minMpx" -> "", "minSize" -> "",
                "mediaType" -> "all",
                "fileList" -> s"Image${pages(2)}.jpg\nhttps://commons.wikimedia.org/wiki/File:Image${pages(3)}.jpg") ++
                jurors.zipWithIndex.map { case (id, i) => s"jurors[$i]" -> id.toString }: _*)
            .withCSRFToken
          val result = route(app, save).get
          status(result) must_== SEE_OTHER
          flash(result).get("error") must beNone
          VoteJdbc.byRound(round.getId).map(_.pageId).toSet === pages.toSet
      }
    }

    "not show a round of another contest: refused, as Round info refused it (File rules' check since design D, step 5)" in {
      testDbApp { implicit app =>
        val (_, _, round) = fixture()
        val otherAdmin = otherContestAdmin()
        val page = route(app, get(s"/admin/rounds/${round.getId}/rules", otherAdmin)).get
        status(page) must_== FORBIDDEN
        val html = contentAsString(page)
        html must not(contain("Round 1"))
        html must not(contain(s"/roundstat/${round.getId}/table"))
      }
    }

    "answer a round that doesn't exist with the error page, not its id" in {
      testDbApp { implicit app =>
        val (contest, admin, round) = fixture()
        // 999999: a round id the database never assigns (generated ids start at 1,000,000, testing practices §2.1a)
        val missing = "999999"
        val jurors = User.findRoundJurors(round.getId).map(_.getId)
        def post(url: String, form: (String, String)*) =
          route(app,
            FakeRequest(POST, url).withSession(Secured.UserName -> admin.email)
              .withFormUrlEncodedBody(RoundFormSource.withSource(form): _*).withCSRFToken)
            .get
        val results = Seq(
          post("/admin/rounds/save", "id" -> missing, "number" -> "1", "name" -> "Round 1",
            "contest" -> contest.getId.toString, "roles" -> "jury", "distribution" -> "0", "rates" -> "1",
            "minMpx" -> "", "minSize" -> "", "mediaType" -> "all", "jurors[0]" -> jurors.head.toString),
          post("/admin/setround", "currentId" -> missing, "setActive" -> "false"),
          post("/round/setrounduser", "parentId" -> missing, "currentId" -> admin.getId.toString, "setActive" -> "false")
        )
        results.map(status(_)) must_== Seq(NOT_FOUND, NOT_FOUND, NOT_FOUND)
        results.map(contentAsString(_)) must contain(not(contain(missing))).forall
        results.map(contentAsString(_)) must contain(contain("There is no such round.")).forall
      }
    }
  }

  "the round edit page's locked fields" should {
    import scala.jdk.CollectionConverters._

    val FiltersLockedSourceEdit = "The round is distributed: change its source and filters with “Edit source and " +
      "filters…”, which previews the change before it is applied."

    def editPage(app: Application, contest: ContestJury, admin: User, round: Round) =
      Jsoup.parse(contentAsString(route(app,
        get(s"/admin/rounds/${round.getId}/rules", admin)).get))

    /** The fields of the files filters' section that look locked: their ids. */
    def lockedIn(doc: Document, css: String): Seq[String] =
      doc.select(s"$css .wlx-locked").asScala.toSeq.map(_.id)

    "give a started round's Which files its own form, the source edit page's, posting to the preview; no rating, no jurors per file (question B3); New and extra files read with why, the round having no jurors [task B5]" in {
      testDbApp { implicit app =>
        val (contest, admin, previous) = fixture()
        val round = TestData.insertRound(Round(None, 2, Some("Started"), contest.getId,
          previous = Some(previous.getId.toString), regions = Some("12,14"), category = Some("Category:Included"),
          minMpx = Some(2), active = true))
        val doc = editPage(app, contest, admin, round)
        val files = doc.getElementById("round-rules-files")
        (files.attr("data-mode") === "open") and
          (files.select(
            s"form#round-form[action^=/admin/rounds/${round.getId}/source/preview][enctype=multipart/form-data]").size === 1) and
          (files.select("#round-rules-files-help").text must startWith(
            "Change the round's file source, filters or upload dates")) and
          (files.select("input[name=sourceMode]").size must be_>(0)) and
          (files.select("#collapseImageFiltering").size === 1) and
          (doc.select("a[href*='/source/edit']").size === 0) and
          // the rating and the jurors per file are Jurors and voting's (question B3)
          (doc.getElementById("voteType") must beNull) and (doc.getElementById("maxRate") must beNull) and
          (doc.select("#round-form-rating, #distribution, #distribution_field, [name=distribution]").size === 0) and
          // a round without jurors: New and extra files read, with its reason (flow.RoundActions' round-new-files)
          (doc.select("#round-rules-new-files").attr("data-mode") === "read") and
          (doc.select("#round-rules-new-files .wlx-rules-reason").text must contain(
            "The round has no jurors to give new files to.")) and
          (doc.getElementById("newImages") must beNull) and
          // the round's name and track editable in their own form
          (lockedIn(doc, "#round-rules-name") must not(containAnyOf(Seq("name", "trackLabel")))) and
          (doc.select("#round-rules-name form input#name").size === 1)
      }
    }

    "grey out the filters of a round whose creation did not finish, with their reason, in its open files section" in {
      testDbApp { implicit app =>
        val (contest, admin, previous) = fixture()
        val round = TestData.insertRound(Round(None, 2, Some("Created"), contest.getId,
          previous = Some(previous.getId.toString), regions = Some("12,14"), category = Some("Category:Included"),
          minMpx = Some(2), distributing = true, status = Some(Round.Status.Draft)))
        val doc = editPage(app, contest, admin, round)
        (doc.getElementById("round-rules-files").attr("data-mode") === "open") and
          (doc.select("#round-filters-locked").text must not(beEmpty))
        // the multiple selects: hidden and disabled, their selected options listed, or None
        forall(Seq("previousRound", "excludeRounds", "regions")) { id =>
          val select = doc.getElementById(id)
          (select.hasAttr("hidden") must beTrue) and (select.hasAttr("disabled") must beTrue) and
            (select.hasAttr("data-wlx-locked") must beTrue) and
            (doc.getElementById(s"${id}_locked").attr("aria-describedby") must contain("round-filters-locked"))
        }
        doc.select("#previousRound_locked li").asScala.map(_.text).toSeq === Seq(previous.description)
        doc.select("#excludeRounds_locked").text === "None"
        // each list is labelled by its label, which no longer points at the hidden select
        forall(Seq("previousRound", "excludeRounds", "regions")) { id =>
          (doc.getElementById(s"${id}_locked").attr("aria-labelledby") === s"${id}_label") and
            (doc.select(s"label[for=$id]").size === 0) and (doc.select(s"label#${id}_label").size === 1)
        }
        doc.select("#regions_locked li").size === 2

        // the single selects disabled, the text inputs readonly, the choice's radios disabled: all locked
        forall(Seq("mediaType", "minMpx", "minSize", "minJurors", "rejectionFilter")) { id =>
          val select = doc.getElementById(id)
          (select.hasClass("wlx-locked") must beTrue) and (select.hasAttr("disabled") must beTrue) and
            (select.attr("aria-describedby") must contain("round-filters-locked"))
        }
        forall(Seq("source", "excludeCategory", "monumentIds")) { id =>
          val input = doc.getElementById(id)
          (input.hasClass("wlx-locked") must beTrue) and (input.hasAttr("readonly") must beTrue)
        }
        forall(doc.select("input[name=categoryCombine][type=radio]").asScala.toSeq) { radio =>
          (radio.hasClass("wlx-locked") must beTrue) and (radio.hasAttr("disabled") must beTrue)
        }
        // no Tom Select for them: only the hidden jurors' select is a visible-to-script multiple one
        doc.select("select[multiple]:not([data-wlx-locked])").asScala.map(_.id).toSeq === Seq("jurors")
        // its rating and its jurors per file not here (question B3): posted as stored
        (doc.select("select#voteType, select#distribution, #round-worst-mark, #round-criteria").size === 0) and
          (doc.select("input[type=hidden][name=voteType], input[type=hidden][name=distribution]").size === 2)
      }
    }

    "leave a round waiting for review editable: no locked filter, rating type or reason" in {
      testDbApp { implicit app =>
        val (contest, admin, _) = fixture()
        val created = TestRoundServices.roundService()
          .submit(Round(None, 0, Some("Semi"), contest.getId, active = true), Nil, None, review = true).round
        val round = roundDao.findById(created.getId).get
        round.inReview must beTrue
        val doc = editPage(app, contest, admin, round)
        doc.select("#round-reapply-help").size === 1
        doc.select("#round-filters-locked, #voteType_help, [data-wlx-locked], [id$=_locked]").size === 0
        lockedIn(doc, "#collapseImageFiltering") must beEmpty
        doc.getElementById("previousRound").hasAttr("disabled") must beFalse
        // its rating is its jurors form's (step 3, the setup steps plan D1): posted hidden as stored, not locked here
        (doc.select("select#voteType, #maxRate_field").size === 0) and
          (doc.select("input[type=hidden]#voteType").attr("value") === "binary")
      }
    }

    "lock nothing on the new-round form" in {
      testDbApp { implicit app =>
        val (contest, admin, _) = fixture()
        val doc = Jsoup.parse(contentAsString(route(app,
          get(s"/admin/rounds/new?contestId=${contest.getId}", admin)).get))
        doc.select(".wlx-locked, .wlx-locked-reason, [data-wlx-locked]").size === 0
      }
    }

    "carry the CSV field's hidden choose-again hint for a restored draft (F32)" in {
      testDbApp { implicit app =>
        val (contest, admin, _) = fixture()
        val doc = Jsoup.parse(contentAsString(route(app,
          get(s"/admin/rounds/new?contestId=${contest.getId}", admin)).get))
        val hint = doc.select("#sourceFile_field [data-round-draft-file-again=sourceFile]")
        (hint.size === 1) and (hint.hasAttr("hidden") must beTrue) and
          (hint.attr("id") === "sourceFile-again") and
          (hint.text must startWith("Choose the file again")) and
          (doc.select("input[type=file][name=sourceFile]").attr("aria-describedby") === "sourceFile-help")
      }
    }
  }

  "the round edit page's criteria and worst mark, by the round's stored rating" should {

    /** The edit page of a round of the contest, parsed. */
    def editPage(contest: ContestJury, admin: User, round: Round)(implicit app: Application) =
      Jsoup.parse(contentAsString(route(app,
        get(s"/admin/rounds/${round.getId}/rules", admin)).get))

    /** How many of each the page has: the criteria section, its selects, its hidden marker; the
      * worst mark's box, its checkbox, its hidden marker.
      */
    def sections(doc: Document): Seq[Int] =
      Seq("#round-criteria", "select[name^=criteria]", "input[name=criteriaShown]",
        "#round-worst-mark", "input[name=worstMark]", "input[name=worstMarkShown]").map(doc.select(_).size)

    /** The page's own form posted as a browser sends it, renamed, with the jurors of `jurorsOf`
      * and the `extra` fields.
      */
    def saveSent(doc: Document, admin: User, name: String, jurorsOf: Round,
        extra: Seq[(String, String)] = Nil)(implicit app: Application) = {
      val jurors = User.findRoundJurors(jurorsOf.getId).map(_.getId).zipWithIndex.map { case (id, i) =>
        s"jurors[$i]" -> id.toString
      }
      route(app,
        FakeRequest(POST, "/admin/rounds/save")
          .withSession(Secured.UserName -> admin.email)
          // a field posted twice binds by its first value: the page's left out for those replaced
          // the one form, or (given out, task B5) Name and track's own form
          .withFormUrlEncodedBody(
            sent(doc, if (doc.getElementById("round-rules-name-form") != null) "round-rules-name-form" else "round-form")
              .filterNot(f =>
                f._1.startsWith("jurors") || f._1 == "name" ||
                  extra.exists(_._1 == f._1)) ++
              jurors ++ Seq("name" -> name) ++ extra: _*)
          .withCSRFToken)
        .get
    }

    val none = Seq.fill(6)(0)

    "leave both out of a yes/no round's page, its own form saved with its criteria and worst mark kept" in {
      testDbApp { implicit app =>
        val (contest, admin, voted) = fixture()
        // a legacy yes/no round with criteria (V83): the form neither shows nor changes them
        val legacy = TestData.insertRound(Round(None, 2, Some("Legacy"), contest.getId, rates = Round.binaryRound,
          criterionIds = Seq(6L, 7L), active = true))
        val votedPage = editPage(contest, admin, voted)
        val legacyPage = editPage(contest, admin, legacy)
        val savedVoted = saveSent(votedPage, admin, "Voted, renamed", voted)
        val savedLegacy = saveSent(legacyPage, admin, "Legacy, renamed", voted)
        (sections(votedPage) === none) and (sections(legacyPage) === none) and
          // given out: its rating on Jurors and voting, no line about it here (question B3)
          (votedPage.select("[name=voteType]").size === 0) and (votedPage.select("#round-form-rating").size === 0) and
          (status(savedVoted) === SEE_OTHER) and (flash(savedVoted).get("error") must beNone) and
          (status(savedLegacy) === SEE_OTHER) and (flash(savedLegacy).get("error") must beNone) and
          (roundDao.findById(voted.getId).map(r => (r.name, r.worstMark)) must beSome(
            (Some("Voted, renamed"), false))) and
          (roundDao.findById(legacy.getId).map(r => (r.name, r.worstMark)) must beSome(
            (Some("Legacy, renamed"), false))) and
          (RoundCriterion.idsOf(voted.getId) must beEmpty) and
          (RoundCriterion.idsOf(legacy.getId) === Seq(6L, 7L))
      }
    }

    "leave both out of a comments-only round's page, its own form saved" in {
      testDbApp { implicit app =>
        val (contest, admin, voted) = fixture()
        val round = TestData.insertRound(Round(None, 2, Some("Comments"), contest.getId, rates = Round.commentsOnlyRound,
          active = true))
        val page = editPage(contest, admin, round)
        val saved = saveSent(page, admin, "Comments, renamed", voted)
        (sections(page) === none) and (status(saved) === SEE_OTHER) and
          (flash(saved).get("error") must beNone) and
          (roundDao.findById(round.getId).flatMap(_.name) must beSome("Comments, renamed"))
      }
    }

    "leave both out of a yes/no round's form shown again with an error; criteria posted to it dropped (a field that left the form: task B5, no warning)" in {
      testDbApp { implicit app =>
        val (contest, admin, voted) = fixture()
        // refused when bound (a track label over its length, Name and track's own field); criteria posted are not this
        // form's once the round is given out (part 3), nor of its section (task B5): the rest saved
        val refusedBinding = saveSent(editPage(contest, admin, voted), admin, "R", voted,
          Seq("trackLabel" -> "x" * 300))
        val droppedCriteria = saveSent(editPage(contest, admin, voted), admin, "R", voted,
          Seq("criteriaShown" -> "true", "criteria[0]" -> "6", "criteria[1]" -> "7"))
        (status(refusedBinding) === BAD_REQUEST) and
          (sections(Jsoup.parse(contentAsString(refusedBinding))) === none) and
          (status(droppedCriteria) === SEE_OTHER) and
          (flash(droppedCriteria).get(RoundController.WarningFlash) must beNone) and
          (RoundCriterion.idsOf(voted.getId) must beEmpty)
      }
    }

    "keep a running criteria round's criteria when its page, which has none (Jurors and voting has them), is saved as the browser sends it" in {
      testDbApp { implicit app =>
        val (contest, admin, voted) = fixture()
        val round = TestData.insertRound(Round(None, 2, Some("Running"), contest.getId, rates = Round.ratesById(5),
          active = true, criterionIds = Seq(6L, 7L)))
        val page = editPage(contest, admin, round)
        val saved = saveSent(page, admin, "Running, renamed", voted)
        (page.select("#round-criteria-list li").size === 0) and
          (page.select("select[name^=criteria], input[name=criteriaShown]").size === 0) and
          (status(saved) === SEE_OTHER) and (flash(saved).get("error") must beNone) and
          (RoundCriterion.idsOf(round.getId) === Seq(6L, 7L)) and
          (roundDao.findById(round.getId).flatMap(_.name) must beSome("Running, renamed"))
      }
    }

    "leave both out of the page of a rated round being created too (question B3), its own form saved keeping them; a given-out one's are on Jurors and voting" in {
      testDbApp { implicit app =>
        val (contest, admin, voted) = fixture()
        // being created, without votes: its criteria editable (a running one's are read only, RoundCriteriaSpec); a
        // given-out round has its rating on Jurors and voting (part 3), none of it on this form
        val round = TestData.insertRound(Round(None, 2, Some("Rated"), contest.getId, rates = Round.ratesById(5),
          distributing = true, status = Some(Round.Status.Draft)))
        val stopped = TestData.insertRound(Round(None, 3, Some("Stopped"), contest.getId, rates = Round.ratesById(5)))
        val page = editPage(contest, admin, round)
        val saved = saveSent(page, admin, "Rated, renamed", voted)
        (sections(page) === none) and
          (sections(editPage(contest, admin, stopped)) === none) and
          (status(saved) === SEE_OTHER) and (flash(saved).get("error") must beNone) and
          (roundDao.findById(round.getId).flatMap(_.name) must beSome("Rated, renamed"))
      }
    }
  }

  "the round form's line to the texts on Jurors and voting" should {
    "be on no File rules, nor the texts' fields, in any phase, nor on a new round's (question B3: they are Jurors and voting's)" in {
      testDbApp { implicit app =>
        val c = phaseContest()
        def form(round: Option[Round]) = Jsoup.parse(contentAsString(route(app,
          get(round.fold(s"/admin/rounds/new?contestId=${c.id}")(r => s"/admin/rounds/${r.getId}/rules"), c.admin)).get))
        val line = "#round-form-jurors-texts, #round-form-texts-link"
        val fields = "#round-form [name=directions], #round-form [name=coordinatorNote], #round-form [name=deadline]"
        val shown = for (phase <- Phase.all) yield {
          val d = form(Some(roundIn(c, phase)))
          (phase.id, d.select(line).size, d.select(fields).size)
        }
        val added = form(None)
        (shown.filter(r => r._2 > 0 || r._3 > 0) must beEmpty) and
          (added.select(line).size === 0) and (added.select(fields).size === 0)
      }
    }
  }

  "the round stat table fragment" should {
    "be gone with the round form's Jurors panel: its table is on the statistics and Jurors and voting" in {
      testDbApp { implicit app =>
        val (_, admin, round) = fixture()
        // no route: Play's 404
        status(route(app, get(s"/roundstat/${round.getId}/table", admin)).get) must_== NOT_FOUND
      }
    }
  }

  "the new files count [A-05]" should {
    "count the contest images the round doesn't have yet" in {
      testDbApp { implicit app =>
        val (_, admin, round) = fixture()
        val count = route(app, get(s"/admin/rounds/newfiles?id=${round.getId}", admin)).get
        status(count) must_== OK
        contentAsJson(count) must_== Json.obj("count" -> 2)
      }
    }

    "be 404 for a round that doesn't exist" in {
      testDbApp { implicit app =>
        val (_, admin, _) = fixture()
        // 999999: an id the database never assigns (generated ids start at 1,000,000, testing practices §2.1a); the
        // round after this one could be another example's
        status(route(app, get("/admin/rounds/newfiles?id=999999", admin)).get) must_== NOT_FOUND
      }
    }

    "refuse an admin of another contest" in {
      testDbApp { implicit app =>
        val (_, _, round) = fixture()
        val otherAdmin = otherContestAdmin()
        val count = route(app, get(s"/admin/rounds/newfiles?id=${round.getId}", otherAdmin)).get
        status(count) must_== FORBIDDEN
      }
    }
  }
}
