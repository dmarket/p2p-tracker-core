package com.dmarket.p2p.tracker.adapter.notary

import com.dmarket.p2p.tracker.notary.egress.Egress
import com.dmarket.p2p.tracker.notary.egress.EgressException
import com.dmarket.p2p.tracker.notary.egress.EgressFailure
import com.dmarket.p2p.tracker.notary.egress.EgressSession
import com.dmarket.p2p.tracker.notary.egress.EgressSocket
import com.dmarket.p2p.tracker.notary.egress.checkEgressUrl
import com.dmarket.p2p.tracker.notary.egress.egressSubprotocols
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The Worker frontend's WebSocket (`tlsn.notary.egress.v1`) as a [NativeProverTransport]: the notary's payload bytes
 * ride an [EgressSession] (HELLO/READY, DATA, CREDIT, FIN), the client leg the web's `connectEgressNotary` speaks.
 * Every socket event and every call of the prover's stream go to the session under one lock; a blocked call waits on
 * one condition, woken by the session's changes and bounded by its deadline.
 *
 * - [connect] returns once the Worker sent HELLO (the web's `whenReady()`); a refused upgrade keeps its status.
 * - [read] hands out the received bytes and credits them; EOF is the Worker's FIN once its tail is read.
 * - [write] returns once the bytes went out as DATA (within the 64 KiB credit window).
 * - [shutdownOutput] sends FIN after the queued writes; reading goes on.
 * - [close] aborts the session and cancels the socket, as the web aborts its channel on success, failure and cancel.
 *
 * After a session failure other than our own abort, [closeCode] is the Worker's abnormal close code or 1006, and
 * [closeReason] names the failure (`egress reset`), so the proof reads as a dropped notary session.
 */
internal class OkHttpEgressTransport private constructor(timeoutMs: Int, private val onBytes: (sent: Long, received: Long) -> Unit) :
    NotaryLink {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private lateinit var socket: WebSocket

    private var open = false
    private var protocol: String? = null
    private var upgradeStatus: Int? = null
    private var socketFailure: Throwable? = null
    private var serverCloseCode: Int? = null
    private var serverCloseReason: String? = null

    private val egressSocket = object : EgressSocket {
        override val protocol: String? get() = this@OkHttpEgressTransport.protocol

        override fun send(message: ByteArray): Boolean = socket.send(message.toByteString()).also {
            if (it) onBytes(message.size.toLong(), 0)
        }

        override fun close() {
            socket.close(NORMAL_CLOSE, null)
        }

        override fun abort() = socket.cancel()
    }

    // Every call into it holds [lock], so its onChange may signal.
    private val session = EgressSession(egressSocket, timeoutMs, onChange = { changed.signalAll() })

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) = lock.withLock {
            protocol = response.header("Sec-WebSocket-Protocol")
            open = true
            changed.signalAll()
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            onBytes(0, bytes.size.toLong())
            lock.withLock { session.onMessage(bytes.toByteArray()) }
        }

        override fun onMessage(webSocket: WebSocket, text: String) = lock.withLock { session.onText() }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            lock.withLock {
                serverCloseCode = code
                serverCloseReason = reason.ifEmpty { null }
                session.onClosed()
            }
            webSocket.close(NORMAL_CLOSE, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lock.withLock { session.onClosed() }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lock.withLock {
            socketFailure = t
            if (!open) upgradeStatus = response?.code
            session.onFailure()
            changed.signalAll()
        }
    }

    override val closeCode: Int?
        get() = lock.withLock {
            val code = serverCloseCode
            if (!droppedByWorker()) code else code?.takeUnless { it in NORMAL_CLOSES } ?: ABNORMAL_CLOSE
        }

    override val closeReason: String?
        get() = lock.withLock {
            val code = serverCloseCode
            if (droppedByWorker() && (code == null || code in NORMAL_CLOSES)) {
                "egress ${session.failure!!.name.lowercase()}"
            } else {
                serverCloseReason
            }
        }

    override fun read(buffer: ByteArray): Int = lock.withLock {
        var n = egress { session.read(buffer) }
        while (n == 0) {
            awaitChange()
            n = egress { session.read(buffer) }
        }
        n
    }

    override fun write(buffer: ByteArray, length: Int) = lock.withLock {
        val end = egress { session.write(buffer, 0, length) }
        while (!egress { session.isSent(end) }) awaitChange()
    }

    override fun shutdownOutput() = lock.withLock { egress { session.shutdownOutput() } }

    override fun close() = lock.withLock {
        session.abort()
        changed.signalAll()
    }

    /** The session ended for a reason of the Worker's or the network's, not by our own [close]. */
    private fun droppedByWorker(): Boolean = session.failure.let { it != null && it != EgressFailure.ABORTED }

    /** Waits for the session's next change, at most until its deadline; at the deadline it fails the session instead. */
    private fun awaitChange(limitNanos: Long = Long.MAX_VALUE) {
        val left = session.remaining().inWholeNanoseconds
        if (left == 0L) session.expireIfDue() else changed.awaitNanos(minOf(left, limitNanos))
    }

    private inline fun <T> egress(block: () -> T): T = try {
        block()
    } catch (e: EgressException) {
        throw IOException(e.message, e)
    }

    /** Waits up to [timeoutMs] for the `101` and HELLO; throws [NotaryConnectException] when either does not come. */
    private fun awaitReady(timeoutMs: Long) = lock.withLock {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!session.isReady) {
            // A direct notary would answer the egress offer with its own bytes: refused before it sends any.
            if (open && session.failure == null && protocol != Egress.SUBPROTOCOL) {
                session.abort()
                throw NotaryConnectException(null, "the Worker did not select ${Egress.SUBPROTOCOL}")
            }
            session.expireIfDue()
            session.failure?.let { failure ->
                val status = upgradeStatus
                val cause = socketFailure?.let { it.message ?: it::class.simpleName }
                throw NotaryConnectException(
                    status,
                    when {
                        status != null -> "the Worker answered the upgrade with HTTP $status"
                        open -> "the Worker ended the session before HELLO: ${failure.name.lowercase()}"
                        else -> "no answer to the upgrade: $cause"
                    },
                )
            }
            val left = end - System.nanoTime()
            if (left <= 0) {
                session.abort()
                throw NotaryConnectException(null, "the Worker sent no HELLO within $timeoutMs ms")
            }
            awaitChange(left)
        }
    }

    companion object {
        private const val NORMAL_CLOSE = 1000
        private const val ABNORMAL_CLOSE = 1006
        private val NORMAL_CLOSES = setOf(1000, 1005)

        /**
         * Opens the Worker frontend at [url] offering `tlsn.notary.egress.v1` and `bearer.<token>` (the DMarket token,
         * as the direct notary takes it), then waits up to [connectTimeoutMs] for the `101` and the Worker's HELLO.
         * Throws [NotaryConnectException] when the Worker refuses, does not answer, selects another subprotocol or
         * ends the session before HELLO. [timeoutMs] is the session's own deadline from now (the web's 240 s), which
         * the Worker's HELLO may shorten. [onStarted] gets the transport before the wait, so a [close] from another
         * thread ends it.
         */
        fun connect(
            client: OkHttpClient,
            url: String,
            token: String,
            connectTimeoutMs: Long,
            timeoutMs: Int = Egress.DEFAULT_TIMEOUT_MS,
            onBytes: (sent: Long, received: Long) -> Unit = { _, _ -> },
            onStarted: (OkHttpEgressTransport) -> Unit = {},
        ): OkHttpEgressTransport {
            checkEgressUrl(url)
            val protocols = egressSubprotocols(token)
            val transport = OkHttpEgressTransport(timeoutMs, onBytes)
            val request = Request.Builder().url(url).header("Sec-WebSocket-Protocol", protocols.joinToString(", ")).build()
            val socketClient = client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).callTimeout(0, TimeUnit.MILLISECONDS).build()
            transport.socket = socketClient.newWebSocket(request, transport.listener)
            onStarted(transport)
            transport.awaitReady(connectTimeoutMs)
            return transport
        }
    }
}
