# User stories

What each role does in the jury tool, one story per row, each with an ID that tests cite
([testing](practices.md) §9.4). Which tests show a story is **not** written here: it is generated
by `python scripts/story-coverage.py` (the CI job's summary, and `target/story-coverage.md`), so it
can't go stale. **Sources:** the [juror guide](../user/juror-guide.md), `conf/routes`, the
controllers, and the feature review of 2026-11-02 (plan
[`2026-11-04-story-coverage.md`](../plans/2026-11-04-story-coverage.md) §1.4–§1.6).

**IDs:** `<role>-<two digits>`: `J-` juror, `O-` organizer, `A-` admin, `R-` root, `S-` system or
security. An ID is never reused or renumbered: a story that no longer applies stays, with
*(retired)* in Notes, and no test may cite it. Gaps in the numbering are fine.

**A story** is a sentence about an outcome a user sees, not about code. It links the guide section
that describes it, or none (–). *Part:* in Notes says what the tests don't show yet; it stays until
a test shows the whole story, and makes the story "partly covered" in the matrix.

**Tags:** a browser test cites a story by its Playwright tag (`{ tag: '@J-21' }`), a Scala spec in
an example's or a block's name (`"a juror's own votes [J-27]" should`); see testing §9.4.

**Guides:** the organizer and admin stories above (O-*, A-*, R-*) still show "–" as their guide
section; their guides are now [organizer](../user/organizer-guide.md) (following the voting and
the results) and [admin](../user/admin-guide.md) (people, the contest and running the judging:
rounds, files, conflicts of interest), to be linked by anchor (`#o-…`, `#a-…`) when the catalogue
is next updated. The screenshot spec (`docs-screenshots.spec.js`) opens pages for images and tests
no story, so it carries no story tag.

**Not in this list yet:** the API tokens pages, readiness, the monuments pages. They are added when
a guide or a test needs them.

## Juror

| ID | Story | Guide section | Notes |
|---|---|---|---|
| J-01 | A juror accepts an invitation and sets a password | [Accepting your invitation](../user/signing-in.md#accepting-your-invitation) | |
| J-02 | A juror signs in with login and password | [Signing in with your password](../user/signing-in.md#signing-in-with-your-password) | |
| J-03 | A wrong password keeps the login page, with its error | [Signing in with your password](../user/signing-in.md#signing-in-with-your-password) | |
| J-04 | A juror signs in with Wikimedia or Google | [Signing in with Wikimedia or Google](../user/signing-in.md#signing-in-with-wikimedia-or-google) | |
| J-05 | A juror whose wiki name has several accounts chooses one | [When one wiki name has several jury accounts](../user/signing-in.md#when-one-wiki-name-has-several-jury-accounts) | |
| J-06 | A juror signs out from the user menu | [Signing out](../user/signing-in.md#signing-out) | also "sign out everywhere" |
| J-07 | A signed-out juror opening a page signs in and comes back to it | [When you are signed out](../user/troubleshooting.md#when-you-are-signed-out) | browser: the `returnTo` redirect only |
| J-08 | After signing in, the first open round's gallery opens (in a newer contest of the juror's if the current one has none, never an older one), or "No round configured yet" with Sign out, no link back to the start page | [What you see after signing in](../user/juror-rounds.md#what-you-see-after-signing-in) | *Part:* only the page without an active round |
| J-09 | A juror in several open rounds switches round from the round menu | [What you see after signing in](../user/juror-rounds.md#what-you-see-after-signing-in) | |
| J-10 | A round being prepared, stopped or paused for the juror is not shown | [Rounds you don't see](../user/juror-rounds.md#rounds-you-dont-see) | |
| J-11 | A juror in several contests switches contest from the contest menu (juror-only contests without an open round left out), or by a link | [Taking part in several contests](../user/juror-rounds.md#taking-part-in-several-contests) | |
| J-12 | The gallery's votes menu (all, unrated, selected, rejected) shows its files and counts, the region kept | [The votes menu](../user/juror-gallery.md#the-votes-menu) | browser: the page tour opens the galleries and the menu, `navbar.spec.js` uses it by keyboard |
| J-13 | A juror sorts the gallery | [Sorting your files](../user/juror-gallery.md#sorting-your-files) | |
| J-14 | A juror filters the gallery by region | [Showing one region's files](../user/juror-gallery.md#showing-one-regions-files) | |
| J-15 | A juror pages through the gallery | [The pager](../user/juror-gallery.md#the-pager) | |
| J-16 | A juror selects or rejects a file in a yes/no round's gallery | [Voting in a yes/no round's gallery](../user/juror-gallery.md#voting-in-a-yesno-rounds-gallery) | |
| J-17 | A juror rates a file in a rated round's gallery | [Rating in a rated round's gallery](../user/juror-gallery.md#rating-in-a-rated-rounds-gallery) | |
| J-18 | A file deleted, missing or renamed on Commons is shown as such, or under its new name | [Deleted or missing files](../user/juror-gallery.md#deleted-or-missing-files) | deleted files are `images.deleted_at`, not a `selection_deleted` table (plan §1.6) |
| J-19 | A juror opens a file in the large view from the gallery and Esc returns to its page | [Opening a file in the large view](../user/juror-large-view.md#opening-a-file-in-the-large-view) | *Part:* no test opens it from a tile or presses Esc; the browser tests open it by URL |
| J-20 | A juror votes in the large view by its buttons or stars | [Voting in the large view](../user/juror-large-view.md#voting-in-the-large-view) | |
| J-21 | A juror votes in the large view by key (Space, Delete, digits) | [Keyboard shortcuts in the large view](../user/juror-large-view.md#keyboard-shortcuts-in-the-large-view) | |
| J-22 | A juror moves between files by key (arrows, Page Up/Down, Home, End) | [Keyboard shortcuts in the large view](../user/juror-large-view.md#keyboard-shortcuts-in-the-large-view) | |
| J-23 | A juror rates a file by criteria | [Rating by criteria](../user/juror-large-view.md#rating-by-criteria) | |
| J-24 | Back after a vote shows the stored vote | [Going back after a vote](../user/juror-large-view.md#going-back-after-a-vote) | Chromium: U23 asserted instead (testing §10.3); Safari manual |
| J-25 | A juror comments on a file; others in the contest see it | [Comments on a file](../user/juror-large-view.md#comments-on-a-file) | |
| J-26 | A comments-only round takes comments, no votes | [Comments-only rounds](../user/juror-rounds.md#comments-only-rounds) | *Part:* the refused votes only |
| J-27 | A juror sees only their own votes; another juror's are refused | [Your own votes only](../user/juror-visibility.md#your-own-votes-only) | |
| J-28 | In a round that allows it, a juror gets the organizers' view | [Your own votes only](../user/juror-visibility.md#your-own-votes-only) | *(retired)* 26.11: the legacy `jury_org_view` flag is ignored; jurors get only their own votes (J-27) |
| J-29 | A disqualified file leaves the juror's list; requalified, it returns with the vote | [Disqualified files](../user/juror-visibility.md#disqualified-files) | |
| J-30 | A juror picks light, dark or system theme, shown from the first frame | [Light, dark or system theme](../user/settings.md#light-dark-or-system-theme) | |
| J-31 | A juror changes the interface language | [Interface language](../user/settings.md#interface-language) | |
| J-32 | A juror opens their profile and links a Wikimedia account | [Your profile](../user/settings.md#your-profile) | browser: the page tour opens the profile only |
| J-33 | The large view's side sections stay as the juror left them | – | *Part:* the first frame is `fixme` (U18, UI practices §9) |
| J-34 | An expired page or token says to reload | ["This page has expired or you were signed out"](../user/troubleshooting.md#this-page-has-expired-or-you-were-signed-out) | |
| J-35 | "Access denied" shows a reference and a way to sign in as another account | ["Access denied" and its reference](../user/troubleshooting.md#access-denied-and-its-reference) | |
| J-36 | A juror changes an earlier vote from the Selected, Rejected or Rated choice | [The votes menu](../user/juror-gallery.md#the-votes-menu) | *Part:* no test changes a vote from the Selected, Rejected or Rated choice; the browser changes one from the first tab, the Scala specs one voted out of a filtered list |
| J-37 | The large view shows the file's resolution, monument and Commons link; a video plays | [Opening a file in the large view](../user/juror-large-view.md#opening-a-file-in-the-large-view) | browser: the page tour opens it only |
| J-38 | In a rated round with the worst mark, a juror gives a file ✗ and clears a vote apart, by the buttons, the tile and the keys (Delete, Backspace) | [Rated rounds (stars)](../user/juror-rounds.md#rated-rounds-stars) | *Part:* no browser test yet; Jest (`worst-mark.test.js`) and the Scala specs |
| J-39 | A juror sees the round's directions and its informational deadline (a date, the same for everyone) behind a Directions button in the gallery's top bar and the large view's row of buttons, the button marked with a dot until the juror has opened them, again when they change; voting stays open after the deadline | [The round's directions and deadline](../user/juror-gallery.md#the-rounds-directions-and-deadline) | never the coordinator note (O-09) |

## Organizer

| ID | Story | Guide section | Notes |
|---|---|---|---|
| O-01 | An organizer opens a round's statistics, a row per juror | – | |
| O-02 | An organizer lists a round's results of all jurors (rank, average) as gallery, by rate or file list | – | |
| O-03 | An organizer views one juror's votes from the juror menu | – | browser: the bar and its pager stay on one line at 1280 and 1700 px in Ukrainian (`navbar.spec.js`) |
| O-04 | An organizer reads a criteria round's results | – | |
| O-05 | An organizer exports a round's results as CSV | – | |
| O-06 | An organizer signs in with login and password | – | |
| O-07 | An organizer narrows and orders the round statistics' row of rounds by status (all, active, not active), type (all, yes/no, rated) and order (oldest, newest, active first), kept in the URL and when switching round; a choice that leaves out the round shown opens the first round it lists in its order (none: stays, with a note), a round opened outside the filter shown selected with a dashed outline; each round's type icons before its name, coloured if active, grey if not, lined up, also in the galleries' round menu, which scrolls inside itself | [organizer guide](../user/statistics.md#where-to-start) | the same menus as the Rounds page (A-28) |
| O-08 | An organizer reads all the jurors' votes on a file in the large view: each juror's rank number in the window, the score once with its denominator under it (the sum in a round scored by the sum, the points in a half-star round), the full resolution opening in a new tab | – | browser: `large-side.spec.js` |
| O-09 | An organizer (or admin) sees a round's coordinator note with its directions and deadline on the round's statistics and review pages, in its galleries and large view; a juror never sees the note | [Directions, coordinator note and deadline](../user/round-create.md#directions-coordinator-note-and-deadline) | |
| O-10 | An organizer (or admin) downloads a round's files as CSV from its review page: each file by its Commons page id and title, with a filename column, its status, how and when it was added, the round's source and the file's list line and status, and its disqualification's reason and time; no votes; cells guarded against formulas; the file uploads as another round's file list and takes its files with status `in`, the others listed in the line report as not taken, with why | [The round's files as CSV](../user/results.md#the-rounds-files-as-csv) | a juror, another contest's admin and the signed out get none (`RoundListCsvSpec`) |
| O-11 | An organizer opens a running round's latest change of source and filters from its review page (previewed, applied, failed or cancelled) and reads its preview without the apply form or "Edit source and filters…"; not a juror of the open round | [Changing the files of a running round](../user/round-files-running.md#changing-the-files-of-a-running-round) | `RoundSourceApplySpec` |
| O-12 | An organizer (or admin) opens a round's info page from its statistics or review page: the round's settings read only, grouped as the round form (round, about the round, files, conflicts of interest, rating, jurors), with links to its statistics and review page; an organizer sees no Edit link; a juror, an inactive member and another contest's member are refused | [A round's info page](../user/rounds.md#a-rounds-info-page) | `RoundInfoPageSpec` |

## Admin

| ID | Story | Guide section | Notes |
|---|---|---|---|
| A-01 | An admin creates a round; it stays hidden until its files are distributed | – | *Part:* no request-level test of the hidden round (that is `RoundDistributionJobSpec`, a service spec) |
| A-02 | An admin edits a round; Cancel saves nothing | – | |
| A-03 | An admin starts, stops and sets the current round | – | *Part:* setting the current round only; start and stop in `StartStopViewSpec`, a view spec |
| A-04 | An admin adds a juror to a round, reassigns a juror's unrated files and pauses one, on the round's **Jurors and voting**: each change previewed in its section, then confirmed or cancelled there; the statistics show the jurors with Pause/Resume as on that page, and none of these changes | [Adding a juror to a round](../user/round-jurors.md#adding-a-juror-to-a-round) | *Part:* the tests that cite it check the statistics (none of the changes, their link to the page), the add's section on the page and a reassign opened by its address, read only (in the browser a confirm would change the round the other tests vote in); the review test confirms a reassign in a round of its own without citing it; the other confirms are in `RoundJurorsPageSpec` and `RoundJurorsAuthorizationSpec`, which don't cite it |
| A-05 | An admin distributes a contest's new files to a round | – | *Part:* the new files' count only; the distribution in service specs |
| A-06 | An admin follows a job's progress, cancels or retries it | – | *Part:* a failed job's status and the job endpoints' access |
| A-07 | An admin adds, mass-imports or invites users, reinvites, cancels an invitation, writes to them on Commons | – | browser: the page tour opens the users page only |
| A-08 | An admin changes a user's role or wiki account, or sets their password | – | mailing a reset link and ending sessions are root's (R-05) |
| A-09 | An admin imports files from a Commons category, template or page, or a pasted list, and caches them | – | *Part:* the import job's start; the sources in `AppendImagesSpec`, a service spec |
| A-10 | An admin reviews conflicts of interest, disqualifies and requalifies in a stopped round | – | |
| A-11 | An admin checks a round's files for deleted or missing ones | – | |
| A-12 | An admin browses the contest's files, its "Deleted on Commons" tab and a file's page | – | |
| A-13 | An admin updates the files' monument ids and the monument lists | – | *Part:* the template and the offer only; the update in `AppendImagesSpec` |
| A-14 | An admin adds a pasted list of files to an existing round, whatever its filters | – | |
| A-15 | A double submit of the new round form makes one round; Back after saving it opens the saved round's Edit page, never the stale form | – | |
| A-16 | An admin makes the next round from earlier results: selected by at least, minimum average, top N, several rounds merged | – | the form's choices in view specs (`TopBinaryOrderChoiceSpec` …), the selection in service specs |
| A-17 | An admin edits the contest's greeting, previewed per member; a new account gets it by mail | – | *Part:* saving it only |
| A-18 | An admin signs in with login and password | – | |
| A-19 | An admin creates a link to share for an invitation or a password reset, copies it once, and sees whether it was used, expired or revoked; only for accounts that are theirs alone | – | |
| A-20 | An admin exports the thumbnail URLs of the contest's or a round's files | – | |
| A-21 | An admin reviews a new round's images before distribution: creates it without jurors ("Save and find matching files", setup steps 1–3), checks each country's or region's count, re-applies its filters, comments on a file, picks its jurors on the jurors form and distributes it | [Reviewing a round's images](../user/round-review.md#reviewing-a-rounds-files), [Choosing the jurors](../user/round-jurors.md#choosing-the-jurors) | *Part:* the country counts (an international contest), disqualify / put back and the D18 warning in service and controller specs only (`ReviewPlacesJurorsFormSpec` …) |
| A-22 | An admin finds an existing account by a part of its name or wiki account, or its whole email (masked outside their contests), and adds it to the contest | [admin guide](../user/people.md#finding-an-existing-account) | |
| A-23 | An admin whose Edit user save is refused because another account has the wiki account sees that account (masked outside their contests, counts within them), keeps them separate, or adds that account to the contest instead | [admin guide](../user/editing-people.md#a-wiki-account-another-account-has) | |
| A-24 | An admin lists the contest's possible duplicate accounts (the same wiki account, or a verified email on another account's sign-in; masked outside their contests) and keeps accounts separate, for good | [admin guide](../user/editing-people.md#possible-duplicate-accounts) | Keep separate only where they administer every contest of the accounts |
| A-25 | An admin (an admin account: root) retires an empty duplicate account they are editing while adding the account that has its wiki account instead (opt-in; refused, with the reason, for an account with votes, rounds, comments, a linked sign-in or an API token, or while a round of its contests is getting its files or a new juror); it never signs in again, its address is freed and it is listed nowhere | [admin guide](../user/editing-people.md#a-wiki-account-another-account-has) | the browser test runs as root in a contest of its own (no other test's round job there) |
| A-26 | An admin of every contest of both accounts (or root) joins two accounts of one person: chooses the account to keep (nothing preselected; only one whose owner proved its email, where one has it), checks the preview (contests and roles, rounds, votes, merged assignments, collisions, the conflict-of-interest change, sign-ins unlinked), and runs the join; any vote of both accounts on one file in one round refuses it; the other account is retired; Cancel only before the first round moves, Retry after a failure | [admin guide](../user/editing-people.md#joining-two-accounts) | no mail unless ticked; the browser test runs as root in a contest of its own (no other test's round job there) |
| A-27 | An admin adds a person by a wiki account nobody verified: picks the account they mean from those that have it (by name only, none preselected), confirms it is the person, and it is added as the search adds it; an import only counts such rows | [admin guide](../user/people.md#a-wiki-account-nobody-verified) | the confirmation is required on the server (`WikiConfirmSpec`) |
| A-28 | An admin filters the Rounds page by status (all, active, not active) and type (all, yes/no, rated) and orders it (oldest first, newest first, active first), with counts; the choice stays in the URL, on the links to a round's statistics and back, after Start/Stop and through the round form; each round's type icons before its name (coloured if active, grey if not; the Type menu a legend of them), an inactive row is grey with its links | [admin guide](../user/rounds.md#the-rounds-list) | a juror or an organizer sees no other round than before (`RoundsFilterSpec`) |
| A-29 | An admin opens the contest health page (from the contest files page, `/contest/:id/images`; no longer from the Rounds page, 2026-12-01) and sees each check's result and hint: the contest against its import sources, files by country and in none, the import jobs, source names, empty or tiny rounds with their sources, filters and distribution numbers, a round of every file, rounds stuck being created or frozen, no round open to jurors; the import form warns, never refuses, when a source names another contest type, year or country | – | root too; an organizer, a juror, an inactive or board member and another contest's admin are refused (`ContestHealthPageSpec`, `ImportIdentityWarningSpec`) |
| A-30 | An admin adds people from another contest they administer (root: any): picks the contest, sees its members (none ticked, each with their role there, addresses as the search shows them; members already can't be ticked, accounts known only by a wiki account nobody verified can), ticks some, and they join or are invited, each with a notice in the tool, no mail unless ticked; one without an email or a password needs a shared link | [admin guide](../user/people.md#adding-people-from-another-of-your-contests) | the server checks each id against the source contest (`AddFromContestSpec`) |
| A-31 | An admin chooses where a new round's files come from (all contest files, a category within them, earlier rounds, or a list of file names that may include Commons files outside the contest); a list round takes exactly its eligible listed files, and its lines and files, with those not eligible or not found, are browsable | [admin guide](../user/round-files.md#choosing-the-file-source) | *Part:* no browser test yet (the list is looked up on Commons by the fill: the browser fixture has no Commons stub for it); `RoundSourceCheckSpec` |
| A-32 | An admin sets a round's directions for jurors, coordinator note and informational deadline on its jurors form while the round is set up (saved with Distribute), and on its **Jurors and voting** page once it is given out, also while its jurors vote (one Save for the three, saved at once, the round left open, the change in the round's change log with who and the old and new values); the round form of a round given out links that page in their place and leaves them as stored, with a warning when a stale form posted others; plain text up to 2,000 characters, the deadline a date | [Directions, coordinator note and deadline](../user/round-create.md#directions-coordinator-note-and-deadline) | an organizer, a juror, another contest's admin, an inactive member and the signed out are refused (`RoundDetailsSpec`, `RoundJurorsPageSpec`) |
| A-33 | An admin sets the contest's upload period (a first and a last day, both included) and its timezone on the contest's files page; contests without one keep none, a saved round keeps the window it applied | [The upload period](../user/contest-files.md#the-upload-period) | another contest's admin, an organizer, a juror and the signed out are refused, without the CSRF token too (`UploadPeriodSpec`) |
| A-34 | An admin gives a round an upload-date rule (none, the contest's upload dates or a custom range, read in the contest's timezone): only files first uploaded within the dates are taken, whatever their source; files uploaded before or after the dates, those of the round's source whose upload time is not checked yet, and those with no upload time on Commons are counted apart on the review page and in a list's statuses; a later search for files asks Commons again about the source's files not checked yet (not about extra files, nor files with no time on Commons); Count new files and the cut list say how many candidates are not checked yet, and a top N with dates is refused while it ranks some, naming them, unless saved anyway (the search for files then ranks again, stopping with the tie's message if the cut falls inside a tie) | [Taking files by upload date](../user/round-files.md#taking-files-by-upload-date) | the boundaries, a summer time change and another timezone (`UploadWindowSpec`); count, fill and re-apply agree (`RoundUploadDatesSpec`) |
| A-35 | An admin uploads a CSV file of up to 10 MB and 100,000 rows as a round's file list (a filename column with an optional file_id, comma, semicolon or tab separated, quoted cells, a BOM; or one name or Commons link per line): each row is a line numbered as its row, checked as typed lines are (found, renamed, duplicate, missing, unreadable, not eligible and the upload-date statuses); a file_id Commons disagrees with is reported, not taken; a file that isn't UTF-8, has no filename column, can't be parsed or comes with a typed list is refused with its reason; the list's lines download as CSV | [Choosing the file source](../user/round-files.md#choosing-the-file-source) | the release's filters: the CSRF token in the multipart body, 413 over 10 MB (or a pasted list over 2 MB, saying to upload a CSV) (`RoundListCsvSpec`); no browser test yet |
| A-36 | An admin ticks "Also add these files to the contest's files" beside a round's file list or its extra files (unticked by default): the outside files the round takes join the contest's files, so a round of all contest files counts them as new; unticked they stay the round's; a contest whose files are a category another contest shares gets none, said on the review page; the change log records the choice | [Choosing the file source](../user/round-files.md#choosing-the-file-source) | an organizer, a juror and another contest's admin are refused (`RoundListCsvSpec`) |
| A-37 | An admin (or root) changes a distributed round's source and filters with "Edit source and filters…" on its review page or round form: previews the change (files added, leaving with no votes, leaving voted with their cast votes, unchanged, conflicts of interest, exceptions, upload time not checked), then applies it with a reason and, when voted files no longer match, keeps or disqualifies them (nothing preselected), warned about the rounds taking its files or leaving them out and the effect on results; the round is paused while the job runs, the files without votes leave, and the preview page shows what it did; an out-of-date preview offers "Preview again" | [Changing the files of a running round](../user/round-files-running.md#changing-the-files-of-a-running-round) | another contest's admin, an organizer, a juror, an admin who is a juror of the open round, an inactive member, a series-derived admin without reach and the signed out are refused, without the CSRF token too; every refusal writes nothing (`RoundSourceApplySpec`); the job itself in `RoundMembershipHandlerSpec` |
| A-38 | An admin changes a running or stopped round's jurors per file: previews the files by jurors before and after, the tasks added and removed, the files above or short of the new number (never given to their author), files set aside, paused jurors' open tasks, the later rounds and the effect on each scoring rule, then confirms, in the Jurors per file section of **Jurors and voting**; rated votes are never removed; an organizer sees the number on the statistics only, as text, as the admins do there | [Changing the jurors per file](../user/round-jurors.md#changing-the-jurors-per-file) | the job in `RoundQuorumJobSpec` and the figures in `RoundQuorumPlanSpec` (service specs) |
| A-39 | An admin chooses **Commons category (all its files)** as a round's file source, labelled apart from **Category within contest files**: the round takes every file directly in the category on Commons, also files outside the contest's, each checked by the round's filters, upload dates and conflicts of interest as a file list's line; step 2 lists them by status; with **Also add these files to the contest's files** ticked (unticked by default) the outside files join the contest's files; **Distribute new files** reads the category again; an empty category or one over 100,000 files stops the search with a message | [Choosing the file source](../user/round-files.md#choosing-the-file-source) | an organizer, a juror, another contest's admin, an inactive member and the signed out are refused; no CSRF token, nothing saved (`CommonsCategorySourceSpec`, `CommonsCategoryIntakeSpec`); no browser test yet |
| A-40 | An admin (or root) opens a round's info page from the round's name on the Rounds page (the pencil stays **Edit round**), from its statistics, review page or round form, and goes from each group to the place that changes it now: the round form at the field (the name, conflicts of interest, the rating), the round form's filters while the round is being set up or **Edit source and filters…** once distributed, the jurors form (the directions and the jurors) while the round is set up, **Jurors and voting** once it is given out (its directions, its jurors, and **Change…** to its jurors per file, for admins only); or reads why it can't change now (a change half applied, an admin who is a juror of the open round) | [A round's info page](../user/rounds.md#a-rounds-info-page) | a series admin with derived Admin gets the links, with derived Organizer not (`SeriesAdminAuthorizationSpec`); browser: the page tour (`pages.spec.js`) and the Rounds page's name link (`rounds-filter.spec.js`) |

## Root

| ID | Story | Guide section | Notes |
|---|---|---|---|
| R-01 | Root opens the contests page, creates a contest or imports contests from Commons | – | *Part:* opening the page only |
| R-02 | First-run setup creates the root account | – | |
| R-03 | Root lists all users across contests and makes an account root | – | *Part:* making an account root only |
| R-04 | Root signs in with login and password | – | |
| R-05 | Root mails a reset-password link to an account, or ends all its sessions | – | |
| R-06 | Root lists the possible duplicate accounts of every contest and outside them, and keeps accounts separate | [admin guide](../user/editing-people.md#possible-duplicate-accounts) | |

## System and security

| ID | Story | Guide section | Notes |
|---|---|---|---|
| S-01 | A juror is refused organizer and admin pages, an organizer admin pages, a member with no jury role (board, auditor, staff) every page (403 with reference) | ["Access denied" and its reference](../user/troubleshooting.md#access-denied-and-its-reference) | |
| S-02 | A state-changing POST without the CSRF token is refused | – | |
| S-03 | Every page runs under the production CSP, without violations or other hosts | – | every browser test checks it (`lib/fixtures.js`); the policy itself in `ContentSecurityPolicySpec`, a guard |
| S-04 | Every page has one `h1` and no untriaged serious accessibility finding | – | the axe scan in Chromium only |
| S-05 | A missing resource is the 404 page; a server error the error page with a reference | [Other error messages](../user/troubleshooting.md#other-error-messages) | |
| S-06 | A vote in a round not open to jurors (stopped, frozen, distributing) is refused and the stored vote stays | [Rounds you don't see](../user/juror-rounds.md#rounds-you-dont-see) | *Part:* a stopped round and a paused juror only |
| S-07 | A vote from someone not a juror of the round, or of another contest, is refused and changes nothing | – | |
| S-08 | A vote outside the round's rates (2 in a yes/no round, 6 in a 1–5 round) is refused | – | |
| S-09 | Another account's password is set by a single-use link (mailed or shared, A-19), or typed in by root or an admin only where a shared reset link is allowed, with its effects (sessions ended, email unverified; `AdminSetPasswordSpec`); an admin changes its email only while it is an invitee (who is invited again), root through a link mailed to the new address; an admin may set its wiki account, valid and no other account's, as unverified | – | |
| S-10 | A juror or an organizer is refused an admin's change (a POST), and nothing is written | – | |
