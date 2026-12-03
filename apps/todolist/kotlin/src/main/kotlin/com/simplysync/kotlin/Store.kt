package com.simplysync.kotlin

/**
 * The local SQLite layer — the Kotlin port of the engine's store: physical schema
 * creation (with the system columns every row carries), the `_sync_*` tables, the
 * `_sync_meta` key/value store, row upserts, and value coercion against the typed
 * schema. Not internally locked — the engine serializes all access.
 */
class Store(private val schema: Schema, private val config: SyncEngineConfig) {
    companion object {
        const val OUTBOX = "_sync_outbox"
        const val SEEN = "_sync_seen"
        const val DEFERRED = "_sync_deferred"
        const val META = "_sync_meta"

        /**
         * Left by a reset that clears the per-relay keys but keeps the rows (a
         * re-key), so the database stays "has synced" for tombstone purge; only
         * a full local wipe drops it.
         */
        const val RELAY_HISTORY_KEY = "relay:history"
        private const val RELAY_HISTORY_WHERE =
            "key glob 'push:*' or key glob 'cursor:*' or key glob 'backfill:*' or key = '$RELAY_HISTORY_KEY'"

        // `_sync_meta` keys naming the owner whose rows this database holds, and
        // an owner switch in flight. An on-disk contract shared with the
        // TypeScript and Swift engines (docs/local-first/sync.md, "Identity at boot").
        const val OWNER_KEY = "owner:id"
        const val OWNER_REPLACING_KEY = "owner:replacing"
        const val OWNER_REKEYING_KEY = "owner:rekeying"
        private const val OWNER_KEY_PREFIX = "owner:"
    }

    var driver: SqliteDriver? = null

    /** Creates one physical table per schema entry plus the sync bookkeeping tables. */
    fun ensureSchema() {
        val driver = driver ?: return
        driver.exec("pragma journal_mode = WAL;")
        for (table in schema.tableNames) {
            val columns = schema.columns(table) ?: emptyMap()
            val defs = mutableListOf("\"id\" text primary key")
            for (name in columns.keys.sorted()) if (name != "id") defs.add("\"$name\" ${columns[name]!!.sqlite}")
            defs.add("\"createdAt\" text")
            defs.add("\"updatedAt\" text")
            defs.add("\"isDeleted\" integer default 0")
            driver.exec("create table if not exists \"$table\" (${defs.joinToString(", ")});")
            // Additive migration (parity with the TS engine): `create table if not
            // exists` is a no-op on an existing table, so a schema that has grown new
            // columns since the table was created would never get them. Add any missing
            // column — ALTER ADD COLUMN is metadata-only in SQLite and existing rows read
            // NULL until a write backfills them (which merges cleanly under LWW). Additive
            // only (no rename/drop) so old and new app versions stay wire-compatible.
            val present = driver.select("pragma table_info(\"$table\")")
                .mapNotNull { (it["name"] as? SqliteValue.Text)?.value }
                .toSet()
            for (name in columns.keys.sorted()) {
                if (name == "id" || name in present) continue
                driver.exec("alter table \"$table\" add column \"$name\" ${columns[name]!!.sqlite};")
            }
        }
        for (index in config.indexes) if (index.table.isNotEmpty() && index.columns.isNotEmpty()) {
            val cols = index.columns.joinToString(", ") { "\"$it\"" }
            driver.exec("create index if not exists \"${index.name}\" on \"${index.table}\" ($cols);")
        }
        driver.exec("create table if not exists \"$OUTBOX\" (event_id text primary key, envelope_json text not null, pushed_at text);")
        driver.exec("create table if not exists \"$SEEN\" (event_id text primary key);")
        driver.exec("create table if not exists \"$DEFERRED\" (event_id text primary key, payload_json text not null, retry_after_ms integer);")
        val deferredColumns = driver.select("pragma table_info(\"$DEFERRED\")")
            .mapNotNull { (it["name"] as? SqliteValue.Text)?.value }
            .toSet()
        if ("retry_after_ms" !in deferredColumns) {
            driver.exec("alter table \"$DEFERRED\" add column retry_after_ms integer;")
        }
        driver.exec(
            "create index if not exists \"${DEFERRED}_retry\" " +
                "on \"$DEFERRED\" (retry_after_ms, event_id);",
        )
        driver.exec("create table if not exists \"$META\" (key text primary key, value text not null);")
    }

