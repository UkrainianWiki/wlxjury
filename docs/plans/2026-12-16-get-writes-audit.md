# GET routes that change state: audit and follow-ups (recorded for later)

**Status:** audit done (2026-12-16, read-only, on master `d74f22b7`); follow-ups recorded, not
scheduled. The maintainer decided to keep them and plan them later; nothing below is built.
Related: [secure-coding](../security/secure-coding.md) §11 ("a GET handler changes nothing"),
[test levels](2026-12-15-test-levels.md) (`fixture-once-per-spec` relies on reads not writing).

## Findings

Every GET route was read: the 111 GET lines of `conf/routes` (95 actions), the Tapir GETs under
`/api` (`/api/graphql` answers a non-POST with 405), the OAuth routes, the enabled filters and the
scripts' network calls. Writers in `app/` (INSERT, UPDATE, DELETE, REPLACE, `Job.insert`,
`WriteTx.write`, `DB.localTx`, `jobs.enqueue`) were traced from each action.

- **No GET enqueues a job, and no route is `+ nocsrf`.** Every script POST sends `Csrf-Token`;
  polls are GETs of read-only endpoints.
- **Three GET paths write to the database; none is a CSRF-able violation:**

| # | Route | Writes | Who | Assessment |
|---|---|---|---|---|
| 1 | `GET /wikipedia/commons/thumb/*path` (`ImageProxyController.serve`) | on Wikimedia's 404 for a stored file's thumbnail, `CommonsFileCheck` stores Commons' answer: a deleted file's `deleted_at`, its open rounds' votes moved to `vote_aside`, `DeletedFiles.settle`; a renamed or re-uploaded file's info and `image_renames` | any signed-in viewer (`Secured.mayView`), for any file in the database | low: designed so ([deleted and renamed files](2026-10-22-deleted-renamed-files.md) §3a); idempotent (1 h cooldown, `deleted_at IS NULL`); the session cookie is SameSite=Lax, so a cross-site `<img>` carries none; the outcome is Commons' answer. Not listed as a §11 exception |
| 2 | `GET /oauth/:provider/callback` | `user_identity` insert, relink or touch; wiki account verified; an invitation accepted (`acceptByProvider`) | the provider's redirect, with this session's `state` | info: a documented §11 exception. Residual: the start route `GET /oauth/:p/login` can be triggered cross-site; with a provider that consents without a prompt it can sign a signed-in person into the account their own identity resolves to and accept their own pending invitation |
| 3 | any `/api` GET with a Bearer token | `api_token.last_used_at`, at most once a minute | the token's holder | info: a browser never sends a Bearer header cross-site |

- **Other side effects:** on a cache miss the image proxy downloads and stores every served width
  of a file, for any viewer and any file (as row 1); in-memory caches (categories, region and
  round-image counts, the proxy's viewer map); `showImportUsers` consumes a one-shot import result;
  session-only changes (the contest switch on page GETs, `SessionLifetimeFilter`, the style cookie,
  the CSRF token, OAuth flow keys). `ImageController.images` counts the contest's Commons category
  on every page view on Play's default pool (`withAuth`), not the blocking one: a performance
  issue, not a state change.
- **The planned guard G3b** (GET actions with mutating names allowlisted, §11) would have caught
  none of the three rows; a source-only call-graph scan is unreliable (method names collide across
  objects; injected services need their types).

## Follow-ups, not scheduled

1. **Docs.** List rows 1 and 3 as §11 exceptions with their reasons; mention row 1 in the db
   practices; record row 2's residual in the [security register](../security/register.md) (it is
   a password- or link-trust residual of the kind the OAuth-only sign-in plan documents rather than
   patches).
2. **Guard `security.GetReadOnlySpec`** (Docker): the app on a second MariaDB account with only
   `SELECT, CREATE TEMPORARY TABLES` (migrations off, jobs inline, background tasks off), a fixture
   of rounds in every phase with votes, comments, jobs, a series grant and tokens; every GET route
   enumerated from the router (as `RouteAuthSpec` does), ids filled from the fixture, requested as
   root, a contest admin and a juror; fail on a 5xx or MariaDB error 1142, every route run or
   skipped with a reason, rows 1–3 allowlisted by action. Optionally compare `Com_insert`,
   `Com_update`, `Com_delete` and `Com_replace` around each request. Gaps: row 1 runs on another
   thread after the response (it needs a fake `CommonsSource` that answers "missing"), file-cache
   writes, paths the fixture does not reach. A narrow source-scan companion: no `WriteTx.write`,
   `DB.localTx`, `autoCommit` or `jobs.enqueue` directly in a GET action, `ImageProxyController.serve`
   allowlisted.
3. **Option (a): scope row 1.** Check a file, and fill the image cache, only for files of a contest
   the viewer belongs to. An authorization change: negative tests (another contest's member, an
   inactive membership, signed out).
4. **Option (b): the Commons category count.** Move `ImageController.images`' count onto the
   blocking pool (`withAuthOn`) and cache it, as `newFilesCount` is cached.
