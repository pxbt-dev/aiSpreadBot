package com.bot.spreadengine.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import com.bot.spreadengine.model.SpreadEvent;
import reactor.core.publisher.Mono;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
@Slf4j
public class LiveTradingEngine {

    private final PolymarketService polymarketService;
    private final WeatherService weatherService;
    private final SpaceWeatherService spaceWeatherService;
    private final WyckoffService wyckoffService;
    private final TechnicalAnalysisService taService;
    private final WekaAnalysisService wekaService;
    private final SentimentService sentimentService;
    private final SimpMessagingTemplate messagingTemplate;
    private final HistoricalSolarService historyService;
    private final PositionService positionService;
    private final MarketScannerService marketScanner;

    public LiveTradingEngine(PolymarketService polymarketService, WeatherService weatherService, WekaAnalysisService wekaService,
                             TechnicalAnalysisService taService, WyckoffService wyckoffService,
                             SpaceWeatherService spaceWeatherService, SentimentService sentimentService,
                             SimpMessagingTemplate messagingTemplate, HistoricalSolarService historyService,
                             PositionService positionService, MarketScannerService marketScanner) {
        this.polymarketService = polymarketService;
        this.weatherService = weatherService;
        this.wekaService = wekaService;
        this.taService = taService;
        this.wyckoffService = wyckoffService;
        this.spaceWeatherService = spaceWeatherService;
        this.sentimentService = sentimentService;
        this.messagingTemplate = messagingTemplate;
        this.historyService = historyService;
        this.positionService = positionService;
        this.marketScanner = marketScanner;

        // Phase 6: Sync historical solar data for ensemble training
        this.historyService.syncRecentHistory();
        
        updateSolarData();
    }

    @Autowired
    private ClaudeAnalysisService claudeAnalysisService;

    @Autowired
    private RiskManagementService riskManagementService;

    @Autowired
    private PerformanceTracker performanceTracker;

    @Autowired
    private FeeModel feeModel;

    @Autowired
    @org.springframework.context.annotation.Lazy
    private GabagoolService gabagoolService;

    private double currentConfidence = 0.0;
    private String currentAuditNote = "READY";
    private double sentimentScore = 0.0;
    private double solarMultiplier = 1.0;
    private final Map<String, List<Double[]>> priceBuffers = new ConcurrentHashMap<>();
    private static final int BUFFER_SIZE = 50;

    private final AtomicBoolean marketMakingRunning = new AtomicBoolean(false);
    private final AtomicBoolean weatherArbRunning   = new AtomicBoolean(false);
    private final AtomicBoolean pureArbRunning      = new AtomicBoolean(false);
    private final AtomicBoolean aiInsightsRunning   = new AtomicBoolean(false);
    private int bufferCleanupCounter = 0;

    // Token IDs are resolved dynamically by MarketScannerService at startup and refreshed hourly

    @Scheduled(fixedRate = 3600000) // Hourly Solar Update
    public void updateSolarData() {
        spaceWeatherService.fetchForecast()
            .subscribe(forecasts -> {
                this.solarMultiplier = spaceWeatherService.getVolatilityMultiplier(forecasts);
                log.info("☀️ Solar Multiplier updated: {}", solarMultiplier);
                messagingTemplate.convertAndSend("/topic/events", 
                    new SpreadEvent("SOLAR_UPDATE", "Solar Multiplier: " + solarMultiplier, (int)(solarMultiplier * 100)));
            }, error -> log.error("Error in updateSolarData: {}", error.getMessage()));
    }

