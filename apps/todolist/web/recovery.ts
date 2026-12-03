// What the TodoList web client does when an engine refuses its owner at boot
// (docs/local-first/guide.md, "When boot refuses the recovery key"). This demo
// supplies its owner through `externalAppOwner`, so the engine can refuse it
// only as `credentialOwnerMismatch`: the saved key names a different owner
// than a device's todos. An unreadable saved key is caught earlier, by the
// browser owner store.
import { SyncInitError, type SchemaDefinition, type SyncEngine } from "@simplysync/engine";

// Only `ready` and `rekeyAppOwner` are used, neither of which depends on the schema.
type AnyEngine = Pick<SyncEngine<SchemaDefinition>, "ready" | "rekeyAppOwner">;

const refusalOf = (engine: AnyEngine): Promise<SyncInitError | null> =>
  engine.ready.then(
    () => null,
    (caught: unknown) => (caught instanceof SyncInitError ? caught : null),
  );

/** The first device whose boot refused the supplied owner, if any. */
export async function bootRefusal(
  engines: readonly AnyEngine[],
): Promise<SyncInitError | null> {
  for (const engine of engines) {
    const refusal = await refusalOf(engine);
    if (refusal) return refusal;
  }
  return null;
}

/**
 * "Start a new key and keep these todos": move each refused device's rows to
 * the owner the app now supplies. The rows are re-uploaded under that owner
 * on the next sync; the old owner's synced copy is left alone.
 */
export async function keepTodosUnderSuppliedOwner(
  engines: readonly AnyEngine[],
): Promise<void> {
  for (const engine of engines) {
    const refusal = await refusalOf(engine);
    if (refusal?.kind === "credentialOwnerMismatch") await engine.rekeyAppOwner();
  }
}
