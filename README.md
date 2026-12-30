# Islandia SocialAddon

Fork of Elytrium LimboAuth SocialAddon, based on commit
`1bd5d1a332f4ffc42bc1c84299e4c00cbab7093d`. Version: `1.0.11-islandia.20`.

## Build and verification

Use JDK 21 and `./gradlew test check shadowJar`. The plugin retains Java 17 target
compatibility; the Islandia deployment runs Velocity on Java 25. The build keeps
the original fork's Checkstyle, SpotBugs and license checks. SpotBugs additionally
resolves the matching official LimboAPI runtime JAR for relocated types omitted
from the public API artifact; it is not packaged in SocialAddon.

## Account linking

Set `main.telegram.contact`, `main.discord.contact` and `main.vk.contact` to
explicit public HTTPS bot links, or leave them blank to discover the links from
the authenticated bot identity. Telegram uses getMe.username, Discord uses the
connected bot user ID, and VK uses the token community ID. Explicit valid links
take priority; invalid explicit links are rejected. Disabled services stay hidden.
Bot contact discovery runs during startup, without network I/O in a command.
Every authenticated player is invited once after the first real backend connection,
including registration, password login and restored authentication sessions.
The connection event only queues the invitation; an existing background task
reads links and sends it every two seconds. If bot identity is still loading,
the invitation waits up to two minutes. Exit, timeout and reload cancel pending invitations;
links are read again before sending and linked providers receive a green checkmark.
The announcement text uses the same lime color as LimboAuth login success.
White brackets remain distinct from the provider colors; stale database replies
cannot announce into a later login.
Server switches do not repeat the invitation; an empty retained SOCIAL row does
not suppress it. All clients use the same palette. Telegram is aqua (`&b`),
Discord is blue (`&9`), and VK is dark aqua (`&3`). The commands `/addtg`,
`/addds` and `/addvk` display the corresponding provider. Use `/addsocial` for all.

With shared identity the proxy waits for an approved and consumed login.
Each invitation has five minutes from issuance, including all confirmations.
Use `/addsocial` or a provider command at any time to request fresh links.
Commands run immediately in the background, independently of the greeting timer.
Overlapping requests share one database read and only the latest menu is shown.
The proxy caches the set of linked providers for one minute per connection.
Linking, unlinking and disconnecting clear that snapshot. Links are always issued anew.
Reissuing a provider link cancels the previous request for that provider.
Disconnecting cancels all requests. Keep the addresses private.

A fresh password and any required second factor permit direct linking.
Cached or trusted logins can confirm the account pair through an existing
email address or Telegram account after OAuth or bot consent. Adding Telegram
itself requires email for this step. The website asks for an explicit decision
without opening a web session. The final action always belongs to the original
Minecraft connection. A second factor verified at login is never requested again
for this flow. If no eligible proof is available, selecting an unlinked service
or requesting its menu shows a plain text hint once per request. The player
can type `/addsocial reauth` to clear automatic login and reconnect with a
password. Clicking a service never clears automatic login.

- Telegram receives a `start` token when the user starts the bot. VK receives a
  `ref` value when the user begins or continues the private conversation. Both
  ask the account holder to confirm the game nickname before prompting the player.
- Discord uses the Islandia account page and OAuth. Register
  `https://islandia.su/api/identity/discord-callback` on the Discord application
  (use the corresponding public origin for another deployment). At bot startup
  the application ID and exact redirect URI are checked against the Discord API.
  Only if Discord omits the optional URI list, a verified registration can be
  declared with `main.discord.oauth-redirect-ready`. It defaults to false. When
  the callback is missing, discovery fails, or required roles are configured,
  the game menu marks the service unavailable.
- The original player connection receives the external identity, a confirmation
  button and a decline button. Only this connection can finish. Each step has a
  distinct single-use credential. Sites and bots never receive the game button
  token. A security-operation lease serializes conflicting website changes.
  The proxy rejects account swaps and sends the account menu after binding.
- For independent website linking, send `!account link <nickname>` in a private chat.
  A signed-in player checks the account shown before confirming the invitation.
  Standalone deployments retain the original in-game code challenge.

Unknown or incomplete text commands receive help. Unlinked users get linking
instructions, linked users get the account keyboard. Commands ignore surrounding
whitespace and case; recognized text buttons are handled once. Unlinking one
provider preserves other links and security settings, refuses blocked or 2FA-enabled
accounts and runs side effects only after a successful database write.

Provider availability is reported by the runtime status file, not by the command
usage text. Startup logs list the enabled flags and report invalid or missing
public contacts. Failures log sanitized API codes or exception types, including
polling failures. Bot request errors include safe operation, SQLState and vendor
code independently of debug; raw responses and exception messages are never logged there.
Deploy the service-worded configuration together with the plugin sources.

