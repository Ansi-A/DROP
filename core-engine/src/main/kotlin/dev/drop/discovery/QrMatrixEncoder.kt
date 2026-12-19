package dev.drop.discovery

import java.nio.charset.StandardCharsets

/**
 * Ultra-lightweight pure-Kotlin ISO/IEC 18004 QR Code encoder (Byte mode, ECC Level L,
 * Versions 1..6 — up to 134 UTF-8 bytes) with zero external dependencies.
 */
object QrMatrixEncoder {

    data class QrMatrix(val size: Int, val modules: BooleanArray) {
        fun get(x: Int, y: Int): Boolean = modules[y * size + x]
    }

    // Version table for ECC Level L (single block for V1..V2, 1..2 blocks for V3..V6)
    private data class VersionSpec(
        val version: Int,
        val totalCodewords: Int,
        val eccPerBlock: Int,
        val numBlocks: Int,
        val alignCenters: IntArray,
    )

    private val SPECS = arrayOf(
        VersionSpec(1, 26, 7, 1, intArrayOf()),
        VersionSpec(2, 44, 10, 1, intArrayOf(6, 18)),
        VersionSpec(3, 70, 15, 1, intArrayOf(6, 22)),
        VersionSpec(4, 100, 20, 1, intArrayOf(6, 26)),
        VersionSpec(5, 134, 26, 1, intArrayOf(6, 30)),
        VersionSpec(6, 172, 18, 2, intArrayOf(6, 34)),
        VersionSpec(7, 196, 20, 2, intArrayOf(6, 22, 38)),
        VersionSpec(8, 242, 24, 2, intArrayOf(6, 24, 42)),
    )

    fun encode(text: String): QrMatrix {
        val dataBytes = text.toByteArray(StandardCharsets.UTF_8)
        val spec = SPECS.firstOrNull { spec ->
            val dataCodewords = spec.totalCodewords - spec.eccPerBlock * spec.numBlocks
            // Byte mode overhead: 4 bits mode + 8 bits len = 12 bits -> max payload = dataCodewords - 2
            dataBytes.size <= dataCodewords - 2
        } ?: throw IllegalArgumentException("Payload too large for DROP QR v1..v6 (${dataBytes.size} bytes)")

        val dataCodewordsTotal = spec.totalCodewords - spec.eccPerBlock * spec.numBlocks
        val bitBuf = ArrayList<Int>(dataCodewordsTotal * 8)

        // Mode indicator: Byte = 0100
        appendBits(bitBuf, 0b0100, 4)
        // Character count indicator (8 bits for versions 1..9)
        appendBits(bitBuf, dataBytes.size, 8)
        for (b in dataBytes) {
            appendBits(bitBuf, b.toInt() and 0xFF, 8)
        }
        // Terminator up to 4 zero bits
        val capacityBits = dataCodewordsTotal * 8
        val terminator = (capacityBits - bitBuf.size).coerceAtMost(4)
        appendBits(bitBuf, 0, terminator)
        // Pad to byte boundary
        while (bitBuf.size % 8 != 0) bitBuf.add(0)

        val dataCodewords = ByteArray(dataCodewordsTotal)
        var cwIdx = 0
        for (i in 0 until bitBuf.size step 8) {
            var v = 0
            for (b in 0 until 8) v = (v shl 1) or bitBuf[i + b]
            dataCodewords[cwIdx++] = v.toByte()
        }
        // Pad bytes 0xEC, 0x11
        var padToggle = false
        while (cwIdx < dataCodewordsTotal) {
            dataCodewords[cwIdx++] = if (padToggle) 0x11.toByte() else 0xEC.toByte()
            padToggle = !padToggle
        }

        // Split into blocks & compute Reed-Solomon ECC
        val blockDataLen = dataCodewordsTotal / spec.numBlocks
        val dataBlocks = Array(spec.numBlocks) { b ->
            dataCodewords.copyOfRange(b * blockDataLen, (b + 1) * blockDataLen)
        }
        val eccBlocks = Array(spec.numBlocks) { b ->
            reedSolomonEcc(dataBlocks[b], spec.eccPerBlock)
        }

        // Interleave codewords
        val finalCodewords = ByteArray(spec.totalCodewords)
        var outIdx = 0
        for (i in 0 until blockDataLen) {
            for (b in 0 until spec.numBlocks) finalCodewords[outIdx++] = dataBlocks[b][i]
        }
        for (i in 0 until spec.eccPerBlock) {
            for (b in 0 until spec.numBlocks) finalCodewords[outIdx++] = eccBlocks[b][i]
        }

        val size = spec.version * 4 + 17
        val modules = BooleanArray(size * size)
        val isFunction = BooleanArray(size * size)

        drawFunctionPatterns(spec, size, modules, isFunction)
        placeDataBits(size, modules, isFunction, finalCodewords)

        // Apply mask 0: (x + y) % 2 == 0 and write Level L format info for mask 0
        val mask = 0
        for (y in 0 until size) {
            for (x in 0 until size) {
                val idx = y * size + x
                if (!isFunction[idx] && ((x + y) % 2 == 0)) {
                    modules[idx] = !modules[idx]
                }
            }
        }
        drawFormatBits(size, modules, mask)

        return QrMatrix(size, modules)
    }

