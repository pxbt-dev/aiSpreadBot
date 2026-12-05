package com.bot.spreadengine.service;

import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Polymarket taker fee model.
 *
 * <p>Source: https://docs.polymarket.com/trading/fees
 * <pre>
 *   fee (USDC) = C × r × p × (1 − p)
 * </pre>
 * where C is the number of shares, p the share price and r the category fee rate.
 * Only takers pay; makers pay nothing. Fees are rounded to 5 decimals (min 0.00001 USDC).
 * Winning shares redeem for the full $1 — there is no fee on the payout.
 *
 * <p>Every strategy that crosses the spread (buys at the ask / sells at the bid) is a taker,
 * so EV, Kelly sizing, arb thresholds and paper fills must all use the price <em>after</em> fee:
 * <ul>
 *   <li>buy:  effective cost per share     = ask + r·ask·(1 − ask)</li>
 *   <li>sell: effective proceeds per share = bid − r·bid·(1 − bid)</li>
 * </ul>
 */
@Component
public class FeeModel {

    /** Rate used when a token's category is unknown ("Other / General" in the docs). */
    public static final double DEFAULT_RATE = 0.05;

    private static final Map<String, Double> CATEGORY_RATES = Map.ofEntries(
        Map.entry("crypto",      0.07),
        Map.entry("sports",      0.05),
        Map.entry("finance",     0.04),
        Map.entry("politics",    0.04),
        Map.entry("economics",   0.05),
        Map.entry("culture",     0.05),
        Map.entry("weather",     0.05),
        Map.entry("other",       0.05),
        Map.entry("mentions",    0.04),
        Map.entry("tech",        0.04),
        Map.entry("geopolitics", 0.0),
        Map.entry("combos",      0.05)
    );

    /** tokenId → taker fee rate, filled in by the scanners as they classify markets. */
    private final Map<String, Double> tokenRates = new ConcurrentHashMap<>();

    // ─── Pure formulas (static so they can be unit-tested without Spring) ───────

    /** Taker fee rate for a category name; unknown or blank → {@link #DEFAULT_RATE}. */
    public static double rateForCategory(String category) {
        if (category == null || category.isBlank()) return DEFAULT_RATE;
        return CATEGORY_RATES.getOrDefault(category.trim().toLowerCase(Locale.ROOT), DEFAULT_RATE);
    }

    /** Fee in USDC for a taker trade of {@code shares} at {@code price}, rounded to 5 decimals. */
    public static double takerFee(double shares, double price, double rate) {
        if (shares <= 0 || price <= 0 || price >= 1 || rate <= 0) return 0.0;
        double raw = shares * rate * price * (1.0 - price);
        return Math.round(raw * 100_000.0) / 100_000.0;
    }

    /** Fee per share (unrounded) — used for per-share thresholds and EV. */
    public static double feePerShare(double price, double rate) {
        if (price <= 0 || price >= 1 || rate <= 0) return 0.0;
        return rate * price * (1.0 - price);
    }

    /** Cost per share of buying at {@code ask} as a taker, fee included. */
    public static double effectiveBuyPrice(double ask, double rate) {
        return ask + feePerShare(ask, rate);
    }

    /** Proceeds per share of selling at {@code bid} as a taker, fee deducted. */
    public static double effectiveSellPrice(double bid, double rate) {
        return bid - feePerShare(bid, rate);
    }

    // ─── Per-token rate registry ────────────────────────────────────────────────

    public void registerToken(String tokenId, double rate) {
        if (tokenId != null && !tokenId.isEmpty()) tokenRates.put(tokenId, rate);
    }

    public double rateForToken(String tokenId) {
        if (tokenId == null) return DEFAULT_RATE;
        return tokenRates.getOrDefault(tokenId, DEFAULT_RATE);
    }

    /**
     * Best-effort category classification for a Gamma market.
     * Uses the market's {@code category} field when present, then falls back to
     * simple hints (weather flag, sports start time, crypto keywords).
     */
    public static double classifyRate(Object gammaCategory, String question, boolean isWeather, boolean hasGameStart) {
        if (gammaCategory != null && !gammaCategory.toString().isBlank()) {
            String c = gammaCategory.toString().trim().toLowerCase(Locale.ROOT);
            if (CATEGORY_RATES.containsKey(c)) return CATEGORY_RATES.get(c);
            if (c.contains("crypto")) return CATEGORY_RATES.get("crypto");
            if (c.contains("sport"))  return CATEGORY_RATES.get("sports");
            if (c.contains("politic")) return CATEGORY_RATES.get("politics");
        }
        if (isWeather) return CATEGORY_RATES.get("weather");
        if (hasGameStart) return CATEGORY_RATES.get("sports");
        String q = question == null ? "" : question.toLowerCase(Locale.ROOT);
        if (q.matches(".*\\b(bitcoin|btc|ethereum|eth|solana|sol|xrp|crypto|doge)\\b.*")) {
            return CATEGORY_RATES.get("crypto");
        }
        return DEFAULT_RATE;
    }
}
