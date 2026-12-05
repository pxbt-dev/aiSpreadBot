package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FeeModelTest {

    private static final double EPS = 1e-9;

    @Test
    void takerFeeFollowsDocsFormula() {
        // 100 shares at 0.50 in a crypto market: 100 × 0.07 × 0.5 × 0.5 = 1.75 USDC
        assertEquals(1.75, FeeModel.takerFee(100, 0.50, 0.07), EPS);
        // 10 shares at 0.20, sports: 10 × 0.05 × 0.2 × 0.8 = 0.08
        assertEquals(0.08, FeeModel.takerFee(10, 0.20, 0.05), EPS);
    }

    @Test
    void takerFeeIsRoundedToFiveDecimals() {
        // 1 × 0.04 × 0.333 × 0.667 = 0.008884... → 0.00888
        assertEquals(0.00888, FeeModel.takerFee(1, 0.333, 0.04), EPS);
        // Anything under 0.000005 rounds to zero
        assertEquals(0.0, FeeModel.takerFee(1, 0.0001, 0.04), EPS);
    }

    @Test
    void feeIsZeroForFeeFreeCategoriesAndBadInputs() {
        assertEquals(0.0, FeeModel.takerFee(100, 0.5, FeeModel.rateForCategory("Geopolitics")), EPS);
        assertEquals(0.0, FeeModel.takerFee(0, 0.5, 0.05), EPS);
        assertEquals(0.0, FeeModel.takerFee(100, 0.0, 0.05), EPS);
        assertEquals(0.0, FeeModel.takerFee(100, 1.0, 0.05), EPS);
    }

    @Test
    void feeIsLargestAtFiftyCentsAndSymmetric() {
        double mid = FeeModel.feePerShare(0.5, 0.05);
        assertTrue(mid > FeeModel.feePerShare(0.3, 0.05));
        assertEquals(FeeModel.feePerShare(0.3, 0.05), FeeModel.feePerShare(0.7, 0.05), EPS);
    }

    @Test
    void effectivePricesAddFeeOnBuyAndRemoveItOnSell() {
        // ask 0.40, r 0.05 → fee/share = 0.05 × 0.4 × 0.6 = 0.012
        assertEquals(0.412, FeeModel.effectiveBuyPrice(0.40, 0.05), EPS);
        assertEquals(0.388, FeeModel.effectiveSellPrice(0.40, 0.05), EPS);
    }

    @Test
    void categoryRatesMatchDocs() {
        assertEquals(0.07, FeeModel.rateForCategory("Crypto"), EPS);
        assertEquals(0.05, FeeModel.rateForCategory("sports"), EPS);
        assertEquals(0.04, FeeModel.rateForCategory("Politics"), EPS);
        assertEquals(0.05, FeeModel.rateForCategory("Weather"), EPS);
        assertEquals(0.0,  FeeModel.rateForCategory("geopolitics"), EPS);
        assertEquals(FeeModel.DEFAULT_RATE, FeeModel.rateForCategory("something new"), EPS);
        assertEquals(FeeModel.DEFAULT_RATE, FeeModel.rateForCategory(null), EPS);
    }

    @Test
    void classifyFallsBackToHints() {
        assertEquals(0.04, FeeModel.classifyRate("Politics", "Will X win?", false, false), EPS);
        assertEquals(0.05, FeeModel.classifyRate(null, "Rain in NYC?", true, false), EPS);
        assertEquals(0.05, FeeModel.classifyRate("", "Lakers vs Celtics", false, true), EPS);
        assertEquals(0.07, FeeModel.classifyRate(null, "Bitcoin Up or Down - 5 min", false, false), EPS);
        assertEquals(FeeModel.DEFAULT_RATE, FeeModel.classifyRate(null, "Will it happen?", false, false), EPS);
    }

    @Test
    void tokenRegistryDefaultsWhenUnknown() {
        FeeModel model = new FeeModel();
        model.registerToken("abc", 0.07);
        assertEquals(0.07, model.rateForToken("abc"), EPS);
        assertEquals(FeeModel.DEFAULT_RATE, model.rateForToken("unknown"), EPS);
    }
}
