package controllers
package round.files

import db.scalikejdbc._
import flow.Phase
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import play.api.Application
import play.api.mvc.Result
import play.api.test.CSRFTokenHelper._
import play.api.test.FakeRequest
import testkit.SignIn._
import testkit.TestData
import testkit.{RoundPhaseFixtures, ScopedAppDbSpec}
import ua.org.wikimedia.wlx.jury.CommentJdbc

import scala.concurrent.Future
import scala.jdk.CollectionConverters._

/** Where a comment posted from Matching files' large view of a file (`RoundReviewController.file`, its form built by
  * `ContestFilesView.commentUrl`) leads: back to that large view, in its tab, region and country, with the Rounds
  * page's filter and `back=dq` if it carried it, at `#comments`, whatever the round's state (the maintainer,
  * 2026-12-06): for a round given out and open as for one in review. A juror's comment from the round's voting large
  * view returns there as before, also with a crafted `review` parameter; who may comment does not change. From either
  * form a blank text (empty or only whitespace) is never saved (the maintainer, 2026-12-06); any other is saved as typed.
  */
class FilesCommentReturnSpec extends ScopedAppDbSpec with RoundPhaseFixtures {

  private val q = "status=active&order=newest"

  private def files(r: Long) = s"/admin/rounds/$r/files"

  private def signed[A](user: User, contestId: Long, base: FakeRequest[A]) =
    base.signedInAs(user, Some(contestId)).withCSRFToken

  private def view(app: Application, user: User, contestId: Long, path: String): Future[Result] =
    route(app, signed(user, contestId, FakeRequest(GET, path))).get

  private def doc(app: Application, user: User, contestId: Long, path: String): Document =
    Jsoup.parse(contentAsString(view(app, user, contestId, path)))

  /** The page's comment form: its own action and hidden fields (the CSRF token aside, the request carries its own). */
  private def form(d: Document): Option[(String, Seq[(String, String)])] =
    Option(d.selectFirst("form#addComment")).map { f =>
      (f.attr("action"),
        f.select("input[type=hidden]").asScala.toSeq.filter(_.attr("name") != "csrfToken")
          .map(i => i.attr("name") -> i.attr("value")))
    }

  private def send(app: Application, user: User, contestId: Long, action: String, fields: Seq[(String, String)],
      text: String): Future[Result] =
    route(app,
      signed(user, contestId, FakeRequest(POST, action).withFormUrlEncodedBody((fields :+ ("text" -> text)): _*))).get

  private def written(contestId: Long, round: Long, pageId: Long, user: User, text: String): Boolean =
    CommentJdbc.findBySubjectAndContest(pageId, contestId)
      .exists(c => c.roundId == round && user.id.contains(c.userId) && c.body == text)

  /** The number of the round's comments on the file. */
  private def roundComments(contestId: Long, round: Long, pageId: Long): Int =
    CommentJdbc.findBySubjectAndContest(pageId, contestId).count(_.roundId == round)

  /** The large view the redirect leads to, followed: its status and whether it shows the comment. */
  private def followed(app: Application, user: User, contestId: Long, location: Option[String], text: String)
      : (Int, Boolean) =
    location.fold((0, false)) { l =>
      val res = view(app, user, contestId, l.takeWhile(_ != '#'))
      (status(res), contentAsString(res).contains(text))
    }

