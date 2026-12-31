package controllers

import db.scalikejdbc.{AuthorStats, ContestJuryJdbc, Round, RoundCriterion, TxRunner, User}
import modules.BlockingExecutionContext
import play.api.i18n.I18nSupport
import play.api.mvc.{ControllerComponents, EssentialAction, Result}
import scalikejdbc.DBSession
import services.GalleryService
import services.RoundLineage
import services.imports.StoredAuthors
import ua.org.wikimedia.wlx.jury.ContestJury
import ua.org.wikimedia.wlx.jury.Formatter
import views.RoundTabs

import java.text.Collator
import java.util.Locale
import javax.inject.Inject

/** The authors list: the distinct authors of a contest's files with their numbers of files,
  * each linking to the contest files page filtered to their files and to their Commons user
  * page; or of a round's files, to see how diverse its authors are, with the round's votes per
  * author once it has some ([[AuthorStats]]). Sortable by each column.
  *
  * For the contest's admins and organizers, and root ([[User.canViewAuthors]]): jurors get the
  * 403 page, as on the contest files page, since the files' authors are hidden from them. A
  * round of another contest, or none, is a 404.
  */
class AuthorsController @Inject() (
    cc: ControllerComponents,
    blocking: BlockingExecutionContext,
    tx: TxRunner
) extends SecuredController(cc)
    with I18nSupport {

  def list(contestId: Long, round: Option[Long], sort: Option[String]): EssentialAction =
    withAuthOn(blocking)(contestPermission(User.ADMIN_ROLES ++ User.ORG_COM_ROLES, Some(contestId), derived = true)) {
      user => implicit request =>
        // one read: the contest, its rounds and where the user sees the other jurors' votes, then, once the checks
        // allow it, the page's authors; the page is drawn after the read
        val page: () => Result = tx.read { implicit s =>
          val contest = ContestJuryJdbc.findById(contestId)
          val rounds = contest.fold(Seq.empty[Round])(_ => Round.findByContestIn(contestId))
          val visible = GalleryService.othersVotesVisibleIn(Secured.inContest(user, contestId), rounds)
          val chosen = round.map(id => rounds.find(_.id.contains(id)))
          (contest, chosen) match {
            case (None, _) =>
              () => NotFound(views.html.errorPage(Some(user), "error.title", "error.contest.not.found"))
            case (_, Some(None)) =>
              () => NotFound(views.html.errorPage(Some(user), "error.title", "error.round.not.found"))
            case (Some(c), _) if !user.canViewAuthors(c.getId) =>
              () => onUnAuthorized(user, request, Secured.Denial.contest(c.id, User.ADMIN_ROLES ++ User.ORG_COM_ROLES))
            // a round's authors with all the jurors' votes: not for a juror of the round (the
            // conflict-of-interest rule); the contest's authors (no round) show no votes
            case (Some(_), Some(Some(r))) if !r.id.exists(visible) =>
              () =>
                onUnAuthorized(user, request,
                  Secured.Denial.round(r, User.ADMIN_ROLES ++ User.ORG_COM_ROLES)
                    .copy(reason = Some(GalleryService.OtherUsersVotesReason)))
            case (Some(c), r) =>
              val authors = AuthorsPage.of(c, r.flatten, rounds, AuthorsPage.Sort.parse(sort))
              () => {
                val lineage = RoundLineage.of(rounds, c)
                val requested = RoundsFilter.fromRequest(request)
                val visibleTracks = visible.flatMap(lineage.keys.get)
                val filter = RoundsFilter.Default.withTrack(requested.track.filter(visibleTracks))
                  .withOrder(requested.order).withGroup(requested.group).withLineage(lineage)
                Ok(views.html.authors(user,
                  authors.copy(lineage = Some(lineage), filter = filter, allowedRounds = Some(visible))))
              }
          }
        }
        page()
    }
}

/** What the authors list shows: the contest's (or `round`'s) authors, sorted, and the files
  * without one; the round's votes per author if it has any.
  *
  * @param criteriaCount a criteria round's number of criteria, which its averages are per
  *                      criterion of ([[Round.perCriterion]]); 1 for another round
  */
