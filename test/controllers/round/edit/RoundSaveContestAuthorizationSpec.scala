package controllers
package round.edit

import db.scalikejdbc._
import flow.Phase
import org.apache.pekko.util.ByteString
import org.intracer.wmua.Image
import org.jsoup.Jsoup
import org.jsoup.nodes.{Document, FormElement}
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import scalikejdbc._
import services.distribution.{DistributionSource, RoundSourceSnapshot}
import services.imports.{FakeCommonsSource, FakeFile}
import testkit.CsrfTestApp.{token, withCsrfApp}
import testkit.SharedWikimedia.Fakes
import testkit.TestData
import testkit.{AppDbSpec, RoundFormSource, RoundPhaseFixtures}

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** The round form's save (`POST /admin/rounds/save`, [[RoundController.saveRound]]) of an account that is in two contests,
  * whose session is in the other one: the save is checked as the user in the round's contest ([[Secured.inContest]]),
  * a new round's in its posted contest, and the session's contest is not switched by the POST (secure-coding §9). An
  * admin of contest A saves a round of A with the session in contest B (any role there) as with the session in A: each
  * section of File rules of a round given out, the one form of a round being set up (a re-apply and a plain save), a
  * new round of A. Nobody gains: an organizer, a juror and an inactive membership of A (each an admin of B), B's admin
  * only and a series admin whose series does not reach A get the 403 page with the session in A and in their other
  * contest, nothing saved; the signed out the sign-in page; a POST without the CSRF token the 403; root as before. A
  * posted `contest` never decides: a section saves the round as stored, the one form naming another contest is refused.
  */
class RoundSaveContestAuthorizationSpec extends AppDbSpec with RoundPhaseFixtures {

  private implicit val autoSession: DBSession = AutoSession

  /** A request's account: signed in as `email` (None: signed out), the session's contest `current`. */
  private final case class Who(name: String, email: Option[String], current: Option[Long])

  private def withSession[A](request: FakeRequest[A], who: Who): FakeRequest[A] =
    who.email.fold(request)(e =>
      request.withSession((Seq(Secured.UserName -> e) ++
        who.current.map(Secured.CurrentContestId -> _.toString)): _*))

  private def doc(app: Application, who: Who, path: String): Document = {
    val result =
      route(app, withSession(FakeRequest(GET, path).withHeaders(ACCEPT_LANGUAGE -> "en"), who).withCSRFToken).get
    status(result) aka s"${who.name} $path" must_== OK
    Jsoup.parse(contentAsString(result))
  }

  /** The fields a browser posts for `form` (as RoundRulesPageSpec's): enabled named controls, a box only ticked. */
  private def posted(form: FormElement): Seq[(String, String)] =
    form.elements.asScala.toSeq.filter(e =>
      e.hasAttr("name") && !e.hasAttr("disabled") && e.tagName != "button").flatMap { e =>
      val name = e.attr("name")
      e.tagName match {
        case "select" =>
          val selected = e.select("option[selected]").asScala.toSeq
          val chosen =
            if (selected.nonEmpty || e.hasAttr("multiple")) selected else e.select("option").asScala.toSeq.take(1)
          chosen.map(o => name -> (if (o.hasAttr("value")) o.attr("value") else o.text))
        case "textarea" => Seq(name -> e.wholeText)
        case _          => e.attr("type").toLowerCase match {
            case "checkbox" | "radio" =>
              if (e.hasAttr("checked")) Seq(name -> (if (e.hasAttr("value")) e.attr("value") else "on")) else Nil
            case "submit" | "button" | "file" | "image" | "reset" => Nil
            case _                                                => Seq(name -> e.attr("value"))
          }
      }
    }.filterNot(_._1 == "csrfToken")

  private def save(app: Application, who: Who, fields: Seq[(String, String)]): Future[Result] =
    route(app,
      withSession(
        FakeRequest(POST, "/admin/rounds/save").withHeaders(ACCEPT_LANGUAGE -> "en")
          .withFormUrlEncodedBody(fields: _*),
        who).withCSRFToken)
      .get

