# Changelog

What changed in each release of the WLX Jury Tool, one short line per change. Details are in
the pull requests and the git history. Entries are grouped as Features, Fixes, Security and
Operations; "Migrations" lines tell a deploy which database migrations it applies.

**Versioning:** from 26.11 on, versions are calendar-based, `YY.MM` (e.g. `26.11`), with `.N`
for an extra deploy in the same month (`26.11.1`), and release headings read
`## 26.11 (YYYY-MM-DD)`. A hotfix of a deployed `YY.MM.N` release gets a fourth number,
`YY.MM.N.H` (`26.11.13.1`). Earlier releases keep their dates and tag names (`0.8`, `0.9`, `0.10`).
Deploy dates come from production's migration history, as described at the end.

## Unreleased (on master, not yet deployed)

Nothing merged to master after the 26.12.2 build yet.

## Deployed releases

### 26.12.2.2 (built 2026-12-26, deploy pending)

Hotfix of `26.12.2.1`, no migration.

**Security**

- Sign-in and forms: the page to come back to is always a page of this site (#647).

### 26.12.2.1 (2026-12-19)

Hotfix of `26.12.2`, no migration.

**Fixes**

- Add people from another of your contests: its Jurors, Organizers and Admins join at once, also with an unverified email; the summary says why anyone is invited instead (#385).
- An admin can create a link to share for a new Admin who has never signed in, or whose Admin role waits for an invitation; before, only a mailed invitation worked (#515).
- Edit user: a change between Juror, Organizer and Admin works at once, also for a person with an unverified email (for example, who joined by a shared link); no second link or new password is needed (#518).
- Edit user and adding a person act in the contest of their page, also when another tab has opened another contest (#520).
- Edit user: a form with an error no longer shows the email of an account outside your contest (#520).

### 26.12.2 (2026-12-04)

Built from master `a7c05df2` on `release/26.12.2`: what was merged after the 26.12.1 build. No database migration.

**Features**

- Help links: a help icon on every setting and page of the admins' and organizers' pages, each opening the guide's paragraph about exactly that setting (#298).
- Round statistics: **Add juror…** and the jurors per file are at the top, beside **Round info** and **Edit round**, not under the jurors table (#302).
- The "thumbnail urls" links and their lists are gone: thumbnails come through the tool's image proxy, so nothing needs them (#303).
- Round form: a running round's jurors per file read as text with a **Change…** button, not a locked list with a note (#305).

**Fixes**

- A help icon stays on the line of its label's last word, never alone on the next line (#298).
- Older rounds without previous rounds or a category show "Source: all contest files" instead of "not recorded", and their forms preselect it (#300).
- Round form: the file source and the Filters card's "Edit source and filters…" line up with the fields below (#306).
- Round form: the file score's help and its French option say "assigned jurors", as the option does (#307).
- Help texts on the round form and other pages: clearer wording (#308).
- Round form: the "Media type" filter in sentence case, as the other labels (#311).
- Round statistics: organizers see the jurors per file without **Change…**, which only admins can use; the page's help icon is in the top bar after the page's name, not beside the jurors per file (#316).
- Round statistics: the help icon's tooltip in the top bar stays inside the window (#318).

### 26.12.1 (2026-12-02)

Built from master `015b98a8` with #294, #295, #296 and #297 on `release/26.12.1`, during a GitHub Actions outage; it migrates the database (V116–V123), so the deploy took a backup.

**Features**

- Round statistics and the authors list show the rounds as the same compact tabs, without track chips (a tab's track is its tooltip), grouped by track where the contest has tracks; "Group by track" in the Order menu turns the groups off and on. The galleries' round menu is grouped the same way, each track's name as a heading, without chips (not a juror's).
- A new round is set up in numbered steps with a step bar: 1 "Which files" (the form, one button "Save and find matching files"), 2 "Check the matching files" (the review page, "N files match (the contest has M)", then "Distribute to jurors" as its main button), 3 "Jurors" (the jurors form), then open to jurors. The Rounds page reads "Setting up – step 2 of 3: check files" or "… step 3 of 3: choose jurors" with that step's button in place of Start; the round form, statistics and conflicts page show the same step with a link (#205).
- Round form: one control for the files taken from the previous rounds, instead of the free "Number of top files" box and the "Average file rating is at least" field, which were the same cut. "Choose N" lists every cut that doesn't split a tie (files with the same score tie) as "top 88 · score ≥ 8.0" (for yes/no rounds, the lowest vote level taken), the candidate cuts first with their reasons (a clear drop in scores, all candidates, the edges of a tie), and "No top N". From rated rounds the round keeps the files scoring at least the cut's score (the default) or exactly the top N; a number inside a tie is refused on save, and checked again when the files are chosen. "Show this cut in the ratings" opens the previous round's ratings at the cut, with a line between the last file taken and the first left out, where those ratings list the same files in the same order. A round saved earlier keeps its settings; re-applying its filters preselects its cut or asks for one. How the cut was chosen is kept in the round's settings log (#237).
- Round form: the list of cuts for the files taken from the previous rounds loads in place, without reloading the page, as soon as a previous round is chosen (and when the form opens with one), and updates by itself when a filter that changes the ranking changes. The "Choose N" button is gone (#238).
- Help links: the admins' and organizers' pages link the section of the user guide that explains them ("More about the file score", "More about the statistics", …), and the jurors' gallery has a Help link to the jurors' guide. The links open the English guide on GitHub as it was at the running version, in a new tab. The guide gains sections on criteria, the local image cache, the round image check, the changes to a round and the top files (#239).
- Show contextual help as icons alongside the relevant controls (#243).
- Round setup: choose where a round's files come from; a file list round takes exactly the listed files its rules allow, checked in step 2 (#248).
- File metadata: the first Commons upload time and original uploader of each file are recorded; root can check older files (#249).
- Rounds: directions for jurors, a coordinator note and an informational deadline, editable while jurors vote (#252).
- Contests: an upload period with a timezone, set on the contest's files page (#255).
- Rounds: take only files first uploaded within the contest's upload dates or a custom range, with early, late and unknown uploads counted apart (#255).
- Round file list: upload a CSV file, check each row with its row number, and download the lines as CSV (#258).
- Round review: download the round's files as CSV, with page ids, source and disqualification (#258).
- Round file list and extra files: optionally add them to the contest's files too (#258).
- Rounds: change a running or stopped round's jurors per file, with a preview of the files, tasks and scores it affects (#261).
- No juror is given their own file: also when a juror is added or a juror's files are reassigned (#261).
- The round form names the setting "Jurors per file" and links its change (#261).
- Running rounds: "Edit source and filters…" previews a change of a distributed round's files and applies it, voted files kept or disqualified; if the round changed since the preview, nothing changes and Preview again is offered (#262).
- Round form: "Also add these files to the contest's files" is a round setting, also adds files already in the round, and asks to confirm first (#275).
- Round statistics: an Edit round button for the contest's admins (#282).
- Round info: a page with all of a round's settings, read only, opened from the round's name on the Rounds page, its statistics, review page and form, with an Edit link per group for admins (#287).
- Criteria are turned off for new rounds for now: the round and jurors forms offer none, the criteria catalogue is not found, and rounds that have criteria keep them, read only; a setting turns them back on (#290).
- Rounds page: each round's Round info, Statistics and Edit buttons together after its name, named for the round; Active before Jurors per file (#294).
- Round pages: Back, Cancel and Save go back to the page you came from, keeping the rounds list's filter (#294).
- Round pages: one name each, "Round files", "Edit round N" and "Add round"; "Preview the change" on every preview; "files" instead of "images" (#294).
- Edit source and filters: the CSV file and "Also add these files to the contest's files" as on the round form, shown in the preview (#294).
- Round form: the category box right under a category source (#294).
- File list as CSV: the column of file names is found by its contents, with or without a header row (#294).
- A round's conflicts page is now its Disqualified files page, for every reason a file is disqualified (#294).
- Round setup: each step has only its own settings; the directions for jurors, coordinator note and deadline are set with the jurors, at step 3 (#296).
- Edit round: an Edit source and filters button in the Filters section, and the texts for jurors next to the jurors (#296).
- Round file source: take a Commons category's files directly, also those not among the contest's files.

**Fixes**

- Tracks: first rounds with different categories never share a track any more (in rare cases one category's full name could equal another's shortened name, so their rounds were listed as one track), and three or more long track names that start alike no longer show the same chip text; names and chips without such a clash are unchanged.
- Round form: the settings that can't be changed any more are greyed out. The filters and the criteria have a lock-icon line saying why; the rating type, the file distribution and "Distribute new files" show their reason under the field. "Previous rounds", "Leave out files that are in round(s)" and "Regions" list only their chosen rounds or regions, or "None", instead of a dropdown that looked editable (#225).
- Collapsible sections (the round form's Media filtering, Add files, Jurors and Criteria, and the folded lists on the review, jurors and comments pages) show a chevron before their heading, pointing right while closed and down while open; a round form section's whole header opens and closes it, also with Space or Enter.
- Tracks: in a contest without a Main track, the track named after its first round (as "Round 1", with the rounds created from it) is shown as **Main** in the chips and first in the Track menu, instead of "Round 1" on every later round; its links stay the same (#232).
- Round form: a track label that is too long is listed at the top as "Track label (optional): …" with a link to the field; a label of emoji or other characters outside the basic plane can be typed up to its 64 characters (the browser no longer counted them twice) (#209).
- Track labels: spaces inside a label are kept as typed, so labels share a track only when they are identical, as the form's help says (#209).
- Track labels: labelling a first round (or giving it a nomination or regions) no longer changes the category track names of the other first rounds (#209).
- Job progress (imports, monument id and monument list updates, a round's distribution, image checks, author normalization, the Rounds table, a round's jurors form and review, an account join): the job's name is shown once, on its own line without a colon (on the account join page, its heading), and the line under it carries only the progress ("1,034 / 38,248 files (2%), 33 monument ids changed…"), on the first view and after each update.
- Rounds page: a round with one of several previous rounds deleted no longer says it "starts a track of its own"; it says the deleted round is left out when its track is chosen (#209).
- Monument page: a special nomination's own monument (an id like `92-232-4801`) links its nomination's list again after "Update the monument lists", also when an earlier import stored it from another nomination's list it has since moved off (the Bulgarian heritage rows once on the German heritage lists). Run "Update the monument lists" once after the deploy to correct the stored pages.
- Large views and the round review's file page: the monument card of a special nomination's own monument (an id like `92-232-4801`) names the nomination and the region its id carries ("Болгарська спадщина, Запорізька") in place of the bare "92"; other monuments read as before.
- Round form: a screen reader now reads the category choice's error ("More category options") with its radio buttons, and announces the group as invalid (#211).
- Conflicts of interest: a round being set up no longer reads "Round N is open to its jurors: stop it first"; it says the round is being set up and its jurors don't see it yet (under its setup step's line, or with its state when it has no step: being distributed, its creation failed, cancelled or unfinished), and a refused disqualify says the same instead of "its images are being distributed" (#210).
- Imports no longer stay slow for 6 hours after Commons refuses the bot's login once: the login is tried again when an import needs it, after 5 minutes at first, waiting longer (up to 1 hour) only while Commons keeps refusing it.
- Track chips: tracks of one contest no longer share a colour (Quality and Quantity were alike); each track keeps its name's colour across contests and years where it can, and only a track that collides moves to the next free colour (#220).
- The Create Round form offers one rejection filter where applicable and shows matching file counts for reachable approval and rejection thresholds (#240).
- Round form reference links open in new tabs so the draft stays open (#240).
- Round forms warn before leaving with unsaved changes and recover a draft after reload in the same tab (#240).
- Reset form discards the round draft and restores the starting values after confirmation (#240).
- Form labels focus dropdown fields without toggling their lists (#241).
- Align round buttons across tracks on the authors and round statistics pages (#242).
- Round statistics and authors pages show track badges on round tabs, or once before each group when grouped by track; the authors and round statistics pages share their track, order and grouping choices (#244).
- Round setup: choose the rating type and file score with the jurors (#245).
- Round form: show all top file cuts consistently (#246).
- Keep the top-N cut when paging through the rating view (#247).
- Paused round: jurors read that its files are being updated, not reassigned (#257).
- Round form: unsaved directions, coordinator note and deadline also warn before leaving and come back with the draft (#264).
- Round form: unsaved upload dates also warn before leaving and come back with the draft; a restored draft asks to choose the CSV file again (#268).
- File lists: a saved list too long to show can't be overwritten by typing, an over-10 MB file says so, and uploads no longer hold other round saves (#269).
- A round's files CSV uploaded as a list takes only its files still in the round; the line report shows the others and why (#269).
- Retry and Cancel of a job on a refused round form or contest files page return to that page, not to an error page, and a job finishing there no longer sends the form again (#270).
- Votes: a vote cast just as a round pauses for a change of its files or jurors is refused ("reload shortly") instead of landing while the change runs (#272).
- Rounds page: a round paused while a job changes its files says so; a Start or Stop pressed meanwhile is recorded and applied when the job ends (#273).
- Running rounds: while a change of a round's files waits for its Retry, the round's name, directions, note and deadline can still be saved, files first voted meanwhile stay in the round, and the change log names a source change and its Abandon as such (#274).
- Round form and its refusals: clearer texts, and no "?" in "Distribute new files" (#277).
- A round paused for jurors now says it may take a few minutes (#277).
- Juror gallery and large view: the round's directions and deadline open from a Directions button in the top bar, with a dot until read, instead of a box above the photos (#279).
- Round form: the Save and find matching files button stays on one line, and form buttons wrap on narrow screens (#280).
- Rounds page: Add round at the top, on its own row, a pencil button to edit each round, and no contest health link or track note (#282, #289).
- Distribute to jurors ends on the round's statistics; a distributed round's review page says its files were given out and links the statistics (#284).
- Round and jurors forms: the rating is a vote type (Comments only, Yes/No, Rating) and a "Highest rate" box, not one long list (#286).
- A juror's state reads Pause and Resume; Start and Stop are only for the round (#291).
- Round form: pausing a juror in its Jurors panel no longer submits the round form (#294).
- Round files: while files are being found, the files of before are no longer shown (#294).
- A round not yet distributed: no empty galleries or file lists; its statistics point to its files (#294).
- A file list's lines: All lines shows its count; sticky top bar there and on the source preview (#294).
- Russian and Ukrainian say "раунд" everywhere; French says "fichier" for a file (#294).
- Messages and headings name a round by its name in quotes, or by its number if it has none ("Round 3", no longer "Round 3 (3)") (#294).
- Round form: no repair button for admins; root repairs a round's file list from its Round info page (#294).
- Round form: one name for its Filters section; help icons right after their titles and labels, never alone on a line (#294).
- Edit source and filters: a preview that changes nothing says so and can no longer be applied (#294).
- Contest files: the upload period's timezone is chosen from a searchable list; date fields are as wide as a date (#294).
- Round info: how many files the round has, with a link to Round files (#294).
- Round form: leaving it untouched no longer asks about unsaved changes; choosing to leave drops them instead of restoring them later (#294).
- Disqualified files: a file disqualified for another reason no longer mentions conflicts of interest unless it matches one now (#294).
- Jurors per file: the preview says first what the change does to tasks and votes, with one clearer table (#295).
- Round form: the list of top files from the previous rounds opens below its field and can be searched (#296).

**Operations**

- `/health/ready` reports the Commons login as `commons` ("logged in, apihighlimits: yes", "refused at …, next try at …"), checked once in the background when the app starts, so the post-deploy check shows a refused bot password at once; it never makes the app unready.
- A round waiting for review whose filters' re-apply failed reads "Setting up – step 2 of 3: re-applying its filters failed" (its Retry is in its row) and one whose re-apply was cancelled "… re-applying its filters was cancelled", each with "Change the settings", instead of a "Distribute to jurors" that was then refused. A failed or cancelled distribute stays at step 3 with "Distribute to jurors", which distributes it again. The Rounds page, Edit round, the review page, the jurors form, the statistics and the conflicts page now show the same state, also for a creation that failed, was cancelled, didn't finish or opens the round by itself (#206).
- Changelog lines come as one file per pull request in `changes/unreleased/`, folded into this file at each release (#236).
- Migrations: V116, V117, V118, V119, V120, V121, V122, V123.
- Before rolling back to an older release, finish the jobs of file list rounds (deployment notes) (#248).
- New setting `rounds.criteria.enabled` (default `false`): `true` offers criteria for new rounds again; another key under `rounds.criteria` or a value that is not true or false (HOCON also reads yes/no and on/off as true/false) fails the start (#290).

### 26.11.17.2 (2026-11-26)

Hotfix of `26.11.17.1`, no migration.

**Fixes**

- Round tracks: a round alone on a track named after it shows no track chip, which only repeated its name; a contest whose rounds were each created on their own (no previous round, no category) shows no chips and no Track menu. (#224)
- Round tracks: unlinked rounds of one name (two "ROUND 2") count as rounds named after themselves too: no chip. (#224)
- Round tracks: two long track names that would read the same on their chips are cut where they differ. (#224)
- Round tracks: a track named after its first round drops the contest's name, year and country at the name's ends ("1 round"); a first round set to images among rounds with no media type set is no longer an "Image" track. (#224)

### 26.11.17.1 (2026-11-26)

Hotfix of `26.11.17`, no migration.

**Fixes**

- Round tracks: a contest with only one track shows no track chips and no Track menu; with two or more, every round shows its chip. (#216)
- Round tracks are named after the part of their category that tells them apart, without the contest's name, year and country ("Quality" instead of "Wiki Loves Earth Ukraine 2026 - Quality"); file lists and Commons pages in the category field, and a media type all the first rounds share, no longer name a track; a long track name shows its start and its end. (#216)
- Because track names change, a track's key and chip colour may change too: a saved link with an old `track=` shows all tracks. (#216)
- Round form: the Track label field shows the automatic track inside it ("Automatic: …"), with a one-line help and a "More about tracks" link to the admin guide. (#216)

### 26.11.17 (2026-11-26)

Built from master after `26.11.16`; it migrates the database, so the deploy takes a backup.

**Features**

- Saving a round's settings logs who changed what, with the old and new values, on the round statistics and in the contest's change log (#178).
- Rounds show their track (Main, Quality, a nomination, a region…) as a coloured chip, with a Track filter on Rounds and Statistics; admins can label a round's track on its form (#193).
- A round's statistics, review and Edit round pages link the rounds it was created from and the rounds created from it (#197).
- "Add juror…" and a stopped juror's "Start and give a fair share…" work on stopped rounds too (#196).
- A round being set up says that jurors can't see it yet, with its next steps: change the settings, check the files, distribute to jurors (#198).
- A round's rating type can be changed until it is distributed (#198).
- GraphQL: one round, its statistics, and a juror's files in a round with their votes (#182).

**Fixes**

- Rounds page: a round not yet distributed has no Start button; it offers "Distribute to jurors" instead (#192).
- Round form: a refused save keeps the form as entered and shows every error at the top and at its field (#198).
- Round form: Back or a repeated Save after saving a new round opens that round's Edit page; nothing is created twice (#198).
- Saving a round says so on the page it lands on (#198).
- Distribute is refused for a round whose settings match no file (#198).
- A round save that must wait for another round's job shows that job's progress and enables Save when it has finished (#198).
- A review-first round whose setup was cancelled can find its matching files again instead of being set up anew (#199).
- A round stopped while a juror is being added no longer makes the add fail (#196).
- Retiring a contest is refused while a job holds one of its rounds (#196).

**Operations**

- Migrations: V114, V115.

### 26.11.16 (2026-11-25)

Built from master after `26.11.15`; no migration (the schema stays V113).

**Features**

- GraphQL: series admins see their series' contests and rounds; `me.email` shows your own email; `myStatus` shows a stopped juror (#169).

**Fixes**

- Round form: the category filter is two boxes, Only files in category and Leave out files in category (#170).
- By-rate pages no longer scroll sideways (#168).
- An import no longer gives a contest another contest's file list (#172).

**Security**

- Every route under `/api` outside the REST API needs a signed-in caller (#169).

### 26.11.15 (2026-11-24)

Built from master after `26.11.14`; it migrates the database, so the deploy takes a backup.

**Features**

- Read-only API tokens that work only from the server itself (#121).
- GraphQL API for the tool's new screens: the caller, their contests and rounds (#154).
- Health and recent-activity API endpoints for support, plus a diagnostics command-line tool (#121).
- Contest series: one contest per year tied together (#120).
- Root's Series page: create, rename and retire series.
- Assignment proposals group contests into series, confirmed in bulk with Undo.
- Contest "Series and status" page to assign, move, retire or restore a contest.
- Reused contests are flagged on the Contests page.
- Retired contests open nothing and disappear from menus and lists.
- Contest menu groups contests by series and year.
- Contests page gets Series and Status menus and Series and Created columns.
- Warning when adding a contest with a duplicate name, year and country.
- Add juror offers only people outside the round; restart a stopped juror from Round statistics (#122).
- Root's contest reuse report shows which contests hold rounds of other contests (#123).
- Large view loads the next file's photo ahead of time (#146).
- Category names pasted with [[ ]] are accepted (#139).
- Series admins (#140): root grants them, a series admin can add more, and an un-retired series asks root to confirm them again.
- Revoking a series admin also revokes the links they made.
- A juror of an open round sees only their own votes in it, whatever their contest role.

**Fixes**

- Thumbnails load as you scroll, and pages no longer jump while they load (#150).
- Background count refresh no longer waits behind long jobs.
- Contests page no longer shows an unused round number.
- API: `currentRound` removed from the contest JSON (it was always null).
- Old juror assignments with no status are treated as stopped, votes included (#119).
- Roles on conflict-of-interest pages are shown in the user's language.
- Top-bar menus stay inside a phone's screen.

**Security**

- A juror stopping, reopening or closing their own round is logged and shown on round statistics.
- API tokens of an account being retired by an account join are refused.

**Operations**

- Migrations: V108, V109, V110, V112, V113.
- Nightly backup no longer locks the database's tables (legacy tables converted to InnoDB).
- Rolling back past V110: revoke the read-only API tokens first.
- Script for maintaining the local image cache (#132).

### 26.11.14 (2026-11-24)

Built from `26.11.13.1`; no migration.

**Features**

- Sticky top bar on desktop (#128).
- Round form criteria start small, with Add and Remove buttons.
- A round may have a single criterion.
- Back from the large view keeps the top bar visible.
- "Download images locally" no longer reloads the page.
- Filter menus leave out empty items.
- All-users page gets Type, Country, Year and Role menus.
- Warnings when no juror can vote in an open round.

**Fixes**

- A started round's criteria can no longer be changed.
- Round statistics no longer break on a juror with no status.
- First keys typed in a saved category or import source are no longer lost.

### 26.11.13.1 (2026-11-19)

Hotfix; no migration.

**Fixes**

- "Download images locally" says when everything is already cached or there is nothing to download.
- No "Reassign files…" button in a round of one juror.
- A saved category or import source can be edited again.

### 26.11.13 (2026-11-19)

**Features**

- Wikimedia Codex look across the tool; vote colours kept.
- "WLX Jury" wordmark on the sign-in and other signed-out pages.
- Rounds and Round Statistics pages filter by status and type and sort rounds.
- Round type shown as an icon before the name, also in the galleries' round menu.
- Statistics page switches to the first matching round when the filter leaves the current one out.
- Reassign a juror's unrated files to other jurors of a running round.
- "Reassign files…" shown only for jurors who have files to move.
- Files waiting for a juror can be given out later, or when adding a juror.
- Add a juror by a wiki account nobody verified, after confirming it is the right person.
- Add people from another of your contests.
- Contests page filters by type, country and year and sorts by year or country.
- Contest health page for root and the contest's admins.
- Import form warns when the source doesn't match the contest.
- Import source is checked on Commons before an import starts.
- Page telling a juror why a round can't be opened.
- Large view: jurors' rank numbers fully visible, score shown once.
- Links that leave the tool open in a new tab, marked by site (Commons, Wikipedia, Wikidata).
- New support log lines for imports, jobs and refused round access.

**Fixes**

- Every sign-in redirects, so reload and Sign out no longer meet the CSRF error page.
- A stale sign-in form while signed in shows "You are already signed in".
- A juror whose rounds are all closed is told which and why.

**Operations**

- Licence changed to GPL-3.0-or-later.
- Production logging config ships in the release; run the infra playbook and restart after deploy.
- Rolling back: finish or cancel reassign jobs first.

### 26.11.12 (2026-11-17)

**Features**

- Report of possible duplicate accounts, with "Keep separate".
- Join two accounts (background job, can be abandoned).
- Retire an empty duplicate account from the "wiki account taken" panel.
- Vote colours follow the WLM logo (dark green and red, softer in dark theme).
- "WLX Jury" wordmark replaces the signed-out brand.

**Fixes**

- Vote marks centred in their buttons, buttons one size.
- A first tap on a touch screen no longer votes.

**Operations**

- Migrations: V106, V107.

### 26.11.11 (2026-11-16)

**Features**

- New-round form has filters only; jurors and distribution are chosen on a separate jurors form.
- Nothing is distributed until the jurors form is submitted.
- One place filter (region or country) on the review page and round lists.
- Comments on a round in review are hidden from jurors until it is distributed.
- Large view always shows both ✓ and ✗; clicking the pressed one undoes the vote.
- One vote-button design on tiles and large view.
- By-rate gallery: chips shown with the ranking.
- "Wiki account taken" on Edit user lists the matching accounts.

**Fixes**

- No criteria section on a yes/no round's edit page.

**Operations**

- Removed the "Distribute as soon as the images are ready" checkbox.

### 26.11.10 (2026-11-16)

**Features**

- Jurors are chosen when distributing a round created for review.
- "Re-apply filters" while a round waits for review.
- Find an existing account on the users page and add it to the contest.
- Adding an account sends no email unless the admin ticks a box.
- Comment chip in the by-rate gallery opens the comments.
- Staff pages shown as links in the top bar.
- Counts shown the same way everywhere.

**Fixes**

- Monument ids filter `a, b` now matches both monuments.
- Votes button and tile ✓/✗ buttons aligned.

### 26.11.9 (2026-11-16)

**Features**

- Review a new round's images before distributing them to jurors.
- Add a juror to a running round, with a fair share of unrated files.
- Funnel after each comment's author is back as a quick filter.
- Link to a file's comments stays at the comments while the photo loads.

**Operations**

- Migrations: V105.
- Rolling back: finish or cancel rounds held in review and "Adding juror" jobs first.

### 26.11.8 (2026-11-16)

**Features**

- Monument page with its Wikipedia list row, Commons category and Wikidata item.
- Round lists can be filtered by monument or, for staff, by author.
- Counts on the round statistics links.
- Comments list for jurors; tabs count the files they open.
- Votes and Comments menus in a grouped top bar.
- Statistics link on every page of the contest.
- Juror menu and Votes button told apart by icons.
- Ukrainian "усі"/"всі" used consistently.
- ✓ and ✗ icons for yes/no votes everywhere; voted tiles have no coloured frame.
- Vote and comment chips side by side on tiles; the large view links its comments.
- Comments list links each file's comments and filters by author.
- Criteria rounds' sums are labelled in the CSV and large view.
- Organisers' results bar fits with Linux fonts too.

**Fixes**

- Jurors no longer open the contest files page; their monument page links their round's files.

**Operations**

- Migrations: V102, V104.
- Release tool prints the next command and asks to confirm a restore.

### 26.11.7 (2026-11-14)

**Features**

- Authors shown to staff, with a link to their files and to their Commons page.
- Authors list for the contest and for a round, with file counts and vote results.
- Comments by one person: filter the comments report to one author.

### 26.11.6 (2026-11-13)

**Features**

- The access-denied page for another contest lists your contests and roles.
- Comments report opens by the latest comment first.

**Fixes**

- View menu no longer stuck on "By rate" in all jurors' gallery.
- Access-denied page can no longer turn into a server error.
- Conflicts of interest: a selection of more than 2,000 files is refused instead of cut.

**Operations**

- Deployment credential scanner and write-path checks tightened.

### 26.11.5 (2026-11-13)

**Features**

- Comment count on tiles and a toggle "Only with comments".
- Comments report with CSV export for admins, organizers and root.
- Comments on a stopped round's files are refused for staff too.

**Fixes**

- Sign-in page no longer fails for clients that don't ask for HTML.
- Authors stored as wiki markup are shown as plain account names.
- Root button to normalize stored authors; conflicts of interest then match them.

**Operations**

- Migrations: V101.
- Release tool shows status and the exact next commands, and takes a short hash.

### 26.11.4 (2026-11-13)

**Features**

- Large view of one juror's votes shows the juror's name and vote with its time.

**Fixes**

- Switching rounds in one juror's view no longer ends in an error page.
- Stored times (invitation and link expiry, job times and others) are no longer shown shifted.
- By-rate view shows a vote's time at once.

**Operations**

- Migrations: V99, V100.
- Release tool refuses to deploy while a background job is running.

### 26.11.3 (2026-11-12)

**Features**

- Image check result shown on the page instead of raw JSON.
- Sort a juror's gallery by vote time; times shown on tiles.
- Organizers see one juror's votes on the tiles, read-only.
- Organizers' results bar stays on one line.

**Fixes**

- Ukrainian «Ні» shown for an inactive round.
- Adding a new person no longer fails with a server error.
- Import Users lists the lines it could not add instead of skipping them silently.

**Operations**

- Migrations: V97, V98.
- Script to fill earlier votes' times from access logs.

### 26.11.2 (2026-11-12)

**Features**

- Admins can change a juror's email at once; the person keeps the password.
- Invitation email is a choice, unticked by default.
- Account changes log for admins and root.
- User menu starts with the signed-in account's name, wiki login, email and role.

**Fixes**

- Password change form asks for the current password first.
- Account mails say what they are about.
- Removed the root-only Sort field on the user edit page.
- Page addresses with a trailing slash redirect instead of showing "not found".
- Role select and add button level with the inputs on the users page.
- Saving one's profile returns to the page it was opened from.
- A juror's menu no longer lists last year's contest with no open round.
- By-rating order no longer offered on Unrated, Selected and Rejected tabs.

**Operations**

- Migrations: V96.

### 26.11.1 (2026-11-12)

**Fixes**

- Dark mode: secondary buttons and pager links have visible borders and text.
- Light mode: secondary buttons no longer look disabled.

### 26.11 (2026-11-11)

First calendar-version release; includes everything developed since the previous deploy (V71-V95).

**Features**

- Light, dark and auto colour modes on a refreshed layout, kept per user.
- Yes/no rounds: the all-jurors gallery shows each file's approvals; "selected by at least N" filter.
- REST API with Swagger UI for root, using API tokens.
- Accounts are created by invitation only; email change is confirmed from the new address.
- "Keep me signed in", "Sign out everywhere", and idle and absolute session lifetimes.
- Criteria catalogue: admins pick each round's criteria from a shared list.
- Criteria rounds show per-criterion averages and stars in lists, CSV and large view.
- Root's "Check every round's images" repairs a round's file list.
- Sign in with Google or Wikimedia for existing accounts (built, not yet offered).
- Passwords set by their owner through a link, or by root or an admin.
- Links to share for invitations and password resets, with a copy button.
- Organizers are read-only apart from comments; only jurors vote.
- Stopped jurors can no longer vote in that round.
- Conflicts of interest: disqualify and requalify files on a stopped round, keeping votes.
- Disqualification history on a round's conflicts page; "Stop the round" button there.
- "Leave out conflicts of interest" on an open round only sets the flag.
- Round form option for the file score rule: average, average over assigned jurors, or total.
- Warning beside the score rule that saving a different one re-scores the round.
- "Worst mark" option for rated rounds.
- "Rejected by at least N" can leave out or take only those files.
- A next round from several previous rounds checks each of them on its own.
- "Leave out files that are in round(s)" filter.
- International import limits files to the contest's country categories.
- One product name, "WLX Jury", and consistent words: Contest, Juror, round.
- Faster organizer views for ranked and grouped all-jurors pages.

**Fixes**

- Votes no longer fail while admins change rounds.
- Image proxy serves only Wikimedia's standard thumbnail widths.
- Misplaced or duplicate criteria votes are refused.
- A file Commons sends without image info no longer fails the import.

**Security**

- Hardening of roles, host names, cookies, sessions, password storage, output escaping, logs, exports and security headers.
- Old SHA-1 passwords work for three months, then need a reset.

**Operations**

- Migrations: V71-V95.
- MariaDB 10.11 supported; Java 17 required.
- Debian/RPM packages and Vagrant dropped; the ZIP is the release artifact.
- Release tool prunes old releases and dumps; monit check of the app.
- docker-compose works again.
- Smaller ZIP: no Scaladoc.

### 2026-11-02 14:01Z: hotfix `0.13-round-filters-rolefix-f3f2c73617de`

**Security**

- Contest roles restricted to an allowlist.

### 2026-10-31: category operations (`f9c31ce5`, what production ran until 26.11)

**Features**

- Round filters can exclude a category and combine two with AND, OR or MINUS.

**Operations**

- Migrations: V69, V70.

### 2026-10-30: conflicts of interest

**Features**

- Rounds can leave out the contest staff's own files.
- Better region filters: named special nominations, Wiki Loves Earth regions, cached counts.
- Clear access-denied pages; jurors see only their own votes.
- Galleries keep the juror's place and a stable order, and each click is faster.
- Import of international winners.

**Security**

- CSRF protection on votes.

**Operations**

- Migrations: V67, V68.
- Static assets served with content digests.

### 2026-10-24 and 2026-10-25: contest files gallery

**Features**

- The contest's files as a gallery, with regions and a large view.
- Add files to a round from a pasted list; WebP thumbnails.

**Operations**

- Migrations: V65, V66.

### 2026-10-23: deleted and renamed Commons files

**Features**

- Files deleted on Commons are hidden; renamed files show under their new name.
- The large view loads from Wikimedia at its own sizes.

**Operations**

- Migrations: V63, V64.

### 2026-10-22: background jobs, multi-contest accounts (release 0.13)

**Features**

- Round creation and "Distribute new files" run as background jobs with progress, Cancel and Retry.
- Rounds being created stay hidden from jurors.
- One account per person, a member of several contests with a role in each; contest switcher.
- "Import files" and "Update monuments" run in the background.
- Galleries page faster.

**Fixes**

- A double submit no longer creates two rounds.
- Media-type filters work again.

**Operations**

- Migrations: V54-V62.
- Single service with versioned releases, restore path and recovery runbook.
- Tables converted to InnoDB.

### 2026-09-07: query and security work from spring 2026

**Features**

- Faster galleries and region statistics.
- Round consistency checks and distribution verification.

**Security**

- Fix in round filters.

**Operations**

- Migrations: V46-V53.

### 2026-03-08: local image cache

**Features**

- Thumbnails served from a local cache through the app's image proxy.
- Faster region statistics; monuments updated in place.
- Special nomination filter on the round form.

**Security**

- Security fix (2024-07-28).

**Operations**

- Migrations: V44.
- Play 3.0 and the MariaDB JDBC driver.

### 2024-07-08 and 2024-06-28: media type filter

**Features**

- Rounds can filter by media type.
- Videos play in the gallery and the large view.
- Criteria names per contest type.

**Operations**

- Migrations: V42, V43.

### 2023-12-07: decimal minimum rate

**Features**

- A round's minimum rate from the previous round can be a decimal.
- Faster rounds list; "selected by at least" can be none.
- Statistics show when no round is active.
- WLM 2023 criteria.

**Fixes**

- Distributing new files fixed.
- A criteria vote no longer jumps to the next file.

**Operations**

- Migrations: V41.

## Earlier releases (from git history)

Dated by their development period; release names come from the git tags `0.8`, `0.9` and
`0.10` and `version :=` in `build.sbt`. Migrations V1-V10 are the earlier Play evolutions.

### 2022: REST API started (developed 2022-11 to 2022-12)

**Features**

- REST endpoints for contests (not served).

### 2021: version 0.13, all-users list (developed 2021-06 to 2021-12)

**Features**

- All-users list for root.
- Links use HTTPS.
- Organizers see each file's author in the file list.

**Operations**

- MySQL 8 supported.
- Migrations: V40.

### 2020: jurors started and stopped one by one (developed 2020-05 to 2020-12)

**Features**

- An organizer can start or stop each juror in a round.
- One more thumbnail size.
- Import files from a pasted list, names normalised, duplicates removed.
- Special nomination monuments updated; the author is saved.
- Subregions, with Kyiv grouped, in the region menu.

**Operations**

- Migrations: V37-V39.

### 2019: start and stop rounds, special nominations (developed 2019-05 to 2019-12)

**Features**

- Each round can be started and stopped on its own, so several can be active.
- Jurors can be put in an order that the distribution follows.
- Round filter by special nomination; contests linked to a Commons campaign.
- Contests can be filtered by type and year.
- Global admins can view round statistics.

**Fixes**

- Rounds can be edited when the file loading fails.

**Operations**

- Migrations: V34-V36.
- Java 11 and systemd packages.

### 2018-08 to 2018-11: after 0.10 (developed)

**Features**

- Rounds include and exclude categories; "selected by at least" can be 0.
- Users and jurors are numbered; Ukrainian regions sorted.

**Fixes**

- WLE Ukraine monument updates, simultaneous rounds and region navigation.

**Operations**

- Migrations: V33.

### 2018-07: release 0.10 (tag `0.10`, 2018-07-17)

**Features**

- A round can take the top N files of the previous round.
- Pages translated; French added.
- Monument lists updated from the contest's list template.

**Fixes**

- Large view: jumping to the first file and rating from the middle of a list.

**Security**

- Hardening of forms; CSRF filter and content security policy.

**Operations**

- Migrations: V28-V32.
- Docker image.

### 2017: CSV export, sign-up, shared files (developed 2017-02 to 2017-12)

**Features**

- CSV export of a round's results.
- Users can sign up; jurors invited by wiki mail; wiki user names imported in bulk.
- Contests can share files; the file's author is stored.
- Comments belong to a contest.
- Sharper thumbnails on HiDPI screens.
- The previous round's filter can take unrated files.

**Operations**

- Migrations: V23-V27.

### 2016-10 to 2016-12: rating with criteria (developed, after 0.9)

**Features**

- Rated rounds with criteria: each criterion scored, the total kept.
- Half-stars per round; rating by keyboard digits.
- Monuments get regions; rounds filter by monument.
- Round editing: choose jurors, see statistics, add new files to an existing round.
- Comments from previous rounds are shown.
- Select and reject on the gallery page; thumbs in the large view.

**Operations**

- Migrations: V19-V22.

### 2016-10: release 0.9 (tag `0.9`, 2016-10-04)

**Features**

- Round filters: Commons category, regions, file size, megapixels, previous round's rate.
- Contest greeting and file descriptions.
- Import files from a Commons page, category or file list.
- Faster galleries, files grouped by region.
- Accounts record a wiki user name, accepted at sign-in instead of the email (with the app's own password).

**Operations**

- Migrations: V11-V18; Flyway replaces Play evolutions.
- Debian and RPM packages with systemd.

### 2016-06: release 0.8 (tag `0.8`, 2016-06-23)

**Features**

- Contests managed in the app: create a contest and import its files from Commons.
- Users imported in bulk from names and emails, and emailed.
- Rounds created and edited in a form, jurors distributed at once.
- Root can view any contest's organizer pages.

### 2015: parallel rounds, other countries (developed 2015-01 to 2015-12)

**Features**

- Several rounds at once, as tabs; two jurors per file.
- WLM 2015 Ukraine regions.
- Used for other countries' juries (Spain, Italy, Greece, Wiki Loves Africa).

### 2014: contests in the app, rated rounds, comments (developed 2014-05 to 2014-12)

**Features**

- Contests, rounds and users kept in the app; admin pages for users and rounds.
- Email to jurors; files distributed among jurors.
- Rated rounds, gallery by rate, round statistics, monuments list.
- Comments on files, juror statistics, optional rating, full resolution, TIFF support.
- Image preloading, several gallery sizes, keyboard navigation, redesigned interface.

### 2013-10: first version, WLM 2013 Ukraine (developed 2013-10-14 to 2013-10-27)

**Features**

- Jurors sign in and select files in a gallery and a large view, in two rounds.

## How the dates were found

Production's history (read-only, run by the user):

```sql
SELECT installed_rank, version, description, installed_on, success
FROM flyway_schema_history ORDER BY installed_rank;
```

| Versions | Applied | Entry |
|---|---|---|
| V41 | 2023-12-07 | decimal minimum rate |
| V42, V43 | 2024-06-28, 2024-07-08 | media type filter |
| V44 | 2026-03-08 | local image cache |
| V46–V53 | 2026-09-07 | spring 2026 query and security work |
| V54–V62 | 2026-10-22 | release 0.13 |
| V63–V64 | 2026-10-23 | deleted and renamed files |
| V65, V66 | 2026-10-24, 2026-10-25 | contest files gallery |
| V67–V68 | 2026-10-30 | conflicts of interest |
| V69–V70 | 2026-10-31 | category operations |

The history has no V45 row (V45a–V45g never ran) and no B44 row. When a release is
deployed, replace its "date TBD at deploy" with the deploy date, date it from its first new
`flyway_schema_history` row (or from the deploy record if it has no migration), and add the
release name.
