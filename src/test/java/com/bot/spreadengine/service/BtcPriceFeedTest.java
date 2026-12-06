package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BtcPriceFeedTest {

    private static final Instant T0 = Instant.parse("2026-12-06T00:00:00Z");

    private static BtcPriceFeed.Sample s(int sec, double px) {
        return new BtcPriceFeed.Sample(T0.plusSeconds(sec), px, "coinbase");
    }

    @Test
    void realizedVolAnnualisesSquaredLogReturns() {
        // Alternating ±0.1% moves every second: σ² = (ln 1.001)² per second-year
        List<BtcPriceFeed.Sample> prints = new ArrayList<>();
        double px = 100_000;
        for (int i = 0; i <= 200; i++) {
            prints.add(s(i, px));
            px *= (i % 2 == 0) ? 1.001 : 1 / 1.001;
        }
        double expected = Math.abs(Math.log(1.001)) * Math.sqrt(FairPriceModel.SECONDS_PER_YEAR);
        assertEquals(expected, BtcPriceFeed.realizedVol(prints, 100), 1e-9);
        assertTrue(Double.isNaN(BtcPriceFeed.realizedVol(prints.subList(0, 50), 100)), "too few samples");
    }

    @Test
    void flatPriceHasZeroVol() {
        assertEquals(0.0, BtcPriceFeed.realizedVol(List.of(s(0, 1), s(1, 1), s(2, 1)), 2), 1e-12);
    }

    @Test
    void timeWeightedAverageWeighsByDuration() {
        // 100 for 10s, then 110 for 30s over [0, 40] → 107.5
        List<BtcPriceFeed.Sample> prints = List.of(s(0, 100), s(10, 110));
        assertEquals(107.5, BtcPriceFeed.timeWeightedAverage(prints, T0, T0.plusSeconds(40)), 1e-9);
        // A print before the window counts from the window start
        List<BtcPriceFeed.Sample> early = List.of(s(-5, 100), s(10, 110));
        assertEquals(107.5, BtcPriceFeed.timeWeightedAverage(early, T0, T0.plusSeconds(40)), 1e-9);
        assertTrue(Double.isNaN(BtcPriceFeed.timeWeightedAverage(List.of(), T0, T0.plusSeconds(1))));
    }

    @Test
    void priceAtPicksTheClosestPrintWithinTolerance() {
        BtcPriceFeed feed = new BtcPriceFeed(org.springframework.web.reactive.function.client.WebClient.builder(), "");
        feed.add(s(-3, 99));
        feed.add(s(1, 101));
        feed.add(s(5, 105));
        assertEquals(101, feed.priceAt(T0, 2).orElseThrow().price());
        assertTrue(feed.priceAt(T0.plusSeconds(20), 2).isEmpty());
        assertEquals(2, feed.window(T0.minusSeconds(1), T0.plusSeconds(10), "coinbase").size());
        assertEquals(0, feed.window(T0.minusSeconds(10), T0.plusSeconds(10), "binance").size());
    }
}
