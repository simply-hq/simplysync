package com.simplysync.kotlin

import java.time.Instant
import kotlinx.serialization.Serializable

/** One encrypted chunk in a blob manifest — mirrors `BlobChunkRef`. */
@Serializable
data class BlobChunkRef(
    /** base64url SHA-256 of the stored bytes (`nonce ‖ ciphertext`): the relay key. */
    val hash: String,
    val size: Int,
    val plaintextSize: Int,
)

/**
 * The small syncable record describing a blob — mirrors `BlobManifest` in
 * @simplysync/protocol field for field, so manifests cross ports as JSON.
 */
@Serializable
data class BlobManifest(
    val version: Int,
    val ownerId: String,
    val blobId: String,
    val mimeType: String,
    val byteSize: Long,
    val chunkSize: Int,
    val chunks: List<BlobChunkRef>,
    /** base64url SHA-256 of the whole plaintext. */
    val sha256: String,
    val createdAt: String,
)

/** One stored chunk to upload: `PUT /v1/blobs/<hash>` with [bytes] as the body. */
class EncryptedBlobChunk(val hash: String, val bytes: ByteArray)

/** A manifest plus the stored chunk bytes to upload — mirrors `EncryptedBlob`. */
class EncryptedBlob(val manifest: BlobManifest, val chunks: List<EncryptedBlobChunk>)

class BlobException(val reason: Reason) : Exception(reason.name) {
    enum class Reason {
        BAD_CHUNK_SIZE, OWNER_MISMATCH, NO_CHUNK, CHUNK_HASH_MISMATCH,
        CHUNK_COUNT_MISMATCH, SIZE_MISMATCH, INTEGRITY,
    }
}

/**
 * Port of `encryptBlob` / `decryptBlobChunk` / `decryptBlob`. Each chunk is
 * AES-GCM sealed with AAD `canonicalJson({v:1, ownerId, blobId, index})` and
 * stored as `nonce ‖ ciphertext‖tag`, content-addressed by its SHA-256. Kit
 * level and caller-managed, as in TypeScript and Swift: the engine neither
 * stores manifests nor uploads or caches chunks.
 */
object Blob {
    const val DEFAULT_CHUNK_BYTES = 256 * 1024
    private const val NONCE_BYTES = 12

    fun encrypt(
        identity: Identity,
        data: ByteArray,
        mimeType: String,
        chunkSize: Int = DEFAULT_CHUNK_BYTES,
        blobId: String? = null,
        createdAt: String? = null,
    ): EncryptedBlob {
        if (chunkSize <= 0) throw BlobException(BlobException.Reason.BAD_CHUNK_SIZE)
        val id = blobId ?: Base64Url.encode(Crypto.randomBytes(16))
        val chunks = ArrayList<EncryptedBlobChunk>()
        val refs = ArrayList<BlobChunkRef>()
        var offset = 0
        while (offset < data.size) {
            val plaintext = data.copyOfRange(offset, minOf(offset + chunkSize, data.size))
            val nonce = Crypto.randomBytes(NONCE_BYTES)
            val stored = nonce + Crypto.aesGcmSeal(
                identity.dataKey, nonce, plaintext, aad(identity.ownerId, id, chunks.size),
            )
            val hash = Base64Url.encode(Crypto.sha256(stored))
            chunks += EncryptedBlobChunk(hash, stored)
            refs += BlobChunkRef(hash, stored.size, plaintext.size)
            offset += chunkSize
        }
        val manifest = BlobManifest(
            version = 1,
            ownerId = identity.ownerId,
            blobId = id,
            mimeType = mimeType,
            byteSize = data.size.toLong(),
            chunkSize = chunkSize,
            chunks = refs,
            sha256 = Base64Url.encode(Crypto.sha256(data)),
            createdAt = createdAt ?: Instant.now().toString(),
        )
        return EncryptedBlob(manifest, chunks)
    }

    /** One stored chunk, hash-verified before decrypting — for streaming reads. */
    fun decryptChunk(identity: Identity, manifest: BlobManifest, index: Int, stored: ByteArray): ByteArray {
        if (manifest.ownerId != identity.ownerId) throw BlobException(BlobException.Reason.OWNER_MISMATCH)
        val ref = manifest.chunks.getOrNull(index) ?: throw BlobException(BlobException.Reason.NO_CHUNK)
        if (Base64Url.encode(Crypto.sha256(stored)) != ref.hash) {
            throw BlobException(BlobException.Reason.CHUNK_HASH_MISMATCH)
        }
        return Crypto.aesGcmOpen(
            identity.dataKey,
            stored.copyOfRange(0, NONCE_BYTES),
            stored.copyOfRange(NONCE_BYTES, stored.size),
            aad(manifest.ownerId, manifest.blobId, index),
        )
    }

    /** The whole blob from its stored chunks in manifest order. */
    fun decrypt(identity: Identity, manifest: BlobManifest, stored: List<ByteArray>): ByteArray {
        if (stored.size != manifest.chunks.size) throw BlobException(BlobException.Reason.CHUNK_COUNT_MISMATCH)
        val out = java.io.ByteArrayOutputStream()
        stored.forEachIndexed { index, chunk -> out.write(decryptChunk(identity, manifest, index, chunk)) }
        val data = out.toByteArray()
        if (data.size.toLong() != manifest.byteSize) throw BlobException(BlobException.Reason.SIZE_MISMATCH)
        if (Base64Url.encode(Crypto.sha256(data)) != manifest.sha256) {
            throw BlobException(BlobException.Reason.INTEGRITY)
        }
        return data
    }

    private fun aad(ownerId: String, blobId: String, index: Int): ByteArray = JsonValue.Obj(
        mapOf(
            "v" to JsonValue.IntVal(1),
            "ownerId" to JsonValue.Str(ownerId),
            "blobId" to JsonValue.Str(blobId),
            "index" to JsonValue.IntVal(index.toLong()),
        ),
    ).canonicalData()
}
