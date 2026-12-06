package com.cmf.voxbridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

object AdpcmCodec {
    private val STEPS = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97,
        107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871,
        5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623,
        27086, 29794, 32767
    )
    private val INDEX_ADJ = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
    const val BLOCK_SAMPLES = 240
    const val BLOCK_BYTES = 123

    private fun step(predIn: Int, idxIn: Int, code: Int): Pair<Int, Int> {
        val s = STEPS[idxIn]
        var diff = s shr 3
        if ((code and 4) != 0) diff += s
        if ((code and 2) != 0) diff += s shr 1
        if ((code and 1) != 0) diff += s shr 2
        val p = (if ((code and 8) != 0) predIn - diff else predIn + diff).coerceIn(-32768, 32767)
        val ni = (idxIn + INDEX_ADJ[code and 7]).coerceIn(0, 88)
        return p to ni
    }

    fun decodeBlock(block: ByteArray): ShortArray {
        if (block.size < 4) return ShortArray(0)
        var pred = ByteBuffer.wrap(block, 0, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
        var idx = (block[2].toInt() and 0xFF).coerceIn(0, 88)
        val out = ShortArray((block.size - 3) * 2)
        var k = 0
        for (i in 3 until block.size) {
            val b = block[i].toInt() and 0xFF
            val s1 = step(pred, idx, b and 0x0F)
            pred = s1.first; idx = s1.second
            out[k++] = pred.toShort()
            val s2 = step(pred, idx, (b shr 4) and 0x0F)
            pred = s2.first; idx = s2.second
            out[k++] = pred.toShort()
        }
        return out
    }

    fun encodeBlocks(samples: ShortArray): List<ByteArray> {
        var pred = 0
        var idx = 0
        val out = mutableListOf<ByteArray>()
        var pos = 0
        while (pos < samples.size) {
            val blk = ByteArray(BLOCK_BYTES)
            ByteBuffer.wrap(blk, 0, 2).order(ByteOrder.LITTLE_ENDIAN).putShort(pred.toShort())
            blk[2] = idx.toByte()
            for (i in 0 until BLOCK_SAMPLES step 2) {
                val s0 = if (pos + i < samples.size) samples[pos + i].toInt() else 0
                val s1 = if (pos + i + 1 < samples.size) samples[pos + i + 1].toInt() else 0
                val c0 = encodeOne(s0, pred, idx).also { pred = it.second; idx = it.third }.first
                val c1 = encodeOne(s1, pred, idx).also { pred = it.second; idx = it.third }.first
                blk[3 + i / 2] = (c0 or (c1 shl 4)).toByte()
            }
            out.add(blk)
            pos += BLOCK_SAMPLES
        }
        return out
    }

    private fun encodeOne(sample: Int, pred: Int, idx: Int): Triple<Int, Int, Int> {
        val s = STEPS[idx]
        var diff = sample - pred
        var code = if (diff < 0) { diff = -diff; 8 } else 0
        if (diff >= s) { code = code or 4; diff -= s }
        if (diff >= (s shr 1)) { code = code or 2; diff -= (s shr 1) }
        if (diff >= (s shr 2)) { code = code or 1 }
        val next = step(pred, idx, code)
        return Triple(code, next.first, next.second)
    }
}
