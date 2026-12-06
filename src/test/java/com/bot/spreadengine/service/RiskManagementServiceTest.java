package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RiskManagementServiceTest {

    private static PositionService.Position pos(String strategy) {
        PositionService.Position p = new PositionService.Position();
        p.setStrategy(strategy);
        return p;
    }

    @Test
    void pairLegsAreExemptFromPerTokenStops() {
        assertTrue(RiskManagementService.isPairLeg(pos("GABAGOOL")));
        assertTrue(RiskManagementService.isPairLeg(pos("STRUCTURAL_ARB")));
        assertFalse(RiskManagementService.isPairLeg(pos("WEATHER_ARB")));
        assertFalse(RiskManagementService.isPairLeg(pos("MARKET_MAKING")));
        assertFalse(RiskManagementService.isPairLeg(pos(null)));
    }
}
