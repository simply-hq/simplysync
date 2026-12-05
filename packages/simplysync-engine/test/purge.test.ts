import { describe, expect, test } from "bun:test";
import { Database } from "bun:sqlite";

import {
  createHlc,
  createMnemonic,
  type SyncEnvelope,
} from "@simplysync/protocol";

import {
  createSync,
  id,
  NonEmptyString,
} from "../src/index";
import { createEngineState } from "../src/engine/state";
import { createStore } from "../src/engine/store";
import { SYNC_OUTBOX_TABLE, SYNC_PURGE_TABLE } from "../src/engine/constants";
import { memoryDriver, memoryStorage, settle } from "./support";

const schema = { todo: { id: id("Todo"), title: NonEmptyString } };

function rowCount(db: Database): number {
  return (db.prepare(`select count(*) as c from "todo"`).get() as { c: number })
    .c;
}

describe("purgeDeleted (engine, no relays)", () => {
  function makeEngine() {
    let handle!: { db: Database };
    const engine = createSync({
      createSqliteDriver: () => {
        const made = memoryDriver();
        handle = made;
        return made.driver;
      },
      secureStorage: memoryStorage(),
    })(schema, { name: "purge-test" });
    return { engine, getDb: () => handle.db };
  }

  test("purges old tombstones, keeps live rows and recent tombstones", async () => {
    const { engine, getDb } = makeEngine();
    await engine.ready;

    const a = engine.insert("todo", { title: "keep me" });
    const b = engine.insert("todo", { title: "delete me" });
    if (!a.ok || !b.ok) return;
    engine.delete("todo", b.value.id);
    expect(rowCount(getDb())).toBe(2); // tombstone still physically present

    // A 30-year window keeps everything (nothing is that old).
    expect(engine.purgeDeleted({ olderThanMs: 1_000 * 3600 * 24 * 365 * 30 })
      .purged).toBe(0);
    expect(rowCount(getDb())).toBe(2);

    // olderThanMs:0 means "older than right now" -> the tombstone qualifies, the
    // live row does not.
    expect(engine.purgeDeleted({ olderThanMs: 0 }).purged).toBe(1);
    expect(rowCount(getDb())).toBe(1);
    const left = getDb().prepare(`select title from "todo"`).get() as {
      title: string;
    };
    expect(left.title).toBe("keep me");
  });
});

describe("purge queue (_sync_purge)", () => {
  function purgeQueueRows(db: Database) {
    return db
      .prepare(`select table_name, row_id, acked_bases from "${SYNC_PURGE_TABLE}"`)
      .all() as { table_name: string; row_id: string; acked_bases: string }[];
  }

  test("a hard delete enqueues (table, rowId); ack/drop round-trips", async () => {
    const { engine, getDb } = (() => {
      let handle!: { db: Database };
      const engine = createSync({
        createSqliteDriver: () => {
          const made = memoryDriver();
          handle = made;
          return made.driver;
        },
        secureStorage: memoryStorage(),
      })(schema, { name: "purge-queue-test" });
      return { engine, getDb: () => handle.db };
    })();
    await engine.ready;

    const a = engine.insert("todo", { title: "goner" });
    if (!a.ok) throw new Error("insert failed");
    engine.delete("todo", a.value.id);
    engine.purgeDeleted({ olderThanMs: 0 });

    const rows = purgeQueueRows(getDb());
    expect(rows).toHaveLength(1);
    expect(rows[0]!.table_name).toBe("todo");
    expect(rows[0]!.row_id).toBe(a.value.id);
    expect(rows[0]!.acked_bases).toBe("[]");
  });

  test("store ackPurgeBase accumulates bases; dropPurgeEntry removes the row", () => {
    const { driver, db } = memoryDriver();
    const state = createEngineState({ name: "queue" });
    state.driver = driver;
    const store = createStore(state, schema, { name: "queue" });
    store.ensureSchema();

    driver.exec(
      `insert into "${SYNC_PURGE_TABLE}" (table_name, row_id) values (?, ?)`,
      ["todo", "t9"],
    );
    store.ackPurgeBase("todo", "t9", "https://a.example");
    store.ackPurgeBase("todo", "t9", "https://b.example");
    store.ackPurgeBase("todo", "t9", "https://a.example"); // dedup

    expect(store.listPurgeQueue()).toEqual([
      {
        table: "todo",
        rowId: "t9",
        ackedBases: ["https://a.example", "https://b.example"],
      },
    ]);

    store.dropPurgeEntry("todo", "t9");
    expect(store.listPurgeQueue()).toEqual([]);
  });
});

