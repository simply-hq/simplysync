import {
  base64UrlEncode,
  compareHlc,
  createMnemonic,
  decryptStringWithKey,
  decryptStringWithPassphrase,
  deriveBackupKeyBytes,
  deriveIdentity,
  encryptStringWithKey,
  encryptStringWithPassphrase,
  InvalidBackupEnvelopeError,
  isEncryptedEnvelope,
  SYNC_SCHEMA_VERSION,
  type EncryptedEnvelopeV1,
  type LocalFirstIdentity,
} from "@simplysync/protocol";
import {
  sqliteFalse,
  sqliteTrue,
  type Id,
  type SqliteBoolean,
} from "../type.js";
import {
  SyncInitError,
  type InitErrorKind,
} from "../engine-types.js";
import type {
  AppOwner,
  BatchResult,
  DbSnapshot,
  MutationOptions,
  MutationResult,
  OwnerCloseResult,
  RekeyResult,
  SchemaDefinition,
  SyncEngineConfig,
  SyncEngineDeps,
} from "../engine-types.js";
import { createId } from "./ids.js";
import type { QueryCache } from "./query-cache.js";
import type { RelaySync } from "./relay.js";
import type { EngineState } from "./state.js";
import type { Clock, Store } from "./store.js";

export type Mutations = ReturnType<typeof createMutations>;

/**
 * The local write path. `mutate` validates + merges a row, then — in the SAME
 * transaction — writes the row and inserts its durable, plaintext-pending
 * outbox marker (see store.ts `insertPendingOutboxEvent`), so a row is never
 * committed without a way to eventually replicate it, even if the process
 * dies immediately after. Encryption is deferred to the async seal step
 * (relay.ts `sealPendingOutbox`, run before every push) since it can't happen
 * inside a synchronous transaction. `insert`/`update`/`upsert` are the three
 * modes.
 */
