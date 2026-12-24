package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SimulatedPnlTest {

    @Test
    void mmPaperFillsAreKeptOutOfRealPnlBankrollAndEquity() {
        // Dec 16: 316/316 MM sim wins (+$0.63) looked like a winning streak.
        PositionService p = new PositionService();
        p.addTrade("T", "Will X win?", "BUY", 5, 0.40);   // MARKET_MAKING by default
        assertEquals(PositionService.INITIAL_BANKROLL, p.getBankroll(), 1e-9, "open sim position held at cost");
        p.addTrade("T", "Will X win?", "SELL", 5, 0.42);

        assertEquals(0.10, p.getSimulatedProfit(), 1e-9);
        assertEquals(0.0, p.getTotalProfit(), 1e-9);
        assertEquals(0.0, p.getGrossWins(), 1e-9);
        assertEquals(PositionService.INITIAL_BANKROLL, p.getBankroll(), 1e-9);
        assertEquals(PositionService.INITIAL_BANKROLL, p.getEquity(), 1e-9);
        assertEquals(PositionService.INITIAL_BANKROLL + 0.10, p.getRawBankroll(), 1e-9);
    }

    @Test
    void realStrategiesStillMoveRealPnl() {
        PositionService p = new PositionService();
        p.addTrade("UP", "BTC 5m Up", "BUY", 5, 0.40, BtcFairValueStrategy.POSITION_TAG);
        p.addTrade("UP", "BTC 5m Up", "SELL", 5, 0.0, BtcFairValueStrategy.POSITION_TAG);
        assertEquals(-2.0, p.getTotalProfit(), 1e-9);
        assertEquals(PositionService.INITIAL_BANKROLL - 2.0, p.getBankroll(), 1e-9);
        assertEquals(0.0, p.getSimulatedProfit(), 1e-9);
    }

    @Test
    void simGainsCannotHoldOffTheKillSwitch() {
        PositionService p = new PositionService(16.69);
        for (int i = 0; i < 100; i++) {
            p.addTrade("M", "MM", "BUY", 5, 0.40);
            p.addTrade("M", "MM", "SELL", 5, 0.50);           // +$50 of fake MM profit
        }
        p.addTrade("B", "BTC", "BUY", 20, 0.40, BtcFairValueStrategy.POSITION_TAG);
        p.addTrade("B", "BTC", "SELL", 20, 0.0, BtcFairValueStrategy.POSITION_TAG); // −$8 real
        assertTrue(p.isKillSwitchActive(), "16.69 − 8 = 8.69 < 10.01 despite the MM sim gains");
    }
}
