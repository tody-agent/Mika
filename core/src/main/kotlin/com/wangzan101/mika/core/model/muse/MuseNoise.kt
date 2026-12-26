// Protocol framing and Noise XX handshake adapted from lichao199208/muse2api (MIT License, Copyright (c) 2026 MUSE2API Authors).
package com.wangzan101.mika.core.model.muse

import com.google.protobuf.ByteString
import com.wangzan101.mika.core.model.muse.proto.NoiseTransportFrame
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal const val NOISE_PROTOCOL_NAME = "Noise_XX_25519_AESGCM_SHA256"
internal const val MAX_PLAINTEXT_FRAME = 65_489
internal const val MAX_NOISE_CHUNKS = 256
private const val MAX_PENDING_ASSEMBLIES = 64

internal fun sha256(data: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(data)

internal fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data)
}

internal fun hkdf2(chainingKey: ByteArray, ikm: ByteArray): Pair<ByteArray, ByteArray> {
    val prk = hmacSha256(chainingKey, ikm)
    val t1 = hmacSha256(prk, byteArrayOf(1))
    val t2 = hmacSha256(prk, t1 + byteArrayOf(2))
    return t1 to t2
}

internal class NoiseCipherState(private val key: ByteArray?) {
    private var nonceCounter: Long = 0L

    @Synchronized
    fun encryptWithAd(ad: ByteArray, plaintext: ByteArray): ByteArray {
        val k = key ?: return plaintext
        val nonce = nextNonce()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, nonce))
        if (ad.isNotEmpty()) cipher.updateAAD(ad)
        return cipher.doFinal(plaintext)
    }

    @Synchronized
    fun decryptWithAd(ad: ByteArray, ciphertext: ByteArray): ByteArray {
        val k = key ?: return ciphertext
        val nonce = nextNonce()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, nonce))
        if (ad.isNotEmpty()) cipher.updateAAD(ad)
        return cipher.doFinal(ciphertext)
    }

    private fun nextNonce(): ByteArray {
        val n = nonceCounter++
        val nonce = ByteArray(12)
        for (i in 0 until 8) {
            nonce[4 + i] = ((n ushr (56 - i * 8)) and 0xFFL).toByte()
        }
        return nonce
    }
}

internal class NoiseSymmetricState {
    private var ck: ByteArray = ByteArray(32).also { out ->
        val name = NOISE_PROTOCOL_NAME.toByteArray(Charsets.US_ASCII)
        System.arraycopy(name, 0, out, 0, minOf(name.size, 32))
    }
    private var h: ByteArray = ck.copyOf()
    private var cipher: NoiseCipherState = NoiseCipherState(null)

    init {
        mixHash(ByteArray(0))
    }

    fun mixHash(data: ByteArray) {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(h)
        digest.update(data)
        h = digest.digest()
    }

    fun mixKey(ikm: ByteArray) {
        val (nextCk, tempKey) = hkdf2(ck, ikm)
        ck = nextCk
        cipher = NoiseCipherState(tempKey)
    }

    fun encryptAndHash(plaintext: ByteArray): ByteArray {
        val ct = cipher.encryptWithAd(h, plaintext)
        mixHash(ct)
        return ct
    }

    fun decryptAndHash(ciphertext: ByteArray): ByteArray {
        val pt = cipher.decryptWithAd(h, ciphertext)
        mixHash(ciphertext)
        return pt
    }

    fun split(): Pair<NoiseCipherState, NoiseCipherState> {
        val (k1, k2) = hkdf2(ck, ByteArray(0))
        return NoiseCipherState(k1) to NoiseCipherState(k2)
    }
}

/**
 * Initiator and responder implementations of Noise_XX_25519_AESGCM_SHA256 for Hatch WebSocket transport.
 * Responder methods are included so unit and MockWebServer tests verify real end-to-end handshakes.
 */
internal class NoiseXXHandshake(private val random: SecureRandom = SecureRandom()) {
    private val sym = NoiseSymmetricState()
    private var ePriv: ByteArray? = null
    private var sPriv: ByteArray? = null
    private var re: ByteArray? = null
    private var rs: ByteArray? = null

    val clientNonce: ByteArray = ByteArray(32).also(random::nextBytes)

    // ---- Initiator ----

    fun writeMsg1(nonce: ByteArray = clientNonce): ByteArray {
        require(nonce.size == 32) { "client nonce must be 32 bytes" }
        val priv = X25519.generatePrivateKey(random)
        ePriv = priv
        val pub = X25519.publicFromPrivate(priv)
        sym.mixHash(pub)
        val payload = ByteArray(2 + nonce.size)
        payload[0] = 0x0a
        payload[1] = 0x20
        System.arraycopy(nonce, 0, payload, 2, nonce.size)
        return pub + sym.encryptAndHash(payload)
    }

    fun readMsg2(message: ByteArray): ByteArray {
        require(message.size >= 96) { "short Noise message 2 (${message.size} bytes)" }
        val priv = checkNotNull(ePriv) { "writeMsg1 must be called before readMsg2" }
        val remoteE = message.copyOfRange(0, 32)
        re = remoteE
        sym.mixHash(remoteE)
        sym.mixKey(X25519.computeSharedSecret(priv, remoteE))
        val remoteS = sym.decryptAndHash(message.copyOfRange(32, 80))
        require(remoteS.size == 32) { "invalid Noise responder static key size" }
        rs = remoteS
        sym.mixKey(X25519.computeSharedSecret(priv, remoteS))
        return sym.decryptAndHash(message.copyOfRange(80, message.size))
    }

