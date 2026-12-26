# AGENTS.md — DirectAuth

Single source of truth for any AI coding agent working in this repo (Claude Code, Gemini, Codex, Cursor, Aider, etc.). Keep this file up to date when architecture changes; do not maintain parallel `CLAUDE.md` / `GEMINI.md` copies.

---

## 1. Project Overview

**DirectAuth** is a server-side Minecraft authentication mod for **NeoForge 1.21.1** (Java 21). It lets a server run in offline mode safely by forcing players to `/register` and `/login` before they can play, with optional opt-in conversion to premium (online-mode) accounts that log in automatically through Mojang. An account keeps the UUID it plays with when it changes mode, so no player data ever moves. Players with a password can add opt-in two-step verification (TOTP codes from an authenticator app).

- **Mod ID:** `directauth`
- **Main class:** `com.marcp.directauth.DirectAuth`
- **License:** MIT
- **Side:** server-required, client-required (declared in `neoforge.mods.toml`), but logic is server-side.

The `Documentation-NeoForge/` and `Documentation/` directories in the repo root are **not part of this mod** — they are the upstream NeoForged docs (Docusaurus v3; 1.21.1 lives in `versioned_docs/version-1.21.1/`) and the upstream Forge docs (MkDocs, used by the `forge-1.20.1` branch), copied for reference and git-ignored. Do not treat them as production code or modify them as part of mod work.

---

## 2. Tech Stack & Versions

Authoritative values live in `gradle.properties`; the table below is a quick reference.

| Item | Value |
|---|---|
| Minecraft | `1.21.1` (range `[1.21.1, 1.22)`) |
| NeoForge | `21.1.64` (range `[21.1.64,)`) |
| Java | 21 (toolchain pinned) |
| Loader | `javafml`, range `[4,)` |
| Parchment mappings | `2024.07.28` for MC `1.21` |
| Gradle plugin | `net.neoforged.moddev` `2.0.121` |
| Persistence | SQLite via `org.xerial:sqlite-jdbc:3.46.0.0` (jar-in-jar) |
| Gradle wrapper | 9.2.0 |

Mixins are enabled (`directauth.mixins.json`). MixinExtras (bundled with NeoForge 21.1, nothing to declare) is used where an `@Inject` is not enough (`@WrapOperation`, `@WrapMethod`, `@Local` in `MixinPlayerList`). One access transformer (`META-INF/accesstransformer.cfg`) makes `ServerLoginPacketListenerImpl$State` public for the login mixin. No coremods.

---

## 3. Repo Layout

```
DirectAuth/
├── build.gradle              # moddev plugin, runs, jarJar(sqlite-jdbc)
├── gradle.properties         # all versions & mod metadata
├── settings.gradle           # plugin management
├── src/
│   ├── main/
│   │   ├── java/com/marcp/directauth/
│   │   │   ├── DirectAuth.java       # @Mod entry — registers handlers, exposes singletons
│   │   │   ├── auth/                 # LoginManager, AuthTasks, AutoLogin, MojangAPI, MojangVerifiedConnection, ConfirmationManager, Totp, QrMap
│   │   │   ├── qr/                   # Project Nayuki's QR Code generator (MIT), vendored unchanged but for the package; draws /2fa's QR
│   │   │   ├── commands/             # Brigadier command classes
│   │   │   ├── config/               # ModConfig, LangConfig (Gson JSON)
│   │   │   ├── data/                 # DatabaseManager (SQLite), PositionManager, UserData, StoredLocation
│   │   │   ├── events/               # ConnectionHandler, PlayerRestrictionHandler, JailedVehicles, HiddenPositions
│   │   │   ├── network/              # JailTraffic (other mods' packets and menus while jailed), JailPackets (vanilla allowlist)
│   │   │   └── mixin/                # login handshake and account UUID, packet restrictions, respawn, effects, RCON response
│   │   ├── resources/
│   │   │   ├── META-INF/             # mods.toml is generated from templates/
│   │   │   ├── directauth.mixins.json
│   │   │   └── assets/directauth/    # (lang/ here is placeholder — real i18n is JSON in worldserverconfig)
│   │   └── templates/META-INF/neoforge.mods.toml  # source for mods.toml expansion
│   ├── testmod/              # dev-only test mod `directauth_test` for the smoke test (run `smokeServer`, never in the jar)
│   └── generated/resources/  # output of `runData`
├── Documentation-NeoForge/   # GIT-IGNORED — upstream NeoForged docs, not part of this mod
├── Documentation/            # GIT-IGNORED — upstream Forge docs (forge-1.20.1 branch), not part of this mod
├── tools/smoke-test/         # end-to-end tests: real dev server + Mineflayer bots (see its README)
├── tools/mod-tests/          # end-to-end tests with real third-party mods: real NeoForge client under Xvfb (see its README)
├── run/  runs/  run-data/    # gitignored dev runtime dirs (the smoke test uses runs/smoke-test/)
├── build/  .gradle/  repo/   # gitignored gradle output
├── .github/workflows/build.yml  # CI: gradlew build on push/PR (Ubuntu, Temurin 21)
├── AGENTS.md                 # ← you are here
└── README.md
```

---

## 4. Source Architecture

### 4.1 Entrypoint — `DirectAuth.java`
- `@Mod("directauth")` constructor receives the mod event bus.
- Registers `ConnectionHandler` and `PlayerRestrictionHandler` on `NeoForge.EVENT_BUS`, and registers commands via `RegisterCommandsEvent`.
- Holds static singletons exposed via getters: `LoginManager`, `DatabaseManager`, `PositionManager`, `ModConfig`. **All cross-package access goes through these getters** — there is no DI container.
- `initDatabase(Path)` and `initConfig(Path)` are called by `ConnectionHandler#onServerStarted`, *not* in the constructor (they need the world path). `initConfig` returns `false` (keeping the previous config, or defaults on first start) if the JSON is unreadable; it never overwrites a malformed file.
- **One `LoginManager` per server instance**: `resetLoginManager()` runs on `ServerStartedEvent`, and `ServerStoppedEvent` shuts it down and closes the DB (`closeDatabase()`). Singleplayer starts several servers in one JVM, so never keep auth state in statics that survive a stop.

