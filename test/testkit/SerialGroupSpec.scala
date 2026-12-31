package testkit

import db.scalikejdbc.PoolTxRunner
import org.specs2.mutable.Specification
import testkit.ClassRefs.{Call, ClassInfo, FieldUse, Make, Method, MethodInfo, Reached, Ref, Text, TypeUse}

import java.nio.file.Paths
import scala.collection.concurrent.TrieMap

/** The serial group in step with the code (testing practices §2.7): a spec whose code reaches a facility only a
  * serial spec may use extends [[SerialGroup]], and a spec that extends it reaches one, or is listed in
  * [[SerialGroupSpec.Unseen]] with what the scan can't see; a spec outside it whose facilities no other spec sees is
  * listed in [[SerialGroupSpec.Beside]] with those facilities and why. Read from the compiled test classes' bytecode
  * ([[ClassRefs]]), never from the sources: from each spec's own code (its class, its nested and anonymous classes,
  * its companion and the test classes it extends) through the calls into the other test classes, as far as the
  * shared bases and fixtures ([[SerialGroupSpec.Shared]]), whose use of the facilities is the cleanup between
  * examples and the shared app's, not the spec's.
  */
class SerialGroupSpec extends Specification {
  sequential

  import SerialGroupSpec._

  private lazy val testClasses = ClassRefs.testClasses()
  private lazy val scan = new Scan(testClasses)
  private lazy val specs = scan.specs

  private def show(hits: Map[String, Seq[String]]): Seq[String] =
    hits.toSeq.sortBy(_._1).map { case (spec, why) => s"$spec: ${why.mkString("; ")}" }

