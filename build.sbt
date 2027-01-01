import sbt.Keys.{libraryDependencies, *}

// Extract dependency source jars to target/dep-sources/ as plain .scala/.java files.
// Run `sbt extractDepSources` once (or after adding new dependencies).
// Claude Code can then Grep/Read directly inside target/dep-sources/ instead of
// searching the web for library API signatures.
lazy val extractDepSources = taskKey[File]("Extract dependency source jars to target/dep-sources")

extractDepSources := {
  val report = (Test / updateClassifiers).value
  val outDir = target.value / "dep-sources"
  val log = streams.value.log
  IO.createDirectory(outDir)
  // sbt's IO.unzip refuses an entry that would land outside its folder (since sbt 1.13.1). Some source
  // jars carry such entries: jquery 3.7.1's has the absolute paths of the machine that built it. They are
  // skipped, with one line a jar naming how many; a jar that still fails is reported and its folder
  // removed, so the next run tries it again.
  // Windows forms too: a backslash separator or a drive letter would resolve outside the folder there.
  def inside(name: String) =
    !name.startsWith("/") && !name.startsWith("\\") && !name.matches("[A-Za-z]:.*") &&
      !name.split("[/\\\\]").contains("..")
  def outsideCount(jar: File): Int = {
    val zip = new java.util.zip.ZipFile(jar)
    try {
      val entries = zip.entries
      var n = 0
      while (entries.hasMoreElements) if (!inside(entries.nextElement.getName)) n += 1
      n
    } finally zip.close()
  }
  for {
    config <- report.configurations
    module <- config.modules
    (art, file) <- module.artifacts
    if art.classifier.contains("sources") && file.exists()
  } {
    val m = module.module
    val dest = outDir / m.organization / s"${m.name}-${m.revision}"
    if (!dest.exists()) {
      IO.createDirectory(dest)
      try {
        IO.unzip(file, dest, new SimpleFilter(inside))
        val skipped = outsideCount(file)
        if (skipped > 0) log.warn(s"Extracted ${m.name} ${m.revision}, skipping $skipped entries outside its folder")
        else log.info(s"Extracted ${m.name} ${m.revision}")
      } catch {
        case e: RuntimeException =>
          IO.delete(dest)
          log.warn(s"Skipped ${m.name} ${m.revision}: ${e.getMessage}")
      }
    }
  }
  outDir
}

// Run Jest tests in javascript-test/ as part of `sbt test`.
lazy val jsTest = taskKey[Unit]("Run Jest tests in javascript-test/")

jsTest := {
  val jsDir = baseDirectory.value / "javascript-test"
  // Windows can only start npm through its npm.cmd wrapper
  val npm = if (scala.util.Properties.isWin) "npm.cmd" else "npm"
  // node_modules is git-ignored: install Jest from package-lock.json on a fresh checkout, and
  // again when the lockfile changed since (npm records the install in node_modules/.package-lock.json)
  val installedLock = jsDir / "node_modules" / ".package-lock.json"
  if (!installedLock.exists() || installedLock.lastModified() < (jsDir / "package-lock.json").lastModified()) {
    val installed = scala.sys.process.Process(Seq(npm, "ci"), jsDir).!
    if (installed != 0) throw new MessageOnlyException("npm ci failed")
  }
  // `sbt coverage test` (the CI job "coverage") measures the JS too, into target/jest-coverage/
  // (javascript-test/package.json, "jest"). A plain `sbt test` runs without it.
  val coverageArgs = if (coverageEnabled.value) Seq("--coverage") else Seq("--no-coverage")
  val result = scala.sys.process.Process(Seq(npm, "test", "--") ++ coverageArgs, jsDir).!
  if (result != 0) throw new MessageOnlyException("Jest tests failed")
}

// Wire jsTest into the normal `sbt test` run.
Test / test := (Test / test).dependsOn(jsTest, warts / Test / test).value

// Scala coverage (sbt-scoverage), measured only by `sbt coverage test coverageAggregate` in the CI
// job "coverage" (plan: docs/plans/2026-11-03-ci-and-scalawiki-packages.md, "Test coverage").
// Not measured: generated code, i.e. the Twirl templates and the routes and reverse routes.
// The templates go by file only (below): views.html.bs also holds hand-written FieldView and
// Layout (web/app/views/bs/), which are measured.
coverageExcludedPackages := Seq(
  "router\\..*",
  "controllers\\.javascript\\..*",
  "controllers\\.Reverse.*",
  ".*BuildInfo.*"
).mkString(";")
// The same by file: every managed (generated) source under target/ (sbt-scoverage turns the `/`
// into Windows' separator there)
coverageExcludedFiles := ".*/target/.*"
// Report only: no build fails on coverage yet
coverageFailOnMinimum := false

// The round pages' flow model (docs/plans/2026-12-04-round-pages-d.md §4): the round's phases, the
// viewers, the pages and their controls as values, and the rules that check them. No library
// dependency, and only what Scala 2.13 and 3 share, so that it moves to Scala 3 by a recompile.
// Its tests and its tool (flow.FlowTool) read web/app/views, conf/messages.en and docs/plans/flow-model
// by paths from the repository's root: both are forked there.
// The shared sbt 1 remote cache (workflow practices §4.8; docs/plans/2026-11-30-test-framework-evaluation.md §14):
// off unless -Dwlxjury.remote-cache=<folder> or WLXJURY_REMOTE_CACHE=<folder> names a folder outside the
// repository, which the worktrees share. `pushRemoteCache` stores the Compile and Test classes of the
// application and its modules there with their Zinc analysis, `pullRemoteCache` fetches them before a compile.
// An entry is found by a key of everything its classes are compiled from (remoteCacheKey below); Zinc then checks each
// source and library against the analysis as in any incremental compile, so an entry that doesn't match
// recompiles what differs.
lazy val remoteCacheDir: Option[File] =
  sys.props.get("wlxjury.remote-cache").orElse(sys.env.get("WLXJURY_REMOTE_CACHE")).map(_.trim).filter(_.nonEmpty)
    .map(path => new File(path).getAbsoluteFile)
def remoteCacheOff(task: String) = new MessageOnlyException(
  s"$task: the shared compile cache is off. Name its folder with -Dwlxjury.remote-cache=<folder> or " +
    "WLXJURY_REMOTE_CACHE=<folder> (workflow practices §4.8).")
// A folder inside the checkout would be compiled from, packaged or committed: refused when the build loads.
ThisBuild / pushRemoteCacheTo := remoteCacheDir.map { dir =>
  if (dir.getCanonicalFile.toPath.startsWith((ThisBuild / baseDirectory).value.getCanonicalFile.toPath))
    throw new MessageOnlyException(
      "The shared compile cache's folder (-Dwlxjury.remote-cache or WLXJURY_REMOTE_CACHE) is inside the " +
        "checkout; name one outside it (workflow practices §4.8).")
  MavenCache("wlxjury-remote-cache", dir)
}
// Without a folder, sbt's pull and push fail with "empty.head"; these say what is missing instead.
lazy val remoteCacheOffSettings: Seq[Setting[_]] =
  if (remoteCacheDir.isDefined) Nil
  else Seq(pullRemoteCache := { throw remoteCacheOff("pullRemoteCache") },
    pushRemoteCache := {
      throw remoteCacheOff("pushRemoteCache")
    })

