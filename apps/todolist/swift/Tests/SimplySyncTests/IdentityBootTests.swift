import Foundation
import XCTest

@testable import SimplySync

// Identity at boot (docs/local-first/sync.md, "Identity at boot"): which
// credential boot adopts and when it refuses.
final class IdentityBootTests: XCTestCase {
    private static let name = "boot"
    private let mnemonicKey = "\(IdentityBootTests.name):mnemonic"
    private let schema = Schema(["note": ["id": .id("note"), "body": .nonEmptyString]])

    private struct Note: Decodable { let body: String }

    private func bodies(_ engine: SyncEngine) -> [String] {
        engine.loadQuery(engine.createQuery(
            "select body from \"note\" where isDeleted = 0 order by body", as: Note.self)).map(\.body)
    }

    private func boot(
        driver: SqliteDriver? = nil,
        storage: SecureStorage = CountingStorage(),
        external: String? = nil
    ) async throws -> SyncEngine {
        let driver = try driver ?? SQLite3Driver(path: ":memory:")
        let engine = createSync(SyncEngineDeps(
            makeDriver: { _ in driver }, secureStorage: storage
        ))(schema, SyncEngineConfig(
            name: Self.name,
            externalAppOwner: external.map { AppOwner(id: "", recoveryKey: $0, writeKey: "") },
            syncIntervalMs: 3_600_000))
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

    func testAnInvalidExternalCredentialNeverFallsThroughToTheStoredOne() async throws {
        let phrase = BIP39.createMnemonic()
        let driver = try await owned(phrase)
        let storage = CountingStorage([mnemonicKey: phrase])

        let engine = try await boot(driver: driver, storage: storage, external: "not a phrase")

        XCTAssertEqual(storage.writes, 0)
        XCTAssertEqual(storage.getItem(mnemonicKey), phrase)
        let owner = await engine.appOwner
        XCTAssertNil(owner)
    }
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