  "the serial group" should {

    "hold every spec that reaches a facility only a serial spec may use, but those listed beside it" in {
      val unmarked = specs.filterNot(scan.marked).map(s => s -> unlisted(s, scan.facilities(s), OwnRowThreads))
        .filter(_._2.nonEmpty).toMap
      show(unmarked.map { case (s, f) => s -> f.toSeq.map { case (label, path) => s"$label ($path)" } }) must beEmpty
    }

    "hold no spec that reaches none, but those listed with what the scan can't see" in {
      val idle = specs.filter(scan.marked).filter(scan.facilities(_).isEmpty).filterNot(s => Unseen.contains(s))
      idle.sorted must beEmpty
    }

    "not list a spec the scan sees, or one that is not marked" in {
      val stale = Unseen.keys.toSeq.filter { s =>
        !specs.contains(s) || !scan.marked(s) || scan.facilities(s).nonEmpty
      }
      stale.sorted must beEmpty
    }

    "list beside it only specs outside it that reach a facility, each a facility the scan finds in it" in {
      val stale = Beside.toSeq.filter { case (s, (allowed, _)) =>
        !specs.contains(s) || scan.marked(s) || allowed.isEmpty || !allowed.subsetOf(scan.facilities(s).keySet)
      }.map(_._1)
      stale.sorted must beEmpty
    }

    "list with threads on its own rows only specs outside it whose threads the scan finds, each with its reason" in {
      val stale = OwnRowThreads.toSeq.filter { case (s, why) =>
        !specs.contains(s) || scan.marked(s) || why.trim.isEmpty ||
          (scan.facilities(s).keySet & Facility.OwnThreads).isEmpty
      }.map(_._1)
      stale.sorted must beEmpty
    }

    "let a listed spec's threads beside it, and only its threads: a probe each way" in {
      def left(probe: Class[_], listed: Boolean) = {
        val name = probe.getName
        val allowed = if (listed) Map(name -> "its threads touch only its example's rows") else Map.empty[String, String]
        unlisted(name, scan.facilitiesFrom(name.replace('.', '/')), allowed).keySet
      }
      (left(classOf[SerialGroupProbes.ThreadsOnSharedBase], listed = true) must beEmpty) and
        (left(classOf[SerialGroupProbes.ThreadsOnSharedBase], listed = false) === Set(Facility.Threads.label)) and
        (left(classOf[SerialGroupProbes.AnotherRequestOnDatabase], listed = true) must beEmpty) and
        (left(classOf[SerialGroupProbes.AnotherRequestOnDatabase], listed = false) ===
          Set(Facility.AnotherThread.label)) and
        // listed, its other facilities still put it in the group
        (left(classOf[SerialGroupProbes.ThreadsAndCleanup], listed = true) === Set(Facility.Truncates.label)) and
        (left(classOf[SerialGroupProbes.ThreadsAndCleanup], listed = false) ===
          Set(Facility.Threads.label, Facility.Truncates.label))
    }

    "let a listed spec's app of its own on the shared database beside it, and no other app: a probe each way" in {
      def left(probe: Class[_], listed: Boolean) = {
        val name = probe.getName
        val beside =
          if (listed) Map(name -> ((Set(Facility.SharedDbOwnApp.label), "its app keeps logback and the pool")))
          else Map.empty[String, (Set[String], String)]
        unlisted(name, scan.facilitiesFrom(name.replace('.', '/')), Map.empty, beside).keySet
      }
      (left(classOf[SerialGroupProbes.AppOfItsOwnConfig], listed = true) must beEmpty) and
        (left(classOf[SerialGroupProbes.AppOfItsOwnConfig], listed = false) === Set(Facility.SharedDbOwnApp.label)) and
        (left(classOf[SerialGroupProbes.AppWithOverrides], listed = true) must beEmpty) and
        (left(classOf[SerialGroupProbes.AppWithOverrides], listed = false) === Set(Facility.SharedDbOwnApp.label)) and
        // Play's own builder resets logback at its start: listed, it is still in the group
        (left(classOf[SerialGroupProbes.PlaysBuilder], listed = true) === Set(Facility.OwnApp.label)) and
        (left(classOf[SerialGroupProbes.ServedApp], listed = true) === Set(Facility.OwnApp.label))
    }

    "let a listed spec's scheduler beside it only when every scheduler it makes names its contests: a probe each way" in {
      def found(probe: Class[_]) = scan.facilitiesFrom(probe.getName.replace('.', '/'))
      def left(probe: Class[_]) = {
        val name = probe.getName
        val beside = Map(name -> ((Set(Facility.Scheduler.label), "its scheduler claims only its contests' jobs")))
        unlisted(name, found(probe), Map.empty, beside).keySet
      }
      (left(classOf[SerialGroupProbes.StartsScopedScheduler]) must beEmpty) and
        (left(classOf[SerialGroupProbes.StartsUnscopedScheduler]) === Set(Facility.UnscopedScheduler.label)) and
        // made and never started: it reads no job
        (found(classOf[SerialGroupProbes.MakesUnscopedScheduler]) must beEmpty)
    }

    "give each marked spec its reason in one line, a string literal" in {
      val bad = specs.filter(scan.marked).flatMap(s => scan.reasonProblem(s).map(p => s"$s: $p"))
      bad.sorted must beEmpty
    }

    "find no cleanup reason of its own in a shared base, which the scan doesn't follow" in {
      // a `cleanTablesReason` there would make each spec on the base clean before every example, unseen
      def ownReason(owner: String) = testClasses.get(owner)
        .flatMap(_.method("cleanTablesReason", "()Ljava/lang/String;")).filterNot(_.isAbstract)
      (Shared.toSeq.sorted.filter(ownReason(_).nonEmpty) must beEmpty) and
        (ownReason("db/scalikejdbc/FindAllFreshTableSpec") must beSome)
    }

    "find the facilities in the real specs and fixtures (it is not vacuous)" in {
      val labels = specs.flatMap(scan.facilities(_).keys).toSet
      (specs.size must beGreaterThan(400)) and
        (specs.count(scan.marked) must beGreaterThan(100)) and
        (labels must containAllOf(Facility.all.map(_.label))) and
        (scan.facilities("db.scalikejdbc.locking.VotePauseLockSpec").keySet must contain(Facility.LockWait.label)) and
        (scan.facilities("api.ApiTokenUnknownScopeSpec").keySet must contain(Facility.Ddl.label)) and
        // the write check's own spec; a ReadOnlyFixtureSpec's check is its base's (Shared)
        (scan.facilities("testkit.WriteCheckSpec").keySet must contain(Facility.RootState.label)) and
        (scan.facilities("controllers.gallery.NavbarMenusReadSpec") must beEmpty) and
        // through an object of its file: SharedTestDbAccess's cleanup
        (scan.facilities("controllers.account.members.AccountReviewFixesSpec").keySet must
          contain(Facility.Truncates.label)) and
        (scan.facilities("services.distribution.RoundImageCheckSpec").keySet must contain(Facility.RootJob.label)) and
        (scan.facilities("db.scalikejdbc.FindAllFreshTableSpec").keySet must
          contain(Facility.CleansEachExample.label)) and
        (scan.facilities("db.scalikejdbc.FindAllFreshTableSpec").keySet must contain(Facility.WholeTable.label)) and
        (scan.facilities("controllers.account.signin.SessionUpgradeWindowSpec").keySet must contain(
          Facility.EveryThreadLog.label)) and
        (scan.facilities("controllers.round.list.RoundsRowSpec").keySet must contain(
          Facility.ScalikeSettings.label)) and
        (scan.facilities("testkit.LogCaptureSpec").keySet must contain(Facility.ResetsLogging.label)) and
        (scan.facilities("controllers.round.source.RoundListCsvOwnAppSpec").keySet must contain(
          Facility.ParserPermits.label)) and
        // its control builds in Play's own environment; its other examples' apps are on SharedDbApp
        (scan.facilities("db.scalikejdbc.platform.SharedDbAppSpec").keySet must
          contain(Facility.OwnApp.label, Facility.SharedDbOwnApp.label)) and
        // the scoped captures are not a hit: a spec on them alone is not in the group
        (scan.facilities("SupportErrorLogLinesSpec") must beEmpty) and
        (scan.facilities("controllers.round.header.RoundHeaderDbSpec") must beEmpty)
    }

    "read the reason only from a one-line string literal" in {
      def problem(probe: Class[_]) = scan.reasonProblem(probe.getName)
      (problem(classOf[SerialGroupProbes.Reasoned]) must beNone) and
        (problem(classOf[SerialGroupProbes.ReasonComputed]) must beSome(startWith("a serialReason that is not"))) and
        (problem(classOf[SerialGroupProbes.ReasonOnTwoLines]) must beSome("a serialReason of more than one line")) and
        (problem(classOf[SerialGroupProbes.ReasonEmpty]) must beSome("an empty serialReason"))
    }

    "flag the probes' facilities through helpers, lambdas, objects and classes they make" in {
      def found(probe: Class[_]) = scan.facilitiesFrom(probe.getName.replace('.', '/')).keySet
      (found(classOf[SerialGroupProbes.OpensConnection]) must_== Set(Facility.OwnConnection.label)) and
        (found(classOf[SerialGroupProbes.TruncatesInHelper]) must_== Set(Facility.Truncates.label)) and
        (found(classOf[SerialGroupProbes.SwapsPoolInLambda]) must_== Set(Facility.SwapsPool.label)) and
        (found(classOf[SerialGroupProbes.MakesThreadClass]) must_== Set(Facility.Threads.label)) and
        (found(classOf[SerialGroupProbes.ThreadsWithoutDatabase]) must beEmpty) and
        (found(classOf[SerialGroupProbes.ThreadsOnSharedBase]) must_== Set(Facility.Threads.label)) and
        (found(classOf[SerialGroupProbes.ThreadsThroughSharedFixture]) must_== Set(Facility.Threads.label)) and
        (found(classOf[SerialGroupProbes.ThreadsThroughAppCode]) must_== Set(Facility.Threads.label)) and
        (found(classOf[SerialGroupProbes.RunsDdl]) must_== Set(Facility.Ddl.label)) and
        (found(classOf[SerialGroupProbes.AppOfItsOwnConfig]) must_== Set(Facility.SharedDbOwnApp.label)) and
        (found(classOf[SerialGroupProbes.AppWithOverrides]) must_== Set(Facility.SharedDbOwnApp.label)) and
        (found(classOf[SerialGroupProbes.PlaysBuilder]) must_== Set(Facility.OwnApp.label)) and
        (found(classOf[SerialGroupProbes.ServedApp]) must_== Set(Facility.OwnApp.label)) and
        (found(classOf[SerialGroupProbes.StartsPlay]) must_== Set(Facility.OwnApp.label)) and
        (found(classOf[SerialGroupProbes.LoadsApp]) must_== Set(Facility.OwnApp.label)) and
        (found(classOf[SerialGroupProbes.StopsDefaultApp]) must_== Set(Facility.OwnApp.label)) and
        (found(classOf[SerialGroupProbes.WithApp]) must_== Set(Facility.OwnApp.label)) and
        (found(classOf[SerialGroupProbes.SharedApp]) must beEmpty) and
        (found(classOf[SerialGroupProbes.SaysDropInText]) must beEmpty) and
        (found(classOf[SerialGroupProbes.ParsesDdl]) must beEmpty) and
        // a munit suite's own reason (no munit suite of the group has one now), and the mixin's forwarder to the
        // trait's default, which is none
        (found(classOf[SerialGroupProbes.MunitCleansEachTest]) must_== Set(Facility.CleansEachExample.label)) and
        (found(classOf[SerialGroupProbes.MunitWithoutReason]) must beEmpty) and
        // the capture by values, read only by the example's own values, is not every thread's
        (found(classOf[SerialGroupProbes.NamesOwnValues]) must beEmpty) and
        (found(classOf[SerialGroupProbes.ReadsEveryThread]) must_== Set(Facility.EveryThreadLog.label)) and
        (found(classOf[SerialGroupProbes.ReadsWholeTable]) must_== Set(Facility.WholeTable.label)) and
        (found(classOf[SerialGroupProbes.ReadsListOfWholeTable]) must_== Set(Facility.WholeTable.label)) and
        (found(classOf[SerialGroupProbes.ReadsPageOfWholeTable]) must_== Set(Facility.WholeTable.label)) and
        (found(classOf[SerialGroupProbes.ReadsOwnRows]) must beEmpty)
    }
  }
}

