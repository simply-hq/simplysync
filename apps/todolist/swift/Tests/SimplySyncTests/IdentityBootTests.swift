import Foundation
import XCTest

@testable import SimplySync

// Identity at boot (docs/local-first/sync.md, "Identity at boot"): which
// credential boot adopts, when it refuses, and how a refused engine recovers —
// the Swift port of the TypeScript identity-boot.test.ts, case for case. Every
// refusal must leave secure storage exactly as it was (no write at all) and
// contact no relay; every legitimate owner switch, including each crash
// window, must still boot.
final class IdentityBootTests: XCTestCase {
    private static let name = "boot"
    private let mnemonicKey = "\(IdentityBootTests.name):mnemonic"
    private let schema = Schema(["note": ["id": .id("note"), "body": .nonEmptyString]])
    private var engines: [SyncEngine] = []

    override func tearDown() {
        for engine in engines { engine.setTransports([]) }
        engines = []
        OwnerRelay.unregisterAll()
        super.tearDown()
    }

    // MARK: - Harness

    private struct Note: Decodable { let body: String }

    private func bodies(_ engine: SyncEngine) -> [String] {
        engine.loadQuery(engine.createQuery(
            "select body from \"note\" where isDeleted = 0 order by body", as: Note.self)).map(\.body)
    }

    private func meta(_ driver: SqliteDriver, _ key: String) -> String? {
        guard case .text(let value)? = try? driver.select(
            "select value from \"_sync_meta\" where key = ?", [.text(key)]).first?["value"] else { return nil }
        return value
    }

    private func ownerId(_ credential: String) throws -> String {
        try IdentityDeriver.derive(from: credential).ownerId
    }

    private func boot(
        driver: SqliteDriver? = nil,
        storage: SecureStorage = CountingStorage(),
        relay: OwnerRelay? = nil,
        external: String? = nil,
        reloads: ReloadCount? = nil
    ) async throws -> SyncEngine {
        let driver = try driver ?? SQLite3Driver(path: ":memory:")
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [FakeRelayProtocol.self]
        let engine = createSync(SyncEngineDeps(
            makeDriver: { _ in driver }, secureStorage: storage,
            reloadApp: reloads.map { count in { count.add() } },
            urlSession: URLSession(configuration: configuration)
        ))(schema, SyncEngineConfig(
            name: Self.name,
            transports: relay.map { [Transport(url: $0.url)] } ?? [],
            externalAppOwner: external.map { AppOwner(id: "", recoveryKey: $0, writeKey: "") },
            syncIntervalMs: 3_600_000))
        engines.append(engine)
        await engine.ready
        return engine
    }

    /// A database that belongs to `phrase`'s owner, holding notes.
    private func owned(_ phrase: String, _ notes: [String] = ["alpha", "beta"]) async throws -> SqliteDriver {
        let driver = try SQLite3Driver(path: ":memory:")
        let engine = try await boot(driver: driver, storage: CountingStorage([mnemonicKey: phrase]))
        for body in notes { XCTAssertTrue(engine.insert("note", ["body": .string(body)]).isOk) }
        return driver
    }

    private func backup(_ phrase: String, _ body: String, passphrase: String? = nil) async throws -> EncryptedEnvelopeV1 {
        let source = try await boot(storage: CountingStorage([mnemonicKey: phrase]))
        XCTAssertTrue(source.insert("note", ["body": .string(body)]).isOk)
        return try await source.exportDatabase(passphrase: passphrase)
    }

    private func until(_ check: () async -> Bool) async throws {
        for _ in 0..<1_000 {
            if await check() { return }
            try await Task.sleep(nanoseconds: 2_000_000)
        }
        XCTFail("condition never held")
    }

    /// Boot refused with `kind`, through every surface an app reads.
    @discardableResult
    private func assertRefused(_ engine: SyncEngine, _ kind: String,
                               file: StaticString = #filePath, line: UInt = #line) async throws -> EngineError {
        let refusal = try XCTUnwrap(engine.getRefusal(), "boot was not refused", file: file, line: line)
        XCTAssertEqual(refusal.kind, kind, file: file, line: line)
        XCTAssertNil(engine.currentOwner, file: file, line: line)
        // Republished on the main thread for SwiftUI.
        try await until {
            await MainActor.run { engine.refusal?.kind == kind && engine.lastError == refusal.description }
        }
        return refusal
    }

    private func thrown(_ work: () async throws -> Void) async -> Error? {
        do { try await work(); return nil } catch { return error }
    }

    /// Storage that "dies" at its next credential write, which lands: the
    /// database is copied at that instant. Returns the copy's path; the reboot
    /// opens it with `dying.inner`, the storage as the dead process left it.
    private func armDeath(_ dying: DyingStorage, _ driver: SqliteDriver) -> String {
        let copy = FileManager.default.temporaryDirectory
            .appendingPathComponent("identity-boot-\(UUID().uuidString).sqlite").path
        dying.onDeath = { try? driver.exec("vacuum into '\(copy)'") }
        return copy
    }

    private func dying(_ seed: [String: String]) -> DyingStorage {
        DyingStorage(seed: seed, key: mnemonicKey, persist: true, onRemove: false)
    }

    // MARK: - The decision table

    func testRule1NoCredentialAndADatabaseThatNeverHadAnOwnerMintsOne() async throws {
        for seed in [[:], [mnemonicKey: ""]] {
            let storage = CountingStorage(seed)
            let driver = try SQLite3Driver(path: ":memory:")
            let engine = try await boot(driver: driver, storage: storage)
            let owner = try XCTUnwrap(engine.currentOwner)
            XCTAssertEqual(owner.mnemonic?.split(separator: " ").count, 12)
            XCTAssertEqual(storage.getItem(mnemonicKey), owner.recoveryKey)
            XCTAssertEqual(meta(driver, "owner:id"), owner.id)
            XCTAssertNil(engine.getRefusal())
        }
    }

