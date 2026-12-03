import Foundation
import XCTest

@testable import SimplySync

// rekeyAppOwner: move the local data to a new owner, re-seed every relay under
// it, and close the old owner — the Swift port of the TypeScript
// rekey-owner.test.ts. The relay here is owner-aware (TOFU auth, owner-mismatch
// refusal, close -> 410) and sits behind URLProtocol, so the real RelayClient
// push/pull/close requests and their HTTP statuses are what the engine sees.
final class RekeyOwnerTests: XCTestCase {
    private static let name = "rekey"
    private let mnemonicKey = "\(RekeyOwnerTests.name):mnemonic"
    private let retiringKey = "\(RekeyOwnerTests.name):retiringOwner"
    private let schema = Schema(["note": ["id": .id("note"), "body": .nonEmptyString]])
    private var engines: [SyncEngine] = []

    override func tearDown() {
        for engine in engines { engine.setTransports([]) }
        engines = []
        OwnerRelay.unregisterAll()
        super.tearDown()
    }

    // MARK: - Harness

    struct Note: Decodable, Equatable {
        let id: String
        let body: String
        let updatedAt: String
        let isDeleted: Int
    }

    private func allNotes(_ engine: SyncEngine) -> [Note] {
        engine.loadQuery(engine.createQuery(
            "select id, body, updatedAt, isDeleted from \"note\" order by id", as: Note.self))
    }

    private func device(
        _ relays: [OwnerRelay],
        storage: SecureStorage? = nil,
        phrase: String? = nil,
        driver: SqliteDriver? = nil,
        externalAppOwner: AppOwner? = nil
    ) async throws -> (engine: SyncEngine, storage: SecureStorage) {
        let storage = storage ?? InMemorySecureStorage(phrase.map { [mnemonicKey: $0] } ?? [:])
        let driver = try driver ?? SQLite3Driver(path: ":memory:")
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [FakeRelayProtocol.self]
        let engine = createSync(SyncEngineDeps(
            makeDriver: { _ in driver }, secureStorage: storage,
            urlSession: URLSession(configuration: configuration)
        ))(schema, SyncEngineConfig(
            name: Self.name, transports: relays.map { Transport(url: $0.url) },
            externalAppOwner: externalAppOwner, syncIntervalMs: 3_600_000))
        engines.append(engine)
        await engine.ready
        return (engine, storage)
    }

    /// A device with two live notes and one tombstone, all pushed.
    private func seeded(
        _ relays: [OwnerRelay], storage: SecureStorage? = nil, driver: SqliteDriver? = nil
    ) async throws -> (engine: SyncEngine, storage: SecureStorage) {
        let d = try await device(relays, storage: storage, driver: driver)
        XCTAssertTrue(d.engine.insert("note", ["body": "alpha"]).isOk)
        XCTAssertTrue(d.engine.insert("note", ["body": "beta"]).isOk)
        let gone = try XCTUnwrap(d.engine.insert("note", ["body": "gone"]).id)
        XCTAssertTrue(d.engine.delete("note", id: gone).isOk)
        await d.engine.sync()
        return d
    }

    private func until(_ check: () async -> Bool) async throws {
        for _ in 0..<1_000 {
            if await check() { return }
            try await Task.sleep(nanoseconds: 2_000_000)
        }
        XCTFail("condition never held")
    }

    private func refusal(_ work: () async throws -> Void) async -> String? {
        do {
            try await work()
            return nil
        } catch EngineError.rekeyRefused(let reason) {
            return reason
        } catch {
            return "unexpected \(error)"
        }
    }

    // MARK: - rekeyAppOwner

