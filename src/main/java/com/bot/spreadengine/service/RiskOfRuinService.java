package com.bot.spreadengine.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Risk-of-ruin and losing-streak odds for each strategy, for the EDGE tab.
 *
 * <p>Each strategy's closed trades (from {@link EdgeTracker}) are resampled to answer, over the
 * next {@code risk.ruin-horizon-trades} trades:
 * <ul>
 *   <li>how long a losing streak to plan for, from its win rate;</li>
 *   <li>the odds of a 20% drawdown and of tripping the kill switch (40% below the start) when
 *       risking 1%, 2% or 3% of equity a trade, and when forced to the exchange's 5-share minimum;</li>
 *   <li>how big the bankroll must be before always buying the 5-share minimum keeps the kill-switch
 *       odds at or under 5%.</li>
 * </ul>
 * Results are cached and only recomputed when a trade closes or equity moves.
 */
@Service
public class RiskOfRuinService {

    /** Fewer closed trades than this and the resampling says nothing useful. */
    public static final int MIN_TRADES = 10;
    public static final double DRAWDOWN = 0.20;
    public static final double MAX_ACCEPTABLE_RUIN = 0.05;
    public static final int PLAN_STREAK_CONFIDENCE_PCT = 95;
    static final double[] RISK_LEVELS = {0.01, 0.02, 0.03};
    static final double[] BANKROLL_GRID = {PositionService.INITIAL_BANKROLL, 25, 50, 100, 150, 250, 500, 1000, 2500};

    private final EdgeTracker edgeTracker;
    private final PositionService positions;

    @Value("${risk.max-risk-per-trade-pct:0.02}") double maxRiskPerTradePct = 0.02;
    @Value("${risk.ruin-horizon-trades:100}") int horizon = 100;
    @Value("${risk.ruin-simulations:4000}") int sims = 4000;

    /** Equity moves with every mark, so between closed trades recompute at most this often. */
    private static final long REFRESH_MS = 60_000;

    private volatile int cachedTrades = -1;
    private volatile long cachedAt = 0;
    private volatile Map<String, Object> cached = Map.of();

    public RiskOfRuinService(EdgeTracker edgeTracker, PositionService positions) {
        this.edgeTracker = edgeTracker;
        this.positions = positions;
    }

    public Map<String, Object> summary() {
        List<EdgeTracker.EdgeTrade> trades = edgeTracker.getTrades();
        double equity = positions.getEquity();
        long now = System.currentTimeMillis();
        if (trades.size() != cachedTrades || now - cachedAt > REFRESH_MS) {
            cached = compute(trades, equity);
            cachedTrades = trades.size();
            cachedAt = now;
        }
        return cached;
    }

    Map<String, Object> compute(List<EdgeTracker.EdgeTrade> trades, double equity) {
        double base = equity > 0 ? equity : PositionService.INITIAL_BANKROLL;
        int minShares = BtcUpDownMarket.DEFAULT_MIN_SHARES;
        double ruin = PositionService.KILL_SWITCH_DRAWDOWN_PCT;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("equity", round(base, 2));
        out.put("riskCapPct", maxRiskPerTradePct);
        out.put("riskCapUsd", round(base * maxRiskPerTradePct, 2));
        out.put("horizon", horizon);
        out.put("drawdownPct", DRAWDOWN);
        out.put("killSwitchPct", ruin);
        out.put("minShares", minShares);
        // The headline: what the 5-share minimum costs at a 0.50 price, against the cap.
        out.put("minStakeAt50Usd", round(minShares * 0.5, 2));
        out.put("minStakeAt50Pct", round(minShares * 0.5 / base, 4));
        out.put("bankrollForMinStakeAt50", maxRiskPerTradePct > 0
            ? round(RiskOfRuin.bankrollForMinStake(minShares, 0.5, maxRiskPerTradePct), 0) : null);

        Map<String, List<EdgeTracker.EdgeTrade>> byStrategy = new TreeMap<>();
        for (EdgeTracker.EdgeTrade t : trades) byStrategy.computeIfAbsent(t.strategy(), k -> new ArrayList<>()).add(t);

        Map<String, Object> rows = new LinkedHashMap<>();
        byStrategy.forEach((name, list) -> rows.put(name, strategyRow(name, list, base, minShares, ruin)));
        out.put("strategies", rows);
        return out;
    }

