package services.distribution

import org.specs2.mutable.Specification
import services.distribution.RoundQuorum.{Bucket, FileFacts, FilePlan, Reason}

/** The per-file rule and the preview's figures of a change of a round's jurors per file (R5,
  * docs/plans/2026-11-30-round-quorum.md §2, §4): pure functions, no database.
  */
class RoundQuorumPlanSpec extends Specification {

  private def f(rows: Int, rated: Int = 0, positive: Int = 0, partly: Int = 0, departed: Int = 0, held: Int = -1,
      blocked: Boolean = false, blockedAccounts: Int = 0) =
    FileFacts(rows, rated, positive, partly, departed, if (held < 0) rows else held,
      if (blockedAccounts > 0) blockedAccounts else if (blocked) 1 else 0)

  "the per-file rule, to fewer jurors (2 → 1)" should {
    "keep a file both jurors rated: above N" in {
      RoundQuorum.perFile(f(2, rated = 2, positive = 2), to = 1, eligible = 3) === FilePlan(above = true)
    }
    "remove the open row of a file one juror rated" in {
      RoundQuorum.perFile(f(2, rated = 1, positive = 1), 1, 3) === FilePlan(removed = 1)
    }
    "remove one of two open rows, a departed juror's first" in {
      RoundQuorum.perFile(f(2, departed = 1), 1, 3) === FilePlan(removed = 1, removedDeparted = 1)
    }
    "keep a partly rated criteria vote: it is never removed" in {
      RoundQuorum.perFile(f(2, partly = 2), 1, 3) === FilePlan(above = true)
    }
  }

  "the per-file rule, to more jurors (1 → 3)" should {
    "fill up to N from the eligible jurors without a row" in {
      RoundQuorum.perFile(f(1, held = 1), 3, eligible = 3) === FilePlan(added = 2)
    }
    "count a departed juror's open row toward coverage" in {
      // one row, a stopped juror's: not held by an eligible juror, so three eligible can take it, two are needed
      RoundQuorum.perFile(f(1, departed = 1, held = 0), 3, eligible = 3) === FilePlan(added = 2)
    }
    "leave a file short when its author is the only juror left: reason author" in {
      RoundQuorum.perFile(f(1, held = 1, blocked = true), 3, eligible = 3) === FilePlan(added = 1, short = Some(Reason.Author))
    }
    "count every juror account of the author as blocked: one person with two juror accounts" in {
      // four eligible, one holds it, the author has two juror accounts: one taker left, two needed
      RoundQuorum.perFile(f(1, held = 1, blockedAccounts = 2), 3, eligible = 4) ===
        FilePlan(added = 1, short = Some(Reason.Author))
    }
    "leave a file short for too few jurors when the author's block isn't what stops it" in {
      RoundQuorum.perFile(f(0, held = 0, blocked = true), 4, eligible = 2) === FilePlan(added = 1, short = Some(Reason.Jurors))
    }
    "give every missing eligible juror to N = 0, nothing removed" in {
      (RoundQuorum.perFile(f(2, held = 1), 0, eligible = 4) === FilePlan(added = 3)) and
        (RoundQuorum.perFile(f(5, held = 4, blocked = false), 0, eligible = 4) === FilePlan())
    }
    "trim from N = 0 to N as any trim" in {
      RoundQuorum.perFile(f(4, rated = 1, positive = 1), 2, eligible = 4) === FilePlan(removed = 2)
    }
  }

