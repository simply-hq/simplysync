# API reference — Kotlin

The public API of the Kotlin engine, grouped by what you are doing. For how they fit together, with examples, see the [Client API](./guide.kotlin.md) guide.

## Lifecycle

Build the engine, wait for it to open, and shut it down.

| Member | Signature | Notes |
| --- | --- | --- |
| `createSync` | `(SyncEngineDeps) -> (Schema, SyncEngineConfig) -> SyncEngine` | Wire deps once, then build. |
| `engine.ready` | `suspend () -> Unit` | Resolves when DB open + owner loaded. Throws `SyncInitException` (`kind`) while boot refuses the credential; the engine stays open for reads and the recovery calls, and `ready()` returns normally once one succeeds ([When boot refuses](./guide.kotlin.md#when-boot-refuses-the-recovery-key)). |
| `engine.refusal` | `StateFlow<SyncInitException?>` | Why boot refused the credential, or `null`. Cleared by a recovery call. |
| `engine.retryBoot` | `suspend () -> Boolean` | Re-run boot in place after it failed without refusing (a `SecureStorage.getItem` threw: store locked, e.g. Android Direct Boot, or unavailable; or the database did not open). `true` when the engine now has an owner; throws `SyncInitException` if the identity decision refuses; no-op once boot finished, refused, or after `close()`. |

## State

Writes land in the local database and sync on their own; queries read it.

| Member | Signature | Notes |
| --- | --- | --- |
| `engine.insert` | `(String, vararg Pair<String, Any?>) -> MutationResult` | Generates id + system columns. |
| `engine.update` | `(String, vararg Pair<String, Any?>) -> MutationResult` | Requires `id`; updates passed fields. |
| `engine.upsert` | `(String, vararg Pair<String, Any?>) -> MutationResult` | Insert or update by id. |
| `engine.createQuery` | `(String, List<SqliteValue> = [], map: (Row) -> T) -> Query<T>` | Reusable typed query. |
| `engine.loadQuery` | `(Query<T>) -> List<T>` | One-shot read. |
| `engine.getQueryRows` | `(Query<T>) -> List<T>` | Cached snapshot. |
| `engine.liveQuery` | `(Query<T>) -> StateFlow<List<T>>` | Reactive result (`useQuery` analog). |

## Identity

The owner, its recovery key, and moving it between devices.

| Member | Signature | Notes |
| --- | --- | --- |
| `engine.appOwner` | `suspend () -> AppOwner?` | `{ id, recoveryKey, writeKey, mnemonic? }`. `null` while boot is refused. |
| `engine.restoreAppOwner` | `suspend (String, force: Boolean)` or `(String, MnemonicIdentityProfile, force: Boolean)` | Restore from a key/phrase; mnemonic restore can auto-detect or explicitly select a profile. While boot is refused, the phrase of the data's owner keeps every row with no relay check; throws under `externalAppOwner`. |
| `engine.resetAppOwner` | `suspend (force: Boolean)` | New owner, wipes local data. Refuses unless a relay is confirmed to hold a copy (always needs `force` while boot is refused; throws under `externalAppOwner` then). |
| `engine.rekeyAppOwner` | `suspend (recoveryKey: String? = null, closeOldOwner: Boolean = true) -> RekeyResult` | New owner, KEEPS local data and re-seeds every relay, then closes the old owner. After a refused boot: new owner, rows kept, nothing closed; `previousOwnerId` is `String?`. |
| `engine.exportDatabase` | `suspend (passphrase: String? = null) -> String` | Encrypted snapshot file (JSON text): app rows + portable metadata, read in one SQLite transaction. Keyed by the recovery key unless a passphrase is given. Interoperates with TypeScript. Throws the `SyncInitException` while boot is refused. |
| `engine.importDatabase` | `suspend (file: String, recoveryKey: String? = null, passphrase: String? = null)` | Restore a backup: adopts its identity and REPLACES local data. Validates everything first; a refusal changes nothing. Works while boot is refused (pass the secret). |
| `SyncInitException` | `EngineException` with `kind: InitErrorKind` | `INVALID_STORED_CREDENTIAL`, `MISSING_STORED_CREDENTIAL`, `CREDENTIAL_OWNER_MISMATCH`, `INVALID_EXTERNAL_CREDENTIAL`; `kind.value` is the cross-engine string (`invalidStoredCredential`, …). |

## Sync

Relays, sync status, and diagnostics.

| Member | Signature | Notes |
| --- | --- | --- |
| `engine.setTransports` | `(List<Transport>)` | Set relays; triggers sync + polling. |
| `engine.sync` | `suspend ()` | Push outbox, pull + apply. |
| `engine.syncState` | `StateFlow<SyncState>` | Reactive status. |
| `engine.getRelayStatuses` | `suspend () -> List<RelayStatus>` | Per-relay health + storage usage (live `GET /v1/status` probe per relay). |
