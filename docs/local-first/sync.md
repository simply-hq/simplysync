# Sync & the relay

This is the networked half of [How it works](./architecture.md): how the engine
turns local writes into encrypted events, ships them through a relay, and applies
what comes back — plus the relay's wire protocol, storage, and threat model.

Everything here is built on one guarantee: **the relay only ever sees ciphertext.**
All encryption and decryption happen in the engine, on the device.

A relay is one **transport**: somewhere the log is parked and read back in
order. Swift apps on Apple platforms can use the user's iCloud as a transport
instead of, or alongside, a relay, with the same envelopes, cursors, and
threat model. See [iCloud sync](./icloud.md).

## The sync loop

`engine.sync()` (and the background poller) first repairs local state, then runs
push and pull for every configured relay. Every stage is idempotent and safe to
repeat:

**Seal.** A normal mutation has already committed its row and a plaintext-pending
outbox intent in one SQLite transaction. Before any network request,
`sealPendingOutbox()` encrypts each intent and fills its `envelope_json`. Push
explicitly ignores unsealed rows, so `payload_json` never crosses the device
boundary. Re-running the seal is harmless; already sealed rows are skipped.

**Push.** For each relay, select up to 1000 sealed outbox events that do not yet
have an exact `(eventId, relay)` acknowledgement, `POST /v1/events`, record the
acknowledgements in one transaction, and drain until no full batch remains.
`pushed_at` means "reached at least one relay"; the engine keeps an event until
every currently configured relay has acknowledged it. A newly added relay gets a
current-row backfill even if the original bounded outbox was already pruned.
Re-pushing is harmless because relays deduplicate `(ownerId, eventId)`.

**Pull & apply.** Read the opaque per-relay cursor from `_sync_meta`
(`cursor:<url>`), `GET /v1/events?after=<cursor>`, then:

- skip envelopes whose `eventId` is already in `_sync_seen`;
- decrypt and authenticate the envelope on-device;
- classify schema version, table, and HLC before interpreting the row;
- defer authenticated future-version, unknown-table, or temporarily future-HLC
  events in `_sync_deferred`;
- apply a supported row only when its HLC is **strictly newer** than the local
  row's `updatedAt`, then record the event in `_sync_seen`;
- with more than one relay configured, queue every other device's event for
  the relays it was *not* pulled from (the sealed envelope goes into the
  outbox as-is, acknowledged for its source). Relays never talk to each other,
  so this is what makes a set of relays converge; a device's own events are
  already queued for every relay. (TypeScript engine; the native ports keep a
  push-cursor outbox and do not forward yet.)

The page's applies/deferred writes and seen markers commit together. Only after
that commit does the engine persist the relay's `nextCursor`, so a crash re-pulls
and safely replays the page. Current relays issue a monotonic server `seq` cursor;
the engine deliberately treats it as opaque. The seen-set is capped at 50k by
retaining the lexicographically greatest event IDs; LWW application remains
idempotent if an event is ever replayed.

**Poll cadence, long-poll & backoff.** The relay is plain HTTP with no server
push, so the engine polls (`syncIntervalMs`, default 60 s) and also syncs on
local writes and on web focus/online. A relay that can hold a pull open says so
on every pull response (`x-simplysync-max-wait`, seconds; the Go relay does,
Cloudflare does not); the periodic pass then asks the first configured relay to
`wait` up to 20 s for new events and the next pass follows at once, so another
device's change lands within a round trip. A local write or an explicit
`sync()` cuts the wait short. Against a relay that advertises nothing, a change
made on another device shows up on the next poll, write, or focus — set a
shorter interval if the app needs faster cross-device updates there.
`longPoll: false` turns the held-open pull off. (Long-polling is TypeScript
engine only; the Swift and Kotlin engines poll every `syncIntervalMs`, also
60 s by default.) After a *terminal* failure (400/401/403/413) it backs the
poller off to 5 minutes so it doesn't hammer a relay that's rejecting the batch —
while still retrying immediately on focus/online/write. A `429` also uses the
five-minute backoff but remains nonterminal; network and 5xx failures retry at
the normal cadence.

Set `autoSync: false` to switch all of that off — no poll timer, and no
opportunistic pass after a write, at boot, when transports are attached, or on
focus/online. `engine.sync()` still runs a full pass, so the host decides exactly when the device talks to a relay. Useful for
a CLI that syncs once and exits, or a diagnostic that wants to report what one
observable pass did.

## Restore on a new device

Restore is just "boot with the user's recovery phrase, then sync from an empty
cursor": derive the identity, pull everything, apply. Because events are
uniquely keyed and deduplicated by `(ownerId, eventId)` and applies are
idempotent under LWW,
the device rebuilds identical state regardless of pull order.

## Identity at boot

