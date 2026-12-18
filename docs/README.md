# Documentation

What is documented where, how a plan becomes a rule, and how to write here. Agents read
[CLAUDE.md](../CLAUDE.md) first: it points to the practices doc to read before each kind of change.

## 1. Index

**Practices** (rules with a why, an example and their guards; each has a "where the code doesn't
follow these yet" list for triage where one exists):

| Folder | Practices | Checklist | Read before |
|---|---|---|---|
| [security/](security/) | [secure-coding.md](security/secure-coding.md) | [review-checklist.md](security/review-checklist.md); status: [register.md](security/register.md) | auth, sessions, roles, SQL, views and JS, config, exports, logs, personal data |
| [db/](db/) | [practices.md](db/practices.md) | [review-checklist.md](db/review-checklist.md) | SQL, schema, migrations, transactions, locking |
| [performance/](performance/) | [practices.md](performance/practices.md) | [review-checklist.md](performance/review-checklist.md) | load tests, benchmarks, speed or memory changes |
| [testing/](testing/) | [practices.md](testing/practices.md); what each browser spec covers: [browser-tests.md](testing/browser-tests.md); the user stories tests cite: [stories.md](testing/stories.md) | [review-checklist.md](testing/review-checklist.md) | writing or running tests, CI, coverage, story tags |
| [workflow/](workflow/) | [practices.md](workflow/practices.md) | — | branches, PRs, reviews, commits, releases, agent runs |
| [operations/](operations/) | [practices.md](operations/practices.md) | — | logging, readiness, backups, deploys, monitoring |
| [integrations/](integrations/) | [practices.md](integrations/practices.md) | — | Wikimedia API, scalawiki, OAuth providers |
| [ui/](ui/) | [practices.md](ui/practices.md) | [review-checklist.md](ui/review-checklist.md) | templates, scripts, messages, themes, accessibility |
| [dependencies/](dependencies/) | [practices.md](dependencies/practices.md) | — | adding or updating a library, action, image or tool |

**References** (how a part works today): [api.md](api.md) (REST API), [deployment.md](deployment.md)
(deploy and recovery runbook), [oauth.md](oauth.md) (Google and Wikimedia sign-in),
[vendor/unitegallery.md](vendor/unitegallery.md) (the vendored gallery's patches and tests);
[`bench/README.md`](../bench/README.md) (the production-like benchmark),
[`scripts/README.md`](../scripts/README.md), [`scripts/review/README.md`](../scripts/review/README.md)
(CodeRabbit requests and review triage); [CHANGELOG.md](../CHANGELOG.md) (by release).

**Plans:** [plans/](plans/), active work only, indexed by the
[roadmap](plans/2026-11-02-roadmap.md); [plans/ci-drafts/](plans/ci-drafts/) holds diffs for other
repositories. **Investigations:** [investigations/](investigations/), records of investigations
that were not taken up; their findings are cited by plans when they are. **History:** [history/](history/README.md), records still cited, and the index of
every deleted document with its last commit.

## 2. The lifecycle of a plan

1. **Active:** `docs/plans/YYYY-MM-DD-<topic>.md`, listed in the roadmap with its branch and
   state; decisions recorded in it with "(user, <date>)"; results with commit and run ids.
2. **Done:** the batch merged; the plan's status line says so and names the merge commit.
3. **Lasting rules folded in:** every rule that outlives the work goes into the practices doc it
   belongs to (§3), with its why and example; a reference doc (api, deployment, oauth) gets what
   describes how the thing works; open items move to the roadmap or the open-followups list.
4. **Deleted,** with a row in `history/README.md` (path, last commit, where its content went);
   **or moved to `history/`** with a status header, only if its reasons or baselines are still
   cited (by code, a practices doc or a runbook) or it is the runbook for something not yet on
   production. Delete a history record when nothing cites it any more.

An investigation the user records without planning goes to `investigations/YYYY-MM-DD-<topic>.md`
(findings, recommendations, the user's open questions; no server details) and is listed in the
roadmap. A plan that takes it up cites it; once nothing is open in it, it follows step 4.

## 3. Which doc to update when

| A change that… | Updates |
|---|---|
| adds a security rule, guard or exception, or changes a security item's status (a fix merged or deployed) | secure-coding (section and §21), its checklist, the register (the row, and its state line) |
| adds a query pattern, migration rule, lock or isolation rule | db practices (and §10 guards, §11 triage) |
| adds a test layer, test flag, fixture, guard self-test or CI job | testing practices (§1, §5 or §8, §11) |
| changes how batches, reviews, commits, stacks or releases work | workflow practices |
| adds a log event or logger, a readiness check, a backup or deploy step | operations practices; deployment.md for the steps |
| calls a new external service or changes limits, retries or the scalawiki version | integrations practices |
| adds a message key, a page pattern, a script, a theme variable, a vendored patch | UI practices |
| adds or updates a dependency, action, image or downloaded tool | dependencies practices |
| ships a user-visible change | a fragment in `changes/unreleased/` (folded into CHANGELOG.md at release) |
| changes a label, a key or what a juror sees or does | the user guide's topic page for it (`docs/user/`, §5; the jurors' pages are `juror-*.md`) |
| adds or changes a user-visible flow | the story catalogue (`docs/testing/stories.md`): a story ID, its guide section, a tagged test or its uncovered entry (testing §9.4) |
| starts, lands or decides a batch | the roadmap |
| adds, removes or automates a manual check | the release checklist in deployment.md ("Release checklist") |
| fixes code listed in a "where the code doesn't follow these yet" list | that list (the entry removed or marked fixed) |
| needs a new private string refused | the private list outside the repository (maintainers), never the repository |

The rule is in workflow §8: the update is in the same PR, and the reviewer checks it.

## 4. Writing rules

- **Rules, not investigation detail.** A practices doc says what to do, why (one or two
  sentences), and an example; measurements, logs and alternatives stay in the plan or the
  commit.
- **What is, not how it came to be.** Practices, reference and operational docs (deployment.md,
  the security rules) state the current rule or procedure: no dates, "since" or "until", no
  quotes of who decided what when, no superseded approaches, past run results or counts of
  tests and runs. That history belongs in the plan, the CHANGELOG, `history/` or the commit. A
  one-off procedure leaves the operational docs once it is done; its record stays in the roadmap.
- **Sections stay short and focused.** A detailed overview (each spec, each check, each
  setting) goes into its own reference document, linked from the section; for example the
  testing practices' §10 and `testing/browser-tests.md`.
- **Measurements carry ids** where a doc keeps one to justify a current setting: the commit,
  the CI run id or the log path, and the settings (`4a861818`, run 41649422116).
- **Point to code by name.** A rule or a triage entry names the class and method; a line
  number is only a hint, refreshed whenever the entry is touched.
- **No personal data or local paths.** No people's names (say the role: the maintainer, an
  admin), account names, personal addresses, home folders or local paths of a checkout or a
  worktree; repository-relative paths and `{placeholder}` names instead; server commands name
  no account (`ssh wlm.org.ua`). The private-strings check refuses known ones
  (CONTRIBUTING.md, "Private strings"); reviews look for the rest.
- **Link to what lasts:** a section of a practices or reference doc, a `history/` file, or
  `<commit>:<path>` (`git show 98a8a79e:docs/plans/…`) for a deleted file. Never leave a stub file
  that only points elsewhere. Run a link check over every tracked `.md` before a docs PR.
- **Never edit an applied migration to fix a link** (Flyway's checksum would change on
  production); `history/README.md` notes such citations.
- **State what is, plainly:** "not supported yet" for a planned capability, never "broken";
  "planned" for a guard not built; one name per thing (the code's).
- **Labels are words.** A plan's open questions and decisions, measurement parts, levers,
  options and steps are labelled with a short descriptive word or a hyphenated word sequence
  (`shared-messages-api`, `cold-compile`, `parallel-forks`), never a letter or a number (`Q11`,
  `A3`, `item 2`). *Why:* a label then reads on its own in a commit, a PR or a review thread,
  without looking it up in the plan. Section numbers (§5.6) stay, for navigation. Labels already
  decided and cited elsewhere keep their names, so those citations still resolve; a new or still
  open one gets a word label.
- **English only** in the repository, user docs included.
- **Write files with the Write and Edit tools,** never shell heredocs or `echo` redirection:
  backslashes and quotes get lost (a copied SQL query lost an escape that way). Commit messages
  too: written to a file, committed with `git commit -F`.
- **Size:** a practices doc stays readable in one sitting (about 150–500 lines); a rule that
  belongs to another doc is pointed to, not copied.
- **The changelog is a development changelog:** each release has
  "Features" (what organizers and jurors notice) and "Development" (the important engineering
  changes). It leaves out unmerged work, hosting and server details, and trivial refactors.
  Deployed releases are dated from their migrations (production's
  `flyway_schema_history.installed_on`), earlier ones by their development period or git tag;
  release headings are calendar versions, `## 26.11 (YYYY-MM-DD)`. The upkeep is in
  [workflow](workflow/practices.md) §7.3–7.4.

## 5. User docs

`docs/user/`: the English user guide and the what's new pages ([version 26.12](user/whats-new-26.12.md),
[2026 up to version 26.11](user/whats-new-26.11.md)) exist (written from the tool as it is; **unpublished**). The guide is
a set of topic pages, flat in `docs/user/` (`signing-in.md`, `round-files.md`, `juror-gallery.md`
…; the jurors' pages start with `juror-`), each topic written once, with labelled notes where a
role does more or sees less (**Admins:**, **Organizers:**, `> **For admins.**`). The [juror
guide](user/juror-guide.md), [organizer guide](user/organizer-guide.md) and [admin
guide](user/admin-guide.md) are the per-role contents pages, and [user/README.md](user/README.md)
lists every page by role. Screenshots are
`docs/user/images/`, made by an opt-in browser spec (`docs-screenshots.spec.js`, run with
`DOCS_SCREENSHOTS=1`; [images/README.md](user/images/README.md) says which platform made them).

**Stable anchors** (for the tool's help links):
every `##` and `###` heading of a topic page has an explicit `<a id="…"></a>` on the line above,
`a-…` (admin topics), `o-…` (organizer topics), `j-…` (juror topics) or `w-…` (what's new), which
doesn't change when the heading's words do, and is unique across the topic pages, so a section
can move to another page and keep its id. The contents pages keep every anchor of the old
single-page guides (their explicit ids and heading slugs) on the entry that links the section's
new place. The story catalogue links the topic pages' heading slugs; a heading there is renamed
only together with its links. `scripts/docs-links.py` (a CI step) checks every link, image and
anchor of `docs/user` and these rules. The tool's help links name a page and an id in one table,
`views.HelpLinks`; `HelpLinksSpec` fails when one of them is missing, so a section moved or
renamed updates the table in the same PR. It is written for
the Translate extension: short paragraphs, headings that stand alone, the interface's labels from
`conf/messages.en`. The guides link to each other and to their screenshots (`<img>`) with
relative links, which the release step rewrites for the wiki. A screenshot not made yet is an
HTML comment, `<!-- screenshot to add: … -->`, and a section not offered yet is a comment too.
What updates it is in §3. The UI findings made while writing it are UI practices §9 (U3–U17).

**Screenshots.** A shot is `<img src="images/<role>-<page>-<what>.png" alt="…" width="…">`, its
`width` the PNG's width halved (the shots are made at device scale 2):

1. **One shot supports one paragraph,** directly under it; its alt text says what the shot shows.
2. **Crop to the control or area the paragraph explains,** with its label and help; a whole page
   only where the paragraph is about the page's layout.
3. **No two shots in a row** without text between them; a second state of the same control is one
   shot when both fit, else the second goes under its own paragraph.
4. **Show a filled, realistic state,** not empty fields: a typed category, a chosen source, a
   preview with counts, a deadline set.
5. **Regenerate all shots together** on the set's platform, CI's (UI practices §5.4), and commit
   every shot whose content changed, not only those of the change at hand; a shot whose only
   differences are dates, a link's token or palette noise is kept as it was.
   [images/README.md](user/images/README.md) records the run.

**Writing guidelines.** A review of the guide's prose, and of the tool's help texts in
`conf/messages.en`, can use the `writing-guidelines` skill (`.claude/skills/writing-guidelines`
and `.agents/skills/writing-guidelines`, the same files): Vercel's writing rules, pinned as
`rules.md`, with a project note on which of them apply here. Its findings are proposals; this
section's and §4's rules win where they differ. To update: read the upstream `command.md` and
`SKILL.md` at the new commits, copy them to both folders (`command.md` as `rules.md`), keep the
project note and the pinned reading, and update the commits in the note and in NOTICE. Never
read the rules from `main`.

The
English source lives in the repository and is reviewed with the code. A release step publishes it
to a wiki page and marks it for translation, and translations happen there with the Translate
extension. Interface messages are to go through translatewiki (planned; [UI](ui/practices.md) §1.4).

The wiki is Commons (the user, 2026-11-03). The guide is written from what the tool does today, not
from the existing `Commons:WLX Jury Tool` pages, which were barely written; the WLE Resources Center
pages may link to it. Nothing is published, by an agent or a release step, until the user decides.
