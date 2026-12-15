package deployment

import org.specs2.mutable.Specification

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}

/** test/resources/logback-test.xml is conf/logback.xml without the file appender (testing practices §8.5). */
class LogbackTestConfigSpec extends Specification {

  private def read(path: String) = new String(Files.readAllBytes(Paths.get(path)), UTF_8)
  private val Logger = """<logger\s+name="([^"]+)"\s+level="([^"]+)"""".r
  private def loggers(xml: String) = Logger.findAllMatchIn(xml).map(m => m.group(1) -> m.group(2)).toList.sorted

  private val app  = read("conf/logback.xml")
  private val test = read("test/resources/logback-test.xml")

  "the tests' logging config" should {
    "set the app's loggers at the app's levels" in {
      (loggers(app) must not(beEmpty)) and (loggers(test) === loggers(app))
    }
    "write no file, which the test forks would share" in {
      val fileAppender = """class="[^"]*FileAppender"""".r
      (fileAppender.findFirstIn(app) must beSome) and
        (fileAppender.findFirstIn(test) must beNone) and
        (test must not(contain("<file>")))
    }
  }
}
