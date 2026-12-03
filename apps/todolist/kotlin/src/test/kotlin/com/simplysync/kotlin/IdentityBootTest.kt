package com.simplysync.kotlin

import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Identity at boot (docs/local-first/sync.md, "Identity at boot"), ported
 * case for case from the TypeScript engine's identity-boot.test.ts, plus the
 * Kotlin mnemonic-profile cases. Every refusal must leave secure storage
 * exactly as it was and make no relay request; every legitimate owner
 * switch, including each crash window, must still boot.
 */
class IdentityBootTest {
    private val schema = Schema(mapOf("note" to mapOf("id" to Column.id("note"), "body" to Column.nonEmptyString)))
    private val name = "boot"
    private val mnemonicKey = "$name:mnemonic"
    private val profileKey = "$name:mnemonicIdentityProfile"
    private val relayUrl = "http://relay.test"
    private val legacyPhrase =
        "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
    private val engines = mutableListOf<SyncEngine>()

    /** Secure storage whose whole contents can be compared before and after. */
    private class MapStorage(seed: Map<String, String> = emptyMap()) : SecureStorage {
        val items = ConcurrentHashMap(seed)
        override fun getItem(key: String): String? = items[key]
        override fun setItem(key: String, value: String) { items[key] = value }
        override fun removeItem(key: String) { items.remove(key) }
        fun dump(): String = items.toSortedMap().toString()
    }

    private class Died : Error("the process died here")

    // A secure storage whose first write of `key` persists (or not) and then
    // the process "dies": `onDeath` runs at that instant, under the engine
    // lock, and nothing after that point in the engine runs.
    private class DyingStorage(seed: Map<String, String>, val key: String, val persist: Boolean = true) : SecureStorage {
        val inner = MapStorage(seed)
        var onDeath: (() -> Unit)? = null
        val died = CompletableDeferred<Unit>()
        private var armed = true
        override fun getItem(key: String) = inner.getItem(key)
        override fun setItem(key: String, value: String) {
            if (armed && key == this.key) {
                armed = false
                if (persist) inner.setItem(key, value)
                onDeath?.invoke()
                died.complete(Unit)
                throw Died()
            }
            inner.setItem(key, value)
        }
        override fun removeItem(key: String) = inner.removeItem(key)
    }

    private val relay = OwnerRelay(relayUrl)
    private val relayCalls = AtomicInteger()

    init {
        // Every relay request goes through a transport created here, so the
        // count of creations bounds the count of requests.
        RelayTransportFactory.create = { base, ownerId, token ->
            relayCalls.incrementAndGet()
            if (base != relayUrl) throw IOException("no route to $base")
            relay.transport(ownerId, token)
        }
    }

    @After
    fun tearDown() {
        engines.forEach { runCatching { it.close() } }
        RelayTransportFactory.reset()
    }

    private fun tempDb(): String = Files.createTempFile("boot", ".db").toFile().also { it.deleteOnExit() }.path

    private inner class Device(
        val storage: SecureStorage = MapStorage(),
        val dbPath: String = tempDb(),
        withRelay: Boolean = false,
        external: String? = null,
        profile: MnemonicIdentityProfile? = null,
    ) {
        val reloads = AtomicInteger()
        val engine = createSync(
            SyncEngineDeps(
                makeDriver = { JdbcSqliteDriver(dbPath) },
                secureStorage = storage,
                reloadApp = { reloads.incrementAndGet() },
            ),
        )(
            schema,
            SyncEngineConfig(
                name = name,
                transports = if (withRelay) listOf(Transport(relayUrl)) else emptyList(),
                syncIntervalMs = 3_600_000,
                externalAppOwner = external?.let { AppOwner("", it, "", null) },
                mnemonicIdentityProfile = profile,
            ),
        ).also { engines += it }

        fun bodies(): List<String> = engine.loadQuery(
            engine.createQuery("select body from \"note\" where \"isDeleted\" = 0 order by body") { it.string("body") },
        )
    }

    private fun <T> withDb(path: String, block: (JdbcSqliteDriver) -> T): T {
        val driver = JdbcSqliteDriver(path)
        try {
            return block(driver)
        } finally {
            driver.close()
        }
    }

    private fun meta(path: String, key: String): String? = withDb(path) { db ->
        (db.select("select value from _sync_meta where key = ?", listOf(SqliteValue.Text(key)))
            .firstOrNull()?.get("value") as? SqliteValue.Text)?.value
    }

    private fun exec(path: String, sql: String, vararg args: String) =
        withDb(path) { it.exec(sql, args.map { a -> SqliteValue.Text(a) }) }

    private fun ownerOf(phrase: String, profile: MnemonicIdentityProfile = MnemonicIdentityProfile.SIMPLYSYNC_V1) =
        IdentityDeriver.derive(phrase, profile).ownerId

    /** A database that belongs to `phrase`'s owner, holding notes. */
    private suspend fun owned(
        phrase: String,
        notes: List<String> = listOf("alpha", "beta"),
        seed: Map<String, String> = emptyMap(),
    ): String {
        val first = Device(MapStorage(mapOf(mnemonicKey to phrase) + seed))
        first.engine.ready()
        for (body in notes) assertTrue(first.engine.insert("note", "body" to body).isOk)
        first.engine.close()
        return first.dbPath
    }

    private suspend fun expectRefused(engine: SyncEngine, kind: InitErrorKind): SyncInitException {
        val caught = try {
            engine.ready()
            null
        } catch (e: SyncInitException) {
            e
        }
        assertNotNull("boot must refuse with $kind", caught)
        assertEquals(kind, caught!!.kind)
        assertEquals(caught, engine.refusal.value)
        assertEquals(caught.message, engine.lastError.value)
        return caught
    }

    private suspend inline fun <reified T : Throwable> throws(block: () -> Unit): T {
        try {
            block()
        } catch (e: Throwable) {
            if (e is T) return e
            throw AssertionError("expected ${T::class.simpleName}, got $e", e)
        }
        fail("expected ${T::class.simpleName}")
        throw IllegalStateException()
    }

    // ----- The decision table ---------------------------------------------

