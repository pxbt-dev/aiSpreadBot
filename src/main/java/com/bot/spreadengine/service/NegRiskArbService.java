package com.bot.spreadengine.service;

import com.bot.spreadengine.model.SpreadEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Structural arbitrage on Polymarket multi-outcome ("Neg Risk") events. <b>Paper only:</b> this
 * class never places a real order, whatever {@code polymarket.dry-run} says.
 *
 * <p>Every scan:
 * <ol>
 *   <li>Fetches Gamma prices for every complete Neg Risk event (see {@link NegRiskEvent} for what is
 *       skipped and why). Every {@link #FULL_SCAN_EVERY} the list of those events is rebuilt by paging
 *       through all open events; in between only the listed ones are fetched.</li>
 *   <li>Pre-filters on Gamma's cached top of book: Σ YES asks near or under $1 (YES basket), or
 *       Σ YES bids near or over $1, which means Σ NO asks near or under N − 1 (NO basket).</li>
 *   <li>For those candidates, reads the live CLOB book of every leg and checks the basket with
 *       taker fees on every leg ({@link NegRiskArbCalculator}).</li>
 *   <li>Writes every lock to {@link NegRiskDealLog}, bought or not.</li>
 *   <li>On a lock that pays out within {@code max-payout-days}, paper-buys equal shares of every leg at ask + fee and holds to resolution.
 *       Legs are exempt from stop-loss/take-profit (strategy is in
 *       {@link GabagoolService#PAIR_STRATEGIES}).</li>
 * </ol>
 * Settlement reads each leg's market from Gamma once it closes and pays $1 per winning share.
 *
 * <p>Real-money caveat this paper version ignores: the legs are separate orders, so a live
 * version would carry leg risk (some legs fill, the rest move away).
 */
@Service
@Slf4j
public class NegRiskArbService {

    public static final String STRATEGY = "NEG_RISK_ARB";
    /** Gamma prices are cached; look at the live books when Gamma is within this of a lock. */
    static final double GAMMA_TOLERANCE = 0.01;
    /** {@link NegRiskDealLog.Sighting#decision()} of a sighting that was paper-bought. */
    static final String BOUGHT = "bought";
    private static final Duration FULL_SCAN_EVERY = Duration.ofMinutes(30);
    /** Events this far past their end date are still scanned (games run past it); older ones have no known payout date. */
    private static final Duration OVERDUE = Duration.ofDays(2);
    private static final int PAGE_SIZE = 20;
    private static final int BOOK_CONCURRENCY = 4;
    private static final int NEAR_MISS_ROWS = 10;

    private final PolymarketService polymarketService;
    private final PositionService positionService;
    private final RiskManagementService riskManagementService;
    private final SimpMessagingTemplate messagingTemplate;
    private final PerformanceTracker performanceTracker;
    private final FeeModel feeModel;
    private final EdgeTracker edgeTracker;
    private final NegRiskDealLog dealLog;

    private final boolean enabled;
    private final int maxPages;
    private final int maxCandidates;
    private final double minProfitPerUnit;
    private final double maxBasketUsd;
    private final double maxBankrollPct;
    private final double maxPayoutDays;

    public NegRiskArbService(PolymarketService polymarketService, PositionService positionService,
                             RiskManagementService riskManagementService, SimpMessagingTemplate messagingTemplate,
                             PerformanceTracker performanceTracker, FeeModel feeModel, EdgeTracker edgeTracker,
                             NegRiskDealLog dealLog,
                             @Value("${neg-risk-arb.enabled:true}") boolean enabled,
                             @Value("${neg-risk-arb.max-pages:1500}") int maxPages,
                             @Value("${neg-risk-arb.max-candidates:60}") int maxCandidates,
                             @Value("${neg-risk-arb.min-profit-per-unit:0.01}") double minProfitPerUnit,
                             @Value("${neg-risk-arb.max-basket-usd:5.0}") double maxBasketUsd,
                             @Value("${neg-risk-arb.max-bankroll-pct:0.30}") double maxBankrollPct,
                             @Value("${neg-risk-arb.max-payout-days:90}") double maxPayoutDays) {
        this.polymarketService = polymarketService;
        this.positionService = positionService;
        this.riskManagementService = riskManagementService;
        this.messagingTemplate = messagingTemplate;
        this.performanceTracker = performanceTracker;
        this.feeModel = feeModel;
        this.edgeTracker = edgeTracker;
        this.dealLog = dealLog;
        this.enabled = enabled;
        this.maxPages = maxPages;
        this.maxCandidates = maxCandidates;
        this.minProfitPerUnit = minProfitPerUnit;
        this.maxBasketUsd = maxBasketUsd;
        this.maxBankrollPct = maxBankrollPct;
        this.maxPayoutDays = maxPayoutDays;
    }

    // ─── State ──────────────────────────────────────────────────────────────────

    /** One paper-bought leg: the token held and the market whose result decides its payout. */
    public record HeldLeg(String marketId, String label, String tokenId, double effectiveCost) {}

    /** An open or settled basket. */
    public static final class Basket {
        final String basketId, eventId, title;
        final NegRiskArbCalculator.Side side;
        final List<HeldLeg> legs;
        final int shares;
        final double costPerUnit, payoutPerUnit, totalCost, lockedProfit;
        final Instant openedAt;
        volatile boolean settled;
        volatile double settledProfit;
        volatile String winner;

        Basket(String basketId, String eventId, String title, NegRiskArbCalculator.Side side, List<HeldLeg> legs,
               int shares, double costPerUnit, double payoutPerUnit, double totalCost, double lockedProfit) {
            this.basketId = basketId; this.eventId = eventId; this.title = title; this.side = side;
            this.legs = legs; this.shares = shares; this.costPerUnit = costPerUnit;
            this.payoutPerUnit = payoutPerUnit; this.totalCost = totalCost; this.lockedProfit = lockedProfit;
            this.openedAt = Instant.now();
        }
    }

    /** A basket checked against the live books in the last scan (a lock, or how far from one). */
    public record LiveCheck(String eventId, String title, String side, int legs, double costPerUnit,
                            double payoutPerUnit, double profitPerUnit, int shares, String note, String checkedAt) {}

    /** Gamma-level distance from a lock, for the near-miss table. Negative gap = lock before fees. */
    public record NearMiss(String eventId, String title, int legs, double yesAskSum, double yesGap,
                           double noAskSumApprox, double noGap) {}

    private final CopyOnWriteArrayList<Basket> baskets = new CopyOnWriteArrayList<>();
    private final Set<String> reservedEvents = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean scanning = new AtomicBoolean(false);
    private volatile Instant scanStartedAt;
    private static final Duration SCAN_TIMEOUT = Duration.ofMinutes(15);
    private final AtomicBoolean settling = new AtomicBoolean(false);

    /** Ids of the complete Neg Risk events found by the last full scan. */
    private volatile List<String> watchlist = List.of();
    private volatile Instant lastFullScan;
    private volatile Map<String, Object> fullScanSummary = Map.of("status", "not finished yet");
    private volatile Map<String, Object> lastScan = Map.of("status", "not run yet");
    private volatile List<NearMiss> nearMisses = List.of();
    private final Deque<LiveCheck> liveChecks = new java.util.concurrent.ConcurrentLinkedDeque<>();
    private volatile int locksSeen = 0;
    private volatile int locksNotBought = 0;

    // ─── Scan ───────────────────────────────────────────────────────────────────

    @Scheduled(initialDelay = 45_000, fixedDelayString = "${neg-risk-arb.scan-ms:120000}")
    public void scan() {
        if (!enabled) return;
        // The kill switch stops buying (see whyNot), not looking: the deal log has to stay complete.
        if (!scanning.compareAndSet(false, true)) {
            // A scan killed by a fatal error (an OutOfMemoryError skips doFinally) would leave the
            // flag set for good; treat one older than the timeout as dead.
            Instant at = scanStartedAt;
            if (at == null || Instant.now().isBefore(at.plus(SCAN_TIMEOUT).plusSeconds(60))) return;
            log.warn("[NegRisk] previous scan from {} never finished; starting a new one", at);
        }

        Instant started = Instant.now();
        scanStartedAt = started;
        // Parse each event into a compact NegRiskEvent as its page arrives, so only the current
        // page's JSON maps are on the heap. Collecting every raw event first ran the heap out of memory.
        int[] scanned = {0};
        Map<String, Integer> skipped = new TreeMap<>();
        int[] negRisk = {0};
        boolean full = lastFullScan == null || started.isAfter(lastFullScan.plus(FULL_SCAN_EVERY));
        AtomicBoolean failed = new AtomicBoolean(false);
        (full ? fetchAllOpenEvents(started, failed) : fetchWatchlist())
            .handle((Map<String, Object> e, reactor.core.publisher.SynchronousSink<NegRiskEvent> sink) -> {
                scanned[0]++;
                double fallback = FeeModel.classifyRate(null, String.valueOf(e.get("title")), false, false);
                NegRiskEvent ev = NegRiskEvent.parse(e, fallback);
                if ("not neg risk".equals(ev.skipReason())) return;
                negRisk[0]++;
                if (ev.eligible()) sink.next(ev);
                else skipped.merge(bucket(ev.skipReason()), 1, Integer::sum);
            })
            .collectList()
            .flatMapMany(eligible -> {
                List<NegRiskEvent> candidates = rankCandidates(eligible);
                nearMisses = nearMisses(eligible);

                Map<String, Object> s = new LinkedHashMap<>();
                s.put("at", started.toString());
                s.put("kind", full ? "all open events" : "known baskets");
                if (full) s.put("complete", !failed.get());
                s.put("eventsScanned", scanned[0]);
                s.put("negRiskEvents", negRisk[0]);
                s.put("eligible", eligible.size());
                s.put("skipped", skipped);
                s.put("candidatesCheckedOnClob", candidates.size());
                lastScan = s;
                if (full) {
                    fullScanSummary = s;
                    Set<String> ids = new LinkedHashSet<>(eligible.stream().map(NegRiskEvent::id).toList());
                    if (failed.get()) ids.addAll(watchlist); // unfinished: keep what we knew, go again next time
                    else lastFullScan = started;
                    watchlist = List.copyOf(ids);
                }
                log.info("🧺 [NegRisk] scanned {} open events: {} neg risk, {} complete baskets, {} near a lock",
                    scanned[0], negRisk[0], eligible.size(), candidates.size());

                return Flux.fromIterable(candidates);
            })
            .concatMap(this::checkLive)
            .timeout(SCAN_TIMEOUT)
            .doFinally(sig -> scanning.set(false))
            .subscribe(b -> { }, err -> log.warn("[NegRisk] scan error: {}", err.getMessage()));
    }

    private Flux<Map<String, Object>> fetchWatchlist() {
        return Flux.fromIterable(watchlist).buffer(PAGE_SIZE)
            .concatMap(polymarketService::fetchEventsByIds, 1)
            .concatMapIterable(events -> events, 1);
    }

    private Flux<Map<String, Object>> fetchAllOpenEvents(Instant now, AtomicBoolean failed) {
        Instant endsAfter = now.minus(OVERDUE);
        // concatMap-style paging: the next page is requested only after this one is consumed.
        return polymarketService.fetchOpenEventsPage(null, PAGE_SIZE, endsAfter)
            .expandDeep(page -> page.nextCursor() == null || page.nextCursor().isBlank() || page.events().isEmpty()
                ? Mono.empty()
                : polymarketService.fetchOpenEventsPage(page.nextCursor(), PAGE_SIZE, endsAfter), 1)
            .onErrorResume(e -> {
                log.warn("[NegRisk] full scan cut short: {}", e.getMessage());
                failed.set(true);
                return Flux.empty();
            })
            .take(maxPages)
            .concatMapIterable(PolymarketService.EventsPage::events, 1);
    }

    /** Events whose Gamma prices are within {@link #GAMMA_TOLERANCE} of a YES or NO lock, closest first. */
    List<NegRiskEvent> rankCandidates(List<NegRiskEvent> eligible) {
        return eligible.stream()
            .filter(e -> gap(e) <= GAMMA_TOLERANCE)
            .sorted(Comparator.comparingDouble(NegRiskArbService::gap))
            .limit(maxCandidates)
            .toList();
    }

    /** Smaller of the YES and NO basket gaps at Gamma prices, before fees (≤ 0 = lock). */
    static double gap(NegRiskEvent e) {
        double yes = e.gammaYesAskSum();
        double yesGap = Double.isNaN(yes) ? Double.MAX_VALUE : yes - 1.0;
        double noGap = 1.0 - e.gammaYesBidSum(); // (N − Σbid) − (N − 1)
        return Math.min(yesGap, noGap);
    }

    private List<NearMiss> nearMisses(List<NegRiskEvent> eligible) {
        return eligible.stream()
            .sorted(Comparator.comparingDouble(NegRiskArbService::gap))
            .limit(NEAR_MISS_ROWS)
            .map(e -> {
                int n = e.legs().size();
                double yes = e.gammaYesAskSum();
                double noSum = n - e.gammaYesBidSum();
                return new NearMiss(e.id(), e.title(), n, round(yes), round(yes - 1.0), round(noSum),
                    round(noSum - (n - 1.0)));
            })
            .toList();
    }

    /** Reads the live books for whichever basket side(s) Gamma says are close and acts on a lock. */
    private Flux<Basket> checkLive(NegRiskEvent ev) {
        List<NegRiskArbCalculator.Side> sides = new ArrayList<>();
        double yes = ev.gammaYesAskSum();
        if (!Double.isNaN(yes) && yes - 1.0 <= GAMMA_TOLERANCE) sides.add(NegRiskArbCalculator.Side.YES);
        if (1.0 - ev.gammaYesBidSum() <= GAMMA_TOLERANCE) sides.add(NegRiskArbCalculator.Side.NO);
        for (NegRiskEvent.Leg l : ev.legs()) {
            feeModel.registerToken(l.yesTokenId(), l.feeRate());
            feeModel.registerToken(l.noTokenId(), l.feeRate());
        }
        return Flux.fromIterable(sides).concatMap(side -> readBooks(ev, side)
            .flatMap(books -> evaluateAndMaybeEnter(ev, side, books)));
    }

    private Mono<List<OrderBookTop>> readBooks(NegRiskEvent ev, NegRiskArbCalculator.Side side) {
        return Flux.fromIterable(ev.legs())
            .flatMapSequential(l -> polymarketService
                .getOrderBook(side == NegRiskArbCalculator.Side.YES ? l.yesTokenId() : l.noTokenId())
                .map(OrderBookTop::fromBook)
                .defaultIfEmpty(OrderBookTop.EMPTY), BOOK_CONCURRENCY)
            .collectList();
    }

    private Mono<Basket> evaluateAndMaybeEnter(NegRiskEvent ev, NegRiskArbCalculator.Side side,
                                               List<OrderBookTop> books) {
        List<Double> rates = ev.legs().stream().map(NegRiskEvent.Leg::feeRate).toList();
        List<Double> mins = ev.legs().stream().map(NegRiskEvent.Leg::minSize).toList();
        double budget = budget();
        // Any profit at all counts as a deal here; whyNot() applies the minimum, so thin ones are logged too.
        Optional<NegRiskArbCalculator.Quote> quote =
            NegRiskArbCalculator.evaluate(side, books, rates, mins, budget, 1e-6);

        if (quote.isEmpty()) {
            double cost = NegRiskArbCalculator.costPerUnit(books, rates);
            double payout = side == NegRiskArbCalculator.Side.YES ? 1.0 : ev.legs().size() - 1.0;
            remember(new LiveCheck(ev.id(), ev.title(), side.name(), ev.legs().size(), round(cost), payout,
                round(payout - cost), 0, Double.isNaN(cost) ? "a leg has no ask" : "no lock after fees",
                Instant.now().toString()));
            return Mono.empty();
        }

        NegRiskArbCalculator.Quote q = quote.get();
        Double days = ev.endsAt() == null ? null
            : Math.max(0, Duration.between(Instant.now(), ev.endsAt()).toMinutes() / 1440.0);
        double minShares = mins.stream().mapToDouble(Double::doubleValue).max().orElse(0);
        boolean takeable = q.profitPerUnit() >= minProfitPerUnit && days != null && days <= maxPayoutDays
            && q.maxShares() >= minShares;
        String reason = whyNot(ev, q, days, minShares);
        Basket b = reason == null ? enter(ev, q) : null;
        String decision = b != null ? BOUGHT : reason != null ? reason : "not enough cash";

        locksSeen++;
        if (b == null) locksNotBought++;
        dealLog.record(new NegRiskDealLog.Sighting(System.currentTimeMillis(), ev.id(), ev.title(), side.name(), q.legs(),
            round(q.costPerUnit()), q.payoutPerUnit(), round(q.profitPerUnit()), q.maxShares(), minShares,
            ev.endsAt() == null ? null : ev.endsAt().toString(), days == null ? null : round(days), takeable, decision));
        remember(new LiveCheck(ev.id(), ev.title(), side.name(), q.legs(), round(q.costPerUnit()), q.payoutPerUnit(),
            round(q.profitPerUnit()), q.shares(), decision, Instant.now().toString()));
        return Mono.justOrEmpty(b);
    }

    /** Why this lock shouldn't be bought, or null to buy it. */
    private String whyNot(NegRiskEvent ev, NegRiskArbCalculator.Quote q, Double days, double minShares) {
        if (reservedEvents.contains(ev.id())) return "already holding";
        if (q.profitPerUnit() < minProfitPerUnit) return "profit too small";
        if (days == null) return "no payout date";
        if (days > maxPayoutDays) return "pays out too late";
        if (q.maxShares() < minShares) return "too few shares on offer";
        if (!q.tradable()) return "over the paper budget";
        if (riskManagementService.isKillSwitchActive()) return "kill switch on";
        return null;
    }

    private double budget() {
        return Math.min(maxBasketUsd, Math.max(0, positionService.getBankroll() * maxBankrollPct));
    }

    /** Paper-buys every leg at ask + fee. Returns null if not entered. */
    private synchronized Basket enter(NegRiskEvent ev, NegRiskArbCalculator.Quote q) {
        if (riskManagementService.isKillSwitchActive()) return null;
        if (!reservedEvents.add(ev.id())) return null; // already holding a basket on this event
        Map<String, PositionService.Position> held = positionService.getPositionMap();
        List<HeldLeg> legs = new ArrayList<>();
        for (int i = 0; i < ev.legs().size(); i++) {
            NegRiskEvent.Leg l = ev.legs().get(i);
            String token = q.side() == NegRiskArbCalculator.Side.YES ? l.yesTokenId() : l.noTokenId();
            if (held.containsKey(token)) { reservedEvents.remove(ev.id()); return null; }
            legs.add(new HeldLeg(l.marketId(), l.label(), token, q.effective().get(i)));
        }
        if (positionService.getBankroll() < q.totalCost()) {
            reservedEvents.remove(ev.id());
            return null;
        }

        String shortTitle = ev.title().length() > 50 ? ev.title().substring(0, 47) + "..." : ev.title();
        Basket b = new Basket(STRATEGY + "-" + ev.id() + "-" + System.currentTimeMillis(), ev.id(), shortTitle,
            q.side(), List.copyOf(legs), q.shares(), q.costPerUnit(), q.payoutPerUnit(), q.totalCost(), q.lockedProfit());
        for (HeldLeg l : legs) {
            positionService.addTrade(l.tokenId(), shortTitle + " [" + l.label() + " " + q.side() + "]",
                "BUY", q.shares(), l.effectiveCost(), STRATEGY);
        }
        baskets.add(b);

        log.info("🧺 [NegRisk] PAPER ENTRY {} basket, {} legs × {} shares on '{}': cost ${}/unit, payout ${}/unit, locked +${}",
            q.side(), q.legs(), q.shares(), ev.title(), String.format("%.4f", q.costPerUnit()),
            q.payoutPerUnit(), String.format("%.4f", q.lockedProfit()));
        messagingTemplate.convertAndSend("/topic/events", new SpreadEvent("NEG_RISK_ENTRY",
            String.format("NEG RISK %s BASKET: +$%.3f locked (%d legs × %d) — %s",
                q.side(), q.lockedProfit(), q.legs(), q.shares(), shortTitle),
            (int) Math.round(q.profitPerUnit() * 100)));
        return b;
    }

    // ─── Settlement ─────────────────────────────────────────────────────────────

    @Scheduled(initialDelay = 60_000, fixedDelay = 300_000)
    public void checkSettlement() {
        List<Basket> open = baskets.stream().filter(b -> !b.settled).toList();
        if (open.isEmpty() || !settling.compareAndSet(false, true)) return;
        Flux.fromIterable(open)
            .concatMap(b -> polymarketService.fetchEventById(b.eventId).map(ev -> Map.entry(b, ev)))
            .doFinally(sig -> settling.set(false))
            .subscribe(e -> trySettle(e.getKey(), e.getValue()),
                err -> log.debug("[NegRisk] settlement check error: {}", err.getMessage()));
    }

    /** Settles the basket once every leg's market has closed with a clean 0/1 result. */
    @SuppressWarnings("unchecked")
    synchronized void trySettle(Basket b, Map<String, Object> event) {
        if (b.settled) return;
        Map<String, Double> yesResult = new HashMap<>();
        if (event.get("markets") instanceof List<?> markets) {
            for (Object o : markets) {
                if (!(o instanceof Map<?, ?> raw)) continue;
                Map<String, Object> m = (Map<String, Object>) raw;
                if (!NegRiskEvent.truthy(m.get("closed"))) continue;
                double p = NegRiskEvent.yesOutcomePrice(m.get("outcomePrices"));
                if (p >= 0.99) yesResult.put(String.valueOf(m.get("id")), 1.0);
                else if (p >= 0 && p <= 0.01) yesResult.put(String.valueOf(m.get("id")), 0.0);
            }
        }
        if (!b.legs.stream().allMatch(l -> yesResult.containsKey(l.marketId()))) return;

        double proceeds = 0;
        String winner = "none of the basket";
        for (HeldLeg l : b.legs) {
            boolean yesWon = yesResult.get(l.marketId()) >= 0.99;
            if (yesWon) winner = l.label();
            double payout = (b.side == NegRiskArbCalculator.Side.YES) == yesWon ? 1.0 : 0.0;
            proceeds += payout * b.shares;
            positionService.addTrade(l.tokenId(), b.title + " [" + l.label() + " " + b.side + "]",
                "SELL", b.shares, payout, STRATEGY);
        }
        double profit = proceeds - b.totalCost;
        b.settled = true;
        b.settledProfit = profit;
        b.winner = winner;
        reservedEvents.remove(b.eventId);

        performanceTracker.record(b.eventId, profit, STRATEGY, false);
        edgeTracker.recordClose(STRATEGY, b.eventId, b.shares, b.costPerUnit, proceeds / b.shares, Double.NaN);
        log.info("✅ [NegRisk] SETTLED {} — {} won, profit ${} (locked was ${})", b.basketId, winner,
            String.format("%+.4f", profit), String.format("%.4f", b.lockedProfit));
        messagingTemplate.convertAndSend("/topic/events", new SpreadEvent("NEG_RISK_SETTLE",
            String.format("NEG RISK SETTLED %+.3f — %s [%s won]", profit, b.title, winner),
            (int) Math.round(profit * 100)));
    }

    // ─── Reporting ──────────────────────────────────────────────────────────────

    private void remember(LiveCheck c) {
        liveChecks.addFirst(c);
        while (liveChecks.size() > 25) liveChecks.pollLast();
    }

    /** Everything GET /api/neg-risk-arb shows. */
    public Map<String, Object> summary() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", enabled);
        m.put("paperOnly", true);
        m.put("minProfitPerUnit", minProfitPerUnit);
        m.put("budgetPerBasketUsd", round(budget()));
        m.put("maxPayoutDays", maxPayoutDays);
        m.put("lastScan", lastScan);
        m.put("lastFullScan", fullScanSummary);
        m.put("locksSeen", locksSeen);
        m.put("locksNotBought", locksNotBought);
        m.put("nearestAtGammaPrices", nearMisses);
        m.put("recentLiveBookChecks", new ArrayList<>(liveChecks));
        m.put("openBaskets", baskets.stream().filter(b -> !b.settled).map(this::describe).toList());
        m.put("settledBaskets", baskets.stream().filter(b -> b.settled).map(this::describe).toList());
        m.put("totalLocked", round(baskets.stream().filter(b -> !b.settled).mapToDouble(b -> b.lockedProfit).sum()));
        m.put("totalSettled", round(baskets.stream().filter(b -> b.settled).mapToDouble(b -> b.settledProfit).sum()));
        return m;
    }

    private Map<String, Object> describe(Basket b) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("basketId", b.basketId);
        m.put("eventId", b.eventId);
        m.put("title", b.title);
        m.put("side", b.side.name());
        m.put("legs", b.legs.stream().map(HeldLeg::label).toList());
        m.put("shares", b.shares);
        m.put("costPerUnit", round(b.costPerUnit));
        m.put("payoutPerUnit", b.payoutPerUnit);
        m.put("totalCost", round(b.totalCost));
        m.put("lockedProfit", round(b.lockedProfit));
        m.put("openedAt", b.openedAt.toString());
        if (b.settled) {
            m.put("winner", b.winner);
            m.put("settledProfit", round(b.settledProfit));
        }
        return m;
    }

    List<Basket> baskets() { return List.copyOf(baskets); }

    private static String bucket(String reason) {
        int colon = reason.indexOf(':');
        return colon > 0 ? reason.substring(0, colon) : reason;
    }

    private static double round(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? v : Math.round(v * 10_000.0) / 10_000.0;
    }
}
