package com.bot.spreadengine.service;

/**
 * Pure quoting, taking, paper-fill and sizing rules for {@link BtcFairValueStrategy}.
 *
 * <p>All prices are on the <b>Up</b> token. Polymarket matches Up and Down against each other,
 * so the Down book is the mirror of the Up book: buying Down at {@code d} is the same as
 * selling Up at {@code 1 − d}. A maker "ask" on Up is therefore posted as a Down bid at
 * {@code 1 − ask}, and the Down best ask is {@code 1 − Up best bid}.
 */
public final class BtcQuoteMath {

    private static final double EPS = 1e-9;

    private BtcQuoteMath() {}

    /** Two-sided maker quote on the Up token. A side priced 0 is not quoted. */
    public record Quote(double bid, double ask) {
        public static final Quote NONE = new Quote(0, 0);
        public boolean hasBid() { return bid > 0; }
        public boolean hasAsk() { return ask > 0 && ask < 1; }
        /** Price of the Down bid that stands in for the Up ask. */
        public double downBid() { return hasAsk() ? round(1.0 - ask) : 0; }
    }

    /**
     * Maker quote around {@code fair}: bid at fair − halfSpread rounded down to the tick, ask at
     * fair + halfSpread rounded up. Quotes are post-only: a bid that would cross the best ask is
     * pulled back one tick below it, and likewise for the ask, so they never take liquidity
     * (taking is decided separately by {@link #takeEdge}).
     */
    public static Quote makerQuote(double fair, double halfSpread, double tick, OrderBookTop book) {
        if (Double.isNaN(fair) || tick <= 0) return Quote.NONE;
        double bid = floorToTick(fair - halfSpread, tick);
        double ask = ceilToTick(fair + halfSpread, tick);
        if (book != null && book.hasAsk() && bid >= book.bestAsk() - EPS) bid = round(book.bestAsk() - tick);
        if (book != null && book.hasBid() && ask <= book.bestBid() + EPS) ask = round(book.bestBid() + tick);
        if (bid < tick - EPS) bid = 0;
        if (ask > 1 - tick + EPS) ask = 0;
        return new Quote(bid, ask);
    }

    /**
     * Edge per share of taking the offer at {@code ask} when the share is worth {@code fair}:
     * fair − (ask + taker fee). Returns NaN when there is no offer. Take only when this beats
     * the buffer (see {@link #shouldTake}).
     */
    public static double takeEdge(double fair, double ask, double feeRate) {
        if (ask <= 0 || ask >= 1 || Double.isNaN(fair)) return Double.NaN;
        return fair - FeeModel.effectiveBuyPrice(ask, feeRate);
    }

    public static boolean shouldTake(double fair, double ask, double feeRate, double buffer) {
        double e = takeEdge(fair, ask, feeRate);
        return !Double.isNaN(e) && e > buffer;
    }

    /**
     * Paper fill rule for a resting maker bid: it counts as filled only when the market has
     * traded through it, i.e. someone now offers strictly below our bid. An offer at our price
     * would have to queue behind other makers, so it is not counted.
     */
    public static boolean bidFilled(double restingBid, OrderBookTop book) {
        return restingBid > 0 && book != null && book.hasAsk() && book.bestAsk() < restingBid - EPS;
    }

    /** Mirror of {@link #bidFilled} for a resting ask (posted as a Down bid). */
    public static boolean askFilled(double restingAsk, OrderBookTop book) {
        return restingAsk > 0 && restingAsk < 1 && book != null && book.hasBid() && book.bestBid() > restingAsk + EPS;
    }

    /**
     * Fractional-Kelly share count for a binary share worth {@code pWin} bought at all-in
     * {@code cost}. Kelly is capped at half. Dollar size is also capped by {@code maxUsd}.
     * Below the exchange's {@code minShares} the order is dropped, unless
     * {@code roundUpToMin} (paper only) and Kelly is positive and the minimum still fits the cap.
     */
    public static int sizeShares(double pWin, double cost, double kellyFraction, double bankroll,
                                 double maxUsd, int minShares, boolean roundUpToMin) {
        if (cost <= 0 || cost >= 1 || bankroll <= 0 || maxUsd <= 0) return 0;
        double f = TradeMath.kellyFraction(pWin, cost) * Math.min(Math.max(kellyFraction, 0.0), 0.5);
        if (f <= 0) return 0;
        double usd = Math.min(f * bankroll, maxUsd);
        int shares = (int) Math.floor(usd / cost + EPS);
        if (shares >= minShares) return shares;
        if (roundUpToMin && minShares * cost <= maxUsd + EPS) return minShares;
        return 0;
    }

    public static double floorToTick(double px, double tick) {
        return round(Math.floor(px / tick + EPS) * tick);
    }

    public static double ceilToTick(double px, double tick) {
        return round(Math.ceil(px / tick - EPS) * tick);
    }

    static double round(double px) {
        return Math.round(px * 10_000.0) / 10_000.0;
    }
}
