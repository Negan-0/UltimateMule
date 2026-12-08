package com.ultimatemule.app.ed2k

import java.io.ByteArrayOutputStream

/**
 * MD4 (RFC 1320).
 *
 * Android non espone MD4 tramite JCA/Conscrypt, ma serve:
 *  - a Kad per l'hash della keyword (MD4 della keyword in minuscolo);
 *  - a eD2K per gli hash dei file.
 *
 * Implementazione verificata con i vettori di test RFC 1320.
 */
object Md4 {

    private val SHIFTS1 = intArrayOf(3, 7, 11, 19)
    private val SHIFTS2 = intArrayOf(3, 5, 9, 13)
    private val SHIFTS3 = intArrayOf(3, 9, 11, 15)
    private val ORDER3 = intArrayOf(0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15)

    fun hash(data: ByteArray): ByteArray {
        val padded = ByteArrayOutputStream(data.size + 72)
        padded.write(data)
        padded.write(0x80)

        while (padded.size() % 64 != 56) padded.write(0)

        var bitLength = data.size.toLong() * 8L
        for (i in 0 until 8) {
            padded.write((bitLength and 0xFF).toInt())
            bitLength = bitLength ushr 8
        }

        val message = padded.toByteArray()

        var a0 = 0x67452301
        var b0 = 0xEFCDAB89.toInt()
        var c0 = 0x98BADCFE.toInt()
        var d0 = 0x10325476

        val words = IntArray(16)
        var offset = 0
        while (offset < message.size) {
            for (i in 0 until 16) {
                val p = offset + i * 4
                words[i] = (message[p].toInt() and 0xFF) or
                    ((message[p + 1].toInt() and 0xFF) shl 8) or
                    ((message[p + 2].toInt() and 0xFF) shl 16) or
                    ((message[p + 3].toInt() and 0xFF) shl 24)
            }

            var a = a0
            var b = b0
            var c = c0
            var d = d0

            for (i in 0 until 16) {
                val f = (b and c) or (b.inv() and d)
                val t = rol(a + f + words[i], SHIFTS1[i % 4])
                a = d
                d = c
                c = b
                b = t
            }

            for (i in 0 until 16) {
                val g = (b and c) or (b and d) or (c and d)
                val k = (i % 4) * 4 + i / 4
                val t = rol(a + g + words[k] + 0x5A827999, SHIFTS2[i % 4])
                a = d
                d = c
                c = b
                b = t
            }

            for (i in 0 until 16) {
                val h = b xor c xor d
                val t = rol(a + h + words[ORDER3[i]] + 0x6ED9EBA1.toInt(), SHIFTS3[i % 4])
                a = d
                d = c
                c = b
                b = t
            }

            a0 += a
            b0 += b
            c0 += c
            d0 += d

            offset += 64
        }

        val out = ByteArray(16)
        writeIntLe(out, 0, a0)
        writeIntLe(out, 4, b0)
        writeIntLe(out, 8, c0)
        writeIntLe(out, 12, d0)
        return out
    }

    private fun rol(value: Int, bits: Int): Int = (value shl bits) or (value ushr (32 - bits))

    private fun writeIntLe(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }
}
