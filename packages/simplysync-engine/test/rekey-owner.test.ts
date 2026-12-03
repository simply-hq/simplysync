// rekeyAppOwner: move the local data to a new owner, re-seed every relay under
// it, and close the old owner. The relay here is owner-aware (TOFU auth,
// owner-mismatch refusal, close -> 410) because that is the behaviour re-key
// depends on; the single-log fakeRelay in ./support cannot tell owners apart.
import { describe, expect, test } from "bun:test";
import { Database } from "bun:sqlite";
import {
  createHlc,
  createMnemonic,
  decryptEnvelope,
  encryptPayload,
  deriveIdentity,
  type SyncEnvelope,
} from "@simplysync/protocol";

import {
  createSync,
  id,
  NonEmptyString,
  type SecureStorage,
} from "../src/index";
import { memoryDriver, memoryStorage, settle } from "./support";

const schema = { note: { id: id("Note"), body: NonEmptyString } };
const NAME = "rekey";
const MNEMONIC = `${NAME}:mnemonic`;
const RETIRING = `${NAME}:retiringOwner`;

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status });

interface Owner {
  token: string;
  events: SyncEnvelope[];
  closed: boolean;
}

function ownerRelay(host: string) {
  const owners = new Map<string, Owner>();
  const closeCalls: string[] = [];
  let offline = false;
  // When set, the next push lands but its response waits on it.
  let pushHold: { reached: () => void; released: Promise<void> } | null = null;
  const handle = async (url: URL, init?: RequestInit): Promise<Response> => {
    if (offline) throw new TypeError("fetch failed");
    const token = new Headers(init?.headers).get("authorization")?.slice(7) ?? "";
    const body =
      init?.method === "POST" ? (JSON.parse(String(init.body)) as Record<string, unknown>) : {};
    const ownerId = String(body.ownerId ?? url.searchParams.get("ownerId") ?? "");
    let owner = owners.get(ownerId);
    if (owner && owner.token !== token) return json({ error: "Unauthorized" }, 401);
    if (url.pathname === "/v1/owner/close") {
      closeCalls.push(ownerId);
      if (!owner) return json({ error: "Unknown owner" }, 404);
      const deletedEvents = owner.events.length;
      owner.events = [];
      owner.closed = true;
      return json({ closed: true, deletedEvents, deletedBlobs: 0 });
    }
    if (owner?.closed) return json({ error: "Owner closed" }, 410);
    if (url.pathname !== "/v1/events") return json({ error: "Not found" }, 404);
    if (init?.method === "POST") {
      const events = body.events as SyncEnvelope[];
      if (events.some((e) => e.ownerId !== ownerId)) {
        return json({ error: "Event owner mismatch" }, 400);
      }
      if (!owner) {
        owner = { token, events: [], closed: false };
        owners.set(ownerId, owner);
      }
      for (const e of events) {
        if (!owner.events.some((x) => x.eventId === e.eventId)) owner.events.push(e);
      }
      const hold = pushHold;
      if (hold) {
        pushHold = null;
        hold.reached();
        await hold.released;
      }
      return json({ accepted: events.length, duplicate: 0 });
    }
    if (!owner) return json({ error: "Unknown owner" }, 404);
    const after = Number(url.searchParams.get("after") ?? "0") || 0;
    const slice = owner.events.slice(after);
    return json({ events: slice, nextCursor: String(after + slice.length) });
  };
  return {
    url: `http://${host}`,
    host,
    owners,
    closeCalls,
    handle,
    setOffline: (value: boolean) => {
      offline = value;
    },
    holdNextPush: () => {
      let reached!: () => void;
      let release!: () => void;
      const blocked = new Promise<void>((resolve) => {
        reached = resolve;
      });
      const released = new Promise<void>((resolve) => {
        release = resolve;
      });
      pushHold = { reached, released };
      return { blocked, release };
    },
  };
}
type Relay = ReturnType<typeof ownerRelay>;

