package com.dmarket.p2p.tracker.notary.egress

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource

/** The client leg against a fake socket; scenarios follow steam-provenance `client-wasm/ts/test/egress.test.mjs`. */
class EgressSessionTest {
    private val nonce = ByteArray(16) { 7 }
    private val time = TestTimeSource()

    private class FakeSocket(override var protocol: String? = Egress.SUBPROTOCOL) : EgressSocket {
        val sent = mutableListOf<ByteArray>()
        var last: ByteArray? = null
        var keep = true
        var accepting = true
        var closed = false
        var aborted = false
        var session: EgressSession? = null

        override fun send(message: ByteArray): Boolean = accepting.also {
            if (it) {
                last = message
                if (keep) sent += message.copyOf()
            }
        }

        // Both report the close back synchronously, as a real socket may.
        override fun close() {
            closed = true
            session?.onClosed()
        }

        override fun abort() {
            aborted = true
            session?.onClosed()
        }

        fun tags() = sent.map { it[1].toInt() }
    }

    /** egress.test.mjs `frame()`: header, channel byte at 18, u64 at 19, payload at 27. */
    private fun frame(tag: Int, value: Long? = null, data: ByteArray? = null, channel: Int = 0): ByteArray {
        val header = byteArrayOf(1, tag.toByte()) + nonce
        if (value == null) return header
        return header + byteArrayOf(channel.toByte()) + ByteArray(8) { (value ushr (56 - 8 * it)).toByte() } + (data ?: ByteArray(0))
    }

    private fun hello(lifetimeMs: Int = 10000) = EgressFrame(nonce, EgressMessage.Hello(lifetimeMs)).encode()

    private fun u64At19(bytes: ByteArray) = (19 until 27).fold(0L) { acc, i -> (acc shl 8) or (bytes[i].toLong() and 0xff) }

    private fun open(timeoutMs: Int = 10000, socket: FakeSocket = FakeSocket()): Pair<FakeSocket, EgressSession> {
        val session = EgressSession(socket, timeoutMs, time)
        socket.session = session
        return socket to session
    }

    private fun pair(timeoutMs: Int = 10000, lifetimeMs: Int = 10000): Pair<FakeSocket, EgressSession> =
        open(timeoutMs).also { (_, session) -> session.onMessage(hello(lifetimeMs)) }

    private fun EgressSession.readAll(): ByteArray {
        val buffer = ByteArray(Egress.WINDOW)
        val n = read(buffer)
        return if (n <= 0) ByteArray(0) else buffer.copyOf(n)
    }

    @Test
    fun helloIsAnsweredWithReadyAndReleasesQueuedWrites() {
        val (ws, io) = open()
        val end = io.write(byteArrayOf(9))
        assertFalse(io.isReady)
        assertTrue(ws.sent.isEmpty())
        io.onMessage(hello())
        assertTrue(io.isReady)
        assertContentEquals(frame(1), ws.sent[0])
        assertContentEquals(frame(5, 0, byteArrayOf(9)), ws.sent[1])
        assertTrue(io.isSent(end))
    }

    @Test
    fun anotherSubprotocolFailsAtHello() {
        val (ws, io) = open(socket = FakeSocket("tlsn.notary.v2"))
        io.onMessage(hello())
        assertEquals(EgressFailure.SUBPROTOCOL, io.failure)
        assertTrue(ws.aborted)
        assertTrue(ws.sent.isEmpty())
    }

    @Test
    fun writeStallsAtTheWindowAndResumesOnlyForConsumedCredit() {
        val (ws, io) = pair()
        val end = io.write(ByteArray(65536 + 19))
        assertEquals(4, ws.tags().count { it == 5 })
        assertFalse(io.isSent(end))
        io.onMessage(frame(7, 19))
        assertTrue(io.isSent(end))
        assertEquals(27 + 19, ws.sent.last().size)
        assertEquals(65536L, u64At19(ws.sent.last()))
    }

    @Test
    fun readCoalescesTinyFramesAndCreditsConsumptionNotReception() {
        val (ws, io) = pair()
        repeat(100) { io.onMessage(frame(5, it.toLong(), byteArrayOf(it.toByte()))) }
        assertEquals(0, ws.tags().count { it == 7 })
        assertContentEquals(ByteArray(100) { it.toByte() }, io.readAll())
        assertEquals(1, ws.tags().count { it == 7 })
        assertEquals(100L, u64At19(ws.sent.last()))
        assertEquals(0, io.read(ByteArray(8)))
    }

    @Test
    fun finAndPhysicalCloseKeepTheFinalTail() {
        val (ws, io) = pair()
        io.onMessage(frame(5, 0, byteArrayOf(4, 5, 6)))
        io.onMessage(frame(6, 3))
        io.onClosed()
        assertContentEquals(byteArrayOf(4, 5, 6), io.readAll())
        assertEquals(-1, io.read(ByteArray(8)))
        assertNull(io.failure)
        assertEquals(0, ws.tags().count { it == 7 }) // nothing is sent on a closed socket
    }

