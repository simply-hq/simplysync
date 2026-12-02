// Generates typescript-snapshot.json, the TypeScript-engine snapshot vector that
// SnapshotImportExportTest imports. Checked in so the Kotlin suite runs without
// Bun (its CI clone has no packages/). Regenerate from the repository root:
//
//   (cd packages/simplysync-protocol && bun run build)
//   bun apps/todolist/kotlin/src/test/resources/generate-typescript-snapshot.ts \
//     > apps/todolist/kotlin/src/test/resources/typescript-snapshot.json
//
// The schema must match SnapshotImportExportTest's.

import { Database } from "bun:sqlite";
import {
  createMnemonic,
  decryptStringWithPassphrase,
} from "../../../../../../packages/simplysync-protocol/src/index";
import {
  createSync,
  FiniteNumber,
  id,
  NonEmptyString,
  nullOr,
  sqliteTrue,
} from "../../../../../../packages/simplysync-engine/src/index";
import {
  memoryDriver,
  memoryStorage,
} from "../../../../../../packages/simplysync-engine/test/support/index";

const AccountId = id("Account");
const schema = {
  account: { id: AccountId, name: NonEmptyString },
  ledger: {
    id: id("Ledger"),
    accountId: AccountId,
    amount: FiniteNumber,
    note: nullOr(NonEmptyString),
  },
};

const name = "ts-snapshot";
const recoveryKey = createMnemonic();
// NFKC-sensitive on purpose: a "ﬁ" ligature and an A + combining ring.
const passphrase = "ﬁx-the-Åle";
const db = new Database(":memory:");
const engine = createSync({
  createSqliteDriver: () => memoryDriver(db).driver,
  secureStorage: memoryStorage({ [`${name}:mnemonic`]: recoveryKey }),
  reloadApp: () => {},
})(schema, { name });
await engine.ready;

const ok = <T>(r: { ok: true; value: T } | { ok: false }): T => {
  if (!r.ok) throw new Error("seed write failed");
  return r.value;
};
const checking = ok(engine.insert("account", { name: "Checking" }));
ok(engine.insert("ledger", { accountId: checking.id, amount: -450, note: null } as never));
ok(engine.insert("ledger", { accountId: checking.id, amount: 12.5, note: "café ☕" } as never));
const old = ok(engine.insert("account", { name: "Old" }));
ok(engine.update("account", { id: old.id, isDeleted: sqliteTrue }));
const setMeta = db.prepare(
  `insert into _sync_meta (key, value) values (?, ?) on conflict(key) do update set value = excluded.value`,
);
setMeta.run("cursor:http://relay.test", "99");
setMeta.run("epoch:http://relay.test", "epoch-1");
// Delivery state: the export must leave these out.
setMeta.run("push:http://relay.test", "zzzz");
setMeta.run("backfill:http://relay.test", "1");

const recoveryKeyed = await engine.exportDatabase();
const passphraseKeyed = await engine.exportDatabase({ passphrase });
const snapshot = JSON.parse(await decryptStringWithPassphrase(passphrase, passphraseKeyed));

console.log(
  JSON.stringify(
    {
      generatedBy: "apps/todolist/kotlin/src/test/resources/generate-typescript-snapshot.ts",
      recoveryKey,
      passphrase,
      ownerId: (await engine.appOwner)!.id,
      recoveryKeyed,
      passphraseKeyed,
      expected: { tables: snapshot.tables, meta: snapshot.meta },
    },
    null,
    2,
  ),
);
