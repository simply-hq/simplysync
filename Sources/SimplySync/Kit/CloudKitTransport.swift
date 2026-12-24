#if canImport(CloudKit)
import CloudKit
import Foundation

/// iCloud as a `SyncTransport`: the owner's encrypted event log parked in a
/// custom zone of the user's own CloudKit private database, instead of (or as
/// well as) a relay.
///
/// Nothing about *what* syncs changes. Records carry the same AES-GCM
/// `SyncEnvelope`s a relay receives, so CloudKit, and Apple, only ever hold
/// ciphertext. Only *where* the log is parked differs:
///
/// - one `SyncEvent` record per envelope, record name = `eventId`, so CloudKit
///   dedupes exactly like a relay (`.ifServerRecordUnchanged` reports an
///   existing name as `serverRecordChanged`, counted as `duplicate`);
/// - the zone's `CKServerChangeToken` is the pull cursor, archived into the
///   engine's string cursor slot;
/// - one zone per owner (`<zonePrefix><ownerId>`), so deleting an owner's iCloud
///   copy is a single zone delete and two owners on one Apple ID never mix.
///
/// Wire it in with `engine.transportFactory = CloudKitTransport.factory(...)`
/// and `engine.setTransports([Transport(url: CloudKitTransport.base)])`. Apple
/// platforms only: TypeScript and Kotlin clients cannot reach this log, so an
/// owner that must sync with them keeps a relay configured alongside.
public struct CloudKitTransport: SyncTransport {
    /// The `Transport(url:)` value that selects iCloud. Deliberately not a URL,
    /// so nothing mistakes it for a relay. It also names this transport's
    /// cursor keys (`push:icloud`, `cursor:icloud`).
    public static let base = "icloud"
    public var id: String { Self.base }

    /// The record type to deploy to the container's Production schema, with
    /// three String fields: `envelope`, `streamId`, `createdAt`.
    public static let recordType = "SyncEvent"
    static let envelopeField = "envelope"
    static let streamIdField = "streamId"
    static let createdAtField = "createdAt"
    /// CloudKit's cap on records per modify operation. The engine pushes larger
    /// batches; they are re-chunked here.
    static let maxRecordsPerOperation = 400
    /// CloudKit takes 1 MB per record, assets aside. This stays a little under
    /// it, because what CloudKit adds to a record is not documented.
    static let maxEnvelopeBytes = 990_000

    let database: any CloudKitDatabase
    let zoneID: CKRecordZone.ID

    /// - Parameters:
    ///   - containerIdentifier: e.g. `"iCloud.com.example.app"`; the app must
    ///     carry the matching iCloud (CloudKit) entitlement.
    ///   - zonePrefix: keep the default unless you already shipped zones under
    ///     another prefix. Changing it later orphans every existing copy.
    public init(containerIdentifier: String, ownerId: String, zonePrefix: String = "simplysync-") {
        self.init(
            database: CKContainer(identifier: containerIdentifier).privateCloudDatabase,
            zoneID: Self.zoneID(forOwner: ownerId, prefix: zonePrefix)
        )
    }

    init(database: any CloudKitDatabase, zoneID: CKRecordZone.ID) {
        self.database = database
        self.zoneID = zoneID
    }

    /// The `SyncEngine.transportFactory` that turns the `CloudKitTransport.base`
    /// entry into this transport and leaves every other base to the relay client.
    public static func factory(
        containerIdentifier: String,
        zonePrefix: String = "simplysync-"
    ) -> (_ base: String, _ identity: Identity) -> (any SyncTransport)? {
        { base, identity in
            guard base == Self.base else { return nil }
            return CloudKitTransport(containerIdentifier: containerIdentifier,
                                     ownerId: identity.ownerId, zonePrefix: zonePrefix)
        }
    }

    static func zoneID(forOwner ownerId: String, prefix: String) -> CKRecordZone.ID {
        CKRecordZone.ID(zoneName: prefix + ownerId, ownerName: CKCurrentUserDefaultName)
    }

    // MARK: SyncTransport

