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
  * default parser reads it; a multipart form (the round form, which has a file field) with its files read
  * into memory, never to disk, and given to the action as url-encoded fields, so that every reader of the
  * form (`asFormUrlEncoded`, the form's binding) works unchanged. A file's bytes are under
  * [[FormFileParser.fileKey]] of its field, as text of one character per byte (ISO-8859-1: no byte
  * changed), read by [[FormFileParser.file]]. A field without a file chosen (no name, no bytes) is left
  * out. Either way at most `maxBytes` (its fields and files together), else the error handler's 413 page;
  * a body that isn't valid multipart gets its 400 page (secure-coding §18).
  */
@Singleton
class FormFileParser @Inject() (parsers: PlayBodyParsers, errorHandler: HttpErrorHandler)(implicit mat: Materializer) {

  def apply(maxBytes: Long): BodyParser[AnyContent] = parsers.using { request =>
    if (FormFileParser.isMultipart(request)) multipart(request, maxBytes) else parsers.default(Some(maxBytes))
  }

  private def multipart(request: RequestHeader, maxBytes: Long): BodyParser[AnyContent] = {
    implicit val ec: ExecutionContext = ExecutionContext.parasitic
    parsers.maxLength(maxBytes, Multipart.multipartParser(maxBytes, allowEmptyFiles = true, FormFileParser.inMemory,
      errorHandler)).validateM {
      case Left(_)     => errorHandler.onClientError(request, REQUEST_ENTITY_TOO_LARGE, "").map(Left(_))
      case Right(form) => Future.successful(Right(AnyContentAsFormUrlEncoded(FormFileParser.fields(form))))
    }
  }
}

object FormFileParser {

  /** The form data key of the bytes of the file field `field`. */
  def fileKey(field: String): String = "file:" + field

  /** The bytes of the file posted in the field `field`, if a file was chosen there. */
  def file(data: Map[String, Seq[String]], field: String): Option[Array[Byte]] =
    data.get(fileKey(field)).flatMap(_.headOption).map(_.getBytes(StandardCharsets.ISO_8859_1))

  private def isMultipart(request: RequestHeader): Boolean =
    request.mediaType.exists(t => t.mediaType.equalsIgnoreCase("multipart") && t.mediaSubType.equalsIgnoreCase("form-data"))

  /** A file part's bytes, in memory (the body is at most the parser's `maxBytes`). */
  private val inMemory: Multipart.FilePartHandler[ByteString] = info =>
    Accumulator(Sink.fold[ByteString, ByteString](ByteString.empty)(_ ++ _)).map(bytes =>
      FilePart(info.partName, info.fileName, info.contentType, bytes, bytes.size.toLong, info.dispositionType))(
      ExecutionContext.parasitic)

  /** The form's fields, and each chosen file's bytes under its [[fileKey]]. */
  private def fields(form: MultipartFormData[ByteString]): Map[String, Seq[String]] =
    form.dataParts ++ form.files
      .filterNot(f => f.filename.isEmpty && f.ref.isEmpty)
      .groupBy(_.key)
      .map { case (key, files) => fileKey(key) -> files.map(_.ref.decodeString(StandardCharsets.ISO_8859_1)) }
}
