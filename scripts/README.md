# scripts/

Other folders: [`deployment/`](deployment/) (the release tools and their tests,
[deployment.md](../docs/deployment.md)), [`review/`](review/README.md) (CodeRabbit requests and
review triage) and [`backfill/`](backfill/) (the one-off `vote.voted_at` backfill from the access
logs, run on 2026-11-13; its docstring describes it).

## changelog-fragments.py

Folds the changelog fragments in `changes/unreleased/` into CHANGELOG.md at release (`fold`,
`--into HEADING`, `--dry-run`), validates them (`check`) and refuses a PR that adds a line under
CHANGELOG.md's Unreleased (`guard --base REV`, the Changelog workflow). The format is in
[changes/unreleased/README.md](../changes/unreleased/README.md); tests in
`test_changelog_fragments.py` (Python 3.8, the deployment workflow).

## run-with-prod-dump.sh

Dumps the production DB, restores it into a local MariaDB 10.6 Docker container on
`127.0.0.1:3307`, and starts the sbt dev server against it on **http://localhost:9100**
(`--port N` for another) — so you can test the current branch against real production data
without touching the live database. The user's to run: agents never run it against real data.
The restored copy holds real users' emails and password hashes: the app listens on 127.0.0.1
only and runs with `play.mailer.mock=true` (mail is logged, never sent), its thumbnail cache in
`${XDG_CACHE_HOME:-~/.cache}/wlxjury/thumbs` (production's `/var/www/jury-images` can't be created by a user on Linux), and the copy is the triage item of
[secure-coding](../docs/security/secure-coding.md) §22 (not anonymised).

**Requirements:** Docker (the script uses the `mariadb:10.6` image — no local `mysql` client
needed), sbt, and scalawiki published locally ([DEV.md](../DEV.md)).

**The dump.** Production's database takes no remote logins (switched off deliberately), so the
dump is taken on the server, with root's socket login, and copied here; the script then restores
it with `--skip-dump`:

```bash
# the script's dump file; sudo without a password on the server (otherwise dump to a file there with
# umask 077, scp it here, delete it there)
dir="${XDG_CACHE_HOME:-$HOME/.cache}/wlxjury"
# pipefail on the server: a failed mariadb-dump fails the command instead of leaving gzip's
# truncated output; the dump replaces the old one only when it is whole
(umask 077; mkdir -p "$dir" &&
  ssh <server> 'set -o pipefail; sudo mariadb-dump --single-transaction --quick --triggers --routines wlxjury | gzip' \
    > "$dir/prod.sql.gz.part" && gzip -t "$dir/prod.sql.gz.part" && mv -f "$dir/prod.sql.gz.part" "$dir/prod.sql.gz")
./scripts/run-with-prod-dump.sh --skip-dump
```

The script's own dump step (without `--skip-dump`) is for a database that does take a remote
login: it reads a `.env` file at the repo root (`WLXJURY_DB_HOST`, `WLXJURY_DB`,
`WLXJURY_DB_USER`, `WLXJURY_DB_PASSWORD`) and connects through an SSH tunnel (`ssh -L
3306:127.0.0.1:3306 <server>`). `WLXJURY_DB_HOST` is then `127.0.0.1:<port>` on Linux with Docker
Engine, and `host.docker.internal:<port>` with Docker Desktop (Windows, macOS, Linux or WSL2 with
Desktop).

**Usage:**

```bash
# Restore the dump in ${XDG_CACHE_HOME:-~/.cache}/wlxjury/prod.sql.gz → run sbt on http://localhost:9100
./scripts/run-with-prod-dump.sh --skip-dump

# Full flow, for a database that takes a remote login: dump → restore → run
./scripts/run-with-prod-dump.sh

# Dump and restore only — leave container running for manual inspection
./scripts/run-with-prod-dump.sh --dump-only

# Skip dump and restore entirely — use the already-running local container
./scripts/run-with-prod-dump.sh --reuse-container

# Another port for the app
./scripts/run-with-prod-dump.sh --reuse-container --port 9200
```

Pending migrations of the branch are applied to the copy at start (`db.default.migration.auto`).
Sign in with your own production account; to make it root on the copy:
`docker exec -it wlxjury-local-dev mysql wlxjury -e "UPDATE users SET is_root = TRUE WHERE id = <id>"`.

The container (`wlxjury-local-dev`) is left running after the script exits. To remove it:

