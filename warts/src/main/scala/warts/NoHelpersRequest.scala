package warts

import org.wartremover.{WartTraverser, WartUniverse}

/** Refuses a request sent through Play's `Helpers` object in the tests (testing practices §2.4a): `Helpers.route`,
  * `Helpers.call` and `Helpers.jRoute`, written so or imported (`import play.api.test.Helpers._`, then `route(...)`).
  * A spec sends through its own `route` and `call`, and a helper object through the spec's (`testkit.AppRequests`),
  * since a `ScopedAppDbSpec`'s `call` refuses a request sent while the example's thread holds a connection, and a
  * request through `Helpers` passes by that check. It reads the compiler's symbols: the call's receiver is the
  * object `play.api.test.Helpers`. Left alone: the rest of `Helpers` (`status`, `contentAsString`, the verbs), and
  * a definition that suppresses the wart, `@SuppressWarnings(Array("warts.NoHelpersRequest"))`, with its reason.
  */
object NoHelpersRequest extends WartTraverser {

  /** The object whose requests are refused. */
  val HelpersObject: String = "play.api.test.Helpers"

  /** Its methods that send a request. */
  val Sending: Set[String] = Set("route", "call", "jRoute")

  val Message: String =
    "a request through Play's Helpers, which a ScopedAppDbSpec's check of held connections does not see: send " +
      "with the spec's own route or call, or in a helper object with testkit.AppRequests (testing practices §2.4a)"

  def apply(u: WartUniverse): u.Traverser = {
    import u.universe._

    def isHelpers(qual: Tree): Boolean = {
      val s = qual.symbol
      s != null && s != NoSymbol && s.isModule && s.fullName == HelpersObject
    }

    def sends(t: Tree): Boolean =
      t.symbol != null && t.symbol != NoSymbol && Sending.contains(t.symbol.name.decodedName.toString)

    new Traverser {
      override def traverse(tree: Tree): Unit = tree match {
        // a deliberate exception, with its reason beside it
        case t if hasWartAnnotation(u)(t) => ()
        // by the method's own name: a renaming import (`{route => send}`) keeps the written one in the tree
        case t @ Select(qual, _) if sends(t) && isHelpers(qual) =>
          error(u)(tree.pos, Message)
          super.traverse(tree)
        case _ => super.traverse(tree)
      }
    }
  }
}
