import { describe, expect, test } from "bun:test";
import { Database } from "bun:sqlite";
import { InvalidBackupEnvelopeError } from "@simplysync/protocol";

import { createSync, FiniteNumber, id, NonEmptyString, nullOr } from "../src/index";
import { memoryDriver, memoryStorage } from "./support";
import fixture from "./fixtures/kotlin-snapshot.json";

// Snapshots written by the Kotlin engine (apps/todolist/kotlin), checked in
// with the JUnit test that regenerates them:
// SnapshotImportExportTest.writesTheKotlinVectorForTheTypeScriptTest. The
// opposite direction is that suite's typescript-snapshot.json.

const AccountId = id("Account");
// Same tables and columns as SnapshotImportExportTest's schema.
const schema = {
  account: { id: AccountId, name: NonEmptyString },
  ledger: {
    id: id("Ledger"),
    accountId: AccountId,
    amount: FiniteNumber,
    note: nullOr(NonEmptyString),
  },
};

async function device(name: string) {
  const db = new Database(":memory:");
  const engine = createSync({
    createSqliteDriver: () => memoryDriver(db).driver,
    secureStorage: memoryStorage(),
    reloadApp: () => {},
  })(schema, { name });
  await engine.ready;
  engine.insert("account", { name: "Keep me" });
  return { engine, db };
}

type Device = Awaited<ReturnType<typeof device>>;

const byId = (rows: unknown[]) =>
  [...(rows as { id: string }[])].sort((a, b) => (a.id < b.id ? -1 : 1));

function rows(db: Database, table: string) {
  return byId(db.prepare(`select * from "${table}"`).all());
}

function meta(db: Database): Record<string, string> {
  const all = db.prepare(`select key, value from _sync_meta`).all() as {
    key: string;
    value: string;
  }[];
  return Object.fromEntries(all.map(({ key, value }) => [key, value]));
}

async function expectKotlinData(target: Device) {
  const owner = await target.engine.appOwner;
  expect(owner?.id).toBe(fixture.ownerId);
  expect(owner?.recoveryKey).toBe(fixture.recoveryKey);
  expect(owner?.mnemonic).toBe(fixture.recoveryKey);
  for (const table of ["account", "ledger"] as const) {
    expect(rows(target.db, table)).toEqual(byId(fixture.expected.tables[table]));
  }
  // Including the tombstone.
  expect(
    target.db.prepare(`select id from account where isDeleted = 1`).all(),
  ).toHaveLength(1);
  const restored = meta(target.db);
  for (const [key, value] of Object.entries(fixture.expected.meta)) {
    expect(restored[key]).toBe(value);
  }
  expect(Object.keys(restored).some((k) => k.startsWith("push:"))).toBe(false);
}

async function expectUntouched(target: Device, before: unknown) {
  expect(await target.engine.appOwner).toEqual(before as never);
  expect(target.db.prepare(`select name from account`).all()).toEqual([
    { name: "Keep me" },
  ]);
}

describe("snapshots written by the Kotlin engine", () => {
  test("a recovery-keyed snapshot imports with the phrase", async () => {
    const target = await device("kotlin-recovery");
    await target.engine.importDatabase(JSON.stringify(fixture.recoveryKeyed), {
      recoveryKey: fixture.recoveryKey,
    });
    await expectKotlinData(target);
  });

  test("a passphrase snapshot imports, NFKC-equivalent passphrase included", async () => {
    const target = await device("kotlin-passphrase");
    await target.engine.importDatabase(fixture.passphraseKeyed as never, {
      passphrase: fixture.passphrase,
    });
    await expectKotlinData(target);

    const composed = "fix-the-Åle";
    expect(composed).not.toBe(fixture.passphrase);
    const again = await device("kotlin-passphrase-nfkc");
    await again.engine.importDatabase(fixture.passphraseKeyed as never, {
      passphrase: composed,
    });
    await expectKotlinData(again);
  });

  // A Kotlin owner on the legacy Evolu identity profile: this engine would
  // derive a different owner from that phrase, so both files must be refused
  // with nothing changed rather than adopted under the wrong owner.
  test("a legacy-profile owner's recovery-keyed snapshot is refused", async () => {
    expect(fixture.legacy.ownerId).not.toBe(fixture.legacy.simplySyncOwnerId);
    const target = await device("kotlin-legacy-recovery");
    const before = await target.engine.appOwner;
    await expect(
      target.engine.importDatabase(fixture.legacy.recoveryKeyed as never, {
        recoveryKey: fixture.legacy.recoveryKey,
      }),
    ).rejects.toThrow(/different recovery key or phrase/);
    await expectUntouched(target, before);
  });

  test("a legacy-profile owner's passphrase snapshot is refused", async () => {
    const target = await device("kotlin-legacy-passphrase");
    const before = await target.engine.appOwner;
    await expect(
      target.engine.importDatabase(fixture.legacy.passphraseKeyed as never, {
        passphrase: fixture.passphrase,
      }),
    ).rejects.toBeInstanceOf(InvalidBackupEnvelopeError);
    await expectUntouched(target, before);
  });
});
