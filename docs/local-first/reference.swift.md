# API reference — Swift

The public API of the Swift `SimplySync` engine, grouped by what you are doing. For how they fit together, with examples, see the [Client API](./guide.swift.md) guide.

## Lifecycle

Build the engine, wait for it to open, and shut it down.

| Member | Signature | Notes |
| --- | --- | --- |
| `createSync` | `(SyncEngineDeps) -> (Schema, SyncEngineConfig) -> SyncEngine` | Wire deps once, then build. |
| `engine.ready` | `await engine.ready` | Resolves once boot settles. Never throws: when boot refuses the recovery key, `refusal` is set ([Identity at boot](./sync.md#identity-at-boot)). |
| `engine.retryBoot` | `() async throws` | Re-run boot after it failed without a refusal (`bootFailure`, e.g. `.secureStorageUnavailable` while the device is locked). Throws if it fails again; no-op when booted. |
| `engine.bootFailure` / `getBootFailure()` | `Error?` | Why boot failed outright (not a refusal). `@Published` + synchronous read; cleared by a successful `retryBoot()`. |
| `SecureStorage.canReadItem` | `(String) -> Bool` | Whether a read of the key can be trusted right now. Default `true`; `KeychainStorage` answers `false` for any status but found / not found (a locked Keychain). |
| `engine.refusal` / `getRefusal()` | `EngineError?` | Why boot refused the credential: `.invalidStoredCredential`, `.missingStoredCredential`, `.credentialOwnerMismatch` or `.invalidExternalCredential` (`kind` is the cross-engine name). `@Published` + synchronous read; cleared by a recovery call. Local reads work meanwhile; writes, export and sync refuse. |

## State

Writes land in the local database and sync on their own; queries read it.

| Member | Signature | Notes |
| --- | --- | --- |
| `engine.insert` | `(String, [String: SyncValue]) -> MutationResult` | Generates id + system columns. |
| `engine.update` | `(String, [String: SyncValue]) -> MutationResult` | Requires `id`; updates passed fields. |
| `engine.upsert` | `(String, [String: SyncValue]) -> MutationResult` | Insert or update by id. |
| `engine.createQuery` | `(String, [SQLiteValue] = [], as: Row.Type) -> Query<Row>` | Reusable typed query. |
| `engine.loadQuery` | `(Query<Row>) -> [Row]` | One-shot read. |
| `engine.getQueryRows` | `(Query<Row>) -> [Row]` | Cached snapshot. |
| `engine.liveQuery` | `(Query<Row>) -> LiveQuery<Row>` | Reactive result (`useQuery` analog). |
| `engine.subscribeQuery` | `(Query<Row>, () -> Void) -> () -> Void` | Low-level reactive primitive. |

## Identity

The owner, its recovery key, and moving it between devices.

| Member | Signature | Notes |
| --- | --- | --- |
| `engine.appOwner` | `await -> AppOwner?` | `{ id, recoveryKey, writeKey, mnemonic? }`. `nil` while boot is refused. |
| `engine.restoreAppOwner` | `(String, force: Bool) async throws` | Restore from a key/phrase. While boot is refused, the phrase of the data's owner keeps every row with no relay check. |
| `engine.resetAppOwner` | `(force: Bool) async throws` | New owner, wipes local data. Refuses unless a relay is confirmed to hold a copy (always needs `force` while boot is refused). |
| `engine.rekeyAppOwner` | `(recoveryKey: String?, closeOldOwner: Bool) async throws -> RekeyResult` | New owner, KEEPS local data; closes the old owner where the new copy landed. `previousOwnerId` is `String?`. While boot is refused: new key, rows kept, nothing closed. |
| `engine.importDatabase` | `(EncryptedEnvelopeV1 \| String, recoveryKey: String?, passphrase: String?) async throws` | Restore a backup, REPLACING local data. Works while boot is refused. |

## Sync

Relays, sync status, and diagnostics.

| Member | Signature | Notes |
| --- | --- | --- |
| `engine.setTransports` | `([Transport]) -> Void` | Set relays; triggers sync + polling. |
| `engine.sync` | `() async` | Push outbox, pull + apply. |
| `engine.syncState` / `getSyncState()` | `SyncState` | Reactive + synchronous status. |
| `engine.getRelayStatuses` | `() async -> [RelayStatus]` | Per-relay health + storage usage (live `GET /v1/status` probe per relay). |
