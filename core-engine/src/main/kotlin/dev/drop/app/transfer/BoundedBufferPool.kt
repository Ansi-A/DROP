package dev.drop.app.transfer

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bounded pool of reusable ByteArray buffers to prevent GC churn and strictly cap heap memory
 * during multi-gigabyte file transfers.
 */
class BoundedBufferPool(
    val bufferSizeBytes: Int,
    val maxSlots: Int = 2,
) {
    private val lock = Any()
    private val available = ArrayDeque<ByteArray>(maxSlots)
    private val allocated = AtomicInteger(0)

    val allocatedCount: Int get() = allocated.get()

    fun acquire(): ByteArray {
        synchronized(lock) {
            available.pollFirst()?.let { return it }
            check(allocated.get() < maxSlots) {
                "BoundedBufferPool exhausted (maxSlots=$maxSlots)"
            }
            allocated.incrementAndGet()
            return ByteArray(bufferSizeBytes)
        }
    }

    fun release(buffer: ByteArray) {
        if (buffer.size != bufferSizeBytes) return
        synchronized(lock) {
            if (available.size < maxSlots) {
                available.addFirst(buffer)
            }
        }
    }

    inline fun <T> useBuffer(block: (ByteArray) -> T): T {
        val buf = acquire()
        return try {
            block(buf)
        } finally {
            release(buf)
        }
    }
}
