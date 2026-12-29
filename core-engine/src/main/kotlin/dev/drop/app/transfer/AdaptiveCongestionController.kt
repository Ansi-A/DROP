package dev.drop.app.transfer

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Cross-platform AIMD (Additive-Increase / Multiplicative-Decrease) real-time congestion
 * controller for DROP's multi-lane TLS engine (Android, Windows, Linux, macOS).
 *
 * Instead of trusting static reported Wi-Fi PHY Mbps (which lies on congested campus/hostel
 * routers), it measures actual chunk ACK round-trip time (EWMA RTT) and loss/retry signals:
 * - Fast, clean links (EWMA RTT < 150ms): ramps up active lanes toward [maxLanes] to saturate
 *   5 GHz Wi-Fi, Ethernet, and USB-C.
 * - Overloaded / congested Wi-Fi (EWMA RTT > 450ms or retries/drops): backs off active helper
 *   lanes (`4 -> 2 -> 1`) to eliminate TCP bufferbloat and keep steady throughput without drops.
 * - When congestion clears: smoothly probes back up (+1 lane) to reclaim full speed.
 */
class AdaptiveCongestionController(
    val maxLanes: Int,
    initialLanes: Int = maxLanes.coerceAtMost(2).coerceAtLeast(1),
) {
    private val safeMax = maxLanes.coerceAtLeast(1)
    private val laneBudget = AtomicInteger(initialLanes.coerceIn(1, safeMax))
    private val ewmaRttMs = AtomicLong(0L)
    private val cleanStreak = AtomicInteger(0)
    private val congested = AtomicBoolean(false)
    private val lock = Any()

    val activeLaneBudget: Int get() = laneBudget.get()
    val currentEwmaRttMs: Long get() = ewmaRttMs.get()
    val isCongested: Boolean get() = congested.get()

    /** Lane 0 is always active so progress never stalls; helper lanes obey [activeLaneBudget]. */
    fun isLaneAllowed(laneId: Int): Boolean = laneId == 0 || laneId < laneBudget.get()

    /** Called when a chunk ACK returns OK with measured round-trip time in milliseconds. */
    fun onChunkAck(rttMs: Long, bytes: Int = 0) {
        val clampedRtt = rttMs.coerceIn(1L, 30_000L)
        synchronized(lock) {
            val prev = ewmaRttMs.get()
            val updated = if (prev == 0L) clampedRtt else ((prev * 7L + clampedRtt * 3L) / 10L)
            ewmaRttMs.set(updated)

            when {
                updated >= HIGH_RTT_MS -> {
                    // Clear congestion signal: multiplicative backoff to relieve router bufferbloat
                    cleanStreak.set(0)
                    congested.set(true)
                    val next = (laneBudget.get() / 2).coerceAtLeast(1)
                    laneBudget.set(next)
                }
                updated <= FAST_RTT_MS -> {
                    congested.set(false)
                    val streak = cleanStreak.incrementAndGet()
                    if (streak >= RAMP_UP_STREAK && laneBudget.get() < safeMax) {
                        laneBudget.incrementAndGet()
                        cleanStreak.set(0)
                    }
                }
                else -> {
                    // Moderate latency (150–450ms): hold steady, slowly clear congested flag
                    if (updated < RECOVERY_RTT_MS) {
                        congested.set(false)
                    }
                }
            }
        }
    }

    /** Called on chunk hash-mismatch retry or helper-lane socket drop. */
    fun onCongestionSignal() {
        synchronized(lock) {
            cleanStreak.set(0)
            congested.set(true)
            val next = (laneBudget.get() / 2).coerceAtLeast(1)
            laneBudget.set(next)
        }
    }

    fun modeSummary(): String {
        val lanes = laneBudget.get()
        return when {
            congested.get() -> "Adaptive ${lanes}L · Congested Wi-Fi Backoff"
            lanes >= safeMax && safeMax > 1 -> "Adaptive ${lanes}L · Full Speed"
            else -> "Adaptive ${lanes}L · Probing"
        }
    }

    companion object {
        const val FAST_RTT_MS = 150L
        const val RECOVERY_RTT_MS = 280L
        const val HIGH_RTT_MS = 450L
        const val RAMP_UP_STREAK = 4
    }
}