    private Map<String, Object> strategyRow(String name, List<EdgeTracker.EdgeTrade> list, double equity,
                                            int minShares, double ruin) {
        Map<String, Object> m = new LinkedHashMap<>();
        int n = list.size();
        m.put("trades", n);

        double[] r = new double[n];
        double[] pnlMinStake = new double[n];
        int wins = 0, streak = 0, longest = 0;
        double sumWinR = 0, sumLossR = 0, sumPaid = 0;
        for (int i = 0; i < n; i++) {
            EdgeTracker.EdgeTrade t = list.get(i);
            double paid = t.paid() > 0 ? t.paid() : 1e-9;
            r[i] = (t.received() - t.paid()) / paid;
            pnlMinStake[i] = minShares * (t.received() - t.paid());
            sumPaid += t.paid();
            if (r[i] > 0) { wins++; sumWinR += r[i]; streak = 0; }
            else { sumLossR += r[i]; streak++; longest = Math.max(longest, streak); }
        }
        int losses = n - wins;
        double winRate = n == 0 ? 0 : (double) wins / n;
        double avgPaid = n == 0 ? 0 : sumPaid / n;
        m.put("winRate", round(winRate, 4));
        m.put("avgWinR", wins == 0 ? null : round(sumWinR / wins, 3));
        m.put("avgLossR", losses == 0 ? null : round(sumLossR / losses, 3));
        m.put("expectancyR", n == 0 ? null : round(Arrays.stream(r).average().orElse(0), 3));
        m.put("longestLosingStreak", longest);
        m.put("avgPrice", round(avgPaid, 3));
        double minStakePct = minShares * avgPaid / equity;
        m.put("minStakePct", round(minStakePct, 4));

        if (n < MIN_TRADES) {
            m.put("enough", false);
            return m;
        }
        m.put("enough", true);

        double pLoss = 1 - winRate;
        m.put("pStreak6", round(RiskOfRuin.probLosingStreak(pLoss, 6, horizon), 4));
        int plan = 1;
        while (plan < horizon && RiskOfRuin.probLosingStreak(pLoss, plan, horizon) > 1 - PLAN_STREAK_CONFIDENCE_PCT / 100.0) plan++;
        m.put("planForStreak", plan);
        m.put("lossesToKillAtCap", maxRiskPerTradePct > 0 ? RiskOfRuin.lossesToDrawdown(maxRiskPerTradePct, ruin) : null);
        m.put("lossesToKillAtMinStake", RiskOfRuin.lossesToDrawdown(Math.min(1.0, minStakePct), ruin));

        long seed = name.hashCode();
        Map<String, Object> levels = new LinkedHashMap<>();
        for (double risk : RISK_LEVELS) {
            levels.put(pctLabel(risk), oddsMap(RiskOfRuin.fixedFraction(r, risk, DRAWDOWN, ruin, horizon, sims, new Random(seed))));
        }
        m.put("fixedRisk", levels);
        m.put("minStake", oddsMap(RiskOfRuin.fixedFraction(r, Math.min(1.0, minStakePct), DRAWDOWN, ruin, horizon, sims,
            new Random(seed))));

        // Always buying the 5-share minimum: P(kill switch) for each starting bankroll.
        Map<String, Object> grid = new LinkedHashMap<>();
        Double needed = null;
        for (double b : BANKROLL_GRID) {
            double p = RiskOfRuin.fixedStakeRuin(pnlMinStake, b, ruin, horizon, sims, new Random(seed));
            grid.put(String.format("%.0f", b), round(p, 4));
            if (needed == null && p <= MAX_ACCEPTABLE_RUIN) needed = b;
        }
        m.put("minStakeBankrollRuin", grid);
        m.put("bankrollNeededForMinStake", needed); // null = none on the grid is safe enough
        return m;
    }

    private static Map<String, Object> oddsMap(RiskOfRuin.Odds o) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("pDrawdown", round(o.pDrawdown(), 4));
        m.put("pKill", round(o.pRuin(), 4));
        return m;
    }

    private static String pctLabel(double risk) {
        return String.format("%.0f%%", risk * 100);
    }

    private static double round(double v, int places) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return v;
        double f = Math.pow(10, places);
        return Math.round(v * f) / f;
    }
}