    func testRule2AnUnparseableStoredCredentialRefusesWritesNothingContactsNothing() async throws {
        let driver = try await owned(BIP39.createMnemonic())
        let garbage = String(repeating: "word ", count: 11) + "notaword"
        let storage = CountingStorage([mnemonicKey: garbage])
        let relay = OwnerRelay("boot.test")

        let engine = try await boot(driver: driver, storage: storage, relay: relay)

        let refusal = try await assertRefused(engine, "invalidStoredCredential")
        XCTAssertFalse(refusal.description.contains("notaword"))
        XCTAssertEqual(storage.writes, 0)
        XCTAssertEqual(storage.getItem(mnemonicKey), garbage)
        XCTAssertEqual(relay.requestCount, 0)
    }

    func testRule3AnInvalidExternalCredentialRefusesAndNeverFallsThroughToTheStoredOne() async throws {
        let phrase = BIP39.createMnemonic()
        let driver = try await owned(phrase)
        let storage = CountingStorage([mnemonicKey: phrase])
        let relay = OwnerRelay("boot.test")

        let engine = try await boot(driver: driver, storage: storage, relay: relay, external: "not a phrase")

        try await assertRefused(engine, "invalidExternalCredential")
        let owner = await engine.appOwner
        XCTAssertNil(owner)
        XCTAssertEqual(storage.writes, 0)
        XCTAssertEqual(relay.requestCount, 0)
        // No engine-side recovery: only the app can fix what it supplies.
        let restore = await thrown { try await engine.restoreAppOwner(phrase) }
        guard case EngineError.ownerSuppliedByApp? = restore else { return XCTFail("got \(String(describing: restore))") }
        let rekey = await thrown { _ = try await engine.rekeyAppOwner() }
        guard case EngineError.rekeyRefused(let reason)? = rekey else { return XCTFail("got \(String(describing: rekey))") }
        XCTAssertTrue(reason.contains("externalAppOwner"))
        let reset = await thrown { try await engine.resetAppOwner(force: true) }
        guard case EngineError.ownerSuppliedByApp? = reset else { return XCTFail("got \(String(describing: reset))") }
        XCTAssertEqual(storage.writes, 0)
        XCTAssertEqual(storage.getItem(mnemonicKey), phrase)
        XCTAssertEqual(bodies(engine), ["alpha", "beta"])
    }

    func testRule4AMissingCredentialOverADatabaseThatBelongsToAnOwnerRefuses() async throws {
        let driver = try await owned(BIP39.createMnemonic())
        let storage = CountingStorage()
        let relay = OwnerRelay("boot.test")

        let engine = try await boot(driver: driver, storage: storage, relay: relay)

        try await assertRefused(engine, "missingStoredCredential")
        XCTAssertEqual(storage.writes, 0)
        XCTAssertNil(storage.getItem(mnemonicKey))
        XCTAssertEqual(relay.requestCount, 0)
    }

    func testRule4ADatabaseFromBeforeOwnerMarkersCountsAsOwnedWhenItHoldsRows() async throws {
        let driver = try await owned(BIP39.createMnemonic())
        try driver.exec("delete from \"_sync_meta\" where key like 'owner:%'")
        let storage = CountingStorage()
        let relay = OwnerRelay("boot.test")

        let engine = try await boot(driver: driver, storage: storage, relay: relay)

        try await assertRefused(engine, "missingStoredCredential")
        XCTAssertEqual(storage.writes, 0)
        XCTAssertEqual(relay.requestCount, 0)
    }

    func testRule4ADatabaseFromBeforeOwnerMarkersCountsAsOwnedWhenItHasRelayHistory() async throws {
        let driver = try await owned(BIP39.createMnemonic(), [])
        try driver.exec("delete from \"_sync_meta\" where key like 'owner:%'")
        try driver.exec("insert into \"_sync_meta\" (key, value) values ('epoch:https://relay.test', 'e1')")
        let storage = CountingStorage()

        let engine = try await boot(driver: driver, storage: storage)

        try await assertRefused(engine, "missingStoredCredential")
        XCTAssertEqual(storage.writes, 0)
    }

    func testRule5AValidStoredCredentialOfADifferentOwnerRefusesAndKeepsItsSpelling() async throws {
        let driver = try await owned(BIP39.createMnemonic())
        // Not the canonical spelling: a refusal must not tidy it up either.
        let other = "  \(BIP39.createMnemonic())\n"
        let storage = CountingStorage([mnemonicKey: other])
        let relay = OwnerRelay("boot.test")

        let engine = try await boot(driver: driver, storage: storage, relay: relay)

        try await assertRefused(engine, "credentialOwnerMismatch")
        XCTAssertEqual(storage.writes, 0)
        XCTAssertEqual(storage.getItem(mnemonicKey), other)
        XCTAssertEqual(relay.requestCount, 0)
    }

    func testRule5AValidExternalCredentialOfADifferentOwnerRefuses() async throws {
        let driver = try await owned(BIP39.createMnemonic())
        let storage = CountingStorage()
        let relay = OwnerRelay("boot.test")

        let engine = try await boot(driver: driver, storage: storage, relay: relay, external: BIP39.createMnemonic())

        try await assertRefused(engine, "credentialOwnerMismatch")
        XCTAssertEqual(storage.writes, 0)
        XCTAssertEqual(relay.requestCount, 0)
    }