    @Test
    fun serverFinKeepsTheSocketAndTheOtherDirection() {
        val (ws, io) = pair()
        io.onMessage(frame(6, 0))
        assertFalse(ws.closed)
        assertEquals(-1, io.read(ByteArray(8)))
        assertTrue(io.isSent(io.write(byteArrayOf(9))))
        assertEquals(5, ws.tags().last())
        io.onMessage(frame(5, 0, byteArrayOf(1)))
        assertEquals(EgressFailure.INVALID_FRAME, io.failure)
        assertFailsWith<EgressException> { io.read(ByteArray(8)) }
    }

    @Test
    fun finBothWaysClosesOrderlyOnlyWhenBothAreSent() {
        val (ws, io) = pair()
        io.write(byteArrayOf(1, 2, 3))
        io.shutdownOutput()
        assertEquals(6, ws.tags().last())
        assertEquals(3L, u64At19(ws.sent.last()))
        assertFalse(ws.closed)
        assertFailsWith<EgressException> { io.write(byteArrayOf(4)) }.also { assertEquals(EgressFailure.CLOSED, it.failure) }
        io.onMessage(frame(6, 0))
        assertTrue(ws.closed)
        assertFalse(ws.aborted)
        assertNull(io.failure)
        assertEquals(-1, io.read(ByteArray(8)))

        val (ws2, io2) = pair()
        io2.onMessage(frame(6, 0))
        io2.shutdownOutput()
        assertTrue(ws2.closed)
    }

    @Test
    fun finWaitsForQueuedBytesBlockedOnCredit() {
        val (ws, io) = pair()
        io.write(ByteArray(65536 + 1))
        io.shutdownOutput()
        assertFalse(6 in ws.tags())
        io.onMessage(frame(7, 1))
        assertEquals(listOf(5, 6), ws.tags().takeLast(2))
        assertEquals(65537L, u64At19(ws.sent.last()))
    }

    @Test
    fun foreignAndMalformedFramesFailClosed() {
        val cross = frame(5, 0, byteArrayOf(1)).also { it[2] = (it[2].toInt() xor 1).toByte() }
        val cases =
            listOf(
                frame(5, 0, byteArrayOf(1), channel = 1), // target channel
                cross,
                frame(7, 1), // credit beyond sent
                hello(), // a second HELLO
                ByteArray(16412),
                frame(2), // OPEN
                frame(6, 1), // FIN past the received offset
                frame(5, 3, byteArrayOf(1)), // offset gap
                frame(1), // READY from the server
                EgressFrame(nonce, EgressMessage.Error(2)).encode(),
            )
        for (bytes in cases) {
            val (ws, io) = pair()
            io.onMessage(bytes)
            assertEquals(EgressFailure.INVALID_FRAME, io.failure, bytes.size.toString())
            assertTrue(ws.aborted)
            assertFailsWith<EgressException> { io.read(ByteArray(8)) }
        }
        val (_, text) = pair()
        text.onText()
        assertEquals(EgressFailure.INVALID_FRAME, text.failure)
        val (_, before) = open()
        before.onMessage(frame(1))
        assertEquals(EgressFailure.INVALID_FRAME, before.failure)
    }

    @Test
    fun receivingBeyondTheWindowFails() {
        val (_, io) = pair()
        for (n in 0 until 65536 step 16384) io.onMessage(frame(5, n.toLong(), ByteArray(16384)))
        assertNull(io.failure)
        io.onMessage(frame(5, 65536, byteArrayOf(1)))
        assertEquals(EgressFailure.INVALID_FRAME, io.failure)
    }

    @Test
    fun receivingBeyondTheClientCeilingFails() {
        val (_, io) = pair(timeoutMs = Egress.MAX_LIFETIME_MS, lifetimeMs = Egress.MAX_LIFETIME_MS)
        val data = frame(5, 0, ByteArray(Egress.MAX_DATA))
        val buffer = ByteArray(Egress.MAX_DATA)
        var offset = 0L
        while (offset < Egress.MAX_CLIENT_BYTES) {
            for (i in 0 until 8) data[19 + i] = (offset ushr (56 - 8 * i)).toByte()
            io.onMessage(data)
            assertEquals(Egress.MAX_DATA, io.read(buffer))
            offset += Egress.MAX_DATA
        }
        assertNull(io.failure)
        io.onMessage(frame(5, offset, byteArrayOf(1)))
        assertEquals(EgressFailure.INVALID_FRAME, io.failure)
    }

    @Test
    fun writingBeyondTheClientCeilingFails() {
        val (ws, io) = pair(timeoutMs = Egress.MAX_LIFETIME_MS, lifetimeMs = Egress.MAX_LIFETIME_MS)
        ws.keep = false // 256 MiB of frames would not fit in a list
        val chunk = ByteArray(Egress.MAX_QUEUED_BYTES)
        var end = 0L
        while (end < Egress.MAX_CLIENT_BYTES) {
            end = io.write(chunk)
            while (!io.isSent(end)) {
                val last = ws.last!!
                io.onMessage(frame(7, u64At19(last) + last.size - 27))
            }
        }
        assertEquals(Egress.MAX_CLIENT_BYTES, end)
        assertNull(io.failure)
        assertFailsWith<EgressException> { io.write(byteArrayOf(1)) }.also { assertEquals(EgressFailure.LIMIT, it.failure) }
    }

