package com.simplysync.kotlin

import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Parity with the TypeScript engine's rekey-owner.test.ts: move the local data
 * to a new owner, re-seed every relay under it, and close the old owner. The
 * relay here is owner-aware (TOFU auth, owner-mismatch refusal, close -> 410)
 * because that is the behaviour re-key depends on.
 */
class RekeyOwnerTest {
    private val schema = Schema(mapOf("note" to mapOf("id" to Column.id("note"), "body" to Column.nonEmptyString)))
    private val name = "rekey"
    private val mnemonicKey = "$name:mnemonic"
    private val retiringKey = "$name:retiringOwner"

    data class Note(val id: String, val body: String, val updatedAt: String, val isDeleted: Long)

    private class OwnerRelay(val url: String) {
        class Owner(val token: String) {
            val events = mutableListOf<SyncEnvelope>()
            var closed = false
        }

        val owners = HashMap<String, Owner>()
        val closeCalls = CopyOnWriteArrayList<String>()
        val mismatchedPushes = CopyOnWriteArrayList<String>()
        @Volatile var offline = false
        // When set, the next pull waits on it — an in-flight request.
        @Volatile var pullGate: CompletableDeferred<Unit>? = null
        val pullBlocked = CompletableDeferred<Unit>()

        fun owner(id: String): Owner? = synchronized(this) { owners[id] }
        fun eventIds(id: String): List<String> = synchronized(this) { owners[id]?.events?.map { it.eventId }.orEmpty() }

        private fun gone(): Nothing = throw RelayClient.RelayException(410, """{"error":"Owner closed"}""")
        private fun unknown(): Nothing = throw RelayClient.RelayException(404, """{"error":"Unknown owner"}""")

        fun transport(ownerId: String, token: String): RelayTransport = object : RelayTransport {
            // Offline first, then TOFU auth, like the reference relays.
            private fun gate(): Owner? {
                if (offline) throw IOException("relay offline")
                val owner = owners[ownerId]
                if (owner != null && owner.token != token) throw RelayClient.RelayException(401, "Unauthorized")
                return owner
            }

            override suspend fun push(events: List<SyncEnvelope>): RelayClient.PushResult = synchronized(this@OwnerRelay) {
                val owner = gate()
                if (owner?.closed == true) gone()
                if (events.any { it.ownerId != ownerId }) {
                    mismatchedPushes += ownerId
                    throw RelayClient.RelayException(400, """{"error":"Event owner mismatch"}""")
                }
                val target = owner ?: Owner(token).also { owners[ownerId] = it }
                for (e in events) if (target.events.none { it.eventId == e.eventId }) target.events += e
                RelayClient.PushResult(events.size, 0)
            }

            override suspend fun pull(after: String): RelayClient.PullResult {
                pullGate?.let { gate ->
                    pullGate = null
                    pullBlocked.complete(Unit)
                    gate.await()
                }
                return synchronized(this@OwnerRelay) {
                    val owner = gate() ?: unknown()
                    if (owner.closed) gone()
                    val from = after.toIntOrNull() ?: 0
                    val slice = owner.events.drop(from)
                    RelayClient.PullResult(slice, (from + slice.size).toString())
                }
            }

            override suspend fun status(): RelayClient.StatusResponse = synchronized(this@OwnerRelay) {
                val owner = gate() ?: unknown()
                if (owner.closed) gone()
                RelayClient.StatusResponse(account = RelayClient.StatusAccount(events = owner.events.size.toLong()))
            }

            override suspend fun health() = RelayClient.HealthResponse(ok = true)

            override suspend fun closeOwner(): Unit = synchronized(this@OwnerRelay) {
                val owner = gate()
                closeCalls += ownerId
                if (owner == null) unknown()
                owner.events.clear()
                owner.closed = true
            }
        }
    }

    private class Died : Error("the process died here")