    fun writeMsg3(payload: ByteArray = ByteArray(0)): ByteArray {
        val remoteE = checkNotNull(re) { "readMsg2 must be called before writeMsg3" }
        val priv = X25519.generatePrivateKey(random)
        sPriv = priv
        val pub = X25519.publicFromPrivate(priv)
        val encryptedStatic = sym.encryptAndHash(pub)
        sym.mixKey(X25519.computeSharedSecret(priv, remoteE))
        return encryptedStatic + sym.encryptAndHash(payload)
    }

    /** Returns (sendCipher, recvCipher) for the initiator. */
    fun splitInitiator(): Pair<NoiseCipherState, NoiseCipherState> = sym.split()

    // ---- Responder (tests) ----

    fun readMsg1(message: ByteArray): ByteArray {
        require(message.size >= 32) { "short Noise message 1" }
        val remoteE = message.copyOfRange(0, 32)
        re = remoteE
        sym.mixHash(remoteE)
        return sym.decryptAndHash(message.copyOfRange(32, message.size))
    }

    fun writeMsg2(payload: ByteArray = ByteArray(0)): ByteArray {
        val remoteE = checkNotNull(re) { "readMsg1 must be called before writeMsg2" }
        val ep = X25519.generatePrivateKey(random)
        val sp = X25519.generatePrivateKey(random)
        ePriv = ep
        sPriv = sp
        val ePub = X25519.publicFromPrivate(ep)
        val sPub = X25519.publicFromPrivate(sp)
        sym.mixHash(ePub)
        sym.mixKey(X25519.computeSharedSecret(ep, remoteE))
        val encStatic = sym.encryptAndHash(sPub)
        sym.mixKey(X25519.computeSharedSecret(sp, remoteE))
        val encPayload = sym.encryptAndHash(payload)
        return ePub + encStatic + encPayload
    }

    fun readMsg3(message: ByteArray): ByteArray {
        require(message.size >= 48) { "short Noise message 3" }
        val ep = checkNotNull(ePriv) { "writeMsg2 must be called before readMsg3" }
        val remoteS = sym.decryptAndHash(message.copyOfRange(0, 48))
        require(remoteS.size == 32) { "invalid Noise initiator static key size" }
        rs = remoteS
        sym.mixKey(X25519.computeSharedSecret(ep, remoteS))
        return sym.decryptAndHash(message.copyOfRange(48, message.size))
    }

    /** Returns (sendCipher, recvCipher) for the responder. */
    fun splitResponder(): Pair<NoiseCipherState, NoiseCipherState> {
        val (k1, k2) = sym.split()
        return k2 to k1
    }
}

internal fun packNoiseFrames(
    raw: ByteArray,
    sendCipher: NoiseCipherState,
    random: SecureRandom = SecureRandom(),
): List<ByteArray> {
    val chunkId = random.nextLong()
    val totalChunks = if (raw.isEmpty()) 1 else (raw.size + MAX_PLAINTEXT_FRAME - 1) / MAX_PLAINTEXT_FRAME
    require(totalChunks in 1..MAX_NOISE_CHUNKS) { "Noise payload exceeds max chunks ($totalChunks)" }
    val out = ArrayList<ByteArray>(totalChunks)
    for (index in 0 until totalChunks) {
        val start = index * MAX_PLAINTEXT_FRAME
        val end = minOf(raw.size, start + MAX_PLAINTEXT_FRAME)
        val chunkBytes = if (raw.isEmpty()) ByteString.EMPTY else ByteString.copyFrom(raw, start, end - start)
        val frame = NoiseTransportFrame.newBuilder()
            .setChunkId(chunkId)
            .setChunkIndex(index)
            .setTotalChunks(totalChunks)
            .setPayload(chunkBytes)
            .build()
        out += sendCipher.encryptWithAd(ByteArray(0), frame.toByteArray())
    }
    return out
}

internal class NoiseFrameAssembler {
    private class PendingChunks(val total: Int, val chunks: HashMap<Int, ByteArray> = HashMap())

    private val pending = LinkedHashMap<Long, PendingChunks>()

    @Synchronized
    fun pushEncrypted(ciphertext: ByteArray, recvCipher: NoiseCipherState): ByteArray? {
        val plain = recvCipher.decryptWithAd(ByteArray(0), ciphertext)
        val frame = NoiseTransportFrame.parseFrom(plain)
        return push(frame)
    }

    @Synchronized
    fun push(frame: NoiseTransportFrame): ByteArray? {
        val total = frame.totalChunks
        val index = frame.chunkIndex
        val payload = frame.payload.toByteArray()
        require(total in 1..MAX_NOISE_CHUNKS) { "invalid chunk count: $total" }
        require(index < total) { "invalid chunk index: $index/$total" }
        require(payload.size <= MAX_PLAINTEXT_FRAME) { "chunk too large: ${payload.size}" }
        if (total == 1) return payload

        val chunkId = frame.chunkId
        val entry = pending.getOrPut(chunkId) {
            while (pending.size >= MAX_PENDING_ASSEMBLIES) {
                val oldest = pending.entries.firstOrNull()?.key ?: break
                pending.remove(oldest)
            }
            PendingChunks(total)
        }
        require(entry.total == total) { "inconsistent chunk count for $chunkId" }
        require(index !in entry.chunks) { "duplicate chunk $index for $chunkId" }
        entry.chunks[index] = payload
        if (entry.chunks.size != total) return null
        pending.remove(chunkId)
        val combined = ByteArrayOutputStream()
        for (i in 0 until total) {
            combined.write(entry.chunks.getValue(i))
        }
        return combined.toByteArray()
    }
}