const network = (...relays: Relay[]): typeof fetch =>
  (async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = new URL(String(input));
    const relay = relays.find((r) => r.host === url.host);
    if (!relay) throw new TypeError("fetch failed");
    return relay.handle(url, init);
  }) as typeof fetch;

function device(
  relays: Relay[],
  options: { db?: Database; storage?: SecureStorage; phrase?: string } = {},
) {
  const db = options.db ?? new Database(":memory:");
  const storage =
    options.storage ??
    memoryStorage(options.phrase ? { [MNEMONIC]: options.phrase } : {});
  const engine = createSync({
    createSqliteDriver: () => memoryDriver(db).driver,
    secureStorage: storage,
    fetch: network(...relays),
  })(schema, {
    name: NAME,
    transports: relays.map((r) => ({ url: r.url })),
    syncIntervalMs: 3_600_000,
  });
  return { engine, db, storage };
}

const allNotes = (engine: ReturnType<typeof device>["engine"]) =>
  engine.loadQuery(
    engine.createQuery(
      (db) => db.selectFrom("note").selectAll().orderBy("id"),
      { includeDeleted: true },
    ),
  );

async function until(check: () => boolean | Promise<boolean>): Promise<void> {
  for (let i = 0; i < 500; i++) {
    if (await check()) return;
    await new Promise((resolve) => setTimeout(resolve, 2));
  }
  throw new Error("condition never held");
}

// A secure storage whose write of `key` never returns — the process "dies"
// there. `persist` says whether the value lands before the hang.
function dyingStorage(phrase: string, key: string, persist: boolean) {
  const inner = memoryStorage({ [MNEMONIC]: phrase });
  let reached!: () => void;
  const died = new Promise<void>((resolve) => {
    reached = resolve;
  });
  let armed = true;
  const storage: SecureStorage = {
    getItem: (k) => inner.getItem(k),
    setItem: (k, v) => {
      if (armed && k === key) {
        armed = false;
        if (persist) void inner.setItem(k, v);
        reached();
        return new Promise<void>(() => undefined);
      }
      return inner.setItem(k, v);
    },
    removeItem: (k) => inner.removeItem(k),
  };
  return { storage, died, inner };
}

/** A device with two live notes and one tombstone, all pushed. */
async function seeded(relays: Relay[], options: Parameters<typeof device>[1] = {}) {
  const d = device(relays, options);
  await d.engine.ready;
  const a = d.engine.insert("note", { body: "alpha" });
  d.engine.insert("note", { body: "beta" });
  const gone = d.engine.insert("note", { body: "gone" });
  if (!a.ok || !gone.ok) throw new Error("insert failed");
  d.engine.delete("note", gone.value.id);
  await d.engine.sync();
  await settle(d.engine);
  return d;
}