object SerialGroupSpec {

  /** The specs in the serial group for what the scan doesn't see, each with what that is. */
  private val Unseen: Map[String, String] = Map(
    "db.scalikejdbc.round.files.RoundImageCountsDbSpec" ->
      ("checks that writes invalidate RoundImageCounts, the JVM's cache, which every other example's start empties " +
        "(SharedTestDb.resetCaches): beside one, a missed invalidation could pass"),
    "services.imports.RegionCountInvalidationSpec" ->
      ("counts RegionCountCache.loads, the JVM's, and empties the cache: another spec's loads, cache resets and " +
        "monument id changes would be its"),
    "db.scalikejdbc.image.RegionCountCacheSpec" ->
      ("counts the loads of RegionCountCache, the JVM's, empties it and sets its clock: every other example's start " +
        "empties it too (SharedTestDb.resetCaches), and the clock would be the other specs'"),
    "testkit.ExamplesAtOnceRunSpec" ->
      ("its two examples meet at a barrier: they need two of specs2's threads at once, which other specs' examples in " +
        "flight could hold past its 10 s wait"),
    "db.scalikejdbc.round.files.RoundImageCountsSpec" ->
      ("counts the loads of RoundImageCounts, the JVM's, and empties it: every other example's start empties it too " +
        "(SharedTestDb.resetCaches)")
  )