    // A secure storage that "dies" on its first write of `key`: `persist` says
    // whether the value lands first. Nothing after that point in the engine
    // runs, as with a killed process; the test then reboots on the same files.
    private class DyingStorage(seed: Map<String, String>, val key: String, val persist: Boolean) : SecureStorage {
        val inner = InMemorySecureStorage(seed)
        private var armed = true
        override fun getItem(key: String) = inner.getItem(key)
        override fun setItem(key: String, value: String) {
            if (armed && key == this.key) {
                armed = false
                if (persist) inner.setItem(key, value)
                throw Died()
            }
            inner.setItem(key, value)
        }
        override fun removeItem(key: String) = inner.removeItem(key)
    }

    private inner class Device(
        relays: List<OwnerRelay>,
        val storage: SecureStorage = InMemorySecureStorage(),
        val dbPath: String = Files.createTempFile("rekey", ".db").toFile().also { it.deleteOnExit() }.path,
        externalAppOwner: AppOwner? = null,
    ) {
        val engine = createSync(SyncEngineDeps(makeDriver = { JdbcSqliteDriver(dbPath) }, secureStorage = storage))(
            schema,
            SyncEngineConfig(
                name = name,
                transports = relays.map { Transport(it.url) },
                syncIntervalMs = 3_600_000,
                externalAppOwner = externalAppOwner,
            ),
        )

        fun notes(): List<Note> = engine.loadQuery(
            engine.createQuery("select id, body, updatedAt, isDeleted from \"note\" order by id") {
                Note(it.string("id"), it.string("body"), it.string("updatedAt"), it.long("isDeleted"))
            },
        )
    }

    private fun network(vararg relays: OwnerRelay) {
        RelayTransportFactory.create = { base, ownerId, token ->
            (relays.firstOrNull { it.url == base } ?: throw IOException("no route to $base")).transport(ownerId, token)
        }
    }

    @After
    fun resetFactory() = RelayTransportFactory.reset()

    /** A device with two live notes and one tombstone, all pushed. */
    private suspend fun seeded(relays: List<OwnerRelay>, storage: SecureStorage = InMemorySecureStorage()): Device {
        val d = Device(relays, storage)
        d.engine.ready()
        d.engine.insert("note", "body" to "alpha")
        d.engine.insert("note", "body" to "beta")
        val gone = d.engine.insert("note", "body" to "gone").id!!
        d.engine.delete("note", gone)
        d.engine.sync()
        return d
    }

    private suspend fun until(check: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000
        while (System.nanoTime() < deadline) {
            if (check()) return
            delay(5)
        }
        throw AssertionError("condition never held")
    }

    private fun closed(vararg urls: String) = urls.map { OwnerCloseResult(it, OwnerCloseResult.Outcome.CLOSED) }

    @Test
    fun keepsRowsAndTombstonesReSeedsTheNewOwnerAndClosesTheOldOne() = runBlocking {
        val relay = OwnerRelay("http://relay.test")
        network(relay)
        val d = seeded(listOf(relay))
        try {
            val before = d.notes()
            val oldOwner = d.engine.appOwner()!!
            assertTrue(relay.eventIds(oldOwner.id).isNotEmpty())

            val result = d.engine.rekeyAppOwner()

            assertEquals(oldOwner.id, result.previousOwnerId)
            assertNotEquals(oldOwner.id, result.owner.id)
            assertEquals(12, result.owner.mnemonic!!.split(" ").size)
            assertEquals(result.owner, d.engine.appOwner())
            assertEquals(result.owner.recoveryKey, d.storage.getItem(mnemonicKey))
            assertEquals(before, d.notes())
            assertEquals(1, before.count { it.isDeleted == 1L })

            // Exactly one event per current row under the new owner, sealed with
            // the new owner's key.
            val fresh = IdentityDeriver.derive(result.owner.recoveryKey)
            assertEquals(before.map { it.updatedAt }.sorted(), relay.eventIds(result.owner.id).sorted())
            for (e in relay.owner(result.owner.id)!!.events) {
                val payload = Envelope.decrypt(fresh, e)
                val row = before.first { it.id == payload.rowId }
                assertEquals(JsonValue.IntVal(row.isDeleted), payload.value["isDeleted"])
            }

            assertEquals(closed(relay.url), result.closed)
            assertTrue(relay.owner(oldOwner.id)!!.closed)
            assertTrue(relay.eventIds(oldOwner.id).isEmpty())
            assertNull(d.storage.getItem(retiringKey))
            assertTrue(relay.mismatchedPushes.isEmpty())
        } finally {
            d.engine.close()
        }
    }