  "the preview's figures" should {
    "sum the buckets: files before and after, tasks, above, short and the Assigned rule's effects" in {
      val buckets = Seq(
        Bucket(f(2, rated = 2, positive = 2), 10), // above
        Bucket(f(2, rated = 1, positive = 1), 5), // trimmed, scored: Assigned average rises
        Bucket(f(2, departed = 1), 3), // trimmed, the departed juror's row
        Bucket(f(2, rated = 1), 2), // trimmed, rated with a ✗ only: no grade, its average stays 0
        Bucket(f(2, partly = 1), 4) // one open row removed, the partly rated one kept
      )
      val p = RoundQuorum.plan(buckets, from = 2, to = 1, eligible = 3)
      (p.files === 24L) and (p.before === Map(2 -> 24L)) and (p.after === Map(2 -> 10L, 1 -> 14L)) and
        (p.removed === 14L) and (p.removedDeparted === 3L) and (p.added === 0L) and
        (p.above === Map(2 -> 10L)) and (p.aboveFiles === 10L) and (p.shortFiles === 0L) and
        (p.trimmedScored === Some(5L)) and (p.filledScored === Some(0L)) and (p.partlyKept === 4L) and
        (p.openDeparted === 3L) and (p.uneven === 10L)
    }
    "count the filled files with a grade and the short ones by reason" in {
      val buckets = Seq(
        Bucket(f(1, rated = 1, positive = 1, held = 1), 7), // filled, scored: Assigned average falls until rated
        Bucket(f(1, held = 1, blocked = true), 2), // short: author
        Bucket(f(0, held = 0), 1)
      )
      val p = RoundQuorum.plan(buckets, from = 1, to = 3, eligible = 3)
      (p.added === 7L * 2 + 2L * 1 + 3L) and (p.filledScored === Some(7L)) and (p.short === Map(Reason.Author -> 2L)) and
        (p.after === Map(3 -> 8L, 2 -> 2L)) and (p.uneven === 2L) and (p.outcome === "19:0:0:0:2")
    }

    "count no file with a grade without the scores, a figure of the votes' values (review of 2026-12-10, finding 1)" in {
      val buckets = Seq(Bucket(f(2, rated = 1, positive = 1), 5), Bucket(f(1, rated = 1, positive = 1, held = 1), 7))
      val scored = RoundQuorum.plan(buckets, from = 2, to = 1, eligible = 3)
      val unscored = RoundQuorum.plan(buckets, from = 2, to = 1, eligible = 3, scores = false)
      (scored.trimmedScored === Some(5L)) and (unscored.trimmedScored === None) and (unscored.filledScored === None) and
        (unscored.copy(trimmedScored = scored.trimmedScored, filledScored = scored.filledScored) === scored)
    }

    "count uneven coverage to every juror (0) from the files' jurors afterwards: those its author lacks (review of #261)" in {
      // three eligible jurors: 6 files reach all three, 2 authored by one of them stay at two
      val authored = RoundQuorum.plan(Seq(Bucket(f(1, held = 1), 6), Bucket(f(1, held = 1, blocked = true), 2)),
        from = 1, to = 0, eligible = 3)
      val even = RoundQuorum.plan(Seq(Bucket(f(1, held = 1), 6), Bucket(f(2, held = 2), 2)), from = 1, to = 0, eligible = 3)
      (authored.after === Map(3 -> 6L, 2 -> 2L)) and (authored.uneven === 2L) and
        (even.after === Map(3 -> 8L)) and (even.uneven === 0L)
    }

    "count the files held by an eligible juror only aside: to every juror (0) they don't go to that juror (review of #295)" in {
      val aside = FileFacts(0, 0, 0, 0, 0, held = 2, blocked = 0, aside = 2)
      val p = RoundQuorum.plan(Seq(Bucket(f(2), 4), Bucket(aside, 1)), from = 2, to = 0, eligible = 2)
      (RoundQuorum.perFile(aside, 0, eligible = 2) === FilePlan()) and (p.heldAside === 1L) and
        (p.after === Map(2 -> 4L, 0 -> 1L)) and (p.added === 0L) and
        (RoundQuorum.plan(Seq(Bucket(f(2), 4)), from = 2, to = 0, eligible = 2).heldAside === 0L)
    }

    "size a trim window by the files' vote rows, one file at least (review of #261)" in {
      val files = Seq(1L -> 100, 2L -> 100, 3L -> 3, 4L -> 3)
      (RoundQuorum.trimWindow(files, 202) === Seq(1L, 2L)) and (RoundQuorum.trimWindow(files, 50) === Seq(1L)) and
        (RoundQuorum.trimWindow(files.drop(2), 2000) === Seq(3L, 4L)) and (RoundQuorum.trimWindow(Nil, 10) === Nil)
    }
  }
}
