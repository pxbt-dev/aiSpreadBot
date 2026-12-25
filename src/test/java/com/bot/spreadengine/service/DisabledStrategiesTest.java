package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Weather Arb, Structural Arb, Gabagool and the BTC strategy are off unless switched on in application.yml. */
class DisabledStrategiesTest {

    private final PolymarketService polymarket = mock(PolymarketService.class);
    private final MarketScannerService scanner = mock(MarketScannerService.class);
    private final GabagoolService pairs = mock(GabagoolService.class);

    private LiveTradingEngine engine() {
        SpaceWeatherService space = mock(SpaceWeatherService.class);
        when(space.fetchForecast()).thenReturn(Mono.empty());
        LiveTradingEngine e = new LiveTradingEngine(polymarket, mock(WeatherService.class), mock(WekaAnalysisService.class),
            mock(TechnicalAnalysisService.class), mock(WyckoffService.class), space, mock(SentimentService.class),
            mock(SimpMessagingTemplate.class), mock(HistoricalSolarService.class), mock(PositionService.class), scanner);
        ReflectionTestUtils.setField(e, "riskManagementService", mock(RiskManagementService.class));
        ReflectionTestUtils.setField(e, "gabagoolService", pairs);
        return e;
    }

    private GabagoolService gabagool() {
        when(polymarket.fetchActiveMarkets()).thenReturn(Mono.just(List.of()));
        return new GabagoolService(polymarket, mock(PositionService.class), mock(RiskManagementService.class),
            mock(SimpMessagingTemplate.class), mock(PerformanceTracker.class), mock(FeeModel.class), mock(EdgeTracker.class));
    }

    @Test
    void weatherAndStructuralArbDoNothingByDefault() {
        LiveTradingEngine e = engine();
        e.executeWeatherArb();
        e.executePureArb();
        verifyNoInteractions(scanner, polymarket, pairs);
    }

    @Test
    void weatherAndStructuralArbCanBeSwitchedBackOn() {
        when(scanner.getActiveMarkets()).thenReturn(List.of(
            new MarketScannerService.ScannedMarket("yes", "no", "Will X win?", 0.5, 0.5, 1, false, 0, null, 0)));
        when(pairs.tryEnterPair(any(), any(), any(), anyDouble(), any())).thenReturn(Mono.empty());
        LiveTradingEngine e = engine();
        e.weatherArbEnabled = true;
        e.structuralArbEnabled = true;
        e.executeWeatherArb();
        e.executePureArb();
        verify(scanner).getSecondaryMarket();
        verify(pairs).tryEnterPair(eq("yes"), eq("no"), any(), anyDouble(), eq("STRUCTURAL_ARB"));
    }

    @Test
    void gabagoolScansOnlyWhenEnabled() {
        GabagoolService g = gabagool();
        g.scanForArbPairs();
        verify(polymarket, never()).fetchActiveMarkets();
        g.enabled = true;
        g.scanForArbPairs();
        verify(polymarket).fetchActiveMarkets();
    }

    @Test
    void btcStrategyAndItsPriceFeedsAreOffInTheShippedConfig() throws Exception {
        var yml = new org.springframework.boot.env.YamlPropertySourceLoader()
            .load("app", new org.springframework.core.io.ClassPathResource("application.yml")).get(0);
        org.springframework.core.env.StandardEnvironment env = new org.springframework.core.env.StandardEnvironment();
        env.getPropertySources().addLast(yml);
        org.junit.jupiter.api.Assertions.assertEquals("false", env.getProperty("btc-fv.enabled"));
        org.junit.jupiter.api.Assertions.assertEquals("false", env.getProperty("btc-feed.enabled"));
        org.junit.jupiter.api.Assertions.assertEquals("false", env.getProperty("btc-feed.ccxt.enabled"));
    }

    @Test
    void btcPriceFeedDoesNotPollWhenOff() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        var web = org.springframework.web.reactive.function.client.WebClient.builder()
            .exchangeFunction(r -> { calls.incrementAndGet(); return Mono.empty(); });
        BtcPriceFeed feed = new BtcPriceFeed(web, "coinbase");
        feed.enabled = false;
        feed.poll();
        org.junit.jupiter.api.Assertions.assertEquals(0, calls.get());
        feed.enabled = true;
        feed.poll();
        org.junit.jupiter.api.Assertions.assertEquals(1, calls.get());
    }
}