    @Test
    fun rule1NoCredentialAndADatabaseThatNeverHadAnOwnerMintsOne() = runBlocking<Unit> {
        for (seed in listOf(emptyMap(), mapOf(mnemonicKey to ""))) {
            val d = Device(MapStorage(seed))
            d.engine.ready()
            val owner = d.engine.appOwner()!!
            assertEquals(12, owner.mnemonic!!.split(" ").size)
            assertEquals(owner.recoveryKey, d.storage.getItem(mnemonicKey))
            assertEquals(owner.id, meta(d.dbPath, Store.OWNER_KEY))
            d.engine.close()
        }
    }

    @Test
    fun rule2AnUnparseableStoredCredentialRefusesWritesNothingContactsNothing() = runBlocking<Unit> {
        val db = owned(Bip39.generate())
        val storage = MapStorage(mapOf(mnemonicKey to "word ".repeat(11) + "notaword"))
        val before = storage.dump()
        val d = Device(storage, db, withRelay = true)

        val refusal = expectRefused(d.engine, InitErrorKind.INVALID_STORED_CREDENTIAL)
        assertEquals("invalidStoredCredential", refusal.kind.value)
        assertFalse(refusal.message!!.contains("notaword"))
        assertEquals(before, storage.dump())
        assertEquals(0, relayCalls.get())
    }

    @Test
    fun rule3AnInvalidExternalAppOwnerRefusesAndNeverFallsThroughToTheStoredCredential() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val db = owned(phrase)
        val storage = MapStorage(mapOf(mnemonicKey to phrase))
        val before = storage.dump()
        val d = Device(storage, db, withRelay = true, external = "not a phrase")

