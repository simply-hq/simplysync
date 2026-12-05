import Foundation
import Combine
import UIKit

/// Owns the engine's lifecycle for the demo: derive/persist an identity, build a
/// configured `SyncEngine`, and surface the owner. Mirrors how a real app wires
/// `createSync(deps)` once and keeps the engine for the app's lifetime.
@MainActor
final class AppModel: ObservableObject {
    @Published private(set) var engine: SyncEngine?
    @Published private(set) var owner: AppOwner?
    /// Set when the engine refused the saved recovery key at boot (unreadable,
    /// missing, or naming another owner than these todos). Nothing was deleted;
    /// the app shows a recovery screen instead of the list.
    @Published private(set) var refusal: EngineError?
    /// Set while boot failed because the Keychain is locked (launched between
    /// a reboot and the first unlock). Not a recovery case: the app waits and
    /// retries boot when the device is unlocked.
    @Published private(set) var waitingForUnlock = false
    @Published private(set) var needsRecoveryConfirmation = false
    @Published private(set) var isRestoringOwner = false
    @Published var errorMessage: String?
    @Published var relayURLString: String {
        didSet {
            defaults.set(relayURLString, forKey: relayURLKey)
            applyTransports()
        }
    }

    static let engineName = "simplysync"
    // The first launch works entirely on-device. Enter a relay URL in the app
    // when this owner should begin syncing with another device.
    static let defaultRelayURL = ""

    private let secureStorage = KeychainStorage()
    private let defaults = UserDefaults.standard
    private let hasIdentityKey = "simplysync.hasIdentity"
    private let recoveryConfirmedKey = "simplysync.recoveryConfirmed"
    private let relayURLKey = "simplysync.relayURL"
    private var mnemonicKey: String { "\(Self.engineName):mnemonic" }
    private var unlockObserver: AnyCancellable?

    init() {
        relayURLString = defaults.string(forKey: relayURLKey) ?? Self.defaultRelayURL
        if defaults.bool(forKey: hasIdentityKey) {
            needsRecoveryConfirmation = !defaults.bool(forKey: recoveryConfirmedKey)
            makeEngine()
        }
        unlockObserver = NotificationCenter.default
            .publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)
            .sink { [weak self] _ in Task { await self?.retryBootIfWaiting() } }
    }

    /// Called when the Keychain becomes readable and when the app becomes
    /// active: re-runs boot in place if it failed on a locked Keychain.
    func retryBootIfWaiting() async {
        guard waitingForUnlock, let engine else { return }
        try? await engine.retryBoot()
        refreshOwner()
    }

    /// Adopt a pasted recovery phrase (or legacy `sf1_` key): validate, persist it as the
    /// engine's owner secret, then boot the engine on it.
    func configure(with recoveryKey: String) {
        do {
            let identity = try IdentityDeriver.derive(from: recoveryKey)
            secureStorage.setItem(mnemonicKey, identity.recoveryKey)
            defaults.set(true, forKey: hasIdentityKey)
            defaults.set(true, forKey: recoveryConfirmedKey)
            needsRecoveryConfirmation = false
            errorMessage = nil
            makeEngine()
        } catch {
            errorMessage = "Couldn't use that recovery key or phrase."
        }
    }

    /// Mint a brand-new identity (the engine generates a fresh recovery phrase on boot).
    func generateNewIdentity() {
        secureStorage.removeItem(mnemonicKey)
        defaults.set(true, forKey: hasIdentityKey)
        defaults.set(false, forKey: recoveryConfirmedKey)
        needsRecoveryConfirmation = true
        errorMessage = nil
        makeEngine()
    }

    func confirmRecoverySaved() {
        defaults.set(true, forKey: recoveryConfirmedKey)
        needsRecoveryConfirmation = false
    }

    func beginRestore() {
        errorMessage = nil
        isRestoringOwner = true
    }

    func cancelRestore() {
        errorMessage = nil
        isRestoringOwner = false
    }

    func restoreCurrentOwner(with recoveryKey: String) async {
        guard let engine else { return }
        do {
            try await engine.restoreAppOwner(recoveryKey)
            defaults.set(true, forKey: recoveryConfirmedKey)
            needsRecoveryConfirmation = false
            errorMessage = nil
            refreshOwner()
            isRestoringOwner = false
        } catch {
            errorMessage = "Couldn't restore that recovery key or phrase."
        }
    }

    /// Recovery from a refused boot: the recovery key of these todos keeps
    /// every one of them (no relay needed). Any other key is an ordinary
    /// restore, which replaces them.
    func recover(with recoveryKey: String) async {
        guard let engine else { return }
        do {
            try await engine.restoreAppOwner(recoveryKey)
            errorMessage = nil
            refreshOwner()
        } catch {
            errorMessage = (error as? EngineError)?.description ?? "Couldn't use that recovery key or phrase."
        }
    }

    /// Recovery from a refused boot: a new recovery key that keeps this
    /// device's todos. The new key is shown next, like a first run.
    func startNewKeyKeepingTodos() async {
        guard let engine else { return }
        do {
            _ = try await engine.rekeyAppOwner()
            defaults.set(false, forKey: recoveryConfirmedKey)
            needsRecoveryConfirmation = true
            errorMessage = nil
            refreshOwner()
        } catch {
            errorMessage = (error as? EngineError)?.description ?? "Couldn't start a new recovery key."
        }
    }

    private func makeEngine() {
        let deps = SyncEngineDeps(
            makeDriver: { name in try SQLite3Driver(path: Self.dbPath(name)) },
            secureStorage: secureStorage,
            reloadApp: { [weak self] in Task { @MainActor in self?.refreshOwner() } })
        var config = SyncEngineConfig(name: Self.engineName, syncIntervalMs: 3000)
        if let transport = currentTransport() { config.transports = [transport] }
        let engine = createSync(deps)(appSchema, config)
        self.engine = engine
        Task { [weak self] in
            await engine.ready
            await MainActor.run { self?.refreshOwner() }
        }
    }

    private func refreshOwner() {
        owner = engine?.currentOwner
        refusal = engine?.getRefusal()
        if case EngineError.secureStorageUnavailable? = engine?.getBootFailure() {
            waitingForUnlock = true
        } else {
            waitingForUnlock = false
        }
    }

    private func applyTransports() {
        guard let engine else { return }
        engine.setTransports(currentTransport().map { [$0] } ?? [])
    }

    private func currentTransport() -> Transport? {
        let trimmed = relayURLString.trimmingCharacters(in: .whitespaces)
        guard let url = URL(string: trimmed), url.scheme != nil else { return nil }
        return Transport(url: trimmed)
    }

    private static func dbPath(_ name: String) -> String {
        let dir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        return dir.appendingPathComponent("\(name).sqlite").path
    }
}
