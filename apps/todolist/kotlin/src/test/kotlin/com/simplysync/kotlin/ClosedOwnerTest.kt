package com.simplysync.kotlin

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * A relay answers `410` for an owner closed by `POST /v1/owner/close` (a
 * re-key retired it). Parity with the TypeScript engine: restore says the
 * phrase was retired instead of "no backup found", and sync reports a
 * terminal `badRequest` failure carrying status 410 rather than re-uploading.
 */
class ClosedOwnerTest {
    private val schema = Schema(mapOf("note" to mapOf("id" to Column.id("note"), "body" to Column.string)))

    private object ClosedRelay : RelayTransport {
        private fun gone(): Nothing = throw RelayClient.RelayException(410, """{"error":"Owner closed"}""")
        override suspend fun push(events: List<SyncEnvelope>): RelayClient.PushResult = gone()
        override suspend fun pull(after: String): RelayClient.PullResult = gone()
        override suspend fun status(): RelayClient.StatusResponse = gone()
        override suspend fun health() = RelayClient.HealthResponse(ok = true)
    }

    @After
    fun resetFactory() = RelayTransportFactory.reset()

    private fun engine(name: String) = createSync(
        SyncEngineDeps(makeDriver = { JdbcSqliteDriver(":memory:") }, secureStorage = InMemorySecureStorage()),
    )(schema, SyncEngineConfig(name = name, transports = listOf(Transport("http://relay.test"))))

    @Test
    fun restoringAClosedOwnerSaysItWasRetired() = runBlocking {
        RelayTransportFactory.create = { _, _, _ -> ClosedRelay }
        val engine = engine("closed-restore")
        try {
            engine.ready()
            val before = engine.appOwner()!!.id
            try {
                engine.restoreAppOwner(Bip39.generate())
                fail("a retired phrase must not be adopted")
            } catch (e: EngineException) {
                assertEquals(410, e.status)
                assertTrue(e.message!!, e.message!!.contains("retired"))
            }
            assertEquals("nothing changed", before, engine.appOwner()!!.id)
        } finally {
            engine.close()
        }
    }

    @Test
    fun syncingAClosedOwnerIsATerminal410() = runBlocking {
        RelayTransportFactory.create = { _, _, _ -> ClosedRelay }
        val engine = engine("closed-sync")
        try {
            engine.ready()
            engine.insert("note", "body" to "written after the close")
            engine.sync()
            assertEquals(
                SyncState.NotSynced("HTTP 410: {\"error\":\"Owner closed\"}", terminal = true, status = 410),
                engine.getSyncState(),
            )
            assertEquals("badRequest", engine.getRelayStatuses().single().lastFailure?.kind)
        } finally {
            engine.close()
        }
    }
}
