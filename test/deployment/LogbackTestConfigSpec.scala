package deployment

import org.specs2.mutable.Specification
import org.w3c.dom.{Document, Element}

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import javax.xml.parsers.DocumentBuilderFactory

/** test/resources/logback-test.xml is conf/logback.xml without the file appender (testing practices §8.5).
  * Both are parsed as XML, so a commented-out logger or appender doesn't count.
  */
class LogbackTestConfigSpec extends Specification {
  sequential

  private def parse(xml: String): Document =
    DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(UTF_8)))

  private def read(path: String): Document = parse(new String(Files.readAllBytes(Paths.get(path)), UTF_8))

  private def elements(doc: Document, tag: String): List[Element] = {
    val nodes = doc.getElementsByTagName(tag)
    (0 until nodes.getLength).toList.map(i => nodes.item(i).asInstanceOf[Element])
  }

  /** The active loggers, by name and level. */
  private def loggers(doc: Document): List[(String, String)] =
    elements(doc, "logger").map(e => e.getAttribute("name") -> e.getAttribute("level")).sorted

  private def fileAppenders(doc: Document): List[String] =
    elements(doc, "appender").map(_.getAttribute("class")).filter(_.endsWith("FileAppender"))

  private val app = read("conf/logback.xml")
  private val test = read("test/resources/logback-test.xml")

  "the tests' logging config" should {
    "set the app's loggers at the app's levels" in {
      (loggers(app) must not(beEmpty)) and (loggers(test) === loggers(app))
    }
    "write no file, which the test forks would share" in {
      (fileAppenders(app) must not(beEmpty)) and
        (fileAppenders(test) must beEmpty) and
        (elements(test, "file") must beEmpty)
    }
    "count only the active elements, not commented-out ones" in {
      val doc = parse(
        """<configuration>
          |  <!-- <logger name="coi" level="INFO" /> -->
          |  <logger name="round.retired" level="DEBUG" />
          |  <!-- <appender name="FILE" class="ch.qos.logback.core.rolling.RollingFileAppender"><file>x</file></appender> -->
          |</configuration>""".stripMargin
      )
      (loggers(doc) === List("round.retired" -> "DEBUG")) and
        (fileAppenders(doc) must beEmpty) and
        (elements(doc, "file") must beEmpty)
    }
  }
}
