# Identity, authentication and authorization

Every request resolves to exactly one **actor**:

| Actor | How it's identified | What it can do |
|---|---|---|
| **User** | Session cookie or bearer token | What their roles and room roles allow |
| **Guest** | Guest cookie, or IP address (server setting) | What the guest policy and room settings allow |
| **Anonymous** | Nothing | Listen in public or unlisted rooms; read public pages. Becomes a guest the moment it does something that needs an identity |

## Accounts

A **user** can have any number of **identities**: one local password credential, and zero or more OIDC identities keyed by `(provider, subject)`.

- **Registration mode** (a setting): `open` | `invite` | `closed`. OIDC providers have their own `allow_signup` flag. In `invite` mode local registration needs an [invite](#invites).
- **First user:** the first account created gets the `admin` role. Until it exists, the server shows a setup page.
- **Linking:** never link accounts automatically by email. A logged-in user links a provider explicitly from their account page (`intent=link`).
- **Guest upgrade:** when a guest registers or logs in, the server offers to **merge** the guest into the account. Merging moves their requests, queue entries and votes to the account, and the items the guest added (`items.added_by_guest_id`), which become the account's and are added to its library. Merging is offered only in the browser that holds the guest cookie, and only in cookie mode, because in IP mode several people can share one guest identity. (`GuestMerge`, `/api/me/merge-guest`: the guest is found by the request's `gid` cookie and must be a cookie guest, never an IP-mode one, and not banned server-wide; the user must be logged in by cookie in that same request. Every room the guest touched changes on its executor, so the live room and the database stay one: its queue entries of every state (requests and the history are entries), votes and skip votes become the user's, and where the user already voted on an entry, the user's vote stays. Entries keep the name a request was made under. Afterwards the guest's key is replaced, so the old cookie no longer works, the `gid` cookie is cleared, and `guest.merged` is audited; the guest's items (`items.added_by_*`) become the user's and get a library entry (`manual`, as the user's own add; an uncategorized video stays uncategorized and shows in the Uncategorized view; an entry already there stays as it was; new entries queue the quality re-encode like any library add); the items of the guest's **link and file requests** (its queue entries and history with `via` `youtube`/`upload`, collected per room before they change hands; items that still exist and haven't failed) are added to the user's library like a signed-in user's such request (`via` `youtube`/`upload`, no classification, an entry already there stays), also when someone else fetched the item first, and counted as `moved.requestedItems` (and in the audit row); the guest row stays, as its uploads still point at it. The web UI asks right after a password login or registration, and the account page offers it, e.g. after a provider login.)

### Deleting an account

Accounts can be deleted (Siggi, 2026-11-29: "Accounts should be able to be deleted."), by the user and by admins; before that they could only be disabled.

