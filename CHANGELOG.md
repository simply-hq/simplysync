# Changelog

All notable changes to SimplySync are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).
Entries marked
**Behaviour change** alter what existing adopters (app developers or relay
operators) observe without any code change on their side.

## Unreleased

- **Behaviour change:** Swift, iCloud: when the owner's zone was deleted (a
  "Delete iCloud copy" button, or iCloud Settings), a device that had synced
  through it uploads every current row again. Before, only new edits went up
  while the engine reported "synced". Stop syncing through iCloud before
  calling `deleteEverything()`; see `docs/local-first/icloud.md`.
- **Behaviour change:** Swift, iCloud: a row above CloudKit's 1 MB record limit
  no longer stops sync. The engine passes over it, syncs everything else, and
  reports `itemTooLarge` until the row fits. Before, the event stayed first in
  the queue for good and blocked downloads too. A batch CloudKit finds too
  large is sent again in halves. App-supplied transports can name such events
  in the new `PushResult.tooLarge`.
- Swift engine: a relay or iCloud copy found to be wiped is uploaded again in
  the same `sync()` call, not at the next poll.

## 0.1.0 — 2026-12-06

- HTTP clients on TypeScript, Swift and Kotlin split large outboxes at the
  relay's event and serialized request limits. Read-only recovery pulls remote
  rows while retaining queued local edits. Rate-limit diagnostics include the
  reset time when the relay supplies it.
- **Behaviour change:** retiring a previous recovery phrase requires a relay
  that explicitly confirms retirement or absence. Upgrade self-hosted relays
  before closing an old owner. Apps with stored attachments must migrate the
  chunks and acknowledge that migration.
- The browser adapter saves encrypted SQLite snapshots in atomic chunks and
  reads existing single-value snapshots. The web starter shows save failures
  and offers retry and encrypted export. The docs demo includes an in-tab
  relay for trying two devices.

### Added

- Swift engine: `exportDatabase(passphrase:)` and `importDatabase(_:recoveryKey:passphrase:)`,
  reading and writing the TypeScript `simplysync-db-snapshot` file in both
  keyings, with the TypeScript validation, write order and rollback. Under
  `externalAppOwner` only a backup of that owner imports. The kit gains
  `SnapshotCrypto` and `EncryptedEnvelopeV1`. Fixtures prove the format both
  ways (`SnapshotTests.swift`, `swift-snapshot-interop.test.ts`).
