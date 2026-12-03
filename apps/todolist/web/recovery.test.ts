// The refused-owner path of the TodoList web client, headless: sql.js + the
// engine, as in smoke.test.ts. A device whose saved key was replaced keeps its
// todos only when the user asks to.
import { afterAll, expect, test } from "bun:test";
import { createSync, type SyncEngine } from "@simplysync/engine";
import {
  closeSqlJsDatabases,
  createBrowserOwnerStore,
  createSqlJsDriverFactory,
  persistNow,
} from "@simplysync/browser";
import { schema, type TodoSchema } from "./schema";
import { createTodoListQuery } from "./todo-query";
import { bootRefusal, keepTodosUnderSuppliedOwner } from "./recovery";
import { memorySecureStorage, memorySnapshotStore } from "./test-support";

const WASM_PATH = Bun.resolveSync("sql.js/dist/sql-wasm.wasm", import.meta.dir);
const NAME = "todolist-web-recovery";
const store = memorySnapshotStore();
// Mint phrases the way the app does.
const createMnemonic = () =>
  createBrowserOwnerStore(memorySecureStorage()).rotateRecoveryKey();

function device(phrase: string): SyncEngine<TodoSchema> {
  return createSync({
    createSqliteDriver: createSqlJsDriverFactory({
      store,
      locateFile: () => WASM_PATH,
      writerLock: "disabled",
    }),
    secureStorage: memorySecureStorage(),
    reloadApp: () => undefined,
  })(schema, {
    name: NAME,
    externalAppOwner: { id: "", mnemonic: phrase, writeKey: "" },
  });
}

async function reboot(phrase: string): Promise<SyncEngine<TodoSchema>> {
  await persistNow();
  await closeSqlJsDatabases(NAME);
  return device(phrase);
}

afterAll(async () => {
  await closeSqlJsDatabases();
});

test("a replaced saved key is refused, then keeps the todos only on request", async () => {
  const first = device(await createMnemonic());
  await first.ready;
  first.insert("todo", { title: "Buy milk", done: 0 });
  first.close();

  const replaced = await createMnemonic();
  const refused = await reboot(replaced);
  expect((await bootRefusal([refused]))?.kind).toBe("credentialOwnerMismatch");
  expect(refused.insert("todo", { title: "lost?", done: 0 }).ok).toBe(false);

  await keepTodosUnderSuppliedOwner([refused]);
  expect(refused.getQueryRows(createTodoListQuery(refused)).map((r) => r.title)).toEqual([
    "Buy milk",
  ]);
  refused.close();

  const healed = await reboot(replaced);
  expect(await bootRefusal([healed])).toBeNull();
  expect(healed.getQueryRows(createTodoListQuery(healed)).map((r) => r.title)).toEqual([
    "Buy milk",
  ]);
  healed.close();
});
