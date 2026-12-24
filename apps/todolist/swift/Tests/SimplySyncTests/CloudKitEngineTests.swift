#if canImport(CloudKit)
import CloudKit
import XCTest

@testable import SimplySync

// Whole devices syncing through the real `CloudKitTransport`, on an in-memory
// iCloud: what happens when the copy is deleted.
final class CloudKitEngineTests: XCTestCase {
    private let schema = Schema(["todo": ["id": .id("todo"), "title": .string]])
    private struct Row: Decodable { let title: String }

    private let iCloud = FakeCloudKitDatabase()
    private var owner: AppOwner!
    private var zone: CKRecordZone.ID { CloudKitTransport.zoneID(forOwner: owner.id, prefix: "simplysync-") }
    private var devices: [SyncEngine] = []

    override func setUp() async throws {
        owner = try AppOwner(recoveryKey: BIP39.createMnemonic())
    }

    override func tearDown() async throws {
        devices.forEach { $0.setTransports([]) }
        devices = []
    }

    /// A signed-in device of this owner, not syncing yet.
    private func device() async throws -> SyncEngine {
        let engine = createSync(SyncEngineDeps(
            makeDriver: { _ in try SQLite3Driver(path: ":memory:") },
            secureStorage: InMemorySecureStorage()))(schema, SyncEngineConfig(name: "icloud"))
        await engine.ready
        try await engine.restoreAppOwner(owner.recoveryKey, force: true)
        let database = iCloud, zone = zone
        engine.transportFactory = { _, _ in CloudKitTransport(database: database, zoneID: zone) }
        devices.append(engine)
        return engine
    }

    /// Sync now, then go offline. What a process remembers about zones is
    /// forgotten first, because each device is a process of its own.
    private func sync(_ engine: SyncEngine) async {
        CloudKitTransport.ensuredZones.remove(zone.zoneName)
        CloudKitTransport.createdZones.remove(zone.zoneName)
        engine.setTransports([Transport(url: CloudKitTransport.base)])
        await engine.sync()
        engine.setTransports([])
    }

    @discardableResult
    private func add(_ title: String, to engine: SyncEngine) throws -> String {
        try XCTUnwrap(engine.insert("todo", ["title": .string(title)]).id)
    }

    private func titles(_ engine: SyncEngine) -> Set<String> {
        Set(engine.loadQuery(
            engine.createQuery("select title from \"todo\" where \"isDeleted\" = 0", as: Row.self)).map(\.title))
    }

    private func assertSynced(_ engine: SyncEngine, line: UInt = #line) {
        guard case .synced = engine.getSyncState() else {
            return XCTFail("\(engine.getSyncState())", line: line)
        }
    }

    func testTwoDevicesSyncThroughICloud() async throws {
        let a = try await device(), b = try await device()
        for n in 0..<5 { try add("\(n)", to: a) }
        iCloud.pageSize = 2
        await sync(a)
        await sync(b)
        XCTAssertEqual(titles(b), titles(a))
        assertSynced(b)
        await sync(a)
        XCTAssertEqual(iCloud.parked(zone)?.count, 5, "nothing is sent twice")
    }

    // MARK: The iCloud copy was deleted

    func testTurningICloudOnAgainAfterDeletingTheCopyUploadsEveryRow() async throws {
        let a = try await device()
        try add("one", to: a)
        try add("two", to: a)
        await sync(a)
        XCTAssertEqual(iCloud.parked(zone)?.count, 2)

        try await CloudKitTransport(database: iCloud, zoneID: zone).deleteEverything()
        XCTAssertNil(iCloud.parked(zone))
        await sync(a)
        XCTAssertEqual(iCloud.parked(zone)?.count, 2, "one sync puts the whole copy back")
        assertSynced(a)

        let b = try await device()
        await sync(b)
        XCTAssertEqual(titles(b), ["one", "two"])
    }

    /// The new edit re-creates the zone, so the pull after it finds one.
    func testAnEditWaitingToUploadDoesNotHideThatTheCopyWasDeleted() async throws {
        let a = try await device()
        try add("one", to: a)
        await sync(a)
        try await CloudKitTransport(database: iCloud, zoneID: zone).deleteEverything()
        try add("two", to: a)
        await sync(a)
        XCTAssertEqual(iCloud.parked(zone)?.count, 2)
        assertSynced(a)
    }

    /// B puts its copy back first, so A finds a zone, but one that lacks the
    /// row A uploaded to the old zone and B never saw.
    func testAZoneAnotherDeviceMadeAgainStillGetsThisDevicesRows() async throws {
        let a = try await device(), b = try await device()
        try add("both have this", to: a)
        await sync(a)
        await sync(b)
        try add("only on A", to: a)
        await sync(a)

        try await CloudKitTransport(database: iCloud, zoneID: zone).deleteEverything()
        await sync(b)
        XCTAssertEqual(iCloud.parked(zone)?.count, 1)
        await sync(a)
        await sync(b)
        XCTAssertEqual(titles(b), ["both have this", "only on A"])
    }

    /// Deleted in iCloud Settings while the app runs: the process still
    /// believes the zone is there.
    func testACopyDeletedWhileTheAppRunsIsPutBack() async throws {
        let a = try await device()
        try add("one", to: a)
        a.setTransports([Transport(url: CloudKitTransport.base)])
        await a.sync()
        try await iCloud.deleteZone(zone)
        try add("two", to: a)
        await a.sync()
        await a.sync()
        XCTAssertEqual(iCloud.parked(zone)?.count, 2)
        assertSynced(a)
    }
}
#endif
