package warts

import org.wartremover.{WartTraverser, WartUniverse}

/** Refuses a Play action applied to a request directly in a class or object that extends `testkit.ScopedAppDbSpec`,
  * or a trait whose self-type does (testing practices §2.4a): `action(request)`, `action.apply(request).run()`,
  * `controller.m(1)(request)`, of an `EssentialAction` or an `Action`. Such a spec's `route` and `call` refuse a
  * request sent while the example's thread holds a connection of the shared pool, and a direct apply passes by them:
  * the spec sends through its `call`, or, where the request must keep its shape (no `Content-Length`, no body's
  * `Content-Type`, the body not sent), through its `runChecked` (`action(request).run()`) or `applyChecked`
  * (`action(request)`), which run the same check and then apply the action as before. It reads the compiler's
  * symbols: the enclosing definition's base classes and self-type, and the receiver's type and the argument's. Left
  * alone: `Action.apply()` (the action itself, as the routes call it); a spec on another base (a view spec,
  * `AppDbSpec`), also one nested in a checked spec; a trait whose self-type is only `AppDbSpecBase`, mixed into specs
  * of both bases; a helper object outside the spec; an action passed on as a function (`val f: RequestHeader => ...
  * = action`, `requests.map(action)`); and a definition that suppresses the wart,
  * `@SuppressWarnings(Array("warts.NoDirectActionCall"))`, with its reason.
  */
object NoDirectActionCall extends WartTraverser {

  /** The base whose classes, objects and self-typed traits are checked. */
  val ScopedBase: String = "testkit.ScopedAppDbSpec"

  /** What every specs2 spec extends: a spec nested in another is checked by its own base, not the enclosing one's. */
  val SpecBase: String = "org.specs2.specification.core.SpecificationStructure"

  /** The type whose application to a request is refused; `play.api.mvc.Action` extends it. */
  val EssentialActionType: String = "play.api.mvc.EssentialAction"

  /** What the argument is: a request's header, or a request with its body. */
  val RequestHeaderType: String = "play.api.mvc.RequestHeader"

  val Message: String =
    "an action applied to a request directly in a ScopedAppDbSpec, which its check of held connections does not see: " +
      "send with the spec's call, or its runChecked or applyChecked to keep the request's shape (testing practices " +
      "§2.4a)"

  def apply(u: WartUniverse): u.Traverser = {
    import u.universe._

    def named(s: Symbol, name: String): Boolean = s != null && s != NoSymbol && s.fullName == name

    // a class's or trait's own symbol, an object's class; its base classes and those of its self-type (a trait's
    // `this: ScopedAppDbSpec =>`; a class's self-type is the class)
    def bases(s: Symbol): List[Symbol] = {
      val c = if (s != null && s != NoSymbol && s.isModule) s.asModule.moduleClass else s
      if (c == null || c == NoSymbol || !c.isClass) Nil
      else c.asClass.baseClasses ++ c.asClass.selfType.baseClasses
    }

    def isScoped(s: Symbol): Boolean = bases(s).exists(named(_, ScopedBase))

    def isSpec(s: Symbol): Boolean = bases(s).exists(named(_, SpecBase))

    def isA(tpe: Type, name: String): Boolean = tpe != null && tpe.baseClasses.exists(named(_, name))

    // `apply` of an action, whose one argument is a request (not `Action.apply()`): by the argument's type, since an
    // `EssentialAction`'s is `Function1`'s, whose parameter is a type parameter
    def appliesToRequest(sel: Tree, qual: Tree, arg: Tree): Boolean = {
      val m = sel.symbol
      m != null && m != NoSymbol && m.isMethod && m.name == TermName("apply") && isA(qual.tpe, EssentialActionType) &&
        isA(arg.tpe, RequestHeaderType)
    }

    new Traverser {
      private var inScoped = false

      override def traverse(tree: Tree): Unit = tree match {
        // a deliberate exception, with its reason beside it
        case t if hasWartAnnotation(u)(t) => ()
        // a spec takes its own base, also one nested in another; any other class, object or def nested in a spec on
        // ScopedAppDbSpec is checked as the spec is
        case t: ImplDef if isSpec(t.symbol) || isScoped(t.symbol) =>
          val outer = inScoped
          inScoped = isScoped(t.symbol)
          try super.traverse(tree)
          finally inScoped = outer
        case Apply(sel @ Select(qual, _), List(arg)) if inScoped && appliesToRequest(sel, qual, arg) =>
          error(u)(sel.pos, Message)
          super.traverse(tree)
        case _ => super.traverse(tree)
      }
    }
  }
}
