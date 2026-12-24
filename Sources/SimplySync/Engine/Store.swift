import Foundation

/// The local SQLite layer — the Swift port of the engine's store: physical schema
/// creation (with the system columns every row carries), the `_sync_*` tables,
/// the `_sync_meta` key/value store, row upserts, and value coercion against the
/// typed schema. Not internally locked — the engine serializes all access.
final class Store {
    static let outboxTable = "_sync_outbox"
    static let seenTable = "_sync_seen"
    static let deferredTable = "_sync_deferred"
    static let metaTable = "_sync_meta"

    private let schema: Schema
    private let config: SyncEngineConfig
    var driver: SqliteDriver?

    init(schema: Schema, config: SyncEngineConfig) {
        self.schema = schema
        self.config = config
    }

    /// Creates one physical table per schema entry — `id` primary key, the typed
    /// columns, then the three system columns — plus the sync bookkeeping tables.
    func ensureSchema() throws {
        guard let driver else { return }
        try driver.exec("pragma journal_mode = WAL;")
        for table in schema.tableNames {
            let columns = schema.columns(of: table) ?? [:]
            var defs = ["\"id\" text primary key"]
            for name in columns.keys.sorted() where name != "id" {
                defs.append("\"\(name)\" \(columns[name]!.sqlite)")
            }
            defs.append("\"createdAt\" text")
            defs.append("\"updatedAt\" text")
            defs.append("\"isDeleted\" integer default 0")
            try driver.exec("create table if not exists \"\(table)\" (\(defs.joined(separator: ", ")));")
            // Additive migration (parity with the TS/Kotlin engines): `create table if
            // not exists` is a no-op on an existing table, so a schema that has grown new
            // columns since the table was created would never get them. Add any missing
            // column — ALTER ADD COLUMN is metadata-only in SQLite and existing rows read
            // NULL until a write backfills them (merges cleanly under LWW). Additive only
            // (no rename/drop) so old and new app versions stay wire-compatible.
            let present = Set(try driver.select("pragma table_info(\"\(table)\")").compactMap {
                row -> String? in
                if case .text(let n)? = row["name"] { return n } else { return nil }
            })
            for name in columns.keys.sorted() where name != "id" && !present.contains(name) {
                try driver.exec("alter table \"\(table)\" add column \"\(name)\" \(columns[name]!.sqlite);")
            }
        }
        for index in config.indexes where !index.table.isEmpty && !index.columns.isEmpty {
            let cols = index.columns.map { "\"\($0)\"" }.joined(separator: ", ")
            try driver.exec("create index if not exists \"\(index.name)\" on \"\(index.table)\" (\(cols));")
        }
        try driver.exec("create table if not exists \"\(Self.outboxTable)\" (event_id text primary key, envelope_json text not null, pushed_at text);")
        try driver.exec("create table if not exists \"\(Self.seenTable)\" (event_id text primary key);")
        try driver.exec("create table if not exists \"\(Self.deferredTable)\" (event_id text primary key, payload_json text not null, retry_after_ms integer);")
        let deferredColumns = Set(try driver.select(
            "pragma table_info(\"\(Self.deferredTable)\")").compactMap { row -> String? in
                if case .text(let name)? = row["name"] { return name }
                return nil
            })
        if !deferredColumns.contains("retry_after_ms") {
            try driver.exec(
                "alter table \"\(Self.deferredTable)\" add column retry_after_ms integer;")
        }
        try driver.exec(
            "create index if not exists \"\(Self.deferredTable)_retry\" "
                + "on \"\(Self.deferredTable)\" (retry_after_ms, event_id);")
        try driver.exec("create table if not exists \"\(Self.metaTable)\" (key text primary key, value text not null);")
    }

    func getMeta(_ key: String) -> String? {
        guard let driver, let rows = try? driver.select(
            "select value from \"\(Self.metaTable)\" where key = ?", [.text(key)]),
            case .text(let v)? = rows.first?["value"] else { return nil }
        return v
    }

