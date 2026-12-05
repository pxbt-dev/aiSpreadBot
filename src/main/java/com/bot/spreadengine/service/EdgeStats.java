package com.bot.spreadengine.service;

import java.util.Collection;

/**
 * Mean, sample standard deviation and t statistic of a series of per-trade values.
 * <p>t = mean / (sd / √n). With n ≥ ~30, t ≥ 2 means the mean is unlikely (≈2.5% one-sided)
 * to be positive by luck alone. t is NaN when n &lt; 2 or the values have zero spread.
 */
public record EdgeStats(int n, double mean, double sd, double tStat) {

    public static final EdgeStats EMPTY = new EdgeStats(0, 0.0, 0.0, Double.NaN);

    public static EdgeStats of(Collection<Double> values) {
        int n = values.size();
        if (n == 0) return EMPTY;
        double sum = 0;
        for (double v : values) sum += v;
        double mean = sum / n;
        if (n < 2) return new EdgeStats(n, mean, 0.0, Double.NaN);
        double ss = 0;
        for (double v : values) ss += (v - mean) * (v - mean);
        double sd = Math.sqrt(ss / (n - 1));
        double t = sd > 0 ? mean / (sd / Math.sqrt(n)) : Double.NaN;
        return new EdgeStats(n, mean, sd, t);
    }
}
