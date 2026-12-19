// logLevel := Level.Warn

resolvers ++= Seq(
  Resolver.file("file", new File(Path.userHome.absolutePath + "/.ivy2/local/"))
)
resolvers += Classpaths.sbtPluginReleases

// Use the Play sbt plugin for Play projects
addSbtPlugin("org.playframework" % "sbt-plugin" % "3.0.12")

addSbtPlugin("com.github.sbt" % "sbt-native-packager" % "1.13.0")

// Fingerprints packaged assets (pipelineStages in build.sbt)
addSbtPlugin("com.github.sbt" % "sbt-digest" % "2.1.0")

// Coverage (CI job "coverage", docs/plans/2026-11-03-ci-and-scalawiki-packages.md). scoverage's
// compiler plugin is published per full Scala version, so it moves with scalaVersion: 2.13.18
// needs sbt-scoverage 2.4.x (its plugin 2.5.2 has a 2.13.18 build; 2.3.1's plugin has none).
addSbtPlugin("org.scoverage" % "sbt-scoverage" % "2.4.4")

addDependencyTreePlugin

addSbtPlugin("pl.project13.scala" % "sbt-jmh" % "0.4.8")

addSbtPlugin("io.gatling" % "gatling-sbt" % "4.2.4")

// scalafmt (`sbt fmt`, `sbt fmtCheck`; docs/plans/2026-12-17-scalafmt-check.md §7.1). The formatter's
// own version is `version` in .scalafmt.conf, fetched by the plugin. 2.6.x needs sbt 1.12.9 or later
// (dependencies practices §2.1a).
addSbtPlugin("org.scalameta" % "sbt-scalafmt" % "2.6.2")

// Scalafix (`sbt "scalafixAll --check"`; workflow practices §5.6, dependencies practices §2.1b): the
// local rule scalafix-rules/NoQualifiedName.scala, which reads SemanticDB. 0.14.10, released 2026-11-08;
// its SemanticDB plugin (`scalafixSemanticdb`, scalameta 4.17.4, released 2026-09-11) has a 2.13.18 build.
addSbtPlugin("ch.epfl.scala" % "sbt-scalafix" % "0.14.10")
