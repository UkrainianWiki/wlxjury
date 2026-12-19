package fix

import metaconfig.{ConfDecoder, Configured}
import metaconfig.generic.{Surface, deriveDecoder, deriveSurface}
import scalafix.v1._

import scala.collection.concurrent.TrieMap
import scala.meta._

/** Flags a fully qualified name in code (workflow practices §5.6): a selection chain whose leftmost
  * name is a top-level package, outside an import, export or package clause, such as
  * `db.scalikejdbc.PoolTxRunner.read(...)` or `java.time.Instant.now()`. Adapted from mediawiki4s's
  * syntactic `NoQualifiedName` (scalafix-rules/NoQualifiedName.scala there), which names its roots;
  * this one is semantic: SemanticDB says which names are packages, so it has no list of roots and a
  * new library is covered as it comes.
  *
  * The chain counts once however long it is. Strings and comments are not code, so they are never
  * flagged. Left alone: a chain written from `_root_` (the form a clash with a local name needs) and
  * Play's call of a Twirl template, `views.html.<name>(...)` (TwirlPrefix).
  *
  * Rewrite: the chain up to its first segment that is not a package becomes that name, and the
  * import is added (`db.scalikejdbc.Round.findById(x)` becomes `Round.findById(x)` with
  * `import db.scalikejdbc.Round`). The rule only lints when the short name would mean something
  * else in the file: another import or definition of that name, a sibling in the file's package, a
  * name Scala imports by default (`scala._`, `Predef`, `java.lang._`), a use of the name for
  * another symbol, or two chains with the same short name for different things.
  *
  * `NoQualifiedName.lintOnly = true` (in .scalafix.conf, or `--settings.NoQualifiedName.lintOnly=true`
  * on the command line) reports every chain and rewrites none: a count of all of them.
  */
final case class NoQualifiedNameConfig(lintOnly: Boolean = false)

object NoQualifiedNameConfig {
  val default: NoQualifiedNameConfig = NoQualifiedNameConfig()
  implicit val surface: Surface[NoQualifiedNameConfig] = deriveSurface[NoQualifiedNameConfig]
  implicit val decoder: ConfDecoder[NoQualifiedNameConfig] = deriveDecoder(default)
}

class NoQualifiedName(config: NoQualifiedNameConfig) extends SemanticRule("NoQualifiedName") {

  def this() = this(NoQualifiedNameConfig.default)

  override def withConfiguration(c: Configuration): Configured[Rule] =
    c.conf.getOrElse("NoQualifiedName")(config).map(new NoQualifiedName(_))

  /** Play's call of a Twirl template keeps its full name (§5.6): the one named exception. */
  private val TwirlPrefix = List("views", "html")

  private def isPackage(sym: Symbol): Boolean = sym.value.endsWith("/")

  /** A package at the top of the tree (`db/`, `java/`), where a full name starts. A nested package reached by
    * an import or by Scala's defaults (`mutable` after `import scala.collection.mutable`, `math`, `sys`) is the
    * short form, not a full name.
    */
  private def isTopLevelPackage(sym: Symbol): Boolean =
    isPackage(sym) && sym.value.count(_ == '/') == 1 && !sym.isRootPackage && !sym.isEmptyPackage

  /** A symbol without its kind (`#` for a type, `.` for a term), so a class and its companion compare equal. */
  private def stem(sym: Symbol): String = sym.value.stripSuffix("#").stripSuffix(".")

  /** Inside an import or export clause, or the name of a package clause, where a full name is the point. */
  private def inClause(tree: Tree): Boolean = tree.parent match {
    case Some(_: Import | _: Importer | _: Export) => true
    case Some(p: Pkg) => p.ref eq tree
    case Some(p) => inClause(p)
    case None => false
  }

  /** The next link of a selection chain: the select whose qualifier is `tree`, and its name. */
  private def up(tree: Tree): Option[(Tree, Name)] = tree.parent match {
    case Some(s: Term.Select) if s.qual eq tree => Some((s, s.name))
    case Some(s: Type.Select) if s.qual eq tree => Some((s, s.name))
    case _ => None
  }

  /** One full name: `node` (the chain up to `name`) is written as `name`, imported from `path`. */
  private case class Hit(root: Term.Name, node: Tree, path: List[String], name: Name) {
    def short: String = name.value
    def importText: String = (path :+ short).mkString(".")
  }

  private def hitAt(root: Term.Name)(implicit doc: SemanticDocument): Option[Either[Term.Name, Hit]] = {
    if (root.value == "_root_" || up(root).isEmpty || inClause(root) || !isTopLevelPackage(root.symbol)) None
    else {
      val links = Iterator.iterate(up(root))(_.flatMap { case (t, _) => up(t) }).takeWhile(_.isDefined).flatten.toList
      val segments = root.value :: links.map(_._2.value)
      if (segments.startsWith(TwirlPrefix)) None
      else
        links.indexWhere { case (_, n) => !isPackage(n.symbol) } match {
          case -1 => Some(Left(root))
          case k => Some(Right(Hit(root, links(k)._1, segments.take(k + 1), links(k)._2)))
        }
    }
  }

  /** The importers' short names, wildcards and the packages around the file, read once per file. */
  private class FileNames(implicit doc: SemanticDocument) {
    private val importers = doc.tree.collect { case i: Importer => i }

    /** Short name -> the paths it is imported from. */
    val imported: Map[String, Set[String]] = importers.flatMap { i =>
      i.importees.collect {
        case Importee.Name(n) => n.value -> s"${i.ref.syntax}.${n.value}"
        case Importee.Rename(n, to) => to.value -> s"${i.ref.syntax}.${n.value}"
      }
    }.groupBy(_._1).map { case (k, v) => k -> v.map(_._2).toSet }

