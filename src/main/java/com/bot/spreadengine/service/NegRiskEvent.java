package com.bot.spreadengine.service;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A Polymarket multi-outcome ("Neg Risk") event parsed from a Gamma {@code /events} entry,
 * and the checks that decide whether buying every outcome is a real lock.
 *
 * <p>In a Neg Risk event exactly one outcome resolves YES. So:
 * <ul>
 *   <li><b>YES basket:</b> one YES share of every open outcome pays exactly $1.</li>
 *   <li><b>NO basket:</b> one NO share of every open outcome pays exactly N−1 dollars.</li>
 * </ul>
 * Both only hold when the listed outcomes are the <em>complete</em> set. That rules out:
 * <ul>
 *   <li><b>Augmented</b> Neg Risk events, where new outcomes can be added after trading starts
 *       and an "Other" outcome changes meaning as placeholders are named (Polymarket docs say
 *       to trade only named outcomes there, so the basket of named outcomes is not a lock).</li>
 *   <li>Events where an open outcome can't be traded right now (not active, not accepting
 *       orders, no order book): the basket can't be completed.</li>
 *   <li>Events with a closed outcome whose result isn't a clean 0/1, or that already resolved YES.</li>
 * </ul>
 * Outcomes that already closed at NO can never win, so they are left out of the basket.
 *
 * <p>{@code endsAt} is the latest end date Gamma gives for the event or any open outcome, i.e. when
 * the basket should pay out; null when there is none.
 */
public record NegRiskEvent(String id, String title, String slug, List<Leg> legs, String skipReason, Instant endsAt) {

    private NegRiskEvent(String id, String title, String slug, List<Leg> legs, String skipReason) {
        this(id, title, slug, legs, skipReason, null);
    }

    /** One open outcome: its YES/NO tokens, Gamma's (possibly stale) top of book, fee and min size. */
    public record Leg(String marketId, String label, String yesTokenId, String noTokenId,
                      double gammaBestBid, double gammaBestAsk, double feeRate, double minSize) {}

    public boolean eligible() { return skipReason == null; }

    /** Σ Gamma best asks over the legs (YES basket cost before fees); NaN if a leg has no ask. */
    public double gammaYesAskSum() {
        double s = 0;
        for (Leg l : legs) {
            if (l.gammaBestAsk() <= 0) return Double.NaN;
            s += l.gammaBestAsk();
        }
        return s;
    }

    /** Σ Gamma best bids over the legs. NO ask ≈ 1 − YES bid, so NO basket cost ≈ N − this. */
    public double gammaYesBidSum() {
        double s = 0;
        for (Leg l : legs) s += Math.max(0, l.gammaBestBid());
        return s;
    }

