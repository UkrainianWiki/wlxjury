package views
package round

import org.specs2.mutable.Specification
import play.api.i18n.Messages.{UrlMessageSource, parse}
import play.api.i18n.{DefaultMessagesApi, Lang, MessagesImpl}
import services.distribution.RoundQuorum
import services.distribution.RoundQuorum.{Bucket, FileFacts}

import java.nio.file.Paths

/** The jurors per file preview's summary ([[QuorumSummary]], round/jurors/quorum.scala.html): what a change does to tasks
  * and votes, in words, for a lower, a higher, every-juror and a no-task change; its plurals in every language; and
  * why the page has one table (a file above N keeps only its votes, so the "after" column shows it by votes kept).
  * Pure: no database.
  */
class QuorumSummarySpec extends Specification {
  sequential

  private val langs = Seq("en", "fr", "uk", "ru")

  private lazy val api: DefaultMessagesApi = new DefaultMessagesApi(langs.map { l =>
    l -> (parse(UrlMessageSource(Paths.get(s"conf/messages.$l").toUri.toURL), s"messages.$l") match {
      case Right(m)    => m
      case Left(error) => throw error
    })
  }.toMap)

  private def messages(lang: String) = MessagesImpl(Lang(lang), api)

  private def f(rows: Int, rated: Int = 0, held: Int = -1, blocked: Int = 0, departed: Int = 0, aside: Int = 0) =
    FileFacts(rows, rated, rated, 0, departed, if (held < 0) rows else held, blocked, aside)

  /** The maintainer's example (2026-12-02): 13 jurors, every file to every juror, 8 can take files, every file rated
    * by 8 to 13 of them; to 1 juror per file.
    */
  private val q02 = RoundQuorum.plan(
    Seq(8 -> 11L, 9 -> 169L, 10 -> 202L, 11 -> 101L, 12 -> 22L, 13 -> 2L).map { case (rated, n) =>
      Bucket(f(13, rated = rated, held = 8), n)
    },
    from = 0, to = 1, eligible = 8)

  private def ids(p: RoundQuorum.Plan) = QuorumSummary.lines(p).map(_.id)

  private def texts(p: RoundQuorum.Plan, lang: String = "en"): Seq[String] = {
    implicit val m: MessagesImpl = messages(lang)
    QuorumSummary.lines(p).map(QuorumSummary.text)
  }