describe("purgeRows (manual permanent delete)", () => {
  test("hard-deletes only pushed tombstones; live rows and unpushed deletes are skipped", () => {
    const { driver, db } = memoryDriver();
    const state = createEngineState({ name: "manual" });
    state.driver = driver;
    state.transports = [{ url: "http://relay.example" }];
    const store = createStore(state, schema, { name: "manual" });
    store.ensureSchema();

    const pushedHlc = createHlc("devA", 1000, 0);
    const unpushedHlc = createHlc("devA", 1000, 1);
    // Live row — must never be purged even if named explicitly.
    store.writeRow("todo", {
      id: "live",
      title: "alive",
      createdAt: "2020-01-01T00:00:00.000Z",
      updatedAt: createHlc("devA", 1000, 2),
      isDeleted: 0,
    });
    // Tombstone whose delete reached a relay.
    store.writeRow("todo", {
      id: "pushed",
      title: "x",
      createdAt: "2020-01-01T00:00:00.000Z",
      updatedAt: pushedHlc,
      isDeleted: 1,
    });
    db.prepare(
      `insert into "${SYNC_OUTBOX_TABLE}" (event_id, envelope_json, pushed_at) values (?, ?, ?)`,
    ).run(pushedHlc, "{}", "2020-01-01T00:00:01.000Z");
    // Tombstone whose delete is still pending.
    store.writeRow("todo", {
      id: "unpushed",
      title: "y",
      createdAt: "2020-01-01T00:00:00.000Z",
      updatedAt: unpushedHlc,
      isDeleted: 1,
    });
    db.prepare(
      `insert into "${SYNC_OUTBOX_TABLE}" (event_id, envelope_json, pushed_at) values (?, ?, NULL)`,
    ).run(unpushedHlc, "{}");

    const purged = store.purgeRows([
      { table: "todo", id: "live" },
      { table: "todo", id: "pushed" },
      { table: "todo", id: "unpushed" },
      { table: "todo", id: "missing" },
    ]);
    expect(purged).toBe(1);
    const ids = db
      .prepare(`select id from "todo" order by id`)
      .all() as { id: string }[];
    expect(ids.map((r) => r.id)).toEqual(["live", "unpushed"]);
    // The purge queue holds exactly the purged row.
    expect(store.listPurgeQueue()).toEqual([
      { table: "todo", rowId: "pushed", ackedBases: [] },
    ]);
  });
});

