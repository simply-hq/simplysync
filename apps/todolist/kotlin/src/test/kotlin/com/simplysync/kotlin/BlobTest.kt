package com.simplysync.kotlin

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BlobTest {
    // Encrypted by @simplysync/protocol's encryptBlob (chunkSize 4) — the same
    // vector as the Swift BlobTests: Kotlin must verify and decrypt TS chunks
    // byte for byte, so the AAD, nonce layout and hashes agree across ports.
    @Test
    fun decryptsABlobEncryptedByTypeScript() {
        val identity = IdentityDeriver.derive("sf1_AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA")
        val manifest = Json.decodeFromString(
            BlobManifest.serializer(),
            """{"version":1,"ownerId":"xWDXbzuCnTq90fEC-tDaxA","blobId":"blob-vector","mimeType":"text/plain","byteSize":11,"chunkSize":4,"chunks":[{"hash":"In9OUdcMMvE_cLPtTSwgS6DeENjaZOWCr5-A89mz8Vc","size":32,"plaintextSize":4},{"hash":"Y15UTzAJiHWq3bSR23CANhMWNIg81mHUDeOMvTbj8C4","size":32,"plaintextSize":4},{"hash":"NpMqVXFbEKfbvzMf4lu0pR2SzjXz53KHYf5o_7DlRwI","size":31,"plaintextSize":3}],"sha256":"1AnSdpuu8Af02LWytGiFQ0tGlW_smN5UNgrZzQjLIAQ","createdAt":"2026-10-30T00:00:00.000Z"}""",
        )
        val chunks = listOf(
            "OgGr3zIiru0RXZIYz_IDzs42GskOBtJ2qI78WUDaFy4",
            "b457qHoIZtdGxYEy39ezrN0Phe_ngzLFv9cefOyLYv8",
            "tOiAMqC5KsevxMgzt53phwf7Mp2ige4EJlhBMMQ8xA",
        ).map { Base64Url.decode(it)!! }
        val data = Blob.decrypt(identity, manifest, chunks)
        assertEquals("hello blob!", String(data, Charsets.UTF_8))
        // One chunk on its own, as a streaming reader would fetch it.
        assertEquals("ob!", String(Blob.decryptChunk(identity, manifest, 2, chunks[2]), Charsets.UTF_8))
    }

    @Test
    fun roundTripsAndRejectsTamperingAndOtherOwners() {
        val identity = IdentityDeriver.derive(IdentityDeriver.createRecoveryKey())
        val data = Crypto.randomBytes(700_000)
        val blob = Blob.encrypt(identity, data, "image/png")
        assertEquals(3, blob.manifest.chunks.size) // ceil(700000 / 262144)
        assertEquals(Blob.DEFAULT_CHUNK_BYTES + 12 + 16, blob.manifest.chunks[0].size)
        assertEquals(blob.manifest.chunks.map { it.hash }, blob.chunks.map { it.hash })
        assertArrayEquals(data, Blob.decrypt(identity, blob.manifest, blob.chunks.map { it.bytes }))
        // The manifest survives a JSON round trip, the way it travels as a row.
        val manifest = Json.decodeFromString(
            BlobManifest.serializer(),
            Json.encodeToString(BlobManifest.serializer(), blob.manifest),
        )
        assertEquals(blob.manifest, manifest)

        val tampered = blob.chunks.map { it.bytes.copyOf() }
        tampered[1][20] = (tampered[1][20].toInt() xor 1).toByte()
        expectReason(BlobException.Reason.CHUNK_HASH_MISMATCH) {
            Blob.decrypt(identity, blob.manifest, tampered)
        }
        expectReason(BlobException.Reason.CHUNK_COUNT_MISMATCH) {
            Blob.decrypt(identity, blob.manifest, blob.chunks.dropLast(1).map { it.bytes })
        }

        val other = IdentityDeriver.derive(IdentityDeriver.createRecoveryKey())
        expectReason(BlobException.Reason.OWNER_MISMATCH) {
            Blob.decrypt(other, blob.manifest, blob.chunks.map { it.bytes })
        }
        // Relabelling the manifest for the other owner does not help: every
        // chunk's AAD names the owner it was sealed for, so GCM refuses it.
        try {
            Blob.decrypt(other, blob.manifest.copy(ownerId = other.ownerId), blob.chunks.map { it.bytes })
            fail("a chunk sealed for another owner must not decrypt")
        } catch (e: javax.crypto.AEADBadTagException) {
            // expected
        }
    }

    @Test
    fun relayClientSpeaksTheBlobEndpoints() = runBlocking {
        val stored = ConcurrentHashMap<String, ByteArray>()
        val seen = ConcurrentHashMap<String, String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.readBytes()
            val path = exchange.requestURI.path
            val key = "${exchange.requestMethod} $path"
            seen[key] = "${exchange.requestURI.query}|${exchange.requestHeaders.getFirst("Authorization")}"
            val hash = path.removePrefix("/v1/blobs/")
            val (code, out) = when {
                exchange.requestMethod == "PUT" -> { stored[hash] = body; 200 to """{"stored":true}""".toByteArray() }
                exchange.requestMethod == "HEAD" -> (if (stored.containsKey(hash)) 200 else 404) to ByteArray(0)
                exchange.requestMethod == "GET" -> stored[hash]?.let { 200 to it } ?: (404 to ByteArray(0))
                else -> 500 to ByteArray(0)
            }
            exchange.sendResponseHeaders(code, if (exchange.requestMethod == "HEAD" || out.isEmpty()) -1 else out.size.toLong())
            exchange.responseBody.use { if (exchange.requestMethod != "HEAD") it.write(out) }
        }
        server.start()
        try {
            val identity = IdentityDeriver.derive(IdentityDeriver.createRecoveryKey())
            val client = RelayClient("http://127.0.0.1:${server.address.port}/", identity.ownerId, identity.relayAuth)
            val blob = Blob.encrypt(identity, "picture".toByteArray(), "image/png")
            val chunk = blob.chunks.single()

            assertFalse(client.hasBlob(chunk.hash))
            assertNull(client.getBlob(chunk.hash))
            client.putBlob(chunk.hash, chunk.bytes)
            assertTrue(client.hasBlob(chunk.hash))
            val fetched = client.getBlob(chunk.hash)!!
            assertEquals("picture", String(Blob.decrypt(identity, blob.manifest, listOf(fetched))))
            assertEquals(
                "ownerId=${identity.ownerId}|Bearer ${identity.relayAuth}",
                seen["PUT /v1/blobs/${chunk.hash}"],
            )
        } finally {
            server.stop(0)
        }
    }

    private fun expectReason(reason: BlobException.Reason, body: () -> Unit) {
        try {
            body()
            fail("expected $reason")
        } catch (e: BlobException) {
            assertEquals(reason, e.reason)
        }
    }
}
