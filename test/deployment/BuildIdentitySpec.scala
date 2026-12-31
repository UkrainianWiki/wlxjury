package deployment

import org.specs2.mutable.Specification
import play.api.libs.json.Json
import security.SourceScan
import wlxjury.build.BuildIdentity

import java.io.File

class BuildIdentitySpec extends Specification {
  sequential

  "a development build" should {
    "name its version and commit, marked when the sources differ from it" in {
      BuildIdentity.buildId("0.13", Some("dbedca565807"), dirty = false, None) must beRight("0.13-dbedca565807")
      BuildIdentity.buildId("0.13", Some("dbedca565807"), dirty = true, None) must beRight("0.13-dbedca565807-dirty")
      BuildIdentity.buildId("0.13", None, dirty = true, None) must beRight("0.13-development-dirty")
    }
  }

  "the sources of a release" should {
    "include the modules flow, core, services, web-auth, api and graphql, whose jars are in the release" in {
      (BuildIdentity.SourcePaths must contain(allOf("flow", "core", "services", "web-auth", "api", "graphql"))) and
        (new File("flow/src/main/scala").isDirectory must beTrue) and (new File("core/app").isDirectory must beTrue) and
        (new File("services/app").isDirectory must beTrue) and
        (new File("web-auth/app").isDirectory must beTrue) and (new File("api/app").isDirectory must beTrue) and
        (new File("graphql/app").isDirectory must beTrue)
    }
    "include every module's sources, or an uncommitted change there would pass as clean" in {
      forall(SourceScan.roots)(root => BuildIdentity.SourcePaths must contain(root.takeWhile(_ != '/')))
    }
  }

  "a requested release build ID" should {
    "be refused for sources with uncommitted or untracked changes" in {
      BuildIdentity.buildId("0.13", Some("dbedca565807"), dirty = true, Some("0.13-reviewed")) must beLeft
    }
    "say every source path in its refusal" in {
      BuildIdentity.buildId("0.13", Some("dbedca565807"), dirty = true, Some("0.13-reviewed")) must beLeft(
        BuildIdentity.SourcePaths.map(contain(_)).reduce(_ and _))
    }
    "always carry the commit it was built from" in {
      BuildIdentity.buildId("0.13", Some("dbedca565807"), dirty = false, Some("0.13-reviewed")) must
        beRight("0.13-reviewed-dbedca565807")
      BuildIdentity.buildId("0.13", Some("dbedca565807"), dirty = false, Some("0.13-dbedca565807")) must
        beRight("0.13-dbedca565807")
      BuildIdentity.buildId("0.13", None, dirty = false, Some("0.13-reviewed")) must beLeft
    }
    "be a safe directory name" in {
      BuildIdentity.buildId("0.13", Some("dbedca565807"), dirty = false, Some("../etc")) must beLeft
      BuildIdentity.buildId("0.13", Some("dbedca565807"), dirty = false, Some("a b")) must beLeft
    }
  }

  /** YY.MM, YY.MM.N or YY.MM.N.H, a snapshot of any of them. */
  private val CalendarVersion = """[0-9]{2}\.(0[1-9]|1[0-2])(\.[1-9][0-9]*){0,2}(-SNAPSHOT)?"""

  "a calendar version" should {
    // YY.MM, .N for an extra deploy in the same month, .H for a hotfix of a deployed YY.MM.N
    // (CHANGELOG, Versioning); the snapshot carries the next release (workflow practices §7.4).
    "name snapshot, release, same-month and hotfix builds" in {
      BuildIdentity.buildId("26.11-SNAPSHOT", Some("dbedca565807"), dirty = false, None) must
        beRight("26.11-SNAPSHOT-dbedca565807")
      BuildIdentity.buildId("26.11", Some("dbedca565807"), dirty = false, Some("26.11")) must
        beRight("26.11-dbedca565807")
      BuildIdentity.buildId("26.11.1", Some("dbedca565807"), dirty = false, Some("26.11.1-hotfix")) must
        beRight("26.11.1-hotfix-dbedca565807")
      BuildIdentity.buildId("26.11.13.1", Some("dbedca565807"), dirty = false, Some("26.11.13.1")) must
        beRight("26.11.13.1-dbedca565807")
    }
    "accept the four-part hotfix version, and no fifth number" in {
      "26.11.13.1" must beMatching(CalendarVersion)
      "26.11.13" must beMatching(CalendarVersion)
      "26.12-SNAPSHOT" must beMatching(CalendarVersion)
      "26.11.13.1.1" must not(beMatching(CalendarVersion))
    }
    "be the version build.sbt sets, in the packaged manifest" in {
      val stream = getClass.getClassLoader.getResourceAsStream("wlxjury-build.json")
      val manifest = try Json.parse(stream)
      finally stream.close()
      (manifest \ "version").as[String] must beMatching(CalendarVersion)
    }
  }

  "the source status" should {
    "count untracked files as changes" in {
      // `git status --porcelain` output; `git diff` reported nothing for these.
      BuildIdentity.isDirty("?? app/views/error401.scala.html\n") must beTrue
      BuildIdentity.isDirty(" M build.sbt\n") must beTrue
      BuildIdentity.isDirty("") must beFalse
      BuildIdentity.isDirty("\n") must beFalse
    }
  }

  "the expected schema" should {
    "be the numerically latest versioned migration, as Flyway records it" in {
      BuildIdentity.latestMigration(Seq("V9__a.sql", "V10__b.sql", "B44__Baseline.sql", "R__view.sql")) mustEqual "10"
      BuildIdentity.latestMigration(Seq("V55__a.sql", "V55_1__b.sql", "V54__c.sql")) mustEqual "55.1"
      BuildIdentity.latestMigration(Seq("V55_1__b.sql", "V60__c.sql")) mustEqual "60"
    }
    "match the repository's migrations in the packaged manifest" in {
      val names = new File("conf/db/migration/default").listFiles().map(_.getName).toSeq
      val stream = getClass.getClassLoader.getResourceAsStream("wlxjury-build.json")
      val manifest = try Json.parse(stream)
      finally stream.close()
      (manifest \ "schemaVersion").as[String] mustEqual BuildIdentity.latestMigration(names)
    }
  }
}