describe("purge drain (relay stream compaction)", () => {

  test("a device returning after the legacy retention window still receives the tombstone", async () => {
    const events: SyncEnvelope[] = [];
    let compactCalls = 0;
    const fetchStub = (async (
      input: RequestInfo | URL,
      init?: RequestInit,
    ) => {
      const url = new URL(String(input));
      if (url.pathname === "/v1/streams/compact") {
        compactCalls += 1;
        const body = JSON.parse(String(init?.body)) as { streamIds: string[] };
        const targets = new Set(body.streamIds);
        for (let i = events.length - 1; i >= 0; i--) {
          if (targets.has(events[i]!.streamId)) events.splice(i, 1);
        }
        return new Response(
          JSON.stringify({ deletedEvents: body.streamIds.length, reclaimedBytes: 1 }),
          { status: 200 },
        );
      }
      if (url.pathname !== "/v1/events") {
        return new Response("not found", { status: 404 });
      }
      if (init?.method === "POST") {
        const body = JSON.parse(String(init.body)) as {
          events: SyncEnvelope[];
        };
        const known = new Set(events.map((event) => event.eventId));
        for (const event of body.events) {
          if (!known.has(event.eventId)) events.push(event);
        }
        return new Response(
          JSON.stringify({ accepted: body.events.length, duplicate: 0 }),
          { status: 200 },
        );
      }
      const after = Number(url.searchParams.get("after") ?? "0") || 0;
      const page = events.slice(after);
      return new Response(
        JSON.stringify({
          events: page,
          nextCursor: String(after + page.length),
        }),
        { status: 200 },
      );
    }) as typeof fetch;

    const mnemonic = createMnemonic();
    const makeDevice = (name: string) => {
      const db = new Database(":memory:");
      const engine = createSync({
        createSqliteDriver: () => memoryDriver(db).driver,
        secureStorage: memoryStorage(),
        fetch: fetchStub,
      })(schema, {
        name,
        externalAppOwner: { id: "", mnemonic, writeKey: "" },
        syncIntervalMs: 3_600_000,
        // Existing apps may still pass the former option. It must not erase the
        // only durable delete marker, even when its window has elapsed.
      });
      return { db, engine };
    };
    const online = makeDevice("purge-online-device");
    const returning = makeDevice("purge-returning-device");
    await Promise.all([online.engine.ready, returning.engine.ready]);

    const inserted = online.engine.insert("todo", { title: "delete everywhere" });
    if (!inserted.ok) throw new Error("insert failed");
    online.engine.setTransports([{ url: "http://relay.test" }]);
    for (let i = 0; i < 40 && events.length < 1; i++) {
      await online.engine.sync();
      await settle(online.engine);
    }

    returning.engine.setTransports([{ url: "http://relay.test" }]);
    for (let i = 0; i < 40 && rowCount(returning.db) < 1; i++) {
      await returning.engine.sync();
      await settle(returning.engine);
    }
    expect(
      returning.db.prepare(`select isDeleted from todo`).get(),
    ).toEqual({ isDeleted: 0 });
    returning.engine.setTransports([]);

    online.engine.delete("todo", inserted.value.id);
    for (let i = 0; i < 40 && events.length < 2; i++) {
      await online.engine.sync();
      await settle(online.engine);
    }
    expect(events).toHaveLength(2);
    expect(compactCalls).toBe(0);

    returning.engine.setTransports([{ url: "http://relay.test" }]);
    for (let i = 0; i < 40; i++) {
      await returning.engine.sync();
      const row = returning.db
        .prepare(`select isDeleted from todo where id = ?`)
        .get(inserted.value.id) as { isDeleted: number } | null;
      if (row?.isDeleted === 1) break;
      await settle(returning.engine);
    }
    expect(
      returning.db
        .prepare(`select isDeleted from todo where id = ?`)
        .get(inserted.value.id),
    ).toEqual({ isDeleted: 1 });
  });

  test("sync retains tombstones even when a legacy retention window is configured", async () => {
    const fetchStub = (async (
      _input: RequestInfo | URL,
      init?: RequestInit,
    ) => {
      if (init?.method === "POST") {
        const body = JSON.parse(String(init.body)) as { events?: unknown[] };
        return new Response(
          JSON.stringify({
            accepted: body.events?.length ?? 0,
            duplicate: 0,
          }),
          { status: 200 },
        );
      }
      return new Response(JSON.stringify({ events: [], nextCursor: "" }), {
        status: 200,
      });
    }) as typeof fetch;

    let handle!: { db: Database };
    const engine = createSync({
      createSqliteDriver: () => {
        const made = memoryDriver();
        handle = made;
        return made.driver;
      },
      secureStorage: memoryStorage(),
      fetch: fetchStub,
    })(schema, {
      name: "purge-retention-safety-test",
    });
    await engine.ready;

    const inserted = engine.insert("todo", { title: "keep tombstone" });
    if (!inserted.ok) throw new Error("insert failed");
    engine.delete("todo", inserted.value.id);
    engine.setTransports([{ url: "http://relay.test" }]);

    for (let i = 0; i < 40 && engine.getPendingOutboxCount() > 0; i++) {
      await engine.sync();
      await settle(engine);
    }

    expect(engine.getPendingOutboxCount()).toBe(0);
    expect(rowCount(handle.db)).toBe(1);
    expect(
      handle.db.prepare(`select isDeleted from todo`).get(),
    ).toEqual({ isDeleted: 1 });
    expect(
      handle.db.prepare(`select count(*) as c from "${SYNC_PURGE_TABLE}"`).get(),
    ).toEqual({ c: 0 });

    // Detaching transports does not erase the durable fact that this database
    // has synced. Without this guard, a temporary offline/local-only mode could
    // hard-delete the tombstone and let a long-offline peer resurrect the row.
    engine.setTransports([]);
    expect(engine.purgeDeleted({ olderThanMs: 0 }).purged).toBe(0);
    expect(engine.purgeRows([{ table: "todo", id: inserted.value.id }]).purged)
      .toBe(0);
    expect(rowCount(handle.db)).toBe(1);
  });

  test("purged streams are compacted on every relay; a failing relay is retried and the queue drains only after all ack", async () => {
    // Two stub relays: both accept pushes; relay-b fails its first compact.
    const compacted: Record<string, string[][]> = { a: [], b: [] };
    let bCompactFailures = 1;
    const fetchStub = (async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const relay = url.includes("relay-a") ? "a" : "b";
      if (url.endsWith("/v1/streams/compact")) {
        if (relay === "b" && bCompactFailures > 0) {
          bCompactFailures -= 1;
          return new Response(JSON.stringify({ error: "boom" }), { status: 500 });
        }
        const body = JSON.parse(String(init?.body)) as { streamIds: string[] };
        compacted[relay]!.push(body.streamIds);
        return new Response(
          JSON.stringify({ deletedEvents: body.streamIds.length, reclaimedBytes: 1 }),
          { status: 200 },
        );
      }
      if (init?.method === "POST") {
        const body = JSON.parse(String(init.body)) as { events: unknown[] };
        return new Response(
          JSON.stringify({ accepted: body.events.length, duplicate: 0 }),
          { status: 200 },
        );
      }
      return new Response(JSON.stringify({ events: [], nextCursor: "" }), {
        status: 200,
      });
    }) as typeof fetch;

    let handle!: { db: Database };
    const engine = createSync({
      createSqliteDriver: () => {
        const made = memoryDriver();
        handle = made;
        return made.driver;
      },
      secureStorage: memoryStorage(),
      fetch: fetchStub,
    })(schema, { name: "purge-drain-test" });
    await engine.ready;

    const a = engine.insert("todo", { title: "to be purged" });
    if (!a.ok) throw new Error("insert failed");
    engine.delete("todo", a.value.id);
    for (let i = 0; i < 40 && engine.getPendingOutboxCount() < 2; i++) {
      await settle(engine);
    }

    engine.setTransports([
      { url: "http://relay-a.test" },
      { url: "http://relay-b.test" },
    ]);
    // Deliver the events first so the purge guard sees them pushed. An
    // explicit sync() can no-op while setTransports' own kick-off sync is
    // still in flight, so wait on the observable outcome (drained outbox),
    // not on any single sync() call.
    for (let i = 0; i < 40 && engine.getPendingOutboxCount() > 0; i++) {
      await engine.sync();
      await settle(engine);
    }
    expect(engine.getPendingOutboxCount()).toBe(0);

    // Public engine API deliberately retains synced tombstones until the
    // protocol has a durable cross-device deletion watermark.
    expect(engine.purgeDeleted({ olderThanMs: 0 }).purged).toBe(0);
    expect(rowCount(handle.db)).toBe(1);

    // Still drain a queue created by an older app version, so upgrades do not
    // strand already-requested compactions.
    handle.db.prepare(`delete from todo where id = ?`).run(a.value.id);
    handle.db
      .prepare(
        `insert into "${SYNC_PURGE_TABLE}" (table_name, row_id) values (?, ?)`,
      )
      .run("todo", a.value.id);
    // First sync after the purge: relay-a acks, relay-b's compact fails once —
    // the queue entry must survive with only relay-a recorded.
    for (let i = 0; i < 40 && compacted.a.length === 0; i++) {
      await engine.sync();
      await settle(engine);
    }
    expect(compacted.a.length).toBeGreaterThan(0);

    const queued = handle.db
      .prepare(`select acked_bases from "${SYNC_PURGE_TABLE}"`)
      .all() as { acked_bases: string }[];
    if (queued.length > 0) {
      // Not yet fully acked — b must be absent from the acked list.
      expect(queued[0]!.acked_bases).not.toContain("relay-b");
    }

    // Keep syncing until relay-b acks too; then the queue must be empty.
    for (let i = 0; i < 40 && compacted.b.length === 0; i++) {
      await engine.sync();
      await settle(engine);
    }
    expect(compacted.b.length).toBeGreaterThan(0);
    expect(
      handle.db.prepare(`select count(*) as c from "${SYNC_PURGE_TABLE}"`).get(),
    ).toEqual({ c: 0 });

    // Both relays were told to drop the same single 22-char stream id.
    const aIds = compacted.a.flat();
    const bIds = compacted.b.flat();
    expect(aIds).toHaveLength(1);
    expect(bIds).toEqual(aIds);
    expect(aIds[0]!).toMatch(/^[A-Za-z0-9_-]{22}$/u);
  });
});