  "the summary" should {

    "say first that a lower number removes only unrated tasks and keeps the voted files' jurors (the example)" in {
      (q02.removed === 1561L) and (ids(q02) === Seq("added", "removed", "votes", "above")) and
        (texts(q02) === Seq(
          "No task is added.",
          "1,561 unrated tasks are removed, from jurors who have not voted on those files.",
          "No vote is removed: votes already given are kept.",
          "507 files keep more than 1 juror, because all their 8–13 jurors have voted on them."))
    }

    "name the paused or former jurors' tasks removed, and the files left at the new number" in {
      // 2 → 1: 5 files with one rated row (the open one goes), 3 with a departed juror's open row
      val p = RoundQuorum.plan(Seq(Bucket(f(2, rated = 1), 5), Bucket(f(2, departed = 1, held = 1), 3)), 2, 1, 3)
      (ids(p) === Seq("added", "removed", "votes", "at")) and
        (texts(p)(
          1) === "8 unrated tasks are removed, from jurors who have not voted on those files (3 of them held by paused or former jurors).") and
        (texts(p)(3) === "After the change, 8 files have 1 juror.")
    }

    "say that a higher number adds tasks, and which files can't reach it" in {
      val p = RoundQuorum.plan(Seq(Bucket(f(1, rated = 1, held = 1), 7), Bucket(f(1, held = 1, blocked = 1), 2)),
        from = 1, to = 3, eligible = 3)
      (ids(p) === Seq("added", "removed", "votes", "at", "short")) and
        (texts(p).take(4) === Seq(
          "16 tasks are added: files go to more of the jurors who can take files, never to their author.",
          "No task is removed.",
          "No vote is removed: votes already given are kept.",
          "After the change, 7 files have 3 jurors.")) and
        (texts(p)(4) must startWith("2 files can't reach 3 jurors: 0 wait for a juror"))
    }

    "say that every juror gets each file, to all jurors (0)" in {
      val p = RoundQuorum.plan(Seq(Bucket(f(1, held = 1), 6)), from = 1, to = 0, eligible = 3)
      (ids(p) === Seq("added", "removed", "votes", "all")) and
        (texts(p).last === "Each file then goes to every juror who can take files, except its author.")
    }

    "say, to all jurors (0), that a file restored with its jurors' tasks still aside doesn't go to them (review of #295)" in {
      // 2 eligible jurors: 4 files with both rows, 1 restored file with no vote row and both rows only in vote_aside
      val p =
        RoundQuorum.plan(Seq(Bucket(f(2), 4), Bucket(f(0, held = 2, aside = 2), 1)), from = 2, to = 0, eligible = 2)
      (p.added === 0L) and (p.after === Map(2 -> 4L, 0 -> 1L)) and (p.heldAside === 1L) and
        (ids(p) === Seq("none", "all")) and
        (texts(
          p).last === "Each file then goes to every juror who can take files, except its author and, for 1 file brought back with tasks still set aside, the jurors who hold those tasks.") and
        (texts(RoundQuorum.plan(Seq(Bucket(f(0, held = 2, aside = 2), 3)), 2, 0, 2)).last must
          contain("for 3 files brought back")) and
        // one juror aside, the other gets it: still named
        (texts(RoundQuorum.plan(Seq(Bucket(f(0, held = 1, aside = 1), 1)), 2, 0, 2)) === Seq(
          "1 task is added: a file goes to one more juror who can take files, never to its author.",
          "No task is removed.",
          "No vote is removed: votes already given are kept.",
          "Each file then goes to every juror who can take files, except its author and, for 1 file brought back with tasks still set aside, the jurors who hold those tasks."))
    }

    "say that nothing changes when no task is added or removed, and why the files keep their jurors" in {
      // 2 → 1, both jurors rated every file
      val p = RoundQuorum.plan(Seq(Bucket(f(2, rated = 2), 10)), from = 2, to = 1, eligible = 3)
      (p.changes must beFalse) and (ids(p) === Seq("none", "above")) and
        (texts(p) === Seq(
          "Nothing changes for the jurors: no task is added or removed, and no vote is removed. Only the round's number of jurors per file changes.",
          "10 files keep more than 1 juror, because all their 2 jurors have voted on them."))
    }

    "say 1 file, 1 task and 1 juror, not 1 files, in English and French" in {
      val one =
        RoundQuorum.plan(Seq(Bucket(f(3, rated = 3), 1), Bucket(f(3, rated = 1, departed = 1, held = 2), 1)), 3, 2, 3)
      val en = texts(one)
      val fr = texts(one, "fr")
      (ids(one) === Seq("added", "removed", "votes", "at", "above")) and
        (en(
          1) === "1 unrated task is removed, from a juror who has not voted on that file (1 of them held by a paused or former juror).") and
        (en(3) === "After the change, 1 file has 2 jurors.") and
        (en(4) === "1 file keeps more than 2 jurors, because all its 3 jurors have voted on it.") and
        (fr(
          1) === "1 tâche non notée est retirée, à un juré qui n'a pas noté ce fichier (dont 1 d'un juré en pause ou d'un ancien juré).") and
        (fr(4) === "1 fichier garde plus de 2 jurés, car ses 3 jurés l'ont tous noté.") and
        (texts(q02, "fr")(3) === "507 fichiers gardent plus d'un juré, car leurs 8–13 jurés les ont tous notés.")
    }

    "format every line in every language, the counts in it, no pattern left" in {
      val plans = Seq(q02,
        RoundQuorum.plan(Seq(Bucket(f(1, held = 1), 3), Bucket(f(1, held = 1, blocked = 1), 1)), 1, 3, 3),
        RoundQuorum.plan(Seq(Bucket(f(1, held = 1), 6)), 1, 0, 3),
        RoundQuorum.plan(Seq(Bucket(f(0, held = 2, aside = 2), 1)), 2, 0, 2),
        RoundQuorum.plan(Seq(Bucket(f(0, held = 2, aside = 2), 5)), 2, 0, 2),
        RoundQuorum.plan(Seq(Bucket(f(2, rated = 2), 10)), 2, 1, 3))
      foreach(langs) { l =>
        foreach(plans.flatMap(texts(_, l))) { t =>
          (t aka l must not(beEmpty[String])) and (t must not(contain("{"))) and (t must not(contain("''")))
        }
      } and ((texts(q02, "uk")(1) must beMatching("(?s).*1.561.*")) and
        (texts(q02, "ru")(3) must contain("8–13"))).toResult
    }
  }

  "the files above the new number" should {

    "be the files of the after column above it, by their votes kept: the page needs no second table" in {
      val plans = Seq(q02,
        RoundQuorum.plan(
          Seq(Bucket(f(4, rated = 3), 2), Bucket(f(4, rated = 1, departed = 2, held = 2), 5),
            Bucket(f(1, held = 1), 4)),
          from = 4, to = 2, eligible = 4),
        RoundQuorum.plan(Seq(Bucket(f(5, rated = 5), 1), Bucket(f(3, rated = 3), 7), Bucket(f(2), 3)), 5, 1, 5))
      foreach(plans) { p =>
        (p.above === p.after.filter(_._1 > p.to)) and
          (p.aboveRange === Some((p.above.keys.min, p.above.keys.max)))
      } and ((q02.aboveRange === Some((8, 13))) and (q02.atTarget === 0L)).toResult
    }
  }
}
