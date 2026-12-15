package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Reference values from quant-trading-math (scipy) doctests. */
class SignificanceMathTest {

    @Test
    void normalCdfAndInverse() {
        assertEquals(0.5, SignificanceMath.normalCdf(0), 1e-7);
        assertEquals(0.9031995154, SignificanceMath.normalCdf(1.3), 1e-6);
        assertEquals(2.3263478740, SignificanceMath.inverseNormalCdf(0.99), 1e-7);
        assertEquals(-1.6448536270, SignificanceMath.inverseNormalCdf(0.05), 1e-7);
        for (double p : new double[]{0.001, 0.02, 0.3, 0.5, 0.8, 0.999}) {
            assertEquals(p, SignificanceMath.normalCdf(SignificanceMath.inverseNormalCdf(p)), 1e-6);
        }
    }

    @Test
    void bonferroniRaisesTheBarWithMoreTests() {
        assertEquals(1.6448536, SignificanceMath.bonferroniT(0.05, 1), 1e-6);
        assertEquals(2.3263479, SignificanceMath.bonferroniT(0.05, 5), 1e-6);
        assertTrue(Double.isNaN(SignificanceMath.bonferroniT(0.0, 5)));
    }

    @Test
    void expectedMaxSharpeMatchesReference() {
        assertEquals(1.1381515, SignificanceMath.expectedMaxSharpe(50, 0.5), 1e-6);
        assertEquals(0.0, SignificanceMath.expectedMaxSharpe(1, 0.5));
    }

    @Test
    void psrMatchesReference() {
        // SR 0.1 over 100 obs, normal → 0.8395; SR 0.2 vs 0.05, 60 obs, skew −1.5, kurt 6 → 0.8393
        var normal = new SignificanceMath.Moments(100, 0.1, 1.0, 0.0, 3.0);
        assertEquals(0.8395254, SignificanceMath.probabilisticSharpe(normal, 0.0), 1e-6);
        var skewed = new SignificanceMath.Moments(60, 0.2, 1.0, -1.5, 6.0);
        assertEquals(0.8393114, SignificanceMath.probabilisticSharpe(skewed, 0.05), 1e-6);
    }

    @Test
    void momentsMatchScipy() {
        var m = SignificanceMath.moments(List.of(0.1, -0.9, 0.1, 0.1, 0.2, 0.1, -0.05));
        assertEquals(7, m.n());
        assertEquals(-1.8910056, m.skew(), 1e-6);
        assertEquals(4.8268571, m.kurtosis(), 1e-6);
    }

    @Test
    void negativeSkewMakesFavouriteBuyingLessConvincing() {
        // Buy a 0.90 favourite at 0.89 all-in: +0.11 nine times in ten, −0.89 once.
        List<Double> edges = new ArrayList<>();
        for (int i = 0; i < 200; i++) edges.add(i % 10 == 9 ? -0.89 : 0.11);
        var m = SignificanceMath.moments(edges);
        double t = SignificanceMath.sharpeTStat(m.sharpe(), m.n());
        double z = SignificanceMath.psrZ(m, 0.0);
        assertTrue(z < t, "skew-adjusted z " + z + " should be below plain t " + t);
    }
}
