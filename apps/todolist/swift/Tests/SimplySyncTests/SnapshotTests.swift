import Foundation
import XCTest

@testable import SimplySync

// exportDatabase / importDatabase — the Swift port of the TypeScript
// db-export-import.test.ts and snapshot-consistency.test.ts, plus the
// cross-engine proof: SnapshotFixtures.swift holds files the TypeScript engine
// exported (see verify/gen-snapshot-fixtures.ts), and
// packages/simplysync-engine/test/fixtures/swift-snapshots.json holds files
// this engine exported, which swift-snapshot-interop.test.ts imports.
final class SnapshotTests: XCTestCase {
    private let schema = Schema([
        "note": [
            "id": .id("note"), "body": .nonEmptyString,
            "amount": .nullable(.finiteNumber), "done": .nullable(.sqliteBoolean),
        ],
        "tag": ["id": .id("tag"), "label": .nonEmptyString],
    ])
    private var engines: [SyncEngine] = []
    static let phrase = "legal winner thank year wave sausage worth useful legal winner thank yellow"
    static let sf1 = "sf1_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA"
    /// NFKC folds it to `nfkcPassphrase`; both ports must stretch the folded form.
    static let passphrase = "Ｐａｓｓ ﬁ ünïcode"
    static let nfkcPassphrase = "Pass fi ünïcode"

    override func tearDown() {
        for engine in engines { engine.setTransports([]) }
        engines = []
        OwnerRelay.unregisterAll()
        super.tearDown()
    }

    // MARK: - Harness

    final class Device {
        let name: String
        let engine: SyncEngine
        let storage: InMemorySecureStorage
        let driver: SqliteDriver
        var reloads = 0
        init(name: String, engine: SyncEngine, storage: InMemorySecureStorage, driver: SqliteDriver) {
            self.name = name; self.engine = engine; self.storage = storage; self.driver = driver
        }
        var mnemonicKey: String { "\(name):mnemonic" }
    }

    private func device(_ name: String, credential: String? = nil, relays: [OwnerRelay] = [],
                        externalAppOwner: AppOwner? = nil,
                        driver: SqliteDriver? = nil) async throws -> Device {
        let storage = InMemorySecureStorage(credential.map { ["\(name):mnemonic": $0] } ?? [:])
        let driver = try driver ?? SQLite3Driver(path: ":memory:")
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [FakeRelayProtocol.self]
        var box: Device?
        let engine = createSync(SyncEngineDeps(
            makeDriver: { _ in driver }, secureStorage: storage,
            reloadApp: { box?.reloads += 1 },
            urlSession: URLSession(configuration: configuration)
        ))(schema, SyncEngineConfig(
            name: name, transports: relays.map { Transport(url: $0.url) },
            externalAppOwner: externalAppOwner, syncIntervalMs: 3_600_000))
        let made = Device(name: name, engine: engine, storage: storage, driver: driver)
        box = made
        engines.append(engine)
        await engine.ready
        return made
    }

    /// Two live notes (one with every awkward JSON character), one tombstone,
    /// a tag, and relay metadata — portable and device-local.
    private func seed(_ d: Device) throws {
        XCTAssertTrue(d.engine.insert("note", ["body": "Buy milk", "amount": -4.5, "done": 0]).isOk)
        XCTAssertTrue(d.engine.insert("note", ["body": "quote \" backslash \\ café ☕ 𝄞\n", "amount": 12]).isOk)
        let gone = try XCTUnwrap(d.engine.insert("note", ["body": "gone", "done": 1]).id)
        XCTAssertTrue(d.engine.delete("note", id: gone).isOk)
        XCTAssertTrue(d.engine.insert("tag", ["label": "home"]).isOk)
        for (key, value) in [
            ("cursor:https://relay.test", "41"), ("epoch:https://relay.test", "epoch-1"),
            ("relay:history", "1"),
            ("push:https://relay.test", "0000000001-0000-fixture"), ("backfill:https://relay.test", "1"),
            (Store.carryDeferredKey, "1"),
        ] {
            try d.driver.exec("insert or replace into \"_sync_meta\" (key, value) values (?, ?)",
                              [.text(key), .text(value)])
        }
    }

