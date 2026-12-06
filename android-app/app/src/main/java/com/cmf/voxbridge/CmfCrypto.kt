package com.cmf.voxbridge

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object CmfCrypto {
    private val FIXED_IV = hexToBytes("5051525354555657606162636465665A")
    const val HEAD: Byte = 0xF5.toByte()
    const val SYSTEM: Int = 0xFFFF
    const val STUB_SEND: Int = 0x90A5
    const val STUB_EVENT: Int = 0xB0A6
    const val STUB_PING: Int = 0x90A7

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim().replace(" ", "")
        require(clean.length % 2 == 0) { "Invalid hex length" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    fun crc32Le(data: ByteArray, length: Int = data.size): ByteArray {
        val crc = CRC32()
        crc.update(data, 0, length)
        val v = crc.value.toInt()
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
    }

    fun encrypt(key: ByteArray, plain: ByteArray): ByteArray {
        val body = plain + crc32Le(plain)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(FIXED_IV))
        return cipher.doFinal(body)
    }

    fun decryptOrNull(key: ByteArray, cipherBytes: ByteArray): ByteArray? {
        if (cipherBytes.isEmpty() || cipherBytes.size % 16 != 0) return null
        return try {
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(FIXED_IV))
            val body = cipher.doFinal(cipherBytes)
            if (body.size < 4) return null
            val expected = crc32Le(body, body.size - 4)
            for (i in 0..3) {
                if (body[body.size - 4 + i] != expected[i]) return null
            }
            body.copyOfRange(0, body.size - 4)
        } catch (_: Exception) {
            null
        }
    }

    fun buildFrame(c1: Int, c2: Int, payload: ByteArray, key: ByteArray): ByteArray {
        val enc = encrypt(key, payload)
        val hdr = ByteBuffer.allocate(11).order(ByteOrder.BIG_ENDIAN)
        hdr.put(HEAD)
        hdr.putShort(enc.size.toShort())
        hdr.putShort(c1.toShort())
        hdr.putShort(1)
        hdr.putShort(1)
        hdr.putShort(c2.toShort())
        return hdr.array() + enc
    }

    data class RawFrame(val c1: Int, val c2: Int, val body: ByteArray)

    class FrameParser {
        private var buf = ByteArray(0)

        @Synchronized
        fun feed(chunk: ByteArray): List<RawFrame> {
            buf += chunk
            val out = mutableListOf<RawFrame>()
            while (true) {
                val idx = buf.indexOfFirst { it == HEAD }
                if (idx < 0) {
                    buf = ByteArray(0)
                    break
                }
                if (idx > 0) {
                    buf = buf.copyOfRange(idx, buf.size)
                }
                if (buf.size < 11) break
                val bb = ByteBuffer.wrap(buf, 0, 11).order(ByteOrder.BIG_ENDIAN)
                bb.get() // 0xF5
                val len = bb.short.toInt() and 0xFFFF
                val c1 = bb.short.toInt() and 0xFFFF
                bb.short // total chunks
                bb.short // chunk index
                val c2 = bb.short.toInt() and 0xFFFF
                if (len > 4096) {
                    // Corrupt sync byte; advance by 1
                    buf = buf.copyOfRange(1, buf.size)
                    continue
                }
                if (buf.size < 11 + len) break
                val body = buf.copyOfRange(11, 11 + len)
                buf = buf.copyOfRange(11 + len, buf.size)
                out.add(RawFrame(c1, c2, body))
            }
            return out
        }
    }
}
