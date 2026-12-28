# Discord Staff Moderation

Viscord can run typed Minecraft staff moderation directly from Discord. There is
no Vonix web app, relay or external API in the path: the Viscord instance
installed on **that Minecraft server** owns its own Discord bot connection and
registers/answers these slash commands itself.

## Per-server targeting (user's view)

Each server runs its own `config/viscord/viscord.toml` with its own
`discord.bot_token` and `discord.channel_id`. Its bot registers the moderation
commands in the Discord guild that contains that channel. A staff member runs
the command against **that server's Viscord bot** (the command picker shows the
bot's application name, and every reply/audit embed names the configured
`server.name`). The command executes on the server whose Viscord received the
interaction; there is no `server:` option because the bot identity/connection
*is* the server selection.

If several Minecraft servers share one Discord guild with separate Viscord
bots, each bot publishes its own command set; pick the command belonging to the
intended server's bot. (One Discord bot token cannot hold two gateway sessions,
so each Viscord server needs its own bot application.)

## Commands

| Command | Tier | Notes |
|---|---|---|
| `/players` | Staff | online player list + active moderation backend |
| `/status` | Staff | Viscord/Minecraft status, players, backend, capabilities |
| `/kick player reason` | Admin | reason required |
| `/ban player reason [duration]` | Admin | reason required; optional duration; **Confirm/Cancel buttons** (default 600 s TTL, invoker-only) |
| `/unban player [reason]` | Admin | lifts the active ban |
| `/mute player reason [duration]` | Admin | reason required; optional duration |
| `/unmute player [reason]` | Admin | lifts the active mute |
| `/whitelist add player [reason]` | Admin | optional reason |
| `/whitelist remove player [reason]` | Admin | optional reason |

Durations: `s`, `m`, `h`, `d`, `w`, `mo` (30d), `y` (365d), concatenated like
`1d12h`; empty/`perm`/`permanent` = permanent; maximum 10 years. Timed bans are
only offered by the VSU backend; timed mutes by VSU and Essentials-style
backends.

## Role tiers

Enforced in the slash/button handler (not only by Discord's command
visibility):

- **Staff (read-only)** — `/players`, `/status`: guild owner, Discord
  `Administrator`, `Manage Messages`, `moderation.staff_role_ids`, or
  `moderation.admin_role_ids`.
- **Admin (player moderation)** — `/kick`, `/ban`, `/unban`, `/mute`,
  `/unmute`, `/whitelist ...`: guild owner, Discord `Administrator`, or
  `moderation.admin_role_ids`. A Moderator with only `Manage Messages`/staff
  roles cannot run these.
- Server-control commands (`restart`/`stop`) are intentionally not part of this
  release.
- Discord command visibility defaults: `/players` and `/status` are visible to
  `Manage Messages`; moderation commands are visible to `Administrator`.
  Custom role IDs in config are enforced by the handler; if a custom role is
  not Administrator/Manage Messages, a guild admin may also grant command
  visibility in Discord's Server Settings → Integrations.

## Audit log

Every moderation action (success **or** failure) posts an embed to
`moderation.audit_channel_id` (falls back to the first `discord.channel_id`):
who (mention + tag), action, server name, target, reason, result, backend,
backend record id, and duration when present. Read-only queries are not
audited.

## In-server backends

Detected once per server at Viscord initialization, reported in `hello`-style
logs, `/status`, and `/players`:

1. **`vsu`** — Vonix Server Utilities present: bans, kicks, mutes and
   revocations call VSU's own `PunishmentService` (via reflection; no
   compile-time dependency) so VSU's `punishments` table holds the record; the
   record is verified on VSU's database executor before success is returned.
   `whitelist` uses the vanilla whitelist command (VSU has no whitelist table).
2. **`ftb_essentials` / `essentials_commands`** — an Essentials-style
   `mute`/`unmute` command exists (`/ftbessentials mute` namespace, or FTB
   Essentials' default top-level `/mute`, or a similar mod): mute/unmute dispatch
   to it; ban/kick/unban/whitelist use vanilla commands. FTB Essentials mute is
   online-only and takes single-unit durations; the handler enforces both.
3. **`vanilla`** — `/ban`, `/kick`, `/pardon`, `/whitelist add|remove`;
   mute/unmute return `unsupported_backend`.

No raw console passthrough: only the typed actions above exist, with player
name (`[A-Za-z0-9_.-]{1,32}`), reason (≤ 256 chars, control characters
stripped) and duration validation repeated in the in-server service.

## Configuration

```toml
[moderation]
enabled = true
# Extra Discord role IDs allowed to use /players and /status (comma-separated).
staff_role_ids = ""
# Extra Discord role IDs allowed to run kick/ban/unban/mute/unmute/whitelist.
admin_role_ids = ""
# Staff audit-log channel; empty uses the first discord.channel_id.
audit_channel_id = ""
# Extra channels where moderation commands are accepted (discord.channel_id
# remains allowed).
command_channel_ids = ""
# Ban confirmation button lifetime in seconds (30-3600).
confirm_ttl_seconds = 600
```