    private func rows(_ d: Device, _ sql: String) throws -> JSONValue {
        .array(try d.driver.select(sql).map { .object(Store.rowToJson($0)) })
    }

    private func notes(_ d: Device) throws -> String {
        try rows(d, "select * from \"note\" order by id").canonical()
    }

    private func meta(_ d: Device) throws -> [String: String] {
        var out: [String: String] = [:]
        for row in try d.driver.select("select key, value from \"_sync_meta\"") {
            if case .text(let k)? = row["key"], case .text(let v)? = row["value"] { out[k] = v }
        }
        return out
    }

    /// Everything an import may change: rows, all four internal tables, the
    /// stored credential and the in-memory owner.
    private func state(_ d: Device) throws -> String {
        let tables = try ["note", "tag", "_sync_meta", "_sync_outbox", "_sync_seen", "_sync_deferred"]
            .map { try rows(d, "select * from \"\($0)\" order by 1").canonical() }
        return (tables + [d.storage.getItem(d.mnemonicKey) ?? "-", d.engine.currentOwner?.id ?? "-"])
            .joined(separator: "\n")
    }

    private func encoded(_ envelope: EncryptedEnvelopeV1) throws -> String {
        String(decoding: try JSONEncoder().encode(envelope), as: UTF8.self)
    }

    /// A hand-built snapshot body sealed under passphrase "pw" (cheap KDF).
    private func sealed(_ body: [String: JSONValue]) throws -> EncryptedEnvelopeV1 {
        try SnapshotCrypto.encryptStringWithPassphrase("pw", JSONValue.object(body).canonical(), iterations: 1_000)
    }

    private func body(credential: String = phrase, tables: [String: JSONValue],
                      meta: [String: JSONValue] = [:]) -> [String: JSONValue] {
        ["format": "simplysync-db-snapshot", "version": 1, "exportedAt": "2026-12-03T00:00:00.000Z",
         "recoveryKey": .string(credential), "tables": .object(tables), "meta": .object(meta)]
    }

    private func note(_ id: String, _ body: String, _ extra: [String: JSONValue] = [:]) -> JSONValue {
        var row: [String: JSONValue] = ["id": .string(id), "body": .string(body),
                                        "createdAt": "2026-12-01T00:00:00.000Z",
                                        "updatedAt": "0000000001-0000-devA", "isDeleted": 0]
        for (k, v) in extra { row[k] = v }
        return .object(row)
    }

    struct Stamp: Decodable { let updatedAt: String }

    private func stamp(_ d: Device, _ sql: String, _ id: String? = nil) -> String? {
        d.engine.loadQuery(d.engine.createQuery(sql, id.map { [.text($0)] } ?? [], as: Stamp.self)).first?.updatedAt
    }

    private func until(_ check: () async -> Bool) async throws {
        for _ in 0..<1_000 {
            if await check() { return }
            try await Task.sleep(nanoseconds: 2_000_000)
        }
        XCTFail("condition never held")
    }

    private func thrown(_ work: () async throws -> Void) async -> Error? {
        do { try await work(); return nil } catch { return error }
    }

    // MARK: - Round trips