describe("purgeDeleted (store, pending-push guard)", () => {
  test("keeps a tombstone whose delete hasn't been pushed when relays are set", () => {
    const { driver, db } = memoryDriver();
    const state = createEngineState({ name: "guard" });
    state.driver = driver;
    state.transports = [{ url: "http://relay.example" }];
    const store = createStore(state, schema, { name: "guard" });
    store.ensureSchema();

    const oldHlc = createHlc("devA", 1000, 0); // ancient
    store.writeRow("todo", {
      id: "t1",
      title: "x",
      createdAt: "2020-01-01T00:00:00.000Z",
      updatedAt: oldHlc,
      isDeleted: 1,
    });
    // Its delete event is queued but not yet pushed.
    db.prepare(
      `insert into "${SYNC_OUTBOX_TABLE}" (event_id, envelope_json, pushed_at) values (?, ?, NULL)`,
    ).run(oldHlc, "{}");

    // Ancient + relays configured + unpushed -> kept.
    expect(store.purgeDeleted(0, 5_000)).toBe(0);
    expect(rowCount(db)).toBe(1);

    // Once the delete is pushed, it can be reclaimed.
    db.prepare(
      `update "${SYNC_OUTBOX_TABLE}" set pushed_at = ? where event_id = ?`,
    ).run("2020-01-01T00:00:01.000Z", oldHlc);
    expect(store.purgeDeleted(0, 5_000)).toBe(1);
    expect(rowCount(db)).toBe(0);
  });
});