  /** The specs outside the group though the scan finds facilities in them: each with those facilities, the only
    * ones it may reach (another one, and the guard puts it back in the group), and why no other spec sees them.
    */
  private val Beside: Map[String, (Set[String], String)] = Map(
    "db.migrations.FlywayUpgradeSpec" -> (
      Set(Facility.OwnConnection.label, Facility.Ddl.label, Facility.OwnServer.label),
      "its DDL, root connections and dumps are on databases of its own (fw_*) on the fork's server, which no other " +
        "spec reads (the specs that read the server's state are in the group); it neither swaps the default pool nor " +
        "starts a Play app (Migrations.onStart only). Its databases hold tables named as the app's, which the tests' " +
        "account can't see (its grants) and a column read as root would without nullDatabaseMeansCurrent=true in the " +
        "URL (SharedTestDb, CurrentDatabaseColumnsSpec)"
    ),
    "services.images.LocalImageCacheWidthsSpec" -> (
      Set(Facility.Threads.label),
      "its futures (a file's widths asked at once) wait on its own services, temp folders and loopback server; the " +
        "scan finds the database in its services' code, which reads it only in a download run (contestDownload, " +
        "roundDownload: it starts none) and in the start's cleanup of a cache that holds files of unused sizes " +
        "(deletedFiles: each example's cache is a new, empty folder), and it gives them no file check"
    ),
    "db.migrations.VoteGalleryIndexSpec" -> (
      Set(Facility.OwnConnection.label, Facility.Ddl.label),
      "its DDL and root connections are on scratch databases of its own, one an example's (v85_rerun<tag>), on the " +
        "fork's server, which no other spec reads; its vote and images tables are copied by CREATE TABLE ... LIKE, which waits on no " +
        "transaction open on the shared tables (checked on MariaDB 10.6 and 10.11, 2026-12-26). On the shared " +
        "database it reads information_schema, writes images of its own page ids (insertImagesFor, Unique.pageIds) and " +
        "writes and reads votes of those page ids and a juror and round numbers of its own. " +
        "It neither swaps the default pool nor starts a Play app"
    ),
    "db.scalikejdbc.platform.TxRunnerSpec" -> (
      Set(Facility.OwnConnection.label),
      "its connection outside the pools only reads, in consistent reads that take no lock and wait on none, the " +
        "example's own titles, selected in SQL by a suffix of its own (LIKE, escaped), never every row of category; " +
        "it neither swaps the default pool nor starts a Play app"
    ),
    // the plan's own-app-spike (2026-12-27): an app of its own on SharedDbApp keeps logback and the shared pool
    "controllers.site.assets.ThemeSwitchSpec" -> (
      Set(Facility.SharedDbOwnApp.label),
      "one example's app of its own (testDbApp with play.http.session.secure) is on SharedDbApp: its start leaves " +
        "logback as it is and its stop the shared pool, its setting is the app's alone (the session cookie's flag); " +
        "its examples sign in and save accounts of their own (Unique emails) in contests of their own"
    ),
    "db.scalikejdbc.platform.SharedMessagesSpec" -> (
      Set(Facility.SharedDbOwnApp.label),
      "its apps of their own (testDbAppWith, testDbApp with a messages setting) are on SharedDbApp: their starts leave " +
        "logback as it is and their stops the shared pool; they read their bindings and messages, no row; its " +
        "refusals of a JVM-wide setting are checked before an app is built"
    ),
    // the plan's own-app-beside (2026-12-27): the other specs whose one facility was an app of their own on SharedDbApp
    "controllers.round.edit.form.CriteriaOffSpec" -> (
      Set(Facility.SharedDbOwnApp.label),
      "its app of its own (an OwnDbApp with criteria off, its examples' one) is on SharedDbApp: its start leaves " +
        "logback as it is and its stop the shared pool, its setting is the app's alone (CriteriaSwitch, a binding); " +
        "its examples' contests, accounts (AuthzCast's tag) and files (Unique page ids) are their own, and the " +
        "catalogue is read for the absence of names of their own (Unique.name). The cleanup its serial reason named " +
        "went with #551 (the tables emptied once per fork)"
    ),
    "controllers.gallery.GalleryRegionsSpec" -> (
      Set(Facility.SharedDbOwnApp.label),
      "its apps of their own (OwnDbApps of gallery.regionCounts juror and off, its examples' ones) are on " +
        "SharedDbApp: their starts leave logback as it is and their stops the shared pool, their setting is the " +
        "app's alone; each example's contest, round, accounts (Unique emails) and files (Unique page ids) are its " +
        "own, its votes changed by those page ids. The cleanup its serial reason named went with #551"
    ),
    "controllers.gallery.image.ThumbSwitchBackPagesSpec" -> (
      Set(Facility.SharedDbOwnApp.label),
      "its apps of their own (testDbApp with a cache directory of the example's own over its own local Wikimedia, " +
        "FakeWikimedia) are on SharedDbApp: their starts leave logback as it is and their stops the shared pool; " +
        "each example's phase contest, accounts and files (titled by its tag) are its own, and the requests it " +
        "counts are its own server's"
    ),
    "controllers.site.assets.StyleSpec" -> (
      Set(Facility.SharedDbOwnApp.label),
      "one example's app of its own (testDbApp with play.http.session.secure) is on SharedDbApp: its start leaves " +
        "logback as it is and its stop the shared pool, its setting is the app's alone (the session cookie's flag); " +
        "its examples sign in and save accounts of their own (Unique emails) in contests of their own"
    ),
    "controllers.gallery.image.ImageProxyControllerSpec" -> (
      Set(Facility.SharedDbOwnApp.label),
      "one example's app of its own (testDbApp with a cache directory of the example's own) is on SharedDbApp: its " +
        "start leaves logback as it is and its stop the shared pool; the files its thumbnails name are found by " +
        "title, so each example's are names of its own (Unique.wikiName), and its jurors and contests its own"
    ),
    "controllers.account.signin.OAuthRouterSpec" -> (
      Set(Facility.SharedDbOwnApp.label),
      "its apps of their own (ProductionFilters.withAppWith: the release's filters, Google offered on a host of its " +
        "own, a fake provider bound) are on SharedDbApp: their starts leave logback as it is and their stops the " +
        "shared pool, their settings the app's alone; its accounts (Unique emails), contests and identities " +
        "(Unique subjects) are the example's own"
    ),
    "controllers.gallery.image.DeletedFilePagesSpec" -> (
      Set(Facility.SharedDbOwnApp.label),
      "its app of its own (testDbApp with a cache directory of the example's own) is on SharedDbApp: its start " +
        "leaves logback as it is and its stop the shared pool; its phase contest, round, accounts and files (titled " +
        "by its tag) are its own, its file marked deleted by its page id"
    ),
    "controllers.round.edit.RoundEditPageOwnAppSpec" -> (
      Set(Facility.SharedDbOwnApp.label),
      "its app of its own (testDbAppWith a failing RoundService) is on SharedDbApp: its start leaves logback as it " +
        "is and its stop the shared pool, its binding the app's alone; its contest, round, accounts (Unique emails) " +
        "and files (Unique page ids) are its own"
    ),
    // scheduler-own-jobs (2026-12-30): a scheduler that claims only its example's contests' jobs
    "services.jobs.JobSchedulerSpec" -> (
      Set(Facility.Scheduler.label, Facility.Threads.label),
      "its started and polled schedulers claim only the jobs of the example's own contests (claimContests: the " +
        "poll's claimable reads contest_id IN those, the ids the database assigned), of kinds only its handlers " +
        "have; their heartbeats, handbacks and claims are by those jobs' ids, and its dedupe keys name the " +
        "example's contest. Every scheduler it makes names its contests (its background and inline helpers; an " +
        "unscoped one is a facility the guard puts back in the group), and each example stops the ones it made. Its " +
        "latch holds a fetch of its own handler, no database"
    ),
    "db.migrations.TimestampDefaultsMigrationSpec" -> (
      Set(Facility.OwnConnection.label, Facility.Ddl.label),
      "its DDL and root connections are on two databases of its own (v86_*) on the fork's server, which no other spec " +
        "reads; on the shared database it only reads three columns' definitions in information_schema, which no spec " +
        "outside the group changes. It neither swaps the default pool nor starts a Play app. Its tables are named as " +
        "the app's, as FlywayUpgradeSpec's are"
    )
  )

  /** The specs on the database outside the group though threads of their own are a facility (threads, executors,
    * futures or latches; another request on a thread, `AnotherRequest`): each with what its threads do and why they
    * wait on no other spec's rows (the maintainer's `threads-allow`, 2026-12-25). A thread that waits on a row
    * another spec may lock, or whose statements read or write beyond the example's rows (its contests, rounds,
    * accounts, page ids), keeps the spec in the group. Only the threads are allowed: any other facility, and the
    * guard puts it back. The reviewers check the reason against the code.
    */
  private val OwnRowThreads: Map[String, String] = Map(
    "controllers.gallery.votes.RoundCountsVoteSpec" ->
      ("a thread holds the example's own round FOR UPDATE (RoundWrites.lock of its id) while two votes wait out the " +
        "vote gate on that row; no other spec locks or reads the round, and its recounts are of that round alone " +
        "(untilClean(round))"),
    "controllers.gallery.image.ImageProxyFileCheckSpec" ->
      ("its latch holds a stubbed user lookup, no database; the file check's batch threads write the example's own " +
        "files by page id (a rename, a deletion, its votes moved aside in its rounds), found by names of its own " +
        "(<name>_<n>)"),
    "services.distribution.source.RoundFileListSpec" ->
      ("HeldRoundLock holds a round of the example's other contest FOR UPDATE while its list adds files to its own " +
        "round, on its own page ids (ExamplePages); the check is that the add waits on no round of those files"),
    "services.imports.CommonsFileCheckSpec" ->
      ("the check's batch threads and the example's futures ask a fake Commons and write the example's own files " +
        "by page id, named <name>_<page id>, in its own rounds"),
    "services.round.RoundCreationResubmitSpec" ->
      ("concurrent submits of one form token, and a resubmit beside Distribute new files, create and fill a round " +
        "of the example's own contest from its own files; the token, the round and its job's key are its own"),
    "services.distribution.DistributeEndCheckSpec" ->
      ("another request, between two steps of the example's distribution, takes the example's own round's lock and " +
        "deletes or moves votes of its own files there, committed before the step takes that lock"),
    "services.imports.PageImportSpec" ->
      ("HeldRoundLock holds a round of another contest of the example's own FOR UPDATE while an import records the " +
        "first upload of its own file in that round; the check is that the import waits on no round"),
    "controllers.site.http.ReadinessControllerSpec" ->
      ("its executors run the start-up Commons check against a mocked bot and a promise; readiness's own checks " +
        "are stubs: its threads touch no row")
  )

