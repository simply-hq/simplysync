# Client API — Kotlin

The Kotlin client is a **full engine**, not just the protocol core. Like
`@simplysync/engine`, it owns a local SQLite database, a typed schema, the HLC
clock, the outbox, a reactive query cache, and the sync loop — so you call
`insert` / `update` / `query` and collect reactive results into Compose, the same
way the React version works. It lives in
[`apps/todolist/kotlin`](../../apps/todolist/kotlin/README.md)
(`com.simplysync.kotlin`), built on the protocol port in the same package.

> This page mirrors the [React/TypeScript guide](./guide.md) section-for-section.
> For the on-the-wire protocol and the versioned mnemonic identity migration, see
> [Native clients](./native.md).
> Pure JVM (no Android framework deps), so it unit-tests without an emulator.

> **Looking something up?** Jump to the [API reference](./reference.kotlin.md) or [Common pitfalls](./pitfalls.md).

## Mental model

- **The local SQLite database is the source of truth.** Reads come from it; writes
  land in it first, so the app is fully usable offline.
- **Every write also produces an encrypted sync event.** The engine queues it in a
  local outbox and pushes it when a relay is configured and reachable.
- **Sync is automatic and opportunistic.** The engine polls, pushes the outbox,
  pulls remote events, decrypts them, and applies them last-writer-wins. You
  rarely call `sync()` yourself.
- **Queries are reactive.** `liveQuery` returns a `StateFlow` that re-emits when
  the rows it depends on change — from a local write *or* an incoming sync.

![A local write makes the liveQuery StateFlow re-emit instantly, then syncs in the background; remote changes are pulled, decrypted, applied and re-emit again](./images/write-flow-kotlin.svg)

## Setup

### Clone the source module

Use the `kotlin` selective clone preset, then include its directory as a local
Gradle project:

```sh
bun run clone kotlin ../my-kotlin-sync
```

```kotlin
// settings.gradle.kts
include(":simplysync-kotlin")
project(":simplysync-kotlin").projectDir =
    file("../my-kotlin-sync/apps/todolist/kotlin")

// app/build.gradle.kts
dependencies {
    implementation(project(":simplysync-kotlin"))
}
```