- **Who:** the user, in Settings → Account (`DELETE /api/me`, users only): an account with a local password confirms with it (`403 wrong_password`; it goes through the login backoff, `429 rate_limited`, and a wrong one is audited `auth.delete_failed`), one without types its username (`422 confirmation_mismatch`). Admins with *admin.users* in Admin → Users (`DELETE /api/admin/users/{id}`; the modal asks for the username typed out; the [no-escalation rule](api.md#admin) applies as for disabling; an admin may delete themselves this way). `404 user_not_found` for an unknown or already deleted account. **Last admin:** refused with `409 last_admin` when it would leave no enabled user holding the built-in `admin` role or *admin.users* (for a self-delete too). Audited `user.deleted` (actor: the admin or the user; target: the user id; details: the username at the time and how many rooms went with it).
- **Order** (`rooms/AccountDeletion`): the account is first disabled and logged out everywhere (so it can't act meanwhile), its room sockets end at once (`kicked` `session_ended`; the page starts over at the front page, logged out), the **rooms it owns are deleted** exactly as when an owner deletes one (listeners get the deleted-room fork/restore choice, outputs stop, custom cards go), then its alone room. In every other room where it has waiting entries, votes, skip votes, autoplay selections, a role or a ban/timeout, on the room's executor (so the live room follows): its **waiting entries (requests and suggestions) are removed** like a withdraw, its votes, skip votes, selections, membership and restrictions go, and the room's clients get the full state again. A running library import for it is cancelled and its uploads are deleted with their part files. Then one transaction removes the rest of everything personal (library, playlists with Liked Songs, alone session, play history, settings, password, linked identities, roles, sessions and API tokens; pending invites it made are revoked) and turns the user row into a **tombstone**; the profile picture file goes after the commit. If a step fails the account stays disabled and the delete can run again.
- **What stays:** the items it added (for everyone who has them; one nobody references any more falls to the normal [retention](library-and-ingest.md) cleanup), entries that played in other rooms (the room history), item links and pins, invites it made that were used, bans it made, audit rows. They point at the tombstone, which is shown everywhere as **"Deleted user"**: the actor shape `{kind: "user", id, name: "Deleted user", isGuest: false, deleted: true}` ([api.md](api.md)), no picture (the user placeholder), no link. The names entries were made under (`queue_entries.added_by_name`) are cleared, so nothing shows the old name.
- **Tombstone:** the `users` row stays (foreign keys and history stay valid) with `deleted_at` set, username `deleted:<id>` (not a valid username, so nobody can log in by it and the old username is free for a new registration), display name `Deleted user` (which no live account may choose, `invalid_display_name`), no email or picture, disabled. A deleted account isn't listed in Admin → Users or the users search, can't be found by username, and can't be the target of any action (`404 user_not_found`).

### Login and registration messages

Two server settings, `auth.loginMessage` and `auth.registerMessage` (Siggi, 2026-11-15): plain text the admin writes in Admin → Settings (*admin.settings*, audited like every setting), shown above the login form and above the register form. Empty by default (nothing shown); at most 2000 characters (code points); line breaks are kept (CRLF/CR stored as LF), surrounding whitespace dropped. The register message shows whatever `registration.mode` is, so a closed or invite-only server can say how to get an account or an invite. Anyone, signed in or not, reads both through `GET /api/auth/providers` ([api.md](api.md#auth-account-guest-identity)). The pages render them **as text**, never as HTML; only `http://` and `https://` addresses become links (new tab, `noopener noreferrer`), so markup and other schemes (`javascript:`, `data:`) stay visible text ([ui.md](ui.md#existing-features-in-the-new-ui)).

### Invites

While `registration.mode` is `invite`, local registration (`POST /api/auth/register`) needs an invite code (`invite`). (`Invites`, `InvitesApi`, [api.md](api.md#auth-account-guest-identity).)

- **Who:** holders of `users.invite` create invites and see and revoke their own; holders of `admin.users` see and revoke everyone's (admins hold both). `users.invite` isn't in the default role.
- **The code** is a 256-bit random token; only its SHA-256 is stored (`invites.code_hash`), so it is shown once, when created, with a registration link `{publicBaseUrl}/register?invite=<code>` (the page fills it in).
- **Single use:** the registration that uses an invite marks it used (`used_by_user_id`, `used_at`) in the transaction that creates the account, so two registrations with one code make one account; a failed registration (bad password, taken username) leaves it unused. The register audit row names the invite.
- **Lifetime:** 1 h to 30 days (default 7 days), optional note (who it's for, at most 200 characters). Pending invites can be revoked; used ones can't. Without `admin.users` a user has at most 50 pending invites.
- An invite whose creator's account is **disabled** can't be used. A creator losing `users.invite` doesn't void the invites already handed out (revoke them).
- In `open` mode a code isn't needed and is ignored; in `closed` mode nothing registers. Provider sign-up (OIDC/OAuth) follows its own `allow_signup` flag, not invites.
- Audited: `invite.created`, `invite.revoked`.

### Local passwords

- Hash with **Argon2id**, using Bouncy Castle's `Argon2BytesGenerator`. Parameters: m=64 MiB, t=3, p=1. Store the full encoded string, so the parameters can be raised later and old hashes rehashed on login.
- Minimum length 10; no composition rules. Login is rate-limited per IP (IPv6 by /64) and per username, with exponential backoff: per username 5 free failures, per IP 20, then each further failure locks that key for 1 s, 2 s, 4 s … up to 15 min; a key without failures for an hour starts over, and a successful login clears its username's count. A locked key gets `429 rate_limited` with `Retry-After`, even with the right password. Failures are written to `audit_log` (`auth.login_failed`), and the first refusal of each lock as `auth.login_throttled`. The account routes (setup, register, login/token) also have a per-IP request limit.
- Reset: an admin sets a temporary password (`password_credentials.must_change`); the user is logged out everywhere and, after logging in with it, is asked to choose a new one (`POST /api/me/password`, which needs the current password and logs out the other sessions). Admins can also create accounts with a temporary password. There is no email in v1.

### OIDC

Implement a minimal relying party; no framework.

1. **Discovery:** fetch `{issuer}/.well-known/openid-configuration` and the JWKS, and cache both. Refetch the JWKS when a token has an unknown `kid`. (`OidcDiscovery`: the document's `issuer` must match exactly and its endpoints follow the provider URL rules; only public signing keys are kept; discovery is cached 24 h and the JWKS 1 h, an unknown-`kid` refetch happens at most every 10 s per issuer, and a cached copy keeps being used while the provider is unreachable.)
2. **Authorization request:** authorization code flow with **PKCE (S256)**, plus random `state` and `nonce`, stored server-side and keyed by `state`. Redirect URI: `{publicBaseUrl}/auth/oidc/{slug}/callback`. (`OidcLogin`: `GET /auth/oidc/{slug}/start?intent=login|link&next=/path` redirects to the provider; the pending login lives in memory keyed by the state's SHA-256, is good for one callback and 10 min, and only at its own provider's callback; a binding cookie `oidc_login` (`Path=/auth/oidc/`, `HttpOnly; SameSite=Lax`) ties the callback to the browser that started it, against login CSRF; a link remembers the user and fails if someone else is logged in at the callback. PKCE S256 is used for plain OAuth2 providers too. Token request: public clients send `client_id`; with a secret, OIDC uses `client_secret_basic` unless the provider lists only `client_secret_post`, OAuth2 uses `client_secret_post`. Failures redirect to `/login?error=<code>` (or `/account/?error=<code>` for a link). With `popup=1` (logins only) the login runs in a popup window and ends at `/auth/popup-done`, or `/auth/popup-done?error=<code>` on failure, which reports to the page that opened it and closes ([ui.md](ui.md#single-page-app)).)
3. **Callback:** exchange the code, then validate the ID token:
   - signature against JWKS (RS256 and ES256; reject `none` and HS* unless explicitly configured),
   - `iss`, `aud`, `exp` and `iat` (±60 s), and `nonce`.
   Use Nimbus JOSE+JWT, unless you'd rather hand-roll it. (`IdTokenValidator`, run by `OidcLogin` after the code exchange: only signed tokens with an allowed `alg`, by default RS256 and ES256; HS* is never accepted, as no setting enables it; the key comes from the JWKS with one refetch for an unknown `kid`; `iss` exact; `aud` contains the client ID, with several audiences `azp` is required, and a present `azp` must be the client ID; `exp` and `iat` required, `exp` (and a present `nbf`) with 60 s of skew, `iat` within ±60 s of now; `nonce` equal to the login's; `sub` required. Failures redirect with `id_token_invalid`, or `provider_unreachable` when the keys can't be fetched.)
4. **Resolve the identity** by `(provider_id, sub)`: log in, link (when the intent is `link`), sign up (when `allow_signup` is on), or show an error. (`Identities`, run by `IdentityResolution` as the login's completion; `IdentityResolution.identityOf` is the one place that turns a provider's answer into an identity. **Login:** a known identity logs its user in (new cookie session, the browser's old `sid` session deleted, back to `next`); a disabled account → `account_disabled`. **Sign-up:** an unknown identity creates a password-less account with the default roles only when the provider's `allow_signup` is on (`signup_disabled` otherwise; `registration.mode` applies to local registration only), and never before setup (`setup_required`); the username comes from the username claim (else the display name), kept to the username alphabet and made unique with a number (`jane2`; `user` if nothing usable), the display name from the display-name claim. **Link** (`intent=link`): an identity of another account → `identity_in_use`; a second, different identity at a provider the user already has → `provider_already_linked`; back to `/account/?linked=<slug>`. Email is stored on the identity for the user's own list, never used to find an account. Sign-up and link take the account-creation lock and look again, so concurrent callbacks for one subject create one row. Unlinking (`DELETE /api/me/identities/{id}`) is refused with `409 last_login_method` when the account would have no password and no identity at an enabled provider.)
5. **Plain OAuth2 providers** (Discord, GitHub): use `claim_mapping_json`, which holds the userinfo URL and JSON paths for subject, username and display name. (`OidcLogin` fetches the userinfo URL right after the code exchange: `GET` with `Authorization: Bearer <access_token>`, `Accept: application/json`, `User-Agent: TogetherTunes` (GitHub's API refuses requests without one) and `Client-Id: <client id>` (Twitch's Helix API wants it; the client ID is public); `200` with a JSON object or array, no redirects, 15 s, 512 KiB. `IdentityResolution.identityOf` resolves the mapping's paths in it: `subject` must be a non-blank string or an integer (GitHub's numeric `id` is stored in plain decimal, so `583231`, `"583231"` and `583231.0` are one subject); `username`, `displayName` and `email` count only as strings. Anything else fails with `userinfo_failed`. Then step 4 applies as for OIDC. Identity resolution also re-checks that the stored userinfo URL and subject path are still the ones the login used. Examples: GitHub `https://api.github.com/user` with `subject: id`, `username: login`, `displayName: name`, `email: email`; Discord `https://discord.com/api/users/@me` with `subject: id`, `username: username`, `displayName: global_name`, `email: email` (scopes `identify email`); a list answer like Twitch Helix uses `data.0.id`.)

### Login providers

Any number of providers can be enabled at once, each with its own login button; a user can link several. Admins manage them at `/api/admin/providers` (*admin.providers*).

- **kind** `oidc` or `oauth2`, fixed at creation. **slug** (lower-case letters, digits, `-`, at most 32) is in the login URLs and the redirect URI `{publicBaseUrl}/auth/oidc/{slug}/callback`.
- **issuer:** required for OIDC (compared exactly with `iss`); for OAuth it only names the provider (default: the authorization endpoint's origin). Provider URLs must be `https` (`http` only for a loopback host).
- **client secret:** optional (public clients), write-only, stored encrypted with the server key (`client_secret_enc`, context `oidc_providers.client_secret_enc:<id>`).
- **scopes:** space-separated; OIDC must include `openid` (default `openid profile email`).
- **claim_mapping_json:** OIDC: optional claim names `username`, `displayName`, `email` (defaults `preferred_username`, `name`, `email`; the subject is always `sub`). OAuth: `authorizationEndpoint`, `tokenEndpoint`, `userinfoUrl` and `subject` (required), `username`, `displayName`, `email` (optional). Paths are dot-separated names; a number indexes an array (`data.0.id`).
- **enabled** (default on), **allow_signup** (default off).
- While a provider has identities, what gives its subjects their meaning can't change (OIDC: the issuer; OAuth: the userinfo URL and subject path), and it can't be deleted; disable it instead (`409 provider_has_identities`).

## Sessions

- **Web:** an opaque 256-bit token in cookie `sid` with `HttpOnly; Secure; SameSite=Lax; Path=/`. The DB stores only its SHA-256 hash. Sliding expiry of 30 days.
- **API / app:** the same tokens, of kind `bearer`, sent as `Authorization: Bearer …`. Both kinds slide: a use moves `expires_at` (written at most once a minute), and a slid `sid` cookie is re-sent with a fresh `Max-Age`.
- **CSRF:** for cookie-authenticated requests that change state (including guest-cookie requests), require the `Origin` header to match `publicBaseUrl`. In practice, for every method but GET, HEAD and OPTIONS, unless the request has an `Authorization: Bearer` header: an `Origin` that is present must be the origin of `publicBaseUrl` (so cross-site writes are refused even without cookies, which also covers login CSRF and IP-mode guests, whose IP is an ambient credential too), and a request carrying a `sid` or `gid` cookie must send it. Refusals are `403 origin_not_allowed`.
- **WebSocket:** authenticated by cookie (`sid` or `gid`) during the upgrade, with the same Origin check (a present `Origin` must match; none is accepted only without `sid`/`gid`). Bearer clients send `{type:"auth"}` as the first message.

## App login

Designed 2026-11-29 for the desktop and mobile apps ([apps.md](apps.md)). Apps never see a password and never embed a login form: they send the user to the server's own pages in the **system browser**, so an existing browser login is reused and every login method (password, OIDC, plain OAuth) works unchanged. This follows OAuth 2.0 for Native Apps (RFC 8252); the server is its own authorization server for its own apps only (no third-party clients, no client secrets).

- **Server info:** `GET /api/server-info` (anyone, no auth): `{name, version, apiVersion, publicBaseUrl, iconUrl, appLogin: {authorize, token, deviceAuthorization, scheme, tokenIdleSeconds}}`, so an app can check that the URL a user typed is a TogetherTunes server (and switch to `publicBaseUrl` when it differs), show the server's icon (the site logo) and find the endpoints.
- **Authorization code with PKCE** (the main flow):
  1. The app opens `GET {publicBaseUrl}/authorize?response_type=code&client_id=togethertunes-app&redirect_uri=…&code_challenge=…&code_challenge_method=S256&state=…&device_name=…` in the system browser (`ASWebAuthenticationSession` on iOS/macOS, Custom Tabs on Android, the default browser on Windows/Linux). Never an in-app web view.
  2. `/authorize` is a view of the web app: not signed in → the login view, then back; signed in → a **consent** page ("Allow the TogetherTunes app on *device name* to use your account?" with the account's name and picture, **Allow** / **Deny**). Guests and anonymous visitors can't authorize (they log in or register first).
  3. **Allow** (a same-origin POST with the session cookie and the Origin check) creates a one-time **code** (random 256 bits, stored hashed, valid **60 s**, single use, bound to the user, the client id, the exact `redirect_uri` and the PKCE challenge) and redirects to `redirect_uri?code=…&state=…`. **Deny** redirects with `error=access_denied&state=…`. An invalid request (unknown client, a redirect not allowed, no S256 challenge) shows an error page and **never redirects** (so the flow can't be used to send someone elsewhere).
  4. The app posts `grant_type=authorization_code&code&redirect_uri&client_id&code_verifier` to `POST /api/oauth/token` and gets `{access_token, token_type: "Bearer", expires_in, user}` (`user` in the same shape as `GET /api/me`; `expires_in` the seconds until the token expires if unused): an ordinary **bearer token** (the same kind as `/api/auth/token`'s, with sliding expiry) labelled with the device name, so it appears in Settings → Sessions with **Revoke**. No refresh tokens: the sliding expiry (30 days without use) keeps an app in use signed in. An app signs out by calling `POST /api/auth/logout` with its token, which revokes it.
- **Allowed redirects** (fixed, no registration): loopback `http://127.0.0.1:{port}/callback` and `http://[::1]:{port}/callback` with any port (desktop apps listen there for the one request; `localhost` is not accepted, per RFC 8252 §8.3), and the app's custom scheme `togethertunes://auth/callback` (mobile; universal/App links can't work, since every server has its own domain).
- **Device code** (the fallback, RFC 8628, for devices where the system browser is awkward: headsets, a desktop app over SSH, a phone whose browser isn't signed in): the app posts to `POST /api/oauth/device` and shows the **user code** (8 characters from an unambiguous alphabet, e.g. `BCDF-GHJK`) and `{publicBaseUrl}/link`; the user opens it on any signed-in device, enters the code (or follows `/link?code=…`), sees the same consent page and allows. The app polls `POST /api/oauth/token` with `grant_type=urn:ietf:params:oauth:grant-type:device_code` every `interval` seconds (`authorization_pending`, `slow_down`, `access_denied`, `expired_token`). Codes last **10 minutes**; wrong user codes are rate limited per user and per IP.
- **Errors** from the token endpoints use OAuth's JSON shape (`{error, error_description?}`: `invalid_request`, `invalid_grant`, `unsupported_grant_type`, …). They need no Origin header (no cookies are involved).
- **Audit:** `app.authorized` (user, device name, flow; never the token or code).
- The consent and link pages can't be framed (`Content-Security-Policy: frame-ancestors 'none'` on the web app's document), against clickjacking.

## Roles and permissions

Users get permissions only through **roles**. There are two built-in roles:

- `admin` holds every permission and can't be edited.
- `user` is the default role, given to every new account.

Admins can create more roles (e.g. "trusted", "moderator") and assign several to a user. A user's permissions are the union of their roles' permissions.

| Permission | Meaning |
|---|---|
| `admin.settings`, `admin.users`, `admin.roles`, `admin.providers` | Administration |
| `admin.jobs` | See every encode job with its log on the admin page's Jobs tab; retry failed jobs and cancel queued ones ([library-and-ingest.md](library-and-ingest.md#encode-jobs-page)). Any user sees the jobs of their own library's items without it |
| `ip.view` | See IP addresses anywhere: guests, sessions, audit log, room member lists |
| `library.upload` | Upload files |
| `library.youtube` | Import from YouTube |
| `library.viewAll` | Browse and search other users' libraries and playlists |
| `library.editAny` | Edit the metadata of any item |
| `library.purge` | Delete any item from the server immediately |
| `library.pin` | Pin items so their media is never deleted automatically ([media-types.md](media-types.md#views-auto-delete-and-pins)); admins always can |
| `rooms.create` | Create rooms |
| `rooms.moderateAny` | Act as moderator in any room |
| `rooms.customCards` | Upload custom card images for rooms this user owns ([media-types.md](media-types.md#custom-card-images)) |
| `output.overlayVideo` | Rooms owned by this user may re-encode music videos to add the QR overlay ([overlay.md](overlay.md)) |
| `users.invite` | Create [invites](#invites) and see and revoke one's own. Not in the default `user` role |

Server-wide feature switches (below) are checked **before** permissions: a disabled feature is off for everyone, admins included, until it is re-enabled.

Details:

- `admin` has no stored permission rows; it holds every permission by definition, including ones added in later versions. It can be granted and taken away, but the last enabled user holding it can't lose it.
- `user` can't be renamed or deleted, but its permissions and its default flag can be changed. It starts with `library.upload`, `library.youtube` and `rooms.create`.
- Any role except `admin` can be marked default (`roles.is_default`); new accounts get every default role.
- Role names are 1–32 letters, digits, spaces, `.`, `_` or `-`, start with a letter or digit, and are unique ignoring case.
- **No escalation through the admin pages:** granting or taking away a role, creating or deleting a role, and changing a role's permissions or default flag need the acting user to hold every permission involved; only holders of `admin` can grant or take away `admin`. A user can't manage (disable, reset the password of, change the roles of) another user who holds `admin` or any permission the actor lacks. Users can't disable themselves.
- Feature switches that gate a permission: `ytdlp.enabled` gates `library.youtube`, `overlay.enabled` gates `output.overlayVideo`. `metadataLookup.enabled` gates looking song details up online (no permission of its own: signed-in users who may edit the item; [library-and-ingest.md](library-and-ingest.md#looking-details-up-online)). The `outputs.*.enabled` switches gate output kinds directly. A permission check fails with `403 feature_disabled` if the feature is off, then `401 not_authenticated` for guests and anonymous visitors, then `403 forbidden` if the user lacks the permission. Guests never hold permissions; what they may do comes from the guest policy.

## Guests

### Identity assignment

A guest identity is created **lazily**: the first time an anonymous actor does something that needs one (vote, request, upload, YouTube import, suggest, vote-skip).

- **Cookie mode** (`guests.identifyBy = cookie`): generate a 256-bit token, set it in cookie `gid` (`HttpOnly; Secure; SameSite=Lax`, 1-year sliding expiry), and store its SHA-256 hash as `key_hash`.
- **IP mode** (`guests.identifyBy = ip`): the key is the client IP. IPv4 uses the full address. IPv6 uses the **/64 prefix**, because privacy extensions rotate the interface ID. Store the SHA-256 of the normalised key as `key_hash`, and the raw IP in `ip_last`.
  - Consequence: everyone behind one NAT or CGNAT address shares one guest, so they share one vote and one name. The admin UI should state this next to the setting.
  - The client IP is taken from `X-Forwarded-For` **only** when the connecting peer is in `http.trustedProxies`.
- Changing the mode doesn't migrate existing guests; new identities simply use the new mode.

### Names

- By default the server generates a name: `Adjective Noun`, from bundled word lists of about 300 entries each, title-cased, e.g. "Quiet Walrus". If the name is already used (ignoring case) by an active guest (one seen in the last 30 days), it draws again; after 5 tries it appends the smallest free number from 2 ("Quiet Walrus 2").
- If `guests.allowCustomNames` is on, the guest can choose a name when their identity is created, and can change it later.
  - Stored NFKC-normalised, whitespace trimmed and collapsed. Length 2–32 code points; letters of any script (with up to 3 combining marks each), digits, spaces and the punctuation ``.,'’-_!?&():;#+~``; at least one letter or digit. Otherwise `400 invalid_name`.
  - Rejected with `409 name_taken` if it matches (case-insensitively, after NFKC normalisation, ignoring extra spaces) any registered username or display name, disabled accounts included, so guests can't impersonate accounts.
  - Rejected with `400 name_blocked` if it contains an entry of the admin-editable blocklist `guests.nameBlocklist`, compared case-insensitively after NFKC with spaces and punctuation removed (so "b.a.d" matches "bad"; substring match, so entries should be specific).
- Guests are always shown with a **guest badge** in the UI. Ordinary users can't tell guests apart by anything except name and badge: no IP, and no IP-derived hints.

### Guest policy (server settings)

| Setting | Default | Meaning |
|---|---|---|
| `guests.enabled` | true | Off: logged-out users can only listen |
| `guests.identifyBy` | `cookie` | `cookie` \| `ip` |
| `guests.allowCustomNames` | false | |
| `guests.nameBlocklist` | `[]` | Words custom guest names must not contain (see [Names](#names)) |
| `guests.canVote` | true | Upper bound; each room can still switch it off |
| `guests.canRequestLibrary` | true | Request from the room owner's library |
| `guests.canUpload` | false | Upload files as requests; only on while `guests.canRequestLibrary` is (below) |
| `guests.canYoutube` | false | YouTube links as requests |
| `guests.uploadQuota` | 3 per hour, 500 MiB per item | Per guest **and** per IP, whichever is hit first |

Room owners control the same features for their own room, but only within these limits (see [rooms.md](rooms.md#guests-in-rooms)).

There is no setting that lets guests download media (the former `guests.download` was removed in M9, migration `0027`): a guest or anonymous visitor gets an item's media only while a room they are in plays it or plays it next ([libraries.md](libraries.md#media-access-rules)).

**Uploads need library requests** (2026-11-10, [rooms.md](rooms.md#uploads-need-library-requests)): `guests.canUpload` on needs `guests.canRequestLibrary` on. On the admin page, turning guest uploads on while guest library requests are off turns those on too, and turning guest library requests off while guest uploads are on turns uploads off too, with a notice; `PATCH /api/admin/settings` applies the same companion change and lists it in `"adjusted"` (both the wrong way in one patch: `400 invalid_setting`). A stored state that breaks it reads (and shows) as uploads off.

## IP address policy

IP addresses are **never** exposed to an actor that lacks `ip.view`. This holds everywhere: REST responses, WebSocket messages, exports, error messages, and the user's own session list.

- Only the `IpAccess` service reads IP columns, and it checks `ip.view` on every call. (Recording a guest's changed IP compares `ip_last` with the request's IP in SQL, which yields only "same or not"; a source-scan test fails if any other class selects an IP column.) General DTOs (`UserView`, `GuestView`, `SessionView`, `AuditEntryView`) have no IP field.
- Responses that include IPs for permitted viewers are separate endpoints or fields under `/api/admin/…`, and are built by `IpAccess`.
- Logs: application logs may contain IPs, since only server operators can read them. Anything shown in the UI goes through `IpAccess`.
- Test requirement: a test serialises every DTO type and fails if it finds a string that looks like an IP address.

## Server settings

These are all stored in the `settings` table and edited in the admin UI. Some are also config keys ([architecture.md](architecture.md#configuration)): there the config file (or its env var) only gives the default, and a value saved in the admin UI overrides it; resetting the setting goes back to the config's value.

| Group | Settings |
|---|---|
| Accounts | `registration.mode`, default roles, `auth.loginMessage` / `auth.registerMessage` (plain text, empty = none, at most 2000 characters, line breaks kept; [above](#login-and-registration-messages)) |
| Guests | see the table above |
| Library | `ytdlp.enabled` (the YouTube feature switch), `youtube.serviceUrl` (2026-11-28: the YouTube service's (YTSucks) base URL, `http(s)://` without user info, query or fragment; unset by default = YouTube unavailable, `503`; [library-and-ingest.md](library-and-ingest.md#youtube-caching)), `youtube.serviceToken` (its bearer token; default empty = no `Authorization` header, for a server on the service's allow list; **a secret**, handled like `mvfinder.headerValue` below; `ytdlp.cookiesFile` and `ytdlp.poTokenProviderUrl` were removed on 2026-11-28, cookies and PO tokens live in the service), `metadataLookup.enabled` (default true; a feature switch: off, every lookup route answers `403 feature_disabled` and the item page hides **Look up details**; it only works while TrackSplitter is installed, `tools.tracksplitter`) and `metadataLookup.autoOnUpload` (default true: look up the details of a signed-in user's new upload once it is ready and fill in only the empty fields; never for guests) ([library-and-ingest.md](library-and-ingest.md#looking-details-up-online), 2026-11-22), the link resolver ([library-and-ingest.md](library-and-ingest.md#links-from-other-music-services), 2026-11-22): `mvfinder.url` (MVFinder's base URL, `http(s)://` without query; empty = off), `mvfinder.headerName` (default `X-Api-Key`, an HTTP token), `mvfinder.headerValue` (default empty = no header; **a secret**: the settings API sends it as type `secret` with only `isSet`, never the value or a default, the audit log records only `"(changed)"`, validation errors never echo it, and it is never logged; the admin form is a password field, blank keeps it, **Clear** removes it), `mvfinder.prefer` (`song` default since 2026-11-22, or `music_video`; a stored value stays), `mvfinder.allowGuests` (default off) and `mvfinder.maxPerHour` (default 15, 1..1000, per user or guest), `youtubeSearch.maxPerHour` (default 60, 1..1000, per person; 2026-11-23: the YouTube searches of the header search and the search page, `GET /api/youtube/search`, separate from `mvfinder.maxPerHour`; [ui.md](ui.md#header-search)), `ingest.maxDurationSeconds`, `ingest.quickPreset` / `ingest.qualityPreset` (x264 presets, defaults from the config; a preset that doesn't give the reference avcC is refused, [library-and-ingest.md](library-and-ingest.md#presets)), `ingest.workers` (1..256, default from the config; resizes the ingest pool live: growing starts workers at once, shrinking lets running jobs finish), `ingest.maxUploadBytes` (bytes, shown in GiB; default from the config; applies to new uploads) |
| Retention | `retention.unreferencedDays` (default 14; 0 = never delete unreferenced items), `retention.videoUnviewedDays` (default 14, 0..36500; 0 = off: never-viewed movies and shows are purged that long after they were added), `retention.videoAfterViewHours` (default 72, 0..876000; 0 = off: movies and shows are purged that long after their most recent view), `retention.purgedEntryDays` (default 30, -1..36500; the library and playlist entries of items purged that long ago are removed; 0 = at the purge, -1 = kept forever; room history keeps its rows); pinned items are never purged by any of them ([libraries.md](libraries.md#retention), [media-types.md](media-types.md#views-auto-delete-and-pins)) |
| Storage | `storage.minFreeBytes` (bytes; the admin page shows and takes GiB; default 5 GiB, 0 = no check): adding media (uploads, YouTube fetches) is refused with `507 insufficient_storage` and queued ingest jobs wait while the data volume has less free space ([library-and-ingest.md](library-and-ingest.md#free-disk-space)) |
| Output encoding | `output.profile` (`720p30` \| `1080p30`) and `output.videoBitrateKbps` (500..25000, or unset = the profile's default: 3000 at 720p30, 6000 at 1080p30), defaults from the config (a configured bitrate equal to its profile's default counts as unset, so switching the profile alone gives that profile's default). Changing either one **re-encodes every item**: the admin page first asks, saying how many items will re-encode (`GET /api/admin/encoding`), and the change then applies without a restart ([library-and-ingest.md](library-and-ingest.md#changing-the-encoding-at-runtime)). The bitrate is the encodes' cap and normal rooms' stream rate. `output.audioOnlyBitrateKbps` (500..25000, default from the config, 800): the constant stream rate of audio-only rooms' program output (cards only); changing it re-encodes nothing and applies to outputs started afterwards |
| Media | `media.undoHours` (default 48, 0..8760; 0 = no undo; shown in the Library group of the admin page): how long the previous media version of an item is kept after an edit or re-encode, so whoever may edit the item can undo the change ([library-and-ingest.md](library-and-ingest.md#undo)) |
| Rooms | `rooms.requestHistoryDays` (default 90; 0 = never trim): how long rooms keep their history (the entries that played; the key kept its name from the request history it replaced) |
| Outputs | `outputs.rtmp.enabled`, `outputs.ts.enabled`, `outputs.hls.enabled`, `outputs.mp3.enabled` (all default true); `outputs.mp3.bitrateKbps` (default 128, 64..320): the MP3 output's bitrate, for encodes started after a change ([program-output.md](program-output.md#mp3-internet-radio-players)); `outputs.forceAutoOff` (default false): every room's outputs turn off automatically, whatever the room's `outputs.autoOff` says; `outputs.maxAutoOffMinutes` (default 60, 1..1440): the longest any output keeps running with an empty queue (until 2026-11-15 also without listeners); the room setting `outputs.autoOffMinutes` applies up to it ([program-output.md](program-output.md#auto-turn-off)). Before 2026-11-10 the cap was `outputs.rtmp.maxIdleStopMinutes` (RTMP only; migration 0017 renamed stored values) |
| Autoplay | `autoplay.maxStopAfterMinutes` (default 180, 1..1440): the longest a room's autoplay keeps topping up the queue with nobody in the room; `autoplay.maxStopAfterMinutesWithListeners` (default 15, 1..1440): the same for rooms whose `autoplay.pullListenersCount` is on (stream listeners count as people). The room setting `autoplay.stopAfterMinutes` applies up to the one that fits ([rooms.md](rooms.md#autoplay), [ui.md](ui.md#autoplay-from-playlists)) |
| Overlay | `overlay.enabled` (default false). Re-encoding music videos also needs the room owner to hold `output.overlayVideo`. `overlay.workers` (1..256) and `overlay.cacheMaxBytes` (bytes, shown in GiB; 0 keeps nothing), defaults from the config. `overlay.allowQualityPreset` (default false): when on, the next entry's overlay re-encode (made ahead) uses `ingest.qualityPreset`; the playing entry's catch-up always uses `ingest.quickPreset` (read when a job starts) |
| Fonts (the admin page's Fonts tab) | `cards.font` (unset = the bundled DejaVu Sans; `system:<family>` an installed font family, `upload:<id>` an uploaded font; anything else, or a family/upload that doesn't exist, is refused with `400 invalid_setting`; a value that stops being available falls back to the bundled font), `fonts.autoDownload` (default true): download a missing script font when a card needs it, `fonts.cjkVariant` (`jp` \| `kr` \| `sc` \| `tc`, default `jp`): how Han text without kana, hangul or bopomofo is drawn. Changing `cards.font` or `fonts.cjkVariant` makes the filler cards again and queues card-only re-encodes of the items whose cards change ([library-and-ingest.md](library-and-ingest.md#card-fonts)) |

## Stream URLs

VRChat players (and internet-radio players) can't send cookies or headers, so `.ts`, HLS and MP3 URLs identify the stream in the **path**. Public and unlisted rooms use the room's **slug** (not a secret: anyone who can find the room can find its streams); **private rooms** use a capability **token** (Siggi, 2026-11-10; [program-output.md](program-output.md#stream-urls)):

```
{publicBaseUrl}/live/{slug or token}.ts
{publicBaseUrl}/live/{slug or token}/index.m3u8
{publicBaseUrl}/live/{slug or token}.mp3
```

- Token: 128 random bits, base64url, one per `stream_outputs` row, never shaped like a slug. Only a private room's tokens open anything; the owner can rotate them (private rooms only) or disable the output. A room that becomes private gets fresh tokens. Never log a token in full.
- These endpoints need no session. Rate-limit them per IP, and cap concurrent connections per URL (default 64). As built (`output/LiveLimits`): per IP (IPv6 by /64) a burst of 60 requests, then 10/s, checked before the token lookup; 64 concurrent connections per token (`.ts` and MP3 streams, HLS requests in flight); both answer `429`.
- RTMP stream keys are entered by the owner and stored in plain text (`stream_outputs.rtmp_key`; Siggi, 2026-11-10: RTMP itself sends the key in plain text). The API sends the full key to the room's **owner** only (`rtmpKey`), who can reveal and copy it on the room page. Moderators get nothing about the key (no `rtmpKey`, `hasRtmpKey` or last 4; Siggi: "Moderators don't need to see the key period. Only the room owner.") and not the ingest URL either (a service may put credentials in it): the key and URL give access to the owner's account at the RTMP service. The push status detail they see has every URL replaced by `(ingest URL)` and no key hint (`RoomOutputs.moderatorDetail`). Keys stored encrypted by older versions (AES-GCM, context `stream_outputs.rtmp_key_enc:<output id>`) are converted once at startup (`output/LegacyRtmpKeys`). Keys are still never logged (invariant 6): not in the server log, the audit log, or ffmpeg's status detail (masked to `…` + last 4 for the owner). URLs in ffmpeg's lines and the logged target have their user info, query and fragment masked (`rtmp://***@host/app?…`, `RtmpPusher.maskUrlCredentials`). Tokens and keys never go into the audit log (`room.output_created/updated/deleted/token_rotated` name the output, its kind and which fields changed); the RTMP URL is left out too.
