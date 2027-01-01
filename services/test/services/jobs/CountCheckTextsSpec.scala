package services.jobs

import org.specs2.mutable.Specification
import play.api.i18n.Messages.{UrlMessageSource, parse}
import play.api.i18n.{DefaultMessagesApi, Lang, MessagesImpl}
import services.diagnostics.ContestHealth

import java.nio.file.Paths

/** The words of a distribution's count check (the check after a job adds a round's files), with the messages files as
  * shipped: it says what it found, the round's files against the files expected, or the files the job added against
  * those it should have, never the fill's "round N has 1 of 0 files"; a job row stored with the old key still renders.
  */
class CountCheckTextsSpec extends Specification {
  sequential

  private val langs = Seq("en", "fr", "uk", "ru")

  private lazy val api: DefaultMessagesApi = new DefaultMessagesApi(langs.map { l =>
    l -> (parse(UrlMessageSource(Paths.get(s"conf/messages.$l").toUri.toURL), s"messages.$l") match {
      case Right(m)    => m
      case Left(error) => throw error
    })
  }.toMap)

  private def messages(lang: String) = MessagesImpl(Lang(lang), api)

  "the count check's error" should {

    "say the round's files and the files expected, by the round's number" in {
      implicit val en: MessagesImpl = messages("en")
      val more = JobError(JobError.CountTotalKey, Seq("4", "1", "0")).message
      val fewer = JobError(JobError.CountTotalKey, Seq("4", "19", "20")).message
      (more must startWith("round 4: ")) and (more must contain("has 1 file, 0 expected")) and
        (more must not(contain(" of 0"))) and (fewer must contain("has 19 files, 20 expected")) and
        (more must contain("Retry"))
    }

    "say the files the job added against those expected where the total came out right" in {
      implicit val en: MessagesImpl = messages("en")
      val own = JobError(JobError.CountOwnKey, Seq("4", "5", "6")).message
      (own must startWith("round 4: ")) and (own must contain(
        "has 5 of the files this job added, 6 expected: the round may have changed while the job ran.")) and
        (own must not(contain("5 of 6 files")))
    }

    "say so in every language, with its numbers" in {
      foreach(langs) { l =>
        val m = messages(l)
        val total = JobError(JobError.CountTotalKey, Seq("4", "19", "20")).message(m)
        val own = JobError(JobError.CountOwnKey, Seq("4", "5", "6")).message(m)
        (total must contain("4")) and (total must contain("19")) and (total must contain("20")) and
          (own must contain("5")) and (own must contain("6")) and (total must not(contain("{"))) and
          (own must not(contain("{")))
      }
    }

    "render a job stored with the old key, its first argument the round's id" in {
      implicit val en: MessagesImpl = messages("en")
      JobError(JobError.CountMismatchKey, Seq("123", "19", "20")).message must (contain("19") and contain("20"))
    }

    "be read by the contest's health as a count check: the old key and the round's total, not the job's own files" in {
      (ContestHealth.countCheck(JobError(JobError.CountMismatchKey, Seq("123", "3", "4"))) must beSome((3L, 4L))) and
        (ContestHealth.countCheck(JobError(JobError.CountTotalKey, Seq("4", "3", "4"))) must beSome((3L, 4L))) and
        (ContestHealth.countCheck(JobError(JobError.CountOwnKey, Seq("4", "5", "6"))) must beNone) and
        (ContestHealth.countCheck(JobError(JobError.DistributeLeftKey, Seq("4", "2"))) must beNone)
    }
  }
}