    func setMeta(_ key: String, _ value: String) {
        try? driver?.exec(
            "insert into \"\(Self.metaTable)\" (key, value) values (?, ?) on conflict(key) do update set value = excluded.value",
            [.text(key), .text(value)])
    }

    func deleteMeta(_ key: String) {
        try? driver?.exec(
            "delete from \"\(Self.metaTable)\" where key = ?", [.text(key)])
    }

    /// Left by a reset that clears the per-relay keys but keeps the rows (a
    /// re-key), so the database stays "has synced" for tombstone purge; only a
    /// full local wipe drops it.
    static let relayHistoryKey = "relay:history"
    private static let relayHistoryWhere =
        "key glob 'push:*' or key glob 'cursor:*' or key glob 'backfill:*' or key glob 'epoch:*' "
            + "or key = '\(relayHistoryKey)'"

    func hasRelayHistory() -> Bool {
        guard let rows = try? driver?.select(
            "select 1 from \"\(Self.metaTable)\" where \(Self.relayHistoryWhere) limit 1")
        else { return false }
        return !rows.isEmpty
    }

    // MARK: - Owner marker

    // Which owner's rows this database holds, and an owner switch in flight
    // (docs/local-first/sync.md, "Identity at boot"): an on-disk contract
    // shared with the TypeScript and Kotlin engines. Boot compares the marker
    // with the credential it is about to use, so a lost, corrupted or swapped
    // credential cannot silently adopt another owner's rows. The switch keys
    // name the owner a credential write is moving to, written before that
    // write: secure storage and SQLite cannot share a transaction, and these
    // let boot tell an interrupted switch from a credential swapped underneath
    // the rows. Device-local: never exported, ignored on import.
    static let ownerKey = "owner:id"
    static let ownerReplacingKey = "owner:replacing"
    static let ownerRekeyingKey = "owner:rekeying"

    func ownerMarker() -> (owner: String?, replacing: String?, rekeying: String?) {
        (getMeta(Self.ownerKey), getMeta(Self.ownerReplacingKey), getMeta(Self.ownerRekeyingKey))
    }

    func clearOwnerSwitch() {
        try? driver?.exec(
            "delete from \"\(Self.metaTable)\" where key in (?, ?)",
            [.text(Self.ownerReplacingKey), .text(Self.ownerRekeyingKey)])
    }

    /// No transaction needed: a stop between the two leaves a switch key
    /// beside a marker that already matches, which the next boot clears.
    func setOwnerMarker(_ ownerId: String) {
        setMeta(Self.ownerKey, ownerId)
        clearOwnerSwitch()
    }

    /// One switch at a time: a key left by an earlier, abandoned switch to the
    /// same owner must not decide how boot finishes this one (`replacing`
    /// empties the database, `rekeying` keeps every row).
    func markOwnerSwitch(_ key: String, _ ownerId: String) throws {
        guard let driver else { throw EngineError.databaseNotReady }
        try driver.transaction {
            try driver.exec(
                "delete from \"\(Self.metaTable)\" where key in (?, ?)",
                [.text(Self.ownerReplacingKey), .text(Self.ownerRekeyingKey)])
            try driver.exec(
                "insert or replace into \"\(Self.metaTable)\" (key, value) values (?, ?)",
                [.text(key), .text(ownerId)])
        }
    }

    /// Evidence that a database without a marker (written before markers
    /// existed) already belonged to an owner: app rows, or relay history.
    func holdsOwnerData() -> Bool {
        guard let driver else { return false }
        return hasRelayHistory() || schema.tableNames.contains { table in
            !((try? driver.select("select 1 from \"\(table)\" limit 1")) ?? []).isEmpty
        }
    }

    /// Drop every row and all sync state in one transaction. `ownerId` (when
    /// given) becomes the marker, so the empty database is claimed atomically.
    /// As after any replacement, an app's one-time legacy import must not run
    /// again.
    func replaceWithEmpty(_ ownerId: String?) throws {
        guard let driver else { throw EngineError.databaseNotReady }
        try driver.transaction {
            wipeLocalData()
            setMeta("legacyImported", "3")
            if let ownerId { setMeta(Self.ownerKey, ownerId) }
        }
    }

