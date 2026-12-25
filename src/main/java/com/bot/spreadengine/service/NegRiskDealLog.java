package com.bot.spreadengine.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.*;

/**
 * Every basket that cost less than its payout when {@link NegRiskArbService} read the live books,
 * bought or not, so the strategy can be judged on what was really on offer.
 *
 * <p>Each sighting is a JSON line in {@code neg-risk-arb.deal-log-path}, replayed on startup, so the
 * record survives a redeploy when that path is on the data volume. Sightings of the same basket
 * less than {@link #GAP_MS} apart are one deal.
 */
@Service
@Slf4j
public class NegRiskDealLog {

    /** A basket unseen for longer than this and then seen again is a new deal. */
    static final long GAP_MS = 30 * 60_000L;
    /** An unchanged deal is written this often, well inside the gap so a restart doesn't split it. */
    static final long REWRITE_MS = 10 * 60_000L;
    private static final int LISTED = 100;

    /**
     * One live look at a deal.
     *
     * @param maxShares    shares per outcome on offer at these prices (thinnest outcome), whatever the paper budget
     * @param minShares    exchange minimum order, shares per outcome
     * @param daysToPayout days until the event's end date; null when it has none
     * @param takeable     enough profit, enough shares and soon enough to be worth buying, budget aside
     * @param decision     what the bot did, or why it didn't buy
     */
    public record Sighting(long ts, String eventId, String title, String side, int legs, double costPerUnit,
                           double payoutPerUnit, double profitPerUnit, int maxShares, double minShares,
                           String paysOutAt, Double daysToPayout, boolean takeable, String decision) {
        double profitOnOffer() { return profitPerUnit * maxShares; }
        double cashNeeded()    { return costPerUnit * maxShares; }
    }

    /** Consecutive sightings of one basket. */
    public static final class Deal {
        private final Sighting first;
        private Sighting firstTakeable, last, lastWritten;
        private int sightings;
        private double best = Double.NEGATIVE_INFINITY;
        private boolean bought;

        private Deal(Sighting s) { first = s; }

        private void add(Sighting s) {
            last = s;
            sightings++;
            best = Math.max(best, s.profitPerUnit());
            if (firstTakeable == null && s.takeable()) firstTakeable = s;
            if (NegRiskArbService.BOUGHT.equals(s.decision())) bought = true;
        }

        public Sighting first() { return first; }
        public Sighting last() { return last; }
        public int sightings() { return sightings; }
        public double bestProfitPerUnit() { return best; }
        public boolean bought() { return bought; }
    }

    private final String logPath;
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<Deal> deals = new ArrayList<>();
    private final Map<String, Deal> latest = new HashMap<>();

    public NegRiskDealLog(@Value("${neg-risk-arb.deal-log-path:data/neg-risk-deals.jsonl}") String logPath) {
        this.logPath = logPath;
    }

    @PostConstruct
    synchronized void load() {
        if (logPath.isBlank() || !Files.exists(Path.of(logPath))) return;
        Path p = Path.of(logPath);
        try {
            String text = Files.readString(p, StandardCharsets.UTF_8);
            for (String line : text.split("\n")) {
                if (line.isBlank()) continue;
                try {
                    Sighting s = mapper.readValue(line, Sighting.class);
                    apply(s).lastWritten = s;
                } catch (IOException e) {
                    log.warn("🧺 Skipping bad deal line: {}", e.getMessage());
                }
            }
            // A write cut short by a restart leaves half a line; don't glue the next one to it.
            if (!text.isEmpty() && !text.endsWith("\n")) Files.writeString(p, "\n", StandardOpenOption.APPEND);
            log.info("🧺 Reloaded {} basket deals from {}", deals.size(), logPath);
        } catch (IOException e) {
            log.warn("🧺 Could not read {}: {}", logPath, e.getMessage());
        }
    }

    public synchronized void record(Sighting s) {
        Deal d = apply(s);
        if (d.lastWritten == null || changed(d.lastWritten, s) || s.ts() - d.lastWritten.ts() >= REWRITE_MS) {
            append(s);
            d.lastWritten = s;
        }
    }

    private Deal apply(Sighting s) {
        String key = s.eventId() + "|" + s.side();
        Deal d = latest.get(key);
        if (d == null || s.ts() - d.last.ts() > GAP_MS) {
            d = new Deal(s);
            deals.add(d);
            latest.put(key, d);
        }
        d.add(s);
        return d;
    }

    private static boolean changed(Sighting a, Sighting b) {
        return a.maxShares() != b.maxShares() || Math.abs(a.profitPerUnit() - b.profitPerUnit()) > 1e-6
            || a.takeable() != b.takeable() || !a.decision().equals(b.decision());
    }

    private void append(Sighting s) {
        if (logPath.isBlank()) return;
        try {
            Path p = Path.of(logPath);
            if (p.getParent() != null) Files.createDirectories(p.getParent());
            Files.writeString(p, mapper.writeValueAsString(s) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            log.warn("🧺 Could not append to {}: {}", logPath, e.getMessage());
        }
    }

    public synchronized List<Deal> deals() { return List.copyOf(deals); }

    /**
     * Totals plus the newest deals, for GET /api/neg-risk-arb/deals. The takeable totals price each
     * deal once, at its first takeable sighting, for every share on offer at the best asks. They
     * assume every outcome fills at the price seen and that the cash is available.
     */
    public synchronized Map<String, Object> summary() {
        List<Sighting> takeable = deals.stream().map(d -> d.firstTakeable).filter(Objects::nonNull).toList();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("firstDealAt", deals.isEmpty() ? null : Instant.ofEpochMilli(deals.get(0).first.ts()).toString());
        m.put("dealsSeen", deals.size());
        m.put("dealsTakeable", takeable.size());
        m.put("dealsBought", (int) deals.stream().filter(d -> d.bought).count());
        m.put("takeableProfitUsd", takeable.stream().mapToDouble(Sighting::profitOnOffer).sum());
        m.put("takeableCashNeededUsd", takeable.stream().mapToDouble(Sighting::cashNeeded).sum());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = deals.size() - 1; i >= 0 && rows.size() < LISTED; i--) rows.add(describe(deals.get(i)));
        m.put("deals", rows);
        return m;
    }

    private static Map<String, Object> describe(Deal d) {
        Sighting s = d.firstTakeable != null ? d.firstTakeable : d.first;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", s.title());
        m.put("eventId", s.eventId());
        m.put("side", s.side());
        m.put("legs", s.legs());
        m.put("firstSeen", Instant.ofEpochMilli(d.first.ts()).toString());
        m.put("lastSeen", Instant.ofEpochMilli(d.last.ts()).toString());
        m.put("costPerUnit", s.costPerUnit());
        m.put("payoutPerUnit", s.payoutPerUnit());
        m.put("profitPerUnit", s.profitPerUnit());
        m.put("bestProfitPerUnit", d.best);
        m.put("sharesOnOffer", s.maxShares());
        m.put("profitOnOfferUsd", s.profitOnOffer());
        m.put("cashNeededUsd", s.cashNeeded());
        m.put("paysOutAt", s.paysOutAt());
        m.put("daysToPayout", s.daysToPayout());
        m.put("takeable", d.firstTakeable != null);
        m.put("bought", d.bought);
        m.put("lastDecision", d.last.decision());
        return m;
    }
}