  /** What the save answers, a round's id as `{id}`: "403", "400", "sign-in", "303 to <location>". */
  private def answer(result: Future[Result]): String = status(result) match {
    case SEE_OTHER | FOUND if redirectLocation(result).exists(_.startsWith("/auth")) => "sign-in"
    case SEE_OTHER | FOUND => s"${status(result)} to " + redirectLocation(result).getOrElse("")
        .replaceAll("/admin/rounds/\\d+/", "/admin/rounds/{id}/")
    case code => code.toString
  }

  /** Whether the result moved the session to contest `to`: a POST never switches it. */
  private def switchedTo(result: Future[Result], to: Long): Boolean =
    session(result).get(Secured.CurrentContestId).contains(to.toString)

  private def renamed(fields: Seq[(String, String)], name: String): Seq[(String, String)] =
    fields.map { case ("name", _) => "name" -> name; case other => other }

  private def withField(fields: Seq[(String, String)], key: String, value: String): Seq[(String, String)] =
    fields.filterNot(_._1 == key) :+ (key -> value)

  private def rules(r: Round) = s"/admin/rounds/${r.getId}/rules"

  /** File rules' forms that post to the save, by their section (a round given out); None: the one form. */
  private def saveForms(d: Document): Seq[(Option[String], Seq[(String, String)])] =
    d.select("form").asScala.toSeq.collect {
      case f: FormElement if f.attr("action").startsWith("/admin/rounds/save") =>
        val fields = posted(f)
        fields.collectFirst { case (RoundRulesPage.SectionField, s) => s } -> fields
    }

  private def oneForm(d: Document): Seq[(String, String)] =
    posted(d.selectFirst("form#round-form").asInstanceOf[FormElement])

  private val hash = testkit.TestPasswords.secretHash

  private def account(email: String, role: String, contest: Long): User =
    TestData.createAccountIn(User(email, email, None, Set(role), Some(hash), Some(contest)))

  /** An admin of contest `a` with `role` in contest `b`. */
  private def twoContests(a: PhaseContest, b: PhaseContest, role: String): User = {
    val u = account(s"two-$role@example.com", User.ADMIN_ROLE, a.id)
    UserContestJdbc.createMembership(u.getId, b.id, role) must beTrue
    u
  }

  private def jobsOf(r: Round): Long =
    sql"SELECT COUNT(*) FROM job WHERE subject_id = ${r.getId}".map(_.long(1)).single().getOrElse(0L)

