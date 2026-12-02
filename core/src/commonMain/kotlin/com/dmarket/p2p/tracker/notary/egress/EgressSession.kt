package com.dmarket.p2p.tracker.notary.egress

import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** One WebSocket to the Worker frontend, as [EgressSession] sees it. The owner feeds its events to the session. */
internal interface EgressSocket {
    /** The subprotocol the server selected in its `101`, `null` when none. */
    val protocol: String?

    /** Queues one binary message; `false` when the socket can no longer send. */
    fun send(message: ByteArray): Boolean

    /** Orderly close, once both directions have sent FIN. */
    fun close()

    /** Drops the connection at once. Idempotent; may report the close back synchronously. */
    fun abort()
}

/** Why a session ended. Bounded on purpose: no frame contents, URL or token ever reach a message. */
internal enum class EgressFailure { TIMEOUT, INVALID_FRAME, SUBPROTOCOL, TRUNCATED, RESET, LIMIT, SOCKET, CLOSED, ABORTED }

internal class EgressException(val failure: EgressFailure) : Exception("egress session failed: ${failure.name.lowercase()}")

/**
 * The client leg of `tlsn.notary.egress.v1` (steam-provenance `egress-protocol/README.md`; behaviour of
 * `client-wasm/ts/src/egress.ts`'s `EgressIoChannel`): HELLO -> READY, then a byte stream on channel 0 with
 * contiguous offsets, 64 KiB consumption credit each way, directional FIN, and a terminal failure on anything else.
 *
 * Not thread-safe and never blocks: the owner serializes every call (socket events and app calls under one lock)
 * and waits on its own condition, woken by [onChange] and timed by [remaining].
 *
 * - Inbound: [onMessage] (binary), [onText], [onClosed], [onFailure]. A close before the server's FIN is
 *   truncation; after it, the queued tail stays readable.
 * - [read] hands out received bytes and credits what it handed out (credit means consumed, not received).
 * - [write] copies into a queue of at most [Egress.MAX_QUEUED_WRITES] writes and [Egress.MAX_QUEUED_BYTES], sent
 *   as DATA within the window; a write is on the socket once [isSent] holds for the offset it returned.
 * - [shutdownOutput] sends FIN after the queue drains. The server's FIN does not end the session: the proof and
 *   the phase-two signing follow on the same socket.
 * - [abort] drops the socket (no RESET sent); an inbound RESET is terminal.
 * - The deadline is the earlier of start + `timeoutMs` and HELLO + the server's lifetime; [expireIfDue] fails the
 *   session once it has passed, with or without other calls.
 */
