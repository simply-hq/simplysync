import Foundation
import CommonCrypto

/// The encrypted DB-snapshot file — port of `EncryptedEnvelopeV1` in
/// @simplysync/protocol's snapshot-crypto.ts, field for field, so a backup
/// written by one engine opens in another. Encode it with `JSONEncoder` to get
/// the file; `nil` fields are omitted, as TypeScript omits them.
///
/// `keying: "recovery-phrase"` is the historical wire name for a key derived
/// from the owner's recovery credential (`sf1_` key or BIP39 phrase); `ownerId`
/// rides in the clear so a wrong credential fails before decrypting.
/// `keying: "passphrase"` stretches a separate passphrase with PBKDF2.
public struct EncryptedEnvelopeV1: Codable, Equatable {
    public struct Cipher: Codable, Equatable {
        public let algo: String
        public let nonce: String // base64url
        public let tag: String // base64url, the 16-byte GCM tag
    }

    public struct Kdf: Codable, Equatable {
        public let algo: String
        /// Always "SHA-256" when written; TypeScript does not check it on read.
        public let hash: String?
        public let iterations: Int
        public let salt: String // base64url
    }

    public let format: String
    public let version: Int
    public let keying: String
    public let ownerId: String?
    public let kdf: Kdf?
    public let cipher: Cipher
    public let ciphertext: String // base64url

    /// The TypeScript `isEncryptedEnvelope` check.
    public var isValid: Bool {
        guard format == SnapshotCrypto.format, version == SnapshotCrypto.version,
              cipher.algo == "AES-256-GCM" else { return false }
        switch keying {
        case "recovery-phrase": return ownerId != nil
        case "passphrase": return kdf?.algo == "PBKDF2"
        default: return false
        }
    }
}

public enum SnapshotCryptoError: Error, Equatable {
    /// Not a recognized encrypted backup (TypeScript `InvalidBackupEnvelopeError`).
    case invalidEnvelope
    /// Wrong secret or a tampered file: the GCM tag did not verify
    /// (TypeScript `PassphraseDecryptError`).
    case decryptFailed
    case emptyPassphrase
}

/// AES-256-GCM over the snapshot JSON, keyed by the recovery credential or a
/// PBKDF2-HMAC-SHA256 passphrase. No AAD: the envelope binds nothing else, as in
/// TypeScript. Ciphertext and tag are stored separately, unlike event envelopes.
public enum SnapshotCrypto {
    public static let format = "simplysync-db-snapshot"
    public static let version = 1
    public static let defaultIterations = 600_000
    /// Upper bound on the iteration count read from an untrusted file, so a
    /// tampered envelope cannot pin a restore to an arbitrary KDF cost. No lower
    /// bound: a lowered count only derives the wrong key and fails the tag.
    static let maxIterations = 10_000_000
    private static let saltBytes = 16
    private static let nonceBytes = 12
    private static let keyBytes = 32
    private static let tagBytes = 16
    private static let backupKeyPath = ["SimplySync", "BackupKey"]

    /// The dedicated backup key (`deriveBackupKeyBytes`): SLIP-21
    /// `["SimplySync","BackupKey"]` for a phrase, HKDF label `backup-key` for an
    /// `sf1_` key. Distinct from the data key, so backup ciphertext can never be
    /// confused with row ciphertext.
    public static func deriveBackupKey(from recoveryKey: String) throws -> Data {
        let trimmed = recoveryKey.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.hasPrefix(IdentityDeriver.recoveryKeyPrefix) && BIP39.isValid(trimmed) {
            return Crypto.slip21(seed: try BIP39.entropy(from: BIP39.normalize(trimmed)),
                                 path: backupKeyPath)
        }
        return Crypto.deriveBytes(secret: try IdentityDeriver.decodeRecoveryKey(trimmed),
                                  label: "backup-key", byteLength: keyBytes)
    }

    public static func encryptStringWithKey(_ key: Data, _ plaintext: String,
                                            ownerId: String) throws -> EncryptedEnvelopeV1 {
        let sealed = try seal(key, plaintext)
        return EncryptedEnvelopeV1(format: format, version: version, keying: "recovery-phrase",
                                   ownerId: ownerId, kdf: nil, cipher: sealed.cipher,
                                   ciphertext: sealed.ciphertext)
    }

