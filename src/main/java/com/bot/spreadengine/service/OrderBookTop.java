package com.bot.spreadengine.service;

import java.util.List;
import java.util.Map;

/**
 * Top of a CLOB order book: best bid / best ask and the share size resting at each.
 * A side with no orders has price 0 and size 0.
 *
 * <p>Parsed from the CLOB {@code /book} response:
 * {@code {"bids":[{"price":"0.48","size":"120"},...],"asks":[...]}}.
 * The best level is found explicitly (max bid, min ask) rather than relying on the
 * API's sort order.
 */
public record OrderBookTop(double bestBid, double bidSize, double bestAsk, double askSize) {

    public static final OrderBookTop EMPTY = new OrderBookTop(0, 0, 0, 0);

    public boolean hasAsk() { return bestAsk > 0 && askSize > 0; }
    public boolean hasBid() { return bestBid > 0 && bidSize > 0; }

    public static OrderBookTop fromBook(Map<String, Object> book) {
        if (book == null) return EMPTY;
        double[] bid = bestLevel(book.get("bids"), true);
        double[] ask = bestLevel(book.get("asks"), false);
        return new OrderBookTop(bid[0], bid[1], ask[0], ask[1]);
    }

    /** Returns {price, size} of the best level; {0,0} when the side is empty. */
    private static double[] bestLevel(Object side, boolean isBid) {
        double bestPrice = 0, bestSize = 0;
        if (!(side instanceof List<?> levels)) return new double[]{0, 0};
        for (Object o : levels) {
            if (!(o instanceof Map<?, ?> lvl)) continue;
            double price = toDouble(lvl.get("price"));
            double size  = toDouble(lvl.get("size"));
            if (price <= 0 || price >= 1 || size <= 0) continue;
            boolean better = bestPrice == 0 || (isBid ? price > bestPrice : price < bestPrice);
            if (better) { bestPrice = price; bestSize = size; }
        }
        return new double[]{bestPrice, bestSize};
    }

    private static double toDouble(Object v) {
        if (v == null) return 0;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return 0; }
    }
}