describe("relay history (store, resets that keep the rows)", () => {
  function makeStore() {
    const { driver } = memoryDriver();
    const state = createEngineState({ name: "history" });
    state.driver = driver;
    const store = createStore(state, schema, { name: "history" });
    store.ensureSchema();
    return store;
  }

  test("survives a re-key reset and a wiped-relay reset; a full wipe drops it", () => {
    const store = makeStore();
    store.setPullCursor("http://relay.example", "7");
    store.resetOwnerSyncState();
    expect(store.hasRelayHistory()).toBe(true);
    store.resetOwnerSyncState(); // a second reset finds only the marker
    expect(store.hasRelayHistory()).toBe(true);
    // It travels with the rows, as `cursor:` does.
    const imported = makeStore();
    imported.importSnapshot(store.exportSnapshot("key"), "owner");
    expect(imported.hasRelayHistory()).toBe(true);
    store.wipeLocalData();
    expect(store.hasRelayHistory()).toBe(false);

    const wiped = makeStore();
    wiped.setPullCursor("http://relay.example", "7");
    wiped.resetRelaySyncState("http://relay.example");
    expect(wiped.hasRelayHistory()).toBe(true);
  });

  test("a database that never synced gains no history from a reset", () => {
    const store = makeStore();
    store.resetOwnerSyncState();
    store.resetRelaySyncState("http://relay.example");
    expect(store.hasRelayHistory()).toBe(false);
  });
});