    @Test
    fun aSecondDeviceRestoringTheNewPhraseConvergesAndAnOldPhraseDeviceGets410() = runBlocking {
        val relay = OwnerRelay("http://relay.test")
        network(relay)
        val a = seeded(listOf(relay))
        val stale = Device(listOf(relay), InMemorySecureStorage(mapOf(mnemonicKey to a.engine.appOwner()!!.recoveryKey)))
        val b = Device(listOf(relay))
        try {
            stale.engine.ready()
            stale.engine.sync()
            assertEquals(3, stale.notes().size)

            val owner = a.engine.rekeyAppOwner().owner

            stale.engine.sync()
            val state = stale.engine.getSyncState() as SyncState.NotSynced
            assertTrue(state.terminal)
            assertEquals(410, state.status)
            // And restoring the old phrase anywhere says it was retired.
            try {
                b.engine.ready()
                b.engine.restoreAppOwner(stale.engine.appOwner()!!.recoveryKey)
                fail("a retired phrase must not be adopted")
            } catch (e: EngineException) {
                assertEquals(410, e.status)
            }

            b.engine.restoreAppOwner(owner.recoveryKey)
            b.engine.sync()
            assertEquals(owner.id, b.engine.appOwner()!!.id)
            assertEquals(a.notes(), b.notes())

            // Edits keep flowing between the two re-keyed devices.
            b.engine.insert("note", "body" to "after rekey")
            b.engine.sync()
            a.engine.sync()
            assertTrue(a.notes().any { it.body == "after rekey" })
        } finally {
            for (d in listOf(a, b, stale)) d.engine.close()
        }
    }

    @Test
    fun anotherDeviceKeepsItsUnsentEditByReKeyingToTheSameNewPhrase() = runBlocking {
        val relay = OwnerRelay("http://relay.test")
        network(relay)
        val a = seeded(listOf(relay))
        val other = Device(listOf(relay), InMemorySecureStorage(mapOf(mnemonicKey to a.engine.appOwner()!!.recoveryKey)))
        try {
            other.engine.ready()
            other.engine.sync()
            // Edited while A re-keys and closes the old owner: it can never reach it.
            relay.offline = true
            other.engine.insert("note", "body" to "made during the re-key")
            other.engine.sync()
            relay.offline = false
            val owner = a.engine.rekeyAppOwner().owner

            val joined = other.engine.rekeyAppOwner(owner.recoveryKey)

            assertEquals(owner.id, joined.owner.id)
            assertEquals(closed(relay.url), joined.closed)
            a.engine.sync()
            assertEquals(a.notes(), other.notes())
            assertTrue(a.notes().any { it.body == "made during the re-key" })
        } finally {
            a.engine.close()
            other.engine.close()
        }
    }

    @Test
    fun unsentChangesMadeOfflineReachTheNewOwner() = runBlocking {
        val relay = OwnerRelay("http://relay.test")
        network(relay)
        val d = seeded(listOf(relay))
        try {
            val oldId = d.engine.appOwner()!!.id
            relay.offline = true
            d.engine.insert("note", "body" to "never pushed")
            val alpha = d.notes().first { it.body == "alpha" }
            d.engine.update("note", "id" to alpha.id, "body" to "edited offline")
            d.engine.sync()
            relay.offline = false

            val owner = d.engine.rekeyAppOwner().owner

            val rows = d.notes()
            assertTrue(rows.map { it.body }.containsAll(listOf("never pushed", "edited offline")))
            assertEquals(rows.map { it.updatedAt }.sorted(), relay.eventIds(owner.id).sorted())
            assertTrue(relay.owner(oldId)!!.closed)
        } finally {
            d.engine.close()
        }
    }

