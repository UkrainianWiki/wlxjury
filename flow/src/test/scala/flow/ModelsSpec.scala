package flow

import org.specs2.mutable.Specification

class ModelsSpec extends Specification {

  private val texts = new Texts(Texts.parse(Fixtures.read("conf/messages.en")))

  "today's pages" should {
    "have no model error" in {
      Validation.errors(models.AsBuilt.model, texts) must beEmpty
    }
    "be the pilot's 14 pages and 121 controls, the two buttons of the phases it left out, and Jurors and voting's seven" in {
      val pages = models.AsBuilt.model.pages.filterNot(_.external)
      pages.size must_== 14
      pages.map(_.controls.size).sum must_== 130
    }
  }

  "design D" should {
    "have no model error" in {
      Validation.errors(models.DesignD.model, texts) must beEmpty
    }
    "be 7 views of 3 pages" in {
      val pages = models.DesignD.model.pages.filterNot(_.external)
      pages.size must_== 7
      pages.map(p => p.partOf.getOrElse(p.id.id)).distinct.size must_== 3
    }
  }
}
