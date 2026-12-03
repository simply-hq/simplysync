// Identity at boot (docs/local-first/sync.md, "Identity at boot"): which
// credential boot adopts, when it refuses, and how a refused engine recovers.
// Every refusal must leave secure storage byte-for-byte as it was and contact
// no relay; every legitimate owner switch, including each crash window, must
// still boot.
import { describe, expect, test } from "bun:test";
import { Database } from "bun:sqlite";
import { createMnemonic, deriveIdentity } from "@simplysync/protocol";

import {
  createSync,
  id,
  NonEmptyString,
  SyncInitError,
  type InitErrorKind,
  type SecureStorage,
} from "../src/index";
import { fakeRelay, memoryDriver, settle } from "./support";

const schema = { note: { id: id("Note"), body: NonEmptyString } };
const NAME = "boot";
const MNEMONIC = `${NAME}:mnemonic`;
const RELAY = "https://relay.test";

/** Secure storage whose whole contents can be compared before and after. */
function storage(initial: Record<string, string> = {}) {
  const map = new Map(Object.entries(initial));
  const s: SecureStorage & { dump(): string } = {
    getItem: (k) => map.get(k) ?? null,
    setItem: (k, v) => void map.set(k, v),
    removeItem: (k) => void map.delete(k),
    dump: () => JSON.stringify([...map.entries()].sort()),
  };
  return s;
}

/** A relay that records every request; `fakeRelay` serves them. */
function countingRelay() {
  const relay = fakeRelay();
  let calls = 0;
  const fetchImpl = ((input: RequestInfo | URL, init?: RequestInit) => {
    calls += 1;
    return relay.fetch(input, init);
  }) as typeof fetch;
  return { ...relay, fetch: fetchImpl, calls: () => calls };
}

interface BootOptions {
  db?: Database;
  secure?: ReturnType<typeof storage> | SecureStorage;
  relay?: ReturnType<typeof countingRelay>;
  external?: string;
}

function boot(options: BootOptions = {}) {
  const db = options.db ?? new Database(":memory:");
  const secure = options.secure ?? storage();
  const relay = options.relay;
  const reloads: number[] = [];
  const engine = createSync({
    createSqliteDriver: () => memoryDriver(db).driver,
    secureStorage: secure,
    reloadApp: () => void reloads.push(1),
    ...(relay ? { fetch: relay.fetch } : {}),
  })(schema, {
    name: NAME,
    transports: relay ? [{ url: RELAY }] : [],
    syncIntervalMs: 3_600_000,
    ...(options.external !== undefined
      ? { externalAppOwner: { id: "", mnemonic: options.external, writeKey: "" } }
      : {}),
  });
  return { engine, db, secure, reloads };
}

const meta = (db: Database, key: string) =>
  (db.prepare(`select value from _sync_meta where key = ?`).get(key) as
    | { value: string }
    | null)?.value ?? null;

const bodies = async (engine: ReturnType<typeof boot>["engine"]) =>
  (
    await engine.loadQuery(
      engine.createQuery((db) =>
        db.selectFrom("note").select("body").where("isDeleted", "=", 0).orderBy("body"),
      ),
    )
  ).map((r) => r.body);

/** A database that belongs to `phrase`'s owner, holding notes. */
async function owned(phrase: string, notes = ["alpha", "beta"]) {
  const first = boot({ secure: storage({ [MNEMONIC]: phrase }) });
  await first.engine.ready;
  for (const body of notes) first.engine.insert("note", { body });
  await settle(first.engine);
  first.engine.close();
  return first.db;
}

async function expectRefused(
  engine: ReturnType<typeof boot>["engine"],
  kind: InitErrorKind,
) {
  const caught = await engine.ready.then(
    () => null,
    (e: unknown) => e,
  );
  expect(caught).toBeInstanceOf(SyncInitError);
  expect((caught as SyncInitError).kind).toBe(kind);
  expect(engine.getError()).toMatchObject({ type: "InitError", kind });
  return caught as SyncInitError;
}