    fun getMeta(key: String): String? {
        val rows = driver?.select("select value from \"$META\" where key = ?", listOf(SqliteValue.Text(key))) ?: return null
        return (rows.firstOrNull()?.get("value") as? SqliteValue.Text)?.value
    }

    fun setMeta(key: String, value: String) {
        driver?.exec(
            "insert into \"$META\" (key, value) values (?, ?) on conflict(key) do update set value = excluded.value",
            listOf(SqliteValue.Text(key), SqliteValue.Text(value)),
        )
    }

    fun deleteMeta(key: String) {
        driver?.exec("delete from \"$META\" where key = ?", listOf(SqliteValue.Text(key)))
    }

    fun hasRelayHistory(): Boolean =
        driver?.select("select 1 from \"$META\" where $RELAY_HISTORY_WHERE limit 1")?.isNotEmpty() == true

    // Which owner's rows this database holds. Boot compares it with the
    // credential it is about to use, so a lost, corrupted or swapped credential
    // cannot silently adopt another owner's rows. The two switch keys name the
    // owner a credential write is moving to, written before that write: secure
    // storage and SQLite cannot share a transaction, and these let boot tell an
    // interrupted switch from a credential swapped underneath the rows.
    // Device-local: never exported, ignored on import.

    fun clearOwnerSwitch() {
        driver?.exec(
            "delete from \"$META\" where key in (?, ?)",
            listOf(SqliteValue.Text(OWNER_REPLACING_KEY), SqliteValue.Text(OWNER_REKEYING_KEY)),
        )
    }

    // No transaction needed: a stop between the two leaves a switch key beside
    // a marker that already matches, which the next boot clears.
    fun setOwnerMarker(ownerId: String) {
        setMeta(OWNER_KEY, ownerId)
        clearOwnerSwitch()
    }

    /**
     * One switch at a time. A key left by an earlier, abandoned switch to the
     * same owner must not decide how boot finishes this one: `replacing`
     * empties the database, `rekeying` keeps every row.
     */
    fun markOwnerSwitch(key: String, ownerId: String) {
        val driver = driver ?: return
        driver.transaction {
            clearOwnerSwitch()
            setMeta(key, ownerId)
        }
    }

    /**
     * Evidence that a database without a marker (written before markers
     * existed) already belonged to an owner: app rows, or relay history.
     */
    fun holdsOwnerData(): Boolean {
        val driver = driver ?: return false
        return hasRelayHistory() ||
            driver.select("select 1 from \"$META\" where key glob 'epoch:*' limit 1").isNotEmpty() ||
            schema.tableNames.any { driver.select("select 1 from \"$it\" limit 1").isNotEmpty() }
    }

    /**
     * Drop every row and all sync state in one transaction, then write the
     * meta an owner switch starts from. [ownerId], when given, becomes the
     * marker, so the empty database is claimed atomically.
     */
    fun replaceWithEmpty(ownerId: String?, profileMarker: String) {
        val driver = driver ?: return
        driver.transaction {
            wipeLocalData()
            setMeta(LEGACY_IMPORTED_KEY, "3")
            setMeta(MNEMONIC_PROFILE_META, profileMarker)
            if (ownerId != null) setMeta(OWNER_KEY, ownerId)
        }
    }

