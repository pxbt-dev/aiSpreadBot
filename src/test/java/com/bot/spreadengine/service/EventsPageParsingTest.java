package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class EventsPageParsingTest {

    @Test
    void keepsOnlyTheFieldsTheBasketScannerReads() {
        String json = """
            {"events":[{"id":"77","title":"Who wins?","description":"long text","negRisk":true,"endDate":"2027-01-10T00:00:00Z",
              "tags":[{"id":"1"}],"markets":[
              {"id":"a","groupItemTitle":"A","description":"long","negRisk":true,"active":true,"closed":false,"acceptingOrders":true,
               "clobTokenIds":"[\\"aY\\", \\"aN\\"]","bestBid":0.28,"bestAsk":0.3,"orderMinSize":5,"feesEnabled":true,
               "feeSchedule":{"rate":0.01,"takerOnly":true},"endDate":"2027-01-10T00:00:00Z"},
              {"id":"b","groupItemTitle":"B","negRisk":true,"active":true,"closed":false,"acceptingOrders":true,
               "clobTokenIds":"[\\"bY\\", \\"bN\\"]","bestBid":0.28,"bestAsk":0.3,"orderMinSize":5}]}],
             "next_cursor":"abc"}""";
        PolymarketService.EventsPage page = PolymarketService.parseEventsPage(json.getBytes(StandardCharsets.UTF_8));
        assertEquals("abc", page.nextCursor());
        Map<String, Object> e = page.events().get(0);
        assertFalse(e.containsKey("description"));
        assertFalse(e.containsKey("tags"));
        NegRiskEvent ev = NegRiskEvent.parse(e, 0.05);
        assertTrue(ev.eligible(), ev.skipReason());
        assertEquals(0.01, ev.legs().get(0).feeRate(), 1e-12);
        assertEquals("bN", ev.legs().get(1).noTokenId());
        assertNotNull(ev.endsAt());
    }

    @Test
    void readsAPlainListOfEvents() {
        PolymarketService.EventsPage page = PolymarketService.parseEventsPage(
            "[{\"id\":\"1\",\"title\":\"x\"}]".getBytes(StandardCharsets.UTF_8));
        assertEquals("1", page.events().get(0).get("id"));
        assertNull(page.nextCursor());
    }
}
