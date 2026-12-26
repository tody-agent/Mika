package com.wangzan101.mika.core.model.muse

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MuseNoiseTest {
    @Test
    fun fullXxHandshakeCarriesClientNonceAndEncryptsBothDirections() {
        val initiator = NoiseXXHandshake()
        val responder = NoiseXXHandshake()

        val msg1 = initiator.writeMsg1()
        val recvNoncePayload = responder.readMsg1(msg1)
        assertEquals(34, recvNoncePayload.size)
        assertEquals(0x0a.toByte(), recvNoncePayload[0])
        assertEquals(0x20.toByte(), recvNoncePayload[1])
        assertArrayEquals(initiator.clientNonce, recvNoncePayload.copyOfRange(2, 34))

        val msg2 = responder.writeMsg2()
        val r2Payload = initiator.readMsg2(msg2)
        assertEquals(0, r2Payload.size)

        val msg3 = initiator.writeMsg3()
        val r3Payload = responder.readMsg3(msg3)
        assertEquals(0, r3Payload.size)

        val (iSend, iRecv) = initiator.splitInitiator()
        val (rSend, rRecv) = responder.splitResponder()

        val c2s = "hello hatch daemon".toByteArray(Charsets.UTF_8)
        val ct1 = iSend.encryptWithAd(ByteArray(0), c2s)
        assertArrayEquals(c2s, rRecv.decryptWithAd(ByteArray(0), ct1))

        val s2c = "noise ok".toByteArray(Charsets.UTF_8)
        val ct2 = rSend.encryptWithAd(ByteArray(0), s2c)
        assertArrayEquals(s2c, iRecv.decryptWithAd(ByteArray(0), ct2))
    }

    @Test
    fun multiChunkPackAndReassembleOverMaxPlaintextFrame() {
        val initiator = NoiseXXHandshake()
        val responder = NoiseXXHandshake()
        responder.readMsg1(initiator.writeMsg1())
        initiator.readMsg2(responder.writeMsg2())
        responder.readMsg3(initiator.writeMsg3())

        val (iSend, _) = initiator.splitInitiator()
        val (_, rRecv) = responder.splitResponder()

        val large = ByteArray(MAX_PLAINTEXT_FRAME * 2 + 1234) { idx -> (idx * 31 and 0xFF).toByte() }
        val frames = packNoiseFrames(large, iSend)
        assertTrue("expected >= 3 chunks, got ${frames.size}", frames.size >= 3)

        val assembler = NoiseFrameAssembler()
        var reassembled: ByteArray? = null
        for (i in 0 until frames.size - 1) {
            assertNull(assembler.pushEncrypted(frames[i], rRecv))
        }
        reassembled = assembler.pushEncrypted(frames.last(), rRecv)
        assertNotNull(reassembled)
        assertArrayEquals(large, reassembled)
    }
}