describe("identity at boot: the decision table", () => {
  test("rule 1: no credential and a database that never had an owner mints one", async () => {
    for (const initial of [{}, { [MNEMONIC]: "" }]) {
      const { engine, db, secure } = boot({ secure: storage(initial) });
      await engine.ready;
      const owner = (await engine.appOwner)!;
      expect(owner.mnemonic?.split(" ")).toHaveLength(12);
      expect(await secure.getItem(MNEMONIC)).toBe(owner.recoveryKey);
      expect(meta(db, "owner:id")).toBe(owner.id);
      engine.close();
    }
  });

  test("rule 2: an unparseable stored credential refuses, writes nothing, contacts nothing", async () => {
    const phrase = createMnemonic();
    const db = await owned(phrase);
    const secure = storage({ [MNEMONIC]: "word ".repeat(11) + "notaword" });
    const before = secure.dump();
    const relay = countingRelay();
    const { engine } = boot({ db, secure, relay });

    const refusal = await expectRefused(engine, "invalidStoredCredential");
    expect(refusal.message).not.toContain("notaword");
    expect(secure.dump()).toBe(before);
    expect(relay.calls()).toBe(0);
    engine.close();
  });

  test("rule 3: an invalid externalAppOwner refuses and never falls through to the stored credential", async () => {
    const phrase = createMnemonic();
    const db = await owned(phrase);
    const secure = storage({ [MNEMONIC]: phrase });
    const before = secure.dump();
    const relay = countingRelay();
    const { engine } = boot({ db, secure, relay, external: "not a phrase" });

    await expectRefused(engine, "invalidExternalCredential");
    expect(await engine.appOwner).toBeNull();
    expect(secure.dump()).toBe(before);
    expect(relay.calls()).toBe(0);
    // No engine-side recovery: only the app can fix what it supplies.
    await expect(engine.restoreAppOwner(phrase)).rejects.toThrow(/externalAppOwner/);
    await expect(engine.rekeyAppOwner()).rejects.toThrow(/externalAppOwner/);
    await expect(engine.resetAppOwner({ force: true })).rejects.toThrow(/externalAppOwner/);
    expect(secure.dump()).toBe(before);
    engine.close();
  });

  test("rule 4: a missing credential over a database that belongs to an owner refuses", async () => {
    const db = await owned(createMnemonic());
    const secure = storage();
    const relay = countingRelay();
    const { engine } = boot({ db, secure, relay });

    await expectRefused(engine, "missingStoredCredential");
    expect(secure.dump()).toBe("[]");
    expect(relay.calls()).toBe(0);
    engine.close();
  });

  test("rule 4: a database from before owner markers counts as owned when it holds rows", async () => {
    const db = await owned(createMnemonic());
    db.exec(`delete from _sync_meta where key like 'owner:%'`);
    const relay = countingRelay();
    const { engine, secure } = boot({ db, relay });
    await expectRefused(engine, "missingStoredCredential");
    expect(secure.dump()).toBe("[]");
    expect(relay.calls()).toBe(0);
    engine.close();
  });

  test("rule 5: a valid stored credential of a different owner refuses", async () => {
    const db = await owned(createMnemonic());
    const secure = storage({ [MNEMONIC]: createMnemonic() });
    const before = secure.dump();
    const relay = countingRelay();
    const { engine } = boot({ db, secure, relay });

    await expectRefused(engine, "credentialOwnerMismatch");
    expect(secure.dump()).toBe(before);
    expect(relay.calls()).toBe(0);
    engine.close();
  });

  test("rule 5: a valid externalAppOwner of a different owner refuses", async () => {
    const db = await owned(createMnemonic());
    const secure = storage();
    const relay = countingRelay();
    const { engine } = boot({ db, secure, relay, external: createMnemonic() });

    await expectRefused(engine, "credentialOwnerMismatch");
    expect(secure.dump()).toBe("[]");
    expect(relay.calls()).toBe(0);
    engine.close();
  });

  test("upgrade: a database without a marker boots its valid credential and gains the marker", async () => {
    const phrase = createMnemonic();
    const db = await owned(phrase);
    db.exec(`delete from _sync_meta where key like 'owner:%'`);
    const { engine } = boot({ db, secure: storage({ [MNEMONIC]: phrase }) });
    await engine.ready;
    expect(meta(db, "owner:id")).toBe((await deriveIdentity(phrase)).ownerId);
    expect(await bodies(engine)).toEqual(["alpha", "beta"]);
    engine.close();
  });
});

