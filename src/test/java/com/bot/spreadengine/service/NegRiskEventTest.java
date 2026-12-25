package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class NegRiskEventTest {

    static Map<String, Object> market(String id, String label, double bid, double ask) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", id);
        m.put("groupItemTitle", label);
        m.put("negRisk", true);
        m.put("active", true);
        m.put("closed", false);
        m.put("acceptingOrders", true);
        m.put("enableOrderBook", true);
        m.put("clobTokenIds", "[\"" + id + "Y\", \"" + id + "N\"]");
        m.put("bestBid", bid);
        m.put("bestAsk", ask);
        m.put("orderMinSize", 5);
        m.put("feesEnabled", true);
        m.put("feeSchedule", Map.of("exponent", 1, "rate", 0.01, "takerOnly", true));
        return m;
    }

    static Map<String, Object> event(Map<String, Object>... markets) {
        Map<String, Object> e = new HashMap<>();
        e.put("id", "77");
        e.put("title", "Who wins?");
        e.put("negRisk", true);
        e.put("closed", false);
        e.put("endDate", Instant.now().plus(10, ChronoUnit.DAYS).toString());
        e.put("markets", new ArrayList<>(List.of(markets)));
        return e;
    }

    @Test
    void parsesACompleteEvent() {
        NegRiskEvent ev = NegRiskEvent.parse(event(
            market("a", "A", 0.29, 0.30), market("b", "B", 0.29, 0.31), market("c", "C", 0.37, 0.38)), 0.05);
        assertTrue(ev.eligible(), ev.skipReason());
        assertEquals(3, ev.legs().size());
        assertEquals("aY", ev.legs().get(0).yesTokenId());
        assertEquals("aN", ev.legs().get(0).noTokenId());
        assertEquals(0.01, ev.legs().get(0).feeRate(), 1e-12);
        assertEquals(0.99, ev.gammaYesAskSum(), 1e-9);
        assertEquals(0.95, ev.gammaYesBidSum(), 1e-9);
    }

    @Test
    void skipsNonNegRiskAndAugmentedEvents() {
        Map<String, Object> plain = event(market("a", "A", 0.4, 0.5), market("b", "B", 0.4, 0.5));
        plain.put("negRisk", false);
        assertEquals("not neg risk", NegRiskEvent.parse(plain, 0.05).skipReason());

        Map<String, Object> aug = event(market("a", "A", 0.4, 0.5), market("b", "B", 0.4, 0.5));
        aug.put("negRiskAugmented", true);
        assertFalse(NegRiskEvent.parse(aug, 0.05).eligible());

        Map<String, Object> other = market("o", "Other", 0.01, 0.02);
        other.put("negRiskOther", true);
        assertFalse(NegRiskEvent.parse(event(market("a", "A", 0.4, 0.5), other), 0.05).eligible());
    }

    @Test
    void dropsOutcomesThatAlreadyLostAndSkipsDecidedEvents() {
        Map<String, Object> lost = market("x", "X", 0, 0);
        lost.put("closed", true);
        lost.put("outcomePrices", "[\"0\", \"1\"]");
        NegRiskEvent ev = NegRiskEvent.parse(event(market("a", "A", 0.4, 0.5), lost, market("b", "B", 0.4, 0.5)), 0.05);
        assertTrue(ev.eligible());
        assertEquals(List.of("A", "B"), ev.legs().stream().map(NegRiskEvent.Leg::label).toList());

        Map<String, Object> won = market("w", "W", 0, 0);
        won.put("closed", true);
        won.put("outcomePrices", "[\"1\", \"0\"]");
        assertFalse(NegRiskEvent.parse(event(market("a", "A", 0.4, 0.5), won), 0.05).eligible());
    }

    @Test
    void skipsWhenAnOpenOutcomeCantBeTraded() {
        Map<String, Object> paused = market("p", "P", 0.1, 0.2);
        paused.put("acceptingOrders", false);
        assertFalse(NegRiskEvent.parse(event(market("a", "A", 0.4, 0.5), paused), 0.05).eligible());
    }

    @Test
    void feeRateFromScheduleOrFallback() {
        Map<String, Object> m = market("a", "A", 0.4, 0.5);
        assertEquals(0.01, NegRiskEvent.feeRate(m, 0.05), 1e-12);
        m.put("feesEnabled", false);
        assertEquals(0.0, NegRiskEvent.feeRate(m, 0.05), 1e-12);
        m.remove("feesEnabled");
        m.remove("feeSchedule");
        assertEquals(0.05, NegRiskEvent.feeRate(m, 0.05), 1e-12);
    }

    @Test
    void readsOutcomePrices() {
        assertEquals(1.0, NegRiskEvent.yesOutcomePrice("[\"1\", \"0\"]"), 1e-12);
        assertEquals(0.25, NegRiskEvent.yesOutcomePrice(List.of("0.25", "0.75")), 1e-12);
        assertEquals(-1, NegRiskEvent.yesOutcomePrice(null), 1e-12);
    }

    @Test
    void paysOutWhenTheLastOpenOutcomeEnds() {
        Map<String, Object> a = market("a", "A", 0.4, 0.5);
        a.put("endDate", "2027-07-01T00:00:00Z");
        Map<String, Object> e = event(a, market("b", "B", 0.4, 0.5));
        e.put("endDate", "2028-01-01T04:59:00Z");
        assertEquals(Instant.parse("2028-01-01T04:59:00Z"), NegRiskEvent.parse(e, 0.05).endsAt());

        a.put("endDate", "2028-03-01T00:00:00Z");
        assertEquals(Instant.parse("2028-03-01T00:00:00Z"), NegRiskEvent.parse(e, 0.05).endsAt());

        e.remove("endDate");
        a.put("endDate", "soon");
        assertNull(NegRiskEvent.parse(e, 0.05).endsAt());
    }
}
