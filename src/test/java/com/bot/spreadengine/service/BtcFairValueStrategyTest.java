package com.bot.spreadengine.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import reactor.core.publisher.Mono;
import java.util.Map;

class BtcFairValueStrategyTest {

    private static final double EPS = 1e-9;
    /** Small enough that the exposure and risk caps bind on a single 5-share order. */
    private static final double SMALL_BANKROLL = 16.69;

    private PositionService positions;
    private EdgeTracker edge;
    private BtcFairValueStrategy strategy;
    private PolymarketService polymarket;
    private BtcFairValueStrategy.Window w;
    private Instant now;

    @BeforeEach
    void setUp() {
        positions = new PositionService(SMALL_BANKROLL);
        edge = new EdgeTracker(100, 2.0, "");
        positions.setEdgeTracker(edge);
        polymarket = mock(PolymarketService.class);
        strategy = strategyOn(positions);

        now = Instant.parse("2026-12-06T00:01:00Z");
        Instant start = Instant.parse("2026-12-06T00:00:00Z");
        w = new BtcFairValueStrategy.Window(new BtcUpDownMarket("btc-updown-5m-x", 5, start, start.plusSeconds(300),
            "UP", "DOWN", 0.01, 5));
        w.strike = 100_000;
        w.strikeSource = "coinbase";
    }

    private BtcFairValueStrategy strategyOn(PositionService positions) {
        BtcFairValueStrategy strategy = new BtcFairValueStrategy(
            new BtcPriceFeed(WebClient.builder(), ""), polymarket, positions, edge,
            new PerformanceTracker(), new FeeModel(), mock(SimpMessagingTemplate.class));
        strategy.halfSpread = 0.02;
        strategy.takeBuffer = 0.01;
        strategy.kellyFraction = 0.25;
        strategy.maxOrderUsd = 5.0;
        strategy.maxWindowExposurePct = 0.25;
        strategy.stopQuotingSeconds = 15;
        strategy.paperRoundUpToMin = true;
        strategy.noTakeOpenSeconds = 45;
        strategy.minBuyPrice = 0.03;
        strategy.maxTotalExposurePct = 0.40;
        strategy.maxMarketGap = 0; // off unless a test turns it on
        return strategy;
    }

    private static OrderBookTop book(double bid, double ask) {
        return new OrderBookTop(bid, 100, ask, 100);
    }

    @Test
    void restsMakerQuoteAroundFair() {
        strategy.onBook(w, book(0.40, 0.70), 0.55, 0.5, now);
        assertEquals(0.53, w.resting.bid(), EPS);
        assertEquals(0.57, w.resting.ask(), EPS);
        assertEquals(5, w.bidQty);
        assertEquals(5, w.askQty);
        assertTrue(w.fills.isEmpty(), "resting quotes are not fills");
        assertTrue(positions.getPositions().isEmpty());
    }

    @Test
    void makerFillsOnlyWhenBookTradesThroughThenSettlesIntoEdgeTracker() {
        strategy.onBook(w, book(0.40, 0.70), 0.55, 0.5, now);
        // Offer arrives AT our bid: we would be queued, no fill
        strategy.onBook(w, book(0.40, 0.53), 0.50, 0.5, now.plusSeconds(1));
        assertTrue(w.fills.isEmpty());

        strategy.onBook(w, book(0.40, 0.70), 0.55, 0.5, now.plusSeconds(2));
        strategy.onBook(w, book(0.40, 0.52), 0.50, 0.5, now.plusSeconds(3));
        assertEquals(1, w.fills.size());
        BtcFairValueStrategy.Fill f = w.fills.get(0);
        assertTrue(f.up() && f.maker());
        assertEquals(5, f.qty());
        assertEquals(0.53, f.price(), EPS);
        assertEquals(0.0, f.fee(), EPS, "makers pay no fee");
        assertEquals(SMALL_BANKROLL - 2.65, positions.getBankroll(), 1e-9);

        strategy.settle(w, true);
        assertTrue(w.settled);
        assertEquals(1, edge.edgeStats(BtcFairValueStrategy.MAKER_TAG).n());
        assertEquals(0.47, edge.getTrades().get(0).edge(), EPS);
        assertEquals(0, edge.edgeStats(BtcFairValueStrategy.POSITION_TAG).n(), "no double count via PositionService");
        assertTrue(positions.getPositions().isEmpty(), "position redeemed");
        assertEquals(SMALL_BANKROLL - 2.65 + 5.0, positions.getBankroll(), 1e-9);

        strategy.settle(w, true); // idempotent
        assertEquals(1, edge.getTrades().size());
    }