    func deferRemoteEvent(eventId: String, payloadJson: String,
                          retryAfterMs: Int64? = nil) {
        try? driver?.exec(
            "insert or replace into \"\(Self.deferredTable)\" "
                + "(event_id, payload_json, retry_after_ms) values (?, ?, ?)",
            [.text(eventId), .text(payloadJson), retryAfterMs.map(SQLiteValue.integer) ?? .null])
    }

    func opaqueDeferredEvents(afterEventId: String?, limit: Int)
        -> [(eventId: String, payloadJson: String)] {
        let sql: String
        let arguments: [SQLiteValue]
        if let afterEventId {
            sql = "select event_id, payload_json from \"\(Self.deferredTable)\" "
                + "where retry_after_ms is null and event_id > ? "
                + "order by event_id asc limit ?"
            arguments = [.text(afterEventId), .integer(Int64(limit))]
        } else {
            sql = "select event_id, payload_json from \"\(Self.deferredTable)\" "
                + "where retry_after_ms is null order by event_id asc limit ?"
            arguments = [.integer(Int64(limit))]
        }
        guard let rows = try? driver?.select(sql, arguments) else { return [] }
        return rows.compactMap { row in
            guard case .text(let eventId)? = row["event_id"],
                  case .text(let payloadJson)? = row["payload_json"] else { return nil }
            return (eventId, payloadJson)
        }
    }

    func dueDeferredEvents(nowMs: Int64, limit: Int)
        -> [(eventId: String, payloadJson: String)] {
        guard let rows = try? driver?.select(
            "select event_id, payload_json from \"\(Self.deferredTable)\" "
                + "where retry_after_ms is not null and retry_after_ms <= ? "
                + "order by retry_after_ms asc, event_id asc limit ?",
            [.integer(nowMs), .integer(Int64(limit))]) else { return [] }
        return rows.compactMap { row in
            guard case .text(let eventId)? = row["event_id"],
                  case .text(let payloadJson)? = row["payload_json"] else { return nil }
            return (eventId, payloadJson)
        }
    }

    func dropDeferredEvent(_ eventId: String) {
        try? driver?.exec(
            "delete from \"\(Self.deferredTable)\" where event_id = ?", [.text(eventId)])
    }

    /// Bound the outbox (a send queue, not an archive; parity with the TS/Kotlin
    /// engines): drop events confirmed delivered to EVERY current relay (event_id
    /// <= the lowest per-relay push cursor). A relay with no cursor yet (just added)
    /// makes the minimum "" so nothing is pruned — it still needs the backlog.
    @discardableResult
    func pruneOutbox(_ relayBases: [String]) -> Int {
        guard let driver, !relayBases.isEmpty else { return 0 }
        let bound = relayBases.map { getMeta("push:\($0)") ?? "" }.min() ?? ""
        if bound.isEmpty { return 0 }
        var count = 0
        if let rows = try? driver.select(
            "select count(*) as c from \"\(Self.outboxTable)\" where event_id <= ?", [.text(bound)]),
            case .integer(let n)? = rows.first?["c"] {
            count = Int(n)
        }
        if count > 0 {
            try? driver.exec("delete from \"\(Self.outboxTable)\" where event_id <= ?", [.text(bound)])
            // A relay this device pushed to before but is not configured right
            // now could not have received what was just forgotten. Its push
            // cursor would otherwise vouch for it on re-add ("already seeded,
            // skip the backfill") and the relay would silently lack every event
            // pruned while it was away. Drop that vouching so re-adding it
            // re-seeds; its pull cursor stays — the relay's own log did not move.
            let remembered = (try? driver.select(
                "select key from \"\(Self.metaTable)\" where key glob 'push:*'")) ?? []
            for row in remembered {
                guard case .text(let key)? = row["key"] else { continue }
                let base = String(key.dropFirst("push:".count))
                if relayBases.contains(base) { continue }
                deleteMeta("push:\(base)")
                deleteMeta("backfill:\(base)")
                deleteMeta("tooLarge:\(base)")
            }
        }
        return count
    }

