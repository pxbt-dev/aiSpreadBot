package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NegRiskArbServiceTest {

    private static Map<String, Object> book(double ask, double size) {
        return Map.of("bids", List.of(), "asks", List.of(Map.of("price", String.valueOf(ask), "size", String.valueOf(size))));
    }

    private static NegRiskArbService service(PolymarketService poly, PositionService positions,
                                             RiskManagementService risk, EdgeTracker edge, NegRiskDealLog deals) {
        return new NegRiskArbService(poly, positions, risk, mock(SimpMessagingTemplate.class),
            mock(PerformanceTracker.class), new FeeModel(), edge, deals, true, 5, 20, 0.01, 5.0, 0.30, 90);
    }

    /** Three outcomes at 0.30 + 0.30 + 0.35 + fees: about 0.957 for a sure $1. */
    private static Map<String, Object> lockEvent() {
        return NegRiskEventTest.event(
            NegRiskEventTest.market("a", "A", 0.28, 0.30),
            NegRiskEventTest.market("b", "B", 0.28, 0.30),
            NegRiskEventTest.market("c", "C", 0.33, 0.35));
    }

    private static PolymarketService polymarketWith(Map<String, Object> ev, double size) {
        PolymarketService poly = mock(PolymarketService.class);
        when(poly.fetchOpenEventsPage(isNull(), anyInt(), any()))
            .thenReturn(Mono.just(new PolymarketService.EventsPage(List.of(ev), null)));
        when(poly.fetchEventsByIds(any())).thenReturn(Mono.just(List.of(ev)));
        when(poly.getOrderBook("aY")).thenReturn(Mono.just(book(0.30, size)));
        when(poly.getOrderBook("bY")).thenReturn(Mono.just(book(0.30, size)));
        when(poly.getOrderBook("cY")).thenReturn(Mono.just(book(0.35, size)));
        return poly;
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
        when(poly.fetchOpenEventsPage(isNull(), anyInt(), any()))
            .thenReturn(Mono.just(new PolymarketService.EventsPage(List.of(ev), null)));
        when(poly.getOrderBook("aY")).thenReturn(Mono.just(book(0.30, 100)));
        when(poly.getOrderBook("bY")).thenReturn(Mono.just(book(0.30, 100)));
        when(poly.getOrderBook("cY")).thenReturn(Mono.just(book(0.35, 100)));

        NegRiskArbService svc = service(poly, positions, risk, edge, new NegRiskDealLog(""));
        svc.scan();

        assertEquals(1, svc.baskets().size());
        NegRiskArbService.Basket b = svc.baskets().get(0);
        assertEquals(5, b.shares); // $5 budget / ~0.95 → 5
        assertEquals(3, positions.getPositionMap().size());
        double bankrollAfterBuy = positions.getBankroll();
        assertEquals(PositionService.INITIAL_BANKROLL - b.totalCost, bankrollAfterBuy, 1e-9);
        assertTrue(b.lockedProfit > 0);

        // A second scan must not buy the same event again
        when(poly.fetchEventsByIds(List.of("77"))).thenReturn(Mono.just(List.of(ev)));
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
        when(poly.fetchOpenEventsPage(isNull(), anyInt(), any()))
            .thenReturn(Mono.just(new PolymarketService.EventsPage(List.of(plain), "p2")));
        when(poly.fetchOpenEventsPage(eq("p2"), anyInt(), any()))
            .thenReturn(Mono.just(new PolymarketService.EventsPage(List.of(ev), null)));
        when(poly.getOrderBook("aY")).thenReturn(Mono.just(book(0.30, 100)));
        when(poly.getOrderBook("bY")).thenReturn(Mono.just(book(0.30, 100)));
        when(poly.getOrderBook("cY")).thenReturn(Mono.just(book(0.35, 100)));

        NegRiskArbService svc = service(poly, positions, risk, mock(EdgeTracker.class), new NegRiskDealLog(""));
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
        when(poly.fetchOpenEventsPage(isNull(), anyInt(), any()))
            .thenReturn(Mono.just(new PolymarketService.EventsPage(List.of(ev), null)));
        when(poly.getOrderBook("aY")).thenReturn(Mono.just(book(0.45, 100)));
        when(poly.getOrderBook("bY")).thenReturn(Mono.just(book(0.45, 100)));
        NegRiskArbService svc = service(poly, positions, risk, mock(EdgeTracker.class), new NegRiskDealLog(""));
        svc.scan();
        NegRiskArbService.Basket b = svc.baskets().get(0);

        svc.trySettle(b, ev); // still open
        assertFalse(b.settled);
    }

    @Test
    void killSwitchStopsBuyingButDealsAreStillLogged() {
        RiskManagementService risk = mock(RiskManagementService.class);
        when(risk.isKillSwitchActive()).thenReturn(true);
        NegRiskDealLog deals = new NegRiskDealLog("");
        NegRiskArbService svc = service(polymarketWith(lockEvent(), 100), new PositionService(), risk, mock(EdgeTracker.class), deals);
        svc.scan();
        assertTrue(svc.baskets().isEmpty());
        assertEquals("kill switch on", deals.deals().get(0).last().decision());
        assertTrue(deals.deals().get(0).last().takeable());
    }

    @Test
    void basketsThatPayOutTooLateAreLoggedNotBought() {
        Map<String, Object> ev = lockEvent();
        ev.put("endDate", Instant.now().plus(120, ChronoUnit.DAYS).toString());
        NegRiskDealLog deals = new NegRiskDealLog("");
        NegRiskArbService svc = service(polymarketWith(ev, 100), new PositionService(), mock(RiskManagementService.class),
            mock(EdgeTracker.class), deals);
        svc.scan();
        assertTrue(svc.baskets().isEmpty());
        NegRiskDealLog.Sighting s = deals.deals().get(0).last();
        assertEquals("pays out too late", s.decision());
        assertFalse(s.takeable());
        assertEquals(120, s.daysToPayout(), 0.1);
    }

    @Test
    void basketsWithoutAPayoutDateAreNotBought() {
        Map<String, Object> ev = lockEvent();
        ev.remove("endDate");
        NegRiskDealLog deals = new NegRiskDealLog("");
        NegRiskArbService svc = service(polymarketWith(ev, 100), new PositionService(), mock(RiskManagementService.class),
            mock(EdgeTracker.class), deals);
        svc.scan();
        assertTrue(svc.baskets().isEmpty());
        assertEquals("no payout date", deals.deals().get(0).last().decision());
    }

    @Test
    void logsTheSizeOnOfferNotJustWhatThePaperBudgetBuys() {
        NegRiskDealLog deals = new NegRiskDealLog("");
        NegRiskArbService svc = service(polymarketWith(lockEvent(), 100), new PositionService(), mock(RiskManagementService.class),
            mock(EdgeTracker.class), deals);
        svc.scan();
        assertEquals(1, svc.baskets().size());
        NegRiskDealLog.Sighting s = deals.deals().get(0).last();
        assertEquals("bought", s.decision());
        assertEquals(100, s.maxShares());
        assertTrue(s.takeable());
        svc.scan(); // still there, now held
        assertEquals(1, deals.deals().size());
        assertEquals("already holding", deals.deals().get(0).last().decision());
    }

    @Test
    void aBookTooThinForTheMinimumOrderIsNotTakeable() {
        NegRiskDealLog deals = new NegRiskDealLog("");
        service(polymarketWith(lockEvent(), 3), new PositionService(), mock(RiskManagementService.class),
            mock(EdgeTracker.class), deals).scan();
        assertEquals("too few shares on offer", deals.deals().get(0).last().decision());
        assertFalse(deals.deals().get(0).last().takeable());
    }

    @Test
    void readsEveryOpenEventOnceThenOnlyReChecksTheBaskets() {
        PolymarketService poly = polymarketWith(lockEvent(), 100);
        NegRiskArbService svc = service(poly, new PositionService(), mock(RiskManagementService.class),
            mock(EdgeTracker.class), new NegRiskDealLog(""));
        svc.scan();
        svc.scan();
        verify(poly, times(1)).fetchOpenEventsPage(any(), anyInt(), any());
        verify(poly, times(1)).fetchEventsByIds(List.of("77"));
    }

    @Test
    void anUnfinishedFullScanIsRepeated() {
        PolymarketService poly = polymarketWith(lockEvent(), 100);
        when(poly.fetchOpenEventsPage(isNull(), anyInt(), any())).thenReturn(Mono.error(new IllegalStateException("502")));
        NegRiskArbService svc = service(poly, new PositionService(), mock(RiskManagementService.class),
            mock(EdgeTracker.class), new NegRiskDealLog(""));
        svc.scan();
        svc.scan();
        verify(poly, times(2)).fetchOpenEventsPage(any(), anyInt(), any());
    }

    @Test
    void negRiskLegsAreExemptFromPerTokenStops() {
        PositionService.Position p = new PositionService.Position();
        p.setStrategy(NegRiskArbService.STRATEGY);
        assertTrue(RiskManagementService.isPairLeg(p));
    }
}
