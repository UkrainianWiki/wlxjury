package controllers

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.util.{ByteString, ByteStringBuilder}
import play.api.http.HttpErrorHandler
import play.api.http.Status.{REQUEST_ENTITY_TOO_LARGE, SERVICE_UNAVAILABLE}
import play.api.libs.streams.Accumulator
import play.api.mvc.MultipartFormData.FilePart
import play.api.mvc.{AnyContent, AnyContentAsFormUrlEncoded, BodyParser, MultipartFormData, PlayBodyParsers, RequestHeader,
  Result}
import play.core.parsers.Multipart

import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

/** The round form's body parser (R6a: a CSV file as a round's file list): a url-encoded form as Play's
  * default parser reads it, at most `maxBytes`; a multipart form (the round form, which has a file field)
  * bounded before and while it is read (secure-coding §18):
  *
  *  - **signed in first:** a multipart body of a request whose session names no signed-in account (no
  *    [[Secured.UserName]], or a session past its lifetime; checked from the signed cookie, no database read)
  *    is refused at once with `signedOut`, its body not read;
  *  - **at most [[FormFileParser.MaxInFlight]] at once:** past them, the error handler's 503 page (the round
  *    form's says to try again), the body not read; a permit is held from the body's first byte until it is
  *    read and its file converted, and released however that ends;
  *  - **bounded and in memory, never on disk:** its fields at most `maxBytes` in all, each file at most
  *    [[FormFileParser.MaxFileBytes]], its bytes past that dropped as they stream in (the 413 page then);
  *  - **converted once:** each file's bytes are given to `convert` with its field's name, still inside the
  *    permit, and only the fields it returns reach the action (the round form: the CSV's list text,
  *    `RoundController.uploadedFields`); the bytes are not kept.
  *
  * The action gets url-encoded fields, so that every reader of the form (`asFormUrlEncoded`, the form's
  * binding) works unchanged. A field without a file chosen (no name, no bytes) is left out. A body that isn't
  * valid multipart gets the error handler's 400 page.
  */
@Singleton
class FormFileParser @Inject() (parsers: PlayBodyParsers, errorHandler: HttpErrorHandler)(implicit mat: Materializer) {

  /** The multipart bodies being read now ([[FormFileParser.MaxInFlight]]); open to the specs. */
  private[controllers] val inFlight = new Semaphore(FormFileParser.MaxInFlight)

  def apply(maxBytes: Long, signedOut: RequestHeader => Result,
      convert: (String, Array[Byte]) => Map[String, Seq[String]]): BodyParser[AnyContent] = parsers.using { request =>
    if (!FormFileParser.isMultipart(request)) parsers.default(Some(maxBytes))
    else if (!Secured.signedInSession(request)) BodyParser(_ => Accumulator.done(Left(signedOut(request))))
    else if (!inFlight.tryAcquire())
      BodyParser(_ => Accumulator.done(errorHandler.onClientError(request, SERVICE_UNAVAILABLE, "").map(Left(_))(
        ExecutionContext.parasitic)))
    else held(multipart(request, maxBytes, convert))
  }

  /** `parser`, its permit released once, when its body is read or fails. */
  private def held(parser: BodyParser[AnyContent]): BodyParser[AnyContent] = BodyParser { request =>
    implicit val ec: ExecutionContext = ExecutionContext.parasitic
    val released = new AtomicBoolean(false)
    def release(): Unit = if (released.compareAndSet(false, true)) inFlight.release()
    try parser(request).map { result => release(); result }.recover { case e => release(); throw e }
    catch { case NonFatal(e) => release(); throw e }
  }

  private def multipart(request: RequestHeader, maxBytes: Long,
      convert: (String, Array[Byte]) => Map[String, Seq[String]]): BodyParser[AnyContent] = {
    implicit val ec: ExecutionContext = ExecutionContext.parasitic
    def tooLarge = errorHandler.onClientError(request, REQUEST_ENTITY_TOO_LARGE, "").map(Left(_))
    // the fields' bytes (Play's memory buffer for data parts), each file (inMemory) and the whole body
    parsers.maxLength(maxBytes + FormFileParser.MaxFileBytes + FormFileParser.Framing,
      Multipart.multipartParser(maxBytes, allowEmptyFiles = true, FormFileParser.inMemory, errorHandler)).validateM {
      case Left(_) => tooLarge
      case Right(form) if form.files.exists(_.ref.isEmpty) => tooLarge
      case Right(form) => Future.successful(Right(AnyContentAsFormUrlEncoded(FormFileParser.fields(form, convert))))
    }
  }
}

object FormFileParser {

  /** A file's limit (R6a: a list of 100,000 rows of file name and page id is about 7 MB). */
  val MaxFileBytes: Long = 10L * 1024 * 1024

  /** The prefix of the fields `convert` returns (RoundController.uploadedFields): never taken from the body. */
  val ConvertedPrefix = "upload:"

  /** Multipart bodies read at once (each up to about 12 MB, and its file's conversion). */
  val MaxInFlight = 2

  /** The multipart framing a body may add to its fields and files (boundaries and part headers). */
  private val Framing: Long = 64L * 1024

  private def isMultipart(request: RequestHeader): Boolean =
    request.mediaType.exists(t => t.mediaType.equalsIgnoreCase("multipart") && t.mediaSubType.equalsIgnoreCase("form-data"))

  /** A file part's bytes, in memory, up to [[MaxFileBytes]]; None past it (the rest dropped as it streams). */
  private val inMemory: Multipart.FilePartHandler[Option[ByteString]] = info =>
    Accumulator(Sink.fold[Option[ByteStringBuilder], ByteString](Some(ByteString.newBuilder)) { (kept, chunk) =>
      kept.filter(_.length + chunk.length <= MaxFileBytes).map(_ ++= chunk)
    }).map { built =>
      val bytes = built.map(_.result())
      FilePart(info.partName, info.fileName, info.contentType, bytes, bytes.fold(-1L)(_.size.toLong), info.dispositionType)
    }(ExecutionContext.parasitic)

  /** The form's fields, and what `convert` makes of each chosen file (the bytes not kept). */
  private def fields(form: MultipartFormData[Option[ByteString]],
      convert: (String, Array[Byte]) => Map[String, Seq[String]]): Map[String, Seq[String]] =
    // a posted field named as a conversion's is dropped: only `convert` writes those
    form.files.filterNot(f => f.filename.isEmpty && f.ref.exists(_.isEmpty))
      .foldLeft(form.dataParts.filterNot(_._1.startsWith(ConvertedPrefix))) { (fields, file) =>
      fields ++ file.ref.fold(Map.empty[String, Seq[String]])(bytes => convert(file.key, bytes.toArrayUnsafe()))
    }
}
