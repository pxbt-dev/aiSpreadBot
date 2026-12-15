package com.bot.spreadengine.service;

import io.github.ccxt.BaseExchange;
import io.github.ccxt.Exchange;
import io.github.ccxt.types.Ticker;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Multi-exchange BTC reference price via <a href="https://github.com/ccxt/ccxt">ccxt</a>.
 *
 * <p>Polls {@code BTC/USD} on several venues ({@code btc-feed.ccxt.exchanges}) and keeps the latest
 * quote from each. The median of the fresh quotes is the reference. {@link BtcPriceFeed} uses it two ways:
 * <ul>
 *   <li>as a cross-check: if the primary print diverges from the median by more than
 *       {@code btc-feed.ccxt.max-divergence-bps}, BTC quoting pauses for that tick;</li>
 *   <li>as a last-resort source ({@code ccxt} in {@code btc-feed.sources}) when the direct feeds fail.</li>
 * </ul>
 * The median of several USD venues is also closer to what Chainlink's aggregated BTC/USD stream reports
 * than any single exchange.
 */
@Service
@Slf4j
public class CcxtPriceFeed {

    public record Quote(String exchange, double price, Instant at) {}

    public record Consensus(double median, int venues, double rangeBps, Instant oldest) {}

    public enum CheckStatus { OK, DIVERGED, NO_REFERENCE, SKIPPED }

    /** Result of comparing a primary print with the ccxt median. {@code bps} is NaN without a reference. */
    public record Check(CheckStatus status, double bps, double reference, int venues) {
        public boolean blocks() { return status == CheckStatus.DIVERGED; }
    }

    /** Fetches one price; swapped out in tests. */
    @FunctionalInterface
    public interface TickerSource {
        CompletableFuture<Double> lastPrice(String exchangeId, String symbol);
    }

    private final boolean enabled;
    private final List<String> exchanges;
    private final String symbol;
    private final long maxAgeSeconds;
    private final int minVenues;
    private final double maxDivergenceBps;
    private final boolean requireReference;
    private final TickerSource source;

    private final Map<String, Quote> latest = new ConcurrentHashMap<>();
    private final Map<String, String> errors = new ConcurrentHashMap<>();
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();

    @Autowired
    public CcxtPriceFeed(@Value("${btc-feed.ccxt.enabled:true}") boolean enabled,
                         @Value("${btc-feed.ccxt.exchanges:kraken,bitstamp,coinbaseexchange,gemini}") String exchanges,
                         @Value("${btc-feed.ccxt.symbol:BTC/USD}") String symbol,
                         @Value("${btc-feed.ccxt.max-age-seconds:10}") long maxAgeSeconds,
                         @Value("${btc-feed.ccxt.min-venues:2}") int minVenues,
                         @Value("${btc-feed.ccxt.max-divergence-bps:25}") double maxDivergenceBps,
                         @Value("${btc-feed.ccxt.require-reference:false}") boolean requireReference,
                         @Value("${btc-feed.ccxt.timeout-ms:4000}") int timeoutMs) {
        this(enabled, exchanges, symbol, maxAgeSeconds, minVenues, maxDivergenceBps, requireReference,
            new CcxtTickerSource(timeoutMs));
    }

