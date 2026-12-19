package dev.drop.app.transfer

import dev.drop.protocol.ChunkHasher
import dev.drop.protocol.ResumeState
import dev.drop.protocol.ResumeStateCodec
import java.io.File

/**
 * Lightweight file-backed binary checkpoint store for transfer resume state (zero SQLite/Room).
 */
class ResumeStore(
    private val directory: File,
) {
    init {
        directory.mkdirs()
        pruneStaleCheckpoints()
    }

    /** Deletes abandoned `.resume` / `.tmp` checkpoints older than [maxAgeMs] (default 7 days). */
    fun pruneStaleCheckpoints(maxAgeMs: Long = 7L * 24 * 60 * 60 * 1000) {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        directory.listFiles()?.forEach { f ->
            if (f.isFile && (f.name.endsWith(".resume") || f.name.endsWith(".tmp")) && f.lastModified() < cutoff) {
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
        val target = stateFile(state.transferId)
        val tmp = File(directory, "${target.name}.tmp")
        tmp.writeBytes(ResumeStateCodec.encode(state))
        if (!tmp.renameTo(target)) {
            target.writeBytes(tmp.readBytes())
            tmp.delete()
        }
    }

    fun delete(transferId: ByteArray) {
        stateFile(transferId).delete()
    }

    private fun stateFile(transferId: ByteArray): File =
        File(directory, "${ChunkHasher.toHex(transferId)}.resume")
}