    func testKeepsRowsAndTombstonesReseedsTheNewOwnerAndClosesTheOldOne() async throws {
        let relay = OwnerRelay("relay.test")
        let (engine, storage) = try await seeded([relay])
        let before = allNotes(engine)
        let oldOwner = try XCTUnwrap(engine.currentOwner)
        XCTAssertGreaterThan(relay.events(oldOwner.id).count, 0)

        let result = try await engine.rekeyAppOwner()

        XCTAssertEqual(result.previousOwnerId, oldOwner.id)
        XCTAssertNotEqual(result.owner.id, oldOwner.id)
        XCTAssertEqual(result.owner.mnemonic?.split(separator: " ").count, 12)
        let current = await engine.appOwner
        XCTAssertEqual(current?.id, result.owner.id)
        XCTAssertEqual(storage.getItem(mnemonicKey), result.owner.recoveryKey)
        XCTAssertEqual(allNotes(engine), before)
        XCTAssertEqual(before.filter { $0.isDeleted == 1 }.count, 1)

        // Exactly one event per current row under the new owner, sealed with
        // the new owner's key.
        let fresh = try IdentityDeriver.derive(from: result.owner.recoveryKey)
        let events = relay.events(result.owner.id)
        XCTAssertEqual(events.map(\.eventId).sorted(), before.map(\.updatedAt).sorted())
        for event in events {
            let payload = try Envelope.decrypt(identity: fresh, envelope: event)
            let row = try XCTUnwrap(before.first { $0.id == payload.rowId })
            guard case .int(let flag)? = payload.value["isDeleted"] else { return XCTFail("isDeleted missing") }
            XCTAssertEqual(flag, row.isDeleted)
        }

        XCTAssertEqual(result.closed, [OwnerCloseResult(url: relay.url, outcome: .closed)])
        XCTAssertEqual(relay.isClosed(oldOwner.id), true)
        XCTAssertTrue(relay.events(oldOwner.id).isEmpty)
        XCTAssertNil(storage.getItem(retiringKey))
    }

    func testASecondDeviceRestoringTheNewPhraseConvergesAndAnOldPhraseDeviceGets410() async throws {
        let relay = OwnerRelay("relay.test")
        let a = try await seeded([relay])
        let oldPhrase = try XCTUnwrap(a.engine.currentOwner?.recoveryKey)
        let stale = try await device([relay], phrase: oldPhrase)
        await stale.engine.sync()
        XCTAssertEqual(allNotes(stale.engine).count, 3)

        let owner = try await a.engine.rekeyAppOwner().owner

        // Sync against the closed owner: terminal, carrying status 410.
        await stale.engine.sync()
        guard case .notSynced(_, let terminal, let status) = stale.engine.getSyncState() else {
            return XCTFail("expected notSynced, got \(stale.engine.getSyncState())")
        }
        XCTAssertTrue(terminal)
        XCTAssertEqual(status, 410)
        let statuses = await stale.engine.getRelayStatuses()
        XCTAssertEqual(statuses.first?.lastFailure?.kind, "badRequest")

        // Restoring the closed owner says so instead of "no backup".
        let fresh = try await device([relay])
        do {
            try await fresh.engine.restoreAppOwner(oldPhrase)
            XCTFail("restoring a closed owner must refuse")
        } catch EngineError.ownerClosed {
        } catch {
            XCTFail("expected ownerClosed, got \(error)")
        }
        XCTAssertNotEqual(fresh.engine.currentOwner?.id, try AppOwner(recoveryKey: oldPhrase).id)

        let b = try await device([relay])
        try await b.engine.restoreAppOwner(owner.recoveryKey)
        await b.engine.sync()
        XCTAssertEqual(b.engine.currentOwner?.id, owner.id)
        XCTAssertEqual(allNotes(b.engine), allNotes(a.engine))

        // And edits keep flowing between the two re-keyed devices.
        XCTAssertTrue(b.engine.insert("note", ["body": "after rekey"]).isOk)
        await b.engine.sync()
        await a.engine.sync()
        XCTAssertTrue(allNotes(a.engine).map(\.body).contains("after rekey"))
    }

    func testAnotherDeviceKeepsItsUnsentEditByRekeyingToTheSameNewPhrase() async throws {
        let relay = OwnerRelay("relay.test")
        let a = try await seeded([relay])
        let other = try await device([relay], phrase: try XCTUnwrap(a.engine.currentOwner?.recoveryKey))
        await other.engine.sync()
        // Edited while A re-keys and closes the old owner: it can never reach it.
        relay.offline = true
        XCTAssertTrue(other.engine.insert("note", ["body": "made during the re-key"]).isOk)
        await other.engine.sync()
        relay.offline = false
        let owner = try await a.engine.rekeyAppOwner().owner

        let joined = try await other.engine.rekeyAppOwner(recoveryKey: owner.recoveryKey)

        XCTAssertEqual(joined.owner.id, owner.id)
        XCTAssertEqual(joined.closed, [OwnerCloseResult(url: relay.url, outcome: .closed)])
        await a.engine.sync()
        XCTAssertEqual(allNotes(a.engine), allNotes(other.engine))
        XCTAssertTrue(allNotes(a.engine).map(\.body).contains("made during the re-key"))
    }

