import { describe, expect, test } from "bun:test";
import { Database } from "bun:sqlite";

import { createSync, FiniteNumber, id, NonEmptyString, nullOr, SqliteBoolean } from "../src/index";
import fixtures from "./fixtures/swift-snapshots.json";
import { memoryDriver, memoryStorage } from "./support";

// Database snapshots exported by the Swift engine (SnapshotTests.swift
// `testWriteSwiftSnapshotsForTypeScript` wrote fixtures/swift-snapshots.json)
// must import here unchanged: both keyings, both credential kinds. The Swift
// schema also has a `tag` table this one lacks, which import ignores.
const schema = {
  note: {
    id: id("Note"),
    body: NonEmptyString,
    amount: nullOr(FiniteNumber),
    done: nullOr(SqliteBoolean),
  },
};

// The Swift export stretched the NFKC form of its passphrase; supplying the
// folded text proves both sides normalize.
const NFKC_PASSPHRASE = "Pass fi ünïcode";

describe("snapshots exported by the Swift engine", () => {
  test("the fixture holds both keyings", () => {
    expect(fixtures.cases.map((c) => c.envelope.keying)).toEqual([
      "recovery-phrase",
      "recovery-phrase",
      "passphrase",
    ]);
  });

  for (const fixture of fixtures.cases) {
    test(fixture.name, async () => {
      const db = new Database(":memory:");
      const engine = createSync({
        createSqliteDriver: () => memoryDriver(db).driver,
        secureStorage: memoryStorage(),
        reloadApp: () => {},
      })(schema, { name: fixture.name });
      await engine.ready;

      await engine.importDatabase(
        JSON.stringify(fixture.envelope),
        fixture.passphrase === null
          ? { recoveryKey: fixture.credential }
          : { passphrase: NFKC_PASSPHRASE },
      );

      const owner = await engine.appOwner;
      expect(owner?.id).toBe(fixture.ownerId);
      expect(owner?.recoveryKey).toBe(fixture.credential);
      expect(db.prepare(`select * from note order by id`).all()).toEqual(fixture.rows);
      const meta = Object.fromEntries(
        (db.prepare(`select key, value from _sync_meta`).all() as { key: string; value: string }[])
          .map(({ key, value }) => [key, value]),
      );
      expect(meta["cursor:https://relay.test"]).toBe("41");
      expect(meta["epoch:https://relay.test"]).toBe("epoch-1");
      expect(meta["relay:history"]).toBe("1");
      expect(meta["hlc:time"]).toBe(fixture.hlcTime);
      expect(meta["push:https://relay.test"]).toBeUndefined();
      expect(meta["backfill:https://relay.test"]).toBeUndefined();
    });
  }
});