```bash
docker rm -f wlxjury-local-dev
```

## local-images-maintenance.sh

Reports the size of the local image cache per modification month and prunes old files, with a
dry-run mode. Bash with GNU find; tests in `test_local_images_maintenance.py`. The usage is in
[deployment.md](../docs/deployment.md) ("The image cache folder"); `local-images-maintenance.sh help`
prints every option.

## story-coverage.py

The story coverage matrix ([testing practices](../docs/testing/practices.md) §9.4): which browser
tests (Playwright tags, `'@J-21'`) and Scala specs (`[J-27]` in a name) cite each story of
[`docs/testing/stories.md`](../docs/testing/stories.md). Python standard library only, no build;
a step of `ci.yml`. Fails on an unknown, retired or malformed ID, a duplicate row or a dead guide
anchor; reports the uncovered stories.

```bash
python scripts/story-coverage.py              # the matrix: stdout, target/story-coverage.md
python scripts/story-coverage.py --self-test  # on scripts/testdata/story-coverage/
```

## docs-links.py

The user guide's link check ([docs README](../docs/README.md) §5): every relative link, image
and `#anchor` of `docs/user` resolves (an explicit `<a id>` or a heading slug), an id is used
once, every `##`/`###` heading of a topic page has an id, and no heading follows an HTML line
(`<img>`) without a blank line (GitHub would show it as text); also the links into `docs/user`
from `README.md`, `docs/README.md` and the story catalogue. Python standard library only, no
build; a step of `ci.yml`.

```bash
python scripts/docs-links.py                        # the check
python scripts/docs-links.py --legacy-rev 96312a39  # also: the old guides' anchors are kept
python scripts/docs-links.py --self-test            # each failure on a small fixture
```

## varargs-widening.py

Scala 2.13.18's varargs miscompile check ([dependencies practices](../docs/dependencies/practices.md)
§1.2b), run on every Scala update: reads the log of a compile with `-Vprint:typer` and reports a
lifted varargs built with a narrower numeric element type than it is declared with. The compile
includes the positive control `testdata/varargs-widening/VarargsWideningControl.scala`; the script
fails when the control is missing (exit 2) or anything else is reported (exit 1). The sbt command
is in §1.2b. Python standard library only; tests in `test_varargs_widening.py`, a step of
`ci.yml`.

## coverage-summary.py, coverage_comment.py, coveralls-paths.py

Coverage reporting ([testing practices](../docs/testing/practices.md) §9.5), standard library
only. `coverage-summary.py` writes the Coverage job's summary and, with `--json`, the totals for
the PR comment; `coverage_comment.py` is `coverage-comment.yml`'s step, which validates that
file and creates or updates the PR's comment through `gh`; `coveralls-paths.py` writes the
reports' copies for Coveralls with repository-relative paths.

```bash
python scripts/coverage-summary.py --json target/coverage-summary.json --head-sha SHA [--pr N]
python scripts/coveralls-paths.py             # target/coveralls/cobertura.xml and lcov.info
python -B -m unittest discover -s scripts -p test_coverage_reports.py
```

## master_red.py

`master-red.yml`'s step ([workflow practices](../docs/workflow/practices.md) §6.6), standard library
only: after a CI run of master (a push or the weekly run) it reconciles the "CI fails on master" issue
with the latest finished CI run of master's head through `gh`: opens it or comments on it when that run
is red, closes it when it is green. `--dry-run --run-id N` takes CI run N as the trigger, reads the
state through the API and prints what it would send, sending nothing. Tests in
`test_master_red.py`, a step of `ci.yml`.

```bash
python scripts/master_red.py --dry-run --run-id N --repo owner/name
python -B -m unittest discover -s scripts -p test_master_red.py
```

## schema_parity.py

Compares a database's columns (`information_schema.COLUMNS`) with a freshly migrated one's and
flags a column `NOT NULL` in the target but nullable in the fresh schema the tests run on: a NULL
the code writes would fail there only (production's `users.password` until V98). For the release
rehearsal on the production copy; the steps are in [deployment.md](../docs/deployment.md)'s Release
checklist. Standard library only.

```bash
python scripts/schema_parity.py --print-query > columns.sql   # run it on both databases (mariadb -N -B)
python scripts/schema_parity.py fresh.tsv copy.tsv --ignore monument.id [--all]
python -B -m unittest discover -s scripts -p test_schema_parity.py
```