    func testUpgradeADatabaseWithoutAMarkerBootsItsValidCredentialAndGainsTheMarker() async throws {
        let phrase = BIP39.createMnemonic()
        let driver = try await owned(phrase)
        try driver.exec("delete from \"_sync_meta\" where key like 'owner:%'")

        let engine = try await boot(driver: driver, storage: CountingStorage([mnemonicKey: phrase]))

        XCTAssertEqual(meta(driver, "owner:id"), try ownerId(phrase))
        XCTAssertEqual(bodies(engine), ["alpha", "beta"])
    }

    func testAnAdoptedCredentialIsRewrittenInItsCanonicalSpelling() async throws {
        let phrase = BIP39.createMnemonic()
        let driver = try await owned(phrase)
        let storage = CountingStorage([mnemonicKey: "  \(phrase)\n"])

        _ = try await boot(driver: driver, storage: storage)

        XCTAssertEqual(storage.getItem(mnemonicKey), phrase)
        XCTAssertEqual(storage.writes, 1)
    }

    // MARK: - A refused engine

    func testAReadsLocalRowsRefusesWritesExportAndPurgeSyncsNothing() async throws {
        let driver = try await owned(BIP39.createMnemonic())
        let relay = OwnerRelay("boot.test")
        let engine = try await boot(driver: driver, storage: CountingStorage([mnemonicKey: "garbage"]), relay: relay)
        try await assertRefused(engine, "invalidStoredCredential")

        let query = engine.createQuery(
            "select body from \"note\" where isDeleted = 0 order by body", as: Note.self)
        XCTAssertEqual(engine.getQueryRows(query).map(\.body), ["alpha", "beta"])
        XCTAssertEqual(engine.liveQuery(query).rows.map(\.body), ["alpha", "beta"])
        XCTAssertEqual(bodies(engine), ["alpha", "beta"])
        let owner = await engine.appOwner
        XCTAssertNil(owner)

        let insert = engine.insert("note", ["body": "gamma"])
        XCTAssertFalse(insert.isOk)
        XCTAssertEqual(insert.errorMessage?.contains("recovery key"), true)
        XCTAssertFalse(engine.batch { $0.insert("note", ["body": "x"]) }.isOk)
        XCTAssertEqual(engine.purgeDeleted(olderThanMs: 0), 0)
        let export = await thrown { _ = try await engine.exportDatabase() }
        XCTAssertEqual((export as? EngineError)?.kind, "invalidStoredCredential")

        await engine.sync()
        let statuses = await engine.getRelayStatuses()
        XCTAssertEqual(statuses.map(\.url), [relay.url])
        XCTAssertEqual(statuses.map(\.reachable), [false])
        let closed = await engine.closePreviousAppOwner()
        XCTAssertEqual(closed, [])
        XCTAssertEqual(relay.requestCount, 0)
        XCTAssertEqual(bodies(engine), ["alpha", "beta"])
    }

    // MARK: - Recovery

    private func assertRestoringTheDatasOwnPhraseKeepsEveryRow(_ kind: String, stored: String?) async throws {
        let phrase = BIP39.createMnemonic()
        let driver = try await owned(phrase)
        let storage = CountingStorage(stored.map { [mnemonicKey: $0] } ?? [:])
        let relay = OwnerRelay("boot.test")
        let reloads = ReloadCount()
        let engine = try await boot(driver: driver, storage: storage, relay: relay, reloads: reloads)
        try await assertRefused(engine, kind)

        try await engine.restoreAppOwner(phrase)

        XCTAssertEqual(reloads.value, 1)
        XCTAssertNil(engine.getRefusal())
        try await until { await MainActor.run { engine.refusal == nil && engine.lastError == nil } }
        let owner = await engine.appOwner
        XCTAssertEqual(owner?.id, try ownerId(phrase))
        XCTAssertEqual(storage.getItem(mnemonicKey), phrase)
        XCTAssertEqual(bodies(engine), ["alpha", "beta"])
        XCTAssertTrue(engine.insert("note", ["body": "gamma"]).isOk)
        // No relay check, no wipe; sync then resumes as for a booted engine.
        await engine.sync()
        XCTAssertEqual(relay.events(try ownerId(phrase)).count, 3)

        engine.setTransports([])
        let again = try await boot(driver: driver, storage: storage)
        XCTAssertNil(again.getRefusal())
        XCTAssertEqual(bodies(again), ["alpha", "beta", "gamma"])
    }

    func testInvalidStoredCredentialRestoringTheDatasOwnPhraseKeepsEveryRowAndNeedsNoRelay() async throws {
        try await assertRestoringTheDatasOwnPhraseKeepsEveryRow("invalidStoredCredential", stored: "garbage")
    }

    func testMissingStoredCredentialRestoringTheDatasOwnPhraseKeepsEveryRowAndNeedsNoRelay() async throws {
        try await assertRestoringTheDatasOwnPhraseKeepsEveryRow("missingStoredCredential", stored: nil)
    }

    func testCredentialOwnerMismatchRestoringTheDatasOwnPhraseKeepsEveryRowAndNeedsNoRelay() async throws {
        try await assertRestoringTheDatasOwnPhraseKeepsEveryRow("credentialOwnerMismatch", stored: BIP39.createMnemonic())
    }

    func testRestoringAnotherOwnersPhraseBehavesLikeRestoreVerifiedThenWiped() async throws {
        let driver = try await owned(BIP39.createMnemonic())
        let storage = CountingStorage([mnemonicKey: "garbage"])
        let relay = OwnerRelay("boot.test")
        let engine = try await boot(driver: driver, storage: storage, relay: relay)
        try await assertRefused(engine, "invalidStoredCredential")

        let other = BIP39.createMnemonic()
        let refused = await thrown { try await engine.restoreAppOwner(other) }
        guard case EngineError.noBackup? = refused else { return XCTFail("got \(String(describing: refused))") }
        XCTAssertEqual(storage.writes, 0)
        XCTAssertEqual(bodies(engine), ["alpha", "beta"])

        try await engine.restoreAppOwner(other, force: true)
        let owner = await engine.appOwner
        XCTAssertEqual(owner?.id, try ownerId(other))
        XCTAssertEqual(bodies(engine), [])
        XCTAssertEqual(meta(driver, "owner:id"), try ownerId(other))
        XCTAssertNil(engine.getRefusal())
    }

