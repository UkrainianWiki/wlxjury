package views

import play.api.i18n.Messages
import play.twirl.api.{Html, HtmlFormat}

/** A section of the user guide that the tool links to: a topic page of docs/user and an explicit
  * `<a id>` in it (empty: the page's top). A field's topic names its English label (`label`, a message key): the
  * guide's paragraph after the id says `**<label>**` (HelpLinksSpec, the help-link principle in docs/ui/practices.md
  * §4.4); a section's or a page's topic has none.
  */
final case class HelpTopic(page: String, anchor: String, label: Option[String] = None)

/** The tool's help links into the user guide (docs/plans/2026-11-26-help-links-and-guide-split.md
  * §4): one table, a topic key to its page and id. The URLs live only here: a view names a key
  * (`@snippets.helpLink("tracks")`), the link text is the message `help.more.<key>`, and the guide is
  * linked as of this build's version ([[Guide.url]]). `test/views/HelpLinksSpec` checks that each
  * page and id exists, that a field's paragraph names its label, that each key has its texts in every
  * language, and that the templates name only keys of this table.
  */
object HelpLinks {

  /** A field's topic: its page, its id and the message key of the label it explains. */
  private def field(page: String, anchor: String, label: String): HelpTopic = HelpTopic(page, anchor, Some(label))

