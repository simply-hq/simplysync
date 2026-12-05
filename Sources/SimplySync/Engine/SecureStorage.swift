import Foundation
import Security

/// Stores the recovery phrase in the OS secret store — the Swift port of the
/// engine's `SecureStorage` (the role `expo-secure-store` plays on RN). Kept
/// synchronous since the Keychain API is.
public protocol SecureStorage: AnyObject {
    func getItem(_ key: String) -> String?
    func setItem(_ key: String, _ value: String)
    func removeItem(_ key: String)
    /// Whether a `getItem(key)` answer can be trusted right now: `true` when
    /// the store can say what it holds under `key`, including "nothing";
    /// `false` when it cannot be read at all (a Keychain still locked before
    /// the first unlock after a reboot, an unavailable keystore). The engine
    /// asks before it treats a nil read as "no credential", because no
    /// credential means "refuse" or "first run" at boot
    /// (docs/local-first/sync.md, "Identity at boot"); an unreadable store
    /// fails boot instead, and `SyncEngine.retryBoot()` tries again. Defaults
    /// to `true`, so a store that never becomes unreadable need not implement it.
    func canReadItem(_ key: String) -> Bool
}

extension SecureStorage {
    public func canReadItem(_ key: String) -> Bool { true }
}

/// Keychain-backed secure storage (the default for the iOS/macOS app). Items are
/// `kSecClassGenericPassword`, scoped to one service.
public final class KeychainStorage: SecureStorage {
    private let service: String

    public init(service: String = "dev.simplysync.engine") { self.service = service }

    private func query(_ key: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: service,
         kSecAttrAccount as String: key]
    }

    public func getItem(_ key: String) -> String? {
        let (status, data) = copy(key)
        guard status == errSecSuccess, let data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    /// Only "found" and "not found" are answers. Anything else — above all
    /// `errSecInteractionNotAllowed` between a reboot and the first unlock,
    /// when iOS still launches apps for prewarming, background fetch, pushes
    /// and widgets — means the item cannot be read right now.
    public func canReadItem(_ key: String) -> Bool {
        let status = copy(key).status
        return status == errSecSuccess || status == errSecItemNotFound
    }

    private func copy(_ key: String) -> (status: OSStatus, data: Data?) {
        var q = query(key)
        q[kSecReturnData as String] = true
        q[kSecMatchLimit as String] = kSecMatchLimitOne
        var item: CFTypeRef?
        let status = SecItemCopyMatching(q as CFDictionary, &item)
        return (status, item as? Data)
    }

    public func setItem(_ key: String, _ value: String) {
        let data = Data(value.utf8)
        SecItemDelete(query(key) as CFDictionary)
        var q = query(key)
        q[kSecValueData as String] = data
        q[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlock
        SecItemAdd(q as CFDictionary, nil)
    }

    public func removeItem(_ key: String) {
        SecItemDelete(query(key) as CFDictionary)
    }
}

/// A process-memory secure store — used by the host tests (and any context where
/// the Keychain isn't available). Thread-safe.
public final class InMemorySecureStorage: SecureStorage {
    private var items: [String: String] = [:]
    private let lock = NSLock()

    public init(_ seed: [String: String] = [:]) { items = seed }

    public func getItem(_ key: String) -> String? { lock.withLock { items[key] } }
    public func setItem(_ key: String, _ value: String) { lock.withLock { items[key] = value } }
    public func removeItem(_ key: String) { lock.withLock { items[key] = nil } }
}