    func testUnsentChangesMadeOfflineReachTheNewOwner() async throws {
        let relay = OwnerRelay("relay.test")
        let (engine, _) = try await seeded([relay])
        let oldId = try XCTUnwrap(engine.currentOwner?.id)
        relay.offline = true
        XCTAssertTrue(engine.insert("note", ["body": "never pushed"]).isOk)
        let alpha = try XCTUnwrap(allNotes(engine).first { $0.body == "alpha" })
        XCTAssertTrue(engine.update("note", ["id": .string(alpha.id), "body": "edited offline"]).isOk)
        await engine.sync()
        relay.offline = false

        let owner = try await engine.rekeyAppOwner().owner

        let rows = allNotes(engine)
        XCTAssertTrue(Set(rows.map(\.body)).isSuperset(of: ["never pushed", "edited offline"]))
        XCTAssertEqual(relay.events(owner.id).map(\.eventId).sorted(), rows.map(\.updatedAt).sorted())
        XCTAssertEqual(relay.isClosed(oldId), true)
    }

    func testAnUnreachableRelayLeavesItsClosePendingWithoutBlockingTheSwitch() async throws {
        let up = OwnerRelay("up.test")
        let down = OwnerRelay("down.test")
        let (engine, storage) = try await seeded([up, down])
        let oldOwner = try XCTUnwrap(engine.currentOwner)
        let before = allNotes(engine)
        down.offline = true

        let result = try await engine.rekeyAppOwner()

        XCTAssertEqual(engine.currentOwner?.id, result.owner.id)
        XCTAssertEqual(allNotes(engine), before)
        XCTAssertEqual(result.closed, [
            OwnerCloseResult(url: up.url, outcome: .closed),
            OwnerCloseResult(url: down.url, outcome: .pending),
        ])
        // The old owner's copy on the down relay is untouched, and the
        // credential needed to close it is kept.
        XCTAssertEqual(down.isClosed(oldOwner.id), false)
        XCTAssertEqual(storage.getItem(retiringKey), oldOwner.recoveryKey)

        // A second re-key would overwrite the only slot holding that credential.
        let pendingRefusal = await refusal { _ = try await engine.rekeyAppOwner() }
        XCTAssertEqual(pendingRefusal?.contains("still closing the previous owner"), true)
        XCTAssertEqual(engine.currentOwner?.id, result.owner.id)

        down.offline = false
        let retried = await engine.closePreviousAppOwner()
        XCTAssertEqual(retried, [
            OwnerCloseResult(url: up.url, outcome: .closed),
            OwnerCloseResult(url: down.url, outcome: .closed),
        ])
        XCTAssertEqual(down.events(result.owner.id).count, before.count)
        XCTAssertEqual(down.isClosed(oldOwner.id), true)
        XCTAssertNil(storage.getItem(retiringKey))
        let again = await engine.closePreviousAppOwner()
        XCTAssertEqual(again, [])
    }

    func testEventsForTablesThisBuildDoesNotKnowAreCarriedToTheNewOwner() async throws {
        let relay = OwnerRelay("relay.test")
        let (engine, _) = try await seeded([relay])
        let oldOwner = try XCTUnwrap(engine.currentOwner)
        // A newer app version on another device wrote to a table this build lacks.
        let eventId = HLC.make(deviceId: "newer-device", millis: Int64(Date().timeIntervalSince1970 * 1000))
        relay.append(oldOwner.id, try Envelope.encrypt(
            identity: IdentityDeriver.derive(from: oldOwner.recoveryKey),
            eventId: eventId, deviceId: "newer-device", createdAt: "2026-01-01T00:00:00.000Z",
            payload: SyncPayload(schemaVersion: 1, table: "attachment", op: "upsert",
                                 rowId: "a1", hlc: eventId, value: ["id": .string("a1")])))
        await engine.sync()

        let owner = try await engine.rekeyAppOwner().owner

        let carried = try XCTUnwrap(relay.events(owner.id).first { $0.eventId == eventId })
        let payload = try Envelope.decrypt(
            identity: IdentityDeriver.derive(from: owner.recoveryKey), envelope: carried)
        XCTAssertEqual(payload.table, "attachment")
    }