    fun deferRemoteEvent(eventId: String, payloadJson: String, retryAfterMs: Long? = null) {
        driver?.exec(
            "insert or replace into \"$DEFERRED\" " +
                "(event_id, payload_json, retry_after_ms) values (?, ?, ?)",
            listOf(
                SqliteValue.Text(eventId),
                SqliteValue.Text(payloadJson),
                retryAfterMs?.let(SqliteValue::Integer) ?: SqliteValue.Null,
            ),
        )
    }

    fun opaqueDeferredEvents(afterEventId: String?, limit: Int): List<Pair<String, String>> {
        val driver = driver ?: return emptyList()
        val sql: String
        val args: List<SqliteValue>
        if (afterEventId == null) {
            sql = "select event_id, payload_json from \"$DEFERRED\" " +
                "where retry_after_ms is null order by event_id asc limit ?"
            args = listOf(SqliteValue.Integer(limit.toLong()))
        } else {
            sql = "select event_id, payload_json from \"$DEFERRED\" " +
                "where retry_after_ms is null and event_id > ? " +
                "order by event_id asc limit ?"
            args = listOf(SqliteValue.Text(afterEventId), SqliteValue.Integer(limit.toLong()))
        }
        return driver.select(sql, args).mapNotNull { row ->
            val eventId = (row["event_id"] as? SqliteValue.Text)?.value ?: return@mapNotNull null
            val payloadJson = (row["payload_json"] as? SqliteValue.Text)?.value ?: return@mapNotNull null
            eventId to payloadJson
        }
    }

    fun dueDeferredEvents(nowMs: Long, limit: Int): List<Pair<String, String>> = driver?.select(
        "select event_id, payload_json from \"$DEFERRED\" " +
            "where retry_after_ms is not null and retry_after_ms <= ? " +
            "order by retry_after_ms asc, event_id asc limit ?",
        listOf(SqliteValue.Integer(nowMs), SqliteValue.Integer(limit.toLong())),
    )?.mapNotNull { row ->
        val eventId = (row["event_id"] as? SqliteValue.Text)?.value ?: return@mapNotNull null
        val payloadJson = (row["payload_json"] as? SqliteValue.Text)?.value ?: return@mapNotNull null
        eventId to payloadJson
    } ?: emptyList()

    fun dropDeferredEvent(eventId: String) {
        driver?.exec(
            "delete from \"$DEFERRED\" where event_id = ?",
            listOf(SqliteValue.Text(eventId)),
        )
    }

    /**
     * Bound the outbox (a send queue, not an archive; parity with the TS engine):
     * drop events confirmed delivered to EVERY current relay. The lowest per-relay
     * push cursor (`push:<base>` in meta) is the highest event id every relay has
     * acked; events at or below it are fully delivered and safe to forget. A relay
     * with no cursor yet (just added) makes the minimum "" so nothing is pruned —
     * it still needs the backlog. Returns rows pruned.
     */
    fun pruneOutbox(relayBases: List<String>): Int {
        val driver = driver ?: return 0
        if (relayBases.isEmpty()) return 0
        val bound = relayBases.map { getMeta("push:$it") ?: "" }.minOrNull() ?: ""
        if (bound.isEmpty()) return 0
        val count = (
            driver.select(
                "select count(*) as c from \"$OUTBOX\" where event_id <= ?",
                listOf(SqliteValue.Text(bound)),
            ).firstOrNull()?.get("c") as? SqliteValue.Integer
            )?.value?.toInt() ?: 0
        if (count > 0) {
            driver.exec("delete from \"$OUTBOX\" where event_id <= ?", listOf(SqliteValue.Text(bound)))
            // A relay this device pushed to before but is not configured right now
            // could not have received what was just forgotten. Its push cursor
            // would otherwise vouch for it on re-add ("already seeded, skip the
            // backfill") and the relay would silently lack every event pruned
            // while it was away. Drop that vouching so re-adding it re-seeds; its
            // pull cursor stays — the relay's own log did not move.
            val remembered = driver.select("select key from \"$META\" where key glob 'push:*'")
                .mapNotNull { (it["key"] as? SqliteValue.Text)?.value?.removePrefix("push:") }
            for (base in remembered) {
                if (base in relayBases) continue
                deleteMeta("push:$base")
                deleteMeta("backfill:$base")
            }
        }
        return count
    }