    /// Remember events passed over because `base` finds them too large to store.
    func passOver(_ eventIds: [String], base: String) {
        guard !eventIds.isEmpty else { return }
        let known = getMeta("tooLarge:\(base)")?.split(separator: "\n").map(String.init) ?? []
        setMeta("tooLarge:\(base)", Set(known + eventIds).sorted().joined(separator: "\n"))
    }

    /// How many live rows `base` lacks because they are too large for it. An
    /// event whose row was changed since, here or on another device, or was
    /// deleted, no longer matters and is forgotten.
    func leftBehind(_ base: String) -> Int {
        let key = "tooLarge:\(base)"
        guard let ids = getMeta(key)?.split(separator: "\n").map(String.init) else { return 0 }
        let live = ids.filter { id in
            schema.tableNames.contains { table in
                // A failed read counts as live: never forget a row by mistake.
                (try? driver?.select(
                    "select 1 from \"\(table)\" where \"updatedAt\" = ? and \"isDeleted\" = 0 limit 1",
                    [.text(id)]))?.isEmpty != true
            }
        }
        if live.isEmpty { deleteMeta(key) } else if live.count < ids.count { setMeta(key, live.joined(separator: "\n")) }
        return live.count
    }

    /// Whether an event id already sits in the outbox. The write path asks this
    /// only for caller-supplied HLCs; engine-minted ones are unique by
    /// construction.
    func hasQueuedEvent(_ eventId: String) -> Bool {
        guard let rows = try? driver?.select(
            "select 1 from \"\(Self.outboxTable)\" where event_id = ?", [.text(eventId)])
        else { return false }
        return !rows.isEmpty
    }

    /// Reclaim local storage by hard-deleting soft-deleted rows (tombstones) older than
    /// [olderThanMs] (parity with the TS/Kotlin engines). Safe: the grace window lets the
    /// deletion replicate first; when [requirePushed] (relays configured), a tombstone whose
    /// delete event is still pending in the outbox is kept; the relay retains tombstones so
    /// a re-sync re-applies them — synced peers are never resurrected. Returns rows purged.
    @discardableResult
    func purgeDeleted(olderThanMs: Int64, nowMs: Int64, requirePushed: Bool) -> Int {
        guard let driver else { return 0 }
        let cutoff = nowMs - olderThanMs
        var purged = 0
        for table in schema.tableNames {
            guard let rows = try? driver.select(
                "select id, updatedAt from \"\(table)\" where isDeleted = 1") else { continue }
            for row in rows {
                guard case .text(let id)? = row["id"], case .text(let updatedAt)? = row["updatedAt"]
                else { continue }
                guard let parsed = HLC.parse(updatedAt) else { continue }
                if parsed.millis > cutoff { continue } // too new -> keep
                if requirePushed {
                    if let pending = try? driver.select(
                        "select 1 from \"\(Self.outboxTable)\" where event_id = ? and pushed_at is null limit 1",
                        [.text(updatedAt)]), !pending.isEmpty { continue } // not on the relay yet
                }
                try? driver.exec("delete from \"\(table)\" where id = ?", [.text(id)])
                purged += 1
            }
        }
        return purged
    }

    /// Set by a re-key: the next backfill queues the opaque deferred events
    /// (newer-schema payloads, unknown tables) under whichever owner it runs as.
    static let carryDeferredKey = "rekey:carryDeferred"

