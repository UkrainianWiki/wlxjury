package flow

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

/** What the specs share: a file of the repository, and a small model to change. */
object Fixtures {

  def read(path: String): String = new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8)

  val List = PageId("list")
  val Files2 = PageId("files")
  val Form = PageId("form")

  val texts = new Texts(Map("list" -> "Rounds", "files" -> "Round files", "form" -> "Edit round {0}",
    "step.2" -> "Check the files", "save" -> "Save", "stop" -> "Stop"))

  /** Three pages: a list in the top menu, and two pages of a round menu. */
  def small: FlowModel = FlowModel(
    title = "Small", proposed = true, commit = "0000000",
    entry = Viewer.all.map(v => v -> (if (v == Viewer.Admin) List else Files2)).toMap,
    next = Map.empty,
    menu = Some(RoundMenu(
      items = Seq(MenuItem(Files2, Label("files"), setupLabel = Some(Label("step.2"))), MenuItem(Form, Label("form"))),
      buttons = Seq(Button("stop", Label("stop"), "Rounds.stop", Landing.Origin, Landing.Origin,
        shown = Shown(viewers = Some(Set(Viewer.Admin)), phases = Some(Phase.givenOut)))))),
    pages = Seq(
      Page(List, "list", "Rounds.list", takesFilter = true, inTopMenu = true, viewers = Set(Viewer.Admin),
        controls = Seq(
          Link("open-files", Label("files"), Files2, Carries.Filter),
          Link("open-form", Label("form"), Form, Carries.Filter))),
      Page(Files2, "files", "Rounds.files", also = Seq("step.2"), takesFilter = true, views = Seq("files"),
        inTopMenu = true,
        controls = Seq(
          Stay("tabs", Label("tabs", text = Some("its tabs"), generic = true)))),
      Page(Form, "form", "Rounds.form", takesFilter = true, viewers = Set(Viewer.Admin),
        controls = Seq(
          Button("save", Label("save", generic = true), "Rounds.save", Landing.On(Form), Landing.On(Form),
            Carries.Filter)))))
}