    /**
     * Re-key: keep every app row, tombstone and deferred event, forget what
     * belongs to the old owner's relay accounts. The outbox goes whole — this
     * engine seals at write time, so every queued envelope is encrypted for the
     * old owner and names its ownerId; no relay would take it for the new one —
     * and so do the seen set and every relay's `cursor:`, `push:`, `backfill:`
     * and `epoch:` keys, configured or merely remembered. With no `push:` or
     * `backfill:` marker left, the next pass re-seeds each relay through the
     * ordinary backfill, sealed under whichever owner is current by then.
     *
     * Safe under either owner, which is what lets the engine run it before the
     * new credential is durable: under the old owner it is a wiped-relay
     * re-seed that the relays dedupe by event id.
     */
    fun resetOwnerSyncState() {
        val driver = driver ?: return
        driver.transaction {
            // The old owner's other devices may still hold rows these tombstones
            // deleted, and may join the new owner keeping them.
            driver.exec(
                "insert or replace into \"$META\" (key, value) select ?, '1' " +
                    "where exists (select 1 from \"$META\" where $RELAY_HISTORY_WHERE)",
                listOf(SqliteValue.Text(RELAY_HISTORY_KEY)),
            )
            driver.exec("delete from \"$OUTBOX\"")
            driver.exec("delete from \"$SEEN\"")
            driver.exec(
                "delete from \"$META\" where key glob 'cursor:*' or key glob 'push:*' " +
                    "or key glob 'backfill:*' or key glob 'epoch:*'",
            )
        }
    }

    /**
     * Whether [base] already holds everything this device would send it: its
     * backfill ran and nothing in the outbox sits above its push high-water
     * mark. This engine records no per-event acknowledgements, so the mark is
     * the whole delivery record; outbox ids are this device's HLCs (or rows'
     * own, re-emitted by the backfill before any push), so "nothing above the
     * mark" means nothing left to send.
     */
    fun relayCaughtUp(base: String): Boolean {
        val driver = driver ?: return false
        if (getMeta("backfill:$base") == null) return false
        return driver.select(
            "select 1 from \"$OUTBOX\" where event_id > ? limit 1",
            listOf(SqliteValue.Text(getMeta("push:$base") ?: "")),
        ).isEmpty()
    }

    /**
     * Whether an event id already sits in the outbox. The write path asks this only
     * for caller-supplied HLCs; engine-minted ones are unique by construction.
     */
    fun hasQueuedEvent(eventId: String): Boolean =
        driver?.select(
            "select 1 from \"$OUTBOX\" where event_id = ?",
            listOf(SqliteValue.Text(eventId)),
        )?.isNotEmpty() == true

    /**
     * Reclaim local storage by hard-deleting soft-deleted rows (tombstones) older than
     * [olderThanMs] (parity with the TS engine). Safe: the grace window lets the deletion
     * replicate first; when [requirePushed] (relays configured), a tombstone whose delete
     * event is still pending in the outbox is kept; the relay retains tombstones so a
     * re-sync re-applies them — synced peers are never resurrected. Returns rows purged.
     */
    fun purgeDeleted(olderThanMs: Long, nowMs: Long, requirePushed: Boolean): Int {
        val driver = driver ?: return 0
        val cutoff = nowMs - olderThanMs
        var purged = 0
        for (table in schema.tableNames) {
            val rows = driver.select("select id, updatedAt from \"$table\" where isDeleted = 1")
            for (row in rows) {
                val id = (row["id"] as? SqliteValue.Text)?.value ?: continue
                val updatedAt = (row["updatedAt"] as? SqliteValue.Text)?.value ?: continue
                val millis = Hlc.parse(updatedAt)?.first ?: continue
                if (millis > cutoff) continue // too new -> keep
                if (requirePushed) {
                    val pending = driver.select(
                        "select 1 from \"$OUTBOX\" where event_id = ? and pushed_at is null limit 1",
                        listOf(SqliteValue.Text(updatedAt)),
                    )
                    if (pending.isNotEmpty()) continue // delete not yet on the relay -> keep
                }
                driver.exec("delete from \"$table\" where id = ?", listOf(SqliteValue.Text(id)))
                purged++
            }
        }
        return purged
    }