    func testCloseOldOwnerFalseRekeysWithoutClosingAnything() async throws {
        let relay = OwnerRelay("relay.test")
        let (engine, storage) = try await seeded([relay])
        let oldId = try XCTUnwrap(engine.currentOwner?.id)

        let result = try await engine.rekeyAppOwner(closeOldOwner: false)
        await engine.sync()

        XCTAssertEqual(result.closed, [])
        XCTAssertEqual(relay.closeCalls, [])
        XCTAssertEqual(relay.isClosed(oldId), false)
        XCTAssertEqual(relay.events(result.owner.id).count, 3)
        XCTAssertNil(storage.getItem(retiringKey))
    }

    /// Another device of the old owner may still hold the deleted row and join
    /// the new owner keeping it, so the tombstone must stay.
    func testASyncedDatabaseStillRefusesTombstonePurgeAfterARekey() async throws {
        let relay = OwnerRelay("relay.test")
        let (engine, _) = try await seeded([relay])
        engine.setTransports([])

        _ = try await engine.rekeyAppOwner(closeOldOwner: false)
        XCTAssertEqual(engine.purgeDeleted(olderThanMs: 0), 0)
        // A second re-key finds only the marker and keeps it.
        _ = try await engine.rekeyAppOwner(closeOldOwner: false)
        XCTAssertEqual(engine.purgeDeleted(olderThanMs: 0), 0)
        XCTAssertEqual(allNotes(engine).filter { $0.isDeleted == 1 }.count, 1)
    }

    func testADatabaseThatNeverSyncedStillPurgesAfterARekey() async throws {
        let (engine, _) = try await device([])
        let gone = try XCTUnwrap(engine.insert("note", ["body": "gone"]).id)
        XCTAssertTrue(engine.delete("note", id: gone).isOk)

        _ = try await engine.rekeyAppOwner(closeOldOwner: false)

        XCTAssertEqual(engine.purgeDeleted(olderThanMs: 0), 1)
        XCTAssertEqual(allNotes(engine), [])
    }

    func testRefusesWithoutChangingAnything() async throws {
        let relay = OwnerRelay("relay.test")
        let (engine, _) = try await seeded([relay])
        let current = try XCTUnwrap(engine.currentOwner)
        let same = await refusal { _ = try await engine.rekeyAppOwner(recoveryKey: current.recoveryKey) }
        XCTAssertEqual(same?.contains("current recovery key"), true)
        let invalid = await refusal { _ = try await engine.rekeyAppOwner(recoveryKey: "not a phrase") }
        XCTAssertEqual(invalid?.contains("Invalid recovery key"), true)
        XCTAssertEqual(engine.currentOwner?.id, current.id)
        XCTAssertEqual(relay.closeCalls, [])

        // A supplied phrase is adopted as-is.
        let chosen = BIP39.createMnemonic()
        let owner = try await engine.rekeyAppOwner(recoveryKey: chosen).owner
        XCTAssertEqual(owner.recoveryKey, try IdentityDeriver.derive(from: chosen).recoveryKey)

        // An app that supplies its own owner re-keys it there.
        let external = try AppOwner(recoveryKey: BIP39.createMnemonic())
        let supplied = try await device([relay], externalAppOwner: external)
        let refused = await refusal { _ = try await supplied.engine.rekeyAppOwner() }
        XCTAssertEqual(refused?.contains("externalAppOwner"), true)
        XCTAssertEqual(supplied.engine.currentOwner?.id, external.id)
    }

    /// A push under the old owner that is still in flight when the owner swaps
    /// must not record its delivery into the new owner's metadata: that push
    /// cursor would vouch for the new owner's relay and skip its backfill.
    func testAPassInFlightUnderTheOldOwnerDoesNotWriteIntoTheNewOwnersState() async throws {
        let relay = OwnerRelay("relay.test")
        let (engine, _) = try await seeded([relay])
        let oldId = try XCTUnwrap(engine.currentOwner?.id)
        relay.holdPushes = true
        XCTAssertTrue(engine.insert("note", ["body": "in flight"]).isOk) // starts a pass
        try await until { relay.heldPushes > 0 }

        let rekey = Task { try await engine.rekeyAppOwner() }
        try await until { engine.currentOwner?.id != oldId }
        relay.releasePushes()
        let result = try await rekey.value

        XCTAssertEqual(relay.events(result.owner.id).map(\.eventId).sorted(),
                       allNotes(engine).map(\.updatedAt).sorted())
        XCTAssertEqual(result.closed, [OwnerCloseResult(url: relay.url, outcome: .closed)])
        XCTAssertEqual(relay.isClosed(oldId), true)
    }

