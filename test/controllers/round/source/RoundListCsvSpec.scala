package controllers
package round.source

import db.scalikejdbc.RoundWrites
import db.scalikejdbc.{CategoryLinkJdbc, ContestChangeJdbc, Round, RoundImageJdbc, TestDb, User, UserContestJdbc}
import org.apache.pekko.util.ByteString
import org.apache.pekko.util.Timeout
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import play.api.Application
import play.api.i18n.{Lang, MessagesApi}
import play.api.inject.bind
import play.api.libs.json.Json
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import security.ProductionFilters
import services.RoundService
import services.distribution.{DistributionSource, RoundDistributionHandler, RoundListCsv, RoundSourceSnapshot}
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile}
import services.jobs.{JobJdbc, NewJob}
import testkit.CleanTablesEachExample
import testkit.SharedWikimedia.Fakes
import testkit.TestData.addContestFiles
import testkit.{AppDbSpec, AuthzCast, CsrfTestApp, LogCapture, Unique}
import testkit.{SerialGroup, TestData}

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import scala.concurrent.duration.Duration
import scala.jdk.CollectionConverters._

/** R6a (docs/plans/2026-11-28-round-editing-parity.md, R6): an uploaded CSV file as a round's file list, a list
  * version's line report and a round's entries as CSV, and "Also add these files to the contest's files" (the
  * maintainer's decision of 2026-11-30).
  */
class RoundListCsvSpec extends AppDbSpec with SerialGroup with CleanTablesEachExample {
  override protected def serialReason: String =
    "builds and stops a Play app of its own, and its files' fixed Commons titles are found among every stored file"

  override protected def cleanTablesReason: String =
    "its files have fixed Commons titles (File:Outside.jpg), and a list source finds a title among every stored " +
      "file: another example's file of that title would be taken"

  private val Boundary = "----wlxjuryTestBoundary7MA4YWxk"

  /** An example's page ids: `pg(n)` the n-th (up to 103) of a block no other example has ([[Unique.pageIds]]), so its
    * files' keys are its own (testing practices §1.9a).
    */
  private final class Pages {
    private val first = Unique.pageIds(104).head
    def apply(n: Long): Long = first + n
  }

  "an uploaded CSV file" should {

    "be the round's list, each row's outcome by its row number, a disagreeing file_id reported, not taken [A-35]" in {
      val pg = new Pages
      val files = Seq(FakeFile(Image(pg(101), "File:One.jpg", None, None, 1000, 800)),
        FakeFile(Image(pg(102), "File:New two.jpg", None, None, 1000, 800)),
        FakeFile(Image(pg(103), "File:Three.jpg", None, None, 1000, 800)))
      val commons = new FakeCommonsSource(files, renamed = Map("File:Old two.jpg" -> "File:New two.jpg"))
      // the titles Commons doesn't know: the example's own missing one, and the one of a bad file_id
      val missing = s"Missing ${pg(101)}.jpg"
      testDbAppFaking(Fakes.commons(commons).owning(s"File:$missing", "File:Four.jpg")) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        // 999: a file_id no file of the example has (its page ids are Unique.pageIds', from 1,500,000,000)
        val csv = s"filename;file_id;note\r\nOne.jpg;${pg(101)};a\r\nOld two.jpg;${pg(102)};b\r\nOne.jpg;;c\r\n" +
          s"$missing;;d\r\nThree.jpg;999;e\r\nFour.jpg;1.2E+5;f\r\nThree.jpg;${pg(103)};g\r\n"
        val saved =
          status(postMultipart(app, admin, listFields(contest.getId, ""), Some(csv.getBytes(StandardCharsets.UTF_8))))
        val round = Round.findByContest(contest.getId).head
        val sourceId = DistributionSource.currentList(round.getId).get
        val lines = RoundSourceSnapshot.allLines(sourceId).map(l => (l.number, l.shownOutcome, l.pageId))
        (saved === SEE_OTHER) and
          (lines === Seq((2, "found", Some(pg(101))), (3, "renamed", Some(pg(102))), (4, "duplicate", Some(pg(101))),
            (5, "missing", None), (6, RoundSourceSnapshot.Mismatch, Some(pg(103))), (7, RoundSourceSnapshot.BadId, None),
            // a wrong file_id on an earlier row doesn't make the right one a duplicate (#258)
            (8, "found", Some(pg(103))))) and
          (inRound(round.getId) === Set(pg(101), pg(102), pg(103)))
      }
    }