    func testRekeyAppOwnerStartsANewOwnerKeepsTheRowsAndReseedsThem() async throws {
        let phrase = BIP39.createMnemonic()
        let driver = try await owned(phrase)
        let storage = CountingStorage([mnemonicKey: "garbage"])
        let relay = OwnerRelay("boot.test")
        let engine = try await boot(driver: driver, storage: storage, relay: relay)
        try await assertRefused(engine, "invalidStoredCredential")

        let result = try await engine.rekeyAppOwner()

        XCTAssertEqual(result.previousOwnerId, try ownerId(phrase))
        XCTAssertEqual(result.closed, [])
        XCTAssertEqual(storage.getItem(mnemonicKey), result.owner.recoveryKey)
        XCTAssertNil(storage.getItem("\(Self.name):retiringOwner"))
        XCTAssertEqual(meta(driver, "owner:id"), result.owner.id)
        XCTAssertNil(meta(driver, "owner:rekeying"))
        XCTAssertNil(engine.getRefusal())
        XCTAssertEqual(bodies(engine), ["alpha", "beta"])
        await engine.sync()
        XCTAssertEqual(relay.events(result.owner.id).count, 2)
        XCTAssertEqual(relay.events(try ownerId(phrase)).count, 0)
        XCTAssertEqual(relay.closeCalls, [])

        engine.setTransports([])
        let again = try await boot(driver: driver, storage: storage)
        XCTAssertEqual(bodies(again), ["alpha", "beta"])
    }

    func testRekeyAppOwnerRefusesTheDatasOwnCredentialAndPointsAtRestore() async throws {
        let phrase = BIP39.createMnemonic()
        let driver = try await owned(phrase)
        let storage = CountingStorage([mnemonicKey: "garbage"])
        let engine = try await boot(driver: driver, storage: storage)
        try await assertRefused(engine, "invalidStoredCredential")

        let refused = await thrown { _ = try await engine.rekeyAppOwner(recoveryKey: phrase) }

        guard case EngineError.rekeyRefused(let reason)? = refused else { return XCTFail("got \(String(describing: refused))") }
        XCTAssertTrue(reason.contains("restoreAppOwner"))
        XCTAssertEqual(storage.writes, 0)
        XCTAssertNotNil(engine.getRefusal())
    }

    func testResetAppOwnerNeedsForceWhileRefusedThenEmptiesTheDatabase() async throws {
        let driver = try await owned(BIP39.createMnemonic())
        let storage = CountingStorage()
        let relay = OwnerRelay("boot.test")
        let engine = try await boot(driver: driver, storage: storage, relay: relay)
        try await assertRefused(engine, "missingStoredCredential")

        let refused = await thrown { try await engine.resetAppOwner() }
        guard case EngineError.resetUnsafe(let reason)? = refused else { return XCTFail("got \(String(describing: refused))") }
        XCTAssertTrue(reason.contains("Nothing was changed"))
        XCTAssertEqual(storage.writes, 0)
        XCTAssertEqual(relay.requestCount, 0)

        try await engine.resetAppOwner(force: true)
        let owner = try XCTUnwrap(engine.currentOwner)
        XCTAssertEqual(storage.getItem(mnemonicKey), owner.recoveryKey)
        XCTAssertEqual(meta(driver, "owner:id"), owner.id)
        XCTAssertEqual(bodies(engine), [])
        XCTAssertNil(engine.getRefusal())
    }

    func testImportDatabaseRecoversARefusedEngineFromABackupFile() async throws {
        let phrase = BIP39.createMnemonic()
        let file = try await backup(phrase, "from backup")
        let driver = try await owned(BIP39.createMnemonic())
        let engine = try await boot(driver: driver, storage: CountingStorage([mnemonicKey: "garbage"]))
        try await assertRefused(engine, "invalidStoredCredential")

        try await engine.importDatabase(file, recoveryKey: phrase)

        XCTAssertEqual(bodies(engine), ["from backup"])
        XCTAssertEqual(meta(driver, "owner:id"), try ownerId(phrase))
        XCTAssertNil(engine.getRefusal())
        XCTAssertTrue(engine.insert("note", ["body": "after import"]).isOk)
    }

    func testExternalAppOwnerMismatchRekeyAppOwnerMovesTheRowsToTheSuppliedOwner() async throws {
        let driver = try await owned(BIP39.createMnemonic())
        let supplied = BIP39.createMnemonic()
        let storage = CountingStorage()
        let engine = try await boot(driver: driver, storage: storage, external: supplied)
        try await assertRefused(engine, "credentialOwnerMismatch")
        let restore = await thrown { try await engine.restoreAppOwner(supplied) }
        guard case EngineError.ownerSuppliedByApp? = restore else { return XCTFail("got \(String(describing: restore))") }
        let elsewhere = await thrown { _ = try await engine.rekeyAppOwner(recoveryKey: BIP39.createMnemonic()) }
        guard case EngineError.rekeyRefused(let reason)? = elsewhere else { return XCTFail("got \(String(describing: elsewhere))") }
        XCTAssertTrue(reason.contains("owner the app supplies"))

        let result = try await engine.rekeyAppOwner()

        XCTAssertEqual(result.owner.id, try ownerId(supplied))
        XCTAssertEqual(result.closed, [])
        XCTAssertEqual(storage.writes, 0)
        XCTAssertEqual(bodies(engine), ["alpha", "beta"])
        XCTAssertTrue(engine.insert("note", ["body": "gamma"]).isOk)
        let again = try await boot(driver: driver, storage: storage, external: supplied)
        XCTAssertNil(again.getRefusal())
    }

