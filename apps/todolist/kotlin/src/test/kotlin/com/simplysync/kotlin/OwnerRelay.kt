package com.simplysync.kotlin

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred

/**
 * An owner-aware in-memory relay shared by the re-key and snapshot tests:
 * TOFU auth, owner-mismatch refusal and close -> 410, as the reference relays
 * behave, because re-seeding a new or re-keyed owner depends on all three.
 */
internal class OwnerRelay(val url: String) {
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
    // When set, the next push lands but its response waits on it.
    @Volatile var pushGate: CompletableDeferred<Unit>? = null
    val pushBlocked = CompletableDeferred<Unit>()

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

        override suspend fun push(events: List<SyncEnvelope>): RelayClient.PushResult {
            val result = synchronized(this@OwnerRelay) {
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
            pushGate?.let { gate ->
                pushGate = null
                pushBlocked.complete(Unit)
                gate.await()
            }
            return result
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
