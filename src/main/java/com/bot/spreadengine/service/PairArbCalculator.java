package com.bot.spreadengine.service;

import java.util.Optional;

/**
 * Pure YES+NO pair-arbitrage maths, kept free of Spring/HTTP so it can be unit-tested.
 *
 * <p>A pair is only a real lock when you can <em>buy</em> both legs for less than the
 * $1 the winning leg redeems for. That means summing the best <b>asks</b> (not midpoints)
 * plus the taker fee on each leg, and buying the <b>same number of shares</b> on each side —
 * otherwise one outcome pays more than the other and the "arb" is a directional bet.
 *
 * <p>Note: on Polymarket a NO bid at q is the same order as a YES ask at 1−q, so in a single
 * binary market askYES + askNO is normally ≥ $1 (it equals 1 + the YES spread). A genuine lock
 * here should be rare; this check exists so the bot never enters a fake one.
 */
public final class PairArbCalculator {

    private PairArbCalculator() {}

    /**
     * @param shares          shares bought on EACH leg
     * @param yesAsk          best YES ask paid
     * @param noAsk           best NO ask paid
     * @param costPerPair     yesAsk + noAsk + taker fee on both legs (per share pair)
     * @param profitPerPair   1 − costPerPair
     * @param totalCost       costPerPair × shares (USDC)
     * @param lockedProfit    profitPerPair × shares (USDC)
     */
    public record Quote(int shares, double yesAsk, double noAsk, double yesEffective, double noEffective,
                        double costPerPair, double profitPerPair, double totalCost, double lockedProfit) {}

    /**
     * Evaluates a pair entry.
     *
     * @param yes           top of the YES book
     * @param no            top of the NO book
     * @param feeRate       taker fee rate r for this market
     * @param budgetUsd     max USDC to spend on the whole pair
     * @param minProfitPerPair minimum profit per share-pair after fees (e.g. 0.01)
     * @return a quote when buying equal shares at the best asks locks in at least the minimum profit
     */
    public static Optional<Quote> evaluate(OrderBookTop yes, OrderBookTop no, double feeRate,
                                           double budgetUsd, double minProfitPerPair) {
        if (yes == null || no == null || !yes.hasAsk() || !no.hasAsk()) return Optional.empty();

        double yesEff = FeeModel.effectiveBuyPrice(yes.bestAsk(), feeRate);
        double noEff  = FeeModel.effectiveBuyPrice(no.bestAsk(),  feeRate);
        double costPerPair   = yesEff + noEff;
        double profitPerPair = 1.0 - costPerPair;
        if (profitPerPair < minProfitPerPair) return Optional.empty();

        int shares = equalShares(budgetUsd, costPerPair, yes.askSize(), no.askSize());
        if (shares <= 0) return Optional.empty();

        return Optional.of(new Quote(shares, yes.bestAsk(), no.bestAsk(), yesEff, noEff,
            costPerPair, profitPerPair, costPerPair * shares, profitPerPair * shares));
    }

    /**
     * Number of shares to buy on EACH leg: limited by budget and by the thinner of the two
     * top-of-book ask sizes (so both legs can actually fill at the quoted price).
     */
    public static int equalShares(double budgetUsd, double costPerPair, double yesAskSize, double noAskSize) {
        if (budgetUsd <= 0 || costPerPair <= 0) return 0;
        double byBudget = Math.floor(budgetUsd / costPerPair + 1e-9);
        double byDepth  = Math.floor(Math.min(yesAskSize, noAskSize));
        return (int) Math.max(0, Math.min(byBudget, byDepth));
    }
}
