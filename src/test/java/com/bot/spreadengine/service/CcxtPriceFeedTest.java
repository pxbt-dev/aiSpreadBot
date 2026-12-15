package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class CcxtPriceFeedTest {

    private static final Instant T0 = Instant.parse("2026-12-10T12:00:00Z");

    private static CcxtPriceFeed.Quote q(String ex, double px, int ageSec) {
        return new CcxtPriceFeed.Quote(ex, px, T0.minusSeconds(ageSec));
    }

    private static CcxtPriceFeed feed(boolean requireRef, CcxtPriceFeed.TickerSource src) {
        return new CcxtPriceFeed(true, "kraken,bitstamp,gemini", "BTC/USD", 10, 2, 25, requireRef, src);
    }

    @Test
    void medianOfOddAndEvenCounts() {
        assertEquals(2.0, CcxtPriceFeed.median(new double[]{1, 2, 9}), 1e-12);
        assertEquals(2.5, CcxtPriceFeed.median(new double[]{1, 2, 3, 9}), 1e-12);
        assertTrue(Double.isNaN(CcxtPriceFeed.median(new double[]{})));
    }

    @Test
    void consensusIgnoresStaleQuotesAndNeedsMinVenues() {
        var quotes = List.of(q("kraken", 100_000, 1), q("bitstamp", 100_020, 2), q("gemini", 90_000, 30));
        var c = CcxtPriceFeed.consensus(quotes, T0, 10, 2).orElseThrow();
        assertEquals(2, c.venues(), "30s-old gemini quote is dropped");
        assertEquals(100_010, c.median(), 1e-9);
        assertEquals(2.0, c.rangeBps(), 0.01);

        assertTrue(CcxtPriceFeed.consensus(quotes, T0, 10, 3).isEmpty(), "only 2 fresh venues");
    }

    @Test
    void medianShrugsOffOneBadVenue() {
        var quotes = List.of(q("a", 100_000, 0), q("b", 100_010, 0), q("c", 50_000, 0));
        assertEquals(100_000, CcxtPriceFeed.consensus(quotes, T0, 10, 2).orElseThrow().median(), 1e-9);
    }

    @Test
    void assessFlagsDivergenceAboveThreshold() {
        var ref = Optional.of(new CcxtPriceFeed.Consensus(100_000, 3, 1.0, T0));
        var ok = CcxtPriceFeed.assess(100_200, ref, 25, false);
        assertEquals(CcxtPriceFeed.CheckStatus.OK, ok.status());
        assertEquals(20.0, ok.bps(), 1e-9);
        assertFalse(ok.blocks());

        var bad = CcxtPriceFeed.assess(99_700, ref, 25, false);
        assertEquals(CcxtPriceFeed.CheckStatus.DIVERGED, bad.status());
        assertTrue(bad.blocks());
    }

    @Test
    void missingReferenceFailsOpenUnlessRequired() {
        assertFalse(CcxtPriceFeed.assess(100_000, Optional.empty(), 25, false).blocks());
        assertEquals(CcxtPriceFeed.CheckStatus.NO_REFERENCE,
            CcxtPriceFeed.assess(100_000, Optional.empty(), 25, false).status());
        assertTrue(CcxtPriceFeed.assess(100_000, Optional.empty(), 25, true).blocks());
    }

    @Test
    void pollRecordsPricesAndErrorsFromSource() {
        Map<String, CompletableFuture<Double>> answers = new ConcurrentHashMap<>(Map.of(
            "kraken", CompletableFuture.completedFuture(100_000.0),
            "bitstamp", CompletableFuture.completedFuture(100_030.0),
            "gemini", CompletableFuture.failedFuture(new RuntimeException("boom"))));
        CcxtPriceFeed f = feed(false, (ex, sym) -> {
            assertEquals("BTC/USD", sym);
            return answers.get(ex);
        });
        f.poll();
        var c = f.consensus(Instant.now()).orElseThrow();
        assertEquals(2, c.venues());
        assertEquals(100_015, c.median(), 1e-9);

        @SuppressWarnings("unchecked")
        var venues = (Map<String, Map<String, Object>>) f.status(Instant.now()).get("venues");
        assertNotNull(venues.get("gemini").get("error"));
        assertNull(venues.get("kraken").get("error"));
    }

    @Test
    void ccxtSourceIsNotCheckedAgainstItself() {
        CcxtPriceFeed f = feed(true, (ex, sym) -> CompletableFuture.completedFuture(1.0));
        assertEquals(CcxtPriceFeed.CheckStatus.SKIPPED, f.check(50_000, "ccxt", T0).status());
    }

    @Test
    void strategySkipsWindowWhenOpenPrintDiverges() {
        CcxtPriceFeed ccxt = feed(false, (ex, sym) -> CompletableFuture.completedFuture(null));
        Instant open = Instant.now().minusSeconds(1);
        ccxt.record(new CcxtPriceFeed.Quote("kraken", 100_000, open));
        ccxt.record(new CcxtPriceFeed.Quote("bitstamp", 100_010, open));
        BtcPriceFeed btc = new BtcPriceFeed(WebClient.builder(), "", ccxt);
        BtcFairValueStrategy strategy = new BtcFairValueStrategy(btc, mock(PolymarketService.class),
            new PositionService(), new EdgeTracker(100, 2.0, ""), new PerformanceTracker(), new FeeModel(),
            mock(SimpMessagingTemplate.class));

        // Glitchy primary print 1% away from the other venues at the open
        btc.add(new BtcPriceFeed.Sample(open, 101_000, "coinbase"));
        var bad = new BtcFairValueStrategy.Window(new BtcUpDownMarket("btc-updown-5m-a", 5, open, open.plusSeconds(300),
            "UP", "DOWN", 0.01, 5));
        strategy.captureStrike(bad, open.plusSeconds(1));
        assertTrue(bad.strikeMissed);
        assertTrue(Double.isNaN(bad.strike));

        // Agreeing print → strike captured as before
        BtcPriceFeed btc2 = new BtcPriceFeed(WebClient.builder(), "", ccxt);
        btc2.add(new BtcPriceFeed.Sample(open, 100_004, "coinbase"));
        BtcFairValueStrategy s2 = new BtcFairValueStrategy(btc2, mock(PolymarketService.class),
            new PositionService(), new EdgeTracker(100, 2.0, ""), new PerformanceTracker(), new FeeModel(),
            mock(SimpMessagingTemplate.class));
        var good = new BtcFairValueStrategy.Window(new BtcUpDownMarket("btc-updown-5m-b", 5, open, open.plusSeconds(300),
            "UP", "DOWN", 0.01, 5));
        s2.captureStrike(good, open.plusSeconds(1));
        assertFalse(good.strikeMissed);
        assertEquals(100_004, good.strike, 1e-9);
    }
}