    @Test
    fun theTailOutlivesTheDeadlineAfterAnOrderlyClose() {
        val (ws, io) = pair(timeoutMs = 20)
        io.onMessage(frame(5, 0, byteArrayOf(4, 5, 6)))
        io.onMessage(frame(6, 3))
        io.onClosed()
        time += 21.milliseconds
        assertFalse(io.expireIfDue())
        assertContentEquals(byteArrayOf(4, 5, 6), io.readAll())
        assertEquals(-1, io.read(ByteArray(8)))
        assertNull(io.failure)
        assertFalse(ws.aborted)
    }

    @Test
    fun aZeroLengthReadSendsNoCredit() {
        val (ws, io) = pair()
        io.onMessage(frame(5, 0, byteArrayOf(1, 2)))
        assertEquals(0, io.read(ByteArray(8), 0, 0))
        assertEquals(0, ws.tags().count { it == 7 })
        assertEquals(2, io.read(ByteArray(8)))
        assertEquals(1, ws.tags().count { it == 7 })
        assertNull(io.failure)
    }

    @Test
    fun resetIsTerminal() {
        val (ws, io) = pair()
        io.onMessage(frame(8))
        assertEquals(EgressFailure.RESET, io.failure)
        assertTrue(ws.aborted)
    }

    @Test
    fun closeBeforeTheServerFinIsTruncation() {
        val (_, io) = pair()
        io.onMessage(frame(5, 0, byteArrayOf(1)))
        io.onClosed()
        assertEquals(EgressFailure.TRUNCATED, io.failure)
        assertFailsWith<EgressException> { io.read(ByteArray(8)) }
    }

    @Test
    fun deadlineFiresWithoutTrafficAndFailsPendingWrites() {
        val (ws, io) = pair(timeoutMs = 20)
        val end = io.write(ByteArray(65537))
        assertEquals(20.milliseconds, io.remaining())
        time += 21.milliseconds
        assertTrue(io.expireIfDue())
        assertTrue(ws.aborted)
        assertEquals(0.milliseconds, io.remaining())
        assertFailsWith<EgressException> { io.isSent(end) }.also { assertEquals(EgressFailure.TIMEOUT, it.failure) }
        assertFailsWith<EgressException> { io.read(ByteArray(8)) }
    }

    @Test
    fun serverLifetimeShortensTheDeadline() {
        val (_, io) = pair(timeoutMs = 240_000, lifetimeMs = 1000)
        assertEquals(1000.milliseconds, io.remaining())
        time += 1000.milliseconds
        assertTrue(io.expireIfDue())
        assertEquals(EgressFailure.TIMEOUT, io.failure)

        val (ws, waiting) = open(timeoutMs = 50)
        time += 50.milliseconds
        waiting.onMessage(hello()) // a HELLO after the deadline is not answered
        assertEquals(EgressFailure.TIMEOUT, waiting.failure)
        assertTrue(ws.sent.isEmpty())
        assertFailsWith<IllegalArgumentException> { EgressSession(FakeSocket(), 600_001, time) }
    }

    @Test
    fun writeQueueIsCappedByCountAndBytes() {
        val (ws, io) = open()
        repeat(16) { io.write(ByteArray(1)) }
        assertFailsWith<EgressException> { io.write(ByteArray(1)) }.also { assertEquals(EgressFailure.LIMIT, it.failure) }
        assertTrue(ws.aborted)

        val (ws2, io2) = open()
        assertFailsWith<EgressException> { io2.write(ByteArray(Egress.MAX_QUEUED_BYTES + 1)) }
        assertEquals(EgressFailure.LIMIT, io2.failure)
        assertTrue(ws2.aborted)

        val (_, io3) = open()
        io3.write(ByteArray(Egress.MAX_QUEUED_BYTES)) // exactly at the cap
        assertNull(io3.failure)
    }

    @Test
    fun abortDropsTheSocketWithoutReset() {
        val (ws, io) = pair()
        val end = io.write(ByteArray(65537))
        io.abort()
        assertEquals(EgressFailure.ABORTED, io.failure) // the synchronous onClosed did not turn it into truncation
        assertTrue(ws.aborted)
        assertFalse(8 in ws.tags())
        assertFailsWith<EgressException> { io.isSent(end) }
    }

    @Test
    fun aRefusedSendFailsTheSession() {
        val (ws, io) = pair()
        ws.accepting = false
        assertFailsWith<EgressException> { io.isSent(io.write(byteArrayOf(1))) }
        assertEquals(EgressFailure.SOCKET, io.failure)
        val (_, broken) = pair()
        broken.onFailure()
        assertEquals(EgressFailure.SOCKET, broken.failure)
    }

    @Test
    fun onChangeFiresForInboundEventsAndFailure() {
        var changes = 0
        val io = EgressSession(FakeSocket(), 10000, time) { changes++ }
        io.onMessage(hello())
        assertEquals(1, changes)
        io.abort()
        assertEquals(2, changes)
    }
}
