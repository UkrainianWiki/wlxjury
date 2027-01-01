package testkit

import testkit.FakesRegistry.Forgetting
import testkit.SharedWikimedia.{Fakes, Keys}

import java.util.concurrent.{ConcurrentHashMap, CopyOnWriteArrayList}
import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** Which example's Wikimedia fakes answer a key (testing practices §2.6): each example registers its fakes with the
  * keys they own ([[Fakes.keys]]: page ids, and names compared as [[SharedWikimedia.name]] gives them) for its body
  * ([[faking]]), and the test apps' sources ([[KeyedCommonsSource]], [[KeyedMonumentListSource]],
  * [[KeyedCategoryFiles]]) send each call to the owner of its keys. Examples that run at once in one JVM each keep
  * their own: a registration ends with its body, and nothing else removes it.
  *
  * A key is one example's at a time: a registration of a key another running example holds fails before its body
  * runs, naming the key, so that two examples that share a fixed name or page id fail loudly instead of answering
  * each other ([[Unique]] gives an example's own).
  */
final class FakesRegistry {

  import FakesRegistry.Registration

  private val names = new ConcurrentHashMap[String, Registration]()
  private val pages = new ConcurrentHashMap[Long, Registration]()
  private val live = ConcurrentHashMap.newKeySet[Registration]()

  /** This thread's registrations, innermost first. */
  private val here = ThreadLocal.withInitial[List[Registration]](() => Nil)

  private val forgetters = new CopyOnWriteArrayList[Forgetting => Unit]()

  /** The example whose fakes own `name`, if one is running. */
  def ownerOf(name: String): Option[Registration] = Option(names.get(SharedWikimedia.name(name)))

  /** The example whose fakes own the page id, if one is running. */
  def ownerOfPage(pageId: Long): Option[Registration] = Option(pages.get(pageId))

  /** The registrations open now, on every thread. */
  def registered: Seq[Registration] = live.asScala.toSeq

  /** Whether a registration is open on this thread. */
  def fakingHere: Boolean = here.get.nonEmpty

  /** Has `forget` called as an example's registration starts and as it ends, with which keys to forget: what an app
    * keeps of the fakes' answers (the category files of the cut picker and "Count new files", the file checks'
    * answers), forgotten for the example's keys and for the keys no running example owns (an answer kept from a
    * refusal: a later example that asks the same key without owning it is refused again, not answered from it), so
    * that no answer outlives its example and none of a running example's is touched.
    */
  def forgettingWith(forget: Forgetting => Unit): Unit = { val _ = forgetters.add(forget) }

  /** `body` with `fakes` answering the keys they own; their registration ends with `body`, also on a failure. Fails
    * before `body` if a key is another running example's.
    */
  def faking[T](fakes: Fakes)(body: => T): T = {
    val registration = new Registration(fakes)
    take(registration, fakes.keys)
    live.add(registration)
    here.set(registration :: here.get)
    try body
    finally end(registration)
  }

  /** Adds `keys` to the innermost registration of this thread: keys the example makes in its body (a contest's source
    * named after the id the database gave it), which its fakes then answer. Fails if one is another running
    * example's, or if no fakes are registered on this thread.
    */
  def own(keys: Keys): Unit = here.get match {
    case registration :: _ => take(registration, keys)
    case Nil               =>
      throw new IllegalStateException("no Wikimedia fakes registered on this thread: own keys inside testDbAppFaking")
  }

  /** Makes `keys` the registration's, all or none, and forgets what the apps kept of their answers. */
  private def take(registration: Registration, keys: Keys): Unit = {
    val newNames = keys.names.map(SharedWikimedia.name)
    val heldNames = mutable.Buffer.empty[String]
    val heldPages = mutable.Buffer.empty[Long]
    def taken(key: String): Nothing = {
      heldNames.foreach(names.remove(_, registration))
      heldPages.foreach(pages.remove(_, registration))
      throw new IllegalStateException(
        s"Wikimedia fakes' key $key is another running example's: an example's names and page ids are its own " +
          "(testkit.Unique, testing practices §2.6)")
    }
    newNames.foreach { n =>
      Option(names.putIfAbsent(n, registration)) match {
        case None                                   => heldNames += n
        case Some(holder) if holder eq registration =>
        case Some(_)                                => taken(s"'$n'")
      }
    }
    keys.pageIds.foreach { id =>
      Option(pages.putIfAbsent(id, registration)) match {
        case None                                   => heldPages += id
        case Some(holder) if holder eq registration =>
        case Some(_)                                => taken(s"page id $id")
      }
    }
    val added = Keys(heldNames.toSet, heldPages.toSet)
    registration.add(added)
    forget(added)
  }

  private def end(registration: Registration): Unit = {
    live.remove(registration)
    here.set(here.get.filterNot(_ eq registration))
    val keys = registration.keys
    // forgotten while still held, so that no example registering a key in between loses its answers
    forget(keys)
    keys.names.foreach(names.remove(_, registration))
    keys.pageIds.foreach(pages.remove(_, registration))
  }

  /** Forgets the answers kept for the keys no running example owns ([[forgettingWith]]), before an example
    * (`SharedTestDb.beforeExample`), so that an answer kept from a refusal never answers it.
    */
  def forgetUnowned(): Unit = forget(Keys())

  /** Forgets the answers kept for `keys` (normalized) and for the keys no running example owns. */
  private def forget(keys: Keys): Unit = {
    val forgetting = Forgetting(
      raw => { val key = SharedWikimedia.name(raw); keys.names(key) || !names.containsKey(key) },
      id => keys.pageIds(id) || !pages.containsKey(id)
    )
    forgetters.forEach(_(forgetting))
  }
}

object FakesRegistry {

  /** Which kept answers to forget: by a name as the app keeps it (compared as [[SharedWikimedia.name]] gives it), and
    * by page id.
    */
  final case class Forgetting(name: String => Boolean, pageId: Long => Boolean)

  /** An example's fakes and the keys they own, while its body runs. */
  final class Registration private[testkit] (val fakes: Fakes) {
    @volatile private var owned = Keys()

    /** The keys it holds now. */
    def keys: Keys = owned

    private[testkit] def add(more: Keys): Unit = synchronized { owned = owned ++ more }
  }

  /** `keys` by their owners, each owner's in the order they came, the owners in the order of their first key; the
    * keys no example owns (`None`) first, so that a call refused for them asks no fake.
    */
  def byOwner[K](keys: Seq[K])(owner: K => Option[Registration]): Seq[(Option[Registration], Seq[K])] = {
    val groups = mutable.LinkedHashMap.empty[Option[Registration], mutable.Buffer[K]]
    keys.foreach(k => groups.getOrElseUpdate(owner(k), mutable.Buffer.empty[K]) += k)
    val (unowned, owned) = groups.toSeq.partition(_._1.isEmpty)
    (unowned ++ owned).map { case (o, ks) => (o, ks.toSeq) }
  }
}
