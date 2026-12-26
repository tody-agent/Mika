package com.wangzan101.mika.core.model.muse

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class X25519Test {
    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "")
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    @Test
    fun rfc7748Section52TestVectors() {
        val scalar = hex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4")
        val uCoord = hex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c")
        val expected = "c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552"
        assertEquals(expected, toHex(X25519.scalarMult(scalar, uCoord)))

        val alicePriv = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val alicePubExpected = "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a"
        val bobPriv = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val bobPubExpected = "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"
        val sharedExpected = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"

        val alicePub = X25519.publicFromPrivate(alicePriv)
        val bobPub = X25519.publicFromPrivate(bobPriv)
        assertEquals(alicePubExpected, toHex(alicePub))
        assertEquals(bobPubExpected, toHex(bobPub))
        assertEquals(sharedExpected, toHex(X25519.computeSharedSecret(alicePriv, bobPub)))
        assertEquals(sharedExpected, toHex(X25519.computeSharedSecret(bobPriv, alicePub)))
    }

    @Test
    fun diffieHellmanIsCommutative() {
        val a = X25519.generatePrivateKey()
        val b = X25519.generatePrivateKey()
        val s1 = X25519.computeSharedSecret(a, X25519.publicFromPrivate(b))
        val s2 = X25519.computeSharedSecret(b, X25519.publicFromPrivate(a))
        assertArrayEquals(s1, s2)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsLowOrderAllZeroSharedSecret() {
        val priv = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        X25519.computeSharedSecret(priv, ByteArray(32))
    }
}