    fun wipeLocalData() {
        val driver = driver ?: return
        for (table in schema.tableNames) driver.exec("delete from \"$table\"")
        driver.exec("delete from \"$OUTBOX\"")
        driver.exec("delete from \"$SEEN\"")
        driver.exec("delete from \"$DEFERRED\"")
        driver.exec("delete from \"$META\"")
    }

    /** Upsert a full row (`insert … on conflict(id) do update`). */
    fun writeRow(table: String, row: Map<String, JsonValue>) {
        val driver = driver ?: return
        val keys = row.keys.toList()
        val cols = keys.joinToString(", ") { "\"$it\"" }
        val placeholders = keys.joinToString(", ") { "?" }
        val updates = keys.filter { it != "id" }.joinToString(", ") { "\"$it\" = excluded.\"$it\"" }
        driver.exec(
            "insert into \"$table\" ($cols) values ($placeholders) on conflict(\"id\") do update set $updates",
            keys.map { row[it]!!.toSqlite() },
        )
    }

    /** Validate + collect the columns present in `values`; first error wins. */
    fun coerceValues(table: String, values: Map<String, JsonValue>): Pair<Map<String, JsonValue>, String?> {
        val row = LinkedHashMap<String, JsonValue>()
        for ((name, type) in schema.columns(table) ?: emptyMap()) {
            val value = values[name] ?: continue
            if (value is JsonValue.Null) {
                if (type.nullable) { row[name] = JsonValue.Null; continue }
                return row to "$table.$name: ${type.name} must not be null."
            }
            type.validate(value)?.let { return row to "$table.$name: $it" }
            row[name] = value
        }
        return row to null
    }

    /**
     * Project a remote payload onto the local schema. Unknown columns are
     * dropped for forward compatibility. A SQLite NULL in a non-null typed
     * column represents an omitted field, so leave it out instead of rejecting
     * the whole remote row.
     */
    fun projectRemoteRow(table: String, values: Map<String, JsonValue>): Pair<Map<String, JsonValue>, String?> {
        val row = LinkedHashMap<String, JsonValue>()
        for ((name, type) in schema.columns(table) ?: emptyMap()) {
            val value = values[name] ?: continue
            if (value is JsonValue.Null) {
                if (type.nullable) row[name] = JsonValue.Null
                continue
            }
            type.validate(value)?.let { return row to "$table.$name: $it" }
            row[name] = value
        }
        for (name in listOf("id", "createdAt", "updatedAt", "isDeleted")) {
            val value = values[name] ?: continue
            val message = when (name) {
                "id" -> if (value is JsonValue.Str && value.value.isNotEmpty()) null else "Expected a non-empty id string."
                "createdAt" -> if (value is JsonValue.Str) null else "Expected a string."
                "updatedAt" -> if (value is JsonValue.Str && Hlc.parse(value.value) != null) null else "Expected a valid SimplySync HLC."
                else -> if (value is JsonValue.IntVal && (value.value == 0L || value.value == 1L)) null else "Expected a SQLite boolean (0 or 1)."
            }
            if (message != null) return row to "$table.$name: $message"
            row[name] = value
        }
        return row to null
    }

