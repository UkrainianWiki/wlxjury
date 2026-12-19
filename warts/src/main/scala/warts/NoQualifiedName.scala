package warts

import org.wartremover.{WartTraverser, WartUniverse}

import scala.collection.mutable
import scala.tools.nsc.Global

/** Refuses a fully qualified name in code (workflow practices §5.6): a chain the programmer wrote whose leftmost
  * name is a top-level package, such as `db.scalikejdbc.PoolTxRunner.read(...)` or `java.time.Instant.now()`. It
  * reads the compiler's symbols, so it has no list of roots: the project's packages and every library's are
  * covered as they come. It is reported once per chain, at its first name.
  *
  * After the typer an imported `Round` is a `Select(db.scalikejdbc, Round)` too, but its qualifier is synthetic
  * and has an offset position (the typer's `atPos(pos.focusStart)`), while a written qualifier has a range
  * position (transparent where the typer wraps it in `.apply`). So the written root is found by walking down the
  * qualifiers while they have range positions. Where the typer moves written code into a value of its own (a
  * hoisted qualifier, the arguments of a call with default or repeated parameters) it focuses the positions, and
  * the points and the text tell instead. A constant the typer folds is checked as written, and
  * `classOf[T]` by its text.
  *
  * Left alone: an import or package clause; a name written from `_root_`; Play's call of a Twirl template,
  * `views.html.<name>(...)` (TwirlPrefix); a nested package reached by an import (`mutable.ListBuffer` after
  * `import scala.collection.mutable`: its written root `mutable` is not a top-level package); and a macro's
  * expansion, whose own trees are checked as the code that called the macro was written.
  */
object NoQualifiedName extends WartTraverser {

  /** Play's call of a Twirl template keeps its full name (§5.6): the one named exception. */
  val TwirlPrefix: List[String] = List("views", "html")

  val Message: String = "a fully qualified name: import it, under a renaming import when two names clash"

