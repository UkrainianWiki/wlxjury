package controllers

import services.CutPicker
import ua.org.wikimedia.wlx.jury.BinaryOrder

/** The cut control's links ([[CutPicker]]). */
object CutPickerLinks {

  /** The rating view's page with cut `n` of previous round `prevId` (all the jurors' votes, in the
    * picker's order: `sort` the yes/no order, else by rate), scrolled to the cut's divider. `batch`: the viewer's
    * batch size in continuous loading ([[TileBatch]]), whose pages the view then has, carried as `n`.
    */
  def viewUrl(prevId: Long, order: Option[BinaryOrder], n: Int, batch: Option[Int] = None): String =
    routes.GalleryController.byRate(0,
      Pager.pageOf(n - 1, batch.getOrElse(RoundList.pageSizeOf(GalleryView.ByRate))), "all",
      prevId).url +
      s"?sort=${order.fold(ListOrder.ByRate.param)(_.param)}" +
      batch.fold("")(b => s"&${TileBatch.Param}=$b") + s"&${CutPicker.CutParam}=$n${CutPicker.CutFragment}"
}
