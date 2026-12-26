package com.wangzan101.mika.core.model.muse

import java.math.BigInteger
import java.security.SecureRandom

/**
 * Pure-Kotlin RFC 7748 §5 X25519 Montgomery ladder so Meta Muse Noise XX handshakes run
 * identically on JVM 17 and Android API 29+ (where JCA X25519 is unavailable before API 33).
 */
internal object X25519 {
    private val P: BigInteger = (BigInteger.ONE shl 255) - BigInteger.valueOf(19)
    private val A24: BigInteger = BigInteger.valueOf(121665)
    private val BASE_POINT = ByteArray(32).apply { this[0] = 9 }

    fun generatePrivateKey(random: SecureRandom = SecureRandom()): ByteArray =
        ByteArray(32).also(random::nextBytes)

    fun publicFromPrivate(privateKey: ByteArray): ByteArray =
        scalarMult(privateKey, BASE_POINT)

    fun computeSharedSecret(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
        val out = scalarMult(privateKey, peerPublicKey)
        var acc = 0
        for (b in out) acc = acc or (b.toInt() and 0xFF)
        require(acc != 0) { "all-zero X25519 shared secret" }
        return out
    }

    fun scalarMult(scalarBytes: ByteArray, uBytes: ByteArray): ByteArray {
        require(scalarBytes.size == 32) { "X25519 scalar must be 32 bytes" }
        require(uBytes.size == 32) { "X25519 u-coordinate must be 32 bytes" }

        val k = scalarBytes.copyOf()
        k[0] = (k[0].toInt() and 248).toByte()
        k[31] = ((k[31].toInt() and 127) or 64).toByte()
        val kInt = BigInteger(1, k.reversedArray())

        val u = uBytes.copyOf()
        u[31] = (u[31].toInt() and 127).toByte()
        val x1 = BigInteger(1, u.reversedArray()).mod(P)

        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0

        for (t in 254 downTo 0) {
            val kt = if (kInt.testBit(t)) 1 else 0
            if ((swap xor kt) != 0) {
                val tx = x2; x2 = x3; x3 = tx
                val tz = z2; z2 = z3; z3 = tz
            }
            swap = kt

            val a = (x2 + z2).mod(P)
            val aa = (a * a).mod(P)
            val b = (x2 - z2).mod(P)
            val bb = (b * b).mod(P)
            val e = (aa - bb).mod(P)
            val c = (x3 + z3).mod(P)
            val d = (x3 - z3).mod(P)
            val da = (d * a).mod(P)
            val cb = (c * b).mod(P)
            val daPlusCb = (da + cb).mod(P)
            val daMinusCb = (da - cb).mod(P)
            x3 = (daPlusCb * daPlusCb).mod(P)
            z3 = (x1 * ((daMinusCb * daMinusCb).mod(P))).mod(P)
            x2 = (aa * bb).mod(P)
            z2 = (e * ((aa + (A24 * e).mod(P)).mod(P))).mod(P)
        }

        if (swap != 0) {
            val tx = x2; x2 = x3; x3 = tx
            val tz = z2; z2 = z3; z3 = tz
        }

        val res = (x2 * z2.modPow(P - BigInteger.TWO, P)).mod(P)
        return encodeLittleEndian32(res)
    }

    private fun encodeLittleEndian32(value: BigInteger): ByteArray {
        val be = value.toByteArray()
        val out = ByteArray(32)
        // Skip optional leading sign byte (0x00) in BigInteger's two's-complement encoding.
        var dst = 0
        for (i in be.size - 1 downTo 0) {
            if (dst >= 32) break
            out[dst++] = be[i]
        }
        return out
    }
}
