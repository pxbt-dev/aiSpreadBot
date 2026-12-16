package com.bot.spreadengine.service;

import com.bot.spreadengine.model.SpreadEvent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Monitors open positions every 3 seconds and enforces:
 *  - Stop-loss:        exit if absolute dollar loss exceeds MAX_LOSS_PER_POSITION
 *  - Take-profit:      exit if mark rises 30% above entry
 *  - Pre-event exit:   exit LOW-REWARD markets (<$500/game) within 10 min of game start
 *                      HIGH-REWARD markets (EPL, NBA, UFC…) are kept open for live rewards
 *  - Position cap:     refuse new entries beyond 25% of bankroll per token
 *  - Kill switch:      halt all new trades if bankroll drops 40% from start
 *
 * Legs of hedged YES+NO pairs (GABAGOOL / STRUCTURAL_ARB) are skipped: each leg on its own
 * always looks like a big winner or a big loser, but the pair is locked and is held to
 * resolution. Exiting one leg would turn the hedge into an open directional bet.
 *
 * BTC fair-value positions (BTC_FAIR_VALUE) are skipped too: they last at most 15 minutes and
 * are held to resolution, where BtcFairValueStrategy settles them.
 *
 * Exits are paper-filled at the best bid minus the taker fee, not at the midpoint.
 */
@Service
@Slf4j
public class RiskManagementService {

    /** Max absolute dollar loss per position before stop-loss fires. */
    public static final double MAX_LOSS_PER_POSITION = 0.20;
    public static final double TAKE_PROFIT_PCT       = 0.30;  // +30% from entry
    public static final double MAX_POSITION_PCT      = 0.25;  // max 25% of bankroll per token
    /** Markets earning < this $/game are not worth the event-resolution risk — exit pre-game. */
    private static final double LOW_REWARD_THRESHOLD = 500.0;
    /** Exit low-reward markets this many minutes before game start. */
    private static final long PRE_EVENT_EXIT_MINUTES = 10;

    private final PositionService positionService;
    private final PolymarketService polymarketService;
    private final SimpMessagingTemplate messagingTemplate;
    private final MarketScannerService marketScanner;
    private final PerformanceTracker performanceTracker;
    private final FeeModel feeModel;

    public RiskManagementService(PositionService positionService,
                                 PolymarketService polymarketService,
                                 SimpMessagingTemplate messagingTemplate,
                                 MarketScannerService marketScanner,
                                 PerformanceTracker performanceTracker,
                                 FeeModel feeModel) {
        this.feeModel            = feeModel;
        this.positionService     = positionService;
        this.polymarketService   = polymarketService;
        this.messagingTemplate   = messagingTemplate;
        this.marketScanner       = marketScanner;
        this.performanceTracker  = performanceTracker;
    }

    /** Scans all open positions for stop-loss / take-profit triggers. */
    @Scheduled(fixedRate = 3000)
    public void checkPositionRisk() {
        if (positionService.getPositionMap().isEmpty()) return;

        if (isKillSwitchActive()) {
            messagingTemplate.convertAndSend("/topic/events",
                new SpreadEvent("KILL_SWITCH",
                    String.format("KILL SWITCH ACTIVE — equity $%.2f (started $%.2f)",
                        positionService.getEquity(), PositionService.INITIAL_BANKROLL), 0));
            log.error("☠️ KILL SWITCH ACTIVE: equity ${} (cash ${}) below threshold",
                String.format("%.2f", positionService.getEquity()), String.format("%.2f", positionService.getBankroll()));
        }

        java.time.Instant now = java.time.Instant.now();

        for (PositionService.Position pos : positionService.getPositions()) {
            double entryPrice = pos.getEntryPrice();
            if (entryPrice <= 0) continue;
            if (isPairLeg(pos)) continue; // hedged pair: held to resolution as a unit
            if (BtcFairValueStrategy.POSITION_TAG.equals(pos.getStrategy())) continue; // settled by its strategy

            String tokenId = pos.getTokenId();

            // ── Pre-event exit: low-reward markets only ──────────────────────
            // High-reward markets (EPL, NBA, UFC…) earn 2.5× more during live play —
            // DO NOT exit those. Only exit markets not worth the event-resolution risk.
            double rewardPerGame = marketScanner.getRewardPerGame(tokenId);
            if (rewardPerGame < LOW_REWARD_THRESHOLD) {
                java.time.Instant gameStart = marketScanner.getGameStartTime(tokenId);
                if (gameStart != null) {
                    long minutesUntilStart = java.time.Duration.between(now, gameStart).toMinutes();
                    if (minutesUntilStart >= 0 && minutesUntilStart <= PRE_EVENT_EXIT_MINUTES) {
                        log.warn("⏰ PRE-EVENT EXIT ({}$/game, {}min to start): {} x{}",
                            (int) rewardPerGame, minutesUntilStart, pos.getTicker(), pos.getSize());
                        exitAtBid(pos, entryPrice, "STOP_LOSS");
                        continue;
                    }
                }
            }

            // ── Stop-loss (absolute dollar) + take-profit ────────────────────
            polymarketService.getMidpoint(tokenId).subscribe(mid -> {
                if (mid <= 0) return;

                boolean isBuy = pos.getSide().equalsIgnoreCase("BUY");
                // Absolute loss = (entry − mark) × size  for longs; (mark − entry) × size for shorts
                double absoluteLoss = isBuy
                    ? (entryPrice - mid) * pos.getSize()
                    : (mid - entryPrice) * pos.getSize();
                double pnlPct = isBuy ? (mid - entryPrice) / entryPrice
                                      : (entryPrice - mid)  / entryPrice;

                if (absoluteLoss >= MAX_LOSS_PER_POSITION) {
                    log.warn("🛑 STOP-LOSS: {} entry={} mark={} loss=${} (cap=${})",
                        pos.getTicker(), entryPrice, mid,
                        String.format("%.3f", absoluteLoss),
                        String.format("%.2f", MAX_LOSS_PER_POSITION));
                    exitAtBid(pos, mid, "STOP_LOSS");
                } else if (pnlPct >= TAKE_PROFIT_PCT) {
                    log.info("✅ TAKE-PROFIT: {} entry={} mark={} pnl=+{:.1f}%",
                        pos.getTicker(), entryPrice, mid, pnlPct * 100);
                    exitAtBid(pos, mid, "TAKE_PROFIT");
                }
            }, err -> log.debug("Risk check mid unavailable for {}: {}", tokenId, err.getMessage()));
        }
    }