    func testImportUnderExternalAppOwnerAcceptsOnlyABackupOfTheSuppliedOwner() async throws {
        let supplied = BIP39.createMnemonic()
        let mine = try await backup(supplied, "supplied owner's")
        let theirsPhrase = BIP39.createMnemonic()
        let theirs = try await backup(theirsPhrase, "someone else's")
        let driver = try await owned(BIP39.createMnemonic())
        let engine = try await boot(driver: driver, external: supplied)
        try await assertRefused(engine, "credentialOwnerMismatch")

        let refused = await thrown { try await engine.importDatabase(theirs, recoveryKey: theirsPhrase) }
        guard case EngineError.importRefused(let reason)? = refused else { return XCTFail("got \(String(describing: refused))") }
        XCTAssertTrue(reason.contains("externalAppOwner"))
        XCTAssertEqual(bodies(engine), ["alpha", "beta"])
        XCTAssertNotNil(engine.getRefusal())

        try await engine.importDatabase(mine, recoveryKey: supplied)
        XCTAssertEqual(bodies(engine), ["supplied owner's"])
        XCTAssertEqual(meta(driver, "owner:id"), try ownerId(supplied))
        XCTAssertNil(engine.getRefusal())
    }

    // MARK: - Legitimate owner switches still boot

    func testRestoreThenReboot() async throws {
        let relay = OwnerRelay("boot.test")
        let driver = try SQLite3Driver(path: ":memory:")
        let storage = CountingStorage()
        let engine = try await boot(driver: driver, storage: storage, relay: relay)
        let other = BIP39.createMnemonic()
        try await engine.restoreAppOwner(other, force: true)
        engine.setTransports([])

        let again = try await boot(driver: driver, storage: storage, relay: relay)
        XCTAssertEqual(again.currentOwner?.id, try ownerId(other))
        XCTAssertNil(again.getRefusal())
    }

    func testResetThenReboot() async throws {
        let driver = try SQLite3Driver(path: ":memory:")
        let storage = CountingStorage()
        let engine = try await boot(driver: driver, storage: storage)
        try await engine.resetAppOwner(force: true)
        let owner = try XCTUnwrap(engine.currentOwner?.id)

        let again = try await boot(driver: driver, storage: storage)
        XCTAssertEqual(again.currentOwner?.id, owner)
    }

    func testImportOfAnotherOwnersBackupThenRebootTheSnapshotCarriesNoMarker() async throws {
        let file = try await backup(BIP39.createMnemonic(), "imported", passphrase: "pw")
        let mine = BIP39.createMnemonic()
        let driver = try await owned(mine)
        let storage = CountingStorage([mnemonicKey: mine])
        let target = try await boot(driver: driver, storage: storage)
        try await target.importDatabase(file, passphrase: "pw")

        let again = try await boot(driver: driver, storage: storage)
        XCTAssertNil(again.getRefusal())
        XCTAssertEqual(bodies(again), ["imported"])
    }

