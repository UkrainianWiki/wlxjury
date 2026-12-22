package db

import db.TestDbAddress.{Facts, Mode, decide}
import org.specs2.mutable.Specification

import scala.collection.mutable.ListBuffer

/** The choice of the tests' database address ([[TestDbAddress]]) with the probe faked: no
  * Docker, no container.
  */
class TestDbAddressSpec extends Specification {
  sequential

  private val mappedUrl = "jdbc:mariadb://localhost:32768/wlxjury"
  private val directUrl = "jdbc:mariadb://172.17.0.3:3306/wlxjury"
  private val linuxLocal =
    Facts(mappedUrl, linux = true, dockerHost = Some("unix:///var/run/docker.sock"), bridgeIp = Some("172.17.0.3"))

  /** A probe that answers `answer` and records the URLs it was asked. */
  private final class Probe(answer: Either[String, Unit]) {
    val asked: ListBuffer[String] = ListBuffer.empty
    def apply(url: String): Either[String, Unit] = { asked += url; answer }
  }
  private def reachable = new Probe(Right(()))
  private def unreachable = new Probe(Left("SQLNonTransientConnectionException: connect timed out"))

  "the mode" should {
    "be auto by default, and read true, false and their synonyms" in {
      Mode.parse(None) === Mode.Auto
      Mode.parse(Some("")) === Mode.Auto
      Mode.parse(Some("auto")) === Mode.Auto
      Mode.parse(Some("false")) === Mode.Off
      Mode.parse(Some("OFF")) === Mode.Off
      Mode.parse(Some("true")) === Mode.Required
      Mode.parse(Some(" on ")) === Mode.Required
    }

    "refuse another value, naming the property" in {
      Mode.parse(Some("yes")) must throwA[IllegalArgumentException]("-Dwlxjury.test.db-direct=yes")
    }
  }

  "the direct URL" should {
    "replace the host and the mapped port, keeping the database and the parameters" in {
      TestDbAddress.directUrl(mappedUrl, "172.17.0.3") === directUrl
      TestDbAddress.directUrl("jdbc:mariadb://localhost:32768/wlxjury?a=1&b=2", "10.0.0.2") ===
        "jdbc:mariadb://10.0.0.2:3306/wlxjury?a=1&b=2"
    }

    "refuse a URL that isn't MariaDB's" in {
      TestDbAddress.directUrl("jdbc:h2:mem:x", "10.0.0.2") must throwA[IllegalArgumentException]
    }
  }

  "auto" should {
    "take the container's own address when the probe reaches it" in {
      val probe = reachable
      val choice = decide(Mode.Auto, linuxLocal, probe(_))
      (choice.url, choice.direct, probe.asked.toList) === ((directUrl, true, List(directUrl)))
      choice.describe must contain("own address (172.17.0.3:3306")
    }

    "fall back to the mapped port when the probe fails, saying why" in {
      val choice = decide(Mode.Auto, linuxLocal, unreachable(_))
      (choice.url, choice.direct) === ((mappedUrl, false))
      choice.describe must contain("the mapped port (localhost:32768")
      choice.why must contain("172.17.0.3:3306 failed: SQLNonTransientConnectionException")
    }

    "not probe off Linux, on a remote Docker or without an address" in {
      val cases = Seq(
        linuxLocal.copy(linux = false) -> "not Linux",
        linuxLocal.copy(dockerHost = Some("tcp://docker.example:2376")) -> "not on a local Unix socket",
        linuxLocal.copy(dockerHost = None) -> "not on a local Unix socket (unknown)",
        linuxLocal.copy(bridgeIp = None) -> "no address on a Docker network"
      )
      foreach(cases) { case (facts, why) =>
        val probe = reachable
        val choice = decide(Mode.Auto, facts, probe(_))
        (choice.url, choice.direct, probe.asked.isEmpty) === ((mappedUrl, false, true))
        choice.why must contain(why)
      }
    }
  }

  "false" should {
    "always take the mapped port, without a probe" in {
      val probe = reachable
      val choice = decide(Mode.Off, linuxLocal, probe(_))
      (choice.url, choice.direct, probe.asked.isEmpty) === ((mappedUrl, false, true))
      choice.why must contain("-Dwlxjury.test.db-direct=false")
    }
  }

  "true" should {
    "take the container's own address when the probe reaches it" in {
      val choice = decide(Mode.Required, linuxLocal, reachable(_))
      (choice.url, choice.direct) === ((directUrl, true))
    }

    "fail, saying why and how to fall back, where auto would take the mapped port" in {
      decide(Mode.Required, linuxLocal, unreachable(_)) must throwA[IllegalStateException](
        "(?s).*-Dwlxjury.test.db-direct=true.*probe of 172.17.0.3:3306 failed.*set it to false.*")
      decide(Mode.Required, linuxLocal.copy(linux = false), reachable(_)) must
        throwA[IllegalStateException]("(?s).*not Linux.*")
    }
  }
}
