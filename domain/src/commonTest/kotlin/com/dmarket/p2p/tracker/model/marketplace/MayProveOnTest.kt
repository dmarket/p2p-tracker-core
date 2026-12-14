package com.dmarket.p2p.tracker.model.marketplace

import com.dmarket.p2p.tracker.model.DealId
import kotlin.test.Test
import kotlin.test.assertEquals

/** The axis gate as one table: each watch the backend can send, with what it admits on each axis. */
class MayProveOnTest {
    private data class Row(val watch: Set<WatchTarget>, val offer: Boolean, val history: Boolean, val why: String)

    private val offer = WatchTarget.GET_TRADE_OFFER
    private val history = WatchTarget.GET_TRADE_HISTORY
    private val status = WatchTarget.GET_TRADE_STATUS
    private val unknown = WatchTarget.UNKNOWN

    private val table = listOf(
        Row(setOf(offer), offer = true, history = false, why = "the offer axis alone"),
        Row(setOf(history), offer = false, history = true, why = "the transfer axis alone"),
        Row(setOf(status), offer = false, history = true, why = "the transfer axis under its other spelling"),
        Row(setOf(offer, history), offer = false, history = true, why = "both: an escrowed trade, verified on the transfer axis"),
        Row(setOf(offer, status), offer = false, history = true, why = "both, the transfer axis spelled GetTradeStatus"),
        Row(setOf(offer, unknown), offer = true, history = false, why = "an unknown target beside a known one is ignored"),
        Row(emptySet(), offer = true, history = true, why = "fail-open: no watch names no axis"),
        Row(setOf(unknown), offer = true, history = true, why = "fail-open: nothing this build recognises"),
    )

    @Test
    fun each_watch_admits_the_axes_of_its_row() {
        for (row in table) {
            val deal = TrackedDeal(dealId = DealId("d1"), steamOfferId = null, watch = row.watch)
            assertEquals(row.offer, deal.mayProveOn(TradeStatusSource.OFFER), "offer: ${row.why}")
            assertEquals(row.history, deal.mayProveOn(TradeStatusSource.HISTORY), "history: ${row.why}")
        }
    }
}
