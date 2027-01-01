package plans

import org.specs2.mutable.Specification

/** [[StatementCapture]] tells the application's classes, of whichever module, from the tests' of the same packages:
  * a statement's caller is the first frame of the application's code.
  */
class StatementCaptureSpec extends Specification {
  sequential

  "a statement's caller" should {
    "be found in every module of the application" in {
      (StatementCapture.isAppClass("db.scalikejdbc.Round") must beTrue) and
        (StatementCapture.isAppClass("services.RoundService") must beTrue) and
        (StatementCapture.isAppClass("controllers.Secured") must beTrue)
    }
    "not be a test helper of an application's package, nor a library" in {
      (StatementCapture.isAppClass("db.scalikejdbc.TestDb") must beFalse) and
        (StatementCapture.isAppClass("scalikejdbc.DB") must beFalse)
    }
    "be named by its class and method, a lambda by the method it is in" in {
      def of(method: String) = StatementCapture.groupOf("db.scalikejdbc.VoteJdbc$", method)
      (Seq("lockInRound", "lockInRound$$anonfun$1", "lockInRound$$anonfun$adapted$1",
        "lockInRound$$anonfun$1$$anonfun$2", "$anonfun$lockInRound$1").map(of).distinct === Seq("VoteJdbc.lockInRound"))
    }
  }
}