  /** The facilities a spec found in `found` reaches that neither `beside` ([[Beside]]) nor `ownThreads` allows it. */
  private def unlisted(spec: String, found: Map[String, String], ownThreads: Map[String, String],
      beside: Map[String, (Set[String], String)] = Beside): Map[String, String] =
    found -- beside.get(spec).map(_._1).getOrElse(Set.empty[String]) --
      (if (ownThreads.contains(spec)) Facility.OwnThreads else Set.empty[String])

  /** A facility only a serial spec may use: its label, and the references to it in a method's code (a call, a
    * field, a class made or named, a string constant), described.
    */
  private final case class Facility(label: String, hits: MethodInfo => Seq[String])

  private object Facility {
    private def refs(label: String)(matches: PartialFunction[Ref, Boolean]): Facility = {
      val hit = (r: Ref) => matches.applyOrElse(r, (_: Ref) => false)
      Facility(label, info => if (info.refs.exists(hit)) info.refs.filter(hit).map(describe) else Nil)
    }

    private def anyOf(label: String, prefixes: String*): Facility = {
      val inside = prefixes.flatMap(p => Seq(p + "$", p + "/"))
      refs(label) { case r if !r.isInstanceOf[Text] => prefixes.contains(r.owner) || inside.exists(r.owner.startsWith) }
    }

    val LockWait = anyOf("waits for a lock as root (LockWaits)", "db/scalikejdbc/LockWaits")
    val RootState = anyOf("reads the server's state as root (DbWrites)", "testkit/DbWrites")
    val AnotherThread = anyOf("another request on a thread of its own (AnotherRequest)", "testkit/AnotherRequest")
    val OwnConnection = anyOf("a connection outside the pools (DriverManager)", "java/sql/DriverManager")

    private val ThreadMakers = Set("java/util/concurrent/ThreadPoolExecutor", "java/util/concurrent/ForkJoinPool",
      "java/util/concurrent/ScheduledThreadPoolExecutor", "java/util/concurrent/CountDownLatch",
      "java/util/concurrent/CyclicBarrier", "java/util/concurrent/Phaser")
    val Threads = refs("threads, executors, futures or latches") {
      case Call("java/lang/Thread", "<init>" | "start", _)                               => true
      case Call("java/util/concurrent/Executors", _, _)                                  => true
      case Call("java/util/concurrent/CompletableFuture", "supplyAsync" | "runAsync", _) => true
      case Call("scala/concurrent/Future$", "apply" | "traverse" | "sequence", _)        => true
      case Call("scala/concurrent/ExecutionContext$", n, _)                              => n.startsWith("fromExecutor")
      case Make(o)                                                                       => ThreadMakers(o)
    }

    val SwapsPool = refs("swaps the JVM's default pool") {
      case Call("db/scalikejdbc/SharedTestDb$" | "db/scalikejdbc/SharedTestDb", "reregisterDefault", _) => true
      case Call("scalikejdbc/ConnectionPool$", "singleton" | "add" | "set" | "close" | "closeAll", _)   => true
    }

    /** A Play app of the spec's own built or stopped some other way than on [[db.scalikejdbc.SharedDbApp]]: Play's
      * builder (whose start resets logback, and whose production module list registers a pool of its own as the
      * default), Play's loader (the same start), `running(app)`, `Play.start`/`Play.stop`, specs2's `WithApplication`,
      * `WithServer` and `WithBrowser`, and `TestServer` (Play's global start and stop, a port), or an app's `stop` (the
      * shared app's too), typed `Application` or `DefaultApplication`.
      */
    val OwnApp = refs("builds or stops a Play app of its own") {
      case Call(_, "running", desc)                                                 => desc.contains("Lplay/api/")
      case Call("play/api/Application" | "play/api/DefaultApplication", "stop", _)  => true
      case Call("play/api/Play$" | "play/api/Play", "start" | "stop", _)            => true
      case r if r.owner.startsWith("play/api/inject/guice/GuiceApplicationBuilder") => true
      case r if r.owner.startsWith("play/api/inject/guice/GuiceApplicationLoader")  => true
      // specs2's helpers that start an app (and a server) around an example
      case r
          if Seq("WithApplication", "WithServer", "WithBrowser").exists(h => r.owner.startsWith("play/api/test/" + h))
            && !r.isInstanceOf[TypeUse] => true
      // made or by its companion's apply
      case r if !r.isInstanceOf[TypeUse] && r.owner.stripSuffix("$") == "play/api/test/TestServer" => true
    }

    private val sharedDbApp = refs("") {
      case Call(_, "testDbAppWith", _)                                                                      => true
      case Call("db/scalikejdbc/PlayTestDb$", "build" | "stop", _)                                          => true
      case Call("security/ProductionFilters$" | "security/ProductionFilters", "withApp" | "withAppWith", _) => true
      case r if r.owner == "db/scalikejdbc/OwnDbApp" || r.owner.startsWith("db/scalikejdbc/OwnDbApp$")      => true
      case r if r.owner == "security/ProductionFilters$OwnApp"                                              => true
    }

    /** `testDbApp` called with a config the method passes, not its default (`testDbApp$default$2`): a fresh app for
      * the call ([[db.scalikejdbc.PlayTestDb.testDbApp]]).
      */
    private def passesConfig(info: MethodInfo): Boolean = {
      val calls = info.refs.count { case Call(_, n, _) => n == "testDbApp"; case _ => false }
      val defaults = info.refs.count { case Call(_, n, _) => n.startsWith("testDbApp$default$"); case _ => false }
      calls > defaults
    }

