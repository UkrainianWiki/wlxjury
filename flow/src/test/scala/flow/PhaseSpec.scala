package flow

import org.specs2.mutable.Specification

class PhaseSpec extends Specification {

  "the phases" should {
    "be the pilot's six, in its order" in {
      Phase.all.map(_.id) must_== Seq("matching", "nofiles", "unfinished", "ready", "open", "stopped")
    }
    "split into setup and given out" in {
      (Phase.setup ++ Phase.givenOut) must_== Phase.all.toSet
      (Phase.setup intersect Phase.givenOut) must beEmpty
    }
    "be found by id" in {
      Phase.byId("ready") must beSome(Phase.Ready: Phase)
      Phase.byId("x") must beNone
    }
  }

  "the viewers" should {
    "be an admin and an organizer" in {
      Viewer.all.map(_.id) must_== Seq("admin", "organizer")
    }
  }

  "the module" should {
    "run from the repository's root" in {
      new java.io.File("conf/messages.en").isFile must beTrue
    }
  }
}
