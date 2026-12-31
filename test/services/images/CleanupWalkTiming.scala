package services
package images

import com.typesafe.config.ConfigFactory
import org.apache.pekko.actor.ActorSystem
import play.api.Configuration
import ua.org.wikimedia.wlx.jury.Image

import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.{Files, Path}
import java.security.MessageDigest
import java.util.Comparator
import javax.imageio.ImageIO
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext}

/** Times the image cache's cleanup v2 on a synthetic cache of a full contest's size (the own-gallery plan §9.6, §7
  * R4): `dirs` image directories (38,370 by default, the fixture's files) of a 4:3 file's legacy widths, 7 each (the
  * fixture's 7.08), in Commons' hash directories, all hard links of a few small JPEGs (one per 10,000 links, under the
  * file system's limit), so the cache costs inodes, not disk. Prints the service's start
  * (the registry's walk, then the cleanup's), then the cleanup alone run again, warm. Nothing is deleted: every width
  * is a legacy one.
  *
  * {{{sbt "Test/runMain services.images.CleanupWalkTiming [dirs]"}}}
  */
object CleanupWalkTiming {

  def main(args: Array[String]): Unit = {
    val dirs = args.headOption.map(_.toInt).getOrElse(38370)
    val widths = Seq(150, 300, 333, 450, 500, 600, 666)
    val root = Files.createTempDirectory("cleanup-walk")
    implicit val system: ActorSystem = ActorSystem("CleanupWalkTiming")
    implicit val ec: ExecutionContext = system.dispatcher
    try {
      val config = Configuration(ConfigFactory.parseString(
        s"""wlxjury.thumbs.local-path = "${root.toAbsolutePath.toString.replace("\\", "/")}"
           |wlxjury.thumbs.wiki-base-url = "http://127.0.0.1:1"
           |""".stripMargin))
      val paths = new LocalImageCacheService(config, system) {
        override private[services] def deletedFiles(): Seq[Image] = Nil
      }
      Await.result(paths.unusedSizesCleanedUp, 1.minute)
      val sources = (0 to dirs * widths.size / 10000).map { n =>
        val source = root.resolve(s"source-$n.jpg")
        ImageIO.write(new BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB), "JPEG", source.toFile)
        source
      }
      val md5 = MessageDigest.getInstance("MD5")
      val written = System.currentTimeMillis()
      (1 to dirs).foreach { i =>
        val name = s"Walk_$i.jpg"
        val hash = md5.digest(name.getBytes("UTF-8")).map(b => f"$b%02x").mkString
        val image = Image(i.toLong, s"File:$name",
          Some(s"https://upload.wikimedia.org/wikipedia/commons/${hash.take(1)}/${hash.take(2)}/$name"), None, 4000,
          3000)
        widths.zipWithIndex.foreach { case (px, k) =>
          val f = paths.localFile(image, px).toPath
          Files.createDirectories(f.getParent)
          Files.createLink(f, sources(((i - 1) * widths.size + k) / 10000))
        }
      }
      sources.foreach(Files.delete)
      Files.delete(new File(root.toFile, paths.SizesMarker).toPath)
      println(s"cache written: $dirs directories, ${dirs * widths.size} files, " +
        s"${System.currentTimeMillis() - written} ms")

      val started = System.currentTimeMillis()
      val svc = new LocalImageCacheService(config, system) {
        override private[services] def deletedFiles(): Seq[Image] = Nil
      }
      Await.result(svc.unusedSizesCleanedUp, 30.minutes)
      println(s"start (registry walk, then cleanup v2): ${System.currentTimeMillis() - started} ms, " +
        s"registry ${svc.registrySize} files")

      Files.write(new File(root.toFile, svc.SizesMarker).toPath, "v1".getBytes("UTF-8"))
      val again = System.currentTimeMillis()
      Await.result(svc.cleanUpUnusedSizes(), 30.minutes)
      println(s"cleanup v2 alone, warm: ${System.currentTimeMillis() - again} ms, registry ${svc.registrySize} files")
    } finally {
      val stream = Files.walk(root)
      try stream.sorted(Comparator.reverseOrder[Path]()).forEach(p => Files.deleteIfExists(p): Unit)
      finally stream.close()
      Await.result(system.terminate(), 1.minute): Unit
    }
  }
}