    /** An app of the spec's own on [[db.scalikejdbc.SharedDbApp]] (`testDbAppWith`, `testDbApp` with a config,
      * [[db.scalikejdbc.OwnDbApp]], `ProductionFilters.withApp` / `withAppWith` / `OwnApp`): its start leaves logback
      * as it is and its stop the shared pool, and a setting whose effect is the JVM's is refused beside other specs
      * (`SharedDbApp.requireAppScoped`). In the group, but for a spec [[Beside]] lists with it (the plan's
      * `own-app-spike`).
      */
    val SharedDbOwnApp = Facility("builds or stops an app of its own on the shared database (SharedDbApp)",
      info => sharedDbApp.hits(info) ++ (if (passesConfig(info)) Seq("testDbApp with a config of its own") else Nil))

    private val Cleanups = Set("db/scalikejdbc/SharedTestDb$", "db/scalikejdbc/SharedTestDb",
      "db/scalikejdbc/SharedPlayApp$", "db/scalikejdbc/SharedPlayApp")
    val Truncates = refs("empties the tables in an example or a fixture") {
      case Call(o, "truncateAll" | "cleanTables", _) => Cleanups(o)
    }

    private val DdlStatement =
      """(?is)\s*(?:(?:alter|create|drop|rename|truncate)\s+(?:temporary\s+|or\s+replace\s+)?(?:table|database|schema|index|unique\s+index|view|user|trigger|procedure|function|event|sequence)\b|(?:un)?lock\s+tables?\b).*""".r
    val Ddl = refs("runs DDL or locks tables") { case Text(DdlStatement()) => true }

    val OwnServer = anyOf("a container or a database of its own", "org/testcontainers", "org/flywaydb")

    /** A job scheduler started (its threads poll the whole `job` table), or polled by hand. One made and not started
      * only queues: the tests' apps run their jobs inline, on the caller's thread. One given its example's contests
      * (`claimContests`) polls only their jobs: its spec is [[Beside]] the group with it (`JobSchedulerSpec`), as long
      * as it makes no scheduler without them ([[UnscopedScheduler]]).
      */
    val Scheduler = refs("a job scheduler's poll of every job") {
      case Call("services/jobs/JobScheduler", "start" | "poll", _) => true
    }

    /** A job scheduler made without the contests whose jobs it claims (`claimContests` left to its default, every
      * job's: the call of the constructor's default getter), in a spec that starts or polls a scheduler: the scan
      * can't tell which one it starts, so a spec beside the group with [[Scheduler]] names the contests of every
      * scheduler it makes. Without a scheduler started or polled it is no facility (dropped in `facilitiesFrom`).
      */
    val UnscopedScheduler = refs("a job scheduler made without its contests, beside one started or polled") {
      case Call("services/jobs/JobScheduler$", "$lessinit$greater$default$3", _) => true
    }

    /** A root-wide job, over every contest's files under one global dedupe key, queued, run or read by that key: by
      * its handler's members or its route (a reverse route or the path as a string). Another spec's job of the kind
      * would hold the key, or be the latest one read.
      */
    private val RootJobPaths =
      Seq("/admin/round-images/check", "/admin/authors/normalize", "/admin/uploads/backfill",
        "/admin/contests/reuse/scan")
    val RootJob = refs("a root-wide job under its one global dedupe key") {
      case Call("services/distribution/RoundImageCheckHandler$", "allJob" | "AllDedupeKey", _)            => true
      case Call("services/imports/AuthorNormalizeHandler$", "newJob" | "DedupeKey", _)                    => true
      case Call("services/imports/FirstUploadBackfillHandler$", "newJob", _)                              => true
      case Call("services/series/ReuseScanHandler$", "newJob" | "DedupeKey" | "latest" | "latestDone", _) => true
      case Call("controllers/ReverseRoundImageCheckController", "checkAll", _)                            => true
      case Call("controllers/ReverseAuthorNormalizeController" | "controllers/ReverseFirstUploadBackfillController",
            "start", _) => true
      case Call("controllers/ReverseReuseReportController", "scan", _) => true
      case Text(t)                                                     => RootJobPaths.exists(t.startsWith)
    }

    /** The cleanup before each example ([[CleanTablesEachExample]], or a munit suite's
      * `AutoRollbackMunitDb.cleanTablesReason`): the spec says why, in a `cleanTablesReason` of its own, and its
      * cleanup deletes the rows of any example beside it (testing practices §2.1a).
      */
    val CleansEachExample = Facility("empties the tables before each example (CleanTablesEachExample)",
      info => {
        // a mixin's forwarder to the trait's default (`AutoRollbackMunitDb`'s None) is not the spec's own reason
        val forwarder = info.refs.nonEmpty && info.refs.forall {
          case Call(_, n, _) => n == "cleanTablesReason$"; case _ => false
        }
        if (info.method.name == "cleanTablesReason" && !info.isAbstract && !forwarder)
          Seq(s"${info.method.show} (its reason)")
        else Nil
      })

    /** A log capture of every thread's lines ([[LogCapture.everyThread]]): another spec's lines would be its too
      * (testing practices §2.6a). The scoped captures (`ids`, `onThread`) are not a hit.
      */
    val EveryThreadLog = refs("captures every thread's log lines (LogCapture.everyThread)") {
      case Call("testkit/LogCapture$", "everyThread", _) => true
    }

    /** ScalikeJDBC's settings, the JVM's: its statement listeners (a count of every thread's statements) and its
      * logs. [[Statements.onThread]], a count of the thread's own, is not a hit.
      */
    val ScalikeSettings = refs("sets ScalikeJDBC's JVM-wide statement listener or logging") {
      case Call("scalikejdbc/GlobalSettings$", n, _) => n.endsWith("_$eq")
    }

    /** logback reset (as a Play app's start reconfigures it): every logger's level and appender. A context's `stop`
      * is not a hit: a spec stops a context of its own (`ProductionConfigSpec`'s), never the JVM's.
      */
    val ResetsLogging = refs("resets logback's configuration") {
      case Call("ch/qos/logback/classic/LoggerContext", "reset", _) => true
    }

    /** The permits of the form parser, a singleton of the app ([[controllers.FormFileParser]]'s `inFlight`, a
      * semaphore of the JVM's on the shared app): another spec's large upload holds one while it is read, and a permit
      * the spec takes is every other spec's too. A spec that takes or counts them does so on an app of its own.
      */
    val ParserPermits = refs("takes or counts the form parser's permits (FormFileParser.inFlight)") {
      case Call("controllers/FormFileParser", "inFlight", _) => true
    }

