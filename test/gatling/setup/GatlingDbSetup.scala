package gatling.setup

import db.scalikejdbc._
import org.intracer.wmua.{CategoryLink, Image, Vote}
import org.scalawiki.wlx.dto.Monument
import scalikejdbc._
import services.PasswordHasher

import java.io.File
import scala.collection.mutable.ArrayBuffer
import scala.util.Random

case class GatlingFixtureData(
    port: Int,
    contestId: Long,
    roundBinaryId: Long,
    roundRatingId: Long,
    jurors: Seq[(Long, String, String)],     // (id, email, plainPassword)
    organizer: (Long, String, String),        // (id, email, plainPassword)
    imagePageIds: Seq[Long],
    regions: Seq[String],
    votingPairs: Seq[(Long, Long, Long, Int)], // (juryId, pageId, roundId, rate)
    extraOrganizers: Seq[(Long, String, String)] = Nil // external target: the contest's other organizers
)

object GatlingDbSetup {

  /** The fixture contest: WLM 2025 in Ukraine, whose files the fixture's are, without a
    * campaign, as production's contests are (contest 603): its regions and special
    * nominations are named as theirs.
    */
  val ContestName = "Wiki Loves Monuments"
  val ContestYear = 2025
  val ContestCountry = "Ukraine"

  /** The fixture's two rounds, found again by name in a restored dump (loadFromDb). */
  val BinaryRoundName = "Yes/No Round"
  val RatingRoundName = "Rating Round"

  /** The fixture contest's image category; every fixture image is in it. */
  val ImageCategory = "Category:Images from Wiki Loves Monuments 2025 in Ukraine"

  /** Reconstruct GatlingFixtureData from a restored DB without re-running the CSV load. */
  def loadFromDb(port: Int): GatlingFixtureData = {
    import scalikejdbc.AutoSession
    implicit val session: DBSession = AutoSession

    val contest = ContestJuryJdbc.findAll()
      .find(c => c.name == ContestName && c.year == ContestYear && c.country == ContestCountry)
      .getOrElse(throw new RuntimeException("Gatling contest not found — is the dump stale?"))
    val contestId = contest.id.get

    val rounds = Round.findAllBy(sqls.eq(Round.defaultAlias.contestId, contestId))
    val binaryRound = rounds.find(_.name.contains(BinaryRoundName))
      .getOrElse(throw new RuntimeException(s"$BinaryRoundName not found: is the dump stale?"))
    val ratingRound = rounds.find(_.name.contains(RatingRoundName))
      .getOrElse(throw new RuntimeException("Rating round not found"))

    // in creation order, as load returns them (juror1 first; by email juror10 sorts before juror2)
    val jurors = User.loadJurors(contestId)
      .sortBy(_.id)
      .map { u =>
        val email = u.email
        val idx   = email.replaceAll("juror(\\d+)@.*", "$1")
        (u.id.get, email, s"pass$idx")
      }

    val orgUser = User.findByContestAndRoles(contestId, Seq("admin")).headOption
      .getOrElse(throw new RuntimeException("Organizer not found"))
    val organizer = (orgUser.id.get, orgUser.email, "orgpass")

    val imagePageIds = sql"SELECT page_id FROM images"
      .map(_.long("page_id")).list()

    val regions = sql"SELECT DISTINCT adm0 FROM monument WHERE adm0 IS NOT NULL"
      .map(_.string("adm0")).list()

    // Split 50k evenly across both rounds so both are represented in votingPairs
    val votingPairs =
      (sql"""SELECT jury_id, page_id, round_id, rate FROM vote
             WHERE round_id = ${binaryRound.id.get} LIMIT 25000"""
        .map(rs => (rs.long("jury_id"), rs.long("page_id"), rs.long("round_id"), rs.int("rate")))
        .list() ++
       sql"""SELECT jury_id, page_id, round_id, rate FROM vote
             WHERE round_id = ${ratingRound.id.get} LIMIT 25000"""
        .map(rs => (rs.long("jury_id"), rs.long("page_id"), rs.long("round_id"), rs.int("rate")))
        .list())

    GatlingFixtureData(port = port, contestId = contestId,
      roundBinaryId = binaryRound.id.get, roundRatingId = ratingRound.id.get,
      jurors = jurors, organizer = organizer,
      imagePageIds = imagePageIds, regions = regions, votingPairs = votingPairs)
  }