    /// Re-key: keep every app row, tombstone and deferred event, forget what
    /// belongs to the old owner's relay accounts. The outbox goes whole — its
    /// envelopes are sealed under the old owner's key and name its ownerId, so
    /// they must never be pushed for the new one — and so do the seen set and
    /// every relay's `cursor:`/`push:`/`backfill:`/`epoch:` key, configured or
    /// merely remembered. The next pass re-seeds each relay through the
    /// ordinary backfill, one upsert per current row, unsent edits included.
    ///
    /// Opaque deferred events cannot be rebuilt from rows, and this engine
    /// only stores sealed envelopes, so instead of queueing them unsealed (as
    /// the TypeScript engine does) the reset leaves a durable marker in the
    /// same transaction and the backfill seals them under the owner it runs
    /// as. Safe under either owner: a stop before the new credential is saved
    /// boots the old owner, whose relays dedupe the re-seed.
    func resetOwnerSyncState() throws {
        guard let driver else { return }
        try driver.transaction {
            // The old owner's other devices may still hold rows these tombstones
            // deleted, and may join the new owner keeping them.
            try driver.exec(
                "insert or replace into \"\(Self.metaTable)\" (key, value) select ?, '1' "
                    + "where exists (select 1 from \"\(Self.metaTable)\" where \(Self.relayHistoryWhere))",
                [.text(Self.relayHistoryKey)])
            try driver.exec("delete from \"\(Self.outboxTable)\"")
            try driver.exec("delete from \"\(Self.seenTable)\"")
            try driver.exec(
                "delete from \"\(Self.metaTable)\" where key glob 'cursor:*' or key glob 'push:*' "
                    + "or key glob 'backfill:*' or key glob 'epoch:*' or key glob 'tooLarge:*'")
            try driver.exec(
                "insert or replace into \"\(Self.metaTable)\" (key, value) values (?, '1')",
                [.text(Self.carryDeferredKey)])
        }
    }

    /// Whether `base` already holds everything this device would send it: its
    /// backfill ran and no outbox event sits above its push high-water mark.
    /// The Swift outbox seals on write and tracks delivery per relay by that
    /// mark, so this is the whole of the TypeScript `relayCaughtUp`.
    func relayCaughtUp(_ base: String) -> Bool {
        guard getMeta("backfill:\(base)") != nil,
              let rows = try? driver?.select(
                "select 1 from \"\(Self.outboxTable)\" where event_id > ? limit 1",
                [.text(getMeta("push:\(base)") ?? "")])
        else { return false }
        return rows.isEmpty
    }

    func wipeLocalData() {
        guard let driver else { return }
        for table in schema.tableNames { try? driver.exec("delete from \"\(table)\"") }
        try? driver.exec("delete from \"\(Self.outboxTable)\"")
        try? driver.exec("delete from \"\(Self.seenTable)\"")
        try? driver.exec("delete from \"\(Self.deferredTable)\"")
        try? driver.exec("delete from \"\(Self.metaTable)\"")
    }

    /// Upsert a full row (`insert … on conflict(id) do update`). Values bind by
    /// their JSON kind.
    func writeRow(_ table: String, _ row: [String: JSONValue]) throws {
        guard let driver else { return }
        let keys = Array(row.keys)
        let cols = keys.map { "\"\($0)\"" }.joined(separator: ", ")
        let placeholders = keys.map { _ in "?" }.joined(separator: ", ")
        let updates = keys.filter { $0 != "id" }
            .map { "\"\($0)\" = excluded.\"\($0)\"" }.joined(separator: ", ")
        let sql = "insert into \"\(table)\" (\(cols)) values (\(placeholders)) on conflict(\"id\") do update set \(updates)"
        try driver.exec(sql, keys.map { row[$0]!.sqliteBound })
    }

    /// Validate + collect the columns present in `values` against the schema.
    /// Returns the coerced row, or the first validation error.
    func coerceValues(_ table: String, _ values: [String: JSONValue]) -> (row: [String: JSONValue], error: String?) {
        var row: [String: JSONValue] = [:]
        for (name, type) in schema.columns(of: table) ?? [:] {
            guard let value = values[name] else { continue }
            if value.isNull {
                if type.nullable { row[name] = .null; continue }
                return (row, "\(table).\(name): \(type.name) must not be null.")
            }
            if let message = type.validate(value) {
                return (row, "\(table).\(name): \(message)")
            }
            row[name] = value
        }
        return (row, nil)
    }