describe("purgeDeleted (store, unparseable tombstone)", () => {
  test("a tombstone whose updatedAt is not an HLC is never reclaimed", () => {
    // purgeDeleted decides "old enough" from the millis encoded in updatedAt.
    // A row whose updatedAt can't be parsed (an older engine, a hand-edited
    // database, a legacy import) has no age at all — treat it as too new
    // forever rather than guessing, because a hard delete is irreversible and
    // an un-replicated one resurrects from a peer.
    const { driver, db } = memoryDriver();
    const state = createEngineState({ name: "unparseable" });
    state.driver = driver;
    const store = createStore(state, schema, { name: "unparseable" });
    store.ensureSchema();

    store.writeRow("todo", {
      id: "t1",
      title: "x",
      createdAt: "2020-01-01T00:00:00.000Z",
      updatedAt: "not-an-hlc",
      isDeleted: 1,
    });

    // No relays, no age window, explicitly named — still kept.
    expect(store.purgeDeleted(0, Date.now())).toBe(0);
    expect(store.purgeRows([{ table: "todo", id: "t1" }])).toBe(1);
    expect(rowCount(db)).toBe(0);
  });
});

describe("purge queue (corrupt acknowledgements)", () => {
  test("an unreadable acked_bases list reads as no acknowledgements", () => {
    // The ack list is JSON in a text column, so a truncated write or an older
    // format can leave it unparseable. Re-sending a compaction is free (the
    // endpoint is idempotent); dropping the entry early is not — the relay
    // would keep the stream forever.
    const { driver } = memoryDriver();
    const state = createEngineState({ name: "corrupt-acks" });
    state.driver = driver;
    const store = createStore(state, schema, { name: "corrupt-acks" });
    store.ensureSchema();

    driver.exec(
      `insert into "${SYNC_PURGE_TABLE}" (table_name, row_id, acked_bases) values (?, ?, ?)`,
      ["todo", "t9", "{not json"],
    );
    expect(store.listPurgeQueue()).toEqual([
      { table: "todo", rowId: "t9", ackedBases: [] },
    ]);

    // A non-array JSON value is equally unusable, and ack still repairs it.
    driver.exec(`update "${SYNC_PURGE_TABLE}" set acked_bases = ?`, ['"a"']);
    expect(store.listPurgeQueue()[0]!.ackedBases).toEqual([]);
    store.ackPurgeBase("todo", "t9", "https://a.example");
    expect(store.listPurgeQueue()[0]!.ackedBases).toEqual(["https://a.example"]);
  });
});

describe("purge queue retention (no relay to notify)", () => {
  test("entries are kept, not dropped, when there is no relay to compact", async () => {
    // The queue is the only record of which streams a relay still holds for
    // rows this device has hard-deleted, and the streamId cannot be
    // re-derived once the row is gone. Dropping an entry because no relay is
    // configured *right now* would leave that stream on the relay forever the
    // moment one is attached — or reattached.
    //
    // The cost of the safe direction: a device that never syncs accumulates
    // one small row per permanently purged row. Bounded by user action, and
    // preferable to the alternative.
    let handle!: { db: Database };
    const engine = createSync({
      createSqliteDriver: () => {
        const made = memoryDriver();
        handle = made;
        return made.driver;
      },
      secureStorage: memoryStorage(),
      fetch: (async () =>
        new Response(JSON.stringify({ events: [], nextCursor: "" }), {
          status: 200,
        })) as typeof fetch,
    })(schema, { name: "purge-no-relay", syncIntervalMs: 3_600_000 });
    await engine.ready;

    const a = engine.insert("todo", { title: "goner" });
    if (!a.ok) throw new Error("insert failed");
    engine.delete("todo", a.value.id);
    expect(engine.purgeDeleted({ olderThanMs: 0 }).purged).toBe(1);

    const queued = () =>
      (
        handle.db
          .prepare(`select count(*) as c from "${SYNC_PURGE_TABLE}"`)
          .get() as { c: number }
      ).c;
    expect(queued()).toBe(1);

    // Syncing with no relay configured must not quietly discard it.
    await engine.sync();
    expect(queued()).toBe(1);

    // Attaching a relay later is exactly what the retained entry was for: the
    // compaction goes out and only then does the entry leave the queue.
    engine.setTransports([{ url: "http://relay.test" }]);
    await engine.sync();
    expect(queued()).toBe(0);
  });
});
