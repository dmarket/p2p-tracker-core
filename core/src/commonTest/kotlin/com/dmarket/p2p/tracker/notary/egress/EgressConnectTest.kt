package com.dmarket.p2p.tracker.notary.egress

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class EgressConnectTest {
    @Test
    fun acceptsWssAndLoopbackWs() {
        for (url in listOf(
            "wss://worker.example/notary/egress/v1",
            "ws://127.0.0.1:8787/notary/egress/v1",
            "ws://[::1]:8787/notary/egress/v1",
            "ws://localhost/notary/egress/v1",
        )) {
            checkEgressUrl(url)
        }
    }

    @Test
    fun refusesPlainWsOffLoopbackCredentialsQueryAndFragment() {
        for (url in listOf(
            "ws://external.example/",
            "ws://10.0.0.2/",
            "wss://user:pass@worker.example/",
            "wss://user@worker.example/",
            "wss://worker.example/?token=x",
            "wss://worker.example/?",
            "wss://worker.example/#f",
            "https://worker.example/",
            "not a url",
        )) {
            val e = assertFailsWith<IllegalArgumentException>(url) { checkEgressUrl(url) }
            assertFalse(e.message.orEmpty().contains("example"), url)
        }
    }

    @Test
    fun offersTheMarkerAndTheBearerToken() {
        assertEquals(listOf("tlsn.notary.egress.v1", "bearer.user-token"), egressSubprotocols("user-token"))
        for (token in listOf("", "a,b", "a b", "é", "a\nb")) {
            val e = assertFailsWith<IllegalArgumentException> { egressSubprotocols(token) }
            assertEquals("invalid egress user token", e.message)
        }
    }
}