    public static func decryptStringWithKey(_ key: Data, _ envelope: EncryptedEnvelopeV1) throws -> String {
        guard envelope.isValid, envelope.keying == "recovery-phrase" else {
            throw SnapshotCryptoError.invalidEnvelope
        }
        return try open(key, envelope)
    }

    public static func encryptStringWithPassphrase(
        _ passphrase: String, _ plaintext: String, iterations: Int = defaultIterations
    ) throws -> EncryptedEnvelopeV1 {
        guard !passphrase.isEmpty else { throw SnapshotCryptoError.emptyPassphrase }
        let salt = Crypto.randomBytes(saltBytes)
        let key = try pbkdf2(passphrase, salt: salt, iterations: iterations)
        let sealed = try seal(key, plaintext)
        return EncryptedEnvelopeV1(
            format: format, version: version, keying: "passphrase", ownerId: nil,
            kdf: .init(algo: "PBKDF2", hash: "SHA-256", iterations: iterations,
                       salt: Base64URL.encode(salt)),
            cipher: sealed.cipher, ciphertext: sealed.ciphertext)
    }

    public static func decryptStringWithPassphrase(_ passphrase: String,
                                                   _ envelope: EncryptedEnvelopeV1) throws -> String {
        guard envelope.isValid, envelope.keying == "passphrase", let kdf = envelope.kdf,
              kdf.iterations > 0, kdf.iterations <= maxIterations,
              let salt = Base64URL.decode(kdf.salt) else {
            throw SnapshotCryptoError.invalidEnvelope
        }
        return try open(try pbkdf2(passphrase, salt: salt, iterations: kdf.iterations), envelope)
    }

    /// PBKDF2-HMAC-SHA256 over the NFKC-normalized UTF-8 passphrase — what the
    /// TypeScript default (WebCrypto) KDF derives, so visually identical
    /// passphrases typed on different keyboards open the same file.
    static func pbkdf2(_ passphrase: String, salt: Data, iterations: Int) throws -> Data {
        let password = Data(passphrase.precomposedStringWithCompatibilityMapping.utf8)
        var key = Data(count: keyBytes)
        let status = key.withUnsafeMutableBytes { out in
            salt.withUnsafeBytes { saltBytes in
                password.withUnsafeBytes { passwordBytes in
                    CCKeyDerivationPBKDF(
                        CCPBKDFAlgorithm(kCCPBKDF2),
                        passwordBytes.baseAddress?.assumingMemoryBound(to: CChar.self), password.count,
                        saltBytes.baseAddress?.assumingMemoryBound(to: UInt8.self), salt.count,
                        CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256), UInt32(iterations),
                        out.baseAddress?.assumingMemoryBound(to: UInt8.self), keyBytes)
                }
            }
        }
        // CommonCrypto refuses an empty password or salt that WebCrypto accepts;
        // either way no key can open the file.
        guard status == kCCSuccess else { throw SnapshotCryptoError.decryptFailed }
        return key
    }

    private static func seal(_ key: Data, _ plaintext: String) throws
        -> (cipher: EncryptedEnvelopeV1.Cipher, ciphertext: String) {
        let nonce = Crypto.randomBytes(nonceBytes)
        let sealed = try Crypto.aesGcmSeal(key: key, nonce: nonce, plaintext: Data(plaintext.utf8), aad: Data())
        return (.init(algo: "AES-256-GCM", nonce: Base64URL.encode(nonce),
                      tag: Base64URL.encode(sealed.suffix(tagBytes))),
                Base64URL.encode(sealed.prefix(sealed.count - tagBytes)))
    }

    private static func open(_ key: Data, _ envelope: EncryptedEnvelopeV1) throws -> String {
        guard let nonce = Base64URL.decode(envelope.cipher.nonce),
              let tag = Base64URL.decode(envelope.cipher.tag),
              let ciphertext = Base64URL.decode(envelope.ciphertext) else {
            throw SnapshotCryptoError.invalidEnvelope
        }
        // Re-append the tag, as the TypeScript side hands WebCrypto ct‖tag.
        guard let plaintext = try? Crypto.aesGcmOpen(
            key: key, nonce: nonce, ciphertextAndTag: ciphertext + tag, aad: Data()),
            let text = String(data: plaintext, encoding: .utf8) else {
            throw SnapshotCryptoError.decryptFailed
        }
        return text
    }
}