    func testRecoveryKeyedRoundTripToAFreshDevice() async throws {
        let a = try await device("a", credential: Self.phrase)
        try seed(a)
        let ownerA = try XCTUnwrap(a.engine.currentOwner)
        let envelope = try await a.engine.exportDatabase()
        XCTAssertEqual(envelope.keying, "recovery-phrase")
        XCTAssertEqual(envelope.ownerId, ownerA.id)
        XCTAssertNil(envelope.kdf)
        XCTAssertFalse(try encoded(envelope).contains("kdf"))

        let b = try await device("b")
        b.storage.setItem("b:retiringOwner", Self.sf1)
        var refreshes = 0
        let unsubscribe = b.engine.subscribeQuery(
            b.engine.createQuery("select updatedAt from \"note\"", as: Stamp.self)) { refreshes += 1 }
        defer { unsubscribe() }
        XCTAssertNotEqual(b.engine.currentOwner?.id, ownerA.id)

        try await b.engine.importDatabase(envelope, recoveryKey: ownerA.recoveryKey)

        XCTAssertEqual(b.engine.currentOwner, ownerA)
        XCTAssertEqual(b.storage.getItem(b.mnemonicKey), ownerA.recoveryKey)
        XCTAssertEqual(try notes(b), try notes(a)) // tombstone and HLCs included
        XCTAssertEqual(try rows(b, "select * from \"tag\"").canonical(),
                       try rows(a, "select * from \"tag\"").canonical())
        let m = try meta(b)
        XCTAssertEqual(m["cursor:https://relay.test"], "41")
        XCTAssertEqual(m["epoch:https://relay.test"], "epoch-1")
        XCTAssertEqual(m["relay:history"], "1")
        XCTAssertEqual(m["hlc:time"], try meta(a)["hlc:time"])
        XCTAssertNil(m["push:https://relay.test"])
        XCTAssertNil(m["backfill:https://relay.test"])
        XCTAssertNil(m[Store.carryDeferredKey])
        XCTAssertEqual(try b.driver.select("select * from \"_sync_outbox\"").count, 0)
        XCTAssertGreaterThan(refreshes, 0)
        XCTAssertEqual(b.reloads, 1)
        XCTAssertEqual(b.storage.getItem("b:retiringOwner"), Self.sf1, "the retiring slot is not the import's")

        // The reseeded clock sorts the next write above everything restored.
        let newest = try XCTUnwrap(stamp(b, "select max(updatedAt) as updatedAt from \"note\""))
        let next = try XCTUnwrap(b.engine.insert("note", ["body": "after restore"]).id)
        let stamped = try XCTUnwrap(stamp(b, "select updatedAt from \"note\" where id = ?", next))
        XCTAssertGreaterThan(HLC.compare(stamped, newest), 0)
    }

    func testPassphraseRoundTripNeedsNoRecoveryKeyAndFoldsUnicode() async throws {
        let a = try await device("a", credential: Self.sf1)
        try seed(a)
        let envelope = try await a.engine.exportDatabase(passphrase: Self.passphrase)
        XCTAssertEqual(envelope.keying, "passphrase")
        XCTAssertNil(envelope.ownerId)
        XCTAssertEqual(envelope.kdf?.iterations, 600_000)
        XCTAssertEqual(envelope.kdf?.hash, "SHA-256")
        XCTAssertEqual(Base64URL.decode(envelope.kdf?.salt ?? "")?.count, 16)
        XCTAssertEqual(Base64URL.decode(envelope.cipher.nonce)?.count, 12)
        XCTAssertEqual(Base64URL.decode(envelope.cipher.tag)?.count, 16)

        let b = try await device("b")
        try await b.engine.importDatabase(try encoded(envelope), passphrase: Self.nfkcPassphrase)
        XCTAssertEqual(b.engine.currentOwner?.recoveryKey, Self.sf1)
        XCTAssertNil(b.engine.currentOwner?.mnemonic)
        XCTAssertEqual(try notes(b), try notes(a))
    }

    func testAnEmptyPassphraseSelectsRecoveryKeying() async throws {
        let a = try await device("a")
        let envelope = try await a.engine.exportDatabase(passphrase: "")
        XCTAssertEqual(envelope.keying, "recovery-phrase")
    }

    func testRecoveryKeyDefaultsToThisDevicesCredential() async throws {
        let a = try await device("a")
        try seed(a)
        let envelope = try await a.engine.exportDatabase()
        let before = try notes(a)
        XCTAssertTrue(a.engine.insert("note", ["body": "after the backup"]).isOk)
        try await a.engine.importDatabase(envelope)
        XCTAssertEqual(try notes(a), before)
    }

    // MARK: - TypeScript interop

