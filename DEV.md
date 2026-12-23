## Running locally

Install JDK 17 and sbt, start a MariaDB (10.6 or 10.11), and set `WLXJURY_DB_HOST`,
`WLXJURY_DB`, `WLXJURY_DB_USER` and `WLXJURY_DB_PASSWORD`.

The app creates the tables (Flyway migrations), not the database or its user. Create them once
as MariaDB's root, with the names and password of those variables (here `wlxjury`):

```sql
CREATE DATABASE wlxjury CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE USER 'wlxjury'@'localhost' IDENTIFIED BY 'your-password';
GRANT ALL PRIVILEGES ON wlxjury.* TO 'wlxjury'@'localhost';
```

If MariaDB runs in a container, or with `skip_name_resolve`, the app's connection doesn't come
from `localhost`: create the user and grant to `'wlxjury'@'%'` (or the client's host or address)
instead.

`sbt run` refuses to start while migrations are pending, as a new database's are: start it as
`sbt -Ddb.default.migration.auto=true run` to apply them (`db.Migrations`).

scalawiki comes from GitHub Packages, which needs a token once: see "scalawiki from GitHub
Packages" below.

Then run the application with sbt

`sbt run`

the terminal will have the following output

```
$ sbt run
[info] Set current project to wlxjury

--- (Running the application, auto-reloading is enabled) ---

[info] p.c.s.NettyServer - Listening for HTTP on /0:0:0:0:0:0:0:0:9000

(Server started, use Ctrl+D to stop and go back to the console...)
```

Now open [http://localhost:9000](http://localhost:9000)

### scalawiki from GitHub Packages

scalawiki is a published release, `0.7.0` (`ScalawikiVersion` in `build.sbt`), from
scalawiki's GitHub Packages repository, which `build.sbt` asks last, after `~/.ivy2/local`,
Maven Central and `~/.m2` ([integrations practices](docs/integrations/practices.md) §2.1).
GitHub Packages wants a token even for a public package: create a **classic** personal access
token with only the `read:packages` scope (a fine-grained token doesn't work with its Maven
registry), and give it to sbt in one of two ways:

```scala
// ~/.sbt/1.0/github.sbt: global settings for every sbt build on this machine
credentials += Credentials("GitHub Package Registry", "maven.pkg.github.com",
  "<your GitHub login>", "<classic token with read:packages only>")
```

or in the environment variable `GITHUB_PACKAGES_TOKEN`. Don't put it in a global `GITHUB_TOKEN`:
`gh` gives that variable priority over its own login (`build.sbt` reads `GITHUB_TOKEN` too, for
CI, where the workflow sets it). Keep the token out of the repository. Without a token, only a
scalawiki published locally (below) resolves.

### Working on scalawiki and wlxjury together

To build wlxjury against a local scalawiki checkout, publish it locally under a version of its own
and ask for that version:

```bash
# in the scalawiki checkout
sbt 'set ThisBuild / version := "0.7.0-SNAPSHOT"' publishLocal
# in wlxjury
sbt -Dscalawiki.version=0.7.0-SNAPSHOT test
```

The `set` is needed: scalawiki takes its version from git tags (sbt-dynver), so an untagged commit
publishes under a version derived from the nearest tag (such as `0.6.4-…-SNAPSHOT`), which
`-Dscalawiki.version=0.7.0-SNAPSHOT` would not find. On Windows with the direct launcher, put
`-Dscalawiki.version=…` before `-jar`. A local publish of `0.7.0` itself would win over the
package (`~/.ivy2/local` comes first): publish only under a `-SNAPSHOT` version.

### Creating the root admin

There is no sign-up. On an empty database, set `WLXJURY_SETUP_TOKEN` (32 characters or more),
open [http://localhost:9000/setup](http://localhost:9000/setup) and create the first account,
root (`users.is_root`), with the token, an email and a password; root (or a contest's admin)
invites the others ([deployment](docs/deployment.md), "Accounts, invitations and the first
account"). On a database that already has users, make an existing account root with
`UPDATE users SET is_root = TRUE WHERE email = '...';`.

### Running against a copy of production

`scripts/run-with-prod-dump.sh` restores a production dump into a local MariaDB container and
starts `sbt run` against it on [http://localhost:9100](http://localhost:9100), with mail mocked.
Production's database takes no remote logins: the dump is taken on the server and restored with
`--skip-dump`. Options,
requirements and the personal data it holds: [scripts/README.md](scripts/README.md#run-with-prod-dumpsh).

### Running with docker-compose

The app and MariaDB in containers, without a local database:

```bash
sbt Docker/publishLocal            # the image wlxjury:local (scalawiki's package needs the token above)
scripts/docker/generate-env.sh     # random secrets in .env, kept on reruns
docker compose up -d --wait        # http://localhost:9000/setup, with WLXJURY_SETUP_TOKEN from .env
docker compose down                # down -v also deletes the database
```

What it sets, its limits and its CI test: [deployment](docs/deployment.md), "Run with
docker-compose". A published image (queued) will make the sbt step unnecessary for people who
only run the app.

## Development

### Auto-reloading
Interpreted languages like Python or PHP always run the latest source code that was modified by developer. That is not the case for compiled language like Java or Scala. However Play Framework supports auto-reloading if the source code changes and you try to open some web-page again. On new http request if source code is modified, changed files will be recompiled and the application will be reloaded.

### sbt Triggered compilation
The drawback of autoreloading is that recompilation will only happen on new page request. Using [triggered execution](https://www.scala-sbt.org/1.x/docs/Triggered-Execution.html) sbt can automatically recompile in the background the moment you save updated source code. To do that run sbt with command `~run`

`sbt ~run`

Application will start and will compile the changes in the background.

You can read more on sbt commands in the [sbt](https://www.scala-sbt.org/1.x/docs/Running.html) and [Play](https://www.playframework.com/documentation/3.0.x/PlayConsole) documentation. The app uses Play 3.0 and sbt 1.x.

### A shared compile cache for worktrees
With several worktrees of the repository side by side, a new worktree's first compile can come from a
cache the worktrees share, instead of taking about two minutes. Name a folder outside the repository,
e.g. `.sbt-remote-cache` beside the worktrees, pull before compiling and push after:

`sbt -Dwlxjury.remote-cache=../.sbt-remote-cache pullRemoteCache Test/compile pushRemoteCache`

Without `-Dwlxjury.remote-cache` (or `WLXJURY_REMOTE_CACHE`) the build doesn't use it, and it refuses a
folder inside the checkout. An entry is found only for the same JDK, sources, libraries and settings,
the compile after a pull checks every file as usual, and a push writes only an entry that isn't there
yet; deleting the folder is always safe. The pulled classes run as code: keep the folder writable by
you only (`chmod -R go-w`). Details: [workflow practices](docs/workflow/practices.md) §4.8.

### IDEs
One of the best IDEs for Scala is [Intellij IDEA](https://en.wikipedia.org/wiki/IntelliJ_IDEA). It has free and open-source Community edition and Scala plugin. Paid (or [available for free for open-source project communities like Wikimedia](https://lists.wikimedia.org/pipermail/wikitech-l/2016-May/085558.html)) Ultimate edition also provides additional support for Play Framework features like [template](https://www.playframework.com/documentation/3.0.x/ScalaTemplates) and [route](https://www.playframework.com/documentation/3.0.x/ScalaRouting) files.

[Metals](https://scalameta.org/metals/) brings Scala IDE features to VS Code, Vim, Emacs and other editors through the language server protocol.

Read more in the [Play](https://www.playframework.com/documentation/3.0.x/IDE) and [IntelliJ IDEA](https://www.jetbrains.com/help/idea/getting-started-with-play-2-x.html) documentation. Note that JetBrains IDE documentation on Play support assumes Ultimate edition, but parts of it related to Scala and Sbt features apply also for Community edition.

