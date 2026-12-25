package com.bot.spreadengine.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * BTC spot feed for {@link BtcFairValueStrategy}: polls a public ticker once a second and keeps
 * the last hour of prints for the window-open price (K), the running TWAP and realised vol.
 *
 * <p>Sources are tried in order ({@code btc-feed.sources}, default {@code coinbase,binance}).
 * Coinbase BTC-USD comes first because it is quoted in USD like the Chainlink BTC/USD stream the
 * markets settle on, and because Binance.com refuses US IPs. Each sample remembers its source so
 * the strategy never mixes a K from one venue with a spot from another.
 *
 * <p>{@link CcxtPriceFeed} adds a multi-exchange median: {@link #crossCheck} compares a print with it,
 * and the {@code ccxt} source uses that median when the direct feeds are down.
 */
@Service
@Slf4j
public class BtcPriceFeed {

    public record Sample(Instant at, double price, String source) {}

    private static final int MAX_SAMPLES = 4_000; // ~66 min at 1/s

    private final WebClient webClient;
    private final List<String> sources;
    private final Deque<Sample> samples = new ArrayDeque<>();
    private final AtomicBoolean polling = new AtomicBoolean(false);
    private final CcxtPriceFeed ccxt; // null in tests that don't need it
    private volatile String lastError = null;
    @Value("${btc-feed.enabled:true}") boolean enabled = true;

    public BtcPriceFeed(WebClient.Builder builder, String sources) {
        this(builder, sources, null);
    }

    @Autowired
    public BtcPriceFeed(WebClient.Builder builder,
                        @Value("${btc-feed.sources:coinbase,binance,ccxt}") String sources,
                        CcxtPriceFeed ccxt) {
        this.webClient = builder.build();
        this.sources = Arrays.stream(sources.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        this.ccxt = ccxt;
    }

    @Scheduled(fixedRate = 1000)
    public void poll() {
        if (!enabled || sources.isEmpty() || !polling.compareAndSet(false, true)) return;
        fetchFrom(0)
            .timeout(Duration.ofSeconds(3))
            .doFinally(s -> polling.set(false))
            .subscribe(this::add, e -> {
                log.debug("[BTC feed] poll failed: {}", e.getMessage());
            });
    }

    private Mono<Sample> fetchFrom(int i) {
        if (i >= sources.size()) return Mono.error(new IllegalStateException("all BTC sources failed (last: " + lastError + ")"));
        String src = sources.get(i);
        return fetch(src)
            .timeout(Duration.ofMillis(1500))
            .map(px -> new Sample(Instant.now(), px, src))
            .onErrorResume(e -> { lastError = src + ": " + e.getMessage(); return fetchFrom(i + 1); })
            .switchIfEmpty(Mono.defer(() -> fetchFrom(i + 1)));
    }

    @SuppressWarnings("unchecked")
    private Mono<Double> fetch(String source) {
        if ("ccxt".equals(source)) {
            if (ccxt == null) return Mono.empty();
            return Mono.justOrEmpty(ccxt.consensus(Instant.now()).map(CcxtPriceFeed.Consensus::median));
        }
        String url = switch (source) {
            case "coinbase" -> "https://api.exchange.coinbase.com/products/BTC-USD/ticker";
            case "binance"  -> "https://api.binance.com/api/v3/ticker/price?symbol=BTCUSDT";
            case "binanceus" -> "https://api.binance.us/api/v3/ticker/price?symbol=BTCUSDT";
            default -> null;
        };
        if (url == null) return Mono.empty();
        return webClient.get().uri(url).retrieve().bodyToMono(Map.class)
            .flatMap(m -> {
                Object p = ((Map<String, Object>) m).get("price");
                if (p == null) return Mono.empty();
                double px = Double.parseDouble(p.toString());
                return px > 0 ? Mono.just(px) : Mono.empty();
            });
    }

    // ─── Buffer ──────────────────────────────────────────────────────────────

    public void add(Sample s) {
        if (s == null || s.price() <= 0) return;
        synchronized (samples) {
            samples.addLast(s);
            while (samples.size() > MAX_SAMPLES) samples.removeFirst();
        }
    }

    public Optional<Sample> latest() {
        synchronized (samples) { return Optional.ofNullable(samples.peekLast()); }
    }

    /** Latest sample if it is no older than {@code maxAgeSeconds}. */
    public Optional<Sample> fresh(Instant now, long maxAgeSeconds) {
        return latest().filter(s -> !s.at().isBefore(now.minusSeconds(maxAgeSeconds)));
    }

    public String getLastError() { return lastError; }

    /** Compares a print with the ccxt multi-exchange median; SKIPPED when ccxt isn't wired in. */
    public CcxtPriceFeed.Check crossCheck(Sample s, Instant at) {
        if (ccxt == null || s == null) return new CcxtPriceFeed.Check(CcxtPriceFeed.CheckStatus.SKIPPED, Double.NaN, Double.NaN, 0);
        return ccxt.check(s.price(), s.source(), at);
    }

    public Map<String, Object> ccxtStatus(Instant now) {
        return ccxt == null ? Map.of("enabled", false) : ccxt.status(now);
    }

    /** Samples from {@code source} in [from, to], oldest first. */
    public List<Sample> window(Instant from, Instant to, String source) {
        List<Sample> out = new ArrayList<>();
        synchronized (samples) {
            for (Sample s : samples) {
                if (s.at().isBefore(from) || s.at().isAfter(to)) continue;
                if (source == null || source.equals(s.source())) out.add(s);
            }
        }
        return out;
    }

    /** Sample closest to {@code t} within ±{@code toleranceSeconds}, if any. */
    public Optional<Sample> priceAt(Instant t, long toleranceSeconds) {
        Sample best = null;
        long bestGap = Long.MAX_VALUE;
        synchronized (samples) {
            for (Sample s : samples) {
                long gap = Math.abs(Duration.between(t, s.at()).toMillis());
                if (gap <= toleranceSeconds * 1000 && gap < bestGap) { best = s; bestGap = gap; }
            }
        }
        return Optional.ofNullable(best);
    }

    // ─── Pure maths (static for tests) ───────────────────────────────────────

    /**
     * Annualised realised volatility from consecutive prints: σ² = Σ ln(pᵢ/pᵢ₋₁)² / Σ Δtᵢ,
     * with Δt in years. Returns NaN with fewer than {@code minSamples} prints.
     */
    public static double realizedVol(List<Sample> prints, int minSamples) {
        if (prints == null || prints.size() < Math.max(2, minSamples)) return Double.NaN;
        double sumSq = 0, years = 0;
        for (int i = 1; i < prints.size(); i++) {
            Sample a = prints.get(i - 1), b = prints.get(i);
            double dt = Duration.between(a.at(), b.at()).toMillis() / 1000.0 / FairPriceModel.SECONDS_PER_YEAR;
            if (dt <= 0) continue;
            double r = Math.log(b.price() / a.price());
            sumSq += r * r;
            years += dt;
        }
        return years > 0 ? Math.sqrt(sumSq / years) : Double.NaN;
    }

    /** Time-weighted average of a step series over [from, to]; NaN when there are no prints. */
    public static double timeWeightedAverage(List<Sample> prints, Instant from, Instant to) {
        if (prints == null || prints.isEmpty() || !to.isAfter(from)) {
            return prints == null || prints.isEmpty() ? Double.NaN : prints.get(prints.size() - 1).price();
        }
        double area = 0, total = 0;
        for (int i = 0; i < prints.size(); i++) {
            Instant start = prints.get(i).at().isBefore(from) ? from : prints.get(i).at();
            Instant end = i + 1 < prints.size() ? prints.get(i + 1).at() : to;
            if (end.isAfter(to)) end = to;
            double secs = Duration.between(start, end).toMillis() / 1000.0;
            if (secs <= 0) continue;
            area += prints.get(i).price() * secs;
            total += secs;
        }
        return total > 0 ? area / total : prints.get(prints.size() - 1).price();
    }
}