describe("identity at boot: a refused engine", () => {
  test("reads local rows; refuses writes, export and purge; syncs nothing", async () => {
    const db = await owned(createMnemonic());
    const relay = countingRelay();
    const { engine } = boot({ db, secure: storage({ [MNEMONIC]: "garbage" }), relay });
    await expectRefused(engine, "invalidStoredCredential");

    const query = engine.createQuery((q) =>
      q.selectFrom("note").select("body").where("isDeleted", "=", 0).orderBy("body"),
    );
    expect(engine.getQueryRows(query).map((r) => r.body)).toEqual(["alpha", "beta"]);
    expect(await bodies(engine)).toEqual(["alpha", "beta"]);
    expect(await engine.appOwner).toBeNull();

    const insert = engine.insert("note", { body: "gamma" });
    expect(insert.ok).toBe(false);
    if (!insert.ok) expect(insert.error.message).toMatch(/recovery key/);
    expect(engine.batch([{ table: "note", values: { body: "x" } }]).ok).toBe(false);
    expect(engine.purgeDeleted({ olderThanMs: 0 })).toEqual({ purged: 0 });
    await expect(engine.exportDatabase()).rejects.toBeInstanceOf(SyncInitError);

    await engine.sync();
    expect(await engine.getRelayStatuses()).toEqual([
      expect.objectContaining({ url: RELAY, reachable: false }),
    ]);
    expect(await engine.closePreviousAppOwner()).toEqual([]);
    expect(relay.calls()).toBe(0);
    expect(await bodies(engine)).toEqual(["alpha", "beta"]);
    engine.close();
  });
});