    @Test
    void askSideFillBuysDown() {
        strategy.onBook(w, book(0.40, 0.70), 0.55, 0.5, now);
        strategy.onBook(w, book(0.58, 0.70), 0.60, 0.5, now.plusSeconds(1)); // someone bids 0.58 > our 0.57 ask
        assertEquals(1, w.fills.size());
        BtcFairValueStrategy.Fill f = w.fills.get(0);
        assertFalse(f.up());
        assertEquals(0.43, f.price(), EPS, "Up ask 0.57 = Down bid 0.43");
        strategy.settle(w, false);
        assertEquals(0.57, edge.getTrades().get(0).edge(), EPS);
    }

    @Test
    void takesCheapOfferAfterFeeAndRecordsTakerEdge() {
        strategy.onBook(w, book(0.40, 0.60), 0.70, 0.5, now);
        assertEquals(1, w.fills.size());
        BtcFairValueStrategy.Fill f = w.fills.get(0);
        assertFalse(f.maker());
        assertTrue(f.up());
        assertEquals(0.60, f.price(), EPS);
        assertEquals(FeeModel.takerFee(5, 0.60, 0.07), f.fee(), EPS);
        assertFalse(w.resting.hasBid() || w.resting.hasAsk(), "no quotes in the cycle we took");

        strategy.settle(w, false);
        EdgeTracker.EdgeTrade t = edge.getTrades().get(0);
        assertEquals(BtcFairValueStrategy.TAKER_TAG, t.strategy());
        assertEquals(-(0.60 + 0.07 * 0.60 * 0.40), t.edge(), 1e-6);
    }

    @Test
    void doesNotTakeWhenFeeEatsTheGap() {
        // fair 0.53 vs ask 0.50: gap 3pt, fee 1.75pt, buffer 1pt → 0.25pt short
        strategy.onBook(w, book(0.40, 0.50), 0.525, 0.5, now);
        assertTrue(w.fills.isEmpty());
    }

    @Test
    void stopsQuotingNearTheEndButStillCountsFills() {
        strategy.onBook(w, book(0.40, 0.70), 0.55, 0.5, now);
        Instant late = w.market.end().minusSeconds(10);
        strategy.onBook(w, book(0.40, 0.52), 0.55, 0.5, late);
        assertEquals(1, w.fills.size(), "quote that was resting can still be hit");
        assertFalse(w.resting.hasBid() || w.resting.hasAsk(), "no new quotes inside the cutoff");
    }

    @Test
    void windowExposureCapLimitsFills() {
        // Bankroll $16.69 × 25% = $4.17 per window: one 5-share fill at 0.53 leaves $1.52,
        // too little for another 5-share order, so the next bid isn't posted.
        strategy.onBook(w, book(0.40, 0.70), 0.55, 0.5, now);
        strategy.onBook(w, book(0.40, 0.52), 0.55, 0.5, now.plusSeconds(1));
        assertEquals(1, w.fills.size());
        assertFalse(w.resting.hasBid());
    }

    @Test
    void settlesFromClosedGammaMarketAfterTheWindowEnds() {
        strategy.onBook(w, book(0.40, 0.60), 0.70, 0.5, now); // take Up
        assertEquals(1, w.fills.size());
        // Gamma answers [] for a closed market unless closed=true is asked for
        when(polymarket.fetchMarketBySlug("btc-updown-5m-x", true)).thenReturn(Mono.just(Map.of(
            "closed", true, "outcomes", "[\"Up\", \"Down\"]", "outcomePrices", "[\"1\", \"0\"]")));
        when(polymarket.fetchMarketBySlug("btc-updown-5m-x")).thenReturn(Mono.empty());

        strategy.settleIfDue(w, w.market.end().plusSeconds(30));

        assertTrue(w.settled);
        assertTrue(positions.getPositions().isEmpty(), "position redeemed");
        assertEquals(1, edge.edgeStats(BtcFairValueStrategy.TAKER_TAG).n());
    }

