package com.bot.spreadengine.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks per-market and per-strategy performance over the session.
 *
 * <p>Learning mechanism:
 * <ul>
 *   <li>Each closed position is recorded (ticker → wins, trades, totalPnL).</li>
 *   <li>After 5+ trades the win rate drives a score multiplier fed back into the
 *       scanner — good markets get boosted, losers get penalised.</li>
 *   <li>Any stop-loss triggers a 30-minute cooldown: the market is excluded from
 *       emitTrade() selection while the cooldown is active.</li>
 * </ul>
 *
 * <p>{@link PositionService} records every realised close here, so every strategy shows up in the
 * dashboard's Strategy Breakdown. Closes are appended to {@code performance.log-path} (JSON lines)
 * and replayed on startup, so the stats survive a redeploy when that path is on the data volume.
 */
@Service
@Slf4j
public class PerformanceTracker {

    private static final int    MIN_TRADES_FOR_SIGNAL = 5;
    private static final long   COOLDOWN_MS           = 30 * 60 * 1000L; // 30 min
    /**
     * UCB exploration constant. Higher → more weight on under-explored markets.
     * 0.5 is a conservative default that balances exploit vs explore.
     */
    private static final double UCB_C                 = 0.5;

    public record MarketStats(int trades, int wins, double totalPnL, long cooldownUntil) {
        public double winRate()    { return trades == 0 ? 0.0 : (double) wins / trades; }
        public boolean onCooldown(){ return System.currentTimeMillis() < cooldownUntil;  }
        /** Minutes remaining on cooldown (0 if not on cooldown). */
        public long cooldownMinutes() {
            long ms = cooldownUntil - System.currentTimeMillis();
            return ms > 0 ? ms / 60_000 : 0;
        }
    }

    /** question/ticker → lifetime stats for this session */
    private final ConcurrentHashMap<String, MarketStats> stats = new ConcurrentHashMap<>();

    /** Per-strategy session totals {strategy → [wins, trades, totalPnL]} */
    private final ConcurrentHashMap<String, double[]> strategyStats = new ConcurrentHashMap<>();

    /** key (token id) → readable market name for the dashboard */
    private final ConcurrentHashMap<String, String> names = new ConcurrentHashMap<>();

    /** One realised close, as written to the log. */
    public record Close(long ts, String key, String name, double pnl, String strategy, boolean stopLoss) {}

    @Value("${performance.log-path:data/performance.jsonl}")
    String logPath = "";

    private final ObjectMapper mapper = new ObjectMapper();