    "be refused by its key, the form kept, nothing saved: a file not UTF-8, a typed list besides it, no filename column" in {
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        def refusedWith(typed: String, bytes: Array[Byte], key: String, args: Any*) = {
          val response = postMultipart(app, admin, listFields(contest.getId, typed), Some(bytes))
          (status(response) === BAD_REQUEST) and
            (Jsoup.parse(contentAsString(response)).text must contain(messages(key, args: _*)))
        }
        refusedWith("", "filename\nKöln.jpg\n".getBytes(StandardCharsets.ISO_8859_1), RoundListCsv.EncodingKey) and
          refusedWith("File:Typed.jpg", "filename\nA.jpg\n".getBytes(StandardCharsets.UTF_8),
            RoundController.ListAndFileKey) and
          refusedWith("", "title,author\nCastle,X\n".getBytes(StandardCharsets.UTF_8), RoundListCsv.NoColumnKey) and
          refusedWith("", "filename,file_id\n\"A.jpg,1\n".getBytes(StandardCharsets.UTF_8), RoundListCsv.UnclosedKey,
            2) and
          (Round.findByContest(contest.getId) must beEmpty)
      }
    }

    "take a list of 100,000 rows through the round's job, its saved list kept off the form, and refuse 100,001 [A-35]" in {
      val listed = Unique.pageIds(3).zipWithIndex.map { case (id, i) =>
        Image(id, s"File:Real ${i + 1}.jpg", None, None, 1000, 800)
      }
      // the titles Commons doesn't know, the example's own
      val missing = (4 to RoundSourceSnapshot.MaxLines).map(i => s"Missing $i of ${listed.head.pageId}.jpg")
      // Commons answers 5,000 titles a step: 20 lookup steps for the list
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(listed.map(FakeFile(_)), 5000))
        .owning(missing.map("File:" + _): _*)) {
        implicit app =>
          val (contest, admin) = contestWithFiles(Nil)
          val rows = listed.map(_.title.stripPrefix("File:")) ++ missing
          def csv(names: Seq[String]) = Some(("filename\n" + names.mkString("\n")).getBytes(StandardCharsets.UTF_8))
          val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
          // the save and the job's 20 lookup steps for 100,000 lines take longer than the default 20 s
          val long = Timeout(Duration(5, "minutes"))
          val over = postMultipart(app, admin, listFields(contest.getId, ""), csv(rows :+ "One more.jpg"))
          val overText = Jsoup.parse(contentAsString(over)(long)).text
          val started = System.nanoTime()
          val saved = status(postMultipart(app, admin, listFields(contest.getId, ""), csv(rows)))(long)
          val savedMillis = (System.nanoTime() - started) / 1000000
          val round = Round.findByContest(contest.getId).head
          val sourceId = DistributionSource.currentList(round.getId).get
          val counted = sql"""SELECT COUNT(*), COUNT(CASE WHEN outcome = 'pending' THEN 1 END)
          FROM round_source_input WHERE source_id = $sourceId""".map(rs => rs.int(1) -> rs.int(2)).single().get
          val edit = Jsoup.parse(contentAsString(getAs(app, Some(admin),
            s"/admin/rounds/${round.getId}/rules")))
          // what a re-apply's retention costs: a 100,000-line version deleted with its lines and files (cascade)
          val copy = DB.localTx(implicit s =>
            RoundSourceSnapshot.write(round.getId, contest.getId, admin.getId, "list",
              Some(rows.mkString("\n"))))
          val deleting = System.nanoTime()
          DB.localTx(implicit s => sql"DELETE FROM round_source WHERE id = $copy".update())
          val deleteMillis = (System.nanoTime() - deleting) / 1000000
          println(s"R6a timing: a 100,000-row CSV saved and resolved in $savedMillis ms; a 100,000-line version deleted in $deleteMillis ms")
          (status(over)(long) === BAD_REQUEST) and
            (overText must contain(
              messages(RoundListCsv.TooLongKey, RoundSourceSnapshot.MaxLines, RoundSourceSnapshot.MaxChars))) and
            (saved === SEE_OTHER) and (counted === (RoundSourceSnapshot.MaxLines -> 0)) and
            (inRound(round.getId) === listed.map(_.pageId).toSet) and
            (edit.select("textarea[name=sourceFileList]").text must beEmpty) and
            (edit.select(s"input[name=${RoundController.SourceListKeptField}]").size === 1)
      }
    }

    "refuse a signed-out multipart body before reading it, and more files at once than MaxInFlight with a 503 (#258)" in {
      val pg = new Pages
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(Image(pg(101), "File:One.jpg", None,
        None, 1000, 800)))))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        // over the file limit: read, it would be a 413; signed out, it is refused before
        val signedOut = route(app,
          FakeRequest(POST, "/admin/rounds/save")
            .withHeaders(CONTENT_TYPE -> s"multipart/form-data; boundary=$Boundary").withCSRFToken,
          multipart(listFields(contest.getId, ""),
            Some(Array.fill[Byte](FormFileParser.MaxFileBytes.toInt + 10)('a'.toByte))))
          .get
        val parser = app.injector.instanceOf[FormFileParser]
        val csv = Some("filename\nOne.jpg\n".getBytes(StandardCharsets.UTF_8))
        val form = s"/admin/rounds/new?contestId=${contest.getId}"
        parser.inFlight.acquire(FormFileParser.MaxInFlight)
        // a large body (over the form's 2 MB by its Content-Length) waits for a permit: the 503, with a link back to
        // the form it came from (a same-host round form only); a small one (within the 2 MB) takes none (review F43)
        val large = CONTENT_LENGTH -> (RoundSourceController.MaxFormBytes + 1).toString
        val busy =
          postMultipart(app, admin, listFields(contest.getId, ""), csv, REFERER -> s"http://localhost$form", large)
        val busyStatus = status(busy)
        val busyPage = Jsoup.parse(contentAsString(busy))
        val elsewhere = Jsoup.parse(contentAsString(postMultipart(app, admin, listFields(contest.getId, ""), csv,
          REFERER -> s"http://elsewhere.example$form", large)))
        val body = multipart(listFields(contest.getId, ""), csv)
        val small = status(postMultipart(app, admin, listFields(contest.getId, ""), csv,
          CONTENT_LENGTH -> body.length.toString))
        parser.inFlight.release(FormFileParser.MaxInFlight)
        val saved = status(postMultipart(app, admin, listFields(contest.getId, ""), csv))
        (status(signedOut) === SEE_OTHER) and (redirectLocation(signedOut) must beSome(startWith("/auth"))) and
          (busyStatus === SERVICE_UNAVAILABLE) and (busyPage.text must contain(messages("round.form.busy"))) and
          (busyPage.select(s"a[href='$form']").text === messages("error.back.form")) and
          (elsewhere.text must not(contain(messages("error.back.form")))) and
          (small === SEE_OTHER) and (saved === SEE_OTHER) and
          (parser.inFlight.availablePermits() === FormFileParser.MaxInFlight)
      }
    }

    "ask for the file again, never show a saved list as kept, when a refused form had a new file instead (#258)" in {
      val pg = new Pages
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(Image(pg(101), "File:One.jpg", None,
        None, 1000, 800)))))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        status(postAs(app, admin, listFields(contest.getId, "File:One.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        // a saved list too long to show in the box
        val long = (1 to 40000).map(i => s"File:Saved $i.jpg")
        DB.localTx(implicit s =>
          RoundSourceSnapshot.write(round.getId, contest.getId, admin.getId,
            "list", Some(long.mkString("\n"))))
        val form = Jsoup.parse(contentAsString(getAs(app, Some(admin),
          s"/admin/rounds/${round.getId}/rules")))
        // a re-apply posting the kept flag, a new long CSV, and a field the form refuses
        val reapply = listFields(round.contestId, "").filterNot(_._1 == "number") ++ Seq("id" -> round.getId.toString,
          "number" -> round.number.toString, "reapply" -> "true", RoundController.SourceListKeptField -> "true",
          "averageRule" -> "bogus")
        val upload = Some(("filename\n" + (1 to 60000).map(i => s"New uploaded file number $i.jpg").mkString(
          "\n")).getBytes(StandardCharsets.UTF_8))
        val refused = postMultipart(app, admin, reapply, upload)
        val page = Jsoup.parse(contentAsString(refused))
        (form.select("#source-list-kept").size === 1) and (status(refused) === BAD_REQUEST) and
          (page.select("#source-list-reupload").size === 1) and (page.select("#source-list-kept").size === 0) and
          (page.select(s"input[name=${RoundController.SourceListKeptField}]").size === 0)
      }
    }

    "ignore a posted field named as the parser's conversion, url-encoded or multipart (#258)" in {
      val pg = new Pages
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(pg(101), "File:One.jpg", None, None, 1000, 800))))
      testDbAppFaking(Fakes.commons(commons)) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        // no file: a posted "list" is not a list, and a posted "refusal" refuses nothing
        val forgedList = status(postAs(app, admin,
          listFields(contest.getId, "") :+
            (RoundController.UploadedListKey -> "File:One.jpg")))
        val forgedListMultipart = status(postMultipart(app, admin,
          listFields(contest.getId, "") :+
            (RoundController.UploadedListKey -> "File:One.jpg"),
          None))
        val none = Round.findByContest(contest.getId)
        val forgedRefusal = status(postAs(app, admin,
          listFields(contest.getId, "File:One.jpg") :+
            (RoundController.UploadedRefusalKey -> RoundListCsv.EmptyKey)))
        (forgedList === BAD_REQUEST) and (forgedListMultipart === BAD_REQUEST) and (none must beEmpty) and
          (forgedRefusal === SEE_OTHER) and (Round.findByContest(contest.getId).size === 1)
      }
    }

    "log a repost of a new round's form with the same file as the same form, not a changed one (#258)" in {
      val pg = new Pages
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(Image(pg(101), "File:One.jpg", None,
        None, 1000, 800)))))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val fields = listFields(contest.getId, "") :+ ("submitToken" -> UUID.randomUUID().toString)
        val csv = Some("filename\nOne.jpg\n".getBytes(StandardCharsets.UTF_8))
        status(postMultipart(app, admin, fields, csv)) must_== SEE_OTHER
        val (again, lines) = LogCapture.everyThread("support.event") {
          val r = postMultipart(app, admin, fields, csv)
          status(r)
          r
        }
        val dropped = lines("support.event").filter(_.startsWith("resubmit_dropped "))
        (status(again) === SEE_OTHER) and (dropped.size === 1) and (dropped.head must contain("outcome=same")) and
          (Round.findByContest(contest.getId).size === 1)
      }
    }

    "keep a saved list kept, not asked for again, when a re-apply is refused after its fields bound (#258)" in {
      val pg = new Pages
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(Image(pg(101), "File:One.jpg", None,
        None, 1000, 800)))))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        status(postAs(app, admin, listFields(contest.getId, "File:One.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        // a saved list too long to show in the box
        DB.localTx(implicit s =>
          RoundSourceSnapshot.write(round.getId, contest.getId, admin.getId,
            "list", Some((1 to 40000).map(i => s"File:Saved $i.jpg").mkString("\n"))))
        // the kept flag, an empty box, and the contest's upload period chosen: the contest has none (refused after
        // the form bound, the form filled again from what it bound)
        val reapply = listFields(round.contestId, "").filterNot(_._1 == "number") ++ Seq("id" -> round.getId.toString,
          "number" -> round.number.toString, "reapply" -> "true", RoundController.SourceListKeptField -> "true",
          "uploadRuleShown" -> "true", "uploadRule" -> "contest")
        val refused = postAs(app, admin, reapply)
        val page = Jsoup.parse(contentAsString(refused))
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        (status(refused) === BAD_REQUEST) and (page.text must contain(messages(EditRound.UploadNoContestPeriodKey))) and
          (page.select("#source-list-kept").size === 1) and (page.select("#source-list-reupload").size === 0) and
          (page.select(s"input[name=${RoundController.SourceListKeptField}]").size === 1) and
          (page.select("textarea[name=sourceFileList]").text must beEmpty)
      }
    }

    "refuse lines typed into a kept saved list's box, the list kept, its box read only (review F40)" in {
      val pg = new Pages
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(Image(pg(101), "File:One.jpg", None,
        None, 1000, 800)))))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        status(postAs(app, admin, listFields(contest.getId, "File:One.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val long = (1 to 40000).map(i => s"File:Saved $i.jpg").mkString("\n")
        DB.localTx(implicit s =>
          RoundSourceSnapshot.write(round.getId, contest.getId, admin.getId,
            "list", Some(long)))
        val reapply = listFields(round.contestId, "File:Typed.jpg").filterNot(_._1 == "number") ++ Seq(
          "id" -> round.getId.toString, "number" -> round.number.toString, "reapply" -> "true",
          RoundController.SourceListKeptField -> "true")
        val refused = postAs(app, admin, reapply)
        val page = Jsoup.parse(contentAsString(refused))
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        (status(refused) === BAD_REQUEST) and (page.text must contain(messages(RoundController.KeptTypedKey))) and
          (page.select("textarea[name=sourceFileList][readonly]").size === 1) and
          (page.select("textarea[name=sourceFileList]").text must beEmpty) and
          (page.select(s"input[name=${RoundController.SourceListKeptField}]").size === 1) and
          (RoundSourceSnapshot.inputOf(round.getId).map(_.split("\n").length) must beSome(40000))
      }
    }

    "refuse a body larger than it declared with a 413, nothing saved (#269)" in {
      val pg = new Pages
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(Image(pg(101), "File:One.jpg", None,
        None, 1000, 800)))))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        // a body of about 3 MB that declares 100 bytes: read at most the form's 2 MB on the small path, a 413 that
        // says the form is too large (FormFileParser.large and overCap: FormFileParserUnitSpec)
        val lying = postMultipart(app, admin, listFields(contest.getId, ""),
          Some(("filename\n" + "One.jpg\n" * 400000).getBytes(StandardCharsets.UTF_8)), CONTENT_LENGTH -> "100")
        (status(lying) === REQUEST_ENTITY_TOO_LARGE) and (Round.findByContest(contest.getId) must beEmpty) and
          (Jsoup.parse(contentAsString(lying)).text must contain(messages("round.form.too.large")))
      }
    }

    "count a line whose marker is in another case as an ordinary one, in the summary and the filters (#269)" in {
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil)).owning("File:One.jpg")) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        status(postAs(app, admin, listFields(contest.getId, "File:One.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        // a hand-typed line with the marker in upper case, which names no file Commons has: not found, not "not taken"
        val version = DB.localTx { implicit s =>
          RoundWrites.lock(Seq(round.getId))
          RoundSourceSnapshot.write(round.getId, contest.getId, admin.getId, "list",
            Some("File:Nope.jpg\tROUND_STATUS=dq"))
        }
        sql"UPDATE round_source_input SET outcome = 'missing' WHERE source_id = $version".update()
        val summary = RoundSourceSnapshot.summaries(Seq(round.getId)).get(round.getId)
        (summary.map(s => s.notFound -> s.skipped) === Some(1 -> 0)) and
          (RoundSourceSnapshot.lineCount(version, RoundSourceSnapshot.Show.NotFoundLines) === 1) and
          (RoundSourceSnapshot.lineCount(version, RoundSourceSnapshot.Show.SkippedLines) === 0)
      }
    }

    "say a body over about 12 MB is a file too large, not a typed list (review of #269)" in {
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val parser = app.injector.instanceOf[FormFileParser]
        val huge = postMultipart(app, admin, listFields(contest.getId, ""),
          Some(Array.fill[Byte](13 * 1024 * 1024)('a'.toByte)))
        // a large body, refused past its cap: its permit given back
        (status(huge) === REQUEST_ENTITY_TOO_LARGE) and
          (Jsoup.parse(contentAsString(huge)).text must contain(messages("round.form.file.too.large"))) and
          (Round.findByContest(contest.getId) must beEmpty) and
          (parser.inFlight.availablePermits() === FormFileParser.MaxInFlight)
      }
    }

    "show its rows in the list box when another field refuses the form" in {
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val fields = listFields(contest.getId, "").map { case ("sourceMode", _) => "sourceMode" -> "all"; case p => p }
        val response = postMultipart(app, admin, fields, Some("filename\nA.jpg\n".getBytes(StandardCharsets.UTF_8)))
        val box = Jsoup.parse(contentAsString(response)).select("textarea[name=sourceFileList]").text
        (status(response) === BAD_REQUEST) and (box must contain("A.jpg")) and
          (Round.findByContest(contest.getId) must beEmpty)
      }
    }

    "go through the release's filters: the CSRF token in the multipart body, refused without it, 413 over 10 MB [S7]" in {
      val pg = new Pages
      val commons = new FakeCommonsSource(Seq(FakeFile(Image(pg(101), "File:One.jpg", None, None, 1000, 800))))
      ProductionFilters.withAppWith(Map.empty, bind[CommonsSource].toInstance(commons)) { app =>
        val (contest, admin) = contestWithFiles(Nil)
        val token = CsrfTestApp.token(app)
        val csv = Some("filename\nOne.jpg\n".getBytes(StandardCharsets.UTF_8))
        val refused = status(browserMultipart(app, admin, token, listFields(contest.getId, ""), csv))
        val none = Round.findByContest(contest.getId)
        val tooLarge = browserMultipart(app, admin, token, ("csrfToken" -> token) +: listFields(contest.getId, ""),
          Some(Array.fill[Byte](FormFileParser.MaxFileBytes.toInt + 10)('a'.toByte)))
        // a typed list over the form's 2 MB: the page says to upload it as a CSV file
        val pasted = browserUrlEncoded(app, admin, token,
          ("csrfToken" -> token) +:
            listFields(contest.getId, "File:x.jpg\n" * 200000))
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val saved =
          status(browserMultipart(app, admin, token, ("csrfToken" -> token) +: listFields(contest.getId, ""), csv))
        val round = Round.findByContest(contest.getId).headOption
        // a large body whose file is over its limit, once refused: its permit given back
        val tooLargeStatus = status(tooLarge)
        val permits = app.injector.instanceOf[FormFileParser].inFlight.availablePermits()
        (refused === FORBIDDEN) and (none must beEmpty) and (tooLargeStatus === REQUEST_ENTITY_TOO_LARGE) and
          (permits === FormFileParser.MaxInFlight) and
          (status(pasted) === REQUEST_ENTITY_TOO_LARGE) and
          (Jsoup.parse(contentAsString(pasted)).text must contain(messages("round.form.too.large"))) and
          (Jsoup.parse(contentAsString(tooLarge)).text must contain(messages("round.form.file.too.large"))) and
          (saved === SEE_OTHER) and (round.map(r => inRound(r.getId)) === Some(Set(pg(101))))
      }
    }
  }

  "a list version's line report" should {

    "download its lines as CSV for the contest's admins and organizers, 404 for anyone else [A-35]" in {
      val pg = new Pages
      val files = Seq(FakeFile(Image(pg(101), "File:=SUM(A1).jpg", None, None, 1000, 800)))
      // the titles Commons doesn't know: the example's own missing one, and the one of a bad file_id
      val missing = s"Missing ${pg(101)}.jpg"
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(files)).owning(s"File:$missing", "File:Bad.jpg")) {
        implicit app =>
          val (contest, admin) = contestWithFiles(Nil)
          val other = TestData.insertContest("WLM", 2026, "Nepal")
          // the admin is contestWithFiles'; the inactive member an admin of the other contest, with no role here
          val cast = AuthzCast(contest.getId, other.getId, inactive = AuthzCast.Inactive.NoRoleHere(User.ADMIN_ROLE),
            root = false, admin = false, tag = Unique.tag()).create()
          val (organizer, juror, outsider, inactive) = (cast.organizer, cast.juror, cast.otherAdmin, cast.inactive.get)
          status(postMultipart(app, admin, listFields(contest.getId, ""),
            Some(s"filename,file_id\n=SUM(A1).jpg,${pg(101)}\n$missing,\nBad.jpg,1.2E+5\n".getBytes(
              StandardCharsets.UTF_8)))) must_== SEE_OTHER
          val round = Round.findByContest(contest.getId).head
          val sourceId = DistributionSource.currentList(round.getId).get
          val path = s"/admin/rounds/source/$sourceId/report"
          val report = getAs(app, Some(organizer), path)
          val rows = contentAsString(report)(defaultAwaitTimeout, app.materializer).stripPrefix(Bom).split("\r\n").toSeq
          // its link on Matching files' lines tab (design D, step 4, part 3; the page /admin/rounds/source/{id} before)
          val page = Jsoup.parse(contentAsString(getAs(app, Some(admin), s"/admin/rounds/${round.getId}/files?tab=lines")))
          (status(report) === OK) and (contentType(report) must beSome("text/csv")) and
            (header(CONTENT_DISPOSITION, report) must beSome(contain(".csv"))) and
            (rows.head === RoundSourceController.ReportHeader.mkString(",")) and
            // the formula guard: the name and the title start with '
            (rows(1) must startWith(
              s"2,'=SUM(A1).jpg,${pg(101)},found,eligible,Eligible,File:=SUM(A1).jpg,${pg(101)}")) and
            (rows(2) must startWith(s"3,$missing,,missing,missing,")) and
            // a file_id that is no page id: exported as given (#258)
            (rows(3) must startWith("4,Bad.jpg,1.2E+5,unreadable,badid,")) and
            (page.select(s"a[href='$path']").size === 1) and
            (status(getAs(app, Some(admin), path)) === OK) and
            (status(getAs(app, Some(juror), path)) === NOT_FOUND) and
            (status(getAs(app, Some(outsider), path, other.getId)) === NOT_FOUND) and
            (status(getAs(app, Some(inactive), path, other.getId)) === NOT_FOUND) and
            // 999999: a source version id the database never assigns (testing practices §2.1a)
            (status(getAs(app, Some(admin), "/admin/rounds/source/999999/report")) === NOT_FOUND) and
            (status(getAs(app, None, path)) === SEE_OTHER)
      }
    }
  }

  "a round's entries export" should {

    "list its files by page id with source, how added and disqualification, no votes, and upload again as a list [O-10]" in {
      val pg = new Pages
      val images =
        Seq(Image(pg(1), "File:-minus.jpg", None, None, 1000, 800), Image(pg(2), "File:Two.jpg", None, None, 1000, 800),
          Image(pg(3), "File:Three.jpg", None, None, 1000, 800))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(images)
        val other = TestData.insertContest("WLM", 2026, "Nepal")
        // the admin is contestWithFiles'
        val cast = AuthzCast(contest.getId, other.getId, root = false, admin = false, tag = Unique.tag()).create()
        val (organizer, juror, outsider) = (cast.organizer, cast.juror, cast.otherAdmin)
        status(postAs(app, admin,
          listFields(contest.getId, "File:-minus.jpg\nFile:Two.jpg\nFile:Three.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val sourceId = DistributionSource.currentList(round.getId).get
        sql"""UPDATE round_image SET status = 'dq', dq_code = 'manual', dq_at = NOW(3)
                WHERE round_id = ${round.getId} AND page_id = ${pg(3)}""".update()
        val path = s"/admin/rounds/${round.getId}/entries"
        val exported = getAs(app, Some(organizer), path)
        val body = contentAsString(exported)(defaultAwaitTimeout, app.materializer)
        val rows = body.stripPrefix(Bom).split("\r\n").toSeq
        val review = Jsoup.parse(contentAsString(getAs(app, Some(admin), s"/admin/rounds/${round.getId}/files")))
        // the export uploaded as a new round's list: the same files
        status(postMultipart(app, admin, listFields(contest.getId, ""),
          Some(body.getBytes(StandardCharsets.UTF_8)))) must_== SEE_OTHER
        val again = Round.findByContest(contest.getId).filterNot(_.id == round.id).head
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val againReview = Jsoup.parse(contentAsString(getAs(app, Some(admin), s"/admin/rounds/${again.getId}/files")))
        val againLines = Jsoup.parse(contentAsString(getAs(app, Some(admin),
          s"/admin/rounds/${again.getId}/files?tab=lines")))
        (status(exported) === OK) and (rows.head === RoundSourceController.EntriesHeader.mkString(",")) and
          (rows(1) must startWith(s"'-minus.jpg,${pg(1)},File:-minus.jpg,in,fill,")) and
          (rows(1) must contain(s",$sourceId,list,1,eligible,,")) and
          (rows(3) must contain(s",$sourceId,list,3,eligible,manual,")) and
          (review.select(s"a[href='$path']").size === 1) and
          // only its files `in` the round (Q8): the disqualified one listed as not taken, and why
          (inRound(again.getId) === Set(pg(1), pg(2))) and
          (RoundSourceSnapshot.allLines(DistributionSource.currentList(again.getId).get).map(_.shownOutcome) ===
            Seq("found", "found", "skipped_dq")) and
          // counted apart from "not found", with its own status tab on List lines
          (RoundSourceSnapshot.summaries(Seq(again.getId)).get(again.getId).map(s => s.notFound -> s.skipped) ===
            Some(0 -> 1)) and
          (RoundSourceSnapshot.lineCount(DistributionSource.currentList(again.getId).get,
            RoundSourceSnapshot.Show.SkippedLines) === 1) and
          (RoundSourceSnapshot.lineCount(DistributionSource.currentList(again.getId).get,
            RoundSourceSnapshot.Show.NotFoundLines) === 0) and
          // rendered: the source line on Matching files and List lines' status tab
          (againReview.select("#round-review-source").text must contain(
            messages("round.source.summary.skipped", 1))) and
          (againLines.select("#round-source-tab-skipped").text === messages("round.source.show.skipped") + " 1") and
          (status(getAs(app, Some(admin), path)) === OK) and
          (status(getAs(app, Some(juror), path)) === NOT_FOUND) and
          (status(getAs(app, Some(outsider), path, other.getId)) === NOT_FOUND) and
          // 999999: a round id the database never assigns (testing practices §2.1a)
          (status(getAs(app, Some(admin), "/admin/rounds/999999/entries")) === NOT_FOUND) and
          (status(getAs(app, None, path)) === SEE_OTHER)
      }
    }

    "upload again as the same files when names start with ', '= or =, one guard removed (#258)" in {
      val pg = new Pages
      val images =
        Seq(Image(pg(1), "File:'@Beach.jpg", None, None, 1000, 800), Image(pg(2), "File:'=x.jpg", None, None, 1000, 800),
          Image(pg(3), "File:=x.jpg", None, None, 1000, 800))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(images.map(FakeFile(_))))) { implicit app =>
        val (contest, admin) = contestWithFiles(images)
        status(postAs(app, admin, listFields(contest.getId, images.map(_.title).mkString("\n")))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        val body = contentAsString(getAs(app, Some(admin), s"/admin/rounds/${round.getId}/entries"))(defaultAwaitTimeout,
          app.materializer)
        val rows = body.stripPrefix(Bom).split("\r\n").toSeq
        status(postMultipart(app, admin, listFields(contest.getId, ""),
          Some(body.getBytes(StandardCharsets.UTF_8)))) must_== SEE_OTHER
        val again = Round.findByContest(contest.getId).filterNot(_.id == round.id).head
        val lines = RoundSourceSnapshot.allLines(DistributionSource.currentList(again.getId).get)
        // a name starting with ' gets one guard more in this export (the other exports write it as it is)
        (rows.tail.map(_.split(",").head) === Seq("''@Beach.jpg", "''=x.jpg", "'=x.jpg")) and
          (lines.map(_.name) === Seq("'@Beach.jpg", "'=x.jpg", "=x.jpg")) and
          (lines.map(_.shownOutcome).distinct === Seq("found")) and (inRound(again.getId) === Set(pg(1), pg(2), pg(3)))
      }
    }
  }

  "Also add these files to the contest's files" should {

    "link a list's outside files into the contest's files when ticked, so an all-files round counts them [A-36]" in {
      val pg = new Pages
      val inContest = Image(pg(1), "File:In.jpg", None, None, 1000, 800)
      val outside = Image(pg(101), "File:Outside.jpg", None, None, 1000, 800)
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(inContest, outside).map(FakeFile(_))))) {
        implicit app =>
          val (contest, admin) = contestWithFiles(Seq(inContest))
          val all = listFields(contest.getId, "").map { case ("sourceMode", _) => "sourceMode" -> "all"; case p => p }
            .filterNot(_._1 == "sourceFileList")
          status(postAs(app, admin, all)) must_== SEE_OTHER
          val allRound = Round.findByContest(contest.getId).head
          val handler = app.injector.instanceOf[RoundDistributionHandler]
          val before = handler.countNew(allRound.getId)
          status(postAs(app, admin, listFields(contest.getId, "File:Outside.jpg") ++ Confirmed)) must_== SEE_OTHER
          val listRound = Round.findByContest(contest.getId).filterNot(_.id == allRound.id).head
          val category = contestDao.findById(contest.getId).get.categoryId.get
          val linked = linkedIn(category, Seq(pg(1), pg(101)))
          val review = Jsoup.parse(contentAsString(getAs(app, Some(admin), s"/admin/rounds/${listRound.getId}/files")))
          val logged = sql"""SELECT detail FROM contest_change WHERE kind = ${ContestChangeJdbc.RoundCreated}
          ORDER BY id DESC LIMIT 1""".map(_.string(1)).single().get
          // the distribute its fill queues (its params without the choice, its passes its own): the latest job then
          val id = JobJdbc.insert(
            NewJob(RoundDistributionHandler.Kind, Some(contest.getId),
              Some(RoundDistributionHandler.SubjectType), listRound.id,
              params = Json.obj("roundId" -> listRound.getId,
                "mode" -> RoundDistributionHandler.Mode.Distribute)),
            owner = None)
          sql"UPDATE job SET status = 'done' WHERE id = $id".update()
          val afterDistribute =
            Jsoup.parse(contentAsString(getAs(app, Some(admin), s"/admin/rounds/${listRound.getId}/files")))
          (before === 0L) and (inRound(listRound.getId) === Set(pg(101))) and (linked === Set(pg(1), pg(101))) and
            (handler.countNew(allRound.getId) === 1L) and
            (review.select("#round-review-to-contest").text must contain("1")) and
            (afterDistribute.select("#round-review-to-contest").text must contain("1")) and
            // the round's setting (V123), and what its search added (Q7b) with the contest's switch to its own list (Q9)
            (logged must contain("alsoToContest")) and (listRound.alsoToContest must beTrue) and
            (toContestEntries(listRound.getId) === Seq((Some(1L), None))) and
            // the contest has its own file list already: no switch said
            (review.select("#round-review-own-list").isEmpty must beTrue)
      }
    }

    "be refused without “Yes, add them” when ticked, nothing saved, the form saying so at the box (Q9)" in {
      val pg = new Pages
      val outside = Image(pg(101), "File:Outside.jpg", None, None, 1000, 800)
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(outside))))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
        val response = postAs(app, admin, listFields(contest.getId, "File:Outside.jpg") :+ ("listToContest" -> "true"))
        val page = Jsoup.parse(contentAsString(response))
        val extras = postAs(app, admin,
          listFields(contest.getId, "").map { case ("sourceMode", _) => "sourceMode" -> "all"; case p => p }
            .filterNot(_._1 == "sourceFileList") ++ Seq("fileList" -> "File:Outside.jpg", "extrasToContest" -> "true"))
        (status(response) === BAD_REQUEST) and
          (page.select("#listToContestConfirmed-error").text === messages(RoundController.ToContestConfirmKey)) and
          (page.select("#listToContestConfirmed").attr("aria-invalid") === "true") and
          // the contest has its own file list: only that the files can't be taken out again
          (page.select("label[for=listToContestConfirmed]").text === messages("round.to.contest.confirm")) and
          (status(extras) === BAD_REQUEST) and
          (Jsoup.parse(contentAsString(extras)).select("#extrasToContestConfirmed-error").text ===
            messages(RoundController.ToContestConfirmKey)) and
          (Round.findByContest(contest.getId) must beEmpty)
      }
    }

    "leave a list's files the round's only when unticked, as before" in {
      val pg = new Pages
      val inContest = Image(pg(1), "File:In.jpg", None, None, 1000, 800)
      val outside = Image(pg(101), "File:Outside.jpg", None, None, 1000, 800)
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(inContest, outside).map(FakeFile(_))))) {
        implicit app =>
          val (contest, admin) = contestWithFiles(Seq(inContest))
          val categoryBefore = contestDao.findById(contest.getId).get.categoryId
          status(postAs(app, admin, listFields(contest.getId, "File:Outside.jpg"))) must_== SEE_OTHER
          val round = Round.findByContest(contest.getId).head
          val category = contestDao.findById(contest.getId).get.categoryId
          (inRound(round.getId) === Set(pg(101))) and (category === categoryBefore) and
            (linkedIn(category.get, Seq(pg(101))) must beEmpty)
      }
    }

    "link the extra files (Add files) when ticked beside them" in {
      val pg = new Pages
      val inContest = Image(pg(1), "File:In.jpg", None, None, 1000, 800)
      val outside = Image(pg(101), "File:Outside.jpg", None, None, 1000, 800)
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(inContest, outside).map(FakeFile(_))))) {
        implicit app =>
          val (contest, admin) = contestWithFiles(Seq(inContest))
          val fields = listFields(contest.getId, "").map {
            case ("sourceMode", _) => "sourceMode" -> "all"; case p => p
          }
            .filterNot(_._1 == "sourceFileList") ++ Seq("fileList" -> "File:Outside.jpg", "extrasToContest" -> "true",
            "extrasToContestConfirmed" -> "true")
          status(postAs(app, admin, fields)) must_== SEE_OTHER
          val round = Round.findByContest(contest.getId).head
          val category = contestDao.findById(contest.getId).get.categoryId.get
          (inRound(round.getId) === Set(pg(1), pg(101))) and
            (linkedIn(category, Seq(pg(101))) === Set(pg(101))) and
            // an extra files' choice is the add's, not the round's setting; what it added is logged (Q7b)
            (round.alsoToContest must beFalse) and (toContestEntries(round.getId) === Seq((Some(1L), None)))
      }
    }

    "log an edit's Add files choice with the job that links them, and only then (#258)" in {
      val pg = new Pages
      val inContest = Image(pg(1), "File:In.jpg", None, None, 1000, 800)
      val outside = Image(pg(101), "File:Outside.jpg", None, None, 1000, 800)
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(inContest, outside).map(FakeFile(_))))) {
        implicit app =>
          val (contest, admin) = contestWithFiles(Seq(inContest))
          val all = listFields(contest.getId, "").map { case ("sourceMode", _) => "sourceMode" -> "all"; case p => p }
            .filterNot(_._1 == "sourceFileList")
          status(postAs(app, admin, all)) must_== SEE_OTHER
          val round = Round.findByContest(contest.getId).head
          def logged = sql"""SELECT COUNT(*) FROM contest_change WHERE kind = ${ContestChangeJdbc.RoundChanged}
          AND detail LIKE '%extrasToContest%'""".map(_.int(1)).single().get
          val service = app.injector.instanceOf[RoundService]
          val before = logged
          service.distributeNewFiles(round.getId, admin.id, titles = Seq("File:Outside.jpg"), newFiles = false,
            extrasToContest = true)
          val category = contestDao.findById(contest.getId).get.categoryId.get
          (before === 0) and (logged === 1) and
            (linkedIn(category, Seq(pg(101))) === Set(pg(101)))
      }
    }

    "turned on by a re-apply, link the files already in the round, log the setting and the count added (F44, Q7a, Q7b)" in {
      val pg = new Pages
      val inContest = Image(pg(1), "File:In.jpg", None, None, 1000, 800)
      val outside = Image(pg(101), "File:Outside.jpg", None, None, 1000, 800)
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(inContest, outside).map(FakeFile(_))))) {
        implicit app =>
          val (contest, admin) = contestWithFiles(Seq(inContest))
          status(postAs(app, admin, listFields(contest.getId, "File:Outside.jpg"))) must_== SEE_OTHER
          val round = Round.findByContest(contest.getId).head
          val category = contestDao.findById(contest.getId).get.categoryId.get
          val unlinked = linkedIn(category, Seq(pg(101)))
          // the round form shows it unticked; the re-apply posts the same list with the box ticked and confirmed
          val formBefore = Jsoup.parse(contentAsString(getAs(app, Some(admin), s"/admin/rounds/${round.getId}/rules")))
          val reapply = listFields(contest.getId, "File:Outside.jpg").map {
            case ("number", _) => "number" -> round.number.toString
            case p             => p
          } ++ Seq("id" -> round.getId.toString, "reapply" -> "true") ++ Confirmed
          status(postAs(app, admin, reapply)) must_== SEE_OTHER
          val stored = Round.findById(round.getId).get
          val now = contestDao.findById(contest.getId).get.categoryId.get
          val logged = sql"""SELECT detail FROM contest_change
          WHERE kind = ${ContestChangeJdbc.RoundFiltersReapplied} ORDER BY id DESC LIMIT 1""".map(_.string(1)).single()
          val formAfter = Jsoup.parse(contentAsString(getAs(app, Some(admin), s"/admin/rounds/${round.getId}/rules")))
          (unlinked must beEmpty) and (stored.alsoToContest must beTrue) and
            (linkedIn(now, Seq(pg(1), pg(101))) === Set(pg(1), pg(101))) and
            (logged must beSome(contain("alsoToContest"))) and
            (toContestEntries(round.getId) === Seq((Some(1L), None))) and
            (formBefore.select("input[name=listToContest]").hasAttr("checked") must beFalse) and
            (formAfter.select("input[name=listToContest]").hasAttr("checked") must beTrue) and
            // on already: no "Yes, add them" asked again
            (formAfter.select("#listToContestConfirmed").isEmpty must beTrue)
      }
    }

    "refuse a forged re-apply turning it on without the source controls' flag or Yes, add them; nothing written (review of #275)" in {
      val pg = new Pages
      val outside = Image(pg(101), "File:Outside.jpg", None, None, 1000, 800)
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(outside))))) { implicit app =>
        val (contest, admin) = contestWithFiles(Nil)
        status(postAs(app, admin, listFields(contest.getId, "File:Outside.jpg"))) must_== SEE_OTHER
        val round = Round.findByContest(contest.getId).head
        def jobs = sql"SELECT COUNT(*) FROM job WHERE subject_id = ${round.getId}".map(_.int(1)).single().get
        val before = jobs
        val forged = listFields(contest.getId, "File:Outside.jpg").filterNot(_._1 == "sourceControlsShown").map {
          case ("number", _) => "number" -> round.number.toString
          case p             => p
        } ++ Seq("id" -> round.getId.toString, "reapply" -> "true", "listToContest" -> "true")
        val response = postAs(app, admin, forged)
        (status(response) === BAD_REQUEST) and
          (Jsoup.parse(contentAsString(response)).select("#listToContestConfirmed-error").size === 1) and
          (Round.findById(round.getId).map(_.alsoToContest) must beSome(false)) and (jobs === before)
      }
    }

    "on as stored, ask nothing for a re-apply that unticks it and ticks the extra files, as the form shows (review of #275)" in {
      val pg = new Pages
      val inContest = Image(pg(1), "File:In.jpg", None, None, 1000, 800)
      val outside = Image(pg(101), "File:Outside.jpg", None, None, 1000, 800)
      val extra = Image(pg(102), "File:Extra.jpg", None, None, 1000, 800)
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(inContest, outside, extra).map(FakeFile(_))))) {
        implicit app =>
          val (contest, admin) = contestWithFiles(Seq(inContest))
          status(postAs(app, admin, listFields(contest.getId, "File:Outside.jpg") ++ Confirmed)) must_== SEE_OTHER
          val round = Round.findByContest(contest.getId).head
          val form = Jsoup.parse(contentAsString(getAs(app, Some(admin), s"/admin/rounds/${round.getId}/rules")))
          val reapply = listFields(contest.getId, "File:Outside.jpg").map {
            case ("number", _) => "number" -> round.number.toString
            case p             => p
          } ++ Seq("id" -> round.getId.toString, "reapply" -> "true", "fileList" -> "File:Extra.jpg",
            "extrasToContest" -> "true")
          val response = postAs(app, admin, reapply)
          (form.select("#extrasToContestConfirmed").isEmpty must beTrue) and (status(response) === SEE_OTHER) and
            (Round.findById(round.getId).map(_.alsoToContest) must beSome(false))
      }
    }

    "count only the links it adds, as its inserts count them (#258)" in {
      val pg = new Pages
      val images = (pg(1) to pg(3)).map(id => Image(id, s"File:F$id.jpg", None, None, 1000, 800))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil))) { implicit app =>
        contestWithFiles(images)
        val counted = DB.localTx { implicit s =>
          val category = TestData.findOrInsertCategory("Category:Counted")
          (CategoryLinkJdbc.linkCounted(category, Seq(pg(2), pg(1), pg(2))),
            CategoryLinkJdbc.linkCounted(category, Seq(pg(3), pg(2))),
            CategoryLinkJdbc.linkCounted(category, Nil))
        }
        counted === ((2, 1, 0))
      }
    }

    "switch a contest whose files are a category of its own name to its own category first, its files copied" in {
      val pg = new Pages
      val inContest = Image(pg(1), "File:In.jpg", None, None, 1000, 800)
      val outside = Image(pg(101), "File:Outside.jpg", None, None, 1000, 800)
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(inContest, outside).map(FakeFile(_))))) {
        implicit app =>
          val (contest, admin) = contestWithFiles(Seq(inContest))
          val legacy = {
            val id = sql"INSERT INTO category (title) VALUES ('Category:Legacy files')".updateAndReturnGeneratedKey()
            sql"INSERT INTO category_members (category_id, page_id) VALUES ($id, ${pg(1)})".update()
            id
          }
          TestData.setContestCategory(contest.getId, legacy)
          // the form says the switch before it is made: which category's files, how many
          val form = Jsoup.parse(contentAsString(getAs(app, Some(admin), s"/admin/rounds/new?contestId=${contest.getId}")))
          val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
          status(postAs(app, admin, listFields(contest.getId, "File:Outside.jpg") ++ Confirmed)) must_== SEE_OTHER
          val now = contestDao.findById(contest.getId).get.categoryId.get
          val round = Round.findByContest(contest.getId).head
          val entry = sql"""SELECT detail FROM contest_change WHERE kind = ${ContestChangeJdbc.RoundChanged}
          AND detail LIKE '%to_contest%' ORDER BY id DESC LIMIT 1""".map(_.string(1)).single()
          (now must not(beEqualTo(legacy))) and
            (linkedIn(now, Seq(pg(1), pg(101))) === Set(pg(1), pg(101))) and
            // the change log says the contest now uses its own file list, which category it copied and how many (Q9)
            (entry must beSome(contain("Category:Legacy files"))) and
            (form.select("label[for=listToContestConfirmed]").text ===
              messages("round.to.contest.confirm.switch", 1L, "Category:Legacy files")) and
            (toContestEntries(round.getId) === Seq((Some(1L), Some(1L))))
      }
    }

    "never link into a category another contest has too: none linked, said on the review page" in {
      val pg = new Pages
      val inContest = Image(pg(1), "File:In.jpg", None, None, 1000, 800)
      val outside = Image(pg(101), "File:Outside.jpg", None, None, 1000, 800)
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Seq(inContest, outside).map(FakeFile(_))))) {
        implicit app =>
          val (contest, admin) = contestWithFiles(Seq(inContest))
          // the contest's files are a category another contest has too (from before contests had their own)
          val other = TestData.insertContest("WLM", 2026, "Nepal")
          val shared = {
            val id =
              sql"INSERT INTO category (title) VALUES (${Unique.name("Category:Shared")})".updateAndReturnGeneratedKey()
            sql"INSERT INTO category_members (category_id, page_id) VALUES ($id, ${pg(1)})".update()
            id
          }
          Seq(contest.getId, other.getId).foreach(TestData.setContestCategory(_, shared))
          val category = contestDao.findById(contest.getId).get.categoryId
          // the box says nothing would be added, and asks no confirmation
          val form = Jsoup.parse(contentAsString(getAs(app, Some(admin), s"/admin/rounds/new?contestId=${contest.getId}")))
          status(postAs(app, admin,
            listFields(contest.getId, "File:Outside.jpg") :+ ("listToContest" -> "true"))) must_== SEE_OTHER
          val round = Round.findByContest(contest.getId).head
          val review = Jsoup.parse(contentAsString(getAs(app, Some(admin), s"/admin/rounds/${round.getId}/files")))
          val messages = app.injector.instanceOf[MessagesApi].preferred(Seq(Lang("en")))
          (inRound(round.getId) === Set(pg(101))) and (contestDao.findById(
            contest.getId).get.categoryId === category) and
            (linkedIn(category.get, Seq(pg(101))) must beEmpty) and
            (review.select("#round-review-to-contest").text === messages("round.review.to.contest.shared")) and
            (form.select("#listToContest-shared").text === messages("round.to.contest.shared.note")) and
            (form.select("#listToContestConfirmed").isEmpty must beTrue)
      }
    }

    "be refused with the form for an organizer, a juror and another contest's admin" in {
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(Nil))) { implicit app =>
        val (contest, _) = contestWithFiles(Nil)
        val other = TestData.insertContest("WLM", 2026, "Nepal")
        // the admin is contestWithFiles'
        val cast = AuthzCast(contest.getId, other.getId, root = false, admin = false, tag = Unique.tag()).create()
        val csv = Some("filename\nA.jpg\n".getBytes(StandardCharsets.UTF_8))
        val fields = listFields(contest.getId, "") :+ ("listToContest" -> "true")
        val answers =
          Seq(cast.organizer, cast.juror, cast.otherAdmin).map(u => status(postMultipart(app, u, fields, csv)))
        (answers === Seq(FORBIDDEN, FORBIDDEN, FORBIDDEN)) and (Round.findByContest(contest.getId) must beEmpty)
      }
    }
  }

  /** A contest with `images` in its category, and its admin. */
  /** "Also add these files to the contest's files" ticked and "Yes, add them" (V123, Q9). */
  private val Confirmed = Seq("listToContest" -> "true", "listToContestConfirmed" -> "true")

  /** The round's change log entries of what its searches added to the contest's files (path `to_contest`): the count
    * added, and the files copied when the contest switched to its own file list.
    */
  private def toContestEntries(roundId: Long): Seq[(Option[Long], Option[Long])] =
    sql"""SELECT detail FROM contest_change WHERE kind = ${ContestChangeJdbc.RoundChanged}
        ORDER BY id""".map(_.string(1)).list()
      .map(Json.parse)
      .filter(d => (d \ "round").asOpt[Long].contains(roundId) && (d \ "path").asOpt[String].contains("to_contest"))
      .map(d =>
        ((d \ "changed" \ "toContestAdded" \ "to").asOpt[Long],
          (d \ "changed" \ "toContestOwnList" \ "to" \ "copied").asOpt[Long]))

  /** Of `pageIds`, those in the category `categoryId` (its `category_members`). */
  private def linkedIn(categoryId: Long, pageIds: Seq[Long])(implicit s: DBSession): Set[Long] =
    if (pageIds.isEmpty) Set.empty
    else sql"SELECT page_id FROM category_members WHERE category_id = $categoryId AND page_id IN ($pageIds)"
      .map(_.long(1)).list().toSet

  private def contestWithFiles(images: Seq[Image]) = {
    val contest = TestData.insertContest("WLE", 2026, "Nepal")
    TestDb.setSource(contest.getId, Some("Category:Contest"))
    if (images.nonEmpty) {
      addContestFiles(contest.getId, images)
    }
    (contest, TestData.createAccount(User("Admin", Unique.email("admin"), None, Set("admin"), contestId = contest.id)))
  }

  private def inRound(roundId: Long): Set[Long] = RoundImageJdbc.byRound(roundId).map(_.pageId).toSet

  private def listFields(contestId: Long, list: String): Seq[(String, String)] =
    Seq("number" -> "0", "name" -> "Final", "contest" -> contestId.toString, "roles" -> "jury", "rates" -> "1",
      "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "sourceMode" -> "list",
      "sourceControlsShown" -> "true", "sourceFileList" -> list)

  private val Bom = new String(Character.toChars(0xfeff))

  private def getAs(app: Application, user: Option[User], path: String, current: Long = 0L) = {
    val request = FakeRequest(GET, path)
    route(app,
      user.fold(request)(u =>
        request.withSession(((Secured.UserName -> u.email) +:
          (if (current > 0) Seq(Secured.CurrentContestId -> current.toString) else Nil)): _*)))
      .get
  }

  private def postAs(app: Application, user: User, fields: Seq[(String, String)]) =
    route(app,
      FakeRequest(POST, "/admin/rounds/save").withFormUrlEncodedBody(fields: _*)
        .withSession(Secured.UserName -> user.email).withCSRFToken)
      .get

  /** A multipart body as a browser sends the round form: its fields, then the CSV file (if any). */
  private def multipart(fields: Seq[(String, String)], file: Option[Array[Byte]]): ByteString = {
    val parts = fields.map { case (k, v) =>
      ByteString(s"--$Boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n") ++ ByteString(v,
        "UTF-8") ++ ByteString("\r\n")
    } ++ file.map(bytes =>
      ByteString(s"--$Boundary\r\nContent-Disposition: form-data; name=\"${RoundController.SourceFileField}\"; " +
        "filename=\"list.csv\"\r\nContent-Type: text/csv\r\n\r\n") ++ ByteString(bytes) ++ ByteString("\r\n"))
    parts.foldLeft(ByteString.empty)(_ ++ _) ++ ByteString(s"--$Boundary--\r\n")
  }

  private def postMultipart(app: Application, user: User, fields: Seq[(String, String)], file: Option[Array[Byte]],
      headers: (String, String)*) =
    route(app,
      FakeRequest(POST, "/admin/rounds/save")
        .withHeaders((CONTENT_TYPE -> s"multipart/form-data; boundary=$Boundary") +: headers: _*)
        .withSession(Secured.UserName -> user.email).withCSRFToken,
      multipart(fields, file)).get

  /** A browser's url-encoded form post through the release's filters, with the session's CSRF token. */
  private def browserUrlEncoded(app: Application, user: User, token: String, fields: Seq[(String, String)]) = {
    def enc(text: String) = URLEncoder.encode(text, "UTF-8")
    route(app,
      FakeRequest(POST, "/admin/rounds/save")
        .withHeaders(CONTENT_TYPE -> "application/x-www-form-urlencoded", HOST -> "localhost")
        .withSession(Secured.UserName -> user.email, "csrfToken" -> token),
      ByteString(fields.map { case (k, v) => s"${enc(k)}=${enc(v)}" }.mkString("&"))).get
  }

  /** [[postMultipart]] through the release's filters, the session's CSRF token `token` (the body carries it or not). */
  private def browserMultipart(app: Application, user: User, token: String, fields: Seq[(String, String)],
      file: Option[Array[Byte]]) =
    route(app,
      FakeRequest(POST, "/admin/rounds/save")
        .withHeaders(CONTENT_TYPE -> s"multipart/form-data; boundary=$Boundary", HOST -> "localhost")
        .withSession(Secured.UserName -> user.email, "csrfToken" -> token),
      multipart(fields, file)).get
}