    // MARK: - Crash points

    // Each test lets the process "die" at one secure-storage write: the database
    // is copied at that instant and the storage stops taking writes, then a
    // fresh engine boots on the copy and the storage as it was.
    private func crashAt(_ key: String, persist: Bool, onRemove: Bool = false) async throws -> (
        relay: OwnerRelay, oldOwner: AppOwner, before: [Note], reboot: SyncEngine,
        storage: InMemorySecureStorage
    ) {
        let relay = OwnerRelay("relay.test")
        let dying = DyingStorage(seed: [mnemonicKey: BIP39.createMnemonic()],
                                 key: key, persist: persist, onRemove: onRemove)
        let driver = try SQLite3Driver(path: ":memory:")
        let copy = FileManager.default.temporaryDirectory
            .appendingPathComponent("rekey-crash-\(UUID().uuidString).sqlite").path
        let first = try await seeded([relay], storage: dying, driver: driver)
        let oldOwner = try XCTUnwrap(first.engine.currentOwner)
        // One edit sealed under the old owner but never delivered, so the outbox
        // holds an envelope no relay would accept for the new owner.
        relay.offline = true
        XCTAssertTrue(first.engine.insert("note", ["body": "sealed, unsent"]).isOk)
        try await Task.sleep(nanoseconds: 20_000_000)
        await first.engine.sync()
        relay.offline = false
        let before = allNotes(first.engine)
        dying.onDeath = { [engine = first.engine] in
            try? driver.exec("vacuum into '\(copy)'")
            // Runs under the engine lock: the dead process sends nothing more.
            engine.setTransports([])
        }
        Task { _ = try? await first.engine.rekeyAppOwner() }
        try await until { dying.died }
        let reboot = try await device([relay], storage: dying.inner, driver: SQLite3Driver(path: copy))
        return (relay, oldOwner, before, reboot.engine, dying.inner)
    }

    func testCrashAfterTheRetiringCredentialIsStoredBootsTheOldOwnerAndClosesNothing() async throws {
        let (relay, oldOwner, before, reboot, storage) = try await crashAt(retiringKey, persist: true)
        XCTAssertEqual(reboot.currentOwner?.id, oldOwner.id)
        XCTAssertEqual(allNotes(reboot), before)
        try await until { storage.getItem(self.retiringKey) == nil }
        XCTAssertEqual(relay.closeCalls, [])
    }

    func testCrashAfterTheDeliveryStateIsResetBootsTheOldOwnerAndReseedsIt() async throws {
        let (relay, oldOwner, before, reboot, storage) = try await crashAt(mnemonicKey, persist: false)
        XCTAssertEqual(reboot.currentOwner?.id, oldOwner.id)
        XCTAssertEqual(allNotes(reboot), before)
        await reboot.sync()
        try await until { storage.getItem(self.retiringKey) == nil }
        // Re-seeded under the old owner, deduped by event id; nothing closed.
        let events = relay.events(oldOwner.id)
        XCTAssertEqual(events.count, Set(events.map(\.eventId)).count)
        XCTAssertTrue(Set(events.map(\.eventId)).isSuperset(of: before.map(\.updatedAt)))
        XCTAssertEqual(relay.isClosed(oldOwner.id), false)
        XCTAssertEqual(relay.closeCalls, [])
        guard case .synced = reboot.getSyncState() else {
            return XCTFail("expected synced, got \(reboot.getSyncState())")
        }
    }