    /// Project a remote payload onto the local schema. Unknown columns are
    /// dropped for forward compatibility. SQLite NULL in a non-null typed
    /// column means the sender never supplied that optional-in-practice field,
    /// so omit it and preserve the receiver's value (or SQLite's insert shape).
    func projectRemoteRow(_ table: String, _ values: [String: JSONValue]) -> (row: [String: JSONValue], error: String?) {
        var row: [String: JSONValue] = [:]
        for (name, type) in schema.columns(of: table) ?? [:] {
            guard let value = values[name] else { continue }
            if value.isNull {
                if type.nullable { row[name] = .null }
                continue
            }
            if let message = type.validate(value) {
                return (row, "\(table).\(name): \(message)")
            }
            row[name] = value
        }
        for name in ["id", "createdAt", "updatedAt", "isDeleted"] {
            guard let value = values[name] else { continue }
            let message: String?
            switch (name, value) {
            case ("id", .string(let id)) where !id.isEmpty:
                message = nil
            case ("createdAt", .string):
                message = nil
            case ("updatedAt", .string(let hlc)) where HLC.parse(hlc) != nil:
                message = nil
            case ("isDeleted", .int(let flag)) where flag == 0 || flag == 1:
                message = nil
            case ("id", _):
                message = "Expected a non-empty id string."
            case ("createdAt", _):
                message = "Expected a string."
            case ("updatedAt", _):
                message = "Expected a valid SimplySync HLC."
            default:
                message = "Expected a SQLite boolean (0 or 1)."
            }
            if let message { return (row, "\(table).\(name): \(message)") }
            row[name] = value
        }
        return (row, nil)
    }

    /// Read one row by id (system columns included), or nil.
    func readRow(_ table: String, id: String) -> SQLiteRow? {
        try? driver?.select("select * from \"\(table)\" where id = ?", [.text(id)]).first
    }

    static func rowToJson(_ row: SQLiteRow) -> [String: JSONValue] {
        var out: [String: JSONValue] = [:]
        for (k, v) in row {
            switch v {
            case .text(let s): out[k] = .string(s)
            case .integer(let n): out[k] = .int(Int(n))
            case .real(let d): out[k] = .double(d)
            case .null: out[k] = .null
            case .blob: out[k] = .null
            }
        }
        return out
    }

    // MARK: - Snapshot (exportDatabase / importDatabase)

    /// What a snapshot carries between devices, as in TypeScript: the owner's
    /// data (`hlc:*`, `cursor:*`, `epoch:*`, `relay:history`, …) but never this
    /// device's delivery state. `push:`/`backfill:`/`tooLarge:` say what this outbox
    /// delivered, and the outbox is not in the file: carrying them would make
    /// the importer skip re-seeding rows the exporter never sent. The re-key
    /// carry marker is likewise about this device's deferred table, which a
    /// snapshot does not carry either, and the `owner:` keys are about this
    /// database: the importer sets its own.
    static func isPortableMetaKey(_ key: String) -> Bool {
        !key.hasPrefix("push:") && !key.hasPrefix("backfill:") && !key.hasPrefix("tooLarge:")
            && key != carryDeferredKey && !key.hasPrefix("owner:")
    }

    /// Every row of every schema table (tombstones and system columns
    /// included) and the portable metadata, read in one transaction so the
    /// rows and cursors describe a single committed version even while another
    /// connection writes.
    func exportSnapshot() throws -> (tables: JSONValue, meta: JSONValue) {
        guard let driver else { throw EngineError.databaseNotReady }
        var tables: [String: JSONValue] = [:]
        var meta: [String: JSONValue] = [:]
        try driver.transaction {
            for table in schema.tableNames {
                tables[table] = .array(try driver.select("select * from \"\(table)\"")
                    .map { .object(Self.rowToJson($0)) })
            }
            for row in try driver.select("select key, value from \"\(Self.metaTable)\"") {
                guard case .text(let key)? = row["key"], case .text(let value)? = row["value"],
                      Self.isPortableMetaKey(key) else { continue }
                meta[key] = .string(value)
            }
        }
        return (.object(tables), .object(meta))
    }