  /** `body`'s answer and the lines it logged on `security.authz`. */
  private def authzLines[A](body: => A): (A, Seq[String]) = {
    val logger = org.slf4j.LoggerFactory.getLogger("security.authz").asInstanceOf[ch.qos.logback.classic.Logger]
    val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]
    appender.start()
    logger.addAppender(appender)
    val answered = try body
    finally logger.detachAppender(appender)
    answered -> appender.list.asScala.toSeq.map(_.getFormattedMessage)
  }

  /** An account with a live "Series admin" grant of a series of A from `fromYear` (A's year: Admin in A; a later year:
    * Organizer there), no row in A, and `role` in contest B.
    */
  private def seriesAccount(a: PhaseContest, b: PhaseContest, email: String, fromYear: Int, role: String): User = {
    import services.series.{ContestSeries, SeriesAdmins}
    val series = ContestSeries.createSeriesTx("Ukraine", Some("wlm"), Some("Ukraine"), None, a.root.getId).toOption.get
    ContestSeries.setSeries(a.id, Some(series), a.root.getId, None) must beRight
    val u = account(email, "organizer", a.id)
    SeriesAdmins.grant(a.root, series, u.getId, Some(fromYear), None) must beRight
    UserContestJdbc.delete(u.getId, a.id)
    UserContestJdbc.createMembership(u.getId, b.id, role) must beTrue
    u
  }

  "the save of a round by an admin of its contest whose session is in another of their contests" should {

    "save each section of File rules of a round given out as with the session in the round's contest, not switching the session" in {
      testDbApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        val seen = for {
          role <- Seq(User.ADMIN_ROLE, "organizer", "jury")
          u = twoContests(a, b, role)
        } yield {
          def run(current: Long) = {
            val r = roundIn(a, Phase.Open)
            val forms = saveForms(doc(app, Who("in A", Some(u.email), Some(a.id)), rules(r)))
            val name = s"$role in ${if (current == a.id) "A" else "B"}"
            val results = forms.map { case (section, fields) =>
              section -> save(app, Who(role, Some(u.email), Some(current)),
                if (section.contains(RoundRulesPage.Name)) renamed(fields, name) else fields)
            }
            (results.map { case (s, res) => s -> answer(res) }, results.exists(x => switchedTo(x._2, a.id)),
              Round.findById(r.getId).flatMap(_.name).contains(name))
          }
          val (inA, _, savedInA) = run(a.id)
          val (inB, switchedFromB, savedInB) = run(b.id)
          (role, inA, inB, switchedFromB, savedInA, savedInB)
        }
        forall(seen) { case (role, inA, inB, switchedFromB, savedInA, savedInB) =>
          ((role -> inB) === (role -> inA)) and
            (inA must contain(Some(RoundRulesPage.Name) -> "303 to /admin/rounds/{id}/rules")) and
            (inB.map(_._2) must not(contain("403"))) and
            ((role -> switchedFromB) === (role -> false)) and (savedInA must beTrue) and ((role -> savedInB) === (role -> true))
        } and (RoundImageInvariants.all() must beEmpty)
      }
    }

    "save the one form of a round being set up (a re-apply, a plain save) and a new round of their contest as with the session there, not switching the session" in {
      testDbApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        val seen = for {
          role <- Seq(User.ADMIN_ROLE, "organizer", "jury")
          u = twoContests(a, b, role)
        } yield {
          def run(current: Long) = {
            val who = Who(role, Some(u.email), Some(current))
            val inA = Who("in A", Some(u.email), Some(a.id))
            val ready = roundIn(a, Phase.Ready)
            val reapply = save(app, who, renamed(oneForm(doc(app, inA, rules(ready))), s"$role re-applied"))
            val plain = roundIn(a, Phase.Ready)
            val saved =
              save(app, who, renamed(oneForm(doc(app, inA, rules(plain))), s"$role saved").filterNot(_._1 == "reapply"))
            val before = Round.findByContest(a.id).size
            val created = save(app, who,
              RoundFormSource.withSource(
                renamed(oneForm(doc(app, inA, s"/admin/rounds/new?contestId=${a.id}")), s"$role new")))
            val results = Seq(reapply, saved, created)
            (results.map(answer), results.exists(switchedTo(_, a.id)),
              Seq(Round.findById(ready.getId).flatMap(_.name), Round.findById(plain.getId).flatMap(_.name)),
              Round.findByContest(a.id).size - before)
          }
          (role, run(a.id), run(b.id))
        }
        forall(seen) { case (role, (inA, _, namesA, newA), (inB, switchedFromB, namesB, newB)) =>
          ((role -> inB) === (role -> inA)) and
            (inA === Seq("303 to /admin/rounds/{id}/files", "303 to /admin/rounds/{id}/rules",
              "303 to /admin/rounds/{id}/files")) and
            ((role -> switchedFromB) === (role -> false)) and
            (namesA === Seq(Some(s"$role re-applied"),
              Some(s"$role saved"))) and ((role -> namesB) === (role -> namesA)) and
            ((role -> (newA, newB)) === (role -> (1, 1)))
        } and (Round.findByContest(b.id) must beEmpty) and (RoundImageInvariants.all() must beEmpty)
      }
    }

    "answer the admin who judges the open round as from the round's contest: the conflicts' Save and the name saved (the maintainer, 2026-12-10; the conflicts' Save was refused)" in {
      testDbApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        UserContestJdbc.createMembership(a.adminJuror.getId, b.id, User.ADMIN_ROLE) must beTrue
        val open = roundIn(a, Phase.Open)
        val forms = saveForms(doc(app, Who("admin", Some(a.admin.email), Some(a.id)), rules(open)))
        def run(current: Long) = {
          val results = forms.map { case (section, fields) =>
            section -> save(app, Who("admin juror", Some(a.adminJuror.email), Some(current)),
              if (section.contains(RoundRulesPage.Name)) renamed(fields, s"judged $current") else fields)
          }
          (results.map { case (sct, r) => sct -> answer(r) },
            results.exists(x => switchedTo(x._2, a.id)), Round.findById(open.getId).flatMap(_.name))
        }
        val (inA, _, nameA) = run(a.id)
        val (inB, switched, nameB) = run(b.id)
        (inA must contain(Some(RoundRulesPage.Coi) -> "303 to /admin/rounds/{id}/rules")) and
          (inA must contain(Some(RoundRulesPage.Name) -> "303 to /admin/rounds/{id}/rules")) and
          (inB.filterNot(_._1.contains(RoundRulesPage.Coi)) === inA.filterNot(_._1.contains(RoundRulesPage.Coi))) and
          (switched must beFalse) and
          (nameA must beSome(s"judged ${a.id}")) and (nameB must beSome(s"judged ${b.id}")) and
          (RoundImageInvariants.all() must beEmpty)
      }
    }

    "save for a series admin whose series reaches the round's contest as from that contest, the session in their other contest" in {
      testDbApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        val series = seriesAccount(a, b, "series@example.com", a.contest.year, User.ADMIN_ROLE)
        val admin = Who("admin", Some(a.admin.email), Some(a.id))
        def run(current: Long) = {
          val who = Who("series", Some(series.email), Some(current))
          val open = roundIn(a, Phase.Open)
          val ready = roundIn(a, Phase.Ready)
          val name = saveForms(doc(app, admin, rules(open))).collectFirst { case (Some(RoundRulesPage.Name), f) =>
            f
          }.get
          val before = Round.findByContest(a.id).size
          val results = Seq(
            save(app, who, renamed(name, s"series $current")),
            save(app, who, renamed(oneForm(doc(app, admin, rules(ready))), s"series re-applied $current")),
            save(app, who,
              RoundFormSource.withSource(renamed(oneForm(doc(app, admin, s"/admin/rounds/new?contestId=${a.id}")),
                s"series new $current"))))
          (results.map(answer), results.exists(switchedTo(_, a.id)),
            Seq(open, ready).map(r => Round.findById(r.getId).flatMap(_.name)), Round.findByContest(a.id).size - before)
        }
        val (inA, _, namesA, newA) = run(a.id)
        val (inB, switched, namesB, newB) = run(b.id)
        (inB === inA) and
          (inA === Seq("303 to /admin/rounds/{id}/rules", "303 to /admin/rounds/{id}/files",
            "303 to /admin/rounds/{id}/files")) and
          (switched must beFalse) and
          (namesA === Seq(Some(s"series ${a.id}"), Some(s"series re-applied ${a.id}"))) and
          (namesB === Seq(Some(s"series ${b.id}"), Some(s"series re-applied ${b.id}"))) and
          ((newA, newB) === ((1, 1))) and (RoundImageInvariants.all() must beEmpty)
      }
    }

    "save an uploaded CSV list (multipart) of a new round of their contest as with the session there" in {
      val listed = Seq(FakeFile(Image(900001L, "File:Listed one.jpg", None, None, 1000, 800)),
        FakeFile(Image(900002L, "File:Listed two.jpg", None, None, 1000, 800)))
      testDbAppFaking(Fakes.commons(new FakeCommonsSource(listed))) { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        val both = twoContests(a, b, User.ADMIN_ROLE)
        val boundary = "----wlxjuryTestBoundary7MA4YWxk"
        def multipart(fields: Seq[(String, String)], csv: String): ByteString =
          fields.map { case (k, v) =>
            ByteString(s"--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n") ++ ByteString(v,
              "UTF-8") ++ ByteString("\r\n")
          }.foldLeft(ByteString.empty)(_ ++ _) ++
            ByteString(s"--$boundary\r\nContent-Disposition: form-data; name=\"${RoundController.SourceFileField}\"; " +
              "filename=\"list.csv\"\r\nContent-Type: text/csv\r\n\r\n") ++ ByteString(csv, "UTF-8") ++ ByteString(
              "\r\n") ++
            ByteString(s"--$boundary--\r\n")
        def run(current: Long) = {
          val fields = Seq("number" -> "0", "name" -> s"Listed $current", "contest" -> a.id.toString, "roles" -> "jury",
            "rates" -> "1", "minMpx" -> "No", "minSize" -> "No", "mediaType" -> "all", "sourceMode" -> "list",
            "sourceControlsShown" -> "true", "sourceFileList" -> "")
          val result = route(app,
            FakeRequest(POST, "/admin/rounds/save")
              .withHeaders(CONTENT_TYPE -> s"multipart/form-data; boundary=$boundary", ACCEPT_LANGUAGE -> "en")
              .withSession(Secured.UserName -> both.email, Secured.CurrentContestId -> current.toString).withCSRFToken,
            multipart(fields, "filename\r\nListed one.jpg\r\nListed two.jpg\r\n")).get
          val answered = answer(result)
          val round = Round.findByContest(a.id).find(_.name.contains(s"Listed $current"))
          val lines = round.flatMap(r => DistributionSource.currentList(r.getId))
            .map(id => RoundSourceSnapshot.allLines(id).map(l => (l.number, l.shownOutcome, l.pageId)))
          (answered, switchedTo(result, a.id), lines)
        }
        val (inA, _, linesA) = run(a.id)
        val (inB, switched, linesB) = run(b.id)
        (inB === inA) and (inA === "303 to /admin/rounds/{id}/files") and (switched must beFalse) and
          (linesA must beSome(
            Seq((2, "found", Some(900001L)), (3, "found", Some(900002L))))) and (linesB === linesA) and
          (Round.findByContest(b.id) must beEmpty) and (RoundImageInvariants.all() must beEmpty)
      }
    }
  }

  "the save of a round of contest A" should {

    "be refused (403), with the session in A and in the account's other contest, to an organizer, a juror and an inactive membership of A (each an admin of B), B's admin only and a series admin whose series does not reach A; the signed out sent to sign in; nothing saved" in {
      testDbApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        Seq(a.organizer, a.jurors.head).foreach(u =>
          UserContestJdbc.createMembership(u.getId, b.id, User.ADMIN_ROLE) must beTrue)
        val inactive = account("inactive@example.com", User.ADMIN_ROLE, a.id)
        UserContestJdbc.updateRole(inactive.getId, a.id, User.NO_ROLE)
        UserContestJdbc.createMembership(inactive.getId, b.id, User.ADMIN_ROLE) must beTrue
        // a series of one other contest: its series admin has a derived admin role there, none in A
        val root = User.findById(a.root.getId).get
        val seriesId =
          services.series.ContestSeries.createSeriesTx("Nepal", Some("wlm"), Some("Nepal"), None, root.getId)
            .toOption.get
        val s = ContestJuryJdbc.create(None, "Wiki Loves Monuments", java.time.Year.now().getValue, "Nepal")
        services.series.ContestSeries.setSeries(s.getId, Some(seriesId), root.getId, None) must beRight
        val series = account("series@example.com", "organizer", s.getId)
        services.series.SeriesAdmins.grant(root, seriesId, series.getId, None, None) must beRight
        UserContestJdbc.delete(series.getId, s.getId)

        val open = roundIn(a, Phase.Open)
        val ready = roundIn(a, Phase.Ready)
        val admin = Who("admin", Some(a.admin.email), Some(a.id))
        val name = saveForms(doc(app, admin, rules(open))).collectFirst { case (Some(RoundRulesPage.Name), f) => f }.get
        val setUp = oneForm(doc(app, admin, rules(ready)))
        val newOne = RoundFormSource.withSource(oneForm(doc(app, admin, s"/admin/rounds/new?contestId=${a.id}")))
        val posts = Seq("name section" -> name, "re-apply" -> setUp, "plain save" -> setUp.filterNot(_._1 == "reapply"),
          "new round" -> newOne).map { case (what, f) => what -> renamed(f, "Intruder") }
        val (rounds, jobs) = (Round.findByContest(a.id).size, jobsOf(ready))

        val accounts = Seq(("organizer", a.organizer.email, b.id), ("juror", a.jurors.head.email, b.id),
          ("inactive", inactive.email, b.id), ("other admin", b.admin.email, b.id),
          ("series admin", series.email, s.getId))
        val answers = for {
          (who, email, other) <- accounts
          current <- Seq(a.id, other)
          (what, fields) <- posts
        } yield (who, current == a.id, what, answer(save(app, Who(who, Some(email), Some(current)), fields)))
        val signedOut = posts.map { case (what, f) => what -> answer(save(app, Who("signed out", None, None), f)) }

        (answers.filterNot(_._4 == "403") must beEmpty) and
          (signedOut.filterNot(_._2 == "sign-in") must beEmpty) and
          (Round.findById(open.getId).flatMap(_.name) must not(beSome("Intruder"))) and
          (Round.findById(ready.getId).flatMap(_.name) must not(beSome("Intruder"))) and
          (Round.findByContest(a.id).size === rounds) and (jobsOf(
            ready) === jobs) and (RoundImageInvariants.all() must beEmpty)
      }
    }

    "be refused (403) to a series organizer of A (a grant from a later year) who is an admin of B, with the session in A and in B, nothing saved" in {
      testDbApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        val series = seriesAccount(a, b, "series-organizer@example.com", a.contest.year + 1, User.ADMIN_ROLE)
        val open = roundIn(a, Phase.Open)
        val ready = roundIn(a, Phase.Ready)
        val admin = Who("admin", Some(a.admin.email), Some(a.id))
        val name = saveForms(doc(app, admin, rules(open))).collectFirst { case (Some(RoundRulesPage.Name), f) => f }.get
        val setUp = oneForm(doc(app, admin, rules(ready)))
        val newOne = RoundFormSource.withSource(oneForm(doc(app, admin, s"/admin/rounds/new?contestId=${a.id}")))
        val rounds = Round.findByContest(a.id).size
        val answers = for {
          current <- Seq(a.id, b.id)
          fields <- Seq(name, setUp, setUp.filterNot(_._1 == "reapply"), newOne)
        } yield answer(save(app, Who("series organizer", Some(series.email), Some(current)), renamed(fields, "Intruder")))
        (answers === Seq.fill(8)("403")) and
          (Seq(open, ready).flatMap(r => Round.findById(r.getId).flatMap(_.name)) must not(contain("Intruder"))) and
          (Round.findByContest(a.id).size === rounds) and (RoundImageInvariants.all() must beEmpty)
      }
    }

    "save for root as before, whatever the session's contest" in {
      testDbApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        val open = roundIn(a, Phase.Open)
        val name = saveForms(doc(app, Who("admin", Some(a.admin.email), Some(a.id)), rules(open)))
          .collectFirst { case (Some(RoundRulesPage.Name), f) => f }.get
        val answers = Seq(Some(a.id), Some(b.id), None).map(c =>
          answer(save(app, Who("root", Some(a.root.email), c), renamed(name, s"root ${c.getOrElse(0L)}"))))
        (answers === Seq.fill(3)("303 to /admin/rounds/{id}/rules")) and
          (Round.findById(open.getId).flatMap(_.name) must beSome(
            "root 0")) and (RoundImageInvariants.all() must beEmpty)
      }
    }

    "be decided by the round's own contest, never a posted one: a section saves the round as stored; the one form naming another contest is refused (403), nothing saved" in {
      testDbApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        val both = twoContests(a, b, User.ADMIN_ROLE)
        val open = roundIn(a, Phase.Open)
        val ready = roundIn(a, Phase.Ready)
        val inA = Who("in A", Some(both.email), Some(a.id))
        val name =
          withField(saveForms(doc(app, inA, rules(open))).collectFirst { case (Some(RoundRulesPage.Name), f) => f }.get,
            "contest", b.id.toString)
        val setUp = withField(oneForm(doc(app, inA, rules(ready))), "contest", b.id.toString)
        val sections =
          Seq(a.id, b.id).map(c => answer(save(app, Who("both", Some(both.email), Some(c)), renamed(name, s"crafted $c"))))
        val forms = for {
          (who, email) <- Seq("both" -> both.email, "B's admin" -> b.admin.email)
          current <- Seq(a.id, b.id)
          fields <- Seq(setUp, setUp.filterNot(_._1 == "reapply"))
        } yield (who, current, answer(save(app, Who(who, Some(email), Some(current)), renamed(fields, "Crafted"))))
        (sections === Seq.fill(2)("303 to /admin/rounds/{id}/rules")) and
          (Round.findById(open.getId).map(r => (r.contestId, r.name)) must beSome((a.id, Some(s"crafted ${b.id}")))) and
          (forms.filterNot(_._3 == "403") must beEmpty) and
          (Round.findById(ready.getId).map(r => (r.contestId, r.name)) must beSome((a.id, ready.name))) and
          (Round.findByContest(b.id) must beEmpty) and (RoundImageInvariants.all() must beEmpty)
      }
    }

    "log its 403 on security.authz with the account by id only" in {
      testDbApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        UserContestJdbc.createMembership(a.organizer.getId, b.id, User.ADMIN_ROLE) must beTrue
        val open = roundIn(a, Phase.Open)
        val admin = Who("admin", Some(a.admin.email), Some(a.id))
        val name = saveForms(doc(app, admin, rules(open))).collectFirst { case (Some(RoundRulesPage.Name), f) => f }.get
        val newOne = RoundFormSource.withSource(oneForm(doc(app, admin, s"/admin/rounds/new?contestId=${a.id}")))
        val logger = org.slf4j.LoggerFactory.getLogger("security.authz").asInstanceOf[ch.qos.logback.classic.Logger]
        val appender = new ch.qos.logback.core.read.ListAppender[ch.qos.logback.classic.spi.ILoggingEvent]
        appender.start()
        logger.addAppender(appender)
        val answers =
          try Seq(name, newOne).map(f => answer(save(app, Who("organizer", Some(a.organizer.email), Some(b.id)), f)))
          finally logger.detachAppender(appender)
        val lines = appender.list.asScala.toSeq.map(_.getFormattedMessage)
        (answers === Seq("403", "403")) and (lines must haveSize(2)) and
          forall(lines)(l =>
            (l must contain(s"accountId=${a.organizer.getId} ")) and (l must not(contain("@"))) and
              (l must contain(s"targetContestId=${a.id} "))) and (RoundImageInvariants.all() must beEmpty)
      }
    }

    "log a round of A posted as of contest B with the round's denial (round_in_other_contest, its contest A), the account by id only: the one form valid and with an error, in either session" in {
      testDbApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        val both = twoContests(a, b, User.ADMIN_ROLE)
        val ready = roundIn(a, Phase.Ready)
        val setUp =
          withField(oneForm(doc(app, Who("in A", Some(both.email), Some(a.id)), rules(ready))), "contest", b.id.toString)
        val posts = Seq(renamed(setUp, "Crafted"), withField(renamed(setUp, "Crafted"), "number", "x"))
        val (answers, lines) = authzLines(for {
          current <- Seq(a.id, b.id)
          fields <- posts
        } yield answer(save(app, Who("both", Some(both.email), Some(current)), fields)))
        (answers === Seq.fill(4)("403")) and (lines must haveSize(4)) and
          forall(lines)(l =>
            (l must contain(s"accountId=${both.getId} ")) and (l must not(contain("@"))) and
              (l must contain(s"targetContestId=${a.id} ")) and
              (l must contain(s"resource=\"round:${ready.getId}\"")) and
              (l must contain("reason=round_in_other_contest"))) and
          (Round.findById(ready.getId).map(r => (r.contestId, r.name)) must beSome((a.id, ready.name))) and
          (RoundImageInvariants.all() must beEmpty)
      }
    }

    "need the CSRF token, with the session in the other contest too" in {
      withCsrfApp { app =>
        val a = phaseContest()
        val b = phaseContest("WLE", "Nepal")
        val both = twoContests(a, b, User.ADMIN_ROLE)
        val open = roundIn(a, Phase.Open)
        val sessionToken = token(app)
        def post(name: String, csrf: Boolean) =
          route(app,
            FakeRequest(POST, "/admin/rounds/save")
              .withHeaders(COOKIE -> "PLAY_SESSION=signed-in", ACCEPT -> "text/html")
              .withSession(Secured.UserName -> both.email, Secured.CurrentContestId -> b.id.toString,
                "csrfToken" -> sessionToken)
              .withFormUrlEncodedBody(
                (Seq(RoundRulesPage.SectionField -> RoundRulesPage.Name, "id" -> open.getId.toString,
                  "name" -> name) ++ (if (csrf) Seq("csrfToken" -> sessionToken) else Nil)): _*))
            .get
        val without = status(post("No token", csrf = false))
        val nameAfter = Round.findById(open.getId).flatMap(_.name)
        val withToken = post("With token", csrf = true)
        (without === FORBIDDEN) and (nameAfter must not(beSome("No token"))) and
          (status(withToken) === SEE_OTHER) and (switchedTo(withToken, a.id) must beFalse) and
          (Round.findById(open.getId).flatMap(_.name) must beSome(
            "With token")) and (RoundImageInvariants.all() must beEmpty)
      }
    }
  }
}