    public func push(_ events: [SyncEnvelope]) async throws -> RelayClient.PushResult {
        guard !events.isEmpty else { return RelayClient.PushResult(accepted: 0, duplicate: 0) }
        try await Self.ensureZone(zoneID, in: database)
        let encoder = JSONEncoder()
        var accepted = 0
        var duplicate = 0
        var tooLarge: [String] = []
        var records: [CKRecord] = []
        for event in events {
            let record = try Self.record(for: event, zoneID: zoneID, encoder: encoder)
            if (record[Self.envelopeField] as? String ?? "").utf8.count > Self.maxEnvelopeBytes {
                tooLarge.append(event.eventId)
            } else {
                records.append(record)
            }
        }
        var chunks = Self.chunks(records, size: Self.maxRecordsPerOperation)
        while !chunks.isEmpty {
            let chunk = chunks.removeFirst()
            var refused: [CKRecord] = []
            do {
                let results = try await database.saveRecords(chunk)
                for record in chunk {
                    guard case .failure(let error)? = results[record.recordID] else { accepted += 1; continue }
                    switch (error as? CKError)?.code {
                    case .serverRecordChanged?: duplicate += 1 // already parked: a relay's "duplicate"
                    case .limitExceeded?: refused.append(record)
                    default: throw error
                    }
                }
            } catch let error as CKError where error.code == .limitExceeded {
                refused = chunk
            } catch {
                throw failure(afterPushing: error)
            }
            // The limit can be the request's, so send what was refused in
            // halves. A record refused on its own is too large itself.
            if chunk.count == 1 {
                tooLarge += refused.map(\.recordID.recordName)
            } else {
                chunks.insert(contentsOf: Self.chunks(refused, size: (refused.count + 1) / 2), at: 0)
            }
        }
        return RelayClient.PushResult(accepted: accepted, duplicate: duplicate, tooLarge: tooLarge)
    }

    public func pull(after cursor: String) async throws -> RelayClient.PullResult {
        // This process had to make the zone although we pulled from one before:
        // it was deleted, and what the push just parked is only part of the log.
        if Self.createdZones.remove(zoneID.zoneName), let lost = Self.lostZoneError(cursor: cursor) { throw lost }
        var position = cursor
        var events: [SyncEnvelope] = []
        let decoder = JSONDecoder()
        while true {
            let page: CloudKitChanges
            do {
                page = try await database.changes(in: zoneID, since: position)
            } catch {
                switch (error as? CKError)?.code {
                case .zoneNotFound?, .userDeletedZone?:
                    // CloudKit's twin of a relay's 404 "unknown owner". With no
                    // cursor nothing is parked here yet; with one, the zone was
                    // deleted and the engine must upload every row again.
                    Self.ensuredZones.remove(zoneID.zoneName)
                    if let lost = Self.lostZoneError(cursor: cursor) { throw lost }
                    return RelayClient.PullResult(events: [], nextCursor: cursor)
                case .changeTokenExpired?:
                    // Either CloudKit forgot our token, or another device made a
                    // deleted zone again under the same name. The second lacks
                    // events only this device had uploaded, and the two look the
                    // same, so answer as above. CloudKit dedupes the re-upload,
                    // and the engine then reads from the start.
                    throw Self.lostZoneError(cursor: cursor) ?? Self.failure(for: error)
                default:
                    throw Self.failure(for: error)
                }
            }
            events += page.records.compactMap { Self.envelope(from: $0, decoder: decoder) }
            position = page.nextCursor
            if !page.moreComing { break }
        }
        return RelayClient.PullResult(events: events, nextCursor: position)
    }

    // ponytail: no stream compaction. A relay's POST /v1/streams/compact has no
    // CloudKit twin yet; tombstoned rows' ciphertext stays parked. Add a
    // queryable `streamId` index plus a delete-by-stream pass when an app hits
    // iCloud quota because of delete churn.

    // MARK: Account / lifecycle

    /// Whether this device can use CloudKit right now: signed in to iCloud and
    /// not restricted. Check it before offering iCloud as a choice.
    public static func accountAvailable(containerIdentifier: String) async -> Bool {
        let status = try? await CKContainer(identifier: containerIdentifier).accountStatus()
        return status == .available
    }

    /// Remove every parked event and blob chunk for this owner (a "Delete iCloud copy" button).
    /// A zone that is already gone counts as deleted. Local data is untouched.
    ///
    /// Stop syncing through iCloud first (`setTransports`, then `await sync()`
    /// for a pass already running): a device that still does finds its copy
    /// gone and uploads it again.
    public func deleteEverything() async throws {
        do {
            try await database.deleteZone(zoneID)
        } catch where !Self.isZoneMissing(error) {
            throw Self.failure(for: error)
        } catch {} // already gone
        Self.ensuredZones.remove(zoneID.zoneName)
    }