    func testImportsSnapshotsExportedByTheTypeScriptEngine() async throws {
        XCTAssertEqual(SnapshotFixtures.cases.count, 3)
        for fixture in SnapshotFixtures.cases {
            let d = try await device(fixture.name)
            // Raw SQL, so this device's clock stays below the fixture's mark.
            try d.driver.exec("""
                insert into "tag" (id, label, createdAt, updatedAt, isDeleted)
                values ('t0', 'replaced by the import', '2026-12-01', '0000000001-0000-local', 0)
                """)
            if fixture.passphrase != nil {
                // The TypeScript side stretched the folded form of the same text.
                try await d.engine.importDatabase(fixture.envelope, passphrase: Self.nfkcPassphrase)
            } else {
                try await d.engine.importDatabase(fixture.envelope, recoveryKey: fixture.credential)
            }
            XCTAssertEqual(d.engine.currentOwner?.id, fixture.ownerId, fixture.name)
            XCTAssertEqual(d.engine.currentOwner?.recoveryKey, fixture.credential, fixture.name)
            XCTAssertEqual(d.storage.getItem(d.mnemonicKey), fixture.credential, fixture.name)
            let expected = JSONValue.from(try JSONSerialization.jsonObject(with: Data(fixture.rows.utf8)))
            XCTAssertEqual(try notes(d), expected.canonical(), fixture.name)
            // The snapshot has no `tag` table, so a table it lacks ends empty.
            XCTAssertEqual(try d.driver.select("select * from \"tag\"").count, 0, fixture.name)
            let m = try meta(d)
            XCTAssertEqual(m["cursor:https://relay.test"], "41", fixture.name)
            XCTAssertEqual(m["epoch:https://relay.test"], "epoch-1", fixture.name)
            XCTAssertEqual(m["relay:history"], "1", fixture.name)
            XCTAssertEqual(m["hlc:time"], fixture.hlcTime, fixture.name)
            XCTAssertNil(m["push:https://relay.test"], fixture.name)
            XCTAssertNil(m["backfill:https://relay.test"], fixture.name)
        }
    }

    /// Writes the Swift-exported fixtures the TypeScript interop test imports:
    /// SIMPLYSYNC_WRITE_SWIFT_SNAPSHOTS=packages/simplysync-engine/test/fixtures/swift-snapshots.json swift test --filter SnapshotTests
    func testWriteSwiftSnapshotsForTypeScript() async throws {
        guard let path = ProcessInfo.processInfo.environment["SIMPLYSYNC_WRITE_SWIFT_SNAPSHOTS"] else {
            throw XCTSkip("set SIMPLYSYNC_WRITE_SWIFT_SNAPSHOTS to regenerate the TypeScript fixtures")
        }
        var cases: [JSONValue] = []
        for (name, credential, passphrase) in [("swift-sf1-recovery", Self.sf1, nil),
                                               ("swift-phrase-recovery", Self.phrase, nil),
                                               ("swift-phrase-passphrase", Self.phrase, Self.passphrase)] {
            let d = try await device(name, credential: credential)
            try seed(d)
            let envelope = try await d.engine.exportDatabase(passphrase: passphrase)
            let hlcTime = try XCTUnwrap(try meta(d)["hlc:time"])
            cases.append(.object([
                "name": .string(name), "credential": .string(credential),
                "passphrase": passphrase.map { .string($0) } ?? .null,
                "ownerId": .string(try XCTUnwrap(d.engine.currentOwner?.id)),
                "envelope": JSONValue.from(try JSONSerialization.jsonObject(with: JSONEncoder().encode(envelope))),
                "rows": try rows(d, "select * from \"note\" order by id"),
                "hlcTime": .string(hlcTime),
            ]))
        }
        try Data((JSONValue.object(["cases": .array(cases)]).canonical() + "\n").utf8)
            .write(to: URL(fileURLWithPath: path))
    }

    // MARK: - Refusals change nothing