    public CcxtPriceFeed(boolean enabled, String exchanges, String symbol, long maxAgeSeconds, int minVenues,
                         double maxDivergenceBps, boolean requireReference, TickerSource source) {
        this.enabled = enabled;
        this.exchanges = Arrays.stream(exchanges.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        this.symbol = symbol;
        this.maxAgeSeconds = maxAgeSeconds;
        this.minVenues = Math.max(1, minVenues);
        this.maxDivergenceBps = maxDivergenceBps;
        this.requireReference = requireReference;
        this.source = source;
    }

    // ─── Polling ─────────────────────────────────────────────────────────────

    @Scheduled(fixedRateString = "${btc-feed.ccxt.poll-ms:2000}", initialDelay = 3000)
    public void poll() {
        if (!enabled) return;
        for (String ex : exchanges) {
            if (!inFlight.add(ex)) continue; // previous request still running (e.g. first loadMarkets)
            CompletableFuture<Double> f;
            try {
                f = source.lastPrice(ex, symbol);
            } catch (Throwable t) {
                f = CompletableFuture.failedFuture(t);
            }
            f.orTimeout(15, TimeUnit.SECONDS).whenComplete((px, err) -> {
                inFlight.remove(ex);
                if (err != null) {
                    Throwable root = BaseExchange.unwrap(err);
                    String msg = root.getClass().getSimpleName() + ": " + root.getMessage();
                    if (!msg.equals(errors.put(ex, msg))) log.debug("[ccxt] {} failed: {}", ex, msg);
                } else if (px != null && px > 0 && Double.isFinite(px)) {
                    record(new Quote(ex, px, Instant.now()));
                }
            });
        }
    }

    void record(Quote q) {
        latest.put(q.exchange(), q);
        errors.remove(q.exchange());
    }

    // ─── Reference price ─────────────────────────────────────────────────────

    public boolean isEnabled() { return enabled; }

    public Optional<Consensus> consensus(Instant now) {
        return consensus(new ArrayList<>(latest.values()), now, maxAgeSeconds, minVenues);
    }

    /** Compares {@code price} (from {@code source}) with the median at {@code at}. */
    public Check check(double price, String source, Instant at) {
        if (!enabled || "ccxt".equals(source)) return new Check(CheckStatus.SKIPPED, Double.NaN, Double.NaN, 0);
        return assess(price, consensus(at), maxDivergenceBps, requireReference);
    }

    // ─── Pure maths (static for tests) ───────────────────────────────────────

    static Optional<Consensus> consensus(Collection<Quote> quotes, Instant now, long maxAgeSeconds, int minVenues) {
        Instant cutoff = now.minusSeconds(maxAgeSeconds);
        List<Quote> fresh = quotes.stream()
            .filter(q -> !q.at().isBefore(cutoff) && !q.at().isAfter(now.plusSeconds(maxAgeSeconds)))
            .toList();
        if (fresh.size() < Math.max(1, minVenues)) return Optional.empty();
        double[] px = fresh.stream().mapToDouble(Quote::price).sorted().toArray();
        double med = median(px);
        double rangeBps = (px[px.length - 1] - px[0]) / med * 10_000;
        Instant oldest = fresh.stream().map(Quote::at).min(Comparator.naturalOrder()).orElse(now);
        return Optional.of(new Consensus(med, px.length, rangeBps, oldest));
    }

    /** Median of an already sorted array. */
    static double median(double[] sorted) {
        int n = sorted.length;
        if (n == 0) return Double.NaN;
        return n % 2 == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0;
    }

    static double divergenceBps(double price, double reference) {
        return Math.abs(price - reference) / reference * 10_000;
    }

    static Check assess(double price, Optional<Consensus> ref, double maxBps, boolean requireReference) {
        if (ref.isEmpty()) {
            return new Check(requireReference ? CheckStatus.DIVERGED : CheckStatus.NO_REFERENCE, Double.NaN, Double.NaN, 0);
        }
        Consensus c = ref.get();
        double bps = divergenceBps(price, c.median());
        return new Check(bps > maxBps ? CheckStatus.DIVERGED : CheckStatus.OK, bps, c.median(), c.venues());
    }

    // ─── Status ──────────────────────────────────────────────────────────────

    public Map<String, Object> status(Instant now) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("symbol", symbol);
        out.put("maxDivergenceBps", maxDivergenceBps);
        Map<String, Object> venues = new LinkedHashMap<>();
        for (String ex : exchanges) {
            Map<String, Object> v = new LinkedHashMap<>();
            Quote q = latest.get(ex);
            v.put("price", q == null ? null : q.price());
            v.put("ageSeconds", q == null ? null : Duration.between(q.at(), now).toSeconds());
            v.put("error", errors.get(ex));
            venues.put(ex, v);
        }
        out.put("venues", venues);
        consensus(now).ifPresentOrElse(c -> {
            out.put("median", c.median());
            out.put("venuesUsed", c.venues());
            out.put("rangeBps", c.rangeBps());
        }, () -> out.put("median", null));
        return out;
    }

    // ─── ccxt adapter ────────────────────────────────────────────────────────

    /** Lazily builds one ccxt exchange per id. Price = last trade, else bid/ask mid. */
    static final class CcxtTickerSource implements TickerSource {
        private final int timeoutMs;
        private final Map<String, Exchange> clients = new ConcurrentHashMap<>();

        CcxtTickerSource(int timeoutMs) { this.timeoutMs = timeoutMs; }

        @Override
        public CompletableFuture<Double> lastPrice(String exchangeId, String symbol) {
            Exchange ex = clients.computeIfAbsent(exchangeId, id -> {
                Map<String, Object> cfg = new HashMap<>();
                cfg.put("timeout", timeoutMs);
                cfg.put("enableRateLimit", true);
                Object inst = BaseExchange.dynamicallyCreateInstance(id, cfg);
                if (!(inst instanceof Exchange e)) throw new IllegalArgumentException("unknown ccxt exchange: " + id);
                return e;
            });
            return ex.fetchTicker(symbol, new HashMap<>()).thenApply(CcxtTickerSource::priceOf);
        }

        static Double priceOf(Ticker t) {
            if (t == null) return null;
            if (t.last != null && t.last > 0) return t.last;
            if (t.bid != null && t.ask != null && t.bid > 0 && t.ask > 0) return (t.bid + t.ask) / 2;
            return t.close;
        }
    }
}
