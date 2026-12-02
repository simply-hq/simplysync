#if canImport(CloudKit)
import CloudKit
import Foundation

/// iCloud as a `BlobStore`: an owner's encrypted blob chunks parked beside its
/// event log, in the same `<zonePrefix><ownerId>` zone `CloudKitTransport` uses.
///
/// - one `SyncBlob` record per chunk, record name `blob-<hash>`, so a chunk
///   that is already parked dedupes the way a relay's `PUT /v1/blobs/:hash`
///   does. The prefix is there because CloudKit refuses record names that start
///   with `_`, and a base64url hash can;
/// - the stored bytes (`nonce ‖ ciphertext`) as a `CKAsset` in field `chunk`,
///   so Apple only ever holds ciphertext;
/// - errors map onto the same failure kinds as `CloudKitTransport`, and its
///   `deleteEverything()` deletes the zone, so the chunks go with the log.
public struct CloudKitBlobStore: BlobStore {
    /// The record type to deploy to the container's Production schema, with
    /// one Asset field: `chunk`.
    public static let recordType = "SyncBlob"
    static let chunkField = "chunk"
    static let recordNamePrefix = "blob-"

    let containerIdentifier: String
    let zoneID: CKRecordZone.ID

    /// Same parameters, and the same `zonePrefix` default, as `CloudKitTransport`;
    /// a different prefix parks the chunks in a zone the log is not in.
    public init(containerIdentifier: String, ownerId: String, zonePrefix: String = "simplysync-") {
        self.containerIdentifier = containerIdentifier
        self.zoneID = CloudKitTransport.zoneID(forOwner: ownerId, prefix: zonePrefix)
    }

    /// Resolved per call, so building a store never touches CloudKit.
    private var database: CKDatabase { CKContainer(identifier: containerIdentifier).privateCloudDatabase }

    public func hasBlob(_ hash: String) async throws -> Bool {
        try await fetch(hash, desiredKeys: []) != nil
    }

    public func putBlob(_ hash: String, _ bytes: Data) async throws {
        // A relay recomputes the hash and refuses a mismatch; CloudKit cannot.
        guard Base64URL.encode(Crypto.sha256(bytes)) == hash else {
            throw SyncTransportFailure(kind: "badRequest", message: "Chunk bytes do not match hash \(hash).")
        }
        let database = database
        try await CloudKitTransport.ensureZone(zoneID, in: database)
        let file = FileManager.default.temporaryDirectory
            .appendingPathComponent("simplysync-blob-\(UUID().uuidString)")
        try bytes.write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        let record = CKRecord(recordType: Self.recordType, recordID: Self.recordID(hash, zoneID: zoneID))
        record[Self.chunkField] = CKAsset(fileURL: file)
        let results: [CKRecord.ID: Result<CKRecord, Error>]
        do {
            results = try await database.modifyRecords(
                saving: [record], deleting: [],
                savePolicy: .ifServerRecordUnchanged, atomically: false).saveResults
        } catch {
            if Self.code(of: error, for: record.recordID) == .serverRecordChanged { return }
            throw CloudKitTransport.failure(for: error)
        }
        if case .failure(let error)? = results[record.recordID],
           (error as? CKError)?.code != .serverRecordChanged { // already parked: a relay's dedupe
            throw CloudKitTransport.failure(for: error)
        }
    }

    public func getBlob(_ hash: String) async throws -> Data? {
        guard let record = try await fetch(hash, desiredKeys: [Self.chunkField]) else { return nil }
        guard let url = (record[Self.chunkField] as? CKAsset)?.fileURL else {
            throw SyncTransportFailure(kind: "serverError", message: "iCloud record for chunk \(hash) has no asset.")
        }
        return try Data(contentsOf: url)
    }

    /// nil when the chunk, or the whole zone, is not there: a relay's 404.
    private func fetch(_ hash: String, desiredKeys: [CKRecord.FieldKey]) async throws -> CKRecord? {
        let id = Self.recordID(hash, zoneID: zoneID)
        do {
            switch try await database.records(for: [id], desiredKeys: desiredKeys)[id] {
            case .success(let record)?: return record
            case .failure(let error)?: throw error
            case nil: return nil
            }
        } catch {
            switch Self.code(of: error, for: id) {
            case .unknownItem?, .zoneNotFound?, .userDeletedZone?: return nil
            default: throw CloudKitTransport.failure(for: error)
            }
        }
    }

    /// The error code for one record, looking inside a partial failure.
    private static func code(of error: Error, for id: CKRecord.ID) -> CKError.Code? {
        let ck = error as? CKError
        return (ck?.partialErrorsByItemID?[id] as? CKError)?.code ?? ck?.code
    }

    static func recordID(_ hash: String, zoneID: CKRecordZone.ID) -> CKRecord.ID {
        CKRecord.ID(recordName: recordNamePrefix + hash, zoneID: zoneID)
    }
}

extension CloudKitTransport {
    /// The blob store behind a configured `Transport(url:)` base: iCloud for
    /// `CloudKitTransport.base`, the relay's `/v1/blobs` for an http(s) URL,
    /// nil for anything else. Pass the same `containerIdentifier` and
    /// `zonePrefix` as `factory(...)`.
    public static func blobStore(
        for base: String, identity: Identity,
        containerIdentifier: String, zonePrefix: String = "simplysync-"
    ) -> (any BlobStore)? {
        if base == Self.base {
            return CloudKitBlobStore(containerIdentifier: containerIdentifier,
                                     ownerId: identity.ownerId, zonePrefix: zonePrefix)
        }
        guard let url = URL(string: base), ["http", "https"].contains(url.scheme) else { return nil }
        return RelayClient(baseURL: url, ownerId: identity.ownerId, relayAuth: identity.relayAuth)
    }
}
#endif