    func testEveryRefusalLeavesTheDeviceUntouched() async throws {
        let a = try await device("a", credential: Self.phrase)
        try seed(a)
        let ownerA = try XCTUnwrap(a.engine.currentOwner)
        let byKey = try await a.engine.exportDatabase()
        let byPassphrase = try await a.engine.exportDatabase(passphrase: "right")
        let b = try await device("b")
        XCTAssertTrue(b.engine.insert("note", ["body": "Keep me"]).isOk)
        try b.driver.exec("insert into \"_sync_meta\" (key, value) values ('cursor:https://other.test', '7')")
        let before = try state(b)

        func tampered(flipTag: Bool = false, flipCiphertext: Bool = false, iterations: Int? = nil,
                      version: Int = 1, _ source: EncryptedEnvelopeV1) -> EncryptedEnvelopeV1 {
            let flip = { (s: String) in (s.first == "A" ? "B" : "A") + s.dropFirst() }
            return EncryptedEnvelopeV1(
                format: source.format, version: version, keying: source.keying, ownerId: source.ownerId,
                kdf: source.kdf.map { .init(algo: $0.algo, hash: $0.hash, iterations: iterations ?? $0.iterations, salt: $0.salt) },
                cipher: .init(algo: source.cipher.algo, nonce: source.cipher.nonce,
                              tag: flipTag ? flip(source.cipher.tag) : source.cipher.tag),
                ciphertext: flipCiphertext ? flip(source.ciphertext) : source.ciphertext)
        }
        let otherPhrase = BIP39.createMnemonic()
        let validRow = note("n1", "fine")
        let cases: [(String, () async throws -> Void, (Error) -> Bool)] = [
            ("wrong recovery key", { try await b.engine.importDatabase(byKey, recoveryKey: otherPhrase) },
             { "\($0)".contains("different recovery key") }),
            ("this device's own key by default", { try await b.engine.importDatabase(byKey) },
             { "\($0)".contains("different recovery key") }),
            ("invalid recovery key", { try await b.engine.importDatabase(byKey, recoveryKey: "not a key") },
             { "\($0)".contains("Invalid recovery key") }),
            ("missing passphrase", { try await b.engine.importDatabase(byPassphrase, recoveryKey: ownerA.recoveryKey) },
             { "\($0)".contains("passphrase-protected") }),
            ("wrong passphrase", { try await b.engine.importDatabase(byPassphrase, passphrase: "wrong") },
             { $0 as? SnapshotCryptoError == .decryptFailed }),
            ("bad tag", { try await b.engine.importDatabase(tampered(flipTag: true, byKey), recoveryKey: ownerA.recoveryKey) },
             { $0 as? SnapshotCryptoError == .decryptFailed }),
            ("bad ciphertext", { try await b.engine.importDatabase(tampered(flipCiphertext: true, byKey), recoveryKey: ownerA.recoveryKey) },
             { $0 as? SnapshotCryptoError == .decryptFailed }),
            ("garbage file", { try await b.engine.importDatabase("not json at all", passphrase: "pw") },
             { $0 as? SnapshotCryptoError == .invalidEnvelope }),
            ("unknown version", { try await b.engine.importDatabase(tampered(version: 2, byKey), recoveryKey: ownerA.recoveryKey) },
             { $0 as? SnapshotCryptoError == .invalidEnvelope }),
            ("absurd iteration count", { try await b.engine.importDatabase(tampered(iterations: 5_000_000_000, byPassphrase), passphrase: "right") },
             { $0 as? SnapshotCryptoError == .invalidEnvelope }),
            ("contents not JSON", {
                try await b.engine.importDatabase(
                    SnapshotCrypto.encryptStringWithPassphrase("pw", "not json", iterations: 1_000), passphrase: "pw") },
             { $0 as? SnapshotCryptoError == .invalidEnvelope }),
            ("contents not a snapshot", {
                var other = self.body(tables: [:]); other["format"] = "something-else"
                try await b.engine.importDatabase(try self.sealed(other), passphrase: "pw") },
             { $0 as? SnapshotCryptoError == .invalidEnvelope }),
            ("conflicting credentials", {
                var other = self.body(tables: ["note": .array([validRow])]); other["mnemonic"] = .string(otherPhrase)
                try await b.engine.importDatabase(try self.sealed(other), passphrase: "pw") },
             { "\($0)".contains("conflicting recovery credentials") }),
            ("invalid embedded credential", {
                try await b.engine.importDatabase(try self.sealed(self.body(credential: "nope", tables: [:])), passphrase: "pw") },
             { "\($0)".contains("invalid recovery key") }),
            ("bad HLC", {
                try await b.engine.importDatabase(try self.sealed(self.body(tables: ["note": .array([
                    validRow, self.note("n2", "x", ["updatedAt": "not-an-hlc"])])])), passphrase: "pw") },
             { "\($0)".contains("updatedAt") }),
            ("bad isDeleted", {
                try await b.engine.importDatabase(try self.sealed(self.body(tables: ["note": .array([
                    self.note("n2", "x", ["isDeleted": 2])])])), passphrase: "pw") },
             { "\($0)".contains("isDeleted") }),
            ("bad typed value", {
                try await b.engine.importDatabase(try self.sealed(self.body(tables: ["note": .array([
                    self.note("n2", "")])])), passphrase: "pw") },
             { "\($0)".contains("note.body") }),
            ("missing system column", {
                guard case .object(var row) = validRow else { return }
                row["createdAt"] = nil
                try await b.engine.importDatabase(try self.sealed(self.body(tables: ["note": .array([.object(row)])])), passphrase: "pw") },
             { "\($0)".contains("missing createdAt") }),
            ("duplicate ids", {
                try await b.engine.importDatabase(try self.sealed(self.body(tables: ["note": .array([
                    validRow, self.note("n1", "second")])])), passphrase: "pw") },
             { "\($0)".contains("duplicate id n1") }),
            ("non-string metadata", {
                try await b.engine.importDatabase(try self.sealed(self.body(tables: [:], meta: ["hlc:time": 5])), passphrase: "pw") },
             { "\($0)".contains("must be a string") }),
            ("table that is not an array", {
                try await b.engine.importDatabase(try self.sealed(self.body(tables: ["note": validRow])), passphrase: "pw") },
             { "\($0)".contains("array of rows") }),
            ("row that is not an object", {
                try await b.engine.importDatabase(try self.sealed(self.body(tables: ["future": .array(["text"])])), passphrase: "pw") },
             { "\($0)".contains("malformed row") }),
        ]
        for (label, work, expected) in cases {
            let error = await thrown(work)
            XCTAssertNotNil(error, label)
            if let error { XCTAssertTrue(expected(error), "\(label): \(error)") }
            XCTAssertEqual(try state(b), before, label)
        }
        XCTAssertEqual(b.reloads, 0)
    }