describe("identity at boot: recovery", () => {
  for (const [kind, stored] of [
    ["invalidStoredCredential", () => "garbage"],
    ["missingStoredCredential", () => null],
    ["credentialOwnerMismatch", () => createMnemonic()],
  ] as const) {
    test(`${kind}: restoring the data's own phrase keeps every row and needs no relay`, async () => {
      const phrase = createMnemonic();
      const db = await owned(phrase);
      const value = stored();
      const secure = storage(value === null ? {} : { [MNEMONIC]: value });
      const { engine, reloads } = boot({ db, secure });
      await expectRefused(engine, kind);

      await engine.restoreAppOwner(phrase);

      expect(reloads).toHaveLength(1);
      expect(engine.getError()).toBeNull();
      expect((await engine.appOwner)?.id).toBe((await deriveIdentity(phrase)).ownerId);
      expect(await bodies(engine)).toEqual(["alpha", "beta"]);
      expect(engine.insert("note", { body: "gamma" }).ok).toBe(true);
      engine.close();

      const again = boot({ db, secure });
      await again.engine.ready;
      expect(await bodies(again.engine)).toEqual(["alpha", "beta", "gamma"]);
      again.engine.close();
    });
  }

  test("restoring another owner's phrase behaves like restore: verified, then wiped", async () => {
    const db = await owned(createMnemonic());
    const relay = countingRelay();
    const { engine, secure } = boot({ db, secure: storage({ [MNEMONIC]: "garbage" }), relay });
    await expectRefused(engine, "invalidStoredCredential");
    const before = secure.dump();

    const other = createMnemonic();
    await expect(engine.restoreAppOwner(other)).rejects.toThrow(/No backup found/);
    expect(secure.dump()).toBe(before);
    expect(await bodies(engine)).toEqual(["alpha", "beta"]);

    await engine.restoreAppOwner(other, { force: true });
    const owner = (await deriveIdentity(other)).ownerId;
    expect((await engine.appOwner)?.id).toBe(owner);
    expect(await bodies(engine)).toEqual([]);
    expect(meta(db, "owner:id")).toBe(owner);
    engine.close();
  });

  test("rekeyAppOwner starts a new owner, keeps the rows and re-seeds them", async () => {
    const phrase = createMnemonic();
    const db = await owned(phrase);
    const relay = countingRelay();
    const { engine, secure } = boot({ db, secure: storage({ [MNEMONIC]: "garbage" }), relay });
    await expectRefused(engine, "invalidStoredCredential");

    const result = await engine.rekeyAppOwner();

    expect(result.previousOwnerId).toBe((await deriveIdentity(phrase)).ownerId);
    expect(result.closed).toEqual([]);
    expect(await secure.getItem(MNEMONIC)).toBe(result.owner.recoveryKey);
    expect(meta(db, "owner:id")).toBe(result.owner.id);
    expect(meta(db, "owner:rekeying")).toBeNull();
    expect(await bodies(engine)).toEqual(["alpha", "beta"]);
    await engine.sync();
    await settle(engine);
    expect(relay.events.map((e) => e.ownerId)).toEqual([result.owner.id, result.owner.id]);
    engine.close();

    const again = boot({ db, secure });
    await again.engine.ready;
    expect(await bodies(again.engine)).toEqual(["alpha", "beta"]);
    again.engine.close();
  });

  test("rekeyAppOwner refuses the data's own credential and points at restore", async () => {
    const phrase = createMnemonic();
    const db = await owned(phrase);
    const { engine, secure } = boot({ db, secure: storage({ [MNEMONIC]: "garbage" }) });
    await expectRefused(engine, "invalidStoredCredential");
    const before = secure.dump();
    await expect(engine.rekeyAppOwner({ recoveryKey: phrase })).rejects.toThrow(/restoreAppOwner/);
    expect(secure.dump()).toBe(before);
    engine.close();
  });

  test("resetAppOwner needs force while refused, then empties the database", async () => {
    const db = await owned(createMnemonic());
    const relay = countingRelay();
    const { engine, secure } = boot({ db, secure: storage(), relay });
    await expectRefused(engine, "missingStoredCredential");

    await expect(engine.resetAppOwner()).rejects.toThrow(/Nothing was changed/);
    expect(secure.dump()).toBe("[]");
    expect(relay.calls()).toBe(0);

    await engine.resetAppOwner({ force: true });
    const owner = (await engine.appOwner)!;
    expect(await secure.getItem(MNEMONIC)).toBe(owner.recoveryKey);
    expect(meta(db, "owner:id")).toBe(owner.id);
    expect(await bodies(engine)).toEqual([]);
    engine.close();
  });

  test("importDatabase recovers a refused engine from a backup file", async () => {
    const phrase = createMnemonic();
    const source = boot({ secure: storage({ [MNEMONIC]: phrase }) });
    await source.engine.ready;
    source.engine.insert("note", { body: "from backup" });
    const backup = await source.engine.exportDatabase();
    source.engine.close();

    const db = await owned(createMnemonic());
    const { engine } = boot({ db, secure: storage({ [MNEMONIC]: "garbage" }) });
    await expectRefused(engine, "invalidStoredCredential");
    await engine.importDatabase(backup, { recoveryKey: phrase });
    expect(await bodies(engine)).toEqual(["from backup"]);
    expect(meta(db, "owner:id")).toBe((await deriveIdentity(phrase)).ownerId);
    engine.close();
  });

  test("externalAppOwner mismatch: rekeyAppOwner moves the rows to the supplied owner", async () => {
    const db = await owned(createMnemonic());
    const supplied = createMnemonic();
    const { engine, secure } = boot({ db, external: supplied });
    await expectRefused(engine, "credentialOwnerMismatch");
    await expect(engine.restoreAppOwner(supplied)).rejects.toThrow(/externalAppOwner/);
    await expect(engine.rekeyAppOwner({ recoveryKey: createMnemonic() })).rejects.toThrow(
      /owner the app supplies/,
    );

    const { owner, closed } = await engine.rekeyAppOwner();

    expect(owner.id).toBe((await deriveIdentity(supplied)).ownerId);
    expect(closed).toEqual([]);
    expect(secure.dump()).toBe("[]");
    expect(await bodies(engine)).toEqual(["alpha", "beta"]);
    engine.close();
    const again = boot({ db, external: supplied });
    await again.engine.ready;
    again.engine.close();
  });
});

// A secure storage whose write of `key` persists and then never returns: the
// process "dies" right after the credential write.
function dyingAfterWrite(initial: Record<string, string>, key: string) {
  const inner = storage(initial);
  let reached!: () => void;
  const died = new Promise<void>((resolve) => {
    reached = resolve;
  });
  let armed = true;
  const secure: SecureStorage = {
    getItem: (k) => inner.getItem(k),
    setItem: (k, v) => {
      if (armed && k === key) {
        armed = false;
        void inner.setItem(k, v);
        reached();
        return new Promise<void>(() => undefined);
      }
      return inner.setItem(k, v);
    },
    removeItem: (k) => inner.removeItem(k),
  };
  return { secure, died, inner };
}

