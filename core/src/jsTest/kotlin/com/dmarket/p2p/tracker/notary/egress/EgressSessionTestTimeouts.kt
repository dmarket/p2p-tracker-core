package com.dmarket.p2p.tracker.notary.egress

// The two client-ceiling tests in EgressSessionTest push 256 MiB through the session in one synchronous loop:
// a few hundred ms on a fast machine, well over mocha's 2 s default on a starved CI box. kotlin.test has no
// per-test timeout and its test functions cannot see the mocha context, so this root hook gives exactly those
// two tests, matched by full title, their own timeout. Every other test keeps the default.
@OptIn(ExperimentalStdlibApi::class)
@Suppress("DEPRECATION", "unused")
@EagerInitialization
private val ceilingTestTimeouts: Unit = js(
    """
    beforeEach(function () {
        var slow = [
            'com.dmarket.p2p.tracker.notary.egress EgressSessionTest receivingBeyondTheClientCeilingFails',
            'com.dmarket.p2p.tracker.notary.egress EgressSessionTest writingBeyondTheClientCeilingFails'
        ];
        if (slow.indexOf(this.currentTest.fullTitle()) >= 0) this.currentTest.timeout(60000);
    })
    """,
)