    /// Every known row must project cleanly onto this schema, carry the system
    /// columns, and have a unique id — checked before the import touches secure
    /// storage or SQLite. Tables this build does not know stay opaque here and
    /// are skipped on write, as in TypeScript.
    func validateSnapshot(_ snapshot: DbSnapshot) throws {
        for (table, rows) in snapshot.tables where schema.has(table) {
            var seen = Set<String>()
            for row in rows {
                let projected = projectRemoteRow(table, row)
                if let error = projected.error { throw EngineError.importRefused(error) }
                for name in ["id", "createdAt", "updatedAt", "isDeleted"] where projected.row[name] == nil {
                    throw EngineError.importRefused("Backup row \(table) is missing \(name).")
                }
                if case .string(let id)? = projected.row["id"], !seen.insert(id).inserted {
                    throw EngineError.importRefused("Backup table \(table) contains duplicate id \(id).")
                }
            }
        }
    }

    /// Replace the database with a validated snapshot in one transaction: wipe
    /// the app tables and all four internal tables, write each known row
    /// verbatim (its `updatedAt` HLC kept, unknown columns dropped), then the
    /// portable metadata. The outbox, seen set and deferred events start empty
    /// and no relay has `push:`/`backfill:` state, so the next pass re-seeds
    /// every relay from these rows. The database is marked as `ownerId`'s in
    /// the same transaction; the credential is the caller's.
    func importSnapshot(_ snapshot: DbSnapshot, ownerId: String) throws {
        guard let driver else { throw EngineError.databaseNotReady }
        try driver.transaction {
            for table in schema.tableNames + [Self.outboxTable, Self.seenTable, Self.deferredTable, Self.metaTable] {
                try driver.exec("delete from \"\(table)\"")
            }
            for (table, rows) in snapshot.tables where schema.has(table) {
                for row in rows {
                    let projected = projectRemoteRow(table, row)
                    if let error = projected.error { throw EngineError.importRefused(error) }
                    try writeRow(table, projected.row)
                }
            }
            // As switchOwner does after its wipe: an app's one-time legacy
            // import must not run again over restored data.
            var meta = snapshot.meta.filter { Self.isPortableMetaKey($0.key) }
            meta["legacyImported"] = "3"
            meta[Self.ownerKey] = ownerId
            for (key, value) in meta {
                try driver.exec(
                    "insert or replace into \"\(Self.metaTable)\" (key, value) values (?, ?)",
                    [.text(key), .text(value)])
            }
        }
    }
}

/// The decrypted body of an `EncryptedEnvelopeV1` — the TypeScript `DbSnapshot`
/// shape: `format`, `version`, `exportedAt`, the recovery credential
/// (`recoveryKey`, plus the legacy `mnemonic` for phrase owners), `tables`
/// (rows as JSON objects) and `meta` (string values).
struct DbSnapshot {
    let recoveryKey: String?
    let mnemonic: String?
    let tables: [String: [[String: JSONValue]]]
    let meta: [String: String]

    /// Parse and shape-check (TypeScript `isDbSnapshot` plus the shape half of
    /// `validateSnapshot`).
    init(json: String) throws {
        guard let parsed = try? JSONSerialization.jsonObject(with: Data(json.utf8)) else {
            throw SnapshotCryptoError.invalidEnvelope // "Backup contents are corrupted."
        }
        guard case .object(let body) = JSONValue.from(parsed),
              case .string(SnapshotCrypto.format)? = body["format"],
              case .int(SnapshotCrypto.version)? = body["version"],
              case .string? = body["exportedAt"],
              case .object(let tables)? = body["tables"],
              case .object(let meta)? = body["meta"] else {
            throw SnapshotCryptoError.invalidEnvelope // "Backup contents are not recognized."
        }
        func credential(_ name: String) throws -> String? {
            switch body[name] {
            case nil: return nil
            case .string(let value)?: return value
            default: throw SnapshotCryptoError.invalidEnvelope
            }
        }
        recoveryKey = try credential("recoveryKey")
        mnemonic = try credential("mnemonic")
        guard recoveryKey != nil || mnemonic != nil else { throw SnapshotCryptoError.invalidEnvelope }

        var metaValues: [String: String] = [:]
        for (key, value) in meta {
            guard case .string(let text) = value else {
                throw EngineError.importRefused("Backup metadata \(key) must be a string.")
            }
            metaValues[key] = text
        }
        var tableRows: [String: [[String: JSONValue]]] = [:]
        for (table, value) in tables {
            guard case .array(let rows) = value else {
                throw EngineError.importRefused("Backup table \(table) must contain an array of rows.")
            }
            tableRows[table] = try rows.map { row in
                guard case .object(let fields) = row else {
                    throw EngineError.importRefused("Backup table \(table) contains a malformed row.")
                }
                return fields
            }
        }
        self.meta = metaValues
        self.tables = tableRows
    }
}