  /** Organizer accounts organizer2..organizer(n+1) for the organizer flows' concurrent
    * sessions. Created after the dump is restored or saved, so they are neither part of
    * the dump nor of its cache key, and `loadFromDb` still finds the original organizer.
    */
  def ensureExtraOrganizers(contestId: Long, n: Int): Seq[(Long, String, String)] =
    (2 to n + 1).map { i =>
      val email = s"organizer$i@gatling.test"
      val pass  = s"orgpass$i"
      val user = User.findByEmail(email).headOption.getOrElse(
        User.create(fullname = s"Organizer $i", email = email, passwordHash = PasswordHasher.default.hash(pass),
                    roles = Set("admin"), contestId = Some(contestId)))
      (user.id.get, email, pass)
    }

  /** A round whose `round_image` counts are not complete: a full recount pending
    * (`counts_gen_done` behind `counts_gen`), files marked dirty, or rows whose stored counts
    * differ from their votes ([[RoundCounts.drift]]: `drifted` of them).
    */
  final case class UncountedRound(roundId: Long, state: Option[RoundCounts.State], drifted: Int)

  /** The rounds whose counts are not those of a full recount of their votes: what a dump of the
    * fixture must not hold, since a simulation's app would then recount a round while it is
    * measured. A plain read; meaningful while nothing votes (right after the load or a restore).
    */
  def uncountedRounds()(implicit session: DBSession = AutoSession): Seq[UncountedRound] =
    sql"SELECT id FROM round ORDER BY id".map(_.long(1)).list().flatMap { roundId =>
      val state   = RoundCounts.state(roundId)
      val drifted = RoundCounts.drift(roundId).size
      val clean   = state.forall(s => s.genDone >= s.gen && s.dirtyFiles == 0) && drifted == 0
      Option.unless(clean)(UncountedRound(roundId, state, drifted))
    }