    /** Parses and checks one Gamma event. {@code fallbackRate} is used when a market has no fee schedule. */
    @SuppressWarnings("unchecked")
    public static NegRiskEvent parse(Map<String, Object> event, double fallbackRate) {
        String id = str(event.get("id"));
        String title = str(event.getOrDefault("title", "Unknown"));
        String slug = str(event.get("slug"));
        List<Leg> legs = new ArrayList<>();

        if (!truthy(event.get("negRisk")) && !truthy(event.get("enableNegRisk"))) {
            return new NegRiskEvent(id, title, slug, legs, "not neg risk");
        }
        if (truthy(event.get("negRiskAugmented"))) {
            return new NegRiskEvent(id, title, slug, legs, "augmented (outcomes can be added)");
        }
        if (truthy(event.get("closed"))) {
            return new NegRiskEvent(id, title, slug, legs, "event closed");
        }
        Object rawMarkets = event.get("markets");
        if (!(rawMarkets instanceof List<?> markets) || markets.isEmpty()) {
            return new NegRiskEvent(id, title, slug, legs, "no markets");
        }

        Instant endsAt = instant(event.get("endDate"));
        for (Object o : markets) {
            if (!(o instanceof Map<?, ?> raw)) continue;
            Map<String, Object> m = (Map<String, Object>) raw;
            String label = str(m.getOrDefault("groupItemTitle", m.getOrDefault("question", "?")));
            if (truthy(m.get("negRiskAugmented"))) {
                return new NegRiskEvent(id, title, slug, List.of(), "augmented (outcomes can be added)");
            }
            if (truthy(m.get("negRiskOther"))) {
                return new NegRiskEvent(id, title, slug, List.of(), "has an \"Other\" outcome");
            }
            if (m.containsKey("negRisk") && !truthy(m.get("negRisk"))) {
                return new NegRiskEvent(id, title, slug, List.of(), "market " + label + " is not neg risk");
            }
            if (truthy(m.get("closed"))) {
                double yesPrice = yesOutcomePrice(m.get("outcomePrices"));
                if (yesPrice >= 0.99) return new NegRiskEvent(id, title, slug, List.of(), "already resolved: " + label);
                if (yesPrice <= 0.01 && yesPrice >= 0) continue; // lost already, can't win
                return new NegRiskEvent(id, title, slug, List.of(), "closed market without a 0/1 result: " + label);
            }
            if (m.containsKey("active") && !truthy(m.get("active"))) {
                return new NegRiskEvent(id, title, slug, List.of(), "inactive outcome: " + label);
            }
            if (m.containsKey("acceptingOrders") && !truthy(m.get("acceptingOrders"))) {
                return new NegRiskEvent(id, title, slug, List.of(), "outcome not accepting orders: " + label);
            }
            if (m.containsKey("enableOrderBook") && !truthy(m.get("enableOrderBook"))) {
                return new NegRiskEvent(id, title, slug, List.of(), "outcome has no order book: " + label);
            }
            String[] ids = MarketScannerService.parseClobTokenIds(m.get("clobTokenIds"));
            if (ids[0].isEmpty() || ids[1].isEmpty()) {
                return new NegRiskEvent(id, title, slug, List.of(), "outcome missing token ids: " + label);
            }
            Instant legEnd = instant(m.get("endDate"));
            if (legEnd != null && (endsAt == null || legEnd.isAfter(endsAt))) endsAt = legEnd;
            double minSize = num(m.get("orderMinSize"));
            legs.add(new Leg(str(m.get("id")), label, ids[0], ids[1],
                num(m.get("bestBid")), num(m.get("bestAsk")), feeRate(m, fallbackRate),
                minSize > 0 ? minSize : 5));
        }

        if (legs.size() < 2) return new NegRiskEvent(id, title, slug, legs, "fewer than 2 open outcomes");
        return new NegRiskEvent(id, title, slug, List.copyOf(legs), null, endsAt);
    }

    /**
     * Taker fee rate for a Gamma market: 0 when {@code feesEnabled} is false, the
     * {@code feeSchedule.rate} when present, else {@code fallbackRate}.
     */
    @SuppressWarnings("unchecked")
    static double feeRate(Map<String, Object> m, double fallbackRate) {
        if (m.containsKey("feesEnabled") && !truthy(m.get("feesEnabled"))) return 0.0;
        if (m.get("feeSchedule") instanceof Map<?, ?> fs) {
            double r = num(((Map<String, Object>) fs).get("rate"));
            if (r >= 0 && ((Map<String, Object>) fs).get("rate") != null) return r;
        }
        return fallbackRate;
    }

    /**
     * YES price from Gamma {@code outcomePrices} (JSON-string or list, YES first).
     * −1 when it can't be read.
     */
    static double yesOutcomePrice(Object raw) {
        if (raw == null) return -1;
        try {
            if (raw instanceof List<?> list) return list.isEmpty() ? -1 : Double.parseDouble(list.get(0).toString());
            String s = raw.toString().trim();
            if (!s.startsWith("[")) return -1;
            s = s.replaceAll("[\\[\\]\"\\s]", "");
            String first = s.split(",")[0];
            return first.isEmpty() ? -1 : Double.parseDouble(first);
        } catch (Exception e) {
            return -1;
        }
    }

    static boolean truthy(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean b) return b;
        return "true".equals(v.toString().trim().toLowerCase(Locale.ROOT));
    }

    static double num(Object v) {
        if (v == null) return 0;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return 0; }
    }

    private static Instant instant(Object v) {
        if (v == null) return null;
        try { return Instant.parse(v.toString()); } catch (DateTimeParseException e) { return null; }
    }

    private static String str(Object v) { return v == null ? "" : v.toString(); }
}