    @PostConstruct
    void load() {
        if (logPath == null || logPath.isBlank()) return;
        Path p = Path.of(logPath);
        if (!Files.exists(p)) return;
        int n = 0, hidden = 0;
        try {
            for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    Close c = mapper.readValue(line, Close.class);
                    // Old simulated MM closes stay in the file but are never counted.
                    if (PositionService.isSimulated(c.strategy())) { hidden++; continue; }
                    apply(c);
                    n++;
                }
                catch (IOException e) { log.warn("📚 Skipping bad performance line: {}", e.getMessage()); }
            }
            log.info("📚 Reloaded {} closed trades from {} ({} simulated ones ignored)", n, logPath, hidden);
        } catch (IOException e) {
            log.warn("📚 Could not read {}: {}", logPath, e.getMessage());
        }
    }

    // ─── Public API ──────────────────────────────────────────────────────────

    /**
     * Record a closed position.
     *
     * @param ticker    short display name for the market
     * @param pnl       realised PnL for this close (signed, dollars)
     * @param strategy  strategy tag (MARKET_MAKING, WEATHER_ARB, …)
     * @param isStopLoss true → apply 30-min cooldown
     */
    public void record(String ticker, double pnl, String strategy, boolean isStopLoss) {
        record(ticker, ticker, pnl, strategy, isStopLoss);
    }

    /**
     * Record a realised close under {@code key} (token id, which the scanner looks up), shown on the
     * dashboard as {@code name}.
     */
    public void record(String key, String name, double pnl, String strategy, boolean isStopLoss) {
        Close c = new Close(System.currentTimeMillis(), key, name == null ? key : name, pnl,
            strategy == null ? "MARKET_MAKING" : strategy, isStopLoss);
        apply(c);
        append(c);
        if (isStopLoss) {
            log.warn("📚 LEARN: '{}' stop-lossed — 30-min cooldown applied", c.name());
        } else {
            MarketStats s = stats.get(key);
            log.debug("📚 LEARN: '{}' pnl={} | winRate={}%",
                c.name(), String.format("%.4f", pnl),
                String.format("%.0f", s.winRate() * 100));
        }
    }

    /** Start the post-stop-loss cooldown on a market without counting another trade. */
    public void startCooldown(String key) {
        long until = System.currentTimeMillis() + COOLDOWN_MS;
        stats.merge(key, new MarketStats(0, 0, 0, until),
            (old, n) -> new MarketStats(old.trades(), old.wins(), old.totalPnL(), until));
        log.warn("📚 LEARN: '{}' stop-lossed — 30-min cooldown applied", names.getOrDefault(key, key));
    }

    private void apply(Close c) {
        double pnl = c.pnl();
        long cooldown = c.stopLoss() ? c.ts() + COOLDOWN_MS : 0L;
        stats.merge(c.key(),
            new MarketStats(1, pnl > 0 ? 1 : 0, pnl, cooldown),
            (old, n) -> new MarketStats(
                old.trades() + 1,
                old.wins()   + (pnl > 0 ? 1 : 0),
                old.totalPnL() + pnl,
                c.stopLoss() ? cooldown : old.cooldownUntil()
            ));
        if (c.name() != null) names.put(c.key(), c.name());
        strategyStats.merge(c.strategy(),
            new double[]{pnl > 0 ? 1 : 0, 1, pnl},
            (old, n) -> new double[]{old[0] + n[0], old[1] + 1, old[2] + pnl});
    }

    private synchronized void append(Close c) {
        if (logPath == null || logPath.isBlank()) return;
        try {
            Path p = Path.of(logPath);
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            Files.writeString(p, mapper.writeValueAsString(c) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("📚 Could not append to {}: {}", logPath, e.getMessage());
        }
    }

    /** Readable name for a market key (falls back to the key). */
    public String nameOf(String key) {
        return names.getOrDefault(key, key);
    }

    /** Returns true if this market is currently in its post-stop-loss cooldown. */
    public boolean isOnCooldown(String ticker) {
        MarketStats s = stats.get(ticker);
        return s != null && s.onCooldown();
    }

    /**
     * UCB (Upper Confidence Bound) score multiplier for the scanner.
     *
     * <p>score_i = estimatedValue_i + C × √(ln(N+1) / n_i)
     * <ul>
     *   <li>estimatedValue_i = win rate for market i (0–1)</li>
     *   <li>N = total trades across all markets (global pull count)</li>
     *   <li>n_i = trades for this market (arm pull count)</li>
     * </ul>
     * Markets with few trades get a large exploration bonus, pushing them to the top
     * until enough data accumulates. Markets with high win rates are exploited.
     * Output is clamped to [0.30, 1.50].
     */
    public double getScoreMultiplier(String ticker) {
        int N = stats.values().stream().mapToInt(MarketStats::trades).sum();
        MarketStats s = stats.get(ticker);

        // Market never traded — give exploration bonus proportional to how much
        // we've traded elsewhere; neutral when there's no global data yet.
        if (s == null || s.trades() == 0) {
            if (N == 0) return 1.0;
            double bonus = UCB_C * Math.sqrt(Math.log(N + 1.0));
            return Math.min(1.50, 1.0 + Math.min(0.50, bonus));
        }

        int n = s.trades();
        double estimatedValue  = s.winRate();                             // [0, 1]
        double explorationTerm = UCB_C * Math.sqrt(Math.log(N + 1.0) / n);
        double ucb = estimatedValue + explorationTerm;                    // typically [0, ~2]

        // Linear map: ucb=0 → 0.30, ucb=1.0 → 1.10, ucb=1.5 → 1.50
        double multiplier = 0.30 + (ucb / 1.5) * 1.20;
        double result = Math.max(0.30, Math.min(1.50, multiplier));

        if (n >= MIN_TRADES_FOR_SIGNAL) {
            log.debug("📊 UCB [{}]: wr={:.2f} explo={:.3f} ucb={:.3f} → x{:.2f}",
                ticker, estimatedValue, explorationTerm, ucb, result);
        }
        return result;
    }

    /** Snapshot of all market stats for broadcast to the UI. */
    public Map<String, MarketStats> getAllStats() {
        return Collections.unmodifiableMap(stats);
    }

    /** Per-strategy aggregates for the analytics panel. */
    public Map<String, double[]> getStrategyStats() {
        return Collections.unmodifiableMap(strategyStats);
    }
}