    /** A mapper's read of its whole table, every row mapped: a CRUD mapper's `findAll` (`Round`, `ImageJdbc`, …) and
      * its pages of the whole table (`findAllWithLimitOffset`, `findAllWithPagination`), and the app's other
      * `findAll()`s of a list (`SeriesJdbc`, `CommentJdbc`). Another spec's rows are in it, and one its mapper can't
      * read (a vote without a page id, an image without a width, a round without a contest) fails it: a spec beside
      * others reads its own rows by their ids (`findAllBy`), and an example on the whole table is in a small serial
      * spec (`FindAllFreshTableSpec`; testing practices §2.1a). A `findAll` of given keys (`ScreenProfileJdbc`'s, a
      * map) is not a hit; nor are the app's other whole-table readers under other names, or a reader's call from app
      * code (testing practices §2.7: the reviewers').
      */
    val WholeTable = refs("reads a whole table, every row mapped (a mapper's findAll()): read the example's rows") {
      case Call(o, name, desc) if o.startsWith("db/scalikejdbc/") || o.startsWith("ua/org/wikimedia/wlx/jury/") =>
        (name == "findAll" &&
          Seq("()", "(Lscalikejdbc/DBSession;)", "(Lscala/collection/immutable/Seq;Lscalikejdbc/DBSession;)")
            .exists(desc.startsWith) &&
          Seq(")Lscala/collection/immutable/List;", ")Lscala/collection/immutable/Seq;").exists(desc.endsWith)) ||
          ((name.startsWith("findAllWithLimitOffset") || name == "findAllWithPagination") && !name.contains("$"))
    }

    val all: Seq[Facility] =
      Seq(LockWait, RootState, AnotherThread, OwnConnection, Threads, SwapsPool, OwnApp, SharedDbOwnApp, Truncates,
        Ddl, OwnServer, Scheduler, UnscopedScheduler, RootJob, CleansEachExample, EveryThreadLog, ScalikeSettings,
        ResetsLogging,
        ParserPermits, WholeTable)

    /** What a spec does only on the database: in a spec that never reaches it, DDL text is a parser's input, and
      * threads of its own wait on nothing another spec holds (its files, ports and executors are its own).
      */
    val OnDatabaseOnly: Set[Facility] = Set(Ddl, Threads)

    /** The threads a spec starts, its own or another request's: what [[OwnRowThreads]] allows. */
    val OwnThreads: Set[String] = Set(Threads.label, AnotherThread.label)
  }

  private def describe(r: Ref): String = r match {
    case Call(o, n, _)  => s"${o.replace('/', '.')}.$n"
    case FieldUse(o, n) => s"${o.replace('/', '.')}.$n"
    case Make(o)        => s"new ${o.replace('/', '.')}"
    case TypeUse(o)     => o.replace('/', '.')
    case Text(t)        => "\"" + t.linesIterator.nextOption().getOrElse("").take(60) + "\""
  }

  /** The shared bases and fixtures: their code uses the facilities for every spec (the cleanup between examples,
    * the shared container, pool and apps), so the scan doesn't follow it; a call into one of them that is a
    * facility (`testDbAppWith`, `ProductionFilters.withApp`) is still a hit of its caller.
    */
  private val Shared: Set[String] = Set(
    "testkit/DbSpecBase", "testkit/DbSpec", "testkit/ScopedDbSpec", "testkit/RollbackDbSpecBase",
    "testkit/RollbackDbSpec", "testkit/ScopedRollbackDbSpec", "testkit/AppSpec", "testkit/AppDbSpecBase",
    "testkit/AppDbSpec", "testkit/ScopedAppDbSpec",
    "testkit/ExampleScope",
    "testkit/LiveWikimedia", "testkit/CsrfTestApp", "db/scalikejdbc/SharedTestDb", "db/scalikejdbc/SharedPlayApp",
    "db/scalikejdbc/SharedDbApp", "db/scalikejdbc/HikariTestPool", "db/scalikejdbc/NestedBorrows",
    "db/scalikejdbc/PlayTestDb", "db/scalikejdbc/AutoRollbackDb", "db/scalikejdbc/AutoRollbackMunitDb",
    "security/ProductionFilters", "testkit/CleanTablesEachExample",
    // its write check reads the whole server's state as root only when the JVM runs one spec at a time; beside other
    // specs it reads, and its build again deletes, the fixture's own rows (FixtureRows; testing practices §2.1b)
    "testkit/ReadOnlyFixtureSpec")

  /** The facilities' own helpers: a call into one is the hit, and what it does inside is not followed; and the
    * captures, whose JVM-wide hooks keep each block's own lines and statements (only `LogCapture.everyThread` is a
    * hit).
    */
  private val Helpers: Set[String] = Set("db/scalikejdbc/LockWaits", "testkit/DbWrites", "testkit/AnotherRequest",
    "testkit/LogCapture", "testkit/Statements")

  /** This guard: its facilities' routes and calls are what it looks for, not what it does. */
  private val Itself: Set[String] = Set("testkit/SerialGroupSpec")

  private val NotFollowed: Set[String] = Shared ++ Helpers ++ Itself

  private def notFollowed(owner: String): Boolean = NotFollowed.exists(s => owner == s || owner.startsWith(s + "$"))

  /** What a spec's code reaches the database through. */
  private val DatabaseApis = Seq("scalikejdbc/", "java/sql/", "javax/sql/", "db/scalikejdbc/")

  /** What app code does on the database: a call that takes a session (a reader or writer on the caller's session),
    * the app's runner, JDBC, or ScalikeJDBC's connections, sessions and statements. An object's constants and its
    * initializer (a mapper's, as `User`'s) are not.
    */
  private val AppDatabaseWork: Ref => Boolean = {
    val scalike = Set("DB", "NamedDB", "DBConnection", "DBSession", "ActiveSession", "AutoSession", "NamedAutoSession",
      "ReadOnlyAutoSession", "ReadOnlyNamedAutoSession", "ConnectionPool", "ThreadLocalDB", "StatementExecutor",
      "StringSQLRunner")
    def isScalike(owner: String) = owner.startsWith("scalikejdbc/") && {
      val name = owner.stripPrefix("scalikejdbc/").stripSuffix("$")
      scalike(name) || Seq("SQLTo", "SQLExecution", "SQLUpdate", "SQLBatch", "SQLLarge", "OneToManySQLTo",
        "OneToOneSQLTo").exists(name.startsWith)
    }
    {
      case Call(owner, _, desc) =>
        desc.contains("Lscalikejdbc/DBSession;") || owner.startsWith("db/scalikejdbc/PoolTxRunner") ||
          owner.startsWith("java/sql/") || owner.startsWith("javax/sql/") || isScalike(owner)
      case Make(owner) => isScalike(owner)
      case _           => false
    }
  }