export function createMutations(
  state: EngineState,
  store: Store,
  clock: Clock,
  queryCache: QueryCache,
  relay: RelaySync,
  schema: SchemaDefinition,
  schemaVersion: number = SYNC_SCHEMA_VERSION,
  maxEventBytes: number = 256 * 1024,
) {
  // The driver is open before boot settles the identity, so a write must also
  // wait for that: until then it could land in a database whose credential
  // boot is about to refuse.
  const writeBlocked = (): string | null =>
    state.refusal?.message ?? (state.schemaReady ? null : "Database not ready.");

  // Reject a write whose encrypted event would exceed the relay's per-event cap
  // AT WRITE TIME, so it never enters the outbox. Otherwise the relay 413s it on
  // every push and it head-of-line-blocks every later write behind it (a
  // permanent stall reported, misleadingly, as "quota exceeded"). Estimate the
  // envelope from the plaintext: AES-GCM ciphertext is plaintext + a 16-byte
  // tag, base64 inflates 4/3, plus a fixed allowance for the nonce + header.
  const eventTooLargeMessage = (payloadJson: string): string | null => {
    const payloadBytes = new TextEncoder().encode(payloadJson).length;
    const estimated = Math.ceil(((payloadBytes + 16) * 4) / 3) + 512;
    if (estimated <= maxEventBytes) return null;
    return (
      `Event is too large to sync (~${estimated} bytes, limit ${maxEventBytes}). ` +
      "A large JSON column is the usual cause — use the blob API for large values."
    );
  };
  // A validated, merged row ready to write. Splitting "prepare" (pure-ish:
  // validate + merge + stamp the HLC) from "write" lets `batch` prepare every
  // op up front and fail atomically before touching the database.
  interface PreparedRow {
    readonly table: string;
    readonly id: string;
    readonly hlc: string;
    readonly merged: Record<string, unknown>;
    readonly expectedUpdatedAt?: string;
    readonly expectedDeleted: boolean;
  }

  const prepareRow = (
    table: string,
    values: Record<string, unknown>,
    mode: "insert" | "update" | "upsert" | "delete" | "restore",
    expectedUpdatedAt?: string,
    expectedDeleted: boolean = false,
  ): { ok: true; prepared: PreparedRow } | { ok: false; message: string } => {
    const { driver } = state;
    if (!driver) return { ok: false, message: "Database not ready." };
    if (!(table in schema))
      return { ok: false, message: `Unknown table: ${table}` };

    let id: Id;
    if ("id" in values) {
      if (typeof values.id !== "string" || values.id.length === 0) {
        return { ok: false, message: `${table}.id: Expected a non-empty id string.` };
      }
      id = values.id;
    } else {
      id = createId();
    }
    const existing =
      mode === "insert"
        ? null
        : driver.select<Record<string, unknown>>(
            `select * from "${table}" where id = ?`,
            [id],
          )[0] ?? null;

    if (mode === "update" && !existing)
      return { ok: false, message: `Row not found: ${id}` };

    const { row, error: coerceError } = store.coerceValues(table, {
      ...values,
      id,
    });
    if (coerceError) return { ok: false, message: coerceError };

    // `delete` is a soft delete: force the tombstone flag so the deletion
    // replicates and wins LWW (a hard local delete would resurrect from a peer
    // on the next pull). Idempotent — deleting a row that isn't local yet still
    // writes a tombstone that supersedes the row when it arrives.
    if (mode === "delete") row.isDeleted = sqliteTrue;
    else if (mode === "restore") row.isDeleted = sqliteFalse;
    else if ("isDeleted" in values) {
      if (values.isDeleted !== 0 && values.isDeleted !== 1) {
        return {
          ok: false,
          message: `${table}.isDeleted: Expected a SQLite boolean (0 or 1).`,
        };
      }
      row.isDeleted = values.isDeleted;
    }

    if ("updatedAt" in values && typeof values.updatedAt !== "string") {
      return {
        ok: false,
        message: `${table}.updatedAt: Expected a valid SimplySync HLC.`,
      };
    }
    const providedUpdatedAt = values.updatedAt as string | undefined;
    let hlc: string;
    if (providedUpdatedAt !== undefined) {
      if (!clock.observeHlc(providedUpdatedAt)) {
        return {
          ok: false,
          message: "updatedAt must be a valid, non-future SimplySync HLC.",
        };
      }
      // A caller-supplied stamp bypasses the clock, so it can sort at or below
      // the row's current version. Peers would keep their copy under
      // last-writer-wins while this device overwrote its own — and the next
      // ordinary edit here would re-stamp the regressed values and replicate
      // them. Equal is refused too: the outbox is keyed by HLC, so the event
      // would be dropped while its row committed. Read the version regardless
      // of mode — insert also overwrites an existing row.
      const current =
        driver.select<{ updatedAt: string | null }>(
          `select "updatedAt" from "${table}" where id = ?`,
          [id],
        )[0]?.updatedAt ?? null;
      if (current !== null && compareHlc(current, providedUpdatedAt) >= 0) {
        return {
          ok: false,
          message: `${table}.updatedAt: must be newer than the row's current version.`,
        };
      }
      if (store.hasQueuedEvent(providedUpdatedAt)) {
        return {
          ok: false,
          message: `${table}.updatedAt: collides with an event already queued for sync.`,
        };
      }
      hlc = providedUpdatedAt;
    } else {
      hlc = clock.nextHlc();
    }
    if ("createdAt" in values && typeof values.createdAt !== "string") {
      return {
        ok: false,
        message: `${table}.createdAt: Expected a string.`,
      };
    }
    const providedCreatedAt = values.createdAt as string | undefined;
    const merged: Record<string, unknown> = {
      ...(existing ?? {}),
      ...row,
      id,
      updatedAt: hlc,
      // Keep the existing createdAt on update; allow callers (demo data, legacy
      // import) to backfill a date-appropriate createdAt on insert; otherwise
      // stamp now.
      createdAt:
        (existing?.createdAt as string | undefined) ??
        providedCreatedAt ??
        new Date().toISOString(),
      isDeleted:
        (row.isDeleted as SqliteBoolean | undefined) ??
        (existing?.isDeleted as SqliteBoolean | undefined) ??
        sqliteFalse,
    };

    return {
      ok: true,
      prepared: { table, id, hlc, merged, expectedUpdatedAt, expectedDeleted },
    };
  };

  const assertExpectedVersion = (row: PreparedRow): void => {
    if (row.expectedUpdatedAt === undefined) return;
    const { driver } = state;
    if (!driver) throw new Error("Database not ready.");
    const current =
      driver.select<Record<string, unknown>>(
        `select "updatedAt", "isDeleted" from "${row.table}" where "id" = ?`,
        [row.id],
      )[0] ?? null;
    if (
      current?.updatedAt !== row.expectedUpdatedAt ||
      current.isDeleted !==
        (row.expectedDeleted ? sqliteTrue : sqliteFalse)
    ) {
      throw new Error(
        `Write conflict: ${row.table}/${row.id} changed or was deleted.`,
      );
    }
  };

  // The plaintext event a PreparedRow replicates — same shape the old async
  // `enqueue` encrypted, minus the encryption. `op` is always "upsert": a soft
  // delete is represented by `isDeleted` inside `value`, not a distinct sync
  // op (mirrors the apply side, which never reads `payload.op`).
  const buildOutboxPayload = (row: PreparedRow): string =>
    JSON.stringify({
      schemaVersion,
      table: row.table,
      op: "upsert" as const,
      rowId: row.id,
      hlc: row.hlc,
      value: row.merged,
    });

  const mutate = (
    table: string,
    values: Record<string, unknown>,
    mode: "insert" | "update" | "upsert" | "delete" | "restore",
    options?: MutationOptions,
  ): MutationResult => {
    const { driver } = state;
    const blocked = writeBlocked();
    if (blocked || !driver) return { ok: false, error: { message: blocked ?? "Database not ready." } };

    const prep = prepareRow(
      table,
      values,
      mode,
      options?.expectedUpdatedAt,
      options?.expectedDeleted === true,
    );
    if (!prep.ok) return { ok: false, error: { message: prep.message } };
    const { id, merged } = prep.prepared;
    const local = options?.local === true;
    const payloadJson = buildOutboxPayload(prep.prepared);
    // Only replicated (non-local) writes hit a relay's per-event cap.
    if (!local) {
      const tooLarge = eventTooLargeMessage(payloadJson);
      if (tooLarge) return { ok: false, error: { message: tooLarge } };
    }

    try {
      driver.transaction(() => {
        assertExpectedVersion(prep.prepared);
        store.writeRow(table, merged);
        // Atomic with the row write: if this insert throws, the whole
        // transaction (including the row write above) rolls back, so a
        // committed non-local row always has a pending-or-sealed outbox row.
        if (!local) {
          store.insertPendingOutboxEvent(prep.prepared.hlc, payloadJson);
        }
      });
    } catch (caught) {
      return {
        ok: false,
        error: {
          message: caught instanceof Error ? caught.message : String(caught),
        },
      };
    }

    // Local-only writes (e.g. a streaming AI reply, see MutationOptions.local)
    // skip the outbox + push so peers aren't flooded with soon-superseded
    // events. The row is already persisted above and queries refresh below, so
    // the local UI is fully up to date — only replication waits for a normal
    // (committing) write to the same row.
    //
    // Otherwise kick a sync so the pending outbox row gets sealed (encrypted)
    // and pushed promptly. Attempted even with no relay configured yet, so the
    // row doesn't sit unencrypted at rest indefinitely; `relay.sync()` itself
    // no-ops the network push/pull when there's nothing to push to, but still
    // runs the seal step (see relay.ts `sealPendingOutbox`).
    if (!local) void relay.sync().catch(() => undefined);
    queryCache.refreshQueries([table]);
    options?.onComplete?.();
    return { ok: true, value: { id } };
  };

  // Write many rows at once. Atomic: every op is validated + merged first, so a
  // single invalid op aborts the whole batch before anything is written. On
  // success all rows are written in ONE SQLite transaction, each affected table
  // is refreshed ONCE (not once per row — reactive queries re-run a single
  // time), and replication fires a single sync. Bulk-seed a todo list, import a
  // chat history, or persist several AI-generated items in one shot.
  //
  // Each op is prepared against the pre-batch database state (no intra-batch
  // read-your-writes); for writes that depend on an earlier op in the same
  // batch, use separate calls. `mode` defaults to "upsert".
  const batch = (
    ops: ReadonlyArray<{
      table: string;
      values: Record<string, unknown>;
      mode?: "insert" | "update" | "upsert" | "delete";
      expectedUpdatedAt?: string;
    }>,
    options?: MutationOptions,
  ): BatchResult => {
    const { driver } = state;
    const blocked = writeBlocked();
    if (blocked || !driver) return { ok: false, error: { message: blocked ?? "Database not ready." } };

    const prepared: PreparedRow[] = [];
    for (const op of ops) {
      const prep = prepareRow(
        op.table,
        op.values,
        op.mode ?? "upsert",
        op.expectedUpdatedAt,
      );
      if (!prep.ok)
        return { ok: false, error: { message: prep.message } };
      prepared.push(prep.prepared);
    }
    const local = options?.local === true;
    const payloads = prepared.map(buildOutboxPayload);
    // Engine-minted HLCs are unique by construction; caller-supplied ones are
    // not, and two ops sharing one would leave a single outbox event for two
    // row writes. Refuse before anything is written, like every other batch
    // validation failure.
    if (new Set(prepared.map((r) => r.hlc)).size !== prepared.length) {
      return {
        ok: false,
        error: { message: "updatedAt: two ops in one batch share an HLC." },
      };
    }
    // Fail the whole batch before any write if any replicated event is too
    // large (matches batch's prepare-then-fail-atomically design).
    if (!local) {
      for (const payloadJson of payloads) {
        const tooLarge = eventTooLargeMessage(payloadJson);
        if (tooLarge) return { ok: false, error: { message: tooLarge } };
      }
    }

    try {
      driver.transaction(() => {
        for (const [i, row] of prepared.entries()) {
          assertExpectedVersion(row);
          store.writeRow(row.table, row.merged);
          if (!local) {
            store.insertPendingOutboxEvent(row.hlc, payloads[i]!);
          }
        }
      });
    } catch (caught) {
      return {
        ok: false,
        error: {
          message: caught instanceof Error ? caught.message : String(caught),
        },
      };
    }

    // One sync for the whole batch, same fire-and-forget seal+push as `mutate`.
    if (!local && prepared.length > 0) void relay.sync().catch(() => undefined);
    queryCache.refreshQueries([...new Set(prepared.map((r) => r.table))]);
    options?.onComplete?.();
    return { ok: true, ids: prepared.map((r) => r.id) };
  };

  return { mutate, batch };
}

