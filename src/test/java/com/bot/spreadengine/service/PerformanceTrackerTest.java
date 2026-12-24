package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class PerformanceTrackerTest {

    @Test
    void realRoundTripShowsUpInTheStrategyBreakdown() {
        PerformanceTracker perf = new PerformanceTracker();
        PositionService positions = new PositionService();
        positions.setPerformanceTracker(perf);

        positions.addTrade("T1", "Will X win?", "BUY", 5, 0.40, "WEATHER_ARB");
        positions.addTrade("T1", "Will X win?", "SELL", 5, 0.42, "WEATHER_ARB");

        double[] s = perf.getStrategyStats().get("WEATHER_ARB");
        assertNotNull(s);
        assertEquals(1, s[0], 1e-9, "one win");
        assertEquals(1, s[1], 1e-9, "one trade");
        assertEquals(0.10, s[2], 1e-9);
        assertEquals("Will X win?", perf.nameOf("T1"));
    }

    @Test
    void simulatedMarketMakingIsNeverCounted(@TempDir Path dir) throws Exception {
        PerformanceTracker perf = new PerformanceTracker();
        perf.logPath = dir.resolve("performance.jsonl").toString();
        PositionService positions = new PositionService();
        positions.setPerformanceTracker(perf);
        positions.addTrade("T1", "Will X win?", "BUY", 5, 0.40, "MARKET_MAKING");
        positions.addTrade("T1", "Will X win?", "SELL", 5, 0.42, "MARKET_MAKING");
        assertTrue(perf.getAllStats().isEmpty());

        // Closes saved before the simulator was switched off: ignored, but left in the file.
        perf.record("T1", "Will X win?", 0.10, "MARKET_MAKING", false);
        perf.record("T2", "BTC 5m Up", -0.25, "BTC_FAIR_VALUE", false);
        PerformanceTracker after = new PerformanceTracker();
        after.logPath = perf.logPath;
        after.load();
        assertEquals(java.util.Set.of("BTC_FAIR_VALUE"), after.getStrategyStats().keySet());
        assertEquals(java.util.Set.of("T2"), after.getAllStats().keySet());
        assertEquals(2, java.nio.file.Files.readAllLines(Path.of(perf.logPath)).size());
    }

    @Test
    void btcSettlementIsCountedUnderItsOwnStrategy() {
        PerformanceTracker perf = new PerformanceTracker();
        PositionService positions = new PositionService();
        positions.setPerformanceTracker(perf);

        positions.addTrade("UP", "BTC 5m Up", "BUY", 5, 0.05, BtcFairValueStrategy.POSITION_TAG);
        positions.addTrade("UP", "BTC 5m Up", "SELL", 5, 0.0, BtcFairValueStrategy.POSITION_TAG);

        double[] btc = perf.getStrategyStats().get(BtcFairValueStrategy.POSITION_TAG);
        assertEquals(0, btc[0], 1e-9);
        assertEquals(1, btc[1], 1e-9);
        assertEquals(-0.25, btc[2], 1e-9);
    }

    @Test
    void pairLegsAreLeftToGabagoolSoAPairIsOneTrade() {
        PerformanceTracker perf = new PerformanceTracker();
        PositionService positions = new PositionService();
        positions.setPerformanceTracker(perf);

        positions.addTrade("Y", "Q [YES]", "BUY", 5, 0.45, "STRUCTURAL_ARB");
        positions.addTrade("Y", "Q [YES]", "SELL", 5, 1.0, "STRUCTURAL_ARB");
        assertNull(perf.getStrategyStats().get("STRUCTURAL_ARB"));
    }

    @Test
    void statsSurviveARestart(@TempDir Path dir) {
        String path = dir.resolve("performance.jsonl").toString();
        PerformanceTracker before = new PerformanceTracker();
        before.logPath = path;
        before.record("T1", "Will X win?", 0.10, "WEATHER_ARB", false);
        before.record("T2", "BTC 5m Up", -0.25, "BTC_FAIR_VALUE", false);

        PerformanceTracker after = new PerformanceTracker();
        after.logPath = path;
        after.load();
        assertEquals(1, after.getStrategyStats().get("WEATHER_ARB")[1], 1e-9);
        assertEquals(-0.25, after.getStrategyStats().get("BTC_FAIR_VALUE")[2], 1e-9);
        assertEquals("BTC 5m Up", after.nameOf("T2"));
        assertEquals(2, after.getAllStats().size());
    }

    @Test
    void stopLossCooldownDoesNotCountASecondTrade() {
        PerformanceTracker perf = new PerformanceTracker();
        perf.record("T1", "Will X win?", -0.10, "WEATHER_ARB", false);
        perf.startCooldown("T1");
        assertTrue(perf.isOnCooldown("T1"));
        assertEquals(1, perf.getAllStats().get("T1").trades());
    }
}
