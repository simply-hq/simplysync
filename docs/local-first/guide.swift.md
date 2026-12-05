# Client API — Swift

The Swift client is a **full engine**, not just the protocol core. Like
`@simplysync/engine`, it owns a local SQLite database, a typed schema, the HLC
clock, the outbox, a reactive query cache, and the sync loop — so you call
`insert` / `update` / `query` and bind reactive results into SwiftUI, the same way
the React version works. It ships as the repository-root
[`SimplySync` Swift package](../../Package.swift); the
[`apps/todolist/swift`](../../apps/todolist/swift/README.md) todo
client compiles the same root `Sources/SimplySync/` tree.

> This page mirrors the [React/TypeScript guide](./guide.md) section-for-section.
> For the on-the-wire protocol and the identity interop boundary, see
> [Native clients](./native.md). Pure Foundation + CryptoKit + `SQLite3` — no
> third-party dependencies.

> **Looking something up?** Jump to the [API reference](./reference.swift.md) or [Common pitfalls](./pitfalls.md).

## Mental model

- **The local SQLite database is the source of truth.** Reads come from it; writes
  land in it first, so the app is fully usable offline.
- **Every write also produces an encrypted sync event.** The engine queues it in a
  local outbox and pushes it when a relay is configured and reachable.
- **Sync is automatic and opportunistic.** The engine polls, pushes the outbox,
  pulls remote events, decrypts them, and applies them last-writer-wins. You
  rarely call `sync()` yourself.
- **Queries are reactive.** A `LiveQuery` republishes its rows when the data it
  depends on changes — from a local write *or* an incoming sync.

![A local write updates LiveQuery.rows instantly, then syncs in the background; remote changes are pulled, decrypted, applied and update it again](./images/write-flow-swift.svg)

## Setup

### Clone the engine source

Use the `swift` selective clone preset:

```sh
bun run clone swift ../my-swift-sync
```

Add `../my-swift-sync` as a local package in Xcode and select the `SimplySync`
product, then:

```swift
import SimplySync
```

