#if canImport(CloudKit)
import CloudKit
import Foundation

@testable import SimplySync

/// One Apple Account's private CloudKit database, in memory. It lives in
/// iCloud, not on a device, so several engines in a test can share it.
final class FakeCloudKitDatabase: CloudKitDatabase, @unchecked Sendable {
    private struct Zone {
        let generation: Int
        var log: [CKRecord] = []
    }

    private let lock = NSLock()
    private var zones: [String: Zone] = [:]
    private var generations = 0
    /// Records per change page.
    var pageSize = 100
    /// CloudKit takes about 1 MB per record, assets aside.
    var maxRecordBytes = 1_000_000
    /// Whether one record above it fails alone or takes the whole request down.
    var refusesWholeRequest = false
    /// More records than this in one save fail the whole request.
    var maxRecordsPerSave = 400
    /// Every save fails with this, as a signed-out device's would.
    var saveError: Error?

    /// Event ids parked in the owner's zone; nil when there is no zone.
    func parked(_ zoneID: CKRecordZone.ID) -> Set<String>? {
        lock.withLock { zones[zoneID.zoneName].map { Set($0.log.map(\.recordID.recordName)) } }
    }

    func zoneExists(_ zoneID: CKRecordZone.ID) async throws -> Bool {
        lock.withLock { zones[zoneID.zoneName] != nil }
    }

    func createZone(_ zoneID: CKRecordZone.ID) async throws {
        lock.withLock {
            guard zones[zoneID.zoneName] == nil else { return }
            generations += 1
            zones[zoneID.zoneName] = Zone(generation: generations)
        }
    }

    func deleteZone(_ zoneID: CKRecordZone.ID) async throws {
        try lock.withLock {
            guard zones.removeValue(forKey: zoneID.zoneName) != nil else { throw CKError(.zoneNotFound) }
        }
    }

    func saveRecords(_ records: [CKRecord]) async throws -> [CKRecord.ID: Result<Void, Error>] {
        try lock.withLock {
            if let saveError { throw saveError }
            func bytes(_ record: CKRecord) -> Int {
                record.allKeys().reduce(0) { $0 + ((record[$1] as? String)?.utf8.count ?? 0) }
            }
            if records.count > maxRecordsPerSave
                || (refusesWholeRequest && records.contains { bytes($0) > maxRecordBytes }) {
                throw CKError(.limitExceeded)
            }
            var results: [CKRecord.ID: Result<Void, Error>] = [:]
            for record in records {
                let name = record.recordID.zoneID.zoneName
                if zones[name] == nil {
                    results[record.recordID] = .failure(CKError(.zoneNotFound))
                } else if bytes(record) > maxRecordBytes {
                    results[record.recordID] = .failure(CKError(.limitExceeded))
                } else if zones[name]!.log.contains(where: { $0.recordID == record.recordID }) {
                    results[record.recordID] = .failure(CKError(.serverRecordChanged))
                } else {
                    zones[name]!.log.append(record)
                    results[record.recordID] = .success(())
                }
            }
            return results
        }
    }

    /// Cursors are "<zone generation>:<records read>". One from an earlier
    /// zone of the same name has expired.
    func changes(in zoneID: CKRecordZone.ID, since cursor: String) async throws -> CloudKitChanges {
        try lock.withLock {
            guard let zone = zones[zoneID.zoneName] else { throw CKError(.zoneNotFound) }
            let parts = cursor.split(separator: ":").compactMap { Int($0) }
            if let generation = parts.first, generation != zone.generation { throw CKError(.changeTokenExpired) }
            let start = parts.last ?? 0
            let page = Array(zone.log.dropFirst(start).prefix(pageSize))
            return CloudKitChanges(records: page, nextCursor: "\(zone.generation):\(start + page.count)",
                                   moreComing: start + page.count < zone.log.count)
        }
    }
}
#endif
