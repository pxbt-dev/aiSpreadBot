package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MarketScannerSelectionTest {

    private static MarketScannerService.ScannedMarket m(String q, double score, boolean weather) {
        return new MarketScannerService.ScannedMarket("t-" + q, "n-" + q, q, 0.5, 0.5, score, weather, 0, null, 0);
    }

    @Test
    void weatherGetsItsOwnSlotEvenWhenLessLiquid() {
        // Dec 16: ten election markets with scores 50k-185k always filled the top 10.
        List<MarketScannerService.ScannedMarket> all = new ArrayList<>();
        for (int i = 0; i < 12; i++) all.add(m("Election " + i, 50_000 + i * 10_000, false));
        all.add(m("Will it rain in NYC on Dec 18?", 800, true));

        List<MarketScannerService.ScannedMarket> picked = MarketScannerService.selectCandidates(all, true);
        assertEquals(MarketScannerService.MM_SLOTS + 1, picked.size());
        assertEquals(1, picked.stream().filter(MarketScannerService.ScannedMarket::isWeather).count());
        assertEquals(160_000, picked.get(0).score(), 1e-9, "MM candidates still sorted by score");
    }

    @Test
    void weatherMarketsTheNoaaSignalCannotPriceAreLeftOut() {
        List<MarketScannerService.ScannedMarket> all = List.of(
            m("Election", 100_000, false),
            m("Highest temperature in NYC on December 18?", 50_000, true),
            m("Will 2026 be the hottest year on record?", 40_000, true));
        List<MarketScannerService.ScannedMarket> picked = MarketScannerService.selectCandidates(all, true);
        assertEquals(1, picked.size());
        assertFalse(picked.get(0).isWeather());
    }

    @Test
    void noWeatherSlotWhenWeatherArbIsOff() {
        List<MarketScannerService.ScannedMarket> all = List.of(
            m("Election", 100_000, false),
            m("Will it rain in NYC on Dec 18?", 800, true));
        List<MarketScannerService.ScannedMarket> picked = MarketScannerService.selectCandidates(all, false);
        assertEquals(List.of("Election"), picked.stream().map(MarketScannerService.ScannedMarket::question).toList());
    }

    @Test
    void noaaSignalFit() {
        assertTrue(MarketScannerService.fitsNoaaSignal("Will it rain in New York City tomorrow?"));
        assertTrue(MarketScannerService.fitsNoaaSignal("Precipitation in NYC on Dec 18?"));
        assertFalse(MarketScannerService.fitsNoaaSignal("Will NYC get more than 4 inches of precipitation in December?"));
        assertFalse(MarketScannerService.fitsNoaaSignal("Will it rain in London on Dec 18?"));
    }
}