The engine is pure Foundation + Combine + CryptoKit + `SQLite3` (in the
iOS/macOS SDK), so there are no external dependencies and it also runs on
macOS. The [Swift source README](../../apps/todolist/swift/README.md#clone-and-use-the-source)
shows the manifest declaration.

### Define a schema

A schema is `{ table: { column: Column } }`. Column types come from the engine's
typed DSL and double as runtime validators.

```swift
let appSchema = Schema([
    "category": [
        "id": .id("category"),
        "name": .nonEmptyString,
    ],
    "entry": [
        "id": .id("entry"),
        "description": .nonEmptyString,
        "amountCents": .finiteNumber,
        "categoryId": .nullable(.id("category")), // nullable foreign key
    ],
])
```

You declare `id` per table. The engine adds three **system columns** to every
table automatically: `createdAt`, `updatedAt` (ISO/HLC strings), and `isDeleted`
(a `0 | 1` SQLite boolean). You never write `CREATE TABLE` — the engine derives it.

**Built-in column types:** `.string`, `.nonEmptyString`, `.nonEmptyString1000`,
`.positiveInt`, `.finiteNumber`, `.sqliteBoolean`, `.simpleName`, `.mnemonic`, and
`.id("Table")`. Wrap any with `.nullable(...)` to allow `null`, or
`.maxLength(n, ...)` to bound a string. Each validates on write and rejects bad
values with a typed message.

### Create the engine

`createSync(deps)` takes the platform plumbing once, then returns a factory you
call with your schema and config — exactly like the TS `createSync(deps)(schema,
config)`.

```swift
let deps = SyncEngineDeps(
    makeDriver: { name in try SQLite3Driver(path: dbPath(name)) }, // platform SQLite (see Platform drivers)
    secureStorage: KeychainStorage(),                              // OS secret store (see Platform drivers)
    reloadApp: { /* re-evaluate app state after restore/reset */ })

let engine = createSync(deps)(appSchema, SyncEngineConfig(
    name: "my-app",
    transports: [], // local-only until you add a relay
    syncIntervalMs: 3000,                                   // poll cadence
    schemaVersion: 1))                                      // optional; default 1

await engine.ready // resolves once boot settles; it never throws
if let refusal = engine.getRefusal() { /* boot refused the saved key: see below */ }
```

Keep `schemaVersion` at `1` for additive table and column changes. Only bump it
when payload meaning changes incompatibly. Older clients durably retain a newer
payload without partially applying it, then replay it after an upgraded app
declares support.

What's safe to change after release — adding columns, renaming, removing,
changing a type — is covered in [Schema evolution](./schema.md).

On first run the engine mints a new owner (a fresh 12-word recovery phrase,
stored via `secureStorage`). On later runs it loads the existing one — including
an `sf1_` key, which still derives. When the saved key can't be trusted, boot
refuses instead of minting: see
[When boot refuses the recovery key](#when-boot-refuses-the-recovery-key).

### Platform drivers

The engine is platform-agnostic: you inject a SQLite driver and a secret store.

**`SqliteDriver`** — a thin synchronous wrapper over the platform's SQLite:

```swift
protocol SqliteDriver: AnyObject {
    func exec(_ sql: String, _ params: [SQLiteValue]) throws
    func select(_ sql: String, _ params: [SQLiteValue]) throws -> [SQLiteRow]
    func transaction<T>(_ body: () throws -> T) throws -> T
}
```

`SQLite3Driver(path:)` is the bundled libsqlite3 implementation (`":memory:"` for
tests). 

**`SecureStorage`** — stores the recovery secret in the OS secret store:

```swift
protocol SecureStorage: AnyObject {
    func getItem(_ key: String) -> String?
    func setItem(_ key: String, _ value: String)
    func removeItem(_ key: String)
}
```

`KeychainStorage()` is the default; `InMemorySecureStorage()` is for tests.

## State management

### Writing data

Mutations are synchronous against local SQLite and return a `MutationResult`. Each
also enqueues an encrypted envelope for sync — you don't manage that. Column values
are `[String: SyncValue]`, and Swift literals work directly.

```swift
// insert — the engine generates the id and system columns
let result = engine.insert("entry", [
    "description": "Coffee",
    "amountCents": -450,
    "categoryId": nil,
])
switch result {
case .ok(let id): print(id)
case .failure(let message): print(message)
}

// update — requires the id; updates only the fields you pass
_ = engine.update("entry", ["id": .string(id), "amountCents": -500])

// upsert — insert or update by id
_ = engine.upsert("entry", ["id": .string(id), "description": "Latte"])
```

**Deletes are soft.** Set the `isDeleted` system column and filter it out in your
queries:

```swift
_ = engine.update("entry", ["id": .string(id), "isDeleted": sqliteTrue])
```

Values are validated against the schema, so an invalid write returns
`.failure(message:)` rather than corrupting the row.

### Querying data

Build a query once with `createQuery` from SQL plus the row type to decode into
(any `Decodable` struct). Double-quote table names so the reactive cache knows
which writes affect the query.

```swift
struct EntryRow: Decodable, Identifiable {
    let id: String
    let description: String
    let amountCents: Double
    let categoryName: String?
}

let entriesQuery = engine.createQuery("""
    select e.id as id, e.description as description, e.amountCents as amountCents,
           c.name as categoryName
    from "entry" e
    left join "category" c on c.id = e.categoryId
    where e."isDeleted" = 0
    order by e."createdAt" desc
""", as: EntryRow.self)

let rows = engine.loadQuery(entriesQuery)     // one-shot read → [EntryRow]
let cached = engine.getQueryRows(entriesQuery) // cached snapshot
```

### Reactive queries in SwiftUI

`engine.liveQuery(query)` returns a `LiveQuery` — the Swift analog of React's
`useQuery`. It's an `ObservableObject` whose `rows` republishes on the main thread
whenever a local write or an incoming sync changes the data. The engine is itself
an `ObservableObject`, so `engine.syncState` drives status UI.

```swift
struct Ledger: View {
    @ObservedObject var engine: SyncEngine
    @StateObject private var entries: LiveQuery<EntryRow>

    init(engine: SyncEngine) {
        self.engine = engine
        _entries = StateObject(wrappedValue: engine.liveQuery(entriesQuery))
    }

    var body: some View {
        VStack {
            SyncBadge(state: engine.syncState)              // re-renders on sync state change
            Button("Add") {
                _ = engine.insert("entry", ["description": "Tea", "amountCents": -300])
            }
            List(entries.rows) { e in                        // re-renders on any relevant change
                Text("\(e.description): \(e.amountCents)")
            }
        }
    }
}
```

- **`engine.liveQuery(q)`** → a `LiveQuery<Row>`; read `.rows`. Updates on a local
  write *or* an incoming sync.
- **`engine.syncState`** — the current `SyncState` ([Syncing with a relay](#syncing-with-a-relay)), published for SwiftUI.
- **`engine.subscribeQuery(q) { … }`** — the low-level listener `liveQuery` wraps.

## Identity management

### The owner & recovery key

A user's whole account derives from one secret. The engine manages it through
`secureStorage` and exposes the owner:

```swift
let owner = await engine.appOwner        // AppOwner? (or engine.currentOwner, sync)
owner?.id          // public owner id used for relay routing
owner?.recoveryKey // the secret to back up — a BIP39 phrase (12 words when minted) or an sf1_ key
owner?.writeKey    // bearer token presented to the relay (a capability)
owner?.mnemonic    // the phrase, if the owner was derived from one

// UX: reveal the phrase on demand instead of gating onboarding on it. Simply
// Finance for iOS keeps "Show Recovery Phrase" in Settings behind Face ID or
// the passcode (LAContext), shows "Authenticating…" while the prompt is up,
// then offers Hide and Copy. Copy to a local-only pasteboard item that expires
// after 60 seconds, and announce "Copied" to VoiceOver. Prompt the user to save
// it when they first turn on sync, since that's when it matters.
```

Surface `owner.recoveryKey` so the user can save it. It is the
**only** thing that can decrypt their data — lose it and the data is unrecoverable
by design. The engine keeps it in the Keychain, never in plain SQLite.

### When boot refuses the recovery key

> **Behaviour change.** Earlier Swift builds minted a new owner over an
> unreadable stored key or an invalid `externalAppOwner`, and adopted a
> database's rows under whatever key they found.

Boot refuses, rather than minting a new owner over this device's data, when
the saved credential can't be trusted. Nothing is written to the Keychain and
no relay is contacted. `ready` still resolves (it never throws in Swift); the
refusal is then on the engine as one of four `EngineError` cases, whose `kind`
is the name every engine uses:

| Case (`kind`) | What happened | Offer |
| --- | --- | --- |
| `.invalidStoredCredential` | The saved key is corrupted or truncated | Enter the phrase, or start a new key and keep the data |
| `.missingStoredCredential` | The saved key is gone but the data is here (Keychain not restored with a device backup, a renamed `name`) | Same |
| `.credentialOwnerMismatch` | The saved key belongs to a different owner than the data | Same |
| `.invalidExternalCredential` | Your `externalAppOwner` doesn't parse | Fix what your app supplies |

Read it with `engine.getRefusal()` (any thread, right after `await
engine.ready`) or observe the `@Published` `engine.refusal` in SwiftUI;
`lastError` carries the same message. Each recovery call clears it.

```swift
// In your root view: a recovery screen instead of the app.
if let refusal = engine.refusal {
    RecoveryView(message: refusal.description) // never shows the credential
}

// "Enter your recovery phrase": the phrase this data belongs to is adopted
// without wiping anything or contacting a relay. Another owner's phrase is an
// ordinary restore (relay check, then wipe and pull).
try await engine.restoreAppOwner(phrase)

// "Start a new key and keep this data": the rows move to a new owner and are
// re-uploaded under it. The old owner can't be closed (its key is gone), so
// `closed` is empty and `previousOwnerId` names the owner the rows had.
let result = try await engine.rekeyAppOwner()
showRecoveryPhrase(result.owner.recoveryKey)
```

The TodoList SwiftUI demo shows both actions (`RefusedRecoveryView` in
`apps/todolist/swift/SimplySyncDemo/Views.swift`). UX for the recovery screen:

- Say what happened in plain words and that nothing was deleted. Put the
  phrase field first; most users who see this still have their phrase.
- Label the second action by its outcome ("Start a new key and keep my data")
  and confirm it: the owner's other devices stay on the old key, and edits
  made here no longer reach them.
- While the screen is up, local rows still read (`liveQuery`, `loadQuery`,
  `getQueryRows`), so you can show the data. Writes return `.failure` with the
  refusal message, `exportDatabase` throws it, `purgeDeleted` returns `0`,
  `sync()` and polling contact no relay, `appOwner` is `nil`, and
  `closePreviousAppOwner()` returns `[]`.
- `resetAppOwner(force: true)` (empty database, new owner; without `force` it
  throws `.resetUnsafe`) and `importDatabase(file, recoveryKey:)` also work from
  here, for "start over" and "I have a backup file".

Under `externalAppOwner` the app owns the credential, so only the app can fix a
refusal: supply the owner the data belongs to, or, after a
`.credentialOwnerMismatch`, call `rekeyAppOwner()` to move the data to the owner
you now supply. `restoreAppOwner` and `resetAppOwner` throw
`.ownerSuppliedByApp` there. The full rules are in
[Identity at boot](./sync.md#identity-at-boot).

A credential write that does not read back from the Keychain throws
`.credentialNotSaved` from restore and reset, and fails a first-run boot,
changing nothing.

### When the device is still locked

iOS launches apps between a reboot and the first unlock (prewarming,
background fetch, pushes, widgets), and the Keychain can't be read then:
`KeychainStorage` stores the key `AfterFirstUnlock`. That is not a missing
key, so boot neither refuses nor mints. It fails with
`EngineError.secureStorageUnavailable` (no `kind`), writes nothing, and
publishes it as `engine.bootFailure` (`getBootFailure()` for a synchronous
read). Writes fail, queries return nothing and no relay is contacted;
recovery calls throw the same error. Show a neutral "waiting for the device
to be unlocked" state, not the recovery screen, and retry in place once it
is unlocked:

```swift
// Called on UIApplication.protectedDataDidBecomeAvailableNotification and
// when the scene becomes active.
if case EngineError.secureStorageUnavailable? = engine.getBootFailure() {
    try? await engine.retryBoot() // throws again if it is still locked
    // Then as after `ready`: booted, or refused (`engine.refusal`).
}
```

`retryBoot()` re-runs the whole boot, decision table included; concurrent
calls share one attempt, and it does nothing on an engine that booted. `ready`
resolved with the first attempt and does not move; `retryBoot()` returning is
the `ready` of each further attempt. The TodoList demo does exactly this
(`WaitingForUnlockView`). A custom `SecureStorage` that can become unreadable
should implement `canReadItem(_:)`, which defaults to `true`; returning nil
from `getItem` for a store it can't read would otherwise mean "no key".

### Restore on a new device

Boot with the saved secret and sync from scratch:

```swift
try await engine.restoreAppOwner(recoveryKey)
// By default this refuses to wipe local data unless the relay confirms the owner
// has data, so a wrong key or an unreachable relay can't destroy what's here.
//
// UX, modelled on the Simply Finance iOS app's Restore screen:
// - Keep Restore disabled until the input looks complete (12, 15, 18, 21, or 24
//   words, or an sf1_ key), and trim it before passing it in.
// - When NWPathMonitor reports no network, say so up front and offer a backup
//   file instead, rather than letting the user wait for a timeout.
// - Set an `isRestoring` flag that turns the button into a ProgressView and
//   disables it, and let SwiftUI draw it before you await.
// - On failure, show a plain message ("That phrase isn't valid.") and keep what
//   the user typed so they can fix a word.
// - Once it returns, route straight into the app and float a small "Syncing your
//   data…" banner until the first sync settles, instead of a full-screen wait.
//   Writes made meanwhile are safe under last-writer-wins.
// - On Apple devices the phrase can arrive with no typing at all through iCloud
//   Keychain; see iCloud sync (icloud.md).

// Intentional switch to a new/empty owner. Offer it only as an explicit choice
// ("Start with an empty wallet") behind a confirmation.
try await engine.restoreAppOwner(recoveryKey, force: true)
```

### Reset to a new owner

Reset mints a brand-new owner and wipes local data. It is the most
destructive call in the engine — the new owner has never synced anywhere, so no
relay can give the old data back. It refuses unless a relay is confirmed to hold
a copy, throwing `EngineError.resetUnsafe` with the condition that failed
(unpushed changes, offline, no relay configured, relay holds nothing):

```swift
// UX: confirm first with a destructive alert whose copy says exactly what goes
// and what stays, e.g. "This removes the recovery phrase and local data from this
// device only. Encrypted relay data is not deleted and can be restored with the
// phrase." Show progress while it runs; reloadApp replaces the UI.
do {
    try await engine.resetAppOwner()
} catch {
    // Show the reason (`error.localizedDescription`), let the user copy their
    // recovery phrase or otherwise save the data, and only then force it.
    try await engine.resetAppOwner(force: true)
}
```

The refusal message is the prompt; "back up first" is
[`exportDatabase()`](#back-up-to-a-file): hand the user the file, then force.

Both call your `reloadApp` afterward so the UI re-evaluates against the new owner.

Restoring a phrase whose owner a re-key has closed throws
`EngineError.ownerClosed` (the relay answered `410`), not `.noBackup`: tell the
user that phrase was retired and ask for the new one.

### Re-key after a leaked phrase

`rekeyAppOwner` moves this device's data to a **new** owner and keeps every
row: the opposite of reset. Every configured relay is re-seeded with the
current rows under the new owner, then the old owner is closed on each relay
that holds the new copy, so the leaked phrase stops working there.

```swift
// UX: run it from a synced device, behind a confirm that says what it does:
// "Creates a new recovery phrase and deletes the synced copy under the old one.
// Your other devices will need the new phrase."
let result = try await engine.rekeyAppOwner() // or rekeyAppOwner(recoveryKey: phrase)
showRecoveryPhrase(result.owner.recoveryKey)  // the only credential from now on

if result.closed.contains(where: { $0.outcome == .pending || $0.outcome == .failed }) {
    // A relay was unreachable or still uploading. Its old copy is kept and the
    // old credential is remembered; retry later (boot also retries on its own).
    let again = await engine.closePreviousAppOwner()
}
```

- `closed` has one `OwnerCloseResult(url:outcome:message:)` per configured
  relay: `.closed`, `.notFound` (the relay never held the old owner, or the
  transport is app-supplied, like iCloud, and has no close), `.pending` (not
  attempted: no new copy there yet), or `.failed`.
- `closeOldOwner: false` re-keys without closing anything; the old credential
  is then forgotten.
- No reload: `appOwner` is the new owner immediately.
- Other devices get `.notSynced(error:terminal: true, status: 410)` once the
  old owner is closed. Restore the new phrase on them with `restoreAppOwner`,
  after letting them sync before the re-key, because restore replaces local
  data.
- Throws `EngineError.rekeyRefused`, changing nothing, under
  `externalAppOwner`, for an invalid or current credential, or while an earlier
  re-key's close is still pending.
- After a refused boot it starts a new owner that keeps the rows; see
  [When boot refuses the recovery key](#when-boot-refuses-the-recovery-key).

Re-keying cannot recall data someone already pulled with the old phrase, and
blob chunks are not migrated. See
[…my recovery phrase leaks?](./sync.md#my-recovery-phrase-leaks) for the
crash-safety guarantees and limits.

### Back up to a file

`exportDatabase()` builds the file a user carries to a new main device without
relying on a relay: every app table (tombstones included) plus the recovery key
and sync cursors, encrypted. It is the TypeScript `exportDatabase` format, so a
file from either engine imports in the other. File I/O stays with you.

```swift
let backup = try await engine.exportDatabase()                     // keyed by the recovery key
let sealed = try await engine.exportDatabase(passphrase: secret)   // a separate secret
let file = try JSONEncoder().encode(backup)                         // save it, or hand it to a share sheet

try await engine.importDatabase(String(decoding: file, as: UTF8.self), recoveryKey: recoveryKey)
try await engine.importDatabase(sealed, passphrase: secret)        // an EncryptedEnvelopeV1 works too
```

By default the file is encrypted with a key derived from the owner's recovery
key, so restoring needs nothing new (`recoveryKey` defaults to this device's).
`passphrase:` protects it with a separate secret instead (PBKDF2-SHA256, 600,000
iterations, over the NFKC form of the text), one that survives losing the
recovery key. An empty passphrase means the recovery-key mode.

`importDatabase` adopts the backup's owner and **replaces** all local data: app
rows, tombstones, the sync cursors and the clock mark. The outbox, seen set and
deferred events start empty, and no relay's push state travels, so the next
sync re-seeds every configured relay from the restored rows (relays drop the
duplicates). Then `reloadApp` runs. A table or column this build does not know
is dropped; a table the file lacks ends up empty.

Everything is checked before anything changes. A wrong passphrase or tampered
file throws `SnapshotCryptoError.decryptFailed`, a file that is not a backup
`.invalidEnvelope`, and anything else — a recovery key for another owner, a
missing passphrase, a malformed row, two embedded credentials that disagree —
`EngineError.importRefused(reason)`. In each case the data and the stored
credential are as they were.

The credential lives in the Keychain, outside the SQLite transaction. The
import writes it first, then replaces the database in one transaction, and
writes the old credential back if that transaction fails. A crash between the
two boots the backup's owner on an emptied database; running the import again
completes it.

- Under `externalAppOwner` the app owns the credential: only a backup of that
  same owner imports, and secure storage is not touched.
- A pending re-key close (`<name>:retiringOwner`) is left as it is. It still
  runs once the relays hold the current owner's copy, and is dropped instead if
  the imported owner is the one being closed.
- Blob chunk bytes are not in the file; restored manifests still need their
  original encrypted chunk store.

## Syncing with a relay

### Connecting a relay & sync state

A relay is **optional** — without one the app is purely local-first. Configure one
(or several) via `transports`, at creation or at runtime:

```swift
engine.setTransports([Transport(url: "https://relay.example.com")])
```

Setting transports triggers an immediate sync and starts the background poller.
You can still force a sync (e.g. a "Sync now" button):

```swift
await engine.sync() // push the outbox, then pull + apply remote events
```

The engine also syncs opportunistically after local writes. Watch progress with
`engine.syncState` (`getSyncState()` for a synchronous read):

| `SyncState` | Meaning |
| --- | --- |
| `.initial` | Idle, nothing synced yet. |
| `.syncing` | A push/pull is in flight. |
| `.synced(lastSyncedAt:)` | Up to date. |
| `.notSynced(error:terminal:status:)` | Failed. |

A **terminal** failure (auth/quota/bad request — 400/401/403/410/413) won't fix itself
by retrying the same batch, so the engine backs the poller off (still retrying on
the next explicit `sync()`). A nonterminal `429` uses the same five-minute
backoff; network and 5xx errors retry at the normal cadence.

With multiple relays, every one receives a full copy of the outbox and
`syncState` stays `.synced` while **any** relay works. For the per-relay truth —
which relay is failing, and how full each one is against its per-owner storage
quota — use `getRelayStatuses()` (one `GET /v1/status` probe per relay):

```swift
for s in await engine.getRelayStatuses() {
    print(s.url, s.reachable, "\(s.usedBytes ?? 0)/\(s.quotaBytes ?? 0) bytes")
}
```

Use the same HTTPS relay URL on every platform, whether the relay runs on
Cloudflare or on your own server ([Self-hosting](./self-hosting.md)).

### Syncing through iCloud instead

On Apple platforms the log can live in the user's iCloud, with no relay to run.
Tell the engine how to build that transport, then list it like a relay:

```swift
engine.transportFactory = CloudKitTransport.factory(containerIdentifier: "iCloud.com.example.app")
engine.setTransports([Transport(url: CloudKitTransport.base)])
```

Add a relay URL to the same list to keep Android and web clients in sync. The
[iCloud sync](./icloud.md) page covers the entitlement, the Production schema
you must deploy before shipping, and how a second device gets the recovery
phrase without typing it.

## Differences from the React engine

- **Raw SQL, not Kysely.** `createQuery` takes a SQL string + a `Decodable` row
  type instead of a typed query builder. The reactive cache (table extraction,
  refresh-on-change) works the same way.
- **`LiveQuery` / `ObservableObject`, not hooks.** SwiftUI observes `LiveQuery.rows`
  and `engine.syncState` instead of `useQuery` / `useSyncState`.
- **`ready` never throws.** A boot that refuses the recovery key still
  resolves `ready`; read `engine.refusal` / `getRefusal()` instead of catching
  a `SyncInitError`. It stays resolved after recovery, and the refusal clears.
- **Blobs are kit-level, caller-managed** (as in TypeScript): `Blob.encrypt` /
  `decryptChunk` / `decrypt` and a `BlobStore` (`hasBlob` / `putBlob` /
  `getBlob`): `RelayClient`, or `CloudKitBlobStore` when syncing through
  [iCloud](./icloud.md#blobs-attachments).
  `CloudKitTransport.blobStore(for:identity:containerIdentifier:)` picks the
  one matching a configured transport.
  Storing the manifest, queueing uploads and caching chunks is the app's job.
- **Not ported:** the fluent index builder. The protocol, schema, mutations, queries,
  identity, relay sync, and LWW are all here.
- **Identity interoperates by `sf1_` key and phrase** — Swift uses the same
  SLIP-21 labels as the TS protocol (`"SimplySync"`); see the
  [interop boundary](./native.md#identity-derivation-the-interop-boundary).

---

**Next:** [Native clients](./native.md) (the cross-language map & interop
boundary) · [Sync & the relay](./sync.md) (the wire protocol the engine speaks).
