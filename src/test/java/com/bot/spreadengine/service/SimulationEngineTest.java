package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SimulationEngineTest {

    private final MarketScannerService scanner = mock(MarketScannerService.class);
    private final PolymarketService polymarket = mock(PolymarketService.class);
    private final PositionService positions = mock(PositionService.class);

    private SimulationEngine engine() {
        MarketScannerService.ScannedMarket m = mock(MarketScannerService.ScannedMarket.class);
        when(m.tokenId()).thenReturn("tok");
        when(m.question()).thenReturn("Will X win?");
        when(m.mid()).thenReturn(0.40);
        when(scanner.getActiveMarkets()).thenReturn(List.of(m));
        when(polymarket.getMidpoint(anyString())).thenReturn(Mono.just(0.40));
        when(positions.getBankroll()).thenReturn(100.0);

        SimulationEngine e = spy(new SimulationEngine());
        doNothing().when(e).sendStats();
        ReflectionTestUtils.setField(e, "marketScanner", scanner);
        ReflectionTestUtils.setField(e, "polymarketService", polymarket);
        ReflectionTestUtils.setField(e, "positionService", positions);
        ReflectionTestUtils.setField(e, "performanceTracker", mock(PerformanceTracker.class));
        ReflectionTestUtils.setField(e, "messagingTemplate",
            mock(org.springframework.messaging.simp.SimpMessagingTemplate.class));
        return e;
    }

    @Test
    void simulatorIsOffByDefault() {
        engine().emitTrade();
        verifyNoInteractions(positions, polymarket);
    }

    @Test
    void simulatorCanBeSwitchedBackOn() {
        SimulationEngine e = engine();
        e.mmSimulatorEnabled = true;
        e.emitTrade();
        verify(positions).addTrade(eq("tok"), anyString(), eq("BID"), anyInt(), anyDouble(), eq("MARKET_MAKING"));
    }
}
