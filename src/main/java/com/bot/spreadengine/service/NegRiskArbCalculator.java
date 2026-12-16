package com.bot.spreadengine.service;

import java.util.List;
import java.util.Optional;

/**
 * Pure maths for buying a whole Neg Risk basket, kept free of Spring/HTTP so it can be unit-tested.
 *
 * <p>Buy the <b>same number of shares</b> of one side of every outcome, at the best asks, as a taker:
 * <pre>
 *   cost per unit    = Σ (ask_i + r_i · ask_i · (1 − ask_i))
 *   payout per unit  = 1          (YES basket: exactly one YES wins)
 *                    = N − 1      (NO basket: every NO except the winner's pays)
 *   profit per unit  = payout − cost   → enter only if ≥ the minimum
 * </pre>
 * Shares are capped by budget and by the thinnest top-of-book ask, and must reach every leg's
 * exchange minimum order size, otherwise the lock is reported as unaffordable instead of entered.
 */
public final class NegRiskArbCalculator {

    private NegRiskArbCalculator() {}

    public enum Side { YES, NO }

    /**
     * @param side           which side of every outcome is bought
     * @param legs           number of outcomes in the basket (N)
     * @param asks           best ask paid on each leg
     * @param effective      ask + taker fee on each leg
     * @param costPerUnit    Σ effective (one share of every leg)
     * @param payoutPerUnit  1 for YES, N − 1 for NO
     * @param profitPerUnit  payoutPerUnit − costPerUnit
     * @param maxShares      most shares per leg the thinnest top-of-book allows
     * @param shares         shares per leg to buy (0 = lock exists but can't be afforded / filled)
     * @param totalCost      costPerUnit × shares
     * @param lockedProfit   profitPerUnit × shares
     * @param note           why shares is 0, else null
     */
    public record Quote(Side side, int legs, List<Double> asks, List<Double> effective,
                        double costPerUnit, double payoutPerUnit, double profitPerUnit,
                        int maxShares, int shares, double totalCost, double lockedProfit, String note) {

        public boolean tradable() { return shares > 0; }
        /** Return on the money put in, per unit. */
        public double returnPct() { return costPerUnit > 0 ? profitPerUnit / costPerUnit : 0; }
    }

    /** Cost of one unit of the basket at the best asks, fees included; NaN if any leg has no ask. */
    public static double costPerUnit(List<OrderBookTop> books, List<Double> feeRates) {
        double cost = 0;
        for (int i = 0; i < books.size(); i++) {
            OrderBookTop b = books.get(i);
            if (b == null || !b.hasAsk()) return Double.NaN;
            cost += FeeModel.effectiveBuyPrice(b.bestAsk(), feeRates.get(i));
        }
        return cost;
    }

    /**
     * Evaluates a basket.
     *
     * @param side          YES or NO basket
     * @param books         top of book of the token being bought, one per outcome
     * @param feeRates      taker fee rate per outcome
     * @param minSizes      exchange minimum order size (shares) per outcome
     * @param budgetUsd     max USDC for the whole basket
     * @param minProfitPerUnit minimum locked profit per unit after fees (e.g. 0.01)
     * @return empty when there's no lock (or a leg has no ask); otherwise a quote, which may have
     *         {@code shares == 0} when the lock exists but the budget or book depth can't reach
     *         the minimum order size on every leg
     */
    public static Optional<Quote> evaluate(Side side, List<OrderBookTop> books, List<Double> feeRates,
                                           List<Double> minSizes, double budgetUsd, double minProfitPerUnit) {
        int n = books.size();
        if (n < 2 || feeRates.size() != n || minSizes.size() != n) return Optional.empty();

        double[] asks = new double[n];
        double[] eff = new double[n];
        double cost = 0, thinnest = Double.MAX_VALUE, minSize = 0;
        for (int i = 0; i < n; i++) {
            OrderBookTop b = books.get(i);
            if (b == null || !b.hasAsk()) return Optional.empty();
            asks[i] = b.bestAsk();
            eff[i] = FeeModel.effectiveBuyPrice(b.bestAsk(), feeRates.get(i));
            cost += eff[i];
            thinnest = Math.min(thinnest, b.askSize());
            minSize = Math.max(minSize, minSizes.get(i));
        }
        double payout = side == Side.YES ? 1.0 : n - 1.0;
        double profit = payout - cost;
        if (profit < minProfitPerUnit) return Optional.empty();

        int byDepth = (int) Math.floor(thinnest + 1e-9);
        int byBudget = budgetUsd > 0 ? (int) Math.floor(budgetUsd / cost + 1e-9) : 0;
        int shares = Math.max(0, Math.min(byDepth, byBudget));
        String note = null;
        if (byDepth < minSize) {
            note = String.format("book too thin: %d shares on the thinnest leg, min order %.0f", byDepth, minSize);
            shares = 0;
        } else if (shares < minSize) {
            note = String.format("needs $%.2f for the %.0f-share minimum on every leg, budget $%.2f",
                cost * minSize, minSize, budgetUsd);
            shares = 0;
        }

        return Optional.of(new Quote(side, n, toList(asks), toList(eff), cost, payout, profit,
            byDepth, shares, cost * shares, profit * shares, note));
    }

    private static List<Double> toList(double[] a) {
        Double[] boxed = new Double[a.length];
        for (int i = 0; i < a.length; i++) boxed[i] = a[i];
        return List.of(boxed);
    }
}
