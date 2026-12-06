package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class PairArbCalculatorTest {

    private static final double EPS = 1e-9;

    private static OrderBookTop asks(double ask, double size) {
        return new OrderBookTop(0, 0, ask, size);
    }

    @Test
    void buysEqualSharesOnBothLegs() {
        // The review's example: YES 0.20 / NO 0.75. Equal dollars would give 7 YES and 2 NO;
        // equal shares must give the same count on each side.
        Optional<PairArbCalculator.Quote> q = PairArbCalculator.evaluate(
            asks(0.20, 500), asks(0.75, 500), 0.0, 3.00, 0.01);
        assertTrue(q.isPresent());
        assertEquals(3, q.get().shares()); // floor(3.00 / 0.95)
        assertEquals(0.95, q.get().costPerPair(), EPS);
        assertEquals(0.15, q.get().lockedProfit(), 1e-9);
    }

    @Test
    void payoutIsTheSameWhicheverSideWins() {
        PairArbCalculator.Quote q = PairArbCalculator.evaluate(
            asks(0.30, 100), asks(0.60, 100), 0.05, 5.00, 0.01).orElseThrow();
        double payoutIfYes = q.shares() * 1.0;
        double payoutIfNo  = q.shares() * 1.0;
        assertEquals(payoutIfYes - q.totalCost(), payoutIfNo - q.totalCost(), EPS);
        assertEquals(q.lockedProfit(), payoutIfYes - q.totalCost(), 1e-9);
    }

    @Test
    void sizesToTheThinnestBook() {
        PairArbCalculator.Quote q = PairArbCalculator.evaluate(
            asks(0.40, 3.7), asks(0.50, 1000), 0.0, 100.0, 0.01).orElseThrow();
        assertEquals(3, q.shares());
    }

    @Test
    void feesCanKillAnApparentArb() {
        // 0.48 + 0.50 = 0.98 → 2c gross. Fee at r=0.07: 0.07×0.48×0.52 + 0.07×0.5×0.5 ≈ 0.0350.
        assertTrue(PairArbCalculator.evaluate(asks(0.48, 100), asks(0.50, 100), 0.0, 10, 0.01).isPresent());
        assertTrue(PairArbCalculator.evaluate(asks(0.48, 100), asks(0.50, 100), 0.07, 10, 0.01).isEmpty());
    }

    @Test
    void mirroredBookNeverLocks() {
        // On Polymarket, NO ask = 1 − YES bid. With YES bid 0.49 / ask 0.51, NO ask = 0.51:
        // asks sum to 1.02 even though the midpoints sum to exactly 1.00.
        assertTrue(PairArbCalculator.evaluate(asks(0.51, 100), asks(0.51, 100), 0.0, 10, 0.0).isEmpty());
    }

    @Test
    void rejectsMissingAsksOrTinyBudget() {
        assertTrue(PairArbCalculator.evaluate(asks(0.40, 100), OrderBookTop.EMPTY, 0.0, 10, 0.01).isEmpty());
        assertTrue(PairArbCalculator.evaluate(asks(0.40, 100), asks(0.40, 100), 0.0, 0.50, 0.01).isEmpty());
    }

    @Test
    void equalSharesHelper() {
        assertEquals(10, PairArbCalculator.equalShares(9.5, 0.95, 50, 50));
        assertEquals(4,  PairArbCalculator.equalShares(100, 0.95, 4.9, 50));
        assertEquals(0,  PairArbCalculator.equalShares(0, 0.95, 50, 50));
    }

    @Test
    void orderBookTopFindsBestLevelsRegardlessOfSortOrder() {
        Map<String, Object> book = Map.of(
            "bids", List.of(Map.of("price", "0.40", "size", "10"), Map.of("price", "0.45", "size", "7")),
            "asks", List.of(Map.of("price", "0.60", "size", "3"), Map.of("price", "0.52", "size", "12")));
        OrderBookTop top = OrderBookTop.fromBook(book);
        assertEquals(0.45, top.bestBid(), EPS);
        assertEquals(7, top.bidSize(), EPS);
        assertEquals(0.52, top.bestAsk(), EPS);
        assertEquals(12, top.askSize(), EPS);
        assertFalse(OrderBookTop.fromBook(Map.of()).hasAsk());
    }
}