        val refusal = expectRefused(d.engine, InitErrorKind.INVALID_EXTERNAL_CREDENTIAL)
        assertFalse(refusal.message!!.contains("not a phrase"))
        assertNull(d.engine.appOwner())
        assertEquals(before, storage.dump())
        assertEquals(0, relayCalls.get())
        // No engine-side recovery: only the app can fix what it supplies.
        for (attempt in listOf<suspend () -> Unit>(
            { d.engine.restoreAppOwner(phrase) },
            { d.engine.rekeyAppOwner() },
            { d.engine.resetAppOwner(force = true) },
        )) {
            val e = throws<EngineException> { attempt() }
            assertTrue(e.message!!, e.message!!.contains("externalAppOwner"))
        }
        assertEquals(before, storage.dump())
        // An empty supplied credential is not "none" either.
        Device(MapStorage(), owned(phrase), external = "").let {
            expectRefused(it.engine, InitErrorKind.INVALID_EXTERNAL_CREDENTIAL)
            assertEquals("{}", (it.storage as MapStorage).dump())
        }
    }

    @Test
    fun rule4AMissingCredentialOverADatabaseThatBelongsToAnOwnerRefuses() = runBlocking<Unit> {
        val db = owned(Bip39.generate())
        val storage = MapStorage()
        val d = Device(storage, db, withRelay = true)

        expectRefused(d.engine, InitErrorKind.MISSING_STORED_CREDENTIAL)
        assertEquals("{}", storage.dump())
        assertEquals(0, relayCalls.get())
    }

    @Test
    fun rule4ADatabaseFromBeforeOwnerMarkersCountsAsOwnedWhenItHoldsRows() = runBlocking<Unit> {
        val db = owned(Bip39.generate())
        exec(db, "delete from _sync_meta where key like 'owner:%'")
        val d = Device(MapStorage(), db, withRelay = true)
        expectRefused(d.engine, InitErrorKind.MISSING_STORED_CREDENTIAL)
        assertEquals("{}", (d.storage as MapStorage).dump())
        assertEquals(0, relayCalls.get())
    }

    @Test
    fun rule4ADatabaseFromBeforeOwnerMarkersCountsAsOwnedWhenItHasRelayHistory() = runBlocking<Unit> {
        // Every row purged, but a relay was used: its other devices still hold them.
        val db = owned(Bip39.generate(), notes = emptyList())
        exec(db, "delete from _sync_meta where key like 'owner:%'")
        for (key in listOf("epoch:$relayUrl", "cursor:$relayUrl", Store.RELAY_HISTORY_KEY)) {
            exec(db, "insert into _sync_meta (key, value) values (?, '1')", key)
            val d = Device(MapStorage(), db)
            expectRefused(d.engine, InitErrorKind.MISSING_STORED_CREDENTIAL)
            assertEquals("{}", (d.storage as MapStorage).dump())
            d.engine.close()
            exec(db, "delete from _sync_meta where key = ?", key)
        }
    }

    @Test
    fun rule5AValidStoredCredentialOfADifferentOwnerRefuses() = runBlocking<Unit> {
        val db = owned(Bip39.generate())
        val storage = MapStorage(mapOf(mnemonicKey to Bip39.generate()))
        val before = storage.dump()
        val d = Device(storage, db, withRelay = true)

        expectRefused(d.engine, InitErrorKind.CREDENTIAL_OWNER_MISMATCH)
        assertEquals(before, storage.dump())
        assertEquals(0, relayCalls.get())
    }

    @Test
    fun rule5AValidExternalAppOwnerOfADifferentOwnerRefuses() = runBlocking<Unit> {
        val db = owned(Bip39.generate())
        val storage = MapStorage()
        val d = Device(storage, db, withRelay = true, external = Bip39.generate())

        expectRefused(d.engine, InitErrorKind.CREDENTIAL_OWNER_MISMATCH)
        assertEquals("{}", storage.dump())
        assertEquals(0, relayCalls.get())
    }

    @Test
    fun aRefusalLeavesANonCanonicalSpellingAlone() = runBlocking<Unit> {
        val db = owned(Bip39.generate())
        val other = "  " + Bip39.generate().uppercase() + "  "
        val storage = MapStorage(mapOf(mnemonicKey to other))
        expectRefused(Device(storage, db).engine, InitErrorKind.CREDENTIAL_OWNER_MISMATCH)
        assertEquals(other, storage.getItem(mnemonicKey))
    }

    @Test
    fun anAdoptedCredentialIsRewrittenInItsCanonicalSpelling() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val db = owned(phrase)
        val storage = MapStorage(mapOf(mnemonicKey to "  ${phrase.uppercase()}  "))
        val d = Device(storage, db)
        d.engine.ready()
        assertEquals(ownerOf(phrase), d.engine.appOwner()!!.id)
        assertEquals(phrase, storage.getItem(mnemonicKey))
    }

    /**
     * A Keystore-backed store that is locked (Android Direct Boot before the
     * first unlock): reads of [lockedKeys] throw until [locked] is cleared.
     * Counts every write.
     */
    private class LockableStorage(seed: Map<String, String>, val lockedKeys: Set<String>) : SecureStorage {
        val inner = MapStorage(seed)
        @Volatile var locked = true
        val writes = AtomicInteger()
        override fun getItem(key: String): String? {
            if (locked && key in lockedKeys) throw IllegalStateException("keystore locked")
            return inner.getItem(key)
        }
        override fun setItem(key: String, value: String) { writes.incrementAndGet(); inner.setItem(key, value) }
        override fun removeItem(key: String) { writes.incrementAndGet(); inner.removeItem(key) }
    }

    private suspend fun expectPlainBootFailure(d: Device, storage: LockableStorage) {
        d.engine.ready() // returns: a plain boot failure, not a refusal
        assertNull(d.engine.refusal.value)
        assertEquals("keystore locked", d.engine.lastError.value)
        assertNull(d.engine.appOwner())
        assertEquals(0, storage.writes.get())
        assertEquals(0, relayCalls.get())
        assertFalse(d.engine.insert("note", "body" to "while locked").isOk)
    }

    @Test
    fun aLockedStoreFailsBootWithoutAKindOnAnOwnedDatabaseAndARetryBootsInPlace() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val db = owned(phrase)
        val storage = LockableStorage(mapOf(mnemonicKey to phrase, profileKey to "simplysync-v1"), setOf(mnemonicKey, profileKey))
        val d = Device(storage, db, withRelay = true)
        expectPlainBootFailure(d, storage)
        assertEquals(ownerOf(phrase), meta(db, Store.OWNER_KEY))
        assertEquals(listOf("alpha", "beta"), d.bodies())
        // Still locked: the retry fails the same way, writing nothing.
        assertFalse(d.engine.retryBoot())
        expectPlainBootFailure(d, storage)

        storage.locked = false
        assertTrue(d.engine.retryBoot())
        d.engine.ready()
        assertNull(d.engine.lastError.value)
        assertEquals(ownerOf(phrase), d.engine.appOwner()!!.id)
        assertEquals(listOf("alpha", "beta"), d.bodies())
        assertTrue(d.engine.insert("note", "body" to "gamma").isOk)
        // A second retry after a successful boot changes nothing.
        assertTrue(d.engine.retryBoot())
        assertEquals(listOf("alpha", "beta", "gamma"), d.bodies())
    }

    @Test
    fun aLockedStoreOnAnEmptyDatabaseMintsNothingUntilARetry() = runBlocking<Unit> {
        val storage = LockableStorage(emptyMap(), setOf(mnemonicKey))
        val d = Device(storage, withRelay = true)
        expectPlainBootFailure(d, storage)
        assertNull(storage.inner.getItem(mnemonicKey))
        assertNull(meta(d.dbPath, Store.OWNER_KEY))

        storage.locked = false
        assertTrue(d.engine.retryBoot())
        val owner = d.engine.appOwner()!!
        assertEquals(owner.recoveryKey, storage.inner.getItem(mnemonicKey))
        assertEquals(owner.id, meta(d.dbPath, Store.OWNER_KEY))
    }

    @Test
    fun aThrowingProfileMarkerReadIsAPlainBootFailureToo() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val db = owned(phrase)
        val storage = LockableStorage(mapOf(mnemonicKey to phrase), setOf(profileKey))
        val d = Device(storage, db)
        expectPlainBootFailure(d, storage)
        storage.locked = false
        assertTrue(d.engine.retryBoot())
        assertEquals(ownerOf(phrase), d.engine.appOwner()!!.id)
        assertEquals(listOf("alpha", "beta"), d.bodies())
    }

    @Test
    fun aThrowingRetiringCredentialReadLeavesThePendingCloseAlone() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val retiring = Bip39.generate()
        val db = owned(phrase)
        val retiringKey = "$name:retiringOwner"
        val storage = LockableStorage(
            mapOf(mnemonicKey to phrase, profileKey to "simplysync-v1", retiringKey to retiring),
            setOf(retiringKey),
        )
        val d = Device(storage, db, withRelay = true)
        d.engine.ready()
        assertEquals(ownerOf(phrase), d.engine.appOwner()!!.id)
        d.engine.sync()
        assertTrue(runCatching { d.engine.closePreviousAppOwner() }.isFailure)
        assertEquals(retiring, storage.inner.getItem(retiringKey))
        assertTrue(relay.closeCalls.isEmpty())
    }

    @Test
    fun retryBootIsANoOpOnARefusedOrClosedEngine() = runBlocking<Unit> {
        val db = owned(Bip39.generate())
        val storage = MapStorage(mapOf(mnemonicKey to "garbage"))
        val d = Device(storage, db)
        val refusal = expectRefused(d.engine, InitErrorKind.INVALID_STORED_CREDENTIAL)
        assertEquals(refusal, throws<SyncInitException> { d.engine.retryBoot() })
        d.engine.close()
        val closed = Device(LockableStorage(emptyMap(), setOf(mnemonicKey)))
        closed.engine.ready()
        closed.engine.close()
        assertFalse(closed.engine.retryBoot())
    }

    @Test
    fun upgradeADatabaseWithoutAMarkerBootsItsValidCredentialAndGainsTheMarker() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val db = owned(phrase)
        exec(db, "delete from _sync_meta where key like 'owner:%'")
        val d = Device(MapStorage(mapOf(mnemonicKey to phrase, profileKey to "simplysync-v1")), db)
        d.engine.ready()
        assertEquals(ownerOf(phrase), meta(db, Store.OWNER_KEY))
        assertEquals(listOf("alpha", "beta"), d.bodies())
    }

    // ----- A refused engine -----------------------------------------------

    @Test
    fun aRefusedEngineReadsLocalRowsRefusesWritesExportAndPurgeAndSyncsNothing() = runBlocking<Unit> {
        val db = owned(Bip39.generate())
        exec(db, "update note set isDeleted = 1 where body = 'beta'")
        val d = Device(MapStorage(mapOf(mnemonicKey to "garbage")), db, withRelay = true)
        val refusal = expectRefused(d.engine, InitErrorKind.INVALID_STORED_CREDENTIAL)

        val query = d.engine.createQuery("select body from \"note\" order by body") { it.string("body") }
        assertEquals(listOf("alpha", "beta"), d.engine.getQueryRows(query))
        assertEquals(listOf("alpha", "beta"), d.engine.liveQuery(query).value)
        assertEquals(listOf("alpha"), d.bodies())
        assertNull(d.engine.appOwner())
        assertNull(d.engine.currentOwner)

        val insert = d.engine.insert("note", "body" to "gamma")
        assertFalse(insert.isOk)
        assertTrue(insert.errorMessage!!, insert.errorMessage!!.contains("recovery key"))
        assertEquals(refusal.message, d.engine.batch { insert("note", "body" to "x") }.errorMessage)
        assertFalse(d.engine.deleteMany("note", listOf("x")).isOk)
        assertEquals(0, d.engine.purgeDeleted(olderThanMs = 0))
        assertEquals(refusal, throws<SyncInitException> { d.engine.exportDatabase() })

        d.engine.sync()
        d.engine.setTransports(listOf(Transport(relayUrl)))
        d.engine.sync()
        val statuses = d.engine.getRelayStatuses()
        assertEquals(listOf(relayUrl), statuses.map { it.url })
        assertFalse(statuses.single().reachable)
        assertEquals(emptyList<OwnerCloseResult>(), d.engine.closePreviousAppOwner())
        assertEquals(0, relayCalls.get())
        assertEquals(listOf("alpha", "beta"), d.engine.loadQuery(query))
        // Still refused on a second ask; the error does not wear off.
        throws<SyncInitException> { d.engine.ready() }
    }

    // ----- Recovery ---------------------------------------------------------

    private suspend fun restoringTheDatasOwnPhraseKeepsEveryRow(kind: InitErrorKind, stored: String?) {
        relayCalls.set(0)
        val phrase = Bip39.generate()
        val db = owned(phrase)
        val storage = MapStorage(stored?.let { mapOf(mnemonicKey to it) } ?: emptyMap())
        val d = Device(storage, db)
        expectRefused(d.engine, kind)

        d.engine.restoreAppOwner(phrase)

        assertEquals(1, d.reloads.get())
        assertNull(d.engine.refusal.value)
        assertNull(d.engine.lastError.value)
        d.engine.ready() // returns normally once recovered
        assertEquals(ownerOf(phrase), d.engine.appOwner()!!.id)
        assertEquals(listOf("alpha", "beta"), d.bodies())
        assertTrue(d.engine.insert("note", "body" to "gamma").isOk)
        assertEquals(0, relayCalls.get())
        d.engine.close()

        val again = Device(storage, db)
        again.engine.ready()
        assertEquals(listOf("alpha", "beta", "gamma"), again.bodies())
        again.engine.close()
    }

    @Test
    fun invalidStoredCredentialRestoringTheDatasOwnPhraseKeepsEveryRowAndNeedsNoRelay() = runBlocking<Unit> {
        restoringTheDatasOwnPhraseKeepsEveryRow(InitErrorKind.INVALID_STORED_CREDENTIAL, "garbage")
    }

    @Test
    fun missingStoredCredentialRestoringTheDatasOwnPhraseKeepsEveryRowAndNeedsNoRelay() = runBlocking<Unit> {
        restoringTheDatasOwnPhraseKeepsEveryRow(InitErrorKind.MISSING_STORED_CREDENTIAL, null)
    }

    @Test
    fun credentialOwnerMismatchRestoringTheDatasOwnPhraseKeepsEveryRowAndNeedsNoRelay() = runBlocking<Unit> {
        restoringTheDatasOwnPhraseKeepsEveryRow(InitErrorKind.CREDENTIAL_OWNER_MISMATCH, Bip39.generate())
    }

    @Test
    fun restoringAnotherOwnersPhraseBehavesLikeRestoreVerifiedThenWiped() = runBlocking<Unit> {
        val db = owned(Bip39.generate())
        val storage = MapStorage(mapOf(mnemonicKey to "garbage"))
        val d = Device(storage, db, withRelay = true)
        expectRefused(d.engine, InitErrorKind.INVALID_STORED_CREDENTIAL)
        val before = storage.dump()

        val other = Bip39.generate()
        val e = throws<EngineException> { d.engine.restoreAppOwner(other) }
        assertTrue(e.message!!, e.message!!.contains("No backup found"))
        assertEquals(before, storage.dump())
        assertEquals(listOf("alpha", "beta"), d.bodies())
        assertNotNull(d.engine.refusal.value)

        d.engine.restoreAppOwner(other, force = true)
        assertEquals(ownerOf(other), d.engine.appOwner()!!.id)
        assertEquals(emptyList<String>(), d.bodies())
        assertEquals(ownerOf(other), meta(db, Store.OWNER_KEY))
        assertNull(d.engine.refusal.value)
    }

    @Test
    fun rekeyAppOwnerStartsANewOwnerKeepsTheRowsAndReSeedsThem() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val db = owned(phrase)
        val storage = MapStorage(mapOf(mnemonicKey to "garbage"))
        val d = Device(storage, db, withRelay = true)
        expectRefused(d.engine, InitErrorKind.INVALID_STORED_CREDENTIAL)

        val result = d.engine.rekeyAppOwner()

        assertEquals(ownerOf(phrase), result.previousOwnerId)
        assertEquals(emptyList<OwnerCloseResult>(), result.closed)
        assertNull(storage.getItem("$name:retiringOwner"))
        assertEquals(result.owner.recoveryKey, storage.getItem(mnemonicKey))
        assertEquals(result.owner.id, meta(db, Store.OWNER_KEY))
        assertNull(meta(db, Store.OWNER_REKEYING_KEY))
        assertEquals(listOf("alpha", "beta"), d.bodies())
        assertNull(d.engine.refusal.value)
        d.engine.sync()
        assertEquals(setOf(result.owner.id), synchronized(relay) { relay.owners.keys.toSet() })
        assertEquals(2, relay.eventIds(result.owner.id).size)
        assertTrue(relay.closeCalls.isEmpty())
        d.engine.close()

        val again = Device(storage, db)
        again.engine.ready()
        assertEquals(listOf("alpha", "beta"), again.bodies())
    }

    @Test
    fun rekeyAppOwnerOnAPreMarkerDatabaseReportsNoPreviousOwner() = runBlocking<Unit> {
        val db = owned(Bip39.generate())
        exec(db, "delete from _sync_meta where key like 'owner:%'")
        val d = Device(MapStorage(), db)
        expectRefused(d.engine, InitErrorKind.MISSING_STORED_CREDENTIAL)
        val result = d.engine.rekeyAppOwner(closeOldOwner = true)
        assertNull(result.previousOwnerId)
        assertEquals(emptyList<OwnerCloseResult>(), result.closed)
        assertEquals(listOf("alpha", "beta"), d.bodies())
    }

    @Test
    fun rekeyAppOwnerRefusesTheDatasOwnCredentialAndPointsAtRestore() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val db = owned(phrase)
        val storage = MapStorage(mapOf(mnemonicKey to "garbage"))
        val d = Device(storage, db)
        expectRefused(d.engine, InitErrorKind.INVALID_STORED_CREDENTIAL)
        val before = storage.dump()
        val e = throws<EngineException> { d.engine.rekeyAppOwner(phrase) }
        assertTrue(e.message!!, e.message!!.contains("restoreAppOwner"))
        assertEquals(before, storage.dump())
        assertNotNull(d.engine.refusal.value)
    }

    @Test
    fun resetAppOwnerNeedsForceWhileRefusedThenEmptiesTheDatabase() = runBlocking<Unit> {
        val db = owned(Bip39.generate())
        val storage = MapStorage()
        val d = Device(storage, db, withRelay = true)
        expectRefused(d.engine, InitErrorKind.MISSING_STORED_CREDENTIAL)

        val e = throws<IllegalStateException> { d.engine.resetAppOwner() }
        assertTrue(e.message!!, e.message!!.contains("Nothing was changed"))
        assertEquals("{}", storage.dump())
        assertEquals(0, relayCalls.get())

        d.engine.resetAppOwner(force = true)
        val owner = d.engine.appOwner()!!
        assertEquals(owner.recoveryKey, storage.getItem(mnemonicKey))
        assertEquals(owner.id, meta(db, Store.OWNER_KEY))
        assertEquals(emptyList<String>(), d.bodies())
        assertNull(d.engine.refusal.value)
    }

    private suspend fun backupOf(phrase: String, body: String, passphrase: String? = null): String {
        val source = Device(MapStorage(mapOf(mnemonicKey to phrase)))
        source.engine.ready()
        assertTrue(source.engine.insert("note", "body" to body).isOk)
        return source.engine.exportDatabase(passphrase).also { source.engine.close() }
    }

    @Test
    fun importDatabaseRecoversARefusedEngineFromABackupFile() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val backup = backupOf(phrase, "from backup")

        val db = owned(Bip39.generate())
        val d = Device(MapStorage(mapOf(mnemonicKey to "garbage")), db)
        expectRefused(d.engine, InitErrorKind.INVALID_STORED_CREDENTIAL)
        // A recovery-keyed file needs its secret named: there is no current one.
        val e = throws<EngineException> { d.engine.importDatabase(backup) }
        assertTrue(e.message!!, e.message!!.contains("recovery key"))
        d.engine.importDatabase(backup, recoveryKey = phrase)
        assertEquals(listOf("from backup"), d.bodies())
        assertEquals(ownerOf(phrase), meta(db, Store.OWNER_KEY))
        assertNull(d.engine.refusal.value)
        assertTrue(d.engine.insert("note", "body" to "after").isOk)
    }

    @Test
    fun externalAppOwnerMismatchRekeyAppOwnerMovesTheRowsToTheSuppliedOwner() = runBlocking<Unit> {
        val db = owned(Bip39.generate())
        val supplied = Bip39.generate()
        val storage = MapStorage()
        val d = Device(storage, db, external = supplied)
        expectRefused(d.engine, InitErrorKind.CREDENTIAL_OWNER_MISMATCH)
        throws<EngineException> { d.engine.restoreAppOwner(supplied) }.let {
            assertTrue(it.message!!, it.message!!.contains("externalAppOwner"))
        }
        throws<EngineException> { d.engine.rekeyAppOwner(Bip39.generate()) }.let {
            assertTrue(it.message!!, it.message!!.contains("owner the app supplies"))
        }

        val result = d.engine.rekeyAppOwner()

        assertEquals(ownerOf(supplied), result.owner.id)
        assertEquals(emptyList<OwnerCloseResult>(), result.closed)
        // The credential stays the app's; only this port's profile marker is stored.
        assertNull(storage.getItem(mnemonicKey))
        assertEquals(listOf("alpha", "beta"), d.bodies())
        d.engine.close()
        val again = Device(storage, db, external = supplied)
        again.engine.ready()
        assertEquals(listOf("alpha", "beta"), again.bodies())
    }

    @Test
    fun externalAppOwnerRefusedEngineImportsOnlyTheSuppliedOwnersBackup() = runBlocking<Unit> {
        val supplied = Bip39.generate()
        val theirs = backupOf(Bip39.generate(), "theirs", passphrase = "pw")
        val ours = backupOf(supplied, "ours", passphrase = "pw")
        val db = owned(Bip39.generate())
        val d = Device(MapStorage(), db, external = supplied)
        expectRefused(d.engine, InitErrorKind.CREDENTIAL_OWNER_MISMATCH)
        throws<EngineException> { d.engine.importDatabase(theirs, passphrase = "pw") }
        assertEquals(listOf("alpha", "beta"), d.bodies())
        d.engine.importDatabase(ours, passphrase = "pw")
        assertEquals(listOf("ours"), d.bodies())
        assertEquals(ownerOf(supplied), meta(db, Store.OWNER_KEY))
        assertNull(d.storage.getItem(mnemonicKey))
    }

    // ----- Legitimate owner switches still boot ---------------------------

    @Test
    fun restoreThenReboot() = runBlocking<Unit> {
        val d = Device(withRelay = true)
        d.engine.ready()
        val other = Bip39.generate()
        d.engine.restoreAppOwner(other, force = true)
        d.engine.close()
        val again = Device(d.storage, d.dbPath, withRelay = true)
        again.engine.ready()
        assertEquals(ownerOf(other), again.engine.appOwner()!!.id)
    }

    @Test
    fun resetThenReboot() = runBlocking<Unit> {
        val d = Device()
        d.engine.ready()
        d.engine.resetAppOwner(force = true)
        val owner = d.engine.appOwner()!!.id
        d.engine.close()
        val again = Device(d.storage, d.dbPath)
        again.engine.ready()
        assertEquals(owner, again.engine.appOwner()!!.id)
    }

    @Test
    fun importOfAnotherOwnersBackupThenRebootTheSnapshotCarriesNoMarker() = runBlocking<Unit> {
        val backup = backupOf(Bip39.generate(), "imported", passphrase = "pw")
        val mine = Bip39.generate()
        val storage = MapStorage(mapOf(mnemonicKey to mine))
        val target = Device(storage, owned(mine))
        target.engine.ready()
        target.engine.importDatabase(backup, passphrase = "pw")
        target.engine.close()
        val again = Device(storage, target.dbPath)
        again.engine.ready()
        assertEquals(listOf("imported"), again.bodies())
    }

    @Test
    fun aSnapshotCarryingOwnerKeysCannotMakeTheImportRefuse() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val source = Device(MapStorage(mapOf(mnemonicKey to phrase)))
        source.engine.ready()
        exec(source.dbPath, "insert into _sync_meta (key, value) values ('owner:replacing', 'x')")
        val backup = source.engine.exportDatabase()
        source.engine.close()

        val mine = Bip39.generate()
        val target = Device(MapStorage(mapOf(mnemonicKey to mine)), owned(mine))
        target.engine.ready()
        target.engine.importDatabase(backup, recoveryKey = phrase)
        assertEquals(ownerOf(phrase), meta(target.dbPath, Store.OWNER_KEY))
        assertNull(meta(target.dbPath, Store.OWNER_REPLACING_KEY))

        // And one written by another engine that did not filter them is ignored too.
        val parsed = Store(schema, SyncEngineConfig(name = name)).parseSnapshot(
            """{"exportedAt":"2026-01-01T00:00:00.000Z","format":"${SnapshotCrypto.FORMAT}","meta":""" +
                """{"owner:id":"x","owner:rekeying":"y","cursor:a":"1"},"recoveryKey":"$phrase","tables":{},"version":1}""",
        )
        assertEquals(mapOf("cursor:a" to "1"), parsed.meta)
    }

    @Test
    fun externalAppOwnerSwitchedByTheAppTogetherWithAFreshDatabase() = runBlocking<Unit> {
        Device(external = Bip39.generate()).engine.let { it.ready(); it.close() }
        Device(external = Bip39.generate()).engine.ready()
    }

    @Test
    fun rekeyThenReboot() = runBlocking<Unit> {
        val d = Device()
        d.engine.ready()
        d.engine.insert("note", "body" to "kept")
        val owner = d.engine.rekeyAppOwner(closeOldOwner = false).owner
        d.engine.close()
        val again = Device(d.storage, d.dbPath)
        again.engine.ready()
        assertEquals(owner.id, again.engine.appOwner()!!.id)
        assertEquals(listOf("kept"), again.bodies())
    }

    /** Boot `db` on a storage that dies at its first write of [key], run [switch] until it does. */
    private suspend fun crash(
        db: String,
        seed: Map<String, String>,
        key: String = mnemonicKey,
        persist: Boolean = true,
        refused: InitErrorKind? = null,
        switch: suspend (SyncEngine) -> Unit,
    ): MapStorage {
        val dying = DyingStorage(seed, key, persist)
        val first = Device(dying, db)
        // A dead process writes nothing more: stop the engine at that instant
        // (under its lock), so no background pass carries on under the old
        // identity and writes into the database the reboot then trusts.
        dying.onDeath = { first.engine.close() }
        if (refused != null) expectRefused(first.engine, refused) else first.engine.ready()
        try {
            switch(first.engine)
            fail("the storage was set to die")
        } catch (e: Died) {
            // The process stops here.
        }
        first.engine.close()
        return dying.inner
    }

    @Test
    fun crashWindowRestoreSavedTheCredentialNotTheWipeBootFinishesTheWipe() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val db = owned(phrase)
        val other = Bip39.generate()
        val storage = crash(db, mapOf(mnemonicKey to phrase)) { it.restoreAppOwner(other, force = true) }
        assertEquals(ownerOf(other), meta(db, Store.OWNER_REPLACING_KEY))

        val reboot = Device(storage, db)
        reboot.engine.ready()
        assertEquals(ownerOf(other), reboot.engine.appOwner()!!.id)
        assertEquals(emptyList<String>(), reboot.bodies())
        assertEquals(ownerOf(other), meta(db, Store.OWNER_KEY))
        assertNull(meta(db, Store.OWNER_REPLACING_KEY))
    }

    @Test
    fun crashWindowRestoreStoppedBeforeTheCredentialBootsTheOldOwnerAndDropsTheKey() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val db = owned(phrase)
        val storage = crash(db, mapOf(mnemonicKey to phrase), persist = false) {
            it.restoreAppOwner(Bip39.generate(), force = true)
        }
        val reboot = Device(storage, db)
        reboot.engine.ready()
        assertEquals(ownerOf(phrase), reboot.engine.appOwner()!!.id)
        assertEquals(listOf("alpha", "beta"), reboot.bodies())
        assertNull(meta(db, Store.OWNER_REPLACING_KEY))
    }

    @Test
    fun crashWindowResetSavedTheCredentialNotTheWipeBootFinishesTheWipe() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val db = owned(phrase)
        val storage = crash(db, mapOf(mnemonicKey to phrase)) { it.resetAppOwner(force = true) }

        val reboot = Device(storage, db)
        reboot.engine.ready()
        assertNotEquals(ownerOf(phrase), reboot.engine.appOwner()!!.id)
        assertEquals(emptyList<String>(), reboot.bodies())
    }

    @Test
    fun crashWindowImportSavedTheCredentialNotTheRowsBootsTheBackupsOwnerReImportCompletes() = runBlocking<Unit> {
        val backupPhrase = Bip39.generate()
        val backup = backupOf(backupPhrase, "from backup")
        val phrase = Bip39.generate()
        val db = owned(phrase)
        val storage = crash(db, mapOf(mnemonicKey to phrase)) { it.importDatabase(backup, recoveryKey = backupPhrase) }

        val reboot = Device(storage, db)
        reboot.engine.ready()
        assertEquals(ownerOf(backupPhrase), reboot.engine.appOwner()!!.id)
        // Not the previous owner's rows under the backup's owner.
        assertEquals(emptyList<String>(), reboot.bodies())
        reboot.engine.importDatabase(backup)
        assertEquals(listOf("from backup"), reboot.bodies())
    }

    @Test
    fun crashWindowAReKeyFromARefusedBootSavedTheCredentialBootsTheNewOwnerOverTheKeptRows() = runBlocking<Unit> {
        val db = owned(Bip39.generate())
        val storage = crash(db, mapOf(mnemonicKey to "garbage"), refused = InitErrorKind.INVALID_STORED_CREDENTIAL) {
            it.rekeyAppOwner()
        }

        val reboot = Device(storage, db)
        reboot.engine.ready()
        val owner = reboot.engine.appOwner()!!.id
        assertEquals(ownerOf(storage.getItem(mnemonicKey)!!), owner)
        assertEquals(owner, meta(db, Store.OWNER_KEY))
        assertNull(meta(db, Store.OWNER_REKEYING_KEY))
        assertEquals(listOf("alpha", "beta"), reboot.bodies())
    }

    @Test
    fun crashWindowAReKeyKeepsTheRowsEvenWhenAnAbandonedRestoreNamedTheSameOwner() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val next = Bip39.generate()
        val db = owned(phrase)
        val storage = crash(db, mapOf(mnemonicKey to phrase)) { engine ->
            // What a restore to `next` that never reached its credential write
            // leaves in a session that kept running (a boot would have cleared it).
            exec(db, "insert into _sync_meta (key, value) values ('owner:replacing', ?)", ownerOf(next))
            engine.rekeyAppOwner(next, closeOldOwner = false)
        }
        assertNull(meta(db, Store.OWNER_REPLACING_KEY))

        val reboot = Device(storage, db)
        reboot.engine.ready()
        assertEquals(ownerOf(next), reboot.engine.appOwner()!!.id)
        assertEquals(listOf("alpha", "beta"), reboot.bodies())
    }

    @Test
    fun crashWindowFirstRunSavedTheCredentialNotTheMarkerAdoptsIt() = runBlocking<Unit> {
        val dying = DyingStorage(emptyMap(), mnemonicKey)
        val db = tempDb()
        val first = Device(dying, db)
        dying.onDeath = { first.engine.close() }
        withTimeout(15_000) { dying.died.await() }
        first.engine.close()
        assertNull(meta(db, Store.OWNER_KEY))

        val reboot = Device(dying.inner, db)
        reboot.engine.ready()
        assertEquals(ownerOf(dying.inner.getItem(mnemonicKey)!!), reboot.engine.appOwner()!!.id)
        assertEquals(reboot.engine.appOwner()!!.id, meta(db, Store.OWNER_KEY))
    }

    @Test
    fun aFailedCredentialWriteDuringRestoreLeavesNoSwitchMarkerBehind() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val db = owned(phrase)
        val inner = MapStorage(mapOf(mnemonicKey to phrase, profileKey to "simplysync-v1"))
        val failing = object : SecureStorage by inner {
            override fun setItem(key: String, value: String) {
                if (key == mnemonicKey) throw IllegalStateException("keychain unavailable")
                inner.setItem(key, value)
            }
        }
        val d = Device(failing, db)
        d.engine.ready()
        val e = throws<IllegalStateException> { d.engine.restoreAppOwner(Bip39.generate(), force = true) }
        assertEquals("keychain unavailable", e.message)
        assertNull(meta(db, Store.OWNER_REPLACING_KEY))
        assertEquals(listOf("alpha", "beta"), d.bodies())
        // The same for a re-key and its switch key.
        throws<IllegalStateException> { d.engine.rekeyAppOwner(closeOldOwner = false) }
        assertNull(meta(db, Store.OWNER_REKEYING_KEY))
        assertEquals(ownerOf(phrase), d.engine.appOwner()!!.id)
    }

    // ----- The legacy Evolu mnemonic profile ------------------------------

    /** A database owned by [legacyPhrase]'s owner under the legacy profile. */
    private suspend fun legacyOwned(notes: List<String> = listOf("alpha", "beta")): String =
        owned(legacyPhrase, notes, seed = mapOf(profileKey to "evolu-v1")).also {
            assertEquals(ownerOf(legacyPhrase, MnemonicIdentityProfile.EVOLU_LEGACY_V1), meta(it, Store.OWNER_KEY))
        }

    @Test
    fun aLostProfileMarkerIsNotAMismatchTheDerivationNamingTheOwnerIsAdoptedAndTheMarkerRepaired() = runBlocking<Unit> {
        // No rows, so the unmarked-database ladder would now pick SimplySync.
        val db = legacyOwned(notes = emptyList())
        exec(db, "delete from _sync_meta where key = ?", MNEMONIC_PROFILE_META)
        val storage = MapStorage(mapOf(mnemonicKey to legacyPhrase))
        val d = Device(storage, db)
        d.engine.ready()
        assertEquals(ownerOf(legacyPhrase, MnemonicIdentityProfile.EVOLU_LEGACY_V1), d.engine.appOwner()!!.id)
        assertEquals("evolu-v1", storage.getItem(profileKey))
        assertEquals("evolu-v1", meta(db, MNEMONIC_PROFILE_META))
    }

    @Test
    fun aStaleProfileMarkerIsRepairedEitherWay() = runBlocking<Unit> {
        val legacyDb = legacyOwned()
        val legacyStorage = MapStorage(mapOf(mnemonicKey to legacyPhrase, profileKey to "simplysync-v1"))
        exec(legacyDb, "update _sync_meta set value = 'simplysync-v1' where key = ?", MNEMONIC_PROFILE_META)
        Device(legacyStorage, legacyDb).let {
            it.engine.ready()
            assertEquals(ownerOf(legacyPhrase, MnemonicIdentityProfile.EVOLU_LEGACY_V1), it.engine.appOwner()!!.id)
            assertEquals(listOf("alpha", "beta"), it.bodies())
            assertEquals("evolu-v1", legacyStorage.getItem(profileKey))
            assertEquals("evolu-v1", meta(legacyDb, MNEMONIC_PROFILE_META))
            it.engine.close()
        }

        val phrase = Bip39.generate()
        val db = owned(phrase)
        val storage = MapStorage(mapOf(mnemonicKey to phrase, profileKey to "evolu-v1"))
        Device(storage, db).let {
            it.engine.ready()
            assertEquals(ownerOf(phrase), it.engine.appOwner()!!.id)
            assertEquals("simplysync-v1", storage.getItem(profileKey))
        }
    }

    @Test
    fun aPhraseNamingTheOwnerUnderNeitherProfileIsRefused() = runBlocking<Unit> {
        val db = legacyOwned()
        val storage = MapStorage(mapOf(mnemonicKey to Bip39.generate(), profileKey to "evolu-v1"))
        val before = storage.dump()
        expectRefused(Device(storage, db).engine, InitErrorKind.CREDENTIAL_OWNER_MISMATCH)
        assertEquals(before, storage.dump())
    }

    @Test
    fun anExistingUnmarkedLegacyInstallKeepsBootingAndGainsTheMarker() = runBlocking<Unit> {
        val db = legacyOwned()
        exec(db, "delete from _sync_meta where key like 'owner:%' or key = ?", MNEMONIC_PROFILE_META)
        // The pre-profile Android port stored only the phrase.
        val storage = MapStorage(mapOf(mnemonicKey to legacyPhrase))
        val legacyOwner = ownerOf(legacyPhrase, MnemonicIdentityProfile.EVOLU_LEGACY_V1)
        Device(storage, db).let {
            it.engine.ready()
            assertEquals(legacyOwner, it.engine.appOwner()!!.id)
            assertEquals(legacyOwner, meta(db, Store.OWNER_KEY))
            it.engine.close()
        }
        // Later losing both profile markers no longer depends on the row heuristic.
        storage.removeItem(profileKey)
        exec(db, "delete from _sync_meta where key = ?", MNEMONIC_PROFILE_META)
        exec(db, "delete from note")
        Device(storage, db).let {
            it.engine.ready()
            assertEquals(legacyOwner, it.engine.appOwner()!!.id)
        }
    }

    @Test
    fun aRefusedEngineRestoresALegacyPhraseOfItsOwnDataWithoutARelay() = runBlocking<Unit> {
        val db = legacyOwned()
        val storage = MapStorage(mapOf(mnemonicKey to "garbage", profileKey to "simplysync-v1"))
        val d = Device(storage, db, withRelay = true)
        expectRefused(d.engine, InitErrorKind.INVALID_STORED_CREDENTIAL)
        d.engine.restoreAppOwner(legacyPhrase)
        assertEquals(ownerOf(legacyPhrase, MnemonicIdentityProfile.EVOLU_LEGACY_V1), d.engine.appOwner()!!.id)
        assertEquals(listOf("alpha", "beta"), d.bodies())
        assertEquals("evolu-v1", storage.getItem(profileKey))
        assertEquals(legacyPhrase, storage.getItem(mnemonicKey))
    }

    @Test
    fun aRefusedReKeyDerivesItsPhraseWithTheDatabasesRecordedProfile() = runBlocking<Unit> {
        val db = legacyOwned()
        val d = Device(MapStorage(mapOf(mnemonicKey to "garbage")), db)
        expectRefused(d.engine, InitErrorKind.INVALID_STORED_CREDENTIAL)
        val result = d.engine.rekeyAppOwner()
        assertEquals(ownerOf(legacyPhrase, MnemonicIdentityProfile.EVOLU_LEGACY_V1), result.previousOwnerId)
        assertEquals(
            ownerOf(result.owner.recoveryKey, MnemonicIdentityProfile.EVOLU_LEGACY_V1),
            result.owner.id,
        )
        // And the legacy phrase of the data itself is refused, whatever profile.
        val again = Device(MapStorage(mapOf(mnemonicKey to "garbage")), legacyOwned())
        expectRefused(again.engine, InitErrorKind.INVALID_STORED_CREDENTIAL)
        throws<EngineException> { again.engine.rekeyAppOwner(legacyPhrase) }
    }

    @Test
    fun crashWindowARestoreUnderTheOtherProfileFinishesDespiteTheStaleProfileMarker() = runBlocking<Unit> {
        val phrase = Bip39.generate()
        val db = owned(phrase, seed = mapOf(profileKey to "simplysync-v1"))
        val storage = crash(db, mapOf(mnemonicKey to phrase, profileKey to "simplysync-v1")) {
            it.restoreAppOwner(legacyPhrase, MnemonicIdentityProfile.EVOLU_LEGACY_V1, force = true)
        }
        // The profile marker was never reached.
        assertEquals("simplysync-v1", storage.getItem(profileKey))

        val reboot = Device(storage, db)
        reboot.engine.ready()
        assertEquals(ownerOf(legacyPhrase, MnemonicIdentityProfile.EVOLU_LEGACY_V1), reboot.engine.appOwner()!!.id)
        assertEquals(emptyList<String>(), reboot.bodies())
        assertEquals("evolu-v1", storage.getItem(profileKey))
    }

    @Test
    fun theOwnerMarkerOutranksAConfiguredProfile() = runBlocking<Unit> {
        // The configured profile decides only for a database without a marker;
        // the rows were written under the other derivation of this phrase.
        val db = legacyOwned()
        val storage = MapStorage(mapOf(mnemonicKey to legacyPhrase, profileKey to "evolu-v1"))
        val d = Device(storage, db, profile = MnemonicIdentityProfile.SIMPLYSYNC_V1)
        d.engine.ready()
        assertEquals(ownerOf(legacyPhrase, MnemonicIdentityProfile.EVOLU_LEGACY_V1), d.engine.appOwner()!!.id)
        assertEquals(listOf("alpha", "beta"), d.bodies())
        d.engine.close()
        // A pinned app's minted owner keeps booting under the pin too.
        val pinned = Device(profile = MnemonicIdentityProfile.EVOLU_LEGACY_V1)
        pinned.engine.ready()
        val minted = pinned.engine.appOwner()!!.id
        pinned.engine.close()
        Device(pinned.storage, pinned.dbPath, profile = MnemonicIdentityProfile.EVOLU_LEGACY_V1).let {
            it.engine.ready()
            assertEquals(minted, it.engine.appOwner()!!.id)
        }
    }
}
