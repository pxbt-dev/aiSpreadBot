package com.bot.spreadengine.service;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Service
public class PositionService {

    private final Map<String, Position> openPositions = new ConcurrentHashMap<>();
    private final java.util.List<TradeRecord> tradeHistory = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
    /**
     * Paper starting cash; every deploy starts here again. At the 2% per-trade cap (risk.max-risk-per-trade-pct)
     * it allows $5 an order, enough for Polymarket's 5-share minimum at any price. Not a real wallet balance:
     * set it to one before ever trading live, because order sizes and the kill switch are based on it.
     */
    public static final double INITIAL_BANKROLL = 250.00;
    // Kill switch trips when bankroll drops 40% below starting value
    public static final double KILL_SWITCH_DRAWDOWN_PCT = 0.40;

    private final double startingBankroll;
    private double bankroll;
    private double totalProfit = 0.0;
    private double grossWins = 0.0;
    private double grossLosses = 0.0;
    private double totalVolume = 0.0;
    private int totalTrades = 0;

    public PositionService() { this(INITIAL_BANKROLL); }

    /** For tests that need another bankroll size. */
    PositionService(double startingBankroll) {
        this.startingBankroll = startingBankroll;
        this.bankroll = startingBankroll;
    }

    /**
     * Strategies whose fills are simulated (MM paper fills at mid ± 0.001, which can't lose).
     * Their realised P&L is kept apart and they don't move bankroll, equity or the kill switch.
     */
    public static final java.util.Set<String> SIMULATED_STRATEGIES = java.util.Set.of("MARKET_MAKING");
    private double simulatedProfit = 0.0;

    public static boolean isSimulated(String strategy) {
        return strategy == null || SIMULATED_STRATEGIES.contains(strategy);
    }