    @Test
    fun anUnreachableRelayLeavesItsClosePendingWithoutBlockingTheSwitch() = runBlocking {
        val up = OwnerRelay("http://up.test")
        val down = OwnerRelay("http://down.test")
        network(up, down)
        val d = seeded(listOf(up, down))
        try {
            val oldOwner = d.engine.appOwner()!!
            val before = d.notes()
            down.offline = true

            val result = d.engine.rekeyAppOwner()

            assertEquals(result.owner.id, d.engine.appOwner()!!.id)
            assertEquals(before, d.notes())
            assertEquals(
                listOf(
                    OwnerCloseResult(up.url, OwnerCloseResult.Outcome.CLOSED),
                    OwnerCloseResult(down.url, OwnerCloseResult.Outcome.PENDING),
                ),
                result.closed,
            )
            // The down relay's old copy is untouched, and the credential needed
            // to close it is kept.
            assertFalse(down.owner(oldOwner.id)!!.closed)
            assertEquals(oldOwner.recoveryKey, d.storage.getItem(retiringKey))
            // One slot: a second re-key must not overwrite the pending close.
            try {
                d.engine.rekeyAppOwner()
                fail("a re-key while a close is pending must be refused")
            } catch (e: EngineException) {
                assertTrue(e.message!!, e.message!!.contains("earlier re-key"))
            }
            assertEquals(result.owner.id, d.engine.appOwner()!!.id)

            down.offline = false
            assertEquals(closed(up.url, down.url), d.engine.closePreviousAppOwner())
            assertEquals(before.size, down.eventIds(result.owner.id).size)
            assertTrue(down.owner(oldOwner.id)!!.closed)
            assertNull(d.storage.getItem(retiringKey))
            assertEquals(emptyList<OwnerCloseResult>(), d.engine.closePreviousAppOwner())
        } finally {
            d.engine.close()
        }
    }

    @Test
    fun eventsForTablesThisBuildDoesNotKnowAreCarriedToTheNewOwner() = runBlocking {
        val relay = OwnerRelay("http://relay.test")
        network(relay)
        val d = seeded(listOf(relay))
        try {
            val oldOwner = d.engine.appOwner()!!
            // A newer app version on another device wrote to a table this build lacks.
            val eventId = Hlc.make("newer-device", System.currentTimeMillis(), 0)
            val event = Envelope.encrypt(
                IdentityDeriver.derive(oldOwner.recoveryKey), eventId, "newer-device", "2026-12-01T00:00:00.000Z",
                SyncPayload(1, "attachment", "upsert", "a1", eventId, mapOf("id" to JsonValue.Str("a1"))),
            )
            synchronized(relay) { relay.owner(oldOwner.id)!!.events += event }
            d.engine.sync()

            val owner = d.engine.rekeyAppOwner().owner

            val carried = relay.owner(owner.id)!!.events.first { it.eventId == eventId }
            assertEquals("attachment", Envelope.decrypt(IdentityDeriver.derive(owner.recoveryKey), carried).table)
            // Carrying it moved the clock past it, so a later write still pushes.
            d.engine.insert("note", "body" to "after the carry")
            d.engine.sync()
            assertEquals(d.notes().size + 1, relay.eventIds(owner.id).size)
        } finally {
            d.engine.close()
        }
    }

    @Test
    fun closeOldOwnerFalseReKeysWithoutClosingAnything() = runBlocking {
        val relay = OwnerRelay("http://relay.test")
        network(relay)
        val d = seeded(listOf(relay))
        try {
            val oldId = d.engine.appOwner()!!.id

            val result = d.engine.rekeyAppOwner(closeOldOwner = false)
            d.engine.sync()

            assertEquals(emptyList<OwnerCloseResult>(), result.closed)
            assertTrue(relay.closeCalls.isEmpty())
            assertFalse(relay.owner(oldId)!!.closed)
            assertEquals(3, relay.eventIds(result.owner.id).size)
            assertNull(d.storage.getItem(retiringKey))
        } finally {
            d.engine.close()
        }
    }

