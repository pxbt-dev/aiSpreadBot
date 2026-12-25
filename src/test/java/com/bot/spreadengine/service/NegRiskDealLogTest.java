package com.bot.spreadengine.service;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class NegRiskDealLogTest {

    private static final long MIN = 60_000L;

    @TempDir Path dir;

    private static NegRiskDealLog.Sighting at(long minute, double profit, int maxShares, boolean takeable, String decision) {
        return new NegRiskDealLog.Sighting(minute * MIN, "77", "Who wins?", "YES", 3, 1 - profit, 1.0, profit,
            maxShares, 5, "2027-01-10T00:00:00Z", 16.0, takeable, decision);
    }

    @Test
    void repeatedSightingsAreOneDealUntilItDisappearsForHalfAnHour() {
        NegRiskDealLog log = new NegRiskDealLog("");
        log.record(at(0, 0.02, 50, true, "bought"));
        log.record(at(2, 0.03, 40, true, "already holding"));
        log.record(at(4, 0.01, 60, true, "already holding"));
        assertEquals(1, log.deals().size());
        NegRiskDealLog.Deal d = log.deals().get(0);
        assertEquals(3, d.sightings());
        assertEquals(0.03, d.bestProfitPerUnit(), 1e-12);
        assertTrue(d.bought());

        log.record(at(40, 0.02, 10, true, "already holding"));
        assertEquals(2, log.deals().size());
    }

    @Test
    void survivesARestart() {
        String path = dir.resolve("sub/deals.jsonl").toString();
        NegRiskDealLog first = new NegRiskDealLog(path);
        first.record(at(0, 0.02, 50, true, "bought"));

        NegRiskDealLog second = new NegRiskDealLog(path);
        second.load();
        second.record(at(2, 0.02, 50, true, "already holding"));
        assertEquals(1, second.deals().size());
        assertTrue(second.deals().get(0).bought());
        assertEquals(0, second.deals().get(0).first().ts());
    }

    @Test
    void anUnchangedDealIsWrittenEveryTenMinutesNotEveryScan() throws Exception {
        Path p = dir.resolve("deals.jsonl");
        NegRiskDealLog log = new NegRiskDealLog(p.toString());
        for (int m = 0; m <= 10; m += 2) log.record(at(m, 0.02, 50, true, "already holding"));
        assertEquals(2, Files.readAllLines(p).size());
        log.record(at(12, 0.02, 45, true, "already holding")); // size changed
        assertEquals(3, Files.readAllLines(p).size());
    }

    @Test
    void aDamagedLineDoesNotLoseTheRest() throws Exception {
        Path p = dir.resolve("deals.jsonl");
        new NegRiskDealLog(p.toString()).record(at(0, 0.02, 50, true, "bought"));
        Files.writeString(p, "{\"ts\":12", java.nio.file.StandardOpenOption.APPEND);
        NegRiskDealLog log = new NegRiskDealLog(p.toString());
        log.load();
        assertEquals(1, log.deals().size());
        // The next sighting must not be glued to the damaged line
        log.record(at(60, 0.02, 50, true, "bought"));
        NegRiskDealLog again = new NegRiskDealLog(p.toString());
        again.load();
        assertEquals(2, again.deals().size());
    }

    @Test
    void addsUpWhatTakeableDealsWereWorthWhenFirstTakeable() {
        NegRiskDealLog log = new NegRiskDealLog("");
        log.record(at(0, 0.02, 3, false, "too few shares on offer"));
        log.record(at(2, 0.02, 100, true, "bought"));
        log.record(at(4, 0.05, 500, true, "already holding"));
        log.record(at(100, 0.04, 10, false, "pays out too late"));
        Map<String, Object> s = log.summary();
        assertEquals(2, s.get("dealsSeen"));
        assertEquals(1, s.get("dealsTakeable"));
        assertEquals(1, s.get("dealsBought"));
        assertEquals(2.0, (double) s.get("takeableProfitUsd"), 1e-9);
        assertEquals(98.0, (double) s.get("takeableCashNeededUsd"), 1e-9);
    }
}
