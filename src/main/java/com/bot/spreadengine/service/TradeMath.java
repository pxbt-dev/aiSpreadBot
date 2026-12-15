package com.bot.spreadengine.service;

/**
 * Expected value and Kelly sizing for a binary share bought at an all-in cost {@code c}
 * (ask + taker fee, see {@link FeeModel#effectiveBuyPrice}). The share pays $1 if it wins.
 *
 * <ul>
 *   <li>EV per dollar staked: p / c − 1</li>
 *   <li>Net odds: b = (1 − c) / c</li>
 *   <li>Kelly fraction: f* = (p·b − q) / b = (p − c) / (1 − c)</li>
 * </ul>
 * The fee is already inside {@code c}, so it must not be subtracted again.
 *
 * <p>Full Kelly maximises long-run growth only if p is exactly right. Our p is a model estimate, and
 * betting full Kelly on an overstated p loses money fast (twice the Kelly fraction has zero expected
 * growth), so every caller sizes with {@link #fractionalKellyUsd}: a fraction of Kelly, hard-capped
 * at {@value #MAX_KELLY_MULTIPLIER}× Kelly, a share of bankroll and a dollar amount.
 */
public final class TradeMath {

    private TradeMath() {}

    public static double expectedValuePerDollar(double pTrue, double effectiveCost) {
        if (effectiveCost <= 0 || effectiveCost >= 1) return -1.0;
        return pTrue / effectiveCost - 1.0;
    }

    /** No caller may bet more than half Kelly, whatever its config says. */
    public static final double MAX_KELLY_MULTIPLIER = 0.5;

    /**
     * Dollars to stake: bankroll · f* · multiplier, where multiplier is clamped to
     * [0, {@value #MAX_KELLY_MULTIPLIER}], then capped at {@code maxBankrollFraction} of bankroll and
     * at {@code maxUsd}. Zero without an edge.
     */
    public static double fractionalKellyUsd(double pTrue, double effectiveCost, double multiplier,
                                            double bankroll, double maxBankrollFraction, double maxUsd) {
        if (bankroll <= 0 || maxUsd <= 0 || maxBankrollFraction <= 0) return 0.0;
        double m = Math.min(Math.max(multiplier, 0.0), MAX_KELLY_MULTIPLIER);
        double f = kellyFraction(pTrue, effectiveCost) * m;
        if (f <= 0) return 0.0;
        return Math.min(f * bankroll, Math.min(maxBankrollFraction * bankroll, maxUsd));
    }

    public static double kellyFraction(double pTrue, double effectiveCost) {
        if (effectiveCost <= 0 || effectiveCost >= 1) return 0.0;
        return Math.max(0.0, (pTrue - effectiveCost) / (1.0 - effectiveCost));
    }
}
