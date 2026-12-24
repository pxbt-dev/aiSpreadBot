package com.bot.spreadengine.service;

import com.bot.spreadengine.model.SpreadEvent;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Gabagool-style pair arbitrage, and the single entry point for every YES+NO pair trade.
 *
 * <ol>
 *   <li>Read the YES and NO order books and take the best <b>ask</b> on each side.</li>
 *   <li>Add the taker fee on each leg (C·r·p(1−p)). If YES + NO still costs less than $1 by at
 *       least {@link #MIN_PROFIT_MARGIN} per share pair, the $1 payout is locked in.</li>
 *   <li>Buy the <b>same number of shares</b> on both legs, capped by budget and by the thinner
 *       of the two top-of-book sizes.</li>
 *   <li>Hold to resolution. Pair legs are exempt from per-token stop-loss / take-profit.</li>
 * </ol>
 *
 * Both this scanner and {@link LiveTradingEngine#executePureArb()} enter through
 * {@link #tryEnterPair}, which reserves the market so the two engines can never double up.
 *
 * Inspired by: github.com/strongca22-cpu/gabagool
 */
@Service
@Slf4j
public class GabagoolService {

    // ─── Thresholds ────────────────────────────────────────────────────────────
    /** Min locked profit per share pair, after taker fees on both legs. */
    public static final double MIN_PROFIT_MARGIN = 0.01;
    /** Markets resolving within this many hours are scanned. */
    private static final int SHORT_DURATION_HOURS = 4;
    /** Fraction of bankroll to spend per pair (gabagool uses small fixed sizes). */
    private static final double POSITION_SIZE_PCT = 0.08; // 8% per pair (both legs)
    private static final double MAX_POSITION_USD   = 4.00; // hard cap per pair (both legs)
    /** Order-book requests in flight at once during a scan. */
    private static final int SCAN_CONCURRENCY = 4;

    /** Strategies whose positions are hedged pairs held to resolution. */
    public static final Set<String> PAIR_STRATEGIES = Set.of("GABAGOOL", "STRUCTURAL_ARB", NegRiskArbService.STRATEGY);

    // ─── Dependencies ──────────────────────────────────────────────────────────
    private final PolymarketService polymarketService;
    private final PositionService positionService;
    private final RiskManagementService riskManagementService;
    private final SimpMessagingTemplate messagingTemplate;
    private final PerformanceTracker performanceTracker;
    private final FeeModel feeModel;
    private final EdgeTracker edgeTracker;

    public GabagoolService(PolymarketService polymarketService,
                           PositionService positionService,
                           RiskManagementService riskManagementService,
                           SimpMessagingTemplate messagingTemplate,
                           PerformanceTracker performanceTracker,
                           FeeModel feeModel,
                           EdgeTracker edgeTracker) {
        this.edgeTracker         = edgeTracker;
        this.polymarketService   = polymarketService;
        this.positionService     = positionService;
        this.riskManagementService = riskManagementService;
        this.messagingTemplate   = messagingTemplate;
        this.performanceTracker  = performanceTracker;
        this.feeModel            = feeModel;
    }

    /** Off by default: see {@code gabagool.enabled} in application.yml. Open pairs still settle. */
    @Value("${gabagool.enabled:false}") boolean enabled = false;

    // ─── State ─────────────────────────────────────────────────────────────────

    /** A matched YES+NO pair with equal share counts on both legs. */
    @Data
    public static class ArbPair {
        private final String  pairId;
        private final String  strategy;
        private final String  question;
        private final String  yesTokenId;
        private final String  noTokenId;
        private final double  yesCost;          // all-in cost per YES share (ask + fee)
        private final double  noCost;           // all-in cost per NO share (ask + fee)
        private final int     shares;           // shares held on EACH leg
        private final double  perContractProfit; // = 1.0 − (yesCost + noCost)
        private final double  totalCost;         // (yesCost + noCost) × shares
        private final double  totalLockedProfit; // perContractProfit × shares
        private final Instant openedAt;
        private boolean resolved     = false;
        private double  settledProfit = 0.0;

        public int getYesQty() { return shares; }
        public int getNoQty()  { return shares; }
    }

    private final CopyOnWriteArrayList<ArbPair> activePairs = new CopyOnWriteArrayList<>();
    /** YES token ids of markets with an open or in-flight pair (shared across both engines). */
    private final Set<String> reservedMarkets = ConcurrentHashMap.newKeySet();

    // ─── Market scanning ───────────────────────────────────────────────────────

    /** Scans Gamma for short-duration binary markets and checks each one's order books. */
    @Scheduled(fixedRate = 300_000)
    public void scanForArbPairs() {
        if (!enabled) return;
        if (riskManagementService.isKillSwitchActive()) return;

        log.info("🔍 [Gabagool] Scanning short-duration markets for pair arbs...");
        Instant cutoff = Instant.now().plus(SHORT_DURATION_HOURS, ChronoUnit.HOURS);

        polymarketService.fetchActiveMarkets()
            .flatMapMany(Flux::fromIterable)
            .filter(market -> {
                Instant end = MarketScannerService.parseInstant(
                    market.getOrDefault("endDate", market.get("end_date_iso")));
                return end == null || end.isBefore(cutoff);
            })
            .flatMap(market -> {
                String[] ids = MarketScannerService.parseClobTokenIds(market.get("clobTokenIds"));
                if (ids[0].isEmpty() || ids[1].isEmpty()) return Mono.empty();
                String question = String.valueOf(market.getOrDefault("question", "Unknown"));
                double rate = FeeModel.classifyRate(market.get("category"), question, false,
                    market.get("gameStartTime") != null);
                feeModel.registerToken(ids[0], rate);
                feeModel.registerToken(ids[1], rate);
                return tryEnterPair(ids[0], ids[1], question, defaultBudget(), "GABAGOOL");
            }, SCAN_CONCURRENCY)
            .subscribe(
                pair -> { /* entry already logged */ },
                err  -> log.debug("[Gabagool] Scan error: {}", err.getMessage())
            );
    }

    /** Default USDC budget for one pair (both legs together). */
    public double defaultBudget() {
        return Math.min(positionService.getBankroll() * POSITION_SIZE_PCT, MAX_POSITION_USD);
    }

    /**
     * Checks the live order books and, if buying equal shares at the best asks locks in a profit
     * after fees, records both legs. Emits the entered pair, or completes empty.
     */
    public Mono<ArbPair> tryEnterPair(String yesTokenId, String noTokenId, String question,
                                      double budgetUsd, String strategy) {
        if (yesTokenId == null || noTokenId == null) return Mono.empty();
        if (riskManagementService.isKillSwitchActive()) return Mono.empty();
        // Never mix a pair leg into a position another strategy already holds
        if (positionService.getPositionMap().containsKey(yesTokenId)
            || positionService.getPositionMap().containsKey(noTokenId)) return Mono.empty();
        if (!reservedMarkets.add(yesTokenId)) return Mono.empty(); // other engine has it

        double rate = feeModel.rateForToken(yesTokenId);
        return polymarketService.getOrderBook(yesTokenId).map(OrderBookTop::fromBook).defaultIfEmpty(OrderBookTop.EMPTY)
            .zipWith(polymarketService.getOrderBook(noTokenId).map(OrderBookTop::fromBook).defaultIfEmpty(OrderBookTop.EMPTY))
            .flatMap(books -> {
                Optional<PairArbCalculator.Quote> quote = PairArbCalculator.evaluate(
                    books.getT1(), books.getT2(), rate, budgetUsd, MIN_PROFIT_MARGIN);
                if (quote.isEmpty()) {
                    log.debug("[{}] no lock: YES ask={} NO ask={} — {}", strategy,
                        books.getT1().bestAsk(), books.getT2().bestAsk(), question);
                    return Mono.<ArbPair>empty();
                }
                ArbPair pair = enterArbPair(quote.get(), yesTokenId, noTokenId, question, strategy);
                return pair == null ? Mono.<ArbPair>empty() : Mono.just(pair);
            })
            .doOnSuccess(pair -> { if (pair == null) reservedMarkets.remove(yesTokenId); })
            .doOnError(err -> reservedMarkets.remove(yesTokenId));
    }

    /** Records both legs at their all-in (ask + fee) cost. Returns null if not entered. */
    private ArbPair enterArbPair(PairArbCalculator.Quote q, String yesTokenId, String noTokenId,
                                 String question, String strategy) {
        if (riskManagementService.isKillSwitchActive()) return null;
        if (positionService.getBankroll() < q.totalCost()) {
            log.warn("[{}] Insufficient bankroll for pair: need ${}", strategy,
                String.format("%.2f", q.totalCost()));
            return null;
        }

        String shortQ = question.length() > 50 ? question.substring(0, 47) + "..." : question;
        ArbPair pair = new ArbPair(strategy + "-" + System.currentTimeMillis(), strategy, shortQ,
            yesTokenId, noTokenId, q.yesEffective(), q.noEffective(), q.shares(),
            q.profitPerPair(), q.totalCost(), q.lockedProfit(), Instant.now());

        log.info("⚖️ [{}] ENTERING PAIR {} — {} shares each: YES ask ${} (${} w/ fee) + NO ask ${} (${} w/ fee) | locked +${}",
            strategy, pair.getPairId(), q.shares(),
            String.format("%.3f", q.yesAsk()), String.format("%.4f", q.yesEffective()),
            String.format("%.3f", q.noAsk()),  String.format("%.4f", q.noEffective()),
            String.format("%.4f", q.lockedProfit()));

        // Paper fills at the ask plus the taker fee, equal shares on both legs
        positionService.addTrade(yesTokenId, shortQ + " [YES]", "BUY", q.shares(), q.yesEffective(), strategy);
        positionService.addTrade(noTokenId,  shortQ + " [NO]",  "BUY", q.shares(), q.noEffective(),  strategy);
        activePairs.add(pair);

        messagingTemplate.convertAndSend("/topic/events", new SpreadEvent("GABAGOOL_ENTRY",
            String.format("ARB PAIR: +$%.3f locked (%d shares/leg) — %s", q.lockedProfit(), q.shares(), shortQ),
            (int)(q.profitPerPair() * 100)));
        messagingTemplate.convertAndSend("/topic/arb-pairs", getActivePairsSummary());
        return pair;
    }

    // ─── Auto-redeemer ─────────────────────────────────────────────────────────

    /**
     * Checks open pairs every 30 seconds. A pair is treated as resolved once one leg's
     * midpoint reaches 0.95+: the winning leg redeems for $1 per share, the other expires at $0.
     * Pairs are held until then — there is no time-based exit, since the lock only pays at resolution.
     */
    @Scheduled(fixedRate = 30_000)
    public void checkPairResolution() {
        List<ArbPair> open = activePairs.stream().filter(p -> !p.isResolved()).toList();
        if (open.isEmpty()) return;

        for (ArbPair pair : open) {
            Mono<Double> yesMono = polymarketService.getMidpoint(pair.getYesTokenId()).onErrorReturn(-1.0);
            Mono<Double> noMono  = polymarketService.getMidpoint(pair.getNoTokenId()).onErrorReturn(-1.0);

            yesMono.zipWith(noMono, (yesMid, noMid) -> {
                if (yesMid < 0 || noMid < 0) return false;
                edgeTracker.observeMark(pair.getYesTokenId(), yesMid);
                edgeTracker.observeMark(pair.getNoTokenId(), noMid);
                boolean yesWon = yesMid >= 0.95;
                boolean noWon  = noMid  >= 0.95;
                if (!yesWon && !noWon) return false;
                settle(pair, yesWon);
                return true;
            }).subscribe();
        }
    }

    private synchronized void settle(ArbPair pair, boolean yesWon) {
        if (pair.isResolved()) return;
        int shares = pair.getShares();
        double settledProfit = shares * 1.0 - pair.getTotalCost(); // redemption has no fee
        pair.setResolved(true);
        pair.setSettledProfit(settledProfit);

        String winSide  = yesWon ? "YES" : "NO";
        String loseSide = yesWon ? "NO"  : "YES";
        String winToken  = yesWon ? pair.getYesTokenId() : pair.getNoTokenId();
        String loseToken = yesWon ? pair.getNoTokenId()  : pair.getYesTokenId();
        positionService.addTrade(winToken,  pair.getQuestion() + " [" + winSide + "]",  "SELL", shares, 1.00, pair.getStrategy());
        positionService.addTrade(loseToken, pair.getQuestion() + " [" + loseSide + "]", "SELL", shares, 0.00, pair.getStrategy());
        reservedMarkets.remove(pair.getYesTokenId());

        performanceTracker.record(pair.getYesTokenId(), pair.getQuestion(), settledProfit, pair.getStrategy(), false);

        // One edge observation per pair: paid = all-in cost of one YES+NO share pair, received = $1.
        // Closing line = sum of both legs' marks just before resolution.
        Instant now = Instant.now();
        double closeYes = edgeTracker.closingPrice(pair.getYesTokenId(), now);
        double closeNo  = edgeTracker.closingPrice(pair.getNoTokenId(), now);
        edgeTracker.recordClose(pair.getStrategy(), pair.getYesTokenId(), shares,
            pair.getYesCost() + pair.getNoCost(), 1.0, closeYes + closeNo);

        log.info("✅ [{}] SETTLED {} — {} won, profit +${} (locked was +${})",
            pair.getStrategy(), pair.getPairId(), winSide,
            String.format("%.4f", settledProfit), String.format("%.4f", pair.getTotalLockedProfit()));
        messagingTemplate.convertAndSend("/topic/events", new SpreadEvent("GABAGOOL_SETTLE",
            String.format("SETTLED +$%.3f — %s [%s won]", settledProfit, pair.getQuestion(), winSide),
            (int)(settledProfit * 100)));
        messagingTemplate.convertAndSend("/topic/arb-pairs", getActivePairsSummary());
    }

    // ─── Accessors ─────────────────────────────────────────────────────────────

    /** True if {@code tokenId} is a leg of an open pair (used by risk management). */
    public boolean isOpenPairLeg(String tokenId) {
        return activePairs.stream().anyMatch(p -> !p.isResolved()
            && (p.getYesTokenId().equals(tokenId) || p.getNoTokenId().equals(tokenId)));
    }

    public List<ArbPair> getActivePairs() {
        return new ArrayList<>(activePairs);
    }

    public List<ArbPair> getOpenPairs() {
        return activePairs.stream().filter(p -> !p.isResolved()).toList();
    }

    public double getTotalLockedProfit() {
        return activePairs.stream()
            .filter(p -> !p.isResolved())
            .mapToDouble(ArbPair::getTotalLockedProfit)
            .sum();
    }

    public double getTotalSettledProfit() {
        return activePairs.stream()
            .filter(ArbPair::isResolved)
            .mapToDouble(ArbPair::getSettledProfit)
            .sum();
    }

    /** Summary DTO sent to the frontend via /topic/arb-pairs and embedded in stats. */
    public Map<String, Object> getActivePairsSummary() {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("openCount",      getOpenPairs().size());
        summary.put("totalLocked",    String.format("%.4f", getTotalLockedProfit()));
        summary.put("totalSettled",   String.format("%.4f", getTotalSettledProfit()));
        summary.put("pairs", activePairs.stream().map(p -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pairId",        p.getPairId());
            m.put("strategy",      p.getStrategy());
            m.put("question",      p.getQuestion());
            m.put("shares",        p.getShares());
            m.put("yesCost",       String.format("%.3f", p.getYesCost()));
            m.put("noCost",        String.format("%.3f", p.getNoCost()));
            m.put("lockedProfit",  String.format("%.4f", p.getTotalLockedProfit()));
            m.put("resolved",      p.isResolved());
            m.put("settledProfit", String.format("%.4f", p.getSettledProfit()));
            m.put("openedAt",      p.getOpenedAt().toString());
            return m;
        }).toList());
        return summary;
    }
}
