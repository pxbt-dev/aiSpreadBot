package com.bot.spreadengine.service;

/**
 * Fair probability that a Polymarket "Bitcoin Up or Down" window resolves Up.
 *
 * <p>Zero-drift lognormal model (Black–Scholes digital, risk-neutral drift set to 0 because
 * the horizon is minutes):
 * <pre>
 *   P(Up) = N(d2),   d2 = (ln(S/K) − σ²τ/2) / (σ√τ)
 * </pre>
 * S = current BTC spot, K = BTC price at the window open ("price to beat"), σ = annualised
 * realised volatility, τ = time left in years (minutes left / 525,600).
 *
 * <p><b>TWAP settlement.</b> The markets settle on Chainlink's BTC/USD 60-second TWAP stream
 * rather than a single print. If the settlement value is the average over the last W seconds
 * of the window, the variance of that average is smaller than the variance of the end price:
 * <ul>
 *   <li>more than W seconds left: effective time τ − 2W/3 (variance of the average of a
 *       Brownian path over its last W seconds);</li>
 *   <li>fewer than W seconds left: part of the average is already fixed. With a = (W − t)/W
 *       of it observed at average A, the settlement value is about a·A + (1 − a)·S̄, so
 *       P(Up) = N((a·A + (1 − a)·S − K) / ((1 − a)·S·σ·√(t/3))).</li>
 * </ul>
 * W = 0 gives the plain end-price N(d2). A tie (settlement == K) resolves Up.
 */
public final class FairPriceModel {

    public static final double MINUTES_PER_YEAR = 525_600.0;
    public static final double SECONDS_PER_YEAR = MINUTES_PER_YEAR * 60.0;

    private FairPriceModel() {}

    /** Standard normal CDF (Zelen & Severo / Abramowitz–Stegun 26.2.17, |error| &lt; 7.5e-8). */
    public static double normCdf(double x) {
        if (Double.isNaN(x)) return Double.NaN;
        if (x > 10) return 1.0;
        if (x < -10) return 0.0;
        double t = 1.0 / (1.0 + 0.2316419 * Math.abs(x));
        double poly = t * (0.319381530 + t * (-0.356563782 + t * (1.781477937
            + t * (-1.821255978 + t * 1.330274429))));
        double pdf = Math.exp(-0.5 * x * x) / Math.sqrt(2.0 * Math.PI);
        double upper = pdf * poly; // P(Z > |x|)
        return x >= 0 ? 1.0 - upper : upper;
    }

    /** d2 for spot S, strike K, annual vol σ and τ in years. */
    public static double d2(double spot, double strike, double sigma, double tauYears) {
        return (Math.log(spot / strike) - 0.5 * sigma * sigma * tauYears) / (sigma * Math.sqrt(tauYears));
    }

    /** P(end price ≥ K) = N(d2). At or past expiry, or with no vol, it is 1 if S ≥ K else 0. */
    public static double probUp(double spot, double strike, double sigma, double tauYears) {
        if (spot <= 0 || strike <= 0) return Double.NaN;
        if (tauYears <= 0 || sigma <= 0) return spot >= strike ? 1.0 : 0.0;
        return normCdf(d2(spot, strike, sigma, tauYears));
    }

    /**
     * P(Up) when the window settles on a trailing TWAP of {@code twapWindowSeconds}.
     *
     * @param secondsLeft        seconds until the window closes
     * @param observedAverage    average spot over the part of the TWAP window already elapsed
     *                           (only used when secondsLeft &lt; twapWindowSeconds; NaN → use spot)
     */
    public static double probUpTwap(double spot, double strike, double sigma, double secondsLeft,
                                    double twapWindowSeconds, double observedAverage) {
        if (spot <= 0 || strike <= 0) return Double.NaN;
        double w = Math.max(0.0, twapWindowSeconds);
        if (w == 0.0) return probUp(spot, strike, sigma, secondsLeft / SECONDS_PER_YEAR);
        if (secondsLeft >= w) {
            return probUp(spot, strike, sigma, (secondsLeft - 2.0 * w / 3.0) / SECONDS_PER_YEAR);
        }
        double a = (w - Math.max(0.0, secondsLeft)) / w;          // share of the TWAP already fixed
        double observed = Double.isNaN(observedAverage) || observedAverage <= 0 ? spot : observedAverage;
        double expected = a * observed + (1.0 - a) * spot;
        if (secondsLeft <= 0 || sigma <= 0) return expected >= strike ? 1.0 : 0.0;
        double sd = (1.0 - a) * spot * sigma * Math.sqrt(secondsLeft / 3.0 / SECONDS_PER_YEAR);
        return normCdf((expected - strike) / sd);
    }
}
