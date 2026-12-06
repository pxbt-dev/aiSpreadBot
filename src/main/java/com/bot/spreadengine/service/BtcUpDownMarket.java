package com.bot.spreadengine.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * One Polymarket "Bitcoin Up or Down" window (5-minute or 15-minute).
 *
 * <p>Polymarket opens a new market every period with slug {@code btc-updown-<N>m-<start>}, where
 * {@code start} is the window's open as a Unix timestamp aligned to the period (e.g. multiples
 * of 300 for 5m). So the bot finds the current and next markets by computing the slug and
 * asking Gamma for it ({@code /markets?slug=...}); no scanning or search is needed.
 *
 * <p>Rules (market page): Up if Chainlink's BTC/USD TWAP at the end of the window is greater than
 * or equal to the price at the start, otherwise Down.
 */
public record BtcUpDownMarket(String slug, int periodMinutes, Instant start, Instant end,
                              String upTokenId, String downTokenId, double tick, int minShares) {

    public static final double DEFAULT_TICK = 0.01;
    public static final int DEFAULT_MIN_SHARES = 5;

    /** Window start (Unix seconds) containing {@code now}. */
    public static long windowStart(Instant now, int periodMinutes) {
        long p = periodMinutes * 60L;
        return Math.floorDiv(now.getEpochSecond(), p) * p;
    }

    public static String slugFor(int periodMinutes, long startEpochSeconds) {
        return "btc-updown-" + periodMinutes + "m-" + startEpochSeconds;
    }

    public long secondsLeft(Instant now) {
        return Math.max(0, end.getEpochSecond() - now.getEpochSecond());
    }

    /**
     * Builds the market from a Gamma {@code /markets} entry. Returns null when the entry has no
     * usable token ids. Outcomes are matched by name so a ["Down","Up"] ordering is handled.
     */
    public static BtcUpDownMarket fromGamma(Map<String, Object> m, int periodMinutes, long startEpochSeconds) {
        if (m == null) return null;
        List<String> ids = parseStringArray(m.get("clobTokenIds"));
        if (ids.size() < 2 || ids.get(0).isEmpty() || ids.get(1).isEmpty()) return null;
        List<String> outcomes = parseStringArray(m.get("outcomes"));
        int upIdx = 0;
        if (outcomes.size() >= 2 && outcomes.get(1).trim().toLowerCase(Locale.ROOT).startsWith("up")) upIdx = 1;
        Instant start = Instant.ofEpochSecond(startEpochSeconds);
        Instant end = start.plusSeconds(periodMinutes * 60L);
        double tick = toDouble(m.get("orderPriceMinTickSize"), DEFAULT_TICK);
        int minShares = (int) Math.ceil(toDouble(m.get("orderMinSize"), DEFAULT_MIN_SHARES));
        String slug = m.get("slug") != null ? m.get("slug").toString() : slugFor(periodMinutes, startEpochSeconds);
        return new BtcUpDownMarket(slug, periodMinutes, start, end, ids.get(upIdx), ids.get(1 - upIdx),
            tick > 0 ? tick : DEFAULT_TICK, Math.max(1, minShares));
    }

    /**
     * Resolution from a Gamma entry: TRUE = Up won, FALSE = Down won, null = not resolved yet.
     * Resolved means the market is closed and one outcome is priced at (about) $1.
     */
    public static Boolean resolvedUp(Map<String, Object> m) {
        if (m == null || !Boolean.parseBoolean(String.valueOf(m.get("closed")))) return null;
        List<String> prices = parseStringArray(m.get("outcomePrices"));
        List<String> outcomes = parseStringArray(m.get("outcomes"));
        if (prices.size() < 2) return null;
        int upIdx = outcomes.size() >= 2 && outcomes.get(1).trim().toLowerCase(Locale.ROOT).startsWith("up") ? 1 : 0;
        double up = toDouble(prices.get(upIdx), -1), down = toDouble(prices.get(1 - upIdx), -1);
        if (up >= 0.99 && down <= 0.01) return Boolean.TRUE;
        if (down >= 0.99 && up <= 0.01) return Boolean.FALSE;
        return null;
    }

    /** Gamma sends arrays either as JSON-encoded strings ("[\"a\",\"b\"]") or as lists. */
    static List<String> parseStringArray(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        if (raw instanceof List<?> list) {
            for (Object o : list) out.add(o == null ? "" : o.toString().trim());
            return out;
        }
        String s = raw.toString().trim();
        if (!s.startsWith("[")) return out;
        s = s.substring(1, s.length() - (s.endsWith("]") ? 1 : 0));
        if (s.isBlank()) return out;
        for (String part : s.split(",")) out.add(part.replace("\"", "").trim());
        return out;
    }

    private static double toDouble(Object v, double dflt) {
        if (v == null) return dflt;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return dflt; }
    }
}