    @Scheduled(fixedRate = 2000)
    public void executeMarketMaking() {
        if (!marketMakingRunning.compareAndSet(false, true)) return;
        String tokenId = marketScanner.getPrimaryTokenId();
        if (tokenId == null) { marketMakingRunning.set(false); return; }
        if (++bufferCleanupCounter >= 60) {
            bufferCleanupCounter = 0;
            Set<String> live = new java.util.HashSet<>();
            marketScanner.getActiveMarkets().forEach(m -> {
                live.add(m.tokenId());
                if (m.noTokenId() != null) live.add(m.noTokenId());
            });
            priceBuffers.keySet().retainAll(live);
        }
        polymarketService.getMidpoint(tokenId)
            .doFinally(signal -> marketMakingRunning.set(false))
            .subscribe(midpoint -> {
                addToBuffer(tokenId, midpoint, 100.0);
                
                List<Double[]> history = priceBuffers.get(tokenId);
                if (history != null && history.size() >= 10) {
                    Map<String, Double> ta = taService.analyzeOrderDepth("Politics", history);
                    WyckoffService.MarketPhase phase = wyckoffService.detectPhase(history);

                    double dynamicSpread = 0.04 * solarMultiplier;
                    if (phase == WyckoffService.MarketPhase.ACCUMULATION) dynamicSpread -= 0.01;
                    if (phase == WyckoffService.MarketPhase.DISTRIBUTION) dynamicSpread += 0.01;

                    log.info("MM Strategy [{}]: Mid={}, Spread={}, SolarX={} | RSI={}", 
                        phase, midpoint, dynamicSpread, solarMultiplier, String.format("%.2f", ta.getOrDefault("RSI", 50.0)));
                    
                    // Display only: this loop places no order and books no trade (SimulationEngine does
                    // the paper fills), so don't call it a fill, and go quiet once the kill switch trips.
                    if (dynamicSpread >= 0.04 && !riskManagementService.isKillSwitchActive()) {
                        messagingTemplate.convertAndSend("/topic/events",
                            new SpreadEvent("TEST_FILL", "MM signal (no order) @ " + midpoint + " [Phase: " + phase + "]", null));
                    }
                }
            }, error -> log.error("Error in executeMarketMaking: {}", error.getMessage()));
    }

    // Gap threshold below which we consider the arb closed and exit any open position
    private static final double GAP_CLOSE_THRESHOLD = 0.05;

    /**
     * Coefficient of Variation across independent probability signals.
     * CV = σ / μ over [weka, noaa]. High CV means signals disagree — reduce or skip.
     */
    private double computeSignalCV(double weka, double noaa) {
        double mean = (weka + noaa) / 2.0;
        if (mean <= 0) return 1.0;
        double variance = ((weka - mean) * (weka - mean) + (noaa - mean) * (noaa - mean)) / 2.0;
        return Math.sqrt(variance) / mean;
    }

    @Value("${weather.kelly-fraction:0.5}") double weatherKellyFraction;
    @Value("${weather.max-bankroll-pct:0.10}") double weatherMaxBankrollPct;
    @Value("${weather.max-order-usd:2.0}") double weatherMaxOrderUsd;
    /** Shared per-trade risk cap (share of bankroll); 0 = off. */
    @Value("${risk.max-risk-per-trade-pct:0.02}") double maxRiskPerTradePct;

    /**
     * Empirical Kelly on the all-in entry cost c = ask + taker fee:
     * f* = (p − c) / (1 − c), scaled by (1 − CV) when the signals disagree and by
     * {@code weather.kelly-fraction} (never above half Kelly), then capped at
     * the smaller of {@code weather.max-bankroll-pct} and {@code risk.max-risk-per-trade-pct} of bankroll and {@code weather.max-order-usd}.
     */
    double computeEmpiricalKelly(double pTrue, double effectiveCost, double cv, double bankroll) {
        double multiplier = weatherKellyFraction * Math.max(0.0, 1.0 - cv); // shrink when signals disagree
        double cap = maxRiskPerTradePct > 0 ? Math.min(weatherMaxBankrollPct, maxRiskPerTradePct) : weatherMaxBankrollPct;
        return TradeMath.fractionalKellyUsd(pTrue, effectiveCost, multiplier, bankroll, cap, weatherMaxOrderUsd);
    }