### 4.2 `auth/`
- **`LoginManager`** — central authentication state. Thread-safe (`ConcurrentHashMap`). Holds `authenticatedPlayers`, `failedLogins` + `loginAttempts` (**keyed by lowercased account name + IP**, not UUID: they survive reconnects and cover case variants, but a stranger on another IP cannot lock the owner out; failures count within max(15 min, `loginLockoutSeconds`), the cooldown entry expires after `loginCooldownMs`; `clearFailedLogins(name)` lifts a lockout), `connectionTimes` (login timeout), `preLoginCache` (mixin-populated, one entry per account; `NULL_MARKER` = "not registered"; consumed at `PlayerLoggedInEvent`; entries expire after 10 min; a leaving connection never removes it, since the entry there can only be another connection of the account that is still logging in; dropped where the account changes under a connection mid-login: `AuthTasks.revokeAccountAccess` and enabling 2FA), `graceSessions` (keyed by UUID; restored only for the same account and IP, so another account later given that UUID with `/directauth uuid` does not inherit it; `canRestoreSession` checks without spending it; invalidated per account with `invalidateSessions(name)`), `pendingOperations` (one async password operation per player), and per connection for two-step verification: `awaitingCode` (password checked, code still owed; the player stays jailed), `setupSecrets` (the secret `/2fa` is showing until it is confirmed), `qrViews` (the QR is on screen: hotbar slot and start time; no player chat meanwhile) and `requiredSetups` (identified, but `twoFactor` requires 2FA they don't have yet: the rest of their login, run when they confirm a setup). Runs a scheduler for cleanup at `sessionCleanupInterval` minutes and a 2-thread hash pool.
- **Password hashing is PBKDF2WithHmacSHA256**, 100k iterations, 256-bit key, stored as `salt:hash` (Base64) — **the format 1.1/1.2 read (they assume 100k), so downgrading keeps logins working. Don't change it** (raising iterations needs a self-describing format and breaks downgrades). `verifyPassword` also accepts 10k `salt:hash` hashes from 1.0.0 and `iterations:salt:hash` from pre-release builds, returning `OK_NEEDS_REHASH`; `/login` then rewrites them as 100k `salt:hash`. Never hash on the server thread — use `hashPasswordAsync` / `verifyPasswordAsync`.
- **`AuthTasks`** — `begin(player)` reserves the player's single in-flight operation; `finish(...)` brings a future back to the server thread, re-resolves the player (same connection only) and reports failures (including exceptions thrown by the callback) with `errInternal`. `onServerThread(server)` is the executor to use instead of `server`: once the server is stopping, `server.execute` would run the task inline on the DB/hash/HTTP thread, so it drops it instead. `revokeAccountAccess(...)` invalidates grace sessions, drops the account's pre-login cache entry (a connection mid-login reloads it or has to reconnect) and kicks **every** case variant of an account. `finish(CommandSourceStack, ...)` (admin commands) registers operations started from RCON so the RCON response waits for their result (see `MixinRconConsoleSource`).
- **`AutoLogin`** — the joins that end without the player typing anything, decided in one place: `isLocalOwner` (the host of an integrated server: `isSingleplayerOwner(profile)` **and** `connection.isMemoryConnection()`, because vanilla gives the owner's profile to any connection with the owner's name, LAN guests included), `of(...)` (`SESSION`, `MOJANG`, `MOJANG_NEEDS_CODE` or `NONE`, from the account, the Mojang-verified UUID, the IP and a grace-session check), `wrongUUID(...)` and `skipsJail(player, connection)`, the side-effect-free version `HiddenPositions` asks at load time (needs the pre-login cache entry, then a grace session per `canRestoreSession` or a Mojang auto-login, and no required 2FA setup per `TwoFactorCommand.mustSetUp(server, profile, connection, ...)`). `ConnectionHandler` applies the same `of(...)` with `tryRestoreSession`, so the two decisions cannot drift apart.
- **Online Mode keeps the account's UUID.** `/online` and `/directauth online` only write the mode columns (`setOnlineModeAsync`, never the password), and the player stays connected. Enabling stores the UUID the player is playing with as `playerUUID`; `MixinServerLoginPacketListenerImpl` then gives every login of the account that UUID, also the Mojang-verified ones (with the Mojang skin). **Never move player files between UUIDs**: most mods keep per-player data in memory, write it back under the old UUID and treat the new UUID as a new player (Starter Kit replaced a whole inventory with its kit, FTB Quests/Teams started over). Accounts made premium before 1.3.1 had their data migrated to the Mojang UUID, and keep that UUID (`playerUUID` = `onlineUUID` once switched back to offline). When the account's Mojang UUID already has a player in the world (`playerdata/<uuid>.dat`, e.g. a singleplayer world moved to the server), `/online` asks which player to keep (`/directauth confirm mojang|current`) and only then enables Online Mode (`enableOnlineModeAsync`). `/online` does not prove the player owns that Mojang account, so the Mojang player is stored as `pendingPlayerUUID` and only becomes `playerUUID` at the first Mojang-verified join (`UserData#getJoinUUID`, `applyPendingPlayerUUIDAsync` in `ConnectionHandler`); any other mode or UUID change clears it, so a non-owner whose Online Mode an admin turns off keeps their own player. Choosing the Mojang player also kicks the account's connections to rejoin with it, like after `/directauth uuid`. Rule: a change of the UUID an account plays with disconnects it; a change of only its login mode never does. Admins change the UUID of any account with `/directauth uuid` (`UuidCommand`).
- **`MojangVerifiedConnection`** — implemented by `Connection` (`MixinConnection`): the Mojang UUID the session server confirmed during the login of that connection. `ConnectionHandler` auto-authenticates a premium account only if it equals `onlineUUID` — the player's UUID proves nothing, since the account plays with its own.
- **`MojangAPI`** — non-blocking UUID lookup (`HttpClient.sendAsync`, 5s connect / 10s request timeout) against `api.mojang.com/users/profiles/minecraft/{name}`. Only names matching `[A-Za-z0-9_]{3,16}` are ever sent (offline names may contain `#`, `?`, `/`… which would change the URL), and the returned profile name must match. Completes with `null` if the account does not exist and **exceptionally** if Mojang is unreachable. Callbacks must be marshalled back to the main thread.
- **`ConfirmationManager`** — pending-action store (30s TTL, `Consumer<ServerPlayer>`) used by `/changepassword` and `/unregister`, drained by `/directauth confirm`; `requestChoice` stores named options instead, picked with `/directauth confirm <option>` (`/online`'s player choice). For accounts with two-step verification the pending action needs `/directauth confirm <code>` (a wrong or used code cancels it). Cleared on logout and server stop.
- **Two-step verification (TOTP), for offline and Online Mode accounts.** Online Mode accounts can use it too: Mojang checks who signs in to the Microsoft account, but a stolen session token joins without that. Who must have it is `ModConfig.twoFactor` (`TwoFactorPolicy`): `disabled` (nobody can start a setup; accounts that have it keep it, are still asked for codes and can `/2fa off`), `optional` (default), `ops` (an operator without it does not leave the jail until they set it up, Online Mode ones included), `everyone` (nobody leaves the jail without it). The requirement is enforced at the door (the jail), never by capping permissions after login: chasing every place vanilla or a mod checks "is op" never ends. `ops`/`everyone` also apply on online-mode servers and to LAN guests (they are jailed there too, and a Mojang login is not a second factor), never to the local owner of an integrated server (`TwoFactorCommand.requirementApplies`, `AutoLogin.isLocalOwner`). `Totp` is RFC 6238 with the parameters every app understands (HMAC-SHA1, 6 digits, 30 s steps, ±1 step accepted); cheap enough for the server thread. The secret (Base32, 160 bits) is stored as is in `totpSecret` — it cannot be hashed, the server needs it. Flow:
  - **Setup** (`/2fa`, authenticated): `QrMap` sends the `otpauth://` URI as a QR drawn on a map that **only exists on the client** (`ClientboundMapItemDataPacket` with a negative map id + a `PLAYER_INVENTORY` set-slot of a fake `filled_map` in the selected hotbar slot). The server inventory never changes, so nothing can be lost on a crash or dropped; the client loses it as soon as the server resends that slot. The chat gets only two short lines (each chat line draws a dark band over the bottom of the map): the instruction (`msgTwoFactorScanTypeCode`, or `msgTwoFactorScanRequired`/`…Ops` in a required setup) and the key (click to copy, hover explains it). The code can be typed in the chat (or `/2fa <code>`), also by players already playing: while an authenticated player has a setup secret, `MixinConnection` takes a chat message that `Totp.normalize`s to a code before vanilla `handleChat` or any mod sees it (`JailPackets.takeSetupCode`: the jail's validation without broadcast) and runs it as `/2fa <code>` (`TwoFactorCommand.submitCode`, same messages; a wrong setup code is not counted in the lockout, as with the command); any other message is broadcast as usual. In the jail the code goes through `dropChat`. While the map is on screen the player gets no player chat (`LoginManager.isViewingQr`, read by `MixinServerPlayerChat`): it starts in `QrMap.show` (another `/2fa` restarts it) and ends when they select another hotbar slot (`MixinServerGamePacketListenerImpl#handleSetCarriedItem`, also rechecked lazily), on `QrMap.hide`, when the setup secret is cleared (confirmed or dropped), on leaving, or after 2 minutes (the server can't tell whether a slot resync already replaced the client-only map). It is only enabled after a code confirms it (`enableTwoFactorAsync`). The issuer is `twoFactorIssuer`, or the MOTD; it goes in the URI's `issuer:` label prefix, the `issuer=` parameter, and also in the account part (`<account> @ <issuer>`), because Duo Mobile shows only the account part for accounts not in its catalog.
  - **Login**: after a correct password, or a Mojang-verified join of an Online Mode account (no password asked; `pendingPlayerUUID` is still applied at the join), an account with a secret goes to `awaitingCode` instead of being authenticated (the `loginTimeout` restarts; repeating `/login` meanwhile only repeats the prompt) and enters the code with `/2fa <code>` or by typing it in the chat (`JailPackets.dropChat`). On success both end in `LoginCommand.completeLogin` (position restore or respawn, `release`). Wrong codes count in the same per account + IP lockout as passwords, and **a correct password alone never resets it**. `useTwoFactorCodeAsync` accepts a step only if it is newer than `totpLastStep` (checked and written in one statement), so a seen code is never accepted twice. Grace sessions skip the code; with `twoFactorTrustIpDays` > 0 so does the IP where it was last entered (confirming the setup counts; only one IP is kept per account).
  - **Missed code alert**: when a connection leaves while `awaitingCode` (someone had the password, or the Minecraft session, but not the code), `ConnectionHandler` stores `totpMissedAt` and logs a warning; the owner's next completed login shows `msgTwoFactorMissed` (`msgTwoFactorMissedMojang` for Online Mode accounts: change the Microsoft password, sign out everywhere) and clears it. A password change clears it too.
  - **Required setup (`everyone`, or `ops` for an operator)**: every login path (`/register`, `/login`, code, Mojang auto-login, grace session) ends in `TwoFactorCommand.finishOrRequireSetup`. For an account without 2FA that must have it (`mustSetUp`: `everyone`, or `ops` and `PlayerList#isOp` at that moment) it keeps the player jailed (`LoginManager.requireSetup`, the `loginTimeout` restarts), shows the QR and stores the rest of that login; `/2fa <code>` (or the code in the chat) enables 2FA and only then runs it, so positions, the vehicle and `JailTraffic` (held payloads, deferred screens/menus) are released at that point. `/directauth reload` to a value that no longer requires it runs the stored logins without 2FA (`releaseIfNoLongerRequired`). `/2fa off` is refused to whoever it is required for. A player given `/op` while already playing keeps playing; the requirement applies from their next join. The client-only map disappears if the jail resyncs the inventory (e.g. a blocked drop): `/2fa` shows it again.
  - **Disable**: `/2fa off <code>` or admin `/directauth 2fa <user> off` (a lost phone).
  - **Operators**: under `optional`, an op without 2FA gets a reminder at every full login (not on grace restore). Under `ops` and `everyone` they never get that far without it (required setup above). Code attempts at login, `/2fa off` and `/directauth confirm <code>` share the per account + IP cooldown and lockout with passwords (`beginCodeAttempt` / `codeFailed`). If another connection enabled 2FA first, a player waiting in a required setup is kicked to rejoin.
  - **Limit**: a requirement only protects accounts once 2FA is set up. Whoever has the password of an account without it can enroll their own phone first (true of any 2FA: enrollment trusts the password), so admins should turn `ops`/`everyone` on before an incident, not after.
  - Versions without 2FA ignore the columns: **downgrading lets those accounts log in with the password only**; the setup is kept and applies again after upgrading.

### 4.3 `commands/`
All Brigadier-based. Registered through `RegisterCommandsEvent` in `DirectAuth`.

| Command | Args | Auth required? | Notes |
|---|---|---|---|
| `/register <password>` | 1 | no | Enforces `registrationDelay`, `maxAccountsPerIP`, password length bounds. Auto-authenticates on success. |
| `/login <password>` | 1 | no | Enforces `loginCooldownMs`, `maxLoginAttempts` / `loginLockoutSeconds` (per account + IP). Restores position on success; upgrades legacy hashes. |
| `/online [password]` | 0–1 | yes | Switches account to premium; verifies via `MojangAPI`; stores the current UUID as `playerUUID`. No kick, no file moves. |
| `/changepassword <old> <new>` | 2 | yes | Requires `/directauth confirm` (`/directauth confirm <code>` with 2FA). Keeps Online Mode. Revokes the account's other sessions and connections. |
| `/unregister <password>` | 1 | yes | Requires `/directauth confirm` (`/directauth confirm <code>` with 2FA). Kicks player after deletion. |
| `/2fa` | 0 | yes | Shows the status, or starts the setup (QR map + key; same secret if repeated); refused under `twoFactor: disabled`. In the jail: repeats the code prompt, or shows the required setup again. |
| `/2fa <code>` | 1 | no | While `awaitingCode`: completes the login (also accepted typed in the chat). Otherwise confirms a pending setup, voluntary or required in the jail (also accepted typed in the chat). |
| `/2fa off <code>` | 1 | yes | Disables 2FA with a valid, unused code. Refused under `twoFactor: everyone`. |
| `/logout` | 0 | yes | Invalidates grace session and kicks. |
| `/directauth confirm [option]` | 0–1 | varies | Drains `ConfirmationManager`; the option picks one of a `requestChoice`. |
| `/directauth online <user> <bool>` | 2 | **op** | Admin: toggle Online Mode (Mojang lookup when enabling). Enabling needs the target online **and authenticated** unless the account already has a `playerUUID` (its exact-case offline UUID is unknown otherwise); disabling always works. Nobody is kicked. |
| `/directauth uuid <user> [offline\|mojang\|<uuid>]` | 1–2 | **op** | Admin: without a target, shows the UUID the account plays with, its offline UUID (of the name as typed) and Mojang UUID, and whether `playerdata` has each. With one, sets `playerUUID` (`setPlayerUUIDAsync`, refused if another account plays with it), kicks the account's connections and drops its pre-login cache entry. Moves nothing; warns if no player is saved under the new UUID. |
| `/directauth resetpass <user> <newpw>` | 2 | **op** | Admin: force password reset; revokes all sessions/connections of the account and clears its login lockout. |
| `/directauth unregister <user>` | 1 | **op** | Admin: force-delete account; revokes all sessions/connections of the account. |
| `/directauth 2fa <user> [off]` | 1–2 | **op** | Admin: shows whether the account has 2FA, or disables it (lost phone); tells connected players of the account. |
| `/directauth reload` | 0 | **op** | Re-reads config + language files; fails (keeping the old config) on a malformed `DirectAuth-config.json`. A malformed language file is logged and replaced by that language's built-in defaults. |
| `/directauth resetlang` | 0 | **op** | Deletes the en/es language files so they regenerate from defaults. |

### 4.4 `events/`
- **`ConnectionHandler`** — `ServerStartedEvent` (fresh `LoginManager`, init DB/config/scheduler), `ServerStoppedEvent` (close DB, shut down `LoginManager`, clear anchors/confirmations/stashes; runs after vanilla's `removeAll` saved and disconnected everyone, but no `PlayerLoggedOutEvent` fires for network players on stop: the network tick that would process their disconnection no longer runs, so a stop never records `totpMissedAt` nor pauses sessions), `PlayerLoggedInEvent` (the local owner of an integrated server, `AutoLogin.isLocalOwner`, is authenticated at once like the other auto-logins: `restorePosition` drops a position an earlier jailed join stored, then `release`; for everyone else: consume mixin pre-cache, then `AutoLogin.of`: grace-session restore only if the account exists, or Mojang; otherwise a player who has played before is jailed at spawn with the original position saved in `PositionManager`, normally already hidden at load time by `HiddenPositions`, else teleported there as a fallback (e.g. a grace session that expired between load and join, or another mod moved them), while a never-played player stays where the game or a first-join mod put them; the anchor is reset either way; a hidden player who ends up auto-logged-in anyway gets their real position saved first so `restorePosition` takes them back), `PlayerRespawnEvent` (drops the hidden position: the respawn point is now their place), `PlayerLoggedOutEvent` (pause session if authenticated, else drop; discards what `JailTraffic` held for that connection; a connection still owing its two-step verification code records `totpMissedAt`, see §4.2).
- **`HiddenPositions`** — a returning player who will wait in the jail joins at overworld spawn: vanilla's `PlayerList.placeNewPlayer` sends the login packet (dimension), the first position packet and the entities around before any event can move them. `MixinPlayerList` wraps the `load` call in `placeNewPlayer` (where the `Connection` is known): for a player with saved data, play time > 0, without the integrated server's owner profile (the owner is never jailed; a LAN guest typing the owner's name gets that profile and `level.dat`'s player tag from vanilla, a shared object the server writes back, so it is left alone and teleported by `ConnectionHandler` as before) and not `AutoLogin.skipsJail`, it moves the entity to the shared spawn (+0.5, as the old teleport) and sets the loaded tag's `Dimension` to the overworld, keeping the original `Dimension`/`Pos`/`Rotation` tags (an unknown dimension resolves to the overworld with the same coordinates, as vanilla does) and logging `DirectAuth: <name> joined hidden at spawn; real position <dim> <x> <y> <z>` (vanilla's "logged in ... at" line now shows spawn). Lifecycle like `JailedVehicles`, but the write-back only happens on disk saves (`PlayerList.save` sets a thread-local flag via `@WrapMethod`; `MixinServerPlayerSave` writes the real tags back), so the `.dat` keeps the real position on autosave, logout, crash, uninstall or downgrade while `/data get entity` shows where the entity really is (spawn). Forgotten at the TAIL of `PlayerList.remove`, on server stop, on respawn and in `PlayerRestrictionHandler.release`. `ConnectionHandler` turns it into the `PositionManager` entry (`realLocation`, with current health/food/fire; an existing entry still wins; not for dead players), so every login path restores it as before. If the player is no longer at the spawn they were put at (another mod teleported them before DirectAuth's join handler), that spot counts as theirs, as before hiding existed. `LastDeathLocation` is never touched (recovery compass).
- **`PlayerRestrictionHandler`** — enforces the unauthenticated-player jail. `isRestricted(entity)` is the single check (real `ServerPlayer`, **not a `FakePlayer`**, not authenticated) — mixins use it too. Anchors players with a `Map<UUID, Anchor(dimension, Vec3)>` via `EntityTickEvent` (teleports back across dimensions if needed). The `loginTimeout` kick and the reminder run from `ServerTickEvent.Post` for every jailed player, counted with the server tick: `EntityTickEvent` does not fire for dead players the level has removed (until they click respawn), and otherwise someone could sit on an account's death screen forever. Cancels block break, left/right click, entity interact (incl. `EntityInteractSpecific` for armor stands), item pickup, XP pickup, mount (`EntityMountEvent`, also forced mounts; a jailed player's vehicle stays out of the world, see `JailedVehicles` below), attack, all chat (a fallback: `JailPackets.dropChat` already drops it; commands are filtered separately in `CommandEvent`: only `register`/`login`/`online`/`2fa`), receiving player chat (general chat, `/msg`, `/teammsg`, `/say`, `/me`: `MixinServerPlayerChat`, so an impostor cannot read the account's private messages; system messages still arrive), damage (set to 0), and healing. Item drops and inventory/container clicks are blocked at the packet level by `MixinServerGamePacketListenerImpl` — **don't** handle `ItemTossEvent`: the game itself fires it for drops (closing menus on disconnect, `/give`). `release(player)` removes the anchor, forgets the hidden position (`HiddenPositions`), recreates the vehicle (`JailedVehicles.restore`), resyncs effects and calls `JailTraffic.release`; it runs after `/login` and `/register`, and from `ConnectionHandler` for auto-login, restored sessions and the local owner. Sends the auth reminder every ~5 seconds (100 ticks). Kicks if `loginTimeout` elapsed.
- **`JailedVehicles`** — the vehicle a player logged out on (`RootVehicle` in their player file) stays out of the world until they authenticate, so someone who joins with the account's name but no password cannot bring the owner's horse or chest boat out at their hidden logout spot. Every joining player is unauthenticated, so `MixinPlayerList` takes `RootVehicle` out of the tag `PlayerList.load` returns (only `placeNewPlayer` calls it, before its re-attach block) and keeps it per UUID; `MixinServerPlayerSave` (`ServerPlayer.addAdditionalSaveData` TAIL) writes it back on every save of that player (autosave, logout, crash), and it is dropped at the TAIL of `PlayerList.remove` (after its save) and on server stop. `PlayerRestrictionHandler.release` (position already restored) recreates it as `placeNewPlayer` does: `EntityType.loadEntityRecursive` + `addWithUUID` in the player's level (nothing if an entity with that UUID already exists), `startRiding(…, true)` on the `Attach` entity, else "Couldn't reattach entity to player" and discard; a dead player leaves it where it was. The mount block has no exception.

### 4.5 `network/` — the jail and other mods
Many mods act at first join or accept client packets without knowing about authentication. Everything here keys off `PlayerRestrictionHandler.isRestricted`.
- **`JailTraffic`** — per jailed connection, until it authenticates:
  - **Payloads the client sends to mods** are held (only the last of each payload type, in arrival order) and processed through `NetworkRegistry.handleModdedPayload` on `release`; they are dropped if the connection leaves first. This stops an impostor from acting for the account (Cobblemon releases, Vampirism bites, choosing an origin) while one-shot handshakes (Simple Voice Chat's secret request) still work after `/login`. Holding instead of dropping, and keeping only the last per type, are deliberate: Epic Fight sends a packet every tick. `heldPayloadExceptions` lists payloads that may pass (a mod's timed "I have the mod" reply).
  - **Screen-opening payloads** the server sends (`deferredScreenPayloads`, incl. inside `ClientboundBundlePacket`s) are delivered on `release`, last of each id (Pixelmon resends every 5 s).
  - **Menus the server opens** (`ServerPlayer.openMenu`; a jailed player cannot open one themselves) are opened on `release` (Tensura's race menu). The caller gets `OptionalInt.empty()`, so anything it would send keyed by the container id is not replayed (merchant offers do this, but trading needs an interaction the jail blocks).
  - A deferred screen is delivered even if the client already acted on the mod while jailed, because DirectAuth cannot tell it became stale (Pixelmon's client can show its starter screen in the jail from a previous session; after `/login` the screen reopens once and one more pick closes it).
  - Netty threads add, the server thread releases: each connection's queue has its own lock, and adding re-checks under it that the connection is still open, jailed and not yet released (otherwise the packet takes its normal path). A payload that arrives after authentication but before `release` drops the held one of the same type, which is older.
- **`JailPackets`** — allowlist of vanilla serverbound packets a jailed player may send; the rest are dropped in `MixinConnection`. Chat messages (not commands) are dropped there too (`dropChat`), before any mod reads them (MCA's villager AI hooks the start of `handleChat` and sends the text to an external service); they still go through vanilla `handleChat`'s validation without being broadcast (last-seen acknowledgements, illegal characters, and the signed-message chain, which would otherwise fall behind the client's and reject their next message after `/login`) and counted by vanilla's chat spam kick, and the player gets `msgUseCommands` (unless `/login` finished in between). A player who owes a two-step verification code and types 6 digits gets them taken as the code instead. The same validation without broadcast (`swallowChat`) serves an authenticated player who types the code of a voluntary `/2fa` setup in the chat (`takeSetupCode`, see §4.2): it reaches nobody and gets no jail reply. In the other direction, jailed players receive no player chat at all (`MixinServerPlayerChat`). Some check permissions themselves (command blocks, difficulty, structure blocks, NBT queries) and an op impostor has those permissions. Interaction packets stay allowed because the jail's events cancel them *and* correct the client.

### 4.6 `mixin/`
- **`MixinServerLoginPacketListenerImpl`** — async pre-load of `UserData` during the login handshake so neither the handshake nor `PlayerLoggedInEvent` blocks on SQLite. Phase 2 only *peeks* the cache. Exceptions from re-running vanilla `handleHello` inside the future disconnect the client instead of being swallowed. `startClientVerification` (both paths: offline on the server thread, premium on the authenticator thread) records a Mojang-confirmed UUID on the connection (`MojangVerifiedConnection`; not the singleplayer offline fallback) and swaps the profile's UUID for the account's UUID (`UserData#getAccountUUID`, keeping the skin properties): for premium accounts only when Mojang confirmed `onlineUUID`, for offline accounts on the offline path (every case variant of the name then shares that UUID, like the exact name already did). Not on online-mode servers. `ConnectionHandler` disconnects a join that did not get the account's UUID (e.g. the cache entry was dropped mid-login), since mods would treat it as a new player.
- **`MixinLivingEntityEffects`** — cancels `tickEffects` for restricted players so effect durations freeze while in the jail (the client HUD is hidden/resynced by `PlayerRestrictionHandler`).
- **`MixinServerPlayerRespawn`** — makes `findRespawnPositionAndUseSpawnBlock` return world spawn for restricted players, so respawning neither reveals the account's bed/anchor nor consumes an anchor charge. After `/login`, `LoginCommand` calls the same vanilla method (now unrestricted) so anchor charges and invalid spawn points follow vanilla rules.
- **`MixinServerGamePacketListenerImpl`** — cancels drop actions, offhand swaps (F), pick-item (middle click), container clicks and creative-slot packets for restricted players (injected *after* `PacketUtils.ensureRunningOnSameThread`, i.e. on the server thread) and resyncs the client inventory. At the TAIL of `handleSetCarriedItem` (server thread only) it ends the `/2fa` QR view when the player selects another hotbar slot.
- **`MixinItemPhysicPackets`** — `@Pseudo` compat mixin (`remap = false`, `require = 0`, no-op without the mod) on ItemPhysic's `DropPacket` / `PickupPacket#executeServer`: with `throw.enabled` the client sends Q as a CreativeCore packet instead of `ServerboundPlayerActionPacket`, which drops the item without passing through `handlePlayerAction`. Cancels both for restricted players (resyncs the inventory, `msgNoDrop` on drop). CreativeCore runs them on the server thread (`enqueueWork`).
- **`MixinRconConsoleSource`** — vanilla reads the RCON response as soon as the command returns, before async admin commands finish. Before `getCommandResponse()` the RCON thread (never the server thread) waits, up to 30 s, for the operations registered by `AuthTasks.finish`; `prepareForCommand()` forgets operations of previous commands. Admin commands must go through `AuthTasks.finish(CommandSourceStack, ...)` for RCON to see their output.
- **`MixinServerCommonPacketListenerImpl`** — `handleCustomPayload`: holds mod payloads from jailed players just before `NetworkRegistry.handleModdedPayload` (network thread). `send`: defers screen payloads after NeoForge's `checkPacket`. Both via `JailTraffic`.
- **`MixinConnection`** — `genericsFtw` (every received packet, network thread): drops vanilla packets of jailed players that `JailPackets` does not allow, and takes the `/2fa` setup code an authenticated player types in the chat (`JailPackets.takeSetupCode`). Also implements `MojangVerifiedConnection`.
- **`ServerGamePacketListenerAccessor`** — invokers for the private steps of vanilla `handleChat`, used by `JailPackets.dropChat`.
- **`MixinPlayerList`** — `load` RETURN / `remove` TAIL: takes the vehicle out of the loaded player tag and forgets it after the logout save (`JailedVehicles`). `@WrapOperation` on the `load` call in `placeNewPlayer` (`@Local` gets its `Connection`): hides a player who will be jailed (`HiddenPositions.onLoad`). `@WrapMethod` on `save`: marks disk saves, the only ones that write the hidden position back. `remove` TAIL also forgets the hidden position.
- **`MixinServerPlayerSave`** — `ServerPlayer.addAdditionalSaveData` TAIL: writes back the vehicle `JailedVehicles` keeps out of the world (every save) and the real `Dimension`/`Pos`/`Rotation` of a hidden player (disk saves only).
- **`MixinServerPlayerChat`** — `ServerPlayer.acceptsChatMessages` (private; vanilla's "chat visible" check that every player chat delivery goes through: general chat, `/msg`, `/teammsg`, `/say`, `/me`) returns false for restricted players and while `LoginManager.isViewingQr`. Same as vanilla does for a client with chat hidden, so the signed-chat chain is unaffected; system messages still arrive. The `/msg` sender still sees "You whisper to …" with no sign it was not delivered (vanilla behavior).
- **`MixinServerPlayerOpenMenu`** — defers `openMenu(MenuProvider, Consumer)` (the vanilla overload delegates to it) for jailed players via `JailTraffic`.

### 4.7 `data/`
- **`DatabaseManager`** — single-threaded `ExecutorService` wrapping SQLite; **every public method is async** and the sync helpers are private, so check-then-write inside one task is atomic (`registerUserAsync` re-checks existence and `maxAccountsPerIP` next to the INSERT). `close()` waits for queued writes. The schema version lives in `PRAGMA user_version` (`SCHEMA_VERSION`; 0 = 1.2.0 or older): when an existing database is older, `initDatabase` first saves a consistent copy with `VACUUM INTO` as `serverconfig/directauth-backup-<timestamp>.db`, so server owners never need a manual backup before upgrading. Table:
  ```sql
  users(username TEXT PRIMARY KEY, passwordHash TEXT NOT NULL,
        isPremium INTEGER DEFAULT 0, onlineUUID TEXT, registrationIp TEXT,
        offlineUUID TEXT, playerUUID TEXT, pendingPlayerUUID TEXT,
        totpSecret TEXT, totpLastStep INTEGER, totpTrustedIp TEXT,
        totpTrustedUntil INTEGER, totpMissedAt INTEGER)
  ```
  `SCHEMA_VERSION` is 4 (the `totp*` columns). The 2FA writes (`enableTwoFactorAsync`, `useTwoFactorCodeAsync`, `disableTwoFactorAsync`) check the secret and the last used step in the same `UPDATE`, so two connections cannot both spend one code.
  Keys are lowercased with `Locale.ROOT`; lookups use `username IN (?, ?)` to also match rows written by older versions with the system locale (e.g. Turkish dotless `ı`).
  All CRUD is `*Async` returning `CompletableFuture` (SQL errors complete the future exceptionally). On startup, if `DirectAuth_users.json` exists, it is imported in one transaction and renamed to `DirectAuth_users.json.MIGRATED` **only after a successful commit**.
- **`UserData`** — POJO mirror of the table row. `username` is always lowercased. `playerUUID` is the UUID the account plays with (null = whatever the login gives: the offline UUID of the name typed, or the Mojang UUID for accounts made premium before 1.3.1); `getAccountUUID()` resolves that rule, use it instead of reading `playerUUID`. `pendingPlayerUUID` is the Mojang UUID chosen in `/online`, waiting for a Mojang-verified join (see §4.2). `offlineUUID` is only written by 1.2.x–1.3.0 (they migrated data back to it) and is cleared on every mode change. `totpSecret` (null = no 2FA, `hasTwoFactor()`), `totpTrustedIp`/`totpTrustedUntil` (`isTrustedIp`, only honored while `twoFactorTrustIpDays` > 0) and `totpMissedAt` (ms; see the missed code alert in §4.2).
- **`PlayerFiles`** — read-only view of `playerdata/<uuid>.dat` (last saved time), used by `/directauth uuid` and `/online`'s player choice.
- **`PositionManager`** — JSON store of `UUID → StoredLocation` (dimension, x/y/z, yaw/pitch, health, food, saturation, fire ticks). Populated on join (with the real position of a hidden player, see `HiddenPositions`; an existing entry is never overwritten), drained on successful login. Written atomically (temp file + move) on its own thread from a snapshot, flushed on stop; a corrupt file is moved aside to `*.corrupt-<ts>` instead of crashing startup. Players who have never played (zero play time) are not stored — they are at spawn anyway.

---

## 5. Configuration & Localization

### 5.1 `ModConfig` (`world/serverconfig/DirectAuth-config.json`)
Gson, pretty-printed. Loaded once on `ServerStartedEvent`; missing fields are filled with defaults and the file rewritten.

| Group | Fields (defaults) |
|---|---|
| General | `language` (`"en"`) |
| Session | `sessionGracePeriod` (600s), `sessionCleanupInterval` (10 min) |
| Password | `minPasswordLength` (4), `maxPasswordLength` (32) |
| Login flood | `maxLoginAttempts` (5), `loginCooldownMs` (3000), `loginLockoutSeconds` (300), `loginTimeout` (60s) |
| Anti-bot | `registrationDelay` (1s), `maxAccountsPerIP` (5) |
| Two-step verification | `twoFactorIssuer` (`""` = the MOTD; name shown in the authenticator app), `twoFactorTrustIpDays` (0 = always ask; off by default because whoever shares the IP is often who knows the password), `twoFactor` (`"optional"`; `disabled` \| `optional` \| `ops` \| `everyone`, unknown values are logged and read as `optional`, see §4.2) |
| Other mods | `deferredScreenPayloads` (Neo Origins, MCA, Pixelmon, Dragon Survival and Starter Kit screen payloads), `heldPayloadExceptions` (Starter Kit's timed reply), `logJailPayloads` (false; logs the payload ids jailed players receive, to find a new mod's screen), `otherModsDefaultsVersion`. Built-in ids live in `ModConfig.DEFAULT_SCREEN_PAYLOADS` / `DEFAULT_HELD_EXCEPTIONS` with the version that added them; bump `OTHER_MODS_DEFAULTS` when adding one so existing configs get it on load (ids an admin removed later don't come back). |

### 5.2 `LangConfig` (`world/serverconfig/DirectAuth-lang-<code>.json`)
Not in `assets/<modid>/lang/`. Messages are flat string fields on `LangConfig` (≈70 keys: `msgWelcome`, `errWrongPassword`, `msgAuthReminder`, `msgPremiumEnabled`, etc.). Resolved via `DirectAuth.getConfig().getLang().<field>`. Placeholders use `String.format` (`%d`, `%s`). Color codes use Minecraft `§` sequences.

Both `en` and `es` files are written on startup; the active one is selected by `ModConfig.language`. To add a language, add `LangConfig.load(dir.resolve("DirectAuth-lang-<code>.json"), "<code>")` in `ModConfig#load` and supply translations in `LangConfig` static blocks.

### 5.3 Runtime files (all under `<world>/serverconfig/`)

| File | Purpose |
|---|---|
| `DirectAuth-config.json` | `ModConfig` |
| `DirectAuth-lang-en.json`, `DirectAuth-lang-es.json` | `LangConfig` per language |
| `directauth.db` | SQLite user store |
| `DirectAuth_positions.json` | `PositionManager` checkpoints |
| `DirectAuth_users.json.MIGRATED` | Legacy JSON backup (created once) |

---

## 6. Build & Dev Workflow

All commands from repo root. Java 21 must be on `PATH` or via a Gradle toolchain provider.

```powershell
.\gradlew build                 # compile + jar (output in build/libs/directauth-neoforge-1.21.1-<version>.jar)
.\gradlew runClient             # dev client (run/ dir, DEBUG logs, REGISTRIES marker)
.\gradlew runServer             # dev server
.\gradlew runData               # data generation → src/generated/resources/
.\gradlew runGameTestServer     # gametest harness
.\gradlew publish               # publish to local repo/ maven
.\gradlew --refresh-dependencies
```

- Mod metadata is **generated**: edit `src/main/templates/META-INF/neoforge.mods.toml`, not `src/main/resources/META-INF/neoforge.mods.toml`. The `generateModMetadata` task expands `${mod_id}`, `${mod_version}`, `${neo_version}`, etc. from `gradle.properties` and runs on IDE sync.
- No unit tests, no Checkstyle/Spotless, no pre-commit hooks. The only CI is `.github/workflows/build.yml` running `./gradlew build` on Ubuntu.
- End-to-end smoke tests live in `tools/smoke-test/` (Linux, Node ≥ 22.5): `cd tools/smoke-test && npm ci && ./run-all.sh` builds the mod, runs the dev server in `runs/smoke-test/` (needs `eula=true` there) and drives it with Mineflayer bots, RCON and SQLite checks (~4 min, exit code ≠ 0 on failure). Run it after changing the auth flow, restrictions, Online Mode or admin commands, and add a test for new behavior. Not part of CI.
- The smoke-test server is the `smokeServer` run: `runServer` plus the test mod in `src/testmod/` (source set `testmod`), which stands in for other mods (optional payloads both ways, a server-opened menu, first-join teleports, `/datest` commands). `runServer`, `runClient` and the jar only contain DirectAuth. CI's `gradlew build` does not compile the test mod; `run-all.sh` does (`testmodClasses`).
- Tests with real third-party mods live in `tools/mod-tests/` (Linux, `xvfb-run`, ~6 GB RAM): `cd tools/mod-tests && node run.js [scenario...]` runs a NeoForge dev server with DirectAuth and the mods of each scenario, and a real NeoForge client under Xvfb driven by the `directauth_modtests` harness (separate Gradle build, newer NeoForge, mods pinned with sha512 in `mods.json`). One scenario per mod: screens at first join, packets an impostor could send, first-join teleports. Run it before a release and after changing anything in `network/` or the jail. Not part of CI.
- Working dir for runs is `run/`. Logs and the dev world live there.

---

## 7. Conventions & Gotchas

### Code style
- Standard Java conventions: `PascalCase` classes, `camelCase` methods/fields, `UPPER_SNAKE_CASE` constants.
- Comments and existing string literals mix English and Spanish (the author's native language). User-visible strings belong in `LangConfig`, never inline.
- UTF-8 enforced at compile time (`options.encoding = 'UTF-8'`).

### Threading
- Anything touching `DatabaseManager` is async — always chain via `.thenAcceptAsync(..., AuthTasks.onServerThread(server))` to land mutations back on the server thread (plain `server` as executor runs the callback on the wrong thread during shutdown).
- `MojangAPI` callbacks must also be marshalled back to the server thread before touching player state.
- PBKDF2 costs ~50-150 ms per hash: never call `LoginManager.hashPassword` / `verifyPassword` on the server thread; use the `*Async` variants. For player commands, wrap the future with `AuthTasks.begin` / `AuthTasks.finish`, which also re-resolves the player (they may have respawned or disconnected by the time it completes).
- Player-state maps in `LoginManager` and `PlayerRestrictionHandler` are `ConcurrentHashMap` — preserve that when adding new ones.

### Singletons
- Don't `new` managers. Use `DirectAuth.getLoginManager()`, `getDatabaseManager()`, `getPositionManager()`, `getConfig()`.
- Initialization order matters: config and DB are wired in `ServerStartedEvent`, so don't touch them in the mod constructor.

### Anti-bot expectations
When changing registration / login flow, preserve all of: `registrationDelay`, `maxAccountsPerIP` (checked atomically with the INSERT in `DatabaseManager#registerUserAsync`), grace-session IP and account binding, the hidden position at join (`HiddenPositions`: a jailed returning player never receives their real dimension, coordinates or surroundings before authenticating; any new way to skip the jail must go through `AutoLogin` so load time and join time agree), login cooldown, per-account max-attempts lockout (must not reset on reconnect), anchored-position enforcement, the `loginTimeout` kick, the `network/` jail (held mod payloads, vanilla allowlist, deferred screens and menus), and for two-step verification: code failures in the same lockout (never reset by a correct password alone), one use per code step, and never logging codes or secrets. These are the security surface — regressions here are silent and dangerous.

### Online Mode and UUIDs
An account's UUID never changes with its mode (see §4.2). Don't reintroduce moving player files between UUIDs: mods with data in memory overwrite them, and every mod would need its own migration rules. Changing *how* a login gets the account's UUID belongs in `MixinServerLoginPacketListenerImpl`. The smoke test logs bots in as premium through a fake session server (`premium()` in `tools/smoke-test/lib.js`).

### Things that look like bugs but aren't
- A new connection with the exact name of an offline account kicks the connected owner, even before it authenticates ("You logged in from another location"): vanilla's duplicate-login rule (`PlayerList.disconnectAllPlayersWithProfile`, same UUID), inherited on purpose. The newcomer is jailed and hidden at spawn, and an authenticated owner gets back in with their grace session from their IP. Open to change if users ask for it. The smoke test `duplicate login by an impostor does not move the owner` asserts it.
- In a world opened to LAN, a guest who types the owner's name gets the owner's profile without any Mojang check (vanilla `ServerLoginPacketListenerImpl.handleHello` tests the owner's name before `usesAuthentication`), so the same duplicate-login rule kicks the host and their world closes for everyone. Vanilla behavior, also without DirectAuth; the guest can never take the owner's account, because the owner is always connected while the world is open. Such a guest is not hidden at join either (`HiddenPositions` skips the owner's profile, since vanilla hands it `level.dat`'s shared player tag), so it may receive the host's position before the host is kicked. Left as is, like the duplicate login above.
- The `assets/examplemod/lang/en_us.json` placeholder file is leftover from the NeoForge mod template; real strings live in `LangConfig`.
- `Documentation-NeoForge/` (NeoForged docs) and `Documentation/` (Forge docs) are git-ignored upstream docs, not project documentation. Don't `git add` them.

---

## 8. When You Change Things

- **Adding a command** → new class in `commands/`, register it from `DirectAuth#registerCommands` (called by `RegisterCommandsEvent`).
- **Adding a config field** → add field + default in `ModConfig`, the loader rewrites the JSON automatically on next start.
- **Adding a message** → add field in `LangConfig` with both English and Spanish defaults; reference via `getConfig().getLang().<field>`. Existing language files keep the old text of a key, so when a message's meaning changes, rename its key.
- **Adding a persistent column** → migrate the SQLite schema in `DatabaseManager#initDatabase` (ALTER TABLE with a try/catch on `SQLITE_ERROR` is the existing pattern), **bump `SCHEMA_VERSION`** so existing databases are backed up automatically before the change, and add the field to `UserData`. Keep the change readable by older versions (they ignore extra columns) and check it with `DOWNGRADE_REF=<previous release> ./run-all.sh` in `tools/smoke-test/`.
- **Adding a restriction** → add a `@SubscribeEvent` method in `PlayerRestrictionHandler` and gate it on `PlayerRestrictionHandler#isRestricted` (which already excludes `FakePlayer`s). Add a check to the jail test in `tools/smoke-test/tests.js`, with a positive control after `/login` so the test cannot pass by accident.

Keep this file in sync with what's actually in the code. If you make an architectural change that contradicts a section here, update the section in the same PR.
