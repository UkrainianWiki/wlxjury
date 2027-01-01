package controllers
package account.members

import db.scalikejdbc.PoolTxRunner
import db.scalikejdbc.{PasswordUse, PlayTestDb, User}
import org.mockito.{ArgumentMatchersSugar, IdiomaticMockito}
import services.{SMTPOrWikiMail, UserService}
import testkit.AppSpec
import ua.org.wikimedia.wlx.jury.ContestJury

class UserControllerSpec extends AppSpec with PlayTestDb with IdiomaticMockito with ArgumentMatchersSugar {

  private val sender = User("Admin User", "email@server.com", None, contestId = None)

  "fill template" should {

    "fill contest info" in {
      testDbApp { implicit app =>
        val contest = ContestJury(name = "Wiki Loves Earth", year = 2016, country = "Ukraine", images = None, id = None)
        val template =
          "Organizing committee of {{ContestType}} {{ContestYear}} {{ContestCountry}} is glad to welcome you as a jury member\n" +
            "Please visit {{JuryToolLink}}\n" +
            "Regards, {{AdminName}}"
        val admin =
          new UserService(mock[SMTPOrWikiMail], app.configuration, passwords = PasswordUse.On, tx = PoolTxRunner,
            links = new RouteAccountLinks)
        val filled = admin.fillGreeting(template, contest, sender, sender)
        filled === "Organizing committee of Wiki Loves Earth 2016 Ukraine is glad to welcome you as a jury member\n" +
          "Please visit https://jury.wle.org.ua/\n" +
          "Regards, Admin User"
      }
    }
  }
}