    func testASnapshotCarryingOwnerKeysCannotMakeTheImportRefuse() async throws {
        let phrase = BIP39.createMnemonic()
        let sourceDriver = try SQLite3Driver(path: ":memory:")
        let source = try await boot(driver: sourceDriver, storage: CountingStorage([mnemonicKey: phrase]))
        try sourceDriver.exec("insert into \"_sync_meta\" (key, value) values ('owner:replacing', 'x')")
        let exported = try await source.exportDatabase()
        // The export leaves every owner: key out.
        let key = try SnapshotCrypto.deriveBackupKey(from: phrase)
        let json = try SnapshotCrypto.decryptStringWithKey(key, exported)
        var body = try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(json.utf8)) as? [String: Any])
        var exportedMeta = try XCTUnwrap(body["meta"] as? [String: String])
        XCTAssertTrue(exportedMeta.keys.filter { $0.hasPrefix("owner:") }.isEmpty)
        // Another engine's file that does carry them is ignored on import.
        exportedMeta["owner:id"] = "x"
        exportedMeta["owner:replacing"] = "x"
        exportedMeta["owner:rekeying"] = "x"
        body["meta"] = exportedMeta
        let tampered = try SnapshotCrypto.encryptStringWithKey(
            key, String(decoding: JSONSerialization.data(withJSONObject: body), as: UTF8.self),
            ownerId: try ownerId(phrase))

        let mine = BIP39.createMnemonic()
        let driver = try await owned(mine)
        let target = try await boot(driver: driver, storage: CountingStorage([mnemonicKey: mine]))
        try await target.importDatabase(tampered, recoveryKey: phrase)

        XCTAssertEqual(meta(driver, "owner:id"), try ownerId(phrase))
        XCTAssertNil(meta(driver, "owner:replacing"))
        XCTAssertNil(meta(driver, "owner:rekeying"))
    }

    func testExternalAppOwnerSwitchedByTheAppTogetherWithAFreshDatabase() async throws {
        let first = try await boot(external: BIP39.createMnemonic())
        XCTAssertNil(first.getRefusal())
        let switched = try await boot(external: BIP39.createMnemonic())
        XCTAssertNil(switched.getRefusal())
        XCTAssertNotNil(switched.currentOwner)
    }

    func testRekeyThenReboot() async throws {
        let driver = try SQLite3Driver(path: ":memory:")
        let storage = CountingStorage()
        let engine = try await boot(driver: driver, storage: storage)
        XCTAssertTrue(engine.insert("note", ["body": "kept"]).isOk)
        let owner = try await engine.rekeyAppOwner(closeOldOwner: false).owner

        let again = try await boot(driver: driver, storage: storage)
        XCTAssertEqual(again.currentOwner?.id, owner.id)
        XCTAssertEqual(bodies(again), ["kept"])
    }

    func testCrashWindowRestoreSavedTheCredentialNotTheWipeBootFinishesTheWipe() async throws {
        let phrase = BIP39.createMnemonic()
        let driver = try await owned(phrase)
        let dying = dying([mnemonicKey: phrase])
        let first = try await boot(driver: driver, storage: dying)
        let copy = armDeath(dying, driver)
        let other = BIP39.createMnemonic()
        try? await first.restoreAppOwner(other, force: true)
        XCTAssertTrue(dying.died)

        let rebootDriver = try SQLite3Driver(path: copy)
        XCTAssertEqual(meta(rebootDriver, "owner:replacing"), try ownerId(other))
        let reboot = try await boot(driver: rebootDriver, storage: dying.inner)
        XCTAssertEqual(reboot.currentOwner?.id, try ownerId(other))
        XCTAssertEqual(bodies(reboot), [])
        XCTAssertEqual(meta(rebootDriver, "owner:id"), try ownerId(other))
        XCTAssertNil(meta(rebootDriver, "owner:replacing"))
    }

    func testCrashWindowResetSavedTheCredentialNotTheWipeBootFinishesTheWipe() async throws {
        let phrase = BIP39.createMnemonic()
        let driver = try await owned(phrase)
        let dying = dying([mnemonicKey: phrase])
        let first = try await boot(driver: driver, storage: dying)
        let copy = armDeath(dying, driver)
        try? await first.resetAppOwner(force: true)
        XCTAssertTrue(dying.died)

        let reboot = try await boot(driver: SQLite3Driver(path: copy), storage: dying.inner)
        let owner = try XCTUnwrap(reboot.currentOwner?.id)
        XCTAssertNotEqual(owner, try ownerId(phrase))
        XCTAssertEqual(bodies(reboot), [])
    }

    func testCrashWindowImportSavedTheCredentialNotTheRowsBootsTheBackupsOwnerReimportCompletes() async throws {
        let backupPhrase = BIP39.createMnemonic()
        let file = try await backup(backupPhrase, "from backup")
        let phrase = BIP39.createMnemonic()
        let driver = try await owned(phrase)
        let dying = dying([mnemonicKey: phrase])
        let first = try await boot(driver: driver, storage: dying)
        let copy = armDeath(dying, driver)
        try? await first.importDatabase(file, recoveryKey: backupPhrase)
        XCTAssertTrue(dying.died)

        let reboot = try await boot(driver: SQLite3Driver(path: copy), storage: dying.inner)
        XCTAssertEqual(reboot.currentOwner?.id, try ownerId(backupPhrase))
        // Not the previous owner's rows under the backup's owner.
        XCTAssertEqual(bodies(reboot), [])
        try await reboot.importDatabase(file)
        XCTAssertEqual(bodies(reboot), ["from backup"])
    }

    func testCrashWindowARekeyFromARefusedBootSavedTheCredentialBootsTheNewOwnerOverTheKeptRows() async throws {
        let driver = try await owned(BIP39.createMnemonic())
        let dying = dying([mnemonicKey: "garbage"])
        let first = try await boot(driver: driver, storage: dying)
        try await assertRefused(first, "invalidStoredCredential")
        let copy = armDeath(dying, driver)
        _ = try? await first.rekeyAppOwner()
        XCTAssertTrue(dying.died)

        let rebootDriver = try SQLite3Driver(path: copy)
        let reboot = try await boot(driver: rebootDriver, storage: dying.inner)
        let owner = try XCTUnwrap(reboot.currentOwner?.id)
        XCTAssertEqual(owner, try ownerId(XCTUnwrap(dying.inner.getItem(mnemonicKey))))
        XCTAssertEqual(meta(rebootDriver, "owner:id"), owner)
        XCTAssertNil(meta(rebootDriver, "owner:rekeying"))
        XCTAssertEqual(bodies(reboot), ["alpha", "beta"])
    }

    func testCrashWindowARekeyKeepsTheRowsEvenWhenAnAbandonedRestoreNamedTheSameOwner() async throws {
        let phrase = BIP39.createMnemonic()
        let next = BIP39.createMnemonic()
        let nextOwner = try ownerId(next)
        let driver = try await owned(phrase)
        let dying = dying([mnemonicKey: phrase])
        let first = try await boot(driver: driver, storage: dying)
        // What a restore to `next` that never reached its credential write
        // leaves in a session that kept running (a boot would have cleared it).
        try driver.exec("insert into \"_sync_meta\" (key, value) values ('owner:replacing', ?)", [.text(nextOwner)])
        let copy = armDeath(dying, driver)
        _ = try? await first.rekeyAppOwner(recoveryKey: next, closeOldOwner: false)
        XCTAssertTrue(dying.died)

        let rebootDriver = try SQLite3Driver(path: copy)
        XCTAssertNil(meta(rebootDriver, "owner:replacing"))
        XCTAssertEqual(meta(rebootDriver, "owner:rekeying"), nextOwner)
        let reboot = try await boot(driver: rebootDriver, storage: dying.inner)
        XCTAssertEqual(reboot.currentOwner?.id, nextOwner)
        XCTAssertEqual(bodies(reboot), ["alpha", "beta"])
    }

    // MARK: - A locked secure store (row 4)

    private func assertBootFailedLocked(_ engine: SyncEngine,
                                        file: StaticString = #filePath, line: UInt = #line) async throws {
        guard case EngineError.secureStorageUnavailable? = engine.getBootFailure() else {
            return XCTFail("expected secureStorageUnavailable, got \(String(describing: engine.getBootFailure()))",
                           file: file, line: line)
        }
        XCTAssertNil(engine.getRefusal(), file: file, line: line)
        XCTAssertNil(engine.currentOwner, file: file, line: line)
        try await until {
            await MainActor.run {
                engine.refusal == nil && engine.bootFailure != nil
                    && engine.lastError == EngineError.secureStorageUnavailable.description
            }
        }
    }

    private func rowCount(_ driver: SqliteDriver) -> Int64 {
        guard case .integer(let n)? = try? driver.select("select count(*) as c from \"note\"").first?["c"] else { return -1 }
        return n
    }

    func testALockedStoreFailsBootWithoutARefusalThenARetryBootsTheOwnerWithEveryRow() async throws {
        let phrase = BIP39.createMnemonic()
        let driver = try await owned(phrase)
        let storage = LockableStorage([mnemonicKey: phrase])
        let relay = OwnerRelay("boot.test")

        let engine = try await boot(driver: driver, storage: storage, relay: relay)

        try await assertBootFailedLocked(engine)
        XCTAssertEqual(meta(driver, "owner:id"), try ownerId(phrase))
        XCTAssertEqual(rowCount(driver), 2)
        // Nothing runs on a failed boot, and nothing is written.
        XCTAssertFalse(engine.insert("note", ["body": "x"]).isOk)
        await engine.sync()
        XCTAssertEqual(engine.purgeDeleted(olderThanMs: 0), 0)
        let restore = await thrown { try await engine.restoreAppOwner(phrase) }
        guard case EngineError.secureStorageUnavailable? = restore else { return XCTFail("got \(String(describing: restore))") }
        let rekey = await thrown { _ = try await engine.rekeyAppOwner() }
        guard case EngineError.secureStorageUnavailable? = rekey else { return XCTFail("got \(String(describing: rekey))") }
        // Still locked: the retry fails the same way.
        let early = await thrown { try await engine.retryBoot() }
        guard case EngineError.secureStorageUnavailable? = early else { return XCTFail("got \(String(describing: early))") }
        XCTAssertEqual(storage.writes, 0)
        XCTAssertEqual(relay.requestCount, 0)
        XCTAssertEqual(rowCount(driver), 2)

        storage.locked = false
        try await engine.retryBoot()

        XCTAssertNil(engine.getBootFailure())
        XCTAssertNil(engine.getRefusal())
        let owner = await engine.appOwner
        XCTAssertEqual(owner?.id, try ownerId(phrase))
        XCTAssertEqual(bodies(engine), ["alpha", "beta"])
        XCTAssertEqual(storage.writes, 0)
        try await until { await MainActor.run { engine.bootFailure == nil && engine.lastError == nil } }
        XCTAssertTrue(engine.insert("note", ["body": "gamma"]).isOk)
        await engine.sync()
        XCTAssertEqual(relay.events(try ownerId(phrase)).count, 3)
        // Booted: another retry is a no-op.
        try await engine.retryBoot()
        XCTAssertEqual(engine.currentOwner?.id, try ownerId(phrase))
    }

    func testALockedStoreOverAnEmptyDatabaseMintsNothingUntilTheRetry() async throws {
        let driver = try SQLite3Driver(path: ":memory:")
        let storage = LockableStorage()

        let engine = try await boot(driver: driver, storage: storage)

        try await assertBootFailedLocked(engine)
        XCTAssertEqual(storage.writes, 0)
        XCTAssertNil(meta(driver, "owner:id"))

        storage.locked = false
        try await engine.retryBoot()

        let owner = try XCTUnwrap(engine.currentOwner)
        XCTAssertEqual(storage.getItem(mnemonicKey), owner.recoveryKey)
        XCTAssertEqual(meta(driver, "owner:id"), owner.id)
        XCTAssertEqual(storage.writes, 1)
    }

    func testARetryAfterUnlockStillRefusesACredentialItCannotTrust() async throws {
        let driver = try await owned(BIP39.createMnemonic())
        let storage = LockableStorage([mnemonicKey: "garbage"])
        let engine = try await boot(driver: driver, storage: storage)
        try await assertBootFailedLocked(engine)

        storage.locked = false
        try await engine.retryBoot()

        try await assertRefused(engine, "invalidStoredCredential")
        XCTAssertNil(engine.getBootFailure())
        XCTAssertEqual(bodies(engine), ["alpha", "beta"])
        XCTAssertEqual(storage.writes, 0)
    }

    func testASwitchWhileTheStoreIsLockedChangesNothing() async throws {
        let phrase = BIP39.createMnemonic()
        let driver = try await owned(phrase)
        let storage = LockableStorage([mnemonicKey: phrase])
        storage.locked = false
        let engine = try await boot(driver: driver, storage: storage)
        storage.locked = true

        let restore = await thrown { try await engine.restoreAppOwner(BIP39.createMnemonic(), force: true) }
        guard case EngineError.secureStorageUnavailable? = restore else { return XCTFail("got \(String(describing: restore))") }
        let rekey = await thrown { _ = try await engine.rekeyAppOwner() }
        guard case EngineError.secureStorageUnavailable? = rekey else { return XCTFail("got \(String(describing: rekey))") }

        XCTAssertEqual(storage.writes, 0)
        XCTAssertNil(meta(driver, "owner:replacing"))
        XCTAssertNil(meta(driver, "owner:rekeying"))
        XCTAssertEqual(engine.currentOwner?.id, try ownerId(phrase))
        XCTAssertEqual(bodies(engine), ["alpha", "beta"])
    }

    func testACustomStoreWithoutCanReadItemBehavesAsBefore() async throws {
        // Absent means absent: first run mints...
        let fresh = LegacyStorage()
        let minted = try await boot(storage: fresh)
        XCTAssertNil(minted.getBootFailure())
        XCTAssertEqual(fresh.getItem(mnemonicKey), minted.currentOwner?.recoveryKey)
        // ...and an owned database without its credential refuses.
        let driver = try await owned(BIP39.createMnemonic())
        let refused = try await boot(driver: driver, storage: LegacyStorage())
        try await assertRefused(refused, "missingStoredCredential")
        XCTAssertNil(refused.getBootFailure())
    }

    // A failed credential write: `SecureStorage` cannot report one, so the
    // engine reads each write back.

    func testAFailedCredentialWriteDuringRestoreLeavesNoSwitchMarkerBehind() async throws {
        let phrase = BIP39.createMnemonic()
        let driver = try await owned(phrase)
        let engine = try await boot(driver: driver, storage: UnwritableStorage([mnemonicKey: phrase]))

        let refused = await thrown { try await engine.restoreAppOwner(BIP39.createMnemonic(), force: true) }

        guard case EngineError.credentialNotSaved? = refused else { return XCTFail("got \(String(describing: refused))") }
        XCTAssertNil(meta(driver, "owner:replacing"))
        XCTAssertEqual(meta(driver, "owner:id"), try ownerId(phrase))
        XCTAssertEqual(engine.currentOwner?.id, try ownerId(phrase))
        XCTAssertEqual(bodies(engine), ["alpha", "beta"])
    }

    func testAFailedCredentialWriteDuringARekeyLeavesNoSwitchMarkerAndKeepsTheOwner() async throws {
        let phrase = BIP39.createMnemonic()
        let driver = try await owned(phrase)
        let engine = try await boot(driver: driver, storage: UnwritableStorage([mnemonicKey: phrase]))

        let refused = await thrown { _ = try await engine.rekeyAppOwner(closeOldOwner: false) }

        guard case EngineError.rekeyRefused? = refused else { return XCTFail("got \(String(describing: refused))") }
        XCTAssertNil(meta(driver, "owner:rekeying"))
        XCTAssertEqual(meta(driver, "owner:id"), try ownerId(phrase))
        XCTAssertEqual(engine.currentOwner?.id, try ownerId(phrase))
        XCTAssertEqual(bodies(engine), ["alpha", "beta"])
        XCTAssertTrue(engine.insert("note", ["body": "still writable"]).isOk)
    }

    func testAFailedCredentialWriteOnFirstRunFailsBootWithoutMarkingTheDatabase() async throws {
        let driver = try SQLite3Driver(path: ":memory:")

        let engine = try await boot(driver: driver, storage: UnwritableStorage())

        XCTAssertNil(engine.getRefusal())
        XCTAssertNil(engine.currentOwner)
        XCTAssertNil(meta(driver, "owner:id"))
        XCTAssertEqual(engine.insert("note", ["body": "x"]).errorMessage, "Database not ready.")
    }
}

