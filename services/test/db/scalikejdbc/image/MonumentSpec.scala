package db.scalikejdbc
package image

import org.scalawiki.wlx.dto.Monument
import scalikejdbc.DBSession
import testkit.ScopedRollbackDbSpec
import testkit.TestData
import testkit.Unique

class MonumentSpec extends ScopedRollbackDbSpec {

  private def monument(
      id: String,
      name: String = "Monument name",
      year: Option[String] = None,
      city: Option[String] = None,
      typ: Option[String] = None,
      subType: Option[String] = None
  ): Monument = new Monument(id = id, name = name, year = year, city = city,
    typ = typ, subType = subType, page = "Test")

  private def insert(ms: Monument*)(implicit session: DBSession): Unit =
    TestData.insertMonuments(ms.toSeq)

  private def find(id: String)(implicit session: DBSession): Option[Monument] =
    monumentDao.find(id)

  /** A monument id of the example's own, `01-<n>-0001` ([[Unique.next]]): the id is the monument table's key, and an
    * upsert of one another example holds waits for it.
    */
  private def newId(): String = s"01-${Unique.next()}-0001"

  // ── 1. Fresh insert ────────────────────────────────────────────────────────

  "batchInsert" should {

    "insert new monuments into an empty table" in AutoRollbackDb { implicit session =>
      val (id1, id2) = (newId(), newId())
      insert(monument(id1, name = "Castle"), monument(id2, name = "Bridge"))
      find(id1).map(_.name) must beSome("Castle")
      find(id2).map(_.name) must beSome("Bridge")
    }

    // ── 2. Upsert semantics ───────────────────────────────────────────────────

    "overwrite an existing monument when called again with the same id" in AutoRollbackDb { implicit session =>
      val id = newId()
      insert(monument(id, name = "Old name"))
      insert(monument(id, name = "New name"))
      find(id).map(_.name) must beSome("New name")
    }

    "update an optional field that was previously absent" in AutoRollbackDb { implicit session =>
      val id = newId()
      insert(monument(id, year = None))
      insert(monument(id, year = Some("1900")))
      find(id).flatMap(_.year) must beSome("1900")
    }

    // ── 3. Field truncation ────────────────────────────────────────────────────

    "truncate name longer than 512 characters" in AutoRollbackDb { implicit session =>
      val id = newId()
      insert(monument(id, name = "A" * 600))
      find(id).map(_.name.length) must beSome(512)
    }

    "not truncate name of exactly 512 characters" in AutoRollbackDb { implicit session =>
      val id = newId()
      insert(monument(id, name = "B" * 512))
      find(id).map(_.name.length) must beSome(512)
    }

    "truncate year longer than 255 characters" in AutoRollbackDb { implicit session =>
      val id = newId()
      insert(monument(id, year = Some("Y" * 300)))
      find(id).flatMap(_.year).map(_.length) must beSome(255)
    }

    "truncate city longer than 255 characters" in AutoRollbackDb { implicit session =>
      val id = newId()
      insert(monument(id, city = Some("C" * 300)))
      find(id).flatMap(_.city).map(_.length) must beSome(255)
    }

    "truncate typ longer than 255 characters" in AutoRollbackDb { implicit session =>
      val id = newId()
      insert(monument(id, typ = Some("T" * 300)))
      find(id).flatMap(_.typ).map(_.length) must beSome(255)
    }

    "truncate subType longer than 255 characters" in AutoRollbackDb { implicit session =>
      val id = newId()
      insert(monument(id, subType = Some("S" * 300)))
      find(id).flatMap(_.subType).map(_.length) must beSome(255)
    }
  }
}
