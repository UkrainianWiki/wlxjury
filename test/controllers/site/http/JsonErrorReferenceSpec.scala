package controllers
package site.http

import db.scalikejdbc.{Round, User}
import flow.Phase
import org.specs2.execute.Result
import play.api.Application
import play.api.libs.json.JsValue
import play.api.test.FakeRequest
import services.distribution.RoundDistributionHandler
import testkit.SharedWikimedia.Fakes
import testkit.SignIn._
import testkit.{LogCapture, RoundPhaseFixtures, ScopedAppDbSpec, TestData, Unique}

/** A script request's error that is no denial (secure-coding §12): a missing round, contest or job, a cursor of
  * another list, a rate the round doesn't take, a profile that is none. Each endpoint answers the JSON
  * `{error, reference}` with its status and its code as before, and logs one `json_error` line on `support.event`
  * with the same reference, the status, the code and the account by id ([[Secured.jsonError]]; the line itself:
  * `SupportLogLinesSpec`). A denial's JSON 403 and its reference: `SecuredSpec` and the authorization specs.
  */
class JsonErrorReferenceSpec extends ScopedAppDbSpec with RoundPhaseFixtures {

  /** An id the database never assigns (generated ids start at 1,000,000, testing practices §2.1a). */
  private val Missing = 999999L

  /** `method path` sent by script as `user`, in `contestId`, with the form `fields`: answered `expected` with `error`
    * and a reference that one `json_error` line of the user's carries, with the status and the code.
    */
  private def refused(app: Application, user: User, contestId: Long, method: String, path: String, expected: Int,
      error: String, headers: Seq[(String, String)] = Nil, fields: Seq[(String, String)] = Nil,
      body: JsValue => Result = _ => success): Result = {
    val ((code, json), lines) = LogCapture.ids(accounts = user.id.toSeq)("support.event") {
      val request = FakeRequest(method, path)
        .withHeaders(("X-Requested-With" -> "XMLHttpRequest") +: headers: _*)
        .signedInAs(user, Some(contestId))
      val result =
        if (fields.isEmpty) route(app, request).get else route(app, request.withFormUrlEncodedBody(fields: _*)).get
      (status(result), contentAsJson(result): JsValue)
    }
    val reference = (json \ "reference").asOpt[String].getOrElse("")
    val line = lines("support.event").filter(_.startsWith(s"json_error ref=$reference "))
    ((code === expected) and ((json \ "error").asOpt[String] === Some(error)) and
      (reference must beMatching("[0-9a-f]{8}")) and (line must haveSize(1)) and
      (line.mkString must contain(s" status=$expected error=$error method=$method ")) and
      (line.mkString must contain(s" accountId=${user.getId} "))).toResult and body(json)
  }