  /** Builds the fixture in the app's database. `recompute` is the app's own round-count recompute
    * (`modules.RoundCountsTask`'s, whose timer runs beside the load), which recounts the rounds
    * after the inserts.
    */
  def load(port: Int, cfg: GatlingConfig.type, recompute: services.counts.RoundCountsRecompute): GatlingFixtureData = {
    val numUsers = cfg.users
    val fraction = cfg.jurorFraction
    val maxRate  = cfg.maxRate
    val rng      = new Random(42)

    // ── Entity creation (auto-commits individually; small row counts) ─────────
    // The contest's images come from its category, as in production: a first round
    // (no previous rounds) and the edit page's "new files" count load them from there.
    val categoryId = CategoryJdbc.findOrInsert(ImageCategory)
    val contest   = ContestJuryJdbc.create(id = None, name = ContestName, year = ContestYear, country = ContestCountry,
                                           categoryId = Some(categoryId),
                                           monumentIdTemplate = Some("Monument Ukraine"))
    val contestId = contest.id.get

    val jurors = (1 to numUsers).map { i =>
      val email    = s"juror$i@gatling.test"
      val password = s"pass$i"
      val user     = User.create(fullname = s"Juror $i", email = email,
                                 passwordHash = PasswordHasher.default.hash(password), roles = Set("jury"),
                                 contestId = Some(contestId))
      (user.id.get, email, password)
    }

    val orgEmail    = "organizer@gatling.test"
    val orgPassword = "orgpass"
    val orgUser     = User.create(fullname = "Organizer", email = orgEmail,
                                  passwordHash = PasswordHasher.default.hash(orgPassword), roles = Set("admin"),
                                  contestId = Some(contestId))
    val organizer   = (orgUser.id.get, orgEmail, orgPassword)

    val binaryRound = Round.create(Round(id = None, number = 1, name = Some(BinaryRoundName),
                                         contestId = contestId, rates = Round.binaryRound, active = true))
    val ratingRound = Round.create(Round(id = None, number = 2, name = Some(RatingRoundName),
                                         contestId = contestId,
                                         rates = Round.rateRounds.find(_.id == maxRate).getOrElse(Round.rateRounds.last),
                                         active = true))

    val jurorUsers = jurors.map { case (id, _, _) =>
      RoundUser(roundId = binaryRound.id.get, userId = id, role = "jury", active = true)
    }
    binaryRound.addUsers(jurorUsers)
    ratingRound.addUsers(jurorUsers)

    // ── Bulk inserts — wrapped in a single transaction with constraint checks disabled ──
    // Only batchInsert calls participate; entity creation above uses autoSession. The rows are
    // read from the CSVs and drawn a batch at a time, each batch inserted before the next is made,
    // so the fixture is never all in memory (it was about 0.5 GB of heap; plan
    // 2026-11-30-test-framework-evaluation.md §12). The same rows, ids and values as when it was:
    // the same batches in the same order, and the same random draws (insertVotes).
    val jurorIds = jurors.map(_._1).toVector
    val perFile  = math.round(jurorIds.length * fraction).toInt
    val rates: Seq[(Long, () => Int)] = Seq(
      binaryRound.id.get -> (() => if (rng.nextBoolean()) 1 else -1),
      ratingRound.id.get -> (() => rng.nextInt(maxRate) + 1)
    )

    val (imagePageIds, votingPairs) = DB.localTx { implicit session =>
      SQL("SET foreign_key_checks = 0").execute.apply()
      SQL("SET unique_checks = 0").execute.apply()

      testkit.CsvRows.eachWithHeaders(new File(MonumentsCsv)) { rows =>
        rows.map(monument).grouped(1000).foreach(batch => MonumentJdbc.batchInsertFresh(batch))
      }
      // each file's page id and monument id, in the CSV's order
      val files = testkit.CsvRows.eachWithHeaders(new File(ImagesCsv)) { rows =>
        val ids = Vector.newBuilder[(Long, Option[String])]
        rows.flatMap(image).grouped(1000).foreach { batch =>
          ImageJdbc.batchInsert(batch)
          ids ++= batch.map(img => img.pageId -> img.monumentId)
        }
        ids.result()
      }
      val pageIds = files.map(_._1)
      // CategoryLinkJdbc.addToCategory's rows, from the page ids alone
      pageIds.grouped(5000).foreach(batch => CategoryLinkJdbc.batchInsert(batch.map(CategoryLink(categoryId, _))))
      val pairs = insertVotes(pageIds, files.toMap, jurorIds, perFile, rng, rates)

      SQL("SET foreign_key_checks = 1").execute.apply()
      SQL("SET unique_checks = 1").execute.apply()
      (pageIds, pairs)
    }

    // round_image's counts (P2a, V89): the inserts marked both rounds dirty; recounted here, so
    // the dump is clean and a simulation's app starts with nothing to recount. With the app's own
    // recompute, not one of its own: the app's timer ticks meanwhile, and a recompute of its own
    // found the round a tick held busy (NOWAIT) and skipped it, so every dump had one round partly
    // counted. The timer's ticks and this pass are one RoundCountsRecompute, whose runOnce is
    // synchronized: no tick runs during the pass, and a recount a tick began goes on from where it
    // stopped. No deadlock: either thread takes the monitor outside any transaction, and a window's
    // locks are taken and given back inside it.
    val recounted = recompute.untilClean()
    println(s"[GatlingDbSetup] round counts: ${recounted.roundsRecounted} rounds, ${recounted.files} files")

    // Refresh optimizer statistics after bulk load so the first query uses correct plans.
    DB autoCommit { implicit session =>
      SQL("ANALYZE TABLE images, vote, round_image, monument, users, round, round_user").execute.apply()
    }

    // ── Regions query — runs after transaction commits ───────────────────────
    val regions = DB readOnly { implicit session =>
      sql"SELECT DISTINCT adm0 FROM monument WHERE adm0 IS NOT NULL"
        .map(_.string("adm0")).list()
    }

    GatlingFixtureData(port = port, contestId = contestId,
      roundBinaryId = binaryRound.id.get, roundRatingId = ratingRound.id.get,
      jurors = jurors, organizer = organizer,
      imagePageIds = imagePageIds, regions = regions, votingPairs = votingPairs)
  }

