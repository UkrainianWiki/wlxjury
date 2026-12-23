package testkit

import org.objectweb.asm.{ClassReader, ClassVisitor, Handle, MethodVisitor, Opcodes, Type}

import java.nio.file.{Files, Path, Paths}
import scala.collection.concurrent.TrieMap
import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** What the compiled test classes refer to, read from their bytecode with ASM (no class is run): for each
  * method, the methods it calls (a lambda's body counts as called where the lambda is made), the fields it reads or
  * writes, the classes it makes or names, and its string constants. [[testkit.SerialGroupSpec]] follows the calls
  * from each spec to what it reaches.
  *
  * Names are the JVM's internal ones: `db/scalikejdbc/SharedTestDb$` for the object, `SharedTestDb` for its static
  * forwarders, `PlayTestDb` for a trait and `PlayTestDb.testDbApp$` for its static implementation.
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
    private val lineages = TrieMap.empty[String, Seq[String]]
    private val resolved = TrieMap.empty[Call, Seq[MethodInfo]]
    private val inits = TrieMap.empty[String, Seq[MethodInfo]]

    /** The methods, by name and descriptor, of a class that is not a test class and of its parents. */
    private def methodsOutside(name: String): Set[(String, String)] =
      externalMethods.getOrElseUpdate(name, {
          val cls = Class.forName(name.replace('/', '.'), false, loader)
          val all = Iterator.iterate(Seq[Class[_]](cls))(_.flatMap(c => Option(c.getSuperclass).toSeq ++ c.getInterfaces))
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

    private def implementation(owner: String, name: String, desc: String): Option[MethodInfo] =
      lineage(owner).iterator.flatMap(c => classes(c).method(name, desc)).nextOption()

    private def targets(call: Call): Seq[MethodInfo] = resolved.getOrElseUpdate(call,
      if (!classes.contains(call.owner)) Nil
      else implementation(call.owner, call.name, call.desc).filterNot(_.isAbstract).toSeq)

    private def initializers(owner: String): Seq[MethodInfo] = inits.getOrElseUpdate(owner,
      classes.get(owner).toSeq.flatMap { c =>
        c.methods.filter(m => m.method.name == "<clinit>" || (owner.endsWith("$") && m.method.name == "<init>"))
      })

    /** Every method reached from `roots`, with the method that reached it (`None` for a root). */
    def from(roots: Seq[MethodInfo]): Map[Method, (MethodInfo, Option[Method])] = {
      val reached = mutable.LinkedHashMap.empty[Method, (MethodInfo, Option[Method])]
      val queue = mutable.Queue.empty[MethodInfo]
      def add(m: MethodInfo, by: Option[Method]): Unit =
        if (stop(m.method.owner)) m.refs match {
          // a stopped class's forwarder to a trait's method that is followed: the trait's own code
          case Seq(c @ Call(t, n, _)) if n == m.method.name + "$" && !stop(t) => targets(c).foreach(add(_, by))
          case _                                                              =>
        }
        else if (!reached.contains(m.method)) {
          reached(m.method) = (m, by)
          queue += m
        }
      roots.foreach(add(_, None))
      while (queue.nonEmpty) {
        val m = queue.dequeue()
        val by = Some(m.method)
        initializers(m.method.owner).foreach(add(_, by))
        m.refs.foreach {
          case c: Call =>
            targets(c).foreach(add(_, by))
            initializers(c.owner).foreach(add(_, by))
          case Make(owner) if owner.endsWith("$")     => initializers(owner).foreach(add(_, by))
          case Make(owner) if classes.contains(owner) =>
            classes(owner).methods.filter(m => m.method.name == "<init>" || overrides(owner, m)).foreach(add(_, by))
          case f: FieldUse => initializers(f.owner).foreach(add(_, by))
          case _           =>
        }
      }
      reached.toMap
    }

    /** The path from a root to `method`, root first. */
    def path(reached: Map[Method, (MethodInfo, Option[Method])], method: Method): Seq[Method] =
      Iterator.iterate(Option(method))(_.flatMap(m => reached.get(m).flatMap(_._2))).takeWhile(_.nonEmpty)
        .flatten.toSeq.reverse
  }

  /** The folder of the compiled test classes: where this object's class was loaded from. */
  lazy val testClassesDir: Path = Paths.get(getClass.getProtectionDomain.getCodeSource.getLocation.toURI)

  /** Every class under `dir`, by internal name. */
  def read(dir: Path): Map[String, ClassInfo] = {
    val stream = Files.walk(dir)
    try
      stream.iterator.asScala.filter(_.toString.endsWith(".class")).map { file =>
        val info = readClass(Files.readAllBytes(file))
        info.name -> info
      }.toMap
    finally stream.close()
  }

  /** The test classes: read by each spec that scans them and held by it alone, never JVM-wide, so that what they
    * take (about 120 MB) is freed with the spec, not kept for the rest of its fork (testing practices §8.5).
    */
  def testClasses(): Map[String, ClassInfo] = read(testClassesDir)

  /** Records one method's references, and adds its [[MethodInfo]] to `into` at its end. */
  final class RefsVisitor(method: Method, access: Int, into: mutable.Buffer[MethodInfo])
      extends MethodVisitor(Opcodes.ASM9) {
    private val refs = mutable.Buffer.empty[Ref]

    override def visitMethodInsn(opcode: Int, owner: String, name: String, desc: String, itf: Boolean): Unit =
      if (!owner.startsWith("[")) refs += Call(owner, name, desc)
    override def visitFieldInsn(opcode: Int, owner: String, name: String, desc: String): Unit =
      refs += FieldUse(owner, name)
    override def visitTypeInsn(opcode: Int, tpe: String): Unit =
      if (!tpe.startsWith("[")) refs += (if (opcode == Opcodes.NEW) Make(tpe) else TypeUse(tpe))
    override def visitLdcInsn(value: Any): Unit = value match {
      case s: String                           => refs += Text(s)
      case t: Type if t.getSort == Type.OBJECT => refs += TypeUse(t.getInternalName)
      case _                                   =>
    }
    override def visitInvokeDynamicInsn(name: String, desc: String, bsm: Handle, args: Object*): Unit =
      args.foreach {
        case h: Handle => refs += Call(h.getOwner, h.getName, h.getDesc)
        case s: String => refs += Text(s) // a string concatenation's recipe: its constant parts
        case _         =>
      }
    override def visitEnd(): Unit = into += MethodInfo(method, access, refs.toSeq)
  }

  def readClass(bytes: Array[Byte]): ClassInfo = {
    var info: ClassInfo = null
    val methods = mutable.Buffer.empty[MethodInfo]
    val visitor = new ClassVisitor(Opcodes.ASM9) {
      private var name = ""
      private var access = 0
      private var superName: Option[String] = None
      private var interfaces = Seq.empty[String]

      override def visit(version: Int, access: Int, name: String, signature: String, superName: String,
          interfaces: Array[String]): Unit = {
        this.name = name
        this.access = access
        this.superName = Option(superName)
        this.interfaces = Option(interfaces).toSeq.flatten
      }

      override def visitMethod(access: Int, methodName: String, desc: String, signature: String,
          exceptions: Array[String]): MethodVisitor =
        new RefsVisitor(Method(name, methodName, desc), access, methods)

      override def visitEnd(): Unit = info = ClassInfo(name, access, superName, interfaces, methods.toSeq)
    }
    new ClassReader(bytes).accept(visitor, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES)
    info
  }
}