    private fun drawFunctionPatterns(
        spec: VersionSpec,
        size: Int,
        modules: BooleanArray,
        isFunction: BooleanArray,
    ) {
        // Timing patterns
        for (i in 0 until size) {
            setFunc(size, modules, isFunction, 6, i, i % 2 == 0)
            setFunc(size, modules, isFunction, i, 6, i % 2 == 0)
        }
        // Finder patterns + separators
        drawFinder(size, modules, isFunction, 3, 3)
        drawFinder(size, modules, isFunction, size - 4, 3)
        drawFinder(size, modules, isFunction, 3, size - 4)

        // Alignment patterns
        for (cy in spec.alignCenters) {
            for (cx in spec.alignCenters) {
                val overlapsFinder =
                    (cx == 6 && cy == 6) ||
                        (cx == 6 && cy == size - 7) ||
                        (cx == size - 7 && cy == 6)
                if (!overlapsFinder) {
                    for (dy in -2..2) {
                        for (dx in -2..2) {
                            val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                            setFunc(size, modules, isFunction, cx + dx, cy + dy, dist != 1)
                        }
                    }
                }
            }
        }

        // Reserve format info cells
        for (i in 0..8) {
            if (i != 6) {
                setFunc(size, modules, isFunction, 8, i, false)
                setFunc(size, modules, isFunction, i, 8, false)
            }
        }
        for (i in 0..7) {
            setFunc(size, modules, isFunction, size - 1 - i, 8, false)
            setFunc(size, modules, isFunction, 8, size - 1 - i, false)
        }
        // Dark module
        setFunc(size, modules, isFunction, 8, size - 8, true)
    }

    private fun drawFinder(size: Int, modules: BooleanArray, isFunction: BooleanArray, cx: Int, cy: Int) {
        for (dy in -4..4) {
            for (dx in -4..4) {
                val x = cx + dx
                val y = cy + dy
                if (x in 0 until size && y in 0 until size) {
                    val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    val dark = dist != 2 && dist != 4
                    setFunc(size, modules, isFunction, x, y, dark)
                }
            }
        }
    }

    private fun placeDataBits(size: Int, modules: BooleanArray, isFunction: BooleanArray, codewords: ByteArray) {
        var bitIdx = 0
        val totalBits = codewords.size * 8
        var right = size - 1
        var upward = true
        while (right >= 1) {
            if (right == 6) right-- // skip vertical timing column
            for (vert in 0 until size) {
                val y = if (upward) size - 1 - vert else vert
                for (j in 0..1) {
                    val x = right - j
                    val idx = y * size + x
                    if (!isFunction[idx]) {
                        val bit = if (bitIdx < totalBits) {
                            ((codewords[bitIdx ushr 3].toInt() ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else {
                            false
                        }
                        modules[idx] = bit
                        bitIdx++
                    }
                }
            }
            upward = !upward
            right -= 2
        }
    }

    private fun drawFormatBits(size: Int, modules: BooleanArray, mask: Int) {
        // ECC Level L = 01
        val data = (0b01 shl 3) or mask
        var rem = data
        repeat(10) {
            rem = (rem shl 1) xor ((rem ushr 9) * 0x537)
        }
        val bits = ((data shl 10) or rem) xor 0x5412

        for (i in 0..5) modules[i * size + 8] = getBit(bits, i)
        modules[7 * size + 8] = getBit(bits, 6)
        modules[8 * size + 8] = getBit(bits, 7)
        modules[8 * size + 7] = getBit(bits, 8)
        for (i in 9..14) modules[8 * size + (14 - i)] = getBit(bits, i)

        for (i in 0..7) modules[8 * size + (size - 1 - i)] = getBit(bits, i)
        for (i in 8..14) modules[(size - 15 + i) * size + 8] = getBit(bits, i)
        modules[(size - 8) * size + 8] = true
    }

    private fun setFunc(size: Int, modules: BooleanArray, isFunction: BooleanArray, x: Int, y: Int, dark: Boolean) {
        val idx = y * size + x
        modules[idx] = dark
        isFunction[idx] = true
    }

    private fun getBit(v: Int, bit: Int): Boolean = ((v ushr bit) and 1) != 0

    private fun appendBits(out: MutableList<Int>, value: Int, bitCount: Int) {
        for (i in bitCount - 1 downTo 0) {
            out.add((value ushr i) and 1)
        }
    }

    private fun reedSolomonEcc(data: ByteArray, degree: Int): ByteArray {
        val divisor = ByteArray(degree)
        divisor[degree - 1] = 1
        var root = 1
        for (i in 0 until degree) {
            for (j in 0 until degree) {
                divisor[j] = gfMul(divisor[j].toInt() and 0xFF, root).toByte()
                if (j + 1 < degree) {
                    divisor[j] = (divisor[j].toInt() xor (divisor[j + 1].toInt() and 0xFF)).toByte()
                }
            }
            root = gfMul(root, 0x02)
        }
        val result = ByteArray(degree)
        for (b in data) {
            val factor = (b.toInt() xor result[0].toInt()) and 0xFF
            System.arraycopy(result, 1, result, 0, degree - 1)
            result[degree - 1] = 0
            for (j in 0 until degree) {
                result[j] = (result[j].toInt() xor gfMul(divisor[j].toInt() and 0xFF, factor)).toByte()
            }
        }
        return result
    }

    private fun gfMul(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor ((z ushr 7) * 0x11D)
            z = z xor (((y ushr i) and 1) * x)
        }
        return z
    }
}
