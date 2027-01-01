package views

import controllers.{ContestFilesView, Global, RoundList}
import db.scalikejdbc.ImageJdbc
import play.api.i18n.Messages
import ua.org.wikimedia.wlx.jury.{Image, ImageWithRating}

import java.time.LocalDate

/** One file's tile as the shared partial draws it (snippets/galleryTile, the own-gallery plan §3.1): what every
  * gallery's tile has, whatever its caption. A round's list gives its caption (snippets/tileRankLine, by
  * [[TileOptions]]); the contest's files and a round's Matching files give none (no votes, no tally: `votes = none`),
  * but a file's mark of its deletion on Commons and its conflict of interest.
  *
  * @param image the file
  * @param thumb its image in the tile ([[TileImage.tile]], or [[TileImage.deleted]] for a file deleted on Commons)
  * @param largeUrl the file's large view in the page's list, which the tile's link opens
  * @param captionClass the classes of what the tile shows besides its image and of their least width: a caption's
  *   ([[TileOptions.captionClass]]), or what lies on a binary round's tile's image ([[TileOptions.overlayClass]]);
  *   none without either
  * @param deletedOn the day the file was found deleted on Commons, where the page marks it: its badge links the
  *   file's page on Commons, beside a link to ask for its undeletion there
  * @param coi the conflict of interest's person and role ("account — role"), where the page shows it (the contest's
  *   conflicts of interest, for those who may see authors): the link's title and, for screen readers, its text
  */
final case class TileFile(
    image: Image,
    thumb: TileImage,
    largeUrl: String,
    captionClass: Option[String] = None,
    deletedOn: Option[LocalDate] = None,
    coi: Option[String] = None) {

  def pageId: Long = image.pageId

  /** The badge's link: the file's page on Commons, with its deletion log ([[Global.commonsPageUrl]]). */
  def commonsUrl: String = Global.commonsPageUrl(image)
}

object TileFile {

  /** A file's tile in a round's list (a rated round's gallery, a by-rate list): at the scheme of the list's
    * thumbnails ([[RoundList.thumbSizesOf]]), with the caption's least width of the round. No deletion mark: a round's
    * lists show none.
    */
  def ofRound(file: ImageWithRating, list: RoundList): TileFile =
    TileFile(file.image, TileImage.tile(file.image, list.thumbSizesOf(file.pageId)), list.largeUrl(file.pageId),
      TileOptions.captionClass(list.round))

  /** A file's tile in a binary round's gallery, its vote's ✓ and ✗ or its chips on its image (snippets/tileOverlay):
    * as [[ofRound]], with the overlay's classes ([[TileOptions.overlayClass]], from the file's `comments`).
    */
  def ofBinary(file: ImageWithRating, list: RoundList, options: TileOptions, comments: Int): TileFile =
    ofRound(file, list).copy(captionClass = Some(TileOptions.overlayClass(file, list, options, comments)))

  /** A file's tile on the contest files page or a round's Matching files: its thumbnail at the contest's scheme, a
    * file deleted on Commons at its widths on disk ([[ContestFilesView.onDisk]]) and marked; the file's conflict of
    * interest where the view has the conflicts ([[ContestFilesView.coiFiles]], built only for those who may see
    * authors), its role named in the viewer's language.
    */
  def ofContest(file: ImageJdbc.StoredFile, view: ContestFilesView)(implicit messages: Messages): TileFile = {
    val thumb = file.deletedAt.fold(TileImage.tile(file.image, view.thumbSizes))(_ =>
      TileImage.deleted(file.image, view.onDisk.getOrElse(file.image.pageId, Nil)))
    TileFile(file.image, thumb, view.largeUrl(file.image.pageId), deletedOn = file.deletedAt.map(_.toLocalDate),
      coi = view.coiFiles.flatMap(_.get(file.image.pageId)).map(_.label))
  }
}
