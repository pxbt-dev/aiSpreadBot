package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FairPriceModelTest {

    private static final double SPY = FairPriceModel.SECONDS_PER_YEAR;

    @Test
    void normCdfMatchesTables() {
        assertEquals(0.5, FairPriceModel.normCdf(0), 1e-9);
        assertEquals(0.9750021, FairPriceModel.normCdf(1.96), 1e-7);
        assertEquals(0.1586553, FairPriceModel.normCdf(-1), 1e-7);
        for (double x = -5; x <= 5; x += 0.25) {
            assertEquals(1.0, FairPriceModel.normCdf(x) + FairPriceModel.normCdf(-x), 1e-7, "symmetry at " + x);
        }
    }

    @Test
    void probUpMatchesHandComputedNd2() {
        // S=100,100, K=100,000, σ=60%, 5 minutes: d2 = 0.539175, N(d2) = 0.705117
        double tau = 5.0 / FairPriceModel.MINUTES_PER_YEAR;
        assertEquals(0.539175, FairPriceModel.d2(100_100, 100_000, 0.6, tau), 1e-6);
        assertEquals(0.705117, FairPriceModel.probUp(100_100, 100_000, 0.6, tau), 1e-6);
    }

    @Test
    void atTheMoneyIsJustUnderHalfWithZeroDrift() {
        double p = FairPriceModel.probUp(100_000, 100_000, 0.5, 15.0 / FairPriceModel.MINUTES_PER_YEAR);
        assertTrue(p < 0.5 && p > 0.499, "got " + p);
    }

    @Test
    void probUpMovesTheRightWay() {
        double tau = 5.0 / FairPriceModel.MINUTES_PER_YEAR;
        assertTrue(FairPriceModel.probUp(100_200, 100_000, 0.5, tau) > FairPriceModel.probUp(100_100, 100_000, 0.5, tau));
        // More time or more vol pulls an in-the-money window back toward 50%
        assertTrue(FairPriceModel.probUp(100_100, 100_000, 0.5, tau)
            > FairPriceModel.probUp(100_100, 100_000, 0.5, 3 * tau));
        assertTrue(FairPriceModel.probUp(100_100, 100_000, 0.4, tau)
            > FairPriceModel.probUp(100_100, 100_000, 0.8, tau));
    }

    @Test
    void expiryAndNoVolAreDigital() {
        assertEquals(1.0, FairPriceModel.probUp(100_001, 100_000, 0.5, 0));
        assertEquals(1.0, FairPriceModel.probUp(100_000, 100_000, 0.5, 0), "tie resolves Up");
        assertEquals(0.0, FairPriceModel.probUp(99_999, 100_000, 0.5, 0));
        assertEquals(0.0, FairPriceModel.probUp(99_999, 100_000, 0.0, 0.001));
        assertTrue(Double.isNaN(FairPriceModel.probUp(0, 100_000, 0.5, 0.001)));
    }

    @Test
    void twapZeroWindowIsPlainNd2() {
        double plain = FairPriceModel.probUp(100_100, 100_000, 0.6, 300 / SPY);
        assertEquals(plain, FairPriceModel.probUpTwap(100_100, 100_000, 0.6, 300, 0, Double.NaN), 1e-12);
    }

    @Test
    void twapBeforeWindowUsesShorterEffectiveTime() {
        // 300s left, 60s TWAP → effective 260s: N(d2) = 0.718806
        double p = FairPriceModel.probUpTwap(100_100, 100_000, 0.6, 300, 60, Double.NaN);
        assertEquals(0.718806, p, 1e-6);
        assertTrue(p > FairPriceModel.probUp(100_100, 100_000, 0.6, 300 / SPY), "less variance → more certain");
    }

    @Test
    void twapIsContinuousAtWindowStart() {
        double justBefore = FairPriceModel.probUpTwap(100_030, 100_000, 0.6, 60.0001, 60, Double.NaN);
        double justAfter  = FairPriceModel.probUpTwap(100_030, 100_000, 0.6, 59.9999, 60, 100_030);
        assertEquals(justBefore, justAfter, 1e-3);
    }

    @Test
    void twapInsideWindowWeighsTheFixedPart() {
        // 30s of a 60s TWAP already averaged 100,200; spot has dropped to 99,950 (below K).
        // Expected settlement ≈ 0.5·100,200 + 0.5·99,950 = 100,075 > K, so Up is still favoured.
        double p = FairPriceModel.probUpTwap(99_950, 100_000, 0.6, 30, 60, 100_200);
        assertTrue(p > 0.9, "got " + p);
        // At the bell the observed average decides it
        assertEquals(1.0, FairPriceModel.probUpTwap(99_950, 100_000, 0.6, 0, 60, 100_001));
        assertEquals(0.0, FairPriceModel.probUpTwap(100_050, 100_000, 0.6, 0, 60, 99_999));
    }
}