Join and leave notifications read links and prepare messages on a dedicated
worker after backend connection/disconnection. Proxy events only submit work;
the queue holds at most 64 tasks and discards queued work older than 30 seconds.
Disabled notifications skip the read. Disconnect/reload invalidate pending join
notifications before any optional SQL. Reload/shutdown stop the worker and discard
late results. A blocked optional database call can still occupy that one worker
until the database driver returns; it cannot occupy the event caller.

Authentication checks for blocked accounts and enabled 2FA remain on the
authentication path. Blocked accounts cannot enter the passwordless confirmation
branch. Pending confirmations are consumed once and removed even when a player
leaves from Limbo without a backend connection. Reload/shutdown cancel remaining
confirmations; they never complete them as authenticated. Registration, response
consumption and stop share one ownership lock, so a late availability result
cannot publish a new waiting confirmation after shutdown. Duplicate pending
requests are rejected instead of replacing an existing waiting event.

## Islandia account service

The deployment sets `ISLANDIA_IDENTITY_ENABLED` and supplies the web service URL,
the public account URL and a shared service key to the proxy. The private HTTP
listener verifies the existing LimboAuth password and native TOTP.

The add-on queues its check after LimboAuth in the LimboAPI login queue. A cached
login that requires a fresh password returns to LimboAuth on the same connection.
After password verification, a protected player on a new IP waits in the configured
authentication world. The identity service gives the player five minutes to answer
and records the IP only after the first backend connection succeeds.

The site handles confirmation, recovery and changes to linked channels. Staff assignments are synchronized through marked
LuckPerms groups so purchases and independent grants retain their own sources.
Only HTTP 200 with a complete UUID-to-string-array JSON object is accepted as a
Staff assignment snapshot. An explicit `{}` clears managed assignments; missing,
blank, malformed and unsuccessful responses preserve the previous assignments.
The complete snapshot is validated before any LuckPerms changes. A failed user
save is retried even when the loaded user already contains the unsaved changes.

Staff cannot grant the retired game group or its legacy alias. A stale request
leaves that player's current assignment unchanged and pending. Other valid
assignments in the same snapshot still synchronize.

Group synchronization keeps retrying every 30 seconds. Its first failure, a change
of failure reason and a five-minute reminder include the safe HTTP status or error
type, the fetch/apply stage and sanitized stack locations. Upstream messages,
response bodies and credentials are omitted. A successful complete pass reports
recovery once; partial failures do not report success.

## Provider lifecycle

Each enabled provider has its own startup/retry worker and bounded outgoing queue.
Authentication listeners and the database are installed before external clients
start. Provider failures never block proxy initialization. Retries back off from
5 to 60 seconds; Telegram/VK polling also retries independently. An unavailable
provider does not disable an account's stored 2FA setting or bypass authentication.
If no linked provider can receive the confirmation, login is cancelled clearly.
Messages queued for over 30 seconds are discarded. Reload/shutdown stop owned
workers and clients and reject old callbacks.

Telegram uses a validated HTTPS origin in `main.telegram.api-url`, defaulting to
`https://api.telegram.org`. All identity, polling, message and callback requests
use that origin. The Islandia Cloudflare relay supports the monitoring bot's
`BOT_TOKEN` and a separate account bot's `SOCIAL_BOT_TOKEN`. Webhooks are not
silently deleted; polling requires no configured webhook and one active poller.
The relay accepts the lowercase method names used by this SDK.

`ISLANDIA_SOCIAL_STATUS_FILE` selects an atomic JSON status file (default:
`plugins/limboauth-social-addon/status.json`). Version 1 contains `started_at`,
`updated_at` and exactly the fixed provider names `telegram`, `discord`, `vk`.
Each provider has a boolean `enabled` and a state `disabled`, `starting`,
`available` or `unavailable`. No tokens, contacts, account identifiers or raw
upstream exceptions are published. The snapshot updates every five seconds.
Telegram/VK availability requires successful polling within 90 seconds; Discord
requires a connected gateway. This reports integration health, including token,
relay and network errors, not a generic public website probe.

The accompanying infrastructure patch consumes this contract, exports metrics
and routes incidents through the existing Grafana problems and Alertmanager.

VK transport preserves HTTP status and Content-Type for the actual SDK response
parser. Local HTTP contract tests cover identity, API errors and HTTP failure.
The PostgreSQL unlink integration test uses a dedicated database configured by
`ISLANDIA_SOCIAL_TEST_JDBC_URL`; without it the test is explicitly skipped.

Real account linking, confirmation/rejection, password recovery and reconnection
must additionally be checked on a staging proxy with real bot credentials. Local
tests do not send requests to the providers or confirm real message delivery.

## Login latency verification

