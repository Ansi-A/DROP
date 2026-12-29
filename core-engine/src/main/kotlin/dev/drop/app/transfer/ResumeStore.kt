package dev.drop.app.transfer

import dev.drop.protocol.ChunkHasher
import dev.drop.protocol.ProtocolConstants
import dev.drop.protocol.ResumeState
import dev.drop.protocol.ResumeStateCodec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * Lightweight file-backed binary checkpoint store for transfer resume state and per-chunk
 * SHA-256 digests (zero SQLite/Room). Storing per-chunk digests allows the receiver to
 * re-verify on-disk `.drop.part` bytes on resume so deleted, truncated, or modified partial
 * files can NEVER cause silent data corruption.
 */
class ResumeStore(
    private val directory: File,
) {
    init {
        directory.mkdirs()
        pruneStaleCheckpoints()
    }

    /** Deletes abandoned `.resume`, `.digests`, `.uris`, and `.tmp` files older than [maxAgeMs] (default 7 days). */
    fun pruneStaleCheckpoints(maxAgeMs: Long = 7L * 24 * 60 * 60 * 1000) {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        directory.listFiles()?.forEach { f ->
            val isCheckpoint = f.name.endsWith(".resume") ||
                f.name.endsWith(".digests") ||
                f.name.endsWith(".uris") ||
                f.name.endsWith(".tmp")
            if (f.isFile && isCheckpoint && f.lastModified() < cutoff) {
                runCatching { f.delete() }
            }
        }
    }

    fun load(transferId: ByteArray): ResumeState? {
        val file = stateFile(transferId)
        if (!file.exists()) return null
        return runCatching { ResumeStateCodec.decode(file.readBytes()) }.getOrNull()
    }

    fun save(state: ResumeState) {
        directory.mkdirs()
        atomicWrite(stateFile(state.transferId), ResumeStateCodec.encode(state))
    }

    fun loadChunkDigests(transferId: ByteArray): MutableMap<Long, ByteArray> {
        val file = digestsFile(transferId)
        if (!file.exists()) return HashMap()
        return runCatching {
            val inp = DataInputStream(ByteArrayInputStream(file.readBytes()))
            val count = inp.readInt()
            if (count < 0 || count > 2_000_000) return@runCatching HashMap()
            val map = HashMap<Long, ByteArray>(count.coerceAtMost(4096))
            repeat(count) {
                val key = inp.readLong()
                val sha = ByteArray(ProtocolConstants.SHA256_BYTES)
                inp.readFully(sha)
                map[key] = sha
            }
            map
        }.getOrElse { HashMap() }
    }

    fun saveChunkDigests(transferId: ByteArray, digests: Map<Long, ByteArray>) {
        if (digests.isEmpty()) return
        directory.mkdirs()
        val baos = ByteArrayOutputStream(4 + digests.size * (8 + ProtocolConstants.SHA256_BYTES))
        val out = DataOutputStream(baos)
        out.writeInt(digests.size)
        for ((key, sha) in digests) {
            if (sha.size == ProtocolConstants.SHA256_BYTES) {
                out.writeLong(key)
                out.write(sha)
            }
        }
        atomicWrite(digestsFile(transferId), baos.toByteArray())
    }

    fun loadPendingUris(transferId: ByteArray): MutableMap<Int, String> {
        val file = pendingUrisFile(transferId)
        if (!file.exists()) return HashMap()
        return runCatching {
            val inp = DataInputStream(ByteArrayInputStream(file.readBytes()))
            val count = inp.readInt()
            if (count < 0 || count > 100_000) return@runCatching HashMap()
            val map = HashMap<Int, String>(count.coerceAtMost(256))
            repeat(count) {
                val fileIndex = inp.readInt()
                val uri = inp.readUTF()
                if (uri.isNotBlank()) map[fileIndex] = uri
            }
            map
        }.getOrElse { HashMap() }
    }

    fun savePendingUris(transferId: ByteArray, uris: Map<Int, String>) {
        if (uris.isEmpty()) {
            pendingUrisFile(transferId).delete()
            return
        }
        directory.mkdirs()
        val baos = ByteArrayOutputStream(64 + uris.size * 64)
        val out = DataOutputStream(baos)
        out.writeInt(uris.size)
        for ((fileIndex, uri) in uris) {
            out.writeInt(fileIndex)
            out.writeUTF(uri)
        }
        atomicWrite(pendingUrisFile(transferId), baos.toByteArray())
    }

    fun delete(transferId: ByteArray) {
        stateFile(transferId).delete()
        digestsFile(transferId).delete()
        pendingUrisFile(transferId).delete()
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val tmp = File(directory, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            tmp.delete()
        }
    }

    private fun stateFile(transferId: ByteArray): File =
        File(directory, "${ChunkHasher.toHex(transferId)}.resume")

    private fun digestsFile(transferId: ByteArray): File =
        File(directory, "${ChunkHasher.toHex(transferId)}.digests")

    private fun pendingUrisFile(transferId: ByteArray): File =
        File(directory, "${ChunkHasher.toHex(transferId)}.uris")
}