    fun readRow(table: String, id: String): Map<String, SqliteValue>? =
        driver?.select("select * from \"$table\" where id = ?", listOf(SqliteValue.Text(id)))?.firstOrNull()

    // ----- Snapshot (exportDatabase / importDatabase) ---------------------------

    /**
     * What a snapshot may carry between devices — the TypeScript rule plus this
     * port's device-local keys. `push:`/`backfill:` say what THIS device's
     * outbox delivered, and the outbox is not in the file: carrying them would
     * make the importer skip re-seeding relays that never got the exporter's
     * pending edits. The profile marker is rewritten from the adopted
     * credential, the `owner:` keys describe this device's database, and the
     * deferred-scan keys describe a table that starts empty.
     */
    private fun isPortableMetaKey(key: String): Boolean =
        !key.startsWith("push:") && !key.startsWith("backfill:") &&
            !key.startsWith("deferred:opaque:") &&
            !key.startsWith(OWNER_KEY_PREFIX) &&
            key != MNEMONIC_PROFILE_META && key != LEGACY_IMPORTED_KEY

    /**
     * Every row of every schema table (tombstones and system columns included)
     * and the portable meta, read in ONE transaction so cursors can't run ahead
     * of the rows they describe while another connection commits. Returns the
     * canonical-JSON `DbSnapshot`; [credentials] are its identity fields.
     */
    fun exportSnapshot(credentials: Map<String, String>, exportedAt: String): String {
        val driver = driver ?: throw EngineException("Database not ready.")
        val tables = LinkedHashMap<String, JsonValue>()
        val meta = LinkedHashMap<String, JsonValue>()
        driver.transaction {
            for (table in schema.tableNames) {
                tables[table] = JsonValue.Arr(
                    driver.select("select * from \"$table\"").map { row -> JsonValue.Obj(row.mapValues { it.value.toJson() }) },
                )
            }
            for (row in driver.select("select key, value from \"$META\"")) {
                val key = (row["key"] as? SqliteValue.Text)?.value ?: continue
                val value = (row["value"] as? SqliteValue.Text)?.value ?: continue
                if (isPortableMetaKey(key)) meta[key] = JsonValue.Str(value)
            }
        }
        val fields = linkedMapOf<String, JsonValue>(
            "format" to JsonValue.Str(SnapshotCrypto.FORMAT),
            "version" to JsonValue.IntVal(1),
            "exportedAt" to JsonValue.Str(exportedAt),
            "tables" to JsonValue.Obj(tables),
            "meta" to JsonValue.Obj(meta),
        )
        for ((name, value) in credentials) fields[name] = JsonValue.Str(value)
        return JsonValue.Obj(fields).canonical()
    }

    /** A decrypted snapshot that passed [parseSnapshot]: rows already projected onto this schema. */
    class ParsedSnapshot(
        val recoveryKey: String?,
        val mnemonic: String?,
        val legacyEvoluMnemonic: String?,
        val rows: Map<String, List<Map<String, JsonValue>>>,
        val meta: Map<String, String>,
    )

