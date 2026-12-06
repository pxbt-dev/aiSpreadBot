package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BtcUpDownMarketTest {

    @Test
    void slugUsesPeriodAlignedWindowStart() {
        Instant now = Instant.ofEpochSecond(1_765_000_000L + 123); // 1765000000 is a multiple of 100 only
        long s5 = BtcUpDownMarket.windowStart(now, 5);
        long s15 = BtcUpDownMarket.windowStart(now, 15);
        assertEquals(0, s5 % 300);
        assertEquals(0, s15 % 900);
        assertTrue(s5 <= now.getEpochSecond() && now.getEpochSecond() < s5 + 300);
        assertEquals("btc-updown-15m-1782028800", BtcUpDownMarket.slugFor(15, 1_782_028_800L));
    }

    private static Map<String, Object> gamma(String outcomes, String prices, boolean closed) {
        Map<String, Object> m = new HashMap<>();
        m.put("slug", "btc-updown-5m-1765000200");
        m.put("clobTokenIds", "[\"111\", \"222\"]");
        m.put("outcomes", outcomes);
        m.put("outcomePrices", prices);
        m.put("closed", closed);
        m.put("orderPriceMinTickSize", 0.01);
        m.put("orderMinSize", 5);
        return m;
    }

    @Test
    void parsesGammaMarketAndMapsUpDownByName() {
        BtcUpDownMarket m = BtcUpDownMarket.fromGamma(gamma("[\"Up\", \"Down\"]", "[\"0.5\",\"0.5\"]", false), 5, 1_765_000_200L);
        assertEquals("111", m.upTokenId());
        assertEquals("222", m.downTokenId());
        assertEquals(Instant.ofEpochSecond(1_765_000_500L), m.end());
        assertEquals(5, m.minShares());

        BtcUpDownMarket flipped = BtcUpDownMarket.fromGamma(gamma("[\"Down\", \"Up\"]", "[]", false), 5, 1_765_000_200L);
        assertEquals("222", flipped.upTokenId());
        assertEquals("111", flipped.downTokenId());

        Map<String, Object> listForm = gamma(null, null, false);
        listForm.put("clobTokenIds", List.of("9", "8"));
        listForm.put("outcomes", List.of("Up", "Down"));
        assertEquals("9", BtcUpDownMarket.fromGamma(listForm, 15, 0).upTokenId());

        Map<String, Object> noIds = gamma("[\"Up\",\"Down\"]", "[]", false);
        noIds.remove("clobTokenIds");
        assertNull(BtcUpDownMarket.fromGamma(noIds, 5, 0));
    }

    @Test
    void resolutionNeedsClosedMarketAndOneDollarOutcome() {
        assertNull(BtcUpDownMarket.resolvedUp(gamma("[\"Up\",\"Down\"]", "[\"1\",\"0\"]", false)), "not closed yet");
        assertNull(BtcUpDownMarket.resolvedUp(gamma("[\"Up\",\"Down\"]", "[\"0.6\",\"0.4\"]", true)));
        assertEquals(Boolean.TRUE, BtcUpDownMarket.resolvedUp(gamma("[\"Up\",\"Down\"]", "[\"1\",\"0\"]", true)));
        assertEquals(Boolean.FALSE, BtcUpDownMarket.resolvedUp(gamma("[\"Up\",\"Down\"]", "[\"0\",\"1\"]", true)));
        assertEquals(Boolean.TRUE, BtcUpDownMarket.resolvedUp(gamma("[\"Down\",\"Up\"]", "[\"0\",\"1\"]", true)));
    }
}