    @Scheduled(fixedRate = 5000)
    public void executeWeatherArb() {
        MarketScannerService.ScannedMarket market = marketScanner.getSecondaryMarket();
        if (market == null) {
            log.debug("⛅ No weather market available — scanner found none in top 200");
            return;
        }
        if (!weatherArbRunning.compareAndSet(false, true)) return;
        String tokenId = market.tokenId();
        String marketTicker = market.question().length() > 40
            ? market.question().substring(0, 37) + "..."
            : market.question();
        // Fetch full NOAA conditions (precip, tempC, humidity) alongside the market mid
        Mono.zip(weatherService.getCurrentConditions(),
                 polymarketService.getMidpoint(tokenId).onErrorResume(e -> Mono.empty()),
                 polymarketService.getOrderBook(tokenId).map(OrderBookTop::fromBook).defaultIfEmpty(OrderBookTop.EMPTY))
            .doFinally(signal -> weatherArbRunning.set(false))
            .subscribe(tuple -> {
                double[] noaa   = tuple.getT1();
                double noaaProb = noaa[0];
                double tempC    = noaa[1];
                double humidity = noaa[2];
                double marketProb = tuple.getT2();
                OrderBookTop book = tuple.getT3();
                double gap = Math.abs(noaaProb - marketProb);

                // --- 1. Price we would actually pay: best ask + taker fee
                double feeRate = feeModel.rateForToken(tokenId);
                double entryCost = book.hasAsk() ? FeeModel.effectiveBuyPrice(book.bestAsk(), feeRate) : 0.0;

                // --- 2. Expected value per dollar at that all-in cost (fee already included)
                double netEV = book.hasAsk() ? TradeMath.expectedValuePerDollar(noaaProb, entryCost) : -1.0;

                log.info("🌡️ NOAA conditions — precip={} temp={}°C humidity={} | mid={} ask={} cost w/ fee={} netEV={}",
                    String.format("%.2f", noaaProb), String.format("%.1f", tempC), String.format("%.2f", humidity),
                    String.format("%.3f", marketProb), String.format("%.3f", book.bestAsk()),
                    String.format("%.4f", entryCost), String.format("%.3f", netEV));

                // Gap-reversal exit: if the arb has closed, exit any open position
                PositionService.Position openPos = positionService.getPositionMap().get(tokenId);
                if (openPos != null && gap < GAP_CLOSE_THRESHOLD) {
                    if (!book.hasBid()) {
                        log.info("📉 ARB CLOSED (gap={}) but no bid to sell into — holding {}",
                            String.format("%.3f", gap), openPos.getTicker());
                        return;
                    }
                    // Paper exit at the best bid minus the taker fee
                    double exitPrice = FeeModel.effectiveSellPrice(book.bestBid(), feeRate);
                    log.info("📉 ARB CLOSED (gap={}) — exiting {} x{} @ bid {} (net {})",
                        String.format("%.3f", gap), openPos.getTicker(), openPos.getSize(),
                        String.format("%.3f", book.bestBid()), String.format("%.4f", exitPrice));
                    // Feed real outcome back into WEKA before closing the position
                    double outcome = exitPrice > openPos.getEntryPrice() ? 1.0 : 0.0;
                    wekaService.recordTradeOutcome(tokenId, outcome);
                    double gapCloseRealizedPnL = (exitPrice - openPos.getEntryPrice()) * openPos.getSize();
                    performanceTracker.record(tokenId, gapCloseRealizedPnL, "WEATHER_ARB", false);
                    positionService.addTrade(tokenId, openPos.getTicker(), "SELL", openPos.getSize(), exitPrice, "WEATHER_ARB");
                    messagingTemplate.convertAndSend("/topic/events",
                        new SpreadEvent("TRADE", String.format("ARB CLOSED EXIT: gap=%.1f%% @ $%.3f", gap * 100, exitPrice), 0));
                    return;
                }

                // Kill switch: do not enter new positions
                if (riskManagementService.isKillSwitchActive()) {
                    log.warn("☠️ Kill switch active — skipping weather arb entry");
                    return;
                }

                // AI ENSEMBLE CONSENSUS — real NOAA features instead of hardcoded placeholders
                double normalizedTemp = Math.max(0.0, Math.min(1.0, (tempC + 20.0) / 60.0));
                double[] features = new double[]{noaaProb, normalizedTemp, humidity, solarMultiplier};

                double consensus = wekaService.getConsensusScore("Weather", features);

                // --- 3. Signal CV gate: skip if WEKA and NOAA disagree too much (CV > 0.3)
                // Bypass during WEKA bootstrap (< 5 real samples) — returning 0.5 is
                // uncertainty, not disagreement; enforcing CV then blocks every trade.
                double signalCV = computeSignalCV(consensus, noaaProb);
                boolean wekaBootstrap = wekaService.getRealSampleCount("Weather") < 5;
                if (!wekaBootstrap && signalCV > 0.3) {
                    log.warn("⚠️ Signal CV={:.2f} > 0.30 — WEKA={:.2f} vs NOAA={:.2f} disagree, skipping",
                        signalCV, consensus, noaaProb);
                    return;
                }
                if (wekaBootstrap) {
                    log.debug("🌱 WEKA bootstrap mode — CV gate bypassed (CV={:.2f})", signalCV);
                }

                // Confidence (used for Claude audit gate threshold only)
                double gapBonus = Math.min(1.0, Math.max(0.0, (gap - 0.16) / 0.34));
                double finalConfidence = (consensus * 0.8) + (gapBonus * 0.2);
                currentConfidence = finalConfidence;

                boolean isSpring = wyckoffService.detectSpring(priceBuffers.getOrDefault(tokenId, new ArrayList<>()));
                log.info("Weather Arb Brain: WEKA={}, NOAA={:.2f}, CV={:.2f}, netEV={:.3f}, Confidence={}",
                    String.format("%.2f", consensus), noaaProb, signalCV, netEV, String.format("%.2f", finalConfidence));

                {   // scope block
                    double sentiment = 0.5; // kept for Claude audit call signature only

                    // Entry gate: positive net EV (replaces raw gap >= 0.16) + confidence + no false breakdown
                    if (netEV > 0.0 && !isSpring && finalConfidence > 0.6) {
                        // --- 4. Empirical Kelly sizing: f* × (1 - CV) × weather.kelly-fraction, capped
                        double bankroll = positionService.getBankroll();
                        double kellySize = computeEmpiricalKelly(noaaProb, entryCost, signalCV, bankroll);
                        // Paper fill at the best ask plus taker fee, no more shares than the ask shows
                        double tradePrice = entryCost;
                        int qty = tradePrice > 0
                            ? (int) Math.min(Math.floor(kellySize / tradePrice), Math.floor(book.askSize()))
                            : 0;

                        log.info("📐 Empirical Kelly: f*×(1-CV={})×{} → size=${} qty={}",
                            String.format("%.2f", signalCV), weatherKellyFraction, String.format("%.3f", kellySize), qty);

                        // Position cap: don't pile into the same token beyond 25% of bankroll
                        if (qty <= 0 || riskManagementService.isPositionCapReached(tokenId, kellySize)) {
                            log.warn("⚠️ POSITION CAP reached for {} — skipping entry", tokenId);
                            messagingTemplate.convertAndSend("/topic/events",
                                new SpreadEvent("SKIPPED", "POSITION CAP: max exposure reached", 0));
                            return;
                        }

                        if (finalConfidence >= 0.85) {
                            claudeAnalysisService.auditTrade(solarMultiplier, consensus, sentiment,
                                                             "BUY", kellySize, finalConfidence, gap,
                                                             noaaProb, marketProb)
                                .subscribe(auditResult -> {
                                    boolean auditPass = (boolean) auditResult.get("auditPass");
                                    currentAuditNote = (String) auditResult.get("note");

                                    if (auditPass) {
                                        log.info("🔥 ENSEMBLE APPROVED: Confidence={}, netEV={:.3f}, Sizing: ${}",
                                            String.format("%.2f", finalConfidence), netEV, String.format("%.2f", kellySize));
                                        messagingTemplate.convertAndSend("/topic/events",
                                            new SpreadEvent("AUDIT_PASS", currentAuditNote.replace("AI AUDITED: ", ""), (int)(finalConfidence*100)));
                                        wekaService.recordEntry(tokenId, features);
                                        positionService.addTrade(tokenId, marketTicker, "BUY", qty, tradePrice, "WEATHER_ARB");
                                        messagingTemplate.convertAndSend("/topic/events",
                                            new SpreadEvent("TRADE", "EXECUTED (" + (int)(finalConfidence*100) + "% AI CONF)", (int)(gap*100)));
                                    } else {
                                        log.warn("🛑 CLAUDE VETO: {}", currentAuditNote);
                                        messagingTemplate.convertAndSend("/topic/events",
                                            new SpreadEvent("AUDIT_VETO", "CLAUDE VETO: " + currentAuditNote.replace("AI AUDITED: ", "").replace("AUDIT BLOCKED ", ""), 0));
                                    }
                                }, error -> log.error("Error in auditTrade: {}", error.getMessage()));
                        } else {
                            log.info("🔥 ENSEMBLE APPROVED: Confidence={}, netEV={:.3f}, Sizing: ${}",
                                String.format("%.2f", finalConfidence), netEV, String.format("%.2f", kellySize));
                            wekaService.recordEntry(tokenId, features);
                            positionService.addTrade(tokenId, marketTicker, "BUY", qty, tradePrice, "WEATHER_ARB");
                            messagingTemplate.convertAndSend("/topic/events",
                                new SpreadEvent("TRADE", "ENSEMBLE APPROVED (" + (int)(finalConfidence*100) + "% AI CONF)", (int)(gap*100)));
                        }
                    }
                }   // end scope block
            }, error -> log.error("Error in executeWeatherArb: {}", error.getMessage()));
    }