describe("rekeyAppOwner", () => {
  test("keeps rows and tombstones, re-seeds the new owner, closes the old one", async () => {
    const relay = ownerRelay("relay.test");
    const { engine, storage } = await seeded([relay]);
    const before = await allNotes(engine);
    const oldOwner = (await engine.appOwner)!;
    expect(relay.owners.get(oldOwner.id)?.events.length).toBeGreaterThan(0);

    const result = await engine.rekeyAppOwner();

    expect(result.previousOwnerId).toBe(oldOwner.id);
    expect(result.owner.id).not.toBe(oldOwner.id);
    expect(result.owner.mnemonic?.split(" ")).toHaveLength(12);
    expect((await engine.appOwner)?.id).toBe(result.owner.id);
    expect(await storage.getItem(MNEMONIC)).toBe(result.owner.recoveryKey);
    expect(await allNotes(engine)).toEqual(before);
    expect(before.filter((n) => n.isDeleted === 1)).toHaveLength(1);

    // The relay holds exactly one event per current row under the new owner,
    // sealed with the new owner's key.
    const fresh = await deriveIdentity(result.owner.recoveryKey);
    const events = relay.owners.get(result.owner.id)!.events;
    expect(events.map((e) => e.eventId).sort()).toEqual(
      before.map((n) => n.updatedAt).sort(),
    );
    for (const e of events) {
      const payload = await decryptEnvelope<{ rowId: string; value: { isDeleted: number } }>(fresh, e);
      const row = before.find((n) => n.id === payload.rowId)!;
      expect(payload.value.isDeleted).toBe(row.isDeleted);
    }

    expect(result.closed).toEqual([{ url: relay.url, outcome: "closed" }]);
    expect(relay.owners.get(oldOwner.id)).toMatchObject({ closed: true, events: [] });
    expect(await storage.getItem(RETIRING)).toBeNull();
    engine.close();
  });

  test("a second device restoring the new phrase converges; an old-phrase device gets 410", async () => {
    const relay = ownerRelay("relay.test");
    const a = await seeded([relay]);
    const oldPhrase = (await a.engine.appOwner)!.recoveryKey;
    const stale = device([relay], { phrase: oldPhrase });
    await stale.engine.ready;
    await stale.engine.sync();
    expect(await allNotes(stale.engine)).toHaveLength(3);

    const { owner } = await a.engine.rekeyAppOwner();

    await stale.engine.sync();
    expect(stale.engine.getSyncState()).toMatchObject({
      type: "SyncStateIsNotSynced",
      terminal: true,
      status: 410,
    });

    const b = device([relay]);
    await b.engine.ready;
    await b.engine.restoreAppOwner(owner.recoveryKey);
    await b.engine.sync();
    expect((await b.engine.appOwner)?.id).toBe(owner.id);
    expect(await allNotes(b.engine)).toEqual(await allNotes(a.engine));

    // And edits keep flowing between the two re-keyed devices.
    b.engine.insert("note", { body: "after rekey" });
    await b.engine.sync();
    await a.engine.sync();
    expect((await allNotes(a.engine)).map((n) => n.body)).toContain("after rekey");
    for (const e of [a, b, stale]) e.engine.close();
  });

  test("another device keeps its unsent edit by re-keying to the same new phrase", async () => {
    const relay = ownerRelay("relay.test");
    const a = await seeded([relay]);
    const other = device([relay], { phrase: (await a.engine.appOwner)!.recoveryKey });
    await other.engine.ready;
    await other.engine.sync();
    // Edited while A re-keys and closes the old owner: it can never reach it.
    relay.setOffline(true);
    other.engine.insert("note", { body: "made during the re-key" });
    relay.setOffline(false);
    const { owner } = await a.engine.rekeyAppOwner();

    const joined = await other.engine.rekeyAppOwner({ recoveryKey: owner.recoveryKey });

    expect(joined.owner.id).toBe(owner.id);
    expect(joined.closed).toEqual([{ url: relay.url, outcome: "closed" }]);
    await a.engine.sync();
    expect(await allNotes(a.engine)).toEqual(await allNotes(other.engine));
    expect((await allNotes(a.engine)).map((n) => n.body)).toContain("made during the re-key");
    a.engine.close();
    other.engine.close();
  });

  test("unsent changes made offline reach the new owner", async () => {
    const relay = ownerRelay("relay.test");
    const { engine } = await seeded([relay]);
    const oldId = (await engine.appOwner)!.id;
    relay.setOffline(true);
    const pending = engine.insert("note", { body: "never pushed" });
    if (!pending.ok) throw new Error("insert failed");
    const alpha = (await allNotes(engine)).find((n) => n.body === "alpha")!;
    engine.update("note", { id: alpha.id, body: "edited offline" });
    await engine.sync();
    expect(engine.getPendingOutboxCount()).toBe(2);
    relay.setOffline(false);

    const { owner } = await engine.rekeyAppOwner();

    const rows = await allNotes(engine);
    expect(rows.map((n) => n.body)).toEqual(
      expect.arrayContaining(["never pushed", "edited offline"]),
    );
    expect(relay.owners.get(owner.id)!.events.map((e) => e.eventId).sort()).toEqual(
      rows.map((n) => n.updatedAt).sort(),
    );
    expect(engine.getPendingOutboxCount()).toBe(0);
    expect(relay.owners.get(oldId)?.closed).toBe(true);
    engine.close();
  });

  test("an unreachable relay leaves its close pending without blocking the switch", async () => {
    const up = ownerRelay("up.test");
    const down = ownerRelay("down.test");
    const { engine, storage } = await seeded([up, down]);
    const oldOwner = (await engine.appOwner)!;
    const before = await allNotes(engine);
    down.setOffline(true);

    const result = await engine.rekeyAppOwner();

    expect((await engine.appOwner)?.id).toBe(result.owner.id);
    expect(await allNotes(engine)).toEqual(before);
    expect(result.closed).toEqual([
      { url: up.url, outcome: "closed" },
      { url: down.url, outcome: "pending" },
    ]);
    // The old owner's copy on the down relay is untouched, and the credential
    // needed to close it is kept.
    expect(down.owners.get(oldOwner.id)?.closed).toBe(false);
    expect(await storage.getItem(RETIRING)).toBe(oldOwner.recoveryKey);

    down.setOffline(false);
    expect(await engine.closePreviousAppOwner()).toEqual([
      { url: up.url, outcome: "closed" },
      { url: down.url, outcome: "closed" },
    ]);
    expect(down.owners.get(result.owner.id)!.events).toHaveLength(before.length);
    expect(down.owners.get(oldOwner.id)?.closed).toBe(true);
    expect(await storage.getItem(RETIRING)).toBeNull();
    expect(await engine.closePreviousAppOwner()).toEqual([]);
    engine.close();
  });

  test("events for tables this build does not know are carried to the new owner", async () => {
    const relay = ownerRelay("relay.test");
    const { engine } = await seeded([relay]);
    const oldOwner = (await engine.appOwner)!;
    // A newer app version on another device wrote to a table this build lacks.
    const eventId = createHlc("newer-device", Date.now(), 0);
    relay.owners.get(oldOwner.id)!.events.push(
      await encryptPayload(
        await deriveIdentity(oldOwner.recoveryKey),
        { eventId, deviceId: "newer-device" },
        { schemaVersion: 1, table: "attachment", op: "upsert", rowId: "a1", hlc: eventId, value: { id: "a1" } },
      ),
    );
    await engine.sync();

    const { owner } = await engine.rekeyAppOwner();

    const carried = relay.owners.get(owner.id)!.events.find((e) => e.eventId === eventId)!;
    const payload = await decryptEnvelope<{ table: string }>(
      await deriveIdentity(owner.recoveryKey),
      carried,
    );
    expect(payload.table).toBe("attachment");
    engine.close();
  });

  test("closeOldOwner: false re-keys without closing anything", async () => {
    const relay = ownerRelay("relay.test");
    const { engine, storage } = await seeded([relay]);
    const oldId = (await engine.appOwner)!.id;

    const result = await engine.rekeyAppOwner({ closeOldOwner: false });
    await engine.sync();

    expect(result.closed).toEqual([]);
    expect(relay.closeCalls).toEqual([]);
    expect(relay.owners.get(oldId)?.closed).toBe(false);
    expect(relay.owners.get(result.owner.id)!.events).toHaveLength(3);
    expect(await storage.getItem(RETIRING)).toBeNull();
    engine.close();
  });

  test("a synced database still refuses tombstone purge after a re-key", async () => {
    // Another device of the old owner may still hold the deleted row and join
    // the new owner keeping it, so the tombstone must stay.
    const relay = ownerRelay("relay.test");
    const { engine } = await seeded([relay]);
    engine.setTransports([]);

    await engine.rekeyAppOwner({ closeOldOwner: false });

    expect(engine.purgeDeleted({ olderThanMs: 0 }).purged).toBe(0);
    expect((await allNotes(engine)).filter((n) => n.isDeleted === 1)).toHaveLength(1);
    engine.close();
  });

  test("a database that never synced still purges after a re-key", async () => {
    const { engine } = device([]);
    await engine.ready;
    const gone = engine.insert("note", { body: "gone" });
    if (!gone.ok) throw new Error("insert failed");
    engine.delete("note", gone.value.id);

    await engine.rekeyAppOwner({ closeOldOwner: false });

    expect(engine.purgeDeleted({ olderThanMs: 0 }).purged).toBe(1);
    expect(await allNotes(engine)).toEqual([]);
    engine.close();
  });

  test("a failed credential write lets no push in flight record delivery on the reset database", async () => {
    const relay = ownerRelay("relay.test");
    const inner = memoryStorage({ [MNEMONIC]: createMnemonic() });
    let keystoreDown = false;
    const storage: SecureStorage = {
      getItem: (k) => inner.getItem(k),
      setItem: (k, v) =>
        keystoreDown && k === MNEMONIC
          ? Promise.reject(new Error("keystore unavailable"))
          : inner.setItem(k, v),
      removeItem: (k) => inner.removeItem(k),
    };
    const { engine } = await seeded([relay], { storage });
    const oldOwner = (await engine.appOwner)!;
    const oldKey = await inner.getItem(MNEMONIC);
    const held = relay.holdNextPush();
    engine.insert("note", { body: "in flight" });
    const pass = engine.sync();
    await held.blocked;
    // Written after that batch was claimed, so it waits in the outbox.
    engine.insert("note", { body: "unsent" });
    keystoreDown = true;
    await expect(engine.rekeyAppOwner()).rejects.toThrow("keystore unavailable");
    keystoreDown = false;
    // The push answers only now, after the reset emptied the outbox.
    // Recording it would vouch for a relay that never got "unsent".
    held.release();
    await pass;
    await engine.sync();
    await settle(engine);

    expect((await engine.appOwner)?.id).toBe(oldOwner.id);
    expect(await inner.getItem(MNEMONIC)).toBe(oldKey);
    expect(await inner.getItem(RETIRING)).toBeNull();
    expect(relay.closeCalls).toEqual([]);
    const notes = await allNotes(engine);
    expect(notes.some((n) => n.body === "unsent")).toBe(true);
    const onRelay = new Set(relay.owners.get(oldOwner.id)!.events.map((e) => e.eventId));
    expect(notes.filter((n) => !onRelay.has(n.updatedAt))).toEqual([]);
  });

  test("refuses without changing anything", async () => {
    const relay = ownerRelay("relay.test");
    const { engine } = await seeded([relay]);
    const current = (await engine.appOwner)!;
    await expect(engine.rekeyAppOwner({ recoveryKey: current.recoveryKey })).rejects.toThrow(
      /current recovery key/,
    );
    await expect(engine.rekeyAppOwner({ recoveryKey: "not a phrase" })).rejects.toThrow(
      /Invalid recovery key/,
    );
    expect((await engine.appOwner)?.id).toBe(current.id);
    expect(relay.closeCalls).toEqual([]);

    // A supplied phrase is adopted as-is.
    const chosen = createMnemonic();
    const { owner } = await engine.rekeyAppOwner({ recoveryKey: chosen });
    expect(owner.recoveryKey).toBe((await deriveIdentity(chosen)).recoveryKey);
    engine.close();
  });
});