  /** The shared bases and fixtures on the database or an app: all of [[Shared]] but the live Wikimedia guard. */
  private val SharedOnDatabase: Set[String] = Shared - "testkit/LiveWikimedia"

  private val SpecBases = Seq("org.specs2.specification.core.SpecificationStructure", "munit.Suite")

  private final class Scan(classes: Map[String, ClassInfo]) {
    private val loader = getClass.getClassLoader
    private val reach = new ClassRefs.Reach(classes, notFollowed, loader)

    /** The app's compiled classes, read as the test classes are, held by the scan alone as they are. */
    private lazy val appClasses: Map[String, ClassInfo] =
      ClassRefs.read(Paths.get(PoolTxRunner.getClass.getProtectionDomain.getCodeSource.getLocation.toURI))

    /** The test classes' calls followed into the app's classes too, for [[onDatabaseFrom]] alone. */
    private lazy val appReach = new ClassRefs.Reach(classes ++ appClasses, notFollowed, loader)
    private val specBases = SpecBases.map(Class.forName(_, false, loader))

    private val serialGroup = classOf[SerialGroup].getName.replace('.', '/')

    /** The concrete top-level spec classes, by name (`a.b.CSpec`). */
    lazy val specs: Seq[String] = classes.values.toSeq.filter { c =>
      !c.isAbstract && !c.name.contains("$") && reach.subclassOf(c.name, specBases)
    }.map(_.name.replace('/', '.')).sorted

    def marked(spec: String): Boolean = reach.lineage(spec.replace('.', '/')).contains(serialGroup)

    private def roots(internal: String): Seq[MethodInfo] = {
      val own = classes.keys.filter(n => n.startsWith(internal + "$"))
      (reach.lineage(internal) ++ own).distinct.filterNot(notFollowed).flatMap(c => classes(c).methods)
    }

    /** Each facility the spec's code reaches, with the path of its first hit. */
    def facilities(spec: String): Map[String, String] = found.getOrElseUpdate(spec, facilitiesFrom(spec.replace('.', '/')))

    private val found = TrieMap.empty[String, Map[String, String]]

    /** The facilities' hits in a method's own code, by label: the same for every spec that reaches it, so found once
      * for each method of the test classes, and kept for the few that have one.
      */
    private def hits(info: MethodInfo): Seq[(String, String)] = hitsIn.getOrElse(info.method, Nil)

    private lazy val hitsIn: Map[Method, Seq[(String, String)]] = classes.valuesIterator.flatMap(_.methods)
      .map(info => info.method -> Facility.all.flatMap(f => f.hits(info).map(f.label -> _)))
      .filter(_._2.nonEmpty).toMap

    /** A hit's path from the spec, and what the hit is. */
    private def pathOf(through: ClassRefs.Reach, reached: Reached, info: MethodInfo, what: String): String =
      (through.path(reached, info.method).map(_.show) :+ what).mkString(" -> ")

    def facilitiesFrom(internal: String): Map[String, String] = {
      val reached = reach.from(roots(internal))
      // each facility's first hit, by the name of the method it is in (two of a name, overloads: in the walk's order)
      val firstHits = reached.values.iterator.map(_._1).filter(hits(_).nonEmpty).toSeq.sortBy(_.method.show)
        .flatMap(info => hits(info).map { case (label, what) => label -> (info, what) })
        .groupMapReduce(_._1)(_._2)((first, _) => first)
      // DDL and threads count only on the database (read only when the spec has one of them), which their hit names
      lazy val onDatabase = onDatabaseFrom(internal, reached)
      val all = firstHits.flatMap { case (label, (info, what)) =>
        val hit = pathOf(reach, reached, info, what)
        if (!Facility.OnDatabaseOnly.exists(_.label == label)) Some(label -> hit)
        else onDatabase.map(why => label -> s"$hit; on the database: $why")
      }
      // a scheduler made without its contests counts only where one is started or polled
      if (all.contains(Facility.Scheduler.label)) all else all - Facility.UnscopedScheduler.label
    }

    /** Whether the spec is on the database: it extends a shared base (the database's, an app's), or its code refers
      * to a database API or a shared base or fixture (`CsrfTestApp.withCsrfApp`, `SharedTestDb`), or calls app code
      * that does, as far as the calls go: a call through an interface (a repository trait) or one dispatched to an
      * override is not followed, so a spec off the database calls no app service that reaches it (reviewers check).
      */
    private def onDatabaseFrom(internal: String, reached: Reached): Option[String] = {
      // the spec's code: a database API or a shared base or fixture, called or used (an object named, a type, not)
      def touches(r: Ref) = r match {
        case _: TypeUse | _: Text | FieldUse(_, "MODULE$") => false
        case _                                             => DatabaseApis.exists(r.owner.startsWith) ||
            SharedOnDatabase.exists(s => r.owner == s || r.owner.startsWith(s + "$"))
      }
      // the first method with a hit, by name (as the facilities' hits)
      def firstPath(through: ClassRefs.Reach, in: Reached, hit: MethodInfo => Option[Ref]) =
        in.values.iterator.flatMap { case (info, _) => hit(info).map(info -> _) }.toSeq.sortBy(_._1.method.show)
          .headOption.map { case (info, r) => pathOf(through, in, info, describe(r)) }
      reach.lineage(internal).find(c => Shared(c)).map(c => s"extends ${c.replace('/', '.')}")
        .orElse(firstPath(reach, reached, _.refs.find(touches)))
        .orElse(firstPath(appReach, appReach.from(roots(internal)),
          info => if (appClasses.contains(info.method.owner)) info.refs.find(AppDatabaseWork) else None))
    }

    /** What is wrong with the spec's [[SerialGroup.serialReason]], read from the nearest class that defines it. */
    def reasonProblem(spec: String): Option[String] = {
      val defined = reach.lineage(spec.replace('.', '/')).iterator
        .flatMap(c => classes(c).method("serialReason", "()Ljava/lang/String;")).find(!_.isAbstract)
      defined match {
        case None    => Some("no serialReason")
        case Some(m) =>
          m.refs match {
            case Seq(Text(reason)) if reason.trim.isEmpty   => Some("an empty serialReason")
            case Seq(Text(reason)) if reason.contains('\n') => Some("a serialReason of more than one line")
            case Seq(Text(_))                               => None
            case _ => Some(s"a serialReason that is not a string literal (${m.method.show})")
          }
      }
    }
  }
}
