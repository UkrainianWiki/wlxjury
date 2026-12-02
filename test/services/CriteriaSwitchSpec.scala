package services

import org.specs2.mutable.Specification
import play.api.Configuration

/** `rounds.criteria.enabled` (CriteriaSwitch): off when absent, as production's conf/application.conf sets it; a
  * misspelt key under `rounds.criteria` or a value that is not true or false (as HOCON reads it) fails the start instead of silently leaving
  * criteria off.
  */
class CriteriaSwitchSpec extends Specification {

  "the criteria switch" should {

    "be off when absent or false, on when true" in {
      (CriteriaSwitch.read(Configuration.empty) must beFalse) and
        (CriteriaSwitch.read(Configuration(CriteriaSwitch.Key -> false)) must beFalse) and
        (CriteriaSwitch.read(Configuration(CriteriaSwitch.Key -> true)) must beTrue) and
        (CriteriaSwitch.read(Configuration(CriteriaSwitch.Key -> "true")) must beTrue) and
        (CriteriaSwitch.of(enabled = true).enabled must beTrue)
    }

    "refuse a misspelt key and a value that is not true or false, taking HOCON's yes and off" in {
      (CriteriaSwitch.read(Configuration("rounds.criteria.enable" -> true)) must throwA[IllegalArgumentException]) and
        // Play reports a mistyped value as its configuration error (a RuntimeException), failing the start
        (CriteriaSwitch.read(Configuration(CriteriaSwitch.Key -> "yes please")) must throwA[RuntimeException]) and
        (CriteriaSwitch.read(Configuration("rounds.criteria" -> true)) must throwA[RuntimeException]) and
        (CriteriaSwitch.read(Configuration(CriteriaSwitch.Key -> "yes")) must beTrue) and
        (CriteriaSwitch.read(Configuration(CriteriaSwitch.Key -> "off")) must beFalse)
    }

    "be off in the application's own configuration" in {
      CriteriaSwitch.read(Configuration(com.typesafe.config.ConfigFactory.parseFile(new java.io.File("conf/application.conf"))
        .withOnlyPath("rounds").resolve())) must beFalse
    }
  }
}