    /**
     * Another device of the old owner may still hold the deleted row and join
     * the new owner keeping it, so the tombstone must stay.
     */
    @Test
    fun aSyncedDatabaseStillRefusesTombstonePurgeAfterAReKey() = runBlocking {
        val relay = OwnerRelay("http://relay.test")
        network(relay)
        val d = seeded(listOf(relay))
        try {
            d.engine.setTransports(emptyList())

            d.engine.rekeyAppOwner(closeOldOwner = false)
            assertEquals(0, d.engine.purgeDeleted(olderThanMs = 0))
            // A second re-key finds only the marker and keeps it.
            d.engine.rekeyAppOwner(closeOldOwner = false)
            assertEquals(0, d.engine.purgeDeleted(olderThanMs = 0))
            assertEquals(1, d.notes().count { it.isDeleted == 1L })
        } finally {
            d.engine.close()
        }
    }

    @Test
    fun aDatabaseThatNeverSyncedStillPurgesAfterAReKey() = runBlocking {
        val d = Device(emptyList())
        try {
            d.engine.ready()
            val gone = d.engine.insert("note", "body" to "gone").id!!
            d.engine.delete("note", gone)

            d.engine.rekeyAppOwner(closeOldOwner = false)

            assertEquals(1, d.engine.purgeDeleted(olderThanMs = 0))
            assertEquals(emptyList<Note>(), d.notes())
        } finally {
            d.engine.close()
        }
    }

    @Test
    fun refusesWithoutChangingAnything() = runBlocking {
        val relay = OwnerRelay("http://relay.test")
        network(relay)
        val d = seeded(listOf(relay))
        try {
            val current = d.engine.appOwner()!!
            for ((key, message) in listOf(current.recoveryKey to "current recovery key", "not a phrase" to "Invalid recovery key")) {
                try {
                    d.engine.rekeyAppOwner(key)
                    fail("expected a refusal for $key")
                } catch (e: EngineException) {
                    assertTrue(e.message!!, e.message!!.contains(message))
                }
            }
            assertEquals(current, d.engine.appOwner())
            assertTrue(relay.closeCalls.isEmpty())
            assertNull(d.storage.getItem(retiringKey))

            // A supplied phrase is adopted as-is.
            val chosen = Bip39.generate()
            val owner = d.engine.rekeyAppOwner(chosen).owner
            assertEquals(IdentityDeriver.derive(chosen).recoveryKey, owner.recoveryKey)
        } finally {
            d.engine.close()
        }

        // An app-supplied owner is the app's to re-key: the next boot would
        // read its credential, not the one stored here.
        val external = IdentityDeriver.derive(Bip39.generate())
        val app = Device(
            listOf(relay),
            externalAppOwner = AppOwner(external.ownerId, external.recoveryKey, external.relayAuth, external.mnemonic),
        )
        try {
            app.engine.ready()
            try {
                app.engine.rekeyAppOwner()
                fail("an externally supplied owner must be refused")
            } catch (e: EngineException) {
                assertTrue(e.message!!, e.message!!.contains("externalAppOwner"))
            }
            assertEquals(external.ownerId, app.engine.appOwner()!!.id)
        } finally {
            app.engine.close()
        }
    }

    @Test
    fun aLegacyEvoluOwnerMovesToANewPhraseOnTheSameProfile() = runBlocking {
        val relay = OwnerRelay("http://relay.test")
        network(relay)
        val phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"
        val legacy = IdentityDeriver.derive(phrase, MnemonicIdentityProfile.EVOLU_LEGACY_V1)
        val storage = InMemorySecureStorage(
            mapOf(mnemonicKey to phrase, "$name:mnemonicIdentityProfile" to MnemonicIdentityProfile.EVOLU_LEGACY_V1.storageValue),
        )
        val d = seeded(listOf(relay), storage)
        try {
            assertEquals(legacy.ownerId, d.engine.appOwner()!!.id)
            // Moving to an sf1_ key would leave no way to derive the old phrase
            // for its close.
            try {
                d.engine.rekeyAppOwner(IdentityDeriver.createRecoveryKey())
                fail("legacy phrase -> sf1_ key must be refused while closing")
            } catch (e: EngineException) {
                assertTrue(e.message!!, e.message!!.contains("legacy"))
            }

            val result = d.engine.rekeyAppOwner()

            assertEquals(
                IdentityDeriver.derive(result.owner.recoveryKey, MnemonicIdentityProfile.EVOLU_LEGACY_V1).ownerId,
                result.owner.id,
            )
            assertEquals(closed(relay.url), result.closed)
            assertTrue(relay.owner(legacy.ownerId)!!.closed)
            assertEquals(3, relay.eventIds(result.owner.id).size)
        } finally {
            d.engine.close()
        }
        // The stored profile marker still derives the new phrase to the same owner.
        val reboot = Device(listOf(relay), storage, d.dbPath)
        try {
            assertEquals(d.engine.currentOwner!!.id, reboot.engine.appOwner()!!.id)
        } finally {
            reboot.engine.close()
        }
    }