/// A Keychain before the first unlock after a reboot: while `locked`, every
/// read answers nil, every write is lost, and `canReadItem` says so. Counts
/// every write attempt.
final class LockableStorage: SecureStorage {
    private let inner: InMemorySecureStorage
    private let lock = NSLock()
    private var isLocked = true
    private var count = 0

    init(_ seed: [String: String] = [:]) { inner = InMemorySecureStorage(seed) }

    var locked: Bool {
        get { lock.withLock { isLocked } }
        set { lock.withLock { isLocked = newValue } }
    }
    var writes: Int { lock.withLock { count } }
    func getItem(_ key: String) -> String? { locked ? nil : inner.getItem(key) }
    func setItem(_ key: String, _ value: String) {
        lock.withLock { count += 1 }
        if !locked { inner.setItem(key, value) }
    }
    func removeItem(_ key: String) {
        lock.withLock { count += 1 }
        if !locked { inner.removeItem(key) }
    }
    func canReadItem(_ key: String) -> Bool { !locked }
}

/// A custom store written before `canReadItem` existed: it implements only
/// the three original requirements, so it gets the default ("readable").
final class LegacyStorage: SecureStorage {
    private var items: [String: String]
    init(_ seed: [String: String] = [:]) { items = seed }
    func getItem(_ key: String) -> String? { items[key] }
    func setItem(_ key: String, _ value: String) { items[key] = value }
    func removeItem(_ key: String) { items[key] = nil }
}