    /** Optional so PositionService can still be built with {@code new} in tests. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private EdgeTracker edgeTracker;

    void setEdgeTracker(EdgeTracker edgeTracker) { this.edgeTracker = edgeTracker; }

    /** Optional for the same reason. Every realised close is reported here for the dashboard. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PerformanceTracker performanceTracker;

    void setPerformanceTracker(PerformanceTracker performanceTracker) { this.performanceTracker = performanceTracker; }

    @Data
    public static class Position {
        private String tokenId;
        private String ticker;
        private String side;
        private int size;
        private double entryPrice;
        private double lastPrice;
        private double pnl;
        private String strategy = "MARKET_MAKING";
    }

    @Data
    @lombok.AllArgsConstructor
    public static class TradeRecord {
        private String timestamp;
        private String asset;
        private String side;
        private int qty;
        private double price;
        private double realizedPnL;
        private String strategy;
    }

    public synchronized void addTrade(String tokenId, String ticker, String side, int qty, double fillPrice) {
        addTrade(tokenId, ticker, side, qty, fillPrice, "MARKET_MAKING");
    }

    public synchronized void addTrade(String tokenId, String ticker, String side, int qty, double fillPrice, String strategy) {
        Position pos = openPositions.getOrDefault(tokenId, new Position());
        pos.setTokenId(tokenId);
        pos.setTicker(ticker);
        // Set strategy only when opening a new position
        if (pos.getSize() == 0) pos.setStrategy(strategy);
        
        int oldSize = pos.getSize();
        double oldEntry = pos.getEntryPrice();
        boolean isBuy = side.equalsIgnoreCase("BUY") || side.equalsIgnoreCase("BID");
        
        double realizedTradePnL = 0.0;

        // Convert quantity to signed: BUY is positive, SELL is negative
        int tradeQty = isBuy ? qty : -qty;
        int newSize = oldSize + tradeQty;
        
        // Handle Bankroll and Realized Profit
        double tradeValue = qty * fillPrice;
        totalVolume += tradeValue;
        boolean wasShort = "SELL".equalsIgnoreCase(pos.getSide());
        if (isBuy) {
            bankroll -= tradeValue;
            // Realized profit logic (if we were short)
            if (oldSize > 0 && wasShort) {
                int closingQty = Math.min(qty, oldSize);
                realizedTradePnL = closingQty * (oldEntry - fillPrice);
                bookRealized(pos.getStrategy(), realizedTradePnL);
                log.info("💰 REALIZED PROFIT (SHORT COVER): ${} on {}",
                    String.format("%.4f", realizedTradePnL), ticker);
                // Short: "paid" is the buy-back price, "received" the original sale price
                recordEdge(pos.getStrategy(), tokenId, closingQty, fillPrice, oldEntry, false);
                recordPerformance(pos.getStrategy(), tokenId, ticker, realizedTradePnL);
            }
        } else {
            bankroll += tradeValue;
            // Realized profit logic (if we were long)
            if (oldSize > 0 && !wasShort) {
                int closingQty = Math.min(qty, oldSize);
                realizedTradePnL = closingQty * (fillPrice - oldEntry);
                bookRealized(pos.getStrategy(), realizedTradePnL);
                log.info("💰 REALIZED PROFIT: ${} on {} (Price: {}, Entry: {})",
                    String.format("%.4f", realizedTradePnL), ticker, fillPrice, oldEntry);
                recordEdge(pos.getStrategy(), tokenId, closingQty, oldEntry, fillPrice, true);
                recordPerformance(pos.getStrategy(), tokenId, ticker, realizedTradePnL);
            }
        }
        
        tradeHistory.add(new TradeRecord(
            java.time.Instant.now().toString(),
            ticker,
            side.toUpperCase(),
            qty,
            fillPrice,
            realizedTradePnL,
            strategy
        ));
        if (tradeHistory.size() > 1000) tradeHistory.remove(0);

        totalTrades++;

        if (newSize == 0) {
            openPositions.remove(tokenId);
        } else {
            // Update Entry Price for the REMAINING or NEW position
            int signedOldSize = wasShort ? -oldSize : oldSize;
            boolean isAddingToPosition = (signedOldSize > 0 && isBuy) || (signedOldSize < 0 && !isBuy);
            boolean isSideFlip = (signedOldSize > 0 && newSize < 0) || (signedOldSize < 0 && newSize > 0);

            if (oldSize == 0 || isAddingToPosition) {
                // New position or adding to existing: weighted average cost basis
                double totalCost = Math.abs(oldSize * oldEntry) + tradeValue;
                pos.setEntryPrice(totalCost / Math.abs(newSize));
            } else if (isSideFlip) {
                // Flipped sides: entry is the new trade price
                pos.setEntryPrice(fillPrice);
            }
            // else: reducing position — keep entry price unchanged
            
            pos.setSize(Math.abs(newSize));
            pos.setSide(newSize > 0 ? "BUY" : "SELL");
            pos.setLastPrice(fillPrice);
            pos.setPnl((fillPrice - pos.getEntryPrice()) * newSize);
            openPositions.put(tokenId, pos);
        }
    }

    /**
     * Counts the close in the dashboard's per-strategy and per-market stats. Pair legs are skipped:
     * GabagoolService records each pair once, at settlement, so a pair isn't a win plus a loss.
     * Simulated strategies are skipped too: their results mean nothing.
     */
    private void recordPerformance(String strategy, String tokenId, String ticker, double pnl) {
        if (performanceTracker == null || isSimulated(strategy)) return;
        if (strategy != null && GabagoolService.PAIR_STRATEGIES.contains(strategy)) return;
        performanceTracker.record(tokenId, ticker, pnl, strategy, false);
    }

    /**
     * Logs the closed trade's edge. Pair legs are skipped: a single leg's result is meaningless
     * on its own, so GabagoolService logs each pair as one trade when it settles. Simulated
     * strategies are skipped too, so fake fills can't look like an edge or unlock the live gate.
     */
    private void recordEdge(String strategy, String tokenId, int qty, double paid, double received, boolean isLong) {
        if (edgeTracker == null || qty <= 0 || isSimulated(strategy)) return;
        if (strategy != null && GabagoolService.PAIR_STRATEGIES.contains(strategy)) return;
        // BTC fair-value fills are logged per fill (maker vs taker) by BtcFairValueStrategy.
        if (BtcFairValueStrategy.POSITION_TAG.equals(strategy)) return;
        if (isLong) edgeTracker.recordClose(strategy, tokenId, qty, paid, received);
        else edgeTracker.recordClose(strategy, tokenId, qty, paid, received, Double.NaN);
    }