> **Status.** Normative for every engine. TypeScript implements it
> (`packages/simplysync-engine`, `test/identity-boot.test.ts`), and so does
> Swift (`Sources/SimplySync`, `IdentityBootTests.swift`) and Kotlin
> (`apps/todolist/kotlin`, `IdentityBootTest.kt`; see the
> [Kotlin notes](#kotlin-notes)). The [porting checklist](#porting-checklist)
> is kept for other ports.

Boot must never let a credential it cannot trust adopt rows that belong to
another owner. A credential that does not parse is not "no credential", and a
missing credential is not "first run" when the database already holds an
owner's rows. Minting in either case silently splits the device from the
owner's other devices: the next pull 404s, the device re-uploads every row
under the new owner, and its state reads Synced.

### The owner marker

The database records which owner's rows it holds, in `_sync_meta`:

| Key | Value | Written |
| --- | --- | --- |
| `owner:id` | `ownerId` of the owner whose rows the database holds | By every boot that adopts a credential; by restore, reset, import and re-key in the same transaction as their row change, where one exists |
| `owner:replacing` | `ownerId` a restore, reset or import is switching to | Before that call writes the credential; removed with the row replacement |
| `owner:rekeying` | `ownerId` a re-key is switching to | Before the re-key writes the credential; removed when `owner:id` moves |

Writing `owner:id` also removes both switch keys, and writing either switch
key removes the other in the same transaction: at most one switch is in
flight, so a key left by an abandoned restore can never make boot empty a
database that a later re-key meant to keep. All three keys are
device-local: an export omits every `owner:`-prefixed key and an import
ignores them, then sets `owner:id` to the backup's owner inside the import
transaction. A snapshot can therefore never make an import refuse. A full
local wipe deletes them with the rest of `_sync_meta`.

A database written before markers existed has no `owner:id`. It gains one on
its first boot with a valid credential. Until then, "the database belongs to
an owner" means it holds at least one row in an app table, or relay history
(any `cursor:`, `push:`, `backfill:` or `epoch:` key, or `relay:history`).

### Decision table

Let *E* be `externalAppOwner`'s credential (`recoveryKey`, else `mnemonic`),
*S* the value read from secure storage under `<name>:mnemonic`, *M*
`owner:id`, *R* `owner:replacing`, *K* `owner:rekeying`. A credential is
valid when `deriveIdentity` accepts it; *C* is the owner it derives. Evaluate
in order; the first matching row applies. "Refuse" means: write nothing to
secure storage, make no relay request, and fail boot with an `InitError`
carrying the `kind`.

Because an absent *S* now means "refuse" (row 5) or "first run" (row 6),
every secure-storage adapter (`expo-secure-store`, Android Keystore-backed
stores, the Keychain, custom ones) must surface a locked or unavailable store
as a failed read (throw, or in Swift report it through
`SecureStorage.canReadItem`), never as an absent value.

| # | Condition | Action |
| --- | --- | --- |
| 1 | `externalAppOwner` is set and *E* is not valid (including empty) | Refuse `invalidExternalCredential`. Never fall through to *S*. |
| 2 | *E* valid, *M* set, *M* ≠ *C* | Refuse `credentialOwnerMismatch`. |
| 3 | *E* valid | Adopt *C*. Set *M* = *C*. |
| 4 | Reading *S* throws | Fail boot with an `InitError` (no `kind`), as before. (Swift: `getItem` cannot throw, so a nil read counts as a failed one when `canReadItem` is false, as for a Keychain locked before the first unlock: `EngineError.secureStorageUnavailable`, published as `bootFailure`, and `retryBoot()` runs boot again in place.) |
| 5 | *S* absent or empty, and the database belongs to an owner (*M* set, or the legacy evidence above) | Refuse `missingStoredCredential`. |
| 6 | *S* absent or empty | First run: mint a phrase, write it to secure storage, **then** set *M*. |
| 7 | *S* present but not valid | Refuse `invalidStoredCredential`. |
| 8 | *S* valid, *M* = *C* | Adopt *C*. |
| 9 | *S* valid, *M* ≠ *C* (or *M* unset), *R* = *C* | An interrupted restore, reset or import: replace the database with an empty one, set *M* = *C*, adopt *C*. |
| 10 | *S* valid, *M* ≠ *C* (or *M* unset), *K* = *C* | An interrupted re-key: repeat the re-key's owner sync reset (rows kept), set *M* = *C*, adopt *C*. |
| 11 | *S* valid, *M* set, *M* ≠ *C* | Refuse `credentialOwnerMismatch`. |
| 12 | *S* valid, *M* unset | Upgrade: adopt *C*, set *M* = *C*. |

After adopting from *S* (rows 8–12), set *M* = *C* (removing *R*, *K*) and,
only then, rewrite *S* in its canonical spelling if it differs. A refusal
leaves *S* byte-for-byte as it was, including a canonical-spelling rewrite.
The refusal message names the condition and the way out, never the credential.

Swift's `SecureStorage` reports no failures, so the Swift engine reads every
credential write back: a first-run write that does not stick fails boot
without setting *M*, and a switch whose write does not stick removes its switch
key and throws, keeping the current owner (a re-key's reset has run by then,
so its relays are re-seeded, deduplicated, as after a stop before its
credential write).

### While boot is refused

`engine.ready` rejects with a `SyncInitError` (`type: "InitError"`, `kind` as
above); `getError()` holds `{ type: "InitError", kind, message }`. Swift's
`ready` cannot reject: it resolves, and the refusal is `SyncEngine.refusal`
(`@Published`) / `getRefusal()`, one `EngineError` case per `kind`, with the
message in `lastError`; a recovery call clears both. The engine stays open for
a recovery screen:

| Surface | Behaviour |
| --- | --- |
| Queries (`createQuery`, `getQueryRows`, `subscribeQuery`, `loadQuery`) | Read local rows. `loadQuery` resolves. |
| `appOwner` | Resolves `null`. |
| Writes (`insert`, `update`, `upsert`, `delete`, `restore`, `batch`, `deleteMany`, including `local` writes) | Return `{ ok: false }` with the refusal message. Nothing is written. |
| `purgeDeleted`, `purgeRows` | Return `{ purged: 0 }`. |
| `sync()`, `setTransports`, polling | No relay request. |
| `getRelayStatuses()` | One entry per relay, `reachable: false`, no request. |
| `exportDatabase()` | Rejects with the `SyncInitError`: a snapshot carries a credential and there is none. |
| `closePreviousAppOwner()` | Returns `[]`. |
| Deferred-event replay | Not run until recovery. |

Recovery calls (each finishes the skipped boot work in place — replay,
first sync, polling — and clears the error; `ready` stays rejected):

| Call | Under a stored credential | Under `externalAppOwner` |
| --- | --- | --- |
| `restoreAppOwner(phrase)` | Phrase of *M*: write *S*, keep every row, no relay check, no wipe; then `reloadApp`. Any other phrase: the ordinary restore (relay check unless `force`, wipe, pull). | Throws: only the app can change what it supplies. |
| `rekeyAppOwner({ recoveryKey? })` | Start a new owner and keep the rows: write *K*, reset owner sync state, write *S*, reset again, set *M*. No retiring credential and no close (`closed: []`, whatever `closeOldOwner` says). `previousOwnerId` is *M* (`null` on a pre-marker database). Refuses the credential of *M* (restore it instead). | After `credentialOwnerMismatch` only: move the rows to *E*'s owner (reset owner sync state, set *M*). A `recoveryKey` naming any other owner is refused. Otherwise throws. |
| `resetAppOwner({ force: true })` | New owner, empty database. Without `force` it throws (no identity to ask a relay with). | Throws. |
| `importDatabase(file, secret)` | As normal; the file's secret must be passed explicitly. | Only a backup of *E*'s owner. |

### Owner switches and their crash windows

Secure storage and SQLite cannot share a transaction. Each switch writes its
switch key first, so that every stopping point boots without refusing:

| Flow | Order | Stop after the credential write boots… |
| --- | --- | --- |
| Restore / reset | *R*; *S*; wipe + *M* (one transaction) | Row 9: the wipe the user confirmed is finished. |
| Import | *R*; *S*; replace rows + meta + *M* (one transaction) | Row 9: the backup's owner on an empty database; re-running the import completes it. (Before markers, this window booted the backup's owner over the previous rows and their delivery state.) |
| Re-key (healthy or refused) | [retiring credential;] *K*; reset; *S*; reset; *M* | Row 10: the new owner over the kept, reset rows. |
| Re-key under `externalAppOwner` after a mismatch | reset; *M* (no credential write) | A stop before *M* boots refused again; the call is repeatable. |
| First run | *S*; *M* | Row 12 on an empty database. |
| Restore / reset under `externalAppOwner` | *S*; wipe, *M* left unset | Row 3 adopts *E* on the next boot. |

A stop before the credential write boots row 8 and drops the stale switch key.
A failed credential write removes the switch key it wrote. An app that changes
`externalAppOwner` over the same database is refused (row 2); one that
replaces the database with it (as the TodoList web demo does) boots normally.

### Kotlin notes

How `apps/todolist/kotlin` maps the rules above:

- **Error and state API.** `ready()` throws `SyncInitException` (an
  `EngineException`) whose `kind` is an `InitErrorKind`; `kind.value` is the
  `kind` string above, verbatim. `engine.refusal` (a
  `StateFlow<SyncInitException?>`) is the `getError()` InitError, and
  `lastError` carries the message. A recovery call clears both, and from then
  on `ready()` returns normally: Kotlin's `ready()` is a call, not a settled
  promise, so it reports the engine's current state. Row 4 keeps the earlier
  Kotlin behaviour: `lastError` is set, `ready()` returns, and there is no
  owner. That holds for every secure-storage read boot makes (the
  credential, the profile marker); a throwing read of the retiring
  credential leaves the pending close as it was. Nothing is written, so
  `retryBoot()` re-runs the identity decision in place once the store is
  usable.
- ***E*** is `externalAppOwner.recoveryKey`, or its `mnemonic` when
  `recoveryKey` is empty (`AppOwner.recoveryKey` is non-null).
- **Two derivations per phrase.** A BIP39 phrase derives one owner per
  `MnemonicIdentityProfile` (`SIMPLYSYNC_V1`, and `EVOLU_LEGACY_V1` for
  pre-profile Android installs). Wherever the table compares *C* with *M*,
  *R* or *K*, *C* is either derivation: the one that names the key is
  adopted. The profile ladder (configured profile, `<name>:mnemonicIdentityProfile`
  in secure storage, `identity:mnemonicProfile` in `_sync_meta`, the outbox
  envelope owner, rows imply legacy) only picks the derivation where no key
  names one: row 3 with *M* unset and row 12. After adopting, the profile
  marker is rewritten in both places if it differs, so a lost or stale
  marker is repaired rather than read as a mismatch. Rows 2 and 11 refuse only
  when neither derivation names *M*. The configured
  `mnemonicIdentityProfile` does not outrank *M*: the marker records how the
  rows were actually written. `sf1_` keys have one derivation. A restore while
  refused likewise matches either derivation against *M*, and a re-key while
  refused derives its new phrase with the profile recorded in `_sync_meta`.
- **Nothing written on refusal** includes the profile marker and the
  canonical-spelling rewrite. On adopt, the order is *M*, the profile marker,
  then the canonical spelling. Under `externalAppOwner` boot still records the
  profile marker in secure storage on adopt (never the credential).
- **Owner switches** run under the engine lock, so no pass interleaves. The
  re-key therefore runs one reset and sets *M* right after the credential
  write: nothing can write between them for a second reset to drop. The wipe
  of row 9, restore and reset also rewrites `legacyImported` and the profile
  marker in the same transaction as *M*. A credential write that throws an `Exception` removes
  the switch key it wrote.
- `bootJob` stays lazily created and started from the trailing `init` block;
  nothing new runs during construction.

### Porting checklist

Both native ports are done: Swift (`Sources/SimplySync/Engine/SyncEngine.swift`,
`resolveIdentity`, `IdentityBootTests.swift`) and Kotlin
(`apps/todolist/kotlin/.../SyncEngine.kt`, `resolveIdentity`; see the
[Kotlin notes](#kotlin-notes)). For any further port:

1. Fix the existing bug first: an invalid `externalAppOwner` currently falls
   through and can overwrite a valid stored credential. Row 1 refuses instead.
2. Add the three `_sync_meta` keys with the exact names above; exclude
   `owner:` keys from snapshot export and ignore them on import; set
   `owner:id` inside the import transaction.
3. Implement the decision table in order, with the four `kind` strings
   verbatim (Swift: an error case per kind; Kotlin: an exception with a
   `kind`). Refusals must not write the Keychain/Keystore, including the
   canonical-spelling rewrite.
4. Write `owner:replacing` / `owner:rekeying` before the credential write in
   restore, reset, import and re-key (removing the other switch key in the same
   transaction), and remove them when the credential write fails. Set `owner:id` with the wipe, the import, and the re-key's second
   reset.
5. Keep a refused engine open: local reads work; writes, export, purge and
   sync refuse or no-op as in the table; the four recovery calls work as
   above, including `rekeyAppOwner` without a current identity.
6. Port `test/identity-boot.test.ts` case for case, including each crash
   window, and assert secure storage is unchanged after every refusal.

## The encrypted envelope (crypto)

All crypto goes through WebCrypto (`crypto.subtle`). No native crypto lives in the
core; HMAC/AES/SHA are standard subtle primitives. `@scure/bip39` is used only for
mnemonic ↔ entropy conversion.

### Secret → identity

A recovery credential has two supported forms, and which one you get depends on
who is meant to read it:

- **BIP39 mnemonic — the human format.** What every engine mints for a new
  owner: 12 words / 128 bits of entropy (`createMnemonic`). Phrases of
  12/15/18/21/24 words all derive, so owners created before the 12-word default
  are unaffected.
- **Native `sf1_` key — the machine format.** `sf1_` + base64url(32 random
  bytes) (`createRecoveryKey`): one whitespace-free token, for test fixtures,
  CLI flags, env vars, and CI secrets, where a phrase full of spaces needs
  quoting. Not deprecated, and never removed — existing holders would be locked
  out of their own data.

The two forms use different frozen derivation schemes. They are interchangeable
as accepted API inputs, but an `sf1_` key and a mnemonic made from the same raw
entropy do **not** identify the same owner.

**Native key → HKDF-SHA256** (RFC 5869):

```
PRK     = HMAC-SHA256(salt = "sbt-local-first-v1", IKM = secret)
ownerId   = base64url(HKDF-Expand(PRK, "owner-id",   16))
dataKey   =            HKDF-Expand(PRK, "data-key",   32)   → AES-GCM key
relayAuth = base64url(HKDF-Expand(PRK, "relay-auth",  32))
streamKey =           HKDF-Expand(PRK, "stream-key",  32)
```

**Mnemonic → SLIP-21** with SimplySync's fixed labels:

```
entropy   = mnemonicToEntropy(mnemonic)                    // 16–32 bytes (12–24 words)
node0     = HMAC-SHA512("Symmetric key seed", entropy)     // SLIP-21 master
node(lbl) = HMAC-SHA512(parent[0:32], 0x00 || lbl)         // per path element
slip21(p) = node(...p)[32:64]

ownerId   = base64url( slip21(["SimplySync","OwnerIdBytes"])[0:16] )
dataKey   =            slip21(["SimplySync","OwnerEncryptionKey"])  → AES-GCM key
relayAuth = base64url( slip21(["SimplySync","OwnerWriteKey"])[0:16] )
streamKey = deriveBytes(encryptionKeyBytes, "stream-key", 32)
```

> **Stability invariant.** The labels are part of the derivation: a given phrase
> must always derive the same owner id and relay auth. A locked vector in
> `packages/simplysync-protocol/test/identity.test.ts` pins this — if you change
> mnemonic derivation and that test fails, you've broken every existing user's
> identity. Add a new vector rather than editing the existing one.

### The envelope

`encryptPayload` produces a `SyncEnvelope`:

```jsonc
{
  "version": 1,
  "ownerId": "…",      // public; routing + AEAD additional data
  "eventId": "…",      // unique per owner (the engine uses the HLC)
  "deviceId": "…",     // which engine session produced it
  "createdAt": "ISO",  // wall clock, advisory only
  "streamId": "…",     // optional pseudonymous row grouping key
  "nonce": "base64url(12 bytes)",
  "ciphertext": "base64url(AES-256-GCM output)"
}
```

- Cipher: **AES-256-GCM**, fresh 12-byte random nonce per event.
- Plaintext: the `SyncPayload` serialized as **canonical JSON** (keys sorted
  recursively) so encryption is deterministic w.r.t. object shape.
- **AAD:** the canonical JSON of the envelope header `{version, ownerId, eventId,
  deviceId, createdAt, streamId?}`. So a relay can't change routing metadata or
  rebind ciphertext to a different event/stream without GCM verification
  failing on decrypt.
- `decryptEnvelope` rejects envelopes whose `ownerId` ≠ the identity's before
  attempting decryption.

### Binary blobs (images)

Large binaries are kept out of the JSON log and synced lazily, the iCloud way:
small **manifests** travel through the normal event log; the chunk **bytes** are
stored as binary BLOBs and fetched on demand.

`encryptBlob(identity, data, { mimeType, chunkSize? })`:

- Splits `data` into `chunkSize` plaintext chunks (default 256 KiB).
- Encrypts each chunk with the data key (AES-256-GCM, fresh nonce). The AAD is
  `canonicalJson({ v: 1, ownerId, blobId, index })`, binding every chunk to its
  owner, blob, and position — a relay can't swap or reorder chunks without GCM
  failing.
- Stores each as `nonce ‖ ciphertext`, **content-addressed** by its SHA-256
  (base64url). That hash is the relay key, the integrity check, and free dedup.
- Returns a `BlobManifest` (`{ version, ownerId, blobId, mimeType, byteSize,
  chunkSize, chunks: [{ hash, size, plaintextSize }], sha256, createdAt }`) plus
  the encrypted chunks. The manifest is tiny and is emitted as an ordinary
  `SyncPayload` with `table: "blob"`.

Reads use `decryptBlobChunk` (one chunk, hash-verified before decrypt — good for
streaming) or `decryptBlob` (reassembles and verifies the whole-blob `sha256`).
Devices only download chunks they actually open, so gigabytes of media stay
workable on a phone.

## The relay wire protocol

The relay exposes a tiny HTTP API with permissive CORS. Control and event
responses are JSON; blob downloads return encrypted binary bytes, and `HEAD`
returns no body. Auth is a bearer token equal to `identity.relayAuth` (the
owner's `writeKey`).

### `POST /v1/events` — push

```
Authorization: Bearer <relayAuth>
Body: { "ownerId": string, "events": SyncEnvelope[] }
→ 200 { "accepted": number, "duplicate": number }
```

- First push for an unknown `ownerId` **registers** the owner, storing
  `sha256Base64Url(relayAuth)` (trust-on-first-use). Later requests must present a
  token whose hash matches, else `401`.
- Each envelope is validated (`version === 1`, owner match, required fields).
  Insert is `INSERT OR IGNORE` on `(owner_id, event_id)` → re-pushing is
  idempotent and counts as `duplicate`.
- Limits: `> MAX_EVENTS_PER_PUSH` → `413`; an envelope over `MAX_EVENT_BYTES` →
  `413`; exceeding `MAX_OWNER_BYTES` → `413`. The Cloudflare relay validates
  the whole request before committing its D1 batch, so a limit error commits no
  events and adds no usage charge.

The engines send up to 500 envelopes and 4 MiB of UTF-8 JSON per HTTP push.
They drain additional batches in the same sync pass. For a relay that reports a
lower input-size limit, they retry smaller prefixes. An event that cannot fit
on its own stays queued and reports `payloadTooLarge` with its local event ID.
The iCloud transport [passes over it](./icloud.md#rows-too-large-for-icloud)
instead.
Storage quota responses still report `quotaExceeded`.

A relay in a paid recovery window can return `402` on push. The engines keep
unsent edits and still pull and apply remote events. The relay reports
`readOnly` in its per-relay failure status. When a rate-limit response supplies
a reset time, `getRelayStatuses()` exposes it as `lastFailure.retryAt`.

### `GET /v1/events` — pull

```
?ownerId=<id>&after=<cursor>&limit=<n>   (Bearer auth)
→ 200 { "events": SyncEnvelope[], "nextCursor": string, "epoch": string }
```

- `wait=<seconds>` (Go relay) holds an empty pull open until a push lands for
  the owner or the wait expires, capped by `MAX_PULL_WAIT_SECONDS` (default
  25, `0` disables). The cap is advertised on every pull response as
  `x-simplysync-max-wait`; a relay that sends no header is polled as before.
- `epoch` names the relay's database: a random id minted once when the
  database is created (Go: `relay_meta`, Cloudflare: migration 0004). It
  changes only when the relay is rebuilt from nothing, and every engine stores
  it per relay (`epoch:<url>`) to detect that — see [relay
  reset](#the-relays-data-is-reset-or-lost). Older relays omit it; engines
  then rely on the 404 and `/v1/status` checks alone.

- Keyset pagination: parse `after` as the relay-issued sequence, then
  `WHERE owner_id = ? AND seq > ? ORDER BY seq ASC LIMIT ?`. An empty or legacy
  nonnumeric cursor starts from zero. `nextCursor` is the last server `seq`
  returned — store it opaquely and pass it back next time.
- `limit` is clamped to `[1, MAX_EVENTS_PER_PULL]`, defaulting to
  `DEFAULT_EVENTS_PER_PULL`.
- Pull requires an *existing* owner (`404` if unknown) and a matching auth hash.

### `POST /v1/streams/compact` — client-driven tombstone GC

```
Authorization: Bearer <relayAuth>
Body: { "ownerId": string, "streamIds": string[] }
→ 200 { "deletedEvents": number, "reclaimedBytes": number }
```

- The client names streams it has already hard-purged locally; the relay drops
  *every* event of those streams, tombstone included, and credits the freed
  bytes back to the owner's usage. This is the only way an owner's tombstones
  leave the relay — log [compaction](#compaction) alone always keeps the newest
  event per stream.
- A `streamId` is an opaque HMAC id only the key holder can compute (see
  `deriveStreamId`), so naming a stream leaks no table, row, or content — and
  the bearer token still has to match the owner's stored hash. Unlike push,
  this never registers an owner: unknown `ownerId` → `404`.
- Idempotent — unknown or already-compacted `streamIds` are a no-op. Each id
  must match the sealed form (base64url, 22 chars) or the request is `400`;
  more than `MAX_STREAMS_PER_COMPACT` ids → `413`.
- In a synced database the engine never calls this for new deletes:
  `purgeDeleted()` and `purgeRows()` return `{ purged: 0 }` once relay history
  exists, so nothing is enqueued. The TypeScript engine still drains its
  durable purge queue (`_sync_purge`) on every sync, batching ids and retrying
  every relay that hasn't acked, but the only entries are ones written before
  that guard existed (or by a database that hard-purged before it ever used a
  relay). The Swift and Kotlin engines never call this endpoint. Tombstones
  stay on the relay by design; see Known limitations below.

### `POST /v1/owner/retire` — retire an owner after re-keying

```
Authorization: Bearer <relayAuth>
Body: { "ownerId": string, "attachmentsMigrated"?: true }
→ 200 { "closed": true, "deletedEvents": number, "deletedBlobs": number }
→ 404 { "code": "owner_not_found", ... }
→ 409 { "code": "attachments_require_migration", ... }
```

- When the old owner has encrypted attachments, the relay refuses retirement
  until the app explicitly acknowledges that it migrated and verified those
  attachments under the new owner. Older self-hosted relays can return a
  generic `404` for the endpoint. That response leaves retirement pending.
- On success, deletes every event and blob the relay holds and marks the
  owner closed. From then on every request with the valid token gets `410`,
  push included, so the old token can never recreate the owner. A wrong token
  still gets `401`, so a closed owner looks like a live one to anyone else.
- Idempotent: closing a closed owner returns `200` with zero counts. Unknown
  owner → `404`, and close never creates one.
- It cannot un-leak anything. Whoever holds the phrase may already have pulled
  and decrypted the log. Retirement is the last step of a re-key, which
  all three engines run as one call, `engine.rekeyAppOwner()` — see
  […my recovery phrase leaks?](#my-recovery-phrase-leaks).
- Anyone holding the token can call it, the attacker included. That costs the
  user a re-key, never data.
- Every engine treats a `410` as a terminal `badRequest`
  failure carrying `status: 410`; it does not re-upload the way it does after a
  wiped relay, and restoring a closed owner reports the phrase as retired
  (`EngineError.ownerClosed` in Swift, `EngineException` with `status` 410 in
  Kotlin) instead of "no backup". Apps should
  prompt for the new phrase.
- Self-hosted relays still serve the legacy `POST /v1/owner/close` endpoint for
  callers that explicitly want to delete all stored ciphertext, including
  attachments. Normal engine re-keying uses the guarded endpoint.

### `PUT` / `GET` / `HEAD /v1/blobs/:hash` — blob chunks

```
PUT  ?ownerId=<id>  body: raw encrypted chunk bytes → { stored, duplicate }
GET  ?ownerId=<id>  → 200 application/octet-stream (raw encrypted bytes), 404
HEAD ?ownerId=<id>  → 200 / 404   (skip re-uploading a chunk the relay has)
```

- `:hash` must equal `sha256Base64Url(body)` — the server recomputes it and
  rejects a mismatch (`400`), so clients can't choose arbitrary keys.
- Existing hashes short-circuit *before* the body is read (dedupe). A chunk over
  `MAX_BLOB_BYTES` → `413`. First upload registers the owner (TOFU), like push.
- `GET` is served `Cache-Control: immutable` — safe because the body is encrypted
  and content-addressed.

### `GET /v1/status`, `GET /v1/usage` & `GET /health`

```
GET /v1/status ?ownerId=<id> (Bearer) → { server, account }   (404 if owner unknown)
GET /v1/usage  ?ownerId=<id> (Bearer) → { ownerId, storedBytes }
GET /health                           → { ok: true, service: "…", version, serverTime }
```

`/v1/status` is the one-call health + storage surface the engine's
`getRelayStatuses()` consumes:

```jsonc
{
  "server":  { "version": "1.0.0", "serverTime": "…" },
  "account": {
    "ownerId":    "…",
    "quotaBytes": 1073741824,   // MAX_OWNER_BYTES on this relay
    "usedBytes":  52428800,     // this owner's stored_bytes (events + blobs)
    "usedPct":    4.88,
    "headSeq":    42,           // newest event seq for this owner (pull head)
    "streams":    7,            // distinct streams ≈ live rows
    "events":     21,           // raw stored events (shrinks on compaction)
    "createdAt":  "…"
  }
}
```

A `404` means the relay is up but has never seen this owner (nothing pushed
yet) — clients should read that as "healthy, empty account" and may confirm
liveness via `/health`.

### Two different orders

The relay's monotonic server `seq` is only a skip-proof pagination order (it is
also never below the push time in milliseconds, so a rebuilt relay cannot
re-issue a cursor an earlier deployment already handed out — see
[relay reset](#the-relays-data-is-reset-or-lost)). The engine still sets
`eventId = payload.hlc`, and that HLC is the conflict order.
Correctness comes from authenticated clients applying row-level LWW, not from
the order in which the relay returns events.

The monotonic cursor is a relay contract. The engine stores it opaquely, so it
cannot prove forward progress; it bounds each pass instead. Within one sync
pass, per relay, the drain stops when a page is empty or leaves the cursor
unchanged, refuses a page whose `nextCursor` is one the pass already moved past
(a regressing or cycling relay) and reports it as a non-terminal `serverError`
without applying the page or recording that cursor, and stops after 1,000 pages
either way. The next pass resumes from the stored cursor, so an honest backlog
larger than one pass still drains, just over several passes. What the bound does
not catch: a relay that regresses to a cursor this pass has not seen (for
example, back to `""` at the start of a later pass) makes the engine re-pull
events it already holds. Those are skipped by `_sync_seen` or re-applied as LWW
no-ops, so the cost is traffic, not correctness. Every engine (TypeScript,
Swift, Kotlin) applies the same rules.

## Go relay

The canonical implementation lives in `apps/relay-go`: one static binary over
SQLite that runs anywhere you can run a process — see
[On your own server](./self-hosting.md#on-your-own-server). It serves the same
endpoints with the same request and response shapes as the Cloudflare relay, and
the [conformance suite](../../apps/relay-conformance) runs one contract against
both.

Owners, event envelopes, and blob chunks all live in one SQLite database in WAL
mode; as on Cloudflare, table names, row values, and file contents stay inside
ciphertext. Its size limits (`MAX_OWNER_BYTES`, `MAX_EVENT_BYTES`,
`MAX_BLOB_BYTES`, and the push/pull batch caps) share the Cloudflare relay's
names and defaults, set as environment variables. `MAX_TOTAL_BYTES` adds a
ceiling across all owners, so a few full owners can't fill the disk. Compaction
follows the same rule as below — every six hours by default
(`COMPACTION_INTERVAL_MS`), or on demand from the ops dashboard. The deploy kit
backs the database up continuously with Litestream to any S3-compatible bucket.
Full configuration lives in the [`relay-go` README](../../apps/relay-go/README.md).

## Cloudflare relay

The serverless implementation lives in `apps/relay-cloudflare`. Your app only
needs the HTTPS Worker URL printed by the [self-hosting setup](./self-hosting.md).
The same URL works in browsers, simulators, emulators, and physical devices.

Cloudflare stores event metadata and encrypted envelopes in D1. Encrypted,
content-addressed blob chunks live in R2. Table names, row values, MIME types,
and image contents remain inside ciphertext.

### Limits

The defaults in `apps/relay-cloudflare/wrangler.toml` bound storage and reject
oversized requests before they become expensive:

| Variable | Default | Purpose |
| --- | --- | --- |
| `MAX_OWNER_BYTES` | `1073741824` (1 GiB) | Per-owner quota shared by events and blob chunks. |
| `MAX_EVENT_BYTES` | `262144` (256 KiB) | Maximum encrypted envelope size. |
| `MAX_BLOB_BYTES` | `8388608` (8 MiB) | Maximum encrypted blob-chunk size. |
| `MAX_EVENTS_PER_PUSH` | `1000` | Maximum envelopes in one push. |
| `MAX_EVENTS_PER_PULL` | `5000` | Hard cap for one pull page. |
| `DEFAULT_EVENTS_PER_PULL` | `1000` | Pull size when the client omits `limit`. |
| `MAX_OWNERS` | `100000` | Fleet-wide owner cap. |
| `RELAY_DISABLED` | `false` | Emergency switch that rejects writes when enabled. |

At the per-owner quota, the relay returns `413` and the engine reports a
terminal `SyncStateIsNotSynced`. Use `engine.getRelayStatuses()` to warn before
that point. Scheduled compaction reclaims superseded events every six hours;
you can also raise `MAX_OWNER_BYTES` in your deployment.

### Compaction

For each `(owner_id, stream_id)`, compaction keeps the event with the maximum
`event_id` and removes older versions. This is safe because `eventId === hlc`,
so the survivor is the same row state a fresh client would choose by LWW —
within one app version. Across versions, a newer column can be missing from the
survivor; see [Schema evolution](./schema.md#caveat-relay-compaction).
Cloudflare runs the pass from a Cron-triggered Worker and updates the owner's
stored-byte count afterward.

Blob-chunk garbage collection is separate and is not automated. A superseded
manifest may leave orphaned encrypted chunks because only the client knows
which chunks the manifest references.

Workers, D1, and R2 bill per use. The deployment therefore combines Cloudflare
DDoS protection, rate-limit bindings, cheap-path rejection, hard quotas, the
global owner cap, and the write kill switch. Full configuration lives in the
[`relay-cloudflare` README](../../apps/relay-cloudflare/README.md).

## Threat model

What an honest-but-curious or actively malicious relay **cannot** do:

- Read payloads — AES-256-GCM with a key derived from the user's secret, which
  never leaves the device.
- Forge or alter accepted payloads — GCM tags fail and clients reject them; the
  header is AAD, so it can't be rebound.
- Tamper with, swap, or reorder blob chunks — each is content-hash-verified
  before decryption and AEAD-bound to its owner/blob/index.
- Learn the data key or recovery secret from `relayAuth` — independent
  HKDF/SLIP-21 outputs.

What it **can** do (accepted limitations):

- **Availability/integrity of the log:** withhold, delay, reorder, or delete
  events (deny service, serve stale state).
- **Metadata:** observe owner ids, device ids, event counts, sizes, and
  timestamps. Owner ids are pseudonymous but stable. With compaction it also sees
  `stream_id` — a stable pseudonymous key per logical row — so it can count an
  owner's distinct rows and how often each changes. It cannot reverse a
  `stream_id` to its table/row (HMAC under a key it never holds) or forge it
  (AAD-bound).
- **Capability model, not identity:** anyone holding an owner's `relayAuth` can
  push/pull for that owner. Treat it as sensitive; there's no account/login layer.

Mitigations live at the edges: clients dedupe and apply idempotently (replays are
harmless), use soft deletes (withheld deletes self-heal on next sync), and the
relay enforces per-owner quotas. The fuller walkthrough with source citations is
in [SECURITY.md](../../SECURITY.md).

## Extending the protocol — guidelines

- **Versioning:** `SyncEnvelope.version` and `SyncPayload.schemaVersion` default
  to `1`. Additive tables/columns stay on version 1. A build that meets a column it
  does not know applies the row without it; the TypeScript engine also retains
  the payload, and the boot sweep after the upgrade that adds the column fills
  it in (a strictly newer local version of the row supersedes the retained
  values instead). The Swift and Kotlin engines drop the unknown value. If payload meaning changes,
  bump the engine config's `schemaVersion`; older clients durably defer the
  opaque payload, and an upgraded client replays it after declaring support.
  Bump and branch rather than mutating meaning in place — old envelopes live
  forever in the log.
- **Backwards-compat tests are load-bearing.** Any change near key derivation must
  keep `identity.test.ts` green. Add a new vector rather than editing the existing
  one.
- **Keep the relay dumb.** Resist server-side filtering/queries that would require
  it to understand payloads — that breaks the privacy model.
- **Canonical JSON is part of the contract.** `encryptPayload` sorts keys and
  authenticates the header as AAD; changing serialization breaks decryption of
  existing data.
- **New crypto stays in the core, on WebCrypto.** That's what keeps it portable
  across Node/Bun/web/RN.

## What happens if…

### …the relay's data is reset or lost?

**No user data is lost — every device still holds the whole database locally.**
The relay is a delivery buffer, not a backup. In most cases the fleet also
repairs itself automatically, because the engine detects a reset explicitly.

**The repair path.** A pull that 404s is normally "this owner hasn't pushed yet",
which is why a fresh install doesn't report an error. But a 404 on a relay this
device has *already pulled from* (a non-empty stored cursor) means the account is
gone, not merely absent. That triggers `handleWipedRelay`, which forgets the
relay entirely — the `(eventId, relay)` acknowledgements, the `cursor:`, `push:`,
and `backfill:` keys — and rebuilds the outbox with one canonical upsert per
current row. The device re-uploads its state, and `getRelayStatuses()` reports
`reseeding` so a UI can say "re-uploading" rather than "synced".

Note what the re-seed carries: **current rows, not history**. A relay holding
42 events over 2 rows comes back with 2. Older revisions are gone for good —
they were never a backup.

**The peer that never sees the 404.** Detection is per device, and it needs
that device to pull while the account is still missing. If another device syncs
first, its re-seed recreates the owner, and every peer that pulls afterwards
gets a normal `200` — no 404, no repair. Those peers keep a cursor from before
the wipe and ask for `seq > cursor`. Both reference relays guard this case:
the `seq` counter never falls below the push time in milliseconds, so a relay
rebuilt from nothing (or restored from an older backup) numbers its first events
above every cursor an earlier incarnation handed out, and the stale peer
receives the whole re-seed on its next pull. The conformance suite pins it
("a wiped relay forgets the owner…"). A custom relay that restarts its counter
from 0 strands such a peer: `seq > cursor` matches nothing, and it **reports
"synced" while receiving nothing** until the counter climbs past its cursor.

What the counter cannot repair: events the stale peer pushed before the wipe
that nobody had pulled yet. They are gone from the relay, and the peer already
recorded them as delivered, so it won't push them again. That is what the
pull page's `epoch` is for: the reference relays echo their database identity
on every pull, every engine remembers it per relay, and a different value under
the same URL is treated exactly like a pull 404 after an advanced cursor — the
engine forgets the relay and re-seeds its current rows, which include those
events. A relay restored from an older backup keeps its epoch on purpose (that
log is continuous with what clients hold), so only the counter rule applies
there.

The `/v1/status` backstop re-seeds on `headSeq` behind the local cursor, but
only when `account.events` is `0` — a re-seeded relay has events. (That guard is
deliberate: stream compaction can legitimately lower `headSeq`, and treating it
as loss would re-seed healthy relays.) It is also reached only through
`getRelayStatuses()`, which is a UI call, not part of the sync loop.

**Manual recovery for any stranded device: give the relay a new base URL** — a
new hostname, or just a path prefix like `https://relay.example.com/v2`. Every
key in `_sync_meta` is scoped by base URL, so a new one starts from an empty
cursor and re-seeds. Treat the URL as an opaque key: even a trailing-slash
difference counts as a different relay.

Two resets that are **safe** on any relay: deleting event rows while keeping
`relay_meta` (the `seq` counter keeps climbing, so no cursor can be stranded),
and the relay's own [compaction](#compaction), which never reuses a `seq`.

### …I lose my recovery phrase?

Every key derives deterministically from that phrase
(`packages/simplysync-protocol/src/crypto.ts`), so there is no reset and no
operator who can help — without it the relay's copy stays unreadable ciphertext
forever. It is not lost while you still have one working device, though: each
device keeps the phrase in platform secure storage and can display it again
(in the TodoList clients, **⋯ → Show recovery key**). Losing the phrase *and*
every device is the one unrecoverable case.

### …my recovery phrase leaks?

Move the data to a new phrase and close the old owner. On one device, after it
has synced:

```ts
const { owner, closed } = await engine.rekeyAppOwner();
// owner.recoveryKey is the new phrase — show it; it is now the only credential.
// closed: one { url, outcome } per relay: "closed" | "notFound" | "pending" | "failed"
```

`rekeyAppOwner` keeps every local row and tombstone, adopts a new identity
(minted, or `{ recoveryKey }`), and forgets the old owner's delivery state —
outbox, per-relay acknowledgements, and every relay's `cursor:`, `push:`,
`backfill:` and `epoch:` keys. If any of those existed it leaves a
`relay:history` marker in their place, so tombstone purge stays refused: the
old owner's other devices may still hold the deleted rows and join the new
owner keeping them. With the `backfill:` markers gone, the next pass
re-seeds every configured relay through the same backfill a
[wiped relay](#the-relays-data-is-reset-or-lost) gets: one upsert per current
row, under the new owner. Unsent edits are rows, so they travel with it.
Events this build kept opaque (tables or columns from a newer app version)
cannot be rebuilt from rows, so they are queued as-is. (The Swift outbox
holds only sealed envelopes, so there the reset leaves a durable marker and
the next backfill seals those events under whichever owner it runs as.)

Then, unless `{ closeOldOwner: false }`, it closes the old owner
(`POST /v1/owner/retire`) on each relay that has accepted the new owner's copy —
its backfill ran and nothing is left to send it. A relay that is unreachable or
still uploading is reported `pending` and keeps the old owner's data. The old
credential stays in secure storage (`<name>:retiringOwner`) until every
configured relay confirms `closed` or returns the explicit `owner_not_found` code. The app
retries with `engine.closePreviousAppOwner()`, and boot retries on its own when
transports are configured and `autoSync` is on (Swift has no `autoSync`
switch, so whenever transports are configured). A pending close never blocks
the local switch, and nothing is deleted on a relay that lacks the new copy.
If a Cloud relay is at its identity limit, free a different identity slot
before trying to sync the replacement. The engine retains the old data until
the replacement has synced.

If the old owner has attachments, migrate the encrypted chunks and update
the manifests under the new owner using your app’s attachment workflow. Verify
that the new owner can restore the files, then retry with
`closePreviousAppOwner({ attachmentsMigrated: true })` in TypeScript or
`closePreviousAppOwner(attachmentsMigrated: true)` in Swift
(`closePreviousAppOwner(attachmentsMigrated = true)` in Kotlin).

**Other devices** still hold the old phrase. Once the old owner is closed they
get the terminal `410` error; restore the new phrase there with
`restoreAppOwner`. Restore replaces local data, so let every other device sync
*before* re-keying: an edit a device makes after the close can only reach the
new owner if that device keeps its rows, which `rekeyAppOwner({ recoveryKey:
newPhrase })` does (it re-seeds under the same new owner; LWW settles the
overlap).

**Crash safety.** Secure storage and SQLite cannot share a transaction, so the
writes are ordered so that every stopping point boots into a consistent state:

| Stops after | Next boot |
| --- | --- |
| Validation only | Nothing changed. |
| Old credential saved as `retiringOwner` | Old owner, data and delivery state intact. The retiring credential names the current owner, so it is dropped, never closed. |
| Delivery state reset (rows kept) | Old owner. Every relay is re-seeded under it, which the relays dedupe by event id. The re-key did not happen; the new phrase was never shown. |
| New credential saved | New owner on an already-reset database: the backfill re-seeds the new owner, then the pending close runs per relay. |
| Re-seed or close partly done | The same: re-seed continues, close retries until every relay has answered. |
| All closed, credential not yet forgotten | The retirement is repeated (idempotent, `200` with zero counts) and the credential removed. |

While the two writes are apart the engine has no identity, so no sync pass can
seal, push, or record delivery; the reset runs again in the same turn as the
switch to drop anything a pass already in flight wrote. The Swift engine's
Keychain call is synchronous, so it runs all three writes inside one hold of
its engine lock instead; a pass already awaiting the network compares its
owner under that lock before it selects, records or applies anything.

The Kotlin engine keeps the same order and crash table but reaches it
differently. Its secure storage is synchronous, so the retiring write, the
reset and the new-credential write all run under the engine lock that every
seal, push record and pull apply also takes; no pass can interleave, and one
reset suffices. It seals envelopes when a row is written, so the reset
discards the whole outbox (every envelope is encrypted for the old owner) and
the backfill rebuilds it under whichever owner is current. Opaque deferred
events ride that backfill too, sealed then rather than queued unsealed. "Holds
the new copy" means the relay's backfill ran and nothing in the outbox sits
above its push high-water mark. A new phrase is derived with the current
owner's mnemonic profile (see
[Client API → Kotlin](./guide.kotlin.md#re-key-after-a-leaked-phrase)).

**What re-keying cannot do.** Anyone who already pulled the old log keeps it
and the old phrase decrypts it forever — close deletes only the relays' copies.
Blob chunks are AEAD-bound to the old `ownerId` and stored under it, and the
engine does not manage them, so close deletes them with no copy under the new
owner. An app that stores blobs mints the phrase first (`createMnemonic()`),
re-uploads each blob under `deriveIdentity(phrase)` and updates its manifest
row, then calls `rekeyAppOwner({ recoveryKey: phrase })`. With
`closeOldOwner: false` the engine forgets the old credential and never closes
that owner. Events still quarantined for a future clock (at most five minutes)
are not carried; let the device catch up first. A relay not configured at
re-key time is re-seeded when it is added but never closed by the engine.

### …I lose every device, but the relay is intact?

Nothing is lost — that's [Restore on a new device](#restore-on-a-new-device).
Note the asymmetry with the case above: the relay alone can restore you, the
phrase alone can restore you, and losing both at once cannot be recovered from.

### …two devices edit the same row while offline?

Last write wins by HLC, and the unit is the **whole row**, not the field. If one
device edits a note's title and the other edits its body, the row with the
greater HLC replaces the other outright — the losing device's edit to the *other*
column is gone. `compareHlc` is the only tiebreaker; there is no merge.

One deliberate exception to "the whole row replaces": a payload value of `NULL`
in a column whose type does not allow `NULL` is skipped on apply rather than
written (`projectRow` in `store.ts`). Such a value means "this column was never
set on the writing device" — typically a row created before the column existed —
so a device that already holds a real value keeps it. The cost is that two
devices applying the same event can briefly differ in that column: a device
without the row stores `NULL`, a device with an older value keeps it. The next
full-row write from either device converges them.

### …a device's clock is wrong?

Each pull absorbs the physical time of the HLCs it sees, so a later local write
can never sort below an edit already applied. That absorption is bounded by
`HLC_MAX_FUTURE_DRIFT_MS` (5 minutes), which stops one device with a far-future
clock from dragging the whole fleet forward. Events stamped beyond the bound are
held in `_sync_deferred` with a retry time and applied once wall time catches
up — deferred, never dropped.

### …the relay operator turns hostile?

They cannot read anything ([threat model](#threat-model)). They *can* delete or
withhold — which lands you in the relay-reset case above, detected and re-seeded
but with blobs gone. Confidentiality is
what the design guarantees; availability is what self-hosting is for.

## Known limitations / roadmap hooks

- Row-level LWW only; no field-level merge or richer CRDTs.
- Single owner per client; no sharing/multi-owner yet.
- Pull responses are gzip-compressed when the client accepts it (Go relay
  explicitly, Cloudflare at the edge); pushes are not compressed, and there is
  no batching backpressure beyond the push/pull caps.
- Tombstones are retained by design in a synced database, locally and on the
  relay (compaction keeps the newest event per row, which is the tombstone).
  A row may only disappear because an authenticated event with a higher HLC
  says so; a rule like "the event is absent, so drop the row" would let a
  withholding relay, a long-offline device, a re-seed after a relay wipe, or a
  restored backup resurrect or destroy data. A tombstone carries the row's
  full last content, so deleted content stays in the local database and,
  encrypted, on the relay. Estimated cost: roughly 0.6–1 KB per tombstone on
  the relay, on the order of 1 MB per 1,000 deleted rows, against a default
  per-owner quota of 1 GiB.
- Blob chunks are never auto-deleted: reclaiming bytes from a soft-deleted
  manifest needs an offline relay GC pass. Out of scope for v1. Unreclaimed
  chunks are a larger source of growth than tombstones.
- Relay auth is a bearer capability; rotating the write key in place is not
  implemented. A leaked phrase is handled by moving to a new owner:
  `rekeyAppOwner()`, available in every engine. It re-seeds current rows, not history, cannot reach data
  already pulled with the old phrase, and leaves blobs to the app
  ([details](#my-recovery-phrase-leaks)).
- A recovery credential boot cannot trust (unparseable, missing over an
  owned database, or naming another owner than the rows) is refused by the
  TypeScript, Swift and Kotlin engines; see [Identity at boot](#identity-at-boot).
  A secret store that is locked or unavailable must surface as a failed read,
  never as an absent credential.
