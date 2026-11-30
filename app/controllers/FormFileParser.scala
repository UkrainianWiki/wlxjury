package controllers

import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.util.ByteString
import play.api.http.HttpErrorHandler
import play.api.http.Status.REQUEST_ENTITY_TOO_LARGE
import play.api.libs.streams.Accumulator
import play.api.mvc.MultipartFormData.FilePart
import play.api.mvc.{AnyContent, AnyContentAsFormUrlEncoded, BodyParser, MultipartFormData, PlayBodyParsers, RequestHeader}
import play.core.parsers.Multipart

import java.nio.charset.StandardCharsets
import javax.inject.{Inject, Singleton}
import scala.concurrent.{ExecutionContext, Future}

/** The round form's body parser (R6a: a CSV file as a round's file list): a url-encoded form as Play's
  * default parser reads it, at most `maxBytes`; a multipart form (the round form, which has a file field)
  * with its fields at most `maxBytes` in all and each file at most [[FormFileParser.MaxFileBytes]], read into
  * memory, never to disk, and given to the action as url-encoded fields, so that every reader of the form
  * (`asFormUrlEncoded`, the form's binding) works unchanged. A file's bytes are under
  * [[FormFileParser.fileKey]] of its field, as text of one character per byte (ISO-8859-1: no byte changed),
  * read by [[FormFileParser.file]]. A field without a file chosen (no name, no bytes) is left out. Over a
  * limit: the error handler's 413 page (the round form's says to upload a long list as a CSV file), a file's
  * bytes past its limit dropped as they stream in; a body that isn't valid multipart gets its 400 page
  * (secure-coding §18).
  */
@Singleton
class FormFileParser @Inject() (parsers: PlayBodyParsers, errorHandler: HttpErrorHandler)(implicit mat: Materializer) {

  def apply(maxBytes: Long): BodyParser[AnyContent] = parsers.using { request =>
    if (FormFileParser.isMultipart(request)) multipart(request, maxBytes) else parsers.default(Some(maxBytes))
  }

  private def multipart(request: RequestHeader, maxBytes: Long): BodyParser[AnyContent] = {
    implicit val ec: ExecutionContext = ExecutionContext.parasitic
    def tooLarge = errorHandler.onClientError(request, REQUEST_ENTITY_TOO_LARGE, "").map(Left(_))
    // the fields' bytes (Play's memory buffer for data parts), each file (inMemory) and the whole body
    parsers.maxLength(maxBytes + FormFileParser.MaxFileBytes + FormFileParser.Framing,
      Multipart.multipartParser(maxBytes, allowEmptyFiles = true, FormFileParser.inMemory, errorHandler)).validateM {
      case Left(_) => tooLarge
      case Right(form) if form.files.exists(_.ref.isEmpty) => tooLarge
      case Right(form) => Future.successful(Right(AnyContentAsFormUrlEncoded(FormFileParser.fields(form))))
    }
  }
}

object FormFileParser {

  /** A file's limit (R6a: a list of 100,000 rows of file name and page id is about 7 MB). */
  val MaxFileBytes: Long = 10L * 1024 * 1024

  /** The multipart framing a body may add to its fields and files (boundaries and part headers). */
  private val Framing: Long = 64L * 1024

  /** The form data key of the bytes of the file field `field`. */
  def fileKey(field: String): String = "file:" + field

  /** The bytes of the file posted in the field `field`, if a file was chosen there. */
  def file(data: Map[String, Seq[String]], field: String): Option[Array[Byte]] =
    data.get(fileKey(field)).flatMap(_.headOption).map(_.getBytes(StandardCharsets.ISO_8859_1))

  private def isMultipart(request: RequestHeader): Boolean =
    request.mediaType.exists(t => t.mediaType.equalsIgnoreCase("multipart") && t.mediaSubType.equalsIgnoreCase("form-data"))

  /** A file part's bytes, in memory, up to [[MaxFileBytes]]; None past it (the rest dropped as it streams). */
  private val inMemory: Multipart.FilePartHandler[Option[ByteString]] = info =>
    Accumulator(Sink.fold[Option[ByteString], ByteString](Some(ByteString.empty)) { (kept, chunk) =>
      kept.filter(_.length + chunk.length <= MaxFileBytes).map(_ ++ chunk)
    }).map(bytes =>
      FilePart(info.partName, info.fileName, info.contentType, bytes, bytes.fold(-1L)(_.size.toLong), info.dispositionType))(
      ExecutionContext.parasitic)

  /** The form's fields, and each chosen file's bytes under its [[fileKey]]. */
  private def fields(form: MultipartFormData[Option[ByteString]]): Map[String, Seq[String]] =
    form.dataParts ++ form.files
      .filterNot(f => f.filename.isEmpty && f.ref.exists(_.isEmpty))
      .groupBy(_.key)
      .map { case (key, files) => fileKey(key) -> files.flatMap(_.ref).map(_.decodeString(StandardCharsets.ISO_8859_1)) }
}
