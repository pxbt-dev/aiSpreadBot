package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class NegRiskArbCalculatorTest {

    private static final double EPS = 1e-9;

    private static OrderBookTop ask(double price, double size) {
        return new OrderBookTop(0, 0, price, size);
    }

    private static List<Double> same(int n, double v) {
        return Collections.nCopies(n, v);
    }

    @Test
    void yesBasketUnderOneDollarIsALock() {
        List<OrderBookTop> books = List.of(ask(0.30, 100), ask(0.30, 100), ask(0.35, 100));
        NegRiskArbCalculator.Quote q = NegRiskArbCalculator.evaluate(NegRiskArbCalculator.Side.YES,
            books, same(3, 0.0), same(3, 5.0), 10.0, 0.01).orElseThrow();
        assertEquals(0.95, q.costPerUnit(), EPS);
        assertEquals(1.0, q.payoutPerUnit(), EPS);
        assertEquals(0.05, q.profitPerUnit(), EPS);
        assertEquals(10, q.shares()); // floor(10 / 0.95)
        assertEquals(0.50, q.lockedProfit(), 1e-9);
        assertTrue(q.tradable());
    }

    @Test
    void feesOnEveryLegCanKillTheLock() {
        // 0.97 before fees; at r = 0.05 the three legs add ≈ 0.0333 → cost > 1
        List<OrderBookTop> books = List.of(ask(0.32, 100), ask(0.32, 100), ask(0.33, 100));
        assertTrue(NegRiskArbCalculator.evaluate(NegRiskArbCalculator.Side.YES,
            books, same(3, 0.05), same(3, 5.0), 10.0, 0.01).isEmpty());
        // Same books with no fees is a lock
        assertTrue(NegRiskArbCalculator.evaluate(NegRiskArbCalculator.Side.YES,
            books, same(3, 0.0), same(3, 5.0), 10.0, 0.01).isPresent());
    }

    @Test
    void realFedEventPricesAreNotALock() {
        // Gamma asks seen on the Dec FOMC event: Σ = 1.003 before fees
        List<OrderBookTop> books = List.of(ask(0.001, 1000), ask(0.002, 1000), ask(0.018, 1000),
            ask(0.966, 1000), ask(0.016, 1000));
        assertTrue(NegRiskArbCalculator.evaluate(NegRiskArbCalculator.Side.YES,
            books, same(5, 0.01), same(5, 5.0), 10.0, 0.0).isEmpty());
    }

    @Test
    void noBasketPaysNMinusOne() {
        // 4 outcomes, NO asks sum to 2.90 < 3 → lock of 0.10 per unit before fees
        List<OrderBookTop> books = List.of(ask(0.70, 50), ask(0.72, 50), ask(0.73, 50), ask(0.75, 50));
        NegRiskArbCalculator.Quote q = NegRiskArbCalculator.evaluate(NegRiskArbCalculator.Side.NO,
            books, same(4, 0.0), same(4, 5.0), 20.0, 0.01).orElseThrow();
        assertEquals(3.0, q.payoutPerUnit(), EPS);
        assertEquals(2.90, q.costPerUnit(), EPS);
        assertEquals(0.10, q.profitPerUnit(), 1e-9);
        assertEquals(6, q.shares()); // floor(20 / 2.90)
        // Whichever outcome wins, 3 of the 4 NO legs pay $1
        assertEquals(q.shares() * 3.0 - q.totalCost(), q.lockedProfit(), 1e-9);
    }

    @Test
    void sharesCappedByThinnestLeg() {
        List<OrderBookTop> books = List.of(ask(0.40, 500), ask(0.50, 7));
        NegRiskArbCalculator.Quote q = NegRiskArbCalculator.evaluate(NegRiskArbCalculator.Side.YES,
            books, same(2, 0.0), same(2, 5.0), 100.0, 0.01).orElseThrow();
        assertEquals(7, q.shares());
        assertEquals(7, q.maxShares());
    }

    @Test
    void lockBelowMinimumOrderSizeIsReportedNotTraded() {
        List<OrderBookTop> books = List.of(ask(0.40, 500), ask(0.50, 500));
        // $3 buys 3 units, but every leg needs at least 5 shares
        NegRiskArbCalculator.Quote q = NegRiskArbCalculator.evaluate(NegRiskArbCalculator.Side.YES,
            books, same(2, 0.0), same(2, 5.0), 3.0, 0.01).orElseThrow();
        assertFalse(q.tradable());
        assertEquals(0, q.shares());
        assertNotNull(q.note());

        // Thin book: 3 shares on one leg
        NegRiskArbCalculator.Quote thin = NegRiskArbCalculator.evaluate(NegRiskArbCalculator.Side.YES,
            List.of(ask(0.40, 500), ask(0.50, 3)), same(2, 0.0), same(2, 5.0), 100.0, 0.01).orElseThrow();
        assertFalse(thin.tradable());
        assertTrue(thin.note().contains("thin"));
    }

    @Test
    void missingAskOnAnyLegMeansNoBasket() {
        List<OrderBookTop> books = List.of(ask(0.40, 500), OrderBookTop.EMPTY);
        Optional<NegRiskArbCalculator.Quote> q = NegRiskArbCalculator.evaluate(NegRiskArbCalculator.Side.YES,
            books, same(2, 0.0), same(2, 5.0), 100.0, 0.01);
        assertTrue(q.isEmpty());
        assertTrue(Double.isNaN(NegRiskArbCalculator.costPerUnit(books, same(2, 0.0))));
    }
}