    @Test
    void killSwitchCountsOpenPositionsAtTheirMark() {
        // Spend 60% of cash on a position that is still worth what we paid: no real loss
        int qty = (int) Math.floor(SMALL_BANKROLL * 0.6 / 0.5);
        positions.addTrade("T", "t", "BUY", qty, 0.5, BtcFairValueStrategy.POSITION_TAG);
        assertTrue(positions.getBankroll() < SMALL_BANKROLL * 0.6);
        assertEquals(SMALL_BANKROLL, positions.getEquity(), 1e-9);
        assertFalse(positions.isKillSwitchActive());

        // The position collapses to near zero: that is a real 60% loss
        positions.updateMarkPrice("T", 0.0005);
        assertTrue(positions.isKillSwitchActive());
    }

    @Test
    void doesNotTakeRightAfterTheOpen() {
        // Dec 15: three takes at the open with fair 0.500 vs a 0.60 market, all lost
        Instant open = w.market.start().plusSeconds(5);
        strategy.onBook(w, book(0.58, 0.62), 0.50, 0.5, open); // Down ask 0.42 looks cheap vs 0.50
        assertTrue(w.fills.stream().noneMatch(f -> !f.maker()), "no taker fill at the open");
        strategy.onBook(w, book(0.58, 0.62), 0.50, 0.5, w.market.start().plusSeconds(45));
        assertEquals(1, w.fills.size(), "takes again once the open window has passed");
    }

    @Test
    void neverBuysBelowTheMinimumPrice() {
        // Up bid 0.995 → Down ask rounds to 0.01: fair 0.05 says cheap, but it is a lottery ticket
        strategy.onBook(w, new OrderBookTop(0.995, 100, 0.999, 100), 0.95, 0.5, now);
        assertTrue(w.fills.isEmpty());
        assertFalse(w.resting.hasAsk(), "no maker bid for Down under 3c either");
    }

    @Test
    void takesEachSideAtMostOncePerWindow() {
        strategy.maxWindowExposurePct = 1.0;
        strategy.maxTotalExposurePct = 1.0;
        strategy.onBook(w, book(0.40, 0.50), 0.70, 0.5, now);
        strategy.onBook(w, book(0.40, 0.45), 0.70, 0.5, now.plusSeconds(1));
        assertEquals(1, w.fills.stream().filter(f -> !f.maker() && f.up()).count(), "no averaging down");
    }

    @Test
    void totalExposureCapCoversOverlappingWindows() {
        // Another open window already holds $5: 40% of $16.69 equity = $6.68 leaves $1.68,
        // too little for a 5-share take at 0.60, so this window can't add to the pile.
        BtcFairValueStrategy.Window other = new BtcFairValueStrategy.Window(new BtcUpDownMarket("btc-updown-15m-x",
            15, w.market.start(), w.market.start().plusSeconds(900), "U15", "D15", 0.01, 5));
        other.openCost = 5.0;
        strategy.windowsForTest().put("btc-updown-15m-x", other);
        strategy.onBook(w, book(0.40, 0.60), 0.70, 0.5, now);
        assertTrue(w.fills.isEmpty());
    }

    @Test
    void skipsOrdersWhenTheFiveShareMinimumExceedsTheRiskCap() {
        // $16.69 equity × 2% = $0.33; 5 shares at 0.53 = $2.65, so no quote instead of a round-up
        strategy.maxRiskPerTradePct = 0.02;
        strategy.onBook(w, book(0.40, 0.70), 0.55, 0.5, now);
        assertEquals(0, w.bidQty);
        assertEquals(0, w.askQty);
        assertFalse(w.resting.hasBid());
        assertFalse(w.resting.hasAsk());
        // A take that would need 5 shares is skipped too
        strategy.onBook(w, book(0.40, 0.45), 0.60, 0.5, now.plusSeconds(1));
        assertTrue(w.fills.isEmpty());
    }

    @Test
    void quotesTheMinimumOnceItFitsUnderTheRiskCap() {
        strategy.maxRiskPerTradePct = 0.16; // 16.69 × 0.16 = $2.67 ≥ 5 × 0.53
        strategy.onBook(w, book(0.40, 0.70), 0.55, 0.5, now);
        assertEquals(5, w.bidQty);
    }

