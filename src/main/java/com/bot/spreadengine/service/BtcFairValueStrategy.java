package com.bot.spreadengine.service;

import com.bot.spreadengine.model.SpreadEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Fair-price quoting on Polymarket's "Bitcoin Up or Down" 5-minute and 15-minute markets.
 *
 * <p>Every second, for each open window:
 * <ol>
 *   <li>Fair P(Up) = N(d2) from {@link FairPriceModel}, with K = BTC at the window open and
 *       S, σ from {@link BtcPriceFeed} (zero drift, TWAP-adjusted).</li>
 *   <li><b>Take</b> the Up (or Down) offer only when fair − (ask + taker fee r·p(1−p)) beats
 *       {@code btc-fv.take-buffer}.</li>
 *   <li>Otherwise rest a post-only <b>maker</b> bid/ask (maker fee 0) at fair ∓ half-spread.
 *       A resting quote counts as filled only once the book trades through it
 *       ({@link BtcQuoteMath#bidFilled}).</li>
 *   <li>Positions are held to resolution (exempt from stop-loss) and settled at $1/$0 from
 *       Gamma's resolved outcome. Each fill is logged to {@link EdgeTracker} as
 *       {@value #MAKER_TAG} or {@value #TAKER_TAG}, so the live gate applies to each.</li>
 * </ol>
 *
 * <p><b>Paper only.</b> This class never calls {@link PolymarketService#placeOrder}; every fill is
 * simulated, whatever {@code polymarket.dry-run} says.
 */
@Service
@Slf4j
public class BtcFairValueStrategy {

    /** Strategy tag on positions (held to resolution, settled here, not by the risk loop). */
    public static final String POSITION_TAG = "BTC_FAIR_VALUE";
    public static final String MAKER_TAG = "BTC_FV_MAKER";
    public static final String TAKER_TAG = "BTC_FV_TAKER";

    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC);
    private static final int RECENT_KEPT = 30;

    public record Fill(boolean up, int qty, double price, double fee, boolean maker, Instant at) {
        /** All-in cost per share, taker fee included. */
        public double paidPerShare() { return price + (qty > 0 ? fee / qty : 0); }
    }

    /** Mutable state for one window; guarded by its own monitor. */
    static final class Window {
        final BtcUpDownMarket market;
        double strike = Double.NaN;
        String strikeSource;
        boolean strikeMissed;
        BtcQuoteMath.Quote resting = BtcQuoteMath.Quote.NONE;
        int bidQty, askQty;
        final List<Fill> fills = new ArrayList<>();
        /** Running total of {@link #cost()}, readable without this window's lock (cross-window cap). */
        volatile double openCost;
        /** At most one taker fill per side per window: no averaging down into a losing side. */
        boolean tookUp, tookDown;
        double lastUpMark = Double.NaN;
        double lastFair = Double.NaN;
        double lastSigma = Double.NaN;
        OrderBookTop lastBook = OrderBookTop.EMPTY;
        volatile boolean busy;
        volatile boolean settling;
        volatile boolean settled;
        Instant nextSettleCheck = Instant.EPOCH;

        Window(BtcUpDownMarket market) { this.market = market; }

        double cost() { return fills.stream().mapToDouble(f -> f.qty() * f.paidPerShare()).sum(); }
    }

    private final BtcPriceFeed feed;
    private final PolymarketService polymarket;
    private final PositionService positions;
    private final EdgeTracker edgeTracker;
    private final PerformanceTracker performance;
    private final FeeModel feeModel;
    private final SimpMessagingTemplate messaging;

    @Value("${btc-fv.enabled:true}") boolean enabled;
    @Value("${btc-fv.periods:5,15}") String periods;
    @Value("${btc-fv.twap-window-seconds:60}") double twapWindowSeconds;
    @Value("${btc-fv.half-spread:0.02}") double halfSpread;
    @Value("${btc-fv.take-buffer:0.01}") double takeBuffer;
    @Value("${btc-fv.kelly-fraction:0.25}") double kellyFraction;
    @Value("${btc-fv.max-order-usd:5.0}") double maxOrderUsd;
    @Value("${btc-fv.max-window-exposure-pct:0.25}") double maxWindowExposurePct;
    @Value("${btc-fv.stop-quoting-seconds:15}") long stopQuotingSeconds;
    @Value("${btc-fv.vol-lookback-minutes:30}") long volLookbackMinutes;
    @Value("${btc-fv.vol-min-samples:120}") int volMinSamples;
    @Value("${btc-fv.vol-floor:0.15}") double volFloor;
    @Value("${btc-fv.vol-cap:3.0}") double volCap;
    @Value("${btc-fv.feed-max-age-seconds:3}") long feedMaxAgeSeconds;
    @Value("${btc-fv.paper-round-up-to-min:true}") boolean paperRoundUpToMin;
    @Value("${btc-fv.no-take-open-seconds:45}") long noTakeOpenSeconds;
    @Value("${btc-fv.min-buy-price:0.10}") double minBuyPrice;
    @Value("${btc-fv.max-total-exposure-pct:0.40}") double maxTotalExposurePct;
    /**
     * Stand aside when our fair and the market mid differ by more than this. The market sees the
     * Chainlink strike and feed we only approximate, so a huge gap means our model is wrong, not
     * that the market is. 0 = off.
     */
    @Value("${btc-fv.max-market-gap:0.15}") double maxMarketGap;
    /** Most a single order may risk, as a share of equity. A binary share can go to $0, so risk = cost. 0 = off. */
    @Value("${risk.max-risk-per-trade-pct:0.02}") double maxRiskPerTradePct;

    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final Map<String, Instant> lookupRetryAt = new ConcurrentHashMap<>();
    private final Set<String> lookupsInFlight = ConcurrentHashMap.newKeySet();
    private final List<Map<String, Object>> recent = new CopyOnWriteArrayList<>();
    private final java.util.concurrent.atomic.AtomicLong divergedTicks = new java.util.concurrent.atomic.AtomicLong();
    private volatile CcxtPriceFeed.Check lastCheck = null;
    private volatile Instant lastDivergenceLog = Instant.EPOCH;

    public BtcFairValueStrategy(BtcPriceFeed feed, PolymarketService polymarket, PositionService positions,
                                EdgeTracker edgeTracker, PerformanceTracker performance, FeeModel feeModel,
                                SimpMessagingTemplate messaging) {
        this.feed = feed;
        this.polymarket = polymarket;
        this.positions = positions;
        this.edgeTracker = edgeTracker;
        this.performance = performance;
        this.feeModel = feeModel;
        this.messaging = messaging;
    }

    static double cryptoFeeRate() { return FeeModel.rateForCategory("crypto"); }

    // ─── Main loop ───────────────────────────────────────────────────────────

    @Scheduled(fixedDelay = 1000, initialDelay = 5000)
    public void tick() {
        if (!enabled) return;
        Instant now = Instant.now();
        discover(now);
        for (Window w : windows.values()) {
            BtcUpDownMarket m = w.market;
            if (now.isBefore(m.start())) continue;
            captureStrike(w, now);
            if (now.isBefore(m.end())) requote(w, now);
            else settleIfDue(w, now);
        }
        windows.values().removeIf(w -> w.settled);
    }

    /** Looks up the current and next window for each period by computed slug. */
    void discover(Instant now) {
        for (int period : periodList()) {
            long cur = BtcUpDownMarket.windowStart(now, period);
            for (long start : new long[]{cur, cur + period * 60L}) {
                String slug = BtcUpDownMarket.slugFor(period, start);
                if (windows.containsKey(slug) || lookupsInFlight.contains(slug)) continue;
                if (lookupRetryAt.getOrDefault(slug, Instant.EPOCH).isAfter(now)) continue;
                lookupsInFlight.add(slug);
                polymarket.fetchMarketBySlug(slug)
                    .doFinally(s -> lookupsInFlight.remove(slug))
                    .subscribe(gm -> {
                        BtcUpDownMarket m = BtcUpDownMarket.fromGamma(gm, period, start);
                        if (m == null) return;
                        feeModel.registerToken(m.upTokenId(), cryptoFeeRate());
                        feeModel.registerToken(m.downTokenId(), cryptoFeeRate());
                        windows.putIfAbsent(slug, new Window(m));
                        log.info("₿ [BTC-FV] Tracking {} (ends {})", slug, m.end());
                    }, e -> log.debug("[BTC-FV] lookup {} failed: {}", slug, e.getMessage()),
                    () -> { if (!windows.containsKey(slug)) lookupRetryAt.put(slug, Instant.now().plusSeconds(10)); });
            }
        }
        lookupRetryAt.entrySet().removeIf(e -> e.getValue().isBefore(now.minusSeconds(3600)));
    }

    /** K = first feed print within 2s of the window open. Windows opened before we saw them are skipped. */
    void captureStrike(Window w, Instant now) {
        synchronized (w) {
            if (!Double.isNaN(w.strike) || w.strikeMissed) return;
            Optional<BtcPriceFeed.Sample> s = feed.priceAt(w.market.start(), 2);
            CcxtPriceFeed.Check c = s.map(x -> feed.crossCheck(x, x.at())).orElse(null);
            if (c != null && c.blocks()) {
                // Don't anchor a whole window on a print the other venues disagree with.
                w.strikeMissed = true;
                log.warn("₿ [BTC-FV] {} — open print {} ({}) is {} bps off the ccxt median {}, skipping this window",
                    w.market.slug(), String.format("%.2f", s.get().price()), s.get().source(),
                    String.format("%.1f", c.bps()), String.format("%.2f", c.reference()));
            } else if (s.isPresent()) {
                w.strike = s.get().price();
                w.strikeSource = s.get().source();
                log.info("₿ [BTC-FV] {} K={} ({})", w.market.slug(), String.format("%.2f", w.strike), w.strikeSource);
            } else if (now.isAfter(w.market.start().plusSeconds(3))) {
                w.strikeMissed = true;
                log.info("₿ [BTC-FV] {} — no BTC print at the open, skipping this window", w.market.slug());
            }
        }
    }

    private void requote(Window w, Instant now) {
        if (w.busy || Double.isNaN(w.strike)) return;
        Optional<BtcPriceFeed.Sample> spot = feed.fresh(now, feedMaxAgeSeconds)
            .filter(s -> s.source().equals(w.strikeSource));
        if (spot.isEmpty()) { synchronized (w) { w.resting = BtcQuoteMath.Quote.NONE; } return; }
        CcxtPriceFeed.Check check = feed.crossCheck(spot.get(), now);
        lastCheck = check;
        if (check.blocks()) {
            // Primary feed disagrees with the other venues (stale, glitch or depeg): pull quotes, don't take.
            synchronized (w) { w.resting = BtcQuoteMath.Quote.NONE; }
            divergedTicks.incrementAndGet();
            if (lastDivergenceLog.isBefore(now.minusSeconds(60))) {
                lastDivergenceLog = now;
                log.warn("₿ [BTC-FV] {} spot {} is {} bps off the ccxt median {} ({} venues), pausing quotes",
                    spot.get().source(), String.format("%.2f", spot.get().price()),
                    Double.isNaN(check.bps()) ? "n/a" : String.format("%.1f", check.bps()),
                    Double.isNaN(check.reference()) ? "n/a" : String.format("%.2f", check.reference()), check.venues());
            }
            return;
        }

        double sigma = BtcPriceFeed.realizedVol(
            feed.window(now.minusSeconds(volLookbackMinutes * 60), now, w.strikeSource), volMinSamples);
        if (Double.isNaN(sigma)) return;
        sigma = Math.max(volFloor, Math.min(volCap, sigma));

        long secondsLeft = w.market.secondsLeft(now);
        double observedAvg = Double.NaN;
        if (secondsLeft < twapWindowSeconds) {
            Instant twapStart = w.market.end().minusMillis((long) (twapWindowSeconds * 1000));
            observedAvg = BtcPriceFeed.timeWeightedAverage(
                feed.window(twapStart.minusSeconds(5), now, w.strikeSource), twapStart, now);
        }
        double fair = FairPriceModel.probUpTwap(spot.get().price(), w.strike, sigma, secondsLeft,
            twapWindowSeconds, observedAvg);
        final double sig = sigma;

        w.busy = true;
        polymarket.getOrderBook(w.market.upTokenId())
            .map(OrderBookTop::fromBook)
            .defaultIfEmpty(OrderBookTop.EMPTY)
            .doFinally(s -> w.busy = false)
            .subscribe(book -> onBook(w, book, fair, sig, Instant.now()),
                e -> log.debug("[BTC-FV] book {} failed: {}", w.market.slug(), e.getMessage()));
    }

    // ─── Quoting, taking and paper fills ─────────────────────────────────────

    void onBook(Window w, OrderBookTop book, double fair, double sigma, Instant now) {
        synchronized (w) {
            w.lastFair = fair;
            w.lastSigma = sigma;
            w.lastBook = book;
            if (!book.hasBid() && !book.hasAsk()) { w.resting = BtcQuoteMath.Quote.NONE; return; }
            BtcUpDownMarket m = w.market;

            if (book.hasBid() && book.hasAsk()) {
                double mid = (book.bestBid() + book.bestAsk()) / 2.0;
                positions.updateMarkPrice(m.upTokenId(), mid);
                positions.updateMarkPrice(m.downTokenId(), 1.0 - mid);
                if (!now.isAfter(m.end().minusSeconds(EdgeTracker.CLOSE_LAG_SECONDS))) w.lastUpMark = mid;
            }

            // 1. Did the book trade through the quote we left resting last cycle?
            BtcQuoteMath.Quote q = w.resting;
            if (BtcQuoteMath.bidFilled(q.bid(), book)) {
                int qty = Math.min(w.bidQty, (int) Math.floor(book.askSize()));
                if (qty > 0) recordFill(w, new Fill(true, qty, q.bid(), 0.0, true, now));
            }
            if (BtcQuoteMath.askFilled(q.ask(), book)) {
                int qty = Math.min(w.askQty, (int) Math.floor(book.bidSize()));
                if (qty > 0) recordFill(w, new Fill(false, qty, q.downBid(), 0.0, true, now));
            }
            w.resting = BtcQuoteMath.Quote.NONE;

            if (m.secondsLeft(now) < stopQuotingSeconds || positions.isKillSwitchActive()) return;
            if (disagreesWithMarket(fair, book)) return;

            double rate = cryptoFeeRate();
            double bankroll = positions.getBankroll();
            double room = Math.max(0, Math.min(bankroll * maxWindowExposurePct - w.cost(), totalRoom(w)));
            double maxUsd = Math.min(maxOrderUsd, Math.min(room, bankroll));
            // Per-trade risk cap. This also decides the 5-share minimum: when 5 shares would cost
            // more than the cap the order is skipped, not rounded up (see BtcQuoteMath.sizeShares).
            if (maxRiskPerTradePct > 0) maxUsd = Math.min(maxUsd, positions.getEquity() * maxRiskPerTradePct);

            // 2. Take when the offer is cheap enough to beat the taker fee plus buffer. Not in the
            //    first seconds of a window: at the open our fair is a flat 0.50 off one feed print,
            //    while the market already knows the Chainlink strike and the first moves.
            boolean took = false;
            boolean takesOpen = !now.isBefore(m.start().plusSeconds(noTakeOpenSeconds));
            if (takesOpen && !w.tookUp && book.bestAsk() >= minBuyPrice
                    && BtcQuoteMath.shouldTake(fair, book.bestAsk(), rate, takeBuffer)) {
                took |= take(w, true, fair, book.bestAsk(), book.askSize(), rate, bankroll, maxUsd, now);
            }
            double downAsk = book.hasBid() ? BtcQuoteMath.round(1.0 - book.bestBid()) : 0;
            if (takesOpen && !w.tookDown && downAsk >= minBuyPrice
                    && BtcQuoteMath.shouldTake(1.0 - fair, downAsk, rate, takeBuffer)) {
                double left = Math.max(0, Math.min(maxUsd,
                    Math.min(bankroll * maxWindowExposurePct - w.cost(), totalRoom(w))));
                took |= take(w, false, 1.0 - fair, downAsk, book.bidSize(), rate, bankroll, left, now);
            }
            if (took) return; // book has moved under us; quote again next cycle

            // 3. Rest post-only maker quotes around fair.
            BtcQuoteMath.Quote nq = BtcQuoteMath.makerQuote(fair, halfSpread, m.tick(), book);
            // No buying penny lottery tickets, as maker either.
            int bidQty = nq.hasBid() && nq.bid() >= minBuyPrice ? BtcQuoteMath.sizeShares(fair, nq.bid(), kellyFraction, bankroll, maxUsd,
                m.minShares(), paperRoundUpToMin) : 0;
            int askQty = nq.hasAsk() && nq.downBid() >= minBuyPrice ? BtcQuoteMath.sizeShares(1.0 - fair, nq.downBid(), kellyFraction, bankroll,
                maxUsd, m.minShares(), paperRoundUpToMin) : 0;
            w.resting = new BtcQuoteMath.Quote(bidQty > 0 ? nq.bid() : 0, askQty > 0 ? nq.ask() : 0);
            w.bidQty = bidQty;
            w.askQty = askQty;
        }
    }

    /**
     * True when fair is further than {@link #maxMarketGap} from the Up mid. Dec 16: after the 2% cap,
     * the only orders that fit were 4-6c asks against fairs of 0.48-0.997; all 7 settled windows lost.
     */
    boolean disagreesWithMarket(double fair, OrderBookTop book) {
        if (maxMarketGap <= 0 || !book.hasBid() || !book.hasAsk()) return false;
        double mid = (book.bestBid() + book.bestAsk()) / 2.0;
        return Math.abs(fair - mid) > maxMarketGap;
    }

    private boolean take(Window w, boolean up, double pWin, double ask, double askSize, double rate,
                         double bankroll, double maxUsd, Instant now) {
        double cost = FeeModel.effectiveBuyPrice(ask, rate);
        int qty = Math.min(BtcQuoteMath.sizeShares(pWin, cost, kellyFraction, bankroll, maxUsd,
            w.market.minShares(), paperRoundUpToMin), (int) Math.floor(askSize));
        if (qty <= 0) return false;
        recordFill(w, new Fill(up, qty, ask, FeeModel.takerFee(qty, ask, rate), false, now));
        if (up) w.tookUp = true; else w.tookDown = true;
        return true;
    }

    /**
     * USD left under the cap on all open BTC windows together. 5m and 15m windows overlap, so the
     * per-window cap alone let several windows' losses land at once. Based on equity, not cash,
     * because cash already drops by the cost of every open position.
     */
    Map<String, Window> windowsForTest() { return windows; }

    double totalRoom(Window w) {
        double open = w.openCost;
        for (Window o : windows.values()) if (o != w && !o.settled) open += o.openCost;
        return positions.getEquity() * maxTotalExposurePct - open;
    }

    private void recordFill(Window w, Fill f) {
        BtcUpDownMarket m = w.market;
        w.fills.add(f);
        w.openCost += f.qty() * f.paidPerShare();
        String token = f.up() ? m.upTokenId() : m.downTokenId();
        positions.addTrade(token, ticker(m, f.up()), "BUY", f.qty(), f.paidPerShare(), POSITION_TAG);
        String msg = String.format("BTC %dm %s %s x%d @ %.2f%s (fair %.3f)", m.periodMinutes(),
            f.maker() ? "MAKER" : "TAKE", f.up() ? "UP" : "DOWN", f.qty(), f.price(),
            f.fee() > 0 ? String.format(" +fee %.4f", f.fee()) : "", f.up() ? w.lastFair : 1 - w.lastFair);
        log.info("₿ [BTC-FV] {} — {}", m.slug(), msg);
        messaging.convertAndSend("/topic/events", new SpreadEvent("TRADE", "[PAPER] " + msg, (int) Math.round(f.price() * 100)));
    }

    static String ticker(BtcUpDownMarket m, boolean up) {
        return String.format("BTC %dm %s %s-%s", m.periodMinutes(), up ? "Up" : "Down",
            HHMM.format(m.start()), HHMM.format(m.end()));
    }

    // ─── Settlement ──────────────────────────────────────────────────────────

    void settleIfDue(Window w, Instant now) {
        synchronized (w) {
            w.resting = BtcQuoteMath.Quote.NONE;
            if (w.fills.isEmpty()) { w.settled = true; return; }
            if (w.settling || now.isBefore(w.nextSettleCheck)) return;
            w.nextSettleCheck = now.plusSeconds(15);
            w.settling = true;
        }
        // closed=true: Gamma returns [] for a closed market without it, so nothing ever settled.
        polymarket.fetchMarketBySlug(w.market.slug(), true)
            .doFinally(s -> w.settling = false)
            .subscribe(gm -> {
                Boolean upWon = BtcUpDownMarket.resolvedUp(gm);
                if (upWon != null) settle(w, upWon);
            }, e -> log.debug("[BTC-FV] resolution check {} failed: {}", w.market.slug(), e.getMessage()));
    }

    void settle(Window w, boolean upWon) {
        synchronized (w) {
            if (w.settled) return;
            BtcUpDownMarket m = w.market;
            double pnl = 0;
            int upQty = 0, downQty = 0;
            for (Fill f : w.fills) {
                boolean won = f.up() == upWon;
                double received = won ? 1.0 : 0.0;
                double closing = Double.isNaN(w.lastUpMark) ? Double.NaN : (f.up() ? w.lastUpMark : 1.0 - w.lastUpMark);
                edgeTracker.recordClose(f.maker() ? MAKER_TAG : TAKER_TAG, f.up() ? m.upTokenId() : m.downTokenId(),
                    f.qty(), f.paidPerShare(), received, closing);
                pnl += f.qty() * (received - f.paidPerShare());
                if (f.up()) upQty += f.qty(); else downQty += f.qty();
            }
            // Redeem at $1 / $0 (no fee on redemption).
            if (upQty > 0) positions.addTrade(m.upTokenId(), ticker(m, true), "SELL", upQty, upWon ? 1.0 : 0.0, POSITION_TAG);
            if (downQty > 0) positions.addTrade(m.downTokenId(), ticker(m, false), "SELL", downQty, upWon ? 0.0 : 1.0, POSITION_TAG);
            performance.record(m.slug(), pnl, POSITION_TAG, false);
            w.settled = true;

            Map<String, Object> s = new LinkedHashMap<>();
            s.put("slug", m.slug());
            s.put("result", upWon ? "UP" : "DOWN");
            s.put("strike", w.strike);
            s.put("fills", w.fills.size());
            s.put("pnl", String.format("%.4f", pnl));
            recent.add(0, s);
            while (recent.size() > RECENT_KEPT) recent.remove(recent.size() - 1);
            log.info("₿ [BTC-FV] SETTLED {} → {} | {} fills, pnl {}", m.slug(), upWon ? "UP" : "DOWN",
                w.fills.size(), String.format("%+.4f", pnl));
            messaging.convertAndSend("/topic/events", new SpreadEvent("TRADE",
                String.format("[PAPER] BTC %dm settled %s: %+.3f", m.periodMinutes(), upWon ? "UP" : "DOWN", pnl), 0));
        }
    }

    // ─── Status ──────────────────────────────────────────────────────────────

    List<Integer> periodList() {
        List<Integer> out = new ArrayList<>();
        for (String p : periods.split(",")) {
            try { int v = Integer.parseInt(p.trim()); if (v > 0) out.add(v); } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    Map<String, Window> windows() { return windows; }

    public Map<String, Object> status() {
        Instant now = Instant.now();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("paperOnly", true);
        feed.latest().ifPresentOrElse(s -> {
            out.put("btcSpot", s.price());
            out.put("btcSource", s.source());
            out.put("btcAgeSeconds", java.time.Duration.between(s.at(), now).toSeconds());
        }, () -> out.put("btcSpot", null));
        out.put("btcFeedError", feed.getLastError());
        Map<String, Object> cc = new LinkedHashMap<>(feed.ccxtStatus(now));
        CcxtPriceFeed.Check lc = lastCheck;
        if (lc != null) {
            cc.put("lastCheck", lc.status().name());
            cc.put("lastDivergenceBps", Double.isNaN(lc.bps()) ? null : Math.round(lc.bps() * 10) / 10.0);
        }
        cc.put("pausedTicks", divergedTicks.get());
        out.put("ccxt", cc);
        out.put("feeRate", cryptoFeeRate());
        List<Map<String, Object>> ws = new ArrayList<>();
        windows.values().stream().sorted(Comparator.comparing(w -> w.market.end())).forEach(w -> {
            synchronized (w) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("slug", w.market.slug());
                m.put("secondsLeft", w.market.secondsLeft(now));
                m.put("strike", Double.isNaN(w.strike) ? null : w.strike);
                m.put("skipped", w.strikeMissed);
                m.put("fairUp", Double.isNaN(w.lastFair) ? null : String.format("%.4f", w.lastFair));
                m.put("sigma", Double.isNaN(w.lastSigma) ? null : String.format("%.3f", w.lastSigma));
                m.put("bookUp", String.format("%.2f / %.2f", w.lastBook.bestBid(), w.lastBook.bestAsk()));
                m.put("quoteUp", w.resting.hasBid() || w.resting.hasAsk()
                    ? String.format("%.2f x%d / %.2f x%d", w.resting.bid(), w.bidQty, w.resting.ask(), w.askQty) : "none");
                m.put("fills", w.fills.size());
                m.put("cost", String.format("%.4f", w.cost()));
                ws.add(m);
            }
        });
        out.put("windows", ws);
        out.put("recentSettled", List.copyOf(recent));
        Map<String, Object> gate = new LinkedHashMap<>();
        gate.put(MAKER_TAG, edgeTracker.liveGateStatus(MAKER_TAG));
        gate.put(TAKER_TAG, edgeTracker.liveGateStatus(TAKER_TAG));
        out.put("edgeGate", gate);
        return out;
    }
}
