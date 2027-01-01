package testkit

import org.specs2.mutable.Specification
import play.api.libs.json.Json
import services.imports.{CommonsSource, FakeCommonsSource, FakeFile, ImportSource}
import testkit.SharedWikimedia.{CategoryReadFailed, Fakes, Keys}
import ua.org.wikimedia.wlx.jury.Image

import java.util.concurrent.{CopyOnWriteArrayList, CountDownLatch, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, Promise}
import scala.jdk.CollectionConverters._
import scala.util.Try

/** Wikimedia's fakes keyed by what is asked ([[FakesRegistry]], testing practices §2.6), on a registry of each
  * example's own, never the JVM's: each example's keys answered by its own fakes, also while another's are registered
  * on another thread; a key no example owns refused; one example's end leaving the other's; an owned key its fake
  * doesn't know answered by the fake's default; a key another running example holds refused at the registration; a
  * batch of two examples' keys split between them.
  */
class FakesRegistrySpec extends Specification {
  sequential

  /** An example's file: its page id its own ([[Unique.pageIds]]), its title `File:<name> <page id>.jpg`. */
  private def file(name: String): Image = {
    val id = Unique.pageIds(1).head
    Image(id, s"File:$name $id.jpg", None, None, 1000, 800)
  }

  /** The registry's Commons, its keys no example owns refused. */
  private def commonsOf(registry: FakesRegistry): CommonsSource =
    new KeyedCommonsSource(registry, LiveWikimedia.RefusingCommonsSource, () => false)

  /** The titles Commons answers for `pageIds` (a missing one has none). */
  private def titles(commons: CommonsSource, pageIds: Long*): Seq[String] =
    commons.files(pageIds, info = false, text = false).map(_.title)

  /** Runs `body` on a thread of its own, named `name`; its result, once it ends. */
  private def onThread[T](name: String)(body: => T): () => T = {
    val result = Promise[T]()
    val run: Runnable = () => result.complete(Try(body))
    val thread = new Thread(run, name)
    thread.start()
    () => Await.result(result.future, 10.seconds)
  }

  private def await(latch: CountDownLatch): Unit =
    if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("a latch of the example timed out")

  /** `body`'s refusals of Commons, expected: the calls refused, which no scope around it sees. */
  private def refused(body: => Any): Seq[String] = LiveWikimedia.expecting(Try(body))._2

