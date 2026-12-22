package services
package imports
package commons

import org.specs2.mutable.Specification
import play.api.libs.json.Json

/** [[MwMonumentListSource]] against the lists on the live Wikipedia: only with -Dintegration=true
  * (testing §5.3); the default suite reads [[FakeMonumentListSource]].
  */
class MwMonumentListSourceSpec extends Specification {
  sequential

  skipAllUnless(sys.props.get("integration").contains("true"))

  "the monument lists on Wikipedia" should {
    "be listed a page at a time and parsed" in {
      val source = new MwMonumentListSource
      val wle = MonumentListImportHandler.listContest("wle_ua", 2025)
      val template = MonumentListImportHandler.templateTitle(wle.listTemplate.get)
      val (titles, next) = source.listPages(wle, template, Json.obj(), 3)
      titles.size === 3
      next must beSome
      val (more, _) = source.listPages(wle, template, next.get, 3)
      more.toSet.intersect(titles.toSet) must beEmpty
      val monuments = source.monuments(wle, titles.take(1), None)
      monuments.count(_.id.matches(MonumentListImportHandler.ValidId)) must beGreaterThan(0)
    }
  }
}