/**
 * Boot + owner management: derive/persist the identity, mint the device id, open the
 * DB and create the schema (`init`), and the restore/reset owner flows (which
 * wipe local data and adopt a new identity).
 */
export function createLifecycle(
  state: EngineState,
  store: Store,
  queryCache: QueryCache,
  relay: RelaySync,
  schema: SchemaDefinition,
  deps: SyncEngineDeps,
  config: SyncEngineConfig,
  fetchImpl: typeof fetch,
) {
  // Keep the historical key name so existing installs retain their identity.
  // Its value is now a generic recovery credential: either an `sf1_` key or a
  // BIP39 phrase.
  const mnemonicKey = `${config.name}:mnemonic`;
  // The credential of an owner this device re-keyed away from, kept only until
  // every configured relay has closed it (rekeyAppOwner).
  const retiringKey = `${config.name}:retiringOwner`;

  const appOwnerFromIdentity = (identity: LocalFirstIdentity): AppOwner => ({
    id: identity.ownerId,
    recoveryKey: identity.recoveryKey,
    ...(identity.mnemonic ? { mnemonic: identity.mnemonic } : {}),
    writeKey: identity.relayAuth,
  });

  // `deriveIdentity` is the single validator and normalizer for both supported
  // credential forms. Keeping that decision in the protocol prevents lifecycle
  // paths from drifting back to mnemonic-only validation.
  const tryDeriveIdentity = async (
    value: string | null | undefined,
  ): Promise<LocalFirstIdentity | null> => {
    if (!value) return null;
    try {
      return await deriveIdentity(value);
    } catch {
      return null;
    }
  };

  const requireIdentity = async (
    value: string,
    message: string,
  ): Promise<LocalFirstIdentity> => {
    const identity = await tryDeriveIdentity(value);
    if (!identity) throw new Error(message);
    return identity;
  };

  const externalCredential = (): string | undefined =>
    config.externalAppOwner
      ? config.externalAppOwner.recoveryKey ??
        config.externalAppOwner.mnemonic ??
        ""
      : undefined;

  // Messages name the condition and the way out; never the credential.
  const refusalMessages: Record<InitErrorKind, string> = {
    invalidStoredCredential:
      "The saved recovery key can't be read. Nothing was changed. Enter the recovery key or phrase, or start a new one that keeps this device's data.",
    missingStoredCredential:
      "This device's data belongs to an owner whose recovery key is missing from secure storage. Nothing was changed. Enter the recovery key or phrase, or start a new one that keeps this device's data.",
    credentialOwnerMismatch:
      "The recovery key belongs to a different owner than this device's data. Nothing was changed. Enter the recovery key or phrase for this data, or start a new one that keeps it.",
    invalidExternalCredential:
      "The externalAppOwner credential is not a valid recovery key or phrase. Nothing was changed.",
  };
  const refuse = (kind: InitErrorKind): never => {
    const refusal = new SyncInitError(kind, refusalMessages[kind]);
    state.refusal = refusal;
    throw refusal;
  };

  // The boot decision table (docs/local-first/sync.md, "Identity at boot").
  // Runs with the schema in place; every refusal happens before any write.
  const resolveIdentity = async (): Promise<LocalFirstIdentity> => {
    const marker = store.ownerMarker();
    const external = externalCredential();
    if (external !== undefined) {
      const identity = await tryDeriveIdentity(external);
      if (!identity) return refuse("invalidExternalCredential");
      if (marker.owner !== null && marker.owner !== identity.ownerId) {
        return refuse("credentialOwnerMismatch");
      }
      store.setOwnerMarker(identity.ownerId);
      return identity;
    }
    const stored = await deps.secureStorage.getItem(mnemonicKey);
    if (!stored) {
      if (marker.owner !== null || store.holdsOwnerData()) {
        return refuse("missingStoredCredential");
      }
      // First run. Credential before marker: a stop between them boots this
      // credential over an empty, unmarked database, which adopts it.
      const fresh = await deriveIdentity(createMnemonic());
      await deps.secureStorage.setItem(mnemonicKey, fresh.recoveryKey);
      store.setOwnerMarker(fresh.ownerId);
      return fresh;
    }
    const identity = await tryDeriveIdentity(stored);
    if (!identity) return refuse("invalidStoredCredential");
    if (marker.owner !== identity.ownerId) {
      if (marker.replacing === identity.ownerId) {
        // Restore, reset or import stopped after saving the credential and
        // before replacing the rows. The user confirmed that replacement;
        // finish it rather than run the new owner over the old owner's rows
        // and delivery state. An interrupted import is re-run by the user.
        store.replaceWithEmpty(identity.ownerId);
      } else if (marker.rekeying === identity.ownerId) {
        // A re-key stopped after saving the credential. Its reset already
        // ran; repeat it to drop anything a pass wrote around the crash.
        store.resetOwnerSyncState();
      } else if (marker.owner !== null) {
        return refuse("credentialOwnerMismatch");
      }
    }
    store.setOwnerMarker(identity.ownerId);
    // Persist the protocol-normalized spelling (trimmed native key or
    // normalized mnemonic) so every later boot sees one canonical value.
    if (stored !== identity.recoveryKey) {
      await deps.secureStorage.setItem(mnemonicKey, identity.recoveryKey);
    }
    return identity;
  };

  const adopt = (identity: LocalFirstIdentity): void => {
    state.identity = identity;
    state.appOwnerValue = appOwnerFromIdentity(identity);
    state.appOwnerPromise = Promise.resolve(state.appOwnerValue);
  };

  // Switch to a different owner (restore an existing key/phrase, or reset to a
  // fresh one): persist the credential, wipe local data, adopt the new identity,
  // and re-point the cached appOwner promise. Callers handle reload (and any
  // post-switch sync) themselves. The `replacing` marker lets a boot after a
  // stop between the credential write and the wipe finish the wipe. Under
  // externalAppOwner the next boot reads the app's credential, not this one,
  // so the emptied database is left unmarked for that boot to claim.
  const switchOwner = async (derived: LocalFirstIdentity): Promise<void> => {
    const external = config.externalAppOwner != null;
    if (!external) store.markOwnerSwitch("replacing", derived.ownerId);
    try {
      await deps.secureStorage.setItem(mnemonicKey, derived.recoveryKey);
    } catch (caught) {
      store.clearOwnerSwitch();
      throw caught;
    }
    store.replaceWithEmpty(external ? null : derived.ownerId);
    adopt(derived);
    queryCache.refreshQueries(Object.keys(schema));
    await leaveRefusal();
  };

  // close() can run before init finishes, so init checks `closed` before it
  // attaches anything long-lived.
  let closed = false;
  let removeActivityListeners: (() => void) | null = null;
  const close = (): void => {
    closed = true;
    relay.close();
    removeActivityListeners?.();
    removeActivityListeners = null;
  };

  // Background work a booted engine runs: the first sync, polling, a pending
  // re-key close, and the web focus/online listeners. A refused boot skips it
  // until a recovery call adopts an owner.
  const startBackground = (): void => {
    if (closed) return;
    if (state.transports.length > 0) {
      void relay.sync().catch(() => undefined);
      relay.startPolling();
      // Finish a re-key's close that a crash or an unreachable relay left
      // pending. Explicit-only mode leaves that to the app.
      if (config.autoSync !== false) {
        void closePreviousAppOwner().catch(() => undefined);
      }
    }
    // Sync promptly when the app regains focus / connectivity (web).
    const target = globalThis as unknown as {
      addEventListener?: (t: string, cb: () => void) => void;
      removeEventListener?: (t: string, cb: () => void) => void;
    };
    if (typeof target.addEventListener === "function") {
      const onActive = () => {
        if (state.transports.length > 0)
          void relay.sync().catch(() => undefined);
      };
      const events = ["online", "focus", "visibilitychange"];
      for (const event of events) target.addEventListener(event, onActive);
      removeActivityListeners = () => {
        for (const event of events)
          target.removeEventListener?.(event, onActive);
      };
    }
  };

  // A recovery call adopted an owner on a refused engine: finish the boot it
  // skipped. `ready` stays rejected; everything else now works.
  const leaveRefusal = async (): Promise<void> => {
    if (!state.refusal) return;
    state.refusal = null;
    state.setError(null);
    await relay.replayDeferredAtBoot();
    queryCache.refreshQueries(Object.keys(schema));
    startBackground();
  };

  const init = async (): Promise<void> => {
    try {
      // The identity decision reads the database (its owner marker), so the
      // schema is created first. Assignment + ensureSchema are synchronous
      // and adjacent, so no query can run against missing tables; writes
      // wait for `schemaReady`, set only once the identity is settled.
      const sqlite = await deps.createSqliteDriver(config.name);
      state.driver = sqlite;
      store.ensureSchema();
      // A fresh device id every boot, never persisted. A persisted id is
      // cloned by device backups and phone migrations, and two clones stamping
      // the same millis+counter mint the same event id — which relays dedupe,
      // silently dropping one edit. The id only breaks HLC ties; the persisted
      // high-water mark keeps this boot's stamps above the last one's.
      // Installs still hold the legacy `<name>:deviceId` item; it is left in
      // place so a downgrade keeps working.
      const bytes = new Uint8Array(8);
      globalThis.crypto.getRandomValues(bytes);
      state.deviceId = base64UrlEncode(bytes);
      let identity: LocalFirstIdentity | null = null;
      try {
        identity = await resolveIdentity();
      } catch (caught) {
        if (!(caught instanceof SyncInitError)) throw caught;
      }
      // Seed the HLC clock from its persisted high-water mark BEFORE replaying
      // deferred events. Replay calls clock.observeHlc, which compares against
      // — and can persist — state.hlcTime; if that is still 0, a replayed
      // event's lower millis regresses the mark below its true value, and later
      // local writes then mint HLCs that sort below edits already applied (a
      // silent lost update under LWW). Seeding first keeps the mark monotonic.
      ({ time: state.hlcTime, counter: state.hlcCounter } =
        store.clockHighWaterMark());
      if (!identity) {
        // Refused: local rows stay readable for an "export what you can"
        // screen; nothing is replayed, written or synced.
        state.schemaReady = true;
        queryCache.refreshQueries(Object.keys(schema));
        throw state.refusal;
      }
      // Not `adopt`: the `appOwner` getter may already hold a promise of this
      // boot's owner, and React's `use()` needs that reference kept.
      state.identity = identity;
      state.appOwnerValue = appOwnerFromIdentity(identity);
      await relay.replayDeferredAtBoot();
      state.schemaReady = true;
      // hydrate any active queries created before init finished
      queryCache.refreshQueries(Object.keys(schema));
      startBackground();
    } catch (caught) {
      state.setError({
        type: "InitError",
        message: caught instanceof Error ? caught.message : String(caught),
        ...(caught instanceof SyncInitError ? { kind: caught.kind } : {}),
      });
      throw caught;
    }
  };

  // Under externalAppOwner the next boot reads the app's credential, so no
  // credential this engine stores can resolve a refusal; only the app can.
  const assertRecoverableHere = (): void => {
    if (config.externalAppOwner != null) {
      throw new Error(
        "This app supplies its own owner (externalAppOwner); supply the owner this data belongs to, or call rekeyAppOwner() to move the data to the supplied owner. Nothing was changed.",
      );
    }
  };

  const restoreAppOwner = async (
    recoveryKey: string,
    options: { force?: boolean } | undefined,
    reloadApp: () => void,
  ): Promise<void> => {
    const restored = await requireIdentity(
      recoveryKey,
      "Invalid recovery key or phrase.",
    );
    if (state.refusal) {
      assertRecoverableHere();
      // Boot refused, and this is the credential of the owner whose rows the
      // database holds: nothing to wipe or verify. Its outbox, cursors and
      // delivery state are that owner's, so sync simply resumes.
      if (restored.ownerId === store.ownerMarker().owner) {
        await deps.secureStorage.setItem(mnemonicKey, restored.recoveryKey);
        store.setOwnerMarker(restored.ownerId);
        adopt(restored);
        await leaveRefusal();
        reloadApp();
        return;
      }
    }
    // Safety: don't destroy local data unless the relay confirms this owner
    // actually has a backup. A valid-but-wrong credential derives a different,
    // empty owner; without this check, restore would wipe everything and
    // restore nothing, with no way back. `force` overrides (intentional new
    // owner). If there are no relays configured we can't verify -> refuse unless
    // forced.
    if (!options?.force) {
      const bases = relay.relayBaseUrls();
      if (bases.length === 0) {
        throw new Error(
          "No sync relay is configured. Nothing was changed.",
        );
      }

      let hasBackup = false;
      let verifiedRelayCount = 0;
      let retired = false;
      for (const base of bases) {
        const controller = new AbortController();
        let timeoutId: ReturnType<typeof setTimeout> | undefined;
        try {
          const url = new URL(`${base}/v1/events`);
          url.searchParams.set("ownerId", restored.ownerId);
          url.searchParams.set("after", "");
          url.searchParams.set("limit", "1");
          const timeout = new Promise<never>((_, reject) => {
            timeoutId = setTimeout(() => {
              controller.abort();
              reject(new Error("Relay verification timed out."));
            }, 10_000);
          });
          const res = await Promise.race([
            fetchImpl(url.toString(), {
              headers: { Authorization: `Bearer ${restored.relayAuth}` },
              signal: controller.signal,
            }),
            timeout,
          ]);
          // 410: the owner was closed on purpose (POST /v1/owner/close), most
          // likely because this credential leaked. Never adopt it.
          if (res.status === 410) retired = true;
          if (res.ok) {
            const b = (await res.json()) as { events?: unknown[] };
            if (Array.isArray(b.events)) {
              verifiedRelayCount += 1;
            }
            if (Array.isArray(b.events) && b.events.length > 0) {
              hasBackup = true;
              break;
            }
          }
        } catch {
          // Try the next configured relay. We distinguish a verified empty
          // owner from an unavailable service below.
        } finally {
          if (timeoutId !== undefined) clearTimeout(timeoutId);
        }
      }
      if (!hasBackup) {
        if (retired) {
          throw new Error(
            "This recovery key or phrase was retired and its data deleted from the sync service. Nothing was changed.",
          );
        }
        if (verifiedRelayCount === 0) {
          throw new Error(
            "The sync service could not be reached to verify this recovery key or phrase. Nothing was changed.",
          );
        }
        throw new Error(
          "No backup found for this recovery key or phrase. Nothing was changed.",
        );
      }
    }
    // Verified (or forced): switch owners (reuse the identity already derived
    // above), then sync and reload so the engine reboots with the restored owner
    // and pulls fresh. The soft switch also covers platforms without a hard
    // reload (RN); on web the reload supersedes it.
    await switchOwner(restored);
    if (state.transports.length > 0) void relay.sync().catch(() => undefined);
    reloadApp();
  };

  const resetAppOwner = async (
    options: { force?: boolean } | undefined,
    reloadApp: () => void,
  ): Promise<void> => {
    // Reset is strictly more destructive than restore: it wipes local data AND
    // adopts an owner nothing has ever synced, so there is no relay to pull the
    // data back from. It gets at least restoreAppOwner's care. Each refusal
    // names its own condition so the app can offer the matching next step
    // (wait for sync vs. exportDatabase first) rather than one vague warning.
    if (state.refusal) assertRecoverableHere();
    if (!options?.force) {
      if (state.refusal) {
        // No identity, so no relay can be asked whether it holds this data.
        throw new Error(
          "This device's data can't be confirmed as backed up while boot refuses its recovery key. Back up your data first. Nothing was changed.",
        );
      }
      const pending = store.pendingOutboxCount();
      if (pending > 0) {
        throw new Error(
          `${pending} change(s) haven't reached a sync relay yet. ` +
            "Back up your data first, or wait for sync to finish. " +
            "Nothing was changed.",
        );
      }
      if (relay.relayBaseUrls().length === 0) {
        throw new Error(
          "No sync relay is configured, so this data exists only on this " +
            "device. Back up your data first. Nothing was changed.",
        );
      }
      // `events > 0` (not merely `reachable`) is the check that matters: a
      // relay that answers but holds nothing for this owner is no safer than an
      // unreachable one.
      const statuses = await relay.getRelayStatuses();
      if (!statuses.some((status) => status.reachable)) {
        throw new Error(
          "The sync service could not be reached, so this data can't be " +
            "confirmed as backed up. Back up your data first. " +
            "Nothing was changed.",
        );
      }
      if (!statuses.some((status) => (status.events ?? 0) > 0)) {
        throw new Error(
          "No sync relay holds a copy of this data yet. Back up your data " +
            "first. Nothing was changed.",
        );
      }
    }
    const mnemonic = createMnemonic();
    await switchOwner(await deriveIdentity(mnemonic));
    reloadApp();
  };

  // Close the owner a re-key moved away from, on every configured relay that
  // already holds the new owner's copy. The old credential sits in secure
  // storage under `retiringKey` until then, so a crash, an unreachable relay
  // or a relay still uploading only delays the close; this runs again at boot
  // and whenever the app calls it.
  const closePreviousAppOwner = async (): Promise<OwnerCloseResult[]> => {
    const current = state.identity;
    const retiring = await tryDeriveIdentity(
      await deps.secureStorage.getItem(retiringKey),
    );
    if (!current || !retiring) return [];
    // A re-key that stopped before its new credential was persisted leaves the
    // retiring credential naming the owner this device still uses (as does
    // restoring the old phrase later). Closing that would retire live data.
    if (retiring.ownerId === current.ownerId) {
      await deps.secureStorage.removeItem(retiringKey);
      return [];
    }
    // Land the re-seed first; the per-relay check below is what gates the close.
    await relay.syncNow().catch(() => undefined);
    if (state.identity !== current) return [];
    const results: OwnerCloseResult[] = [];
    for (const url of relay.relayBaseUrls()) {
      if (!store.relayCaughtUp(url)) {
        results.push({ url, outcome: "pending" });
        continue;
      }
      try {
        const res = await fetchImpl(`${url}/v1/owner/close`, {
          method: "POST",
          headers: {
            Authorization: `Bearer ${retiring.relayAuth}`,
            "Content-Type": "application/json",
          },
          body: JSON.stringify({ ownerId: retiring.ownerId }),
        });
        // 410: already closed — by an earlier attempt, or by whoever else holds
        // the leaked token. Either way the old data is gone from this relay.
        if (res.ok || res.status === 410) results.push({ url, outcome: "closed" });
        else if (res.status === 404) results.push({ url, outcome: "notFound" });
        else {
          results.push({ url, outcome: "failed", message: `close failed: ${res.status}` });
        }
      } catch (caught) {
        results.push({
          url,
          outcome: "failed",
          message: caught instanceof Error ? caught.message : String(caught),
        });
      }
    }
    // With no relay configured nothing could be closed yet; keep the
    // credential for when one is.
    if (
      results.length > 0 &&
      results.every((r) => r.outcome === "closed" || r.outcome === "notFound")
    ) {
      await deps.secureStorage.removeItem(retiringKey);
    }
    return results;
  };

  // Move the current data to a new owner. Secure storage and SQLite cannot
  // share a transaction, so the order below is what makes every crash point
  // recover (docs/local-first/sync.md, "Re-keying"):
  //   1. retiring credential stored  -> boot as the old owner; it names the
  //      current owner, so closePreviousAppOwner drops it.
  //   2. delivery state reset        -> boot as the old owner with every relay
  //      re-seeded under it (deduped by the relays). Re-key simply did not happen.
  //   3. new credential stored       -> boot as the new owner on an already
  //      reset database: the backfill re-seeds the new owner, and the pending
  //      close runs once each relay has caught up.
  //
  // From a refused boot the old credential is gone, so this is the way to keep
  // the rows under a new owner: the same steps without the retiring credential
  // or the close. The `rekeying` marker, written before the credential, is
  // what lets boot after step 3 accept the new credential over rows the
  // owner marker still assigns to the old owner.
  const rekeyAppOwner = async (
    options: { recoveryKey?: string; closeOldOwner?: boolean } | undefined,
  ): Promise<RekeyResult> => {
    const previous = state.identity;
    const refused = state.refusal;
    if (!previous && !refused) {
      throw new Error("The recovery key isn't ready yet. Try again in a moment.");
    }
    const previousOwnerId = previous?.ownerId ?? store.ownerMarker().owner;
    if (config.externalAppOwner) {
      // The next boot reads the app's credential, not one stored here. The one
      // re-key that works is moving refused rows to the owner the app supplies.
      const external =
        refused?.kind === "credentialOwnerMismatch"
          ? await tryDeriveIdentity(externalCredential())
          : null;
      if (!external) {
        throw new Error(
          "This app supplies its own owner (externalAppOwner); re-key it there. Nothing was changed.",
        );
      }
      if (
        options?.recoveryKey !== undefined &&
        (await requireIdentity(options.recoveryKey, "Invalid recovery key or phrase."))
          .ownerId !== external.ownerId
      ) {
        throw new Error(
          "Under externalAppOwner the data can only move to the owner the app supplies. Nothing was changed.",
        );
      }
      // No credential write, so no crash window: a stop before the marker
      // boots refused again, and this call can simply be repeated.
      store.resetOwnerSyncState();
      store.setOwnerMarker(external.ownerId);
      adopt(external);
      await leaveRefusal();
      return { owner: state.appOwnerValue!, previousOwnerId, closed: [] };
    }
    const next =
      options?.recoveryKey !== undefined
        ? await requireIdentity(options.recoveryKey, "Invalid recovery key or phrase.")
        : await deriveIdentity(createMnemonic());
    if (next.ownerId === previousOwnerId) {
      throw new Error(
        refused
          ? "That recovery key or phrase belongs to this data; restore it with restoreAppOwner() instead. Nothing was changed."
          : "That is the current recovery key or phrase. Nothing was changed.",
      );
    }
    // Refused: there is no old credential to retire or close with.
    const closeOldOwner = previous !== null && options?.closeOldOwner !== false;
    if (previous && closeOldOwner) {
      // One slot: overwriting it would leave the earlier leaked owner open.
      const pending = await tryDeriveIdentity(
        await deps.secureStorage.getItem(retiringKey),
      );
      if (pending && pending.ownerId !== previous.ownerId) {
        throw new Error(
          "An earlier re-key is still closing the previous owner. Run closePreviousAppOwner() first. Nothing was changed.",
        );
      }
      await deps.secureStorage.setItem(retiringKey, previous.recoveryKey);
    }
    // No pass may seal, push or record delivery while the database and the
    // stored credential disagree: an identity-less engine skips all three, and
    // an in-flight request drops its result once the identity has moved.
    state.identity = null;
    try {
      store.markOwnerSwitch("rekeying", next.ownerId);
      store.resetOwnerSyncState();
      await deps.secureStorage.setItem(mnemonicKey, next.recoveryKey);
    } catch (caught) {
      // A fresh object, not `previous`: a pass whose request was in flight
      // across the reset still holds `previous`, and with it back in place its
      // late delivery record would land on the reset outbox. The push cursor it
      // writes then tells the backfill the relay is seeded, and the edits the
      // reset took out of the outbox never reach it.
      state.identity = previous ? { ...previous } : null;
      store.clearOwnerSwitch();
      if (closeOldOwner) {
        await Promise.resolve(deps.secureStorage.removeItem(retiringKey)).catch(
          () => undefined,
        );
      }
      throw caught;
    }
    // Again, now in the same turn as the swap: drops whatever a pass that was
    // already running wrote under the old owner while the credential was saved.
    store.resetOwnerSyncState();
    store.setOwnerMarker(next.ownerId);
    adopt(next);
    await leaveRefusal();
    let closed: OwnerCloseResult[] = [];
    if (closeOldOwner) closed = await closePreviousAppOwner();
    else void relay.sync().catch(() => undefined);
    return { owner: state.appOwnerValue!, previousOwnerId, closed };
  };

  const kdf = deps.deriveKeyFromPassphrase;

  // Build an encrypted, portable snapshot of the whole database (every table +
  // the recovery key/phrase + sync cursors). Returns the envelope; file I/O
  // (download / share sheet) stays with the caller. Default keying derives the
  // file key from the owner's recovery credential; `passphrase` opts into the
  // separate-secret mode instead.
  const exportDatabase = async (options?: {
    passphrase?: string;
  }): Promise<EncryptedEnvelopeV1> => {
    // A snapshot carries the owner's credential; a refused boot has none.
    if (state.refusal) throw state.refusal;
    const owner = state.appOwnerValue;
    if (!owner?.recoveryKey) {
      throw new Error(
        "The recovery key isn't ready yet. Try again in a moment.",
      );
    }
    const json = JSON.stringify(
      store.exportSnapshot(owner.recoveryKey, owner.mnemonic),
    );
    if (options?.passphrase) {
      return encryptStringWithPassphrase(options.passphrase, json, { kdf });
    }
    const keyBytes = await deriveBackupKeyBytes(owner.recoveryKey);
    return encryptStringWithKey(keyBytes, json, { ownerId: owner.id });
  };

  const isDbSnapshot = (value: unknown): value is DbSnapshot => {
    if (!value || typeof value !== "object") return false;
    const s = value as Partial<DbSnapshot>;
    const recoveryKeyIsValid =
      s.recoveryKey === undefined || typeof s.recoveryKey === "string";
    const mnemonicIsValid =
      s.mnemonic === undefined || typeof s.mnemonic === "string";
    return (
      s.format === "simplysync-db-snapshot" &&
      s.version === 1 &&
      typeof s.exportedAt === "string" &&
      recoveryKeyIsValid &&
      mnemonicIsValid &&
      (typeof s.recoveryKey === "string" || typeof s.mnemonic === "string") &&
      typeof s.tables === "object" &&
      s.tables !== null &&
      !Array.isArray(s.tables) &&
      typeof s.meta === "object" &&
      s.meta !== null &&
      !Array.isArray(s.meta)
    );
  };

  // Adopt the backup's identity and replace all local data with the snapshot,
  // then reload. The encrypted file proves ownership, so — unlike
  // restoreAppOwner — no relay is consulted. Ordering (persist credential ->
  // wipe + write rows + restore meta -> swap identity -> reload) means there's
  // no post-reload re-import dance: the data is already in place.
  const restoreSnapshot = async (
    snapshot: DbSnapshot,
    reloadApp: () => void,
  ): Promise<void> => {
    const recoveryKey = snapshot.recoveryKey ?? snapshot.mnemonic;
    if (!recoveryKey) {
      throw new Error("Backup contains no recovery key or phrase.");
    }
    const derived = await requireIdentity(
      recoveryKey,
      "Backup contains an invalid recovery key or phrase.",
    );
    // New phrase-backed snapshots carry both fields so older engines can still
    // read them. Reject a malformed snapshot that makes the two disagree.
    if (snapshot.recoveryKey && snapshot.mnemonic) {
      const legacyIdentity = await requireIdentity(
        snapshot.mnemonic,
        "Backup contains an invalid recovery key or phrase.",
      );
      if (legacyIdentity.ownerId !== derived.ownerId) {
        throw new Error("Backup contains conflicting recovery credentials.");
      }
    }
    const external = config.externalAppOwner != null;
    if (external) {
      // The next boot reads the app's credential; another owner's rows under
      // it would be refused there, or worse, adopted.
      const supplied = await tryDeriveIdentity(externalCredential());
      if (supplied?.ownerId !== derived.ownerId) {
        throw new Error(
          "This app supplies its own owner (externalAppOwner); only a backup of that owner can be imported. Nothing was changed.",
        );
      }
    }
    // Preflight every known row before changing the secure owner credential.
    // The subsequent SQLite replacement is transactional, but secure storage
    // is not part of that transaction.
    store.validateSnapshot(snapshot);
    const previousRecoveryKey = await deps.secureStorage.getItem(mnemonicKey);
    try {
      // A boot after a stop between the credential write and the replacement
      // finds this marker and empties the database rather than running the
      // backup's owner over the previous rows (re-running the import
      // completes it). Not under externalAppOwner: boot ignores it there.
      if (!external) store.markOwnerSwitch("replacing", derived.ownerId);
      await deps.secureStorage.setItem(mnemonicKey, derived.recoveryKey);
      store.importSnapshot(snapshot, derived.ownerId);
    } catch (restoreError) {
      // SQLite rolls a failed import back, but secure storage is outside that
      // transaction. Compensate it so a late constraint/I/O failure cannot
      // leave the next launch pointing at a different owner than this database.
      // A crash before this runs still can; credential-first is the safer side
      // of that window. The reverse order would boot the previous owner over
      // the imported rows, and with no push:/backfill: metadata its relay
      // backfill would upload them under the wrong owner.
      try {
        if (previousRecoveryKey === null) {
          await deps.secureStorage.removeItem(mnemonicKey);
        } else {
          await deps.secureStorage.setItem(mnemonicKey, previousRecoveryKey);
        }
      } catch (credentialError) {
        throw new Error(
          `Snapshot restore failed and the previous recovery credential could not be restored: ${String(credentialError)} (restore error: ${String(restoreError)})`,
        );
      }
      store.clearOwnerSwitch();
      throw restoreError;
    }
    adopt(derived);
    // Re-seed the in-memory HLC high-water mark from the restored metadata so
    // the clock stays monotonic (see createClock).
    ({ time: state.hlcTime, counter: state.hlcCounter } =
      store.clockHighWaterMark());
    queryCache.refreshQueries(Object.keys(schema));
    await leaveRefusal();
    if (state.transports.length > 0) void relay.sync().catch(() => undefined);
    reloadApp();
  };

  const importDatabase = async (
    envelope: EncryptedEnvelopeV1 | string,
    options:
      | {
          passphrase?: string;
          recoveryKey?: string;
          recoveryPhrase?: string;
        }
      | undefined,
    reloadApp: () => void,
  ): Promise<void> => {
    let parsed: unknown = envelope;
    if (typeof parsed === "string") {
      try {
        parsed = JSON.parse(parsed);
      } catch {
        throw new InvalidBackupEnvelopeError();
      }
    }
    if (!isEncryptedEnvelope(parsed)) {
      throw new InvalidBackupEnvelopeError();
    }

    let json: string;
    if (parsed.keying === "passphrase") {
      if (!options?.passphrase) {
        throw new Error("This backup is passphrase-protected.");
      }
      json = await decryptStringWithPassphrase(options.passphrase, parsed, {
        kdf,
      });
    } else {
      const recoveryKey =
        options?.recoveryKey ??
        options?.recoveryPhrase ??
        state.appOwnerValue?.recoveryKey;
      if (!recoveryKey) {
        throw new Error("This backup needs its recovery key or phrase to restore.");
      }
      // Reject a wrong credential up front (clearer than a generic decrypt failure).
      const derived = await requireIdentity(
        recoveryKey,
        "Invalid recovery key or phrase.",
      );
      if (derived.ownerId !== parsed.ownerId) {
        throw new Error("This backup belongs to a different recovery key or phrase.");
      }
      const keyBytes = await deriveBackupKeyBytes(derived.recoveryKey);
      json = await decryptStringWithKey(keyBytes, parsed);
    }

    let body: unknown;
    try {
      body = JSON.parse(json);
    } catch {
      throw new InvalidBackupEnvelopeError("Backup contents are corrupted.");
    }
    if (!isDbSnapshot(body)) {
      throw new InvalidBackupEnvelopeError(
        "Backup contents are not recognized.",
      );
    }
    await restoreSnapshot(body, reloadApp);
  };

  return {
    init,
    close,
    restoreAppOwner,
    resetAppOwner,
    rekeyAppOwner,
    closePreviousAppOwner,
    exportDatabase,
    importDatabase,
  };
}