  def apply(u: WartUniverse): u.Traverser = {
    val g = u.universe.asInstanceOf[Global]
    import g._

    def text(t: Tree): Array[Char] = t.pos.source.content

    /** The name at `t`'s point follows a dot in the source. */
    def afterDot(t: Tree): Boolean = {
      var at = t.pos.point - 1
      while (at >= 0 && text(t)(at).isWhitespace) at -= 1
      at >= 0 && text(t)(at) == '.'
    }

    // A written tree has a range position. The typer's synthetic qualifier of an imported name has an offset one;
    // a written qualifier it wraps keeps a range, made transparent where the typer adds `.apply` (`views.PageTitle(...)`).
    // Where the typer moved written code into a value of its own (a qualifier hoisted into a `stabilizer$` val, the
    // arguments of a call with default or repeated parameters) it focused the positions to offsets: there a written
    // qualifier's point is before its parent's, which follows a dot, and a synthetic one is at its parent's point (an
    // inserted `.apply` keeps the point of the name it applies).
    def written(qual: Tree, parent: Tree): Boolean =
      qual.pos.isRange || qual.pos.isOffset && parent.pos.isOffset && {
        val isApply = parent match { case Select(_, name) => name == nme.apply; case _ => false }
        if (isApply) qual.pos.point == parent.pos.point
        else qual.pos.point < parent.pos.point && afterDot(parent)
      }

    /** The leftmost name the programmer wrote in the chain that ends at `t`. */
    def writtenRoot(t: Tree): Tree = t match {
      case Select(qual, _) if written(qual, t) && (qual.isInstanceOf[Select] || qual.isInstanceOf[Ident]) =>
        writtenRoot(qual)
      case _ => t
    }

    /** The names of the chain from its written root up to `t`. */
    def names(t: Tree, root: Tree): List[String] =
      if (t eq root) List(t.symbol.name.decoded)
      else
        t match {
          case Select(qual, name) => names(qual, root) :+ name.decoded
          case _                  => Nil
        }

    def isTopLevelPackage(s: Symbol): Boolean =
      s != null && s != NoSymbol && s.hasPackageFlag && !s.isRoot && !s.isRootPackage && !s.isEmptyPackage &&
        s.owner.isRoot

    /** The root was written from `_root_`: the typer folds `_root_.java` into one `Ident(java)` whose range covers
      * both names, so the written text tells.
      */
    def fromRootPackage(root: Tree): Boolean = {
      val prefix = nme.ROOTPKG.toString
      def at(from: Int) = from >= 0 && from + prefix.length <= text(root).length &&
        new String(text(root), from, prefix.length) == prefix
      // a focused root's point is at its own name, after `_root_.`
      at(root.pos.start) || root.pos.isOffset && at(root.pos.point - prefix.length - 1)
    }

    /** A written chain from a top-level package that ends at `t`, if `t` is one: its written root. */
    object FullName {
      // the chain's own tree is opaque (or focused): the typer's desugarings (a pattern `val (a, b) = ...`, a `for`)
      // are transparent
      def unapply(t: Tree): Option[Tree] = t match {
        case _: Select | _: Ident if t.pos.isOpaqueRange || t.pos.isOffset =>
          Some(writtenRoot(t)).filter(root =>
            (root ne t) && isTopLevelPackage(root.symbol) && !fromRootPackage(root) &&
              !names(t, root).startsWith(TwirlPrefix))
        case _ => None
      }
    }

    /** `classOf[T]`, which the typer folds into a constant that keeps the class but not the tree written in the
      * brackets: the written text is compared with the class's full name.
      */
    def classOfFullName(t: Literal): Boolean = t.value.tag == ClazzTag && t.pos.isOpaqueRange && {
      val text = new String(t.pos.source.content, t.pos.start, t.pos.end - t.pos.start)
      val open = text.indexOf('[')
      val close = text.lastIndexOf(']')
      val sym = t.value.typeValue.typeSymbol
      open >= 0 && close > open && !sym.enclosingPackageClass.isEmptyPackageClass && {
        val inBrackets = text.substring(open + 1, close).takeWhile(_ != '[').filterNot(_.isWhitespace)
        inBrackets.contains('.') && inBrackets == sym.fullName &&
          !inBrackets.startsWith(TwirlPrefix.mkString("", ".", "."))
      }
    }

    // A traverser checks one compilation unit. Synthetic members (a case class's `copy`, accessors) and the typer's
    // lifted qualifiers and arguments can carry copies of a written tree, focused or not, whole or in part: each
    // written chain is reported once, at its written root (at `classOf`). Not at the chain's last name: the compiler
    // keeps one message per position, and a warning of its own there (an auto-application) would hide this one.
    val reported = mutable.Set.empty[Int]

    def report(at: Position): Unit =
      if (reported.add(at.point))
        NoQualifiedName.this.error(u)(at.asInstanceOf[u.universe.Position], Message)

    val traverser = new Traverser {
      override def traverse(tree: Tree): Unit = tree match {
        case _: Import            => ()
        case PackageDef(_, stats) => stats.foreach(traverse)
        // a deliberate exception, with its reason beside it: `@SuppressWarnings(Array("warts.NoQualifiedName"))`
        case t if hasWartAnnotation(u)(t.asInstanceOf[u.universe.Tree]) => ()
        case t if t.hasAttachment[analyzer.MacroExpansionAttachment]    =>
          // the code as written: the macro's call, not the trees it generated (the call carries the attachment too)
          t.attachments.get[analyzer.MacroExpansionAttachment] match {
            case Some(a) if a.expandee ne t => traverse(a.expandee)
            case _                          => super.traverse(t)
          }
        case FullName(root)                    => report(root.pos.focus)
        case t: Literal if classOfFullName(t)  => report(t.pos.focusStart)
        case t: TypeTree if t.original != null =>
          traverse(t.original)
        case t: Literal if t.hasAttachment[analyzer.OriginalTreeAttachment] =>
          // a constant the typer folded (a Java enum's value, a static final): the tree as written
          t.attachments.get[analyzer.OriginalTreeAttachment].foreach(a => traverse(a.original))
        case t: MemberDef =>
          if (t.symbol != null) t.symbol.annotations.foreach(a => traverse(a.original))
          super.traverse(t)
        case _ => super.traverse(tree)
      }
    }
    traverser.asInstanceOf[u.Traverser]
  }
}
