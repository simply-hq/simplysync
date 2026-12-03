package com.simplysync.kotlin

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock as withMutex
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json

internal const val MNEMONIC_PROFILE_META = "identity:mnemonicProfile"

// Pages one pass pulls from one relay before yielding (TS
// `MAX_PULL_PAGES_PER_PASS`). Bounds a pass against a relay whose opaque cursor
// never stops changing; an honest backlog resumes on the next pass.
private const val MAX_PULL_PAGES_PER_PASS = 1_000

/**
 * The local-first sync engine — the Kotlin port of `@simplysync/engine`. It owns
 * the local SQLite database, the HLC clock, the outbox, the reactive query cache,
 * and the sync loop, so app code calls `insert`/`update`/`upsert` and observes
 * reactive queries rather than touching the protocol directly.
 *
 * Single-threaded by design (like the TS engine): one reentrant lock serializes
 * all state + DB access, and network I/O happens between critical sections, never
 * while the lock is held. Reactive results are exposed as [StateFlow] (the
 * `useQuery` analog) — collect them from Compose.
 */
class SyncEngine(
    private val schema: Schema,
    private val config: SyncEngineConfig,
    private val deps: SyncEngineDeps,
) {
    private val store = Store(schema, config)
    private val cache = QueryCache(store, schema)
    private val lock = ReentrantLock()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private var identity: Identity? = null
    // The mnemonic profile [identity] was derived with (SIMPLYSYNC_V1 for an
    // `sf1_` key). Re-key derives a new phrase with it; see rekeyAppOwner.
    private var identityProfile = MnemonicIdentityProfile.SIMPLYSYNC_V1
    private var clock: HlcClock? = null
    private var deviceId = "local"
    private var appOwnerValue: AppOwner? = null
    private var transports: List<Transport> = config.transports
    private var schemaReady = false

    private val mutableSyncState = MutableStateFlow<SyncState>(SyncState.Initial)
    /** Live sync status — collect from Compose. */
    val syncState: StateFlow<SyncState> get() = mutableSyncState.asStateFlow()
    private val mutableError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> get() = mutableError.asStateFlow()
    private val mutableRefusal = MutableStateFlow<SyncInitException?>(null)
    /**
     * Why boot refused the recovery credential, or null — the `getError()`
     * InitError analog (docs/local-first/sync.md, "Identity at boot"). While
     * set, local reads work, writes and sync refuse, and the recovery calls
     * ([restoreAppOwner], [rekeyAppOwner], [resetAppOwner] with `force`,
     * [importDatabase]) clear it.
     */
    val refusal: StateFlow<SyncInitException?> get() = mutableRefusal.asStateFlow()

    private var syncJob: Job? = null
    private var syncRequested = false
    private var pollJob: Job? = null
    private val defaultPollMs = if (config.syncIntervalMs > 0) config.syncIntervalMs else 60_000L
    private val backoffPollMs = 5 * 60_000L
    private var pollIntervalMs = defaultPollMs
    private val seenCap = 50_000
    private val deferredReplayLimit = 256
    private val deferredScanActiveKey = "deferred:opaque:activeSchema"
    private val deferredScanCompleteKey = "deferred:opaque:completeSchema"
    private val deferredScanCursorKey = "deferred:opaque:cursor"

    /** One relay's last-contact outcome, kept in [relayHealth]. */
    private data class RelayHealth(val lastSyncedAt: String? = null, val lastFailure: RelayFailure? = null)

    // Per-relay outcome of the last contact, keyed by base URL (parity with the TS
    // engine). SyncState collapses multi-relay results ("synced" as long as ANY
    // relay works — the data is safe somewhere); this map keeps the per-relay
    // truth so getRelayStatuses can show which relay is failing behind a green
    // state. Guarded by `lock`.
    private val relayHealth = HashMap<String, RelayHealth>()

    // Relays that lost their data and are being re-seeded from this device. Kept
    // out of relayHealth because that entry is replaced wholesale on every
    // contact, while a re-seed deliberately spans passes: the wipe is detected
    // during pull, the rebuilt outbox drains on the following pass. Guarded by
    // `lock`.
    private val reseedingRelays = HashSet<String>()

    private val mnemonicKey = "${config.name}:mnemonic"
    private val mnemonicProfileKey = "${config.name}:mnemonicIdentityProfile"
    // The credential of an owner this device re-keyed away from, kept only
    // until every configured relay has closed it (rekeyAppOwner).
    private val retiringKey = "${config.name}:retiringOwner"
    private val liveFlows = HashMap<String, MutableStateFlow<List<Any?>>>()

    // Created unstarted and started from the `init` block at the very end of
    // this class. Launching it here ran boot() on another thread while the
    // constructor was still initialising the properties declared below, so
    // boot could read a `by lazy` field that was still null, fail, and leave
    // the engine in its initial state for good.
    private val bootJob: Job = scope.launch(start = CoroutineStart.LAZY) { boot() }
    // Serializes boot with retryBoot, so two retries never run the identity
    // decision side by side.
    private val bootMutex = Mutex()

    internal enum class Mode { INSERT, UPDATE, UPSERT, DELETE, RESTORE }

    /**
     * Resolves once the DB is open and the owner is loaded — the `engine.ready`
     * analog. Throws [SyncInitException] while boot's refusal of the recovery
     * credential stands ([refusal]); returns normally once a recovery call has
     * adopted an owner. Any other boot failure is reported on [lastError] only.
     */
    suspend fun ready() {
        bootJob.join()
        mutableRefusal.value?.let { throw it }
    }

    /**
     * Run boot again after it failed without refusing — the secure store threw
     * (an Android Keystore before the first unlock, in Direct Boot), or the
     * database could not open. Such a boot wrote nothing, published no
     * [refusal] and has no owner: [ready] returned, [appOwner] is null and
     * [lastError] says why. Call this once the store is usable (for example
     * on `ACTION_USER_UNLOCKED`). Returns true when the engine now has an
     * owner; throws [SyncInitException] if the identity decision refuses; a
     * no-op returning the current state when boot already finished, refused,
     * or the engine is closed.
     */
    suspend fun retryBoot(): Boolean {
        bootJob.join()
        if (scope.coroutineContext[Job]?.isActive == true) boot()
        mutableRefusal.value?.let { throw it }
        return lock.withLock { schemaReady && identity != null }
    }

    // ----- Boot -------------------------------------------------------------

    private suspend fun boot() = bootMutex.withMutex {
        // Boot ran to the end (adopted or refused): nothing to retry.
        if (lock.withLock { schemaReady }) return@withMutex
        mutableError.value = null
        try {
            val driver = lock.withLock { store.driver } ?: deps.makeDriver(config.name)
            val refused = lock.withLock {
                store.driver = driver
                store.ensureSchema()
                val refused = try {
                    resolveIdentity()
                    null
                } catch (e: SyncInitException) {
                    e
                }
                // A fresh device id every boot, never persisted: a persisted id
                // is cloned by device backups, and two clones stamping the same
                // millis+counter mint one event id that relays dedupe, dropping
                // an edit. The legacy `<name>:deviceId` item stays put for
                // downgrades. A refused engine gets its clock too, so a recovery
                // call can write without booting again.
                val device = Base64Url.encode(Crypto.randomBytes(8))
                deviceId = device
                clock = HlcClock(device).also {
                    it.seed(
                        store.getMeta("hlc:time")?.toLongOrNull() ?: 0,
                        store.getMeta("hlc:counter")?.toIntOrNull() ?: 0,
                    )
                }
                cache.schemaReady = true
                schemaReady = true
                refused?.also {
                    mutableRefusal.value = it
                    cache.refreshAll()
                }
            }
            if (refused != null) {
                // Local rows stay readable for a recovery screen; nothing is
                // replayed, written or synced until a recovery call.
                setError(refused.message.orEmpty())
                return@withMutex
            }
            replayDeferredAtBoot()
            lock.withLock { cache.refreshAll() }
            startBackground()
        } catch (e: Exception) {
            setError(describe(e))
        }
    }

    // Background work a booted engine runs: the first sync, polling, and a
    // re-key's close that a crash or an unreachable relay left pending. A
    // refused boot skips it until a recovery call adopts an owner.
    private fun startBackground() {
        if (lock.withLock { transports }.isEmpty()) return
        scope.launch { sync() }
        startPolling()
        scope.launch { runCatching { closePreviousAppOwner() } }
    }

    // A recovery call adopted an owner on a refused engine: finish the boot it
    // skipped, in place.
    private suspend fun leaveRefusal() {
        val refused = mutableRefusal.value ?: return
        if (!mutableRefusal.compareAndSet(refused, null)) return
        mutableError.value = null
        replayDeferredAtBoot()
        lock.withLock { cache.refreshAll() }
        startBackground()
    }

    // Messages name the condition and the way out; never the credential.
    private fun refuse(kind: InitErrorKind): Nothing = throw SyncInitException(
        kind,
        when (kind) {
            InitErrorKind.INVALID_STORED_CREDENTIAL ->
                "The saved recovery key can't be read. Nothing was changed. Enter the recovery key or phrase, or start a new one that keeps this device's data."
            InitErrorKind.MISSING_STORED_CREDENTIAL ->
                "This device's data belongs to an owner whose recovery key is missing from secure storage. Nothing was changed. Enter the recovery key or phrase, or start a new one that keeps this device's data."
            InitErrorKind.CREDENTIAL_OWNER_MISMATCH ->
                "The recovery key belongs to a different owner than this device's data. Nothing was changed. Enter the recovery key or phrase for this data, or start a new one that keeps it."
            InitErrorKind.INVALID_EXTERNAL_CREDENTIAL ->
                "The externalAppOwner credential is not a valid recovery key or phrase. Nothing was changed."
        },
    )

    private fun externalCredential(): String? =
        config.externalAppOwner?.let { it.recoveryKey.ifEmpty { it.mnemonic.orEmpty() } }

    /**
     * The boot decision table (docs/local-first/sync.md, "Identity at boot").
     * Runs under [lock] with the schema in place; every refusal throws before
     * anything is written, to secure storage or the database.
     *
     * A phrase can name two owners, one per [MnemonicIdentityProfile]. The
     * owner keys decide between them: whichever derivation names `owner:id`
     * (or the owner a switch was moving to) is the one adopted, and the
     * profile marker is repaired to match, so a lost or stale marker never
     * reads as a mismatch. The configured or recorded profile only decides
     * for a database without those keys (row 12), through the ladder in
     * [resolveMnemonicProfile].
     */
    private fun resolveIdentity() {
        val owner = store.getMeta(Store.OWNER_KEY)
        val external = externalCredential()
        if (external != null) {
            val candidates = derivations(external) ?: refuse(InitErrorKind.INVALID_EXTERNAL_CREDENTIAL)
            val chosen = if (owner == null) {
                candidates.first()
            } else {
                candidates.firstOrNull { it.second.ownerId == owner }
                    ?: refuse(InitErrorKind.CREDENTIAL_OWNER_MISMATCH)
            }
            store.setOwnerMarker(chosen.second.ownerId)
            adopt(chosen.first, chosen.second)
            return
        }
        val stored = deps.secureStorage.getItem(mnemonicKey)
        if (stored.isNullOrEmpty()) {
            if (owner != null || store.holdsOwnerData()) refuse(InitErrorKind.MISSING_STORED_CREDENTIAL)
            // First run. A new owner gets the human format (parity with the TS
            // engine) on the SimplySync profile; there is no prior derivation
            // to infer. Credential before marker: a stop between them boots
            // this credential over an empty, unmarked database, which adopts it.
            val fresh = Bip39.generate()
            deps.secureStorage.setItem(mnemonicKey, fresh)
            val minted = IdentityDeriver.derive(fresh, MnemonicIdentityProfile.SIMPLYSYNC_V1)
            store.setOwnerMarker(minted.ownerId)
            adopt(MnemonicIdentityProfile.SIMPLYSYNC_V1, minted)
            return
        }
        val candidates = derivations(stored) ?: refuse(InitErrorKind.INVALID_STORED_CREDENTIAL)
        fun naming(ownerId: String?) = ownerId?.let { id -> candidates.firstOrNull { it.second.ownerId == id } }
        val chosen = naming(owner)
            // Restore, reset or import stopped after saving the credential and
            // before replacing the rows. The user confirmed that replacement;
            // finish it rather than run the new owner over the old owner's rows
            // and delivery state. An interrupted import is re-run by the user.
            ?: naming(store.getMeta(Store.OWNER_REPLACING_KEY))?.also {
                store.replaceWithEmpty(it.second.ownerId, it.first.storageValue)
            }
            // A re-key stopped after saving the credential. Its reset already
            // ran; repeat it to drop anything a pass wrote around the crash.
            ?: naming(store.getMeta(Store.OWNER_REKEYING_KEY))?.also { store.resetOwnerSyncState() }
            ?: if (owner != null) refuse(InitErrorKind.CREDENTIAL_OWNER_MISMATCH) else candidates.first()
        store.setOwnerMarker(chosen.second.ownerId)
        adopt(chosen.first, chosen.second)
        // Persist the normalized spelling (trimmed key or normalized phrase) so
        // every later boot sees one canonical value. Only after the marker.
        if (stored != chosen.second.recoveryKey) deps.secureStorage.setItem(mnemonicKey, chosen.second.recoveryKey)
    }

    /**
     * Every owner [secret] can name, the preferred derivation first, or null
     * when it does not parse. An `sf1_` key names one owner; a phrase names
     * one per profile, preferring what [resolveMnemonicProfile] picks (the
     * configured [SyncEngineConfig.mnemonicIdentityProfile] first). Caller
     * holds [lock].
     */
    private fun derivations(secret: String): List<Pair<MnemonicIdentityProfile, Identity>>? {
        val parsed = runCatching { IdentityDeriver.derive(secret) }.getOrNull() ?: return null
        if (parsed.source == Identity.Source.RECOVERY_KEY) return listOf(MnemonicIdentityProfile.SIMPLYSYNC_V1 to parsed)
        val preferred = resolveMnemonicProfile(secret)
        return MnemonicIdentityProfile.entries.sortedBy { it != preferred }
            .map { it to IdentityDeriver.derive(secret, it) }
    }

    /** Make [derived] the current owner and record its profile. Caller holds [lock]. */
    private fun adopt(profile: MnemonicIdentityProfile, derived: Identity) {
        persistMnemonicProfile(profile)
        identity = derived
        identityProfile = profile
        appOwnerValue = AppOwner(derived.ownerId, derived.recoveryKey, derived.relayAuth, derived.mnemonic)
    }

    /**
     * Pick the identity profile without reinterpreting an existing database.
     * Strong evidence wins first; the "rows imply legacy" fallback only applies
     * to an unmarked mnemonic database created by the pre-profile Android port.
     */
    private fun resolveMnemonicProfile(secret: String): MnemonicIdentityProfile {
        if (secret.trim().startsWith(IdentityDeriver.RECOVERY_KEY_PREFIX)) {
            return MnemonicIdentityProfile.SIMPLYSYNC_V1
        }
        config.mnemonicIdentityProfile?.let { return it }

        val simplySync = IdentityDeriver.derive(secret, MnemonicIdentityProfile.SIMPLYSYNC_V1)
        val legacy = IdentityDeriver.derive(secret, MnemonicIdentityProfile.EVOLU_LEGACY_V1)
        config.externalAppOwner?.id?.takeIf { it.isNotEmpty() }?.let { ownerId ->
            if (ownerId == legacy.ownerId) return MnemonicIdentityProfile.EVOLU_LEGACY_V1
            if (ownerId == simplySync.ownerId) return MnemonicIdentityProfile.SIMPLYSYNC_V1
        }

        MnemonicIdentityProfile.fromStorage(
            deps.secureStorage.getItem(mnemonicProfileKey),
        )?.let { return it }
        MnemonicIdentityProfile.fromStorage(
            store.getMeta(MNEMONIC_PROFILE_META),
        )?.let { return it }

        // An outbox envelope survives app restarts and carries only routing
        // metadata; its ownerId is enough to identify the prior derivation
        // without decrypting or rewriting any event.
        val envelopeOwner = store.driver?.select(
            "select envelope_json from \"${Store.OUTBOX}\" order by event_id asc limit 1",
        )?.firstOrNull()?.get("envelope_json")
            ?.let { it as? SqliteValue.Text }
            ?.value
            ?.let { encoded ->
                runCatching {
                    json.decodeFromString(SyncEnvelope.serializer(), encoded).ownerId
                }.getOrNull()
            }
        if (envelopeOwner == legacy.ownerId) return MnemonicIdentityProfile.EVOLU_LEGACY_V1
        if (envelopeOwner == simplySync.ownerId) return MnemonicIdentityProfile.SIMPLYSYNC_V1

        val hasRows = schema.tableNames.any { table ->
            store.driver?.select("select 1 from \"$table\" limit 1")?.isNotEmpty() == true
        }
        return if (hasRows) {
            MnemonicIdentityProfile.EVOLU_LEGACY_V1
        } else {
            MnemonicIdentityProfile.SIMPLYSYNC_V1
        }
    }

    private fun persistMnemonicProfile(profile: MnemonicIdentityProfile) {
        deps.secureStorage.setItem(mnemonicProfileKey, profile.storageValue)
        store.setMeta(MNEMONIC_PROFILE_META, profile.storageValue)
    }

    /**
     * The profile the database's own owner was derived with, as recorded:
     * what a re-key from a refused boot derives its new phrase with, so a
     * device re-keying to the same phrase as a healthy one lands on the same
     * owner. Caller holds [lock].
     */
    private fun recordedProfile(): MnemonicIdentityProfile =
        config.mnemonicIdentityProfile
            ?: MnemonicIdentityProfile.fromStorage(store.getMeta(MNEMONIC_PROFILE_META))
            ?: MnemonicIdentityProfile.fromStorage(deps.secureStorage.getItem(mnemonicProfileKey))
            ?: MnemonicIdentityProfile.SIMPLYSYNC_V1

    // ----- Owner ------------------------------------------------------------

    /** The current owner once boot has resolved; null while boot is refused ([refusal]). */
    suspend fun appOwner(): AppOwner? {
        bootJob.join()
        return lock.withLock { appOwnerValue }
    }

    /** The owner if already loaded (null before boot resolves). */
    val currentOwner: AppOwner? get() = lock.withLock { appOwnerValue }

    /**
     * Restore an owner from its recovery key or phrase. By default refuses to wipe
     * local data unless the relay confirms the owner has data; pass `force = true`
     * to switch to a new/empty owner intentionally.
     *
     * While boot is refused ([refusal]), the credential of the owner the
     * database belongs to (`owner:id`, under either mnemonic profile) is
     * adopted keeping every row, with no relay check; any other credential is
     * restored as above. Throws under `externalAppOwner` while refused.
     */
    suspend fun restoreAppOwner(recoveryKey: String, force: Boolean = false) {
        restoreAppOwnerInternal(recoveryKey, force, requestedProfile = null)
    }

    /**
     * Explicit-profile restore for a known legacy Android recovery phrase. The
     * existing `(String, Boolean)` overload remains unchanged for source/binary
     * compatibility and auto-detects the profile from relay data.
     */
    suspend fun restoreAppOwner(
        recoveryKey: String,
        mnemonicProfile: MnemonicIdentityProfile,
        force: Boolean = false,
    ) {
        restoreAppOwnerInternal(recoveryKey, force, requestedProfile = mnemonicProfile)
    }

    private suspend fun restoreAppOwnerInternal(
        recoveryKey: String,
        force: Boolean,
        requestedProfile: MnemonicIdentityProfile?,
    ) {
        bootJob.join()
        if (mutableRefusal.value != null) {
            assertRecoverableHere()
            // Boot refused, and this is the credential of the owner whose rows
            // the database holds: nothing to wipe or verify. Its outbox,
            // cursors and delivery state are that owner's, so sync resumes.
            val own = lock.withLock {
                val owner = store.getMeta(Store.OWNER_KEY) ?: return@withLock false
                val match = derivations(recoveryKey)?.firstOrNull { it.second.ownerId == owner }
                    ?: return@withLock false
                deps.secureStorage.setItem(mnemonicKey, match.second.recoveryKey)
                store.setOwnerMarker(owner)
                adopt(match.first, match.second)
                true
            }
            if (own) {
                leaveRefusal()
                deps.reloadApp?.invoke()
                return
            }
        }
        val trimmed = recoveryKey.trim()
        val isMnemonic =
            !trimmed.startsWith(IdentityDeriver.RECOVERY_KEY_PREFIX) && Bip39.isValid(trimmed)
        val profiles = if (isMnemonic) {
            listOfNotNull(requestedProfile ?: config.mnemonicIdentityProfile)
                .ifEmpty {
                    listOf(
                        MnemonicIdentityProfile.SIMPLYSYNC_V1,
                        MnemonicIdentityProfile.EVOLU_LEGACY_V1,
                    )
                }
        } else {
            listOf(MnemonicIdentityProfile.SIMPLYSYNC_V1)
        }
        val candidates = profiles.map { profile ->
            profile to IdentityDeriver.derive(trimmed, profile)
        }
        var selected = candidates.first()
        if (!force) {
            val bases = lock.withLock { transports.map { normalizeBase(it.url) } }
            var found: Pair<MnemonicIdentityProfile, Identity>? = null
            var retired = false
            for (candidate in candidates) {
                for (base in bases) {
                    val identity = candidate.second
                    val result = runCatching {
                        RelayTransportFactory.create(
                            base,
                            identity.ownerId,
                            identity.relayAuth,
                        ).pull("")
                    }
                    // 410: the owner was closed on purpose (POST /v1/owner/close),
                    // most likely because this credential leaked. Never adopt it.
                    if ((result.exceptionOrNull() as? RelayClient.RelayException)?.status == 410) retired = true
                    if (result.getOrNull()?.events?.isNotEmpty() == true) {
                        found = candidate
                        break
                    }
                }
                if (found != null) break
            }
            if (found == null && retired) {
                throw EngineException(
                    "This recovery key or phrase was retired and its data deleted from the sync service. " +
                        "Nothing was changed.",
                    status = 410,
                )
            }
            if (found == null) {
                throw EngineException(
                    "No backup found for this recovery phrase (the relay is empty or unreachable). " +
                        "Nothing was changed. Use force to switch to a new owner.",
                )
            }
            selected = found
        }
        switchOwner(selected.second.recoveryKey, selected.second, selected.first)
        if (lock.withLock { transports }.isNotEmpty()) scope.launch { sync() }
        deps.reloadApp?.invoke()
    }

    /**
     * Mint a brand-new owner and wipe local data — the `resetAppOwner` analog.
     *
     * Strictly more destructive than [restoreAppOwner]: it wipes local data AND
     * adopts an owner nothing has ever synced, so there is no relay to pull the
     * data back from. It therefore refuses unless a relay is confirmed to hold a
     * copy, throwing [IllegalStateException] with the condition that failed so
     * the app can offer the right next step (wait for sync, or export a backup).
     * Pass [force] once the user has confirmed. While boot is refused it needs
     * [force] (no relay can be asked about data without an identity), and
     * throws under `externalAppOwner`.
     */
    suspend fun resetAppOwner(force: Boolean = false) {
        bootJob.join()
        val refused = mutableRefusal.value != null
        if (refused) assertRecoverableHere()
        if (!force) {
            // No identity, so no relay can be asked whether it holds this data.
            check(!refused) {
                "This device's data can't be confirmed as backed up while boot refuses its recovery key. " +
                    "Back up your data first. Nothing was changed."
            }
            val pending = lock.withLock { pendingOutboxCount() }
            check(pending == 0) {
                "$pending change(s) haven't reached a sync relay yet. Back up your " +
                    "data first, or wait for sync to finish. Nothing was changed."
            }
            check(lock.withLock { transports }.isNotEmpty()) {
                "No sync relay is configured, so this data exists only on this " +
                    "device. Back up your data first. Nothing was changed."
            }
            val statuses = getRelayStatuses()
            check(statuses.any { it.reachable }) {
                "The sync service could not be reached, so this data can't be " +
                    "confirmed as backed up. Back up your data first. Nothing was changed."
            }
            // `events > 0`, not merely `reachable`: a relay that answers but holds
            // nothing for this owner is no safer than an unreachable one.
            check(statuses.any { (it.events ?: 0L) > 0L }) {
                "No sync relay holds a copy of this data yet. Back up your data " +
                    "first. Nothing was changed."
            }
        }
        val key = Bip39.generate()
        switchOwner(
            key,
            IdentityDeriver.derive(key, MnemonicIdentityProfile.SIMPLYSYNC_V1),
            MnemonicIdentityProfile.SIMPLYSYNC_V1,
        )
        deps.reloadApp?.invoke()
    }

    /**
     * Move this device's data to a NEW owner — the response to a leaked recovery
     * phrase, and the `rekeyAppOwner` analog. Unlike reset/restore, every local
     * row and tombstone is kept: the engine adopts the new credential, forgets
     * the old owner's delivery state, and re-seeds every configured relay with
     * the current rows under the new owner. Unsent edits are rows, so they
     * travel too. Nothing reloads; [appOwner] returns the new owner afterwards.
     *
     * [recoveryKey] supplies the new credential; by default a fresh 12-word
     * phrase is minted. A phrase is derived with the profile the current owner
     * uses (or the configured [SyncEngineConfig.mnemonicIdentityProfile]), so an
     * owner on the legacy Evolu profile moves to a new legacy-profile phrase.
     * The returned `owner.recoveryKey` is the only credential from now on —
     * show it to the user.
     *
     * With [closeOldOwner] the old owner is then closed (`POST /v1/owner/close`)
     * on each relay that has accepted the new owner's copy, and `closed`
     * reports each relay. A relay that is unreachable or has not caught up is
     * reported PENDING (FAILED if the close request itself failed) and the old
     * credential stays in secure storage until [closePreviousAppOwner] — also
     * run at boot — closes it everywhere. Devices still on the old credential
     * get `410` after the close; restore the new credential there.
     *
     * Refuses with [EngineException], changing nothing, when `externalAppOwner`
     * supplies the identity, when the new credential is the current one, when
     * an earlier re-key's close is still pending, or when a legacy-profile
     * phrase would move to an `sf1_` key while closing the old owner (the old
     * phrase could then no longer be derived to close it).
     *
     * While boot is refused ([refusal]) this is "start a new owner and keep this
     * device's data": the rows move to the new owner as above, but the old
     * credential is gone, so nothing is closed (`closed` is empty) whatever
     * [closeOldOwner] says, and `previousOwnerId` is the database's `owner:id`
     * (null on a database from before owner markers). A phrase is derived with
     * the profile recorded for the database. The credential of the owner the
     * data belongs to is refused (restore it instead). Under `externalAppOwner`,
     * and only after a [InitErrorKind.CREDENTIAL_OWNER_MISMATCH] refusal, it
     * moves the rows to the owner the app supplies.
     */
    suspend fun rekeyAppOwner(recoveryKey: String? = null, closeOldOwner: Boolean = true): RekeyResult {
        bootJob.join()
        val (previous, previousProfile) = lock.withLock { identity to identityProfile }
        val refused = mutableRefusal.value
        if (previous == null && refused == null) {
            throw EngineException("The recovery key isn't ready yet. Try again in a moment.")
        }
        if (config.externalAppOwner != null) {
            // The next boot reads the app's credential, not the one stored here.
            // The one re-key that works is moving refused rows to that owner.
            if (refused?.kind != InitErrorKind.CREDENTIAL_OWNER_MISMATCH) {
                throw EngineException(
                    "This app supplies its own owner (externalAppOwner); re-key it there. Nothing was changed.",
                )
            }
            return moveToExternalOwner(recoveryKey)
        }
        val previousOwnerId = previous?.ownerId ?: lock.withLock { store.getMeta(Store.OWNER_KEY) }
        // Keeping the profile is what keeps the stored profile marker valid for
        // both credentials while they are swapped: a crash between the writes
        // can never boot either phrase under the wrong derivation.
        val profile = config.mnemonicIdentityProfile ?: if (previous != null) previousProfile else lock.withLock { recordedProfile() }
        val next = try {
            IdentityDeriver.derive(recoveryKey ?: Bip39.generate(), profile)
        } catch (e: Exception) {
            throw EngineException("Invalid recovery key or phrase.")
        }
        val namesPrevious = next.ownerId == previousOwnerId || (
            refused != null && recoveryKey != null &&
                lock.withLock { derivations(recoveryKey) }.orEmpty().any { it.second.ownerId == previousOwnerId }
            )
        if (namesPrevious) {
            throw EngineException(
                if (refused != null) {
                    "That recovery key or phrase belongs to this data; restore it with restoreAppOwner() instead. Nothing was changed."
                } else {
                    "That is the current recovery key or phrase. Nothing was changed."
                },
            )
        }
        val nextProfile =
            if (next.source == Identity.Source.RECOVERY_KEY) MnemonicIdentityProfile.SIMPLYSYNC_V1 else profile
        // Refused: there is no old credential to retire or close with.
        val close = previous != null && closeOldOwner
        if (close && config.mnemonicIdentityProfile == null && profile != nextProfile) {
            throw EngineException(
                "A legacy recovery phrase can only be re-keyed to a new phrase, not an sf1_ key. Nothing was changed.",
            )
        }
        // Secure storage and SQLite cannot share a transaction, so the order
        // below is what makes every crash point recover (docs/local-first/
        // sync.md, "Owner switches and their crash windows"):
        //   1. retiring credential stored -> boot as the old owner; it names the
        //      current owner, so closePreviousAppOwner drops it.
        //   2. `owner:rekeying` + delivery state reset -> boot as the old owner
        //      (the stale key is dropped) with every relay re-seeded under it
        //      (deduped). The re-key did not happen.
        //   3. new credential stored -> boot finds `owner:rekeying` naming it
        //      and adopts it over the kept rows, repeating the reset; the
        //      backfill re-seeds the new owner, then the close runs.
        // All of it runs under the engine lock, which every seal, push record
        // and pull apply also takes, so no pass interleaves with the swap; a
        // request already in flight drops its result once the owner moved.
        val owner = lock.withLock {
            if (identity !== previous) throw EngineException("The owner changed during the re-key. Nothing was changed.")
            if (close) {
                // One slot: overwriting it would leave the earlier leaked owner open.
                val pending = retiringIdentity()
                if (pending != null && pending.ownerId != previous!!.ownerId) {
                    throw EngineException(
                        "An earlier re-key is still closing the previous owner. " +
                            "Run closePreviousAppOwner() first. Nothing was changed.",
                    )
                }
                deps.secureStorage.setItem(retiringKey, previous!!.recoveryKey)
            }
            try {
                store.markOwnerSwitch(Store.OWNER_REKEYING_KEY, next.ownerId)
                store.resetOwnerSyncState()
                deps.secureStorage.setItem(mnemonicKey, next.recoveryKey)
            } catch (e: Exception) {
                // The reset alone is a harmless re-seed of the old owner, but
                // only if nothing from before it is recorded on top. A pass in
                // flight still holds `previous` and records by instance; a fresh
                // one makes its late push mark or pull page drop, as after an
                // import. Otherwise its mark would vouch for edits the reset
                // just took out of the outbox and the backfill would skip them.
                identity = previous?.copy()
                store.clearOwnerSwitch()
                if (close) runCatching { deps.secureStorage.removeItem(retiringKey) }
                throw e
            }
            // One reset: under the lock nothing wrote since it, so the second
            // reset TypeScript runs here would find nothing to drop.
            store.setOwnerMarker(next.ownerId)
            adopt(nextProfile, next)
            appOwnerValue!!
        }
        leaveRefusal()
        val closed = if (close) {
            closePreviousAppOwner()
        } else {
            if (lock.withLock { transports }.isNotEmpty()) scope.launch { sync() }
            emptyList()
        }
        return RekeyResult(owner, previousOwnerId, closed)
    }

    // Under externalAppOwner, after a mismatch: keep the rows and move them to
    // the owner the app supplies. No credential write, so no crash window: a
    // stop before the marker boots refused again and the call is repeatable.
    private suspend fun moveToExternalOwner(recoveryKey: String?): RekeyResult {
        val (owner, previousOwnerId) = lock.withLock {
            val previousOwnerId = store.getMeta(Store.OWNER_KEY)
            val supplied = derivations(externalCredential().orEmpty())?.first()
                ?: throw EngineException("The externalAppOwner credential is not a valid recovery key or phrase. Nothing was changed.")
            if (recoveryKey != null) {
                val requested = derivations(recoveryKey) ?: throw EngineException("Invalid recovery key or phrase.")
                if (requested.none { it.second.ownerId == supplied.second.ownerId }) {
                    throw EngineException(
                        "Under externalAppOwner the data can only move to the owner the app supplies. Nothing was changed.",
                    )
                }
            }
            store.resetOwnerSyncState()
            store.setOwnerMarker(supplied.second.ownerId)
            adopt(supplied.first, supplied.second)
            appOwnerValue!! to previousOwnerId
        }
        leaveRefusal()
        return RekeyResult(owner, previousOwnerId, emptyList())
    }

    /**
     * Finish closing the owner an earlier [rekeyAppOwner] moved away from: sync,
     * then close it on every configured relay that holds the new owner's copy.
     * Returns an empty list when no close is pending. The old credential is
     * forgotten once every configured relay reports CLOSED or NOT_FOUND.
     */
    suspend fun closePreviousAppOwner(): List<OwnerCloseResult> {
        bootJob.join()
        val (current, retiring) = lock.withLock {
            val current = identity ?: return emptyList()
            val retiring = retiringIdentity() ?: return emptyList()
            // A re-key that stopped before its new credential was persisted
            // leaves the retiring credential naming the owner this device still
            // uses (as does restoring the old phrase later). Closing that would
            // retire live data.
            if (retiring.ownerId == current.ownerId) {
                deps.secureStorage.removeItem(retiringKey)
                return emptyList()
            }
            current to retiring
        }
        // Land the re-seed first; the per-relay check below is what gates the close.
        sync()
        val bases = lock.withLock {
            if (identity !== current) return emptyList()
            transports.map { normalizeBase(it.url) }
        }
        val results = bases.map { base -> closeRetiringOwner(base, retiring) }
        // With no relay configured nothing could be closed yet; keep the
        // credential for when one is.
        if (results.isNotEmpty() && results.all {
                it.outcome == OwnerCloseResult.Outcome.CLOSED || it.outcome == OwnerCloseResult.Outcome.NOT_FOUND
            }
        ) {
            lock.withLock {
                if (retiringIdentity()?.ownerId == retiring.ownerId) deps.secureStorage.removeItem(retiringKey)
            }
        }
        return results
    }

    private suspend fun closeRetiringOwner(base: String, retiring: Identity): OwnerCloseResult {
        if (!lock.withLock { store.relayCaughtUp(base) }) {
            return OwnerCloseResult(base, OwnerCloseResult.Outcome.PENDING)
        }
        return try {
            RelayTransportFactory.create(base, retiring.ownerId, retiring.relayAuth).closeOwner()
            OwnerCloseResult(base, OwnerCloseResult.Outcome.CLOSED)
        } catch (e: RelayClient.RelayException) {
            when (e.status) {
                // Already closed — by an earlier attempt, or by whoever else
                // holds the leaked token. Either way the old data is gone here.
                410 -> OwnerCloseResult(base, OwnerCloseResult.Outcome.CLOSED)
                404 -> OwnerCloseResult(base, OwnerCloseResult.Outcome.NOT_FOUND)
                else -> OwnerCloseResult(base, OwnerCloseResult.Outcome.FAILED, "close failed: ${e.status}")
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            OwnerCloseResult(base, OwnerCloseResult.Outcome.FAILED, describe(e))
        }
    }

    /** The stored credential of the owner being retired, if any. Caller holds [lock]. */
    private fun retiringIdentity(): Identity? {
        val secret = deps.secureStorage.getItem(retiringKey) ?: return null
        return runCatching {
            IdentityDeriver.derive(secret, config.mnemonicIdentityProfile ?: identityProfile)
        }.getOrNull()
    }

    /** Outbox events that have not reached any relay yet. Caller holds [lock]. */
    private fun pendingOutboxCount(): Int {
        val rows = store.driver?.select(
            "select count(*) as c from \"${Store.OUTBOX}\" where pushed_at is null",
        ) ?: return 0
        return ((rows.firstOrNull()?.get("c") as? SqliteValue.Integer)?.value ?: 0L).toInt()
    }

    /**
     * A relay whose event log is behind our pull cursor has lost data (wiped
     * volume, fresh deploy, restored from an older backup). Its `seq` counter
     * restarted, so `where seq > cursor` would match nothing and this device
     * would report "synced" forever while diverging from every peer. Forget the
     * relay and rebuild the outbox now, and flag it so a UI can say
     * "re-uploading" instead of lying.
     */
    private fun handleWipedRelay(base: String, owner: Identity) {
        val fresh = lock.withLock {
            // Learned under an owner this device has since left (re-key): the
            // current owner's state for this relay is not what was lost.
            if (identity?.ownerId != owner.ownerId) return@withLock false
            if (!reseedingRelays.add(base)) return@withLock false
            store.setMeta("cursor:$base", "")
            store.deleteMeta("push:$base")
            store.deleteMeta("backfill:$base")
            store.deleteMeta("epoch:$base")
            true
        }
        if (fresh) backfillOutboxForNewRelay(base)
    }

    // Switch to a different owner (restore, or reset to a fresh one): persist
    // the credential, wipe local data, adopt the new identity. The `replacing`
    // key lets a boot after a stop between the credential write and the wipe
    // finish the wipe. Under externalAppOwner the next boot reads the app's
    // credential, not this one, so the emptied database is left unmarked for
    // that boot to claim.
    private suspend fun switchOwner(
        recoveryKey: String,
        identity: Identity,
        profile: MnemonicIdentityProfile,
    ) {
        lock.withLock {
            val external = config.externalAppOwner != null
            if (!external) store.markOwnerSwitch(Store.OWNER_REPLACING_KEY, identity.ownerId)
            try {
                deps.secureStorage.setItem(mnemonicKey, recoveryKey)
            } catch (e: Exception) {
                store.clearOwnerSwitch()
                throw e
            }
            store.replaceWithEmpty(if (external) null else identity.ownerId, profile.storageValue)
            adopt(profile, identity)
            clock?.seed(0, 0)
            cache.refreshAll()
        }
        leaveRefusal()
    }

    // Under externalAppOwner the next boot reads the app's credential, so no
    // credential this engine stores can resolve a refusal; only the app can.
    private fun assertRecoverableHere() {
        if (config.externalAppOwner != null) {
            throw EngineException(
                "This app supplies its own owner (externalAppOwner); supply the owner this data belongs to, " +
                    "or call rekeyAppOwner() to move the data to the supplied owner. Nothing was changed.",
            )
        }
    }

    // ----- Snapshot export / import -------------------------------------------

    /**
     * An encrypted, portable snapshot of the whole database — the
     * `exportDatabase` analog and the file a user carries to a new main device
     * without a relay. Returns the `simplysync-db-snapshot` envelope as JSON
     * text; writing it somewhere stays with the app.
     *
     * By default the file is keyed by the owner's recovery credential, so
     * restoring needs nothing new. A non-empty [passphrase] protects it with a
     * separate secret (PBKDF2-SHA256, 600k iterations) instead. Files from
     * either mode import in the TypeScript engine too, except for an owner on
     * the legacy Evolu profile, whose phrase only Kotlin derives correctly.
     *
     * Throws the [SyncInitException] while boot is refused ([refusal]).
     */
    suspend fun exportDatabase(passphrase: String? = null): String {
        bootJob.join()
        // A snapshot carries the owner's credential; a refused boot has none.
        mutableRefusal.value?.let { throw it }
        val (plaintext, owner) = lock.withLock {
            val owner = identity ?: throw EngineException("The recovery key isn't ready yet. Try again in a moment.")
            val credentials = if (owner.source == Identity.Source.MNEMONIC &&
                identityProfile == MnemonicIdentityProfile.EVOLU_LEGACY_V1
            ) {
                mapOf(LEGACY_EVOLU_MNEMONIC_FIELD to owner.recoveryKey)
            } else {
                listOfNotNull("recoveryKey" to owner.recoveryKey, owner.mnemonic?.let { "mnemonic" to it }).toMap()
            }
            store.exportSnapshot(credentials, isoMillisNow()) to owner
        }
        val envelope = withContext(Dispatchers.Default) {
            if (!passphrase.isNullOrEmpty()) {
                SnapshotCrypto.encryptStringWithPassphrase(passphrase, plaintext)
            } else {
                SnapshotCrypto.encryptStringWithKey(
                    SnapshotCrypto.deriveBackupKeyBytes(owner.recoveryKey), plaintext, owner.ownerId,
                )
            }
        }
        return json.encodeToString(EncryptedEnvelopeV1.serializer(), envelope)
    }

    /**
     * Restore a file from [exportDatabase] (or the TypeScript engine's): adopt
     * the backup's owner and REPLACE every local row, then reload. The file
     * proves ownership, so no relay is consulted. A recovery-keyed file needs
     * [recoveryKey] (default: this device's own credential); a passphrase file
     * needs [passphrase].
     *
     * Everything is checked before anything is written. A file that is not a
     * snapshot or fails its tag throws [SnapshotCryptoException]
     * (`invalidEnvelope` / `decryptFailed`); a wrong credential, another owner,
     * malformed contents or conflicting embedded credentials throw
     * [EngineException]. Either way nothing changed.
     *
     * On success the outbox, seen set and deferred events start empty and no
     * relay counts as seeded, so every configured relay is re-uploaded from the
     * restored rows. The `<name>:retiringOwner` slot is left alone, as in
     * TypeScript: a pending close still finishes, and is dropped if the backup
     * is that same owner. Under `externalAppOwner` only a backup of that owner
     * imports, and secure storage is not touched.
     *
     * The credential lives in secure storage, outside the SQLite transaction:
     * it is written first, after `owner:replacing`, and written back if the
     * replacement fails. A crash between the two boots the backup's owner on
     * an empty database until the import is run again — the safe side,
     * because the reverse order would boot the previous owner over the
     * imported rows and its backfill would upload them under that owner.
     *
     * Works while boot is refused ([refusal]); pass the file's secret
     * explicitly. Under `externalAppOwner` only a backup of the supplied owner
     * imports.
     */
    suspend fun importDatabase(file: String, recoveryKey: String? = null, passphrase: String? = null) {
        bootJob.join()
        val current = lock.withLock { identity }
        if (current == null && mutableRefusal.value == null) {
            throw EngineException("The recovery key isn't ready yet. Try again in a moment.")
        }
        val envelope = runCatching { json.decodeFromString(EncryptedEnvelopeV1.serializer(), file) }.getOrNull()
            ?.takeIf { it.isValid }
            ?: throw SnapshotCryptoException("invalidEnvelope")
        val pinned = config.mnemonicIdentityProfile
        var envelopeOwner: String? = null
        val plaintext = if (envelope.keying == "passphrase") {
            if (passphrase.isNullOrEmpty()) throw EngineException("This backup is passphrase-protected.")
            withContext(Dispatchers.Default) { SnapshotCrypto.decryptStringWithPassphrase(passphrase, envelope) }
        } else {
            val secret = recoveryKey ?: current?.recoveryKey
                ?: throw EngineException("This backup needs its recovery key or phrase to restore.")
            // A phrase may name an owner on either profile; the file's visible
            // ownerId says which, and rejects a wrong credential before decrypting.
            val trimmed = secret.trim()
            val profiles = if (!trimmed.startsWith(IdentityDeriver.RECOVERY_KEY_PREFIX) && Bip39.isValid(trimmed)) {
                pinned?.let { listOf(it) }
                    ?: listOf(MnemonicIdentityProfile.SIMPLYSYNC_V1, MnemonicIdentityProfile.EVOLU_LEGACY_V1)
            } else {
                listOf(MnemonicIdentityProfile.SIMPLYSYNC_V1)
            }
            val candidates = profiles.mapNotNull { runCatching { IdentityDeriver.derive(secret, it) }.getOrNull() }
            if (candidates.isEmpty()) throw EngineException("Invalid recovery key or phrase.")
            val match = candidates.firstOrNull { it.ownerId == envelope.ownerId }
                ?: throw EngineException("This backup belongs to a different recovery key or phrase.")
            envelopeOwner = match.ownerId
            withContext(Dispatchers.Default) {
                SnapshotCrypto.decryptStringWithKey(SnapshotCrypto.deriveBackupKeyBytes(match.recoveryKey), envelope)
            }
        }
        val snapshot = store.parseSnapshot(plaintext)

        // The profile the next boot will derive the phrase with. A legacy field
        // is Evolu by definition; the standard fields follow this app's pin.
        val legacy = snapshot.legacyEvoluMnemonic
        if (legacy != null && pinned == MnemonicIdentityProfile.SIMPLYSYNC_V1) {
            throw EngineException("This backup belongs to a legacy Evolu-profile owner, which this app does not use.")
        }
        val profile = if (legacy != null) MnemonicIdentityProfile.EVOLU_LEGACY_V1 else pinned ?: MnemonicIdentityProfile.SIMPLYSYNC_V1
        val derived = listOfNotNull(snapshot.recoveryKey, snapshot.mnemonic, legacy).map { credential ->
            runCatching { IdentityDeriver.derive(credential, profile) }.getOrNull()
                ?: throw EngineException("Backup contains an invalid recovery key or phrase.")
        }
        val next = derived.first()
        if (derived.any { it.ownerId != next.ownerId } || (envelopeOwner != null && envelopeOwner != next.ownerId)) {
            throw EngineException("Backup contains conflicting recovery credentials.")
        }
        val nextProfile = if (next.source == Identity.Source.RECOVERY_KEY) MnemonicIdentityProfile.SIMPLYSYNC_V1 else profile
        val external = config.externalAppOwner != null
        val supplied = if (!external) emptySet() else current?.let { setOf(it.ownerId) }
            ?: lock.withLock { derivations(externalCredential().orEmpty()) }.orEmpty().map { it.second.ownerId }.toSet()
        if (external && next.ownerId !in supplied) {
            // The next boot would read the app's credential, not the backup's,
            // and upload these rows under that owner.
            throw EngineException(
                "This app supplies its own owner (externalAppOwner); only a backup of that owner can be imported. Nothing was changed.",
            )
        }

        // Under the engine lock, which every seal, push record and pull apply
        // also takes; a request in flight drops its result once `identity` moved.
        lock.withLock {
            val previousKey = deps.secureStorage.getItem(mnemonicKey)
            val previousProfile = deps.secureStorage.getItem(mnemonicProfileKey)
            try {
                if (!external) {
                    // A boot after a stop between the credential write and the
                    // replacement finds this key and empties the database rather
                    // than run the backup's owner over the previous rows.
                    // Not under externalAppOwner: boot ignores it there.
                    store.markOwnerSwitch(Store.OWNER_REPLACING_KEY, next.ownerId)
                    deps.secureStorage.setItem(mnemonicKey, next.recoveryKey)
                    deps.secureStorage.setItem(mnemonicProfileKey, nextProfile.storageValue)
                }
                store.importSnapshot(snapshot, nextProfile.storageValue, next.ownerId)
            } catch (restoreError: Exception) {
                if (!external) {
                    try {
                        restoreItem(mnemonicKey, previousKey)
                        restoreItem(mnemonicProfileKey, previousProfile)
                    } catch (credentialError: Exception) {
                        throw EngineException(
                            "Snapshot restore failed and the previous recovery credential could not be restored: " +
                                "${describe(credentialError)} (restore error: ${describe(restoreError)})",
                        )
                    }
                }
                store.clearOwnerSwitch()
                throw restoreError
            }
            identity = next
            identityProfile = nextProfile
            appOwnerValue = AppOwner(next.ownerId, next.recoveryKey, next.relayAuth, next.mnemonic)
            // Raise, never lower: the restored rows carry the backup's stamps.
            clock?.seed(
                store.getMeta("hlc:time")?.toLongOrNull() ?: 0,
                store.getMeta("hlc:counter")?.toIntOrNull() ?: 0,
            )
            cache.refreshAll()
        }
        leaveRefusal()
        if (lock.withLock { transports }.isNotEmpty()) scope.launch { sync() }
        deps.reloadApp?.invoke()
    }

    private fun restoreItem(key: String, value: String?) {
        if (value == null) deps.secureStorage.removeItem(key) else deps.secureStorage.setItem(key, value)
    }

    // ----- Queries ----------------------------------------------------------

    /** Build a reusable query from SQL (+ optional params) and a row mapper. */
    fun <T> createQuery(sql: String, parameters: List<SqliteValue> = emptyList(), map: (Row) -> T): Query<T> =
        Query(sql, parameters, map)

    /** One-shot read (re-runs the SQL now). */
    fun <T> loadQuery(query: Query<T>): List<T> = lock.withLock { decodeRows(query, cache.loadRawRows(query)) }

    /** Cached snapshot (the `getQueryRows` analog). */
    fun <T> getQueryRows(query: Query<T>): List<T> = lock.withLock { decodeRows(query, cache.rawRows(query)) }

    /** Low-level reactive primitive: a listener fired when the query's rows change. */
    fun <T> subscribeQuery(query: Query<T>, listener: () -> Unit): () -> Unit =
        lock.withLock { cache.subscribe(query, listener) }

    /**
     * A reactive query result as a [StateFlow] — the `useQuery` analog. Republishes
     * when a local write or an incoming sync changes the query's rows. The flow for
     * a given query is shared, so repeated calls return the same one.
     */
    @Suppress("UNCHECKED_CAST")
    fun <T> liveQuery(query: Query<T>): StateFlow<List<T>> = lock.withLock {
        val key = query.key
        liveFlows[key]?.let { return it.asStateFlow() as StateFlow<List<T>> }
        val flow = MutableStateFlow<List<Any?>>(getQueryRows(query))
        liveFlows[key] = flow
        cache.subscribe(query) { flow.value = getQueryRows(query) }
        flow.asStateFlow() as StateFlow<List<T>>
    }

    private fun <T> decodeRows(query: Query<T>, raw: List<Map<String, SqliteValue>>): List<T> =
        raw.mapNotNull { row ->
            try {
                query.map(Row(row))
            } catch (e: Exception) {
                setError("row map failed: ${describe(e)}")
                null
            }
        }

    // ----- Mutations --------------------------------------------------------

    fun insert(table: String, vararg values: Pair<String, Any?>): MutationResult =
        mutate(table, valuesOf(values), Mode.INSERT)

    fun update(table: String, vararg values: Pair<String, Any?>): MutationResult =
        mutate(table, valuesOf(values), Mode.UPDATE)

    fun update(table: String, expectedUpdatedAt: String,
               vararg values: Pair<String, Any?>): MutationResult =
        mutate(table, valuesOf(values), Mode.UPDATE, expectedUpdatedAt)

    fun upsert(table: String, vararg values: Pair<String, Any?>): MutationResult =
        mutate(table, valuesOf(values), Mode.UPSERT)

    fun upsert(table: String, expectedUpdatedAt: String,
               vararg values: Pair<String, Any?>): MutationResult =
        mutate(table, valuesOf(values), Mode.UPSERT, expectedUpdatedAt)

    /**
     * Soft-delete a row by id (parity with the TS engine): marks it deleted so the
     * deletion replicates as a tombstone (a hard local delete would resurrect from a
     * peer on the next pull) and `isDeleted`-filtered queries stop returning it.
     * Idempotent — deleting a not-yet-local id writes a superseding tombstone.
     */
    fun delete(table: String, id: String): MutationResult =
        mutate(table, mapOf("id" to JsonValue.Str(id)), Mode.DELETE)

    fun delete(table: String, id: String, expectedUpdatedAt: String): MutationResult =
        mutate(table, mapOf("id" to JsonValue.Str(id)), Mode.DELETE, expectedUpdatedAt)

    /** Restore exactly the tombstone identified by [expectedUpdatedAt]. */
    fun restore(table: String, id: String, expectedUpdatedAt: String): MutationResult =
        mutate(
            table,
            mapOf("id" to JsonValue.Str(id)),
            Mode.RESTORE,
            expectedUpdatedAt,
            expectedDeleted = true,
        )

    private data class PreparedRow(
        val table: String,
        val id: String,
        val hlc: String,
        val merged: Map<String, JsonValue>,
        val expectedUpdatedAt: String?,
        val expectedDeleted: Boolean,
    )

    private data class PreparedOutbox(
        val eventId: String,
        val envelopeJson: String,
    )

    private data class PullPage(
        val changed: Set<String>,
        val pulled: Int,
    )

    /**
     * Validate + merge + stamp the HLC for one write, WITHOUT touching the database.
     * Split out of the write so `batch` can prepare every op up front and fail
     * atomically before anything is written. Returns (prepared, null) or (null, error).
     * Must be called under `lock`.
     */
    private fun prepareRow(
        table: String,
        values: Map<String, JsonValue>,
        mode: Mode,
        expectedUpdatedAt: String? = null,
        expectedDeleted: Boolean = false,
    ): Pair<PreparedRow?, String?> {
        if (store.driver == null || clock == null) return null to "Database not ready."
        if (!schema.has(table)) return null to "Unknown table: $table"

        val suppliedId = values["id"]
        val id = if (suppliedId != null) {
            val value = (suppliedId as? JsonValue.Str)?.value
            if (value.isNullOrEmpty()) return null to "$table.id: Expected a non-empty id string."
            value
        } else createId()
        val existing = if (mode == Mode.INSERT) null else store.readRow(table, id)
        if (mode == Mode.UPDATE && existing == null) return null to "Row not found: $id"

        val merged = LinkedHashMap<String, JsonValue>()
        existing?.forEach { (k, v) -> merged[k] = v.toJson() }
        val coerceInput = LinkedHashMap(values)
        coerceInput["id"] = JsonValue.Str(id)
        val (coerced, error) = store.coerceValues(table, coerceInput)
        if (error != null) return null to error
        coerced.forEach { (k, v) -> merged[k] = v }
        values["isDeleted"]?.let {
            if (it !is JsonValue.IntVal || (it.value != 0L && it.value != 1L)) {
                return null to "$table.isDeleted: Expected a SQLite boolean (0 or 1)."
            }
            merged["isDeleted"] = it
        }
        // DELETE forces the tombstone flag so the deletion replicates and wins LWW.
        if (mode == Mode.DELETE) merged["isDeleted"] = sqliteTrue
        else if (mode == Mode.RESTORE) merged["isDeleted"] = sqliteFalse

        val suppliedUpdatedAt = values["updatedAt"]
        val providedUpdatedAt = (suppliedUpdatedAt as? JsonValue.Str)?.value
        if (suppliedUpdatedAt != null && providedUpdatedAt == null) {
            return null to "$table.updatedAt: Expected a valid SimplySync HLC."
        }
        val hlc = if (providedUpdatedAt != null) {
            if (!observeHlc(providedUpdatedAt)) {
                return null to "updatedAt must be a valid, non-future SimplySync HLC."
            }
            // A caller-supplied stamp bypasses the clock, so it can sort at or
            // below the row's current version: peers would keep their copy under
            // last-writer-wins while this device overwrote its own, and the next
            // ordinary edit would replicate the regressed values. Equal is refused
            // too — the outbox is keyed by HLC, so the event would be dropped while
            // its row committed. Checked whatever the mode: insert overwrites too.
            val currentHlc = (store.readRow(table, id)?.get("updatedAt") as? SqliteValue.Text)?.value
            if (currentHlc != null && Hlc.compare(currentHlc, providedUpdatedAt) >= 0) {
                return null to "$table.updatedAt: must be newer than the row's current version."
            }
            if (store.hasQueuedEvent(providedUpdatedAt)) {
                return null to "$table.updatedAt: collides with an event already queued for sync."
            }
            providedUpdatedAt
        } else {
            nextHlc()
        }
        merged["id"] = JsonValue.Str(id)
        merged["updatedAt"] = JsonValue.Str(hlc)
        values["createdAt"]?.let {
            if (it !is JsonValue.Str) return null to "$table.createdAt: Expected a string."
            if (existing == null) merged["createdAt"] = it
        }
        if (merged["createdAt"] == null) merged["createdAt"] = JsonValue.Str(isoNow())
        if (merged["isDeleted"] == null) merged["isDeleted"] = sqliteFalse

        return PreparedRow(
            table, id, hlc, merged, expectedUpdatedAt, expectedDeleted
        ) to null
    }

    private fun assertExpectedVersion(row: PreparedRow) {
        val expected = row.expectedUpdatedAt ?: return
        val current = store.readRow(row.table, row.id)
        val actual = (current?.get("updatedAt") as? SqliteValue.Text)?.value
        val isDeleted = (current?.get("isDeleted") as? SqliteValue.Integer)?.value
        val expectedFlag = if (row.expectedDeleted) 1L else 0L
        if (actual != expected || isDeleted != expectedFlag) {
            error("Write conflict: ${row.table}/${row.id} changed or was deleted.")
        }
    }

    private fun mutate(
        table: String,
        values: Map<String, JsonValue>,
        mode: Mode,
        expectedUpdatedAt: String? = null,
        expectedDeleted: Boolean = false,
    ): MutationResult {
        val outcome = lock.withLock {
            mutableRefusal.value?.let { return@withLock MutationResult.Failure(it.message.orEmpty()) }
            val driver = store.driver ?: return@withLock MutationResult.Failure("Database not ready.")
            val (prepared, error) = prepareRow(
                table, values, mode, expectedUpdatedAt, expectedDeleted)
            if (prepared == null) return@withLock MutationResult.Failure(error ?: "Mutation failed.")
            try {
                val outbox = prepareOutbox(prepared.table, prepared.id, prepared.hlc, prepared.merged)
                driver.transaction {
                    assertExpectedVersion(prepared)
                    store.writeRow(prepared.table, prepared.merged)
                    writeOutbox(driver, outbox)
                }
            } catch (e: Exception) {
                return@withLock MutationResult.Failure(e.message ?: e.toString())
            }
            cache.refreshQueries(setOf(table))
            MutationResult.Ok(prepared.id)
        }
        if (outcome.isOk && lock.withLock { transports }.isNotEmpty()) scope.launch { sync() }
        return outcome
    }

    /**
     * Collects writes inside a `batch { ... }`; each op is applied atomically in one
     * transaction with a single query refresh and a single sync (parity with the TS engine).
     */
    internal data class BatchSpec(
        val table: String,
        val values: Map<String, JsonValue>,
        val mode: Mode,
        val expectedUpdatedAt: String? = null,
    )

    inner class BatchScope internal constructor() {
        internal val specs = ArrayList<BatchSpec>()
        fun insert(table: String, vararg values: Pair<String, Any?>) =
            specs.add(BatchSpec(table, valuesOf(values), Mode.INSERT))
        fun update(table: String, vararg values: Pair<String, Any?>) =
            specs.add(BatchSpec(table, valuesOf(values), Mode.UPDATE))
        fun update(table: String, expectedUpdatedAt: String,
                   vararg values: Pair<String, Any?>) =
            specs.add(BatchSpec(table, valuesOf(values), Mode.UPDATE, expectedUpdatedAt))
        fun upsert(table: String, vararg values: Pair<String, Any?>) =
            specs.add(BatchSpec(table, valuesOf(values), Mode.UPSERT))
        fun upsert(table: String, expectedUpdatedAt: String,
                   vararg values: Pair<String, Any?>) =
            specs.add(BatchSpec(table, valuesOf(values), Mode.UPSERT, expectedUpdatedAt))
        fun delete(table: String, id: String) = specs.add(
            BatchSpec(table, mapOf<String, JsonValue>("id" to JsonValue.Str(id)), Mode.DELETE)
        )
        fun delete(table: String, id: String, expectedUpdatedAt: String) = specs.add(
            BatchSpec(
                table, mapOf<String, JsonValue>("id" to JsonValue.Str(id)),
                Mode.DELETE, expectedUpdatedAt
            )
        )
    }

    /**
     * Write many rows atomically: validate + merge every op first (one bad op aborts the
     * whole batch before anything is written), then one transaction, one query refresh per
     * affected table, and one sync. Mix in `delete` for atomic moves. Parity with TS `batch`.
     */
    fun batch(build: BatchScope.() -> Unit): BatchResult {
        val batchScope = BatchScope().apply(build)
        return executeBatch(batchScope.specs)
    }

    /**
     * Coroutine-friendly batch for UI callers. The inexpensive DSL build stays
     * with the caller, while validation, row merging, HLC stamping, outbox
     * sealing, and the transaction run on a background dispatcher.
     */
    suspend fun batchAsync(build: BatchScope.() -> Unit): BatchResult {
        val specs = BatchScope().apply(build).specs.toList()
        return withContext(Dispatchers.Default) { executeBatch(specs) }
    }

    private fun executeBatch(specs: List<BatchSpec>): BatchResult {
        val outcome = lock.withLock {
            mutableRefusal.value?.let { return@withLock BatchResult.Failure(it.message.orEmpty()) }
            val driver = store.driver ?: return@withLock BatchResult.Failure("Database not ready.")
            val prepared = ArrayList<PreparedRow>(specs.size)
            for (spec in specs) {
                val (p, error) = prepareRow(
                    spec.table, spec.values, spec.mode, spec.expectedUpdatedAt)
                if (p == null) return@withLock BatchResult.Failure(error ?: "Batch failed.")
                prepared.add(p)
            }
            // Engine-minted HLCs are unique by construction; caller-supplied ones
            // are not, and two ops sharing one would leave a single outbox event
            // for two row writes.
            if (prepared.map { it.hlc }.toSet().size != prepared.size) {
                return@withLock BatchResult.Failure("updatedAt: two ops in one batch share an HLC.")
            }
            try {
                val outbox = prepared.map {
                    prepareOutbox(it.table, it.id, it.hlc, it.merged)
                }
                driver.transaction {
                    for (p in prepared) {
                        assertExpectedVersion(p)
                        store.writeRow(p.table, p.merged)
                    }
                    for (event in outbox) writeOutbox(driver, event)
                }
            } catch (e: Exception) {
                return@withLock BatchResult.Failure(e.message ?: e.toString())
            }
            cache.refreshQueries(prepared.map { it.table }.toSet())
            BatchResult.Ok(prepared.map { it.id })
        }
        if (outcome.isOk && lock.withLock { transports }.isNotEmpty()) scope.launch { sync() }
        return outcome
    }

    /** Soft-delete many rows of one table in a single atomic batch. */
    fun deleteMany(table: String, ids: List<String>): BatchResult = batch { for (id in ids) delete(table, id) }

    /**
     * Reclaim tombstones only for a database that has never used a relay.
     * Durable relay history keeps this disabled after transports are detached:
     * without a cross-device deletion watermark, a long-offline peer could
     * otherwise resurrect the row. A refused boot purges nothing: the rows may
     * be restored under their owner, whose peers can still resurrect them.
     */
    fun purgeDeleted(olderThanMs: Long = 30L * 24 * 60 * 60 * 1000): Int =
        lock.withLock {
            if (mutableRefusal.value != null || transports.isNotEmpty() || store.hasRelayHistory()) 0
            else store.purgeDeleted(olderThanMs, System.currentTimeMillis(), false)
        }

    /**
     * Prepare the encrypted outbox value before entering the SQLite transaction.
     * The row and this already-encoded envelope are then committed together, so
     * neither a crypto failure nor an outbox write failure can leave a local row
     * that will never replicate.
     */
    private fun prepareOutbox(
        table: String,
        rowId: String,
        hlc: String,
        value: Map<String, JsonValue>,
    ): PreparedOutbox =
        prepareOutbox(hlc, SyncPayload(config.schemaVersion, table, "upsert", rowId, hlc, value))

    private fun prepareOutbox(eventId: String, payload: SyncPayload): PreparedOutbox {
        val id = identity ?: throw EngineException("Identity not ready.")
        val envelope = Envelope.encrypt(id, eventId, deviceId, isoNow(), payload)
        val jsonStr = json.encodeToString(SyncEnvelope.serializer(), envelope)
        return PreparedOutbox(eventId, jsonStr)
    }

    private fun writeOutbox(driver: SqliteDriver, event: PreparedOutbox) {
        driver.exec(
            "insert or ignore into \"${Store.OUTBOX}\" (event_id, envelope_json) values (?, ?)",
            listOf(SqliteValue.Text(event.eventId), SqliteValue.Text(event.envelopeJson)),
        )
    }

    /**
     * Best-effort wrapper used only when backfilling a newly-added relay. Normal
     * app mutations use prepareOutbox + writeOutbox inside their row transaction.
     */
    private fun enqueue(eventId: String, payload: SyncPayload) {
        val driver = store.driver ?: return
        val outbox = runCatching { prepareOutbox(eventId, payload) }.getOrNull() ?: return
        runCatching { writeOutbox(driver, outbox) }
    }

    // ----- Sync -------------------------------------------------------------

    /** Set transports (relays). Triggers an immediate sync and polling, or stops polling. */
    fun setTransports(next: List<Transport>) {
        lock.withLock {
            transports = next
            // Drop health for relays no longer configured so statuses don't linger.
            val active = next.map { normalizeBase(it.url) }.toSet()
            relayHealth.keys.retainAll(active)
        }
        if (next.isNotEmpty()) {
            scope.launch { sync() }
            startPolling()
        } else {
            stopPolling()
        }
    }

    /**
     * Push the outbox, then pull + apply remote events. Concurrent callers coalesce
     * onto the in-flight run; a request that arrives mid-run schedules one more
     * cycle, so a write made just before `engine.sync()` is always pushed before
     * the call resolves. While boot is refused ([refusal]) it returns without
     * contacting any relay.
     */
    suspend fun sync() {
        val job = lock.withLock {
            syncRequested = true
            syncJob ?: scope.launch { runSyncLoop() }.also { syncJob = it }
        }
        job.join()
    }

    private suspend fun runSyncLoop() {
        try {
            while (true) {
                val shouldRun = lock.withLock {
                    if (syncRequested) { syncRequested = false; true } else { syncJob = null; false }
                }
                if (!shouldRun) return
                try {
                    runSync()
                } catch (e: Exception) {
                    // Per-relay failures are classified inside runSync; this is a
                    // fault outside them (a store call hitting a full disk, say).
                    // Report it and keep draining — an escaped exception used to
                    // leave a completed job in `syncJob`, and every later sync()
                    // joined it instantly and never synced again.
                    setError(describe(e))
                    setSyncState(SyncState.NotSynced(describe(e), terminal = false, status = null))
                }
            }
        } finally {
            lock.withLock { syncJob = null }
        }
    }

    private suspend fun runSync() {
        // Refused: no relay request and no deferred replay until recovery.
        if (mutableRefusal.value != null) return
        lock.withLock {
            val replayed = replayEligibleOpaquePage() + replayDueDeferred()
            if (replayed.isNotEmpty()) cache.refreshQueries(replayed)
        }
        val snapshot = lock.withLock {
            val id = identity
            if (id == null || transports.isEmpty()) null
            else id to transports.map { normalizeBase(it.url) }
        } ?: return
        val (id, bases) = snapshot
        if (bases.isEmpty()) return
        setSyncState(SyncState.Syncing)
        val changed = HashSet<String>()
        var anySuccess = false
        var firstFailure: ClassifiedFailure? = null
        // Contact every relay so each one's health is recorded independently
        // (per-relay truth for getRelayStatuses, not collapsed to the first failure).
        for (base in bases) {
            // A re-key swapped the owner mid-pass. The pass it queued carries on
            // under the new owner; this one must not push the new owner's
            // envelopes, or record anything, under the old credential.
            if (lock.withLock { this.identity } !== id) break
            try {
                backfillOutboxForNewRelay(base)
                // Drain the complete local backlog before reporting Synced. A
                // full batch means another page may remain.
                var pushed = 0
                while (true) {
                    val batch = pushOutbox(base, id)
                    pushed += batch
                    if (batch < 1000) break
                }
                // Nothing left to send means the post-wipe re-seed has landed and
                // this relay holds a full copy again. Checked after the drain, so
                // the pass that detects the wipe (push runs before pull) can't
                // clear it.
                if (pushed == 0) lock.withLock { reseedingRelays.remove(base) }
                // Likewise, pull until the relay returns an empty page. Guard
                // against a buggy relay returning data without advancing its
                // cursor so one sync call cannot spin forever. The cursor is
                // opaque, so a relay that keeps minting new ones cannot be told
                // from a long backlog: the page bound ends the pass and the next
                // one resumes from the stored cursor.
                val cursorKey = "cursor:$base"
                val visitedCursors = hashSetOf(lock.withLock { store.getMeta(cursorKey) ?: "" })
                for (pageIndex in 0 until MAX_PULL_PAGES_PER_PASS) {
                    val before = lock.withLock { store.getMeta(cursorKey) ?: "" }
                    val page = pullAndApply(base, id, visitedCursors)
                    changed += page.changed
                    val after = lock.withLock { store.getMeta(cursorKey) ?: "" }
                    visitedCursors += after
                    if (page.pulled == 0 || after == before) break
                }
                anySuccess = true
                lock.withLock { relayHealth[base] = RelayHealth(lastSyncedAt = isoNow()) }
            } catch (e: Exception) {
                val failure = classifyError(e)
                if (firstFailure == null) firstFailure = failure
                lock.withLock {
                    relayHealth[base] = RelayHealth(
                        // Keep the last good sync time so "failing since when" is visible.
                        lastSyncedAt = relayHealth[base]?.lastSyncedAt,
                        lastFailure = RelayFailure(failure.kind, failure.message, isoNow()),
                    )
                }
            }
        }
        lock.withLock {
            if (changed.isNotEmpty()) cache.refreshQueries(changed)
            pruneSeen()
            // Drop outbox events now delivered to every relay (cursors advanced above).
            store.pruneOutbox(bases)
        }
        // One completed replica provides availability; failed replicas keep
        // independent delivery state. App write gates must use the same rule.
        if (anySuccess || firstFailure == null) {
            // Recovered — restore the normal poll cadence if we'd backed off.
            lock.withLock { if (pollIntervalMs != defaultPollMs) pollIntervalMs = defaultPollMs }
            setSyncState(SyncState.Synced(isoNow()))
        } else {
            val terminal = firstFailure.kind in terminalKinds
            // A terminal failure (auth/quota/bad event) or rate-limit won't self-heal
            // by retrying the same batch immediately — slow the poller so it stops
            // hammering (a local write still triggers an immediate retry).
            if (terminal || firstFailure.kind == "rateLimited") {
                lock.withLock { pollIntervalMs = backoffPollMs }
            }
            setSyncState(SyncState.NotSynced(firstFailure.message, terminal, firstFailure.status))
        }
    }

    private suspend fun pushOutbox(base: String, identity: Identity): Int {
        // Per-relay push cursor (parity with the TS engine) so EVERY configured relay
        // receives a full copy of this device's events (write redundancy), not just the
        // first one contacted. A single global "pushed_at is null" filter let the first
        // relay drain the outbox and starve the rest. Outbox event_ids are this device's
        // own HLCs — monotonically increasing — so a string high-water mark paginates
        // correctly. On upgrade the cursor is unset and starts at "" (re-push once; the
        // relay dedupes by event id).
        val cursorKey = "push:$base"
        val pending = lock.withLock {
            // After an owner switch the outbox holds envelopes sealed for the
            // new owner; pushing them under the old credential gets the batch
            // refused (owner mismatch) and would report a terminal failure.
            if (this.identity?.ownerId != identity.ownerId) return@withLock emptyList()
            val after = store.getMeta(cursorKey) ?: ""
            (store.driver?.select(
                "select event_id, envelope_json from \"${Store.OUTBOX}\" where event_id > ? order by event_id asc limit 1000",
                listOf(SqliteValue.Text(after)),
            ) ?: emptyList()).mapNotNull { row ->
                val eid = (row["event_id"] as? SqliteValue.Text)?.value
                val js = (row["envelope_json"] as? SqliteValue.Text)?.value
                if (eid != null && js != null) eid to js else null
            }
        }
        if (pending.isEmpty()) return 0
        val envelopes = pending.mapNotNull { (_, js) ->
            runCatching { json.decodeFromString(SyncEnvelope.serializer(), js) }.getOrNull()
        }
        RelayTransportFactory.create(base, identity.ownerId, identity.relayAuth).push(envelopes)
        val pushedAt = isoNow()
        lock.withLock {
            // The owner changed while this request was in flight (restore/reset
            // wiped the outbox). Recording delivery now would write the OLD
            // owner's push cursor into the NEW owner's metadata, which skips its
            // first backfill. Compared by instance: an import of this same
            // owner's backup also wiped the outbox and must re-seed.
            if (this.identity !== identity) return@withLock
            for ((eid, _) in pending) {
                store.driver?.exec(
                    // `pushed_at` marks "reached at least one relay" — keep the earliest via coalesce.
                    "update \"${Store.OUTBOX}\" set pushed_at = coalesce(pushed_at, ?) where event_id = ?",
                    listOf(SqliteValue.Text(pushedAt), SqliteValue.Text(eid)),
                )
            }
            store.setMeta(cursorKey, pending.last().first)
        }
        return pending.size
    }

    /**
     * A relay added after the bounded outbox was pruned still needs the current
     * owner state. Re-emit each row once under its existing HLC. The marker is
     * separate from the push cursor so an initially empty client does not echo
     * rows it just pulled back to that same relay on the next cycle.
     */
    private fun backfillOutboxForNewRelay(base: String) = lock.withLock {
        val marker = "backfill:$base"
        if (store.getMeta(marker) != null) return@withLock
        if (store.getMeta("push:$base") != null) {
            store.setMeta(marker, "1")
            return@withLock
        }
        // Events this build keeps opaque (a newer schema's tables or columns)
        // cannot be rebuilt from rows, so a relay being seeded — new, wiped, or
        // re-keyed to a new owner — gets them as they are, ahead of the rows.
        // The clock observes each id first: outbox ids double as the per-relay
        // push high-water mark, and an id above the clock would hide the next
        // local writes from push. One the clock refuses (too far in the future)
        // stays local until a later backfill.
        for ((eventId, payloadJson) in store.opaqueDeferredEvents(null, Int.MAX_VALUE)) {
            val payload = runCatching { Envelope.decodePayload(payloadJson) }.getOrNull() ?: continue
            if (Hlc.parse(eventId) == null || !observeHlc(eventId)) continue
            enqueue(eventId, payload)
        }
        for (table in schema.tableNames) {
            for (dbRow in store.driver?.select("select * from \"$table\"") ?: emptyList()) {
                val rowId = (dbRow["id"] as? SqliteValue.Text)?.value ?: continue
                // The row's HLC becomes the event id, and a relay refuses a whole
                // push batch over one malformed id. A row that reached the table
                // without a canonical stamp (raw SQL, a legacy import) can only be
                // skipped here; queueing it would stall every later write behind it.
                val hlc = (dbRow["updatedAt"] as? SqliteValue.Text)?.value
                    ?.takeIf { Hlc.parse(it) != null } ?: continue
                enqueue(
                    hlc,
                    SyncPayload(
                        config.schemaVersion, table, "upsert", rowId, hlc,
                        dbRow.mapValues { it.value.toJson() },
                    ),
                )
            }
        }
        store.setMeta(marker, "1")
    }

    private suspend fun pullAndApply(
        base: String,
        identity: Identity,
        visitedCursors: Set<String> = emptySet(),
    ): PullPage {
        val cursorKey = "cursor:$base"
        val after = lock.withLock { store.getMeta(cursorKey) ?: "" }
        // An owner the relay has never seen is "nothing to pull yet", not a
        // failure: both reference relays create the owner on PUSH only, so pull
        // 404s until this account's first event lands. Treating it as an error
        // made a fresh install report a terminal sync failure and back its poller
        // off until the first write. Mirrors the TypeScript engine (relay.ts) and
        // the same 404 handling already used for /v1/status below.
        val result = try {
            RelayTransportFactory.create(
                base,
                identity.ownerId,
                identity.relayAuth,
            ).pull(after)
        } catch (e: RelayClient.RelayException) {
            if (e.status == 404) {
                // A 404 for an owner we have ALREADY pulled from is different in
                // kind: the relay didn't miss our first push, it lost the account.
                // Repair, or the stale cursor stalls sync permanently once the
                // relay's seq counter restarts below it.
                if (after.isNotEmpty()) handleWipedRelay(base, identity)
                return PullPage(emptySet(), 0)
            }
            throw e
        }
        // Relays that know their own database identity echo it as `epoch`. A
        // change under the same URL is a rebuilt relay: its log is gone, including
        // events this device already pushed and recorded as delivered, which the
        // seq-anchored cursor alone cannot reveal (the new counter starts above
        // ours, so pulls simply continue). Treat it exactly like a pull 404 after
        // an advanced cursor: forget the relay and re-seed it. Older relays send
        // no epoch and keep the 404/headSeq detection only.
        val epochKey = "epoch:$base"
        val epoch = result.epoch?.takeIf { it.isNotEmpty() }
        val knownEpoch = lock.withLock { store.getMeta(epochKey) }
        if (epoch != null && knownEpoch != null && knownEpoch != epoch) {
            handleWipedRelay(base, identity)
            lock.withLock { store.setMeta(epochKey, epoch) }
            return PullPage(emptySet(), 0)
        }
        // A cursor this pass already moved past means the relay regressed or is
        // cycling; following it would replay pages forever. Refuse the page
        // before applying or recording anything, so the next pass resumes from
        // the last forward step.
        if (result.nextCursor != after && result.nextCursor in visitedCursors) {
            throw PullCursorCycleException()
        }
        return lock.withLock {
            // The suspension above is a window in which restoreAppOwner/resetAppOwner
            // can swap the owner and wipe the database. This page was fetched for
            // the previous owner: applying it would leak that owner's rows into
            // the new owner's database, and recording its cursor would make the
            // new owner's first pull skip everything below it. Drop the page; the
            // pass the switch queued re-pulls under the new owner. By instance:
            // an import of this same owner replaced the cursor this page started from.
            if (this.identity !== identity) return@withLock PullPage(emptySet(), 0)
            val changed = HashSet<String>()
            for (envelope in result.events) {
                val seen = store.driver?.select(
                    "select 1 from \"${Store.SEEN}\" where event_id = ?", listOf(SqliteValue.Text(envelope.eventId)),
                ) ?: emptyList()
                if (seen.isNotEmpty()) continue
                val decrypted = runCatching { Envelope.decrypt(identity, envelope) }
                if (decrypted.isFailure) {
                    // A GCM tag failure means storage corruption or relay
                    // tampering — the one event the threat model most wants
                    // surfaced (SECURITY.md: "the client rejects it"). The
                    // cursor still advances so it can't wedge the batch, but it
                    // must not be a silent drop.
                    setError("decrypt failed for event ${envelope.eventId}")
                    continue
                }
                val payload = decrypted.getOrThrow()
                val eventHlc = Hlc.admissibility(envelope.eventId)
                if (eventHlc == HlcAdmissibility.MALFORMED) {
                    // Terminal protocol violation: mark seen below so it cannot
                    // wedge the relay cursor.
                } else if (payload.schemaVersion > config.schemaVersion) {
                    // Preserve newer payloads as opaque data until an upgraded
                    // app declares support. Applying them through an older
                    // schema could reinterpret fields whose meaning changed.
                    store.deferRemoteEvent(
                        envelope.eventId,
                        Envelope.encodePayload(payload),
                    )
                } else if (payload.schemaVersion < 1) {
                    // Invalid and terminal: mark seen below so it cannot wedge
                    // the relay cursor or live forever in deferred storage.
                } else if (
                    payload.hlc != envelope.eventId ||
                    Hlc.admissibility(payload.hlc) == HlcAdmissibility.MALFORMED
                ) {
                    // The signed envelope event id is the wire HLC. A mismatch
                    // would make relay compaction and client LWW disagree.
                } else if (
                    eventHlc == HlcAdmissibility.FUTURE ||
                    Hlc.admissibility(payload.hlc) == HlcAdmissibility.FUTURE
                ) {
                    // Keep authenticated future data until wall time catches
                    // up; dropping it would replace poisoning with data loss.
                    store.deferRemoteEvent(
                        envelope.eventId,
                        Envelope.encodePayload(payload),
                        futureRetryAfter(envelope.eventId, payload.hlc),
                    )
                } else if (!observeHlc(payload.hlc)) {
                    // The wall clock moved backwards between classification and
                    // observation. Keep the event for a later retry.
                    store.deferRemoteEvent(
                        envelope.eventId,
                        Envelope.encodePayload(payload),
                        maxOf(
                            System.currentTimeMillis() + 1_000L,
                            futureRetryAfter(envelope.eventId, payload.hlc),
                        ),
                    )
                } else if (schema.has(payload.table)) {
                    when (applyRemoteRow(payload)) {
                        ApplyOutcome.APPLIED -> changed += payload.table
                        ApplyOutcome.UNCHANGED -> Unit
                        ApplyOutcome.FAILED -> {
                            // Authenticated data this build cannot write (a column
                            // it lacks, a value its type refuses). Retained opaquely
                            // for the upgrade that can, as the TypeScript engine
                            // does — dropping it would be silent data loss.
                            store.deferRemoteEvent(envelope.eventId, Envelope.encodePayload(payload))
                            setError("could not apply event ${envelope.eventId}; retained for a later build")
                        }
                    }
                } else {
                    store.deferRemoteEvent(
                        envelope.eventId,
                        Envelope.encodePayload(payload),
                    )
                }
                store.driver?.exec(
                    "insert or ignore into \"${Store.SEEN}\" (event_id) values (?)", listOf(SqliteValue.Text(envelope.eventId)),
                )
            }
            store.setMeta(cursorKey, result.nextCursor)
            if (epoch != null && knownEpoch != epoch) store.setMeta(epochKey, epoch)
            PullPage(changed, result.events.size)
        }
    }

    private fun futureRetryAfter(eventId: String, payloadHlc: String): Long {
        val eventMillis = Hlc.parse(eventId)?.first ?: 0L
        val payloadMillis = Hlc.parse(payloadHlc)?.first ?: 0L
        return maxOf(eventMillis, payloadMillis) - HLC_MAX_FUTURE_DRIFT_MS
    }

    private fun replayDeferredRows(items: List<Pair<String, String>>): Set<String> {
        val changed = HashSet<String>()
        for ((eventId, payloadJson) in items) {
            val payload = runCatching { Envelope.decodePayload(payloadJson) }.getOrNull()
            if (payload == null) {
                store.dropDeferredEvent(eventId)
                continue
            }
            if (payload.schemaVersion > config.schemaVersion) {
                store.deferRemoteEvent(eventId, payloadJson)
                continue
            }
            if (payload.schemaVersion < 1) {
                store.dropDeferredEvent(eventId)
                continue
            }
            val eventHlc = Hlc.admissibility(eventId)
            val payloadHlc = Hlc.admissibility(payload.hlc)
            if (eventHlc == HlcAdmissibility.FUTURE || payloadHlc == HlcAdmissibility.FUTURE) {
                store.deferRemoteEvent(
                    eventId, payloadJson, futureRetryAfter(eventId, payload.hlc))
                continue
            }
            if (
                eventHlc == HlcAdmissibility.MALFORMED ||
                payloadHlc == HlcAdmissibility.MALFORMED ||
                payload.hlc != eventId
            ) {
                store.dropDeferredEvent(eventId)
                continue
            }
            if (!schema.has(payload.table)) {
                store.deferRemoteEvent(eventId, payloadJson)
                continue
            }
            if (!observeHlc(payload.hlc)) {
                store.deferRemoteEvent(
                    eventId,
                    payloadJson,
                    maxOf(
                        System.currentTimeMillis() + 1_000L,
                        futureRetryAfter(eventId, payload.hlc),
                    ),
                )
                continue
            }
            when (applyRemoteRow(payload)) {
                ApplyOutcome.APPLIED -> { changed += payload.table; store.dropDeferredEvent(eventId) }
                ApplyOutcome.UNCHANGED -> store.dropDeferredEvent(eventId)
                // Still unwritable against this schema: keep it opaque (no retry
                // time) so only the once-per-schema sweep reconsiders it.
                ApplyOutcome.FAILED -> store.deferRemoteEvent(eventId, payloadJson)
            }
        }
        return changed
    }

    private val deferredSchemaToken: String by lazy {
        val tableTokens = schema.tableNames.map { table ->
            val columns = schema.columns(table).orEmpty()
            val columnToken = columns.keys.sorted().joinToString(",") { name ->
                val column = columns.getValue(name)
                "$name:${column.name}:${column.sqlite}:${column.nullable}"
            }
            "$table{$columnToken}"
        }
        "${config.schemaVersion}|${tableTokens.joinToString(";")}"
    }

    private fun replayEligibleOpaquePage(): Set<String> {
        val token = deferredSchemaToken
        if (store.getMeta(deferredScanCompleteKey) == token) return emptySet()
        if (store.getMeta(deferredScanActiveKey) != token) {
            store.setMeta(deferredScanActiveKey, token)
            store.setMeta(deferredScanCursorKey, "")
        }
        val cursor = store.getMeta(deferredScanCursorKey)?.takeIf { it.isNotEmpty() }
        val page = store.opaqueDeferredEvents(cursor, deferredReplayLimit)
        val changed = replayDeferredRows(page)
        if (page.size < deferredReplayLimit) {
            store.setMeta(deferredScanCompleteKey, token)
            store.setMeta(deferredScanActiveKey, "")
            store.setMeta(deferredScanCursorKey, "")
        } else {
            store.setMeta(deferredScanCursorKey, page.last().first)
        }
        return changed
    }

    private suspend fun replayDeferredAtBoot(): Set<String> {
        yield()
        return lock.withLock {
            replayEligibleOpaquePage() + replayDueDeferred()
        }
    }

    private fun replayDueDeferred(): Set<String> = replayDeferredRows(
        store.dueDeferredEvents(System.currentTimeMillis(), deferredReplayLimit),
    )

    /**
     * What became of one decrypted row. UNCHANGED means last-writer-wins kept the
     * local copy; FAILED means this build could not write it, which callers retain
     * rather than discard.
     */
    private enum class ApplyOutcome { APPLIED, UNCHANGED, FAILED }

    /** Apply one decrypted row, last-writer-wins by `updatedAt`. Called under lock. */
    private fun applyRemoteRow(payload: SyncPayload): ApplyOutcome {
        if (payload.rowId.isEmpty()) return ApplyOutcome.FAILED
        val existing = store.readRow(payload.table, payload.rowId)
        val existingUpdated = (existing?.get("updatedAt") as? SqliteValue.Text)?.value
        if (existing != null && existingUpdated != null && Hlc.compare(existingUpdated, payload.hlc) >= 0) {
            return ApplyOutcome.UNCHANGED
        }
        val row = LinkedHashMap(payload.value)
        row["id"] = JsonValue.Str(payload.rowId)
        // The top-level HLC is canonical on the wire; the nested row can carry
        // a stale value from a partial update (or omit it entirely).
        row["updatedAt"] = JsonValue.Str(payload.hlc)
        val (projected, error) = store.projectRemoteRow(payload.table, row)
        if (error != null) return ApplyOutcome.FAILED
        return if (runCatching { store.writeRow(payload.table, projected) }.isSuccess) {
            ApplyOutcome.APPLIED
        } else {
            ApplyOutcome.FAILED
        }
    }

    private fun pruneSeen() {
        val driver = store.driver ?: return
        val count = (driver.select("select count(*) as c from \"${Store.SEEN}\"").firstOrNull()?.get("c") as? SqliteValue.Integer)?.value ?: 0
        if (count > seenCap) {
            driver.exec(
                "delete from \"${Store.SEEN}\" where event_id not in (select event_id from \"${Store.SEEN}\" order by event_id desc limit ?)",
                listOf(SqliteValue.Integer(seenCap.toLong())),
            )
        }
    }

    // ----- Relay status -------------------------------------------------------

    private data class ClassifiedFailure(val kind: String, val status: Int?, val message: String)

    // Terminal kinds need user/operator action (re-auth, free quota, fix request),
    // so the poller backs off rather than hammering. rateLimited also backs off
    // but is not "terminal" (it self-heals).
    private val terminalKinds = setOf("authRejected", "quotaExceeded", "badRequest")

    /**
     * Map a thrown sync error to the TS engine's `SyncFailureKind` taxonomy. HTTP
     * errors carry a status; anything else (socket/DNS/timeout) is network-level,
     * which we read as unreachable.
     */
    private class PullCursorCycleException :
        Exception("pull cursor returned to one already visited in this sync")

    private fun classifyError(e: Throwable): ClassifiedFailure {
        if (e is PullCursorCycleException) return ClassifiedFailure("serverError", null, describe(e))
        val status = (e as? RelayClient.RelayException)?.status
            ?: return ClassifiedFailure("unreachable", null, describe(e))
        val kind = when {
            status == 401 || status == 403 -> "authRejected"
            status == 413 -> "quotaExceeded"
            status == 429 -> "rateLimited"
            status >= 500 -> "serverError"
            status >= 400 -> "badRequest"
            else -> "unknown"
        }
        return ClassifiedFailure(kind, status, describe(e))
    }

    /**
     * One status probe per configured relay, in parallel — the `getRelayStatuses`
     * analog. Combines the relay's `/v1/status` storage snapshot with this
     * session's per-relay sync health (lastSyncedAt / lastFailure).
     */
    suspend fun getRelayStatuses(): List<RelayStatus> {
        val (id, bases) = lock.withLock { identity to transports.map { normalizeBase(it.url) } }
        return coroutineScope { bases.map { base -> async { fetchRelayStatus(base, id) } }.awaitAll() }
    }

    /**
     * One relay's status probe: GET /v1/status (auth-gated, per-owner). A 404
     * means the relay is up but this owner has never pushed to it — confirm
     * liveness via the public /health so `reachable`/`version` still report.
     */
    private suspend fun fetchRelayStatus(base: String, identity: Identity?): RelayStatus {
        val health = lock.withLock { relayHealth[base] }
        val bare = RelayStatus(
            url = base,
            reachable = false,
            lastSyncedAt = health?.lastSyncedAt,
            lastFailure = health?.lastFailure,
            reseeding = lock.withLock { base in reseedingRelays },
        )
        if (identity == null) return bare
        val client = RelayTransportFactory.create(base, identity.ownerId, identity.relayAuth)
        return try {
            val status = try {
                client.status()
            } catch (e: RelayClient.RelayException) {
                if (e.status != 404) throw e
                // No account yet — /health still proves liveness and reports the
                // version. A non-2xx /health reads as unreachable (parity with the
                // TS engine, which doesn't record a probe failure for this case).
                return try {
                    val alive = client.health()
                    bare.copy(reachable = alive.ok, version = alive.version)
                } catch (healthError: RelayClient.RelayException) {
                    bare
                }
            }
            // The relay still knows the owner but holds nothing for it while we
            // have pulled from it before: truncated, or restored from an older
            // backup, which the pull 404 can't see because the owner row survived.
            // `events == 0` is required as well as a `headSeq` behind our cursor —
            // stream compaction legitimately lowers `max(seq)` over surviving rows
            // and must not look like data loss.
            val localCursor = lock.withLock { store.getMeta("cursor:$base") }?.toLongOrNull() ?: 0L
            val headSeq = status.account?.headSeq
            if (headSeq != null && headSeq < localCursor && (status.account?.events ?: 0L) == 0L) {
                handleWipedRelay(base, identity)
            }
            bare.copy(
                reachable = true,
                lastFailure = null,
                version = status.server?.version,
                usedBytes = status.account?.usedBytes,
                quotaBytes = status.account?.quotaBytes,
                usedPct = status.account?.usedPct,
                headSeq = status.account?.headSeq,
                streams = status.account?.streams,
                events = status.account?.events,
                reseeding = lock.withLock { base in reseedingRelays },
            )
        } catch (e: Exception) {
            val failure = classifyError(e)
            bare.copy(
                reachable = false,
                lastFailure = RelayFailure(failure.kind, failure.message, isoNow()),
            )
        }
    }

    // ----- Polling ----------------------------------------------------------

    private fun startPolling() {
        lock.withLock {
            if (pollJob != null || transports.isEmpty()) return
            pollJob = scope.launch {
                while (isActive) {
                    delay(lock.withLock { pollIntervalMs })
                    sync()
                }
            }
        }
    }

    private fun stopPolling() {
        lock.withLock {
            pollJob?.cancel()
            pollJob = null
        }
    }

    /** Stop background work (poll loop + scope). Call when discarding the engine. */
    fun close() {
        stopPolling()
        scope.coroutineContext[Job]?.cancel()
        lock.withLock { store.driver?.close() }
    }

    fun getSyncState(): SyncState = mutableSyncState.value

    // ----- Helpers ----------------------------------------------------------

    private fun nextHlc(): String {
        val hlc = clock!!.next()
        persistClock()
        return hlc
    }

    private fun observeHlc(remote: String): Boolean {
        val accepted = clock?.observe(remote) ?: false
        persistClock()
        return accepted
    }

    private fun persistClock() {
        val clk = clock ?: return
        val (millis, counter) = clk.highWater()
        store.setMeta("hlc:time", millis.toString())
        store.setMeta("hlc:counter", counter.toString())
    }

    private fun setSyncState(next: SyncState) { mutableSyncState.value = next }
    private fun setError(message: String) { mutableError.value = message }

    private fun createId(): String = Base64Url.encode(Crypto.randomBytes(16))

    private fun isoNow(): String = Instant.now().toString()

    // JavaScript's `toISOString()` shape, for the snapshot's `exportedAt`.
    private fun isoMillisNow(): String =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC).format(Instant.now())

    private fun valuesOf(pairs: Array<out Pair<String, Any?>>): Map<String, JsonValue> {
        val map = LinkedHashMap<String, JsonValue>()
        for ((key, value) in pairs) map[key] = toJsonValue(value)
        return map
    }

    private fun toJsonValue(value: Any?): JsonValue = when (value) {
        null -> JsonValue.Null
        is JsonValue -> value
        is String -> JsonValue.Str(value)
        is Boolean -> JsonValue.Bool(value)
        is Int -> JsonValue.IntVal(value.toLong())
        is Long -> JsonValue.IntVal(value)
        is Double -> JsonValue.DoubleVal(value)
        is Float -> JsonValue.DoubleVal(value.toDouble())
        else -> JsonValue.Str(value.toString())
    }

    private fun normalizeBase(url: String): String {
        var s = url
        if (s.startsWith("wss://")) s = "https://" + s.removePrefix("wss://")
        else if (s.startsWith("ws://")) s = "http://" + s.removePrefix("ws://")
        return s.trimEnd('/')
    }

    private fun describe(e: Throwable): String = when (e) {
        is RelayClient.RelayException -> "HTTP ${e.status}: ${e.bodyText}"
        else -> e.message ?: e.toString()
    }

    // Must stay the last initializer in the class: every property above is
    // initialised before boot() can observe the engine. See `bootJob`.
    init {
        bootJob.start()
    }
}

/**
 * Wire the platform plumbing once, then build engines — the `createSync(deps)`
 * analog. `val engine = createSync(deps)(schema, config)`.
 */
fun createSync(deps: SyncEngineDeps): (Schema, SyncEngineConfig) -> SyncEngine =
    { schema, config -> SyncEngine(schema, config, deps) }