It exposes kotlinx-serialization, coroutines, and OkHttp as API dependencies.
Android injects an `android.database` driver. A JVM app using the optional
`JdbcSqliteDriver` also adds
`runtimeOnly("org.xerial:sqlite-jdbc:3.45.3.0")`; desktop SQLite binaries are
deliberately not pulled into Android apps. The
[Kotlin source README](../../apps/todolist/kotlin/README.md#clone-and-use-the-source)
includes the standalone test command.

Treat the protocol core as **pinned** — update it wholesale, don't fork it, or
clients stop being able to sync with each other.

### Define a schema

A schema is `{ table -> { column -> Column } }`. Column types come from the
engine's typed DSL and double as runtime validators.

```kotlin
val appSchema = Schema(mapOf(
    "category" to mapOf(
        "id" to Column.id("category"),
        "name" to Column.nonEmptyString,
    ),
    "entry" to mapOf(
        "id" to Column.id("entry"),
        "description" to Column.nonEmptyString,
        "amountCents" to Column.finiteNumber,
        "categoryId" to Column.nullable(Column.id("category")), // nullable foreign key
    ),
))
```

You declare `id` per table. The engine adds three **system columns** to every
table automatically: `createdAt`, `updatedAt` (ISO/HLC strings), and `isDeleted`
(a `0 | 1` SQLite boolean). You never write `CREATE TABLE`.

**Built-in column types:** `Column.string`, `.nonEmptyString`,
`.nonEmptyString1000`, `.positiveInt`, `.finiteNumber`, `.sqliteBoolean`,
`.simpleName`, `.mnemonic`, and `.id("Table")`. Wrap any with `Column.nullable(...)`
to allow `null`, or `Column.maxLength(n, ...)` to bound a string.

### Create the engine

`createSync(deps)` takes the platform plumbing once, then returns a factory you
call with your schema and config — exactly like the TS `createSync(deps)(schema,
config)`.

```kotlin
val deps = SyncEngineDeps(
    makeDriver = { name -> JdbcSqliteDriver(dbPath(name)) }, // platform SQLite (see Platform drivers)
    secureStorage = AndroidSecureStorage(context),           // OS secret store (see Platform drivers)
    reloadApp = { /* re-evaluate app state after restore/reset */ },
)

val engine = createSync(deps)(appSchema, SyncEngineConfig(
    name = "my-app",
    transports = emptyList(), // local-only until you add a relay
    syncIntervalMs = 3000,                                    // poll cadence
    schemaVersion = 1,                                        // optional; default 1
))

engine.ready() // suspend: resolves once the DB is open and the owner is loaded
               // throws SyncInitException when boot refuses the recovery key
```

Keep `schemaVersion` at `1` for additive table and column changes. Only bump it
when payload meaning changes incompatibly. Older clients durably retain a newer
payload without partially applying it, then replay it after an upgraded app
declares support.

What's safe to change after release — adding columns, renaming, removing,
changing a type — is covered in [Schema evolution](./schema.md).

On first run the engine mints a new owner (a fresh 12-word recovery phrase,
stored via `secureStorage`). On later runs it loads the existing one — including
an `sf1_` key, which still derives. If the saved key can't be trusted, boot
refuses instead of minting over this device's data
([When boot refuses the recovery key](#when-boot-refuses-the-recovery-key)).

### Platform drivers

The engine is platform-agnostic: you inject a SQLite driver and a secret store.

**`SqliteDriver`** — a thin synchronous wrapper over the platform's SQLite:

```kotlin
interface SqliteDriver {
    fun exec(sql: String, params: List<SqliteValue> = emptyList())
    fun select(sql: String, params: List<SqliteValue> = emptyList()): List<Map<String, SqliteValue>>
    fun <T> transaction(body: () -> T): T
}
```

`JdbcSqliteDriver(path)` (libsqlite3-jdbc) is the default for JVM/desktop and the
tests (`":memory:"` for in-memory). On Android, inject a thin
`android.database.sqlite`-backed implementation instead.

**`SecureStorage`** — stores the recovery secret in the OS secret store
(`getItem` / `setItem` / `removeItem`). `InMemorySecureStorage` is for tests; on
Android, back it with the Keystore / `EncryptedSharedPreferences`.

`getItem` must **throw** when the store is locked or unavailable, and return
`null` only when the item truly does not exist. Boot reads "no credential" as
either "refuse: this data's key is missing" or "first run: mint a new owner",
so a locked store that answers `null` gets the user a recovery screen, or a
new owner on an empty database. On Android this is a real window: a
credential-encrypted `EncryptedSharedPreferences` or a Keystore key that needs
the user is unusable in Direct Boot before the first unlock, and boot
receivers, FCM and WorkManager can launch the app then; the Keystore can also
fail transiently. When `getItem` throws, boot fails plainly: nothing is
written, no `refusal` is published, `ready()` returns with `appOwner()` null
and the reason on `lastError`, and local rows stay as they were. Once the
store is usable (for example on `ACTION_USER_UNLOCKED`), call
`engine.retryBoot()`, which re-runs the identity decision in place and
returns `true` when the engine has an owner:

```kotlin
engine.ready()
if (engine.appOwner() == null && engine.refusal.value == null) {
    // The store threw (locked or unavailable). Retry when the user unlocks.
    onUserUnlocked { scope.launch { engine.retryBoot() } }
}
```

## State management

### Writing data

Mutations are synchronous against local SQLite and return a `MutationResult`. Each
also enqueues an encrypted envelope for sync. Pass columns as `vararg Pair`s —
`String`, `Int`/`Long`, `Double`, `Boolean`, and `null` are accepted directly.

```kotlin
// insert — the engine generates the id and system columns
val result = engine.insert("entry",
    "description" to "Coffee",
    "amountCents" to -450,
    "categoryId" to null,
)
when (result) {
    is MutationResult.Ok -> println(result.value)
    is MutationResult.Failure -> println(result.message)
}

// update — requires the id; updates only the fields you pass
engine.update("entry", "id" to id, "amountCents" to -500)

// upsert — insert or update by id
engine.upsert("entry", "id" to id, "description" to "Latte")
```

**Deletes are soft.** Set the `isDeleted` system column and filter it out in your
queries:

```kotlin
engine.update("entry", "id" to id, "isDeleted" to sqliteTrue)
```

Values are validated against the schema, so an invalid write returns
`MutationResult.Failure(message)` rather than corrupting the row.

### Querying data

Build a query once with `createQuery` from SQL plus a mapper that turns each `Row`
into a typed value. Double-quote table names so the reactive cache knows which
writes affect the query.

```kotlin
data class EntryRow(val id: String, val description: String, val amountCents: Double, val categoryName: String?)

val entriesQuery = engine.createQuery("""
    select e.id as id, e.description as description, e.amountCents as amountCents,
           c.name as categoryName
    from "entry" e
    left join "category" c on c.id = e.categoryId
    where e."isDeleted" = 0
    order by e."createdAt" desc
""") { row ->
    EntryRow(row.string("id"), row.string("description"), row.double("amountCents"), row.stringOrNull("categoryName"))
}

val rows = engine.loadQuery(entriesQuery)     // one-shot read → List<EntryRow>
val cached = engine.getQueryRows(entriesQuery) // cached snapshot
```

`Row` has typed accessors: `string` / `stringOrNull` / `int` / `long` / `double` /
`boolean` / `has`.

### Reactive queries with Compose

`engine.liveQuery(query)` returns a `StateFlow<List<Row>>` — the Kotlin analog of
React's `useQuery`. It re-emits whenever a local write or an incoming sync changes
the data. `engine.syncState` is a `StateFlow<SyncState>` for status UI.

```kotlin
@Composable
fun Ledger(engine: SyncEngine) {
    val entries by engine.liveQuery(entriesQuery).collectAsState()
    val state by engine.syncState.collectAsState()

    Column {
        SyncBadge(state)
        Button(onClick = { engine.insert("entry", "description" to "Tea", "amountCents" to -300) }) {
            Text("Add")
        }
        LazyColumn {
            items(entries) { e -> Text("${e.description}: ${e.amountCents}") }
        }
    }
}
```

- **`engine.liveQuery(q)`** → `StateFlow<List<Row>>`; collect it. Re-emits on a
  local write *or* an incoming sync. (The flow for a query is shared.)
- **`engine.syncState`** — a `StateFlow<SyncState>` ([Syncing with a relay](#syncing-with-a-relay)).
- **`engine.subscribeQuery(q) { … }`** — the low-level listener `liveQuery` wraps.

## Identity management

### The owner & recovery key

A user's whole account derives from one secret. The engine manages it through
`secureStorage` and exposes the owner:

```kotlin
val owner = engine.appOwner()    // suspend → AppOwner? (or engine.currentOwner)
owner?.id          // public owner id used for relay routing
owner?.recoveryKey // the secret to back up — a recovery phrase, or an sf1_ key
owner?.writeKey    // bearer token presented to the relay (a capability)
owner?.mnemonic    // the phrase, if the owner was derived from one

// UX: reveal the phrase on demand instead of gating onboarding on it. Simply
// Finance for iOS keeps "Show Recovery Phrase" in Settings behind Face ID; on
// Android use BiometricPrompt with the device credential as fallback. Show
// "Authenticating…" while the prompt is up, then offer Hide and Copy. Mark the
// copied clip sensitive (ClipDescription.EXTRA_IS_SENSITIVE) so Android 13+
// hides its preview. Prompt the user to save it when they first turn on sync,
// since that's when it matters.
```

Surface `owner.recoveryKey` so the user can save it — it's the
**only** thing that can decrypt their data.

> **Interop and upgrades.** New Kotlin mnemonic identities use the same
> `"SimplySync"` SLIP-21 profile as TS/Swift. Existing Evolu-derived Android
> databases remain on their legacy profile; the engine detects and records that
> choice instead of silently changing owners. Full detail is in the
> [interop boundary](./native.md#identity-derivation-the-interop-boundary).

### When boot refuses the recovery key

> **Behaviour change.** Earlier Kotlin builds minted a new owner in these
> cases, overwrote the saved value and kept the rows, silently splitting the
> device from the owner's other devices.

Boot refuses, rather than minting a new owner over this device's data, when
the saved credential can't be trusted. Nothing is written to secure storage
(not even the profile marker or a tidier spelling of the phrase) and no relay
is contacted. `engine.ready()` throws `SyncInitException`, and
`engine.refusal` (a `StateFlow<SyncInitException?>`) holds it; `lastError`
carries its message:

| `kind` (`InitErrorKind`) | `kind.value` | What happened | Offer |
| --- | --- | --- | --- |
| `INVALID_STORED_CREDENTIAL` | `invalidStoredCredential` | The saved key is corrupted or truncated | Enter the phrase, or start a new key and keep the data |
| `MISSING_STORED_CREDENTIAL` | `missingStoredCredential` | The saved key is gone but the data is here (Auto Backup restored the database but not the Keystore, cleared app credentials, a renamed storage key) | Same |
| `CREDENTIAL_OWNER_MISMATCH` | `credentialOwnerMismatch` | The saved key belongs to a different owner than the data | Same |
| `INVALID_EXTERNAL_CREDENTIAL` | `invalidExternalCredential` | Your `externalAppOwner` doesn't parse | Fix what your app supplies |

```kotlin
try {
    engine.ready()
} catch (e: SyncInitException) {
    showRecoveryScreen(e.kind, e.message) // the message never contains the credential
}

// Or drive Compose from the state: it goes back to null once recovered.
val refusal by engine.refusal.collectAsState()

// "Enter your recovery phrase": the phrase this data belongs to is adopted
// without wiping anything or contacting a relay. Another owner's phrase is an
// ordinary restore (relay check, then wipe and pull).
engine.restoreAppOwner(phrase)

// "Start a new key and keep this data": the rows move to a new owner and are
// re-uploaded under it. The old owner can't be closed (its key is gone).
val result = engine.rekeyAppOwner()
showRecoveryPhrase(result.owner.recoveryKey)
```

UX for the recovery screen:

- Say what happened in plain words and that nothing was deleted. Put the
  phrase field first; most users who see this still have their phrase.
- Label the second action by its outcome ("Start a new key and keep my data")
  and confirm it: the owner's other devices stay on the old key, and edits
  made here no longer reach them.
- While the screen is up, local rows still read (`liveQuery`, `loadQuery`,
  `getQueryRows`), so you can show the data. `appOwner()` is `null`; writes
  return `MutationResult.Failure` with the refusal message; `exportDatabase`
  throws the `SyncInitException`; `purgeDeleted` purges nothing; `sync()`,
  polling and `getRelayStatuses()` contact no relay; `closePreviousAppOwner()`
  returns an empty list.
- `resetAppOwner(force = true)` (empty database, new owner; without `force` it
  throws `IllegalStateException`) and `importDatabase(file, recoveryKey = …)`
  also work from here, for "start over" and "I have a backup file".
- Each recovery call finishes the boot work it skipped (deferred replay, the
  first sync, polling), clears `refusal` and `lastError`, and from then on
  `ready()` returns normally — unlike TypeScript, where `ready` stays
  rejected. No new engine is needed.

Under `externalAppOwner` the app owns the credential, so only the app can fix a
refusal: supply the owner the data belongs to, or, after a
`CREDENTIAL_OWNER_MISMATCH`, call `rekeyAppOwner()` to move the data to the
owner you now supply. `restoreAppOwner` and `resetAppOwner` throw
`EngineException` there.

A phrase can derive two owners in this engine, one per
`MnemonicIdentityProfile`. The database records its owner (`owner:id`), and
boot adopts whichever derivation names it, repairing the profile marker if it
was lost or stale, so a legacy `EVOLU_LEGACY_V1` install keeps booting with no
user action. A phrase is refused as a mismatch only when neither derivation
names the data's owner. The full rules are in
[Identity at boot](./sync.md#identity-at-boot).

### Restore on a new device

Boot with the saved secret and sync from scratch:

```kotlin
engine.restoreAppOwner(recoveryKey)               // refuses to wipe unless the relay confirms data

// UX, modelled on the Simply Finance iOS app's Restore screen:
// - Keep Restore disabled until the input looks complete (12, 15, 18, 21, or 24
//   words, or an sf1_ key), and trim it before passing it in.
// - When ConnectivityManager reports no network, say so up front and offer a
//   backup file instead, rather than letting the user wait for a timeout.
// - Flip an `isRestoring` state to show a spinner on the disabled button before
//   launching the coroutine, so a second tap can't start a second restore.
// - On failure, show a plain message ("That phrase isn't valid.") and keep what
//   the user typed so they can fix a word.
// - Once it returns, navigate straight into the app and show a small "Syncing
//   your data…" banner until the first sync settles, instead of a full-screen
//   wait. Writes made meanwhile are safe under last-writer-wins.

// Intentional switch to a new/empty owner: offer it only behind a confirm.
engine.restoreAppOwner(recoveryKey, force = true)
```

Restore throws `EngineException` when nothing changed. `status == 410` means a
relay closed that owner on purpose — the phrase was retired by a
[re-key](#re-key-after-a-leaked-phrase) — so ask for the new phrase instead of
saying "no backup found".

For a BIP39 phrase, restore probes both the current cross-platform profile and
the older Evolu-derived Android profile, then selects the owner that actually has
relay data. If you already know the profile (including an offline forced
restore), pass it explicitly:

```kotlin
engine.restoreAppOwner(
    phrase,
    MnemonicIdentityProfile.EVOLU_LEGACY_V1,
    force = true,
)
```

### Reset to a new owner

Reset mints a brand-new owner and wipes local data. It is the most
destructive call in the engine — the new owner has never synced anywhere, so no
relay can give the old data back. It refuses unless a relay is confirmed to hold
a copy, throwing `IllegalStateException` with the condition that failed
(unpushed changes, offline, no relay configured, relay holds nothing):

```kotlin
// UX: confirm first with a destructive dialog whose copy says exactly what goes
// and what stays, e.g. "This removes the recovery phrase and local data from this
// device only. Encrypted relay data is not deleted and can be restored with the
// phrase." Show progress while it runs; reloadApp replaces the UI.
try {
    engine.resetAppOwner()
} catch (e: IllegalStateException) {
    // Show e.message, offer a backup, and only then force it.
    val backup = engine.exportDatabase() // hand the user the file first
    engine.resetAppOwner(force = true)
}
```

Both call your `reloadApp` afterward so the UI re-evaluates against the new owner.

### Re-key after a leaked phrase

`rekeyAppOwner` moves this device's data to a **new** owner and keeps every
row: the opposite of reset. Every configured relay is re-seeded with the
current rows under the new owner, then the old owner is closed on each relay
that holds the new copy, so the leaked phrase stops working there.

```kotlin
// UX: run it from a synced device, behind a confirm that says what it does:
// "Creates a new recovery phrase and deletes the synced copy under the old one.
// Your other devices will need the new phrase."
val result = engine.rekeyAppOwner()           // or rekeyAppOwner(recoveryKey = phrase)
showRecoveryPhrase(result.owner.recoveryKey)  // the only credential from now on

if (result.closed.any {
        it.outcome == OwnerCloseResult.Outcome.PENDING || it.outcome == OwnerCloseResult.Outcome.FAILED
    }
) {
    // A relay was unreachable or still uploading. Its old copy is kept and the
    // old credential is remembered; retry later (boot also retries on its own).
    val again = engine.closePreviousAppOwner()
}
```

- `closed` has one `OwnerCloseResult(url, outcome, message)` per configured
  relay: `CLOSED`, `NOT_FOUND` (the relay never held the old owner), `PENDING`
  (not attempted: no new copy there yet), or `FAILED`.
- `closeOldOwner = false` re-keys without closing anything; the old credential
  is then forgotten.
- No reload: `appOwner()` returns the new owner immediately.
- Other devices get a terminal `NotSynced(status = 410)` once the old owner is
  closed. Restore the new phrase on them with `restoreAppOwner` — after letting
  them sync before the re-key, because restore replaces local data.
- A phrase is derived with the current owner's profile, so an owner on the
  legacy `EVOLU_LEGACY_V1` profile gets a new phrase on that profile (restore
  on another Kotlin device finds it; TypeScript and Swift cannot read either
  phrase). Moving such an owner to an `sf1_` key is refused unless
  `closeOldOwner = false`.
- Refuses with `EngineException`, changing nothing, under `externalAppOwner`,
  for the current credential, or while an earlier re-key's close is still
  pending.
- After a refused boot it starts a new owner that keeps the rows, closes
  nothing (`closed` is empty), and reports the data's `owner:id` as
  `previousOwnerId`, which is `String?`: `null` on a database from before
  owner markers.

Re-keying cannot recall data someone already pulled with the old phrase, and
blob chunks are not migrated. See
[…my recovery phrase leaks?](./sync.md#my-recovery-phrase-leaks) for the
crash-safety guarantees and limits.

### Back up to a file

`exportDatabase()` builds the file a user carries to a new main device without
relying on a relay: every app table (tombstones included), the recovery key and
the sync cursors, encrypted. It returns the file's JSON text; writing it out
(share sheet, Storage Access Framework) stays with you.

```kotlin
val backup = engine.exportDatabase()                        // keyed by the recovery key
val sealed = engine.exportDatabase(passphrase = passphrase) // a separate secret

engine.importDatabase(backup, recoveryKey = phrase)         // or passphrase = passphrase
```

- By default the file is keyed by the owner's recovery key, so restoring needs
  nothing new; `recoveryKey` defaults to this device's own. A passphrase is an
  independent secret that survives losing the phrase (PBKDF2-SHA256, 600,000
  iterations, NFKC-normalized). An empty passphrase means recovery keying.
- The format is the TypeScript engine's: files move between Kotlin and
  TypeScript in both directions, in both modes.
- `importDatabase` adopts the backup's owner and **replaces** all local rows.
  The file proves ownership, so no relay is consulted. The outbox, seen set
  and deferred events start empty and no relay counts as seeded, so every
  configured relay is re-uploaded from the restored rows; the HLC is raised to
  the backup's mark; queries refresh; `reloadApp` runs.
- Everything is checked before anything is written. A file that is not a
  backup or fails its tag throws `SnapshotCryptoException` (`invalidEnvelope`,
  `decryptFailed`); a wrong or invalid credential, a missing passphrase,
  malformed contents or conflicting embedded credentials throw
  `EngineException`. Either way nothing changed.
- The credential lives in secure storage, outside the SQLite transaction. It is
  written first and written back if the replacement fails, so a failed import
  leaves both as they were. A crash between the two boots the backup's owner on
  an emptied database (never over the previous rows); running the import again
  completes it.
- Works while boot is refused; pass `recoveryKey` or `passphrase` explicitly.
- **Legacy profile.** An owner on `EVOLU_LEGACY_V1` exports its phrase under a
  Kotlin-only field. Another Kotlin device restores it on that profile;
  TypeScript (and any engine without the profile) refuses the file instead of
  deriving a different owner. An app pinned to `SIMPLYSYNC_V1` refuses it too.
- Under `externalAppOwner` only a backup of that owner imports, and secure
  storage is not written. A pending re-key close (`<name>:retiringOwner`) is
  left as it was: it still finishes, and is dropped if the backup is that
  owner.
- Tables or columns this build does not know are ignored; a table missing from
  the file ends up empty, a missing column reads `NULL`. Blob chunk bytes are
  not in the file: restored manifests still need their original chunk store.

## Syncing with a relay

### Connecting a relay & sync state

A relay is **optional** — without one the app is purely local-first. Configure one
(or several) via `transports`, at creation or at runtime:

```kotlin
engine.setTransports(listOf(Transport("https://relay.example.com")))
```

Setting transports triggers an immediate sync and starts the background poller.
You can still force a sync (`suspend`):

```kotlin
engine.sync() // push the outbox, then pull + apply remote events
```

Watch progress with `engine.syncState` (`getSyncState()` for a synchronous read):

| `SyncState` | Meaning |
| --- | --- |
| `Initial` | Idle, nothing synced yet. |
| `Syncing` | A push/pull is in flight. |
| `Synced(lastSyncedAt)` | Up to date. |
| `NotSynced(error, terminal, status)` | Failed. |

A **terminal** failure (auth/quota/bad request — 400/401/403/410/413) won't fix
itself by retrying the same batch, so the engine backs the poller off. Status
`410` means the owner was closed by a re-key on another device: prompt for the
new phrase.

With multiple relays, every one receives a full copy of the outbox and
`SyncState` stays `Synced` while **any** relay works. For the per-relay truth —
which relay is failing, and how full each one is against its per-owner storage
quota — use `getRelayStatuses()` (one `GET /v1/status` probe per relay):

```kotlin
for (s in engine.getRelayStatuses()) {  // suspend
    println("${s.url} reachable=${s.reachable} ${s.usedBytes}/${s.quotaBytes} bytes")
}
```

Use the same HTTPS relay URL on every platform, whether the relay runs on
Cloudflare or on your own server ([Self-hosting](./self-hosting.md)).

## Differences from the React engine

- **Raw SQL + a row mapper, not Kysely.** `createQuery` takes a SQL string and a
  `(Row) -> T` mapper instead of a typed query builder.
- **`StateFlow`, not hooks.** Compose collects `liveQuery(...).collectAsState()`
  and `syncState.collectAsState()` instead of `useQuery` / `useSyncState`.
- **Blobs are kit-level, caller-managed** (as in TypeScript and Swift):
  `Blob.encrypt` / `decryptChunk` / `decrypt` and `RelayClient.putBlob` /
  `hasBlob` / `getBlob`. Storing the manifest, queueing uploads and caching
  chunks is the app's job.
- **Not ported:** the fluent index builder.
- **`exportDatabase` returns JSON text** rather than an envelope object, and
  `importDatabase` takes that text.
- **A legacy mnemonic profile.** New phrases interoperate with TS/Swift; Kotlin
  additionally retains Evolu-derived owners for safe Android upgrades ([Identity management](#identity-management)).
- **A refused boot** throws `SyncInitException` (an `EngineException` with an
  `InitErrorKind`) from `ready()` and holds it on the `refusal` flow instead of
  `getError()`; `ready()` returns normally again once a recovery call succeeds
  ([When boot refuses the recovery key](#when-boot-refuses-the-recovery-key)).

---

**Next:** [Native clients](./native.md) (the cross-language map & interop
boundary) · [Sync & the relay](./sync.md) (the wire protocol the engine speaks).
