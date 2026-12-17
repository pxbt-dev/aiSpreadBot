package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import reactor.core.publisher.Mono;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NegRiskArbServiceTest {

    private static Map<String, Object> book(double ask, double size) {
        return Map.of("bids", List.of(), "asks", List.of(Map.of("price", String.valueOf(ask), "size", String.valueOf(size))));
    }

    @SuppressWarnings("unchecked")
    @Test
    void paperBuysAYesBasketAndSettlesItAtTheLockedProfit() {
        PolymarketService poly = mock(PolymarketService.class);
        RiskManagementService risk = mock(RiskManagementService.class);
        EdgeTracker edge = mock(EdgeTracker.class);
        PositionService positions = new PositionService();
        when(risk.isKillSwitchActive()).thenReturn(false);

        Map<String, Object> ev = NegRiskEventTest.event(
            NegRiskEventTest.market("a", "A", 0.28, 0.30),
            NegRiskEventTest.market("b", "B", 0.28, 0.30),
            NegRiskEventTest.market("c", "C", 0.33, 0.35));
        when(poly.fetchOpenEventsPage(isNull(), anyInt()))
            .thenReturn(Mono.just(new PolymarketService.EventsPage(List.of(ev), null)));
        when(poly.getOrderBook("aY")).thenReturn(Mono.just(book(0.30, 100)));
        when(poly.getOrderBook("bY")).thenReturn(Mono.just(book(0.30, 100)));
        when(poly.getOrderBook("cY")).thenReturn(Mono.just(book(0.35, 100)));

        NegRiskArbService svc = new NegRiskArbService(poly, positions, risk, mock(SimpMessagingTemplate.class),
            mock(PerformanceTracker.class), new FeeModel(), edge, true, 5, 20, 0.01, 5.0, 0.30);
        svc.scan();

        assertEquals(1, svc.baskets().size());
        NegRiskArbService.Basket b = svc.baskets().get(0);
        assertEquals(5, b.shares); // $5 budget / ~0.95 → 5
        assertEquals(3, positions.getPositionMap().size());
        double bankrollAfterBuy = positions.getBankroll();
        assertEquals(PositionService.INITIAL_BANKROLL - b.totalCost, bankrollAfterBuy, 1e-9);
        assertTrue(b.lockedProfit > 0);

        // A second scan must not buy the same event again
        svc.scan();
        assertEquals(1, svc.baskets().size());

        // Resolve: B wins
        Map<String, Object> closed = new HashMap<>(ev);
        List<Map<String, Object>> ms = new ArrayList<>();
        for (Object o : (List<Object>) ev.get("markets")) {
            Map<String, Object> m = new HashMap<>((Map<String, Object>) o);
            m.put("closed", true);
            m.put("outcomePrices", "b".equals(m.get("id")) ? "[\"1\",\"0\"]" : "[\"0\",\"1\"]");
            ms.add(m);
        }
        closed.put("markets", ms);
        svc.trySettle(b, closed);

        assertTrue(b.settled);
        assertEquals("B", b.winner);
        assertEquals(b.lockedProfit, b.settledProfit, 1e-9);
        assertTrue(positions.getPositionMap().isEmpty());
        assertEquals(PositionService.INITIAL_BANKROLL + b.lockedProfit, positions.getBankroll(), 1e-9);
        verify(edge).recordClose(eq(NegRiskArbService.STRATEGY), eq("77"), eq(5), anyDouble(), eq(1.0), anyDouble());
    }

    @Test
    void scansEveryPageAndFindsALockOnALaterPage() {
        PolymarketService poly = mock(PolymarketService.class);
        RiskManagementService risk = mock(RiskManagementService.class);
        PositionService positions = new PositionService();
        when(risk.isKillSwitchActive()).thenReturn(false);

        Map<String, Object> plain = new HashMap<>(Map.of("id", "1", "title", "Not neg risk"));
        Map<String, Object> ev = NegRiskEventTest.event(
            NegRiskEventTest.market("a", "A", 0.28, 0.30),
            NegRiskEventTest.market("b", "B", 0.28, 0.30),
            NegRiskEventTest.market("c", "C", 0.33, 0.35));
        when(poly.fetchOpenEventsPage(isNull(), anyInt()))
            .thenReturn(Mono.just(new PolymarketService.EventsPage(List.of(plain), "p2")));
        when(poly.fetchOpenEventsPage(eq("p2"), anyInt()))
            .thenReturn(Mono.just(new PolymarketService.EventsPage(List.of(ev), null)));
        when(poly.getOrderBook("aY")).thenReturn(Mono.just(book(0.30, 100)));
        when(poly.getOrderBook("bY")).thenReturn(Mono.just(book(0.30, 100)));
        when(poly.getOrderBook("cY")).thenReturn(Mono.just(book(0.35, 100)));

        NegRiskArbService svc = new NegRiskArbService(poly, positions, risk, mock(SimpMessagingTemplate.class),
            mock(PerformanceTracker.class), new FeeModel(), mock(EdgeTracker.class), true, 5, 20, 0.01, 5.0, 0.30);
        svc.scan();

        assertEquals(1, svc.baskets().size());
        @SuppressWarnings("unchecked")
        Map<String, Object> last = (Map<String, Object>) svc.summary().get("lastScan");
        assertEquals(2, last.get("eventsScanned"));
        assertEquals(1, last.get("negRiskEvents"));
    }

    @Test
    void doesNotSettleUntilEveryLegHasResolved() {
        PolymarketService poly = mock(PolymarketService.class);
        RiskManagementService risk = mock(RiskManagementService.class);
        PositionService positions = new PositionService();
        Map<String, Object> ev = NegRiskEventTest.event(
            NegRiskEventTest.market("a", "A", 0.40, 0.45), NegRiskEventTest.market("b", "B", 0.40, 0.45));
        when(poly.fetchOpenEventsPage(isNull(), anyInt()))
            .thenReturn(Mono.just(new PolymarketService.EventsPage(List.of(ev), null)));
        when(poly.getOrderBook("aY")).thenReturn(Mono.just(book(0.45, 100)));
        when(poly.getOrderBook("bY")).thenReturn(Mono.just(book(0.45, 100)));
        NegRiskArbService svc = new NegRiskArbService(poly, positions, risk, mock(SimpMessagingTemplate.class),
            mock(PerformanceTracker.class), new FeeModel(), mock(EdgeTracker.class), true, 5, 20, 0.01, 5.0, 0.30);
        svc.scan();
        NegRiskArbService.Basket b = svc.baskets().get(0);

        svc.trySettle(b, ev); // still open
        assertFalse(b.settled);
    }

    @Test
    void killSwitchStopsTheScan() {
        PolymarketService poly = mock(PolymarketService.class);
        RiskManagementService risk = mock(RiskManagementService.class);
        when(risk.isKillSwitchActive()).thenReturn(true);
        NegRiskArbService svc = new NegRiskArbService(poly, new PositionService(), risk, mock(SimpMessagingTemplate.class),
            mock(PerformanceTracker.class), new FeeModel(), mock(EdgeTracker.class), true, 5, 20, 0.01, 5.0, 0.30);
        svc.scan();
        verifyNoInteractions(poly);
    }

    @Test
    void negRiskLegsAreExemptFromPerTokenStops() {
        PositionService.Position p = new PositionService.Position();
        p.setStrategy(NegRiskArbService.STRATEGY);
        assertTrue(RiskManagementService.isPairLeg(p));
    }
}
