package controllers

import modules.BlockingExecutionContext
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.util.{ByteString, ByteStringBuilder}
import play.api.http.HeaderNames
import play.api.http.HttpErrorHandler
import play.api.http.Status.{REQUEST_ENTITY_TOO_LARGE, SERVICE_UNAVAILABLE}
import play.api.libs.streams.Accumulator
import play.api.mvc.MultipartFormData.FilePart
import play.api.mvc.Request
import play.api.mvc.{
  AnyContent,
  AnyContentAsFormUrlEncoded,
  BodyParser,
  MultipartFormData,
  PlayBodyParsers,
  RequestHeader,
  Result
}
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
  *  - **at most [[FormFileParser.MaxInFlight]] large ones at once:** a body larger than the form's own
  *    `maxBytes` by its `Content-Length`, one without a usable length, or one with a `Transfer-Encoding`
  *    ([[FormFileParser.large]]) takes a permit; past them, the error handler's 503 page (the round form's says
  *    to try again), the body not read; a permit is held from the body's first byte until it is read and its file
  *    converted, and released however that ends. A body declared within `maxBytes` (a save with no file, or a
  *    small one) takes none, as a url-encoded form of that size takes none (review F43: two large uploads held
  *    every round save), and is read at most `maxBytes` whatever it really sends: one larger than it declared
  *    gets the 413 (a client can't take the small path to send a large body);
  *  - **bounded and in memory, never on disk:** its fields at most `maxBytes` in all, each file at most
  *    [[FormFileParser.MaxFileBytes]], its bytes past that dropped as they stream in (the 413 page then, saying
  *    the file is too large: [[FormFileParser.FileTooLarge]]);
  *  - **converted once:** each file's bytes are given to `convert` with its field's name, on the blocking pool
  *    (decoding and parsing a CSV is CPU work, not for a stream thread), still inside the permit, and only the
  *    fields it returns reach the action (the round form: the CSV's list text, `RoundController.uploadedFields`);
  *    the bytes are not kept. A posted field named as a conversion's ([[FormFileParser.ConvertedPrefix]]) is
  *    dropped from any body, url-encoded too, so the action may trust those fields.
  *
  * The action gets url-encoded fields, so that every reader of the form (`asFormUrlEncoded`, the form's
  * binding) works unchanged. A field without a file chosen (no name, no bytes) is left out. A body that isn't
  * valid multipart gets the error handler's 400 page.
  */
@Singleton
class FormFileParser @Inject() (parsers: PlayBodyParsers, errorHandler: HttpErrorHandler,
    blocking: BlockingExecutionContext)(implicit mat: Materializer) {

  /** The multipart bodies being read now ([[FormFileParser.MaxInFlight]]); open to the specs. */
  private[controllers] val inFlight = new Semaphore(FormFileParser.MaxInFlight)

  def apply(maxBytes: Long, signedOut: RequestHeader => Result,
      convert: (String, Array[Byte]) => Map[String, Seq[String]]): BodyParser[AnyContent] = parsers.using { request =>
    // a url-encoded form: as Play reads it, a field named as a conversion's dropped (only the parser writes those)
    if (!FormFileParser.isMultipart(request)) parsers.default(Some(maxBytes)).map {
      case AnyContentAsFormUrlEncoded(data) => AnyContentAsFormUrlEncoded(FormFileParser.posted(data))
      case other                            => other
    }(ExecutionContext.parasitic)
    else if (!Secured.signedInSession(request)) BodyParser(_ => Accumulator.done(Left(signedOut(request))))
    // a small body, as declared: at most `maxBytes` read, whatever it really sends
    else if (!FormFileParser.large(request, maxBytes)) multipart(request, maxBytes, convert, cap = maxBytes)
    else if (!inFlight.tryAcquire())
      BodyParser(_ =>
        Accumulator.done(errorHandler.onClientError(request, SERVICE_UNAVAILABLE, "").map(Left(_))(
          ExecutionContext.parasitic)))
    else held(multipart(request, maxBytes, convert,
      cap = maxBytes + FormFileParser.MaxFileBytes + FormFileParser.Framing))
  }

  /** `parser`, its permit released once, when its body is read or fails. */
  private def held(parser: BodyParser[AnyContent]): BodyParser[AnyContent] = BodyParser { request =>
    implicit val ec: ExecutionContext = ExecutionContext.parasitic
    val released = new AtomicBoolean(false)
    def release(): Unit = if (released.compareAndSet(false, true)) inFlight.release()
    try parser(request).map { result => release(); result }.recover { case e => release(); throw e }
    catch { case NonFatal(e) => release(); throw e }
  }

  /** The multipart body, read at most `cap` bytes in all (a 413 past it). */
  private def multipart(request: RequestHeader, maxBytes: Long,
      convert: (String, Array[Byte]) => Map[String, Seq[String]], cap: Long): BodyParser[AnyContent] = {
    implicit val ec: ExecutionContext = ExecutionContext.parasitic
    def tooLarge(message: String) = errorHandler.onClientError(request, REQUEST_ENTITY_TOO_LARGE, message).map(Left(_))
    // the fields' bytes (Play's memory buffer for data parts), each file (inMemory) and the whole body
    parsers.maxLength(cap,
      Multipart.multipartParser(maxBytes, allowEmptyFiles = true, FormFileParser.inMemory, errorHandler)).validateM {
      // over the whole cap: a body declared over the fields' limit is said as a file too large (review F42, about
      // 12 MB and more), any other as the form too large
      case Left(_) => tooLarge(FormFileParser.overCap(request, maxBytes))
      // a file over its limit, its rest dropped: said as the file's (review F42), not as a typed list's
      case Right(form) if form.files.exists(_.ref.isEmpty) => tooLarge(FormFileParser.FileTooLarge)
      // the conversion (decoding and parsing a CSV: up to about half a second) on the blocking pool, not on the
      // stream's thread; still inside the permit, which the parser's end releases
      case Right(form) => Future(Right(AnyContentAsFormUrlEncoded(FormFileParser.fields(form, convert))))(blocking)
    }
  }
}

object FormFileParser {

  /** A file's limit (R6a: a list of 100,000 rows of file name and page id is about 7 MB). */
  val MaxFileBytes: Long = 10L * 1024 * 1024

  /** The prefix of the fields `convert` returns (RoundController.uploadedFields): never taken from the body. */
  val ConvertedPrefix = "upload:"

  /** Large multipart bodies read at once (each up to about 12 MB, and its file's conversion). */
  val MaxInFlight = 2

  /** The 413's message for a file over [[MaxFileBytes]] (the error handler's page says so). */
  val FileTooLarge = "file_too_large"

  /** A body that takes a permit: larger than `maxBytes` (the form's own limit) by its `Content-Length`, without a
    * usable one (none, not a number, negative), or with a `Transfer-Encoding` (chunked: its length isn't the
    * `Content-Length`, which HTTP/1.0 may still send beside it). A body that declares at most `maxBytes` is read
    * at most `maxBytes` ([[apply]]'s small path): one that sends more gets the 413.
    */
  def large(request: RequestHeader, maxBytes: Long): Boolean =
    request.headers.get(HeaderNames.TRANSFER_ENCODING).isDefined || declared(request).forall(_ > maxBytes)

  /** The 413's message for a body over its whole cap: a file too large if it declared more than the fields' limit
    * (review F42, about 12 MB and more), else the form too large (a typed list; no usable length).
    */
  def overCap(request: RequestHeader, maxBytes: Long): String =
    if (declared(request).exists(_ > maxBytes + Framing)) FileTooLarge else ""

  /** The body's declared length, if usable. */
  def declared(request: RequestHeader): Option[Long] =
    request.headers.get(HeaderNames.CONTENT_LENGTH).flatMap(_.trim.toLongOption).filter(_ >= 0)

  /** The multipart framing a body may add to its fields and files (boundaries and part headers). */
  private[controllers] val Framing: Long = 64L * 1024

  /** The action's body is a form: url-encoded fields, as this parser gives a url-encoded or a multipart form. Any
    * other body it lets through (JSON, text, none) is not, and the round form's actions refuse it before reading it.
    */
  def isForm(request: Request[AnyContent]): Boolean = request.body match {
    case AnyContentAsFormUrlEncoded(_) => true
    case _                             => false
  }

  private def isMultipart(request: RequestHeader): Boolean =
    request.mediaType.exists(t =>
      t.mediaType.equalsIgnoreCase("multipart") && t.mediaSubType.equalsIgnoreCase("form-data"))

  /** A file part's bytes, in memory, up to [[MaxFileBytes]]; None past it (the rest dropped as it streams). */
  private val inMemory: Multipart.FilePartHandler[Option[ByteString]] = info =>
    Accumulator(Sink.fold[Option[ByteStringBuilder], ByteString](Some(ByteString.newBuilder)) { (kept, chunk) =>
      kept.filter(_.length + chunk.length <= MaxFileBytes).map(_ ++= chunk)
    }).map { built =>
      val bytes = built.map(_.result())
      FilePart(info.partName, info.fileName, info.contentType, bytes, bytes.fold(-1L)(_.size.toLong),
        info.dispositionType)
    }(ExecutionContext.parasitic)

  /** A body's own fields, without any named as a conversion's ([[ConvertedPrefix]]): only `convert` writes those,
    * so the action may trust them (a url-encoded `upload:sourceFile:list` is dropped).
    */
  def posted(data: Map[String, Seq[String]]): Map[String, Seq[String]] = data.filterNot(_._1.startsWith(ConvertedPrefix))

  /** The form's fields, and what `convert` makes of each chosen file (the bytes not kept). */
  private def fields(form: MultipartFormData[Option[ByteString]],
      convert: (String, Array[Byte]) => Map[String, Seq[String]]): Map[String, Seq[String]] =
    // a posted field named as a conversion's is dropped: only `convert` writes those
    form.files.filterNot(f => f.filename.isEmpty && f.ref.exists(_.isEmpty))
      .foldLeft(posted(form.dataParts)) { (fields, file) =>
        fields ++ file.ref.fold(Map.empty[String, Seq[String]])(bytes => convert(file.key, bytes.toArrayUnsafe()))
      }
}
