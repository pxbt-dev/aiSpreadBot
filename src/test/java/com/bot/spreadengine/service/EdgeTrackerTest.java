package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EdgeTrackerTest {

    private static final double EPS = 1e-9;

    private static EdgeTracker tracker(int minTrades, double minT) {
        return new EdgeTracker(minTrades, minT, ""); // no file
    }

    @Test
    void statsMatchHandComputation() {
        EdgeStats s = EdgeStats.of(List.of(0.1, 0.2, 0.3));
        assertEquals(3, s.n());
        assertEquals(0.2, s.mean(), EPS);
        assertEquals(0.1, s.sd(), EPS);
        assertEquals(0.2 / (0.1 / Math.sqrt(3)), s.tStat(), EPS);
        assertTrue(Double.isNaN(EdgeStats.of(List.of(0.1)).tStat()));
        assertTrue(Double.isNaN(EdgeStats.of(List.of(0.1, 0.1)).tStat()));
        assertEquals(0, EdgeStats.of(List.of()).n());
    }

    @Test
    void edgeIsReceivedMinusPaid() {
        EdgeTracker t = tracker(1, 0);
        t.recordClose("WEATHER_ARB", "tok", 5, 0.412, 1.0, 0.70);
        EdgeTracker.EdgeTrade trade = t.getTrades().get(0);
        assertEquals(0.588, trade.edge(), EPS);
        assertEquals(0.288, trade.clv(), EPS);
    }

    @Test
    void closingPriceIsLastMarkAtLeastTenSecondsBeforeClose() {
        EdgeTracker t = tracker(1, 0);
        Instant close = Instant.parse("2026-12-06T00:00:00Z");
        t.observeMark("tok", 0.40, close.minusSeconds(40));
        t.observeMark("tok", 0.55, close.minusSeconds(20));
        t.observeMark("tok", 0.97, close.minusSeconds(3)); // resolution spike, too late
        assertEquals(0.55, t.closingPrice("tok", close), EPS);
        assertTrue(Double.isNaN(t.closingPrice("unknown", close)));
    }

    @Test
    void closingPriceFallsBackToOldestMark() {
        EdgeTracker t = tracker(1, 0);
        Instant close = Instant.parse("2026-12-06T00:00:00Z");
        t.observeMark("tok", 0.60, close.minusSeconds(2));
        assertEquals(0.60, t.closingPrice("tok", close), EPS);
    }

    @Test
    void gateNeedsEnoughTradesAndSignificantEdge() {
        EdgeTracker t = tracker(10, 2.0);
        for (int i = 0; i < 9; i++) t.recordClose("MM", "tok", 1, 0.50, 0.52 + (i % 2) * 0.01, Double.NaN);
        assertFalse(t.isLiveAllowed("MM"), "9 trades is below the minimum");
        assertTrue(t.liveGateStatus("MM").contains("9/10"));
        t.recordClose("MM", "tok", 1, 0.50, 0.53, Double.NaN);
        assertTrue(t.isLiveAllowed("MM"), "10 consistently positive trades should unlock");
        assertFalse(t.isLiveAllowed("OTHER"));
    }

    @Test
    void gateRequiresHigherTWhenManyStrategiesAreTested() {
        // min t 2.0, but 5 strategies at family alpha 0.05 → Bonferroni t 2.33
        EdgeTracker t = new EdgeTracker(10, 2.0, "", 0.05, 5);
        assertEquals(2.3263, t.requiredTStat(), 1e-3);
        // edges alternate +0.03 / −0.01: mean 0.01, sd ≈ 0.0205, t ≈ 2.18 over 20 trades
        for (int i = 0; i < 20; i++) t.recordClose("MM", "tok", 1, 0.50, i % 2 == 0 ? 0.53 : 0.49, Double.NaN);
        double tStat = t.edgeStats("MM").tStat();
        assertTrue(tStat > 2.0 && tStat < 2.33, "t=" + tStat);
        assertFalse(t.isLiveAllowed("MM"), "passes plain t ≥ 2 but not the multiple-testing bar");
        assertTrue(new EdgeTracker(10, 2.0, "", 0.05, 1).requiredTStat() == 2.0, "1 test: min-t-stat binds");
    }

    @Test
    void gateStaysLockedWhenEdgeIsNoise() {
        EdgeTracker t = tracker(10, 2.0);
        for (int i = 0; i < 20; i++) t.recordClose("MM", "tok", 1, 0.50, i % 2 == 0 ? 0.60 : 0.41, Double.NaN);
        assertEquals(20, t.edgeStats("MM").n());
        assertFalse(t.isLiveAllowed("MM"));
        assertTrue(t.liveGateStatus("MM").contains("locked"));
    }

    @Test
    void tradesPersistAcrossRestarts(@TempDir Path dir) {
        String path = dir.resolve("sub/edge.jsonl").toString();
        EdgeTracker first = new EdgeTracker(1, 0, path);
        first.recordClose("MM", "tok", 2, 0.40, 0.45, 0.43);
        first.recordClose("MM", "tok", 1, 0.40, 0.38, Double.NaN);

        EdgeTracker second = new EdgeTracker(1, 0, path);
        second.load();
        assertEquals(2, second.getTrades().size());
        assertEquals(0.05, second.getTrades().get(0).edge(), EPS);
        assertEquals(0.03, second.getTrades().get(0).clv(), EPS);
        assertTrue(Double.isNaN(second.getTrades().get(1).clv()));
    }

    @Test
    void simulatedMarketMakingIsNeverCounted(@TempDir Path dir) throws Exception {
        String path = dir.resolve("edge.jsonl").toString();
        EdgeTracker first = new EdgeTracker(1, 0, path);
        PositionService ps = new PositionService();
        ps.setEdgeTracker(first);
        ps.addTrade("a", "A", "BUY", 4, 0.40, "MARKET_MAKING");
        ps.addTrade("a", "A", "SELL", 4, 0.402, "MARKET_MAKING");
        assertTrue(first.getTrades().isEmpty());

        // Trades saved before the simulator was switched off: ignored, but left in the file.
        first.recordClose("MARKET_MAKING", "tok", 2, 0.40, 0.402, Double.NaN);
        first.recordClose("WEATHER_ARB", "tok", 1, 0.40, 0.38, Double.NaN);
        EdgeTracker second = new EdgeTracker(1, 0, path);
        second.load();
        assertEquals(java.util.Set.of("WEATHER_ARB"), second.strategies());
        assertEquals(1, second.strategiesTested());
        assertFalse(second.isLiveAllowed("MARKET_MAKING"));
        assertEquals(2, java.nio.file.Files.readAllLines(Path.of(path)).size());
    }

    @Test
    void positionServiceLogsEdgeOnCloseButNotForPairLegs() {
        EdgeTracker t = tracker(1, 0);
        PositionService ps = new PositionService();
        ps.setEdgeTracker(t);

        ps.addTrade("a", "A", "BUY", 4, 0.40, "WEATHER_ARB");
        ps.addTrade("a", "A", "SELL", 4, 0.47, "WEATHER_ARB");
        assertEquals(1, t.getTrades().size());
        assertEquals(0.07, t.getTrades().get(0).edge(), EPS);

        ps.addTrade("y", "Y", "BUY", 3, 0.30, "GABAGOOL");
        ps.addTrade("y", "Y", "SELL", 3, 1.00, "GABAGOOL");
        assertEquals(1, t.getTrades().size(), "pair legs are logged per pair by GabagoolService");
    }
}
