package warts

import org.wartremover.{WartTraverser, WartUniverse}

import scala.collection.mutable
import scala.tools.nsc.Global

/** Refuses a fully qualified name in code (workflow practices §5.6): a chain the programmer wrote whose leftmost
  * name is a top-level package, such as `db.scalikejdbc.PoolTxRunner.read(...)` or `java.time.Instant.now()`. It
  * reads the compiler's symbols, so it has no list of roots: the project's packages and every library's are
  * covered as they come. It is reported once per chain, at the chain.
  *
  * After the typer an imported `Round` is a `Select(db.scalikejdbc, Round)` too, but its qualifier is synthetic
  * and has an offset position (the typer's `atPos(pos.focusStart)`), while a written qualifier has a range
  * position. So the written root is found by walking down the qualifiers while they have range positions.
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

    def written(t: Tree): Boolean = t.pos.isOpaqueRange

    /** The leftmost name the programmer wrote in the chain that ends at `t`. */
    def writtenRoot(t: Tree): Tree = t match {
      case Select(qual, _) if written(qual) && (qual.isInstanceOf[Select] || qual.isInstanceOf[Ident]) =>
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
      val text = root.pos.source.content
      val at = root.pos.start
      val prefix = nme.ROOTPKG.toString
      at + prefix.length <= text.length && new String(text, at, prefix.length) == prefix
    }

    /** A written chain from a top-level package that ends at `t`, if `t` is one. */
    def fullName(t: Tree): Boolean = written(t) && {
      val root = writtenRoot(t)
      (root ne t) && isTopLevelPackage(root.symbol) && !fromRootPackage(root) &&
        !names(t, root).startsWith(TwirlPrefix)
    }

    // A traverser checks one compilation unit. Synthetic members (a case class's `copy`, accessors) can carry
    // copies of a written tree with its positions: each written chain is reported once.
    val reported = mutable.Set.empty[(Int, Int)]

    val traverser = new Traverser {
      override def traverse(tree: Tree): Unit = tree match {
        case _: Import                                               => ()
        case PackageDef(_, stats)                                    => stats.foreach(traverse)
        case t if t.hasAttachment[analyzer.MacroExpansionAttachment] =>
          // the code as written: the macro's call, not the trees it generated (the call carries the attachment too)
          t.attachments.get[analyzer.MacroExpansionAttachment] match {
            case Some(a) if a.expandee ne t => traverse(a.expandee)
            case _                          => super.traverse(t)
          }
        case t @ (_: Select | _: Ident) if fullName(t) =>
          if (reported.add((t.pos.start, t.pos.end)))
            NoQualifiedName.this.error(u)(t.pos.asInstanceOf[u.universe.Position], Message)
        case t: TypeTree if t.original != null =>
          traverse(t.original)
        case t: MemberDef =>
          if (t.symbol != null) t.symbol.annotations.foreach(a => traverse(a.original))
          super.traverse(t)
        case _ => super.traverse(tree)
      }
    }
    traverser.asInstanceOf[u.Traverser]
  }
}
