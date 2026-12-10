package com.bot.spreadengine.service;

import java.util.Collection;

/**
 * Is a backtest or live edge real, or noise / the luckiest of many tries?
 *
 * <p>Formulas follow the MIT-licensed <a href="https://github.com/51bodila/quant-trading-math">
 * quant-trading-math</a> reference (levels 2 and 10), ported to plain Java:
 * <ul>
 *   <li><b>Sharpe t</b>: t = SR·√n, with SR = mean/sd per trade (the same number as
 *       {@link EdgeStats#tStat()}).</li>
 *   <li><b>Bonferroni</b>: with k strategies/variants tested, each one needs p &lt; α/k, i.e.
 *       t ≥ Φ⁻¹(1 − α/k) one-sided. k = 1 → 1.64, k = 5 → 2.33, k = 20 → 2.81.</li>
 *   <li><b>Probabilistic Sharpe Ratio</b> (Bailey &amp; López de Prado): the z score
 *       (SR − SR*)·√(n−1) / √(1 − γ₃·SR + (γ₄−1)/4·SR²). It corrects the t stat for skew and fat
 *       tails, which matters here: buying a 0.90 favourite wins a little 90% of the time and loses
 *       a lot 10% of the time (strong negative skew), so the plain t overstates the evidence.</li>
 *   <li><b>Expected max Sharpe</b> of N worthless tries (the benchmark the Deflated Sharpe uses):
 *       SR₀ = σ_SR·[(1−γ)·Φ⁻¹(1−1/N) + γ·Φ⁻¹(1−1/(N·e))], γ = Euler–Mascheroni.</li>
 * </ul>
 */
public final class SignificanceMath {

    private SignificanceMath() {}

    private static final double EULER_GAMMA = 0.5772156649015329;

    /** Mean, sd, sample skew and raw (non-excess) kurtosis of a series; NaN-free when n ≥ 2. */
    public record Moments(int n, double mean, double sd, double skew, double kurtosis) {
        /** Per-trade Sharpe ratio, NaN when sd = 0. */
        public double sharpe() { return sd > 0 ? mean / sd : Double.NaN; }
    }

    public static Moments moments(Collection<Double> values) {
        int n = values.size();
        if (n == 0) return new Moments(0, 0, 0, 0, 3);
        double sum = 0;
        for (double v : values) sum += v;
        double mean = sum / n;
        double m2 = 0, m3 = 0, m4 = 0;
        for (double v : values) {
            double d = v - mean;
            m2 += d * d; m3 += d * d * d; m4 += d * d * d * d;
        }
        m2 /= n; m3 /= n; m4 /= n;
        double sd = n > 1 ? Math.sqrt(m2 * n / (n - 1)) : 0.0;
        double skew = m2 > 0 ? m3 / Math.pow(m2, 1.5) : 0.0;
        double kurt = m2 > 0 ? m4 / (m2 * m2) : 3.0;
        return new Moments(n, mean, sd, skew, kurt);
    }

    /** t ≈ SR·√n. */
    public static double sharpeTStat(double sharpe, int n) {
        return sharpe * Math.sqrt(n);
    }

    /** One-sided t (z) needed for each of {@code nTests} tests to keep the family-wise error ≤ α. */
    public static double bonferroniT(double familyAlpha, int nTests) {
        if (!(familyAlpha > 0 && familyAlpha < 1)) return Double.NaN;
        return inverseNormalCdf(1.0 - familyAlpha / Math.max(1, nTests));
    }

    /**
     * PSR z score against {@code srBenchmark}: Φ(z) is the probability the true per-trade Sharpe
     * beats the benchmark. NaN when n &lt; 2, sd = 0, or skew/kurtosis make the variance ≤ 0.
     */
    public static double psrZ(Moments m, double srBenchmark) {
        double sr = m.sharpe();
        if (m.n() < 2 || Double.isNaN(sr)) return Double.NaN;
        double var = 1.0 - m.skew() * sr + (m.kurtosis() - 1.0) / 4.0 * sr * sr;
        if (var <= 0) return Double.NaN;
        return (sr - srBenchmark) * Math.sqrt(m.n() - 1) / Math.sqrt(var);
    }

