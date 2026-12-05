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
 */
public final class TradeMath {

    private TradeMath() {}

    public static double expectedValuePerDollar(double pTrue, double effectiveCost) {
        if (effectiveCost <= 0 || effectiveCost >= 1) return -1.0;
        return pTrue / effectiveCost - 1.0;
    }

    public static double kellyFraction(double pTrue, double effectiveCost) {
        if (effectiveCost <= 0 || effectiveCost >= 1) return 0.0;
        return Math.max(0.0, (pTrue - effectiveCost) / (1.0 - effectiveCost));
    }
}
