package testkit

import org.objectweb.asm.{ClassReader, ClassVisitor, Handle, MethodVisitor, Opcodes, Type}

import java.nio.file.{Files, Path, Paths}
import java.util.IdentityHashMap
import scala.collection.concurrent.TrieMap
import scala.collection.immutable.ArraySeq
import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** What the compiled test classes refer to, read from their bytecode with ASM (no class is run): for each
  * method, the methods it calls (a lambda's body counts as called where the lambda is made), the fields it reads or
  * writes, the classes it makes or names, and its string constants. [[testkit.SerialGroupSpec]] follows the calls
  * from each spec to what it reaches.
  *
  * Names are the JVM's internal ones: `db/scalikejdbc/SharedTestDb$` for the object, `SharedTestDb` for its static
  * forwarders, `PlayTestDb` for a trait and `PlayTestDb.testDbApp$` for its static implementation.
  *
  * Kept compact, as a fork's heap is small (384 MB, testing practices §8.5): a read keeps one copy of each name and
  * of each reference (a call of `List.apply` is one object however many methods make it), and each class's methods
  * and each method's references in an array.
  */
object ClassRefs {

  /** A method of a class: its owner's internal name, its name and its descriptor. */
  final case class Method(owner: String, name: String, desc: String) {
    def show: String = s"${owner.replace('/', '.')}.$name"
  }

  /** What a method's code refers to. */
  sealed trait Ref { def owner: String }
  final case class Call(owner: String, name: String, desc: String) extends Ref
  final case class FieldUse(owner: String, name: String) extends Ref
  final case class Make(owner: String) extends Ref
  final case class TypeUse(owner: String) extends Ref
  final case class Text(value: String) extends Ref { def owner: String = "" }

  final case class MethodInfo(method: Method, access: Int, refs: Seq[Ref]) {
    def isAbstract: Boolean = (access & Opcodes.ACC_ABSTRACT) != 0
  }

  /** The methods a walk reached, each with the method that reached it first (`None` for a root). */
  type Reached = collection.Map[Method, (MethodInfo, Option[Method])]

  final case class ClassInfo(name: String, access: Int, superName: Option[String], interfaces: Seq[String],
      methods: Seq[MethodInfo]) {
    def method(name: String, desc: String): Option[MethodInfo] =
      methods.find(m => m.method.name == name && m.method.desc == desc)
    def isAbstract: Boolean = (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_INTERFACE)) != 0
    def parents: Seq[String] = superName.toSeq ++ interfaces
  }

  /** The methods `roots` reach through the calls among `classes`, each with the method that reached it first (`None`
    * for a root), so that a hit can name its path. A call to a method of a test class reaches its implementation
    * there or in a parent; a lambda's body is reached where the lambda is made; a class made (`new`) has its
    * constructor and the methods it overrides reached, since those are called from elsewhere (an object: its
    * constructor, made once by its own static initializer; a parent outside the test classes is loaded, not
    * initialised, to read its methods); any
    * member reached runs its class's static initializer, and an object's constructor. An abstract method called is
    * not followed to its implementations: those a spec runs are its own (the roots) or in a class it makes.
    * The methods of a class `stop` names are not followed (the test bases' and the shared fixtures' own code,
    * which [[testkit.SerialGroupSpec]] allows), though a call into one is still a reference of its caller.
    */
  final class Reach(classes: Map[String, ClassInfo], stop: String => Boolean, loader: ClassLoader) {

    private val externalMethods = TrieMap.empty[String, Set[(String, String)]]
    private val externalClasses = TrieMap.empty[String, Class[_]]
    private val lineages = TrieMap.empty[String, Seq[String]]
    // the walk's own, by identity (each call and method is one object of its read), written in `from` alone
    private val resolved = new IdentityHashMap[Call, Seq[MethodInfo]]
    private val inits = TrieMap.empty[String, Seq[MethodInfo]]
    private val stopped = TrieMap.empty[String, Boolean]
    private val edges = new IdentityHashMap[MethodInfo, Seq[MethodInfo]]

    private def memo[K, V <: AnyRef](in: IdentityHashMap[K, V], key: K)(value: => V): V = {
      val known = in.get(key)
      if (known != null) known
      else {
        val v = value
        in.put(key, v)
        v
      }
    }

    private def stops(owner: String): Boolean = stopped.getOrElseUpdate(owner, stop(owner))

    private def outside(name: String): Class[_] =
      externalClasses.getOrElseUpdate(name, Class.forName(name.replace('/', '.'), false, loader))

    /** The methods, by name and descriptor, of a class that is not a test class and of its parents. */
    private def methodsOutside(name: String): Set[(String, String)] =
      externalMethods.getOrElseUpdate(name, {
          val all = Iterator.iterate(Seq[Class[_]](outside(name)))(
            _.flatMap(c => Option(c.getSuperclass).toSeq ++ c.getInterfaces))
            .takeWhile(_.nonEmpty).flatten.flatMap(_.getDeclaredMethods)
          all.map(m => m.getName -> Type.getMethodDescriptor(m)).toSet
        })

    /** Whether a parent of `owner` declares the method too: a class made has its overrides called from elsewhere. */
    private def overrides(owner: String, m: MethodInfo): Boolean =
      classes(owner).parents.exists { parent =>
        classes.get(parent) match {
          case Some(c) => c.method(m.method.name, m.method.desc).nonEmpty || overrides(parent, m)
          case None    => methodsOutside(parent)((m.method.name, m.method.desc))
        }
      }

    /** `name` and its parents among the test classes, nearest first. */
    def lineage(name: String): Seq[String] = lineages.getOrElseUpdate(name, {
        val seen = mutable.LinkedHashSet.empty[String]
        val queue = mutable.Queue(name)
        while (queue.nonEmpty) {
          val next = queue.dequeue()
          if (seen.add(next)) classes.get(next).foreach(c => queue ++= c.parents)
        }
        seen.toSeq.filter(classes.contains)
      })

    /** Whether `name`, a test class, is a subclass of one of `bases` (classes outside the test classes): read from
      * the bytecode as far as its parents among the test classes go, so that only the parents outside them are
      * loaded (never initialised), not each test class.
      */
    def subclassOf(name: String, bases: Seq[Class[_]]): Boolean =
      lineage(name).iterator.flatMap(classes(_).parents).filterNot(classes.contains)
        .exists(p => bases.exists(_.isAssignableFrom(outside(p))))

    private def implementation(owner: String, name: String, desc: String): Option[MethodInfo] =
      lineage(owner).iterator.flatMap(c => classes(c).method(name, desc)).nextOption()

    private def targets(call: Call): Seq[MethodInfo] =
      if (!classes.contains(call.owner)) Nil
      else memo(resolved, call)(implementation(call.owner, call.name, call.desc).filterNot(_.isAbstract).toSeq)

    private def initializers(owner: String): Seq[MethodInfo] = inits.getOrElseUpdate(owner,
      classes.get(owner).toSeq.flatMap { c =>
        c.methods.filter(m => m.method.name == "<clinit>" || (owner.endsWith("$") && m.method.name == "<init>"))
      })

    /** What reaching `m` adds: `m`, or for a method of a stopped class, nothing, but a forwarder to a trait's
      * method that is followed (the trait's own code).
      */
    private def entered(m: MethodInfo): Seq[MethodInfo] =
      if (!stops(m.method.owner)) Seq(m)
      else m.refs match {
        case Seq(c @ Call(t, n, _)) if n == m.method.name + "$" && !stops(t) => targets(c).flatMap(entered)
        case _                                                               => Nil
      }

    /** The methods `m` reaches in one step, in the order the walk meets them: the same for every walk, so read once. */
    private def next(m: MethodInfo): Seq[MethodInfo] = memo(edges, m) {
      val out = mutable.ArrayBuffer.empty[MethodInfo]
      out ++= initializers(m.method.owner)
      m.refs.foreach {
        case c: Call =>
          out ++= targets(c)
          out ++= initializers(c.owner)
        case Make(owner) if owner.endsWith("$")     => out ++= initializers(owner)
        case Make(owner) if classes.contains(owner) =>
          out ++= classes(owner).methods.filter(m => m.method.name == "<init>" || overrides(owner, m))
        case f: FieldUse => out ++= initializers(f.owner)
        case _           =>
      }
      val found = out.iterator.flatMap(entered).distinctBy(_.method).toArray
      if (found.isEmpty) Nil else ArraySeq.unsafeWrapArray(found)
    }

    /** Every method reached from `roots`, with the method that reached it (`None` for a root): breadth first, so that
      * each method's path is its shortest one, as found first.
      */
    def from(roots: Seq[MethodInfo]): Reached = synchronized {
      val reached = mutable.LinkedHashMap.empty[Method, (MethodInfo, Option[Method])]
      val queue = mutable.Queue.empty[MethodInfo]
      def add(m: MethodInfo, by: Option[Method]): Unit =
        if (!reached.contains(m.method)) {
          reached(m.method) = (m, by)
          queue += m
        }
      roots.flatMap(entered).foreach(add(_, None))
      while (queue.nonEmpty) {
        val m = queue.dequeue()
        val by = Some(m.method)
        next(m).foreach(add(_, by))
      }
      reached
    }

    /** The path from a root to `method`, root first. */
    def path(reached: Reached, method: Method): Seq[Method] =
      Iterator.iterate(Option(method))(_.flatMap(m => reached.get(m).flatMap(_._2))).takeWhile(_.nonEmpty)
        .flatten.toSeq.reverse
  }

  /** The system property with the folders of the compiled test classes, of the application and of every project it
    * depends on that keeps them in a `test` folder. They are comma-separated and relative to the repository;
    * `build.sbt` sets it for the test JVMs.
    */
  val TestClassesProperty = "wlxjury.test-classes"

  /** The folders `property` lists; `own`, where this object's class was loaded from, has to be one of them. */
  def testClassesDirsOf(property: Option[String], own: Path): Seq[Path] = {
    val dirs = property.toList.flatMap(_.split(',')).map(_.trim).filter(_.nonEmpty).map(Paths.get(_).toRealPath())
    if (!dirs.contains(own.toRealPath()))
      throw new IllegalStateException(s"$own is not in -D$TestClassesProperty, which build.sbt sets for the test JVMs")
    dirs
  }

  lazy val testClassesDirs: Seq[Path] =
    testClassesDirsOf(sys.props.get(TestClassesProperty),
      Paths.get(getClass.getProtectionDomain.getCodeSource.getLocation.toURI))

  /** Every class under `dir`, by internal name. */
  def read(dir: Path): Map[String, ClassInfo] = {
    val pool = new Pool
    val stream = Files.walk(dir)
    try
      stream.iterator.asScala.filter(_.toString.endsWith(".class")).map { file =>
        val info = readClass(Files.readAllBytes(file), pool)
        info.name -> info
      }.toMap
    finally stream.close()
  }

  /** Every class under each of `dirs`. A folder without one is an error, or its classes would be passed over; so is
    * one class in two of them, since the class path's order would decide which one runs.
    */
  def readAll(dirs: Seq[Path]): Map[String, ClassInfo] = dirs.map { dir =>
    val classes = read(dir)
    if (classes.isEmpty) throw new IllegalStateException(s"No class in $dir")
    classes
  }.reduce { (all, more) =>
    val twice = all.keySet.intersect(more.keySet)
    if (twice.nonEmpty) throw new IllegalStateException(s"In two modules: ${twice.toSeq.sorted.mkString(", ")}")
    all ++ more
  }

  /** The test classes of every module: read by each spec that scans them and held by it alone, never JVM-wide, so
    * that what they take is freed with the spec, not kept for the rest of its fork (testing practices §8.5).
    */
  def testClasses(): Map[String, ClassInfo] = readAll(testClassesDirs)

  /** One copy of each name and each reference of a read: ASM makes a new string for each class's constant, and the
    * same calls, fields and types recur across thousands of methods.
    */
  final class Pool {
    private val strings = mutable.HashMap.empty[String, String]
    private val refs = mutable.HashMap.empty[Ref, Ref]
    def apply(s: String): String = strings.getOrElseUpdate(s, s)
    def apply(r: Ref): Ref = refs.getOrElseUpdate(r, r)
  }

  /** Records one method's references, and adds its [[MethodInfo]] to `into` at its end. */
  final class RefsVisitor(method: Method, access: Int, into: mutable.Buffer[MethodInfo], pool: Pool)
      extends MethodVisitor(Opcodes.ASM9) {
    private val refs = mutable.ArrayBuffer.empty[Ref]
    private def add(r: Ref): Unit = refs += pool(r)

    override def visitMethodInsn(opcode: Int, owner: String, name: String, desc: String, itf: Boolean): Unit =
      if (!owner.startsWith("[")) add(Call(pool(owner), pool(name), pool(desc)))
    override def visitFieldInsn(opcode: Int, owner: String, name: String, desc: String): Unit =
      add(FieldUse(pool(owner), pool(name)))
    override def visitTypeInsn(opcode: Int, tpe: String): Unit =
      if (!tpe.startsWith("[")) add(if (opcode == Opcodes.NEW) Make(pool(tpe)) else TypeUse(pool(tpe)))
    override def visitLdcInsn(value: Any): Unit = value match {
      case s: String                           => add(Text(s))
      case t: Type if t.getSort == Type.OBJECT => add(TypeUse(pool(t.getInternalName)))
      case _                                   =>
    }
    override def visitInvokeDynamicInsn(name: String, desc: String, bsm: Handle, args: Object*): Unit =
      args.foreach {
        case h: Handle => add(Call(pool(h.getOwner), pool(h.getName), pool(h.getDesc)))
        case s: String => add(Text(s)) // a string concatenation's recipe: its constant parts
        case _         =>
      }
    override def visitEnd(): Unit = into += MethodInfo(method, access, ArraySeq.from(refs))
  }

  def readClass(bytes: Array[Byte], pool: Pool = new Pool): ClassInfo = {
    var info: ClassInfo = null
    val methods = mutable.ArrayBuffer.empty[MethodInfo]
    val visitor = new ClassVisitor(Opcodes.ASM9) {
      private var name = ""
      private var access = 0
      private var superName: Option[String] = None
      private var interfaces = Seq.empty[String]

      override def visit(version: Int, access: Int, name: String, signature: String, superName: String,
          interfaces: Array[String]): Unit = {
        this.name = pool(name)
        this.access = access
        this.superName = Option(superName).map(pool(_))
        this.interfaces = ArraySeq.from(Option(interfaces).toSeq.flatten.map(pool(_)))
      }

      override def visitMethod(access: Int, methodName: String, desc: String, signature: String,
          exceptions: Array[String]): MethodVisitor =
        new RefsVisitor(Method(name, pool(methodName), pool(desc)), access, methods, pool)

      override def visitEnd(): Unit = info = ClassInfo(name, access, superName, interfaces, ArraySeq.from(methods))
    }
    new ClassReader(bytes).accept(visitor, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES)
    info
  }
}