    /** True for legs of hedged YES+NO pairs, which must never be exited one leg at a time. */
    static boolean isPairLeg(PositionService.Position pos) {
        return pos.getStrategy() != null && GabagoolService.PAIR_STRATEGIES.contains(pos.getStrategy());
    }

    /** Tokens with an exit already in flight, so the 3s loop can't fire the same exit twice. */
    private final java.util.Set<String> exitsInFlight = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Paper-exits a position as a taker: a long sells at the best bid minus the fee, a short
     * buys back at the best ask plus the fee. If the book can't be read, falls back to
     * {@code fallbackPrice} adjusted by the fee so the stop still fires.
     */
    private void exitAtBid(PositionService.Position pos, double fallbackPrice, String reason) {
        if (!exitsInFlight.add(pos.getTokenId())) return;
        boolean isLong = pos.getSide().equalsIgnoreCase("BUY");
        double rate = feeModel.rateForToken(pos.getTokenId());
        java.util.function.DoubleUnaryOperator withFee = px -> isLong
            ? FeeModel.effectiveSellPrice(px, rate)
            : FeeModel.effectiveBuyPrice(px, rate);
        polymarketService.getOrderBook(pos.getTokenId())
            .map(OrderBookTop::fromBook)
            .defaultIfEmpty(OrderBookTop.EMPTY)
            .doFinally(sig -> exitsInFlight.remove(pos.getTokenId()))
            .subscribe(book -> {
                double px = isLong
                    ? (book.hasBid() ? book.bestBid() : fallbackPrice)
                    : (book.hasAsk() ? book.bestAsk() : fallbackPrice);
                if (positionService.getPositionMap().containsKey(pos.getTokenId())) {
                    exitPosition(pos, withFee.applyAsDouble(px), reason);
                }
            }, err -> exitPosition(pos, withFee.applyAsDouble(fallbackPrice), reason));
    }

    private void exitPosition(PositionService.Position pos, double mid, String reason) {
        String exitSide = pos.getSide().equalsIgnoreCase("BUY") ? "SELL" : "BUY";
        positionService.addTrade(pos.getTokenId(), pos.getTicker(), exitSide, pos.getSize(), mid, pos.getStrategy());

        boolean isBuy = pos.getSide().equalsIgnoreCase("BUY");
        double realizedPnL = isBuy
            ? (mid - pos.getEntryPrice()) * pos.getSize()
            : (pos.getEntryPrice() - mid)  * pos.getSize();
        boolean isStopLoss = reason.equals("STOP_LOSS");

        // The sell above already counted this close in PerformanceTracker; a stop-loss also cools the market down.
        if (isStopLoss) performanceTracker.startCooldown(pos.getTokenId());

        double pnlPct = pos.getEntryPrice() > 0
            ? ((mid - pos.getEntryPrice()) / pos.getEntryPrice()) * 100 : 0;
        String label = isStopLoss
            ? String.format("STOP-LOSS HIT: %s @ $%.3f (%.1f%%)", pos.getTicker(), mid, pnlPct)
            : String.format("TAKE-PROFIT HIT: %s @ $%.3f (+%.1f%%)", pos.getTicker(), mid, pnlPct);

        messagingTemplate.convertAndSend("/topic/events", new SpreadEvent(reason, label, (int)(mid * 100)));
        log.info("🚪 EXIT [{}]: {} x{} @ ${}", reason, pos.getTicker(), pos.getSize(), mid);
    }

    /**
     * Returns true if adding {@code tradeValue} to the existing position for
     * {@code tokenId} would exceed the per-token position cap.
     */
    public boolean isPositionCapReached(String tokenId, double tradeValue) {
        double maxAllowed = positionService.getBankroll() * MAX_POSITION_PCT;
        PositionService.Position existing = positionService.getPositionMap().get(tokenId);
        double currentExposure = existing != null
            ? existing.getSize() * existing.getEntryPrice() : 0.0;
        return (currentExposure + tradeValue) > maxAllowed;
    }

    public boolean isKillSwitchActive() {
        return positionService.isKillSwitchActive();
    }
}