- Swift kit: encrypted blob primitives (`Blob.encrypt`, `Blob.decryptChunk`,
  `Blob.decrypt`) and `RelayClient.putBlob` / `hasBlob` / `getBlob`, byte
  compatible with the TypeScript `encryptBlob` format. Kit-level and
  caller-managed, as in TypeScript. (#9)
- Swift kit: blob chunks can sync through iCloud. A `BlobStore` protocol
  (`hasBlob` / `putBlob` / `getBlob` by chunk hash) with two stores:
  `RelayClient`, unchanged, and `CloudKitBlobStore`, which parks each chunk as
  a `SyncBlob` record (record name `blob-<hash>`, one `chunk` asset) in the
  owner's existing iCloud zone, so "Delete iCloud copy" removes chunks too.
  `CloudKitTransport.blobStore(for:identity:containerIdentifier:)` returns the
  store for a configured transport base. Apps on iCloud must deploy the
  `SyncBlob` record type to Production; see `docs/local-first/icloud.md`.
  Swift only: relay blob storage and the TypeScript and Kotlin kits are
  unchanged.
- Kotlin kit: the same encrypted blob primitives (`Blob.encrypt`,
  `Blob.decryptChunk`, `Blob.decrypt`) and `RelayClient.putBlob` / `hasBlob` /
  `getBlob`, byte compatible with TypeScript and Swift.
- Kotlin engine: `rekeyAppOwner()` and `closePreviousAppOwner()`, with the
  TypeScript semantics, crash table and refusals. A new phrase is derived with
  the current owner's mnemonic profile, and moving a legacy Evolu-profile owner
  to an `sf1_` key while closing is refused. `RelayTransport` gains
  `closeOwner()` (a default that fails, so existing implementations compile).
  The backfill that seeds a new, wiped or re-keyed relay now also carries
  opaque deferred events.
- Kotlin engine: `exportDatabase(passphrase)` and `importDatabase(file,
  recoveryKey, passphrase)`, with the TypeScript file format and semantics:
  one read transaction, portable metadata only, full validation before any
  write, credential-first write order with write-back on failure. Files move
  between Kotlin and TypeScript in both directions and both keyings, proven by
  checked-in vectors each way. A legacy Evolu-profile owner's file restores
  only on Kotlin; other engines refuse it.
- `createIdFromString(input)` derives a stable row id from a string (SHA-256,
  first 16 bytes, base64url, the same shape as `createId`), so two devices
  doing the same follow-up work write one row instead of two. It is async.
  `uuidToId` / `idToUuid` round-trip external UUID keys. TypeScript engine
  only. (#14)
- `useQueries([q1, q2])` in `@simplysync/react` subscribes to several queries
  in one hook. It returns rows in order and keeps the array's identity until a
  row set changes. (#14)
- Multi-relay forwarding (TypeScript engine): with more than one relay
  configured, events from other devices pulled from one relay are queued, as
  sealed envelopes, for the relays they were not pulled from. Before this, each
  relay held only what devices pushed to it directly. (#15)
- Relay epoch: both reference relays mint a random id once per database and
  return it as `epoch` on every pull page. All three engines store it per
  relay and treat a change under the same URL as a wiped relay (forget its
  state and re-seed it). Older relays omit the field and older clients ignore
  it. The Cloudflare relay needs D1 migration `0004_epoch.sql`. (#15)
- Long-polling: the Go relay can hold an empty pull open (`?wait=N`, capped by
  `MAX_PULL_WAIT_SECONDS`, default 25, `0` disables it) until a push lands for
  that owner, and advertises the cap in an `x-simplysync-max-wait` response
  header. The TypeScript engine's periodic pass long-polls the first configured
  relay for up to 20 s when the header is present; local writes and `sync()`
  interrupt the wait. Opt out with `longPoll: false`. Relays without the header
  (Cloudflare, older Go builds) and the Swift and Kotlin engines keep polling
  on `syncIntervalMs`. The wire change is additive. (#17)
- Docs: a Common pitfalls page, an API reference page with React, Swift and
  Kotlin tabs, identity UX in the Client API examples, and a per-engine
  feature-support table in the README and the native client guide. (#5, #7)
- `rekeyAppOwner()` moves a device's data to a new recovery phrase, the
  response to a leaked one. It keeps every row and tombstone, re-seeds each
  configured relay under the new owner, then closes the old owner on the
  relays that hold the new copy. A relay that is unreachable is reported
  `pending`, and `closePreviousAppOwner()` (also run at boot when sync is
  automatic) retries the close. Blobs are not migrated. TypeScript engine;
  Swift and Kotlin followed. (#20)
- Swift engine: `rekeyAppOwner(recoveryKey:closeOldOwner:)` and
  `closePreviousAppOwner()`, with the TypeScript semantics, crash order and
  `<name>:retiringOwner` slot; boot retries a pending close whenever
  transports are configured. Refusals throw `EngineError.rekeyRefused`.
  `RelayClient.closeOwner()` calls `POST /v1/owner/close`.

### Changed

- **Behaviour change (TypeScript engine) — handle this before upgrading:**
  boot no longer mints a new owner over a recovery credential it cannot
  trust. `engine.ready` now rejects with a `SyncInitError` (exported from
  `@simplysync/engine`), and `getError()` / `useSyncError()` returns
  `{ type: "InitError", kind }`, when:
  - `invalidStoredCredential`: the stored credential does not parse
    (previously: a new owner was minted and the stored value overwritten);
  - `missingStoredCredential`: no stored credential, but the database already
    holds an owner's rows (previously: a new owner adopted them);
  - `credentialOwnerMismatch`: a valid stored or `externalAppOwner`
    credential names a different owner than the database's rows;
  - `invalidExternalCredential`: `externalAppOwner` does not parse
    (previously: fell through to the stored credential).

  Nothing is written to secure storage and no relay is contacted. Catch the
  error and offer `restoreAppOwner(phrase)` (the data's own phrase keeps every
  row, no relay check) or `rekeyAppOwner()` (a new key that keeps the data);
  `resetAppOwner({ force: true })` and `importDatabase` also work. Local reads
  keep working while refused; writes, export, purge and sync refuse. See
  [Client API → When boot refuses the recovery key](docs/local-first/guide.md#when-boot-refuses-the-recovery-key)
  and the normative rules in
  [Identity at boot](docs/local-first/sync.md#identity-at-boot). Healthy
  installs see no change beyond a new device-local `_sync_meta` key,
  `owner:id`, written on the first boot after upgrading (plus
  `owner:replacing` / `owner:rekeying` during an owner switch); none of them
  travel in snapshots. Related changes: a restore, reset or import
  interrupted after its credential write now boots into an emptied database
  instead of the new owner over the previous rows; under `externalAppOwner`,
  `importDatabase` accepts only a backup of the supplied owner; `restoreAppOwner`
  and `resetAppOwner` wait for boot to finish; `RekeyResult.previousOwnerId`
  is `string | null`. Swift and Kotlin followed (next entries).
- **Behaviour change (Swift engine) — handle this before upgrading:** boot
  follows the same [Identity at boot](docs/local-first/sync.md#identity-at-boot)
  rules. Where it used to mint a new owner over an unreadable stored
  credential, adopt a database's rows under whatever valid credential it
  found, or mint over an invalid `externalAppOwner`, it now refuses: nothing
  is written to the Keychain and no relay is contacted. `ready` still
  resolves (it cannot throw); check `engine.refusal` (`@Published`) or
  `engine.getRefusal()` after it. The refusal is one of four new `EngineError`
  cases, `.invalidStoredCredential`, `.missingStoredCredential`,
  `.credentialOwnerMismatch` and `.invalidExternalCredential`, whose `kind`
  is the cross-engine name; `lastError` carries the same message. Offer
  `restoreAppOwner(phrase)` (the data's own phrase keeps every row, no relay
  check) or `rekeyAppOwner()` (a new key that keeps the data);
  `resetAppOwner(force: true)` and `importDatabase` also work. Local reads
  keep working while refused; writes return `.failure`, `exportDatabase`
  throws the refusal, `purgeDeleted` returns `0`, and `sync()` and polling
  contact no relay. See
  [Client API (Swift) → When boot refuses the recovery key](docs/local-first/guide.swift.md#when-boot-refuses-the-recovery-key);
  the TodoList SwiftUI demo shows the recovery screen. Also:
  - Healthy installs gain the device-local `_sync_meta` key `owner:id` on the
    first boot after upgrading (plus `owner:replacing` / `owner:rekeying`
    during an owner switch); none of them travel in snapshots. A credential
    stored in a non-canonical spelling is rewritten canonically after boot
    adopts it.
  - A restore, reset or import interrupted after its credential write now
    boots into an emptied database instead of the new owner over the
    previous rows.
  - Every credential write is read back. Restore and reset throw the new
    `EngineError.credentialNotSaved` when it does not stick (they used to
    wipe and continue), a re-key throws `.rekeyRefused` and keeps the current
    owner, and a first-run boot fails instead of running an owner it could
    not save.
  - A Keychain that can't be read (locked between a reboot and the first
    unlock, when iOS still launches apps in the background) is neither a
    missing key nor a first run: boot fails with the new
    `EngineError.secureStorageUnavailable` (no `kind`, nothing written,
    published as `bootFailure` / `getBootFailure()`), and the new
    `retryBoot()` runs boot again in place once the device is unlocked.
    `SecureStorage` gains `canReadItem(_:)` with a default of `true`, so
    custom stores keep compiling; `KeychainStorage` answers `false` for any
    status but found / not found. Restore, reset, re-key and import throw the
    same error, before writing anything, while the store is unreadable.
  - `restoreAppOwner` and `resetAppOwner` wait for boot to finish.
  - Relay history now includes `epoch:` keys, as in TypeScript (tombstone
    purge stays refused on a database that has only those).
  - Source-breaking: `RekeyResult.previousOwnerId` is `String?`; the new
    `EngineError` cases (also `.ownerSuppliedByApp`, thrown by restore and
    reset while refused under `externalAppOwner`) break an exhaustive
    `switch` over `EngineError` without a `default`.
- **Behaviour change (Kotlin engine) — handle this before upgrading:** boot
  applies the same [Identity at boot](docs/local-first/sync.md#identity-at-boot)
  rules. It no longer mints a new owner over a stored credential that does not
  parse, over a missing credential when the database already holds an owner's
  rows or relay history (Android Auto Backup restoring the database but not
  the Keystore is the common case), or keeps rows under a credential of
  another owner. `ready()` now throws `SyncInitException` (an
  `EngineException` with `kind: InitErrorKind`; `kind.value` is
  `invalidStoredCredential`, `missingStoredCredential`,
  `credentialOwnerMismatch` or `invalidExternalCredential`), and the new
  `engine.refusal` flow holds it. Nothing is written to secure storage
  (including the profile marker) and no relay is contacted; local reads keep
  working, writes return `MutationResult.Failure`, `exportDatabase` throws,
  purge and sync do nothing. Offer `restoreAppOwner(phrase)` (the data's own
  phrase keeps every row, no relay check) or `rekeyAppOwner()` (a new key that
  keeps the data); `resetAppOwner(force = true)` and `importDatabase` also
  work. Each finishes the skipped boot in place, clears `refusal`, and
  `ready()` then returns normally. See
  [Client API (Kotlin) → When boot refuses the recovery key](docs/local-first/guide.kotlin.md#when-boot-refuses-the-recovery-key).
  Healthy installs, including legacy `EVOLU_LEGACY_V1` ones, keep booting:
  the first boot writes the device-local `owner:id`, and a phrase is checked
  under both mnemonic profiles, so a lost or stale profile marker is repaired
  rather than refused. Source-incompatible: `RekeyResult.previousOwnerId` is
  `String?`. Related changes: a restore, reset or import interrupted after its
  credential write boots into an emptied database instead of the new owner
  over the previous rows; `restoreAppOwner` and `resetAppOwner` wait for boot;
  `EngineException` is now `open`. A `SecureStorage.getItem` that throws stays
  a plain boot failure (no `kind`, nothing written, `ready()` returns with no
  owner); adapters must throw, not return `null`, when the store is locked
  (Android Direct Boot) or unavailable, and the new `engine.retryBoot()` re-runs
  boot in place once it is usable.
- **Behaviour change:** every engine boot mints a fresh random device id
  instead of reusing one from secure storage. A persisted id was copied by
  device backups and phone migrations, so two clones could mint the same HLC
  (and therefore the same `eventId`), and relays silently deduplicated one of
  the edits. The persisted clock high-water mark still orders a new boot's
  stamps after the previous one's. The legacy `<name>:deviceId` item is left
  in place so a downgrade still works. The wire format is unchanged.
  TypeScript, Swift and Kotlin. (#6)
- **Behaviour change (relay operators):** both reference relays never mint a
  `seq` below the push time in milliseconds. On an existing relay the counter
  jumps to the current Unix-ms value on the first push after upgrading. The
  cursor is still a plain integer, so no client change is needed. A relay
  rebuilt from nothing or restored from an older backup now issues seqs above
  every cursor its earlier incarnation handed out, so devices holding those
  cursors no longer stall while reporting "synced". (#11)
- **Behaviour change (web):** `createIndexedDbSnapshotStore` in
  `@simplysync/browser` encrypts the sql.js snapshot at rest by default
  (AES-256-GCM under the same non-extractable key the browser secure storage
  uses). An existing plaintext snapshot still loads and is rewritten encrypted
  on the next save. Builds from before this change cannot read an encrypted
  snapshot, so plan downgrades accordingly. Pass `encrypt: false` to keep plaintext. (#13)
- **Behaviour change (TypeScript engine):** a remote row that carries columns
  this build does not know is still applied, and the payload is now retained
  and replayed after an upgrade that declares those columns, filling only
  columns that are still NULL locally. Before, those values were lost on this
  device. The Swift and Kotlin engines still drop unknown columns. Nothing
  changes on the wire. (#16)
- Wipe detection (a pull 404 after an advanced cursor, or an epoch change) now
  queues the re-seed in the same `sync()` call. (#15)
- Kotlin `Base64Url` no longer depends on `java.util.Base64`, so the module
  supports Android 7. The Kotlin `RelayTransport` interface is public, so
  app-owned ports can mirror the transport boundary. (#8)
- Docs: the default poll interval is documented correctly as 60 s (the docs
  said 5 s), and applying NULL to a non-null column is documented as
  deliberately skipped, with its effect on convergence. (#12)

### Fixed

- Swift engine: an `externalAppOwner` credential that does not parse no longer
  falls through to the mint path, which overwrote a valid credential in the
  Keychain and adopted a new owner over the local rows. Boot refuses it with
  `EngineError.invalidExternalCredential` and writes nothing.
- Kotlin engine: an invalid `externalAppOwner` credential no longer falls
  through to the stored credential and mints a new owner over it,
  overwriting that credential in secure storage.
- A `rekeyAppOwner()` whose new-credential write fails no longer loses unsent
  edits. The old owner stays current, as before, but a push already in flight
  when the delivery state was reset could still record itself on the reset
  outbox. That record made the backfill treat the relay as seeded, so edits the
  reset had dropped from the outbox never reached it, while sync reported
  `Synced`. TypeScript and Kotlin engines. Swift is not affected: it now reads
  the write back, and on a failure bumps its owner generation, which drops
  such a record.
- Tombstone purge (`purgeDeleted`, and `purgeRows` in TypeScript) stays
  refused after `rekeyAppOwner()` in a database that has synced. The re-key
  cleared every per-relay key the guard reads, so with no relay configured
  (or before the next sync) a purge could hard-delete tombstones the owner's
  other devices still needed, and a device joining the new owner with its rows
  would resurrect them. The reset now leaves a durable `relay:history` meta key,
  as does the TypeScript wiped-relay reset; a full local wipe (restore) still
  clears it. A database that never synced still purges. TypeScript, Swift and
  Kotlin.
- Swift: restoring an owner a re-key has closed throws
  `EngineError.ownerClosed` (the relay answered `410`) instead of
  `EngineError.noBackup`. **Behaviour change** for apps that switch
  exhaustively over `EngineError`: it gains `ownerClosed` and `rekeyRefused`.
- Kotlin engine: restoring a phrase whose owner a relay closed reported "No
  backup found". It now throws `EngineException` with `status` 410 and says
  the phrase was retired, as TypeScript does. Sync already reported a closed
  owner as a terminal `badRequest` with status 410.
- A sync pass now always terminates. Each pass pulls at most 1,000 pages per
  relay and refuses a page whose cursor the pass already moved past, reporting
  a non-terminal `serverError`; the next pass resumes from the stored cursor.
  Before this, a relay that cycled or kept minting cursors made `sync()` drain
  forever. TypeScript, Swift and Kotlin. (#19)
- Kotlin engine: boot could start before the constructor finished, fail on an
  unassigned property and never begin the first sync, leaving the engine in
  its initial state. Boot now starts after construction completes. (#18)
- Snapshot export reads rows and delivery metadata in one transaction, so a
  backup describes a single committed state. (#8)

### Removed

- Cloudflare relay: the undocumented `WRITE_LIMIT_SCOPE` variable. It was
  parsed but never applied; the write budget has always been per owner.

## 2026-10-21

### Added

- `POST /v1/owner/close` on both relays retires a leaked owner. It deletes
  every event and blob the owner holds and marks the owner closed. Later
  requests with the valid token get `410`, a push cannot recreate the owner,
  and a wrong token still gets `401`. It is idempotent. The Cloudflare relay
  needs D1 migration `0003_owner_closed.sql`. Restoring a closed owner in the
  TypeScript engine reports that the phrase was retired. (#1)
- `engine.close()` (TypeScript) stops the poller, focus/online listeners and
  further sync passes. Local reads and writes keep working. (Kotlin has had a
  `close()` since 2026-08-05; Swift has none.) (#1)
- `requestTimeoutMs` (TypeScript, default 60000): a deadline on every relay
  request, including the response body. (#1)
- `TEST_RECOVERY_KEY` and `TEST_MNEMONIC` exports in `@simplysync/protocol`:
  public, fixed credentials for test fixtures only. (#1)
- Swift: sync through iCloud with `CloudKitTransport` (one zone per owner in
  the private database, one record per envelope, the zone change token as the
  cursor), with `accountAvailable(...)` and `deleteEverything()`. The engine
  gained a public `SyncTransport` protocol and `SyncEngine.transportFactory`
  (returning nil falls back to the HTTP relay client, so iCloud and relays can
  run side by side). See `docs/local-first/icloud.md`.
- Swift `BIP39.fromEntropy` and `BIP39.createMnemonic`. Swift previously could
  only decode phrases. (#1)
- Docs: a Schema evolution page, syntax highlighting, SVG diagrams, an
  on-this-page rail, and a Go relay self-hosting guide (Docker, static binary,
  `TRUST_PROXY_HEADERS`, Litestream backups). (#1, #2, #4)

### Changed

- **Behaviour change:** every engine now mints a **12-word** BIP39 recovery
  phrase (128 bits) for new owners. Before, the TypeScript engine minted 24
  words, while the Swift engine, the Kotlin engine and `@simplysync/browser`
  minted `sf1_` keys. Restore still accepts 12-, 15-, 18-, 21- and 24-word
  phrases and `sf1_` keys on every engine, and derivation is unchanged, so
  existing owners are unaffected. `createRecoveryKey()` (`sf1_`) remains, not
  deprecated, as the machine format for fixtures, CLI flags, env vars and
  CI. (#1)
- **Behaviour change (TypeScript engine):** a relay request still running
  after 60 s now fails the pass with kind `"timeout"` and is retried on the
  next sync. Before, a stalled connection could stop sync indefinitely. Raise
  `requestTimeoutMs` for slow links that push large events. (#1)
- **Behaviour change (TypeScript engine):** an exception thrown by an app
  subscriber no longer fails a committed write or aborts a sync pass; it is
  logged. (#1)
- Swift: `getRelayStatuses()` no longer probes `/v1/status` for an
  app-supplied transport; its status comes from the last sync pass.

### Removed

- Docs: the legacy-data import section (the API was removed on 2026-09-10). (#1)

### Security

- Owners whose recovery credential has leaked can now be closed on the relay
  (see `POST /v1/owner/close` above). This is the last step of moving to a new
  phrase; it cannot un-leak data already pulled. (#1)

## 2026-09-10

### Added

- Recovery from relay data loss (all three engines): a pull 404 for an owner
  the device has already pulled from, or a status `headSeq` below its cursor
  with an empty log, is treated as a wiped relay. The engine forgets that
  relay's sync state and re-uploads its current rows.
- `autoSync: false` (TypeScript) for one observable pass at a time.
- `maxEventBytes` (TypeScript, default 256 KiB, matching the relays' default
  `MAX_EVENT_BYTES`) rejects an oversized write at write time. Before, the
  event entered the outbox, the relay rejected it on every push, and it
  blocked every later write.
- Go relay: `MAX_PULL_BYTES` (default 8 MiB per pull page), an opt-in global
  storage ceiling `MAX_TOTAL_BYTES` (default off; `507` when full), and a
  per-IP owner-creation limit `RATE_LIMIT_CREATE` (default 5 per minute,
  matching Cloudflare's `CREATE_LIMITER`). The Cloudflare relay also gained
  byte-bounded pull pages and the `507` storage-full response.
- The relay HTTP conformance suite runs against both relays. The Cloudflare
  run uses `wrangler dev --local` and is skipped, with a notice, when wrangler
  is missing (`RELAY_REQUIRE_CLOUDFLARE=1` makes that a failure).
- `CONTEXT.md` domain glossary.

### Changed

- **Behaviour change:** `resetAppOwner()` refuses unless a relay is verified
  to hold the current owner's data, and names the failed condition (unpushed
  changes, no relay reachable, no relay holding data, no relay configured).
  Pass `force: true` after the user confirms. TypeScript, Swift and Kotlin.
- **Behaviour change (Go relay operators):** `CF-Connecting-IP` and
  `X-Forwarded-For` are no longer trusted by default. Set
  `TRUST_PROXY_HEADERS=1` behind Cloudflare or a reverse proxy that overwrites
  those headers; otherwise every client behind the proxy shares one per-IP
  rate-limit and owner-creation budget.
- **Behaviour change (TypeScript engine):** event admission has one rule for
  all paths: retain and retry. Only an event that cannot be ordered (a
  malformed stamp, or an id that disagrees with its own HLC) is discarded.
  Before, an event the clock refused was dropped on the pull path. This
  matches what the Swift and Kotlin engines already did.
- **Behaviour change:** `canonicalJson` throws on non-plain objects (`Date`,
  `Map`, `Set`, class instances) and on `NaN`/`Infinity` instead of silently
  sealing `{}` or `null`. Base64url decoding is strict. Kotlin and Swift widen
  mnemonic whitespace normalization to JavaScript's whitespace set and escape
  unpaired surrogates. The wire format is unchanged (the conformance corpus is
  byte-identical).
- **Behaviour change (TypeScript engine):** a caller-supplied `updatedAt` must
  be newer than the row's current version, must not collide with an event
  already queued for sync, and must be unique within a batch; otherwise the
  write is refused.
- Relay URLs are normalized for trailing slashes in the TypeScript engine, as
  the native ports already did.
- `@simplysync/protocol`: `sealPayload` is renamed
  `unsafeSealPayloadWithNonce` (fixed-nonce test and vector code only; use
  `encryptPayload`).
- The bindings (`react`, `react-native`, `browser`, `node`) declare
  `@simplysync/engine` as a peer dependency.
- Go relay: request metrics are collected only when the admin dashboard is
  enabled.

### Removed

Removed because no consumer used them:

- Engine: browser multi-tab coordination (`TabSync`, the `tabSync`
  dependency, `createTabCoordinator`). **Behaviour change:** the sql.js driver
  requires an exclusive Web Locks writer lock, and a second tab (or a browser
  without the Web Locks API) gets "Cannot open SimplySync database". The
  `"best-effort"` `writerLock` mode is removed (`"required"` and `"disabled"`
  remain).
- Engine: `importLegacy()`, `useOwner()`, `Transport.type`, the
  `encryptionKey` and `tombstoneRetentionMs` config fields, the `Brand` /
  `Branded` types, and `createIdFromString` (re-added in [Unreleased]). The
  fluent index builder is replaced by a plain `indexes: IndexSpec[]`.
- `@simplysync/react`: `useRelayStatuses` and `createUseSync` (use `useSync`).
- `@simplysync/browser`: `requestPersistentStorage`, and the deprecated
  `loadOrCreateMnemonic` / `setMnemonic` / `rotateMnemonic` (use the
  `*RecoveryKey` methods).
- `@simplysync/node`: `createKeyValueSecureStorage` and `EncryptedStringStore`.
- `@simplysync/react-native`: the `installSimplySyncReactNative` export
  (import `@simplysync/react-native/install` for its side effect) and the
  exported `createExpoSqlCipherKeyProvider`. **Behaviour change:** its
  `keyPrefix` and `keyBytes` options are gone, so the SQLCipher key is always
  stored under `simplysync.sqlcipher.`; an app that passed a custom
  `keyPrefix` will look its key up under the default prefix.
- `@simplysync/protocol`: the `normalizeRecoveryKey` and `sha256Base64Url`
  exports.
- Go relay: mDNS LAN advertisement (`MDNS_ENABLE`) and the capacity-planning
  half of the admin dashboard.
- Swift: an unused `HLCClock` type.

### Fixed

- Cloudflare relay: an event with an empty `streamId` was stored as `''`, so
  every such event counted as one stream and the six-hourly compaction kept
  only the newest of them, destroying the owner's log. Both relays now treat
  null, empty and missing `streamId` the same and reject a present, malformed
  one.
- Relay parity: an oversized blob PUT from an unknown owner no longer creates
  an owner row (Go); a blob write can no longer orphan an uncharged object
  (Cloudflare); a duplicate re-push at quota no longer returns `413` (Go).
- Engine: a pull page fetched before an owner switch is dropped instead of
  being applied to the new owner's database. Per-relay push/backfill keys are
  excluded from snapshot export and import, so a restored device re-uploads
  instead of leaving unpushed edits behind. Backfill skips rows whose
  `updatedAt` is not a canonical HLC. A malformed pull page is classified as
  `serverError` before any write. The Kotlin sync loop no longer stalls on an
  escaped exception, and the Swift and Kotlin engines keep (rather than drop)
  a remote row that fails projection.
- Engine: decrypt failures are reported on all engines; the HLC high-water
  mark is seeded before deferred replay; the query cache handles re-subscribe
  after eviction, is size-bounded, and refreshes queries whose table
  dependencies cannot be detected.
- Browser sql.js driver: a continuous write stream can no longer delay
  persistence indefinitely, and pending writes are flushed when the page is
  hidden.
- Relays: request bodies without a `Content-Length` are capped while
  streaming.

### Security

- Constant-time auth comparison on both relays. The PBKDF2 iteration count
  read from a backup file is capped at 10,000,000, so a tampered file cannot
  hang a restore. `SECURITY.md` states that there has been no third-party
  audit, and documents the nonce limits.

## 2026-08-05

### Added

- Source-owned ("clone-only") distribution: `clone-simplysync.sh` copies only
  the parts a target needs (`react-native`, `web`, `cli`, `node`, `swift`,
  `kotlin`, `relay-go`, `relay-cloudflare`, `core`), and
  `scaffold-simplysync.sh` derives a new app from the TodoList example.
- New packages: `@simplysync/browser` (sql.js + IndexedDB storage and
  encrypted recovery-secret storage), `@simplysync/react-native` (Expo SQLite,
  SecureStore, optional SQLCipher, native crypto) and `@simplysync/node`
  (`node:sqlite` driver for Node CLIs and Raycast).
- The Swift engine ships as a Swift package (`Package.swift`,
  `Sources/SimplySync`) with SwiftUI `LiveQuery` and Keychain/SQLite adapters.
  The Kotlin engine is a source module under `apps/todolist/kotlin` with
  `StateFlow` queries.
- TodoList (`apps/todolist`), one example implemented as a CLI, a web app, an
  Expo app, a SwiftUI app and a Kotlin app, plus a cross-platform e2e harness.
- Engine API: compare-and-set writes (`expectedUpdatedAt`), `restore(table,
  id, expectedUpdatedAt)` to undelete a tombstone, a `schemaVersion` config
  (payloads from a newer schema are held in `_sync_deferred` and replayed after
  upgrade), and `createQuery(fn, { includeDeleted })`. A console warning flags
  queries that read a synced table without an `isDeleted` predicate.
- `AppOwner.recoveryKey` is the main credential field (an `sf1_` key or a
  normalized phrase). Snapshots write `recoveryKey` and keep `mnemonic` for
  phrase-backed backups, so older backups still import.
- Exact per-relay delivery acknowledgements (`_sync_outbox_relay`).
- `docs/local-first/agents.md`, `llms.txt` / `llms-full.txt`, and the
  `docs/simplysync-system/` pipeline matrix.

### Changed

- **Behaviour change:** the default `syncIntervalMs` went from 5000 to
  60000 ms in the TypeScript, Swift and Kotlin engines. Writes, focus and
  explicit `sync()` still trigger passes. (The docs kept saying 5 s until #12.)
- **Behaviour change:** automatic tombstone purging is disabled.
  `purgeDeleted` / `purgeRows` return `{ purged: 0 }` once the database has
  ever synced with a relay, even after its transports are removed. With no
  durable cross-device delete watermark, a long-offline device could otherwise
  bring a purged row back. Tombstones are therefore retained indefinitely on
  synced devices and on the relay.
- **Behaviour change (relays):** both relays require `eventId` to be a
  canonical HLC and reject a malformed one (`400 Invalid eventId`) or one
  stamped more than 5 minutes in the future (`400 Future eventId`).
- Repository layout: `ports/swift` became `Sources/SimplySync` plus
  `apps/todolist/swift`; `ports/kotlin` became `apps/todolist/kotlin`;
  `relays/go` and `relays/cloudflare` became `apps/relay-go` and
  `apps/relay-cloudflare`; `tests/relay-conformance` became
  `apps/relay-conformance`; `examples/cli` became `tools/protocol-demo`. The Go
  relay's systemd unit is now `deploy/sbt-relay.service`.
- `restoreAppOwner` and `importDatabase` accept either credential format.

### Deprecated

- `tombstoneRetentionMs` (no effect; removed on 2026-09-10).
- `importDatabase({ recoveryPhrase })`: use `recoveryKey`.

### Removed

- The AI chat example, the docs-site playground demo, and the Expo finance
  demo. TodoList replaces them.

## 2026-07-16

The public history starts here. This section summarizes private development
from 2026-06-05 onward.

### Added

- The encrypted local-first sync engine and protocol (`@simplysync/protocol`,
  `@simplysync/engine`, `@simplysync/react`): AES-GCM envelopes with the
  header as associated data, identity derived from a recovery credential
  (`sf1_` key or BIP39 phrase), HLC-ordered row-level last-writer-wins, an
  outbox, pull cursors, multi-relay support, and blob primitives.
- Engine features: batch writes, `deleteMany`, soft deletes, order, counter,
  search, JSON and presence helpers, migrations, per-relay sync status
  (`getRelayStatuses`), and sync diagnostics.
- Encrypted database export/import (TypeScript), keyed to the recovery phrase
  by default, with an optional separate passphrase.
- Native Swift and Kotlin engines that interoperate with the TypeScript engine
  on the wire, pinned by cross-language crypto conformance vectors.
- Relays: a Go/SQLite relay (canonical) and a Cloudflare Workers + D1/R2
  relay, both checked by a black-box HTTP conformance suite, with compressed
  pull responses and stream compaction (`POST /v1/streams/compact`).
- Relay limits (Go env vars and Cloudflare vars/bindings, defaults): 256 KiB
  per event, 1 GiB per owner (events + blobs), 1000 events per push, 5000 per
  pull (1000 default page), 8 MiB per blob chunk, at most 100,000 owners
  (`MAX_OWNERS`), and per-IP API and per-owner write rate limits (120 and 60
  requests per 10 s). Oversized request bodies are rejected from
  `Content-Length` before buffering. The Go relay has read and idle timeouts.
- Native-port drift checks (`app-port:check`, `sync:diff`), CI, a self-hosting
  quick start, and `SECURITY.md`.

### Changed

- The TypeScript engine orders HLCs and sorts canonical-JSON keys by UTF-16
  code unit (it used `localeCompare`), matching Swift and Kotlin. Envelope
  header bytes are unchanged; what changed is the last-writer-wins tiebreak
  between two HLCs that share milliseconds and counter and whose device ids
  differ only in letter case.
- The Bun/TypeScript self-hosted relay was removed; the Go relay is the
  canonical self-hosted relay.

### Fixed

- Pre-release engine fixes: remote rows are projected onto the local schema,
  remote clock drift and counter overflow are clamped, writes and outbox
  updates are atomic, pulled pages apply in one transaction, and pull loops
  stop when a relay cursor stalls. Quota accounting is aligned across relays,
  and the Cloudflare relay keeps stream ids during fresh migrations.

### Security

- The relay dashboard output is escaped and its metric labels are bounded.
  The Kotlin recovery identity derivation was aligned with the conformance
  vectors.
