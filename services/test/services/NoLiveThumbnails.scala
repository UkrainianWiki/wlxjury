package services

import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.http.scaladsl.model.Uri
import play.api.Configuration
import services.imports.CommonsFileCheck
import testkit.LiveWikimedia

import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.Try

/** A test app's [[LocalImageCacheService]] (testing practices §5.3): a download from a Wikimedia host (the
  * default `wlxjury.thumbs.wiki-base-url`, `https://upload.wikimedia.org`) is refused and recorded
  * ([[LiveWikimedia.refusal]]) unless a live flag is set ([[LiveWikimedia.allowed]]); one from a spec's own
  * server (a `wiki-base-url` on the loopback) is the app's own. Bound by `testkit.SharedWikimedia.bindings`.
  */
@Singleton
final class NoLiveThumbnails @Inject() (config: Configuration, actorSystem: ActorSystem, fileCheck: CommonsFileCheck)(
    implicit ec: ExecutionContext
) extends LocalImageCacheService(config, actorSystem, Some(fileCheck)) {

  override private[services] def downloadWithRetry(url: String, attempt: Int,
      stopped: () => Boolean, priority: DownloadGate.Priority): Future[Option[Array[Byte]]] =
    if (NoLiveThumbnails.wikimedia(url) && !LiveWikimedia.allowed)
      Future.failed(LiveWikimedia.refusal("Thumbnails", "download"))
    else super.downloadWithRetry(url, attempt, stopped, priority)

  /** A download of `url`, its first attempt: `testkit.SharedWikimediaSpec`'s look at the refusal. */
  def download(url: String): Future[Option[Array[Byte]]] = downloadWithRetry(url, 1)
}

object NoLiveThumbnails {

  /** Whether `url` is on a Wikimedia host (wikimedia.org, wikipedia.org and their subdomains). */
  def wikimedia(url: String): Boolean =
    Try(Uri(url).authority.host.address().toLowerCase).toOption.exists { host =>
      Seq("wikimedia.org", "wikipedia.org").exists(d => host == d || host.endsWith("." + d))
    }
}