describe("identity at boot: legitimate owner switches still boot", () => {
  test("restore, then reboot", async () => {
    const relay = countingRelay();
    const { engine, db, secure } = boot({ relay });
    await engine.ready;
    const other = createMnemonic();
    await engine.restoreAppOwner(other, { force: true });
    engine.close();
    const again = boot({ db, secure, relay });
    await again.engine.ready;
    expect((await again.engine.appOwner)?.id).toBe((await deriveIdentity(other)).ownerId);
    again.engine.close();
  });

  test("reset, then reboot", async () => {
    const { engine, db, secure } = boot();
    await engine.ready;
    await engine.resetAppOwner({ force: true });
    const owner = (await engine.appOwner)!.id;
    engine.close();
    const again = boot({ db, secure });
    await again.engine.ready;
    expect((await again.engine.appOwner)?.id).toBe(owner);
    again.engine.close();
  });

  test("import of another owner's backup, then reboot; the snapshot carries no marker", async () => {
    const phrase = createMnemonic();
    const source = boot({ secure: storage({ [MNEMONIC]: phrase }) });
    await source.engine.ready;
    source.engine.insert("note", { body: "imported" });
    const backup = await source.engine.exportDatabase({ passphrase: "pw" });
    source.engine.close();

    const mine = createMnemonic();
    const target = boot({ db: await owned(mine), secure: storage({ [MNEMONIC]: mine }) });
    await target.engine.ready;
    await target.engine.importDatabase(backup, { passphrase: "pw" });
    target.engine.close();
    const again = boot({ db: target.db, secure: target.secure });
    await again.engine.ready;
    expect(await bodies(again.engine)).toEqual(["imported"]);
    again.engine.close();
  });

  test("a snapshot carrying owner keys (another engine's) cannot make the import refuse", async () => {
    const phrase = createMnemonic();
    const source = boot({ secure: storage({ [MNEMONIC]: phrase }) });
    await source.engine.ready;
    source.db.exec(
      `insert into _sync_meta (key, value) values ('owner:replacing', 'x')`,
    );
    const backup = await source.engine.exportDatabase();
    source.engine.close();

    const mine = createMnemonic();
    const target = boot({ db: await owned(mine), secure: storage({ [MNEMONIC]: mine }) });
    await target.engine.ready;
    await target.engine.importDatabase(backup, { recoveryKey: phrase });
    expect(meta(target.db, "owner:id")).toBe((await deriveIdentity(phrase)).ownerId);
    expect(meta(target.db, "owner:replacing")).toBeNull();
    target.engine.close();
  });

  test("externalAppOwner switched by the app together with a fresh database", async () => {
    const first = boot({ external: createMnemonic() });
    await first.engine.ready;
    first.engine.close();
    const switched = boot({ external: createMnemonic() });
    await switched.engine.ready;
    switched.engine.close();
  });

  test("rekey, then reboot", async () => {
    const { engine, db, secure } = boot();
    await engine.ready;
    engine.insert("note", { body: "kept" });
    const { owner } = await engine.rekeyAppOwner({ closeOldOwner: false });
    engine.close();
    const again = boot({ db, secure });
    await again.engine.ready;
    expect((await again.engine.appOwner)?.id).toBe(owner.id);
    expect(await bodies(again.engine)).toEqual(["kept"]);
    again.engine.close();
  });

  test("crash window: restore saved the credential, not the wipe -> boot finishes the wipe", async () => {
    const phrase = createMnemonic();
    const db = await owned(phrase);
    const dying = dyingAfterWrite({ [MNEMONIC]: phrase }, MNEMONIC);
    const first = boot({ db, secure: dying.secure });
    await first.engine.ready;
    const other = createMnemonic();
    void first.engine.restoreAppOwner(other, { force: true });
    await dying.died;
    first.engine.close();

    const reboot = boot({ db, secure: dying.inner });
    await reboot.engine.ready;
    const owner = (await deriveIdentity(other)).ownerId;
    expect((await reboot.engine.appOwner)?.id).toBe(owner);
    expect(await bodies(reboot.engine)).toEqual([]);
    expect(meta(db, "owner:id")).toBe(owner);
    expect(meta(db, "owner:replacing")).toBeNull();
    reboot.engine.close();
  });

  test("crash window: reset saved the credential, not the wipe -> boot finishes the wipe", async () => {
    const phrase = createMnemonic();
    const db = await owned(phrase);
    const dying = dyingAfterWrite({ [MNEMONIC]: phrase }, MNEMONIC);
    const first = boot({ db, secure: dying.secure });
    await first.engine.ready;
    void first.engine.resetAppOwner({ force: true });
    await dying.died;
    first.engine.close();

    const reboot = boot({ db, secure: dying.inner });
    await reboot.engine.ready;
    const owner = (await reboot.engine.appOwner)!.id;
    expect(owner).not.toBe((await deriveIdentity(phrase)).ownerId);
    expect(await bodies(reboot.engine)).toEqual([]);
    reboot.engine.close();
  });

  test("crash window: import saved the credential, not the rows -> boots the backup's owner; re-import completes", async () => {
    const backupPhrase = createMnemonic();
    const source = boot({ secure: storage({ [MNEMONIC]: backupPhrase }) });
    await source.engine.ready;
    source.engine.insert("note", { body: "from backup" });
    const backup = await source.engine.exportDatabase();
    source.engine.close();

    const phrase = createMnemonic();
    const db = await owned(phrase);
    const dying = dyingAfterWrite({ [MNEMONIC]: phrase }, MNEMONIC);
    const first = boot({ db, secure: dying.secure });
    await first.engine.ready;
    void first.engine.importDatabase(backup, { recoveryKey: backupPhrase });
    await dying.died;
    first.engine.close();

    const reboot = boot({ db, secure: dying.inner });
    await reboot.engine.ready;
    expect((await reboot.engine.appOwner)?.id).toBe(
      (await deriveIdentity(backupPhrase)).ownerId,
    );
    // Not the previous owner's rows under the backup's owner.
    expect(await bodies(reboot.engine)).toEqual([]);
    await reboot.engine.importDatabase(backup);
    expect(await bodies(reboot.engine)).toEqual(["from backup"]);
    reboot.engine.close();
  });

  test("crash window: a re-key from a refused boot saved the credential -> boots the new owner over the kept rows", async () => {
    const db = await owned(createMnemonic());
    const dying = dyingAfterWrite({ [MNEMONIC]: "garbage" }, MNEMONIC);
    const first = boot({ db, secure: dying.secure });
    await expectRefused(first.engine, "invalidStoredCredential");
    void first.engine.rekeyAppOwner();
    await dying.died;
    first.engine.close();

    const reboot = boot({ db, secure: dying.inner });
    await reboot.engine.ready;
    const owner = (await reboot.engine.appOwner)!.id;
    expect(owner).toBe((await deriveIdentity((await dying.inner.getItem(MNEMONIC))!)).ownerId);
    expect(meta(db, "owner:id")).toBe(owner);
    expect(meta(db, "owner:rekeying")).toBeNull();
    expect(await bodies(reboot.engine)).toEqual(["alpha", "beta"]);
    reboot.engine.close();
  });

  test("crash window: a re-key keeps the rows even when an abandoned restore named the same owner", async () => {
    const phrase = createMnemonic();
    const next = createMnemonic();
    const nextOwner = (await deriveIdentity(next)).ownerId;
    const db = await owned(phrase);
    const dying = dyingAfterWrite({ [MNEMONIC]: phrase }, MNEMONIC);
    const first = boot({ db, secure: dying.secure });
    await first.engine.ready;
    // What a restore to `next` that never reached its credential write leaves
    // in a session that kept running (a boot would have cleared it).
    db.run(
      `insert into _sync_meta (key, value) values ('owner:replacing', ?)`,
      [nextOwner],
    );
    void first.engine.rekeyAppOwner({ recoveryKey: next, closeOldOwner: false });
    await dying.died;
    first.engine.close();
    expect(meta(db, "owner:replacing")).toBeNull();

    const reboot = boot({ db, secure: dying.inner });
    await reboot.engine.ready;
    expect((await reboot.engine.appOwner)?.id).toBe(nextOwner);
    expect(await bodies(reboot.engine)).toEqual(["alpha", "beta"]);
    reboot.engine.close();
  });

  test("a failed credential write during restore leaves no switch marker behind", async () => {
    const phrase = createMnemonic();
    const db = await owned(phrase);
    const inner = storage({ [MNEMONIC]: phrase });
    const failing: SecureStorage = {
      ...inner,
      setItem: () => {
        throw new Error("keychain unavailable");
      },
    };
    const { engine } = boot({ db, secure: failing });
    await engine.ready;
    await expect(engine.restoreAppOwner(createMnemonic(), { force: true })).rejects.toThrow(
      /keychain unavailable/,
    );
    expect(meta(db, "owner:replacing")).toBeNull();
    expect(await bodies(engine)).toEqual(["alpha", "beta"]);
    engine.close();
  });
});
