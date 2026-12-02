package com.simplysync.kotlin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Talks to the simplysync relay's `/v1/events`, `/v1/owner/close` and
 * `/v1/blobs/:hash` endpoints. The relay only ever sees opaque ciphertext —
 * this client uploads/downloads `SyncEnvelope`s and encrypted blob chunks
 * and authenticates with the owner's `relayAuth` as a bearer token.
 */
/** Public boundary mirrored by app-owned native ports; HTTP construction remains internal. */
interface RelayTransport {
    suspend fun push(events: List<SyncEnvelope>): RelayClient.PushResult
    suspend fun pull(after: String): RelayClient.PullResult
    suspend fun status(): RelayClient.StatusResponse
    suspend fun health(): RelayClient.HealthResponse

    /**
     * POST /v1/owner/close — delete this owner's events and blobs on the relay
     * and refuse it from then on (`410`). Throws [RelayClient.RelayException]
     * on non-2xx. The default throws, so a transport that predates re-keying
     * reports the close as failed and it is retried, never assumed done.
     */
    suspend fun closeOwner(): Unit =
        throw UnsupportedOperationException("This relay transport cannot close an owner.")
}

/**
 * Internal construction seam used by hermetic engine tests. It is deliberately
 * not part of SyncEngineDeps, so existing application constructors and binaries
 * keep the same public surface.
 */
internal object RelayTransportFactory {
    private val defaultFactory: (String, String, String) -> RelayTransport =
        { base, ownerId, relayAuth -> RelayClient(base, ownerId, relayAuth) }

    var create: (String, String, String) -> RelayTransport = defaultFactory

    fun reset() {
        create = defaultFactory
    }
}

