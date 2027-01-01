package views.bs.bstest

import views.html.bs.Layout

/** horizontalField's own layout: a Twirl template can't write the type Scala 3 wants of an implicit. */
object TestLayouts {
  implicit val horizontal: Layout = Layout.horizontal("col-sm-3", "col-sm-9")
}