    @Test
    fun aPassInFlightUnderTheOldOwnerWritesNothingForTheNewOne() = runBlocking {
        val first = OwnerRelay("http://first.test")
        val second = OwnerRelay("http://second.test")
        network(first, second)
        val d = seeded(listOf(first, second))
        try {
            val oldId = d.engine.appOwner()!!.id
            val gate = CompletableDeferred<Unit>()
            first.pullGate = gate
            val pass = async { d.engine.sync() }
            first.pullBlocked.await()
            // The swap happens while that pass waits on the old owner's pull;
            // the close then waits for it behind the pass it queues.
            val rekey = async { d.engine.rekeyAppOwner() }
            until { d.engine.currentOwner?.id != oldId }
            gate.complete(Unit)
            pass.await()
            val result = rekey.await()

            assertTrue("no new-owner envelope went out under the old credential", first.mismatchedPushes.isEmpty())
            assertTrue(second.mismatchedPushes.isEmpty())
            assertEquals(closed(first.url, second.url), result.closed)
            val rows = d.notes().map { it.updatedAt }.sorted()
            assertEquals(rows, first.eventIds(result.owner.id).sorted())
            assertEquals(rows, second.eventIds(result.owner.id).sorted())
            assertTrue(d.engine.getSyncState() is SyncState.Synced)
        } finally {
            d.engine.close()
        }
    }

    // ----- Crash points --------------------------------------------------------
    // Each test lets the process die at one step, then boots a fresh engine on
    // the same database file and secure storage.

    private class Crash(val relay: OwnerRelay, val oldOwner: AppOwner, val before: List<Note>, val reboot: Device, val storage: SecureStorage)

    private suspend fun crashAt(key: String, persist: Boolean): Crash {
        val relay = OwnerRelay("http://relay.test")
        network(relay)
        val dying = DyingStorage(mapOf(mnemonicKey to Bip39.generate()), key, persist)
        val first = seeded(listOf(relay), dying)
        val oldOwner = first.engine.appOwner()!!
        // One edit sealed under the old owner but never delivered, so the outbox
        // holds an envelope no relay would accept for the new owner.
        relay.offline = true
        first.engine.insert("note", "body" to "sealed, unsent")
        first.engine.sync()
        relay.offline = false
        val before = first.notes()
        try {
            first.engine.rekeyAppOwner()
            fail("the storage was set to die")
        } catch (e: Died) {
            // The process stops here.
        }
        first.engine.close()
        val reboot = Device(listOf(relay), dying.inner, first.dbPath)
        reboot.engine.ready()
        return Crash(relay, oldOwner, before, reboot, dying.inner)
    }

    @Test
    fun crashAfterTheRetiringCredentialIsStoredBootsAsTheOldOwnerAndClosesNothing() = runBlocking {
        val c = crashAt(retiringKey, persist = true)
        try {
            assertEquals(c.oldOwner.id, c.reboot.engine.appOwner()!!.id)
            assertEquals(c.before, c.reboot.notes())
            until { c.storage.getItem(retiringKey) == null }
            assertTrue(c.relay.closeCalls.isEmpty())
        } finally {
            c.reboot.engine.close()
        }
    }

