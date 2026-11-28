# Changelog

All notable changes. Older versions and more detail are on the [wiki](https://github.com/dev-muffin477/UniversalProtect/wiki/Changelog). Entries apply to both editions unless marked **Paper** or **Fabric**.

## 2.2.0 (dashboard update)

### Added

- **WorldEdit support (optional):** if WorldEdit or FastAsyncWorldEdit is installed, the block changes of its edits (`//set`, `//replace`, `//paste`, brushes ...) are logged under the player who made them, marked `(worldedit)`, and can be looked up and rolled back like any other change.
  - Nothing is needed besides installing WorldEdit; without it the plugin says so once in the console and works as before. `log.worldedit: false` switches it off (also per world), `worldedit.enabled: false` removes the hook.
  - At most `worldedit.max-blocks-per-edit` (default 200000) changes of one edit are logged. Contents of containers and signs are not part of these entries.
- **WorldGuard regions in the dashboard (Paper, optional):** with WorldGuard installed the plugin sends the name and box of every region to the dashboard, where they appear as read-only areas on the live map and can be picked as a region for lookups, rollbacks and the region analysis. Switch it off with `web.share.worldguard: false`.
- **Joins and quits show up in the dashboard at once:** the player list of the live map and the live chat are refreshed within about a second of a join or a quit (at most once per second).

- **Rollback Center for the web dashboard (`web.remote.rollback`, default off):** administrators of the dashboard can preview, start, pause, resume and cancel rollbacks and restores of a linked server, and undo a finished one.
  - The work is done by the same engine as `/up rollback` and `/up restore` (same safety rules, same tick budget), so the result is the same as in the game. The plugin checks every parameter again itself, accepts at most 200000 changes per run and two runs at a time, and writes every start, pause, resume and cancel to the staff audit log.
  - The preview changes nothing and loads no chunks. It shows the number of changes, chunks and players, a sample, and conflicts: blocks that are no longer in the state the log expects, positions that were changed by several of the players in the selection, and worlds that are not loaded. Only chunks that are already loaded are checked (the number of checked and unchecked blocks is reported); the conflict kind "entity is gone" is not detected by the plugin.
  - Cancelling stops the run; only the log entries whose change was really made are marked as rolled back. A run that was cut short by a server restart is resumed from the journal and reports to the dashboard again.
  - New log filter: an area on x and z (`Query.box`), also kept in the recovery journal.
  - Switch it on with `web.remote.rollback: true` in `config.yml` and run `/up reload`. `/up web status` shows the state.
- **Player profile for the web dashboard:** the dashboard can ask for the materials a player broke and placed and for the containers they used (with the other players who used the same containers), for the last 1 to 90 days. It needs `web.remote.lookup` and reads at most the newest 50000 block entries and 20000 container entries.
- **Write to the game chat from the dashboard (`web.remote.chat-send`, default off):** administrators of the dashboard can send messages into the game chat of a linked server. They appear as `[Web] <dashboard name>: <text>` and are shown as plain text, so players see exactly what was typed.
  - The plugin checks every message again itself: section signs (colour codes), control and format characters are removed, whitespace is collapsed, the length is limited to 256 characters and at most 15 messages per minute are accepted.
  - The name shown in the game is the signed-in dashboard account, never something the browser sends. Every message is written to the staff audit log (`dashboard chat`).
  - Switch it on with `web.remote.chat-send: true` in `config.yml` and run `/up reload`. `/up web status` shows the state.

### Changed

- **Dashboard link is off by default:** `web.enabled`, all `web.share.*` and all `web.remote.*` switches are `false` and `web.url` is empty. Set your own `https://` address and switch on only what you want, then run `/up web pair`.
- **Messages written from the dashboard are logged:** a message sent with `web.remote.chat-send` is stored like any other chat message (as `[Web] <dashboard name>`). It shows up in the live chat, in the activity feed, in `/up lookup` and in dashboard lookups, and stays there as long as the chat log is kept. It follows `log.chat`.

## 2.2.0

### Added

- **Dashboard link (`/up web`):** connect the server to the UniversalProtect dashboard to see status, live map, activity feed, statistics, player and region insights, a log lookup, database information and an always up-to-date command reference in the browser. `web.enabled` is on by default, but nothing is sent until the server is linked with `/up web pair`.
  - `/up web pair` shows a one-time code that an administrator of the dashboard enters on the website. `/up web status` shows the state, `/up web unlink` removes the link and the stored token.
  - The server only opens outgoing HTTPS connections. No port has to be opened, and the dashboard can never reach into the server by itself.
  - The access token is stored in `web-token` (readable only by the server's user), is bound to the configured address and is never logged. Plain `http://` is refused (except for localhost) and redirects are not followed.
  - IP addresses are never sent. Chat, command and sign text is only shared with `web.share.chat: true`.
  - `web.share` and `web.remote` switch what is shared and which requests the dashboard may send (log lookup, database information, database maintenance). The plugin checks every request again itself. Staff audit entries are never shared.
  - `web.hidden-players` lists names that are never shown or counted, for example vanished staff.
  - New permission `universalprotect.web` (default: operators) for `/up web`.
- **Live map data (`web.share.map`, default on):** while the server is linked, the surface colours of the chunks around players (and of chunks where blocks changed) are sent to the dashboard, so the live map shows every block. Reading is rate limited to a few chunks per second.
- **Finer permissions:** `universalprotect.rollback`, `.alerts`, `.investigate`, `.audit`, `.manage` and `.purge` allow single command groups. `universalprotect.admin` still includes all of them, so existing setups keep working. Alerts now go to everyone with `universalprotect.alerts`.
- **Permission groups from the dashboard (`web.remote.permissions`, default off):** owners of the dashboard can hand out these permissions to players and groups. Only `universalprotect.*` nodes can be granted, the state is stored in `web-perms.json` and removed again when the server is unlinked or the option is switched off.
- **Chat in the dashboard:** chat, command and sign text is sent up to 256 characters (before: 200).
- **Fabric:** an existing `config.yml` gets the new `web:` section appended on the first start.

## 2.1.3

### Fixed

- **Item duplication when rolling back any broken block:** a player who broke a block (for example a netherite block) and picked it up kept the item, and the rollback put the block back, so it existed twice. A rollback of broken blocks now also removes the block item from the ground and from the inventory, armor and offhand of the player who picked it up (`rollback.reconcile-blocks`, default `true`). Players who are offline lose the item when they next join. Only pickups logged since 2.1.2 are taken back, and only up to the number of blocks that were rolled back.

## 2.1.2

### Fixed

- **Anti-duplication did not work with the default config:** picked-up items were only logged when `log.pickup` was on, which is off by default, so a rollback of a broken container found nothing to take back. Pickups are now logged (as inventory entries) whenever `log.inventory` and `rollback.reconcile-containers` are on, no matter what `log.pickup` says. Only containers broken after this update benefit from the pickup log.
- New `rollback.reconcile-breaker` (default `true`): items of the container that no logged pickup explains are taken from the player who broke it (inventory, armor, offhand), if he is online. This also works for breaks that were logged before this update.

## 2.1.1

### Fixed

- **Item duplication when rolling back a broken container:** a rollback of a broken chest (or any container) brought back its contents, while the items that had dropped on the ground, been picked up or moved elsewhere stayed in the world. Now the rollback cleans that up, for up to one day after the break (`rollback.reconcile-containers`, `rollback.reconcile-radius`, `rollback.reconcile-window-minutes`):
  - dropped items near the container are removed,
  - items that players picked up are taken from their inventory, armor and offhand slots,
  - items that those players put into other containers are taken from there,
  - players who are offline lose the items when they next join (`pending-reclaim.txt`, kept for 14 days).
- Rolling back a container together with the items that were put into it now empties the container first. Before, the container was removed first and its contents fell to the ground.
- The rollback report has a new line **Duplicates prevented**. `/up undo` gives items back to online players and containers, but cannot cancel the entries waiting for offline players.
- **Fabric:** containers are recognised by their block type, no longer by the saved block data.

## 2.1.0

Paper and Fabric are now developed in one repository.

### Added

- **Storage statistics:** `/up stats` shows the space used by every log type (blocks, containers, items, entities, chat, players, interactions) with the number of rows. With DuckDB and SQLite the sizes add up to the real file, with MySQL and ClickHouse they are estimates.
- **`/up clear <category> [t:<time>]`:** delete a whole log type or only its old entries, with a confirmation step (`/up clear confirm`). The database is compacted afterwards. The staff audit log is protected.
- **`log.creative`:** items taken from the creative inventory can be switched on or off, also per world.
- **Discord notifications:** alerts and staff actions in separate webhooks, an alert level filter (`discord.min-level`) and a list of staff commands to report (`discord.audit-events`). Startup errors are reported too.
- **Paper:** anonymous usage statistics (bStats), can be turned off with `metrics.enabled: false`. The Fabric edition sends none.

### Changed

- Creative inventory logging records the amount that was really added. Before, nothing was logged when the player already owned one item of that kind. `create` entries carry `creative` in their meta field.
- `clear` was added to the possible values of `discord.audit-events`. New `config.yml` files include it, existing files need it added by hand.
- Discord alerts start at level MEDIUM by default (`discord.min-level: 2`).

## 2.0.0

- Native support for Paper and Fabric from one codebase.
- Databases: DuckDB (default), SQLite, MySQL, ClickHouse, with live migration (`/up migrate-db`).
- Rollback and restore for containers, inventories, entity kills and spawns, and command rollback (`#command`).
- Incident investigation, player timeline, cause tracking, alerts, staff audit log, CoreProtect import and database compaction.
