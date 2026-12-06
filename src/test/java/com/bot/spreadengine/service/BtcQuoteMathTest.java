package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BtcQuoteMathTest {

    private static final double EPS = 1e-9;
    private static final double R = 0.07; // crypto taker rate

    private static OrderBookTop book(double bid, double ask) {
        return new OrderBookTop(bid, bid > 0 ? 100 : 0, ask, ask > 0 ? 100 : 0);
    }

    @Test
    void quoteBracketsFairOnTheTick() {
        BtcQuoteMath.Quote q = BtcQuoteMath.makerQuote(0.537, 0.02, 0.01, book(0.40, 0.70));
        assertEquals(0.51, q.bid(), EPS);  // floor(0.517)
        assertEquals(0.56, q.ask(), EPS);  // ceil(0.557)
        assertEquals(0.44, q.downBid(), EPS);
    }

    @Test
    void quoteIsPostOnlyAndNeverCrosses() {
        // Fair 0.60 but the book offers at 0.55: the bid is pulled to 0.54, not 0.58
        BtcQuoteMath.Quote q = BtcQuoteMath.makerQuote(0.60, 0.02, 0.01, book(0.50, 0.55));
        assertEquals(0.54, q.bid(), EPS);
        // Fair 0.30 but the book bids 0.35: the ask is pushed to 0.36, not 0.32
        q = BtcQuoteMath.makerQuote(0.30, 0.02, 0.01, book(0.35, 0.40));
        assertEquals(0.36, q.ask(), EPS);
    }

    @Test
    void quoteDropsSidesOutsideTheRange() {
        BtcQuoteMath.Quote q = BtcQuoteMath.makerQuote(0.985, 0.02, 0.01, OrderBookTop.EMPTY);
        assertTrue(q.hasBid());
        assertFalse(q.hasAsk());
        q = BtcQuoteMath.makerQuote(0.015, 0.02, 0.01, OrderBookTop.EMPTY);
        assertFalse(q.hasBid());
        assertTrue(q.hasAsk());
        assertSame(BtcQuoteMath.Quote.NONE, BtcQuoteMath.makerQuote(Double.NaN, 0.02, 0.01, OrderBookTop.EMPTY));
    }

    @Test
    void takeRuleNeedsEdgeBeyondFeeAndBuffer() {
        // ask 0.50 → fee 0.07·0.25 = 0.0175 → all-in 0.5175
        assertEquals(0.55 - 0.5175, BtcQuoteMath.takeEdge(0.55, 0.50, R), EPS);
        assertTrue(BtcQuoteMath.shouldTake(0.55, 0.50, R, 0.01));
        // 3pt raw gap is not enough once the 1.75pt fee and 1pt buffer are paid … barely
        assertFalse(BtcQuoteMath.shouldTake(0.525, 0.50, R, 0.01));
        // fee is smaller far from 0.5: ask 0.10 → fee 0.0063
        assertTrue(BtcQuoteMath.shouldTake(0.12, 0.10, R, 0.01));
        assertFalse(BtcQuoteMath.shouldTake(0.60, 0, R, 0.01), "no offer");
    }

    @Test
    void makerFillsOnlyWhenTradedThrough() {
        assertFalse(BtcQuoteMath.bidFilled(0.50, book(0.45, 0.51)), "offer above us");
        assertFalse(BtcQuoteMath.bidFilled(0.50, book(0.45, 0.50)), "offer at our price: queue, no fill");
        assertTrue(BtcQuoteMath.bidFilled(0.50, book(0.45, 0.49)), "offer through us");
        assertFalse(BtcQuoteMath.bidFilled(0, book(0.45, 0.01)), "no resting bid");

        assertFalse(BtcQuoteMath.askFilled(0.56, book(0.56, 0.60)));
        assertTrue(BtcQuoteMath.askFilled(0.56, book(0.57, 0.60)));
    }

    @Test
    void sizingIsFractionalKellyCappedAtHalf() {
        // p=0.60, c=0.50 → f* = 0.2; quarter Kelly = 0.05 of $100 = $5 → 10 shares
        assertEquals(10, BtcQuoteMath.sizeShares(0.60, 0.50, 0.25, 100, 50, 5, false));
        // asking for full Kelly is capped at half: 0.1·100 = $10 → 20 shares
        assertEquals(20, BtcQuoteMath.sizeShares(0.60, 0.50, 1.0, 100, 50, 5, false));
        // dollar cap
        assertEquals(4, BtcQuoteMath.sizeShares(0.60, 0.50, 1.0, 100, 2.0, 1, false));
        // no edge → nothing
        assertEquals(0, BtcQuoteMath.sizeShares(0.50, 0.50, 0.25, 100, 50, 1, true));
    }

    @Test
    void belowExchangeMinimumIsDroppedUnlessPaperRoundsUp() {
        // p=0.52, c=0.50 → f*=0.04, quarter → 0.01·$16.69 = $0.17 → 0 shares
        assertEquals(0, BtcQuoteMath.sizeShares(0.52, 0.50, 0.25, 16.69, 2.0, 5, false));
        assertEquals(5, BtcQuoteMath.sizeShares(0.52, 0.50, 0.25, 16.69, 3.0, 5, true));
        // …but never beyond the dollar cap
        assertEquals(0, BtcQuoteMath.sizeShares(0.52, 0.50, 0.25, 16.69, 2.0, 5, true), "5×0.50 > $2");
    }
}