class RelayClient(
    baseUrl: String,
    private val ownerId: String,
    private val relayAuth: String,
    private val pullLimit: Int = 500,
    private val client: OkHttpClient = sharedClient,
) : RelayTransport {
    private val base: String = baseUrl.trimEnd('/')

    data class PushResult(val accepted: Int, val duplicate: Int)
    /**
     * `epoch` is the relay database's identity, when the relay reports one. A
     * change under the same URL means the relay was rebuilt and its log is gone.
     */
    data class PullResult(
        val events: List<SyncEnvelope>,
        val nextCursor: String,
        val epoch: String? = null,
    )

    @Serializable
    private data class PushBody(val ownerId: String, val events: List<SyncEnvelope>)

    @Serializable
    private data class PushResponse(val accepted: Int = 0, val duplicate: Int = 0)

    @Serializable
    private data class PullResponse(
        val events: List<SyncEnvelope> = emptyList(),
        val nextCursor: String = "",
        val epoch: String? = null,
    )

    // The /v1/status response shape shared by all reference relays (Bun, Go,
    // Cloudflare). Fields we don't surface (ownerId, createdAt) are ignored.
    @Serializable
    data class StatusServer(val version: String? = null, val serverTime: String? = null)

    @Serializable
    data class StatusAccount(
        val quotaBytes: Long? = null,
        val usedBytes: Long? = null,
        val usedPct: Double? = null,
        val headSeq: Long? = null,
        val streams: Long? = null,
        val events: Long? = null,
    )

    @Serializable
    data class StatusResponse(val server: StatusServer? = null, val account: StatusAccount? = null)

    /** The public `/health` response — liveness + version, no auth. */
    @Serializable
    data class HealthResponse(val ok: Boolean = false, val version: String? = null)

    class RelayException(val status: Int, val bodyText: String) :
        Exception("relay http $status: $bodyText")

    /** POST /v1/events — upload local events. Idempotent: the relay dedupes by (ownerId, eventId). */
    override suspend fun push(events: List<SyncEnvelope>): PushResult = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(PushBody.serializer(), PushBody(ownerId, events))
        val request = Request.Builder()
            .url("$base/v1/events")
            .header("Authorization", "Bearer $relayAuth")
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw RelayException(response.code, body)
            val decoded = json.decodeFromString(PushResponse.serializer(), body)
            PushResult(decoded.accepted, decoded.duplicate)
        }
    }

    /** GET /v1/events?ownerId=&after=&limit= — download events after the cursor. */
    override suspend fun pull(after: String): PullResult = withContext(Dispatchers.IO) {
        val url = "$base/v1/events".toHttpUrl().newBuilder()
            .addQueryParameter("ownerId", ownerId)
            .addQueryParameter("after", after)
            .addQueryParameter("limit", pullLimit.toString())
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $relayAuth")
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw RelayException(response.code, body)
            val decoded = json.decodeFromString(PullResponse.serializer(), body)
            PullResult(decoded.events, decoded.nextCursor, decoded.epoch)
        }
    }

    /**
     * GET /v1/status?ownerId= — this owner's storage snapshot on the relay
     * (auth-gated). Throws [RelayException] on non-2xx; a 404 means the relay is
     * up but this owner has never pushed to it.
     */
    override suspend fun status(): StatusResponse = withContext(Dispatchers.IO) {
        val url = "$base/v1/status".toHttpUrl().newBuilder()
            .addQueryParameter("ownerId", ownerId)
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $relayAuth")
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw RelayException(response.code, body)
            json.decodeFromString(StatusResponse.serializer(), body)
        }
    }

    /** GET /health — public liveness + version probe. Throws [RelayException] on non-2xx. */
    override suspend fun health(): HealthResponse = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("$base/health").get().build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw RelayException(response.code, body)
            json.decodeFromString(HealthResponse.serializer(), body)
        }
    }

    override suspend fun closeOwner(): Unit = withContext(Dispatchers.IO) {
        val payload = json.encodeToString(CloseBody.serializer(), CloseBody(ownerId))
        val request = Request.Builder()
            .url("$base/v1/owner/close")
            .header("Authorization", "Bearer $relayAuth")
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw RelayException(response.code, body)
        }
    }

    /** HEAD /v1/blobs/:hash — whether the relay already holds this chunk. */
    suspend fun hasBlob(hash: String): Boolean = withContext(Dispatchers.IO) {
        client.newCall(blobRequest(hash).head().build()).execute().use { response ->
            if (response.code == 404) return@withContext false
            if (!response.isSuccessful) throw RelayException(response.code, "")
            true
        }
    }

    /**
     * PUT /v1/blobs/:hash — upload one stored chunk (`nonce ‖ ciphertext`). The
     * relay recomputes the hash and dedupes, so re-uploading is harmless.
     */
    suspend fun putBlob(hash: String, bytes: ByteArray): Unit = withContext(Dispatchers.IO) {
        val request = blobRequest(hash).put(bytes.toRequestBody(OCTET_MEDIA)).build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw RelayException(response.code, body)
        }
    }

    /** GET /v1/blobs/:hash — the stored chunk bytes, or null when the relay has none. */
    suspend fun getBlob(hash: String): ByteArray? = withContext(Dispatchers.IO) {
        client.newCall(blobRequest(hash).get().build()).execute().use { response ->
            if (response.code == 404) return@withContext null
            if (!response.isSuccessful) throw RelayException(response.code, response.body?.string().orEmpty())
            response.body?.bytes() ?: ByteArray(0)
        }
    }

    private fun blobRequest(hash: String): Request.Builder {
        val url = "$base/v1/blobs".toHttpUrl().newBuilder()
            .addPathSegment(hash)
            .addQueryParameter("ownerId", ownerId)
            .build()
        return Request.Builder().url(url).header("Authorization", "Bearer $relayAuth")
    }

    @Serializable
    private data class CloseBody(val ownerId: String)

    companion object {
        private val OCTET_MEDIA = "application/octet-stream".toMediaType()
        private val JSON_MEDIA = "application/json".toMediaType()
        private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
        val sharedClient: OkHttpClient by lazy { OkHttpClient() }
    }
}