    /** Round-robin cursor so each 15s cycle checks the next scanner market's order books. */
    private int pureArbCursor = 0;

    /**
     * Pure structural arbitrage across the scanner's markets. Each cycle checks one market's
     * live YES and NO order books through {@link GabagoolService#tryEnterPair}, which only
     * enters when buying equal shares at the best asks locks in a profit after taker fees.
     * Going through GabagoolService also stops this engine and the Gabagool scanner from
     * entering the same market twice.
     */
    @Scheduled(fixedRate = 15000)
    public void executePureArb() {
        if (riskManagementService.isKillSwitchActive()) return;
        List<MarketScannerService.ScannedMarket> markets = marketScanner.getActiveMarkets().stream()
            .filter(m -> m.noTokenId() != null && !m.noTokenId().isEmpty())
            .toList();
        if (markets.isEmpty()) return;
        if (!pureArbRunning.compareAndSet(false, true)) return;

        MarketScannerService.ScannedMarket market = markets.get(Math.floorMod(pureArbCursor++, markets.size()));
        String ticker = market.question().length() > 35
            ? market.question().substring(0, 32) + "..."
            : market.question();
        double budget = Math.min(positionService.getBankroll() * 0.06, 3.00); // both legs together

        gabagoolService.tryEnterPair(market.tokenId(), market.noTokenId(), market.question(), budget, "STRUCTURAL_ARB")
            .doFinally(signal -> pureArbRunning.set(false))
            .subscribe(pair -> {
                int gapPts = (int) Math.round(pair.getPerContractProfit() * 100);
                messagingTemplate.convertAndSend("/topic/events",
                    new SpreadEvent("WEATHER_ARB",
                        String.format("PURE ARB: +%dpt locked, %d shares/leg — %s", gapPts, pair.getShares(), ticker), gapPts));
            }, error -> log.error("Error checking pure arb {}: {}", ticker, error.getMessage()));
    }

