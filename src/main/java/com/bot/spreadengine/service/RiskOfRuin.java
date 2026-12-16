package com.bot.spreadengine.service;

import java.util.Random;

/**
 * Losing-streak and risk-of-ruin maths for sizing.
 *
 * <p>The point: the same edge can be safe or ruinous depending only on how much is risked per
 * trade. With a 40% win rate paying 2R and 60% losing 1R (+0.2R a trade), the odds of a 20%
 * drawdown within 100 trades are about 2% at 1% risk, 41% at 2% and 79% at 3%.
 *
 * <p>A binary share bought at cost {@code c} can go to $0, so the amount at risk is the whole
 * cost, and a trade's R multiple is {@code (received − paid) / paid}.
 */
public final class RiskOfRuin {

    private RiskOfRuin() {}

    /**
     * Chance of at least one run of {@code k} or more losses in a row somewhere in {@code n}
     * independent trades, each lost with probability {@code pLoss}. Exact (dynamic programme over
     * the length of the current losing run).
     */
    public static double probLosingStreak(double pLoss, int k, int n) {
        if (k <= 0) return 1.0;
        if (n < k || pLoss <= 0) return 0.0;
        if (pLoss >= 1) return 1.0;
        double[] run = new double[k]; // run[j] = P(no streak yet, current losing run = j)
        run[0] = 1.0;
        double hit = 0.0;
        for (int t = 0; t < n; t++) {
            double[] next = new double[k];
            for (int j = 0; j < k; j++) {
                if (run[j] == 0) continue;
                next[0] += run[j] * (1 - pLoss);
                if (j + 1 == k) hit += run[j] * pLoss;
                else next[j + 1] += run[j] * pLoss;
            }
            run = next;
        }
        return hit;
    }

    /** Losses in a row, each costing {@code riskPct} of what is left, to fall {@code drawdown} or more. */
    public static int lossesToDrawdown(double riskPct, double drawdown) {
        if (riskPct <= 0) return Integer.MAX_VALUE;
        if (riskPct >= 1 || drawdown <= 0) return 1;
        if (drawdown >= 1) return Integer.MAX_VALUE;
        return (int) Math.ceil(Math.log(1 - drawdown) / Math.log(1 - riskPct) - 1e-9);
    }

    /** Bankroll at which {@code minShares} at {@code price} is no more than {@code riskPct} of it. */
    public static double bankrollForMinStake(int minShares, double price, double riskPct) {
        if (riskPct <= 0) return Double.POSITIVE_INFINITY;
        return minShares * price / riskPct;
    }

    /** Result of a simulation: chance of a drawdown from the peak, and of ruin (loss from the start). */
    public record Odds(double pDrawdown, double pRuin) {}

    /**
     * Fixed-fraction sizing: each trade risks {@code riskPct} of current equity and returns
     * {@code riskPct · R}, with R drawn (with replacement) from {@code rMultiples}. Equity starts at an
     * account high. Returns the chance that within {@code trades} trades equity falls
     * {@code drawdown} or more below its running peak, and the chance it falls {@code ruin} or more
     * below the start (how the kill switch is defined). Both are checked after every trade.
     */
    public static Odds fixedFraction(double[] rMultiples, double riskPct, double drawdown, double ruin,
                                     int trades, int sims, Random rnd) {
        if (rMultiples == null || rMultiples.length == 0 || sims <= 0) return new Odds(Double.NaN, Double.NaN);
        int dd = 0, ruined = 0;
        for (int s = 0; s < sims; s++) {
            double eq = 1.0, peak = 1.0;
            boolean hitDd = false, hitRuin = false;
            for (int t = 0; t < trades && !(hitDd && hitRuin); t++) {
                eq *= Math.max(0.0, 1.0 + riskPct * rMultiples[rnd.nextInt(rMultiples.length)]);
                if (eq > peak) peak = eq;
                if (eq <= peak * (1 - drawdown) + 1e-12) hitDd = true;
                if (eq <= 1 - ruin + 1e-12) hitRuin = true;
            }
            if (hitDd) dd++;
            if (hitRuin) ruined++;
        }
        return new Odds((double) dd / sims, (double) ruined / sims);
    }

    /**
     * Fixed-dollar sizing (the exchange minimum, e.g. always 5 shares): each trade adds a P&amp;L in
     * dollars drawn from {@code pnlPerTrade}. Returns the chance that, starting from
     * {@code bankroll}, equity falls {@code ruin} or more below the start within {@code trades}.
     */
    public static double fixedStakeRuin(double[] pnlPerTrade, double bankroll, double ruin, int trades,
                                        int sims, Random rnd) {
        if (pnlPerTrade == null || pnlPerTrade.length == 0 || sims <= 0 || bankroll <= 0) return Double.NaN;
        double floor = bankroll * (1 - ruin);
        int ruined = 0;
        for (int s = 0; s < sims; s++) {
            double eq = bankroll;
            for (int t = 0; t < trades; t++) {
                eq += pnlPerTrade[rnd.nextInt(pnlPerTrade.length)];
                if (eq <= floor + 1e-12) { ruined++; break; }
            }
        }
        return (double) ruined / sims;
    }
}
