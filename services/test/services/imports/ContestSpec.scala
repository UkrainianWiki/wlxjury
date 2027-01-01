package services
package imports

import db.scalikejdbc.PoolTxRunner
import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import org.scalawiki.dto.{Namespace, Page}
import org.scalawiki.query.SinglePageQuery
import scalikejdbc.sqls
import testkit.ScopedDbSpec
import ua.org.wikimedia.wlx.jury.JuryTestHelpers

import scala.concurrent.Future

class ContestSpec extends ScopedDbSpec with IdiomaticMockito with ArgumentMatchersSugar with JuryTestHelpers {

  "import contests" should {
    "import Ukraine" in {
      val imagesCategory = Page("Category:Images from Wiki Loves Earth 2013 in Ukraine")
      val query = mock[SinglePageQuery]
      query.categoryMembers(Set(Namespace.CATEGORY)) returns Future.successful(Seq(imagesCategory))
      val bot = mockBot()
      bot.page("Category:Wiki Loves Earth 2013 in Ukraine") returns query

      val contestService = new ContestService(bot, tx = PoolTxRunner)
      contestService.importContests("Category:Wiki Loves Earth 2013 in Ukraine")

      // the contests of its category (no other spec imports it), read by it: other examples' rows stay (testing
      // practices §2.1a)
      val contests = contestDao.findAllBy(sqls.eq(contestDao.defaultAlias.images, imagesCategory.title))
      contests.size === 1
      val c = contests.head
      c.id must beSome
      c.name === "Wiki Loves Earth"
      c.year === 2013
      c.country === "Ukraine"
      c.images === Some("Category:Images from Wiki Loves Earth 2013 in Ukraine")
      c.monumentIdTemplate === Some("UkrainianNaturalHeritageSite")
    }
  }
}