  private val MonumentsCsv = "data/wlm-ua-monuments.csv"
  private val ImagesCsv    = "data/wlm-UA-images-2025.csv"

  /** Votes per JDBC batch (db practices §3.5). */
  private val VoteBatch = 5000

  /** The simulations' voting pairs: this many of each round's first votes, interleaved. */
  private val PairsPerRound = 25000

  /** Inserts the votes of each round of `rates` (its id and the draw of a vote's rate), [[VoteBatch]]
    * at a time across the rounds, as they are drawn. The draws are those of the eager
    * for-comprehensions over all the votes that this replaced, in their order, so the seed gives the
    * same votes: per round, first a shuffle of the jurors for every file, then each chosen juror's
    * rate, file by file and juror by juror. Returns the voting pairs: the first [[PairsPerRound]] votes
    * of the two rounds, interleaved (binary, rating, binary, …).
    */
  private def insertVotes(pageIds: Vector[Long], monumentOf: Map[Long, Option[String]], jurorIds: Vector[Long],
                          perFile: Int, rng: Random, rates: Seq[(Long, () => Int)])(implicit
      session: DBSession): Seq[(Long, Long, Long, Int)] = {
    val batch = ArrayBuffer.empty[Vote]
    def flush(): Unit = if (batch.nonEmpty) {
      VoteJdbc.batchInsert(batch.toList)
      batch.clear()
    }
    val firstVotes = rates.map { case (roundId, rate) =>
      val chosen = pageIds.map(_ => rng.shuffle(jurorIds).take(perFile))
      val first  = Vector.newBuilder[Vote]
      var kept   = 0
      pageIds.iterator.zip(chosen.iterator).foreach { case (pageId, juryIds) =>
        juryIds.foreach { juryId =>
          val vote = Vote(pageId = pageId, juryId = juryId, roundId = roundId, rate = rate(),
                          monumentId = monumentOf.getOrElse(pageId, None))
          if (kept < PairsPerRound) {
            first += vote
            kept += 1
          }
          batch += vote
          if (batch.size == VoteBatch) flush()
        }
      }
      first.result()
    }
    flush()
    val binary = firstVotes.headOption.getOrElse(Vector.empty)
    val rating = firstVotes.drop(1).headOption.getOrElse(Vector.empty)
    binary.zip(rating).flatMap { case (b, r) => Seq(b, r) }.map(v => (v.juryId, v.pageId, v.roundId, v.rate))
  }

  private def monument(row: Map[String, String]): Monument =
    new Monument(
      id   = row("id"),
      name = row("name"),
      lat  = row.get("lat"),
      lon  = row.get("lon"),
      typ  = row.get("type"),
      year = row.get("year_of_construction"),
      city = row.get("municipality"),
      page = row("id")
    )

  /** The row's image, or none without a numeric page id. */
  private def image(row: Map[String, String]): Option[Image] =
    row.get("page_id").filter(_.nonEmpty).flatMap { pid =>
      scala.util.Try(pid.toLong).toOption.map { pageId =>
        Image(
          pageId     = pageId,
          title      = row.getOrElse("title", ""),
          url        = row.get("url").filter(_.nonEmpty),
          pageUrl    = row.get("page_url").filter(_.nonEmpty),
          width      = row.get("width").flatMap(s => scala.util.Try(s.toInt).toOption).getOrElse(0),
          height     = row.get("height").flatMap(s => scala.util.Try(s.toInt).toOption).getOrElse(0),
          monumentId = row.get("monument_id").filter(_.nonEmpty),
          author     = row.get("author").filter(_.nonEmpty),
          size       = row.get("size_bytes").flatMap(s => scala.util.Try(s.toInt).toOption),
          mime       = row.get("mime").filter(_.nonEmpty),
          mediaType  = row.get("media_type").filter(_.nonEmpty)
        )
      }
    }
}
