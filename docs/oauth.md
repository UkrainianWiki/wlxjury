# Sign-in with Google and Wikimedia accounts

Besides the email (or wiki account) and password, jurors can sign in with a Google account or a Wikimedia account. It is **off** until configured (below). It only signs in to an **existing** jury account, by S2's rules (invitations only): organizers still invite jurors, and a sign-in that matches no account is refused ("ask your contest organizer to invite you"); no account is ever created by it. An invitation or a password link can also be accepted with either, whatever address it has ([below](#accepting-an-invitation-or-a-password-link)).

Port notes (what changed from the `oauth-login` branch, what is open): [plans/2026-11-03-oauth-login-port.md](plans/2026-11-03-oauth-login-port.md).

## How an account is found

After the first sign-in, an identity is linked (table `user_identity`, V87) by the provider's stable account id (`sub`): changing the email at Google or renaming the Wikimedia account doesn't matter. A deleted account is never signed in to.

The first time, it is linked to the one jury account that its provider names, **only if nobody else may hold that account** ([security/secure-coding.md](security/secure-coding.md) §14). Root accounts follow the same rules.

- **by email**, if the provider is authoritative for it: Wikimedia's confirmed email (if the consumer may read it; like Google's flag for other domains, it is a one-time confirmation, accepted because the wiki confirmed the address to the account holder and a change of address needs a new confirmation there); Google's verified email only for a Gmail address (`@gmail.com`, `@googlemail.com`) or a Google Workspace account (an `hd` claim). For any other address Google's flag says nothing about who holds the address now, so a Google sign-in neither matches nor verifies it: the person accepts the mailed invitation, links Google on their profile, and signs in with it after that. The account must have a **verified** email (an accepted invitation or link), or **no password and a live invitation or password link** to that same address: the sign-in then accepts that link as following it would (the email verified, pending invitations of that address applied, other links revoked, every session and API token ended), without setting a password, in one transaction.
- **by wiki account** (the Wikimedia username, with underscores, a `User:` prefix or a lower-case first letter, but otherwise exactly as MediaWiki has it: `FooBar` is not `Foobar`, `José` is not `Jose`): only an account nobody has ever held (`User.unclaimed`: no password, no email, its wiki account never verified, no Google or Wikimedia account linked now or before). Otherwise a renamed Wikimedia account's old name, registered by someone else, could open it.

Otherwise the sign-in is refused with a message saying what to do (accept the invitation, sign in with the password and link from the profile, or ask the organizer). Two jury accounts that match are refused: one with the wiki account and another with the email; two with the same wiki account go to an **account chooser**: the user picks theirs; one nobody has ever held is linked at once, any other account after its password or a link mailed to its verified address (root accounts are never listed). A sign-in by a Wikimedia account whose username is the account's wiki account marks that wiki account verified; one whose username moved away from the verified wiki account clears the verification.