// sbt's push publishes through Ivy, which overwrites an entry in place (deletes the jar, then writes it again): a
// pull at that moment finds no jar or a truncated one. This push writes an entry only when its key has none, into a
// staging folder in the cache folder, and renames the whole version folder into place (one rename on one file
// system), so a pull finds no entry or a whole one, and an entry once written never changes. The layout is the one
// sbt's pull reads: <org>/<module>_2.13/0.0.0-<key>/<module>_2.13-0.0.0-<key>-cached-<compile|test>.jar, with
// its .sha1 and .md5, which Ivy checks.
def remoteCachePush(config: Configuration): Setting[Task[Unit]] =
  config / pushRemoteCache := Def.taskDyn {
    val dir = remoteCacheDir.getOrElse(throw remoteCacheOff("pushRemoteCache"))
    val id = (config / remoteCacheProjectId).value
    val name = s"${id.name}_${scalaBinaryVersion.value}"
    val entry = dir / id.organization.replace('.', '/') / name / id.revision
    if (entry.isDirectory) Def.task(streams.value.log.info(s"Remote cache entry of $name ${config.name} already there"))
    else
      Def.task {
        val log = streams.value.log
        val jar = (config / packageCache).value
        val classifier = (config / packageCache / artifact).value.classifier.getOrElse(config.name)
        val fileName = s"$name-${id.revision}-$classifier.jar"
        val staging = dir / ".staging" / s"$name-${id.revision}-${java.util.UUID.randomUUID}"
        def digest(algorithm: String) = {
          val md = java.security.MessageDigest.getInstance(algorithm)
          md.digest(IO.readBytes(staging / fileName)).map("%02x".format(_)).mkString
        }
        // The pulled classes run as code: what the push creates is writable by its owner only, whatever the
        // umask (a umask 002 would leave it group-writable). Not on a file system without POSIX permissions.
        def ownerWritable(f: File): Unit =
          try {
            val mode = if (f.isDirectory) "rwxr-xr-x" else "rw-r--r--"
            java.nio.file.Files.setPosixFilePermissions(f.toPath,
              java.nio.file.attribute.PosixFilePermissions.fromString(mode))
          } catch { case _: UnsupportedOperationException => () }
        def createOwnerWritable(d: File): Unit =
          if (!d.exists) {
            createOwnerWritable(d.getParentFile)
            if (d.mkdir()) ownerWritable(d)
          }
        // the entry and its files, as a pull reads them: present and whole once the rename is done
        def complete(d: File) = Seq("", ".sha1", ".md5").forall(ext => (d / s"$fileName$ext").isFile)
        try {
          createOwnerWritable(staging)
          IO.copyFile(jar, staging / fileName)
          IO.write(staging / s"$fileName.sha1", digest("SHA-1"))
          IO.write(staging / s"$fileName.md5", digest("MD5"))
          (staging.listFiles.toSeq :+ staging).foreach(ownerWritable)
          createOwnerWritable(entry.getParentFile)
          java.nio.file.Files.move(staging.toPath, entry.toPath, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
          log.info(s"Pushed the remote cache entry of $name ${config.name}")
        } catch {
          // Another run renamed the same key into place between the check and this rename. Linux reports it as a
          // plain FileSystemException ("Directory not empty"); any other failure, or an incomplete entry, is raised.
          case e: java.nio.file.FileSystemException if complete(entry) =>
            log.info(s"Remote cache entry of $name ${config.name} pushed by another run meanwhile")
        } finally IO.delete(staging)
      }
  }.value

// sbt's own key hashes the unmanaged sources and the library jars' stamps only: a change to a Twirl
// template, the routes, a resource, the compiler options or the upstream project's sources would find an
// entry of other classes. This one hashes, with their paths from the repository's root: the unmanaged and
// the generated sources (Twirl, routes), the resources, the libraries (by their place in Coursier's cache,
// or by content for a SNAPSHOT or a jar outside it), the Scala and sbt versions, the compiler options and
// the keys of the configurations compiled before it.
def remoteCacheKey(config: Configuration, upstream: Def.Initialize[Task[Seq[String]]]): Setting[Task[String]] =
  config / remoteCacheId := {
    val root = (LocalRootProject / baseDirectory).value.toPath.toAbsolutePath
    val coursier = csrCacheDirectory.value.toPath.toAbsolutePath
    def relative(base: java.nio.file.Path, f: File) =
      base.relativize(f.toPath.toAbsolutePath).toString.replace('\\', '/')
    def files(kind: String, fs: Seq[File]): Seq[String] =
      fs.filter(_.isFile).map(f => s"$kind ${relative(root, f)} ${Hash.toHex(Hash(f))}").sorted
    val jars = (config / externalDependencyClasspath).value.map(_.data).filter(_.isFile).map { jar =>
      val path = jar.toPath.toAbsolutePath
      if (path.startsWith(coursier) && !jar.getName.contains("SNAPSHOT"))
        s"jar ${relative(coursier, jar)} ${jar.length}"
      else s"jar ${jar.getName} ${Hash.toHex(Hash(jar))}"
    }.sorted
    // Zinc's analysis records the JDK's classes: an entry compiled on another JDK would match every source
    // and still recompile them all.
    val jdk = javaHome.value.getOrElse(file(sys.props("java.home"))).getCanonicalPath
    val parts = Seq(
      s"jdk $jdk ${sys.props("java.version")}",
      s"sbt ${sbtVersion.value}",
      s"scala ${scalaVersion.value}",
      s"scalac ${(config / scalacOptions).value.mkString(" ")}",
      s"javac ${(config / javacOptions).value.mkString(" ")}"
    ) ++ upstream.value.map("after " + _) ++ files("source", (config / unmanagedSources).value) ++
      files("generated", (config / managedSources).value) ++ files("resource",
        (config / unmanagedResources).value) ++ jars
    Hash.toHex(Hash(parts.mkString("\n")))
  }
remoteCacheKey(Compile,
  Def.task(Seq((flow / Compile / remoteCacheId).value, (core / Compile / remoteCacheId).value,
    (services / Compile / remoteCacheId).value, (webAuth / Compile / remoteCacheId).value,
    (api / Compile / remoteCacheId).value, (graphql / Compile / remoteCacheId).value,
    (web / Compile / remoteCacheId).value, (accountsPassword / Compile / remoteCacheId).value,
    (accountsEmail / Compile / remoteCacheId).value)))
remoteCacheKey(Test,
  Def.task(Seq((Compile / remoteCacheId).value, (flow / Test / remoteCacheId).value,
    (core / Test / remoteCacheId).value, (services / Test / remoteCacheId).value,
    (accountsPassword / Test / remoteCacheId).value, (accountsEmail / Test / remoteCacheId).value)))
remoteCachePush(Compile)
remoteCachePush(Test)
remoteCacheOffSettings

// The full-names wart (workflow practices §5.6): warts.NoQualifiedName, a WartRemover wart built by the subproject
// warts/ and run by the compiler on the main code of the application and its modules, the tests and the Gatling
// simulations. Each hit is a compile error by default (=error); -Dwlxjury.full-names=warn makes it a warning, and =off, for a one-off local run, leaves
// WartRemover out of the projects altogether (the compile and its options, the remote cache key, as without it).
lazy val fullNames: Option[String] =
  sys.props.get("wlxjury.full-names").map(_.trim).filter(_.nonEmpty).getOrElse("error") match {
    case "off"                      => None
    case level @ ("warn" | "error") => Some(level)
    case other                      =>
      throw new MessageOnlyException(s"-Dwlxjury.full-names=$other: want error, warn or off (workflow practices §5.6)")
  }
def fullNamesWart(p: Project): Project = fullNames match {
  case None        => p.disablePlugins(WartRemover)
  case Some(level) =>
    val wart = Wart.custom("warts.NoQualifiedName")
    p.settings(
      if (level == "error") wartremoverErrors += wart else wartremoverWarnings += wart,
      // warn lists every hit: scalac's default stops at 100 warnings a compile
      scalacOptions ++= (if (level == "warn") Seq("-Xmaxwarns", "100000") else Nil),
      // the wart's classes, compiled first; WartRemover passes them by paths from the root (no checkout's path)
      WartRemover.dependsOnLocalProjectWarts(warts),
      // the generated sources (routes, Twirl), which are not written by hand
      wartremoverExcluded ++= (Compile / managedSourceDirectories).value ++ (Test / managedSourceDirectories).value
    )
}

// The requests warts (testing practices §2.4a), on the app's tests only, errors. warts.NoHelpersRequest: a test sends
// a request through the spec's own route or call, a helper object through the spec's (testkit.AppRequests), never
// through Play's Helpers, whose requests a ScopedAppDbSpec's check of held connections does not see.
// warts.NoDirectActionCall: a class on ScopedAppDbSpec applies an action to a request only through that check (its
// call or runChecked), never directly. They run with the full-names wart (from the same warts/ project):
// -Dwlxjury.full-names=off leaves them out too.
def helpersRequestWart(p: Project): Project = fullNames match {
  case None    => p
  case Some(_) =>
    p.settings(
      Test / compile / wartremoverErrors ++=
        Seq(Wart.custom("warts.NoHelpersRequest"),
          Wart.custom("warts.NoDirectActionCall"))
    )
}

// The specs of core, services and the account modules (docs/plans/2026-12-31-module-tests-plan.md), in <module>/test/, with the parts of the
// harness they use: compiled against the module alone, and run by the root with its own (Test / definedTests below).
// These settings are for a run of one module's specs, e.g. core/testOnly: in one fork, from the repository's root,
// with the root's options and frameworks and the files that the root's classpath has from conf/ and test/resources/.
lazy val moduleTests: Seq[Setting[_]] = Seq(
  Test / scalaSource := baseDirectory.value / "test",
  Test / unmanagedSourceDirectories := Seq((Test / scalaSource).value),
  libraryDependencies ++= testLibraries ++ testRuntimeLibraries,
  dependencyOverrides ++= testcontainersOverrides,
  Test / scalacOptions ++= testUnusedPrivates,
  Test / fork := true,
  Test / baseDirectory := (LocalRootProject / baseDirectory).value,
  Test / javaOptions := (LocalRootProject / Test / javaOptions).value,
  Test / testFrameworks := (LocalRootProject / Test / testFrameworks).value,
  // the examples' threads of one spec at a time, as the fork's pool is sized for (SharedTestDb.sharedPoolSize)
  Test / testOptions := (LocalRootProject / Test / testOptions).value.map {
    case Tests.Argument(Some(specs2), args)
        if specs2 == new TestFramework(wlxjury.build.TestForks.GatedSpecs2Framework) =>
      Tests.Argument(specs2, withSpecs2Threads(args, 1): _*)
    case other => other
  },
  Test / trimSbtHeap := {
    (Test / compile).value
    streams.value.log.info(wlxjury.build.SbtHeap.trim().describe)
  },
  Test / parallelExecution := false,
  Test / testForkedParallel := false,
  Test / fullClasspath ++= Seq("conf", "test/resources").map(d =>
    Attributed.blank((LocalRootProject / baseDirectory).value / d)),
  Test / testGrouping := {
    (Test / trimSbtHeap).value
    val test = (Test / forkOptions).value
    val options = test.withRunJVMOptions(wlxjury.build.TestForks.forkJvmOptions(test.runJVMOptions))
      .withEnvVars(test.envVars + ("MALLOC_ARENA_MAX" -> "2"))
    Seq(new Tests.Group("<default>", (Test / definedTests).value, Tests.SubProcess(options)))
  }
)

// The warts themselves (above) and their specs, which compile snippets with WartRemover's compiler and the wart. Not on
// any classpath of the app: the compiler loads them as a plugin's classes.
lazy val warts =
  (project in file("warts"))
    .disablePlugins(WartRemover)
    .settings(
      name := "wlxjury-warts",
      scalaVersion := (LocalRootProject / scalaVersion).value,
      publish / skip := true,
      libraryDependencies ++= Seq(
        ("org.wartremover" % "wartremover" % wartremover.Wart.PluginVersion).cross(CrossVersion.full),
        "org.specs2" %% "specs2-core" % "4.20.9" % Test,
        // a macro for the spec's example of generated code
        "org.playframework" %% "play-json" % "3.0.6" % Test
      ),
      // the spec's compiler reads its classpath from java.class.path, which a forked JVM sets to the test classpath
      Test / fork := true,
      // the shared compile cache is the application's and its modules' (workflow practices §4.8): the wart
      // compiles in seconds, and sbt's own push would overwrite an entry in place
      pullRemoteCache := {},
      pushRemoteCache := {},
      // not the application's code: coverageAggregate counts every aggregated project it instruments
      coverageEnabled := false
    )

lazy val flow =
  (project in file("flow"))
    .settings(
      name := "wlxjury-flow",
      // the application's own: its jar is in the release beside wlxjury's (Docker's layer of our jars, by this prefix)
      organization := (LocalRootProject / organization).value,
      version := (LocalRootProject / version).value,
      scalaVersion := (LocalRootProject / scalaVersion).value,
      // a `match` that misses a case is an error here: RoundActions names every phase for every action, so a phase
      // added later does not compile until each action says what it is there
      scalacOptions += "-Wconf:cat=other-match-analysis:error",
      libraryDependencies += "org.specs2" %% "specs2-core" % "4.20.9" % Test,
      Test / fork := true,
      Test / baseDirectory := (LocalRootProject / baseDirectory).value,
      run / fork := true,
      run / baseDirectory := (LocalRootProject / baseDirectory).value,
      remoteCacheKey(Compile, Def.task(Seq.empty[String])),
      remoteCacheKey(Test,
        Def.task(Seq((Compile / remoteCacheId).value))),
      remoteCachePush(Compile),
      remoteCachePush(Test),
      remoteCacheOffSettings
    )
    .configure(fullNamesWart)

// The database layer and the domain (docs/plans/2026-12-31-core-module-plan.md): the domain's classes, the DAOs, the
// migrations' runner and the values stored in a row, without requests, views or Play's server. Its sources keep the
// app's packages and its folder layout, below core/app/. Its specs are in core/test/, or in services/test/ or test/ when
// they need more than core. The migrations' SQL is in the root's conf/db/migration/. The libraries, and what is
// excluded from them, are the root's too (below).
lazy val core =
  (project in file("core"))
    .settings(
      name := "wlxjury-core",
      organization := (LocalRootProject / organization).value,
      version := (LocalRootProject / version).value,
      scalaVersion := (LocalRootProject / scalaVersion).value,
      Compile / scalaSource := baseDirectory.value / "app",
      // what Play's plugin gives the root, so that a file moved here loses no warning
      scalacOptions ++= Seq("-deprecation", "-unchecked"),
      libraryDependencies ++= coreLibraries,
      // the root has it through play-mailer, which decides its version
      libraryDependencies += "com.sun.mail" % "jakarta.mail" % JakartaMailVersion,
      sharedResolution,
      moduleTests,
      // the rules of the test forks, which testkit.SpecGate and the root's specs use too
      Test / unmanagedSources += (LocalRootProject / baseDirectory).value / "project" / "TestForks.scala",
      remoteCacheKey(Compile, Def.task(Seq.empty[String])),
      remoteCacheKey(Test,
        Def.task(Seq((Compile / remoteCacheId).value))),
      remoteCachePush(Compile),
      remoteCachePush(Test),
      remoteCacheOffSettings
    )
    .configure(fullNamesWart, helpersRequestWart)

// The business rules, the jobs, the imports and the bots, and the values of the lists that they and the pages share
// (docs/plans/2026-12-31-services-module-plan.md), on core and without requests, pages, routes or Guice's wiring. As
// core, it keeps the app's packages and folder layout, below services/app/, and its specs are in services/test/, or in
// test/ when they need the pages, the wiring or the sources.
lazy val services =
  (project in file("services"))
    .dependsOn(core % "compile->compile;test->test")
    .settings(
      name := "wlxjury-services",
      organization := (LocalRootProject / organization).value,
      version := (LocalRootProject / version).value,
      scalaVersion := (LocalRootProject / scalaVersion).value,
      Compile / scalaSource := baseDirectory.value / "app",
      // as core's
      scalacOptions ++= Seq("-deprecation", "-unchecked"),
      libraryDependencies ++= coreLibraries ++ servicesLibraries,
      // the fixture accounts' password hashes (testkit.TestPasswords), for the specs of the modules above too
      libraryDependencies += bcryptLibrary % Test,
      sharedResolution,
      moduleTests,
      remoteCacheKey(Compile, Def.task(Seq((core / Compile / remoteCacheId).value))),
      remoteCacheKey(Test,
        Def.task(Seq((Compile / remoteCacheId).value, (core / Test / remoteCacheId).value))),
      remoteCachePush(Compile),
      remoteCachePush(Test),
      remoteCacheOffSettings
    )
    .configure(fullNamesWart, helpersRequestWart)

// Who is signed in and who may do what: the session, the permissions and the denials, the execution contexts and the
// request timing (docs/plans/2026-12-31-web-auth-module-plan.md), on services and without pages, routes or Play's
// filters, so that the APIs can use it without the pages. As core, it keeps the app's packages and folder layout, below
// web-auth/app/, and its specs are the root's.
lazy val webAuth =
  (project in file("web-auth"))
    .dependsOn(services)
    .settings(
      name := "wlxjury-web-auth",
      organization := (LocalRootProject / organization).value,
      version := (LocalRootProject / version).value,
      scalaVersion := (LocalRootProject / scalaVersion).value,
      Compile / scalaSource := baseDirectory.value / "app",
      // as core's
      scalacOptions ++= Seq("-deprecation", "-unchecked"),
      libraryDependencies ++= coreLibraries ++ servicesLibraries,
      sharedResolution,
      remoteCacheKey(Compile, Def.task(Seq((services / Compile / remoteCacheId).value))),
      remoteCacheKey(Test,
        Def.task(Seq((Compile / remoteCacheId).value))),
      remoteCachePush(Compile),
      remoteCachePush(Test),
      remoteCacheOffSettings
    )
    .configure(fullNamesWart)

// The REST API's endpoints, its caller's session or token and the JSON (docs/plans/2026-12-31-api-modules-plan.md), on
// web-auth and without pages: api.ApiRouter, which serves it under /api, is the root's. As core, it keeps the app's
// packages and folder layout, below api/app/, and its specs are the root's.
lazy val api =
  (project in file("api"))
    .dependsOn(webAuth)
    .settings(
      name := "wlxjury-api",
      organization := (LocalRootProject / organization).value,
      version := (LocalRootProject / version).value,
      scalaVersion := (LocalRootProject / scalaVersion).value,
      Compile / scalaSource := baseDirectory.value / "app",
      // as core's
      scalacOptions ++= Seq("-deprecation", "-unchecked"),
      libraryDependencies ++= coreLibraries ++ servicesLibraries ++ apiLibraries,
      sharedResolution,
      remoteCacheKey(Compile, Def.task(Seq((webAuth / Compile / remoteCacheId).value))),
      remoteCacheKey(Test,
        Def.task(Seq((Compile / remoteCacheId).value))),
      remoteCachePush(Compile),
      remoteCachePush(Test),
      remoteCacheOffSettings
    )
    .configure(fullNamesWart)

// GraphQL (POST /api/graphql): the schema, its queries and limits, and the controller, on api, whose caller it takes,
// and without pages. As core, it keeps the app's packages and folder layout, below graphql/app/, and its specs are
// the root's.
lazy val graphql =
  (project in file("graphql"))
    .dependsOn(api)
    .settings(
      name := "wlxjury-graphql",
      organization := (LocalRootProject / organization).value,
      version := (LocalRootProject / version).value,
      scalaVersion := (LocalRootProject / scalaVersion).value,
      Compile / scalaSource := baseDirectory.value / "app",
      // as core's
      scalacOptions ++= Seq("-deprecation", "-unchecked"),
      libraryDependencies ++= coreLibraries ++ servicesLibraries ++ apiLibraries ++ graphqlLibraries,
      sharedResolution,
      remoteCacheKey(Compile, Def.task(Seq((api / Compile / remoteCacheId).value))),
      remoteCacheKey(Test,
        Def.task(Seq((Compile / remoteCacheId).value))),
      remoteCachePush(Compile),
      remoteCachePush(Test),
      remoteCacheOffSettings
    )
    .configure(fullNamesWart)

// The pages (Twirl), their controllers and their routes (web/conf/web.routes, which conf/routes includes), with the
// webjars they link (docs/plans/2026-12-31-web-module-plan.md), on web-auth and the flow model, and without the APIs,
// which don't see it either. Twirl and Play's routes compiler by themselves: PlayScala would add a release and a run
// of the module's own. As core, it keeps the app's packages and folder layout, below web/app/, and its specs are the
// root's.
lazy val web =
  (project in file("web"))
    .enablePlugins(SbtTwirl, RoutesCompiler)
    .dependsOn(webAuth, flow)
    .settings(
      name := "wlxjury-web",
      organization := (LocalRootProject / organization).value,
      version := (LocalRootProject / version).value,
      scalaVersion := (LocalRootProject / scalaVersion).value,
      Compile / scalaSource := baseDirectory.value / "app",
      Compile / unmanagedSourceDirectories := Seq((Compile / scalaSource).value),
      Compile / resourceDirectory := baseDirectory.value / "conf",
      Compile / TwirlKeys.compileTemplates / sourceDirectories := Seq((Compile / scalaSource).value),
      // what the root has from PlayScala and its own settings
      TwirlKeys.templateImports := (LocalRootProject / TwirlKeys.templateImports).value,
      TwirlKeys.constructorAnnotations := (LocalRootProject / TwirlKeys.constructorAnnotations).value,
      routesImport := (LocalRootProject / routesImport).value,
      routesGenerator := (LocalRootProject / routesGenerator).value,
      Compile / routes / sources := Seq((Compile / resourceDirectory).value / "web.routes"),
      // as core's
      scalacOptions ++= Seq("-deprecation", "-unchecked"),
      libraryDependencies ++= coreLibraries ++ servicesLibraries ++ webLibraries,
      sharedResolution,
      coverageExcludedPackages := (LocalRootProject / coverageExcludedPackages).value,
      coverageExcludedFiles := (LocalRootProject / coverageExcludedFiles).value,
      remoteCacheKey(Compile,
        Def.task(Seq((webAuth / Compile / remoteCacheId).value, (flow / Compile / remoteCacheId).value))),
      remoteCacheKey(Test,
        Def.task(Seq((Compile / remoteCacheId).value))),
      remoteCachePush(Compile),
      remoteCachePush(Test),
      remoteCacheOffSettings
    )
    .configure(fullNamesWart)

// The password hasher (services.Passwords with bcrypt), on services. The root alone depends on it and binds it, unless the
// installation's passwords are off (docs/plans/2027-01-01-accounts-modules-plan.md). As core, it keeps the app's packages
// and folder layout, below accounts-password/app/, and its specs are in accounts-password/test/.
lazy val accountsPassword =
  (project in file("accounts-password"))
    .dependsOn(services % "compile->compile;test->test")
    .settings(
      name := "wlxjury-accounts-password",
      organization := (LocalRootProject / organization).value,
      version := (LocalRootProject / version).value,
      scalaVersion := (LocalRootProject / scalaVersion).value,
      Compile / scalaSource := baseDirectory.value / "app",
      // as core's
      scalacOptions ++= Seq("-deprecation", "-unchecked"),
      libraryDependencies ++= coreLibraries ++ servicesLibraries :+ bcryptLibrary,
      sharedResolution,
      moduleTests,
      remoteCacheKey(Compile, Def.task(Seq((services / Compile / remoteCacheId).value))),
      remoteCacheKey(Test,
        Def.task(Seq((Compile / remoteCacheId).value, (services / Test / remoteCacheId).value))),
      remoteCachePush(Compile),
      remoteCachePush(Test),
      remoteCacheOffSettings
    )
    .configure(fullNamesWart, helpersRequestWart)

// The SMTP mailer (services.SendMail with play-mailer) and the sign-in with Google, which proves an email address, on
// services. The root alone depends on it, and binds the mailer unless the installation's mail is off and makes the
// provider when it has a client. Its layout is as accounts-password's.
lazy val accountsEmail =
  (project in file("accounts-email"))
    .dependsOn(services % "compile->compile;test->test")
    .settings(
      name := "wlxjury-accounts-email",
      organization := (LocalRootProject / organization).value,
      version := (LocalRootProject / version).value,
      scalaVersion := (LocalRootProject / scalaVersion).value,
      Compile / scalaSource := baseDirectory.value / "app",
      // as core's
      scalacOptions ++= Seq("-deprecation", "-unchecked"),
      libraryDependencies ++= coreLibraries ++ servicesLibraries :+ mailerLibrary,
      sharedResolution,
      moduleTests,
      remoteCacheKey(Compile, Def.task(Seq((services / Compile / remoteCacheId).value))),
      remoteCacheKey(Test,
        Def.task(Seq((Compile / remoteCacheId).value, (services / Test / remoteCacheId).value))),
      remoteCachePush(Compile),
      remoteCachePush(Test),
      remoteCacheOffSettings
    )
    .configure(fullNamesWart, helpersRequestWart)

lazy val root =
  (project in file("."))
    .dependsOn(flow % "compile->compile;test->test", core % "compile->compile;test->test",
      services % "compile->compile;test->test", webAuth, api, graphql, web,
      accountsPassword % "compile->compile;test->test", accountsEmail % "compile->compile;test->test")
    .aggregate(flow, core, services, webAuth, api, graphql, web, accountsPassword, accountsEmail, warts)
    .configure(fullNamesWart, helpersRequestWart)
    .enablePlugins(
      PlayScala,
      PlayNettyServer,
      // The release artifact is the Universal ZIP (`sbt dist`); there are no Debian or RPM
      // packages. The ZIP's bin/wlxjury launcher comes from JavaServerAppPackaging; production's
      // systemd unit supplies /etc/default/wlxjury (JAVA_OPTS) as an EnvironmentFile.
      JavaServerAppPackaging,
      // `sbt Docker/publishLocal`: the docker-compose image, from the same staged files as the
      // ZIP (settings below; docs/deployment.md, "Run with docker-compose").
      DockerPlugin,
      JmhPlugin,
      GatlingPlugin
    )
    .settings(
      Jmh / sourceDirectory := (Test / sourceDirectory).value,
      Jmh / classDirectory := (Test / classDirectory).value,
      Jmh / dependencyClasspath := (Test / dependencyClasspath).value,
      // sbt-jmh adds jmh-core and its generators (with commons-math3 and jopt-simple) to Compile,
      // which shipped them in the release (runtime jars investigation, 2026-11-04, decision 2).
      // The benchmarks are in test/ and Jmh uses Test's classpath (above): Test is enough.
      libraryDependencies := libraryDependencies.value.map { m =>
        if (m.organization == "org.openjdk.jmh" && m.configurations.isEmpty) m % Test else m
      },
      // The simulations (test/gatling/simulations/, the only sources that use Gatling's DSL) compile in the Gatling
      // configuration, not in Test: `Test/compile` and `sbt test` leave them out, and `Gatling/compile` (which
      // `Gatling/testOnly` and gatlingAll run first) compiles them against Test's classes, the fixture and the
      // benchmarks of test/gatling/setup/ included (docs/plans/2026-11-30-test-framework-evaluation.md §5.1, gatling-config).
      // gatling-sbt's Gatling configuration extends Test but has only test tasks, so its compile was Test's: it gets
      // a compile of its own here, and Test's sources exclude the simulations.
      inConfig(Gatling)(Defaults.configSettings),
      Gatling / scalaSource := (Test / sourceDirectory).value / "gatling" / "simulations",
      Gatling / unmanagedSourceDirectories := Seq((Gatling / scalaSource).value),
      Gatling / unmanagedResourceDirectories := Nil,
      // The simulations one at a time in their JVM, whatever Test's specs in flight (Test / testForkedParallel,
      // on by default in a local run of 3 forks or more), which the Gatling configuration would inherit
      Gatling / testForkedParallel := false,
      Test / unmanagedSources := {
        val simulations = (Gatling / scalaSource).value.toPath
        (Test / unmanagedSources).value.filterNot(_.toPath.startsWith(simulations))
      },
      Gatling / javaOptions += "-Dconfig.file=test/resources/application.conf",
      // No warm-up request: Gatling sends one to gatling.io at each start, over HTTPS, for which its Netty TLS library
      // is older than the app's Netty; its failure could stop the run before the first request
      Gatling / javaOptions += "-Dgatling.http.warmUpUrl=",
      // Forward -Dgatling.* overrides, the server image and -Dwlxjury.test.db-direct to Gatling JVM
      Gatling / javaOptions ++= sys.props.toSeq.collect {
        case (k, v) if k.startsWith("gatling.") || k == "wlxjury.test.mariadb-image" || k == "wlxjury.test.db-direct" =>
          s"-D$k=$v"
      },
      // gatling-sbt wires GatlingIt/enterprisePackage into the project's
      // packagedArtifacts (gated on `<config> / publishArtifact`), so `sbt dist`
      // pulls it in and fails with "Couldn't locate Gatling libraries in the
      // classpath" (GatlingIt has no gatling deps; they're `% Test`). We don't
      // publish Gatling bundles, so opt both configs out.
      Gatling / publishArtifact := false,
      GatlingIt / publishArtifact := false
    )
    .disablePlugins(PlayPekkoHttpServer)

name := "wlxjury"

organization := "org.intracer"
licenses := Seq("GPL-3.0-or-later" -> url("https://www.gnu.org/licenses/gpl-3.0.html"))
homepage := Some(url("https://github.com/UkrainianWiki/wlxjury"))

// Calendar version YY.MM (.N for an extra deploy in the same month); the snapshot carries the
// next release. Release steps: docs/workflow/practices.md §7.4.
version := "26.12.3-SNAPSHOT"

// The same identity is embedded in the app and placed at the ZIP root. The
// deployment tool compares readiness with this manifest before opening traffic.
// Rules live in project/BuildIdentity.scala, which the tests also compile.
lazy val deploymentManifest = taskKey[File]("Write the release identity and expected schema")
deploymentManifest := {
  import wlxjury.build.BuildIdentity
  val base = baseDirectory.value
  def git(args: String*) = scala.util.Try(scala.sys.process.Process("git" +: args, base).!!.trim).toOption
  val commit = git("rev-parse", "--short=12", "HEAD")
  // Untracked sources are compiled too (e.g. new Twirl templates), so `git diff` is not enough.
  val dirty = git(Seq("status", "--porcelain", "--untracked-files=all", "--") ++ BuildIdentity.SourcePaths: _*)
    .forall(BuildIdentity.isDirty)
  val id = BuildIdentity.buildId(version.value, commit, dirty, sys.props.get("wlxjury.buildId"))
    .fold(message => sys.error(message), identity)
  val latest =
    BuildIdentity.latestMigration((base / "conf" / "db" / "migration" / "default").listFiles().map(_.getName).toSeq)
  val out = (Compile / resourceManaged).value / "wlxjury-build.json"
  val content = BuildIdentity.manifest(id, version.value, latest)
  if (!out.exists || IO.read(out) != content) IO.write(out, content)
  out
}
Compile / resourceGenerators += Def.task { Seq(deploymentManifest.value) }.taskValue
Universal / mappings += deploymentManifest.value -> "wlxjury-build.json"
// The licence, the third-party notices and the full texts they refer to ship in the ZIP (and so in
// the Docker image, which takes the ZIP's files).
Universal / mappings ++= Seq(
  baseDirectory.value / "LICENSE" -> "LICENSE",
  baseDirectory.value / "NOTICE" -> "NOTICE"
) ++ (baseDirectory.value / "licenses").listFiles().toSeq.map(f => f -> s"licenses/${f.getName}")
// The support diagnostics CLI (docs/plans/2026-11-18-support-diagnostics.md §3.4, D-1b): the
// maintainer runs /opt/wlxjury/current/scripts/diagnostics/wlxjury-diag.py over ssh, with no
// install step, so each release brings the CLI that matches its API. Its tests stay in the checkout.
Universal / mappings += (baseDirectory.value / "scripts" / "diagnostics" / "wlxjury-diag.py") ->
  "scripts/diagnostics/wlxjury-diag.py"
// Server setup files come from wlxjury-infra, or are installed by hand from a reviewed checkout
// (docs/deployment.md, "The server");
// keep them out of releases, whose conf/ directory is also on the app's classpath.
Universal / mappings ~= (_.filterNot { case (_, path) =>
  // Mapping paths use the build machine's separator.
  Seq("conf/wlxjury/", "conf/apache/", "conf/systemd/").exists(path.replace('\\', '/').startsWith)
})
// Instrumented classes call the scoverage runtime and write measurement files: never package them.
// `sbt coverage ...` keeps coverage on for the rest of that sbt session; `coverageOff`, or a new
// session, recompiles without it.
// The production logback ships in the release: the systemd unit starts the app with
// -Dlogger.file=/opt/wlxjury/current/conf/logback-production.xml (logging plan 2026-10-30). Play
// exits, logging nothing, when that file can't be read; the unit falls back to the runtime copy
// only for releases that predate the file, during one release cycle.
Universal / mappings := {
  val packaged = (Universal / mappings).value
  if (coverageEnabled.value)
    throw new MessageOnlyException(
      "Coverage instrumentation is on: run `coverageOff`, or start a new sbt session, before packaging")
  if (!packaged.exists { case (_, path) => path.replace('\\', '/') == "conf/logback-production.xml" })
    throw new MessageOnlyException(
      "The release must contain conf/logback-production.xml (the systemd unit's -Dlogger.file)")
  if (!packaged.exists { case (_, path) => path.replace('\\', '/') == "scripts/diagnostics/wlxjury-diag.py" })
    throw new MessageOnlyException("The release must contain scripts/diagnostics/wlxjury-diag.py (operations §5.5)")
  packaged
}
Test / unmanagedSources += baseDirectory.value / "project" / "BuildIdentity.scala"

// The docker-compose image (`sbt Docker/publishLocal`, docker-compose.yml): the ZIP's files under
// /opt/docker on a Java 17 JRE, run as a non-root user. The base is pinned by digest, and that
// digest is itself at least 14 days old (dependencies practices §1.1, §2.3): Temurin 17.0.20.1
// (production's JRE) on Ubuntu 22.04, the build of 2026-10-17 (the tag is rebuilt for OS
// updates; this digest is the one docker-library/repo-info recorded then). 17.0.21 (2026-10-22)
// was 13 days old on 2026-11-04.
Docker / packageName := "wlxjury"
dockerBaseImage := "eclipse-temurin:17.0.20.1_1-jre-jammy@sha256:b3054a20e1a851574cdb1692dd0db5310c647e62214a2a7abecbec1b9e3ae8f1"
// The version tag, and `local`, the tag docker-compose.yml runs (it needn't change per release).
dockerAliases := Seq(dockerAlias.value, dockerAlias.value.withTag(Some("local")))
dockerExposedPorts := Seq(9000)
Docker / daemonUser := "wlxjury"
Docker / daemonUserUid := Some("10001")
// its own group, not root's (the plugin's default gid 0)
Docker / daemonGroup := "wlxjury"
Docker / daemonGroupGid := Some("10001")
// Writable by that user (the files under /opt/docker are read-only to it): the file log
// (logback.xml) and the thumbnail cache (wlxjury.thumbs.local-path).
dockerExposedVolumes := Seq("/opt/docker/logs", "/var/www/jury-images")
// The image's root directory is read-only to the app's user, so Play writes no RUNNING_PID.
dockerCmd := Seq("-Dpidfile.path=/dev/null")
// Three jar layers, bottom to top, so that a change rebuilds and moves only what changed: the
// third-party jars (stable, the bulk), scalawiki's (a snapshot, changes more often), then
// wlxjury's own jars and assets with bin/ and conf/ (bin/wlxjury lists the classpath).
Docker / dockerGroupLayers := {
  val lib = (Docker / defaultLinuxInstallLocation).value + "/lib/"

  {
    case (_, path) if path.startsWith(lib + "org.scalawiki.") => 2
    case (_, path) if path.startsWith(lib + "org.intracer.")  => 3
    case (_, path) if path.startsWith(lib)                    => 1
    case _                                                    => 3
  }
}

// Packaged assets get <md5>-<name> copies and <name>.md5 files, which routes.Assets.versioned
// puts in asset URLs, so a deploy changes the URL of every changed file. Only the packaged
// pipeline (stage, dist) runs it: `sbt run` and tests serve plain names.
pipelineStages := Seq(digest)

// No Scaladoc in the release: Play's dist mappings would run `Compile / doc` and add it as
// share/doc/api (42 MB that nothing on the server reads), and every stage or dist would wait
// for it. `sbt doc` still builds it locally.
PlayKeys.includeDocumentationInBinary := false

// The compiler is never older than the scala-library a dependency needs (Play 3.0.12 declares 2.13.18):
// 2.13's library is backward but not forward binary compatible, and sbt refuses an older compiler
// (SIP-51). 2.13.18 miscompiles a single Int literal passed to `Long*` (or another widening into
// numeric varargs) when a later parameter list's default argument is used, e.g. createContests(10)
// with `(implicit session: DBSession = AutoSession)`: the Seq holds a boxed Integer and unboxing throws
// ClassCastException at run time. So no such method takes a default after numeric varargs
// (dependencies practices §1.2b; the test helpers take db.scalikejdbc.SessionOrAuto instead).
scalaVersion := "2.13.18"

// Keep source decoding and forked JVM defaults deterministic across machines. Spelled as Play spells it in root's
// options (`-encoding utf8`): sbt-wartremover makes the options distinct, which would drop the second `-encoding`
// of two different spellings and leave its `utf8` an orphan, which Scaladoc (`sbt dist`) reads as a source file.
ThisBuild / scalacOptions += "-encoding"
ThisBuild / scalacOptions += "utf8"
ThisBuild / javacOptions += "-encoding"
ThisBuild / javacOptions += "UTF-8"
// Java 17 is the baseline (the user, 2026-11-04; production runs OpenJDK 17): class files and the
// JDK API are 17's whatever JDK builds, so a newer local JDK can't slip in a newer API.
ThisBuild / scalacOptions += "-release:17"
ThisBuild / javacOptions ++= Seq("--release", "17")
ThisBuild / javaOptions += "-Dfile.encoding=UTF-8"
Universal / javaOptions += "-Dfile.encoding=UTF-8"

val ScalikejdbcVersion = "4.3.5"
// Flyway runs from db.Migrations (no flyway-play): docs/plans/2026-11-03-flyway.md
val FlywayVersion = "13.12.0"
val MariadbClientVersion = "3.5.3"
val ScalikejdbcPlayVersion = "3.0.1-scalikejdbc-4.3"
val ScalawikiVersion = "0.7.0-SNAPSHOT"
// play-mailer 10 is the Play 3 line (org.playframework); 9.x was Play 2.9's (com.typesafe.play)
val PlayMailerVersion = "10.1.0"
// The version play-mailer brings, for core, which parses pasted addresses with it: update both together
val JakartaMailVersion = "1.6.7"
// The version scalikejdbc-play-dbapi-adapter brings, for services, which reads Play's DBApi: update both together
val PlayJdbcApiVersion = "3.0.3"
// the Play sbt plugin's version (project/plugins.sbt) sets Play's; keep this in step
val playVersion = "3.0.12"
// Login with Google and Wikimedia accounts (services.oauth): PKCE, state, nonce, the token exchange
// and, for Google, OpenID Connect discovery and ID token validation. No pac4j (S10 removed it).
val NimbusOAuthVersion = "11.38.2"
// Pekko and Pekko HTTP must match scalawiki's (project/Dependencies.scala, Library.Pekko: PekkoV,
// PekkoHttpV), which brings them too: update them there first, then here.
val PekkoVersion = "1.0.3"
val PekkoHttpVersion = "1.0.1"
val TestcontainersScalaVersion = "0.41.0"
// testcontainers-scala 0.41 brings testcontainers-java 1.19, which Docker Engine 29+
// rejects (it no longer serves the old default API version); 1.21.4 speaks 1.44.
val TestcontainersJavaVersion = "1.21.4"
val TapirVersion = "1.11.15"
val MunitVersion = "1.3.6"
val GatlingVersion = "3.8.4"

val ScalawikiPlayJson2 = Seq(
  ExclusionRule("com.typesafe.play", "play-json_2.13"),
  ExclusionRule("com.typesafe.play", "play-functional_2.13")
)
val ScalawikiCharts = Seq(
  ExclusionRule("de.sciss"), // scala-chart
  ExclusionRule("org.scala-lang.modules", "scala-swing_2.13"),
  ExclusionRule("org.jfree") // jfreechart, jcommon
)

// What core's classes are compiled against, which the root's use too.
lazy val coreLibraries: Seq[ModuleID] = Seq(
  "org.playframework" %% "play" % playVersion,
  "org.scalikejdbc" %% "scalikejdbc" % ScalikejdbcVersion,
  "org.scalikejdbc" %% "scalikejdbc-orm" % ScalikejdbcVersion,
  "org.flywaydb" % "flyway-core" % FlywayVersion,
  // scalawiki-core still declares play-json 2.9.4 under the old `com.typesafe.play` group, which
  // Coursier keeps beside Play's `org.playframework` 3.0.x: the same 306 classes twice, 2.9.4
  // first on the classpath. Every member wlxjury, Play, Tapir and scalawiki call exists in 3.0.x
  // (runtime jars investigation, decision 4). scalawiki-wlx brings scala-chart (with scala-swing,
  // jfreechart and jcommon) for its stat-bot reports, which wlxjury never runs (decision 2).
  // Both exclusions go once scalawiki moves to play-json 3 and splits its stat module out.
  "org.scalawiki" %% "scalawiki-core" % ScalawikiVersion excludeAll (ScalawikiPlayJson2: _*),
  "org.scalawiki" %% "scalawiki-wlx" % ScalawikiVersion excludeAll (ScalawikiPlayJson2 ++ ScalawikiCharts: _*)
)

// What services' classes are compiled against beside those, which the modules' above it and the root's use too.
lazy val servicesLibraries: Seq[ModuleID] = Seq(
  "org.apache.pekko" %% "pekko-stream" % PekkoVersion,
  "org.apache.pekko" %% "pekko-http" % PekkoHttpVersion,
  "com.nimbusds" % "oauth2-oidc-sdk" % NimbusOAuthVersion,
  // the readiness check's DBApi; the pool behind it is the root's
  "org.playframework" %% "play-jdbc-api" % PlayJdbcApiVersion,
  // CSV reading and writing (controllers.Csv, services.distribution.RoundListCsv): FastCSV 4.4.1 (MIT, no
  // dependencies; released 2026-11-08), the maintainer's choice of 2026-11-30 (#258): a single-pass reader with
  // explicit limits, an unclosed quote refused (allowUnclosedQuote(false)), and the exports' bytes unchanged.
  // scala-csv is no longer a direct dependency; scalawiki-wlx still brings it (2.0.0) for its own code.
  "de.siegmar" % "fastcsv" % "4.4.1"
)

// accounts-password's alone: the password hashes (services.PasswordHasher), bcrypt $2b$, the cost from bcrypt.cost
lazy val bcryptLibrary: ModuleID = "at.favre.lib" % "bcrypt" % "0.10.2"

// accounts-email's alone: the SMTP mailer; its client's binding is the root's (play-mailer-guice)
lazy val mailerLibrary: ModuleID = "org.playframework" %% "play-mailer" % PlayMailerVersion

// What api's classes are compiled against beside those: Tapir. The root lists it, and Sangria, for its tests.
lazy val apiLibraries: Seq[ModuleID] = Seq(
  "com.softwaremill.sttp.tapir" %% "tapir-core" % TapirVersion,
  // the REST API (api.ApiRouter) on Play's own server, through its filters; Play's Pekko
  // HTTP server stays out (the app runs on Netty)
  "com.softwaremill.sttp.tapir" %% "tapir-play-server" % TapirVersion excludeAll (
    ExclusionRule("org.playframework", "play-pekko-http-server_2.13")
  ),
  "com.softwaremill.sttp.tapir" %% "tapir-json-play" % TapirVersion,
  "com.softwaremill.sttp.tapir" %% "tapir-swagger-ui-bundle" % TapirVersion
)

// And graphql's.
lazy val graphqlLibraries: Seq[ModuleID] = Seq(
  // GraphQL (graphql.GraphQLController at POST /api/graphql, docs/plans/2026-11-24-graphql-sangria.md):
  // the core only, without sangria-derivation's macros; JSON through graphql.PlayJsonMarshalling,
  // not sangria-play-json, which brings the old com.typesafe.play play-json beside Play 3's
  "org.sangria-graphql" %% "sangria-core" % "4.1.0"
)

// And web's.
lazy val webLibraries: Seq[ModuleID] = Seq(
  // The webjars' files are served by controllers.WebJars from META-INF/resources/webjars, with
  // no locator: webjars-play (and its webjars-locator chain) isn't needed
  "org.webjars" % "jquery" % "3.7.1",
  // Bootstrap 5's bundle JS includes Popper; Tom Select's complete build includes its two deps
  "org.webjars" % "bootstrap" % "5.3.8" exclude ("org.webjars", "popper.js"),
  "org.webjars.npm" % "bootstrap-icons" % "1.13.1",
  // the same version as javascript-test/package.json's tom-select (the Jest tests'; JSON has no
  // comments) and the templates' webjars/tom-select/2.6.2 paths: change them together.
  // category-suggest.js reads Tom Select's internal refreshTimeout to cancel a refresh when a
  // field is left; a version without it degrades (a quick Tab may focus the field again), but no
  // value is lost
  "org.webjars.npm" % "tom-select" % "2.6.2" excludeAll (ExclusionRule("org.webjars.npm")),
  filters
)

// What the specs of every module are compiled against and run with.
lazy val testLibraries: Seq[ModuleID] = Seq(
  "org.scalikejdbc" %% "scalikejdbc-test" % ScalikejdbcVersion % Test,
  specs2 % Test,
  jdbc % Test,
  "com.dimafeng" %% "testcontainers-scala-mariadb" % TestcontainersScalaVersion % Test,
  "net.java.dev.jna" % "jna" % "5.19.1" % Test,
  "net.java.dev.jna" % "jna-platform" % "5.19.1" % Test,
  "org.apache.pekko" %% "pekko-stream-testkit" % PekkoVersion % Test,
  "org.scalameta" %% "munit" % MunitVersion % Test,
  // testkit.ClassRefs reads the compiled test classes for testkit.SerialGroupSpec (testing practices §2.7): the
  // version the test classpath already resolved (through jmh's bytecode generator), named so that it stays
  "org.ow2.asm" % "asm" % "9.7.1" % Test
)

libraryDependencies ++= coreLibraries ++ servicesLibraries ++ apiLibraries ++ graphqlLibraries ++ webLibraries ++
  testLibraries ++ Seq(
    "org.scalikejdbc" %% "scalikejdbc-config" % ScalikejdbcVersion,
    "org.scalikejdbc" %% "scalikejdbc-play-dbapi-adapter" % ScalikejdbcPlayVersion,
    "org.flywaydb" % "flyway-mysql" % FlywayVersion,
    "org.mariadb.jdbc" % "mariadb-java-client" % MariadbClientVersion,
    "org.playframework" %% "play-mailer-guice" % PlayMailerVersion,
    // ImageIO needs a WebP reader to resize Commons images for the thumbnail cache.
    "com.twelvemonkeys.imageio" % "imageio-webp" % "3.15.3",
    "uk.org.lidalia" % "sysout-over-slf4j" % "1.0.2",
    guice,
    filters,
    "io.gatling.highcharts" % "gatling-charts-highcharts" % GatlingVersion % Test,
    "io.gatling" % "gatling-test-framework" % GatlingVersion % Test
  )

// How the root and its modules resolve their libraries: a module's own classpath has none that the release leaves out.
lazy val sharedResolution: Seq[Setting[_]] = Seq(
  // Bintray (and with it JCenter) shut down in 2021; every dependency is on Maven Central.
  // scalawiki comes from ~/.ivy2/local (sbt's default, where scalawiki's publishLocal goes)
  // or ~/.m2: docs/plans/2026-11-03-ci-and-scalawiki-packages.md
  resolvers += Resolver.mavenLocal,
  libraryDependencySchemes += "org.scala-lang.modules" %% "scala-parser-combinators" % "always",
  // scalikejdbc-core's commons-dbcp2 (with commons-pool2) is ScalikeJDBC's default pool, which
  // nothing registers: the app uses Play's HikariCP pool (scalikejdbc.PlayDBApiAdapterModule,
  // ConnectionPoolConfigSpec) and the tests and tools a HikariCP pool too (db.scalikejdbc.
  // HikariTestPool). Only ConnectionPool.add/singleton with a URL and no factory, or
  // scalikejdbc-config's DBs.setup, would reach for it.
  excludeDependencies ++= Seq(
    ExclusionRule("org.apache.commons", "commons-dbcp2"),
    ExclusionRule("org.apache.commons", "commons-pool2")
  ),
  // commons-logging: jcl-over-slf4j (Play's) provides its API and shadows it on the classpath.
  // commons-dbcp2 brought it at run time; in Test play-test's htmlunit, commons-beanutils and
  // commons-validator (through fluentlenium) still do.
  excludeDependencies += ExclusionRule("commons-logging", "commons-logging"),
  // play-mailer 10's jakarta.mail brings com.sun.activation:jakarta.activation 1.2.1: the
  // javax.activation API (the same 31 classes) and the implementation MailcapCommandMap needs.
  // jaxb-api's javax.activation-api 1.2.0 (from scalawiki-core) would be a second copy of the API.
  excludeDependencies += ExclusionRule("javax.activation", "javax.activation-api"),
  // tyrex 1.0.1 (play-jdbc's POM declares it; no class of play-jdbc-api, play-jdbc or the
  // scalikejdbc adapter refers to it, and the app uses no JNDI). Its Exolab licence has a credit
  // clause that is not GPL-3.0 compatible (NOTICE), so it is not shipped.
  excludeDependencies += ExclusionRule("tyrex", "tyrex"),
  dependencyOverrides ++= Seq(
    "commons-io" % "commons-io" % "2.22.0",
    // 3.13.0 came with webjars-play's commons-text; without it scalawiki's 3.4 (2015) would win
    "org.apache.commons" % "commons-lang3" % "3.13.0"
  )
)
sharedResolution

lazy val testcontainersOverrides: Seq[ModuleID] =
  Seq("testcontainers", "jdbc", "database-commons", "mariadb", "mysql").map { module =>
    "org.testcontainers" % module % TestcontainersJavaVersion
  }
dependencyOverrides ++= testcontainersOverrides

// The root's runtime libraries that the harness needs in a module's own run.
lazy val testRuntimeLibraries: Seq[ModuleID] = Seq(
  "org.scalikejdbc" %% "scalikejdbc-config" % ScalikejdbcVersion % Test,
  "org.scalikejdbc" %% "scalikejdbc-play-dbapi-adapter" % ScalikejdbcPlayVersion % Test,
  "org.flywaydb" % "flyway-mysql" % FlywayVersion % Test,
  "org.mariadb.jdbc" % "mariadb-java-client" % MariadbClientVersion % Test,
  "org.playframework" %% "play-guice" % playVersion % Test,
  // the fake Wikimedia and the fake providers are Play servers
  "org.playframework" %% "play-netty-server" % playVersion % Test
)

// One run for the specs of the application and its modules, by the root: the forks' balance, the serial group and
// the durations cover them all; an aggregated test or testOnly would run a module's specs a second time. The modules
// are those the root depends on, as in testFolders below, so that a new one's specs run without being named here.
Test / definedTests ++=
  definedTests.all(ScopeFilter(inDependencies(ThisProject, includeRoot = false), inConfigurations(Test))).value.flatten
Test / test / aggregate := false
Test / testOnly / aggregate := false
Test / testQuick / aggregate := false

routesGenerator := InjectedRoutesGenerator

//doc in Compile <<= target.map(_ / "none")

Test / javaOptions += "-Dconfig.file=test/resources/application.conf"
Test / javaOptions += "-Djna.nosys=true"
// The source folders of the application and of every project it depends on, for the specs that read the
// sources (test/security/SourceScan.scala): a new module is scanned because the application depends on it.
Test / javaOptions += {
  val base = (LocalRootProject / baseDirectory).value
  // each existing one: a src/main/java or scala-2.13 beside the first would be listed too, and refused by
  // SourceScanSpec until the guards read it
  val folders = (Compile / unmanagedSourceDirectories)
    .all(ScopeFilter(inDependencies(ThisProject), inConfigurations(Compile))).value.flatten.filter(_.isDirectory)
  val roots = folders.map(f => IO.relativize(base, f).getOrElse(sys.error(s"$f is outside $base")).replace('\\', '/'))
  s"-Dwlxjury.source-roots=${roots.distinct.sorted.mkString(",")}"
}
// The same for the tests of the application and of every project it depends on: the folders with their sources
// (SourceScan), and with their compiled classes (test/testkit/ClassRefs.scala) where the sources are in a `test`
// folder, as the application's (flow's specs, in src/test/scala, run without the application's harness).
lazy val testDependencies = ScopeFilter(inDependencies(ThisProject), inConfigurations(Test))
lazy val testFolders = Def.setting {
  Def.setting(unmanagedSourceDirectories.value.filter(_.isDirectory) -> classDirectory.value)
    .all(testDependencies).value.filter(_._1.nonEmpty)
}
Test / javaOptions ++= {
  val base = (LocalRootProject / baseDirectory).value
  def paths(files: Seq[File]) =
    files.map(f => IO.relativize(base, f).getOrElse(sys.error(s"$f is outside $base")).replace('\\', '/'))
      .distinct.sorted.mkString(",")
  val folders = testFolders.value
  Seq(s"-Dwlxjury.test-roots=${paths(folders.flatMap(_._1))}",
    s"-Dwlxjury.test-classes=${paths(folders.collect { case (sources, classes) if sources.exists(_.getName == "test") => classes })}")
}
Test / fork := true
// A private member of a test source that nothing reads is an error, not a warning: a spec's own helpers are
// private (testing practices §1.4a, testkit.SpecMembersSpec), so scalac finds the dead ones. Test sources only:
// the app's compile and the Gatling simulations' (which inherits Test's options) keep theirs.
val testUnusedPrivates = Seq("-Wunused:privates", "-Wconf:cat=unused-privates:e")
Test / scalacOptions ++= testUnusedPrivates
Gatling / scalacOptions ~= (_.filterNot(testUnusedPrivates.contains))
// Forward -Dintegration, -Ddocker.tests, -Dgenerate.baseline, -Dimport.* (ImportScaleSpec),
// -Dwlxjury.test.mariadb-image (SharedTestDb.Image), -Dwlxjury.test.mariadb-args (db.scalikejdbc.MariaDbProfile)
// -Dwlxjury.test.db-direct (db.TestDbAddress), -Dwlxjury.test.pool-peak (db.scalikejdbc.PoolPeak) and
// -Dwlxjury.test.pool-size (SharedTestDb.sharedPoolSize) to the forked test JVM
Test / javaOptions ++= Seq("integration", "docker.tests", "generate.baseline", "import.scale", "import.latencyMs",
  "import.pageSize", "wlxjury.test.mariadb-image", "wlxjury.test.mariadb-args", "wlxjury.test.db-direct",
  "wlxjury.test.pool-peak", "wlxjury.test.pool-size").flatMap {
  key =>
    sys.props.get(key).map(v => s"-D$key=$v")
}

// The test forks (testing practices §8.5; docs/plans/2026-11-30-test-framework-evaluation.md §12): the
// specs run in N forked JVMs at once, each with its own MariaDB container (SharedTestDb), balanced by
// the specs' times in project/test-durations.tsv (`sbt testDurations` writes it after a full run; a spec
// not in it by name counts by its class name, else at the median).
// N is -Dwlxjury.test.forks=N, else one per 4 cores, at most 3, and in a run that agent-check admitted
// beside others no more than its --run-gb has room for; 5 in a run admitted alone with the room for them
// (--lock --exclusive --run-gb 10) on 12 or more cores (project/TestForks.scala). N=1 is the one JVM of
// before, in the same order. The groups are N, or in a memory-limited run (admitted beside others with
// room for fewer forks than the cores give) 2N, each JVM running half as many specs and peaking lower, N
// then being the forks its slot has room for so (recycled forks: the default 5 GB slot 2, --run-gb 6 3);
// -Dwlxjury.test.recycle=on|off decides instead. Read when the build loads: give them to sbt's command
// line.
lazy val testForks: wlxjury.build.TestForks.Plan =
  wlxjury.build.TestForks.plan(
    sys.props.get(wlxjury.build.TestForks.Property),
    sys.props.get(wlxjury.build.TestForks.RecycleProperty),
    java.lang.Runtime.getRuntime.availableProcessors,
    sys.env.get(wlxjury.build.TestForks.AdmittedGbVariable),
    sys.env.get(wlxjury.build.TestForks.AdmittedAloneVariable)
  ).fold(message => throw new MessageOnlyException(message), identity)
lazy val testForkCount: Int = testForks.forks

// The specs in flight in each fork (testing practices §8.5; the explicit-sessions plan's parallel-specs,
// specs-first): -Dwlxjury.test.specs-in-flight=N on sbt's command line, read when the build loads; unset,
// 4 in a local run of 3 forks or more that isn't recycled, else 1 (TestForks.defaultSpecsInFlight; decided
// 2026-12-24, flight-default: CI, where CI is set, and the memory-limited runs one spec at a time); =1
// runs each fork's specs one after another. At most the cores' number: sbt's forked
// runner runs a JVM's specs on as many threads (project/TestForks.scala, specsInFlightOn). The forks get
// it as the same property: testkit.SpecGate holds them to it and the serial group alone, and the shared
// pool is specs2's threads plus 4, at least 8 (SharedTestDb.poolSize); specs2's own pool is 2N, at least 4, also at 1
// (TestForks.specs2Threads).
lazy val testSpecsInFlightSet: Option[String] =
  sys.props.get(wlxjury.build.TestForks.SpecsInFlightProperty).filter(_.trim.nonEmpty)
lazy val testSpecsInFlightAsked: Int =
  wlxjury.build.TestForks.specsInFlight(
    testSpecsInFlightSet,
    wlxjury.build.TestForks.defaultSpecsInFlight(testForks,
      sys.env.get(wlxjury.build.TestForks.CiVariable))
  ).fold(message => throw new MessageOnlyException(message), identity)
lazy val testSpecsInFlight: Int =
  wlxjury.build.TestForks.specsInFlightOn(testSpecsInFlightAsked, java.lang.Runtime.getRuntime.availableProcessors)

// The specs run through the frameworks of testkit.GatedFramework: specs2's and munit's own, each spec in a
// slot of its fork's specs in flight and the serial group alone (testkit.SpecGate, testing practices §2.7).
// Play's sbt plugin gives specs2 `sequential true`, which ran every spec's examples one after another; it is
// dropped (play-sequential, decided 2026-12-22), and each spec says `sequential` itself or why its examples
// may run at once (testkit.ExamplesAtOnceSpec). specs2's arguments go to the gated framework, without it.
// The two take specs2's and munit's places in sbt's list, which keeps its order (sbt gives a class to the
// first framework in the list whose fingerprint matches it); sbt's other frameworks stay as they were.
Test / testFrameworks := (Test / testFrameworks).value.map {
  case TestFrameworks.Specs2 => new TestFramework(wlxjury.build.TestForks.GatedSpecs2Framework)
  case TestFrameworks.MUnit  => new TestFramework(wlxjury.build.TestForks.GatedMunitFramework)
  case other                 => other
}
def withSpecs2Threads(args: Seq[String], inFlight: Int): Seq[String] =
  args.takeWhile(_ != "specs2ThreadsNb") ++
    Seq("specs2ThreadsNb", wlxjury.build.TestForks.specs2Threads(inFlight).toString)
Test / testOptions := {
  val gated = new TestFramework(wlxjury.build.TestForks.GatedSpecs2Framework)
  (Test / testOptions).value.map {
    case Tests.Argument(Some(TestFrameworks.Specs2), args) =>
      Tests.Argument(gated, withSpecs2Threads(wlxjury.build.TestForks.withoutSequential(args), testSpecsInFlight): _*)
    case other => other
  }
}

// Writes project/test-durations.tsv from the JUnit reports of the last run (target/test-reports): run it
// after a full `sbt test`, so that every spec is there. The file is committed.
lazy val testDurations = taskKey[File]("Write project/test-durations.tsv from target/test-reports")
testDurations := {
  val reports = (target.value / "test-reports" * "TEST-*.xml").get
  if (reports.isEmpty) throw new MessageOnlyException("No target/test-reports/TEST-*.xml: run `sbt test` first")
  val durations = reports.flatMap { file =>
    val source = scala.io.Source.fromFile(file, "UTF-8")
    try wlxjury.build.TestForks.reportDuration(source.take(4096).mkString)
    finally source.close()
  }.groupBy(_._1).map { case (spec, times) => spec -> times.map(_._2).sum }
  val out = baseDirectory.value / wlxjury.build.TestForks.DurationsFile
  IO.write(out, wlxjury.build.TestForks.render(durations))
  streams.value.log.info(s"${durations.size} specs written to ${wlxjury.build.TestForks.DurationsFile}")
  out
}

// sbt's JVM gives back the heap the compile left committed (project/SbtHeap.scala) before the forks
// start: about 2 GB after a cold compile, held through the whole run otherwise (plan §12, "sbt's heap
// after the compile"). After Test/compile and before testGrouping, so before test, testOnly and testQuick.
lazy val trimSbtHeap = taskKey[Unit]("Give back the heap a compile left committed in sbt's JVM")
Test / trimSbtHeap := {
  (Test / compile).value
  streams.value.log.info(wlxjury.build.SbtHeap.trim().describe)
}

// The serial group (testing practices §2.7): the specs that must run alone in their fork, which extend
// testkit.SerialGroup, found in the test compile's analysis as sbt finds the specs themselves (by their parents).
// testkit.SerialGroupSpec keeps the marker in step with what each spec's code reaches.
lazy val serialSpecs = taskKey[Set[String]]("The specs of the serial group: those that extend testkit.SerialGroup")
Test / serialSpecs := {
  val marker = wlxjury.build.TestForks.SerialMarker
  val analyses = compile.all(testDependencies).value
  val topLevel = analyses.flatMap(Tests.allDefs(_)).filter {
    case c: xsbti.api.ClassLike => c.topLevel
    case _                      => false
  }
  xsbt.api.Discovery(Set(marker), Set.empty)(topLevel).collect {
    case (definition, found) if found.baseClasses(marker) => definition.name
  }.toSet
}

// QueryPlanSpec in a forked JVM of its own: it starts its own MariaDB (production-like, datadir on
// disk, auto-recalc off, ~1M seeded votes), makes it the JVM's default pool and throws it away with
// the JVM (docs/plans/2026-11-13-query-plan-checks.md, decision 4); the property tells it the JVM is
// its own (elsewhere it skips). It runs alone: with one fork after the others (testGrouping's order),
// with N it counts as N forks, so no other fork runs beside it. Only with -Dwlxjury.query-plans=true
// (CI: master pushes, the weekly and manual runs, release PRs, PRs labelled query-plans and PRs that
// change its paths; the maintainer, 2026-12-02 and 2026-12-23): about a minute and a second
// container on disk that every other run leaves out (testing practices §4.5).
Test / testGrouping := {
  (Test / trimSbtHeap).value
  val serial = (Test / serialSpecs).value
  val (plans, defined) = (Test / definedTests).value.partition(_.name == "plans.QueryPlanSpec")
  // Each fork runs its specs of the serial group first, one after another, then its others (testing practices
  // §2.7): the serial ones then run alone in the fork once the others run at once (the explicit-sessions plan's
  // parallel-specs). Until then every spec runs alone, and the order is all this changes.
  val order = wlxjury.build.TestForks.serialFirst(defined.map(_.name), serial).zipWithIndex.toMap
  val others = defined.sortBy(t => order(t.name))
  // all the defined specs, before testOnly's filter: a renamed or moved spec fails the build
  // instead of landing in the default group, where it would skip
  require(plans.nonEmpty, "QueryPlanSpec not found: update the query-plans group (build.sbt)")
  // The test JVMs' memory (plan §12, "Memory of the forks and their containers"): the serial collector,
  // whose own native memory is about 2 MB against G1's 87 MB at the same heap (its pauses: about 5 s of
  // a fork's 360 s, the suite as fast); and at most two glibc malloc arenas, where the default (8 per
  // core) kept about 430 MB more resident than the JVM accounts for by the end of a one-fork full run.
  // Together about 0.5 GB less in one fork. And the heap (TestForks.ForkHeapMb), before Test /
  // javaOptions, so a -Xmx set there comes later and wins (plan §12, "The test forks' heap"). Here, not
  // in Test / javaOptions and envVars, which the Gatling configuration inherits: the benchmarks keep
  // their own JVM settings (performance §1).
  // The specs in flight (testSpecsInFlight), passed only when more than one: a fork without the property runs one.
  val inFlight =
    if (testSpecsInFlight > 1) Seq(s"-D${wlxjury.build.TestForks.SpecsInFlightProperty}=$testSpecsInFlight") else Nil
  val options = {
    val test = (Test / forkOptions).value
    test.withRunJVMOptions(wlxjury.build.TestForks.forkJvmOptions(test.runJVMOptions) ++ inFlight)
      .withEnvVars(test.envVars + ("MALLOC_ARENA_MAX" -> "2"))
  }
  val ownJvm = options.withRunJVMOptions(options.runJVMOptions :+ "-Dwlxjury.query-plans.own-jvm=true")
  val withPlans = sys.props.get("wlxjury.query-plans").contains("true")
  val log = streams.value.log
  // the specs' order inside each group: -Dwlxjury.test.order=reverse|shuffle:<seed> (testing practices §8.5),
  // the serial group's and the others' each, the serial specs still first
  val orderSetting = sys.props.get(wlxjury.build.TestForks.OrderProperty)
  def ordered(tests: Seq[TestDefinition]): Seq[TestDefinition] =
    wlxjury.build.TestForks.inForkOrder(tests, (t: TestDefinition) => t.name, serial, orderSetting)
      .fold(message => throw new MessageOnlyException(message), identity)
  orderSetting.filter(_.trim.nonEmpty).foreach(o => log.info(s"Specs ordered in each fork: $o"))
  if (!withPlans)
    log.info("QueryPlanSpec left out: -Dwlxjury.query-plans=true runs it (testing practices §4.5)")
  log.info(s"Serial group: ${others.count(t => serial(t.name))} of the ${others.size} specs, each run first in its " +
    "fork (testkit.SerialGroup, testing practices §2.7)")
  if (testSpecsInFlightAsked > testSpecsInFlight)
    log.warn(s"-D${wlxjury.build.TestForks.SpecsInFlightProperty}=$testSpecsInFlightAsked: $testSpecsInFlight in " +
      "flight, the cores' number (sbt's forked runner runs a JVM's specs on as many threads)")
  if (testSpecsInFlight > 1)
    log.info(
      s"Specs in flight: $testSpecsInFlight in each fork (-D${wlxjury.build.TestForks.SpecsInFlightProperty}" +
        (if (testSpecsInFlightSet.isEmpty)
           ", unset: the default of a local run of 3 forks or more; =1 for one at a time"
         else "") +
        "), the serial group alone (testkit.SpecGate); specs2's pool " +
        wlxjury.build.TestForks.specs2Threads(testSpecsInFlight) + " threads (testing practices §8.5)")
  val forks =
    if (testForks.groups == 1) Seq(new Tests.Group("<default>", ordered(others), Tests.SubProcess(options)))
    else {
      val file = baseDirectory.value / wlxjury.build.TestForks.DurationsFile
      val durations = wlxjury.build.TestForks.parseDurations(if (file.exists) IO.readLines(file) else Nil)
        .fold(message => throw new MessageOnlyException(message), identity)
      wlxjury.build.TestForks.staleWarning((Test / definedTests).value.map(_.name), durations).foreach(log.warn(_))
      // with specs in flight, the serial specs spread over the forks by their own time and the others counted at
      // their time over the specs in flight (TestForks.balance; balance-serial, decided 2026-12-24)
      val groups = wlxjury.build.TestForks.balance(others.map(_.name), durations, testForks.groups, serial,
        testSpecsInFlight)
      val expected = wlxjury.build.TestForks.groupSeconds(groups, durations, serial, testSpecsInFlight)
        .map(s => math.round(s)).mkString(" s, ")
      val recycled =
        if (testForks.recycled)
          s", recycled: ${testForks.forks} at a time (-D${wlxjury.build.TestForks.RecycleProperty})"
        else ""
      log.info(
        s"Test forks: ${groups.size} groups (-D${wlxjury.build.TestForks.Property})$recycled of all ${others.size} specs, " +
          s"before testOnly's filter, expected $expected s by ${wlxjury.build.TestForks.DurationsFile}; " +
          "testOnly starts only the forks whose group holds a spec it selects")
      groups.zipWithIndex.map { case (names, i) =>
        val members = names.toSet
        new Tests.Group(s"fork-${i + 1}", ordered(others.filter(t => members(t.name))),
          Tests.SubProcess(options.withRunJVMOptions(options.runJVMOptions :+ s"-Dwlxjury.test.fork=${i + 1}")))
      }
    }
  forks ++ plans.filter(_ => withPlans).map { spec =>
    new Tests.Group("query-plans", Seq(spec), Tests.SubProcess(ownJvm), Seq(Tags.ForkedTestGroup -> testForkCount))
  }
}
// With one fork, the groups run one at a time in testGrouping's order (QueryPlanSpec last). With N,
// in parallel and in no set order, up to N at once by sbt's limit on forked test groups below, also
// when there are more groups than forks (recycled forks). Each forked JVM runs its specs one after
// another, unless -Dwlxjury.test.specs-in-flight asks for more (testSpecsInFlight): sbt runs a forked
// JVM's specs at once only with both Test / parallelExecution and Test / testForkedParallel on (the
// parallel spike, the test-cost plan's §12), so the setting turns both on, also at one fork, and the
// forks' testkit.SpecGate bounds them. sbt's limit on forked test groups keeps the groups as they are.
Test / parallelExecution := testForkCount > 1 || testSpecsInFlight > 1
Test / testForkedParallel := testSpecsInFlight > 1
// sbt's own default rules (Defaults.defaultRestrictions), with N forked test groups at once instead of 1
Global / concurrentRestrictions := {
  if (testForkCount == 1) (Global / concurrentRestrictions).value
  else Seq(
    Tags.limitAll(math.max(java.lang.Runtime.getRuntime.availableProcessors, 1)),
    Tags.limit(Tags.ForkedTestGroup, testForkCount),
    Tags.exclusiveGroup(Tags.Clean)
  )
}

// All Gatling simulations in a fixed order: rounds are created and their images
// distributed before voting starts, so RoundDistribution runs first. Each simulation
// forks its own JVM and restores the fixture DB, so the order doesn't change results.
addCommandAlias(
  "gatlingAll",
  ";Gatling/testOnly gatling.simulations.RoundDistributionSimulation" +
    ";Gatling/testOnly gatling.simulations.ConcurrentRoundCreationSimulation" +
    ";Gatling/testOnly gatling.simulations.VotingSimulation" +
    ";Gatling/testOnly gatling.simulations.JurorGallerySimulation" +
    ";Gatling/testOnly gatling.simulations.GalleryChunkSimulation" +
    ";Gatling/testOnly gatling.simulations.RegionFilterSimulation" +
    ";Gatling/testOnly gatling.simulations.RoundManagementSimulation" +
    ";Gatling/testOnly gatling.simulations.AggregatedRatingsSimulation"
)

// scalafmt: `Test`'s sources leave out the simulations (above), so the Gatling configuration gets
// the plugin's settings of its own, which `scalafmtAll` and `scalafmtCheckAll` then include. `fmt`
// formats the build files and every source, `fmtCheck` checks them, the build files first (a failed
// check stops the alias) (docs/plans/2026-12-17-scalafmt-check.md §7.1; workflow practices §5.5).
org.scalafmt.sbt.ScalafmtPlugin.scalafmtConfigSettings(Gatling)
addCommandAlias("fmt", "; scalafmtSbt; scalafmtAll")
addCommandAlias("fmtCheck", "; scalafmtSbtCheck; scalafmtCheckAll")