  "a comment posted from Matching files' large view of an open round's file" should {

    "be saved and return to that large view (its tab, the Rounds filter, back=dq, #comments), for its admin and its organizer" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val p = c.id * 1000 + 1
        val seen = for {
          (who, user) <- Seq("admin" -> c.admin, "organizer" -> c.organizer)
          back <- Seq(false, true)
        } yield {
          val large = s"${files(r)}/file/$p?${if (back) "back=dq&" else ""}$q"
          val text = s"a note by the $who, back $back"
          val got = form(doc(app, user, c.id, large)).map { case (action, fields) =>
            val res = send(app, user, c.id, action, fields, text)
            (status(res), redirectLocation(res))
          }
          val want = s"${files(r)}/file/$p?${if (back) "back=dq&" else ""}$q#comments"
          (who, back, got, written(c.id, r, p, user, text), want, followed(app, user, c.id, got.flatMap(_._2), text))
        }
        seen.filterNot { case (_, _, got, saved, want, follow) =>
          got.contains((SEE_OTHER, Some(want))) && saved && follow == ((OK, true))
        } must beEmpty
      }
    }

    "return to the large view in the region it was made in, from its tab" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val p = c.id * 1000 + 2
        val large = s"${files(r)}/file/$p?tab=in&region=80&$q"
        val got = form(doc(app, c.admin, c.id, large)).map { case (action, fields) =>
          val res = send(app, c.admin, c.id, action, fields, "a note in the region")
          (status(res), redirectLocation(res))
        }
        val location = got.flatMap(_._2)
        (got must beSome) and (got.map(_._1) must beSome(SEE_OTHER)) and
          (location must beSome(s"${files(r)}/file/$p?region=80&$q#comments")) and
          written(c.id, r, p, c.admin, "a note in the region") and
          (followed(app, c.admin, c.id, location, "a note in the region") === ((OK, true)))
      }
    }

    // a blank text binds (the form's `text`) and is never saved (the maintainer, 2026-12-06): back to the same view
    "save nothing for an empty or a whitespace-only text, and return to the same large view; a text with inner spaces and newlines saved exactly as typed" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val p = c.id * 1000 + 1
        val (action, fields) = form(doc(app, c.admin, c.id, s"${files(r)}/file/$p?back=dq&$q")).get
        val blanks = Seq("", "   ", " \n\t ").map { text =>
          val res = send(app, c.admin, c.id, action, fields, text)
          (status(res), redirectLocation(res))
        }
        val afterBlanks = roundComments(c.id, r, p)
        val typed = "  two  spaces\nand a new line  "
        val sent = redirectLocation(send(app, c.admin, c.id, action, fields, typed))
        (blanks === Seq.fill(3)((SEE_OTHER, Some(s"${files(r)}/file/$p?back=dq&$q#comments")))) and
          (afterBlanks === 0) and written(c.id, r, p, c.admin, typed) and (roundComments(c.id, r, p) === 1) and
          (sent must beSome(s"${files(r)}/file/$p?back=dq&$q#comments"))
      }
    }

    // CodeRabbit on #640: the list's batch (`n`) is kept through the comment, so Esc still leads to the page at n
    "keep the list's batch in the form and the redirect, a number capped, anything else dropped" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val p = c.id * 1000 + 1
        val (action, fields) = form(doc(app, c.admin, c.id, s"${files(r)}/file/$p?n=10&$q")).get
        def location(a: String, text: String) = redirectLocation(send(app, c.admin, c.id, a, fields, text)).getOrElse("")
        val kept = location(action, "a note at n 10")
        val capped = location(action.replace("n=10", "n=999"), "a note at n 999")
        val crafted = location(action.replace("n=10", "n=evil"), "a note at a crafted n")
        val nOf = (l: String) => "[?&]n=([^&#]*)".r.findAllMatchIn(l).map(_.group(1)).toSeq
        (action must contain("n=10")) and
          (kept must startWith(s"${files(r)}/file/$p?")) and (kept must endWith("#comments")) and
          (nOf(kept) === Seq("10")) and (nOf(capped) === Seq("80")) and (nOf(crafted) === Seq.empty) and
          (crafted must not(contain("evil"))) and
          (followed(app, c.admin, c.id, Some(kept), "a note at n 10") === ((OK, true)))
      }
    }

    "never echo a crafted back (a URL) or a crafted review (an unknown word) in the redirect" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val p = c.id * 1000 + 1
        val (action, fields) = form(doc(app, c.admin, c.id, s"${files(r)}/file/$p?back=dq&$q")).get
        def location(a: String) = redirectLocation(send(app, c.admin, c.id, a, fields, s"a note to $a")).getOrElse("")
        val craftedBack = location(action.replace("back=dq", "back=https%3A%2F%2Fevil.example"))
        val craftedReview = location(action.replace("review=in", "review=evil"))
        (action must contain("back=dq")) and (action must contain("review=in")) and
          (craftedBack must startWith(s"${files(r)}/file/$p?")) and
          (craftedBack must not(contain("evil"))) and (craftedBack must not(contain("back="))) and
          // an unknown tab is not the files' form's: the round's voting large view, as for any other request
          (craftedReview must startWith(s"/large/round/$r/")) and
          (craftedReview must not(contain("evil"))) and (craftedReview must not(contain("review=")))
      }
    }

    "offer the files' large view as the way back where a stopped round refuses it" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val p = c.id * 1000 + 1
        val (action, fields) = form(doc(app, c.admin, c.id, s"${files(r)}/file/$p?back=dq&$q")).get
        TestData.setRoundActive(r, active = false)
        val res = send(app, c.admin, c.id, action, fields, "too late")
        val back = Jsoup.parse(contentAsString(res)).select("a.btn.btn-primary").asScala.map(_.attr("href")).toSeq
        (status(res) === FORBIDDEN) and (written(c.id, r, p, c.admin, "too late") must beFalse) and
          (back must contain(s"${files(r)}/file/$p?back=dq&$q"))
      }
    }
  }

  "a juror's comment from the round's voting large view" should {

    "be saved and return to the voting large view, as before; with a crafted review=in too, never to Matching files" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val juror = c.jurors.head
        val j = juror.getId
        val p = VoteJdbc.byRound(r).filter(_.juryId == j).map(_.pageId).min
        val voting = s"/large/round/$r/user/$j/pageid/$p"
        val (action, fields) = form(doc(app, juror, c.id, voting)).get
        def post(a: String, text: String) = {
          val res = send(app, juror, c.id, a, fields, text)
          (status(res), redirectLocation(res).getOrElse(""))
        }
        val plain = post(action, "a note by the juror")
        val crafted =
          post(action + (if (action.contains('?')) "&" else "?") + "review=in", "a crafted note by the juror")
        (plain._1 === SEE_OTHER) and (plain._2 must startWith(voting)) and (plain._2 must endWith("#comments")) and
          written(c.id, r, p, juror, "a note by the juror") and
          (followed(app, juror, c.id, Some(plain._2), "a note by the juror") === ((OK, true))) and
          (crafted._1 === SEE_OTHER) and (crafted._2 must startWith(voting)) and
          (crafted._2 must not(contain("/admin/rounds"))) and
          written(c.id, r, p, juror, "a crafted note by the juror")
      }
    }

    "save nothing for an empty or a whitespace-only text and return to the voting large view; a text with inner spaces and newlines saved exactly as typed" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        val r = round.getId
        val juror = c.jurors.head
        val j = juror.getId
        val p = VoteJdbc.byRound(r).filter(_.juryId == j).map(_.pageId).min
        val voting = s"/large/round/$r/user/$j/pageid/$p"
        val (action, fields) = form(doc(app, juror, c.id, voting)).get
        val before = roundComments(c.id, r, p)
        val blanks = Seq("", "   ", " \n\t ").map { text =>
          val res = send(app, juror, c.id, action, fields, text)
          (status(res), redirectLocation(res).getOrElse(""))
        }
        val afterBlanks = roundComments(c.id, r, p)
        val typed = "  a juror\n\nwith  inner  spaces  "
        val sent = redirectLocation(send(app, juror, c.id, action, fields, typed)).getOrElse("")
        (blanks.map(_._1) === Seq.fill(3)(SEE_OTHER)) and
          (blanks.filterNot { case (_, l) => l.startsWith(voting) && l.endsWith("#comments") } must beEmpty) and
          (before === 0) and (afterBlanks === 0) and
          written(c.id, r, p, juror, typed) and (roundComments(c.id, r, p) === 1) and
          (sent must startWith(voting)) and (sent must endWith("#comments"))
      }
    }
  }
}
