package com.bot.spreadengine.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Measures whether each strategy has a real edge, not just a good win rate.
 *
 * <p>For every closed trade it logs, per share:
 * <ul>
 *   <li><b>edge</b> = what the share returned (sale proceeds net of fee, or $1/$0 at resolution)
 *       minus what was paid for it (ask + fee)</li>
 *   <li><b>CLV</b> (closing line value) = the market's closing price minus what was paid. The
 *       closing price is the last mark seen at least {@value #CLOSE_LAG_SECONDS}s before the close,
 *       so for markets that resolve it is the price just before resolution, not the $1/$0 payout.</li>
 * </ul>
 * and keeps n, mean, standard deviation and t statistic per strategy. Positive CLV with few trades
 * is an early sign of edge; a t statistic of 2+ on edge over enough trades is the real test.
 *
 * <p><b>Live gate:</b> {@link #isLiveAllowed} returns false until a strategy has at least
 * {@code edge.min-trades-for-live} closed trades and its edge clears the required t, which is
 * the larger of {@code edge.min-t-stat} and the Bonferroni threshold Φ⁻¹(1 − α/k) for k strategies
 * tested ({@code edge.family-alpha}, {@code edge.strategies-tested}; k defaults to the number of
 * strategies with logged trades). Both the plain t and the skew/kurtosis-corrected PSR z score
 * (see {@link SignificanceMath}) must clear it, so a few lucky favourite wins can't unlock it. Trades are appended to {@code edge.log-path} (JSON lines) and reloaded on
 * startup, so the record survives restarts as long as that path is on persistent storage.
 */
@Service
@Slf4j
public class EdgeTracker {

    /** Closing price = last mark at least this old when the trade closes (10–30s window). */
    public static final long CLOSE_LAG_SECONDS = 10;
    private static final int MARKS_KEPT = 30;

    public record EdgeTrade(String timestamp, String strategy, String tokenId, int qty,
                            double paid, double received, double closingPrice) {
        public double edge() { return received - paid; }
        /** NaN when no closing mark was available. */
        public double clv()  { return Double.isNaN(closingPrice) ? Double.NaN : closingPrice - paid; }
    }

    private record Mark(Instant at, double price) {}

    private final int minTradesForLive;
    private final double minTStat;
    private final double familyAlpha;
    private final int strategiesTested;
    private final String logPath;
    private final ObjectMapper mapper = new ObjectMapper();

    private final List<EdgeTrade> trades = new CopyOnWriteArrayList<>();
    private final Map<String, Deque<Mark>> marks = new ConcurrentHashMap<>();

    @Autowired
    public EdgeTracker(@Value("${edge.min-trades-for-live:100}") int minTradesForLive,
                       @Value("${edge.min-t-stat:2.0}") double minTStat,
                       @Value("${edge.log-path:data/edge-trades.jsonl}") String logPath,
                       @Value("${edge.family-alpha:0.05}") double familyAlpha,
                       @Value("${edge.strategies-tested:0}") int strategiesTested) {
        this.minTradesForLive = minTradesForLive;
        this.minTStat = minTStat;
        this.logPath = logPath;
        this.familyAlpha = familyAlpha;
        this.strategiesTested = strategiesTested;
    }

    /** Without a multiple-testing adjustment (family alpha 0): the gate is just {@code minTStat}. */
    public EdgeTracker(int minTradesForLive, double minTStat, String logPath) {
        this(minTradesForLive, minTStat, logPath, 0.0, 0);
    }

    @PostConstruct
    public void load() {
        if (logPath == null || logPath.isBlank()) return;
        Path p = Path.of(logPath);
        if (!Files.exists(p)) return;
        int hidden = 0;
        List<EdgeTrade> loaded = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(p, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    EdgeTrade t = mapper.readValue(line, EdgeTrade.class);
                    // Old simulated MM fills stay in the file but are never counted.
                    if (PositionService.isSimulated(t.strategy())) hidden++;
                    else loaded.add(t);
                }
                catch (IOException e) { log.warn("[Edge] Skipping bad log line: {}", e.getMessage()); }
            }
            trades.addAll(loaded);
            log.info("📈 [Edge] Loaded {} past trades from {} ({} simulated ones ignored)", loaded.size(), logPath, hidden);
        } catch (IOException e) {
            log.warn("[Edge] Could not read {}: {}", logPath, e.getMessage());
        }
    }

    // ─── Inputs ─────────────────────────────────────────────────────────────

    /** Records a market mark for {@code tokenId} (called on every price refresh). */
    public void observeMark(String tokenId, double price) {
        observeMark(tokenId, price, Instant.now());
    }

    void observeMark(String tokenId, double price, Instant at) {
        if (tokenId == null || price <= 0) return;
        Deque<Mark> dq = marks.computeIfAbsent(tokenId, k -> new ArrayDeque<>());
        synchronized (dq) {
            dq.addLast(new Mark(at, price));
            while (dq.size() > MARKS_KEPT) dq.removeFirst();
        }
    }

    /**
     * Closing price for {@code tokenId} at {@code closeTime}: the newest mark at least
     * {@link #CLOSE_LAG_SECONDS} older than the close, else the oldest mark we have, else NaN.
     */
    public double closingPrice(String tokenId, Instant closeTime) {
        Deque<Mark> dq = marks.get(tokenId);
        if (dq == null) return Double.NaN;
        synchronized (dq) {
            if (dq.isEmpty()) return Double.NaN;
            Instant cutoff = closeTime.minusSeconds(CLOSE_LAG_SECONDS);
            Mark best = null;
            for (Mark m : dq) if (!m.at().isAfter(cutoff)) best = m;
            return (best != null ? best : dq.peekFirst()).price();
        }
    }

    /** Records one closed trade. {@code paid}/{@code received} are per share, fees included. */
    public void recordClose(String strategy, String tokenId, int qty, double paid, double received,
                            double closingPrice) {
        EdgeTrade t = new EdgeTrade(Instant.now().toString(), strategy == null ? "UNKNOWN" : strategy,
            tokenId, qty, paid, received, closingPrice);
        trades.add(t);
        append(t);
        EdgeStats s = edgeStats(t.strategy());
        log.info("📈 [Edge] {} edge={} clv={} | n={} mean={} t={}", t.strategy(),
            String.format("%+.4f", t.edge()),
            Double.isNaN(t.clv()) ? "n/a" : String.format("%+.4f", t.clv()),
            s.n(), String.format("%+.4f", s.mean()), Double.isNaN(s.tStat()) ? "n/a" : String.format("%.2f", s.tStat()));
    }

    /** Convenience: closing price looked up from observed marks at the moment of closing. */
    public void recordClose(String strategy, String tokenId, int qty, double paid, double received) {
        recordClose(strategy, tokenId, qty, paid, received, closingPrice(tokenId, Instant.now()));
    }

    private void append(EdgeTrade t) {
        if (logPath == null || logPath.isBlank()) return;
        try {
            Path p = Path.of(logPath);
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            Files.writeString(p, mapper.writeValueAsString(t) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("[Edge] Could not append to {}: {}", logPath, e.getMessage());
        }
    }

    // ─── Stats ──────────────────────────────────────────────────────────────

    public EdgeStats edgeStats(String strategy) {
        return EdgeStats.of(trades.stream().filter(t -> t.strategy().equals(strategy))
            .map(EdgeTrade::edge).toList());
    }

    public EdgeStats clvStats(String strategy) {
        return EdgeStats.of(trades.stream().filter(t -> t.strategy().equals(strategy))
            .map(EdgeTrade::clv).filter(v -> !Double.isNaN(v)).toList());
    }

    public Set<String> strategies() {
        Set<String> s = new TreeSet<>();
        trades.forEach(t -> s.add(t.strategy()));
        return s;
    }

    public List<EdgeTrade> getTrades() { return List.copyOf(trades); }

    // ─── Live gate ──────────────────────────────────────────────────────────

    /** Number of strategies the gate corrects for: the configured count, else those with trades. */
    public int strategiesTested() {
        return strategiesTested > 0 ? strategiesTested : Math.max(1, strategies().size());
    }

    /** t the edge must reach: max(min-t-stat, Bonferroni t for the strategies tested). */
    public double requiredTStat() {
        double bonf = SignificanceMath.bonferroniT(familyAlpha, strategiesTested());
        return Double.isNaN(bonf) ? minTStat : Math.max(minTStat, bonf);
    }

    public SignificanceMath.Moments edgeMoments(String strategy) {
        return SignificanceMath.moments(trades.stream().filter(t -> t.strategy().equals(strategy))
            .map(EdgeTrade::edge).toList());
    }

    /** True once {@code strategy} has enough closed trades and a significant positive edge. */
    public boolean isLiveAllowed(String strategy) {
        EdgeStats s = edgeStats(strategy);
        if (s.n() < minTradesForLive || Double.isNaN(s.tStat())) return false;
        double req = requiredTStat();
        double psrZ = SignificanceMath.psrZ(edgeMoments(strategy), 0.0);
        return s.tStat() >= req && !Double.isNaN(psrZ) && psrZ >= req;
    }

    /** Human-readable reason for the gate's current state. */
    public String liveGateStatus(String strategy) {
        EdgeStats s = edgeStats(strategy);
        double req = requiredTStat();
        if (s.n() < minTradesForLive) {
            return String.format("%s: %d/%d trades logged — live trading locked", strategy, s.n(), minTradesForLive);
        }
        double psrZ = SignificanceMath.psrZ(edgeMoments(strategy), 0.0);
        String tTxt = Double.isNaN(s.tStat()) ? "n/a" : String.format("%.2f", s.tStat());
        String zTxt = Double.isNaN(psrZ) ? "n/a" : String.format("%.2f", psrZ);
        if (!isLiveAllowed(strategy)) {
            return String.format("%s: edge t=%s, skew-adjusted z=%s < %.2f over %d trades — live trading locked",
                strategy, tTxt, zTxt, req, s.n());
        }
        return String.format("%s: edge t=%s, skew-adjusted z=%s ≥ %.2f over %d trades — live trading allowed",
            strategy, tTxt, zTxt, req, s.n());
    }

    public int getMinTradesForLive() { return minTradesForLive; }
    public double getMinTStat() { return minTStat; }
    public double getFamilyAlpha() { return familyAlpha; }

    /** Per-strategy summary for the dashboard. */
    public Map<String, Object> summary() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String strategy : strategies()) {
            EdgeStats e = edgeStats(strategy);
            EdgeStats c = clvStats(strategy);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("trades", e.n());
            m.put("meanEdge", String.format("%.4f", e.mean()));
            m.put("edgeT", Double.isNaN(e.tStat()) ? "N/A" : String.format("%.2f", e.tStat()));
            m.put("meanClv", c.n() == 0 ? "N/A" : String.format("%.4f", c.mean()));
            m.put("clvT", Double.isNaN(c.tStat()) ? "N/A" : String.format("%.2f", c.tStat()));
            double psr = SignificanceMath.probabilisticSharpe(edgeMoments(strategy), 0.0);
            m.put("psr", Double.isNaN(psr) ? "N/A" : String.format("%.3f", psr));
            m.put("liveAllowed", isLiveAllowed(strategy));
            m.put("gate", liveGateStatus(strategy));
            out.put(strategy, m);
        }
        return out;
    }
}