A password that is switched off for the account ([below](#passwords-switched-off)) still counts as one in these rules: they ask whose account it is, not how it signs in.

A signed-in user links or unlinks accounts on their own profile (the user name in the menu), **Linked accounts**. The Link buttons carry the page's nonce, and an account with a password and an unverified email may not link. Linking a Wikimedia account verifies the user's wiki account if it is that username; if the user has none, a page asks before setting it (the name comes from the linked account, never a form), refused if another jury account has it; another, organizer-set name stays (the conflict-of-interest filter reads it): the organizer changes it. A changed name ends the account's other sessions. **Unlinking** the account's only way to sign in is warned of beside the button, and refused from a page that didn't warn. It ends every other session of the account and leaves a tombstone (`user_identity.unlinked_at`): a first sign-in never links that provider account again, by email or wiki account; only its holder's own profile does. The chooser lists an account only if a session can name it (an email, or a wiki account of its own); an email-less placeholder whose wiki account is shared is "ask your organizer". Accepting an invitation or password link unlinks every identity of the account but the one it is accepted with, and so does root's "reset password" once its link is mailed, ending the account's sessions with them (an account without an email, which no link reaches, or a failed mail keeps its identities); so does an admin's or root's change of another account's email (password or not), and an admin's change of another's wiki account unlinks its Wikimedia accounts. A root link or sign-in is logged at WARN.

## Accepting an invitation or a password link

On a host with a provider, the link's page has its button beside the password form. The link is the proof, as it is for setting a password, so any Google or Wikimedia account will do, whatever its address:

1. The page (`GET /invitation/<token>`) puts the link's hash and a nonce in the session; its buttons lead to `GET /oauth/<provider>/accept?n=<nonce>`.
2. The start keeps the hash with the flow, so the link accepted is the one the person left with, also if another link's page is opened meanwhile.
3. The callback checks the link again, uses it and links the identity, in one transaction (`AccountTokenService.acceptLinkByProvider`). The account's password is cleared, its other sessions, API tokens, identities and unused links end, and pending invitations give their roles. A mailed link verifies the account's email; a shared one leaves the email and the wiki account unverified, except that a Wikimedia account of that very name verifies the wiki account.

A provider account that is, or was last, linked to another jury account is refused ("already linked to another jury account"). After a refusal, or a sign-in cancelled at the provider, nothing has changed and the link still works. The rules and the accepted risks: [security/secure-coding.md](security/secure-coding.md) §14.

## Passwords switched off

Passwords can be switched off for a contest (its admins, **Passwords in this contest** on the users page) or for the whole installation (`wlxjury.auth.passwords`, [deployment.md](deployment.md#passwords)). An account that may use none ([security/secure-coding.md](security/secure-coding.md) §3) signs in with a provider only; a link's page then has the buttons without the password form. An account with a linked sign-in accepts an invitation like any other, which unlinks its other identities.

On the own profile, an email change and a first password then need a sign-in at a provider in place of the current password: **Confirm with Google** or **Confirm with Wikimedia** (`GET /oauth/<provider>/confirm`) goes to the provider and back, with an identity already linked to the account. It is good for 10 minutes; so is having just signed in with the provider. On a host that offers no provider there is no button, and the save is refused.

## Sessions

A Google or Wikimedia sign-in makes the same session as the password (S3): the account's id and `auth_version`, the sign-in time, the 1-year absolute and 1-month idle limits, kept signed in (the sign-in form's default; the buttons are links, without the checkbox). "Sign out everywhere", a password or email change and root's "End sessions" end it too. The callback of linking an account from the profile must come back to the same, still valid session that started it. Accepting an invitation or password link signs in to the link's account, in the link's contest, with a new session, whoever was signed in in that browser.

## Security notes

- The state (against login CSRF), the PKCE verifier and the OpenID Connect nonce wait in the signed session between leaving for the provider and its callback, which always drops them; a callback without its flow, with another state, of another provider or after `oauth.flowTimeout` is refused before any code is traded.
- The starts (`GET /oauth/<provider>/login`, `/link`, `/confirm`, `/accept`) are links: a navigation to the provider, so the CSP's `form-action 'self'` stays as it is (a POST form leaving for the provider would need the providers' origins in `form-action`). They change only the session's flow keys. Unlinking is a POST with the CSRF token.
- `/link`, `/confirm` and `/accept` start only from their own page: with the nonce that page put in the session, and not if the browser says another site sent the request (`Sec-Fetch-Site`). `/accept` takes the link from the session, never from its address, and uses nothing up: only the callback does.
- The link's page writes two session keys on a GET, `oauth.accept.link` (the link's SHA-256, never its value) and `oauth.accept.nonce`: in the visitor's own cookie only, for a link that may be used, on a host with a provider. They stay after a cancelled or refused sign-in, so that the open page's buttons still work, and go with the new session a sign-in makes.
- `returnTo` passes `Secured.safeLocalPath` at the start and again at the callback.
- The callback answers `no-store` and `Referrer-Policy: no-referrer` (its URL holds the code), and redirects at once. Users see message keys only; `security.account` log lines carry account ids, our own step names and the provider's error code at most (no email, username or provider text).
- At most `oauth.maxConcurrent` exchanges with the providers run at once (the callback is public); another callback is refused (`oauth.busy`).

## Hosts

The session cookie belongs to the host the user is on, so the provider has to send the user back to that same host. The app builds the redirect URI from the request's host, but only for a host listed for that provider here (exactly, lower-cased); the host must also be in `wlxjury.allowedHosts` (`AllowedHostsFilter`). For each host and provider, register this redirect URI:

```
https://<host>/oauth/google/callback
https://<host>/oauth/wikimedia/callback
```

A sign-in button appears only on hosts with credentials for that provider.

## Google

1. In the [Google Cloud console](https://console.cloud.google.com/), create or pick a project. Under **Google Auth Platform**, set up branding (app name, support email). Scopes: only `openid`, `email` and `profile`, which need no Google review.
2. **Clients → Create client → Web application.** Add the Google redirect URI of every host to **Authorized redirect URIs**. One client serves all hosts.
3. Set the client ID and secret as environment variables, and list the hosts:

```hocon
oauth.google {
  clientId = ${?WLXJURY_GOOGLE_CLIENT_ID}
  clientSecret = ${?WLXJURY_GOOGLE_CLIENT_SECRET}
  hosts = ["jury.wle.org.ua", "jury.wlm.org.ua"]
}
```

## Wikimedia

A Wikimedia OAuth consumer has a single callback URL, so each host needs its own consumer.

1. Propose an OAuth 2.0 consumer at [Special:OAuthConsumerRegistration/propose/oauth2](https://meta.wikimedia.org/wiki/Special:OAuthConsumerRegistration/propose/oauth2) on Meta-Wiki:
   - **OAuth "callback" URL:** the host's Wikimedia redirect URI. Leave "Allow consumer to specify a callback" unchecked.
   - **Client is confidential:** checked.
   - **Types of grants:** "User identity verification only, with access to real name and email address, no ability to read pages or act on a user's behalf." Without the email part, sign-ins still work through a verified wiki account, but not through the email.
2. Wait for the consumer to be approved (this can take days). Until then only its owner can use it, which is enough for testing. A consumer proposed as "for use only by" its owner is approved at once.
3. Add the host's client:

```hocon
oauth.wikimedia.clients = [
  { host = "jury.wle.org.ua", clientId = ${?WLXJURY_WIKIMEDIA_WLE_CLIENT_ID}, clientSecret = ${?WLXJURY_WIKIMEDIA_WLE_CLIENT_SECRET} }
  { host = "jury.wlm.org.ua", clientId = ${?WLXJURY_WIKIMEDIA_WLM_CLIENT_ID}, clientSecret = ${?WLXJURY_WIKIMEDIA_WLM_CLIENT_SECRET} }
]
```

## Production

Put the `oauth` settings in `/etc/wlxjury-runtime/production.conf` and the variables in `runtime.env` (see `conf/wlxjury/*.example` and [deployment.md](deployment.md)). Secrets must stay `${?VARIABLE}` references. No tool checks `production.conf` for literal secrets: the deployment tool's check runs only when adopting the legacy install, on its copied `conf/` ([deployment.md](deployment.md)), and the infra template writes only `${?VARIABLE}` references. Then restart the service. The `user_identity` table comes with migration V87. The deployed template lives in `wlxjury-infra` (`production.conf.j2`): its `oauth` block and variables are a pre-deploy item there.

## Local testing

Run the app with `-Doauth.scheme=http`, use `localhost:9000` as the host and list it for the provider. Google accepts `http://localhost:9000/oauth/google/callback` as a redirect URI. For Wikimedia, propose an owner-only consumer with that callback. The specs never call the providers: `OAuthControllerSpec`, `OAuthAcceptSpec`, `LinkPageProvidersSpec`, `AccountHandoverSpec` and `OAuthRouterSpec` use fakes, `ProvidersSpec` runs the real providers against a local fake server.

## Implementation

- `controllers.OAuthController`: the login, link, confirm, accept, callback and unlink actions; `controllers.ProviderProof`: the confirmation in the session; `controllers.LoginResults`: the session a sign-in makes, shared with `LoginController`, whose `invitation` renders the link's page.
- `services.oauth`: the providers on top of the [Nimbus OAuth 2.0 SDK](https://connect2id.com/products/nimbus-oauth-openid-connect-sdk) (no pac4j, which S10 removed).
  - `GoogleProvider` (in the module `accounts-email`) is OpenID Connect: discovery (at start when Google is configured, else not at all), plus an ID token checked against Google's keys, issuer, client and nonce (`GoogleIdTokens`, a value `GoogleIdTokensSpec` checks without a server).
  - `WikimediaProvider` is MediaWiki's OAuth 2.0 and reads `/oauth2/resource/profile`.
  - `IdentityLinker` finds the account, by the rules above.
  - `OAuthSettings` reads the `oauth` block; `OAuthProviders` holds the providers and the exchange turns.