    /// The zone must exist before the first save. Checked once per process per
    /// owner. One that had to be made is remembered in `createdZones`, so the
    /// pull that follows can tell a first upload (no cursor) from a zone that
    /// was deleted (a cursor) and must get every row again, not just new ones.
    /// Shared with `CloudKitBlobStore`, which saves into the same zone.
    static func ensureZone(_ zoneID: CKRecordZone.ID, in database: any CloudKitDatabase) async throws {
        guard !ensuredZones.contains(zoneID.zoneName) else { return }
        do {
            if try await !database.zoneExists(zoneID) {
                try await database.createZone(zoneID)
                createdZones.insert(zoneID.zoneName)
            }
        } catch {
            throw Self.failure(for: error)
        }
        ensuredZones.insert(zoneID.zoneName)
    }

    final class ZoneNames: @unchecked Sendable {
        private let lock = NSLock()
        private var names = Set<String>()
        func contains(_ name: String) -> Bool { lock.withLock { names.contains(name) } }
        func insert(_ name: String) { lock.withLock { _ = names.insert(name) } }
        @discardableResult
        func remove(_ name: String) -> Bool { lock.withLock { names.remove(name) != nil } }
    }
    static let ensuredZones = ZoneNames()
    static let createdZones = ZoneNames()

    private func failure(afterPushing error: Error) -> SyncTransportFailure {
        if Self.isZoneMissing(error) { Self.ensuredZones.remove(zoneID.zoneName) }
        return Self.failure(for: error)
    }

    // MARK: Pure helpers (unit-tested without an iCloud account)

    static func record(for envelope: SyncEnvelope, zoneID: CKRecordZone.ID,
                       encoder: JSONEncoder) throws -> CKRecord {
        let record = CKRecord(recordType: recordType,
                              recordID: CKRecord.ID(recordName: envelope.eventId, zoneID: zoneID))
        record[envelopeField] = String(decoding: try encoder.encode(envelope), as: UTF8.self)
        record[streamIdField] = envelope.streamId
        record[createdAtField] = envelope.createdAt
        return record
    }

    static func envelope(from record: CKRecord, decoder: JSONDecoder) -> SyncEnvelope? {
        guard let json = record[envelopeField] as? String else { return nil }
        return try? decoder.decode(SyncEnvelope.self, from: Data(json.utf8))
    }

    /// `""` or an unreadable cursor means "from the beginning", never a crash:
    /// re-reading everything is safe under last-writer-wins.
    static func token(from cursor: String) -> CKServerChangeToken? {
        guard !cursor.isEmpty, let data = Data(base64Encoded: cursor) else { return nil }
        return try? NSKeyedUnarchiver.unarchivedObject(ofClass: CKServerChangeToken.self, from: data)
    }

    static func cursor(from token: CKServerChangeToken?) -> String? {
        guard let token,
              let data = try? NSKeyedArchiver.archivedData(withRootObject: token, requiringSecureCoding: true)
        else { return nil }
        return data.base64EncodedString()
    }

    static func isZoneMissing(_ error: Error) -> Bool {
        guard let ck = error as? CKError else { return false }
        return ck.code == .zoneNotFound || ck.code == .userDeletedZone
            || ck.partialErrorsByItemID?.values.contains(where: isZoneMissing) == true
    }

    /// The zone we pulled from is gone. Answers like a relay that lost the
    /// account, a 404 with a cursor, which makes the engine forget this
    /// transport and upload every row again. nil without a cursor: the account
    /// is empty, not lost.
    static func lostZoneError(cursor: String) -> Error? {
        cursor.isEmpty ? nil : RelayClient.RelayError.http(status: 404, body: "iCloud zone not found")
    }

    static func chunks<T>(_ items: [T], size: Int) -> [[T]] {
        guard size > 0, !items.isEmpty else { return items.isEmpty ? [] : [items] }
        return stride(from: 0, to: items.count, by: size).map {
            Array(items[$0..<min($0 + size, items.count)])
        }
    }

