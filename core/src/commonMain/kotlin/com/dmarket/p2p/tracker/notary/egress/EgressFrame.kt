package com.dmarket.p2p.tracker.notary.egress

/**
 * The frames of the Worker egress transport v1 (steam-provenance `egress-protocol/README.md`, codec
 * `egress-protocol/src/lib.rs`). One binary WebSocket message is exactly one frame; all integers are unsigned big
 * endian; the header is `version:u8 = 1, tag:u8, session:[u8;16]`.
 *
 * The client frontend (`tlsn.notary.egress.v1`) uses only HELLO/READY, DATA/FIN/CREDIT and RESET. OPEN and OPENED
 * (tags 2, 3) belong to the Worker/notary leg and are not decoded here; [EgressSession] also refuses ERROR and the
 * target channel, as the Worker does on the client leg.
 */
internal object Egress {
    const val SUBPROTOCOL = "tlsn.notary.egress.v1"
    const val MAX_DATA = 16 * 1024
    const val WINDOW = 64 * 1024
    const val MAX_FRAME = MAX_DATA + 27
    const val MAX_LIFETIME_MS = 600_000
    const val MAX_CLIENT_BYTES = 256L * 1024 * 1024
    const val DEFAULT_TIMEOUT_MS = 240_000
    const val MAX_QUEUED_WRITES = 16
    const val MAX_QUEUED_BYTES = 1024 * 1024
    const val SESSION_BYTES = 16
}

internal enum class EgressChannel { CLIENT, TARGET }

internal sealed class EgressMessage {
    data class Hello(val lifetimeMs: Int) : EgressMessage()

    data object Ready : EgressMessage()

    /** Bounded code: 1 policy, 2 connect, 3 timeout, 4 IO, 5 resource. */
    data class Error(val code: Int) : EgressMessage()

    class Data(val channel: EgressChannel, val offset: Long, val bytes: ByteArray) : EgressMessage() {
        override fun equals(other: Any?): Boolean =
            other is Data && channel == other.channel && offset == other.offset && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = (channel.hashCode() * 31 + offset.hashCode()) * 31 + bytes.contentHashCode()

        override fun toString(): String = "Data($channel, $offset, ${bytes.size} bytes)"
    }

    data class Fin(val channel: EgressChannel, val offset: Long) : EgressMessage()

    /** Cumulative bytes actually consumed by the destination, not just queued. */
    data class Credit(val channel: EgressChannel, val consumed: Long) : EgressMessage()

    data object Reset : EgressMessage()
}

/** A frame that breaks the wire contract. The message names the rule only, never frame contents. */
internal class EgressFrameException(message: String) : Exception(message)

internal class EgressFrame(val session: ByteArray, val message: EgressMessage) {
    override fun equals(other: Any?): Boolean = other is EgressFrame && session.contentEquals(other.session) && message == other.message

    override fun hashCode(): Int = session.contentHashCode() * 31 + message.hashCode()

    override fun toString(): String = "EgressFrame($message)"

    fun encode(): ByteArray {
        require(session.size == Egress.SESSION_BYTES && session.any { it != 0.toByte() }, "session")
        val body =
            when (val m = message) {
                is EgressMessage.Hello -> {
                    require(m.lifetimeMs in 1..Egress.MAX_LIFETIME_MS, "lifetime")
                    TAG_HELLO to u32(m.lifetimeMs.toLong())
                }
                EgressMessage.Ready -> TAG_READY to ByteArray(0)
                is EgressMessage.Error -> {
                    require(m.code in 1..5, "error code")
                    TAG_ERROR to byteArrayOf(m.code.toByte())
                }
                is EgressMessage.Data -> {
                    require(m.bytes.size in 1..Egress.MAX_DATA, "data length")
                    TAG_DATA to channelAndValue(m.channel, m.offset) + m.bytes
                }
                is EgressMessage.Fin -> TAG_FIN to channelAndValue(m.channel, m.offset)
                is EgressMessage.Credit -> TAG_CREDIT to channelAndValue(m.channel, m.consumed)
                EgressMessage.Reset -> TAG_RESET to ByteArray(0)
            }
        return byteArrayOf(VERSION, body.first.toByte()) + session + body.second
    }

    companion object {
        private const val VERSION: Byte = 1
        const val TAG_HELLO = 0
        const val TAG_READY = 1
        const val TAG_ERROR = 4
        const val TAG_DATA = 5
        const val TAG_FIN = 6
        const val TAG_CREDIT = 7
        const val TAG_RESET = 8

        /** Strict: truncation, trailing bytes, unknown version/tag, bad fields and oversize all fail. */
        fun decode(bytes: ByteArray): EgressFrame {
            require(bytes.size <= Egress.MAX_FRAME, "frame size")
            val r = Reader(bytes)
            require(r.byte() == 1, "version")
            val tag = r.byte()
            val session = r.take(Egress.SESSION_BYTES)
            val message =
                when (tag) {
                    TAG_HELLO -> EgressMessage.Hello(r.u32().also { require(it <= Int.MAX_VALUE, "lifetime") }.toInt())
                    TAG_READY -> EgressMessage.Ready
                    TAG_ERROR -> EgressMessage.Error(r.byte())
                    TAG_DATA, TAG_FIN, TAG_CREDIT -> {
                        val channel = EgressChannel.entries.getOrNull(r.byte()) ?: fail("channel")
                        val n = r.u64()
                        when (tag) {
                            TAG_DATA -> EgressMessage.Data(channel, n, r.take(r.left))
                            TAG_FIN -> EgressMessage.Fin(channel, n)
                            else -> EgressMessage.Credit(channel, n)
                        }
                    }
                    TAG_RESET -> EgressMessage.Reset
                    else -> fail("tag")
                }
            require(r.left == 0, "trailing bytes")
            return EgressFrame(session, message).also { it.encode() } // shares field validation with the encoder
        }

        private fun channelAndValue(channel: EgressChannel, value: Long): ByteArray {
            require(value >= 0, "value")
            return byteArrayOf(channel.ordinal.toByte()) + ByteArray(8) { (value ushr (56 - 8 * it)).toByte() }
        }

        private fun u32(value: Long): ByteArray = ByteArray(4) { (value ushr (24 - 8 * it)).toByte() }

        private fun require(ok: Boolean, rule: String) {
            if (!ok) fail(rule)
        }

        private fun fail(rule: String): Nothing = throw EgressFrameException("invalid egress frame: $rule")
    }

    private class Reader(private val bytes: ByteArray) {
        private var position = 0
        val left get() = bytes.size - position

        fun take(n: Int): ByteArray {
            require(n <= left, "truncated")
            return bytes.copyOfRange(position, position + n).also { position += n }
        }

        fun byte(): Int = take(1)[0].toInt() and 0xff

        fun u32(): Long = take(4).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }

        /** A u64 above [Long.MAX_VALUE] cannot be a valid offset (the client ceiling is 256 MiB): rejected, not wrapped. */
        fun u64(): Long {
            val raw = take(8)
            require(raw[0] >= 0, "value")
            return raw.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
        }
    }
}
