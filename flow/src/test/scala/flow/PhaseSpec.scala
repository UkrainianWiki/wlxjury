package flow

import org.specs2.mutable.Specification

import java.io.File

class PhaseSpec extends Specification {

  "the phases" should {
    "be the fourteen a round can be in, the pilot's six in their order among them" in {
      Phase.all.map(_.id) must_== Seq("matching", "nofiles", "unfinished", "ready", "distributing", "creation_failed",
        "creation_cancelled", "creation_incomplete", "open", "stopped", "held_open", "held_stopped", "frozen_for_other",
        "left_frozen")
      Phase.all.filter(Phase.pilot).map(_.id) must_== Seq("matching", "nofiles", "unfinished", "ready", "open",
        "stopped")
    }
    "split into the pilot's six, those of a creation and those held" in {
      (Phase.pilot ++ Phase.creating ++ Phase.held) must_== Phase.all.toSet
      (Phase.pilot.size + Phase.creating.size + Phase.held.size) must_== Phase.all.size
      Phase.creating.map(_.id) must_== Set("distributing", "creation_failed", "creation_cancelled",
        "creation_incomplete")
      Phase.held.map(_.id) must_== Set("held_open", "held_stopped", "frozen_for_other", "left_frozen")
    }
    "split the pilot's into setup and given out" in {
      (Phase.setup ++ Phase.givenOut) must_== Phase.pilot
      (Phase.setup intersect Phase.givenOut) must beEmpty
    }
    "have ids of word characters only, which the rules join by" in {
      Phase.all.map(_.id).filterNot(_.matches("[a-z0-9_]+")) must beEmpty
    }
    "be found by id" in {
      Phase.byId("ready") must beSome(Phase.Ready: Phase)
      Phase.byId("held_open") must beSome(Phase.HeldOpen: Phase)
      Phase.byId("x") must beNone
    }
  }

  "the viewers" should {
    "be the four who look at a round" in {
      Viewer.all.map(_.id) must_== Seq("admin", "root", "organizer", "juror")
    }
    "have the pilot's two among them" in {
      Viewer.pilot must_== Set[Viewer](Viewer.Admin, Viewer.Organizer)
    }
  }

  "a page" should {
    "be open in the pilot's six phases unless it says otherwise" in {
      Page(PageId("p"), "name", "Route.p").phases must_== Phase.pilot
    }
  }

  "both models" should {
    "say where each viewer starts" in {
      Seq(models.AsBuilt.model, models.DesignD.model).map(_.entry.keySet) must_== Seq(Viewer.all.toSet, Viewer.all.toSet)
    }
  }

  "the module" should {
    "run from the repository's root" in {
      new File("conf/messages.en").isFile must beTrue
    }
  }
}