  "Wikimedia's fakes by key" should {

    "answer each example's keys from its own fakes while both run, on threads of their own" in {
      val registry = new FakesRegistry
      val commons = commonsOf(registry)
      val (a, b) = (file("A"), file("B"))
      val bothRegistered = new CountDownLatch(2)
      val bothAsked = new CountDownLatch(2)
      def example(own: Image) = registry.faking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(own))))) {
        bothRegistered.countDown()
        await(bothRegistered)
        val answers = (titles(commons, own.pageId), registry.fakingHere)
        bothAsked.countDown()
        await(bothAsked)
        answers
      }
      val first = onThread("example-a")(example(a))
      val second = onThread("example-b")(example(b))
      (first() === ((Seq(a.title), true))) and (second() === ((Seq(b.title), true))) and
        (registry.fakingHere must beFalse)
    }

    "refuse a key no example owns, while another example's fakes are registered" in {
      val registry = new FakesRegistry
      val commons = commonsOf(registry)
      val (own, nobodys) = (file("Own"), file("Nobody's"))
      registry.faking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(own))))) {
        (refused(commons.files(Seq(nobodys.pageId), info = false, text = false)) === Seq("Commons.files")) and
          (refused(commons.filesByTitles(Seq(nobodys.title), info = false, text = false)) ===
            Seq("Commons.filesByTitles")) and
          (refused(commons.listFiles(ImportSource.Category(Unique.name("Category:Nobody's")), Json.obj(), 10)) ===
            Seq("Commons.listFiles")) and
          (titles(commons, own.pageId) === Seq(own.title))
      }
    }

    "leave an example's fakes when another one ends" in {
      val registry = new FakesRegistry
      val commons = commonsOf(registry)
      val (a, b) = (file("A"), file("B"))
      registry.faking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(a))))) {
        val during = registry.faking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(b)))))(titles(commons, b.pageId))
        (during === Seq(b.title)) and (titles(commons, a.pageId) === Seq(a.title)) and
          (registry.ownerOfPage(b.pageId) must beNone) and
          (refused(titles(commons, b.pageId)) === Seq("Commons.files"))
      }
    }

    "answer an owned key the example's fake doesn't know by the fake's default: a missing file" in {
      val registry = new FakesRegistry
      val commons = commonsOf(registry)
      val missing = file("Missing")
      val fake = new FakeCommonsSource(Nil)
      registry.faking(Fakes.commons(fake).owning(missing.title).owningPages(Seq(missing.pageId))) {
        (commons.filesByTitles(Seq(missing.title), info = false, text = false).map(p => (p.title, p.missing)) ===
          Seq((missing.title, true))) and
          (commons.missingFiles(Seq(missing.pageId)) === Seq(missing.pageId)) and (fake.detailCalls.get === 2)
      }
    }

    "own a name with underscores as spaces, the spaces collapsed and trimmed" in {
      val registry = new FakesRegistry
      val category = Unique.name("Category:Wired files")
      registry.faking(Fakes.offline.owning(category)) {
        (registry.ownerOf(category.replace(' ', '_')) must beSome) and (registry.ownerOf(s" $category ") must beSome)
      }
    }

    "refuse a registration of a key another running example holds, naming it, and keep the holder's" in {
      val registry = new FakesRegistry
      val commons = commonsOf(registry)
      val (held, other) = (file("Held"), file("Other"))
      registry.faking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(held))))) {
        val second = Try(registry.faking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(held), FakeFile(other)))))(
          "ran"
        ))
        (second.failed.toOption.map(_.getMessage) must beSome(contain(s"page id ${held.pageId}") or
          contain(held.title))) and
          (titles(commons, held.pageId) === Seq(held.title)) and
          // the refused registration's keys taken before the clash are released
          (registry.ownerOfPage(other.pageId) must beNone) and (registry.ownerOf(other.title) must beNone)
      }
    }

    "take keys the example makes in its body, refusing one another running example holds, and none without fakes" in {
      val registry = new FakesRegistry
      val commons = commonsOf(registry)
      val (made, held) = (file("Made"), file("Held"))
      val noFakes = Try(registry.own(Keys(names = Set(made.title))))
      registry.faking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(held))))) {
        registry.faking(Fakes.commons(new FakeCommonsSource(Nil))) {
          registry.own(Keys(names = Set(made.title)))
          val clash = Try(registry.own(Keys(names = Set(made.title.replace("Made", "Also made")),
            pageIds =
              Set(held.pageId))))
          (noFakes must beAFailedTry) and
            (commons.filesByTitles(Seq(made.title), info = false, text = false).map(_.missing) === Seq(true)) and
            (clash.failed.toOption.map(_.getMessage) must beSome(contain(s"page id ${held.pageId}"))) and
            (registry.ownerOf(made.title.replace("Made", "Also made")) must beNone) and
            (titles(commons, held.pageId) === Seq(held.title))
        } and (registry.ownerOf(made.title) must beNone)
      }
    }

    "split a batch of two examples' keys between their fakes, and refuse one with a key no example owns unasked" in {
      val registry = new FakesRegistry
      val commons = commonsOf(registry)
      val (a, b, nobodys) = (file("A"), file("B"), file("Nobody's"))
      val (fakeA, fakeB) = (new FakeCommonsSource(Seq(FakeFile(a))), new FakeCommonsSource(Seq(FakeFile(b))))
      registry.faking(Fakes.commons(fakeA)) {
        registry.faking(Fakes.commons(fakeB)) {
          val both = titles(commons, a.pageId, b.pageId)
          val calls = (fakeA.detailCalls.get, fakeB.detailCalls.get)
          (both === Seq(a.title, b.title)) and (calls === ((1, 1))) and
            (refused(titles(commons, a.pageId, nobodys.pageId)) === Seq("Commons.files")) and
            ((fakeA.detailCalls.get, fakeB.detailCalls.get) === ((1, 1)))
        }
      }
    }

    "batch by the smallest of the Commons fakes registered, or the anonymous limit without one" in {
      val registry = new FakesRegistry
      val commons = commonsOf(registry)
      val none = commons.maxIdsPerRequest
      registry.faking(Fakes.commons(new FakeCommonsSource(Nil, maxIdsPerRequest = 5000))) {
        val alone = commons.maxIdsPerRequest
        registry.faking(Fakes.commons(new FakeCommonsSource(Nil, maxIdsPerRequest = 500))) {
          (none === 50) and (alone === 5000) and (commons.maxIdsPerRequest === 500)
        }
      }
    }

    "answer a category's files from the example that owns it, by its title, underscores as spaces: none for one it " +
      "owns and doesn't list" in {
        val registry = new FakesRegistry
        val (listed, empty, nobodys) =
          (Unique.name("Category:Listed"), Unique.name("Category:Empty"), Unique.name("Category:Nobody's"))
        val pages = Unique.pageIds(2)
        def filesOf(category: String) =
          KeyedCategoryFiles(registry, Some(category), LiveWikimedia.refusingCategoryFiles)
        registry.faking(Fakes(categoryFiles = Some(Map(listed.replace(' ', '_') -> pages))).owning(empty)) {
          (filesOf(listed) === pages) and (filesOf(empty) must beEmpty) and
            (KeyedCategoryFiles(registry, None, LiveWikimedia.refusingCategoryFiles) must beEmpty) and
            (LiveWikimedia.expecting(Try(filesOf(nobodys)))._2 === Seq("CategoryFiles.categoryFileIds"))
        }
      }

    "fail the read of a category its example says fails, without a refusal: Commons not answering" in {
      val registry = new FakesRegistry
      val (failed, listed) = (Unique.name("Category:Down"), Unique.name("Category:Up"))
      val pages = Unique.pageIds(1)
      registry.faking(Fakes(categoryFiles = Some(Map(listed -> pages))).withFailedCategories(failed)) {
        val (read, refusals) = LiveWikimedia.expecting(
          Try(KeyedCategoryFiles(registry, Some(failed.replace(' ', '_')), LiveWikimedia.refusingCategoryFiles))
        )
        (read must beFailedTry.withThrowable[CategoryReadFailed]) and (refusals must beEmpty) and
          (KeyedCategoryFiles(registry, Some(listed), LiveWikimedia.refusingCategoryFiles) === pages)
      }
    }

    "call what keeps the fakes' answers as its registration starts and ends, for its keys and the unowned ones, " +
      "not another running example's, while it holds its keys; and for the unowned ones before an example" in {
        val registry = new FakesRegistry
        val own = file("Own")
        val others = file("Other's")
        val nobody = file("Nobody's")
        // at each call: the own, the other running example's and the unowned key, by title and page id; and whether
        // the example still held its own page id
        val calls = new CopyOnWriteArrayList[(Seq[Boolean], Boolean)]()
        registry.forgettingWith { f =>
          val asked = Seq(own, others, nobody).flatMap(i => Seq(f.name(i.title.replace(' ', '_')), f.pageId(i.pageId)))
          val _ = calls.add((asked, registry.ownerOfPage(own.pageId).isDefined))
        }
        val forgets = Seq(true, true, false, false, true, true)
        registry.faking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(others))))) {
          calls.clear()
          registry.faking(Fakes.commons(new FakeCommonsSource(Seq(FakeFile(own))))) {}
          val started = calls.asScala.toList
          // and before an example: the unowned keys only
          calls.clear()
          registry.forgetUnowned()
          (started === List(forgets -> true, forgets -> true)) and
            (calls.asScala.toList === List(Seq(true, true, false, false, true, true) -> false))
        }
      }
  }
}
