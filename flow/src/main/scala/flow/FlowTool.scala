package flow

import flow.models.{AsBuilt, DesignD}

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}

/** The module's command line, run from the repository's root (`sbt "flow/runMain flow.FlowTool render"`):
  *
  *   - `check [name]`: each rule with its findings;
  *   - `render`: every model's report beside the plans, and its walker's page under `target/flow-model/`;
  *   - `compare`: the models side by side;
  *   - `findings name`: one finding per line, as the tests' expected files have them;
  *   - `expected`: writes the files the module's specs compare with (`flow/src/test/resources/flow/`), after a
  *     model changed on purpose.
  *
  * A model error ([[Validation]]) ends any of them with exit code 1.
  */
object FlowTool {

  /** The models, by the names of their reports. */
  val models: Seq[(String, FlowModel)] = Seq(
    "round-pages" -> AsBuilt.model,
    "round-pages.variant-d" -> DesignD.model
  )

  private val Expected = Paths.get("flow/src/test/resources/flow")
  private val Reports = Paths.get("docs/plans/flow-model")
  private val Walkers = Paths.get("target/flow-model")
  private val Template = "/flow/walker.template.html"

  private def read(path: String): String = new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8)

  /** The files the module's specs compare with, by name: each model's findings, one per line and sorted, and the
    * models' comparison. Every file ends with a line feed.
    */
  def expectedFiles(texts: Texts, scan: Seq[ViewUse]): Seq[(String, String)] = {
    val found = models.map { case (name, model) => (name, model, Rules.check(model, texts) ++ ViewScan.check(model, scan)) }
    found.map { case (name, _, findings) =>
      s"$name.findings.tsv" -> findings.map(_.line).sorted.map(_ + "\n").mkString
    } :+
      ("compare.md" -> (Stats.table(found.map { case (_, model, findings) =>
        model -> Stats.of(model, texts, findings)
      }) + "\n"))
  }

  def main(args: Array[String]): Unit = {
    val texts = new Texts(Texts.parse(read("conf/messages.en")))
    val errors = models.flatMap { case (name, model) => Validation.errors(model, texts).map(name + ": " + _) }
    if (errors.nonEmpty) {
      errors.foreach(Console.err.println)
      sys.exit(1)
    }
    lazy val scan = ViewScan.scan(Paths.get("web/app/views"))
    def findings(model: FlowModel) = Rules.check(model, texts) ++ ViewScan.check(model, scan)
    def named(names: Seq[String]) = if (names.isEmpty) models else models.filter(m => names.contains(m._1))

    args.toList match {
      case "check" :: names =>
        named(names).foreach { case (name, model) =>
          val all = findings(model)
          val resolved = model.resolved
          def title(id: String) = resolved.pages.find(_.id.id == id).fold(id)(p => p.title.getOrElse(texts(p.name)))
          println(s"== $name: ${model.title}")
          for ((rule, words) <- Rules.titles ++ (if (model.proposed) Nil else ViewScan.titles)) {
            val of = all.filter(f => f.rule == rule && f.accepted.isEmpty)
            println(s"$rule $words: " + (if (of.isEmpty) "ok" else of.size.toString))
            of.foreach(f => println(s"     ${title(f.page)}: ${f.text}"))
          }
          all.filter(_.accepted.isDefined).foreach(f =>
            println(s"accepted ${f.rule} ${title(f.page)}: ${f.text} (${f.accepted.getOrElse("")})"))
          val s = Stats.of(model, texts, all)
          println(s"\n${s.pages} pages, ${s.views} views, ${s.controls} controls, ${s.findings} findings, ${s.accepted} accepted\n")
        }
      case "render" :: Nil =>
        val template = {
          val in = getClass.getResourceAsStream(Template)
          try new String(in.readAllBytes(), StandardCharsets.UTF_8)
          finally in.close()
        }
        Files.createDirectories(Walkers)
        models.foreach { case (name, model) =>
          val all = findings(model)
          val report = Reports.resolve(name + ".md")
          Files.write(report,
            Report.markdown(model, name, texts, all, Stats.of(model, texts, all)).getBytes(StandardCharsets.UTF_8))
          println(s"wrote $report")
          val walker = Walkers.resolve(name + ".html")
          Files.write(walker, Walker.page(model, texts, all, template).getBytes(StandardCharsets.UTF_8))
          println(s"wrote $walker")
        }
      case "compare" :: names =>
        println(Stats.table(named(names).map { case (_, model) => model -> Stats.of(model, texts, findings(model)) }))
      case "expected" :: Nil =>
        expectedFiles(texts, scan).foreach { case (name, text) =>
          val file = Expected.resolve(name)
          Files.write(file, text.getBytes(StandardCharsets.UTF_8))
          println(s"wrote $file")
        }
      case "findings" :: name :: Nil if models.exists(_._1 == name) =>
        findings(models.find(_._1 == name).get._2).map(_.line).sorted.foreach(println)
      case _ =>
        Console.err.println(
          "usage: FlowTool check [name ...] | render | compare [name ...] | findings name | expected\n" +
            "names: " + models.map(_._1).mkString(", "))
        sys.exit(2)
    }
  }
}