    /// Maps a CloudKit error onto the engine's failure kinds, so a full iCloud
    /// or a signed-out device backs the poller off the way a relay's 413 or 401
    /// does. Anything unrecognised retries at the normal cadence.
    static func failure(for error: Error) -> SyncTransportFailure {
        if let failure = error as? SyncTransportFailure { return failure }
        guard let ck = error as? CKError else {
            return SyncTransportFailure(kind: "unreachable", message: error.localizedDescription)
        }
        switch ck.code {
        case .notAuthenticated:
            return SyncTransportFailure(kind: "authRejected", message: "Not signed in to iCloud.")
        case .quotaExceeded:
            return SyncTransportFailure(kind: "quotaExceeded", message: "iCloud storage is full.")
        case .requestRateLimited, .zoneBusy:
            let retry = ck.retryAfterSeconds.map { " Retry in \(Int($0.rounded(.up)))s." } ?? ""
            return SyncTransportFailure(kind: "rateLimited", message: ck.localizedDescription + retry)
        case .serviceUnavailable, .internalError:
            return SyncTransportFailure(kind: "serverError", message: ck.localizedDescription)
        case .limitExceeded, .invalidArguments, .serverRejectedRequest:
            return SyncTransportFailure(kind: "badRequest", message: ck.localizedDescription)
        case .missingEntitlement, .badContainer:
            return SyncTransportFailure(kind: "badRequest",
                                        message: "This build has no iCloud entitlement for the container.")
        case .partialFailure:
            if let inner = ck.partialErrorsByItemID?.values
                .first(where: { ($0 as? CKError)?.code != .serverRecordChanged }) {
                return failure(for: inner)
            }
            return SyncTransportFailure(kind: "unreachable", message: ck.localizedDescription)
        default:
            return SyncTransportFailure(kind: "unreachable", message: ck.localizedDescription)
        }
    }
}

/// The CloudKit calls the transport makes, so tests can run it against an
/// in-memory database (`FakeCloudKitDatabase`) without an iCloud account.
protocol CloudKitDatabase: Sendable {
    func zoneExists(_ zoneID: CKRecordZone.ID) async throws -> Bool
    func createZone(_ zoneID: CKRecordZone.ID) async throws
    func deleteZone(_ zoneID: CKRecordZone.ID) async throws
    /// Not atomic: one result per record. A name that is already there fails
    /// with `serverRecordChanged`.
    func saveRecords(_ records: [CKRecord]) async throws -> [CKRecord.ID: Result<Void, Error>]
    /// One page of changes after `cursor` ("" = from the beginning).
    func changes(in zoneID: CKRecordZone.ID, since cursor: String) async throws -> CloudKitChanges
}

struct CloudKitChanges {
    var records: [CKRecord]
    var nextCursor: String
    var moreComing: Bool
}

extension CKDatabase: CloudKitDatabase {
    func zoneExists(_ zoneID: CKRecordZone.ID) async throws -> Bool {
        do {
            _ = try await recordZone(for: zoneID)
            return true
        } catch where CloudKitTransport.isZoneMissing(error) {
            return false
        }
    }

    func createZone(_ zoneID: CKRecordZone.ID) async throws {
        let outcome = try await modifyRecordZones(saving: [CKRecordZone(zoneID: zoneID)], deleting: [])
        _ = try outcome.saveResults[zoneID]?.get()
    }

    func deleteZone(_ zoneID: CKRecordZone.ID) async throws {
        let outcome = try await modifyRecordZones(saving: [], deleting: [zoneID])
        try outcome.deleteResults[zoneID]?.get()
    }

    func saveRecords(_ records: [CKRecord]) async throws -> [CKRecord.ID: Result<Void, Error>] {
        try await modifyRecords(
            saving: records, deleting: [],
            savePolicy: .ifServerRecordUnchanged, atomically: false
        ).saveResults.mapValues { $0.map { _ in } }
    }

    func changes(in zoneID: CKRecordZone.ID, since cursor: String) async throws -> CloudKitChanges {
        let page = try await recordZoneChanges(inZoneWith: zoneID, since: CloudKitTransport.token(from: cursor))
        return CloudKitChanges(
            records: page.modificationResultsByID.values.compactMap { try? $0.get().record },
            nextCursor: CloudKitTransport.cursor(from: page.changeToken) ?? cursor,
            moreComing: page.moreComing)
    }
}
#endif