final case class AuthorsPage(
    contest: ContestJury,
    round: Option[Round],
    rounds: Seq[Round],
    rows: Seq[AuthorStats.Row],
    withoutAuthor: Int,
    sort: AuthorsPage.Sort,
    criteriaCount: Int = 1,
    // the contest's tracks and the round tabs' track, order and grouping choices
    lineage: Option[RoundLineage.Lineage] = None,
    filter: RoundsFilter = RoundsFilter.Default,
    allowedRounds: Option[Set[Long]] = None
) {
  import AuthorsPage._

  /** All the files listed: those of the authors and those without one. */
  val files: Int = rows.map(_.files).sum + withoutAuthor

  /** The number of authors: their names as shown, so a value still stored as wiki markup
    * (`[[User:X|Y]]`, before the author normalization job) and the account it names are one.
    */
  def authors: Int = rows.flatMap(_.author).flatMap(a => StoredAuthors.shown(Some(a))).distinct.size

  /** The most files of one author, and the share of all the files they are. */
  def largest: Option[(Int, Double)] = rows.map(_.files).maxOption.map(n => n -> share(n, files))

  /** A yes/no round with votes: its columns approved, rejected by all, not voted and the
    * approval rate.
    */
  def binaryVotes: Boolean = round.exists(_.isBinary) && voted

  /** A rated round with votes: its columns rated, average, and ✗ where it [[showsWorst]]. */
  def ratedVotes: Boolean = round.exists(_.isRated) && voted

  /** A rated round that takes a ✗ ([[Round.takesWorstMark]]), or has one (given before the
    * option was turned off): its ✗ column.
    */
  def showsWorst: Boolean = ratedVotes && (round.exists(_.takesWorstMark) || rows.exists(_.worst > 0))

  /** Any of the round's files has a vote (not one yet to come). */
  private def voted: Boolean = rows.exists(_.rated > 0)

  /** The table's columns, in order: the author and their files; then a yes/no round's outcomes
    * and approval rate ([[binaryVotes]]), or a rated round's rated files, ✗ where it
    * [[showsWorst]], and average ([[ratedVotes]]). Computed once: the template reads it for
    * every row, and each of those rules scans the rows.
    */
  lazy val columns: Seq[Column] =
    Seq(Column.Name, Column.Files) ++
      (if (binaryVotes) Seq(Column.Approved, Column.RejectedByAll, Column.NotVoted, Column.Approval) else Nil) ++
      (if (ratedVotes) Seq(Column.Rated) ++ Option.when(showsWorst)(Column.Worst) :+ Column.Average else Nil)

  /** The average in stars of a row: per criterion in a criteria round, in stars of a half-star one. */
  def stars(row: AuthorStats.Row): Option[Double] =
    for (avg <- row.average; r <- round) yield r.copy(criteriaCount = criteriaCount).perCriterion(avg) / r.starUnits

  /** A row's average in stars with two decimals ([[stars]]), [[AuthorsPage.NoValue]] without one. */
  def average(row: AuthorStats.Row): String = stars(row).fold(NoValue)(s => Formatter.fmt.format(s))

  /** The list with another order: its URL. */
  def sortUrl(column: Column): String =
    filter.addTo(routes.AuthorsController.list(contest.getId, round.flatMap(_.id), Some(sort.toggled(column).param)).url)

  /** The list of another round (None: the contest's), in the same order, the tabs grouped alike. */
  def roundUrl(other: Option[Round]): String =
    filter.addTo(routes.AuthorsController.list(contest.getId, other.flatMap(_.id), Some(sort.param)).url)

  /** Rounds whose authors this viewer may open. */
  def visibleRounds: Seq[Round] = rounds.filter(r => allowedRounds.forall(ids => r.id.exists(ids)))

  /** Selecting a track follows the statistics page: choose a matching round, if any. */
  def filterUrl(next: RoundsFilter): String = {
    val target = round.map(r => next.statRound(r, visibleRounds))
    next.addTo(routes.AuthorsController.list(contest.getId, target.flatMap(_.id), Some(sort.param)).url)
  }

  /** The round tabs (snippets/roundTabs, as the round statistics'): grouped by track as chosen, else
    * where the contest shows tracks.
    */
  def tabs: RoundTabs = {
    val listed = filter.sort(visibleRounds.filter(r => filter.matches(r) || round.exists(_.id == r.id)))
    RoundTabs("authors-rounds", listed, round.flatMap(_.id), r => roundUrl(Some(r)),
      lineage, filter.grouped(lineage), outside = r => !filter.matches(r))
  }
}

object AuthorsPage {

  /** The page of the contest's authors, or the round's, read from the database ([[AuthorStats]],
    * the round's criteria) and laid out by [[from]].
    */
  def of(contest: ContestJury, round: Option[Round], rounds: Seq[Round], sort: Sort)(implicit
      session: DBSession): AuthorsPage = {
    val all = round.fold(contest.categoryId.fold(Seq.empty[AuthorStats.Row])(AuthorStats.ofCategory(_)))(
      AuthorStats.ofRound(_))
    val criteria = round.filter(_.hasCriteria).fold(1)(r => RoundCriterion.countOf(r.getId).max(1))
    from(contest, round, rounds, all, sort, criteria)
  }