    @Test
    fun crashAfterTheDeliveryStateIsResetBootsAsTheOldOwnerAndReSeedsIt() = runBlocking {
        val c = crashAt(mnemonicKey, persist = false)
        try {
            assertEquals(c.oldOwner.id, c.reboot.engine.appOwner()!!.id)
            assertEquals(c.before, c.reboot.notes())
            c.reboot.engine.sync()
            until { c.storage.getItem(retiringKey) == null }
            // Re-seeded under the old owner (deduped by event id), nothing closed,
            // and the edit whose sealed envelope was discarded is rebuilt.
            val ids = c.relay.eventIds(c.oldOwner.id)
            assertEquals(ids.size, ids.toSet().size)
            assertTrue(ids.containsAll(c.before.map { it.updatedAt }))
            assertFalse(c.relay.owner(c.oldOwner.id)!!.closed)
            assertTrue(c.relay.closeCalls.isEmpty())
            assertTrue(c.reboot.engine.getSyncState() is SyncState.Synced)
        } finally {
            c.reboot.engine.close()
        }
    }

    @Test
    fun crashAfterTheNewCredentialIsStoredBootsAsTheNewOwnerReSeedsItAndFinishesTheClose() = runBlocking {
        val c = crashAt(mnemonicKey, persist = true)
        try {
            val owner = c.reboot.engine.appOwner()!!
            assertNotEquals(c.oldOwner.id, owner.id)
            assertEquals(c.before, c.reboot.notes())
            assertTrue(c.before.any { it.body == "sealed, unsent" })
            until { c.storage.getItem(retiringKey) == null }
            assertTrue(c.reboot.engine.getSyncState() is SyncState.Synced)
            assertEquals(c.before.map { it.updatedAt }.sorted(), c.relay.eventIds(owner.id).sorted())
            assertTrue(c.relay.owner(c.oldOwner.id)!!.closed)
            assertTrue(c.relay.mismatchedPushes.isEmpty())
        } finally {
            c.reboot.engine.close()
        }
    }

    @Test
    fun crashAfterTheCloseBeforeTheCredentialIsForgottenRetriesIdempotently() = runBlocking {
        val relay = OwnerRelay("http://relay.test")
        network(relay)
        val inner = InMemorySecureStorage(mapOf(mnemonicKey to Bip39.generate()))
        val storage = object : SecureStorage by inner {
            override fun removeItem(key: String) {
                if (key == retiringKey) throw Died()
                inner.removeItem(key)
            }
        }
        val first = seeded(listOf(relay), storage)
        val oldId = first.engine.appOwner()!!.id
        try {
            first.engine.rekeyAppOwner()
            fail("the storage was set to die")
        } catch (e: Died) {
            // The process stops here.
        }
        first.engine.close()
        assertTrue(relay.owner(oldId)!!.closed)

        val reboot = Device(listOf(relay), inner, first.dbPath)
        try {
            reboot.engine.ready()
            until { inner.getItem(retiringKey) == null }
            assertEquals(listOf(oldId, oldId), relay.closeCalls.toList())
        } finally {
            reboot.engine.close()
        }
    }

    @Test
    fun relayClientPostsTheOwnerClose() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = String(exchange.requestBody.readBytes())
            requests += "${exchange.requestMethod} ${exchange.requestURI.path} " +
                "${exchange.requestHeaders.getFirst("Authorization")} $body"
            val closedAlready = requests.size > 1
            val out = (if (closedAlready) """{"error":"Owner closed"}""" else """{"closed":true,"deletedEvents":3,"deletedBlobs":0}""").toByteArray()
            exchange.sendResponseHeaders(if (closedAlready) 410 else 200, out.size.toLong())
            exchange.responseBody.use { it.write(out) }
        }
        server.start()
        try {
            val identity = IdentityDeriver.derive(Bip39.generate())
            val client = RelayClient("http://127.0.0.1:${server.address.port}", identity.ownerId, identity.relayAuth)
            client.closeOwner()
            assertEquals(
                "POST /v1/owner/close Bearer ${identity.relayAuth} {\"ownerId\":\"${identity.ownerId}\"}",
                requests.single(),
            )
            try {
                client.closeOwner()
                fail("a closed owner answers 410")
            } catch (e: RelayClient.RelayException) {
                assertEquals(410, e.status)
            }
        } finally {
            server.stop(0)
        }
    }
}