    @Test
    void standsAsideWhenFairIsFarFromTheMarket() {
        // Dec 16 20:24: Up ask 0.04 with fair 0.991, settled Down. Gap ~0.95 -> no take, no quote.
        strategy.maxMarketGap = 0.15;
        strategy.maxWindowExposurePct = 1.0;
        strategy.maxTotalExposurePct = 1.0;
        strategy.onBook(w, book(0.03, 0.04), 0.991, 0.5, now);
        assertTrue(w.fills.isEmpty());
        assertFalse(w.resting.hasBid());
        assertFalse(w.resting.hasAsk());
    }

    @Test
    void stillTakesWhenTheGapIsInsideTheLimit() {
        strategy.maxMarketGap = 0.15;
        strategy.maxWindowExposurePct = 1.0;
        strategy.maxTotalExposurePct = 1.0;
        strategy.onBook(w, book(0.48, 0.50), 0.60, 0.5, now); // mid 0.49, gap 0.11
        assertEquals(1, w.fills.stream().filter(f -> !f.maker() && f.up()).count());
    }

    @Test
    void startingBankrollAffordsTheFiveShareMinimumAtAnyPriceUnderTheTwoPercentCap() {
        // On $16.69 the 2% cap was $0.33, so 5 shares only fit up to ~0.066, below the 0.10 minimum price:
        // BTC could never trade. Same caps as application.yml, on the real starting bankroll.
        PositionService start = new PositionService();
        BtcFairValueStrategy s = strategyOn(start);
        s.minBuyPrice = 0.10;
        s.maxMarketGap = 0.15;
        s.maxRiskPerTradePct = 0.02;
        double cap = start.getEquity() * 0.02;
        for (double fair : new double[]{0.14, 0.30, 0.50, 0.70, 0.86}) {
            BtcFairValueStrategy.Window win = new BtcFairValueStrategy.Window(w.market);
            s.onBook(win, book(fair - 0.05, fair + 0.05), fair, 0.5, now);
            assertTrue(win.bidQty >= 5, "Up bid at fair " + fair);
            assertTrue(win.askQty >= 5, "Down bid at fair " + fair);
            assertTrue(win.bidQty * win.resting.bid() <= cap + EPS, "Up order over the 2% cap at fair " + fair);
            assertTrue(win.askQty * win.resting.downBid() <= cap + EPS, "Down order over the 2% cap at fair " + fair);
        }
    }

    @Test
    void killSwitchTripsFortyPercentBelowTheStartingBankroll() {
        PositionService p = new PositionService();
        assertEquals(250.0, p.getBankroll(), EPS);
        p.addTrade("T", "t", "BUY", 198, 0.5, BtcFairValueStrategy.POSITION_TAG);
        p.addTrade("T", "t", "SELL", 198, 0.0, BtcFairValueStrategy.POSITION_TAG); // −$99 → $151
        assertFalse(p.isKillSwitchActive());
        p.addTrade("T", "t", "BUY", 4, 0.5, BtcFairValueStrategy.POSITION_TAG);
        p.addTrade("T", "t", "SELL", 4, 0.0, BtcFairValueStrategy.POSITION_TAG);   // −$2 → $149
        assertTrue(p.isKillSwitchActive());
    }

    @Test
    void stackedOrdersInOneWindowStayUnderFivePercentOfTheBankroll() {
        // Dec 25: the 2% cap is per order, and quotes refill as the price falls, so 9 orders put $40
        // into one window in 45 seconds. Uses the window cap from application.yml.
        var yaml = new org.springframework.beans.factory.config.YamlPropertiesFactoryBean();
        yaml.setResources(new org.springframework.core.io.ClassPathResource("application.yml"));
        PositionService start = new PositionService();
        BtcFairValueStrategy s = strategyOn(start);
        s.maxRiskPerTradePct = 0.02;
        s.maxWindowExposurePct = Double.parseDouble(yaml.getObject().getProperty("btc-fv.max-window-exposure-pct"));
        for (int i = 0; i < 15; i++) {
            double fair = 0.60 - i * 0.03; // each new ask trades through the bid left by the cycle before
            s.onBook(w, book(fair - 0.10, fair + 0.005), fair, 0.5, now.plusSeconds(i));
        }
        assertTrue(w.fills.size() >= 2, "orders still stack up to the cap");
        assertTrue(w.cost() <= 0.05 * 250 + EPS, "window cost " + w.cost());
    }
}