    @lombok.Data
    public static class AiInsightEvent {
        private int confidence;
        private double sentiment;
        private double rsi;
        private String macd;
        private String timestamp = java.time.LocalTime.now().toString();
    }

    public double getCurrentConfidence() { return currentConfidence; }
    public String getCurrentAuditNote() { return currentAuditNote; }
    public double getSentimentScore() { return sentimentScore; }
    public double getSolarMultiplier() { return solarMultiplier; }

    @Scheduled(fixedRate = 5000)
    public void broadcastAiInsights() {
        if (!aiInsightsRunning.compareAndSet(false, true)) return;
        weatherService.getCurrentConditions()
            .doFinally(signal -> aiInsightsRunning.set(false))
            .subscribe(noaa -> {
            double normalizedTemp = Math.max(0.0, Math.min(1.0, (noaa[1] + 20.0) / 60.0));
            double[] features = new double[]{noaa[0], normalizedTemp, noaa[2], solarMultiplier};
            runAiInsightsBroadcast(features);
        }, err -> {
            // Fall back to neutral features if NOAA is unavailable
            runAiInsightsBroadcast(new double[]{0.5, 0.5, 0.5, solarMultiplier});
        });
    }

    private void runAiInsightsBroadcast(double[] features) {
        // Confidence mirrors the arb formula: WEKA physics 80%, no sentiment for weather
        double consensus = wekaService.getConsensusScore("Weather", features);
        this.currentConfidence = consensus;

        AiInsightEvent insight = new AiInsightEvent();
        insight.setConfidence((int)(consensus * 100));
        insight.setSentiment(0.5); // neutral placeholder — sentiment not used for weather arb

        String primary = marketScanner.getPrimaryTokenId();
        List<Double[]> history = priceBuffers.getOrDefault(primary != null ? primary : "", new ArrayList<>());
        if (!history.isEmpty()) {
            Map<String, Double> ta = taService.analyzeOrderDepth("Politics", history);
            insight.setRsi(ta.getOrDefault("RSI", 50.0));
            insight.setMacd(ta.getOrDefault("MACD", 0.0) > 0 ? "BULL" : "BEAR");
        }

        messagingTemplate.convertAndSend("/topic/ai-insights", insight);
    }

    private void addToBuffer(String tokenId, double price, double volume) {
        priceBuffers.computeIfAbsent(tokenId, k -> Collections.synchronizedList(new ArrayList<>()));
        List<Double[]> buffer = priceBuffers.get(tokenId);
        buffer.add(new Double[]{price, volume});
        if (buffer.size() > BUFFER_SIZE) buffer.remove(0);
    }
}