/// Secure storage that counts every write, so a test can assert that a code
/// path wrote nothing at all.
final class CountingStorage: SecureStorage {
    private let inner: InMemorySecureStorage
    private let lock = NSLock()
    private var count = 0

    init(_ seed: [String: String] = [:]) { inner = InMemorySecureStorage(seed) }

    var writes: Int { lock.withLock { count } }
    func getItem(_ key: String) -> String? { inner.getItem(key) }
    func setItem(_ key: String, _ value: String) {
        lock.withLock { count += 1 }
        inner.setItem(key, value)
    }
    func removeItem(_ key: String) {
        lock.withLock { count += 1 }
        inner.removeItem(key)
    }
}

/// A secure store whose writes silently do nothing, like a locked Keychain.
final class UnwritableStorage: SecureStorage {
    private let inner: InMemorySecureStorage
    init(_ seed: [String: String] = [:]) { inner = InMemorySecureStorage(seed) }
    func getItem(_ key: String) -> String? { inner.getItem(key) }
    func setItem(_ key: String, _ value: String) {}
    func removeItem(_ key: String) {}
}

final class ReloadCount: @unchecked Sendable {
    private let lock = NSLock()
    private var count = 0
    var value: Int { lock.withLock { count } }
    func add() { lock.withLock { count += 1 } }
}