The provided log does not prove that VK caused a 15-second login. The VK polling
interruption occurred during shutdown at 22:21:02 UTC, before the observed join.
LimboFilter took 6.57 seconds (128 falling-check ticks already require 6.4 seconds).
The 38.97-second LimboAuth interval also contains human password/confirmation input;
the successful input timestamp is absent. Auth exit to lobby connection took
1.04 seconds. Neither the anti-bot delay nor mandatory authentication is shortened.

Trace these boundaries on staging with one connection identifier and monotonic
elapsed times, without recording passwords, bot tokens or confirmation contents:

| Boundary | Ownership and evidence needed |
| --- | --- |
| LimboFilter enter / exit | Anti-bot time; preserve the 128-tick check. |
| Password submitted / verified | LimboAuth password hashing and account DB read; exclude time spent typing. |
| Pre/post authorization social DAO | SocialAddon blocked-account and 2FA configuration reads remain required. |
| Confirmation requested / accepted / rejected | Enabled social 2FA must wait or cancel if unavailable; never proceed on a provider error. |
| Auth exit / initial server selection / backend connected | Separate proxy handoff from backend acceptance. |
| Optional join notification / link invitation | Background work after the first backend connection; never part of password verification. |

Focused local regressions cover blocked optional DAO reads, disconnect/reload with
late DAO replies, ordinary post-auth without 2FA, unavailable linked VK with 2FA,
blocked passwordless accounts, single-use confirmation, VK worker isolation and
cancellation of a stalled local HTTP request through the actual VK transport.
They do not verify LimboAuth password hashing, real PostgreSQL performance or a
live Velocity/backend connection. A live scenario must repeat password login,
registration and cached login with VK healthy, unavailable and stalled; then repeat
with mandatory 2FA and verify explicit approval/rejection and disconnected sessions.
The existing mock tests do not establish an end-to-end login latency improvement.

## Deployment

Build the fork with the pinned wrapper using JDK 21:
`bash gradlew test check shadowJar`. Copy
`build/libs/LimboAuth-SocialAddon-1.0.11-islandia.20.jar` into the disposable Velocity
template's `plugins` directory, together with the matching SocialAddon config.
The selector checks the actual plugin ID/version before removing previous copies.
Changing source/version files alone does not update the deployed plugin. A
successful build and artifact copy are required before deployment.

The identity bridge requires the matching Islandia Staff backend. A game-server
bootstrap does not update Staff: deploy the current `islandia-web` using
`infrastructure/playbooks/deploy-web.yml` as well. The new Staff backend exposes
public `GET /api/auth/mode` with HTTP 200; HTTP 401 there indicates an incompatible
backend or routing configuration. Group synchronization additionally requires the
shared identity key and the private Docker-network endpoint
`http://islandia-staff:8080/internal/identity/groups`. Never expose that private
endpoint or disable its authentication to work around an integration failure. Optional provider warnings remain
warnings; artifact identity checks and mandatory 2FA remain enforced.

Staff confirms individual privilege delivery through authenticated
`POST /v1/groups/sync` after committing its desired state and suppressing the
previous rank. The request contains at most 100 recipient UUIDs. The addon reads
the authoritative Staff snapshot and synchronizes only those recipients before
acknowledging success. Explicit delivery and the periodic recovery share one lock
covering both snapshot retrieval and application, so an older poll cannot overwrite
an acknowledged update. Missing target groups, failed persistence or unavailable
LuckPerms messaging leave delivery pending for retry.

## License

GNU Affero General Public License v3 or later; original copyright is retained.
See `LICENSE` and the headers of source files.

## Private voice rooms

In Staff, open Discord, enable private voice rooms, choose the voice lobby and
optionally choose an existing text channel for the shared controls. The bot needs
View Channel, Send Messages and Read Message History in that text channel.
Give the bot Embed Links to show the two-column panel. Without it the same
controls use a plain text guide. The bot uses the configured voice lobby mention,
updates the existing post in place, and reuses eight application emojis named
`islandia_room_*`. It uploads missing icons from the JAR without using guild
emoji slots. Unicode symbols keep the panel usable if the application emoji
service is unavailable. Members need to be able to read the panel channel.
The default for new rooms is four seats. A limit of 0 removes the cap.

One panel serves all owners. The bot sends the creator a private link when
possible. Owners can also use the panel directly or keep using `/room` with
DMs disabled. Button replies and member pickers are private. Only the current
owner in the room can make changes. The first row edits the name and limit
and independently toggles entry and visibility for that owner's room. The
second row contains invite, ban, kick and transfer icons in that order.
An invited member can see the room and enter it. A ban prevents re-entry and
disconnects the guest, while a kick only disconnects them. The owner can pass
control to an eligible guest. Leaving transfers ownership automatically when
another eligible guest remains. Empty rooms are removed.

Keep `discord-voice-rooms.json` and `discord-room-panel.json` in the addon data
directory across restarts. Clearing the panel channel in Staff removes the bot's
panel and keeps the voice lobby and slash command active.
