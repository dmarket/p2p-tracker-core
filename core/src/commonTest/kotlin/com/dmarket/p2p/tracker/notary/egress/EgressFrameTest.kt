package com.dmarket.p2p.tracker.notary.egress

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The wire vectors of steam-provenance `egress-protocol/src/tests.rs:47-107` (`wire_vectors_and_strict_decode`,
 * origin/main), ported one to one. OPEN/OPENED are not part of the client leg: their bytes are built by hand from
 * the same test's `open()` (`tests.rs:3-13`) and must be refused.
 */
class EgressFrameTest {
    private val nonce = ByteArray(16) { 7 }

    private fun frame(message: EgressMessage) = EgressFrame(nonce, message)

    private fun data(channel: EgressChannel, offset: Long, len: Int) = EgressMessage.Data(channel, offset, ByteArray(len) { 42 })

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun wireVectorsAndStrictDecode() {
        assertContentEquals(bytes(1, 0) + nonce + bytes(0, 0, 234, 96), frame(EgressMessage.Hello(60000)).encode())
        for (message in listOf(
            EgressMessage.Hello(60000),
            EgressMessage.Ready,
            EgressMessage.Error(2),
            data(EgressChannel.TARGET, 999, Egress.MAX_DATA),
            EgressMessage.Fin(EgressChannel.TARGET, 999),
            EgressMessage.Credit(EgressChannel.CLIENT, 999),
            EgressMessage.Reset,
        )) {
            val f = frame(message)
            val encoded = f.encode()
            assertEquals(f, EgressFrame.decode(encoded))
            // Every truncated control is invalid; DATA has variable length.
            if (message !is EgressMessage.Data) {
                for (len in 0 until encoded.size) assertFailsWith<EgressFrameException> { EgressFrame.decode(encoded.copyOf(len)) }
                assertFailsWith<EgressFrameException> { EgressFrame.decode(encoded + 0.toByte()) }
            }
            assertFailsWith<EgressFrameException> { EgressFrame.decode(encoded.copyOf().also { it[0] = 2 }) }
            assertFailsWith<EgressFrameException> { EgressFrame.decode(encoded.copyOf().also { it[1] = 255.toByte() }) }
        }
        assertFailsWith<EgressFrameException> { EgressFrame.decode(ByteArray(Egress.MAX_FRAME + 1)) }
        assertFailsWith<EgressFrameException> { frame(data(EgressChannel.CLIENT, 0, 0)).encode() }
        assertFailsWith<EgressFrameException> { frame(data(EgressChannel.CLIENT, 0, Egress.MAX_DATA + 1)).encode() }
        assertFailsWith<EgressFrameException> { frame(EgressMessage.Hello(Egress.MAX_LIFETIME_MS + 1)).encode() }
        assertFailsWith<EgressFrameException> { frame(EgressMessage.Error(6)).encode() }
        assertFailsWith<EgressFrameException> { EgressFrame(ByteArray(16), EgressMessage.Ready).encode() }
    }

    @Test
    fun exactBytesOfClientLegFrames() {
        // egress.test.mjs `frame()`/`hello()`: header 18 bytes, HELLO 22, channel byte at 18, u64 at 19..26.
        assertEquals(22, frame(EgressMessage.Hello(10000)).encode().size)
        assertContentEquals(bytes(1, 1) + nonce, frame(EgressMessage.Ready).encode())
        assertContentEquals(bytes(1, 8) + nonce, frame(EgressMessage.Reset).encode())
        assertContentEquals(
            bytes(1, 5) + nonce + bytes(0, 0, 0, 0, 0, 0, 1, 0, 0, 4, 5, 6),
            frame(EgressMessage.Data(EgressChannel.CLIENT, 65536, bytes(4, 5, 6))).encode(),
        )
        assertContentEquals(
            bytes(1, 7) + nonce + bytes(0, 0, 0, 0, 0, 0, 0, 0, 19),
            frame(EgressMessage.Credit(EgressChannel.CLIENT, 19)).encode(),
        )
        assertEquals(Egress.MAX_FRAME, frame(data(EgressChannel.CLIENT, 0, Egress.MAX_DATA)).encode().size)
    }

    @Test
    fun openAndOpenedAreRefused() {
        // tests.rs open(): example.com, 93.184.215.14:443, max_sent/recv 128 KiB, max_total 192 KiB, 5000/10000 ms.
        val body =
            bytes(11) + "example.com".encodeToByteArray() + bytes(4, 93, 184, 215, 14, 1, 187) +
                bytes(0, 0, 0, 0, 0, 2, 0, 0) + bytes(0, 0, 0, 0, 0, 2, 0, 0) + bytes(0, 0, 0, 0, 0, 3, 0, 0) +
                bytes(0, 0, 19, 136) + bytes(0, 0, 39, 16)
        for (tag in listOf(2, 3)) {
            assertFailsWith<EgressFrameException> { EgressFrame.decode(bytes(1, tag) + nonce + body) }
        }
    }

    @Test
    fun highBitValuesAreRejectedNotWrapped() {
        assertFailsWith<EgressFrameException> { EgressFrame.decode(bytes(1, 0) + nonce + bytes(255, 255, 255, 255)) }
        val max = bytes(255, 255, 255, 255, 255, 255, 255, 255)
        for (tag in listOf(5, 6, 7)) {
            val payload = if (tag == 5) bytes(1) else ByteArray(0)
            assertFailsWith<EgressFrameException> { EgressFrame.decode(bytes(1, tag) + nonce + bytes(0) + max + payload) }
        }
        assertFailsWith<EgressFrameException> { EgressFrame.decode(bytes(1, 5) + nonce + bytes(2) + ByteArray(8) + bytes(1)) }
    }
}
