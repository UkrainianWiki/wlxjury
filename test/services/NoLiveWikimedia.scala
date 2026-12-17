package services

import db.scalikejdbc.ImageJdbc
import org.intracer.wmua.cmd.DistributeImages
import play.api.inject.bind
import play.api.inject.guice.GuiceableModule
import services.imports.{CommonsSource, FakeCommonsSource, FakeMonumentListSource, MonumentListSource}

/** The bindings of a test app that never reads the live Wikimedia (testing practices §5.3), for
  * `testDbAppWith(NoLiveWikimedia.bindings: _*)`: the shared app's [[CommonsSource]],
  * [[MonumentListSource]] and [[DistributeImages.categoryFileIds]] are the live ones, and a spec whose
  * request runs an import or a distribution job (jobs run inline) would reach Commons through them.
  * Here Commons has no files, there are no monument lists and every category is empty. The same on the
  * shared app, without an app of its own: `testDbAppFaking(testkit.SharedWikimedia.Fakes.offline)`.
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