  "a gallery's script requests" should {

    "answer a batch of tiles of a missing round 404 round_not_found, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        refused(app, c.admin, c.id, GET, s"/gallery/round/$Missing/user/0/region/all/page/1/tiles", NOT_FOUND,
          "round_not_found")
      }
    }

    "answer a batch of tiles with a cursor of no list 400 bad_cursor, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        refused(app, c.admin, c.id, GET, s"/byrate/round/${round.getId}/user/0/region/all/page/1/tiles?after=x",
          BAD_REQUEST, "bad_cursor")
      }
    }

    "answer the country menu of a contest without countries 404 not_found, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        refused(app, c.admin, c.id, GET, s"/countries/round/${round.getId}/user/0/region/all", NOT_FOUND, "not_found")
      }
    }

    "answer the region menu with the votes of no juror of the round 404 juror_not_found, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        refused(app, c.admin, c.id, GET, s"/regions/round/${round.getId}/user/${c.organizer.getId}/region/all",
          NOT_FOUND, "juror_not_found")
      }
    }

    "answer a vote that names no rating 400 invalid_rate, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        refused(app, c.jurors.head, c.id, POST, s"/rate/round/${round.getId}/pageid/1/select/1", BAD_REQUEST,
          "invalid_rate")
      }
    }

    "answer a vote's other refusals with their codes and references: a rating that is none, a criterion in a round " +
      "without criteria, a file not assigned to the juror" in {
        testDbApp { app =>
          val c = phaseContest()
          val round = roundIn(c, Phase.Open)
          val vote = s"/rate/round/${round.getId}/pageid/1/select/1"
          forall(Seq(
            s"$vote?rates=999999" -> (BAD_REQUEST, "invalid_rates"),
            s"$vote?rates=${round.rates.id}&criteria=1" -> (BAD_REQUEST, "invalid_rate"),
            s"$vote?rates=${round.rates.id}" -> (NOT_FOUND, "not_found")
          )) { case (path, (expected, error)) => refused(app, c.jurors.head, c.id, POST, path, expected, error) }
        }
      }

    "answer a batch of tiles of a round of a missing contest 404 contest_not_found, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        val orphan = TestData.insertRound(Round(None, 1, Some("Orphan"), Missing, active = true))
        refused(app, c.root, c.id, GET, s"/gallery/round/${orphan.getId}/user/0/region/all/page/1/tiles", NOT_FOUND,
          "contest_not_found")
      }
    }

    "answer the large view with no round, asked for JSON, 404 no_round, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        refused(app, c.admin, c.id, GET, "/large/user/0/pageid/1", NOT_FOUND, "no_round",
          headers = Seq(ACCEPT -> "application/json"))
      }
    }

    "answer the large view of a missing round, asked for JSON, 404 round_not_found, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        refused(app, c.admin, c.id, GET, s"/large/round/$Missing/user/0/pageid/1", NOT_FOUND, "round_not_found",
          headers = Seq(ACCEPT -> "application/json"))
      }
    }

    "answer a batch, the region menu and the country menu of the contest's files of a missing round 404 round_not_found, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        forall(Seq("tiles", "regions", "countries")) { part =>
          refused(app, c.admin, c.id, GET, s"/contest/${c.id}/files/$part?round=$Missing", NOT_FOUND, "round_not_found")
        }
      }
    }
  }

  "a round's script requests" should {

    "answer the cut list of a missing round 404 round_not_found, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        refused(app, c.admin, c.id, POST, "/admin/rounds/cut-list", NOT_FOUND, "round_not_found",
          fields = Seq("contest" -> c.id.toString, "id" -> Missing.toString))
      }
    }

    "answer root's cut list of a form that names no contest 400 invalid, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        // an admin's is a denial (no contest to administer); root passes every contest's permission
        refused(app, c.root, c.id, POST, "/admin/rounds/cut-list", BAD_REQUEST, "invalid", fields = Seq("number" -> "2"))
      }
    }

    "answer the new files' count when Commons doesn't give the category filter's files 503 commons, with the message " +
      "and its reference, the failure logged with the line" in {
        val category = Unique.name("Category:Down")
        testDbAppFaking(Fakes.offline.withFailedCategories(category)) { app =>
          val c = phaseContest()
          val round =
            TestData.insertRound(Round(None, 1, Some("Filtered"), c.id, active = true, category = Some(category)))
          val (outcome, events) = LogCapture.ids(accounts = c.admin.id.toSeq).events("support.event") {
            refused(app, c.admin, c.id, GET, s"/admin/rounds/newfiles?id=${round.getId}", SERVICE_UNAVAILABLE, "commons",
              body = json => (json \ "message").asOpt[String] must beSome(not(beEmpty[String])))
          }
          outcome and (events.filter(_.getFormattedMessage.startsWith("json_error ")).map(e =>
            Option(e.getThrowableProxy).map(_.getClassName)) === Seq(
            Some(classOf[RoundDistributionHandler.CategoryFilesUnavailable].getName)))
        }
      }

    "answer the new files' count of a missing round 404 round_not_found, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        refused(app, c.admin, c.id, GET, s"/admin/rounds/newfiles?id=$Missing", NOT_FOUND, "round_not_found")
      }
    }

    "answer the statistics' counts of a missing round 404 round_not_found, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        refused(app, c.admin, c.id, GET, s"/roundstat/$Missing/counts", NOT_FOUND, "round_not_found")
      }
    }

    "answer the review's region menu of a missing round 404 round_not_found, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        refused(app, c.admin, c.id, GET, s"/admin/rounds/$Missing/files/regions", NOT_FOUND, "round_not_found")
      }
    }

    "answer the review's region menu of the Disqualified tab 404 not_found, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        val round = roundIn(c, Phase.Open)
        refused(app, c.admin, c.id, GET, s"/admin/rounds/${round.getId}/files/regions?tab=dq", NOT_FOUND, "not_found")
      }
    }

    "answer a batch of the review's tiles of a missing round 404 round_not_found, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        refused(app, c.admin, c.id, GET, s"/admin/rounds/$Missing/files/tiles", NOT_FOUND, "round_not_found")
      }
    }

    "answer the image cache's start and status of a missing round 404 round_not_found, with their references" in {
      testDbApp { app =>
        val c = phaseContest()
        refused(app, c.admin, c.id, POST, s"/contest/${c.id}/round/$Missing/images/cache/start", NOT_FOUND,
          "round_not_found") and
          refused(app, c.admin, c.id, GET, s"/contest/${c.id}/round/$Missing/images/cache/status", NOT_FOUND,
            "round_not_found")
      }
    }
  }

  "the other script requests" should {

    "answer a missing job's status 404 not_found, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        refused(app, c.admin, c.id, GET, s"/admin/jobs/$Missing", NOT_FOUND, "not_found")
      }
    }

    "answer root's source check of a missing contest 404 not_found, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        refused(app, c.root, c.id, GET, s"/contest/$Missing/importimages/source-identity?source=x", NOT_FOUND,
          "not_found")
      }
    }

    "answer root's account search in a missing contest 404 contest_not_found, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        refused(app, c.root, c.id, POST, s"/admin/users/search?contestId=$Missing", NOT_FOUND, "contest_not_found",
          fields = Seq("q" -> "x"))
      }
    }

    "answer a screen profile that is none 400 invalid_screen_profile, with its reference" in {
      testDbApp { app =>
        val c = phaseContest()
        refused(app, c.jurors.head, c.id, POST, "/screen-profile", BAD_REQUEST, "invalid_screen_profile",
          fields = Seq("density" -> "4", "width" -> "laptop"))
      }
    }
  }
}