  val topics: Map[String, HelpTopic] = Map(
    // admins: settings on the round and jurors forms
    "tracks"               -> field("tracks.md", "a-track-label", "round.track.label"),
    "round-directions"     -> field("round-create.md", "a-round-directions", "round.directions.label"),
    "coordinator-note"     -> field("round-create.md", "a-coordinator-note", "round.coordinator.note.label"),
    "round-deadline"       -> field("round-create.md", "a-round-deadline", "round.deadline.field"),
    "upload-dates"         -> field("round-files.md", "a-upload-dates", "round.upload.heading"),
    "categories"           -> field("round-files.md", "a-category-first", "category.only"),
    "category-second"      -> field("round-files.md", "a-category-second", "category.leave.out"),
    "category-options"     -> field("round-files.md", "a-category-options", "category.more"),
    "top-files"            -> field("round-files.md", "a-top-files", "top.images"),
    "top-files-binary"     -> field("round-files.md", "a-top-files-binary", "top.images.binary.order"),
    "score-rule"           -> field("scoring.md", "a-score-rule", "round.average.rule"),
    "distribution"         -> field("round-jurors.md", "a-file-distribution", "file.distribution"),
    "rating-type"          -> field("round-jurors.md", "a-rating-type", "round.vote.type"),
    "previous-rounds"      -> field("round-files.md", "a-previous-rounds", "previous.round"),
    "selected-by"          -> field("round-files.md", "a-selected-by", "selected.by.at.least.x.jurors"),
    "media-type"           -> field("round-files.md", "a-media-type", "media.type"),
    "regions"              -> field("round-files.md", "a-regions", "regions"),
    "min-size"             -> field("round-files.md", "a-min-size", "minimum.megapixels"),
    "special-nomination"   -> field("round-files.md", "a-special-nomination", "special.nomination"),
    "rejection-filter"     -> field("round-files.md", "a-rejection-filter", "rejected.by.mode"),
    "leave-out-rounds"     -> field("round-files.md", "a-leave-out-rounds-setting", "exclude.rounds"),
    "worst-mark"           -> field("scoring.md", "a-worst-mark", "round.worst.mark"),
    "criteria"             -> field("scoring.md", "a-criteria", "criteria"),
    "add-files"            -> field("round-files.md", "a-add-files", "add.files.list"),
    "file-source"          -> field("round-files.md", "a-file-source", "round.source.heading"),
    "file-list"            -> field("round-files.md", "a-file-list", "round.source.list.input"),
    "file-list-csv"        -> field("round-files.md", "a-file-list-csv", "round.source.csv.label"),
    "files-to-contest"     -> field("round-files.md", "a-files-to-contest", "round.to.contest"),
    "distribute-new-files" -> field("round-files-running.md", "a-distribute-new-files", "distribute.new.files"),
    // its label a choice of the number of files ("Also give out the N files waiting for a juror"): none to check
    "waiting-files"        -> HelpTopic("round-jurors.md", "a-waiting-files"),
    "apply-reason"         -> field("round-files-running.md", "a-apply-reason", "round.source.apply.reason"),
    "leave-out-conflicts"  -> field("conflicts.md", "a-leave-out-conflicts", "coi.exclude"),
    // admins: sections
    "create-round"         -> HelpTopic("round-create.md", "a-create-round"),
    "edit-round"           -> HelpTopic("round-create.md", "a-edit-round"),
    "setup-steps"          -> HelpTopic("round-create.md", "a-setup-steps"),
    // the round's header and menu (design D, step 3): one section for admins and organizers (its note o-round-menu)
    "round-menu"           -> HelpTopic("rounds.md", "a-round-menu"),
    "round-jurors"         -> field("round-jurors.md", "a-round-jurors", "jurors"),
    "choose-files"         -> HelpTopic("round-files.md", "a-choose-files"),
    "commons-category"     -> HelpTopic("round-files.md", "a-commons-category"),
    "file-list-lines"      -> HelpTopic("round-files.md", "a-file-list-lines"),
    // a running round's Which files on File rules (its own form since design D's step 5, part 2) and a preview's heading
    "edit-source"          -> HelpTopic("round-files-running.md", "a-edit-source"),
    "apply-source"         -> HelpTopic("round-files-running.md", "a-apply-source"),
    "apply-voted"          -> HelpTopic("round-files-running.md", "a-apply-voted"),
    "image-cache"          -> HelpTopic("contest-files.md", "a-image-cache"),
    "image-check"          -> HelpTopic("round-create.md", "a-image-check"),
    "review"               -> HelpTopic("round-review.md", "a-review"),
    "review-upload-dates"  -> HelpTopic("round-review.md", "a-review-upload-dates"),
    "rounds-list"          -> HelpTopic("rounds.md", "a-rounds-list"),
    "start-stop"           -> field("rounds.md", "a-start-stop", "active"),
    "distribution-job"     -> field("round-create.md", "a-distribution", "job.status"),
    "abandon-change"       -> field("round-files-running.md", "a-abandon-change", "round.membership.abandon"),
    "abandon-quorum"       -> field("round-jurors.md", "a-abandon-quorum", "round.membership.abandon"),
    "add-juror"            -> HelpTopic("round-jurors.md", "a-add-juror"),
    "reassign-juror"       -> HelpTopic("round-jurors.md", "a-reassign-juror"),
    "jurors-per-file"      -> HelpTopic("round-jurors.md", "a-jurors-per-file"),
    "pause-juror"          -> HelpTopic("round-jurors.md", "a-pause-juror"),
    // "Jurors and voting" of a round given out, and its Files for each juror line
    "jurors-and-voting"    -> HelpTopic("round-jurors.md", "a-jurors-and-voting"),
    "files-for-each-juror" -> HelpTopic("round-jurors.md", "a-files-for-each-juror"),
    "criteria-catalogue"   -> HelpTopic("scoring.md", "a-criteria-catalogue"),
    "disqualify"           -> field("conflicts.md", "a-disqualify", "coi.requalify.reason"),
    // admins: people
    "users"                -> HelpTopic("people.md", "a-users-page"),
    "roles"                -> field("accounts.md", "a-roles", "role"),
    "send-invitation"      -> field("people.md", "a-send-invitation", "invitation.send.email"),
    "find-account"         -> field("people.md", "a-find-account", "account.search.title"),
    "mass-import"          -> HelpTopic("people.md", "a-mass-import"),
    "add-from-contest"     -> HelpTopic("people.md", "a-add-from-contest"),
    "add-person"           -> HelpTopic("people.md", "a-add-person"),
    "remove-person"        -> HelpTopic("people.md", "a-remove-person"),
    "edit-person"          -> HelpTopic("editing-people.md", "a-edit-person"),
    "edit-send-invitation" -> field("editing-people.md", "a-edit-send-invitation", "invitation.send.email"),
    "set-password"         -> field("signing-in.md", "a-passwords", "password.set.by.admin"),
    "change-comment"       -> field("editing-people.md", "a-change-comment", "account.change.comment.field"),
    "duplicates"           -> HelpTopic("editing-people.md", "a-duplicates"),
    "join"                 -> HelpTopic("editing-people.md", "a-join"),
    "account-changes"      -> HelpTopic("editing-people.md", "a-account-changes"),
    "invitations"          -> HelpTopic("invitations.md", "a-pending"),
    "share-link"           -> HelpTopic("invitations.md", "a-share-link"),
    "greeting"             -> HelpTopic("invitations.md", "a-greeting"),
    // admins: the contest
    "import-files"         -> HelpTopic("contest-files.md", "a-import-files"),
    "contest-upload-period" -> HelpTopic("contest-files.md", "a-upload-period"),
    "contest-health"       -> HelpTopic("contest-files.md", "a-contest-health"),
    "series-admins"        -> HelpTopic("contest.md", "a-series-admins"),
    // organizers (and admins)
    "statistics"           -> HelpTopic("statistics.md", "o-statistics"),
    "round-changes"        -> HelpTopic("statistics.md", "o-round-changes"),
    "score"                -> HelpTopic("scoring.md", "o-score"),
    "round-info"           -> HelpTopic("rounds.md", "o-round-info"),
    "results"              -> HelpTopic("results.md", "o-results"),
    "by-rate"              -> HelpTopic("results.md", "o-by-rate"),
    "file-list-results"    -> HelpTopic("results.md", "o-file-list"),
    "round-entries"        -> HelpTopic("results.md", "o-round-entries"),
    "comments-report"      -> HelpTopic("comments.md", "o-comments-report"),
    "conflicts"            -> HelpTopic("conflicts.md", "o-conflicts-page"),
    "conflicts-in-round"   -> HelpTopic("conflicts.md", "o-conflicts-in-round"),
    "disqualified-files"   -> HelpTopic("conflicts.md", "o-disqualified-files"),
    "disqualify-history"   -> HelpTopic("conflicts.md", "o-disqualify-history"),
    "contest-files"        -> HelpTopic("contest-files.md", "o-contest-files"),
    "monuments"            -> HelpTopic("monuments-authors.md", "o-monuments"),
    "monument-search"      -> HelpTopic("monuments-authors.md", "o-monument-search"),
    "authors-list"         -> HelpTopic("monuments-authors.md", "o-authors-list"),
    // jurors: the gallery's Help, their contents page
    "guide"                -> HelpTopic("juror-guide.md", ""),
    // everyone: one's own profile (the edit page of one's own account)
    "own-profile"          -> HelpTopic("settings.md", "j-profile"),
    "appearance"           -> HelpTopic("settings.md", "j-theme"),
    // root
    "contest-settings"     -> HelpTopic("contest.md", "a-contest-settings"),
    "manage-series"        -> HelpTopic("root.md", "a-manage-series"),
    "series-rename"        -> HelpTopic("root.md", "a-series-rename"),
    "series-retire"        -> HelpTopic("root.md", "a-series-retire"),
    "series-assign"        -> HelpTopic("root.md", "a-series-assign"),
    "contest-series"       -> HelpTopic("root.md", "a-contest-series"),
    "contest-retire"       -> HelpTopic("root.md", "a-contest-retire"),
    "reuse-check"          -> HelpTopic("root.md", "a-reuse-check"),
    "make-root"            -> field("root.md", "a-make-root", "root.flag"),
    "api-tokens"           -> HelpTopic("signing-in.md", "a-api-tokens"),
    "normalize-authors"    -> HelpTopic("root.md", "a-normalize-authors"),
    "first-uploads"        -> HelpTopic("root.md", "a-first-uploads")
  )

  /** The message key of a topic's link text. */
  def messageKey(key: String): String = s"help.more.$key"

  /** The message key of the hidden words saying that the guide is in English. */
  val EnglishKey = "help.english"

  /** The topic's URL, as of this build's version; None for a key not in the table. */
  def url(key: String, version: String = Guide.version): Option[String] =
    topics.get(key).map(t => Guide.url(t.page, t.anchor, version))

  /** The link's content: its text, then " (guide in English)" for screen readers, and the mark of a
    * link that leaves the tool with its " (opens in a new tab)" ([[ExternalLinks.withMark]]): the
    * text's last character, the hidden words and the mark in one span that doesn't wrap.
    */
  def content(key: String, url: String)(implicit messages: Messages): Html = {
    val english = s"""<span class="visually-hidden"> (${HtmlFormat.escape(messages(EnglishKey)).body})</span>"""
    Html(ExternalLinks.withMark(HtmlFormat.escape(messages(messageKey(key))).body,
      english + views.html.snippets.externalMark(url).body))
  }
}