internal class EgressSession(
    private val socket: EgressSocket,
    timeoutMs: Int = Egress.DEFAULT_TIMEOUT_MS,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    /** Called after every inbound event and on failure: something may have become readable, sent or failed. */
    private val onChange: () -> Unit = {},
) {
    init {
        require(timeoutMs in 1..Egress.MAX_LIFETIME_MS) { "egress timeout must be between 1 and 600000 ms" }
    }

    private var deadline: ComparableTimeMark = timeSource.markNow() + timeoutMs.milliseconds
    private var session: ByteArray? = null

    private val ring = ByteArray(Egress.WINDOW)
    private var position = 0
    private var queued = 0
    private var received = 0L
    private var consumed = 0L
    private var finReceived = false

    private val writes = ArrayDeque<ByteArray>()
    private var headOffset = 0
    private var queuedBytes = 0
    private var accepted = 0L
    private var sent = 0L
    private var acknowledged = 0L
    private var shutdownRequested = false
    private var finSent = false

    private var closed = false

    /** Why the session ended, `null` while it lives. */
    var failure: EgressFailure? = null
        private set

    /** HELLO arrived and READY went out. */
    val isReady: Boolean get() = session != null && failure == null

    /** Time left before the deadline, zero once it has passed. */
    fun remaining(): Duration = (-deadline.elapsedNow()).coerceAtLeast(Duration.ZERO)

    /**
     * Fails the session with [EgressFailure.TIMEOUT] once the deadline has passed; `true` when it has failed. A socket
     * closed after the server's FIN ended orderly: the deadline no longer applies and the tail stays readable.
     */
    fun expireIfDue(): Boolean {
        if (failure == null && !closed && deadline.hasPassedNow()) fail(EgressFailure.TIMEOUT)
        return failure != null
    }

    fun onMessage(bytes: ByteArray) {
        if (failure != null || closed) return
        if (!expireIfDue()) {
            try {
                receive(EgressFrame.decode(bytes))
            } catch (_: EgressFrameException) {
                fail(EgressFailure.INVALID_FRAME)
            }
        }
        onChange()
    }

    fun onText() {
        if (failure == null && !closed) fail(EgressFailure.INVALID_FRAME)
    }

    fun onClosed() {
        if (failure != null || closed) return
        if (!finReceived) {
            fail(EgressFailure.TRUNCATED)
            return
        }
        closed = true
        onChange()
    }

    fun onFailure() {
        if (failure == null) fail(EgressFailure.SOCKET)
    }

    /** Copies up to [length] received bytes into [buffer]: the count, 0 when none yet, -1 at the server's FIN. */
    fun read(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset): Int {
        check()
        if (queued == 0) return if (finReceived) -1 else 0
        val n = minOf(queued, length)
        if (n == 0) return 0 // an unchanged CREDIT is terminal for the peer
        val first = minOf(n, Egress.WINDOW - position)
        ring.copyInto(buffer, offset, position, position + first)
        ring.copyInto(buffer, offset + first, 0, n - first)
        position = (position + n) % Egress.WINDOW
        queued -= n
        consumed += n
        if (!closed) send(EgressMessage.Credit(EgressChannel.CLIENT, consumed))
        return n
    }

    /** Queues a copy of the bytes; returns the stream offset at which they are all sent (see [isSent]). */
    fun write(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Long {
        check()
        if (shutdownRequested || closed) throw EgressException(EgressFailure.CLOSED)
        if (length == 0) return accepted
        if (writes.size >= Egress.MAX_QUEUED_WRITES ||
            queuedBytes + length > Egress.MAX_QUEUED_BYTES ||
            accepted + length > Egress.MAX_CLIENT_BYTES
        ) {
            fail(EgressFailure.LIMIT)
            check()
        }
        writes.addLast(bytes.copyOfRange(offset, offset + length))
        queuedBytes += length
        accepted += length
        pump()
        return accepted
    }

    /** Whether everything up to [end] went out as DATA; throws once that can no longer happen. */
    fun isSent(end: Long): Boolean {
        if (sent >= end) return true
        check()
        if (closed) throw EgressException(EgressFailure.CLOSED)
        return false
    }

    /** Sends FIN once the queued writes are out. Reading continues. */
    fun shutdownOutput() {
        check()
        shutdownRequested = true
        pump()
    }

    fun abort() {
        if (failure == null) fail(EgressFailure.ABORTED)
    }

    private fun check() {
        expireIfDue()
        failure?.let { throw EgressException(it) }
    }

    private fun receive(frame: EgressFrame) {
        val nonce = session
        if (nonce == null) {
            // The marker is checked here, as egress.ts does: a direct notary must never be fed egress framing.
            if (socket.protocol != Egress.SUBPROTOCOL) return fail(EgressFailure.SUBPROTOCOL)
            val hello = frame.message as? EgressMessage.Hello ?: return fail(EgressFailure.INVALID_FRAME)
            session = frame.session
            val helloDeadline = timeSource.markNow() + hello.lifetimeMs.milliseconds
            if (helloDeadline < deadline) deadline = helloDeadline
            if (send(EgressMessage.Ready)) pump()
            return
        }
        if (!frame.session.contentEquals(nonce)) return fail(EgressFailure.INVALID_FRAME)
        when (val m = frame.message) {
            is EgressMessage.Data -> {
                val size = m.bytes.size
                val ok =
                    m.channel == EgressChannel.CLIENT &&
                        !finReceived &&
                        m.offset == received &&
                        received + size <= Egress.MAX_CLIENT_BYTES &&
                        received + size - consumed <= Egress.WINDOW &&
                        queued + size <= Egress.WINDOW
                if (!ok) return fail(EgressFailure.INVALID_FRAME)
                val end = (position + queued) % Egress.WINDOW
                val first = minOf(size, Egress.WINDOW - end)
                m.bytes.copyInto(ring, end, 0, first)
                m.bytes.copyInto(ring, 0, first, size)
                queued += size
                received += size
            }
            is EgressMessage.Fin -> {
                if (m.channel != EgressChannel.CLIENT || finReceived || m.offset != received) {
                    return fail(EgressFailure.INVALID_FRAME)
                }
                finReceived = true
                if (finSent) socket.close()
            }
            is EgressMessage.Credit -> {
                if (m.channel != EgressChannel.CLIENT || m.consumed <= acknowledged || m.consumed > sent) {
                    return fail(EgressFailure.INVALID_FRAME)
                }
                acknowledged = m.consumed
                pump()
            }
            EgressMessage.Reset -> fail(EgressFailure.RESET)
            // A second HELLO, READY from the server, ERROR or a target control: not the client leg.
            else -> fail(EgressFailure.INVALID_FRAME)
        }
    }

    private fun pump() {
        if (session == null || failure != null || closed) return
        while (writes.isNotEmpty()) {
            val head = writes.first()
            val n = minOf(Egress.MAX_DATA, head.size - headOffset, (Egress.WINDOW - (sent - acknowledged)).toInt())
            if (n == 0) return
            if (!send(EgressMessage.Data(EgressChannel.CLIENT, sent, head.copyOfRange(headOffset, headOffset + n)))) return
            sent += n
            headOffset += n
            if (headOffset == head.size) {
                writes.removeFirst()
                queuedBytes -= head.size
                headOffset = 0
            }
        }
        if (shutdownRequested && !finSent) {
            if (!send(EgressMessage.Fin(EgressChannel.CLIENT, sent))) return
            finSent = true
            if (finReceived) socket.close()
        }
    }

    private fun send(message: EgressMessage): Boolean {
        val ok = runCatching { socket.send(EgressFrame(session!!, message).encode()) }.getOrDefault(false)
        if (!ok) fail(EgressFailure.SOCKET)
        return ok
    }

    private fun fail(reason: EgressFailure) {
        if (failure != null) return
        failure = reason // before abort(): the socket may report its close back synchronously
        queued = 0
        writes.clear()
        queuedBytes = 0
        runCatching { socket.abort() }
        onChange()
    }
}