/// The hybrid logical clock — the Swift port of the engine's clock. Persists its
/// high-water mark to `_sync_meta` so it stays monotonic across restarts, and
/// `observe` absorbs the physical time of every remote HLC pulled (the HLC
/// "receive" step) so a later local write can never sort below an edit we've seen.
///
/// Two guards keep a single bad device from poisoning the whole fleet (plan 010),
/// mirroring the TS engine's `createClock` (`packages/simplysync-engine/src/engine/store.ts`)
/// and the Kotlin port so all four stay convergent:
///  - `maxDriftMillis` bounds how far `observe` will raise the high-water mark
///    for a *remote* time. All of an owner's events come from that owner's own
///    devices, so without a bound one device with a far-future wall clock would
///    mint far-future HLCs that every peer absorbs on pull, permanently detaching
///    the fleet from wall-clock time. 5 minutes is a generous bound on real clock
///    skew (NTP-class drift is seconds, not minutes) while still rejecting
///    "clock reset to year 2099" style corruption. Times beyond it are ignored —
///    same defensive posture as a malformed HLC.
///  - `hlcCounterMax` guards the counter `nextHlc` increments on repeat writes
///    within the same millisecond. `HLC.make` encodes the counter in a fixed
///    4-digit base-36 field; widening it would change every stored HLC's string
///    length and break the fixed-width lexical ordering the whole system relies
///    on. Instead, once the counter would overflow the field, logical time rolls
///    forward by 1ms and the counter resets to 0 — standard HLC "counter rollover
///    advances logical time" behavior, self-correcting on the next `nextHlc`.
final class Clock {
    static let maxDriftMillis = HLC.maxFutureDriftMillis
    static let hlcCounterMax = 36 * 36 * 36 * 36 - 1 // HLC.make pads the counter to 4 base-36 digits

    private let store: Store
    let deviceId: String
    private(set) var time: Int64 = 0
    private(set) var counter: Int = 0
    private let lock = NSLock()

    init(store: Store, deviceId: String) {
        self.store = store
        self.deviceId = deviceId
    }

    /// Re-seed the in-memory high-water mark from persisted metadata (on boot).
    func seedFromMeta() {
        lock.lock(); defer { lock.unlock() }
        time = Int64(store.getMeta("hlc:time") ?? "0") ?? 0
        counter = Int(store.getMeta("hlc:counter") ?? "0") ?? 0
    }

    private func persist() {
        store.setMeta("hlc:time", String(time))
        store.setMeta("hlc:counter", String(counter))
    }

    func nextHlc() -> String {
        lock.lock(); defer { lock.unlock() }
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        var nextTime = max(now, time)
        var nextCounter = nextTime == time ? counter + 1 : 0
        if nextCounter > Self.hlcCounterMax {
            // Counter rollover: the 4-digit base-36 field can't hold this value.
            // Advance logical time by 1ms and reset the counter rather than
            // widening the field (see the class doc above).
            nextTime += 1
            nextCounter = 0
        }
        counter = nextCounter
        time = nextTime
        persist()
        return HLC.make(deviceId: deviceId, millis: nextTime, counter: nextCounter)
    }

    @discardableResult
    func observe(_ remote: String) -> Bool {
        guard HLC.admissibility(remote) == .admissible,
              let parsed = HLC.parse(remote) else { return false }
        let millis = parsed.millis
        let c = parsed.counter
        lock.lock(); defer { lock.unlock() }
        if millis > time { time = millis; counter = c }
        else if millis == time && c > counter { counter = c }
        else { return true }
        persist()
        return true
    }
}