const ownerMarker = (db: Database) =>
  (db.prepare(`select key, value from _sync_meta where key like 'owner:%'`).all() as {
    key: string;
    value: string;
  }[]).map((r) => [r.key, r.value]);

describe("rekeyAppOwner crash points", () => {
  // Each test lets the process die at one step, then boots a fresh engine on
  // the same database and secure storage.
  async function crashAt(key: string, persist: boolean) {
    const relay = ownerRelay("relay.test");
    const phrase = createMnemonic();
    const dying = dyingStorage(phrase, key, persist);
    const first = await seeded([relay], { storage: dying.storage });
    const oldOwner = (await first.engine.appOwner)!;
    // One edit sealed under the old owner but never delivered, so the outbox
    // holds an envelope no relay would accept for the new owner.
    relay.setOffline(true);
    first.engine.insert("note", { body: "sealed, unsent" });
    await first.engine.sync();
    relay.setOffline(false);
    const before = await allNotes(first.engine);
    void first.engine.rekeyAppOwner();
    await dying.died;
    first.engine.close();
    const reboot = device([relay], { db: first.db, storage: dying.inner });
    await reboot.engine.ready;
    return { relay, oldOwner, before, reboot, storage: dying.inner };
  }

  test("after the retiring credential is stored: boots as the old owner, closes nothing", async () => {
    const { relay, oldOwner, before, reboot, storage } = await crashAt(RETIRING, true);
    expect((await reboot.engine.appOwner)?.id).toBe(oldOwner.id);
    expect(await allNotes(reboot.engine)).toEqual(before);
    await until(async () => (await storage.getItem(RETIRING)) === null);
    expect(relay.closeCalls).toEqual([]);
    reboot.engine.close();
  });

  test("after the delivery state is reset: boots as the old owner and re-seeds it", async () => {
    const { relay, oldOwner, before, reboot, storage } = await crashAt(MNEMONIC, false);
    expect((await reboot.engine.appOwner)?.id).toBe(oldOwner.id);
    expect(ownerMarker(reboot.db)).toEqual([["owner:id", oldOwner.id]]);
    expect(await allNotes(reboot.engine)).toEqual(before);
    await reboot.engine.sync();
    await until(async () => (await storage.getItem(RETIRING)) === null);
    // Re-seeded under the old owner, deduped by event id; nothing closed.
    expect(relay.owners.get(oldOwner.id)!.events.length).toBe(
      new Set(relay.owners.get(oldOwner.id)!.events.map((e) => e.eventId)).size,
    );
    expect(relay.owners.get(oldOwner.id)?.closed).toBe(false);
    expect(relay.closeCalls).toEqual([]);
    expect(reboot.engine.getSyncState().type).toBe("SyncStateIsSynced");
    reboot.engine.close();
  });

  test("after the new credential is stored: boots as the new owner, re-seeds it, finishes the close", async () => {
    const { relay, oldOwner, before, reboot, storage } = await crashAt(MNEMONIC, true);
    const owner = (await reboot.engine.appOwner)!;
    expect(owner.id).not.toBe(oldOwner.id);
    // The `rekeying` marker let boot accept the new credential over the rows.
    expect(ownerMarker(reboot.db)).toEqual([["owner:id", owner.id]]);
    expect(await allNotes(reboot.engine)).toEqual(before);
    expect(before.map((n) => n.body)).toContain("sealed, unsent");
    await until(async () => (await storage.getItem(RETIRING)) === null);
    expect(reboot.engine.getSyncState().type).toBe("SyncStateIsSynced");
    expect(relay.owners.get(owner.id)!.events.map((e) => e.eventId).sort()).toEqual(
      before.map((n) => n.updatedAt).sort(),
    );
    expect(relay.owners.get(oldOwner.id)?.closed).toBe(true);
    reboot.engine.close();
  });

  test("after the close, before the credential is forgotten: the retry is idempotent", async () => {
    const relay = ownerRelay("relay.test");
    const inner = memoryStorage({ [MNEMONIC]: createMnemonic() });
    let reached!: () => void;
    const died = new Promise<void>((resolve) => {
      reached = resolve;
    });
    const storage: SecureStorage = {
      ...inner,
      removeItem: (k) => {
        if (k !== RETIRING) return inner.removeItem(k);
        reached();
        return new Promise<void>(() => undefined);
      },
    };
    const first = await seeded([relay], { storage });
    const oldId = (await first.engine.appOwner)!.id;
    void first.engine.rekeyAppOwner();
    await died;
    first.engine.close();
    expect(relay.owners.get(oldId)?.closed).toBe(true);

    const reboot = device([relay], { db: first.db, storage: inner });
    await reboot.engine.ready;
    await until(async () => (await inner.getItem(RETIRING)) === null);
    expect(relay.closeCalls).toEqual([oldId, oldId]);
    reboot.engine.close();
  });
});