    func testCrashAfterTheNewCredentialIsStoredBootsTheNewOwnerAndFinishesTheClose() async throws {
        let (relay, oldOwner, before, reboot, storage) = try await crashAt(mnemonicKey, persist: true)
        let owner = try XCTUnwrap(reboot.currentOwner)
        XCTAssertNotEqual(owner.id, oldOwner.id)
        XCTAssertEqual(allNotes(reboot), before)
        XCTAssertTrue(before.map(\.body).contains("sealed, unsent"))
        try await until { storage.getItem(self.retiringKey) == nil }
        guard case .synced = reboot.getSyncState() else {
            return XCTFail("expected synced, got \(reboot.getSyncState())")
        }
        XCTAssertEqual(relay.events(owner.id).map(\.eventId).sorted(), before.map(\.updatedAt).sorted())
        XCTAssertEqual(relay.isClosed(oldOwner.id), true)
    }

    func testCrashAfterTheCloseBeforeTheCredentialIsForgottenRetriesIdempotently() async throws {
        let (relay, oldOwner, _, _, storage) = try await crashAt(retiringKey, persist: false, onRemove: true)
        try await until { storage.getItem(self.retiringKey) == nil }
        XCTAssertEqual(relay.closeCalls, [oldOwner.id, oldOwner.id])
        XCTAssertEqual(relay.isClosed(oldOwner.id), true)
    }
}

/// A secure storage whose first write (or removal) of `key` is the last thing
/// the process does: `persist` says whether that write lands, `onDeath` runs at
/// that instant, and every later write is lost.
final class DyingStorage: SecureStorage {
    let inner: InMemorySecureStorage
    private let key: String
    private let persist: Bool
    private let onRemove: Bool
    var onDeath: (() -> Void)?
    private(set) var died = false

    init(seed: [String: String], key: String, persist: Bool, onRemove: Bool) {
        inner = InMemorySecureStorage(seed)
        self.key = key
        self.persist = persist
        self.onRemove = onRemove
    }

    func getItem(_ key: String) -> String? { inner.getItem(key) }

    func setItem(_ key: String, _ value: String) {
        if died { return }
        if !onRemove, key == self.key, onDeath != nil {
            if persist { inner.setItem(key, value) }
            return die()
        }
        inner.setItem(key, value)
    }

    func removeItem(_ key: String) {
        if died { return }
        if onRemove, key == self.key, onDeath != nil { return die() }
        inner.removeItem(key)
    }

    private func die() {
        onDeath?()
        died = true
    }
}

/// An owner-aware relay: TOFU bearer auth, owner-mismatch refusal, and
/// `POST /v1/owner/close` -> 410 for every later request with the valid token.
final class OwnerRelay {
    struct Owner {
        var token: String
        var events: [SyncEnvelope] = []
        var closed = false
    }

    private static let registryLock = NSLock()
    private static var registry: [String: OwnerRelay] = [:]

    static func find(_ host: String?) -> OwnerRelay? {
        registryLock.withLock { host.flatMap { registry[$0] } }
    }

    static func unregisterAll() {
        registryLock.withLock { registry = [:] }
    }

    let host: String
    var url: String { "http://\(host)" }
    private let lock = NSLock()
    private var owners: [String: Owner] = [:]
    private var closes: [String] = []
    private var requests = 0
    private var isOffline = false
    private var hold: DispatchSemaphore?
    private var held = 0

    init(_ host: String) {
        self.host = host
        Self.registryLock.withLock { Self.registry[host] = self }
    }

    var offline: Bool {
        get { lock.withLock { isOffline } }
        set { lock.withLock { isOffline = newValue } }
    }
    var closeCalls: [String] { lock.withLock { closes } }
    /// Every request that reached this relay, of any kind.
    var requestCount: Int { lock.withLock { requests } }
    var heldPushes: Int { lock.withLock { held } }
    /// Park every push until `releasePushes()`.
    var holdPushes: Bool {
        get { lock.withLock { hold != nil } }
        set { lock.withLock { hold = newValue ? DispatchSemaphore(value: 0) : nil } }
    }

    func releasePushes() {
        let (gate, count) = lock.withLock { () -> (DispatchSemaphore?, Int) in
            defer { hold = nil }
            return (hold, held)
        }
        for _ in 0..<count { gate?.signal() }
    }

    func events(_ ownerId: String) -> [SyncEnvelope] { lock.withLock { owners[ownerId]?.events ?? [] } }
    func isClosed(_ ownerId: String) -> Bool? { lock.withLock { owners[ownerId]?.closed } }
    func append(_ ownerId: String, _ event: SyncEnvelope) {
        lock.withLock { owners[ownerId]?.events.append(event) }
    }

