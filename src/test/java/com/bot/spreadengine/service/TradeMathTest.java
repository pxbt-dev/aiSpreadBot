package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class TradeMathTest {

    private static final double EPS = 1e-9;

    @Test
    void evUsesAllInCost() {
        // p = 0.60, ask 0.50, r 0.05 → cost 0.5125 → EV = 0.6/0.5125 − 1
        double cost = FeeModel.effectiveBuyPrice(0.50, 0.05);
        assertEquals(0.5125, cost, EPS);
        assertEquals(0.6 / 0.5125 - 1, TradeMath.expectedValuePerDollar(0.60, cost), EPS);
        // Fair price + fee is negative EV
        assertTrue(TradeMath.expectedValuePerDollar(0.50, cost) < 0);
    }

    @Test
    void kellyMatchesClassicFormula() {
        // f* = (p·b − q)/b with b = (1−c)/c equals (p − c)/(1 − c)
        double p = 0.6, c = 0.5;
        double b = (1 - c) / c;
        assertEquals((p * b - (1 - p)) / b, TradeMath.kellyFraction(p, c), EPS);
        assertEquals(0.2, TradeMath.kellyFraction(p, c), EPS);
    }

    @Test
    void kellyIsZeroWithoutEdge() {
        assertEquals(0.0, TradeMath.kellyFraction(0.4, 0.5), EPS);
        assertEquals(0.0, TradeMath.kellyFraction(0.6, 1.0), EPS);
    }
}