    /**
     * Parse and validate the whole snapshot before anything changes — the
     * port of TypeScript's `isDbSnapshot` + `validateSnapshot`. The credential
     * lives outside SQLite, so a malformed file must be refused here, not by a
     * rolled-back transaction after the credential was already swapped. A table
     * this schema does not know is checked for shape and then ignored; unknown
     * columns are dropped and missing ones read NULL, as on the relay path.
     */
    fun parseSnapshot(plaintext: String): ParsedSnapshot {
        val root = runCatching { JsonValue.from(kotlinx.serialization.json.Json.parseToJsonElement(plaintext)) }
            .getOrElse { throw EngineException("Backup contents are corrupted.") }
        val fields = (root as? JsonValue.Obj)?.fields
        fun optionalString(name: String): String? = when (val v = fields?.get(name)) {
            null -> null
            is JsonValue.Str -> v.value
            else -> throw EngineException("Backup contents are not recognized.")
        }
        val tables = (fields?.get("tables") as? JsonValue.Obj)?.fields
        val meta = (fields?.get("meta") as? JsonValue.Obj)?.fields
        val recoveryKey = optionalString("recoveryKey")
        val mnemonic = optionalString("mnemonic")
        val legacy = optionalString(LEGACY_EVOLU_MNEMONIC_FIELD)
        if (
            fields == null || (fields["format"] as? JsonValue.Str)?.value != SnapshotCrypto.FORMAT ||
            (fields["version"] as? JsonValue.IntVal)?.value != 1L || fields["exportedAt"] !is JsonValue.Str ||
            (recoveryKey == null && mnemonic == null && legacy == null) || tables == null || meta == null
        ) {
            throw EngineException("Backup contents are not recognized.")
        }
        val portableMeta = LinkedHashMap<String, String>()
        for ((key, value) in meta) {
            val text = (value as? JsonValue.Str)?.value ?: throw EngineException("Backup metadata $key must be a string.")
            // Snapshots from builds before the filter (or another port) may carry these.
            if (isPortableMetaKey(key)) portableMeta[key] = text
        }
        val rows = LinkedHashMap<String, List<Map<String, JsonValue>>>()
        for ((table, value) in tables) {
            val items = (value as? JsonValue.Arr)?.items
                ?: throw EngineException("Backup table $table must contain an array of rows.")
            val projected = ArrayList<Map<String, JsonValue>>(items.size)
            val seenIds = HashSet<String>()
            for (item in items) {
                val row = (item as? JsonValue.Obj)?.fields ?: throw EngineException("Backup table $table contains a malformed row.")
                if (!schema.has(table)) continue // a newer schema's table stays out
                val (written, error) = projectRemoteRow(table, row)
                if (error != null) throw EngineException(error)
                for (name in listOf("id", "createdAt", "updatedAt", "isDeleted")) {
                    if (name !in written) throw EngineException("Backup row $table is missing $name.")
                }
                val id = (written.getValue("id") as JsonValue.Str).value
                // Rows are upserted by id, so a duplicate would silently collapse.
                if (!seenIds.add(id)) throw EngineException("Backup table $table contains duplicate id $id.")
                projected += written
            }
            if (schema.has(table)) rows[table] = projected
        }
        return ParsedSnapshot(recoveryKey, mnemonic, legacy, rows, portableMeta)
    }

    /**
     * Replace all local data with a parsed snapshot in one transaction: the
     * four internal tables start clean (no outbox, seen set or deferred events,
     * no `push:`/`backfill:` marker, so every relay is re-seeded from the rows)
     * and every row is written verbatim, keeping its `updatedAt` HLC for LWW.
     * The database is then marked as [ownerId]'s in the same transaction.
     */
    fun importSnapshot(snapshot: ParsedSnapshot, profileMarker: String, ownerId: String) {
        val driver = driver ?: throw EngineException("Database not ready.")
        driver.transaction {
            wipeLocalData()
            for ((table, rows) in snapshot.rows) for (row in rows) writeRow(table, row)
            for ((key, value) in snapshot.meta) setMeta(key, value)
            setMeta(MNEMONIC_PROFILE_META, profileMarker)
            setMeta(LEGACY_IMPORTED_KEY, "3")
            setMeta(OWNER_KEY, ownerId)
        }
    }
}

/**
 * The snapshot field a Kotlin owner on [MnemonicIdentityProfile.EVOLU_LEGACY_V1]
 * exports its phrase under, instead of `recoveryKey`/`mnemonic`. Engines that
 * only know the SimplySync profile would derive a different owner from the
 * phrase; without the standard fields they refuse the file instead.
 */
internal const val LEGACY_EVOLU_MNEMONIC_FIELD = "legacyEvoluMnemonic"
internal const val LEGACY_IMPORTED_KEY = "legacyImported"
