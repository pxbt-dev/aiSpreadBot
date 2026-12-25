package com.bot.spreadengine.controller;

import com.bot.spreadengine.service.NegRiskArbService;
import com.bot.spreadengine.service.NegRiskDealLog;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** GET /api/neg-risk-arb — last scan, nearest baskets to a lock, live book checks, paper baskets. */
@RestController
@RequestMapping("/api")
public class NegRiskArbController {

    private final NegRiskArbService service;
    private final NegRiskDealLog dealLog;

    public NegRiskArbController(NegRiskArbService service, NegRiskDealLog dealLog) {
        this.service = service;
        this.dealLog = dealLog;
    }

    @GetMapping("/neg-risk-arb")
    public Map<String, Object> summary() {
        return service.summary();
    }

    /** Every deal seen since logging began, bought or not, and what the takeable ones were worth. */
    @GetMapping("/neg-risk-arb/deals")
    public Map<String, Object> deals() {
        return dealLog.summary();
    }
}
