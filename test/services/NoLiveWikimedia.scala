package services

import db.scalikejdbc.ImageJdbc
import play.api.inject.bind
import play.api.inject.guice.GuiceableModule
import services.imports.{CommonsSource, FakeCommonsSource, FakeMonumentListSource, MonumentListSource}
import ua.org.wikimedia.wlx.jury.cmd.DistributeImages

/** The bindings of a test app whose Wikimedia answers nothing (testing practices §5.3), for
  * `testDbAppWith(NoLiveWikimedia.bindings: _*)`: without them a test app's [[CommonsSource]],
  * [[MonumentListSource]] and [[DistributeImages.categoryFileIds]] refuse every call (enforced:
  * [[testkit.LiveWikimedia]]), and a spec whose request runs an import or a distribution job (jobs run
  * inline) fails with "live Wikimedia reached without a fake". Here Commons has no files, there are no
  * monument lists and every category is empty. The same on the shared app, without an app of its own:
  * `testDbAppFaking(testkit.SharedWikimedia.Fakes.offline)`.
  */
object NoLiveWikimedia {

  def bindings: Seq[GuiceableModule] = Seq(
    bind[CommonsSource].toInstance(new FakeCommonsSource(Nil)),
    bind[MonumentListSource].toInstance(new FakeMonumentListSource()),
    bind[DistributeImages].toInstance(new DistributeImages(ImageJdbc) {
      override def categoryFileIds(maybeCategory: Option[String]): Iterable[Long] = Nil
    })
  ).map(GuiceableModule.fromPlayBinding)
}