  /** The page of the rows [[AuthorStats]] gives: the authors' rows in the order `sort`, the files
    * without an author counted apart.
    */
  def from(contest: ContestJury, round: Option[Round], rounds: Seq[Round], all: Seq[AuthorStats.Row], sort: Sort,
      criteriaCount: Int = 1): AuthorsPage = {
    // a value with markup that shows as nothing (`{{Unknown|author}}`) is no author either
    val (named, none) = all.partition(r => StoredAuthors.shown(r.author).nonEmpty)
    val page = AuthorsPage(contest, round, rounds, Nil, none.map(_.files).sum, sort, criteriaCount)
    page.copy(rows = sort.sorted(named, page))
  }

  /** A cell without a value: an approval rate without votes cast, an average without a rating. */
  val NoValue = "—"

  /** `n` of `of` in percent; 0 of none. */
  def share(n: Int, of: Int): Double = if (of == 0) 0.0 else n * 100.0 / of

  /** A percentage with one decimal in the language's number format: `8.5%`, `8,5%`. */
  def percent(value: Double, locale: Locale): String = String.format(locale, "%.1f%%", Double.box(value))

  /** A row's approval rate ([[percent]]), [[NoValue]] without one. */
  def approval(row: AuthorStats.Row, locale: Locale): String = row.approvalRate.fold(NoValue)(percent(_, locale))

  /** A column of the list, by which it can be sorted, and its parameter. */
  sealed abstract class Column(val param: String)

  object Column {
    case object Name extends Column("name")
    case object Files extends Column("files")
    case object Approved extends Column("approved")
    case object RejectedByAll extends Column("rejected")
    case object NotVoted extends Column("notvoted")
    case object Approval extends Column("approval")
    case object Rated extends Column("rated")
    case object Worst extends Column("worst")
    case object Average extends Column("average")

    val all: Seq[Column] = Seq(Name, Files, Approved, RejectedByAll, NotVoted, Approval, Rated, Worst, Average)
  }

  /** The list's order: a column, ascending or descending (`-` before the parameter). The vote
    * columns sort by the author's share of files (12 of 14 rejected before 30 of 100), then
    * their number; the approval rate and the average by their values, authors without one last
    * either way (ascending, the approval rate shows the authors rejected the most first); ties
    * by name.
    */
  final case class Sort(column: Column, descending: Boolean) {

    def param: String = (if (descending) "-" else "") + column.param

    /** Clicked on `other`: this column the other way; another column, a name A-Z, the approval
      * rate from the lowest (the authors rejected the most first), another number from the
      * highest.
      */
    def toggled(other: Column): Sort =
      if (other == column) copy(descending = !descending)
      else Sort(other, other != Column.Name && other != Column.Approval)

    def sorted(rows: Seq[AuthorStats.Row], page: AuthorsPage): Seq[AuthorStats.Row] = {
      val collator = Collator.getInstance(Locale.ROOT)
      val byName: Ordering[AuthorStats.Row] = new Ordering[AuthorStats.Row] {
        def compare(a: AuthorStats.Row, b: AuthorStats.Row): Int =
          collator.compare(a.author.getOrElse(""), b.author.getOrElse(""))
      }
      def byValue(value: AuthorStats.Row => Option[Double]): Ordering[AuthorStats.Row] =
        Ordering.by((r: AuthorStats.Row) => value(r).getOrElse(Double.NegativeInfinity))(Ordering.Double.TotalOrdering)
      def ofShare(count: AuthorStats.Row => Int): Ordering[AuthorStats.Row] =
        Ordering.by((r: AuthorStats.Row) => (share(count(r), r.files), count(r)))(
          Ordering.Tuple2(Ordering.Double.TotalOrdering, Ordering.Int))
      val key: Ordering[AuthorStats.Row] = column match {
        case Column.Name          => byName
        case Column.Files         => Ordering.by(_.files)
        case Column.Approved      => ofShare(_.approved)
        case Column.RejectedByAll => ofShare(_.rejectedByAll)
        case Column.NotVoted      => ofShare(_.notVoted)
        case Column.Rated         => ofShare(_.rated)
        case Column.Worst         => ofShare(_.worst)
        case Column.Approval      => byValue(_.approvalRate)
        case Column.Average       => byValue(page.stars)
      }
      val ordered = if (descending) key.reverse else key
      // ties by name, A-Z whichever way the column goes; without a rate or an average last either way
      val missing: AuthorStats.Row => Boolean = r =>
        column == Column.Average && r.average.isEmpty || column == Column.Approval && r.approvalRate.isEmpty
      rows.sorted(Ordering.by(missing).orElse(ordered).orElse(byName))
    }
  }

  object Sort {
    val Default: Sort = Sort(Column.Files, descending = true)

    /** `files`, `-files`, `name`, ...; the default for none or an unknown one. */
    def parse(param: Option[String]): Sort =
      param.map(_.trim).filter(_.nonEmpty).flatMap { p =>
        val descending = p.startsWith("-")
        Column.all.find(_.param == p.stripPrefix("-")).map(Sort(_, descending))
      }.getOrElse(Default)
  }
}