    func testAFailedReplacementRestoresThePreviousCredential() async throws {
        let a = try await device("a")
        try seed(a)
        let ownerA = try XCTUnwrap(a.engine.currentOwner)
        let envelope = try await a.engine.exportDatabase()
        let b = try await device("b")
        XCTAssertTrue(b.engine.insert("note", ["body": "Keep me"]).isOk)
        try b.driver.exec("""
            create trigger reject_snapshot_row before insert on note when new.body = 'gone'
            begin select raise(abort, 'injected snapshot failure'); end
            """)
        let before = try state(b)

        let error = await thrown { try await b.engine.importDatabase(envelope, recoveryKey: ownerA.recoveryKey) }
        XCTAssertTrue("\(String(describing: error))".contains("injected snapshot failure"), "\(String(describing: error))")
        XCTAssertEqual(try state(b), before) // rows, meta, credential and owner
        XCTAssertEqual(b.reloads, 0)
    }

    // MARK: - Replacing a device's data

    func testImportReplacesADeviceThatAlreadyHasDifferentData() async throws {
        let a = try await device("a")
        try seed(a)
        let b = try await device("b")
        XCTAssertTrue(b.engine.insert("note", ["body": "B's own note"]).isOk)
        XCTAssertTrue(b.engine.insert("tag", ["label": "B's own tag"]).isOk)
        try b.driver.exec("insert into \"_sync_seen\" (event_id) values ('seen-by-b')")
        try b.driver.exec("insert into \"_sync_deferred\" (event_id, payload_json) values ('deferred-by-b', '{}')")
        try b.driver.exec("insert into \"_sync_meta\" (key, value) values ('cursor:https://other.test', '7')")
        XCTAssertGreaterThan(try b.driver.select("select * from \"_sync_outbox\"").count, 0)

        try await b.engine.importDatabase(try await a.engine.exportDatabase(passphrase: "pw"), passphrase: "pw")

        XCTAssertEqual(try notes(b), try notes(a))
        XCTAssertEqual(try rows(b, "select label from \"tag\"").canonical(), #"[{"label":"home"}]"#)
        for table in ["_sync_outbox", "_sync_seen", "_sync_deferred"] {
            XCTAssertEqual(try b.driver.select("select * from \"\(table)\"").count, 0, table)
        }
        XCTAssertNil(try meta(b)["cursor:https://other.test"])
        XCTAssertEqual(b.engine.currentOwner, a.engine.currentOwner)
    }

    func testUnknownTablesAndColumnsAreDroppedAndMissingColumnsStayNull() async throws {
        let b = try await device("b")
        try await b.engine.importDatabase(try sealed(body(tables: [
            "note": .array([note("n1", "kept", ["colour": "red", "amount": 3])]),
            "budget": .array([.object(["id": "b1", "anything": "at all"])]),
        ])), passphrase: "pw")
        XCTAssertEqual(try rows(b, "select id, body, amount, done from \"note\"").canonical(),
                       #"[{"amount":3,"body":"kept","done":null,"id":"n1"}]"#)
    }

    // MARK: - Re-seeding the relays

    func testImportReseedsEveryRelayIncludingEditsTheExporterNeverSent() async throws {
        let relay = OwnerRelay("snapshot-relay.test")
        let a = try await device("a", relays: [relay])
        XCTAssertTrue(a.engine.insert("note", ["body": "alpha"]).isOk)
        let gone = try XCTUnwrap(a.engine.insert("note", ["body": "gone"]).id)
        XCTAssertTrue(a.engine.delete("note", id: gone).isOk)
        await a.engine.sync()
        let ownerA = try XCTUnwrap(a.engine.currentOwner)
        XCTAssertEqual(relay.events(ownerA.id).count, 3)
        // An edit still in A's outbox when the backup is taken: its push:
        // cursor says the relay is seeded, but not with this.
        relay.offline = true
        let late = try XCTUnwrap(a.engine.insert("note", ["body": "late"]).id)
        await a.engine.sync()
        let envelope = try await a.engine.exportDatabase()
        XCTAssertNotNil(try meta(a)["push:\(relay.url)"])
        relay.offline = false

        let b = try await device("b", relays: [relay])
        try await b.engine.importDatabase(envelope, recoveryKey: ownerA.recoveryKey)
        await b.engine.sync()

        let onRelay = Set(relay.events(ownerA.id).map(\.eventId))
        for row in try b.driver.select("select id, updatedAt from \"note\"") {
            guard case .text(let hlc)? = row["updatedAt"] else { return XCTFail("no HLC") }
            XCTAssertTrue(onRelay.contains(hlc), "row \(String(describing: row["id"])) re-seeded")
        }
        XCTAssertEqual(relay.events(ownerA.id).count, 4) // the relay deduped the rest
        XCTAssertTrue(onRelay.contains(try XCTUnwrap(stamp(b, "select updatedAt from \"note\" where id = ?", late))))
        XCTAssertNotNil(try meta(b)["push:\(relay.url)"])
    }

    func testAPushInFlightDuringASameOwnerImportCannotVouchForTheRelay() async throws {
        let relay = OwnerRelay("snapshot-inflight.test")
        // A second device of the same owner, never synced, holds a row the
        // relay has not seen.
        let other = try await device("other", credential: Self.phrase)
        let fromBackup = try XCTUnwrap(other.engine.insert("note", ["body": "from the backup"]).id)
        let envelope = try await other.engine.exportDatabase()
        let backupHlc = try XCTUnwrap(stamp(other, "select updatedAt from \"note\" where id = ?", fromBackup))

        let a = try await device("a", credential: Self.phrase, relays: [relay])
        await a.engine.sync()
        relay.holdPushes = true
        XCTAssertTrue(a.engine.insert("note", ["body": "in flight"]).isOk)
        let pass = Task { await a.engine.sync() }
        try await until { relay.heldPushes == 1 }

        try await a.engine.importDatabase(envelope)
        relay.releasePushes()
        await pass.value
        await a.engine.sync()

        // Had the parked push recorded its cursor, the backfill would have
        // skipped this relay and the backup's row would never arrive.
        XCTAssertTrue(relay.events(try XCTUnwrap(a.engine.currentOwner).id).map(\.eventId).contains(backupHlc))
    }

    // MARK: - externalAppOwner

    func testExternalAppOwnerImportsOnlyItsOwnOwnerAndLeavesSecureStorageAlone() async throws {
        let external = try AppOwner(recoveryKey: Self.phrase)
        let sameOwner = try await device("same", credential: Self.phrase)
        try seed(sameOwner)
        let foreign = try await device("foreign")
        let ext = try await device("ext", externalAppOwner: external)
        XCTAssertNil(ext.storage.getItem(ext.mnemonicKey))
        XCTAssertTrue(ext.engine.insert("note", ["body": "Keep me"]).isOk)
        let before = try state(ext)

        let refusal = await thrown {
            try await ext.engine.importDatabase(try await foreign.engine.exportDatabase(passphrase: "pw"), passphrase: "pw")
        }
        XCTAssertTrue("\(String(describing: refusal))".contains("externalAppOwner"))
        XCTAssertEqual(try state(ext), before)

        try await ext.engine.importDatabase(try await sameOwner.engine.exportDatabase())
        XCTAssertEqual(try notes(ext), try notes(sameOwner))
        XCTAssertEqual(ext.engine.currentOwner?.id, external.id)
        XCTAssertNil(ext.storage.getItem(ext.mnemonicKey))
    }

    // MARK: - One read version

    /// A write committed on another connection mid-export must not split the
    /// file: rows and cursors come from one SQLite read transaction.
    func testExportReadsRowsAndMetadataFromOneCommittedVersion() async throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let path = folder.appendingPathComponent("snapshot.sqlite").path
        let driver = CommitDuringExport(base: try SQLite3Driver(path: path), writer: try SQLite3Driver(path: path))
        let d = try await device("consistent", driver: driver)
        XCTAssertTrue(d.engine.insert("note", ["body": "before"]).isOk)
        XCTAssertTrue(d.engine.insert("tag", ["label": "before"]).isOk)
        try driver.exec("insert into \"_sync_meta\" (key, value) values ('cursor:https://relay.test', 'before')")

        driver.armed = true
        let envelope = try await d.engine.exportDatabase()
        XCTAssertTrue(driver.committed)
        let owner = try XCTUnwrap(d.engine.currentOwner)
        let json = try SnapshotCrypto.decryptStringWithKey(
            SnapshotCrypto.deriveBackupKey(from: owner.recoveryKey), envelope)
        let snapshot = try DbSnapshot(json: json)
        XCTAssertEqual(snapshot.tables["note"]?.first?["body"]?.canonical(), #""before""#)
        XCTAssertEqual(snapshot.tables["tag"]?.first?["label"]?.canonical(), #""before""#)
        XCTAssertEqual(snapshot.meta["cursor:https://relay.test"], "before")
        XCTAssertEqual(try d.driver.select("select body from \"note\"").first?["body"], .text("after"))
    }

    // MARK: - Kit

    func testBackupKeysMatchTheProtocolDerivation() throws {
        // Both credential kinds, and a key distinct from the row data key.
        let identity = try IdentityDeriver.derive(from: Self.sf1)
        let key = try SnapshotCrypto.deriveBackupKey(from: " \(Self.sf1)\n")
        XCTAssertEqual(key.count, 32)
        XCTAssertEqual(key, Crypto.deriveBytes(secret: try IdentityDeriver.decodeRecoveryKey(Self.sf1),
                                               label: "backup-key", byteLength: 32))
        XCTAssertNotEqual(key, identity.dataKey)
        let phraseKey = try SnapshotCrypto.deriveBackupKey(from: Self.phrase.uppercased())
        XCTAssertEqual(phraseKey, Crypto.slip21(seed: try BIP39.entropy(from: Self.phrase), path: ["SimplySync", "BackupKey"]))
        XCTAssertThrowsError(try SnapshotCrypto.deriveBackupKey(from: "not a key"))
    }
}

/// Commits a write on a second connection right after the exporter reads the
/// note table, while its read transaction is still open (WAL allows it).
final class CommitDuringExport: SqliteDriver {
    let base: SQLite3Driver
    let writer: SQLite3Driver
    var armed = false
    var committed = false

    init(base: SQLite3Driver, writer: SQLite3Driver) { self.base = base; self.writer = writer }

    func exec(_ sql: String, _ params: [SQLiteValue]) throws { try base.exec(sql, params) }

    func select(_ sql: String, _ params: [SQLiteValue]) throws -> [SQLiteRow] {
        let rows = try base.select(sql, params)
        if armed && sql == "select * from \"note\"" {
            armed = false
            try writer.transaction {
                try writer.exec("update note set body = 'after'")
                try writer.exec("update tag set label = 'after'")
                try writer.exec("update _sync_meta set value = 'after' where key = 'cursor:https://relay.test'")
            }
            committed = true
        }
        return rows
    }

    func transaction<T>(_ body: () throws -> T) throws -> T { try base.transaction(body) }
}