    public void updateMarkPrice(String tokenId, double mid) {
        if (edgeTracker != null) edgeTracker.observeMark(tokenId, mid);
        Position pos = openPositions.get(tokenId);
        if (pos != null) {
            pos.setLastPrice(mid);
            boolean isShort = "SELL".equalsIgnoreCase(pos.getSide());
            double pnl = isShort
                ? (pos.getEntryPrice() - mid) * pos.getSize()
                : (mid - pos.getEntryPrice()) * pos.getSize();
            pos.setPnl(pnl);
        }
    }

    public java.util.List<Position> getPositions() {
        return new java.util.ArrayList<>(openPositions.values());
    }

    /**
     * Cash as if the simulated strategies had never traded: their realised P&L is taken back out
     * and the cash tied up in (or received for) their open positions is put back. So MM paper
     * fills can't prop up sizing, equity or the kill switch.
     */
    public synchronized double getBankroll() {
        double simCost = 0.0;
        for (Position p : openPositions.values()) {
            if (!isSimulated(p.getStrategy())) continue;
            double cost = p.getSize() * p.getEntryPrice();
            simCost += "SELL".equalsIgnoreCase(p.getSide()) ? -cost : cost;
        }
        return bankroll - simulatedProfit + simCost;
    }

    /** Raw cash including simulated fills. */
    public synchronized double getRawBankroll() { return bankroll; }
    private void bookRealized(String strategy, double pnl) {
        if (isSimulated(strategy)) { simulatedProfit += pnl; return; }
        totalProfit += pnl;
        if (pnl >= 0) grossWins += pnl;
        else grossLosses += pnl;
    }

    /** Realised P&L of real (non-simulated) strategies. */
    public double getTotalProfit() { return totalProfit; }
    /** Realised P&L of simulated MM fills, kept out of every real total and not shown. */
    public double getSimulatedProfit() { return simulatedProfit; }
    public double getGrossWins() { return grossWins; }
    public double getGrossLosses() { return grossLosses; }
    public double getTotalVolume() { return totalVolume; }
    public int getTotalTrades() { return totalTrades; }
    public java.util.List<TradeRecord> getTradeHistory() {
        return new java.util.ArrayList<>(tradeHistory);
    }

    /**
     * Cash plus open positions at their last mark (longs add size × mark, shorts owe it).
     * Cash alone drops by the full cost of every open buy, so a few held-to-resolution
     * positions looked like a 40% loss and tripped the kill switch.
     */
    public synchronized double getEquity() {
        double marked = 0.0;
        for (Position p : openPositions.values()) {
            if (isSimulated(p.getStrategy())) continue; // simulated positions are held at cost, see getBankroll
            double value = p.getSize() * p.getLastPrice();
            marked += "SELL".equalsIgnoreCase(p.getSide()) ? -value : value;
        }
        return getBankroll() + marked;
    }

    public boolean isKillSwitchActive() {
        return getEquity() < startingBankroll * (1.0 - KILL_SWITCH_DRAWDOWN_PCT);
    }

    public Map<String, Position> getPositionMap() { return openPositions; }
    public void resetSession() {
        openPositions.clear();
        this.simulatedProfit = 0.0;
        tradeHistory.clear();
        this.totalProfit = 0.0;
        this.grossWins = 0.0;
        this.grossLosses = 0.0;
        this.totalVolume = 0.0;
        this.totalTrades = 0;
        this.bankroll = startingBankroll;
        log.info("🧹 Session Reset: Clean Slate Initialized.");
    }
}