    private struct PushBody: Decodable { let ownerId: String; let events: [SyncEnvelope] }
    private struct PullBody: Encodable { let events: [SyncEnvelope]; let nextCursor: String }

    func handle(_ request: URLRequest, body: Data) throws -> (Int, Data) {
        lock.withLock { requests += 1 }
        let isPush = request.httpMethod == "POST" && request.url?.path == "/v1/events"
        if isPush, let gate = lock.withLock({ () -> DispatchSemaphore? in
            if hold != nil { held += 1 }
            return hold
        }) {
            gate.wait()
        }
        return try lock.withLock {
            if isOffline { throw URLError(.notConnectedToInternet) }
            let path = request.url?.path ?? ""
            let token = String((request.value(forHTTPHeaderField: "Authorization") ?? "").dropFirst(7))
            let json = (try? JSONSerialization.jsonObject(with: body)) as? [String: Any]
            let query = URLComponents(url: request.url!, resolvingAgainstBaseURL: false)?.queryItems ?? []
            let ownerId = (json?["ownerId"] as? String)
                ?? query.first { $0.name == "ownerId" }?.value ?? ""
            func reply(_ status: Int, _ object: Any) -> (Int, Data) {
                (status, (try? JSONSerialization.data(withJSONObject: object)) ?? Data())
            }
            if let owner = owners[ownerId], owner.token != token { return reply(401, ["error": "Unauthorized"]) }
            if path == "/v1/owner/close" {
                closes.append(ownerId)
                guard let owner = owners[ownerId] else { return reply(404, ["error": "Unknown owner"]) }
                owners[ownerId]?.events = []
                owners[ownerId]?.closed = true
                return reply(200, ["closed": true, "deletedEvents": owner.events.count, "deletedBlobs": 0])
            }
            if owners[ownerId]?.closed == true { return reply(410, ["error": "Owner closed"]) }
            guard path == "/v1/events" else { return reply(404, ["error": "Not found"]) }
            if request.httpMethod == "POST" {
                let push = try JSONDecoder().decode(PushBody.self, from: body)
                if push.events.contains(where: { $0.ownerId != ownerId }) {
                    return reply(400, ["error": "Event owner mismatch"])
                }
                if owners[ownerId] == nil { owners[ownerId] = Owner(token: token) }
                var accepted = 0
                for event in push.events where !owners[ownerId]!.events.contains(where: { $0.eventId == event.eventId }) {
                    owners[ownerId]!.events.append(event)
                    accepted += 1
                }
                return reply(200, ["accepted": accepted, "duplicate": push.events.count - accepted])
            }
            guard let owner = owners[ownerId] else { return reply(404, ["error": "Unknown owner"]) }
            let after = min(Int(query.first { $0.name == "after" }?.value ?? "") ?? 0, owner.events.count)
            let slice = Array(owner.events[after...])
            return (200, try JSONEncoder().encode(PullBody(events: slice, nextCursor: String(after + slice.count))))
        }
    }
}

/// Routes every request of a test session to the `OwnerRelay` registered for
/// its host; an unknown host is unreachable.
final class FakeRelayProtocol: URLProtocol {
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    override func startLoading() {
        let request = self.request
        let body = Self.body(of: request)
        DispatchQueue.global().async { [self] in
            do {
                guard let relay = OwnerRelay.find(request.url?.host) else {
                    throw URLError(.cannotFindHost)
                }
                let (status, data) = try relay.handle(request, body: body)
                let response = HTTPURLResponse(url: request.url!, statusCode: status,
                                               httpVersion: "HTTP/1.1", headerFields: nil)!
                client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
                client?.urlProtocol(self, didLoad: data)
                client?.urlProtocolDidFinishLoading(self)
            } catch {
                client?.urlProtocol(self, didFailWithError: error)
            }
        }
    }

    private static func body(of request: URLRequest) -> Data {
        if let body = request.httpBody { return body }
        guard let stream = request.httpBodyStream else { return Data() }
        stream.open()
        defer { stream.close() }
        var data = Data()
        var buffer = [UInt8](repeating: 0, count: 16_384)
        while stream.hasBytesAvailable {
            let read = stream.read(&buffer, maxLength: buffer.count)
            if read <= 0 { break }
            data.append(buffer, count: read)
        }
        return data
    }
}
