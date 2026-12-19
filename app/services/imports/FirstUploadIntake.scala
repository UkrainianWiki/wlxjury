package services.imports

import controllers.Secured
import db.scalikejdbc.{FirstUploadJdbc, ImageJdbc, PoolTxRunner}
import play.api.Logging
import scalikejdbc.DBSession

import scala.util.control.NonFatal

/** The first-upload facts of files a job fetches anyway (an import, a list round's lines, extra files):
  * looked up on Commons before the step's transaction ([[fetch]]), written in it ([[write]]). Only the
  * files Commons answered with their history are written; the others stay unchecked, for the next
  * lookup or root's backfill ([[FirstUploadBackfillHandler]]).
  */
object FirstUploadIntake extends Logging {

  /** Of `pageIds`, those not checked yet, asked on Commons; outside any transaction. A lookup that
    * throws (the source counts failed batches itself, so only a bug or a fake does) is counted as
    * failed: the files stay unchecked and the caller's step goes on.
    */
  def fetch(source: CommonsSource, pageIds: Seq[Long]): CommonsSource.FirstUploads = {
    val ids = pageIds.distinct
    // the entry's one read, before the Commons calls: no connection held across them
    val checked = PoolTxRunner.read(implicit s => FirstUploadJdbc.find(ids)).keySet
    val pending = ids.filterNot(checked)
    if (pending.isEmpty) CommonsSource.FirstUploads.empty
    else
      try source.firstUploads(pending)
      catch {
        case NonFatal(e) =>
          val reference = Secured.newReference()
          logger.warn(
            s"first_upload_lookup_failed files=${pending.size} error=${e.getClass.getSimpleName} ref=$reference")
          val batches = pending.grouped(CommonsSource.AuthorBatch).size
          CommonsSource.FirstUploads(asked = pending.size, batches = batches, failedBatches = batches,
            reference = Some(reference))
      }
  }

  /** Records the found facts of files not checked yet, in the caller's transaction: their `images` rows
    * for update in page order (db practices §7.3; a caller that locked them already, in a larger set,
    * keeps its order), then each written once. No round is locked: upload facts are not round
    * membership.
    *
    * @return the files recorded now
    */
  def write(found: Map[Long, CommonsSource.FirstUpload])(implicit session: DBSession): Int =
    if (found.isEmpty) 0
    else {
      val ids = found.keys.toSeq.sorted
      ImageJdbc.lockFiles(ids)
      ids.count(id => FirstUploadJdbc.recordIfUnchecked(id, found(id).at, found(id).uploader))
    }
}
