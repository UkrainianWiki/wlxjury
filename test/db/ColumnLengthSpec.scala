package db

import db.scalikejdbc.{ContestJuryJdbc, Round, SharedTestDb, User}
import org.specs2.mutable.Specification
import org.specs2.specification.BeforeAll
import _root_.scalikejdbc._

/** The limits the forms check a text against (controllers.ColumnLength) are the columns' lengths as migrated, in
  * characters of a utf8mb4 column: a migration that changes a column, or a constant written wrong, fails here.
  */
class ColumnLengthSpec extends Specification with BeforeAll {
  override def beforeAll(): Unit = SharedTestDb.init()

  /** (table, column) -> the constant the forms read. */
  private val limits: Seq[((String, String), Int)] = Seq(
    ("round", "name") -> Round.NameMaxLength,
    ("round", "track") -> Round.TrackMaxLength,
    ("contest_jury", "name") -> ContestJuryJdbc.NameMaxLength,
    ("contest_jury", "country") -> ContestJuryJdbc.CountryMaxLength,
    ("contest_jury", "images") -> ContestJuryJdbc.ImagesMaxLength,
    ("contest_jury", "monument_id_template") -> ContestJuryJdbc.MonumentIdTemplateMaxLength,
    ("contest_jury", "campaign") -> ContestJuryJdbc.CampaignMaxLength,
    ("users", "fullname") -> User.FullnameMaxLength,
    ("users", "email") -> User.EmailMaxLength,
    ("account_token", "email") -> User.EmailMaxLength
  )

  "each limit a form checks" should {
    "be its column's length, a utf8mb4 VARCHAR counted in characters" in {
      val columns = DB.readOnly { implicit s =>
        sql"""SELECT TABLE_NAME, COLUMN_NAME, DATA_TYPE, CHARACTER_SET_NAME, CHARACTER_MAXIMUM_LENGTH
              FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE()"""
          .map(rs => (rs.string(1), rs.string(2)) -> (rs.string(3), rs.stringOpt(4), rs.longOpt(5))).list()
      }.toMap
      limits.map { case (column, _) => column -> columns.get(column) } ===
        limits.map { case (column, limit) => column -> Some(("varchar", Some("utf8mb4"), Some(limit.toLong))) }
    }
  }
}
