package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class RiskOfRuinTest {

    @Test
    void losingStreakOddsMatchTheStandardTable() {
        // 40% win rate: P(lose 6 in a row) somewhere in n trades
        assertEquals(0.0467, RiskOfRuin.probLosingStreak(0.6, 6, 6), 1e-4);
        assertEquals(0.3633, RiskOfRuin.probLosingStreak(0.6, 6, 25), 1e-4);
        assertEquals(0.6276, RiskOfRuin.probLosingStreak(0.6, 6, 50), 1e-4);
        assertEquals(0.8726, RiskOfRuin.probLosingStreak(0.6, 6, 100), 1e-4);
        // 60% win rate over 100 trades
        assertEquals(0.2125, RiskOfRuin.probLosingStreak(0.4, 6, 100), 1e-4);
        assertEquals(0.0, RiskOfRuin.probLosingStreak(0.6, 6, 5));
    }

    @Test
    void lossesToDrawdownCompoundsOnWhatIsLeft() {
        // 8 losses at 1% = 7.73% down; 3 at 3% = 8.73%
        assertEquals(8, RiskOfRuin.lossesToDrawdown(0.01, 0.077));
        assertEquals(3, RiskOfRuin.lossesToDrawdown(0.03, 0.077));
        // Kill switch (40% below start) at 2% a trade takes 26 straight losses; at 15% only 4
        assertEquals(26, RiskOfRuin.lossesToDrawdown(0.02, 0.40));
        assertEquals(4, RiskOfRuin.lossesToDrawdown(0.15, 0.40));
    }

    @Test
    void sameEdgeDifferentRiskGivesVeryDifferentDrawdownOdds() {
        // 40% win at +2R, 60% loss at −1R; P(20% drawdown from the peak within 100 trades)
        double[] r = {2, 2, -1, -1, -1};
        int sims = 100_000;
        assertEquals(0.0228, RiskOfRuin.fixedFraction(r, 0.01, 0.20, 0.40, 100, sims, new Random(1)).pDrawdown(), 0.005);
        assertEquals(0.4125, RiskOfRuin.fixedFraction(r, 0.02, 0.20, 0.40, 100, sims, new Random(2)).pDrawdown(), 0.01);
        assertEquals(0.7919, RiskOfRuin.fixedFraction(r, 0.03, 0.20, 0.40, 100, sims, new Random(3)).pDrawdown(), 0.01);
    }

    @Test
    void fixedStakeRuinFallsAsBankrollGrows() {
        // Coin flip, ±$2.50 a trade (5 shares at 0.50)
        double[] pnl = {2.5, -2.5};
        double small = RiskOfRuin.fixedStakeRuin(pnl, 16.69, 0.40, 100, 20_000, new Random(4));
        double big = RiskOfRuin.fixedStakeRuin(pnl, 250, 0.40, 100, 20_000, new Random(4));
        assertTrue(small > 0.5, "3 net losses trip the kill switch on $16.69: " + small);
        assertTrue(big < 0.01, "$250 bankroll: " + big);
        assertEquals(1.0, RiskOfRuin.fixedStakeRuin(new double[]{-1}, 10, 0.40, 100, 100, new Random(5)));
    }

    @Test
    void bankrollForMinStake() {
        assertEquals(125.0, RiskOfRuin.bankrollForMinStake(5, 0.50, 0.02), 1e-9);
        assertEquals(250.0, RiskOfRuin.bankrollForMinStake(5, 0.50, 0.01), 1e-9);
    }

    @Test
    @SuppressWarnings("unchecked")
    void serviceSummarisesEachStrategy() {
        EdgeTracker edge = new EdgeTracker(100, 2.0, "");
        for (int i = 0; i < 20; i++) {
            boolean win = i % 5 < 2; // 40% wins
            edge.recordClose("TEST", "tok", 5, 0.50, win ? 1.0 : 0.0, Double.NaN);
        }
        for (int i = 0; i < 3; i++) edge.recordClose("FEW", "tok", 5, 0.50, 1.0, Double.NaN);
        PositionService positions = new PositionService(16.69);
        RiskOfRuinService svc = new RiskOfRuinService(edge, positions);
        svc.sims = 2000;

        Map<String, Object> out = svc.summary();
        assertEquals(125.0, out.get("bankrollForMinStakeAt50"));
        Map<String, Object> rows = (Map<String, Object>) out.get("strategies");
        Map<String, Object> few = (Map<String, Object>) rows.get("FEW");
        assertEquals(false, few.get("enough"));

        Map<String, Object> t = (Map<String, Object>) rows.get("TEST");
        assertEquals(true, t.get("enough"));
        assertEquals(0.4, (double) t.get("winRate"), 1e-9);
        assertEquals(1.0, (double) t.get("avgWinR"), 1e-9);
        assertEquals(-1.0, (double) t.get("avgLossR"), 1e-9);
        assertEquals(3, t.get("longestLosingStreak"));
        // 5 shares at 0.50 on $16.69 = ~15% a trade
        assertEquals(0.1498, (double) t.get("minStakePct"), 1e-3);
        Map<String, Object> fixed = (Map<String, Object>) t.get("fixedRisk");
        double kill1 = (double) ((Map<String, Object>) fixed.get("1%")).get("pKill");
        double killMin = (double) ((Map<String, Object>) t.get("minStake")).get("pKill");
        assertTrue(killMin > kill1, "min stake is far riskier than 1%: " + killMin + " vs " + kill1);
        assertNotNull(t.get("minStakeBankrollRuin"));
        // Second call inside the refresh window is served from cache
        assertSame(out, svc.summary());
        assertEquals(List.of("FEW", "TEST"), List.copyOf(rows.keySet()));
    }
}
