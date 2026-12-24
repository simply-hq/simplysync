#if canImport(CloudKit)
import CloudKit
import XCTest

@testable import SimplySync

// Whole devices syncing through the real `CloudKitTransport`, on an in-memory
// iCloud: what happens when the copy is deleted, and when a row is too large.
final class CloudKitEngineTests: XCTestCase {
    private let schema = Schema(["todo": ["id": .id("todo"), "title": .string]])
    private struct Row: Decodable { let title: String }

    /// Encrypted and encoded, this is a record of about 1.2 MB.
    private let huge = String(repeating: "x", count: 900_000)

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

    // MARK: A row too large for iCloud

    func testARowTooLargeForICloudStaysBehindAndTheRestSyncsBothWays() async throws {
        let a = try await device(), b = try await device()
        let big = try add(huge, to: a)
        try add("from A", to: a)
        try add("from B", to: b)
        await sync(b)
        await sync(a)
        await sync(b)
        XCTAssertEqual(titles(a), [huge, "from A", "from B"])
        XCTAssertEqual(titles(b), ["from A", "from B"])

        // Said on every sync, also when there is nothing new to send.
        for _ in 0..<2 {
            guard case .notSynced(let error, false, nil) = a.getSyncState() else {
                return XCTFail("\(a.getSyncState())")
            }
            XCTAssertEqual(error, "1 item is too large to sync, so it stays on this device. Everything else is synced.")
            await sync(a)
        }
        a.setTransports([Transport(url: CloudKitTransport.base)])
        await a.sync()
        let statuses = await a.getRelayStatuses()
        let status = try XCTUnwrap(statuses.first)
        XCTAssertTrue(status.reachable)
        XCTAssertEqual(status.lastFailure?.kind, "itemTooLarge")

        XCTAssertTrue(a.update("todo", ["id": .string(big), "title": .string("shorter")]).isOk)
        await a.sync()
        assertSynced(a)
        await sync(b)
        XCTAssertEqual(titles(b), ["shorter", "from A", "from B"])
    }

    /// The queue of a device that was stuck: the old version is still first.
    func testAnOversizedVersionThatWasReplacedIsDropped() async throws {
        let a = try await device(), b = try await device()
        let id = try add(huge, to: a)
        XCTAssertTrue(a.update("todo", ["id": .string(id), "title": .string("shorter")]).isOk)
        await sync(a)
        assertSynced(a)
        await sync(b)
        XCTAssertEqual(titles(b), ["shorter"])
    }

    /// A delete carries the whole row, so it can be too large as well.
    func testDeletingARowThatGrewTooLargeStillReachesOtherDevices() async throws {
        let a = try await device(), b = try await device()
        let id = try add("small", to: a)
        await sync(a)
        await sync(b)
        XCTAssertTrue(a.update("todo", ["id": .string(id), "title": .string(huge)]).isOk)
        await sync(a)
        XCTAssertTrue(a.delete("todo", id: id).isOk)
        await sync(a)
        assertSynced(a)
        await sync(b)
        XCTAssertEqual(titles(b), [])
    }

    /// Our own size check could be off, so CloudKit's answer counts too,
    /// whether it refuses the one record or the request that holds it.
    func testARowOnlyCloudKitFindsTooLargeStaysBehindToo() async throws {
        iCloud.maxRecordBytes = 2_000
        for wholeRequest in [false, true] {
            iCloud.refusesWholeRequest = wholeRequest
            owner = try AppOwner(recoveryKey: BIP39.createMnemonic())
            let a = try await device(), b = try await device()
            try add("from B", to: b)
            await sync(b)
            try add(String(repeating: "x", count: 3_000), to: a)
            try add("one", to: a)
            try add("two", to: a)
            await sync(a)
            await sync(b)
            XCTAssertTrue(titles(a).contains("from B"))
            XCTAssertEqual(titles(b), ["one", "two", "from B"])
            guard case .notSynced = a.getSyncState() else { return XCTFail("the row left behind is reported") }
        }
    }

    func testARequestTooLargeIsSentInHalves() async throws {
        iCloud.maxRecordsPerSave = 3
        let a = try await device()
        for n in 0..<10 { try add("\(n)", to: a) }
        await sync(a)
        XCTAssertEqual(iCloud.parked(zone)?.count, 10)
        assertSynced(a)
    }

    /// Any other failure still stops the upload: nothing is passed over.
    func testAnotherFailureLeavesTheWholeQueue() async throws {
        let a = try await device()
        try add(huge, to: a)
        try add("one", to: a)
        iCloud.saveError = CKError(.notAuthenticated)
        await sync(a)
        XCTAssertEqual(iCloud.parked(zone)?.count, 0)
        iCloud.saveError = nil
        await sync(a)
        XCTAssertEqual(iCloud.parked(zone)?.count, 1)
    }
}
#endif