    /** Probabilistic Sharpe Ratio: P(true Sharpe &gt; benchmark). */
    public static double probabilisticSharpe(Moments m, double srBenchmark) {
        double z = psrZ(m, srBenchmark);
        return Double.isNaN(z) ? Double.NaN : normalCdf(z);
    }

    /** Sharpe the luckiest of {@code nTrials} zero-edge tries is expected to show. */
    public static double expectedMaxSharpe(int nTrials, double srStd) {
        if (nTrials <= 1) return 0.0;
        double a = inverseNormalCdf(1.0 - 1.0 / nTrials);
        double b = inverseNormalCdf(1.0 - 1.0 / (nTrials * Math.E));
        return srStd * ((1.0 - EULER_GAMMA) * a + EULER_GAMMA * b);
    }

    /** Deflated Sharpe: PSR against the expected max Sharpe of {@code nTrials} tries. */
    public static double deflatedSharpe(Moments m, int nTrials, double srStd) {
        return probabilisticSharpe(m, expectedMaxSharpe(nTrials, srStd));
    }

    // ─── Normal distribution ────────────────────────────────────────────────

    /** Φ(x), via erfc (Numerical Recipes erfcc, |error| &lt; 1.2e-7). */
    public static double normalCdf(double x) {
        return 0.5 * erfc(-x / Math.sqrt(2.0));
    }

    private static double erfc(double x) {
        double z = Math.abs(x);
        double t = 1.0 / (1.0 + 0.5 * z);
        double r = t * Math.exp(-z * z - 1.26551223 + t * (1.00002368 + t * (0.37409196 + t * (0.09678418
            + t * (-0.18628806 + t * (0.27886807 + t * (-1.13520398 + t * (1.48851587
            + t * (-0.82215223 + t * 0.17087277)))))))));
        return x >= 0 ? r : 2.0 - r;
    }

    /** Φ⁻¹(p), Acklam's rational approximation (relative error &lt; 1.2e-9). */
    public static double inverseNormalCdf(double p) {
        if (p <= 0) return Double.NEGATIVE_INFINITY;
        if (p >= 1) return Double.POSITIVE_INFINITY;
        final double[] a = {-3.969683028665376e+01, 2.209460984245205e+02, -2.759285104469687e+02,
            1.383577518672690e+02, -3.066479806614716e+01, 2.506628277459239e+00};
        final double[] b = {-5.447609879822406e+01, 1.615858368580409e+02, -1.556989798598866e+02,
            6.680131188771972e+01, -1.328068155288572e+01};
        final double[] c = {-7.784894002430293e-03, -3.223964580411365e-01, -2.400758277161838e+00,
            -2.549732539343734e+00, 4.374664141464968e+00, 2.938163982698783e+00};
        final double[] d = {7.784695709041462e-03, 3.224671290700398e-01, 2.445134137142996e+00,
            3.754408661907416e+00};
        final double pLow = 0.02425;
        if (p < pLow) {
            double q = Math.sqrt(-2 * Math.log(p));
            return (((((c[0] * q + c[1]) * q + c[2]) * q + c[3]) * q + c[4]) * q + c[5])
                / ((((d[0] * q + d[1]) * q + d[2]) * q + d[3]) * q + 1);
        }
        if (p > 1 - pLow) {
            double q = Math.sqrt(-2 * Math.log(1 - p));
            return -(((((c[0] * q + c[1]) * q + c[2]) * q + c[3]) * q + c[4]) * q + c[5])
                / ((((d[0] * q + d[1]) * q + d[2]) * q + d[3]) * q + 1);
        }
        double q = p - 0.5, r = q * q;
        return (((((a[0] * r + a[1]) * r + a[2]) * r + a[3]) * r + a[4]) * r + a[5]) * q
            / (((((b[0] * r + b[1]) * r + b[2]) * r + b[3]) * r + b[4]) * r + 1);
    }
}