    /** The symbols whose members a wildcard brings in (a package's, its package object's, an object's). */
    val wildcards: List[Symbol] = importers.collect {
      case i if i.importees.exists(_.is[Importee.Wildcard]) => i.ref.symbol
    }.filterNot(_.isNone)

    /** The packages of the file's package clauses, outermost first (`package a; package b` is a and a.b). */
    val packages: List[Symbol] = doc.tree.collect { case p: Pkg => p.ref.symbol }.filterNot(_.isNone)

    val defined: Map[String, Set[String]] = doc.tree.collect {
      case d: Defn.Class => d.name.value -> stem(d.name.symbol)
      case d: Defn.Trait => d.name.value -> stem(d.name.symbol)
      case d: Defn.Object => d.name.value -> stem(d.name.symbol)
      case d: Defn.Type => d.name.value -> stem(d.name.symbol)
    }.groupBy(_._1).map { case (k, v) => k -> v.map(_._2).toSet }

    /** Every name written outside a chain and an import, with what it means: the uses of a short name. */
    val used: Map[String, Set[String]] = doc.tree.collect {
      case n: Term.Name if !n.parent.exists {
            case s: Term.Select => s.name eq n
            case p => p.is[Importee]
          } =>
        n.value -> stem(n.symbol)
      case n: Type.Name if !n.parent.exists(p => p.is[Type.Select] || p.is[Importee]) =>
        n.value -> stem(n.symbol)
    }.filter { case (_, s) => s.nonEmpty && !s.startsWith("local") }.groupBy(_._1).map { case (k, v) =>
      k -> v.map(_._2).toSet
    }
  }

  /** The members called `name` of `owner` (a package, or an object written as a term). */
  /** A classpath lookup is slow and the same names come up in file after file: one per owner and name in a run
    * (a rule instance is one run over one configuration, so one classpath).
    */
  private val members = TrieMap.empty[(String, String), Set[String]]

  private def membersNamed(owner: Symbol, name: String)(implicit doc: SemanticDocument): Set[String] =
    members.getOrElseUpdate((owner.value, name), lookUpMembers(owner, name))

  private def lookUpMembers(owner: Symbol, name: String)(implicit doc: SemanticDocument): Set[String] = {
    val base = owner.value
    val prefixes =
      if (base.endsWith("/")) List(base, base + "package.")
      else if (base.endsWith(".")) List(base)
      else Nil
    for {
      p <- prefixes.toSet[String]
      kind <- Set("#", ".")
      sym = Symbol(p + name + kind)
      if sym.info.isDefined
    } yield stem(sym)
  }

  /** The symbols the short name has in every Scala file without imports. */
  private def defaults(name: String)(implicit doc: SemanticDocument): Set[String] =
    membersNamed(Symbol("scala/"), name) ++ membersNamed(Symbol("scala/Predef."), name) ++
      membersNamed(Symbol("java/lang/"), name)

  override def fix(implicit doc: SemanticDocument): Patch = {
    val found = doc.tree.collect { case n: Term.Name => hitAt(n) }.flatten
    val hits = found.collect { case Right(h) => h }
    if (found.isEmpty) Patch.empty
    else {
      val names = new FileNames
      val targets: Map[String, Set[String]] =
        hits.groupBy(_.short).map { case (k, hs) => k -> hs.map(h => stem(h.name.symbol)).toSet }

      /** The package or object the target is a member of; a package object's member counts as its package's. */
      def ownerOf(h: Hit): Symbol = {
        val o = h.name.symbol.owner
        if (o.value.endsWith("/package.")) Symbol(o.value.stripSuffix("package.")) else o
      }

      /** What else the short name means in this file, besides the target. */
      def clashes(h: Hit): Set[String] = {
        val owner = ownerOf(h)
        (names.imported.getOrElse(h.short, Set.empty).filterNot(_ == h.importText).map("import " + _) ++
          names.defined.getOrElse(h.short, Set.empty) ++
          names.used.getOrElse(h.short, Set.empty) ++
          names.wildcards.filterNot(_ == owner).flatMap(membersNamed(_, h.short)) ++
          names.packages.filterNot(_ == owner).flatMap(membersNamed(_, h.short)) ++
          defaults(h.short) ++
          targets.getOrElse(h.short, Set.empty)) - stem(h.name.symbol)
      }

      /** The short name already means the target here: imported, a wildcard's, the file's package's or Scala's. */
      def visible(h: Hit): Boolean = {
        val owner = ownerOf(h)
        names.imported.getOrElse(h.short, Set.empty).contains(h.importText) ||
        names.packages.contains(owner) || names.wildcards.contains(owner) ||
        defaults(h.short).contains(stem(h.name.symbol))
      }

      val (fixed, linted) =
        hits.partition(h => !config.lintOnly && h.name.symbol.isGlobal && clashes(h).isEmpty)
      val imports = fixed.filterNot(visible).map(_.importText).distinct
      found.collect { case Left(root) => lint(root, "") }.asPatch +
        linted.map { h =>
          lint(h.root, if (config.lintOnly) "" else s"; `${h.short}` means something else here too")
        }.asPatch +
        fixed.map(h => Patch.replaceTree(h.node, h.name.syntax)).asPatch +
        imports.map(text => Patch.addGlobalImport(text.parse[Importer].get)).asPatch
    }
  }

  private def lint(root: Term.Name, why: String): Patch =
    Patch.lint(
      Diagnostic(
        "",
        s"a fully qualified name from `${root.value}`: import it (under an alias when names clash)$why",
        root.pos
      )
    )
}
